package com.slothspeak.harness

import com.slothspeak.data.db.entities.QAPair
import com.slothspeak.mcp.McpToolNaming
import com.slothspeak.tools.ToolTraceEntry
import com.slothspeak.tools.formatToolArguments
import com.slothspeak.tools.hostOf
import com.slothspeak.tools.plugins.BraveSearchPlugin
import com.slothspeak.tools.plugins.HttpRequestPlugin
import com.slothspeak.tools.plugins.MemoryToolsPlugin
import com.squareup.moshi.JsonClass
import com.squareup.moshi.JsonDataException
import com.squareup.moshi.Moshi
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONException
import org.json.JSONObject
import java.io.IOException

enum class ToolBlockKind { MCP, HTTP, WEB_SEARCH, MEMORY, OTHER }

enum class ToolBlockStatus { PREPARING, RUNNING, AWAITING_APPROVAL, SUCCESS, ERROR, CANCELLED }

enum class SteerStatus { QUEUED, APPLIED, CANCELLED }

enum class MediaKind { REMOTE_IMAGE, LOCAL_FILE_IMAGE }

@JsonClass(generateAdapter = true)
data class HttpCallDetails(
    val method: String,
    val url: String,
    val statusCode: Int? = null,
    val contentType: String? = null,
    val responseSizeBytes: Long? = null,
    val sanitizedHeaders: Map<String, String> = emptyMap(),
    val requestBodyPreview: String? = null,
    val responseBodyPreview: String? = null
)

@JsonClass(generateAdapter = true)
data class McpCallDetails(
    val serverName: String,
    val serverSlug: String,
    val rawToolName: String,
    val readOnlyHint: Boolean? = null,
    val destructiveHint: Boolean? = null
)

@JsonClass(generateAdapter = true)
data class SourceItem(
    val title: String,
    val url: String,
    val domain: String,
    val snippet: String? = null,
    val age: String? = null,
    val thumbnailUrl: String? = null
)

data class MediaAttachment(
    val id: String,
    val kind: MediaKind,
    val uri: String,
    val altText: String? = null,
    val sourceToolCallId: String? = null
)

sealed class TurnBlock {
    abstract val id: String

    data class Thinking(
        override val id: String,
        val text: String,
        val durationMs: Long = 0L,
        val isStreaming: Boolean = false
    ) : TurnBlock()

    data class ToolCall(
        override val id: String,
        val callId: String,
        val toolName: String,
        val kind: ToolBlockKind,
        val displayTitle: String,
        val subtitle: String? = null,
        val argumentsJson: String,
        val status: ToolBlockStatus,
        val durationMs: Long = 0L,
        val resultPreview: String = "",
        val httpDetails: HttpCallDetails? = null,
        val mcpDetails: McpCallDetails? = null,
        val isError: Boolean = false
    ) : TurnBlock()

    data class Text(
        override val id: String,
        val markdown: String,
        val isStreaming: Boolean = false
    ) : TurnBlock()

    data class Steer(
        override val id: String,
        val text: String,
        val timestampMs: Long,
        val status: SteerStatus
    ) : TurnBlock()
}

/**
 * Chronological timeline of a single assistant turn (thinking, tool calls, streamed text,
 * mid-run user steers) plus extracted sources and media attachments.
 */
