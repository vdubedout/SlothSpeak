package com.slothspeak.ui.components

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.OpenInFull
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.slothspeak.harness.TurnBlock
import com.slothspeak.ui.theme.AccentGreen
import com.slothspeak.ui.theme.PureBlack
import com.slothspeak.ui.theme.PureWhite
import com.slothspeak.ui.theme.SurfaceDark
import com.slothspeak.ui.theme.SurfaceVariant
import com.slothspeak.ui.theme.TextSecondary
import kotlinx.coroutines.launch

enum class ThinkingDisplayMode {
    COLLAPSED,
    COMPACT_LIVE,
    EXPANDED
}

private val ThinkingBorderColor = PureWhite.copy(alpha = 0.08f)
private val ThinkingCornerRadius = 10.dp
private val ThinkingLineHeight = 18.sp
private val ThinkingFontSize = 13.sp
private const val THINKING_VISIBLE_LINES = 8
private val BottomThresholdDp = 16.dp

/**
 * Renders a [TurnBlock.Thinking] block in SlothSpeak's OLED dark theme with three modes:
 * collapsed pill, 8-line compact live-scrolling viewport, and full-screen expanded modal.
 */
@Composable
fun ThinkingBlockCard(
    block: TurnBlock.Thinking,
    modifier: Modifier = Modifier,
    autoCollapse: Boolean = false,
    initialMode: ThinkingDisplayMode? = null,
    onManualInteract: (() -> Unit)? = null
) {
    var userInteracted by remember(block.id) { mutableStateOf(false) }
    var mode by remember(block.id) {
        mutableStateOf(
            initialMode ?: if (block.isStreaming) {
                ThinkingDisplayMode.COMPACT_LIVE
            } else {
                ThinkingDisplayMode.COLLAPSED
            }
        )
    }
    var modeBeforeExpand by remember(block.id) {
        mutableStateOf(
            if (initialMode == ThinkingDisplayMode.COLLAPSED) {
                ThinkingDisplayMode.COLLAPSED
            } else {
                ThinkingDisplayMode.COMPACT_LIVE
            }
        )
    }

    val markInteracted: () -> Unit = {
        if (!userInteracted) {
            userInteracted = true
            onManualInteract?.invoke()
        }
    }

    LaunchedEffect(autoCollapse) {
        if (autoCollapse && !userInteracted && mode == ThinkingDisplayMode.COMPACT_LIVE) {
            mode = ThinkingDisplayMode.COLLAPSED
        }
    }

    val headerLabel = formatThinkingHeader(isStreaming = block.isStreaming, durationMs = block.durationMs)
    val inlineMode = if (mode == ThinkingDisplayMode.EXPANDED) modeBeforeExpand else mode

    AnimatedContent(
        targetState = inlineMode,
        transitionSpec = { fadeIn() togetherWith fadeOut() },
        label = "thinking_mode",
        modifier = modifier
    ) { targetMode ->
        when (targetMode) {
            ThinkingDisplayMode.COLLAPSED -> {
                ThinkingCollapsedPill(
                    headerLabel = headerLabel,
                    isStreaming = block.isStreaming,
                    onClick = {
                        markInteracted()
                        modeBeforeExpand = ThinkingDisplayMode.COMPACT_LIVE
                        mode = ThinkingDisplayMode.COMPACT_LIVE
                    }
                )
            }

            ThinkingDisplayMode.COMPACT_LIVE,
            ThinkingDisplayMode.EXPANDED -> {
                ThinkingCompactLiveBox(
                    block = block,
                    headerLabel = headerLabel,
                    onUserScrollPause = markInteracted,
                    onExpand = {
                        markInteracted()
                        modeBeforeExpand = ThinkingDisplayMode.COMPACT_LIVE
                        mode = ThinkingDisplayMode.EXPANDED
                    },
                    onCollapse = {
                        markInteracted()
                        mode = ThinkingDisplayMode.COLLAPSED
                    }
                )
            }
        }
    }

    if (mode == ThinkingDisplayMode.EXPANDED) {
        Dialog(
            onDismissRequest = { mode = modeBeforeExpand },
            properties = DialogProperties(usePlatformDefaultWidth = false)
        ) {
            ThinkingExpandedDialogContent(
                block = block,
                onDismiss = { mode = modeBeforeExpand }
            )
        }
    }
}

