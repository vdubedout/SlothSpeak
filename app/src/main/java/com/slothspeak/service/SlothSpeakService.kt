package com.slothspeak.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.media.PlaybackParams
import android.media.session.MediaSession
import android.media.session.PlaybackState as AndroidPlaybackState
import android.os.Binder
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import androidx.annotation.RequiresApi
import androidx.core.app.NotificationCompat
import com.slothspeak.MainActivity
import com.slothspeak.api.ApiException
import com.slothspeak.api.OpenAiCompatibleClient
import com.slothspeak.api.TranscriptionClient
import com.slothspeak.audio.AudioFocusManager
import com.slothspeak.audio.AudioPlayer
import com.slothspeak.audio.BluetoothAudioRouter
import com.slothspeak.audio.FutoSttEngine
import com.slothspeak.audio.OpenAiCompatibleTtsSynthesizer
import com.slothspeak.audio.OnDeviceTtsSynthesizer
import com.slothspeak.audio.PiperTtsSynthesizer
import com.slothspeak.audio.PlaybackQueue
import com.slothspeak.audio.TtsEvent
import com.slothspeak.audio.TtsProcessor
import com.slothspeak.audio.TtsSynthesizer
import com.slothspeak.audio.VadAudioRecorder
import com.slothspeak.audio.WakeWordDetector
import com.slothspeak.data.ApiKeyManager
import com.slothspeak.data.CompatibleProviderManager
import com.slothspeak.data.FutoSttModelManager
import com.slothspeak.data.LlmProviderCatalog
import com.slothspeak.data.McpConfigManager
import com.slothspeak.data.MemoryConfigManager
import com.slothspeak.data.ToolConfigManager
import com.slothspeak.data.db.SlothSpeakDatabase
import com.slothspeak.data.db.entities.Conversation
import com.slothspeak.data.db.entities.ConversationMemory
import com.slothspeak.data.db.entities.QAPair
import com.slothspeak.harness.OpenAiCompatibleChatAdapter
import com.slothspeak.harness.SteeringQueue
import com.slothspeak.harness.TurnTimeline
import com.slothspeak.mcp.McpClient
import com.slothspeak.tools.MediaStorage
import com.slothspeak.tools.ToolCall
import com.slothspeak.tools.ToolConfirmationDecision
import com.slothspeak.tools.ToolConfirmationKind
import com.slothspeak.tools.ToolConfirmationRequest
import com.slothspeak.tools.ToolRegistry
import com.slothspeak.tools.conversationHistoryFrom
import com.slothspeak.tools.formatConfirmationOutcome
import com.slothspeak.tools.formatConfirmationPrompt
import com.slothspeak.tools.formatToolSummary
import com.slothspeak.tools.plugins.BraveSearchPlugin
import com.slothspeak.tools.plugins.HttpRequestPlugin
import com.slothspeak.tools.plugins.McpToolsPlugin
import com.slothspeak.tools.plugins.MemoryToolsPlugin
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File

/** Live streaming snapshot for the currently executing LLM turn, observed by the UI. */
data class LiveTurnSnapshot(
    val conversationId: Long?,
    val qaPairId: Long?,
    val questionText: String,
    val timeline: TurnTimeline,
    val isActive: Boolean,
    val startedAtMs: Long,
    val model: String? = null,
    val reasoningEffort: String? = null
)

class SlothSpeakService : Service() {

    private val binder = LocalBinder()
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var pipelineJob: Job? = null
    private var playbackJob: Job? = null
    private var delayedStopJob: Job? = null
    @Volatile private var pipelineSuperseded = false
    @Volatile private var lastPipelineProcessingState: PipelineState? = null
    @Volatile private var pendingPipelineResult: PipelineState.Complete? = null
    @Volatile private var pendingPipelineError: PipelineState.Error? = null
    @Volatile var isPipelineRunning = false
        private set

    // Tracks whether pause was caused by transient audio focus loss (vs user-initiated pause)
    @Volatile private var pausedByFocusLoss = false

    // Mute mode: when true, pipeline completes and saves but skips playback, ping, and follow-up
    @Volatile var isMuted = false
    @Volatile var wakeWordForegroundActive = false
        private set

    // TTS for an already-answered reply (synthesizeAndPlayReply); re-tapping the speaker
    // cancels the previous synthesis instead of queueing a second request.
    private var synthesisJob: Job? = null
    @Volatile private var pendingReadAloudCallback: ((List<File>) -> Unit)? = null

    /**
     * The progressive TTS run that owns the current session directory. Its
     * `finally` block deletes the directory unless every chunk succeeded, so a
     * cancelled or failed run never leaves orphaned audio behind.
     */
    private class SavedTurn(
        val conversationId: Long?,
        val qaPairId: Long?,
        val questionText: String,
        val answerText: String,
        val responseId: String,
        val model: String,
        val reasoningEffort: String?,
        val llmResponseSeconds: Int,
        val reasoningText: String?,
        val toolCallsJson: String?,
        val timelineJson: String? = null,
        val readAloud: Boolean
    )

    private class ProgressiveTtsRun(val turn: SavedTurn, val sessionDir: File, val queue: PlaybackQueue) {
        /** Playback consumer currently attached to this run's queue. */
        @Volatile var consumerActive = false
        /** Global playback position captured when the consumer detached. */
        @Volatile var resumePositionMs = 0L
        /** audioFilePaths persisted (all chunks succeeded). */
        @Volatile var committed = false
        /** Producer failed (consumer may still be draining). */
        @Volatile var failed = false
        @Volatile var failure: Throwable? = null
        /** raiseTtsError already surfaced this run's failure. */
        @Volatile var errorRaised = false
        /** Planned chunk count from the Started event (0 until then). */
        @Volatile var totalChunks = 0
        /** Every chunk synthesized (Completed event seen) — audio stays on disk. */
        @Volatile var completed = false
        /** The producer coroutine has finished (success, failure or cancel). */
        @Volatile var producerDone = false
    }

    @Volatile private var activeTtsRun: ProgressiveTtsRun? = null

    // Early DB persistence tracking
    @Volatile private var earlyConversationId: Long? = null
    @Volatile private var earlyQaPairId: Long? = null
    @Volatile private var earlyConversationWasNew: Boolean = false

    private val _activeConversationId = MutableStateFlow<Long?>(null)
    val activeConversationId: StateFlow<Long?> = _activeConversationId
    private var wakeLock: PowerManager.WakeLock? = null
    private var playbackWakeLock: PowerManager.WakeLock? = null
    private var playbackWakeLockCount = 0
    private var vadRecorder: VadAudioRecorder? = null
    private var followUpJob: Job? = null
    private var onDeviceTtsSynthesizer: OnDeviceTtsSynthesizer? = null

    // Wake word trigger state flow — observed by the ViewModel to start a fresh New Question
    private val _wakeWordTriggered = MutableStateFlow(false)
    val wakeWordTriggered: StateFlow<Boolean> = _wakeWordTriggered

    private lateinit var apiKeyManager: ApiKeyManager
    private lateinit var transcriptionClient: TranscriptionClient
    private lateinit var compatibleProviderManager: CompatibleProviderManager
    private lateinit var openAiCompatibleClient: OpenAiCompatibleClient
    private lateinit var llmProviderCatalog: LlmProviderCatalog
    private lateinit var toolConfigManager: ToolConfigManager
    private lateinit var mcpConfigManager: McpConfigManager
    private lateinit var mcpClient: McpClient
    private lateinit var toolRegistry: ToolRegistry
    private lateinit var llmTurnExecutor: LlmTurnExecutor
    private lateinit var memoryConfigManager: MemoryConfigManager
    private lateinit var conversationSummarizer: ConversationSummarizer
    private lateinit var audioPlayer: AudioPlayer
    private lateinit var database: SlothSpeakDatabase
    private lateinit var audioFocusManager: AudioFocusManager
    private lateinit var bluetoothRouter: BluetoothAudioRouter
    private var mediaSession: MediaSession? = null

    private val _pipelineState = MutableStateFlow<PipelineState>(PipelineState.Idle)
    val pipelineState: StateFlow<PipelineState> = _pipelineState

    private val _liveTurnSnapshot = MutableStateFlow<LiveTurnSnapshot?>(null)
    val liveTurnSnapshot: StateFlow<LiveTurnSnapshot?> = _liveTurnSnapshot
    @Volatile private var liveTurnSnapshotOwner: Any? = null

    // LLM response metadata for current pipeline run
    private var lastLlmResponseSeconds: Int = 0
    private var lastReasoningEffort: String? = null
    @Volatile private var lastLlmModel: String? = null
    @Volatile private var lastReasoningText: String? = null
    /** Serialised [com.slothspeak.tools.ToolTraceEntry] list of the last LLM call; null when no tool ran. */
    @Volatile private var lastToolCallsJson: String? = null
    /** Serialised [TurnTimeline] of the last LLM call; null when the timeline had no blocks. */
    @Volatile private var lastTimelineJson: String? = null

    // Tool confirmation bridge: non-null while the pipeline is suspended in
    // PipelineState.AwaitingToolConfirmation. The UI completes it via resolveToolConfirmation();
    // cancel/stop complete it with DENY so a pipeline never hangs on an unanswered prompt.
    @Volatile private var pendingToolConfirmation: CompletableDeferred<ToolConfirmationDecision>? = null
    @Volatile private var activeSteeringQueue: SteeringQueue? = null

    sealed class PipelineState {
        data object Idle : PipelineState()
        data object Transcribing : PipelineState()
        data class Transcribed(val questionText: String) : PipelineState()
        data class Thinking(
            val questionText: String,
            val reasoningEffort: String = "",
            val statusMessage: String = "",
            val elapsedSeconds: Int = 0,
            val thinkingLabel: String = "Thinking"
        ) : PipelineState()
        /** A tool plugin is running (web search, HTTP request, …) as part of the LLM step. */
        data class UsingTool(
            val questionText: String,
            val toolName: String,
            val summary: String,
            val elapsedSeconds: Int = 0
        ) : PipelineState()
        /** The pipeline is suspended until the user approves or denies a sensitive tool call. */
        data class AwaitingToolConfirmation(
            val questionText: String,
            val request: ToolConfirmationRequest
        ) : PipelineState()
        data class ThinkingComplete(
            val questionText: String,
            val answerText: String,
            val responseId: String
        ) : PipelineState()
        data class GeneratingAudio(
            val questionText: String,
            val answerText: String,
            val responseId: String,
            val completedChunks: Int,
            val totalChunks: Int,
            val statusMessage: String = "",
            val fromReadAloud: Boolean = false
        ) : PipelineState()
        data class Playing(
            val questionText: String,
            val answerText: String,
            val responseId: String,
            val conversationId: Long,
            val currentChunk: Int,
            val totalChunks: Int,
            /** Empty while later chunks are still generating; full list once saved. */
            val audioFiles: List<File>,
            val isPaused: Boolean = false,
            val reasoningText: String? = null,
            val isReplay: Boolean = false,
            /** True while the producer is still synthesizing later chunks. */
            val isGenerating: Boolean = false,
            /** True while playback is caught up with the synthesis frontier. */
            val isBuffering: Boolean = false,
            /** Chunks synthesized so far (UI shows "Generating… (n/total)"). */
            val readyChunks: Int = 0,
            /** Room id of the played QAPair when known (read-aloud of a saved turn). */
            val qaPairId: Long? = null
        ) : PipelineState()
        data class Complete(
            val questionText: String,
            val answerText: String,
            val responseId: String,
            val conversationId: Long,
            val audioFiles: List<File>,
            val model: String,
            val reasoningEffort: String?,
            val llmResponseSeconds: Int,
            val reasoningText: String? = null,
            /** Room id of the saved QAPair — null for legacy/replay results. */
            val qaPairId: Long? = null,
            /** Serialised [com.slothspeak.tools.ToolTraceEntry] list when tools were used for this answer. */
            val toolCallsJson: String? = null,
            /** Serialised [TurnTimeline] JSON for chronological turn display. */
            val timelineJson: String? = null,
            val wasStopped: Boolean = false
        ) : PipelineState()
        data class ListeningForFollowUp(
            val conversationId: Long,
            val isPromptPlaying: Boolean = true,
            val isListening: Boolean = false,
            val isSpeechDetected: Boolean = false
        ) : PipelineState()
        data class InteractiveEnding(
            val conversationId: Long
        ) : PipelineState()
        data class Error(
            val message: String,
            val failedStep: FailedStep,
            val audioFile: File? = null,
            val questionText: String? = null,
            val answerText: String? = null,
            val responseId: String? = null,
            val isRetryable: Boolean = true,
            val conversationId: Long? = null,
            val qaPairId: Long? = null,
            val model: String? = null,
            val fromReadAloud: Boolean = false
        ) : PipelineState()
    }

    enum class FailedStep {
        TRANSCRIPTION, LLM, TTS, PLAYBACK
    }

    inner class LocalBinder : Binder() {
        fun getService(): SlothSpeakService = this@SlothSpeakService
    }

    override fun onCreate() {
        super.onCreate()
        val testDeps = testDepsFactory?.invoke(applicationContext)
        apiKeyManager = testDeps?.apiKeyManager ?: ApiKeyManager(applicationContext)
        transcriptionClient = TranscriptionClient(apiKeyManager)
        compatibleProviderManager = testDeps?.compatibleProviderManager ?: CompatibleProviderManager(applicationContext)
        openAiCompatibleClient = OpenAiCompatibleClient(compatibleProviderManager)
        llmProviderCatalog = LlmProviderCatalog(apiKeyManager, compatibleProviderManager)
        toolConfigManager = testDeps?.toolConfigManager ?: ToolConfigManager(applicationContext)
        mcpConfigManager = testDeps?.mcpConfigManager ?: McpConfigManager(applicationContext)
        mcpClient = McpClient()
        memoryConfigManager = MemoryConfigManager(applicationContext)
        conversationSummarizer = ConversationSummarizer { provider, systemPrompt, userPrompt ->
            openAiCompatibleClient.chat(
                question = userPrompt,
                history = emptyList(),
                provider = provider,
                systemPrompt = systemPrompt
            ).answerText
        }
        database = testDeps?.database ?: SlothSpeakDatabase.getInstance(applicationContext)
        // The registry's call timeout also covers the time the user spends on a write-confirmation
        // prompt, so it must be generous; the network calls themselves are bounded by each
        // plugin's own OkHttp timeouts (connect/read/call). The user can cancel at any time.
        toolRegistry = ToolRegistry(
            plugins = listOf(
                BraveSearchPlugin(toolConfigManager),
                HttpRequestPlugin(toolConfigManager),
                MemoryToolsPlugin(database.conversationMemoryDao(), database.conversationDao(), toolConfigManager),
                McpToolsPlugin(mcpConfigManager, mcpClient)
            ),
            callTimeoutMs = TOOL_CALL_TIMEOUT_MS
        )
        // The one LLM execution path: every pipeline (voice, text, retry) runs its turn here.
        llmTurnExecutor = LlmTurnExecutor(
            activeProvider = { llmProviderCatalog.getActiveProviderConfig() },
            baseSystemPrompt = { apiKeyManager.getEffectiveSystemPrompt() },
            toolSafetyPrompt = { toolConfigManager.getToolSafetyPrompt() },
            toolRegistry = toolRegistry,
            maxToolCalls = { toolConfigManager.getMaxToolCalls() },
            adapterFactory = { provider -> OpenAiCompatibleChatAdapter(openAiCompatibleClient, provider) },
            log = { message -> Log.d(TAG, message) }
        )
        audioPlayer = AudioPlayer()
        bluetoothRouter = BluetoothAudioRouter(applicationContext)
        audioFocusManager = AudioFocusManager(applicationContext).also {
            it.bluetoothRouter = bluetoothRouter
        }
        createNotificationChannel()
        BackgroundCompletionNotifier.ensureChannel(this)
        observePromptCompletion()
        setupMediaSession()
        setupAudioFocusCallbacks()
        // Orphan backstop (process death mid-synthesis): sweep stale, unreferenced
        // session directories once at startup.
        serviceScope.launch(Dispatchers.IO) {
            try {
                val audioRoot = File(filesDir, "audio")
                val referenced = database.conversationDao().getAllAudioPaths()
                val removed = TtsSessionSweeper.staleDirs(audioRoot, referenced, System.currentTimeMillis())
                if (removed > 0) Log.i(TAG, "Swept $removed stale TTS session director(ies)")
            } catch (e: Exception) {
                Log.w(TAG, "TTS session sweep failed", e)
            }
        }
    }

