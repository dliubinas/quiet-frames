package com.cy01.model

/**
 * The normalised audio unit for the whole app: 16 kHz mono signed 16-bit PCM.
 *
 * Both microphone paths produce this — the SCO route via `AudioRecord`, and the
 * BLE `0x59` route via an Opus decoder. Normalising here is what lets speech
 * recognition, voice-activity detection and recording stay ignorant of which
 * path is live. Without it, the first transcriber built would weld itself to SCO.
 */
data class PcmChunk(
    val samples: ShortArray,
    val sampleRateHz: Int = SAMPLE_RATE_HZ,
    val channels: Int = 1,
    val provenance: Provenance,
) {
    init {
        require(channels == 1) { "CY01 audio is mono; got $channels channels" }
    }

    // ShortArray is an array, so the generated data-class equals/hashCode would
    // compare by identity. Compare by content instead.
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is PcmChunk) return false
        return samples.contentEquals(other.samples) &&
            sampleRateHz == other.sampleRateHz &&
            channels == other.channels &&
            provenance == other.provenance
    }

    override fun hashCode(): Int {
        var result = samples.contentHashCode()
        result = 31 * result + sampleRateHz
        result = 31 * result + channels
        result = 31 * result + provenance.hashCode()
        return result
    }

    companion object {
        /** Fixed by the hardware: the glasses' microphone is 16 kHz mono on both paths. */
        const val SAMPLE_RATE_HZ: Int = 16_000
    }
}
