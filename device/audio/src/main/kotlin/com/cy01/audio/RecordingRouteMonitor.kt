package com.cy01.audio

import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull

/** Per-recording routing notifications, isolated from late callbacks from older recorders. */
internal class RecordingRouteMonitor {
    private val revision = AtomicLong()
    private val initialNotification = CompletableDeferred<Unit>()
    private var acceptedInput: RecordingInput? = null

    fun onRoutingChanged() {
        revision.incrementAndGet()
        initialNotification.complete(Unit)
    }

    fun observe(input: () -> RecordingInput?): RecordingInput? {
        val before = revision.get()
        val observed = input()?.copy(routingRevision = before) ?: return null
        if (revision.get() != before) return null
        // Preserve the startup boundary even if a transition arrives before the
        // source takes its first observation after start() returns.
        return observed.takeIf { acceptedInput == null || it == acceptedInput }
    }

    suspend fun awaitStartup(input: () -> RecordingInput?, discard: () -> Int): Boolean =
        withTimeoutOrNull(750L) {
            initialNotification.await()
            val expected = observe(input) ?: return@withTimeoutOrNull false
            if (!expected.isSource || expected.type != RouteDeviceType.BLUETOOTH_SCO) {
                return@withTimeoutOrNull false
            }
            // Native recording precedes the asynchronous startup notification.
            // Discard that queue; it has no accepted input baseline. Never emit it.
            while (true) {
                if (observe(input) != expected) return@withTimeoutOrNull false
                val count = discard()
                if (count < 0 || observe(input) != expected) return@withTimeoutOrNull false
                if (count == 0) break
                delay(1) // cancellation/deadline still work if data never drains
            }
            acceptedInput = expected
            true
        } ?: false
}
