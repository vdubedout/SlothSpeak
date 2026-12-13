package com.slothspeak.viewmodel

import android.app.Application
import android.content.Context
import android.content.SharedPreferences
import android.os.Looper
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.slothspeak.data.ApiKeyManager
import com.slothspeak.data.CompatibleProviderManager
import com.slothspeak.data.McpConfigManager
import com.slothspeak.data.ToolConfigManager
import com.slothspeak.data.db.SlothSpeakDatabase
import com.slothspeak.data.db.entities.Conversation
import com.slothspeak.data.db.entities.QAPair
import com.slothspeak.mcp.McpCallOutcome
import com.slothspeak.mcp.McpDiscoveryResult
import com.slothspeak.mcp.McpServerConfig
import com.slothspeak.mcp.McpServerInfo
import com.slothspeak.mcp.McpTransport
import com.slothspeak.tools.MediaStorage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import java.io.File
import java.util.Base64

@RunWith(AndroidJUnit4::class)
@Config(sdk = [34])
class ConversationMediaCleanupTest {

    private lateinit var app: Application
    private lateinit var database: SlothSpeakDatabase
    private lateinit var mediaStorage: MediaStorage
    private lateinit var prefsList: MutableList<SharedPreferences>
    private lateinit var viewModelStore: ViewModelStore

    private class NoopMcpTransport : McpTransport {
        override suspend fun discover(config: McpServerConfig, secret: String?) =
            McpDiscoveryResult.Success(McpServerInfo("noop", "1.0"), emptyList())

        override suspend fun callTool(
            config: McpServerConfig,
            secret: String?,
            toolName: String,
            argumentsJson: String
        ) = McpCallOutcome("ok", isError = false)

        override suspend fun closeSession(serverId: String) = Unit
        override suspend fun closeAllSessions() = Unit
    }

    @Before
    fun setUp() {
        app = ApplicationProvider.getApplicationContext()
        database = SlothSpeakDatabase.getInstance(app)
        runBlocking {
            database.conversationDao().clearAll()
        }
        mediaStorage = MediaStorage(app)
        mediaStorage.deleteAllMedia()
        prefsList = mutableListOf()
        viewModelStore = ViewModelStore()
    }

    @After
    fun tearDown() {
        viewModelStore.clear()
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        runBlocking {
            database.conversationDao().clearAll()
        }
        mediaStorage.deleteAllMedia()
        prefsList.forEach { it.edit().clear().commit() }
    }

    private fun freshPrefs(name: String): SharedPreferences =
        app.getSharedPreferences(name, Context.MODE_PRIVATE).also {
            it.edit().clear().commit()
            prefsList.add(it)
        }

