package com.slothspeak.mcp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure JVM unit tests for [McpToolNaming] and [McpToolNameMap].
 */
class McpToolNamingTest {

    private val openAiNameRegex = Regex("^[a-zA-Z0-9_-]{1,64}$")

    private fun server(
        id: String,
        displayName: String,
        vararg toolNames: String
    ): McpServerConfig = McpServerConfig(
        id = id,
        displayName = displayName,
        endpointUrl = "https://mcp.example.com/$id",
        discoveredTools = toolNames.map { McpToolDescriptor(name = it) }
    )

    @Test
    fun exposedNames_matchPatternAndOpenAiRegexAcrossTrickyInputs() {
        val servers = listOf(
            server(
                id = "srv-1",
                displayName = "My GitHub (Work)!",
                "list_issues",
                "repos.get/pull-request",
                "create__nested__thing",
                "  leading & trailing  ",
                "///!!!",
                "日本語ツール",
                "a".repeat(120)
            ),
            server(
                id = "srv-2",
                displayName = "🚀🔥✨",
                "ping",
                "---"
            )
        )

        val map = McpToolNaming.buildMapping(servers)

        assertEquals(9, map.size)
        assertEquals("my_github_work", map.serverSlugFor("srv-1"))
        assertEquals("mcp__my_github_work__list_issues", map.exposedNameFor("srv-1", "list_issues"))
        assertEquals("mcp__my_github_work__repos_get_pull-request", map.exposedNameFor("srv-1", "repos.get/pull-request"))

        for (entry in map.allEntries()) {
            assertTrue(
                "must match OpenAI regex ^[a-zA-Z0-9_-]{1,64}$: ${entry.exposedName}",
                openAiNameRegex.matches(entry.exposedName)
            )
            assertTrue("must start with mcp__: ${entry.exposedName}", entry.exposedName.startsWith("mcp__"))
            assertTrue("isMcpToolName must be true: ${entry.exposedName}", McpToolNaming.isMcpToolName(entry.exposedName))
            val parsed = McpToolNaming.parseExposedName(entry.exposedName)
            assertNotNull("parseExposedName must succeed for ${entry.exposedName}", parsed)
            assertEquals(entry.serverSlug, parsed!!.serverSlug)
            assertFalse("serverSlug must never contain __", entry.serverSlug.contains("__"))
            assertTrue("parsed toolName must be non-empty", parsed.toolName.isNotEmpty())
        }
    }

    @Test
    fun serverSlugDeduplication_isDeterministicAndOrderIndependent() {
        val s1 = server(id = "uuid-alpha", displayName = "GitHub", "get_issue")
        val s2 = server(id = "uuid-beta", displayName = "github", "get_issue")
        val s3 = server(id = "uuid-gamma", displayName = "GitHub!", "get_issue")

        val forward = McpToolNaming.buildMapping(listOf(s1, s2, s3))
        val reversed = McpToolNaming.buildMapping(listOf(s3, s2, s1))

        val slug1 = forward.serverSlugFor("uuid-alpha")!!
        val slug2 = forward.serverSlugFor("uuid-beta")!!
        val slug3 = forward.serverSlugFor("uuid-gamma")!!

        // All three slugs must be distinct, prefixed with "github_", and identical regardless of list order.
        assertEquals(3, setOf(slug1, slug2, slug3).size)
        assertTrue(slug1.startsWith("github_"))
        assertTrue(slug2.startsWith("github_"))
        assertTrue(slug3.startsWith("github_"))

        assertEquals(slug1, reversed.serverSlugFor("uuid-alpha"))
        assertEquals(slug2, reversed.serverSlugFor("uuid-beta"))
        assertEquals(slug3, reversed.serverSlugFor("uuid-gamma"))

        assertEquals(
            forward.exposedNameFor("uuid-alpha", "get_issue"),
            reversed.exposedNameFor("uuid-alpha", "get_issue")
        )
        assertEquals(
            forward.exposedNameFor("uuid-beta", "get_issue"),
            reversed.exposedNameFor("uuid-beta", "get_issue")
        )
        assertEquals(3, forward.allEntries().map { it.exposedName }.toSet().size)
    }

