package com.slothspeak.mcp

import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import org.json.JSONTokener
import java.io.IOException

/** Raised when an MCP server returns malformed JSON-RPC or SSE frames. */
class McpProtocolException(message: String, cause: Throwable? = null) : IOException(message, cause)

/**
 * Pure JSON-RPC 2.0 builders and MCP response parsers (`initialize`, `tools/list`, `tools/call`,
 * and `text/event-stream` SSE frame extraction).
 */
object McpJsonRpc {

    const val JSONRPC_VERSION = "2.0"
    const val DEFAULT_PROTOCOL_VERSION = "2025-06-18"
    const val CLIENT_NAME = "SlothSpeak"
    const val CLIENT_VERSION = "1.0"
    const val MAX_TOOL_DESCRIPTION_CHARS = 1_000

    const val METHOD_INITIALIZE = "initialize"
    const val METHOD_NOTIFICATIONS_INITIALIZED = "notifications/initialized"
    const val METHOD_TOOLS_LIST = "tools/list"
    const val METHOD_TOOLS_CALL = "tools/call"

    private const val MAX_ERROR_DATA_CHARS = 500
    private const val UTF8_BOM = '\uFEFF'

    /** Parsed JSON-RPC 2.0 response matching an outbound request id. */
    sealed class JsonRpcResponse {
        data class Result(val id: Long, val result: JSONObject) : JsonRpcResponse()
        data class Error(
            val id: Long?,
            val code: Int,
            val message: String,
            val data: String? = null
        ) : JsonRpcResponse()
    }

    /** One page returned by `tools/list`. */
    data class ToolsListPage(
        val tools: List<McpToolDescriptor>,
        val nextCursor: String? = null
    )

    // --- Request builders ---

    fun buildInitializeRequest(
        id: Long,
        protocolVersion: String = DEFAULT_PROTOCOL_VERSION,
        clientName: String = CLIENT_NAME,
        clientVersion: String = CLIENT_VERSION
    ): String {
        val params = JSONObject()
            .put("protocolVersion", protocolVersion)
            .put("capabilities", JSONObject())
            .put(
                "clientInfo",
                JSONObject()
                    .put("name", clientName)
                    .put("version", clientVersion)
            )
        return JSONObject()
            .put("jsonrpc", JSONRPC_VERSION)
            .put("id", id)
            .put("method", METHOD_INITIALIZE)
            .put("params", params)
            .toString()
    }

    /** JSON-RPC 2.0 notification sent after `initialize`; intentionally omits `id`. */
    fun buildInitializedNotification(): String =
        JSONObject()
            .put("jsonrpc", JSONRPC_VERSION)
            .put("method", METHOD_NOTIFICATIONS_INITIALIZED)
            .toString()

    fun buildToolsListRequest(id: Long, cursor: String? = null): String {
        val params = JSONObject()
        if (!cursor.isNullOrEmpty()) {
            params.put("cursor", cursor)
        }
        return JSONObject()
            .put("jsonrpc", JSONRPC_VERSION)
            .put("id", id)
            .put("method", METHOD_TOOLS_LIST)
            .put("params", params)
            .toString()
    }

    fun buildToolsCallRequest(
        id: Long,
        toolName: String,
        arguments: JSONObject = JSONObject()
    ): String {
        val params = JSONObject()
            .put("name", toolName)
            .put("arguments", arguments)
        return JSONObject()
            .put("jsonrpc", JSONRPC_VERSION)
            .put("id", id)
            .put("method", METHOD_TOOLS_CALL)
            .put("params", params)
            .toString()
    }

    /**
     * Parses a raw tool arguments string into a [JSONObject]. Blank strings become `{}`.
     * @throws IllegalArgumentException if [argumentsJson] is not a JSON object.
     */
    fun parseArgumentsObject(argumentsJson: String): JSONObject {
        val trimmed = argumentsJson.trim()
        if (trimmed.isEmpty()) return JSONObject()
        return try {
            val tokener = JSONTokener(trimmed)
            val parsed = tokener.nextValue()
            if (parsed !is JSONObject || tokener.more()) {
                throw IllegalArgumentException(
                    "Invalid tool arguments: expected a single JSON object."
                )
            }
            parsed
        } catch (e: JSONException) {
            throw IllegalArgumentException(
                "Invalid tool arguments: expected a JSON object (${e.message}).",
                e
            )
        }
    }

