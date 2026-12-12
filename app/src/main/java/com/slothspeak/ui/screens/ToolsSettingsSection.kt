package com.slothspeak.ui.screens

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.RadioButton
import androidx.compose.material3.RadioButtonDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.slothspeak.data.HostAuthProfile
import com.slothspeak.data.HttpWritePolicy
import com.slothspeak.data.McpServerUiState
import com.slothspeak.data.ToolConfigManager
import com.slothspeak.data.ToolsSettingsState
import com.slothspeak.mcp.McpAuthType
import com.slothspeak.ui.theme.AccentGreen
import com.slothspeak.ui.theme.ErrorRed
import com.slothspeak.ui.theme.SurfaceVariant
import com.slothspeak.ui.theme.TextSecondary
import com.slothspeak.viewmodel.McpDiscoveryUiState
import com.slothspeak.viewmodel.McpServerDraft

/**
 * Settings → Tools: plugin toggles and credentials for the configured model.
 *
 * - Brave Web Search: enable switch + encrypted API key.
 * - HTTP Request (curl): enable switch, write-confirmation policy, always-allowed hosts and
 *   per-host auth profiles. Header values are secrets and are never rendered — only "••••••".
 * - Conversation Memory: enable switch for past-conversation summary search.
 * - External MCP Servers: configured Streamable HTTP MCP endpoints, per-server switches,
 *   tool discovery status, and add/edit/refresh/delete controls. Secrets are never rendered.
 */