    @Test
    fun serverSlugDeduplication_avoidsExplicitCollisionWithDisambiguatedSlug() {
        val s1 = server(id = "id-1", displayName = "GitHub", "t")
        val s2 = server(id = "id-2", displayName = "GitHub", "t")
        val hashOfId1 = McpToolNaming.shortHash("id-1", 6)
        // Third server's displayName deliberately equals s1's disambiguated slug.
        val s3 = server(id = "id-3", displayName = "github_$hashOfId1", "t")

        val map = McpToolNaming.buildMapping(listOf(s1, s2, s3))
        val slugs = listOf("id-1", "id-2", "id-3").map { map.serverSlugFor(it)!! }

        assertEquals(3, slugs.toSet().size)
        assertEquals(3, map.size)
        slugs.forEach { slug ->
            assertTrue(slug.length <= McpToolNaming.MAX_SERVER_SLUG_LENGTH)
            assertFalse(slug.contains("__"))
        }
    }

    @Test
    fun longToolNames_areTruncatedTo64CharsWithDeterministicCollisionFreeHashSuffix() {
        val sharedPrefix = "execute_complex_enterprise_workflow_operation_with_long_name_"
        val toolA = sharedPrefix + "variant_alpha"
        val toolB = sharedPrefix + "variant_beta"

        val cfg = server(id = "srv-1", displayName = "Automation", toolA, toolB)
        val firstRun = McpToolNaming.buildMapping(listOf(cfg))
        val secondRun = McpToolNaming.buildMapping(listOf(cfg))

        val exposedA = firstRun.exposedNameFor("srv-1", toolA)!!
        val exposedB = firstRun.exposedNameFor("srv-1", toolB)!!

        assertTrue("exposedA must be <= 64 chars (got ${exposedA.length})", exposedA.length <= 64)
        assertTrue("exposedB must be <= 64 chars (got ${exposedB.length})", exposedB.length <= 64)
        assertTrue(openAiNameRegex.matches(exposedA))
        assertTrue(openAiNameRegex.matches(exposedB))
        assertNotEquals("long tools sharing a prefix must never collide", exposedA, exposedB)

        // Deterministic across runs
        assertEquals(exposedA, secondRun.exposedNameFor("srv-1", toolA))
        assertEquals(exposedB, secondRun.exposedNameFor("srv-1", toolB))

        // Standalone formatExposedName also enforces <= 64 and determinism
        val direct = McpToolNaming.formatExposedName("very_long_custom_server_slug_exceeding_limits", toolA)
        assertTrue(direct.length <= 64)
        assertTrue(openAiNameRegex.matches(direct))
        assertEquals(direct, McpToolNaming.formatExposedName("very_long_custom_server_slug_exceeding_limits", toolA))
    }

    @Test
    fun intraServerSanitizationCollisions_areDisambiguatedDeterministically() {
        // Both "foo.bar" and "foo/bar" sanitize to "foo_bar" on the same server.
        val forward = McpToolNaming.buildMapping(listOf(server("s1", "Docs", "foo.bar", "foo/bar")))
        val reversed = McpToolNaming.buildMapping(listOf(server("s1", "Docs", "foo/bar", "foo.bar")))

        val dotName = forward.exposedNameFor("s1", "foo.bar")!!
        val slashName = forward.exposedNameFor("s1", "foo/bar")!!

        assertNotEquals(dotName, slashName)
        assertEquals(dotName, reversed.exposedNameFor("s1", "foo.bar"))
        assertEquals(slashName, reversed.exposedNameFor("s1", "foo/bar"))
        assertTrue(openAiNameRegex.matches(dotName))
        assertTrue(openAiNameRegex.matches(slashName))
    }

    @Test
    fun bidirectionalResolution_roundTripsEveryServerAndTool() {
        val servers = listOf(
            server("srv-gh", "GitHub", "list_issues", "create_pr"),
            server("srv-ha", "Home Assistant", "turn_on", "get_state")
        )
        val map = McpToolNaming.buildMapping(servers)

        for (srv in servers) {
            for (tool in srv.discoveredTools) {
                val exposed = map.exposedNameFor(srv.id, tool.name)
                assertNotNull(exposed)
                val resolved = map.resolve(exposed!!)
                assertNotNull(resolved)
                assertEquals(srv.id, resolved!!.serverId)
                assertEquals(tool.name, resolved.rawToolName)
                assertEquals(exposed, resolved.exposedName)
            }
        }

        assertNull(map.resolve("mcp__unknown__tool"))
        assertNull(map.exposedNameFor("srv-gh", "nonexistent"))
        assertNull(map.serverSlugFor("missing-server"))
        assertTrue(McpToolNaming.buildMapping(emptyList()).isEmpty())
    }

