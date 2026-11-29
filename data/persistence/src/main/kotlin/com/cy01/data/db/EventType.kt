package com.cy01.data.db

/**
 * The `eventType` discriminator stored on every [EventEntity].
 *
 * Kept as plain string constants rather than a Room `@TypeConverter`-backed enum
 * so the values are stable, greppable SQL literals independent of Kotlin enum
 * ordinal/name churn. Each constant names exactly one `Cy01DomainEvent` subtype
 * from `:core:link`; see `Cy01DomainEventMapper` for the mapping and for why
 * that mapping is an exhaustive `when` with no `else` branch.
 */
object EventType {
    const val BATTERY_REPORT = "BATTERY_REPORT"
    const val MEDIA_COUNTS = "MEDIA_COUNTS"
    const val MICROPHONE_STARTED = "MICROPHONE_STARTED"
    const val MICROPHONE_STOPPED = "MICROPHONE_STOPPED"
    const val RECOGNITION_PHOTO_READY = "RECOGNITION_PHOTO_READY"
    const val DEVICE_INFO = "DEVICE_INFO"
    const val VOLUME_REPORT = "VOLUME_REPORT"

    /**
     * The `0B xx` family (see `Cy01DomainEvent.OpaqueStatus`). Sub-statuses `22`
     * through `27` have no publicly sourced meaning, which is precisely why
     * every row of this type -- and every other type -- carries [EventEntity.rawHex]:
     * it is the only way these codes could ever be identified retroactively from
     * accumulated history instead of from a fresh capture session.
     */
    const val OPAQUE_STATUS = "OPAQUE_STATUS"

    /** Anything the decoder did not recognise at all. Also always carries [EventEntity.rawHex]. */
    const val UNKNOWN = "UNKNOWN"
}
