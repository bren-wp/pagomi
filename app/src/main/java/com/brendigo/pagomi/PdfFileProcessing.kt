package com.brendigo.pagomi

import java.io.File
import java.io.OutputStream
import java.io.FilterOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** Byte-array tools retain their legacy engine, but refuse input beyond a conservative heap budget. */
internal fun readBoundedInputs(files: List<Picked>, limit: Long = pdfInputBudget()): List<Named> {
  require(limit > 0)
  var remaining = limit
  val result = ArrayList<Named>()
  for (picked in files) {
    val file = File(picked.path)
    val size = file.length()
    if (!file.isFile || size <= 0) fail("A selected document is no longer available.")
    if (size > remaining || size > Int.MAX_VALUE) fail("These PDFs are too large for this operation. Try fewer or smaller documents.")
    val bytes = ByteArray(size.toInt())
    file.inputStream().use { input ->
      var offset = 0
      while (offset < bytes.size) {
        val count = input.read(bytes, offset, bytes.size - offset)
        if (count < 0) fail("A selected document changed. Choose it again.")
        offset += count
      }
      if (input.read() != -1) fail("A selected document changed. Choose it again.")
    }
    remaining -= size
    result.add(Named(picked.name, bytes))
  }
  return result
}

private fun pdfInputBudget(): Long = (Runtime.getRuntime().maxMemory() / 8).coerceIn(8L * 1024 * 1024, 64L * 1024 * 1024)

/** ZIP entries are flat and unique, including malicious names and pre-existing numbered names. */
internal fun writeFileZip(files: List<Pair<String, File>>, output: OutputStream) {
  require(files.isNotEmpty())
  val seen = HashSet<String>()
  // The caller owns the stream and must be able to flush/fsync after ZIP completion.
  val nonClosing = object : FilterOutputStream(output) {
    override fun write(b: ByteArray, off: Int, len: Int) = out.write(b, off, len)
    override fun close() = flush()
  }
  ZipOutputStream(nonClosing).use { zip ->
    for ((name, file) in files) {
      val clean = cleanName(name).filterNot { it.isISOControl() }.ifBlank { "document.pdf" }
      var entry = clean
      var i = 2
      while (!seen.add(entry)) entry = "${i++}-$clean"
      zip.putNextEntry(ZipEntry(entry))
      file.inputStream().use { it.copyTo(zip, 64 * 1024) }
      zip.closeEntry()
    }
  }
}

internal fun saveFileZip(base: String, files: List<Pair<String, File>>): Saved {
  val target = publishDocument(rootFolder(), base, "zip") { writeFileZip(files, it) }
  Store.changed()
  return Saved(target.name, target.path, target.length(), target.lastModified())
}

/** PDFBox's scratch-file memory policy and destination stream avoid building a merged byte array. */
internal fun writeMergedPdf(files: List<File>, output: OutputStream) {
  require(files.size >= 2)
  val merger = com.tom_roush.pdfbox.multipdf.PDFMergerUtility()
  for (file in files) {
    if (!file.isFile) fail("A selected document is no longer available.")
    merger.addSource(file)
  }
  // PDFBox must not close the caller's fsync-capable stream.
  merger.destinationStream = object : FilterOutputStream(output) {
    override fun write(b: ByteArray, off: Int, len: Int) = out.write(b, off, len)
    override fun close() = flush()
  }
  val scratch = com.tom_roush.pdfbox.io.MemoryUsageSetting.setupTempFileOnly().setTempDir(appContext.cacheDir)
  merger.mergeDocuments(scratch)
}

internal fun saveMergedPdf(base: String, files: List<File>): Saved {
  val target = publishDocument(rootFolder(), base, "pdf") { writeMergedPdf(files, it) }
  Store.changed()
  return Saved(target.name, target.path, target.length(), target.lastModified())
}
