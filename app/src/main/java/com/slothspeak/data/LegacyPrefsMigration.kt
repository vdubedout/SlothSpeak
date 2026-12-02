package com.slothspeak.data

import android.content.SharedPreferences

/**
 * One-shot, idempotent migration for upgrading installs that previously
 * defaulted STT/TTS to OpenAI or stored built-in LLM/OpenAI speech keys.
 */
object LegacyPrefsMigration {

    const val KEY_MIGRATED_V2 = "legacy_prefs_migrated_v2"

    private const val KEY_STT_PROVIDER = "stt_provider"
    private const val KEY_TTS_PROVIDER = "tts_provider"
    private const val LEGACY_PROVIDER_OPENAI = "openai"

    private val LEGACY_KEYS_TO_REMOVE = listOf(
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

    fun run(prefs: SharedPreferences) {
        if (prefs.getBoolean(KEY_MIGRATED_V2, false)) return

        val editor = prefs.edit()

        val sttProvider = prefs.getString(KEY_STT_PROVIDER, null)
        if (sttProvider == null || sttProvider == LEGACY_PROVIDER_OPENAI) {
            editor.putString(KEY_STT_PROVIDER, ApiKeyManager.STT_PROVIDER_FUTO)
        }

        // Preserve "" if the user explicitly deleted every TTS provider.
        val ttsProvider = prefs.getString(KEY_TTS_PROVIDER, null)
        if (ttsProvider == null || ttsProvider == LEGACY_PROVIDER_OPENAI) {
            editor.putString(KEY_TTS_PROVIDER, ApiKeyManager.TTS_PROVIDER_ONDEVICE)
        }

        for (key in LEGACY_KEYS_TO_REMOVE) {
            editor.remove(key)
        }

        editor.putBoolean(KEY_MIGRATED_V2, true)
        editor.apply()
    }
}
