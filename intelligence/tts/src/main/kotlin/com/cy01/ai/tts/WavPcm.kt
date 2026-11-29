package com.cy01.ai.tts

import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Signed 16-bit little-endian PCM lifted out of a RIFF/WAVE container. */
data class WavPcm(
    val samples: ShortArray,
    val sampleRateHz: Int,
    val channels: Int,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is WavPcm) return false
        return samples.contentEquals(other.samples) &&
            sampleRateHz == other.sampleRateHz &&
            channels == other.channels
    }

    override fun hashCode(): Int =
        31 * (31 * samples.contentHashCode() + sampleRateHz) + channels
}

/**
 * Minimal RIFF/WAVE reader for what `TextToSpeech.synthesizeToFile` produces.
 *
 * Deliberately not a general WAV parser: it walks the chunk list to find `fmt `
 * and `data` rather than assuming a fixed 44-byte header, because engines do
 * emit extra chunks, but it accepts only uncompressed 16-bit PCM, which is what
 * the platform writes. Anything else is reported rather than guessed at.
 */
internal object WavReader {

    fun read(file: File): Result<WavPcm> = runCatching {
        val bytes = file.readBytes()
        require(bytes.size >= 12) { "file is too short to be a WAV" }

        val buffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        require(tag(bytes, 0) == "RIFF") { "missing RIFF marker" }
        require(tag(bytes, 8) == "WAVE") { "missing WAVE marker" }

        var sampleRate = 0
        var channels = 0
        var bitsPerSample = 0
        var dataOffset = -1
        var dataLength = 0

        // Chunks start after the 12-byte RIFF header; each is an id, a length,
        // then a payload padded to an even boundary.
        var offset = 12
        while (offset + 8 <= bytes.size) {
            val id = tag(bytes, offset)
            val length = buffer.getInt(offset + 4)
            require(length >= 0) { "chunk '$id' declares a negative length" }
            val payload = offset + 8

            when (id) {
                "fmt " -> {
                    require(payload + 16 <= bytes.size) { "truncated fmt chunk" }
                    val format = buffer.getShort(payload).toInt()
                    require(format == PCM_FORMAT) { "unsupported WAV format $format" }
                    channels = buffer.getShort(payload + 2).toInt()
                    sampleRate = buffer.getInt(payload + 4)
                    bitsPerSample = buffer.getShort(payload + 14).toInt()
                }

                "data" -> {
                    dataOffset = payload
                    dataLength = minOf(length, bytes.size - payload)
                }
            }
            offset = payload + length + (length and 1)
        }

        require(sampleRate > 0 && channels > 0) { "no usable fmt chunk" }
        require(bitsPerSample == 16) { "expected 16-bit PCM, got $bitsPerSample-bit" }
        require(dataOffset >= 0) { "no data chunk" }

        val samples = ShortArray(dataLength / 2)
        // Buffer.position() returns Buffer rather than ByteBuffer on Java 9+, so
        // this cannot be chained into asShortBuffer().
        val view = buffer.duplicate().order(ByteOrder.LITTLE_ENDIAN)
        view.position(dataOffset)
        view.asShortBuffer().get(samples)

        WavPcm(samples = samples, sampleRateHz = sampleRate, channels = channels)
    }.recoverCatching { throw TtsFailure.OutputUnreadable(it.message ?: it.toString()) }

    private const val PCM_FORMAT = 1

    private fun tag(bytes: ByteArray, offset: Int): String =
        String(bytes, offset, 4, Charsets.US_ASCII)
}
