package com.cy01.data.db

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.Query
import androidx.room.Update
import kotlinx.coroutines.flow.Flow

@Dao
interface SessionDao {
    @Insert
    suspend fun insert(session: SessionEntity): Long

    @Update
    suspend fun update(session: SessionEntity)

    @Query("SELECT * FROM sessions WHERE id = :id")
    suspend fun getById(id: Long): SessionEntity?

    @Query("SELECT * FROM sessions WHERE deviceId = :deviceId ORDER BY startedAtEpochMs DESC")
    fun observeForDevice(deviceId: String): Flow<List<SessionEntity>>

    @Query("UPDATE sessions SET endedAtEpochMs = :endedAtEpochMs, disconnectCause = :cause WHERE id = :id")
    suspend fun markEnded(id: Long, endedAtEpochMs: Long, cause: String?)
}
