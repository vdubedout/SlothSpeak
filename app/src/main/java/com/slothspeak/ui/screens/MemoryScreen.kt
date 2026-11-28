package com.slothspeak.ui.screens

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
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
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.slothspeak.ui.theme.AccentGreen
import com.slothspeak.ui.theme.ErrorRed
import com.slothspeak.ui.theme.TextSecondary
import com.slothspeak.viewmodel.MemoryConversationItem
import com.slothspeak.viewmodel.MemoryScreenState
import com.slothspeak.viewmodel.MemoryViewModel
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Dedicated Memory page (issue #18): the always-injected "About me" profile, the background
 * summarisation toggle, and a browser where every conversation's memory can be read, edited
 * or deleted. The page is one [LazyColumn] (like HistoryScreen) so an unbounded conversation
 * history only composes the cards on screen.
 */
@Composable
fun MemoryScreen(
    viewModel: MemoryViewModel,
    onBack: () -> Unit
) {
    val state by viewModel.state.collectAsState()
    MemoryScreenContent(
        state = state,
        onBack = onBack,
        onSaveAboutMe = { viewModel.saveAboutMe(it) },
        onClearAboutMe = { viewModel.clearAboutMe() },
        onSetAutoSummarize = { viewModel.setAutoSummarize(it) },
        onShowClearAllDialog = { viewModel.showClearAllDialog() },
        onDismissClearAllDialog = { viewModel.dismissClearAllDialog() },
        onConfirmClearAllMemories = { viewModel.confirmClearAllMemories() },
        onSelectConversation = { viewModel.selectConversation(it) },
        onEditSummary = { viewModel.updateEditSummary(it) },
        onEditKeywords = { viewModel.updateEditKeywords(it) },
        onSaveMemory = { viewModel.saveEditedMemory() },
        onDeleteMemory = { viewModel.deleteEditedMemory() },
        onDismissEditor = { viewModel.dismissEditor() }
    )
}

/** Stateless body so screenshot tests can render every section and dialog. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun MemoryScreenContent(
    state: MemoryScreenState,
    onBack: () -> Unit,
    onSaveAboutMe: (String) -> Unit,
    onClearAboutMe: () -> Unit,
    onSetAutoSummarize: (Boolean) -> Unit,
    onShowClearAllDialog: () -> Unit,
    onDismissClearAllDialog: () -> Unit,
    onConfirmClearAllMemories: () -> Unit,
    onSelectConversation: (Long) -> Unit,
    onEditSummary: (String) -> Unit,
    onEditKeywords: (String) -> Unit,
    onSaveMemory: () -> Unit,
    onDeleteMemory: () -> Unit,
    onDismissEditor: () -> Unit
) {
    var aboutMeText by remember(state.aboutMe) { mutableStateOf(state.aboutMe) }
    val dateFormat = remember { SimpleDateFormat("MMM d, yyyy 'at' h:mm a", Locale.getDefault()) }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            TopAppBar(
                title = { Text("Memory", style = MaterialTheme.typography.headlineMedium) },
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
        // Lazy, like HistoryScreen/MainScreen, so an unbounded conversation history keeps
        // scrolling smoothly: only the visible cards are composed. The About me draft lives in
        // `aboutMeText` above the list, so it survives the header item being disposed while the
        // user scrolls down to the conversation cards and back.
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .padding(horizontal = 16.dp)
        ) {
            item(key = "about-me") {
                // ---- About me ----
                SectionHeader("About me")
                Card(
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(modifier = Modifier.padding(16.dp)) {
                        Text(
                            text = "Always included in the system prompt for every conversation.",
                            style = MaterialTheme.typography.bodySmall,
                            color = TextSecondary
                        )
                        Spacer(modifier = Modifier.height(8.dp))
                        OutlinedTextField(
                            value = aboutMeText,
                            onValueChange = { aboutMeText = it },
                            label = { Text("What the assistant should know about you") },
                            placeholder = {
                                Text("e.g. I am a software engineer in Berlin. Prefer concise answers.")
                            },
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(140.dp),
                            maxLines = 6,
                            colors = memoryFieldColors()
                        )
                        Spacer(modifier = Modifier.height(8.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(
                                onClick = { onSaveAboutMe(aboutMeText) },
                                enabled = aboutMeText.trim() != state.aboutMe,
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = AccentGreen,
                                    contentColor = MaterialTheme.colorScheme.onPrimary
                                )
                            ) {
                                Text("Save")
                            }
                            OutlinedButton(
                                onClick = {
                                    aboutMeText = ""
                                    onClearAboutMe()
                                },
                                colors = ButtonDefaults.outlinedButtonColors(contentColor = ErrorRed),
                                enabled = aboutMeText.isNotEmpty() || state.aboutMe.isNotEmpty()
                            ) {
                                Text("Clear")
                            }
                        }
                    }
                }

                Spacer(modifier = Modifier.height(24.dp))
            }

            item(key = "summarisation") {
                // ---- Summarisation settings ----
                SectionHeader("Conversation memory")
                Card(
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(modifier = Modifier.padding(16.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = "Auto-summarize conversations",
                                    style = MaterialTheme.typography.bodyLarge
                                )
                                Text(
                                    text = "After each answer, write a short summary and keywords in " +
                                        "the background — while the reply is read aloud.",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = TextSecondary
                                )
                            }
                            Spacer(modifier = Modifier.width(12.dp))
                            Switch(
                                checked = state.autoSummarize,
                                onCheckedChange = onSetAutoSummarize,
                                colors = SwitchDefaults.colors(
                                    checkedThumbColor = AccentGreen,
                                    checkedTrackColor = AccentGreen.copy(alpha = 0.5f),
                                    uncheckedThumbColor = Color.Gray,
                                    uncheckedTrackColor = Color.Gray.copy(alpha = 0.5f),
                                    uncheckedBorderColor = Color.Gray
                                )
                            )
                        }
                        Spacer(modifier = Modifier.height(12.dp))
                        OutlinedButton(
                            onClick = onShowClearAllDialog,
                            colors = ButtonDefaults.outlinedButtonColors(contentColor = ErrorRed),
                            enabled = state.conversations.any { it.hasMemory }
                        ) {
                            Icon(Icons.Default.Delete, contentDescription = null, modifier = Modifier.width(18.dp))
                            Spacer(modifier = Modifier.width(8.dp))
                            Text("Clear All Memories")
                        }
                    }
                }

                Spacer(modifier = Modifier.height(24.dp))
            }

            item(key = "conversations-header") {
                // ---- Conversation browser ----
                SectionHeader("Conversations")
                if (state.conversations.isEmpty()) {
                    Text(
                        text = "No conversations yet. Memories appear here after your first answer.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = TextSecondary,
                        modifier = Modifier.padding(vertical = 8.dp)
                    )
                }
            }

            // One list entry per conversation, keyed by id so edits/deletes don't reshuffle
            // the composed cards.
            items(state.conversations, key = { it.conversationId }) { item ->
                MemoryConversationRow(
                    item = item,
                    dateFormat = dateFormat,
                    onClick = { onSelectConversation(item.conversationId) }
                )
                Spacer(modifier = Modifier.height(8.dp))
            }

            item(key = "footer") {
                Spacer(modifier = Modifier.height(16.dp))
            }
        }
    }

    if (state.editingConversationId != null) {
        MemoryEditDialog(
            state = state,
            onEditSummary = onEditSummary,
            onEditKeywords = onEditKeywords,
            onSave = onSaveMemory,
            onDelete = onDeleteMemory,
            onDismiss = onDismissEditor
        )
    }

    if (state.showClearAllDialog) {
        AlertDialog(
            onDismissRequest = onDismissClearAllDialog,
            title = { Text("Clear all memories?") },
            text = {
                Text(
                    "Every conversation summary and keyword set will be deleted. " +
                        "Conversations themselves and your About me text are kept."
                )
            },
            confirmButton = {
                TextButton(onClick = onConfirmClearAllMemories) {
                    Text("Clear All", color = ErrorRed)
                }
            },
            dismissButton = {
                TextButton(onClick = onDismissClearAllDialog) {
                    Text("Cancel")
                }
            }
        )
    }
}

@Composable
private fun MemoryConversationRow(
    item: MemoryConversationItem,
    dateFormat: SimpleDateFormat,
    onClick: () -> Unit
) {
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick),
        shape = RoundedCornerShape(12.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = item.title,
                        style = MaterialTheme.typography.bodyLarge,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = dateFormat.format(Date(item.createdAt)),
                        style = MaterialTheme.typography.bodySmall,
                        color = TextSecondary
                    )
                }
                Icon(
                    Icons.Default.Edit,
                    contentDescription = "Edit memory for ${item.title}",
                    tint = AccentGreen
                )
            }
            Spacer(modifier = Modifier.height(8.dp))
            if (item.hasMemory) {
                Text(
                    text = item.summary.orEmpty(),
                    style = MaterialTheme.typography.bodyMedium,
                    maxLines = 3,
                    overflow = TextOverflow.Ellipsis
                )
                if (!item.keywords.isNullOrBlank()) {
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = item.keywords,
                        style = MaterialTheme.typography.bodySmall,
                        color = AccentGreen,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            } else {
                Surface(
                    shape = RoundedCornerShape(6.dp),
                    color = TextSecondary.copy(alpha = 0.15f)
                ) {
                    Text(
                        text = "No memory yet",
                        style = MaterialTheme.typography.labelMedium,
                        color = TextSecondary,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp)
                    )
                }
            }
        }
    }
}

/**
 * Edit dialog for one conversation's memory.
 *
 * The dialog only supplies the window: the pixels live in [MemoryDialogSurface] and
 * [MemoryEditDialogContent], which screenshot tests render directly. Robolectric never
 * reports the Compose clock idle while an `OutlinedTextField` is hosted inside a dialog
 * window (the test idling strategy spins forever), so the tests compose the same surface
 * and content instead of a real `Dialog`.
 */
@Composable
internal fun MemoryEditDialog(
    state: MemoryScreenState,
    onEditSummary: (String) -> Unit,
    onEditKeywords: (String) -> Unit,
    onSave: () -> Unit,
    onDelete: () -> Unit,
    onDismiss: () -> Unit
) {
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        MemoryDialogSurface {
            MemoryEditDialogContent(
                state = state,
                onEditSummary = onEditSummary,
                onEditKeywords = onEditKeywords,
                onSave = onSave,
                onDelete = onDelete,
                onDismiss = onDismiss
            )
        }
    }
}

