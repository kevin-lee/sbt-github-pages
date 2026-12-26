package githubpages

import cats.syntax.eq.*
import githubpages.GitHubPagesBranchChecker.CommandResult
import githubpages.github.Data
import hedgehog.*
import hedgehog.runner.*
// `import hedgehog.*` brings `hedgehog.sbt` into scope, which shadows the root `sbt` package.
import _root_.sbt.io.IO as SbtIo

import java.io.File
import java.util
import scala.sys.process.Process

/** The tests with a repository run real `git` commands in a temporary folder.
  *
  * @author Kevin Lee
  * @since 2026-12-27
  */
object GitHubPagesBranchCheckerSpec extends Properties {

  override def tests: List[Test] = List(
    example("exists is false when origin has no such branch", testInOrigin(List("main"), "gh-pages", false)),
    example("exists is true when origin has the branch", testInOrigin(List("main", "gh-pages"), "gh-pages", true)),
    example("exists is true for a branch with a slash", testInOrigin(List("docs/pages"), "docs/pages", true)),
    example(
      "exists is false when only a longer name ends with the branch name",
      testInOrigin(List("docs/gh-pages"), "gh-pages", false)
    ),
    example(
      "exists is false when only a branch named refs/heads/gh-pages exists",
      testInOrigin(List("refs/heads/gh-pages"), "gh-pages", false)
    ),
    /* `gh-pages` must be the first one. `git push` also matches the end of a ref name, so when `origin` has only
     * `refs/heads/refs/heads/gh-pages`, a push to `refs/heads/gh-pages` updates that branch and creates no `gh-pages`.
     */
    example(
      "exists is true when the branch and longer names exist",
      testInOrigin(List("gh-pages", "docs/gh-pages", "refs/heads/gh-pages"), "gh-pages", true)
    ),
    example("exists is false when only a tag has the name", testTag),
    example("exists fails with the message of Git when the repository of origin is missing", testMissingOrigin),
    example("exists fails with the message of Git when there is no origin", testNoOrigin),
    example("exists runs one command without redirections", testCommand),
    example("the failure has the branch, the command, the exit code and the message of Git", testFailureMessage),
    example("the failure says so when Git gives no message", testFailureWithoutGitMessage),
    property("exists finds the exact ref among other refs", testExactRef),
    property("exists fails for every exit code except 0", testExitCodes),
    example("run keeps the exit code, the output and the error output apart", testRun),
  )

  private def exists(
    runCommand: List[String] => CommandResult,
    ghPagesBranch: String,
  ): Either[String, Boolean] =
    GitHubPagesBranchChecker.exists(runCommand, Data.GitHubPagesBranch(ghPagesBranch))

  /** Runs `git` in `dir`. It ignores the Git configuration of the user and every inherited `GIT_*` variable,
    * because a variable such as `GIT_DIR` makes Git work on a different repository.
    */
  private def runIn(dir: File)(command: List[String]): CommandResult = {
    val javaCommand = new util.ArrayList[String]()
    command.foreach(javaCommand.add(_))
    val builder     = new ProcessBuilder(javaCommand).directory(dir)
    val environment = builder.environment()
    environment.keySet().removeIf(name => name.startsWith("GIT_"))
    environment.put("GIT_CONFIG_GLOBAL", "/dev/null")
    environment.put("GIT_CONFIG_NOSYSTEM", "1")
    /* The messages of Git must be in English. */
    environment.put("LC_ALL", "C")
    /* Git must not use a repository in a parent folder. */
    environment.put("GIT_CEILING_DIRECTORIES", dir.getCanonicalFile.getParent)
    GitHubPagesBranchChecker.run(Process(builder))
  }

  private def git(dir: File)(args: String*): Unit = {
    val result = runIn(dir)("git" :: args.toList)
    if (result.exitCode =!= 0) sys.error(s"git ${args.mkString(" ")} failed: ${result.errorOutput.mkString("\n")}")
    else ()
  }

  /** Makes a repository with one commit, and an empty bare repository as `origin` */
  private def withTestRepo(test: File => Result): Result =
    SbtIo.withTemporaryDirectory { tempDir =>
      val origin = new File(tempDir, "origin.git")
      val dir    = new File(tempDir, "repo")
      SbtIo.createDirectory(origin)
      SbtIo.createDirectory(dir)
      git(origin)("init", "--bare")
      git(dir)("init")
      git(dir)("remote", "add", "origin", origin.getCanonicalPath)
      git(dir)("-c", "user.name=a", "-c", "user.email=a@example.com", "commit", "--allow-empty", "-m", "Some commit")
      test(dir)
    }

