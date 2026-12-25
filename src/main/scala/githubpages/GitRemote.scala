package githubpages

import cats.syntax.all.*
import githubpages.github.Data

/** @author Kevin Lee
  * @since 2026-12-26
  */
private[githubpages] object GitRemote {

  private val identifier  = """([^\/]+?)"""
  private val GitHubHttps = s"https://github.com/$identifier/$identifier(?:\\.git)?".r
  private val GitHubGit   = s"git://github.com:$identifier/$identifier(?:\\.git)?".r
  private val GitHubSsh   = s"git@github.com:$identifier/$identifier(?:\\.git)?".r

  /** Gets the GitHub organization (or user) and the repository from the URL of a Git remote */
  def parseUrl(remoteUrl: String): Option[Data.GitHubRepo] =
    remoteUrl match {
      case GitHubHttps(org, repo) => gitHubRepo(org, repo).some
      case GitHubGit(org, repo) => gitHubRepo(org, repo).some
      case GitHubSsh(org, repo) => gitHubRepo(org, repo).some
      case _ => none[Data.GitHubRepo]
    }

  private def gitHubRepo(org: String, repo: String): Data.GitHubRepo =
    Data.GitHubRepo(Data.GitHubRepo.Org(org), Data.GitHubRepo.Repo(repo))

}
