package com.cy01.data.db

import androidx.room.Database
import androidx.room.RoomDatabase

/** Frozen v2 target: the v1→v2 regression must not silently become a v1→v3 test. */
@Database(entities = [DeviceEntity::class, SessionEntity::class, EventEntity::class,
    UtteranceEntity::class, UtteranceFtsEntity::class, V2AssistantTurnEntity::class,
    V2MediaItemEntity::class], version = 2, exportSchema = false)
abstract class V2TestDatabase : RoomDatabase() {
    abstract fun utteranceDao(): UtteranceDao
}
