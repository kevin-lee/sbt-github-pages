package githubpages

import cats.syntax.all.*
import githubpages.github.Data

/** Creates the GitHub Pages branch with one empty commit and pushes it to `origin`.
  *
  * @author Kevin Lee
  * @since 2026-12-26
  */
private[githubpages] object GitHubPagesBranchCreator {

  /** @param message the log message before the command runs. It is not always the same text as the command. */
  final private case class Step(message: String, command: List[String])

  /** It does not catch the exception that `runCommand` throws when a command fails.
    *
    * @param runCommand runs a command and returns its output
    * @param log its parameter is by-name, as the one of `sbt.util.Logger.info`,
    *            so a command runs only when `log` evaluates the message, which is the output of the command.
    * @return the error message if the `GITHUB_TOKEN` is required but it is not set. Then no command runs.
    */
  def create(
    runCommand: List[String] => String,
    log: (=> String) => Unit,
    env: Map[String, String],
    useGitHubToken: Boolean,
    gitHubRepo: Data.GitHubRepo,
    gitHubPagesBranch: Data.GitHubPagesBranch,
    currentBranch: Data.Branch,
  ): Either[String, Unit] = {
    val orgName       = gitHubRepo.org.org
    val repoName      = gitHubRepo.repo.repo
    val ghPagesBranch = gitHubPagesBranch.gitHubPagesBranch

    log(
      s""">> The GitHub Pages branch (`$ghPagesBranch`) does not exist so create it.
         |>> ------------------------------------------------------------------------------
         |>> NOTE: If it fails with permission error, please follow the instructions below:
         |     - visit https://github.com/$orgName/$repoName/settings/actions
         |     - From `Workflow permissions` section,
         |       1. Section `Read and write permissions`
         |       2. Check `Allow GitHub Actions to create and approve pull requests`
         |       3. Save
         |>> ------------------------------------------------------------------------------
         |""".stripMargin
    )

    checkGitHubToken(env, useGitHubToken).map { tokenMessage =>
      log(tokenMessage)
      log(s">> Current branch=${currentBranch.branch}")

      steps(ghPagesBranch, currentBranch.branch).foreach { step =>
        log(step.message)
        log(runCommand(step.command))
      }

      log(
        s""">> ---------------------------------------------------------------
           |   Now, please make sure to set up github pages
           |     - Visit https://github.com/$orgName/$repoName/settings/pages
           |     - Choose $ghPagesBranch from the `Branch` dropdown
           |>> ---------------------------------------------------------------
           |""".stripMargin
      )
    }
  }

  /** @return the message to log if the branch creation can continue, or the error message */
  private def checkGitHubToken(env: Map[String, String], useGitHubToken: Boolean): Either[String, String] =
    if (useGitHubToken) {
      Either.cond(
        env.get("GITHUB_TOKEN").map(_.trim).exists(_.nonEmpty),
        ">> ✅ The required GITHUB_TOKEN environment variable is set.",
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
      )
    } else {
      ">> ✅ gitHubPagesUseGithubTokenForGitHubPagesBranchCreation is `false` so ignore checking the availability of `GITHUB_TOKEN`"
        .asRight[String]
    }

  private def steps(ghPagesBranch: String, currentBranch: String): List[Step] = {
    val checkoutCurrentBranch = List("git", "checkout", currentBranch)
    List(
      Step(
        """>> Running: git config user.name "github-actions[bot]"""",
        List("git", "config", "user.name", "github-actions[bot]")
      ),
      Step(
        """>> Running: git config user.email "github-actions[bot]@users.noreply.github.com"""",
        List("git", "config", "user.email", "github-actions[bot]@users.noreply.github.com")
      ),
      runningStep(List("git", "checkout", "--orphan", ghPagesBranch)),
      runningStep(List("git", "rm", "-rf", ".")),
      runningStep(List("git", "commit", "--allow-empty", "-m", s"Add $ghPagesBranch branch")),
      runningStep(List("gh", "auth", "setup-git")),
      runningStep(List("git", "push", "origin", ghPagesBranch)),
      Step(
        s">> Running: `${checkoutCurrentBranch.mkString(" ")}` to switched back to $currentBranch",
        checkoutCurrentBranch
      ),
    )
  }

  private def runningStep(command: List[String]): Step =
    Step(s">> Running: ${command.mkString(" ")}", command)

}