    // --- Single JSON-RPC response parsing ---

    /**
     * Parses a single JSON-RPC 2.0 response payload and validates that its `id` matches [expectedId]
     * (or is `null` for a JSON-RPC error response).
     *
     * @throws McpProtocolException if the payload is not valid JSON-RPC or the id does not match.
     */
    fun parseJsonRpcResponse(jsonText: String, expectedId: Long): JsonRpcResponse {
        val cleaned = jsonText.trimStart(UTF8_BOM).trim()
        if (cleaned.isEmpty()) {
            throw McpProtocolException("Empty JSON-RPC response from MCP server.")
        }
        val obj = try {
            JSONObject(cleaned)
        } catch (e: JSONException) {
            throw McpProtocolException("Invalid JSON in MCP server response: ${e.message}", e)
        }
        return parseJsonRpcObject(obj, expectedId)
    }

    private fun parseJsonRpcObject(obj: JSONObject, expectedId: Long): JsonRpcResponse {
        val hasId = obj.has("id") && !obj.isNull("id")
        val actualId = if (hasId) extractLongId(obj.opt("id")) else null

        if (obj.has("error") && !obj.isNull("error")) {
            val errorObj = obj.optJSONObject("error")
                ?: throw McpProtocolException("Malformed JSON-RPC 'error' field (expected object).")
            if (hasId && actualId != expectedId) {
                throw McpProtocolException(
                    "JSON-RPC error response id mismatch: expected $expectedId, got ${obj.opt("id")}."
                )
            }
            return parseErrorObject(errorObj, actualId)
        }

        if (!hasId || actualId != expectedId) {
            throw McpProtocolException(
                "JSON-RPC response id mismatch: expected $expectedId, got ${if (hasId) obj.opt("id") else "null"}."
            )
        }

        val resultObj = obj.optJSONObject("result")
            ?: throw McpProtocolException("JSON-RPC response missing 'result' object.")
        return JsonRpcResponse.Result(expectedId, resultObj)
    }

    private fun parseErrorObject(errorObj: JSONObject, id: Long?): JsonRpcResponse.Error {
        val code = errorObj.optInt("code", 0)
        val message = errorObj.optStringOrNull("message")?.trim()
            ?.ifBlank { null }
            ?: "JSON-RPC error $code"
        val data = if (errorObj.has("data") && !errorObj.isNull("data")) {
            errorObj.opt("data")?.toString()?.takeIf { it.isNotBlank() }
        } else {
            null
        }
        return JsonRpcResponse.Error(id = id, code = code, message = message, data = data)
    }

    fun formatJsonRpcError(error: JsonRpcResponse.Error): String = buildString {
        append("MCP error (").append(error.code).append("): ").append(error.message)
        val extra = error.data?.trim()?.takeIf { it.isNotEmpty() }
        if (extra != null) {
            val clipped = if (extra.length > MAX_ERROR_DATA_CHARS) {
                extra.take(MAX_ERROR_DATA_CHARS) + "…"
            } else {
                extra
            }
            append(" [").append(clipped).append(']')
        }
    }

    // --- SSE (`text/event-stream`) streaming & batch parser ---

    /**
     * Parses a complete `text/event-stream` body and extracts the JSON-RPC response matching
     * [expectedId]. Comments, pings, server notifications, and responses for unrelated ids are
     * ignored.
     *
     * @throws McpProtocolException if the stream ends without a matching JSON-RPC response.
     */
    fun parseSseResponse(sseBody: String, expectedId: Long): JsonRpcResponse {
        val parser = SseJsonRpcParser(expectedId)
        val normalized = sseBody.replace("\r\n", "\n").replace('\r', '\n')
        for (line in normalized.split('\n')) {
            parser.feedLine(line)?.let { return it }
        }
        return parser.finish()
    }

