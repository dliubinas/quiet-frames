package com.cy01.data.db

import androidx.room.*

/** Append-only API. Only explicit raw-source deletion cascades these snapshots away. */
@Dao
abstract class UtteranceCorrectionDao {
    @Query("SELECT c.* FROM utterance_corrections c WHERE c.revision = (SELECT MAX(revision) FROM utterance_corrections WHERE utteranceId = c.utteranceId)")
    abstract fun observeLatest(): kotlinx.coroutines.flow.Flow<List<UtteranceCorrectionEntity>>
    @Query("SELECT DISTINCT utteranceId FROM utterance_corrections WHERE correctedText LIKE :pattern ESCAPE '!' LIMIT :limit")
    abstract fun searchSources(pattern: String, limit: Int): kotlinx.coroutines.flow.Flow<List<Long>>


    @Insert protected abstract suspend fun insertRow(row: UtteranceCorrectionEntity): Long
    @Query("SELECT text FROM utterances WHERE id = :utteranceId")
    protected abstract suspend fun rawText(utteranceId: Long): String?
    @Query("SELECT COALESCE(MAX(revision), 0) FROM utterance_corrections WHERE utteranceId = :utteranceId")
    protected abstract suspend fun lastRevision(utteranceId: Long): Int
    @Query("SELECT * FROM utterance_corrections WHERE utteranceId = :utteranceId ORDER BY revision DESC LIMIT :limit")
    protected abstract suspend fun historyRows(utteranceId: Long, limit: Int): List<UtteranceCorrectionEntity>
    @Query("SELECT * FROM utterance_corrections WHERE id = :id")
    abstract suspend fun getById(id: Long): UtteranceCorrectionEntity?

    suspend fun history(utteranceId: Long, limit: Int): List<UtteranceCorrectionEntity> {
        require(limit in 1..500)
        return historyRows(utteranceId, limit)
    }

    @Transaction
    open suspend fun append(utteranceId: Long, correctedText: String, at: Long): Long {
        val raw = requireNotNull(rawText(utteranceId)) { "Correction source missing" }
        val last = lastRevision(utteranceId)
        require(last < Int.MAX_VALUE) { "Correction revision exhausted" }
        return insertRow(UtteranceCorrectionEntity(utteranceId = utteranceId, revision = last + 1,
            rawText = raw, correctedText = correctedText, createdAtEpochMs = at))
    }
}
