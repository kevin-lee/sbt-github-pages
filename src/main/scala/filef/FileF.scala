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
import java.nio.file.{AccessDeniedException, Files}
import scala.annotation.tailrec

/** @author Kevin Lee
  * @since 2020-05-27
  */
object FileF {
  type MCancel[F[*]] = MonadCancelThrow[F]

  final case class BufferSize(bufferSize: Int) extends AnyVal

  def relativePathOf[F[_]: Fx: Monad](
    baseDir: File,
    file: File
  ): F[Either[FileError, String]] =
    (for {
      base         <- EitherT.liftF(pureOf(baseDir))
      basePath     <- if (base.isDirectory) EitherT {
                        val basePath = base.getCanonicalPath
                        pureOf(
                          if (basePath.endsWith(File.separator))
                            basePath.asRight[FileError]
                          else
                            s"$basePath${File.separator}".asRight[FileError]
                        )
                      }
                      else
                        EitherT.leftT[F, String](FileError.notDirectory(base))
      filePath     <- EitherT(
                        effectOf(file.getCanonicalPath).catchNonFatal(FileError.fromNonFatal)
                      )
      relativePath <- EitherT(
                        if (filePath.startsWith(basePath))
                          effectOf(filePath.substring(basePath.length).asRight[FileError])
                        else
                          pureOf(FileError.notInBaseDir(baseDir, file).asLeft[String])
                      )
    } yield relativePath).value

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

  /** Returns `rootDir` and all the folders below it that `dirFilter` accepts.
    * `dirFilter` does not apply to `rootDir`, and a folder in a rejected folder is not returned.
    *
    * It fails if one of the returned folders has a broken symbolic link or a link loop that `dirFilter` accepts.
    * It is not known whether the target of such a link was a file or a folder, so `dirFilter` applies to all of them.
    */
  def getAllDirsRecursively[F[_]: Fx: Monad](
    rootDir: File,
    dirFilter: File => Boolean
  ): F[Either[FileError, Vector[File]]] = {
    def getSubDirs(dir: File): Either[FileError, Vector[File]] =
      listFiles(dir)
        .map(_.filter(file => !file.isFile && dirFilter(file)))
        .flatMap(_.traverse(checkLink))
        .map(_.filter(_.isDirectory))

    @tailrec
    def getAllSubDirs(
      dirs: Vector[File],
      acc: Vector[File]
    ): Either[FileError, Vector[File]] =
      dirs match {
        case Vector() =>
          acc.asRight[FileError]
        case dir +: restDirs =>
          if (dir.isDirectory && !acc.exists(_.getCanonicalPath === dir.getCanonicalPath))
            getSubDirs(dir) match {
              case Right(subDirs) =>
                getAllSubDirs(restDirs ++ subDirs, acc :+ dir)
              case Left(fileError) =>
                fileError.asLeft[Vector[File]]
            }
          else
            getAllSubDirs(restDirs, acc)
      }

    effectOf(getAllSubDirs(Vector(rootDir), Vector.empty))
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
