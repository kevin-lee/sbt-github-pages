package githubpages

import cats.effect.IO
import cats.effect.unsafe.implicits.global
import effectie.instances.ce3.fx.ioFx
import filef.FileError
import githubpages.github.{Data, GitHubError}
import hedgehog.*
import hedgehog.runner.*

// `import hedgehog.*` brings `hedgehog.sbt` into scope, which shadows the root `sbt` package.
import _root_.sbt.io.IO as SbtIo

import java.io.File
import java.nio.file.{Files, Paths}
import scala.util.{Failure, Success, Try}

/** @author Kevin Lee
  * @since 2026-07-10
  */
object GitHubPagesPluginSpec extends Properties {

  override def tests: List[Test] = List(
    property("returnOrThrowMessageOnlyException returns the value of a Right", testReturnRight),
    property("returnOrThrowMessageOnlyException throws a MessageOnlyException for a Left", testThrowForLeft),
    example("buildDirFilter ignores the given names in any case and accepts the other dirs", testIgnoredDirNames),
    /* #308: Ignore the case of the names in gitHubPagesDirsToIgnore { */
    example("buildDirFilter ignores a dir when its name in the setting has upper-case letters", testUpperCaseNames),
    property("buildDirFilter ignores a dir when the names differ only in case", testNamesDifferentInCase),
    example(
      "checkSiteDir fails with NoFilesToPublish when the files are only in a dir ignored with an upper-case name",
      testCheckSiteDirOnlyUpperCaseIgnoredDir,
    ),
    /* } #308: Ignore the case of the names in gitHubPagesDirsToIgnore */
    example("buildDirFilter ignores dot dirs only when ignoreDotDirs is true", testDotDirs),
    /* #305: Check the site folder before publishing { */
    example("checkSiteDir accepts a site folder with a file", testCheckSiteDirWithFile),
    example("checkSiteDir accepts a site folder with a file only in a sub-folder", testCheckSiteDirWithFileInSubDir),
    example("checkSiteDir accepts a .nojekyll in a sub-folder", testCheckSiteDirNoJekyllInSubDir),
    example("checkSiteDir fails with SiteDirNotFound when the folder does not exist", testCheckSiteDirMissing),
    example("checkSiteDir fails with SiteDirNotFound when the path is a file", testCheckSiteDirNotDirectory),
    example("checkSiteDir fails with NoFilesToPublish when the folder is empty", testCheckSiteDirEmpty),
    example("checkSiteDir fails with NoFilesToPublish when there is only .nojekyll", testCheckSiteDirOnlyNoJekyll),
    example(
      "checkSiteDir fails with NoFilesToPublish when the files are only in ignored folders",
      testCheckSiteDirOnlyIgnoredDirs,
    ),
    /* } #305: Check the site folder before publishing */
    /* #317: Publish a site folder that has an ignored name { */
    example("checkSiteDir accepts a site folder that has an ignored name", testCheckSiteDirIgnoredName),
    example(
      "checkSiteDir fails with NoFilesToPublish when a site folder with an ignored name has files only in ignored folders",
      testCheckSiteDirIgnoredNameOnlyIgnoredDirs,
    ),
    /* } #317: Publish a site folder that has an ignored name */
    /* #311: Check the org name and the repo name before publishing { */
    property("checkGitHubRepo accepts an org name and a repo name", testCheckGitHubRepo),
    property("checkGitHubRepo fails with GitHubRepoNotSet when a name is empty or blank", testCheckGitHubRepoBlank),
    /* } #311: Check the org name and the repo name before publishing */
    /* #332: Fail when there is a broken link { */
    example("checkSiteDir fails with BrokenLink when the site has a broken link", testCheckSiteDirBrokenLink),
    example("checkSiteDir accepts a broken link that has an ignored name", testCheckSiteDirIgnoredBrokenLinks),
    /* } #332: Fail when there is a broken link */
    /* #335: Publish a link under its own name { */
    example("checkSiteDir accepts links to targets in the site folder", testCheckSiteDirLinks),
    example("checkSiteDir fails when a link leads outside the site folder or never ends", testCheckSiteDirWrongLinks),
    example("checkSiteDir accepts a link that never ends and has an ignored name", testCheckSiteDirIgnoredLink),
    /* } #335: Publish a link under its own name */
  )

