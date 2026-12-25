package githubpages.github

import cats.effect.{IO, Ref}
import cats.syntax.all.*
import fs2.Stream
import github4s.domain.*
import io.circe.Json
import io.circe.parser.decode
import io.circe.syntax.*
import loggerf.Level
import loggerf.logger.CanLog
import org.http4s.*
import org.http4s.Status
import org.http4s.circe.*
import org.http4s.client.Client
import org.http4s.dsl.io.*
import org.typelevel.ci.CIString

import java.io.IOException
import java.util.Base64
import java.util.concurrent.atomic.AtomicReference
import scala.concurrent.duration.FiniteDuration

/** A fake GitHub API server for the Git Database API calls that `GitHubApi.commitAndPush0` makes.
  * It records every request so a test can check what was sent to GitHub.
  *
  * @author Kevin Lee
  * @since 2026-12-04
  */
object FakeGitHubServer {

  /** @param at when the server got the request */
  final case class RecordedRequest(
    method: String,
    uri: Uri,
    headers: Headers,
    body: String,
    at: FiniteDuration,
  ) {
    val path: String = uri.path.renderString
  }

  /** An entry of the tree of the branch before the test publishes. */
  final case class BranchEntry(path: String, mode: String, entryType: String, sha: String)
  object BranchEntry {
    def file(path: String, sha: String): BranchEntry = BranchEntry(path, "100644", "blob", sha)
  }

  /** The first `times` requests that have the `method` and a path with `pathPart` get `response`.
    * `response` can also raise an error to simulate a connection failure.
    */
  final case class Failure(method: String, pathPart: String, times: Int, response: IO[Response[IO]])
  object Failure {
    def apply(method: String, pathPart: String, times: Int, status: Status, body: Json): Failure =
      withHeaders(method, pathPart, times, status, body, List.empty[(String, String)])

    def withHeaders(
      method: String,
      pathPart: String,
      times: Int,
      status: Status,
      body: Json,
      headers: List[(String, String)],
    ): Failure =
      Failure(
        method,
        pathPart,
        times,
        IO.pure(
          Response[IO](status)
            .withEntity(body)
            .putHeaders(headers.map { case (name, value) => Header.Raw(CIString(name), value): Header.ToRaw }*)
        ),
      )

    def raise(method: String, pathPart: String, times: Int, throwable: Throwable): Failure =
      Failure(method, pathPart, times, IO.raiseError[Response[IO]](throwable))
  }

  final case class State(requests: Vector[RecordedRequest], blobCount: Int, treeCount: Int, commitCount: Int)
  object State {
    val empty: State = State(Vector.empty, 0, 0, 0)
  }

  /** @param basePath the path of the base URL of the GitHub API, for example `/api/v3` for GitHub Enterprise Server.
    * @param maxTreeEntries GitHub fails with 422 (request timed out) if a "Create a tree" request has more entries
    *                       than this.
    * @param maxTreeRequestBytes GitHub fails with 422 (request timed out) if a "Create a tree" request body has more
    *                            bytes than this.
    */
  final case class Config(
    basePath: Uri.Path,
    org: String,
    repo: String,
    branch: String,
    headSha: String,
    maxTreeEntries: Int,
    maxTreeRequestBytes: Int,
    branchEntries: List[BranchEntry],
    isBranchTreeTruncated: Boolean,
    failures: List[Failure],
  )
  object Config {
    def default: Config =
      Config(
        Root,
        "test-org",
        "test-repo",
        "gh-pages",
        "head-commit-sha",
        Int.MaxValue,
        Int.MaxValue,
        List.empty[BranchEntry],
        isBranchTreeTruncated = false,
        List.empty[Failure],
      )
  }

  /* The response GitHub sent in https://github.com/kevin-lee/sbt-github-pages/issues/290 */
  val treeTooLargeMessage: String =
    "Sorry, your request timed out.  It's likely that your input was too large to process.  " +
      "Consider building the tree incrementally, or building the commits you need in a local clone of the repository " +
      "and then pushing them to GitHub."

  val treeTooLargeResponseBody: Json =
    Json.obj(
      "message"           -> treeTooLargeMessage.asJson,
      "documentation_url" -> "https://docs.github.com/rest/git/trees#create-a-tree".asJson,
      "status"            -> "422".asJson,
    )

  val noOpCanLog: CanLog = new CanLog {
    override def debug(message: => String): Unit                       = ()
    override def debug(throwable: Throwable)(message: => String): Unit = ()
    override def info(message: => String): Unit                        = ()
    override def info(throwable: Throwable)(message: => String): Unit  = ()
    override def warn(message: => String): Unit                        = ()
    override def warn(throwable: Throwable)(message: => String): Unit  = ()
    override def error(message: => String): Unit                       = ()
    override def error(throwable: Throwable)(message: => String): Unit = ()
  }

