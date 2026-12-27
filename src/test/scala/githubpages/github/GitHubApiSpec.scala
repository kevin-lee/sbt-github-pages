package githubpages.github

import cats.data.{NonEmptyList, NonEmptyVector}
import cats.effect.testkit.TestControl
import cats.effect.unsafe.implicits.global
import cats.effect.{IO, Ref}
import cats.syntax.all.*
import effectie.instances.ce3.fx.ioFx
import filef.FileError
import github4s.{GHError, GithubConfig}
import github4s.domain.{Ref as GitRef, *}
import githubpages.github.FakeGitHubServer.{LogEntry, State}
import hedgehog.*
import hedgehog.runner.*
import io.circe.Json
import io.circe.parser.parse
import loggerf.Level
import loggerf.logger.CanLog
import org.http4s.circe.*
import org.http4s.{Response, Status, Uri}
import org.http4s.ember.core.EmberException
import org.typelevel.ci.CIString
// `import hedgehog.*` brings `hedgehog.sbt` into scope, which shadows the root `sbt` package.
import _root_.sbt.io.IO as SbtIo

import java.io.{File, IOException}
import java.net.{ConnectException, UnknownHostException}
import java.nio.channels.ClosedChannelException
import java.nio.file.{Files, Paths}
import java.time.Instant
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.{AtomicInteger, AtomicReference}
import javax.net.ssl.SSLException
import scala.concurrent.duration.*
import scala.util.{Failure, Try}

/** @author Kevin Lee
  * @since 2026-12-04
  */
object GitHubApiSpec extends Properties {

  override def tests: List[Test] = List(
    example(
      "commitAndPush0 sends text files inline and other files as blobs, then commits and updates the branch",
      testCommitAndPushSmallSite,
    ),
    example("commitAndPush0 sends no request and returns None when there is no file", testCommitAndPushNoFile),
    example("commitAndPush0 passes forcePush to the update reference request", testCommitAndPushForcePush),
    example(
      "commitAndPush0 returns GitHub's message when GitHub rejects the tree as too large (#290)",
      testCommitAndPushTreeTooLarge,
    ),
    /* #290: Build the tree incrementally { */
    property("batchTreeData keeps every tree entry in the same order", testBatchTreeDataKeepsOrder),
    property("batchTreeData puts at most maxEntries entries in each batch", testBatchTreeDataMaxEntries),
    property(
      "batchTreeData keeps each batch within maxBytes unless the batch has only one entry",
      testBatchTreeDataMaxBytes,
    ),
    property("batchTreeData starts a new batch only when the next entry does not fit", testBatchTreeDataIsGreedy),
    property("batchTreeData treats maxEntries less than 1 as 1", testBatchTreeDataMaxEntriesLessThanOne),
    property(
      "batchTreeData puts each entry in its own batch when maxBytes is less than 1",
      testBatchTreeDataMaxBytesLessThanOne,
    ),
    property(
      "batchTreeData keeps the real JSON request body of each batch within maxBytes unless the batch has only one entry",
      testBatchTreeDataRealRequestBodyWithinMaxBytes,
    ),
    example("treeDataSize counts the JSON of a blob entry with plain text", testTreeDataSizePlainText),
    example("treeDataSize counts the escaped JSON of quotes, backslashes and newlines", testTreeDataSizeEscapedText),
    example("treeDataSize counts a control character as its 6-byte JSON escape", testTreeDataSizeControlCharacter),
    example("treeDataSize counts multi-byte characters in UTF-8 bytes, not chars", testTreeDataSizeMultiByte),
    example("treeDataSize counts the JSON of a sha entry", testTreeDataSizeSha),
    example(
      "commitAndPush0 creates the tree in batches and each batch uses the previous tree as its base_tree",
      testCommitAndPushInBatches,
    ),
    example(
      "commitAndPush0 succeeds when GitHub rejects a large tree request but each batch is small enough (#290)",
      testCommitAndPushTooManyEntriesFixedByBatching,
    ),
    example(
      "commitAndPush0 succeeds when GitHub rejects a large tree request body but each batch is small enough (#290)",
      testCommitAndPushTooManyBytesFixedByBatching,
    ),
    example("commitAndPush0 stops and returns the error when a tree batch fails", testCommitAndPushBatchFails),
    /* } #290: Build the tree incrementally */
    /* #295: Skip unchanged files and retry failed requests { */
    example(
      "gitBlobSha returns the same SHA as `git hash-object`",
      testGitBlobSha,
    ),
    example(
      "commitAndPush0 uploads only new and changed files and reuses the SHA of unchanged files",
      testSkipUnchangedFiles,
    ),
    example(
      "commitAndPush0 uploads no file but still commits when nothing changed",
      testNothingChanged,
    ),
    example(
      "commitAndPush0 does not upload a renamed file",
      testRenamedFile,
    ),
    example(
      "commitAndPush0 does not reuse the SHA of a branch entry that is not a blob",
      testNonBlobEntryIsNotReused,
    ),
    example(
      "commitAndPush0 uploads the files that a truncated branch tree does not show",
      testTruncatedBranchTree,
    ),
    example(
      "commitAndPush0 uploads all files when it cannot get the branch tree",
      testBranchTreeNotAvailable,
    ),
    example(
      "commitAndPush0 retries each request when GitHub returns 502",
      testRetryServerError,
    ),
    example(
      "commitAndPush0 stops after 3 retries with a longer wait before each retry",
      testRetryGivesUp,
    ),
    example(
      "commitAndPush0 retries the tree request after a 422 (request timed out)",
      testRetryTreeTimeout,
    ),
    example(
      "commitAndPush0 does not retry a 422 for another reason",
      testNoRetryForOther422,
    ),
    example(
      "commitAndPush0 does not retry a 403",
      testNoRetryForForbidden,
    ),
    example(
      "commitAndPush0 keeps the error of a 422 that is not a JSON object",
      testNoRetryFor422WithoutJson,
    ),
    example(
      "doesBranchExist checks whether the branch exists",
      testDoesBranchExist,
    ),
    example(
      "doesBranchExist retries when GitHub returns 502",
      testDoesBranchExistRetry,
    ),
    /* } #295: Skip unchanged files and retry failed requests */
    /* #298: Retry after a connection failure, a client timeout or a rate limit response { */
    example("commitAndPush0 retries each request after a connection failure", testRetryConnectionFailure),
    example("commitAndPush0 retries after each kind of connection failure and timeout", testRetryKindsOfFailure),
    example("commitAndPush0 retries when the connection is lost in the middle of a response", testRetryLostInBody),
    example(
      "commitAndPush0 returns ConnectionFailure after 3 retries with a longer wait before each retry",
      testConnectionFailureGivesUp,
    ),
    example("commitAndPush0 does not retry another exception", testNoRetryForOtherException),
    example("commitAndPush0 waits for retry-after when it gets a 403 or a 429", testRetryAfter),
    example("commitAndPush0 retries each request after a rate limit response", testRetryRateLimitEachRequest),
    example("commitAndPush0 waits until x-ratelimit-reset when x-ratelimit-remaining is 0", testRateLimitReset),
    example("commitAndPush0 uses retry-after before x-ratelimit-reset", testRetryAfterBeforeReset),
    example(
      "commitAndPush0 waits 1, 2 and 4 minutes and gives up when a 429 does not say how long to wait",
      testRateLimitWithoutHeaders,
    ),
    example("commitAndPush0 waits 1 minute after a 403 with only a rate limit message", testRateLimitMessageOnly),
    example("commitAndPush0 waits 1 minute when it cannot use the rate limit headers", testRateLimitUnusableHeaders),
    example("commitAndPush0 fails at once when GitHub asks for a wait that is too long", testRateLimitWaitTooLong),
    example("commitAndPush0 fails at once when retry-after is an extremely large number", testRetryAfterHuge),
    example("commitAndPush0 waits when GitHub asks for exactly the longest wait", testRateLimitWaitExactlyMax),
    example("commitAndPush0 adds up all the rate limit waits of one request", testRateLimitTotalWait),
    example("commitAndPush0 counts the rate limit waits for each request separately", testRateLimitWaitPerRequest),
    example("commitAndPush0 does not count the waits after connection failures", testConnectionWaitNotCounted),
    example("commitAndPush0 does not retry a 403 when x-ratelimit-remaining is not 0", testNoRetryForbiddenRemaining),
    example(
      "commitAndPush0 uploads no file when it cannot get the branch tree because of a rate limit or a lost connection",
      testBranchTreeStopsPublish,
    ),
    example("doesBranchExist retries after a connection failure and a rate limit", testDoesBranchExistRetryAll),
    example("doesBranchExist returns the error when it cannot check the branch", testDoesBranchExistErrors),
    example("doesBranchExist logs why and when it tries again", testRetryLog),
    /* } #298: Retry after a connection failure, a client timeout or a rate limit response */
    /* #296: Log the progress { */
    example(
      "commitAndPush0 uses the SHA of its own upload for each file and keeps the file order",
      testBlobShaOfEachFile
    ),
    example("commitAndPush0 logs the start of the blob uploads and every 10th and the last blob", testLogBlobProgress),
    example("commitAndPush0 logs the last blob only once when it is a 10th blob", testLogBlobProgressLastIsTenth),
    example("commitAndPush0 logs a single file to upload", testLogSingleFile),
    example("commitAndPush0 counts only the files that need an upload", testLogBlobProgressOnlyUploads),
    example("commitAndPush0 logs that there is no file to upload as a blob", testLogNoBlob),
    example("commitAndPush0 logs the path of the file with the error when an upload fails", testLogBlobFailure),
    example("commitAndPush0 uploads no file when it cannot read one of the files", testUnreadableFile),
    example("commitAndPush0 logs the tree batches at info level and each tree sha at debug level", testLogTreeBatches),
    example(
      "commitAndPush0 logs the finished batches and the failed batch when a batch fails",
      testLogTreeBatchFailure
    ),
    /* } #296: Log the progress */
    /* #303: Check the details of the requests { */
    example("commitAndPush0 sends the access token with every request", testAccessTokenOfEveryRequest),
    example("commitAndPush0 sends the user agent sbt-github-pages with every request", testUserAgentOfEveryRequest),
    example("doesBranchExist sends the access token", testDoesBranchExistAccessToken),
    example("commitAndPush uses the base URL and the headers of the GitHubApiConfig", testCommitAndPushGitHubApiConfig),
    example("commitAndPush0 sends the bytes of a file as a base64 blob", testBlobRequestBody),
    example("commitAndPush0 adds each file to the tree as a normal file", testTreeEntryModeAndType),
    example("commitAndPush0 sends multi-byte characters of a UTF-8 text file unchanged", testMultiByteText),
    example("commitAndPush0 retries when GitHub returns 500", testRetryInternalServerError),
    example(
      "commitAndPush0 waits 1 second before each blob request, each tree request and the commit request",
      testWaitBeforeEachRequest,
    ),
    example(
      "doesBranchExist returns false when GitHub returns a branch with a different name",
      testDoesBranchExistOtherName,
    ),
    example("commitAndPush0 returns BranchNotFound when GitHub returns only other branches", testOnlyOtherBranches),
    example("commitAndPush0 changes nothing on GitHub when GitHub returns 404 for the branch", testBranchNotFound),
    example("commitAndPush0 logs one warning when it cannot get the branch tree", testLogBranchTreeNotAvailable),
    example("commitAndPush0 uploads no file when one of the files is outside the baseDir", testFileOutsideBaseDir),
    /* } #303: Check the details of the requests */
    /* #307: Keep the bytes of a text file that is not UTF-8 { */
    example("commitAndPush0 keeps the bytes of a large text file that is not UTF-8", testLargeNonUtf8Text),
    example("commitAndPush0 uploads a small text file that is not UTF-8 as a base64 blob", testSmallNonUtf8Text),
    property("decodeUtf8 returns the text of valid UTF-8 bytes", testDecodeUtf8Valid),
    property("decodeUtf8 returns only a text that has the same bytes in UTF-8", testDecodeUtf8KeepsBytes),
    example("decodeUtf8 returns a text for special but valid UTF-8 bytes", testDecodeUtf8SpecialValid),
    example("decodeUtf8 returns None for each kind of invalid UTF-8 bytes", testDecodeUtf8Invalid),
    /* } #307: Keep the bytes of a text file that is not UTF-8 */
    /* #313: Remove the code that never runs { */
    example("commitAndPush0 sends no request and logs the folder when a folder does not exist", testMissingDir),
    /* } #313: Remove the code that never runs */
    /* #329: Accept a file of exactly gitHubPagesAcceptedTextMaxLength bytes as text { */
    example(
      "commitAndPush0 sends a text file of exactly the max length inline and uploads a longer one as a blob",
      testTextFileOfMaxLength,
    ),
    /* } #329: Accept a file of exactly gitHubPagesAcceptedTextMaxLength bytes as text */
    /* #335: Publish a link under its own name { */
    example("commitAndPush0 publishes a link under its own name with the content of its target", testLinks),
    example("commitAndPush0 uploads no file when a link leads outside the baseDir", testLinkOutsideBaseDir),
    /* } #335: Publish a link under its own name */
  )

