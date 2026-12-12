package com.slothspeak.ui.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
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
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.slothspeak.data.McpServerUiState
import com.slothspeak.data.SecretUpdate
import com.slothspeak.mcp.McpApprovalPolicy
import com.slothspeak.mcp.McpAuthType
import com.slothspeak.mcp.McpClient
import com.slothspeak.mcp.McpToolDescriptor
import com.slothspeak.tools.hostOf
import com.slothspeak.ui.theme.AccentGreen
import com.slothspeak.ui.theme.ErrorRed
import com.slothspeak.ui.theme.PureWhite
import com.slothspeak.ui.theme.SurfaceVariant
import com.slothspeak.ui.theme.TextSecondary
import com.slothspeak.viewmodel.McpDiscoveryUiState
import com.slothspeak.viewmodel.McpServerDraft
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/**
 * Add / Edit dialog for an external MCP server.
 *
 * Never receives or renders a saved auth secret: [McpServerUiState.hasSecret] only tells the user
 * whether a secret is already stored encrypted so leaving the field blank preserves it.
 *
 * Mirrors [MemoryEditDialog]: the dialog supplies the window while the pixels live in
 * [McpServerDialogSurface] and [McpServerDialogContent], allowing Roborazzi screenshot tests to
 * render the exact dialog content directly without hitting Robolectric's Compose clock-idling
 * hang for `OutlinedTextField` inside a dialog window.
 */
@Composable
fun McpServerDialog(
    server: McpServerUiState?,
    discoveryState: McpDiscoveryUiState,
    onDismiss: () -> Unit,
    onTestAndDiscover: (
        serverId: String?,
        endpointUrl: String,
        authType: McpAuthType,
        customHeaderName: String,
        secretInput: String,
        useSavedSecretIfBlank: Boolean
    ) -> Unit,
    onResetDiscovery: () -> Unit,
    onSave: (McpServerDraft) -> Unit
) {
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        McpServerDialogSurface {
            McpServerDialogContent(
                server = server,
                discoveryState = discoveryState,
                onDismiss = onDismiss,
                onTestAndDiscover = onTestAndDiscover,
                onResetDiscovery = onResetDiscovery,
                onSave = onSave
            )
        }
    }
}

/** Material dialog chrome (shape, container color, elevation, padding) for [McpServerDialog]. */
@Composable
internal fun McpServerDialogSurface(content: @Composable ColumnScope.() -> Unit) {
    Surface(
        shape = MaterialTheme.shapes.extraLarge,
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        tonalElevation = 6.dp,
        modifier = Modifier
            .padding(horizontal = 16.dp, vertical = 24.dp)
            .widthIn(min = 280.dp, max = 560.dp)
            .fillMaxWidth()
    ) {
        Column(modifier = Modifier.padding(24.dp), content = content)
    }
}

