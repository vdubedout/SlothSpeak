package com.slothspeak.config

/**
 * System-level instructions sent to LLM providers.
 *
 * Edit these strings to change the behavior of all models.
 * SYSTEM_PROMPT is used for standard Q&A (OpenAI, Gemini, Claude, Grok).
 */
object SystemPrompts {

    const val SYSTEM_PROMPT =
        "Please provide an answer to this question. " +
        "The audience is university educated. " +
        "The prose will be read aloud, so write clearly and prioritize wording that sounds natural when spoken, " +
        "avoiding emojis or ASCII art. " +
        "When referencing sources, you may include concise Markdown links ([title](https://...)), citations, or clean Markdown formatting when helpful, " +
        "while keeping the underlying prose natural to read aloud. " +
        "Please define any acronyms the first time they are used. " +
        "Please avoid sycophancy and challenge any inappropriate assumptions made in the question when appropriate."

    const val FOLLOW_UP_PROMPT = "Do you have a follow-up?"
}
