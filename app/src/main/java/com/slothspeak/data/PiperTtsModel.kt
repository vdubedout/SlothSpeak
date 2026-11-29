package com.slothspeak.data

import android.content.Context
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlin.coroutines.coroutineContext

/**
 * Piper text-to-speech voices for the on-device (Piper) TTS provider.
 *
 * Piper is a small, free VITS model family (MIT-licensed runtime, voices
 * trained on public datasets). Each voice is a single ~20 MB int8 ONNX model
 * plus a `tokens.txt` frontend and the shared `espeak-ng-data` dictionaries,
 * bundled in one sherpa-onnx release archive. sherpa-onnx (already vendored
 * for on-device STT) runs them through `OfflineTts`, so no extra native code
 * is shipped with the APK.
 *
 * Archives are downloaded on demand from Settings — nothing is bundled — and
 * stored under `<filesDir>/models/tts/piper/<voiceId>/`.
 */
object PiperTtsModel {
    const val DOWNLOAD_BASE =
        "https://github.com/k2-fsa/sherpa-onnx/releases/download/tts-models/"

    const val TOKENS_FILE = "tokens.txt"
    const val ESPEAK_DATA_DIR = "espeak-ng-data"
    const val MODEL_EXTENSION = ".onnx"
    const val ARCHIVE_EXTENSION = ".tar.bz2"

    /** Repository-relative root of all downloaded voices. */
    const val MODELS_DIR = "models/tts/piper"

    /** espeak-ng voice used by the phonemizer when the model reports no language. */
    const val DEFAULT_PHONEMIZER_VOICE = "en-us"

    private const val MEGABYTE = 1024L * 1024L

    /**
     * One downloadable Piper voice.
     *
     * @param archiveBytes exact size of the release archive, used to verify the
     *   download and to decide whether a `.part` file can be resumed.
     * @param phonemizerVoice espeak-ng voice name for the piper-phonemize text
     *   frontend ("en-us", "fr-fr"), used when the model reports no language.
     */
    data class PiperVoice(
        val id: String,
        val language: PiperLanguage,
        val displayName: String,
        val detail: String,
        val archiveUrl: String,
        val archiveBytes: Long,
        val license: String,
        val phonemizerVoice: String
    ) {
        val archiveName: String get() = archiveUrl.substringAfterLast('/')

        /** Rounded-up archive size in MB — what the settings UI quotes. */
        val sizeMb: Long get() = (archiveBytes + MEGABYTE - 1) / MEGABYTE
    }

    /** Verified k2-fsa/sherpa-onnx `tts-models` release, US English (Lessac, medium, int8). */
    val ENGLISH_VOICE = PiperVoice(
        id = "en_US-lessac-medium-int8",
        language = PiperLanguage.EN,
        displayName = "English (Lessac)",
        detail = "US English · medium quality · int8",
        archiveUrl = DOWNLOAD_BASE + "vits-piper-en_US-lessac-medium-int8.tar.bz2",
        archiveBytes = 20_969_179L,
        license = "MIT runtime · Lessac public dataset",
        phonemizerVoice = "en-us"
    )

    /** Verified k2-fsa/sherpa-onnx `tts-models` release, French (SIWIS, medium, int8). */
    val FRENCH_VOICE = PiperVoice(
        id = "fr_FR-siwis-medium-int8",
        language = PiperLanguage.FR,
        displayName = "French (SIWIS)",
        detail = "French · medium quality · int8",
        archiveUrl = DOWNLOAD_BASE + "vits-piper-fr_FR-siwis-medium-int8.tar.bz2",
        archiveBytes = 20_914_888L,
        license = "MIT runtime · SIWIS public dataset",
        phonemizerVoice = "fr-fr"
    )

    val voices: List<PiperVoice> = listOf(ENGLISH_VOICE, FRENCH_VOICE)

    fun voice(voiceId: String): PiperVoice? = voices.firstOrNull { it.id == voiceId }

    fun voiceFor(language: PiperLanguage): PiperVoice? =
        voices.firstOrNull { it.language == language }

