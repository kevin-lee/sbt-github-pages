package filef

import cats.effect.IO
import cats.effect.unsafe.implicits.global
import cats.syntax.all.*
import effectie.instances.ce3.fx.ioFx
import hedgehog.*
import hedgehog.runner.*
// `import hedgehog.*` brings `hedgehog.sbt` into scope, which shadows the root `sbt` package.
import _root_.sbt.io.IO as SbtIo

import java.io.File
import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Paths}
import java.nio.file.attribute.PosixFilePermissions

/** @author Kevin Lee
  * @since 2026-07-10
  */
object FileFSpec extends Properties {

  override def tests: List[Test] = List(
    example("FileF.relativePathOf returns the path of a file relative to the baseDir", testRelativePathOf),
    example("FileF.relativePathOf fails with NotInBaseDir when the file is outside the baseDir", testNotInBaseDir),
    example("FileF.relativePathOf fails with NotDirectory when the baseDir is not a directory", testNotDirectory),
    example("FileF.getAllFiles returns every file in the given dirs and no dir", testGetAllFiles),
    example("FileF.getFiles honours the given fileFilter", testGetFiles),
    example("FileF.getAllDirsRecursively returns the root dir and every sub dir", testGetAllDirsRecursively),
    example("FileF.getAllDirsRecursively honours the given dirFilter", testGetAllDirsRecursivelyWithFilter),
    property("FileF.readBytesFromFile reads back exactly the bytes written", testReadBytesFromFile),
    /* #303: Check the edge cases { */
    example(
      "FileF.getAllDirsRecursively fails with LinkToContainingDir when a symbolic link points to a parent dir",
      testGetAllDirsRecursivelyWithLinkToParent,
    ),
    example(
      "FileF.getAllDirsRecursively fails with Unknown when the dirFilter raises an exception",
      testGetAllDirsRecursivelyFilterFails,
    ),
    example(
      "FileF.getAllDirsRecursively returns no dir when the root dir does not exist",
      testGetAllDirsRecursivelyNoRootDir,
    ),
    example(
      "FileF.relativePathOf returns the path without the first / when the baseDir is /",
      testRelativePathOfFileSystemRoot,
    ),
    example("FileF.readBytesFromFile fails with FileNotFound when the file does not exist", testReadMissingFile),
    example("FileF.readBytesFromFile returns no bytes for an empty file", testReadEmptyFile),
    /* } #303: Check the edge cases */
    /* #312: Name the folder that cannot be read { */
    example("FileF.getFiles returns the files in the order of the given dirs", testGetFilesInOrderOfDirs),
    example("FileF.getFiles returns no file when no dir is given", testGetFilesNoDirs),
    example(
      "FileF.getAllDirsRecursively does not read a dir that the dirFilter rejects",
      testGetAllDirsRecursivelyRejectedUnreadableDir,
    ),
    example(
      "FileF.getAllDirsRecursively fails with DirNotReadable when the root dir cannot be read",
      testGetAllDirsRecursivelyUnreadableRootDir,
    ),
    example(
      "FileF.getAllDirsRecursively fails with DirNotReadable when a sub dir cannot be read",
      testGetAllDirsRecursivelyUnreadableSubDir,
    ),
    example("FileF.getFiles fails with DirNotReadable when a dir cannot be read", testGetFilesUnreadableDir),
    example("FileF.getAllFiles fails with DirNotReadable when a dir cannot be read", testGetAllFilesUnreadableDir),
    example("FileF.getFiles fails with NotDirectory when a dir does not exist", testGetFilesMissingDir),
    example("FileF.getFiles fails with NotDirectory when a dir is a file", testGetFilesNotDirectory),
    example("FileF.getFiles fails with Unknown when the fileFilter raises an exception", testGetFilesFilterFails),
    /* } #312: Name the folder that cannot be read */
    /* #317: Do not apply the dirFilter to the root dir { */
    example(
      "FileF.getAllDirsRecursively returns the root dir when the dirFilter rejects every dir",
      testGetAllDirsRecursivelyRejectedRootDir,
    ),
    example(
      "FileF.getAllDirsRecursively applies the dirFilter to a sub dir with the same name as the root dir",
      testGetAllDirsRecursivelySubDirNamedAsRootDir,
    ),
    example(
      "FileF.getAllDirsRecursively does not call the dirFilter for a file",
      testGetAllDirsRecursivelyFilterOnlyDirs
    ),
    /* } #317: Do not apply the dirFilter to the root dir */
    /* #325: Fail when access to a file or a folder is denied { */
    example("FileF.getFiles ignores a broken link, a link loop and a named pipe", testGetFilesIgnoresOtherPaths),
    example("FileF.getAllDirsRecursively ignores a named pipe", testGetAllDirsRecursivelyIgnoresNamedPipe),
    example(
      "FileF.getAllDirsRecursively accepts an empty dir that cannot be entered",
      testGetAllDirsRecursivelyEmptyDirNotEnterable,
    ),
    example(
      "FileF.getAllDirsRecursively does not check a dir that the dirFilter rejects and that cannot be entered",
      testGetAllDirsRecursivelyRejectedDirNotEnterable,
    ),
    example("FileF.getFiles fails with AccessDenied when a dir cannot be entered", testGetFilesDirNotEnterable),
    example("FileF.getAllFiles fails with AccessDenied when a dir cannot be entered", testGetAllFilesDirNotEnterable),
    example(
      "FileF.getAllDirsRecursively fails with AccessDenied when the root dir cannot be entered",
      testGetAllDirsRecursivelyRootDirNotEnterable,
    ),
    example(
      "FileF.getAllDirsRecursively fails with AccessDenied when a sub dir cannot be entered",
      testGetAllDirsRecursivelySubDirNotEnterable,
    ),
    example(
      "FileF.getFiles fails with AccessDenied for a link to a file in a dir that cannot be entered",
      testGetFilesLinkIntoDirNotEnterable,
    ),
    /* } #325: Fail when access to a file or a folder is denied */
    /* #332: Fail when there is a broken link or a link loop { */
    example(
      "FileF.getAllDirsRecursively fails with BrokenLink for a broken link, a link loop and a link through a file",
      testGetAllDirsRecursivelyBrokenLink,
    ),
    example(
      "FileF.getAllDirsRecursively fails with BrokenLink for a broken link in a sub dir",
      testGetAllDirsRecursivelyBrokenLinkInSubDir,
    ),
    example(
      "FileF.getAllDirsRecursively ignores a broken link and a link loop that the dirFilter rejects",
      testGetAllDirsRecursivelyRejectedBrokenLinks,
    ),
    example(
      "FileF.getAllDirsRecursively does not check the links in a dir that the dirFilter rejects",
      testGetAllDirsRecursivelyBrokenLinkInRejectedDir,
    ),
    example(
      "FileF.getAllDirsRecursively accepts a link to a file, a dir and a device",
      testGetAllDirsRecursivelyWorkingLinks,
    ),
    /* } #332: Fail when there is a broken link or a link loop */
    /* #335: Publish a link under its own name { */
    example("FileF.relativePathOf returns the path of a link, not the one of its target", testRelativePathOfLink),
    example("FileF.relativePathOf accepts a baseDir that is a link", testRelativePathOfBaseDirLink),
    example(
      "FileF.relativePathOf fails with LinkOutsideBaseDir for a link to a target outside the baseDir",
      testRelativePathOfLinkOutside,
    ),
    example(
      "FileF.relativePathOf fails with NotInBaseDir for a path that leaves the baseDir with .. or only starts like it",
      testRelativePathOfSimilarPaths,
    ),
    example(
      "FileF.getAllDirsRecursively returns a dir and each link to it",
      testGetAllDirsRecursivelyLinkToSiblingDir,
    ),
    example(
      "FileF.getAllDirsRecursively returns a link to a dir in a dir that the dirFilter rejects",
      testGetAllDirsRecursivelyLinkIntoRejectedDir,
    ),
    example("FileF.getAllDirsRecursively accepts a root dir that is a link", testGetAllDirsRecursivelyRootDirLink),
    example(
      "FileF.getAllDirsRecursively fails with LinkOutsideBaseDir for a link to a file or a dir outside the root dir",
      testGetAllDirsRecursivelyLinkOutside,
    ),
    example(
      "FileF.getAllDirsRecursively fails with LinkToContainingDir for links that never end",
      testGetAllDirsRecursivelyEndlessLinks,
    ),
    example(
      "FileF.getAllDirsRecursively ignores a link to a dir outside the root dir or to a parent dir that the dirFilter rejects",
      testGetAllDirsRecursivelyRejectedLinks,
    ),
    /* } #335: Publish a link under its own name */
  )

