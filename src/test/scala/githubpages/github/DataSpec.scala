package githubpages.github

import github4s.GithubConfig
import github4s.domain.TreeResult
import githubpages.GitHubPagesPluginSpec
import hedgehog.*
import hedgehog.runner.*

import java.io.File
import java.util.Locale

/** @author Kevin Lee
  * @since 2026-07-10
  */
object DataSpec extends Properties {

  override def tests: List[Test] = List(
    example("Data.IsText is true for an accepted extension and a short enough file", testIsTextTrue),
    example("Data.IsText is false when the extension is not accepted", testIsTextUnacceptedExtension),
    example("Data.IsText is false when the file is longer than maxLength", testIsTextTooLong),
    example("Data.IsText ignores the case of the file extension", testIsTextCaseInsensitive),
    example("Data.IsText is true only when the file name ends with the extension", testIsTextOnlyAtTheEnd),
    /* #319: Ignore the case of the extensions in gitHubPagesAcceptedTextExtensions { */
    example(
      "Data.IsText accepts a file when its extension in the setting has upper-case letters",
      testUpperCaseExtension
    ),
    property("Data.IsText accepts a file when the extensions differ only in case", testExtensionsDifferentInCase),
    example("Data.IsText does not depend on the language of the machine", testIsTextInTurkish),
    /* } #319: Ignore the case of the extensions in gitHubPagesAcceptedTextExtensions */
    /* #329: Accept a file of exactly gitHubPagesAcceptedTextMaxLength bytes as text { */
    property("Data.IsText accepts a file only when it is not longer than maxLength", testIsTextMaxLength),
    example("Data.IsText.toString says that the length must not be greater than maxLength", testIsTextToString),
    /* } #329: Accept a file of exactly gitHubPagesAcceptedTextMaxLength bytes as text */
    example("Data.TreeResultSha.fromTreeResult takes the sha of the TreeResult", testTreeResultSha),
    example("Data.GitHubApiConfig.toGithubConfig(default) is GithubConfig.default", testToGithubConfigDefault),
    example("Data.GitHubApiConfig.toGithubConfig(custom) keeps the custom values", testToGithubConfigCustom),
    example("Data.GitHubRepoWithAuth.AccessToken hides the token in toString", testAccessTokenIsProtected),
  )

  private def blobConfig: Data.BlobConfig = Data.BlobConfig(Set(".md", ".html"), 10)

  def testIsTextTrue: Result =
    Result.assert(Data.IsText(blobConfig)(new File("README.md"), Array.fill[Byte](9)(0)))

  def testIsTextUnacceptedExtension: Result =
    Result.assert(!Data.IsText(blobConfig)(new File("logo.png"), Array.fill[Byte](9)(0)))

  def testIsTextTooLong: Result =
    Result.assert(!Data.IsText(blobConfig)(new File("README.md"), Array.fill[Byte](11)(0)))

  def testIsTextCaseInsensitive: Result =
    Result.assert(Data.IsText(blobConfig)(new File("INDEX.HTML"), Array.fill[Byte](1)(0)))

  private def acceptedNames(acceptedExtensions: Set[String])(names: List[String]): List[String] = {
    val isText = Data.IsText(Data.BlobConfig(acceptedExtensions, 10))
    names.filter(name => isText(new File(name), Array.fill[Byte](1)(0)))
  }

  def testIsTextOnlyAtTheEnd: Result =
    acceptedNames(Set(".html"))(
      List("index.html", ".html", "html", "a", "index.html.png", "index.htm", "index.html5", "indexhtml")
    ) ==== List("index.html", ".html")

  /* #319: Ignore the case of the extensions in gitHubPagesAcceptedTextExtensions { */

  def testUpperCaseExtension: Result =
    acceptedNames(Set(".HTML", ".Md"))(
      List("index.html", "index.HTML", "index.Html", "README.md", "README.MD", "logo.png", "HTML")
    ) ==== List("index.html", "index.HTML", "index.Html", "README.md", "README.MD")

