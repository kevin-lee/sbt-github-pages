package githubpages

import cats.syntax.all.*
import githubpages.github.Data

/** Creates the GitHub Pages branch with one empty commit and pushes it to `origin`.
  *
  * It makes the commit without a checkout. So it does not change the files, the index, the current branch,
  * the local branches or the Git configuration of the user, also when a command fails.
  *
  * @author Kevin Lee
  * @since 2026-12-26
  */
private[githubpages] object GitHubPagesBranchCreator {

  /** It does not catch the exception that `runCommand` throws when a command fails.
    *
    * @param runCommand runs a command and returns its output. It does not have to close the standard input of the command.
    * @param log its parameter is by-name, as the one of `sbt.util.Logger.info`. `log` may not evaluate the message,
    *            for example with `sbt -error`, so no command must run inside the message.
    * @return the error message if the `GITHUB_TOKEN` is required but it is not set. Then no command runs.
    */
  def create(
    runCommand: List[String] => String,
    log: (=> String) => Unit,
    env: Map[String, String],
    useGitHubToken: Boolean,
    gitHubRepo: Data.GitHubRepo,
    gitHubPagesBranch: Data.GitHubPagesBranch,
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

      val runAndLog = (command: List[String]) => {
        log(s">> Running: ${command.mkString(" ")}")
        val output = runCommand(command)
        log(output)
        output.trim
      }

      val emptyTree = runAndLog(makeEmptyTree)
      val commit    = runAndLog(commitTree(emptyTree, s"Add $ghPagesBranch branch"))
      runAndLog(push(commit, ghPagesBranch))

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

  /** An empty file makes an empty tree. `git mktree` can also make one, but it reads the standard input,
    * and `scala.sys.process` of Scala 3 leaves the standard input open, so the command never ends on sbt 2.
    */
  private val makeEmptyTree: List[String] = List("git", "hash-object", "-t", "tree", "-w", "/dev/null")

  /** The user name and the email are only for this command, so Git does not save them. */
  private def commitTree(tree: String, message: String): List[String] =
    List(
      "git",
      "-c",
      "user.name=github-actions[bot]",
      "-c",
      "user.email=github-actions[bot]@users.noreply.github.com",
      "commit-tree",
      tree,
      "-m",
      message,
    )

  /** Git gets the login from `gh` only for this command. `gh auth setup-git` would change the global Git configuration.
    *
    *   - `credential.interactive=false`: Git fails when there is no login, and does not ask the user for one.
    *   - `credential.helper=`: Git ignores the credential helpers in the configuration of the user.
    */
  private def push(commit: String, ghPagesBranch: String): List[String] =
    List(
      "git",
      "-c",
      "credential.interactive=false",
      "-c",
      "credential.helper=",
      "-c",
      "credential.helper=!gh auth git-credential",
      "push",
      "origin",
      s"$commit:refs/heads/$ghPagesBranch",
    )

}
