package githubpages.github

import cats.data.{NonEmptyList, NonEmptyVector}
import cats.effect.testkit.TestControl
import cats.effect.unsafe.implicits.global
import cats.effect.{IO, Ref}
import cats.syntax.all.*
import effectie.instances.ce3.fx.ioFx
import github4s.{GHError, GithubConfig}
import github4s.domain.{Ref as GitRef, *}
import githubpages.github.FakeGitHubServer.State
import hedgehog.*
import hedgehog.runner.*
import io.circe.Json
import loggerf.logger.CanLog
import org.http4s.Status
// `import hedgehog.*` brings `hedgehog.sbt` into scope, which shadows the root `sbt` package.
import _root_.sbt.io.IO as SbtIo

import java.io.File
import scala.concurrent.duration.*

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
    example("batchTreeData returns no batch for no tree entry", testBatchTreeDataEmpty),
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
  ): (Either[GitHubError, Option[GitRef]], State) = {
    val program = for {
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
                      allDirs(baseDir),
                      isText,
                      GitHubApi.essentialHeaders,
                      forcePush,
                      treeBatchConfig,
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

  private def genTreeDataList: Gen[List[TreeData]] = genTreeData.list(Range.linear(0, 100))

  private def genTreeBatchConfig: Gen[Data.TreeBatchConfig] =
    for {
      maxEntries <- Gen.int(Range.linear(1, 50))
      maxBytes   <- Gen.int(Range.linear(1, 5000))
    } yield Data.TreeBatchConfig(maxEntries, maxBytes)

  /* The size of the request body for the batch that batchTreeData uses. */
  private def batchSize(batch: NonEmptyList[TreeData]): Long =
    GitHubApi.treeRequestOverheadBytes.toLong + batch.toList.map(GitHubApi.treeDataSize(_).toLong).sum

  def testBatchTreeDataEmpty: Result =
    GitHubApi.batchTreeData(List.empty[TreeData], GitHubApi.defaultTreeBatchConfig) ====
      List.empty[NonEmptyList[TreeData]]

  def testBatchTreeDataKeepsOrder: Property =
    for {
      treeData        <- genTreeDataList.log("treeData")
      treeBatchConfig <- genTreeBatchConfig.log("treeBatchConfig")
    } yield GitHubApi.batchTreeData(treeData, treeBatchConfig).flatMap(_.toList) ==== treeData

  def testBatchTreeDataMaxEntries: Property =
    for {
      treeData        <- genTreeDataList.log("treeData")
      treeBatchConfig <- genTreeBatchConfig.log("treeBatchConfig")
    } yield {
      val batches = GitHubApi.batchTreeData(treeData, treeBatchConfig)
      Result.all(batches.map(batch => Result.assert(batch.length <= treeBatchConfig.maxEntries).log(s"batch: $batch")))
    }

  def testBatchTreeDataMaxBytes: Property =
    for {
      treeData        <- genTreeDataList.log("treeData")
      treeBatchConfig <- genTreeBatchConfig.log("treeBatchConfig")
    } yield {
      val batches = GitHubApi.batchTreeData(treeData, treeBatchConfig)
      Result.all(
        batches.map(batch =>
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
        batches.zip(batches.drop(1)).map {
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
      treeData <- genJsonSensitiveTreeData.list(Range.linear(0, 50)).log("treeData")
      maxBytes <- Gen.int(Range.linear(100, 20000)).log("maxBytes")
      baseTree <- Gen.string(Gen.hexit, Range.singleton(40)).option.log("baseTree")
    } yield {
      val batches = GitHubApi.batchTreeData(treeData, Data.TreeBatchConfig(Int.MaxValue, maxBytes))
      Result.all(
        batches.map { batch =>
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

  private def runDoesBranchExist(config: FakeGitHubServer.Config, branch: String): (Boolean, State) =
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
                        )
          finalState <- state.get
        } yield (exists, finalState)
      )
      .unsafeRunSync()

  def testDoesBranchExist: Result = {
    val config           = FakeGitHubServer.Config.default
    val (exists, _)      = runDoesBranchExist(config, config.branch)
    val (missing, state) = runDoesBranchExist(config, "no-such-branch")
    Result.all(List(exists ==== true, missing ==== false, state.requests.length ==== 1))
  }

  def testDoesBranchExistRetry: Result = {
    val config          = FakeGitHubServer.Config.default.copy(failures = List(serverError("GET", "/branches/", 1)))
    val (exists, state) = runDoesBranchExist(config, config.branch)
    Result.all(List(exists ==== true, state.requests.length ==== 2))
  }

  /* } #295: Skip unchanged files and retry failed requests */

}
