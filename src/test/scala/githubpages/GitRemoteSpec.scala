package githubpages

import githubpages.github.Data
import hedgehog.*
import hedgehog.runner.*

/** @author Kevin Lee
  * @since 2026-12-26
  */
object GitRemoteSpec extends Properties {

  override def tests: List[Test] = List(
    property("GitRemote.parseUrl returns the org and the repo of an HTTPS URL", testUrl("https://github.com/")),
    property("GitRemote.parseUrl returns the org and the repo of an SSH URL", testUrl("git@github.com:")),
    example("GitRemote.parseUrl keeps the dots in the repo name", testRepoWithDots),
    example("GitRemote.parseUrl returns None for a URL that is not a GitHub one", testNoMatch),
  )

  private def gitHubRepo(org: String, repo: String): Data.GitHubRepo =
    Data.GitHubRepo(Data.GitHubRepo.Org(org), Data.GitHubRepo.Repo(repo))

  private def genName: Gen[String] =
    Gen.string(Gen.choice1(Gen.alphaNum, Gen.element1('-', '_')), Range.linear(1, 20))

  private def testUrl(prefix: String): Property =
    for {
      org  <- genName.log("org")
      repo <- genName.log("repo")
    } yield Result.all(
      List(
        GitRemote.parseUrl(s"$prefix$org/$repo") ==== Some(gitHubRepo(org, repo)),
        GitRemote.parseUrl(s"$prefix$org/$repo.git") ==== Some(gitHubRepo(org, repo)),
      )
    )

  def testRepoWithDots: Result =
    Result.all(
      List(
        "https://github.com/kevin-lee/kevin-lee.github.io",
        "https://github.com/kevin-lee/kevin-lee.github.io.git",
        "git@github.com:kevin-lee/kevin-lee.github.io",
        "git@github.com:kevin-lee/kevin-lee.github.io.git",
      ).map { url =>
        (GitRemote.parseUrl(url) ==== Some(gitHubRepo("kevin-lee", "kevin-lee.github.io"))).log(s"url: $url")
      }
    )

  def testNoMatch: Result =
    Result.all(
      List(
        "https://gitlab.com/some-org/some-repo.git",
        "git@gitlab.com:some-org/some-repo.git",
        "https://github.com/some-org",
        "/some/path/some-repo.git",
        "../some-repo",
        "origin",
        "",
      ).map(url => (GitRemote.parseUrl(url) ==== None).log(s"url: '$url'"))
    )

}
