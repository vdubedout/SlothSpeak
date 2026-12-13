package com.slothspeak.ui.screens

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.RadioButton
import androidx.compose.material3.RadioButtonDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.slothspeak.data.CompatibleProviderConfig
import com.slothspeak.data.LlmProviderUiState
import com.slothspeak.data.SavedKeyTarget
import com.slothspeak.ui.theme.AccentGreen
import com.slothspeak.ui.theme.ErrorRed
import com.slothspeak.ui.theme.TextSecondary
import kotlinx.coroutines.launch

/**
 * Unified LLM settings: every configured OpenAI-compatible provider is listed
 * as a compact card with the active one highlighted. Adding a model always goes
 * through the same provider dialog, whether it is a preset (Z.ai, DeepSeek) or
 * any custom endpoint — including keyless local ones such as Ollama or LM Studio.
 */
@Composable
fun LlmSettingsSection(
    providers: List<LlmProviderUiState>,
    compatProviders: List<CompatibleProviderConfig>,
    onActivate: (LlmProviderUiState) -> Unit,
    onSaveCompat: (CompatibleProviderConfig, String?) -> Unit,
    onDeleteCompat: (String) -> Unit,
    onSetThinking: (LlmProviderUiState, Boolean, String) -> Unit,
    onFindSavedKey: (SavedKeyTarget) -> String?,
    onFetchModels: suspend (String, String?, String?) -> Result<List<String>>
) {
    var showProviderDialog by remember { mutableStateOf(false) }
    var editingProvider by remember { mutableStateOf<LlmProviderUiState?>(null) }
    var selectedTemplate by remember { mutableStateOf<LlmTemplate?>(null) }
    var thinkingProvider by remember { mutableStateOf<LlmProviderUiState?>(null) }
    var deletingProvider by remember { mutableStateOf<LlmProviderUiState?>(null) }

    val active = providers.firstOrNull { it.active }
    val configured = providers.filterNot { it.active }

    SectionHeader("LLM")

    Text(
        text = "The active model answers your questions. Add any provider with the same setup flow.",
        style = MaterialTheme.typography.bodySmall,
        color = TextSecondary,
        modifier = Modifier.padding(bottom = 8.dp)
    )

    if (providers.isEmpty()) {
        Card(
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(modifier = Modifier.padding(16.dp)) {
                Text("No model configured yet", style = MaterialTheme.typography.bodyLarge)
                Text(
                    "Add an OpenAI-compatible provider (Z.ai, DeepSeek, or a custom endpoint) " +
                        "to start answering questions.",
                    style = MaterialTheme.typography.bodySmall,
                    color = TextSecondary
                )
            }
        }
    }

    active?.let { provider ->
        LlmActiveProviderCard(
            provider = provider,
            onEdit = {
                editingProvider = provider
                selectedTemplate = null
                showProviderDialog = true
            },
            onDelete = { deletingProvider = provider },
            onModifyThinking = { thinkingProvider = provider }
        )
        Spacer(modifier = Modifier.height(8.dp))
    }

    configured.forEach { provider ->
        LlmConfiguredProviderRow(
            provider = provider,
            onActivate = { onActivate(provider) },
            onEdit = {
                editingProvider = provider
                selectedTemplate = null
                showProviderDialog = true
            },
            onDelete = { deletingProvider = provider }
        )
        Spacer(modifier = Modifier.height(8.dp))
    }

    Spacer(modifier = Modifier.height(4.dp))

    Button(
        onClick = {
            editingProvider = null
            selectedTemplate = null
            showProviderDialog = true
        },
        colors = ButtonDefaults.buttonColors(containerColor = AccentGreen),
        modifier = Modifier.fillMaxWidth()
    ) {
        Icon(Icons.Default.Add, contentDescription = null, modifier = Modifier.size(18.dp))
        Spacer(modifier = Modifier.width(8.dp))
        Text("Add model")
    }

    if (showProviderDialog) {
        LlmProviderDialog(
            provider = editingProvider,
            template = selectedTemplate,
            compatProviders = compatProviders,
            onPickTemplate = { selectedTemplate = it },
            onDismiss = {
                showProviderDialog = false
                editingProvider = null
                selectedTemplate = null
            },
            onSaveCompat = { config, key ->
                onSaveCompat(config, key)
                showProviderDialog = false
                editingProvider = null
                selectedTemplate = null
            },
            onFetchModels = onFetchModels,
            onFindSavedKey = onFindSavedKey
        )
    }

    thinkingProvider?.let { provider ->
        LlmThinkingDialog(
            provider = provider,
            onDismiss = { thinkingProvider = null },
            onApply = { enabled, level ->
                onSetThinking(provider, enabled, level)
                thinkingProvider = null
            }
        )
    }

    deletingProvider?.let { provider ->
        AlertDialog(
            onDismissRequest = { deletingProvider = null },
            title = { Text("Delete ${provider.displayName}?") },
            text = {
                Text("This removes the provider and its API key from the app.")
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        onDeleteCompat(provider.providerId)
                        deletingProvider = null
                    }
                ) {
                    Text("Delete", color = ErrorRed)
                }
            },
            dismissButton = {
                TextButton(onClick = { deletingProvider = null }) {
                    Text("Cancel", color = AccentGreen)
                }
            }
        )
    }
}

