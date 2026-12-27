package filef

import errors.StackTraceToString

import java.io.{File, FileNotFoundException, IOException}
import scala.util.control.NonFatal

/** @author Kevin Lee
  * @since 2020-06-06
  */
sealed trait FileError

object FileError {

  final case class FileNotFound(
    fileNotFoundException: FileNotFoundException
  ) extends FileError

  final case class Io(ioException: IOException) extends FileError

  final case class Unknown(throwable: Throwable) extends FileError

  final case class NotDirectory(file: File) extends FileError

  final case class DirNotReadable(dir: File) extends FileError

  final case class AccessDenied(file: File) extends FileError

  final case class BrokenLink(link: File) extends FileError

  final case class LinkOutsideBaseDir(link: File, target: File, baseDir: File) extends FileError

  final case class LinkToContainingDir(link: File, target: File) extends FileError

  final case class NotInBaseDir(baseDir: File, file: File) extends FileError

  def fromNonFatal: PartialFunction[Throwable, FileError] = {
    case fileNotFoundException: FileNotFoundException =>
      FileError.fileNotFound(fileNotFoundException)

    case ioException: IOException =>
      FileError.io(ioException)

    case NonFatal(ex) =>
      FileError.unknown(ex)
  }

  def fileNotFound(
    fileNotFoundException: FileNotFoundException
  ): FileError = FileNotFound(fileNotFoundException)

  def io(ioException: IOException): FileError = Io(ioException)

  def unknown(throwable: Throwable): FileError = Unknown(throwable)

  def notDirectory(file: File): FileError = NotDirectory(file)

  def dirNotReadable(dir: File): FileError = DirNotReadable(dir)

  def accessDenied(file: File): FileError = AccessDenied(file)

  def brokenLink(link: File): FileError = BrokenLink(link)

  def linkOutsideBaseDir(link: File, target: File, baseDir: File): FileError =
    LinkOutsideBaseDir(link, target, baseDir)

  def linkToContainingDir(link: File, target: File): FileError = LinkToContainingDir(link, target)

  def notInBaseDir(baseDir: File, file: File): FileError = NotInBaseDir(baseDir, file)

  def render(fileError: FileError): String = fileError match {
    case FileNotFound(fileNotFoundException) =>
      s"No file found - Error: ${StackTraceToString.render(fileNotFoundException)}"

    case Io(ioException) =>
      s"IOException - Error: ${StackTraceToString.render(ioException)}"

    case Unknown(throwable) =>
      s"Unknown NonFatal Throwable - Error: ${StackTraceToString.render(throwable)}"

    case NotDirectory(file) =>
      s"FileError.NotDirectory - $file is not a directory."

    case DirNotReadable(dir) =>
      s"The folder ${dir.getAbsolutePath} cannot be read. Check the permissions of the folder."

    case AccessDenied(file) =>
      s"The access to ${file.getAbsolutePath} is denied. Check the permissions of the folder that contains it. " +
        "If it is a symbolic link, also check the permissions of the folders in the path of its target."

    case BrokenLink(link) =>
      s"The symbolic link ${link.getAbsolutePath} is broken. Its target does not exist, or the link is in a link loop. " +
        "Fix the link or remove it."

    case LinkOutsideBaseDir(link, target, baseDir) =>
      s"The path ${link.getAbsolutePath} leads through a symbolic link to ${target.getAbsolutePath}, which is outside the folder ${baseDir.getAbsolutePath}. " +
        "Replace the link with a copy of its target or remove the link."

    case LinkToContainingDir(link, target) =>
      s"The symbolic link ${link.getAbsolutePath} leads back to the folder ${target.getAbsolutePath}, which contains the link, so following it never ends. " +
        "Remove the link."

    case NotInBaseDir(baseDir, file) =>
      s"The given file [$file] is not in the baseDir [$baseDir]"
  }

}
