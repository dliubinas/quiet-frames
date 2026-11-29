package com.cy01.data.db

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.Query
import androidx.room.Transaction
import kotlinx.coroutines.flow.Flow

@Dao
abstract class AssistantTurnDao {
    @Query("SELECT * FROM assistant_turns WHERE id = :id")
    abstract suspend fun getById(id: Long): AssistantTurnEntity?
    @Query("DELETE FROM assistant_turns WHERE id = :id")
    abstract suspend fun deleteLibraryItem(id: Long): Int


    @Insert
    protected abstract suspend fun insertRow(turn: AssistantTurnEntity): Long

    @Query("SELECT utteranceId FROM utterance_corrections WHERE id = :id")
    protected abstract suspend fun correctionSource(id: Long): Long?

    @Transaction
    open suspend fun insert(turn: AssistantTurnEntity): Long {
        turn.correctionId?.let {
            require(turn.utteranceId != null && correctionSource(it) == turn.utteranceId) {
                "Correction must belong to this turn's raw source"
            }
        }
        return insertRow(turn)
    }

    @Query("SELECT * FROM assistant_turns ORDER BY createdAtEpochMs DESC")
    abstract fun observeAll(): Flow<List<AssistantTurnEntity>>

    /** Literal substring search; callers escape !, % and _ before supplying the pattern. */
    @Query("SELECT * FROM assistant_turns WHERE responseText LIKE :pattern ESCAPE '!' " +
        "OR prompt LIKE :pattern ESCAPE '!' ORDER BY createdAtEpochMs DESC, id DESC LIMIT :limit")
    abstract fun searchText(pattern: String, limit: Int): Flow<List<AssistantTurnEntity>>

    @Query("SELECT * FROM assistant_turns WHERE utteranceId = :utteranceId ORDER BY createdAtEpochMs ASC")
    abstract fun observeForUtterance(utteranceId: Long): Flow<List<AssistantTurnEntity>>

    /** Answers "how many turns actually ran on a cloud provider" for one residency class. */
    @Query("SELECT COUNT(*) FROM assistant_turns WHERE residency = :residency")
    abstract suspend fun countByResidency(residency: String): Int
}
