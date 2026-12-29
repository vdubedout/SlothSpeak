package com.slothspeak.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.OpenInNew
import androidx.compose.material.icons.filled.Block
import androidx.compose.material.icons.filled.BrokenImage
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import coil3.ImageLoader
import coil3.compose.SubcomposeAsyncImage
import coil3.compose.SubcomposeAsyncImageContent
import com.slothspeak.tools.UrlSafetyValidator
import com.slothspeak.ui.theme.AccentGreen
import com.slothspeak.ui.theme.ErrorRed
import com.slothspeak.ui.theme.PureBlack
import com.slothspeak.ui.theme.PureWhite
import com.slothspeak.ui.theme.SurfaceDark
import com.slothspeak.ui.theme.SurfaceVariant
import com.slothspeak.ui.theme.TextSecondary
import java.util.Locale

private const val MIN_ZOOM_SCALE = 1f
private const val MAX_ZOOM_SCALE = 5f
private const val DOUBLE_TAP_ZOOM_SCALE = 2.5f

/**
 * Full-screen dark modal lightbox for inspecting inline or attached images with pinch-to-zoom,
 * pan, optional caption, Close action, and Share/Open action.
 */
@Composable
fun ImageLightboxDialog(
    imageModel: Any?,
    onDismiss: () -> Unit,
    altText: String? = null,
    onShareOrOpen: (() -> Unit)? = null,
    shareOrOpenContentDescription: String = "Open",
    isShareAction: Boolean = false,
    imageLoader: ImageLoader? = null
) {
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            dismissOnBackPress = true,
            dismissOnClickOutside = false
        )
    ) {
        ImageLightboxContent(
            imageModel = imageModel,
            onDismiss = onDismiss,
            modifier = Modifier.fillMaxSize(),
            altText = altText,
            onShareOrOpen = onShareOrOpen,
            shareOrOpenContentDescription = shareOrOpenContentDescription,
            isShareAction = isShareAction,
            imageLoader = imageLoader
        )
    }
}

/**
 * Deterministic, standalone content composable for [ImageLightboxDialog] so both the modal
 * dialog and Roborazzi screenshot tests can render it directly.
 */
