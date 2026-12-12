package com.slothspeak.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.slothspeak.mcp.McpToolNaming
import com.slothspeak.tools.ToolConfirmationDecision
import com.slothspeak.tools.ToolConfirmationKind
import com.slothspeak.tools.ToolConfirmationRequest
import com.slothspeak.ui.theme.AccentGreen
import com.slothspeak.ui.theme.ErrorRed
import com.slothspeak.ui.theme.PureBlack
import com.slothspeak.ui.theme.PureWhite
import com.slothspeak.ui.theme.SurfaceVariant
import com.slothspeak.ui.theme.TextSecondary

private val WRITE_METHODS = setOf("POST", "PUT", "PATCH", "DELETE")

/**
 * Asks the user to approve a tool side effect before it leaves the device. Three flows share
 * this dialog:
 *
 * - [ToolConfirmationKind.HTTP_WRITE]: method, full URL, redacted headers, body preview and
 *   four decisions ordered from narrowest to broadest scope.
 * - [ToolConfirmationKind.CONVERSATION_READ]: always asks before a full past conversation is
 *   exposed to the model; only *Allow once* and *Deny* are offered, because memory consent must
 *   never be persisted.
 * - [ToolConfirmationKind.MCP_TOOL]: server name, raw tool name, host, optional server-reported
 *   read-only/destructive hints, redacted arguments JSON preview, and four decisions ordered from
 *   narrowest (*Allow once*) to broadest (*Always allow server*).
 *
 * Fails closed: dismissing the dialog (back gesture, tap outside) answers
 * [ToolConfirmationDecision.DENY].
 */
@Composable
fun ToolConfirmationDialog(
    request: ToolConfirmationRequest,
    onDecision: (ToolConfirmationDecision) -> Unit
) {
    val monospace = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace)

    AlertDialog(
        onDismissRequest = { onDecision(ToolConfirmationDecision.DENY) },
        title = {
            Text(
                when (request.kind) {
                    ToolConfirmationKind.HTTP_WRITE -> "Allow HTTP ${request.method}?"
                    ToolConfirmationKind.CONVERSATION_READ ->
                        request.title ?: "Read a past conversation?"
                    ToolConfirmationKind.MCP_TOOL ->
                        request.title ?: "Allow MCP tool?"
                }
            )
        },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                when (request.kind) {
                    ToolConfirmationKind.CONVERSATION_READ -> {
                        ConversationReadConfirmationContent(
                            request = request,
                            onDecision = onDecision
                        )
                    }
                    ToolConfirmationKind.HTTP_WRITE -> {
                        HttpWriteConfirmationContent(
                            request = request,
                            monospace = monospace,
                            onDecision = onDecision
                        )
                    }
                    ToolConfirmationKind.MCP_TOOL -> {
                        McpToolConfirmationContent(
                            request = request,
                            monospace = monospace,
                            onDecision = onDecision
                        )
                    }
                }
            }
        },
        confirmButton = {},
        dismissButton = {}
    )
}

@Composable
private fun ConversationReadConfirmationContent(
    request: ToolConfirmationRequest,
    onDecision: (ToolConfirmationDecision) -> Unit
) {
    Text(
        text = request.message
            ?: "The assistant wants to read a full past conversation. " +
                "Only the memory summary is available to it without your approval.",
        style = MaterialTheme.typography.bodySmall,
        color = TextSecondary
    )
    request.details.forEach { (label, value) ->
        Row(modifier = Modifier.fillMaxWidth()) {
            Text(
                text = label,
                style = MaterialTheme.typography.bodySmall,
                color = TextSecondary,
                modifier = Modifier.width(120.dp)
            )
            Text(
                text = value,
                style = MaterialTheme.typography.bodyLarge,
                color = PureWhite,
                modifier = Modifier.weight(1f)
            )
        }
    }
    Spacer(modifier = Modifier.height(4.dp))
    Button(
        onClick = { onDecision(ToolConfirmationDecision.ALLOW_ONCE) },
        modifier = Modifier.fillMaxWidth(),
        colors = ButtonDefaults.buttonColors(containerColor = AccentGreen, contentColor = PureBlack)
    ) {
        Text("Allow once")
    }
    Button(
        onClick = { onDecision(ToolConfirmationDecision.DENY) },
        modifier = Modifier.fillMaxWidth(),
        colors = ButtonDefaults.buttonColors(containerColor = ErrorRed, contentColor = PureWhite)
    ) {
        Text("Deny", fontWeight = FontWeight.SemiBold)
    }
}

