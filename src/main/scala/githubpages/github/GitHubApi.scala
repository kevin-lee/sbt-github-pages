package githubpages.github

import cats.*
import cats.data.{EitherT, NonEmptyList, NonEmptyVector}
import cats.effect.{Concurrent, Temporal}
import cats.syntax.all.*
import effectie.core.Fx
import effectie.syntax.all.*
import extras.cats.syntax.either.*
import filef.FileF
import fs2.Stream
import github4s.algebras.GithubAPIs
import github4s.domain.*
import github4s.http.HttpClient
import github4s.interpreters.StaticAccessToken
import github4s.{GHError, GHResponse, GithubClient, GithubConfig}
import githubpages.github.Data.{CommitInfo, GitHubApiConfig}
import io.circe.parser.parse
import io.circe.syntax.*
import io.circe.{Json, Printer}
import loggerf.core.Log
import loggerf.syntax.all.*
import org.http4s.client.Client
import org.http4s.ember.core.EmberException

import java.io.{File, IOException}
import java.nio.ByteBuffer
import java.nio.charset.{CharacterCodingException, StandardCharsets}
import java.security.MessageDigest
import java.time.Instant
import java.util.concurrent.TimeoutException
import java.util.{Base64, Locale}
import scala.concurrent.duration.*

/** @author Kevin Lee
  * @since 2020-05-27
  */
object GitHubApi {

  val base64: Base64.Encoder         = Base64.getEncoder
  val base64Encoding: Option[String] = "base64".some

  val essentialHeaders: Map[String, String] = Map("user-agent" -> "sbt-github-pages")

  val blobMode: String = "100644"
  val blobType: String = "blob"

  val defaultTextExtensions: Set[String] = Set(".md", ".css", ".html", ".xml", ".js", ".txt")
  val defaultMaximumLength: Int          = 10240

  val defaultBlobConfig: Data.BlobConfig = Data.BlobConfig(defaultTextExtensions, defaultMaximumLength)

  def buildIsText(blobConfig: Data.BlobConfig): Data.IsText = Data.IsText(blobConfig)

  val defaultTreeBatchMaxEntries: Int = 500
  val defaultTreeBatchMaxBytes: Int   = 1024 * 1024

  val defaultTreeBatchConfig: Data.TreeBatchConfig =
    Data.TreeBatchConfig(defaultTreeBatchMaxEntries, defaultTreeBatchMaxBytes)

  val defaultMaxRateLimitWait: Data.MaxRateLimitWait = Data.MaxRateLimitWait(1.hour)

  /* The upload progress is logged after each time this many blobs are uploaded. */
  private val blobProgressStep: Int = 10

  private def countOf(count: Int, singular: String, plural: String): String =
    s"${count.toString} ${if (count === 1) singular else plural}"

  /* github4s sends the request body with this printer. */
  private val requestBodyPrinter: Printer = Printer.noSpaces.copy(dropNullValues = true)

  private def jsonBytes(json: Json): Int = requestBodyPrinter.print(json).getBytes(StandardCharsets.UTF_8).length

  /* The size of the "Create a tree" request body without the tree entries.
   * i.e. {"tree":[],"base_tree":"<sha>"}
   * It uses a 64-character sha so it also covers a repository that uses SHA-256.
   */
  private[github] val treeRequestOverheadBytes: Int = {
    import github4s.Encoders.*
    jsonBytes(NewTreeRequest(List.empty[TreeData], ("0" * 64).some).asJson)
  }

  /* The size of one tree entry in the "Create a tree" request body.
   * It is the UTF-8 byte length of the entry's JSON (with escaped characters) plus 1 for the comma between entries.
   */
  private[github] def treeDataSize(treeData: TreeData): Int = {
    import github4s.Encoders.*
    jsonBytes(treeData.asJson) + 1
  }

  /** Splits the tree entries into batches in the same order.
    * Each batch has at most `maxEntries` entries.
    * The size of the request body for each batch (`treeRequestOverheadBytes` plus the `treeDataSize` of each entry)
    * is at most `maxBytes` unless the batch has only one entry.
    */
  def batchTreeData(treeData: List[TreeData], treeBatchConfig: Data.TreeBatchConfig): List[NonEmptyList[TreeData]] = {
    val maxEntries = treeBatchConfig.maxEntries.max(1)
    val maxBytes   = treeBatchConfig.maxBytes.toLong

    final case class Batch(entriesReversed: NonEmptyList[TreeData], count: Int, bytes: Long)

    val batchesReversed = treeData.foldLeft(List.empty[Batch]) { (acc, entry) =>
      val size = treeDataSize(entry).toLong
      acc match {
        case current :: rest if current.count < maxEntries && current.bytes + size <= maxBytes =>
          Batch(entry :: current.entriesReversed, current.count + 1, current.bytes + size) :: rest

        case _ =>
          Batch(NonEmptyList.one(entry), 1, treeRequestOverheadBytes.toLong + size) :: acc
      }
    }
    batchesReversed.reverse.map(_.entriesReversed.reverse)
  }

