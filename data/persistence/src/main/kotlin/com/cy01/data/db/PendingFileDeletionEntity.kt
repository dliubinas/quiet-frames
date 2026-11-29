package com.cy01.data.db

import androidx.room.*

/** Stores durable deletion intent. File verification and removal are handled by the app's deletion reconciler. */
@Entity(tableName = "pending_file_deletions", indices = [
    Index(value = ["rootName", "relativePath"], unique = true), Index(value = ["state", "queuedAtEpochMs"]),
])
data class PendingFileDeletionEntity(
    @PrimaryKey val id: String,
    val rootName: String,
    val relativePath: String,
    val expectedSha256: String? = null,
    val expectedSizeBytes: Long? = null,
    val queuedAtEpochMs: Long,
    @ColumnInfo(defaultValue = "0") val attemptCount: Int = 0,
    val lastAttemptAtEpochMs: Long? = null,
    val lastErrorCode: String? = null,
    @ColumnInfo(defaultValue = "'PENDING'") val state: String = "PENDING",
)