  def testReturnRight: Property =
    for {
      value <- Gen.string(Gen.alphaNum, Range.linear(1, 20)).log("value")
    } yield GitHubPagesPlugin.returnOrThrowMessageOnlyException(Right(value): Either[Int, String])(code =>
      s"error: $code"
    ) ==== value

  def testThrowForLeft: Property =
    for {
      code <- Gen.int(Range.linear(1, 100)).log("code")
    } yield Try(
      GitHubPagesPlugin.returnOrThrowMessageOnlyException(Left(code): Either[Int, String])(c => s"error: $c")
    ) match {
      // `import hedgehog.*` brings `hedgehog.sbt` into scope, which shadows the root `sbt` package.
      case Failure(throwable: _root_.sbt.MessageOnlyException) =>
        throwable.getMessage ==== s"error: $code"

      case Failure(throwable) =>
        Result.failure.log(s"Expected a MessageOnlyException but got $throwable")

      case Success(value) =>
        Result.failure.log(s"Expected a MessageOnlyException but got the value $value")
    }

  private def acceptedNamesWith(dirsToIgnore: Set[String], ignoreDotDirs: Boolean)(names: List[String]): List[String] =
    names.filter(name =>
      GitHubPagesPlugin.buildDirFilter(dirsToIgnore, ignoreDotDirs)(new File(new File("site"), name))
    )

  private def acceptedNames(ignoreDotDirs: Boolean)(names: List[String]): List[String] =
    acceptedNamesWith(Set("target", "bin"), ignoreDotDirs)(names)

  def testIgnoredDirNames: Result = {
    val names    = List("target", "Target", "TARGET", "bin", "BIN", "docs", "Docs", "my-target", "targets")
    val expected = List("docs", "Docs", "my-target", "targets")
    Result.all(
      List(true, false).map(ignoreDotDirs =>
        (acceptedNames(ignoreDotDirs)(names) ==== expected).log(s"ignoreDotDirs: ${ignoreDotDirs.toString}")
      )
    )
  }

  /* #308: Ignore the case of the names in gitHubPagesDirsToIgnore { */

  def testUpperCaseNames: Result = {
    val names    = List("Drafts", "drafts", "DRAFTS", "target", "Target", "docs", "Draft", "My-Drafts")
    val expected = List("docs", "Draft", "My-Drafts")
    Result.all(
      List(true, false).map(ignoreDotDirs =>
        (acceptedNamesWith(Set("Drafts", "target"), ignoreDotDirs)(names) ==== expected)
          .log(s"ignoreDotDirs: ${ignoreDotDirs.toString}")
      )
    )
  }

  def testNamesDifferentInCase: Property =
    for {
      name          <- Gen.string(Gen.alphaNum, Range.linear(1, 20)).log("name")
      nameToIgnore  <- genInAnyCase(name).log("nameToIgnore")
      dirName       <- genInAnyCase(name).log("dirName")
      ignoreDotDirs <- Gen.boolean.log("ignoreDotDirs")
    } yield acceptedNamesWith(Set(nameToIgnore), ignoreDotDirs)(List(dirName, s"${dirName}1")) ==== List(s"${dirName}1")

  /** The name with each letter in upper case or lower case at random */
  private[githubpages] def genInAnyCase(name: String): Gen[String] =
    Gen
      .list(Gen.boolean, Range.singleton(name.length))
      .map(upperCases =>
        name
          .toList
          .zip(upperCases)
          .map { case (char, isUpperCase) => if (isUpperCase) char.toUpper else char.toLower }
          .mkString
      )

  def testCheckSiteDirOnlyUpperCaseIgnoredDir: Result =
    SbtIo.withTemporaryDirectory { siteDir =>
      SbtIo.touch(new File(siteDir, "Drafts/a.html"))
      GitHubPagesPlugin
        .checkSiteDir[IO](
          Data.SiteDir(siteDir),
          GitHubPagesPlugin.buildDirFilter(Set("Drafts"), ignoreDotDirs = true),
        )
        .unsafeRunSync() ==== noFilesToPublish(siteDir)
    }

