package com.slothspeak.audio

import com.slothspeak.api.ApiException
import com.slothspeak.data.PiperLanguage
import com.slothspeak.data.PiperTtsLanguage
import com.slothspeak.data.PiperTtsModel
import com.slothspeak.data.PiperTtsModelManager
import com.slothspeak.util.ChunkProfile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Voice selection, lifecycle and WAV-output tests for the Piper synthesizer
 * (issue #17). A fake [PiperTtsEngine] stands in for the native sherpa-onnx
 * runtime, so nothing here needs a real model.
 */
class PiperTtsSynthesizerTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val englishText = "The answer is ready. Open the file from the project root."
    private val frenchText = "Voici la réponse. Le fichier est déjà prêt dans le projet."

    private class FakeEngine(
        val voiceId: String,
        val sampleRate: Int = 22_050,
        val sampleCount: Int = 400,
        private val delayMs: Long = 0
    ) : PiperTtsEngine {
        val texts = mutableListOf<String>()
        var released = false
        var generateCalls = 0

        override fun generate(text: String, shouldContinue: () -> Boolean): PiperAudio {
            generateCalls++
            texts += text
            if (delayMs > 0) Thread.sleep(delayMs)
            return PiperAudio(
                FloatArray(sampleCount) { index -> ((index % 100) / 100f) - 0.5f },
                sampleRate
            )
        }

        override fun release() {
            released = true
        }
    }

    /** Synthesizer wired to a temp-root manager and the supplied engines. */
    private class Harness(
        val root: File,
        var languageMode: String = PiperTtsLanguage.AUTO
    ) {
        val manager = PiperTtsModelManager(root)
        var engineFactoryCalls = 0
        val engines = mutableListOf<FakeEngine>()
        var sampleCount = 400
        var delayMs = 0L

        val synthesizer = PiperTtsSynthesizer(
            modelManager = manager,
            languageModeProvider = { languageMode },
            engineFactory = { files ->
                engineFactoryCalls++
                FakeEngine(files.voiceId, sampleCount = sampleCount, delayMs = delayMs)
                    .also { engines += it }
            }
        )
    }

    private fun harness(
        installEnglish: Boolean = true,
        installFrench: Boolean = true
    ): Harness {
        val harness = Harness(File(tempFolder.root, "piper"))
        if (installEnglish) writeVoice(harness.root, PiperTtsModel.ENGLISH_VOICE)
        if (installFrench) writeVoice(harness.root, PiperTtsModel.FRENCH_VOICE)
        return harness
    }

    private fun writeVoice(root: File, voice: PiperTtsModel.PiperVoice) {
        val dir = File(root, "${voice.id}/${voice.id}")
        dir.mkdirs()
        File(dir, "${voice.id}.onnx").writeBytes(ByteArray(2048))
        File(dir, PiperTtsModel.TOKENS_FILE).writeText("a 1\n")
        File(dir, PiperTtsModel.ESPEAK_DATA_DIR).mkdirs()
        File(dir, "${PiperTtsModel.ESPEAK_DATA_DIR}/phontab").writeText("data")
    }

    private fun outputFile(): File = File(tempFolder.root, "out/chunk.mp3")

    // --- Voice selection ---

    @Test
    fun englishReply_usesEnglishVoice() = runBlocking {
        val harness = harness()

        harness.synthesizer.synthesize(englishText, outputFile(), null)

        assertEquals(1, harness.engines.size)
        assertEquals(PiperTtsModel.ENGLISH_VOICE.id, harness.engines.first().voiceId)
        assertEquals(listOf(englishText), harness.engines.first().texts)
    }

    @Test
    fun frenchReply_usesFrenchVoice() = runBlocking {
        val harness = harness()

        harness.synthesizer.synthesize(frenchText, outputFile(), null)

        assertEquals(PiperTtsModel.FRENCH_VOICE.id, harness.engines.first().voiceId)
    }

    @Test
    fun frenchReplyWithoutFrenchVoice_fallsBackToEnglishVoice() = runBlocking {
        val harness = harness(installEnglish = true, installFrench = false)

        harness.synthesizer.synthesize(frenchText, outputFile(), null)

        assertEquals(PiperTtsModel.ENGLISH_VOICE.id, harness.engines.first().voiceId)
    }

    @Test
    fun englishReplyWithoutEnglishVoice_fallsBackToFrenchVoice() = runBlocking {
        val harness = harness(installEnglish = false, installFrench = true)

        harness.synthesizer.synthesize(englishText, outputFile(), null)

        assertEquals(PiperTtsModel.FRENCH_VOICE.id, harness.engines.first().voiceId)
    }

    @Test
    fun noVoiceInstalled_throwsActionableSettingsError() = runBlocking {
        val harness = harness(installEnglish = false, installFrench = false)

        val error = runCatching {
            harness.synthesizer.synthesize(englishText, outputFile(), null)
        }.exceptionOrNull()

        assertTrue("expected ApiException, got $error", error is ApiException)
        val message = error!!.message.orEmpty()
        assertTrue(message.contains("not downloaded"))
        assertTrue(message.contains("Settings"))
        assertTrue(message.contains("On-device (Piper)"))
        // Non-retryable: a missing download is a user action, not a transient error.
        assertFalse((error as ApiException).isRetryable)
        assertFalse(outputFile().exists())
    }

    @Test
    fun forcedLanguageMode_overridesDetection() = runBlocking {
        val harness = harness()
        harness.languageMode = PiperTtsLanguage.ENGLISH

        harness.synthesizer.synthesize(frenchText, outputFile(), null)

        assertEquals(PiperTtsModel.ENGLISH_VOICE.id, harness.engines.first().voiceId)
    }

    @Test
    fun forcedFrenchMode_usesFrenchVoiceForEnglishText() = runBlocking {
        val harness = harness()
        harness.languageMode = PiperTtsLanguage.FRENCH

        harness.synthesizer.synthesize(englishText, outputFile(), null)

        assertEquals(PiperTtsModel.FRENCH_VOICE.id, harness.engines.first().voiceId)
    }

    @Test
    fun selectVoice_pureFallbackRules() {
        val installedBoth = PiperTtsModel.voices
        val englishOnly = listOf(PiperTtsModel.ENGLISH_VOICE)
        val frenchOnly = listOf(PiperTtsModel.FRENCH_VOICE)

        val en = PiperTtsSynthesizer.selectVoice(PiperLanguage.EN, installedBoth)
        assertEquals(PiperTtsModel.ENGLISH_VOICE, en.voice)
        assertFalse(en.fellBack)

        val fr = PiperTtsSynthesizer.selectVoice(PiperLanguage.FR, installedBoth)
        assertEquals(PiperTtsModel.FRENCH_VOICE, fr.voice)
        assertFalse(fr.fellBack)

        val frFallback = PiperTtsSynthesizer.selectVoice(PiperLanguage.FR, englishOnly)
        assertEquals(PiperTtsModel.ENGLISH_VOICE, frFallback.voice)
        assertTrue(frFallback.fellBack)

        val enFallback = PiperTtsSynthesizer.selectVoice(PiperLanguage.EN, frenchOnly)
        assertEquals(PiperTtsModel.FRENCH_VOICE, enFallback.voice)
        assertTrue(enFallback.fellBack)

        val none = PiperTtsSynthesizer.selectVoice(PiperLanguage.EN, emptyList())
        assertNull(none.voice)
        assertFalse(none.fellBack)
    }

    // --- Chunking + output ---

    @Test
    fun maxChunkChars_isSmallerThanAndroidTtsLimit() {
        val harness = harness()
        assertEquals(1500, harness.synthesizer.maxChunkChars)
    }

    @Test
    fun chunkProfile_isShortFirstThenRamp_serial() {
        val harness = harness()
        assertEquals(ChunkProfile(maxChunkChars = 1500, firstChunkChars = 180), harness.synthesizer.chunkProfile)
        assertTrue("Piper must synthesize one chunk at a time", harness.synthesizer.serialSynthesis)
    }

    @Test
    fun synthesize_cancelledViaShouldContinue_stopsEarlyAndWritesNoWav() = runBlocking {
        val harness = harness()
        val verdicts = mutableListOf<Boolean>()
        val engine = object : PiperTtsEngine {
            // Simulates a multi-sentence native synthesis: polls the callback once
            // per sentence and stops generating as soon as it returns false.
            override fun generate(text: String, shouldContinue: () -> Boolean): PiperAudio {
                val sentences = text.split('.').filter { it.isNotBlank() }
                val kept = mutableListOf<String>()
                for (sentence in sentences) {
                    val verdict = shouldContinue()
                    verdicts += verdict
                    if (!verdict) break
                    kept += sentence
                }
                // Partial audio is still produced for a cancelled chunk (the last
                // sentence may complete); a minimum keeps samples non-empty.
                return PiperAudio(FloatArray(maxOf(kept.size, 1) * 100), 22_050)
            }

            override fun release() = Unit
        }
        val synthesizer = PiperTtsSynthesizer(
            modelManager = harness.manager,
            languageModeProvider = { PiperTtsLanguage.AUTO },
            engineFactory = { engine }
        )
        val file = outputFile()

        val error = runCatching {
            synthesizer.synthesize(
                "First sentence. Second sentence. Third sentence. Fourth sentence.",
                file,
                null,
                shouldContinue = { false }
            )
        }.exceptionOrNull()

        assertTrue("expected CancellationException, got $error", error is kotlinx.coroutines.CancellationException)
        assertEquals("the callback should have been polled and returned false", listOf(false), verdicts)
        assertFalse("no WAV may be written for a cancelled chunk", file.exists())
    }

    @Test
    fun synthesize_shouldContinueReturningOne_completesNormally() = runBlocking {
        val harness = harness()
        val engine = object : PiperTtsEngine {
            override fun generate(text: String, shouldContinue: () -> Boolean): PiperAudio {
                assertTrue("default callback must keep going", shouldContinue())
                return PiperAudio(FloatArray(200), 22_050)
            }

            override fun release() = Unit
        }
        val synthesizer = PiperTtsSynthesizer(
            modelManager = harness.manager,
            languageModeProvider = { PiperTtsLanguage.AUTO },
            engineFactory = { engine }
        )
        val file = outputFile()

        synthesizer.synthesize(englishText, file, null)

        assertTrue(file.exists())
        assertTrue(file.length() > 44L)
    }

    @Test
    fun synthesize_writesPlayablePcm16Wav() = runBlocking {
        val harness = harness()
        harness.sampleCount = 1000
        val file = outputFile()

        harness.synthesizer.synthesize(englishText, file, null)

        assertTrue(file.isFile)
        // 44-byte RIFF header + 2 bytes per mono sample.
        assertEquals(44L + 1000L * 2L, file.length())

        val bytes = file.readBytes()
        assertEquals("RIFF", String(bytes, 0, 4))
        assertEquals("WAVE", String(bytes, 8, 4))
        assertEquals("fmt ", String(bytes, 12, 4))
        assertEquals("data", String(bytes, 36, 4))
        assertEquals(1, readInt16(bytes, 22)) // mono
        assertEquals(22_050, readInt32(bytes, 24))
        assertEquals(22_050 * 2, readInt32(bytes, 28)) // byte rate
        assertEquals(16, readInt16(bytes, 34)) // bits per sample
        assertEquals(1000 * 2, readInt32(bytes, 40)) // data size
        assertTrue(bytes.drop(44).any { it != 0.toByte() })
    }

    @Test
    fun writeWav_clampsOutOfRangeSamples() {
        val file = File(tempFolder.root, "clamped.wav")

        PiperTtsSynthesizer.writeWav(
            file,
            floatArrayOf(-2f, 0f, 2f),
            sampleRate = 16_000
        )

        val bytes = file.readBytes()
        assertEquals(44 + 3 * 2, bytes.size)
        assertEquals(-32767, readInt16(bytes, 44))
        assertEquals(0, readInt16(bytes, 46))
        assertEquals(32767, readInt16(bytes, 48))
    }

    @Test
    fun emptyText_isRejectedBeforeLoadingTheVoice() = runBlocking {
        val harness = harness()

        val error = runCatching {
            harness.synthesizer.synthesize("   ", outputFile(), null)
        }.exceptionOrNull()

        assertTrue(error is ApiException)
        assertEquals(0, harness.engineFactoryCalls)
    }

    // --- Lifecycle ---

    @Test
    fun sameVoice_reusesLoadedEngine_languageSwitchReleasesIt() = runBlocking {
        val harness = harness()

        harness.synthesizer.synthesize(englishText, outputFile(), null)
        harness.synthesizer.synthesize(englishText, outputFile(), null)
        assertEquals(1, harness.engineFactoryCalls)

        harness.synthesizer.synthesize(frenchText, outputFile(), null)
        assertEquals(2, harness.engineFactoryCalls)
        assertTrue("previous voice must be freed", harness.engines.first().released)
        assertFalse(harness.engines.last().released)
    }

    @Test
    fun shutdown_releasesEngineAndRejectsFurtherSynthesis() = runBlocking {
        val harness = harness()
        harness.synthesizer.synthesize(englishText, outputFile(), null)

        harness.synthesizer.shutdown()

        assertTrue(harness.engines.first().released)
        val error = runCatching {
            harness.synthesizer.synthesize(englishText, outputFile(), null)
        }.exceptionOrNull()
        assertTrue("expected ApiException, got $error", error is ApiException)
        assertEquals(1, harness.engines.size)
    }

    /**
     * Regression for QA round 1: `shutdown()` used to free the native engine
     * without any synchronization, so a release could land inside an in-flight
     * JNI `generate()` (native use-after-free). The release must now wait for the
     * running synthesis to finish.
     */
    @Test
    fun shutdown_waitsForInFlightGenerateBeforeReleasingTheEngine() = runBlocking {
        val root = File(tempFolder.root, "piper")
        writeVoice(root, PiperTtsModel.ENGLISH_VOICE)

        val generateStarted = CountDownLatch(1)
        val events = Collections.synchronizedList(mutableListOf<String>())
        val activeGenerates = AtomicInteger(0)
        val generateFinished = AtomicBoolean(false)
        val releasedDuringGenerate = AtomicBoolean(false)
        val releasedBeforeGenerateEnded = AtomicBoolean(false)
        val releaseCalls = AtomicInteger(0)

        val synthesizer = PiperTtsSynthesizer(
            modelManager = PiperTtsModelManager(root),
            languageModeProvider = { PiperTtsLanguage.AUTO },
            engineFactory = {
                object : PiperTtsEngine {
                    override fun generate(text: String, shouldContinue: () -> Boolean): PiperAudio {
                        activeGenerates.incrementAndGet()
                        events += "generate-start"
                        generateStarted.countDown()
                        try {
                            // Long enough that shutdown() certainly reaches its
                            // release while this call is still in flight.
                            Thread.sleep(200)
                            return PiperAudio(FloatArray(64) { 0.1f }, 22_050)
                        } finally {
                            events += "generate-end"
                            generateFinished.set(true)
                            activeGenerates.decrementAndGet()
                        }
                    }

                    override fun release() {
                        releaseCalls.incrementAndGet()
                        events += "release"
                        if (activeGenerates.get() != 0) releasedDuringGenerate.set(true)
                        if (!generateFinished.get()) releasedBeforeGenerateEnded.set(true)
                    }
                }
            }
        )

        val output = File(tempFolder.root, "out/shutdown.wav")
        val synthesis = launch(Dispatchers.IO) {
            synthesizer.synthesize(englishText, output, null)
        }
        assertTrue("generate() should start", generateStarted.await(10, TimeUnit.SECONDS))

        val shutdown = launch(Dispatchers.IO) { synthesizer.shutdown() }
        shutdown.join()
        synthesis.join()

        assertEquals("native release() must run exactly once", 1, releaseCalls.get())
        assertFalse("release() overlapped generate()", releasedDuringGenerate.get())
        assertFalse("release() ran before generate() returned", releasedBeforeGenerateEnded.get())
        assertEquals(
            "shutdown() must wait for generate() to leave the engine lock",
            listOf("generate-start", "generate-end", "release"),
            events.toList()
        )
        assertTrue("the in-flight chunk must still be written", output.length() > 44L)
    }

    // --- piper-phonemize frontend (sherpa-onnx >= 2.0 has no espeak-ng) ---

    @Test
    fun engineFactory_receivesTheVoicePhonemizerLanguage() = runBlocking {
        val harness = harness()
        val phonemizerVoices = mutableListOf<String>()
        val synthesizer = PiperTtsSynthesizer(
            modelManager = harness.manager,
            languageModeProvider = { PiperTtsLanguage.AUTO },
            engineFactory = { files ->
                phonemizerVoices += files.phonemizerVoice
                FakeEngine(files.voiceId)
            }
        )

        synthesizer.synthesize(englishText, outputFile(), null)
        synthesizer.synthesize(frenchText, outputFile(), null)

        assertEquals(listOf("en-us", "fr-fr"), phonemizerVoices)
    }

    @Test
    fun phonemizationFailure_isSurfacedWithItsOwnMessage() = runBlocking {
        val harness = harness()
        val synthesizer = PiperTtsSynthesizer(
            modelManager = harness.manager,
            languageModeProvider = { PiperTtsLanguage.AUTO },
            engineFactory = {
                object : PiperTtsEngine {
                    override fun generate(text: String, shouldContinue: () -> Boolean): PiperAudio = throw ApiException(
                        "On-device Piper TTS failed to phonemize text.",
                        0,
                        false
                    )

                    override fun release() = Unit
                }
            }
        )

        val error = runCatching {
            synthesizer.synthesize(englishText, outputFile(), null)
        }.exceptionOrNull()

        assertTrue("expected ApiException, got $error", error is ApiException)
        // The engine's actionable message must not be replaced by the generic
        // "synthesis failed" wrapper.
        assertEquals("On-device Piper TTS failed to phonemize text.", error!!.message)
        assertFalse((error as ApiException).isRetryable)
        assertFalse(outputFile().exists())
    }

    @Test
    fun engineLoadFailure_throwsClearApiException() = runBlocking {
        val harness = Harness(File(tempFolder.root, "piper"))
        writeVoice(harness.root, PiperTtsModel.ENGLISH_VOICE)
        val broken = PiperTtsSynthesizer(
            modelManager = harness.manager,
            languageModeProvider = { PiperTtsLanguage.AUTO },
            engineFactory = { throw IllegalStateException("native load failed") }
        )

        val error = runCatching {
            broken.synthesize(englishText, outputFile(), null)
        }.exceptionOrNull()

        assertTrue("expected ApiException, got $error", error is ApiException)
        assertTrue(error!!.message.orEmpty().contains("Could not load"))
        assertFalse((error as ApiException).isRetryable)
    }

    @Test
    fun concurrentSynthesis_isSerializedOnTheNativeEngine() = runBlocking {
        val harness = harness()
        harness.delayMs = 15
        val active = AtomicInteger(0)
        val maxActive = AtomicInteger(0)
        val concurrencyProbe = PiperTtsSynthesizer(
            modelManager = harness.manager,
            languageModeProvider = { PiperTtsLanguage.AUTO },
            engineFactory = { files ->
                object : PiperTtsEngine {
                    override fun generate(text: String, shouldContinue: () -> Boolean): PiperAudio {
                        val now = active.incrementAndGet()
                        maxActive.updateAndGet { maxOf(it, now) }
                        try {
                            Thread.sleep(15)
                            return PiperAudio(FloatArray(64), 22_050)
                        } finally {
                            active.decrementAndGet()
                        }
                    }

                    override fun release() = Unit
                }
            }
        )

        // TtsProcessor fans out up to three chunks at a time.
        val chunks = listOf(
            "The first chunk is ready.",
            "The second chunk is ready.",
            "The third chunk is ready."
        )
        val files = chunks.mapIndexed { index, chunk ->
            async { File(tempFolder.root, "out/chunk_$index.mp3").also { file ->
                concurrencyProbe.synthesize(chunk, file, null)
            } }
        }.awaitAll()

        assertEquals(3, files.size)
        assertEquals("native generate() must never run concurrently", 1, maxActive.get())
        files.forEach {
            assertNotNull(it)
            assertTrue(it.length() > 44L)
        }
    }

    @Test
    fun sherpaStopCallback_exposesExactJniInvokeSignature() {
        var keepGoing = true
        val callback = SherpaStopCallback { keepGoing }

        // Matches sherpa-onnx's JNI GetMethodID(cls, "invoke", "([F)Ljava/lang/Integer;").
        val method = callback.javaClass.getMethod("invoke", FloatArray::class.java)
        assertEquals(java.lang.Integer::class.java, method.returnType)
        assertEquals(1, method.invoke(callback, floatArrayOf(0.1f, -0.1f)))

        keepGoing = false
        assertEquals(0, method.invoke(callback, floatArrayOf(0.1f)))
    }

    // --- Helpers ---

    private fun readInt16(bytes: ByteArray, offset: Int): Int =
        (((bytes[offset + 1].toInt() shl 8) or (bytes[offset].toInt() and 0xFF)).toShort()).toInt()

    private fun readInt32(bytes: ByteArray, offset: Int): Int =
        (bytes[offset].toInt() and 0xFF) or
            ((bytes[offset + 1].toInt() and 0xFF) shl 8) or
            ((bytes[offset + 2].toInt() and 0xFF) shl 16) or
            ((bytes[offset + 3].toInt() and 0xFF) shl 24)
}
