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

@RunWith(AndroidJUnit4::class)
@Config(sdk = [34])
class ApiKeyManagerLegacyPrefsMigrationTest {

    private lateinit var prefs: SharedPreferences

    @Before
    fun setUp() {
        val context: Context = ApplicationProvider.getApplicationContext()
        prefs = context.getSharedPreferences("test_legacy_prefs_migration", Context.MODE_PRIVATE)
        prefs.edit().clear().commit()
    }

    @After
    fun tearDown() {
        prefs.edit().clear().commit()
    }

    @Test
    fun freshManager_defaultsToFutoSttAndOnDeviceTts() {
        val manager = ApiKeyManager(prefs)

        assertEquals(ApiKeyManager.STT_PROVIDER_FUTO, manager.getSttProvider())
        assertEquals(ApiKeyManager.TTS_PROVIDER_ONDEVICE, manager.getTtsProvider())
        assertTrue(manager.isTtsConfigured())
        assertFalse(manager.isSttConfigured())
        assertTrue(prefs.getBoolean(LegacyPrefsMigration.KEY_MIGRATED_V2, false))
    }

    @Test
    fun openaiSttAndTts_migrateToFutoAndOnDevice() {
        prefs.edit()
            .putString("stt_provider", "openai")
            .putString("tts_provider", "openai")
            .commit()

        val manager = ApiKeyManager(prefs)

        assertEquals(ApiKeyManager.STT_PROVIDER_FUTO, manager.getSttProvider())
        assertEquals(ApiKeyManager.TTS_PROVIDER_ONDEVICE, manager.getTtsProvider())
    }

    @Test
    fun missingSttAndTts_migrateToFutoAndOnDevice() {
        prefs.edit()
            .putString("openai_api_key", "sk-legacy")
            .commit()

        val manager = ApiKeyManager(prefs)

        assertEquals(ApiKeyManager.STT_PROVIDER_FUTO, manager.getSttProvider())
        assertEquals(ApiKeyManager.TTS_PROVIDER_ONDEVICE, manager.getTtsProvider())
    }

    @Test
    fun blankTtsProvider_isPreservedWhenUserDeletedAllProviders() {
        prefs.edit()
            .putString("tts_provider", "")
            .commit()

        val manager = ApiKeyManager(prefs)

        assertEquals("", manager.getTtsProvider())
        assertFalse(manager.isTtsConfigured())
    }

    @Test
    fun nonOpenAiSpeechProviders_arePreserved() {
        prefs.edit()
            .putString("stt_provider", ApiKeyManager.STT_PROVIDER_TOGETHER)
            .putString("tts_provider", ApiKeyManager.TTS_PROVIDER_PIPER)
            .commit()

        val manager = ApiKeyManager(prefs)

        assertEquals(ApiKeyManager.STT_PROVIDER_TOGETHER, manager.getSttProvider())
        assertEquals(ApiKeyManager.TTS_PROVIDER_PIPER, manager.getTtsProvider())
    }

    // --- QA 1B: upgraders on the Custom STT provider keep an authenticated endpoint ---

    @Test
    fun customSttWithOnlySharedKey_copiesItToCustomKeyAndKeepsItForTogether() {
        prefs.edit()
            .putString("stt_provider", ApiKeyManager.STT_PROVIDER_CUSTOM)
            .putString("stt_api_key", "tgp-shared-before-split")
            .commit()

        val manager = ApiKeyManager(prefs)

        assertEquals(ApiKeyManager.STT_PROVIDER_CUSTOM, manager.getSttProvider())
        // Custom transcription now authenticates instead of 401-ing …
        assertEquals("tgp-shared-before-split", manager.getSttCustomApiKey())
        // … and the original key is untouched for Together.
        assertEquals("tgp-shared-before-split", manager.getSttApiKey())
    }

    @Test
    fun customSttWithExistingCustomKey_isNotOverwritten() {
        prefs.edit()
            .putString("stt_provider", ApiKeyManager.STT_PROVIDER_CUSTOM)
            .putString("stt_api_key", "tgp-together")
            .putString("stt_custom_api_key", "custom-secret")
            .commit()

        val manager = ApiKeyManager(prefs)

        assertEquals("custom-secret", manager.getSttCustomApiKey())
        assertEquals("tgp-together", manager.getSttApiKey())
    }

    @Test
    fun customSttWithoutUsableSharedKey_leavesCustomKeyAbsent() {
        prefs.edit()
            .putString("stt_provider", ApiKeyManager.STT_PROVIDER_CUSTOM)
            .putString("stt_api_key", "   ") // blank: nothing to copy
            .commit()

        val manager = ApiKeyManager(prefs)

        assertEquals(ApiKeyManager.STT_PROVIDER_CUSTOM, manager.getSttProvider())
        assertNull(manager.getSttCustomApiKey())
    }

    @Test
    fun customSttWithNoSharedKeyAtAll_leavesCustomKeyAbsent() {
        prefs.edit()
            .putString("stt_provider", ApiKeyManager.STT_PROVIDER_CUSTOM)
            .commit()

        val manager = ApiKeyManager(prefs)

        assertNull(manager.getSttCustomApiKey())
    }