  /* } #308: Ignore the case of the names in gitHubPagesDirsToIgnore */

  def testDotDirs: Result = {
    val names = List(".github", ".Cache", "docs", "v1.0")
    Result.all(
      List(
        acceptedNames(ignoreDotDirs = true)(names) ==== List("docs", "v1.0"),
        acceptedNames(ignoreDotDirs = false)(names) ==== names,
      )
    )
  }

  /* #305: Check the site folder before publishing { */

  private def checkSiteDir(siteDir: File): Either[GitHubError, Unit] =
    GitHubPagesPlugin
      .checkSiteDir[IO](
        Data.SiteDir(siteDir),
        GitHubPagesPlugin.buildDirFilter(Set("target", "bin"), ignoreDotDirs = true),
      )
      .unsafeRunSync()

  /** Checks a site folder that has only the given files */
  private def checkSiteDirWith(paths: List[String])(expected: File => Either[GitHubError, Unit]): Result =
    SbtIo.withTemporaryDirectory { siteDir =>
      paths.foreach(path => SbtIo.touch(new File(siteDir, path)))
      checkSiteDir(siteDir) ==== expected(siteDir)
    }

  private def noFilesToPublish(siteDir: File): Either[GitHubError, Unit] =
    Left(GitHubError.noFilesToPublish(Data.SiteDir(siteDir)))

  def testCheckSiteDirWithFile: Result =
    checkSiteDirWith(List(".nojekyll", "index.html"))(_ => Right(()))

  def testCheckSiteDirWithFileInSubDir: Result =
    checkSiteDirWith(List("docs/guide/index.html"))(_ => Right(()))

  def testCheckSiteDirNoJekyllInSubDir: Result =
    checkSiteDirWith(List("docs/.nojekyll"))(_ => Right(()))

  def testCheckSiteDirMissing: Result =
    SbtIo.withTemporaryDirectory { dir =>
      val siteDir = new File(dir, "no-such-site")
      Result.all(
        List(
          checkSiteDir(siteDir) ==== Left(GitHubError.siteDirNotFound(Data.SiteDir(siteDir))),
          Result.assert(!siteDir.exists).log("checkSiteDir must not create the folder"),
        )
      )
    }

  def testCheckSiteDirNotDirectory: Result =
    SbtIo.withTemporaryDirectory { dir =>
      val siteDir = new File(dir, "site.html")
      SbtIo.touch(siteDir)
      checkSiteDir(siteDir) ==== Left(GitHubError.siteDirNotFound(Data.SiteDir(siteDir)))
    }

  def testCheckSiteDirEmpty: Result =
    checkSiteDirWith(List.empty[String])(noFilesToPublish)

  def testCheckSiteDirOnlyNoJekyll: Result =
    checkSiteDirWith(List(".nojekyll"))(noFilesToPublish)

  def testCheckSiteDirOnlyIgnoredDirs: Result =
    checkSiteDirWith(List(".nojekyll", "target/a.html", "docs/bin/b.html", ".cache/c.html"))(noFilesToPublish)

  /* } #305: Check the site folder before publishing */

  /* #317: Publish a site folder that has an ignored name { */

  /** Checks a site folder that has only the given file, once for each name that the filter ignores.
    * The name `.` is the one of `file(".")`.
    */
  private def checkSiteDirWithIgnoredNames(path: String)(expected: File => Either[GitHubError, Unit]): Result =
    Result.all(
      List("target", "Bin", ".site", ".").map(name =>
        SbtIo.withTemporaryDirectory { dir =>
          val siteDir = new File(dir, name)
          SbtIo.touch(new File(siteDir, path))
          (checkSiteDir(siteDir) ==== expected(siteDir)).log(s"name: $name")
        }
      )
    )

  def testCheckSiteDirIgnoredName: Result =
    checkSiteDirWithIgnoredNames("index.html")(_ => Right(()))

  def testCheckSiteDirIgnoredNameOnlyIgnoredDirs: Result =
    checkSiteDirWithIgnoredNames("target/a.html")(noFilesToPublish)

  /* } #317: Publish a site folder that has an ignored name */

