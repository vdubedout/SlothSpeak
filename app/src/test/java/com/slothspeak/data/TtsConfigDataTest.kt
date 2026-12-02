package com.slothspeak.data

import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/**
 * Data-layer tests for TTS config resolution via ApiKeyManager.resolveTtsConfig().
 * Pure-function tests — no SharedPreferences dependency needed.
 * Runs under Robolectric for org.json (Android SDK) availability.
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34])
class TtsConfigDataTest {

    @Test
    fun togetherPreset_resolves_togetherBase_andDefaultModelAndVoice() {
        val config = ApiKeyManager.resolveTtsConfig(
            providerId = ApiKeyManager.TTS_PROVIDER_TOGETHER,
            togetherApiKey = "tgp-together-xyz",
            customApiKey = null,
            ttsModel = ApiKeyManager.DEFAULT_TTS_MODEL_TOGETHER,
            ttsVoice = ApiKeyManager.DEFAULT_TTS_VOICE_TOGETHER,
            ttsBaseUrl = ""
        )
        assertEquals("together", config.provider)
        assertEquals("https://api.together.ai/v1/", config.baseUrl)
        assertEquals("tgp-together-xyz", config.apiKey)
        assertEquals("canopylabs/orpheus-3b-0.1-ft", config.model)
        assertEquals("tara", config.voice)
    }

    @Test
    fun togetherPreset_withNullTogetherKey_resolvesNullKey() {
        val config = ApiKeyManager.resolveTtsConfig(
            providerId = ApiKeyManager.TTS_PROVIDER_TOGETHER,
            togetherApiKey = null,
            customApiKey = null,
            ttsModel = ApiKeyManager.DEFAULT_TTS_MODEL_TOGETHER,
            ttsVoice = ApiKeyManager.DEFAULT_TTS_VOICE_TOGETHER,
            ttsBaseUrl = ""
        )
        assertNull(config.apiKey)
    }

    @Test
    fun customPreset_withBlankKey_resolvesNullKey() {
        val config = ApiKeyManager.resolveTtsConfig(
            providerId = ApiKeyManager.TTS_PROVIDER_CUSTOM,
            togetherApiKey = null,
            customApiKey = "",  // blank → null
            ttsModel = "my-tts-model",
            ttsVoice = "custom-voice",
            ttsBaseUrl = "http://192.168.1.100:8000/v1/"
        )
        assertEquals("custom", config.provider)
        assertEquals("http://192.168.1.100:8000/v1/", config.baseUrl)
        assertNull(config.apiKey)
        assertEquals("my-tts-model", config.model)
        assertEquals("custom-voice", config.voice)
    }

    @Test
    fun customPreset_normalizesBaseUrl_trailingSlash() {
        // Pass a slashless URL; resolver adds the trailing slash
        val config = ApiKeyManager.resolveTtsConfig(
            providerId = ApiKeyManager.TTS_PROVIDER_CUSTOM,
            togetherApiKey = null,
            customApiKey = null,
            ttsModel = "m",
            ttsVoice = "v",
            ttsBaseUrl = "http://192.168.1.100:8000/v1"  // no trailing slash
        )
        assertEquals("http://192.168.1.100:8000/v1/", config.baseUrl)
    }

    @Test
    fun ondevicePreset_resolves_noKey_noBaseUrl() {
        val config = ApiKeyManager.resolveTtsConfig(
            providerId = ApiKeyManager.TTS_PROVIDER_ONDEVICE,
            togetherApiKey = "ignored",
            customApiKey = "ignored",
            ttsModel = "",
            ttsVoice = "",
            ttsBaseUrl = ""
        )
        assertEquals("ondevice", config.provider)
        assertNull(config.baseUrl)
        assertNull(config.apiKey)
        assertEquals("", config.model)
        assertEquals("", config.voice)
    }

    @Test
    fun piperPreset_resolves_noKey_noBaseUrl() {
        val config = ApiKeyManager.resolveTtsConfig(
            providerId = ApiKeyManager.TTS_PROVIDER_PIPER,
            togetherApiKey = "ignored",
            customApiKey = "ignored",
            ttsModel = "",
            ttsVoice = "",
            ttsBaseUrl = ""
        )
        assertEquals("piper", config.provider)
        assertNull(config.baseUrl)
        assertNull(config.apiKey)
        assertEquals("", config.model)
        assertEquals("", config.voice)
    }

    @Test
    fun unknownProvider_fallsBackToOnDevice() {
        val config = ApiKeyManager.resolveTtsConfig(
            providerId = "nonexistent",
            togetherApiKey = "ignored",
            customApiKey = "ignored",
            ttsModel = "ignored",
            ttsVoice = "ignored",
            ttsBaseUrl = "http://ignored"
        )
        assertEquals("ondevice", config.provider)
        assertNull(config.baseUrl)
        assertNull(config.apiKey)
        assertEquals("", config.model)
        assertEquals("", config.voice)
    }
}