  private def canonicalPaths(files: Vector[File]): Set[String] = files.map(_.getCanonicalPath).toSet

  def testRelativePathOf: Result =
    SbtIo.withTemporaryDirectory { baseDir =>
      val subDir = new File(baseDir, "sub")
      SbtIo.createDirectory(subDir)
      val file   = new File(subDir, "some-file.txt")
      SbtIo.write(file, "content")

      FileF.relativePathOf[IO](baseDir, file).unsafeRunSync() ====
        Right(s"sub${File.separator}some-file.txt")
    }

  def testNotInBaseDir: Result =
    SbtIo.withTemporaryDirectory { baseDir =>
      SbtIo.withTemporaryDirectory { otherDir =>
        val file = new File(otherDir, "some-file.txt")
        SbtIo.write(file, "content")

        FileF.relativePathOf[IO](baseDir, file).unsafeRunSync().matchPattern {
          case Left(FileError.NotInBaseDir(_, _)) =>
        }
      }
    }

  def testNotDirectory: Result =
    SbtIo.withTemporaryDirectory { dir =>
      val notADir = new File(dir, "not-a-dir.txt")
      SbtIo.write(notADir, "content")

      FileF.relativePathOf[IO](notADir, notADir).unsafeRunSync().matchPattern {
        case Left(FileError.NotDirectory(_)) =>
      }
    }

