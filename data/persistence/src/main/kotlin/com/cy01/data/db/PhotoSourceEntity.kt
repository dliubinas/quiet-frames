package com.cy01.data.db

import androidx.room.*

/** Local UUID, never a globally unique protocol photo ID. */
@Entity(tableName = "photo_sources", foreignKeys = [
    ForeignKey(entity = SessionEntity::class, parentColumns = ["id"], childColumns = ["sessionId"], onDelete = ForeignKey.SET_NULL),
], indices = [Index("sessionId")])
data class PhotoSourceEntity(
    @PrimaryKey val id: String,
    val sessionId: Long? = null,
    val protocolPhotoId: Int? = null,
    val observedAtEpochMs: Long,
    val capturedAtEpochMs: Long? = null,
)
