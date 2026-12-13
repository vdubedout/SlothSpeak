package com.slothspeak.ui.components

import android.content.Context
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.OpenInNew
import androidx.compose.material.icons.filled.Block
import androidx.compose.material.icons.filled.BrokenImage
import androidx.compose.material.icons.filled.Image
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil3.ImageLoader
import coil3.compose.SubcomposeAsyncImage
import coil3.compose.SubcomposeAsyncImageContent
import coil3.network.okhttp.OkHttpNetworkFetcherFactory
import coil3.serviceLoaderEnabled
import com.slothspeak.harness.MediaAttachment
import com.slothspeak.harness.MediaKind
import com.slothspeak.tools.MediaStorage
import com.slothspeak.tools.UrlSafetyValidator
import com.slothspeak.ui.theme.AccentGreen
import com.slothspeak.ui.theme.ErrorRed
import com.slothspeak.ui.theme.PureWhite
import com.slothspeak.ui.theme.SurfaceDark
import com.slothspeak.ui.theme.SurfaceVariant
import com.slothspeak.ui.theme.TextSecondary
import okhttp3.Call
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.util.Locale

/**
 * Shared SSRF-hardened Coil 3 [ImageLoader] factory.
 *
 * Disables ServiceLoader network auto-discovery and explicitly registers
 * [OkHttpNetworkFetcherFactory] backed by [UrlSafetyValidator.createSsrfSafeOkHttpClient]
 * so every external image request enforces HTTPS-only, private/non-public IP blocking,
 * redirect re-validation, and zero app credentials/cookies.
 */
object SsrfSafeCoilImageLoader {

    @Volatile
    private var instance: ImageLoader? = null

    fun get(context: Context): ImageLoader {
        val existing = instance
        if (existing != null) return existing
        return synchronized(this) {
            instance ?: create(context.applicationContext ?: context).also { instance = it }
        }
    }

    internal fun create(
        context: Context,
        callFactory: () -> Call.Factory = { UrlSafetyValidator.createSsrfSafeOkHttpClient() }
    ): ImageLoader = ImageLoader.Builder(context)
        .serviceLoaderEnabled(false)
        .components {
            add(OkHttpNetworkFetcherFactory(callFactory = callFactory))
        }
        .build()
}

/**
 * Renders an inline or attached image ([MediaAttachment]) safely inside the dark OLED chat UI:
 * - [MediaKind.REMOTE_IMAGE]: validates via [UrlSafetyValidator.isSafeExternalHttpsUrl] before any
 *   network fetch, honours [autoLoadExternalImages] with a tap-to-load placeholder, renders a
 *   rounded aspect-clamped container with loading/error states, and opens [ImageLightboxDialog]
 *   (or invokes [onImageClick]) on tap.
 * - [MediaKind.LOCAL_FILE_IMAGE]: resolves via [MediaStorage.resolveFile] and renders directly from
 *   app-private storage even when [autoLoadExternalImages] is `false`.
 */