  def testGetAllFiles: Result =
    SbtIo.withTemporaryDirectory { dir =>
      val subDir = new File(dir, "sub")
      SbtIo.createDirectory(subDir)
      val file1  = new File(dir, "one.txt")
      val file2  = new File(dir, "two.md")
      SbtIo.write(file1, "1")
      SbtIo.write(file2, "2")

      FileF.getAllFiles[IO](Vector(dir)).unsafeRunSync() match {
        case Right(files) =>
          canonicalPaths(files) ==== canonicalPaths(Vector(file1, file2))

        case Left(fileError) =>
          Result.failure.log(s"Expected the files but got ${FileError.render(fileError)}")
      }
    }

  def testGetFiles: Result =
    SbtIo.withTemporaryDirectory { dir =>
      val markdown = new File(dir, "one.md")
      val text     = new File(dir, "two.txt")
      SbtIo.write(markdown, "1")
      SbtIo.write(text, "2")

      FileF.getFiles[IO](Vector(dir), _.getName.endsWith(".md")).unsafeRunSync() match {
        case Right(files) =>
          canonicalPaths(files) ==== canonicalPaths(Vector(markdown))

        case Left(fileError) =>
          Result.failure.log(s"Expected the files but got ${FileError.render(fileError)}")
      }
    }

  def testGetAllDirsRecursively: Result =
    SbtIo.withTemporaryDirectory { dir =>
      val subDir    = new File(dir, "sub")
      val subSubDir = new File(subDir, "sub-sub")
      SbtIo.createDirectory(subDir)
      SbtIo.createDirectory(subSubDir)
      SbtIo.write(new File(subDir, "one.txt"), "1")

      FileF.getAllDirsRecursively[IO](dir, _ => true).unsafeRunSync() match {
        case Right(dirs) =>
          canonicalPaths(dirs) ==== canonicalPaths(Vector(dir, subDir, subSubDir))

        case Left(fileError) =>
          Result.failure.log(s"Expected the dirs but got ${FileError.render(fileError)}")
      }
    }

  def testGetAllDirsRecursivelyWithFilter: Result =
    SbtIo.withTemporaryDirectory { dir =>
      val kept    = new File(dir, "kept")
      val ignored = new File(dir, "target")
      SbtIo.createDirectory(kept)
      SbtIo.createDirectory(ignored)
      SbtIo.createDirectory(new File(ignored, "classes"))

      FileF.getAllDirsRecursively[IO](dir, file => !file.getName.endsWith("target")).unsafeRunSync() match {
        case Right(dirs) =>
          canonicalPaths(dirs) ==== canonicalPaths(Vector(dir, kept))

        case Left(fileError) =>
          Result.failure.log(s"Expected the dirs but got ${FileError.render(fileError)}")
      }
    }

  def testReadBytesFromFile: Property =
    for {
      content <- Gen.string(Gen.alphaNum, Range.linear(1, 100)).log("content")
    } yield SbtIo.withTemporaryDirectory { dir =>
      val file = new File(dir, "some-file.txt")
      SbtIo.write(file, content, StandardCharsets.UTF_8)

      FileF.readBytesFromFile[IO](file, FileF.BufferSize(8)).unsafeRunSync() match {
        case Right(bytes) =>
          bytes.toList ==== content.getBytes(StandardCharsets.UTF_8).toList

        case Left(fileError) =>
          Result.failure.log(s"Expected the bytes but got ${FileError.render(fileError)}")
      }
    }

  /* #303: Check the edge cases { */

  def testGetAllDirsRecursivelyWithLinkToParent: Result =
    SbtIo.withTemporaryDirectory { dir =>
      val subDir = new File(dir, "sub")
      SbtIo.createDirectory(subDir)
      val link   = Files.createSymbolicLink(new File(subDir, "link-to-parent").toPath, dir.toPath).toFile

      FileF.getAllDirsRecursively[IO](dir, _ => true).unsafeRunSync() ====
        Left(FileError.linkToContainingDir(link, dir.getCanonicalFile))
    }

