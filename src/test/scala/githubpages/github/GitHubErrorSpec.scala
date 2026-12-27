package githubpages.github

import filef.FileError
import github4s.GHError
import hedgehog.*
import hedgehog.runner.*

import java.io.{File, IOException}
import java.time.Instant
import scala.concurrent.duration.*

/** @author Kevin Lee
  * @since 2026-07-10
  */
object GitHubErrorSpec extends Properties {

  override def tests: List[Test] = List(
    example("GitHubError.render(NonFatalThrowable) reports the message and the stack trace", testRenderNonFatal),
    example("GitHubError.render(MessageOnly) reports the message", testRenderMessageOnly),
    example("GitHubError.render(RelativePathNotFound) names the file", testRenderRelativePathNotFound),
    example("GitHubError.render(RequestFailure) reports the GHError", testRenderRequestFailure),
    example(
      "GitHubError.render(RequestFailure) shows only GitHub's message for a 422 without errors",
      testRenderRequestFailureMessageOnly422,
    ),
    example("GitHubError.render(FileHandling) reports the context and the FileError", testRenderFileHandling),
    example("GitHubError.render(BranchNotFound) names the branch and the repo", testRenderBranchNotFound),
    example("GitHubError.render(PagePublishBranchNotExist) names the branch and the repo", testRenderPageBranch),
    example("GitHubError.render(SiteDirNotFound) names the folder and the setting", testRenderSiteDirNotFound),
    example("GitHubError.render(NoFilesToPublish) names the folder and the settings", testRenderNoFilesToPublish),
    example(
      "GitHubError.render(GitHubRepoNotSet) names the settings and shows their values",
      testRenderGitHubRepoNotSet,
    ),
    example(
      "GitHubError.render(ConnectionFailure) reports the request and the exception without the stack trace",
      testRenderConnectionFailure,
    ),
    example(
      "GitHubError.render(RateLimitExceeded) reports when to try again and the setting to change",
      testRenderRateLimitExceeded,
    ),
    example(
      "GitHubError.render(ConnectionFailure) names the parent of an anonymous exception class",
      testRenderConnectionFailureAnonymous,
    ),
    example(
      "GitHubError.render(RateLimitExceeded) shows GitHub's message from the body of a 429",
      testRenderRateLimitExceeded429,
    ),
  )

  private def gitHubRepo: Data.GitHubRepo =
    Data.GitHubRepo(Data.GitHubRepo.Org("kevin-lee"), Data.GitHubRepo.Repo("sbt-github-pages"))

  def testRenderNonFatal: Result = {
    val rendered = GitHubError.render(GitHubError.nonFatalThrowable("boom", new RuntimeException("kaboom")))
    Result
      .assert(rendered.contains("GitHubError: boom"))
      .and(Result.assert(rendered.contains("kaboom")))
      .log(s"rendered=$rendered")
  }

  def testRenderMessageOnly: Result =
    GitHubError.render(GitHubError.messageOnly("nothing to commit")) ==== "GitHubError: nothing to commit"

  def testRenderRelativePathNotFound: Result = {
    val rendered = GitHubError.render(GitHubError.relativePathNotFound(new File("some-file.txt")))
    Result.assert(rendered.contains("some-file.txt")).log(s"rendered=$rendered")
  }

  def testRenderRequestFailure: Result = {
    val rendered = GitHubError.render(GitHubError.requestFailure(GHError.BasicError("bad credentials")))
    Result
      .assert(rendered.contains("Access GitHub API has failed"))
      .and(Result.assert(rendered.contains("bad credentials")))
      .log(s"rendered=$rendered")
  }

  def testRenderRequestFailureMessageOnly422: Result =
    GitHubError.render(
      GitHubError.requestFailure(GHError.UnprocessableEntityError("Sorry, your request timed out.", Nil))
    ) ==== "GitHubError: Access GitHub API has failed - 422: Sorry, your request timed out."

  private def missingTexts(rendered: String, texts: List[String]): Result =
    (texts.filterNot(text => rendered.contains(text)) ==== List.empty[String]).log(s"rendered=$rendered")

  def testRenderSiteDirNotFound: Result = {
    val siteDir = new File("some-site")
    missingTexts(
      GitHubError.render(GitHubError.siteDirNotFound(Data.SiteDir(siteDir))),
      List(siteDir.getAbsolutePath, "does not exist", "gitHubPagesSiteDir"),
    )
  }

