package com.cy01.audio

/**
 * Everything that can go wrong opening the SCO microphone, beyond the route
 * itself (see [AudioRouteException]).
 *
 * Thrown from inside the [kotlinx.coroutines.flow.Flow] returned by
 * [ScoMicrophoneSource.open], never as an unchecked platform crash.
 */
sealed class ScoMicrophoneException(message: String) : Exception(message) {

    /** [AudioFocusGateway] denied the request — another app holds exclusive focus. */
    object AudioFocusDenied : ScoMicrophoneException(
        "Audio focus for voice communication was denied; another app is holding exclusive focus.",
    )

    /** `AudioRecord` never reached `STATE_INITIALIZED` for the SCO microphone. */
    object RecorderFailedToInitialize : ScoMicrophoneException(
        "The microphone recorder failed to initialise on the SCO route.",
    )

    object InputRouteUnverified : ScoMicrophoneException(
        "Could not verify Bluetooth SCO microphone input. Capture stopped.",
    )

    class InputRouteChanged(val expectedRoute: String, val observedRoute: String) : ScoMicrophoneException(
        "The microphone input changed. Capture stopped; check the glasses connection before restarting.",
    )

    class RecorderReadFailed(val code: Int) : ScoMicrophoneException(
        "The SCO microphone recorder returned an error code ($code).",
    )
}
