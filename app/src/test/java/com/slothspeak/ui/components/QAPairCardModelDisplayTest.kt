package com.slothspeak.ui.components

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Historical Q&A rows keep their original model ids in the Room database.
 * After issue #19 removed Deep Research, those old rows must still render a
 * readable label instead of crashing or showing a raw id.
 */
class QAPairCardModelDisplayTest {

    @Test
    fun historicalDeepResearchRows_keepTheirOriginalLabels() {
        assertEquals("Deep Research", formatModelDisplay("o3-deep-research", null))
        assertEquals("Deep Research high", formatModelDisplay("o3-deep-research", "high"))
        assertEquals(
            "Gemini Deep Research",
            formatModelDisplay("deep-research-max-preview-04-2026", null)
        )
    }

    @Test
    fun historicalBuiltinRows_keepTheirOriginalLabels() {
        assertEquals("GPT 6.2 Astra", formatModelDisplay("gpt-6.2-astra", null))
        assertEquals("GPT 6.2 Astra medium", formatModelDisplay("gpt-6.2-astra", "medium"))
        assertEquals("Gemini 4 Carbon", formatModelDisplay("gemini-4-carbon", null))
        assertEquals("Claude Opus 5.5", formatModelDisplay("claude-opus-5-5", null))
        assertEquals("Grok 4.7", formatModelDisplay("grok-4.7", null))
    }

    @Test
    fun unknownIds_fallBackToARawButReadableString() {
        assertEquals("glm 5.3", formatModelDisplay("glm-5.3", null))
        assertEquals("some custom model", formatModelDisplay("some-custom-model", null))
    }
}
