package com.slothspeak.service

import android.content.pm.ServiceInfo
import android.os.Build

/**
 * Foreground service type selection for [SlothSpeakService] (targetSdk 35).
 *
 * Android 14+ ties every FGS type to a permission and to a "prerequisite" check at
 * `startForeground()` time:
 * - `dataSync` needs `FOREGROUND_SERVICE_DATA_SYNC` only — no runtime permission — and is
 *   what keeps long LLM/tool/network work alive while the app is in the background;
 * - `mediaPlayback` needs `FOREGROUND_SERVICE_MEDIA_PLAYBACK` (playback of the answer);
 * - `microphone` additionally needs `RECORD_AUDIO` granted *at that moment*, which
 *   text-only users may never have given. It must never be requested blindly or
 *   `startForeground()` throws `SecurityException`.
 *
 * Pure so the selection is testable without a live service (`ForegroundServiceTypesTest`).
 */
internal object ForegroundServiceTypes {

    /**
     * Type used while a prompt is processed and (optionally) spoken: always `dataSync`,
     * plus `mediaPlayback`, plus `microphone` only when the mic is actually available.
     * Returns 0 below API 29, where `startForeground(id, notification)` has no type.
     */
    fun forPipeline(sdkInt: Int, micGranted: Boolean): Int {
        if (sdkInt < Build.VERSION_CODES.Q) return 0
        var type = ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC or
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
        if (sdkInt >= Build.VERSION_CODES.R && micGranted) {
            type = type or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
        }
        return type
    }

    /**
     * Type used while the wake word detector keeps the microphone open. Requires the
     * `microphone` type (API 30+) and a granted `RECORD_AUDIO`; returns 0 when the
     * detector may not run as a foreground service.
     */
    fun forWakeWord(sdkInt: Int, micGranted: Boolean): Int {
        if (sdkInt < Build.VERSION_CODES.R || !micGranted) return 0
        return ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK or
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
    }
}
