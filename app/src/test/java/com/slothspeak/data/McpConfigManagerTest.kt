package com.slothspeak.data

import android.content.Context
import android.content.SharedPreferences
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.slothspeak.mcp.McpApprovalPolicy
import com.slothspeak.mcp.McpAuthType
import com.slothspeak.mcp.McpServerConfig
import com.slothspeak.mcp.McpToolAnnotations
import com.slothspeak.mcp.McpToolDescriptor
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * CRUD + secret-isolation tests for McpConfigManager using the plain-prefs constructor
 * (no Android Keystore). Runs under Robolectric for real SharedPreferences + org.json.
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34])
class McpConfigManagerTest {

    private lateinit var context: Context
    private lateinit var configPrefs: SharedPreferences
    private lateinit var securePrefs: SharedPreferences
    private lateinit var manager: McpConfigManager

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        configPrefs = context.getSharedPreferences("test_mcp_config", Context.MODE_PRIVATE)
        securePrefs = context.getSharedPreferences("test_mcp_secure", Context.MODE_PRIVATE)
        configPrefs.edit().clear().commit()
        securePrefs.edit().clear().commit()
        manager = McpConfigManager(configPrefs, securePrefs)
    }

    @After
    fun tearDown() {
        configPrefs.edit().clear().commit()
        securePrefs.edit().clear().commit()
    }

    private fun server(
        id: String = "",
        displayName: String = "Docs",
        endpointUrl: String = "https://mcp.example.com/rpc",
        authType: McpAuthType = McpAuthType.NONE
    ) = McpServerConfig(id = id, displayName = displayName, endpointUrl = endpointUrl, authType = authType)

    // --- CRUD ---

    @Test
    fun saveServer_blankIdGeneratesUuid() {
        val saved = manager.saveServer(server())

        assertTrue(saved.id.isNotBlank())
        assertEquals(listOf(saved.id), manager.getServers().map { it.id })
        assertEquals(saved, manager.getServer(saved.id))
    }

    @Test
    fun saveServer_blankIdGeneratesDistinctUuids() {
        val first = manager.saveServer(server(displayName = "A"))
        val second = manager.saveServer(server(displayName = "B"))

        assertTrue(first.id != second.id)
        assertEquals(2, manager.getServers().size)
    }

    @Test
    fun saveServer_updatePreservesOrderAndFields() {
        val a = manager.saveServer(server(displayName = "A"))
        val b = manager.saveServer(server(displayName = "B"))
        val c = manager.saveServer(server(displayName = "C"))

        manager.saveServer(server(id = b.id, displayName = "B-updated", endpointUrl = "https://new.example.com"))

        val servers = manager.getServers()
        assertEquals(listOf(a.id, b.id, c.id), servers.map { it.id })
        assertEquals("B-updated", servers[1].displayName)
        assertEquals("https://new.example.com", servers[1].endpointUrl)
    }

    @Test
    fun deleteServer_removesMetadataAndSecret() {
        val saved = manager.saveServer(
            server(authType = McpAuthType.BEARER),
            SecretUpdate.Set("token-1")
        )

        manager.deleteServer(saved.id)

        assertNull(manager.getServer(saved.id))
        assertFalse(manager.hasSecret(saved.id))
        assertNull(securePrefs.getString("mcp_secret_${saved.id}", null))
        assertTrue(manager.getServers().isEmpty())
    }

    // --- Secret semantics ---

    @Test
    fun saveServer_keepExisting_preservesSecret() {
        val saved = manager.saveServer(
            server(authType = McpAuthType.BEARER),
            SecretUpdate.Set("original-token")
        )

        manager.saveServer(server(id = saved.id, displayName = "Renamed", authType = McpAuthType.BEARER))

        assertEquals("original-token", manager.getSecret(saved.id))
        assertTrue(manager.hasSecret(saved.id))
    }

    @Test
    fun saveServer_setReplacesSecret() {
        val saved = manager.saveServer(
            server(authType = McpAuthType.BEARER),
            SecretUpdate.Set("first-token")
        )

        manager.saveServer(
            server(id = saved.id, authType = McpAuthType.BEARER),
            SecretUpdate.Set("second-token")
        )

        assertEquals("second-token", manager.getSecret(saved.id))
    }

    @Test
    fun saveServer_clearRemovesSecret() {
        val saved = manager.saveServer(
            server(authType = McpAuthType.BEARER),
            SecretUpdate.Set("doomed-token")
        )

        manager.saveServer(
            server(id = saved.id, authType = McpAuthType.BEARER),
            SecretUpdate.Clear
        )

        assertFalse(manager.hasSecret(saved.id))
        assertNull(manager.getSecret(saved.id))
    }

    @Test
    fun saveServer_authTypeNone_clearsStaleSecret() {
        val saved = manager.saveServer(
            server(authType = McpAuthType.BEARER),
            SecretUpdate.Set("stale-token")
        )

        // Editing other fields while switching to no auth must not leave the secret behind.
        manager.saveServer(server(id = saved.id, displayName = "Renamed", authType = McpAuthType.NONE))

        assertFalse(manager.hasSecret(saved.id))
        assertNull(securePrefs.getString("mcp_secret_${saved.id}", null))
    }

    @Test
    fun secrets_liveOnlyInSecurePrefs_neverInConfigPrefs() {
        val secret = "super-secret-bearer-token-42"
        val saved = manager.saveServer(
            server(authType = McpAuthType.CUSTOM_HEADER),
            SecretUpdate.Set(secret)
        )

        assertEquals(secret, securePrefs.getString("mcp_secret_${saved.id}", null))
        assertFalse(
            "secret leaked into config prefs",
            configPrefs.all.values.any { it.toString().contains(secret) }
        )
        assertFalse(
            "secret leaked into config prefs keys",
            configPrefs.all.keys.any { it.contains(secret) }
        )
    }

    // --- Mutations ---

    @Test
    fun setServerEnabled_roundTrip() {
        val saved = manager.saveServer(server())

        manager.setServerEnabled(saved.id, false)
        assertFalse(manager.getServer(saved.id)!!.enabled)

        manager.setServerEnabled(saved.id, true)
        assertTrue(manager.getServer(saved.id)!!.enabled)
    }

    @Test
    fun updateDiscoveredTools_roundTripsToolsAndClearsSyncError() {
        val saved = manager.saveServer(server())
        manager.recordSyncError(saved.id, "connection refused")

        val annotations = McpToolAnnotations(
            title = "Read a page",
            readOnlyHint = false,
            destructiveHint = true,
            idempotentHint = false,
            openWorldHint = true
        )
        val tools = listOf(
            McpToolDescriptor(name = "read_page", description = "Fetch a page", inputSchemaJson = """{"type":"object","properties":{"url":{"type":"string"}}}"""),
            McpToolDescriptor(name = "write_file", annotations = annotations)
        )
        manager.updateDiscoveredTools(saved.id, tools, syncedAt = 12345L)

        val stored = manager.getServer(saved.id)!!
        assertEquals(tools, stored.discoveredTools)
        assertEquals(12345L, stored.lastSyncedAt)
        assertNull(stored.lastSyncError)
        assertEquals(2, stored.discoveredTools.size)
        assertEquals(annotations, stored.discoveredTools[1].annotations)
        assertEquals("read_page", stored.discoveredTools[0].name)
    }

    @Test
    fun updateDiscoveredTools_missingFieldsDefaultSafely() {
        val saved = manager.saveServer(server())
        configPrefs.edit()
            .putString(
                "mcp_servers",
                """[{"id":"${saved.id}","displayName":"Docs","endpointUrl":"https://mcp.example.com","discoveredTools":[{"name":"t1"}]}]"""
            )
            .commit()

        val stored = manager.getServer(saved.id)!!
        assertEquals(McpToolDescriptor(name = "t1"), stored.discoveredTools.single())
        assertTrue(stored.enabled)
        assertEquals(McpAuthType.NONE, stored.authType)
        assertEquals(McpApprovalPolicy.ASK_ALL, stored.approvalPolicy)
        assertNull(stored.lastSyncedAt)
    }

    @Test
    fun recordSyncError_preservesCachedToolsAndLastSyncTime() {
        val saved = manager.saveServer(server())
        val tools = listOf(McpToolDescriptor(name = "read_page"))
        manager.updateDiscoveredTools(saved.id, tools, syncedAt = 777L)

        manager.recordSyncError(saved.id, "HTTP 503")

        val stored = manager.getServer(saved.id)!!
        assertEquals(tools, stored.discoveredTools)
        assertEquals(777L, stored.lastSyncedAt)
        assertEquals("HTTP 503", stored.lastSyncError)
    }

    @Test
    fun setToolEnabled_updatesDisabledTools() {
        val saved = manager.saveServer(server())
        manager.updateDiscoveredTools(
            saved.id,
            listOf(McpToolDescriptor(name = "a"), McpToolDescriptor(name = "b")),
            syncedAt = 1L
        )

        manager.setToolEnabled(saved.id, "a", false)

        assertEquals(setOf("a"), manager.getServer(saved.id)!!.disabledTools)

        manager.setToolEnabled(saved.id, "a", true)

        assertTrue(manager.getServer(saved.id)!!.disabledTools.isEmpty())
    }

    @Test
    fun addAlwaysAllowedTool_and_clearAlwaysAllowedTools() {
        val saved = manager.saveServer(server())

        manager.addAlwaysAllowedTool(saved.id, "search")
        manager.addAlwaysAllowedTool(saved.id, "fetch")

        assertEquals(setOf("search", "fetch"), manager.getServer(saved.id)!!.alwaysAllowedTools)

        manager.clearAlwaysAllowedTools(saved.id)

        assertTrue(manager.getServer(saved.id)!!.alwaysAllowedTools.isEmpty())
    }

    @Test
    fun setApprovalPolicy_roundTrip() {
        val saved = manager.saveServer(server())
        assertEquals(McpApprovalPolicy.ASK_ALL, manager.getServer(saved.id)!!.approvalPolicy)

        manager.setApprovalPolicy(saved.id, McpApprovalPolicy.ALWAYS_ALLOW)

        assertEquals(McpApprovalPolicy.ALWAYS_ALLOW, manager.getServer(saved.id)!!.approvalPolicy)
    }

    // --- UI projection ---

    @Test
    fun toUiStates_reportsCountsAndHasSecret_neverCarriesSecret() {
        val secret = "ui-projection-secret"
        val saved = manager.saveServer(
            server(authType = McpAuthType.BEARER),
            SecretUpdate.Set(secret)
        )
        manager.updateDiscoveredTools(
            saved.id,
            listOf(
                McpToolDescriptor(name = "a"),
                McpToolDescriptor(name = "b"),
                McpToolDescriptor(name = "c")
            ),
            syncedAt = 9L
        )
        manager.setToolEnabled(saved.id, "b", false)

        val states = manager.toUiStates()

        assertEquals(1, states.size)
        val ui = states.single()
        assertEquals(saved.id, ui.id)
        assertTrue(ui.hasSecret)
        assertEquals(3, ui.totalToolCount)
        assertEquals(2, ui.enabledToolCount)
        assertEquals(setOf("b"), ui.disabledTools)
        assertEquals(9L, ui.lastSyncedAt)
        assertFalse(
            "UI state carries the raw secret",
            ui.toString().contains(secret)
        )
    }

    @Test
    fun toUiStates_hasSecretFalseWhenNoSecretStored() {
        manager.saveServer(server(authType = McpAuthType.NONE))

        val ui = manager.toUiStates().single()

        assertFalse(ui.hasSecret)
        assertEquals(0, ui.totalToolCount)
        assertEquals(0, ui.enabledToolCount)
    }

    // --- Resilience ---

    @Test
    fun getServers_malformedJson_returnsEmptyList() {
        configPrefs.edit().putString("mcp_servers", "this is not json {{{").commit()

        assertTrue(manager.getServers().isEmpty())
        assertTrue(manager.toUiStates().isEmpty())
        assertNull(manager.getServer("whatever"))
    }

    @Test
    fun getServers_corruptedEntriesSkipped_validEntryRecovered() {
        val good = manager.saveServer(server(displayName = "Good"))

        val raw = """
            [
              {"displayName":"missing id"},
              "just-a-string-not-an-object",
              {"id":"${good.id}","displayName":"Good","endpointUrl":"https://mcp.example.com"},
              {"id":"   ","displayName":"blank id"}
            ]
        """.trimIndent()
        configPrefs.edit().putString("mcp_servers", raw).commit()

        val servers = manager.getServers()

        assertEquals(listOf(good.id), servers.map { it.id })
        assertEquals("Good", servers.single().displayName)
    }

    @Test
    fun getServers_unknownEnumValues_defaultSafely() {
        configPrefs.edit()
            .putString(
                "mcp_servers",
                """[{"id":"s1","displayName":"X","endpointUrl":"https://x","authType":"BOGUS","approvalPolicy":"WHATEVER"}]"""
            )
            .commit()

        val stored = manager.getServer("s1")!!

        assertEquals(McpAuthType.NONE, stored.authType)
        assertEquals(McpApprovalPolicy.ASK_ALL, stored.approvalPolicy)
    }

    @Test
    fun getServers_nothingStored_returnsEmptyList() {
        assertTrue(manager.getServers().isEmpty())
    }

    @Test
    fun mutations_onMissingServer_areNoOps() {
        manager.setServerEnabled("ghost", false)
        manager.updateDiscoveredTools("ghost", listOf(McpToolDescriptor(name = "t")), syncedAt = 1L)
        manager.recordSyncError("ghost", "boom")
        manager.setToolEnabled("ghost", "t", false)
        manager.addAlwaysAllowedTool("ghost", "t")
        manager.clearAlwaysAllowedTools("ghost")
        manager.setApprovalPolicy("ghost", McpApprovalPolicy.ALWAYS_ALLOW)
        manager.deleteServer("ghost")

        assertTrue(manager.getServers().isEmpty())
        assertFalse(manager.hasSecret("ghost"))
    }

    // --- Cross-instance concurrency ---

    @Test
    fun concurrentMutationsAcrossSeparateInstances_doNotClobberUpdates() {
        val managerA = McpConfigManager(configPrefs, securePrefs)
        val managerB = McpConfigManager(configPrefs, securePrefs)
        val shared = managerA.saveServer(server(displayName = "Shared"))

        val iterations = 40
        val startGate = CountDownLatch(1)
        val ready = CountDownLatch(2)
        val failure = AtomicReference<Throwable?>(null)

        val threadA = Thread {
            try {
                ready.countDown()
                assertTrue(startGate.await(5, TimeUnit.SECONDS))
                for (i in 0 until iterations) {
                    managerA.addAlwaysAllowedTool(shared.id, "allow_a_$i")
                    managerA.saveServer(server(id = "srv-a-$i", displayName = "A$i"))
                }
            } catch (t: Throwable) {
                failure.compareAndSet(null, t)
            }
        }

        val threadB = Thread {
            try {
                ready.countDown()
                assertTrue(startGate.await(5, TimeUnit.SECONDS))
                for (i in 0 until iterations) {
                    managerB.addAlwaysAllowedTool(shared.id, "allow_b_$i")
                    managerB.setToolEnabled(shared.id, "disabled_b_$i", false)
                    managerB.saveServer(server(id = "srv-b-$i", displayName = "B$i"))
                }
            } catch (t: Throwable) {
                failure.compareAndSet(null, t)
            }
        }

        threadA.start()
        threadB.start()
        assertTrue(ready.await(5, TimeUnit.SECONDS))
        startGate.countDown()
        threadA.join(10_000)
        threadB.join(10_000)

        failure.get()?.let { throw AssertionError("Concurrent worker failed", it) }

        val allServers = managerA.getServers()
        assertEquals(1 + iterations * 2, allServers.size)
        val updatedShared = managerB.getServer(shared.id)!!
        val expectedAllowed = (0 until iterations).flatMap { listOf("allow_a_$it", "allow_b_$it") }.toSet()
        val expectedDisabled = (0 until iterations).map { "disabled_b_$it" }.toSet()
        assertEquals(expectedAllowed, updatedShared.alwaysAllowedTools)
        assertEquals(expectedDisabled, updatedShared.disabledTools)
    }
}