// ============================================================
// Provider cards
// ============================================================

/** Honest key status: a stored key, or none — which is fine for a local endpoint. */
private fun keyStatusText(provider: LlmProviderUiState): String =
    if (provider.hasKey) "Key configured" else "No key (local endpoint)"

@Composable
private fun LlmActiveProviderCard(
    provider: LlmProviderUiState,
    onEdit: () -> Unit,
    onDelete: () -> Unit,
    onModifyThinking: () -> Unit
) {
    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Row(verticalAlignment = Alignment.Top) {
                Column(modifier = Modifier.weight(1f)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            text = provider.displayName,
                            style = MaterialTheme.typography.titleMedium
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        StatusPill("Active")
                    }
                    Text(
                        text = provider.modelId,
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.padding(top = 2.dp)
                    )
                    if (provider.baseUrl.isNotBlank()) {
                        Text(
                            text = provider.baseUrl,
                            style = MaterialTheme.typography.bodySmall,
                            color = TextSecondary,
                            maxLines = 1
                        )
                    }
                    Text(
                        text = keyStatusText(provider),
                        style = MaterialTheme.typography.bodySmall,
                        color = if (provider.hasKey) AccentGreen else TextSecondary,
                        modifier = Modifier.padding(top = 2.dp)
                    )
                }
                IconButton(onClick = onEdit, modifier = Modifier.size(36.dp)) {
                    Icon(
                        Icons.Default.Edit,
                        contentDescription = "Edit ${provider.displayName}",
                        tint = AccentGreen,
                        modifier = Modifier.size(20.dp)
                    )
                }
                IconButton(onClick = onDelete, modifier = Modifier.size(36.dp)) {
                    Icon(
                        Icons.Default.Delete,
                        contentDescription = "Delete ${provider.displayName}",
                        tint = ErrorRed,
                        modifier = Modifier.size(20.dp)
                    )
                }
            }

            Spacer(modifier = Modifier.height(12.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                ThinkingChip(provider)
                Spacer(modifier = Modifier.width(8.dp))
                TextButton(onClick = onModifyThinking) {
                    Text("Modify", color = AccentGreen)
                }
            }
        }
    }
}

