package com.slothspeak.tools

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.Base64

class MediaStorageTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var filesDir: File
    private lateinit var storage: MediaStorage

    @Before
    fun setUp() {
        filesDir = tempFolder.newFolder("files")
        storage = MediaStorage(filesDir)
    }

    @Test
    fun saveBase64Image_savesPngJpegWebpAndGifAndResolvesCorrectly() {
        val payload = byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8)
        val encoded = Base64.getEncoder().encodeToString(payload)

        val cases = listOf(
            "image/png" to "png",
            "image/jpeg" to "jpg",
            "image/jpg" to "jpg",
            "image/webp" to "webp",
            "image/gif" to "gif"
        )

        for ((mime, expectedExt) in cases) {
            val relPath = storage.saveBase64Image(42L, encoded, mime)
            assertNotNull("Expected non-null path for $mime", relPath)
            assertTrue(relPath!!.startsWith("media/42/"))
            assertTrue(relPath.endsWith(".$expectedExt"))

            val resolved = storage.resolveFile(relPath)
            assertNotNull(resolved)
            assertTrue(resolved!!.exists())
            assertArrayEquals(payload, resolved.readBytes())
        }
    }

    @Test
    fun saveBase64Image_supportsDataUriPrefixUrlSafeAndWrappedWhitespace() {
        val payload = "hello-slothspeak-media".toByteArray()
        val urlSafe = Base64.getUrlEncoder().withoutPadding().encodeToString(payload)
        val wrapped = urlSafe.chunked(4).joinToString("\n ")

        val relPath = storage.saveBase64Image(7L, "data:image/png;base64,$wrapped", null)
        assertNotNull(relPath)
        assertTrue(relPath!!.endsWith(".png"))
        assertArrayEquals(payload, storage.resolveFile(relPath)!!.readBytes())
    }

    @Test
    fun saveBase64Image_rejectsUnsupportedMimeInvalidBase64AndNegativeConversationId() {
        val validBase64 = Base64.getEncoder().encodeToString(byteArrayOf(1, 2, 3))

        assertNull(storage.saveBase64Image(1L, validBase64, "image/svg+xml"))
        assertNull(storage.saveBase64Image(1L, validBase64, "text/plain"))
        assertNull(storage.saveBase64Image(1L, validBase64, null))
        assertNull(storage.saveBase64Image(-1L, validBase64, "image/png"))
        assertNull(storage.saveBase64Image(1L, "not!valid!base64!", "image/png"))
        assertNull(storage.saveBase64Image(1L, "   ", "image/png"))
    }

    @Test
    fun saveBase64Image_rejectsOversizedPayloadWithoutWritingToDisk() {
        val oversized = ByteArray(MediaStorage.MAX_DECODED_BYTES + 1) { 7 }
        val encoded = Base64.getEncoder().encodeToString(oversized)

        val result = storage.saveBase64Image(99L, encoded, "image/png")
        assertNull(result)
        val dir = File(filesDir, "media/99")
        assertTrue(!dir.exists() || dir.listFiles().isNullOrEmpty())
    }

    @Test
    fun resolveFile_rejectsPathTraversalAndAbsolutePaths() {
        val outsideSecret = File(filesDir, "secret.txt").apply { writeText("secret") }
        assertTrue(outsideSecret.exists())

        assertNull(storage.resolveFile(""))
        assertNull(storage.resolveFile("   "))
        assertNull(storage.resolveFile("/etc/passwd"))
        assertNull(storage.resolveFile(outsideSecret.absolutePath))
        assertNull(storage.resolveFile("secret.txt"))
        assertNull(storage.resolveFile("media"))
        assertNull(storage.resolveFile("media/"))
        assertNull(storage.resolveFile("media/../secret.txt"))
        assertNull(storage.resolveFile("media/1/../../secret.txt"))
        assertNull(storage.resolveFile("media/1/./file.png"))
        assertNull(storage.resolveFile("media\\1\\file.png"))
        assertNull(storage.resolveFile("media/1/file.png\u0000.jpg"))
    }

    @Test
    fun deleteConversationMedia_removesOnlyTargetConversationDirectory() {
        val encoded = Base64.getEncoder().encodeToString(byteArrayOf(9, 8, 7))
        val path1 = storage.saveBase64Image(1L, encoded, "image/png")!!
        val path2 = storage.saveBase64Image(2L, encoded, "image/jpeg")!!

        val file1 = storage.resolveFile(path1)!!
        val file2 = storage.resolveFile(path2)!!
        assertTrue(file1.exists())
        assertTrue(file2.exists())

        assertTrue(storage.deleteConversationMedia(1L))
        assertFalse(file1.exists())
        assertFalse(File(filesDir, "media/1").exists())
        assertTrue(file2.exists())

        // Deleting a missing directory is a clean no-op returning true.
        assertTrue(storage.deleteConversationMedia(999L))
        assertFalse(storage.deleteConversationMedia(-1L))
    }

    @Test
    fun deleteAllMedia_removesEntireMediaRootAndPreservesSiblingFiles() {
        val encoded = Base64.getEncoder().encodeToString(byteArrayOf(4, 5, 6))
        val path1 = storage.saveBase64Image(10L, encoded, "image/png")!!
        val path2 = storage.saveBase64Image(20L, encoded, "image/webp")!!
        val audioFile = File(File(filesDir, "audio").apply { mkdirs() }, "clip.wav").apply {
            writeBytes(byteArrayOf(1, 2))
        }

        assertTrue(storage.resolveFile(path1)!!.exists())
        assertTrue(storage.resolveFile(path2)!!.exists())

        assertTrue(storage.deleteAllMedia())
        assertFalse(File(filesDir, MediaStorage.MEDIA_DIR_NAME).exists())
        assertTrue("Non-media directories must remain untouched", audioFile.exists())

        // Deleting when media root does not exist is a clean no-op returning true.
        assertTrue(storage.deleteAllMedia())
    }
}
