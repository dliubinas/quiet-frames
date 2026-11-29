package com.cy01.companion.vision

import com.cy01.link.Cy01Session
import com.cy01.link.SendResult
import com.cy01.protocol.Cy01CommandFactory
import com.cy01.protocol.Cy01Frame
import com.cy01.protocol.Cy01ThumbnailAssembler
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** One bounded, allow-listed thumbnail retrieval shared by narration and preview. */
class ThumbnailFragmentChase(private val session: Cy01Session, private val scope: CoroutineScope) {
    interface Listener {
        fun progress(photoId: Int, fragmentsReceived: Int)
        fun complete(photoId: Int, jpeg: ByteArray)
        fun failed(photoId: Int?, reason: String)
    }

    private var assembler: Cy01ThumbnailAssembler? = null
    private var listener: Listener? = null
    private var expectedPhotoId: Int? = null
    private var highestContiguousIndex = -1
    private var requestsIssued = 0
    private var generation = 0L
    private var requestJob: Job? = null
    private var deadlineJob: Job? = null
    private val operationJobs = com.cy01.companion.shell.OperationJobs()
    val busy = operationJobs.busy
    suspend fun cancelAndJoin() { cancel(); operationJobs.cancelAndJoin() }
    val active: Boolean get() = assembler != null

    fun start(photoId: Int, listener: Listener) {
        cancel()
        this.listener = listener
        if (photoId <= 0) {
            fail(photoId, "A positive recognition photo id is required before thumbnail retrieval")
            return
        }
        assembler = Cy01ThumbnailAssembler()
        expectedPhotoId = photoId
        highestContiguousIndex = -1
        requestsIssued = 0
        listener.progress(photoId, 0)
        val token = generation
        deadlineJob = operationJobs.launch(scope) {
            delay(THUMBNAIL_TIMEOUT_MS)
            if (generation == token && active) fail(photoId, "Thumbnail retrieval timed out")
        }
        requestFragment(0, token)
    }

    fun onFrame(frame: Cy01Frame) {
        val current = assembler ?: return
        if (frame.command() != Cy01ThumbnailAssembler.RESPONSE_COMMAND) return
        val payload = frame.payload()
        if (payload.size >= 5 && payload[0] == 0x01.toByte()) {
            val responsePhotoId = (payload[1].toInt() and 0xff) or ((payload[2].toInt() and 0xff) shl 8)
            if (responsePhotoId > 0 && responsePhotoId != expectedPhotoId) return
        }
        val previousHighest = highestContiguousIndex
        val result = current.accept(frame)
        when (result.status()) {
            Cy01ThumbnailAssembler.Status.INCOMPLETE -> {
                if (result.highestContiguousIndex() <= previousHighest) {
                    fail(result.photoId(), "Thumbnail response did not advance past fragment $previousHighest")
                    return
                }
                if (!matchesExpected(result.photoId())) return
                highestContiguousIndex = result.highestContiguousIndex()
                listener?.progress(result.photoId(), result.fragmentsReceived())
                requestFragment(highestContiguousIndex + 1, generation)
            }
            Cy01ThumbnailAssembler.Status.COMPLETE -> {
                if (!matchesExpected(result.photoId())) return
                val jpeg = result.jpeg()
                if (jpeg == null) fail(result.photoId(), "Assembler completed with null JPEG")
                else {
                    val receiver = listener
                    cancel()
                    receiver?.complete(result.photoId(), jpeg)
                }
            }
            Cy01ThumbnailAssembler.Status.INVALID -> fail(result.photoId(), "Invalid thumbnail format: ${result.detail()}")
            Cy01ThumbnailAssembler.Status.NO_PENDING_PHOTO -> fail(result.photoId(), "No pending photo on glasses: ${result.detail()}")
            null -> Unit
        }
    }

    private fun matchesExpected(photoId: Int): Boolean {
        val expected = expectedPhotoId
        if (expected == null || expected == photoId) return true
        fail(photoId, "Expected photo $expected but received photo $photoId")
        return false
    }

    private fun requestFragment(index: Int, token: Long) {
        if (requestsIssued >= MAX_FRAGMENT_REQUESTS) {
            fail(expectedPhotoId, "Thumbnail exceeded the local $MAX_FRAGMENT_REQUESTS-request limit")
            return
        }
        requestsIssued++
        requestJob = operationJobs.launch(scope) {
            try {
                val result = session.send(Cy01CommandFactory.thumbnailFragmentQueryCommand(index))
                if (token != generation || !active) return@launch
                when (result) {
                    SendResult.Sent -> Unit
                    is SendResult.Rejected -> fail(expectedPhotoId, "Thumbnail query rejected: ${result.reason}")
                    is SendResult.Failed -> fail(expectedPhotoId, "Thumbnail query failed: ${result.cause}")
                }
            } catch (failure: Exception) {
                if (failure is CancellationException) throw failure
                if (token == generation) fail(expectedPhotoId, "Failed to send thumbnail query: ${failure.message}")
            }
        }
    }

    private fun fail(photoId: Int?, reason: String) {
        val receiver = listener
        cancel()
        receiver?.failed(photoId, reason)
    }

    fun cancel() {
        generation++
        assembler = null
        listener = null
        expectedPhotoId = null
        requestJob?.cancel()
        deadlineJob?.cancel()
    }

    companion object {
        const val MAX_FRAGMENT_REQUESTS = 64
        const val THUMBNAIL_TIMEOUT_MS = 15_000L
    }
}
