package com.cy01.data.db

import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey

/**
 * One BLE connection lifetime, from `Cy01ConnectionState.Ready` to disconnect.
 *
 * Every [EventEntity] and (optionally) [UtteranceEntity]/[MediaItemEntity] row
 * hangs off a session, which is what lets a later query answer "what happened
 * during the reconnect storm at 14:02" instead of only "what happened ever."
 * `deviceId` cascades on delete: removing a device (the owner disassociating
 * their glasses for good) is the one case where its whole history should go
 * with it, unlike a session simply ending.
 */
@Entity(
    tableName = "sessions",
    foreignKeys = [
        ForeignKey(
            entity = DeviceEntity::class,
            parentColumns = ["id"],
            childColumns = ["deviceId"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
    indices = [Index("deviceId")],
)
data class SessionEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val deviceId: String,
    val startedAtEpochMs: Long,
    val endedAtEpochMs: Long? = null,
    /** The `DisconnectCause` subtype's simple name from `:core:link`, or null while still connected. */
    val disconnectCause: String? = null,
    val negotiatedMtu: Int? = null,
)