data class TurnTimeline(
    val blocks: List<TurnBlock> = emptyList(),
    val sources: List<SourceItem> = emptyList(),
    val media: List<MediaAttachment> = emptyList(),
    val wasStopped: Boolean = false
) {
    companion object {
        private val moshi by lazy { Moshi.Builder().build() }
        private val dtoAdapter by lazy { moshi.adapter(TurnTimelineDto::class.java) }

        /** Serialises [timeline] to compact JSON via Moshi codegen, stripping sensitive headers. */
        fun toJson(timeline: TurnTimeline): String =
            dtoAdapter.toJson(timeline.toDto())

        /**
         * Restores a persisted [TurnTimeline] from [json].
         *
         * Returns `null` for null, blank, or malformed JSON. Unknown future block types are
         * skipped gracefully, `isStreaming` always deserialises as `false`, and any sensitive
         * headers in [HttpCallDetails.sanitizedHeaders] are stripped defensively.
         */
        fun fromJson(json: String?): TurnTimeline? {
            if (json.isNullOrBlank()) return null
            val dto = try {
                dtoAdapter.fromJson(json)
            } catch (_: JsonDataException) {
                return null
            } catch (_: IOException) {
                return null
            } ?: return null
            return dto.toDomain()
        }

        /**
         * Adapts legacy `QAPair` columns (`reasoningText`, `toolCallsJson`, `answerText`) into
         * a chronological [TurnTimeline] for rows created before schema v8.
         */
        fun fromLegacy(
            reasoningText: String?,
            toolCallsJson: String?,
            answerText: String?
        ): TurnTimeline {
            val blocks = buildList {
                if (!reasoningText.isNullOrBlank()) {
                    add(
                        TurnBlock.Thinking(
                            id = "legacy-thinking",
                            text = reasoningText,
                            durationMs = 0L,
                            isStreaming = false
                        )
                    )
                }
                ToolTraceEntry.fromJson(toolCallsJson).forEachIndexed { index, entry ->
                    add(entry.toTimelineBlock(index))
                }
                if (!answerText.isNullOrBlank()) {
                    add(
                        TurnBlock.Text(
                            id = "legacy-text",
                            markdown = answerText,
                            isStreaming = false
                        )
                    )
                }
            }
            return TurnTimeline(blocks = blocks)
        }

        /** Returns the persisted timeline for [qaPair], falling back to [fromLegacy]. */
        fun fromQAPair(qaPair: QAPair): TurnTimeline =
            fromJson(qaPair.timelineJson)
                ?: fromLegacy(qaPair.reasoningText, qaPair.toolCallsJson, qaPair.answerText)
    }
}

/** Returns the persisted [TurnTimeline] for this [QAPair], or adapts its legacy columns. */
fun QAPair.resolvedTimeline(): TurnTimeline = TurnTimeline.fromQAPair(this)

// ============================================================
// Header sanitization & tool metadata helpers
// ============================================================

private val SENSITIVE_HEADER_NAMES = setOf(
    "authorization",
    "proxy-authorization",
    "x-api-key",
    "api-key",
    "cookie",
    "set-cookie"
)

private val SENSITIVE_HEADER_FRAGMENTS = listOf(
    "auth",
    "token",
    "secret",
    "key",
    "cookie",
    "credential",
    "password"
)

/**
 * Strips headers whose name matches a known sensitive auth header or whose lowercase name
 * contains `auth`, `token`, `secret`, `key`, `cookie`, `credential`, or `password`.
 */
fun sanitizeHeaders(headers: Map<String, String>): Map<String, String> {
    if (headers.isEmpty()) return emptyMap()
    val sanitized = LinkedHashMap<String, String>(headers.size)
    for ((name, value) in headers) {
        val lower = name.trim().lowercase()
        if (lower.isEmpty()) continue
        val isSensitive = lower in SENSITIVE_HEADER_NAMES ||
            SENSITIVE_HEADER_FRAGMENTS.any { lower.contains(it) }
        if (!isSensitive) {
            sanitized[name] = value
        }
    }
    return sanitized
}

/** Classifies a tool name into its timeline category. */
fun classifyToolKind(toolName: String): ToolBlockKind = when {
    toolName.startsWith(McpToolNaming.PREFIX) -> ToolBlockKind.MCP
    toolName == HttpRequestPlugin.TOOL_NAME -> ToolBlockKind.HTTP
    toolName == BraveSearchPlugin.TOOL_NAME -> ToolBlockKind.WEB_SEARCH
    toolName == MemoryToolsPlugin.SEARCH_TOOL_NAME ||
        toolName == MemoryToolsPlugin.READ_TOOL_NAME -> ToolBlockKind.MEMORY
    else -> ToolBlockKind.OTHER
}

