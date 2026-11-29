package com.cy01.link

import kotlinx.coroutines.flow.Flow

/**
 * Physical controls, modelled as what is actually observable rather than as an
 * aspirational vocabulary.
 *
 * The touch surface arrives as ordinary AVRCP media keys, and BLE does not
 * distinguish next from previous: only a generic mode transition is visible on
 * the wire. So those two are named as media keys, not as semantic gestures.
 */
sealed interface GlassesGesture {
    data object PlayPause : GlassesGesture
    data object MediaKeyNext : GlassesGesture
    data object MediaKeyPrevious : GlassesGesture
    data class VolumeChanged(val level: Int) : GlassesGesture
    data object TopButtonSinglePress : GlassesGesture
    data class TopButtonDoublePress(val photoId: Int? = null) : GlassesGesture
}

/**
 * Semantic media control intents mapped from button and touch events.
 */
sealed interface MediaControlIntent {
    data object TogglePlayPause : MediaControlIntent
    data object SkipNext : MediaControlIntent
    data object SkipPrevious : MediaControlIntent
    data class AdjustVolume(val level: Int) : MediaControlIntent
    data object TriggerVoiceCapture : MediaControlIntent
    data class TriggerPhotoCapture(val photoId: Int? = null) : MediaControlIntent
}

interface GestureRouter {
    val gestures: Flow<GlassesGesture>
    val intents: Flow<MediaControlIntent>
}
