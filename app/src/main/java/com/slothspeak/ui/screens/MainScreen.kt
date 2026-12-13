package com.slothspeak.ui.screens

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.ArrowDownward
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Sync
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import com.slothspeak.data.LlmProviderUiState
import com.slothspeak.service.LiveTurnSnapshot
import com.slothspeak.service.SlothSpeakService
import com.slothspeak.ui.components.ChatComposer
import com.slothspeak.ui.components.ModelSwitcherSheet
import com.slothspeak.ui.components.QAPairCard
import com.slothspeak.ui.components.StatusIndicator
import com.slothspeak.ui.components.ToolConfirmationDialog
import com.slothspeak.ui.theme.AccentGreen
import com.slothspeak.ui.theme.ErrorRed
import com.slothspeak.ui.theme.PureWhite
import com.slothspeak.ui.theme.SurfaceVariant
import com.slothspeak.ui.theme.TextSecondary
import com.slothspeak.viewmodel.ConversationViewModel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MainScreen(
    viewModel: ConversationViewModel,
    onNavigateToSettings: () -> Unit,
    onNavigateToHistory: () -> Unit
) {
    val context = LocalContext.current
    val uiState by viewModel.uiState.collectAsState()
    val sessionItems by viewModel.sessionItems.collectAsState()
    val currentResponseId by viewModel.currentResponseId.collectAsState()
    val currentPipelineState by viewModel.pipelineState.collectAsState()
    val isViewingActivePipeline by viewModel.isViewingActivePipeline.collectAsState()
    val isPipelineRunning by viewModel.isPipelineRunning.collectAsState()
    val isMuted by viewModel.isMuted.collectAsState()
    val llmProviders by viewModel.llmProviders.collectAsState()
    val showCancelConfirmation by viewModel.showCancelConfirmation.collectAsState()
    val liveTurnSnapshot by viewModel.liveTurnSnapshot.collectAsState()
    val autoLoadExternalImages by viewModel.autoLoadExternalImages.collectAsState()
    val openGraphPreviewsEnabled by viewModel.openGraphPreviewsEnabled.collectAsState()
    val midTurnModelSwitched by viewModel.midTurnModelSwitched.collectAsState()
    val isLlmTurnActive by viewModel.isLlmTurnActive.collectAsState()
    val snackbarHostState = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    val listState = rememberLazyListState()

    val activeProvider = llmProviders.firstOrNull { it.active }
    var showModelSwitcher by remember { mutableStateOf(false) }
    // Whether a pending (post-permission) mic tap should be a follow-up
    var pendingVoiceIsFollowUp by remember { mutableStateOf(false) }

    val pendingApproval = currentPipelineState as? SlothSpeakService.PipelineState.AwaitingToolConfirmation
    var showToolConfirmationDialog by remember(pendingApproval?.request) { mutableStateOf(true) }

    // Refresh API key status whenever this screen becomes visible (e.g. returning from settings)
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                viewModel.refreshApiKeyStatus()
                viewModel.maybeStartWakeWordDetection()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    var playbackSpeed by remember { mutableFloatStateOf(viewModel.getPlaybackSpeed()) }

    var hasAudioPermission by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
                    PackageManager.PERMISSION_GRANTED
        )
    }
    var hasNotificationPermission by remember {
        mutableStateOf(
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                ContextCompat.checkSelfPermission(
                    context, Manifest.permission.POST_NOTIFICATIONS
                ) == PackageManager.PERMISSION_GRANTED
            } else true
        )
    }
    var hasBluetoothPermission by remember {
        mutableStateOf(
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                ContextCompat.checkSelfPermission(
                    context, Manifest.permission.BLUETOOTH_CONNECT
                ) == PackageManager.PERMISSION_GRANTED
            } else true
        )
    }

    // Track whether we've already asked for BT permission (don't re-ask if denied)
    var hasAskedBluetoothPermission by remember { mutableStateOf(hasBluetoothPermission) }

    // Text-only users never tap the mic, so "answer ready" notifications (issue #24) need
    // their own one-shot prompt on the first text submit. Never blocks the submission.
    var hasAskedNotificationPermission by remember { mutableStateOf(false) }

    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { permissions ->
        val requestedAudio = permissions.containsKey(Manifest.permission.RECORD_AUDIO)
        if (requestedAudio) {
            hasAudioPermission = permissions[Manifest.permission.RECORD_AUDIO] == true
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            permissions.containsKey(Manifest.permission.POST_NOTIFICATIONS)
        ) {
            hasNotificationPermission =
                permissions[Manifest.permission.POST_NOTIFICATIONS] == true
            hasAskedNotificationPermission = true
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && permissions.containsKey(Manifest.permission.BLUETOOTH_CONNECT)) {
            hasBluetoothPermission =
                permissions[Manifest.permission.BLUETOOTH_CONNECT] == true
            hasAskedBluetoothPermission = true
        }
        // Only a mic request resumes the voice flow / reports a missing microphone.
        if (!requestedAudio) return@rememberLauncherForActivityResult
        if (hasAudioPermission) {
            // Resume whichever flow the mic tap started (follow-up vs new)
            if (pendingVoiceIsFollowUp) {
                viewModel.startFollowUp()
            } else {
                viewModel.startNewQuestion()
            }
        } else {
            scope.launch {
                snackbarHostState.showSnackbar(
                    "Microphone permission is required to record questions"
                )
            }
        }
    }

    /**
     * Requests POST_NOTIFICATIONS once for text-only users so background completion
     * notifications work out of the box. Fire-and-forget: the question is sent regardless.
     */
    fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        if (hasNotificationPermission || hasAskedNotificationPermission) return
        hasAskedNotificationPermission = true
        permissionLauncher.launch(arrayOf(Manifest.permission.POST_NOTIFICATIONS))
    }

    /**
     * Mic tap from the composer: request missing permissions, then start
     * either a follow-up (inside an active conversation) or a new question.
     */
    fun startVoiceCapture() {
        pendingVoiceIsFollowUp = currentResponseId != null || viewModel.isLlmTurnActive()
        val needsBtPermission = !hasBluetoothPermission && !hasAskedBluetoothPermission
        if (!hasAudioPermission || !hasNotificationPermission || needsBtPermission) {
            val perms = mutableListOf(Manifest.permission.RECORD_AUDIO)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                perms.add(Manifest.permission.POST_NOTIFICATIONS)
                hasAskedNotificationPermission = true
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && needsBtPermission) {
                perms.add(Manifest.permission.BLUETOOTH_CONNECT)
            }
            permissionLauncher.launch(perms.toTypedArray())
        } else if (pendingVoiceIsFollowUp) {
            viewModel.startFollowUp()
        } else {
            viewModel.startNewQuestion()
        }
    }

    // Show snackbar on service bind error
    LaunchedEffect(uiState.serviceBindError) {
        if (uiState.serviceBindError) {
            snackbarHostState.showSnackbar(
                "Failed to start service. Please try again."
            )
            viewModel.clearServiceBindError()
        }
    }

    // Keep the latest message visible when the soft keyboard opens and shrinks the list
    KeepLatestVisibleOnImeOpen(
        listState = listState,
        itemCount = sessionItems.size
    )

    // Cancel confirmation dialog
    if (showCancelConfirmation) {
        AlertDialog(
            onDismissRequest = { viewModel.dismissCancelConfirmation() },
            title = { Text("Cancel processing?") },
            text = { Text("This will stop the current job. Any progress will be lost.") },
            confirmButton = {
                TextButton(onClick = { viewModel.confirmCancelPipeline() }) {
                    Text("Cancel Job", color = ErrorRed)
                }
            },
            dismissButton = {
                TextButton(onClick = { viewModel.dismissCancelConfirmation() }) {
                    Text("Keep Running")
                }
            }
        )
    }

    // Tool write-confirmation: shown whenever the service is waiting for the user's decision,
    // even when they navigated away from the active conversation (the pipeline is blocked on it).
    if (pendingApproval != null && showToolConfirmationDialog) {
        ToolConfirmationDialog(
            request = pendingApproval.request,
            onDecision = { viewModel.resolveToolConfirmation(it) }
        )
    }

    MainScaffold(
        snackbarHostState = snackbarHostState,
        topBar = {
            TopAppBar(
                title = {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.clickable { viewModel.goHome() }
                    ) {
                        Image(
                            painter = painterResource(id = com.slothspeak.R.drawable.ic_sloth),
                            contentDescription = "Sloth icon",
                            modifier = Modifier.size(32.dp)
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            "SlothSpeak",
                            style = MaterialTheme.typography.headlineMedium
                        )
                    }
                },
                actions = {
                    // Show indicator chip when pipeline is processing (hides once audio plays)
                    if (isPipelineRunning) {
                        ActivePipelineChip(
                            onClick = { viewModel.returnToActivePipeline() }
                        )
                    }
                    if (sessionItems.isNotEmpty()) {
                        IconButton(onClick = { viewModel.goHome() }) {
                            Icon(
                                Icons.Default.Add,
                                contentDescription = "New chat",
                                tint = AccentGreen
                            )
                        }
                    }
                    IconButton(onClick = onNavigateToHistory) {
                        Icon(
                            Icons.Default.History,
                            contentDescription = "History",
                            tint = AccentGreen
                        )
                    }
                    IconButton(onClick = onNavigateToSettings) {
                        Icon(
                            Icons.Default.Settings,
                            contentDescription = "Settings",
                            tint = AccentGreen
                        )
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.background
                )
            )
        }
    ) {
            if (!uiState.canConverse) {
                // No usable model provider yet - prompt to add one
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(32.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center
                ) {
                    Text(
                        text = "Welcome to SlothSpeak",
                        style = MaterialTheme.typography.headlineMedium,
                        textAlign = TextAlign.Center
                    )
                    Spacer(modifier = Modifier.height(16.dp))
                    Text(
                        text = "Add a model provider in Settings — any OpenAI-compatible API works: " +
                            "Z.ai, DeepSeek, or your own endpoint.",
                        style = MaterialTheme.typography.bodyLarge,
                        color = TextSecondary,
                        textAlign = TextAlign.Center
                    )
                    Spacer(modifier = Modifier.height(24.dp))
                    Button(
                        onClick = onNavigateToSettings,
                        colors = ButtonDefaults.buttonColors(containerColor = AccentGreen)
                    ) {
                        Text("Open Settings")
                    }
                }
            } else {
                Column(
                    modifier = Modifier.fillMaxSize()
                ) {
                    if (uiState.lowStorageWarning) {
                        Text(
                            text = "Low storage warning: less than 100 MB available",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp)
                        )
                    }

                    val isStreamingActive = liveTurnSnapshot?.isActive == true ||
                        sessionItems.any { it.isProcessing }

                    // Conversation items with sticky-to-bottom follow and "Jump to latest" FAB
                    ConversationListWithJumpToLatest(
                        listState = listState,
                        itemCount = sessionItems.size,
                        liveContentVersion = liveTurnSnapshot?.timeline ?: sessionItems.lastOrNull()?.timeline,
                        isStreamingActive = isStreamingActive,
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxWidth()
                    ) {
                        if (sessionItems.isEmpty()) {
                            item {
                                Column(
                                    modifier = Modifier
                                        .fillParentMaxSize()
                                        .padding(32.dp),
                                    horizontalAlignment = Alignment.CenterHorizontally,
                                    verticalArrangement = Arrangement.Center
                                ) {
                                    Text(
                                        text = "Ask anything",
                                        style = MaterialTheme.typography.headlineMedium,
                                        textAlign = TextAlign.Center
                                    )
                                    Spacer(modifier = Modifier.height(8.dp))
                                    Text(
                                        text = "Type a message below or tap the mic for voice chat. " +
                                                "SlothSpeak will think deeply and give you the answer.",
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = TextSecondary,
                                        textAlign = TextAlign.Center
                                    )
                                    Spacer(modifier = Modifier.height(32.dp))
                                    Image(
                                        painter = painterResource(id = com.slothspeak.R.drawable.ic_sloth),
                                        contentDescription = "SlothSpeak",
                                        modifier = Modifier.size(120.dp)
                                    )
                                }
                            }
                        }

                        items(sessionItems) { item ->
                            QAPairCard(
                                questionText = item.questionText,
                                answerText = item.answerText,
                                timestamp = item.timestamp,
                                audioFiles = item.audioFiles,
                                onReplayClick = item.audioFiles?.let { files ->
                                    { viewModel.replayAudio(files, item.questionText, item.answerText ?: "") }
                                },
                                model = item.model,
                                reasoningEffort = item.reasoningEffort,
                                llmResponseSeconds = item.llmResponseSeconds,
                                answerTextRich = item.answerTextRich,
                                reasoningText = item.reasoningText,
                                // While a turn is still generating (no audio yet), the
                                // speaker is hidden instead of re-synthesizing a moving answer.
                                canSpeak = uiState.ttsConfigured &&
                                    !(item.isProcessing && item.audioFiles == null),
                                onSpeakClick = { viewModel.speakReply(item) },
                                toolTrace = item.toolTrace,
                                timeline = item.timeline,
                                wasStopped = item.wasStopped,
                                autoLoadExternalImages = autoLoadExternalImages,
                                openGraphPreviewsEnabled = openGraphPreviewsEnabled,
                                openGraphFetcher = viewModel.openGraphFetcher,
                                mediaStorage = viewModel.mediaStorage,
                                onApprovalClick = {
                                    if (currentPipelineState is SlothSpeakService.PipelineState.AwaitingToolConfirmation) {
                                        showToolConfirmationDialog = true
                                    }
                                },
                                onInterruptSteerClick = { steerBlock ->
                                    viewModel.interruptActiveToolForSteer(steerBlock.id)
                                }
                            )
                        }

                        // Spacer at bottom for status indicator
                        item {
                            Spacer(modifier = Modifier.height(8.dp))
                        }
                    }

                    // Slim contextual status bar + always-available ChatComposer, see [HomeBottomSection].
                    HomeBottomSection(
                        pipelineState = currentPipelineState,
                        isViewingActivePipeline = isViewingActivePipeline,
                        isMuted = isMuted,
                        currentSpeed = playbackSpeed,
                        voiceAvailable = uiState.voiceAvailable,
                        activeProvider = activeProvider,
                        onRetry = { viewModel.retryFromError() },
                        onCancel = { viewModel.requestCancelPipeline() },
                        onDismissError = { viewModel.dismissError() },
                        onStop = { viewModel.stopPlayback() },
                        onRestartPlayback = { viewModel.restartPlayback() },
                        onRewind20s = { viewModel.seekRelative(-20_000) },
                        onForward30s = { viewModel.seekRelative(30_000) },
                        onPause = { viewModel.pausePlayback() },
                        onResume = { viewModel.resumePlayback() },
                        onSpeedChange = { speed ->
                            playbackSpeed = speed
                            viewModel.setPlaybackSpeed(speed)
                        },
                        onGetPosition = { viewModel.getPlaybackPosition() },
                        onGetDuration = { viewModel.getPlaybackDuration() },
                        onStopConversation = { viewModel.cancelInteractiveListening() },
                        onToggleMute = { viewModel.toggleMute() },
                        onMicClick = { startVoiceCapture() },
                        onVoiceUnavailable = {
                            scope.launch {
                                val result = snackbarHostState.showSnackbar(
                                    message = "Voice input needs a speech-to-text provider",
                                    actionLabel = "Settings"
                                )
                                if (result == SnackbarResult.ActionPerformed) {
                                    onNavigateToSettings()
                                }
                            }
                        },
                        onSend = { question ->
                            requestNotificationPermissionIfNeeded()
                            viewModel.submitTextQuestion(question)
                        },
                        onModelPillClick = { showModelSwitcher = true },
                        isLlmTurnActive = isLlmTurnActive,
                        onStopGeneration = { viewModel.stopGeneration() },
                        midTurnModelSwitched = midTurnModelSwitched,
                        hasLiveTimeline = hasRenderableLiveTimeline(liveTurnSnapshot, sessionItems),
                        isToolConfirmationDialogOpen = pendingApproval != null && showToolConfirmationDialog,
                        onStatusIndicatorClick = if (pendingApproval != null) {
                            { showToolConfirmationDialog = true }
                        } else {
                            null
                        }
                    )
                }
            }

            // Recording overlay
            if (uiState.showRecordingOverlay) {
                RecordingOverlay(
                    audioRecorder = viewModel.audioRecorder,
                    onStop = { viewModel.stopRecording() },
                    isInteractive = uiState.isInteractiveRecording,
                    vadSpeechDetected = uiState.vadSpeechDetected,
                    streaming = StreamingCaptureUi(
                        isStreaming = uiState.isStreamingTranscription,
                        modelLoading = uiState.streamingModelLoading,
                        text = uiState.streamingText,
                        error = uiState.streamingError,
                        durationMs = uiState.recordingDurationMs,
                        isEditing = uiState.isEditingTranscript,
                        editableText = uiState.editableTranscript,
                        autoSendRemainingMs = uiState.autoSendRemainingMs
                    ),
                    onTranscriptChange = { viewModel.updateStreamingTranscript(it) },
                    onSendTranscript = { viewModel.sendStreamingTranscript() },
                    onCancelTranscript = { viewModel.cancelStreamingTranscript() }
                )
            }
    }

    // Model switcher popup (opened from the pill below the composer)
    if (showModelSwitcher) {
        ModelSwitcherSheet(
            providers = llmProviders,
            onSelectProvider = { provider -> viewModel.selectLlmProvider(provider.providerId) },
            onManageModels = {
                showModelSwitcher = false
                onNavigateToSettings()
            },
            onDismiss = { showModelSwitcher = false }
        )
    }
}

