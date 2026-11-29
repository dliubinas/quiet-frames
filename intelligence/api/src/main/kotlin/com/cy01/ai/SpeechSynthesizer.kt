package com.cy01.ai

import com.cy01.model.PcmChunk
import kotlinx.coroutines.flow.Flow

data class VoiceSpec(val languageTag: String, val voiceId: String? = null)

/** Produces speech audio for playback through the glasses' A2DP speaker. */
interface SpeechSynthesizer {
    fun synthesize(text: String, voice: VoiceSpec): Flow<PcmChunk>
}

/**
 * A local readiness check for a speech output path.
 *
 * Callers use this before starting work that incurs a remote-provider cost.
 * Implementations must verify the requested voice can be synthesized without
 * making a network request or producing audio.
 */
fun interface SpeechPreflight {
    suspend fun check(voice: VoiceSpec): Result<Unit>
}