  /** The same SHA as `git hash-object` returns for a file with the given content. */
  private[github] def gitBlobSha(bytes: Array[Byte]): Data.BlobSha = {
    val header = s"blob ${bytes.length.toString}\u0000".getBytes(StandardCharsets.UTF_8)
    val sha1   = MessageDigest.getInstance("SHA-1")
    sha1.update(header)
    Data.BlobSha(sha1.digest(bytes).map(byte => f"$byte%02x").mkString)
  }

  /** The text of the bytes, or `None` if the bytes are not valid UTF-8.
    * `new String(bytes, UTF_8)` would replace the invalid bytes with `U+FFFD`, so the content would change.
    */
  private[github] def decodeUtf8(bytes: Array[Byte]): Option[String] =
    Either
      .catchOnly[CharacterCodingException](StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString)
      .toOption

  /* `rateLimitDelay` is the wait when GitHub limits the requests but does not say how long to wait. */
  final private case class Retry(number: Int, delay: FiniteDuration, rateLimitDelay: FiniteDuration)

  /* A request is sent at most `retries.length + 1` times. */
  private val retries: List[Retry] = List(
    Retry(1, 2.seconds, 1.minute),
    Retry(2, 4.seconds, 2.minutes),
    Retry(3, 8.seconds, 4.minutes),
  )

  /* When to try again after the last retry, if GitHub does not say it. */
  private val rateLimitDelayAfterLastRetry: FiniteDuration = 8.minutes

  /* A longer time from GitHub is cut to this, because a very large number does not fit in FiniteDuration. */
  private val maxSecondsFromGitHub: Long = 365.days.toSeconds

  /* What happened when a request was sent once */
  sealed private trait Outcome[A]
  private object Outcome {
    final case class Completed[A](response: GHResponse[A]) extends Outcome[A]
    final case class ServerFailed[A](response: GHResponse[A], error: GHError) extends Outcome[A]
    final case class ConnectionFailed[A](throwable: Throwable) extends Outcome[A]

    /** @param requestedWait the wait that GitHub asks for, if the response has it */
    final case class RateLimited[A](
      statusCode: Int,
      error: GHError,
      requestedWait: Option[FiniteDuration],
    ) extends Outcome[A]
  }

  /* GitHub's message is "Sorry, your request timed out. ..." */
  private def isRequestTimedOut(error: GHError): Boolean = error match {
    case GHError.UnprocessableEntityError(message, _) => message.contains("request timed out")
    case _ => false
  }

  private def isServerFailure(statusCode: Int, error: GHError): Boolean =
    statusCode >= 500 || isRequestTimedOut(error)

  /* A timeout of the HTTP client is a TimeoutException. */
  private def isConnectionFailure(throwable: Throwable): Boolean = throwable match {
    case _: IOException | _: TimeoutException => true
    case EmberException.ReachedEndOfStream() | EmberException.EmptyStream() | EmberException.ReadTimeout(_) => true
    case _ => false
  }

  private def findHeader(headers: Map[String, String], name: String): Option[String] =
    headers.collectFirst { case (headerName, value) if headerName.equalsIgnoreCase(name) => value.trim }

  private def findSeconds(headers: Map[String, String], name: String): Option[Long] =
    findHeader(headers, name).flatMap(value => Either.catchOnly[NumberFormatException](value.toLong).toOption)

  private def hasNoRemainingRequest(headers: Map[String, String]): Boolean =
    findHeader(headers, "x-ratelimit-remaining").contains("0")

  /* GitHub returns 403 also when the token does not have the needed permission. That is not a rate limit. */
  private def isRateLimited(statusCode: Int, error: GHError, headers: Map[String, String]): Boolean =
    statusCode === 429 || (statusCode === 403 && {
      val message = error.getMessage.toLowerCase(Locale.ENGLISH)
      findHeader(headers, "retry-after").isDefined || hasNoRemainingRequest(headers) ||
      message.contains("rate limit") || message.contains("abuse detection")
    })