/**
 * Returns `true` only once the active live turn (or an in-progress session item) actually has
 * at least one [com.slothspeak.harness.TurnBlock] to render inside `QAPairCard`, so
 * [StatusIndicator] stays visible as a fallback during empty-block pre-stream phases
 * (e.g., slow TTFT, lazy MCP discovery, or non-streaming JSON fallback).
 */
internal fun hasRenderableLiveTimeline(
    liveTurnSnapshot: LiveTurnSnapshot?,
    sessionItems: List<ConversationViewModel.SessionItem>
): Boolean =
    liveTurnSnapshot?.timeline?.blocks?.isNotEmpty() == true ||
        sessionItems.lastOrNull()?.takeIf { it.isProcessing }?.timeline?.blocks?.isNotEmpty() == true

/**
 * Whether the home screen shows [StatusIndicator] for [state]:
 * - never for the terminal [SlothSpeakService.PipelineState.Idle] / [SlothSpeakService.PipelineState.Complete];
 * - when [hasLiveTimeline] is true, LLM thinking/tool states (`Thinking`, `UsingTool`,
 *   `ThinkingComplete`) render inline inside `QAPairCard`'s live timeline instead of a redundant
 *   bottom card;
 * - `AwaitingToolConfirmation` is hidden while [isToolConfirmationDialogOpen] covers it;
 * - visible for audio mini-player (`Playing`, `GeneratingAudio` including `fromReadAloud`),
 *   voice capture (`Transcribing`, `Transcribed`, `ListeningForFollowUp`), `InteractiveEnding`,
 *   and `Error` banners (including `fromReadAloud`).
 */
