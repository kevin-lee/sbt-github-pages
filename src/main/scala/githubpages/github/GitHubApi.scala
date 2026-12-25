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

import java.io.File
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.Base64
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

  /* The wait before each retry. A request is sent at most `retryDelays.length + 1` times. */
  private val retryDelays: List[FiniteDuration] = List(2.seconds, 4.seconds, 8.seconds)

  /* GitHub's message is "Sorry, your request timed out. ..." */
  private def isRequestTimedOut(error: GHError): Boolean = error match {
    case GHError.UnprocessableEntityError(message, _) => message.contains("request timed out")
    case _ => false
  }

  private def isRetryable(statusCode: Int, error: GHError): Boolean = statusCode >= 500 || isRequestTimedOut(error)

  /** Sends the request, and sends it again if GitHub returns `5xx` or `422` (request timed out).
    * Every request of this object is safe to repeat. A repeated blob or tree has the same SHA,
    * a repeated commit is not used by any branch, and a repeated branch update sets the same commit.
    */
  private def sendWithRetry[F[_]: Fx: Temporal: Log, A](
    description: String
  )(request: F[GHResponse[A]]): F[GHResponse[A]] =
    retryDelays.zipWithIndex.foldRight(request) {
      case ((delay, index), nextTry) =>
        request.flatMap { response =>
          response.result match {
            case Left(err) if isRetryable(response.statusCode, err) =>
              pureOf(err)
                .log(err =>
                  warn(
                    s"GitHub failed when $description (status code: ${response.statusCode.toString}). " +
                      s"Trying again in ${delay.toString} (retry ${(index + 1).toString}/${retryDelays.length.toString}). " +
                      GitHubError.render(GitHubError.requestFailure(err))
                  )
                ) *> Temporal[F].sleep(delay) *> nextTry

            case Left(_) | Right(_) =>
              pureOf(response)
          }
        }
    }

  private def sendRequest[F[_]: Fx: Temporal: Log, A](
    description: String
  )(request: F[GHResponse[A]]): EitherT[F, GitHubError, A] =
    EitherT(sendWithRetry(description)(request).map(_.result.leftMap(GitHubError.requestFailure)))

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
  ): EitherT[F, GitHubError, Ref] =
    sendRequest(s"getting the '${branch.branch}' branch")(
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
  ): EitherT[F, GitHubError, Ref] =
    sendRequest(s"updating the '${branch.branch}' branch")(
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
  ): EitherT[F, GitHubError, Option[RefCommit]] =
    commitSha.flatTraverse(sha =>
      sendRequest(s"getting the commit ${sha.commitSha}")(
        github.gitData.getCommit(gitHubRepo.org.org, gitHubRepo.repo.repo, sha.commitSha, headers)
      ).map(Option(_))
    )

  /** Gets the SHAs of all the files in the commit, so a file with one of these SHAs does not need an upload.
    * It returns an empty set if GitHub does not return the tree, for example for a commit with no file,
    * because the publish can continue without the SHAs. Then all the files are uploaded.
    * If GitHub truncates a very large tree, only the files that are not in the result are uploaded.
    */
  private def fetchBlobShas[F[_]: Fx: Monad: Temporal: Log](
    github: GithubAPIs[F],
    gitHubRepo: Data.GitHubRepo,
    commitSha: Data.CommitSha,
    headers: Map[String, String],
  ): F[Set[Data.BlobSha]] =
    sendRequest(s"getting the files of the commit ${commitSha.commitSha}")(
      github
        .gitData
        .getTree(gitHubRepo.org.org, gitHubRepo.repo.repo, commitSha.commitSha, recursive = true, headers)
    )
      .log(
        err =>
          warn(
            s"Could not get the files of the commit ${commitSha.commitSha}, so all the files will be uploaded. " +
              GitHubError.render(err)
          ),
        tree => debug(s"The commit ${commitSha.commitSha} has ${tree.tree.length.toString} tree entries"),
      )
      .fold(
        _ => Set.empty[Data.BlobSha],
        _.tree.collect { case entry if entry.`type` === blobType => Data.BlobSha(entry.sha) }.toSet,
      )

  private def createTreeDataList[F[_]: Fx: Monad: Temporal: Log](
    github: GithubAPIs[F],
    gitHubRepo: Data.GitHubRepo,
    baseDir: Data.BaseDir,
    files: List[File],
    isText: Data.IsText,
    blobShasOnBranch: Set[Data.BlobSha],
    headers: Map[String, String],
  ): EitherT[F, GitHubError, List[TreeData]] = {

    def treeDataWithBase64Encoding(
      github: GithubAPIs[F],
      gitHubRepo: Data.GitHubRepo,
      filePath: String,
      bytes: Array[Byte],
      headers: Map[String, String],
    ): EitherT[F, GitHubError, TreeData] =
      for {
        githubWithRateLimit <- githubWithAbuseRateLimit(github).rightT
        response            <- sendRequest(s"uploading $filePath")(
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
                                 .map(refInfo => TreeDataSha(filePath, blobMode, blobType, refInfo.sha): TreeData)
      } yield response

    def createTreeData(
      github: GithubAPIs[F],
      gitHubRepo: Data.GitHubRepo,
      file: File,
      filePath: String,
      bytes: Array[Byte],
      isText: Data.IsText,
      headers: Map[String, String],
    ): EitherT[F, GitHubError, TreeData] = {
      val blobSha = gitBlobSha(bytes)
      if (blobShasOnBranch.contains(blobSha))
        pureOf(TreeDataSha(filePath, blobMode, blobType, blobSha.blobSha): TreeData).rightT[GitHubError]
      else if (isText(file, bytes))
        pureOf(TreeDataBlob(filePath, blobMode, blobType, new String(bytes, StandardCharsets.UTF_8)): TreeData)
          .rightT[GitHubError]
      else
        treeDataWithBase64Encoding(github, gitHubRepo, filePath, bytes, headers)
    }

    def processFile(
      github: GithubAPIs[F],
      gitHubRepo: Data.GitHubRepo,
      baseDir: Data.BaseDir,
      file: File,
      isText: Data.IsText,
      headers: Map[String, String],
    ): EitherT[F, GitHubError, TreeData] =
      for {
        filePath <- EitherT(FileF.relativePathOf(baseDir.baseDir, file))
                      .leftMap(
                        GitHubError.fileHandling(
                          s"getting relative path to process {file: $file} with {baseDir: ${baseDir.baseDir}}"
                        )
                      )
        bytes    <- EitherT(FileF.readBytesFromFile(file, FileF.BufferSize(2048)))
                      .leftMap(
                        GitHubError.fileHandling(
                          s"reading bytes from [file: $file] with BufferSize(2048)"
                        )
                      )
        treeData <- createTreeData(github, gitHubRepo, file, filePath, bytes, isText, headers)
      } yield treeData

    files.traverse(file => processFile(github, gitHubRepo, baseDir, file, isText, headers))
  }

  private def createTree[F[_]: Fx: Temporal: Monad: Log](
    github: GithubAPIs[F],
    gitHubRepo: Data.GitHubRepo,
    baseTreeSha: Option[String],
    treeData: List[TreeData],
    headers: Map[String, String],
  ): EitherT[F, GitHubError, TreeResult] =
    for {
      githubWithRateLimit <- githubWithAbuseRateLimit(github).rightT
      response            <- sendRequest("creating the tree")(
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
  ): EitherT[F, GitHubError, TreeResult] = {
    val batches     = batchTreeData(treeData, treeBatchConfig)
    val batchNumber = batches.length
    batches
      .zipWithIndex
      .foldLeftM(none[TreeResult]) {
        case (previousTree, (batch, index)) =>
          createTree(github, gitHubRepo, previousTree.map(_.sha).orElse(baseTreeSha), batch.toList, headers)
            .log(
              _ =>
                error(
                  s"Creating the tree failed at batch ${index + 1}/$batchNumber (${batch.length} entries). " +
                    "If GitHub says the request timed out, try smaller values for " +
                    "gitHubPagesPublishTreeBatchMaxEntries and gitHubPagesPublishTreeBatchMaxBytes."
                ),
              tree =>
                debug(
                  s"Created the tree for batch ${index + 1}/$batchNumber (${batch.length} entries) - tree sha: ${tree.sha}"
                ),
            )
            .map(_.some)
      }
      .flatMap(
        _.fold(createTree(github, gitHubRepo, baseTreeSha, List.empty[TreeData], headers))(tree =>
          pureOf(tree).rightT[GitHubError]
        )
      )
  }

  private def createCommit[F[_]: Fx: Monad: Temporal: Log](
    github: GithubAPIs[F],
    gitHubRepo: Data.GitHubRepo,
    commitMessage: Data.CommitMessage,
    treeResultSha: Data.TreeResultSha,
    parentCommitSha: Data.CommitSha,
    headers: Map[String, String],
  ): EitherT[F, GitHubError, RefCommit] =
    for {
      githubWithRateLimit <- githubWithAbuseRateLimit(github).rightT
      response            <- sendRequest("creating the commit")(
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
  ): EitherT[F, GitHubError, Option[Data.CommitSha]] =
    if (allFiles.isEmpty) {
      pureOf(commitSha).rightT[GitHubError]
    } else {
      for {
        parentCommitSha     <-
          commitSha.fold(
            fetchHeadCommit(github, commitInfo.gitHubRepo, commitInfo.branch, headers)
              .map(ref => Data.CommitSha(ref.`object`.sha))
          )(sha => pureOf(sha).rightT[GitHubError])
        maybeBaseTreeCommit <- findBaseTreeCommit(github, commitInfo.gitHubRepo, commitSha, headers)
        maybeBaseTreeCommitSha = maybeBaseTreeCommit.map(_.tree.sha)
        blobShasOnBranch <- EitherT.liftF(fetchBlobShas(github, commitInfo.gitHubRepo, parentCommitSha, headers))
        treeDataList     <- createTreeDataList(
                              github,
                              commitInfo.gitHubRepo,
                              baseDir,
                              allFiles.toList,
                              isText,
                              blobShasOnBranch,
                              headers,
                            )
        treeResult       <- createTreeIncrementally(
                              github,
                              commitInfo.gitHubRepo,
                              maybeBaseTreeCommitSha,
                              treeDataList,
                              treeBatchConfig,
                              headers,
                            )
        refCommit        <- createCommit(
                              github,
                              commitInfo.gitHubRepo,
                              commitInfo.commitMessage,
                              Data.TreeResultSha.fromTreeResult(treeResult),
                              parentCommitSha,
                              headers,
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
                 )
    headRef   <- refCommit.traverse(commitSha =>
                   updateHead(github, gitHubRepoWithAuth.gitHubRepo, branch, commitSha, headers, forcePush)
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
    )
  }

  @SuppressWarnings(Array("org.wartremover.warts.ImplicitParameter"))
  def doesBranchExist[F[_]: Fx: Monad: Temporal: Log](
    client: Client[F],
    gitHubRepoWithAuth: Data.GitHubRepoWithAuth,
    branch: Data.Branch,
  )(implicit githubConfig: GithubConfig): F[Boolean] = {
    import github4s.Decoders.*
    val httpClient =
      HttpClient[F](client, githubConfig, new StaticAccessToken[F](gitHubRepoWithAuth.accessToken.map(_.accessToken)))
    (for {
      branchResponse <-
        sendWithRetry(s"checking the '${branch.branch}' branch")(
          httpClient
            .get[Branch](
              s"repos/${gitHubRepoWithAuth.gitHubRepo.org.org}/${gitHubRepoWithAuth.gitHubRepo.repo.repo}/branches/${branch.branch}",
            )
        )
          .rightT[GHError]
      result         <- branchResponse.result.eitherT[F]
    } yield result.name === branch.branch).getOrElse(false)
  }

}