  implicit val canLog: CanLog = FakeGitHubServer.noOpCanLog

  implicit val githubConfig: GithubConfig = GithubConfig.default

  private val isText: Data.IsText = GitHubApi.buildIsText(GitHubApi.defaultBlobConfig)

  /* Creates the files under the dir and returns their relative paths. */
  private def writeFiles(baseDir: File, files: List[(String, Array[Byte])]): List[String] =
    files.map {
      case (relativePath, content) =>
        val file = new File(baseDir, relativePath)
        SbtIo.write(file, content)
        relativePath
    }

  private def allDirs(baseDir: File): NonEmptyVector[File] = {
    val subDirs = _root_.sbt.io.Path.allSubpaths(baseDir).map(_._1).filter(_.isDirectory).toVector
    NonEmptyVector(baseDir, subDirs)
  }

  private def runCommitAndPush(
    config: FakeGitHubServer.Config,
    baseDir: File,
    forcePush: Boolean,
    treeBatchConfig: Data.TreeBatchConfig = GitHubApi.defaultTreeBatchConfig,
    maxRateLimitWait: Data.MaxRateLimitWait = GitHubApi.defaultMaxRateLimitWait,
    log: CanLog = FakeGitHubServer.noOpCanLog,
    otherDirs: Vector[File] = Vector.empty,
  ): (Either[GitHubError, Option[GitRef]], State) = {
    implicit val canLog: CanLog = log
    val program                 = for {
      state      <- Ref.of[IO, State](State.empty)
      result     <- GitHubApi.commitAndPush0[IO](
                      FakeGitHubServer.client(config, state),
                      Data.GitHubRepoWithAuth(
                        Data.GitHubRepo(Data.GitHubRepo.Org(config.org), Data.GitHubRepo.Repo(config.repo)),
                        Data.GitHubRepoWithAuth.AccessToken("test-token").some,
                      ),
                      Data.Branch(config.branch),
                      Data.BaseDir(baseDir),
                      Data.CommitMessage("Test commit"),
                      allDirs(baseDir).appendVector(otherDirs),
                      isText,
                      GitHubApi.essentialHeaders,
                      forcePush,
                      treeBatchConfig,
                      maxRateLimitWait,
                    )
      finalState <- state.get
    } yield (result, finalState)

    /* TestControl runs the program with a virtual clock so the 1-second sleep before each request takes no real time. */
    TestControl.executeEmbed(program).unsafeRunSync()
  }

  private def treeEntryPaths(treeRequests: List[NewTreeRequest]): List[String] =
    treeRequests.flatMap(_.tree.map(_.path))

  private val smallTextContent: Array[Byte] = "<html><body>Hello</body></html>".getBytes("UTF-8")
  private val binaryContent: Array[Byte]    = Array[Byte](0, 1, 2, 3, -1, -2)

  def testCommitAndPushSmallSite: Result =
    SbtIo.withTemporaryDirectory { baseDir =>
      val config = FakeGitHubServer.Config.default
      writeFiles(
        baseDir,
        List(
          "index.html"      -> smallTextContent,
          "css/style.css"   -> "body { color: red; }".getBytes("UTF-8"),
          "images/logo.png" -> binaryContent,
        ),
      )

      val (result, state) = runCommitAndPush(config, baseDir, forcePush = false)

      (for {
        treeRequests   <- FakeGitHubServer.treeRequests(state)
        commitRequests <- FakeGitHubServer.commitRequests(state)
        updateRequests <- FakeGitHubServer.updateReferenceRequests(state)
      } yield (treeRequests, commitRequests, updateRequests)) match {
        case Right((treeRequests, commitRequests, updateRequests)) =>
          val textEntries   = treeRequests.flatMap(_.tree.collect { case t: TreeDataBlob => t })
          val binaryEntries = treeRequests.flatMap(_.tree.collect { case t: TreeDataSha => t })
          Result.all(
            List(
              result.map(_.map(_.`object`.sha)) ==== Right(FakeGitHubServer.commitSha(1).some),
              (treeRequests.length ==== 1).log("It should send exactly one tree request"),
              treeRequests.map(_.base_tree) ==== List(none[String]),
              treeEntryPaths(treeRequests).sorted ==== List("css/style.css", "images/logo.png", "index.html"),
              textEntries.map(t => (t.path, t.content)).sorted ==== List(
                "css/style.css" -> "body { color: red; }",
                "index.html"    -> "<html><body>Hello</body></html>",
              ),
              binaryEntries.map(t => (t.path, t.sha)) ==== List("images/logo.png" -> FakeGitHubServer.blobSha(1)),
              FakeGitHubServer.blobRequestCount(state) ==== 1,
              commitRequests.map(c => (c.message, c.tree, c.parents)) ==== List(
                ("Test commit", FakeGitHubServer.treeSha(1), List(config.headSha))
              ),
              updateRequests ==== List(UpdateReferenceRequest(FakeGitHubServer.commitSha(1), force = false)),
            )
          )

        case Left(err) =>
          Result.failure.log(s"Failed to decode the recorded requests: $err")
      }
    }

  def testCommitAndPushNoFile: Result =
    SbtIo.withTemporaryDirectory { baseDir =>
      val (result, state) = runCommitAndPush(FakeGitHubServer.Config.default, baseDir, forcePush = false)
      Result.all(
        List(
          result.map(_.map(_.`object`.sha)) ==== Right(none[String]),
          state.requests ==== Vector.empty[FakeGitHubServer.RecordedRequest],
        )
      )
    }

  def testCommitAndPushForcePush: Result =
    SbtIo.withTemporaryDirectory { baseDir =>
      writeFiles(baseDir, List("index.html" -> smallTextContent))
      val (result, state) = runCommitAndPush(FakeGitHubServer.Config.default, baseDir, forcePush = true)
      Result.all(
        List(
          result.map(_.map(_.`object`.sha)) ==== Right(FakeGitHubServer.commitSha(1).some),
          FakeGitHubServer.updateReferenceRequests(state) ==== Right(
            List(UpdateReferenceRequest(FakeGitHubServer.commitSha(1), force = true))
          ),
        )
      )
    }

  def testCommitAndPushTreeTooLarge: Result =
    SbtIo.withTemporaryDirectory { baseDir =>
      /* GitHub rejects any tree request with more than 2 entries. */
      val config = FakeGitHubServer.Config.default.copy(maxTreeEntries = 2)
      writeFiles(baseDir, (1 to 3).toList.map(n => s"page-$n.html" -> smallTextContent))

      val (result, state) = runCommitAndPush(config, baseDir, forcePush = false)

      Result.all(
        List(
          result.matchPattern {
            case Left(GitHubError.RequestFailure(GHError.UnprocessableEntityError(message, Nil)))
                 if message === FakeGitHubServer.treeTooLargeMessage =>
          },
          FakeGitHubServer.commitRequests(state) ==== Right(List.empty[NewCommitRequest]),
          FakeGitHubServer.updateReferenceRequests(state) ==== Right(List.empty[UpdateReferenceRequest]),
        )
      )
    }

  /* #290: Build the tree incrementally { */

  private def genTreeData: Gen[TreeData] =
    for {
      path    <- Gen.string(Gen.alphaNum, Range.linear(1, 30)).map(_ + ".html")
      isBlob  <- Gen.boolean
      content <- Gen.string(Gen.unicode, Range.linear(0, 200))
      sha     <- Gen.string(Gen.hexit, Range.singleton(40))
    } yield
      if (isBlob) TreeDataBlob(path, GitHubApi.blobMode, GitHubApi.blobType, content): TreeData
      else TreeDataSha(path, GitHubApi.blobMode, GitHubApi.blobType, sha): TreeData

  private def genNonEmptyList[A](genA: Gen[A], maxLength: Int): Gen[NonEmptyList[A]] =
    for {
      head <- genA
      tail <- genA.list(Range.linear(0, maxLength - 1))
    } yield NonEmptyList(head, tail)

  private def genTreeDataList: Gen[NonEmptyList[TreeData]] = genNonEmptyList(genTreeData, 100)

  private def genTreeBatchConfig: Gen[Data.TreeBatchConfig] =
    for {
      maxEntries <- Gen.int(Range.linear(1, 50))
      maxBytes   <- Gen.int(Range.linear(1, 5000))
    } yield Data.TreeBatchConfig(maxEntries, maxBytes)

  /* The size of the request body for the batch that batchTreeData uses. */
  private def batchSize(batch: NonEmptyList[TreeData]): Long =
    GitHubApi.treeRequestOverheadBytes.toLong + batch.toList.map(GitHubApi.treeDataSize(_).toLong).sum

  def testBatchTreeDataKeepsOrder: Property =
    for {
      treeData        <- genTreeDataList.log("treeData")
      treeBatchConfig <- genTreeBatchConfig.log("treeBatchConfig")
    } yield GitHubApi.batchTreeData(treeData, treeBatchConfig).flatten ==== treeData

  def testBatchTreeDataMaxEntries: Property =
    for {
      treeData        <- genTreeDataList.log("treeData")
      treeBatchConfig <- genTreeBatchConfig.log("treeBatchConfig")
    } yield {
      val batches = GitHubApi.batchTreeData(treeData, treeBatchConfig)
      Result.all(
        batches.toList.map(batch => Result.assert(batch.length <= treeBatchConfig.maxEntries).log(s"batch: $batch"))
      )
    }

  def testBatchTreeDataMaxBytes: Property =
    for {
      treeData        <- genTreeDataList.log("treeData")
      treeBatchConfig <- genTreeBatchConfig.log("treeBatchConfig")
    } yield {
      val batches = GitHubApi.batchTreeData(treeData, treeBatchConfig)
      Result.all(
        batches
          .toList
          .map(batch =>
            Result
              .assert(batch.length === 1 || batchSize(batch) <= treeBatchConfig.maxBytes.toLong)
              .log(s"batch size: ${batchSize(batch).toString}, batch: $batch")
          )
      )
    }