internal fun shouldShowStatusIndicator(
    state: SlothSpeakService.PipelineState,
    isViewingActivePipeline: Boolean,
    hasLiveTimeline: Boolean = true,
    isToolConfirmationDialogOpen: Boolean = false
): Boolean {
    if (state is SlothSpeakService.PipelineState.Idle) return false
    if (state is SlothSpeakService.PipelineState.Complete) return false

    if (hasLiveTimeline && (
            state is SlothSpeakService.PipelineState.Thinking ||
                state is SlothSpeakService.PipelineState.UsingTool ||
                state is SlothSpeakService.PipelineState.ThinkingComplete
            )
    ) {
        return false
    }

    if (state is SlothSpeakService.PipelineState.AwaitingToolConfirmation &&
        isToolConfirmationDialogOpen
    ) {
        return false
    }

    return isViewingActivePipeline ||
        state is SlothSpeakService.PipelineState.Playing ||
        (state as? SlothSpeakService.PipelineState.GeneratingAudio)?.fromReadAloud == true ||
        (state as? SlothSpeakService.PipelineState.Error)?.fromReadAloud == true
}

/**
 * Whether [state] represents an active non-terminal pipeline operation (kept for tests/callers).
 * Note that [ChatComposer] remains always visible in [HomeBottomSection] for mid-turn steering
 * and follow-ups during playback.
 */