/**
 * Builds [McpCallDetails] for an MCP tool call, falling back to parsing `mcp__<slug>__<tool>`
 * when full server metadata is unavailable. Returns `null` for non-MCP tools lacking metadata.
 */
fun deriveMcpCallDetails(
    toolName: String,
    serverName: String? = null,
    rawToolName: String? = null,
    readOnlyHint: Boolean? = null,
    destructiveHint: Boolean? = null
): McpCallDetails? {
    val parsed = McpToolNaming.parseExposedName(toolName) ?: parseLooseMcpName(toolName)
    if (parsed == null && serverName.isNullOrBlank() && rawToolName.isNullOrBlank()) {
        return null
    }
    val slug = parsed?.serverSlug.orEmpty()
    val resolvedRawTool = rawToolName?.trim()?.ifBlank { null }
        ?: parsed?.toolName
        ?: toolName
    val resolvedServerName = serverName?.trim()?.ifBlank { null }
        ?: slug.ifBlank { null }
        ?: "MCP"
    return McpCallDetails(
        serverName = resolvedServerName,
        serverSlug = slug,
        rawToolName = resolvedRawTool,
        readOnlyHint = readOnlyHint,
        destructiveHint = destructiveHint
    )
}

/**
 * Extracts best-effort [HttpCallDetails] (method, url, sanitized headers, optional request body
 * preview) from `http_request` [argumentsJson]. Returns `null` when arguments are malformed or
 * contain neither a method nor a url.
 */
fun deriveHttpCallDetails(
    argumentsJson: String,
    statusCode: Int? = null,
    contentType: String? = null,
    responseSizeBytes: Long? = null,
    responseBodyPreview: String? = null
): HttpCallDetails? {
    val args = parseJsonObject(argumentsJson) ?: return null
    val rawMethod = args.optStringOrNull("method")?.uppercase()?.ifBlank { null }
    val rawUrl = args.optStringOrNull("url")?.trim().orEmpty()
    if (rawMethod == null && rawUrl.isBlank()) return null

    val headersObj = args.optJSONObject("headers")
    val rawHeaders = if (headersObj != null) {
        buildMap {
            val keys = headersObj.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                if (!headersObj.isNull(key)) {
                    put(key.trim(), headersObj.optString(key).trim())
                }
            }
        }
    } else {
        emptyMap()
    }

    val requestBodyPreview = args.optStringOrNull("body")
        ?.takeIf { it.isNotEmpty() }
        ?.take(HttpRequestPlugin.MAX_BODY_PREVIEW_CHARS)

    return HttpCallDetails(
        method = rawMethod ?: "GET",
        url = rawUrl,
        statusCode = statusCode,
        contentType = contentType,
        responseSizeBytes = responseSizeBytes,
        sanitizedHeaders = sanitizeHeaders(rawHeaders),
        requestBodyPreview = requestBodyPreview,
        responseBodyPreview = responseBodyPreview
    )
}

/** Derives a concise, user-facing title for a tool call block. */
fun deriveToolDisplayTitle(
    toolName: String,
    argumentsJson: String = "",
    mcpDetails: McpCallDetails? = null,
    httpDetails: HttpCallDetails? = null
): String = when (classifyToolKind(toolName)) {
    ToolBlockKind.MCP -> {
        val resolved = mcpDetails ?: deriveMcpCallDetails(toolName)
        resolved?.rawToolName ?: toolName
    }
    ToolBlockKind.HTTP -> {
        val method = httpDetails?.method?.takeIf { it.isNotBlank() }
            ?: parseJsonObject(argumentsJson)?.optStringOrNull("method")?.uppercase()?.ifBlank { null }
        if (method != null) "HTTP $method" else "HTTP Request"
    }
    ToolBlockKind.WEB_SEARCH -> "Brave Web Search"
    ToolBlockKind.MEMORY -> when (toolName) {
        MemoryToolsPlugin.SEARCH_TOOL_NAME -> "Search Memory"
        MemoryToolsPlugin.READ_TOOL_NAME -> "Read Conversation"
        else -> "Conversation Memory"
    }
    ToolBlockKind.OTHER -> toolName.ifBlank { "Tool" }
}

