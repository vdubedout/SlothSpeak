package com.slothspeak.mcp

import java.security.MessageDigest

/** Bidirectional entry linking an OpenAI-safe exposed tool name to its backing MCP server and raw tool. */
data class McpToolRef(
    val serverId: String,
    val rawToolName: String,
    val serverSlug: String,
    val exposedName: String
)

/** Parsed components of a namespaced MCP tool name (`mcp__<serverSlug>__<toolName>`). */
data class ParsedMcpToolName(
    val serverSlug: String,
    val toolName: String
)

/**
 * Deterministic bidirectional mapping between `(serverId, rawToolName)` and OpenAI-safe exposed
 * tool names (`mcp__<serverSlug>__<sanitizedToolName>`).
 */
class McpToolNameMap internal constructor(
    private val byExposedName: Map<String, McpToolRef>,
    private val byServerAndRawName: Map<Pair<String, String>, McpToolRef>,
    private val serverSlugs: Map<String, String>
) {
    /** Resolves an OpenAI-exposed tool name back to its owning server and raw MCP tool name. */
    fun resolve(exposedName: String): McpToolRef? = byExposedName[exposedName]

    /** Looks up the deterministic exposed name for a `(serverId, rawToolName)` pair. */
    fun exposedNameFor(serverId: String, rawToolName: String): String? =
        byServerAndRawName[serverId to rawToolName]?.exposedName

    /** Returns the deduplicated slug assigned to [serverId], if present in this map. */
    fun serverSlugFor(serverId: String): String? = serverSlugs[serverId]

    /** Returns all registered mappings in deterministic order. */
    fun allEntries(): List<McpToolRef> = byExposedName.values.toList()

    val size: Int get() = byExposedName.size

    fun isEmpty(): Boolean = byExposedName.isEmpty()

    companion object {
        val EMPTY = McpToolNameMap(emptyMap(), emptyMap(), emptyMap())
    }
}

/**
 * Deterministic namespacing and bidirectional resolution for MCP tools.
 *
 * Exposed names follow `mcp__<serverSlug>__<sanitizedToolName>` and are strictly constrained to
 * OpenAI's `^[a-zA-Z0-9_-]{1,64}$` tool-name rule.
 */
object McpToolNaming {

    const val PREFIX = "mcp__"
    const val SEPARATOR = "__"
    const val MAX_NAME_LENGTH = 64

    /** Max length of `<serverSlug>`, guaranteeing room for `<sanitizedToolName>` + hash suffix. */
    const val MAX_SERVER_SLUG_LENGTH = 20

    private const val SERVER_HASH_LENGTH = 6
    private const val TOOL_HASH_LENGTH = 8

    val VALID_NAME_REGEX = Regex("^[a-zA-Z0-9_-]{1,64}$")

    private val DISALLOWED_CHARS = Regex("[^a-zA-Z0-9_-]")
    private val MULTI_UNDERSCORE = Regex("_{2,}")

    /** Returns true if [name] is a valid namespaced MCP tool name (`mcp__<slug>__<tool>`). */
    fun isMcpToolName(name: String): Boolean = parseExposedName(name) != null

    /**
     * Parses a valid exposed MCP tool name into its `(serverSlug, toolName)` components for UI
     * summaries and traces, or returns `null` if [name] is not a valid namespaced MCP tool name.
     */
    fun parseExposedName(name: String): ParsedMcpToolName? {
        if (!name.startsWith(PREFIX)) return null
        if (!VALID_NAME_REGEX.matches(name)) return null
        val remainder = name.substring(PREFIX.length)
        val sepIndex = remainder.indexOf(SEPARATOR)
        if (sepIndex <= 0) return null
        val serverSlug = remainder.substring(0, sepIndex)
        val toolName = remainder.substring(sepIndex + SEPARATOR.length)
        if (serverSlug.isEmpty() || toolName.isEmpty()) return null
        return ParsedMcpToolName(serverSlug = serverSlug, toolName = toolName)
    }

