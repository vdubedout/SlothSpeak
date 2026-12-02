package com.slothspeak.data

/**
 * Single source of truth for the list of configured OpenAI-compatible LLM
 * providers, the active one, and switching between them. Shared by
 * [SettingsViewModel] (Settings screen), [ConversationViewModel] (home-screen
 * model switcher) and the pipeline service so all of them always agree on what
 * is configured and active.
 *
 * All preference access goes through [LlmProviderStore]; the production store
 * is backed by [ApiKeyManager] + [CompatibleProviderManager]. The indirection
 * exists so unit tests can substitute an in-memory store — EncryptedSharedPreferences
 * requires the AndroidKeyStore, which Robolectric cannot provide.
 */
class LlmProviderCatalog internal constructor(private val store: LlmProviderStore) {

    constructor(
        apiKeyManager: ApiKeyManager,
        compatibleProviderManager: CompatibleProviderManager
    ) : this(ManagerLlmProviderStore(apiKeyManager, compatibleProviderManager))

    /**
     * Lists every configured provider with the active one marked.
     *
     * The active provider is the stored selection when it still names an
     * existing provider; otherwise — nothing selected yet, or the selected
     * provider was deleted — the first configured provider is used, so even a
     * keyless local endpoint (Ollama, LM Studio, …) answers questions without
     * any extra step. An empty list means nothing is configured.
     */
    fun getConfiguredProviders(): List<LlmProviderUiState> {
        val configs = store.compatProviders()
        val activeId = resolveActiveProviderId(configs)
        return configs.map { config ->
            LlmProviderUiState(
                providerId = config.id,
                displayName = config.displayName,
                modelId = config.modelId,
                baseUrl = config.baseUrl,
                active = config.id == activeId,
                thinkingEnabled = config.thinkingEnabled,
                thinkingLevel = config.reasoningEffort,
                thinkingLevels = listOf("low", "high", "max"),
                hasKey = !store.providerKey(config.id).isNullOrBlank()
            )
        }
    }

    /** The currently active provider, or null when nothing is configured. */
    fun getActiveProvider(): LlmProviderUiState? {
        return getConfiguredProviders().firstOrNull { it.active }
    }

    /**
     * The [CompatibleProviderConfig] of the active provider — the same choice
     * [getConfiguredProviders] marks active, including the auto-fallback — or
     * null when nothing is configured. The pipeline uses this because it needs
     * the raw config (model id, thinking params, base URL), not the UI view.
     */
    fun getActiveProviderConfig(): CompatibleProviderConfig? {
        val configs = store.compatProviders()
        val activeId = resolveActiveProviderId(configs) ?: return null
        return configs.firstOrNull { it.id == activeId }
    }

    /**
     * Activates the provider with [providerId] (Settings "Use" action and the
     * home-screen model switcher); its model lives in the provider config.
     */
    fun activateProvider(providerId: String) {
        store.setSelectedProviderId(providerId)
    }

    /**
     * The active provider id for [configs]: the stored selection when it still
     * exists, else the first configured provider (auto-fallback), else null.
     */
    private fun resolveActiveProviderId(configs: List<CompatibleProviderConfig>): String? {
        val selected = store.selectedProviderId()
        if (selected != null && configs.any { it.id == selected }) return selected
        return configs.firstOrNull()?.id
    }
}

/**
 * Preference-backed reads/writes the catalog needs. Implemented over
 * [ApiKeyManager] + [CompatibleProviderManager] in production; faked in tests.
 */
interface LlmProviderStore {
    fun compatProviders(): List<CompatibleProviderConfig>
    fun compatProvider(id: String): CompatibleProviderConfig?
    fun providerKey(id: String): String?
    fun selectedProviderId(): String?
    fun setSelectedProviderId(id: String?)
}

/**
 * Production store delegating to the encrypted preference managers: the
 * selection lives in [ApiKeyManager], providers and their keys in
 * [CompatibleProviderManager].
 */
private class ManagerLlmProviderStore(
    private val apiKeyManager: ApiKeyManager,
    private val compatibleProviderManager: CompatibleProviderManager
) : LlmProviderStore {
    override fun compatProviders(): List<CompatibleProviderConfig> =
        compatibleProviderManager.getProviders()

    override fun compatProvider(id: String): CompatibleProviderConfig? =
        compatibleProviderManager.getProvider(id)

    override fun providerKey(id: String): String? =
        compatibleProviderManager.getProviderKey(id)

    override fun selectedProviderId(): String? = apiKeyManager.getSelectedCompatProviderId()

    override fun setSelectedProviderId(id: String?) =
        apiKeyManager.setSelectedCompatProviderId(id)
}
