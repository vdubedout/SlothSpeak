package com.slothspeak.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.ArrowUpward
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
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
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import com.slothspeak.data.LlmProviderUiState
import com.slothspeak.ui.theme.AccentGreen
import com.slothspeak.ui.theme.ErrorRed
import com.slothspeak.ui.theme.PureBlack
import com.slothspeak.ui.theme.TextSecondary

/**
 * Chat-style bottom composer: a rounded input pill with context-aware
 * controls (mic/send when idle; mic/stop or compact-stop/steer during an active
 * LLM turn), and the active-model switcher pill rendered directly below
 * ("Add model" when no provider is configured yet) with an optional mid-turn
 * notice when the model selection changed while a turn is running.
 */
@Composable
fun ChatComposer(
    voiceAvailable: Boolean,
    onMicClick: () -> Unit,
    onVoiceUnavailable: () -> Unit,
    onSend: (String) -> Unit,
    activeProvider: LlmProviderUiState?,
    onModelPillClick: () -> Unit,
    modifier: Modifier = Modifier,
    isTurnActive: Boolean = false,
    onStop: (() -> Unit)? = null,
    onSteer: ((String) -> Unit)? = null,
    showMidTurnModelNotice: Boolean = false,
    initialText: String = ""
) {
    var text by remember(initialText) { mutableStateOf(initialText) }

    val focusManager = LocalFocusManager.current
    val keyboardController = LocalSoftwareKeyboardController.current

    // The composer stays mounted across pipeline states, so dismissing the
    // soft keyboard is our responsibility: clear focus + hide IME whenever a
    // prompt is submitted or the mic (voice overlay) takes over.
    val dismissKeyboard = {
        focusManager.clearFocus()
        keyboardController?.hide()
        Unit
    }

    fun submit() {
        val trimmed = text.trim()
        if (trimmed.isBlank()) return
        if (isTurnActive) {
            (onSteer ?: onSend)(trimmed)
        } else {
            onSend(trimmed)
        }
        text = ""
        dismissKeyboard()
    }

    val placeholderText = if (isTurnActive) {
        "Steer or add instructions…"
    } else {
        "Ask anything…"
    }

    Column(modifier = modifier.fillMaxWidth()) {
        Surface(
            shape = RoundedCornerShape(28.dp),
            color = MaterialTheme.colorScheme.surface,
            border = BorderStroke(1.dp, AccentGreen.copy(alpha = 0.35f)),
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp)
        ) {
            Row(
                verticalAlignment = Alignment.Bottom,
                modifier = Modifier.padding(start = 16.dp, end = 4.dp, top = 4.dp, bottom = 4.dp)
            ) {
                BasicTextField(
                    value = text,
                    onValueChange = { text = it },
                    modifier = Modifier
                        .weight(1f)
                        .padding(vertical = 12.dp),
                    textStyle = MaterialTheme.typography.bodyMedium.copy(
                        color = MaterialTheme.colorScheme.onSurface
                    ),
                    cursorBrush = SolidColor(AccentGreen),
                    maxLines = 4,
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                    keyboardActions = KeyboardActions(onSend = { submit() }),
                    decorationBox = { innerTextField ->
                        Box {
                            if (text.isEmpty()) {
                                Text(
                                    text = placeholderText,
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = TextSecondary
                                )
                            }
                            innerTextField()
                        }
                    }
                )

                Spacer(modifier = Modifier.width(4.dp))

                when {
                    !isTurnActive -> {
                        MicButton(
                            voiceAvailable = voiceAvailable,
                            onMicClick = onMicClick,
                            onVoiceUnavailable = onVoiceUnavailable,
                            onDismissKeyboard = dismissKeyboard
                        )

                        IconButton(
                            onClick = { submit() },
                            enabled = text.isNotBlank(),
                            modifier = Modifier.size(44.dp)
                        ) {
                            Icon(
                                Icons.AutoMirrored.Filled.Send,
                                contentDescription = "Send",
                                tint = if (text.isNotBlank()) AccentGreen else TextSecondary
                            )
                        }
                    }

                    text.isBlank() -> {
                        MicButton(
                            voiceAvailable = voiceAvailable,
                            onMicClick = onMicClick,
                            onVoiceUnavailable = onVoiceUnavailable,
                            onDismissKeyboard = dismissKeyboard
                        )

                        Surface(
                            onClick = { onStop?.invoke() },
                            shape = RoundedCornerShape(50),
                            color = ErrorRed.copy(alpha = 0.14f),
                            border = BorderStroke(1.dp, ErrorRed.copy(alpha = 0.45f)),
                            modifier = Modifier.padding(horizontal = 4.dp, vertical = 4.dp)
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)
                            ) {
                                Icon(
                                    Icons.Default.Stop,
                                    contentDescription = "Stop",
                                    tint = ErrorRed,
                                    modifier = Modifier.size(16.dp)
                                )
                                Spacer(modifier = Modifier.width(4.dp))
                                Text(
                                    text = "Stop",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = ErrorRed
                                )
                            }
                        }
                    }

                    else -> {
                        IconButton(
                            onClick = { onStop?.invoke() },
                            modifier = Modifier.size(44.dp)
                        ) {
                            Surface(
                                shape = CircleShape,
                                color = ErrorRed.copy(alpha = 0.14f),
                                border = BorderStroke(1.dp, ErrorRed.copy(alpha = 0.45f)),
                                modifier = Modifier.size(32.dp)
                            ) {
                                Box(contentAlignment = Alignment.Center) {
                                    Icon(
                                        Icons.Default.Stop,
                                        contentDescription = "Stop",
                                        tint = ErrorRed,
                                        modifier = Modifier.size(18.dp)
                                    )
                                }
                            }
                        }

                        Surface(
                            onClick = { submit() },
                            shape = RoundedCornerShape(50),
                            color = AccentGreen,
                            modifier = Modifier.padding(horizontal = 4.dp, vertical = 4.dp)
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)
                            ) {
                                Icon(
                                    Icons.Default.ArrowUpward,
                                    contentDescription = "Steer",
                                    tint = PureBlack,
                                    modifier = Modifier.size(16.dp)
                                )
                                Spacer(modifier = Modifier.width(4.dp))
                                Text(
                                    text = "Steer",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = PureBlack
                                )
                            }
                        }
                    }
                }
            }
        }

        // Active model pill directly below the composer row, plus optional mid-turn notice
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.padding(start = 24.dp, top = 8.dp, bottom = 8.dp, end = 16.dp)
        ) {
            ModelSwitcherPill(
                activeProvider = activeProvider,
                onClick = onModelPillClick
            )
            if (showMidTurnModelNotice) {
                Spacer(modifier = Modifier.width(10.dp))
                Text(
                    text = "Applies to next turn",
                    style = MaterialTheme.typography.bodySmall,
                    color = TextSecondary
                )
            }
        }
    }
}

@Composable
private fun MicButton(
    voiceAvailable: Boolean,
    onMicClick: () -> Unit,
    onVoiceUnavailable: () -> Unit,
    onDismissKeyboard: () -> Unit
) {
    IconButton(
        onClick = {
            if (voiceAvailable) {
                onDismissKeyboard()
                onMicClick()
            } else {
                onVoiceUnavailable()
            }
        },
        modifier = Modifier.size(44.dp)
    ) {
        Icon(
            Icons.Default.Mic,
            contentDescription = "Voice chat",
            tint = if (voiceAvailable) AccentGreen else TextSecondary
        )
    }
}