  /** The wait that GitHub asks for: `retry-after` (seconds), or `x-ratelimit-reset` (Unix time in seconds)
    * if no request remains. It returns `None` if the response does not have a usable value.
    *
    * @see https://docs.github.com/en/rest/using-the-rest-api/rate-limits-for-the-rest-api#exceeding-the-rate-limit
    */
  private def requestedRateLimitWait(headers: Map[String, String], now: FiniteDuration): Option[FiniteDuration] = {
    val untilReset =
      if (hasNoRemainingRequest(headers))
        findSeconds(headers, "x-ratelimit-reset").filter(_ > now.toSeconds).map(_ - now.toSeconds)
      else
        none[Long]

    findSeconds(headers, "retry-after")
      .filter(_ > 0L)
      .orElse(untilReset)
      .map(_.min(maxSecondsFromGitHub).seconds)
  }

  private def sendOnce[F[_]: Temporal, A](request: F[GHResponse[A]]): F[Outcome[A]] =
    Temporal[F].attempt(request).flatMap {
      case Right(response) =>
        response.result match {
          case Left(err) if isRateLimited(response.statusCode, err, response.headers) =>
            Temporal[F]
              .realTime
              .map(now => Outcome.RateLimited(response.statusCode, err, requestedRateLimitWait(response.headers, now)))

          case Left(err) if isServerFailure(response.statusCode, err) =>
            Temporal[F].pure(Outcome.ServerFailed(response, err))

          case Left(_) | Right(_) =>
            Temporal[F].pure(Outcome.Completed(response))
        }

      case Left(err) if isConnectionFailure(err) =>
        Temporal[F].pure(Outcome.ConnectionFailed(err))

      case Left(err) =>
        Temporal[F].raiseError(err)
    }

  /** Sends the request, and sends it again if
    *   - GitHub returns `5xx` or `422` (request timed out)
    *   - the connection fails or the HTTP client times out
    *   - GitHub limits the requests (`403` or `429`). Then it waits as long as GitHub asks before it sends the request
    *     again. If all these waits of one request together are longer than `maxRateLimitWait`, it fails without
    *     the wait, because GitHub can ban a client that sends more requests while they are limited.
    *
    * Every request of this object is safe to repeat. A repeated blob or tree has the same SHA,
    * a repeated commit is not used by any branch, and a repeated branch update sets the same commit.
    *
    * The result has any other response from GitHub, so its `result` can be an error.
    */
  private def sendWithRetry[F[_]: Fx: Temporal: Log, A](
    description: String,
    maxRateLimitWait: Data.MaxRateLimitWait,
  )(request: F[GHResponse[A]]): F[Either[GitHubError, GHResponse[A]]] = {

    /* It takes how long the request has already waited because of the rate limit. */
    type Send = FiniteDuration => F[Either[GitHubError, GHResponse[A]]]

    def waitAndRetry(retry: Retry, delay: FiniteDuration, reason: String)(
      next: F[Either[GitHubError, GHResponse[A]]]
    ): F[Either[GitHubError, GHResponse[A]]] =
      Temporal[F].realTime.flatMap { now =>
        val retryAt = Instant.ofEpochSecond((now + delay).toSeconds)
        pureOf(s"${reason.stripSuffix(".")}. Trying again in ${delay.toCoarsest.toString}")
          .log(message =>
            warn(s"$message (at ${retryAt.toString}, retry ${retry.number.toString}/${retries.length.toString})")
          )
      } *> Temporal[F].sleep(delay) *> next

    def send(nextRetry: Option[(Retry, Send)]): Send = rateLimitWaited =>
      sendOnce(request).flatMap {
        case Outcome.Completed(response) =>
          pureOf(response.asRight[GitHubError])

        case Outcome.ServerFailed(response, err) =>
          nextRetry.fold(pureOf(response.asRight[GitHubError])) {
            case (retry, next) =>
              waitAndRetry(
                retry,
                retry.delay,
                s"GitHub failed when $description (status code: ${response.statusCode.toString}). " +
                  GitHubError.render(GitHubError.requestFailure(err)),
              )(next(rateLimitWaited))
          }

        case Outcome.ConnectionFailed(err) =>
          val connectionFailure = GitHubError.connectionFailure(description, err)
          nextRetry.fold(pureOf(connectionFailure.asLeft[GHResponse[A]])) {
            case (retry, next) =>
              waitAndRetry(retry, retry.delay, GitHubError.render(connectionFailure))(next(rateLimitWaited))
          }

        case Outcome.RateLimited(statusCode, err, requestedWait) =>
          val delay =
            requestedWait.getOrElse(
              nextRetry.fold(rateLimitDelayAfterLastRetry) { case (retry, _) => retry.rateLimitDelay }
            )
          val total = rateLimitWaited + delay
          nextRetry
            .filter(_ => total <= maxRateLimitWait.maxRateLimitWait)
            .fold(
              Temporal[F]
                .realTime
                .map(now =>
                  GitHubError
                    .rateLimitExceeded(
                      description,
                      err,
                      Instant.ofEpochMilli((now + delay).toMillis),
                      maxRateLimitWait,
                    )
                    .asLeft[GHResponse[A]]
                )
            ) {
              case (retry, next) =>
                waitAndRetry(
                  retry,
                  delay,
                  s"GitHub limits the requests when $description (status code: ${statusCode.toString}). " +
                    s"GitHub's message: ${GitHubError.messageFromGitHub(err)}",
                )(next(total))
            }
      }

    retries.foldRight(send(none[(Retry, Send)]))((retry, next) => send((retry, next).some))(Duration.Zero)
  }

