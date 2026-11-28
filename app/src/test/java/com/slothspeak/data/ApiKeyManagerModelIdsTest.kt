package com.slothspeak.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure-JVM tests for the built-in model catalogue constants and the legacy-id
 * migration helpers (issue #16, extended by issue #19).
 *
 * Deep Research was removed entirely in issue #19: neither provider catalogue
 * may offer a deep-research model any more.
 */
class ApiKeyManagerModelIdsTest {

    @Test
    fun modelLists_containTheVerifiedLatestIds() {
        assertEquals(
            listOf("gpt-6.2-astra", "gpt-6.2-sol", "gpt-6.1-terra", "gpt-6-luna"),
            ApiKeyManager.OPENAI_MODELS
        )
        assertEquals(
            listOf(
                "gemini-4-carbon",
                "gemini-4-neon",
                "gemini-4-hydrogen",
                "gemini-4-argon"
            ),
            ApiKeyManager.GEMINI_MODELS
        )
        assertEquals(
            listOf("claude-opus-5-5", "claude-fable-5-2", "claude-sonnet-5-5", "claude-haiku-5-5"),
            ApiKeyManager.CLAUDE_MODELS
        )
        assertEquals(listOf("grok-4.7"), ApiKeyManager.GROK_MODELS)
        assertEquals(4, ApiKeyManager.OPENAI_MODELS.size)
        assertEquals(4, ApiKeyManager.GEMINI_MODELS.size)
    }

    @Test
    fun catalogs_doNotContainAnyDeepResearchModel() {
        // Issue #19: Deep Research (OpenAI and Gemini) was removed in favour of
        // Brave Search, so no deep-research id may remain selectable.
        (ApiKeyManager.OPENAI_MODELS + ApiKeyManager.GEMINI_MODELS)
            .forEach { model ->
                assertFalse(model, model.contains("deep-research"))
            }
    }

    @Test
    fun migration_mapsRemovedIdsToTheirFamilyDefault() {
        assertEquals(ApiKeyManager.MODEL_ASTRA, ApiKeyManager.migrateLegacyModelId("gpt-5.5-pro"))
        assertEquals(ApiKeyManager.MODEL_ASTRA, ApiKeyManager.migrateLegacyModelId("gpt-5.5"))
        assertEquals(
            ApiKeyManager.MODEL_GEMINI_CARBON,
            ApiKeyManager.migrateLegacyModelId("gemini-3.1-pro-preview")
        )
        assertEquals(
            ApiKeyManager.MODEL_GEMINI_CARBON,
            ApiKeyManager.migrateLegacyModelId("gemini-3.5-pro-preview")
        )
        assertEquals(ApiKeyManager.MODEL_CLAUDE_OPUS, ApiKeyManager.migrateLegacyModelId("claude-opus-4-8"))
        assertEquals(ApiKeyManager.MODEL_GROK, ApiKeyManager.migrateLegacyModelId("grok-4.3"))
    }

    @Test
    fun migration_mapsLegacyDeepResearchIdsToTheirFamilyDefault() {
        assertEquals(
            ApiKeyManager.MODEL_ASTRA,
            ApiKeyManager.migrateLegacyModelId("o3-deep-research")
        )
        assertEquals(
            ApiKeyManager.MODEL_GEMINI_CARBON,
            ApiKeyManager.migrateLegacyModelId("deep-research-max-preview-04-2026")
        )
    }

    @Test
    fun migration_leavesCurrentIdsUntouched() {
        ApiKeyManager.OPENAI_MODELS.forEach {
            assertEquals(it, ApiKeyManager.migrateLegacyModelId(it))
        }
        ApiKeyManager.GEMINI_MODELS.forEach {
            assertEquals(it, ApiKeyManager.migrateLegacyModelId(it))
        }
        ApiKeyManager.CLAUDE_MODELS.forEach {
            assertEquals(it, ApiKeyManager.migrateLegacyModelId(it))
        }
        // Compat / custom ids pass through unchanged.
        assertEquals("glm-5.3", ApiKeyManager.migrateLegacyModelId("glm-5.3"))
        assertNull(ApiKeyManager.migrateLegacyModelId(null))
    }

    @Test
    fun migratedLegacyDeepResearchIds_areAlwaysValidCurrentModels() {
        listOf("o3-deep-research", "deep-research-max-preview-04-2026").forEach { legacy ->
            val migrated = ApiKeyManager.migrateLegacyModelId(legacy)!!
            val valid = migrated in ApiKeyManager.OPENAI_MODELS ||
                migrated in ApiKeyManager.GEMINI_MODELS ||
                migrated in ApiKeyManager.CLAUDE_MODELS ||
                migrated in ApiKeyManager.GROK_MODELS
            assertTrue("$legacy -> $migrated must be a current model", valid)
        }
    }

    @Test
    fun thinkingGating_appliesToEveryCurrentModel() {
        ApiKeyManager.OPENAI_MODELS.forEach {
            assertTrue(it, ApiKeyManager.supportsOpenAiReasoningEffort(it))
        }
        ApiKeyManager.GEMINI_MODELS.forEach {
            assertTrue(it, ApiKeyManager.supportsGeminiThinking(it))
        }
    }
}
