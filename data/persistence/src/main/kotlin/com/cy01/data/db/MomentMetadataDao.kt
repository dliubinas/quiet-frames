package com.cy01.data.db

import androidx.room.*

@Dao
abstract class MomentMetadataDao {
    @Query("SELECT * FROM moment_metadata ORDER BY sourceKey")
    abstract fun observeAll(): kotlinx.coroutines.flow.Flow<List<MomentMetadataEntity>>


    @Insert protected abstract suspend fun insertRow(row: MomentMetadataEntity)
    @Query("SELECT * FROM moment_metadata WHERE sourceKey = :key")
    abstract suspend fun getByKey(key: String): MomentMetadataEntity?
    @Query("SELECT * FROM moment_metadata WHERE pinned = 1 ORDER BY updatedAtEpochMs DESC, sourceKey LIMIT :limit")
    protected abstract suspend fun pinnedRows(limit: Int): List<MomentMetadataEntity>
    @Query("UPDATE moment_metadata SET title = :title, updatedAtEpochMs = :at WHERE sourceKey = :key")
    protected abstract suspend fun updateTitle(key: String, title: String?, at: Long): Int
    @Query("UPDATE moment_metadata SET pinned = :pinned, updatedAtEpochMs = :at WHERE sourceKey = :key")
    abstract suspend fun setPinned(key: String, pinned: Boolean, at: Long): Int

    suspend fun insert(row: MomentMetadataEntity) {
        val sources = listOfNotNull(row.utteranceId?.let { "u:$it" }, row.turnId?.let { "t:$it" },
            row.mediaId?.let { "m:$it" }, row.visionId?.let { "v:$it" })
        require(sources.size == 1 && sources.single() == row.sourceKey) { "Metadata must identify exactly one matching source" }
        insertRow(row.copy(title = normalizedTitle(row.title)))
    }

    suspend fun setTitle(key: String, title: String?, at: Long): Int = updateTitle(key, normalizedTitle(title), at)

    suspend fun pinned(limit: Int): List<MomentMetadataEntity> {
        require(limit in 1..500)
        return pinnedRows(limit)
    }

    private fun normalizedTitle(title: String?): String? = title?.trim()?.takeIf { it.isNotEmpty() }?.also {
        require(it.codePointCount(0, it.length) <= 100) { "Title exceeds 100 code points" }
    }
}
