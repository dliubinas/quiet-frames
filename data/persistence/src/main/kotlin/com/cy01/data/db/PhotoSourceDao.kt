package com.cy01.data.db

import androidx.room.*
import java.util.UUID

@Dao
abstract class PhotoSourceDao {
    @Insert protected abstract suspend fun insertRow(row: PhotoSourceEntity)
    @Query("SELECT * FROM photo_sources WHERE id = :id")
    abstract suspend fun getById(id: String): PhotoSourceEntity?
    // Never SET NULL a surviving media link without clearing its basis. Orphan-only cleanup.
    @Query("DELETE FROM photo_sources WHERE id = :id AND NOT EXISTS (SELECT 1 FROM media_items WHERE photoSourceId = :id)")
    internal abstract suspend fun deleteOrphan(id: String): Int

    suspend fun insert(row: PhotoSourceEntity) {
        require(UUID.fromString(row.id).toString() == row.id) { "Photo source requires a canonical UUID" }
        insertRow(row)
    }
}
