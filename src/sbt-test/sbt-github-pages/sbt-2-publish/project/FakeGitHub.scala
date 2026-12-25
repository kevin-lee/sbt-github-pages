import com.sun.net.httpserver.{HttpExchange, HttpHandler, HttpServer}

import java.io.File
import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.security.MessageDigest
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.{AtomicInteger, AtomicReference}

/** A fake GitHub API server for the scripted tests. It runs `publishToGitHubPages` end to end
  * without github.com. It records every request so the test can check what the plugin sent.
  *
  * This file must compile with Scala 2.12 (sbt 1) and Scala 3 (sbt 2).
  */
object FakeGitHub {

  final case class Recorded(method: String, path: String, body: String, responseSha: Option[String])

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

  private def respond(exchange: HttpExchange): Unit = {
    val method = exchange.getRequestMethod
    val path   = exchange.getRequestURI.getPath
    val body   = new String(exchange.getRequestBody.readAllBytes(), StandardCharsets.UTF_8)
    val n      = counter.incrementAndGet()

    val (status, responseSha, json) =
      if (method == "GET" && path.endsWith("/branches/gh-pages"))
        (200, None, s"""{"name":"gh-pages","commit":{"sha":"$headSha","url":"$someUrl"}}""")
      else if (method == "GET" && path.endsWith("/git/refs/heads/gh-pages"))
        (200, None, refJson("gh-pages", headSha))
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
      } else if (method == "PATCH" && path.endsWith("/git/refs/heads/gh-pages"))
        (200, None, refJson("gh-pages", "updated"))
      else
        (404, None, s"""{"message":"Not Found: $method $path"}""")

    requests.add(Recorded(method, path, body, responseSha))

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

}
