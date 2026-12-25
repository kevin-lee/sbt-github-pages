package githubpages

import githubpages.github.Data
import hedgehog.*
import hedgehog.runner.*
// `import hedgehog.*` brings `hedgehog.sbt` into scope, which shadows the root `sbt` package.
import _root_.sbt.io.IO as SbtIo

import com.sun.net.httpserver.{HttpExchange, HttpServer}

import java.io.File
import java.net.{InetAddress, InetSocketAddress}
import java.nio.charset.StandardCharsets
import java.util
import java.util.Base64
import java.util.concurrent.atomic.AtomicReference
import scala.sys.process.{Process, ProcessLogger}
import scala.util.Try

/** The tests with a repository run real `git` commands in a temporary folder.
  * They never run the real `gh`. Git runs `gh` only for a remote that asks for a login,
  * and the test with such a remote puts a fake `gh` first in the `PATH`.
  *
  * @author Kevin Lee
  * @since 2026-12-26
  */
object GitHubPagesBranchCreatorSpec extends Properties {

  override def tests: List[Test] = List(
    example("create pushes the branch with one empty commit to origin", testPushedBranch("gh-pages")),
    example("create pushes a branch with a slash in its name", testPushedBranch("docs/pages")),
    example("create changes nothing else, also with uncommitted changes", testNothingElseChanged),
    example("create works when the branch exists only in the local repository", testLocalBranchExists),
    example("create runs the commands in order", testCommands),
    example("create logs each message in order", testLogMessages),
    example("create runs the commands when the log does not evaluate the messages", testLogWithoutEvaluation),
    example("create gets the login for the push only from gh", testLoginFromGh),
    example("create changes nothing when git hash-object fails", testCommandFailure("hash-object", 1)),
    example("create changes nothing when git commit-tree fails", testCommandFailure("commit-tree", 2)),
    example("create changes nothing when git push fails", testCommandFailure("push", 3)),
    example("create does not replace a branch that exists on origin", testOriginBranchExists),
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
    log: (=> String) => Unit,
    env: Map[String, String],
    useGitHubToken: Boolean,
    ghPagesBranch: String,
  ): Either[String, Unit] =
    GitHubPagesBranchCreator.create(
      runCommand,
      log,
      env,
      useGitHubToken,
      Data.GitHubRepo(Data.GitHubRepo.Org("some-org"), Data.GitHubRepo.Repo("some-repo")),
      Data.GitHubPagesBranch(ghPagesBranch),
    )

  /** Runs `git` in `dir`. It ignores the Git configuration of the user and every inherited `GIT_*` variable,
    * because a variable such as `GIT_DIR` makes Git work on a different repository.
    */
  private def git(dir: File)(args: List[String]): String =
    gitWithEnv(dir, List.empty[(String, String)])(args)

