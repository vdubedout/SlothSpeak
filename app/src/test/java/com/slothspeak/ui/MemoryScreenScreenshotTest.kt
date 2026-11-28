package com.slothspeak.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Surface
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.github.takahirom.roborazzi.RoborazziOptions
import com.github.takahirom.roborazzi.RoborazziRule
import com.github.takahirom.roborazzi.RoborazziTaskType
import com.github.takahirom.roborazzi.captureRoboImage
import com.slothspeak.ui.screens.MemoryDialogSurface
import com.slothspeak.ui.screens.MemoryEditDialogContent
import com.slothspeak.ui.screens.MemoryScreenContent
import com.slothspeak.ui.theme.SlothSpeakTheme
import com.slothspeak.viewmodel.MemoryConversationItem
import com.slothspeak.viewmodel.MemoryScreenState
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Screenshot/behaviour coverage for the dedicated Memory page (issue #18): the About me
 * editor, the auto-summarise toggle, the conversation browser and the memory edit dialog.
 *
 * PNGs are written under `build/ui-screenshots` and are never committed.
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34], qualifiers = "w411dp-h891dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class MemoryScreenScreenshotTest {

    @get:Rule
    val roborazziRule = RoborazziRule(
        options = RoborazziRule.Options(
            roborazziOptions = RoborazziOptions(
                taskType = RoborazziTaskType.Record
            )
        )
    )

    @get:Rule
    val rule = createComposeRule()

    private val conversations = listOf(
        MemoryConversationItem(
            conversationId = 7,
            title = "Where do sloths live?",
            createdAt = 1_700_000_000_000L,
            summary = "The user asked about sloth habitats and preferred a short, factual answer.",
            keywords = "sloth, habitat, rainforest",
            updatedAt = 1_700_000_100_000L
        ),
        MemoryConversationItem(
            conversationId = 8,
            title = "Planning a trip to Kyoto",
            createdAt = 1_700_100_000_000L,
            summary = null,
            keywords = null,
            updatedAt = null
        )
    )

    private val baseState = MemoryScreenState(
        aboutMe = "I am a software engineer in Berlin. I prefer concise, practical answers.",
        autoSummarize = true,
        conversations = conversations
    )

    @Test
    fun memoryScreen_showsProfileToggleAndConversationBrowser_png() {
        rule.setContent {
            SlothSpeakTheme {
                Surface(modifier = Modifier.fillMaxSize()) {
                    MemoryScreenContent(
                        state = baseState,
                        onBack = {},
                        onSaveAboutMe = {},
                        onClearAboutMe = {},
                        onSetAutoSummarize = {},
                        onShowClearAllDialog = {},
                        onDismissClearAllDialog = {},
                        onConfirmClearAllMemories = {},
                        onSelectConversation = {},
                        onEditSummary = {},
                        onEditKeywords = {},
                        onSaveMemory = {},
                        onDeleteMemory = {},
                        onDismissEditor = {}
                    )
                }
            }
        }
        rule.waitForIdle()

        rule.onNodeWithText("Memory").assertExists()
        rule.onNodeWithText("About me").assertExists()
        rule.onNodeWithText("Always included in the system prompt for every conversation.").assertExists()
        rule.onNodeWithText("Auto-summarize conversations").assertExists()
        rule.onNodeWithText("Clear All Memories").assertExists()
        rule.onNodeWithText("Conversations").assertExists()
        rule.onNodeWithText("No memory yet").assertExists()
        rule.onNodeWithText("Where do sloths live?").assertExists()

        rule.onRoot().captureRoboImage("build/ui-screenshots/memoryScreen.png")
    }

    @Test
    fun memoryEditDialog_showsSummaryKeywordsAndDelete_png() {
        val editing = baseState.copy(
            editingConversationId = 7,
            editingConversationTitle = "Where do sloths live?",
            editSummary = "The user asked about sloth habitats and preferred a short answer.",
            editKeywords = "sloth, habitat, rainforest"
        )
        val events = mutableListOf<String>()
        // Robolectric never reports the Compose clock idle for a text field inside a dialog
        // window, so render the exact dialog surface + content the production dialog hosts.
        rule.setContent {
            SlothSpeakTheme {
                Surface(modifier = Modifier.fillMaxSize()) {
                    Box(contentAlignment = Alignment.Center) {
                        MemoryDialogSurface {
                            MemoryEditDialogContent(
                                state = editing,
                                onEditSummary = { events.add("summary:$it") },
                                onEditKeywords = { events.add("keywords:$it") },
                                onSave = { events.add("save") },
                                onDelete = { events.add("delete") },
                                onDismiss = { events.add("dismiss") }
                            )
                        }
                    }
                }
            }
        }
        rule.waitForIdle()

        rule.onNodeWithText("Memory for Where do sloths live?").assertExists()
        rule.onNodeWithText("Summary", useUnmergedTree = true).assertExists()
        rule.onNodeWithText("Keywords (comma-separated)", useUnmergedTree = true).assertExists()
        rule.onNodeWithText("Leaving the summary empty deletes this memory.").assertExists()
        rule.onNodeWithText("Delete memory").assertExists()
        rule.onNodeWithText("Cancel").assertExists()
        rule.onNodeWithText("Save").assertExists()

        rule.onRoot().captureRoboImage("build/ui-screenshots/memoryEditDialog.png")

        rule.onNodeWithText("Delete memory").performClick()
        rule.onNodeWithText("Save").performClick()
        org.junit.Assert.assertEquals(listOf("delete", "save"), events)
    }

    @Test
    fun memoryEditDialog_saveDisabledWhenSummaryEmpty() {
        val editing = baseState.copy(
            editingConversationId = 7,
            editingConversationTitle = "Where do sloths live?",
            editSummary = "   ",
            editKeywords = "sloth"
        )
        rule.setContent {
            SlothSpeakTheme {
                Surface(modifier = Modifier.fillMaxSize()) {
                    Box(contentAlignment = Alignment.Center) {
                        MemoryDialogSurface {
                            MemoryEditDialogContent(
                                state = editing,
                                onEditSummary = {},
                                onEditKeywords = {},
                                onSave = {},
                                onDelete = {},
                                onDismiss = {}
                            )
                        }
                    }
                }
            }
        }
        rule.waitForIdle()

        rule.onNodeWithText("Save").assertIsNotEnabled()
    }

    @Test
    fun clearAllConfirmation_png() {
        rule.setContent {
            SlothSpeakTheme {
                Surface(modifier = Modifier.fillMaxSize()) {
                    MemoryScreenContent(
                        state = baseState.copy(showClearAllDialog = true),
                        onBack = {},
                        onSaveAboutMe = {},
                        onClearAboutMe = {},
                        onSetAutoSummarize = {},
                        onShowClearAllDialog = {},
                        onDismissClearAllDialog = {},
                        onConfirmClearAllMemories = {},
                        onSelectConversation = {},
                        onEditSummary = {},
                        onEditKeywords = {},
                        onSaveMemory = {},
                        onDeleteMemory = {},
                        onDismissEditor = {}
                    )
                }
            }
        }
        rule.waitForIdle()

        rule.onNodeWithText("Clear all memories?").assertExists()
        rule.onNodeWithText("Clear All").assertExists()

        rule.onRoot().captureRoboImage("build/ui-screenshots/memoryClearAllDialog.png")
    }

    @Test
    fun emptyConversationBrowser_showsHint() {
        rule.setContent {
            SlothSpeakTheme {
                Surface(modifier = Modifier.fillMaxSize()) {
                    MemoryScreenContent(
                        state = baseState.copy(conversations = emptyList()),
                        onBack = {},
                        onSaveAboutMe = {},
                        onClearAboutMe = {},
                        onSetAutoSummarize = {},
                        onShowClearAllDialog = {},
                        onDismissClearAllDialog = {},
                        onConfirmClearAllMemories = {},
                        onSelectConversation = {},
                        onEditSummary = {},
                        onEditKeywords = {},
                        onSaveMemory = {},
                        onDeleteMemory = {},
                        onDismissEditor = {}
                    )
                }
            }
        }
        rule.waitForIdle()

        rule.onNodeWithText("No conversations yet. Memories appear here after your first answer.")
            .assertExists()
        rule.onAllNodesWithText("No memory yet").assertCountEquals(0)
    }
}