@Composable
private fun HttpWriteConfirmationContent(
    request: ToolConfirmationRequest,
    monospace: TextStyle,
    onDecision: (ToolConfirmationDecision) -> Unit
) {
    // Method pill + full target URL
    Row(verticalAlignment = Alignment.CenterVertically) {
        MethodBadge(method = request.method)
        Spacer(modifier = Modifier.width(8.dp))
        Text(
            text = request.url,
            style = monospace,
            color = PureWhite,
            modifier = Modifier.weight(1f)
        )
    }
    Text(
        text = "The assistant wants to send this request from your device. " +
            "Saved credentials are shown as ••••••.",
        style = MaterialTheme.typography.bodySmall,
        color = TextSecondary
    )

    // Headers — secrets are already redacted by the plugin
    if (request.headers.isNotEmpty()) {
        SectionLabel("Headers")
        request.headers.forEach { (name, value) ->
            Row(modifier = Modifier.fillMaxWidth()) {
                Text(
                    text = name,
                    style = MaterialTheme.typography.bodySmall,
                    color = TextSecondary,
                    modifier = Modifier.width(120.dp)
                )
                Text(
                    text = value,
                    style = monospace,
                    color = PureWhite,
                    modifier = Modifier.weight(1f)
                )
            }
        }
    }

    // Body preview
    if (!request.bodyPreview.isNullOrBlank()) {
        SectionLabel("Body")
        Surface(
            color = SurfaceVariant,
            shape = RoundedCornerShape(8.dp),
            modifier = Modifier.fillMaxWidth()
        ) {
            Text(
                text = request.bodyPreview,
                style = monospace,
                color = PureWhite,
                maxLines = 12,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(8.dp)
            )
        }
    }

    Spacer(modifier = Modifier.height(4.dp))

    // Decisions, narrowest scope first; broad/destructive ones are visually distinct.
    Button(
        onClick = { onDecision(ToolConfirmationDecision.ALLOW_ONCE) },
        modifier = Modifier.fillMaxWidth(),
        colors = ButtonDefaults.buttonColors(containerColor = AccentGreen, contentColor = PureBlack)
    ) {
        Text("Allow once")
    }
    OutlinedButton(
        onClick = { onDecision(ToolConfirmationDecision.ALWAYS_ALLOW_HOST) },
        modifier = Modifier.fillMaxWidth(),
        border = BorderStroke(1.dp, AccentGreen),
        colors = ButtonDefaults.outlinedButtonColors(contentColor = AccentGreen)
    ) {
        Text(
            text = "Always allow ${request.host}",
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
    TextButton(
        onClick = { onDecision(ToolConfirmationDecision.ALWAYS_ALLOW_ALL) },
        modifier = Modifier.fillMaxWidth(),
        colors = ButtonDefaults.textButtonColors(contentColor = TextSecondary)
    ) {
        Text(
            text = "Always allow all HTTP writes",
            style = MaterialTheme.typography.bodySmall
        )
    }
    Button(
        onClick = { onDecision(ToolConfirmationDecision.DENY) },
        modifier = Modifier.fillMaxWidth(),
        colors = ButtonDefaults.buttonColors(containerColor = ErrorRed, contentColor = PureWhite)
    ) {
        Text("Deny", fontWeight = FontWeight.SemiBold)
    }
}

@Composable
private fun McpToolConfirmationContent(
    request: ToolConfirmationRequest,
    monospace: TextStyle,
    onDecision: (ToolConfirmationDecision) -> Unit
) {
    val parsed = McpToolNaming.parseExposedName(request.toolName)
    val serverLabel = request.mcpServerName?.trim()?.ifBlank { null }
        ?: parsed?.serverSlug
        ?: "MCP server"
    val toolLabel = request.mcpRawToolName?.trim()?.ifBlank { null }
        ?: parsed?.toolName
        ?: request.toolName.ifBlank { "tool" }

    Text(
        text = request.message
            ?: "The assistant wants to call \"$toolLabel\" on MCP server \"$serverLabel\".",
        style = MaterialTheme.typography.bodySmall,
        color = TextSecondary
    )

    if (request.mcpDestructiveHint == true || request.mcpReadOnlyHint == true) {
        Row(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            if (request.mcpDestructiveHint == true) {
                HintBadge(label = "Destructive", tint = ErrorRed)
            }
            if (request.mcpReadOnlyHint == true) {
                HintBadge(label = "Read-only", tint = AccentGreen)
            }
        }
    }

    DetailRow(label = "Server", value = serverLabel, valueStyle = MaterialTheme.typography.bodyMedium)
    DetailRow(label = "Tool", value = toolLabel, valueStyle = monospace)
    if (request.host.isNotBlank()) {
        DetailRow(label = "Host", value = request.host, valueStyle = monospace)
    }

    if (!request.bodyPreview.isNullOrBlank()) {
        SectionLabel("Arguments")
        Surface(
            color = SurfaceVariant,
            shape = RoundedCornerShape(8.dp),
            modifier = Modifier.fillMaxWidth()
        ) {
            Text(
                text = request.bodyPreview,
                style = monospace,
                color = PureWhite,
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 180.dp)
                    .verticalScroll(rememberScrollState())
                    .padding(8.dp)
            )
        }
    }

    Spacer(modifier = Modifier.height(4.dp))

    // Decisions ordered narrowest → broadest, matching HTTP write confirmation.
    Button(
        onClick = { onDecision(ToolConfirmationDecision.ALLOW_ONCE) },
        modifier = Modifier.fillMaxWidth(),
        colors = ButtonDefaults.buttonColors(containerColor = AccentGreen, contentColor = PureBlack)
    ) {
        Text("Allow once")
    }
    OutlinedButton(
        onClick = { onDecision(ToolConfirmationDecision.ALWAYS_ALLOW_TOOL) },
        modifier = Modifier.fillMaxWidth(),
        border = BorderStroke(1.dp, AccentGreen),
        colors = ButtonDefaults.outlinedButtonColors(contentColor = AccentGreen)
    ) {
        Text(
            text = "Always allow $toolLabel",
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
    TextButton(
        onClick = { onDecision(ToolConfirmationDecision.ALWAYS_ALLOW_SERVER) },
        modifier = Modifier.fillMaxWidth(),
        colors = ButtonDefaults.textButtonColors(contentColor = TextSecondary)
    ) {
        Text(
            text = "Always allow $serverLabel",
            style = MaterialTheme.typography.bodySmall,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
    Button(
        onClick = { onDecision(ToolConfirmationDecision.DENY) },
        modifier = Modifier.fillMaxWidth(),
        colors = ButtonDefaults.buttonColors(containerColor = ErrorRed, contentColor = PureWhite)
    ) {
        Text("Deny", fontWeight = FontWeight.SemiBold)
    }
}

@Composable
private fun DetailRow(label: String, value: String, valueStyle: TextStyle) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodySmall,
            color = TextSecondary,
            modifier = Modifier.width(80.dp)
        )
        Text(
            text = value,
            style = valueStyle,
            color = PureWhite,
            modifier = Modifier.weight(1f)
        )
    }
}

@Composable
private fun HintBadge(label: String, tint: Color) {
    Surface(
        shape = RoundedCornerShape(6.dp),
        color = tint.copy(alpha = 0.18f)
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            fontWeight = FontWeight.SemiBold,
            color = tint,
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp)
        )
    }
}

/** Compact coloured pill for the HTTP method; write methods are tinted like a warning. */
@Composable
private fun MethodBadge(method: String) {
    val tint = if (method in WRITE_METHODS) ErrorRed else AccentGreen
    Surface(
        shape = RoundedCornerShape(6.dp),
        color = tint.copy(alpha = 0.18f)
    ) {
        Text(
            text = method,
            style = MaterialTheme.typography.labelLarge,
            fontWeight = FontWeight.Bold,
            color = tint,
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp)
        )
    }
}

@Composable
private fun SectionLabel(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.labelLarge,
        color = AccentGreen
    )
}
