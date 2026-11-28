package com.slothspeak.service

import com.slothspeak.service.CompletionNotificationPolicy.Outcome
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Exact rule from issue #24: a completion notification is posted only when the prompt
 * finished while the app was in the background — never for foreground runs and never for
 * runs the user cancelled.
 */
class CompletionNotificationPolicyTest {

    // ---- shouldPost ------------------------------------------------------------

    @Test
    fun `stays in foreground - no completion notification`() {
        assertFalse(CompletionNotificationPolicy.shouldPost(appInForegroundAtCompletion = true))
    }

    @Test
    fun `put in background before completion - completion notification`() {
        assertTrue(CompletionNotificationPolicy.shouldPost(appInForegroundAtCompletion = false))
    }

    @Test
    fun `backgrounded then returned to foreground before completion - no notification`() {
        // The policy takes the state at completion time: coming back cancels the flag.
        assertFalse(CompletionNotificationPolicy.shouldPost(appInForegroundAtCompletion = true))
    }

    @Test
    fun `cancelled run - no notification even in background`() {
        assertFalse(
            CompletionNotificationPolicy.shouldPost(
                appInForegroundAtCompletion = false,
                cancelled = true
            )
        )
    }

    // ---- title -----------------------------------------------------------------

    @Test
    fun `title reflects the outcome`() {
        assertEquals("Answer ready", CompletionNotificationPolicy.title(Outcome.ANSWER_READY))
        assertEquals("Request failed", CompletionNotificationPolicy.title(Outcome.FAILED))
    }

    // ---- preview ---------------------------------------------------------------

    @Test
    fun `short preview is returned untouched`() {
        assertEquals(
            "Paris is the capital of France.",
            CompletionNotificationPolicy.preview("Paris is the capital of France.")
        )
    }

    @Test
    fun `preview collapses whitespace and newlines`() {
        assertEquals(
            "First line Second line Third",
            CompletionNotificationPolicy.preview("  First line\n\nSecond   line\tThird  ")
        )
    }

    @Test
    fun `preview truncates with an ellipsis at the character limit`() {
        val answer = "a".repeat(50)
        val preview = CompletionNotificationPolicy.preview(answer, maxChars = 20)
        assertEquals(20, preview.length)
        assertTrue(preview.endsWith("…"))
        assertEquals("a".repeat(19), preview.dropLast(1))
    }

    @Test
    fun `preview trims trailing space before the ellipsis`() {
        val preview = CompletionNotificationPolicy.preview("alpha beta gamma", maxChars = 7)
        assertEquals("alpha…", preview)
        assertTrue(preview.length <= 7)
    }

    @Test
    fun `preview of exactly the limit is not truncated`() {
        val answer = "b".repeat(20)
        assertEquals(answer, CompletionNotificationPolicy.preview(answer, maxChars = 20))
    }

    @Test
    fun `preview of blank input is empty`() {
        assertEquals("", CompletionNotificationPolicy.preview(null))
        assertEquals("", CompletionNotificationPolicy.preview(""))
        assertEquals("", CompletionNotificationPolicy.preview("   \n\t "))
    }

    @Test
    fun `preview with a one character budget is just the ellipsis`() {
        assertEquals("…", CompletionNotificationPolicy.preview("long answer", maxChars = 1))
    }

    @Test
    fun `preview with a non positive budget is empty`() {
        assertEquals("", CompletionNotificationPolicy.preview("long answer", maxChars = 0))
        assertEquals("", CompletionNotificationPolicy.preview("long answer", maxChars = -5))
    }

    // ---- contentText -----------------------------------------------------------

    @Test
    fun `content text uses the preview when the answer is present`() {
        assertEquals(
            "42",
            CompletionNotificationPolicy.contentText(Outcome.ANSWER_READY, "  42 ")
        )
    }

    @Test
    fun `content text falls back when the answer is blank`() {
        assertEquals(
            "Your answer is ready.",
            CompletionNotificationPolicy.contentText(Outcome.ANSWER_READY, null)
        )
    }

    @Test
    fun `content text falls back when the error message is blank`() {
        assertEquals(
            "The request could not be completed.",
            CompletionNotificationPolicy.contentText(Outcome.FAILED, "   ")
        )
    }

    @Test
    fun `content text shows the error message`() {
        assertEquals(
            "HTTP 500: TTS chunk 1/1 failed",
            CompletionNotificationPolicy.contentText(
                Outcome.FAILED,
                "HTTP 500: TTS chunk 1/1 failed"
            )
        )
    }
}
