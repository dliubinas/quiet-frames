package com.cy01.audio

import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager

/**
 * Requests exclusive audio focus for the duration of a voice-communication
 * capture.
 *
 * The device-verified probe this class replaces never did this — it opened
 * SCO and started `AudioRecord` without touching focus at all. That is a real
 * gap: without a focus request, this app's mic capture can silently overlap
 * with (or be overlapped by) another app's playback or its own call/media
 * handling, with no arbitration from the platform. [ScoMicrophoneSource] closes
 * that gap by holding focus for exactly as long as it holds the SCO route.
 */
interface AudioFocusGateway {
    /** Requests focus for voice communication; returns whether it was granted. */
    fun requestVoiceCommunicationFocus(): Boolean

    /** Idempotent: safe to call even if no focus is currently held. */
    fun abandonFocus()
}

class AndroidAudioFocusGateway(private val audioManager: AudioManager) : AudioFocusGateway {

    private var activeRequest: AudioFocusRequest? = null

    override fun requestVoiceCommunicationFocus(): Boolean {
        val attributes = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()
        // TRANSIENT_EXCLUSIVE: this is a short-lived capture (press-to-talk or an
        // ambient-listening window), not a standing claim on the device's audio,
        // and EXCLUSIVE is what actually silences other playback rather than
        // just ducking it -- appropriate for something feeding speech recognition.
        val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE)
            .setAudioAttributes(attributes)
            .build()
        val granted = audioManager.requestAudioFocus(request) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        activeRequest = if (granted) request else null
        return granted
    }

    override fun abandonFocus() {
        activeRequest?.let { audioManager.abandonAudioFocusRequest(it) }
        activeRequest = null
    }
}
