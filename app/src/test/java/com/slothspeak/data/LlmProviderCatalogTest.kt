package com.slothspeak.data

import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/**
 * Unit tests for the shared [LlmProviderCatalog]: listing the configured
 * OpenAI-compatible providers, the active selection (with auto-fallback to the
 * first provider), key status, and switching between providers.
 *
 * Uses an in-memory [LlmProviderStore] because EncryptedSharedPreferences
 * requires the AndroidKeyStore, which Robolectric cannot provide.
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34])
class LlmProviderCatalogTest {

    private class FakeStore : LlmProviderStore {
        var selectedCompatId: String? = null
        val compatConfigs = mutableListOf<CompatibleProviderConfig>()
        val keys = mutableMapOf<String, String>()

        override fun compatProviders(): List<CompatibleProviderConfig> = compatConfigs.toList()

        override fun compatProvider(id: String): CompatibleProviderConfig? =
            compatConfigs.firstOrNull { it.id == id }

        override fun providerKey(id: String): String? = keys[id]

        override fun selectedProviderId(): String? = selectedCompatId

        override fun setSelectedProviderId(id: String?) {
            selectedCompatId = id
        }
    }

    private fun storeWithZaiAndDeepSeek(
        zaiKey: String? = "zai-key",
        deepSeekKey: String? = "deepseek-key"
    ): FakeStore = FakeStore().apply {
        compatConfigs += CompatibleProviderConfig.createZai("zai-1")
        compatConfigs += CompatibleProviderConfig.createDeepSeek("deepseek-1")
        zaiKey?.let { keys["zai-1"] = it }
        deepSeekKey?.let { keys["deepseek-1"] = it }
    }

    // ---------------------------------------------------------------
    // Provider listing
    // ---------------------------------------------------------------

    @Test
    fun getConfiguredProviders_listsCompatProvidersWithTheirConfig() {
        val store = FakeStore().apply {
            compatConfigs += CompatibleProviderConfig.createDeepSeek("ds-1")
            keys["ds-1"] = "deepseek-key"
        }
        val catalog = LlmProviderCatalog(store)

        val providers = catalog.getConfiguredProviders()
        assertEquals(1, providers.size)

        val deepSeek = providers[0]
        assertEquals("ds-1", deepSeek.providerId)
        assertEquals("DeepSeek", deepSeek.displayName)
        assertEquals("deepseek-v4-flash", deepSeek.modelId)
        assertEquals("https://api.deepseek.com/v1/", deepSeek.baseUrl)
        assertTrue(deepSeek.active)
        assertTrue(deepSeek.thinkingEnabled)
        assertEquals("high", deepSeek.thinkingLevel)
        assertEquals(listOf("low", "high", "max"), deepSeek.thinkingLevels)
        assertTrue(deepSeek.hasKey)
    }

    @Test
    fun getConfiguredProviders_exposesStoredThinkingSettings() {
        val store = FakeStore().apply {
            compatConfigs += CompatibleProviderConfig.createZai("zai-1").copy(
                thinkingEnabled = false,
                reasoningEffort = "low"
            )
        }
        val catalog = LlmProviderCatalog(store)

        val zai = catalog.getConfiguredProviders().single()
        assertFalse(zai.thinkingEnabled)
        assertEquals("low", zai.thinkingLevel)
    }

    @Test
    fun getConfiguredProviders_reportsKeyStatusPerProvider() {
        // Z.ai has a key; the keyless Custom endpoint (Ollama, LM Studio, …) has none.
        val store = FakeStore().apply {
            compatConfigs += CompatibleProviderConfig.createZai("zai-1")
            compatConfigs += CompatibleProviderConfig.createCustom("ollama-1")
            keys["zai-1"] = "zai-key"
            keys["ollama-1"] = ""
        }
        val catalog = LlmProviderCatalog(store)

        val providers = catalog.getConfiguredProviders()
        assertTrue(providers.first { it.providerId == "zai-1" }.hasKey)
        assertFalse(providers.first { it.providerId == "ollama-1" }.hasKey)
    }

    @Test
    fun emptyStore_yieldsNoProvidersAndNoActiveProvider() {
        val catalog = LlmProviderCatalog(FakeStore())

        assertTrue(catalog.getConfiguredProviders().isEmpty())
        assertNull(catalog.getActiveProvider())
        assertNull(catalog.getActiveProviderConfig())
    }

    // ---------------------------------------------------------------
    // Active selection and auto-fallback
    // ---------------------------------------------------------------

    @Test
    fun selectedProvider_isMarkedActive() {
        val store = storeWithZaiAndDeepSeek().apply { selectedCompatId = "deepseek-1" }
        val catalog = LlmProviderCatalog(store)

        val providers = catalog.getConfiguredProviders()
        assertEquals(listOf("zai-1", "deepseek-1"), providers.map { it.providerId })
        assertFalse(providers[0].active)
        assertTrue(providers[1].active)
        assertEquals("deepseek-1", catalog.getActiveProvider()?.providerId)
    }

    @Test
    fun nullSelection_fallsBackToTheFirstProvider() {
        // Fresh install: nothing selected yet — the first configured provider answers.
        val catalog = LlmProviderCatalog(storeWithZaiAndDeepSeek())

        val providers = catalog.getConfiguredProviders()
        assertTrue(providers[0].active)
        assertFalse(providers[1].active)
        assertEquals("zai-1", catalog.getActiveProvider()?.providerId)
    }

    @Test
    fun selectionPointingAtAMissingProvider_fallsBackToTheFirstProvider() {
        // The selected provider was deleted; the stale id must not leave nothing active.
        val store = storeWithZaiAndDeepSeek().apply { selectedCompatId = "deleted-provider" }
        val catalog = LlmProviderCatalog(store)

        val providers = catalog.getConfiguredProviders()
        assertTrue(providers[0].active)
        assertFalse(providers[1].active)
        assertEquals("zai-1", catalog.getActiveProvider()?.providerId)
    }

    @Test
    fun keylessCustomProvider_isActiveWithoutAKey() {
        val store = FakeStore().apply {
            compatConfigs += CompatibleProviderConfig.createCustom("ollama-1")
        }
        val catalog = LlmProviderCatalog(store)

        val active = catalog.getActiveProvider()
        assertEquals("ollama-1", active?.providerId)
        assertFalse(active?.hasKey ?: true)
    }

    @Test
    fun getActiveProviderConfig_returnsTheSameChoiceAsTheUiView() {
        val store = storeWithZaiAndDeepSeek().apply { selectedCompatId = "deepseek-1" }
        val catalog = LlmProviderCatalog(store)
        assertEquals("deepseek-1", catalog.getActiveProviderConfig()?.id)

        store.selectedCompatId = "deleted-provider"
        assertEquals("zai-1", catalog.getActiveProviderConfig()?.id)
        assertEquals(catalog.getActiveProvider()?.providerId, catalog.getActiveProviderConfig()?.id)
    }

    // ---------------------------------------------------------------
    // Switching
    // ---------------------------------------------------------------

    @Test
    fun activateProvider_storesTheSelection() {
        val store = storeWithZaiAndDeepSeek()
        val catalog = LlmProviderCatalog(store)

        catalog.activateProvider("deepseek-1")

        assertEquals("deepseek-1", store.selectedCompatId)
        val refreshed = catalog.getConfiguredProviders()
        assertFalse(refreshed[0].active)
        assertTrue(refreshed[1].active)
        assertEquals("deepseek-1", catalog.getActiveProvider()?.providerId)
    }

    @Test
    fun activateProvider_switchesBackToTheFirstProvider() {
        val store = storeWithZaiAndDeepSeek().apply { selectedCompatId = "deepseek-1" }
        val catalog = LlmProviderCatalog(store)

        catalog.activateProvider("zai-1")

        assertEquals("zai-1", catalog.getActiveProvider()?.providerId)
        assertFalse(catalog.getConfiguredProviders()[1].active)
    }
}
