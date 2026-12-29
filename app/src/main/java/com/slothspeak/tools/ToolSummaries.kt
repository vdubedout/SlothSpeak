package com.slothspeak.tools

import com.slothspeak.mcp.McpToolNaming
import com.slothspeak.tools.plugins.BraveSearchPlugin
import com.slothspeak.tools.plugins.HttpRequestPlugin
import com.slothspeak.tools.plugins.MemoryToolsPlugin
import org.json.JSONException
import org.json.JSONObject

/*
 * Human-readable one-liners derived from a [ToolCall]. They are shown while a tool runs
 * (the pipeline status "Searching web: …") and in the persisted tool trace of an answer.
 * Everything here is best-effort: malformed arguments never throw, they just render raw.
 */

/** One-line status for a tool that is about to run, e.g. `Searching web: "tokyo weather"`. */
internal fun formatToolSummary(call: ToolCall): String {
    val args = parseArguments(call.argumentsJson)
    return when (call.name) {
        BraveSearchPlugin.TOOL_NAME -> {
            val query = args?.queryString("query")?.ifBlank { null } ?: call.argumentsJson
            "Searching web: \"$query\""
        }

        HttpRequestPlugin.TOOL_NAME -> {
            val method = args?.queryString("method")?.uppercase()?.ifBlank { null } ?: "GET"
            val host = args?.queryString("url")?.let(::hostOf)
            if (host == null) "HTTP $method…" else "HTTP $method $host…"
        }

        MemoryToolsPlugin.SEARCH_TOOL_NAME -> {
            val query = args?.queryString("query")?.ifBlank { null } ?: call.argumentsJson
            "Searching memories: \"$query\""
        }

        MemoryToolsPlugin.READ_TOOL_NAME -> {
            val id = args?.takeIf { it.has("conversation_id") }?.optLong("conversation_id")
            if (id == null || id <= 0L) "Reading past conversation…" else "Reading conversation #$id…"
        }

        else -> {
            val parsedMcp = McpToolNaming.parseExposedName(call.name)
            if (parsedMcp != null) {
                "Calling ${parsedMcp.toolName} on ${parsedMcp.serverSlug}…"
            } else {
                "Running ${formatToolDisplayName(call.name)}"
            }
        }
    }
}

/** Short single-line rendering of a tool's arguments for the tool trace. */
internal fun formatToolArguments(name: String, argumentsJson: String): String {
    val args = parseArguments(argumentsJson) ?: return argumentsJson.take(MAX_RAW_CHARS)
    return when (name) {
        BraveSearchPlugin.TOOL_NAME -> buildList {
            args.queryString("query")?.let { add("query=\"$it\"") }
            if (args.has("count")) add("count=${args.optInt("count")}")
            args.queryString("freshness")?.let { add("freshness=$it") }
        }.joinToString(" · ")

        HttpRequestPlugin.TOOL_NAME -> listOfNotNull(
            args.queryString("method")?.uppercase(),
            args.queryString("url")
        ).joinToString(" ")

        MemoryToolsPlugin.SEARCH_TOOL_NAME -> buildList {
            args.queryString("query")?.let { add("query=\"$it\"") }
            if (args.has("limit")) add("limit=${args.optInt("limit")}")
        }.joinToString(" · ")

        MemoryToolsPlugin.READ_TOOL_NAME -> buildList {
            if (args.has("conversation_id")) add("conversation_id=${args.optLong("conversation_id")}")
            args.queryString("query")?.let { add("query=\"$it\"") }
        }.joinToString(" · ")

        else -> {
            val keys: Iterator<String>? = args.keys()
            keys?.asSequence()
                ?.mapNotNull { key -> args.queryString(key)?.let { "$key=$it" } }
                ?.joinToString(" · ")
                ?.ifEmpty { argumentsJson.take(MAX_RAW_CHARS) }
                ?: argumentsJson.take(MAX_RAW_CHARS)
        }
    }
}

/** User-facing plugin name for a tool; MCP tools render as `MCP: <slug> · <tool>`, unknown tools keep their raw name. */
internal fun formatToolDisplayName(name: String): String = when (name) {
    BraveSearchPlugin.TOOL_NAME -> "Brave Web Search"
    HttpRequestPlugin.TOOL_NAME -> "HTTP Request"
    MemoryToolsPlugin.SEARCH_TOOL_NAME, MemoryToolsPlugin.READ_TOOL_NAME -> "Conversation Memory"
    else -> {
        val parsedMcp = McpToolNaming.parseExposedName(name)
        if (parsedMcp != null) "MCP: ${parsedMcp.serverSlug} · ${parsedMcp.toolName}" else name
    }
}