/** Material dialog chrome (shape, container colour, elevation, padding) for [MemoryEditDialog]. */
@Composable
internal fun MemoryDialogSurface(content: @Composable ColumnScope.() -> Unit) {
    Surface(
        shape = MaterialTheme.shapes.extraLarge,
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        tonalElevation = 6.dp,
        modifier = Modifier
            .widthIn(min = 280.dp, max = 560.dp)
            .fillMaxWidth()
    ) {
        Column(modifier = Modifier.padding(24.dp), content = content)
    }
}

/** Body of the memory edit dialog: summary, keywords and the delete/save actions. */
@Composable
internal fun MemoryEditDialogContent(
    state: MemoryScreenState,
    onEditSummary: (String) -> Unit,
    onEditKeywords: (String) -> Unit,
    onSave: () -> Unit,
    onDelete: () -> Unit,
    onDismiss: () -> Unit
) {
    Text(
        text = "Memory for ${state.editingConversationTitle}",
        style = MaterialTheme.typography.headlineSmall
    )
    Spacer(modifier = Modifier.height(12.dp))
    Text(
        text = "This is what the assistant remembers about the conversation. " +
            "You can edit everything.",
        style = MaterialTheme.typography.bodySmall,
        color = TextSecondary
    )
    Spacer(modifier = Modifier.height(16.dp))
    OutlinedTextField(
        value = state.editSummary,
        onValueChange = onEditSummary,
        label = { Text("Summary") },
        modifier = Modifier.fillMaxWidth(),
        minLines = 3,
        maxLines = 6,
        colors = memoryFieldColors()
    )
    Spacer(modifier = Modifier.height(8.dp))
    OutlinedTextField(
        value = state.editKeywords,
        onValueChange = onEditKeywords,
        label = { Text("Keywords (comma-separated)") },
        modifier = Modifier.fillMaxWidth(),
        singleLine = true,
        colors = memoryFieldColors()
    )
    Spacer(modifier = Modifier.height(4.dp))
    Text(
        text = "Leaving the summary empty deletes this memory.",
        style = MaterialTheme.typography.bodySmall,
        color = TextSecondary
    )
    Spacer(modifier = Modifier.height(12.dp))
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.End,
        verticalAlignment = Alignment.CenterVertically
    ) {
        TextButton(onClick = onDelete) {
            Text("Delete memory", color = ErrorRed)
        }
        TextButton(onClick = onDismiss) {
            Text("Cancel", color = TextSecondary)
        }
        TextButton(onClick = onSave, enabled = state.editSummary.isNotBlank()) {
            Text("Save", color = AccentGreen)
        }
    }
}

@Composable
private fun memoryFieldColors() = OutlinedTextFieldDefaults.colors(
    focusedBorderColor = AccentGreen,
    cursorColor = AccentGreen,
    focusedLabelColor = AccentGreen
)
