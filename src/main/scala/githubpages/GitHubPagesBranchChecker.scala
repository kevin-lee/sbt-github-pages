package githubpages

import cats.syntax.all.*
import githubpages.github.Data

import java.util.concurrent.atomic.AtomicReference
import scala.sys.process.{ProcessBuilder, ProcessLogger}

/** Checks whether `origin` has the GitHub Pages branch.
  *
  * @author Kevin Lee
  * @since 2026-12-27
  */
private[githubpages] object GitHubPagesBranchChecker {

  final case class CommandResult(exitCode: Int, output: List[String], errorOutput: List[String])

  /** Runs the process and keeps the lines of its standard output and its standard error. It prints nothing. */
  def run(process: ProcessBuilder): CommandResult = {
    val output      = new AtomicReference(Vector.empty[String])
    val errorOutput = new AtomicReference(Vector.empty[String])

    def addTo(lines: AtomicReference[Vector[String]])(line: => String): Unit = {
      val newLine = line
      val _       = lines.updateAndGet(_ :+ newLine)
    }

    val exitCode = process.!(ProcessLogger(addTo(output)(_), addTo(errorOutput)(_)))
    CommandResult(exitCode, output.get.toList, errorOutput.get.toList)
  }

  /** It uses the login from `gh` first, as the push of [[GitHubPagesBranchCreator]] does. If Git cannot read `origin`
    * with it, for example when `gh` is not installed, it tries again with only the Git configuration of the user.
    *
    * @return `true` only if `origin` has exactly the given branch, or the error message if Git cannot read `origin`
    */
  def exists(
    runCommand: List[String] => CommandResult,
    gitHubPagesBranch: Data.GitHubPagesBranch,
  ): Either[String, Boolean] = {
    val ghPagesBranch = gitHubPagesBranch.gitHubPagesBranch
    val ref           = s"refs/heads/$ghPagesBranch"

    findRef(runCommand, GitWithGhLogin.command, ref).fold(
      failureWithGhLogin =>
        findRef(runCommand, List("git"), ref).leftMap { failureWithUserConfig =>
          s""">> ❌ Failed to check whether the GitHub Pages branch (`$ghPagesBranch`) exists, because Git could not read `origin`.
             |>> 1. With the login from `gh`
             |""".stripMargin + failureWithGhLogin +
            """
              |>> 2. With the Git configuration of the user
              |""".stripMargin + failureWithUserConfig
        },
      _.asRight[String],
    )
  }

  /** Without `--exit-code`, Git also returns 0 when it finds no branch. So any other exit code is a failure.
    *
    * @param git the start of the Git command
    * @return whether `origin` has the ref, or the command and how it failed
    */
  private def findRef(
    runCommand: List[String] => CommandResult,
    git: List[String],
    ref: String,
  ): Either[String, Boolean] = {
    val command = git ++ List("ls-remote", "--heads", "origin", ref)
    val result  = runCommand(command)

    Either.cond(
      result.exitCode === 0,
      result.output.exists(hasRef(ref)),
      s""">> Command: ${command.mkString(" ")}
         |>> Exit code: ${result.exitCode.toString}
         |>> Message from Git:
         |""".stripMargin + result.errorOutput.toNel.fold("(none)")(_.mkString_("\n"))
    )
  }

  /** Git also lists the refs that only end with the given one. For example, `refs/heads/gh-pages` also finds
    * `refs/heads/refs/heads/gh-pages`. So the name must be compared.
    *
    * @param line one line of the output of `git ls-remote`, which is `<object ID><tab><ref>`
    */
  private def hasRef(ref: String)(line: String): Boolean =
    line.split('\t').lastOption.contains_(ref)

}
