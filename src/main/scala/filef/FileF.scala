package filef

import cats.*
import cats.data.EitherT
import cats.effect.*
import cats.syntax.all.*
import effectie.core.Fx
import effectie.syntax.all.*

import java.io.{ByteArrayOutputStream, File, FileInputStream}
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.{AccessDeniedException, Files, Path}
import scala.annotation.tailrec

/** @author Kevin Lee
  * @since 2020-05-27
  */
object FileF {
  type MCancel[F[*]] = MonadCancelThrow[F]

  final case class BufferSize(bufferSize: Int) extends AnyVal

  /** Returns the path of `file` in `baseDir`. The path has the names of the symbolic links in it, not the ones of their targets.
    *
    * It fails if `file` is not in `baseDir`, or if it is, or is reached through, a symbolic link to a target outside `baseDir`.
    */
  def relativePathOf[F[_]: Fx: Monad](
    baseDir: File,
    file: File
  ): F[Either[FileError, String]] = {
    def relativePath: Either[FileError, String] = {
      val basePath = normalizedPath(baseDir)
      val filePath = normalizedPath(file)
      for {
        _ <- Either.cond(baseDir.isDirectory, (), FileError.notDirectory(baseDir))
        _ <- Either.cond(filePath.startsWith(basePath), (), FileError.notInBaseDir(baseDir, file))
        _ <- checkInBaseDir(baseDir, file)
      } yield basePath.relativize(filePath).toString
    }

    effectOf(relativePath)
      .catchNonFatal(FileError.fromNonFatal)
      .map(_.flatMap(identity))
  }

  /** The absolute path without `.` and `..`. It does not follow symbolic links. */
  private def normalizedPath(file: File): Path = file.toPath.toAbsolutePath.normalize

  /** Fails if `file` is outside `baseDir` after all the symbolic links in both paths are followed */
  private def checkInBaseDir(baseDir: File, file: File): Either[FileError, File] = {
    val target = file.getCanonicalFile
    Either.cond(
      target.toPath.startsWith(baseDir.getCanonicalFile.toPath),
      file,
      FileError.linkOutsideBaseDir(file, target, baseDir),
    )
  }

  /** Fails if the access to `file` is denied. Then both `isFile` and `isDirectory` return `false`,
    * so without this check, the callers ignore a file of a folder that can be listed but not entered.
    * This accepts any other path that is neither a file nor a folder, for example a broken symbolic link or a named pipe.
    */
  private def checkAccess(file: File): Either[FileError, File] =
    if (file.isFile || file.isDirectory)
      file.asRight[FileError]
    else
      Either.catchNonFatal(Files.readAttributes(file.toPath, classOf[BasicFileAttributes])) match {
        case Left(_: AccessDeniedException) => FileError.accessDenied(file).asLeft[File]
        case Left(_) | Right(_) => file.asRight[FileError]
      }

  /** Fails if `file` is a symbolic link that cannot be followed, because its target does not exist
    * or because it is in a link loop.
    */
  private def checkLink(file: File): Either[FileError, File] =
    Either.cond(
      !Files.isSymbolicLink(file.toPath) || Files.exists(file.toPath),
      file,
      FileError.brokenLink(file),
    )

  /** Returns the files and the folders in `dir`. `File.listFiles` returns `null` when it cannot list the folder,
    * so this returns a `FileError` with the folder. It also fails if the access to one of the paths in `dir` is denied.
    */
  private def listFiles(dir: File): Either[FileError, Vector[File]] =
    Option(dir.listFiles())
      .map(_.toVector)
      .toRight(if (dir.isDirectory) FileError.dirNotReadable(dir) else FileError.notDirectory(dir))
      .flatMap(_.traverse(checkAccess))

  def getAllFiles[F[_]: Fx: Monad](
    dirs: Vector[File]
  ): F[Either[FileError, Vector[File]]] =
    getFiles(dirs, _ => true)

  def getFiles[F[_]: Fx: Monad](
    dirs: Vector[File],
    fileFilter: File => Boolean
  ): F[Either[FileError, Vector[File]]] =
    effectOf(
      dirs
        .traverse(dir => listFiles(dir).map(_.filter(file => file.isFile && fileFilter(file))))
        .map(_.flatten)
    )
      .catchNonFatal(FileError.fromNonFatal)
      .map(_.flatMap(identity))