  private def sendRequest[F[_]: Fx: Temporal: Log, A](
    description: String,
    maxRateLimitWait: Data.MaxRateLimitWait,
  )(request: F[GHResponse[A]]): EitherT[F, GitHubError, A] =
    EitherT(sendWithRetry(description, maxRateLimitWait)(request))
      .subflatMap(_.result.leftMap(GitHubError.requestFailure))

  /* github4s can decode a 422 response only if it has `errors`, but the "request timed out" response has no `errors`.
   * Without this, the error is a JsonParsingError that hides the message from GitHub.
   */
  private def addErrorsIfMissing(body: String): String =
    parse(body)
      .toOption
      .flatMap(_.asObject)
      .filterNot(_.contains("errors"))
      .fold(body)(_.add("errors", Json.arr()).asJson.noSpaces)

  private def withReadable422[F[_]: Concurrent](client: Client[F]): Client[F] =
    Client[F] { request =>
      client.run(request).evalMap { response =>
        if (response.status.code === 422)
          response.bodyText.compile.string.map { body =>
            response.withBodyStream(Stream.emits(addErrorsIfMissing(body).getBytes(StandardCharsets.UTF_8)).covary[F])
          }
        else
          response.pure[F]
      }
    }

  /*
   * https://docs.github.com/en/rest/overview/resources-in-the-rest-api#abuse-rate-limits
   */
  private def githubWithAbuseRateLimit[F[_]: Temporal](github: GithubAPIs[F]): F[GithubAPIs[F]] =
    Temporal[F].sleep(1.second).as(github)

  private def fetchHeadCommit[F[_]: Fx: Monad: Temporal: Log](
    github: GithubAPIs[F],
    gitHubRepo: Data.GitHubRepo,
    branch: Data.Branch,
    headers: Map[String, String],
    maxRateLimitWait: Data.MaxRateLimitWait,
  ): EitherT[F, GitHubError, Ref] =
    sendRequest(s"getting the '${branch.branch}' branch", maxRateLimitWait)(
      github
        .gitData
        .getReference(
          gitHubRepo.org.org,
          gitHubRepo.repo.repo,
          s"heads/${branch.branch}",
          pagination = none,
          headers,
        )
    ).subflatMap { refs =>
      refs
        .find(_.ref === s"refs/heads/${branch.branch}")
        .toRight(GitHubError.branchNotFound(gitHubRepo, branch))
    }

  private def updateHead[F[_]: Fx: Monad: Temporal: Log](
    github: GithubAPIs[F],
    gitHubRepo: Data.GitHubRepo,
    branch: Data.Branch,
    commitSha: Data.CommitSha,
    headers: Map[String, String],
    force: Boolean,
    maxRateLimitWait: Data.MaxRateLimitWait,
  ): EitherT[F, GitHubError, Ref] =
    sendRequest(s"updating the '${branch.branch}' branch", maxRateLimitWait)(
      github
        .gitData
        .updateReference(
          gitHubRepo.org.org,
          gitHubRepo.repo.repo,
          s"heads/${branch.branch}",
          commitSha.commitSha,
          force = force,
          headers,
        )
    )

  private def findBaseTreeCommit[F[_]: Fx: Monad: Temporal: Log](
    github: GithubAPIs[F],
    gitHubRepo: Data.GitHubRepo,
    commitSha: Option[Data.CommitSha],
    headers: Map[String, String],
    maxRateLimitWait: Data.MaxRateLimitWait,
  ): EitherT[F, GitHubError, Option[RefCommit]] =
    commitSha.flatTraverse(sha =>
      sendRequest(s"getting the commit ${sha.commitSha}", maxRateLimitWait)(
        github.gitData.getCommit(gitHubRepo.org.org, gitHubRepo.repo.repo, sha.commitSha, headers)
      ).map(Option(_))
    )

