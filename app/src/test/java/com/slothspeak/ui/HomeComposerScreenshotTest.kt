package com.slothspeak.ui

import android.view.View
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.SoftwareKeyboardController
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotFocused
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performImeAction
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.core.graphics.Insets
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.github.takahirom.roborazzi.RoborazziOptions
import com.github.takahirom.roborazzi.RoborazziRule
import com.github.takahirom.roborazzi.RoborazziTaskType
import com.github.takahirom.roborazzi.captureRoboImage
import com.slothspeak.data.CompatibleProviderConfig
import com.slothspeak.data.LlmProviderUiState
import com.slothspeak.ui.components.ChatComposer
import com.slothspeak.ui.components.ModelSwitcherContent
import com.slothspeak.ui.components.QAPairCard
import com.slothspeak.ui.screens.KeepLatestVisibleOnImeOpen
import com.slothspeak.ui.screens.MainScaffold
import com.slothspeak.ui.theme.SlothSpeakTheme
import kotlin.math.abs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Screenshot coverage for the chat-style home screen: bottom composer with
 * mic/send and the model pill below ("Add model" when nothing is configured),
 * the flat model switcher (one row per provider, tap to switch), and the Q&A
 * card with the read-aloud speaker button.
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34], qualifiers = "w411dp-h891dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class HomeComposerScreenshotTest {

    @get:Rule
    val roborazziRule = RoborazziRule(
        options = RoborazziRule.Options(
            roborazziOptions = RoborazziOptions(
                taskType = RoborazziTaskType.Record
            )
        )
    )

    @get:Rule
    val rule = createComposeRule()

    private val zaiConfig = CompatibleProviderConfig.createZai("zai-1")

    private val zai = LlmProviderUiState(
        providerId = zaiConfig.id,
        displayName = zaiConfig.displayName,
        modelId = zaiConfig.modelId,
        baseUrl = zaiConfig.baseUrl,
        active = true,
        thinkingEnabled = true,
        thinkingLevel = "high",
        hasKey = true
    )

    private val deepSeekConfig = CompatibleProviderConfig.createDeepSeek("deepseek-1")

    private val deepSeek = LlmProviderUiState(
        providerId = deepSeekConfig.id,
        displayName = deepSeekConfig.displayName,
        modelId = deepSeekConfig.modelId,
        baseUrl = deepSeekConfig.baseUrl,
        thinkingEnabled = true,
        thinkingLevel = "high",
        hasKey = true
    )

    /** A keyless local endpoint (Ollama / LM Studio) — fully usable without a key. */
    private val ollama = LlmProviderUiState(
        providerId = "custom-ollama",
        displayName = "Ollama",
        modelId = "qwen3:8b",
        baseUrl = "http://192.168.1.20:11434/v1/",
        hasKey = false
    )

    @Test
    fun homeComposer_withModelPillBelow_png() {
        rule.setContent {
            SlothSpeakTheme {
                Surface(modifier = Modifier.fillMaxSize()) {
                    Column(
                        modifier = Modifier.fillMaxSize(),
                        verticalArrangement = Arrangement.Bottom
                    ) {
                        ChatComposer(
                            voiceAvailable = true,
                            onMicClick = {},
                            onVoiceUnavailable = {},
                            onSend = {},
                            activeProvider = zai,
                            onModelPillClick = {}
                        )
                    }
                }
            }
        }
        rule.waitForIdle()

        rule.onNodeWithText("Ask anything…").assertExists()
        rule.onNodeWithContentDescription("Voice chat").assertExists()
        rule.onNodeWithContentDescription("Send").assertExists()
        // Model pill rendered directly below the composer row, showing the model id
        rule.onNodeWithText("glm-5.3").assertExists()
        rule.onNodeWithContentDescription("Switch model").assertExists()

        rule.onRoot().captureRoboImage("build/ui-screenshots/homeComposer_withModelPillBelow.png")
    }

    @Test
    fun homeComposer_noActiveModel_showsAddModelPill_png() {
        rule.setContent {
            SlothSpeakTheme {
                Surface(modifier = Modifier.fillMaxSize()) {
                    Column(
                        modifier = Modifier.fillMaxSize(),
                        verticalArrangement = Arrangement.Bottom
                    ) {
                        ChatComposer(
                            voiceAvailable = false,
                            onMicClick = {},
                            onVoiceUnavailable = {},
                            onSend = {},
                            activeProvider = null,
                            onModelPillClick = {}
                        )
                    }
                }
            }
        }
        rule.waitForIdle()

        // Without a configured provider the pill shows "Add model" instead of a blank pill.
        rule.onNodeWithText("Add model").assertExists()
        rule.onNodeWithContentDescription("Switch model").assertExists()

        rule.onRoot().captureRoboImage("build/ui-screenshots/homeComposer_noActiveModel_addModelPill.png")
    }

    @Test
    fun modelSwitcher_flatRows_png() {
        rule.setContent {
            SlothSpeakTheme {
                Surface(modifier = Modifier.fillMaxWidth()) {
                    ModelSwitcherContent(
                        providers = listOf(zai, deepSeek, ollama),
                        onSelectProvider = { _ -> },
                        onManageModels = {}
                    )
                }
            }
        }
        rule.waitForIdle()

        // One row per provider: name + model id; only the active one carries a check badge.
        rule.onNodeWithText("Z.ai").assertExists()
        rule.onNodeWithText("DeepSeek").assertExists()
        rule.onNodeWithText("Ollama").assertExists()
        rule.onNodeWithText("glm-5.3").assertExists()
        rule.onNodeWithText("deepseek-v4-flash").assertExists()
        rule.onNodeWithText("qwen3:8b").assertExists()
        rule.onNodeWithContentDescription("Active").assertExists()
        // No expandable sub-level anymore.
        rule.onAllNodesWithContentDescription("Expand models").assertCountEquals(0)
        rule.onAllNodesWithContentDescription("Collapse models").assertCountEquals(0)

        rule.onRoot().captureRoboImage("build/ui-screenshots/modelSwitcher_flatRows.png")
    }

    @Test
    fun modelSwitcher_tappingARowSelectsThatProviderAndDismisses() {
        val selected = mutableListOf<String>()
        var dismissCalls = 0
        rule.setContent {
            SlothSpeakTheme {
                Surface(modifier = Modifier.fillMaxWidth()) {
                    ModelSwitcherContent(
                        providers = listOf(zai, deepSeek, ollama),
                        onSelectProvider = { selected += it.providerId },
                        onManageModels = {},
                        onDismiss = { dismissCalls++ }
                    )
                }
            }
        }
        rule.waitForIdle()

        rule.onNodeWithText("DeepSeek").performClick()
        rule.waitForIdle()

        assertEquals(listOf("deepseek-1"), selected)
        assertEquals(1, dismissCalls)
    }

    @Test
    fun qaPairCard_withSpeakerButton_png() {
        rule.setContent {
            SlothSpeakTheme {
                Surface(modifier = Modifier.fillMaxWidth()) {
                    QAPairCard(
                        questionText = "What is the capital of France?",
                        answerText = "The capital of France is Paris. It has been the " +
                            "country's center of politics, culture, and economy for centuries.",
                        timestamp = System.currentTimeMillis(),
                        audioFiles = null,
                        onReplayClick = null,
                        model = "gpt-5.5",
                        llmResponseSeconds = 4,
                        canSpeak = true,
                        onSpeakClick = {}
                    )
                }
            }
        }
        rule.waitForIdle()

        rule.onNodeWithText("What is the capital of France?").assertExists()
        rule.onNodeWithContentDescription("Read aloud").assertExists()
        rule.onNodeWithContentDescription("Copy").assertExists()

        rule.onRoot().captureRoboImage("build/ui-screenshots/qaPairCard_withSpeakerButton.png")
    }

    @OptIn(ExperimentalMaterial3Api::class)
    @Test
    fun homeScreen_imeOpen_composerAndModelPill_png() {
        val samplePairs = listOf(
            "What is the capital of France?" to
                "The capital of France is Paris, situated on the Seine river in northern France.",
            "How about Italy?" to
                "The capital of Italy is Rome, known for nearly three millennia of influential art and architecture.",
            "And what about Japan?" to
                "The capital of Japan is Tokyo, the world's most populous metropolitan area."
        )
        var hostView: View? = null
        var density: Density? = null
        var modelPillClicks = 0

        rule.setContent {
            hostView = LocalView.current
            density = LocalDensity.current
            val snackbarHostState = remember { SnackbarHostState() }
            val listState = rememberLazyListState()
            KeepLatestVisibleOnImeOpen(listState = listState, itemCount = samplePairs.size)

            SlothSpeakTheme {
                MainScaffold(
                    snackbarHostState = snackbarHostState,
                    topBar = {
                        TopAppBar(
                            title = {
                                Text(
                                    "SlothSpeak",
                                    style = MaterialTheme.typography.headlineMedium
                                )
                            },
                            colors = TopAppBarDefaults.topAppBarColors(
                                containerColor = MaterialTheme.colorScheme.background
                            )
                        )
                    }
                ) {
                    Column(modifier = Modifier.fillMaxSize()) {
                        LazyColumn(
                            state = listState,
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxWidth()
                                .padding(horizontal = 16.dp),
                            verticalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            items(samplePairs) { (q, a) ->
                                QAPairCard(
                                    questionText = q,
                                    answerText = a,
                                    timestamp = 1700000000000L,
                                    audioFiles = null,
                                    onReplayClick = null,
                                    model = "gpt-6.2-astra",
                                    llmResponseSeconds = 4
                                )
                            }
                            item {
                                Spacer(modifier = Modifier.height(8.dp))
                            }
                        }

                        ChatComposer(
                            voiceAvailable = true,
                            onMicClick = {},
                            onVoiceUnavailable = {},
                            onSend = {},
                            activeProvider = zai,
                            onModelPillClick = { modelPillClicks++ }
                        )
                    }
                }
            }
        }
        rule.waitForIdle()

        val targetView = requireNotNull(hostView)
        val activeDensity = requireNotNull(density)
        val statusBarDp = 36.dp
        val navBarDp = 48.dp
        val imeDp = 300.dp
        val statusBarPx = with(activeDensity) { statusBarDp.roundToPx() }
        val navBarPx = with(activeDensity) { navBarDp.roundToPx() }
        val imePx = with(activeDensity) { imeDp.roundToPx() }

        // 1. Baseline: keyboard closed, edge-to-edge status bar + navigation bar insets
        val closedInsets = WindowInsetsCompat.Builder()
            .setInsets(WindowInsetsCompat.Type.statusBars(), Insets.of(0, statusBarPx, 0, 0))
            .setInsets(WindowInsetsCompat.Type.navigationBars(), Insets.of(0, 0, 0, navBarPx))
            .setInsets(WindowInsetsCompat.Type.ime(), Insets.NONE)
            .build()
        rule.runOnUiThread {
            ViewCompat.dispatchApplyWindowInsets(targetView, closedInsets)
        }
        rule.waitForIdle()

        val rootBounds = rule.onRoot().getUnclippedBoundsInRoot()
        val topBarClosed = rule.onNodeWithText("SlothSpeak").getUnclippedBoundsInRoot()
        val inputClosed = rule.onNodeWithText("Ask anything…").getUnclippedBoundsInRoot()
        val modelPillClosed = rule.onNodeWithText("glm-5.3").getUnclippedBoundsInRoot()

        // 2. Keyboard open: 300dp IME inset alongside the same 48dp navigation bar inset
        val openInsets = WindowInsetsCompat.Builder()
            .setInsets(WindowInsetsCompat.Type.statusBars(), Insets.of(0, statusBarPx, 0, 0))
            .setInsets(WindowInsetsCompat.Type.navigationBars(), Insets.of(0, 0, 0, navBarPx))
            .setInsets(WindowInsetsCompat.Type.ime(), Insets.of(0, 0, 0, imePx))
            .build()
        rule.runOnUiThread {
            ViewCompat.dispatchApplyWindowInsets(targetView, openInsets)
        }
        rule.waitForIdle()

        val topBarOpen = rule.onNodeWithText("SlothSpeak").getUnclippedBoundsInRoot()
        val inputOpen = rule.onNodeWithText("Ask anything…").getUnclippedBoundsInRoot()
        val modelPillOpen = rule.onNodeWithText("glm-5.3").getUnclippedBoundsInRoot()
        val latestQuestion = rule.onNodeWithText("And what about Japan?").getUnclippedBoundsInRoot()

        val imeTopDp = rootBounds.bottom - imeDp
        val expectedLiftDp = imeDp - navBarDp // 252dp: IME replaces nav bar, no double-padding

        // Top bar stays anchored at the top
        assertEquals(topBarClosed.top.value, topBarOpen.top.value, 1f)

        // Both the input box and the model chip below it sit completely above the keyboard
        assertTrue(
            "Expected input box bottom (${inputOpen.bottom}) <= IME top ($imeTopDp)",
            inputOpen.bottom <= imeTopDp
        )
        assertTrue(
            "Expected model chip bottom (${modelPillOpen.bottom}) <= IME top ($imeTopDp)",
            modelPillOpen.bottom <= imeTopDp
        )

        // Model chip lifts by (ime - navBar), confirming zero double-padding with navigationBars
        val actualLiftDp = modelPillClosed.bottom - modelPillOpen.bottom
        assertTrue(
            "Expected model chip to lift by ~$expectedLiftDp (got $actualLiftDp; closed=${modelPillClosed.bottom}, open=${modelPillOpen.bottom})",
            abs(actualLiftDp.value - expectedLiftDp.value) <= 2f
        )

        // Latest conversation item remains visible above the composer
        assertTrue(
            "Expected latest message (${latestQuestion.bottom}) above input (${inputOpen.top})",
            latestQuestion.bottom <= inputOpen.top
        )

        // Model chip stays tappable with keyboard open
        rule.onNodeWithText("glm-5.3").performClick()
        rule.waitForIdle()
        assertEquals(1, modelPillClicks)

        rule.onRoot().captureRoboImage("build/ui-screenshots/homeScreen_imeOpen_composerAndModelPill.png")
    }

    @Test
    fun keepLatestVisibleOnImeOpen_clampsIndexWhenListHasFewerItems() {
        val samplePairs = listOf(
            "Question 1" to "Answer 1",
            "Question 2" to "Answer 2",
            "Question 3" to "Answer 3"
        )
        var hostView: View? = null
        var density: Density? = null

        rule.setContent {
            hostView = LocalView.current
            density = LocalDensity.current
            val listState = rememberLazyListState()
            // Intentionally pass an itemCount larger than LazyColumn's totalItemsCount (no trailing spacer)
            KeepLatestVisibleOnImeOpen(listState = listState, itemCount = samplePairs.size + 5)

            SlothSpeakTheme {
                Surface(modifier = Modifier.fillMaxSize()) {
                    LazyColumn(
                        state = listState,
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(horizontal = 16.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        items(samplePairs) { (q, a) ->
                            QAPairCard(
                                questionText = q,
                                answerText = a,
                                timestamp = 1700000000000L,
                                audioFiles = null,
                                onReplayClick = null
                            )
                        }
                    }
                }
            }
        }
        rule.waitForIdle()

        val targetView = requireNotNull(hostView)
        val imePx = with(requireNotNull(density)) { 300.dp.roundToPx() }
        val openInsets = WindowInsetsCompat.Builder()
            .setInsets(WindowInsetsCompat.Type.ime(), Insets.of(0, 0, 0, imePx))
            .build()
        rule.runOnUiThread {
            ViewCompat.dispatchApplyWindowInsets(targetView, openInsets)
        }
        rule.waitForIdle()

        // Clamped scroll succeeds without throwing and keeps the last card present
        rule.onNodeWithText("Question 3").assertExists()
    }

    @Test
    fun homeComposer_activeTurnEmpty_png() {
        var stopClicks = 0
        rule.setContent {
            SlothSpeakTheme {
                Surface(modifier = Modifier.fillMaxSize()) {
                    Column(
                        modifier = Modifier.fillMaxSize(),
                        verticalArrangement = Arrangement.Bottom
                    ) {
                        ChatComposer(
                            voiceAvailable = true,
                            onMicClick = {},
                            onVoiceUnavailable = {},
                            onSend = {},
                            activeProvider = zai,
                            onModelPillClick = {},
                            isTurnActive = true,
                            onStop = { stopClicks++ },
                            onSteer = {}
                        )
                    }
                }
            }
        }
        rule.waitForIdle()

        rule.onNodeWithText("Steer or add instructions…").assertExists()
        rule.onNodeWithContentDescription("Voice chat").assertExists()
        rule.onNodeWithContentDescription("Stop").assertExists()
        rule.onNodeWithText("Stop").assertExists()
        rule.onNodeWithContentDescription("Send").assertDoesNotExist()

        rule.onRoot().captureRoboImage("build/ui-screenshots/homeComposer_activeTurnEmpty.png")

        rule.onNodeWithContentDescription("Stop").performClick()
        rule.waitForIdle()
        assertEquals(1, stopClicks)
    }

    @Test
    fun homeComposer_activeTurnTyping_png() {
        val steered = mutableListOf<String>()
        rule.setContent {
            SlothSpeakTheme {
                Surface(modifier = Modifier.fillMaxSize()) {
                    Column(
                        modifier = Modifier.fillMaxSize(),
                        verticalArrangement = Arrangement.Bottom
                    ) {
                        ChatComposer(
                            voiceAvailable = true,
                            onMicClick = {},
                            onVoiceUnavailable = {},
                            onSend = {},
                            activeProvider = zai,
                            onModelPillClick = {},
                            isTurnActive = true,
                            onStop = {},
                            onSteer = { steered += it },
                            initialText = "Also check caching"
                        )
                    }
                }
            }
        }
        rule.waitForIdle()

        rule.onNodeWithText("Also check caching").assertExists()
        rule.onNodeWithContentDescription("Stop").assertExists()
        rule.onNodeWithContentDescription("Steer").assertExists()
        rule.onNodeWithText("Steer").assertExists()
        rule.onNodeWithContentDescription("Voice chat").assertDoesNotExist()

        rule.onRoot().captureRoboImage("build/ui-screenshots/homeComposer_activeTurnTyping.png")

        rule.onNodeWithText("Steer").performClick()
        rule.waitForIdle()
        assertEquals(listOf("Also check caching"), steered)
        rule.onNodeWithText("Steer or add instructions…").assertExists()
        rule.onNodeWithContentDescription("Voice chat").assertExists()
    }

    @Test
    fun homeComposer_activeTurn_compactStopAndImeSteerWork() {
        val steered = mutableListOf<String>()
        var stopClicks = 0
        rule.setContent {
            SlothSpeakTheme {
                Surface(modifier = Modifier.fillMaxSize()) {
                    Column(
                        modifier = Modifier.fillMaxSize(),
                        verticalArrangement = Arrangement.Bottom
                    ) {
                        ChatComposer(
                            voiceAvailable = true,
                            onMicClick = {},
                            onVoiceUnavailable = {},
                            onSend = {},
                            activeProvider = zai,
                            onModelPillClick = {},
                            isTurnActive = true,
                            onStop = { stopClicks++ },
                            onSteer = { steered += it }
                        )
                    }
                }
            }
        }
        rule.waitForIdle()

        rule.onNodeWithText("Steer or add instructions…").performTextInput("  Focus on latency  ")
        rule.waitForIdle()

        rule.onNodeWithContentDescription("Stop").performClick()
        rule.waitForIdle()
        assertEquals(1, stopClicks)

        rule.onNodeWithText("  Focus on latency  ").performImeAction()
        rule.waitForIdle()
        assertEquals(listOf("Focus on latency"), steered)
        rule.onNodeWithText("Steer or add instructions…").assertExists()
    }

    @Test
    fun homeComposer_midTurnModelNotice_png() {
        rule.setContent {
            SlothSpeakTheme {
                Surface(modifier = Modifier.fillMaxSize()) {
                    Column(
                        modifier = Modifier.fillMaxSize(),
                        verticalArrangement = Arrangement.Bottom
                    ) {
                        ChatComposer(
                            voiceAvailable = true,
                            onMicClick = {},
                            onVoiceUnavailable = {},
                            onSend = {},
                            activeProvider = deepSeek,
                            onModelPillClick = {},
                            isTurnActive = true,
                            onStop = {},
                            onSteer = {},
                            showMidTurnModelNotice = true
                        )
                    }
                }
            }
        }
        rule.waitForIdle()

        rule.onNodeWithText("deepseek-v4-flash").assertExists()
        rule.onNodeWithText("Applies to next turn").assertExists()

        rule.onRoot().captureRoboImage("build/ui-screenshots/homeComposer_midTurnModelNotice.png")
    }

    // ------------------------------------------------------------------
    // Keyboard dismissal on submit / mic
    // ------------------------------------------------------------------

    /** Counts IME hide requests so tests can assert the keyboard was dismissed. */
    private class FakeSoftwareKeyboardController : SoftwareKeyboardController {
        var hideCount = 0
        override fun show() { /* no-op */ }
        override fun hide() { hideCount++ }
    }

    @Composable
    private fun ComposerWithKeyboard(
        keyboard: FakeSoftwareKeyboardController,
        voiceAvailable: Boolean = true,
        onMicClick: () -> Unit = {},
        onSend: (String) -> Unit = {},
        isTurnActive: Boolean = false,
        onSteer: ((String) -> Unit)? = null
    ) {
        SlothSpeakTheme {
            CompositionLocalProvider(LocalSoftwareKeyboardController provides keyboard) {
                Surface(modifier = Modifier.fillMaxSize()) {
                    Column(
                        modifier = Modifier.fillMaxSize(),
                        verticalArrangement = Arrangement.Bottom
                    ) {
                        ChatComposer(
                            voiceAvailable = voiceAvailable,
                            onMicClick = onMicClick,
                            onVoiceUnavailable = {},
                            onSend = onSend,
                            activeProvider = zai,
                            onModelPillClick = {},
                            isTurnActive = isTurnActive,
                            onStop = {},
                            onSteer = onSteer
                        )
                    }
                }
            }
        }
    }

    @Test
    fun homeComposer_sendButton_hidesKeyboardAndClearsFocus() {
        val keyboard = FakeSoftwareKeyboardController()
        val sent = mutableListOf<String>()
        rule.setContent { ComposerWithKeyboard(keyboard, onSend = { sent += it }) }
        rule.waitForIdle()

        rule.onNodeWithText("Ask anything…").performTextInput("Hello world")
        rule.waitForIdle()
        rule.onNodeWithText("Hello world").assertIsFocused()
        assertEquals(0, keyboard.hideCount)

        rule.onNodeWithContentDescription("Send").performClick()
        rule.waitForIdle()

        assertEquals(listOf("Hello world"), sent)
        assertEquals(1, keyboard.hideCount)
        rule.onNodeWithText("Ask anything…").assertIsNotFocused()
    }

    @Test
    fun homeComposer_imeSendAction_hidesKeyboardAndClearsFocus() {
        val keyboard = FakeSoftwareKeyboardController()
        val sent = mutableListOf<String>()
        rule.setContent { ComposerWithKeyboard(keyboard, onSend = { sent += it }) }
        rule.waitForIdle()

        rule.onNodeWithText("Ask anything…").performTextInput("Via IME")
        rule.waitForIdle()
        rule.onNodeWithText("Via IME").assertIsFocused()
        assertEquals(0, keyboard.hideCount)

        rule.onNodeWithText("Via IME").performImeAction()
        rule.waitForIdle()

        assertEquals(listOf("Via IME"), sent)
        assertEquals(1, keyboard.hideCount)
        rule.onNodeWithText("Ask anything…").assertIsNotFocused()
    }

    @Test
    fun homeComposer_steerButton_hidesKeyboardAndClearsFocus() {
        val keyboard = FakeSoftwareKeyboardController()
        val steered = mutableListOf<String>()
        rule.setContent {
            ComposerWithKeyboard(
                keyboard,
                isTurnActive = true,
                onSteer = { steered += it }
            )
        }
        rule.waitForIdle()

        rule.onNodeWithText("Steer or add instructions…").performTextInput("Focus on latency")
        rule.waitForIdle()
        rule.onNodeWithText("Focus on latency").assertIsFocused()
        assertEquals(0, keyboard.hideCount)

        rule.onNodeWithContentDescription("Steer").performClick()
        rule.waitForIdle()

        assertEquals(listOf("Focus on latency"), steered)
        assertEquals(1, keyboard.hideCount)
        rule.onNodeWithText("Steer or add instructions…").assertIsNotFocused()
    }

    @Test
    fun homeComposer_micClick_hidesKeyboard() {
        val keyboard = FakeSoftwareKeyboardController()
        var micClicks = 0
        rule.setContent {
            ComposerWithKeyboard(keyboard, onMicClick = { micClicks++ })
        }
        rule.waitForIdle()

        // Focus the field first so the mic tap has a keyboard to dismiss.
        rule.onNodeWithText("Ask anything…").performTextInput("Record instead")
        rule.waitForIdle()
        rule.onNodeWithText("Record instead").assertIsFocused()
        assertEquals(0, keyboard.hideCount)

        rule.onNodeWithContentDescription("Voice chat").performClick()
        rule.waitForIdle()

        assertEquals(1, micClicks)
        assertEquals(1, keyboard.hideCount)
        rule.onNodeWithText("Record instead").assertIsNotFocused()
    }
}
