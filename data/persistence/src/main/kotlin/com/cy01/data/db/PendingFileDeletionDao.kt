package com.cy01.data.db

import androidx.room.*
import java.util.UUID

/** The app's deletion reconciler must revalidate every path in the ledger. */
@Dao
abstract class PendingFileDeletionDao {
    @Query("SELECT * FROM pending_file_deletions ORDER BY queuedAtEpochMs, id")
    abstract fun observeAll(): kotlinx.coroutines.flow.Flow<List<PendingFileDeletionEntity>>
    @Query("SELECT * FROM pending_file_deletions WHERE rootName = :root AND relativePath = :path")
    abstract suspend fun forPath(root: String, path: String): PendingFileDeletionEntity?
    @Query("DELETE FROM pending_file_deletions WHERE id = :id")
    abstract suspend fun finishCleanup(id: String): Int


    @Insert protected abstract suspend fun insertRow(row: PendingFileDeletionEntity)
    @Query("SELECT * FROM pending_file_deletions WHERE id = :id")
    abstract suspend fun getById(id: String): PendingFileDeletionEntity?
    @Query("SELECT * FROM pending_file_deletions WHERE state = 'PENDING' ORDER BY queuedAtEpochMs, id LIMIT :limit")
    protected abstract suspend fun pendingRows(limit: Int): List<PendingFileDeletionEntity>
    @Query("UPDATE pending_file_deletions SET attemptCount = attemptCount + 1, lastAttemptAtEpochMs = :at, lastErrorCode = :code, state = :state WHERE id = :id")
    protected abstract suspend fun updateAttempt(id: String, at: Long, code: String?, state: String): Int
    @Query("UPDATE pending_file_deletions SET state = 'PENDING', lastErrorCode = NULL WHERE id = :id AND state = 'BLOCKED'")
    abstract suspend fun retryBlocked(id: String): Int
    @Query("DELETE FROM pending_file_deletions WHERE id = :id")
    internal abstract suspend fun removeCompleted(id: String): Int

    suspend fun pending(limit: Int): List<PendingFileDeletionEntity> {
        require(limit in 1..500)
        return pendingRows(limit)
    }

    suspend fun enqueue(row: PendingFileDeletionEntity) {
        require(UUID.fromString(row.id).toString() == row.id)
        require(row.rootName.isNotBlank() && row.relativePath.isNotBlank())
        require((row.expectedSha256 == null) == (row.expectedSizeBytes == null))
        require(row.expectedSha256 == null || row.expectedSha256.matches(Regex("[0-9a-f]{64}")))
        require(row.expectedSizeBytes == null || row.expectedSizeBytes >= 0)
        require(row.state == "PENDING" && row.attemptCount == 0 && row.lastAttemptAtEpochMs == null && row.lastErrorCode == null)
        insertRow(row)
    }

    suspend fun recordAttempt(id: String, at: Long, errorCode: String?, blocked: Boolean): Int {
        require(errorCode == null || errorCode.matches(Regex("[A-Z][A-Z0-9_]{0,63}")))
        require(!blocked || errorCode != null)
        return updateAttempt(id, at, errorCode, if (blocked) "BLOCKED" else "PENDING")
    }
}
