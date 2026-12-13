package com.slothspeak.ui.markdown

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil3.ImageLoader
import coil3.compose.rememberAsyncImagePainter
import coil3.request.ImageRequest
import com.mikepenz.markdown.coil3.Coil3ImageTransformerImpl
import com.mikepenz.markdown.compose.components.markdownComponents
import com.mikepenz.markdown.compose.elements.MarkdownHighlightedCodeBlock
import com.mikepenz.markdown.compose.elements.MarkdownHighlightedCodeFence
import com.mikepenz.markdown.compose.elements.MarkdownParagraph
import com.mikepenz.markdown.m3.Markdown
import com.mikepenz.markdown.m3.markdownColor
import com.mikepenz.markdown.m3.markdownTypography
import com.mikepenz.markdown.model.ImageData
import com.mikepenz.markdown.model.ImageTransformer
import com.mikepenz.markdown.model.PlaceholderConfig
import com.mikepenz.markdown.model.markdownPadding
import com.mikepenz.markdown.model.rememberMarkdownState
import com.mikepenz.markdown.utils.getUnescapedTextInNode
import com.slothspeak.harness.MediaAttachment
import com.slothspeak.harness.MediaKind
import com.slothspeak.tools.UrlSafetyValidator
import com.slothspeak.ui.components.ImageLightboxDialog
import com.slothspeak.ui.components.InlineImageBlock
import com.slothspeak.ui.components.SsrfSafeCoilImageLoader
import com.slothspeak.ui.theme.AccentGreen
import com.slothspeak.ui.theme.SurfaceVariant
import dev.snipme.highlights.Highlights
import dev.snipme.highlights.model.SyntaxThemes
import org.intellij.markdown.IElementType
import org.intellij.markdown.MarkdownElementTypes
import org.intellij.markdown.MarkdownTokenTypes
import org.intellij.markdown.ast.ASTNode

private val ALLOWED_URI_SCHEMES = setOf("http", "https", "mailto")

/** Allow-lists safe web/mail link schemes so untrusted LLM links cannot launch arbitrary intents. */
internal fun isAllowedMarkdownUri(uri: String): Boolean {
    val scheme = uri.substringBefore(':', missingDelimiterValue = "").lowercase()
    return scheme in ALLOWED_URI_SCHEMES
}

/**
 * SSRF-hardened Coil 3 [ImageTransformer] for inline Markdown images.
 *
 * Blocks all non-HTTPS, localhost, and private-network URLs via [UrlSafetyValidator] before
 * any request is issued, routes all allowed image fetches through [imageLoader] (never the
 * unsandboxed singleton), and respects [autoLoadExternalImages].
 */
internal class SsrfSafeCoil3ImageTransformer(
    private val imageLoader: ImageLoader,
    private val autoLoadExternalImages: Boolean,
    private val onImageClick: ((String, String?) -> Unit)? = null
) : ImageTransformer {

    @Composable
    override fun transform(link: String): ImageData? {
        if (!autoLoadExternalImages) return null
        val trimmed = link.trim()
        if (!UrlSafetyValidator.isSafeExternalHttpsUrl(trimmed)) return null

        val context = LocalContext.current
        val request = remember(context, trimmed) {
            ImageRequest.Builder(context)
                .data(trimmed)
                .size(coil3.size.Size.ORIGINAL)
                .build()
        }
        val painter = rememberAsyncImagePainter(
            model = request,
            imageLoader = imageLoader
        )
        val imageModifier = if (onImageClick != null) {
            Modifier
                .clip(RoundedCornerShape(8.dp))
                .clickable { onImageClick.invoke(trimmed, null) }
        } else {
            Modifier.clip(RoundedCornerShape(8.dp))
        }
        return ImageData(
            painter = painter,
            modifier = imageModifier,
            contentDescription = trimmed
        )
    }

    @Composable
    override fun intrinsicSize(painter: Painter): Size {
        return Coil3ImageTransformerImpl.intrinsicSize(painter)
    }

    override fun placeholderConfig(
        density: Density,
        containerSize: Size,
        intrinsicImageSize: Size
    ): PlaceholderConfig {
        if (!autoLoadExternalImages) {
            return PlaceholderConfig(size = Size(1f, 1f))
        }
        val base = Coil3ImageTransformerImpl.placeholderConfig(
            density = density,
            containerSize = containerSize,
            intrinsicImageSize = intrinsicImageSize
        )
        val clampedHeight = base.size.height.coerceAtMost(MAX_INLINE_IMAGE_HEIGHT_SP)
        return if (clampedHeight < base.size.height && base.size.height > 0f) {
            val scale = clampedHeight / base.size.height
            base.copy(size = Size(base.size.width * scale, clampedHeight))
        } else {
            base
        }
    }

    companion object {
        private const val MAX_INLINE_IMAGE_HEIGHT_SP = 280f
    }
}