@Composable
private fun LlmConfiguredProviderRow(
    provider: LlmProviderUiState,
    onActivate: () -> Unit,
    onEdit: () -> Unit,
    onDelete: () -> Unit
) {
    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        modifier = Modifier.fillMaxWidth()
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.padding(start = 12.dp, top = 10.dp, bottom = 10.dp, end = 4.dp)
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(text = provider.displayName, style = MaterialTheme.typography.bodyLarge)
                Text(
                    text = provider.modelId,
                    style = MaterialTheme.typography.bodySmall,
                    color = TextSecondary,
                    maxLines = 1
                )
                Text(
                    text = keyStatusText(provider),
                    style = MaterialTheme.typography.bodySmall,
                    color = if (provider.hasKey) AccentGreen else TextSecondary
                )
            }
            TextButton(onClick = onActivate) {
                Text("Use", color = AccentGreen)
            }
            IconButton(onClick = onEdit, modifier = Modifier.size(36.dp)) {
                Icon(
                    Icons.Default.Edit,
                    contentDescription = "Edit ${provider.displayName}",
                    tint = AccentGreen,
                    modifier = Modifier.size(20.dp)
                )
            }
            IconButton(onClick = onDelete, modifier = Modifier.size(36.dp)) {
                Icon(
                    Icons.Default.Delete,
                    contentDescription = "Delete ${provider.displayName}",
                    tint = ErrorRed,
                    modifier = Modifier.size(20.dp)
                )
            }
        }
    }
}

@Composable
private fun ThinkingChip(provider: LlmProviderUiState) {
    val label = if (provider.thinkingEnabled) {
        "Thinking · ${provider.thinkingLevel.replaceFirstChar { it.uppercase() }}"
    } else {
        "Thinking · Off"
    }
    Surface(
        shape = RoundedCornerShape(50),
        color = AccentGreen.copy(alpha = 0.14f)
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium,
            color = AccentGreen,
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp)
        )
    }
}

@Composable
private fun StatusPill(text: String) {
    Surface(
        shape = RoundedCornerShape(50),
        color = AccentGreen.copy(alpha = 0.18f)
    ) {
        Text(
            text = text.uppercase(),
            style = MaterialTheme.typography.labelSmall,
            color = AccentGreen,
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp)
        )
    }
}

// ============================================================
// Thinking / reasoning dialog
// ============================================================

@Composable
private fun LlmThinkingDialog(
    provider: LlmProviderUiState,
    onDismiss: () -> Unit,
    onApply: (Boolean, String) -> Unit
) {
    var enabled by remember(provider.providerId) { mutableStateOf(provider.thinkingEnabled) }
    var level by remember(provider.providerId) { mutableStateOf(provider.thinkingLevel) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Thinking — ${provider.displayName}") },
        text = {
            Column {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("Enable thinking", style = MaterialTheme.typography.bodyLarge)
                        Text(
                            "Send reasoning parameters to this provider",
                            style = MaterialTheme.typography.bodySmall,
                            color = TextSecondary
                        )
                    }
                    Switch(
                        checked = enabled,
                        onCheckedChange = { enabled = it },
                        colors = SwitchDefaults.colors(
                            checkedThumbColor = AccentGreen,
                            checkedTrackColor = AccentGreen.copy(alpha = 0.5f)
                        )
                    )
                }
                Spacer(modifier = Modifier.height(12.dp))

                if (enabled) {
                    provider.thinkingLevels.forEach { option ->
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { level = option }
                                .padding(vertical = 2.dp)
                        ) {
                            RadioButton(
                                selected = level == option,
                                onClick = { level = option },
                                colors = RadioButtonDefaults.colors(
                                    selectedColor = AccentGreen,
                                    unselectedColor = TextSecondary
                                )
                            )
                            Spacer(modifier = Modifier.width(4.dp))
                            Text(
                                text = option.replaceFirstChar { it.uppercase() },
                                style = MaterialTheme.typography.bodyLarge
                            )
                        }
                    }
                    Spacer(modifier = Modifier.height(8.dp))
                    Text(
                        text = "Higher effort gives deeper reasoning but slower answers.",
                        style = MaterialTheme.typography.bodySmall,
                        color = TextSecondary
                    )
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { onApply(enabled, level) }) {
                Text("Save", color = AccentGreen)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("Cancel", color = TextSecondary)
            }
        }
    )
}

// ============================================================
// Unified add/edit provider dialog
// ============================================================

internal enum class LlmTemplateId { ZAI, DEEPSEEK, CUSTOM }

private data class LlmTemplate(
    val id: LlmTemplateId,
    val label: String,
    val hint: String,
    val displayName: String,
    val defaultModel: String,
    val baseUrl: String = "",
    val sendThinkingParams: Boolean = true,
    val maxTokens: Int? = null
)

