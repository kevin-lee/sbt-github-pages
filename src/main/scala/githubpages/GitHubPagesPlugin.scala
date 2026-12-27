package githubpages

import cats.Monad
import cats.data.{EitherT, NonEmptyVector}
import cats.effect.{Concurrent, IO, Temporal}
import cats.syntax.all.*
import effectie.core.Fx
import effectie.syntax.all.*
import extras.cats.syntax.either.*
import filef.FileF
import github4s.GithubConfig
import github4s.domain.Ref
import githubpages.github.Data.GitHubApiConfig
import githubpages.github.{Data, GitHubApi, GitHubError}
import loggerf.core.Log as LogF
import loggerf.logger.*
import loggerf.syntax.all.*
import org.http4s.client.Client
import org.http4s.ember.client.EmberClientBuilder
import sbt.Keys.{sLog, streams}
import sbt.{IO as SbtIo, *}
import sbtcompat.PluginCompat.*

import scala.util.control.NonFatal

/** @author Kevin Lee
  * @since 2020-05-26
  */
object GitHubPagesPlugin extends AutoPlugin {

  override def requires: Plugins      = empty
  override def trigger: PluginTrigger = noTrigger

  object autoImport extends GitHubPagesKeys
  import autoImport.*

  @SuppressWarnings(Array("org.wartremover.warts.Throw"))
  private def failWithMessage(message: String): Unit =
    throw new MessageOnlyException(message)

  @SuppressWarnings(Array("org.wartremover.warts.Throw"))
  def returnOrThrowMessageOnlyException[A, B](
    aOrB: Either[A, B]
  )(
    aToString: A => String
  ): B =
    aOrB.fold(a => throw new MessageOnlyException(aToString(a)), identity)

  private def pushToGhPages[F[_]: Fx: Temporal: Concurrent: LogF](
    client: Client[F],
    gitHubApiConfig: GitHubApiConfig,
    gitHubRepo: Data.GitHubRepoWithAuth,
    gitHubPagesBranch: Data.GitHubPagesBranch,
    commitMessage: Data.CommitMessage,
    siteDir: Data.SiteDir,
    dirFilter: File => Boolean,
    isText: Data.IsText,
    headers: Map[String, String],
    forcePush: Boolean,
    treeBatchConfig: Data.TreeBatchConfig,
    maxRateLimitWait: Data.MaxRateLimitWait,
  ): F[Either[GitHubError, Option[Ref]]] =
    EitherT(
      FileF.getAllDirsRecursively(
        siteDir.siteDir,
        dirFilter = dirFilter
      )
    ).leftMap(
      GitHubError.fileHandling("Fetching files recursively")(_)
    ).flatMap {
      case Vector() =>
        pureOf(
          GitHubError
            .messageOnly(
              s"No files to commit in the dir at ${siteDir.siteDir.getCanonicalPath}"
            )
            .asLeft[Option[Ref]]
        ).eitherT

      case x +: xs =>
        for {
          dirs <- pureOf(NonEmptyVector(x, xs)).rightT
          _    <- FileF
                    .getAllFiles[F](dirs.toVector)
                    .eitherT
                    .leftMap(
                      GitHubError.fileHandling(
                        s"getting all files in ${dirs.toVector.mkString("[", ",", "]")} to push to GitHub Pages"
                      )
                    )
                    .log(
                      err => error(GitHubError.render(err)),
                      files =>
                        info(
                          s"""The following allDirs will be pushed to '${gitHubPagesBranch.gitHubPagesBranch}' branch.
                           |${files.mkString("  - ", "\n  - ", "")}
                           |""".stripMargin
                        )
                    )

          result <- EitherT(
                      GitHubApi.commitAndPush[F](
                        client,
                        gitHubRepo,
                        Data.Branch(gitHubPagesBranch.gitHubPagesBranch),
                        Data.BaseDir(siteDir.siteDir),
                        commitMessage,
                        dirs,
                        isText,
                        headers,
                        forcePush,
                        treeBatchConfig,
                        maxRateLimitWait,
                      )(gitHubApiConfig)
                    )
        } yield result
    }.value

  /** Accepts the folders to publish. The case of the names in `dirsToIgnore` and of the folder names does not matter. */
  private[githubpages] def buildDirFilter(dirsToIgnore: Set[String], ignoreDotDirs: Boolean): File => Boolean = {
    def isIgnoredName(name: String): Boolean = dirsToIgnore.exists(_.equalsIgnoreCase(name))

    if (ignoreDotDirs)
      (dir: File) => !(isIgnoredName(dir.getName) || dir.getName.startsWith("."))
    else
      (dir: File) => !isIgnoredName(dir.getName)
  }

