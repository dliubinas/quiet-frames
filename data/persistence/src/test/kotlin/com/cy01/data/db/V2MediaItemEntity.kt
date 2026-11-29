package com.cy01.data.db

import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey
import com.cy01.model.ImageRef
import com.cy01.model.Provenance

/**
 * Metadata for one captured or imported photo/video.
 *
 * The bytes themselves never go through the database -- [localUri] points at a
 * file the app already wrote to its storage. Keeping multi-megabyte media
 * outside Room lets history, provenance and cloud-send records persist
 * independently of the file.
 *
 * [captureOrigin]/[residency] and the `sentToCloud*` columns mirror
 * [UtteranceEntity]'s for the same reason: images have a legitimate cloud path
 * (unlike ambient audio) but only for some [com.cy01.model.CaptureOrigin]
 * values, and this is the record of which rule applied and whether it was
 * actually acted on.
 */
@Entity(
    tableName = "media_items",
    foreignKeys = [
        ForeignKey(
            entity = SessionEntity::class,
            parentColumns = ["id"],
            childColumns = ["sessionId"],
            onDelete = ForeignKey.SET_NULL,
        ),
    ],
    indices = [Index("sessionId"), Index("capturedAtEpochMs")],
)
data class V2MediaItemEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val sessionId: Long? = null,
    val localUri: String,
    val mimeType: String,
    val capturedAtEpochMs: Long,
    /** [com.cy01.model.CaptureOrigin] name at capture time. */
    val captureOrigin: String,
    /** [com.cy01.model.Residency] name derived from [captureOrigin] at capture time. */
    val residency: String,
    val sizeBytes: Long? = null,
    val sentToCloud: Boolean = false,
    val sentToCloudAtEpochMs: Long? = null,
    val sentToProviderId: String? = null,
) {
    companion object {
        /** Builds a row from an [ImageRef], carrying its [Provenance] straight through. */
        fun captured(
            sessionId: Long?,
            localUri: String,
            capturedAtEpochMs: Long,
            image: ImageRef,
            sizeBytes: Long? = null,
        ): V2MediaItemEntity = V2MediaItemEntity(
            sessionId = sessionId,
            localUri = localUri,
            mimeType = image.mimeType,
            capturedAtEpochMs = capturedAtEpochMs,
            captureOrigin = image.provenance.origin.name,
            residency = image.provenance.residency.name,
            sizeBytes = sizeBytes,
        )
    }
}
