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

/**
 * Projects the in-flight voice download onto the per-voice rows.
 *
 * The Piper card renders `downloading`/`progress` from these rows rather than
 * from the flat `SettingsState` fields, so every start, progress tick and
 * finish/error/cancel has to be projected here — otherwise the progress bar and
 * the "Cancel download" button never appear while the archive transfers.
 *
 * Pure and non-Android so it is unit-testable.
 *
 * @param downloadingVoiceId voice currently transferring, or null when idle.
 * @param progress transfer progress in `0..1` for [downloadingVoiceId].
 * @param installedVoiceId voice that just finished installing, marked installed
 *   before the next disk refresh lands.
 * @param error message shown under [errorVoiceId], if any.
 */
internal fun projectPiperDownloadProgress(
    voices: List<PiperVoiceUiState>,
    downloadingVoiceId: String?,
    progress: Float,
    installedVoiceId: String? = null,
    error: String? = null,
    errorVoiceId: String? = null
): List<PiperVoiceUiState> = voices.map { voice ->
    val installed = voice.installed || voice.id == installedVoiceId
    val downloading = voice.id == downloadingVoiceId
    voice.copy(
        installed = installed,
        downloading = downloading,
        progress = when {
            downloading -> progress.coerceIn(0f, 1f)
            installed -> 1f
            else -> 0f
        },
        error = error.takeIf { errorVoiceId == voice.id }
    )
}
