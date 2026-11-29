package com.cy01.audio

import android.media.AudioFormat
import android.media.AudioDeviceInfo
import android.Manifest
import android.media.AudioRecord
import android.media.AudioRouting
import androidx.annotation.RequiresPermission
import android.media.MediaRecorder
import com.cy01.model.PcmChunk

/**
 * The slice of [AudioRecord] that [ScoMicrophoneSource] needs, behind a seam
 * so its chunking, provenance-tagging and cancellation-cleanup logic can be
 * unit-tested without a real microphone.
 *
 * Reads are synchronous but nonblocking. The capture loop polls when no samples
 * are ready and can therefore observe cancellation and input-route loss.
 */
interface MicRecorder {
    /** Starts recording and establishes bounded input readiness; false means capture is unsafe. */
    suspend fun start(): Boolean

    /** Actual input while recording; null means unknown, never an assumed SCO route. */
    fun routedInput(): RecordingInput?

    /** Nonblocking read: positive sample count, zero if not ready, or a negative error code. */
    fun read(buffer: ShortArray): Int

    /** Stops recording. Safe to call even if [start] was never called or failed. */
    fun stop()

    /** Releases the native recorder. Safe to call even if [start] was never called or failed. */
    fun release()
}

fun interface MicRecorderFactory {
    fun create(): MicRecorder
}

/**
 * [MicRecorder] over a real [AudioRecord], configured exactly as the
 * device-verified probe did (`MainActivity#runMicrophoneMeasurement`):
 * [MediaRecorder.AudioSource.VOICE_COMMUNICATION] at 16 kHz mono 16-bit PCM.
 *
 * This preserves the probe's requested configuration. Source selection alone
 * does not establish the actual input; [ScoMicrophoneSource] checks [routedInput].
 */
class AndroidMicRecorder : MicRecorder {

    // AudioRecord needs RECORD_AUDIO. Declared rather than suppressed so the
    // requirement travels to whoever constructs the capture chain.

    private var audioRecord: AudioRecord? = null
    private var routeMonitor: RecordingRouteMonitor? = null
    private var routingListener: AudioRouting.OnRoutingChangedListener? = null

    @RequiresPermission(Manifest.permission.RECORD_AUDIO)
    override suspend fun start(): Boolean {
        val minimumBytes = AudioRecord.getMinBufferSize(
            PcmChunk.SAMPLE_RATE_HZ,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        )
        val bufferSizeBytes = maxOf(minimumBytes, MIN_BUFFER_BYTES)
        val record = AudioRecord.Builder()
            .setAudioSource(MediaRecorder.AudioSource.VOICE_COMMUNICATION)
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(PcmChunk.SAMPLE_RATE_HZ)
                    .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                    .build(),
            )
            .setBufferSizeInBytes(bufferSizeBytes)
            .build()
        if (record.state != AudioRecord.STATE_INITIALIZED) {
            record.release()
            return false
        }
        audioRecord = record
        val monitor = RecordingRouteMonitor()
        val listener = AudioRouting.OnRoutingChangedListener { monitor.onRoutingChanged() }
        routeMonitor = monitor
        routingListener = listener
        record.addOnRoutingChangedListener(listener, null)
        record.startRecording()
        val startupBuffer = ShortArray(MIN_BUFFER_BYTES / 2)
        return try {
            monitor.awaitStartup(::rawRoutedInput) { read(startupBuffer) }
        } finally {
            startupBuffer.fill(0)
        }
    }

    override fun routedInput(): RecordingInput? = routeMonitor?.observe(::rawRoutedInput)

    private fun rawRoutedInput(): RecordingInput? {
        val input = audioRecord?.routedDevice ?: return null
        return RecordingInput(
            deviceId = input.id,
            type = when (input.type) {
                AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> RouteDeviceType.BLUETOOTH_SCO
                AudioDeviceInfo.TYPE_BLE_HEADSET -> RouteDeviceType.BLE_HEADSET
                else -> RouteDeviceType.OTHER
            },
            isSource = input.isSource,
        )
    }

    override fun read(buffer: ShortArray): Int =
        audioRecord?.read(buffer, 0, buffer.size, AudioRecord.READ_NON_BLOCKING)
            ?: AudioRecord.ERROR_INVALID_OPERATION

    override fun stop() {
        val record = audioRecord ?: return
        try {
            record.stop()
        } catch (_: IllegalStateException) {
            // Matches the probe's handling: the recorder may not have reached
            // RECORDSTATE_RECORDING (e.g. start() failed after allocation but
            // before startRecording()), and that is not an error worth surfacing.
        }
    }

    override fun release() {
        val record = audioRecord
        val listener = routingListener
        audioRecord = null
        routingListener = null
        routeMonitor = null
        try {
            if (listener != null) record?.removeOnRoutingChangedListener(listener)
        } finally {
            record?.release()
        }
    }

    companion object {
        private const val MIN_BUFFER_BYTES = 4096
    }
}