    /**
     * Paths sherpa-onnx needs for a VITS Piper voice: the `.onnx` model,
     * `tokens.txt` and the `espeak-ng-data` directory.
     *
     * [espeakDataDir] is only kept for layout validation — sherpa-onnx >= 2.0
     * does not read it; text is phonemized by piper-phonemize instead.
     *
     * @param phonemizerVoice espeak-ng voice for the phonemizer, from the catalog.
     */
    data class PiperVoiceFiles(
        val voiceId: String,
        val model: File,
        val tokens: File,
        val espeakDataDir: File,
        val phonemizerVoice: String = DEFAULT_PHONEMIZER_VOICE
    )

    /**
     * Locates the voice files inside `destDir`, whatever the exact layout of the
     * release archive is (the archives nest everything in a top-level folder).
     *
     * The largest `.onnx` file wins so an fp32 fallback export never shadows the
     * int8 model. Returns null when the voice is missing or incomplete.
     */
    fun resolveVoiceFiles(voiceId: String, destDir: File): PiperVoiceFiles? {
        if (!destDir.isDirectory) return null
        val entries = destDir.walkTopDown().toList()
        val model = entries
            .filter { it.isFile && it.name.endsWith(MODEL_EXTENSION, ignoreCase = true) }
            .filter { it.length() > 0L }
            .maxByOrNull { it.length() }
            ?: return null
        val tokens = entries.firstOrNull {
            it.isFile && it.name.equals(TOKENS_FILE, ignoreCase = true) && it.length() > 0L
        } ?: return null
        val espeakDataDir = entries.firstOrNull {
            it.isDirectory && it.name.equals(ESPEAK_DATA_DIR, ignoreCase = true)
        } ?: return null
        if (espeakDataDir.listFiles().isNullOrEmpty()) return null
        return PiperVoiceFiles(
            voiceId = voiceId,
            model = model,
            tokens = tokens,
            espeakDataDir = espeakDataDir,
            phonemizerVoice = voice(voiceId)?.phonemizerVoice ?: DEFAULT_PHONEMIZER_VOICE
        )
    }

    /**
     * Extracts a `.tar.bz2` voice archive into [destDir].
     *
     * Every entry is validated before anything is written: absolute paths and
     * `..` traversal (zip-slip), links and absurd entry counts are rejected, so
     * a malicious or corrupted archive cannot write outside [destDir].
     */
    fun extractTarBz2(
        archive: File,
        destDir: File,
        checkCancelled: () -> Unit = {}
    ) {
        val root = destDir.canonicalFile
        if (!root.isDirectory && !root.mkdirs()) {
            throw IOException("Could not create ${destDir.absolutePath}")
        }
        val copyBuffer = ByteArray(64 * 1024)
        // BZip2CompressorInputStream reads 1 byte at a time from its underlying stream;
        // buffering avoids ~21M individual read() syscalls per ~21 MB voice archive.
        BufferedInputStream(archive.inputStream(), 64 * 1024).use { raw ->
            BZip2CompressorInputStream(raw, true).use { bzip2 ->
                TarArchiveInputStream(bzip2).use { tar ->
                    var entryCount = 0
                    while (true) {
                        checkCancelled()
                        val entry = tar.nextEntry ?: break
                        if (++entryCount > MAX_ENTRIES) {
                            throw IOException("Archive has too many entries.")
                        }
                        val name = entry.name
                        if (name.isNullOrBlank()) continue
                        if (entry.isSymbolicLink || entry.isLink) {
                            throw IOException("Archive entry '$name' is a link, which is not allowed.")
                        }
                        val target = safeArchiveTarget(root, name)
                        if (entry.isDirectory) {
                            if (!target.isDirectory && !target.mkdirs()) {
                                throw IOException("Could not create ${target.absolutePath}")
                            }
                            continue
                        }
                        val parent = target.parentFile
                        if (parent != null && !parent.isDirectory && !parent.mkdirs()) {
                            throw IOException("Could not create ${parent.absolutePath}")
                        }
                        BufferedOutputStream(FileOutputStream(target), 64 * 1024).use { output ->
                            while (true) {
                                checkCancelled()
                                val read = tar.read(copyBuffer)
                                if (read <= 0) break
                                output.write(copyBuffer, 0, read)
                            }
                        }
                    }
                }
            }
        }
    }

