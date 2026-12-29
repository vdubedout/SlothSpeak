package com.slothspeak.ui.components

import android.content.ClipboardManager
import android.content.Context
import android.widget.Magnifier
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.contextmenu.data.TextContextMenuItem
import androidx.compose.foundation.text.contextmenu.data.TextContextMenuKeys
import androidx.compose.foundation.text.contextmenu.data.TextContextMenuSession
import androidx.compose.foundation.text.contextmenu.provider.LocalTextContextMenuToolbarProvider
import androidx.compose.foundation.text.contextmenu.provider.TextContextMenuDataProvider
import androidx.compose.foundation.text.contextmenu.provider.TextContextMenuProvider
import androidx.compose.material3.Surface
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.slothspeak.tools.ToolTraceEntry
import com.slothspeak.ui.theme.SlothSpeakTheme
import kotlinx.coroutines.awaitCancellation
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements

/**
 * Robolectric lacks a real Surface/PixelCopy backing for [Magnifier], which
 * Compose's `SelectionContainer` invokes during long-press text selection.
 */
@Implements(Magnifier::class)
class NoOpMagnifierShadow {
    @Implementation
    protected fun show(sourceCenterX: Float, sourceCenterY: Float) {}

    @Implementation
    protected fun show(
        sourceCenterX: Float,
        sourceCenterY: Float,
        magnifierCenterX: Float,
        magnifierCenterY: Float
    ) {}

    @Implementation
    protected fun dismiss() {}

    @Implementation
    protected fun update() {}
}