    // ============================================================
    // Foreground / background state (issue #24)
    // ============================================================

    /**
     * Whether the app's UI is currently in the foreground. Synced by the ViewModel from
     * `MainActivity`'s `ON_START` / `ON_STOP` (and set to false when the task is removed).
     * Drives both the completion-notification rule and "no passive listening while
     * backgrounded".
     */
    @Volatile private var appInForeground = true

    /**
     * Updates the app foreground state. Called on `ServiceConnection` too, so a freshly
     * (re)bound service immediately knows whether the UI is visible.
     */
    fun setAppInForeground(isForeground: Boolean) {
        val wasForeground = appInForeground
        appInForeground = isForeground
        if (isForeground) {
            // A stale "Answer ready" notification must not survive the user coming back.
            BackgroundCompletionNotifier.clearNotification(this)
            return
        }
        if (wasForeground) {
            Log.i(TAG, "App backgrounded — keeping the active pipeline alive")
        }
    }

    /**
     * Watches the pipeline for terminal states and posts the completion notification when
     * the app is in the background. Cancelled runs end in [PipelineState.Idle] and are
     * therefore never announced.
     */
    private fun observePromptCompletion() {
        serviceScope.launch {
            _pipelineState.collect { state ->
                when (state) {
                    is PipelineState.Complete -> maybeNotifyCompletion(
                        CompletionNotificationPolicy.Outcome.ANSWER_READY,
                        state.conversationId,
                        state.answerText
                    )
                    is PipelineState.Error -> maybeNotifyCompletion(
                        CompletionNotificationPolicy.Outcome.FAILED,
                        state.conversationId,
                        state.message
                    )
                    else -> Unit
                }
            }
        }
    }

    private fun maybeNotifyCompletion(
        outcome: CompletionNotificationPolicy.Outcome,
        conversationId: Long?,
        text: String?
    ) {
        if (!CompletionNotificationPolicy.shouldPost(appInForeground)) return
        Log.i(TAG, "Prompt finished in the background — posting $outcome notification")
        BackgroundCompletionNotifier.post(this, outcome, conversationId, text)
    }

    /**
     * Re-asserts the pipeline foreground service type (`dataSync` + `mediaPlayback`[, mic]).
     * Promotions happen while the app is still visible (the pipeline starts from a user
     * action), so Android's `ForegroundServiceStartNotAllowedException` cannot be triggered
     * by backgrounding later. Falls back silently when the platform refuses.
     */
    private fun ensurePipelineForeground() {
        val micGranted = checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
        val serviceType =
            ForegroundServiceTypes.forPipeline(android.os.Build.VERSION.SDK_INT, micGranted)
        try {
            if (serviceType != 0) {
                androidx.core.app.ServiceCompat.startForeground(
                    this, NOTIFICATION_ID, createNotification("Preparing..."), serviceType
                )
            } else {
                startForeground(NOTIFICATION_ID, createNotification("Preparing..."))
            }
        } catch (e: Exception) {
            Log.w(TAG, "Could not promote pipeline to foreground", e)
        }
    }

    private fun setupMediaSession() {
        mediaSession = MediaSession(this, "SlothSpeak").apply {
            setCallback(object : MediaSession.Callback() {
                override fun onPlay() {
                    if (_pipelineState.value is PipelineState.Playing) {
                        resumePlayback()
                    }
                }

                override fun onPause() {
                    if (_pipelineState.value is PipelineState.Playing) {
                        pausePlayback()
                    }
                }

                override fun onStop() {
                    if (_pipelineState.value is PipelineState.Playing) {
                        stopPlayback()
                    }
                }
            })
            // Set initial inactive state
            setPlaybackState(
                AndroidPlaybackState.Builder()
                    .setState(AndroidPlaybackState.STATE_NONE, 0, 1.0f)
                    .setActions(
                        AndroidPlaybackState.ACTION_PLAY or
                                AndroidPlaybackState.ACTION_PAUSE or
                                AndroidPlaybackState.ACTION_STOP or
                                AndroidPlaybackState.ACTION_PLAY_PAUSE
                    )
                    .build()
            )
        }
    }

    private fun setupAudioFocusCallbacks() {
        audioFocusManager.onFocusGained = {
            val state = _pipelineState.value
            if (state is PipelineState.Playing && state.isPaused && pausedByFocusLoss) {
                Log.d(TAG, "Focus regained after transient loss, resuming playback")
                pausedByFocusLoss = false
                resumePlayback()
            }
        }
        audioFocusManager.onFocusLostTransient = {
            val state = _pipelineState.value
            if (state is PipelineState.Playing && !state.isPaused) {
                Log.d(TAG, "Focus lost transiently, pausing playback")
                pausePlayback()
                pausedByFocusLoss = true
            }
        }
        audioFocusManager.onFocusLost = {
            val state = _pipelineState.value
            if (state is PipelineState.Playing) {
                Log.d(TAG, "Focus lost permanently, stopping playback")
                stopPlayback()
            } else if (state is PipelineState.ListeningForFollowUp) {
                Log.d(TAG, "Focus lost during follow-up listening, ending conversation")
                cancelFollowUpListening()
                endInteractiveConversation(state.conversationId)
            }
        }
    }

    private fun updateMediaSessionState(state: Int) {
        mediaSession?.setPlaybackState(
            AndroidPlaybackState.Builder()
                .setState(state, audioPlayer.getCurrentPosition().toLong(), audioPlayer.state.value.playbackSpeed)
                .setActions(
                    AndroidPlaybackState.ACTION_PLAY or
                            AndroidPlaybackState.ACTION_PAUSE or
                            AndroidPlaybackState.ACTION_STOP or
                            AndroidPlaybackState.ACTION_PLAY_PAUSE
                )
                .build()
        )
    }

    private fun activateMediaSession() {
        mediaSession?.isActive = true
        updateMediaSessionState(AndroidPlaybackState.STATE_PLAYING)
    }

    // ============================================================
    // TTS synthesizer factory
    // ============================================================

    private fun createTtsSynthesizer(): TtsSynthesizer {
        val config = apiKeyManager.getEffectiveTtsConfig()
        return when (config.provider) {
            ApiKeyManager.TTS_PROVIDER_TOGETHER,
            ApiKeyManager.TTS_PROVIDER_CUSTOM ->
                OpenAiCompatibleTtsSynthesizer(config)
            ApiKeyManager.TTS_PROVIDER_PIPER ->
                // Process-wide so a downloaded voice stays loaded across replies;
                // the language mode is read per chunk so switching it takes effect
                // without reloading anything.
                PiperTtsSynthesizer.get(applicationContext) {
                    apiKeyManager.getPiperTtsLanguage()
                }
            else -> {
                var engine = onDeviceTtsSynthesizer
                if (engine == null) {
                    engine = OnDeviceTtsSynthesizer(applicationContext)
                    onDeviceTtsSynthesizer = engine
                }
                engine
            }
        }
    }

