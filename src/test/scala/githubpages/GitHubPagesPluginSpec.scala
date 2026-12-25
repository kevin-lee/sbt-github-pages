package githubpages

import cats.effect.IO
import cats.effect.unsafe.implicits.global
import effectie.instances.ce3.fx.ioFx
import githubpages.github.{Data, GitHubError}
import hedgehog.*
import hedgehog.runner.*

// `import hedgehog.*` brings `hedgehog.sbt` into scope, which shadows the root `sbt` package.
import _root_.sbt.io.IO as SbtIo

import java.io.File
import scala.util.{Failure, Success, Try}

/** @author Kevin Lee
  * @since 2026-07-10
  */
object GitHubPagesPluginSpec extends Properties {

  override def tests: List[Test] = List(
    property("returnOrThrowMessageOnlyException returns the value of a Right", testReturnRight),
    property("returnOrThrowMessageOnlyException throws a MessageOnlyException for a Left", testThrowForLeft),
    example("buildDirFilter ignores the given names in any case and accepts the other dirs", testIgnoredDirNames),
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

  private def acceptedNames(ignoreDotDirs: Boolean)(names: List[String]): List[String] =
    names.filter(name =>
      GitHubPagesPlugin.buildDirFilter(Set("target", "bin"), ignoreDotDirs)(new File(new File("site"), name))
    )

  def testIgnoredDirNames: Result = {
    val names    = List("target", "Target", "TARGET", "bin", "docs", "Docs", "my-target", "targets")
    val expected = List("docs", "Docs", "my-target", "targets")
    Result.all(
      List(true, false).map(ignoreDotDirs =>
        (acceptedNames(ignoreDotDirs)(names) ==== expected).log(s"ignoreDotDirs: ${ignoreDotDirs.toString}")
      )
    )
  }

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

}
