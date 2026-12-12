package com.slothspeak.data

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import com.slothspeak.mcp.McpApprovalPolicy
import com.slothspeak.mcp.McpAuthType
import com.slothspeak.mcp.McpServerConfig
import com.slothspeak.mcp.McpToolAnnotations
import com.slothspeak.mcp.McpToolDescriptor
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/**
 * How a secret should be treated when saving a server config.
 *
 * Settings UI edits keep the previously stored secret when the secret field is left
 * blank ([KeepExisting]); switching the auth mode to NONE (or explicitly clearing)
 * removes the stored secret; entering a new value overwrites it ([Set]).
 */
sealed class SecretUpdate {
    /** Leave any stored secret untouched. */
    object KeepExisting : SecretUpdate()

    /** Remove the stored secret. */
    object Clear : SecretUpdate()

    /** Encrypt and store a new secret value. */
    data class Set(val value: String) : SecretUpdate()
}

/**
 * Non-secret projection of an [McpServerConfig] for the Settings UI.
 *
 * This NEVER carries the raw secret — only [hasSecret] tells the UI whether one is
 * stored, so it is always safe to render or pass around.
 */
data class McpServerUiState(
    val id: String,
    val displayName: String,
    val endpointUrl: String,
    val enabled: Boolean,
    val authType: McpAuthType,
    val customHeaderName: String,
    val hasSecret: Boolean,
    val approvalPolicy: McpApprovalPolicy,
    val discoveredTools: List<McpToolDescriptor>,
    val disabledTools: Set<String>,
    val alwaysAllowedTools: Set<String>,
    val lastSyncedAt: Long?,
    val lastSyncError: String?
) {
    /** Discovered tools the user has not disabled. */
    val enabledToolCount: Int get() = discoveredTools.count { it.name !in disabledTools }

    /** Total number of tools discovered from the server. */
    val totalToolCount: Int get() = discoveredTools.size
}

/**
 * Persistence for external MCP servers, following the ToolConfigManager pattern:
 * non-secret settings in plain [SharedPreferences], secrets in EncryptedSharedPreferences.
 *
 * - `configPrefs` (`mcp_config_prefs`): JSON array of [McpServerConfig] metadata plus the
 *   cached tool catalog. NEVER contains secrets.
 * - `securePrefs` (`mcp_secure_prefs`): per-server secret under `mcp_secret_<serverId>`
 *   (Bearer token or custom header value).
 *
 * Corrupted or partially unreadable entries are skipped instead of crashing, and all
 * read-modify-write mutations synchronize on [configPrefs] so separate [McpConfigManager]
 * instances (e.g. UI and service) sharing the same backing preferences cannot clobber each other.
 */
