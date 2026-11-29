package com.cy01.link

import com.cy01.model.ImageRef
import kotlinx.coroutines.flow.Flow

sealed interface CaptureEvent {
    data object PhotoTaken : CaptureEvent
    data object VideoStarted : CaptureEvent
    data object VideoStopped : CaptureEvent
    data object AudioRecordingStarted : CaptureEvent
    data object AudioRecordingStopped : CaptureEvent
    data object RecognitionPhotoReady : CaptureEvent
}

/**
 * Capture on the glasses, plus the BLE thumbnail fast lane.
 *
 * [requestThumbnail] is the 0xFD path, which returns a JPEG over BLE without
 * entering Wi-Fi transfer mode. Its resolution is still unmeasured, and that one
 * number decides whether a visual assistant can live on this fast lane or has to
 * fall back to the much slower Wi-Fi import.
 */
interface CaptureController {
    val captureEvents: Flow<CaptureEvent>

    suspend fun requestThumbnail(): Result<ImageRef>

    suspend fun triggerPhoto(): Result<Unit>
}