/**
 * End-to-end verification of partial text selection & copy-paste inside [QAPairCard]
 * without regressing links, code block copy buttons, or non-selectable card chrome.
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34], qualifiers = "w411dp-h891dp", shadows = [NoOpMagnifierShadow::class])
class QAPairCardSelectionTest {

    @get:Rule
    val rule = createComposeRule()

    private class RecordingTextContextMenuProvider : TextContextMenuProvider {
        var currentDataProvider: TextContextMenuDataProvider? = null
            private set
        var showCalls: Int = 0
            private set

        override suspend fun showTextContextMenu(dataProvider: TextContextMenuDataProvider) {
            currentDataProvider = dataProvider
            showCalls++
            try {
                awaitCancellation()
            } finally {
                if (currentDataProvider === dataProvider) {
                    currentDataProvider = null
                }
            }
        }

        fun clickItem(key: Any) {
            val provider = checkNotNull(currentDataProvider) {
                "Text context menu was not shown (showCalls=$showCalls)"
            }
            val items = provider.data().components.filterIsInstance<TextContextMenuItem>()
            val target = items.firstOrNull { it.key == key }
                ?: error("Menu item for key $key not found in ${items.map { it.label }}")
            target.onClick(object : TextContextMenuSession {
                override fun close() {}
            })
        }
    }

    private fun readClipboardText(): String? {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        return clipboard.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.text?.toString()
    }

    private fun clearClipboard() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.clearPrimaryClip()
    }

    @Test
    fun longPressOnAnswer_selectsWordAndCopiesOnlySelectedPart() {
        clearClipboard()
        val menu = RecordingTextContextMenuProvider()

        rule.setContent {
            SlothSpeakTheme {
                CompositionLocalProvider(LocalTextContextMenuToolbarProvider provides menu) {
                    Surface(modifier = Modifier.fillMaxWidth()) {
                        QAPairCard(
                            questionText = "Tell me about Paris",
                            answerText = "Paris is famous for architecture and cuisine.",
                            timestamp = 1700000000000L,
                            audioFiles = null,
                            onReplayClick = null,
                            model = "gpt-6.2-astra",
                            llmResponseSeconds = 3
                        )
                    }
                }
            }
        }
        rule.waitForIdle()

        rule.onNodeWithText("Paris is famous for architecture and cuisine.")
            .performTouchInput { longClick(center) }
        rule.waitForIdle()

        assertTrue("Expected text selection menu to open", menu.showCalls > 0)
        rule.runOnIdle { menu.clickItem(TextContextMenuKeys.CopyKey) }
        rule.waitForIdle()

        val copied = readClipboardText()
        assertNotNull("Expected clipboard to contain selected text", copied)
        assertTrue(
            "Expected copied text '$copied' to be a non-empty subset of the answer",
            !copied.isNullOrBlank() &&
                "Paris is famous for architecture and cuisine.".contains(copied) &&
                copied != "Paris is famous for architecture and cuisine."
        )
    }

    @Test
    fun longPressAndDragAcrossMarkdownAnswer_copiesHighlightedRange() {
        clearClipboard()
        val menu = RecordingTextContextMenuProvider()

        rule.setContent {
            SlothSpeakTheme {
                CompositionLocalProvider(LocalTextContextMenuToolbarProvider provides menu) {
                    Surface(modifier = Modifier.fillMaxWidth()) {
                        QAPairCard(
                            questionText = "How do I run it?",
                            answerText = """
                                Run **gradle** with `testDebugUnitTest` to verify.

                                ```kotlin
                                fun hello() = "world"
                                ```
                            """.trimIndent(),
                            timestamp = 1700000000000L,
                            audioFiles = null,
                            onReplayClick = null
                        )
                    }
                }
            }
        }
        rule.waitForIdle()

        rule.onNodeWithText("Run gradle with", substring = true)
            .performTouchInput {
                val start = Offset(left + 8f, centerY)
                val end = Offset(right - 8f, centerY)
                down(start)
                advanceEventTime(viewConfiguration.longPressTimeoutMillis + 100L)
                moveTo(end)
                up()
            }
        rule.waitForIdle()

        rule.runOnIdle { menu.clickItem(TextContextMenuKeys.CopyKey) }
        rule.waitForIdle()

        val copied = readClipboardText()
        assertNotNull("Expected clipboard to contain highlighted markdown text", copied)
        assertTrue(
            "Expected copied text '$copied' to contain highlighted words from the paragraph",
            copied!!.contains("gradle") || copied.contains("Run")
        )
        assertFalse(
            "Expected answer selection not to include question text",
            copied.contains("How do I run it?")
        )
    }

    @Test
    fun selectAllOnAnswer_copiesOnlyAnswerAndNotQuestionOrMetadata() {
        clearClipboard()
        val menu = RecordingTextContextMenuProvider()

        rule.setContent {
            SlothSpeakTheme {
                CompositionLocalProvider(LocalTextContextMenuToolbarProvider provides menu) {
                    Surface(modifier = Modifier.fillMaxWidth()) {
                        QAPairCard(
                            questionText = "SecretQuestionHeader",
                            answerText = "First paragraph here.\n\nSecond paragraph here.",
                            timestamp = 1700000000000L,
                            audioFiles = null,
                            onReplayClick = null,
                            model = "gpt-6.2-astra",
                            llmResponseSeconds = 9
                        )
                    }
                }
            }
        }
        rule.waitForIdle()

        rule.onNodeWithText("First paragraph here.")
            .performTouchInput { longClick(center) }
        rule.waitForIdle()

        rule.runOnIdle { menu.clickItem(TextContextMenuKeys.SelectAllKey) }
        rule.waitForIdle()
        rule.runOnIdle { menu.clickItem(TextContextMenuKeys.CopyKey) }
        rule.waitForIdle()

        val copied = readClipboardText()
        assertNotNull(copied)
        assertTrue("Expected first paragraph in Select all copy, got '$copied'", copied!!.contains("First paragraph here."))
        assertTrue("Expected second paragraph in Select all copy, got '$copied'", copied.contains("Second paragraph here."))
        assertFalse("Select all on answer must not include question", copied.contains("SecretQuestionHeader"))
        assertFalse("Select all on answer must not include metadata", copied.contains("9 seconds"))
    }

    @Test
    fun longPressInsideCodeBlock_selectsCodeSubstring() {
        clearClipboard()
        val menu = RecordingTextContextMenuProvider()

        rule.setContent {
            SlothSpeakTheme {
                CompositionLocalProvider(LocalTextContextMenuToolbarProvider provides menu) {
                    Surface(modifier = Modifier.fillMaxWidth()) {
                        QAPairCard(
                            questionText = "Show code",
                            answerText = "```kotlin\nval answer = 42\n```",
                            timestamp = 1700000000000L,
                            audioFiles = null,
                            onReplayClick = null
                        )
                    }
                }
            }
        }
        rule.waitForIdle()

        rule.onNodeWithText("val answer = 42")
            .performTouchInput { longClick(center) }
        rule.waitForIdle()

        rule.runOnIdle { menu.clickItem(TextContextMenuKeys.CopyKey) }
        rule.waitForIdle()

        val copied = readClipboardText()
        assertTrue(
            "Expected copied text '$copied' to be a subset of the code block",
            !copied.isNullOrBlank() && "val answer = 42".contains(copied)
        )
    }

    @Test
    fun longPressOnQuestionAndThinking_allowsSelection() {
        clearClipboard()
        val menu = RecordingTextContextMenuProvider()

        rule.setContent {
            SlothSpeakTheme {
                CompositionLocalProvider(LocalTextContextMenuToolbarProvider provides menu) {
                    Surface(modifier = Modifier.fillMaxWidth()) {
                        QAPairCard(
                            questionText = "UniqueQuestionToken here",
                            answerText = "Short answer.",
                            timestamp = 1700000000000L,
                            audioFiles = null,
                            onReplayClick = null,
                            reasoningText = "Step one reasoning details."
                        )
                    }
                }
            }
        }
        rule.waitForIdle()

        // Select from question
        rule.onNodeWithText("UniqueQuestionToken here")
            .performTouchInput { longClick(center) }
        rule.waitForIdle()
        rule.runOnIdle { menu.clickItem(TextContextMenuKeys.CopyKey) }
        rule.waitForIdle()
        val questionCopy = readClipboardText()
        assertTrue(
            "Expected question selection copy, got '$questionCopy'",
            !questionCopy.isNullOrBlank() && "UniqueQuestionToken here".contains(questionCopy)
        )

        // Expand thinking pill and select from reasoning text
        clearClipboard()
        rule.onNodeWithText("Thought").performClick()
        rule.waitForIdle()

        rule.onNodeWithText("Step one reasoning details.")
            .performTouchInput { longClick(center) }
        rule.waitForIdle()
        rule.runOnIdle { menu.clickItem(TextContextMenuKeys.CopyKey) }
        rule.waitForIdle()
        val thinkingCopy = readClipboardText()
        assertTrue(
            "Expected thinking selection copy, got '$thinkingCopy'",
            !thinkingCopy.isNullOrBlank() && "Step one reasoning details.".contains(thinkingCopy)
        )
    }

    @Test
    fun longPressOnToolTraceResult_allowsSelection() {
        clearClipboard()
        val menu = RecordingTextContextMenuProvider()

        rule.setContent {
            SlothSpeakTheme {
                CompositionLocalProvider(LocalTextContextMenuToolbarProvider provides menu) {
                    Surface(modifier = Modifier.fillMaxWidth()) {
                        QAPairCard(
                            questionText = "Search for docs",
                            answerText = "Found the documentation.",
                            timestamp = 1700000000000L,
                            audioFiles = null,
                            onReplayClick = null,
                            toolTrace = listOf(
                                ToolTraceEntry(
                                    name = "brave_search",
                                    argumentsJson = """{"query":"compose selection"}""",
                                    resultPreview = "https://developer.android.com/compose",
                                    isError = false,
                                    durationMs = 140L
                                )
                            )
                        )
                    }
                }
            }
        }
        rule.waitForIdle()

        rule.onNodeWithContentDescription("Expand tool details").performClick()
        rule.waitForIdle()

        rule.onNodeWithText("https://developer.android.com/compose")
            .performTouchInput { longClick(center) }
        rule.waitForIdle()

        rule.runOnIdle { menu.clickItem(TextContextMenuKeys.CopyKey) }
        rule.waitForIdle()

        val copied = readClipboardText()
        assertTrue(
            "Expected tool trace result copy, got '$copied'",
            !copied.isNullOrBlank() && "https://developer.android.com/compose".contains(copied)
        )
    }

    @Test
    fun metadataIsNotSelectable_andLinksStillOpen() {
        val menu = RecordingTextContextMenuProvider()
        val opened = mutableListOf<String>()
        val fakeUriHandler = object : UriHandler {
            override fun openUri(uri: String) {
                opened += uri
            }
        }

        rule.setContent {
            SlothSpeakTheme {
                CompositionLocalProvider(
                    LocalTextContextMenuToolbarProvider provides menu,
                    LocalUriHandler provides fakeUriHandler
                ) {
                    Surface(modifier = Modifier.fillMaxWidth()) {
                        QAPairCard(
                            questionText = "Link test",
                            answerText = "[open docs](https://example.com/docs)",
                            timestamp = 1700000000000L,
                            audioFiles = null,
                            onReplayClick = null,
                            model = "gpt-6.2-astra",
                            llmResponseSeconds = 5
                        )
                    }
                }
            }
        }
        rule.waitForIdle()

        // Metadata should not trigger selection toolbar
        rule.onNodeWithText("5 seconds").performTouchInput { longClick(center) }
        rule.waitForIdle()
        assertEquals(0, menu.showCalls)

        // Tapping markdown link inside SelectionContainer still opens the URI
        // (index 0 is the inline markdown link; index 1 is the extracted SourcesRow chip).
        rule.onAllNodesWithText("open docs")[0].performClick()
        rule.waitForIdle()
        assertEquals(listOf("https://example.com/docs"), opened)
    }
}
