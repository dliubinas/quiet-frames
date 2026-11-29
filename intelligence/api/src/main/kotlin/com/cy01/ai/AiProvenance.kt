package com.cy01.ai

import com.cy01.model.Residency

/**
 * Recorded alongside every stored AI result.
 *
 * Persisted with the transcript rather than derived at read time: when providers
 * are swapped you will want to compare them, and retrofitting provenance onto
 * records written before it existed is lossy.
 */
data class AiProvenance(
    val providerId: String,
    val modelId: String,
    val latencyMs: Long,
    val residency: Residency,
    val tokenCount: Int? = null,
)