  /** Gets the SHAs of all the files in the commit, so a file with one of these SHAs does not need an upload.
    * It returns an empty set if GitHub does not return the tree, for example for a commit with no file,
    * because the publish can continue without the SHAs. Then all the files are uploaded.
    * If GitHub limits the requests or the connection fails, it returns the error,
    * because the uploads would fail too.
    * If GitHub truncates a very large tree, only the files that are not in the result are uploaded.
    */
  private def fetchBlobShas[F[_]: Fx: Monad: Temporal: Log](
    github: GithubAPIs[F],
    gitHubRepo: Data.GitHubRepo,
    commitSha: Data.CommitSha,
    headers: Map[String, String],
    maxRateLimitWait: Data.MaxRateLimitWait,
  ): EitherT[F, GitHubError, Set[Data.BlobSha]] =
    sendRequest(s"getting the files of the commit ${commitSha.commitSha}", maxRateLimitWait)(
      github
        .gitData
        .getTree(gitHubRepo.org.org, gitHubRepo.repo.repo, commitSha.commitSha, recursive = true, headers)
    )
      .log(
        err => debug(GitHubError.render(err)),
        tree => debug(s"The commit ${commitSha.commitSha} has ${tree.tree.length.toString} tree entries"),
      )
      .map(_.tree.collect { case entry if entry.`type` === blobType => Data.BlobSha(entry.sha) }.toSet)
      .recoverWith {
        case err @ GitHubError.RequestFailure(_) =>
          pureOf(Set.empty[Data.BlobSha])
            .log(_ =>
              warn(
                s"Could not get the files of the commit ${commitSha.commitSha}, so all the files will be uploaded. " +
                  GitHubError.render(err)
              )
            )
            .rightT[GitHubError]
      }

  /* A file after the check whether GitHub needs its content as a blob */
  sealed private trait CheckedFile
  private object CheckedFile {

    /** The tree entry is complete, because the branch has the content already or the content is in the entry. */
    final case class NoUpload(treeData: TreeData) extends CheckedFile

    /** It has no content, so the content of all the files to upload is not in the memory at the same time. */
    final case class ToUpload(file: File, filePath: String) extends CheckedFile

    def noUpload(treeData: TreeData): CheckedFile = NoUpload(treeData)

    def toUpload(file: File, filePath: String): CheckedFile = ToUpload(file, filePath)
  }

