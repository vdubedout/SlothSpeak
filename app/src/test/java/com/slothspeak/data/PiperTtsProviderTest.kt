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
 * Provider-level tests for the on-device Piper TTS provider (issue #17):
 * selection, the "configured" rule (at least one downloaded voice), the voice
 * language mode, and deletion/fallback interplay with issue #22.
 *
 * Uses the plain-prefs constructor (no Android Keystore) and injects a stub for
 * the Piper voice check, so no models are downloaded.
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34])
class PiperTtsProviderTest {

    private lateinit var context: Context
    private lateinit var prefs: SharedPreferences
    private var voicesInstalled = false

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        prefs = context.getSharedPreferences("test_api_keys_piper", Context.MODE_PRIVATE)
        prefs.edit().clear().commit()
        voicesInstalled = false
    }

    @After
    fun tearDown() {
        prefs.edit().clear().commit()
    }

    private fun manager(voicesInstalled: Boolean = this.voicesInstalled) = ApiKeyManager(prefs) {
        voicesInstalled
    }

    // --- Constants / config resolution ---

    @Test
    fun piperProviderConstant_isStable() {
        assertEquals("piper", ApiKeyManager.TTS_PROVIDER_PIPER)
    }

    @Test
    fun piperConfig_resolvesNoKeyNoBaseUrlNoVoice() {
        val config = ApiKeyManager.resolveTtsConfig(
            providerId = ApiKeyManager.TTS_PROVIDER_PIPER,
            togetherApiKey = "ignored",
            customApiKey = "ignored",
            ttsModel = ApiKeyManager.DEFAULT_TTS_MODEL_TOGETHER,
            ttsVoice = ApiKeyManager.DEFAULT_TTS_VOICE_TOGETHER,
            ttsBaseUrl = ""
        )
        assertEquals("piper", config.provider)
        assertNull(config.baseUrl)
        assertNull(config.apiKey)
        assertEquals("", config.model)
        assertEquals("", config.voice)
    }

    @Test
    fun piperProvider_hasNoModelVoiceOrBaseUrlDefaults() {
        val manager = manager()
        assertEquals("", manager.getTtsModelForProvider(ApiKeyManager.TTS_PROVIDER_PIPER))
        assertEquals("", manager.getTtsVoiceForProvider(ApiKeyManager.TTS_PROVIDER_PIPER))
        assertEquals("", manager.getTtsBaseUrlForProvider(ApiKeyManager.TTS_PROVIDER_PIPER))
    }

    @Test
    fun selectingPiper_persistsAndDrivesEffectiveConfig() {
        val manager = manager(voicesInstalled = true)

        manager.setTtsProvider(ApiKeyManager.TTS_PROVIDER_PIPER)

        assertEquals(ApiKeyManager.TTS_PROVIDER_PIPER, manager.getTtsProvider())
        assertEquals(
            ApiKeyManager.TTS_PROVIDER_PIPER,
            manager.getEffectiveTtsConfig().provider
        )
    }

    // --- Configured rule ---

    @Test
    fun piper_isConfiguredOnlyWithAtLeastOneDownloadedVoice() {
        val withoutVoices = manager(voicesInstalled = false)
        withoutVoices.setTtsProvider(ApiKeyManager.TTS_PROVIDER_PIPER)
        assertFalse(withoutVoices.isTtsConfigured())

        val withVoices = manager(voicesInstalled = true)
        withVoices.setTtsProvider(ApiKeyManager.TTS_PROVIDER_PIPER)
        assertTrue(withVoices.isTtsConfigured())
    }

    @Test
    fun otherProviders_areUnaffectedByThePiperVoiceCheck() {
        val manager = manager(voicesInstalled = false)
        manager.saveSttApiKey("tgp-stt")
        manager.setTtsProvider(ApiKeyManager.TTS_PROVIDER_TOGETHER)

        assertTrue(manager.isTtsConfigured())
    }

    // --- Voice language mode ---

    @Test
    fun voiceLanguage_defaultsToAuto_andPersistsChanges() {
        val manager = manager()
        assertEquals(PiperTtsLanguage.AUTO, manager.getPiperTtsLanguage())

        manager.setPiperTtsLanguage(PiperTtsLanguage.FRENCH)
        assertEquals(PiperTtsLanguage.FRENCH, manager.getPiperTtsLanguage())
        // Survives a new manager over the same prefs (i.e. app restart).
        assertEquals(PiperTtsLanguage.FRENCH, manager().getPiperTtsLanguage())
    }

    // --- Deletion + fallback (issue #22 interplay) ---

    @Test
    fun deleteInactivePiper_keepsActiveProvider_andClearsLanguageMode() {
        val manager = manager(voicesInstalled = true)
        manager.saveSttApiKey("tgp-stt-together")
        manager.setTtsProvider(ApiKeyManager.TTS_PROVIDER_TOGETHER)
        manager.setPiperTtsLanguage(PiperTtsLanguage.FRENCH)

        manager.deleteTtsProvider(ApiKeyManager.TTS_PROVIDER_PIPER)

        assertEquals(ApiKeyManager.TTS_PROVIDER_TOGETHER, manager.getTtsProvider())
        assertTrue(manager.hasSttApiKey())
        assertEquals(PiperTtsLanguage.AUTO, manager.getPiperTtsLanguage())
    }

    @Test
    fun deleteActivePiper_fallsBackToOnDevice_whenNothingElseIsConfigured() {
        val manager = manager(voicesInstalled = true)
        manager.setTtsProvider(ApiKeyManager.TTS_PROVIDER_PIPER)

        manager.deleteTtsProvider(ApiKeyManager.TTS_PROVIDER_PIPER)

        // Piper is excluded from its own fallback chain even though its voices
        // were still on disk when the deletion started (the ViewModel removes
        // them right after), so the always-available system engine takes over.
        assertEquals(ApiKeyManager.TTS_PROVIDER_ONDEVICE, manager.getTtsProvider())
        assertTrue(manager.isTtsConfigured())
    }

    @Test
    fun deleteActivePiper_fallsBackToTogether_whenSttKeyPresent() {
        val manager = manager(voicesInstalled = true)
        manager.saveSttApiKey("tgp-stt-together")
        manager.setTtsProvider(ApiKeyManager.TTS_PROVIDER_PIPER)

        manager.deleteTtsProvider(ApiKeyManager.TTS_PROVIDER_PIPER)

        assertEquals(ApiKeyManager.TTS_PROVIDER_TOGETHER, manager.getTtsProvider())
        assertTrue(manager.isTtsConfigured())
    }

    @Test
    fun deleteActiveCustom_prefersPiperOverOnDevice_whenVoicesInstalled() {
        val manager = manager(voicesInstalled = true)
        manager.setTtsProvider(ApiKeyManager.TTS_PROVIDER_CUSTOM)
        manager.setTtsBaseUrl("http://192.168.1.100:8000/v1/")
        manager.setTtsModel("orpheus-vllm")

        manager.deleteTtsProvider(ApiKeyManager.TTS_PROVIDER_CUSTOM)

        assertEquals(ApiKeyManager.TTS_PROVIDER_PIPER, manager.getTtsProvider())
        assertTrue(manager.isTtsConfigured())
    }

    @Test
    fun deleteActiveCustom_skipsPiper_whenNoVoicesInstalled() {
        val manager = manager(voicesInstalled = false)
        manager.setTtsProvider(ApiKeyManager.TTS_PROVIDER_CUSTOM)
        manager.setTtsBaseUrl("http://192.168.1.100:8000/v1/")
        manager.setTtsModel("orpheus-vllm")

        manager.deleteTtsProvider(ApiKeyManager.TTS_PROVIDER_CUSTOM)

        assertEquals(ApiKeyManager.TTS_PROVIDER_ONDEVICE, manager.getTtsProvider())
    }

    @Test
    fun piperCanBeReAddedAfterDeletion() {
        val manager = manager(voicesInstalled = true)
        manager.setTtsProvider(ApiKeyManager.TTS_PROVIDER_PIPER)
        manager.deleteTtsProvider(ApiKeyManager.TTS_PROVIDER_PIPER)

        manager.setTtsProvider(ApiKeyManager.TTS_PROVIDER_PIPER)

        assertEquals(ApiKeyManager.TTS_PROVIDER_PIPER, manager.getTtsProvider())
        assertTrue(manager.isTtsConfigured())
    }
}
