package com.slothspeak.service

import android.content.pm.ServiceInfo
import android.os.Build
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Android 14/15 foreground-service type selection (issue #24).
 *
 * The pipeline must always include `dataSync` so long LLM/tool/network requests survive
 * being backgrounded — even for text-only users who never granted `RECORD_AUDIO` — and it
 * may only include `microphone` when the permission is actually held, otherwise
 * `startForeground()` throws `SecurityException` on Android 14+.
 */
class ForegroundServiceTypesTest {

    private val dataSync = ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
    private val mediaPlayback = ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
    private val microphone = ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE

    // ---- pipeline --------------------------------------------------------------

    @Test
    fun `pipeline with mic includes dataSync mediaPlayback and microphone`() {
        val type = ForegroundServiceTypes.forPipeline(
            sdkInt = Build.VERSION_CODES.VANILLA_ICE_CREAM,
            micGranted = true
        )
        assertEquals(dataSync or mediaPlayback or microphone, type)
    }

    @Test
    fun `pipeline without mic keeps dataSync and mediaPlayback only`() {
        val type = ForegroundServiceTypes.forPipeline(
            sdkInt = Build.VERSION_CODES.VANILLA_ICE_CREAM,
            micGranted = false
        )
        assertEquals(dataSync or mediaPlayback, type)
        assertEquals(0, type and microphone)
    }

    @Test
    fun `pipeline always carries dataSync on API 29 and above`() {
        for (sdk in Build.VERSION_CODES.Q..Build.VERSION_CODES.VANILLA_ICE_CREAM) {
            for (mic in listOf(true, false)) {
                val type = ForegroundServiceTypes.forPipeline(sdk, mic)
                assertEquals(
                    "dataSync missing for sdk=$sdk micGranted=$mic",
                    dataSync,
                    type and dataSync
                )
                // microphone type only exists from API 30 and needs the permission
                if (sdk < Build.VERSION_CODES.R || !mic) {
                    assertEquals(0, type and microphone)
                } else {
                    assertEquals(microphone, type and microphone)
                }
            }
        }
    }

    @Test
    fun `pipeline on pre-Q returns no type`() {
        assertEquals(0, ForegroundServiceTypes.forPipeline(Build.VERSION_CODES.P, true))
        assertEquals(0, ForegroundServiceTypes.forPipeline(Build.VERSION_CODES.O, true))
    }

    // ---- wake word -------------------------------------------------------------

    @Test
    fun `wake word with mic uses microphone and mediaPlayback`() {
        assertEquals(
            mediaPlayback or microphone,
            ForegroundServiceTypes.forWakeWord(Build.VERSION_CODES.VANILLA_ICE_CREAM, true)
        )
    }

    @Test
    fun `wake word without mic returns no type`() {
        assertEquals(
            0,
            ForegroundServiceTypes.forWakeWord(Build.VERSION_CODES.VANILLA_ICE_CREAM, false)
        )
    }

    @Test
    fun `wake word below API 30 returns no type`() {
        assertEquals(0, ForegroundServiceTypes.forWakeWord(Build.VERSION_CODES.Q, true))
        assertEquals(0, ForegroundServiceTypes.forWakeWord(Build.VERSION_CODES.P, true))
    }

    @Test
    fun `wake word never requests dataSync`() {
        val type = ForegroundServiceTypes.forWakeWord(Build.VERSION_CODES.VANILLA_ICE_CREAM, true)
        assertEquals(0, type and dataSync)
        assertTrue(type != 0)
    }
}