@Composable
fun InlineImageBlock(
    attachment: MediaAttachment,
    mediaStorage: MediaStorage?,
    modifier: Modifier = Modifier,
    autoLoadExternalImages: Boolean = true,
    onImageClick: ((MediaAttachment) -> Unit)? = null,
    onOpenUrl: ((String) -> Unit)? = null,
    imageLoader: ImageLoader? = null
) {
    val context = LocalContext.current
    val uriHandler = LocalUriHandler.current
    val resolvedLoader = remember(context, imageLoader) {
        imageLoader ?: SsrfSafeCoilImageLoader.get(context)
    }

    var showLightbox by remember(attachment.id, attachment.uri) { mutableStateOf(false) }

    val openUrlSafely: (String) -> Unit = remember(onOpenUrl, uriHandler) {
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

    val handleImageTap: () -> Unit = remember(attachment, onImageClick) {
        {
            if (onImageClick != null) {
                onImageClick(attachment)
            } else {
                showLightbox = true
            }
        }
    }

    when (attachment.kind) {
        MediaKind.REMOTE_IMAGE -> {
            val isSafeRemote = remember(attachment.uri) {
                UrlSafetyValidator.isSafeExternalHttpsUrl(attachment.uri)
            }
            if (!isSafeRemote) {
                BlockedImageFallbackCard(
                    altText = attachment.altText,
                    modifier = modifier
                )
                return
            }

            val domain = remember(attachment.uri) { extractImageDomain(attachment.uri) }
            var userRequestedLoad by remember(attachment.id, attachment.uri) { mutableStateOf(false) }
            val shouldLoad = autoLoadExternalImages || userRequestedLoad

            if (!shouldLoad) {
                TapToLoadImageCard(
                    domain = domain,
                    altText = attachment.altText,
                    onClick = { userRequestedLoad = true },
                    modifier = modifier
                )
                return
            }

            AsyncInlineImageContainer(
                model = attachment.uri,
                contentDescription = attachment.altText ?: "Image from $domain",
                altText = attachment.altText,
                domain = domain,
                canOpenExternal = UrlSafetyValidator.isSafeClickUrl(attachment.uri),
                onOpenExternal = { openUrlSafely(attachment.uri) },
                onLoadedImageClick = handleImageTap,
                imageLoader = resolvedLoader,
                modifier = modifier
            )

            if (showLightbox) {
                ImageLightboxDialog(
                    imageModel = attachment.uri,
                    onDismiss = { showLightbox = false },
                    altText = attachment.altText,
                    onShareOrOpen = if (UrlSafetyValidator.isSafeClickUrl(attachment.uri)) {
                        { openUrlSafely(attachment.uri) }
                    } else {
                        null
                    },
                    shareOrOpenContentDescription = "Open image",
                    isShareAction = false,
                    imageLoader = resolvedLoader
                )
            }
        }

        MediaKind.LOCAL_FILE_IMAGE -> {
            val resolvedFile = remember(attachment.uri, mediaStorage) {
                mediaStorage?.resolveFile(attachment.uri)?.takeIf { it.exists() && it.isFile }
            }
            if (resolvedFile == null) {
                LocalImageUnavailableCard(
                    altText = attachment.altText,
                    modifier = modifier
                )
                return
            }

            AsyncInlineImageContainer(
                model = resolvedFile,
                contentDescription = attachment.altText ?: "Attached image",
                altText = attachment.altText,
                domain = null,
                canOpenExternal = false,
                onOpenExternal = null,
                onLoadedImageClick = handleImageTap,
                imageLoader = resolvedLoader,
                modifier = modifier
            )

            if (showLightbox) {
                ImageLightboxDialog(
                    imageModel = resolvedFile,
                    onDismiss = { showLightbox = false },
                    altText = attachment.altText,
                    onShareOrOpen = null,
                    imageLoader = resolvedLoader
                )
            }
        }
    }
}

@Composable
private fun AsyncInlineImageContainer(
    model: Any,
    contentDescription: String,
    altText: String?,
    domain: String?,
    canOpenExternal: Boolean,
    onOpenExternal: (() -> Unit)?,
    onLoadedImageClick: () -> Unit,
    imageLoader: ImageLoader,
    modifier: Modifier = Modifier
) {
    val cardShape = RoundedCornerShape(12.dp)
    Column(modifier = modifier.fillMaxWidth()) {
        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = cardShape,
            color = SurfaceVariant,
            border = BorderStroke(1.dp, PureWhite.copy(alpha = 0.08f))
        ) {
            SubcomposeAsyncImage(
                model = model,
                contentDescription = contentDescription,
                imageLoader = imageLoader,
                contentScale = ContentScale.Fit,
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(cardShape),
                loading = {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(160.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Column(
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.Center
                        ) {
                            CircularProgressIndicator(
                                color = AccentGreen,
                                strokeWidth = 2.dp,
                                modifier = Modifier.size(24.dp)
                            )
                            Spacer(modifier = Modifier.height(8.dp))
                            Text(
                                text = "Loading image…",
                                style = MaterialTheme.typography.bodySmall,
                                color = TextSecondary
                            )
                        }
                    }
                },
                error = {
                    ImageErrorFallbackContent(
                        domain = domain,
                        canOpenExternal = canOpenExternal,
                        onOpenExternal = onOpenExternal
                    )
                },
                success = {
                    SubcomposeAsyncImageContent(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 120.dp, max = 280.dp)
                            .clickable(onClick = onLoadedImageClick),
                        contentScale = ContentScale.Fit
                    )
                }
            )
        }

        if (!altText.isNullOrBlank()) {
            Spacer(modifier = Modifier.height(4.dp))
            Text(
                text = altText,
                style = MaterialTheme.typography.bodySmall,
                color = TextSecondary,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(horizontal = 4.dp)
            )
        }
    }
}

