package com.slothspeak.ui.screens

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.Memory
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.RadioButton
import androidx.compose.material3.RadioButtonDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import com.slothspeak.config.SystemPrompts
import com.slothspeak.data.ApiKeyManager
import com.slothspeak.ui.theme.ErrorRed
import com.slothspeak.ui.theme.AccentGreen
import com.slothspeak.ui.theme.TextSecondary
import com.slothspeak.viewmodel.SettingsViewModel

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(
    viewModel: SettingsViewModel,
    onBack: () -> Unit,
    onNavigateToMemory: () -> Unit
) {
    val state by viewModel.state.collectAsState()
    val uriHandler = LocalUriHandler.current
    var systemPromptsExpanded by remember { mutableStateOf(false) }
    var showLicensesDialog by remember { mutableStateOf(false) }
    var showLicenseDialog by remember { mutableStateOf(false) }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            TopAppBar(
                title = { Text("Settings", style = MaterialTheme.typography.headlineMedium) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(
                            Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = "Back",
                            tint = AccentGreen
                        )
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.background
                )
            )
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .padding(horizontal = 16.dp)
                .verticalScroll(rememberScrollState())
        ) {
            // LLM comes first: configured models, active model, thinking.
            LlmSettingsSection(
                providers = state.llmProviders,
                compatProviders = state.compatProviders,
                onActivate = { viewModel.activateLlmProvider(it) },
                onSaveCompat = { config, key -> viewModel.saveCompatProvider(config, key) },
                onDeleteCompat = { viewModel.deleteCompatProvider(it) },
                onSetThinking = { provider, enabled, level ->
                    viewModel.setLlmThinking(provider, enabled, level)
                },
                onFindSavedKey = { target -> viewModel.findSavedApiKey(target) },
                onFetchModels = { baseUrl, providerId, apiKey ->
                    viewModel.fetchCompatModels(baseUrl, providerId, apiKey)
                }
            )

            Spacer(modifier = Modifier.height(24.dp))

            // Tools: plugins (Brave Search, HTTP request, Memory, External MCP) for OpenAI-compatible models.
            ToolsSettingsSection(
                state = state.tools,
                onToggleBraveSearch = { viewModel.setBraveSearchEnabled(it) },
                onSaveBraveApiKey = { viewModel.saveBraveApiKey(it) },
                onDeleteBraveApiKey = { viewModel.deleteBraveApiKey() },
                onSetBraveMinIntervalMs = { viewModel.setBraveMinIntervalMs(it) },
                onToggleHttpRequest = { viewModel.setHttpRequestEnabled(it) },
                onToggleMemorySearch = { viewModel.setMemorySearchEnabled(it) },
                onSetHttpWritePolicy = { viewModel.setHttpWritePolicy(it) },
                onRemoveAllowedWriteHost = { viewModel.removeAllowedWriteHost(it) },
                onResetAllowedWriteHosts = { viewModel.resetAllowedWriteHosts() },
                onSaveHostAuthProfile = { host, headerName, headerValue ->
                    viewModel.saveHostAuthProfile(host, headerName, headerValue)
                },
                onDeleteHostAuthProfile = { viewModel.deleteHostAuthProfile(it) },
                onSetMaxToolCalls = { viewModel.setMaxToolCalls(it) },
                onSetToolSafetyPrompt = { viewModel.setToolSafetyPrompt(it) },
                onResetToolSafetyPrompt = { viewModel.resetToolSafetyPrompt() },
                mcpDiscoveryState = state.mcpDiscoveryState,
                mcpRefreshingServerIds = state.mcpRefreshingServerIds,
                onTestAndDiscoverMcpServer = { serverId, endpointUrl, authType, customHeaderName, secretInput, useSavedSecretIfBlank ->
                    viewModel.testAndDiscoverMcpServer(
                        serverId = serverId,
                        endpointUrl = endpointUrl,
                        authType = authType,
                        customHeaderName = customHeaderName,
                        secretInput = secretInput,
                        useSavedSecretIfBlank = useSavedSecretIfBlank
                    )
                },
                onResetMcpDiscovery = { viewModel.resetMcpDiscoveryState() },
                onSaveMcpServer = { viewModel.saveMcpServer(it) },
                onDeleteMcpServer = { viewModel.deleteMcpServer(it) },
                onRefreshMcpServerTools = { viewModel.refreshMcpServerTools(it) },
                onToggleMcpServerEnabled = { serverId, enabled ->
                    viewModel.setMcpServerEnabled(serverId, enabled)
                }
            )

            Spacer(modifier = Modifier.height(24.dp))

            // Memory: About me, conversation summaries and the memory browser.
            SectionHeader("Memory")
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { onNavigateToMemory() }
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.padding(16.dp)
                ) {
                    Icon(
                        Icons.Default.Memory,
                        contentDescription = null,
                        tint = AccentGreen
                    )
                    Spacer(modifier = Modifier.width(12.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "Conversation memory",
                            style = MaterialTheme.typography.bodyLarge
                        )
                        Text(
                            text = "About me, summaries, keywords and search of past conversations.",
                            style = MaterialTheme.typography.bodySmall,
                            color = TextSecondary
                        )
                    }
                    Icon(
                        Icons.AutoMirrored.Filled.KeyboardArrowRight,
                        contentDescription = "Open Memory",
                        tint = TextSecondary
                    )
                }
            }

            Spacer(modifier = Modifier.height(24.dp))

            // Speech-to-Text Section
            SttSettingsSection(
                providers = state.sttProviders,
                futoLanguage = state.futoSttLanguage,
                futoModelInstalled = state.futoModelInstalled,
                futoModelDownloading = state.futoModelDownloading,
                futoModelImporting = state.futoModelImporting,
                futoModelProgress = state.futoModelProgress,
                futoModelTotalMb = state.futoModelTotalMb,
                futoModelError = state.futoModelError,
                onSetProvider = { viewModel.setSttProvider(it) },
                onSaveKey = { viewModel.saveSttApiKey(it) },
                onDeleteKey = { viewModel.deleteSttApiKey() },
                onSaveCustomKey = { viewModel.saveSttCustomApiKey(it) },
                onDeleteCustomKey = { viewModel.deleteSttCustomApiKey() },
                onSetModel = { viewModel.setSttModel(it) },
                onSetBaseUrl = { viewModel.setSttBaseUrl(it) },
                onSetFutoLanguage = { viewModel.setFutoSttLanguage(it) },
                onDownloadFutoModel = { viewModel.downloadFutoSttModel() },
                onCancelFutoDownload = { viewModel.cancelFutoSttDownload() },
                onImportFutoModel = { viewModel.importFutoSttModel(it) },
                onDeleteFutoModel = { viewModel.deleteFutoSttModel() }
            )

            Spacer(modifier = Modifier.height(24.dp))

            // Text-to-Speech Section
            TtsSettingsSection(
                providers = state.ttsProviders,
                onSetProvider = { viewModel.setTtsProvider(it) },
                onSetModel = { viewModel.setTtsModel(it) },
                onSetVoice = { viewModel.setTtsVoice(it) },
                onSetBaseUrl = { viewModel.setTtsBaseUrl(it) },
                onSaveCustomKey = { viewModel.saveTtsCustomApiKey(it) },
                onDeleteCustomKey = { viewModel.deleteTtsCustomApiKey() },
                onDeleteProvider = { viewModel.deleteTtsProvider(it) },
                piperVoices = state.piperVoices,
                piperLanguage = state.piperTtsLanguage,
                onSetPiperLanguage = { viewModel.setPiperTtsLanguage(it) },
                onDownloadPiperVoice = { viewModel.downloadPiperVoice(it) },
                onCancelPiperDownload = { viewModel.cancelPiperDownload() },
                onDeletePiperVoice = { viewModel.deletePiperVoice(it) }
            )

            Spacer(modifier = Modifier.height(24.dp))

            // Playback
            SectionHeader("Playback")

            Card(
                colors = CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.surface
                ),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(16.dp)
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "Pings",
                                style = MaterialTheme.typography.bodyLarge
                            )
                            Text(
                                text = "Play a ping after end-of-question detected and before reading answer",
                                style = MaterialTheme.typography.bodySmall,
                                color = TextSecondary
                            )
                        }
                        Spacer(modifier = Modifier.width(12.dp))
                        Switch(
                            checked = state.pingBeforeReading,
                            onCheckedChange = { viewModel.setPingBeforeReading(it) },
                            colors = SwitchDefaults.colors(
                                checkedThumbColor = AccentGreen,
                                checkedTrackColor = AccentGreen.copy(alpha = 0.5f),
                                uncheckedThumbColor = Color.Gray,
                                uncheckedTrackColor = Color.Gray.copy(alpha = 0.5f),
                                uncheckedBorderColor = Color.Gray
                            )
                        )
                    }

                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(start = 16.dp, end = 16.dp, bottom = 16.dp)
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "Interactive voice",
                                style = MaterialTheme.typography.bodyLarge
                            )
                            Text(
                                text = "Auto-detect when you stop speaking, then ask for follow-ups after each answer",
                                style = MaterialTheme.typography.bodySmall,
                                color = TextSecondary
                            )
                        }
                        Spacer(modifier = Modifier.width(12.dp))
                        Switch(
                            checked = state.interactiveVoiceEnabled,
                            onCheckedChange = { viewModel.setInteractiveVoiceEnabled(it) },
                            colors = SwitchDefaults.colors(
                                checkedThumbColor = AccentGreen,
                                checkedTrackColor = AccentGreen.copy(alpha = 0.5f),
                                uncheckedThumbColor = Color.Gray,
                                uncheckedTrackColor = Color.Gray.copy(alpha = 0.5f),
                                uncheckedBorderColor = Color.Gray
                            )
                        )
                    }

                    // Silence timeout slider (only when interactive voice is enabled)
                    if (state.interactiveVoiceEnabled) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(start = 16.dp, end = 16.dp, bottom = 16.dp)
                        ) {
                            val displaySeconds = "%.1f".format(state.silenceTimeoutMs / 1000f)
                            Text(
                                text = "Silence timeout: ${displaySeconds}s",
                                style = MaterialTheme.typography.bodyLarge
                            )
                            Text(
                                text = "How long to wait after you stop speaking before processing",
                                style = MaterialTheme.typography.bodySmall,
                                color = TextSecondary
                            )
                            Spacer(modifier = Modifier.height(8.dp))
                            var sliderValue by remember(state.silenceTimeoutMs) {
                                mutableStateOf(state.silenceTimeoutMs.toFloat())
                            }
                            Slider(
                                value = sliderValue,
                                onValueChange = { sliderValue = it },
                                onValueChangeFinished = {
                                    viewModel.setSilenceTimeoutMs(sliderValue.toInt())
                                },
                                valueRange = 1000f..10000f,
                                steps = 17, // 18 intervals of 500ms: 1000, 1500, 2000, ..., 10000
                                colors = SliderDefaults.colors(
                                    thumbColor = AccentGreen,
                                    activeTrackColor = AccentGreen,
                                    inactiveTrackColor = Color.Gray.copy(alpha = 0.3f)
                                )
                            )
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Text("1s", style = MaterialTheme.typography.bodySmall, color = TextSecondary)
                                Text("10s", style = MaterialTheme.typography.bodySmall, color = TextSecondary)
                            }
                        }

                        // Follow-up prompt text field
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(start = 16.dp, end = 16.dp, bottom = 16.dp)
                        ) {
                            Text(
                                text = "Follow-up prompt",
                                style = MaterialTheme.typography.bodyLarge
                            )
                            Text(
                                text = "Text spoken after each answer to ask for follow-ups",
                                style = MaterialTheme.typography.bodySmall,
                                color = TextSecondary
                            )

                            Spacer(modifier = Modifier.height(8.dp))

                            OutlinedTextField(
                                value = state.followUpPrompt,
                                onValueChange = { viewModel.setFollowUpPrompt(it) },
                                label = { Text("Follow-up prompt") },
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(80.dp),
                                maxLines = 3,
                                colors = OutlinedTextFieldDefaults.colors(
                                    focusedBorderColor = AccentGreen,
                                    cursorColor = AccentGreen,
                                    focusedLabelColor = AccentGreen
                                )
                            )

                            if (state.followUpPrompt != SystemPrompts.FOLLOW_UP_PROMPT) {
                                Spacer(modifier = Modifier.height(8.dp))
                                OutlinedButton(
                                    onClick = { viewModel.resetFollowUpPrompt() },
                                    colors = ButtonDefaults.outlinedButtonColors(
                                        contentColor = AccentGreen
                                    )
                                ) {
                                    Text("Reset to Default")
                                }
                            }
                        }
                    }
                }
            }

            // Wake Word Section
            SectionHeader("Wake Word")
            WakeWordSection(state.wakeWordEnabled) { viewModel.setWakeWordEnabled(it) }

            Spacer(modifier = Modifier.height(24.dp))

            // Rich content & privacy Section
            SectionHeader("Rich content & privacy")
            RichContentPrivacySection(
                autoLoadExternalImages = state.autoLoadExternalImages,
                openGraphPreviewsEnabled = state.openGraphPreviewsEnabled,
                onToggleAutoLoadExternalImages = {
                    viewModel.setAutoLoadExternalImagesEnabled(it)
                },
                onToggleOpenGraphPreviews = {
                    viewModel.setOpenGraphPreviewsEnabled(it)
                }
            )

            Spacer(modifier = Modifier.height(24.dp))

            // System Prompts Section (collapsible)
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { systemPromptsExpanded = !systemPromptsExpanded }
                    .padding(bottom = 8.dp)
            ) {
                Column {
                    Text(
                        text = "System Prompts",
                        style = MaterialTheme.typography.titleMedium,
                        color = AccentGreen
                    )
                    if (!systemPromptsExpanded) {
                        val standardCustom = state.systemPrompt != SystemPrompts.SYSTEM_PROMPT
                        val summary = if (standardCustom) "Standard prompt customized" else "Using defaults"
                        Text(
                            text = summary,
                            style = MaterialTheme.typography.bodySmall,
                            color = TextSecondary
                        )
                    }
                }
                Icon(
                    imageVector = if (systemPromptsExpanded) Icons.Default.KeyboardArrowUp
                        else Icons.Default.KeyboardArrowDown,
                    contentDescription = if (systemPromptsExpanded) "Collapse" else "Expand",
                    tint = AccentGreen
                )
            }

            AnimatedVisibility(visible = systemPromptsExpanded) {
                Column {
                    // Standard System Prompt
                    Text(
                        text = "Standard Prompt",
                        style = MaterialTheme.typography.bodyMedium,
                        color = TextSecondary,
                        modifier = Modifier.padding(bottom = 4.dp)
                    )

                    Card(
                        colors = CardDefaults.cardColors(
                            containerColor = MaterialTheme.colorScheme.surface
                        ),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(modifier = Modifier.padding(16.dp)) {
                            OutlinedTextField(
                                value = state.systemPrompt,
                                onValueChange = { viewModel.setSystemPrompt(it) },
                                label = { Text("System prompt for all models") },
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(160.dp),
                                maxLines = 8,
                                colors = OutlinedTextFieldDefaults.colors(
                                    focusedBorderColor = AccentGreen,
                                    cursorColor = AccentGreen,
                                    focusedLabelColor = AccentGreen
                                )
                            )

                            if (state.systemPrompt != SystemPrompts.SYSTEM_PROMPT) {
                                Spacer(modifier = Modifier.height(8.dp))
                                OutlinedButton(
                                    onClick = { viewModel.resetSystemPrompt() },
                                    colors = ButtonDefaults.outlinedButtonColors(
                                        contentColor = AccentGreen
                                    )
                                ) {
                                    Text("Reset to Default")
                                }
                            }
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.height(24.dp))

            // History Management
            SectionHeader("History Management")

            Card(
                colors = CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.surface
                ),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Text(
                        text = "Audio files: ${state.audioStorageSizeMb} MB",
                        style = MaterialTheme.typography.bodyMedium
                    )

                    Text(
                        text = "${state.conversationCount} conversations stored",
                        style = MaterialTheme.typography.bodySmall,
                        color = TextSecondary
                    )

                    Spacer(modifier = Modifier.height(12.dp))

                    Row(
                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        OutlinedButton(
                            onClick = { viewModel.showDeleteAllAudioDialog() },
                            colors = ButtonDefaults.outlinedButtonColors(contentColor = ErrorRed),
                            enabled = state.audioStorageSizeMb > 0
                        ) {
                            Text("Delete All Audio")
                        }

                        OutlinedButton(
                            onClick = { viewModel.showClearHistoryDialog() },
                            colors = ButtonDefaults.outlinedButtonColors(contentColor = ErrorRed),
                            enabled = state.conversationCount > 0
                        ) {
                            Text("Delete All")
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.height(24.dp))

            // About Section
            SectionHeader("About")

            Text(
                text = "https://github.com/JonesSteven/SlothSpeak",
                style = MaterialTheme.typography.bodySmall,
                color = AccentGreen,
                modifier = Modifier
                    .clickable { uriHandler.openUri("https://github.com/JonesSteven/SlothSpeak") }
                    .padding(top = 4.dp)
            )

            Text(
                text = "License (MIT)",
                style = MaterialTheme.typography.bodySmall,
                color = AccentGreen,
                modifier = Modifier
                    .clickable { showLicenseDialog = true }
                    .padding(top = 8.dp)
            )

            Text(
                text = "Open Source Licenses",
                style = MaterialTheme.typography.bodySmall,
                color = AccentGreen,
                modifier = Modifier
                    .clickable { showLicensesDialog = true }
                    .padding(top = 8.dp)
            )

            Text(
                text = "SlothSpeak V 0.9.2",
                style = MaterialTheme.typography.bodySmall,
                color = TextSecondary,
                modifier = Modifier.padding(top = 8.dp)
            )

            Spacer(modifier = Modifier.height(32.dp))
        }
    }

    // Delete All Audio Confirmation Dialog
    if (state.showDeleteAllAudioDialog) {
        AlertDialog(
            onDismissRequest = { viewModel.dismissDeleteAllAudioDialog() },
            title = { Text("Delete All Audio?") },
            text = {
                Text("This will permanently delete all audio files but keep your conversation history. This cannot be undone.")
            },
            confirmButton = {
                TextButton(
                    onClick = { viewModel.confirmDeleteAllAudio() }
                ) {
                    Text("Delete Audio", color = ErrorRed)
                }
            },
            dismissButton = {
                TextButton(onClick = { viewModel.dismissDeleteAllAudioDialog() }) {
                    Text("Cancel")
                }
            }
        )
    }

    // Clear History Confirmation Dialog
    if (state.showClearHistoryDialog) {
        AlertDialog(
            onDismissRequest = { viewModel.dismissClearHistoryDialog() },
            title = { Text("Clear All History?") },
            text = {
                Text("This will permanently delete all conversations and audio files. This cannot be undone.")
            },
            confirmButton = {
                TextButton(
                    onClick = { viewModel.confirmClearHistory() }
                ) {
                    Text("Clear All", color = ErrorRed)
                }
            },
            dismissButton = {
                TextButton(onClick = { viewModel.dismissClearHistoryDialog() }) {
                    Text("Cancel")
                }
            }
        )
    }
    // Open Source Licenses Dialog
    if (showLicensesDialog) {
        AlertDialog(
            onDismissRequest = { showLicensesDialog = false },
            title = { Text("Open Source Licenses") },
            text = {
                Column(
                    modifier = Modifier.verticalScroll(rememberScrollState())
                ) {
                    LicenseEntry("Jetpack Compose", "Google", "Apache 2.0")
                    LicenseEntry("AndroidX Core / Activity / Lifecycle / Navigation", "Google", "Apache 2.0")
                    LicenseEntry("Room Database", "Google", "Apache 2.0")
                    LicenseEntry("Security Crypto", "Google", "Apache 2.0")
                    LicenseEntry("OkHttp", "Square", "Apache 2.0")
                    LicenseEntry("Retrofit", "Square", "Apache 2.0")
                    LicenseEntry("Moshi", "Square", "Apache 2.0")
                    LicenseEntry("Kotlin / Coroutines", "JetBrains", "Apache 2.0")
                    LicenseEntry("Silero VAD", "Georgy Konovalov", "MIT")
                    LicenseEntry("Noto Color Emoji", "Google", "SIL Open Font License 1.1")
                }
            },
            confirmButton = {
                TextButton(onClick = { showLicensesDialog = false }) {
                    Text("OK", color = AccentGreen)
                }
            }
        )
    }

    if (showLicenseDialog) {
        AlertDialog(
            onDismissRequest = { showLicenseDialog = false },
            title = { Text("License") },
            text = {
                Column(
                    modifier = Modifier.verticalScroll(rememberScrollState())
                ) {
                    Text(
                        text = "MIT License\n\n" +
                            "Copyright (c) 2025 SlothSpeak Contributors\n\n" +
                            "Permission is hereby granted, free of charge, to any person obtaining a copy " +
                            "of this software and associated documentation files (the \"Software\"), to deal " +
                            "in the Software without restriction, including without limitation the rights " +
                            "to use, copy, modify, merge, publish, distribute, sublicense, and/or sell " +
                            "copies of the Software, and to permit persons to whom the Software is " +
                            "furnished to do so, subject to the following conditions:\n\n" +
                            "The above copyright notice and this permission notice shall be included in all " +
                            "copies or substantial portions of the Software.\n\n" +
                            "THE SOFTWARE IS PROVIDED \"AS IS\", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR " +
                            "IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY, " +
                            "FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE " +
                            "AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER " +
                            "LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM, " +
                            "OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE " +
                            "SOFTWARE.\n\n" +
                            "--- Additional Disclaimers ---\n\n" +
                            "THIRD-PARTY API USAGE AND COSTS\n\n" +
                            "This software makes direct API calls to third-party services including but not " +
                            "limited to Together AI, Z.ai, DeepSeek, and any custom endpoint you configure. These " +
                            "API calls may incur charges on your account with each respective provider. You " +
                            "are solely responsible for any and all costs, fees, or charges resulting from " +
                            "your use of these third-party APIs through this software. The authors and " +
                            "contributors of this software bear no responsibility for any charges incurred.\n\n" +
                            "TERMS OF USE COMPLIANCE\n\n" +
                            "You are solely responsible for complying with the terms of use, acceptable use " +
                            "policies, and any other agreements of all third-party API providers accessed " +
                            "through this software. The authors and contributors of this software make no " +
                            "representations regarding your eligibility to use any third-party service and " +
                            "accept no liability for violations of third-party terms.\n\n" +
                            "API AVAILABILITY\n\n" +
                            "This software depends on third-party APIs that may change, become unavailable, " +
                            "or be discontinued at any time without notice. The authors and contributors of " +
                            "this software make no guarantees regarding the availability, reliability, or " +
                            "continued compatibility of any third-party service.\n\n" +
                            "API KEY SECURITY\n\n" +
                            "This software stores API keys locally on your device using encrypted storage. " +
                            "You are solely responsible for the security of your API keys, including but not " +
                            "limited to safeguarding your device, preventing unauthorized access, and " +
                            "revoking keys if you suspect they have been compromised. The authors and " +
                            "contributors of this software accept no liability for unauthorized use of your " +
                            "API keys.\n\n" +
                            "AUDIO RECORDING AND PRIVACY\n\n" +
                            "This software records audio via the device microphone and transmits it to " +
                            "third-party services for speech-to-text transcription. When Interactive Voice " +
                            "Mode is enabled, the microphone may activate automatically after answer " +
                            "playback to listen for follow-up questions. You are responsible for ensuring " +
                            "that your use of audio recording complies with all applicable laws and " +
                            "regulations, including those governing consent and privacy.\n\n" +
                            "COMPUTER-GENERATED AUDIO DISCLOSURE\n\n" +
                            "All audio output produced by this software is entirely computer-generated using " +
                            "text-to-speech technology. The voices are synthetic and do not represent real " +
                            "human speakers. The audio content is generated by AI language models and may " +
                            "contain inaccuracies, errors, or hallucinations. You should not rely on the " +
                            "audio output as authoritative or factual without independent verification.",
                        style = MaterialTheme.typography.bodySmall
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = { showLicenseDialog = false }) {
                    Text("OK", color = AccentGreen)
                }
            }
        )
    }
}

@Composable
private fun LicenseEntry(name: String, author: String, license: String) {
    Column(modifier = Modifier.padding(bottom = 8.dp)) {
        Text(
            text = name,
            style = MaterialTheme.typography.bodyMedium
        )
        Text(
            text = "$author — $license",
            style = MaterialTheme.typography.bodySmall,
            color = TextSecondary
        )
    }
}

@Composable
fun WakeWordSection(
    wakeWordEnabled: Boolean,
    onToggle: (Boolean) -> Unit
) {
    Card(
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surface
        ),
        modifier = Modifier.fillMaxWidth()
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp)
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "Hey Jarvis wake word",
                    style = MaterialTheme.typography.bodyLarge
                )
                Text(
                    text = "Runs fully on-device using openWakeWord (open-source, Apache-2.0). No account needed.",
                    style = MaterialTheme.typography.bodySmall,
                    color = TextSecondary
                )
            }
            Spacer(modifier = Modifier.width(12.dp))
            Switch(
                checked = wakeWordEnabled,
                onCheckedChange = onToggle,
                colors = SwitchDefaults.colors(
                    checkedThumbColor = AccentGreen,
                    checkedTrackColor = AccentGreen.copy(alpha = 0.5f),
                    uncheckedThumbColor = Color.Gray,
                    uncheckedTrackColor = Color.Gray.copy(alpha = 0.5f),
                    uncheckedBorderColor = Color.Gray
                )
            )
        }
    }
}