/** Derives a short secondary line (query, host/path, server name, etc.) for a tool call block. */
fun deriveToolSubtitle(
    toolName: String,
    argumentsJson: String = "",
    mcpDetails: McpCallDetails? = null,
    httpDetails: HttpCallDetails? = null
): String? = when (classifyToolKind(toolName)) {
    ToolBlockKind.MCP -> {
        val resolved = mcpDetails ?: deriveMcpCallDetails(toolName)
        resolved?.serverName?.ifBlank { null }
    }
    ToolBlockKind.HTTP -> {
        val url = httpDetails?.url?.takeIf { it.isNotBlank() }
            ?: parseJsonObject(argumentsJson)?.optStringOrNull("url")?.trim().orEmpty()
        formatHttpTarget(url)
    }
    ToolBlockKind.WEB_SEARCH -> {
        parseJsonObject(argumentsJson)?.optStringOrNull("query")?.trim()?.ifBlank { null }
    }
    ToolBlockKind.MEMORY -> {
        val args = parseJsonObject(argumentsJson)
        when (toolName) {
            MemoryToolsPlugin.SEARCH_TOOL_NAME ->
                args?.optStringOrNull("query")?.trim()?.ifBlank { null }
            MemoryToolsPlugin.READ_TOOL_NAME -> {
                val convId = args?.takeIf { it.has("conversation_id") && !it.isNull("conversation_id") }
                    ?.optLong("conversation_id")
                    ?.takeIf { it > 0L }
                val query = args?.optStringOrNull("query")?.trim()?.ifBlank { null }
                listOfNotNull(
                    convId?.let { "Conversation #$it" },
                    query
                ).joinToString(" · ").ifBlank { null }
            }
            else -> null
        }
    }
    ToolBlockKind.OTHER -> {
        if (argumentsJson.isBlank()) null else formatToolArguments(toolName, argumentsJson).ifBlank { null }
    }
}

// ============================================================
// Internal Moshi codegen DTOs & mapping
// ============================================================

@JsonClass(generateAdapter = true)
internal data class TurnTimelineDto(
    val blocks: List<TurnBlockDto>? = emptyList(),
    val sources: List<SourceItem>? = emptyList(),
    val media: List<MediaAttachmentDto>? = null,
    val wasStopped: Boolean? = false
)

@JsonClass(generateAdapter = true)
internal data class MediaAttachmentDto(
    val id: String? = null,
    val kind: String? = null,
    val uri: String? = null,
    val altText: String? = null,
    val sourceToolCallId: String? = null
)

@JsonClass(generateAdapter = true)
internal data class TurnBlockDto(
    val type: String? = null,
    val id: String? = null,
    val text: String? = null,
    val durationMs: Long? = null,
    val isStreaming: Boolean? = null,
    val markdown: String? = null,
    val callId: String? = null,
    val toolName: String? = null,
    val kind: String? = null,
    val displayTitle: String? = null,
    val subtitle: String? = null,
    val argumentsJson: String? = null,
    val status: String? = null,
    val resultPreview: String? = null,
    val httpDetails: HttpCallDetails? = null,
    val mcpDetails: McpCallDetails? = null,
    val isError: Boolean? = null,
    val timestampMs: Long? = null
)

private const val TYPE_THINKING = "thinking"
private const val TYPE_TOOL_CALL = "tool_call"
private const val TYPE_TEXT = "text"
private const val TYPE_STEER = "steer"

