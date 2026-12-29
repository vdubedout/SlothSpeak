package com.slothspeak.ui.components

import androidx.compose.foundation.BorderStroke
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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.slothspeak.harness.SteerStatus
import com.slothspeak.harness.TurnBlock
import com.slothspeak.harness.TurnTimeline
import com.slothspeak.ui.markdown.MarkdownText
import com.slothspeak.ui.theme.AccentGreen
import com.slothspeak.ui.theme.PureBlack
import com.slothspeak.ui.theme.PureWhite
import com.slothspeak.ui.theme.SurfaceVariant
import com.slothspeak.ui.theme.TextSecondary

private val RailColor = AccentGreen.copy(alpha = 0.25f)
private val SteerBorderColor = AccentGreen.copy(alpha = 0.35f)
private val SteerContainerColor = AccentGreen.copy(alpha = 0.12f)
private val StoppedBorderColor = PureWhite.copy(alpha = 0.10f)

/**
 * Convenience overload rendering a [TurnTimeline].
 */
@Composable
fun TurnTimelineView(
    timeline: TurnTimeline,
    modifier: Modifier = Modifier,
    autoLoadExternalImages: Boolean = true,
    onApprovalClick: ((TurnBlock.ToolCall) -> Unit)? = null,
    onInterruptSteerClick: ((TurnBlock.Steer) -> Unit)? = null,
    onOpenUrl: ((String) -> Unit)? = null,
    onImageClick: ((String, String?) -> Unit)? = null
) {
    TurnTimelineView(
        blocks = timeline.blocks,
        modifier = modifier,
        wasStopped = timeline.wasStopped,
        autoLoadExternalImages = autoLoadExternalImages,
        onApprovalClick = onApprovalClick,
        onInterruptSteerClick = onInterruptSteerClick,
        onOpenUrl = onOpenUrl,
        onImageClick = onImageClick
    )
}

/**
 * Renders chronological [TurnBlock]s (thinking, tool calls, streamed markdown text, and
 * mid-run steer chips) with a subtle left rail connecting consecutive activity blocks.
 */
@Composable
fun TurnTimelineView(
    blocks: List<TurnBlock>,
    modifier: Modifier = Modifier,
    wasStopped: Boolean = false,
    autoLoadExternalImages: Boolean = true,
    onApprovalClick: ((TurnBlock.ToolCall) -> Unit)? = null,
    onInterruptSteerClick: ((TurnBlock.Steer) -> Unit)? = null,
    onOpenUrl: ((String) -> Unit)? = null,
    onImageClick: ((String, String?) -> Unit)? = null
) {
    val visibleBlocks = blocks.filterNot { it is TurnBlock.Text && it.markdown.isBlank() }

    Column(modifier = modifier.fillMaxWidth()) {
        visibleBlocks.forEachIndexed { index, block ->
            key(block.id) {
                val hasNext = index < visibleBlocks.lastIndex
                val isActivity = block.isActivityStep()
                val prevIsActivity = index > 0 && visibleBlocks[index - 1].isActivityStep()
                val nextIsActivity = hasNext && visibleBlocks[index + 1].isActivityStep()
                val bottomSpacing = if (hasNext) 8.dp else 0.dp

                when (block) {
                    is TurnBlock.Thinking -> {
                        ActivityRailContainer(
                            prevIsActivity = prevIsActivity,
                            nextIsActivity = nextIsActivity,
                            bottomPadding = bottomSpacing
                        ) {
                            ThinkingBlockCard(
                                block = block,
                                autoCollapse = shouldAutoCollapseThinking(visibleBlocks, index)
                            )
                        }
                    }

                    is TurnBlock.ToolCall -> {
                        ActivityRailContainer(
                            prevIsActivity = prevIsActivity,
                            nextIsActivity = nextIsActivity,
                            bottomPadding = bottomSpacing
                        ) {
                            ToolCallBlockCard(
                                block = block,
                                onApprovalClick = onApprovalClick?.let { callback -> { callback(block) } },
                                onOpenUrl = onOpenUrl
                            )
                        }
                    }

                    is TurnBlock.Steer -> {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(bottom = bottomSpacing)
                        ) {
                            SteerBlockChip(
                                block = block,
                                onInterruptClick = onInterruptSteerClick?.let { callback ->
                                    { callback(block) }
                                }
                            )
                        }
                    }

                    is TurnBlock.Text -> {
                        // Only re-run fence-closing sanitization when the chunk itself changes.
                        val safeMarkdown = remember(block.markdown, block.isStreaming) {
                            sanitizeStreamingMarkdown(
                                markdown = block.markdown,
                                isStreaming = block.isStreaming
                            )
                        }
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(
                                    top = if (isActivity || prevIsActivity) 4.dp else 0.dp,
                                    bottom = bottomSpacing
                                )
                        ) {
                            SelectionContainer {
                                MarkdownText(
                                    markdown = safeMarkdown,
                                    modifier = Modifier.fillMaxWidth(),
                                    color = MaterialTheme.colorScheme.onSurface,
                                    style = MaterialTheme.typography.bodyMedium.copy(
                                        fontSize = 15.sp,
                                        lineHeight = 21.sp
                                    ),
                                    autoLoadExternalImages = autoLoadExternalImages,
                                    onImageClick = onImageClick
                                )
                            }
                        }
                    }
                }
            }
        }

        if (wasStopped) {
            if (visibleBlocks.isNotEmpty()) {
                Spacer(modifier = Modifier.height(8.dp))
            }
            StoppedTimelineChip()
        }
    }
}