  def testGetAllDirsRecursivelyFilterFails: Result =
    SbtIo.withTemporaryDirectory { dir =>
      SbtIo.createDirectory(new File(dir, "sub"))
      FileF.getAllDirsRecursively[IO](dir, _ => sys.error("The filter failed")).unsafeRunSync().matchPattern {
        case Left(FileError.Unknown(err)) if err.getMessage.contains("The filter failed") =>
      }
    }

  def testGetAllDirsRecursivelyNoRootDir: Result =
    SbtIo.withTemporaryDirectory { dir =>
      FileF.getAllDirsRecursively[IO](new File(dir, "no-such-dir"), _ => true).unsafeRunSync() ====
        Right(Vector.empty[File])
    }

  def testRelativePathOfFileSystemRoot: Result =
    SbtIo.withTemporaryDirectory { dir =>
      val file = new File(dir, "some-file.txt")
      SbtIo.write(file, "content")

      FileF.relativePathOf[IO](new File("/"), file).unsafeRunSync() ====
        Right(file.getAbsolutePath.stripPrefix("/"))
    }

  def testReadMissingFile: Result =
    SbtIo.withTemporaryDirectory { dir =>
      FileF
        .readBytesFromFile[IO](new File(dir, "no-such-file.txt"), FileF.BufferSize(8))
        .unsafeRunSync()
        .matchPattern { case Left(FileError.FileNotFound(_)) => }
    }

  def testReadEmptyFile: Result =
    SbtIo.withTemporaryDirectory { dir =>
      val file = new File(dir, "empty.txt")
      SbtIo.touch(file)

      FileF.readBytesFromFile[IO](file, FileF.BufferSize(8)).unsafeRunSync().map(_.toList) ====
        Right(List.empty[Byte])
    }

  /* } #303: Check the edge cases */

  /* #312: Name the folder that cannot be read { */

  /** Creates the dir with a file in it, and runs the test while nobody can read the dir.
    * The permissions come back after the test, so that the temporary dir can be deleted.
    */
  private def withUnreadableDir(dir: File)(test: => Result): Result = {
    SbtIo.write(new File(dir, "some-file.txt"), "content")
    withDirPermissions(dir, "---------")(test)
  }

  /** Runs the test while the existing dir has the given permissions, for example `r--r--r--`.
    * The permissions come back after the test, so that the temporary dir can be deleted.
    */
  private def withDirPermissions(dir: File, testPermissions: String)(test: => Result): Result = {
    val permissions = Files.getPosixFilePermissions(dir.toPath)
    val _           = Files.setPosixFilePermissions(dir.toPath, PosixFilePermissions.fromString(testPermissions))
    try test
    finally {
      val _ = Files.setPosixFilePermissions(dir.toPath, permissions)
    }
  }

  def testGetFilesInOrderOfDirs: Result =
    SbtIo.withTemporaryDirectory { dir =>
      val files = List("b/1.txt", "a/2.txt", "c/3.txt").map(new File(dir, _)).toVector
      files.foreach(SbtIo.write(_, "content"))

      FileF.getFiles[IO](files.map(_.getParentFile), _ => true).unsafeRunSync() ==== Right(files)
    }

  def testGetFilesNoDirs: Result =
    FileF.getFiles[IO](Vector.empty[File], _ => true).unsafeRunSync() ==== Right(Vector.empty[File])

  def testGetAllDirsRecursivelyRejectedUnreadableDir: Result =
    SbtIo.withTemporaryDirectory { dir =>
      val rejected = new File(dir, "rejected")
      withUnreadableDir(rejected) {
        FileF.getAllDirsRecursively[IO](dir, _.getName =!= "rejected").unsafeRunSync() ==== Right(Vector(dir))
      }
    }

  def testGetAllDirsRecursivelyUnreadableRootDir: Result =
    SbtIo.withTemporaryDirectory { dir =>
      val rootDir = new File(dir, "root")
      withUnreadableDir(rootDir) {
        FileF.getAllDirsRecursively[IO](rootDir, _ => true).unsafeRunSync() ====
          Left(FileError.dirNotReadable(rootDir))
      }
    }

  def testGetAllDirsRecursivelyUnreadableSubDir: Result =
    SbtIo.withTemporaryDirectory { dir =>
      val unreadable = new File(dir, "sub/unreadable")
      withUnreadableDir(unreadable) {
        FileF.getAllDirsRecursively[IO](dir, _ => true).unsafeRunSync() ====
          Left(FileError.dirNotReadable(unreadable))
      }
    }