private fun TurnTimeline.toDto(): TurnTimelineDto = TurnTimelineDto(
    blocks = blocks.map { it.toDto() },
    sources = sources,
    media = media.map { it.toDto() },
    wasStopped = wasStopped
)

private fun MediaAttachment.toDto(): MediaAttachmentDto = MediaAttachmentDto(
    id = id,
    kind = kind.name,
    uri = uri,
    altText = altText,
    sourceToolCallId = sourceToolCallId
)

private fun TurnBlock.toDto(): TurnBlockDto = when (this) {
    is TurnBlock.Thinking -> TurnBlockDto(
        type = TYPE_THINKING,
        id = id,
        text = text,
        durationMs = durationMs,
        isStreaming = false
    )
    is TurnBlock.ToolCall -> TurnBlockDto(
        type = TYPE_TOOL_CALL,
        id = id,
        callId = callId,
        toolName = toolName,
        kind = kind.name,
        displayTitle = displayTitle,
        subtitle = subtitle,
        argumentsJson = argumentsJson,
        status = status.name,
        durationMs = durationMs,
        resultPreview = resultPreview,
        httpDetails = httpDetails?.copy(sanitizedHeaders = sanitizeHeaders(httpDetails.sanitizedHeaders)),
        mcpDetails = mcpDetails,
        isError = isError
    )
    is TurnBlock.Text -> TurnBlockDto(
        type = TYPE_TEXT,
        id = id,
        markdown = markdown,
        isStreaming = false
    )
    is TurnBlock.Steer -> TurnBlockDto(
        type = TYPE_STEER,
        id = id,
        text = text,
        timestampMs = timestampMs,
        status = status.name
    )
}

private fun TurnTimelineDto.toDomain(): TurnTimeline = TurnTimeline(
    blocks = blocks.orEmpty().mapNotNull { it.toDomain() },
    sources = sources.orEmpty(),
    media = media.orEmpty().mapNotNull { it.toDomain() },
    wasStopped = wasStopped ?: false
)

private fun MediaAttachmentDto.toDomain(): MediaAttachment? {
    val resolvedId = id?.takeIf { it.isNotBlank() } ?: return null
    val resolvedUri = uri?.takeIf { it.isNotBlank() } ?: return null
    val resolvedKind = parseEnumOrNull<MediaKind>(kind) ?: return null
    return MediaAttachment(
        id = resolvedId,
        kind = resolvedKind,
        uri = resolvedUri,
        altText = altText,
        sourceToolCallId = sourceToolCallId
    )
}

private fun TurnBlockDto.toDomain(): TurnBlock? {
    val blockId = id?.takeIf { it.isNotBlank() } ?: return null
    return when (type) {
        TYPE_THINKING -> TurnBlock.Thinking(
            id = blockId,
            text = text.orEmpty(),
            durationMs = durationMs ?: 0L,
            isStreaming = false
        )
        TYPE_TOOL_CALL -> {
            val resolvedToolName = toolName.orEmpty()
            val resolvedArgs = argumentsJson.orEmpty()
            val resolvedIsError = isError ?: false
            val resolvedKind = parseEnumOrNull<ToolBlockKind>(kind) ?: classifyToolKind(resolvedToolName)
            val resolvedHttp = httpDetails?.let {
                it.copy(sanitizedHeaders = sanitizeHeaders(it.sanitizedHeaders))
            }
            TurnBlock.ToolCall(
                id = blockId,
                callId = callId?.ifBlank { null } ?: blockId,
                toolName = resolvedToolName,
                kind = resolvedKind,
                displayTitle = displayTitle?.ifBlank { null }
                    ?: deriveToolDisplayTitle(resolvedToolName, resolvedArgs, mcpDetails, resolvedHttp),
                subtitle = subtitle,
                argumentsJson = resolvedArgs,
                status = parseEnumOrNull<ToolBlockStatus>(status)
                    ?: if (resolvedIsError) ToolBlockStatus.ERROR else ToolBlockStatus.SUCCESS,
                durationMs = durationMs ?: 0L,
                resultPreview = resultPreview.orEmpty(),
                httpDetails = resolvedHttp,
                mcpDetails = mcpDetails,
                isError = resolvedIsError
            )
        }
        TYPE_TEXT -> TurnBlock.Text(
            id = blockId,
            markdown = markdown ?: text.orEmpty(),
            isStreaming = false
        )
        TYPE_STEER -> TurnBlock.Steer(
            id = blockId,
            text = text.orEmpty(),
            timestampMs = timestampMs ?: 0L,
            status = parseEnumOrNull<SteerStatus>(status) ?: SteerStatus.APPLIED
        )
        // Unknown future block types are skipped cleanly for forward compatibility.
        else -> null
    }
}