  /** Creates the tree entries of the files in the same order.
    * It checks all the files before the first upload, so the log can show how many uploads there are.
    */
  private def createTreeDataList[F[_]: Fx: Monad: Temporal: Log](
    github: GithubAPIs[F],
    gitHubRepo: Data.GitHubRepo,
    baseDir: Data.BaseDir,
    files: List[File],
    isText: Data.IsText,
    blobShasOnBranch: Set[Data.BlobSha],
    headers: Map[String, String],
    maxRateLimitWait: Data.MaxRateLimitWait,
  ): EitherT[F, GitHubError, List[TreeData]] = {

    def readBytes(file: File): EitherT[F, GitHubError, Array[Byte]] =
      EitherT(FileF.readBytesFromFile(file, FileF.BufferSize(2048)))
        .leftMap(GitHubError.fileHandling(s"reading bytes from [file: $file] with BufferSize(2048)"))

    def checkFile(file: File): EitherT[F, GitHubError, CheckedFile] =
      for {
        filePath <- EitherT(FileF.relativePathOf(baseDir.baseDir, file))
                      .leftMap(
                        GitHubError.fileHandling(
                          s"getting relative path to process {file: $file} with {baseDir: ${baseDir.baseDir}}"
                        )
                      )
        bytes    <- readBytes(file)
      } yield {
        val blobSha = gitBlobSha(bytes)
        if (blobShasOnBranch.contains(blobSha))
          CheckedFile.noUpload(TreeDataSha(filePath, blobMode, blobType, blobSha.blobSha))
        else {
          val maybeText = if (isText(file, bytes)) decodeUtf8(bytes) else none[String]
          maybeText.fold(CheckedFile.toUpload(file, filePath))(text =>
            CheckedFile.noUpload(TreeDataBlob(filePath, blobMode, blobType, text))
          )
        }
      }

    def upload(file: File, filePath: String): EitherT[F, GitHubError, TreeData] =
      for {
        bytes               <- readBytes(file)
        githubWithRateLimit <- githubWithAbuseRateLimit(github).rightT
        refInfo             <- sendRequest(s"uploading $filePath", maxRateLimitWait)(
                                 githubWithRateLimit
                                   .gitData
                                   .createBlob(
                                     gitHubRepo.org.org,
                                     gitHubRepo.repo.repo,
                                     base64.encodeToString(bytes),
                                     base64Encoding,
                                     headers,
                                   )
                               )
      } yield TreeDataSha(filePath, blobMode, blobType, refInfo.sha)

    def uploadWithLog(
      file: File,
      filePath: String,
      blobNumber: Int,
      blobCount: Int,
    ): EitherT[F, GitHubError, TreeData] = {
      val progress = s"${blobNumber.toString}/${blobCount.toString}"
      upload(file, filePath).log(
        err => error(s"Uploading $filePath failed at blob $progress. ${GitHubError.render(err)}"),
        _ =>
          if (blobNumber % blobProgressStep === 0 || blobNumber === blobCount)
            info(s"Uploaded $progress blobs ($filePath)")
          else
            ignore,
      )
    }

    def uploadStartMessage(blobCount: Int): String =
      if (blobCount === 0) "No files to upload as blobs"
      else s"Uploading ${countOf(blobCount, "file as a blob", "files as blobs")}"

    for {
      checkedFiles <- files.traverse(checkFile)
      /* The number of a file to upload is its position in the uploads and starts from 1. */
      (blobCount, numberedFiles) = checkedFiles.mapAccumulate(0) { (count, checkedFile) =>
                                     val newCount = checkedFile match {
                                       case CheckedFile.ToUpload(_, _) => count + 1
                                       case CheckedFile.NoUpload(_) => count
                                     }
                                     (newCount, (checkedFile, newCount))
                                   }
      _ <- pureOf(uploadStartMessage(blobCount)).log(info).rightT[GitHubError]
      treeData <- numberedFiles.traverse {
                    case (CheckedFile.NoUpload(treeData), _) =>
                      pureOf(treeData).rightT[GitHubError]
                    case (CheckedFile.ToUpload(file, filePath), blobNumber) =>
                      uploadWithLog(file, filePath, blobNumber, blobCount)
                  }
    } yield treeData
  }

  private def createTree[F[_]: Fx: Temporal: Monad: Log](
    github: GithubAPIs[F],
    gitHubRepo: Data.GitHubRepo,
    baseTreeSha: Option[String],
    treeData: List[TreeData],
    headers: Map[String, String],
    maxRateLimitWait: Data.MaxRateLimitWait,
  ): EitherT[F, GitHubError, TreeResult] =
    for {
      githubWithRateLimit <- githubWithAbuseRateLimit(github).rightT
      response            <- sendRequest("creating the tree", maxRateLimitWait)(
                               githubWithRateLimit
                                 .gitData
                                 .createTree(
                                   gitHubRepo.org.org,
                                   gitHubRepo.repo.repo,
                                   baseTreeSha,
                                   treeData,
                                   headers,
                                 )
                             )
    } yield response

  /** Builds the tree incrementally as GitHub suggests for a large tree.
    * It sends one "Create a tree" request for each batch.
    * The first request uses `baseTreeSha` as its base tree, and each later request uses the tree created by
    * the request before it. So the last tree has all the entries.
    * If `baseTreeSha` is `None`, the last tree has only the given entries, so it replaces the whole branch content.
    */
  private def createTreeIncrementally[F[_]: Fx: Temporal: Monad: Log](
    github: GithubAPIs[F],
    gitHubRepo: Data.GitHubRepo,
    baseTreeSha: Option[String],
    treeData: List[TreeData],
    treeBatchConfig: Data.TreeBatchConfig,
    headers: Map[String, String],
    maxRateLimitWait: Data.MaxRateLimitWait,
  ): EitherT[F, GitHubError, TreeResult] = {
    val batches      = batchTreeData(treeData, treeBatchConfig)
    val batchNumber  = batches.length
    val startMessage =
      s"Creating the tree with ${countOf(treeData.length, "entry", "entries")} " +
        s"in ${countOf(batchNumber, "batch", "batches")} " +
        s"(max entries: ${treeBatchConfig.maxEntries.toString}, max bytes: ${treeBatchConfig.maxBytes.toString})"

    def createTreeOfBatch(
      previousTree: Option[TreeResult],
      batch: NonEmptyList[TreeData],
      index: Int,
    ): EitherT[F, GitHubError, TreeResult] = {
      val progress = s"${(index + 1).toString}/${batchNumber.toString}"
      val entries  = countOf(batch.length, "entry", "entries")
      createTree(
        github,
        gitHubRepo,
        previousTree.map(_.sha).orElse(baseTreeSha),
        batch.toList,
        headers,
        maxRateLimitWait,
      )
        .log(
          _ =>
            error(
              s"Creating the tree failed at batch $progress ($entries). " +
                "If GitHub says the request timed out, try smaller values for " +
                "gitHubPagesPublishTreeBatchMaxEntries and gitHubPagesPublishTreeBatchMaxBytes."
            ),
          _ => info(s"Created the tree for batch $progress ($entries)"),
        )
        .log(_ => ignore, tree => debug(s"Batch $progress - tree sha: ${tree.sha}"))
    }

    for {
      _        <- pureOf(startMessage).log(info).rightT[GitHubError]
      lastTree <- batches.zipWithIndex.foldLeftM(none[TreeResult]) {
                    case (previousTree, (batch, index)) =>
                      createTreeOfBatch(previousTree, batch, index).map(_.some)
                  }
      tree     <- lastTree.fold(
                    createTree(github, gitHubRepo, baseTreeSha, List.empty[TreeData], headers, maxRateLimitWait)
                  )(tree => pureOf(tree).rightT[GitHubError])
    } yield tree
  }

