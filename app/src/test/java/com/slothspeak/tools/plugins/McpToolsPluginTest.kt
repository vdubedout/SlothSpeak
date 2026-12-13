package com.slothspeak.tools.plugins

import android.content.Context
import android.content.SharedPreferences
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.slothspeak.data.McpConfigManager
import com.slothspeak.data.SecretUpdate
import com.slothspeak.mcp.McpApprovalPolicy
import com.slothspeak.mcp.McpAuthType
import com.slothspeak.mcp.McpCallOutcome
import com.slothspeak.mcp.McpDiscoveryResult
import com.slothspeak.mcp.McpImagePayload
import com.slothspeak.mcp.McpServerConfig
import com.slothspeak.mcp.McpServerInfo
import com.slothspeak.mcp.McpToolAnnotations
import com.slothspeak.mcp.McpToolDescriptor
import com.slothspeak.mcp.McpTransport
import com.slothspeak.tools.ToolCall
import com.slothspeak.tools.ToolConfirmationDecision
import com.slothspeak.tools.ToolConfirmationHandler
import com.slothspeak.tools.ToolConfirmationKind
import com.slothspeak.tools.ToolConfirmationRequest
import com.slothspeak.tools.ToolImagePayload
import com.slothspeak.tools.ToolRegistry
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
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
import org.robolectric.annotation.Config
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Unit tests for [McpToolsPlugin]: dynamic activation, active tool filtering & normalization,
 * concurrent bounded lazy discovery in `prepare()`, approval policies, fail-closed confirmations,
 * secret redaction in argument previews, and argument validation.
 *
 * Runs under Robolectric for real SharedPreferences and `org.json`.
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34])
class McpToolsPluginTest {

    private lateinit var configPrefs: SharedPreferences
    private lateinit var securePrefs: SharedPreferences
    private lateinit var configManager: McpConfigManager
    private lateinit var transport: FakeMcpTransport
    private var nowMs: Long = 1_700_000_000_000L

    private class FakeMcpTransport : McpTransport {
        data class DiscoverCall(val serverId: String, val secret: String?)
        data class ToolInvocation(
            val serverId: String,
            val secret: String?,
            val toolName: String,
            val argumentsJson: String
        )

        val discoverCalls = CopyOnWriteArrayList<DiscoverCall>()
        val toolCalls = CopyOnWriteArrayList<ToolInvocation>()

        var onDiscover: suspend (McpServerConfig, String?) -> McpDiscoveryResult = { _, _ ->
            McpDiscoveryResult.Success(McpServerInfo(name = "fake", version = "1.0"), emptyList())
        }
        var onCallTool: suspend (McpServerConfig, String?, String, String) -> McpCallOutcome =
            { _, _, toolName, args -> McpCallOutcome("ok:$toolName:$args", isError = false) }

        override suspend fun discover(config: McpServerConfig, secret: String?): McpDiscoveryResult {
            discoverCalls.add(DiscoverCall(config.id, secret))
            return onDiscover(config, secret)
        }

        override suspend fun callTool(
            config: McpServerConfig,
            secret: String?,
            toolName: String,
            argumentsJson: String
        ): McpCallOutcome {
            toolCalls.add(ToolInvocation(config.id, secret, toolName, argumentsJson))
            return onCallTool(config, secret, toolName, argumentsJson)
        }

        override suspend fun closeSession(serverId: String) {}
        override suspend fun closeAllSessions() {}
    }