    @Test
    fun togetherStt_doesNotCopySharedKeyIntoCustomKey() {
        prefs.edit()
            .putString("stt_provider", ApiKeyManager.STT_PROVIDER_TOGETHER)
            .putString("stt_api_key", "tgp-together")
            .commit()

        val manager = ApiKeyManager(prefs)

        assertNull(manager.getSttCustomApiKey())
        assertEquals("tgp-together", manager.getSttApiKey())
    }

    @Test
    fun customSttKeyCopy_isOneShot_andNotRepeatedOnSecondRun() {
        prefs.edit()
            .putString("stt_provider", ApiKeyManager.STT_PROVIDER_CUSTOM)
            .putString("stt_api_key", "tgp-shared")
            .commit()

        val first = ApiKeyManager(prefs)
        assertEquals("tgp-shared", first.getSttCustomApiKey())

        // The user later clears the Custom key on purpose: a second migration run must not resurrect it.
        first.deleteSttCustomApiKey()
        LegacyPrefsMigration.run(prefs)

        assertNull(first.getSttCustomApiKey())
    }

    @Test
    fun legacyKeys_arePurged_andNonLegacyKeys_arePreserved() {
        prefs.edit()
            .putString("openai_api_key", "sk-openai")
            .putString("gemini_api_key", "AIza-gemini")
            .putString("claude_api_key", "sk-ant-claude")
            .putString("grok_api_key", "xai-grok")
            .putString("selected_model", "gpt-6.2-astra")
            .putString("reasoning_effort", "high")
            .putString("gemini_thinking_level", "high")
            .putString("claude_effort", "high")
            .putBoolean("xsearch_enabled", true)
            .putString("llm_model_openai", "gpt-6.2-astra")
            .putString("llm_model_gemini", "gemini-4-carbon")
            .putString("llm_model_claude", "claude-opus-5-5")
            .putString("llm_model_grok", "grok-4.7")
            .putString("selected_voice", "marin")
            .putString("tts_instructions", "Speak slowly")
            .putString("stt_model_openai", "gpt-4o-transcribe")
            .putString("tts_model_openai", "gpt-4o-mini-tts")
            .putString("tts_voice_openai", "nova")
            // Keys that MUST survive:
            .putString("stt_api_key", "tgp-together")
            .putString("stt_custom_api_key", "custom-stt-secret")
            .putString("tts_custom_api_key", "custom-tts-secret")
            .putString("selected_compat_provider_id", "zai-1")
            .putString("system_prompt", "Be concise.")
            .putString("follow_up_prompt", "Anything else?")
            .putBoolean("ping_before_reading", true)
            .putFloat("playback_speed", 1.25f)
            .putBoolean("interactive_voice_enabled", true)
            .putInt("silence_timeout_ms", 3000)
            .putBoolean("wake_word_enabled", true)
            .commit()

        val manager = ApiKeyManager(prefs)

        val purgedKeys = listOf(
            "openai_api_key",
            "gemini_api_key",
            "claude_api_key",
            "grok_api_key",
            "selected_model",
            "reasoning_effort",
            "gemini_thinking_level",
            "claude_effort",
            "xsearch_enabled",
            "llm_model_openai",
            "llm_model_gemini",
            "llm_model_claude",
            "llm_model_grok",
            "selected_voice",
            "tts_instructions",
            "stt_model_openai",
            "tts_model_openai",
            "tts_voice_openai"
        )
        purgedKeys.forEach { key ->
            assertFalse("Expected $key to be purged", prefs.contains(key))
        }

        assertEquals("tgp-together", manager.getSttApiKey())
        assertEquals("custom-stt-secret", manager.getSttCustomApiKey())
        assertEquals("custom-tts-secret", manager.getTtsCustomApiKey())
        assertEquals("zai-1", manager.getSelectedCompatProviderId())
        assertEquals("Be concise.", manager.getSystemPrompt())
        assertEquals("Anything else?", manager.getFollowUpPrompt())
        assertTrue(manager.getPingBeforeReading())
        assertEquals(1.25f, manager.getPlaybackSpeed(), 0.001f)
        assertTrue(manager.getInteractiveVoiceEnabled())
        assertEquals(3000, manager.getSilenceTimeoutMs())
        assertTrue(manager.getWakeWordEnabled())
    }

    @Test
    fun migration_isIdempotent_andDoesNotOverwriteUserChangesOnSecondRun() {
        prefs.edit()
            .putString("stt_provider", "openai")
            .putString("tts_provider", "openai")
            .commit()

        val first = ApiKeyManager(prefs)
        assertEquals(ApiKeyManager.STT_PROVIDER_FUTO, first.getSttProvider())
        assertEquals(ApiKeyManager.TTS_PROVIDER_ONDEVICE, first.getTtsProvider())

        // Simulate user switching providers and clearing/changing prefs afterwards.
        first.setSttProvider(ApiKeyManager.STT_PROVIDER_TOGETHER)
        first.setTtsProvider("")
        prefs.edit().putString("system_prompt", "User prompt").commit()

        // Second construction / migration run must be a no-op.
        val second = ApiKeyManager(prefs)
        LegacyPrefsMigration.run(prefs)

        assertEquals(ApiKeyManager.STT_PROVIDER_TOGETHER, second.getSttProvider())
        assertEquals("", second.getTtsProvider())
        assertEquals("User prompt", second.getSystemPrompt())
        assertNull(second.getSttCustomApiKey())
    }
}