  def testBatchTreeDataIsGreedy: Property =
    for {
      treeData        <- genTreeDataList.log("treeData")
      treeBatchConfig <- genTreeBatchConfig.log("treeBatchConfig")
    } yield {
      val batches = GitHubApi.batchTreeData(treeData, treeBatchConfig)
      Result.all(
        batches.toList.zip(batches.tail).map {
          case (batch, nextBatch) =>
            val nextEntrySize = GitHubApi.treeDataSize(nextBatch.head).toLong
            Result
              .assert(
                batch.length === treeBatchConfig.maxEntries ||
                  batchSize(batch) + nextEntrySize > treeBatchConfig.maxBytes.toLong
              )
              .log(s"batch: $batch, nextBatch: $nextBatch")
        }
      )
    }

  def testBatchTreeDataMaxEntriesLessThanOne: Property =
    for {
      treeData   <- genTreeDataList.log("treeData")
      maxEntries <- Gen.int(Range.linear(0, -100)).log("maxEntries")
    } yield GitHubApi.batchTreeData(treeData, Data.TreeBatchConfig(maxEntries, Int.MaxValue)) ====
      treeData.map(NonEmptyList.one)

  def testBatchTreeDataMaxBytesLessThanOne: Property =
    for {
      treeData <- genTreeDataList.log("treeData")
      maxBytes <- Gen.int(Range.linear(0, -100)).log("maxBytes")
    } yield GitHubApi.batchTreeData(treeData, Data.TreeBatchConfig(Int.MaxValue, maxBytes)) ====
      treeData.map(NonEmptyList.one)

  /* Text that JSON has to escape or that has multi-byte characters in UTF-8. */
  private def genJsonSensitiveText(maxPieces: Int): Gen[String] =
    Gen
      .frequency1(
        3 -> Gen.string(Gen.alphaNum, Range.linear(1, 20)),
        1 -> Gen.element1("\"", "\\", "\n", "\r", "\t", "\u0000", "\u0001", "\u001f", "/"),
        1 -> Gen.element1("한글", "日本語", "é", "😀", "\u2028"),
        1 -> Gen.string(Gen.unicode, Range.linear(1, 10)),
      )
      .list(Range.linear(0, maxPieces))
      .map(_.mkString)

  private def genJsonSensitiveTreeData: Gen[TreeData] =
    for {
      path    <- genJsonSensitiveText(5).map(text => s"dir/$text.html")
      isBlob  <- Gen.boolean
      content <- genJsonSensitiveText(50)
      sha     <- Gen.string(Gen.hexit, Range.singleton(40))
    } yield
      if (isBlob) TreeDataBlob(path, GitHubApi.blobMode, GitHubApi.blobType, content): TreeData
      else TreeDataSha(path, GitHubApi.blobMode, GitHubApi.blobType, sha): TreeData

  /* The same JSON request body that github4s sends for "Create a tree". */
  private def realTreeRequestBodyBytes(batch: NonEmptyList[TreeData], baseTree: Option[String]): Long = {
    import github4s.Encoders.*
    import io.circe.Printer
    import io.circe.syntax.*
    Printer
      .noSpaces
      .copy(dropNullValues = true)
      .print(NewTreeRequest(batch.toList, baseTree).asJson)
      .getBytes(java.nio.charset.StandardCharsets.UTF_8)
      .length
      .toLong
  }

  def testBatchTreeDataRealRequestBodyWithinMaxBytes: Property =
    for {
      treeData <- genNonEmptyList(genJsonSensitiveTreeData, 50).log("treeData")
      maxBytes <- Gen.int(Range.linear(100, 20000)).log("maxBytes")
      baseTree <- Gen.string(Gen.hexit, Range.singleton(40)).option.log("baseTree")
    } yield {
      val batches = GitHubApi.batchTreeData(treeData, Data.TreeBatchConfig(Int.MaxValue, maxBytes))
      Result.all(
        batches.toList.map { batch =>
          val bodyBytes = realTreeRequestBodyBytes(batch, baseTree)
          Result
            .assert(batch.length === 1 || bodyBytes <= maxBytes.toLong)
            .log(s"real body bytes: ${bodyBytes.toString}, entries: ${batch.length.toString}")
        }
      )
    }

  private def utf8Length(s: String): Int = s.getBytes(java.nio.charset.StandardCharsets.UTF_8).length

  /* treeDataSize is the size of the entry's JSON plus 1 byte for the comma between entries. */
  private def expectedSize(expectedJson: String): Int = utf8Length(expectedJson) + 1

  def testTreeDataSizePlainText: Result =
    GitHubApi.treeDataSize(TreeDataBlob("index.html", "100644", "blob", "Hello")) ====
      expectedSize("""{"path":"index.html","mode":"100644","type":"blob","content":"Hello"}""")

  def testTreeDataSizeEscapedText: Result = {
    /* content: a"b\c<newline>d */
    val content = "a\"b\\c\nd"
    /* JSON: a\"b\\c\nd */
    val json    = "{\"path\":\"index.html\",\"mode\":\"100644\",\"type\":\"blob\",\"content\":\"a\\\"b\\\\c\\nd\"}"
    Result.all(
      List(
        GitHubApi.treeDataSize(TreeDataBlob("index.html", "100644", "blob", content)) ==== expectedSize(json),
        (utf8Length(json) - utf8Length(content) ==== 67).log("Escaping adds 3 bytes to the 64 bytes of fixed JSON"),
      )
    )
  }

  def testTreeDataSizeControlCharacter: Result = {
    val content = "\u0001"
    val json    = "{\"path\":\"a.html\",\"mode\":\"100644\",\"type\":\"blob\",\"content\":\"" + "\\" + "u0001\"}"
    GitHubApi.treeDataSize(TreeDataBlob("a.html", "100644", "blob", content)) ==== expectedSize(json)
  }

  def testTreeDataSizeMultiByte: Result = {
    val path    = "문서/한글.html"
    val content = "안녕 😀"
    val json    = s"""{"path":"$path","mode":"100644","type":"blob","content":"$content"}"""
    val size    = GitHubApi.treeDataSize(TreeDataBlob(path, "100644", "blob", content))
    Result.all(
      List(
        size ==== expectedSize(json),
        Result.assert(size > json.length + 1).log("UTF-8 bytes must be more than the number of chars"),
      )
    )
  }

  def testTreeDataSizeSha: Result = {
    val sha = "0123456789abcdef0123456789abcdef01234567"
    GitHubApi.treeDataSize(TreeDataSha("images/logo.png", "100644", "blob", sha)) ====
      expectedSize(s"""{"path":"images/logo.png","mode":"100644","type":"blob","sha":"$sha"}""")
  }

  private def pageFiles(count: Int): List[(String, Array[Byte])] =
    (1 to count).toList.map(n => f"pages/page-$n%03d.html" -> s"<html><body>Page $n</body></html>".getBytes("UTF-8"))

  def testCommitAndPushInBatches: Result =
    SbtIo.withTemporaryDirectory { baseDir =>
      val config = FakeGitHubServer.Config.default
      val paths  = writeFiles(baseDir, pageFiles(7) ++ List("images/logo.png" -> binaryContent))

      val (result, state) =
        runCommitAndPush(config, baseDir, forcePush = false, Data.TreeBatchConfig(3, Int.MaxValue))

      (for {
        treeRequests   <- FakeGitHubServer.treeRequests(state)
        commitRequests <- FakeGitHubServer.commitRequests(state)
        updateRequests <- FakeGitHubServer.updateReferenceRequests(state)
      } yield (treeRequests, commitRequests, updateRequests)) match {
        case Right((treeRequests, commitRequests, updateRequests)) =>
          Result.all(
            List(
              result.map(_.map(_.`object`.sha)) ==== Right(FakeGitHubServer.commitSha(1).some),
              treeRequests.map(_.tree.length) ==== List(3, 3, 2),
              treeRequests.map(_.base_tree) ==== List(
                none[String],
                FakeGitHubServer.treeSha(1).some,
                FakeGitHubServer.treeSha(2).some,
              ),
              treeEntryPaths(treeRequests).sorted ==== paths.sorted,
              commitRequests.map(c => (c.tree, c.parents)) ==== List(
                (FakeGitHubServer.treeSha(3), List(config.headSha))
              ),
              updateRequests ==== List(UpdateReferenceRequest(FakeGitHubServer.commitSha(1), force = false)),
            )
          )

        case Left(err) =>
          Result.failure.log(s"Failed to decode the recorded requests: $err")
      }
    }

  def testCommitAndPushTooManyEntriesFixedByBatching: Result =
    SbtIo.withTemporaryDirectory { baseDir =>
      /* GitHub rejects any tree request with more than 2 entries. */
      val config = FakeGitHubServer.Config.default.copy(maxTreeEntries = 2)
      val paths  = writeFiles(baseDir, pageFiles(5))

      val (result, state) =
        runCommitAndPush(config, baseDir, forcePush = false, Data.TreeBatchConfig(2, Int.MaxValue))

      Result.all(
        List(
          result.map(_.map(_.`object`.sha)) ==== Right(FakeGitHubServer.commitSha(1).some),
          FakeGitHubServer.treeRequests(state).map(rs => treeEntryPaths(rs).sorted) ==== Right(paths.sorted),
          FakeGitHubServer.commitRequests(state).map(_.map(_.tree)) ==== Right(List(FakeGitHubServer.treeSha(3))),
        )
      )
    }

  def testCommitAndPushTooManyBytesFixedByBatching: Result =
    SbtIo.withTemporaryDirectory { baseDir =>
      /* Each file is about 5000 bytes, and GitHub rejects any tree request body with more than 12000 bytes. */
      val config = FakeGitHubServer.Config.default.copy(maxTreeRequestBytes = 12000)
      val paths  = writeFiles(
        baseDir,
        (1 to 5).toList.map(n => s"page-$n.html" -> Array.fill[Byte](5000)('a'.toByte)),
      )

      val (failedResult, _) = runCommitAndPush(config, baseDir, forcePush = false)
      val (result, state)   =
        runCommitAndPush(config, baseDir, forcePush = false, Data.TreeBatchConfig(500, 11000))

      Result.all(
        List(
          failedResult
            .matchPattern {
              case Left(GitHubError.RequestFailure(GHError.UnprocessableEntityError(_, Nil))) =>
            }
            .log("With the default batch config, all 5 files go in one request which is too large."),
          result.map(_.map(_.`object`.sha)) ==== Right(FakeGitHubServer.commitSha(1).some),
          FakeGitHubServer.treeRequests(state).map(_.map(_.tree.length)) ==== Right(List(2, 2, 1)),
          FakeGitHubServer.treeRequests(state).map(rs => treeEntryPaths(rs).sorted) ==== Right(paths.sorted),
        )
      )
    }

  def testCommitAndPushBatchFails: Result =
    SbtIo.withTemporaryDirectory { baseDir =>
      /* GitHub rejects any tree request with more than 2 entries, but each batch has 3. */
      val config = FakeGitHubServer.Config.default.copy(maxTreeEntries = 2)
      writeFiles(baseDir, pageFiles(6))

      val (result, state) =
        runCommitAndPush(config, baseDir, forcePush = false, Data.TreeBatchConfig(3, Int.MaxValue))

      Result.all(
        List(
          result.matchPattern {
            case Left(GitHubError.RequestFailure(GHError.UnprocessableEntityError(message, Nil)))
                 if message === FakeGitHubServer.treeTooLargeMessage =>
          },
          (FakeGitHubServer.treeRequests(state).map(_.map(_.base_tree)) ==== Right(List.fill(4)(none[String])))
            .log("It should send the first batch 4 times (3 retries) and no other batch"),
          FakeGitHubServer.commitRequests(state) ==== Right(List.empty[NewCommitRequest]),
          FakeGitHubServer.updateReferenceRequests(state) ==== Right(List.empty[UpdateReferenceRequest]),
        )
      )
    }

  /* } #290: Build the tree incrementally */