/** Body and action bar for [McpServerDialog]. */
@Composable
internal fun ColumnScope.McpServerDialogContent(
    server: McpServerUiState?,
    discoveryState: McpDiscoveryUiState,
    onDismiss: () -> Unit,
    onTestAndDiscover: (
        serverId: String?,
        endpointUrl: String,
        authType: McpAuthType,
        customHeaderName: String,
        secretInput: String,
        useSavedSecretIfBlank: Boolean
    ) -> Unit,
    onResetDiscovery: () -> Unit,
    onSave: (McpServerDraft) -> Unit
) {
    val isEditing = server != null
    var displayName by remember(server?.id) { mutableStateOf(server?.displayName.orEmpty()) }
    var endpointUrl by remember(server?.id) { mutableStateOf(server?.endpointUrl.orEmpty()) }
    var authType by remember(server?.id) { mutableStateOf(server?.authType ?: McpAuthType.NONE) }
    var customHeaderName by remember(server?.id) {
        mutableStateOf(server?.customHeaderName.orEmpty().ifBlank { DEFAULT_CUSTOM_HEADER_NAME })
    }
    var secretInput by remember(server?.id) { mutableStateOf("") }
    var secretVisible by remember(server?.id) { mutableStateOf(false) }
    var clearSavedSecret by remember(server?.id) { mutableStateOf(false) }
    var approvalPolicy by remember(server?.id) {
        mutableStateOf(server?.approvalPolicy ?: McpApprovalPolicy.ASK_ALL)
    }
    var disabledTools by remember(server?.id) {
        mutableStateOf(server?.disabledTools ?: emptySet())
    }
    var clearAlwaysAllowed by remember(server?.id) { mutableStateOf(false) }

    val endpointUrlValid = isValidMcpEndpointUrl(endpointUrl)
    val customHeaderNameValidationError = if (authType == McpAuthType.CUSTOM_HEADER) {
        customHeaderNameError(customHeaderName)
    } else {
        null
    }
    val customHeaderValid = authType != McpAuthType.CUSTOM_HEADER ||
        (customHeaderName.isNotBlank() && customHeaderNameValidationError == null)
    val canTest = endpointUrlValid && customHeaderValid && discoveryState !is McpDiscoveryUiState.Testing
    val canSave = displayName.isNotBlank() && endpointUrlValid && customHeaderValid
    val hasEffectiveSavedSecret = server?.hasSecret == true && !clearSavedSecret
    val endpointChanged = server != null && endpointUrl.trim() != server.endpointUrl
    val savedAlwaysAllowedTools = server?.alwaysAllowedTools.orEmpty()

    val discoveredInDialog = (discoveryState as? McpDiscoveryUiState.Success)?.tools
    val effectiveTools = discoveredInDialog ?: if (endpointChanged) {
        emptyList()
    } else {
        server?.discoveredTools.orEmpty()
    }

    // Cancels any in-flight probe (and clears a finished result) as soon as the endpoint or auth
    // inputs change, so tools discovered for the previous endpoint never attach to the new one.
    fun resetDiscoveryIfActive() {
        if (discoveryState !is McpDiscoveryUiState.Idle) {
            onResetDiscovery()
        }
    }

    Text(
        text = if (isEditing) "Edit ${server?.displayName?.ifBlank { "MCP server" }}" else "Add MCP server",
        style = MaterialTheme.typography.headlineSmall,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis
    )
    Spacer(modifier = Modifier.height(12.dp))

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .weight(1f, fill = false)
            .heightIn(max = 560.dp)
            .verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
                OutlinedTextField(
                    value = displayName,
                    onValueChange = { displayName = it },
                    label = { Text("Display name") },
                    placeholder = { Text("e.g. GitHub") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                    colors = mcpFieldColors()
                )

                OutlinedTextField(
                    value = endpointUrl,
                    onValueChange = {
                        endpointUrl = it
                        resetDiscoveryIfActive()
                    },
                    label = { Text("Endpoint URL") },
                    placeholder = { Text("https://mcp.example.com/mcp") },
                    supportingText = if (endpointUrl.isNotBlank() && !endpointUrlValid) {
                        { Text("Enter a valid https:// or http:// URL", color = ErrorRed) }
                    } else {
                        null
                    },
                    isError = endpointUrl.isNotBlank() && !endpointUrlValid,
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag(MCP_ENDPOINT_URL_TEST_TAG),
                    colors = mcpFieldColors()
                )

                // ---- Authentication ----
                Text(
                    text = "Authentication",
                    style = MaterialTheme.typography.titleSmall,
                    modifier = Modifier.padding(top = 4.dp)
                )

                Column {
                    McpRadioRow(
                        label = "None",
                        description = null,
                        selected = authType == McpAuthType.NONE,
                        onSelect = {
                            if (authType != McpAuthType.NONE) {
                                authType = McpAuthType.NONE
                                secretInput = ""
                                clearSavedSecret = false
                                resetDiscoveryIfActive()
                            }
                        }
                    )
                    McpRadioRow(
                        label = "Bearer token",
                        description = null,
                        selected = authType == McpAuthType.BEARER,
                        onSelect = {
                            if (authType != McpAuthType.BEARER) {
                                authType = McpAuthType.BEARER
                                resetDiscoveryIfActive()
                            }
                        }
                    )
                    McpRadioRow(
                        label = "Custom header",
                        description = null,
                        selected = authType == McpAuthType.CUSTOM_HEADER,
                        onSelect = {
                            if (authType != McpAuthType.CUSTOM_HEADER) {
                                authType = McpAuthType.CUSTOM_HEADER
                                resetDiscoveryIfActive()
                            }
                        }
                    )
                }

                if (authType == McpAuthType.CUSTOM_HEADER) {
                    OutlinedTextField(
                        value = customHeaderName,
                        onValueChange = {
                            customHeaderName = it
                            resetDiscoveryIfActive()
                        },
                        label = { Text("Header name") },
                        placeholder = { Text("X-API-Key") },
                        isError = customHeaderName.isBlank() || customHeaderNameValidationError != null,
                        supportingText = when {
                            customHeaderName.isBlank() -> {
                                { Text("Header name is required", color = ErrorRed) }
                            }
                            customHeaderNameValidationError != null -> {
                                { Text(customHeaderNameValidationError, color = ErrorRed) }
                            }
                            else -> null
                        },
                        singleLine = true,
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag(MCP_CUSTOM_HEADER_NAME_TEST_TAG),
                        colors = mcpFieldColors()
                    )
                }

                if (authType == McpAuthType.BEARER || authType == McpAuthType.CUSTOM_HEADER) {
                    val secretLabel = if (authType == McpAuthType.BEARER) "Bearer token" else "Header value"
                    val secretPlaceholder = when {
                        hasEffectiveSavedSecret -> "Saved — leave blank to keep"
                        authType == McpAuthType.BEARER -> "Enter token"
                        else -> "Enter header value"
                    }
                    OutlinedTextField(
                        value = secretInput,
                        onValueChange = {
                            secretInput = it
                            if (it.isNotBlank()) clearSavedSecret = false
                            resetDiscoveryIfActive()
                        },
                        label = { Text(secretLabel) },
                        placeholder = { Text(secretPlaceholder) },
                        supportingText = when {
                            hasEffectiveSavedSecret && secretInput.isBlank() -> {
                                {
                                    Text(
                                        "Encrypted secret saved. Leave blank to keep existing.",
                                        color = TextSecondary
                                    )
                                }
                            }
                            clearSavedSecret && secretInput.isBlank() -> {
                                {
                                    Text(
                                        "Saved secret will be cleared when you save.",
                                        color = ErrorRed
                                    )
                                }
                            }
                            else -> null
                        },
                        singleLine = true,
                        visualTransformation = if (secretVisible) {
                            VisualTransformation.None
                        } else {
                            PasswordVisualTransformation()
                        },
                        trailingIcon = {
                            IconButton(onClick = { secretVisible = !secretVisible }) {
                                Icon(
                                    imageVector = if (secretVisible) {
                                        Icons.Default.VisibilityOff
                                    } else {
                                        Icons.Default.Visibility
                                    },
                                    contentDescription = if (secretVisible) "Hide secret" else "Show secret",
                                    tint = TextSecondary
                                )
                            }
                        },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                        modifier = Modifier.fillMaxWidth(),
                        colors = mcpFieldColors()
                    )

                    if (server?.hasSecret == true && secretInput.isBlank()) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.End
                        ) {
                            if (!clearSavedSecret) {
                                TextButton(
                                    onClick = {
                                        clearSavedSecret = true
                                        resetDiscoveryIfActive()
                                    }
                                ) {
                                    Text(
                                        "Clear saved secret",
                                        color = ErrorRed,
                                        style = MaterialTheme.typography.bodySmall
                                    )
                                }
                            } else {
                                TextButton(
                                    onClick = {
                                        clearSavedSecret = false
                                        resetDiscoveryIfActive()
                                    }
                                ) {
                                    Text(
                                        "Keep saved secret",
                                        color = AccentGreen,
                                        style = MaterialTheme.typography.bodySmall
                                    )
                                }
                            }
                        }
                    }
                }

                // ---- Approval policy ----
                Text(
                    text = "Approval policy",
                    style = MaterialTheme.typography.titleSmall,
                    modifier = Modifier.padding(top = 4.dp)
                )

                Column {
                    McpRadioRow(
                        label = "Ask before every tool call",
                        description = "Prompt before running any tool on this server.",
                        selected = approvalPolicy == McpApprovalPolicy.ASK_ALL,
                        onSelect = { approvalPolicy = McpApprovalPolicy.ASK_ALL }
                    )
                    McpRadioRow(
                        label = "Ask unless marked read-only",
                        description = "Skip prompts only when the server marks a tool read-only and not destructive.",
                        selected = approvalPolicy == McpApprovalPolicy.ASK_WRITES,
                        onSelect = { approvalPolicy = McpApprovalPolicy.ASK_WRITES }
                    )
                    McpRadioRow(
                        label = "Always allow",
                        description = "Not recommended",
                        descriptionColor = ErrorRed,
                        selected = approvalPolicy == McpApprovalPolicy.ALWAYS_ALLOW,
                        onSelect = { approvalPolicy = McpApprovalPolicy.ALWAYS_ALLOW }
                    )
                }

                // ---- Test & discover tools ----
                OutlinedButton(
                    onClick = {
                        onTestAndDiscover(
                            server?.id,
                            endpointUrl,
                            authType,
                            customHeaderName,
                            secretInput,
                            !clearSavedSecret
                        )
                    },
                    enabled = canTest,
                    colors = ButtonDefaults.outlinedButtonColors(contentColor = AccentGreen),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    if (discoveryState is McpDiscoveryUiState.Testing) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(16.dp),
                            strokeWidth = 2.dp,
                            color = AccentGreen
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text("Discovering tools…")
                    } else {
                        Icon(
                            Icons.Default.Refresh,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text("Test & discover tools")
                    }
                }

                McpDiscoveryStatusBanner(discoveryState = discoveryState)

                // ---- Discovered tools list ----
                if (effectiveTools.isNotEmpty()) {
                    HorizontalDivider(color = SurfaceVariant)
                    val enabledCount = effectiveTools.count { it.name !in disabledTools }
                    Text(
                        text = "Discovered tools ($enabledCount/${effectiveTools.size} enabled)",
                        style = MaterialTheme.typography.titleSmall
                    )
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        effectiveTools.forEach { tool ->
                            val isToolEnabled = tool.name !in disabledTools
                            McpDiscoveredToolRow(
                                tool = tool,
                                enabled = isToolEnabled,
                                onToggle = { nextEnabled ->
                                    disabledTools = if (nextEnabled) {
                                        disabledTools - tool.name
                                    } else {
                                        disabledTools + tool.name
                                    }
                                }
                            )
                        }
                    }
                }

                // ---- Reset always-allowed tools ----
                if (server != null && savedAlwaysAllowedTools.isNotEmpty()) {
                    HorizontalDivider(color = SurfaceVariant)
                    if (endpointChanged) {
                        Text(
                            text = "Endpoint changed — saved always-allowed tools will be cleared when you save.",
                            style = MaterialTheme.typography.bodySmall,
                            color = TextSecondary
                        )
                    } else if (!clearAlwaysAllowed) {
                        OutlinedButton(
                            onClick = { clearAlwaysAllowed = true },
                            border = BorderStroke(1.dp, ErrorRed),
                            colors = ButtonDefaults.outlinedButtonColors(contentColor = ErrorRed),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text(
                                text = "Reset always-allowed tools (${savedAlwaysAllowedTools.size})",
                                color = ErrorRed
                            )
                        }
                    } else {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text(
                                text = "Always-allowed tools will be cleared when you save.",
                                style = MaterialTheme.typography.bodySmall,
                                color = ErrorRed,
                                modifier = Modifier.weight(1f)
                            )
                            TextButton(onClick = { clearAlwaysAllowed = false }) {
                                Text(
                                    text = "Undo",
                                    color = AccentGreen,
                                    style = MaterialTheme.typography.bodySmall
                                )
                            }
                        }
                    }
                }
            }

    Spacer(modifier = Modifier.height(16.dp))

    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.End
    ) {
        TextButton(onClick = onDismiss) {
            Text("Cancel", color = ErrorRed)
        }
        Spacer(modifier = Modifier.width(8.dp))
        TextButton(
            onClick = {
                val secretUpdate = when {
                    authType == McpAuthType.NONE -> SecretUpdate.Clear
                    secretInput.isNotBlank() -> SecretUpdate.Set(secretInput.trim())
                    clearSavedSecret -> SecretUpdate.Clear
                    else -> SecretUpdate.KeepExisting
                }
                onSave(
                    McpServerDraft(
                        serverId = server?.id,
                        displayName = displayName.trim(),
                        endpointUrl = endpointUrl.trim(),
                        authType = authType,
                        customHeaderName = if (authType == McpAuthType.CUSTOM_HEADER) {
                            customHeaderName.trim()
                        } else {
                            ""
                        },
                        secretUpdate = secretUpdate,
                        approvalPolicy = approvalPolicy,
                        disabledTools = disabledTools,
                        discoveredTools = discoveredInDialog,
                        clearAlwaysAllowedTools = clearAlwaysAllowed
                    )
                )
            },
            enabled = canSave
        ) {
            Text("Save", color = if (canSave) AccentGreen else TextSecondary)
        }
    }
}

