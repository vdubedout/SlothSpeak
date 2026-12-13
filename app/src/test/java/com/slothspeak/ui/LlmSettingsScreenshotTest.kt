package com.slothspeak.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.github.takahirom.roborazzi.RoborazziOptions
import com.github.takahirom.roborazzi.RoborazziRule
import com.github.takahirom.roborazzi.RoborazziTaskType
import com.github.takahirom.roborazzi.captureRoboImage
import com.slothspeak.data.CompatibleProviderConfig
import com.slothspeak.data.LlmProviderUiState
import com.slothspeak.ui.screens.LlmProviderDialogSurface
import com.slothspeak.ui.screens.LlmProviderFormContent
import com.slothspeak.ui.screens.LlmSettingsSection
import com.slothspeak.ui.screens.LlmTemplateId
import com.slothspeak.ui.screens.RichContentPrivacySection
import com.slothspeak.ui.screens.SectionHeader
import com.slothspeak.ui.theme.SlothSpeakTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Screenshot coverage for the unified LLM settings section: empty state,
 * active provider with thinking chip, configured provider rows (with and
 * without a key), and the 3-template add-model chooser (Z.ai · DeepSeek ·
 * Custom).
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34], qualifiers = "w411dp-h1400dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class LlmSettingsScreenshotTest {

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
        thinkingEnabled = true,
        thinkingLevel = "high",
        hasKey = false
    )

    @Composable
    private fun Section(
        providers: List<LlmProviderUiState>,
        onSaveCompat: (CompatibleProviderConfig, String?) -> Unit = { _, _ -> }
    ) {
        SlothSpeakTheme {
            Surface(modifier = Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier
                        .padding(16.dp)
                        .verticalScroll(rememberScrollState())
                ) {
                    LlmSettingsSection(
                        providers = providers,
                        compatProviders = listOf(zaiConfig, deepSeekConfig),
                        onActivate = {},
                        onSaveCompat = onSaveCompat,
                        onDeleteCompat = {},
                        onSetThinking = { _, _, _ -> },
                        onFindSavedKey = { null },
                        onFetchModels = { _, _, _ -> Result.success(emptyList()) }
                    )
                }
            }
        }
    }

    @Test
    fun llmSettings_activeAndConfigured_png() {
        rule.setContent {
            Section(listOf(zai, deepSeek, ollama))
        }
        rule.waitForIdle()

        rule.onNodeWithText("LLM").assertExists()
        // Active card: Z.ai with its model id and an honest key status.
        rule.onNodeWithText("Z.ai").assertExists()
        rule.onNodeWithText("ACTIVE").assertExists()
        rule.onNodeWithText("glm-5.3").assertExists()
        rule.onNodeWithText("Thinking · High").assertExists()
        rule.onNodeWithText("Modify").assertExists()
        // Both keyed providers report a configured key; the local endpoint honestly does not.
        rule.onAllNodesWithText("Key configured").assertCountEquals(2)
        // Configured rows: DeepSeek (with key) and the keyless local endpoint.
        rule.onNodeWithText("DeepSeek").assertExists()
        rule.onNodeWithText("deepseek-v4-flash").assertExists()
        rule.onNodeWithText("Ollama").assertExists()
        rule.onNodeWithText("qwen3:8b").assertExists()
        rule.onNodeWithText("No key (local endpoint)").assertExists()
        rule.onNodeWithText("Add model").assertExists()
        // Built-in providers and the Grok/X search toggle are gone.
        rule.onNodeWithText("OpenAI").assertDoesNotExist()
        rule.onNodeWithText("Claude").assertDoesNotExist()
        rule.onNodeWithText("Gemini").assertDoesNotExist()
        rule.onNodeWithText("Search").assertDoesNotExist()
        rule.onNodeWithText("Enable web search").assertDoesNotExist()
        rule.onNodeWithText("Enable X search").assertDoesNotExist()

        rule.onRoot().captureRoboImage("build/ui-screenshots/llmSettings_activeAndConfigured.png")
    }

    @Test
    fun llmSettings_emptyState_png() {
        rule.setContent {
            Section(emptyList())
        }
        rule.waitForIdle()

        rule.onNodeWithText("No model configured yet").assertExists()
        rule.onNodeWithText(
            "Add an OpenAI-compatible provider (Z.ai, DeepSeek, or a custom endpoint) " +
                "to start answering questions."
        ).assertExists()
        rule.onNodeWithText("Add model").assertExists()

        rule.onRoot().captureRoboImage("build/ui-screenshots/llmSettings_emptyState.png")
    }

    @Test
    fun llmSettings_addModelFlow_png() {
        rule.setContent {
            Section(listOf(ollama))
        }
        rule.waitForIdle()

        rule.onNodeWithText("Add model").performClick()
        rule.waitForIdle()

        // The chooser is a clean 3-template layout: Z.ai · DeepSeek · Custom.
        rule.onNodeWithText("Pick a provider. All three use the same OpenAI-compatible setup flow.")
            .assertExists()
        rule.onNodeWithText("Z.ai").assertExists()
        rule.onNodeWithText("GLM").assertExists()
        rule.onNodeWithText("DeepSeek").assertExists()
        rule.onNodeWithText("V4").assertExists()
        rule.onNodeWithText("Custom").assertExists()
        rule.onNodeWithText("Self-hosted").assertExists()
        rule.onNodeWithText("OpenAI").assertDoesNotExist()
        rule.onNodeWithText("Gemini").assertDoesNotExist()
        rule.onNodeWithText("Claude").assertDoesNotExist()
        rule.onNodeWithText("xAI Grok").assertDoesNotExist()

        rule.onRoot().captureRoboImage("build/ui-screenshots/llmSettings_addModelFlow.png")
    }

    @Test
    fun llmSettings_providerDialog_streamResponsesToggle_png() {
        var savedConfig: CompatibleProviderConfig? = null
        // Render the exact dialog surface + content directly (matching McpServerDialog)
        // because Robolectric's Compose clock never idles for OutlinedTextField inside a Dialog window.
        rule.setContent {
            SlothSpeakTheme {
                Surface(modifier = Modifier.fillMaxSize()) {
                    Box(contentAlignment = Alignment.Center) {
                        LlmProviderDialogSurface {
                            LlmProviderFormContent(
                                provider = zai,
                                templateId = null,
                                compatProviders = listOf(zaiConfig, deepSeekConfig),
                                onDismiss = {},
                                onSaveCompat = { config, _ -> savedConfig = config },
                                onFindSavedKey = { null },
                                onFetchModels = { _, _, _ -> Result.success(emptyList()) }
                            )
                        }
                    }
                }
            }
        }
        rule.waitForIdle()

        rule.onNodeWithText(
            "Stream tokens live over SSE. Turn off only for servers that do not support streaming."
        ).performScrollTo().assertExists()
        rule.onNodeWithText("Stream responses").assertExists()
        rule.onNodeWithContentDescription("Toggle Stream responses").assertIsOn()

        rule.onRoot().captureRoboImage("build/ui-screenshots/llmSettings_providerDialog_streamResponses.png")

        rule.onNodeWithContentDescription("Toggle Stream responses").performClick()
        rule.waitForIdle()
        rule.onNodeWithContentDescription("Toggle Stream responses").assertIsOff()

        rule.onNodeWithText("Save").performClick()
        rule.waitForIdle()

        assertFalse(requireNotNull(savedConfig).streamResponses)
    }

    @Test
    fun llmSettings_addCustomProvider_streamResponsesDefaultsOn() {
        var savedConfig: CompatibleProviderConfig? = null
        rule.setContent {
            SlothSpeakTheme {
                Surface(modifier = Modifier.fillMaxSize()) {
                    Box(contentAlignment = Alignment.Center) {
                        LlmProviderDialogSurface {
                            LlmProviderFormContent(
                                provider = null,
                                templateId = LlmTemplateId.CUSTOM,
                                compatProviders = emptyList(),
                                onDismiss = {},
                                onSaveCompat = { config, _ -> savedConfig = config },
                                onFindSavedKey = { null },
                                onFetchModels = { _, _, _ -> Result.success(emptyList()) }
                            )
                        }
                    }
                }
            }
        }
        rule.waitForIdle()

        rule.onNodeWithContentDescription("Toggle Stream responses").performScrollTo().assertIsOn()
        rule.onNodeWithText("Base URL (include /v1/)").performScrollTo().performTextInput("http://localhost:11434/v1/")
        rule.onNodeWithText("Model ID").performScrollTo().performTextInput("qwen3:8b")
        rule.onNodeWithText("Save").performClick()
        rule.waitForIdle()

        val saved = requireNotNull(savedConfig)
        assertTrue(saved.streamResponses)
        assertEquals("http://localhost:11434/v1/", saved.baseUrl)
    }

    @Test
    fun settings_richContentPrivacySection_png() {
        val imageToggles = mutableListOf<Boolean>()
        val ogToggles = mutableListOf<Boolean>()
        rule.setContent {
            SlothSpeakTheme {
                Surface(modifier = Modifier.fillMaxWidth()) {
                    Column(modifier = Modifier.padding(16.dp)) {
                        SectionHeader("Rich content & privacy")
                        RichContentPrivacySection(
                            autoLoadExternalImages = true,
                            openGraphPreviewsEnabled = false,
                            onToggleAutoLoadExternalImages = { imageToggles += it },
                            onToggleOpenGraphPreviews = { ogToggles += it }
                        )
                    }
                }
            }
        }
        rule.waitForIdle()

        rule.onNodeWithText("Rich content & privacy").assertExists()
        rule.onNodeWithText("Auto-load external images").assertExists()
        rule.onNodeWithText("OpenGraph link previews").assertExists()
        rule.onNodeWithContentDescription("Toggle Auto-load external images").assertIsOn()
        rule.onNodeWithContentDescription("Toggle OpenGraph link previews").assertIsOff()

        rule.onRoot().captureRoboImage("build/ui-screenshots/settings_richContentPrivacySection.png")

        rule.onNodeWithContentDescription("Toggle Auto-load external images").performClick()
        rule.onNodeWithContentDescription("Toggle OpenGraph link previews").performClick()
        rule.waitForIdle()

        assertEquals(listOf(false), imageToggles)
        assertEquals(listOf(true), ogToggles)
    }
}