  /* #295: Skip unchanged files and retry failed requests { */

  private val serverErrorBody: Json = Json.obj("message" -> Json.fromString("Server Error"))

  private def serverError(method: String, pathPart: String, times: Int): FakeGitHubServer.Failure =
    FakeGitHubServer.Failure(method, pathPart, times, Status.BadGateway, serverErrorBody)

  private def branchFile(path: String, content: Array[Byte]): FakeGitHubServer.BranchEntry =
    FakeGitHubServer.BranchEntry.file(path, GitHubApi.gitBlobSha(content).blobSha)

  private def shaEntries(treeRequests: List[NewTreeRequest]): List[(String, String)] =
    treeRequests.flatMap(_.tree.collect { case t: TreeDataSha => (t.path, t.sha) }).sorted

  private def inlineEntries(treeRequests: List[NewTreeRequest]): List[(String, String)] =
    treeRequests.flatMap(_.tree.collect { case t: TreeDataBlob => (t.path, t.content) }).sorted

  private val published: Either[GitHubError, Option[String]] = Right(FakeGitHubServer.commitSha(1).some)

  private def publishedSha(result: Either[GitHubError, Option[GitRef]]): Either[GitHubError, Option[String]] =
    result.map(_.map(_.`object`.sha))

  /* The expected values are from `git hash-object`. */
  def testGitBlobSha: Result =
    Result.all(
      List(
        GitHubApi.gitBlobSha(Array.empty[Byte]) ==== Data.BlobSha("e69de29bb2d1d6434b8b29ae775ad8c2e48c5391"),
        GitHubApi.gitBlobSha("hello\n".getBytes("UTF-8")) ====
          Data.BlobSha("ce013625030ba8dba906f756967f9e9ca394464a"),
        GitHubApi.gitBlobSha("안녕\n".getBytes("UTF-8")) ==== Data.BlobSha("f11e853aef637e047f1436e6143f83310b3e7540"),
        GitHubApi.gitBlobSha(binaryContent) ==== Data.BlobSha("6164d9f90821c3bf1dd2b0ccc10d92277d28ddfb"),
      )
    )

  def testSkipUnchangedFiles: Result =
    SbtIo.withTemporaryDirectory { baseDir =>
      val newBinary = Array[Byte](9, 8, 7)
      writeFiles(
        baseDir,
        List(
          "index.html"        -> smallTextContent,
          "about.html"        -> "new about".getBytes("UTF-8"),
          "images/logo.png"   -> binaryContent,
          "images/banner.png" -> newBinary,
        ),
      )
      val config    = FakeGitHubServer
        .Config
        .default
        .copy(branchEntries =
          List(
            branchFile("index.html", smallTextContent),
            branchFile("about.html", "old about".getBytes("UTF-8")),
            branchFile("images/logo.png", binaryContent),
            branchFile("images/banner.png", Array[Byte](1)),
            branchFile("deleted.html", "deleted".getBytes("UTF-8")),
          )
        )

      val (result, state) = runCommitAndPush(config, baseDir, forcePush = false)
      val treeRequests    = FakeGitHubServer.treeRequests(state)

      Result.all(
        List(
          publishedSha(result) ==== published,
          (FakeGitHubServer.blobRequestCount(state) ==== 1).log("It should upload only images/banner.png"),
          treeRequests.map(shaEntries) ==== Right(
            List(
              "images/banner.png" -> FakeGitHubServer.blobSha(1),
              "images/logo.png"   -> GitHubApi.gitBlobSha(binaryContent).blobSha,
              "index.html"        -> GitHubApi.gitBlobSha(smallTextContent).blobSha,
            )
          ),
          treeRequests.map(inlineEntries) ==== Right(List("about.html" -> "new about")),
          (treeRequests.map(_.map(_.base_tree)) ==== Right(List(none[String])))
            .log("Without base_tree, GitHub removes deleted.html from the branch"),
        )
      )
    }

  def testNothingChanged: Result =
    SbtIo.withTemporaryDirectory { baseDir =>
      writeFiles(baseDir, List("index.html" -> smallTextContent, "images/logo.png" -> binaryContent))
      val config          = FakeGitHubServer
        .Config
        .default
        .copy(branchEntries =
          List(branchFile("index.html", smallTextContent), branchFile("images/logo.png", binaryContent))
        )
      val (result, state) = runCommitAndPush(config, baseDir, forcePush = false)
      Result.all(
        List(
          publishedSha(result) ==== published,
          FakeGitHubServer.blobRequestCount(state) ==== 0,
          FakeGitHubServer.treeRequests(state).map(inlineEntries) ==== Right(List.empty[(String, String)]),
          FakeGitHubServer.treeRequests(state).map(treeEntryPaths(_).sorted) ====
            Right(List("images/logo.png", "index.html")),
        )
      )
    }

  def testRenamedFile: Result =
    SbtIo.withTemporaryDirectory { baseDir =>
      writeFiles(baseDir, List("images/new-name.png" -> binaryContent))
      val config          =
        FakeGitHubServer.Config.default.copy(branchEntries = List(branchFile("images/old-name.png", binaryContent)))
      val (result, state) = runCommitAndPush(config, baseDir, forcePush = false)
      Result.all(
        List(
          publishedSha(result) ==== published,
          FakeGitHubServer.blobRequestCount(state) ==== 0,
          FakeGitHubServer.treeRequests(state).map(shaEntries) ====
            Right(List("images/new-name.png" -> GitHubApi.gitBlobSha(binaryContent).blobSha)),
        )
      )
    }

  def testNonBlobEntryIsNotReused: Result =
    SbtIo.withTemporaryDirectory { baseDir =>
      writeFiles(baseDir, List("images/logo.png" -> binaryContent))
      val config          = FakeGitHubServer
        .Config
        .default
        .copy(branchEntries =
          List(
            FakeGitHubServer.BranchEntry("images", "040000", "tree", GitHubApi.gitBlobSha(binaryContent).blobSha)
          )
        )
      val (result, state) = runCommitAndPush(config, baseDir, forcePush = false)
      Result.all(List(publishedSha(result) ==== published, FakeGitHubServer.blobRequestCount(state) ==== 1))
    }

  def testTruncatedBranchTree: Result =
    SbtIo.withTemporaryDirectory { baseDir =>
      writeFiles(baseDir, List("a.png" -> binaryContent, "b.png" -> Array[Byte](5)))
      val config          = FakeGitHubServer
        .Config
        .default
        .copy(branchEntries = List(branchFile("a.png", binaryContent)), isBranchTreeTruncated = true)
      val (result, state) = runCommitAndPush(config, baseDir, forcePush = false)
      Result.all(
        List(
          publishedSha(result) ==== published,
          FakeGitHubServer.blobRequestCount(state) ==== 1,
          FakeGitHubServer.treeRequests(state).map(treeEntryPaths(_).sorted) ==== Right(List("a.png", "b.png")),
        )
      )
    }

  /* GitHub has no tree for the empty commit that gitHubPagesCreateGitHubPagesBranchIfNotExist makes. */
  def testBranchTreeNotAvailable: Result =
    SbtIo.withTemporaryDirectory { baseDir =>
      writeFiles(baseDir, List("index.html" -> smallTextContent, "images/logo.png" -> binaryContent))
      val config          = FakeGitHubServer
        .Config
        .default
        .copy(failures =
          List(
            FakeGitHubServer.Failure(
              "GET",
              "/git/trees/",
              Int.MaxValue,
              Status.NotFound,
              Json.obj("message" -> Json.fromString("Not Found")),
            )
          )
        )
      val (result, state) = runCommitAndPush(config, baseDir, forcePush = false)
      Result.all(
        List(
          publishedSha(result) ==== published,
          FakeGitHubServer.requestsTo(state, "GET", "/git/trees/").length ==== 1,
          FakeGitHubServer.blobRequestCount(state) ==== 1,
          FakeGitHubServer.treeRequests(state).map(treeEntryPaths(_).sorted) ====
            Right(List("images/logo.png", "index.html")),
        )
      )
    }

  private val everyRequest: List[(String, String)] = List(
    "GET"   -> "/git/refs/heads/",
    "GET"   -> "/git/trees/",
    "POST"  -> "/git/blobs",
    "POST"  -> "/git/trees",
    "POST"  -> "/git/commits",
    "PATCH" -> "/git/refs/heads/",
  )

  def testRetryServerError: Result =
    Result.all(
      everyRequest.map {
        case (method, pathPart) =>
          SbtIo.withTemporaryDirectory { baseDir =>
            writeFiles(baseDir, List("images/logo.png" -> binaryContent))
            val config          =
              FakeGitHubServer.Config.default.copy(failures = List(serverError(method, pathPart, 2)))
            val (result, state) = runCommitAndPush(config, baseDir, forcePush = false)
            Result
              .all(
                List(
                  publishedSha(result) ==== published,
                  FakeGitHubServer.requestsTo(state, method, pathPart).length ==== 3,
                )
              )
              .log(s"$method $pathPart")
          }
      }
    )

  def testRetryGivesUp: Result =
    SbtIo.withTemporaryDirectory { baseDir =>
      writeFiles(baseDir, List("images/logo.png" -> binaryContent))
      val config          =
        FakeGitHubServer.Config.default.copy(failures = List(serverError("POST", "/git/blobs", Int.MaxValue)))
      val (result, state) = runCommitAndPush(config, baseDir, forcePush = false)
      val times           = FakeGitHubServer.requestsTo(state, "POST", "/git/blobs").map(_.at)
      Result.all(
        List(
          result.matchPattern {
            case Left(GitHubError.RequestFailure(GHError.UnhandledResponseError(message, _)))
                 if message.contains("502") =>
          },
          (times.drop(1).zip(times).map { case (next, previous) => next - previous } ====
            Vector(2.seconds, 4.seconds, 8.seconds)).log("The wait before each retry"),
          FakeGitHubServer.updateReferenceRequests(state) ==== Right(List.empty[UpdateReferenceRequest]),
        )
      )
    }

  def testRetryTreeTimeout: Result =
    SbtIo.withTemporaryDirectory { baseDir =>
      writeFiles(baseDir, List("index.html" -> smallTextContent))
      val config          = FakeGitHubServer
        .Config
        .default
        .copy(failures =
          List(
            FakeGitHubServer.Failure(
              "POST",
              "/git/trees",
              1,
              Status.UnprocessableContent,
              FakeGitHubServer.treeTooLargeResponseBody,
            )
          )
        )
      val (result, state) = runCommitAndPush(config, baseDir, forcePush = false)
      Result.all(
        List(
          publishedSha(result) ==== published,
          FakeGitHubServer.requestsTo(state, "POST", "/git/trees").length ==== 2,
        )
      )
    }

  private def noRetry(status: Status, body: Json)(isExpected: PartialFunction[GHError, Unit]): Result =
    SbtIo.withTemporaryDirectory { baseDir =>
      writeFiles(baseDir, List("index.html" -> smallTextContent))
      val config          = FakeGitHubServer
        .Config
        .default
        .copy(failures = List(FakeGitHubServer.Failure("POST", "/git/trees", Int.MaxValue, status, body)))
      val (result, state) = runCommitAndPush(config, baseDir, forcePush = false)
      Result.all(
        List(
          Result
            .assert(result match {
              case Left(GitHubError.RequestFailure(err)) => isExpected.isDefinedAt(err)
              case Left(_) | Right(_) => false
            })
            .log(s"result: $result"),
          FakeGitHubServer.requestsTo(state, "POST", "/git/trees").length ==== 1,
        )
      )
    }

