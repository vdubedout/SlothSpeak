package com.slothspeak.audio

import android.content.Context
import android.util.Log
import com.github.csukuangfj.piper.phonemize.piperPhonemizeInitialize
import com.github.csukuangfj.piper.phonemize.piperPhonemizeText
import com.k2fsa.sherpa.onnx.GenerationConfig
import com.k2fsa.sherpa.onnx.OfflineTts
import com.k2fsa.sherpa.onnx.OfflineTtsConfig
import com.k2fsa.sherpa.onnx.OfflineTtsModelConfig
import com.k2fsa.sherpa.onnx.OfflineTtsVitsModelConfig
import com.slothspeak.api.ApiException
import com.slothspeak.data.PiperLanguage
import com.slothspeak.data.PiperTtsLanguage
import com.slothspeak.data.PiperTtsModel
import com.slothspeak.data.PiperTtsModelManager
import com.slothspeak.util.ChunkProfile
import com.slothspeak.util.ReplyLanguageDetector
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream

/**
 * On-device TTS using Piper VITS voices through the vendored sherpa-onnx
 * `OfflineTts` runtime.
 *
 * Voices are downloaded from Settings ([PiperTtsModelManager]) and picked per
 * reply: the language is detected from the text (or forced by the user's
 * language mode), then the matching voice is used. When only the other voice is
 * installed the synthesizer falls back to it instead of failing, so a single
 * downloaded voice always works.
 *
 * sherpa-onnx' `OfflineTts` is not safe for concurrent `generate()` calls, and
 * synthesis runs chunk by chunk, so every call is serialized on [engineLock].
 * Only one voice is kept loaded — switching language releases the previous
 * native engine to keep RAM low on mobile.
 *
 * The same lock also serializes `release()` against `generate()`: freeing the
 * native `OfflineTts` while a JNI call is in flight is a use-after-free, so
 * [shutdown] waits for the running synthesis to finish first. Both sides run on
 * [Dispatchers.IO], so a caller on the main thread never waits on the native
 * model.
 */
