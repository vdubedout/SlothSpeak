package com.slothspeak.data

/**
 * UI-facing view of one speech provider.
 *
 * Speech providers are single-instance (unlike LLM compatible providers), so
 * the compact settings section shows the active provider plus any other
 * configured providers as "Use" rows.
 */
data class SttProviderUiState(
    val id: String,
    val displayName: String,
    val description: String,
    val model: String,
    val baseUrl: String?,
    val configured: Boolean,
    val active: Boolean,
    val hasKey: Boolean,
    val status: String,
    val onDevice: Boolean = false
)

data class TtsProviderUiState(
    val id: String,
    val displayName: String,
    val description: String,
    val model: String,
    val voice: String,
    val baseUrl: String?,
    val configured: Boolean,
    val active: Boolean,
    val onDevice: Boolean,
    val hasKey: Boolean,
    val status: String
)

/**
 * Download state of one on-demand Piper TTS voice, rendered by the
 * "On-device (Piper)" provider card in Settings → Text-to-Speech.
 */
data class PiperVoiceUiState(
    val id: String,
    val language: PiperLanguage,
    val displayName: String,
    val detail: String,
    val sizeMb: Long,
    val installed: Boolean,
    val downloading: Boolean = false,
    val progress: Float = 0f,
    val error: String? = null
)
