lazy val resetFakeGitHub          = taskKey[Unit]("Clear the requests recorded by the fake GitHub server")
lazy val stopFakeGitHub           = taskKey[Unit]("Stop the fake GitHub server")
lazy val checkBatchedByMaxEntries = taskKey[Unit]("Check the tree requests made with gitHubPagesPublishTreeBatchMaxEntries := 2")
lazy val checkBatchedByMaxBytes   = taskKey[Unit]("Check the tree requests made with gitHubPagesPublishTreeBatchMaxBytes := 1200")
lazy val setBranchFilesFromSite   = taskKey[Unit]("Make the GitHub Pages branch have the same files as the site")
lazy val checkNothingUploaded     = taskKey[Unit]("Check that publishing an unchanged site uploads no file")
lazy val setFaults                = taskKey[Unit]("Make the next tree requests fail: dropped connection, rate limit, no response in time, cut response")
lazy val setRateLimit             = taskKey[Unit]("Make GitHub limit the next tree request and ask for a wait of 1 second")
lazy val checkFaultsUsed          = taskKey[Unit]("Check that every fault was used")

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
  )
