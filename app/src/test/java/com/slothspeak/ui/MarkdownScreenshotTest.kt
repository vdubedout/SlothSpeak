package com.slothspeak.ui

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Surface
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import com.github.takahirom.roborazzi.RoborazziOptions
import com.github.takahirom.roborazzi.RoborazziRule
import com.github.takahirom.roborazzi.RoborazziTaskType
import com.github.takahirom.roborazzi.captureRoboImage
import com.slothspeak.ui.components.NoOpMagnifierShadow
import com.slothspeak.ui.components.QAPairCard
import com.slothspeak.ui.theme.SlothSpeakTheme
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Screenshot coverage for markdown-rendered LLM answers inside QAPairCard
 * (backed by mikepenz's multiplatform-markdown-renderer):
 * headings (including inline bold + link), bold/italic, inline code, a syntax-
 * highlighted fenced code block with copy header, ordered/unordered plus
 * 4-space and 8-space nested lists, a blockquote, a link, and a GFM table
 * whose cells keep inline bold / code / links. Also covers the plain-text
 * answer path to guarantee zero visual regression for non-markdown answers.
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34], qualifiers = "w411dp-h891dp", shadows = [NoOpMagnifierShadow::class])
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

        ## **Bold** heading with [a link](https://example.com/linked)

        ### Steps

        1. Record your question
        2. Hear the **answer**
           - sub-step alpha
           - sub-step beta

        - level one
            - level two
                - level three

        > Quotes get an accent bar like this one.

        ```kotlin
        fun greet() = "hola"
        ```

        | Feature | Status |
        | ------- | ------ |
        | **Tables** | `works` |
        | Links | [guide](https://example.com/table) |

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

        // Headings (inline formatting and links inside headings are preserved)
        rule.onNodeWithText("Formatting Demo").assertExists()
        rule.onNodeWithText("Steps").assertExists()
        rule.onNodeWithText("Bold heading with a link").assertExists()

        // Emphasis + inline code live inside the same paragraph text node
        rule.onNodeWithText("SlothSpeak renders bold, italic, both, struck through", substring = true)
            .assertExists()
        rule.onNodeWithText("inline_code", substring = true).assertExists()

        // Ordered list + nested unordered list (2-space)
        rule.onNodeWithText("1.", substring = true).assertExists()
        rule.onNodeWithText("Record your question").assertExists()
        rule.onNodeWithText("sub-step alpha").assertExists()
        rule.onNodeWithText("sub-step beta").assertExists()

        // 4-space (and 8-space) nested lists must nest, not render literal "- x"
        rule.onNodeWithText("level one").assertExists()
        rule.onNodeWithText("level two").assertExists()
        rule.onNodeWithText("level three").assertExists()
        rule.onAllNodesWithText("- level two").assertCountEquals(0)
        rule.onAllNodesWithText("- level three").assertCountEquals(0)

        // Blockquote
        rule.onNodeWithText("Quotes get an accent bar like this one.").assertExists()

        // Fenced code block + language header & copy control
        rule.onNodeWithText("fun greet() = \"hola\"").assertExists()
        rule.onNodeWithText("kotlin", ignoreCase = true).assertExists()
        rule.onNode(hasText("⧉") and hasClickAction()).assertExists()

        // Table cells keep inline formatting and clickable links (also extracted into SourcesRow)
        rule.onNodeWithText("Feature", substring = true).assertExists()
        rule.onNodeWithText("Status", substring = true).assertExists()
        rule.onNodeWithText("Tables", substring = true).assertExists()
        rule.onNodeWithText("works", substring = true).assertExists()
        rule.onNodeWithText("Links", substring = true).assertExists()
        rule.onAllNodesWithText("guide", substring = true).assertCountEquals(2)
        rule.onNodeWithText("Sources (3)").assertExists()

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

        // Plain answers must render cleanly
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
        rule.onNode(hasText("⧉") and hasClickAction()).performClick()
        rule.waitForIdle()
        rule.onNodeWithText("copy me").assertExists()
    }

    @Test
    fun qaPairCard_selectedAnswerHighlight_png() {
        rule.setContent {
            SlothSpeakTheme {
                Surface(modifier = Modifier.fillMaxWidth()) {
                    QAPairCard(
                        questionText = "What is the capital of France?",
                        answerText = "The capital of France is **Paris**. It has been the " +
                            "country's center of politics, culture, and economy for centuries.",
                        timestamp = 1700000000000L,
                        audioFiles = null,
                        onReplayClick = null,
                        model = "gpt-6.2-astra",
                        llmResponseSeconds = 4
                    )
                }
            }
        }
        rule.waitForIdle()

        rule.onNodeWithText("The capital of France is Paris.", substring = true)
            .performTouchInput { longClick(center) }
        rule.waitForIdle()

        rule.onRoot().captureRoboImage("build/ui-screenshots/qaPairCard_selectedAnswer.png")
    }
}