@Composable
private fun ThinkingCollapsedPill(
    headerLabel: String,
    isStreaming: Boolean,
    onClick: () -> Unit
) {
    Surface(
        modifier = Modifier
            .clickable(onClick = onClick),
        shape = RoundedCornerShape(ThinkingCornerRadius),
        color = SurfaceVariant,
        border = BorderStroke(1.dp, ThinkingBorderColor)
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(
                imageVector = Icons.Default.AutoAwesome,
                contentDescription = null,
                tint = if (isStreaming) AccentGreen else TextSecondary,
                modifier = Modifier.size(15.dp)
            )
            Spacer(modifier = Modifier.width(6.dp))
            Text(
                text = headerLabel,
                style = MaterialTheme.typography.bodySmall.copy(fontWeight = FontWeight.Medium),
                color = if (isStreaming) PureWhite else TextSecondary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Spacer(modifier = Modifier.width(4.dp))
            Icon(
                imageVector = Icons.Default.KeyboardArrowRight,
                contentDescription = "Show thinking",
                tint = TextSecondary,
                modifier = Modifier.size(16.dp)
            )
        }
    }
}

@Composable
private fun ThinkingCompactLiveBox(
    block: TurnBlock.Thinking,
    headerLabel: String,
    onUserScrollPause: () -> Unit,
    onExpand: () -> Unit,
    onCollapse: () -> Unit
) {
    val scrollState = rememberScrollState()
    val coroutineScope = rememberCoroutineScope()
    val density = LocalDensity.current
    val bottomThresholdPx = with(density) { BottomThresholdDp.roundToPx() }
    val viewportHeight = with(density) { (ThinkingLineHeight * THINKING_VISIBLE_LINES).toDp() + 8.dp }

    var pausedAutoScroll by remember(block.id) { mutableStateOf(false) }
    var isProgrammaticScroll by remember(block.id) { mutableStateOf(false) }

    val autoFollow = block.isStreaming && !pausedAutoScroll

    // Auto-scroll to latest line as streamed reasoning grows unless user scrolled up.
    LaunchedEffect(block.text, block.isStreaming, autoFollow, scrollState.maxValue) {
        if (autoFollow && scrollState.maxValue > 0) {
            isProgrammaticScroll = true
            try {
                scrollState.scrollTo(scrollState.maxValue)
            } finally {
                isProgrammaticScroll = false
            }
        }
    }

    // Detect manual scroll up/back to bottom.
    LaunchedEffect(scrollState, block.isStreaming) {
        snapshotFlow { Triple(scrollState.isScrollInProgress, scrollState.value, scrollState.maxValue) }
            .collect { (inProgress, value, maxVal) ->
                if (inProgress && !isProgrammaticScroll && maxVal > bottomThresholdPx) {
                    if (value < maxVal - bottomThresholdPx) {
                        if (block.isStreaming) {
                            pausedAutoScroll = true
                        }
                        onUserScrollPause()
                    } else {
                        pausedAutoScroll = false
                    }
                }
            }
    }

    val nestedScrollConnection = remember(scrollState, block.isStreaming) {
        object : NestedScrollConnection {
            override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
                if (source == NestedScrollSource.UserInput && available.y > 0f && scrollState.value > 0) {
                    if (block.isStreaming) {
                        pausedAutoScroll = true
                    }
                    onUserScrollPause()
                }
                return Offset.Zero
            }

            override fun onPostScroll(
                consumed: Offset,
                available: Offset,
                source: NestedScrollSource
            ): Offset {
                // Keep vertical drags inside the 8-line box from hijacking an outer LazyColumn
                // while the inner scroll is actively consuming deltas.
                return if (source == NestedScrollSource.UserInput && consumed.y != 0f) {
                    Offset(0f, available.y)
                } else {
                    Offset.Zero
                }
            }
        }
    }

    val showLatestPill = block.isStreaming &&
        pausedAutoScroll &&
        scrollState.maxValue > bottomThresholdPx &&
        scrollState.value < scrollState.maxValue - bottomThresholdPx

    val showTopFade = scrollState.value > 0 || (block.isStreaming && scrollState.maxValue > 0)

    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(ThinkingCornerRadius),
        color = SurfaceVariant,
        border = BorderStroke(1.dp, ThinkingBorderColor)
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            // Header bar
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 12.dp, end = 4.dp, top = 4.dp, bottom = 2.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(
                    imageVector = Icons.Default.AutoAwesome,
                    contentDescription = null,
                    tint = if (block.isStreaming) AccentGreen else TextSecondary,
                    modifier = Modifier.size(16.dp)
                )
                Spacer(modifier = Modifier.width(6.dp))
                Text(
                    text = headerLabel,
                    style = MaterialTheme.typography.bodySmall.copy(fontWeight = FontWeight.Medium),
                    color = if (block.isStreaming) PureWhite else TextSecondary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
                IconButton(
                    onClick = onExpand,
                    modifier = Modifier.size(32.dp)
                ) {
                    Icon(
                        imageVector = Icons.Default.OpenInFull,
                        contentDescription = "Expand thinking",
                        tint = TextSecondary,
                        modifier = Modifier.size(16.dp)
                    )
                }
                IconButton(
                    onClick = onCollapse,
                    modifier = Modifier.size(32.dp)
                ) {
                    Icon(
                        imageVector = Icons.Default.KeyboardArrowUp,
                        contentDescription = "Collapse thinking",
                        tint = TextSecondary,
                        modifier = Modifier.size(18.dp)
                    )
                }
            }

            // Fixed 8-line scrollable viewport
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(viewportHeight)
                    .nestedScroll(nestedScrollConnection)
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .verticalScroll(scrollState)
                        .padding(horizontal = 12.dp, vertical = 4.dp)
                ) {
                    SelectionContainer {
                        Text(
                            text = block.text.ifBlank { "…" },
                            style = MaterialTheme.typography.bodySmall.copy(
                                fontSize = ThinkingFontSize,
                                lineHeight = ThinkingLineHeight
                            ),
                            color = PureWhite.copy(alpha = 0.85f)
                        )
                    }
                }

                if (showTopFade) {
                    Box(
                        modifier = Modifier
                            .align(Alignment.TopCenter)
                            .fillMaxWidth()
                            .height(20.dp)
                            .background(
                                Brush.verticalGradient(
                                    colors = listOf(SurfaceVariant, Color.Transparent)
                                )
                            )
                    )
                }

                if (showLatestPill) {
                    Surface(
                        modifier = Modifier
                            .align(Alignment.BottomEnd)
                            .padding(end = 8.dp, bottom = 6.dp)
                            .clickable {
                                onUserScrollPause()
                                pausedAutoScroll = false
                                coroutineScope.launch {
                                    isProgrammaticScroll = true
                                    try {
                                        scrollState.scrollTo(scrollState.maxValue)
                                    } finally {
                                        isProgrammaticScroll = false
                                    }
                                }
                            }
                            .semantics { contentDescription = "Jump to latest thinking" },
                        shape = RoundedCornerShape(14.dp),
                        color = AccentGreen,
                        shadowElevation = 2.dp
                    ) {
                        Text(
                            text = "Latest ↓",
                            style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                            color = PureBlack,
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp)
                        )
                    }
                }
            }
        }
    }
}