  private def createCommit[F[_]: Fx: Monad: Temporal: Log](
    github: GithubAPIs[F],
    gitHubRepo: Data.GitHubRepo,
    commitMessage: Data.CommitMessage,
    treeResultSha: Data.TreeResultSha,
    parentCommitSha: Data.CommitSha,
    headers: Map[String, String],
    maxRateLimitWait: Data.MaxRateLimitWait,
  ): EitherT[F, GitHubError, RefCommit] =
    for {
      githubWithRateLimit <- githubWithAbuseRateLimit(github).rightT
      response            <- sendRequest("creating the commit", maxRateLimitWait)(
                               githubWithRateLimit
                                 .gitData
                                 .createCommit(
                                   gitHubRepo.org.org,
                                   gitHubRepo.repo.repo,
                                   commitMessage.commitMessage,
                                   treeResultSha.treeResultSha,
                                   List(parentCommitSha.commitSha),
                                   author = none,
                                   headers,
                                 )
                             )
    } yield response

  private def updateCommitFiles[F[_]: Fx: Monad: Log: Temporal](
    github: GithubAPIs[F],
    commitInfo: CommitInfo,
    baseDir: Data.BaseDir,
    allFiles: Vector[File],
    isText: Data.IsText,
    commitSha: Option[Data.CommitSha],
    headers: Map[String, String],
    treeBatchConfig: Data.TreeBatchConfig,
    maxRateLimitWait: Data.MaxRateLimitWait,
  ): EitherT[F, GitHubError, Option[Data.CommitSha]] =
    if (allFiles.isEmpty) {
      pureOf(commitSha).rightT[GitHubError]
    } else {
      for {
        parentCommitSha     <-
          commitSha.fold(
            fetchHeadCommit(github, commitInfo.gitHubRepo, commitInfo.branch, headers, maxRateLimitWait)
              .map(ref => Data.CommitSha(ref.`object`.sha))
          )(sha => pureOf(sha).rightT[GitHubError])
        maybeBaseTreeCommit <- findBaseTreeCommit(github, commitInfo.gitHubRepo, commitSha, headers, maxRateLimitWait)
        maybeBaseTreeCommitSha = maybeBaseTreeCommit.map(_.tree.sha)
        blobShasOnBranch <-
          fetchBlobShas(github, commitInfo.gitHubRepo, parentCommitSha, headers, maxRateLimitWait)
        treeDataList     <- createTreeDataList(
                              github,
                              commitInfo.gitHubRepo,
                              baseDir,
                              allFiles.toList,
                              isText,
                              blobShasOnBranch,
                              headers,
                              maxRateLimitWait,
                            )
        treeResult       <- createTreeIncrementally(
                              github,
                              commitInfo.gitHubRepo,
                              maybeBaseTreeCommitSha,
                              treeDataList,
                              treeBatchConfig,
                              headers,
                              maxRateLimitWait,
                            )
        refCommit        <- createCommit(
                              github,
                              commitInfo.gitHubRepo,
                              commitInfo.commitMessage,
                              Data.TreeResultSha.fromTreeResult(treeResult),
                              parentCommitSha,
                              headers,
                              maxRateLimitWait,
                            )
      } yield Data.CommitSha(refCommit.sha).some
    }