  private def noJekyllFile(siteDir: Data.SiteDir): File = siteDir.siteDir / ".nojekyll"

  /** Fails if the site folder has nothing to publish, so that publishing cannot replace the whole site with nothing.
    * The `.nojekyll` in the site folder does not count, because an earlier publish can have created it.
    */
  private[githubpages] def checkSiteDir[F[_]: Fx: Monad](
    siteDir: Data.SiteDir,
    dirFilter: File => Boolean,
  ): F[Either[GitHubError, Unit]] =
    (for {
      isDirectory <- effectOf(siteDir.siteDir.isDirectory).rightT[GitHubError]
      _           <- if (isDirectory) pureOf(()).rightT[GitHubError]
                     else pureOf(GitHubError.siteDirNotFound(siteDir)).leftT[Unit]
      dirs        <- FileF
                       .getAllDirsRecursively[F](siteDir.siteDir, dirFilter)
                       .eitherT
                       .leftMap(GitHubError.fileHandling("getting the folders to publish")(_))
      files       <- FileF
                       .getAllFiles[F](dirs)
                       .eitherT
                       .leftMap(GitHubError.fileHandling("getting the files to publish")(_))
      _           <- if (files.exists(_.getPath =!= noJekyllFile(siteDir).getPath)) pureOf(()).rightT[GitHubError]
                     else pureOf(GitHubError.noFilesToPublish(siteDir)).leftT[Unit]
    } yield ()).value

  /** Fails if the org name or the repo name is empty, which is the default when the plugin cannot get it from `origin` */
  private[githubpages] def checkGitHubRepo(gitHubRepo: Data.GitHubRepo): Either[GitHubError, Unit] =
    Either.cond(
      gitHubRepo.org.org.trim.nonEmpty && gitHubRepo.repo.repo.trim.nonEmpty,
      (),
      GitHubError.gitHubRepoNotSet(gitHubRepo),
    )

  override lazy val globalSettings: Seq[Def.Setting[?]] = Seq(
    gitHubPagesBranch           := "gh-pages",
    gitHubPagesNoJekyll         := true,
    gitHubPagesPublishForcePush := GitHubPagesEnv.forcePush(sys.env)
  )

