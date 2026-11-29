package com.cy01.data.db

import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey
import com.cy01.ai.AiProvenance

/**
 * One request/response turn with a [com.cy01.ai.TextGenerator] (or, later, a
 * multi-turn agent built on it).
 *
 * The [AiProvenance] fields are flattened directly onto this row rather than
 * kept in a separate table joined by turn id. `AiProvenance`'s own KDoc in
 * `:ai:api` explains why it is "recorded alongside every stored AI result":
 * providers get swapped, and a turn's provenance is a fact fixed at the moment
 * the turn happened, not something to (re)derive from whatever the current
 * provider configuration is when a row is read later. A join table would add
 * indirection without adding any flexibility this table actually needs, since
 * a turn never has more than one provenance.
 */
@Entity(
    tableName = "assistant_turns",
    foreignKeys = [
        ForeignKey(
            entity = UtteranceCorrectionEntity::class,
            parentColumns = ["id"],
            childColumns = ["correctionId"],
            onDelete = ForeignKey.SET_NULL,
        ),
        ForeignKey(
            entity = UtteranceEntity::class,
            parentColumns = ["id"],
            childColumns = ["utteranceId"],
            onDelete = ForeignKey.SET_NULL,
        ),
    ],
    indices = [Index("utteranceId"), Index("createdAtEpochMs"), Index("correctionId")],
)
data class AssistantTurnEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    /** The user utterance that triggered this turn, if the trigger was speech at all. */
    val utteranceId: Long? = null,
    val createdAtEpochMs: Long,
    val prompt: String,
    val responseText: String,
    val providerId: String,
    val modelId: String,
    val latencyMs: Long,
    /** [com.cy01.model.Residency] name, from the [AiProvenance] this turn was produced under. */
    val residency: String,
    val tokenCount: Int? = null,
    val correctionId: Long? = null,
) {
    companion object {
        fun of(
            utteranceId: Long?,
            createdAtEpochMs: Long,
            prompt: String,
            responseText: String,
            provenance: AiProvenance,
        ): AssistantTurnEntity = AssistantTurnEntity(
            utteranceId = utteranceId,
            createdAtEpochMs = createdAtEpochMs,
            prompt = prompt,
            responseText = responseText,
            providerId = provenance.providerId,
            modelId = provenance.modelId,
            latencyMs = provenance.latencyMs,
            residency = provenance.residency.name,
            tokenCount = provenance.tokenCount,
        )
    }
}
