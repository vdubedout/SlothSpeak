package com.slothspeak.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.github.takahirom.roborazzi.RoborazziOptions
import com.github.takahirom.roborazzi.RoborazziRule
import com.github.takahirom.roborazzi.RoborazziTaskType
import com.github.takahirom.roborazzi.captureRoboImage
import com.slothspeak.data.ApiKeyManager
import com.slothspeak.data.TtsProviderUiState
import com.slothspeak.ui.screens.TtsSettingsSection
import com.slothspeak.ui.theme.SlothSpeakTheme
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Screenshot + interaction coverage for the TTS settings section (issue #22):
 * every listed provider — active and inactive — exposes a delete icon guarded
 * by a confirmation dialog that states exactly what is removed.
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34], qualifiers = "w411dp-h1400dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class TtsSettingsScreenshotTest {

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

    private val onDevice = TtsProviderUiState(
        id = ApiKeyManager.TTS_PROVIDER_ONDEVICE,
        displayName = "On-device",
        description = "Android system TTS · free & offline",
        model = "",
        voice = "",
        baseUrl = null,
        configured = true,
        active = true,
        onDevice = true,
        hasKey = false,
        status = "On-device · free & offline"
    )

    private val custom = TtsProviderUiState(
        id = ApiKeyManager.TTS_PROVIDER_CUSTOM,
        displayName = "Custom",
        description = "Any OpenAI-compatible TTS endpoint",
        model = "orpheus-vllm",
        voice = "tara",
        baseUrl = "http://192.168.1.100:8000/v1/",
        configured = true,
        active = false,
        onDevice = false,
        hasKey = true,
        status = "Custom endpoint"
    )

    @Composable
    private fun Section(
        providers: List<TtsProviderUiState>,
        deleted: MutableList<String>
    ) {
        SlothSpeakTheme {
            Surface(modifier = Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier
                        .padding(16.dp)
                        .verticalScroll(rememberScrollState())
                ) {
                    TtsSettingsSection(
                        providers = providers,
                        onSetProvider = {},
                        onSetModel = {},
                        onSetVoice = {},
                        onSetBaseUrl = {},
                        onSaveCustomKey = {},
                        onDeleteCustomKey = {},
                        onDeleteProvider = { deleted.add(it) }
                    )
                }
            }
        }
    }

    @Test
    fun ttsSettings_deleteIconOnActiveAndInactiveProviders_png() {
        val deleted = mutableListOf<String>()
        rule.setContent {
            Section(listOf(onDevice, custom), deleted)
        }
        rule.waitForIdle()

        rule.onNodeWithText("Text-to-Speech").assertExists()
        rule.onNodeWithText("On-device").assertExists()
        rule.onNodeWithText("Custom").assertExists()
        rule.onNodeWithText("Use").assertExists()
        // Every displayed provider card/row has a delete control (issue #22).
        rule.onNodeWithContentDescription("Delete On-device").assertExists()
        rule.onNodeWithContentDescription("Delete Custom").assertExists()

        rule.onRoot().captureRoboImage("build/ui-screenshots/ttsSettings_deleteIcons.png")
    }

    @Test
    fun ttsSettings_deleteConfirmationDialog_confirmsDeletion_png() {
        val deleted = mutableListOf<String>()
        rule.setContent {
            Section(listOf(onDevice, custom), deleted)
        }
        rule.waitForIdle()

        rule.onNodeWithContentDescription("Delete Custom").performClick()
        rule.waitForIdle()

        // Confirmation dialog names the provider and what is removed.
        rule.onNodeWithText("Delete Custom?").assertExists()
        rule.onNodeWithText(
            "This removes the custom endpoint, model, voice and its API key from the app."
        ).assertExists()

        rule.onRoot().captureRoboImage("build/ui-screenshots/ttsSettings_deleteDialog.png")

        rule.onNodeWithText("Delete").performClick()
        rule.waitForIdle()

        rule.onNodeWithText("Delete Custom?").assertDoesNotExist()
        org.junit.Assert.assertEquals(listOf(ApiKeyManager.TTS_PROVIDER_CUSTOM), deleted)
    }
}