  override lazy val projectSettings: Seq[Def.Setting[?]] = Seq(
    gitHubPagesGitHubBaseUrl          := GitHubPagesEnv.baseUrl(sys.env),
    gitHubPagesGitHubAuthorizeUrl     := GitHubPagesEnv.authorizeUrl(sys.env),
    gitHubPagesGitHubAccessTokenUrl   := GitHubPagesEnv.accessTokenUrl(sys.env),
    gitHubPagesGitHubHeaders          := returnOrThrowMessageOnlyException(GitHubPagesEnv.headers(sys.env))(identity),
    gitHubPagesGitHubToken            := GitHubPagesEnv.gitHubToken(sys.env),
    gitHubPagesDirsToIgnore           := defaultDirNamesShouldBeIgnored,
    gitHubPagesIgnoreDotDirs          := true,
    gitHubPagesAcceptedTextExtensions := GitHubApi.defaultTextExtensions,
    gitHubPagesAcceptedTextMaxLength  := GitHubApi.defaultMaximumLength,
    gitHubPagesPublishTreeBatchMaxEntries                 := GitHubApi.defaultTreeBatchMaxEntries,
    gitHubPagesPublishTreeBatchMaxBytes                   := GitHubApi.defaultTreeBatchMaxBytes,
    gitHubPagesOrgName                                    := gitRemoteInfo._1,
    gitHubPagesRepoName                                   := gitRemoteInfo._2,
    /* The default is here, not in globalSettings, so that it uses the gitHubPagesBranch of the project.
     * A project setting hides the value set in ThisBuild or Global, so this uses that value first if there is one.
     */
    gitHubPagesPublishCommitMessage                       := (ThisBuild / gitHubPagesPublishCommitMessage)
      .?
      .value
      .getOrElse(GitHubPagesEnv.commitMessage(sys.env, Data.GitHubPagesBranch(gitHubPagesBranch.value))),
    gitHubPagesPublishRequestTimeout                      := DefaultGitHubPagesPublishRequestTimeout,
    gitHubPagesPublishMaxRateLimitWait                    := GitHubApi.defaultMaxRateLimitWait.maxRateLimitWait,
    gitHubPagesBranchExists                               := Def.uncached {
      val ghPagesBranch = Data.GitHubPagesBranch(gitHubPagesBranch.value)
      returnOrThrowMessageOnlyException(
        GitHubPagesBranchChecker.exists(
          runCommand = command => GitHubPagesBranchChecker.run(sys.process.Process(command)),
          gitHubPagesBranch = ghPagesBranch,
        )
      )(identity)
    },
    gitHubPagesGetCurrentBranch                           := Def.uncached {
      import sys.process.*
      GitHubPagesEnv.currentBranch(sys.env, List("git", "rev-parse", "--abbrev-ref", "HEAD").!!.trim)
    },
    gitHubPagesUseGithubTokenForGitHubPagesBranchCreation := true,
    gitHubPagesCreateGitHubPagesBranchIfNotExist          := Def.uncached {
      val logger        = sLog.value
      val ghPagesBranch = gitHubPagesBranch.value

      val useGhToken = gitHubPagesUseGithubTokenForGitHubPagesBranchCreation.value

      val orgName  = gitHubPagesOrgName.value
      val repoName = gitHubPagesRepoName.value

      if (gitHubPagesBranchExists.value) {
        logger.info(s">> The GitHub Pages branch (`$ghPagesBranch`) already exists so ignore creating it")
      } else {
        import sys.process.*

        GitHubPagesBranchCreator
          .create(
            runCommand = _.!!,
            log = message => logger.info(message),
            env = sys.env,
            useGitHubToken = useGhToken,
            gitHubRepo = Data.GitHubRepo(Data.GitHubRepo.Org(orgName), Data.GitHubRepo.Repo(repoName)),
            gitHubPagesBranch = Data.GitHubPagesBranch(ghPagesBranch),
          )
          .fold(failWithMessage, identity)
      }

    },
    publishToGitHubPages                                  := Def.uncached(Def.taskDyn {
      val gitHubPagesPublishBranch = Data.GitHubPagesBranch(gitHubPagesBranch.value)

      val siteDir        = Data.SiteDir(gitHubPagesSiteDir.value)
      val noJekyll       = gitHubPagesNoJekyll.value
      val gitHubRepoOrg  = Data.GitHubRepo.Org(gitHubPagesOrgName.value)
      val gitHubRepoRepo = Data.GitHubRepo.Repo(gitHubPagesRepoName.value)
      val gitHubToken    = gitHubPagesGitHubToken.value.map(Data.GitHubRepoWithAuth.AccessToken.apply)
      val commitMessage  = Data.CommitMessage(gitHubPagesPublishCommitMessage.value)
      val dirsToIgnore   = gitHubPagesDirsToIgnore.value
      val ignoreDotDirs  = gitHubPagesIgnoreDotDirs.value
      val forcePush      = gitHubPagesPublishForcePush.value
      val dirFilter      = buildDirFilter(dirsToIgnore, ignoreDotDirs)

      val textExtensions = gitHubPagesAcceptedTextExtensions.value
      val textMaxLength  = gitHubPagesAcceptedTextMaxLength.value
      val blobConfig     = Data.BlobConfig(textExtensions, textMaxLength)

      val treeBatchConfig = Data.TreeBatchConfig(
        gitHubPagesPublishTreeBatchMaxEntries.value,
        gitHubPagesPublishTreeBatchMaxBytes.value,
      )

      val maxRateLimitWait = Data.MaxRateLimitWait(gitHubPagesPublishMaxRateLimitWait.value)

      val gitHubApiConfig: GitHubApiConfig = GitHubApiConfig(
        baseUrl = GitHubApiConfig.BaseUrl(gitHubPagesGitHubBaseUrl.value),
        authorizeUrl = GitHubApiConfig.AuthorizeUrl(gitHubPagesGitHubAuthorizeUrl.value),
        accessTokenUrl = GitHubApiConfig.AccessTokenUrl(gitHubPagesGitHubAccessTokenUrl.value),
        headers = GitHubApiConfig.Headers(gitHubPagesGitHubHeaders.value)
      )

      import cats.effect.unsafe.implicits.global
      import effectie.instances.ce3.fx.ioFx

      implicit val log: CanLog = new SbtLogger(streams.value.log)

      /* `GitHubApi.doesBranchExist` takes an implicit GithubConfig.
       * Without this, it uses the implicit GithubConfig.default from github4s,
       * so it ignores gitHubPagesGitHubBaseUrl and gitHubPagesGitHubHeaders.
       */
      implicit val githubConfig: GithubConfig = GitHubApiConfig.toGithubConfig(gitHubApiConfig)

      if (gitHubToken.nonEmpty) {
        val requestTimeout           = gitHubPagesPublishRequestTimeout.value
        @SuppressWarnings(Array("org.wartremover.warts.Throw"))
        val publishToGitHubPagesTask = Def.task {
          returnOrThrowMessageOnlyException(checkGitHubRepo(Data.GitHubRepo(gitHubRepoOrg, gitHubRepoRepo)))(
            GitHubError.render
          )
          (for {
            commitMessage <- IO.pure(commitMessage)
            _             <- IO(
                               log.info(
                                 s"""Committing files from ${siteDir.siteDir.getCanonicalPath}
                                    |  into the branch to publish GitHub Pages (i.e. '${gitHubPagesPublishBranch.gitHubPagesBranch}')
                                    |  * repo: ${gitHubRepoOrg.org}/${gitHubRepoRepo.repo}
                                    |  * commit-message: ${commitMessage.commitMessage}
                                    |""".stripMargin
                               )
                             )
            result        <-
              EmberClientBuilder
                .default[IO]
                .withTimeout(requestTimeout)
                .build
                .use { client =>
                  (for {
                    gitHubRepo       <-
                      IO.pure(Data.GitHubRepoWithAuth(Data.GitHubRepo(gitHubRepoOrg, gitHubRepoRepo), gitHubToken))
                        .rightT[GitHubError]
                    pageBranchExists <-
                      GitHubApi
                        .doesBranchExist[IO](
                          client,
                          gitHubRepo,
                          Data.Branch(gitHubPagesPublishBranch.gitHubPagesBranch),
                          maxRateLimitWait,
                        )
                        .eitherT

                    _      <- if (pageBranchExists) IO.unit.rightT
                              else
                                IO(GitHubError.pagePublishBranchNotExist(gitHubRepo.gitHubRepo, gitHubPagesPublishBranch))
                                  .leftT[Unit]
                    /* This must run before .nojekyll is created, because creating it also creates the site folder. */
                    _      <- checkSiteDir[IO](siteDir, dirFilter).eitherT
                    _      <- (if (noJekyll) IO(SbtIo.touch(noJekyllFile(siteDir))) else IO.unit).rightT
                    result <- pushToGhPages[IO](
                                client,
                                gitHubApiConfig,
                                gitHubRepo,
                                gitHubPagesPublishBranch,
                                commitMessage,
                                siteDir,
                                dirFilter,
                                GitHubApi.buildIsText(blobConfig),
                                GitHubApi.essentialHeaders,
                                forcePush,
                                treeBatchConfig,
                                maxRateLimitWait,
                              ).eitherT
                  } yield result).value
                }
          } yield result).unsafeRunSync() match {
            case Right(Some(ref)) =>
              log.info(
                s"Successfully pushed to ${gitHubPagesPublishBranch.gitHubPagesBranch} at ${gitHubRepoOrg.org}/${gitHubRepoRepo.repo} " +
                  s"- Ref.Sha: ${ref.`object`.sha}"
              )

            case Right(None) =>
              failWithMessage(
                s"There was nothing to push to ${gitHubPagesPublishBranch.gitHubPagesBranch} at ${gitHubRepoOrg.org}/${gitHubRepoRepo.repo}"
              )

            case Left(error) =>
              failWithMessage(GitHubError.render(error))
          }
        }
        publishToGitHubPagesTask
      } else {
        Def.task(
          failWithMessage(
            s"""
               |You must provide a GitHub token through
               |the environment variable named 'GITHUB_TOKEN' for pushing GitHub Pages.
               |If you are using GitHub Actions, in your GitHub Actions workflow yaml file,
               |you can just do something like
               |
               |    - name: Publish GitHub Pages
               |      env:
               |        GITHUB_TOKEN: $${{ secrets.GITHUB_TOKEN }}
               |      run: sbt publishToGitHubPages
               |
               |""".stripMargin
          )
        )
      }
    }.value)
  )

  /** Gets the Github user and repository from the git remote info */
  private val gitRemoteInfo = {
    import scala.sys.process.*

    try {
      val remote = List("git", "ls-remote", "--get-url", "origin").!!.trim()
      GitRemote.parseUrl(remote).fold(("", ""))(gitHubRepo => (gitHubRepo.org.org, gitHubRepo.repo.repo))
    } catch {
      case NonFatal(_) => ("", "")
    }
  }

}