  def testExtensionsDifferentInCase: Property =
    for {
      name              <- Gen.string(Gen.alphaNum, Range.linear(0, 10)).log("name")
      extension         <- Gen.string(Gen.alphaNum, Range.linear(1, 10)).log("extension")
      acceptedExtension <- GitHubPagesPluginSpec.genInAnyCase(extension).log("acceptedExtension")
      fileExtension     <- GitHubPagesPluginSpec.genInAnyCase(extension).log("fileExtension")
    } yield acceptedNames(Set(s".$acceptedExtension"))(
      List(s"$name.$fileExtension", s"$name.$fileExtension-")
    ) ==== List(s"$name.$fileExtension")

  /** In Turkish, the lower case of `I` is `ı` and the upper case of `i` is `İ`. */
  def testIsTextInTurkish: Result = {
    val names         = List("INDEX.MKI", "index.mki")
    val defaultLocale = Locale.getDefault
    Locale.setDefault(Locale.forLanguageTag("tr-TR"))
    try
      Result.all(
        List(".mki", ".MKI")
          .map(extension => (acceptedNames(Set(extension))(names) ==== names).log(s"extension: $extension"))
      )
    finally Locale.setDefault(defaultLocale)
  }

  /* } #319: Ignore the case of the extensions in gitHubPagesAcceptedTextExtensions */

  /* #329: Accept a file of exactly gitHubPagesAcceptedTextMaxLength bytes as text { */

  def testIsTextMaxLength: Property =
    for {
      maxLength <- Gen.int(Range.linear(0, 1000)).log("maxLength")
    } yield {
      val isText = Data.IsText(Data.BlobConfig(Set(".md"), maxLength))
      List(maxLength, maxLength + 1)
        .map(length => isText(new File("README.md"), Array.fill[Byte](length)(0))) ==== List(true, false)
    }

  @SuppressWarnings(Array("org.wartremover.warts.ToString"))
  def testIsTextToString: Result = {
    val description = Data.IsText(blobConfig).toString
    Result
      .assert(description.contains("the byte length (Array[Byte].length) of the file is not greater than 10"))
      .log(s"description: $description")
  }

  /* } #329: Accept a file of exactly gitHubPagesAcceptedTextMaxLength bytes as text */

  def testTreeResultSha: Result =
    Data.TreeResultSha.fromTreeResult(TreeResult("some-sha", "some-url", List.empty, None)) ====
      Data.TreeResultSha("some-sha")

  def testToGithubConfigDefault: Result =
    Data.GitHubApiConfig.toGithubConfig(Data.GitHubApiConfig.default) ==== GithubConfig.default

  def testToGithubConfigCustom: Result = {
    val gitHubApiConfig = Data.GitHubApiConfig(
      baseUrl = Data.GitHubApiConfig.BaseUrl("https://github.example.com/api/v3/"),
      authorizeUrl = Data.GitHubApiConfig.AuthorizeUrl("https://github.example.com/login/oauth/authorize"),
      accessTokenUrl = Data.GitHubApiConfig.AccessTokenUrl("https://github.example.com/login/oauth/access_token"),
      headers = Data.GitHubApiConfig.Headers(Map("user-agent" -> "sbt-github-pages")),
    )
    Data.GitHubApiConfig.toGithubConfig(gitHubApiConfig) ====
      GithubConfig(
        baseUrl = "https://github.example.com/api/v3/",
        authorizeUrl = "https://github.example.com/login/oauth/authorize",
        accessTokenUrl = "https://github.example.com/login/oauth/access_token",
        headers = Map("user-agent" -> "sbt-github-pages"),
      )
  }

  @SuppressWarnings(Array("org.wartremover.warts.ToString"))
  def testAccessTokenIsProtected: Result = {
    val accessToken = Data.GitHubRepoWithAuth.AccessToken("super-secret-token")
    Result
      .assert(!accessToken.toString.contains("super-secret-token"))
      .and(accessToken.toString ==== "*** Protected ***")
  }

}