/**
 * Full-height dark modal surface for inspecting complete reasoning text.
 * Exposed as a standalone composable so screenshot tests can render it directly.
 */
@Composable
fun ThinkingExpandedDialogContent(
    block: TurnBlock.Thinking,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val headerLabel = formatThinkingHeader(isStreaming = block.isStreaming, durationMs = block.durationMs)
    val scrollState = rememberScrollState()

    Surface(
        modifier = modifier
            .fillMaxWidth(0.92f)
            .fillMaxHeight(0.80f),
        shape = RoundedCornerShape(14.dp),
        color = SurfaceDark,
        border = BorderStroke(1.dp, ThinkingBorderColor)
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 16.dp, end = 8.dp, top = 12.dp, bottom = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.weight(1f)
                ) {
                    Icon(
                        imageVector = Icons.Default.AutoAwesome,
                        contentDescription = null,
                        tint = AccentGreen,
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        text = headerLabel,
                        style = MaterialTheme.typography.titleMedium,
                        color = PureWhite,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                IconButton(
                    onClick = { copyTextToClipboard(context, "SlothSpeak Thinking", block.text) },
                    modifier = Modifier.size(36.dp)
                ) {
                    Icon(
                        imageVector = Icons.Default.ContentCopy,
                        contentDescription = "Copy thinking",
                        tint = TextSecondary,
                        modifier = Modifier.size(18.dp)
                    )
                }
                IconButton(
                    onClick = onDismiss,
                    modifier = Modifier.size(36.dp)
                ) {
                    Icon(
                        imageVector = Icons.Default.Close,
                        contentDescription = "Close",
                        tint = TextSecondary,
                        modifier = Modifier.size(20.dp)
                    )
                }
            }

            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(1.dp)
                    .background(ThinkingBorderColor)
            )

            Column(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .verticalScroll(scrollState)
                    .padding(16.dp)
            ) {
                SelectionContainer {
                    Text(
                        text = block.text.ifBlank { "No reasoning text." },
                        style = MaterialTheme.typography.bodyMedium.copy(
                            fontSize = 14.sp,
                            lineHeight = 20.sp
                        ),
                        color = PureWhite.copy(alpha = 0.9f)
                    )
                }
            }
        }
    }
}

internal fun formatThinkingHeader(isStreaming: Boolean, durationMs: Long): String {
    val seconds = durationMs / 1000L
    return if (isStreaming) {
        if (seconds > 0L) "Thinking… ${seconds}s" else "Thinking…"
    } else {
        when {
            durationMs <= 0L -> "Thought"
            seconds > 0L -> "Thought for ${seconds}s"
            else -> "Thought for ${durationMs}ms"
        }
    }
}

internal fun copyTextToClipboard(context: Context, label: String, text: String) {
    val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
    clipboard.setPrimaryClip(ClipData.newPlainText(label, text))
}