class McpConfigManager internal constructor(
    private val configPrefs: SharedPreferences,
    private val securePrefs: SharedPreferences
) {

    /** Production constructor: plain prefs + EncryptedSharedPreferences for secrets. */
    constructor(context: Context) : this(
        configPrefs = context.getSharedPreferences(PREFS_CONFIG, Context.MODE_PRIVATE),
        securePrefs = createSecurePrefs(context)
    )

    // --- Reads ---

    /** All configured servers, in stored order. Corrupted entries are skipped. */
    fun getServers(): List<McpServerConfig> = synchronized(configPrefs) {
        parseServers(configPrefs.getString(KEY_SERVERS, null))
    }

    fun getServer(id: String): McpServerConfig? = getServers().firstOrNull { it.id == id }

    /** Stored secret for [id], or null when absent/blank. */
    fun getSecret(id: String): String? = synchronized(configPrefs) {
        securePrefs.getString(secretKey(id), null)?.takeIf { it.isNotBlank() }
    }

    fun hasSecret(id: String): Boolean = getSecret(id) != null

    /** UI projection of all servers; never exposes raw secrets. */
    fun toUiStates(): List<McpServerUiState> = synchronized(configPrefs) {
        getServers().map { it.toUiState() }
    }

    // --- CRUD ---

    /**
     * Inserts or updates a server. A blank [McpServerConfig.id] generates a new UUID;
     * updates keep the server's position in the list. Secret handling:
     * - `authType == NONE` always clears any stored secret (no stale credentials left behind);
     * - [SecretUpdate.KeepExisting] leaves it untouched;
     * - [SecretUpdate.Clear] removes it;
     * - [SecretUpdate.Set] encrypts and stores the (trimmed, non-blank) new value.
     *
     * @return the stored config, with the (possibly generated) id filled in.
     */
    fun saveServer(
        config: McpServerConfig,
        secretUpdate: SecretUpdate = SecretUpdate.KeepExisting
    ): McpServerConfig = synchronized(configPrefs) {
        val id = config.id.ifBlank { UUID.randomUUID().toString() }
        val effective = config.copy(
            id = id,
            displayName = config.displayName.trim(),
            endpointUrl = config.endpointUrl.trim(),
            customHeaderName = config.customHeaderName.trim()
        )

        when {
            effective.authType == McpAuthType.NONE -> securePrefs.edit().remove(secretKey(id)).apply()
            secretUpdate is SecretUpdate.Clear -> securePrefs.edit().remove(secretKey(id)).apply()
            secretUpdate is SecretUpdate.Set -> {
                val secret = secretUpdate.value.trim()
                if (secret.isNotEmpty()) {
                    securePrefs.edit().putString(secretKey(id), secret).apply()
                }
            }
            secretUpdate is SecretUpdate.KeepExisting -> Unit
        }

        val servers = getServers().toMutableList()
        val index = servers.indexOfFirst { it.id == id }
        if (index >= 0) servers[index] = effective else servers.add(effective)
        writeServers(servers)
        effective
    }

    /** Removes the server metadata AND its stored secret. */
    fun deleteServer(id: String) {
        synchronized(configPrefs) {
            writeServers(getServers().filterNot { it.id == id })
            securePrefs.edit().remove(secretKey(id)).apply()
        }
    }

    // --- Mutations ---

    fun setServerEnabled(id: String, enabled: Boolean) {
        mutateServer(id) { it.copy(enabled = enabled) }
    }

    /** Stores the freshly discovered tool catalog, stamps [syncedAt] and clears any sync error. */
    fun updateDiscoveredTools(id: String, tools: List<McpToolDescriptor>, syncedAt: Long) {
        mutateServer(id) {
            it.copy(discoveredTools = tools.toList(), lastSyncedAt = syncedAt, lastSyncError = null)
        }
    }

    /** Records a sync failure without wiping the cached tool catalog or the last sync time. */
    fun recordSyncError(id: String, error: String) {
        mutateServer(id) { it.copy(lastSyncError = error) }
    }

    /** Enables/disables an individual discovered tool for invocation. */
    fun setToolEnabled(serverId: String, toolName: String, enabled: Boolean) {
        if (toolName.isBlank()) return
        mutateServer(serverId) {
            val disabled = it.disabledTools.toMutableSet()
            if (enabled) disabled.remove(toolName) else disabled.add(toolName)
            it.copy(disabledTools = disabled)
        }
    }

    fun addAlwaysAllowedTool(serverId: String, toolName: String) {
        if (toolName.isBlank()) return
        mutateServer(serverId) { it.copy(alwaysAllowedTools = it.alwaysAllowedTools + toolName) }
    }

    fun clearAlwaysAllowedTools(serverId: String) {
        mutateServer(serverId) { it.copy(alwaysAllowedTools = emptySet()) }
    }

    fun setApprovalPolicy(serverId: String, policy: McpApprovalPolicy) {
        mutateServer(serverId) { it.copy(approvalPolicy = policy) }
    }

    // --- Internals ---

    private fun mutateServer(id: String, transform: (McpServerConfig) -> McpServerConfig) {
        synchronized(configPrefs) {
            val servers = getServers().toMutableList()
            val index = servers.indexOfFirst { it.id == id }
            if (index < 0) return
            servers[index] = transform(servers[index])
            writeServers(servers)
        }
    }

    private fun McpServerConfig.toUiState(): McpServerUiState = McpServerUiState(
        id = id,
        displayName = displayName,
        endpointUrl = endpointUrl,
        enabled = enabled,
        authType = authType,
        customHeaderName = customHeaderName,
        hasSecret = hasSecret(id),
        approvalPolicy = approvalPolicy,
        discoveredTools = discoveredTools,
        disabledTools = disabledTools,
        alwaysAllowedTools = alwaysAllowedTools,
        lastSyncedAt = lastSyncedAt,
        lastSyncError = lastSyncError
    )

    private fun writeServers(servers: List<McpServerConfig>) {
        val arr = JSONArray()
        servers.forEach { arr.put(it.toPublicJson()) }
        configPrefs.edit().putString(KEY_SERVERS, arr.toString()).apply()
    }

    /** Metadata only — secrets never go through here. */
    private fun McpServerConfig.toPublicJson(): JSONObject = JSONObject()
        .put("id", id)
        .put("displayName", displayName)
        .put("endpointUrl", endpointUrl)
        .put("enabled", enabled)
        .put("authType", authType.name)
        .put("customHeaderName", customHeaderName)
        .put("approvalPolicy", approvalPolicy.name)
        .put("discoveredTools", JSONArray().apply { discoveredTools.forEach { put(it.toPublicJson()) } })
        .put("disabledTools", JSONArray().apply { disabledTools.forEach { put(it) } })
        .put("alwaysAllowedTools", JSONArray().apply { alwaysAllowedTools.forEach { put(it) } })
        .put("lastSyncedAt", lastSyncedAt)
        .put("lastSyncError", lastSyncError)

    private fun McpToolDescriptor.toPublicJson(): JSONObject = JSONObject()
        .put("name", name)
        .put("description", description)
        .put("inputSchemaJson", inputSchemaJson)
        .put("annotations", annotations?.toPublicJson())

    private fun McpToolAnnotations.toPublicJson(): JSONObject = JSONObject().apply {
        title?.let { put("title", it) }
        readOnlyHint?.let { put("readOnlyHint", it) }
        destructiveHint?.let { put("destructiveHint", it) }
        idempotentHint?.let { put("idempotentHint", it) }
        openWorldHint?.let { put("openWorldHint", it) }
    }

    /**
     * Parses the stored JSON array, skipping entries that cannot be read (missing id,
     * wrong shape) and defaulting unknown enum values to safe fallbacks. A wholly
     * malformed payload degrades to an empty list.
     */
    private fun parseServers(raw: String?): List<McpServerConfig> {
        if (raw.isNullOrBlank()) return emptyList()
        val arr = try {
            JSONArray(raw)
        } catch (_: Exception) {
            return emptyList()
        }
        val servers = mutableListOf<McpServerConfig>()
        for (i in 0 until arr.length()) {
            val obj = try {
                arr.getJSONObject(i)
            } catch (_: Exception) {
                continue
            }
            val server = try {
                obj.toServerConfig()
            } catch (_: Exception) {
                null
            }
            if (server != null) servers.add(server)
        }
        return servers
    }

    private fun JSONObject.toServerConfig(): McpServerConfig? {
        val id = optString("id")
        if (id.isBlank()) return null
        return McpServerConfig(
            id = id,
            displayName = optString("displayName"),
            endpointUrl = optString("endpointUrl"),
            enabled = optBoolean("enabled", true),
            authType = McpAuthType.entries.firstOrNull { it.name == optString("authType") }
                ?: McpAuthType.NONE,
            customHeaderName = optString("customHeaderName"),
            approvalPolicy = McpApprovalPolicy.entries.firstOrNull { it.name == optString("approvalPolicy") }
                ?: McpApprovalPolicy.ASK_ALL,
            discoveredTools = parseDiscoveredTools(),
            disabledTools = optStringSet("disabledTools"),
            alwaysAllowedTools = optStringSet("alwaysAllowedTools"),
            lastSyncedAt = optLongOrNull("lastSyncedAt"),
            lastSyncError = optStringOrNull("lastSyncError")
        )
    }

    private fun JSONObject.parseDiscoveredTools(): List<McpToolDescriptor> {
        val arr = optJSONArray("discoveredTools") ?: return emptyList()
        val tools = mutableListOf<McpToolDescriptor>()
        for (i in 0 until arr.length()) {
            val obj = try {
                arr.getJSONObject(i)
            } catch (_: Exception) {
                continue
            }
            val name = obj.optString("name")
            if (name.isBlank()) continue
            tools.add(
                McpToolDescriptor(
                    name = name,
                    description = obj.optString("description"),
                    inputSchemaJson = obj.optString(
                        "inputSchemaJson",
                        McpToolDescriptor.DEFAULT_INPUT_SCHEMA_JSON
                    ),
                    annotations = obj.optJSONObject("annotations")?.toAnnotations()
                )
            )
        }
        return tools
    }

    private fun JSONObject.toAnnotations(): McpToolAnnotations = McpToolAnnotations(
        title = optStringOrNull("title"),
        readOnlyHint = optBooleanOrNull("readOnlyHint"),
        destructiveHint = optBooleanOrNull("destructiveHint"),
        idempotentHint = optBooleanOrNull("idempotentHint"),
        openWorldHint = optBooleanOrNull("openWorldHint")
    )

    private fun JSONObject.optStringSet(key: String): Set<String> {
        val arr = optJSONArray(key) ?: return emptySet()
        val values = LinkedHashSet<String>()
        for (i in 0 until arr.length()) {
            val value = try {
                arr.getString(i)
            } catch (_: Exception) {
                continue
            }
            if (value.isNotBlank()) values.add(value)
        }
        return values
    }

    private fun JSONObject.optLongOrNull(key: String): Long? =
        if (has(key) && !isNull(key)) optLong(key) else null

    private fun JSONObject.optStringOrNull(key: String): String? =
        if (has(key) && !isNull(key)) optString(key) else null

    private fun JSONObject.optBooleanOrNull(key: String): Boolean? =
        if (has(key) && !isNull(key)) optBoolean(key) else null

    companion object {
        private const val PREFS_CONFIG = "mcp_config_prefs"
        private const val PREFS_SECURE = "mcp_secure_prefs"
        private const val KEY_SERVERS = "mcp_servers"
        private const val KEY_SECRET_PREFIX = "mcp_secret_"

        private fun secretKey(id: String): String = "$KEY_SECRET_PREFIX$id"

        private fun createSecurePrefs(context: Context): SharedPreferences {
            val masterKey = MasterKey.Builder(context)
                .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
                .build()

            return EncryptedSharedPreferences.create(
                context,
                PREFS_SECURE,
                masterKey,
                EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
            )
        }
    }
}
