package com.slothspeak.ui.components

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Bookmark
import androidx.compose.material.icons.filled.Build
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.Extension
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.Public
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Security
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.slothspeak.harness.HttpCallDetails
import com.slothspeak.harness.McpCallDetails
import com.slothspeak.harness.ToolBlockKind
import com.slothspeak.harness.ToolBlockStatus
import com.slothspeak.harness.TurnBlock
import com.slothspeak.harness.sanitizeHeaders
import com.slothspeak.tools.formatToolArguments
import com.slothspeak.tools.hostOf
import com.slothspeak.ui.theme.AccentGreen
import com.slothspeak.ui.theme.ErrorRed
import com.slothspeak.ui.theme.PureWhite
import com.slothspeak.ui.theme.SurfaceDark
import com.slothspeak.ui.theme.SurfaceVariant
import com.slothspeak.ui.theme.TextSecondary
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.util.Locale

private val AmberWarning = Color(0xFFFFB300)
private val CardCornerRadius = 10.dp
private val DefaultBorderColor = PureWhite.copy(alpha = 0.08f)

/**
 * Renders a [TurnBlock.ToolCall] inline in the activity timeline with type-aware collapsed
 * and expanded views for MCP, HTTP, Web Search, Memory, and general tool calls.
 */
@Composable
fun ToolCallBlockCard(
    block: TurnBlock.ToolCall,
    modifier: Modifier = Modifier,
    initialExpanded: Boolean = false,
    onApprovalClick: (() -> Unit)? = null,
    onOpenUrl: ((String) -> Unit)? = null
) {
    var expanded by remember(block.id) { mutableStateOf(initialExpanded) }
    val isErrorState = block.status == ToolBlockStatus.ERROR || block.isError

    val borderColor = when {
        block.status == ToolBlockStatus.AWAITING_APPROVAL -> AmberWarning
        isErrorState -> ErrorRed.copy(alpha = 0.6f)
        else -> DefaultBorderColor
    }

    val cardClickAction: () -> Unit = {
        if (block.status == ToolBlockStatus.AWAITING_APPROVAL && onApprovalClick != null) {
            onApprovalClick()
        } else {
            expanded = !expanded
        }
    }

    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(CardCornerRadius),
        color = SurfaceVariant,
        border = BorderStroke(1.dp, borderColor)
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            ToolCallCollapsedHeader(
                block = block,
                expanded = expanded,
                onHeaderClick = cardClickAction,
                onToggleExpand = { expanded = !expanded },
                onApprovalClick = onApprovalClick
            )

            AnimatedVisibility(visible = expanded) {
                ToolCallExpandedBody(
                    block = block,
                    onOpenUrl = onOpenUrl
                )
            }
        }
    }
}

@Composable
private fun ToolCallCollapsedHeader(
    block: TurnBlock.ToolCall,
    expanded: Boolean,
    onHeaderClick: () -> Unit,
    onToggleExpand: () -> Unit,
    onApprovalClick: (() -> Unit)?
) {
    val kindIcon = toolKindIcon(block.kind)
    val iconTint = when {
        block.status == ToolBlockStatus.AWAITING_APPROVAL -> AmberWarning
        block.status == ToolBlockStatus.ERROR || block.isError -> ErrorRed
        block.status == ToolBlockStatus.RUNNING -> AccentGreen
        else -> TextSecondary
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onHeaderClick)
            .padding(start = 10.dp, end = 4.dp, top = 8.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(
            imageVector = kindIcon,
            contentDescription = null,
            tint = iconTint,
            modifier = Modifier.size(16.dp)
        )
        Spacer(modifier = Modifier.width(8.dp))

        Column(modifier = Modifier.weight(1f)) {
            when (block.kind) {
                ToolBlockKind.HTTP -> HttpCollapsedTitleRow(block)
                ToolBlockKind.MCP -> McpCollapsedTitleColumn(block)
                else -> DefaultCollapsedTitleColumn(block)
            }
        }

        Spacer(modifier = Modifier.width(6.dp))

        ToolStatusIndicator(
            block = block,
            onApprovalClick = onApprovalClick
        )

        IconButton(
            onClick = onToggleExpand,
            modifier = Modifier.size(28.dp)
        ) {
            Icon(
                imageVector = if (expanded) Icons.Default.KeyboardArrowUp else Icons.Default.KeyboardArrowDown,
                contentDescription = if (expanded) "Collapse tool details" else "Expand tool details",
                tint = TextSecondary,
                modifier = Modifier.size(18.dp)
            )
        }
    }
}