    private class RecordingHandler(
        private val decide: (ToolConfirmationRequest) -> ToolConfirmationDecision
    ) : ToolConfirmationHandler {
        constructor(decision: ToolConfirmationDecision) : this({ decision })

        val prompts = mutableListOf<ToolConfirmationRequest>()

        override suspend fun requestConfirmation(request: ToolConfirmationRequest): ToolConfirmationDecision {
            prompts.add(request)
            return decide(request)
        }
    }

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        configPrefs = context.getSharedPreferences("test_mcp_plugin_config", Context.MODE_PRIVATE)
        securePrefs = context.getSharedPreferences("test_mcp_plugin_secure", Context.MODE_PRIVATE)
        configPrefs.edit().clear().commit()
        securePrefs.edit().clear().commit()
        configManager = McpConfigManager(configPrefs, securePrefs)
        transport = FakeMcpTransport()
        nowMs = 1_700_000_000_000L
    }

    @After
    fun tearDown() {
        configPrefs.edit().clear().commit()
        securePrefs.edit().clear().commit()
    }

    private fun newPlugin(lazyDiscoveryTimeoutMs: Long = 500L) = McpToolsPlugin(
        mcpConfigManager = configManager,
        mcpTransport = transport,
        lazyDiscoveryTimeoutMs = lazyDiscoveryTimeoutMs,
        clock = { nowMs }
    )

    private fun saveServer(
        id: String = "",
        displayName: String = "GitHub",
        endpointUrl: String = "https://mcp.github.example/rpc",
        enabled: Boolean = true,
        authType: McpAuthType = McpAuthType.NONE,
        secret: String? = null,
        approvalPolicy: McpApprovalPolicy = McpApprovalPolicy.ASK_ALL,
        tools: List<McpToolDescriptor> = emptyList(),
        disabledTools: Set<String> = emptySet(),
        alwaysAllowedTools: Set<String> = emptySet()
    ): McpServerConfig {
        val secretUpdate = if (secret != null) SecretUpdate.Set(secret) else SecretUpdate.KeepExisting
        return configManager.saveServer(
            McpServerConfig(
                id = id,
                displayName = displayName,
                endpointUrl = endpointUrl,
                enabled = enabled,
                authType = authType,
                approvalPolicy = approvalPolicy,
                discoveredTools = tools,
                disabledTools = disabledTools,
                alwaysAllowedTools = alwaysAllowedTools
            ),
            secretUpdate
        )
    }

    // --- Dynamic activation ---

    @Test
    fun isConfiguredAndEnabled_reflectLiveConfigManagerChanges() {
        val plugin = newPlugin()
        assertFalse(plugin.isConfigured())
        assertFalse(plugin.isEnabled())

        val server = saveServer(enabled = false)
        assertTrue(plugin.isConfigured())
        assertFalse(plugin.isEnabled())

        configManager.setServerEnabled(server.id, true)
        assertTrue(plugin.isConfigured())
        assertTrue(plugin.isEnabled())

        configManager.setServerEnabled(server.id, false)
        assertFalse(plugin.isEnabled())
    }

    // --- Active tool filtering & schema normalization ---

    @Test
    fun tools_filtersDisabledServersAndTools_namespacesAndNormalizesSchemas() = runBlocking {
        saveServer(
            id = "srv-enabled",
            displayName = "Docs",
            enabled = true,
            tools = listOf(
                McpToolDescriptor(
                    name = "search_pages",
                    description = "Search docs",
                    // Hand-edited / stale schema with $schema and missing properties
                    inputSchemaJson = """{"${'$'}schema":"https://json-schema.org/draft/2020-12/schema","type":"string","required":["q"]}"""
                ),
                McpToolDescriptor(
                    name = "broken_schema_tool",
                    description = "Has corrupt schema",
                    inputSchemaJson = "{not valid json"
                ),
                McpToolDescriptor(
                    name = "disabled_tool",
                    description = "Must not be exposed"
                )
            ),
            disabledTools = setOf("disabled_tool")
        )
        saveServer(
            id = "srv-disabled",
            displayName = "Offline",
            enabled = false,
            tools = listOf(McpToolDescriptor(name = "secret_tool", description = "Disabled server"))
        )

        val plugin = newPlugin()
        // Works even before prepare() is called
        val withoutPrepare = plugin.tools()
        assertEquals(
            listOf("mcp__docs__broken_schema_tool", "mcp__docs__search_pages"),
            withoutPrepare.map { it.name }
        )

        plugin.prepare()
        val definitions = plugin.tools()
        assertEquals(
            listOf("mcp__docs__broken_schema_tool", "mcp__docs__search_pages"),
            definitions.map { it.name }
        )
        assertTrue(definitions.all { it.name.startsWith("mcp__") })

        val searchDef = definitions.first { it.name == "mcp__docs__search_pages" }
        assertEquals("Search docs", searchDef.description)
        val normalizedSearchSchema = JSONObject(searchDef.inputSchemaJson)
        assertEquals("object", normalizedSearchSchema.getString("type"))
        assertNotNull(normalizedSearchSchema.optJSONObject("properties"))
        assertFalse(normalizedSearchSchema.has("\$schema"))
        assertEquals("q", normalizedSearchSchema.getJSONArray("required").getString(0))

        val brokenDef = definitions.first { it.name == "mcp__docs__broken_schema_tool" }
        val normalizedBrokenSchema = JSONObject(brokenDef.inputSchemaJson)
        assertEquals("object", normalizedBrokenSchema.getString("type"))
        assertNotNull(normalizedBrokenSchema.optJSONObject("properties"))

        // Disabled tool and disabled server's tool must fail closed in execute()
        val disabledToolRes = plugin.execute(
            ToolCall("c1", "mcp__docs__disabled_tool", "{}"),
            RecordingHandler(ToolConfirmationDecision.ALLOW_ONCE)
        )
        assertTrue(disabledToolRes.isError)
        assertTrue(disabledToolRes.content.contains("Unknown or disabled MCP tool"))

        val disabledServerRes = plugin.execute(
            ToolCall("c2", "mcp__offline__secret_tool", "{}"),
            RecordingHandler(ToolConfirmationDecision.ALLOW_ONCE)
        )
        assertTrue(disabledServerRes.isError)
        assertTrue(transport.toolCalls.isEmpty())
    }

    @Test
    fun duplicateServerDisplayNames_routeToDistinctServersWithCorrectSecrets() = runBlocking {
        saveServer(
            id = "srv-1",
            displayName = "GitHub",
            endpointUrl = "https://one.example.com/mcp",
            authType = McpAuthType.BEARER,
            secret = "token-one",
            approvalPolicy = McpApprovalPolicy.ALWAYS_ALLOW,
            tools = listOf(McpToolDescriptor(name = "list_issues"))
        )
        saveServer(
            id = "srv-2",
            displayName = "GitHub",
            endpointUrl = "https://two.example.com/mcp",
            authType = McpAuthType.BEARER,
            secret = "token-two",
            approvalPolicy = McpApprovalPolicy.ALWAYS_ALLOW,
            tools = listOf(McpToolDescriptor(name = "list_issues"))
        )

        val plugin = newPlugin()
        plugin.prepare()
        val tools = plugin.tools()
        assertEquals(2, tools.size)
        assertEquals(2, tools.map { it.name }.toSet().size)

        for (tool in tools) {
            val res = plugin.execute(ToolCall("c", tool.name, "{}"))
            assertFalse(res.isError)
        }
        assertEquals(setOf("srv-1" to "token-one", "srv-2" to "token-two"),
            transport.toolCalls.map { it.serverId to it.secret }.toSet())
    }

    // --- Lazy discovery in prepare() ---

    @Test
    fun prepare_lazyDiscoversUncachedServer_skipsCachedAndDisabledServers() = runBlocking {
        val cached = saveServer(
            id = "cached",
            displayName = "Cached",
            tools = listOf(McpToolDescriptor(name = "cached_tool"))
        )
        val uncached = saveServer(
            id = "uncached",
            displayName = "Fresh",
            authType = McpAuthType.BEARER,
            secret = "fresh-secret",
            tools = emptyList()
        )
        saveServer(
            id = "disabled-uncached",
            displayName = "Off",
            enabled = false,
            tools = emptyList()
        )

        transport.onDiscover = { config, secret ->
            assertEquals("uncached", config.id)
            assertEquals("fresh-secret", secret)
            McpDiscoveryResult.Success(
                serverInfo = McpServerInfo(name = "Fresh", version = "2.0"),
                tools = listOf(McpToolDescriptor(name = "new_tool", description = "Discovered lazily"))
            )
        }

        val plugin = newPlugin()
        plugin.prepare()

        // Only the uncached enabled server was discovered
        assertEquals(listOf("uncached"), transport.discoverCalls.map { it.serverId })
        assertEquals(
            setOf("mcp__cached__cached_tool", "mcp__fresh__new_tool"),
            plugin.tools().map { it.name }.toSet()
        )

        // Freshly discovered tools were persisted with timestamp
        val persisted = configManager.getServer(uncached.id)!!
        assertEquals(listOf("new_tool"), persisted.discoveredTools.map { it.name })
        assertEquals(nowMs, persisted.lastSyncedAt)
        assertNull(persisted.lastSyncError)
        assertEquals(listOf("cached_tool"), configManager.getServer(cached.id)!!.discoveredTools.map { it.name })

        // Second prepare() skips discovery because tools are now cached
        plugin.prepare()
        assertEquals(1, transport.discoverCalls.size)
    }

    @Test
    fun prepare_skipsLazyDiscoveryForExplicitlySyncedZeroToolServer() = runBlocking {
        saveServer(
            id = "synced-empty",
            displayName = "SyncedEmpty",
            tools = emptyList()
        )
        configManager.updateDiscoveredTools("synced-empty", emptyList(), syncedAt = nowMs)

        saveServer(
            id = "never-synced",
            displayName = "NeverSynced",
            tools = emptyList()
        )
        transport.onDiscover = { _, _ ->
            McpDiscoveryResult.Success(McpServerInfo("Empty", "1.0"), emptyList())
        }

        val plugin = newPlugin()
        plugin.prepare()

        // Only the never-synced server was probed; the already-synced 0-tool server was skipped
        assertEquals(listOf("never-synced"), transport.discoverCalls.map { it.serverId })
        assertEquals(nowMs, configManager.getServer("never-synced")!!.lastSyncedAt)
        assertTrue(plugin.tools().isEmpty())

        // Subsequent turn also skips never-synced because it is now explicitly synced with 0 tools
        plugin.prepare()
        assertEquals(1, transport.discoverCalls.size)
    }

    @Test
    fun prepare_handlesErrorTimeoutAndExceptionGracefullyWithoutBlockingOtherServers() = runBlocking {
        val errorServer = saveServer(id = "err", displayName = "Err")
        val slowServer = saveServer(id = "slow", displayName = "Slow")
        val crashServer = saveServer(id = "crash", displayName = "Crash")
        val goodServer = saveServer(id = "good", displayName = "Good")

        transport.onDiscover = { config, _ ->
            when (config.id) {
                "err" -> McpDiscoveryResult.Error("Connection refused")
                "slow" -> {
                    delay(10_000L)
                    McpDiscoveryResult.Success(McpServerInfo(), listOf(McpToolDescriptor("too_late")))
                }
                "crash" -> throw IllegalStateException("unexpected boom")
                "good" -> McpDiscoveryResult.Success(
                    McpServerInfo(),
                    listOf(McpToolDescriptor("healthy_tool"))
                )
                else -> error("unexpected server ${config.id}")
            }
        }

        val plugin = newPlugin(lazyDiscoveryTimeoutMs = 150L)
        withTimeout(5_000L) {
            plugin.prepare()
        }

        assertEquals(listOf("mcp__good__healthy_tool"), plugin.tools().map { it.name })
        assertEquals("Connection refused", configManager.getServer(errorServer.id)!!.lastSyncError)
        assertTrue(configManager.getServer(slowServer.id)!!.lastSyncError!!.contains("timed out"))
        assertEquals("unexpected boom", configManager.getServer(crashServer.id)!!.lastSyncError)
        assertNull(configManager.getServer(goodServer.id)!!.lastSyncError)
    }

    @Test
    fun prepare_runsLazyDiscoveryConcurrentlyAcrossUncachedServers() = runBlocking {
        saveServer(id = "s1", displayName = "One")
        saveServer(id = "s2", displayName = "Two")
        val oneEntered = CompletableDeferred<Unit>()
        val twoEntered = CompletableDeferred<Unit>()

        // Each server awaits the other: sequential discovery would deadlock until timeout.
        transport.onDiscover = { config, _ ->
            if (config.id == "s1") {
                oneEntered.complete(Unit)
                twoEntered.await()
            } else {
                twoEntered.complete(Unit)
                oneEntered.await()
            }
            McpDiscoveryResult.Success(McpServerInfo(), listOf(McpToolDescriptor("ping")))
        }

        val plugin = newPlugin(lazyDiscoveryTimeoutMs = 3_000L)
        withTimeout(5_000L) {
            plugin.prepare()
        }

        assertEquals(setOf("mcp__one__ping", "mcp__two__ping"), plugin.tools().map { it.name }.toSet())
    }

    @Test
    fun prepare_propagatesCallerCancellation() = runBlocking {
        saveServer(id = "s1", displayName = "Hanging")
        val entered = CompletableDeferred<Unit>()
        transport.onDiscover = { _, _ ->
            entered.complete(Unit)
            delay(10_000L)
            McpDiscoveryResult.Success(McpServerInfo(), emptyList())
        }

        val plugin = newPlugin(lazyDiscoveryTimeoutMs = 30_000L)
        val outcome = CompletableDeferred<Throwable?>()
        val job = launch(Dispatchers.Default) {
            try {
                plugin.prepare()
                outcome.complete(null)
            } catch (e: Throwable) {
                outcome.complete(e)
            }
        }

        entered.await()
        job.cancelAndJoin()

        val failure = outcome.await()
        assertTrue("expected CancellationException but got $failure", failure is CancellationException)
    }

    @Test
    fun prepare_pinsSnapshotForTurn_whileExecuteStillEnforcesMidTurnDisable() = runBlocking {
        val server = saveServer(
            id = "s1",
            displayName = "Docs",
            approvalPolicy = McpApprovalPolicy.ALWAYS_ALLOW,
            tools = listOf(McpToolDescriptor(name = "read_doc"))
        )
        val plugin = newPlugin()
        plugin.prepare()

        // Snapshot remains consistent for tools() within the turn even if config changes mid-turn
        assertEquals(listOf("mcp__docs__read_doc"), plugin.tools().map { it.name })

        // Disabling the tool mid-turn still causes execute() to fail closed
        configManager.setToolEnabled(server.id, "read_doc", false)
        val result = plugin.execute(ToolCall("c1", "mcp__docs__read_doc", "{}"))
        assertTrue(result.isError)
        assertTrue(result.content.contains("Unknown or disabled MCP tool"))
        assertTrue(transport.toolCalls.isEmpty())
    }

    // --- Approval policies ---

    @Test
    fun askAll_allowOnceExecutesWithoutPersisting() = runBlocking {
        val server = saveServer(
            id = "s1",
            displayName = "GitHub",
            approvalPolicy = McpApprovalPolicy.ASK_ALL,
            tools = listOf(
                McpToolDescriptor(
                    name = "list_issues",
                    annotations = McpToolAnnotations(readOnlyHint = true, destructiveHint = false)
                )
            )
        )
        val plugin = newPlugin()
        plugin.prepare()
        val handler = RecordingHandler(ToolConfirmationDecision.ALLOW_ONCE)

        val first = plugin.execute(ToolCall("c1", "mcp__github__list_issues", "{}"), handler)
        val second = plugin.execute(ToolCall("c2", "mcp__github__list_issues", "{}"), handler)

        assertFalse(first.isError)
        assertFalse(second.isError)
        assertEquals(2, handler.prompts.size)
        assertEquals(2, transport.toolCalls.size)
        assertTrue(configManager.getServer(server.id)!!.alwaysAllowedTools.isEmpty())
        assertEquals(McpApprovalPolicy.ASK_ALL, configManager.getServer(server.id)!!.approvalPolicy)
    }

    @Test
    fun askAll_alwaysAllowToolPersistsAndSkipsPromptOnSecondCallInSameTurn() = runBlocking {
        val server = saveServer(
            id = "s1",
            displayName = "GitHub",
            approvalPolicy = McpApprovalPolicy.ASK_ALL,
            tools = listOf(
                McpToolDescriptor(name = "create_issue"),
                McpToolDescriptor(name = "delete_issue")
            )
        )
        val plugin = newPlugin()
        plugin.prepare()

        val allowToolHandler = RecordingHandler(ToolConfirmationDecision.ALWAYS_ALLOW_TOOL)
        val first = plugin.execute(ToolCall("c1", "mcp__github__create_issue", """{"title":"Bug"}"""), allowToolHandler)
        assertFalse(first.isError)
        assertEquals(1, allowToolHandler.prompts.size)
        assertEquals(setOf("create_issue"), configManager.getServer(server.id)!!.alwaysAllowedTools)
        assertEquals(McpApprovalPolicy.ASK_ALL, configManager.getServer(server.id)!!.approvalPolicy)

        // Second call to SAME tool in the same turn (no new prepare()) skips prompt even with DENY handler!
        val denyHandler = RecordingHandler(ToolConfirmationDecision.DENY)
        val second = plugin.execute(ToolCall("c2", "mcp__github__create_issue", """{"title":"Bug 2"}"""), denyHandler)
        assertFalse(second.isError)
        assertTrue(denyHandler.prompts.isEmpty())
        assertEquals(2, transport.toolCalls.size)

        // A DIFFERENT tool on the same server still asks!
        val otherTool = plugin.execute(ToolCall("c3", "mcp__github__delete_issue", """{"id":1}"""), denyHandler)
        assertTrue(otherTool.isError)
        assertEquals(1, denyHandler.prompts.size)
        assertEquals(2, transport.toolCalls.size)
    }

    @Test
    fun askAll_alwaysAllowServerPersistsPolicyAndSkipsPromptForOtherToolsInSameTurn() = runBlocking {
        val server = saveServer(
            id = "s1",
            displayName = "GitHub",
            approvalPolicy = McpApprovalPolicy.ASK_ALL,
            tools = listOf(
                McpToolDescriptor(name = "create_issue"),
                McpToolDescriptor(name = "close_issue")
            )
        )
        val plugin = newPlugin()
        plugin.prepare()

        val allowServerHandler = RecordingHandler(ToolConfirmationDecision.ALWAYS_ALLOW_SERVER)
        val first = plugin.execute(ToolCall("c1", "mcp__github__create_issue", "{}"), allowServerHandler)
        assertFalse(first.isError)
        assertEquals(1, allowServerHandler.prompts.size)
        assertEquals(McpApprovalPolicy.ALWAYS_ALLOW, configManager.getServer(server.id)!!.approvalPolicy)

        // Another tool on the same server skips prompt immediately in the same turn!
        val denyHandler = RecordingHandler(ToolConfirmationDecision.DENY)
        val second = plugin.execute(ToolCall("c2", "mcp__github__close_issue", "{}"), denyHandler)
        assertFalse(second.isError)
        assertTrue(denyHandler.prompts.isEmpty())
        assertEquals(2, transport.toolCalls.size)
    }

    @Test
    fun askWrites_skipsPromptOnlyWhenReadOnlyTrueAndDestructiveNotTrue() = runBlocking {
        saveServer(
            id = "s1",
            displayName = "Repo",
            approvalPolicy = McpApprovalPolicy.ASK_WRITES,
            tools = listOf(
                McpToolDescriptor(
                    name = "ro_clean",
                    annotations = McpToolAnnotations(readOnlyHint = true, destructiveHint = false)
                ),
                McpToolDescriptor(
                    name = "ro_unspecified_destructive",
                    annotations = McpToolAnnotations(readOnlyHint = true, destructiveHint = null)
                ),
                McpToolDescriptor(
                    name = "unannotated",
                    annotations = null
                ),
                McpToolDescriptor(
                    name = "ro_false",
                    annotations = McpToolAnnotations(readOnlyHint = false, destructiveHint = false)
                ),
                McpToolDescriptor(
                    name = "ro_null",
                    annotations = McpToolAnnotations(readOnlyHint = null, destructiveHint = false)
                ),
                McpToolDescriptor(
                    name = "ro_and_destructive",
                    annotations = McpToolAnnotations(readOnlyHint = true, destructiveHint = true)
                )
            )
        )
        val plugin = newPlugin()
        plugin.prepare()

        // Both clean read-only variants run without prompting
        val denyHandler = RecordingHandler(ToolConfirmationDecision.DENY)
        assertFalse(plugin.execute(ToolCall("c1", "mcp__repo__ro_clean", "{}"), denyHandler).isError)
        assertFalse(plugin.execute(ToolCall("c2", "mcp__repo__ro_unspecified_destructive", "{}"), denyHandler).isError)
        assertTrue(denyHandler.prompts.isEmpty())
        assertEquals(2, transport.toolCalls.size)

        // Every non-read-only, unannotated, null-readOnly, or destructive-conflicting tool MUST ask (fail-closed!)
        for (rawName in listOf("unannotated", "ro_false", "ro_null", "ro_and_destructive")) {
            val handler = RecordingHandler(ToolConfirmationDecision.DENY)
            val result = plugin.execute(ToolCall("c_$rawName", "mcp__repo__$rawName", "{}"), handler)
            assertTrue("$rawName must require confirmation and fail when denied", result.isError)
            assertEquals("$rawName must prompt exactly once", 1, handler.prompts.size)
        }
        // None of the denied tools reached the remote server
        assertEquals(2, transport.toolCalls.size)
    }

    @Test
    fun alwaysAllowPolicy_skipsPromptEvenForDestructiveTools() = runBlocking {
        saveServer(
            id = "s1",
            displayName = "Admin",
            approvalPolicy = McpApprovalPolicy.ALWAYS_ALLOW,
            tools = listOf(
                McpToolDescriptor(
                    name = "drop_cache",
                    annotations = McpToolAnnotations(readOnlyHint = false, destructiveHint = true)
                )
            )
        )
        val plugin = newPlugin()
        plugin.prepare()
        val handler = RecordingHandler(ToolConfirmationDecision.DENY)

        val result = plugin.execute(ToolCall("c1", "mcp__admin__drop_cache", "{}"), handler)

        assertFalse(result.isError)
        assertTrue(handler.prompts.isEmpty())
        assertEquals(1, transport.toolCalls.size)
    }

    // --- Fail-closed confirmation ---

    @Test
    fun failClosed_nullHandlerThrowingHandlerDenyAndUnexpectedDecisionsMakeZeroRemoteCalls() = runBlocking {
        val server = saveServer(
            id = "s1",
            displayName = "GitHub",
            approvalPolicy = McpApprovalPolicy.ASK_ALL,
            tools = listOf(McpToolDescriptor(name = "create_issue"))
        )
        val plugin = newPlugin()
        plugin.prepare()
        val call = ToolCall("c1", "mcp__github__create_issue", """{"title":"x"}""")

        // 1. null handler
        val nullResult = plugin.execute(call, confirmationHandler = null)
        assertTrue(nullResult.isError)

        // 2. throwing handler
        val throwingHandler = ToolConfirmationHandler { throw IllegalStateException("dialog crashed") }
        val throwResult = plugin.execute(call, throwingHandler)
        assertTrue(throwResult.isError)
        assertTrue(throwResult.content.contains("not approved"))

        // 3. DENY and unexpected HTTP decisions
        for (decision in listOf(
            ToolConfirmationDecision.DENY,
            ToolConfirmationDecision.ALWAYS_ALLOW_HOST,
            ToolConfirmationDecision.ALWAYS_ALLOW_ALL
        )) {
            val handler = RecordingHandler(decision)
            val result = plugin.execute(call, handler)
            assertTrue("decision $decision must fail closed", result.isError)
            assertEquals(1, handler.prompts.size)
        }

        // Zero remote calls and no policy mutation across all fail-closed cases
        assertTrue(transport.toolCalls.isEmpty())
        assertEquals(McpApprovalPolicy.ASK_ALL, configManager.getServer(server.id)!!.approvalPolicy)
        assertTrue(configManager.getServer(server.id)!!.alwaysAllowedTools.isEmpty())
    }

    @Test
    fun confirmationHandler_cancellationExceptionPropagates() = runBlocking {
        saveServer(
            id = "s1",
            displayName = "GitHub",
            approvalPolicy = McpApprovalPolicy.ASK_ALL,
            tools = listOf(McpToolDescriptor(name = "create_issue"))
        )
        val plugin = newPlugin()
        plugin.prepare()
        val cancellingHandler = ToolConfirmationHandler { throw CancellationException("user cancelled") }

        try {
            plugin.execute(ToolCall("c1", "mcp__github__create_issue", "{}"), cancellingHandler)
            fail("Expected CancellationException to propagate")
        } catch (e: CancellationException) {
            assertEquals("user cancelled", e.message)
        }
        assertTrue(transport.toolCalls.isEmpty())
    }

    // --- Confirmation request payload & secret redaction ---

    @Test
    fun confirmationRequest_populatesTypedMcpMetadataAndRedactsSecretsCappedAt2000Chars() = runBlocking {
        saveServer(
            id = "s1",
            displayName = "GitHub",
            endpointUrl = "https://mcp.github.example:8443/v1/rpc",
            approvalPolicy = McpApprovalPolicy.ASK_ALL,
            tools = listOf(
                McpToolDescriptor(
                    name = "delete_repo",
                    annotations = McpToolAnnotations(readOnlyHint = false, destructiveHint = true)
                )
            )
        )
        val plugin = newPlugin()
        plugin.prepare()

        val args = JSONObject()
            .put("Authorization", "Bearer eyJhbGciOi.superSecretJwt")
            .put("api_key", "sk-live-1234567890abcdef")
            .put("webhook", "https://alice:hunter2@hooks.example.com/cb?token=tok_secret99")
            .put("repo", "sloth/speak")
            .put("padding", "z".repeat(3_000))
            .toString()

        val handler = RecordingHandler(ToolConfirmationDecision.DENY)
        plugin.execute(ToolCall("c1", "mcp__github__delete_repo", args), handler)

        val request = handler.prompts.single()
        assertEquals(ToolConfirmationKind.MCP_TOOL, request.kind)
        assertEquals("mcp__github__delete_repo", request.toolName)
        assertEquals("https://mcp.github.example:8443/v1/rpc", request.url)
        assertEquals("mcp.github.example", request.host)
        assertEquals("Allow MCP tool?", request.title)
        assertEquals("GitHub", request.mcpServerName)
        assertEquals("delete_repo", request.mcpRawToolName)
        assertEquals(false, request.mcpReadOnlyHint)
        assertEquals(true, request.mcpDestructiveHint)
        assertTrue(request.details.contains("Server" to "GitHub"))
        assertTrue(request.details.contains("Tool" to "delete_repo"))
        assertTrue(request.details.contains("Host" to "mcp.github.example"))
        assertTrue(request.details.any { it.first == "Hint" && it.second.contains("Destructive") })

        val preview = request.bodyPreview!!
        assertTrue("bodyPreview must be capped at 2000 chars, was ${preview.length}", preview.length <= 2_000)
        assertEquals(2_000, preview.length)
        assertFalse("Bearer JWT leaked", preview.contains("superSecretJwt"))
        assertFalse("API key leaked", preview.contains("1234567890abcdef"))
        assertFalse("URL password leaked", preview.contains("hunter2"))
        assertFalse("Query token leaked", preview.contains("tok_secret99"))
        assertTrue("Non-secret field should remain visible", preview.contains("sloth/speak"))
    }

    @Test
    fun emptyArguments_yieldNullBodyPreviewInConfirmationRequest() = runBlocking {
        saveServer(
            id = "s1",
            displayName = "Ping",
            approvalPolicy = McpApprovalPolicy.ASK_ALL,
            tools = listOf(McpToolDescriptor(name = "ping"))
        )
        val plugin = newPlugin()
        plugin.prepare()

        val handler = RecordingHandler(ToolConfirmationDecision.ALLOW_ONCE)
        val result = plugin.execute(ToolCall("c1", "mcp__ping__ping", "   "), handler)

        assertFalse(result.isError)
        assertNull(handler.prompts.single().bodyPreview)
        assertEquals("{}", transport.toolCalls.single().argumentsJson)
    }

    // --- Argument validation & remote error propagation ---

    @Test
    fun invalidJsonArguments_failFastWithoutConfirmationOrRemoteCall() = runBlocking {
        saveServer(
            id = "s1",
            displayName = "GitHub",
            approvalPolicy = McpApprovalPolicy.ASK_ALL,
            tools = listOf(McpToolDescriptor(name = "create_issue"))
        )
        val plugin = newPlugin()
        plugin.prepare()
        val handler = RecordingHandler(ToolConfirmationDecision.ALLOW_ONCE)

        for (badArgs in listOf("{not json", "[1, 2, 3]", "\"plain string\"", """{"a":1} trailing""")) {
            val result = plugin.execute(ToolCall("c1", "mcp__github__create_issue", badArgs), handler)
            assertTrue("bad args '$badArgs' must fail", result.isError)
            assertTrue(result.content.contains("Invalid tool arguments"))
        }
        assertTrue("invalid arguments must never prompt user", handler.prompts.isEmpty())
        assertTrue("invalid arguments must never hit remote server", transport.toolCalls.isEmpty())
    }

    @Test
    fun remoteToolErrorOutcome_propagatesIsErrorAndContent() = runBlocking {
        saveServer(
            id = "s1",
            displayName = "GitHub",
            approvalPolicy = McpApprovalPolicy.ALWAYS_ALLOW,
            tools = listOf(McpToolDescriptor(name = "create_issue"))
        )
        transport.onCallTool = { _, _, _, _ ->
            McpCallOutcome(content = "MCP error (-32602): Missing title", isError = true)
        }
        val plugin = newPlugin()
        plugin.prepare()

        val result = plugin.execute(ToolCall("c_err", "mcp__github__create_issue", "{}"))

        assertTrue(result.isError)
        assertEquals("c_err", result.toolCallId)
        assertEquals("mcp__github__create_issue", result.name)
        assertEquals("MCP error (-32602): Missing title", result.content)
    }

    @Test
    fun toolRegistryIntegration_lazyDiscoveryRoutingAndSameTurnApprovalPersistence() = runBlocking {
        saveServer(
            id = "s1",
            displayName = "Notes",
            endpointUrl = "https://notes.example.com/mcp",
            approvalPolicy = McpApprovalPolicy.ASK_ALL,
            tools = emptyList()
        )
        transport.onDiscover = { _, _ ->
            McpDiscoveryResult.Success(
                McpServerInfo(name = "Notes", version = "1.0"),
                listOf(McpToolDescriptor(name = "create_note", description = "Create a note"))
            )
        }

        val registry = ToolRegistry(listOf(newPlugin()))
        registry.prepare()

        val active = registry.activeTools()
        assertEquals(listOf("mcp__notes__create_note"), active.map { it.name })

        val allowToolHandler = RecordingHandler(ToolConfirmationDecision.ALWAYS_ALLOW_TOOL)
        val first = registry.execute(
            ToolCall("c1", "mcp__notes__create_note", """{"title":"Hello"}"""),
            allowToolHandler
        )
        assertFalse(first.isError)
        assertEquals(1, allowToolHandler.prompts.size)

        // Second call in the same turn bypasses confirmation via persisted alwaysAllowedTools
        val denyHandler = RecordingHandler(ToolConfirmationDecision.DENY)
        val second = registry.execute(
            ToolCall("c2", "mcp__notes__create_note", """{"title":"World"}"""),
            denyHandler
        )
        assertFalse(second.isError)
        assertTrue(denyHandler.prompts.isEmpty())
        assertEquals(2, transport.toolCalls.size)
    }

    @Test
    fun confirmationRequest_blankDisplayNameFallsBackToServerId() = runBlocking {
        saveServer(
            id = "srv-fallback",
            displayName = "   ",
            approvalPolicy = McpApprovalPolicy.ASK_ALL,
            tools = listOf(McpToolDescriptor(name = "ping"))
        )
        val plugin = newPlugin()
        plugin.prepare()

        val exposedName = plugin.tools().single().name
        val handler = RecordingHandler(ToolConfirmationDecision.DENY)
        plugin.execute(ToolCall("c1", exposedName, "{}"), handler)

        val request = handler.prompts.single()
        assertEquals("srv-fallback", request.mcpServerName)
        assertTrue(request.details.contains("Server" to "srv-fallback"))
    }

    @Test
    fun prepare_endpointChangedDuringLazyDiscovery_doesNotPersistOrExposeStaleTools() = runBlocking {
        saveServer(
            id = "s1",
            displayName = "Docs",
            endpointUrl = "https://old.example/mcp",
            enabled = true,
            tools = emptyList()
        )
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        transport.onDiscover = { _, _ ->
            entered.complete(Unit)
            release.await()
            McpDiscoveryResult.Success(
                McpServerInfo(name = "old", version = "1.0"),
                listOf(
                    McpToolDescriptor(
                        name = "old_tool",
                        description = "Tool from the old endpoint",
                        annotations = McpToolAnnotations(readOnlyHint = true)
                    )
                )
            )
        }

        val plugin = newPlugin(lazyDiscoveryTimeoutMs = 10_000L)
        val prepareJob = launch(Dispatchers.Default) { plugin.prepare() }
        withTimeout(5_000L) { entered.await() }

        // Settings edits the endpoint while the lazy discovery call is still in flight.
        saveServer(
            id = "s1",
            displayName = "Docs",
            endpointUrl = "https://new.example/mcp",
            enabled = true,
            tools = emptyList()
        )
        release.complete(Unit)
        withTimeout(5_000L) { prepareJob.join() }

        val updated = configManager.getServer("s1")!!
        assertEquals("https://new.example/mcp", updated.endpointUrl)
        assertTrue("stale tools must not be persisted", updated.discoveredTools.isEmpty())
        assertNull("stale sync timestamp must not be persisted", updated.lastSyncedAt)

        assertTrue(
            "stale old-endpoint tools must not be exposed",
            plugin.tools().none { it.name.contains("old_tool") }
        )
        assertTrue("no tool should be exposed for the new, undiscovered endpoint", plugin.tools().isEmpty())
    }

    @Test
    fun prepare_secretLookupFailureForOneServerDoesNotCancelSiblingDiscovery() = runBlocking {
        saveServer(
            id = "broken",
            displayName = "Broken",
            endpointUrl = "https://broken.example.com/mcp",
            tools = emptyList()
        )
        saveServer(
            id = "healthy",
            displayName = "Healthy",
            endpointUrl = "https://healthy.example.com/mcp",
            tools = emptyList()
        )
        transport.onDiscover = { server, _ ->
            McpDiscoveryResult.Success(
                McpServerInfo(name = server.displayName, version = "1.0"),
                listOf(McpToolDescriptor(name = "list_items"))
            )
        }
        val failingSecurePrefs = object : SharedPreferences by securePrefs {
            override fun getString(key: String?, defValue: String?): String? {
                if (key == "mcp_secret_broken") {
                    throw SecurityException("keystore unavailable")
                }
                return securePrefs.getString(key, defValue)
            }
        }
        val isolatedConfigManager = McpConfigManager(configPrefs, failingSecurePrefs)
        val plugin = McpToolsPlugin(
            mcpConfigManager = isolatedConfigManager,
            mcpTransport = transport,
            clock = { nowMs }
        )

        plugin.prepare()

        assertEquals(listOf("mcp__healthy__list_items"), plugin.tools().map { it.name })
        assertEquals("keystore unavailable", isolatedConfigManager.getServer("broken")?.lastSyncError)
        assertNull(isolatedConfigManager.getServer("healthy")?.lastSyncError)
    }

    @Test
    fun execute_forwardsMcpImagesOntoToolResultAndPreservesThroughToolRegistry() = runBlocking {
        saveServer(
            id = "s-img",
            displayName = "Charts",
            approvalPolicy = McpApprovalPolicy.ALWAYS_ALLOW,
            tools = listOf(McpToolDescriptor(name = "render_chart"))
        )
        val payload1 = McpImagePayload(base64Data = "AQIDBA==", mimeType = "image/png")
        val payload2 = McpImagePayload(base64Data = "BQYHCA==", mimeType = "image/webp")
        transport.onCallTool = { _, _, _, _ ->
            McpCallOutcome(
                content = "[image content: image/png]\n\n[image content: image/webp]",
                isError = false,
                images = listOf(payload1, payload2)
            )
        }

        val plugin = newPlugin()
        val registry = ToolRegistry(listOf(plugin), maxOutputChars = 20)
        registry.prepare()

        val result = registry.execute(ToolCall("c_img", "mcp__charts__render_chart", "{}"))

        assertFalse(result.isError)
        assertTrue(result.content.contains("[truncated]"))
        assertEquals(
            listOf(
                ToolImagePayload(base64Data = "AQIDBA==", mimeType = "image/png"),
                ToolImagePayload(base64Data = "BQYHCA==", mimeType = "image/webp")
            ),
            result.images
        )
    }
}