    /**
     * Incremental line-by-line SSE parser that returns as soon as the JSON-RPC response matching
     * [expectedId] is complete, allowing HTTP clients to stop reading keep-alive SSE streams
     * without waiting for server EOF.
     */
    class SseJsonRpcParser(private val expectedId: Long) {
        private val dataLines = mutableListOf<String>()
        private var eventType: String = ""
        private var firstLine: Boolean = true
        private var fallbackNullIdError: JsonRpcResponse.Error? = null

        /**
         * Feeds one line (without trailing `\r` or `\n`) into the parser.
         * Returns the matching [JsonRpcResponse] as soon as a complete matching event is dispatched,
         * or `null` if more lines are needed.
         */
        fun feedLine(rawLine: String): JsonRpcResponse? {
            val line = if (firstLine) {
                firstLine = false
                rawLine.removePrefix(UTF8_BOM.toString())
            } else {
                rawLine
            }

            if (line.isEmpty()) {
                return dispatchEvent()
            }

            // SSE comment line (e.g. `: ping` or `: keepalive`).
            if (line.startsWith(':')) {
                return null
            }

            val colonIndex = line.indexOf(':')
            val field: String
            val value: String
            if (colonIndex == -1) {
                field = line
                value = ""
            } else {
                field = line.substring(0, colonIndex)
                val afterColon = line.substring(colonIndex + 1)
                // Per WHATWG SSE spec, strip at most a single leading U+0020 space.
                value = if (afterColon.startsWith(' ')) afterColon.substring(1) else afterColon
            }

            when (field) {
                "data" -> dataLines.add(value)
                "event" -> eventType = value
                // Ignore `id`, `retry`, and unknown SSE fields.
            }
            return null
        }

        /**
         * Finalizes parsing at EOF, flushing any trailing event lacking a final blank line.
         * @throws McpProtocolException if no matching JSON-RPC response was seen.
         */
        fun finish(): JsonRpcResponse {
            dispatchEvent()?.let { return it }
            fallbackNullIdError?.let { return it }
            throw McpProtocolException(
                "SSE stream ended without a JSON-RPC response matching id $expectedId."
            )
        }

        private fun dispatchEvent(): JsonRpcResponse? {
            if (dataLines.isEmpty()) {
                eventType = ""
                return null
            }
            val currentEventType = eventType
            val payload = dataLines.joinToString("\n").trim()
            dataLines.clear()
            eventType = ""

            if (payload.isEmpty()) return null
            // Only standard unnamed events or explicit `event: message` carry JSON-RPC messages.
            if (currentEventType.isNotEmpty() && currentEventType != "message") return null

            val obj = try {
                JSONObject(payload)
            } catch (_: JSONException) {
                // Non-JSON keepalive / ping data frame — skip.
                return null
            }

            // Ignore server-initiated notifications and server-to-client requests (e.g. `ping`),
            // which always carry a `method` field even if they also carry an `id`.
            if (obj.has("method") && !obj.isNull("method")) {
                return null
            }

            val hasId = obj.has("id") && !obj.isNull("id")
            val actualId = if (hasId) extractLongId(obj.opt("id")) else null

            if (!hasId) {
                // Capture JSON-RPC error with `id: null` as a fallback if no exact id arrives.
                if (obj.has("error") && !obj.isNull("error")) {
                    obj.optJSONObject("error")?.let { errObj ->
                        fallbackNullIdError = parseErrorObject(errObj, id = null)
                    }
                }
                return null
            }

            if (actualId != expectedId) {
                // Response for an unrelated request id — skip.
                return null
            }

            return parseJsonRpcObject(obj, expectedId)
        }
    }

    // --- MCP result parsers ---

    fun parseInitializeResult(result: JSONObject): McpServerInfo {
        val protocolVersion = result.optStringOrNull("protocolVersion")?.trim().orEmpty()
        val serverInfoObj = result.optJSONObject("serverInfo")
        val name = serverInfoObj?.optStringOrNull("name")?.trim().orEmpty()
        val version = serverInfoObj?.optStringOrNull("version")?.trim().orEmpty()
        return McpServerInfo(
            name = name,
            version = version,
            protocolVersion = protocolVersion
        )
    }

