package githubpages.github

import errors.StackTraceToString
import filef.FileError
import github4s.GHError
import githubpages.github.Data.{Branch, GitHubPagesBranch, GitHubRepo, MaxRateLimitWait, SiteDir}
import io.circe.parser.parse

import java.io.File
import java.time.Instant
import scala.io.AnsiColor

/** @author Kevin Lee
  * @since 2020-06-01
  */
sealed trait GitHubError

object GitHubError {
  final case class NonFatalThrowable private (message: String, throwable: Throwable) extends GitHubError
  object NonFatalThrowable {
    private[GitHubError] def apply(message: String, throwable: Throwable): NonFatalThrowable =
      new NonFatalThrowable(message, throwable)
  }

  final case class MessageOnly(message: String) extends GitHubError
  object MessageOnly {
    private[GitHubError] def apply(message: String): GitHubError =
      new MessageOnly(message)
  }

  final case class RelativePathNotFound(file: File) extends GitHubError
  object RelativePathNotFound {
    private[GitHubError] def apply(file: File): GitHubError =
      new RelativePathNotFound(file)
  }

  final case class RequestFailure(ghError: GHError) extends GitHubError
  object RequestFailure {
    private[GitHubError] def apply(ghError: GHError): GitHubError =
      new RequestFailure(ghError)
  }

  final case class FileHandling(forWhat: String, fileError: FileError) extends GitHubError
  object FileHandling {
    private[GitHubError] def apply(forWhat: String, fileError: FileError): GitHubError =
      new FileHandling(forWhat, fileError)
  }

  final case class BranchNotFound(gitHubRepo: GitHubRepo, branch: Branch) extends GitHubError
  object BranchNotFound {
    private[GitHubError] def apply(gitHubRepo: GitHubRepo, branch: Branch): GitHubError =
      new BranchNotFound(gitHubRepo, branch)
  }

  final case class PagePublishBranchNotExist(gitHubRepo: GitHubRepo, branch: GitHubPagesBranch) extends GitHubError

  final case class SiteDirNotFound(siteDir: SiteDir) extends GitHubError
  object SiteDirNotFound {
    private[GitHubError] def apply(siteDir: SiteDir): GitHubError =
      new SiteDirNotFound(siteDir)
  }

  final case class NoFilesToPublish(siteDir: SiteDir) extends GitHubError
  object NoFilesToPublish {
    private[GitHubError] def apply(siteDir: SiteDir): GitHubError =
      new NoFilesToPublish(siteDir)
  }

  final case class GitHubRepoNotSet(gitHubRepo: GitHubRepo) extends GitHubError
  object GitHubRepoNotSet {
    private[GitHubError] def apply(gitHubRepo: GitHubRepo): GitHubError =
      new GitHubRepoNotSet(gitHubRepo)
  }

  final case class ConnectionFailure(forWhat: String, throwable: Throwable) extends GitHubError
  object ConnectionFailure {
    private[GitHubError] def apply(forWhat: String, throwable: Throwable): GitHubError =
      new ConnectionFailure(forWhat, throwable)
  }

  /** @param retryAt when GitHub accepts requests again */
  final case class RateLimitExceeded(
    forWhat: String,
    ghError: GHError,
    retryAt: Instant,
    maxRateLimitWait: MaxRateLimitWait,
  ) extends GitHubError
  object RateLimitExceeded {
    private[GitHubError] def apply(
      forWhat: String,
      ghError: GHError,
      retryAt: Instant,
      maxRateLimitWait: MaxRateLimitWait,
    ): GitHubError =
      new RateLimitExceeded(forWhat, ghError, retryAt, maxRateLimitWait)
  }

  def nonFatalThrowable(message: String, throwable: Throwable): GitHubError =
    NonFatalThrowable(message, throwable)

  def messageOnly(message: String): GitHubError = MessageOnly(message)

  def relativePathNotFound(file: File): GitHubError = RelativePathNotFound(file)

  def requestFailure(ghError: GHError): GitHubError = RequestFailure(ghError)

  def fileHandling(forWhat: => String)(fileError: FileError): GitHubError = FileHandling(forWhat, fileError)

  def branchNotFound(gitHubRepo: GitHubRepo, branch: Branch): GitHubError = BranchNotFound(gitHubRepo, branch)

  def pagePublishBranchNotExist(gitHubRepo: GitHubRepo, branch: GitHubPagesBranch): GitHubError =
    PagePublishBranchNotExist(gitHubRepo, branch)

  def siteDirNotFound(siteDir: SiteDir): GitHubError = SiteDirNotFound(siteDir)

  def noFilesToPublish(siteDir: SiteDir): GitHubError = NoFilesToPublish(siteDir)

  def gitHubRepoNotSet(gitHubRepo: GitHubRepo): GitHubError = GitHubRepoNotSet(gitHubRepo)

