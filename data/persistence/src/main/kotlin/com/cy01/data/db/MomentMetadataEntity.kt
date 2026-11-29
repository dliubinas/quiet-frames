package com.cy01.data.db

import androidx.room.*

/** One independently curated source. Semantic key/cardinality guards live in its DAO. */
@Entity(tableName = "moment_metadata", foreignKeys = [
    ForeignKey(entity = UtteranceEntity::class, parentColumns = ["id"], childColumns = ["utteranceId"], onDelete = ForeignKey.CASCADE),
    ForeignKey(entity = AssistantTurnEntity::class, parentColumns = ["id"], childColumns = ["turnId"], onDelete = ForeignKey.CASCADE),
    ForeignKey(entity = MediaItemEntity::class, parentColumns = ["id"], childColumns = ["mediaId"], onDelete = ForeignKey.CASCADE),
    ForeignKey(entity = VisionTurnEntity::class, parentColumns = ["id"], childColumns = ["visionId"], onDelete = ForeignKey.CASCADE),
], indices = [Index(value = ["utteranceId"], unique = true), Index(value = ["turnId"], unique = true),
    Index(value = ["mediaId"], unique = true), Index(value = ["visionId"], unique = true), Index(value = ["pinned", "updatedAtEpochMs"])])
data class MomentMetadataEntity(
    @PrimaryKey val sourceKey: String,
    val utteranceId: Long? = null,
    val turnId: Long? = null,
    val mediaId: Long? = null,
    val visionId: Long? = null,
    val title: String? = null,
    @ColumnInfo(defaultValue = "0") val pinned: Boolean = false,
    val createdAtEpochMs: Long,
    val updatedAtEpochMs: Long,
)