@Composable
private fun HttpCollapsedTitleRow(block: TurnBlock.ToolCall) {
    val method = resolveHttpMethod(block)
    val target = resolveHttpTarget(block)
    val statusCode = block.httpDetails?.statusCode

    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier.fillMaxWidth()
    ) {
        HttpMethodPill(method = method)
        Spacer(modifier = Modifier.width(6.dp))
        Text(
            text = target,
            style = MaterialTheme.typography.bodySmall.copy(
                fontWeight = FontWeight.Medium,
                color = PureWhite
            ),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f, fill = false)
        )
        if (statusCode != null) {
            Spacer(modifier = Modifier.width(6.dp))
            HttpStatusCodePill(statusCode = statusCode)
        }
    }
}

@Composable
private fun McpCollapsedTitleColumn(block: TurnBlock.ToolCall) {
    val details = block.mcpDetails
    val title = if (details != null) {
        "${details.serverName} · ${details.rawToolName}"
    } else {
        block.displayTitle
    }
    val argHint = remember(block.id, block.subtitle, block.argumentsJson, details?.serverName) {
        val rawSub = block.subtitle?.trim()?.takeIf { it.isNotEmpty() && it != details?.serverName }
        rawSub ?: formatToolArguments(block.toolName, block.argumentsJson).ifBlank { null }
    }

    Text(
        text = title,
        style = MaterialTheme.typography.bodySmall.copy(
            fontWeight = FontWeight.Medium,
            color = PureWhite
        ),
        maxLines = 1,
        overflow = TextOverflow.Ellipsis
    )
    if (!argHint.isNullOrBlank()) {
        Text(
            text = argHint,
            style = MaterialTheme.typography.bodySmall.copy(fontSize = 11.sp),
            color = TextSecondary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

@Composable
private fun DefaultCollapsedTitleColumn(block: TurnBlock.ToolCall) {
    Text(
        text = block.displayTitle,
        style = MaterialTheme.typography.bodySmall.copy(
            fontWeight = FontWeight.Medium,
            color = PureWhite
        ),
        maxLines = 1,
        overflow = TextOverflow.Ellipsis
    )
    val subtitle = block.subtitle?.trim()?.takeIf { it.isNotEmpty() }
    if (subtitle != null) {
        Text(
            text = subtitle,
            style = MaterialTheme.typography.bodySmall.copy(fontSize = 11.sp),
            color = TextSecondary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

@Composable
private fun ToolStatusIndicator(
    block: TurnBlock.ToolCall,
    onApprovalClick: (() -> Unit)?
) {
    val formattedDuration = formatToolDuration(block.durationMs)
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        when (block.status) {
            ToolBlockStatus.PREPARING -> {
                CircularProgressIndicator(
                    modifier = Modifier.size(14.dp),
                    color = TextSecondary,
                    strokeWidth = 1.5.dp
                )
                Text(
                    text = "Preparing…",
                    style = MaterialTheme.typography.labelSmall,
                    color = TextSecondary
                )
            }

            ToolBlockStatus.RUNNING -> {
                CircularProgressIndicator(
                    modifier = Modifier.size(14.dp),
                    color = AccentGreen,
                    strokeWidth = 1.8.dp
                )
                Text(
                    text = formattedDuration ?: "Running…",
                    style = MaterialTheme.typography.labelSmall,
                    color = AccentGreen
                )
            }

            ToolBlockStatus.AWAITING_APPROVAL -> {
                Surface(
                    modifier = if (onApprovalClick != null) {
                        Modifier.clickable(onClick = onApprovalClick)
                    } else {
                        Modifier
                    },
                    shape = RoundedCornerShape(6.dp),
                    color = AmberWarning.copy(alpha = 0.18f),
                    border = BorderStroke(1.dp, AmberWarning.copy(alpha = 0.5f))
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Default.Security,
                            contentDescription = "Approval needed",
                            tint = AmberWarning,
                            modifier = Modifier.size(12.dp)
                        )
                        Text(
                            text = "Approval needed",
                            style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                            color = AmberWarning
                        )
                    }
                }
            }

            ToolBlockStatus.SUCCESS -> {
                Icon(
                    imageVector = Icons.Default.Check,
                    contentDescription = "Succeeded",
                    tint = AccentGreen,
                    modifier = Modifier.size(14.dp)
                )
                if (formattedDuration != null) {
                    Text(
                        text = formattedDuration,
                        style = MaterialTheme.typography.labelSmall,
                        color = TextSecondary
                    )
                }
            }

            ToolBlockStatus.ERROR -> {
                Icon(
                    imageVector = Icons.Default.Close,
                    contentDescription = "Error",
                    tint = ErrorRed,
                    modifier = Modifier.size(14.dp)
                )
                Text(
                    text = formattedDuration ?: "Error",
                    style = MaterialTheme.typography.labelSmall,
                    color = ErrorRed
                )
            }

            ToolBlockStatus.CANCELLED -> {
                Surface(
                    shape = RoundedCornerShape(6.dp),
                    color = PureWhite.copy(alpha = 0.08f)
                ) {
                    Text(
                        text = "Cancelled",
                        style = MaterialTheme.typography.labelSmall,
                        color = TextSecondary,
                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                    )
                }
            }
        }
    }
}

@Composable
private fun ToolCallExpandedBody(
    block: TurnBlock.ToolCall,
    onOpenUrl: ((String) -> Unit)?
) {
    val context = LocalContext.current

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 12.dp, end = 12.dp, bottom = 10.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(1.dp)
                .background(DefaultBorderColor)
        )

        if (block.isError || block.status == ToolBlockStatus.ERROR) {
            ErrorBanner(block)
        }

        when (block.kind) {
            ToolBlockKind.MCP -> McpExpandedContent(block)
            ToolBlockKind.HTTP -> HttpExpandedContent(block = block, onOpenUrl = onOpenUrl)
            ToolBlockKind.WEB_SEARCH -> WebSearchExpandedContent(block)
            ToolBlockKind.MEMORY -> MemoryExpandedContent(block)
            ToolBlockKind.OTHER -> OtherExpandedContent(block)
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.End
        ) {
            Surface(
                modifier = Modifier.clickable {
                    copyTextToClipboard(
                        context = context,
                        label = "SlothSpeak Tool Call",
                        text = buildCopyPayload(block)
                    )
                },
                shape = RoundedCornerShape(6.dp),
                color = SurfaceDark,
                border = BorderStroke(1.dp, DefaultBorderColor)
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    Icon(
                        imageVector = Icons.Default.ContentCopy,
                        contentDescription = "Copy tool call",
                        tint = TextSecondary,
                        modifier = Modifier.size(13.dp)
                    )
                    Text(
                        text = "Copy",
                        style = MaterialTheme.typography.labelSmall,
                        color = TextSecondary
                    )
                }
            }
        }
    }
}

