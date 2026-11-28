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
import com.slothspeak.data.PiperLanguage
import com.slothspeak.data.PiperTtsLanguage
import com.slothspeak.data.PiperTtsModel
import com.slothspeak.data.PiperVoiceUiState
import com.slothspeak.data.TtsProviderUiState
import com.slothspeak.ui.screens.TtsSettingsSection
import com.slothspeak.ui.theme.SlothSpeakTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Screenshot + interaction coverage for the on-device Piper provider card in
 * Settings → Text-to-Speech (issue #17): per-voice download/installed/delete
 * states and the voice language selector.
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34], qualifiers = "w411dp-h1600dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class PiperTtsSettingsScreenshotTest {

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

    private val piperActive = TtsProviderUiState(
        id = ApiKeyManager.TTS_PROVIDER_PIPER,
        displayName = "On-device (Piper)",
        description = "Piper VITS · English + French · free & offline",
        model = "English (Lessac)",
        voice = "",
        baseUrl = null,
        configured = true,
        active = true,
        onDevice = true,
        hasKey = false,
        status = "Downloaded · English (Lessac) · Auto · no network needed"
    )

    private val frenchInstalled = PiperVoiceUiState(
        id = PiperTtsModel.FRENCH_VOICE.id,
        language = PiperLanguage.FR,
        displayName = PiperTtsModel.FRENCH_VOICE.displayName,
        detail = PiperTtsModel.FRENCH_VOICE.detail,
        sizeMb = PiperTtsModel.FRENCH_VOICE.sizeMb,
        installed = true
    )

    private val englishNotDownloaded = PiperVoiceUiState(
        id = PiperTtsModel.ENGLISH_VOICE.id,
        language = PiperLanguage.EN,
        displayName = PiperTtsModel.ENGLISH_VOICE.displayName,
        detail = PiperTtsModel.ENGLISH_VOICE.detail,
        sizeMb = PiperTtsModel.ENGLISH_VOICE.sizeMb,
        installed = false
    )

    @Composable
    private fun Section(
        voices: List<PiperVoiceUiState>,
        language: String,
        downloaded: MutableList<String> = mutableListOf(),
        deleted: MutableList<String> = mutableListOf(),
        languages: MutableList<String> = mutableListOf()
    ) {
        SlothSpeakTheme {
            Surface(modifier = Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier
                        .padding(16.dp)
                        .verticalScroll(rememberScrollState())
                ) {
                    TtsSettingsSection(
                        providers = listOf(piperActive),
                        onSetProvider = {},
                        onSetModel = {},
                        onSetVoice = {},
                        onSetBaseUrl = {},
                        onSaveCustomKey = {},
                        onDeleteCustomKey = {},
                        onDeleteProvider = {},
                        piperVoices = voices,
                        piperLanguage = language,
                        onSetPiperLanguage = { languages.add(it) },
                        onDownloadPiperVoice = { downloaded.add(it) },
                        onCancelPiperDownload = {},
                        onDeletePiperVoice = { deleted.add(it) }
                    )
                }
            }
        }
    }

    @Test
    fun piperActiveProvider_showsVoiceStates_png() {
        rule.setContent {
            Section(
                voices = listOf(englishNotDownloaded, frenchInstalled),
                language = PiperTtsLanguage.AUTO
            )
        }
        rule.waitForIdle()

        rule.onNodeWithText("Text-to-Speech").assertExists()
        rule.onNodeWithText("On-device (Piper)").assertExists()
        rule.onNodeWithText("Piper · English + French voices").assertExists()
        rule.onNodeWithContentDescription("Delete On-device (Piper)").assertExists()

        rule.onRoot().captureRoboImage("build/ui-screenshots/piperTts_activeProvider.png")
    }

    @Test
    fun piperDialog_showsDownloadAndDeleteControls_png() {
        val downloaded = mutableListOf<String>()
        val deleted = mutableListOf<String>()
        val languages = mutableListOf<String>()

        rule.setContent {
            Section(
                voices = listOf(englishNotDownloaded, frenchInstalled),
                language = PiperTtsLanguage.AUTO,
                downloaded = downloaded,
                deleted = deleted,
                languages = languages
            )
        }
        rule.waitForIdle()

        rule.onNodeWithContentDescription("Edit On-device (Piper)").performClick()
        rule.waitForIdle()

        rule.onNodeWithText("Voice language").assertExists()
        rule.onNodeWithText("English (Lessac)").assertExists()
        rule.onNodeWithText("French (SIWIS)").assertExists()
        rule.onNodeWithText("Downloaded · ready offline").assertExists()
        rule.onNodeWithText(
            "Download (${PiperTtsModel.ENGLISH_VOICE.sizeMb} MB)"
        ).assertExists()

        rule.onRoot().captureRoboImage("build/ui-screenshots/piperTts_dialog.png")

        rule.onNodeWithText("Download (${PiperTtsModel.ENGLISH_VOICE.sizeMb} MB)").performClick()
        rule.waitForIdle()
        assertEquals(listOf(PiperTtsModel.ENGLISH_VOICE.id), downloaded)

        rule.onNodeWithText("Français").performClick()
        rule.waitForIdle()
        assertEquals(listOf(PiperTtsLanguage.FRENCH), languages)

        rule.onNodeWithText("Delete voice").performClick()
        rule.waitForIdle()
        assertEquals(listOf(PiperTtsModel.FRENCH_VOICE.id), deleted)
    }
}
