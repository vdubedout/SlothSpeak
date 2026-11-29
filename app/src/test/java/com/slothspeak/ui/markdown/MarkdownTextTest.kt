package com.slothspeak.ui.markdown

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.slothspeak.ui.theme.SlothSpeakTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(sdk = [34])
class MarkdownTextTest {

    @get:Rule
    val rule = createComposeRule()

    @Test
    fun isAllowedMarkdownUri_allowsOnlyHttpHttpsMailto() {
        assertTrue(isAllowedMarkdownUri("https://example.com"))
        assertTrue(isAllowedMarkdownUri("HTTP://EXAMPLE.COM/path"))
        assertTrue(isAllowedMarkdownUri("mailto:user@example.com"))

        assertFalse(isAllowedMarkdownUri("javascript:alert(1)"))
        assertFalse(isAllowedMarkdownUri("data:text/html,<script>"))
        assertFalse(isAllowedMarkdownUri("file:///etc/passwd"))
        assertFalse(isAllowedMarkdownUri("intent://scan/#Intent;end"))
        assertFalse(isAllowedMarkdownUri("no-scheme"))
    }

    @Test
    fun markdownText_handlesEmptyAndUnclosedFenceSafely() {
        rule.setContent {
            SlothSpeakTheme {
                MarkdownText(markdown = "")
                MarkdownText(markdown = "```python\nprint('still streaming')")
            }
        }
        rule.waitForIdle()
        rule.onNodeWithText("print('still streaming')", substring = true).assertExists()
    }

    @Test
    fun markdownText_rendersIndentedCodeBlock() {
        rule.setContent {
            SlothSpeakTheme {
                MarkdownText(markdown = "Here is code:\n\n    val x = 42\n")
            }
        }
        rule.waitForIdle()
        rule.onNodeWithText("Here is code:").assertExists()
        rule.onNodeWithText("val x = 42").assertExists()
    }

    @Test
    fun markdownText_swallowsBlockedAndThrowingUris() {
        val opened = mutableListOf<String>()
        val fakeUriHandler = object : UriHandler {
            override fun openUri(uri: String) {
                if (uri.contains("boom")) throw IllegalStateException("bad uri")
                opened += uri
            }
        }

        rule.setContent {
            SlothSpeakTheme {
                CompositionLocalProvider(LocalUriHandler provides fakeUriHandler) {
                    androidx.compose.foundation.layout.Column {
                        MarkdownText(markdown = "[safe](https://example.com)")
                        MarkdownText(markdown = "[unsafe](javascript:alert(1))")
                        MarkdownText(markdown = "[throws](https://boom.example.com)")
                    }
                }
            }
        }
        rule.waitForIdle()

        rule.onNodeWithText("unsafe").performClick()
        assertTrue(opened.isEmpty())

        rule.onNodeWithText("throws").performClick()
        assertTrue(opened.isEmpty())

        rule.onNodeWithText("safe").performClick()
        assertEquals(listOf("https://example.com"), opened)
    }
}
