import com.sun.net.httpserver.{HttpExchange, HttpHandler, HttpServer}

import java.io.File
import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.security.MessageDigest
import java.util.{Base64, Locale}
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.{AtomicInteger, AtomicReference}

/** A fake GitHub API server for the scripted tests. It runs `publishToGitHubPages` end to end
  * without github.com. It records every request so the test can check what the plugin sent.
  *
  * This file must compile with Scala 2.12 (sbt 1) and Scala 3 (sbt 2).
  */
object FakeGitHub {

  /** @param headers the request headers with the names in lower case */
  final case class Recorded(
    method: String,
    path: String,
    headers: Map[String, String],
    body: String,
    responseSha: Option[String],
  )

  final case class TreeRequest(baseTree: Option[String], paths: List[String], bodyBytes: Int, responseSha: String)

  val headSha: String = "head-commit-sha"

  private val requests = new ConcurrentLinkedQueue[Recorded]()
  private val counter  = new AtomicInteger(0)

  /* The files of the GitHub Pages branch before publishing: (path, blob SHA) */
  private val branchFiles = new AtomicReference[List[(String, String)]](List.empty[(String, String)])

  /* What happens to the next "Create a tree" requests, in this order */
  private val faults = new ConcurrentLinkedQueue[String]()

  def setFaults(): Unit = List("drop", "limit", "stall", "none", "cut").foreach(fault => faults.add(fault))

  def setRateLimit(): Unit = {
    val _ = faults.add("limit")
  }

  def checkFaultsUsed(): List[String] =
    if (faults.isEmpty) List.empty[String] else List(s"The faults $faults were not used")

