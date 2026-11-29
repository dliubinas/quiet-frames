package com.cy01.data.db

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey
import com.cy01.model.Provenance
import com.cy01.ai.AiProvenance

/**
 * One transcribed utterance -- the row type this whole app exists to accumulate.
 *
 * The searchable transcript history can contain sensitive speech. That
 * shapes two decisions made for the initial schema. Adding either later
 * could require migrating years of transcript data.
 *
 *  1. [UtteranceFtsEntity] indexes [text] from day one (Room FTS4). A `LIKE`
 *     query over a large transcript table does not scale and does not rank;
 *     adding FTS after the table is already large means an expensive rebuild
 *     performed on a live user's data instead of shipped as part of v1.
 *  2. [embedding] exists as a nullable `BLOB` from v1 even though nothing
 *     writes it yet -- no embedding model is wired up in this track. Adding a
 *     new column later is cheap; *populating* it later means re-embedding
 *     every utterance ever recorded in one backfill pass. Reserving the column
 *     now means semantic search can be turned on incrementally (embed new
 *     rows going forward, backfill old ones lazily) instead of requiring that
 *     pass to happen all at once before the feature can ship at all.
 *
 * [captureOrigin] and [residency] are copied from the [Provenance] that was
 * live at capture time rather than recomputed later, for the same reason
 * `AiProvenance` is stored per-row in [AssistantTurnEntity]: the answer to
 * "was this allowed to leave the device" must reflect the policy that actually
 * applied when the audio was captured, not whatever the policy happens to be
 * when someone queries the table afterwards. [sentToCloud] then records
 * whether it *actually* was sent, closing the loop that `Residency` alone only
 * describes as a permission.
 */
@Entity(
    tableName = "utterances",
    foreignKeys = [
        ForeignKey(
            entity = SessionEntity::class,
            parentColumns = ["id"],
            childColumns = ["sessionId"],
            onDelete = ForeignKey.SET_NULL,
        ),
    ],
    indices = [Index("sessionId"), Index("startedAtEpochMs")],
)
data class UtteranceEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val sessionId: Long?,
    val startedAtEpochMs: Long,
    val endedAtEpochMs: Long,
    val text: String,
    val speakerId: String? = null,
    /** [com.cy01.model.CaptureOrigin] name at capture time. */
    val captureOrigin: String,
    /** [com.cy01.model.Residency] name derived from [captureOrigin] at capture time. */
    val residency: String,
    val sentToCloud: Boolean = false,
    val sentToCloudAtEpochMs: Long? = null,
    val sentToProviderId: String? = null,
    /** Nullable for transcripts recorded by schema v1 before ASR attribution existed. */
    val asrProviderId: String? = null,
    val asrModelId: String? = null,
    @ColumnInfo(typeAffinity = ColumnInfo.BLOB)
    val embedding: ByteArray? = null,
) {
    // embedding is a ByteArray, which breaks data-class equals/hashCode by
    // identity rather than content -- same fix applied to PcmChunk/ImageRef in
    // :core:model.
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is UtteranceEntity) return false
        return id == other.id &&
            sessionId == other.sessionId &&
            startedAtEpochMs == other.startedAtEpochMs &&
            endedAtEpochMs == other.endedAtEpochMs &&
            text == other.text &&
            speakerId == other.speakerId &&
            captureOrigin == other.captureOrigin &&
            residency == other.residency &&
            sentToCloud == other.sentToCloud &&
            sentToCloudAtEpochMs == other.sentToCloudAtEpochMs &&
            sentToProviderId == other.sentToProviderId &&
            asrProviderId == other.asrProviderId &&
            asrModelId == other.asrModelId &&
            (embedding?.contentEquals(other.embedding) ?: (other.embedding == null))
    }

    override fun hashCode(): Int {
        var result = id.hashCode()
        result = 31 * result + (sessionId?.hashCode() ?: 0)
        result = 31 * result + startedAtEpochMs.hashCode()
        result = 31 * result + endedAtEpochMs.hashCode()
        result = 31 * result + text.hashCode()
        result = 31 * result + (speakerId?.hashCode() ?: 0)
        result = 31 * result + captureOrigin.hashCode()
        result = 31 * result + residency.hashCode()
        result = 31 * result + sentToCloud.hashCode()
        result = 31 * result + (sentToCloudAtEpochMs?.hashCode() ?: 0)
        result = 31 * result + (sentToProviderId?.hashCode() ?: 0)
        result = 31 * result + (asrProviderId?.hashCode() ?: 0)
        result = 31 * result + (asrModelId?.hashCode() ?: 0)
        result = 31 * result + (embedding?.contentHashCode() ?: 0)
        return result
    }

    companion object {
        /** Builds a row directly from the [Provenance] captured alongside the audio. */
        fun captured(
            sessionId: Long?,
            startedAtEpochMs: Long,
            endedAtEpochMs: Long,
            text: String,
            provenance: Provenance,
            speakerId: String? = null,
            asrProvenance: AiProvenance? = null,
        ): UtteranceEntity = UtteranceEntity(
            sessionId = sessionId,
            startedAtEpochMs = startedAtEpochMs,
            endedAtEpochMs = endedAtEpochMs,
            text = text,
            speakerId = speakerId,
            captureOrigin = provenance.origin.name,
            residency = provenance.residency.name,
            asrProviderId = asrProvenance?.providerId,
            asrModelId = asrProvenance?.modelId,
        )
    }
}
