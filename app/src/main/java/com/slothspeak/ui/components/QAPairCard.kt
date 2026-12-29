package com.slothspeak.ui.components

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.VolumeUp
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.unit.dp
import com.slothspeak.harness.MediaAttachment
import com.slothspeak.harness.MediaKind
import com.slothspeak.harness.SourceExtractor
import com.slothspeak.harness.TurnBlock
import com.slothspeak.harness.TurnTimeline
import com.slothspeak.tools.MediaStorage
import com.slothspeak.tools.OpenGraphFetcher
import com.slothspeak.tools.ToolTraceEntry
import com.slothspeak.tools.UrlSafetyValidator
import com.slothspeak.ui.theme.AccentGreen
import com.slothspeak.ui.theme.TextSecondary
import java.io.File
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

@Composable
fun QAPairCard(
    questionText: String,
    answerText: String?,
    timestamp: Long,
    audioFiles: List<File>?,
    onReplayClick: (() -> Unit)?,
    modifier: Modifier = Modifier,
    model: String? = null,
    reasoningEffort: String? = null,
    llmResponseSeconds: Int? = null,
    answerTextRich: String? = null,
    reasoningText: String? = null,
    /** Whether TTS is available so silent text replies can be read aloud. */
    canSpeak: Boolean = false,
    /** Called when the speaker button is tapped (synthesize/replay + play). */
    onSpeakClick: (() -> Unit)? = null,
    /** Tools the model used for this answer; adapted into [TurnTimeline] when [timeline] is null. */
    toolTrace: List<ToolTraceEntry> = emptyList(),
    timeline: TurnTimeline? = null,
    wasStopped: Boolean = false,
    autoLoadExternalImages: Boolean = true,
    openGraphPreviewsEnabled: Boolean = false,
    openGraphFetcher: OpenGraphFetcher? = null,
    mediaStorage: MediaStorage? = null,
    onApprovalClick: ((TurnBlock.ToolCall) -> Unit)? = null,
    onInterruptSteerClick: ((TurnBlock.Steer) -> Unit)? = null,
    onOpenUrl: ((String) -> Unit)? = null
) {
    val context = LocalContext.current
    val uriHandler = LocalUriHandler.current
    // `SimpleDateFormat` is expensive to build and only depends on the locale; never rebuild it
    // on the per-token recompositions of a streaming turn.
    val locale = Locale.getDefault()
    val timeFormat = remember(locale) { SimpleDateFormat("h:mm a", locale) }
    val hasMetadata = model != null || llmResponseSeconds != null
    val displayAnswerText = answerTextRich ?: answerText

    val effectiveTimeline = remember(timeline, reasoningText, toolTrace, displayAnswerText) {
        if (timeline != null &&
            (timeline.blocks.isNotEmpty() ||
                timeline.sources.isNotEmpty() ||
                timeline.media.isNotEmpty() ||
                timeline.wasStopped)
        ) {
            timeline
        } else {
            TurnTimeline.fromLegacy(
                reasoningText = reasoningText,
                toolCallsJson = if (toolTrace.isEmpty()) null else ToolTraceEntry.toJson(toolTrace),
                answerText = displayAnswerText
            )
        }
    }

    val effectiveWasStopped = effectiveTimeline.wasStopped || wasStopped

    val effectiveAnswerText = remember(displayAnswerText, effectiveTimeline) {
        displayAnswerText?.takeIf { it.isNotBlank() }
            ?: effectiveTimeline.blocks
                .filterIsInstance<TurnBlock.Text>()
                .map { it.markdown }
                .filter { it.isNotBlank() }
                .joinToString("\n\n")
                .ifBlank { null }
    }

    val effectiveSources = remember(effectiveTimeline) {
        effectiveTimeline.sources.ifEmpty { SourceExtractor.extract(effectiveTimeline) }
    }

    val safeOpenUrl: (String) -> Unit = remember(onOpenUrl, uriHandler) {
        { url ->
            if (UrlSafetyValidator.isSafeClickUrl(url)) {
                if (onOpenUrl != null) {
                    onOpenUrl(url)
                } else {
                    try {
                        uriHandler.openUri(url)
                    } catch (_: Exception) {
                        // Swallow unopenable URIs so malformed links never crash the UI.
                    }
                }
            }
        }
    }

    var lightboxAttachment by remember { mutableStateOf<MediaAttachment?>(null) }

    // Stable identity across streaming recompositions: it only captures the remembered
    // `lightboxAttachment` state, so `TurnTimelineView` -> `MarkdownText` do not see a fresh
    // lambda (and re-create their image transformer / components) on every ~75 ms token chunk.
    val openImageLightbox: (String, String?) -> Unit = remember {
        { uri, alt ->
            if (UrlSafetyValidator.isSafeExternalHttpsUrl(uri)) {
                lightboxAttachment = MediaAttachment(
                    id = "md-lightbox-$uri",
                    kind = MediaKind.REMOTE_IMAGE,
                    uri = uri,
                    altText = alt
                )
            }
        }
    }

    Card(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(12.dp),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surface
        )
    ) {
        Column(
            modifier = Modifier.padding(16.dp)
        ) {
            // Question
            SelectionContainer {
                Text(
                    text = questionText,
                    style = MaterialTheme.typography.bodyLarge,
                    color = AccentGreen
                )
            }

            if (effectiveTimeline.blocks.isNotEmpty() || effectiveWasStopped) {
                Spacer(modifier = Modifier.height(12.dp))

                TurnTimelineView(
                    blocks = effectiveTimeline.blocks,
                    wasStopped = effectiveWasStopped,
                    autoLoadExternalImages = autoLoadExternalImages,
                    onApprovalClick = onApprovalClick,
                    onInterruptSteerClick = onInterruptSteerClick,
                    onOpenUrl = safeOpenUrl,
                    onImageClick = openImageLightbox
                )
            }

            if (effectiveTimeline.media.isNotEmpty()) {
                Spacer(modifier = Modifier.height(10.dp))
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    effectiveTimeline.media.forEach { attachment ->
                        key(attachment.id) {
                            InlineImageBlock(
                                attachment = attachment,
                                mediaStorage = mediaStorage,
                                autoLoadExternalImages = autoLoadExternalImages,
                                onImageClick = { clicked -> lightboxAttachment = clicked },
                                onOpenUrl = safeOpenUrl
                            )
                        }
                    }
                }
            }

            if (effectiveSources.isNotEmpty()) {
                Spacer(modifier = Modifier.height(12.dp))
                SourcesRow(
                    sources = effectiveSources,
                    onOpenUrl = safeOpenUrl,
                    openGraphFetcher = openGraphFetcher,
                    enableOpenGraphPreviews = openGraphPreviewsEnabled,
                    autoLoadExternalImages = autoLoadExternalImages
                )
            }

            Spacer(modifier = Modifier.height(8.dp))

            if (hasMetadata) {
                // Metadata section
                Column {
                    // Line 1: Date/time with ordinal suffix
                    Text(
                        text = formatTimestampWithOrdinal(timestamp),
                        style = MaterialTheme.typography.bodySmall,
                        color = TextSecondary
                    )

                    // Line 2: Model + reasoning effort
                    if (model != null) {
                        Text(
                            text = formatModelDisplay(model, reasoningEffort),
                            style = MaterialTheme.typography.bodySmall,
                            color = TextSecondary
                        )
                    }

                    // Line 3: Response time
                    if (llmResponseSeconds != null) {
                        Text(
                            text = "$llmResponseSeconds seconds",
                            style = MaterialTheme.typography.bodySmall,
                            color = TextSecondary
                        )
                    }
                }

                Spacer(modifier = Modifier.height(4.dp))

                // Bottom row: copy + speaker/replay buttons
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Spacer(modifier = Modifier.weight(1f))
                    if (effectiveAnswerText != null) {
                        IconButton(
                            onClick = { copyQAToClipboard(context, questionText, effectiveAnswerText) },
                            modifier = Modifier.size(36.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Default.ContentCopy,
                                contentDescription = "Copy",
                                tint = TextSecondary
                            )
                        }
                    }
                    if (shouldShowSpeaker(effectiveAnswerText, audioFiles, canSpeak, onSpeakClick, onReplayClick)) {
                        IconButton(
                            onClick = { (onSpeakClick ?: onReplayClick)?.invoke() },
                            modifier = Modifier.size(36.dp)
                        ) {
                            Icon(
                                imageVector = Icons.AutoMirrored.Filled.VolumeUp,
                                contentDescription = "Read aloud",
                                tint = AccentGreen
                            )
                        }
                    }
                    if (audioFiles != null && onReplayClick != null) {
                        IconButton(
                            onClick = onReplayClick,
                            modifier = Modifier.size(36.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Default.PlayArrow,
                                contentDescription = "Replay",
                                tint = AccentGreen
                            )
                        }
                    }
                }
            } else {
                // Fallback for old records without metadata
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = timeFormat.format(Date(timestamp)),
                        style = MaterialTheme.typography.bodySmall,
                        color = TextSecondary
                    )

                    Spacer(modifier = Modifier.weight(1f))

                    if (effectiveAnswerText != null) {
                        IconButton(
                            onClick = { copyQAToClipboard(context, questionText, effectiveAnswerText) },
                            modifier = Modifier.size(36.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Default.ContentCopy,
                                contentDescription = "Copy",
                                tint = TextSecondary
                            )
                        }
                    }

                    if (shouldShowSpeaker(effectiveAnswerText, audioFiles, canSpeak, onSpeakClick, onReplayClick)) {
                        IconButton(
                            onClick = { (onSpeakClick ?: onReplayClick)?.invoke() },
                            modifier = Modifier.size(36.dp)
                        ) {
                            Icon(
                                imageVector = Icons.AutoMirrored.Filled.VolumeUp,
                                contentDescription = "Read aloud",
                                tint = AccentGreen
                            )
                        }
                    }

                    if (audioFiles != null && onReplayClick != null) {
                        IconButton(
                            onClick = onReplayClick,
                            modifier = Modifier.size(36.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Default.PlayArrow,
                                contentDescription = "Replay",
                                tint = AccentGreen
                            )
                        }
                    }
                }
            }
        }
    }

    lightboxAttachment?.let { attachment ->
        val imageModel: Any? = when (attachment.kind) {
            MediaKind.REMOTE_IMAGE -> attachment.uri
            MediaKind.LOCAL_FILE_IMAGE -> mediaStorage?.resolveFile(attachment.uri)
        }
        val canOpenExternal = attachment.kind == MediaKind.REMOTE_IMAGE &&
            UrlSafetyValidator.isSafeClickUrl(attachment.uri)
        ImageLightboxDialog(
            imageModel = imageModel,
            onDismiss = { lightboxAttachment = null },
            altText = attachment.altText,
            onShareOrOpen = if (canOpenExternal) {
                { safeOpenUrl(attachment.uri) }
            } else {
                null
            },
            shareOrOpenContentDescription = "Open image",
            isShareAction = false
        )
    }
}