  def testNoRetryForOther422: Result =
    noRetry(
      Status.UnprocessableContent,
      Json.obj(
        "message" -> Json.fromString("Validation Failed"),
        "errors"  -> Json.arr(
          Json.obj(
            "resource" -> Json.fromString("Tree"),
            "field"    -> Json.fromString("sha"),
            "code"     -> Json.fromString("invalid"),
          )
        ),
      ),
    ) { case GHError.UnprocessableEntityError("Validation Failed", _ :: Nil) => }

  def testNoRetryForForbidden: Result =
    noRetry(
      Status.Forbidden,
      Json
        .obj("message" -> Json.fromString("No access"), "documentation_url" -> Json.fromString("https://example.com")),
    ) { case GHError.ForbiddenError("No access", _) => }

  def testNoRetryFor422WithoutJson: Result =
    noRetry(Status.UnprocessableContent, Json.fromString("not an object")) {
      case GHError.JsonParsingError(message, _) if message.contains("not an object") =>
    }

  private def runDoesBranchExist(
    config: FakeGitHubServer.Config,
    branch: String,
    log: CanLog = FakeGitHubServer.noOpCanLog,
  ): (Either[GitHubError, Boolean], State) = {
    implicit val canLog: CanLog = log
    TestControl
      .executeEmbed(
        for {
          state      <- Ref.of[IO, State](State.empty)
          exists     <- GitHubApi.doesBranchExist[IO](
                          FakeGitHubServer.client(config, state),
                          Data.GitHubRepoWithAuth(
                            Data.GitHubRepo(Data.GitHubRepo.Org(config.org), Data.GitHubRepo.Repo(config.repo)),
                            Data.GitHubRepoWithAuth.AccessToken("test-token").some,
                          ),
                          Data.Branch(branch),
                          GitHubApi.defaultMaxRateLimitWait,
                        )
          finalState <- state.get
        } yield (exists, finalState)
      )
      .unsafeRunSync()
  }

  def testDoesBranchExist: Result = {
    val config           = FakeGitHubServer.Config.default
    val (exists, _)      = runDoesBranchExist(config, config.branch)
    val (missing, state) = runDoesBranchExist(config, "no-such-branch")
    Result.all(List(exists ==== Right(true), missing ==== Right(false), state.requests.length ==== 1))
  }

  def testDoesBranchExistRetry: Result = {
    val config          = FakeGitHubServer.Config.default.copy(failures = List(serverError("GET", "/branches/", 1)))
    val (exists, state) = runDoesBranchExist(config, config.branch)
    Result.all(List(exists ==== Right(true), state.requests.length ==== 2))
  }

  /* } #295: Skip unchanged files and retry failed requests */

  /* #298: Retry after a connection failure, a client timeout or a rate limit response { */

  private val connectionReset: Throwable = new IOException("Connection reset by peer")

  private def rateLimited(
    method: String,
    pathPart: String,
    times: Int,
    status: Status,
    message: String,
    headers: List[(String, String)],
  ): FakeGitHubServer.Failure =
    FakeGitHubServer
      .Failure
      .withHeaders(
        method,
        pathPart,
        times,
        status,
        Json.obj(
          "message"           -> Json.fromString(message),
          "documentation_url" -> Json.fromString("https://docs.github.com"),
        ),
        headers,
      )

  private def blobLimited(times: Int, headers: (String, String)*): FakeGitHubServer.Failure =
    rateLimited("POST", "/git/blobs", times, Status.TooManyRequests, "Too many requests", headers.toList)

  /* Publishes one file that needs an upload. */
  private def publishLogo(
    failures: List[FakeGitHubServer.Failure],
    maxRateLimitWait: FiniteDuration = 1.hour,
  ): (Either[GitHubError, Option[GitRef]], State) =
    SbtIo.withTemporaryDirectory { baseDir =>
      writeFiles(baseDir, List("images/logo.png" -> binaryContent))
      runCommitAndPush(
        FakeGitHubServer.Config.default.copy(failures = failures),
        baseDir,
        forcePush = false,
        maxRateLimitWait = Data.MaxRateLimitWait(maxRateLimitWait),
      )
    }

  private def blobTimes(state: State): Vector[FiniteDuration] =
    FakeGitHubServer.requestsTo(state, "POST", "/git/blobs").map(_.at)

  private def blobWaits(state: State): Vector[FiniteDuration] = {
    val times = blobTimes(state)
    times.drop(1).zip(times).map { case (next, previous) => next - previous }
  }

  private def publishedAfter(
    failures: List[FakeGitHubServer.Failure],
    maxRateLimitWait: FiniteDuration = 1.hour,
  )(expectedWaits: FiniteDuration*): Result = {
    val (result, state) = publishLogo(failures, maxRateLimitWait)
    Result
      .all(List(publishedSha(result) ==== published, blobWaits(state) ==== expectedWaits.toVector))
      .log(s"failures: $failures")
  }

  /* The virtual clock of TestControl starts at the Unix epoch, so the time of a request is also its Unix time. */
  private def rateLimitExceededAfter(
    failures: List[FakeGitHubServer.Failure],
    maxRateLimitWait: FiniteDuration = 1.hour,
  )(lastWait: FiniteDuration)(expectedWaits: FiniteDuration*): Result = {
    val (result, state) = publishLogo(failures, maxRateLimitWait)
    val expectedRetryAt =
      blobTimes(state).lastOption.map(at => Instant.EPOCH.plusNanos((at + lastWait).toNanos))
    Result.all(
      List(
        Result
          .assert(result match {
            case Left(GitHubError.RateLimitExceeded(_, _, retryAt, _)) =>
              expectedRetryAt.exists(_.toEpochMilli === retryAt.toEpochMilli)
            case Left(_) | Right(_) => false
          })
          .log(s"result: $result, expected retryAt: $expectedRetryAt"),
        blobWaits(state) ==== expectedWaits.toVector,
        FakeGitHubServer.updateReferenceRequests(state) ==== Right(List.empty[UpdateReferenceRequest]),
      )
    )
  }

  private def eachRequestIsRetried(failure: (String, String) => FakeGitHubServer.Failure): Result =
    Result.all(
      everyRequest.map {
        case (method, pathPart) =>
          val (result, state) = publishLogo(List(failure(method, pathPart)))
          Result
            .all(
              List(
                publishedSha(result) ==== published,
                FakeGitHubServer.requestsTo(state, method, pathPart).length ==== 3,
              )
            )
            .log(s"$method $pathPart")
      }
    )

  def testRetryConnectionFailure: Result =
    eachRequestIsRetried(FakeGitHubServer.Failure.raise(_, _, 2, connectionReset))

  def testRetryKindsOfFailure: Result =
    Result.all(
      List(
        new ConnectException("Connection refused"),
        new UnknownHostException("api.github.com"),
        new ClosedChannelException(),
        new SSLException("Connection closed"),
        new TimeoutException("Timed Out on EmberClient Header Receive Timeout: 45 seconds"),
        EmberException.ReachedEndOfStream(),
        EmberException.EmptyStream(),
        EmberException.ReadTimeout(1.minute),
      ).map(err => publishedAfter(List(FakeGitHubServer.Failure.raise("POST", "/git/blobs", 1, err)))(2.seconds))
    )

  def testRetryLostInBody: Result =
    publishedAfter(
      List(FakeGitHubServer.Failure("POST", "/git/blobs", 1, IO.pure(FakeGitHubServer.lostInBody)))
    )(2.seconds)

  def testConnectionFailureGivesUp: Result = {
    val (result, state) =
      publishLogo(List(FakeGitHubServer.Failure.raise("POST", "/git/blobs", Int.MaxValue, connectionReset)))
    Result.all(
      List(
        result.matchPattern {
          case Left(GitHubError.ConnectionFailure("uploading images/logo.png", err))
               if err.getMessage === "Connection reset by peer" =>
        },
        blobWaits(state) ==== Vector(2.seconds, 4.seconds, 8.seconds),
        FakeGitHubServer.updateReferenceRequests(state) ==== Right(List.empty[UpdateReferenceRequest]),
      )
    )
  }

  def testNoRetryForOtherException: Result = {
    val attempted = Try(
      publishLogo(
        List(FakeGitHubServer.Failure.raise("POST", "/git/blobs", 1, new IllegalStateException("not a connection")))
      )
    )
    attempted.matchPattern {
      case Failure(err: IllegalStateException) if err.getMessage === "not a connection" =>
    }
  }

  def testRetryAfter: Result =
    Result.all(
      for {
        status <- List(Status.Forbidden, Status.TooManyRequests)
        header <- List("retry-after", "Retry-After")
      } yield publishedAfter(
        List(rateLimited("POST", "/git/blobs", 2, status, "Please wait", List(header -> "90")))
      )(90.seconds, 90.seconds)
    )

  def testRetryRateLimitEachRequest: Result =
    eachRequestIsRetried(
      rateLimited(_, _, 2, Status.Forbidden, "Please wait", List("retry-after" -> "60"))
    )

  /* The first upload is at 1 second, because the publish waits 1 second before each upload. */
  def testRateLimitReset: Result =
    Result.all(
      List(Status.Forbidden, Status.TooManyRequests).map(status =>
        publishedAfter(
          List(
            rateLimited(
              "POST",
              "/git/blobs",
              1,
              status,
              "Please wait",
              List("x-ratelimit-remaining" -> "0", "x-ratelimit-reset" -> "1801"),
            )
          )
        )(30.minutes)
      )
    )

  def testRetryAfterBeforeReset: Result =
    publishedAfter(
      List(blobLimited(1, "retry-after" -> "75", "x-ratelimit-remaining" -> "0", "x-ratelimit-reset" -> "1801"))
    )(75.seconds)

  def testRateLimitWithoutHeaders: Result =
    rateLimitExceededAfter(List(blobLimited(Int.MaxValue)))(8.minutes)(1.minute, 2.minutes, 4.minutes)

  def testRateLimitMessageOnly: Result =
    Result.all(
      List(
        "You have exceeded a secondary rate limit. Please wait a few minutes before you try again.",
        "API Rate Limit exceeded for installation ID 1.",
        "You have triggered an abuse detection mechanism.",
      ).map(message =>
        publishedAfter(
          List(rateLimited("POST", "/git/blobs", 1, Status.Forbidden, message, List.empty[(String, String)]))
        )(1.minute)
      )
    )

  def testRateLimitUnusableHeaders: Result =
    Result.all(
      List(
        List("retry-after"           -> "soon"),
        List("retry-after"           -> "-5"),
        List("x-ratelimit-remaining" -> "0"),
        List("x-ratelimit-remaining" -> "0", "x-ratelimit-reset"  -> "tomorrow"),
        List("x-ratelimit-remaining" -> "0", "x-ratelimit-reset"  -> "0"),
        List("x-ratelimit-remaining" -> "12", "x-ratelimit-reset" -> "1801"),
      ).map(headers => publishedAfter(List(blobLimited(1, headers*)))(1.minute))
    )

  def testRateLimitWaitTooLong: Result =
    Result.all(
      List(
        rateLimitExceededAfter(List(blobLimited(1, "retry-after" -> "3601")))(3601.seconds)(),
        rateLimitExceededAfter(
          List(blobLimited(1, "x-ratelimit-remaining" -> "0", "x-ratelimit-reset" -> "7201"))
        )(2.hours)(),
        rateLimitExceededAfter(List(blobLimited(1)), maxRateLimitWait = 59.seconds)(1.minute)(),
      )
    )

  def testRetryAfterHuge: Result = {
    val (result, state) = publishLogo(List(blobLimited(1, "retry-after" -> Long.MaxValue.toString)))
    Result.all(
      List(
        result.matchPattern { case Left(GitHubError.RateLimitExceeded(_, _, _, _)) => },
        blobTimes(state).length ==== 1,
      )
    )
  }

