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

  @Test fun missingFileRenameDoesNotPublishInventedPath() {
    val name = "missing-${UUID.randomUUID()}.pdf"
    val file = File(rootFolder(), name)
    val saved = Saved(name, file.path, 0, 0)
    assertFalse(file.exists())
    assertEquals(saved, renameFile(saved, "another-name"))
  }
}
