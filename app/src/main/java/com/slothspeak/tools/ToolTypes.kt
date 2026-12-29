package com.slothspeak.tools

import com.squareup.moshi.JsonClass
import com.squareup.moshi.JsonDataException
import com.squareup.moshi.Moshi
import com.squareup.moshi.Types
import java.io.IOException

/**
 * MCP-aligned tool definition.
 *
 * [inputSchemaJson] must be a valid JSON Schema *object* string. It maps 1:1 to MCP
 * `inputSchema` and is forwarded verbatim as the OpenAI `tools[].function.parameters`
 * field (parsed into a generic map before serialisation, see
 * [com.slothspeak.api.OpenAiCompatibleClient]).
 */
data class ToolDefinition(
    val name: String,
    val description: String,
    val inputSchemaJson: String
)

/** A tool invocation requested by the model. [argumentsJson] is the raw JSON arguments string. */
data class ToolCall(
    val id: String,
    val name: String,
    val argumentsJson: String
)

/** Base64-encoded image returned alongside a [ToolResult] (e.g. from an MCP tool). */
data class ToolImagePayload(
    val base64Data: String,
    val mimeType: String?
)

/** Outcome of a tool invocation; fed back to the model as a `role=tool` message. */
data class ToolResult(
    val toolCallId: String,
    val name: String,
    val content: String,
    val isError: Boolean = false,
    val images: List<ToolImagePayload> = emptyList()
)

/**
 * Diagnostic record of one tool invocation. Serializable to/from JSON via Moshi codegen
 * so the trace can be persisted (e.g. as a Room column) and restored for display.
 */
@JsonClass(generateAdapter = true)
data class ToolTraceEntry(
    val name: String,
    val argumentsJson: String,
    val resultPreview: String,
    val isError: Boolean,
    val durationMs: Long
) {
    companion object {
        private val moshi by lazy { Moshi.Builder().build() }
        private val listType = Types.newParameterizedType(List::class.java, ToolTraceEntry::class.java)

        /** Serialises a trace list to a compact JSON array string. */
        fun toJson(entries: List<ToolTraceEntry>): String =
            moshi.adapter<List<ToolTraceEntry>>(listType).toJson(entries)

        /**
         * Restores a trace list persisted with [toJson].
         * Null/blank or malformed input (bad JSON, wrong types, missing fields) yields an
         * empty list — trace data is diagnostic and must never crash the caller.
         */
        fun fromJson(json: String?): List<ToolTraceEntry> {
            if (json.isNullOrBlank()) return emptyList()
            return try {
                moshi.adapter<List<ToolTraceEntry>>(listType).fromJson(json) ?: emptyList()
            } catch (_: JsonDataException) {
                emptyList()
            } catch (_: IOException) {
                emptyList()
            }
        }
    }
}

/**
 * Description of an action a plugin is about to perform, surfaced to the user before anything
 * sensitive happens.
 *
 * [kind] decides how the dialog frames it: [ToolConfirmationKind.HTTP_WRITE] keeps the existing
 * method/URL/headers/body preview, [ToolConfirmationKind.CONVERSATION_READ] asks for permission
 * to expose a full past conversation to the model, and [ToolConfirmationKind.MCP_TOOL] asks for
 * permission before invoking an external MCP server tool.
 */
data class ToolConfirmationRequest(
    val toolName: String,
    val method: String = "",
    val url: String = "",
    val host: String = "",
    val headers: Map<String, String> = emptyMap(),
    val bodyPreview: String? = null,
    val kind: ToolConfirmationKind = ToolConfirmationKind.HTTP_WRITE,
    /** Dialog title for non-HTTP requests. */
    val title: String? = null,
    /** Human-readable explanation for non-HTTP requests. */
    val message: String? = null,
    /** Label/value rows shown for non-HTTP requests. */
    val details: List<Pair<String, String>> = emptyList(),
    /** Display name of the backing MCP server when [kind] is [ToolConfirmationKind.MCP_TOOL]. */
    val mcpServerName: String? = null,
    /** Raw (un-namespaced) MCP tool name when [kind] is [ToolConfirmationKind.MCP_TOOL]. */
    val mcpRawToolName: String? = null,
    /** Optional MCP `readOnlyHint` annotation when [kind] is [ToolConfirmationKind.MCP_TOOL]. */
    val mcpReadOnlyHint: Boolean? = null,
    /** Optional MCP `destructiveHint` annotation when [kind] is [ToolConfirmationKind.MCP_TOOL]. */
    val mcpDestructiveHint: Boolean? = null
)

/** Which confirmation flow a [ToolConfirmationRequest] belongs to. */
enum class ToolConfirmationKind { HTTP_WRITE, CONVERSATION_READ, MCP_TOOL }

enum class ToolConfirmationDecision {
    ALLOW_ONCE,
    ALWAYS_ALLOW_HOST,
    ALWAYS_ALLOW_ALL,
    ALWAYS_ALLOW_TOOL,
    ALWAYS_ALLOW_SERVER,
    DENY
}

/** Implemented by the UI/service layer to ask the user to approve a sensitive tool call. */
fun interface ToolConfirmationHandler {
    suspend fun requestConfirmation(request: ToolConfirmationRequest): ToolConfirmationDecision
}
