package com.cy01.audio

/**
 * A [MicRecorder] that hands out canned chunks and then reports "nothing new
 * yet" forever, the way a live microphone would rather than signalling
 * end-of-stream â€” [ScoMicrophoneSource]'s capture loop never terminates on its
 * own, only on cancellation, and tests need a fake that behaves the same way.
 */
class FakeMicRecorder(
    private val initializes: Boolean = true,
    private val chunks: List<ShortArray> = emptyList(),
    var input: RecordingInput? = SCO_INPUT,
    var afterRead: () -> Unit = {},
) : MicRecorder {

    var startCount = 0
        private set
    var stopCount = 0
        private set
    var releaseCount = 0
        private set

    /** How many of [chunks] have actually been read out. Lets tests assert a collector-stopped flow never over-reads. */
    var chunksServed = 0
        private set

    override suspend fun start(): Boolean {
        startCount++
        return initializes
    }

    override fun routedInput(): RecordingInput? = input

    override fun read(buffer: ShortArray): Int {
        if (chunksServed >= chunks.size) {
            afterRead()
            return 0
        }
        val chunk = chunks[chunksServed++]
        chunk.copyInto(buffer)
        afterRead()
        return chunk.size
    }

    override fun stop() {
        stopCount++
    }

    override fun release() {
        releaseCount++
    }

    companion object {
        val SCO_INPUT = RecordingInput(41, RouteDeviceType.BLUETOOTH_SCO, isSource = true)
    }
}
