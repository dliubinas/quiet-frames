package com.cy01.data.db

import androidx.room.*

/** Frozen exact sent payload identity and returned provenance survive removal of the source. */
@Entity(tableName = "vision_turns", foreignKeys = [
    ForeignKey(entity = MediaItemEntity::class, parentColumns = ["id"], childColumns = ["thumbnailMediaId"], onDelete = ForeignKey.SET_NULL),
], indices = [Index("thumbnailMediaId"), Index("createdAtEpochMs")])
data class VisionTurnEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val thumbnailMediaId: Long?,
    val thumbnailSourceKey: String,
    val thumbnailSha256: String,
    val thumbnailWidthPx: Int,
    val thumbnailHeightPx: Int,
    val prompt: String,
    val responseText: String,
    val requestedAtEpochMs: Long,
    val createdAtEpochMs: Long,
    @ColumnInfo(defaultValue = "'THUMBNAIL_IMAGE_AND_TEXT'") val payloadKind: String = "THUMBNAIL_IMAGE_AND_TEXT",
    val providerId: String,
    val modelId: String,
    val latencyMs: Long,
    val residency: String,
    val tokenCount: Int? = null,
)
