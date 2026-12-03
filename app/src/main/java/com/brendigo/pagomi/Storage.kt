package com.brendigo.pagomi

import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import java.io.File

// Outputs live in the app's files folder ("pagomi.", one level of folders) so they survive restarts; the cache can
// be purged by the OS. The same folder the Expo app used, so its files carry over.

data class Saved(val name: String, val path: String, val size: Long, val modified: Long)
data class Folder(val name: String, val path: String)

/** A file chosen as a tool's input: from the device (copied into the cache), from Files, or from Drive. */
@Serializable
data class Picked(val name: String, val path: String, val size: Long? = null)

object Store {
  /** Bumped on every change to saved files, so screens showing them read the folder again. */
  var version by mutableIntStateOf(0)
    private set

  fun changed() {
    version++
    syncSoon() // mirrored to Google Drive when sync is on
  }

  /** For changes sync itself made (downloads, deletions from Drive): show them, without syncing again. */
  fun refreshOnly() {
    version++
  }
}

private val BAD = Regex("[\\\\/:*?\"<>|]+")
fun cleanName(s: String) = s.replace(BAD, "_").trim().takeUnless { it == "." || it == ".." }.orEmpty()

fun rootFolder(): File = File(appContext.filesDir, "pagomi.").apply { mkdirs() }

fun createFolder(name: String): Folder = synchronized(ScanExportJournal) {
  val clean = cleanName(name).ifEmpty { "New Folder" }
  var d = File(rootFolder(), clean)
  var i = 2
  while (d.exists()) d = File(rootFolder(), "$clean (${i++})")
  check(d.mkdirs() && d.isDirectory) { "Could not create folder." }
  Store.changed()
  Folder(d.name, d.path)
}

fun listFolders(): List<Folder> = rootFolder().listFiles()?.filter { it.isDirectory }?.map { Folder(it.name, it.path) }
  ?.sortedBy { it.name.lowercase() } ?: emptyList()

fun renameFolder(path: String, newName: String): Unit = synchronized(ScanExportJournal) {
  val clean = cleanName(newName)
  val d = File(path)
  if (clean.isEmpty() || !insideRoot(path) || !d.isDirectory || d.name == clean) return@synchronized
  val target = File(rootFolder(), clean)
  if (target.exists()) return@synchronized // avoid collision with an existing folder
  if (d.renameTo(target)) relinkFolder(d.path, target.path)
  Store.changed()
}

private fun insideRoot(path: String) = runCatching { File(path).canonicalPath.startsWith(rootFolder().canonicalPath + File.separator) }.getOrDefault(false)

private fun outputDirectory(path: String?): File {
  val root = rootFolder()
  if (path == null) return root
  val dir = File(path)
  require(dir.canonicalFile == root.canonicalFile || (insideRoot(path) && dir.canonicalFile.parentFile == root.canonicalFile && dir.isDirectory)) { "Invalid destination folder." }
  return dir
}

// Only ever deletes inside the app's "pagomi." folder: never a file the user picked from their own storage.
fun removeFolder(path: String): Unit = synchronized(ScanExportJournal) {
  if (!insideRoot(path)) return@synchronized
  File(path).deleteRecursively()
  Store.changed()
}

fun removeFile(path: String): Unit = synchronized(ScanExportJournal) {
  if (!insideRoot(path)) return@synchronized
  File(path).delete()
  Store.changed()
}

fun clearFiles(): Unit = synchronized(ScanExportJournal) {
  rootFolder().deleteRecursively()
  rootFolder()
  Store.changed()
}

// Never overwrites: "Report-merged.pdf" becomes "Report-merged (2).pdf" if taken.
private fun freeFile(base: String, ext: String, dir: File = rootFolder()): File {
  dir.mkdirs()
  val clean = cleanName(base).ifEmpty { "document" }
  var f = File(dir, "$clean.$ext")
  var i = 2
  while (f.exists()) f = File(dir, "$clean (${i++}).$ext")
  return f
}

private fun moveInto(f: File, dir: File): File {
  val dot = f.name.lastIndexOf('.')
  val target = freeFile(if (dot > 0) f.name.substring(0, dot) else f.name, if (dot > 0) f.name.substring(dot + 1) else "pdf", dir)
  check(f.renameTo(target)) { "Couldn't move the document safely." }
  return target
}

fun moveFile(path: String, folderPath: String): Unit = synchronized(ScanExportJournal) {
  val f = File(path).takeIf { insideRoot(path) && it.isFile } ?: return@synchronized
  val dir = outputDirectory(folderPath)
  if (f.parentFile?.canonicalFile == dir.canonicalFile) return@synchronized
  relinkPdf(path, moveInto(f, dir).toSaved()) // a scan's PDF stays linked to its scan wherever it goes
  Store.changed()
}

