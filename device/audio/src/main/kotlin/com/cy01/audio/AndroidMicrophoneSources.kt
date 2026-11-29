package com.cy01.audio

import android.content.Context
import android.media.AudioManager
import com.cy01.link.MicrophoneSource
import com.cy01.model.CaptureOrigin

/** Production microphone-source factories. AudioManager remains device-layer code. */
object AndroidMicrophoneSources {
    /** Creates the owner-initiated SCO path; no route or recorder is opened yet. */
    fun sco(
        context: Context,
        origin: CaptureOrigin = CaptureOrigin.USER_INITIATED,
        selectedGlassesAddress: () -> String?,
        readiness: ObservedAudioRouteReadiness? = null,
    ): MicrophoneSource {
        val audioManager = context.applicationContext
            .getSystemService(AudioManager::class.java)
            ?: throw IllegalStateException("AudioManager is unavailable on this device")
        val gateway = AndroidSystemAudioGateway(audioManager, context)
        return ScoMicrophoneSource(
            origin = origin,
            routeArbiter = AndroidAudioRouteArbiter(gateway, selectedGlassesAddress = selectedGlassesAddress),
            focusGateway = AndroidAudioFocusGateway(audioManager),
            recorderFactory = MicRecorderFactory { AndroidMicRecorder() },
            readiness = readiness,
        )
    }
}
