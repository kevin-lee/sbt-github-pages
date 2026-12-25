package githubpages

import cats.syntax.all.*
import githubpages.github.Data
import hedgehog.*
import hedgehog.runner.*
import io.circe.syntax.*

import java.util.concurrent.atomic.AtomicInteger

/** @author Kevin Lee
  * @since 2026-12-26
  */
object GitHubPagesEnvSpec extends Properties {

  override def tests: List[Test] = List(
    property("baseUrl returns GITHUB_ENT_BASE_URL", testSet("GITHUB_ENT_BASE_URL", GitHubPagesEnv.baseUrl)),
    example(
      "baseUrl returns the URL of github.com when GITHUB_ENT_BASE_URL is not set",
      GitHubPagesEnv.baseUrl(otherEnv) ==== "https://api.github.com/"
    ),
    property(
      "authorizeUrl returns GITHUB_ENT_AUTHORIZE_URL",
      testSet("GITHUB_ENT_AUTHORIZE_URL", GitHubPagesEnv.authorizeUrl)
    ),
    example(
      "authorizeUrl returns the URL of github.com when GITHUB_ENT_AUTHORIZE_URL is not set",
      GitHubPagesEnv.authorizeUrl(otherEnv) ====
        "https://github.com/login/oauth/authorize?client_id=%s&redirect_uri=%s&scope=%s&state=%s"
    ),
    property(
      "accessTokenUrl returns GITHUB_ENT_ACCESS_TOKEN_URL",
      testSet("GITHUB_ENT_ACCESS_TOKEN_URL", GitHubPagesEnv.accessTokenUrl)
    ),
    example(
      "accessTokenUrl returns the URL of github.com when GITHUB_ENT_ACCESS_TOKEN_URL is not set",
      GitHubPagesEnv.accessTokenUrl(otherEnv) ==== "https://github.com/login/oauth/access_token"
    ),
    property("headers returns the JSON object of strings in GITHUB_ENT_HEADERS", testHeaders),
    example(
      "headers returns the default headers of github4s when GITHUB_ENT_HEADERS is not set",
      GitHubPagesEnv.headers(otherEnv) ==== Right(Map("User-Agent" -> "github4s"))
    ),
    example("headers returns the error message for invalid JSON", testHeadersError("not JSON")),
    example("headers returns the error message for a blank value", testHeadersError(" ")),
    example("headers returns the error message for a JSON array", testHeadersError("""["a", "b"]""")),
    example("headers returns the error message for a JSON object with a number", testHeadersError("""{"a": 1}""")),
    property("gitHubToken returns GITHUB_TOKEN", testSet("GITHUB_TOKEN", GitHubPagesEnv.gitHubToken(_).orEmpty)),
    example(
      "gitHubToken returns None when GITHUB_TOKEN is not set",
      GitHubPagesEnv.gitHubToken(otherEnv) ==== None
    ),
    property(
      "commitMessage returns GITHUB_PAGES_PUBLISH_COMMIT_MESSAGE",
      testSet(
        "GITHUB_PAGES_PUBLISH_COMMIT_MESSAGE",
        GitHubPagesEnv.commitMessage(_, Data.GitHubPagesBranch("gh-pages"))
      )
    ),
    property("commitMessage returns 'Updated <branch>' when the variable is not set", testDefaultCommitMessage),
    example("forcePush is true for 1 and for true in any case", testForcePushTrue),
    example("forcePush is false for any other value and when the variable is not set", testForcePushFalse),
    property("currentBranch returns GITHUB_HEAD_REF first and does not run Git", testHeadRef),
    property("currentBranch returns GITHUB_REF_NAME without GITHUB_HEAD_REF and does not run Git", testRefName),
    property("currentBranch returns the branch from Git when both variables are not set or blank", testBranchFromGit),
  )

  private val otherEnv: Map[String, String] = Map("SOME_OTHER_VARIABLE" -> "some value")

  private def genValue: Gen[String] = Gen.string(Gen.alphaNum, Range.linear(1, 20))

  private def genSpaces: Gen[String] = Gen.string(Gen.element1(' ', '\t', '\n'), Range.linear(0, 3))

