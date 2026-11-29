package com.cy01.ai

import com.cy01.model.ImageRef
import com.cy01.model.Residency

data class VisionResponse(val description: String, val provenance: AiProvenance)

/**
 * Vision over a deliberately captured still.
 *
 * Implementations that cross a network boundary must refuse any [ImageRef] whose
 * provenance is [Residency.ON_DEVICE_ONLY]. Unlike audio, images have a
 * legitimate cloud path, so the guard here is a check rather than an absence.
 */
interface ImageUnderstanding {
    suspend fun describe(image: ImageRef, prompt: String): VisionResponse
}