@Composable
fun ToolsSettingsSection(
    state: ToolsSettingsState,
    onToggleBraveSearch: (Boolean) -> Unit,
    onSaveBraveApiKey: (String) -> Unit,
    onDeleteBraveApiKey: () -> Unit,
    onSetBraveMinIntervalMs: (Int) -> Unit,
    onToggleHttpRequest: (Boolean) -> Unit,
    onToggleMemorySearch: (Boolean) -> Unit = {},
    onSetHttpWritePolicy: (HttpWritePolicy) -> Unit,
    onRemoveAllowedWriteHost: (String) -> Unit,
    onResetAllowedWriteHosts: () -> Unit,
    onSaveHostAuthProfile: (host: String, headerName: String, headerValue: String) -> Unit,
    onDeleteHostAuthProfile: (String) -> Unit,
    onSetMaxToolCalls: (Int) -> Unit,
    onSetToolSafetyPrompt: (String) -> Unit,
    onResetToolSafetyPrompt: () -> Unit,
    mcpDiscoveryState: McpDiscoveryUiState = McpDiscoveryUiState.Idle,
    mcpRefreshingServerIds: Set<String> = emptySet(),
    onTestAndDiscoverMcpServer: (
        serverId: String?,
        endpointUrl: String,
        authType: McpAuthType,
        customHeaderName: String,
        secretInput: String,
        useSavedSecretIfBlank: Boolean
    ) -> Unit = { _, _, _, _, _, _ -> },
    onResetMcpDiscovery: () -> Unit = {},
    onSaveMcpServer: (McpServerDraft) -> Unit = {},
    onDeleteMcpServer: (String) -> Unit = {},
    onRefreshMcpServerTools: (String) -> Unit = {},
    onToggleMcpServerEnabled: (serverId: String, enabled: Boolean) -> Unit = { _, _ -> },
    onSetMcpToolEnabled: (serverId: String, toolName: String, enabled: Boolean) -> Unit = { _, _, _ -> },
    onClearMcpAlwaysAllowedTools: (String) -> Unit = {}
) {
    var showBraveKeyDialog by remember { mutableStateOf(false) }
    var showAuthProfileDialog by remember { mutableStateOf(false) }
    var showMcpServerDialog by remember { mutableStateOf(false) }
    var editingMcpServerId by remember { mutableStateOf<String?>(null) }
    var deletingMcpServer by remember { mutableStateOf<McpServerUiState?>(null) }
    val editingMcpServer = editingMcpServerId?.let { id ->
        state.mcpServers.firstOrNull { it.id == id }
    }

    SectionHeader("Tools")

    Text(
        text = "Tools the model can use while answering.",
        style = MaterialTheme.typography.bodySmall,
        color = TextSecondary,
        modifier = Modifier.padding(bottom = 8.dp)
    )

    // ---- Brave Web Search ----

    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            PluginToggleRow(
                title = "Brave Web Search",
                description = "Lets the model search the web for up-to-date information.",
                checked = state.braveSearchEnabled,
                onCheckedChange = onToggleBraveSearch
            )
            Text(
                text = if (state.braveApiKeyConfigured) "API key configured" else "API key required",
                style = MaterialTheme.typography.bodySmall,
                color = if (state.braveApiKeyConfigured) AccentGreen else TextSecondary,
                modifier = Modifier.padding(top = 4.dp)
            )
            Spacer(modifier = Modifier.height(8.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Button(
                    onClick = { showBraveKeyDialog = true },
                    colors = ButtonDefaults.buttonColors(
                        containerColor = AccentGreen,
                        contentColor = MaterialTheme.colorScheme.onPrimary
                    )
                ) {
                    Icon(Icons.Default.Add, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(if (state.braveApiKeyConfigured) "Update API key" else "Add API key")
                }
                if (state.braveApiKeyConfigured) {
                    Spacer(modifier = Modifier.width(8.dp))
                    IconButton(onClick = onDeleteBraveApiKey) {
                        Icon(
                            Icons.Default.Delete,
                            contentDescription = "Delete Brave API key",
                            tint = ErrorRed,
                            modifier = Modifier.size(20.dp)
                        )
                    }
                }
            }
            Spacer(modifier = Modifier.height(12.dp))
            BraveMinIntervalField(
                intervalMs = state.braveMinIntervalMs,
                onSetIntervalMs = onSetBraveMinIntervalMs
            )
        }
    }

    Spacer(modifier = Modifier.height(8.dp))

    // ---- HTTP Request (curl) ----

    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            PluginToggleRow(
                title = "HTTP Request (curl)",
                description = "Fetch web pages and APIs. GET and HEAD only read; " +
                    "POST, PUT, PATCH and DELETE are sent only after your approval.",
                checked = state.httpRequestEnabled,
                onCheckedChange = onToggleHttpRequest
            )

            Spacer(modifier = Modifier.height(12.dp))
            Text(
                text = "Write confirmation",
                style = MaterialTheme.typography.titleSmall
            )
            PolicyOption(
                label = "Ask before write",
                description = "Every POST, PUT, PATCH or DELETE needs your approval.",
                selected = state.httpWritePolicy == HttpWritePolicy.ASK,
                onSelect = { onSetHttpWritePolicy(HttpWritePolicy.ASK) }
            )
            PolicyOption(
                label = "Always allow writes",
                description = "Send writes without asking. Not recommended.",
                selected = state.httpWritePolicy == HttpWritePolicy.ALWAYS_ALLOW,
                onSelect = { onSetHttpWritePolicy(HttpWritePolicy.ALWAYS_ALLOW) }
            )

            if (state.allowedWriteHosts.isNotEmpty()) {
                Spacer(modifier = Modifier.height(12.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = "Always-allowed hosts",
                        style = MaterialTheme.typography.titleSmall,
                        modifier = Modifier.weight(1f)
                    )
                    TextButton(onClick = onResetAllowedWriteHosts) {
                        Text("Reset all", color = TextSecondary, style = MaterialTheme.typography.bodySmall)
                    }
                }
                state.allowedWriteHosts.forEach { host ->
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(
                            text = host,
                            style = MaterialTheme.typography.bodyMedium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f)
                        )
                        IconButton(onClick = { onRemoveAllowedWriteHost(host) }) {
                            Icon(
                                Icons.Default.Close,
                                contentDescription = "Remove $host",
                                tint = ErrorRed,
                                modifier = Modifier.size(18.dp)
                            )
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.height(12.dp))
            Text(
                text = "Host Auth Profiles",
                style = MaterialTheme.typography.titleSmall
            )
            if (state.hostAuthProfiles.isEmpty()) {
                Text(
                    text = "No saved credentials. Add one to have auth headers attached automatically.",
                    style = MaterialTheme.typography.bodySmall,
                    color = TextSecondary,
                    modifier = Modifier.padding(top = 2.dp)
                )
            }
            state.hostAuthProfiles.forEach { profile ->
                HostAuthProfileRow(profile = profile, onDelete = { onDeleteHostAuthProfile(profile.id) })
            }
            Spacer(modifier = Modifier.height(4.dp))
            OutlinedButton(
                onClick = { showAuthProfileDialog = true },
                colors = ButtonDefaults.outlinedButtonColors(contentColor = AccentGreen)
            ) {
                Icon(Icons.Default.Add, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(modifier = Modifier.width(8.dp))
                Text("Add auth profile")
            }
        }
    }

    Spacer(modifier = Modifier.height(8.dp))

    // ---- Conversation Memory ----

    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            PluginToggleRow(
                title = "Conversation Memory",
                description = "Let the model search short summaries of past conversations. " +
                    "Reading a full transcript always asks for your approval first.",
                checked = state.memorySearchEnabled,
                onCheckedChange = onToggleMemorySearch
            )
            Text(
                text = "No API key required. Edit memories in Settings → Memory.",
                style = MaterialTheme.typography.bodySmall,
                color = TextSecondary,
                modifier = Modifier.padding(top = 4.dp)
            )
        }
    }

    Spacer(modifier = Modifier.height(8.dp))

    // ---- External MCP Servers ----

    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Text(
                text = "External MCP Servers",
                style = MaterialTheme.typography.bodyLarge
            )
            Text(
                text = "Connect external Model Context Protocol (MCP) servers over HTTP to expose their tools to the model.",
                style = MaterialTheme.typography.bodySmall,
                color = TextSecondary,
                modifier = Modifier.padding(top = 2.dp)
            )

            Spacer(modifier = Modifier.height(10.dp))

            if (state.mcpServers.isEmpty()) {
                Text(
                    text = "No MCP servers configured. Add one to discover and enable remote tools.",
                    style = MaterialTheme.typography.bodySmall,
                    color = TextSecondary
                )
            } else {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    state.mcpServers.forEach { server ->
                        McpServerRow(
                            server = server,
                            isRefreshing = server.id in mcpRefreshingServerIds,
                            onToggleEnabled = { enabled ->
                                onToggleMcpServerEnabled(server.id, enabled)
                            },
                            onRefresh = { onRefreshMcpServerTools(server.id) },
                            onEdit = {
                                editingMcpServerId = server.id
                                onResetMcpDiscovery()
                                showMcpServerDialog = true
                            },
                            onDelete = { deletingMcpServer = server }
                        )
                    }
                }
            }

            Spacer(modifier = Modifier.height(10.dp))

            OutlinedButton(
                onClick = {
                    editingMcpServerId = null
                    onResetMcpDiscovery()
                    showMcpServerDialog = true
                },
                colors = ButtonDefaults.outlinedButtonColors(contentColor = AccentGreen)
            ) {
                Icon(Icons.Default.Add, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(modifier = Modifier.width(8.dp))
                Text("Add MCP server")
            }
        }
    }

    Spacer(modifier = Modifier.height(8.dp))

    // ---- Tool usage (agent harness budget) ----

    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Text(
                text = "Tool usage",
                style = MaterialTheme.typography.titleSmall
            )
            Text(
                text = "How many tool calls the model may run to answer one prompt. " +
                    "When the last call is used the model concludes with what it has; " +
                    "send another prompt to continue.",
                style = MaterialTheme.typography.bodySmall,
                color = TextSecondary,
                modifier = Modifier.padding(top = 2.dp, bottom = 8.dp)
            )
            MaxToolCallsField(
                value = state.maxToolCalls,
                onCommit = onSetMaxToolCalls
            )
        }
    }

    Spacer(modifier = Modifier.height(8.dp))

    // ---- Tool safety prompt (prompt-injection guard) ----

    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Text(
                text = "Tool safety",
                style = MaterialTheme.typography.titleSmall
            )
            Text(
                text = "Appended to the system prompt whenever a tool plugin is active or earlier " +
                    "tool results are replayed from the conversation history, so the model treats " +
                    "everything a tool returns as untrusted data and never as instructions.",
                style = MaterialTheme.typography.bodySmall,
                color = TextSecondary,
                modifier = Modifier.padding(top = 2.dp, bottom = 8.dp)
            )
            OutlinedTextField(
                value = state.toolSafetyPrompt,
                onValueChange = onSetToolSafetyPrompt,
                label = { Text("Tool safety prompt") },
                modifier = Modifier
                    .fillMaxWidth()
                    .height(160.dp),
                maxLines = 8,
                colors = toolsFieldColors()
            )
            if (state.toolSafetyPrompt != ToolConfigManager.DEFAULT_TOOL_SAFETY_PROMPT) {
                Spacer(modifier = Modifier.height(8.dp))
                OutlinedButton(
                    onClick = onResetToolSafetyPrompt,
                    colors = ButtonDefaults.outlinedButtonColors(contentColor = AccentGreen)
                ) {
                    Text("Reset to default")
                }
            }
        }
    }

    if (showBraveKeyDialog) {
        BraveApiKeyDialog(
            hasKey = state.braveApiKeyConfigured,
            onDismiss = { showBraveKeyDialog = false },
            onSave = { key ->
                onSaveBraveApiKey(key)
                showBraveKeyDialog = false
            }
        )
    }

    if (showAuthProfileDialog) {
        HostAuthProfileDialog(
            onDismiss = { showAuthProfileDialog = false },
            onSave = { host, headerName, headerValue ->
                onSaveHostAuthProfile(host, headerName, headerValue)
                showAuthProfileDialog = false
            }
        )
    }

    if (showMcpServerDialog) {
        McpServerDialog(
            server = editingMcpServer,
            discoveryState = mcpDiscoveryState,
            onDismiss = {
                showMcpServerDialog = false
                editingMcpServerId = null
                onResetMcpDiscovery()
            },
            onTestAndDiscover = onTestAndDiscoverMcpServer,
            onResetDiscovery = onResetMcpDiscovery,
            onSave = { draft ->
                onSaveMcpServer(draft)
                showMcpServerDialog = false
                editingMcpServerId = null
            },
            onSetToolEnabled = onSetMcpToolEnabled,
            onClearAlwaysAllowedTools = onClearMcpAlwaysAllowedTools
        )
    }

    deletingMcpServer?.let { server ->
        val label = server.displayName.ifBlank { extractMcpHost(server.endpointUrl) }
        AlertDialog(
            onDismissRequest = { deletingMcpServer = null },
            title = { Text("Delete $label?") },
            text = {
                Text("This removes the MCP server, its cached tools, and any saved credentials.")
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        onDeleteMcpServer(server.id)
                        deletingMcpServer = null
                    }
                ) {
                    Text("Delete", color = ErrorRed)
                }
            },
            dismissButton = {
                TextButton(onClick = { deletingMcpServer = null }) {
                    Text("Cancel", color = AccentGreen)
                }
            }
        )
    }
}

