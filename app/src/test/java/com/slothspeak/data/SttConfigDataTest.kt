package com.slothspeak.data

import android.content.Context
import android.content.SharedPreferences
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/**
 * Data-layer tests for STT config resolution via ApiKeyManager.resolveSttConfig(),
 * Custom STT API key isolation, and isSttConfigured().
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34])
class SttConfigDataTest {

    private lateinit var prefs: SharedPreferences

    @Before
    fun setUp() {
        val context: Context = ApplicationProvider.getApplicationContext()
        prefs = context.getSharedPreferences("test_stt_config_data", Context.MODE_PRIVATE)
        prefs.edit().clear().commit()
    }

    @After
    fun tearDown() {
        prefs.edit().clear().commit()
    }

    @Test
    fun defaultProviderIsFuto() {
        assertEquals("futo", ApiKeyManager.STT_PROVIDER_FUTO)
        val manager = ApiKeyManager(prefs)
        assertEquals(ApiKeyManager.STT_PROVIDER_FUTO, manager.getSttProvider())
        assertFalse(manager.isSttConfigured())
    }

    @Test
    fun togetherPreset_resolves_togetherBase_andDefaultModel() {
        val config = ApiKeyManager.resolveSttConfig(
            providerId = ApiKeyManager.STT_PROVIDER_TOGETHER,
            togetherApiKey = "tgp-together-xyz",
            customSttApiKey = "ignored-custom-key",
            sttModel = ApiKeyManager.DEFAULT_STT_MODEL_TOGETHER,
            sttBaseUrl = ""
        )
        assertEquals("https://api.together.ai/v1/", config.baseUrl)
        assertEquals("tgp-together-xyz", config.apiKey)
        assertEquals("openai/whisper-large-v3", config.model)
        assertEquals("Together", config.providerLabel)
        assertEquals(ApiKeyManager.STT_PROVIDER_TOGETHER, config.providerId)
        assertFalse(config.onDevice)
    }

    @Test
    fun togetherPreset_withNullTogetherKey_resolvesNullKey() {
        val config = ApiKeyManager.resolveSttConfig(
            providerId = ApiKeyManager.STT_PROVIDER_TOGETHER,
            togetherApiKey = null,
            customSttApiKey = "custom-should-not-leak",
            sttModel = ApiKeyManager.DEFAULT_STT_MODEL_TOGETHER,
            sttBaseUrl = ""
        )
        assertNull(config.apiKey)
    }

    @Test
    fun customPreset_usesCustomKey_andNeverReceivesTogetherKey() {
        val config = ApiKeyManager.resolveSttConfig(
            providerId = ApiKeyManager.STT_PROVIDER_CUSTOM,
            togetherApiKey = "tgp-together-must-not-leak",
            customSttApiKey = null,
            sttModel = "my-whisper-model",
            sttBaseUrl = "http://192.168.1.100:8000/v1/"
        )
        assertEquals("http://192.168.1.100:8000/v1/", config.baseUrl)
        assertNull(config.apiKey)
        assertEquals("my-whisper-model", config.model)
        assertEquals("Custom", config.providerLabel)
        assertEquals(ApiKeyManager.STT_PROVIDER_CUSTOM, config.providerId)
        assertFalse(config.onDevice)

        val withCustomKey = ApiKeyManager.resolveSttConfig(
            providerId = ApiKeyManager.STT_PROVIDER_CUSTOM,
            togetherApiKey = "tgp-together-must-not-leak",
            customSttApiKey = "custom-secret",
            sttModel = "my-whisper-model",
            sttBaseUrl = "http://192.168.1.100:8000/v1/"
        )
        assertEquals("custom-secret", withCustomKey.apiKey)
    }

    @Test
    fun customPreset_withBlankKey_resolvesNullKey() {
        val config = ApiKeyManager.resolveSttConfig(
            providerId = ApiKeyManager.STT_PROVIDER_CUSTOM,
            togetherApiKey = "tgp-together",
            customSttApiKey = "   ",
            sttModel = "my-whisper-model",
            sttBaseUrl = "http://192.168.1.100:8000/v1/"
        )
        assertNull(config.apiKey)
    }

    @Test
    fun customSttKey_isIsolatedFromTogetherKeyInPreferences() {
        val manager = ApiKeyManager(prefs)
        manager.saveSttApiKey("tgp-together")
        manager.setSttProvider(ApiKeyManager.STT_PROVIDER_CUSTOM)
        manager.setSttBaseUrl("http://192.168.1.100:8000/v1/")
        manager.setSttModel("whisper-local")

        // No custom key saved yet -> Custom STT must have null apiKey despite Together key.
        assertFalse(manager.hasSttCustomApiKey())
        assertNull(manager.getEffectiveSttConfig().apiKey)

        // Saving/deleting Custom key leaves Together key intact and vice versa.
        manager.saveSttCustomApiKey("custom-secret")
        assertTrue(manager.hasSttCustomApiKey())
        assertEquals("custom-secret", manager.getEffectiveSttConfig().apiKey)
        assertEquals("tgp-together", manager.getSttApiKey())

        manager.deleteSttCustomApiKey()
        assertFalse(manager.hasSttCustomApiKey())
        assertNull(manager.getEffectiveSttConfig().apiKey)
        assertEquals("tgp-together", manager.getSttApiKey())
    }

    @Test
    fun unknownProvider_fallsBackToFuto() {
        val config = ApiKeyManager.resolveSttConfig(
            providerId = "nonexistent",
            togetherApiKey = "ignored",
            customSttApiKey = "ignored",
            sttModel = "",
            sttBaseUrl = ""
        )
        assertEquals("", config.baseUrl)
        assertNull(config.apiKey)
        assertEquals(ApiKeyManager.DEFAULT_STT_MODEL_FUTO, config.model)
        assertEquals("FUTO", config.providerLabel)
        assertEquals(ApiKeyManager.STT_PROVIDER_FUTO, config.providerId)
        assertTrue(config.onDevice)
    }

    @Test
    fun setSttBaseUrl_normalizesTrailingSlash() {
        val manager = ApiKeyManager(prefs)
        manager.setSttBaseUrl("http://x:8000/v1")
        assertEquals("http://x:8000/v1/", manager.getSttBaseUrlForProvider(ApiKeyManager.STT_PROVIDER_CUSTOM))
    }

    @Test
    fun futoPreset_resolvesOnDeviceConfig_withNoKeyOrBaseUrl() {
        val config = ApiKeyManager.resolveSttConfig(
            providerId = ApiKeyManager.STT_PROVIDER_FUTO,
            togetherApiKey = "should-not-be-used",
            customSttApiKey = "should-not-be-used",
            sttModel = "ignored-model",
            sttBaseUrl = "http://ignored"
        )
        assertEquals("", config.baseUrl)
        assertNull(config.apiKey)
        assertEquals(ApiKeyManager.DEFAULT_STT_MODEL_FUTO, config.model)
        assertEquals("FUTO", config.providerLabel)
        assertEquals(ApiKeyManager.STT_PROVIDER_FUTO, config.providerId)
        assertTrue(config.onDevice)
    }

    @Test
    fun isSttConfigured_coversEveryProvider() {
        val manager = ApiKeyManager(prefs)

        // FUTO (default)
        assertFalse(manager.isSttConfigured { false })
        assertTrue(manager.isSttConfigured { true })

        // Together
        manager.setSttProvider(ApiKeyManager.STT_PROVIDER_TOGETHER)
        assertFalse(manager.isSttConfigured { true })
        manager.saveSttApiKey("tgp-key")
        assertTrue(manager.isSttConfigured { false })

        // Custom: requires non-blank baseUrl and model; key is optional
        manager.setSttProvider(ApiKeyManager.STT_PROVIDER_CUSTOM)
        assertFalse(manager.isSttConfigured { true })
        manager.setSttBaseUrl("http://127.0.0.1:8000/v1/")
        assertFalse(manager.isSttConfigured { true })
        manager.setSttModel("whisper-small")
        assertTrue(manager.isSttConfigured { false })

        // Unknown falls back to FUTO check
        manager.setSttProvider("unknown")
        assertFalse(manager.isSttConfigured { false })
        assertTrue(manager.isSttConfigured { true })
    }

    @Test
    fun remotePresets_areNotOnDevice() {
        val together = ApiKeyManager.resolveSttConfig(
            providerId = ApiKeyManager.STT_PROVIDER_TOGETHER,
            togetherApiKey = "tgp",
            customSttApiKey = null,
            sttModel = "",
            sttBaseUrl = ""
        )
        val custom = ApiKeyManager.resolveSttConfig(
            providerId = ApiKeyManager.STT_PROVIDER_CUSTOM,
            togetherApiKey = null,
            customSttApiKey = null,
            sttModel = "m",
            sttBaseUrl = "http://localhost:8000/v1/"
        )
        assertFalse(together.onDevice)
        assertFalse(custom.onDevice)
        assertEquals(ApiKeyManager.STT_PROVIDER_TOGETHER, together.providerId)
        assertEquals(ApiKeyManager.STT_PROVIDER_CUSTOM, custom.providerId)
    }

    @Test
    fun futoModelSpec_coversStreamingMultilingualModel() {
        assertEquals("nemotron-3.5-asr-streaming-0.6b-560ms-int8", FutoSttModel.ID)
        assertEquals(4, FutoSttModel.files.size)
        assertEquals(
            FutoSttModel.files.size,
            FutoSttModel.files.map { it.name }.toSet().size
        )
        assertTrue(FutoSttModel.totalBytes > 600L * 1024L * 1024L)
        assertTrue(FutoSttModel.files.all { it.sizeBytes > 0 })
    }

    @Test
    fun futoLanguages_includeEnglishAndFrench() {
        val ids = FutoSttLanguage.options.map { it.first }
        assertTrue(ids.contains(FutoSttLanguage.ENGLISH))
        assertTrue(ids.contains(FutoSttLanguage.FRENCH))
        assertTrue(ids.contains(FutoSttLanguage.AUTO))
        assertEquals("Français", FutoSttLanguage.label(FutoSttLanguage.FRENCH))
    }

    @Test
    fun futoSelectModelFiles_prefersInt8CanonicalNames() {
        val selection = FutoSttModel.selectModelFiles(
            listOf(
                "encoder.onnx",
                "encoder.int8.onnx",
                "decoder.int8.onnx",
                "joiner.int8.onnx",
                "tokens.txt"
            )
        )
        assertEquals("encoder.int8.onnx", selection?.encoder)
        assertEquals("decoder.int8.onnx", selection?.decoder)
        assertEquals("joiner.int8.onnx", selection?.joiner)
        assertEquals("tokens.txt", selection?.tokens)
    }

    @Test
    fun futoSelectModelFiles_acceptsRenamedExports() {
        val selection = FutoSttModel.selectModelFiles(
            listOf(
                "nemotron_encoder.onnx",
                "nemotron_decoder.onnx",
                "nemotron_joiner.onnx",
                "tokens.txt"
            )
        )
        assertEquals("nemotron_encoder.onnx", selection?.encoder)
        assertEquals("nemotron_decoder.onnx", selection?.decoder)
        assertEquals("nemotron_joiner.onnx", selection?.joiner)
    }

    @Test
    fun futoSelectModelFiles_rejectsIncompleteFolder() {
        assertNull(
            FutoSttModel.selectModelFiles(
                listOf("encoder.int8.onnx", "decoder.int8.onnx", "joiner.int8.onnx")
            )
        )
    }
}
