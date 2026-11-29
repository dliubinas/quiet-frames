package com.cy01.data.db

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Fts4
import androidx.room.PrimaryKey

/**
 * The FTS4 shadow index over [UtteranceEntity.text] -- see the class KDoc on
 * [UtteranceEntity] for why this exists from schema v1.
 *
 * This is a *standalone* FTS4 table, not Room's `contentEntity=` external-content
 * variant. External-content FTS4 tables need hand-written `AFTER INSERT/UPDATE/
 * DELETE` SQL triggers on the content table to stay in sync -- Room does not
 * generate them -- and that sync logic would then run untested outside of a
 * real device/emulator session. A standalone table kept in sync by [UtteranceDao]
 * itself, in the same `@Transaction` that writes [UtteranceEntity], is
 * straightforward to prove correct in a plain DAO test instead (see
 * `UtteranceDaoTest`'s FTS round-trip), at the cost of a small amount of
 * duplicated text on disk.
 *
 * [rowId] is set explicitly to the owning [UtteranceEntity.id] on every write
 * (never auto-generated) so the two tables can always be joined by rowid.
 */
@Fts4
@Entity(tableName = "utterances_fts")
data class UtteranceFtsEntity(
    @PrimaryKey @ColumnInfo(name = "rowid") val rowId: Long,
    val text: String,
)