  def testRenderNoFilesToPublish: Result = {
    val siteDir = new File("some-site")
    missingTexts(
      GitHubError.render(GitHubError.noFilesToPublish(Data.SiteDir(siteDir))),
      List(
        siteDir.getAbsolutePath,
        "has no files to publish",
        ".nojekyll",
        "gitHubPagesSiteDir",
        "gitHubPagesDirsToIgnore",
        "gitHubPagesIgnoreDotDirs",
      ),
    )
  }

  def testRenderFileHandling: Result = {
    val rendered =
      GitHubError.render(GitHubError.fileHandling("reading the site dir")(FileError.notDirectory(new File("a.txt"))))
    Result
      .assert(rendered.contains("reading the site dir"))
      .and(Result.assert(rendered.contains("FileError.NotDirectory")))
      .log(s"rendered=$rendered")
  }

  def testRenderBranchNotFound: Result = {
    val rendered = GitHubError.render(GitHubError.branchNotFound(gitHubRepo, Data.Branch("gh-pages")))
    Result
      .assert(rendered.contains("'gh-pages'"))
      .and(Result.assert(rendered.contains("kevin-lee/sbt-github-pages")))
      .log(s"rendered=$rendered")
  }

  def testRenderPageBranch: Result = {
    val rendered =
      GitHubError.render(GitHubError.pagePublishBranchNotExist(gitHubRepo, Data.GitHubPagesBranch("gh-pages")))
    Result
      .assert(rendered.contains("gh-pages"))
      .and(Result.assert(rendered.contains("kevin-lee/sbt-github-pages")))
      .log(s"rendered=$rendered")
  }

  def testRenderGitHubRepoNotSet: Result =
    GitHubError.render(
      GitHubError.gitHubRepoNotSet(Data.GitHubRepo(Data.GitHubRepo.Org("kevin-lee"), Data.GitHubRepo.Repo("")))
    ) ==== "GitHubError: The GitHub repo to publish to is not known, " +
      "because gitHubPagesOrgName or gitHubPagesRepoName is empty " +
      "(gitHubPagesOrgName: 'kevin-lee', gitHubPagesRepoName: ''). " +
      "By default, the plugin gets both from the URL of the Git remote `origin` if it is a github.com URL. " +
      "Check the URL with `git remote get-url origin`, or set both gitHubPagesOrgName and gitHubPagesRepoName."

  def testRenderConnectionFailure: Result =
    GitHubError.render(
      GitHubError.connectionFailure("uploading images/logo.png", new IOException("Connection reset"))
    ) ==== "GitHubError: The connection to GitHub failed when uploading images/logo.png - " +
      "java.io.IOException: Connection reset"

  def testRenderRateLimitExceeded: Result =
    GitHubError.render(
      GitHubError.rateLimitExceeded(
        "uploading images/logo.png",
        GHError.ForbiddenError("You have exceeded a secondary rate limit.", "https://docs.github.com"),
        Instant.parse("2026-12-26T01:40:00Z"),
        Data.MaxRateLimitWait(1.hour),
      )
    ) ==== "GitHubError: GitHub limits the requests, so uploading images/logo.png failed. " +
      "Try again after 2026-12-26T01:40:00Z. " +
      "One request waits at most 1 hour in total (gitHubPagesPublishMaxRateLimitWait). " +
      "GitHub's message: You have exceeded a secondary rate limit."

  /* The Ember client raises an anonymous subclass of ClosedChannelException. */
  def testRenderConnectionFailureAnonymous: Result =
    GitHubError.render(
      GitHubError.connectionFailure("creating the tree", new IOException("Remote Disconnect") {})
    ) ==== "GitHubError: The connection to GitHub failed when creating the tree - " +
      "java.io.IOException: Remote Disconnect"

  def testRenderRateLimitExceeded429: Result =
    Result.all(
      List(
        """{"message":"Slow down."}""" -> "GitHub's message: Slow down.",
        "not JSON"                     -> "GitHub's message: Unhandled status code 429",
      ).map {
        case (body, expected) =>
          val rendered = GitHubError.render(
            GitHubError.rateLimitExceeded(
              "creating the tree",
              GHError.UnhandledResponseError("Unhandled status code 429", body),
              Instant.EPOCH,
              Data.MaxRateLimitWait(1.hour),
            )
          )
          Result.assert(rendered.endsWith(expected)).log(s"rendered=$rendered")
      }
    )

}