    fun parseToolsListResult(result: JSONObject): ToolsListPage {
        val toolsArray = result.optJSONArray("tools")
        val tools = mutableListOf<McpToolDescriptor>()
        if (toolsArray != null) {
            for (i in 0 until toolsArray.length()) {
                val item = toolsArray.optJSONObject(i) ?: continue
                val name = item.optStringOrNull("name")?.trim().orEmpty()
                if (name.isEmpty()) continue

                val rawDescription = item.optStringOrNull("description")?.trim().orEmpty()
                val description = truncateDescription(rawDescription, MAX_TOOL_DESCRIPTION_CHARS)

                val inputSchemaJson = when (val rawSchema = item.opt("inputSchema")) {
                    is JSONObject -> normalizeInputSchema(rawSchema)
                    is String -> normalizeInputSchemaJson(rawSchema)
                    else -> normalizeInputSchema(null)
                }

                val annotations = parseToolAnnotations(item.optJSONObject("annotations"))

                tools.add(
                    McpToolDescriptor(
                        name = name,
                        description = description,
                        inputSchemaJson = inputSchemaJson,
                        annotations = annotations
                    )
                )
            }
        }
        val nextCursor = result.optStringOrNull("nextCursor")?.takeIf { it.isNotEmpty() }
        return ToolsListPage(tools = tools, nextCursor = nextCursor)
    }