  final case class LogEntry(level: Level, message: String)

  /** Adds each message with its level to `entries`. */
  def logTo(entries: AtomicReference[Vector[LogEntry]]): CanLog = new CanLog {
    private def add(level: Level, message: String): Unit               = {
      val _ = entries.updateAndGet(_ :+ LogEntry(level, message))
    }
    override def debug(message: => String): Unit                       = add(Level.debug, message)
    override def debug(throwable: Throwable)(message: => String): Unit = add(Level.debug, message)
    override def info(message: => String): Unit                        = add(Level.info, message)
    override def info(throwable: Throwable)(message: => String): Unit  = add(Level.info, message)
    override def warn(message: => String): Unit                        = add(Level.warn, message)
    override def warn(throwable: Throwable)(message: => String): Unit  = add(Level.warn, message)
    override def error(message: => String): Unit                       = add(Level.error, message)
    override def error(throwable: Throwable)(message: => String): Unit = add(Level.error, message)
  }

  def messagesOf(level: Level, entries: AtomicReference[Vector[LogEntry]]): Vector[String] =
    entries.get().collect { case LogEntry(`level`, message) => message }

  private val someUrl: String = "https://api.github.com/some-url"

  def refJson(config: Config, sha: String): Json =
    Json.obj(
      "ref"     -> s"refs/heads/${config.branch}".asJson,
      "node_id" -> "some-node-id".asJson,
      "url"     -> someUrl.asJson,
      "object"  -> Json.obj("type" -> "commit".asJson, "sha" -> sha.asJson, "url" -> someUrl.asJson),
    )

  def refInfoJson(sha: String): Json = Json.obj("sha" -> sha.asJson, "url" -> someUrl.asJson)

  private val authorJson: Json =
    Json.obj("date" -> "2026-12-04T00:00:00Z".asJson, "name" -> "test".asJson, "email" -> "test@test.test".asJson)

  private def refCommitJson(sha: String, request: NewCommitRequest): Json =
    Json.obj(
      "sha"       -> sha.asJson,
      "url"       -> someUrl.asJson,
      "author"    -> authorJson,
      "committer" -> authorJson,
      "message"   -> request.message.asJson,
      "tree"      -> refInfoJson(request.tree),
      "parents"   -> request.parents.map(refInfoJson).asJson,
    )

  private def treeResultJson(sha: String): Json =
    Json.obj("sha" -> sha.asJson, "url" -> someUrl.asJson, "tree" -> Json.arr())

  private def branchTreeJson(config: Config): Json =
    Json.obj(
      "sha"       -> config.headSha.asJson,
      "url"       -> someUrl.asJson,
      "tree"      -> config
        .branchEntries
        .map { entry =>
          Json.obj(
            "path" -> entry.path.asJson,
            "mode" -> entry.mode.asJson,
            "type" -> entry.entryType.asJson,
            "sha"  -> entry.sha.asJson,
            "url"  -> someUrl.asJson,
          )
        }
        .asJson,
      "truncated" -> config.isBranchTreeTruncated.asJson,
    )

  private def findFailure(config: Config, state: State, request: RecordedRequest): Option[Failure] =
    config.failures.find { failure =>
      def isMatched(r: RecordedRequest): Boolean = r.method === failure.method && r.path.contains(failure.pathPart)
      isMatched(request) && state.requests.count(isMatched) <= failure.times
    }

  def treeSha(n: Int): String   = s"tree-sha-$n"
  def blobSha(n: Int): String   = s"blob-sha-$n"
  def commitSha(n: Int): String = s"commit-sha-$n"

  private def badRequest(message: String): IO[Response[IO]] = BadRequest(Json.obj("message" -> message.asJson))

