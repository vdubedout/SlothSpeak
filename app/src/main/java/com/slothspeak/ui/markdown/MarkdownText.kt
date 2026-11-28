package com.slothspeak.ui.markdown

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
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
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.withLink
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.slothspeak.ui.markdown.MarkdownParser.Block
import com.slothspeak.ui.markdown.MarkdownParser.Inline
import com.slothspeak.ui.theme.AccentGreen
import com.slothspeak.ui.theme.SurfaceVariant
import com.slothspeak.ui.theme.TextSecondary

/**
 * Renders LLM markdown (headings, emphasis, inline code, links, fenced code
 * blocks, lists, blockquotes, tables, horizontal rules) with Compose, styled
 * for SlothSpeak's dark theme. Plain text renders exactly like a plain
 * [Text], so non-markdown answers have zero visual change.
 *
 * Blocks are parsed once per [markdown] value and remembered, so recomposition
 * never re-parses.
 */
@Composable
fun MarkdownText(
    markdown: String,
    modifier: Modifier = Modifier,
    color: Color = MaterialTheme.colorScheme.onSurface,
    style: TextStyle = MaterialTheme.typography.bodyMedium
) {
    val blocks = remember(markdown) { MarkdownParser.parse(markdown) }
    Column(
        modifier = modifier,
        verticalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        blocks.forEachIndexed { index, block ->
            BlockView(block, color, style, isFirst = index == 0)
        }
    }
}

@Composable
private fun BlockView(block: Block, color: Color, baseStyle: TextStyle, isFirst: Boolean) {
    when (block) {
        is Block.Heading -> HeadingView(block, color, isFirst)
        is Block.Paragraph -> InlineText(block.inlines, color, baseStyle, Modifier.fillMaxWidth())
        is Block.CodeBlock -> CodeBlockView(block, color)
        is Block.Quote -> QuoteView(block, color, baseStyle)
        is Block.ListBlock -> ListView(block, color, baseStyle, depth = 0)
        is Block.Table -> TableView(block, color, baseStyle)
        Block.HorizontalRule -> HorizontalDivider(
            modifier = Modifier
                .fillMaxWidth()
                .padding(vertical = 2.dp),
            thickness = 1.dp,
            color = AccentGreen.copy(alpha = 0.35f)
        )
    }
}

@Composable
private fun HeadingView(heading: Block.Heading, color: Color, isFirst: Boolean) {
    val style = when (heading.level) {
        1 -> MaterialTheme.typography.titleLarge
        2 -> MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold)
        3 -> MaterialTheme.typography.titleMedium.copy(
            fontWeight = FontWeight.SemiBold,
            fontSize = 15.sp
        )
        4 -> MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight.SemiBold)
        5 -> MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.SemiBold)
        else -> MaterialTheme.typography.bodyMedium.copy(
            fontWeight = FontWeight.SemiBold,
            fontSize = 13.sp
        )
    }
    Text(
        text = MarkdownParser.plainText(heading.inlines),
        style = style,
        color = color,
        modifier = Modifier.padding(top = if (isFirst) 0.dp else 4.dp, bottom = 2.dp)
    )
}

/**
 * A paragraph of inline nodes rendered as one [AnnotatedString]: emphasis via
 * [SpanStyle], inline code with a monospace + tinted-background span, links in
 * accent green + underline opened through [LocalUriHandler] (never crashing on
 * malformed URIs).
 */
@Composable
private fun InlineText(
    inlines: List<Inline>,
    color: Color,
    baseStyle: TextStyle,
    modifier: Modifier = Modifier
) {
    val uriHandler = LocalUriHandler.current
    val annotated = remember(inlines, color, baseStyle) {
        buildAnnotatedString {
            appendInlines(this, inlines, color) { url -> openUriSafely(uriHandler, url) }
        }
    }
    Text(
        text = annotated,
        style = baseStyle,
        color = color,
        modifier = modifier
    )
}

private fun appendInlines(
    builder: AnnotatedString.Builder,
    inlines: List<Inline>,
    color: Color,
    onOpenLink: (String) -> Unit
) {
    for (inline in inlines) {
        when (inline) {
            is Inline.Text -> builder.append(inline.text)
            is Inline.Code -> builder.withStyle(
                SpanStyle(
                    fontFamily = FontFamily.Monospace,
                    background = SurfaceVariant,
                    color = color
                )
            ) {
                append(inline.code)
            }
            is Inline.Bold -> builder.withStyle(SpanStyle(fontWeight = FontWeight.Bold)) {
                appendInlines(builder, inline.children, color, onOpenLink)
            }
            is Inline.Italic -> builder.withStyle(SpanStyle(fontStyle = FontStyle.Italic)) {
                appendInlines(builder, inline.children, color, onOpenLink)
            }
            is Inline.BoldItalic -> builder.withStyle(
                SpanStyle(fontWeight = FontWeight.Bold, fontStyle = FontStyle.Italic)
            ) {
                appendInlines(builder, inline.children, color, onOpenLink)
            }
            is Inline.Strikethrough -> builder.withStyle(
                SpanStyle(textDecoration = TextDecoration.LineThrough)
            ) {
                appendInlines(builder, inline.children, color, onOpenLink)
            }
            is Inline.Link -> builder.withLink(
                LinkAnnotation.Url(
                    inline.url,
                    TextLinkStyles(
                        style = SpanStyle(
                            color = AccentGreen,
                            textDecoration = TextDecoration.Underline
                        )
                    )
                ) { _ -> onOpenLink(inline.url) }
            ) {
                appendInlines(builder, inline.children, color, onOpenLink)
            }
        }
    }
}