internal fun isPipelineProcessing(state: SlothSpeakService.PipelineState): Boolean =
    state !is SlothSpeakService.PipelineState.Idle &&
        state !is SlothSpeakService.PipelineState.Complete &&
        state !is SlothSpeakService.PipelineState.Error &&
        state !is SlothSpeakService.PipelineState.InteractiveEnding

private fun isLlmTurnActiveFallback(
    state: SlothSpeakService.PipelineState,
    isViewingActivePipeline: Boolean
): Boolean = isViewingActivePipeline && (
    state is SlothSpeakService.PipelineState.Thinking ||
        state is SlothSpeakService.PipelineState.UsingTool ||
        state is SlothSpeakService.PipelineState.AwaitingToolConfirmation
    )

/**
 * Bottom section of the home screen: the compact contextual [StatusIndicator] whenever
 * [shouldShowStatusIndicator] holds, above the always-available [ChatComposer] (which switches
 * between mic/send and stop/steer controls when [isLlmTurnActive] is true).
 */
@Composable
internal fun HomeBottomSection(
    pipelineState: SlothSpeakService.PipelineState,
    isViewingActivePipeline: Boolean,
    isMuted: Boolean,
    currentSpeed: Float,
    voiceAvailable: Boolean,
    activeProvider: LlmProviderUiState?,
    onRetry: () -> Unit,
    onCancel: () -> Unit,
    onDismissError: () -> Unit,
    onStop: () -> Unit,
    onRestartPlayback: () -> Unit,
    onRewind20s: () -> Unit,
    onForward30s: () -> Unit,
    onPause: () -> Unit,
    onResume: () -> Unit,
    onSpeedChange: (Float) -> Unit,
    onGetPosition: () -> Long,
    onGetDuration: () -> Long,
    onStopConversation: () -> Unit,
    onToggleMute: () -> Unit,
    onMicClick: () -> Unit,
    onVoiceUnavailable: () -> Unit,
    onSend: (String) -> Unit,
    onModelPillClick: () -> Unit,
    isLlmTurnActive: Boolean = isLlmTurnActiveFallback(pipelineState, isViewingActivePipeline),
    onStopGeneration: () -> Unit = onStop,
    midTurnModelSwitched: Boolean = false,
    hasLiveTimeline: Boolean = true,
    isToolConfirmationDialogOpen: Boolean = false,
    onStatusIndicatorClick: (() -> Unit)? = null
) {
    if (shouldShowStatusIndicator(
            state = pipelineState,
            isViewingActivePipeline = isViewingActivePipeline,
            hasLiveTimeline = hasLiveTimeline,
            isToolConfirmationDialogOpen = isToolConfirmationDialogOpen
        )
    ) {
        StatusIndicator(
            pipelineState = pipelineState,
            onRetry = onRetry,
            onCancel = onCancel,
            onDismissError = onDismissError,
            onStop = onStop,
            onRestartPlayback = onRestartPlayback,
            onRewind20s = onRewind20s,
            onForward30s = onForward30s,
            onPause = onPause,
            onResume = onResume,
            currentSpeed = currentSpeed,
            onGetPosition = onGetPosition,
            onGetDuration = onGetDuration,
            onSpeedChange = onSpeedChange,
            onStopConversation = onStopConversation,
            isMuted = isMuted,
            onToggleMute = onToggleMute,
            onClick = onStatusIndicatorClick
        )
        Spacer(modifier = Modifier.height(8.dp))
    }

    ChatComposer(
        voiceAvailable = voiceAvailable,
        onMicClick = onMicClick,
        onVoiceUnavailable = onVoiceUnavailable,
        onSend = onSend,
        activeProvider = activeProvider,
        onModelPillClick = onModelPillClick,
        isTurnActive = isLlmTurnActive,
        onStop = onStopGeneration,
        onSteer = onSend,
        showMidTurnModelNotice = midTurnModelSwitched
    )
}