  /* #311: Check the org name and the repo name before publishing { */

  private def genName: Gen[String] = Gen.string(Gen.alphaNum, Range.linear(1, 20))

  private def genBlank: Gen[String] = Gen.string(Gen.element1(' ', '\t'), Range.linear(0, 3))

  private def gitHubRepo(org: String, repo: String): Data.GitHubRepo =
    Data.GitHubRepo(Data.GitHubRepo.Org(org), Data.GitHubRepo.Repo(repo))

  def testCheckGitHubRepo: Property =
    for {
      org  <- genName.log("org")
      repo <- genName.log("repo")
    } yield GitHubPagesPlugin.checkGitHubRepo(gitHubRepo(org, repo)) ==== Right(())

  def testCheckGitHubRepoBlank: Property =
    for {
      org   <- genName.log("org")
      repo  <- genName.log("repo")
      blank <- genBlank.log("blank")
    } yield Result.all(
      List(gitHubRepo(blank, repo), gitHubRepo(org, blank), gitHubRepo(blank, blank)).map(invalidRepo =>
        GitHubPagesPlugin.checkGitHubRepo(invalidRepo) ==== Left(GitHubError.gitHubRepoNotSet(invalidRepo))
      )
    )

  /* } #311: Check the org name and the repo name before publishing */

  /* #332: Fail when there is a broken link { */

  /** Checks a site folder that has index.html and broken links with the given names */
  private def checkSiteDirWithBrokenLinks(names: List[String])(expected: File => Either[GitHubError, Unit]): Result =
    SbtIo.withTemporaryDirectory { siteDir =>
      SbtIo.touch(new File(siteDir, "index.html"))
      names.foreach(name => Files.createSymbolicLink(new File(siteDir, name).toPath, Paths.get("no-such-file")))
      checkSiteDir(siteDir) ==== expected(siteDir)
    }

  def testCheckSiteDirBrokenLink: Result =
    checkSiteDirWithBrokenLinks(List("page.html"))(siteDir =>
      Left(
        GitHubError.fileHandling("getting the folders to publish")(
          FileError.brokenLink(new File(siteDir, "page.html"))
        )
      )
    )

  def testCheckSiteDirIgnoredBrokenLinks: Result =
    checkSiteDirWithBrokenLinks(List(".#index.html", "Target"))(_ => Right(()))

  /* } #332: Fail when there is a broken link */

  /* #335: Publish a link under its own name { */

  /** Checks a site folder that has docs/index.html and the links given as `name -> target` */
  private def checkSiteDirWithLinks(
    links: List[(String, String)]
  )(expected: File => Either[GitHubError, Unit]): Result =
    SbtIo.withTemporaryDirectory { dir =>
      val siteDir = new File(dir, "site")
      SbtIo.touch(new File(siteDir, "docs/index.html"))
      SbtIo.touch(new File(dir, "other/page.html"))
      links.foreach {
        case (name, target) => Files.createSymbolicLink(new File(siteDir, name).toPath, Paths.get(target))
      }
      checkSiteDir(siteDir) ==== expected(siteDir)
    }

  def testCheckSiteDirLinks: Result =
    checkSiteDirWithLinks(List("page.html" -> "docs/index.html", "alias" -> "docs"))(_ => Right(()))

  def testCheckSiteDirWrongLinks: Result =
    Result.all(
      List[(String, (File, File) => FileError)](
        "../other/page.html" -> ((link, siteDir) =>
          FileError.linkOutsideBaseDir(link, new File(siteDir, "../other/page.html").getCanonicalFile, siteDir)
        ),
        "."                  -> ((link, siteDir) => FileError.linkToContainingDir(link, siteDir.getCanonicalFile)),
      ).map {
        case (target, fileError) =>
          checkSiteDirWithLinks(List("link" -> target))(siteDir =>
            Left(
              GitHubError.fileHandling("getting the folders to publish")(fileError(new File(siteDir, "link"), siteDir))
            )
          )
      }
    )

  def testCheckSiteDirIgnoredLink: Result =
    checkSiteDirWithLinks(List("Target" -> "."))(_ => Right(()))

  /* } #335: Publish a link under its own name */

}