@Composable
private fun TapToLoadImageCard(
    domain: String,
    altText: String?,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    Surface(
        modifier = modifier
            .fillMaxWidth()
            .clickable(onClick = onClick),
        shape = RoundedCornerShape(12.dp),
        color = SurfaceVariant,
        border = BorderStroke(1.dp, PureWhite.copy(alpha = 0.08f))
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Surface(
                shape = RoundedCornerShape(8.dp),
                color = SurfaceDark
            ) {
                Icon(
                    imageVector = Icons.Default.Image,
                    contentDescription = null,
                    tint = AccentGreen,
                    modifier = Modifier
                        .padding(8.dp)
                        .size(22.dp)
                )
            }
            Spacer(modifier = Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "Tap to load image from $domain",
                    style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium),
                    color = PureWhite,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
                if (!altText.isNullOrBlank()) {
                    Spacer(modifier = Modifier.height(2.dp))
                    Text(
                        text = altText,
                        style = MaterialTheme.typography.bodySmall,
                        color = TextSecondary,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
        }
    }
}

@Composable
private fun BlockedImageFallbackCard(
    altText: String?,
    modifier: Modifier = Modifier
) {
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(12.dp),
        color = SurfaceVariant,
        border = BorderStroke(1.dp, ErrorRed.copy(alpha = 0.35f))
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(
                imageVector = Icons.Default.Block,
                contentDescription = null,
                tint = ErrorRed,
                modifier = Modifier.size(22.dp)
            )
            Spacer(modifier = Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "Blocked unsafe image URL",
                    style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.SemiBold),
                    color = PureWhite
                )
                Spacer(modifier = Modifier.height(2.dp))
                Text(
                    text = altText?.takeIf { it.isNotBlank() }
                        ?: "Only public HTTPS images can be loaded.",
                    style = MaterialTheme.typography.bodySmall,
                    color = TextSecondary,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
    }
}

@Composable
private fun ImageErrorFallbackContent(
    domain: String?,
    canOpenExternal: Boolean,
    onOpenExternal: (() -> Unit)?
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 14.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(
            imageVector = Icons.Default.BrokenImage,
            contentDescription = null,
            tint = TextSecondary,
            modifier = Modifier.size(22.dp)
        )
        Spacer(modifier = Modifier.width(12.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = if (!domain.isNullOrBlank()) {
                    "Couldn't load image from $domain"
                } else {
                    "Couldn't load image"
                },
                style = MaterialTheme.typography.bodyMedium,
                color = PureWhite,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )
            if (canOpenExternal && onOpenExternal != null) {
                Spacer(modifier = Modifier.height(6.dp))
                Row(
                    modifier = Modifier
                        .clip(RoundedCornerShape(6.dp))
                        .clickable(onClick = onOpenExternal)
                        .padding(vertical = 2.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "Open image",
                        style = MaterialTheme.typography.labelLarge,
                        color = AccentGreen
                    )
                    Spacer(modifier = Modifier.width(4.dp))
                    Icon(
                        imageVector = Icons.AutoMirrored.Filled.OpenInNew,
                        contentDescription = null,
                        tint = AccentGreen,
                        modifier = Modifier.size(14.dp)
                    )
                }
            }
        }
    }
}

@Composable
private fun LocalImageUnavailableCard(
    altText: String?,
    modifier: Modifier = Modifier
) {
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(12.dp),
        color = SurfaceVariant,
        border = BorderStroke(1.dp, PureWhite.copy(alpha = 0.08f))
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(
                imageVector = Icons.Default.BrokenImage,
                contentDescription = null,
                tint = TextSecondary,
                modifier = Modifier.size(22.dp)
            )
            Spacer(modifier = Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "Local image unavailable",
                    style = MaterialTheme.typography.bodyMedium,
                    color = PureWhite
                )
                if (!altText.isNullOrBlank()) {
                    Spacer(modifier = Modifier.height(2.dp))
                    Text(
                        text = altText,
                        style = MaterialTheme.typography.bodySmall,
                        color = TextSecondary,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
        }
    }
}

internal fun extractImageDomain(rawUrl: String): String {
    val parsed = rawUrl.trim().toHttpUrlOrNull()
    return parsed?.host?.lowercase(Locale.US)?.removePrefix("www.")?.ifBlank { null }
        ?: "external source"
}
