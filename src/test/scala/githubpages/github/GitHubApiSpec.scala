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
import loggerf.logger.CanLog
// `import hedgehog.*` brings `hedgehog.sbt` into scope, which shadows the root `sbt` package.
import _root_.sbt.io.IO as SbtIo

import java.io.File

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
      "commitAndPush0 returns RequestFailure(JsonParsingError) when GitHub rejects the tree as too large (#290)",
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
            case Left(GitHubError.RequestFailure(GHError.JsonParsingError(message, _)))
                 if message.contains("Sorry, your request timed out") =>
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

  private def batchSize(batch: NonEmptyList[TreeData]): Long = batch.toList.map(GitHubApi.treeDataSize(_).toLong).sum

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
              case Left(GitHubError.RequestFailure(GHError.JsonParsingError(_, _))) =>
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
            case Left(GitHubError.RequestFailure(GHError.JsonParsingError(message, _)))
                 if message.contains("Sorry, your request timed out") =>
          },
          (FakeGitHubServer.treeRequests(state).map(_.length) ==== Right(1))
            .log("It should stop after the first failure"),
          FakeGitHubServer.commitRequests(state) ==== Right(List.empty[NewCommitRequest]),
          FakeGitHubServer.updateReferenceRequests(state) ==== Right(List.empty[UpdateReferenceRequest]),
        )
      )
    }

  /* } #290: Build the tree incrementally */

}
