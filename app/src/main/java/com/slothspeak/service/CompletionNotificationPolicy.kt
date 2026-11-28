package com.slothspeak.service

/**
 * Pure decision rules for the "answer is ready" completion notification (issue #24).
 *
 * The user gets a notification when — and only when — a prompt finishes while the app is
 * in the background, so Android no longer cuts the LLM/tool/TTS pipeline silently.
 * Keeping the rules free of the Android framework makes them fully unit-testable
 * (see `CompletionNotificationPolicyTest`); [BackgroundCompletionNotifier] only renders
 * whatever this policy decides.
 */
object CompletionNotificationPolicy {

    /** Maximum characters of answer/error text shown by the collapsed notification. */
    const val PREVIEW_MAX_CHARS = 160

    private const val ELLIPSIS = "…"
    private val WHITESPACE = Regex("\\s+")

    /** How the prompt ended. */
    enum class Outcome {
        ANSWER_READY,
        FAILED
    }

    /**
     * Strict issue rule: notify only when the prompt finished while the app was **not**
     * in the foreground, and never for a run the user cancelled themselves.
     */
    fun shouldPost(
        appInForegroundAtCompletion: Boolean,
        cancelled: Boolean = false
    ): Boolean = !appInForegroundAtCompletion && !cancelled

    fun title(outcome: Outcome): String = when (outcome) {
        Outcome.ANSWER_READY -> "Answer ready"
        Outcome.FAILED -> "Request failed"
    }

    /**
     * Collapses all whitespace runs into single spaces and truncates to at most
     * [maxChars] characters, ellipsis included. Blank input yields an empty string.
     */
    fun preview(text: String?, maxChars: Int = PREVIEW_MAX_CHARS): String {
        if (maxChars <= 0) return ""
        val collapsed = text.orEmpty().replace(WHITESPACE, " ").trim()
        if (collapsed.isEmpty()) return ""
        if (collapsed.length <= maxChars) return collapsed
        if (maxChars == 1) return ELLIPSIS
        return collapsed.take(maxChars - 1).trimEnd() + ELLIPSIS
    }

    /**
     * Notification body: the [preview] of [text], or a neutral fallback so the
     * notification is never blank when the answer/error text is missing.
     */
    fun contentText(
        outcome: Outcome,
        text: String?,
        maxChars: Int = PREVIEW_MAX_CHARS
    ): String {
        val preview = preview(text, maxChars)
        if (preview.isNotEmpty()) return preview
        return when (outcome) {
            Outcome.ANSWER_READY -> "Your answer is ready."
            Outcome.FAILED -> "The request could not be completed."
        }
    }
}
