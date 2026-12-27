package githubpages

import cats.syntax.eq.*
import githubpages.GitHubPagesBranchChecker.CommandResult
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
import scala.sys.process.Process

/** The tests with a repository run real `git` commands in a temporary folder.
  * They never run the real `gh`. Git runs `gh` only for a remote that asks for a login,
  * and the tests with such a remote put a fake `gh` first in the `PATH`.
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
    example("exists runs only the command with the login from gh when it works", testOnlyGhCommand),
    example("exists runs no second command when the first one finds no branch", testNoSecondCommandWithoutBranch),
    example("exists runs the plain command when the one with the login from gh fails", testPlainCommandAfterGh),
    example("exists reads a private origin with the login from gh and saves no login", testLoginFromGh),
    example("exists uses the login from gh when the login of the user is wrong", testWrongUserLogin),
    example("exists reads a private origin with the login of the user when gh has no login", testLoginOfUser),
    example("exists reads a public origin when gh has no login", testPublicOriginWithoutLogin),
    example("exists fails for a private origin when nothing has a login", testPrivateOriginWithoutLogin),
    example(
      "the failure has the branch, and the command, the exit code and the message of both attempts",
      testFailureMessage
    ),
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
  private def runIn(dir: File)(command: List[String]): CommandResult =
    runWithEnv(dir, List.empty[(String, String)])(command)

  private def runWithEnv(dir: File, extraEnv: List[(String, String)])(command: List[String]): CommandResult = {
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
    extraEnv.foreach { case (name, value) => environment.put(name, value) }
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

  private val ghCommand: String =
    "git -c credential.interactive=false -c credential.helper= -c credential.helper=!gh auth git-credential" +
      " ls-remote --heads origin refs/heads/gh-pages"

  private val plainCommand: String = "git ls-remote --heads origin refs/heads/gh-pages"

  /** Returns the results in order, one for each command, and keeps the commands. It fails when there are no more results. */
  private def existsWithResults(results: CommandResult*): (Either[String, Boolean], List[String]) = {
    val commands = new AtomicReference(Vector.empty[String])
    val actual   = exists(
      command => {
        val index = commands.getAndUpdate(_ :+ command.mkString(" ")).length
        results.lift(index).getOrElse(sys.error(s"Unexpected command: ${command.mkString(" ")}"))
      },
      "gh-pages"
    )
    (actual, commands.get.toList)
  }

  private val found: CommandResult = CommandResult(0, List("some-sha\trefs/heads/gh-pages"), List.empty[String])

  def testOnlyGhCommand: Result =
    existsWithResults(found) ==== ((Right(true), List(ghCommand)))

  def testNoSecondCommandWithoutBranch: Result =
    existsWithResults(CommandResult(0, List.empty[String], List.empty[String])) ==== ((Right(false), List(ghCommand)))

  def testPlainCommandAfterGh: Result =
    Result.all(
      List(
        existsWithResults(CommandResult(128, List.empty[String], List("some error")), found) ====
          ((Right(true), List(ghCommand, plainCommand))),
        existsWithResults(
          CommandResult(128, List("some-sha\trefs/heads/gh-pages"), List("some error")),
          CommandResult(0, List.empty[String], List.empty[String])
        ) ==== ((Right(false), List(ghCommand, plainCommand))),
      )
    )

  private val ghLogin: String = "gh-user:gh-password"

  private val userLogin: String = "user:user-password"

  /** @param logins the logins that `origin` got, without repeated ones
    * @param userHelperOperations what Git asked the credential helper of the user to do. `store` saves a login.
    */
  final private case class HttpOriginResult(
    actual: Either[String, Boolean],
    logins: List[String],
    userHelperOperations: List[String],
  )

  /** Uses a local HTTP server with the branch `gh-pages` as `origin`.
    *
    * @param acceptedLogins the logins that can read `origin`. When it is empty, `origin` is public.
    * @param loginInGh the login that the fake `gh` returns. Without it, `gh` fails as when it has no login.
    * @param loginInUserHelper the login that the credential helper in the Git configuration returns
    */
  private def existsInHttpOrigin(
    acceptedLogins: List[String],
    loginInGh: Option[String],
    loginInUserHelper: Option[String],
  )(test: HttpOriginResult => Result): Result =
    withTestRepo { dir =>
      val logins = new AtomicReference(Vector.empty[String])
      val server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress, 0), 0)
      server.createContext(
        "/",
        (exchange: HttpExchange) => {
          val login = Option(exchange.getRequestHeaders.getFirst("Authorization")).fold("no login") { header =>
            new String(Base64.getDecoder.decode(header.stripPrefix("Basic ")), StandardCharsets.UTF_8)
          }
          logins.updateAndGet(_ :+ login)
          if (acceptedLogins.isEmpty || acceptedLogins.contains(login)) {
            val content =
              if (exchange.getRequestURI.getPath.endsWith("/info/refs")) s"${"a" * 40}\trefs/heads/gh-pages\n"
              else "ref: refs/heads/main\n"
            val bytes   = content.getBytes(StandardCharsets.UTF_8)
            exchange.getResponseHeaders.add("Content-Type", "text/plain")
            exchange.sendResponseHeaders(200, bytes.length.toLong)
            exchange.getResponseBody.write(bytes)
          } else {
            exchange.getResponseHeaders.add("WWW-Authenticate", "Basic realm=\"test\"")
            exchange.sendResponseHeaders(401, -1L)
          }
          exchange.close()
        }
      )
      server.start()
      try {
        val bin           = new File(dir.getParentFile, "bin")
        val userHelperLog = new File(dir.getParentFile, "user-helper.log")

        writeScript(new File(bin, "gh"), "auth git-credential get", loginInGh, "")
        writeScript(
          new File(bin, "user-helper"),
          "get",
          loginInUserHelper,
          s"""echo "$$1" >> '${userHelperLog.getCanonicalPath}'"""
        )

        val port = server.getAddress.getPort.toString
        git(dir)("remote", "set-url", "origin", s"http://127.0.0.1:$port/some-org/some-repo.git")
        git(dir)("config", "credential.helper", s"!'${new File(bin, "user-helper").getCanonicalPath}'")

        val env    = List(
          "PATH"                -> s"${bin.getCanonicalPath}${File.pathSeparator}${sys.env.getOrElse("PATH", "")}",
          "NO_PROXY"            -> "127.0.0.1",
          "no_proxy"            -> "127.0.0.1",
          /* Git must not ask the person who runs the tests for a login. */
          "GIT_TERMINAL_PROMPT" -> "0",
          "SSH_ASKPASS"         -> "",
        )
        val actual = exists(runWithEnv(dir, env), "gh-pages")
        test(
          HttpOriginResult(
            actual,
            logins.get.toList.distinct,
            if (userHelperLog.exists) SbtIo.readLines(userHelperLog).distinct else List.empty[String],
          )
        )
      } finally server.stop(0)
    }

  /** Writes a credential helper that returns the login only for the given arguments, and fails without a login */
  private def writeScript(file: File, argumentsOfGet: String, login: Option[String], firstCommand: String): Unit = {
    val returnLogin = login.map(_.split(':')) match {
      case Some(Array(username, password)) => s"echo username=$username; echo password=$password"
      case Some(_) | None => "exit 1"
    }
    SbtIo.write(
      file,
      s"""#!/bin/sh
         |$firstCommand
         |if [ "$$*" = "$argumentsOfGet" ]; then
         |  $returnLogin
         |fi
         |""".stripMargin
    )
    val _           = file.setExecutable(true)
  }

  def testLoginFromGh: Result =
    existsInHttpOrigin(List(ghLogin), loginInGh = Some(ghLogin), loginInUserHelper = None)(
      _ ==== HttpOriginResult(Right(true), List("no login", ghLogin), List.empty[String])
    )

  def testWrongUserLogin: Result =
    existsInHttpOrigin(List(ghLogin), loginInGh = Some(ghLogin), loginInUserHelper = Some(userLogin))(
      _ ==== HttpOriginResult(Right(true), List("no login", ghLogin), List.empty[String])
    )

  def testLoginOfUser: Result =
    existsInHttpOrigin(List(userLogin), loginInGh = None, loginInUserHelper = Some(userLogin))(
      _ ==== HttpOriginResult(Right(true), List("no login", userLogin), List("get", "store"))
    )

  def testPublicOriginWithoutLogin: Result =
    existsInHttpOrigin(List.empty[String], loginInGh = None, loginInUserHelper = None) { result =>
      Result.all(
        List(
          result.actual ==== Right(true),
          result.logins ==== List("no login"),
        )
      )
    }

  def testPrivateOriginWithoutLogin: Result =
    existsInHttpOrigin(List(ghLogin), loginInGh = None, loginInUserHelper = None) { result =>
      Result.all(
        List(
          assertFailure(result.actual, List("`gh-pages`", ghCommand, plainCommand, "Exit code: 128", "fatal: ")),
          result.logins ==== List("no login"),
        )
      )
    }

  def testFailureMessage: Result =
    existsWithResults(
      CommandResult(128, List.empty[String], List("fatal: first line", "second line")),
      CommandResult(129, List.empty[String], List("fatal: other line")),
    ) ==== (
      (
        Left(
          s""">> ❌ Failed to check whether the GitHub Pages branch (`gh-pages`) exists, because Git could not read `origin`.
             |>> 1. With the login from `gh`
             |>> Command: $ghCommand
             |>> Exit code: 128
             |>> Message from Git:
             |fatal: first line
             |second line
             |>> 2. With the Git configuration of the user
             |>> Command: $plainCommand
             |>> Exit code: 129
             |>> Message from Git:
             |fatal: other line""".stripMargin
        ),
        List(ghCommand, plainCommand)
      )
    )

  def testFailureWithoutGitMessage: Result =
    existsWithResults(
      CommandResult(1, List.empty[String], List.empty[String]),
      CommandResult(2, List.empty[String], List.empty[String]),
    ) ==== (
      (
        Left(
          s""">> ❌ Failed to check whether the GitHub Pages branch (`gh-pages`) exists, because Git could not read `origin`.
             |>> 1. With the login from `gh`
             |>> Command: $ghCommand
             |>> Exit code: 1
             |>> Message from Git:
             |(none)
             |>> 2. With the Git configuration of the user
             |>> Command: $plainCommand
             |>> Exit code: 2
             |>> Message from Git:
             |(none)""".stripMargin
        ),
        List(ghCommand, plainCommand)
      )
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
