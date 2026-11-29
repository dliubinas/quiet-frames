package com.cy01.link.service

/** Process owner for the lifecycle work that the foreground service cannot own. */
interface LinkServiceOwner {
    /** Stop and await any capture before the service drops the microphone type. */
    suspend fun stopCaptureForServiceFailure(message: String)

    /** Report a terminal service failure so the app can stop its session visibly. */
    fun onLinkServiceStopped(message: String?)

    /** The requested foreground type is active and the link may be started/kept. */
    fun onLinkServiceReady(capturing: Boolean)
}
