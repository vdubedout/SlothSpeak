package com.slothspeak.data

import android.content.Context
import android.content.SharedPreferences

/**
 * User-controlled memory settings (issue #18), following the testable
 * [ToolConfigManager] pattern: a plain-prefs `internal` constructor for unit tests and a
 * production constructor for the app.
 *
 * "About me" is a free-text profile the LLM must always receive; it is not a secret, so it
 * lives in ordinary [SharedPreferences]. Conversation summaries themselves live in Room.
 */
class MemoryConfigManager internal constructor(
    private val configPrefs: SharedPreferences
) {

    constructor(context: Context) : this(
        configPrefs = context.getSharedPreferences(PREFS_CONFIG, Context.MODE_PRIVATE)
    )

    // --- About me (always injected into the system prompt) ---

    /** The user's profile text, or an empty string when they have not written one. */
    fun getAboutMe(): String {
        val stored = try {
            configPrefs.getString(KEY_ABOUT_ME, null)
        } catch (_: ClassCastException) {
            null
        }
        return stored.orEmpty()
    }

    /** Stores [text] trimmed; blank input clears the profile. */
    fun setAboutMe(text: String) {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) {
            clearAboutMe()
        } else {
            configPrefs.edit().putString(KEY_ABOUT_ME, trimmed).apply()
        }
    }

    fun clearAboutMe() {
        configPrefs.edit().remove(KEY_ABOUT_ME).apply()
    }

    // --- Background summarisation ---

    /** Whether a completed answer should trigger a background conversation summary. Default on. */
    fun isAutoSummarizeEnabled(): Boolean {
        return configPrefs.getBoolean(KEY_AUTO_SUMMARIZE, true)
    }

    fun setAutoSummarizeEnabled(enabled: Boolean) {
        configPrefs.edit().putBoolean(KEY_AUTO_SUMMARIZE, enabled).apply()
    }

    companion object {
        const val PREFS_CONFIG = "memory_config_prefs"

        internal const val KEY_ABOUT_ME = "about_me"
        internal const val KEY_AUTO_SUMMARIZE = "auto_summarize"
    }
}
