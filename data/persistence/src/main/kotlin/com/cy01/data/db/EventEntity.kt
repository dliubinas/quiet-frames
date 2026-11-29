package com.cy01.data.db

import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey

/**
 * A decoded `Cy01DomainEvent` from `:core:link`, persisted for history and replay.
 *
 * Store the original hex for every event in [rawHex]. Unknown and opaque reports can
 * be re-decoded if a later capture establishes their meaning.
 *
 * The decoded columns below are a deliberately wide, mostly-null union rather
 * than one row shape per event type: a single `events` table is what makes
 * "everything that happened in this session, in order" a plain `ORDER BY`
 * query instead of a `UNION` across six tables. See [EventType] for the
 * discriminator values and `Cy01DomainEventMapper` for how a `Cy01DomainEvent`
 * becomes one of these rows.
 */
@Entity(
    tableName = "events",
    foreignKeys = [
        ForeignKey(
            entity = SessionEntity::class,
            parentColumns = ["id"],
            childColumns = ["sessionId"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
    indices = [Index("sessionId"), Index("eventType")],
)
data class EventEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val sessionId: Long,
    val receivedAtEpochMs: Long,
    /** One of the [EventType] constants. */
    val eventType: String,
    /** The undecoded notification payload, hex-encoded. Always present -- see class KDoc. */
    val rawHex: String,
    // -- BatteryReport --
    val batteryPercent: Int? = null,
    val charging: Boolean? = null,
    // -- MediaCounts --
    val photos: Int? = null,
    val videos: Int? = null,
    val recordings: Int? = null,
    val mediaReportType: Int? = null,
    // -- VolumeReport --
    val musicVolume: Int? = null,
    val callVolume: Int? = null,
    val systemVolume: Int? = null,
    val activeAudioMode: Int? = null,
    // -- OpaqueStatus --
    val opaqueStatusCode: Int? = null,
    // -- Unknown --
    val unknownCommand: Int? = null,
)