  lazy val server: HttpServer = {
    val s = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0)
    s.createContext(
      "/",
      new HttpHandler {
        override def handle(exchange: HttpExchange): Unit = FakeGitHub.handle(exchange)
      },
    )
    s.start()
    s
  }

  def baseUrl: String = s"http://127.0.0.1:${server.getAddress.getPort}/"

  def reset(): Unit = requests.clear()

  def stop(): Unit = server.stop(0)

  private def gitBlobSha(content: Array[Byte]): String = {
    val sha1 = MessageDigest.getInstance("SHA-1")
    sha1.update(s"blob ${content.length}\u0000".getBytes(StandardCharsets.UTF_8))
    sha1.digest(content).map(b => "%02x".format(b)).mkString
  }

  private def siteFiles(siteDir: File): List[(String, String)] =
    sitePaths(siteDir).toList.sorted.map { path =>
      path -> gitBlobSha(Files.readAllBytes(siteDir.toPath.resolve(path)))
    }

  /** Makes the GitHub Pages branch have the same files as the site. */
  def setBranchFilesFromSite(siteDir: File): Unit = branchFiles.set(siteFiles(siteDir))

  private def branchTreeJson: String =
    branchFiles
      .get()
      .map { case (path, sha) => s"""{"path":"$path","mode":"100644","type":"blob","sha":"$sha","url":"$someUrl"}""" }
      .mkString(s"""{"sha":"$headSha","url":"$someUrl","tree":[""", ",", """],"truncated":false}""")

  def recorded: List[Recorded] = requests.toArray(new Array[Recorded](0)).toList

  private val someUrl = "http://127.0.0.1/some-url"

  /* The branches that exist on the server */
  private val branches = List("gh-pages", "docs")

  /** The branch at the end of the path, after the prefix, if the branch exists */
  private def branchIn(path: String, prefix: String): Option[String] =
    branches.find(branch => path.endsWith(s"$prefix/$branch"))

  private def refJson(branch: String, sha: String): String =
    s"""{"ref":"refs/heads/$branch","node_id":"node-id","url":"$someUrl","object":{"type":"commit","sha":"$sha","url":"$someUrl"}}"""

  private val authorJson = """{"date":"2026-12-05T00:00:00Z","name":"test","email":"test@test.test"}"""

  private def handle(exchange: HttpExchange): Unit = {
    val isTreeRequest =
      exchange.getRequestMethod == "POST" && exchange.getRequestURI.getPath.endsWith("/git/trees")
    (if (isTreeRequest) Option(faults.poll()) else None) match {
      case Some("drop")  =>
        exchange.close()
      case Some("limit") =>
        val bytes = """{"message":"You have exceeded a secondary rate limit."}""".getBytes(StandardCharsets.UTF_8)
        exchange.getRequestBody.readAllBytes()
        exchange.getResponseHeaders.add("Content-Type", "application/json")
        exchange.getResponseHeaders.add("Retry-After", "1")
        exchange.sendResponseHeaders(429, bytes.length.toLong)
        exchange.getResponseBody.write(bytes)
        exchange.close()
      case Some("cut")   =>
        /* The connection is lost in the middle of the response. */
        exchange.getRequestBody.readAllBytes()
        exchange.getResponseHeaders.add("Content-Type", "application/json")
        exchange.sendResponseHeaders(201, 1000L)
        exchange.getResponseBody.write("{".getBytes(StandardCharsets.UTF_8))
        exchange.getResponseBody.flush()
        exchange.close()
      case Some("stall") =>
        /* Longer than the gitHubPagesPublishRequestTimeout of the test */
        Thread.sleep(4000)
        exchange.close()
      case Some(_) | None =>
        respond(exchange)
    }
  }

  private def requestHeaders(exchange: HttpExchange): Map[String, String] = {
    val headers = exchange.getRequestHeaders
    headers
      .keySet
      .toArray(new Array[String](0))
      .toList
      .map(name => name.toLowerCase(Locale.ENGLISH) -> String.join(", ", headers.get(name)))
      .toMap
  }

  private def respond(exchange: HttpExchange): Unit = {
    val method = exchange.getRequestMethod
    val path   = exchange.getRequestURI.getPath
    val body   = new String(exchange.getRequestBody.readAllBytes(), StandardCharsets.UTF_8)
    val n      = counter.incrementAndGet()

    val branch    = branchIn(path, "/branches")
    val refBranch = branchIn(path, "/git/refs/heads")

    val (status, responseSha, json) =
      if (method == "GET" && branch.nonEmpty)
        (200, None, s"""{"name":"${branch.mkString}","commit":{"sha":"$headSha","url":"$someUrl"}}""")
      else if (method == "GET" && refBranch.nonEmpty)
        (200, None, refJson(refBranch.mkString, headSha))
      else if (method == "GET" && path.endsWith(s"/git/trees/$headSha"))
        (200, None, branchTreeJson)
      else if (method == "POST" && path.endsWith("/git/blobs")) {
        val sha = s"blob-sha-$n"
        (201, Some(sha), s"""{"sha":"$sha","url":"$someUrl"}""")
      } else if (method == "POST" && path.endsWith("/git/trees")) {
        val sha = s"tree-sha-$n"
        (201, Some(sha), s"""{"sha":"$sha","url":"$someUrl","tree":[]}""")
      } else if (method == "POST" && path.endsWith("/git/commits")) {
        val sha = s"commit-sha-$n"
        (
          201,
          Some(sha),
          s"""{"sha":"$sha","url":"$someUrl","author":$authorJson,"committer":$authorJson,"message":"m",""" +
            s""""tree":{"sha":"x","url":"$someUrl"},"parents":[]}""",
        )
      } else if (method == "PATCH" && refBranch.nonEmpty)
        (200, None, refJson(refBranch.mkString, "updated"))
      else
        (404, None, s"""{"message":"Not Found: $method $path"}""")

    requests.add(Recorded(method, path, requestHeaders(exchange), body, responseSha))

    val bytes = json.getBytes(StandardCharsets.UTF_8)
    exchange.getResponseHeaders.add("Content-Type", "application/json")
    exchange.sendResponseHeaders(status, bytes.length.toLong)
    exchange.getResponseBody.write(bytes)
    exchange.close()
  }

  private def parseJson(body: String): io.circe.Json =
    io.circe.parser.parse(body).fold(err => sys.error(s"Invalid JSON: $err - $body"), identity)

  def treeRequests: List[TreeRequest] =
    recorded
      .filter(r => r.method == "POST" && r.path.endsWith("/git/trees"))
      .map { r =>
        val cursor   = parseJson(r.body).hcursor
        val baseTree = cursor.downField("base_tree").as[Option[String]].fold(err => sys.error(err.toString), identity)
        val paths    = cursor
          .downField("tree")
          .as[List[io.circe.Json]]
          .fold(err => sys.error(err.toString), identity)
          .map(_.hcursor.downField("path").as[String].fold(err => sys.error(err.toString), identity))
        TreeRequest(baseTree, paths, r.body.getBytes(StandardCharsets.UTF_8).length, r.responseSha.getOrElse(""))
      }

  def commitTreeShas: List[String] =
    recorded
      .filter(r => r.method == "POST" && r.path.endsWith("/git/commits"))
      .map(r => parseJson(r.body).hcursor.downField("tree").as[String].fold(err => sys.error(err.toString), identity))

  def headUpdateCount: Int = recorded.count(r => r.method == "PATCH" && r.path.endsWith("/git/refs/heads/gh-pages"))

  def sitePaths(siteDir: File): Set[String] = {
    val base = siteDir.toPath
    val stream = Files.walk(base)
    try
      stream
        .toArray
        .toList
        .collect { case p: java.nio.file.Path => p }
        .filter(p => Files.isRegularFile(p))
        .map(p => base.relativize(p).toString.replace(File.separatorChar, '/'))
        .toSet
    finally stream.close()
  }

  /** Checks one `publishToGitHubPages` run when the branch already has all the files of the site. */
  def checkNothingUploaded(siteDir: File): List[String] = {
    val blobRequestCount = recorded.count(r => r.method == "POST" && r.path.endsWith("/git/blobs"))
    val sentFiles        = recorded
      .filter(r => r.method == "POST" && r.path.endsWith("/git/trees"))
      .flatMap(r =>
        parseJson(r.body)
          .hcursor
          .downField("tree")
          .as[List[io.circe.Json]]
          .fold(err => sys.error(err.toString), identity)
      )
      .map { entry =>
        val cursor = entry.hcursor
        cursor.downField("path").as[String].getOrElse("") -> cursor.downField("sha").as[String].getOrElse("no sha")
      }
    List(
      if (blobRequestCount != 0) Some(s"Expected no blob upload but got $blobRequestCount") else None,
      if (sentFiles.sorted != siteFiles(siteDir).sorted)
        Some(s"The tree must have the SHA of every file ${siteFiles(siteDir)} but got $sentFiles")
      else None,
      if (headUpdateCount != 1) Some(s"Expected 1 update of the branch head but got $headUpdateCount") else None,
    ).flatten
  }

  /** Checks the requests of one `publishToGitHubPages` run and returns the failures. */
  def checkPublish(
    siteDir: File,
    expectedMaxEntries: Int,
    expectedMaxBytes: Int,
    expectedTreeRequestCount: Option[Int],
  ): List[String] = {
    val trees         = treeRequests
    val expectedPaths = sitePaths(siteDir)
    val sentPaths     = trees.flatMap(_.paths)

    val chainFailures = trees.zipWithIndex.collect {
      case (tree, 0) if tree.baseTree.isDefined =>
        s"The first tree request must have no base_tree but got ${tree.baseTree}"
      case (tree, i) if i > 0 && tree.baseTree != Some(trees(i - 1).responseSha) =>
        s"Tree request ${i + 1} must use ${trees(i - 1).responseSha} as base_tree but got ${tree.baseTree}"
    }

    val sizeFailures = trees.zipWithIndex.collect {
      case (tree, i) if tree.paths.length > expectedMaxEntries =>
        s"Tree request ${i + 1} has ${tree.paths.length} entries, more than $expectedMaxEntries"
      case (tree, i) if tree.paths.length > 1 && tree.bodyBytes > expectedMaxBytes =>
        s"Tree request ${i + 1} has a ${tree.bodyBytes}-byte body, more than $expectedMaxBytes"
    }

    val countFailures = expectedTreeRequestCount.toList.collect {
      case expected if trees.length != expected => s"Expected $expected tree requests but got ${trees.length}"
    }

    val otherFailures = List(
      if (trees.length < 2) Some(s"Expected the tree in more than 1 request but got ${trees.length}") else None,
      if (sentPaths.sorted != expectedPaths.toList.sorted)
        Some(s"The tree entries ${sentPaths.sorted} do not match the site files ${expectedPaths.toList.sorted}")
      else None,
      if (commitTreeShas != trees.lastOption.map(_.responseSha).toList)
        Some(s"The commit must use the last tree ${trees.lastOption.map(_.responseSha)} but got $commitTreeShas")
      else None,
      if (headUpdateCount != 1) Some(s"Expected 1 update of the branch head but got $headUpdateCount") else None,
    ).flatten

    val notFound = recorded
      .filterNot(r =>
        r.path.endsWith("/branches/gh-pages") || r.path.endsWith("/git/refs/heads/gh-pages") ||
          r.path.endsWith(s"/git/trees/$headSha") || r.path.endsWith("/git/blobs") || r.path.endsWith("/git/trees") || r.path.endsWith("/git/commits")
      )
      .map(r => s"Unexpected request: ${r.method} ${r.path}")

    chainFailures ++ sizeFailures ++ countFailures ++ otherFailures ++ notFound
  }

  private def requestNames(requests: List[Recorded]): List[String] = requests.map(r => s"${r.method} ${r.path}")

  /** Checks that every recorded request has the token in the `Authorization` header.
    * The failure does not show the value that the server got, because it could be a real token.
    */
  def checkToken(expectedToken: String): List[String] =
    if (recorded.isEmpty) List("Expected requests with the token but the server got no request")
    else
      recorded.flatMap { r =>
        r.headers.get("authorization") match {
          case Some(value) if value.split(" ").toList.drop(1) == List(expectedToken) => None
          case Some(_) =>
            Some(s"${r.method} ${r.path}: expected the token of the test in the Authorization header but got another value")
          case None =>
            Some(s"${r.method} ${r.path}: expected the token of the test but got no Authorization header")
        }
      }

  /** Checks that every recorded request has the given header. */
  def checkHeader(name: String, expected: String): List[String] =
    if (recorded.isEmpty) List(s"Expected requests with the header $name but the server got no request")
    else
      recorded.flatMap { r =>
        val actual = r.headers.get(name.toLowerCase(Locale.ENGLISH))
        if (actual == Some(expected)) None
        else Some(s"${r.method} ${r.path}: expected the header $name with [$expected] but got $actual")
      }

  def checkCommitMessage(expected: String): List[String] = {
    val messages = recorded
      .filter(r => r.method == "POST" && r.path.endsWith("/git/commits"))
      .map(r => parseJson(r.body).hcursor.downField("message").as[String].fold(err => sys.error(err.toString), identity))
    if (messages == List(expected)) List.empty[String]
    else List(s"Expected 1 commit with the message [$expected] but got ${messages.mkString("[", "], [", "]")}")
  }

  /** Checks that the server got exactly one update of a branch head, and that it was this branch. */
  def checkUpdatedBranch(expected: String): List[String] = {
    val updated = recorded.filter(_.method == "PATCH").map(_.path)
    if (updated.size == 1 && updated.forall(_.endsWith(s"/git/refs/heads/$expected"))) List.empty[String]
    else List(s"Expected 1 update of the branch $expected but got ${updated.mkString("[", ", ", "]")}")
  }

  def checkForcePush(expected: Boolean): List[String] = {
    val forces = recorded
      .filter(r => r.method == "PATCH" && r.path.endsWith("/git/refs/heads/gh-pages"))
      .map(r => parseJson(r.body).hcursor.downField("force").as[Boolean].fold(err => sys.error(err.toString), identity))
    if (forces == List(expected)) List.empty[String]
    else List(s"Expected 1 update of the branch head with force = $expected but got $forces")
  }

  /** Checks that the tree requests have these files and no other file. */
  def checkPublishedPaths(expected: Set[String]): List[String] = {
    val sent = treeRequests.flatMap(_.paths)
    List(
      (expected.toList.sorted.filterNot(path => sent.contains(path)), "Expected in the tree but not sent"),
      (sent.sorted.filterNot(path => expected.contains(path)), "Not expected in the tree but sent"),
      (sent.diff(sent.distinct).sorted, "Sent more than once"),
    ).collect { case (paths, message) if paths.nonEmpty => s"$message: ${paths.mkString(", ")}" }
  }

  /** The SHA in the response and the decoded content of each blob upload */
  private def uploadedBlobs: Map[String, List[Byte]] =
    recorded
      .filter(r => r.method == "POST" && r.path.endsWith("/git/blobs"))
      .map { r =>
        val content =
          parseJson(r.body).hcursor.downField("content").as[String].fold(err => sys.error(err.toString), identity)
        r.responseSha.getOrElse("") -> Base64.getDecoder.decode(content).toList
      }
      .toMap

  /** Checks that the published files are the expected ones and have the same bytes as the files of the site.
    *
    * @param expectedPaths the paths of all the files that the plugin must publish
    * @param expectedUploads the only files that the plugin must upload as blobs. It must send the other files as text,
    *                        or as the SHA of a file that the branch has already.
    */
  def checkPublishedBytes(siteDir: File, expectedPaths: Set[String], expectedUploads: Set[String]): List[String] = {
    val blobs   = uploadedBlobs
    val entries = recorded
      .filter(r => r.method == "POST" && r.path.endsWith("/git/trees"))
      .flatMap(r =>
        parseJson(r.body)
          .hcursor
          .downField("tree")
          .as[List[io.circe.Json]]
          .fold(err => sys.error(err.toString), identity)
      )
      .map { entry =>
        val cursor = entry.hcursor
        val path   = cursor.downField("path").as[String].fold(err => sys.error(err.toString), identity)
        (path, cursor.downField("content").as[String].toOption, cursor.downField("sha").as[String].toOption)
      }

    val byteFailures = entries.flatMap {
      case (path, content, sha) =>
        val expected = Files.readAllBytes(siteDir.toPath.resolve(path))
        val actual   = content.map(_.getBytes(StandardCharsets.UTF_8).toList).orElse(sha.flatMap(blobs.get))
        actual match {
          case Some(bytes) if bytes == expected.toList => None
          case Some(bytes) =>
            Some(s"$path: expected the bytes ${hex(expected.toList)} but got ${hex(bytes)}")
          case None if sha == Some(gitBlobSha(expected)) => None
          case None => Some(s"$path: expected the content or the SHA of the file but got the SHA $sha")
        }
    }

    val uploads        = entries.collect { case (path, _, Some(sha)) if blobs.contains(sha) => path }
    val uploadFailures =
      if (uploads.sorted == expectedUploads.toList.sorted) List.empty[String]
      else List(s"Expected blob uploads of ${expectedUploads.toList.sorted} but got ${uploads.sorted}")

    checkPublishedPaths(expectedPaths) ++ byteFailures ++ uploadFailures
  }

  private def hex(bytes: List[Byte]): String = bytes.map(b => "%02x".format(b)).mkString(" ")

  /** Checks one `publishToGitHubPages` run that must fail before it changes anything on GitHub.
    *
    * @param error the error message of the task, or `None` if the task did not fail
    * @param expectedTexts the texts that the error message must have
    * @param expectedRequests all the requests that the server must get. For example, "GET /repos/org/repo/branches/name"
    */
  def checkFailure(
    error: Option[String],
    expectedTexts: List[String],
    expectedRequests: List[String],
  ): List[String] = {
    val messageFailures = error match {
      case None =>
        List(s"Expected publishToGitHubPages to fail with ${expectedTexts.mkString("[", "], [", "]")} but it succeeded")
      case Some(message) =>
        expectedTexts
          .filterNot(text => message.contains(text))
          .map(text => s"Expected an error message with [$text] but got [$message]")
    }

    val sent            = requestNames(recorded)
    val requestFailures =
      if (sent == expectedRequests) List.empty[String]
      else
        List(
          s"Expected ${expectedRequests.mkString("the requests [", ", ", "]")} but the server got ${sent.mkString("[", ", ", "]")}"
        )

    messageFailures ++ requestFailures
  }

}
