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
    property(
      "GitRemote.parseUrl returns the org and the repo of a git:// URL with a colon",
      testUrl("git://github.com:")
    ),
    /* #311: Recognize all common GitHub URLs { */
    property("GitRemote.parseUrl returns the org and the repo of each common GitHub URL", testCommonUrls),
    property("GitRemote.parseUrl ignores the case of the scheme and the host", testHostInAnyCase),
    property("GitRemote.parseUrl accepts any user and port", testUserAndPort),
    example("GitRemote.parseUrl keeps the case of the org and the repo", testCaseOfNames),
    example("GitRemote.parseUrl returns None for a host that only looks like github.com", testSimilarHosts),
    example("GitRemote.parseUrl returns None for a GitHub URL that is not one of a repo", testNotRepoUrl),
    /* } #311: Recognize all common GitHub URLs */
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

  /* #311: Recognize all common GitHub URLs { */

  /** The org and the repo come right after each of these. */
  private val commonPrefixes: List[String] = List(
    "https://github.com/",
    "https://some-user@github.com/",
    "https://some-user:some-token@github.com/",
    "https://github.com:443/",
    "http://github.com/",
    "git://github.com/",
    "git://github.com:9418/",
    "ssh://git@github.com/",
    "ssh://git@github.com:22/",
    "ssh://github.com/",
    "ssh://git@ssh.github.com:443/",
    "git@github.com:",
    "git@github.com:/",
    "org-1234@github.com:",
    "github.com:",
  )

  /** Checks the URL with and without `.git` and a slash at the end */
  private def expectRepo(prefix: String, org: String, repo: String): Result =
    Result.all(
      List("", ".git", "/", ".git/").map { suffix =>
        val url = s"$prefix$org/$repo$suffix"
        (GitRemote.parseUrl(url) ==== Some(gitHubRepo(org, repo))).log(s"url: $url")
      }
    )

  def testCommonUrls: Property =
    for {
      org  <- genName.log("org")
      repo <- genName.log("repo")
    } yield Result.all(commonPrefixes.map(expectRepo(_, org, repo)))

  def testHostInAnyCase: Property =
    for {
      prefix     <- Gen
                      .element1(
                        "https://github.com/",
                        "ssh://git@github.com/",
                        "ssh://git@ssh.github.com:443/",
                        "git://github.com:",
                        "git@github.com:",
                      )
                      .log("prefix")
      upperCases <- Gen.list(Gen.boolean, Range.singleton(prefix.length)).log("upperCases")
      org        <- genName.log("org")
      repo       <- genName.log("repo")
    } yield {
      val prefixInAnyCase = prefix
        .toList
        .zip(upperCases)
        .map { case (char, isUpperCase) => if (isUpperCase) char.toUpper else char }
        .mkString
      expectRepo(prefixInAnyCase, org, repo)
    }

  def testUserAndPort: Property =
    for {
      scheme <- Gen.element1("https", "http", "ssh", "git").log("scheme")
      user   <- genName.log("user")
      port   <- Gen.int(Range.linear(1, 65535)).log("port")
      org    <- genName.log("org")
      repo   <- genName.log("repo")
    } yield Result.all(
      List(
        expectRepo(s"$scheme://$user@github.com:${port.toString}/", org, repo),
        expectRepo(s"$user@github.com:", org, repo),
      )
    )

  def testCaseOfNames: Result =
    Result.all(
      List("https://GitHub.com/", "ssh://git@GITHUB.COM/", "git@GitHub.com:").map(expectRepo(_, "Kevin-Lee", "My.Repo"))
    )

  def testSimilarHosts: Result =
    Result.all(
      List(
        "https://githubXcom/some-org/some-repo",
        "git://githubXcom:some-org/some-repo",
        "git@githubXcom:some-org/some-repo",
        "ssh://git@sshXgithub.com/some-org/some-repo",
        "https://my-github.com/some-org/some-repo",
        "https://github.com.example.com/some-org/some-repo",
        "https://github.com@example.com/some-org/some-repo",
        "https://example.com/github.com/some-org/some-repo",
        "git@my-github.com:some-org/some-repo",
        "git@github.com.example.com:some-org/some-repo",
        "https://gist.github.com/some-org/some-repo",
      ).map(url => (GitRemote.parseUrl(url) ==== None).log(s"url: '$url'"))
    )

  def testNotRepoUrl: Result =
    Result.all(
      List(
        "https://github.com",
        "https://github.com/",
        "https://github.com/some-org/",
        "https://github.com//some-repo",
        "https://github.com/some-org/some-repo/tree/main",
        "ssh://git@github.com:22/some-org",
        "git@github.com:some-repo",
        "git@github.com:some-org/some-repo/more",
        "ftp://github.com/some-org/some-repo",
        "github.com/some-org/some-repo",
      ).map(url => (GitRemote.parseUrl(url) ==== None).log(s"url: '$url'"))
    )

  /* } #311: Recognize all common GitHub URLs */

}
