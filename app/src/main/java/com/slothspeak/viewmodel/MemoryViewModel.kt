package com.slothspeak.viewmodel

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.slothspeak.data.MemoryConfigManager
import com.slothspeak.data.db.SlothSpeakDatabase
import com.slothspeak.data.db.entities.ConversationMemory
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** One row in the Memory screen's conversation browser. */
data class MemoryConversationItem(
    val conversationId: Long,
    val title: String,
    val createdAt: Long,
    val summary: String?,
    val keywords: String?,
    val updatedAt: Long?
) {
    val hasMemory: Boolean get() = !summary.isNullOrBlank()
}

/** Immutable UI state for [com.slothspeak.ui.screens.MemoryScreen]. */
data class MemoryScreenState(
    val aboutMe: String = "",
    val autoSummarize: Boolean = true,
    val conversations: List<MemoryConversationItem> = emptyList(),
    /** Non-null while the per-conversation memory editor dialog is open. */
    val editingConversationId: Long? = null,
    val editingConversationTitle: String = "",
    val editSummary: String = "",
    val editKeywords: String = "",
    val showClearAllDialog: Boolean = false
)

/**
 * Backs the dedicated Memory page (issue #18): the always-injected "About me" profile,
 * the auto-summarise toggle, the conversation browser and the per-conversation memory editor.
 */
class MemoryViewModel @JvmOverloads constructor(
    application: Application,
    /** Injectable seam so the page can be unit-tested without the real prefs file. */
    private val memoryConfigManager: MemoryConfigManager = MemoryConfigManager(application)
) : AndroidViewModel(application) {

    private val database = SlothSpeakDatabase.getInstance(application)
    private val memoryDao = database.conversationMemoryDao()

    private val _state = MutableStateFlow(
        MemoryScreenState(
            aboutMe = memoryConfigManager.getAboutMe(),
            autoSummarize = memoryConfigManager.isAutoSummarizeEnabled()
        )
    )
    val state: StateFlow<MemoryScreenState> = _state

    init {
        observeConversations()
    }

    private fun observeConversations() {
        viewModelScope.launch {
            memoryDao.observeConversationOverviews().collectLatest { overviews ->
                val items = overviews.map { overview ->
                    MemoryConversationItem(
                        conversationId = overview.conversationId,
                        title = overview.title?.takeIf { it.isNotBlank() }
                            ?: "Conversation #${overview.conversationId}",
                        createdAt = overview.createdAt,
                        summary = overview.summary,
                        keywords = overview.keywords,
                        updatedAt = overview.updatedAt
                    )
                }
                _state.value = _state.value.copy(conversations = items)
            }
        }
    }

    // --- About me ---

    fun saveAboutMe(text: String) {
        memoryConfigManager.setAboutMe(text)
        _state.value = _state.value.copy(aboutMe = memoryConfigManager.getAboutMe())
    }

    fun clearAboutMe() {
        memoryConfigManager.clearAboutMe()
        _state.value = _state.value.copy(aboutMe = "")
    }

    // --- Auto summarisation ---

    fun setAutoSummarize(enabled: Boolean) {
        memoryConfigManager.setAutoSummarizeEnabled(enabled)
        _state.value = _state.value.copy(autoSummarize = enabled)
    }

    // --- Conversation memory editor ---

    /** Opens the editor for [conversationId], loading its memory (empty when none exists yet). */
    fun selectConversation(conversationId: Long) {
        viewModelScope.launch {
            val memory = withContext(Dispatchers.IO) { memoryDao.getMemory(conversationId) }
            val title = _state.value.conversations
                .firstOrNull { it.conversationId == conversationId }
                ?.title
                ?: "Conversation #$conversationId"
            _state.value = _state.value.copy(
                editingConversationId = conversationId,
                editingConversationTitle = title,
                editSummary = memory?.summary.orEmpty(),
                editKeywords = memory?.keywords.orEmpty()
            )
        }
    }

    fun updateEditSummary(text: String) {
        _state.value = _state.value.copy(editSummary = text)
    }

    fun updateEditKeywords(text: String) {
        _state.value = _state.value.copy(editKeywords = text)
    }

    fun dismissEditor() {
        _state.value = _state.value.copy(
            editingConversationId = null,
            editingConversationTitle = "",
            editSummary = "",
            editKeywords = ""
        )
    }

    /** Saves the edited summary/keywords; a blank summary deletes the memory instead. */
    fun saveEditedMemory() {
        val conversationId = _state.value.editingConversationId ?: return
        val summary = _state.value.editSummary.trim()
        val keywords = _state.value.editKeywords.trim()
        viewModelScope.launch(Dispatchers.IO) {
            if (summary.isEmpty()) {
                memoryDao.deleteMemory(conversationId)
            } else {
                val existing = memoryDao.getMemory(conversationId)
                val now = System.currentTimeMillis()
                memoryDao.upsert(
                    ConversationMemory(
                        conversationId = conversationId,
                        summary = summary,
                        keywords = keywords,
                        model = existing?.model,
                        createdAt = existing?.createdAt ?: now,
                        updatedAt = now
                    )
                )
            }
        }
        dismissEditor()
    }

    fun deleteEditedMemory() {
        val conversationId = _state.value.editingConversationId ?: return
        viewModelScope.launch(Dispatchers.IO) {
            memoryDao.deleteMemory(conversationId)
        }
        dismissEditor()
    }

    // --- Clear all ---

    fun showClearAllDialog() {
        _state.value = _state.value.copy(showClearAllDialog = true)
    }

    fun dismissClearAllDialog() {
        _state.value = _state.value.copy(showClearAllDialog = false)
    }

    fun confirmClearAllMemories() {
        viewModelScope.launch(Dispatchers.IO) {
            memoryDao.deleteAllMemories()
        }
        _state.value = _state.value.copy(showClearAllDialog = false)
    }
}