/**
 * Speaker button visibility: the card has an answer plus a way to voice it
 * (audio already exists, or TTS is configured), and a click handler is wired.
 */
private fun shouldShowSpeaker(
    displayAnswerText: String?,
    audioFiles: List<File>?,
    canSpeak: Boolean,
    onSpeakClick: (() -> Unit)?,
    onReplayClick: (() -> Unit)?
): Boolean {
    if (displayAnswerText == null) return false
    if (onSpeakClick == null && onReplayClick == null) return false
    return audioFiles != null || canSpeak
}

private fun formatTimestampWithOrdinal(timestamp: Long): String {
    val cal = Calendar.getInstance().apply { timeInMillis = timestamp }
    val day = cal.get(Calendar.DAY_OF_MONTH)
    val suffix = getDayOrdinalSuffix(day)
    val dateFormat = SimpleDateFormat("h:mm a MMM d", Locale.getDefault())
    return "${dateFormat.format(Date(timestamp))}$suffix"
}

internal fun formatModelDisplay(model: String, reasoningEffort: String?): String {
    val displayName = when (model) {
        "gpt-6.2-astra" -> "GPT 6.2 Astra"
        "gpt-6.2-sol" -> "GPT 6.2 Sol"
        "gpt-6.1-terra" -> "GPT 6.1 Terra"
        "gpt-6-luna" -> "GPT 6 Luna"
        "gemini-4-carbon" -> "Gemini 4 Carbon"
        "gemini-4-neon" -> "Gemini 4 Neon"
        "gemini-4-hydrogen" -> "Gemini 4 Hydrogen"
        "gemini-4-argon" -> "Gemini 4 Argon"
        "claude-fable-5-2" -> "Claude Fable 5.2"
        "claude-opus-5-5" -> "Claude Opus 5.5"
        "claude-sonnet-5-5" -> "Claude Sonnet 5.5"
        "claude-haiku-5-5" -> "Claude Haiku 5.5"
        "grok-4.7" -> "Grok 4.7"
        // Historical rows keep their original labels.
        "gpt-5.5-pro" -> "GPT 5.5 Pro"
        "gpt-5.5" -> "GPT 5.5"
        "gemini-3.1-pro-preview" -> "Gemini 3.1 Pro"
        "gemini-3.5-pro-preview" -> "Gemini 3.5 Pro"
        "claude-opus-4-8" -> "Claude Opus 4.8"
        "grok-4.3" -> "Grok 4.3"
        "o3-deep-research" -> "Deep Research"
        "deep-research-max-preview-04-2026" -> "Gemini Deep Research"
        else -> model.replace("gpt-", "GPT ").replace("-", " ")
    }
    return if (reasoningEffort != null) "$displayName $reasoningEffort" else displayName
}

private fun copyQAToClipboard(context: Context, question: String, answer: String) {
    val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
    val text = "Q: $question\n\nA: $answer"
    clipboard.setPrimaryClip(ClipData.newPlainText("SlothSpeak Q&A", text))
}

private fun getDayOrdinalSuffix(day: Int): String {
    return when {
        day in 11..13 -> "th"
        day % 10 == 1 -> "st"
        day % 10 == 2 -> "nd"
        day % 10 == 3 -> "rd"
        else -> "th"
    }
}