  def testRateLimitWaitExactlyMax: Result =
    publishedAfter(List(blobLimited(1, "retry-after" -> "3600")))(1.hour)

  def testRateLimitTotalWait: Result =
    rateLimitExceededAfter(List(blobLimited(Int.MaxValue, "retry-after" -> "2400")))(40.minutes)(40.minutes)

  def testRateLimitWaitPerRequest: Result = {
    val headers         = List("retry-after" -> "2400")
    val (result, state) = publishLogo(
      List(
        rateLimited("POST", "/git/blobs", 1, Status.Forbidden, "Please wait", headers),
        rateLimited("POST", "/git/trees", 1, Status.Forbidden, "Please wait", headers),
      )
    )
    Result.all(
      List(
        publishedSha(result) ==== published,
        FakeGitHubServer.requestsTo(state, "POST", "/git/blobs").length ==== 2,
        FakeGitHubServer.requestsTo(state, "POST", "/git/trees").length ==== 2,
      )
    )
  }

  def testConnectionWaitNotCounted: Result =
    publishedAfter(
      List(FakeGitHubServer.Failure.raise("POST", "/git/blobs", 2, connectionReset)),
      maxRateLimitWait = 1.second,
    )(2.seconds, 4.seconds)

  def testNoRetryForbiddenRemaining: Result = {
    val (result, state) = publishLogo(
      List(
        rateLimited(
          "POST",
          "/git/blobs",
          1,
          Status.Forbidden,
          "Resource not accessible by integration",
          List("x-ratelimit-remaining" -> "4999", "x-ratelimit-reset" -> "1801"),
        )
      )
    )
    Result.all(
      List(
        result.matchPattern {
          case Left(GitHubError.RequestFailure(GHError.ForbiddenError("Resource not accessible by integration", _))) =>
        },
        blobTimes(state).length ==== 1,
      )
    )
  }

  def testBranchTreeStopsPublish: Result = {
    val (limited, limitedState) = publishLogo(
      List(rateLimited("GET", "/git/trees/", 1, Status.Forbidden, "Please wait", List("retry-after" -> "7200")))
    )
    val (lost, lostState)       =
      publishLogo(List(FakeGitHubServer.Failure.raise("GET", "/git/trees/", Int.MaxValue, connectionReset)))
    Result.all(
      List(
        limited.matchPattern { case Left(GitHubError.RateLimitExceeded(_, _, _, _)) => },
        FakeGitHubServer.requestsTo(limitedState, "GET", "/git/trees/").length ==== 1,
        limitedState.requests.count(_.method === "POST") ==== 0,
        lost.matchPattern { case Left(GitHubError.ConnectionFailure(_, _)) => },
        FakeGitHubServer.requestsTo(lostState, "GET", "/git/trees/").length ==== 4,
        lostState.requests.count(_.method === "POST") ==== 0,
      )
    )
  }

  private def checkBranch(failure: FakeGitHubServer.Failure): (Either[GitHubError, Boolean], State) = {
    val config = FakeGitHubServer.Config.default.copy(failures = List(failure))
    runDoesBranchExist(config, config.branch)
  }

  def testDoesBranchExistRetryAll: Result =
    Result.all(
      List(
        FakeGitHubServer.Failure.raise("GET", "/branches/", 2, connectionReset),
        rateLimited("GET", "/branches/", 2, Status.Forbidden, "Please wait", List("retry-after" -> "60")),
      ).map { failure =>
        val (exists, state) = checkBranch(failure)
        Result.all(List(exists ==== Right(true), state.requests.length ==== 3))
      }
    )

  def testDoesBranchExistErrors: Result = {
    val (limited, limitedState) = checkBranch(
      rateLimited("GET", "/branches/", 1, Status.Forbidden, "Please wait", List("retry-after" -> "7200"))
    )
    val (lost, lostState)       =
      checkBranch(FakeGitHubServer.Failure.raise("GET", "/branches/", Int.MaxValue, connectionReset))
    val (unauthorized, _)       = checkBranch(
      rateLimited("GET", "/branches/", 1, Status.Unauthorized, "Bad credentials", List.empty[(String, String)])
    )
    val (serverFailed, _)       = checkBranch(serverError("GET", "/branches/", Int.MaxValue))
    Result.all(
      List(
        limited.matchPattern { case Left(GitHubError.RateLimitExceeded(_, _, _, _)) => },
        limitedState.requests.length ==== 1,
        lost.matchPattern { case Left(GitHubError.ConnectionFailure(_, _)) => },
        lostState.requests.length ==== 4,
        unauthorized.matchPattern {
          case Left(GitHubError.RequestFailure(GHError.UnauthorizedError("Bad credentials", _))) =>
        },
        serverFailed.matchPattern { case Left(GitHubError.RequestFailure(GHError.UnhandledResponseError(_, _))) => },
      )
    )
  }

  def testRetryLog: Result = {
    val entries = new AtomicReference(Vector.empty[LogEntry])
    val config  = FakeGitHubServer
      .Config
      .default
      .copy(failures =
        List(
          FakeGitHubServer.Failure.raise("GET", "/branches/", 1, connectionReset),
          rateLimited(
            "GET",
            "/branches/",
            2,
            Status.TooManyRequests,
            "Slow down",
            List("retry-after" -> "2400"),
          ),
          serverError("GET", "/branches/", 3),
        )
      )
    val _       = runDoesBranchExist(config, config.branch, FakeGitHubServer.logTo(entries))
    FakeGitHubServer.messagesOf(Level.warn, entries) ==== Vector(
      "GitHubError: The connection to GitHub failed when checking the 'gh-pages' branch - " +
        "java.io.IOException: Connection reset by peer. " +
        "Trying again in 2 seconds (at 1970-01-01T00:00:02Z, retry 1/3)",
      "GitHub limits the requests when checking the 'gh-pages' branch (status code: 429). GitHub's message: Slow down. " +
        "Trying again in 40 minutes (at 1970-01-01T00:40:02Z, retry 2/3)",
      "GitHub failed when checking the 'gh-pages' branch (status code: 502). " +
        "GitHubError: Access GitHub API has failed - " +
        "UnhandledResponseError(Unhandled status code 502, {\"message\":\"Server Error\"}). " +
        "Trying again in 8 seconds (at 1970-01-01T00:40:10Z, retry 3/3)",
    )
  }

  /* } #298: Retry after a connection failure, a client timeout or a rate limit response */

  /* #296: Log the progress { */

  private def binaryFiles(count: Int): List[(String, Array[Byte])] =
    (1 to count).toList.map(n => f"images/image-$n%03d.png" -> Array[Byte](0, n.toByte))

  private def runWithLog(
    config: FakeGitHubServer.Config,
    baseDir: File,
    treeBatchConfig: Data.TreeBatchConfig,
  ): (Either[GitHubError, Option[GitRef]], State, AtomicReference[Vector[LogEntry]]) = {
    val entries         = new AtomicReference(Vector.empty[LogEntry])
    val (result, state) = runCommitAndPush(
      config,
      baseDir,
      forcePush = false,
      treeBatchConfig,
      GitHubApi.defaultMaxRateLimitWait,
      FakeGitHubServer.logTo(entries),
    )
    (result, state, entries)
  }

  /* The paths of the uploaded files in the order of the uploads. Each file must have its own content. */
  private def uploadedPaths(files: List[(String, Array[Byte])], state: State): Either[String, List[String]] = {
    val pathByContent = files.map { case (path, content) => content.toVector -> path }.toMap
    FakeGitHubServer
      .blobContents(state)
      .flatMap(_.traverse(content => pathByContent.get(content).toRight(s"Unknown content: ${content.toString}")))
  }

  private def withUploadedPaths(files: List[(String, Array[Byte])], state: State)(
    f: List[String] => Result
  ): Result =
    uploadedPaths(files, state).fold(err => Result.failure.log(err), f)

  private def isAboutBlobs(message: String): Boolean = message.contains("blob")

  private def blobInfo(entries: AtomicReference[Vector[LogEntry]]): Vector[String] =
    FakeGitHubServer.messagesOf(Level.info, entries).filter(isAboutBlobs)

  /* This behavior is older than #296. */
  def testBlobShaOfEachFile: Result =
    SbtIo.withTemporaryDirectory { baseDir =>
      val files           = List(
        "a.png"  -> Array[Byte](0, 1),
        "b.html" -> smallTextContent,
        "c.png"  -> Array[Byte](0, 2),
        "d.html" -> smallTextContent,
        "e.png"  -> Array[Byte](0, 3),
      )
      writeFiles(baseDir, files)
      val (result, state) = runCommitAndPush(FakeGitHubServer.Config.default, baseDir, forcePush = false)
      val treeRequests    = FakeGitHubServer.treeRequests(state)
      withUploadedPaths(files, state) { paths =>
        Result.all(
          List(
            publishedSha(result) ==== published,
            paths.sorted ==== List("a.png", "c.png", "e.png"),
            treeRequests.map(shaEntries) ====
              Right(
                paths.zipWithIndex.map { case (path, index) => path -> FakeGitHubServer.blobSha(index + 1) }.sorted
              ),
            treeRequests.map(treeEntryPaths) ==== Right(baseDir.listFiles().toList.map(_.getName)),
          )
        )
      }
    }

  private def testBlobProgress(count: Int, logged: List[Int]): Result =
    SbtIo.withTemporaryDirectory { baseDir =>
      val files                    = binaryFiles(count)
      writeFiles(baseDir, files)
      val (result, state, entries) =
        runWithLog(FakeGitHubServer.Config.default, baseDir, GitHubApi.defaultTreeBatchConfig)
      withUploadedPaths(files, state) { paths =>
        Result.all(
          List(
            publishedSha(result) ==== published,
            paths.length ==== count,
            blobInfo(entries) ==== (
              s"Uploading $count files as blobs" +:
                paths
                  .toVector
                  .zipWithIndex
                  .collect {
                    case (path, index) if logged.contains(index + 1) =>
                      s"Uploaded ${index + 1}/$count blobs ($path)"
                  }
            ),
          )
        )
      }
    }

  def testLogBlobProgress: Result = testBlobProgress(23, List(10, 20, 23))

  def testLogBlobProgressLastIsTenth: Result = testBlobProgress(20, List(10, 20))

  def testLogSingleFile: Result =
    SbtIo.withTemporaryDirectory { baseDir =>
      writeFiles(baseDir, List("images/logo.png" -> binaryContent))
      val (_, _, entries) = runWithLog(FakeGitHubServer.Config.default, baseDir, Data.TreeBatchConfig(50, 1000))
      FakeGitHubServer.messagesOf(Level.info, entries) ==== Vector(
        "Uploading 1 file as a blob",
        "Uploaded 1/1 blobs (images/logo.png)",
        "Creating the tree with 1 entry in 1 batch (max entries: 50, max bytes: 1000)",
        "Created the tree for batch 1/1 (1 entry)",
      )
    }

  def testLogBlobProgressOnlyUploads: Result =
    SbtIo.withTemporaryDirectory { baseDir =>
      writeFiles(
        baseDir,
        List("index.html" -> smallTextContent, "old.png" -> binaryContent, "new.png" -> Array[Byte](5)),
      )
      val config          =
        FakeGitHubServer.Config.default.copy(branchEntries = List(branchFile("old.png", binaryContent)))
      val (_, _, entries) = runWithLog(config, baseDir, GitHubApi.defaultTreeBatchConfig)
      blobInfo(entries) ==== Vector("Uploading 1 file as a blob", "Uploaded 1/1 blobs (new.png)")
    }