  /** Fails if the target of the symbolic link contains one of `parentDirs`, because then following the link never ends.
    *
    * @param parentDirs the canonical paths of all the folders from the root folder to the one that has the link
    */
  private def checkNotEndless(link: File, parentDirs: List[Path]): Either[FileError, File] = {
    val target = link.getCanonicalFile
    Either.cond(
      !parentDirs.exists(_.startsWith(target.toPath)),
      link,
      FileError.linkToContainingDir(link, target),
    )
  }

  /** Returns `rootDir` and all the folders below it that `dirFilter` accepts.
    * `dirFilter` does not apply to `rootDir`, and a folder in a rejected folder is not returned.
    * It returns a symbolic link to a folder under the name of the link, also when it returns the target of the link too.
    *
    * It fails if one of the returned folders has one of these symbolic links:
    *  - a broken link or a link loop. It is not known whether the target of such a link was a file or a folder,
    *    so this ignores all the ones that `dirFilter` rejects.
    *  - a link to a file or a folder outside `rootDir`. This ignores a link to a folder that `dirFilter` rejects.
    *  - a link to a folder that contains the link. This ignores a link that `dirFilter` rejects.
    */
  def getAllDirsRecursively[F[_]: Fx: Monad](
    rootDir: File,
    dirFilter: File => Boolean
  ): F[Either[FileError, Vector[File]]] = {
    def checkTarget(file: File, parentDirs: List[Path]): Either[FileError, File] =
      if (Files.isSymbolicLink(file.toPath) && (file.isFile || file.isDirectory))
        checkInBaseDir(rootDir, file).flatMap(checkNotEndless(_, parentDirs))
      else
        file.asRight[FileError]

    def getSubDirs(dir: File, parentDirs: List[Path]): Either[FileError, Vector[File]] =
      listFiles(dir)
        .map(_.filter(file => file.isFile || dirFilter(file)))
        .flatMap(_.traverse(file => checkLink(file).flatMap(checkTarget(_, parentDirs))))
        .map(_.filter(_.isDirectory))

    /* Each folder in `dirs` has the canonical paths of the folders above it. */
    @tailrec
    def getAllSubDirs(
      dirs: Vector[(File, List[Path])],
      acc: Vector[File]
    ): Either[FileError, Vector[File]] =
      dirs match {
        case Vector() =>
          acc.asRight[FileError]
        case (dir, dirsAbove) +: restDirs =>
          val parentDirs = dir.getCanonicalFile.toPath :: dirsAbove
          getSubDirs(dir, parentDirs) match {
            case Right(subDirs) =>
              getAllSubDirs(restDirs ++ subDirs.map(subDir => (subDir, parentDirs)), acc :+ dir)
            case Left(fileError) =>
              fileError.asLeft[Vector[File]]
          }
      }

    effectOf(
      if (rootDir.isDirectory) getAllSubDirs(Vector((rootDir, List.empty[Path])), Vector.empty)
      else Vector.empty[File].asRight[FileError]
    )
      .catchNonFatal(FileError.fromNonFatal)
      .map(_.flatMap(identity))
  }

  def readBytesFromFile[F[_]: Fx: Monad: MCancel](
    file: File,
    bufferSize: BufferSize
  ): F[Either[FileError, Array[Byte]]] = {

    @SuppressWarnings(Array("org.wartremover.warts.Equals", "org.wartremover.warts.Var", "org.wartremover.warts.While"))
    def readFile0(
      fileChannel: FileChannel,
      bufferSize: Int,
      byteArrayConsumer: ByteArrayOutputStream
    ): Unit = {
      val buffer     = new Array[Byte](bufferSize)
      val byteBuffer = ByteBuffer.wrap(buffer)
      var bytesRead  = fileChannel.read(byteBuffer)
      while (-1 != bytesRead) {
        byteArrayConsumer.write(buffer, 0, bytesRead)
        byteBuffer.clear()
        bytesRead = fileChannel.read(byteBuffer)
      }
    }

    val attempted = Resource
      .make(
        effectOf(new FileInputStream(file))
          .flatMap(fileInputStream => effectOf((fileInputStream, fileInputStream.getChannel())))
      ) {
        case (fileInputStream, fileChannel) =>
          effectOf(fileChannel.close()) *> effectOf(fileInputStream.close())
      }
      .use {
        case (_, fileChannel) =>
          for {
            bytes <- pureOf(new ByteArrayOutputStream(bufferSize.bufferSize))
            _     <- effectOf(readFile0(fileChannel, bufferSize.bufferSize, bytes))
          } yield bytes.toByteArray
      }
      .attempt

    EitherT(attempted).leftMap(FileError.fromNonFatal).value
  }
}
