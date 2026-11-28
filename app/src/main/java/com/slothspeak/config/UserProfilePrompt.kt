package com.slothspeak.config

/**
 * Injects the user's "About me" profile into the system prompt (issue #18).
 *
 * The profile is always included while it is non-blank — for every provider and every
 * conversation — so the model knows who it is serving. A blank profile leaves the base
 * prompt byte-for-byte unchanged.
 */
internal const val ABOUT_ME_HEADER = "About the user (user-provided profile):"

/**
 * [basePrompt] followed by a blank line and the clearly-framed user profile when [aboutMe]
 * is non-blank; otherwise [basePrompt] unchanged.
 */
internal fun composeSystemPromptWithUserProfile(basePrompt: String, aboutMe: String): String {
    val profile = aboutMe.trim()
    if (profile.isEmpty()) return basePrompt
    val base = basePrompt.trimEnd()
    return if (base.isEmpty()) {
        "$ABOUT_ME_HEADER\n$profile"
    } else {
        "$base\n\n$ABOUT_ME_HEADER\n$profile"
    }
}