    private fun deactivateMediaSession() {
        updateMediaSessionState(AndroidPlaybackState.STATE_STOPPED)
        mediaSession?.isActive = false
    }

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Android 14+ (targetSdk 35): starting a foreground service with the manifest-declared
        // microphone type requires RECORD_AUDIO to be granted AT THIS MOMENT. Text-only users
        // may never have granted mic access — degrade to dataSync/mediaPlayback instead of
        // crashing with SecurityException. Voice recording from a foreground activity remains
        // permitted without the FGS microphone type.
        val micGranted = checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
        val serviceType =
            ForegroundServiceTypes.forPipeline(android.os.Build.VERSION.SDK_INT, micGranted)
        if (serviceType != 0) {
            androidx.core.app.ServiceCompat.startForeground(
                this, NOTIFICATION_ID, createNotification("Preparing..."), serviceType
            )
        } else {
            startForeground(NOTIFICATION_ID, createNotification("Preparing..."))
        }
        return START_NOT_STICKY
    }

    private fun emitProcessingState(state: PipelineState, notification: String? = null) {
        lastPipelineProcessingState = state
        if (!pipelineSuperseded) {
            _pipelineState.value = state
            notification?.let { updateNotification(it) }
        }
    }

    // ============================================================
    // LLM turn (OpenAI-compatible providers) + tool plumbing
    // ============================================================

    /**
     * Conversation history for the LLM turn, oldest first. Each previous answer that
     * used tools carries a digest of those calls (issue #14) so the model does not relaunch
     * identical calls in a follow-up. The placeholder row of the question currently being
     * answered has no answer yet and is skipped. Empty when the conversation is new.
     */
    private suspend fun loadConversationHistory(conversationId: Long?): List<Pair<String, String>> {
        if (conversationId == null) return emptyList()
        return withContext(Dispatchers.IO) {
            conversationHistoryFrom(database.conversationDao().getQAPairsForConversationOnce(conversationId))
        }
    }

    /**
     * The shared LLM turn behind [runTurn]: runs [LlmTurnExecutor.runTurn] under the
     * Thinking / UsingTool status clock so the voice, text and retry pipelines all show the
     * same status, keep the elapsed timer current and record the same response metadata
     * ([lastLlmResponseSeconds], [lastReasoningEffort], [lastReasoningText],
     * [lastToolCallsJson]).
     *
     * @param notification notification text while the request is sent
     * @return the turn outcome for the caller to persist via [saveAnswerText]
     * @throws ApiException when no provider is configured or the request fails; the timer
     *   is stopped on every exit path
     */
    private fun clearLiveTurnSnapshot(owner: Any? = null) {
        if (owner == null || liveTurnSnapshotOwner === owner) {
            liveTurnSnapshotOwner = null
            _liveTurnSnapshot.value = null
        }
    }

    private suspend fun runLlmTurn(
        questionText: String,
        history: List<Pair<String, String>>,
        notification: String,
        conversationId: Long?,
        qaPairId: Long?,
        snapshotOwner: Any
    ): LlmStepOutcome {
        val provider = llmTurnExecutor.resolveProvider()
        val effortLabel = effortLabelOf(provider)
        val startedAtMs = System.currentTimeMillis()
        liveTurnSnapshotOwner = snapshotOwner
        _liveTurnSnapshot.value = LiveTurnSnapshot(
            conversationId = conversationId,
            qaPairId = qaPairId,
            questionText = questionText,
            timeline = TurnTimeline(),
            isActive = true,
            startedAtMs = startedAtMs,
            model = provider.modelId,
            reasoningEffort = effortLabel.ifBlank { null }
        )

        emitProcessingState(
            PipelineState.Thinking(
                questionText = questionText,
                reasoningEffort = effortLabel,
                statusMessage = "Sending request to ${provider.displayName}...",
                elapsedSeconds = 0,
                thinkingLabel = "Thinking"
            ),
            notification
        )

        // Updates the elapsed time of the Thinking / UsingTool status every second
        val timerJob = launchThinkingTimer("Thinking", effortLabel)
        val throttler = LiveTimelineThrottler(scope = serviceScope) { timeline ->
            if (liveTurnSnapshotOwner === snapshotOwner) {
                _liveTurnSnapshot.value = LiveTurnSnapshot(
                    conversationId = earlyConversationId ?: conversationId,
                    qaPairId = earlyQaPairId ?: qaPairId,
                    questionText = questionText,
                    timeline = timeline,
                    isActive = true,
                    startedAtMs = startedAtMs,
                    model = provider.modelId,
                    reasoningEffort = effortLabel.ifBlank { null }
                )
            }
        }

        lastReasoningText = null
        lastToolCallsJson = null
        lastTimelineJson = null
        val steeringQueue = SteeringQueue()
        activeSteeringQueue = steeringQueue
        val mediaStorage = MediaStorage(this)
        val mediaSaver: (String, String?) -> String? = { base64, mime ->
            val convId = earlyConversationId ?: conversationId ?: _activeConversationId.value ?: 0L
            mediaStorage.saveBase64Image(convId, base64, mime)
        }
        val llmStartTime = System.currentTimeMillis()
        try {
            val outcome = llmTurnExecutor.runTurn(
                questionText,
                history,
                turnStatus(questionText, effortLabel, throttler),
                steeringQueue = steeringQueue,
                mediaSaver = mediaSaver
            )
            throttler.flush()
            lastLlmResponseSeconds = ((System.currentTimeMillis() - llmStartTime) / 1000).toInt()
            lastReasoningEffort = if (provider.thinkingEnabled) provider.reasoningEffort else null
            lastReasoningText = outcome.reasoningText
            lastToolCallsJson = outcome.toolCallsJson
            lastTimelineJson = outcome.timelineJson
            return outcome
        } finally {
            if (activeSteeringQueue === steeringQueue) {
                activeSteeringQueue = null
            }
            steeringQueue.close()
            throttler.close()
            timerJob.cancel()
        }
    }

    /**
     * Maps the executor's status callbacks onto the pipeline states and the foreground
     * notification: a tool call shows [PipelineState.UsingTool] with its summary, a
     * confirmation prompt suspends in [PipelineState.AwaitingToolConfirmation] (see
     * [awaitToolConfirmation]), and once a tool result is fed back the status returns to
     * "Thinking" with the elapsed clock carried over.
     */
    private fun turnStatus(
        questionText: String,
        effortLabel: String,
        throttler: LiveTimelineThrottler
    ): LlmTurnStatus =
        object : LlmTurnStatus {
            override fun onThinking() {
                emitProcessingState(
                    PipelineState.Thinking(
                        questionText = questionText,
                        reasoningEffort = effortLabel,
                        statusMessage = "Waiting for response...",
                        elapsedSeconds = currentElapsedSeconds()
                    ),
                    "Thinking${if (effortLabel.isNotEmpty()) " ($effortLabel)" else ""}..."
                )
            }

            override fun onToolCall(call: ToolCall) {
                val summary = formatToolSummary(call)
                emitProcessingState(
                    PipelineState.UsingTool(questionText, call.name, summary, currentElapsedSeconds()),
                    summary
                )
            }

            override suspend fun onAwaitingConfirmation(
                request: ToolConfirmationRequest
            ): ToolConfirmationDecision = awaitToolConfirmation(questionText, request)

            override fun onTimelineUpdate(timeline: TurnTimeline, isBlockTransition: Boolean) {
                throttler.submit(timeline, isBlockTransition)
            }
        }

    /**
     * The shared turn flow behind every LLM answer — the voice pipeline ([runPipeline]),
     * the text pipeline ([runPipelineFromText]) and the LLM retry ([retryFromError]) all
     * end up here: LLM turn ([runLlmTurn]) → ThinkingComplete → T1 persist
     * ([saveAnswerText]) → progressive TTS + playback ([runProgressiveAudio]), or a silent
     * Complete when [autoSpeak] is false (text answers; audio is synthesized on demand
     * later via [synthesizeAndPlayReply]).
     *
     * The early placeholder row is the caller's business: it is inserted before the turn
     * so the question shows in history while the model thinks, and a retry reuses the one
     * the failed attempt left behind. A failed LLM step surfaces through [handleError] and
     * this returns null — the caller has nothing left to do.
     *
     * @param existingConversationId conversation the turn belongs to (null: a new one)
     * @param showResponseReceived emit the brief "Response received, processing..." status
     *   after the turn (voice pipeline only)
     * @return the persisted turn with its resolved ids, or null when the LLM step failed
     */
    private suspend fun runTurn(
        questionText: String,
        existingConversationId: Long?,
        notification: String,
        autoSpeak: Boolean = true,
        showResponseReceived: Boolean = false
    ): SavedTurn? {
        val snapshotOwner = Any()
        val outcome = try {
            runLlmTurn(
                questionText = questionText,
                history = loadConversationHistory(existingConversationId),
                notification = notification,
                conversationId = earlyConversationId ?: existingConversationId,
                qaPairId = earlyQaPairId,
                snapshotOwner = snapshotOwner
            )
        } catch (e: CancellationException) {
            clearLiveTurnSnapshot(snapshotOwner)
            throw e
        } catch (e: Exception) {
            clearLiveTurnSnapshot(snapshotOwner)
            handleError(e, FailedStep.LLM, questionText = questionText)
            return null
        }

        if (outcome.wasStopped) {
            val turn = saveAnswerText(
                SavedTurn(
                    conversationId = earlyConversationId,
                    qaPairId = earlyQaPairId,
                    questionText = questionText,
                    answerText = outcome.answerText,
                    responseId = outcome.responseId,
                    model = outcome.providerModel,
                    reasoningEffort = lastReasoningEffort,
                    llmResponseSeconds = lastLlmResponseSeconds,
                    reasoningText = outcome.reasoningText,
                    toolCallsJson = outcome.toolCallsJson,
                    timelineJson = outcome.timelineJson,
                    readAloud = false
                ),
                fallbackConversationId = existingConversationId
            )
            clearLiveTurnSnapshot(snapshotOwner)

            val complete = PipelineState.Complete(
                questionText = turn.questionText,
                answerText = turn.answerText,
                responseId = turn.responseId,
                conversationId = turn.conversationId ?: -1L,
                audioFiles = emptyList(),
                model = turn.model,
                reasoningEffort = turn.reasoningEffort,
                llmResponseSeconds = turn.llmResponseSeconds,
                reasoningText = turn.reasoningText,
                qaPairId = turn.qaPairId,
                toolCallsJson = turn.toolCallsJson,
                timelineJson = turn.timelineJson,
                wasStopped = true
            )
            isPipelineRunning = false
            _activeConversationId.value = null
            if (pipelineSuperseded) {
                pendingPipelineResult = complete
            } else {
                _pipelineState.value = complete
                updateNotification("Stopped")
            }
            stopSelfWithWakeWordGuard()
            return turn
        }

        if (showResponseReceived) {
            emitProcessingState(PipelineState.Thinking(
                questionText = questionText,
                reasoningEffort = outcome.effortLabel,
                statusMessage = "Response received, processing...",
                elapsedSeconds = currentElapsedSeconds()
            ))
        }
        emitProcessingState(PipelineState.ThinkingComplete(questionText, outcome.answerText, outcome.responseId))

        // Step 3: persist the answer text immediately (T1), then synthesize progressively.
        // audioFilePaths are only saved once every chunk succeeded (T2).
        val turn = saveAnswerText(
            SavedTurn(
                conversationId = earlyConversationId,
                qaPairId = earlyQaPairId,
                questionText = questionText,
                answerText = outcome.answerText,
                responseId = outcome.responseId,
                model = outcome.providerModel,
                reasoningEffort = lastReasoningEffort,
                llmResponseSeconds = lastLlmResponseSeconds,
                reasoningText = outcome.reasoningText,
                toolCallsJson = outcome.toolCallsJson,
                timelineJson = outcome.timelineJson,
                readAloud = false
            ),
            fallbackConversationId = existingConversationId
        )
        clearLiveTurnSnapshot(snapshotOwner)

        if (autoSpeak) {
            runProgressiveAudio(turn)
        } else {
            // Silent mode — the answer is shown as text; audio can be synthesized on
            // demand later via synthesizeAndPlayReply().
            val complete = PipelineState.Complete(
                questionText = turn.questionText,
                answerText = turn.answerText,
                responseId = turn.responseId,
                conversationId = turn.conversationId ?: -1L,
                audioFiles = emptyList(),
                model = turn.model,
                reasoningEffort = turn.reasoningEffort,
                llmResponseSeconds = turn.llmResponseSeconds,
                reasoningText = turn.reasoningText,
                qaPairId = turn.qaPairId,
                toolCallsJson = turn.toolCallsJson,
                timelineJson = turn.timelineJson
            )
            if (pipelineSuperseded || playbackJob?.isActive == true) {
                pendingPipelineResult = complete
                isPipelineRunning = false
            } else {
                isPipelineRunning = false
                _activeConversationId.value = null
                _pipelineState.value = complete
                updateNotification("Answer ready")
                scheduleStopSelfWithWakeWordGuard()
            }
        }
        return turn
    }


    /**
     * Suspends the pipeline until the user answers the dialog shown for [request]
     * (MainScreen → [resolveToolConfirmation]). Cancel/stop answer a pending prompt with
     * [ToolConfirmationDecision.DENY] so a pipeline never hangs on it; cancelling the
     * pipeline coroutine itself propagates unchanged.
     *
     * Status/notification wording depends on the request kind: HTTP writes keep the
     * method/host line, conversation reads are described in words, and MCP tools show the
     * tool/server name without exposing arguments or secrets.
     */
    private suspend fun awaitToolConfirmation(
        questionText: String,
        request: ToolConfirmationRequest
    ): ToolConfirmationDecision {
        val deferred = CompletableDeferred<ToolConfirmationDecision>()
        pendingToolConfirmation = deferred
        val queueForConfirmation = activeSteeringQueue
        queueForConfirmation?.registerConfirmationAbort {
            deferred.complete(ToolConfirmationDecision.DENY)
        }
        emitProcessingState(
            PipelineState.AwaitingToolConfirmation(questionText, request),
            formatConfirmationPrompt(request)
        )
        try {
            val decision = deferred.await()
            // Approved or denied, the tool call is still finishing — show it as in progress
            // (the clock restarts visually on the next timer tick).
            val summary = formatConfirmationOutcome(request, decision)
            val notification = when (request.kind) {
                ToolConfirmationKind.HTTP_WRITE -> "Finishing HTTP ${request.method} ${request.host}"
                ToolConfirmationKind.CONVERSATION_READ -> summary
                ToolConfirmationKind.MCP_TOOL -> summary
            }
            emitProcessingState(
                PipelineState.UsingTool(questionText, request.toolName, summary, currentElapsedSeconds()),
                notification
            )
            return decision
        } finally {
            queueForConfirmation?.clearConfirmationAbort()
            if (pendingToolConfirmation === deferred) pendingToolConfirmation = null
        }
    }

    /**
     * Answers the pending [PipelineState.AwaitingToolConfirmation] prompt with the user's
     * [decision]. No-op when nothing is pending (e.g. the dialog outlived the prompt).
     */
    fun resolveToolConfirmation(decision: ToolConfirmationDecision) {
        val deferred = pendingToolConfirmation ?: return
        pendingToolConfirmation = null
        Log.i(TAG, "Tool confirmation resolved: $decision")
        deferred.complete(decision)
    }

    /** Fail closed: cancel/stop must never leave a confirmation prompt without an answer. */
    private fun denyPendingToolConfirmation() {
        val deferred = pendingToolConfirmation ?: return
        pendingToolConfirmation = null
        deferred.complete(ToolConfirmationDecision.DENY)
    }

    /** True while an LLM turn is actively running and accepting mid-run steering or stop. */
    fun isLlmTurnActive(): Boolean = activeSteeringQueue != null && isPipelineRunning

    /** Queues a live user steering instruction for the active LLM turn. */
    fun steerActiveTurn(text: String): Boolean {
        val queue = activeSteeringQueue ?: return false
        if (!isPipelineRunning) return false
        return queue.enqueueSteer(text) != null
    }

    /** Immediately interrupts the active tool (or pending confirmation) so queued steers apply. */
    fun interruptActiveToolForSteer(steerId: String? = null): Boolean {
        val queue = activeSteeringQueue ?: return false
        if (!isPipelineRunning) return false
        val interrupted = queue.interruptActiveTool(steerId)
        denyPendingToolConfirmation()
        return interrupted
    }

    /** Requests a graceful, non-destructive stop of the active LLM turn, preserving partial output. */
    fun stopActiveTurnGracefully(): Boolean {
        val queue = activeSteeringQueue ?: return false
        if (!isPipelineRunning) return false
        queue.requestGracefulStop()
        denyPendingToolConfirmation()
        return true
    }

    /** Elapsed seconds currently shown by the Thinking / UsingTool status (0 in other states). */
    private fun currentElapsedSeconds(): Int {
        val state = if (pipelineSuperseded) lastPipelineProcessingState else _pipelineState.value
        return when (state) {
            is PipelineState.Thinking -> state.elapsedSeconds
            is PipelineState.UsingTool -> state.elapsedSeconds
            else -> 0
        }
    }

    /**
     * Ticks once a second for the duration of the LLM step and keeps the elapsed time of the
     * Thinking / UsingTool status current. The clock keeps running while the user is asked to
     * approve a tool call ([PipelineState.AwaitingToolConfirmation]); the loop only ends when
     * the LLM step is over or the pipeline was cancelled. Callers cancel the job once the LLM
     * call returns.
     */
    private fun launchThinkingTimer(thinkingLabel: String, effortLabel: String): Job {
        val effortSuffix = if (effortLabel.isNotEmpty()) " ($effortLabel)" else ""
        return serviceScope.launch {
            var seconds = 0
            while (true) {
                delay(1000)
                seconds++
                // Use lastPipelineProcessingState when superseded (replay overwrites _pipelineState)
                val currentState = if (pipelineSuperseded) lastPipelineProcessingState else _pipelineState.value
                when (currentState) {
                    is PipelineState.Thinking -> emitProcessingState(
                        currentState.copy(
                            statusMessage = "Waiting for response...",
                            elapsedSeconds = seconds
                        ),
                        "$thinkingLabel$effortSuffix... ${seconds}s"
                    )

                    is PipelineState.UsingTool -> emitProcessingState(
                        currentState.copy(elapsedSeconds = seconds),
                        "${currentState.summary} (${seconds}s)"
                    )

                    is PipelineState.AwaitingToolConfirmation -> Unit // waiting on the user — keep counting

                    else -> break
                }
            }
        }
    }

    fun isPipelineActive(): Boolean = pipelineJob?.isActive == true

    /** State-based check: true when the pipeline is in any non-terminal state (includes playback). */
    fun hasActivePipeline(): Boolean {
        val state = _pipelineState.value
        return state !is PipelineState.Idle && state !is PipelineState.Complete
                && state !is PipelineState.InteractiveEnding
    }

    fun isReplaySuperseding(): Boolean = pipelineSuperseded && playbackJob?.isActive == true

    fun hasPendingPipelineResult(): Boolean = pendingPipelineResult != null

    fun consumePendingPipelineResult(): PipelineState.Complete? {
        val result = pendingPipelineResult
        pendingPipelineResult = null
        return result
    }

    private fun consumePendingPipelineError(): PipelineState.Error? {
        val error = pendingPipelineError
        pendingPipelineError = null
        return error
    }

    fun stopReplayOnly() {
        playbackJob?.cancel()
        synthesisJob?.cancel()
        pendingReadAloudCallback = null
        audioPlayer.stop()
        audioFocusManager.abandonFocus()
        deactivateMediaSession()
    }

    fun restorePipelineState() {
        pipelineSuperseded = false
        val pendingError = consumePendingPipelineError()
        if (pendingError != null) {
            isPipelineRunning = false
            _activeConversationId.value = null
            _pipelineState.value = pendingError
            updateNotification("Error: ${pendingError.message}")
            return
        }
        // If the pipeline finished while a replay was active, consume the pending result
        val pending = consumePendingPipelineResult()
        if (pending != null) {
            launchPipelinePlayback(pending)
        } else {
            val lastState = lastPipelineProcessingState
            if (lastState != null) {
                _pipelineState.value = lastState
            } else {
                _pipelineState.value = PipelineState.Idle
            }
        }
    }

    fun startPipeline(
        audioFile: File,
        conversationId: Long?
    ) {
        // Clean up any lingering early DB records from a previous cancelled pipeline
        val staleQaPairId = earlyQaPairId
        val staleConvId = earlyConversationId
        val staleWasNew = earlyConversationWasNew
        earlyConversationId = null
        earlyQaPairId = null
        earlyConversationWasNew = false
        _activeConversationId.value = null
        if (staleQaPairId != null) {
            serviceScope.launch(Dispatchers.IO) {
                try {
                    database.conversationDao().deleteQAPair(staleQaPairId)
                    if (staleWasNew && staleConvId != null) {
                        val remaining = database.conversationDao().getQAPairCountForConversation(staleConvId)
                        if (remaining == 0) {
                            database.conversationDao().deleteConversation(staleConvId)
                            MediaStorage(this@SlothSpeakService).deleteConversationMedia(staleConvId)
                        }
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "Failed to clean up stale early DB records", e)
                }
            }
        }

        cancelDelayedStop()
        pipelineSuperseded = false
        lastPipelineProcessingState = null
        pendingPipelineResult = null
        pendingPipelineError = null
        clearLiveTurnSnapshot()
        isPipelineRunning = true
        playbackJob?.cancel()
        synthesisJob?.cancel()
        synthesisJob = null
        pendingReadAloudCallback = null
        // Promote before any long network work starts: the pipeline is always launched from a
        // visible activity, so Android never rejects the foreground promotion (issue #24).
        ensurePipelineForeground()
        // Transition synchronously out of any stale terminal state (Complete/Error/Idle) before
        // launching pipelineJob so newly attached observers never consume the previous turn's state.
        emitProcessingState(PipelineState.Transcribing, "Transcribing question...")
        pipelineJob?.cancel()
        pipelineJob = serviceScope.launch {
            acquireWakeLock()
            try {
                runPipeline(audioFile, conversationId)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // Fallback: ensure any unhandled exception surfaces to the user
                val currentState = _pipelineState.value
                if (currentState !is PipelineState.Error) {
                    handleError(
                        e, FailedStep.LLM,
                        questionText = (currentState as? PipelineState.Thinking)?.questionText
                            ?: (currentState as? PipelineState.UsingTool)?.questionText
                            ?: (currentState as? PipelineState.AwaitingToolConfirmation)?.questionText
                            ?: (currentState as? PipelineState.ThinkingComplete)?.questionText
                            ?: (currentState as? PipelineState.GeneratingAudio)?.questionText
                            ?: (currentState as? PipelineState.Playing)?.questionText,
                        answerText = (currentState as? PipelineState.ThinkingComplete)?.answerText
                            ?: (currentState as? PipelineState.GeneratingAudio)?.answerText
                            ?: (currentState as? PipelineState.Playing)?.answerText,
                        responseId = (currentState as? PipelineState.ThinkingComplete)?.responseId
                            ?: (currentState as? PipelineState.GeneratingAudio)?.responseId
                            ?: (currentState as? PipelineState.Playing)?.responseId
                    )
                }
            } finally {
                releaseWakeLock()
            }
        }
    }

    /**
     * Public entry point for text-only questions (no audio recording needed).
     * Same bookkeeping as startPipeline but calls runPipelineFromText directly.
     *
     * @param autoSpeak when false the pipeline completes silently — TTS synthesis,
     *   playback, ping, and follow-up listening are skipped and the answer is
     *   only shown as text (the user can tap the speaker icon to hear it later).
     */
    fun startTextPipeline(
        questionText: String,
        conversationId: Long?,
        autoSpeak: Boolean = false
    ) {
        // Clean up any lingering early DB records from a previous cancelled pipeline
        val staleQaPairId = earlyQaPairId
        val staleConvId = earlyConversationId
        val staleWasNew = earlyConversationWasNew
        earlyConversationId = null
        earlyQaPairId = null
        earlyConversationWasNew = false
        _activeConversationId.value = null
        if (staleQaPairId != null) {
            serviceScope.launch(Dispatchers.IO) {
                try {
                    database.conversationDao().deleteQAPair(staleQaPairId)
                    if (staleWasNew && staleConvId != null) {
                        val remaining = database.conversationDao().getQAPairCountForConversation(staleConvId)
                        if (remaining == 0) {
                            database.conversationDao().deleteConversation(staleConvId)
                            MediaStorage(this@SlothSpeakService).deleteConversationMedia(staleConvId)
                        }
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "Failed to clean up stale early DB records", e)
                }
            }
        }

        cancelDelayedStop()
        pipelineSuperseded = false
        lastPipelineProcessingState = null
        pendingPipelineResult = null
        pendingPipelineError = null
        clearLiveTurnSnapshot()
        isPipelineRunning = true
        playbackJob?.cancel()
        synthesisJob?.cancel()
        synthesisJob = null
        pendingReadAloudCallback = null
        // Promote before any long network work starts: the pipeline is always launched from a
        // visible activity, so Android never rejects the foreground promotion (issue #24).
        ensurePipelineForeground()
        // Transition synchronously out of any stale terminal state (Complete/Error/Idle) before
        // launching pipelineJob so newly attached observers never consume the previous turn's state.
        emitProcessingState(PipelineState.Transcribed(questionText), "Sending request...")
        pipelineJob?.cancel()
        pipelineJob = serviceScope.launch {
            acquireWakeLock()
            try {
                runPipelineFromText(questionText, conversationId, autoSpeak)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val currentState = _pipelineState.value
                if (currentState !is PipelineState.Error) {
                    handleError(
                        e, FailedStep.LLM,
                        questionText = questionText
                    )
                }
            } finally {
                releaseWakeLock()
            }
        }
    }

    /**
     * Transcribe a recording with the active STT provider. The FUTO provider
     * runs locally through sherpa-onnx; everything else stays on the existing
     * OpenAI-compatible HTTP path.
     */
    private suspend fun transcribeAudio(audioFile: File): String {
        val config = apiKeyManager.getEffectiveSttConfig()
        if (!config.onDevice ||
            config.providerId != ApiKeyManager.STT_PROVIDER_FUTO
        ) {
            return transcriptionClient.transcribeAudio(audioFile)
        }

        val modelInstalled = withContext(Dispatchers.IO) {
            FutoSttModelManager(applicationContext).isInstalled()
        }
        if (!modelInstalled) {
            throw ApiException(
                "On-device STT model is not downloaded. Open Settings → " +
                    "Speech-to-Text → FUTO to download it.",
                0,
                false
            )
        }

        return FutoSttEngine.get(applicationContext)
            .transcribe(audioFile, apiKeyManager.getFutoSttLanguage())
    }

    /**
     * Voice pipeline: transcribe → early placeholder → [runTurn]. The turn itself (LLM,
     * persistence, progressive TTS/playback, follow-up listening) is shared with the text
     * and retry pipelines.
     */
    private suspend fun runPipeline(
        audioFile: File,
        existingConversationId: Long?
    ) {
        // Resolved once up front so the early placeholder row already carries the model
        // that will answer; empty when nothing is configured (the LLM turn then fails with
        // a hint to add a provider instead of silently doing nothing).
        val dbModel = llmProviderCatalog.getActiveProviderConfig()?.modelId.orEmpty()
        lastLlmModel = dbModel

        // Step 1: Transcribe
        emitProcessingState(PipelineState.Transcribing, "Transcribing question...")

        val questionText: String
        try {
            questionText = transcribeAudio(audioFile)
        } catch (e: Exception) {
            handleError(e, FailedStep.TRANSCRIPTION, audioFile = audioFile)
            return
        }

        emitProcessingState(PipelineState.Transcribed(questionText))

        saveEarlyPlaceholder(questionText, dbModel, existingConversationId)

        // Steps 2 + 3: LLM turn → persist → progressive TTS/playback
        runTurn(
            questionText = questionText,
            existingConversationId = existingConversationId,
            notification = "Sending request...",
            showResponseReceived = true
        )
    }

    /**
     * Early DB save: insert the conversation (when [existingConversationId] is null) and a
     * placeholder QAPair carrying [dbModel] so the question appears in history while the
     * model thinks. A failure is logged and the answer falls back to the late insert in
     * [saveAnswerText].
     */
    private suspend fun saveEarlyPlaceholder(
        questionText: String,
        dbModel: String,
        existingConversationId: Long?
    ) {
        try {
            val convId = existingConversationId ?: withContext(Dispatchers.IO) {
                database.conversationDao().insertConversation(Conversation())
            }
            val pairId = withContext(Dispatchers.IO) {
                database.conversationDao().insertQAPair(
                    QAPair(
                        conversationId = convId,
                        questionText = questionText,
                        answerText = "",
                        responseId = "",
                        model = dbModel
                    )
                )
            }
            earlyConversationId = convId
            earlyQaPairId = pairId
            earlyConversationWasNew = (existingConversationId == null)
            _activeConversationId.value = convId
        } catch (e: Exception) {
            Log.w(TAG, "Early DB save failed, will fall back to late save", e)
            earlyConversationId = null
            earlyQaPairId = null
            earlyConversationWasNew = false
        }
    }

    /**
     * T1 — persists the answer text before synthesis starts: updates the early
     * placeholder row (or inserts a full row when the early save failed), clears
     * the early tracking so a later cancel/stop keeps the row, kicks off the
     * background memory summary, and returns the turn with its resolved ids.
     */
    private suspend fun saveAnswerText(
        turn: SavedTurn,
        fallbackConversationId: Long?
    ): SavedTurn {
        var conversationId = turn.conversationId
        var qaPairId = turn.qaPairId
        try {
            if (conversationId != null && qaPairId != null) {
                // Update the early placeholder record with the answer (no audio yet).
                // Rich answer text is no longer produced by any provider: the column stays
                // so historical rows keep rendering their stored citations.
                withContext(Dispatchers.IO) {
                    database.conversationDao().updateQAPairResult(
                        qaPairId = qaPairId,
                        answerText = turn.answerText,
                        audioFilePaths = "",
                        responseId = turn.responseId,
                        model = turn.model,
                        reasoningEffort = turn.reasoningEffort,
                        llmResponseSeconds = turn.llmResponseSeconds,
                        answerTextRich = null,
                        reasoningText = turn.reasoningText,
                        toolCallsJson = turn.toolCallsJson,
                        timelineJson = turn.timelineJson
                    )
                }
            } else {
                // Fallback: the early save failed, do a full insert.
                val convId = fallbackConversationId ?: withContext(Dispatchers.IO) {
                    database.conversationDao().insertConversation(Conversation())
                }
                qaPairId = withContext(Dispatchers.IO) {
                    database.conversationDao().insertQAPair(
                        QAPair(
                            conversationId = convId,
                            questionText = turn.questionText,
                            answerText = turn.answerText,
                            audioFilePaths = "",
                            responseId = turn.responseId,
                            model = turn.model,
                            reasoningEffort = turn.reasoningEffort,
                            llmResponseSeconds = turn.llmResponseSeconds,
                            answerTextRich = null,
                            reasoningText = turn.reasoningText,
                            toolCallsJson = turn.toolCallsJson,
                            timelineJson = turn.timelineJson
                        )
                    )
                }
                conversationId = convId
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to save answer text to database", e)
        }

        // The answer text is now durable — stop/cancel keep the row.
        earlyConversationId = null
        earlyQaPairId = null
        earlyConversationWasNew = false
        _activeConversationId.value = conversationId

        // Background memory update: runs while the reply is being read aloud.
        launchConversationMemorySummary(conversationId)

        return SavedTurn(
            conversationId = conversationId,
            qaPairId = qaPairId,
            questionText = turn.questionText,
            answerText = turn.answerText,
            responseId = turn.responseId,
            model = turn.model,
            reasoningEffort = turn.reasoningEffort,
            llmResponseSeconds = turn.llmResponseSeconds,
            reasoningText = turn.reasoningText,
            toolCallsJson = turn.toolCallsJson,
            timelineJson = turn.timelineJson,
            readAloud = turn.readAloud
        )
    }

    /**
     * The progressive TTS producer. Synthesizes [turn]'s answer chunk by chunk,
     * handing each finished chunk to the run's [PlaybackQueue] so playback can
     * start after the first chunk, and persists the audio paths (T2) only when
     * every chunk succeeded. The session directory is deleted in this function's
     * `finally` (which runs after every producer child has ended) unless the run
     * committed — no in-flight Piper or HTTP write can resurrect the directory.
     */
    private suspend fun runProgressiveAudio(turn: SavedTurn) {
        if (!apiKeyManager.isTtsConfigured()) {
            finishWithoutAudio(turn)
            return
        }

        val sessionDir = File(filesDir, "audio/${System.currentTimeMillis()}")
        val run = ProgressiveTtsRun(turn, sessionDir, audioPlayer.newQueue())
        activeTtsRun = run
        try {
            val ttsProcessor = TtsProcessor(createTtsSynthesizer(), sessionDir)

            if (turn.readAloud) {
                // Read-aloud always owns playback from the first chunk on.
                launchReplayPlayback(
                    run = run,
                    questionText = turn.questionText,
                    answerText = turn.answerText,
                    queueProvider = { run.queue },
                    staticFiles = null
                )
            }

            ttsProcessor.processText(turn.answerText).collect { event ->
                when (event) {
                    is TtsEvent.Started -> {
                        run.totalChunks = event.totalChunks
                        run.queue.plan(event.totalChunks)
                        emitGenerating(run, readyChunks = 0)
                        attachConsumerIfPossible(run)
                    }
                    is TtsEvent.ChunkReady -> {
                        run.queue.submit(event.index, event.files)
                        emitGenerating(run, readyChunks = event.index + 1)
                        attachConsumerIfPossible(run)
                    }
                    is TtsEvent.Completed -> {
                        commitAudio(run, event.files)
                        run.completed = true
                        run.queue.close()
                        if (turn.readAloud) {
                            val callback = pendingReadAloudCallback
                            pendingReadAloudCallback = null
                            callback?.invoke(event.files)
                        } else if (!attachConsumerIfPossible(run) && !run.consumerActive) {
                            // A replay superseded the consumer — surface the result
                            // when that replay ends.
                            publishPendingResult(run)
                        }
                    }
                }
            }
        } catch (e: CancellationException) {
            run.queue.fail(e)
            throw e
        } catch (e: Exception) {
            run.failed = true
            run.failure = e
            run.queue.fail(e)
            if (!run.consumerActive) {
                raiseTtsError(run, e)
            }
        } finally {
            run.producerDone = true
            if (shouldProducerDeleteSessionDir(
                    completed = run.completed,
                    consumerActive = run.consumerActive
                )
            ) {
                withContext(Dispatchers.IO + NonCancellable) {
                    try {
                        if (run.sessionDir.exists()) {
                            run.sessionDir.deleteRecursively()
                        }
                    } catch (e: Exception) {
                        Log.w(TAG, "Failed to delete TTS session dir", e)
                    }
                }
            }
            if (activeTtsRun === run) {
                activeTtsRun = null
            }
        }
    }

    /**
     * Producer-side session-dir deletion: only when the run did NOT complete and
     * no playback consumer is still reading from it. A consumer draining ready
     * chunks after a mid-stream failure must not lose its files; when both sides
     * skip here, the consumer teardown deletes instead (see
     * [shouldConsumerDeleteSessionDir]) and `TtsSessionSweeper` is the backstop.
     */
    private suspend fun teardownRunConsumer(run: ProgressiveTtsRun) {
        if (shouldConsumerDeleteSessionDir(
                producerDone = run.producerDone,
                completed = run.completed,
                committed = run.committed
            )
        ) {
            withContext(Dispatchers.IO + NonCancellable) {
                try {
                    if (run.sessionDir.exists()) {
                        run.sessionDir.deleteRecursively()
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "Failed to clean up TTS session dir", e)
                }
            }
        }
        run.consumerActive = false
    }

    /** Emits the GeneratingAudio status for a progressive run. */
    private fun emitGenerating(run: ProgressiveTtsRun, readyChunks: Int) {
        val turn = run.turn
        val state = PipelineState.GeneratingAudio(
            questionText = turn.questionText,
            answerText = turn.answerText,
            responseId = turn.responseId,
            completedChunks = readyChunks,
            totalChunks = run.totalChunks,
            statusMessage = "$readyChunks of ${run.totalChunks} chunks ready",
            fromReadAloud = turn.readAloud
        )
        if (turn.readAloud) {
            // Read-aloud states bypass pipeline supersession (it owns the UI now).
            _pipelineState.value = state
            updateNotification("Audio $readyChunks/${run.totalChunks}: generating...")
        } else {
            emitProcessingState(
                state,
                "Audio $readyChunks/${run.totalChunks}: generating..."
            )
        }
    }

    /** T2 — persists audio file paths once every chunk succeeded. */
    private suspend fun commitAudio(run: ProgressiveTtsRun, files: List<File>) {
        val qaPairId = run.turn.qaPairId ?: return
        try {
            withContext(Dispatchers.IO) {
                database.conversationDao().updateAudioFilePaths(
                    qaPairId,
                    files.joinToString(",") { it.absolutePath }
                )
            }
            run.committed = true
        } catch (e: Exception) {
            Log.w(TAG, "Failed to persist audio paths for pair #$qaPairId", e)
        }
    }

    /** Stores [run]'s result for the pending-result path (a replay owns playback). */
    private fun publishPendingResult(run: ProgressiveTtsRun) {
        val turn = run.turn
        pendingPipelineResult = PipelineState.Complete(
            questionText = turn.questionText,
            answerText = turn.answerText,
            responseId = turn.responseId,
            conversationId = turn.conversationId ?: -1L,
            audioFiles = run.queue.files,
            model = turn.model,
            reasoningEffort = turn.reasoningEffort,
            llmResponseSeconds = turn.llmResponseSeconds,
            reasoningText = turn.reasoningText,
            qaPairId = turn.qaPairId,
            toolCallsJson = turn.toolCallsJson,
            timelineJson = turn.timelineJson
        )
        isPipelineRunning = false
    }

    /** Surfaces a producer failure once, with the saved turn ids. */
    private fun raiseTtsError(run: ProgressiveTtsRun, e: Throwable) {
        if (run.errorRaised || e is CancellationException) return
        run.errorRaised = true
        val turn = run.turn
        val exception = e as? Exception ?: ApiException(e.message ?: "Text-to-speech failed", 0, false)
        handleError(
            exception,
            FailedStep.TTS,
            questionText = turn.questionText,
            answerText = turn.answerText,
            responseId = turn.responseId,
            conversationId = turn.conversationId,
            qaPairId = turn.qaPairId,
            model = turn.model,
            fromReadAloud = turn.readAloud
        )
    }

    /** TTS is not configured: pipeline runs complete without audio; read-aloud errors. */
    private fun finishWithoutAudio(turn: SavedTurn) {
        if (turn.readAloud) {
            raiseTtsError(
                ProgressiveTtsRun(turn, File(filesDir, "audio/none"), audioPlayer.newQueue()),
                ApiException("Text-to-Speech is not configured. Set it up in Settings first.", 0, false)
            )
            return
        }
        val complete = PipelineState.Complete(
            questionText = turn.questionText,
            answerText = turn.answerText,
            responseId = turn.responseId,
            conversationId = turn.conversationId ?: -1L,
            audioFiles = emptyList(),
            model = turn.model,
            reasoningEffort = turn.reasoningEffort,
            llmResponseSeconds = turn.llmResponseSeconds,
            reasoningText = turn.reasoningText,
            qaPairId = turn.qaPairId,
            toolCallsJson = turn.toolCallsJson,
            timelineJson = turn.timelineJson
        )
        if (pipelineSuperseded || playbackJob?.isActive == true) {
            pendingPipelineResult = complete
            isPipelineRunning = false
            return
        }
        Log.i(TAG, "No TTS configured — skipping synthesis, conversation saved to history")
        isPipelineRunning = false
        _activeConversationId.value = null
        _pipelineState.value = complete
        updateNotification("Answer ready")
        scheduleStopSelfWithWakeWordGuard()
    }

    /** Truth table for attaching the pipeline playback consumer (see tests). */
    private fun shouldAttachConsumer(run: ProgressiveTtsRun): Boolean =
        Companion.shouldAttachConsumer(
            readAloud = run.turn.readAloud,
            superseded = pipelineSuperseded,
            playbackActive = playbackJob?.isActive == true,
            consumerActive = run.consumerActive
        )

    /** Attaches the pipeline playback consumer if the run may own playback now. */
    private fun attachConsumerIfPossible(run: ProgressiveTtsRun): Boolean {
        if (!shouldAttachConsumer(run)) return false
        launchPipelinePlayback(run, run.resumePositionMs)
        return true
    }

    /**
     * Detaches the pipeline playback consumer because a replay / read-aloud takes
     * over the audio player. Remembers the resume position; a committed run
     * publishes its pending result (surfaced when the replay ends), a failed run
     * raises its error now.
     */
    private fun detachPipelineConsumer() {
        val run = activeTtsRun ?: return
        if (run.consumerActive) {
            run.resumePositionMs = audioPlayer.positionMs()
            run.consumerActive = false
        }
        if (run.committed) {
            publishPendingResult(run)
        } else if (run.failed && !run.errorRaised) {
            raiseTtsError(run, run.failure ?: return)
        }
    }

    /**
     * Kicks off background summarisation for [conversationId] with the active provider
     * when the user has not disabled auto-summarising, and returns quietly when no
     * conversation id is known yet or nothing is configured. Runs independently on
     * [serviceScope]/IO while the answer is read aloud, so it never delays display, TTS
     * or playback. Every failure is logged and swallowed: memory must never push the
     * pipeline into an error state.
     */
    private fun launchConversationMemorySummary(conversationId: Long?) {
        if (conversationId == null || conversationId <= 0L) return
        if (!memoryConfigManager.isAutoSummarizeEnabled()) return
        val provider = llmProviderCatalog.getActiveProviderConfig() ?: return
        serviceScope.launch(Dispatchers.IO) {
            try {
                val pairs = database.conversationDao().getQAPairsForConversationOnce(conversationId)
                if (pairs.none { it.answerText.isNotBlank() }) return@launch
                val memoryDao = database.conversationMemoryDao()
                val existing = memoryDao.getMemory(conversationId)
                val summary = conversationSummarizer.summarize(provider, pairs, existing)
                    ?: return@launch
                val now = System.currentTimeMillis()
                memoryDao.upsert(
                    ConversationMemory(
                        conversationId = conversationId,
                        summary = summary.summary,
                        keywords = summary.keywords,
                        model = provider.modelId,
                        createdAt = existing?.createdAt ?: now,
                        updatedAt = now
                    )
                )
                Log.d(TAG, "Updated conversation memory for #$conversationId")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Conversation memory update failed for #$conversationId", e)
            }
        }
    }

    /**
     * Attaches the pipeline playback consumer to [run]'s queue. The consumer
     * waits for chunk 0 (the ping overlaps that synthesis), shows the Playing
     * state with live generating/buffering progress, plays through
     * [AudioPlayer], and only then either starts interactive follow-up listening
     * (after every chunk is generated AND played) or completes the turn.
     */
    private fun launchPipelinePlayback(run: ProgressiveTtsRun, resumePositionMs: Long) {
        if (pipelineSuperseded || playbackJob?.isActive == true) {
            // A partially ready queue would publish an incomplete file list —
            // let the Completed event publish the full list instead.
            if (!run.queue.isOpen) {
                publishPendingResult(run)
            }
            return
        }

        // Marked only once the consumer is really launched (every caller — the
        // Completed event and the replay tail's re-attach alike), so the guard
        // above never leaves the flag set without a consumer to clear it. The
        // job's `finally` (teardownRunConsumer) is what resets it.
        run.consumerActive = true

        // Acquire before launching so it overlaps with the pipeline wake lock (no gap)
        acquirePlaybackWakeLock()
        playbackJob = serviceScope.launch {
            try {
                runPipelinePlayback(run.queue, run.turn, resumePositionMs, run)
            } finally {
                teardownRunConsumer(run)
                releasePlaybackWakeLock()
            }
        }
    }

    /**
     * Static playback of an already committed result (pending result surfaced
     * after a replay, restore path): builds a fully-ready queue and plays it
     * through the same pipeline consumer tail.
     */
    private fun launchPipelinePlayback(complete: PipelineState.Complete) {
        if (pipelineSuperseded || playbackJob?.isActive == true) {
            pendingPipelineResult = complete
            return
        }
        val turn = SavedTurn(
            conversationId = complete.conversationId.takeIf { it >= 0 },
            qaPairId = complete.qaPairId,
            questionText = complete.questionText,
            answerText = complete.answerText,
            responseId = complete.responseId,
            model = complete.model,
            reasoningEffort = complete.reasoningEffort,
            llmResponseSeconds = complete.llmResponseSeconds,
            reasoningText = complete.reasoningText,
            toolCallsJson = complete.toolCallsJson,
            timelineJson = complete.timelineJson,
            readAloud = false
        )
        acquirePlaybackWakeLock()
        playbackJob = serviceScope.launch {
            try {
                val queue = audioPlayer.staticQueue(complete.audioFiles)
                runPipelinePlayback(queue, turn, resumePositionMs = 0L, run = null)
            } finally {
                releasePlaybackWakeLock()
            }
        }
    }

    private suspend fun runPipelinePlayback(
        queue: PlaybackQueue,
        turn: SavedTurn,
        resumePositionMs: Long,
        run: ProgressiveTtsRun?
    ) {
        val questionText = turn.questionText
        val answerText = turn.answerText
        val responseId = turn.responseId
        val conversationId = turn.conversationId ?: -1L

        fun completeState(audioFiles: List<File>) = PipelineState.Complete(
            questionText = questionText,
            answerText = answerText,
            responseId = responseId,
            conversationId = conversationId,
            audioFiles = audioFiles,
            model = turn.model,
            reasoningEffort = turn.reasoningEffort,
            llmResponseSeconds = turn.llmResponseSeconds,
            reasoningText = turn.reasoningText,
            qaPairId = turn.qaPairId,
            toolCallsJson = turn.toolCallsJson,
            timelineJson = turn.timelineJson
        )

        fun raiseFailure(e: Throwable) {
            if (run != null) {
                raiseTtsError(run, e)
            } else if (e !is CancellationException) {
                handleError(
                    e as? Exception ?: ApiException(e.message ?: "Playback failed", 0, false),
                    FailedStep.TTS,
                    questionText = questionText,
                    answerText = answerText,
                    responseId = responseId,
                    conversationId = turn.conversationId,
                    qaPairId = turn.qaPairId,
                    model = turn.model
                )
            }
        }

        // Skip playback if a phone call is active — the conversation is already
        // saved to history so the user won't lose anything.
        if (audioFocusManager.isPhoneCallActive()) {
            Log.i(TAG, "Phone call active — skipping playback, conversation saved to history")
            isPipelineRunning = false
            _activeConversationId.value = null
            // Wait for the producer to finish so Complete carries the full file
            // list instead of whatever happened to be ready right now.
            while (queue.isOpen) {
                when (queue.awaitTrack(queue.snapshot.value.tracks.size)) {
                    is PlaybackQueue.Awaited.Failed -> {
                        queue.snapshot.value.failure?.let { raiseFailure(it) }
                        return
                    }
                    else -> Unit // next chunk arrived or the queue closed
                }
            }
            _pipelineState.value = completeState(queue.files)
            updateNotification("Answer ready (skipped during call)")
            delay(1000)
            stopSelfWithWakeWordGuard()
            return
        }

        // Muted mode: skip playback, ping, and follow-up — wait for every chunk,
        // then go straight to Complete.
        if (isMuted) {
            Log.i(TAG, "Muted — skipping playback, conversation saved to history")
            isPipelineRunning = false
            _activeConversationId.value = null
            isMuted = false
            while (queue.isOpen) {
                when (queue.awaitTrack(queue.snapshot.value.tracks.size)) {
                    is PlaybackQueue.Awaited.Failed -> {
                        val failure = queue.snapshot.value.failure
                        if (failure != null) raiseFailure(failure)
                        return
                    }
                    else -> Unit // next chunk arrived or the queue closed
                }
            }
            _pipelineState.value = completeState(queue.files)
            updateNotification("Answer ready (muted)")
            delay(1000)
            stopSelfWithWakeWordGuard()
            return
        }

        // The ping overlaps chunk-0 synthesis.
        val pingJob = serviceScope.launch { playPingAndPause() }

        // Wait for the first chunk before touching focus/media session.
        when (queue.awaitTrack(0)) {
            is PlaybackQueue.Awaited.Failed -> {
                pingJob.cancel()
                queue.snapshot.value.failure?.let { raiseFailure(it) }
                return
            }
            PlaybackQueue.Awaited.End -> {
                pingJob.cancel()
                isPipelineRunning = false
                _activeConversationId.value = null
                _pipelineState.value = completeState(queue.files)
                updateNotification("Answer ready")
                delay(1000)
                stopSelfWithWakeWordGuard()
                return
            }
            else -> Unit
        }
        pingJob.join()

        val focusGranted = audioFocusManager.requestPlaybackFocus()
        if (!focusGranted) {
            Log.w(TAG, "Audio focus not granted, proceeding anyway")
        }

        audioPlayer.setPlaybackSpeed(apiKeyManager.getPlaybackSpeed())

        // Pipeline processing is done — clear indicator before playback starts
        isPipelineRunning = false

        _pipelineState.value = PipelineState.Playing(
            questionText = questionText,
            answerText = answerText,
            responseId = responseId,
            conversationId = conversationId,
            currentChunk = 1,
            totalChunks = queue.snapshot.value.plannedChunks,
            audioFiles = emptyList(),
            reasoningText = turn.reasoningText,
            qaPairId = turn.qaPairId
        )
        updateNotification("Playing answer...")
        activateMediaSession()

        val playbackMonitorJob = serviceScope.launch {
            audioPlayer.state.collect { playState ->
                if (playState.isPlaying || playState.isPaused || playState.isBuffering || playState.isGenerating) {
                    val closed = queue.snapshot.value.status == PlaybackQueue.Status.CLOSED
                    _pipelineState.value = PipelineState.Playing(
                        questionText = questionText,
                        answerText = answerText,
                        responseId = responseId,
                        conversationId = conversationId,
                        currentChunk = playState.readyChunks.coerceAtLeast(1),
                        totalChunks = playState.totalChunks,
                        audioFiles = if (closed) queue.files else emptyList(),
                        isPaused = playState.isPaused,
                        reasoningText = turn.reasoningText,
                        isGenerating = playState.isGenerating,
                        isBuffering = playState.isBuffering,
                        readyChunks = playState.readyChunks,
                        qaPairId = turn.qaPairId
                    )
                }
            }
        }

        try {
            when (val outcome = audioPlayer.play(queue, resumePositionMs)) {
                is AudioPlayer.PlaybackOutcome.Completed -> {
                    playbackMonitorJob.cancel()
                    deactivateMediaSession()

                    // Pipeline playback complete — clear active indicator
                    _activeConversationId.value = null

                    // Interactive follow-up only starts after every chunk is
                    // generated AND played (the queue is closed and drained here).
                    val interactiveEnabled = apiKeyManager.getInteractiveVoiceEnabled()
                    // Interactive voice needs the UI/mic: never start follow-up listening from the
                    // background — finish normally so the completion notification is posted.
                    if (interactiveEnabled && appInForeground) {
                        // Keep audio focus held through the follow-up prompt and listening
                        launchFollowUpListening(conversationId)
                    } else {
                        audioFocusManager.abandonFocus()
                        _pipelineState.value = completeState(queue.files)
                        updateNotification("Answer complete")
                        delay(1000)
                        stopSelfWithWakeWordGuard()
                    }
                }
                is AudioPlayer.PlaybackOutcome.Failed -> {
                    playbackMonitorJob.cancel()
                    deactivateMediaSession()
                    audioFocusManager.abandonFocus()
                    raiseFailure(outcome.error)
                }
                is AudioPlayer.PlaybackOutcome.Stopped -> {
                    playbackMonitorJob.cancel()
                    // No state change: a stop/supersede owns the outcome now.
                }
            }
        } catch (e: CancellationException) {
            playbackMonitorJob.cancel()
            throw e
        } catch (e: Exception) {
            playbackMonitorJob.cancel()
            audioFocusManager.abandonFocus()
            deactivateMediaSession()
            // Playback I/O error: cancel the producer (no commit, dir deleted).
            if (run != null) {
                if (turn.readAloud) synthesisJob?.cancel() else pipelineJob?.cancel()
            }
            handleError(
                e, FailedStep.PLAYBACK,
                questionText = questionText,
                answerText = answerText,
                responseId = responseId,
                conversationId = turn.conversationId,
                qaPairId = turn.qaPairId,
                model = turn.model
            )
        }
    }

    /**
     * The replay / read-aloud playback consumer. Waits for track 0, emits
     * `Playing(isReplay = true, …)` — every read-aloud Playing state keeps
     * `isReplay = true` so the ViewModel never rebuilds the conversation — plays
     * the queue, and then consumes a pending pipeline result or error, restores a
     * still-synthesizing pipeline run (P1 un-supersede), or goes idle.
     */
    private fun launchReplayPlayback(
        run: ProgressiveTtsRun?,
        questionText: String,
        answerText: String,
        queueProvider: suspend () -> PlaybackQueue,
        staticFiles: List<File>?,
        resumePositionMs: Long = 0L
    ) {
        // Acquire wake lock before launching so playback works with screen off
        acquirePlaybackWakeLock()
        playbackJob = serviceScope.launch {
            try {
                val queue = queueProvider()
                val playbackMonitorJob = serviceScope.launch {
                    audioPlayer.state.collect { playState ->
                        if (playState.isPlaying || playState.isPaused || playState.isBuffering || playState.isGenerating) {
                            val closed = queue.snapshot.value.status == PlaybackQueue.Status.CLOSED
                            _pipelineState.value = PipelineState.Playing(
                                questionText = questionText,
                                answerText = answerText,
                                responseId = "",
                                conversationId = -1L,
                                currentChunk = playState.readyChunks.coerceAtLeast(1),
                                totalChunks = playState.totalChunks,
                                audioFiles = staticFiles ?: if (closed) queue.files else emptyList(),
                                isPaused = playState.isPaused,
                                isReplay = true,
                                isGenerating = playState.isGenerating,
                                isBuffering = playState.isBuffering,
                                readyChunks = playState.readyChunks,
                                qaPairId = run?.turn?.qaPairId
                            )
                        }
                    }
                }

                // Wait for the first track so a read-aloud starts as soon as
                // chunk 0 lands instead of waiting for the whole answer.
                when (queue.awaitTrack(0)) {
                    is PlaybackQueue.Awaited.Failed -> {
                        playbackMonitorJob.cancel()
                        if (run != null) {
                            queue.snapshot.value.failure?.let { raiseTtsError(run, it) }
                        }
                        return@launch
                    }
                    PlaybackQueue.Awaited.End -> {
                        playbackMonitorJob.cancel()
                        _pipelineState.value = PipelineState.Idle
                        stopSelfWithWakeWordGuard()
                        return@launch
                    }
                    else -> Unit
                }

                val focusGranted = audioFocusManager.requestPlaybackFocus()
                if (!focusGranted) {
                    Log.w(TAG, "Audio focus not granted for replay, proceeding anyway")
                }
                activateMediaSession()

                _pipelineState.value = PipelineState.Playing(
                    questionText = questionText,
                    answerText = answerText,
                    responseId = "",
                    conversationId = -1L,
                    currentChunk = 1,
                    totalChunks = queue.snapshot.value.plannedChunks.coerceAtLeast(staticFiles?.size ?: 0),
                    audioFiles = staticFiles ?: emptyList(),
                    isReplay = true,
                    qaPairId = run?.turn?.qaPairId
                )
                updateNotification("Playing answer...")

                try {
                    when (val outcome = audioPlayer.play(queue, resumePositionMs)) {
                        is AudioPlayer.PlaybackOutcome.Failed -> {
                            if (run != null) {
                                raiseTtsError(run, outcome.error)
                            }
                            // Static replays swallow per-file errors (old behaviour).
                        }
                        else -> Unit
                    }
                } catch (e: CancellationException) {
                    playbackMonitorJob.cancel()
                    throw e
                } catch (_: Exception) {
                    // Static replay I/O errors were ignored before; keep that.
                }

                playbackMonitorJob.cancel()
                audioFocusManager.abandonFocus()
                deactivateMediaSession()

                // This consumer job is ending — clear the handle so a re-launch
                // (pending result / pending pipeline run) below isn't parked by
                // the still-active-job guard.
                playbackJob = null

                when (
                    resolveReplayTailAction(
                        hasPendingResult = pendingPipelineResult != null,
                        hasPendingError = pendingPipelineError != null,
                        pendingRunExists = activeTtsRun != null,
                        pendingRunReadAloud = activeTtsRun?.turn?.readAloud ?: false,
                        pendingRunFailed = activeTtsRun?.failed ?: false,
                        pendingRunQueueOpen = activeTtsRun?.queue?.isOpen ?: false,
                        pendingRunConsumerActive = activeTtsRun?.consumerActive ?: false
                    )
                ) {
                    ReplayTailAction.PLAY_PENDING_RESULT -> {
                        pipelineSuperseded = false
                        launchPipelinePlayback(consumePendingPipelineResult()!!)
                    }
                    ReplayTailAction.SURFACE_PENDING_ERROR -> {
                        pipelineSuperseded = false
                        isPipelineRunning = false
                        _activeConversationId.value = null
                        val pendingError = consumePendingPipelineError()!!
                        _pipelineState.value = pendingError
                        updateNotification("Error: ${pendingError.message}")
                    }
                    ReplayTailAction.REATTACH_PIPELINE_RUN -> {
                        // P1: a pipeline run is still synthesizing behind this
                        // replay — un-supersede and re-attach its consumer so the
                        // turn never gets stuck in "Generating audio (n/n)".
                        // launchPipelinePlayback marks the run's consumer active
                        // (so a later failure/error raised by the producer waits
                        // for it instead of deleting the session dir from under it).
                        pipelineSuperseded = false
                        val pendingRun = activeTtsRun!!
                        launchPipelinePlayback(pendingRun, pendingRun.resumePositionMs)
                    }
                    ReplayTailAction.GO_IDLE -> {
                        _pipelineState.value = PipelineState.Idle
                        stopSelfWithWakeWordGuard()
                    }
                }
            } finally {
                if (run != null) {
                    teardownRunConsumer(run)
                }
                releasePlaybackWakeLock()
            }
        }
    }

    private suspend fun playPingAndPause() {
        if (!apiKeyManager.getPingBeforeReading()) return
        try {
            withContext(Dispatchers.Main) {
                val mediaPlayer = MediaPlayer.create(
                    applicationContext,
                    com.slothspeak.R.raw.notify
                )
                mediaPlayer?.let { player ->
                    player.setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                            .build()
                    )
                    player.setOnCompletionListener { it.release() }
                    player.start()
                }
            }
        } catch (e: Exception) {
            android.util.Log.w("SlothSpeakService", "Failed to play ping sound", e)
        }
        delay(3000)
    }

    private fun playPingSound() {
        if (!apiKeyManager.getPingBeforeReading()) return
        if (!apiKeyManager.getInteractiveVoiceEnabled()) return
        try {
            val mediaPlayer = MediaPlayer.create(
                applicationContext,
                com.slothspeak.R.raw.notify
            )
            mediaPlayer?.let { player ->
                player.setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                player.setOnCompletionListener { it.release() }
                player.start()
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed to play ping sound", e)
        }
    }

    private fun handleError(
        e: Exception,
        step: FailedStep,
        audioFile: File? = null,
        questionText: String? = null,
        answerText: String? = null,
        responseId: String? = null,
        conversationId: Long? = earlyConversationId,
        qaPairId: Long? = earlyQaPairId,
        model: String? = lastLlmModel,
        fromReadAloud: Boolean = false
    ) {
        if (e is CancellationException) {
            return
        }
        val isRetryable = e is ApiException && e.isRetryable
        val message = e.message ?: "An unexpected error occurred"
        val errorState = PipelineState.Error(
            message = message,
            failedStep = step,
            audioFile = audioFile,
            questionText = questionText,
            answerText = answerText,
            responseId = responseId,
            isRetryable = isRetryable || step != FailedStep.TRANSCRIPTION,
            conversationId = conversationId,
            qaPairId = qaPairId,
            model = model,
            fromReadAloud = fromReadAloud
        )
        if (pipelineSuperseded && !fromReadAloud) {
            // Read-aloud currently owns the UI/notification; defer background error until dismiss/restore.
            pendingPipelineError = errorState
            return
        }
        if (!fromReadAloud) {
            isPipelineRunning = false
            // Don't delete early records (user might retry), but clear active indicator
            _activeConversationId.value = null
        }
        _pipelineState.value = errorState
        updateNotification("Error: $message")
    }

    fun retryFromError() {
        val currentState = _pipelineState.value
        if (currentState !is PipelineState.Error) return

        when (currentState.failedStep) {
            FailedStep.TRANSCRIPTION -> {
                currentState.audioFile?.let { file ->
                    startPipeline(file, null)
                }
            }
            FailedStep.LLM -> {
                // Re-run the turn for the same question: the early placeholder row and
                // conversation of the failed attempt are still in place, so [runTurn]
                // persists the new answer exactly where the first one would have landed.
                currentState.questionText?.let { question ->
                    cancelDelayedStop()
                    pipelineSuperseded = false
                    isPipelineRunning = true
                    playbackJob?.cancel()
                    ensurePipelineForeground()
                    pipelineJob = serviceScope.launch {
                        acquireWakeLock()
                        try {
                            // Resolved once so the model recorded for this turn is the one that answers.
                            lastLlmModel = llmProviderCatalog.getActiveProviderConfig()?.modelId.orEmpty()

                            runTurn(
                                questionText = question,
                                existingConversationId = currentState.conversationId,
                                notification = "Retrying: Sending request..."
                            )
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            handleError(e, FailedStep.LLM, questionText = question)
                        } finally {
                            releaseWakeLock()
                        }
                    }
                }
            }
            FailedStep.TTS, FailedStep.PLAYBACK -> {
                if (resolveTtsRetryTarget(currentState, earlyQaPairId != null) == TtsRetryTarget.READ_ALOUD) {
                    val question = currentState.questionText ?: return
                    val answer = currentState.answerText ?: return
                    synthesizeAndPlayReply(
                        qaPairId = currentState.qaPairId,
                        questionText = question,
                        answerText = answer,
                        responseId = currentState.responseId,
                        model = currentState.model,
                        onAudioReady = pendingReadAloudCallback
                    )
                    return
                }
                val question = currentState.questionText ?: return
                val answer = currentState.answerText ?: return
                val respId = currentState.responseId ?: return
                lastLlmModel = currentState.model ?: lastLlmModel
                cancelDelayedStop()
                pipelineSuperseded = false
                isPipelineRunning = true
                pipelineJob?.cancel()
                playbackJob?.cancel()
                synthesisJob?.cancel()
                pipelineJob = serviceScope.launch {
                    acquireWakeLock()
                    try {
                        continuePipelineFromTts(
                            questionText = question,
                            answerText = answer,
                            responseId = respId,
                            reasoningEffort = lastReasoningEffort,
                            llmResponseSeconds = lastLlmResponseSeconds,
                            toolCallsJson = lastToolCallsJson,
                            timelineJson = lastTimelineJson,
                            savedConversationId = currentState.conversationId,
                            savedQaPairId = currentState.qaPairId,
                            savedModel = currentState.model
                        )
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        handleError(
                            e, FailedStep.TTS,
                            questionText = question,
                            answerText = answer,
                            responseId = respId,
                            conversationId = currentState.conversationId,
                            qaPairId = currentState.qaPairId,
                            model = currentState.model
                        )
                    } finally {
                        releaseWakeLock()
                    }
                }
            }
        }
    }

    /**
     * TTS/playback retry: persists the already-produced answer on the SAME row (T1) and
     * resumes progressive synthesis + playback. Never re-runs the LLM — that is
     * [runTurn]'s job — so the reply is read aloud exactly as it was first answered.
     */
    private suspend fun continuePipelineFromTts(
        questionText: String,
        answerText: String,
        responseId: String,
        reasoningEffort: String? = null,
        llmResponseSeconds: Int = 0,
        toolCallsJson: String? = null,
        timelineJson: String? = null,
        savedConversationId: Long? = null,
        savedQaPairId: Long? = null,
        savedModel: String? = null
    ) {
        val dbModel = savedModel
            ?: lastLlmModel
            ?: llmProviderCatalog.getActiveProviderConfig()?.modelId.orEmpty()

        // T1: persist the (possibly re-produced) answer on the SAME row — a retry
        // must never insert a new conversation or QAPair. The saved ids from the
        // Error state win; the early ids only exist before T1, where a failure is
        // retried through [runTurn] instead.
        val turn = saveAnswerText(
            SavedTurn(
                conversationId = savedConversationId ?: earlyConversationId,
                qaPairId = savedQaPairId ?: earlyQaPairId,
                questionText = questionText,
                answerText = answerText,
                responseId = responseId,
                model = dbModel,
                reasoningEffort = reasoningEffort,
                llmResponseSeconds = llmResponseSeconds,
                reasoningText = lastReasoningText,
                toolCallsJson = toolCallsJson,
                timelineJson = timelineJson,
                readAloud = false
            ),
            fallbackConversationId = null
        )

        // TTS (progressive) + playback.
        runProgressiveAudio(turn)
    }

    private fun launchFollowUpListening(conversationId: Long) {
        followUpJob?.cancel()
        followUpJob = serviceScope.launch {
            try {
                // Emit state: prompt playing
                _pipelineState.value = PipelineState.ListeningForFollowUp(
                    conversationId = conversationId,
                    isPromptPlaying = true,
                    isListening = false
                )
                updateNotification("Do you have a follow-up?")

                // Play the follow-up prompt audio
                playFollowUpPrompt()

                // Small pause after prompt
                delay(300)

                // Enable Bluetooth mic routing for follow-up listening
                val btRouted = bluetoothRouter.startBluetoothRecordingRoute()
                val btDevice = if (btRouted) bluetoothRouter.findBluetoothInputDevice() else null
                val useBtSource = btRouted && android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.S

                // Now start listening with VAD
                _pipelineState.value = PipelineState.ListeningForFollowUp(
                    conversationId = conversationId,
                    isPromptPlaying = false,
                    isListening = true
                )
                updateNotification("Listening for follow-up...")

                val recorder = VadAudioRecorder(
                    context = applicationContext,
                    silenceAfterSpeechMs = apiKeyManager.getSilenceTimeoutMs(),
                    noSpeechTimeoutMs = 8000
                )
                vadRecorder = recorder

                val audioFile = recorder.startRecording(
                    serviceScope,
                    preferredDevice = btDevice,
                    useBluetoothAudioSource = useBtSource
                ) ?: run {
                    Log.e(TAG, "Failed to start VAD recorder for follow-up")
                    endInteractiveConversation(conversationId)
                    return@launch
                }

                // Monitor VAD state: update UI on speech detection, then wait for terminal state
                val monitorJob = serviceScope.launch {
                    recorder.state.collect { vadState ->
                        val currentPipelineState = _pipelineState.value
                        if (currentPipelineState is PipelineState.ListeningForFollowUp && vadState.isSpeechDetected) {
                            _pipelineState.value = currentPipelineState.copy(isSpeechDetected = true)
                        }
                    }
                }

                // Wait for a terminal VAD state
                val finalState = recorder.state.first { vadState ->
                    vadState.noSpeechDetected || vadState.speechEndedByVad ||
                            (!vadState.isRecording && vadState.durationMs > 0)
                }
                monitorJob.cancel()
                recorder.release()
                vadRecorder = null

                when {
                    finalState.noSpeechDetected -> {
                        Log.d(TAG, "No speech detected during follow-up, ending conversation")
                        bluetoothRouter.stopBluetoothRecordingRoute()
                        endInteractiveConversation(conversationId)
                    }
                    finalState.speechEndedByVad -> {
                        Log.d(TAG, "Follow-up speech ended by VAD")
                        bluetoothRouter.stopBluetoothRecordingRoute()
                        playPingSound()
                        delay(2000) // Let ping finish before releasing focus
                        // Release focus so other apps (e.g. Spotify) resume during transcription/LLM/TTS
                        audioFocusManager.abandonFocus()
                        handleFollowUpAudio(audioFile, conversationId)
                    }
                    else -> {
                        // Recording stopped for another reason
                        Log.d(TAG, "Follow-up recording stopped unexpectedly")
                        bluetoothRouter.stopBluetoothRecordingRoute()
                    }
                }
            } catch (e: CancellationException) {
                vadRecorder?.release()
                vadRecorder = null
                bluetoothRouter.stopBluetoothRecordingRoute()
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Error in follow-up listening", e)
                vadRecorder?.release()
                vadRecorder = null
                bluetoothRouter.stopBluetoothRecordingRoute()
                endInteractiveConversation(conversationId)
            }
        }
    }

    private suspend fun playFollowUpPrompt() {
        try {
            // Generate or use cached follow-up prompt audio using TTS
            val ttsConfig = apiKeyManager.getEffectiveTtsConfig()
            val voice = ttsConfig.voice
            val promptText = apiKeyManager.getFollowUpPrompt()
            val textHash = promptText.hashCode()
            val providerSuffix = ttsConfig.provider
            val promptFile = File(filesDir, "follow_up_prompt_${providerSuffix}_${voice}_${textHash}.mp3")

            if (!promptFile.exists() || promptFile.length() == 0L) {
                // Clean up old cached follow-up prompt files
                filesDir.listFiles()?.filter {
                    it.name.startsWith("follow_up_prompt_") && it.name != promptFile.name
                }?.forEach { it.delete() }

                // Generate the prompt audio
                Log.d(TAG, "Generating follow-up prompt audio for provider=$providerSuffix, text: \"$promptText\"")
                try {
                    val synthesizer = createTtsSynthesizer()
                    synthesizer.synthesize(
                        text = promptText,
                        outputFile = promptFile
                    )
                } catch (e: Exception) {
                    Log.w(TAG, "Failed to generate follow-up prompt, skipping", e)
                    return
                }
            }

            // Play the cached file
            withContext(Dispatchers.Main) {
                val mediaPlayer = MediaPlayer()
                mediaPlayer.setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                mediaPlayer.setDataSource(promptFile.absolutePath)
                mediaPlayer.prepare()
                mediaPlayer.playbackParams = PlaybackParams().setSpeed(apiKeyManager.getPlaybackSpeed())

                val completionDeferred = kotlinx.coroutines.CompletableDeferred<Unit>()
                mediaPlayer.setOnCompletionListener {
                    it.release()
                    completionDeferred.complete(Unit)
                }
                mediaPlayer.setOnErrorListener { mp, _, _ ->
                    mp.release()
                    completionDeferred.complete(Unit)
                    true
                }
                mediaPlayer.start()
                completionDeferred.await()
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed to play follow-up prompt", e)
        }
    }

    private suspend fun handleFollowUpAudio(
        audioFile: File,
        conversationId: Long
    ) {
        // Signal pipeline active for follow-up transcription so ViewModel won't kill it
        isPipelineRunning = true

        // Transcribe the follow-up recording
        val questionText: String
        try {
            emitProcessingState(PipelineState.Transcribing, "Transcribing follow-up...")
            questionText = transcribeAudio(audioFile)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to transcribe follow-up audio", e)
            endInteractiveConversation(conversationId)
            return
        }

        // Check if this is a dismissal phrase
        val normalizedText = questionText.trim().lowercase()
            .replace(Regex("[.!?,]"), "")
            .trim()
        val dismissalPhrases = setOf(
            "no", "no thanks", "no thank you", "nope", "nah",
            "i'm done", "im done", "i am done",
            "that's all", "thats all", "that is all",
            "nothing", "never mind", "nevermind",
            "stop", "end", "bye", "goodbye", "good bye",
            "no follow up", "no followup", "no follow-up",
            "no more questions", "no questions"
        )

        if (normalizedText in dismissalPhrases || normalizedText.length <= 2) {
            Log.d(TAG, "Dismissal detected: \"$normalizedText\"")
            endInteractiveConversation(conversationId)
            return
        }

        // Real follow-up question: run the full pipeline
        Log.d(TAG, "Follow-up question: \"$questionText\"")

        // Clean up the temporary WAV file
        audioFile.delete()

        // Run the pipeline with the transcribed text directly
        // We need to skip transcription since we already have the text
        // Voice-driven follow-up keeps spoken output.
        runPipelineFromText(questionText, conversationId, autoSpeak = true)
    }

    /**
     * Text pipeline (typed questions and transcribed voice follow-ups): early placeholder →
     * [runTurn]. With [autoSpeak] false the answer completes silently as text.
     */
    private suspend fun runPipelineFromText(
        questionText: String,
        existingConversationId: Long?,
        autoSpeak: Boolean = false
    ) {
        isPipelineRunning = true
        // Resolved once up front so the early placeholder row already carries the model
        // that will answer; empty when nothing is configured (the LLM turn then fails with
        // a hint to add a provider instead of silently doing nothing).
        val dbModel = llmProviderCatalog.getActiveProviderConfig()?.modelId.orEmpty()
        lastLlmModel = dbModel

        emitProcessingState(PipelineState.Transcribed(questionText))

        saveEarlyPlaceholder(questionText, dbModel, existingConversationId)

        // Steps 2 + 3: LLM turn → persist → progressive TTS/playback (or silent Complete)
        runTurn(
            questionText = questionText,
            existingConversationId = existingConversationId,
            notification = "Sending request...",
            autoSpeak = autoSpeak
        )
    }

    private fun endInteractiveConversation(conversationId: Long) {
        isPipelineRunning = false
        _activeConversationId.value = null
        audioFocusManager.abandonFocus()
        _pipelineState.value = PipelineState.InteractiveEnding(conversationId)
        updateNotification("Conversation complete")
        cancelDelayedStop()
        delayedStopJob = serviceScope.launch {
            delay(1500)
            if (!shouldStopSelfWhenIdle(isPipelineRunning, hasActivePipeline())) return@launch
            _pipelineState.value = PipelineState.Idle
            stopSelfWithWakeWordGuard()
        }
    }

    fun cancelFollowUpListening() {
        followUpJob?.cancel()
        followUpJob = null
        vadRecorder?.release()
        vadRecorder = null
        bluetoothRouter.stopBluetoothRecordingRoute()
        audioFocusManager.abandonFocus()
    }

    /**
     * Aborts follow-up VAD listening because the app went to the background.
     * Releases the microphone and drops back to Idle; the conversation itself is
     * kept so the user can resume from the UI when they come back.
     */
    fun abandonFollowUpListening() {
        if (_pipelineState.value !is PipelineState.ListeningForFollowUp) return
        Log.i(TAG, "App backgrounded — abandoning follow-up listening")
        cancelFollowUpListening()
        isPipelineRunning = false
        _pipelineState.value = PipelineState.Idle
        stopSelfWithWakeWordGuard()
    }


    /**
     * Dismisses an active pipeline error and returns to [PipelineState.Idle].
     * Stops foreground work / clears notification when no pipeline is running,
     * fails closed any pending tool confirmation, and cleans up incomplete temp audio.
     * When TTS failed after the LLM already answered, persists the text answer so
     * history stays intact and follow-up questions remain possible.
     */
    fun dismissError() {
        val errorState = _pipelineState.value as? PipelineState.Error
        when (resolveDismissErrorAction(errorState, isPipelineRunning || pipelineJob?.isActive == true)) {
            DismissErrorAction.NONE -> return
            DismissErrorAction.DISMISS_READ_ALOUD_RESTORE_PIPELINE -> {
                synthesisJob?.cancel()
                synthesisJob = null
                pendingReadAloudCallback = null
                restorePipelineState()
                return
            }
            DismissErrorAction.DISMISS_READ_ALOUD_IDLE -> {
                synthesisJob?.cancel()
                synthesisJob = null
                pendingReadAloudCallback = null
                val pendingBgError = consumePendingPipelineError()
                if (pendingBgError != null) {
                    pipelineSuperseded = false
                    isPipelineRunning = false
                    _activeConversationId.value = null
                    _pipelineState.value = pendingBgError
                    updateNotification("Error: ${pendingBgError.message}")
                    return
                }
                pipelineSuperseded = false
                playbackJob?.cancel()
                audioPlayer.stop()
                audioFocusManager.abandonFocus()
                deactivateMediaSession()
                _pipelineState.value = PipelineState.Idle
                stopSelfWithWakeWordGuard()
                return
            }
            DismissErrorAction.CANCEL_RUNNING_PIPELINE -> {
                cancelPipeline()
                return
            }
            DismissErrorAction.DISMISS_PIPELINE_ERROR -> Unit
        }

        val pipelineError = errorState ?: return
        // Fail closed: any pending tool confirmation must never hang.
        denyPendingToolConfirmation()

        synthesisJob?.cancel()
        synthesisJob = null
        pendingReadAloudCallback = null
        followUpJob?.cancel()
        followUpJob = null
        vadRecorder?.release()
        vadRecorder = null
        bluetoothRouter.stopBluetoothRecordingRoute()

        // Post-T1 TTS failures carry the saved ids in the error state, so the
        // answer text is already persisted in Room and nothing is deleted here.
        // Only pre-T1 errors (transcription/LLM) still have early records.
        val pairId = earlyQaPairId
        val convId = earlyConversationId
        val wasNew = earlyConversationWasNew
        earlyConversationId = null
        earlyQaPairId = null
        earlyConversationWasNew = false
        _activeConversationId.value = null

        if (pairId != null) {
            serviceScope.launch(Dispatchers.IO + NonCancellable) {
                try {
                    database.conversationDao().deleteQAPair(pairId)
                    if (wasNew && convId != null) {
                        val remaining = database.conversationDao().getQAPairCountForConversation(convId)
                        if (remaining == 0) {
                            database.conversationDao().deleteConversation(convId)
                            MediaStorage(this@SlothSpeakService).deleteConversationMedia(convId)
                        }
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "Failed to clean up dismissed early DB records", e)
                }
            }
        }

        _pipelineState.value = PipelineState.Idle
        clearLiveTurnSnapshot()
        isMuted = false
        playbackJob?.cancel()
        audioPlayer.stop()
        audioFocusManager.abandonFocus()
        deactivateMediaSession()
        stopSelfWithWakeWordGuard()
    }

    fun cancelPipeline() {
        isMuted = false
        pendingPipelineError = null
        clearLiveTurnSnapshot()
        // Clean up early DB records
        val cancelledQaPairId = earlyQaPairId
        val cancelledConvId = earlyConversationId
        val cancelledWasNew = earlyConversationWasNew
        earlyConversationId = null
        earlyQaPairId = null
        earlyConversationWasNew = false
        _activeConversationId.value = null
        if (cancelledQaPairId != null) {
            serviceScope.launch(Dispatchers.IO) {
                try {
                    database.conversationDao().deleteQAPair(cancelledQaPairId)
                    if (cancelledWasNew && cancelledConvId != null) {
                        val remaining = database.conversationDao().getQAPairCountForConversation(cancelledConvId)
                        if (remaining == 0) {
                            database.conversationDao().deleteConversation(cancelledConvId)
                            MediaStorage(this@SlothSpeakService).deleteConversationMedia(cancelledConvId)
                        }
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "Failed to clean up cancelled early DB records", e)
                }
            }
        }

        isPipelineRunning = false
        pipelineSuperseded = true
        activeSteeringQueue?.close()
        activeSteeringQueue = null
        pipelineJob?.cancel()
        playbackJob?.cancel()
        synthesisJob?.cancel()
        pendingReadAloudCallback = null
        // Fail closed: a tool-confirmation prompt left unanswered must never hang the pipeline
        denyPendingToolConfirmation()
        followUpJob?.cancel()
        vadRecorder?.release()
        vadRecorder = null
        bluetoothRouter.stopBluetoothRecordingRoute()
        audioPlayer.stop()
        audioFocusManager.abandonFocus()
        deactivateMediaSession()
        _pipelineState.value = PipelineState.Idle
        stopSelfWithWakeWordGuard()
    }

    fun setPlaybackSpeed(speed: Float) {
        audioPlayer.setPlaybackSpeed(speed)
        apiKeyManager.setPlaybackSpeed(speed)
    }

    fun getPlaybackSpeed(): Float = apiKeyManager.getPlaybackSpeed()

    fun pausePlayback() {
        pausedByFocusLoss = false
        audioPlayer.pause()
        updateMediaSessionState(AndroidPlaybackState.STATE_PAUSED)
    }

    fun resumePlayback() {
        audioPlayer.resume()
        updateMediaSessionState(AndroidPlaybackState.STATE_PLAYING)
    }

    fun stopPlayback() {
        isMuted = false
        clearLiveTurnSnapshot()
        // Clean up early DB records (stopPlayback also cancels the pipeline)
        val stoppedQaPairId = earlyQaPairId
        val stoppedConvId = earlyConversationId
        val stoppedWasNew = earlyConversationWasNew
        earlyConversationId = null
        earlyQaPairId = null
        earlyConversationWasNew = false
        _activeConversationId.value = null
        if (stoppedQaPairId != null) {
            serviceScope.launch(Dispatchers.IO) {
                try {
                    database.conversationDao().deleteQAPair(stoppedQaPairId)
                    if (stoppedWasNew && stoppedConvId != null) {
                        val remaining = database.conversationDao().getQAPairCountForConversation(stoppedConvId)
                        if (remaining == 0) {
                            database.conversationDao().deleteConversation(stoppedConvId)
                            MediaStorage(this@SlothSpeakService).deleteConversationMedia(stoppedConvId)
                        }
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "Failed to clean up stopped early DB records", e)
                }
            }
        }

        isPipelineRunning = false
        pipelineSuperseded = true
        activeSteeringQueue?.close()
        activeSteeringQueue = null
        pipelineJob?.cancel()
        playbackJob?.cancel()
        synthesisJob?.cancel()
        pendingReadAloudCallback = null
        // Fail closed: a tool-confirmation prompt left unanswered must never hang the pipeline
        denyPendingToolConfirmation()
        followUpJob?.cancel()
        vadRecorder?.release()
        vadRecorder = null
        bluetoothRouter.stopBluetoothRecordingRoute()
        audioPlayer.stop()
        audioFocusManager.abandonFocus()
        deactivateMediaSession()
        _pipelineState.value = PipelineState.Idle
        stopSelfWithWakeWordGuard()
    }

    fun replayAudio(files: List<File>, questionText: String = "", answerText: String = "") {
        cancelDelayedStop()
        // Supersede FIRST so an error raised while detaching (a pipeline failure
        // racing the replay) is parked in pendingPipelineError and resurfaces
        // after this replay ends, instead of being overwritten by the replay.
        pipelineSuperseded = true
        // Detach a pipeline consumer that owns the player right now, so a user
        // replay never hijacks an in-flight pipeline run's queue.
        detachPipelineConsumer()
        playbackJob?.cancel()       // Cancel any active playback (not processing!)
        synthesisJob?.cancel()      // A user replay supersedes an in-flight read-aloud
        audioPlayer.stop()
        audioFocusManager.abandonFocus()
        deactivateMediaSession()

        // Apply saved playback speed
        audioPlayer.setPlaybackSpeed(apiKeyManager.getPlaybackSpeed())

        updateNotification("Replaying audio...")

        launchReplayPlayback(
            run = null,
            questionText = questionText,
            answerText = answerText,
            queueProvider = { audioPlayer.staticQueue(files) },
            staticFiles = files
        )
    }

    /**
     * Synthesizes audio for an already-completed (silent) text reply and plays it
     * progressively through the replay consumer, so pause/resume/seek/speed/stop
     * all work and playback starts after the first chunk. Persists the generated
     * file paths to the QAPair only when every chunk succeeded, and reports the
     * files back via [onAudioReady] so the caller can update its UI (subsequent
     * taps replay without re-synthesizing).
     */
    fun synthesizeAndPlayReply(
        qaPairId: Long?,
        questionText: String,
        answerText: String,
        responseId: String? = null,
        model: String? = null,
        onAudioReady: ((List<File>) -> Unit)? = null
    ) {
        cancelDelayedStop()
        // Supersede FIRST so an error raised while detaching (a pipeline failure
        // racing the read-aloud) is parked in pendingPipelineError and resurfaces
        // after this read-aloud ends, instead of being overwritten by it.
        pipelineSuperseded = true
        // Detach a pipeline consumer that owns the player right now.
        detachPipelineConsumer()
        // Stop any active playback (same supersession contract as replayAudio).
        playbackJob?.cancel()
        // A rapid double-tap must not queue a second TTS request: the previous
        // synthesis is cancelled (and never reaches playback) before the new one starts.
        synthesisJob?.cancel()
        audioPlayer.stop()
        audioFocusManager.abandonFocus()
        deactivateMediaSession()

        pendingReadAloudCallback = onAudioReady
        _pipelineState.value = PipelineState.GeneratingAudio(
            questionText = questionText,
            answerText = answerText,
            responseId = responseId ?: "",
            completedChunks = 0,
            totalChunks = 0,
            statusMessage = "Generating audio...",
            fromReadAloud = true
        )
        updateNotification("Generating audio...")

        synthesisJob = serviceScope.launch {
            runProgressiveAudio(
                SavedTurn(
                    conversationId = null,
                    qaPairId = qaPairId,
                    questionText = questionText,
                    answerText = answerText,
                    responseId = responseId ?: "",
                    model = model ?: lastLlmModel ?: "",
                    reasoningEffort = lastReasoningEffort,
                    llmResponseSeconds = lastLlmResponseSeconds,
                    reasoningText = lastReasoningText,
                    toolCallsJson = lastToolCallsJson,
                    readAloud = true
                )
            )
        }
    }

    fun restartPlayback() {
        val currentState = _pipelineState.value
        if (currentState !is PipelineState.Playing) return
        // Redirect to (0, 0) in the same queue — no re-synthesis, works for
        // replays and while later chunks are still generating.
        audioPlayer.restart()
    }

    fun getPlaybackPosition(): Long = audioPlayer.positionMs()

    fun getPlaybackDuration(): Long = audioPlayer.knownDurationMs()

    fun seekRelative(deltaMs: Int) {
        val position = audioPlayer.positionMs()
        if (position <= 0 && audioPlayer.knownDurationMs() <= 0) return
        audioPlayer.seekToPositionMs(position + deltaMs)
    }

    fun resetState() {
        _pipelineState.value = PipelineState.Idle
    }

    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            "SlothSpeak Processing",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "Shows progress while processing your question"
            setShowBadge(false)
        }
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(channel)
    }

    private fun createNotification(text: String): Notification {
        val pendingIntent = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("SlothSpeak")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentIntent(pendingIntent)
            .setOngoing(true)
            .setSilent(true)
            .build()
    }

    private fun updateNotification(text: String) {
        val manager = getSystemService(NotificationManager::class.java)
        manager.notify(NOTIFICATION_ID, createNotification(text))
    }

    private fun acquireWakeLock() {
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(
            PowerManager.PARTIAL_WAKE_LOCK,
            "SlothSpeak::PipelineWakeLock"
        ).apply {
            acquire(65 * 60 * 1000L) // 65 minute timeout for long-running pipelines
        }
    }

    private fun releaseWakeLock() {
        wakeLock?.let {
            if (it.isHeld) it.release()
        }
        wakeLock = null
    }

    private fun acquirePlaybackWakeLock() {
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        synchronized(this) {
            playbackWakeLockCount++
            if (playbackWakeLock == null) {
                playbackWakeLock = pm.newWakeLock(
                    PowerManager.PARTIAL_WAKE_LOCK,
                    "SlothSpeak::PlaybackWakeLock"
                )
            }
            playbackWakeLock?.takeIf { !it.isHeld }?.acquire(30 * 60 * 1000L) // 30 minute timeout
        }
    }

    /**
     * Reference-counted so a consumer detaching (its `finally`) can never
     * release the wake lock a newly attached consumer (replay/read-aloud) holds.
     */
    private fun releasePlaybackWakeLock() {
        synchronized(this) {
            playbackWakeLockCount = (playbackWakeLockCount - 1).coerceAtLeast(0)
            if (playbackWakeLockCount > 0) return
            playbackWakeLock?.let {
                if (it.isHeld) it.release()
            }
            playbackWakeLock = null
        }
    }

    // ============================================================
    // Wake Word Detection Lifecycle
    /**
     * Called by the ViewModel's WakeWordDetector when 'Hey Jarvis' is detected.
     * Emits a trigger that the ViewModel observes to start a fresh New Question flow.
     */
    fun triggerWakeWordDetected() {
        Log.i(TAG, "Wake word detected — triggering fresh New Question")
        _wakeWordTriggered.value = true
    }

    /**
     * The ViewModel calls this to acknowledge and reset the wake word trigger.
     */
    fun acknowledgeWakeWordTrigger() {
        _wakeWordTriggered.value = false
    }

    /**
     * Called by the ViewModel when the wake word detector is armed.
     * Starts/keeps this service alive as a foreground MICROPHONE service so
     * Android doesn't silence the AudioRecord session when the app backgrounds.
     */
    fun startWakeWordForeground() {
        val micGranted = checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
        if (!micGranted) return  // mic not available, skip foregrounding
        if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.R) return

        if (!wakeWordForegroundActive) {
            wakeWordForegroundActive = true
            Log.i(TAG, "Wake word foreground: starting MICROPHONE + MEDIA_PLAYBACK FGS")
        }
        val serviceType = ForegroundServiceTypes.forWakeWord(
            android.os.Build.VERSION.SDK_INT, micGranted
        )
        androidx.core.app.ServiceCompat.startForeground(
            this, NOTIFICATION_ID,
            createNotification("Listening for \"Hey Jarvis\"…"),
            serviceType
        )
    }

    /**
     * Called by the ViewModel when the wake word detector is stopped.
     * If no pipeline is active, stops the foreground service (and ourselves).
     */
    fun stopWakeWordForegroundIfIdle() {
        val wasActive = wakeWordForegroundActive
        wakeWordForegroundActive = false
        if (!wasActive) return
        Log.i(TAG, "Wake word foreground: stopped")
        // If no pipeline is active, drop the FGS state (which also removes the
        // "Listening…" notification) and stop ourselves. If a pipeline IS
        // active, it owns the foreground and will stop us when it completes.
        if (!isPipelineRunning && !hasActivePipeline()) {
            dropForegroundAndStopSelf()
        }
    }

    /**
     * Removes the ongoing notification and exits the foreground state before
     * stopping. Without this a bound service lingers as a foreground service
     * and its "Listening…" notification survives indefinitely.
     */
    private fun dropForegroundAndStopSelf() {
        try {
            androidx.core.app.ServiceCompat.stopForeground(
                this, androidx.core.app.ServiceCompat.STOP_FOREGROUND_REMOVE
            )
        } catch (e: Exception) {
            Log.w(TAG, "stopForeground failed", e)
        }
        stopSelf()
    }

    private fun cancelDelayedStop() {
        delayedStopJob?.cancel()
        delayedStopJob = null
    }

    private fun scheduleStopSelfWithWakeWordGuard(delayMs: Long = 1000L) {
        cancelDelayedStop()
        delayedStopJob = serviceScope.launch {
            delay(delayMs)
            stopSelfWithWakeWordGuard()
        }
    }

    /**
     * Guard called before every stopSelf() in pipeline-completion paths.
     * Refuses to tear down the foreground service if a new pipeline or replay
     * started while a delayed completion stop was waiting. If wake word
     * foreground is active and no pipeline is running, re-asserts the foreground
     * instead of stopping, keeping the mic alive.
     */
    private fun stopSelfWithWakeWordGuard() {
        if (!shouldStopSelfWhenIdle(isPipelineRunning, hasActivePipeline())) return
        if (wakeWordForegroundActive) {
            // Stay alive — wake word listening needs the foreground service
            val micGranted = checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) ==
                PackageManager.PERMISSION_GRANTED
            val serviceType = ForegroundServiceTypes.forWakeWord(
                android.os.Build.VERSION.SDK_INT, micGranted
            )
            if (serviceType != 0) {
                androidx.core.app.ServiceCompat.startForeground(
                    this, NOTIFICATION_ID,
                    createNotification("Listening for \"Hey Jarvis\"…"),
                    serviceType
                )
            } else {
                dropForegroundAndStopSelf()
            }
            return
        }
        dropForegroundAndStopSelf()
    }

    /**
     * Android 15 (API 35, `targetSdk 35`) grants a `dataSync` foreground service a time
     * budget (6 h per 24 h). Once it is used up the system calls this and expects the
     * service to stop within a few seconds, otherwise it throws
     * `RemoteServiceException: A foreground service of type dataSync did not stop within
     * its timeout`. Tear the in-flight work down synchronously and drop the foreground
     * state; [onDestroy] finishes the cleanup once every client has unbound. Until the
     * budget resets Android also refuses new `dataSync` promotions, which
     * [ensurePipelineForeground] already absorbs silently.
     *
     * Never called below API 35. A prompt cut short this way is not announced: the run
     * ends in [PipelineState.Idle], like a user cancel, so [observePromptCompletion]
     * stays quiet.
     */
    @RequiresApi(Build.VERSION_CODES.VANILLA_ICE_CREAM)
    override fun onTimeout(startId: Int, fgsType: Int) {
        Log.w(TAG, "Foreground service type $fgsType hit its time limit (startId=$startId) — stopping")
        // Fail closed: a tool-confirmation prompt left unanswered must never hang the pipeline.
        activeSteeringQueue?.close()
        activeSteeringQueue = null
        denyPendingToolConfirmation()
        cancelDelayedStop()
        clearLiveTurnSnapshot()
        isPipelineRunning = false
        // Superseded so a late emit from the cancelled coroutine cannot resurrect the old
        // state; Idle ends the Thinking timer and un-sticks a still-bound UI.
        pipelineSuperseded = true
        pipelineJob?.cancel()
        playbackJob?.cancel()
        synthesisJob?.cancel()
        pendingReadAloudCallback = null
        audioPlayer.stop()
        cancelFollowUpListening()
        _pipelineState.value = PipelineState.Idle
        releaseWakeLock()
        // Mirrors onDestroy/onTaskRemoved: cancelled consumers drop their own hold
        // in `finally`, but only once their coroutine unwinds — release here too
        // so the 30-min playback lock never outlives the FGS teardown.
        releasePlaybackWakeLock()
        dropForegroundAndStopSelf()
    }

    /**
     * Called when the user swipes the task away (or the system removes it).
     *
     * An in-flight prompt is NOT cancelled any more (issue #24): the service keeps running
     * as a foreground `dataSync` service, saves the answer to Room, posts the completion
     * notification and only then stops itself (see [stopSelfWithWakeWordGuard]). Passive
     * listening (wake word / follow-up VAD) and any pending tool confirmation are torn
     * down because their UI no longer exists.
     */
    override fun onTaskRemoved(rootIntent: Intent?) {
        appInForeground = false
        wakeWordForegroundActive = false
        followUpJob?.cancel()
        followUpJob = null
        vadRecorder?.release()
        vadRecorder = null
        bluetoothRouter.stopBluetoothRecordingRoute()

        val processing = isPipelineRunning || pipelineJob?.isActive == true

        // Follow-up VAD listening needs the mic and the (now gone) UI.
        if (_pipelineState.value is PipelineState.ListeningForFollowUp) {
            cancelFollowUpListening()
            _pipelineState.value = PipelineState.Idle
        }

        if (processing) {
            // Fail closed: the confirmation dialog is gone with the task.
            denyPendingToolConfirmation()
            Log.i(TAG, "Task removed while processing — keeping the pipeline alive")
            super.onTaskRemoved(rootIntent)
            return
        }

        // Nothing left to finish — tear everything down as before.
        playbackJob?.cancel()
        bluetoothRouter.release()
        audioPlayer.stop()
        audioFocusManager.release()
        mediaSession?.release()
        mediaSession = null
        releaseWakeLock()
        releasePlaybackWakeLock()
        stopSelf()
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        pendingReadAloudCallback = null
        activeSteeringQueue?.close()
        activeSteeringQueue = null
        denyPendingToolConfirmation()
        cancelDelayedStop()
        clearLiveTurnSnapshot()
        // Stop every coroutine first: an in-flight synthesis must not keep
        // running against a native engine that is about to be released.
        pipelineJob?.cancel()
        playbackJob?.cancel()
        followUpJob?.cancel()
        synthesisJob?.cancel()
        cancelDelayedStop()
        serviceScope.cancel()
        // Best-effort MCP session DELETE off the main thread in a bounded scope so teardown
        // never blocks the UI thread or crashes if a server is unreachable.
        if (::mcpClient.isInitialized) {
            val client = mcpClient
            val cleanupJob = SupervisorJob()
            CoroutineScope(cleanupJob + Dispatchers.IO).launch {
                try {
                    withTimeoutOrNull(MCP_SESSION_CLOSE_TIMEOUT_MS) {
                        client.closeAllSessions()
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "Best-effort MCP session cleanup failed: ${e.message ?: e.javaClass.simpleName}")
                } finally {
                    cleanupJob.cancel()
                }
            }
        }
        // Safe from the main thread: the release waits on the engine lock off
        // the main thread, so a native generate() still in flight finishes
        // before the native model is freed (no use-after-free).
        PiperTtsSynthesizer.releaseShared()
        onDeviceTtsSynthesizer?.shutdown()
        onDeviceTtsSynthesizer = null
        vadRecorder?.release()
        vadRecorder = null
        bluetoothRouter.release()
        audioPlayer.stop()
        audioFocusManager.release()
        mediaSession?.release()
        mediaSession = null
        releaseWakeLock()
        releasePlaybackWakeLock()
        super.onDestroy()
    }

    companion object {
        private const val TAG = "SlothSpeakService"
        const val CHANNEL_ID = "slothspeak_processing"
        const val NOTIFICATION_ID = 1

        /** Test-only dependency override so Robolectric can run without AndroidKeyStore. */
        internal data class TestDependencies(
            val apiKeyManager: ApiKeyManager,
            val compatibleProviderManager: CompatibleProviderManager,
            val toolConfigManager: ToolConfigManager,
            val mcpConfigManager: McpConfigManager,
            val database: SlothSpeakDatabase
        )

        @Volatile
        internal var testDepsFactory: ((Context) -> TestDependencies)? = null
        /** Safety net per tool call (includes user approval time; see [onCreate]). */
        private const val TOOL_CALL_TIMEOUT_MS = 10 * 60_000L
        /** Upper bound for best-effort MCP session DELETE requests during service teardown. */
        private const val MCP_SESSION_CLOSE_TIMEOUT_MS = 5_000L

        internal enum class DismissErrorAction {
            NONE,
            DISMISS_READ_ALOUD_RESTORE_PIPELINE,
            DISMISS_READ_ALOUD_IDLE,
            CANCEL_RUNNING_PIPELINE,
            DISMISS_PIPELINE_ERROR
        }

        /**
         * Selects the cleanup path for [dismissError] so read-aloud errors never touch
         * pipeline early-DB records or cancel an unrelated background pipeline.
         */
        internal fun resolveDismissErrorAction(
            errorState: PipelineState.Error?,
            isPipelineActive: Boolean
        ): DismissErrorAction = when {
            errorState == null -> DismissErrorAction.NONE
            errorState.fromReadAloud && isPipelineActive -> DismissErrorAction.DISMISS_READ_ALOUD_RESTORE_PIPELINE
            errorState.fromReadAloud -> DismissErrorAction.DISMISS_READ_ALOUD_IDLE
            isPipelineActive -> DismissErrorAction.CANCEL_RUNNING_PIPELINE
            else -> DismissErrorAction.DISMISS_PIPELINE_ERROR
        }

        internal enum class TtsRetryTarget {
            NONE,
            READ_ALOUD,
            PIPELINE
        }

        internal enum class ReplayTailAction {
            PLAY_PENDING_RESULT,
            SURFACE_PENDING_ERROR,
            REATTACH_PIPELINE_RUN,
            GO_IDLE
        }

        /**
         * Producer-side session-dir deletion: only when the run did NOT complete
         * and no playback consumer is still reading from it. A consumer draining
         * ready chunks after a mid-stream failure must not lose its files; when
         * this declines, the consumer teardown deletes instead (see
         * [shouldConsumerDeleteSessionDir]) and `TtsSessionSweeper` is the
         * backstop for anything left behind by process death.
         */
        internal fun shouldProducerDeleteSessionDir(
            completed: Boolean,
            consumerActive: Boolean
        ): Boolean = !completed && !consumerActive

        /**
         * Consumer-side session-dir deletion: the producer is gone, the run never
         * completed (audio would be referenced by the DB row) and nothing was
         * committed — i.e. a cancelled or failed run whose consumer just finished
         * draining.
         */
        internal fun shouldConsumerDeleteSessionDir(
            producerDone: Boolean,
            completed: Boolean,
            committed: Boolean
        ): Boolean = producerDone && !completed && !committed

        /**
         * Decides what happens when a replay / read-aloud consumer finishes.
         * Pending result and pending error (published while the replay owned the
         * player) always win; then a pipeline run still synthesizing behind the
         * replay is re-attached (P1 un-supersede); otherwise go idle.
         */
        internal fun resolveReplayTailAction(
            hasPendingResult: Boolean,
            hasPendingError: Boolean,
            pendingRunExists: Boolean,
            pendingRunReadAloud: Boolean,
            pendingRunFailed: Boolean,
            pendingRunQueueOpen: Boolean,
            pendingRunConsumerActive: Boolean
        ): ReplayTailAction = when {
            hasPendingResult -> ReplayTailAction.PLAY_PENDING_RESULT
            hasPendingError -> ReplayTailAction.SURFACE_PENDING_ERROR
            pendingRunExists && !pendingRunReadAloud && !pendingRunFailed &&
                pendingRunQueueOpen && !pendingRunConsumerActive ->
                ReplayTailAction.REATTACH_PIPELINE_RUN
            else -> ReplayTailAction.GO_IDLE
        }

        /**
         * Returns true only when no pipeline or replay is active, so a delayed
         * completion stop from an earlier turn never tears down the foreground
         * service of a newly launched follow-up or replay.
         */
        internal fun shouldStopSelfWhenIdle(
            isPipelineRunning: Boolean,
            hasActivePipeline: Boolean
        ): Boolean = !isPipelineRunning && !hasActivePipeline

        /**
         * Truth table for attaching the pipeline playback consumer to a
         * progressive run: only a non-read-aloud, un-superseded run with a free
         * player and no consumer attached yet may own playback.
         */
        internal fun shouldAttachConsumer(
            readAloud: Boolean,
            superseded: Boolean,
            playbackActive: Boolean,
            consumerActive: Boolean
        ): Boolean = !readAloud && !superseded && !playbackActive && !consumerActive

        /**
         * Determines whether retrying a TTS/playback [PipelineState.Error] should re-run
         * on-demand reply synthesis (`synthesizeAndPlayReply`) or the main pipeline's
         * `continuePipelineFromTts` continuation. After T1 a pipeline TTS failure has no
         * early pair any more, so it must route to the progressive pipeline retry
         * (not read-aloud) to keep follow-up chaining and reuse the saved row.
         */
        internal fun resolveTtsRetryTarget(
            errorState: PipelineState.Error,
            hasEarlyPipelinePair: Boolean
        ): TtsRetryTarget {
            if (errorState.failedStep != FailedStep.TTS &&
                errorState.failedStep != FailedStep.PLAYBACK
            ) {
                return TtsRetryTarget.NONE
            }
            return when {
                errorState.fromReadAloud -> TtsRetryTarget.READ_ALOUD
                errorState.failedStep == FailedStep.TTS -> TtsRetryTarget.PIPELINE
                else -> if (hasEarlyPipelinePair) TtsRetryTarget.PIPELINE else TtsRetryTarget.READ_ALOUD
            }
        }
    }
}