    @Test
    fun parseExposedName_andIsMcpToolName_validateFormatStrictly() {
        val parsed = McpToolNaming.parseExposedName("mcp__github__list_issues")
        assertEquals(ParsedMcpToolName("github", "list_issues"), parsed)
        assertTrue(McpToolNaming.isMcpToolName("mcp__github__list_issues"))

        val invalid = listOf(
            "",
            "web_search",
            "http_request",
            "mcp__",
            "mcp__github",
            "mcp__github__",
            "mcp____list_issues",
            "mcp__bad slug__tool",
            "mcp__github__bad.tool",
            "mcp__github__" + "a".repeat(60) // > 64 chars total
        )
        for (candidate in invalid) {
            assertNull("expected null for invalid name: $candidate", McpToolNaming.parseExposedName(candidate))
            assertFalse("expected false for invalid name: $candidate", McpToolNaming.isMcpToolName(candidate))
        }
    }

    @Test
    fun serverSlugs_stripLeadingAndTrailingHyphensAndUnderscores_preservingDelimiterBoundary() {
        val edgeDisplayNames = listOf("- -", "-_-", "GitHub -", "- GitHub")
        val servers = edgeDisplayNames.mapIndexed { idx, name ->
            server(id = "srv-edge-$idx", displayName = name, "list_items")
        } + listOf(
            // Also verify fallback when both displayName and serverId consist only of hyphens/spaces/underscores.
            server(id = "- -", displayName = "-_-", "list_items")
        )

        val map = McpToolNaming.buildMapping(servers)
        assertEquals(5, map.size)

        for (entry in map.allEntries()) {
            assertTrue("isMcpToolName must be true for ${entry.exposedName}", McpToolNaming.isMcpToolName(entry.exposedName))
            assertTrue("must match OpenAI regex: ${entry.exposedName}", openAiNameRegex.matches(entry.exposedName))
            assertFalse("serverSlug must not start with '_': ${entry.serverSlug}", entry.serverSlug.startsWith("_"))
            assertFalse("serverSlug must not end with '_': ${entry.serverSlug}", entry.serverSlug.endsWith("_"))
            assertFalse("serverSlug must not start with '-': ${entry.serverSlug}", entry.serverSlug.startsWith("-"))
            assertFalse("serverSlug must not end with '-': ${entry.serverSlug}", entry.serverSlug.endsWith("-"))
            assertFalse("serverSlug must not contain '__': ${entry.serverSlug}", entry.serverSlug.contains("__"))

            val parsed = McpToolNaming.parseExposedName(entry.exposedName)
            assertNotNull("parseExposedName must succeed for ${entry.exposedName}", parsed)
            assertEquals("parseExposedName must round-trip exact serverSlug", entry.serverSlug, parsed!!.serverSlug)
            assertEquals("list_items", parsed.toolName)
        }

        // Direct formatExposedName must enforce the same boundary guarantees for every edge slug.
        for (rawSlug in edgeDisplayNames) {
            val exposed = McpToolNaming.formatExposedName(rawSlug, "list_items")
            assertTrue("isMcpToolName must be true for $exposed", McpToolNaming.isMcpToolName(exposed))
            assertTrue("must match OpenAI regex: $exposed", openAiNameRegex.matches(exposed))
            val parsed = McpToolNaming.parseExposedName(exposed)
            assertNotNull("parseExposedName must succeed for $exposed", parsed)
            assertEquals("list_items", parsed!!.toolName)
            assertFalse(parsed.serverSlug.startsWith("_"))
            assertFalse(parsed.serverSlug.endsWith("_"))
        }
        assertEquals("mcp__github__list_items", McpToolNaming.formatExposedName("GitHub -", "list_items"))
        assertEquals("mcp__github__list_items", McpToolNaming.formatExposedName("- GitHub", "list_items"))
    }
}