private data class ScrollFollowSnapshot(
    val canScrollForward: Boolean,
    val firstIndex: Int,
    val firstOffset: Int
)

/**
 * Conversation [LazyColumn] that reveals each new turn at its top and otherwise leaves the
 * scroll position entirely to the user while the answer streams.
 *
 * - When a turn arrives (the item count grows, or a conversation loads), the newest card is
 *   brought to the top of the viewport so the question, thinking/tools and the start of the
 *   answer are visible. Streaming chunks ([liveContentVersion]) and the end of a turn
 *   ([isStreamingActive]) never scroll the list: the text grows away below the viewport and the
 *   position the user scrolled to is preserved, both mid-stream and on completion.
 * - While a turn is streaming, a compact `"Jump to latest"` pill appears once the user scrolls
 *   *up* away from the newest content. Scrolling down to read ahead never shows it.
 */
@Composable
@Suppress("UNUSED_PARAMETER") // liveContentVersion is deliberately not a scroll trigger
internal fun ConversationListWithJumpToLatest(
    listState: LazyListState,
    itemCount: Int,
    liveContentVersion: Any?,
    isStreamingActive: Boolean,
    modifier: Modifier = Modifier,
    content: LazyListScope.() -> Unit
) {
    val scope = rememberCoroutineScope()
    var isUserScrolledUp by remember { mutableStateOf(false) }
    // Number of in-flight programmatic scrolls. While any is running its motion must not be
    // mistaken for the user scrolling up (and overlapping ones must not un-flag each other).
    var programmaticScrolls by remember { mutableIntStateOf(0) }
    var previousItemCount by remember { mutableIntStateOf(0) }
    var prevFirstIndex by remember { mutableIntStateOf(listState.firstVisibleItemIndex) }
    var prevFirstOffset by remember { mutableIntStateOf(listState.firstVisibleItemScrollOffset) }

    /** Scrolls the list ourselves, then re-baselines so the jump is never read as a user scroll. */
    suspend fun scrollProgrammatically(index: Int, animated: Boolean) {
        programmaticScrolls++
        try {
            if (animated) listState.animateScrollToItem(index) else listState.scrollToItem(index)
        } finally {
            programmaticScrolls--
            prevFirstIndex = listState.firstVisibleItemIndex
            prevFirstOffset = listState.firstVisibleItemScrollOffset
        }
    }

    // Only an *upward* user scroll reveals "Jump to latest". With the end of the list in view
    // (`canScrollForward == false`) there is nothing to jump to, so the pill always clears.
    LaunchedEffect(listState) {
        snapshotFlow {
            ScrollFollowSnapshot(
                canScrollForward = listState.canScrollForward,
                firstIndex = listState.firstVisibleItemIndex,
                firstOffset = listState.firstVisibleItemScrollOffset
            )
        }.collect { snap ->
            val movedUp = snap.firstIndex < prevFirstIndex ||
                (snap.firstIndex == prevFirstIndex && snap.firstOffset < prevFirstOffset)
            prevFirstIndex = snap.firstIndex
            prevFirstOffset = snap.firstOffset

            if (!snap.canScrollForward) {
                isUserScrolledUp = false
            } else if (programmaticScrolls == 0 && movedUp) {
                isUserScrolledUp = true
            }
        }
    }

    // Scroll on turn arrival only: a new turn, or a conversation loading/switching. Streaming
    // chunks and the end of a turn are intentionally not keys of this effect.
    LaunchedEffect(itemCount) {
        if (itemCount == previousItemCount) return@LaunchedEffect
        val previous = previousItemCount
        previousItemCount = itemCount
        isUserScrolledUp = false
        if (itemCount == 0) return@LaunchedEffect

        // Wait until the LazyColumn has actually laid out the newly appended item.
        val totalItems = snapshotFlow { listState.layoutInfo.totalItemsCount }.first { it >= itemCount }
        // The newest turn's card (not the trailing status spacer): its top holds the question,
        // the thinking/tool blocks and the beginning of the answer.
        val newestTurnIndex = (itemCount - 1).coerceAtMost(totalItems - 1)
        // A follow-up turn glides into view; an initial load or a conversation switch snaps.
        val animate = previous > 0 && itemCount > previous
        scrollProgrammatically(newestTurnIndex, animated = animate)
    }

    Box(modifier = modifier) {
        LazyColumn(
            state = listState,
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
            content = content
        )

        if (isUserScrolledUp && isStreamingActive) {
            JumpToLatestFab(
                onClick = {
                    isUserScrolledUp = false
                    val totalItems = listState.layoutInfo.totalItemsCount
                    if (totalItems > 0) {
                        scope.launch {
                            scrollProgrammatically(totalItems - 1, animated = true)
                        }
                    }
                },
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .padding(bottom = 12.dp)
            )
        }
    }
}

