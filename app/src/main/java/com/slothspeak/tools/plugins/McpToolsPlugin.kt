package com.slothspeak.tools.plugins

import android.util.Log
import com.slothspeak.data.McpConfigManager
import com.slothspeak.mcp.McpApprovalPolicy
import com.slothspeak.mcp.McpDiscoveryResult
import com.slothspeak.mcp.McpJsonRpc
import com.slothspeak.mcp.McpServerConfig
import com.slothspeak.mcp.McpToolDescriptor
import com.slothspeak.mcp.McpToolNameMap
import com.slothspeak.mcp.McpToolNaming
import com.slothspeak.mcp.McpTransport
import com.slothspeak.tools.MAX_CONFIRMATION_PREVIEW_CHARS
import com.slothspeak.tools.ToolCall
import com.slothspeak.tools.ToolConfirmationDecision
import com.slothspeak.tools.ToolConfirmationHandler
import com.slothspeak.tools.ToolConfirmationKind
import com.slothspeak.tools.ToolConfirmationRequest
import com.slothspeak.tools.ToolDefinition
import com.slothspeak.tools.ToolImagePayload
import com.slothspeak.tools.ToolPlugin
import com.slothspeak.tools.ToolResult
import com.slothspeak.tools.hostOf
import com.slothspeak.tools.redactConfirmationPreview
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONObject

/**
 * Exposes tools from configured external Model Context Protocol (MCP) servers as a
 * [ToolPlugin] in [com.slothspeak.tools.ToolRegistry].
 *
 * Lifecycle & safety guarantees:
 * - **Dynamic activation**: [isConfigured] and [isEnabled] read live state from
 *   [mcpConfigManager], so servers added/toggled in Settings take effect on the next turn
 *   without restarting the service.
 * - **Turn snapshotting & bounded lazy discovery**: [prepare] snapshots enabled servers for
 *   the turn, concurrently discovers any enabled server with an empty tool cache under
 *   [lazyDiscoveryTimeoutMs], persists newly discovered tools, and isolates per-server failures
 *   so an offline server never blocks other servers or the LLM turn.
 * - **Collision-free namespacing**: all external tools are prefixed with `mcp__<slug>__<tool>`
 *   via [McpToolNaming] so they can never shadow built-in tools or collide across servers.
 * - **Fail-closed approvals**: [McpApprovalPolicy.ASK_ALL] always prompts,
 *   [McpApprovalPolicy.ASK_WRITES] skips prompts ONLY when `readOnlyHint == true` AND
 *   `destructiveHint != true`, and missing/throwing handlers or non-MCP confirmation decisions
 *   always fail closed with zero remote calls.
 */