@Composable
private fun ErrorBanner(block: TurnBlock.ToolCall) {
    val statusCode = block.httpDetails?.statusCode
    val label = when {
        statusCode != null && statusCode >= 400 -> "Request failed with HTTP $statusCode"
        else -> "Tool call failed"
    }
    Surface(
        shape = RoundedCornerShape(6.dp),
        color = ErrorRed.copy(alpha = 0.14f),
        border = BorderStroke(1.dp, ErrorRed.copy(alpha = 0.4f)),
        modifier = Modifier.fillMaxWidth()
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Icon(
                imageVector = Icons.Default.ErrorOutline,
                contentDescription = null,
                tint = ErrorRed,
                modifier = Modifier.size(15.dp)
            )
            Text(
                text = label,
                style = MaterialTheme.typography.bodySmall.copy(fontWeight = FontWeight.Medium),
                color = ErrorRed
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun McpExpandedContent(block: TurnBlock.ToolCall) {
    val details: McpCallDetails? = block.mcpDetails
    if (details != null) {
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            DetailChip(label = "Server: ${details.serverName}", tint = TextSecondary)
            if (details.readOnlyHint == true) {
                DetailChip(label = "read-only", tint = AccentGreen)
            }
            if (details.destructiveHint == true) {
                DetailChip(label = "destructive", tint = ErrorRed)
            }
        }
    }

    ArgumentsWithToggleSection(
        blockId = block.id,
        argumentsJson = block.argumentsJson
    )

    if (block.resultPreview.isNotBlank()) {
        ScrollablePreviewBox(label = "Result", text = block.resultPreview)
    }
}

@Composable
private fun HttpExpandedContent(
    block: TurnBlock.ToolCall,
    onOpenUrl: ((String) -> Unit)?
) {
    val details = block.httpDetails
    val url = details?.url?.takeIf { it.isNotBlank() }
        ?: parseJsonObjectOrNull(block.argumentsJson)?.optString("url")?.takeIf { it.isNotBlank() }
    val safeHeaders = remember(details?.sanitizedHeaders) {
        details?.sanitizedHeaders?.let(::sanitizeHeaders).orEmpty()
    }
    val responsePreview = details?.responseBodyPreview?.takeIf { it.isNotBlank() }
        ?: block.resultPreview.takeIf { it.isNotBlank() }

    if (url != null) {
        val isOpenable = url.startsWith("http://", ignoreCase = true) ||
            url.startsWith("https://", ignoreCase = true)
        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
            ExpandedSectionLabel("URL")
            Text(
                text = url,
                style = MaterialTheme.typography.bodySmall.copy(
                    fontFamily = FontFamily.Monospace,
                    fontSize = 11.sp,
                    textDecoration = if (isOpenable && onOpenUrl != null) TextDecoration.Underline else TextDecoration.None
                ),
                color = if (isOpenable && onOpenUrl != null) AccentGreen else PureWhite,
                modifier = if (isOpenable && onOpenUrl != null) {
                    Modifier.clickable { onOpenUrl(url) }
                } else {
                    Modifier
                }
            )
        }
    }

    if (safeHeaders.isNotEmpty()) {
        Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
            ExpandedSectionLabel("Request headers")
            safeHeaders.forEach { (name, value) ->
                KeyValueRow(key = name, value = value, monospaceValue = true)
            }
        }
    }

    if (!details?.requestBodyPreview.isNullOrBlank()) {
        ScrollablePreviewBox(
            label = "Request body",
            text = details?.requestBodyPreview.orEmpty(),
            monospace = true
        )
    }

    val responseMeta = buildResponseMetaLine(details)
    if (responseMeta != null) {
        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
            ExpandedSectionLabel("Response")
            Text(
                text = responseMeta,
                style = MaterialTheme.typography.bodySmall.copy(fontSize = 11.sp),
                color = TextSecondary
            )
        }
    }

    if (!responsePreview.isNullOrBlank()) {
        ScrollablePreviewBox(
            label = if (responseMeta == null) "Response" else null,
            text = responsePreview,
            monospace = true
        )
    }
}

