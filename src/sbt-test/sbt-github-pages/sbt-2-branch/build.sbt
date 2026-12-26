lazy val checkBranchDoesNotExist  = taskKey[Unit]("Check that gitHubPagesBranchExists is false")
lazy val checkBranchExists        = taskKey[Unit]("Check that gitHubPagesBranchExists is true")
lazy val checkCurrentBranch       = taskKey[Unit]("Check the result of gitHubPagesGetCurrentBranch")
lazy val checkCannotReadOrigin    = taskKey[Unit]("Check that the branch tasks fail because Git cannot read origin")
lazy val rememberRepository       = taskKey[Unit]("Save the state of the test repository and origin")
lazy val checkRepositoryUnchanged = taskKey[Unit]("Check that the state is the same as the one saved by rememberRepository")
lazy val checkOnlyGhPagesAdded    = taskKey[Unit]("Check that the state differs from the saved one only in gh-pages refs")

def failIfDifferent[A](name: String, actual: A, expected: A): Unit =
  if (actual != expected) sys.error(s"$name: expected [$expected] but got [$actual]")

def git(repository: File, args: String*): String =
  scala.sys.process.Process("git" +: args, repository).!!.trim

/** The current branch, the commit of HEAD, the files, the Git configuration and all the branches of the test repository and origin */
def repositoryState(repository: File): String =
  List(
    List("rev-parse", "--abbrev-ref", "HEAD"),
    List("rev-parse", "HEAD"),
    List("ls-files", "--stage"),
    /* The files that are different from the commit of HEAD. The files that Git does not track are not in this list. */
    List("status", "--porcelain", "--untracked-files=no"),
    List("diff"),
    List("config", "--local", "--list"),
    List("for-each-ref"),
    List("ls-remote", "origin"),
  ).map(args => s"git ${args.mkString(" ")}:\n${git(repository, args*)}").mkString("\n")

/** Only `gh-pages` itself, in origin or as a remote-tracking branch, and not a longer name such as `docs/gh-pages` */
def isGhPagesRef(line: String): Boolean =
  line.endsWith("\trefs/heads/gh-pages") || line.endsWith("\trefs/remotes/origin/gh-pages")

lazy val root = (project in file("."))
  .enablePlugins(GitHubPagesPlugin)
  .settings(
    name                     := "sbt-2-branch",
    scalaVersion             := "3.8.4",
    gitHubPagesOrgName       := "test-org",
    gitHubPagesRepoName      := "test-repo",
    gitHubPagesSiteDir       := baseDirectory.value / "site",
    gitHubPagesUseGithubTokenForGitHubPagesBranchCreation := false,
    /* sbt 2 caches every task by default, but these tasks read the state of the repositories. */
    checkBranchDoesNotExist  := Def.uncached(
      failIfDifferent("gitHubPagesBranchExists without gh-pages in origin", gitHubPagesBranchExists.value, false)
    ),
    checkBranchExists        := Def.uncached(
      failIfDifferent("gitHubPagesBranchExists with gh-pages in origin", gitHubPagesBranchExists.value, true)
    ),
    checkCurrentBranch       := Def.uncached {
      /* CI sets these variables, so the expected value depends on the environment. */
      val expected = List("GITHUB_HEAD_REF", "GITHUB_REF_NAME")
        .flatMap(name => sys.env.get(name).toList)
        .map(_.trim)
        .find(_.nonEmpty)
        .getOrElse("feature/scripted-test")
      failIfDifferent("gitHubPagesGetCurrentBranch", gitHubPagesGetCurrentBranch.value, expected)
    },
    checkCannotReadOrigin    := Def.uncached {
      val results = List(
        gitHubPagesBranchExists.result.value.toEither.left.map(Incomplete.allExceptions(_).map(_.getMessage).mkString),
        gitHubPagesCreateGitHubPagesBranchIfNotExist.result.value.toEither.left
          .map(Incomplete.allExceptions(_).map(_.getMessage).mkString),
      )
      results.foreach {
        case Left(message) if message.contains("could not read `origin`") && message.contains("missing.git") => ()
        case other => sys.error(s"Expected the failure to read origin but got [$other]")
      }
    },
    rememberRepository       := Def.uncached(
      IO.write(target.value / "repository-state.txt", repositoryState(baseDirectory.value))
    ),
    checkRepositoryUnchanged := Def.uncached(
      failIfDifferent(
        "The state of the test repository",
        repositoryState(baseDirectory.value),
        IO.read(target.value / "repository-state.txt"),
      )
    ),
    checkOnlyGhPagesAdded    := Def.uncached {
      val withoutGhPages = repositoryState(baseDirectory.value).linesIterator.filterNot(isGhPagesRef).mkString("\n")
      failIfDifferent(
        "The state of the test repository without gh-pages",
        withoutGhPages,
        IO.read(target.value / "repository-state.txt").linesIterator.mkString("\n"),
      )
    },
  )
