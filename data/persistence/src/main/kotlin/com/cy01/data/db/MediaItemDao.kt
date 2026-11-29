package com.cy01.data.db

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

@Dao
abstract class MediaItemDao {
    @Query("SELECT * FROM media_items WHERE id = :id")
    abstract suspend fun getById(id: Long): MediaItemEntity?
    @Query("SELECT * FROM media_items")
    abstract suspend fun references(): List<MediaItemEntity>
    @Query("DELETE FROM media_items WHERE id = :id")
    abstract suspend fun deleteLibraryItem(id: Long): Int


    @Insert
    protected abstract suspend fun insertRow(item: MediaItemEntity): Long

    open suspend fun insert(item: MediaItemEntity): Long {
        require(item.mediaKind in setOf("UNKNOWN", "THUMBNAIL", "ORIGINAL"))
        require(item.widthPx == null || item.widthPx > 0)
        require(item.heightPx == null || item.heightPx > 0)
        require(item.sha256 == null || item.sha256.matches(Regex("[0-9a-f]{64}")))
        require((item.photoSourceId == null) == (item.sourceLinkBasis == null))
        require(item.sourceLinkBasis == null || item.sourceLinkBasis in setOf("CAPTURE_EVENT", "VERIFIED_IMPORT", "OWNER_ATTACHMENT"))
        return insertRow(item)
    }

    @Query("SELECT * FROM media_items ORDER BY capturedAtEpochMs DESC")
    abstract fun observeAll(): Flow<List<MediaItemEntity>>

    @Query(
        "UPDATE media_items SET sentToCloud = 1, sentToCloudAtEpochMs = :atEpochMs, " +
            "sentToProviderId = :providerId WHERE id = :id",
    )
    abstract suspend fun markSentToCloud(id: Long, atEpochMs: Long, providerId: String)
}