@Composable
private fun ActivityRailContainer(
    prevIsActivity: Boolean,
    nextIsActivity: Boolean,
    bottomPadding: androidx.compose.ui.unit.Dp,
    content: @Composable () -> Unit
) {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .drawBehind {
                val railX = 4.dp.toPx()
                val strokeWidth = 1.5.dp.toPx()
                val inset = 10.dp.toPx()
                val bottomPadPx = bottomPadding.toPx()
                val startY = if (prevIsActivity) 0f else inset
                val endY = if (nextIsActivity) {
                    size.height
                } else {
                    (size.height - bottomPadPx - inset).coerceAtLeast(startY)
                }
                if (endY > startY) {
                    drawLine(
                        color = RailColor,
                        start = Offset(railX, startY),
                        end = Offset(railX, endY),
                        strokeWidth = strokeWidth
                    )
                }
            }
            .padding(start = 14.dp, bottom = bottomPadding)
    ) {
        content()
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SteerBlockChip(
    block: TurnBlock.Steer,
    onInterruptClick: (() -> Unit)?
) {
    Box(
        modifier = Modifier.fillMaxWidth(),
        contentAlignment = Alignment.CenterEnd
    ) {
        Surface(
            modifier = Modifier.widthIn(max = 320.dp),
            shape = RoundedCornerShape(10.dp),
            color = SteerContainerColor,
            border = BorderStroke(1.dp, SteerBorderColor)
        ) {
            Column(
                modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
                verticalArrangement = Arrangement.spacedBy(5.dp)
            ) {
                Text(
                    text = "↳ Steered: \"${block.text}\"",
                    style = MaterialTheme.typography.bodySmall.copy(fontSize = 12.sp),
                    color = PureWhite
                )

                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                    itemVerticalAlignment = Alignment.CenterVertically
                ) {
                    when (block.status) {
                        SteerStatus.QUEUED -> {
                            SteerStatusBadge(
                                label = "Queued",
                                textColor = TextSecondary,
                                backgroundColor = PureWhite.copy(alpha = 0.08f)
                            )
                            if (onInterruptClick != null) {
                                Surface(
                                    modifier = Modifier.clickable(onClick = onInterruptClick),
                                    shape = RoundedCornerShape(6.dp),
                                    color = AccentGreen
                                ) {
                                    Text(
                                        text = "Interrupt now",
                                        style = MaterialTheme.typography.labelSmall.copy(
                                            fontWeight = FontWeight.SemiBold
                                        ),
                                        color = PureBlack,
                                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp)
                                    )
                                }
                            }
                        }

                        SteerStatus.APPLIED -> {
                            SteerStatusBadge(
                                label = "Applied ✓",
                                textColor = AccentGreen,
                                backgroundColor = AccentGreen.copy(alpha = 0.18f)
                            )
                        }

                        SteerStatus.CANCELLED -> {
                            SteerStatusBadge(
                                label = "Cancelled",
                                textColor = TextSecondary,
                                backgroundColor = PureWhite.copy(alpha = 0.08f)
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SteerStatusBadge(
    label: String,
    textColor: Color,
    backgroundColor: Color
) {
    Surface(
        shape = RoundedCornerShape(6.dp),
        color = backgroundColor
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Medium),
            color = textColor,
            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
        )
    }
}

@Composable
private fun StoppedTimelineChip() {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.Start
    ) {
        Surface(
            shape = RoundedCornerShape(6.dp),
            color = SurfaceVariant,
            border = BorderStroke(1.dp, StoppedBorderColor)
        ) {
            Text(
                text = "Stopped",
                style = MaterialTheme.typography.labelSmall,
                color = TextSecondary,
                modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp)
            )
        }
    }
}

private fun TurnBlock.isActivityStep(): Boolean =
    this is TurnBlock.Thinking || this is TurnBlock.ToolCall

internal fun shouldAutoCollapseThinking(
    blocks: List<TurnBlock>,
    index: Int
): Boolean {
    val block = blocks.getOrNull(index) as? TurnBlock.Thinking ?: return false
    if (block.isStreaming) return false
    return blocks.drop(index + 1).any { later ->
        when (later) {
            is TurnBlock.Text -> later.markdown.isNotBlank()
            is TurnBlock.ToolCall, is TurnBlock.Steer -> true
            is TurnBlock.Thinking -> false
        }
    }
}

/**
 * Closes an unclosed triple-backtick code fence while markdown is actively streaming so
 * [MarkdownText] renders partial code blocks cleanly without layout artifacts.
 */
fun sanitizeStreamingMarkdown(markdown: String, isStreaming: Boolean): String {
    if (!isStreaming || markdown.isEmpty()) return markdown
    val fenceCount = CODE_FENCE_REGEX.findAll(markdown).count()
    if (fenceCount % 2 == 0) return markdown
    return if (markdown.endsWith("\n")) "$markdown```" else "$markdown\n```"
}

private val CODE_FENCE_REGEX = Regex("```")