/*
 * Tool-confirmation status lines (pipeline status + foreground notification) used while the
 * pipeline is suspended in AwaitingToolConfirmation and right after the user has answered.
 * HTTP writes show method/host; a conversation read is described in words; MCP tools show
 * `<tool> on <server>` without exposing arguments or secrets.
 */

/** Text shown while the user is asked to approve [request], e.g. `Approval needed: POST api.example.com`. */
internal fun formatConfirmationPrompt(request: ToolConfirmationRequest): String =
    when (request.kind) {
        ToolConfirmationKind.HTTP_WRITE -> "Approval needed: ${request.method} ${request.host}"
        ToolConfirmationKind.CONVERSATION_READ -> "Approval needed: read a past conversation"
        ToolConfirmationKind.MCP_TOOL -> "Approval needed: ${mcpConfirmationLabel(request)}"
    }

/**
 * `PipelineState.UsingTool` summary once the user answered [request] with [decision]: the tool
 * call is still finishing.
 *
 * - A conversation read is only read after an explicit [ToolConfirmationDecision.ALLOW_ONCE];
 *   every other decision is reported as skipped, matching [MemoryToolsPlugin]'s fail-closed rule.
 * - An MCP tool call proceeds on [ToolConfirmationDecision.ALLOW_ONCE],
 *   [ToolConfirmationDecision.ALWAYS_ALLOW_TOOL], or [ToolConfirmationDecision.ALWAYS_ALLOW_SERVER],
 *   and is reported as skipped on every other decision.
 */
internal fun formatConfirmationOutcome(
    request: ToolConfirmationRequest,
    decision: ToolConfirmationDecision
): String = when (request.kind) {
    ToolConfirmationKind.HTTP_WRITE -> "HTTP ${request.method} ${request.host}…"
    ToolConfirmationKind.CONVERSATION_READ -> {
        if (decision == ToolConfirmationDecision.ALLOW_ONCE) "Reading past conversation…" else "Skipping conversation read…"
    }
    ToolConfirmationKind.MCP_TOOL -> {
        val label = mcpConfirmationLabel(request)
        when (decision) {
            ToolConfirmationDecision.ALLOW_ONCE,
            ToolConfirmationDecision.ALWAYS_ALLOW_TOOL,
            ToolConfirmationDecision.ALWAYS_ALLOW_SERVER -> "Calling $label…"
            ToolConfirmationDecision.DENY,
            ToolConfirmationDecision.ALWAYS_ALLOW_HOST,
            ToolConfirmationDecision.ALWAYS_ALLOW_ALL -> "Skipping $label…"
        }
    }
}

private fun mcpConfirmationLabel(request: ToolConfirmationRequest): String {
    val parsed = McpToolNaming.parseExposedName(request.toolName)
    val tool = request.mcpRawToolName?.trim()?.ifBlank { null } ?: parsed?.toolName
    val server = request.mcpServerName?.trim()?.ifBlank { null } ?: parsed?.serverSlug
    return when {
        tool != null && server != null -> "$tool on $server"
        tool != null -> tool
        server != null -> server
        else -> request.toolName.ifBlank { "MCP tool" }
    }
}

private const val MAX_RAW_CHARS = 200
private val SCHEME_PREFIX = Regex("^[a-zA-Z][a-zA-Z0-9+.-]*://")
private val AUTHORITY = Regex("^[^/?#]*")

/** Host (without userinfo/port) of an absolute or scheme-less URL, or null when absent. */
internal fun hostOf(url: String): String? {
    val authority = AUTHORITY.find(url.trim().replace(SCHEME_PREFIX, ""))?.value
        ?.substringBefore('/')?.substringBefore('?')?.substringBefore('#')
        ?.takeIf { it.isNotBlank() }
        ?: return null
    return authority.substringAfterLast('@').substringBefore(':').ifBlank { null }
}

private fun parseArguments(argumentsJson: String): JSONObject? = try {
    JSONObject(argumentsJson)
} catch (_: JSONException) {
    null
}

/** `optString` renders JSON `null` as the literal "null"; treat that (and blanks) as absent. */
private fun JSONObject.queryString(key: String): String? =
    if (isNull(key)) null else optString(key).trim().ifBlank { null }
