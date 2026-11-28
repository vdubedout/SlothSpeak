package com.slothspeak.ui

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Surface
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import com.github.takahirom.roborazzi.RoborazziOptions
import com.github.takahirom.roborazzi.RoborazziRule
import com.github.takahirom.roborazzi.RoborazziTaskType
import com.github.takahirom.roborazzi.captureRoboImage
import com.slothspeak.ui.components.QAPairCard
import com.slothspeak.ui.theme.SlothSpeakTheme
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Screenshot coverage for markdown-rendered LLM answers inside QAPairCard:
 * headings, bold/italic, inline code, a fenced code block with Copy button,
 * ordered/unordered lists, a blockquote, a link and a GFM table. Also covers
 * the plain-text answer path to guarantee zero visual regression for
 * non-markdown answers.
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34], qualifiers = "w411dp-h891dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class MarkdownScreenshotTest {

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

    private val richMarkdown = """
        # Formatting Demo

        SlothSpeak renders **bold**, *italic*, ***both***, ~~struck through~~
        and `inline_code` spans cleanly.

        ## Steps

        1. Record your question
        2. Hear the **answer**
           - sub-step alpha
           - sub-step beta

        > Quotes get an accent bar like this one.

        ```kotlin
        fun greet() = "hola"
        ```

        | Feature | Status |
        | ------- | ------ |
        | Tables | works |

        ---

        Docs: https://example.com/docs
    """.trimIndent()

    @Test
    fun qaPairCard_richMarkdown_png() {
        rule.setContent {
            SlothSpeakTheme {
                Surface(modifier = Modifier.fillMaxWidth()) {
                    QAPairCard(
                        questionText = "Can you render markdown?",
                        answerText = richMarkdown,
                        timestamp = 1700000000000L,
                        audioFiles = null,
                        onReplayClick = null,
                        model = "gpt-6.2-astra",
                        llmResponseSeconds = 5
                    )
                }
            }
        }
        rule.waitForIdle()

        // Headings
        rule.onNodeWithText("Formatting Demo").assertExists()
        rule.onNodeWithText("Steps").assertExists()

        // Emphasis + inline code live inside the same paragraph text node
        // (source is hard-wrapped across two lines, joined as a line break)
        rule.onNodeWithText(
            "SlothSpeak renders bold, italic, both, struck through\nand " +
                "inline_code spans cleanly.",
            substring = true
        ).assertExists()

        // Ordered list + nested unordered list
        rule.onNodeWithText("1.", substring = true).assertExists()
        rule.onNodeWithText("Record your question").assertExists()
        rule.onNodeWithText("sub-step alpha").assertExists()
        rule.onNodeWithText("sub-step beta").assertExists()

        // Blockquote
        rule.onNodeWithText("Quotes get an accent bar like this one.").assertExists()

        // Fenced code block + its copy button
        rule.onNodeWithText("fun greet() = \"hola\"").assertExists()
        rule.onNodeWithText("kotlin").assertExists()
        rule.onNodeWithContentDescription("Copy code").assertExists()

        // Table cells
        rule.onNodeWithText("Feature").assertExists()
        rule.onNodeWithText("Status").assertExists()
        rule.onNodeWithText("works").assertExists()

        // Link label from the autolinked bare URL
        rule.onNodeWithText("https://example.com/docs", substring = true).assertExists()

        // Question stays plain and the standard card copy button is present
        rule.onNodeWithText("Can you render markdown?").assertExists()
        rule.onNodeWithContentDescription("Copy").assertExists()

        rule.onRoot().captureRoboImage("build/ui-screenshots/qaPairCard_richMarkdown.png")
    }

    @Test
    fun qaPairCard_plainTextAnswer_unchanged_png() {
        rule.setContent {
            SlothSpeakTheme {
                Surface(modifier = Modifier.fillMaxWidth()) {
                    QAPairCard(
                        questionText = "What is the capital of France?",
                        answerText = "The capital of France is Paris. It has been the " +
                            "country's center of politics, culture, and economy for centuries.",
                        timestamp = 1700000000000L,
                        audioFiles = null,
                        onReplayClick = null,
                        model = "gpt-5.5",
                        llmResponseSeconds = 4
                    )
                }
            }
        }
        rule.waitForIdle()

        // Plain answers must render exactly as before (single clean text node)
        rule.onNodeWithText(
            "The capital of France is Paris. It has been the " +
                "country's center of politics, culture, and economy for centuries."
        ).assertExists()
        rule.onNodeWithContentDescription("Copy").assertExists()

        rule.onRoot().captureRoboImage("build/ui-screenshots/qaPairCard_plainAnswer.png")
    }

    @Test
    fun qaPairCard_codeBlockCopyButton_clicks() {
        rule.setContent {
            SlothSpeakTheme {
                Surface(modifier = Modifier.fillMaxWidth()) {
                    QAPairCard(
                        questionText = "q",
                        answerText = "```\ncopy me\n```",
                        timestamp = 1700000000000L,
                        audioFiles = null,
                        onReplayClick = null
                    )
                }
            }
        }
        rule.waitForIdle()

        rule.onNodeWithText("copy me").assertExists()
        // Click must not throw (clipboard write is safe on Robolectric)
        rule.onNodeWithContentDescription("Copy code").performClick()
        rule.waitForIdle()
        rule.onNodeWithText("copy me").assertExists()
    }
}
