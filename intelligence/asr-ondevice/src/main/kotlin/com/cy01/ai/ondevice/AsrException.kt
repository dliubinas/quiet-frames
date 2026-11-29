package com.cy01.ai.ondevice

import java.io.File

/**
 * Everything that can go wrong loading or running the on-device Vosk recogniser.
 *
 * These are thrown from inside the [kotlinx.coroutines.flow.Flow] returned by
 * [VoskSpeechRecognizer.transcribe], at the point the flow is collected — never
 * from the constructor, and never as an unchecked native crash. A missing model
 * is an ordinary, expected condition (the app hasn't downloaded one yet, or the
 * user cleared app storage) and callers are expected to catch this and show a
 * "download a model" prompt rather than crash.
 */
sealed class AsrException(message: String, cause: Throwable? = null) : Exception(message, cause) {

    /**
     * No Vosk model directory was found at the configured path.
     *
     * This is the expected steady state before the user has installed a model —
     * see the public README's speech model instructions. It is deliberately not
     * bundled in the APK or the repository: Vosk models run from tens to
     * hundreds of megabytes, and the smallest usable English model alone would
     * roughly double this app's install size.
     */
    class ModelNotFound(val modelDir: File) : AsrException(
        "No Vosk model found at ${modelDir.absolutePath}. A model directory must " +
            "be downloaded and unpacked there before speech recognition can run."
    )

    /** The directory exists but Vosk could not load it — most likely corrupt or an incompatible layout. */
    class ModelLoadFailed(val modelDir: File, cause: Throwable) : AsrException(
        "Vosk failed to load the model at ${modelDir.absolutePath}: ${cause.message}",
        cause,
    )

    /** The model loaded, but Vosk refused to open a recognition session against it. */
    class RecognizerCreationFailed(cause: Throwable) : AsrException(
        "Vosk failed to start a recognition session: ${cause.message}",
        cause,
    )

    /** [VoskSpeechRecognizer.close] was already called; this instance is no longer usable. */
    class RecognizerClosed : AsrException(
        "This SpeechRecognizer has been closed; construct a new one."
    )
}