@Composable
internal fun JumpToLatestFab(
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    Surface(
        onClick = onClick,
        modifier = modifier,
        shape = RoundedCornerShape(50),
        color = SurfaceVariant,
        border = BorderStroke(1.dp, AccentGreen.copy(alpha = 0.6f)),
        shadowElevation = 4.dp
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp)
        ) {
            Icon(
                imageVector = Icons.Default.ArrowDownward,
                contentDescription = null,
                tint = AccentGreen,
                modifier = Modifier.size(16.dp)
            )
            Spacer(modifier = Modifier.width(6.dp))
            Text(
                text = "Jump to latest",
                style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                color = PureWhite
            )
        }
    }
}

/**
 * Scrolls the conversation list to the bottom spacer whenever the IME opens or
 * shrinks the list viewport so the latest Q&A card stays visible above the composer.
 */
@Composable
internal fun KeepLatestVisibleOnImeOpen(
    listState: LazyListState,
    itemCount: Int
) {
    val density = LocalDensity.current
    val imeInsets = WindowInsets.ime
    val currentItemCount by rememberUpdatedState(itemCount)
    LaunchedEffect(imeInsets, density, listState) {
        var previousImeBottomPx = 0
        var previousViewportHeight = 0
        snapshotFlow {
            imeInsets.getBottom(density) to listState.layoutInfo.viewportSize.height
        }.collect { (imeBottomPx, viewportHeight) ->
            val imeGrew = imeBottomPx > previousImeBottomPx
            val viewportShrankWithImeOpen =
                imeBottomPx > 0 && previousViewportHeight > 0 && viewportHeight < previousViewportHeight
            previousImeBottomPx = imeBottomPx
            previousViewportHeight = viewportHeight
            if ((imeGrew || viewportShrankWithImeOpen) && currentItemCount > 0) {
                // Wait for the current layout/deactivation pass to settle before scrolling.
                withFrameNanos { }
                val totalItems = listState.layoutInfo.totalItemsCount
                if (totalItems > 0) {
                    listState.scrollToItem(currentItemCount.coerceAtMost(totalItems - 1))
                }
            }
        }
    }
}

