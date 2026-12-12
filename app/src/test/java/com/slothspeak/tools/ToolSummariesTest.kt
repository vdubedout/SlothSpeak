package com.slothspeak.tools

import com.slothspeak.tools.plugins.BraveSearchPlugin
import com.slothspeak.tools.plugins.HttpRequestPlugin
import com.slothspeak.tools.plugins.MemoryToolsPlugin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import androidx.test.ext.junit.runners.AndroidJUnit4

/**
 * One-line summaries/argument renderings for tool calls. Runs under Robolectric for the real
 * `org.json` (malformed arguments must degrade gracefully, never throw).
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34])
class ToolSummariesTest {

    // --- formatToolSummary ---

    @Test
    fun braveSummary_showsQuery() {
        val call = ToolCall("c1", BraveSearchPlugin.TOOL_NAME, """{"query": "tokyo weather", "count": 5}""")
        assertEquals("Searching web: \"tokyo weather\"", formatToolSummary(call))
    }

    @Test
    fun braveSummary_trimsAndFallsBackToRawArgumentsWhenQueryMissing() {
        assertEquals(
            "Searching web: \"sloths\"",
            formatToolSummary(ToolCall("c1", BraveSearchPlugin.TOOL_NAME, """{"query": "  sloths  "}"""))
        )
        // Malformed arguments must never crash the status line — show them raw.
        assertEquals(
            "Searching web: \"{not json\"",
            formatToolSummary(ToolCall("c1", BraveSearchPlugin.TOOL_NAME, "{not json"))
        )
    }

    @Test
    fun httpSummary_showsMethodAndHost() {
        val call = ToolCall(
            "c2", HttpRequestPlugin.TOOL_NAME,
            """{"method": "post", "url": "https://www.wandub.com/api/pages?x=1#frag"}"""
        )
        assertEquals("HTTP POST www.wandub.com…", formatToolSummary(call))
    }

    @Test
    fun httpSummary_handlesSchemeLessUrlPortsAndMissingUrl() {
        fun summary(url: String?) = formatToolSummary(
            ToolCall("c", HttpRequestPlugin.TOOL_NAME, """{"method": "GET", "url": ${url?.let { "\"$it\"" } ?: "null"}}""")
        )
        assertEquals("HTTP GET example.com…", summary("example.com/path"))
        assertEquals("HTTP GET api.example.com…", summary("https://user:pw@api.example.com:8443/v1"))
        assertEquals("HTTP GET…", summary(null))
        assertEquals("HTTP GET…", summary(""))
    }

    @Test
    fun unknownTool_usesItsDisplayName() {
        assertEquals(
            "Running my_custom_tool",
            formatToolSummary(ToolCall("c", "my_custom_tool", """{"a": 1}"""))
        )
    }

    @Test
    fun mcpToolSummary_andDisplayName_parseNamespacedName() {
        assertEquals(
            "Calling create_issue on github…",
            formatToolSummary(ToolCall("c", "mcp__github__create_issue", """{"title": "Bug"}"""))
        )
        assertEquals(
            "MCP: github · create_issue",
            formatToolDisplayName("mcp__github__create_issue")
        )
        // Malformed prefix lacking the second `__` falls back to generic rendering.
        assertEquals(
            "Running mcp__onlyslug",
            formatToolSummary(ToolCall("c", "mcp__onlyslug", "{}"))
        )
        assertEquals("mcp__onlyslug", formatToolDisplayName("mcp__onlyslug"))
    }

    @Test
    fun memorySummaries_showQueryAndConversationId() {
        assertEquals(
            "Searching memories: \"kyoto\"",
            formatToolSummary(ToolCall("c", MemoryToolsPlugin.SEARCH_TOOL_NAME, """{"query": " kyoto "}"""))
        )
        assertEquals(
            "Reading conversation #42…",
            formatToolSummary(ToolCall("c", MemoryToolsPlugin.READ_TOOL_NAME, """{"conversation_id": 42}"""))
        )
        // Missing/garbled ids degrade to the generic wording instead of throwing.
        assertEquals(
            "Reading past conversation…",
            formatToolSummary(ToolCall("c", MemoryToolsPlugin.READ_TOOL_NAME, "{}"))
        )
        assertEquals(
            "Reading past conversation…",
            formatToolSummary(ToolCall("c", MemoryToolsPlugin.READ_TOOL_NAME, "{not json"))
        )
        assertEquals(
            "conversation_id=7 · query=\"otters\"",
            formatToolArguments(MemoryToolsPlugin.READ_TOOL_NAME, """{"conversation_id": 7, "query": "otters"}""")
        )
        assertEquals(
            "query=\"otters\" · limit=3",
            formatToolArguments(MemoryToolsPlugin.SEARCH_TOOL_NAME, """{"query": "otters", "limit": 3}""")
        )
    }

    // --- confirmation status lines ---

    private val httpWrite = ToolConfirmationRequest(
        toolName = HttpRequestPlugin.TOOL_NAME,
        kind = ToolConfirmationKind.HTTP_WRITE,
        method = "POST",
        url = "https://www.wandub.com/api/pages",
        host = "www.wandub.com"
    )
    private val conversationRead = ToolConfirmationRequest(
        toolName = MemoryToolsPlugin.READ_TOOL_NAME,
        kind = ToolConfirmationKind.CONVERSATION_READ,
        title = "Read a past conversation?",
        method = "READ",
        url = "conversation:7",
        host = ""
    )
    private val mcpTool = ToolConfirmationRequest(
        toolName = "mcp__github__create_issue",
        kind = ToolConfirmationKind.MCP_TOOL,
        url = "https://mcp.github.example/rpc",
        host = "mcp.github.example",
        title = "Allow MCP tool?",
        mcpServerName = "GitHub",
        mcpRawToolName = "create_issue"
    )

    @Test
    fun confirmationPrompt_showsMethodHostForWritesAndPlainWordsForConversationReads() {
        assertEquals("Approval needed: POST www.wandub.com", formatConfirmationPrompt(httpWrite))
        // "Approval needed: READ " would say nothing useful — the read has no host.
        assertEquals("Approval needed: read a past conversation", formatConfirmationPrompt(conversationRead))
        assertEquals("Approval needed: create_issue on GitHub", formatConfirmationPrompt(mcpTool))
        // Falls back to parsed exposed name when typed MCP metadata is omitted.
        val mcpFallback = ToolConfirmationRequest(
            toolName = "mcp__docs__search_pages",
            kind = ToolConfirmationKind.MCP_TOOL
        )
        assertEquals("Approval needed: search_pages on docs", formatConfirmationPrompt(mcpFallback))
    }

    @Test
    fun confirmationOutcome_httpKeepsFinishingLineRegardlessOfDecision() {
        for (decision in ToolConfirmationDecision.entries) {
            assertEquals("HTTP POST www.wandub.com…", formatConfirmationOutcome(httpWrite, decision))
        }
    }

    @Test
    fun confirmationOutcome_conversationReadIsOnlyReadAfterAllowOnce() {
        assertEquals("Reading past conversation…", formatConfirmationOutcome(conversationRead, ToolConfirmationDecision.ALLOW_ONCE))
        for (decision in listOf(
            ToolConfirmationDecision.DENY,
            ToolConfirmationDecision.ALWAYS_ALLOW_HOST,
            ToolConfirmationDecision.ALWAYS_ALLOW_ALL,
            ToolConfirmationDecision.ALWAYS_ALLOW_TOOL,
            ToolConfirmationDecision.ALWAYS_ALLOW_SERVER
        )) {
            assertEquals("Skipping conversation read…", formatConfirmationOutcome(conversationRead, decision))
        }
    }

    @Test
    fun confirmationOutcome_mcpToolAllowsMcpDecisionsAndSkipsOthers() {
        for (decision in listOf(
            ToolConfirmationDecision.ALLOW_ONCE,
            ToolConfirmationDecision.ALWAYS_ALLOW_TOOL,
            ToolConfirmationDecision.ALWAYS_ALLOW_SERVER
        )) {
            assertEquals(
                "decision $decision should report calling",
                "Calling create_issue on GitHub…",
                formatConfirmationOutcome(mcpTool, decision)
            )
        }
        for (decision in listOf(
            ToolConfirmationDecision.DENY,
            ToolConfirmationDecision.ALWAYS_ALLOW_HOST,
            ToolConfirmationDecision.ALWAYS_ALLOW_ALL
        )) {
            assertEquals(
                "decision $decision should fail closed as skipped",
                "Skipping create_issue on GitHub…",
                formatConfirmationOutcome(mcpTool, decision)
            )
        }
    }

    // --- formatToolArguments ---

    @Test
    fun braveArguments_queryCountFreshness() {
        assertEquals(
            "query=\"tokyo weather\" · count=3 · freshness=pd",
            formatToolArguments(BraveSearchPlugin.TOOL_NAME, """{"query": "tokyo weather", "count": 3, "freshness": "pd"}""")
        )
        assertEquals(
            "query=\"sloths\"",
            formatToolArguments(BraveSearchPlugin.TOOL_NAME, """{"query": "sloths", "freshness": null}""")
        )
        assertEquals(
            "query=\"sloths\" · count=5",
            formatToolArguments(BraveSearchPlugin.TOOL_NAME, """{"query": "sloths", "count": 5}""")
        )
    }

    @Test
    fun httpArguments_methodAndUrl() {
        assertEquals(
            "POST https://www.wandub.com/api/pages",
            formatToolArguments(
                HttpRequestPlugin.TOOL_NAME,
                """{"method": "POST", "url": "https://www.wandub.com/api/pages", "body": "…", "headers": {}}"""
            )
        )
    }

    @Test
    fun genericArguments_keyValuePairs() {
        assertEquals("a=1 · b=two", formatToolArguments("other_tool", """{"a": 1, "b": "two", "c": null}"""))
    }

    @Test
    fun malformedArguments_renderRawAndNeverThrow() {
        assertEquals("{not json", formatToolArguments("any", "{not json"))
        assertEquals("{not json", formatToolArguments(BraveSearchPlugin.TOOL_NAME, "{not json"))
        // Long garbage is truncated for the trace
        val long = "x".repeat(1000)
        assertEquals(200, formatToolArguments("any", long).length)
    }

    // --- formatToolDisplayName / hostOf ---

    @Test
    fun displayNames() {
        assertEquals("Brave Web Search", formatToolDisplayName("brave_web_search"))
        assertEquals("HTTP Request", formatToolDisplayName("http_request"))
        assertEquals("Conversation Memory", formatToolDisplayName(MemoryToolsPlugin.SEARCH_TOOL_NAME))
        assertEquals("Conversation Memory", formatToolDisplayName(MemoryToolsPlugin.READ_TOOL_NAME))
        assertEquals("something_else", formatToolDisplayName("something_else"))
    }

    @Test
    fun hostOf_cases() {
        assertEquals("www.wandub.com", hostOf("https://www.wandub.com/api/pages"))
        assertEquals("api.example.com", hostOf("http://api.example.com:8080/"))
        assertEquals("example.com", hostOf("example.com/without/scheme"))
        assertNull(hostOf("/relative/path"))
        assertNull(hostOf(""))
        assertNull(hostOf("https://"))
    }
}