    /**
     * Builds a deterministic, collision-free [McpToolNameMap] across all provided [servers] and
     * their [McpServerConfig.discoveredTools]. Output is independent of input ordering.
     */
    fun buildMapping(servers: List<McpServerConfig>): McpToolNameMap {
        if (servers.isEmpty()) return McpToolNameMap.EMPTY

        val uniqueServers = servers.associateBy { it.id }.values.sortedBy { it.id }
        val serverSlugs = resolveServerSlugs(uniqueServers)

        val byExposed = LinkedHashMap<String, McpToolRef>()
        val byPair = LinkedHashMap<Pair<String, String>, McpToolRef>()

        for (server in uniqueServers) {
            val slug = serverSlugs.getValue(server.id)
            val distinctRawNames = server.discoveredTools
                .map { it.name }
                .filter { it.isNotEmpty() }
                .distinct()
                .sorted()

            val initialCandidates = distinctRawNames.associateWith { rawName ->
                formatExposedNameInternal(slug, rawName, forceHashSuffix = false, hashSalt = "")
            }
            val candidateCounts = initialCandidates.values.groupingBy { it }.eachCount()

            for (rawName in distinctRawNames) {
                val initial = initialCandidates.getValue(rawName)
                val needsDisambiguation = candidateCounts.getValue(initial) > 1
                var exposed = if (needsDisambiguation) {
                    formatExposedNameInternal(slug, rawName, forceHashSuffix = true, hashSalt = "")
                } else {
                    initial
                }
                var attempt = 1
                while (exposed in byExposed) {
                    exposed = formatExposedNameInternal(
                        slug,
                        rawName,
                        forceHashSuffix = true,
                        hashSalt = "${server.id}#$attempt"
                    )
                    attempt++
                }
                val ref = McpToolRef(
                    serverId = server.id,
                    rawToolName = rawName,
                    serverSlug = slug,
                    exposedName = exposed
                )
                byExposed[exposed] = ref
                byPair[server.id to rawName] = ref
            }
        }

        return McpToolNameMap(
            byExposedName = byExposed,
            byServerAndRawName = byPair,
            serverSlugs = serverSlugs
        )
    }

    /**
     * Computes deterministic, collision-free server slugs keyed by [McpServerConfig.id].
     * When multiple servers share the same base slug (e.g. two `"GitHub"` servers), each is
     * deterministically disambiguated with a short SHA-256 hash of its `server.id`.
     */
    fun resolveServerSlugs(servers: List<McpServerConfig>): Map<String, String> {
        if (servers.isEmpty()) return emptyMap()
        val uniqueServers = servers.associateBy { it.id }.values.sortedBy { it.id }

        val baseSlugs = uniqueServers.associate { server ->
            server.id to computeBaseServerSlug(server.displayName, server.id)
        }
        val baseCounts = baseSlugs.values.groupingBy { it }.eachCount()

        val resolved = LinkedHashMap<String, String>(uniqueServers.size)
        val usedSlugs = HashSet<String>(uniqueServers.size)

        for (server in uniqueServers) {
            val base = baseSlugs.getValue(server.id)
            var candidate = if (baseCounts.getValue(base) > 1) {
                disambiguateServerSlug(base, server.id, attempt = 0)
            } else {
                base
            }
            var attempt = 1
            while (!usedSlugs.add(candidate)) {
                candidate = disambiguateServerSlug(base, server.id, attempt = attempt)
                attempt++
            }
            resolved[server.id] = candidate
        }
        return resolved
    }

    /**
     * Formats a single exposed tool name `mcp__<serverSlug>__<sanitizedToolName>` constrained to
     * `^[a-zA-Z0-9_-]{1,64}$`. Appends a deterministic hash suffix whenever truncation is needed.
     */
    fun formatExposedName(serverSlug: String, rawToolName: String): String {
        val safeSlug = sanitizeServerSlugDirect(serverSlug)
        return formatExposedNameInternal(safeSlug, rawToolName, forceHashSuffix = false, hashSalt = "")
    }

    /**
     * Sanitizes an arbitrary string segment to `[a-zA-Z0-9_-]`, collapsing consecutive underscores
     * so the `__` namespace separator never appears inside a segment.
     */
    fun sanitizeSegment(raw: String): String =
        raw.replace(DISALLOWED_CHARS, "_")
            .replace(MULTI_UNDERSCORE, "_")
            .trim('_')