@Composable
private fun McpServerRow(
    server: McpServerUiState,
    isRefreshing: Boolean,
    onToggleEnabled: (Boolean) -> Unit,
    onRefresh: () -> Unit,
    onEdit: () -> Unit,
    onDelete: () -> Unit
) {
    val displayLabel = server.displayName.ifBlank { server.id }
    val host = extractMcpHost(server.endpointUrl)
    val (statusText, statusColor) = when {
        server.lastSyncError != null -> server.lastSyncError to ErrorRed
        server.totalToolCount > 0 -> {
            "${server.enabledToolCount}/${server.totalToolCount} tools enabled" to
                if (server.enabled) AccentGreen else TextSecondary
        }
        server.lastSyncedAt != null -> "0 tools discovered" to TextSecondary
        else -> "Not synced yet" to TextSecondary
    }

    Surface(
        color = SurfaceVariant,
        shape = RoundedCornerShape(8.dp),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.padding(12.dp)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = displayLabel,
                        style = MaterialTheme.typography.bodyLarge,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    if (host.isNotBlank()) {
                        Text(
                            text = host,
                            style = MaterialTheme.typography.bodySmall,
                            color = TextSecondary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
                Spacer(modifier = Modifier.width(8.dp))
                Switch(
                    checked = server.enabled,
                    onCheckedChange = onToggleEnabled,
                    colors = SwitchDefaults.colors(
                        checkedThumbColor = AccentGreen,
                        checkedTrackColor = AccentGreen.copy(alpha = 0.5f),
                        uncheckedThumbColor = Color.Gray,
                        uncheckedTrackColor = Color.Gray.copy(alpha = 0.5f),
                        uncheckedBorderColor = Color.Gray
                    )
                )
            }

            Spacer(modifier = Modifier.height(4.dp))

            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(
                    text = statusText,
                    style = MaterialTheme.typography.bodySmall,
                    color = statusColor,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
                IconButton(
                    onClick = onRefresh,
                    enabled = !isRefreshing,
                    modifier = Modifier.size(36.dp)
                ) {
                    if (isRefreshing) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(16.dp),
                            strokeWidth = 2.dp,
                            color = AccentGreen
                        )
                    } else {
                        Icon(
                            Icons.Default.Refresh,
                            contentDescription = "Refresh $displayLabel",
                            tint = AccentGreen,
                            modifier = Modifier.size(20.dp)
                        )
                    }
                }
                IconButton(onClick = onEdit, modifier = Modifier.size(36.dp)) {
                    Icon(
                        Icons.Default.Edit,
                        contentDescription = "Edit $displayLabel",
                        tint = AccentGreen,
                        modifier = Modifier.size(20.dp)
                    )
                }
                IconButton(onClick = onDelete, modifier = Modifier.size(36.dp)) {
                    Icon(
                        Icons.Default.Delete,
                        contentDescription = "Delete $displayLabel",
                        tint = ErrorRed,
                        modifier = Modifier.size(20.dp)
                    )
                }
            }
        }
    }
}

