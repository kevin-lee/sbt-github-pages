package githubpages.github

import cats.*
import cats.data.{EitherT, NonEmptyList, NonEmptyVector}
import cats.effect.{Concurrent, Temporal}
import cats.syntax.all.*
import effectie.core.Fx
import effectie.syntax.all.*
import extras.cats.syntax.either.*
import filef.FileF
import github4s.algebras.GithubAPIs
import github4s.domain.*
import github4s.http.HttpClient
import github4s.interpreters.StaticAccessToken
import github4s.{GHError, GHResponse, GithubClient, GithubConfig}
import githubpages.github.Data.{CommitInfo, GitHubApiConfig}
import io.circe.syntax.*
import io.circe.{Json, Printer}
import loggerf.core.Log
import loggerf.syntax.all.*
import org.http4s.client.Client

import java.io.File
import java.nio.charset.StandardCharsets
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

  /*
   * https://docs.github.com/en/rest/overview/resources-in-the-rest-api#abuse-rate-limits
   */
  private def githubWithAbuseRateLimit[F[_]: Temporal](github: GithubAPIs[F]): F[GithubAPIs[F]] =
    Temporal[F].sleep(1.second).as(github)

  private def fetchHeadCommit[F[_]: Fx: Monad](
    github: GithubAPIs[F],
    gitHubRepo: Data.GitHubRepo,
    branch: Data.Branch,
    headers: Map[String, String],
  ): EitherT[F, GitHubError, Ref] =
    EitherT(
      processResponse(
        github
          .gitData
          .getReference(
            gitHubRepo.org.org,
            gitHubRepo.repo.repo,
            s"heads/${branch.branch}",
            pagination = none,
            headers,
          )
      )
    ).subflatMap { refs =>
      refs
        .find(_.ref === s"refs/heads/${branch.branch}")
        .toRight(GitHubError.branchNotFound(gitHubRepo, branch))
    }

  private def updateHead[F[_]: Fx: Monad](
    github: GithubAPIs[F],
    gitHubRepo: Data.GitHubRepo,
    branch: Data.Branch,
    commitSha: Data.CommitSha,
    headers: Map[String, String],
    force: Boolean,
  ): EitherT[F, GitHubError, Ref] =
    EitherT(
      processResponse(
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
    )

  private def processResponse[F[_]: Fx: Functor, A](
    response: F[GHResponse[A]]
  ): F[Either[GitHubError, A]] =
    response.map(
      _.result.leftMap(err => GitHubError.requestFailure(err))
    )

  private def findBaseTreeCommit[F[_]: Fx: Monad](
    github: GithubAPIs[F],
    gitHubRepo: Data.GitHubRepo,
    commitSha: Option[Data.CommitSha],
    headers: Map[String, String],
  ): EitherT[F, GitHubError, Option[RefCommit]] =
    commitSha.flatTraverse(sha =>
      EitherT(
        processResponse(
          github.gitData.getCommit(gitHubRepo.org.org, gitHubRepo.repo.repo, sha.commitSha, headers)
        )
      ).map(Option(_))
    )

  private def createTreeDataList[F[_]: Fx: Monad: Temporal](
    github: GithubAPIs[F],
    gitHubRepo: Data.GitHubRepo,
    baseDir: Data.BaseDir,
    files: List[File],
    isText: Data.IsText,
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
        response            <- processResponse(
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
                                 .eitherT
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
    ): EitherT[F, GitHubError, TreeData] =
      if (isText(file, bytes))
        pureOf(TreeDataBlob(filePath, blobMode, blobType, new String(bytes, StandardCharsets.UTF_8)): TreeData)
          .rightT[GitHubError]
      else
        treeDataWithBase64Encoding(github, gitHubRepo, filePath, bytes, headers)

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

  private def createTree[F[_]: Fx: Temporal: Monad](
    github: GithubAPIs[F],
    gitHubRepo: Data.GitHubRepo,
    baseTreeSha: Option[String],
    treeData: List[TreeData],
    headers: Map[String, String],
  ): EitherT[F, GitHubError, TreeResult] =
    for {
      githubWithRateLimit <- githubWithAbuseRateLimit(github).rightT
      response            <- EitherT(
                               processResponse(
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

  private def createCommit[F[_]: Fx: Monad: Temporal](
    github: GithubAPIs[F],
    gitHubRepo: Data.GitHubRepo,
    commitMessage: Data.CommitMessage,
    treeResultSha: Data.TreeResultSha,
    parentCommitSha: Data.CommitSha,
    headers: Map[String, String],
  ): EitherT[F, GitHubError, RefCommit] =
    for {
      githubWithRateLimit <- githubWithAbuseRateLimit(github).rightT
      response            <- EitherT(
                               processResponse(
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
        treeDataList <- createTreeDataList(github, commitInfo.gitHubRepo, baseDir, allFiles.toList, isText, headers)
        treeResult   <- createTreeIncrementally(
                          github,
                          commitInfo.gitHubRepo,
                          maybeBaseTreeCommitSha,
                          treeDataList,
                          treeBatchConfig,
                          headers,
                        )
        refCommit    <- createCommit(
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
    github <- EitherT.rightT[F, GitHubError](GithubClient[F](client, gitHubRepoWithAuth.accessToken.map(_.accessToken)))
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
  def doesBranchExist[F[_]: Fx: Monad: Concurrent](
    client: Client[F],
    gitHubRepoWithAuth: Data.GitHubRepoWithAuth,
    branch: Data.Branch,
  )(implicit githubConfig: GithubConfig): F[Boolean] = {
    import github4s.Decoders.*
    val httpClient =
      HttpClient[F](client, githubConfig, new StaticAccessToken[F](gitHubRepoWithAuth.accessToken.map(_.accessToken)))
    (for {
      branchResponse <-
        httpClient
          .get[Branch](
            s"repos/${gitHubRepoWithAuth.gitHubRepo.org.org}/${gitHubRepoWithAuth.gitHubRepo.repo.repo}/branches/${branch.branch}",
          )
          .rightT[GHError]
      result         <- branchResponse.result.eitherT[F]
    } yield result.name === branch.branch).getOrElse(false)
  }

}
