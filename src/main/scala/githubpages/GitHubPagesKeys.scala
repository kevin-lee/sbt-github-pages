package githubpages

import githubpages.github.Data.GitHubApiConfig
import githubpages.github.GitHubApi
import sbt.*

import java.io.File
import scala.concurrent.duration.FiniteDuration

/** @author Kevin Lee
  * @since 2020-05-26
  */
trait GitHubPagesKeys extends GitHubPagesKeysCompat {

  val defaultDirNamesShouldBeIgnored: Set[String] = Set("target", "bin", "output")

  lazy val gitHubPagesGitHubBaseUrl: SettingKey[String] =
    settingKey[String](
      "The GitHub base URL for GitHub Enterprise. No need to set if you're using github.com. " +
        s"(default: ${GitHubApiConfig.default.baseUrl.baseUrl})"
    )

  lazy val gitHubPagesGitHubAuthorizeUrl: SettingKey[String] =
    settingKey[String](
      "The GitHub authorize URL for GitHub Enterprise. No need to set if you're using github.com. " +
        s"(default: ${GitHubApiConfig.default.authorizeUrl.authorizeUrl})"
    )

  lazy val gitHubPagesGitHubAccessTokenUrl: SettingKey[String] =
    settingKey[String](
      "The GitHub access token URL for GitHub Enterprise. No need to set if you're using github.com. " +
        s"(default: ${GitHubApiConfig.default.accessTokenUrl.accessTokenUrl})"
    )

  lazy val gitHubPagesGitHubHeaders: SettingKey[Map[String, String]] =
    settingKey[Map[String, String]](
      "The headers to add when sending a request to GitHub Enterprise API. No need to set if you're using github.com. " +
        s"(default: ${GitHubApiConfig.default.headers.headers})"
    )

  lazy val gitHubPagesBranch: SettingKey[String] =
    settingKey[String]("The GitHub Pages branch (default: gh-pages)")

  lazy val gitHubPagesNoJekyll: SettingKey[Boolean] =
    settingKey[Boolean]("The flag to decide whether to add .nojekyll (default: true)")

  lazy val gitHubPagesOrgName: SettingKey[String] =
    settingKey[String](
      "The GitHub organization name (or username) (e.g. https://github.com/OrgName/RepoName) " +
        "(default: information obtained from `git remote`)"
    )

  lazy val gitHubPagesRepoName: SettingKey[String] =
    settingKey[String](
      "The GitHub project repository name (e.g. https://github.com/OrgName/RepoName) " +
        "(default: information obtained from `git remote`)"
    )

  lazy val gitHubPagesGitHubToken: SettingKey[Option[String]] =
    settingKey[Option[String]](
      "The GitHub authentication token (default: The value from environment variable 'GITHUB_TOKEN')"
    )

  lazy val gitHubPagesSiteDir: SettingKey[File] =
    settingKey[File](
      "The folder contains all the files to be pushed to the GitHub Pages branch specified at gitHubPagesBranch. A symbolic link in it is published under the name of the link with the content of its target. The publishing fails if the target is outside this folder or if it is a folder that contains the link."
    )