class PiperTtsSynthesizer internal constructor(
    private val modelManager: PiperTtsModelManager,
    private val languageModeProvider: () -> String,
    private val engineFactory: (PiperTtsModel.PiperVoiceFiles) -> PiperTtsEngine
) : TtsSynthesizer {

    constructor(
        context: Context,
        languageModeProvider: () -> String = { PiperTtsLanguage.AUTO }
    ) : this(
        modelManager = PiperTtsModelManager(context),
        languageModeProvider = languageModeProvider,
        // The phonemizer needs an Application context (it extracts espeak-ng-data
        // from the piper-phonemize AAR on first use).
        engineFactory = { files -> SherpaPiperTtsEngine(files, context.applicationContext) }
    )

    override val maxChunkChars: Int
        get() = MAX_CHUNK_CHARS

    /** Short first chunk; later chunks ramp to [MAX_CHUNK_CHARS]. */
    override val chunkProfile: ChunkProfile
        get() = ChunkProfile(maxChunkChars = MAX_CHUNK_CHARS, firstChunkChars = FIRST_CHUNK_CHARS)

    override val serialSynthesis: Boolean
        get() = true

    /**
     * Guards [engine], [loadedVoiceId] and [released]. `generate()` and
     * `release()` are blocking JNI calls, so both happen under this lock — and
     * only on [Dispatchers.IO] (never on the main thread).
     */
    private val engineLock = Any()
    private var loadedVoiceId: String? = null
    private var engine: PiperTtsEngine? = null
    private var released = false

    override suspend fun synthesize(
        text: String,
        outputFile: File,
        instructions: String?,
        shouldContinue: () -> Boolean
    ) = withContext(Dispatchers.IO) {
        val audio = synchronized(engineLock) {
            if (released) {
                throw ApiException(
                    "On-device Piper TTS was shut down. Try reading the answer again.",
                    0,
                    false
                )
            }
            if (text.isBlank()) {
                throw ApiException("Nothing to read aloud.", 0, false)
            }

            val detected = PiperTtsLanguage.resolve(
                languageModeProvider(),
                ReplyLanguageDetector.detect(text)
            )
            val selection = selectVoice(detected, modelManager.installedVoices())
            val voice = selection.voice ?: throw missingVoiceError()
            if (selection.fellBack) {
                Log.i(
                    TAG,
                    "No ${detected.label} Piper voice installed — using ${voice.displayName}"
                )
            }

            val active = ensureEngine(voice)
            try {
                active.generate(text, shouldContinue = shouldContinue)
            } catch (e: ApiException) {
                // Keep the engine's specific message (e.g. phonemization).
                throw e
            } catch (e: Throwable) {
                Log.e(TAG, "Piper synthesis failed for ${voice.id}", e)
                throw ApiException(
                    "On-device Piper synthesis failed. Try a shorter answer or " +
                        "re-download the voice in Settings.",
                    0,
                    false
                )
            }
        }

        // A cancelled chunk must surface as cancellation (never as a retryable
        // synthesis failure) and must not leave a partial WAV that looks complete.
        if (!shouldContinue()) {
            throw CancellationException("Piper synthesis cancelled")
        }

        if (audio.samples.isEmpty()) {
            throw ApiException("On-device Piper TTS produced no audio.", 0, false)
        }

        writeWav(outputFile, audio.samples, audio.sampleRate)
        if (!outputFile.exists() || outputFile.length() == 0L) {
            throw ApiException("On-device Piper TTS produced an empty audio file.", 0, false)
        }
    }

    /**
     * Loads (or reuses) the engine for [voice], releasing any other loaded voice.
     * Callers must already hold [engineLock].
     */
    private fun ensureEngine(voice: PiperTtsModel.PiperVoice): PiperTtsEngine {
        engine?.let { current ->
            if (loadedVoiceId == voice.id) return current
        }
        releaseEngineLocked()

        val files = modelManager.resolveVoiceFiles(voice.id)
            ?: throw missingVoiceError()
        val created = try {
            engineFactory(files)
        } catch (e: Throwable) {
            Log.e(TAG, "Could not load the Piper voice ${voice.id}", e)
            throw ApiException(
                "Could not load the on-device Piper voice. Delete it in Settings → " +
                    "Text-to-Speech and download it again.",
                0,
                false
            )
        }
        engine = created
        loadedVoiceId = voice.id
        Log.i(TAG, "Loaded Piper voice ${voice.id}")
        return created
    }

    /** Frees the loaded native engine. Callers must already hold [engineLock]. */
    private fun releaseEngineLocked() {
        val current = engine ?: return
        engine = null
        loadedVoiceId = null
        try {
            current.release()
        } catch (e: Throwable) {
            Log.w(TAG, "Error releasing the Piper voice", e)
        }
    }

    /**
     * Releases the native engine. The synthesizer cannot be used afterwards.
     *
     * Waits — off the main thread — for an in-flight `generate()` to leave
     * [engineLock], so the native model is never freed underneath a running JNI
     * call.
     */
    suspend fun shutdown() = withContext(Dispatchers.IO) {
        synchronized(engineLock) {
            released = true
            releaseEngineLocked()
        }
    }

    private fun missingVoiceError() = ApiException(
        "On-device Piper TTS voice is not downloaded. Open Settings → " +
            "Text-to-Speech → On-device (Piper) to download English and/or French voices.",
        0,
        false
    )

    companion object {
        private const val TAG = "PiperTts"

        /**
         * Piper has no 4000-character engine limit, but small chunks keep the
         * per-chunk latency and peak memory low on mobile.
         */
        const val MAX_CHUNK_CHARS = 1500

        /** First-chunk budget so playback starts after one short synthesis. */
        const val FIRST_CHUNK_CHARS = 180

        private var shared: PiperTtsSynthesizer? = null

        /**
         * Runs the deferred native release. A dedicated scope keeps it off the
         * caller's thread (usually the main thread) and lets an in-flight
         * synthesis finish before the engine is freed.
         */
        private val releaseScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

        /** Process-wide synthesizer so the downloaded voice stays loaded between replies. */
        fun get(context: Context, languageModeProvider: () -> String): PiperTtsSynthesizer =
            synchronized(this) {
                shared ?: PiperTtsSynthesizer(context.applicationContext, languageModeProvider)
                    .also { shared = it }
            }

        /**
         * Drops the loaded voice, e.g. when the user switches provider or voice
         * language, or deletes a voice.
         *
         * The shared instance is detached atomically, so [get] immediately hands
         * out a fresh synthesizer, and the native engine is released on
         * [Dispatchers.IO] once any running `generate()` returns. Callers never
         * block, and no native `release()` can race a native `generate()`.
         */
        fun releaseShared() {
            val previous = detachShared() ?: return
            releaseScope.launch { previous.shutdown() }
        }

        /** Atomically removes and returns the shared instance (null when none). */
        private fun detachShared(): PiperTtsSynthesizer? =
            synchronized(this) { shared.also { shared = null } }

        /**
         * Picks the voice for [detected] out of the installed ones, falling back
         * to the other language when only that one is downloaded.
         */
        internal fun selectVoice(
            detected: PiperLanguage,
            installed: List<PiperTtsModel.PiperVoice>
        ): Selection {
            installed.firstOrNull { it.language == detected }?.let {
                return Selection(it, fellBack = false)
            }
            val fallback = installed.firstOrNull()
                ?: return Selection(null, fellBack = false)
            return Selection(fallback, fellBack = true)
        }

        internal data class Selection(
            val voice: PiperTtsModel.PiperVoice?,
            val fellBack: Boolean
        )

        /**
         * Writes [samples] (mono, [-1, 1]) as a standard 16-bit PCM WAV file.
         * sherpa-onnx returns raw float samples, while [AudioPlayer] needs a
         * container it can hand to MediaPlayer.
         */
        internal fun writeWav(outputFile: File, samples: FloatArray, sampleRate: Int) {
            outputFile.parentFile?.mkdirs()
            val channels = 1
            val bitsPerSample = 16
            val byteRate = sampleRate * channels * bitsPerSample / 8
            val dataBytes = samples.size * channels * bitsPerSample / 8

            FileOutputStream(outputFile).use { raw ->
                val out: OutputStream = BufferedOutputStream(raw, WAV_BUFFER_SIZE)
                out.write(wavHeader(byteRate, dataBytes, channels, sampleRate, bitsPerSample))
                val buffer = ByteArray(WAV_BUFFER_SIZE)
                var position = 0
                for (sample in samples) {
                    if (position + 2 > buffer.size) {
                        out.write(buffer, 0, position)
                        position = 0
                    }
                    val value = (sample.coerceIn(-1f, 1f) * Short.MAX_VALUE).toInt()
                    buffer[position++] = (value and 0xFF).toByte()
                    buffer[position++] = ((value shr 8) and 0xFF).toByte()
                }
                if (position > 0) out.write(buffer, 0, position)
                out.flush()
            }
            if (outputFile.length() == 0L) {
                throw ApiException("On-device Piper TTS produced an empty audio file.", 0, false)
            }
        }

        private fun wavHeader(
            byteRate: Int,
            dataBytes: Int,
            channels: Int,
            sampleRate: Int,
            bitsPerSample: Int
        ): ByteArray {
            val header = ByteArray(44)
            fun ascii(offset: Int, value: String) {
                for ((i, char) in value.withIndex()) header[offset + i] = char.code.toByte()
            }

            fun int32(offset: Int, value: Int) {
                header[offset] = (value and 0xFF).toByte()
                header[offset + 1] = ((value shr 8) and 0xFF).toByte()
                header[offset + 2] = ((value shr 16) and 0xFF).toByte()
                header[offset + 3] = ((value shr 24) and 0xFF).toByte()
            }

            fun int16(offset: Int, value: Int) {
                header[offset] = (value and 0xFF).toByte()
                header[offset + 1] = ((value shr 8) and 0xFF).toByte()
            }

            ascii(0, "RIFF")
            int32(4, 36 + dataBytes)
            ascii(8, "WAVE")
            ascii(12, "fmt ")
            int32(16, 16) // PCM chunk size
            int16(20, 1) // PCM
            int16(22, channels)
            int32(24, sampleRate)
            int32(28, byteRate)
            int16(32, channels * bitsPerSample / 8)
            int16(34, bitsPerSample)
            ascii(36, "data")
            int32(40, dataBytes)
            return header
        }

        private const val WAV_BUFFER_SIZE = 16 * 1024
    }
}