  private def testInOrigin(branches: List[String], ghPagesBranch: String, expected: Boolean): Result =
    withTestRepo { dir =>
      branches.foreach(branch => git(dir)("push", "origin", s"HEAD:refs/heads/$branch"))
      exists(runIn(dir), ghPagesBranch) ==== Right(expected)
    }

  def testTag: Result =
    withTestRepo { dir =>
      git(dir)("push", "origin", "HEAD:refs/tags/gh-pages")
      exists(runIn(dir), "gh-pages") ==== Right(false)
    }

  private def assertFailure(actual: Either[String, Boolean], expectedParts: List[String]): Result =
    actual match {
      case Left(message) =>
        Result.all(
          expectedParts.map(part => Result.assert(message.contains(part)).log(s"[$part] is not in [$message]"))
        )
      case Right(result) =>
        Result.failure.log(s"Expected a failure but got ${result.toString}")
    }

  def testMissingOrigin: Result =
    withTestRepo { dir =>
      git(dir)("remote", "set-url", "origin", "../missing.git")
      assertFailure(
        exists(runIn(dir), "gh-pages"),
        List("`gh-pages`", "128", "'../missing.git' does not appear to be a git repository")
      )
    }

  def testNoOrigin: Result =
    withTestRepo { dir =>
      git(dir)("remote", "remove", "origin")
      assertFailure(
        exists(runIn(dir), "gh-pages"),
        List("`gh-pages`", "128", "'origin' does not appear to be a git repository")
      )
    }

  /** The fake command fails when it is not the expected one, so the result shows the command. */
  def testCommand: Result =
    exists(
      {
        case List("git", "ls-remote", "--heads", "origin", "refs/heads/gh-pages") =>
          CommandResult(0, List("some-sha\trefs/heads/gh-pages"), List.empty[String])
        case other => sys.error(s"Unexpected command: ${other.mkString("[", "|", "]")}")
      },
      "gh-pages"
    ) ==== Right(true)

  def testFailureMessage: Result =
    exists(_ => CommandResult(128, List.empty[String], List("fatal: first line", "second line")), "docs/pages") ====
      Left(
        """>> ❌ Failed to check whether the GitHub Pages branch (`docs/pages`) exists, because Git could not read `origin`.
          |>> Command: git ls-remote --heads origin refs/heads/docs/pages
          |>> Exit code: 128
          |>> Message from Git:
          |fatal: first line
          |second line""".stripMargin
      )

  def testFailureWithoutGitMessage: Result =
    exists(_ => CommandResult(1, List.empty[String], List.empty[String]), "gh-pages") ====
      Left(
        """>> ❌ Failed to check whether the GitHub Pages branch (`gh-pages`) exists, because Git could not read `origin`.
          |>> Command: git ls-remote --heads origin refs/heads/gh-pages
          |>> Exit code: 1
          |>> Message from Git:
          |(none)""".stripMargin
      )

  private val genName: Gen[String] = Gen.string(Gen.alphaNum, Range.linear(1, 10))

  def testExactRef: Property =
    for {
      branch    <- genName.log("branch")
      prefixes  <- genName.list(Range.linear(0, 5)).log("prefixes")
      hasBranch <- Gen.boolean.log("hasBranch")
    } yield {
      val otherRefs = prefixes.map(prefix => s"refs/heads/$prefix/$branch")
      val refs      = if (hasBranch) otherRefs ++ List(s"refs/heads/$branch") else otherRefs
      exists(_ => CommandResult(0, refs.map(ref => s"some-sha\t$ref"), List.empty[String]), branch) ====
        Right(hasBranch)
    }

  /** The output has the branch, so the exit code alone must cause the failure. */
  def testExitCodes: Property =
    for {
      exitCode <- Gen.int(Range.linear(1, 255)).log("exitCode")
    } yield {
      assertFailure(
        exists(
          _ => CommandResult(exitCode, List("some-sha\trefs/heads/gh-pages"), List("some error")),
          "gh-pages"
        ),
        List(s"Exit code: ${exitCode.toString}", "some error")
      )
    }

  def testRun: Result =
    GitHubPagesBranchChecker.run(
      Process(List("sh", "-c", "echo out1; echo err1 >&2; echo out2; echo err2 >&2; exit 3"))
    ) ====
      CommandResult(3, List("out1", "out2"), List("err1", "err2"))

}