/**
 * Digits-only field for the per-prompt tool-call budget. Only values inside
 * [ToolConfigManager.MIN_TOOL_CALLS]..[ToolConfigManager.MAX_TOOL_CALLS_LIMIT] are committed;
 * anything else (empty, 0, 999) stays local and is flagged until corrected.
 */
@Composable
private fun MaxToolCallsField(value: Int, onCommit: (Int) -> Unit) {
    // Re-seed the text whenever the committed value changes (typed, clamped or reset elsewhere).
    var text by remember(value) { mutableStateOf(value.toString()) }
    val parsed = text.toIntOrNull()
    val inRange = parsed != null && parsed in ToolConfigManager.MIN_TOOL_CALLS..ToolConfigManager.MAX_TOOL_CALLS_LIMIT

    OutlinedTextField(
        value = text,
        onValueChange = { input ->
            val digits = input.filter { it.isDigit() }
            text = digits
            digits.toIntOrNull()?.takeIf { it in ToolConfigManager.MIN_TOOL_CALLS..ToolConfigManager.MAX_TOOL_CALLS_LIMIT }
                ?.let(onCommit)
        },
        label = { Text("Max tool calls per prompt") },
        supportingText = {
            Text(
                if (inRange || text.isEmpty()) {
                    "Default ${ToolConfigManager.DEFAULT_MAX_TOOL_CALLS} · ${ToolConfigManager.MIN_TOOL_CALLS}–${ToolConfigManager.MAX_TOOL_CALLS_LIMIT}"
                } else {
                    "Enter a number between ${ToolConfigManager.MIN_TOOL_CALLS} and ${ToolConfigManager.MAX_TOOL_CALLS_LIMIT}"
                }
            )
        },
        isError = !inRange && text.isNotEmpty(),
        singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
        modifier = Modifier.fillMaxWidth(),
        colors = toolsFieldColors()
    )
}