  def testGetFilesUnreadableDir: Result =
    SbtIo.withTemporaryDirectory { dir =>
      SbtIo.write(new File(dir, "one.txt"), "1")
      val unreadable = new File(dir, "unreadable")
      withUnreadableDir(unreadable) {
        FileF.getFiles[IO](Vector(dir, unreadable), _ => true).unsafeRunSync() ====
          Left(FileError.dirNotReadable(unreadable))
      }
    }

  def testGetAllFilesUnreadableDir: Result =
    SbtIo.withTemporaryDirectory { dir =>
      val unreadable = new File(dir, "unreadable")
      withUnreadableDir(unreadable) {
        FileF.getAllFiles[IO](Vector(dir, unreadable)).unsafeRunSync() ====
          Left(FileError.dirNotReadable(unreadable))
      }
    }

  def testGetFilesMissingDir: Result =
    SbtIo.withTemporaryDirectory { dir =>
      val missing = new File(dir, "no-such-dir")
      FileF.getFiles[IO](Vector(dir, missing), _ => true).unsafeRunSync() ==== Left(FileError.notDirectory(missing))
    }

  def testGetFilesNotDirectory: Result =
    SbtIo.withTemporaryDirectory { dir =>
      val file = new File(dir, "not-a-dir.txt")
      SbtIo.write(file, "content")
      FileF.getFiles[IO](Vector(file), _ => true).unsafeRunSync() ==== Left(FileError.notDirectory(file))
    }

  def testGetFilesFilterFails: Result =
    SbtIo.withTemporaryDirectory { dir =>
      SbtIo.write(new File(dir, "one.txt"), "1")
      FileF.getFiles[IO](Vector(dir), _ => sys.error("The filter failed")).unsafeRunSync().matchPattern {
        case Left(FileError.Unknown(err)) if err.getMessage.contains("The filter failed") =>
      }
    }

  /* } #312: Name the folder that cannot be read */

  /* #317: Do not apply the dirFilter to the root dir { */

  def testGetAllDirsRecursivelyRejectedRootDir: Result =
    SbtIo.withTemporaryDirectory { dir =>
      SbtIo.createDirectory(new File(dir, "sub"))
      FileF.getAllDirsRecursively[IO](dir, _ => false).unsafeRunSync() ==== Right(Vector(dir))
    }

  def testGetAllDirsRecursivelySubDirNamedAsRootDir: Result =
    SbtIo.withTemporaryDirectory { dir =>
      val rootDir = new File(dir, "output")
      val docs    = new File(rootDir, "docs")
      SbtIo.createDirectory(new File(rootDir, "output"))
      SbtIo.createDirectory(new File(docs, "output"))
      FileF.getAllDirsRecursively[IO](rootDir, _.getName =!= "output").unsafeRunSync() ====
        Right(Vector(rootDir, docs))
    }

  def testGetAllDirsRecursivelyFilterOnlyDirs: Result =
    SbtIo.withTemporaryDirectory { dir =>
      val subDir = new File(dir, "sub")
      SbtIo.createDirectory(subDir)
      SbtIo.touch(new File(dir, "one.txt"))
      FileF
        .getAllDirsRecursively[IO](
          dir,
          file => if (file.isDirectory) true else sys.error(s"The filter got the file ${file.getName}")
        )
        .unsafeRunSync() ==== Right(Vector(dir, subDir))
    }

  /* } #317: Do not apply the dirFilter to the root dir */

  /* #325: Fail when access to a file or a folder is denied { */

  /** The permissions of a dir that can be listed but not entered */
  private val listOnly: String = "r--r--r--"

  /** Creates a link in the dir and returns it. The target is relative to the dir. */
  private def createLink(dir: File, name: String, target: String): File =
    Files.createSymbolicLink(new File(dir, name).toPath, Paths.get(target)).toFile

  private def createNamedPipe(dir: File): Unit = {
    val exitCode = scala.sys.process.Process(List("mkfifo", new File(dir, "pipe").getPath)).!
    if (exitCode === 0) () else sys.error(s"mkfifo failed with the exit code ${exitCode.toString}")
  }

  /** Creates a broken link, a link loop and a named pipe in the dir. None of them is a file or a dir. */
  private def createOtherPaths(dir: File): Unit = {
    List("broken-link" -> "no-such-file", "loop" -> "loop").foreach {
      case (name, target) => createLink(dir, name, target)
    }
    createNamedPipe(dir)
  }

  def testGetFilesIgnoresOtherPaths: Result =
    SbtIo.withTemporaryDirectory { dir =>
      val file = new File(dir, "one.txt")
      SbtIo.write(file, "1")
      createOtherPaths(dir)
      FileF.getFiles[IO](Vector(dir), _ => true).unsafeRunSync() ==== Right(Vector(file))
    }