  lazy val gitHubPagesDirsToIgnore: SettingKey[Set[String]] =
    settingKey[Set[String]](
      s"A list of directory names to be ignored when committing to the GitHub Pages branch. The case of the names does not matter, so target also ignores Target. This applies only to the directories inside gitHubPagesSiteDir, not to gitHubPagesSiteDir itself. A symbolic link to a directory and a broken symbolic link are ignored too if the name of the link is ignored. The name of the target does not matter. Any other broken symbolic link makes the publishing fail. (default: ${defaultDirNamesShouldBeIgnored
          .mkString("[", ",", "]")})"
    )

  lazy val gitHubPagesIgnoreDotDirs: SettingKey[Boolean] =
    settingKey[Boolean](
      s"A flag to indicate whether to ignore or not dot directories when committing to the GitHub Pages branch. This applies only to the directories inside gitHubPagesSiteDir, not to gitHubPagesSiteDir itself. If it is true, a symbolic link to a directory and a broken symbolic link are ignored too if the name of the link starts with a dot. (default: true so any dot dirs (e.g. .cache, .github, .idea, etc.) are excluded when committing)"
    )

  lazy val gitHubPagesAcceptedTextExtensions: SettingKey[Set[String]] =
    settingKey[Set[String]](
      s"Accepted text files to create UTF-8 encoded String based blob. If the file's extension is not one of these or its content is not valid UTF-8, Base64 encoded blob is created. The case of the extensions does not matter, so .html also accepts index.HTML. (default: ${GitHubApi.defaultTextExtensions.mkString("[", ",", "]")})"
    )

  lazy val gitHubPagesAcceptedTextMaxLength: SettingKey[Int] =
    settingKey[Int](
      s"The max length of the bytes (Array[Byte]) of the file to commit. If the file byte size is greater than this, Base64 encoded blob is created. (default: ${GitHubApi.defaultMaximumLength})"
    )

  lazy val gitHubPagesPublishTreeBatchMaxEntries: SettingKey[Int] =
    settingKey[Int](
      "The max number of files in one GitHub API request to create the Git tree when publishing to GitHub Pages. " +
        "The tree is built incrementally with one request for each batch of files, " +
        "because GitHub fails with 422 (request timed out) if one request is too large. " +
        s"(default: ${GitHubApi.defaultTreeBatchMaxEntries})"
    )

  lazy val gitHubPagesPublishTreeBatchMaxBytes: SettingKey[Int] =
    settingKey[Int](
      "The max size in bytes of the JSON body of one GitHub API request to create the Git tree " +
        "when publishing to GitHub Pages. A file that does not fit in this size is sent alone in its own request. " +
        s"(default: ${GitHubApi.defaultTreeBatchMaxBytes})"
    )

  lazy val gitHubPagesPublishCommitMessage: SettingKey[String] =
    settingKey[String](
      "The commit message when publish to GitHub Pages. " +
        "First, it tries to get the value from the environment variable 'GITHUB_PAGES_PUBLISH_COMMIT_MESSAGE'. " +
        s"""If not found, the default value is "Updated $${gitHubPagesBranch.value}""""
    )

  lazy val gitHubPagesPublishForcePush: SettingKey[Boolean] =
    settingKey[Boolean](
      "Whether to force push to the specified branch when publish to GitHub Pages. " +
        "First, it tries to get the value from the environment variable 'GITHUB_PAGES_PUBLISH_FORCE_PUSH'. " +
        "If not found, the default value is false"
    )

  val DefaultGitHubPagesPublishRequestTimeout: FiniteDuration = org.http4s.client.defaults.RequestTimeout

  lazy val gitHubPagesPublishRequestTimeout: SettingKey[FiniteDuration] =
    settingKey[FiniteDuration](
      "The request timeout when publishing to GitHub Pages. " +
        raw"""If not set, the default value is ${DefaultGitHubPagesPublishRequestTimeout.toString.replace(" ", ".")}"""
    )

  lazy val gitHubPagesPublishMaxRateLimitWait: SettingKey[FiniteDuration] =
    settingKey[FiniteDuration](
      "The longest time that one GitHub API request waits in total when GitHub limits the requests (403 or 429). " +
        "The plugin waits as long as GitHub asks and then sends the request again. " +
        "If GitHub asks for a longer wait than this, publishing fails at once and the error says when to try again. " +
        s"(default: ${GitHubApi.defaultMaxRateLimitWait.maxRateLimitWait.toString})"
    )

  lazy val gitHubPagesUseGithubTokenForGitHubPagesBranchCreation: SettingKey[Boolean] =
    settingKey[Boolean](
      "Whether to use the GitHub token when creating the GitHub Pages branch. (default: `true`)" +
        "If `true`, it tries to get the GitHub token from the environment variable `GITHUB_TOKEN`. " +
        "When it's `true` and the environment variable `GITHUB_TOKEN` is not set, " +
        "it fails to create the GitHub Pages branch (default: `gh-pages`)."
    )

  lazy val gitHubPagesBranchExists: TaskKey[Boolean] =
    taskKey[Boolean](
      "A task to check whether the GitHub Pages branch (gitHubPagesBranch.value) exists in origin or not. " +
        "Git uses the login from gh (GitHub CLI) first, for example the one of GITHUB_TOKEN. " +
        "If that fails, Git uses the login of the user's own Git configuration. " +
        "It fails when Git cannot read origin with either of them."
    )

  lazy val gitHubPagesGetCurrentBranch: TaskKey[String]                =
    taskKey[String](
      "A task to get the current branch from GitHub Actions then fallback to the branch with `git` command. " +
        s"It will be first `$${GITHUB_HEAD_REF:-$$GITHUB_REF_NAME}` then fallback to `git rev-parse --abbrev-ref HEAD`"
    )
  lazy val gitHubPagesCreateGitHubPagesBranchIfNotExist: TaskKey[Unit] =
    taskKey[Unit](
      "A task to create the GitHub Pages branch if it doesn't exist"
    )

  lazy val publishToGitHubPages: TaskKey[Unit] =
    taskKey[Unit](
      "Task to push the files specified at gitHubPagesSiteDir to the branch specified at gitHubPagesBranch."
    )

}
