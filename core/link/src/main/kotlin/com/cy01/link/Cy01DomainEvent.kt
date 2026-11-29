package com.cy01.link

/**
 * A decoded fact from the glasses, in a form features can match exhaustively.
 *
 * This is adapted from the protocol module's `Cy01Event`, which is
 * stringly-typed by design (it serves a diagnostic log). The adapter lives here
 * rather than in `:core:protocol` so that module can stay pure Java and
 * ignorant of the app.
 */
sealed interface Cy01DomainEvent {
    data class BatteryReport(val percent: Int, val charging: Boolean) : Cy01DomainEvent

    data class MediaCounts(
        val photos: Int,
        val videos: Int,
        val recordings: Int,
        val reportType: Int,
    ) : Cy01DomainEvent

    data object MicrophoneStarted : Cy01DomainEvent

    /**
     * The firmware ends the Opus stream on its own silence timeout with the
     * `73 0A 01` report, first captured on 6 September 2026. Before that
     * capture no stop report was known to exist, so consumers had to infer the
     * end of a burst from the stream drying up. (The live session measured it
     * arriving a millisecond after the final frame; the committed fixture is
     * an excerpt, so its own visible gap is larger.)
     */
    data object MicrophoneStopped : Cy01DomainEvent

    /**
     * A recognition photo is ready for thumbnail retrieval.
     *
     * The id was first read as the constant `0F`; three captures now show it
     * incrementing (0F, 14, 19), and the same id returns in the `0xFD`
     * fragment header, which is how a fetch is tied to this specific photo.
     * Measured on hardware, 6 September 2026.
     */
    data class RecognitionPhotoReady(val photoId: Int) : Cy01DomainEvent

    /**
     * The four version strings from the device-information query, the first
     * value cross-validated against HeyCyan's own About screen (6 September
     * 2026).
     */
    data class DeviceInfo(
        val mainFirmware: String,
        val hardware: String,
        val wifiFirmware: String,
        val wifiHardware: String,
    ) : Cy01DomainEvent

    data class VolumeReport(
        val music: Int,
        val call: Int,
        val system: Int,
        val activeMode: Int,
    ) : Cy01DomainEvent

    /**
     * The `0B xx` family. Sub-statuses `22` through `27` were observed live,
     * and their meanings remain unverified. Use the subsequent media-count
     * report as the completion signal.
     */
    data class OpaqueStatus(val code: Int) : Cy01DomainEvent

    /**
     * Anything not yet understood. Carries the raw payload deliberately: the
     * unknown events are exactly the ones worth recording, and they are how the
     * `0B` codes will eventually be identified from captured history.
     */
    data class Unknown(val command: Int, val rawPayload: ByteArray) : Cy01DomainEvent {
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is Unknown) return false
            return command == other.command && rawPayload.contentEquals(other.rawPayload)
        }

        override fun hashCode(): Int = 31 * command + rawPayload.contentHashCode()
    }
}

/** One frame of the BLE `0x59` Opus microphone stream. */
data class OpusFrame(val bytes: ByteArray, val receivedAtEpochMs: Long) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is OpusFrame) return false
        return bytes.contentEquals(other.bytes) && receivedAtEpochMs == other.receivedAtEpochMs
    }

    override fun hashCode(): Int = 31 * bytes.contentHashCode() + receivedAtEpochMs.hashCode()
}
