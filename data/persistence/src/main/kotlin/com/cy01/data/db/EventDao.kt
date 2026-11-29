package com.cy01.data.db

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

@Dao
interface EventDao {
    @Insert
    suspend fun insert(event: EventEntity): Long

    @Query("SELECT * FROM events WHERE sessionId = :sessionId ORDER BY receivedAtEpochMs ASC")
    fun observeForSession(sessionId: Long): Flow<List<EventEntity>>

    @Query("SELECT * FROM events WHERE eventType = :eventType ORDER BY receivedAtEpochMs DESC")
    fun observeByType(eventType: String): Flow<List<EventEntity>>

    /**
     * Rows the decoder could not name -- `OPAQUE_STATUS` and `UNKNOWN` (see
     * [EventType]). These are exactly the rows worth re-decoding from
     * [EventEntity.rawHex] once one of those codes is eventually identified.
     */
    @Query(
        "SELECT * FROM events WHERE eventType IN ('OPAQUE_STATUS', 'UNKNOWN') ORDER BY receivedAtEpochMs DESC",
    )
    fun observeUndecoded(): Flow<List<EventEntity>>
}
