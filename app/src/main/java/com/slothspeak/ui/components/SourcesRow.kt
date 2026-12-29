package com.slothspeak.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.OpenInNew
import androidx.compose.material.icons.filled.Public
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil3.ImageLoader
import com.slothspeak.harness.SourceExtractor
import com.slothspeak.harness.SourceItem
import com.slothspeak.tools.OpenGraphFetcher
import com.slothspeak.tools.UrlSafetyValidator
import com.slothspeak.ui.theme.AccentGreen
import com.slothspeak.ui.theme.PureWhite
import com.slothspeak.ui.theme.SurfaceVariant
import com.slothspeak.ui.theme.TextSecondary

/**
 * Horizontally scrollable `"Sources (N)"` strip displaying [LinkPreviewCard]s for rich sources
 * and compact domain chips for minimal-metadata sources. Renders nothing when [sources] is empty.
 */
@Composable
fun SourcesRow(
    sources: List<SourceItem>,
    onOpenUrl: (String) -> Unit,
    modifier: Modifier = Modifier,
    openGraphFetcher: OpenGraphFetcher? = null,
    enableOpenGraphPreviews: Boolean = false,
    autoLoadExternalImages: Boolean = true,
    imageLoader: ImageLoader? = null
) {
    if (sources.isEmpty()) return

    Column(modifier = modifier.fillMaxWidth()) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.fillMaxWidth()
        ) {
            Icon(
                imageVector = Icons.Default.Public,
                contentDescription = null,
                tint = AccentGreen,
                modifier = Modifier.size(14.dp)
            )
            Spacer(modifier = Modifier.width(6.dp))
            Text(
                text = "Sources (${sources.size})",
                style = MaterialTheme.typography.labelLarge.copy(
                    fontWeight = FontWeight.SemiBold
                ),
                color = TextSecondary
            )
        }

        Spacer(modifier = Modifier.height(8.dp))

        LazyRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.Top,
            contentPadding = PaddingValues(end = 4.dp)
        ) {
            itemsIndexed(
                items = sources,
                key = { index, item -> "${index}_${item.url}" }
            ) { _, source ->
                val showRichCard = remember(source, enableOpenGraphPreviews, openGraphFetcher) {
                    source.hasRichPreviewMetadata() ||
                        (enableOpenGraphPreviews && openGraphFetcher != null)
                }

                if (showRichCard) {
                    LinkPreviewCard(
                        source = source,
                        onOpenUrl = onOpenUrl,
                        openGraphFetcher = openGraphFetcher,
                        enableOpenGraphPreviews = enableOpenGraphPreviews,
                        autoLoadExternalImages = autoLoadExternalImages,
                        imageLoader = imageLoader,
                        modifier = Modifier
                            .width(240.dp)
                            .heightIn(min = 104.dp)
                    )
                } else {
                    CompactSourceChip(
                        source = source,
                        onOpenUrl = onOpenUrl
                    )
                }
            }
        }
    }
}

@Composable
private fun CompactSourceChip(
    source: SourceItem,
    onOpenUrl: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    val label = remember(source.domain, source.title, source.url) {
        source.domain.trim()
            .ifBlank { SourceExtractor.domainOf(source.url) }
            .ifBlank { source.title.trim() }
            .ifBlank { source.url }
    }
    val canOpen = remember(source.url) { UrlSafetyValidator.isSafeClickUrl(source.url) }

    Surface(
        modifier = modifier
            .widthIn(max = 220.dp)
            .clip(RoundedCornerShape(10.dp))
            .clickable(enabled = canOpen) {
                if (UrlSafetyValidator.isSafeClickUrl(source.url)) {
                    onOpenUrl(source.url)
                }
            },
        shape = RoundedCornerShape(10.dp),
        color = SurfaceVariant,
        border = BorderStroke(1.dp, PureWhite.copy(alpha = 0.08f))
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(
                imageVector = Icons.Default.Public,
                contentDescription = null,
                tint = AccentGreen,
                modifier = Modifier.size(14.dp)
            )
            Spacer(modifier = Modifier.width(6.dp))
            Text(
                text = label,
                style = MaterialTheme.typography.bodySmall.copy(
                    fontWeight = FontWeight.Medium
                ),
                color = PureWhite,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f, fill = false)
            )
            if (canOpen) {
                Spacer(modifier = Modifier.width(4.dp))
                Icon(
                    imageVector = Icons.AutoMirrored.Filled.OpenInNew,
                    contentDescription = null,
                    tint = TextSecondary,
                    modifier = Modifier.size(12.dp)
                )
            }
        }
    }
}

private fun SourceItem.hasRichPreviewMetadata(): Boolean {
    if (!snippet.isNullOrBlank()) return true
    if (!age.isNullOrBlank()) return true
    if (!thumbnailUrl.isNullOrBlank() && UrlSafetyValidator.isSafeExternalHttpsUrl(thumbnailUrl)) return true
    val trimmedTitle = title.trim()
    if (trimmedTitle.isEmpty()) return false
    val resolvedDomain = domain.trim().ifBlank { SourceExtractor.domainOf(url) }
    val hostPath = SourceExtractor.formatHostAndPath(url)
    return !trimmedTitle.equals(url, ignoreCase = true) &&
        !trimmedTitle.equals(resolvedDomain, ignoreCase = true) &&
        !trimmedTitle.equals(hostPath, ignoreCase = true)
}
