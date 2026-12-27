import scala.language.implicitConversions

lazy val check = taskKey[Unit]("Check GitHubPagesPlugin's default settings under sbt 2")

lazy val checkCommitMessage = inputKey[Unit]("Check that gitHubPagesPublishCommitMessage is the given message")

lazy val checkDefaultCommitMessage =
  inputKey[Unit]("Check that the default value of gitHubPagesPublishCommitMessage is the given message")

def expect[A](name: String, actual: A, expected: A): Option[String] =
  if (actual == expected) None
  else Option(s"$name: expected [$expected] but got [$actual]")

/** An environment variable can change the default value, so this skips the check when the variable is set. */
def expectUnlessSet[A](envVar: String, name: String, actual: A, expected: A): Option[String] =
  if (sys.env.contains(envVar)) None
  else expect(name, actual, expected)

def failIfAny(failures: Iterable[String]): Unit =
  if (failures.nonEmpty) sys.error(failures.mkString("\n"))

lazy val root = (project in file("."))
  .enablePlugins(GitHubPagesPlugin)
  .settings(
    name                             := "sbt-2-defaults",
    scalaVersion                     := "3.8.4",
    gitHubPagesOrgName               := "kevin-lee",
    gitHubPagesRepoName              := "sbt-github-pages",
    gitHubPagesSiteDir               := baseDirectory.value / "site",
    /* Exercises the `durationInt` conversion from GitHubPagesPlugin.autoImport. */
    gitHubPagesPublishRequestTimeout := 3.minutes,
    /* sbt 2 caches every task by default, and FiniteDuration has no HashWriter. */
    check                            := Def.uncached {
      val failures = List(
        expect("gitHubPagesBranch", gitHubPagesBranch.value, "gh-pages"),
        expect("gitHubPagesNoJekyll", gitHubPagesNoJekyll.value, true),
        expect("gitHubPagesDirsToIgnore", gitHubPagesDirsToIgnore.value, Set("target", "bin", "output")),
        expect("gitHubPagesIgnoreDotDirs", gitHubPagesIgnoreDotDirs.value, true),
        expect("gitHubPagesAcceptedTextMaxLength", gitHubPagesAcceptedTextMaxLength.value, 10240),
        expect("gitHubPagesPublishTreeBatchMaxEntries", gitHubPagesPublishTreeBatchMaxEntries.value, 500),
        expect("gitHubPagesPublishTreeBatchMaxBytes", gitHubPagesPublishTreeBatchMaxBytes.value, 1048576),
        expect(
          "gitHubPagesAcceptedTextExtensions",
          gitHubPagesAcceptedTextExtensions.value,
          Set(".md", ".css", ".html", ".xml", ".js", ".txt"),
        ),
        expect(
          "gitHubPagesUseGithubTokenForGitHubPagesBranchCreation",
          gitHubPagesUseGithubTokenForGitHubPagesBranchCreation.value,
          true,
        ),
        expect("gitHubPagesPublishRequestTimeout", gitHubPagesPublishRequestTimeout.value, 3.minutes),
        expect("gitHubPagesPublishMaxRateLimitWait", gitHubPagesPublishMaxRateLimitWait.value, 1.hour),
        expect("DefaultGitHubPagesPublishRequestTimeout", DefaultGitHubPagesPublishRequestTimeout, 45.seconds),
        expectUnlessSet(
          "GITHUB_PAGES_PUBLISH_COMMIT_MESSAGE",
          "gitHubPagesPublishCommitMessage",
          gitHubPagesPublishCommitMessage.value,
          "Updated gh-pages",
        ),
        expectUnlessSet(
          "GITHUB_PAGES_PUBLISH_FORCE_PUSH",
          "gitHubPagesPublishForcePush",
          gitHubPagesPublishForcePush.value,
          false,
        ),
        expectUnlessSet(
          "GITHUB_ENT_BASE_URL",
          "gitHubPagesGitHubBaseUrl",
          gitHubPagesGitHubBaseUrl.value,
          "https://api.github.com/",
        ),
        expectUnlessSet(
          "GITHUB_ENT_AUTHORIZE_URL",
          "gitHubPagesGitHubAuthorizeUrl",
          gitHubPagesGitHubAuthorizeUrl.value,
          "https://github.com/login/oauth/authorize?client_id=%s&redirect_uri=%s&scope=%s&state=%s",
        ),
        expectUnlessSet(
          "GITHUB_ENT_ACCESS_TOKEN_URL",
          "gitHubPagesGitHubAccessTokenUrl",
          gitHubPagesGitHubAccessTokenUrl.value,
          "https://github.com/login/oauth/access_token",
        ),
        expectUnlessSet(
          "GITHUB_ENT_HEADERS",
          "gitHubPagesGitHubHeaders",
          gitHubPagesGitHubHeaders.value,
          Map("User-Agent" -> "github4s"),
        ),
        expect("gitHubPagesOrgName", gitHubPagesOrgName.value, "kevin-lee"),
        expect("gitHubPagesRepoName", gitHubPagesRepoName.value, "sbt-github-pages"),
        expect("gitHubPagesSiteDir", gitHubPagesSiteDir.value, baseDirectory.value / "site"),
      ).flatten

      failIfAny(failures)
    },
    checkCommitMessage               := {
      val expected = Def.spaceDelimited("<message>").parsed.mkString(" ")
      failIfAny(expect("gitHubPagesPublishCommitMessage", gitHubPagesPublishCommitMessage.value, expected))
    },
    checkDefaultCommitMessage        := {
      val expected = Def.spaceDelimited("<message>").parsed.mkString(" ")
      failIfAny(
        expectUnlessSet(
          "GITHUB_PAGES_PUBLISH_COMMIT_MESSAGE",
          "gitHubPagesPublishCommitMessage",
          gitHubPagesPublishCommitMessage.value,
          expected,
        )
      )
    },
  )