@Composable
private fun WebSearchExpandedContent(block: TurnBlock.ToolCall) {
    val params = remember(block.argumentsJson) {
        parseFormattedJsonPairs(block.argumentsJson)
    }
    if (params.isNotEmpty()) {
        Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
            ExpandedSectionLabel("Query parameters")
            params.forEach { (key, value) ->
                KeyValueRow(key = key, value = value)
            }
        }
    } else if (block.argumentsJson.isNotBlank()) {
        ScrollablePreviewBox(label = "Query", text = block.argumentsJson, monospace = true)
    }

    if (block.resultPreview.isNotBlank()) {
        ScrollablePreviewBox(label = "Results", text = block.resultPreview)
    }
}

@Composable
private fun MemoryExpandedContent(block: TurnBlock.ToolCall) {
    val params = remember(block.argumentsJson) {
        parseFormattedJsonPairs(block.argumentsJson)
    }
    if (params.isNotEmpty()) {
        Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
            ExpandedSectionLabel("Parameters")
            params.forEach { (key, value) ->
                KeyValueRow(key = key, value = value)
            }
        }
    }
    if (block.resultPreview.isNotBlank()) {
        ScrollablePreviewBox(label = "Memory matches", text = block.resultPreview)
    }
}

@Composable
private fun OtherExpandedContent(block: TurnBlock.ToolCall) {
    ArgumentsWithToggleSection(
        blockId = block.id,
        argumentsJson = block.argumentsJson
    )
    if (block.resultPreview.isNotBlank()) {
        ScrollablePreviewBox(label = "Result", text = block.resultPreview)
    }
}

