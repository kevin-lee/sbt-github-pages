package githubpages

import githubpages.github.Data
import hedgehog.*
import hedgehog.runner.*
// `import hedgehog.*` brings `hedgehog.sbt` into scope, which shadows the root `sbt` package.
import _root_.sbt.io.IO as SbtIo

import java.io.File
import java.util
import java.util.concurrent.atomic.AtomicReference
import scala.sys.process.{Process, ProcessLogger}
import scala.util.{Failure, Success, Try}

/** The tests with a repository run real `git` commands, such as `git rm -rf .`, in a temporary folder.
  * They never run `gh`, because `gh auth setup-git` changes the global Git configuration.
  *
  * @author Kevin Lee
  * @since 2026-12-26
  */
object GitHubPagesBranchCreatorSpec extends Properties {

  override def tests: List[Test] = List(
    example("create pushes the branch with one empty commit to origin", testPushedBranch("gh-pages")),
    example("create pushes a branch with a slash in its name", testPushedBranch("docs/pages")),
    example("create leaves the current branch, its files and the other branches as they were", testNothingElseChanged),
    example("create runs the commands in order", testCommands),
    example("create logs each message in order", testLogMessages),
    example("create passes on the exception of gh and does not push", testGhFailure),
    example("create passes on the exception of git and runs no other command", testGitFailure),
    example("create needs no GITHUB_TOKEN when useGitHubToken is false", testNoTokenRequired),
    example("create runs no command when GITHUB_TOKEN is not set", testTokenMissing(Map.empty[String, String])),
    example("create runs no command when GITHUB_TOKEN is blank", testTokenMissing(Map("GITHUB_TOKEN" -> " \t"))),
  )

  private val currentBranch = "feature/some-work"

  private val envWithToken = Map("GITHUB_TOKEN" -> "some-token")

  final private class Recorder {
    private val recorded: AtomicReference[Vector[String]] = new AtomicReference(Vector.empty[String])

    def add(value: String): Unit = {
      recorded.updateAndGet(values => values :+ value)
      ()
    }

    def values: List[String] = recorded.get.toList
  }

  private def create(
    runCommand: List[String] => String,
    log: String => Unit,
    env: Map[String, String],
    useGitHubToken: Boolean,
    ghPagesBranch: String,
  ): Either[String, Unit] =
    GitHubPagesBranchCreator.create(
      runCommand,
      message => log(message),
      env,
      useGitHubToken,
      Data.GitHubRepo(Data.GitHubRepo.Org("some-org"), Data.GitHubRepo.Repo("some-repo")),
      Data.GitHubPagesBranch(ghPagesBranch),
      Data.Branch(currentBranch),
    )

  /** Runs `git` in `dir`. It ignores the Git configuration of the user and every inherited `GIT_*` variable,
    * because a variable such as `GIT_DIR` makes Git work on a different repository.
    */
  private def git(dir: File)(args: List[String]): String = {
    val command     = new util.ArrayList[String]()
    ("git" :: args).foreach(command.add(_))
    val builder     = new ProcessBuilder(command).directory(dir)
    val environment = builder.environment()
    environment.keySet().removeIf(name => name.startsWith("GIT_"))
    environment.put("GIT_CONFIG_GLOBAL", "/dev/null")
    environment.put("GIT_CONFIG_NOSYSTEM", "1")
    Process(builder).!!(ProcessLogger(_ => ()))
  }

  private def refsOf(repo: File): List[String] =
    git(repo)(List("for-each-ref", "--format=%(refname) %(objectname)")).linesIterator.toList

  final private case class TestRepo(dir: File, origin: File)

  /** Makes a bare repository as `origin`, and a repository with the branches `main` and `currentBranch` */
  private def withTestRepo(test: TestRepo => Result): Result =
    SbtIo.withTemporaryDirectory { tempDir =>
      val origin = new File(tempDir, "origin.git")
      val dir    = new File(tempDir, "repo")
      SbtIo.createDirectory(origin)
      SbtIo.createDirectory(dir)

      git(origin)(List("init", "--bare"))
      git(dir)(List("init"))

      val topLevel = git(dir)(List("rev-parse", "--show-toplevel")).trim
      if (new File(topLevel).getCanonicalPath.contentEquals(dir.getCanonicalPath)) {
        git(dir)(List("symbolic-ref", "HEAD", "refs/heads/main"))
        git(dir)(List("remote", "add", "origin", origin.getCanonicalPath))
        commitFile(dir, "README.md", "some readme")
        git(dir)(List("checkout", "-b", currentBranch))
        commitFile(dir, "docs/guide/index.md", "some guide")
        git(dir)(List("push", "origin", "main", currentBranch))
        test(TestRepo(dir, origin))
      } else {
        Result.failure.log(s"Git works on $topLevel and not on the test repository ${dir.getCanonicalPath}")
      }
    }

