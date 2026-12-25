package githubpages

import cats.syntax.all.*
import githubpages.github.Data
import githubpages.github.Data.GitHubApiConfig

/** The default values that come from the environment variables.
  * Each function gets the environment variables as a parameter. The plugin passes `sys.env`.
  *
  * @author Kevin Lee
  * @since 2026-12-26
  */
private[githubpages] object GitHubPagesEnv {

  def baseUrl(env: Map[String, String]): String =
    env.getOrElse("GITHUB_ENT_BASE_URL", GitHubApiConfig.default.baseUrl.baseUrl)

  def authorizeUrl(env: Map[String, String]): String =
    env.getOrElse("GITHUB_ENT_AUTHORIZE_URL", GitHubApiConfig.default.authorizeUrl.authorizeUrl)

  def accessTokenUrl(env: Map[String, String]): String =
    env.getOrElse("GITHUB_ENT_ACCESS_TOKEN_URL", GitHubApiConfig.default.accessTokenUrl.accessTokenUrl)

  /** @return the headers, or the error message if the value is not a JSON object of strings */
  def headers(env: Map[String, String]): Either[String, Map[String, String]] =
    env
      .get("GITHUB_ENT_HEADERS")
      .fold(GitHubApiConfig.default.headers.headers.asRight[String])(
        decodeJsonToMapOfStringToString("for the environment variable 'GITHUB_ENT_HEADERS'")
      )

  def gitHubToken(env: Map[String, String]): Option[String] =
    env.get("GITHUB_TOKEN")

  def commitMessage(env: Map[String, String], gitHubPagesBranch: Data.GitHubPagesBranch): String =
    env.getOrElse("GITHUB_PAGES_PUBLISH_COMMIT_MESSAGE", s"Updated ${gitHubPagesBranch.gitHubPagesBranch}")

  def forcePush(env: Map[String, String]): Boolean = {
    val forcePushStr = env.getOrElse("GITHUB_PAGES_PUBLISH_FORCE_PUSH", "")
    forcePushStr === "1" || forcePushStr.equalsIgnoreCase("true")
  }

  /** @param branchFromGit evaluated only when both `GITHUB_HEAD_REF` and `GITHUB_REF_NAME` are not set or blank */
  def currentBranch(env: Map[String, String], branchFromGit: => String): String =
    nonBlank(env, "GITHUB_HEAD_REF")
      .orElse(nonBlank(env, "GITHUB_REF_NAME"))
      .getOrElse(branchFromGit)

  private def nonBlank(env: Map[String, String], name: String): Option[String] =
    env.get(name).map(_.trim).filter(_.nonEmpty)

  private def decodeJsonToMapOfStringToString(
    message: String
  )(jsonString: String): Either[String, Map[String, String]] = {
    import _root_.io.circe.parser.*

    def errorMessage[A](err: A) =
      s"""Invalid JSON $message
         | - ERROR: $err
         | - Input: $jsonString
         """.stripMargin

    for {
      json    <- parse(jsonString).leftMap(errorMessage(_))
      headers <- json.as[Map[String, String]].leftMap(errorMessage(_))
    } yield headers
  }

}