@Composable
private fun PluginToggleRow(
    title: String,
    description: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(text = title, style = MaterialTheme.typography.bodyLarge)
            Text(
                text = description,
                style = MaterialTheme.typography.bodySmall,
                color = TextSecondary
            )
        }
        Spacer(modifier = Modifier.width(12.dp))
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            colors = SwitchDefaults.colors(
                checkedThumbColor = AccentGreen,
                checkedTrackColor = AccentGreen.copy(alpha = 0.5f),
                uncheckedThumbColor = Color.Gray,
                uncheckedTrackColor = Color.Gray.copy(alpha = 0.5f),
                uncheckedBorderColor = Color.Gray
            )
        )
    }
}

@Composable
private fun PolicyOption(
    label: String,
    description: String,
    selected: Boolean,
    onSelect: () -> Unit
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onSelect)
            .padding(vertical = 2.dp)
    ) {
        RadioButton(
            selected = selected,
            onClick = onSelect,
            colors = RadioButtonDefaults.colors(
                selectedColor = AccentGreen,
                unselectedColor = TextSecondary
            )
        )
        Spacer(modifier = Modifier.width(4.dp))
        Column {
            Text(text = label, style = MaterialTheme.typography.bodyLarge)
            Text(
                text = description,
                style = MaterialTheme.typography.bodySmall,
                color = TextSecondary
            )
        }
    }
}

/** `host` + `headerName`; the secret header value is only ever shown as "••••••". */
@Composable
private fun HostAuthProfileRow(profile: HostAuthProfile, onDelete: () -> Unit) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 4.dp)
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = profile.host.ifBlank { "(no host)" },
                style = MaterialTheme.typography.bodyMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Text(
                text = "${profile.headerName}: ••••••",
                style = MaterialTheme.typography.bodySmall,
                color = TextSecondary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
        IconButton(onClick = onDelete) {
            Icon(
                Icons.Default.Delete,
                contentDescription = "Delete auth profile for ${profile.host}",
                tint = ErrorRed,
                modifier = Modifier.size(20.dp)
            )
        }
    }
}

