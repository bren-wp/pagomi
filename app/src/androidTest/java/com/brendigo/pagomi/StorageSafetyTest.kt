package com.brendigo.pagomi

import androidx.core.content.FileProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.assertThrows
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class StorageSafetyTest {
  @Before fun setup() {
    appContext = InstrumentationRegistry.getInstrumentation().targetContext
  }

  @Test fun dotDirectoryNamesCannotEscapeStorage() {
    assertEquals("", cleanName("."))
    assertEquals("", cleanName(" .. "))
    assertEquals("a_b", cleanName("a/b"))
  }

  @Test fun outsideFileCannotBeMovedRenamedOrDeleted() {
    val source = File.createTempFile("storage-safety-", ".pdf", appContext.cacheDir)
    val original = byteArrayOf(1, 2, 3, 4)
    source.writeBytes(original)
    try {
      val saved = Saved(source.name, source.path, source.length(), source.lastModified())
      assertEquals(saved, renameFile(saved, "renamed"))
      moveFileToRoot(source.path)
      removeFile(source.path)
      assertTrue(source.isFile)
      assertTrue(source.readBytes().contentEquals(original))
      assertTrue(listFiles(appContext.cacheDir.path).isEmpty())
      assertThrows(IllegalArgumentException::class.java) {
        saveBytes("storage-safety", "pdf", original, appContext.cacheDir.path)
      }
    } finally {
      source.delete()
    }
  }

  @Test fun providerOnlyExposesDocumentAndTransferDirectories() {
    val authority = "${appContext.packageName}.files"
    val allowed = listOf(rootFolder(), File(appContext.cacheDir, "preview"),
      File(appContext.cacheDir, "picked"), File(appContext.cacheDir, "drive"))
    val denied = listOf(appContext.filesDir, appContext.cacheDir,
      File(appContext.filesDir, "scans"), File(appContext.filesDir, "signature"),
      File(appContext.filesDir, "sign-images"))
    for (dir in allowed + denied) {
      check(dir.exists() || dir.mkdirs())
      val file = File.createTempFile("provider-test-", ".pdf", dir)
      try {
        file.writeBytes(byteArrayOf(1, 2, 3))
        if (dir in allowed) {
          val uri = FileProvider.getUriForFile(appContext, authority, file)
          assertEquals("content", uri.scheme)
          val bytes = appContext.contentResolver.openInputStream(uri)?.use { it.readBytes() }
          assertTrue(bytes?.contentEquals(byteArrayOf(1, 2, 3)) == true)
        } else {
          assertThrows(IllegalArgumentException::class.java) {
            FileProvider.getUriForFile(appContext, authority, file)
          }
        }
      } finally {
        file.delete()
      }
    }
  }

  @Test fun failedDocumentWriteDoesNotPublishPartialFile() {
    val name = "failed-${UUID.randomUUID()}"
    assertThrows(java.io.IOException::class.java) {
      publishDocument(rootFolder(), name, "pdf") {
        it.write(byteArrayOf(1, 2, 3))
        throw java.io.IOException("simulated write failure")
      }
    }
    assertFalse(File(rootFolder(), "$name.pdf").exists())
  }

  @Test fun concurrentDocumentSavesNeverOverwrite() {
    val name = "collision-${UUID.randomUUID()}"
    val pool = java.util.concurrent.Executors.newFixedThreadPool(4)
    val jobs = (1..8).map { value ->
      pool.submit<File> { publishDocument(rootFolder(), name, "pdf") { it.write(value) } }
    }
    try {
      val results = jobs.map { it.get(30, java.util.concurrent.TimeUnit.SECONDS) }
      assertEquals(8, results.map { it.name }.toSet().size)
      assertEquals((1..8).toList(), results.map { it.readBytes().single().toInt() }.sorted())
    } finally {
      pool.shutdownNow()
      rootFolder().listFiles()?.filter { it.name.startsWith(name) }?.forEach { it.delete() }
    }
  }

  @Test fun failedDownloadReplacementKeepsOriginalBytes() {
    val dest = File.createTempFile("download-original-", ".pdf", rootFolder())
    try {
      dest.writeBytes(byteArrayOf(7, 8, 9))
      val missing = File(appContext.cacheDir, "missing-${UUID.randomUUID()}.pdf")
      assertThrows(java.io.IOException::class.java) { replaceDownloadedDocument(missing, dest) }
      assertTrue(dest.readBytes().contentEquals(byteArrayOf(7, 8, 9)))
      val source = File.createTempFile("download-new-", ".pdf", appContext.cacheDir)
      try {
        source.writeBytes(byteArrayOf(3, 4))
        replaceDownloadedDocument(source, dest)
        assertTrue(dest.readBytes().contentEquals(byteArrayOf(3, 4)))
      } finally { source.delete() }
    } finally { dest.delete() }
  }

  @Test fun driveNamesCannotEscapeDocumentRoot() {
    for (name in listOf("../private.pdf", "/absolute.pdf", "folder/../../private.pdf", "folder//file.pdf", "folder/../file.pdf", "folder/ bad.pdf", "folder\\\\name.pdf")) {
      assertThrows(IllegalArgumentException::class.java) { safeDriveDocument(rootFolder(), name) }
    }
    assertEquals(File(rootFolder(), "folder/report.pdf").canonicalFile,
      safeDriveDocument(rootFolder(), "folder/report.pdf"))
  }

  @Test fun interruptedMetadataWritePreservesLastCommittedState() {
    val file = File.createTempFile("metadata-", ".json", appContext.filesDir)
    try {
      atomicPrivateWrite(file) { it.write("previous".toByteArray()) }
      assertThrows(java.io.IOException::class.java) {
        atomicPrivateWrite(file) {
          it.write("incomplete".toByteArray())
          throw java.io.IOException("simulated failure")
        }
      }
      assertEquals("previous", file.readText())
      atomicPrivateWrite(file) { it.write("updated".toByteArray()) }
      assertEquals("updated", file.readText())
    } finally { file.delete() }
  }

  @Test fun savedScanMetadataSurvivesReload() {
    val doc = newDoc()
    try {
      saveDoc(doc)
      assertEquals(doc.id, loadDoc(doc.id)?.id)
      val revised = doc.copy(name = "Revised scan")
      saveDoc(revised)
      assertEquals(revised.name, loadDoc(doc.id)?.name)
    } finally { deleteDoc(doc.id) }
  }

  @Test fun scanIdCannotEscapePrivateScanDirectory() {
    assertEquals(null, loadDoc("../drive-backup.json"))
    assertThrows(IllegalArgumentException::class.java) {
      saveDoc(newDoc().copy(id = "../outside"))
    }
  }

  @Test fun interruptedScanPublicationRecoversMetadataWithoutDuplicateOutput() {
    val doc = newDoc().copy(name = "journal-${UUID.randomUUID()}")
    val source = File.createTempFile("journal-test-", ".pdf", appContext.cacheDir)
    try {
      source.writeBytes(byteArrayOf(1, 2, 3, 4))
      saveDoc(doc)
      assertThrows(java.io.IOException::class.java) {
        ScanExportJournal.commit(doc, source, null) { throw java.io.IOException("interrupted after publication") }
      }
      val recovered = loadDoc(doc.id)!!
      val output = File(recovered.pdf!!.path)
      assertTrue(output.readBytes().contentEquals(byteArrayOf(1, 2, 3, 4)))
      assertEquals(recovered.pdf, loadDoc(doc.id)?.pdf)
      assertEquals(1, rootFolder().listFiles()?.count { it.name.startsWith(doc.name) })
    } finally {
      source.delete()
      rootFolder().listFiles()?.filter { it.name.startsWith(doc.name) }?.forEach { it.delete() }
      deleteDoc(doc.id)
      File(appContext.filesDir, "scan-export-journal/${doc.id}").deleteRecursively()
    }
  }

  @Test fun scanRecoveryDoesNotOverwriteNewerDraft() {
    val doc = newDoc().copy(name = "journal-conflict-${UUID.randomUUID()}")
    val source = File.createTempFile("journal-test-", ".pdf", appContext.cacheDir)
    try {
      source.writeBytes(byteArrayOf(5, 6, 7))
      saveDoc(doc)
      assertThrows(java.io.IOException::class.java) {
        ScanExportJournal.commit(doc, source, null) { throw java.io.IOException("interrupted") }
      }
      saveDoc(doc.copy(name = "Newer draft"))
      assertFalse(ScanExportJournal.recover(doc.id))
      assertEquals("Newer draft", loadDoc(doc.id)?.name)
      assertTrue(File(rootFolder(), "${doc.name}.pdf").isFile)
    } finally {
      source.delete()
      rootFolder().listFiles()?.filter { it.name.startsWith(doc.name) }?.forEach { it.delete() }
      deleteDoc(doc.id)
      File(appContext.filesDir, "scan-export-journal/${doc.id}").deleteRecursively()
    }
  }

  @Test fun streamingZipKeepsAllNamesUniqueAndFlat() {
    val source = File.createTempFile("zip-source-", ".pdf", appContext.cacheDir)
    try {
      source.writeBytes(byteArrayOf(1, 2, 3))
      val output = java.io.ByteArrayOutputStream()
      writeFileZip(listOf("a.pdf" to source, "2-a.pdf" to source, "a.pdf" to source, "../unsafe.pdf" to source), output)
      val names = mutableListOf<String>()
      java.util.zip.ZipInputStream(output.toByteArray().inputStream()).use { zip ->
        while (true) {
          val entry = zip.nextEntry ?: break
          names.add(entry.name)
          assertTrue(zip.readBytes().contentEquals(byteArrayOf(1, 2, 3)))
          zip.closeEntry()
        }
      }
      assertEquals(4, names.toSet().size)
      assertTrue(names.none { '/' in it || '\\' in it })
    } finally { source.delete() }
  }

  @Test fun inputBudgetRejectsOversizedDocumentBeforeAllocation() {
    val source = File.createTempFile("budget-source-", ".pdf", appContext.cacheDir)
    try {
      source.writeBytes(byteArrayOf(1, 2, 3))
      assertThrows(UserError::class.java) { readBoundedInputs(listOf(Picked(source.name, source.path)), 2L) }
      assertEquals(3, readBoundedInputs(listOf(Picked(source.name, source.path)), 3L).single().bytes.size)
    } finally { source.delete() }
  }

  @Test fun missingFileRenameDoesNotPublishInventedPath() {
    val name = "missing-${UUID.randomUUID()}.pdf"
    val file = File(rootFolder(), name)
    val saved = Saved(name, file.path, 0, 0)
    assertFalse(file.exists())
    assertEquals(saved, renameFile(saved, "another-name"))
  }
}
