package com.slothspeak.viewmodel

import android.app.Application
import android.content.Context
import android.content.SharedPreferences
import android.os.Looper
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.slothspeak.data.ApiKeyManager
import com.slothspeak.data.CompatibleProviderConfig
import com.slothspeak.data.CompatibleProviderManager
import com.slothspeak.data.McpConfigManager
import com.slothspeak.data.ToolConfigManager
import com.slothspeak.mcp.McpCallOutcome
import com.slothspeak.mcp.McpDiscoveryResult
import com.slothspeak.mcp.McpServerConfig
import com.slothspeak.mcp.McpServerInfo
import com.slothspeak.mcp.McpTransport
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows
import org.robolectric.annotation.Config

/**
 * Persistence tests for Issue #35 Settings additions:
 * - [ApiKeyManager] defaults and persistence for external images + OpenGraph previews
 * - [SettingsViewModel] wiring for rich media privacy toggles and per-provider `streamResponses`
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34])
class SettingsRichMediaAndStreamingTest {

    private lateinit var app: Application
    private lateinit var prefsList: MutableList<SharedPreferences>
    private lateinit var apiPrefs: SharedPreferences
    private lateinit var apiKeyManager: ApiKeyManager
    private lateinit var compatibleProviderManager: CompatibleProviderManager
    private lateinit var viewModelStore: ViewModelStore
    private lateinit var viewModel: SettingsViewModel

    private class NoopMcpTransport : McpTransport {
        override suspend fun discover(config: McpServerConfig, secret: String?) =
            McpDiscoveryResult.Success(McpServerInfo("noop", "1.0"), emptyList())

        override suspend fun callTool(
            config: McpServerConfig,
            secret: String?,
            toolName: String,
            argumentsJson: String
        ) = McpCallOutcome("ok", isError = false)

        override suspend fun closeSession(serverId: String) = Unit
        override suspend fun closeAllSessions() = Unit
    }

    @Before
    fun setUp() {
        app = ApplicationProvider.getApplicationContext()
        prefsList = mutableListOf()

        fun freshPrefs(name: String): SharedPreferences =
            app.getSharedPreferences(name, Context.MODE_PRIVATE).also {
                it.edit().clear().commit()
                prefsList.add(it)
            }

        apiPrefs = freshPrefs("srm_api_keys")
        apiKeyManager = ApiKeyManager(apiPrefs)
        compatibleProviderManager = CompatibleProviderManager(
            freshPrefs("srm_compat_config"),
            freshPrefs("srm_compat_secure")
        )
        viewModelStore = ViewModelStore()
        val factory = object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T {
                return SettingsViewModel(
                    application = app,
                    toolConfigManager = ToolConfigManager(
                        freshPrefs("srm_tool_config"),
                        freshPrefs("srm_tool_secure")
                    ),
                    mcpConfigManager = McpConfigManager(
                        freshPrefs("srm_mcp_config"),
                        freshPrefs("srm_mcp_secure")
                    ),
                    mcpTransport = NoopMcpTransport(),
                    apiKeyManager = apiKeyManager,
                    compatibleProviderManager = compatibleProviderManager,
                    ioDispatcher = Dispatchers.IO,
                    autoRefresh = false
                ) as T
            }
        }
        viewModel = ViewModelProvider(viewModelStore, factory)[SettingsViewModel::class.java]
    }

    @After
    fun tearDown() {
        viewModelStore.clear()
        awaitJob(viewModel.lastRefreshJob)
        awaitJob(viewModel.lastCleanupJob)
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        prefsList.forEach { it.edit().clear().commit() }
    }

    private fun awaitJob(job: Job?, timeoutMs: Long = 5_000L) {
        if (job == null) return
        val deadline = System.nanoTime() + timeoutMs * 1_000_000L
        while (job.isActive) {
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            if (!job.isActive) break
            if (System.nanoTime() > deadline) {
                fail("Timed out waiting for coroutine job")
            }
            Thread.sleep(5)
        }
        Shadows.shadowOf(Looper.getMainLooper()).idle()
    }

    @Test
    fun apiKeyManager_richContentDefaultsAndPersistence() {
        assertTrue(apiKeyManager.isAutoLoadExternalImagesEnabled())
        assertFalse(apiKeyManager.isOpenGraphPreviewsEnabled())

        apiKeyManager.setAutoLoadExternalImagesEnabled(false)
        apiKeyManager.setOpenGraphPreviewsEnabled(true)

        val reloaded = ApiKeyManager(apiPrefs)
        assertFalse(reloaded.isAutoLoadExternalImagesEnabled())
        assertTrue(reloaded.isOpenGraphPreviewsEnabled())
    }

    @Test
    fun viewModel_richContentTogglesUpdateStateAndPersist() {
        assertTrue(viewModel.state.value.autoLoadExternalImages)
        assertFalse(viewModel.state.value.openGraphPreviewsEnabled)

        viewModel.setAutoLoadExternalImagesEnabled(false)
        viewModel.setOpenGraphPreviewsEnabled(true)

        assertFalse(viewModel.state.value.autoLoadExternalImages)
        assertTrue(viewModel.state.value.openGraphPreviewsEnabled)
        assertFalse(apiKeyManager.isAutoLoadExternalImagesEnabled())
        assertTrue(apiKeyManager.isOpenGraphPreviewsEnabled())

        viewModel.refreshState()
        awaitJob(viewModel.lastRefreshJob)

        assertFalse(viewModel.state.value.autoLoadExternalImages)
        assertTrue(viewModel.state.value.openGraphPreviewsEnabled)
    }

    @Test
    fun viewModel_saveCompatProviderPersistsStreamResponsesAndThinkingUpdatesPreserveIt() {
        val provider = CompatibleProviderConfig.createZai("zai-stream").copy(streamResponses = false)
        viewModel.saveCompatProvider(provider, "sk-test")
        awaitJob(viewModel.lastRefreshJob)

        val saved = compatibleProviderManager.getProvider("zai-stream")!!
        assertFalse(saved.streamResponses)
        assertFalse(viewModel.state.value.compatProviders.single { it.id == "zai-stream" }.streamResponses)

        // Updating thinking settings must preserve streamResponses = false
        val uiState = viewModel.state.value.llmProviders.single { it.providerId == "zai-stream" }
        viewModel.setLlmThinking(uiState, enabled = false, level = "low")

        val afterThinking = compatibleProviderManager.getProvider("zai-stream")!!
        assertFalse(afterThinking.streamResponses)
        assertFalse(afterThinking.thinkingEnabled)
        assertEquals("low", afterThinking.reasoningEffort)
    }
}