class McpToolsPlugin(
    private val mcpConfigManager: McpConfigManager,
    private val mcpTransport: McpTransport,
    private val lazyDiscoveryTimeoutMs: Long = DEFAULT_LAZY_DISCOVERY_TIMEOUT_MS,
    private val clock: () -> Long = System::currentTimeMillis
) : ToolPlugin {

    private class TurnSnapshot(
        val nameMap: McpToolNameMap,
        val descriptorsByKey: Map<Pair<String, String>, McpToolDescriptor>,
        val serverNamesById: Map<String, String>,
        val definitions: List<ToolDefinition>
    ) {
        companion object {
            val EMPTY = TurnSnapshot(
                nameMap = McpToolNameMap.EMPTY,
                descriptorsByKey = emptyMap(),
                serverNamesById = emptyMap(),
                definitions = emptyList()
            )
        }
    }

    /** Read-only metadata for enriching MCP timeline blocks without changing [ToolPlugin]. */
    data class ToolMetadata(
        val serverName: String,
        val serverSlug: String,
        val rawToolName: String,
        val readOnlyHint: Boolean? = null,
        val destructiveHint: Boolean? = null
    )

    @Volatile
    private var turnSnapshot: TurnSnapshot? = null

    override val id: String = PLUGIN_ID

    override val displayName: String = "MCP Servers"

    override val description: String =
        "Invoke tools exposed by configured external Model Context Protocol (MCP) servers."

    override fun isConfigured(): Boolean = mcpConfigManager.getServers().isNotEmpty()

    override fun isEnabled(): Boolean = mcpConfigManager.getServers().any { it.enabled }

    override suspend fun prepare() {
        val enabledServers = mcpConfigManager.getServers().filter { it.enabled }
        if (enabledServers.isEmpty()) {
            turnSnapshot = TurnSnapshot.EMPTY
            return
        }

        val uncachedServers = enabledServers.filter {
            it.discoveredTools.isEmpty() && it.lastSyncedAt == null
        }
        val discoveredById: Map<String, McpServerConfig> = if (uncachedServers.isEmpty()) {
            emptyMap()
        } else {
            coroutineScope {
                uncachedServers.map { server ->
                    async {
                        discoverServerSafely(server)?.let { server.id to it }
                    }
                }.awaitAll().filterNotNull().toMap()
            }
        }

        // Re-read each server so any concurrent settings change (disable/delete/tool toggle) is
        // honoured while still retaining freshly discovered tools. Tools discovered against an
        // OLD endpoint must never be attached to a server whose endpoint changed mid-discovery.
        val effectiveServers = enabledServers.mapNotNull { server ->
            val discovered = discoveredById[server.id]
            val latest = mcpConfigManager.getServer(server.id) ?: return@mapNotNull null
            if (!latest.enabled) return@mapNotNull null
            if (latest.endpointUrl != server.endpointUrl) return@mapNotNull latest
            if (discovered != null && latest.discoveredTools.isEmpty()) discovered else latest
        }
        turnSnapshot = buildSnapshot(effectiveServers)
    }

    override fun tools(): List<ToolDefinition> = currentSnapshot().definitions

    /**
     * Returns read-only metadata for an exposed MCP tool name (`mcp__<slug>__<tool>`), or
     * `null` if unknown. Safe to call during streaming before execution.
     */
    fun lookupToolMetadata(exposedToolName: String): ToolMetadata? {
        val snapshot = currentSnapshot()
        val ref = snapshot.nameMap.resolve(exposedToolName) ?: return null
        val descriptor = snapshot.descriptorsByKey[ref.serverId to ref.rawToolName]
        val serverName = snapshot.serverNamesById[ref.serverId]?.ifBlank { null }
            ?: ref.serverSlug.ifBlank { null }
            ?: "MCP"
        return ToolMetadata(
            serverName = serverName,
            serverSlug = ref.serverSlug,
            rawToolName = ref.rawToolName,
            readOnlyHint = descriptor?.annotations?.readOnlyHint,
            destructiveHint = descriptor?.annotations?.destructiveHint
        )
    }

    override suspend fun execute(
        call: ToolCall,
        confirmationHandler: ToolConfirmationHandler?
    ): ToolResult {
        val snapshot = currentSnapshot()
        val ref = snapshot.nameMap.resolve(call.name)
            ?: return unknownOrDisabled(call)
        val snapshotDescriptor = snapshot.descriptorsByKey[ref.serverId to ref.rawToolName]
            ?: return unknownOrDisabled(call)

        // Re-read the latest server config so approvals persisted earlier in the SAME multi-tool
        // turn (ALWAYS_ALLOW_TOOL / ALWAYS_ALLOW_SERVER) take effect immediately, and servers or
        // tools disabled mid-turn fail closed.
        val latestServer = mcpConfigManager.getServer(ref.serverId)
            ?: return unknownOrDisabled(call)
        if (!latestServer.enabled || ref.rawToolName in latestServer.disabledTools) {
            return unknownOrDisabled(call)
        }
        val descriptor = latestServer.discoveredTools.firstOrNull { it.name == ref.rawToolName }
            ?: snapshotDescriptor

        val parsedArgs = try {
            McpJsonRpc.parseArgumentsObject(call.argumentsJson)
        } catch (e: IllegalArgumentException) {
            return call.error(e.message ?: "Invalid tool arguments: expected a JSON object.")
        }
        val normalizedArgsJson = parsedArgs.toString()

        if (!isPreApproved(latestServer, descriptor)) {
            approveCall(call, latestServer, descriptor, parsedArgs, normalizedArgsJson, confirmationHandler)
                ?.let { return it }
        }

        val outcome = mcpTransport.callTool(
            config = latestServer,
            secret = mcpConfigManager.getSecret(latestServer.id),
            toolName = descriptor.name,
            argumentsJson = normalizedArgsJson
        )
        return ToolResult(
            toolCallId = call.id,
            name = call.name,
            content = outcome.content,
            isError = outcome.isError,
            images = outcome.images.map { img ->
                ToolImagePayload(base64Data = img.base64Data, mimeType = img.mimeType)
            }
        )
    }

    // --- Discovery & snapshotting ---

    /**
     * Returns true when the persisted config still matches the endpoint/auth snapshot that was
     * used to start discovery. Guards against Settings edits/deletes landed during the (up to
     * [lazyDiscoveryTimeoutMs]) lazy-discovery window.
     */
    private fun isDiscoverySnapshotStillCurrent(server: McpServerConfig): Boolean {
        val current = mcpConfigManager.getServer(server.id) ?: return false
        return current.endpointUrl == server.endpointUrl &&
            current.authType == server.authType &&
            current.customHeaderName == server.customHeaderName
    }

    private suspend fun discoverServerSafely(server: McpServerConfig): McpServerConfig? {
        return try {
            val secret = mcpConfigManager.getSecret(server.id)
            val result = withTimeoutOrNull(lazyDiscoveryTimeoutMs) {
                mcpTransport.discover(server, secret)
            }
            when (result) {
                is McpDiscoveryResult.Success -> {
                    if (!isDiscoverySnapshotStillCurrent(server)) {
                        Log.w(
                            TAG,
                            "Discarding lazy MCP discovery for ${server.id} (${server.displayName}): " +
                                "endpoint/auth changed or server deleted during discovery"
                        )
                        return null
                    }
                    val syncedAt = clock()
                    mcpConfigManager.updateDiscoveredTools(server.id, result.tools, syncedAt)
                    server.copy(
                        discoveredTools = result.tools.toList(),
                        lastSyncedAt = syncedAt,
                        lastSyncError = null
                    )
                }
                is McpDiscoveryResult.Error -> {
                    Log.w(TAG, "Lazy MCP discovery failed for ${server.id} (${server.displayName}): ${result.message}")
                    if (!isDiscoverySnapshotStillCurrent(server)) return null
                    mcpConfigManager.recordSyncError(server.id, result.message)
                    server.copy(lastSyncError = result.message)
                }
                null -> {
                    val message = "Discovery timed out after ${lazyDiscoveryTimeoutMs}ms."
                    Log.w(TAG, "Lazy MCP discovery timed out for ${server.id} (${server.displayName})")
                    if (!isDiscoverySnapshotStillCurrent(server)) return null
                    mcpConfigManager.recordSyncError(server.id, message)
                    server.copy(lastSyncError = message)
                }
            }
        } catch (e: TimeoutCancellationException) {
            currentCoroutineContext().ensureActive()
            val message = e.message ?: "Discovery timed out."
            Log.w(TAG, "Lazy MCP discovery timed out for ${server.id} (${server.displayName}): $message")
            if (!isDiscoverySnapshotStillCurrent(server)) return null
            mcpConfigManager.recordSyncError(server.id, message)
            server.copy(lastSyncError = message)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val message = e.message ?: e.javaClass.simpleName
            Log.w(TAG, "Lazy MCP discovery threw for ${server.id} (${server.displayName}): $message")
            if (!isDiscoverySnapshotStillCurrent(server)) return null
            mcpConfigManager.recordSyncError(server.id, message)
            server.copy(lastSyncError = message)
        }
    }

    private fun currentSnapshot(): TurnSnapshot =
        turnSnapshot ?: buildSnapshot(mcpConfigManager.getServers().filter { it.enabled })

    private fun buildSnapshot(enabledServers: List<McpServerConfig>): TurnSnapshot {
        if (enabledServers.isEmpty()) return TurnSnapshot.EMPTY

        val descriptorsByKey = LinkedHashMap<Pair<String, String>, McpToolDescriptor>()
        val serverNamesById = LinkedHashMap<String, String>(enabledServers.size)
        for (server in enabledServers) {
            serverNamesById[server.id] = server.displayName.ifBlank { server.id }
            for (descriptor in server.discoveredTools) {
                if (descriptor.name.isBlank()) continue
                if (descriptor.name in server.disabledTools) continue
                descriptorsByKey.putIfAbsent(server.id to descriptor.name, descriptor)
            }
        }

        val nameMap = McpToolNaming.buildMapping(enabledServers)
        val definitions = ArrayList<ToolDefinition>(descriptorsByKey.size)
        for (ref in nameMap.allEntries()) {
            val descriptor = descriptorsByKey[ref.serverId to ref.rawToolName] ?: continue
            definitions.add(
                ToolDefinition(
                    name = ref.exposedName,
                    description = McpJsonRpc.truncateDescription(descriptor.description),
                    inputSchemaJson = McpJsonRpc.normalizeInputSchemaJson(descriptor.inputSchemaJson)
                )
            )
        }

        return TurnSnapshot(
            nameMap = nameMap,
            descriptorsByKey = descriptorsByKey,
            serverNamesById = serverNamesById,
            definitions = definitions
        )
    }

    // --- Approval policy & confirmation ---

    private fun isPreApproved(server: McpServerConfig, descriptor: McpToolDescriptor): Boolean {
        if (server.approvalPolicy == McpApprovalPolicy.ALWAYS_ALLOW) return true
        if (descriptor.name in server.alwaysAllowedTools) return true
        if (server.approvalPolicy == McpApprovalPolicy.ASK_WRITES) {
            val annotations = descriptor.annotations
            // Fail closed: require an explicit readOnlyHint=true AND no destructiveHint=true.
            if (annotations?.readOnlyHint == true && annotations.destructiveHint != true) {
                return true
            }
        }
        return false
    }

    private suspend fun approveCall(
        call: ToolCall,
        server: McpServerConfig,
        descriptor: McpToolDescriptor,
        parsedArgs: JSONObject,
        normalizedArgsJson: String,
        confirmationHandler: ToolConfirmationHandler?
    ): ToolResult? {
        val serverLabel = server.displayName.ifBlank { server.id }
        val handler = confirmationHandler ?: return call.denied(descriptor.name, serverLabel)

        val host = extractHost(server.endpointUrl)
        val annotationNote = when {
            descriptor.annotations?.destructiveHint == true -> "Destructive (server hint)"
            descriptor.annotations?.readOnlyHint == true -> "Read-only (server hint)"
            else -> null
        }
        val details = buildList {
            add("Server" to serverLabel)
            add("Tool" to descriptor.name)
            if (host.isNotBlank()) add("Host" to host)
            if (annotationNote != null) add("Hint" to annotationNote)
        }
        val bodyPreview = formatArgumentsPreview(parsedArgs, normalizedArgsJson)

        val request = ToolConfirmationRequest(
            toolName = call.name,
            kind = ToolConfirmationKind.MCP_TOOL,
            url = server.endpointUrl,
            host = host,
            title = "Allow MCP tool?",
            message = "The assistant wants to call \"${descriptor.name}\" on MCP server \"$serverLabel\".",
            details = details,
            bodyPreview = bodyPreview,
            mcpServerName = serverLabel,
            mcpRawToolName = descriptor.name,
            mcpReadOnlyHint = descriptor.annotations?.readOnlyHint,
            mcpDestructiveHint = descriptor.annotations?.destructiveHint
        )

        val decision = try {
            handler.requestConfirmation(request)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // Fail closed: a broken confirmation flow must never turn into an unapproved tool call.
            Log.w(TAG, "Confirmation for MCP tool ${descriptor.name} on ${server.id} failed: ${e.message ?: e.javaClass.simpleName}")
            return call.error(
                "MCP tool \"${descriptor.name}\" on \"$serverLabel\" was not approved: " +
                    (e.message ?: e.javaClass.simpleName)
            )
        }

        return when (decision) {
            ToolConfirmationDecision.ALLOW_ONCE -> null
            ToolConfirmationDecision.ALWAYS_ALLOW_TOOL -> {
                mcpConfigManager.addAlwaysAllowedTool(server.id, descriptor.name)
                null
            }
            ToolConfirmationDecision.ALWAYS_ALLOW_SERVER -> {
                mcpConfigManager.setApprovalPolicy(server.id, McpApprovalPolicy.ALWAYS_ALLOW)
                null
            }
            ToolConfirmationDecision.ALWAYS_ALLOW_HOST,
            ToolConfirmationDecision.ALWAYS_ALLOW_ALL,
            ToolConfirmationDecision.DENY -> call.denied(descriptor.name, serverLabel)
        }
    }

    // --- Helpers ---

    private fun extractHost(endpointUrl: String): String =
        endpointUrl.trim().toHttpUrlOrNull()?.host?.lowercase()
            ?: hostOf(endpointUrl)?.lowercase()
            ?: ""

    private fun formatArgumentsPreview(parsedArgs: JSONObject, normalizedArgsJson: String): String? {
        if (parsedArgs.length() == 0) return null
        val pretty = try {
            unescapeJsonSlashes(parsedArgs.toString(2))
        } catch (_: Exception) {
            unescapeJsonSlashes(normalizedArgsJson)
        }
        return redactConfirmationPreview(pretty, MAX_BODY_PREVIEW_CHARS)
    }

    private fun unknownOrDisabled(call: ToolCall): ToolResult =
        call.error("Unknown or disabled MCP tool: ${call.name}")

    private fun ToolCall.error(message: String): ToolResult =
        ToolResult(toolCallId = id, name = name, content = message, isError = true)

    private fun ToolCall.denied(rawToolName: String, serverLabel: String): ToolResult =
        error("User denied MCP tool \"$rawToolName\" on \"$serverLabel\".")

    companion object {
        const val PLUGIN_ID = "mcp_tools"
        const val DEFAULT_LAZY_DISCOVERY_TIMEOUT_MS = 8_000L
        const val MAX_BODY_PREVIEW_CHARS = MAX_CONFIRMATION_PREVIEW_CHARS

        private const val TAG = "McpToolsPlugin"

        /**
         * Android's `org.json.JSONObject.toString` escapes `/` as `\/`, which breaks URL patterns
         * in secret redaction and degrades readability in the confirmation dialog. Replaces only
         * JSON-escaped `\/` while preserving literal `\\/` sequences.
         */
        internal fun unescapeJsonSlashes(json: String): String {
            if (!json.contains("\\/")) return json
            val sb = StringBuilder(json.length)
            var i = 0
            while (i < json.length) {
                val ch = json[i]
                if (ch == '\\' && i + 1 < json.length) {
                    val next = json[i + 1]
                    if (next == '/') {
                        sb.append('/')
                        i += 2
                        continue
                    }
                    sb.append(ch).append(next)
                    i += 2
                    continue
                }
                sb.append(ch)
                i++
            }
            return sb.toString()
        }
    }
}
