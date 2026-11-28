package com.slothspeak.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Projection of the in-flight Piper voice download onto the settings rows
 * (Architect concern: the Piper card reads `piperVoices[i].downloading` /
 * `.progress`, so the download job has to project start, ticks and
 * finish/error/cancel itself). Pure JVM — no Android dependencies.
 */
class PiperDownloadProgressTest {

    private fun rows(vararg installed: Boolean): List<PiperVoiceUiState> =
        PiperTtsModel.voices.mapIndexed { index, voice ->
            PiperVoiceUiState(
                id = voice.id,
                language = voice.language,
                displayName = voice.displayName,
                detail = voice.detail,
                sizeMb = voice.sizeMb,
                installed = installed.getOrElse(index) { false }
            )
        }

    private fun List<PiperVoiceUiState>.voice(id: String) = first { it.id == id }

    @Test
    fun downloadStart_marksTheVoiceAsDownloadingWithZeroProgress() {
        val english = PiperTtsModel.ENGLISH_VOICE.id
        val french = PiperTtsModel.FRENCH_VOICE.id

        val projected = projectPiperDownloadProgress(
            voices = rows(),
            downloadingVoiceId = english,
            progress = 0f
        )

        assertTrue(projected.voice(english).downloading)
        assertEquals(0f, projected.voice(english).progress, 0f)
        assertFalse(projected.voice(english).installed)
        // The other row must not show a progress bar.
        assertFalse(projected.voice(french).downloading)
        assertEquals(0f, projected.voice(french).progress, 0f)
        // Idempotent: a tick re-projects the current rows.
        val ticked = projectPiperDownloadProgress(projected, english, 0.42f)
        assertTrue(ticked.voice(english).downloading)
        assertEquals(0.42f, ticked.voice(english).progress, 0.001f)
    }

    @Test
    fun progressTicks_areClampedAndOnlyAffectTheDownloadingVoice() {
        val english = PiperTtsModel.ENGLISH_VOICE.id
        val french = PiperTtsModel.FRENCH_VOICE.id
        val installedFrench = rows(false)
            .map { if (it.id == french) it.copy(installed = true) else it }

        val over = projectPiperDownloadProgress(installedFrench, english, 1.7f)
        assertEquals(1f, over.voice(english).progress, 0f)
        // An installed voice keeps a full bar while another one downloads.
        assertEquals(1f, over.voice(french).progress, 0f)
        assertFalse(over.voice(french).downloading)

        val under = projectPiperDownloadProgress(installedFrench, english, -0.5f)
        assertEquals(0f, under.voice(english).progress, 0f)
    }

    @Test
    fun finish_marksTheVoiceInstalledAndClearsTheProgressBar() {
        val english = PiperTtsModel.ENGLISH_VOICE.id

        val projected = projectPiperDownloadProgress(
            voices = projectPiperDownloadProgress(rows(), english, 0.8f),
            downloadingVoiceId = null,
            progress = 1f,
            installedVoiceId = english
        )

        val row = projected.voice(english)
        assertTrue(row.installed)
        assertFalse(row.downloading)
        assertEquals(1f, row.progress, 0f)
        assertNull(row.error)
    }

    @Test
    fun cancel_clearsTheDownloadingFlagAndProgress() {
        val english = PiperTtsModel.ENGLISH_VOICE.id

        val projected = projectPiperDownloadProgress(
            voices = projectPiperDownloadProgress(rows(), english, 0.6f),
            downloadingVoiceId = null,
            progress = 0f
        )

        val row = projected.voice(english)
        assertFalse(row.downloading)
        assertFalse(row.installed)
        assertEquals(0f, row.progress, 0f)
        assertNull(row.error)
    }

    @Test
    fun error_isShownOnTheFailedVoiceOnly_untilTheNextProjection() {
        val english = PiperTtsModel.ENGLISH_VOICE.id
        val french = PiperTtsModel.FRENCH_VOICE.id

        val failed = projectPiperDownloadProgress(
            voices = projectPiperDownloadProgress(rows(), english, 0.4f),
            downloadingVoiceId = null,
            progress = 0f,
            error = "Network unreachable",
            errorVoiceId = english
        )

        assertEquals("Network unreachable", failed.voice(english).error)
        assertFalse(failed.voice(english).downloading)
        assertNull(failed.voice(french).error)

        // A retry clears the previous error.
        val retried = projectPiperDownloadProgress(failed, english, 0f)
        assertNull(retried.voice(english).error)
        assertTrue(retried.voice(english).downloading)
    }

    @Test
    fun idlingWithoutDownload_keepsInstalledRowsAtFullProgress() {
        val english = PiperTtsModel.ENGLISH_VOICE.id
        val french = PiperTtsModel.FRENCH_VOICE.id

        val projected = projectPiperDownloadProgress(rows(true, false), null, 0f)

        assertTrue(projected.voice(english).installed)
        assertEquals(1f, projected.voice(english).progress, 0f)
        assertFalse(projected.voice(french).installed)
        assertEquals(0f, projected.voice(french).progress, 0f)
    }
}