@Composable
fun ImageLightboxContent(
    imageModel: Any?,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
    altText: String? = null,
    onShareOrOpen: (() -> Unit)? = null,
    shareOrOpenContentDescription: String = "Open",
    isShareAction: Boolean = false,
    imageLoader: ImageLoader? = null
) {
    val context = LocalContext.current
    val resolvedLoader = remember(context, imageLoader) {
        imageLoader ?: SsrfSafeCoilImageLoader.get(context)
    }

    val isUnsafeStringModel = remember(imageModel) {
        imageModel is String && !UrlSafetyValidator.isSafeExternalHttpsUrl(imageModel)
    }

    var scale by remember(imageModel) { mutableFloatStateOf(MIN_ZOOM_SCALE) }
    var offset by remember(imageModel) { mutableStateOf(Offset.Zero) }
    var viewportSize by remember { mutableStateOf(IntSize.Zero) }

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(PureBlack)
    ) {
        // Zoomable / pannable image viewport
        Box(
            modifier = Modifier
                .fillMaxSize()
                .onSizeChanged { viewportSize = it }
                .pointerInput(imageModel) {
                    detectTapGestures(
                        onDoubleTap = {
                            if (scale > MIN_ZOOM_SCALE + 0.05f) {
                                scale = MIN_ZOOM_SCALE
                                offset = Offset.Zero
                            } else {
                                scale = DOUBLE_TAP_ZOOM_SCALE
                            }
                        }
                    )
                }
                .pointerInput(imageModel) {
                    detectTransformGestures { _, pan, zoom, _ ->
                        val updatedScale = (scale * zoom).coerceIn(MIN_ZOOM_SCALE, MAX_ZOOM_SCALE)
                        scale = updatedScale
                        if (updatedScale <= MIN_ZOOM_SCALE + 0.01f) {
                            offset = Offset.Zero
                        } else {
                            val maxX = ((viewportSize.width * (updatedScale - 1f)) / 2f).coerceAtLeast(0f)
                            val maxY = ((viewportSize.height * (updatedScale - 1f)) / 2f).coerceAtLeast(0f)
                            offset = Offset(
                                x = (offset.x + pan.x).coerceIn(-maxX, maxX),
                                y = (offset.y + pan.y).coerceIn(-maxY, maxY)
                            )
                        }
                    }
                },
            contentAlignment = Alignment.Center
        ) {
            when {
                isUnsafeStringModel -> {
                    LightboxStatusPlaceholder(
                        icon = Icons.Default.Block,
                        iconTint = ErrorRed,
                        message = "Blocked unsafe image URL"
                    )
                }
                imageModel == null -> {
                    LightboxStatusPlaceholder(
                        icon = Icons.Default.BrokenImage,
                        iconTint = TextSecondary,
                        message = "Image unavailable"
                    )
                }
                else -> {
                    SubcomposeAsyncImage(
                        model = imageModel,
                        contentDescription = altText ?: "Full screen image",
                        imageLoader = resolvedLoader,
                        contentScale = ContentScale.Fit,
                        modifier = Modifier
                            .fillMaxSize()
                            .graphicsLayer {
                                scaleX = scale
                                scaleY = scale
                                translationX = offset.x
                                translationY = offset.y
                            },
                        loading = {
                            Box(
                                modifier = Modifier.fillMaxSize(),
                                contentAlignment = Alignment.Center
                            ) {
                                CircularProgressIndicator(
                                    color = AccentGreen,
                                    strokeWidth = 2.5.dp,
                                    modifier = Modifier.size(32.dp)
                                )
                            }
                        },
                        error = {
                            LightboxStatusPlaceholder(
                                icon = Icons.Default.BrokenImage,
                                iconTint = TextSecondary,
                                message = "Couldn't load image",
                                actionLabel = if (onShareOrOpen != null) shareOrOpenContentDescription else null,
                                onActionClick = onShareOrOpen
                            )
                        },
                        success = {
                            SubcomposeAsyncImageContent(
                                modifier = Modifier.fillMaxSize(),
                                contentScale = ContentScale.Fit
                            )
                        }
                    )
                }
            }
        }

        // Top action bar: optional zoom indicator, Share/Open button, Close button
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .align(Alignment.TopCenter)
                .background(PureBlack.copy(alpha = 0.72f))
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            if (scale > MIN_ZOOM_SCALE + 0.05f) {
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = SurfaceVariant,
                    onClick = {
                        scale = MIN_ZOOM_SCALE
                        offset = Offset.Zero
                    }
                ) {
                    Text(
                        text = String.format(Locale.US, "%.1fx", scale),
                        style = MaterialTheme.typography.labelMedium,
                        color = AccentGreen,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp)
                    )
                }
            } else {
                Spacer(modifier = Modifier.width(1.dp))
            }

            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                if (onShareOrOpen != null) {
                    Surface(
                        shape = CircleShape,
                        color = SurfaceVariant.copy(alpha = 0.9f)
                    ) {
                        IconButton(
                            onClick = onShareOrOpen,
                            modifier = Modifier.size(40.dp)
                        ) {
                            Icon(
                                imageVector = if (isShareAction) Icons.Default.Share else Icons.AutoMirrored.Filled.OpenInNew,
                                contentDescription = shareOrOpenContentDescription,
                                tint = PureWhite,
                                modifier = Modifier.size(20.dp)
                            )
                        }
                    }
                }

                Surface(
                    shape = CircleShape,
                    color = SurfaceVariant.copy(alpha = 0.9f)
                ) {
                    IconButton(
                        onClick = onDismiss,
                        modifier = Modifier.size(40.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Default.Close,
                            contentDescription = "Close",
                            tint = PureWhite,
                            modifier = Modifier.size(20.dp)
                        )
                    }
                }
            }
        }

        // Optional alt-text caption bar
        if (!altText.isNullOrBlank()) {
            Surface(
                color = SurfaceDark.copy(alpha = 0.92f),
                modifier = Modifier
                    .fillMaxWidth()
                    .align(Alignment.BottomCenter)
            ) {
                Column(modifier = Modifier.fillMaxWidth()) {
                    HorizontalDivider(color = PureWhite.copy(alpha = 0.1f))
                    Text(
                        text = altText,
                        style = MaterialTheme.typography.bodyMedium,
                        color = PureWhite,
                        maxLines = 4,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp)
                    )
                }
            }
        }
    }
}

@Composable
private fun LightboxStatusPlaceholder(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    iconTint: androidx.compose.ui.graphics.Color,
    message: String,
    actionLabel: String? = null,
    onActionClick: (() -> Unit)? = null
) {
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
        modifier = Modifier.padding(24.dp)
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = iconTint,
            modifier = Modifier.size(36.dp)
        )
        Spacer(modifier = Modifier.height(8.dp))
        Text(
            text = message,
            style = MaterialTheme.typography.bodyMedium,
            color = TextSecondary
        )
        if (!actionLabel.isNullOrBlank() && onActionClick != null) {
            Spacer(modifier = Modifier.height(6.dp))
            TextButton(onClick = onActionClick) {
                Text(
                    text = actionLabel,
                    style = MaterialTheme.typography.labelLarge,
                    color = AccentGreen
                )
            }
        }
    }
}