private val llmTemplates = listOf(
    LlmTemplate(
        id = LlmTemplateId.ZAI,
        label = "Z.ai",
        hint = "GLM",
        displayName = "Z.ai",
        defaultModel = "glm-5.3",
        baseUrl = "https://api.z.ai/api/paas/v4/"
    ),
    LlmTemplate(
        id = LlmTemplateId.DEEPSEEK,
        label = "DeepSeek",
        hint = "V4",
        displayName = "DeepSeek",
        defaultModel = "deepseek-v4-flash",
        baseUrl = "https://api.deepseek.com/v1/",
        maxTokens = 8192
    ),
    LlmTemplate(
        id = LlmTemplateId.CUSTOM,
        label = "Custom",
        hint = "Self-hosted",
        displayName = "Custom",
        defaultModel = "",
        baseUrl = "",
        sendThinkingParams = false
    )
)

private data class LlmFormSeed(
    val displayName: String,
    val modelId: String,
    val baseUrl: String,
    val thinkingEnabled: Boolean,
    val reasoningEffort: String,
    val sendThinkingParams: Boolean,
    val maxTokens: String,
    val streamResponses: Boolean
)

@Composable
private fun LlmProviderDialog(
    provider: LlmProviderUiState?,
    template: LlmTemplate?,
    compatProviders: List<CompatibleProviderConfig>,
    onPickTemplate: (LlmTemplate) -> Unit,
    onDismiss: () -> Unit,
    onSaveCompat: (CompatibleProviderConfig, String?) -> Unit,
    onFindSavedKey: (SavedKeyTarget) -> String?,
    onFetchModels: suspend (String, String?, String?) -> Result<List<String>>
) {
    if (provider == null && template == null) {
        AlertDialog(
            onDismissRequest = onDismiss,
            title = { Text("Add model") },
            text = {
                Column {
                    Text(
                        text = "Pick a provider. All three use the same OpenAI-compatible setup flow.",
                        style = MaterialTheme.typography.bodySmall,
                        color = TextSecondary
                    )
                    Spacer(modifier = Modifier.height(12.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        llmTemplates.forEach { item ->
                            LlmTemplateCard(
                                template = item,
                                onPick = onPickTemplate,
                                modifier = Modifier.weight(1f)
                            )
                        }
                    }
                }
            },
            confirmButton = {},
            dismissButton = {
                TextButton(onClick = onDismiss) {
                    Text("Cancel", color = TextSecondary)
                }
            }
        )
        return
    }

    // Editing an existing provider always uses the full form; the template only
    // seeds the fields of a provider being added.
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        LlmProviderDialogSurface {
            LlmProviderFormContent(
                provider = provider,
                templateId = template?.id,
                compatProviders = compatProviders,
                onDismiss = onDismiss,
                onSaveCompat = onSaveCompat,
                onFindSavedKey = onFindSavedKey,
                onFetchModels = onFetchModels
            )
        }
    }
}

@Composable
internal fun LlmProviderDialogSurface(content: @Composable ColumnScope.() -> Unit) {
    Surface(
        shape = MaterialTheme.shapes.extraLarge,
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        tonalElevation = 6.dp,
        modifier = Modifier
            .padding(horizontal = 16.dp, vertical = 24.dp)
            .widthIn(min = 280.dp, max = 560.dp)
            .fillMaxWidth()
    ) {
        Column(modifier = Modifier.padding(24.dp), content = content)
    }
}

