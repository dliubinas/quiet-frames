package com.cy01.data.db

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

@Dao
interface DeviceDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(device: DeviceEntity)

    @Query("SELECT * FROM devices WHERE id = :id")
    suspend fun getById(id: String): DeviceEntity?

    @Query("SELECT * FROM devices ORDER BY lastConnectedAtEpochMs DESC")
    fun observeAll(): Flow<List<DeviceEntity>>

    @Query("UPDATE devices SET lastConnectedAtEpochMs = :atEpochMs WHERE id = :id")
    suspend fun touchLastConnected(id: String, atEpochMs: Long)

    /** Removing a device cascades to its [SessionEntity] rows -- see that entity's KDoc for why. */
    @Query("DELETE FROM devices WHERE id = :id")
    suspend fun delete(id: String)
}