  @SuppressWarnings(Array("org.wartremover.warts.ImplicitParameter"))
  private[github] def commitAndPush0[F[_]: Fx: Monad: Temporal: Log](
    client: Client[F],
    gitHubRepoWithAuth: Data.GitHubRepoWithAuth,
    branch: Data.Branch,
    baseDir: Data.BaseDir,
    commitMessage: Data.CommitMessage,
    allDirs: NonEmptyVector[File],
    isText: Data.IsText,
    headers: Map[String, String],
    forcePush: Boolean = false,
    treeBatchConfig: Data.TreeBatchConfig = defaultTreeBatchConfig,
    maxRateLimitWait: Data.MaxRateLimitWait = defaultMaxRateLimitWait,
  )(implicit githubConfig: GithubConfig): F[Either[GitHubError, Option[Ref]]] = (for {
    github <- EitherT.rightT[F, GitHubError](
                GithubClient[F](withReadable422(client), gitHubRepoWithAuth.accessToken.map(_.accessToken))
              )
    commitInfo = Data.CommitInfo(gitHubRepoWithAuth.gitHubRepo, branch, commitMessage)
    allFiles  <- EitherT(FileF.getAllFiles(allDirs.toVector))
                   .leftMap(GitHubError.fileHandling("getting all files to update commit dir"))
                   .log(
                     err => error(GitHubError.render(err)),
                     files => {
                       val message =
                         if (files.isEmpty)
                           s"No files in ${baseDir.baseDir.getCanonicalPath} so skip committing"
                         else
                           files.mkString("[\n  ", "\n  ", "\n]")
                       debug(s"Files to commit: $message")
                     },
                   )
    refCommit <- updateCommitFiles(
                   github,
                   commitInfo,
                   baseDir,
                   allFiles,
                   isText,
                   none[Data.CommitSha],
                   headers,
                   treeBatchConfig,
                   maxRateLimitWait,
                 )
    headRef   <-
      refCommit.traverse(commitSha =>
        updateHead(github, gitHubRepoWithAuth.gitHubRepo, branch, commitSha, headers, forcePush, maxRateLimitWait)
      )
  } yield headRef).value

  def commitAndPush[F[_]: Fx: Monad: Log: Temporal: Concurrent](
    client: Client[F],
    gitHubRepoWithAuth: Data.GitHubRepoWithAuth,
    branch: Data.Branch,
    baseDir: Data.BaseDir,
    commitMessage: Data.CommitMessage,
    allDirs: NonEmptyVector[File],
    isText: Data.IsText,
    headers: Map[String, String],
    forcePush: Boolean = false,
    treeBatchConfig: Data.TreeBatchConfig = defaultTreeBatchConfig,
    maxRateLimitWait: Data.MaxRateLimitWait = defaultMaxRateLimitWait,
  )(gitHubApiConfig: GitHubApiConfig): F[Either[GitHubError, Option[Ref]]] = {
    implicit val githubConfig: GithubConfig = GitHubApiConfig.toGithubConfig(gitHubApiConfig)
    commitAndPush0(
      client,
      gitHubRepoWithAuth,
      branch,
      baseDir,
      commitMessage,
      allDirs,
      isText,
      headers,
      forcePush,
      treeBatchConfig,
      maxRateLimitWait,
    )
  }

  /** Returns `false` only if GitHub returns `404`. Any other failure is an error,
    * because then it is not known whether the branch exists.
    */
  @SuppressWarnings(Array("org.wartremover.warts.ImplicitParameter"))
  def doesBranchExist[F[_]: Fx: Monad: Temporal: Log](
    client: Client[F],
    gitHubRepoWithAuth: Data.GitHubRepoWithAuth,
    branch: Data.Branch,
    maxRateLimitWait: Data.MaxRateLimitWait,
  )(implicit githubConfig: GithubConfig): F[Either[GitHubError, Boolean]] = {
    import github4s.Decoders.*
    val httpClient =
      HttpClient[F](client, githubConfig, new StaticAccessToken[F](gitHubRepoWithAuth.accessToken.map(_.accessToken)))
    EitherT(
      sendWithRetry(s"checking the '${branch.branch}' branch", maxRateLimitWait)(
        httpClient
          .get[Branch](
            s"repos/${gitHubRepoWithAuth.gitHubRepo.org.org}/${gitHubRepoWithAuth.gitHubRepo.repo.repo}/branches/${branch.branch}",
          )
      )
    ).subflatMap { response =>
      if (response.statusCode === 404)
        false.asRight[GitHubError]
      else
        response.result.bimap(GitHubError.requestFailure, _.name === branch.branch)
    }.value
  }

}
