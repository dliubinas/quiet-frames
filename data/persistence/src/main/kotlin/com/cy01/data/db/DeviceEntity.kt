package com.cy01.data.db

import androidx.room.Entity
import androidx.room.PrimaryKey

/**
 * A physical pair of glasses this app has ever bonded to.
 *
 * The primary key is the BLE MAC address (or, once B3 lands, the
 * CompanionDeviceManager association tag -- whichever is stable across
 * reconnects for this hardware). This is deliberately a ledger of every device
 * ever seen, not a single "the current glasses" pointer: if the owner replaces
 * their unit, old [SessionEntity], [EventEntity] and [UtteranceEntity] rows must
 * stay attributable to the hardware that actually produced them rather than
 * silently being reparented to whatever is paired today. "Which device is
 * currently associated" is a separate, single-valued fact and lives in
 * `:data:settings` (`AssociatedDeviceRecord`) instead, because that is a
 * setting, not history.
 */
@Entity(tableName = "devices")
data class DeviceEntity(
    @PrimaryKey val id: String,
    val displayName: String?,
    val firstSeenAtEpochMs: Long,
    val lastConnectedAtEpochMs: Long?,
)