/**
 * Home screen [Scaffold] shell that applies system-bar and IME insets to both
 * the content area and snackbar host while consuming Scaffold's padding first
 * so the navigation bar is never double-padded when the soft keyboard opens.
 */
@Composable
internal fun MainScaffold(
    snackbarHostState: SnackbarHostState,
    topBar: @Composable () -> Unit,
    modifier: Modifier = Modifier,
    content: @Composable BoxScope.() -> Unit
) {
    Scaffold(
        modifier = modifier,
        containerColor = MaterialTheme.colorScheme.background,
        snackbarHost = {
            SnackbarHost(
                hostState = snackbarHostState,
                modifier = Modifier
                    .consumeWindowInsets(WindowInsets.navigationBars)
                    .imePadding()
            )
        },
        topBar = topBar
    ) { padding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .consumeWindowInsets(padding)
                .imePadding(),
            content = content
        )
    }
}

@Composable
private fun ActivePipelineChip(
    onClick: () -> Unit
) {
    val statusText = "Thinking..."

    val infiniteTransition = rememberInfiniteTransition(label = "pulse")
    val pulseAlpha by infiniteTransition.animateFloat(
        initialValue = 0.6f,
        targetValue = 1.0f,
        animationSpec = infiniteRepeatable(
            animation = tween(800),
            repeatMode = RepeatMode.Reverse
        ),
        label = "pulseAlpha"
    )

    Row(
        modifier = Modifier
            .clickable(onClick = onClick)
            .alpha(pulseAlpha)
            .background(
                color = AccentGreen.copy(alpha = 0.15f),
                shape = RoundedCornerShape(16.dp)
            )
            .padding(horizontal = 10.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(
            Icons.Default.Sync,
            contentDescription = null,
            tint = AccentGreen,
            modifier = Modifier.size(14.dp)
        )
        Spacer(modifier = Modifier.width(4.dp))
        Text(
            text = statusText,
            style = MaterialTheme.typography.labelSmall,
            color = AccentGreen
        )
    }
}

/**
 * Text-only question input bar shown when a model provider is configured but
 * voice input is unavailable (no speech-to-text provider set up).
 */
@Composable
fun TextInputQuestionBar(
    onQuestionSubmit: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    var text by remember { mutableStateOf("") }

    Column(modifier = modifier) {
        Text(
            text = "Voice input needs a speech-to-text provider — Settings",
            style = MaterialTheme.typography.bodySmall,
            color = TextSecondary
        )
        Spacer(modifier = Modifier.height(4.dp))
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.fillMaxWidth()
        ) {
            OutlinedTextField(
                value = text,
                onValueChange = { text = it },
                placeholder = { Text("Type your question…") },
                singleLine = true,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                colors = OutlinedTextFieldDefaults.colors(
                    focusedBorderColor = AccentGreen,
                    cursorColor = AccentGreen,
                    focusedLabelColor = AccentGreen
                ),
                modifier = Modifier.weight(1f)
            )
            Spacer(modifier = Modifier.width(8.dp))
            IconButton(
                onClick = {
                    if (text.isNotBlank()) {
                        onQuestionSubmit(text.trim())
                        text = ""
                    }
                },
                enabled = text.isNotBlank()
            ) {
                Icon(
                    Icons.AutoMirrored.Filled.Send,
                    contentDescription = "Send",
                    tint = if (text.isNotBlank()) AccentGreen else TextSecondary
                )
            }
        }
    }
}