@Composable
internal fun ColumnScope.LlmProviderFormContent(
    provider: LlmProviderUiState?,
    templateId: LlmTemplateId?,
    compatProviders: List<CompatibleProviderConfig>,
    onDismiss: () -> Unit,
    onSaveCompat: (CompatibleProviderConfig, String?) -> Unit,
    onFindSavedKey: (SavedKeyTarget) -> String?,
    onFetchModels: suspend (String, String?, String?) -> Result<List<String>>
) {
    val resolvedTemplate = templateId?.let { id -> llmTemplates.first { it.id == id } }
        ?: llmTemplates.last { it.id == LlmTemplateId.CUSTOM }
    val compatConfig = provider?.providerId?.let { id ->
        compatProviders.firstOrNull { it.id == id }
    }
    val isEditing = provider != null

    val seed = remember(provider?.providerId, resolvedTemplate.id) {
        LlmFormSeed(
            displayName = provider?.displayName ?: resolvedTemplate.displayName,
            modelId = provider?.modelId ?: resolvedTemplate.defaultModel,
            baseUrl = compatConfig?.baseUrl ?: provider?.baseUrl ?: resolvedTemplate.baseUrl,
            thinkingEnabled = compatConfig?.thinkingEnabled ?: true,
            reasoningEffort = compatConfig?.reasoningEffort ?: provider?.thinkingLevel ?: "high",
            sendThinkingParams = compatConfig?.sendThinkingParams ?: resolvedTemplate.sendThinkingParams,
            maxTokens = compatConfig?.maxTokens?.toString()
                ?: resolvedTemplate.maxTokens?.toString()
                ?: "",
            streamResponses = compatConfig?.streamResponses ?: true
        )
    }

    var displayName by remember(seed) { mutableStateOf(seed.displayName) }
    var modelId by remember(seed) { mutableStateOf(seed.modelId) }
    var baseUrl by remember(seed) { mutableStateOf(seed.baseUrl) }

    // Prefill a key that is already saved for this provider or for the same endpoint
    // (e.g. a second Z.ai entry, or a custom URL that is already configured).
    fun savedKeyTarget(url: String): SavedKeyTarget = SavedKeyTarget(
        baseUrl = url,
        compatProviderId = provider?.providerId
    )

    var apiKey by remember(seed) {
        mutableStateOf(onFindSavedKey(savedKeyTarget(seed.baseUrl)).orEmpty())
    }
    // Once the user types in the key field, changing the base URL must not overwrite it.
    var apiKeyEdited by remember(seed) { mutableStateOf(false) }
    var thinkingEnabled by remember(seed) { mutableStateOf(seed.thinkingEnabled) }
    var reasoningEffort by remember(seed) { mutableStateOf(seed.reasoningEffort) }
    var sendThinkingParams by remember(seed) { mutableStateOf(seed.sendThinkingParams) }
    var maxTokens by remember(seed) { mutableStateOf(seed.maxTokens) }
    var streamResponses by remember(seed) { mutableStateOf(seed.streamResponses) }
    val scope = rememberCoroutineScope()
    var fetchedModels by remember(seed) { mutableStateOf<List<String>>(emptyList()) }
    var showModelMenu by remember(seed) { mutableStateOf(false) }
    var fetchingModels by remember(seed) { mutableStateOf(false) }
    var fetchError by remember(seed) { mutableStateOf<String?>(null) }

    // A key is optional: local endpoints (Ollama, LM Studio, …) answer without one.
    val canSave = displayName.isNotBlank() &&
        modelId.isNotBlank() &&
        baseUrl.isNotBlank()

    val title = if (provider != null) "Edit ${provider.displayName}" else "Add ${resolvedTemplate.label}"

    Text(
        text = title,
        style = MaterialTheme.typography.headlineSmall
    )
    Spacer(modifier = Modifier.height(16.dp))

    Column(
        modifier = Modifier
            .weight(1f, fill = false)
            .fillMaxWidth()
            .verticalScroll(rememberScrollState())
    ) {
        OutlinedTextField(
            value = displayName,
            onValueChange = { displayName = it },
            label = { Text("Display name") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
            colors = llmFieldColors()
        )

        Spacer(modifier = Modifier.height(10.dp))

        OutlinedTextField(
            value = baseUrl,
            onValueChange = { newUrl ->
                baseUrl = newUrl
                if (!apiKeyEdited) {
                    apiKey = onFindSavedKey(savedKeyTarget(newUrl)).orEmpty()
                }
            },
            label = { Text("Base URL (include /v1/)") },
            placeholder = { Text("https://api.example.com/v1/") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
            colors = llmFieldColors()
        )
        Spacer(modifier = Modifier.height(10.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(
                value = modelId,
                onValueChange = { modelId = it },
                label = { Text("Model ID") },
                placeholder = { Text("e.g. qwen3.8-27b") },
                singleLine = true,
                modifier = Modifier.weight(1f),
                colors = llmFieldColors()
            )
            Spacer(modifier = Modifier.width(8.dp))
            OutlinedButton(
                onClick = {
                    scope.launch {
                        fetchingModels = true
                        fetchError = null
                        onFetchModels(
                            baseUrl,
                            provider?.providerId,
                            apiKey.takeIf { it.isNotBlank() }
                        ).onSuccess { models ->
                            fetchedModels = models
                            if (models.isEmpty()) {
                                fetchError = "No models returned"
                            } else {
                                showModelMenu = true
                            }
                        }.onFailure { error ->
                            fetchError = error.message ?: "Could not fetch models"
                        }
                        fetchingModels = false
                    }
                },
                enabled = baseUrl.isNotBlank() && !fetchingModels,
                colors = ButtonDefaults.outlinedButtonColors(contentColor = AccentGreen)
            ) {
                if (fetchingModels) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(16.dp),
                        strokeWidth = 2.dp,
                        color = AccentGreen
                    )
                } else {
                    Text("Fetch")
                }
            }
        }
        if (fetchedModels.isNotEmpty()) {
            Box {
                AssistChip(
                    onClick = { showModelMenu = true },
                    label = { Text("${fetchedModels.size} models found") },
                    modifier = Modifier.padding(top = 4.dp)
                )
                DropdownMenu(
                    expanded = showModelMenu,
                    onDismissRequest = { showModelMenu = false }
                ) {
                    fetchedModels.forEach { fetchedModel ->
                        DropdownMenuItem(
                            text = { Text(fetchedModel) },
                            onClick = {
                                modelId = fetchedModel
                                showModelMenu = false
                            }
                        )
                    }
                }
            }
        }
        fetchError?.let { message ->
            Text(
                text = message,
                style = MaterialTheme.typography.bodySmall,
                color = ErrorRed,
                modifier = Modifier.padding(top = 4.dp)
            )
        }

        Spacer(modifier = Modifier.height(10.dp))

        OutlinedTextField(
            value = apiKey,
            onValueChange = {
                apiKeyEdited = true
                apiKey = it
            },
            label = {
                Text(
                    if (isEditing) "Replace API key (optional)" else "API key (optional)"
                )
            },
            placeholder = {
                Text(
                    if (isEditing) "Configured — leave blank to keep" else "sk-…"
                )
            },
            visualTransformation = PasswordVisualTransformation(),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
            colors = llmFieldColors()
        )

        Text(
            text = "Keys are stored encrypted on this device. Local endpoints need no key.",
            style = MaterialTheme.typography.bodySmall,
            color = TextSecondary,
            modifier = Modifier.padding(top = 4.dp)
        )

        Spacer(modifier = Modifier.height(12.dp))

        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text("Enable thinking", style = MaterialTheme.typography.bodyMedium)
                Text(
                    "Send reasoning parameters",
                    style = MaterialTheme.typography.bodySmall,
                    color = TextSecondary
                )
            }
            Switch(
                checked = thinkingEnabled,
                onCheckedChange = { thinkingEnabled = it },
                colors = SwitchDefaults.colors(
                    checkedThumbColor = AccentGreen,
                    checkedTrackColor = AccentGreen.copy(alpha = 0.5f)
                )
            )
        }

        if (thinkingEnabled) {
            Spacer(modifier = Modifier.height(8.dp))
            Text(
                text = "Reasoning effort",
                style = MaterialTheme.typography.bodyMedium,
                color = TextSecondary
            )
            Spacer(modifier = Modifier.height(4.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf("low", "high", "max").forEach { effort ->
                    Button(
                        onClick = { reasoningEffort = effort },
                        colors = ButtonDefaults.buttonColors(
                            containerColor = if (reasoningEffort == effort) AccentGreen
                            else AccentGreen.copy(alpha = 0.3f)
                        ),
                        modifier = Modifier.weight(1f)
                    ) {
                        Text(effort.replaceFirstChar { it.uppercase() }, maxLines = 1)
                    }
                }
            }
        }

        Spacer(modifier = Modifier.height(8.dp))

        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text("Send thinking parameters", style = MaterialTheme.typography.bodyMedium)
                Text(
                    if (sendThinkingParams) "ON for Z.ai/DeepSeek"
                    else "OFF for Custom (vLLM)",
                    style = MaterialTheme.typography.bodySmall,
                    color = TextSecondary
                )
            }
            Switch(
                checked = sendThinkingParams,
                onCheckedChange = { sendThinkingParams = it },
                colors = SwitchDefaults.colors(
                    checkedThumbColor = AccentGreen,
                    checkedTrackColor = AccentGreen.copy(alpha = 0.5f)
                )
            )
        }

        Spacer(modifier = Modifier.height(8.dp))

        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text("Stream responses", style = MaterialTheme.typography.bodyMedium)
                Text(
                    "Stream tokens live over SSE. Turn off only for servers that do not support streaming.",
                    style = MaterialTheme.typography.bodySmall,
                    color = TextSecondary
                )
            }
            Switch(
                checked = streamResponses,
                onCheckedChange = { streamResponses = it },
                modifier = Modifier.semantics {
                    contentDescription = "Toggle Stream responses"
                },
                colors = SwitchDefaults.colors(
                    checkedThumbColor = AccentGreen,
                    checkedTrackColor = AccentGreen.copy(alpha = 0.5f)
                )
            )
        }

        Spacer(modifier = Modifier.height(8.dp))

        OutlinedTextField(
            value = maxTokens,
            onValueChange = { maxTokens = it.filter { c -> c.isDigit() } },
            label = { Text("Max tokens (optional)") },
            placeholder = { Text("Blank = provider default") },
            singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
            modifier = Modifier.fillMaxWidth(),
            colors = llmFieldColors()
        )
    }

    Spacer(modifier = Modifier.height(16.dp))

    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.End
    ) {
        TextButton(onClick = onDismiss) {
            Text("Cancel", color = ErrorRed)
        }
        Spacer(modifier = Modifier.width(8.dp))
        TextButton(
            onClick = {
                val id = provider?.providerId
                    ?: "${resolvedTemplate.id.name.lowercase()}-${System.currentTimeMillis()}"
                val config = CompatibleProviderConfig(
                    id = id,
                    displayName = displayName.trim(),
                    baseUrl = baseUrl.trim(),
                    modelId = modelId.trim(),
                    thinkingEnabled = thinkingEnabled,
                    reasoningEffort = reasoningEffort,
                    sendThinkingParams = sendThinkingParams,
                    maxTokens = maxTokens.toIntOrNull(),
                    streamResponses = streamResponses
                )
                onSaveCompat(config, apiKey.takeIf { it.isNotBlank() })
            },
            enabled = canSave
        ) {
            Text("Save", color = AccentGreen)
        }
    }
}

/** One selectable card in the 3-template chooser: Z.ai · DeepSeek · Custom. */
@Composable
private fun LlmTemplateCard(
    template: LlmTemplate,
    onPick: (LlmTemplate) -> Unit,
    modifier: Modifier = Modifier
) {
    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        modifier = modifier.clickable { onPick(template) }
    ) {
        Column(modifier = Modifier.padding(horizontal = 10.dp, vertical = 12.dp)) {
            Text(
                text = template.label,
                style = MaterialTheme.typography.titleSmall,
                color = AccentGreen,
                maxLines = 1
            )
            Text(
                text = template.hint,
                style = MaterialTheme.typography.labelSmall,
                color = TextSecondary,
                maxLines = 1
            )
        }
    }
}

@Composable
private fun llmFieldColors() = OutlinedTextFieldDefaults.colors(
    focusedBorderColor = AccentGreen,
    cursorColor = AccentGreen,
    focusedLabelColor = AccentGreen
)