  def connectionFailure(forWhat: String, throwable: Throwable): GitHubError = ConnectionFailure(forWhat, throwable)

  def rateLimitExceeded(
    forWhat: String,
    ghError: GHError,
    retryAt: Instant,
    maxRateLimitWait: MaxRateLimitWait,
  ): GitHubError =
    RateLimitExceeded(forWhat, ghError, retryAt, maxRateLimitWait)

  /* An anonymous class has no readable name, so this uses the name of its parent. */
  private def renderThrowable(throwable: Throwable): String = {
    val throwableClass = throwable.getClass
    val className      =
      if (throwableClass.isAnonymousClass) throwableClass.getSuperclass.getName else throwableClass.getName
    Option(throwable.getMessage).fold(className)(message => s"$className: $message")
  }

  /** The message that GitHub sent. github4s does not decode the body of a `429` response, so this does it. */
  private[github] def messageFromGitHub(ghError: GHError): String = ghError match {
    case GHError.UnhandledResponseError(message, body) =>
      parse(body).flatMap(_.hcursor.get[String]("message")).getOrElse(message)
    case _ => ghError.getMessage
  }

  def render(gitHubError: GitHubError): String = gitHubError match {
    case NonFatalThrowable(message, throwable) =>
      s"GitHubError: $message - ${StackTraceToString.render(throwable)}"

    case MessageOnly(message) =>
      s"GitHubError: $message"

    case RelativePathNotFound(file) =>
      s"GitHubError: Relative path for the file ${file.toString} is not found."

    case RequestFailure(GHError.UnprocessableEntityError(message, Nil)) =>
      s"GitHubError: Access GitHub API has failed - 422: $message"

    case RequestFailure(ghError) =>
      s"GitHubError: Access GitHub API has failed - $ghError"

    case FileHandling(forWhat, fileError) =>
      s"GitHubError: FileError when $forWhat - FileError: ${FileError.render(fileError)}"

    case BranchNotFound(gitHubRepo, branch) =>
      s"GitHubError: The branch '${branch.branch}' is not found in the GitHub repo at ${gitHubRepo.org.org}/${gitHubRepo.repo.repo}."

    case PagePublishBranchNotExist(gitHubRepo, branch) =>
      s"""
         |GitHubError: The branch '${AnsiColor.GREEN}${branch.gitHubPagesBranch}${AnsiColor.RESET}' for publishing GitHub pages ${AnsiColor.GREEN}does not exist${AnsiColor.RESET} at ${gitHubRepo
          .org
          .org}/${gitHubRepo.repo.repo}.
         |You need to create it before publishing the doc site.
         |To create it, please ${AnsiColor.BLUE}visit the following link${AnsiColor.RESET} and read sbt-github-pages document.
         |${AnsiColor.BLUE}https://sbt-github-pages.kevinly.dev/docs/run#create-gh-pages-branch${AnsiColor.RESET}
         |""".stripMargin

    case SiteDirNotFound(siteDir) =>
      s"GitHubError: The site folder ${siteDir.siteDir.getAbsolutePath} does not exist or is not a folder. " +
        "Check the value of gitHubPagesSiteDir, and build the site before you publish it."

    case NoFilesToPublish(siteDir) =>
      s"GitHubError: The site folder ${siteDir.siteDir.getAbsolutePath} has no files to publish. " +
        "A .nojekyll file alone does not count, and the plugin ignores the folders " +
        "set by gitHubPagesDirsToIgnore and gitHubPagesIgnoreDotDirs. " +
        "Check the value of gitHubPagesSiteDir, and build the site before you publish it."

    /* This does not show the URL of the remote, because it can contain a token. */
    case GitHubRepoNotSet(gitHubRepo) =>
      "GitHubError: The GitHub repo to publish to is not known, " +
        "because gitHubPagesOrgName or gitHubPagesRepoName is empty " +
        s"(gitHubPagesOrgName: '${gitHubRepo.org.org}', gitHubPagesRepoName: '${gitHubRepo.repo.repo}'). " +
        "By default, the plugin gets both from the URL of the Git remote `origin` if it is a github.com URL. " +
        "Check the URL with `git remote get-url origin`, or set both gitHubPagesOrgName and gitHubPagesRepoName."

    case ConnectionFailure(forWhat, throwable) =>
      s"GitHubError: The connection to GitHub failed when $forWhat - ${renderThrowable(throwable)}"

    case RateLimitExceeded(forWhat, ghError, retryAt, maxRateLimitWait) =>
      s"GitHubError: GitHub limits the requests, so $forWhat failed. " +
        s"Try again after ${retryAt.toString}. " +
        s"One request waits at most ${maxRateLimitWait.maxRateLimitWait.toCoarsest.toString} in total " +
        s"(gitHubPagesPublishMaxRateLimitWait). GitHub's message: ${messageFromGitHub(ghError)}"
  }

}