  def app(config: Config, state: Ref[IO, State]): HttpApp[IO] = {
    import github4s.Decoders.*

    val root     = config.basePath
    val repoPath = root / "repos" / config.org / config.repo / "git"

    HttpApp[IO] { request =>
      for {
        body <- request.bodyText.compile.string
        now  <- IO.monotonic
        recorded = RecordedRequest(request.method.name, request.uri, request.headers, body, now)
        newState <- state.updateAndGet(s => s.copy(requests = s.requests :+ recorded))
        failure = findFailure(config, newState, recorded)
        response <- failure.fold((request.method, request.uri.path) match {
                      case (GET, path)
                           if path === root / "repos" / config.org / config.repo / "branches" / config.branch =>
                        Ok(
                          Json.obj(
                            "name"   -> config.branch.asJson,
                            "commit" -> Json.obj("sha" -> config.headSha.asJson, "url" -> someUrl.asJson),
                          )
                        )

                      case (GET, path) if path === repoPath / "trees" / config.headSha =>
                        if (request.params.contains("recursive")) Ok(branchTreeJson(config))
                        else badRequest("The test expects a recursive tree request")

                      case (GET, path) if path === repoPath / "refs" / "heads" / config.branch =>
                        Ok(refJson(config, config.headSha))

                      case (POST, path) if path === repoPath / "blobs" =>
                        state
                          .modify { s =>
                            val n = s.blobCount + 1
                            (s.copy(blobCount = n), n)
                          }
                          .flatMap(n => Created(refInfoJson(blobSha(n))))

                      case (POST, path) if path === repoPath / "trees" =>
                        decode[NewTreeRequest](body).fold(
                          err => badRequest(s"Invalid tree request: ${err.getMessage}"),
                          treeRequest =>
                            if (
                              treeRequest.tree.lengthCompare(config.maxTreeEntries) > 0 ||
                              body.getBytes(java.nio.charset.StandardCharsets.UTF_8).length > config.maxTreeRequestBytes
                            )
                              UnprocessableContent(treeTooLargeResponseBody)
                            else
                              state
                                .modify { s =>
                                  val n = s.treeCount + 1
                                  (s.copy(treeCount = n), n)
                                }
                                .flatMap(n => Created(treeResultJson(treeSha(n))))
                        )

                      case (POST, path) if path === repoPath / "commits" =>
                        decode[NewCommitRequest](body).fold(
                          err => badRequest(s"Invalid commit request: ${err.getMessage}"),
                          commitRequest =>
                            state
                              .modify { s =>
                                val n = s.commitCount + 1
                                (s.copy(commitCount = n), n)
                              }
                              .flatMap(n => Created(refCommitJson(commitSha(n), commitRequest)))
                        )

                      case (PATCH, path) if path === repoPath / "refs" / "heads" / config.branch =>
                        decode[UpdateReferenceRequest](body).fold(
                          err => badRequest(s"Invalid update reference request: ${err.getMessage}"),
                          updateRequest => Ok(refJson(config, updateRequest.sha)),
                        )

                      case (method, path) =>
                        NotFound(
                          Json.obj("message" -> s"Not Found: ${method.name} ${path.renderString}".asJson)
                        )
                    })(_.response)
      } yield response
    }
  }

  private val lostInBodyHeader: CIString = CIString("x-fake-lost-in-body")

  /** A response that loses the connection after a part of its body. */
  val lostInBody: Response[IO] = Response[IO](Status.Created).putHeaders(Header.Raw(lostInBodyHeader, "true"))

  /* Client.fromHttpApp never ends if the body of a response raises an error, so this adds the error after it. */
  def client(config: Config, state: Ref[IO, State]): Client[IO] = {
    val underlying = Client.fromHttpApp(app(config, state))
    Client[IO] { request =>
      underlying.run(request).map { response =>
        if (response.headers.get(lostInBodyHeader).isDefined)
          response.withBodyStream(
            Stream.emits("{\"sha\":".getBytes(java.nio.charset.StandardCharsets.UTF_8)).covary[IO] ++
              Stream.raiseError[IO](new IOException("Connection reset by peer"))
          )
        else
          response
      }
    }
  }

  def treeRequests(state: State): Either[String, List[NewTreeRequest]] = {
    import github4s.Decoders.*
    state
      .requests
      .filter(r => r.method === "POST" && r.path.endsWith("/git/trees"))
      .toList
      .traverse(r => decode[NewTreeRequest](r.body).leftMap(_.getMessage))
  }

  def commitRequests(state: State): Either[String, List[NewCommitRequest]] = {
    import github4s.Decoders.*
    state
      .requests
      .filter(r => r.method === "POST" && r.path.endsWith("/git/commits"))
      .toList
      .traverse(r => decode[NewCommitRequest](r.body).leftMap(_.getMessage))
  }

  def updateReferenceRequests(state: State): Either[String, List[UpdateReferenceRequest]] = {
    import github4s.Decoders.*
    state
      .requests
      .filter(r => r.method === "PATCH" && r.path.contains("/git/refs/"))
      .toList
      .traverse(r => decode[UpdateReferenceRequest](r.body).leftMap(_.getMessage))
  }

  def requestsTo(state: State, method: String, pathPart: String): Vector[RecordedRequest] =
    state.requests.filter(r => r.method === method && r.path.contains(pathPart))

  def blobRequestCount(state: State): Int =
    state.requests.count(r => r.method === "POST" && r.path.endsWith("/git/blobs"))

  /** The content of each blob request in the order that the server got them */
  def blobContents(state: State): Either[String, List[Vector[Byte]]] =
    requestsTo(state, "POST", "/git/blobs")
      .toList
      .traverse(r =>
        decode[Json](r.body)
          .flatMap(_.hcursor.get[String]("content"))
          .bimap(_.getMessage, content => Base64.getDecoder.decode(content).toVector)
      )

}
