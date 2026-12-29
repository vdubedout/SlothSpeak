package com.slothspeak.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Public
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil3.ImageLoader
import coil3.compose.AsyncImage
import com.slothspeak.harness.SourceExtractor
import com.slothspeak.harness.SourceItem
import com.slothspeak.tools.OpenGraphFetcher
import com.slothspeak.tools.OpenGraphMetadata
import com.slothspeak.tools.UrlSafetyValidator
import com.slothspeak.ui.theme.AccentGreen
import com.slothspeak.ui.theme.PureWhite
import com.slothspeak.ui.theme.SurfaceDark
import com.slothspeak.ui.theme.SurfaceVariant
import com.slothspeak.ui.theme.TextSecondary

/**
 * Compact dark preview card for a web [SourceItem].
 *
 * Displays a domain header row (globe icon + domain pill + optional age), a SemiBold title
 * (max 2 lines), an optional description snippet (max 2 lines), and an optional SSRF-validated
 * thumbnail loaded via [SsrfSafeCoilImageLoader]. When [openGraphFetcher] is supplied and
 * [enableOpenGraphPreviews] is enabled for a source lacking a snippet, performs non-blocking
 * Tier 2 OpenGraph hydration in a [LaunchedEffect].
 */
@Composable
fun LinkPreviewCard(
    source: SourceItem,
    onOpenUrl: (String) -> Unit,
    modifier: Modifier = Modifier,
    openGraphFetcher: OpenGraphFetcher? = null,
    enableOpenGraphPreviews: Boolean = false,
    autoLoadExternalImages: Boolean = true,
    imageLoader: ImageLoader? = null
) {
    val context = LocalContext.current
    val resolvedLoader = remember(context, imageLoader) {
        imageLoader ?: SsrfSafeCoilImageLoader.get(context)
    }

    var hydratedMeta by remember(source.url) { mutableStateOf<OpenGraphMetadata?>(null) }

    LaunchedEffect(source.url, openGraphFetcher, enableOpenGraphPreviews, source.snippet) {
        if (openGraphFetcher != null && enableOpenGraphPreviews && source.snippet.isNullOrBlank()) {
            hydratedMeta = openGraphFetcher.fetch(source.url)
        }
    }

    val effectiveDomain = remember(source.domain, source.url, hydratedMeta) {
        source.domain.trim()
            .ifBlank { hydratedMeta?.domain.orEmpty().trim() }
            .ifBlank { SourceExtractor.domainOf(source.url) }
            .ifBlank { source.url }
    }

    val effectiveTitle = remember(source.title, source.url, effectiveDomain, hydratedMeta) {
        val rawTitle = source.title.trim()
        val rawHostPath = SourceExtractor.formatHostAndPath(source.url)
        val isGeneric = rawTitle.isBlank() ||
            rawTitle.equals(source.url, ignoreCase = true) ||
            rawTitle.equals(effectiveDomain, ignoreCase = true) ||
            rawTitle.equals(rawHostPath, ignoreCase = true)
        when {
            !isGeneric -> rawTitle
            !hydratedMeta?.title.isNullOrBlank() -> hydratedMeta!!.title!!.trim()
            rawTitle.isNotBlank() -> rawTitle
            else -> effectiveDomain
        }
    }

    val effectiveSnippet = remember(source.snippet, hydratedMeta) {
        source.snippet?.trim()?.ifBlank { null }
            ?: hydratedMeta?.description?.trim()?.ifBlank { null }
    }

    val effectiveAge = remember(source.age) {
        source.age?.trim()?.ifBlank { null }
    }

    val safeThumbnailUrl = remember(source.thumbnailUrl, hydratedMeta) {
        source.thumbnailUrl?.trim()?.takeIf { UrlSafetyValidator.isSafeExternalHttpsUrl(it) }
            ?: hydratedMeta?.imageUrl?.trim()?.takeIf { UrlSafetyValidator.isSafeExternalHttpsUrl(it) }
    }

    val canOpenUrl = remember(source.url) {
        UrlSafetyValidator.isSafeClickUrl(source.url)
    }

    Surface(
        modifier = modifier
            .clip(RoundedCornerShape(12.dp))
            .clickable(enabled = canOpenUrl) {
                if (UrlSafetyValidator.isSafeClickUrl(source.url)) {
                    onOpenUrl(source.url)
                }
            },
        shape = RoundedCornerShape(12.dp),
        color = SurfaceVariant,
        border = BorderStroke(1.dp, PureWhite.copy(alpha = 0.08f))
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(12.dp)
        ) {
            // Header row: globe icon + domain pill + optional age
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Surface(
                    shape = RoundedCornerShape(6.dp),
                    color = SurfaceDark,
                    modifier = Modifier.weight(1f, fill = false)
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            imageVector = Icons.Default.Public,
                            contentDescription = null,
                            tint = AccentGreen,
                            modifier = Modifier.size(12.dp)
                        )
                        Spacer(modifier = Modifier.width(4.dp))
                        Text(
                            text = effectiveDomain,
                            style = MaterialTheme.typography.labelSmall,
                            color = PureWhite,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }

                if (effectiveAge != null) {
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(
                        text = effectiveAge,
                        style = MaterialTheme.typography.labelSmall,
                        color = TextSecondary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }

            Spacer(modifier = Modifier.height(8.dp))

            // Body row: title + snippet on the left, optional thumbnail on the right
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.Top
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = effectiveTitle,
                        style = MaterialTheme.typography.bodyMedium.copy(
                            fontWeight = FontWeight.SemiBold
                        ),
                        color = PureWhite,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )

                    if (effectiveSnippet != null) {
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(
                            text = effectiveSnippet,
                            style = MaterialTheme.typography.bodySmall,
                            color = TextSecondary,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }

                if (autoLoadExternalImages && safeThumbnailUrl != null) {
                    Spacer(modifier = Modifier.width(10.dp))
                    AsyncImage(
                        model = safeThumbnailUrl,
                        contentDescription = null,
                        imageLoader = resolvedLoader,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier
                            .size(56.dp)
                            .clip(RoundedCornerShape(8.dp))
                            .background(SurfaceDark)
                    )
                }
            }
        }
    }
}