    /**
     * Resolves an archive entry against [root], refusing anything that escapes it.
     * Internal so the zip-slip guard can be unit-tested directly.
     */
    internal fun safeArchiveTarget(root: File, entryName: String): File {
        val normalized = entryName.replace('\\', '/')
        val segments = normalized.split('/')
        if (normalized.startsWith("/") || segments.any { it == ".." }) {
            throw IOException("Archive entry '$entryName' escapes the target directory.")
        }
        val target = File(root, normalized).canonicalFile
        if (target != root && !target.path.startsWith(root.path + File.separator)) {
            throw IOException("Archive entry '$entryName' escapes the target directory.")
        }
        return target
    }

    private const val MAX_ENTRIES = 20_000
}

/**
 * Language of a Piper voice. Kept next to the catalog so the downloader, the
 * language detector and the synthesizer agree on exactly two values.
 */
enum class PiperLanguage(val id: String, val label: String) {
    EN("en", "English"),
    FR("fr", "Français")
}

/**
 * User-selected mode for the Piper TTS voice language, mirroring
 * [FutoSttLanguage]: "auto" detects the reply language, "en"/"fr" force one.
 */
object PiperTtsLanguage {
    const val AUTO = "auto"
    const val ENGLISH = "en"
    const val FRENCH = "fr"

    val options: List<Pair<String, String>> = listOf(
        AUTO to "Auto",
        ENGLISH to "English",
        FRENCH to "Français"
    )

    fun label(id: String): String =
        options.firstOrNull { it.first == id }?.second ?: "Auto"

    /** Maps a stored mode to the language to use for [detected] text. */
    fun resolve(mode: String, detected: PiperLanguage): PiperLanguage = when (mode) {
        ENGLISH -> PiperLanguage.EN
        FRENCH -> PiperLanguage.FR
        else -> detected
    }
}

/**
 * Downloads, verifies and deletes Piper voices.
 *
 * Each archive is fetched with a resumable `.part` download, extracted into a
 * temporary directory and only then renamed to `<root>/<voiceId>/`, so a voice
 * directory that exists is always complete. A custom [rootDir] keeps this
 * unit-testable without Android storage.
 *
 * Installed-voice lookups go through a process-wide cache (see
 * [installedVoiceIds]), so callers on the main thread — `isTtsConfigured()`,
 * the synthesizer — never walk the model directories.
 */
class PiperTtsModelManager(private val rootDir: File) {

    constructor(context: Context) : this(File(context.filesDir, PiperTtsModel.MODELS_DIR))

    private val mutex = Mutex()

    /** Canonical root, used as the process-wide [installedCache] key. */
    private val cacheKey: String =
        runCatching { rootDir.canonicalPath }.getOrDefault(rootDir.absolutePath)

    fun voiceDir(voiceId: String): File = File(rootDir, voiceId)

    fun resolveVoiceFiles(voiceId: String): PiperTtsModel.PiperVoiceFiles? =
        PiperTtsModel.resolveVoiceFiles(voiceId, voiceDir(voiceId))

    /**
     * Ids of the voices that are fully installed under [rootDir].
     *
     * The first call for a root scans the disk — a voice directory holds a few
     * hundred `espeak-ng-data` files — and caches the result process-wide; later
     * calls (including from every `PiperTtsModelManager(context)` instance) are a
     * map lookup. [downloadVoice], [deleteVoice], [deleteAll] and
     * [invalidateCache] keep the entry in sync.
     */
    fun installedVoiceIds(): Set<String> {
        installedCache[cacheKey]?.let { return it }
        val scanned = scanInstalledVoiceIds()
        return installedCache.putIfAbsent(cacheKey, scanned) ?: scanned
    }