  private def commitFile(dir: File, path: String, content: String): Unit = {
    SbtIo.write(new File(dir, path), content)
    git(dir)(List("add", path))
    git(dir)(List("-c", "user.name=Some Author", "-c", "user.email=author@example.com", "commit", "-m", s"Add $path"))
    ()
  }

  /** Runs only `git`, and only in the test repository. It records `gh` and does not run it. */
  private def runInTestRepo(testRepo: TestRepo, commands: Recorder, gh: () => String)(command: List[String]): String = {
    commands.add(command.mkString("[", "|", "]"))
    command match {
      case "git" :: args => git(testRepo.dir)(args)
      case "gh" :: _ => gh()
      case _ => sys.error(s"The test must not run ${command.mkString(" ")}")
    }
  }

  private def createInTestRepo(testRepo: TestRepo, ghPagesBranch: String): Either[String, Unit] =
    create(runInTestRepo(testRepo, new Recorder, () => ""), _ => (), envWithToken, useGitHubToken = true, ghPagesBranch)

  private def testPushedBranch(ghPagesBranch: String): Result =
    withTestRepo { testRepo =>
      val result = createInTestRepo(testRepo, ghPagesBranch)
      val origin = git(testRepo.origin)(_)
      val author = "github-actions[bot] <github-actions[bot]@users.noreply.github.com>"
      Result.all(
        List(
          result ==== Right(()),
          origin(List("rev-list", "--count", s"refs/heads/$ghPagesBranch")).trim ==== "1",
          origin(
            List("log", "--format=parents=%P%nauthor=%an <%ae>%ncommitter=%cn <%ce>%nmessage=%B", ghPagesBranch)
          ).trim ====
            s"""parents=
               |author=$author
               |committer=$author
               |message=Add $ghPagesBranch branch""".stripMargin,
          origin(List("ls-tree", "-r", ghPagesBranch)) ==== "",
        )
      )
    }

  def testNothingElseChanged: Result =
    withTestRepo { testRepo =>
      val repo             = git(testRepo.dir)(_)
      val headBefore       = repo(List("rev-parse", "HEAD"))
      val originRefsBefore = refsOf(testRepo.origin)

      val result = createInTestRepo(testRepo, "gh-pages")
      Result.all(
        List(
          result ==== Right(()),
          repo(List("rev-parse", "--abbrev-ref", "HEAD")).trim ==== currentBranch,
          repo(List("rev-parse", "HEAD")) ==== headBefore,
          repo(List("status", "--porcelain")) ==== "",
          SbtIo.read(new File(testRepo.dir, "README.md")) ==== "some readme",
          SbtIo.read(new File(testRepo.dir, "docs/guide/index.md")) ==== "some guide",
          originRefsBefore.length ==== 2,
          refsOf(testRepo.origin).filterNot(_.startsWith("refs/heads/gh-pages ")) ==== originRefsBefore,
        )
      )
    }

  private val expectedCommands: List[String] = List(
    "[git|config|user.name|github-actions[bot]]",
    "[git|config|user.email|github-actions[bot]@users.noreply.github.com]",
    "[git|checkout|--orphan|gh-pages]",
    "[git|rm|-rf|.]",
    "[git|commit|--allow-empty|-m|Add gh-pages branch]",
    "[gh|auth|setup-git]",
    "[git|push|origin|gh-pages]",
    "[git|checkout|feature/some-work]",
  )

  def testCommands: Result =
    withTestRepo { testRepo =>
      val commands = new Recorder
      val result   = create(
        runInTestRepo(testRepo, commands, () => ""),
        _ => (),
        envWithToken,
        useGitHubToken = true,
        "gh-pages"
      )
      Result.all(
        List(
          result ==== Right(()),
          commands.values ==== expectedCommands,
        )
      )
    }

  private val firstMessage: String =
    """>> The GitHub Pages branch (`gh-pages`) does not exist so create it.
      |>> ------------------------------------------------------------------------------
      |>> NOTE: If it fails with permission error, please follow the instructions below:
      |     - visit https://github.com/some-org/some-repo/settings/actions
      |     - From `Workflow permissions` section,
      |       1. Section `Read and write permissions`
      |       2. Check `Allow GitHub Actions to create and approve pull requests`
      |       3. Save
      |>> ------------------------------------------------------------------------------
      |""".stripMargin