  def testGetAllDirsRecursivelyIgnoresNamedPipe: Result =
    SbtIo.withTemporaryDirectory { dir =>
      val subDir = new File(dir, "sub")
      SbtIo.createDirectory(subDir)
      createNamedPipe(dir)
      FileF.getAllDirsRecursively[IO](dir, _ => true).unsafeRunSync() ==== Right(Vector(dir, subDir))
    }

  def testGetAllDirsRecursivelyEmptyDirNotEnterable: Result =
    SbtIo.withTemporaryDirectory { dir =>
      val emptyDir = new File(dir, "empty")
      SbtIo.createDirectory(emptyDir)
      withDirPermissions(emptyDir, listOnly) {
        FileF.getAllDirsRecursively[IO](dir, _ => true).unsafeRunSync() ==== Right(Vector(dir, emptyDir))
      }
    }

  def testGetAllDirsRecursivelyRejectedDirNotEnterable: Result =
    SbtIo.withTemporaryDirectory { dir =>
      val rejected = new File(dir, "rejected")
      SbtIo.write(new File(rejected, "one.txt"), "1")
      withDirPermissions(rejected, listOnly) {
        FileF.getAllDirsRecursively[IO](dir, _.getName =!= "rejected").unsafeRunSync() ==== Right(Vector(dir))
      }
    }

  def testGetFilesDirNotEnterable: Result =
    SbtIo.withTemporaryDirectory { dir =>
      SbtIo.write(new File(dir, "one.txt"), "1")
      val locked = new File(dir, "locked")
      val file   = new File(locked, "two.txt")
      SbtIo.write(file, "2")
      withDirPermissions(locked, listOnly) {
        FileF.getFiles[IO](Vector(dir, locked), _ => true).unsafeRunSync() ==== Left(FileError.accessDenied(file))
      }
    }

  def testGetAllFilesDirNotEnterable: Result =
    SbtIo.withTemporaryDirectory { dir =>
      val locked = new File(dir, "locked")
      val file   = new File(locked, "one.txt")
      SbtIo.write(file, "1")
      withDirPermissions(locked, listOnly) {
        FileF.getAllFiles[IO](Vector(dir, locked)).unsafeRunSync() ==== Left(FileError.accessDenied(file))
      }
    }

  def testGetAllDirsRecursivelyRootDirNotEnterable: Result =
    SbtIo.withTemporaryDirectory { dir =>
      val rootDir = new File(dir, "root")
      val file    = new File(rootDir, "one.txt")
      SbtIo.write(file, "1")
      withDirPermissions(rootDir, listOnly) {
        FileF.getAllDirsRecursively[IO](rootDir, _ => true).unsafeRunSync() ==== Left(FileError.accessDenied(file))
      }
    }

  def testGetAllDirsRecursivelySubDirNotEnterable: Result =
    SbtIo.withTemporaryDirectory { dir =>
      val locked = new File(dir, "sub/locked")
      val subDir = new File(locked, "docs")
      SbtIo.createDirectory(subDir)
      withDirPermissions(locked, listOnly) {
        FileF.getAllDirsRecursively[IO](dir, _ => true).unsafeRunSync() ==== Left(FileError.accessDenied(subDir))
      }
    }

  def testGetFilesLinkIntoDirNotEnterable: Result =
    SbtIo.withTemporaryDirectory { dir =>
      val siteDir = new File(dir, "site")
      val locked  = new File(dir, "locked")
      val target  = new File(locked, "one.txt")
      val link    = new File(siteDir, "link.txt")
      SbtIo.createDirectory(siteDir)
      SbtIo.write(target, "1")
      val _       = Files.createSymbolicLink(link.toPath, target.toPath)
      withDirPermissions(locked, listOnly) {
        FileF.getFiles[IO](Vector(siteDir), _ => true).unsafeRunSync() ==== Left(FileError.accessDenied(link))
      }
    }

  /* } #325: Fail when access to a file or a folder is denied */

  /* #332: Fail when there is a broken link or a link loop { */

  def testGetAllDirsRecursivelyBrokenLink: Result =
    Result.all(
      List("no-such-file", "page.html", "index.html/page.html").map(target =>
        SbtIo.withTemporaryDirectory { dir =>
          SbtIo.write(new File(dir, "index.html"), "1")
          val link = createLink(dir, "page.html", target)
          (FileF.getAllDirsRecursively[IO](dir, _ => true).unsafeRunSync() ==== Left(FileError.brokenLink(link)))
            .log(s"target: $target")
        }
      )
    )