    /**
     * Normalizes an MCP `inputSchema` JSON object into an OpenAI-compatible object schema:
     * - guarantees `"type": "object"`
     * - guarantees `"properties": {...}` is a JSON object
     * - strips top-level `"$schema"` so strict gateways never reject it with HTTP 400
     * - preserves all other schema keywords (`required`, `additionalProperties`, `$defs`, etc.)
     */
    fun normalizeInputSchema(schema: JSONObject?): String {
        if (schema == null) return McpToolDescriptor.DEFAULT_INPUT_SCHEMA_JSON
        val normalized = JSONObject()
        normalized.put("type", "object")
        val keys = schema.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            if (key == "\$schema" || key == "type") continue
            normalized.put(key, schema.opt(key))
        }
        if (normalized.optJSONObject("properties") == null) {
            normalized.put("properties", JSONObject())
        }
        return normalized.toString()
    }

    /** Convenience overload accepting a raw JSON schema string; falls back safely on bad JSON. */
    fun normalizeInputSchemaJson(schemaJson: String?): String {
        if (schemaJson.isNullOrBlank()) return McpToolDescriptor.DEFAULT_INPUT_SCHEMA_JSON
        val parsed = try {
            JSONObject(schemaJson)
        } catch (_: JSONException) {
            return McpToolDescriptor.DEFAULT_INPUT_SCHEMA_JSON
        }
        return normalizeInputSchema(parsed)
    }

    /** Caps a tool description cleanly at [maxChars] without splitting UTF-16 surrogate pairs. */
    fun truncateDescription(raw: String, maxChars: Int = MAX_TOOL_DESCRIPTION_CHARS): String {
        if (raw.length <= maxChars) return raw
        if (maxChars <= 0) return ""
        if (maxChars == 1) return "…"
        var cut = maxChars - 1
        if (cut > 0 && Character.isHighSurrogate(raw[cut - 1])) {
            cut--
        }
        val prefix = raw.substring(0, cut).trimEnd()
        return "$prefix…"
    }

    /**
     * Converts an MCP `tools/call` result into a model-ready [McpCallOutcome]:
     * - formats `text`, `resource`, `resource_link`, `image`, `audio`, and unknown content blocks
     *   without ever dumping raw base64 blobs into text content
     * - extracts non-blank `image` block payloads into [McpCallOutcome.images] for app-private
     *   media storage
     * - appends formatted `structuredContent` JSON (MCP 2025-06-18) when present and not already
     *   duplicated by a text block
     * - preserves the MCP `isError` flag
     */
    fun parseToolsCallResult(result: JSONObject): McpCallOutcome {
        val isError = result.optBoolean("isError", false)
        val parts = mutableListOf<String>()
        val textBlocks = mutableListOf<String>()
        val images = mutableListOf<McpImagePayload>()

        val contentArray = result.optJSONArray("content")
        if (contentArray != null) {
            for (i in 0 until contentArray.length()) {
                val block = contentArray.optJSONObject(i) ?: continue
                val blockType = block.optStringOrNull("type")?.trim()?.lowercase().orEmpty()
                if (blockType == "image") {
                    val rawData = block.optStringOrNull("data")?.trim()
                    if (!rawData.isNullOrBlank()) {
                        val mimeType = block.optStringOrNull("mimeType")?.trim()?.ifBlank { null }
                        images.add(McpImagePayload(base64Data = rawData, mimeType = mimeType))
                    }
                }
                val formatted = formatContentBlock(block) ?: continue
                parts.add(formatted)
                if (blockType == "text") {
                    textBlocks.add(formatted)
                }
            }
        }

        val structured = if (result.has("structuredContent") && !result.isNull("structuredContent")) {
            result.opt("structuredContent")
        } else {
            null
        }
        if (structured != null) {
            val structuredPretty = formatStructuredValue(structured, indentSpaces = 2)
            val structuredCompact = formatStructuredValue(structured, indentSpaces = null)
            val alreadyRepresented = textBlocks.any { text ->
                isEquivalentToStructured(text, structured, structuredPretty, structuredCompact)
            }
            if (!alreadyRepresented) {
                parts.add(structuredPretty)
            }
        }

        val joined = parts.joinToString("\n\n")
        val content = if (joined.isEmpty() && isError) {
            "MCP tool returned an error with no details."
        } else {
            joined
        }
        return McpCallOutcome(content = content, isError = isError, images = images)
    }

    // --- Internal helpers ---

    private fun parseToolAnnotations(obj: JSONObject?): McpToolAnnotations? {
        if (obj == null) return null
        val title = obj.optStringOrNull("title")
        val readOnlyHint = obj.optBooleanOrNull("readOnlyHint")
        val destructiveHint = obj.optBooleanOrNull("destructiveHint")
        val idempotentHint = obj.optBooleanOrNull("idempotentHint")
        val openWorldHint = obj.optBooleanOrNull("openWorldHint")
        if (title == null && readOnlyHint == null && destructiveHint == null &&
            idempotentHint == null && openWorldHint == null
        ) {
            return null
        }
        return McpToolAnnotations(
            title = title,
            readOnlyHint = readOnlyHint,
            destructiveHint = destructiveHint,
            idempotentHint = idempotentHint,
            openWorldHint = openWorldHint
        )
    }

    private fun formatContentBlock(block: JSONObject): String? {
        val type = block.optStringOrNull("type")?.trim()?.lowercase().orEmpty()
        return when (type) {
            "text" -> block.optStringOrNull("text")?.takeIf { it.isNotEmpty() }
            "image" -> formatMediaPlaceholder("image", block.optStringOrNull("mimeType"))
            "audio" -> formatMediaPlaceholder("audio", block.optStringOrNull("mimeType"))
            "resource" -> formatEmbeddedResource(block.optJSONObject("resource"))
            "resource_link" -> formatResourceLink(block)
            else -> {
                val hasBinaryPayload = (block.has("data") && !block.isNull("data")) ||
                    (block.has("blob") && !block.isNull("blob"))
                if (hasBinaryPayload) {
                    formatMediaPlaceholder(type.ifEmpty { "binary" }, block.optStringOrNull("mimeType"))
                } else {
                    block.optStringOrNull("text")?.takeIf { it.isNotEmpty() }
                        ?: "[unsupported content: ${type.ifEmpty { "unknown" }}]"
                }
            }
        }
    }

    private fun formatMediaPlaceholder(kind: String, mimeType: String?): String {
        val mime = mimeType?.trim()?.ifBlank { null }
        return if (mime != null) "[$kind content: $mime]" else "[$kind content]"
    }

    private fun formatEmbeddedResource(resource: JSONObject?): String {
        if (resource == null) return "[embedded resource]"
        val uri = resource.optStringOrNull("uri")?.trim()?.ifBlank { null }
        val mime = resource.optStringOrNull("mimeType")?.trim()?.ifBlank { null }
        val text = resource.optStringOrNull("text")
        val hasBlob = resource.has("blob") && !resource.isNull("blob") &&
            resource.optString("blob").isNotEmpty()

        return when {
            !text.isNullOrEmpty() -> if (uri != null) "[resource: $uri]\n$text" else text
            hasBlob -> {
                val detail = listOfNotNull(
                    uri,
                    mime?.let { if (uri != null) "($it)" else it }
                ).joinToString(" ")
                if (detail.isNotEmpty()) "[binary resource: $detail]" else "[binary resource]"
            }
            text != null -> if (uri != null) "[resource: $uri]\n$text" else text
            uri != null -> {
                if (mime != null) "[resource: $uri ($mime)]" else "[resource: $uri]"
            }
            else -> "[embedded resource]"
        }
    }

    private fun formatResourceLink(block: JSONObject): String {
        val uri = block.optStringOrNull("uri")?.trim()?.ifBlank { null }
        val label = block.optStringOrNull("title")?.trim()?.ifBlank { null }
            ?: block.optStringOrNull("name")?.trim()?.ifBlank { null }
        val description = block.optStringOrNull("description")?.trim()?.ifBlank { null }
        val header = when {
            label != null && uri != null -> "[resource link: $label ($uri)]"
            uri != null -> "[resource link: $uri]"
            label != null -> "[resource link: $label]"
            else -> "[resource link]"
        }
        return if (description != null) "$header\n$description" else header
    }

    private fun formatStructuredValue(value: Any, indentSpaces: Int?): String = when (value) {
        is JSONObject -> if (indentSpaces != null) value.toString(indentSpaces) else value.toString()
        is JSONArray -> if (indentSpaces != null) value.toString(indentSpaces) else value.toString()
        else -> value.toString()
    }

    private fun isEquivalentToStructured(
        text: String,
        structured: Any,
        structuredPretty: String,
        structuredCompact: String
    ): Boolean {
        val trimmed = text.trim()
        if (trimmed == structuredCompact || trimmed == structuredPretty) return true
        if (structured !is JSONObject && structured !is JSONArray) return false
        val parsed = try {
            val tokener = JSONTokener(trimmed)
            val parsedValue = tokener.nextValue()
            if (tokener.more()) return false
            parsedValue
        } catch (_: JSONException) {
            return false
        }
        return jsonValuesEqual(parsed, structured)
    }

    private fun jsonValuesEqual(a: Any?, b: Any?): Boolean {
        val na = if (a === JSONObject.NULL) null else a
        val nb = if (b === JSONObject.NULL) null else b
        if (na == null || nb == null) return na == null && nb == null
        return when {
            na is JSONObject && nb is JSONObject -> {
                if (na.length() != nb.length()) return false
                val keys = na.keys()
                while (keys.hasNext()) {
                    val key = keys.next()
                    if (!nb.has(key)) return false
                    if (!jsonValuesEqual(na.opt(key), nb.opt(key))) return false
                }
                true
            }
            na is JSONArray && nb is JSONArray -> {
                if (na.length() != nb.length()) return false
                for (i in 0 until na.length()) {
                    if (!jsonValuesEqual(na.opt(i), nb.opt(i))) return false
                }
                true
            }
            na is Number && nb is Number -> na.toDouble() == nb.toDouble()
            else -> na == nb
        }
    }

    private fun extractLongId(raw: Any?): Long? = when (raw) {
        is Int -> raw.toLong()
        is Long -> raw
        is Short -> raw.toLong()
        is Byte -> raw.toLong()
        is Double -> raw.toLong().takeIf { it.toDouble() == raw }
        is Float -> raw.toLong().takeIf { it.toFloat() == raw }
        else -> null
    }

    private fun JSONObject.optStringOrNull(key: String): String? =
        if (!has(key) || isNull(key)) null else opt(key) as? String

    private fun JSONObject.optBooleanOrNull(key: String): Boolean? =
        if (!has(key) || isNull(key)) null else opt(key) as? Boolean
}