@Composable
private fun ArgumentsWithToggleSection(
    blockId: String,
    argumentsJson: String
) {
    if (argumentsJson.isBlank()) return
    var showRawJson by remember(blockId) { mutableStateOf(false) }
    val pairs = remember(argumentsJson) { parseFormattedJsonPairs(argumentsJson) }
    val prettyJson = remember(argumentsJson) { prettyPrintJson(argumentsJson) }

    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            ExpandedSectionLabel("Arguments")
            if (pairs.isNotEmpty()) {
                Surface(
                    modifier = Modifier.clickable { showRawJson = !showRawJson },
                    shape = RoundedCornerShape(6.dp),
                    color = SurfaceDark,
                    border = BorderStroke(1.dp, DefaultBorderColor)
                ) {
                    Text(
                        text = if (showRawJson) "Formatted" else "Raw JSON",
                        style = MaterialTheme.typography.labelSmall,
                        color = AccentGreen,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp)
                    )
                }
            }
        }

        if (showRawJson || pairs.isEmpty()) {
            Surface(
                shape = RoundedCornerShape(8.dp),
                color = SurfaceDark,
                modifier = Modifier.fillMaxWidth()
            ) {
                SelectionContainer {
                    Text(
                        text = prettyJson,
                        style = MaterialTheme.typography.bodySmall.copy(
                            fontFamily = FontFamily.Monospace,
                            fontSize = 11.sp,
                            lineHeight = 15.sp
                        ),
                        color = PureWhite.copy(alpha = 0.9f),
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = 160.dp)
                            .verticalScroll(rememberScrollState())
                            .padding(8.dp)
                    )
                }
            }
        } else {
            Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                pairs.forEach { (key, value) ->
                    KeyValueRow(key = key, value = value, monospaceValue = true)
                }
            }
        }
    }
}

@Composable
private fun ScrollablePreviewBox(
    label: String?,
    text: String,
    monospace: Boolean = false
) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        if (label != null) {
            ExpandedSectionLabel(label)
        }
        Surface(
            shape = RoundedCornerShape(8.dp),
            color = SurfaceDark,
            modifier = Modifier.fillMaxWidth()
        ) {
            SelectionContainer {
                Text(
                    text = text,
                    style = MaterialTheme.typography.bodySmall.copy(
                        fontFamily = if (monospace) FontFamily.Monospace else FontFamily.Default,
                        fontSize = 11.sp,
                        lineHeight = 16.sp
                    ),
                    color = PureWhite.copy(alpha = 0.88f),
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 200.dp)
                        .verticalScroll(rememberScrollState())
                        .padding(8.dp)
                )
            }
        }
    }
}

