package com.brendigo.pagomi

import android.system.Os
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import java.io.File
import java.security.MessageDigest

@Serializable
private data class ScanExportRecord(
  val version: Int = 1,
  val relativeTarget: String,
  val outputSha256: String,
  val previousMetadataSha256: String?,
  val next: ScanDoc,
)

/**
 * Durable intent for publishing a new scan PDF and committing its draft metadata.
 * Recovery is conservative: never replace an existing PDF or a newer draft.
 * A conflicted or damaged transaction is retained for inspection.
 */
internal object ScanExportJournal {
  private fun directory(id: String): File {
    require(safeDriveComponent(id)) { "Invalid scan." }
    val root = File(appContext.filesDir, "scan-export-journal")
    return safeDriveDocument(root, id)
  }

  private fun metadata(id: String) = File(scanDirectory(id), "doc.json")
  private fun File.digest(): String {
    val digest = MessageDigest.getInstance("SHA-256")
    inputStream().use { input ->
      val buffer = ByteArray(64 * 1024)
      while (true) {
        val n = input.read(buffer)
        if (n < 0) break
        digest.update(buffer, 0, n)
      }
    }
    return digest.digest().joinToString("") { "%02x".format(it) }
  }
  private fun digest(bytes: ByteArray) =
    MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

  @Synchronized
  fun commit(doc: ScanDoc, source: File, folder: File?, afterPublication: () -> Unit = {}): ScanDoc {
    val journal = directory(doc.id)
    if (File(journal, "record.json").exists()) {
      check(recover(doc.id)) { "An earlier scan export needs recovery." }
    }
    val root = rootFolder().canonicalFile
    val targetDir = (folder ?: root).canonicalFile
    require(targetDir.isDirectory && (targetDir == root || targetDir.parentFile == root)) { "Invalid destination." }
    val base = cleanName(doc.name).ifEmpty { "document" }
    var number = 1
    var target: File
    do {
      val suffix = if (number == 1) "" else " (${number})"
      target = File(targetDir, "$base$suffix.pdf")
      number++
    } while (target.exists())
    val relative = target.relativeTo(root).invariantSeparatorsPath
    require(safeDriveDocument(root, relative) == target.canonicalFile)
    check(journal.isDirectory || journal.mkdirs() || journal.isDirectory)
    val staged = File(journal, "output.pdf")
    atomicPrivateWrite(staged) { output -> source.inputStream().use { it.copyTo(output) } }
    val next = doc.copy(
      modified = System.currentTimeMillis(),
      pdf = PdfRef(target.path, target.name),
      saved = SavedScan(doc.name, doc.pages),
    )
    val previous = metadata(doc.id).takeIf { it.isFile }?.digest()
    val record = ScanExportRecord(relativeTarget = relative, outputSha256 = staged.digest(),
      previousMetadataSha256 = previous, next = next)
    atomicPrivateWrite(File(journal, "record.json")) {
      it.write(json.encodeToString(record).toByteArray(Charsets.UTF_8))
    }
    finish(doc.id, record, afterPublication)
    source.delete()
    return next
  }

  @Synchronized
  fun recover(id: String): Boolean {
    val recordFile = File(directory(id), "record.json")
    if (!recordFile.exists()) return true
    return try {
      val record = json.decodeFromString<ScanExportRecord>(recordFile.readText())
      finish(id, record) {}
      true
    } catch (_: Exception) {
      // Keep all transaction files and the existing draft on conflict or I/O failure.
      false
    }
  }

  @Synchronized
  fun hasPending(id: String): Boolean = File(directory(id), "record.json").isFile

  /**
   * Explicit conflict resolution: retain the current draft and keep the pending PDF
   * as a separate document. Archive the journal rather than discard its evidence.
   */
  @Synchronized
  fun keepCurrentDraft(id: String) {
    val journal = directory(id)
    val record = json.decodeFromString<ScanExportRecord>(File(journal, "record.json").readText())
    require(record.version == 1 && record.next.id == id)
    val target = safeDriveDocument(rootFolder(), record.relativeTarget)
    val staged = File(journal, "output.pdf")
    if (!target.isFile || target.digest() != record.outputSha256) {
      check(staged.isFile && staged.digest() == record.outputSha256) { "The pending PDF is damaged." }
      publishDocument(rootFolder(), record.next.name + " recovered", "pdf") { output ->
        staged.inputStream().use { it.copyTo(output) }
      }
    }
    val archive = File(appContext.filesDir, "scan-export-conflicts")
    check(archive.isDirectory || archive.mkdirs() || archive.isDirectory)
    val archived = File(archive, id + "-" + java.util.UUID.randomUUID())
    Os.rename(journal.path, archived.path)
  }

  private fun finish(id: String, record: ScanExportRecord, afterPublication: () -> Unit) {
    require(record.version == 1 && record.next.id == id) { "Invalid scan transaction." }
    val journal = directory(id)
    val staged = File(journal, "output.pdf")
    val target = safeDriveDocument(rootFolder(), record.relativeTarget)
    val pdf = requireNotNull(record.next.pdf)
    require(pdf.path == target.path && pdf.name == target.name)
    val meta = metadata(id)
    val nextBytes = json.encodeToString(record.next).toByteArray(Charsets.UTF_8)
    val nextDigest = digest(nextBytes)
    val current = meta.takeIf { it.isFile }?.digest()
    check(current == record.previousMetadataSha256 || current == nextDigest) { "A newer draft exists." }
    if (!target.exists()) {
      check(staged.isFile && staged.digest() == record.outputSha256) { "Scan export is incomplete." }
      // Android SELinux may forbid hard links even within app-private storage.
      // All local publishers share this monitor; the staged copy remains recoverable.
      atomicPrivateWrite(target) { output -> staged.inputStream().use { it.copyTo(output) } }
    }
    check(target.isFile && target.digest() == record.outputSha256) { "Scan export conflicts with another document." }
    afterPublication()
    if (current != nextDigest) atomicPrivateWrite(meta) { it.write(nextBytes) }
    // Clear the intent only after both commits. If cleanup is interrupted, replay is safe.
    if (File(journal, "record.json").delete()) {
      staged.delete()
      journal.delete()
    }
  }
}
