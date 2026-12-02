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
 * Delete-behavior tests for TTS providers (issue #22): every provider can be
 * deleted — including the active one — while shared keys (the OpenAI LLM key
 * and the Together STT key) must survive.
 *
 * Uses the plain-prefs constructor (no Android Keystore), like ToolConfigManagerTest.
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34])
class ApiKeyManagerTtsDeleteTest {

    private lateinit var context: Context
    private lateinit var prefs: SharedPreferences
    private lateinit var manager: ApiKeyManager

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        prefs = context.getSharedPreferences("test_api_keys_tts_delete", Context.MODE_PRIVATE)
        prefs.edit().clear().commit()
        manager = ApiKeyManager(prefs)
    }

    @After
    fun tearDown() {
        prefs.edit().clear().commit()
    }

    /** Configures the Custom TTS provider and makes it the active one. */
    private fun configureCustom(baseUrl: String = "http://192.168.1.100:8000/v1/") {
        manager.setTtsProvider(ApiKeyManager.TTS_PROVIDER_CUSTOM)
        manager.setTtsBaseUrl(baseUrl)
        manager.setTtsModel("orpheus-vllm")
        manager.setTtsVoice("tara")
        manager.saveTtsCustomApiKey("custom-tts-key")
    }

    // --- Inactive deletions must not disturb the active selection ---

    @Test
    fun deleteInactiveCustom_clearsConfig_butKeepsSharedKeysAndActiveProvider() {
        manager.saveKey("sk-llm-openai")
        manager.saveSttApiKey("tgp-stt-together")
        configureCustom()
        manager.setTtsProvider(ApiKeyManager.TTS_PROVIDER_ONDEVICE)

        manager.deleteTtsProvider(ApiKeyManager.TTS_PROVIDER_CUSTOM)

        // Dedicated custom config is gone.
        assertEquals("", manager.getTtsBaseUrlForProvider(ApiKeyManager.TTS_PROVIDER_CUSTOM))
        assertEquals("", manager.getTtsModelForProvider(ApiKeyManager.TTS_PROVIDER_CUSTOM))
        assertEquals("", manager.getTtsVoiceForProvider(ApiKeyManager.TTS_PROVIDER_CUSTOM))
        assertNull(manager.getTtsCustomApiKey())
        // Shared keys survive: LLM OpenAI + STT Together.
        assertTrue(manager.hasKey())
        assertTrue(manager.hasSttApiKey())
        // Active selection is untouched.
        assertEquals(ApiKeyManager.TTS_PROVIDER_ONDEVICE, manager.getTtsProvider())
        assertTrue(manager.isTtsConfigured())
    }

    @Test
    fun deleteInactiveOpenAi_clearsTtsOverrides_only() {
        manager.saveKey("sk-llm-openai")
        manager.setSelectedCompatProviderId("llm-provider-x")
        manager.setTtsProvider(ApiKeyManager.TTS_PROVIDER_OPENAI)
        manager.setTtsModel("tuned-openai")
        manager.setTtsVoice("ash")
        manager.setTtsProvider(ApiKeyManager.TTS_PROVIDER_ONDEVICE)

        manager.deleteTtsProvider(ApiKeyManager.TTS_PROVIDER_OPENAI)

        // TTS overrides reset to defaults; the OpenAI key and the LLM provider selection survive.
        assertEquals(
            ApiKeyManager.DEFAULT_TTS_MODEL_OPENAI,
            manager.getTtsModelForProvider(ApiKeyManager.TTS_PROVIDER_OPENAI)
        )
        assertEquals(
            ApiKeyManager.DEFAULT_TTS_VOICE_OPENAI,
            manager.getTtsVoiceForProvider(ApiKeyManager.TTS_PROVIDER_OPENAI)
        )
        assertTrue(manager.hasKey())
        assertEquals("llm-provider-x", manager.getSelectedCompatProviderId())
        assertEquals(ApiKeyManager.TTS_PROVIDER_ONDEVICE, manager.getTtsProvider())
    }

    // --- Active deletions fall back to the next configured provider ---

    @Test
    fun deleteActiveCustom_fallsBackToOpenAi_whenLlmKeyPresent() {
        manager.saveKey("sk-llm-openai")
        configureCustom()

        manager.deleteTtsProvider(ApiKeyManager.TTS_PROVIDER_CUSTOM)

        assertEquals(ApiKeyManager.TTS_PROVIDER_OPENAI, manager.getTtsProvider())
        assertTrue(manager.isTtsConfigured())
    }

    @Test
    fun deleteActiveCustom_withoutSharedKeys_fallsBackToOnDevice() {
        configureCustom()

        manager.deleteTtsProvider(ApiKeyManager.TTS_PROVIDER_CUSTOM)

        assertEquals(ApiKeyManager.TTS_PROVIDER_ONDEVICE, manager.getTtsProvider())
        assertTrue(manager.isTtsConfigured())
    }

    @Test
    fun deleteActiveOpenAi_keepsLlmKeyAndFallsBackToTogether() {
        manager.saveKey("sk-llm-openai")
        manager.saveSttApiKey("tgp-stt-together")
        manager.setSelectedCompatProviderId("llm-provider-x")
        manager.setTtsProvider(ApiKeyManager.TTS_PROVIDER_OPENAI)
        manager.setTtsModel("tuned-openai")
        manager.setTtsVoice("ash")

        manager.deleteTtsProvider(ApiKeyManager.TTS_PROVIDER_OPENAI)

        // Next configured provider in order (Together, via its STT key).
        assertEquals(ApiKeyManager.TTS_PROVIDER_TOGETHER, manager.getTtsProvider())
        assertTrue(manager.isTtsConfigured())
        // The LLM configuration (key + active provider selection) is untouched.
        assertTrue(manager.hasKey())
        assertEquals("llm-provider-x", manager.getSelectedCompatProviderId())
        // TTS model/voice overrides were reset to defaults.
        assertEquals(
            ApiKeyManager.DEFAULT_TTS_MODEL_OPENAI,
            manager.getTtsModelForProvider(ApiKeyManager.TTS_PROVIDER_OPENAI)
        )
    }

    @Test
    fun deleteActiveTogether_keepsSttKeyAndSttProvider_fallsBackToCustom() {
        manager.saveSttApiKey("tgp-stt-together")
        manager.setSttProvider(ApiKeyManager.STT_PROVIDER_TOGETHER)
        configureCustom()
        // Together TTS on top of the shared STT key.
        manager.setTtsProvider(ApiKeyManager.TTS_PROVIDER_TOGETHER)
        manager.setTtsModel("orph")
        manager.setTtsVoice("tara-custom")

        manager.deleteTtsProvider(ApiKeyManager.TTS_PROVIDER_TOGETHER)

        // Falls back to the still-configured Custom entry.
        assertEquals(ApiKeyManager.TTS_PROVIDER_CUSTOM, manager.getTtsProvider())
        assertTrue(manager.isTtsConfigured())
        // The shared Together STT key and the STT provider choice survive.
        assertTrue(manager.hasSttApiKey())
        assertEquals(ApiKeyManager.STT_PROVIDER_TOGETHER, manager.getSttProvider())
        // Together TTS overrides reset to defaults.
        assertEquals(
            ApiKeyManager.DEFAULT_TTS_MODEL_TOGETHER,
            manager.getTtsModelForProvider(ApiKeyManager.TTS_PROVIDER_TOGETHER)
        )
    }

    @Test
    fun deleteActiveOnDevice_fallsBackToConfiguredProvider() {
        manager.saveKey("sk-llm-openai")
        manager.setTtsProvider(ApiKeyManager.TTS_PROVIDER_ONDEVICE)

        manager.deleteTtsProvider(ApiKeyManager.TTS_PROVIDER_ONDEVICE)

        assertEquals(ApiKeyManager.TTS_PROVIDER_OPENAI, manager.getTtsProvider())
        assertTrue(manager.isTtsConfigured())
    }

    @Test
    fun deleteActiveOnDevice_whenNothingElseConfigured_clearsSelection() {
        manager.setTtsProvider(ApiKeyManager.TTS_PROVIDER_ONDEVICE)

        manager.deleteTtsProvider(ApiKeyManager.TTS_PROVIDER_ONDEVICE)

        // No provider is left: the selection is cleared and TTS counts as
        // unconfigured until the user re-adds one via "Add provider".
        assertEquals("", manager.getTtsProvider())
        assertFalse(manager.isTtsConfigured())
    }

    @Test
    fun deletedCustom_canBeReAddedViaAddProviderFlow() {
        configureCustom()
        manager.deleteTtsProvider(ApiKeyManager.TTS_PROVIDER_CUSTOM)
        assertEquals(ApiKeyManager.TTS_PROVIDER_ONDEVICE, manager.getTtsProvider())

        // "Add provider" flow: select Custom and save its config again.
        configureCustom(baseUrl = "http://10.0.0.5:9000/v1/")

        assertEquals(ApiKeyManager.TTS_PROVIDER_CUSTOM, manager.getTtsProvider())
        assertEquals("http://10.0.0.5:9000/v1/", manager.getTtsBaseUrl())
        assertTrue(manager.isTtsConfigured())
    }
}