@Composable
fun RichContentPrivacySection(
    autoLoadExternalImages: Boolean,
    openGraphPreviewsEnabled: Boolean,
    onToggleAutoLoadExternalImages: (Boolean) -> Unit,
    onToggleOpenGraphPreviews: (Boolean) -> Unit
) {
    Card(
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surface
        ),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(16.dp)
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Auto-load external images",
                        style = MaterialTheme.typography.bodyLarge
                    )
                    Text(
                        text = "Automatically load HTTPS images in answers. Plain HTTP and private-network addresses are blocked.",
                        style = MaterialTheme.typography.bodySmall,
                        color = TextSecondary
                    )
                }
                Spacer(modifier = Modifier.width(12.dp))
                Switch(
                    checked = autoLoadExternalImages,
                    onCheckedChange = onToggleAutoLoadExternalImages,
                    modifier = Modifier.semantics {
                        contentDescription = "Toggle Auto-load external images"
                    },
                    colors = SwitchDefaults.colors(
                        checkedThumbColor = AccentGreen,
                        checkedTrackColor = AccentGreen.copy(alpha = 0.5f),
                        uncheckedThumbColor = Color.Gray,
                        uncheckedTrackColor = Color.Gray.copy(alpha = 0.5f),
                        uncheckedBorderColor = Color.Gray
                    )
                )
            }

            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 16.dp, end = 16.dp, bottom = 16.dp)
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "OpenGraph link previews",
                        style = MaterialTheme.typography.bodyLarge
                    )
                    Text(
                        text = "Fetch titles and previews for bare links over HTTPS (private-network addresses blocked). Off by default.",
                        style = MaterialTheme.typography.bodySmall,
                        color = TextSecondary
                    )
                }
                Spacer(modifier = Modifier.width(12.dp))
                Switch(
                    checked = openGraphPreviewsEnabled,
                    onCheckedChange = onToggleOpenGraphPreviews,
                    modifier = Modifier.semantics {
                        contentDescription = "Toggle OpenGraph link previews"
                    },
                    colors = SwitchDefaults.colors(
                        checkedThumbColor = AccentGreen,
                        checkedTrackColor = AccentGreen.copy(alpha = 0.5f),
                        uncheckedThumbColor = Color.Gray,
                        uncheckedTrackColor = Color.Gray.copy(alpha = 0.5f),
                        uncheckedBorderColor = Color.Gray
                    )
                )
            }
        }
    }
}

@Composable
internal fun SectionHeader(title: String) {
    Text(
        text = title,
        style = MaterialTheme.typography.titleMedium,
        color = AccentGreen,
        modifier = Modifier.padding(bottom = 8.dp)
    )
}
