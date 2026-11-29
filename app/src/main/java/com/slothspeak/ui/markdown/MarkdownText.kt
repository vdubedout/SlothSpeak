package com.slothspeak.ui.markdown

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.mikepenz.markdown.compose.components.markdownComponents
import com.mikepenz.markdown.compose.elements.MarkdownHighlightedCodeBlock
import com.mikepenz.markdown.compose.elements.MarkdownHighlightedCodeFence
import com.mikepenz.markdown.m3.Markdown
import com.mikepenz.markdown.m3.markdownColor
import com.mikepenz.markdown.m3.markdownTypography
import com.mikepenz.markdown.model.markdownPadding
import com.mikepenz.markdown.model.rememberMarkdownState
import com.slothspeak.ui.theme.AccentGreen
import com.slothspeak.ui.theme.SurfaceVariant
import dev.snipme.highlights.Highlights
import dev.snipme.highlights.model.SyntaxThemes

private val ALLOWED_URI_SCHEMES = setOf("http", "https", "mailto")

/** Allow-lists safe web/mail link schemes so untrusted LLM links cannot launch arbitrary intents. */
internal fun isAllowedMarkdownUri(uri: String): Boolean {
    val scheme = uri.substringBefore(':', missingDelimiterValue = "").lowercase()
    return scheme in ALLOWED_URI_SCHEMES
}

/**
 * Renders LLM markdown (headings, emphasis, inline code, links, syntax-highlighted
 * fenced/indented code blocks, lists, blockquotes, tables, horizontal rules) using
 * mikepenz's `multiplatform-markdown-renderer`, styled for SlothSpeak's dark theme.
 */
@Composable
fun MarkdownText(
    markdown: String,
    modifier: Modifier = Modifier,
    color: Color = MaterialTheme.colorScheme.onSurface,
    style: TextStyle = MaterialTheme.typography.bodyMedium.copy(
        fontSize = 15.sp,
        lineHeight = 21.sp
    )
) {
    val delegateUriHandler = LocalUriHandler.current
    val safeUriHandler = remember(delegateUriHandler) {
        object : UriHandler {
            override fun openUri(uri: String) {
                if (!isAllowedMarkdownUri(uri)) return
                try {
                    delegateUriHandler.openUri(uri)
                } catch (_: Exception) {
                    // Swallow unopenable URIs so malformed LLM links never crash the UI.
                }
            }
        }
    }

    val highlightsBuilder = remember {
        Highlights.Builder().theme(SyntaxThemes.atom(darkMode = true))
    }

    val markdownState = rememberMarkdownState(
        content = markdown,
        immediate = true
    )

    val colors = markdownColor(
        text = color,
        codeBackground = SurfaceVariant,
        inlineCodeBackground = SurfaceVariant,
        dividerColor = AccentGreen.copy(alpha = 0.35f),
        tableBackground = SurfaceVariant.copy(alpha = 0.5f)
    )

    val typography = markdownTypography(
        h1 = MaterialTheme.typography.titleLarge.copy(
            fontSize = 21.sp,
            lineHeight = 27.sp
        ),
        h2 = MaterialTheme.typography.titleMedium.copy(
            fontWeight = FontWeight.Bold,
            fontSize = 17.sp,
            lineHeight = 23.sp
        ),
        h3 = MaterialTheme.typography.titleMedium.copy(
            fontWeight = FontWeight.SemiBold,
            fontSize = 16.sp,
            lineHeight = 22.sp
        ),
        h4 = MaterialTheme.typography.bodyLarge.copy(
            fontWeight = FontWeight.SemiBold,
            fontSize = 16.sp,
            lineHeight = 22.sp
        ),
        h5 = MaterialTheme.typography.bodyMedium.copy(
            fontWeight = FontWeight.SemiBold,
            fontSize = 15.sp,
            lineHeight = 21.sp
        ),
        h6 = MaterialTheme.typography.bodyMedium.copy(
            fontWeight = FontWeight.SemiBold,
            fontSize = 14.sp,
            lineHeight = 20.sp
        ),
        text = style,
        code = style.copy(
            fontFamily = FontFamily.Monospace,
            fontSize = 14.sp,
            lineHeight = 19.sp
        ),
        inlineCode = style.copy(fontFamily = FontFamily.Monospace),
        quote = style,
        paragraph = style,
        ordered = style,
        bullet = style,
        list = style,
        textLink = TextLinkStyles(
            style = SpanStyle(
                color = AccentGreen,
                textDecoration = TextDecoration.Underline
            )
        ),
        table = style
    )

    val padding = markdownPadding(
        block = 4.dp,
        list = 2.dp
    )

    val components = remember(highlightsBuilder) {
        markdownComponents(
            codeFence = {
                MarkdownHighlightedCodeFence(
                    content = it.content,
                    node = it.node,
                    highlightsBuilder = highlightsBuilder,
                    showHeader = true
                )
            },
            codeBlock = {
                MarkdownHighlightedCodeBlock(
                    content = it.content,
                    node = it.node,
                    highlightsBuilder = highlightsBuilder,
                    showHeader = true
                )
            }
        )
    }

    CompositionLocalProvider(LocalUriHandler provides safeUriHandler) {
        Markdown(
            markdownState = markdownState,
            colors = colors,
            typography = typography,
            padding = padding,
            components = components,
            modifier = modifier.fillMaxWidth()
        )
    }
}
