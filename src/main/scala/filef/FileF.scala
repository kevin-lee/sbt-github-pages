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

  /** `File.listFiles` returns `null` when it cannot list the folder, so this returns a `FileError` with the folder. */
  private def listFiles(dir: File): Either[FileError, Vector[File]] =
    Option(dir.listFiles())
      .map(_.toVector)
      .toRight(if (dir.isDirectory) FileError.dirNotReadable(dir) else FileError.notDirectory(dir))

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
    */
  def getAllDirsRecursively[F[_]: Fx: Monad](
    rootDir: File,
    dirFilter: File => Boolean
  ): F[Either[FileError, Vector[File]]] = {
    @tailrec
    def getAllSubDirs(
      dirs: Vector[File],
      dirFilter: File => Boolean,
      acc: Vector[File]
    ): Either[FileError, Vector[File]] =
      dirs match {
        case Vector() =>
          acc.asRight[FileError]
        case dir +: restDirs =>
          if (dir.isDirectory && !acc.exists(_.getCanonicalPath === dir.getCanonicalPath))
            listFiles(dir) match {
              case Right(files) =>
                getAllSubDirs(
                  restDirs ++ files.filter(file => file.isDirectory && dirFilter(file)),
                  dirFilter,
                  acc :+ dir
                )
              case Left(fileError) =>
                fileError.asLeft[Vector[File]]
            }
          else
            getAllSubDirs(restDirs, dirFilter, acc)
      }

    effectOf(getAllSubDirs(Vector(rootDir), dirFilter, Vector.empty))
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