    fun isVoiceInstalled(voiceId: String): Boolean = voiceId in installedVoiceIds()

    fun installedVoices(): List<PiperTtsModel.PiperVoice> {
        val installedIds = installedVoiceIds()
        return PiperTtsModel.voices.filter { it.id in installedIds }
    }

    fun isAnyVoiceInstalled(): Boolean = installedVoiceIds().isNotEmpty()

    /** Drops the cached scan, so the next lookup re-reads the model directory. */
    fun invalidateCache() {
        installedCache.remove(cacheKey)
    }

    /** Scans every known voice directory. Only called on cache misses. */
    private fun scanInstalledVoiceIds(): Set<String> =
        PiperTtsModel.voices
            .filter { PiperTtsModel.resolveVoiceFiles(it.id, voiceDir(it.id)) != null }
            .mapTo(LinkedHashSet()) { it.id }

    /**
     * Applies one install/delete to the cached set. An absent entry is left
     * alone — the next lookup rescans the disk anyway.
     *
     * Internal so the bookkeeping done by [downloadVoice]/[deleteVoice] can be
     * unit-tested without a real download.
     */
    internal fun updateInstalledCache(voiceId: String, installed: Boolean) {
        installedCache.computeIfPresent(cacheKey) { _, ids ->
            if (installed) ids + voiceId else ids - voiceId
        }
    }

    /** In-flight archive (`<voiceId>.tar.bz2.part`) reused across resumes. */
    private fun partFile(voiceId: String): File =
        File(rootDir, "$voiceId${PiperTtsModel.ARCHIVE_EXTENSION}.part")

    private fun tempDir(voiceId: String): File = File(rootDir, "$voiceId.tmp")

    /**
     * Download and install [voiceId]. [onProgress] receives (bytes downloaded,
     * archive bytes) and may be invoked from a background thread. Partial
     * archives resume with a Range request, which matters on mobile networks.
     */
    suspend fun downloadVoice(
        voiceId: String,
        onProgress: (Long, Long) -> Unit
    ) = withContext(Dispatchers.IO) {
        val voice = PiperTtsModel.voice(voiceId)
            ?: throw IOException("Unknown Piper voice: $voiceId")
        mutex.withLock {
            rootDir.mkdirs()
            if (!rootDir.isDirectory) {
                throw IOException("Could not create model directory: ${rootDir.absolutePath}")
            }
            if (isVoiceInstalled(voiceId)) {
                onProgress(voice.archiveBytes, voice.archiveBytes)
                return@withLock
            }

            val headroom = 32L * 1024L * 1024L
            // Extraction needs roughly another copy of the archive on disk.
            val needed = voice.archiveBytes * 3 / 2 + headroom
            if (rootDir.usableSpace in 1 until needed) {
                throw IOException(
                    "Not enough free storage. Need about " +
                        "${needed / (1024L * 1024L)} MB."
                )
            }

            val part = partFile(voice.id)
            downloadArchive(voice, part) { downloaded ->
                onProgress(downloaded.coerceAtMost(voice.archiveBytes), voice.archiveBytes)
            }

            if (part.length() != voice.archiveBytes) {
                val written = part.length()
                part.delete()
                throw IOException(
                    "Downloaded ${voice.displayName} archive is incomplete " +
                        "($written of ${voice.archiveBytes} bytes)."
                )
            }

            val temp = tempDir(voice.id)
            val target = voiceDir(voice.id)
            temp.deleteRecursively()
            try {
                try {
                    PiperTtsModel.extractTarBz2(part, temp) { coroutineContext.ensureActive() }
                } catch (e: IOException) {
                    part.delete()
                    throw IOException("Could not unpack ${voice.displayName}: ${e.message}", e)
                }

                target.deleteRecursively()
                if (!temp.renameTo(target)) {
                    part.delete()
                    throw IOException("Could not finalize the ${voice.displayName} voice.")
                }
            } finally {
                // Never leave a half-extracted staging directory behind: any
                // failure (corrupt archive, cancellation, unchecked error)
                // lands here. After a successful rename [temp] is gone, so this
                // is a no-op.
                temp.deleteRecursively()
            }

            part.delete()

            // The rename already replaced the target, so verify what actually
            // landed on disk rather than trusting the cache.
            if (PiperTtsModel.resolveVoiceFiles(voice.id, target) == null) {
                target.deleteRecursively()
                updateInstalledCache(voice.id, installed = false)
                throw IOException(
                    "The downloaded ${voice.displayName} voice is incomplete. Try again."
                )
            }
            updateInstalledCache(voice.id, installed = true)
            onProgress(voice.archiveBytes, voice.archiveBytes)
        }
    }