fun moveFileToRoot(path: String) = moveFile(path, rootFolder().path)

private fun File.toSaved() = Saved(name, path, length(), lastModified())

fun saveBytes(base: String, ext: String, bytes: ByteArray, folder: String? = null): Saved {
  val f = publishDocument(outputDirectory(folder), base, ext) { it.write(bytes) }
  Store.changed()
  return f.toSaved()
}

/** saveBytes() for output already written to the cache: moved in under a free name. */
fun adoptTemp(tmp: File, base: String, ext: String, folder: String? = null): Saved {
  val f = publishDocument(outputDirectory(folder), base, ext) { output -> tmp.inputStream().use { it.copyTo(output) } }
  tmp.delete()
  Store.changed()
  return f.toSaved()
}

/** Keeps the extension; a name that's taken gets " (2)" like any save. Returns the file under its new name. */
fun renameFile(f: Saved, newName: String): Saved = synchronized(ScanExportJournal) {
  val ext = f.name.substringAfterLast('.', "pdf")
  val base = newName.trim().replace(Regex("\\.$ext$", RegexOption.IGNORE_CASE), "")
  if (base.isEmpty() || "$base.$ext" == f.name) return@synchronized f
  val src = File(f.path)
  if (!insideRoot(f.path) || !src.isFile) return@synchronized f
  val dest = freeFile(base, ext, src.parentFile ?: rootFolder())
  if (!src.renameTo(dest)) return@synchronized f
  Store.changed() // Drive sync spots the same content under a new name and renames it there too
  dest.toSaved()
}

fun listFiles(folder: String? = null): List<Saved> {
  // A folder can be removed by synchronization while its screen is open.
  val dir = runCatching { outputDirectory(folder) }.getOrNull() ?: return emptyList()
  return dir.listFiles()?.filter { it.isFile }?.map { it.toSaved() }?.sortedByDescending { it.modified } ?: emptyList()
}

/** Every file across the root and all folders (for global search), newest first. */
fun listAllFiles(): List<Saved> = (listFiles() + listFolders().flatMap { listFiles(it.path) }).sortedByDescending { it.modified }

/** Preview outputs live in the cache and are pruned, so nothing lands in Files until the user runs the tool. */
fun saveTemp(name: String, bytes: ByteArray): File {
  val d = File(appContext.cacheDir, "preview").apply { mkdirs() }
  // Older previews are pruned, not wiped: the part the user is still reading in their PDF app must not vanish.
  d.listFiles()?.sortedByDescending { it.lastModified() }?.drop(6)?.forEach { it.delete() }
  return File(d, "${System.currentTimeMillis()}-${cleanName(name)}").apply { writeBytes(bytes) }
}

private val MIME = mapOf(
  "pdf" to "application/pdf", "zip" to "application/zip", "jpg" to "image/jpeg",
  "docx" to "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
)

fun mimeOf(name: String) = MIME[name.substringAfterLast('.', "").lowercase()] ?: "application/octet-stream"

private fun contentUri(file: File): Uri = FileProvider.getUriForFile(appContext, "${appContext.packageName}.files", file)

/** Shares through the system sheet. */
fun share(path: String, name: String = File(path).name) {
  val send = Intent(Intent.ACTION_SEND).apply {
    type = mimeOf(name)
    putExtra(Intent.EXTRA_STREAM, contentUri(File(path)))
    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
  }
  val ctx = hostActivity ?: appContext
  ctx.startActivity(Intent.createChooser(send, null).apply { if (ctx === appContext) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) })
}

/** PDFs open in the app's own viewer where the phone supports it; everything else goes to the phone's app for it. */
fun openFile(path: String, name: String = File(path).name) {
  val inApp = Viewer.open
  if (name.lowercase().endsWith(".pdf") && Viewer.supported && inApp != null) return inApp(path, name)
  openExternally(path, name)
}

/** Hands the file to whichever app the phone uses for its type. ZIPs (and phones with no PDF app) get the share sheet. */
fun openExternally(path: String, name: String = File(path).name) {
  if (name.lowercase().endsWith(".zip")) return share(path, name)
  val view = Intent(Intent.ACTION_VIEW).apply {
    setDataAndType(contentUri(File(path)), mimeOf(name))
    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
  }
  val ctx = hostActivity ?: appContext
  try {
    ctx.startActivity(view.apply { if (ctx === appContext) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) })
  } catch (_: ActivityNotFoundException) {
    share(path, name)
  }
}