@Composable
private fun KeyValueRow(
    key: String,
    value: String,
    monospaceValue: Boolean = false
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.Top
    ) {
        Text(
            text = "$key:",
            style = MaterialTheme.typography.bodySmall.copy(
                fontSize = 11.sp,
                fontWeight = FontWeight.Medium
            ),
            color = TextSecondary,
            modifier = Modifier.padding(end = 6.dp)
        )
        SelectionContainer(modifier = Modifier.weight(1f)) {
            Text(
                text = value,
                style = MaterialTheme.typography.bodySmall.copy(
                    fontFamily = if (monospaceValue) FontFamily.Monospace else FontFamily.Default,
                    fontSize = 11.sp
                ),
                color = PureWhite.copy(alpha = 0.9f)
            )
        }
    }
}

@Composable
private fun ExpandedSectionLabel(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
        color = AccentGreen
    )
}

@Composable
private fun DetailChip(label: String, tint: Color) {
    Surface(
        shape = RoundedCornerShape(4.dp),
        color = tint.copy(alpha = 0.16f)
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = tint,
            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
        )
    }
}

@Composable
private fun HttpMethodPill(method: String) {
    val tint = when (method.uppercase(Locale.US)) {
        "GET", "HEAD" -> AccentGreen
        "POST", "PUT", "PATCH" -> AmberWarning
        "DELETE" -> ErrorRed
        else -> TextSecondary
    }
    Surface(
        shape = RoundedCornerShape(4.dp),
        color = tint.copy(alpha = 0.18f)
    ) {
        Text(
            text = method.uppercase(Locale.US),
            style = MaterialTheme.typography.labelSmall.copy(
                fontWeight = FontWeight.Bold,
                fontSize = 10.sp
            ),
            color = tint,
            modifier = Modifier.padding(horizontal = 5.dp, vertical = 1.dp)
        )
    }
}

@Composable
private fun HttpStatusCodePill(statusCode: Int) {
    val tint = when {
        statusCode in 200..299 -> AccentGreen
        statusCode in 300..399 -> AmberWarning
        statusCode >= 400 -> ErrorRed
        else -> TextSecondary
    }
    Surface(
        shape = RoundedCornerShape(4.dp),
        color = tint.copy(alpha = 0.18f)
    ) {
        Text(
            text = statusCode.toString(),
            style = MaterialTheme.typography.labelSmall.copy(
                fontWeight = FontWeight.SemiBold,
                fontSize = 10.sp
            ),
            color = tint,
            modifier = Modifier.padding(horizontal = 5.dp, vertical = 1.dp)
        )
    }
}

private fun toolKindIcon(kind: ToolBlockKind): ImageVector = when (kind) {
    ToolBlockKind.MCP -> Icons.Default.Extension
    ToolBlockKind.HTTP -> Icons.Default.Public
    ToolBlockKind.WEB_SEARCH -> Icons.Default.Search
    ToolBlockKind.MEMORY -> Icons.Default.Bookmark
    ToolBlockKind.OTHER -> Icons.Default.Build
}

private fun resolveHttpMethod(block: TurnBlock.ToolCall): String {
    val fromDetails = block.httpDetails?.method?.trim()?.takeIf { it.isNotEmpty() }
    if (fromDetails != null) return fromDetails.uppercase(Locale.US)
    val fromArgs = parseJsonObjectOrNull(block.argumentsJson)
        ?.optString("method")
        ?.trim()
        ?.takeIf { it.isNotEmpty() }
    return fromArgs?.uppercase(Locale.US) ?: "HTTP"
}

private fun resolveHttpTarget(block: TurnBlock.ToolCall): String {
    val title = block.displayTitle.trim()
    val genericTitle = title.isEmpty() ||
        title.equals("HTTP Request", ignoreCase = true) ||
        title.startsWith("HTTP ", ignoreCase = true)
    if (!genericTitle) return title

    val subtitle = block.subtitle?.trim()?.takeIf { it.isNotEmpty() }
    if (subtitle != null) return subtitle

    val url = block.httpDetails?.url?.trim()?.takeIf { it.isNotEmpty() }
        ?: parseJsonObjectOrNull(block.argumentsJson)?.optString("url")?.trim()?.takeIf { it.isNotEmpty() }
    if (url != null) {
        val host = hostOf(url)
        val withoutScheme = url.replace(Regex("^[a-zA-Z][a-zA-Z0-9+.-]*://"), "")
        val slashIdx = withoutScheme.indexOf('/')
        return if (host != null && slashIdx >= 0) {
            val path = withoutScheme.substring(slashIdx)
                .substringBefore('?')
                .substringBefore('#')
                .takeIf { it != "/" }
                .orEmpty()
            host + path
        } else {
            host ?: url
        }
    }
    return title.ifEmpty { "HTTP Request" }
}

