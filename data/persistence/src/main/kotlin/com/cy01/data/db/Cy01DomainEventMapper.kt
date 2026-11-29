package com.cy01.data.db

import com.cy01.link.Cy01DomainEvent

/** Renders bytes as uppercase hex without separators, for example `"0A1B2C"`. */
internal fun ByteArray.toUpperHex(): String = joinToString(separator = "") { byte -> "%02X".format(byte) }

/**
 * Maps a decoded [Cy01DomainEvent] onto the row shape [EventEntity] persists.
 *
 * The `when` below is exhaustive with no `else` branch on purpose. If a new
 * `Cy01DomainEvent` subtype is ever added in `:core:link`, this function must
 * fail to compile until someone decides which [EventEntity] columns it fills --
 * the alternative, an `else` branch that stores only [rawHex], would silently
 * turn every future event type into an `UNKNOWN` row and quietly defeat the
 * point of having named event types at all.
 *
 * [rawHex] is taken as a parameter rather than read off the [Cy01DomainEvent]
 * itself: only [Cy01DomainEvent.Unknown] retains its raw payload, because the
 * other variants are already-decoded facts. The raw bytes this function needs
 * come from the transport layer at the point of decode (the notification
 * `ByteArray` the decoder consumed), before that byte array is discarded.
 */
fun Cy01DomainEvent.toEventRow(
    sessionId: Long,
    receivedAtEpochMs: Long,
    rawHex: String,
): EventEntity = when (this) {
    is Cy01DomainEvent.BatteryReport -> EventEntity(
        sessionId = sessionId,
        receivedAtEpochMs = receivedAtEpochMs,
        eventType = EventType.BATTERY_REPORT,
        rawHex = rawHex,
        batteryPercent = percent,
        charging = charging,
    )

    is Cy01DomainEvent.MediaCounts -> EventEntity(
        sessionId = sessionId,
        receivedAtEpochMs = receivedAtEpochMs,
        eventType = EventType.MEDIA_COUNTS,
        rawHex = rawHex,
        photos = photos,
        videos = videos,
        recordings = recordings,
        mediaReportType = reportType,
    )

    Cy01DomainEvent.MicrophoneStarted -> EventEntity(
        sessionId = sessionId,
        receivedAtEpochMs = receivedAtEpochMs,
        eventType = EventType.MICROPHONE_STARTED,
        rawHex = rawHex,
    )

    Cy01DomainEvent.MicrophoneStopped -> EventEntity(
        sessionId = sessionId,
        receivedAtEpochMs = receivedAtEpochMs,
        eventType = EventType.MICROPHONE_STOPPED,
        rawHex = rawHex,
    )

    is Cy01DomainEvent.RecognitionPhotoReady -> EventEntity(
        sessionId = sessionId,
        receivedAtEpochMs = receivedAtEpochMs,
        eventType = EventType.RECOGNITION_PHOTO_READY,
        // The photo id stays in rawHex rather than gaining a column: no query
        // needs it yet, and the byte is recoverable from every row by design
        // (see EventEntity's KDoc). If thumbnail correlation ever becomes a
        // query, that is the moment for the schema change, not this one.
        rawHex = rawHex,
    )

    is Cy01DomainEvent.DeviceInfo -> EventEntity(
        sessionId = sessionId,
        receivedAtEpochMs = receivedAtEpochMs,
        eventType = EventType.DEVICE_INFO,
        // Same reasoning as RecognitionPhotoReady: the four version strings are
        // fully recoverable from rawHex, and no query consumes them yet. The
        // decoded strings travel on the live event flow; the row keeps the
        // evidence.
        rawHex = rawHex,
    )

    is Cy01DomainEvent.VolumeReport -> EventEntity(
        sessionId = sessionId,
        receivedAtEpochMs = receivedAtEpochMs,
        eventType = EventType.VOLUME_REPORT,
        rawHex = rawHex,
        musicVolume = music,
        callVolume = call,
        systemVolume = system,
        activeAudioMode = activeMode,
    )

    is Cy01DomainEvent.OpaqueStatus -> EventEntity(
        sessionId = sessionId,
        receivedAtEpochMs = receivedAtEpochMs,
        eventType = EventType.OPAQUE_STATUS,
        rawHex = rawHex,
        opaqueStatusCode = code,
    )

    is Cy01DomainEvent.Unknown -> EventEntity(
        sessionId = sessionId,
        receivedAtEpochMs = receivedAtEpochMs,
        eventType = EventType.UNKNOWN,
        // rawPayload and rawHex are the same bytes by construction; rawHex is
        // still taken as the explicit parameter for consistency with every
        // other branch, rather than re-deriving it from rawPayload here.
        rawHex = rawHex,
        unknownCommand = command,
    )
}