private fun ToolTraceEntry.toTimelineBlock(index: Int): TurnBlock.ToolCall {
    val blockId = "legacy-tool-$index"
    val kind = classifyToolKind(name)
    val mcpDetails = if (kind == ToolBlockKind.MCP) deriveMcpCallDetails(name) else null
    val httpDetails = if (kind == ToolBlockKind.HTTP) deriveHttpCallDetails(argumentsJson) else null
    return TurnBlock.ToolCall(
        id = blockId,
        callId = blockId,
        toolName = name,
        kind = kind,
        displayTitle = deriveToolDisplayTitle(name, argumentsJson, mcpDetails, httpDetails),
        subtitle = deriveToolSubtitle(name, argumentsJson, mcpDetails, httpDetails),
        argumentsJson = argumentsJson,
        status = if (isError) ToolBlockStatus.ERROR else ToolBlockStatus.SUCCESS,
        durationMs = durationMs,
        resultPreview = resultPreview,
        httpDetails = httpDetails,
        mcpDetails = mcpDetails,
        isError = isError
    )
}

private inline fun <reified T : Enum<T>> parseEnumOrNull(name: String?): T? {
    if (name.isNullOrBlank()) return null
    return enumValues<T>().firstOrNull { it.name == name }
}

private fun parseLooseMcpName(toolName: String): com.slothspeak.mcp.ParsedMcpToolName? {
    if (!toolName.startsWith(McpToolNaming.PREFIX)) return null
    val remainder = toolName.substring(McpToolNaming.PREFIX.length)
    val sepIndex = remainder.indexOf(McpToolNaming.SEPARATOR)
    if (sepIndex <= 0) return null
    val slug = remainder.substring(0, sepIndex)
    val rawTool = remainder.substring(sepIndex + McpToolNaming.SEPARATOR.length)
    if (slug.isEmpty() || rawTool.isEmpty()) return null
    return com.slothspeak.mcp.ParsedMcpToolName(serverSlug = slug, toolName = rawTool)
}

private fun formatHttpTarget(url: String): String? {
    if (url.isBlank()) return null
    val parsed = url.toHttpUrlOrNull()
    if (parsed != null) {
        val path = parsed.encodedPath.takeIf { it.isNotEmpty() && it != "/" }.orEmpty()
        return parsed.host + path
    }
    val host = hostOf(url) ?: return url
    val withoutScheme = url.trim().replace(Regex("^[a-zA-Z][a-zA-Z0-9+.-]*://"), "")
    val slashIdx = withoutScheme.indexOf('/')
    if (slashIdx < 0) return host
    val rawPath = withoutScheme.substring(slashIdx)
        .substringBefore('?')
        .substringBefore('#')
        .takeIf { it.isNotEmpty() && it != "/" }
        .orEmpty()
    return host + rawPath
}

private fun parseJsonObject(json: String): JSONObject? = try {
    if (json.isBlank()) null else JSONObject(json)
} catch (_: JSONException) {
    null
}

private fun JSONObject.optStringOrNull(key: String): String? =
    if (isNull(key)) null else optString(key)