  def testGetAllDirsRecursivelyBrokenLinkInSubDir: Result =
    SbtIo.withTemporaryDirectory { dir =>
      val subDir = new File(dir, "docs/guide")
      SbtIo.createDirectory(subDir)
      val link   = createLink(subDir, "page.html", "no-such-file")
      FileF.getAllDirsRecursively[IO](dir, _ => true).unsafeRunSync() ==== Left(FileError.brokenLink(link))
    }

  def testGetAllDirsRecursivelyRejectedBrokenLinks: Result =
    SbtIo.withTemporaryDirectory { dir =>
      val links = List("broken" -> "no-such-file", "loop" -> "loop").map {
        case (name, target) => createLink(dir, name, target)
      }
      FileF.getAllDirsRecursively[IO](dir, file => !links.contains(file)).unsafeRunSync() ==== Right(Vector(dir))
    }

  def testGetAllDirsRecursivelyBrokenLinkInRejectedDir: Result =
    SbtIo.withTemporaryDirectory { dir =>
      val rejected = new File(dir, "rejected")
      SbtIo.createDirectory(rejected)
      val _        = createLink(rejected, "page.html", "no-such-file")
      FileF.getAllDirsRecursively[IO](dir, _.getName =!= "rejected").unsafeRunSync() ==== Right(Vector(dir))
    }

  def testGetAllDirsRecursivelyWorkingLinks: Result =
    SbtIo.withTemporaryDirectory { dir =>
      val rootDir   = new File(dir, "site")
      SbtIo.write(new File(rootDir, "index.html"), "1")
      val docs      = new File(rootDir, "target/docs")
      SbtIo.createDirectory(docs)
      val linkToDir = createLink(rootDir, "docs", "target/docs")
      List("page.html" -> "index.html", "device" -> "/dev/null").foreach {
        case (name, target) => createLink(rootDir, name, target)
      }
      FileF.getAllDirsRecursively[IO](rootDir, _.getName =!= "target").unsafeRunSync() ====
        Right(Vector(rootDir, linkToDir))
    }

  /* } #332: Fail when there is a broken link or a link loop */

  /* #335: Publish a link under its own name { */

  def testRelativePathOfLink: Result =
    SbtIo.withTemporaryDirectory { baseDir =>
      SbtIo.write(new File(baseDir, "docs/index.html"), "1")
      val link       = createLink(baseDir, "page.html", "docs/index.html")
      val linkToLink = createLink(baseDir, "page-2.html", "page.html")
      val alias      = createLink(baseDir, "alias", "docs")
      Result.all(
        List(
          link                          -> "page.html",
          linkToLink                    -> "page-2.html",
          new File(alias, "index.html") -> s"alias${File.separator}index.html",
        ).map {
          case (file, expected) => FileF.relativePathOf[IO](baseDir, file).unsafeRunSync() ==== Right(expected)
        }
      )
    }

  def testRelativePathOfBaseDirLink: Result =
    SbtIo.withTemporaryDirectory { dir =>
      SbtIo.write(new File(dir, "site-1/index.html"), "1")
      val baseDir = createLink(dir, "site", "site-1")
      FileF.relativePathOf[IO](baseDir, new File(baseDir, "index.html")).unsafeRunSync() ==== Right("index.html")
    }

  def testRelativePathOfLinkOutside: Result =
    SbtIo.withTemporaryDirectory { dir =>
      val baseDir  = new File(dir, "site")
      /* The name of this folder starts with the name of the baseDir, but it is not in the baseDir. */
      val target   = new File(dir, "site-other/page.html")
      SbtIo.createDirectory(baseDir)
      SbtIo.write(target, "1")
      val link     = createLink(baseDir, "page.html", "../site-other/page.html")
      val fileInIt = new File(createLink(baseDir, "docs", "../site-other"), "page.html")
      Result.all(
        List(link, fileInIt).map(file =>
          FileF.relativePathOf[IO](baseDir, file).unsafeRunSync() ====
            Left(FileError.linkOutsideBaseDir(file, target.getCanonicalFile, baseDir))
        )
      )
    }

  def testRelativePathOfSimilarPaths: Result =
    SbtIo.withTemporaryDirectory { dir =>
      val baseDir = new File(dir, "site")
      SbtIo.createDirectory(baseDir)
      SbtIo.write(new File(dir, "site-other/page.html"), "1")
      Result.all(
        List(new File(dir, "site-other/page.html"), new File(baseDir, "../site-other/page.html")).map(file =>
          FileF.relativePathOf[IO](baseDir, file).unsafeRunSync() ==== Left(FileError.notInBaseDir(baseDir, file))
        )
      )
    }