    // --- Internal helpers ---

    private fun computeBaseServerSlug(displayName: String, serverId: String): String {
        val fromName = sanitizeSegment(displayName.lowercase()).trim('_', '-')
        val raw = fromName.ifEmpty {
            sanitizeSegment(serverId.lowercase()).trim('_', '-')
        }
        if (raw.isEmpty()) {
            return "srv_${shortHash(serverId, SERVER_HASH_LENGTH)}"
        }
        if (raw.length <= MAX_SERVER_SLUG_LENGTH) {
            return raw
        }
        val hash = shortHash(serverId, SERVER_HASH_LENGTH)
        val maxPrefix = MAX_SERVER_SLUG_LENGTH - hash.length - 1
        val prefix = raw.take(maxPrefix).trimEnd('_', '-')
        return if (prefix.isNotEmpty()) "${prefix}_$hash" else "srv_$hash"
    }

    private fun disambiguateServerSlug(baseSlug: String, serverId: String, attempt: Int): String {
        val hashInput = if (attempt == 0) serverId else "$serverId#$attempt"
        val hash = shortHash(hashInput, SERVER_HASH_LENGTH)
        val maxPrefix = MAX_SERVER_SLUG_LENGTH - hash.length - 1
        val prefix = baseSlug.take(maxPrefix).trimEnd('_', '-')
        return if (prefix.isNotEmpty()) "${prefix}_$hash" else "srv_$hash"
    }

    private fun sanitizeServerSlugDirect(rawSlug: String): String {
        val clean = sanitizeSegment(rawSlug.lowercase()).trim('_', '-')
        if (clean.isEmpty()) {
            return "srv_${shortHash(rawSlug, SERVER_HASH_LENGTH)}"
        }
        if (clean.length <= MAX_SERVER_SLUG_LENGTH) {
            return clean
        }
        val hash = shortHash(rawSlug, SERVER_HASH_LENGTH)
        val maxPrefix = MAX_SERVER_SLUG_LENGTH - hash.length - 1
        val prefix = clean.take(maxPrefix).trimEnd('_', '-')
        return if (prefix.isNotEmpty()) "${prefix}_$hash" else "srv_$hash"
    }

    private fun sanitizeToolSegment(rawToolName: String): String {
        val clean = sanitizeSegment(rawToolName)
        return clean.ifEmpty { "tool_${shortHash(rawToolName, TOOL_HASH_LENGTH)}" }
    }

    private fun formatExposedNameInternal(
        safeServerSlug: String,
        rawToolName: String,
        forceHashSuffix: Boolean,
        hashSalt: String
    ): String {
        val sanitizedTool = sanitizeToolSegment(rawToolName)
        val prefix = "$PREFIX$safeServerSlug$SEPARATOR"
        val plain = "$prefix$sanitizedTool"
        if (!forceHashSuffix && plain.length <= MAX_NAME_LENGTH) {
            return plain
        }
        val hashInput = if (hashSalt.isEmpty()) rawToolName else "$rawToolName\u0000$hashSalt"
        val hash = shortHash(hashInput, TOOL_HASH_LENGTH)
        val suffix = "_$hash"
        val maxToolPrefixLen = (MAX_NAME_LENGTH - prefix.length - suffix.length).coerceAtLeast(0)
        val toolPrefix = sanitizedTool.take(maxToolPrefixLen).trimEnd('_')
        return if (toolPrefix.isNotEmpty()) "$prefix$toolPrefix$suffix" else "$prefix$hash"
    }

    internal fun shortHash(input: String, hexChars: Int): String {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(input.toByteArray(Charsets.UTF_8))
        val sb = StringBuilder(hexChars)
        for (byte in digest) {
            if (sb.length >= hexChars) break
            val v = byte.toInt() and 0xFF
            sb.append(HEX_CHARS[v ushr 4])
            if (sb.length < hexChars) {
                sb.append(HEX_CHARS[v and 0x0F])
            }
        }
        return sb.toString()
    }

    private const val HEX_CHARS = "0123456789abcdef"
}
