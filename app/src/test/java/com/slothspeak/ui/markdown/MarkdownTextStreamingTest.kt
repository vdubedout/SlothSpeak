package com.slothspeak.ui.markdown

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.slothspeak.ui.theme.SlothSpeakTheme
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Regression tests for token-by-token streaming through [MarkdownText] (PR #37 follow-up):
 * the renderer must keep the previously parsed document on screen while the next chunk parses
 * instead of flashing through the renderer's empty, 0-height `State.Loading` box.
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34])
class MarkdownTextStreamingTest {

    @get:Rule
    val rule = createComposeRule()

    @Test
    fun markdownText_streamingChunksNeverFlashToBlankLoadingState() {
        val opening = "Streaming answer starts here."
        var markdown by mutableStateOf(opening)
        val chunkCount = 30

        rule.setContent {
            SlothSpeakTheme {
                MarkdownText(markdown = markdown)
            }
        }
        rule.waitForIdle()
        rule.onNodeWithText(opening, substring = true).assertExists()

        // Park one blocking coroutine on every `Dispatchers.Default` worker so the renderer's
        // async (re)parse of each chunk cannot complete until released. While a chunk is pending
        // the previous document must stay rendered; the pre-fix behaviour emitted `State.Loading`
        // synchronously on every update, which would blank the composable here.
        val release = CountDownLatch(1)
        val started = CountDownLatch(DEFAULT_POOL_SIZE)
        val blockers = (1..DEFAULT_POOL_SIZE).map {
            CoroutineScope(Dispatchers.Default).launch {
                started.countDown()
                release.await()
            }
        }

        try {
            assertTrue("Default dispatcher workers did not start in time", started.await(30, TimeUnit.SECONDS))

            repeat(chunkCount) { index ->
                markdown += " Chunk $index arrives."
                // Applies the recomposition + LaunchedEffect(updateInput) and settles the tree.
                rule.waitForIdle()

                // Still showing the previously parsed document: never an empty/0-height
                // Loading box. (The newest chunk itself can't render yet — the parser is
                // blocked — so the opening text is the proof that nothing was blanked.)
                rule.onNodeWithText(opening, substring = true).assertExists()
            }
        } finally {
            release.countDown()
            runBlocking { blockers.forEach { it.join() } }
        }

        // Once the parser is free again the final chunk is rendered.
        rule.waitUntil(timeoutMillis = 10_000) {
            rule.onAllNodesWithText("Chunk ${chunkCount - 1} arrives.", substring = true)
                .fetchSemanticsNodes()
                .isNotEmpty()
        }
        rule.onNodeWithText("Chunk ${chunkCount - 1} arrives.", substring = true).assertExists()
    }

    private companion object {
        /** Mirrors `Dispatchers.Default`'s core pool size so every worker can be occupied. */
        val DEFAULT_POOL_SIZE: Int =
            System.getProperty("kotlinx.coroutines.scheduler.core.pool.size")?.toIntOrNull()
                ?: Runtime.getRuntime().availableProcessors().coerceAtLeast(2)
    }
}