  private def genNotSetOrBlank(name: String): Gen[Map[String, String]] =
    Gen.choice1(
      Gen.constant(Map.empty[String, String]),
      genSpaces.map(spaces => Map(name -> spaces)),
    )

  private def testSet(name: String, read: Map[String, String] => String): Property =
    for {
      value <- genValue.log("value")
    } yield read(otherEnv + (name -> value)) ==== value

  def testHeaders: Property =
    for {
      headers <- Gen
                   .list(genValue.flatMap(name => genValue.map(value => name -> value)), Range.linear(0, 5))
                   .map(_.toMap)
                   .log("headers")
    } yield GitHubPagesEnv.headers(Map("GITHUB_ENT_HEADERS" -> headers.asJson.noSpaces)) ==== Right(headers)

  private def testHeadersError(json: String): Result =
    GitHubPagesEnv.headers(Map("GITHUB_ENT_HEADERS" -> json)) match {
      case Left(message) =>
        Result
          .all(
            List(
              Result.assert(
                message.startsWith(
                  "Invalid JSON for the environment variable 'GITHUB_ENT_HEADERS'\n - ERROR: "
                )
              ),
              Result.assert(message.endsWith(s"\n - Input: $json\n         ")),
            )
          )
          .log(s"message: $message")

      case Right(headers) =>
        Result.failure.log(s"Expected an error message but got the headers ${headers.mkString("[", ",", "]")}")
    }

  def testDefaultCommitMessage: Property =
    for {
      branch <- genValue.log("branch")
    } yield GitHubPagesEnv.commitMessage(otherEnv, Data.GitHubPagesBranch(branch)) ==== s"Updated $branch"

  private def forcePush(value: String): Boolean =
    GitHubPagesEnv.forcePush(Map("GITHUB_PAGES_PUBLISH_FORCE_PUSH" -> value))

  def testForcePushTrue: Result =
    Result.all(
      List("1", "true", "TRUE", "True").map(value => (forcePush(value) ==== true).log(s"value: '$value'"))
    )

  def testForcePushFalse: Result =
    Result.all(
      (GitHubPagesEnv.forcePush(otherEnv) ==== false) ::
        List("0", "false", "yes", "", " ", "11").map(value => (forcePush(value) ==== false).log(s"value: '$value'"))
    )

  /** Checks the current branch and how many times the branch from Git is evaluated */
  private def checkCurrentBranch(env: Map[String, String], expected: String, expectedGitCount: Int): Result = {
    val gitCount = new AtomicInteger(0)
    val actual   = GitHubPagesEnv.currentBranch(
      env, {
        gitCount.incrementAndGet()
        "branch-from-git"
      }
    )
    Result.all(
      List(
        actual ==== expected,
        gitCount.get ==== expectedGitCount,
      )
    )
  }

  def testHeadRef: Property =
    for {
      branch  <- genValue.log("branch")
      before  <- genSpaces.log("before")
      after   <- genSpaces.log("after")
      refName <- Gen
                   .choice1(
                     genNotSetOrBlank("GITHUB_REF_NAME"),
                     genValue.map(value => Map("GITHUB_REF_NAME" -> s"other-$value")),
                   )
                   .log("refName")
    } yield checkCurrentBranch(refName + ("GITHUB_HEAD_REF" -> s"$before$branch$after"), branch, 0)

  def testRefName: Property =
    for {
      branch  <- genValue.log("branch")
      before  <- genSpaces.log("before")
      after   <- genSpaces.log("after")
      headRef <- genNotSetOrBlank("GITHUB_HEAD_REF").log("headRef")
    } yield checkCurrentBranch(headRef + ("GITHUB_REF_NAME" -> s"$before$branch$after"), branch, 0)

  def testBranchFromGit: Property =
    for {
      headRef <- genNotSetOrBlank("GITHUB_HEAD_REF").log("headRef")
      refName <- genNotSetOrBlank("GITHUB_REF_NAME").log("refName")
    } yield checkCurrentBranch(headRef ++ refName, "branch-from-git", 1)

}
