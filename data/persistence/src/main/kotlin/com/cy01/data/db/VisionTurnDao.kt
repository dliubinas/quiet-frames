package com.cy01.data.db

import androidx.room.*

@Dao
abstract class VisionTurnDao {
    @Query("SELECT id FROM vision_turns WHERE thumbnailMediaId = :id ORDER BY id")
    abstract suspend fun linkedIds(id: Long): List<Long>
    @Query("SELECT * FROM vision_turns ORDER BY createdAtEpochMs DESC, id DESC LIMIT :limit")
    abstract fun observeRecent(limit: Int): kotlinx.coroutines.flow.Flow<List<VisionTurnEntity>>
    @Query("DELETE FROM vision_turns WHERE id = :id")
    abstract suspend fun deleteLibraryItem(id: Long): Int


    @Insert protected abstract suspend fun insertRow(row: VisionTurnEntity): Long
    @Query("SELECT * FROM media_items WHERE id = :id")
    protected abstract suspend fun source(id: Long): MediaItemEntity?
    @Query("SELECT * FROM vision_turns WHERE id = :id")
    abstract suspend fun getById(id: Long): VisionTurnEntity?
    @Query("SELECT * FROM vision_turns ORDER BY createdAtEpochMs DESC, id DESC LIMIT :limit")
    protected abstract suspend fun recentRows(limit: Int): List<VisionTurnEntity>

    suspend fun recent(limit: Int): List<VisionTurnEntity> {
        require(limit in 1..500)
        return recentRows(limit)
    }

    @Transaction
    open suspend fun insert(row: VisionTurnEntity): Long {
        val id = requireNotNull(row.thumbnailMediaId) { "New vision turn needs its source" }
        val media = requireNotNull(source(id)) { "Vision source missing" }
        require(media.mediaKind == "THUMBNAIL" && row.thumbnailSourceKey == "m:$id") { "Vision source must be a matching thumbnail" }
        require(row.thumbnailWidthPx > 0 && row.thumbnailHeightPx > 0 && row.thumbnailSha256.matches(Regex("[0-9a-f]{64}")))
        require(media.widthPx == row.thumbnailWidthPx && media.heightPx == row.thumbnailHeightPx && media.sha256 == row.thumbnailSha256) { "Payload snapshot must match indexed bytes" }
        require(row.payloadKind == "THUMBNAIL_IMAGE_AND_TEXT")
        require(row.providerId.isNotBlank() && row.modelId.isNotBlank() && row.latencyMs >= 0 && (row.tokenCount == null || row.tokenCount >= 0))
        require(row.residency in setOf("ON_DEVICE_ONLY", "CLOUD_ALLOWED"))
        return insertRow(row)
    }
}