/**
 * Renders LLM markdown (headings, emphasis, inline code, links, images, syntax-highlighted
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
    ),
    autoLoadExternalImages: Boolean = true,
    onImageClick: ((String, String?) -> Unit)? = null,
    imageLoader: ImageLoader? = null
) {
    val context = LocalContext.current
    val resolvedImageLoader = remember(context, imageLoader) {
        imageLoader ?: SsrfSafeCoilImageLoader.get(context)
    }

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

    var lightboxImage by remember { mutableStateOf<Pair<String, String?>?>(null) }

    val handleImageClick: (String, String?) -> Unit = remember(onImageClick) {
        { url, alt ->
            if (onImageClick != null) {
                onImageClick(url, alt)
            } else if (UrlSafetyValidator.isSafeExternalHttpsUrl(url)) {
                lightboxImage = url to alt
            }
        }
    }

    val imageTransformer = remember(resolvedImageLoader, autoLoadExternalImages, handleImageClick) {
        SsrfSafeCoil3ImageTransformer(
            imageLoader = resolvedImageLoader,
            autoLoadExternalImages = autoLoadExternalImages,
            onImageClick = handleImageClick
        )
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

    val components = remember(
        highlightsBuilder,
        autoLoadExternalImages,
        resolvedImageLoader,
        handleImageClick,
        safeUriHandler
    ) {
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
            },
            paragraph = {
                val standaloneImage = extractStandaloneImageFromParagraph(it.content, it.node)
                if (standaloneImage != null) {
                    val (url, altText) = standaloneImage
                    InlineImageBlock(
                        attachment = MediaAttachment(
                            id = "md-block-img-$url",
                            kind = MediaKind.REMOTE_IMAGE,
                            uri = url,
                            altText = altText
                        ),
                        mediaStorage = null,
                        autoLoadExternalImages = autoLoadExternalImages,
                        onImageClick = { att -> handleImageClick(att.uri, att.altText) },
                        onOpenUrl = { uri -> safeUriHandler.openUri(uri) },
                        imageLoader = resolvedImageLoader
                    )
                } else {
                    MarkdownParagraph(
                        content = it.content,
                        node = it.node,
                        style = it.typography.paragraph
                    )
                }
            },
            image = {
                val extracted = extractImageDestinationAndAlt(it.content, it.node)
                if (extracted != null) {
                    val (url, altText) = extracted
                    InlineImageBlock(
                        attachment = MediaAttachment(
                            id = "md-node-img-$url",
                            kind = MediaKind.REMOTE_IMAGE,
                            uri = url,
                            altText = altText
                        ),
                        mediaStorage = null,
                        autoLoadExternalImages = autoLoadExternalImages,
                        onImageClick = { att -> handleImageClick(att.uri, att.altText) },
                        onOpenUrl = { uri -> safeUriHandler.openUri(uri) },
                        imageLoader = resolvedImageLoader
                    )
                }
            }
        )
    }

    CompositionLocalProvider(LocalUriHandler provides safeUriHandler) {
        Markdown(
            markdownState = markdownState,
            colors = colors,
            typography = typography,
            padding = padding,
            imageTransformer = imageTransformer,
            components = components,
            modifier = modifier.fillMaxWidth()
        )
    }

    lightboxImage?.let { (url, alt) ->
        ImageLightboxDialog(
            imageModel = url,
            onDismiss = { lightboxImage = null },
            altText = alt,
            onShareOrOpen = if (UrlSafetyValidator.isSafeClickUrl(url)) {
                { safeUriHandler.openUri(url) }
            } else {
                null
            },
            shareOrOpenContentDescription = "Open image",
            imageLoader = resolvedImageLoader
        )
    }
}

private fun extractStandaloneImageFromParagraph(
    content: String,
    paragraphNode: ASTNode
): Pair<String, String?>? {
    val meaningfulChildren = paragraphNode.children.filter { child ->
        child.type != MarkdownTokenTypes.EOL && child.type != MarkdownTokenTypes.WHITE_SPACE
    }
    if (meaningfulChildren.size != 1) return null
    val onlyChild = meaningfulChildren[0]
    if (onlyChild.type != MarkdownElementTypes.IMAGE) return null
    return extractImageDestinationAndAlt(content, onlyChild)
}

private fun extractImageDestinationAndAlt(
    content: String,
    imageNode: ASTNode
): Pair<String, String?>? {
    val destination = imageNode
        .findDescendantOfType(MarkdownElementTypes.LINK_DESTINATION)
        ?.getUnescapedTextInNode(content)
        ?.trim()
        ?.ifBlank { null }
        ?: return null
    val rawAlt = imageNode
        .findDescendantOfType(MarkdownElementTypes.LINK_TEXT)
        ?.getUnescapedTextInNode(content)
        ?.trim()
        ?.removePrefix("[")
        ?.removeSuffix("]")
        ?.trim()
        ?.ifBlank { null }
    return destination to rawAlt
}

private fun ASTNode.findDescendantOfType(targetType: IElementType): ASTNode? {
    for (child in children) {
        if (child.type == targetType) return child
        val nested = child.findDescendantOfType(targetType)
        if (nested != null) return nested
    }
    return null
}