/** Malformed/unhandled URIs must never crash the UI, so opening is wrapped. */
private fun openUriSafely(uriHandler: UriHandler, url: String) {
    try {
        uriHandler.openUri(url)
    } catch (_: Exception) {
        // Swallow: an unopenable link must not take down the chat UI.
    }
}

@Composable
private fun CodeBlockView(block: Block.CodeBlock, color: Color) {
    val context = LocalContext.current
    Surface(
        color = SurfaceVariant,
        shape = RoundedCornerShape(8.dp),
        modifier = Modifier.fillMaxWidth()
    ) {
        Row(
            modifier = Modifier.padding(start = 12.dp, end = 4.dp, top = 6.dp, bottom = 8.dp),
            verticalAlignment = Alignment.Top
        ) {
            Column(modifier = Modifier.weight(1f)) {
                if (block.language != null) {
                    Text(
                        text = block.language,
                        style = MaterialTheme.typography.labelSmall,
                        color = TextSecondary
                    )
                    Spacer(modifier = Modifier.height(2.dp))
                }
                Text(
                    text = block.code,
                    style = LocalTextStyle.current.copy(
                        fontFamily = FontFamily.Monospace,
                        fontSize = 13.sp,
                        lineHeight = 18.sp
                    ),
                    color = color,
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState())
                )
            }
            Spacer(modifier = Modifier.width(4.dp))
            IconButton(
                onClick = {
                    copyToClipboard(context, block.code)
                },
                modifier = Modifier.size(28.dp)
            ) {
                Icon(
                    imageVector = Icons.Default.ContentCopy,
                    contentDescription = "Copy code",
                    tint = TextSecondary,
                    modifier = Modifier.size(16.dp)
                )
            }
        }
    }
}

@Composable
private fun QuoteView(quote: Block.Quote, color: Color, baseStyle: TextStyle) {
    Surface(
        color = SurfaceVariant.copy(alpha = 0.5f),
        shape = RoundedCornerShape(4.dp),
        modifier = Modifier.fillMaxWidth()
    ) {
        Row(modifier = Modifier.height(IntrinsicSize.Min)) {
            Box(
                modifier = Modifier
                    .width(3.dp)
                    .fillMaxHeight()
                    .background(AccentGreen.copy(alpha = 0.7f))
            )
            Column(
                modifier = Modifier
                    .weight(1f)
                    .padding(start = 10.dp, end = 10.dp, top = 4.dp, bottom = 4.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                quote.blocks.forEach { block ->
                    BlockView(block, color, baseStyle, isFirst = false)
                }
            }
        }
    }
}

@Composable
private fun ListView(list: Block.ListBlock, color: Color, baseStyle: TextStyle, depth: Int) {
    Column(
        verticalArrangement = Arrangement.spacedBy(2.dp),
        modifier = Modifier.padding(top = if (depth == 0) 0.dp else 2.dp)
    ) {
        list.items.forEachIndexed { index, item ->
            Row {
                Text(
                    text = if (list.ordered) "${list.start + index}." else "•",
                    style = baseStyle,
                    color = color,
                    modifier = Modifier.width(22.dp)
                )
                Column(modifier = Modifier.weight(1f)) {
                    if (item.inlines.isNotEmpty()) {
                        InlineText(item.inlines, color, baseStyle, Modifier.fillMaxWidth())
                    }
                    item.children.forEach { child ->
                        if (child is Block.ListBlock) {
                            ListView(child, color, baseStyle, depth + 1)
                        } else {
                            BlockView(child, color, baseStyle, isFirst = false)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun TableView(table: Block.Table, color: Color, baseStyle: TextStyle) {
    Surface(
        color = SurfaceVariant.copy(alpha = 0.5f),
        shape = RoundedCornerShape(8.dp),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier.horizontalScroll(rememberScrollState())
        ) {
            TableRow(
                cells = table.header,
                color = color,
                baseStyle = baseStyle,
                header = true
            )
            HorizontalDivider(
                thickness = 1.dp,
                color = AccentGreen.copy(alpha = 0.35f)
            )
            table.rows.forEachIndexed { index, row ->
                TableRow(cells = row, color = color, baseStyle = baseStyle, header = false)
                if (index < table.rows.lastIndex) {
                    HorizontalDivider(
                        thickness = 1.dp,
                        color = AccentGreen.copy(alpha = 0.15f)
                    )
                }
            }
        }
    }
}

@Composable
private fun TableRow(
    cells: List<List<Inline>>,
    color: Color,
    baseStyle: TextStyle,
    header: Boolean
) {
    Row(modifier = Modifier.height(IntrinsicSize.Min)) {
        cells.forEachIndexed { index, cell ->
            if (index > 0) {
                Box(
                    modifier = Modifier
                        .width(1.dp)
                        .fillMaxHeight()
                        .background(AccentGreen.copy(alpha = 0.15f))
                )
            }
            Text(
                text = MarkdownParser.plainText(cell),
                style = if (header) baseStyle.copy(fontWeight = FontWeight.Bold) else baseStyle,
                color = color,
                modifier = Modifier
                    .width(140.dp)
                    .padding(horizontal = 10.dp, vertical = 8.dp)
            )
        }
    }
}

/** Shared clipboard helper (code blocks copy their raw code). */
private fun copyToClipboard(context: Context, text: String) {
    val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
    clipboard.setPrimaryClip(ClipData.newPlainText("SlothSpeak code", text))
}