  def testLogNoBlob: Result =
    SbtIo.withTemporaryDirectory { baseDir =>
      writeFiles(baseDir, pageFiles(2))
      val (_, _, entries) = runWithLog(FakeGitHubServer.Config.default, baseDir, GitHubApi.defaultTreeBatchConfig)
      blobInfo(entries) ==== Vector("No files to upload as blobs")
    }

  def testLogBlobFailure: Result =
    SbtIo.withTemporaryDirectory { baseDir =>
      val files                    = binaryFiles(15)
      writeFiles(baseDir, files)
      /* GitHub accepts 11 blobs and then always fails. */
      val requestCount             = new AtomicInteger(0)
      val response                 = IO(requestCount.incrementAndGet()).map { n =>
        if (n <= 11)
          Response[IO](Status.Created).withEntity(FakeGitHubServer.refInfoJson(FakeGitHubServer.blobSha(n)))
        else
          Response[IO](Status.BadGateway).withEntity(serverErrorBody)
      }
      val config                   = FakeGitHubServer
        .Config
        .default
        .copy(failures = List(FakeGitHubServer.Failure("POST", "/git/blobs", Int.MaxValue, response)))
      val (result, state, entries) = runWithLog(config, baseDir, GitHubApi.defaultTreeBatchConfig)
      withUploadedPaths(files, state) { paths =>
        Result.all(
          List(
            Result.assert(result.isLeft).log("The publish must fail"),
            (paths.length ==== 15).log("11 uploads, and the 12th is sent 4 times (3 retries)"),
            blobInfo(entries) ==== (
              "Uploading 15 files as blobs" +:
                paths.slice(9, 10).toVector.map(path => s"Uploaded 10/15 blobs ($path)")
            ),
            FakeGitHubServer.messagesOf(Level.error, entries) ====
              paths
                .slice(11, 12)
                .toVector
                .map(path =>
                  s"Uploading $path failed at blob 12/15. GitHubError: Access GitHub API has failed - " +
                    "UnhandledResponseError(Unhandled status code 502, {\"message\":\"Server Error\"})"
                ),
          )
        )
      }
    }

  def testUnreadableFile: Result =
    SbtIo.withTemporaryDirectory { baseDir =>
      /* The files in the base dir come before the files in its sub-dirs. */
      writeFiles(baseDir, List("a.png" -> binaryContent, "images/unreadable.png" -> Array[Byte](5)))
      val isChanged       = new File(baseDir, "images/unreadable.png").setReadable(false)
      val (result, state) = runCommitAndPush(FakeGitHubServer.Config.default, baseDir, forcePush = false)
      Result.all(
        List(
          Result.assert(isChanged).log("The test could not make the file unreadable"),
          result.matchPattern { case Left(GitHubError.FileHandling(_, _)) => },
          FakeGitHubServer.blobRequestCount(state) ==== 0,
        )
      )
    }

  def testLogTreeBatches: Result =
    SbtIo.withTemporaryDirectory { baseDir =>
      writeFiles(baseDir, pageFiles(5))
      val (result, _, entries) =
        runWithLog(FakeGitHubServer.Config.default, baseDir, Data.TreeBatchConfig(2, 1048576))
      Result.all(
        List(
          publishedSha(result) ==== published,
          FakeGitHubServer.messagesOf(Level.info, entries).filterNot(isAboutBlobs) ==== Vector(
            "Creating the tree with 5 entries in 3 batches (max entries: 2, max bytes: 1048576)",
            "Created the tree for batch 1/3 (2 entries)",
            "Created the tree for batch 2/3 (2 entries)",
            "Created the tree for batch 3/3 (1 entry)",
          ),
          FakeGitHubServer.messagesOf(Level.debug, entries).filter(_.contains("tree sha")) ==== Vector(
            "Batch 1/3 - tree sha: tree-sha-1",
            "Batch 2/3 - tree sha: tree-sha-2",
            "Batch 3/3 - tree sha: tree-sha-3",
          ),
        )
      )
    }

  def testLogTreeBatchFailure: Result =
    SbtIo.withTemporaryDirectory { baseDir =>
      /* One page is large, so GitHub rejects the batch that has it. It is in a sub-dir, so it is in the last batch. */
      writeFiles(
        baseDir,
        List(
          "a.html"         -> smallTextContent,
          "b.html"         -> smallTextContent,
          "sub/large.html" -> Array.fill[Byte](5000)('a'.toByte),
        ),
      )
      val config               = FakeGitHubServer.Config.default.copy(maxTreeRequestBytes = 1000)
      val (result, _, entries) = runWithLog(config, baseDir, Data.TreeBatchConfig(2, 1048576))
      Result.all(
        List(
          Result.assert(result.isLeft).log("The publish must fail"),
          FakeGitHubServer.messagesOf(Level.info, entries).filterNot(isAboutBlobs) ==== Vector(
            "Creating the tree with 3 entries in 2 batches (max entries: 2, max bytes: 1048576)",
            "Created the tree for batch 1/2 (2 entries)",
          ),
          FakeGitHubServer.messagesOf(Level.error, entries) ==== Vector(
            "Creating the tree failed at batch 2/2 (1 entry). " +
              "If GitHub says the request timed out, try smaller values for " +
              "gitHubPagesPublishTreeBatchMaxEntries and gitHubPagesPublishTreeBatchMaxBytes."
          ),
        )
      )
    }

  /* } #296: Log the progress */

  /* #303: Check the details of the requests { */

  private def headerValues(request: FakeGitHubServer.RecordedRequest, name: String): List[String] =
    request.headers.headers.collect { case header if header.name === CIString(name) => header.value }

  private def everyRequestHas(name: String, value: String): Result = {
    val (result, state) = publishLogo(List.empty[FakeGitHubServer.Failure])
    Result.all(
      List(
        publishedSha(result) ==== published,
        state.requests.length ==== everyRequest.length,
      ) ++ everyRequest.map {
        case (method, pathPart) =>
          (FakeGitHubServer.requestsTo(state, method, pathPart).map(headerValues(_, name)) ==== Vector(List(value)))
            .log(s"$method $pathPart")
      }
    )
  }

  def testAccessTokenOfEveryRequest: Result = everyRequestHas("Authorization", "token test-token")

  def testUserAgentOfEveryRequest: Result = everyRequestHas("user-agent", "sbt-github-pages")

  def testDoesBranchExistAccessToken: Result = {
    val config          = FakeGitHubServer.Config.default
    val (exists, state) = runDoesBranchExist(config, config.branch)
    Result.all(
      List(
        exists ==== Right(true),
        state.requests.map(headerValues(_, "Authorization")) ==== Vector(List("token test-token")),
      )
    )
  }

  def testCommitAndPushGitHubApiConfig: Result =
    SbtIo.withTemporaryDirectory { baseDir =>
      writeFiles(baseDir, List("images/logo.png" -> binaryContent))
      val config          = FakeGitHubServer.Config.default.copy(basePath = Uri.Path.unsafeFromString("/api/v3"))
      val gitHubApiConfig = Data
        .GitHubApiConfig
        .default
        .copy(
          baseUrl = Data.GitHubApiConfig.BaseUrl("https://github.example.com/api/v3/"),
          headers = Data.GitHubApiConfig.Headers(Map("x-extra" -> "extra-value")),
        )
      val (result, state) = TestControl
        .executeEmbed(
          for {
            state      <- Ref.of[IO, State](State.empty)
            result     <- GitHubApi.commitAndPush[IO](
                            FakeGitHubServer.client(config, state),
                            Data.GitHubRepoWithAuth(
                              Data.GitHubRepo(Data.GitHubRepo.Org(config.org), Data.GitHubRepo.Repo(config.repo)),
                              Data.GitHubRepoWithAuth.AccessToken("test-token").some,
                            ),
                            Data.Branch(config.branch),
                            Data.BaseDir(baseDir),
                            Data.CommitMessage("Test commit"),
                            allDirs(baseDir),
                            isText,
                            GitHubApi.essentialHeaders,
                          )(gitHubApiConfig)
            finalState <- state.get
          } yield (result, finalState)
        )
        .unsafeRunSync()
      val repoUrl         = "https://github.example.com/api/v3/repos/test-org/test-repo/git/"
      Result.all(
        List(
          publishedSha(result) ==== published,
          state.requests.length ==== everyRequest.length,
          state.requests.map(_.uri.renderString).filterNot(_.startsWith(repoUrl)) ==== Vector.empty[String],
          state.requests.map(headerValues(_, "x-extra")) ==== state.requests.map(_ => List("extra-value")),
        )
      )
    }

  def testBlobRequestBody: Result = {
    val (_, state) = publishLogo(List.empty[FakeGitHubServer.Failure])
    Result.all(
      List(
        FakeGitHubServer.requestsTo(state, "POST", "/git/blobs").map(request => parse(request.body)) ==== Vector(
          Right(Json.obj("content" -> Json.fromString("AAECA//+"), "encoding" -> Json.fromString("base64")))
        ),
        FakeGitHubServer.blobContents(state) ==== Right(List(binaryContent.toVector)),
      )
    )
  }

  def testTreeEntryModeAndType: Result =
    SbtIo.withTemporaryDirectory { baseDir =>
      writeFiles(baseDir, List("a.html" -> "Hello".getBytes("UTF-8"), "b.png" -> binaryContent))
      val (_, state) = runCommitAndPush(FakeGitHubServer.Config.default, baseDir, forcePush = false)
      FakeGitHubServer.treeRequests(state).map(_.flatMap(_.tree).sortBy(_.path)) ==== Right(
        List[TreeData](
          TreeDataBlob("a.html", "100644", "blob", "Hello"),
          TreeDataSha("b.png", "100644", "blob", FakeGitHubServer.blobSha(1)),
        )
      )
    }

  def testMultiByteText: Result =
    SbtIo.withTemporaryDirectory { baseDir =>
      val content    = "<p>안녕하세요 😀</p>\n"
      writeFiles(baseDir, List("index.html" -> content.getBytes("UTF-8")))
      val (_, state) = runCommitAndPush(FakeGitHubServer.Config.default, baseDir, forcePush = false)
      FakeGitHubServer.treeRequests(state).map(inlineEntries) ==== Right(List("index.html" -> content))
    }

  def testRetryInternalServerError: Result =
    publishedAfter(
      List(FakeGitHubServer.Failure("POST", "/git/blobs", 1, Status.InternalServerError, serverErrorBody))
    )(2.seconds)

  def testWaitBeforeEachRequest: Result =
    SbtIo.withTemporaryDirectory { baseDir =>
      writeFiles(baseDir, binaryFiles(2))
      val (result, state) =
        runCommitAndPush(FakeGitHubServer.Config.default, baseDir, forcePush = false, Data.TreeBatchConfig(1, 1048576))
      val repoPath        = "/repos/test-org/test-repo/git"
      Result.all(
        List(
          publishedSha(result) ==== published,
          state.requests.map(request => (request.method, request.path, request.at)) ==== Vector(
            ("GET", s"$repoPath/refs/heads/gh-pages", 0.seconds),
            ("GET", s"$repoPath/trees/head-commit-sha", 0.seconds),
            ("POST", s"$repoPath/blobs", 1.second),
            ("POST", s"$repoPath/blobs", 2.seconds),
            ("POST", s"$repoPath/trees", 3.seconds),
            ("POST", s"$repoPath/trees", 4.seconds),
            ("POST", s"$repoPath/commits", 5.seconds),
            ("PATCH", s"$repoPath/refs/heads/gh-pages", 5.seconds),
          ),
        )
      )
    }

  def testDoesBranchExistOtherName: Result = {
    val branch      = Json.obj(
      "name"   -> Json.fromString("gh-pages-old"),
      "commit" -> FakeGitHubServer.refInfoJson("some-sha"),
    )
    val (exists, _) = checkBranch(FakeGitHubServer.Failure("GET", "/branches/", 1, Status.Ok, branch))
    exists ==== Right(false)
  }

