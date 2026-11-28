package com.slothspeak.audio

import android.content.Context
import android.util.Log
import com.k2fsa.sherpa.onnx.OfflineTts
import com.k2fsa.sherpa.onnx.OfflineTtsConfig
import com.k2fsa.sherpa.onnx.OfflineTtsModelConfig
import com.k2fsa.sherpa.onnx.OfflineTtsVitsModelConfig
import com.slothspeak.api.ApiException
import com.slothspeak.data.PiperLanguage
import com.slothspeak.data.PiperTtsLanguage
import com.slothspeak.data.PiperTtsModel
import com.slothspeak.data.PiperTtsModelManager
import com.slothspeak.util.ReplyLanguageDetector
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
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
 * [TtsProcessor] synthesizes up to three chunks in parallel, so every call is
 * serialized on [mutex]. Only one voice is kept loaded — switching language
 * releases the previous native engine to keep RAM low on mobile.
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
        engineFactory = { files -> SherpaPiperTtsEngine(files) }
    )

    override val maxChunkChars: Int
        get() = MAX_CHUNK_CHARS

    private val mutex = Mutex()
    private var loadedVoiceId: String? = null
    private var engine: PiperTtsEngine? = null
    private var released = false

    override suspend fun synthesize(text: String, outputFile: File, instructions: String?) =
        withContext(Dispatchers.Default) {
            mutex.withLock {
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
                val audio = try {
                    active.generate(text)
                } catch (e: Throwable) {
                    Log.e(TAG, "Piper synthesis failed for ${voice.id}", e)
                    throw ApiException(
                        "On-device Piper synthesis failed. Try a shorter answer or " +
                            "re-download the voice in Settings.",
                        0,
                        false
                    )
                }
                if (audio.samples.isEmpty()) {
                    throw ApiException("On-device Piper TTS produced no audio.", 0, false)
                }

                writeWav(outputFile, audio.samples, audio.sampleRate)
                if (!outputFile.exists() || outputFile.length() == 0L) {
                    throw ApiException("On-device Piper TTS produced an empty audio file.", 0, false)
                }
            }
        }

    /** Loads (or reuses) the engine for [voice], releasing any other loaded voice. */
    private fun ensureEngine(voice: PiperTtsModel.PiperVoice): PiperTtsEngine {
        engine?.let { current ->
            if (loadedVoiceId == voice.id) return current
        }
        releaseEngine()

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

    private fun releaseEngine() {
        val current = engine ?: return
        engine = null
        loadedVoiceId = null
        try {
            current.release()
        } catch (e: Throwable) {
            Log.w(TAG, "Error releasing the Piper voice", e)
        }
    }

    /** Releases the native engine. The synthesizer cannot be used afterwards. */
    fun shutdown() {
        released = true
        releaseEngine()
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

        @Volatile
        private var shared: PiperTtsSynthesizer? = null

        /** Process-wide synthesizer so the downloaded voice stays loaded between replies. */
        fun get(context: Context, languageModeProvider: () -> String): PiperTtsSynthesizer {
            shared?.let { return it }
            return synchronized(this) {
                shared ?: PiperTtsSynthesizer(context.applicationContext, languageModeProvider)
                    .also { shared = it }
            }
        }

        /** Drops the loaded voice, e.g. when the user switches provider or deletes a voice. */
        fun releaseShared() {
            synchronized(this) {
                shared?.shutdown()
                shared = null
            }
        }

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
    /** Synthesizes [text] to mono float samples. */
    fun generate(text: String): PiperAudio

    /** Frees the native model. */
    fun release()
}

/**
 * `OfflineTts`-backed engine for one downloaded Piper voice. Model files are
 * loaded from the filesystem (`assetManager = null`), like [FutoSttEngine].
 */
internal class SherpaPiperTtsEngine(
    files: PiperTtsModel.PiperVoiceFiles
) : PiperTtsEngine {

    private val tts: OfflineTts = buildEngine(files)

    override fun generate(text: String): PiperAudio {
        val audio = tts.generate(text, 0, 1.0f)
        return PiperAudio(audio.samples, audio.sampleRate)
    }

    override fun release() {
        tts.release()
    }

    private companion object {
        private const val TAG = "SherpaPiperTts"

        fun buildEngine(files: PiperTtsModel.PiperVoiceFiles): OfflineTts {
            val vitsConfig = OfflineTtsVitsModelConfig(
                model = files.model.absolutePath,
                lexicon = "",
                tokens = files.tokens.absolutePath,
                dataDir = files.espeakDataDir.absolutePath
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