@Composable
private fun McpDiscoveryStatusBanner(discoveryState: McpDiscoveryUiState) {
    when (discoveryState) {
        McpDiscoveryUiState.Idle, McpDiscoveryUiState.Testing -> Unit
        is McpDiscoveryUiState.Success -> {
            val serverName = buildString {
                if (discoveryState.serverInfo.name.isNotBlank()) {
                    append(discoveryState.serverInfo.name)
                    if (discoveryState.serverInfo.version.isNotBlank()) {
                        append(" ")
                        append(discoveryState.serverInfo.version)
                    }
                }
            }
            val toolWord = if (discoveryState.tools.size == 1) "tool" else "tools"
            val summary = if (serverName.isNotBlank()) {
                "Connected to $serverName · ${discoveryState.tools.size} $toolWord discovered"
            } else {
                "Connected · ${discoveryState.tools.size} $toolWord discovered"
            }
            Surface(
                color = AccentGreen.copy(alpha = 0.14f),
                shape = RoundedCornerShape(8.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.padding(10.dp)) {
                    Text(
                        text = summary,
                        style = MaterialTheme.typography.bodySmall,
                        color = AccentGreen,
                        fontWeight = FontWeight.Medium
                    )
                    if (discoveryState.truncated) {
                        Spacer(modifier = Modifier.height(2.dp))
                        Text(
                            text = "Tool list capped at ${McpClient.MAX_DISCOVERED_TOOLS} tools.",
                            style = MaterialTheme.typography.bodySmall,
                            color = TextSecondary
                        )
                    }
                }
            }
        }
        is McpDiscoveryUiState.Error -> {
            Surface(
                color = ErrorRed.copy(alpha = 0.14f),
                shape = RoundedCornerShape(8.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(
                    text = discoveryState.message,
                    style = MaterialTheme.typography.bodySmall,
                    color = ErrorRed,
                    modifier = Modifier.padding(10.dp)
                )
            }
        }
    }
}

@Composable
private fun McpDiscoveredToolRow(
    tool: McpToolDescriptor,
    enabled: Boolean,
    onToggle: (Boolean) -> Unit
) {
    val isReadOnly = tool.annotations?.readOnlyHint == true
    val isDestructive = tool.annotations?.destructiveHint == true

    Surface(
        color = SurfaceVariant,
        shape = RoundedCornerShape(8.dp),
        modifier = Modifier.fillMaxWidth()
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 10.dp, vertical = 8.dp)
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = tool.name,
                    style = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace),
                    color = PureWhite,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                if (isReadOnly || isDestructive) {
                    Spacer(modifier = Modifier.height(3.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        if (isReadOnly) {
                            ToolAnnotationTag(label = "read-only", tint = AccentGreen)
                        }
                        if (isDestructive) {
                            ToolAnnotationTag(label = "destructive", tint = ErrorRed)
                        }
                    }
                }
                if (tool.description.isNotBlank()) {
                    Spacer(modifier = Modifier.height(2.dp))
                    Text(
                        text = tool.description,
                        style = MaterialTheme.typography.bodySmall,
                        color = TextSecondary,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
            Spacer(modifier = Modifier.width(8.dp))
            Switch(
                checked = enabled,
                onCheckedChange = onToggle,
                modifier = Modifier.semantics { contentDescription = "Toggle ${tool.name}" },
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
}

@Composable
private fun ToolAnnotationTag(label: String, tint: Color) {
    Surface(
        shape = RoundedCornerShape(4.dp),
        color = tint.copy(alpha = 0.18f)
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = tint,
            fontWeight = FontWeight.Medium,
            modifier = Modifier.padding(horizontal = 6.dp, vertical = 1.dp)
        )
    }
}

@Composable
private fun McpRadioRow(
    label: String,
    description: String?,
    selected: Boolean,
    onSelect: () -> Unit,
    descriptionColor: Color = TextSecondary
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
            Text(text = label, style = MaterialTheme.typography.bodyMedium, color = PureWhite)
            if (!description.isNullOrBlank()) {
                Text(
                    text = description,
                    style = MaterialTheme.typography.bodySmall,
                    color = descriptionColor
                )
            }
        }
    }
}

@Composable
private fun mcpFieldColors() = OutlinedTextFieldDefaults.colors(
    focusedBorderColor = AccentGreen,
    cursorColor = AccentGreen,
    focusedLabelColor = AccentGreen
)

/**
 * Mirrors `McpClient.HEADER_NAME_TOKEN_REGEX`: RFC 9110 §5.6.2 HTTP field-name `tchar` token.
 */
private val MCP_HEADER_NAME_TOKEN_REGEX = Regex("^[!#$%&'*+\\-.^_`|~0-9A-Za-z]+$")

/**
 * Mirrors `McpClient.RESERVED_AUTH_HEADER_NAMES`: transport and MCP protocol headers a custom auth
 * header must never override.
 */
private val MCP_RESERVED_HEADER_NAMES = setOf(
    "accept",
    "content-type",
    "content-length",
    "transfer-encoding",
    "host",
    "connection",
    "mcp-session-id",
    "mcp-protocol-version"
)

/**
 * Returns a user-facing error for a custom auth header name, or `null` when the name would be
 * accepted by [McpClient]. Blank names are reported separately by the caller as "required".
 *
 * Kept in sync with `McpClient.buildAuthHeader`, which rejects the same names at runtime.
 */
internal fun customHeaderNameError(rawName: String): String? {
    val trimmed = rawName.trim()
    if (trimmed.isEmpty()) return null
    if (!MCP_HEADER_NAME_TOKEN_REGEX.matches(trimmed)) return "Invalid header name"
    if (trimmed.lowercase() in MCP_RESERVED_HEADER_NAMES) {
        return "Reserved HTTP/MCP header name cannot be used"
    }
    return null
}

/** Validates that [rawUrl] is a well-formed `http://` or `https://` URL. */
internal fun isValidMcpEndpointUrl(rawUrl: String): Boolean {
    val trimmed = rawUrl.trim()
    if (trimmed.isEmpty()) return false
    val parsed = trimmed.toHttpUrlOrNull() ?: return false
    return parsed.scheme == "https" || parsed.scheme == "http"
}

/** Extracts a clean display host from an MCP endpoint URL without leaking paths/userinfo. */
internal fun extractMcpHost(endpointUrl: String): String {
    val trimmed = endpointUrl.trim()
    return trimmed.toHttpUrlOrNull()?.host
        ?: hostOf(trimmed)
        ?: trimmed
}

private const val DEFAULT_CUSTOM_HEADER_NAME = "X-API-Key"

/** Test tag for the endpoint URL field. */
internal const val MCP_ENDPOINT_URL_TEST_TAG = "mcpEndpointUrlField"

/** Test tag for the custom auth header name field. */
internal const val MCP_CUSTOM_HEADER_NAME_TEST_TAG = "mcpCustomHeaderNameField"