  private def gitWithEnv(dir: File, extraEnv: List[(String, String)])(args: List[String]): String = {
    val command     = new util.ArrayList[String]()
    ("git" :: args).foreach(command.add(_))
    val builder     = new ProcessBuilder(command).directory(dir)
    val environment = builder.environment()
    environment.keySet().removeIf(name => name.startsWith("GIT_"))
    environment.put("GIT_CONFIG_GLOBAL", "/dev/null")
    environment.put("GIT_CONFIG_NOSYSTEM", "1")
    extraEnv.foreach { case (name, value) => environment.put(name, value) }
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

  /** Runs only `git`, and only in the test repository */
  private def runInTestRepo(testRepo: TestRepo, commands: Recorder)(command: List[String]): String = {
    commands.add(command.mkString("[", "|", "]"))
    command match {
      case "git" :: args => git(testRepo.dir)(args)
      case _ => sys.error(s"The test must not run ${command.mkString(" ")}")
    }
  }

  private def createInTestRepo(testRepo: TestRepo, ghPagesBranch: String): Either[String, Unit] =
    create(
      runInTestRepo(testRepo, new Recorder),
      message => { val _ = message },
      envWithToken,
      useGitHubToken = true,
      ghPagesBranch
    )

  /** Makes a staged change, a change that is not staged, a deleted file, a staged new file and an untracked file */
  private def makeUncommittedChanges(testRepo: TestRepo): Unit = {
    val repo = git(testRepo.dir)(_)
    commitFile(testRepo.dir, "deleted.txt", "some deleted file")
    SbtIo.write(new File(testRepo.dir, "README.md"), "staged readme")
    repo(List("add", "README.md"))
    SbtIo.write(new File(testRepo.dir, "README.md"), "changed readme")
    SbtIo.write(new File(testRepo.dir, "docs/guide/index.md"), "changed guide")
    SbtIo.delete(new File(testRepo.dir, "deleted.txt"))
    SbtIo.write(new File(testRepo.dir, "new.txt"), "some new file")
    repo(List("add", "new.txt"))
    SbtIo.write(new File(testRepo.dir, "untracked.txt"), "some untracked file")
  }

  /** The current branch, the local branches, the index, the files and the Git configuration of the test repository */
  private def stateOf(testRepo: TestRepo): List[String] = {
    val repo  = git(testRepo.dir)(_)
    val files = List("README.md", "docs/guide/index.md", "deleted.txt", "new.txt", "untracked.txt")
    List(
      repo(List("symbolic-ref", "HEAD")),
      repo(List("for-each-ref", "refs/heads", "refs/tags")),
      repo(List("ls-files", "--stage")),
      repo(List("status", "--porcelain")),
      SbtIo.read(new File(testRepo.dir, ".git/config")),
    ) ++ files.map { path =>
      val file = new File(testRepo.dir, path)
      if (file.exists) s"$path: ${SbtIo.read(file)}" else s"$path does not exist"
    }
  }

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
      makeUncommittedChanges(testRepo)
      val stateBefore      = stateOf(testRepo)
      val originRefsBefore = refsOf(testRepo.origin)

      val result = createInTestRepo(testRepo, "gh-pages")
      Result.all(
        List(
          result ==== Right(()),
          stateOf(testRepo) ==== stateBefore,
          originRefsBefore.length ==== 2,
          refsOf(testRepo.origin).length ==== 3,
          refsOf(testRepo.origin).filterNot(_.startsWith("refs/heads/gh-pages ")) ==== originRefsBefore,
        )
      )
    }

  def testLocalBranchExists: Result =
    withTestRepo { testRepo =>
      git(testRepo.dir)(List("branch", "gh-pages"))
      val stateBefore = stateOf(testRepo)

      val result = createInTestRepo(testRepo, "gh-pages")
      Result.all(
        List(
          result ==== Right(()),
          stateOf(testRepo) ==== stateBefore,
          git(testRepo.origin)(List("rev-list", "--count", "refs/heads/gh-pages")).trim ==== "1",
        )
      )
    }

  /** The output of the commands when they do not run */
  private def fakeOutput(command: List[String]): String =
    if (command.contains("hash-object")) "some-tree\n"
    else if (command.contains("commit-tree")) "some-commit\n"
    else "some output of push"

  private val expectedCommands: List[String] = List(
    "[git|hash-object|-t|tree|-w|/dev/null]",
    "[git|-c|user.name=github-actions[bot]|-c|user.email=github-actions[bot]@users.noreply.github.com" +
      "|commit-tree|some-tree|-m|Add gh-pages branch]",
    "[git|-c|credential.interactive=false|-c|credential.helper=|-c|credential.helper=!gh auth git-credential" +
      "|push|origin|some-commit:refs/heads/gh-pages]",
  )

  private def recordAndFake(commands: Recorder)(command: List[String]): String = {
    commands.add(command.mkString("[", "|", "]"))
    fakeOutput(command)
  }