  /** The commands do not run here, so the output of each command is always the same. */
  def testLogMessages: Result = {
    val messages = new Recorder
    val result   =
      create(
        command => s"output of ${command.take(2).mkString(" ")}",
        messages.add,
        envWithToken,
        useGitHubToken = true,
        "gh-pages"
      )
    Result.all(
      List(
        result ==== Right(()),
        messages.values ==== List(
          firstMessage,
          ">> ✅ The required GITHUB_TOKEN environment variable is set.",
          ">> Current branch=feature/some-work",
          """>> Running: git config user.name "github-actions[bot]"""",
          "output of git config",
          """>> Running: git config user.email "github-actions[bot]@users.noreply.github.com"""",
          "output of git config",
          ">> Running: git checkout --orphan gh-pages",
          "output of git checkout",
          ">> Running: git rm -rf .",
          "output of git rm",
          ">> Running: git commit --allow-empty -m Add gh-pages branch",
          "output of git commit",
          ">> Running: gh auth setup-git",
          "output of gh auth",
          ">> Running: git push origin gh-pages",
          "output of git push",
          ">> Running: `git checkout feature/some-work` to switched back to feature/some-work",
          "output of git checkout",
          """>> ---------------------------------------------------------------
            |   Now, please make sure to set up github pages
            |     - Visit https://github.com/some-org/some-repo/settings/pages
            |     - Choose gh-pages from the `Branch` dropdown
            |>> ---------------------------------------------------------------
            |""".stripMargin,
        ),
      )
    )
  }

  def testGhFailure: Result =
    withTestRepo { testRepo =>
      val commands         = new Recorder
      val originRefsBefore = refsOf(testRepo.origin)

      val result = Try(
        create(
          runInTestRepo(testRepo, commands, () => sys.error("gh failed")),
          _ => (),
          envWithToken,
          useGitHubToken = true,
          "gh-pages"
        )
      )
      Result.all(
        List(
          result.toEither.left.map(_.getMessage) ==== Left("gh failed"),
          commands.values ==== expectedCommands.take(6),
          refsOf(testRepo.origin) ==== originRefsBefore,
        )
      )
    }

  def testGitFailure: Result =
    withTestRepo { testRepo =>
      val commands = new Recorder
      // `git checkout --orphan` fails when the branch exists in the local repository.
      git(testRepo.dir)(List("branch", "gh-pages"))

      val result = Try(
        create(runInTestRepo(testRepo, commands, () => ""), _ => (), envWithToken, useGitHubToken = true, "gh-pages")
      )
      Result.all(
        List(
          result match {
            case Failure(_) => Result.success
            case Success(_) => Result.failure.log("Expected an exception but the branch creation did not fail")
          },
          commands.values ==== expectedCommands.take(3),
          SbtIo.read(new File(testRepo.dir, "docs/guide/index.md")) ==== "some guide",
        )
      )
    }

  def testNoTokenRequired: Result = {
    val commands = new Recorder
    val messages = new Recorder
    val result   = create(
      command => {
        commands.add(command.mkString("[", "|", "]"))
        ""
      },
      messages.add,
      Map.empty[String, String],
      useGitHubToken = false,
      "gh-pages"
    )
    Result.all(
      List(
        result ==== Right(()),
        commands.values ==== expectedCommands,
        messages.values.slice(1, 2) ==== List(
          ">> ✅ gitHubPagesUseGithubTokenForGitHubPagesBranchCreation is `false` so ignore checking the availability of `GITHUB_TOKEN`"
        ),
      )
    )
  }

  private def testTokenMissing(env: Map[String, String]): Result = {
    val commands = new Recorder
    val messages = new Recorder
    val result   = create(
      command => {
        commands.add(command.mkString("[", "|", "]"))
        ""
      },
      messages.add,
      env,
      useGitHubToken = true,
      "gh-pages"
    )
    Result.all(
      List(
        result ==== Left(
          raw""">> ❌ The required GITHUB_TOKEN environment variable is not set. Please set it.
            |e.g.)
            |      - name: Publish to GitHub Pages
            |        env:
            |          GITHUB_TOKEN: $${{ secrets.GITHUB_TOKEN }}
            |
            |---
            |Or if you're running it locally and your `gh` (GitHub CLI) is already authenticated,
            |set `gitHubPagesUseGithubTokenForGitHubPagesBranchCreation` to `false` so it will not use `GITHUB_TOKEN`.
            |
            |e.g.)
            |      gitHubPagesUseGithubTokenForGitHubPagesBranchCreation := false
            |""".stripMargin
        ),
        commands.values ==== List.empty[String],
        messages.values ==== List(firstMessage),
      )
    )
  }

}
