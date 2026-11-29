package com.cy01.companion.voice

import com.cy01.link.MicrophoneSource
import com.cy01.model.PcmChunk
import java.io.File
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.transformWhile
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Debug-only private PCM tap. A foreground Voice action starts capture.
 * A marker is fresh for two minutes,
 * consumed before opening the source, and cannot overwrite an existing attempt.
 * Output is raw diagnostic audio, not proof of ASR consumption or codec use.
 */
@OptIn(ExperimentalCoroutinesApi::class)
object DiagnosticMicrophone {
    // Stable marker filename kept for compatibility with existing installs.
    const val MARKER_NAME = "t020-4-capture.arm"
    // Stable marker contents kept for compatibility with existing marker files.
    const val ARM_TEXT = "T-020.4 private PCM 6s"
    // Stable directory name kept for compatibility with retained capture files.
    const val DIRECTORY_NAME = "t020-4-diagnostic"
    const val SAMPLE_LIMIT = 96_000
    const val TIME_LIMIT_MS = 10_000L

    fun wrap(
        privateDir: File,
        source: MicrophoneSource,
        dispatcher: CoroutineDispatcher = Dispatchers.IO,
        now: () -> Long = System::currentTimeMillis,
    ): MicrophoneSource = object : MicrophoneSource by source {
        override fun open() = flow {
            val marker = File(privateDir, MARKER_NAME)
            if (!marker.exists()) {
                source.open().collect { emit(it) }
                return@flow
            }
            check(marker.isFile && marker.length() == ARM_TEXT.length.toLong() &&
                marker.readText() == ARM_TEXT && now() - marker.lastModified() in 0L..120_000L) {
                "Diagnostic marker is invalid or expired; capture was not started."
            }
            check(marker.delete()) { "Diagnostic marker could not be consumed; capture was not started." }
            val directory = File(privateDir, DIRECTORY_NAME)
            check(directory.mkdir()) { "Diagnostic attempt already exists or storage is unavailable; capture was not started." }
            val output = File(directory, "sample.pcm")
            check(output.createNewFile()) { "Diagnostic sample already exists; capture was not started." }
            var samples = 0
            var firstChunkEpochMs: Long? = null
            var lastChunkEpochMs: Long? = null
            var status = "cancelled_or_failed"
            try {
                status = output.outputStream().buffered().use { saved ->
                    val ended = withTimeoutOrNull(TIME_LIMIT_MS) {
                        source.open().transformWhile { pcm ->
                            require(pcm.sampleRateHz == PcmChunk.SAMPLE_RATE_HZ && pcm.channels == 1) {
                                "Diagnostic requires 16 kHz mono PCM."
                            }
                            val accepted = pcm.samples.copyOf(minOf(pcm.samples.size, SAMPLE_LIMIT - samples))
                            val bytes = ByteArray(accepted.size * 2)
                            accepted.forEachIndexed { index, sample ->
                                bytes[index * 2] = sample.toByte()
                                bytes[index * 2 + 1] = (sample.toInt() shr 8).toByte()
                            }
                            saved.write(bytes)
                            if (accepted.isNotEmpty()) {
                                if (firstChunkEpochMs == null) {
                                    firstChunkEpochMs = pcm.provenance.capturedAtEpochMs
                                    File(directory, "ready.txt").writeText("first_chunk_epoch_ms=$firstChunkEpochMs\n")
                                }
                                lastChunkEpochMs = pcm.provenance.capturedAtEpochMs
                            }
                            samples += accepted.size
                            emit(pcm.copy(samples = accepted))
                            samples < SAMPLE_LIMIT
                        }.collect { emit(it) }
                        true
                    }
                    when {
                        ended == null -> "timeout"
                        samples == SAMPLE_LIMIT -> "sample_limit"
                        else -> "source_ended"
                    }
                }
            } finally {
                // No manifest after a process crash means incomplete. A manifest
                // records only PCM format/count and completion, never peer IDs/text.
                File(directory, "sample.txt").writeText(
                    "format=PCM16_LE\nsample_rate_hz=16000\nchannels=1\n" +
                        "samples=$samples\nstatus=$status\n" +
                        "first_chunk_epoch_ms=$firstChunkEpochMs\nlast_chunk_epoch_ms=$lastChunkEpochMs\n" +
                        "attribution=reported_SCO_guard_only\n",
                )
            }
        }.flowOn(dispatcher).buffer(0)
    }
}