/** Raw PCM audio returned by a Piper engine. */
internal data class PiperAudio(val samples: FloatArray, val sampleRate: Int)

/** Seam over the native sherpa-onnx `OfflineTts` so voice selection stays testable. */
internal interface PiperTtsEngine {
    /**
     * Synthesizes [text] to mono float samples. [shouldContinue] is polled at
     * sentence boundaries; returning false from it asks the native engine to stop.
     */
    fun generate(text: String, shouldContinue: () -> Boolean = { true }): PiperAudio

    /** Frees the native model. */
    fun release()
}

/**
 * `OfflineTts`-backed engine for one downloaded Piper voice. Model files are
 * loaded from the filesystem (`assetManager = null`), like [FutoSttEngine].
 *
 * sherpa-onnx >= 2.0 no longer bundles espeak-ng, so the text has to be
 * phonemized by piper-phonemize (the same frontend upstream's
 * `SherpaOnnxTtsEngine` uses) and passed as
 * [GenerationConfig.phonemeCodepoints]. Without it the model logs
 * "phoneme_codepoints is empty, no lexicon, and no frontend available" and
 * synthesizes nothing.
 */
/**
 * Explicit [Function1] implementation (not a Kotlin lambda) for
 * `OfflineTts.generateWithConfigAndCallback`.
 *
 * Sherpa-ONNX's native JNI looks up `invoke([F)Ljava/lang/Integer;` directly
 * via `GetMethodID` on the runtime class of the callback object. Kotlin 2.x
 * compiles lambdas via invokedynamic / D8 `$$ExternalSyntheticLambda`, which
 * only implements the erased `invoke(Ljava/lang/Object;)Ljava/lang/Object;`
 * bridge and crashes with `NoSuchMethodError` in native code.
 *
 * Kept explicitly in `proguard-rules.pro` so R8 preserves the specialized
 * `invoke([F)Ljava/lang/Integer;` signature in release builds.
 */
