lazy val resetFakeGitHub          = taskKey[Unit]("Clear the requests recorded by the fake GitHub server")
lazy val stopFakeGitHub           = taskKey[Unit]("Stop the fake GitHub server")
lazy val checkBatchedByMaxEntries = taskKey[Unit]("Check the tree requests made with gitHubPagesPublishTreeBatchMaxEntries := 2")
lazy val checkBatchedByMaxBytes   = taskKey[Unit]("Check the tree requests made with gitHubPagesPublishTreeBatchMaxBytes := 1200")
lazy val setBranchFilesFromSite   = taskKey[Unit]("Make the GitHub Pages branch have the same files as the site")
lazy val checkNothingUploaded     = taskKey[Unit]("Check that publishing an unchanged site uploads no file")
lazy val setFaults                = taskKey[Unit]("Make the next tree requests fail: dropped connection, rate limit, no response in time, cut response")
lazy val setRateLimit             = taskKey[Unit]("Make GitHub limit the next tree request and ask for a wait of 1 second")
lazy val checkFaultsUsed          = taskKey[Unit]("Check that every fault was used")

lazy val checkToken                = taskKey[Unit]("Check that every request has the token of the test")
lazy val checkEnterpriseHeader     = taskKey[Unit]("Check that every request has the header set in gitHubPagesGitHubHeaders")
lazy val checkCommitMessage        = taskKey[Unit]("Check the message of the commit request")
lazy val checkDefaultMessageForDocs =
  taskKey[Unit]("Check that the branch docs is updated by a commit with the default message")
lazy val checkForcePush            = taskKey[Unit]("Check that the branch update uses the value of gitHubPagesPublishForcePush")
lazy val checkIgnoredByDefault     = taskKey[Unit]("Check that target, bin, output and the dot folders are not published")
lazy val checkDotDirsPublished     = taskKey[Unit]("Check the published files with gitHubPagesIgnoreDotDirs := false")
lazy val checkOnlyDocsIgnored      = taskKey[Unit]("Check the published files with gitHubPagesDirsToIgnore := Set(\"docs\")")
lazy val checkNoJekyllNotPublished = taskKey[Unit]("Check the published files with gitHubPagesNoJekyll := false")
lazy val checkIgnoredSiteDirName   =
  taskKey[Unit]("Check the published files of a site folder that has an ignored name")
lazy val checkBytesPublished       = taskKey[Unit]("Check that the published files have the same bytes as the files of the site")

lazy val checkLinksPublished       =
  taskKey[Unit]("Check that symbolic links are published under their own names with the content of their targets")

lazy val publishError                = taskKey[Option[String]]("Run publishToGitHubPages and return its error message if it fails")
lazy val checkFailsWithNothingToPush = taskKey[Unit]("Check that publishing a site folder without files to publish fails")
lazy val checkFailsWithoutSiteDir    = taskKey[Unit]("Check that publishing a site folder that does not exist fails")
lazy val checkFailsWithUnreadableDir =
  taskKey[Unit]("Check that publishing a site with a folder that cannot be read fails and names the folder")
lazy val checkFailsWithAccessDenied  =
  taskKey[Unit]("Check that publishing a site with a folder that cannot be entered fails and names the file in it")
lazy val checkFailsWithBrokenLink    =
  taskKey[Unit]("Check that publishing a site with a broken symbolic link fails and names the link")
lazy val checkFailsWithLinkOutside   =
  taskKey[Unit]("Check that publishing a site with a symbolic link to a file outside it fails and names the link")
lazy val checkFailsWithEndlessLink   =
  taskKey[Unit]("Check that publishing a site with a symbolic link to its own folder fails and names the link")
lazy val checkFailsWithoutToken      = taskKey[Unit]("Check that publishing without a GitHub token fails")
lazy val checkFailsWithoutRepoNames  =
  taskKey[Unit]("Check that publishing fails before the first request when the org name or the repo name is empty")
lazy val checkFailsWithoutBranch     = taskKey[Unit]("Check that publishing to a branch that does not exist fails")

/* The files of the site folder that are not in a sub-folder, with the .nojekyll that the plugin creates */
val sitePages: Set[String] = Set("page-1.html", "page-2.html", "page-3.html", ".nojekyll")
val siteDocs: Set[String]  = Set("docs/doc-1.html", "docs/doc-2.html")

