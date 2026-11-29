package com.cy01.link

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.flow.merge

/**
 * Default implementation of [GestureRouter] mapping hardware BLE reports and touch/AVRCP events
 * into semantic media control intents.
 *
 * Mappings:
 * - Top button single press (BLE `MicrophoneStarted`) -> [GlassesGesture.TopButtonSinglePress] -> [MediaControlIntent.TriggerVoiceCapture]
 * - Top button double press (BLE `RecognitionPhotoReady`) -> [GlassesGesture.TopButtonDoublePress] -> [MediaControlIntent.TriggerPhotoCapture]
 * - Touch surface / AVRCP Play/Pause -> [GlassesGesture.PlayPause] -> [MediaControlIntent.TogglePlayPause]
 * - Touch surface / AVRCP Next -> [GlassesGesture.MediaKeyNext] -> [MediaControlIntent.SkipNext]
 * - Touch surface / AVRCP Previous -> [GlassesGesture.MediaKeyPrevious] -> [MediaControlIntent.SkipPrevious]
 */
class DefaultGestureRouter(
    bleEvents: Flow<Cy01DomainEvent> = emptyFlow(),
    touchEvents: Flow<GlassesGesture> = emptyFlow(),
) : GestureRouter {

    private val manualGestures = MutableSharedFlow<GlassesGesture>(
        replay = 0,
        extraBufferCapacity = 64,
    )

    override val gestures: Flow<GlassesGesture> = merge(
        bleEvents.mapNotNull { it.toGlassesGesture() },
        touchEvents,
        manualGestures.asSharedFlow(),
    )

    override val intents: Flow<MediaControlIntent> = gestures.map { it.toMediaControlIntent() }

    fun routeGesture(gesture: GlassesGesture) {
        manualGestures.tryEmit(gesture)
    }

    /**
     * Translates standard Android media keycodes into physical gestures.
     * Uses numeric keycode constants so `:core:link` remains a pure JVM module.
     */
    fun routeMediaKey(keyCode: Int): Boolean {
        val gesture = when (keyCode) {
            KEYCODE_MEDIA_PLAY_PAUSE,
            KEYCODE_HEADSETHOOK,
            KEYCODE_MEDIA_PLAY,
            KEYCODE_MEDIA_PAUSE -> GlassesGesture.PlayPause
            KEYCODE_MEDIA_NEXT -> GlassesGesture.MediaKeyNext
            KEYCODE_MEDIA_PREVIOUS -> GlassesGesture.MediaKeyPrevious
            else -> return false
        }
        manualGestures.tryEmit(gesture)
        return true
    }

    companion object {
        const val KEYCODE_HEADSETHOOK = 79
        const val KEYCODE_MEDIA_PLAY_PAUSE = 85
        const val KEYCODE_MEDIA_NEXT = 87
        const val KEYCODE_MEDIA_PREVIOUS = 88
        const val KEYCODE_MEDIA_PLAY = 126
        const val KEYCODE_MEDIA_PAUSE = 127

        fun Cy01DomainEvent.toGlassesGesture(): GlassesGesture? = when (this) {
            is Cy01DomainEvent.MicrophoneStarted -> GlassesGesture.TopButtonSinglePress
            is Cy01DomainEvent.RecognitionPhotoReady -> GlassesGesture.TopButtonDoublePress(this.photoId)
            else -> null
        }

        fun GlassesGesture.toMediaControlIntent(): MediaControlIntent = when (this) {
            GlassesGesture.PlayPause -> MediaControlIntent.TogglePlayPause
            GlassesGesture.MediaKeyNext -> MediaControlIntent.SkipNext
            GlassesGesture.MediaKeyPrevious -> MediaControlIntent.SkipPrevious
            is GlassesGesture.VolumeChanged -> MediaControlIntent.AdjustVolume(level)
            GlassesGesture.TopButtonSinglePress -> MediaControlIntent.TriggerVoiceCapture
            is GlassesGesture.TopButtonDoublePress -> MediaControlIntent.TriggerPhotoCapture(photoId)
        }
    }
}