internal class SherpaStopCallback(
    private val shouldContinue: () -> Boolean
) : Function1<FloatArray, Int> {
    override fun invoke(samples: FloatArray): Int = if (shouldContinue()) 1 else 0
}

internal class SherpaPiperTtsEngine(
    files: PiperTtsModel.PiperVoiceFiles,
    private val appContext: Context
) : PiperTtsEngine {

    private val tts: OfflineTts = buildEngine(files)

    /**
     * espeak-ng voice for the phonemizer. [OfflineTts.lang] reports e.g.
     * "en-us" for the Lessac model; the catalog value covers models that answer
     * with an empty string.
     */
    private val fallbackPhonemizerVoice: String = files.phonemizerVoice

    override fun generate(text: String, shouldContinue: () -> Boolean): PiperAudio {
        ensurePhonemizerInitialized(appContext)
        val voice = tts.lang().ifBlank { fallbackPhonemizerVoice }
        val codepoints = phonemize(text, voice)
        val generated = tts.generateWithConfigAndCallback(
            text = "",
            config = GenerationConfig(sid = 0, speed = 1.0f, phonemeCodepoints = codepoints),
            callback = SherpaStopCallback(shouldContinue)
        )
        return PiperAudio(generated.samples, generated.sampleRate)
    }

    override fun release() {
        tts.release()
    }

    private companion object {
        private const val TAG = "SherpaPiperTts"

        /** piper-phonemize loads espeak-ng into its native handle once per process. */
        private val phonemizerLock = Any()

        @Volatile
        private var phonemizerInitialized = false

        fun ensurePhonemizerInitialized(appContext: Context) {
            if (phonemizerInitialized) return
            synchronized(phonemizerLock) {
                if (phonemizerInitialized) return
                // Extracts the espeak-ng-data bundled in the piper-phonemize AAR
                // on first use, so this must stay off the main thread.
                // Returns the sample rate on the first call, 0 when espeak-ng is
                // already initialized, and -1 on failure.
                val rc = piperPhonemizeInitialize(appContext)
                if (rc < 0) {
                    Log.e(TAG, "piperPhonemizeInitialize failed (returned $rc)")
                    return
                }
                phonemizerInitialized = true
                Log.i(TAG, "Initialized the piper-phonemize frontend (result $rc)")
            }
        }

        /** [text] -> one codepoint array per sentence, ready for sherpa-onnx. */
        fun phonemize(text: String, voice: String): Array<IntArray> {
            val result = piperPhonemizeText(text, voice)
                ?: throw ApiException(
                    "On-device Piper TTS failed to phonemize text.",
                    0,
                    false
                )
            val codepoints = try {
                Array(result.numSentences) { index -> result.getPhonemes(index) }
            } finally {
                result.close()
            }
            if (codepoints.isEmpty() || codepoints.all { it.isEmpty() }) {
                throw ApiException(
                    "On-device Piper TTS produced no phonemes.",
                    0,
                    false
                )
            }
            Log.d(TAG, "Phonemized ${text.length} chars into ${codepoints.size} sentence(s) " +
                "for voice '$voice'")
            return codepoints
        }

        fun buildEngine(files: PiperTtsModel.PiperVoiceFiles): OfflineTts {
            val vitsConfig = OfflineTtsVitsModelConfig(
                model = files.model.absolutePath,
                lexicon = "",
                tokens = files.tokens.absolutePath,
                // Deprecated in sherpa-onnx >= 2.0 and ignored; passing the
                // model's espeak-ng-data only emits a warning. The frontend is
                // piper-phonemize (see [phonemize]).
                dataDir = ""
            )
            val modelConfig = OfflineTtsModelConfig(
                vits = vitsConfig,
                numThreads = Runtime.getRuntime().availableProcessors().coerceIn(1, 4),
                debug = false,
                provider = "cpu"
            )
            val config = OfflineTtsConfig(model = modelConfig)
            Log.i(TAG, "Loading Piper voice ${files.voiceId} (${files.model.name})")
            return OfflineTts(null, config)
        }
    }
}
