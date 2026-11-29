package com.cy01.link

import com.cy01.model.PcmChunk
import kotlinx.coroutines.flow.Flow

/** Audio output through the open-ear speakers over A2DP. */
interface SpeakerSink {
    suspend fun play(audio: Flow<PcmChunk>)
}
