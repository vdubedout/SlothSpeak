package com.slothspeak.data

/**
 * UI-facing view of one configured OpenAI-compatible LLM provider.
 *
 * Only configured providers are listed. [active] marks the provider whose model
 * is currently used by the pipeline, [thinkingLevels] are the reasoning-effort
 * choices offered for it, and [hasKey] reports honestly whether an API key is
 * stored — false for keyless local endpoints (Ollama, LM Studio, …), which are
 * still fully usable.
 */
data class LlmProviderUiState(
    val providerId: String,
    val displayName: String,
    val modelId: String,
    val baseUrl: String = "",
    val active: Boolean = false,
    val thinkingEnabled: Boolean = true,
    val thinkingLevel: String = "high",
    val thinkingLevels: List<String> = listOf("low", "high", "max"),
    val hasKey: Boolean = false
)
