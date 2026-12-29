package com.slothspeak.mcp

/** Authentication mode for connecting to an external MCP server over HTTP. */
enum class McpAuthType {
    NONE,
    BEARER,
    CUSTOM_HEADER
}

/** Confirmation policy for invoking tools exposed by an external MCP server. */
enum class McpApprovalPolicy {
    ASK_ALL,
    ASK_WRITES,
    ALWAYS_ALLOW
}

/** Optional MCP ToolAnnotations hints returned by `tools/list`. */
data class McpToolAnnotations(
    val title: String? = null,
    val readOnlyHint: Boolean? = null,
    val destructiveHint: Boolean? = null,
    val idempotentHint: Boolean? = null,
    val openWorldHint: Boolean? = null
)

/** Metadata for a single tool discovered from an MCP server via `tools/list`. */
data class McpToolDescriptor(
    val name: String,
    val description: String = "",
    val inputSchemaJson: String = DEFAULT_INPUT_SCHEMA_JSON,
    val annotations: McpToolAnnotations? = null
) {
    companion object {
        const val DEFAULT_INPUT_SCHEMA_JSON = """{"type":"object","properties":{}}"""
    }
}

/** Server identity returned by the MCP `initialize` handshake. */
data class McpServerInfo(
    val name: String = "",
    val version: String = "",
    val protocolVersion: String = ""
)

/**
 * Non-secret configuration and cached tool catalog for one external MCP server.
 * Secrets (Bearer token or custom header value) are stored separately in
 * EncryptedSharedPreferences keyed by [id].
 */
data class McpServerConfig(
    val id: String,
    val displayName: String,
    val endpointUrl: String,
    val enabled: Boolean = true,
    val authType: McpAuthType = McpAuthType.NONE,
    val customHeaderName: String = "",
    val approvalPolicy: McpApprovalPolicy = McpApprovalPolicy.ASK_ALL,
    val discoveredTools: List<McpToolDescriptor> = emptyList(),
    val disabledTools: Set<String> = emptySet(),
    val alwaysAllowedTools: Set<String> = emptySet(),
    val lastSyncedAt: Long? = null,
    val lastSyncError: String? = null
)

/** Result of connecting to an MCP server and discovering its tools. */
sealed class McpDiscoveryResult {
    data class Success(
        val serverInfo: McpServerInfo,
        val tools: List<McpToolDescriptor>,
        val truncated: Boolean = false
    ) : McpDiscoveryResult()

    data class Error(
        val message: String,
        val httpCode: Int? = null
    ) : McpDiscoveryResult()
}

/** Base64-encoded image returned inside an MCP `tools/call` content block. */
data class McpImagePayload(
    val base64Data: String,
    val mimeType: String?
)

/** Outcome of executing a remote MCP tool via `tools/call`. */
data class McpCallOutcome(
    val content: String,
    val isError: Boolean = false,
    val images: List<McpImagePayload> = emptyList()
)