/* The only request of a publish that fails after the check of the branch */
def branchCheck(branch: String): String = s"GET /repos/test-org/test-repo/branches/$branch"

/** The default of gitHubPagesPublishCommitMessage. An environment variable can change it. */
def defaultMessage(branch: String): String =
  sys.env.getOrElse("GITHUB_PAGES_PUBLISH_COMMIT_MESSAGE", s"Updated $branch")

/** The error message of the task, or `None` if the task did not fail */
def errorMessage(result: Result[Unit]): Option[String] =
  result
    .toEither
    .left
    .toOption
    .map(incomplete => Incomplete.allExceptions(incomplete).map(_.toString).mkString("\n"))

def failIfAny(failures: List[String]): Unit =
  if (failures.nonEmpty) sys.error(failures.mkString("\n", "\n", ""))

lazy val root = (project in file("."))
  .enablePlugins(GitHubPagesPlugin)
  .settings(
    name                                  := "sbt-2-publish",
    scalaVersion                          := "3.8.4",
    gitHubPagesOrgName                    := "test-org",
    gitHubPagesRepoName                   := "test-repo",
    gitHubPagesSiteDir                    := baseDirectory.value / "site",
    gitHubPagesGitHubToken                := Some("test-token"),
    /* Every GitHub API request goes to the fake GitHub server. */
    gitHubPagesGitHubBaseUrl              := FakeGitHub.baseUrl,
    gitHubPagesPublishTreeBatchMaxEntries := 2,
    gitHubPagesPublishTreeBatchMaxBytes   := 1000000,
    resetFakeGitHub                       := Def.uncached(FakeGitHub.reset()),
    stopFakeGitHub                        := Def.uncached(FakeGitHub.stop()),
    /* 6 files: 5 HTML files and .nojekyll. With max 2 entries, there must be 3 tree requests. */
    checkBatchedByMaxEntries              :=
      Def.uncached(failIfAny(FakeGitHub.checkPublish(gitHubPagesSiteDir.value, 2, 1000000, Some(3)))),
    setBranchFilesFromSite                := Def.uncached(FakeGitHub.setBranchFilesFromSite(gitHubPagesSiteDir.value)),
    checkNothingUploaded                  := Def.uncached(failIfAny(FakeGitHub.checkNothingUploaded(gitHubPagesSiteDir.value))),
    setFaults                             := Def.uncached(FakeGitHub.setFaults()),
    setRateLimit                          := Def.uncached(FakeGitHub.setRateLimit()),
    checkFaultsUsed                       := Def.uncached(failIfAny(FakeGitHub.checkFaultsUsed())),
    checkBatchedByMaxBytes                :=
      Def.uncached(failIfAny(FakeGitHub.checkPublish(gitHubPagesSiteDir.value, 100, 1200, None))),
    checkToken                            := Def.uncached(failIfAny(FakeGitHub.checkToken("test-token"))),
    checkEnterpriseHeader                 := Def.uncached(failIfAny(FakeGitHub.checkHeader("X-Enterprise", "test-value"))),
    checkCommitMessage                    := Def.uncached(failIfAny(FakeGitHub.checkCommitMessage("Publish the test site"))),
    checkDefaultMessageForDocs            := Def.uncached(
      failIfAny(
        FakeGitHub.checkUpdatedBranch("docs") ++ FakeGitHub.checkCommitMessage(defaultMessage("docs"))
      )
    ),
    checkForcePush                        := Def.uncached(
      failIfAny(FakeGitHub.checkForcePush(gitHubPagesPublishForcePush.value))
    ),
    checkIgnoredByDefault                 := Def.uncached(failIfAny(FakeGitHub.checkPublishedPaths(sitePages ++ siteDocs))),
    checkDotDirsPublished                 := Def.uncached(
      failIfAny(FakeGitHub.checkPublishedPaths(sitePages ++ siteDocs + ".cache/d.html"))
    ),
    checkOnlyDocsIgnored                  := Def.uncached(
      failIfAny(
        FakeGitHub.checkPublishedPaths(sitePages ++ Set("target/a.html", "bin/b.html", "output/c.html"))
      )
    ),
    checkNoJekyllNotPublished             := Def.uncached(failIfAny(FakeGitHub.checkPublishedPaths(Set("index.html")))),
    checkIgnoredSiteDirName               := Def.uncached(
      failIfAny(FakeGitHub.checkPublishedPaths(Set("index.html", ".nojekyll", "docs/a.html")))
    ),
    checkBytesPublished                   := Def.uncached(
      failIfAny(
        FakeGitHub.checkPublishedBytes(
          gitHubPagesSiteDir.value,
          FakeGitHub.sitePaths(gitHubPagesSiteDir.value),
          Set("latin1.html", "utf16.txt"),
        )
      )
    ),
    publishError                          := Def.uncached(errorMessage(publishToGitHubPages.result.value)),
    checkFailsWithNothingToPush           := Def.uncached(
      failIfAny(
        FakeGitHub.checkFailure(
          publishError.value,
          List(gitHubPagesSiteDir.value.getAbsolutePath, "has no files to publish", "gitHubPagesSiteDir"),
          List(branchCheck("gh-pages")),
        )
      )
    ),
    checkFailsWithoutSiteDir              := Def.uncached(
      failIfAny(
        FakeGitHub.checkFailure(
          publishError.value,
          List(gitHubPagesSiteDir.value.getAbsolutePath, "does not exist", "gitHubPagesSiteDir"),
          List(branchCheck("gh-pages")),
        )
      )
    ),
    checkFailsWithUnreadableDir           := Def.uncached(
      failIfAny(
        FakeGitHub.checkFailure(
          publishError.value,
          List(s"The folder ${(gitHubPagesSiteDir.value / "docs" / "private").getAbsolutePath} cannot be read"),
          List(branchCheck("gh-pages")),
        )
      )
    ),
    checkFailsWithAccessDenied            := Def.uncached(
      failIfAny(
        FakeGitHub.checkFailure(
          publishError.value,
          List(
            s"The access to ${(gitHubPagesSiteDir.value / "docs" / "private" / "a.html").getAbsolutePath} is denied"
          ),
          List(branchCheck("gh-pages")),
        )
      )
    ),
    checkFailsWithBrokenLink              := Def.uncached(
      failIfAny(
        FakeGitHub.checkFailure(
          publishError.value,
          List(s"The symbolic link ${(gitHubPagesSiteDir.value / "docs" / "page.html").getAbsolutePath} is broken"),
          List(branchCheck("gh-pages")),
        )
      )
    ),
    checkLinksPublished                   := Def.uncached(
      failIfAny(
        FakeGitHub.checkPublishedBytes(
          gitHubPagesSiteDir.value,
          Set("index.html", "page.html", "docs/a.html", "alias/a.html", "guide/b.html", ".nojekyll"),
          Set.empty,
        )
      )
    ),
    checkFailsWithLinkOutside             := Def.uncached(
      failIfAny(
        FakeGitHub.checkFailure(
          publishError.value,
          List(
            s"The path ${(gitHubPagesSiteDir.value / "docs" / "page.html").getAbsolutePath} leads through a symbolic link to ",
            "which is outside the folder",
          ),
          List(branchCheck("gh-pages")),
        )
      )
    ),
    checkFailsWithEndlessLink             := Def.uncached(
      failIfAny(
        FakeGitHub.checkFailure(
          publishError.value,
          List(s"The symbolic link ${(gitHubPagesSiteDir.value / "docs" / "latest").getAbsolutePath} leads back to "),
          List(branchCheck("gh-pages")),
        )
      )
    ),
    checkFailsWithoutToken                := Def.uncached(
      failIfAny(
        FakeGitHub.checkFailure(
          publishError.value,
          List("You must provide a GitHub token"),
          List.empty[String],
        )
      )
    ),
    checkFailsWithoutRepoNames            := Def.uncached(
      failIfAny(
        FakeGitHub.checkFailure(
          publishError.value,
          List("gitHubPagesOrgName", "gitHubPagesRepoName"),
          List.empty[String],
        )
      )
    ),
    checkFailsWithoutBranch               := Def.uncached(
      failIfAny(
        FakeGitHub.checkFailure(
          publishError.value,
          List("no-such-branch", "does not exist"),
          List(branchCheck("no-such-branch")),
        )
      )
    ),
  )
