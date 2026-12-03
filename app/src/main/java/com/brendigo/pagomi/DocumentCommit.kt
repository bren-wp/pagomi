package com.brendigo.pagomi

import android.system.ErrnoException
import android.system.Os
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.OutputStream

/**
 * Writes into private staging outside the visible document tree. The final name is
 * published only after the stream has been flushed and synced. The private document
 * tree is managed by the app process; name allocation and rename share its journal lock.
 */
internal fun publishDocument(dir: File, base: String, ext: String, write: (OutputStream) -> Unit): File {
  require(ext.matches(Regex("[A-Za-z0-9]{1,16}"))) { "Invalid document type." }
  val root = rootFolder().canonicalFile
  val targetDir = dir.canonicalFile
  require(targetDir == root || targetDir.parentFile == root) { "Invalid destination folder." }
  require(targetDir.isDirectory) { "Destination folder is unavailable." }
  val staging = File(appContext.filesDir, "document-staging")
  check(staging.isDirectory || staging.mkdirs() || staging.isDirectory)
  val temporary = File.createTempFile("document-", ".part", staging)
  try {
    FileOutputStream(temporary).use { output ->
      write(output)
      output.flush()
      output.fd.sync()
    }
    val name = cleanName(base).ifEmpty { "document" }
    return synchronized(ScanExportJournal) {
      var number = 1
      var destination: File
      do {
        val suffix = if (number == 1) "" else " ($number)"
        destination = File(targetDir, "$name$suffix.$ext")
        number++
      } while (destination.exists())
      check(targetDir.isDirectory) { "Destination folder is unavailable." }
      try {
        Os.rename(temporary.path, destination.path)
      } catch (e: ErrnoException) {
        throw IOException("Couldn't save the document.", e)
      }
      destination
    }
  } finally {
    temporary.delete()
  }
}

/** Atomically replaces a private file only after its complete new contents are synced. */
internal fun atomicPrivateWrite(destination: File, write: (OutputStream) -> Unit) {
  val target = destination.canonicalFile
  val filesRoot = appContext.filesDir.canonicalFile
  val cacheRoot = appContext.cacheDir.canonicalFile
  val parent = target.parentFile ?: throw IOException("Invalid download destination.")
  val stagingRoot = when {
    target.path.startsWith(filesRoot.path + File.separator) -> filesRoot
    target.path.startsWith(cacheRoot.path + File.separator) -> cacheRoot
    else -> throw IOException("Invalid download destination.")
  }
  check(parent.isDirectory || parent.mkdirs() || parent.isDirectory)
  val staging = File(stagingRoot, "document-staging")
  check(staging.isDirectory || staging.mkdirs() || staging.isDirectory)
  val temporary = File.createTempFile("download-", ".part", staging)
  try {
    FileOutputStream(temporary).use { output ->
      write(output)
      output.flush()
      output.fd.sync()
    }
    try {
      Os.rename(temporary.path, target.path)
    } catch (e: ErrnoException) {
      throw IOException("Couldn't install the downloaded document.", e)
    }
  } finally {
    temporary.delete()
  }
}

/** Atomically installs a fully downloaded file; never deletes the old copy first. */
internal fun replaceDownloadedDocument(source: File, destination: File) =
  synchronized(ScanExportJournal) {
    atomicPrivateWrite(destination) { output -> source.inputStream().use { it.copyTo(output) } }
  }

internal fun safeDriveComponent(name: String): Boolean =
  name.isNotBlank() && cleanName(name) == name && name.none { it.isISOControl() }

internal fun safeDriveDocument(root: File, relative: String): File {
  val parts = relative.split('/')
  require(parts.size in 1..2 && parts.all(::safeDriveComponent)) { "Invalid Drive document name." }
  val canonicalRoot = root.canonicalFile
  val file = parts.fold(canonicalRoot) { parent, name -> File(parent, name) }.canonicalFile
  require(file.path.startsWith(canonicalRoot.path + File.separator)) { "Invalid Drive document destination." }
  require(file.parentFile == canonicalRoot || file.parentFile?.parentFile == canonicalRoot) { "Invalid Drive folder." }
  return file
}
