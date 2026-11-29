package com.cy01.audio

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.media.AudioDeviceInfo
import com.cy01.link.SpeakerSink
import com.cy01.model.PcmChunk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** Plays synthesized mono PCM through Android's current media route (normally glasses A2DP). */
class AndroidPcmSpeakerSink(private val readiness: ObservedAudioRouteReadiness? = null) : SpeakerSink {
    override suspend fun play(audio: Flow<PcmChunk>) {
        val observationContext = readiness?.captureContext()
        withContext(Dispatchers.IO) {
            var track: AudioTrack? = null
            var sampleRateHz: Int? = null
            var samplesWritten = 0L
            try {
                audio.collect { chunk ->
                    val activeRate = sampleRateHz
                    if (activeRate != null && activeRate != chunk.sampleRateHz) {
                        throw IllegalArgumentException(
                            "PCM sample rate changed from $activeRate to ${chunk.sampleRateHz}",
                        )
                    }
                    if (track == null) {
                        sampleRateHz = chunk.sampleRateHz
                        track = createTrack(chunk.sampleRateHz).also { it.play() }
                    }

                    val activeTrack = checkNotNull(track)
                    var offset = 0
                    while (offset < chunk.samples.size) {
                        currentCoroutineContext().ensureActive()
                        val written = activeTrack.write(
                            chunk.samples,
                            offset,
                            chunk.samples.size - offset,
                            AudioTrack.WRITE_BLOCKING,
                        )
                        if (written <= 0) {
                            throw IllegalStateException("AudioTrack write failed with status $written")
                        }
                        offset += written
                        samplesWritten += written
                        observeRoute(activeTrack, active = true, observationContext)
                    }
                }

                val activeTrack = track
                if (activeTrack != null) {
                    val expectedDurationMs = samplesWritten * 1_000L / checkNotNull(sampleRateHz)
                    withTimeout(expectedDurationMs + PLAYBACK_DRAIN_MARGIN_MS) {
                        while (activeTrack.playbackHeadPosition.toLong() < samplesWritten) {
                            delay(PLAYBACK_POLL_MS)
                            observeRoute(activeTrack, active = true, observationContext)
                        }
                    }
                }
            } finally {
                track?.let { activeTrack ->
                    observeRoute(activeTrack, active = false, observationContext)
                    runCatching {
                        if (activeTrack.playState == AudioTrack.PLAYSTATE_PLAYING) activeTrack.stop()
                    }
                    activeTrack.release()
                }
            }
        }
    }

    private fun observeRoute(track: AudioTrack, active: Boolean, context: AudioDeviceContext?) {
        val device = track.routedDevice
        val route = when (device?.type) {
            null -> AudioOutputRoute.UNKNOWN
            AudioDeviceInfo.TYPE_BLUETOOTH_A2DP -> AudioOutputRoute.A2DP
            else -> AudioOutputRoute.OTHER
        }
        readiness?.output(route, active, checkNotNull(context))
    }

    private fun createTrack(sampleRateHz: Int): AudioTrack {
        val minimumBuffer = AudioTrack.getMinBufferSize(
            sampleRateHz,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        )
        check(minimumBuffer > 0) { "Unsupported PCM output rate: $sampleRateHz Hz" }

        val track = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build(),
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(sampleRateHz)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build(),
            )
            .setBufferSizeInBytes(maxOf(minimumBuffer, MIN_BUFFER_BYTES))
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()
        check(track.state == AudioTrack.STATE_INITIALIZED) { "AudioTrack failed to initialize" }
        return track
    }

    private companion object {
        const val MIN_BUFFER_BYTES = 4_096
        const val PLAYBACK_POLL_MS = 10L
        const val PLAYBACK_DRAIN_MARGIN_MS = 2_000L
    }
}
