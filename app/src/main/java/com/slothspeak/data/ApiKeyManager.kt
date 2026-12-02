package com.slothspeak.data

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import com.slothspeak.config.SystemPrompts
import com.slothspeak.config.composeSystemPromptWithUserProfile

class ApiKeyManager internal constructor(
    private val prefs: SharedPreferences,
    /** Source of the user's "About me" profile; null in tests that only exercise raw prompts. */
    private val memoryConfigManager: MemoryConfigManager? = null,
    /**
     * Whether at least one on-device Piper voice is downloaded. Injected so
     * [isTtsConfigured] can answer for [TTS_PROVIDER_PIPER] without this class
     * touching storage; tests pass a stub. The production lambda reads a
     * process-wide cached scan (see [PiperTtsModelManager.installedVoiceIds]),
     * so this is a map lookup after the first — off-main-thread — scan.
     */
    private val piperVoicesInstalled: () -> Boolean = { false }
) {

    /** Production constructor: EncryptedSharedPreferences (Android Keystore). */
    constructor(context: Context) : this(
        prefs = createEncryptedPrefs(context),
        memoryConfigManager = MemoryConfigManager(context),
        // Builds a throwaway manager; the installed-voice set itself is cached
        // per model root, so no disk walk happens on the caller's thread.
        piperVoicesInstalled = { PiperTtsModelManager(context).isAnyVoiceInstalled() }
    )

    fun saveKey(key: String) {
        prefs.edit().putString(KEY_API_KEY, key.trim()).apply()
    }

    fun getKey(): String? {
        return prefs.getString(KEY_API_KEY, null)?.takeIf { it.isNotBlank() }
    }

    fun deleteKey() {
        prefs.edit().remove(KEY_API_KEY).apply()
    }

    fun hasKey(): Boolean {
        return getKey() != null
    }

    fun getSelectedVoice(): String {
        return prefs.getString(KEY_VOICE, DEFAULT_VOICE) ?: DEFAULT_VOICE
    }

    fun setSelectedVoice(voice: String) {
        prefs.edit().putString(KEY_VOICE, voice).apply()
    }

    fun getPingBeforeReading(): Boolean {
        return prefs.getBoolean(KEY_PING_BEFORE_READING, false)
    }

    fun setPingBeforeReading(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_PING_BEFORE_READING, enabled).apply()
    }

    fun getPlaybackSpeed(): Float {
        return prefs.getFloat(KEY_PLAYBACK_SPEED, 1.0f)
    }

    fun setPlaybackSpeed(speed: Float) {
        prefs.edit().putFloat(KEY_PLAYBACK_SPEED, speed).apply()
    }

    // Compat provider selection (the only LLM providers; see LlmProviderCatalog)
    fun getSelectedCompatProviderId(): String? {
        return prefs.getString(KEY_SELECTED_COMPAT_PROVIDER, null)?.takeIf { it.isNotBlank() }
    }

    fun setSelectedCompatProviderId(id: String?) {
        if (id != null) {
            prefs.edit().putString(KEY_SELECTED_COMPAT_PROVIDER, id).apply()
        } else {
            prefs.edit().remove(KEY_SELECTED_COMPAT_PROVIDER).apply()
        }
    }

    // System prompt methods
    fun getSystemPrompt(): String {
        return prefs.getString(KEY_SYSTEM_PROMPT, null) ?: SystemPrompts.SYSTEM_PROMPT
    }

    /**
     * The system prompt actually sent to every OpenAI-compatible LLM: the
     * configured prompt plus the user's "About me" profile when they wrote one.
     */
    fun getEffectiveSystemPrompt(): String =
        composeSystemPromptWithUserProfile(getSystemPrompt(), memoryConfigManager?.getAboutMe().orEmpty())

    fun setSystemPrompt(prompt: String) {
        prefs.edit().putString(KEY_SYSTEM_PROMPT, prompt).apply()
    }

    fun resetSystemPrompt() {
        prefs.edit().remove(KEY_SYSTEM_PROMPT).apply()
    }

    // Interactive voice mode methods
    fun getInteractiveVoiceEnabled(): Boolean {
        return prefs.getBoolean(KEY_INTERACTIVE_VOICE, false)
    }

    fun setInteractiveVoiceEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_INTERACTIVE_VOICE, enabled).apply()
    }

    fun getSilenceTimeoutMs(): Int {
        return prefs.getInt(KEY_SILENCE_TIMEOUT_MS, DEFAULT_SILENCE_TIMEOUT_MS)
    }

    fun setSilenceTimeoutMs(ms: Int) {
        prefs.edit().putInt(KEY_SILENCE_TIMEOUT_MS, ms.coerceIn(1000, 10000)).apply()
    }

    // TTS instructions methods
    fun getTtsInstructions(): String {
        return prefs.getString(KEY_TTS_INSTRUCTIONS, null) ?: DEFAULT_TTS_INSTRUCTIONS
    }

    fun setTtsInstructions(instructions: String) {
        prefs.edit().putString(KEY_TTS_INSTRUCTIONS, instructions).apply()
    }

    fun resetTtsInstructions() {
        prefs.edit().remove(KEY_TTS_INSTRUCTIONS).apply()
    }

    // ============================================================
    // STT (Speech-to-Text) Provider Config
    // ============================================================

    fun getSttProvider(): String {
        return prefs.getString(KEY_STT_PROVIDER, STT_PROVIDER_OPENAI) ?: STT_PROVIDER_OPENAI
    }

    fun setSttProvider(id: String) {
        prefs.edit().putString(KEY_STT_PROVIDER, id).apply()
    }

    fun getSttApiKey(): String? {
        return prefs.getString(KEY_STT_API_KEY, null)?.takeIf { it.isNotBlank() }
    }

    fun saveSttApiKey(key: String) {
        prefs.edit().putString(KEY_STT_API_KEY, key.trim()).apply()
    }

    fun deleteSttApiKey() {
        prefs.edit().remove(KEY_STT_API_KEY).apply()
    }

    fun hasSttApiKey(): Boolean {
        return getSttApiKey() != null
    }

    fun getSttModel(): String {
        return getSttModelForProvider(getSttProvider())
    }

    fun getSttModelForProvider(provider: String): String {
        val defaultModel = defaultSttModel(provider)
        return prefs.getString(sttModelKey(provider), defaultModel)?.takeIf { it.isNotBlank() }
            ?: defaultModel
    }

    fun setSttModel(model: String) {
        val provider = getSttProvider()
        prefs.edit().putString(sttModelKey(provider), model).apply()
    }

    fun getSttBaseUrl(): String {
        return getSttBaseUrlForProvider(getSttProvider())
    }

    fun getSttBaseUrlForProvider(provider: String): String {
        if (provider != STT_PROVIDER_CUSTOM) return defaultSttBaseUrl(provider)
        return prefs.getString(KEY_STT_BASE_URL, null)?.takeIf { it.isNotBlank() } ?: ""
    }

    fun setSttBaseUrl(url: String) {
        val normalized = if (url.endsWith("/")) url else "$url/"
        prefs.edit().putString(KEY_STT_BASE_URL, normalized).apply()
    }

    fun getEffectiveSttConfig(): SttConfig {
        return resolveSttConfig(
            providerId = getSttProvider(),
            openaiApiKey = getKey(),
            sttApiKey = getSttApiKey(),
            sttModel = getSttModel(),
            sttBaseUrl = getSttBaseUrl()
        )
    }

    /**
     * Language for the on-device FUTO/Nemotron provider. Passed per stream,
     * so switching languages does not reload the model.
     */
    fun getFutoSttLanguage(): String {
        return prefs.getString(KEY_FUTO_STT_LANGUAGE, FutoSttLanguage.AUTO)
            ?: FutoSttLanguage.AUTO
    }

    fun setFutoSttLanguage(language: String) {
        prefs.edit().putString(KEY_FUTO_STT_LANGUAGE, language).apply()
    }

    /**
     * Voice language for the on-device Piper provider: [PiperTtsLanguage.AUTO]
     * (detect per reply) or a forced "en" / "fr", mirroring [getFutoSttLanguage].
     */
    fun getPiperTtsLanguage(): String {
        return prefs.getString(KEY_PIPER_TTS_LANGUAGE, PiperTtsLanguage.AUTO)
            ?: PiperTtsLanguage.AUTO
    }

    fun setPiperTtsLanguage(language: String) {
        prefs.edit().putString(KEY_PIPER_TTS_LANGUAGE, language).apply()
    }

    data class SttConfig(
        val baseUrl: String,
        val apiKey: String?,
        val model: String,
        val providerLabel: String,
        val providerId: String = STT_PROVIDER_OPENAI,
        val onDevice: Boolean = false
    )

    // ============================================================
    // TTS (Text-to-Speech) Provider Config
    // ============================================================

    fun getTtsProvider(): String {
        return prefs.getString(KEY_TTS_PROVIDER, TTS_PROVIDER_OPENAI) ?: TTS_PROVIDER_OPENAI
    }

    fun setTtsProvider(id: String) {
        prefs.edit().putString(KEY_TTS_PROVIDER, id).apply()
    }

    fun getTtsModel(): String {
        return getTtsModelForProvider(getTtsProvider())
    }

    fun getTtsModelForProvider(provider: String): String {
        val defaultModel = defaultTtsModel(provider)
        return prefs.getString(ttsModelKey(provider), defaultModel)?.takeIf { it.isNotBlank() }
            ?: defaultModel
    }

    fun setTtsModel(model: String) {
        val provider = getTtsProvider()
        prefs.edit().putString(ttsModelKey(provider), model).apply()
    }

    fun getTtsVoice(): String {
        return getTtsVoiceForProvider(getTtsProvider())
    }

    fun getTtsVoiceForProvider(provider: String): String {
        val defaultVoice = defaultTtsVoice(provider)
        return prefs.getString(ttsVoiceKey(provider), defaultVoice)?.takeIf { it.isNotBlank() }
            ?: defaultVoice
    }

    fun setTtsVoice(voice: String) {
        val provider = getTtsProvider()
        prefs.edit().putString(ttsVoiceKey(provider), voice).apply()
    }

    fun getTtsCustomApiKey(): String? {
        return prefs.getString(KEY_TTS_CUSTOM_API_KEY, null)?.takeIf { it.isNotBlank() }
    }

    fun saveTtsCustomApiKey(key: String) {
        prefs.edit().putString(KEY_TTS_CUSTOM_API_KEY, key.trim()).apply()
    }

    fun deleteTtsCustomApiKey() {
        prefs.edit().remove(KEY_TTS_CUSTOM_API_KEY).apply()
    }

    fun getTtsBaseUrl(): String {
        return getTtsBaseUrlForProvider(getTtsProvider())
    }

    fun getTtsBaseUrlForProvider(provider: String): String {
        if (provider != TTS_PROVIDER_CUSTOM) return defaultTtsBaseUrl(provider)
        return prefs.getString(KEY_TTS_BASE_URL, null)?.takeIf { it.isNotBlank() } ?: ""
    }

    fun setTtsBaseUrl(url: String) {
        val normalized = if (url.endsWith("/")) url else "$url/"
        prefs.edit().putString(KEY_TTS_BASE_URL, normalized).apply()
    }

    /**
     * Deletes a TTS provider entry (issue #22).
     *
     * What is cleared per provider:
     * - OpenAI / Together: only their TTS model/voice overrides (reset to
     *   defaults). The shared keys — the OpenAI LLM key and the Together STT
     *   key — are never touched, so configured LLM/STT providers keep working.
     * - Custom: base URL, model, voice and the dedicated custom TTS API key.
     * - On-device: nothing (no stored config).
     * - Piper: the stored language mode only. Downloaded voices are removed by
     *   `SettingsViewModel.deleteTtsProvider`, which owns the storage.
     *
     * If the deleted provider was the active one, the next configured provider
     * (stable order: OpenAI, Together, Custom, Piper, On-device) becomes active; when
     * none qualifies the selection is cleared ("") and [isTtsConfigured]
     * reports false until a provider is re-added via the settings dialog.
     */
    fun deleteTtsProvider(id: String) {
        clearTtsProviderConfig(id)
        if (getTtsProvider() == id) {
            setTtsProvider(nextConfiguredTtsProvider(excluding = id))
        }
    }

    /** Removes the TTS-owned config of one provider; shared keys stay intact. */
    private fun clearTtsProviderConfig(provider: String) {
        val editor = prefs.edit()
        when (provider) {
            TTS_PROVIDER_OPENAI, TTS_PROVIDER_TOGETHER -> {
                editor.remove(ttsModelKey(provider))
                editor.remove(ttsVoiceKey(provider))
            }
            TTS_PROVIDER_CUSTOM -> {
                editor.remove(KEY_TTS_BASE_URL)
                editor.remove(ttsModelKey(TTS_PROVIDER_CUSTOM))
                editor.remove(ttsVoiceKey(TTS_PROVIDER_CUSTOM))
                editor.remove(KEY_TTS_CUSTOM_API_KEY)
            }
            TTS_PROVIDER_PIPER -> {
                editor.remove(KEY_PIPER_TTS_LANGUAGE)
            }
        }
        editor.apply()
    }

    /** Next configured provider after a deletion, or "" when none is left. */
    private fun nextConfiguredTtsProvider(excluding: String): String = when {
        excluding != TTS_PROVIDER_OPENAI && hasKey() -> TTS_PROVIDER_OPENAI
        excluding != TTS_PROVIDER_TOGETHER && hasSttApiKey() -> TTS_PROVIDER_TOGETHER
        excluding != TTS_PROVIDER_CUSTOM &&
            getTtsBaseUrlForProvider(TTS_PROVIDER_CUSTOM).isNotBlank() &&
            getTtsModelForProvider(TTS_PROVIDER_CUSTOM).isNotBlank() -> TTS_PROVIDER_CUSTOM
        excluding != TTS_PROVIDER_PIPER && piperVoicesInstalled() -> TTS_PROVIDER_PIPER
        excluding != TTS_PROVIDER_ONDEVICE -> TTS_PROVIDER_ONDEVICE
        else -> ""
    }

    // Wake word settings
    fun getWakeWordEnabled(): Boolean {
        return prefs.getBoolean(KEY_WAKE_WORD_ENABLED, false)
    }

    fun setWakeWordEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_WAKE_WORD_ENABLED, enabled).apply()
    }

    fun isTtsConfigured(): Boolean {
        return when (val provider = getTtsProvider()) {
            "" -> false // selection cleared after deleting every provider (issue #22)
            TTS_PROVIDER_OPENAI -> hasKey()
            TTS_PROVIDER_TOGETHER -> hasSttApiKey() // reuses Together STT key
            TTS_PROVIDER_CUSTOM -> getTtsBaseUrl().isNotBlank() && getTtsModel().isNotBlank()
            TTS_PROVIDER_ONDEVICE -> true
            // Needs at least one downloaded voice; the settings UI shows the
            // download controls for both voices.
            TTS_PROVIDER_PIPER -> piperVoicesInstalled()
            else -> hasKey()
        }
    }

    fun getEffectiveTtsConfig(): TtsConfig {
        return resolveTtsConfig(
            providerId = getTtsProvider(),
            openaiApiKey = getKey(),
            togetherApiKey = getSttApiKey(),  // reuses Together STT key
            customApiKey = getTtsCustomApiKey(),
            ttsModel = getTtsModel(),
            ttsVoice = getTtsVoice(),
            ttsBaseUrl = getTtsBaseUrl(),
            selectedVoice = getSelectedVoice()
        )
    }

    data class TtsConfig(
        val provider: String,
        val baseUrl: String?,
        val apiKey: String?,
        val model: String,
        val voice: String
    )

    // Follow-up prompt methods
    fun getFollowUpPrompt(): String {
        return prefs.getString(KEY_FOLLOW_UP_PROMPT, null) ?: SystemPrompts.FOLLOW_UP_PROMPT
    }

    fun setFollowUpPrompt(prompt: String) {
        prefs.edit().putString(KEY_FOLLOW_UP_PROMPT, prompt).apply()
    }

    fun resetFollowUpPrompt() {
        prefs.edit().remove(KEY_FOLLOW_UP_PROMPT).apply()
    }

    companion object {
        private const val PREFS_FILE = "slothspeak_secure_prefs"
        private const val KEY_API_KEY = "openai_api_key"

        /** Secure-prefs factory (Android Keystore) — plain prefs are injected in tests. */
        private fun createEncryptedPrefs(context: Context): SharedPreferences {
            val masterKey = MasterKey.Builder(context)
                .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
                .build()
            return EncryptedSharedPreferences.create(
                context,
                PREFS_FILE,
                masterKey,
                EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
            )
        }

        // STT provider constants
        const val STT_PROVIDER_OPENAI = "openai"
        const val STT_PROVIDER_TOGETHER = "together"
        const val STT_PROVIDER_CUSTOM = "custom"
        const val STT_PROVIDER_FUTO = "futo"

        private const val KEY_STT_PROVIDER = "stt_provider"
        private const val KEY_STT_API_KEY = "stt_api_key"
        private const val KEY_STT_BASE_URL = "stt_base_url"
        private const val KEY_STT_MODEL_PREFIX = "stt_model_"
        private const val KEY_FUTO_STT_LANGUAGE = "futo_stt_language"

        const val OPENAI_BASE_URL = "https://api.openai.com/v1/"
        const val TOGETHER_BASE_URL = "https://api.together.ai/v1/"

        const val DEFAULT_STT_MODEL_OPENAI = "gpt-4o-transcribe"
        const val DEFAULT_STT_MODEL_TOGETHER = "openai/whisper-large-v3"
        const val DEFAULT_STT_MODEL_FUTO = FutoSttModel.ID

        private fun sttModelKey(provider: String): String = "${KEY_STT_MODEL_PREFIX}$provider"

        private fun defaultSttModel(provider: String): String = when (provider) {
            STT_PROVIDER_OPENAI -> DEFAULT_STT_MODEL_OPENAI
            STT_PROVIDER_TOGETHER -> DEFAULT_STT_MODEL_TOGETHER
            STT_PROVIDER_FUTO -> DEFAULT_STT_MODEL_FUTO
            STT_PROVIDER_CUSTOM -> ""
            else -> DEFAULT_STT_MODEL_OPENAI
        }

        private fun defaultSttBaseUrl(provider: String): String = when (provider) {
            STT_PROVIDER_OPENAI -> OPENAI_BASE_URL
            STT_PROVIDER_TOGETHER -> TOGETHER_BASE_URL
            STT_PROVIDER_FUTO -> ""
            STT_PROVIDER_CUSTOM -> ""
            else -> OPENAI_BASE_URL
        }

        // TTS provider constants
        const val TTS_PROVIDER_OPENAI = "openai"
        const val TTS_PROVIDER_TOGETHER = "together"
        const val TTS_PROVIDER_CUSTOM = "custom"
        const val TTS_PROVIDER_ONDEVICE = "ondevice"
        const val TTS_PROVIDER_PIPER = "piper"

        private const val KEY_TTS_PROVIDER = "tts_provider"
        private const val KEY_PIPER_TTS_LANGUAGE = "piper_tts_language"
        private const val KEY_TTS_BASE_URL = "tts_base_url"
        private const val KEY_TTS_CUSTOM_API_KEY = "tts_custom_api_key"
        private const val KEY_TTS_MODEL_PREFIX = "tts_model_"
        private const val KEY_TTS_VOICE_PREFIX = "tts_voice_"

        const val DEFAULT_TTS_MODEL_OPENAI = "gpt-4o-mini-tts"
        const val DEFAULT_TTS_MODEL_TOGETHER = "canopylabs/orpheus-3b-0.1-ft"
        const val DEFAULT_TTS_VOICE_OPENAI = "marin"
        const val DEFAULT_TTS_VOICE_TOGETHER = "tara"

        private fun ttsModelKey(provider: String): String = "${KEY_TTS_MODEL_PREFIX}$provider"
        private fun ttsVoiceKey(provider: String): String = "${KEY_TTS_VOICE_PREFIX}$provider"

        private fun defaultTtsModel(provider: String): String = when (provider) {
            TTS_PROVIDER_OPENAI -> DEFAULT_TTS_MODEL_OPENAI
            TTS_PROVIDER_TOGETHER -> DEFAULT_TTS_MODEL_TOGETHER
            TTS_PROVIDER_CUSTOM -> ""
            TTS_PROVIDER_ONDEVICE -> ""
            TTS_PROVIDER_PIPER -> ""
            else -> DEFAULT_TTS_MODEL_OPENAI
        }

        private fun defaultTtsVoice(provider: String): String = when (provider) {
            TTS_PROVIDER_OPENAI -> DEFAULT_TTS_VOICE_OPENAI
            TTS_PROVIDER_TOGETHER -> DEFAULT_TTS_VOICE_TOGETHER
            TTS_PROVIDER_CUSTOM -> ""
            TTS_PROVIDER_ONDEVICE -> ""
            TTS_PROVIDER_PIPER -> ""
            else -> DEFAULT_TTS_VOICE_OPENAI
        }

        private fun defaultTtsBaseUrl(provider: String): String = when (provider) {
            TTS_PROVIDER_OPENAI -> OPENAI_BASE_URL
            TTS_PROVIDER_TOGETHER -> TOGETHER_BASE_URL
            TTS_PROVIDER_CUSTOM -> ""
            TTS_PROVIDER_ONDEVICE -> ""
            TTS_PROVIDER_PIPER -> ""
            else -> OPENAI_BASE_URL
        }

        /**
         * Pure TTS config resolver — no SharedPreferences dependency, fully testable.
         */
        fun resolveTtsConfig(
            providerId: String,
            openaiApiKey: String?,
            togetherApiKey: String?,
            customApiKey: String?,
            ttsModel: String,
            ttsVoice: String,
            ttsBaseUrl: String,
            selectedVoice: String? = null
        ): TtsConfig {
            return when (providerId) {
                TTS_PROVIDER_OPENAI -> TtsConfig(
                    provider = TTS_PROVIDER_OPENAI,
                    baseUrl = OPENAI_BASE_URL,
                    apiKey = openaiApiKey,
                    model = ttsModel.ifBlank { DEFAULT_TTS_MODEL_OPENAI },
                    voice = selectedVoice?.takeIf { it.isNotBlank() } ?: ttsVoice.ifBlank { DEFAULT_TTS_VOICE_OPENAI }
                )
                TTS_PROVIDER_TOGETHER -> TtsConfig(
                    provider = TTS_PROVIDER_TOGETHER,
                    baseUrl = TOGETHER_BASE_URL,
                    apiKey = togetherApiKey?.takeIf { it.isNotBlank() },
                    model = ttsModel.ifBlank { DEFAULT_TTS_MODEL_TOGETHER },
                    voice = ttsVoice.ifBlank { DEFAULT_TTS_VOICE_TOGETHER }
                )
                TTS_PROVIDER_CUSTOM -> TtsConfig(
                    provider = TTS_PROVIDER_CUSTOM,
                    baseUrl = if (ttsBaseUrl.endsWith("/")) ttsBaseUrl else "$ttsBaseUrl/",
                    apiKey = customApiKey?.takeIf { it.isNotBlank() },
                    model = ttsModel,
                    voice = ttsVoice
                )
                TTS_PROVIDER_ONDEVICE -> TtsConfig(
                    provider = TTS_PROVIDER_ONDEVICE,
                    baseUrl = null,
                    apiKey = null,
                    model = "",
                    voice = ""
                )
                TTS_PROVIDER_PIPER -> TtsConfig(
                    provider = TTS_PROVIDER_PIPER,
                    baseUrl = null,
                    apiKey = null,
                    model = "",
                    voice = ""
                )
                else -> TtsConfig(
                    provider = TTS_PROVIDER_OPENAI,
                    baseUrl = OPENAI_BASE_URL,
                    apiKey = openaiApiKey,
                    model = ttsModel.ifBlank { DEFAULT_TTS_MODEL_OPENAI },
                    voice = selectedVoice?.takeIf { it.isNotBlank() } ?: ttsVoice.ifBlank { DEFAULT_TTS_VOICE_OPENAI }
                )
            }
        }

        /**
         * Pure STT config resolver — no SharedPreferences dependency, fully testable.
         *
         * @param providerId one of STT_PROVIDER_OPENAI / STT_PROVIDER_TOGETHER / STT_PROVIDER_CUSTOM
         * @param openaiApiKey the main OpenAI key (from getKey()) — used only by openai preset
         * @param sttApiKey the STT-specific API key (from getSttApiKey()) — used by together/custom
         * @param sttModel the model string for the current provider (from getSttModel())
         * @param sttBaseUrl the base URL for custom provider (from getSttBaseUrl())
         */
        fun resolveSttConfig(
            providerId: String,
            openaiApiKey: String?,
            sttApiKey: String?,
            sttModel: String,
            sttBaseUrl: String
        ): SttConfig {
            return when (providerId) {
                STT_PROVIDER_OPENAI -> SttConfig(
                    baseUrl = OPENAI_BASE_URL,
                    apiKey = openaiApiKey,
                    model = sttModel.ifBlank { DEFAULT_STT_MODEL_OPENAI },
                    providerLabel = "OpenAI",
                    providerId = STT_PROVIDER_OPENAI
                )
                STT_PROVIDER_TOGETHER -> SttConfig(
                    baseUrl = TOGETHER_BASE_URL,
                    apiKey = sttApiKey?.takeIf { it.isNotBlank() },
                    model = sttModel.ifBlank { DEFAULT_STT_MODEL_TOGETHER },
                    providerLabel = "Together",
                    providerId = STT_PROVIDER_TOGETHER
                )
                STT_PROVIDER_FUTO -> SttConfig(
                    baseUrl = "",
                    apiKey = null,
                    model = DEFAULT_STT_MODEL_FUTO,
                    providerLabel = "FUTO",
                    providerId = STT_PROVIDER_FUTO,
                    onDevice = true
                )
                STT_PROVIDER_CUSTOM -> SttConfig(
                    baseUrl = sttBaseUrl.ifBlank { "" },
                    apiKey = sttApiKey?.takeIf { it.isNotBlank() },
                    model = sttModel,
                    providerLabel = "Custom",
                    providerId = STT_PROVIDER_CUSTOM
                )
                else -> SttConfig(
                    baseUrl = OPENAI_BASE_URL,
                    apiKey = openaiApiKey,
                    model = sttModel.ifBlank { DEFAULT_STT_MODEL_OPENAI },
                    providerLabel = "OpenAI",
                    providerId = STT_PROVIDER_OPENAI
                )
            }
        }

        private const val KEY_SELECTED_COMPAT_PROVIDER = "selected_compat_provider_id"

        private const val KEY_VOICE = "selected_voice"
        private const val KEY_PING_BEFORE_READING = "ping_before_reading"
        private const val KEY_PLAYBACK_SPEED = "playback_speed"
        private const val KEY_SYSTEM_PROMPT = "system_prompt"
        private const val KEY_TTS_INSTRUCTIONS = "tts_instructions"
        private const val KEY_FOLLOW_UP_PROMPT = "follow_up_prompt"
        private const val KEY_INTERACTIVE_VOICE = "interactive_voice_enabled"
        private const val KEY_SILENCE_TIMEOUT_MS = "silence_timeout_ms"
        private const val KEY_WAKE_WORD_ENABLED = "wake_word_enabled"
        const val DEFAULT_SILENCE_TIMEOUT_MS = 2000
        const val DEFAULT_VOICE = "marin"
        val VOICES = listOf(
            "alloy", "ash", "ballad", "coral", "echo", "fable",
            "nova", "onyx", "sage", "shimmer", "verse", "marin", "cedar"
        )
        const val DEFAULT_TTS_INSTRUCTIONS =
            "Read naturally and clearly, conversational tone, moderate pace, " +
            "subtle pauses at punctuation. Avoid dramatic emphasis."
    }
}
