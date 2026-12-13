package com.slothspeak.viewmodel

import android.app.Application
import android.net.Uri
import android.util.Log
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.slothspeak.api.ModelDiscovery
import com.slothspeak.audio.FutoSttEngine
import com.slothspeak.audio.PiperTtsSynthesizer
import com.slothspeak.config.SystemPrompts
import com.slothspeak.data.ApiKeyManager
import com.slothspeak.data.CompatibleProviderConfig
import com.slothspeak.data.CompatibleProviderManager
import com.slothspeak.data.FutoSttLanguage
import com.slothspeak.data.FutoSttModel
import com.slothspeak.data.FutoSttModelManager
import com.slothspeak.data.HostAuthProfile
import com.slothspeak.data.HttpWritePolicy
import com.slothspeak.data.LlmProviderCatalog
import com.slothspeak.data.LlmProviderUiState
import com.slothspeak.data.McpConfigManager
import com.slothspeak.data.PiperTtsLanguage
import com.slothspeak.data.PiperTtsModel
import com.slothspeak.data.PiperTtsModelManager
import com.slothspeak.data.PiperVoiceUiState
import com.slothspeak.data.SavedApiKeyLookup
import com.slothspeak.data.SavedKeyTarget
import com.slothspeak.data.SavedProviderKey
import com.slothspeak.data.SecretUpdate
import com.slothspeak.data.SttProviderUiState
import com.slothspeak.data.ToolConfigManager
import com.slothspeak.data.TtsProviderUiState
import com.slothspeak.data.ToolsSettingsState
import com.slothspeak.data.db.SlothSpeakDatabase
import com.slothspeak.data.projectPiperDownloadProgress
import com.slothspeak.mcp.McpApprovalPolicy
import com.slothspeak.mcp.McpAuthType
import com.slothspeak.mcp.McpClient
import com.slothspeak.mcp.McpDiscoveryResult
import com.slothspeak.mcp.McpServerConfig
import com.slothspeak.mcp.McpServerInfo
import com.slothspeak.mcp.McpToolDescriptor
import com.slothspeak.mcp.McpTransport
import com.slothspeak.tools.MediaStorage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.io.File
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/** Live UI state for the "Test & discover tools" action in the MCP server dialog. */
sealed class McpDiscoveryUiState {
    object Idle : McpDiscoveryUiState()
    object Testing : McpDiscoveryUiState()
    data class Success(
        val serverInfo: McpServerInfo,
        val tools: List<McpToolDescriptor>,
        val truncated: Boolean = false
    ) : McpDiscoveryUiState()
    data class Error(val message: String) : McpDiscoveryUiState()
}

/** Form payload submitted by the MCP server dialog when creating or updating a server. */
data class McpServerDraft(
    val serverId: String? = null,
    val displayName: String,
    val endpointUrl: String,
    val authType: McpAuthType = McpAuthType.NONE,
    val customHeaderName: String = "",
    val secretUpdate: SecretUpdate = SecretUpdate.KeepExisting,
    val approvalPolicy: McpApprovalPolicy = McpApprovalPolicy.ASK_ALL,
    val disabledTools: Set<String> = emptySet(),
    /** Non-null when the user ran "Test & discover" in the dialog before saving. */
    val discoveredTools: List<McpToolDescriptor>? = null,
    /** When true, clears persisted per-tool always-allow entries on save. */
    val clearAlwaysAllowedTools: Boolean = false
)