    private fun createSettingsViewModel(): SettingsViewModel {
        val factory = object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T {
                return SettingsViewModel(
                    application = app,
                    toolConfigManager = ToolConfigManager(
                        freshPrefs("cmc_tool_cfg"),
                        freshPrefs("cmc_tool_sec")
                    ),
                    mcpConfigManager = McpConfigManager(
                        freshPrefs("cmc_mcp_cfg"),
                        freshPrefs("cmc_mcp_sec")
                    ),
                    mcpTransport = NoopMcpTransport(),
                    apiKeyManager = ApiKeyManager(freshPrefs("cmc_api_keys")),
                    compatibleProviderManager = CompatibleProviderManager(
                        freshPrefs("cmc_compat_cfg"),
                        freshPrefs("cmc_compat_sec")
                    ),
                    ioDispatcher = Dispatchers.IO,
                    autoRefresh = false
                ) as T
            }
        }
        return ViewModelProvider(viewModelStore, factory)[SettingsViewModel::class.java]
    }

    private fun createHistoryViewModel(): HistoryViewModel {
        val factory = object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T {
                return HistoryViewModel(app) as T
            }
        }
        return ViewModelProvider(viewModelStore, factory)[HistoryViewModel::class.java]
    }

    private fun awaitJob(job: Job?, timeoutMs: Long = 5_000L) {
        if (job == null) return
        val deadline = System.nanoTime() + timeoutMs * 1_000_000L
        while (job.isActive) {
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            if (!job.isActive) break
            if (System.nanoTime() > deadline) {
                fail("Timed out waiting for coroutine job")
            }
            Thread.sleep(5)
        }
        Shadows.shadowOf(Looper.getMainLooper()).idle()
    }

    private fun seedConversationWithMedia(question: String): Pair<Long, File> = runBlocking {
        val convId = database.conversationDao().insertConversation(Conversation())
        database.conversationDao().insertQAPair(
            QAPair(
                conversationId = convId,
                questionText = question,
                answerText = "Answer",
                responseId = "resp-$convId",
                model = "test-model"
            )
        )
        val encoded = Base64.getEncoder().encodeToString(byteArrayOf(1, 2, 3, 4))
        val relPath = mediaStorage.saveBase64Image(convId, encoded, "image/png")
        assertNotNull(relPath)
        val file = mediaStorage.resolveFile(relPath!!)!!
        assertTrue(file.exists())
        convId to file
    }

    @Test
    fun historyViewModel_deleteConversation_deletesTargetMediaAndPreservesSibling() {
        val (conv1, file1) = seedConversationWithMedia("First")
        val (conv2, file2) = seedConversationWithMedia("Second")

        val historyViewModel = createHistoryViewModel()
        historyViewModel.deleteConversation(conv1)
        awaitJob(historyViewModel.lastDeleteJob)

        assertFalse("Deleted conversation media file must be removed", file1.exists())
        assertFalse("Deleted conversation media dir must be removed", File(app.filesDir, "media/$conv1").exists())
        assertTrue("Sibling conversation media file must remain", file2.exists())

        val remainingCount = runBlocking { database.conversationDao().getConversationCount() }
        assertEquals(1, remainingCount)
        assertEquals(0, runBlocking { database.conversationDao().getQAPairCountForConversation(conv1) })
        assertEquals(1, runBlocking { database.conversationDao().getQAPairCountForConversation(conv2) })
    }

    @Test
    fun settingsViewModel_deleteConversation_deletesTargetMediaAndPreservesSibling() {
        val (conv1, file1) = seedConversationWithMedia("First")
        val (conv2, file2) = seedConversationWithMedia("Second")

        val settingsViewModel = createSettingsViewModel()
        settingsViewModel.deleteConversation(conv1)
        awaitJob(settingsViewModel.lastHistoryMutationJob)
        awaitJob(settingsViewModel.lastRefreshJob)

        assertFalse("Deleted conversation media file must be removed", file1.exists())
        assertFalse("Deleted conversation media dir must be removed", File(app.filesDir, "media/$conv1").exists())
        assertTrue("Sibling conversation media file must remain", file2.exists())
        assertEquals(1, runBlocking { database.conversationDao().getConversationCount() })
        assertEquals(1, runBlocking { database.conversationDao().getQAPairCountForConversation(conv2) })
    }

    @Test
    fun settingsViewModel_confirmClearHistory_deletesAllMediaAndConversations() {
        val (_, file1) = seedConversationWithMedia("First")
        val (_, file2) = seedConversationWithMedia("Second")

        val settingsViewModel = createSettingsViewModel()
        settingsViewModel.confirmClearHistory()
        awaitJob(settingsViewModel.lastHistoryMutationJob)

        assertFalse(file1.exists())
        assertFalse(file2.exists())
        assertFalse("Media root directory must be removed on clearAll", File(app.filesDir, "media").exists())
        assertEquals(0, runBlocking { database.conversationDao().getConversationCount() })
    }

    @Test
    fun settingsViewModel_deleteConversationAudioOnly_preservesConversationMedia() {
        val (conv1, file1) = seedConversationWithMedia("Audio only test")

        val settingsViewModel = createSettingsViewModel()
        settingsViewModel.deleteConversationAudioOnly(conv1)
        awaitJob(settingsViewModel.lastHistoryMutationJob)
        awaitJob(settingsViewModel.lastRefreshJob)

        assertTrue("Deleting audio only must NOT delete conversation media", file1.exists())
    }
}