  def testOnlyOtherBranches: Result = {
    val refs            = Json.arr(
      List("gh-pages-old", "gh-pages-2").map(branch =>
        FakeGitHubServer.refJson(FakeGitHubServer.Config.default.copy(branch = branch), "some-sha")
      )*
    )
    val (result, state) =
      publishLogo(List(FakeGitHubServer.Failure("GET", "/git/refs/heads/", Int.MaxValue, Status.Ok, refs)))
    Result.all(
      List(
        result ==== Left(
          GitHubError.branchNotFound(
            Data.GitHubRepo(Data.GitHubRepo.Org("test-org"), Data.GitHubRepo.Repo("test-repo")),
            Data.Branch("gh-pages"),
          )
        ),
        state.requests.map(_.path) ==== Vector("/repos/test-org/test-repo/git/refs/heads/gh-pages"),
      )
    )
  }

  private def notFound(pathPart: String): FakeGitHubServer.Failure =
    FakeGitHubServer.Failure(
      "GET",
      pathPart,
      Int.MaxValue,
      Status.NotFound,
      Json.obj(
        "message"           -> Json.fromString("Not Found"),
        "documentation_url" -> Json.fromString("https://docs.github.com"),
      ),
    )

  private def changeRequestCount(state: State): Int =
    state.requests.count(request => request.method === "POST" || request.method === "PATCH")

  def testBranchNotFound: Result = {
    val (result, state) = publishLogo(List(notFound("/git/refs/heads/")))
    Result.all(
      List(
        result.matchPattern { case Left(GitHubError.RequestFailure(GHError.NotFoundError("Not Found", _))) => },
        changeRequestCount(state) ==== 0,
      )
    )
  }

  def testLogBranchTreeNotAvailable: Result =
    SbtIo.withTemporaryDirectory { baseDir =>
      writeFiles(baseDir, List("images/logo.png" -> binaryContent))
      val config               = FakeGitHubServer.Config.default.copy(failures = List(notFound("/git/trees/")))
      val (result, _, entries) = runWithLog(config, baseDir, GitHubApi.defaultTreeBatchConfig)
      Result.all(
        List(
          publishedSha(result) ==== published,
          FakeGitHubServer.messagesOf(Level.warn, entries) ==== Vector(
            "Could not get the files of the commit head-commit-sha, so all the files will be uploaded. " +
              "GitHubError: Access GitHub API has failed - NotFoundError(Not Found, https://docs.github.com)"
          ),
        )
      )
    }

  def testFileOutsideBaseDir: Result =
    SbtIo.withTemporaryDirectory { baseDir =>
      SbtIo.withTemporaryDirectory { otherDir =>
        writeFiles(baseDir, List("images/logo.png" -> binaryContent))
        writeFiles(otherDir, List("outside.png" -> Array[Byte](5)))
        val (result, state) = runCommitAndPush(
          FakeGitHubServer.Config.default,
          baseDir,
          forcePush = false,
          otherDirs = Vector(otherDir),
        )
        Result.all(
          List(
            result.matchPattern { case Left(GitHubError.FileHandling(_, FileError.NotInBaseDir(_, _))) => },
            changeRequestCount(state) ==== 0,
          )
        )
      }
    }

  /* } #303: Check the details of the requests */

  /* #307: Keep the bytes of a text file that is not UTF-8 { */

  /* It has the byte 0xE9, which is not valid UTF-8 here. */
  private val latin1Content: Array[Byte] =
    "<p>café</p>\n".getBytes(java.nio.charset.StandardCharsets.ISO_8859_1)

  def testLargeNonUtf8Text: Result =
    SbtIo.withTemporaryDirectory { baseDir =>
      val content         = Array.fill(GitHubApi.defaultMaximumLength)(latin1Content).flatten
      writeFiles(baseDir, List("index.html" -> content))
      val (result, state) = runCommitAndPush(FakeGitHubServer.Config.default, baseDir, forcePush = false)
      Result.all(
        List(
          publishedSha(result) ==== published,
          FakeGitHubServer.blobContents(state) ==== Right(List(content.toVector)),
          FakeGitHubServer.treeRequests(state).map(inlineEntries) ==== Right(List.empty[(String, String)]),
        )
      )
    }

  def testSmallNonUtf8Text: Result =
    SbtIo.withTemporaryDirectory { baseDir =>
      val utf8Content     = "<p>café</p>\n"
      writeFiles(baseDir, List("latin1.html" -> latin1Content, "utf8.html" -> utf8Content.getBytes("UTF-8")))
      val (result, state) = runCommitAndPush(FakeGitHubServer.Config.default, baseDir, forcePush = false)
      Result.all(
        List(
          publishedSha(result) ==== published,
          FakeGitHubServer.blobContents(state) ==== Right(List(latin1Content.toVector)),
          FakeGitHubServer.treeRequests(state).map(shaEntries) ==== Right(
            List("latin1.html" -> FakeGitHubServer.blobSha(1))
          ),
          FakeGitHubServer.treeRequests(state).map(inlineEntries) ==== Right(List("utf8.html" -> utf8Content)),
        )
      )
    }

  private def utf8Bytes(text: String): Vector[Byte] =
    text.getBytes(java.nio.charset.StandardCharsets.UTF_8).toVector

  def testDecodeUtf8Valid: Property =
    for {
      text <- Gen.string(Gen.unicode, Range.linear(0, 200)).log("text")
    } yield GitHubApi.decodeUtf8(utf8Bytes(text).toArray) ==== Some(text)

  /* Many of the generated bytes start or continue a multi-byte character, so valid and invalid bytes both occur. */
  def testDecodeUtf8KeepsBytes: Property =
    for {
      bytes <- Gen
                 .choice1(
                   Gen.byte(Range.linear(Byte.MinValue, Byte.MaxValue)),
                   Gen.element1[Byte](0x41, 0xc3.toByte, 0xe9.toByte, 0xa9.toByte, 0x80.toByte),
                 )
                 .list(Range.linear(0, 6))
                 .log("bytes")
    } yield {
      /* The bytes are valid UTF-8 only if the lenient decoding changes nothing. */
      val lenient  = new String(bytes.toArray, java.nio.charset.StandardCharsets.UTF_8)
      val expected = if (utf8Bytes(lenient) === bytes.toVector) lenient.some else none[String]
      GitHubApi.decodeUtf8(bytes.toArray) ==== expected
    }

  def testDecodeUtf8SpecialValid: Result =
    Result.all(
      List(
        "empty"                    -> "",
        "NUL"                      -> "\u0000",
        "byte order mark"          -> "\ufeffabc",
        "U+FFFD that the file has" -> "a\ufffdb",
        "character of 4 bytes"     -> "😀",
      ).map {
        case (name, text) =>
          (GitHubApi.decodeUtf8(utf8Bytes(text).toArray) ==== Some(text)).log(name)
      }
    )

  def testDecodeUtf8Invalid: Result =
    Result.all(
      List(
        "ISO-8859-1"                              -> List(0x63, 0x61, 0x66, 0xe9),
        "continuation byte without a first byte"  -> List(0x80),
        "character that is cut at the end"        -> List(0x61, 0xec, 0x95),
        "character that is longer than necessary" -> List(0xc0, 0x80),
        "surrogate"                               -> List(0xed, 0xa0, 0x80),
        "UTF-16 with a byte order mark"           -> List(0xff, 0xfe, 0x61, 0x00),
      ).map {
        case (name, bytes) =>
          (GitHubApi.decodeUtf8(bytes.map(_.toByte).toArray) ==== None).log(name)
      }
    )

  /* } #307: Keep the bytes of a text file that is not UTF-8 */

  /* #313: Remove the code that never runs { */

  def testMissingDir: Result =
    SbtIo.withTemporaryDirectory { dir =>
      val baseDir         = new File(dir, "site")
      val missing         = new File(dir, "no-such-dir")
      writeFiles(baseDir, List("index.html" -> smallTextContent))
      val entries         = new AtomicReference(Vector.empty[LogEntry])
      val (result, state) = runCommitAndPush(
        FakeGitHubServer.Config.default,
        baseDir,
        forcePush = false,
        log = FakeGitHubServer.logTo(entries),
        otherDirs = Vector(missing),
      )
      val expected        =
        GitHubError.fileHandling("getting all files to update commit dir")(FileError.notDirectory(missing))
      Result.all(
        List(
          result.leftMap(GitHubError.render) ==== Left(GitHubError.render(expected)),
          FakeGitHubServer.messagesOf(Level.error, entries) ==== Vector(GitHubError.render(expected)),
          state.requests ==== Vector.empty[FakeGitHubServer.RecordedRequest],
        )
      )
    }

  /* } #313: Remove the code that never runs */

  /* #329: Accept a file of exactly gitHubPagesAcceptedTextMaxLength bytes as text { */

  def testTextFileOfMaxLength: Result =
    SbtIo.withTemporaryDirectory { baseDir =>
      val maxLengthText   = "a" * GitHubApi.defaultMaximumLength
      val longerText      = maxLengthText + "a"
      writeFiles(
        baseDir,
        List("longer.html" -> longerText.getBytes("UTF-8"), "max.html" -> maxLengthText.getBytes("UTF-8")),
      )
      val (result, state) = runCommitAndPush(FakeGitHubServer.Config.default, baseDir, forcePush = false)
      Result.all(
        List(
          publishedSha(result) ==== published,
          FakeGitHubServer.blobContents(state) ==== Right(List(utf8Bytes(longerText))),
          FakeGitHubServer.treeRequests(state).map(shaEntries) ==== Right(
            List("longer.html" -> FakeGitHubServer.blobSha(1))
          ),
          FakeGitHubServer.treeRequests(state).map(inlineEntries) ==== Right(List("max.html" -> maxLengthText)),
        )
      )
    }

  /* } #329: Accept a file of exactly gitHubPagesAcceptedTextMaxLength bytes as text */

  /* #335: Publish a link under its own name { */

  private def createLink(dir: File, name: String, target: String): File =
    Files.createSymbolicLink(new File(dir, name).toPath, Paths.get(target)).toFile

  def testLinks: Result =
    SbtIo.withTemporaryDirectory { baseDir =>
      writeFiles(baseDir, List("docs/a.html" -> "A".getBytes("UTF-8"), "index.html" -> "Index".getBytes("UTF-8")))
      List("page.html" -> "index.html", "alias" -> "docs").foreach {
        case (name, target) => createLink(baseDir, name, target)
      }
      val (result, state) = runCommitAndPush(FakeGitHubServer.Config.default, baseDir, forcePush = false)
      Result.all(
        List(
          publishedSha(result) ==== published,
          FakeGitHubServer.treeRequests(state).map(inlineEntries) ==== Right(
            List("alias/a.html" -> "A", "docs/a.html" -> "A", "index.html" -> "Index", "page.html" -> "Index")
          ),
        )
      )
    }

  def testLinkOutsideBaseDir: Result =
    SbtIo.withTemporaryDirectory { dir =>
      val baseDir         = new File(dir, "site")
      writeFiles(dir, List("site/images/logo.png" -> binaryContent, "outside.png" -> Array[Byte](5)))
      val _               = createLink(baseDir, "link.png", "../outside.png")
      val (result, state) = runCommitAndPush(FakeGitHubServer.Config.default, baseDir, forcePush = false)
      Result.all(
        List(
          result.matchPattern { case Left(GitHubError.FileHandling(_, FileError.LinkOutsideBaseDir(_, _, _))) => },
          changeRequestCount(state) ==== 0,
        )
      )
    }

  /* } #335: Publish a link under its own name */

}