private fun buildResponseMetaLine(details: HttpCallDetails?): String? {
    if (details == null) return null
    val parts = buildList {
        details.statusCode?.let { add("HTTP $it") }
        details.contentType?.takeIf { it.isNotBlank() }?.let { add(it) }
        details.responseSizeBytes?.takeIf { it >= 0L }?.let { add(formatByteSize(it)) }
    }
    return parts.takeIf { it.isNotEmpty() }?.joinToString(" · ")
}

internal fun formatToolDuration(durationMs: Long): String? {
    if (durationMs <= 0L) return null
    return when {
        durationMs < 1000L -> "${durationMs}ms"
        durationMs < 60_000L -> "${"%.1f".format(Locale.US, durationMs / 1000.0)}s"
        else -> "${durationMs / 60_000L}m ${(durationMs % 60_000L) / 1000L}s"
    }
}

private fun formatByteSize(bytes: Long): String = when {
    bytes < 1024L -> "$bytes B"
    bytes < 1024L * 1024L -> "${"%.1f".format(Locale.US, bytes / 1024.0)} KB"
    else -> "${"%.1f".format(Locale.US, bytes / (1024.0 * 1024.0))} MB"
}

private fun parseJsonObjectOrNull(json: String): JSONObject? = try {
    if (json.isBlank()) null else JSONObject(json)
} catch (_: JSONException) {
    null
}

private fun parseFormattedJsonPairs(json: String): List<Pair<String, String>> {
    val obj = parseJsonObjectOrNull(json) ?: return emptyList()
    val result = ArrayList<Pair<String, String>>(obj.length())
    val keys = obj.keys()
    while (keys.hasNext()) {
        val key = keys.next()
        val value = obj.opt(key)
        val formatted = when (value) {
            null, JSONObject.NULL -> "null"
            is JSONObject -> value.toString(2)
            is JSONArray -> value.toString()
            else -> value.toString()
        }
        result.add(key to formatted)
    }
    return result
}

private fun prettyPrintJson(json: String): String {
    val trimmed = json.trim()
    return try {
        when {
            trimmed.startsWith("{") -> JSONObject(trimmed).toString(2)
            trimmed.startsWith("[") -> JSONArray(trimmed).toString(2)
            else -> json
        }
    } catch (_: JSONException) {
        json
    }
}

private fun buildCopyPayload(block: TurnBlock.ToolCall): String = buildString {
    appendLine(block.displayTitle)
    if (block.kind == ToolBlockKind.HTTP) {
        val details = block.httpDetails
        if (details != null) {
            appendLine("${details.method} ${details.url}")
            val safeHeaders = sanitizeHeaders(details.sanitizedHeaders)
            if (safeHeaders.isNotEmpty()) {
                appendLine("Headers:")
                safeHeaders.forEach { (k, v) -> appendLine("  $k: $v") }
            }
            if (!details.requestBodyPreview.isNullOrBlank()) {
                appendLine("Request Body:")
                appendLine(details.requestBodyPreview)
            }
            val resp = details.responseBodyPreview?.takeIf { it.isNotBlank() } ?: block.resultPreview
            if (resp.isNotBlank()) {
                appendLine("Response:")
                appendLine(resp)
            }
            return@buildString
        }
    }
    if (block.argumentsJson.isNotBlank()) {
        appendLine("Arguments:")
        appendLine(prettyPrintJson(block.argumentsJson))
    }
    if (block.resultPreview.isNotBlank()) {
        appendLine("Result:")
        appendLine(block.resultPreview)
    }
}.trim()
