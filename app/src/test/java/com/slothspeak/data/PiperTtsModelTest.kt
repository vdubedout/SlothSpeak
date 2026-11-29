package com.slothspeak.data

import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.apache.commons.compress.archivers.tar.TarConstants
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException

/**
 * Catalog, layout resolution and archive-extraction tests for the on-demand
 * Piper voices (issue #17). Pure JVM: the manager takes a root [File], so no
 * Android storage or network is involved.
 *
 * The download itself is exercised on-device (real 20 MB archives); here the
 * extraction of a real `.tar.bz2` and its zip-slip guard are covered.
 */
class PiperTtsModelTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun manager(root: File = File(tempFolder.root, "piper")) = PiperTtsModelManager(root)

    // --- Catalog integrity ---

    @Test
    fun catalog_hasEnglishAndFrenchVoicesWithVerifiedArchives() {
        assertEquals(2, PiperTtsModel.voices.size)

        val english = PiperTtsModel.ENGLISH_VOICE
        assertEquals(PiperLanguage.EN, english.language)
        assertEquals("en_US-lessac-medium-int8", english.id)
        assertEquals(
            "https://github.com/k2-fsa/sherpa-onnx/releases/download/tts-models/" +
                "vits-piper-en_US-lessac-medium-int8.tar.bz2",
            english.archiveUrl
        )
        assertEquals(20_969_179L, english.archiveBytes)
        assertEquals(20L, english.sizeMb)
        assertEquals("vits-piper-en_US-lessac-medium-int8.tar.bz2", english.archiveName)
        // espeak-ng voice for the piper-phonemize frontend.
        assertEquals("en-us", english.phonemizerVoice)

        val french = PiperTtsModel.FRENCH_VOICE
        assertEquals(PiperLanguage.FR, french.language)
        assertEquals("fr_FR-siwis-medium-int8", french.id)
        assertEquals(
            "https://github.com/k2-fsa/sherpa-onnx/releases/download/tts-models/" +
                "vits-piper-fr_FR-siwis-medium-int8.tar.bz2",
            french.archiveUrl
        )
        assertEquals(20_914_888L, french.archiveBytes)
        assertEquals(20L, french.sizeMb)
        assertEquals("fr-fr", french.phonemizerVoice)
    }

    @Test
    fun catalog_idsAreUnique_andLookupWorks() {
        val ids = PiperTtsModel.voices.map { it.id }
        assertEquals(ids.size, ids.toSet().size)

        assertEquals(PiperTtsModel.ENGLISH_VOICE, PiperTtsModel.voice(ids[0]))
        assertEquals(PiperTtsModel.FRENCH_VOICE, PiperTtsModel.voice(ids[1]))
        assertNull(PiperTtsModel.voice("de_DE-unknown"))
        assertEquals(PiperTtsModel.ENGLISH_VOICE, PiperTtsModel.voiceFor(PiperLanguage.EN))
        assertEquals(PiperTtsModel.FRENCH_VOICE, PiperTtsModel.voiceFor(PiperLanguage.FR))
    }

    @Test
    fun languageMode_matchesVoiceIds_andResolvesOverrides() {
        assertEquals(PiperLanguage.EN.id, PiperTtsLanguage.ENGLISH)
        assertEquals(PiperLanguage.FR.id, PiperTtsLanguage.FRENCH)
        // Auto keeps the detected language; explicit modes win.
        assertEquals(PiperLanguage.FR, PiperTtsLanguage.resolve("auto", PiperLanguage.FR))
        assertEquals(PiperLanguage.EN, PiperTtsLanguage.resolve("auto", PiperLanguage.EN))
        assertEquals(PiperLanguage.EN, PiperTtsLanguage.resolve("en", PiperLanguage.FR))
        assertEquals(PiperLanguage.FR, PiperTtsLanguage.resolve("fr", PiperLanguage.EN))
        assertEquals("Auto", PiperTtsLanguage.label("auto"))
        assertEquals("Français", PiperTtsLanguage.label(PiperLanguage.FR.id))
    }

    // --- Voice layout resolution ---

    @Test
    fun resolveVoiceFiles_findsNestedModelTokensAndEspeakData() {
        val root = File(tempFolder.root, "piper")
        writeVoice(root, PiperTtsModel.ENGLISH_VOICE)

        val files = manager(root).resolveVoiceFiles(PiperTtsModel.ENGLISH_VOICE.id)

        assertNotNull(files)
        assertEquals(PiperTtsModel.ENGLISH_VOICE.id, files!!.voiceId)
        assertTrue(files.model.isFile)
        assertTrue(files.model.name.endsWith(".onnx"))
        assertTrue(files.tokens.isFile)
        assertEquals(PiperTtsModel.TOKENS_FILE, files.tokens.name)
        assertTrue(files.espeakDataDir.isDirectory)
        assertEquals(PiperTtsModel.ESPEAK_DATA_DIR, files.espeakDataDir.name)
        // The phonemizer voice travels with the files so the engine never has to
        // look the catalog up again.
        assertEquals("en-us", files.phonemizerVoice)
    }

    @Test
    fun resolveVoiceFiles_carriesTheFrenchPhonemizerVoice() {
        val root = File(tempFolder.root, "piper")
        writeVoice(root, PiperTtsModel.FRENCH_VOICE)

        val files = manager(root).resolveVoiceFiles(PiperTtsModel.FRENCH_VOICE.id)

        assertNotNull(files)
        assertEquals("fr-fr", files!!.phonemizerVoice)
    }

    @Test
    fun resolveVoiceFiles_prefersLargestOnnxAndIgnoresJsonSidecar() {
        val root = File(tempFolder.root, "piper")
        val dir = File(root, PiperTtsModel.ENGLISH_VOICE.id)
        dir.mkdirs()
        File(dir, "model.onnx.json").writeText("{}")
        File(dir, "model.onnx").writeBytes(ByteArray(2048))
        File(dir, "model.fp32.onnx").writeBytes(ByteArray(16))
        File(dir, PiperTtsModel.TOKENS_FILE).writeText("a 1\n")
        writeEspeakData(dir)

        val files = manager(root).resolveVoiceFiles(PiperTtsModel.ENGLISH_VOICE.id)

        assertNotNull(files)
        assertEquals("model.onnx", files!!.model.name)
    }

    @Test
    fun missingOrPartialVoice_isNotInstalled() {
        val root = File(tempFolder.root, "piper")
        val manager = manager(root)
        assertFalse(manager.isVoiceInstalled(PiperTtsModel.ENGLISH_VOICE.id))
        assertFalse(manager.isAnyVoiceInstalled())
        assertTrue(manager.installedVoices().isEmpty())

        // Voice directory without the model file.
        val dir = File(root, PiperTtsModel.FRENCH_VOICE.id)
        dir.mkdirs()
        File(dir, PiperTtsModel.TOKENS_FILE).writeText("a 1\n")
        writeEspeakData(dir)
        // Files are written behind the manager's back, so drop the cached scan.
        manager.invalidateCache()
        assertFalse(manager.isVoiceInstalled(PiperTtsModel.FRENCH_VOICE.id))

        // Model without tokens.
        File(dir, "model.onnx").writeBytes(ByteArray(16))
        File(dir, PiperTtsModel.TOKENS_FILE).delete()
        manager.invalidateCache()
        assertFalse(manager.isVoiceInstalled(PiperTtsModel.FRENCH_VOICE.id))

        // Empty espeak-ng-data is not usable either.
        File(dir, PiperTtsModel.TOKENS_FILE).writeText("a 1\n")
        File(dir, PiperTtsModel.ESPEAK_DATA_DIR).deleteRecursively()
        File(dir, PiperTtsModel.ESPEAK_DATA_DIR).mkdirs()
        manager.invalidateCache()
        assertFalse(manager.isVoiceInstalled(PiperTtsModel.FRENCH_VOICE.id))

        // Zero-byte model counts as missing.
        writeEspeakData(dir)
        File(dir, "model.onnx").writeBytes(ByteArray(0))
        manager.invalidateCache()
        assertFalse(manager.isVoiceInstalled(PiperTtsModel.FRENCH_VOICE.id))
    }

    // --- Installed-voice cache ---

    @Test
    fun installedVoiceIds_areCachedUntilInvalidated() {
        val root = File(tempFolder.root, "piper")
        val manager = manager(root)

        assertTrue("cold cache starts empty", manager.installedVoiceIds().isEmpty())

        // Files appearing behind the manager's back are not seen by the cache …
        writeVoice(root, PiperTtsModel.ENGLISH_VOICE)
        assertTrue("a cached miss must not rescan", manager.installedVoiceIds().isEmpty())

        // … until the cache is dropped explicitly.
        manager.invalidateCache()
        assertEquals(setOf(PiperTtsModel.ENGLISH_VOICE.id), manager.installedVoiceIds())
        // Every manager instance shares the process-wide cache for that root.
        assertTrue(manager(root).isVoiceInstalled(PiperTtsModel.ENGLISH_VOICE.id))
        assertTrue(manager(root).isAnyVoiceInstalled())
        assertEquals(listOf(PiperTtsModel.ENGLISH_VOICE), manager(root).installedVoices())
    }

    @Test
    fun installAndDeleteBookkeeping_updatesTheCacheWithoutRescanning() {
        val root = File(tempFolder.root, "piper")
        writeVoice(root, PiperTtsModel.ENGLISH_VOICE)
        val manager = manager(root)
        assertTrue(manager.isVoiceInstalled(PiperTtsModel.ENGLISH_VOICE.id))

        // What downloadVoice() does after a successful install: no file needed,
        // the cache must report it immediately for every manager instance.
        manager.updateInstalledCache(PiperTtsModel.FRENCH_VOICE.id, installed = true)
        assertTrue(manager.isVoiceInstalled(PiperTtsModel.FRENCH_VOICE.id))
        assertTrue(manager(root).isVoiceInstalled(PiperTtsModel.FRENCH_VOICE.id))
        assertEquals(2, manager.installedVoices().size)

        // What deleteVoice() does: the id disappears from the shared cache.
        manager.updateInstalledCache(PiperTtsModel.FRENCH_VOICE.id, installed = false)
        assertFalse(manager(root).isVoiceInstalled(PiperTtsModel.FRENCH_VOICE.id))
        assertTrue(manager(root).isVoiceInstalled(PiperTtsModel.ENGLISH_VOICE.id))
    }

    @Test
    fun updateInstalledCache_isANoOpBeforeTheFirstScan() {
        val root = File(tempFolder.root, "piper")
        writeVoice(root, PiperTtsModel.FRENCH_VOICE)
        val manager = manager(root)

        manager.updateInstalledCache(PiperTtsModel.ENGLISH_VOICE.id, installed = true)

        // Nothing was cached yet, so the first real lookup scans the disk instead
        // of trusting the half-populated entry.
        assertEquals(setOf(PiperTtsModel.FRENCH_VOICE.id), manager.installedVoiceIds())
    }

    @Test
    fun deleteVoice_andDeleteAll_refreshTheSharedCache() {
        val root = File(tempFolder.root, "piper")
        writeVoice(root, PiperTtsModel.ENGLISH_VOICE)
        writeVoice(root, PiperTtsModel.FRENCH_VOICE)
        val manager = manager(root)
        assertEquals(2, manager.installedVoices().size)

        manager.deleteVoice(PiperTtsModel.ENGLISH_VOICE.id)
        assertFalse(manager(root).isVoiceInstalled(PiperTtsModel.ENGLISH_VOICE.id))
        assertTrue(manager(root).isVoiceInstalled(PiperTtsModel.FRENCH_VOICE.id))

        manager.deleteAll()
        assertFalse(manager(root).isAnyVoiceInstalled())
        assertTrue(manager(root).installedVoices().isEmpty())
    }

    @Test
    fun installedVoices_listsOnlyCompleteVoices() {
        val root = File(tempFolder.root, "piper")
        writeVoice(root, PiperTtsModel.FRENCH_VOICE)
        File(root, PiperTtsModel.ENGLISH_VOICE.id).mkdirs()

        val manager = manager(root)

        assertEquals(
            listOf(PiperTtsModel.FRENCH_VOICE),
            manager.installedVoices()
        )
        assertTrue(manager.isAnyVoiceInstalled())
        assertFalse(manager.isVoiceInstalled(PiperTtsModel.ENGLISH_VOICE.id))
    }

    @Test
    fun deleteVoice_removesOnlyThatVoice() {
        val root = File(tempFolder.root, "piper")
        writeVoice(root, PiperTtsModel.ENGLISH_VOICE)
        writeVoice(root, PiperTtsModel.FRENCH_VOICE)
        val manager = manager(root)

        manager.deleteVoice(PiperTtsModel.ENGLISH_VOICE.id)

        assertFalse(manager.isVoiceInstalled(PiperTtsModel.ENGLISH_VOICE.id))
        assertTrue(manager.isVoiceInstalled(PiperTtsModel.FRENCH_VOICE.id))
        assertFalse(File(root, PiperTtsModel.ENGLISH_VOICE.id).exists())
    }

    @Test
    fun deleteVoice_cleansLeftoverPartialArchiveAndTempDir() {
        val root = File(tempFolder.root, "piper")
        writeVoice(root, PiperTtsModel.ENGLISH_VOICE)
        val part = File(
            root,
            "${PiperTtsModel.ENGLISH_VOICE.id}${PiperTtsModel.ARCHIVE_EXTENSION}.part"
        )
        part.writeBytes(ByteArray(8))
        val temp = File(root, "${PiperTtsModel.ENGLISH_VOICE.id}.tmp").apply { mkdirs() }

        manager(root).deleteVoice(PiperTtsModel.ENGLISH_VOICE.id)

        assertFalse(part.exists())
        assertFalse(temp.exists())
        assertFalse(File(root, PiperTtsModel.ENGLISH_VOICE.id).exists())
    }

    @Test
    fun deleteAll_removesEveryVoice() {
        val root = File(tempFolder.root, "piper")
        writeVoice(root, PiperTtsModel.ENGLISH_VOICE)
        writeVoice(root, PiperTtsModel.FRENCH_VOICE)
        val manager = manager(root)

        manager.deleteAll()

        assertFalse(manager.isAnyVoiceInstalled())
        assertFalse(root.exists())
    }

    // --- Archive extraction ---

    @Test
    fun extractTarBz2_unpacksNestedArchiveAndResolvesFiles() {
        val archive = File(tempFolder.root, "voice.tar.bz2")
        createArchive(
            archive,
            linkedMapOf(
                "vits-piper-en_US-lessac-medium-int8/" to null,
                "vits-piper-en_US-lessac-medium-int8/en_US-lessac-medium.onnx" to "model",
                "vits-piper-en_US-lessac-medium-int8/tokens.txt" to "a 1\n",
                "vits-piper-en_US-lessac-medium-int8/espeak-ng-data/" to null,
                "vits-piper-en_US-lessac-medium-int8/espeak-ng-data/phontab" to "data"
            )
        )
        val root = File(tempFolder.root, "piper")
        val dest = File(root, PiperTtsModel.ENGLISH_VOICE.id)

        PiperTtsModel.extractTarBz2(archive, dest)

        val files = manager(root).resolveVoiceFiles(PiperTtsModel.ENGLISH_VOICE.id)
        assertNotNull(files)
        assertTrue(files!!.model.isFile)
        assertEquals("model", files.model.readText())
        assertTrue(files.espeakDataDir.isDirectory)
        assertTrue(File(files.espeakDataDir, "phontab").isFile)
    }

    @Test
    fun extractTarBz2_rejectsParentTraversal() {
        val archive = File(tempFolder.root, "evil.tar.bz2")
        createArchive(archive, linkedMapOf("../escaped.txt" to "pwned"))
        val dest = File(tempFolder.root, "piper/evil-voice")

        val error = runCatching { PiperTtsModel.extractTarBz2(archive, dest) }.exceptionOrNull()

        assertTrue("expected IOException, got $error", error is IOException)
        assertFalse(File(tempFolder.root, "escaped.txt").exists())
        assertFalse(File(tempFolder.root, "piper/escaped.txt").exists())
    }

    @Test
    fun extractTarBz2_rejectsNestedTraversal() {
        val archive = File(tempFolder.root, "evil-nested.tar.bz2")
        createArchive(archive, linkedMapOf("voice/../../escaped.txt" to "pwned"))
        val dest = File(tempFolder.root, "piper/evil-voice")

        val error = runCatching { PiperTtsModel.extractTarBz2(archive, dest) }.exceptionOrNull()

        assertTrue("expected IOException, got $error", error is IOException)
        assertFalse(File(tempFolder.root, "escaped.txt").exists())
    }

    @Test
    fun extractTarBz2_absolutePathEntryNeverEscapesTarget() {
        val archive = File(tempFolder.root, "absolute.tar.bz2")
        val escapedPath = File(tempFolder.root, "slothspeak-piper-escape.txt")
        createArchive(archive, linkedMapOf(escapedPath.absolutePath to "pwned"))
        val dest = File(tempFolder.root, "piper/absolute-voice")

        val error = runCatching { PiperTtsModel.extractTarBz2(archive, dest) }.exceptionOrNull()

        // Depending on the tar header the name is either rejected by the guard
        // or already sanitised by the reader — it must never land at the
        // absolute path in any case.
        if (error != null) assertTrue("expected IOException, got $error", error is IOException)
        assertFalse(escapedPath.exists())
    }

    @Test
    fun extractTarBz2_rejectsSymbolicLinkEntries() {
        val archive = File(tempFolder.root, "symlink.tar.bz2")
        createLinkArchive(archive, "voice/passwd", "/etc/passwd", symbolic = true)
        val dest = File(tempFolder.root, "piper/link-voice")

        val error = runCatching { PiperTtsModel.extractTarBz2(archive, dest) }.exceptionOrNull()

        assertTrue("expected IOException, got $error", error is IOException)
        assertTrue(error!!.message.orEmpty().contains("link"))
        assertFalse(File(dest, "voice/passwd").exists())
    }

    @Test
    fun extractTarBz2_rejectsHardLinkEntries() {
        val archive = File(tempFolder.root, "hardlink.tar.bz2")
        createLinkArchive(archive, "voice/passwd", "/etc/passwd", symbolic = false)
        val dest = File(tempFolder.root, "piper/hardlink-voice")

        val error = runCatching { PiperTtsModel.extractTarBz2(archive, dest) }.exceptionOrNull()

        assertTrue("expected IOException, got $error", error is IOException)
        assertTrue(error!!.message.orEmpty().contains("link"))
        assertFalse(File(dest, "voice/passwd").exists())
    }

    @Test
    fun safeArchiveTarget_rejectsAbsolutePathsAndTraversal() {
        val root = File(tempFolder.root, "guard")

        listOf(
            "/etc/passwd",
            "../evil.txt",
            "a/../../evil.txt",
            "..\\evil.txt",
            "voice/../../../evil.txt"
        ).forEach { name ->
            val error = runCatching {
                PiperTtsModel.safeArchiveTarget(root, name)
            }.exceptionOrNull()
            assertTrue("$name must be rejected, got $error", error is IOException)
        }

        assertEquals(
            File(root, "voice/tokens.txt").canonicalFile,
            PiperTtsModel.safeArchiveTarget(root, "voice/tokens.txt")
        )
    }

    @Test
    fun extractTarBz2_invokesCancellationCallbackAndAborts() {
        val archive = File(tempFolder.root, "cancel.tar.bz2")
        createArchive(
            archive,
            mapOf(
                "voice/a.txt" to "alpha",
                "voice/b.txt" to "beta"
            )
        )
        val dest = File(tempFolder.root, "out-cancel")
        var checks = 0
        val error = runCatching {
            PiperTtsModel.extractTarBz2(archive, dest) {
                if (++checks >= 2) throw java.util.concurrent.CancellationException("cancelled")
            }
        }.exceptionOrNull()
        assertTrue("Expected CancellationException, got $error", error is java.util.concurrent.CancellationException)
        assertFalse("Second entry must not be extracted after cancel", File(dest, "voice/b.txt").exists())
    }

    // --- Helpers ---

    /** Writes a complete voice layout the way the release archive unpacks it. */
    private fun writeVoice(root: File, voice: PiperTtsModel.PiperVoice) {
        val dir = File(root, "${voice.id}/${voice.id}")
        dir.mkdirs()
        File(dir, "${voice.id}.onnx").writeBytes(ByteArray(4096))
        File(dir, PiperTtsModel.TOKENS_FILE).writeText("a 1\n")
        writeEspeakData(dir)
    }

    private fun writeEspeakData(dir: File) {
        val espeak = File(dir, PiperTtsModel.ESPEAK_DATA_DIR)
        espeak.mkdirs()
        File(espeak, "phontab").writeText("data")
    }

    /** Builds a real bzip2-compressed tar archive holding one link entry. */
    private fun createLinkArchive(
        archive: File,
        entryName: String,
        linkTarget: String,
        symbolic: Boolean
    ) {
        archive.parentFile?.mkdirs()
        BZip2CompressorOutputStream(archive.outputStream()).use { bzip2 ->
            TarArchiveOutputStream(bzip2).use { tar ->
                val entry = TarArchiveEntry(
                    entryName,
                    if (symbolic) TarConstants.LF_SYMLINK else TarConstants.LF_LINK
                )
                entry.linkName = linkTarget
                tar.putArchiveEntry(entry)
                tar.closeArchiveEntry()
            }
        }
    }

    /**
     * Builds a real bzip2-compressed tar archive. A `null` value creates a
     * directory entry; anything else is written as a file.
     */
    private fun createArchive(archive: File, entries: Map<String, String?>) {
        archive.parentFile?.mkdirs()
        BZip2CompressorOutputStream(archive.outputStream()).use { bzip2 ->
            TarArchiveOutputStream(bzip2).use { tar ->
                tar.setLongFileMode(TarArchiveOutputStream.LONGFILE_POSIX)
                for ((name, content) in entries) {
                    if (content == null) {
                        val entry = TarArchiveEntry(name)
                        tar.putArchiveEntry(entry)
                        tar.closeArchiveEntry()
                        continue
                    }
                    val bytes = content.toByteArray()
                    val entry = TarArchiveEntry(name)
                    entry.size = bytes.size.toLong()
                    tar.putArchiveEntry(entry)
                    tar.write(bytes)
                    tar.closeArchiveEntry()
                }
            }
        }
    }
}
