package com.cy01.data.db

import androidx.room.Dao
import androidx.room.Delete
import androidx.room.Insert
import androidx.room.Query
import androidx.room.Transaction
import androidx.room.Update
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf

/**
 * Reads and writes [UtteranceEntity], keeping [UtteranceFtsEntity] in sync by
 * hand. See [UtteranceFtsEntity]'s KDoc for why this DAO -- rather than SQL
 * triggers -- is the sync mechanism: every write to `utterances` goes through
 * exactly one of [insert], [update] or [delete], each wrapped in
 * [Transaction] so the content table and its FTS shadow never observably
 * diverge, including on failure partway through.
 */
@Dao
abstract class UtteranceDao {
    @Insert
    protected abstract suspend fun insertUtteranceRow(entity: UtteranceEntity): Long

    @Insert
    protected abstract suspend fun insertFtsRow(entity: UtteranceFtsEntity)

    @Update
    protected abstract suspend fun updateUtteranceRow(entity: UtteranceEntity)

    @Query("UPDATE utterances_fts SET text = :text WHERE rowid = :id")
    protected abstract suspend fun updateFtsRow(id: Long, text: String)

    @Delete
    protected abstract suspend fun deleteUtteranceRow(entity: UtteranceEntity)

    @Query("DELETE FROM utterances_fts WHERE rowid = :id")
    protected abstract suspend fun deleteFtsRow(id: Long)

    @Transaction
    open suspend fun insert(entity: UtteranceEntity): Long {
        val id = insertUtteranceRow(entity)
        insertFtsRow(UtteranceFtsEntity(rowId = id, text = entity.text))
        return id
    }

    @Transaction
    open suspend fun update(entity: UtteranceEntity) {
        updateUtteranceRow(entity)
        updateFtsRow(entity.id, entity.text)
    }

    @Transaction
    open suspend fun delete(entity: UtteranceEntity) {
        deleteUtteranceRow(entity)
        deleteFtsRow(entity.id)
    }

    @Query("SELECT * FROM utterances WHERE id = :id")
    abstract suspend fun getById(id: Long): UtteranceEntity?

    @Query("SELECT * FROM utterances ORDER BY startedAtEpochMs DESC")
    abstract fun observeAll(): Flow<List<UtteranceEntity>>

    /**
     * Full-text search over transcripts using FTS4 `MATCH` syntax (e.g.
     * `"coffee shop"` for a phrase, `coffee*` for a prefix). This is the query
     * the FTS4 index exists to make possible from v1 -- see [UtteranceEntity]'s
     * class KDoc.
     */
    @Query(
        """
        SELECT utterances.* FROM utterances
        INNER JOIN utterances_fts ON utterances.id = utterances_fts.rowid
        WHERE utterances_fts MATCH :query
        ORDER BY utterances.startedAtEpochMs DESC
        """,
    )
    abstract fun search(query: String): Flow<List<UtteranceEntity>>

    /**
     * Sanitizes freeform user input [rawQuery] into safe FTS4 prefix tokens so users
     * can search arbitrary text without triggering SQLite syntax exceptions on special
     * characters (quotes, colons, asterisks, hyphens).
     *
     * Returns an empty flow if no searchable tokens are present.
     */
    open fun searchSanitized(rawQuery: String): Flow<List<UtteranceEntity>> {
        val sanitized = sanitizeFtsQuery(rawQuery)
        if (sanitized.isBlank()) return flowOf(emptyList())
        return search(sanitized)
    }

    /** Answers "how much of what we recorded has actually left the device" for one residency class. */
    @Query("SELECT COUNT(*) FROM utterances WHERE residency = :residency AND sentToCloud = 1")
    abstract suspend fun countSentToCloud(residency: String): Int

    companion object {
        /**
         * Sanitizes freeform user input for FTS4 MATCH queries.
         * Extracts word characters and appends '*' to each token for prefix matching.
         */
        fun sanitizeFtsQuery(query: String): String {
            val tokens = query.trim().split(Regex("[^\\p{Alnum}]+")).filter { it.isNotBlank() }
            if (tokens.isEmpty()) return ""
            return tokens.joinToString(" ") { "$it*" }
        }
    }
}