    private suspend fun downloadArchive(
        voice: PiperTtsModel.PiperVoice,
        part: File,
        onBytes: (Long) -> Unit
    ) {
        var lastError: IOException? = null
        repeat(MAX_ATTEMPTS) { attempt ->
            try {
                downloadFile(voice, part, onBytes)
                return
            } catch (e: IOException) {
                lastError = e
                Log.w(TAG, "Download attempt ${attempt + 1} failed for ${voice.id}", e)
                if (attempt < MAX_ATTEMPTS - 1) delay(1_500L * (attempt + 1))
            }
        }
        throw lastError ?: IOException("Download failed for ${voice.displayName}")
    }

    private suspend fun downloadFile(
        voice: PiperTtsModel.PiperVoice,
        part: File,
        onBytes: (Long) -> Unit
    ) {
        var start = if (part.exists()) part.length() else 0L
        if (start > voice.archiveBytes) {
            part.delete()
            start = 0L
        }
        if (start == voice.archiveBytes) {
            onBytes(start)
            return
        }

        val requestBuilder = Request.Builder().url(voice.archiveUrl)
        if (start > 0) {
            requestBuilder.header("Range", "bytes=$start-")
        }

        client.newCall(requestBuilder.build()).execute().use { response ->
            if (!response.isSuccessful) {
                throw IOException("Download failed (${response.code}) for ${voice.displayName}")
            }
            val body = response.body ?: throw IOException("Empty response for ${voice.displayName}")

            // If the server ignored Range, restart from zero.
            val append = response.code == 206 && start > 0
            if (!append) {
                part.delete()
                start = 0L
            }

            var written = start
            FileOutputStream(part, append).use { output ->
                val buffer = ByteArray(BUFFER_SIZE)
                body.byteStream().use { input ->
                    while (true) {
                        coroutineContext.ensureActive()
                        val read = input.read(buffer)
                        if (read <= 0) break
                        output.write(buffer, 0, read)
                        written += read
                        onBytes(written)
                    }
                }
                output.flush()
            }
        }
    }

    /** Removes one voice and any leftover `.part` / temp directory. */
    fun deleteVoice(voiceId: String) {
        voiceDir(voiceId).deleteRecursively()
        partFile(voiceId).delete()
        tempDir(voiceId).deleteRecursively()
        updateInstalledCache(voiceId, installed = false)
    }

    /** Removes every downloaded voice. */
    fun deleteAll() {
        rootDir.deleteRecursively()
        installedCache[cacheKey] = emptySet()
    }

    private companion object {
        private const val TAG = "PiperTtsModel"
        private const val MAX_ATTEMPTS = 3
        private const val BUFFER_SIZE = 64 * 1024

        /**
         * Installed voice ids per canonical model root. Shared by every manager
         * instance (the app builds a fresh one per `ApiKeyManager` call), so a
         * disk scan happens once per install/delete instead of per query.
         */
        private val installedCache = ConcurrentHashMap<String, Set<String>>()

        private val client: OkHttpClient by lazy {
            OkHttpClient.Builder()
                .connectTimeout(30, TimeUnit.SECONDS)
                .readTimeout(5, TimeUnit.MINUTES)
                .writeTimeout(5, TimeUnit.MINUTES)
                .build()
        }
    }
}