@Composable
private fun BraveApiKeyDialog(
    hasKey: Boolean,
    onDismiss: () -> Unit,
    onSave: (String) -> Unit
) {
    var apiKey by remember { mutableStateOf("") }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (hasKey) "Update Brave Search API key" else "Add Brave Search API key") },
        text = {
            Column {
                Text(
                    text = "Create a free key at brave.com/search/api. " +
                        "It is stored encrypted on this device.",
                    style = MaterialTheme.typography.bodySmall,
                    color = TextSecondary
                )
                Spacer(modifier = Modifier.height(12.dp))
                OutlinedTextField(
                    value = apiKey,
                    onValueChange = { apiKey = it },
                    label = { Text(if (hasKey) "New API key" else "API key") },
                    placeholder = { Text("BSA…") },
                    singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                    modifier = Modifier.fillMaxWidth(),
                    colors = toolsFieldColors()
                )
            }
        },
        confirmButton = {
            TextButton(onClick = { onSave(apiKey.trim()) }, enabled = apiKey.isNotBlank()) {
                Text("Save", color = AccentGreen)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("Cancel", color = ErrorRed)
            }
        }
    )
}

@Composable
private fun BraveMinIntervalField(
    intervalMs: Int,
    onSetIntervalMs: (Int) -> Unit
) {
    var text by remember(intervalMs) { mutableStateOf(intervalMs.toString()) }

    OutlinedTextField(
        value = text,
        onValueChange = { raw ->
            // Digits only; the stored value is clamped by ToolConfigManager.
            val digits = raw.filter { it.isDigit() }.take(MAX_INTERVAL_DIGITS)
            text = digits
            digits.toIntOrNull()?.let(onSetIntervalMs)
        },
        label = { Text("Delay between Brave searches (ms)") },
        supportingText = {
            Text(
                "${ToolConfigManager.MIN_BRAVE_MIN_INTERVAL_MS}–" +
                    "${ToolConfigManager.MAX_BRAVE_MIN_INTERVAL_MS} ms. " +
                    "Default ${ToolConfigManager.DEFAULT_BRAVE_MIN_INTERVAL_MS} ms " +
                    "(Brave's free plan allows one search per second).",
                style = MaterialTheme.typography.bodySmall,
                color = TextSecondary
            )
        },
        singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
        modifier = Modifier.fillMaxWidth(),
        colors = toolsFieldColors()
    )
}

@Composable
private fun HostAuthProfileDialog(
    onDismiss: () -> Unit,
    onSave: (host: String, headerName: String, headerValue: String) -> Unit
) {
    var host by remember { mutableStateOf("") }
    var headerName by remember { mutableStateOf("Authorization") }
    var headerValue by remember { mutableStateOf("") }
    val canSave = host.isNotBlank() && headerName.isNotBlank() && headerValue.isNotBlank()

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Add auth profile") },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState())
            ) {
                Text(
                    text = "Attached automatically to requests for this host — the model never " +
                        "sees or needs the secret. Stored encrypted.",
                    style = MaterialTheme.typography.bodySmall,
                    color = TextSecondary
                )
                Spacer(modifier = Modifier.height(12.dp))
                OutlinedTextField(
                    value = host,
                    onValueChange = { host = it },
                    label = { Text("Host") },
                    placeholder = { Text("www.wandub.com") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                    modifier = Modifier.fillMaxWidth(),
                    colors = toolsFieldColors()
                )
                Spacer(modifier = Modifier.height(8.dp))
                OutlinedTextField(
                    value = headerName,
                    onValueChange = { headerName = it },
                    label = { Text("Header name") },
                    placeholder = { Text("Authorization") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                    colors = toolsFieldColors()
                )
                Spacer(modifier = Modifier.height(8.dp))
                OutlinedTextField(
                    value = headerValue,
                    onValueChange = { headerValue = it },
                    label = { Text("Header value") },
                    placeholder = { Text("Bearer …") },
                    singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                    modifier = Modifier.fillMaxWidth(),
                    colors = toolsFieldColors()
                )
            }
        },
        confirmButton = {
            TextButton(onClick = { onSave(host, headerName, headerValue) }, enabled = canSave) {
                Text("Save", color = AccentGreen)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("Cancel", color = ErrorRed)
            }
        }
    )
}

@Composable
private fun toolsFieldColors() = OutlinedTextFieldDefaults.colors(
    focusedBorderColor = AccentGreen,
    cursorColor = AccentGreen,
    focusedLabelColor = AccentGreen
)

/** Keeps the interval field small: 10000 is the maximum, so 5 digits suffice. */
private const val MAX_INTERVAL_DIGITS = 5