  def testCommands: Result = {
    val commands = new Recorder
    val result   =
      create(
        recordAndFake(commands),
        message => { val _ = message },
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

  /** `sbt.util.Logger` does not evaluate an info message when the log level is higher, for example with `sbt -error`. */
  def testLogWithoutEvaluation: Result = {
    val commands = new Recorder
    val result   = create(recordAndFake(commands), _ => (), envWithToken, useGitHubToken = true, "gh-pages")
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
        fakeOutput,
        message => messages.add(message),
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
          ">> Running: git hash-object -t tree -w /dev/null",
          "some-tree\n",
          ">> Running: git -c user.name=github-actions[bot] -c user.email=github-actions[bot]@users.noreply.github.com" +
            " commit-tree some-tree -m Add gh-pages branch",
          "some-commit\n",
          ">> Running: git -c credential.interactive=false -c credential.helper=" +
            " -c credential.helper=!gh auth git-credential push origin some-commit:refs/heads/gh-pages",
          "some output of push",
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

  /** The remote is a local HTTP server that asks for a login and always rejects it, so the push fails.
    * The fake `gh` returns the login only for `gh auth git-credential get`.
    */
  def testLoginFromGh: Result =
    withTestRepo { testRepo =>
      val logins = new Recorder
      val server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress, 0), 0)
      server.createContext(
        "/",
        (exchange: HttpExchange) => {
          logins.add(Option(exchange.getRequestHeaders.getFirst("Authorization")).getOrElse("no login"))
          exchange.getResponseHeaders.add("WWW-Authenticate", "Basic realm=\"test\"")
          exchange.sendResponseHeaders(401, -1L)
          exchange.close()
        }
      )
      server.start()
      try {
        val bin    = new File(testRepo.dir.getParentFile, "bin")
        val fakeGh = new File(bin, "gh")
        SbtIo.write(
          fakeGh,
          """#!/bin/sh
            |if [ "$*" = "auth git-credential get" ]; then
            |  echo "username=gh-user"
            |  echo "password=gh-password"
            |fi
            |""".stripMargin
        )
        fakeGh.setExecutable(true)

        val host        = s"http://127.0.0.1:${server.getAddress.getPort.toString}"
        val repo        = git(testRepo.dir)(_)
        repo(List("remote", "set-url", "origin", s"$host/some-org/some-repo.git"))
        val userHelper  = "!f() { echo username=other-user; echo password=other-password; }; f"
        repo(List("config", "credential.helper", userHelper))
        repo(List("config", s"credential.$host.helper", userHelper))
        val stateBefore = stateOf(testRepo)

        val gitEnv  = List(
          "PATH"     -> s"${bin.getCanonicalPath}${File.pathSeparator}${sys.env.getOrElse("PATH", "")}",
          "NO_PROXY" -> "127.0.0.1",
          "no_proxy" -> "127.0.0.1",
        )
        val result  = Try(
          create(
            command => gitWithEnv(testRepo.dir, gitEnv)(command.drop(1)),
            message => { val _ = message },
            envWithToken,
            useGitHubToken = true,
            "gh-pages"
          )
        )
        val ghLogin = Base64.getEncoder.encodeToString("gh-user:gh-password".getBytes(StandardCharsets.UTF_8))
        Result.all(
          List(
            Result.assert(result.isFailure).log("Expected an exception but the push did not fail"),
            logins.values ==== List("no login", s"Basic $ghLogin"),
            stateOf(testRepo) ==== stateBefore,
          )
        )
      } finally server.stop(0)
    }

  private def testCommandFailure(subcommand: String, expectedNumberOfCommands: Int): Result =
    withTestRepo { testRepo =>
      makeUncommittedChanges(testRepo)
      val commands         = new Recorder
      val stateBefore      = stateOf(testRepo)
      val originRefsBefore = refsOf(testRepo.origin)

      val result = Try(
        create(
          command => {
            commands.add(command.mkString(" "))
            if (command.contains(subcommand)) sys.error(s"$subcommand failed")
            else runInTestRepo(testRepo, new Recorder)(command)
          },
          message => { val _ = message },
          envWithToken,
          useGitHubToken = true,
          "gh-pages"
        )
      )
      Result.all(
        List(
          result.toEither.left.map(_.getMessage) ==== Left(s"$subcommand failed"),
          commands.values.length ==== expectedNumberOfCommands,
          stateOf(testRepo) ==== stateBefore,
          refsOf(testRepo.origin) ==== originRefsBefore,
        )
      )
    }

  def testOriginBranchExists: Result =
    withTestRepo { testRepo =>
      git(testRepo.dir)(List("push", "origin", "main:refs/heads/gh-pages"))
      makeUncommittedChanges(testRepo)
      val stateBefore      = stateOf(testRepo)
      val originRefsBefore = refsOf(testRepo.origin)

      val result = Try(createInTestRepo(testRepo, "gh-pages"))
      Result.all(
        List(
          Result.assert(result.isFailure).log("Expected an exception but the push did not fail"),
          stateOf(testRepo) ==== stateBefore,
          refsOf(testRepo.origin) ==== originRefsBefore,
        )
      )
    }

  def testNoTokenRequired: Result = {
    val commands = new Recorder
    val messages = new Recorder
    val result   = create(
      recordAndFake(commands),
      message => messages.add(message),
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
      recordAndFake(commands),
      message => messages.add(message),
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
