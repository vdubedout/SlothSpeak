package com.slothspeak.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Surface
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeDown
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.github.takahirom.roborazzi.RoborazziOptions
import com.github.takahirom.roborazzi.RoborazziRule
import com.github.takahirom.roborazzi.RoborazziTaskType
import com.github.takahirom.roborazzi.captureRoboImage
import com.slothspeak.harness.HttpCallDetails
import com.slothspeak.harness.McpCallDetails
import com.slothspeak.harness.SteerStatus
import com.slothspeak.harness.ToolBlockKind
import com.slothspeak.harness.ToolBlockStatus
import com.slothspeak.harness.TurnBlock
import com.slothspeak.harness.TurnTimeline
import com.slothspeak.ui.components.ThinkingBlockCard
import com.slothspeak.ui.components.ThinkingDisplayMode
import com.slothspeak.ui.components.ThinkingExpandedDialogContent
import com.slothspeak.ui.components.ToolCallBlockCard
import com.slothspeak.ui.components.TurnTimelineView
import com.slothspeak.ui.components.sanitizeStreamingMarkdown
import com.slothspeak.ui.theme.SlothSpeakTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Compose UI and Roborazzi screenshot coverage for Wave 2A timeline components:
 * [ThinkingBlockCard], [ToolCallBlockCard], and [TurnTimelineView].
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34], qualifiers = "w411dp-h891dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class TimelineUiScreenshotTest {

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

    private val longReasoningText = (1..24).joinToString("\n") { step ->
        "Step $step: Evaluating tool outputs, cross-checking timeline block invariants, and verifying latency."
    }

    // ========================
    //  1. ThinkingBlockCard (streaming 8-line box + expanded modal)
    // ========================

    @Test
    fun thinkingBlock_streamingCompactLive_andLatestPill_png() {
        val block = TurnBlock.Thinking(
            id = "think-live",
            text = longReasoningText,
            durationMs = 12_000L,
            isStreaming = true
        )

        rule.setContent {
            SlothSpeakTheme {
                Surface(modifier = Modifier.fillMaxWidth()) {
                    Column(modifier = Modifier.padding(16.dp)) {
                        ThinkingBlockCard(block = block)
                    }
                }
            }
        }
        rule.waitForIdle()

        rule.onNodeWithText("Thinking… 12s").assertExists()
        rule.onNodeWithContentDescription("Expand thinking").assertExists()
        rule.onNodeWithContentDescription("Collapse thinking").assertExists()
        // Auto-scrolled to bottom so the latest step is present
        rule.onNodeWithText("Step 24:", substring = true).assertExists()

        rule.onRoot().captureRoboImage("build/ui-screenshots/thinkingBlock_streamingLive.png")

        // Manual scroll up pauses auto-scroll and shows the "Latest ↓" pill
        rule.onNodeWithText("Step 24:", substring = true).performTouchInput {
            swipeDown()
        }
        rule.waitForIdle()

        rule.onNodeWithText("Latest ↓").assertExists()
        rule.onNodeWithText("Latest ↓").performClick()
        rule.waitForIdle()
        rule.onAllNodesWithText("Latest ↓").assertCountEquals(0)
    }

    @Test
    fun thinkingBlock_expandedModalContent_png() {
        var dismissClicks = 0
        val block = TurnBlock.Thinking(
            id = "think-modal",
            text = longReasoningText,
            durationMs = 18_000L,
            isStreaming = false
        )

        rule.setContent {
            SlothSpeakTheme {
                Surface(modifier = Modifier.fillMaxSize()) {
                    Box(
                        modifier = Modifier.fillMaxSize(),
                        contentAlignment = Alignment.Center
                    ) {
                        ThinkingExpandedDialogContent(
                            block = block,
                            onDismiss = { dismissClicks++ }
                        )
                    }
                }
            }
        }
        rule.waitForIdle()

        rule.onNodeWithText("Thought for 18s").assertExists()
        rule.onNodeWithText("Step 1:", substring = true).assertExists()
        rule.onNodeWithContentDescription("Copy thinking").assertExists()
        rule.onNodeWithContentDescription("Close").assertExists()

        rule.onRoot().captureRoboImage("build/ui-screenshots/thinkingBlock_expandedModal.png")

        rule.onNodeWithContentDescription("Copy thinking").performClick()
        rule.onNodeWithContentDescription("Close").performClick()
        rule.waitForIdle()
        assertEquals(1, dismissClicks)
    }

    // ========================
    //  2. MCP ToolCallBlockCard (collapsed, expanded, Raw JSON toggle, error)
    // ========================

    @Test
    fun mcpToolCards_collapsedExpandedAndError_png() {
        val mcpOk = TurnBlock.ToolCall(
            id = "mcp-ok",
            callId = "call-mcp-1",
            toolName = "mcp__github__list_issues",
            kind = ToolBlockKind.MCP,
            displayTitle = "list_issues",
            subtitle = "repo=slothspeak/app, state=open",
            argumentsJson = """{"repo":"slothspeak/app","state":"open","limit":5}""",
            status = ToolBlockStatus.SUCCESS,
            durationMs = 640L,
            resultPreview = "1. #35 Live streaming activity timeline\n2. #34 Voice pipeline polish",
            mcpDetails = McpCallDetails(
                serverName = "GitHub",
                serverSlug = "github",
                rawToolName = "list_issues",
                readOnlyHint = true
            )
        )
        val mcpErr = TurnBlock.ToolCall(
            id = "mcp-err",
            callId = "call-mcp-2",
            toolName = "mcp__github__delete_issue",
            kind = ToolBlockKind.MCP,
            displayTitle = "delete_issue",
            subtitle = "issue=999",
            argumentsJson = """{"issue":999}""",
            status = ToolBlockStatus.ERROR,
            durationMs = 1_240L,
            resultPreview = "403 Forbidden: admin permission required",
            mcpDetails = McpCallDetails(
                serverName = "GitHub",
                serverSlug = "github",
                rawToolName = "delete_issue",
                destructiveHint = true
            ),
            isError = true
        )

        rule.setContent {
            SlothSpeakTheme {
                Surface(modifier = Modifier.fillMaxWidth()) {
                    Column(
                        modifier = Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        ToolCallBlockCard(block = mcpOk, initialExpanded = false)
                        ToolCallBlockCard(block = mcpErr, initialExpanded = true)
                    }
                }
            }
        }
        rule.waitForIdle()

        // Collapsed MCP OK card
        rule.onNodeWithText("GitHub · list_issues").assertExists()
        rule.onNodeWithText("repo=slothspeak/app, state=open").assertExists()
        rule.onNodeWithText("640ms").assertExists()

        // Expanded MCP Error card
        rule.onNodeWithText("GitHub · delete_issue").assertExists()
        rule.onNodeWithText("1.2s").assertExists()
        rule.onNodeWithText("destructive").assertExists()
        rule.onNodeWithText("Tool call failed").assertExists()

        // Tap collapsed MCP card to expand it and verify read-only chip + Raw JSON toggle
        rule.onNodeWithText("GitHub · list_issues").performClick()
        rule.waitForIdle()

        rule.onNodeWithText("read-only").assertExists()
        rule.onAllNodesWithText("Raw JSON").assertCountEquals(2)

        rule.onRoot().captureRoboImage("build/ui-screenshots/toolCards_mcp_expandedAndError.png")

        // Toggle Raw JSON on the first card
        rule.onAllNodesWithText("Raw JSON")[0].performClick()
        rule.waitForIdle()
        rule.onNodeWithText("Formatted").assertExists()
    }

    // ========================
    //  3. HTTP ToolCallBlockCard (GET 200, POST AWAITING_APPROVAL, 500 error, secret sanitization)
    // ========================

    @Test
    fun httpToolCards_statesAndHeaderSanitization_png() {
        var approvalClicks = 0
        val openedUrls = mutableListOf<String>()

        val httpGetOk = TurnBlock.ToolCall(
            id = "http-get",
            callId = "call-http-1",
            toolName = "http_request",
            kind = ToolBlockKind.HTTP,
            displayTitle = "www.wandub.com/api/pages",
            argumentsJson = """{"method":"GET","url":"https://www.wandub.com/api/pages"}""",
            status = ToolBlockStatus.SUCCESS,
            durationMs = 315L,
            httpDetails = HttpCallDetails(
                method = "GET",
                url = "https://www.wandub.com/api/pages",
                statusCode = 200,
                contentType = "application/json",
                responseSizeBytes = 1480L,
                // Deliberately pass sensitive headers to verify defensive UI sanitization
                sanitizedHeaders = linkedMapOf(
                    "Authorization" to "Bearer secret-never-render",
                    "X-Api-Token" to "tok-never-render",
                    "Accept" to "application/json"
                ),
                responseBodyPreview = """{"pages":["Home","Home/Ai"]}"""
            )
        )

        val httpPostApproval = TurnBlock.ToolCall(
            id = "http-post-approval",
            callId = "call-http-2",
            toolName = "http_request",
            kind = ToolBlockKind.HTTP,
            displayTitle = "www.wandub.com/api/edit",
            argumentsJson = """{"method":"POST","url":"https://www.wandub.com/api/edit"}""",
            status = ToolBlockStatus.AWAITING_APPROVAL,
            httpDetails = HttpCallDetails(
                method = "POST",
                url = "https://www.wandub.com/api/edit",
                requestBodyPreview = """{"title":"Notes"}"""
            )
        )

        val httpServerError = TurnBlock.ToolCall(
            id = "http-500",
            callId = "call-http-3",
            toolName = "http_request",
            kind = ToolBlockKind.HTTP,
            displayTitle = "api.example.com/v1/sync",
            argumentsJson = """{"method":"DELETE","url":"https://api.example.com/v1/sync"}""",
            status = ToolBlockStatus.ERROR,
            durationMs = 1_850L,
            httpDetails = HttpCallDetails(
                method = "DELETE",
                url = "https://api.example.com/v1/sync",
                statusCode = 500,
                contentType = "text/plain",
                responseBodyPreview = "Internal Server Error"
            ),
            isError = true
        )

        rule.setContent {
            SlothSpeakTheme {
                Surface(modifier = Modifier.fillMaxWidth()) {
                    Column(
                        modifier = Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        ToolCallBlockCard(
                            block = httpGetOk,
                            initialExpanded = true,
                            onOpenUrl = { openedUrls += it }
                        )
                        ToolCallBlockCard(
                            block = httpPostApproval,
                            onApprovalClick = { approvalClicks++ }
                        )
                        ToolCallBlockCard(
                            block = httpServerError,
                            initialExpanded = false
                        )
                    }
                }
            }
        }
        rule.waitForIdle()

        // GET 200 expanded details
        rule.onNodeWithText("GET").assertExists()
        rule.onNodeWithText("www.wandub.com/api/pages").assertExists()
        rule.onNodeWithText("200").assertExists()
        rule.onNodeWithText("https://www.wandub.com/api/pages").assertExists()
        rule.onNodeWithText("Accept:").assertExists()
        rule.onNodeWithText("application/json").assertExists()
        rule.onNodeWithText("HTTP 200 · application/json · 1.4 KB").assertExists()

        // Defensive secret redaction: Authorization and token headers must NEVER render
        rule.onAllNodesWithText("Authorization", substring = true).assertCountEquals(0)
        rule.onAllNodesWithText("secret-never-render", substring = true).assertCountEquals(0)
        rule.onAllNodesWithText("tok-never-render", substring = true).assertCountEquals(0)

        // POST awaiting approval
        rule.onNodeWithText("POST").assertExists()
        rule.onNodeWithText("Approval needed").assertExists()

        // DELETE 500 error
        rule.onNodeWithText("DELETE").assertExists()
        rule.onNodeWithText("500").assertExists()
        rule.onNodeWithText("1.9s").assertExists()

        rule.onRoot().captureRoboImage("build/ui-screenshots/toolCards_http_states.png")

        // Verify callbacks
        rule.onNodeWithText("Approval needed").performClick()
        rule.waitForIdle()
        assertEquals(1, approvalClicks)

        rule.onNodeWithText("https://www.wandub.com/api/pages").performClick()
        rule.waitForIdle()
        assertEquals(listOf("https://www.wandub.com/api/pages"), openedUrls)
    }

    // ========================
    //  4. Multi-step TurnTimelineView (Thinking -> MCP -> HTTP -> Steer -> Thinking -> Streaming Markdown)
    // ========================

    @Test
    fun turnTimelineView_multiStepInterleaved_png() {
        var interruptedSteer: TurnBlock.Steer? = null
        val blocks = listOf(
            TurnBlock.Thinking(
                id = "t-1",
                text = "Initial reasoning before searching.",
                durationMs = 4_000L,
                isStreaming = false
            ),
            TurnBlock.ToolCall(
                id = "tool-mcp",
                callId = "c-1",
                toolName = "mcp__notes__search_notes",
                kind = ToolBlockKind.MCP,
                displayTitle = "search_notes",
                subtitle = "query=timeline",
                argumentsJson = """{"query":"timeline"}""",
                status = ToolBlockStatus.SUCCESS,
                durationMs = 420L,
                mcpDetails = McpCallDetails(
                    serverName = "Notes",
                    serverSlug = "notes",
                    rawToolName = "search_notes",
                    readOnlyHint = true
                )
            ),
            TurnBlock.ToolCall(
                id = "tool-search",
                callId = "c-2",
                toolName = "brave_web_search",
                kind = ToolBlockKind.WEB_SEARCH,
                displayTitle = "Searched \"Acme Corp Q3 2026\"",
                subtitle = "5 results",
                argumentsJson = """{"query":"Acme Corp Q3 2026","count":5}""",
                status = ToolBlockStatus.SUCCESS,
                durationMs = 890L,
                resultPreview = "1. Acme Q3 Earnings Summary"
            ),
            TurnBlock.Steer(
                id = "steer-queued",
                text = "Focus on revenue breakdown",
                timestampMs = 1_000L,
                status = SteerStatus.QUEUED
            ),
            TurnBlock.Steer(
                id = "steer-applied",
                text = "Include YoY %",
                timestampMs = 2_000L,
                status = SteerStatus.APPLIED
            ),
            TurnBlock.ToolCall(
                id = "tool-http",
                callId = "c-3",
                toolName = "http_request",
                kind = ToolBlockKind.HTTP,
                displayTitle = "api.acme.test/q3",
                argumentsJson = """{"method":"GET","url":"https://api.acme.test/q3"}""",
                status = ToolBlockStatus.SUCCESS,
                durationMs = 510L,
                httpDetails = HttpCallDetails(
                    method = "GET",
                    url = "https://api.acme.test/q3",
                    statusCode = 200
                )
            ),
            TurnBlock.Thinking(
                id = "t-2",
                text = "Synthesizing Q3 revenue numbers into table.",
                durationMs = 3_000L,
                isStreaming = false
            ),
            TurnBlock.Text(
                id = "txt-final",
                markdown = "Here is the Q3 summary:\n\n```kotlin\nval q3Revenue = 42.5",
                isStreaming = true
            )
        )

        rule.setContent {
            SlothSpeakTheme {
                Surface(modifier = Modifier.fillMaxWidth()) {
                    Column(modifier = Modifier.padding(16.dp)) {
                        TurnTimelineView(
                            blocks = blocks,
                            wasStopped = true,
                            onInterruptSteerClick = { interruptedSteer = it }
                        )
                    }
                }
            }
        }
        rule.waitForIdle()

        // Both thinking blocks auto-collapse to compact pills
        rule.onNodeWithText("Thought for 4s").assertExists()
        rule.onNodeWithText("Thought for 3s").assertExists()
        rule.onNodeWithText("Notes · search_notes").assertExists()
        rule.onNodeWithText("Searched \"Acme Corp Q3 2026\"").assertExists()
        rule.onNodeWithText("↳ Steered: \"Focus on revenue breakdown\"").assertExists()
        rule.onNodeWithText("Queued").assertExists()
        rule.onNodeWithText("Interrupt now").assertExists()
        rule.onNodeWithText("Applied ✓").assertExists()
        rule.onNodeWithText("api.acme.test/q3").assertExists()
        // Unclosed streaming code fence renders cleanly without mangling layout
        rule.onNodeWithText("val q3Revenue = 42.5").assertExists()
        rule.onNodeWithText("Stopped").assertExists()

        rule.onRoot().captureRoboImage("build/ui-screenshots/turnTimeline_multiStep.png")

        rule.onNodeWithText("Interrupt now").performClick()
        rule.waitForIdle()
        assertEquals("steer-queued", interruptedSteer?.id)
    }

    // ========================
    //  5. Auto-collapse behavior test (autoCollapse vs manual user interaction)
    // ========================

    @Test
    fun thinkingBlock_autoCollapsesUnlessUserInteracted() {
        var autoCollapse by mutableStateOf(false)

        rule.setContent {
            SlothSpeakTheme {
                Surface(modifier = Modifier.fillMaxWidth()) {
                    Column(
                        modifier = Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        ThinkingBlockCard(
                            block = TurnBlock.Thinking(
                                id = "auto-collapse-block",
                                text = "Uninteracted reasoning line 1\nUninteracted reasoning line 2",
                                durationMs = 18_000L,
                                isStreaming = true
                            ),
                            autoCollapse = autoCollapse,
                            initialMode = ThinkingDisplayMode.COMPACT_LIVE
                        )
                        ThinkingBlockCard(
                            block = TurnBlock.Thinking(
                                id = "manual-kept-open-block",
                                text = longReasoningText,
                                durationMs = 22_000L,
                                isStreaming = true
                            ),
                            autoCollapse = autoCollapse,
                            initialMode = ThinkingDisplayMode.COMPACT_LIVE
                        )
                    }
                }
            }
        }
        rule.waitForIdle()

        // Initially both are in COMPACT_LIVE
        rule.onNodeWithText("Uninteracted reasoning line 1", substring = true).assertExists()
        rule.onNodeWithText("Step 24:", substring = true).assertExists()

        // User manually scrolls up inside the second thinking box
        rule.onNodeWithText("Step 24:", substring = true).performTouchInput {
            swipeDown()
        }
        rule.waitForIdle()
        rule.onNodeWithText("Latest ↓").assertExists()

        // Flip autoCollapse -> true
        autoCollapse = true
        rule.waitForIdle()

        // First block auto-collapsed to 1-line pill
        rule.onAllNodesWithText("Uninteracted reasoning line 1", substring = true).assertCountEquals(0)
        rule.onNodeWithText("Thought for 18s", substring = true)
            .also { /* header may still say Thinking… 18s while block.isStreaming == true */ }
        rule.onNodeWithText("Thinking… 18s").assertExists()

        // Second block respected user's manual interaction and stayed open
        rule.onNodeWithText("Thinking… 22s").assertExists()
        rule.onNodeWithText("Latest ↓").assertExists()
    }

    // ========================
    //  6. Streaming-safe Markdown helper unit checks
    // ========================

    @Test
    fun sanitizeStreamingMarkdown_closesOddCodeFencesOnlyWhileStreaming() {
        val unclosed = "Intro\n```kotlin\nval x = 1"
        assertEquals(
            "Intro\n```kotlin\nval x = 1\n```",
            sanitizeStreamingMarkdown(unclosed, isStreaming = true)
        )
        assertEquals(
            unclosed,
            sanitizeStreamingMarkdown(unclosed, isStreaming = false)
        )

        val alreadyClosed = "Intro\n```kotlin\nval x = 1\n```"
        assertEquals(
            alreadyClosed,
            sanitizeStreamingMarkdown(alreadyClosed, isStreaming = true)
        )
        assertTrue(sanitizeStreamingMarkdown("", isStreaming = true).isEmpty())
    }

    @Test
    fun otherToolKindsAndStatuses_andThinkingCollapsedTapToExpand() {
        val timeline = TurnTimeline(
            blocks = listOf(
                TurnBlock.Thinking(
                    id = "t-collapsed",
                    text = "Detailed thought inside collapsed pill.",
                    durationMs = 0L,
                    isStreaming = false
                ),
                TurnBlock.ToolCall(
                    id = "mem-1",
                    callId = "c-mem",
                    toolName = "search_memory",
                    kind = ToolBlockKind.MEMORY,
                    displayTitle = "Search Memory",
                    subtitle = "coffee preference",
                    argumentsJson = """{"query":"coffee preference"}""",
                    status = ToolBlockStatus.CANCELLED,
                    resultPreview = "Prefers oat latte"
                ),
                TurnBlock.ToolCall(
                    id = "other-prep",
                    callId = "c-prep",
                    toolName = "custom_tool",
                    kind = ToolBlockKind.OTHER,
                    displayTitle = "custom_tool",
                    subtitle = "step=1",
                    argumentsJson = """{"step":1}""",
                    status = ToolBlockStatus.PREPARING
                ),
                TurnBlock.ToolCall(
                    id = "other-run",
                    callId = "c-run",
                    toolName = "custom_runner",
                    kind = ToolBlockKind.OTHER,
                    displayTitle = "custom_runner",
                    argumentsJson = """{"target":"all"}""",
                    status = ToolBlockStatus.RUNNING,
                    durationMs = 1_500L
                ),
                TurnBlock.Steer(
                    id = "steer-cancel",
                    text = "Skip step",
                    timestampMs = 3_000L,
                    status = SteerStatus.CANCELLED
                )
            ),
            wasStopped = false
        )

        rule.setContent {
            SlothSpeakTheme {
                Surface(modifier = Modifier.fillMaxWidth()) {
                    Column(modifier = Modifier.padding(16.dp)) {
                        TurnTimelineView(timeline = timeline)
                    }
                }
            }
        }
        rule.waitForIdle()

        // Collapsed thinking with durationMs <= 0 renders "Thought"
        rule.onNodeWithText("Thought").assertExists()
        rule.onNodeWithText("Search Memory").assertExists()
        rule.onNodeWithText("Preparing…").assertExists()
        rule.onNodeWithText("1.5s").assertExists()
        rule.onAllNodesWithText("Cancelled").assertCountEquals(2)

        // Tap collapsed thinking pill to open compact box, then collapse again
        rule.onNodeWithText("Thought").performClick()
        rule.waitForIdle()
        rule.onNodeWithText("Detailed thought inside collapsed pill.").assertExists()
        rule.onNodeWithContentDescription("Collapse thinking").performClick()
        rule.waitForIdle()
        rule.onAllNodesWithText("Detailed thought inside collapsed pill.").assertCountEquals(0)
    }
}
