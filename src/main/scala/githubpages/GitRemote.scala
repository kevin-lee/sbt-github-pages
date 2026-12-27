package githubpages

import cats.syntax.all.*
import githubpages.github.Data

/** @author Kevin Lee
  * @since 2026-12-26
  */
private[githubpages] object GitRemote {

  /** The org, the repo and what can come after them. The case of the names stays as it is. */
  private val orgAndRepo = """([^/]+)/([^/]+?)(?:\.git)?/?"""

  /** For example, `https://github.com/org/repo`, `https://user@github.com/org/repo.git` and `ssh://git@github.com:22/org/repo` */
  private val GitHubUrl = raw"(?i:(?:https?|git|ssh)://(?:[^/]*@)?github\.com(?::\d+)?)/$orgAndRepo".r

  /** GitHub's host for SSH over the HTTPS port. For example, `ssh://git@ssh.github.com:443/org/repo.git` */
  private val GitHubSshOverHttpsPort = raw"(?i:ssh://(?:[^/]*@)?ssh\.github\.com(?::\d+)?)/$orgAndRepo".r

  /** For example, `git@github.com:org/repo.git` */
  private val GitHubScpLike = raw"(?i:(?:[^/:]*@)?github\.com):/?$orgAndRepo".r

  /** For example, `git://github.com:org/repo.git` */
  private val GitHubGitWithColon = raw"(?i:git://github\.com):$orgAndRepo".r

  /** Gets the GitHub organization (or user) and the repository from the URL of a Git remote.
    * The case of the scheme and the host does not matter.
    */
  def parseUrl(remoteUrl: String): Option[Data.GitHubRepo] =
    remoteUrl match {
      case GitHubUrl(org, repo) => gitHubRepo(org, repo).some
      case GitHubSshOverHttpsPort(org, repo) => gitHubRepo(org, repo).some
      case GitHubScpLike(org, repo) => gitHubRepo(org, repo).some
      case GitHubGitWithColon(org, repo) => gitHubRepo(org, repo).some
      case _ => none[Data.GitHubRepo]
    }

  private def gitHubRepo(org: String, repo: String): Data.GitHubRepo =
    Data.GitHubRepo(Data.GitHubRepo.Org(org), Data.GitHubRepo.Repo(repo))

}