  def testGetAllDirsRecursivelyLinkToSiblingDir: Result =
    SbtIo.withTemporaryDirectory { dir =>
      SbtIo.createDirectory(new File(dir, "docs/guide"))
      List("alias-1", "alias-2").foreach(name => createLink(dir, name, "docs"))
      FileF.getAllDirsRecursively[IO](dir, _ => true).unsafeRunSync().map(_.toSet) ==== Right(
        List("alias-1", "alias-2", "docs")
          .flatMap(name => List(new File(dir, name), new File(dir, s"$name/guide")))
          .toSet + dir
      )
    }

  def testGetAllDirsRecursivelyLinkIntoRejectedDir: Result =
    SbtIo.withTemporaryDirectory { dir =>
      SbtIo.createDirectory(new File(dir, "target/doc"))
      val link = createLink(dir, "docs", "target/doc")
      FileF.getAllDirsRecursively[IO](dir, _.getName =!= "target").unsafeRunSync() ==== Right(Vector(dir, link))
    }

  def testGetAllDirsRecursivelyRootDirLink: Result =
    SbtIo.withTemporaryDirectory { dir =>
      SbtIo.write(new File(dir, "site-1/docs/index.html"), "1")
      val rootDir = createLink(dir, "site", "site-1")
      val link    = createLink(rootDir, "page.html", "docs/index.html")
      Result.all(
        List(
          Result.assert(link.isFile),
          FileF.getAllDirsRecursively[IO](rootDir, _ => true).unsafeRunSync() ====
            Right(Vector(rootDir, new File(rootDir, "docs"))),
        )
      )
    }

  def testGetAllDirsRecursivelyLinkOutside: Result =
    Result.all(
      List("../site-other", "../site-other/page.html").map(target =>
        SbtIo.withTemporaryDirectory { dir =>
          val rootDir = new File(dir, "site")
          val docs    = new File(rootDir, "docs")
          SbtIo.createDirectory(docs)
          SbtIo.write(new File(dir, "site-other/page.html"), "1")
          val link    = createLink(docs, "link", s"../$target")
          (FileF.getAllDirsRecursively[IO](rootDir, _ => true).unsafeRunSync() ====
            Left(FileError.linkOutsideBaseDir(link, new File(rootDir, target).getCanonicalFile, rootDir)))
            .log(s"target: $target")
        }
      )
    )

  /** The links are given as `link -> target`. `expected` is the link in the error and the folder it leads to. */
  def testGetAllDirsRecursivelyEndlessLinks: Result =
    Result.all(
      List(
        /* A link to its own folder */
        List("a/b/link" -> ".")                                                           -> ("a/b/link"   -> "a/b"),
        /* A link to a folder above its own folder */
        List("a/b/link" -> "..")                                                          -> ("a/b/link"   -> "a"),
        /* Two links that lead to each other. The folder `target` is rejected, so there is only one way to them. */
        List("target/c/link" -> "../d", "target/d/link" -> "../c", "start" -> "target/c") ->
          ("start/link/link" -> "target/c"),
        /* A link to a folder that contains the link, but that is not in the path of the link */
        List("target/c/link" -> "..", "start" -> "target/c")                              -> ("start/link" -> "target"),
        /* A link to a folder that contains the target of an earlier link in the path, but not the link itself */
        List("target/c/e/link" -> "../../d", "target/d/link" -> "../c", "start" -> "target/c/e") ->
          ("start/link/link" -> "target/c"),
      ).map {
        case (links, (expectedLink, expectedTarget)) =>
          SbtIo.withTemporaryDirectory { dir =>
            List("a/b", "target/c/e", "target/d").foreach(path => SbtIo.createDirectory(new File(dir, path)))
            links.foreach {
              case (path, target) =>
                val link = new File(dir, path)
                createLink(link.getParentFile, link.getName, target)
            }
            (FileF.getAllDirsRecursively[IO](dir, _.getName =!= "target").unsafeRunSync() ====
              Left(
                FileError
                  .linkToContainingDir(new File(dir, expectedLink), new File(dir, expectedTarget).getCanonicalFile)
              )).log(s"links: ${links.toString}")
          }
      }
    )

  def testGetAllDirsRecursivelyRejectedLinks: Result =
    SbtIo.withTemporaryDirectory { dir =>
      val rootDir = new File(dir, "site")
      SbtIo.createDirectory(rootDir)
      SbtIo.createDirectory(new File(dir, "other"))
      val links   = List("outside" -> "../other", "parent" -> ".").map {
        case (name, target) => createLink(rootDir, name, target)
      }
      FileF.getAllDirsRecursively[IO](rootDir, file => !links.contains(file)).unsafeRunSync() ====
        Right(Vector(rootDir))
    }

  /* } #335: Publish a link under its own name */

}
