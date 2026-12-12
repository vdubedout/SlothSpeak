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
import com.slothspeak.data.CompatibleProviderManager
import com.slothspeak.data.McpConfigManager
import com.slothspeak.data.SecretUpdate
import com.slothspeak.data.ToolConfigManager
import com.slothspeak.mcp.McpApprovalPolicy
import com.slothspeak.mcp.McpAuthType
import com.slothspeak.mcp.McpCallOutcome
import com.slothspeak.mcp.McpDiscoveryResult
import com.slothspeak.mcp.McpServerConfig
import com.slothspeak.mcp.McpServerInfo
import com.slothspeak.mcp.McpToolAnnotations
import com.slothspeak.mcp.McpToolDescriptor
import com.slothspeak.mcp.McpTransport
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/**
 * Unit tests for the external MCP server management flows in [SettingsViewModel]:
 * CRUD with encrypted secret preservation/clearing, live "Test & discover" without exposing
 * secrets in UI state, per-server tool refresh & error recording, toggles, always-allowed reset,
 * stale session invalidation, and clean ViewModel teardown.
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34])
class SettingsViewModelMcpTest {

    private lateinit var app: Application
    private lateinit var prefsList: MutableList<SharedPreferences>
    private lateinit var toolConfigManager: ToolConfigManager
    private lateinit var mcpConfigManager: McpConfigManager
    private lateinit var apiKeyManager: ApiKeyManager
    private lateinit var compatibleProviderManager: CompatibleProviderManager
    private lateinit var transport: FakeMcpTransport
    private lateinit var viewModelStore: ViewModelStore
    private lateinit var viewModel: SettingsViewModel
    private var nowMs: Long = 1_700_000_000_000L

    private class FakeMcpTransport : McpTransport {
        data class DiscoverInvocation(val config: McpServerConfig, val secret: String?)

        val discoverCalls = CopyOnWriteArrayList<DiscoverInvocation>()
        val closedServerIds = CopyOnWriteArrayList<String>()
        val closeAllCalls = AtomicInteger(0)

        var onDiscover: suspend (McpServerConfig, String?) -> McpDiscoveryResult = { _, _ ->
            McpDiscoveryResult.Success(
                serverInfo = McpServerInfo(name = "Fake MCP", version = "1.0"),
                tools = listOf(McpToolDescriptor(name = "ping", description = "Ping server")),
                truncated = false
            )
        }

        override suspend fun discover(config: McpServerConfig, secret: String?): McpDiscoveryResult {
            discoverCalls.add(DiscoverInvocation(config, secret))
            return onDiscover(config, secret)
        }

        override suspend fun callTool(
            config: McpServerConfig,
            secret: String?,
            toolName: String,
            argumentsJson: String
        ): McpCallOutcome = McpCallOutcome("ok", isError = false)

        override suspend fun closeSession(serverId: String) {
            closedServerIds.add(serverId)
        }

        override suspend fun closeAllSessions() {
            closeAllCalls.incrementAndGet()
        }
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

        toolConfigManager = ToolConfigManager(
            freshPrefs("svm_mcp_tool_config"),
            freshPrefs("svm_mcp_tool_secure")
        )
        mcpConfigManager = McpConfigManager(
            freshPrefs("svm_mcp_config"),
            freshPrefs("svm_mcp_secure")
        )
        apiKeyManager = ApiKeyManager(freshPrefs("svm_mcp_api_keys"))
        compatibleProviderManager = CompatibleProviderManager(
            freshPrefs("svm_mcp_compat_config"),
            freshPrefs("svm_mcp_compat_secure")
        )
        transport = FakeMcpTransport()
        viewModelStore = ViewModelStore()
        viewModel = createViewModel(autoRefresh = false)
    }

    @After
    fun tearDown() {
        viewModelStore.clear()
        awaitJob(viewModel.lastRefreshJob)
        awaitJob(viewModel.lastSessionCloseJob)
        awaitJob(viewModel.lastCleanupJob)
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        prefsList.forEach { it.edit().clear().commit() }
    }

    private fun createViewModel(autoRefresh: Boolean): SettingsViewModel {
        val factory = object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T {
                return SettingsViewModel(
                    application = app,
                    toolConfigManager = toolConfigManager,
                    mcpConfigManager = mcpConfigManager,
                    mcpTransport = transport,
                    apiKeyManager = apiKeyManager,
                    compatibleProviderManager = compatibleProviderManager,
                    ioDispatcher = Dispatchers.IO,
                    clock = { nowMs },
                    autoRefresh = autoRefresh
                ) as T
            }
        }
        return ViewModelProvider(viewModelStore, factory)[SettingsViewModel::class.java]
    }

    private fun awaitJob(job: Job?, timeoutMs: Long = 5_000L) {
        if (job == null) return
        val deadline = System.nanoTime() + timeoutMs * 1_000_000L
        while (job.isActive) {
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            if (!job.isActive) break
            if (System.nanoTime() > deadline) {
                fail("Timed out waiting for coroutine job to finish")
            }
            Thread.sleep(5)
        }
        Shadows.shadowOf(Looper.getMainLooper()).idle()
    }

    // --- State loading ---

    @Test
    fun refreshState_populatesMcpServersWithoutExposingSecrets() {
        mcpConfigManager.saveServer(
            McpServerConfig(
                id = "srv-1",
                displayName = "GitHub",
                endpointUrl = "https://mcp.github.example/mcp",
                authType = McpAuthType.BEARER
            ),
            SecretUpdate.Set("secret-token-never-in-ui-state")
        )

        viewModel.refreshState()
        awaitJob(viewModel.lastRefreshJob)

        val servers = viewModel.state.value.tools.mcpServers
        assertEquals(1, servers.size)
        assertEquals("GitHub", servers.single().displayName)
        assertTrue(servers.single().hasSecret)
        assertFalse(viewModel.state.value.toString().contains("secret-token-never-in-ui-state"))
    }

    // --- saveMcpServer ---

    @Test
    fun saveMcpServer_createWithSecretAndDiscoveredTools_persistsCatalogAndUpdatesState() {
        val discovered = listOf(
            McpToolDescriptor("list_issues", "List issues", annotations = McpToolAnnotations(readOnlyHint = true)),
            McpToolDescriptor("delete_issue", "Delete issue", annotations = McpToolAnnotations(destructiveHint = true))
        )

        val saved = viewModel.saveMcpServer(
            McpServerDraft(
                displayName = "GitHub",
                endpointUrl = "https://mcp.github.example/mcp",
                authType = McpAuthType.BEARER,
                secretUpdate = SecretUpdate.Set("ghp_created_token"),
                approvalPolicy = McpApprovalPolicy.ASK_WRITES,
                disabledTools = setOf("delete_issue", "stale_tool"),
                discoveredTools = discovered
            )
        )

        assertNotNull(saved)
        assertEquals("ghp_created_token", mcpConfigManager.getSecret(saved!!.id))
        assertEquals(nowMs, saved.lastSyncedAt)
        assertNull(saved.lastSyncError)
        assertEquals(setOf("delete_issue"), saved.disabledTools)
        assertTrue(transport.closedServerIds.isEmpty())

        val uiServer = viewModel.state.value.tools.mcpServers.single()
        assertEquals(saved.id, uiServer.id)
        assertEquals("GitHub", uiServer.displayName)
        assertTrue(uiServer.hasSecret)
        assertEquals(1, uiServer.enabledToolCount)
        assertEquals(2, uiServer.totalToolCount)
        assertEquals(McpDiscoveryUiState.Idle, viewModel.state.value.mcpDiscoveryState)
    }

    @Test
    fun saveMcpServer_editPreservesSecretWhenBlank_andClosesSessionOnlyWhenConnectionChanges() {
        val created = viewModel.saveMcpServer(
            McpServerDraft(
                displayName = "Docs",
                endpointUrl = "https://docs.example.com/mcp",
                authType = McpAuthType.BEARER,
                secretUpdate = SecretUpdate.Set("original-secret"),
                approvalPolicy = McpApprovalPolicy.ASK_ALL
            )
        )!!
        mcpConfigManager.addAlwaysAllowedTool(created.id, "search_docs")

        // Rename + change approval policy while keeping secret blank -> secret preserved, no closeSession
        viewModel.saveMcpServer(
            McpServerDraft(
                serverId = created.id,
                displayName = "Team Docs",
                endpointUrl = "https://docs.example.com/mcp",
                authType = McpAuthType.BEARER,
                secretUpdate = SecretUpdate.KeepExisting,
                approvalPolicy = McpApprovalPolicy.ASK_WRITES
            )
        )

        assertEquals("original-secret", mcpConfigManager.getSecret(created.id))
        assertEquals("Team Docs", mcpConfigManager.getServer(created.id)?.displayName)
        assertEquals(setOf("search_docs"), mcpConfigManager.getServer(created.id)?.alwaysAllowedTools)
        assertTrue(transport.closedServerIds.isEmpty())

        // Changing endpoint URL invalidates cached session
        viewModel.saveMcpServer(
            McpServerDraft(
                serverId = created.id,
                displayName = "Team Docs",
                endpointUrl = "https://docs-v2.example.com/mcp",
                authType = McpAuthType.BEARER,
                secretUpdate = SecretUpdate.KeepExisting,
                approvalPolicy = McpApprovalPolicy.ASK_WRITES
            )
        )
        awaitJob(viewModel.lastSessionCloseJob)

        assertEquals(listOf(created.id), transport.closedServerIds)
        assertEquals("original-secret", mcpConfigManager.getSecret(created.id))
    }

    @Test
    fun saveMcpServer_switchingAuthToNoneClearsSecretAndClosesSession() {
        val created = viewModel.saveMcpServer(
            McpServerDraft(
                displayName = "API",
                endpointUrl = "https://api.example.com/mcp",
                authType = McpAuthType.CUSTOM_HEADER,
                customHeaderName = "X-API-Key",
                secretUpdate = SecretUpdate.Set("custom-key-123")
            )
        )!!
        assertTrue(mcpConfigManager.hasSecret(created.id))

        viewModel.saveMcpServer(
            McpServerDraft(
                serverId = created.id,
                displayName = "API",
                endpointUrl = "https://api.example.com/mcp",
                authType = McpAuthType.NONE,
                secretUpdate = SecretUpdate.KeepExisting
            )
        )
        awaitJob(viewModel.lastSessionCloseJob)

        assertFalse(mcpConfigManager.hasSecret(created.id))
        assertNull(mcpConfigManager.getSecret(created.id))
        assertFalse(viewModel.state.value.tools.mcpServers.single().hasSecret)
        assertEquals(listOf(created.id), transport.closedServerIds)
    }

    @Test
    fun saveMcpServer_rejectsInvalidDrafts() {
        assertNull(
            viewModel.saveMcpServer(
                McpServerDraft(displayName = "  ", endpointUrl = "https://ok.example.com/mcp")
            )
        )
        assertNull(
            viewModel.saveMcpServer(
                McpServerDraft(displayName = "Bad Scheme", endpointUrl = "ftp://example.com/mcp")
            )
        )
        assertNull(
            viewModel.saveMcpServer(
                McpServerDraft(
                    displayName = "Missing Header",
                    endpointUrl = "https://ok.example.com/mcp",
                    authType = McpAuthType.CUSTOM_HEADER,
                    customHeaderName = "   "
                )
            )
        )
        assertTrue(mcpConfigManager.getServers().isEmpty())
    }

    // --- testAndDiscoverMcpServer ---

    @Test
    fun testAndDiscoverMcpServer_usesTypedSecretOrFallsBackToSavedSecretWithoutLeakingToState() {
        val saved = viewModel.saveMcpServer(
            McpServerDraft(
                displayName = "GitHub",
                endpointUrl = "https://mcp.github.example/mcp",
                authType = McpAuthType.BEARER,
                secretUpdate = SecretUpdate.Set("saved-encrypted-secret")
            )
        )!!
        val discoveredTools = listOf(McpToolDescriptor("list_repos", "List repositories"))
        transport.onDiscover = { _, _ ->
            McpDiscoveryResult.Success(
                serverInfo = McpServerInfo(name = "GitHub MCP", version = "2.0"),
                tools = discoveredTools,
                truncated = true
            )
        }

        // 1. Blank input + existing server -> looks up saved secret silently
        val job1 = viewModel.testAndDiscoverMcpServer(
            serverId = saved.id,
            endpointUrl = "https://mcp.github.example/mcp",
            authType = McpAuthType.BEARER,
            customHeaderName = "",
            secretInput = ""
        )
        awaitJob(job1)

        assertEquals("saved-encrypted-secret", transport.discoverCalls.last().secret)
        val successState = viewModel.state.value.mcpDiscoveryState as McpDiscoveryUiState.Success
        assertEquals("GitHub MCP", successState.serverInfo.name)
        assertEquals(discoveredTools, successState.tools)
        assertTrue(successState.truncated)
        assertFalse(viewModel.state.value.toString().contains("saved-encrypted-secret"))

        // 2. Explicitly typed secret overrides saved secret
        val job2 = viewModel.testAndDiscoverMcpServer(
            serverId = saved.id,
            endpointUrl = "https://mcp.github.example/mcp",
            authType = McpAuthType.BEARER,
            customHeaderName = "",
            secretInput = "freshly-typed-token"
        )
        awaitJob(job2)

        assertEquals("freshly-typed-token", transport.discoverCalls.last().secret)
        assertFalse(viewModel.state.value.toString().contains("freshly-typed-token"))

        // 3. useSavedSecretIfBlank = false avoids sending a secret the user marked for clearing
        val job3 = viewModel.testAndDiscoverMcpServer(
            serverId = saved.id,
            endpointUrl = "https://mcp.github.example/mcp",
            authType = McpAuthType.BEARER,
            customHeaderName = "",
            secretInput = "",
            useSavedSecretIfBlank = false
        )
        awaitJob(job3)

        assertNull(transport.discoverCalls.last().secret)
    }

    @Test
    fun testAndDiscoverMcpServer_reportsErrorsAndResetsCleanly() {
        val gate = CompletableDeferred<McpDiscoveryResult>()
        transport.onDiscover = { _, _ -> gate.await() }

        val job = viewModel.testAndDiscoverMcpServer(
            serverId = null,
            endpointUrl = "https://broken.example.com/mcp",
            authType = McpAuthType.NONE,
            customHeaderName = "",
            secretInput = ""
        )
        assertEquals(McpDiscoveryUiState.Testing, viewModel.state.value.mcpDiscoveryState)

        gate.complete(McpDiscoveryResult.Error("Connection refused"))
        awaitJob(job)

        assertEquals(
            McpDiscoveryUiState.Error("Connection refused"),
            viewModel.state.value.mcpDiscoveryState
        )

        viewModel.resetMcpDiscoveryState()
        assertEquals(McpDiscoveryUiState.Idle, viewModel.state.value.mcpDiscoveryState)
    }

    // --- refreshMcpServerTools ---

    @Test
    fun refreshMcpServerTools_successPersistsToolsAndTracksRefreshingFlag() {
        val saved = viewModel.saveMcpServer(
            McpServerDraft(
                displayName = "Notes",
                endpointUrl = "https://notes.example.com/mcp",
                authType = McpAuthType.BEARER,
                secretUpdate = SecretUpdate.Set("notes-secret")
            )
        )!!
        val gate = CompletableDeferred<McpDiscoveryResult>()
        transport.onDiscover = { _, _ -> gate.await() }

        val job = viewModel.refreshMcpServerTools(saved.id)
        assertTrue(saved.id in viewModel.state.value.mcpRefreshingServerIds)

        nowMs += 5_000L
        gate.complete(
            McpDiscoveryResult.Success(
                serverInfo = McpServerInfo("Notes", "1.0"),
                tools = listOf(
                    McpToolDescriptor("list_notes", "List notes"),
                    McpToolDescriptor("create_note", "Create note")
                )
            )
        )
        awaitJob(job)

        assertFalse(saved.id in viewModel.state.value.mcpRefreshingServerIds)
        assertEquals("notes-secret", transport.discoverCalls.single().secret)
        val uiServer = viewModel.state.value.tools.mcpServers.single()
        assertEquals(2, uiServer.totalToolCount)
        assertEquals(nowMs, uiServer.lastSyncedAt)
        assertNull(uiServer.lastSyncError)
    }

    @Test
    fun refreshMcpServerTools_errorRecordsSyncErrorWithoutWipingCachedTools() {
        val initialTools = listOf(McpToolDescriptor("read_doc", "Read a doc"))
        val saved = viewModel.saveMcpServer(
            McpServerDraft(
                displayName = "Docs",
                endpointUrl = "https://docs.example.com/mcp",
                discoveredTools = initialTools
            )
        )!!
        transport.onDiscover = { _, _ ->
            McpDiscoveryResult.Error("Authentication failed (HTTP 401 Unauthorized).", httpCode = 401)
        }

        val job = viewModel.refreshMcpServerTools(saved.id)
        awaitJob(job)

        assertFalse(saved.id in viewModel.state.value.mcpRefreshingServerIds)
        val uiServer = viewModel.state.value.tools.mcpServers.single()
        assertEquals(initialTools, uiServer.discoveredTools)
        assertEquals("Authentication failed (HTTP 401 Unauthorized).", uiServer.lastSyncError)
    }

    // --- Delete, toggles, and always-allowed reset ---

    @Test
    fun deleteToggleAndClearAlwaysAllowed_updatePersistenceAndUiState() {
        val saved = viewModel.saveMcpServer(
            McpServerDraft(
                displayName = "GitHub",
                endpointUrl = "https://mcp.github.example/mcp",
                authType = McpAuthType.BEARER,
                secretUpdate = SecretUpdate.Set("tok-1"),
                discoveredTools = listOf(
                    McpToolDescriptor("list_issues"),
                    McpToolDescriptor("create_issue")
                )
            )
        )!!
        mcpConfigManager.addAlwaysAllowedTool(saved.id, "list_issues")

        // Disable server
        viewModel.setMcpServerEnabled(saved.id, false)
        assertFalse(viewModel.state.value.tools.mcpServers.single().enabled)
        assertFalse(mcpConfigManager.getServer(saved.id)!!.enabled)

        // Disable one tool
        viewModel.setMcpToolEnabled(saved.id, "create_issue", false)
        assertEquals(1, viewModel.state.value.tools.mcpServers.single().enabledToolCount)
        assertEquals(setOf("create_issue"), mcpConfigManager.getServer(saved.id)!!.disabledTools)

        // Re-enable tool
        viewModel.setMcpToolEnabled(saved.id, "create_issue", true)
        assertEquals(2, viewModel.state.value.tools.mcpServers.single().enabledToolCount)

        // Clear always-allowed tools
        assertEquals(setOf("list_issues"), viewModel.state.value.tools.mcpServers.single().alwaysAllowedTools)
        viewModel.clearMcpAlwaysAllowedTools(saved.id)
        assertTrue(viewModel.state.value.tools.mcpServers.single().alwaysAllowedTools.isEmpty())
        assertTrue(mcpConfigManager.getServer(saved.id)!!.alwaysAllowedTools.isEmpty())

        // Delete server -> removes metadata + secret + closes session
        viewModel.deleteMcpServer(saved.id)
        awaitJob(viewModel.lastSessionCloseJob)

        assertTrue(viewModel.state.value.tools.mcpServers.isEmpty())
        assertNull(mcpConfigManager.getServer(saved.id))
        assertFalse(mcpConfigManager.hasSecret(saved.id))
        assertEquals(listOf(saved.id), transport.closedServerIds)
    }

    @Test
    fun saveMcpServer_endpointUrlChangeWithoutRediscovery_clearsCatalogApprovalsAndSyncMetadata() {
        val created = viewModel.saveMcpServer(
            McpServerDraft(
                displayName = "Docs",
                endpointUrl = "https://docs-v1.example.com/mcp",
                discoveredTools = listOf(
                    McpToolDescriptor("search_docs", "Search docs"),
                    McpToolDescriptor("write_doc", "Write doc")
                ),
                disabledTools = setOf("write_doc")
            )
        )!!
        mcpConfigManager.addAlwaysAllowedTool(created.id, "search_docs")
        mcpConfigManager.recordSyncError(created.id, "previous sync error")

        val updated = viewModel.saveMcpServer(
            McpServerDraft(
                serverId = created.id,
                displayName = "Docs",
                endpointUrl = "https://docs-v2.example.com/mcp",
                disabledTools = setOf("write_doc"),
                discoveredTools = null
            )
        )!!
        awaitJob(viewModel.lastSessionCloseJob)

        assertTrue(updated.discoveredTools.isEmpty())
        assertTrue(updated.disabledTools.isEmpty())
        assertTrue(updated.alwaysAllowedTools.isEmpty())
        assertNull(updated.lastSyncedAt)
        assertNull(updated.lastSyncError)
        assertEquals(listOf(created.id), transport.closedServerIds)

        val persisted = mcpConfigManager.getServer(created.id)!!
        assertTrue(persisted.discoveredTools.isEmpty())
        assertTrue(persisted.disabledTools.isEmpty())
        assertTrue(persisted.alwaysAllowedTools.isEmpty())
        assertNull(persisted.lastSyncedAt)
        assertNull(persisted.lastSyncError)
    }

    @Test
    fun saveMcpServer_endpointUrlChangeWithFreshDiscovery_savesNewToolsAndStillClearsApprovals() {
        val created = viewModel.saveMcpServer(
            McpServerDraft(
                displayName = "Docs",
                endpointUrl = "https://docs-v1.example.com/mcp",
                discoveredTools = listOf(McpToolDescriptor("search_docs", "Old search"))
            )
        )!!
        mcpConfigManager.addAlwaysAllowedTool(created.id, "search_docs")

        nowMs += 10_000L
        val freshTools = listOf(
            McpToolDescriptor("search_docs", "New search on different server"),
            McpToolDescriptor("list_items", "List items")
        )
        val updated = viewModel.saveMcpServer(
            McpServerDraft(
                serverId = created.id,
                displayName = "Docs",
                endpointUrl = "https://docs-v2.example.com/mcp",
                disabledTools = setOf("list_items", "stale_tool"),
                discoveredTools = freshTools
            )
        )!!
        awaitJob(viewModel.lastSessionCloseJob)

        assertEquals(freshTools, updated.discoveredTools)
        assertEquals(setOf("list_items"), updated.disabledTools)
        assertTrue(
            "Approvals must never carry across endpoint URL changes",
            updated.alwaysAllowedTools.isEmpty()
        )
        assertEquals(nowMs, updated.lastSyncedAt)
        assertNull(updated.lastSyncError)
    }

    @Test
    fun saveMcpServer_rediscoveryOnSameEndpoint_prunesRemovedAlwaysAllowedTools() {
        val created = viewModel.saveMcpServer(
            McpServerDraft(
                displayName = "Docs",
                endpointUrl = "https://docs.example.com/mcp",
                discoveredTools = listOf(
                    McpToolDescriptor("keep_tool"),
                    McpToolDescriptor("removed_tool")
                )
            )
        )!!
        mcpConfigManager.addAlwaysAllowedTool(created.id, "keep_tool")
        mcpConfigManager.addAlwaysAllowedTool(created.id, "removed_tool")

        val refreshedTools = listOf(
            McpToolDescriptor("keep_tool"),
            McpToolDescriptor("brand_new_tool")
        )
        val updated = viewModel.saveMcpServer(
            McpServerDraft(
                serverId = created.id,
                displayName = "Docs",
                endpointUrl = "https://docs.example.com/mcp",
                discoveredTools = refreshedTools
            )
        )!!

        assertEquals(refreshedTools, updated.discoveredTools)
        assertEquals(setOf("keep_tool"), updated.alwaysAllowedTools)
        assertEquals(setOf("keep_tool"), mcpConfigManager.getServer(created.id)!!.alwaysAllowedTools)
    }

    @Test
    fun saveMcpServer_clearAlwaysAllowedToolsFlag_clearsApprovalsAndCommitsDisabledToolsAtomically() {
        val created = viewModel.saveMcpServer(
            McpServerDraft(
                displayName = "GitHub",
                endpointUrl = "https://mcp.github.example/mcp",
                discoveredTools = listOf(
                    McpToolDescriptor("list_issues"),
                    McpToolDescriptor("delete_issue")
                )
            )
        )!!
        mcpConfigManager.addAlwaysAllowedTool(created.id, "list_issues")

        val updated = viewModel.saveMcpServer(
            McpServerDraft(
                serverId = created.id,
                displayName = "GitHub",
                endpointUrl = "https://mcp.github.example/mcp",
                disabledTools = setOf("delete_issue", "unknown_unsaved_tool"),
                clearAlwaysAllowedTools = true
            )
        )!!

        assertTrue(updated.alwaysAllowedTools.isEmpty())
        assertEquals(setOf("delete_issue"), updated.disabledTools)
        val uiServer = viewModel.state.value.tools.mcpServers.single()
        assertTrue(uiServer.alwaysAllowedTools.isEmpty())
        assertEquals(setOf("delete_issue"), uiServer.disabledTools)
    }

    @Test
    fun refreshMcpServerTools_preservesConcurrentNonMcpToolSettingsUpdates() {
        val saved = viewModel.saveMcpServer(
            McpServerDraft(
                displayName = "Notes",
                endpointUrl = "https://notes.example.com/mcp"
            )
        )!!
        val gate = CompletableDeferred<McpDiscoveryResult>()
        transport.onDiscover = { _, _ -> gate.await() }

        val refreshJob = viewModel.refreshMcpServerTools(saved.id)
        assertTrue(saved.id in viewModel.state.value.mcpRefreshingServerIds)

        // Toggle non-MCP tool settings while the MCP refresh is in flight
        viewModel.setBraveSearchEnabled(true)
        viewModel.setMemorySearchEnabled(false)
        assertTrue(viewModel.state.value.tools.braveSearchEnabled)
        assertFalse(viewModel.state.value.tools.memorySearchEnabled)

        gate.complete(
            McpDiscoveryResult.Success(
                serverInfo = McpServerInfo("Notes", "1.0"),
                tools = listOf(McpToolDescriptor("list_notes"))
            )
        )
        awaitJob(refreshJob)

        assertTrue(viewModel.state.value.tools.braveSearchEnabled)
        assertFalse(viewModel.state.value.tools.memorySearchEnabled)
        assertEquals(1, viewModel.state.value.tools.mcpServers.single().totalToolCount)
    }

    // --- Stale refresh vs. save interleavings ---

    @Test
    fun saveMcpServer_cancelsInFlightRefreshAndBlocksStaleCatalogWrite() {
        val saved = viewModel.saveMcpServer(
            McpServerDraft(
                displayName = "Docs",
                endpointUrl = "https://docs-v1.example.com/mcp",
                discoveredTools = listOf(McpToolDescriptor("old_tool", "Old tool"))
            )
        )!!
        val gate = CompletableDeferred<McpDiscoveryResult>()
        transport.onDiscover = { _, _ -> gate.await() }

        val refreshJob = viewModel.refreshMcpServerTools(saved.id)
        assertTrue(saved.id in viewModel.state.value.mcpRefreshingServerIds)

        // Re-point the server at a different endpoint while the refresh is suspended.
        val updated = viewModel.saveMcpServer(
            McpServerDraft(
                serverId = saved.id,
                displayName = "Docs",
                endpointUrl = "https://docs-v2.example.com/mcp",
                discoveredTools = null
            )
        )!!
        assertFalse(saved.id in viewModel.state.value.mcpRefreshingServerIds)

        // Deliver the stale discovery result (old endpoint, read-only tool) *after* the save.
        gate.complete(
            McpDiscoveryResult.Success(
                serverInfo = McpServerInfo("Docs v1", "1.0"),
                tools = listOf(
                    McpToolDescriptor(
                        "stale_read_tool",
                        "Stale tool",
                        annotations = McpToolAnnotations(readOnlyHint = true)
                    )
                )
            )
        )
        awaitJob(refreshJob)

        assertFalse(saved.id in viewModel.state.value.mcpRefreshingServerIds)
        val persisted = mcpConfigManager.getServer(saved.id)!!
        assertTrue("Stale catalog must not be persisted", persisted.discoveredTools.isEmpty())
        assertNull("Stale sync timestamp must not be persisted", persisted.lastSyncedAt)
        assertNull(persisted.lastSyncError)
        assertEquals(updated.endpointUrl, persisted.endpointUrl)
        val uiServer = viewModel.state.value.tools.mcpServers.single()
        assertTrue(uiServer.discoveredTools.isEmpty())
        assertNull(uiServer.lastSyncedAt)
    }

    @Test
    fun saveMcpServer_withFreshDiscoveredTools_cancelsInFlightRefreshAndKeepsFreshTools() {
        val created = viewModel.saveMcpServer(
            McpServerDraft(
                displayName = "Notes",
                endpointUrl = "https://notes.example.com/mcp",
                discoveredTools = listOf(McpToolDescriptor("old_note_tool"))
            )
        )!!
        val gate = CompletableDeferred<McpDiscoveryResult>()
        transport.onDiscover = { _, _ -> gate.await() }

        val refreshJob = viewModel.refreshMcpServerTools(created.id)
        assertTrue(created.id in viewModel.state.value.mcpRefreshingServerIds)

        // The dialog saves its own freshly discovered tools while the refresh is still in flight.
        val freshTools = listOf(
            McpToolDescriptor("list_notes", "List notes"),
            McpToolDescriptor("create_note", "Create note")
        )
        val updated = viewModel.saveMcpServer(
            McpServerDraft(
                serverId = created.id,
                displayName = "Notes",
                endpointUrl = "https://notes.example.com/mcp",
                discoveredTools = freshTools
            )
        )!!
        assertFalse(created.id in viewModel.state.value.mcpRefreshingServerIds)
        assertEquals(freshTools, updated.discoveredTools)

        // The abandoned refresh fails afterwards; its error must not clobber the fresh catalog.
        gate.complete(McpDiscoveryResult.Error("stale refresh failed", httpCode = 500))
        awaitJob(refreshJob)

        assertFalse(created.id in viewModel.state.value.mcpRefreshingServerIds)
        val persisted = mcpConfigManager.getServer(created.id)!!
        assertEquals(freshTools, persisted.discoveredTools)
        assertEquals(nowMs, persisted.lastSyncedAt)
        assertNull(persisted.lastSyncError)
        val uiServer = viewModel.state.value.tools.mcpServers.single()
        assertEquals(freshTools, uiServer.discoveredTools)
        assertNull(uiServer.lastSyncError)
    }

    @Test
    fun onCleared_closesAllMcpSessionsCleanly() {
        viewModelStore.clear()
        awaitJob(viewModel.lastCleanupJob)

        assertEquals(1, transport.closeAllCalls.get())
    }
}
