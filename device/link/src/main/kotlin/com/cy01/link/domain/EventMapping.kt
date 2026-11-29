package com.cy01.link.domain

import com.cy01.link.Cy01DomainEvent
import com.cy01.protocol.Cy01Event
import com.cy01.protocol.Cy01Frame

/**
 * Adapts the protocol module's [Cy01Event] into [Cy01DomainEvent].
 *
 * This lives here rather than in `:core:protocol` on purpose. [Cy01Event] is
 * shaped for a diagnostic log — a kind, a human-readable summary and a
 * `Map<String, Integer>` — which is right for printing and wrong for features,
 * where `values["percent"]` is stringly-typed and unexhaustive. Keeping the
 * adapter on this side lets the protocol module stay pure Java and ignorant of
 * the app, while features get a sealed hierarchy they can match exhaustively.
 */
object EventMapping {

    /**
     * @param frame the decoded frame, needed because an unrecognised event has to
     *   keep its raw payload: unknown events are exactly the ones worth recording,
     *   and they are how the still-unidentified `0B` status codes will eventually
     *   be pinned down from captured history.
     */
    fun toDomainEvent(event: Cy01Event, frame: Cy01Frame): Cy01DomainEvent = when (event.kind()) {
        Cy01Event.Kind.MICROPHONE_STARTED -> Cy01DomainEvent.MicrophoneStarted

        Cy01Event.Kind.MICROPHONE_STOPPED -> Cy01DomainEvent.MicrophoneStopped

        Cy01Event.Kind.RECOGNITION_PHOTO_READY -> Cy01DomainEvent.RecognitionPhotoReady(
            photoId = event.intValue("photoId"),
        )

        Cy01Event.Kind.DEVICE_INFO -> Cy01DomainEvent.DeviceInfo(
            mainFirmware = event.textValue("mainFirmware"),
            hardware = event.textValue("hardware"),
            wifiFirmware = event.textValue("wifiFirmware"),
            wifiHardware = event.textValue("wifiHardware"),
        )

        // Battery, media counts and volume arrive in two framings — the
        // unsolicited `0x73` report and the response to their own query — and
        // decode to the same event, so both framings land here. Measured on
        // hardware, 6 September 2026.
        Cy01Event.Kind.BATTERY -> Cy01DomainEvent.BatteryReport(
            percent = event.intValue("percent"),
            charging = event.intValue("charging") == 1,
        )

        Cy01Event.Kind.MEDIA_COUNTS -> Cy01DomainEvent.MediaCounts(
            photos = event.intValue("photos"),
            videos = event.intValue("videos"),
            recordings = event.intValue("recordings"),
            reportType = event.intValue("reportType"),
        )

        Cy01Event.Kind.VOLUME -> Cy01DomainEvent.VolumeReport(
            music = event.intValue("music"),
            call = event.intValue("call"),
            system = event.intValue("system"),
            activeMode = event.intValue("activeMode"),
        )

        // Deliberately left opaque. Sub-statuses 0x22 through 0x27 have been
        // observed on the device but no inspected source assigns them meanings,
        // so naming them here would be inventing protocol. The subsequent
        // media-count report is the authoritative completion signal instead.
        Cy01Event.Kind.DEVICE_STATUS -> Cy01DomainEvent.OpaqueStatus(event.intValue("code"))

        // Opus frames do not travel on the event flow at all — they have their own
        // channel, because at the ~50 frames a second measured on hardware they
        // would overrun a shared buffer within seconds and silently drop a button
        // press.
        Cy01Event.Kind.OPUS_AUDIO,
        Cy01Event.Kind.UNKNOWN,
        null,
        -> Cy01DomainEvent.Unknown(frame.command(), frame.payload())
    }

    private fun Cy01Event.intValue(key: String): Int = values()[key] ?: 0

    private fun Cy01Event.textValue(key: String): String = text()[key] ?: ""
}