class SettingsViewModel internal constructor(
    application: Application,
    private val toolConfigManager: ToolConfigManager,
    private val mcpConfigManager: McpConfigManager,
    private val mcpTransport: McpTransport,
    private val apiKeyManager: ApiKeyManager,
    private val compatibleProviderManager: CompatibleProviderManager,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val clock: () -> Long = System::currentTimeMillis,
    autoRefresh: Boolean = true
) : AndroidViewModel(application) {

    /** Production constructor used by AndroidViewModelFactory. */
    constructor(application: Application) : this(
        application = application,
        toolConfigManager = ToolConfigManager(application),
        mcpConfigManager = McpConfigManager(application),
        mcpTransport = McpClient(),
        apiKeyManager = ApiKeyManager(application),
        compatibleProviderManager = CompatibleProviderManager(application)
    )

    private val llmProviderCatalog = LlmProviderCatalog(apiKeyManager, compatibleProviderManager)
    private val futoModelManager = FutoSttModelManager(application)
    private val piperModelManager = PiperTtsModelManager(application)
    private val database by lazy { SlothSpeakDatabase.getInstance(application) }
    private var futoDownloadJob: Job? = null
    private var piperDownloadJob: Job? = null
    private var mcpDiscoveryJob: Job? = null
    private val mcpRefreshJobs = ConcurrentHashMap<String, Job>()
    private val toolsVersion = AtomicLong(0L)
    internal var lastRefreshJob: Job? = null
    internal var lastSessionCloseJob: Job? = null
    internal var lastCleanupJob: Job? = null
    internal var lastHistoryMutationJob: Job? = null

    private val _state = MutableStateFlow(SettingsState())
    val state: StateFlow<SettingsState> = _state

    data class SettingsState(
        val audioStorageSizeMb: Long = 0,
        val conversationCount: Int = 0,
        val showClearHistoryDialog: Boolean = false,
        val showDeleteAllAudioDialog: Boolean = false,
        val pingBeforeReading: Boolean = false,
        val systemPrompt: String = SystemPrompts.SYSTEM_PROMPT,
        val interactiveVoiceEnabled: Boolean = false,
        val silenceTimeoutMs: Int = ApiKeyManager.DEFAULT_SILENCE_TIMEOUT_MS,
        val followUpPrompt: String = SystemPrompts.FOLLOW_UP_PROMPT,
        // Compat providers
        val compatProviders: List<CompatibleProviderConfig> = emptyList(),
        val selectedCompatProviderId: String? = null,
        // Unified LLM providers (configured only)
        val llmProviders: List<LlmProviderUiState> = emptyList(),
        // STT
        val sttProvider: String = ApiKeyManager.STT_PROVIDER_FUTO,
        val hasSttApiKey: Boolean = false,
        val hasSttCustomApiKey: Boolean = false,
        val sttKeySaved: Boolean = false,
        val sttModel: String = ApiKeyManager.DEFAULT_STT_MODEL_FUTO,
        val sttBaseUrl: String = "",
        val sttProviders: List<SttProviderUiState> = emptyList(),
        val futoSttLanguage: String = FutoSttLanguage.AUTO,
        val futoModelInstalled: Boolean = false,
        val futoModelDownloading: Boolean = false,
        val futoModelImporting: Boolean = false,
        val futoModelProgress: Float = 0f,
        val futoModelTotalMb: Long = FutoSttModel.totalMegabytes,
        val futoModelError: String? = null,
        // Wake word
        val wakeWordEnabled: Boolean = false,
        // Rich content & privacy (issue #35)
        val autoLoadExternalImages: Boolean = true,
        val openGraphPreviewsEnabled: Boolean = false,
        // TTS
        val ttsProvider: String = ApiKeyManager.TTS_PROVIDER_ONDEVICE,
        val ttsModel: String = "",
        val ttsVoice: String = "",
        val ttsBaseUrl: String = "",
        val hasTtsCustomApiKey: Boolean = false,
        val ttsKeySaved: Boolean = false,
        val ttsProviders: List<TtsProviderUiState> = emptyList(),
        // On-device Piper voices (issue #17)
        val piperVoices: List<PiperVoiceUiState> = emptyList(),
        val piperTtsLanguage: String = PiperTtsLanguage.AUTO,
        val piperDownloadingVoiceId: String? = null,
        val piperProgress: Float = 0f,
        val piperError: String? = null,
        val piperErrorVoiceId: String? = null,
        // Tools (plugins for OpenAI-compatible models)
        val tools: ToolsSettingsState = ToolsSettingsState(),
        // External MCP server discovery / refresh status (issue #26)
        val mcpDiscoveryState: McpDiscoveryUiState = McpDiscoveryUiState.Idle,
        val mcpRefreshingServerIds: Set<String> = emptySet()
    )

    init {
        if (autoRefresh) {
            refreshState()
        }
    }

    fun refreshState() {
        lastRefreshJob = viewModelScope.launch {
            val audioSize = withContext(ioDispatcher) { calculateAudioStorageSize() }
            val convCount = withContext(ioDispatcher) { database.conversationDao().getConversationCount() }
            val futoStatus = withContext(ioDispatcher) { futoModelManager.status() }
            // One off-main-thread disk scan feeds both the provider list and the
            // per-voice rows (each installed check walks the voice directory).
            val piperInstalled = withContext(ioDispatcher) {
                piperModelManager.installedVoices()
            }
            val piperVoices = buildPiperVoices(piperInstalled)
            val llmProviders = buildLlmProviders()
            val sttProviders = buildSttProviders()
            val ttsProviders = buildTtsProviders(piperInstalled)
            val versionBeforeTools = toolsVersion.get()
            val tools = withContext(ioDispatcher) { buildToolsSettingsState() }
            _state.update { current ->
                current.copy(
                    pingBeforeReading = apiKeyManager.getPingBeforeReading(),
                    audioStorageSizeMb = audioSize,
                    conversationCount = convCount,
                    systemPrompt = apiKeyManager.getSystemPrompt(),
                    interactiveVoiceEnabled = apiKeyManager.getInteractiveVoiceEnabled(),
                    silenceTimeoutMs = apiKeyManager.getSilenceTimeoutMs(),
                    wakeWordEnabled = apiKeyManager.getWakeWordEnabled(),
                    autoLoadExternalImages = apiKeyManager.isAutoLoadExternalImagesEnabled(),
                    openGraphPreviewsEnabled = apiKeyManager.isOpenGraphPreviewsEnabled(),
                    followUpPrompt = apiKeyManager.getFollowUpPrompt(),
                    compatProviders = compatibleProviderManager.getProviders(),
                    selectedCompatProviderId = apiKeyManager.getSelectedCompatProviderId(),
                    llmProviders = llmProviders,
                    sttProviders = sttProviders,
                    ttsProviders = ttsProviders,
                    piperVoices = piperVoices,
                    piperTtsLanguage = apiKeyManager.getPiperTtsLanguage(),
                    sttProvider = apiKeyManager.getSttProvider(),
                    hasSttApiKey = apiKeyManager.hasSttApiKey(),
                    hasSttCustomApiKey = apiKeyManager.hasSttCustomApiKey(),
                    sttModel = apiKeyManager.getSttModel(),
                    sttBaseUrl = apiKeyManager.getSttBaseUrl(),
                    futoSttLanguage = apiKeyManager.getFutoSttLanguage(),
                    futoModelInstalled = futoStatus.installed,
                    futoModelProgress = if (current.futoModelDownloading ||
                        current.futoModelImporting
                    ) {
                        current.futoModelProgress
                    } else {
                        futoStatus.progress
                    },
                    futoModelTotalMb = futoStatus.totalBytes / (1024L * 1024L),
                    ttsProvider = apiKeyManager.getTtsProvider(),
                    ttsModel = apiKeyManager.getTtsModel(),
                    ttsVoice = apiKeyManager.getTtsVoice(),
                    ttsBaseUrl = apiKeyManager.getTtsBaseUrl(),
                    hasTtsCustomApiKey = apiKeyManager.getTtsCustomApiKey() != null,
                    ttsKeySaved = false,
                    tools = if (toolsVersion.get() == versionBeforeTools) tools else current.tools
                )
            }
        }
    }

    /**
     * Saves a compatible provider together with an optional API key.
     * A blank key keeps the existing key (use provider deletion to remove it).
     * New providers become active immediately.
     *
     * A key prefilled by the dialog (re-used from the same endpoint) is stored
     * under the new provider id here, so it is not lost.
     */
    fun saveCompatProvider(config: CompatibleProviderConfig, apiKey: String?) {
        val isNew = compatibleProviderManager.getProvider(config.id) == null
        compatibleProviderManager.saveProvider(config)
        if (!apiKey.isNullOrBlank()) {
            compatibleProviderManager.saveProviderKey(config.id, apiKey)
        }
        if (isNew) {
            apiKeyManager.setSelectedCompatProviderId(config.id)
        }
        refreshState()
    }

    /**
     * Saved API key to prefill the LLM provider dialog with, so re-using the
     * same endpoint (a second Z.ai entry, an already configured custom base
     * URL, …) does not require pasting the key again.
     *
     * Returns null when no matching key is stored — the dialog then starts with
     * an empty key field. The key is only returned to the UI and never logged.
     */
    fun findSavedApiKey(target: SavedKeyTarget): String? {
        val compatKeys = compatibleProviderManager.getProviders().map { config ->
            SavedProviderKey(
                providerId = config.id,
                baseUrl = config.baseUrl,
                apiKey = compatibleProviderManager.getProviderKey(config.id).orEmpty()
            )
        }
        val builtinKeys = mutableMapOf<String, String>()
        // Together is the only other built-in endpoint we reuse (via its STT key).
        apiKeyManager.getSttApiKey()?.let { builtinKeys[ApiKeyManager.STT_PROVIDER_TOGETHER] = it }
        return SavedApiKeyLookup.findSavedKey(target, compatKeys, builtinKeys)
    }

    fun deleteCompatProvider(id: String) {
        val wasActive = apiKeyManager.getSelectedCompatProviderId() == id
        compatibleProviderManager.deleteProvider(id)
        if (wasActive) {
            // The catalog already falls back to the first remaining provider; make it explicit.
            apiKeyManager.setSelectedCompatProviderId(null)
            buildLlmProviders().firstOrNull()?.let { llmProviderCatalog.activateProvider(it.providerId) }
        }
        refreshState()
    }

    /**
     * Fetches model IDs from a compatible provider's `/models` endpoint.
     * Uses the key typed in the dialog, falling back to the stored provider key.
     */
    suspend fun fetchCompatModels(
        baseUrl: String,
        providerId: String?,
        apiKey: String?
    ): Result<List<String>> {
        val key = apiKey?.takeIf { it.isNotBlank() }
            ?: providerId?.let { compatibleProviderManager.getProviderKey(it) }
        return ModelDiscovery.fetchModels(baseUrl, key)
    }


    // ============================================================
    // Unified LLM provider settings (OpenAI-compatible providers)
    // ============================================================

    /** Activates [provider] and refreshes the list (Settings "Use" action). */
    fun activateLlmProvider(provider: LlmProviderUiState) {
        llmProviderCatalog.activateProvider(provider.providerId)
        refreshState()
    }

    /**
     * Applies a thinking/reasoning setting to a compatible provider by updating
     * its stored config.
     */
    fun setLlmThinking(provider: LlmProviderUiState, enabled: Boolean, level: String) {
        val config = compatibleProviderManager.getProvider(provider.providerId) ?: return
        compatibleProviderManager.saveProvider(
            config.copy(thinkingEnabled = enabled, reasoningEffort = level)
        )
        refreshLlmProviders()
    }

    private fun refreshLlmProviders() {
        _state.update {
            it.copy(
                llmProviders = buildLlmProviders(),
                compatProviders = compatibleProviderManager.getProviders()
            )
        }
    }

    /** Delegates provider listing to the shared [LlmProviderCatalog]. */
    private fun buildLlmProviders(): List<LlmProviderUiState> {
        return llmProviderCatalog.getConfiguredProviders()
    }

    private fun buildSttProviders(): List<SttProviderUiState> {
        val current = apiKeyManager.getSttProvider()
        val hasTogether = apiKeyManager.hasSttApiKey()
        val hasCustomKey = apiKeyManager.hasSttCustomApiKey()
        val customBase = apiKeyManager.getSttBaseUrlForProvider(ApiKeyManager.STT_PROVIDER_CUSTOM)
        val customModel = apiKeyManager.getSttModelForProvider(ApiKeyManager.STT_PROVIDER_CUSTOM)
        val customConfigured = customBase.isNotBlank() && customModel.isNotBlank()

        return listOf(
            SttProviderUiState(
                id = ApiKeyManager.STT_PROVIDER_TOGETHER,
                displayName = "Together",
                description = "whisper-large-v3 · requires Together key",
                model = apiKeyManager.getSttModelForProvider(ApiKeyManager.STT_PROVIDER_TOGETHER),
                baseUrl = null,
                configured = hasTogether,
                active = current == ApiKeyManager.STT_PROVIDER_TOGETHER,
                hasKey = hasTogether,
                status = if (hasTogether) "Key configured" else "Key missing"
            ),
            SttProviderUiState(
                id = ApiKeyManager.STT_PROVIDER_CUSTOM,
                displayName = "Custom",
                description = "Any OpenAI-compatible STT endpoint",
                model = customModel,
                baseUrl = customBase.takeIf { it.isNotBlank() },
                configured = customConfigured,
                active = current == ApiKeyManager.STT_PROVIDER_CUSTOM,
                hasKey = hasCustomKey,
                status = if (customConfigured) "Custom endpoint" else "Not configured"
            ),
            futoSttProvider(current)
        )
    }

    private fun futoSttProvider(current: String): SttProviderUiState {
        val status = futoModelManager.status()
        val language = apiKeyManager.getFutoSttLanguage()
        return SttProviderUiState(
            id = ApiKeyManager.STT_PROVIDER_FUTO,
            displayName = "FUTO (on-device)",
            description = "${FutoSttModel.DISPLAY_NAME} · English + French · offline",
            model = if (status.installed) {
                "${FutoSttModel.DISPLAY_NAME} · ${FutoSttLanguage.label(language)}"
            } else {
                FutoSttModel.DISPLAY_NAME
            },
            baseUrl = null,
            configured = status.installed,
            active = current == ApiKeyManager.STT_PROVIDER_FUTO,
            hasKey = false,
            status = if (status.installed) {
                "Downloaded · ${FutoSttLanguage.label(language)} · no network needed"
            } else {
                "Model not downloaded (${FutoSttModel.totalMegabytes} MB)"
            },
            onDevice = true
        )
    }

    /**
     * Provider cards. [installedPiperVoices] is passed in because discovering it
     * needs a disk scan, which must not happen on the main thread.
     */
    private fun buildTtsProviders(
        installedPiperVoices: List<PiperTtsModel.PiperVoice>
    ): List<TtsProviderUiState> {
        val current = apiKeyManager.getTtsProvider()
        val hasTogether = apiKeyManager.hasSttApiKey()
        val customBase = apiKeyManager.getTtsBaseUrlForProvider(ApiKeyManager.TTS_PROVIDER_CUSTOM)
        val customModel = apiKeyManager.getTtsModelForProvider(ApiKeyManager.TTS_PROVIDER_CUSTOM)
        val customConfigured = customBase.isNotBlank() && customModel.isNotBlank()

        return listOf(
            TtsProviderUiState(
                id = ApiKeyManager.TTS_PROVIDER_TOGETHER,
                displayName = "Together",
                description = "Orpheus · uses Together key from STT",
                model = apiKeyManager.getTtsModelForProvider(ApiKeyManager.TTS_PROVIDER_TOGETHER),
                voice = apiKeyManager.getTtsVoiceForProvider(ApiKeyManager.TTS_PROVIDER_TOGETHER),
                baseUrl = null,
                configured = hasTogether,
                active = current == ApiKeyManager.TTS_PROVIDER_TOGETHER,
                onDevice = false,
                hasKey = hasTogether,
                status = if (hasTogether) "Using Together key from Speech-to-Text" else "Together key missing — configure in STT"
            ),
            TtsProviderUiState(
                id = ApiKeyManager.TTS_PROVIDER_CUSTOM,
                displayName = "Custom",
                description = "Any OpenAI-compatible TTS endpoint",
                model = customModel,
                voice = apiKeyManager.getTtsVoiceForProvider(ApiKeyManager.TTS_PROVIDER_CUSTOM),
                baseUrl = customBase.takeIf { it.isNotBlank() },
                configured = customConfigured,
                active = current == ApiKeyManager.TTS_PROVIDER_CUSTOM,
                onDevice = false,
                hasKey = apiKeyManager.getTtsCustomApiKey() != null,
                status = if (customConfigured) "Custom endpoint" else "Not configured"
            ),
            TtsProviderUiState(
                id = ApiKeyManager.TTS_PROVIDER_PIPER,
                displayName = "On-device (Piper)",
                description = "Piper VITS · English + French · free & offline",
                model = piperModelLabel(installedPiperVoices),
                voice = "",
                baseUrl = null,
                configured = installedPiperVoices.isNotEmpty(),
                active = current == ApiKeyManager.TTS_PROVIDER_PIPER,
                onDevice = true,
                hasKey = false,
                status = piperProviderStatus(installedPiperVoices)
            ),
            TtsProviderUiState(
                id = ApiKeyManager.TTS_PROVIDER_ONDEVICE,
                displayName = "On-device",
                description = "Android system TTS · free & offline",
                model = "",
                voice = "",
                baseUrl = null,
                configured = true,
                active = current == ApiKeyManager.TTS_PROVIDER_ONDEVICE,
                onDevice = true,
                hasKey = false,
                status = "On-device · free & offline"
            )
        )
    }

    /** Installed Piper voices as a compact subtitle, e.g. "English (Lessac) + 1 more". */
    private fun piperModelLabel(installed: List<PiperTtsModel.PiperVoice>): String {
        if (installed.isEmpty()) return ""
        val first = installed.first().displayName
        val extra = installed.size - 1
        return if (extra > 0) "$first · $extra more" else first
    }

    private fun piperProviderStatus(installed: List<PiperTtsModel.PiperVoice>): String {
        if (installed.isEmpty()) {
            return "Voices not downloaded (${PiperTtsModel.voices.sumOf { it.sizeMb }} MB)"
        }
        val label = PiperTtsLanguage.label(apiKeyManager.getPiperTtsLanguage())
        val detail = if (installed.size > 1) "English + French" else installed.first().language.label
        return "Downloaded · $detail · $label · no network needed"
    }

    /**
     * Per-voice download state for the Piper card. The installed flags come from
     * the caller's disk scan; downloading/progress/error are projected onto the
     * rows by [projectPiperDownloadProgress], which the download job also uses
     * for live updates.
     */
    private fun buildPiperVoices(
        installedPiperVoices: List<PiperTtsModel.PiperVoice>
    ): List<PiperVoiceUiState> {
        val installedIds = installedPiperVoices.mapTo(HashSet()) { it.id }
        val rows = PiperTtsModel.voices.map { voice ->
            PiperVoiceUiState(
                id = voice.id,
                language = voice.language,
                displayName = voice.displayName,
                detail = voice.detail,
                sizeMb = voice.sizeMb,
                installed = voice.id in installedIds
            )
        }
        return projectPiperDownloadProgress(
            voices = rows,
            downloadingVoiceId = _state.value.piperDownloadingVoiceId,
            progress = _state.value.piperProgress,
            error = _state.value.piperError,
            errorVoiceId = _state.value.piperErrorVoiceId
        )
    }

    fun setPingBeforeReading(enabled: Boolean) {
        apiKeyManager.setPingBeforeReading(enabled)
        _state.value = _state.value.copy(pingBeforeReading = enabled)
    }

    fun setSystemPrompt(prompt: String) {
        apiKeyManager.setSystemPrompt(prompt)
        _state.value = _state.value.copy(systemPrompt = prompt)
    }

    fun resetSystemPrompt() {
        apiKeyManager.resetSystemPrompt()
        _state.value = _state.value.copy(systemPrompt = SystemPrompts.SYSTEM_PROMPT)
    }

    fun setInteractiveVoiceEnabled(enabled: Boolean) {
        apiKeyManager.setInteractiveVoiceEnabled(enabled)
        _state.value = _state.value.copy(interactiveVoiceEnabled = enabled)
    }

    fun setSilenceTimeoutMs(ms: Int) {
        apiKeyManager.setSilenceTimeoutMs(ms)
        _state.value = _state.value.copy(silenceTimeoutMs = ms)
    }

    // ============================================================
    // Wake Word Settings
    // ============================================================

    fun setWakeWordEnabled(enabled: Boolean) {
        apiKeyManager.setWakeWordEnabled(enabled)
        _state.value = _state.value.copy(wakeWordEnabled = enabled)
    }

    // ============================================================
    // Rich Content & Privacy Settings
    // ============================================================

    fun setAutoLoadExternalImagesEnabled(enabled: Boolean) {
        apiKeyManager.setAutoLoadExternalImagesEnabled(enabled)
        _state.update { it.copy(autoLoadExternalImages = enabled) }
    }

    fun setOpenGraphPreviewsEnabled(enabled: Boolean) {
        apiKeyManager.setOpenGraphPreviewsEnabled(enabled)
        _state.update { it.copy(openGraphPreviewsEnabled = enabled) }
    }

    fun setFollowUpPrompt(prompt: String) {
        apiKeyManager.setFollowUpPrompt(prompt)
        _state.value = _state.value.copy(followUpPrompt = prompt)
    }

    fun resetFollowUpPrompt() {
        apiKeyManager.resetFollowUpPrompt()
        _state.value = _state.value.copy(followUpPrompt = SystemPrompts.FOLLOW_UP_PROMPT)
    }

    fun showDeleteAllAudioDialog() {
        _state.value = _state.value.copy(showDeleteAllAudioDialog = true)
    }

    fun dismissDeleteAllAudioDialog() {
        _state.value = _state.value.copy(showDeleteAllAudioDialog = false)
    }

    fun confirmDeleteAllAudio() {
        viewModelScope.launch(Dispatchers.IO) {
            // Delete all audio files referenced in QA pairs
            val audioPaths = database.conversationDao().getAllAudioPaths()
            for (pathsString in audioPaths) {
                pathsString.split(",").forEach { path ->
                    File(path.trim()).delete()
                }
            }
            // Also delete the audio directory contents
            val audioDir = File(getApplication<Application>().filesDir, "audio")
            audioDir.deleteRecursively()

            // Clear audio path references from all QA pairs
            database.conversationDao().clearAllAudioPaths()

            withContext(Dispatchers.Main) {
                _state.value = _state.value.copy(
                    showDeleteAllAudioDialog = false,
                    audioStorageSizeMb = 0
                )
            }
        }
    }

    fun showClearHistoryDialog() {
        _state.value = _state.value.copy(showClearHistoryDialog = true)
    }

    fun dismissClearHistoryDialog() {
        _state.value = _state.value.copy(showClearHistoryDialog = false)
    }

    fun confirmClearHistory() {
        lastHistoryMutationJob = viewModelScope.launch(ioDispatcher) {
            // Delete all audio files
            val audioPaths = database.conversationDao().getAllAudioPaths()
            for (pathsString in audioPaths) {
                pathsString.split(",").forEach { path ->
                    File(path.trim()).delete()
                }
            }
            // Also delete the audio directory contents and saved conversation media
            val audioDir = File(getApplication<Application>().filesDir, "audio")
            audioDir.deleteRecursively()
            MediaStorage(getApplication()).deleteAllMedia()

            database.conversationDao().clearAll()

            withContext(Dispatchers.Main) {
                _state.value = _state.value.copy(
                    showClearHistoryDialog = false,
                    audioStorageSizeMb = 0,
                    conversationCount = 0
                )
            }
        }
    }

    fun deleteConversationAudioOnly(conversationId: Long) {
        lastHistoryMutationJob = viewModelScope.launch(ioDispatcher) {
            val audioPaths = database.conversationDao().getAudioPathsForConversation(conversationId)
            for (pathsString in audioPaths) {
                pathsString.split(",").forEach { path ->
                    File(path.trim()).delete()
                }
            }
            val qaPairs = database.conversationDao().getQAPairsForConversationOnce(conversationId)
            for (pair in qaPairs) {
                database.conversationDao().clearAudioForQAPair(pair.id)
            }
            withContext(Dispatchers.Main) {
                refreshState()
            }
        }
    }

    fun deleteConversation(conversationId: Long) {
        lastHistoryMutationJob = viewModelScope.launch(ioDispatcher) {
            val audioPaths = database.conversationDao().getAudioPathsForConversation(conversationId)
            for (pathsString in audioPaths) {
                pathsString.split(",").forEach { path ->
                    File(path.trim()).delete()
                }
            }
            MediaStorage(getApplication()).deleteConversationMedia(conversationId)
            database.conversationDao().deleteConversation(conversationId)
            withContext(Dispatchers.Main) {
                refreshState()
            }
        }
    }

    // ============================================================
    // STT (Speech-to-Text) Provider
    // ============================================================

    fun saveSttApiKey(key: String) {
        if (key.isBlank()) return
        apiKeyManager.saveSttApiKey(key)
        _state.value = _state.value.copy(hasSttApiKey = true, sttKeySaved = true)
        refreshSpeechProviders()
    }

    fun deleteSttApiKey() {
        apiKeyManager.deleteSttApiKey()
        _state.value = _state.value.copy(hasSttApiKey = false, sttKeySaved = false)
        refreshSpeechProviders()
    }

    fun saveSttCustomApiKey(key: String) {
        if (key.isBlank()) return
        apiKeyManager.saveSttCustomApiKey(key)
        _state.value = _state.value.copy(hasSttCustomApiKey = true, sttKeySaved = true)
        refreshSpeechProviders()
    }

    fun deleteSttCustomApiKey() {
        apiKeyManager.deleteSttCustomApiKey()
        _state.value = _state.value.copy(hasSttCustomApiKey = false, sttKeySaved = false)
        refreshSpeechProviders()
    }

    fun setSttProvider(id: String) {
        apiKeyManager.setSttProvider(id)
        if (id != ApiKeyManager.STT_PROVIDER_FUTO) {
            // Free the ~650 MB on-device model when it is no longer selected.
            FutoSttEngine.releaseShared()
        }
        refreshState()
    }

    fun setSttModel(model: String) {
        apiKeyManager.setSttModel(model)
        _state.value = _state.value.copy(sttModel = model)
        refreshSpeechProviders()
    }

    fun setSttBaseUrl(url: String) {
        apiKeyManager.setSttBaseUrl(url)
        _state.value = _state.value.copy(sttBaseUrl = url)
        refreshSpeechProviders()
    }

    fun setFutoSttLanguage(language: String) {
        apiKeyManager.setFutoSttLanguage(language)
        _state.value = _state.value.copy(futoSttLanguage = language)
        refreshSpeechProviders()
    }

    fun downloadFutoSttModel() {
        if (_state.value.futoModelDownloading || _state.value.futoModelImporting) return
        futoDownloadJob?.cancel()
        FutoSttEngine.releaseShared()
        _state.value = _state.value.copy(
            futoModelDownloading = true,
            futoModelImporting = false,
            futoModelError = null,
            futoModelProgress = 0f
        )
        futoDownloadJob = viewModelScope.launch {
            try {
                withContext(Dispatchers.IO) {
                    futoModelManager.download { done, total ->
                        _state.value = _state.value.copy(
                            futoModelProgress = if (total > 0) {
                                (done.toFloat() / total.toFloat()).coerceIn(0f, 1f)
                            } else {
                                0f
                            },
                            futoModelTotalMb = total / (1024L * 1024L)
                        )
                    }
                }
                _state.value = _state.value.copy(
                    futoModelDownloading = false,
                    futoModelImporting = false,
                    futoModelInstalled = true,
                    futoModelProgress = 1f,
                    futoModelError = null
                )
            } catch (e: CancellationException) {
                _state.value = _state.value.copy(
                    futoModelDownloading = false,
                    futoModelImporting = false
                )
                throw e
            } catch (e: Exception) {
                _state.value = _state.value.copy(
                    futoModelDownloading = false,
                    futoModelImporting = false,
                    futoModelError = e.message ?: "Model download failed"
                )
            } finally {
                refreshSpeechProviders()
            }
        }
    }

    fun importFutoSttModel(treeUri: Uri) {
        if (_state.value.futoModelDownloading || _state.value.futoModelImporting) return
        futoDownloadJob?.cancel()
        FutoSttEngine.releaseShared()
        _state.value = _state.value.copy(
            futoModelDownloading = false,
            futoModelImporting = true,
            futoModelError = null,
            futoModelProgress = 0f
        )
        futoDownloadJob = viewModelScope.launch {
            try {
                withContext(Dispatchers.IO) {
                    futoModelManager.importFromFolder(treeUri) { done, total ->
                        _state.value = _state.value.copy(
                            futoModelProgress = if (total > 0) {
                                (done.toFloat() / total.toFloat()).coerceIn(0f, 1f)
                            } else {
                                0f
                            }
                        )
                    }
                }
                _state.value = _state.value.copy(
                    futoModelDownloading = false,
                    futoModelImporting = false,
                    futoModelInstalled = true,
                    futoModelProgress = 1f,
                    futoModelError = null
                )
            } catch (e: CancellationException) {
                _state.value = _state.value.copy(
                    futoModelDownloading = false,
                    futoModelImporting = false
                )
                throw e
            } catch (e: Exception) {
                _state.value = _state.value.copy(
                    futoModelDownloading = false,
                    futoModelImporting = false,
                    futoModelError = e.message ?: "Model import failed"
                )
            } finally {
                refreshSpeechProviders()
            }
        }
    }

    fun deleteFutoSttModel() {
        // The UI only offers delete when idle; ignore spurious calls mid-download
        // so an in-flight write cannot race with directory deletion.
        if (_state.value.futoModelDownloading || _state.value.futoModelImporting) return
        futoDownloadJob?.cancel()
        futoDownloadJob = null
        FutoSttEngine.releaseShared()
        futoModelManager.delete()
        _state.value = _state.value.copy(
            futoModelInstalled = false,
            futoModelDownloading = false,
            futoModelImporting = false,
            futoModelProgress = 0f,
            futoModelError = null
        )
        refreshSpeechProviders()
    }

    fun cancelFutoSttDownload() {
        val job = futoDownloadJob ?: return
        futoDownloadJob = null
        viewModelScope.launch {
            job.cancelAndJoin()
            _state.value = _state.value.copy(
                futoModelDownloading = false,
                futoModelImporting = false,
                futoModelProgress = futoModelManager.status().progress,
                futoModelError = null
            )
            refreshSpeechProviders()
        }
    }

    // ============================================================
    // TTS (Text-to-Speech) Provider
    // ============================================================

    fun setTtsProvider(id: String) {
        apiKeyManager.setTtsProvider(id)
        if (id != ApiKeyManager.TTS_PROVIDER_PIPER) {
            // Free the loaded Piper voice when it is no longer selected.
            PiperTtsSynthesizer.releaseShared()
        }
        refreshState()
    }

    fun setTtsModel(model: String) {
        apiKeyManager.setTtsModel(model)
        _state.value = _state.value.copy(ttsModel = model)
        refreshSpeechProviders()
    }

    fun setTtsVoice(voice: String) {
        apiKeyManager.setTtsVoice(voice)
        _state.value = _state.value.copy(ttsVoice = voice)
        refreshSpeechProviders()
    }

    fun setTtsBaseUrl(url: String) {
        apiKeyManager.setTtsBaseUrl(url)
        _state.value = _state.value.copy(ttsBaseUrl = url)
        refreshSpeechProviders()
    }

    fun saveTtsCustomApiKey(key: String) {
        if (key.isBlank()) return
        apiKeyManager.saveTtsCustomApiKey(key)
        _state.value = _state.value.copy(hasTtsCustomApiKey = true, ttsKeySaved = true)
        refreshSpeechProviders()
    }

    fun deleteTtsCustomApiKey() {
        apiKeyManager.deleteTtsCustomApiKey()
        _state.value = _state.value.copy(hasTtsCustomApiKey = false, ttsKeySaved = false)
        refreshSpeechProviders()
    }

    /**
     * Deletes a TTS provider entry (issue #22). What gets cleared per provider
     * and the active-provider fallback are handled in
     * [ApiKeyManager.deleteTtsProvider]; shared LLM/STT keys are never touched.
     *
     * Deleting the Piper provider also removes its downloaded voices (issue #17)
     * and frees the loaded native engine; the active provider then falls back to
     * the next configured entry (usually On-device).
     */
    fun deleteTtsProvider(id: String) {
        if (id == ApiKeyManager.TTS_PROVIDER_PIPER) {
            val downloadJob = piperDownloadJob
            piperDownloadJob = null
            PiperTtsSynthesizer.releaseShared()
            _state.value = _state.value.copy(
                piperDownloadingVoiceId = null,
                piperProgress = 0f,
                piperError = null,
                piperErrorVoiceId = null
            )
            viewModelScope.launch {
                // Cancel-and-join first: a download still writing would recreate
                // voice files after deleteAll() removed the model directory.
                // NonCancellable so closing the screen mid-delete still empties
                // the voices *and* clears the selected provider — the two must
                // never diverge.
                withContext(NonCancellable + Dispatchers.IO) {
                    downloadJob?.cancelAndJoin()
                    piperModelManager.deleteAll()
                    apiKeyManager.deleteTtsProvider(id)
                }
                refreshState()
            }
            return
        }
        apiKeyManager.deleteTtsProvider(id)
        refreshState()
    }

    // ============================================================
    // On-device Piper voices (issue #17)
    // ============================================================

    fun setPiperTtsLanguage(language: String) {
        apiKeyManager.setPiperTtsLanguage(language)
        PiperTtsSynthesizer.releaseShared()
        _state.value = _state.value.copy(piperTtsLanguage = language)
        refreshSpeechProviders()
    }

    fun downloadPiperVoice(voiceId: String) {
        if (_state.value.piperDownloadingVoiceId != null) return
        piperDownloadJob?.cancel()
        PiperTtsSynthesizer.releaseShared()
        // Before the first disk scan lands the rows are empty; start from the
        // catalog so the card can render progress and the cancel button.
        val rows = _state.value.piperVoices.ifEmpty { buildPiperVoices(emptyList()) }
        _state.value = _state.value.copy(
            piperDownloadingVoiceId = voiceId,
            piperProgress = 0f,
            piperError = null,
            piperErrorVoiceId = null,
            // The card reads downloading/progress from [SettingsState.piperVoices],
            // so project the transfer onto the rows immediately.
            piperVoices = projectPiperDownloadProgress(
                rows,
                downloadingVoiceId = voiceId,
                progress = 0f
            )
        )
        piperDownloadJob = viewModelScope.launch {
            var lastProjected = -1f
            var lastProjectedAtMs = 0L
            try {
                withContext(Dispatchers.IO) {
                    piperModelManager.downloadVoice(voiceId) { done, total ->
                        val progress = if (total > 0) {
                            (done.toFloat() / total.toFloat()).coerceIn(0f, 1f)
                        } else {
                            0f
                        }
                        // Throttle to 1 % / 100 ms so recomposition stays smooth.
                        val nowMs = System.nanoTime() / 1_000_000L
                        val due = progress >= 1f ||
                            progress - lastProjected >= PROGRESS_STEP ||
                            nowMs - lastProjectedAtMs >= PROGRESS_INTERVAL_MS
                        if (!due) return@downloadVoice
                        lastProjected = progress
                        lastProjectedAtMs = nowMs
                        _state.value = _state.value.copy(
                            piperProgress = progress,
                            piperVoices = projectPiperDownloadProgress(
                                _state.value.piperVoices,
                                downloadingVoiceId = voiceId,
                                progress = progress
                            )
                        )
                    }
                }
                _state.value = _state.value.copy(
                    piperDownloadingVoiceId = null,
                    piperProgress = 1f,
                    piperError = null,
                    piperErrorVoiceId = null,
                    // Mark it installed right away so the row does not flash back
                    // to "Download" before the refresh below lands.
                    piperVoices = projectPiperDownloadProgress(
                        _state.value.piperVoices,
                        downloadingVoiceId = null,
                        progress = 1f,
                        installedVoiceId = voiceId
                    )
                )
            } catch (e: CancellationException) {
                _state.value = _state.value.copy(
                    piperDownloadingVoiceId = null,
                    piperProgress = 0f,
                    piperVoices = projectPiperDownloadProgress(
                        _state.value.piperVoices,
                        downloadingVoiceId = null,
                        progress = 0f
                    )
                )
                throw e
            } catch (e: Exception) {
                val message = e.message ?: "Voice download failed"
                _state.value = _state.value.copy(
                    piperDownloadingVoiceId = null,
                    piperError = message,
                    piperErrorVoiceId = voiceId,
                    piperVoices = projectPiperDownloadProgress(
                        _state.value.piperVoices,
                        downloadingVoiceId = null,
                        progress = 0f,
                        error = message,
                        errorVoiceId = voiceId
                    )
                )
            } finally {
                refreshSpeechProviders()
            }
        }
    }

    fun cancelPiperDownload() {
        val job = piperDownloadJob ?: return
        piperDownloadJob = null
        viewModelScope.launch {
            job.cancelAndJoin()
            _state.value = _state.value.copy(
                piperDownloadingVoiceId = null,
                piperProgress = 0f,
                piperError = null,
                piperErrorVoiceId = null,
                piperVoices = projectPiperDownloadProgress(
                    _state.value.piperVoices,
                    downloadingVoiceId = null,
                    progress = 0f
                )
            )
            refreshSpeechProviders()
        }
    }

    fun deletePiperVoice(voiceId: String) {
        // The UI only offers delete when idle; ignore spurious calls mid-download
        // so an in-flight write cannot race with directory deletion.
        if (_state.value.piperDownloadingVoiceId != null) return
        PiperTtsSynthesizer.releaseShared()
        _state.value = _state.value.copy(
            piperError = null,
            piperErrorVoiceId = null
        )
        viewModelScope.launch {
            withContext(Dispatchers.IO) { piperModelManager.deleteVoice(voiceId) }
            refreshSpeechProviders()
        }
    }

    /**
     * Rebuilds the STT/TTS cards. Discovering installed Piper voices reads the
     * filesystem, so the scan runs on [Dispatchers.IO] and only the state update
     * stays on the main thread.
     */
    private fun refreshSpeechProviders() {
        viewModelScope.launch {
            val installedPiperVoices = withContext(Dispatchers.IO) {
                piperModelManager.installedVoices()
            }
            _state.value = _state.value.copy(
                sttProviders = buildSttProviders(),
                ttsProviders = buildTtsProviders(installedPiperVoices),
                piperVoices = buildPiperVoices(installedPiperVoices)
            )
        }
    }

    // ============================================================
    // Tools (plugins for OpenAI-compatible models)
    // ============================================================

    private fun buildToolsSettingsState(): ToolsSettingsState =
        toolConfigManager.snapshot().copy(mcpServers = mcpConfigManager.toUiStates())

    private fun refreshTools() {
        toolsVersion.incrementAndGet()
        val updated = buildToolsSettingsState()
        _state.update { it.copy(tools = updated) }
    }

    fun setBraveSearchEnabled(enabled: Boolean) {
        toolConfigManager.setPluginEnabled(ToolConfigManager.PLUGIN_BRAVE_SEARCH, enabled)
        refreshTools()
    }

    /** Stores the Brave Search API key encrypted; blank keys are ignored. */
    fun saveBraveApiKey(key: String) {
        if (key.isBlank()) return
        toolConfigManager.saveBraveApiKey(key)
        refreshTools()
    }

    fun deleteBraveApiKey() {
        toolConfigManager.deleteBraveApiKey()
        refreshTools()
    }

    /** Delay between consecutive Brave searches; clamped to 0..10000 ms by the manager. */
    fun setBraveMinIntervalMs(intervalMs: Int) {
        toolConfigManager.setBraveMinIntervalMs(intervalMs)
        refreshTools()
    }

    fun setHttpRequestEnabled(enabled: Boolean) {
        toolConfigManager.setPluginEnabled(ToolConfigManager.PLUGIN_HTTP_REQUEST, enabled)
        refreshTools()
    }

    fun setMemorySearchEnabled(enabled: Boolean) {
        toolConfigManager.setPluginEnabled(ToolConfigManager.PLUGIN_MEMORY, enabled)
        refreshTools()
    }

    fun setHttpWritePolicy(policy: HttpWritePolicy) {
        toolConfigManager.setHttpWritePolicy(policy)
        refreshTools()
    }

    /** Persists the per-prompt tool-call budget; [ToolConfigManager] clamps it to 1..50. */
    fun setMaxToolCalls(value: Int) {
        toolConfigManager.setMaxToolCalls(value)
        refreshTools()
    }

    /**
     * Persists the tool-safety preamble as typed (blank resets it to the default). The state
     * mirrors the raw text so typing stays responsive, like [setSystemPrompt].
     */
    fun setToolSafetyPrompt(prompt: String) {
        toolsVersion.incrementAndGet()
        toolConfigManager.setToolSafetyPrompt(prompt)
        _state.update { current ->
            current.copy(tools = current.tools.copy(toolSafetyPrompt = prompt))
        }
    }

    fun resetToolSafetyPrompt() {
        toolConfigManager.resetToolSafetyPrompt()
        refreshTools()
    }

    fun removeAllowedWriteHost(host: String) {
        toolConfigManager.removeAllowedWriteHost(host)
        refreshTools()
    }

    fun resetAllowedWriteHosts() {
        toolConfigManager.clearAllowedWriteHosts()
        refreshTools()
    }

    /** Adds a host auth profile; the header value goes to EncryptedSharedPreferences. */
    fun saveHostAuthProfile(host: String, headerName: String, headerValue: String) {
        if (host.isBlank() || headerName.isBlank() || headerValue.isBlank()) return
        toolConfigManager.saveHostAuthProfile(
            HostAuthProfile(
                id = UUID.randomUUID().toString(),
                host = host.trim(),
                headerName = headerName.trim(),
                headerValue = headerValue
            )
        )
        refreshTools()
    }

    fun deleteHostAuthProfile(id: String) {
        toolConfigManager.deleteHostAuthProfile(id)
        refreshTools()
    }

    // ============================================================
    // External MCP servers (issue #26)
    // ============================================================

    /** Clears transient discovery state and cancels any in-flight dialog probe. */
    fun resetMcpDiscoveryState() {
        mcpDiscoveryJob?.cancel()
        mcpDiscoveryJob = null
        _state.update { it.copy(mcpDiscoveryState = McpDiscoveryUiState.Idle) }
    }

    /**
     * Runs live MCP `initialize` + `tools/list` discovery against the dialog's current form
     * inputs. When [secretInput] is blank for an existing server (and [useSavedSecretIfBlank] is
     * true), looks up the encrypted secret directly from [mcpConfigManager] without ever copying
     * the secret into UI state.
     */
    fun testAndDiscoverMcpServer(
        serverId: String?,
        endpointUrl: String,
        authType: McpAuthType,
        customHeaderName: String,
        secretInput: String,
        useSavedSecretIfBlank: Boolean = true
    ): Job {
        mcpDiscoveryJob?.cancel()
        _state.update { it.copy(mcpDiscoveryState = McpDiscoveryUiState.Testing) }
        val job = viewModelScope.launch(start = CoroutineStart.LAZY) {
            val self = coroutineContext[Job]
            try {
                val result = withContext(ioDispatcher) {
                    val effectiveSecret = when {
                        authType == McpAuthType.NONE -> null
                        secretInput.isNotBlank() -> secretInput.trim()
                        useSavedSecretIfBlank && !serverId.isNullOrBlank() ->
                            mcpConfigManager.getSecret(serverId)
                        else -> null
                    }
                    val probeConfig = McpServerConfig(
                        id = serverId?.takeIf { it.isNotBlank() } ?: MCP_DISCOVERY_PROBE_ID,
                        displayName = "",
                        endpointUrl = endpointUrl.trim(),
                        authType = authType,
                        customHeaderName = if (authType == McpAuthType.CUSTOM_HEADER) {
                            customHeaderName.trim()
                        } else {
                            ""
                        }
                    )
                    mcpTransport.discover(probeConfig, effectiveSecret)
                }
                if (mcpDiscoveryJob === self) {
                    val nextState = when (result) {
                        is McpDiscoveryResult.Success -> McpDiscoveryUiState.Success(
                            serverInfo = result.serverInfo,
                            tools = result.tools,
                            truncated = result.truncated
                        )
                        is McpDiscoveryResult.Error -> McpDiscoveryUiState.Error(result.message)
                    }
                    _state.update { it.copy(mcpDiscoveryState = nextState) }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (mcpDiscoveryJob === self) {
                    _state.update {
                        it.copy(
                            mcpDiscoveryState = McpDiscoveryUiState.Error(
                                e.message ?: "MCP discovery failed"
                            )
                        )
                    }
                }
            }
        }
        mcpDiscoveryJob = job
        job.start()
        return job
    }

    /**
     * Re-discovers tools for an already-saved MCP server, persisting either the refreshed catalog
     * or the sync error and tracking per-server busy state in [SettingsState.mcpRefreshingServerIds].
     */
    fun refreshMcpServerTools(serverId: String): Job {
        mcpRefreshJobs.remove(serverId)?.cancel()
        _state.update { it.copy(mcpRefreshingServerIds = it.mcpRefreshingServerIds + serverId) }
        val job = viewModelScope.launch(start = CoroutineStart.LAZY) {
            val self = coroutineContext[Job]!!
            try {
                withContext(ioDispatcher) {
                    val server = mcpConfigManager.getServer(serverId) ?: return@withContext
                    // Bound identity of the config this refresh was started against.
                    val endpointUrl = server.endpointUrl
                    val secret = mcpConfigManager.getSecret(serverId)
                    when (val result = mcpTransport.discover(server, secret)) {
                        is McpDiscoveryResult.Success -> {
                            // Guard against a save/delete that landed while discovery ran:
                            // never persist a catalog discovered against a stale endpoint or
                            // an abandoned refresh job.
                            if (!isCurrentMcpRefresh(serverId, self, endpointUrl)) return@withContext
                            mcpConfigManager.updateDiscoveredTools(serverId, result.tools, clock())
                        }
                        is McpDiscoveryResult.Error -> {
                            if (!isCurrentMcpRefresh(serverId, self, endpointUrl)) return@withContext
                            mcpConfigManager.recordSyncError(serverId, result.message)
                        }
                    }
                }
                if (!isCurrentMcpRefresh(serverId, self)) return@launch
                if (mcpRefreshJobs.remove(serverId, self)) {
                    toolsVersion.incrementAndGet()
                    _state.update { current ->
                        current.copy(
                            tools = current.tools.copy(mcpServers = mcpConfigManager.toUiStates()),
                            mcpRefreshingServerIds = current.mcpRefreshingServerIds - serverId
                        )
                    }
                }
            } catch (e: CancellationException) {
                if (mcpRefreshJobs.remove(serverId, self)) {
                    _state.update { current ->
                        current.copy(mcpRefreshingServerIds = current.mcpRefreshingServerIds - serverId)
                    }
                }
                throw e
            } catch (e: Exception) {
                if (isCurrentMcpRefresh(serverId, self)) {
                    withContext(ioDispatcher) {
                        mcpConfigManager.recordSyncError(
                            serverId,
                            e.message ?: "MCP discovery failed"
                        )
                    }
                }
                if (mcpRefreshJobs.remove(serverId, self)) {
                    toolsVersion.incrementAndGet()
                    _state.update { current ->
                        current.copy(
                            tools = current.tools.copy(mcpServers = mcpConfigManager.toUiStates()),
                            mcpRefreshingServerIds = current.mcpRefreshingServerIds - serverId
                        )
                    }
                }
            }
        }
        mcpRefreshJobs[serverId] = job
        job.start()
        return job
    }

    /**
     * True when [self] is still the tracked refresh job for [serverId], has not been cancelled,
     * and (when [endpointUrl] is supplied) the persisted server still points at the same endpoint
     * the discovery ran against. Used to block stale catalog/error writes from abandoned refreshes.
     */
    private fun isCurrentMcpRefresh(serverId: String, self: Job, endpointUrl: String? = null): Boolean =
        self.isActive &&
            mcpRefreshJobs[serverId] === self &&
            (endpointUrl == null || mcpConfigManager.getServer(serverId)?.endpointUrl == endpointUrl)

    /**
     * Creates or updates an MCP server. Persists freshly discovered tools & timestamp when
     * provided by the dialog, invalidates any stale session off the main thread when endpoint or
     * auth changed, and atomically refreshes UI state.
     */
    fun saveMcpServer(draft: McpServerDraft): McpServerConfig? {
        val trimmedName = draft.displayName.trim()
        val trimmedUrl = draft.endpointUrl.trim()
        val parsedUrl = trimmedUrl.toHttpUrlOrNull()
        val trimmedHeader = if (draft.authType == McpAuthType.CUSTOM_HEADER) {
            draft.customHeaderName.trim()
        } else {
            ""
        }
        if (trimmedName.isEmpty()) return null
        if (parsedUrl == null || parsedUrl.scheme !in ALLOWED_MCP_SCHEMES) return null
        if (draft.authType == McpAuthType.CUSTOM_HEADER && trimmedHeader.isEmpty()) return null

        val existing = draft.serverId?.takeIf { it.isNotBlank() }?.let { mcpConfigManager.getServer(it) }
        val effectiveSecretUpdate = if (draft.authType == McpAuthType.NONE) {
            SecretUpdate.Clear
        } else {
            draft.secretUpdate
        }
        val endpointChanged = existing != null && existing.endpointUrl != trimmedUrl
        val connectionChanged = existing != null && (
            endpointChanged ||
                existing.authType != draft.authType ||
                existing.customHeaderName != trimmedHeader ||
                effectiveSecretUpdate !is SecretUpdate.KeepExisting
        )

        val discoveredTools: List<McpToolDescriptor>
        val lastSyncedAt: Long?
        val lastSyncError: String?
        val disabledTools: Set<String>
        val alwaysAllowedTools: Set<String>
        if (draft.discoveredTools != null) {
            discoveredTools = draft.discoveredTools.toList()
            lastSyncedAt = clock()
            lastSyncError = null
            val validNames = discoveredTools.mapTo(HashSet()) { it.name }
            disabledTools = draft.disabledTools.filterTo(LinkedHashSet()) { it in validNames }
            alwaysAllowedTools = if (endpointChanged || draft.clearAlwaysAllowedTools || existing == null) {
                emptySet()
            } else {
                existing.alwaysAllowedTools.filterTo(LinkedHashSet()) { it in validNames }
            }
        } else if (endpointChanged) {
            discoveredTools = emptyList()
            lastSyncedAt = null
            lastSyncError = null
            disabledTools = emptySet()
            alwaysAllowedTools = emptySet()
        } else if (existing != null) {
            discoveredTools = existing.discoveredTools
            lastSyncedAt = existing.lastSyncedAt
            lastSyncError = existing.lastSyncError
            val validNames = discoveredTools.mapTo(HashSet()) { it.name }
            disabledTools = draft.disabledTools.filterTo(LinkedHashSet()) { it in validNames }
            alwaysAllowedTools = if (draft.clearAlwaysAllowedTools) {
                emptySet()
            } else {
                existing.alwaysAllowedTools
            }
        } else {
            discoveredTools = emptyList()
            lastSyncedAt = null
            lastSyncError = null
            disabledTools = emptySet()
            alwaysAllowedTools = emptySet()
        }

        // Any in-flight refresh for this server was started against the now-stale config
        // (old endpoint/auth, or a catalog the dialog is about to replace). Cancel it *before*
        // persisting so it can neither overwrite the new config nor keep a spinner alive.
        val cancelsRefresh = existing != null && (
            connectionChanged || draft.discoveredTools != null
        )
        if (cancelsRefresh) {
            mcpRefreshJobs.remove(existing!!.id)?.cancel()
        }

        val config = McpServerConfig(
            id = existing?.id ?: "",
            displayName = trimmedName,
            endpointUrl = trimmedUrl,
            enabled = existing?.enabled ?: true,
            authType = draft.authType,
            customHeaderName = trimmedHeader,
            approvalPolicy = draft.approvalPolicy,
            discoveredTools = discoveredTools,
            disabledTools = disabledTools,
            alwaysAllowedTools = alwaysAllowedTools,
            lastSyncedAt = lastSyncedAt,
            lastSyncError = lastSyncError
        )
        val saved = mcpConfigManager.saveServer(config, effectiveSecretUpdate)

        if (connectionChanged) {
            lastSessionCloseJob = launchCloseMcpSession(saved.id)
        }

        mcpDiscoveryJob?.cancel()
        mcpDiscoveryJob = null
        toolsVersion.incrementAndGet()
        _state.update { current ->
            current.copy(
                tools = current.tools.copy(mcpServers = mcpConfigManager.toUiStates()),
                mcpDiscoveryState = McpDiscoveryUiState.Idle,
                mcpRefreshingServerIds = if (cancelsRefresh) {
                    current.mcpRefreshingServerIds - saved.id
                } else {
                    current.mcpRefreshingServerIds
                }
            )
        }
        return saved
    }

    fun deleteMcpServer(serverId: String) {
        mcpRefreshJobs.remove(serverId)?.cancel()
        mcpConfigManager.deleteServer(serverId)
        lastSessionCloseJob = launchCloseMcpSession(serverId)
        toolsVersion.incrementAndGet()
        _state.update { current ->
            current.copy(
                tools = current.tools.copy(mcpServers = mcpConfigManager.toUiStates()),
                mcpRefreshingServerIds = current.mcpRefreshingServerIds - serverId
            )
        }
    }

    fun setMcpServerEnabled(serverId: String, enabled: Boolean) {
        mcpConfigManager.setServerEnabled(serverId, enabled)
        refreshTools()
    }

    fun setMcpToolEnabled(serverId: String, toolName: String, enabled: Boolean) {
        mcpConfigManager.setToolEnabled(serverId, toolName, enabled)
        refreshTools()
    }

    fun clearMcpAlwaysAllowedTools(serverId: String) {
        mcpConfigManager.clearAlwaysAllowedTools(serverId)
        refreshTools()
    }

    private fun launchCloseMcpSession(serverId: String): Job =
        viewModelScope.launch(ioDispatcher) {
            try {
                mcpTransport.closeSession(serverId)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Best-effort MCP session close failed for $serverId: ${e.javaClass.simpleName}")
            }
        }

    override fun onCleared() {
        super.onCleared()
        mcpDiscoveryJob?.cancel()
        mcpDiscoveryJob = null
        mcpRefreshJobs.values.forEach { it.cancel() }
        mcpRefreshJobs.clear()
        // Best-effort MCP session teardown off the main thread in a short bounded scope.
        val transport = mcpTransport
        val cleanupJob = SupervisorJob()
        lastCleanupJob = CoroutineScope(cleanupJob + ioDispatcher).launch {
            try {
                withTimeoutOrNull(MCP_SESSION_CLOSE_TIMEOUT_MS) {
                    transport.closeAllSessions()
                }
            } catch (_: Exception) {
                // Best-effort teardown; never crash on unreachable servers.
            } finally {
                cleanupJob.cancel()
            }
        }
    }

    private fun calculateAudioStorageSize(): Long {
        val audioDir = File(getApplication<Application>().filesDir, "audio")
        if (!audioDir.exists()) return 0
        var totalBytes = 0L
        audioDir.walkTopDown().forEach { file ->
            if (file.isFile) totalBytes += file.length()
        }
        return totalBytes / (1024 * 1024) // Convert to MB
    }

    private companion object {
        const val TAG = "SettingsViewModel"

        /** Project a Piper download progress update after at least +1 %. */
        const val PROGRESS_STEP = 0.01f

        /** …or after this much time has passed, whichever comes first. */
        const val PROGRESS_INTERVAL_MS = 100L

        const val MCP_DISCOVERY_PROBE_ID = "__mcp_discovery_probe__"
        const val MCP_SESSION_CLOSE_TIMEOUT_MS = 3_000L
        val ALLOWED_MCP_SCHEMES = setOf("http", "https")
    }
}
