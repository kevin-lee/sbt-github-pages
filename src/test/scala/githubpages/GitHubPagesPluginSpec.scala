package githubpages

import hedgehog.*
import hedgehog.runner.*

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

}