fun openUrl(url: String) {
  try {
    hostActivity?.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
  } catch (_: ActivityNotFoundException) {}
}

fun shareText(text: String) {
  hostActivity?.startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).apply { type = "text/plain"; putExtra(Intent.EXTRA_TEXT, text) }, null))
}

private fun displayName(uri: Uri): String? = try {
  appContext.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
    if (c.moveToFirst()) c.getString(0) else null
  }
} catch (_: Exception) {
  null
}

/** Copies a picked document into the cache, so tools read an ordinary file however the picker handed it over. */
private fun copyIn(uri: Uri, fallback: String): Picked? {
  val name = displayName(uri) ?: fallback
  val dir = File(appContext.cacheDir, "picked/${System.nanoTime()}").apply { mkdirs() }
  val out = File(dir, cleanName(name).ifEmpty { fallback })
  return try {
    appContext.contentResolver.openInputStream(uri)?.use { input -> out.outputStream().use { input.copyTo(it) } } ?: return null
    Picked(name, out.path, out.length())
  } catch (_: Exception) {
    null
  }
}

/** A PDF another app handed to us ("Open with", Share): set by MainActivity, shown in the viewer once the app is up. */
object Incoming {
  var uri by androidx.compose.runtime.mutableStateOf<Uri?>(null)
}

suspend fun importIncoming(uri: Uri): Picked? = withContext(Dispatchers.IO) { copyIn(uri, "document.pdf") }

/** The system document picker for PDFs. Empty when closed. */
suspend fun pickPdfs(multi: Boolean): List<Picked> {
  val types = arrayOf("application/pdf")
  val uris = if (multi) awaitResult(ActivityResultContracts.OpenMultipleDocuments(), types)
  else listOfNotNull(awaitResult(ActivityResultContracts.OpenDocument(), types))
  return withContext(Dispatchers.IO) { uris.mapNotNull { copyIn(it, "document.pdf") } } // a big PDF must not copy on the main thread
}

/** The system photo picker. Empty when closed. */
suspend fun pickImages(multi: Boolean): List<Picked> {
  val req = PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)
  val uris = if (multi) awaitResult(ActivityResultContracts.PickMultipleVisualMedia(), req)
  else listOfNotNull(awaitResult(ActivityResultContracts.PickVisualMedia(), req))
  return withContext(Dispatchers.IO) { uris.mapNotNull { copyIn(it, "image.jpg") } }
}

fun mimeOfPicked(path: String): String? = try {
  val head = File(path).inputStream().use { s -> ByteArray(4).also { s.read(it) } }
  when {
    head[0] == 0x89.toByte() && head[1] == 'P'.code.toByte() -> "image/png"
    head[0] == 0xFF.toByte() && head[1] == 0xD8.toByte() -> "image/jpeg"
    else -> null
  }
} catch (_: Exception) {
  null
}

/**
 * Copies a saved file to a folder the user picks (Downloads, an SD card…). Returns that folder's name, or "" if the
 * picker was closed. Android adds " (1)" itself when the name is taken there.
 */
suspend fun saveToDevice(f: Saved): String {
  val tree = awaitResult(ActivityResultContracts.OpenDocumentTree(), null) ?: return ""
  val cr = appContext.contentResolver
  val parent = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
  withContext(Dispatchers.IO) {
    val doc = DocumentsContract.createDocument(cr, parent, mimeOf(f.name), f.name) ?: error("Couldn't save there. Pick another folder.")
    try {
      val stream = cr.openOutputStream(doc) ?: error("Couldn’t open the destination document.")
      stream.use { out -> File(f.path).inputStream().use { it.copyTo(out) } }
    } catch (e: Exception) {
      runCatching { DocumentsContract.deleteDocument(cr, doc) }
      throw e
    }
  }
  return Uri.decode(tree.toString()).split('/', ':').lastOrNull { it.isNotEmpty() } ?: "your folder" // …/tree/primary:Download -> Download
}

/** Save as Word doc / Save as JPEG: converted, then moved in next to the PDF (not synced: Drive sync is PDFs only). */
fun exportAs(pdf: Saved, toWord: Boolean): Saved {
  val tmp = if (toWord) pdfToDocx(pdf.path) else pdfToJpeg(pdf.path)
  val dir = File(pdf.path).parentFile ?: rootFolder()
  val f = publishDocument(outputDirectory(dir.path), pdf.name.replace(Regex("\\.pdf$", RegexOption.IGNORE_CASE), ""), tmp.extension) { output -> tmp.inputStream().use { it.copyTo(output) } }
  tmp.delete()
  Store.changed()
  return f.toSaved()
}
