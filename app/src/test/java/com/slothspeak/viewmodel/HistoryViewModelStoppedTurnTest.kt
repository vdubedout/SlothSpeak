package com.slothspeak.viewmodel

import android.app.Application
import android.os.Looper
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.slothspeak.data.db.SlothSpeakDatabase
import com.slothspeak.data.db.entities.Conversation
import com.slothspeak.data.db.entities.QAPair
import com.slothspeak.harness.TurnBlock
import com.slothspeak.harness.TurnTimeline
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(sdk = [34])
class HistoryViewModelStoppedTurnTest {

    private lateinit var app: Application
    private lateinit var database: SlothSpeakDatabase
    private lateinit var viewModelStore: ViewModelStore

    @Before
    fun setUp() {
        app = ApplicationProvider.getApplicationContext()
        database = SlothSpeakDatabase.getInstance(app)
        runBlocking {
            database.conversationDao().clearAll()
        }
        viewModelStore = ViewModelStore()
    }

    @After
    fun tearDown() {
        viewModelStore.clear()
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        runBlocking {
            database.conversationDao().clearAll()
        }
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

    @Test
    fun isQAPairInFlight_handlesPlaceholderStoppedAndCompletedRows() {
        val placeholder = QAPair(
            conversationId = 1L,
            questionText = "Why is the sky blue?",
            answerText = "",
            responseId = "",
            model = "test-model",
            timelineJson = null
        )
        assertTrue(isQAPairInFlight(placeholder))

        val stoppedTimelineJson = TurnTimeline.toJson(
            TurnTimeline(
                blocks = listOf(
                    TurnBlock.Thinking(id = "think-1", text = "Analyzing Rayleigh scattering...")
                ),
                wasStopped = true
            )
        )
        val stoppedEmptyAnswer = QAPair(
            conversationId = 1L,
            questionText = "Why is the sky blue?",
            answerText = "",
            responseId = "resp-1",
            model = "test-model",
            timelineJson = stoppedTimelineJson
        )
        assertFalse(isQAPairInFlight(stoppedEmptyAnswer))

        val completed = QAPair(
            conversationId = 1L,
            questionText = "Why is the sky blue?",
            answerText = "Done",
            responseId = "resp-2",
            model = "test-model",
            timelineJson = null
        )
        assertFalse(isQAPairInFlight(completed))
    }

    @Test
    fun loadConversations_reportsIsProcessingFalseForStoppedEmptyAnswerAndTrueForInFlight() {
        val stoppedTimelineJson = TurnTimeline.toJson(
            TurnTimeline(
                blocks = listOf(TurnBlock.Thinking(id = "t1", text = "Halfway thought")),
                wasStopped = true
            )
        )
        val (inFlightConvId, stoppedConvId, completedConvId) = runBlocking {
            val c1 = database.conversationDao().insertConversation(Conversation())
            database.conversationDao().insertQAPair(
                QAPair(
                    conversationId = c1,
                    questionText = "In-flight question",
                    answerText = "",
                    responseId = "",
                    model = "m",
                    timelineJson = null
                )
            )
            val c2 = database.conversationDao().insertConversation(Conversation())
            database.conversationDao().insertQAPair(
                QAPair(
                    conversationId = c2,
                    questionText = "Stopped early question",
                    answerText = "",
                    responseId = "r2",
                    model = "m",
                    timelineJson = stoppedTimelineJson
                )
            )
            val c3 = database.conversationDao().insertConversation(Conversation())
            database.conversationDao().insertQAPair(
                QAPair(
                    conversationId = c3,
                    questionText = "Completed question",
                    answerText = "Done",
                    responseId = "r3",
                    model = "m",
                    timelineJson = null
                )
            )
            Triple(c1, c2, c3)
        }

        val viewModel = createHistoryViewModel()
        val deadline = System.nanoTime() + 5_000_000_000L
        while (viewModel.conversations.value.size < 3 && System.nanoTime() < deadline) {
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(5)
        }
        Shadows.shadowOf(Looper.getMainLooper()).idle()

        val byId = viewModel.conversations.value.associateBy { it.conversation.id }
        assertEquals(3, byId.size)
        assertTrue(byId.getValue(inFlightConvId).isProcessing)
        assertFalse(byId.getValue(stoppedConvId).isProcessing)
        assertFalse(byId.getValue(completedConvId).isProcessing)
    }
}
