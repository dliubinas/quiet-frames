package com.cy01.data.db

import androidx.room.*

/** Immutable complete revision; rawText is always the original ASR, including on revert. */
@Entity(tableName = "utterance_corrections", foreignKeys = [
    ForeignKey(entity = UtteranceEntity::class, parentColumns = ["id"], childColumns = ["utteranceId"], onDelete = ForeignKey.CASCADE),
], indices = [Index(value = ["utteranceId", "revision"], unique = true)])
data class UtteranceCorrectionEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val utteranceId: Long,
    val revision: Int,
    val rawText: String,
    val correctedText: String,
    val createdAtEpochMs: Long,
    @ColumnInfo(defaultValue = "'OWNER'") val authorKind: String = "OWNER",
)
