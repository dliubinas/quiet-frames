package com.cy01.link.transport

import com.cy01.link.WriteResult
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withContext

/**
 * Serialises GATT writes: one in flight, completed by the stack's callback.
 *
 * Ported from the diagnostic probe, which got two non-obvious things right and
 * both are preserved here.
 *
 * The first is that only one characteristic write may be outstanding on a GATT
 * connection at a time; issuing a second before `onCharacteristicWrite` arrives
 * silently drops it. The [Mutex] enforces that, and also gives FIFO ordering.
 *
 * The second is the **ordered purge on timeout**. When a write times out the
 * device is in an unknown state, so anything queued behind it must be abandoned
 * rather than delivered on top of an unacknowledged command. A naive coroutine
 * rewrite loses this — the mutex simply hands off to the next waiter — which is
 * why a missing callback permanently bars this connection's queue. Android's
 * callback carries no write ID: reusing the slot after timeout would allow the
 * old callback to acknowledge a different command. A fresh connection gets a
 * fresh queue. Caller cancellation cannot release an accepted stack operation.
 */
internal class GattWriteQueue(
    private val timeoutMs: Long = DEFAULT_TIMEOUT_MS,
    private val observe: (String) -> Unit = {},
) {
    private val mutex = Mutex()
    private val callbackLock = Any()

    @Volatile
    var callbackTimedOut: Boolean = false
        private set

    private var closed = false
    private var pending: CompletableDeferred<Int>? = null

    /**
     * @param perform issues the write to the stack; returns false if it was not
     *   even accepted for delivery.
     */
    suspend fun write(perform: () -> Boolean): WriteResult {
        return mutex.withLock {
            // Queued callers stay cancellable; only an accepted stack write owns
            // the noncancellable, bounded drain. No command is started for a
            // caller already canceled while waiting for the mutex.
            currentCoroutineContext().ensureActive()
            val result = withContext(NonCancellable) {
                val completion = CompletableDeferred<Int>()
                val accepted = synchronized(callbackLock) {
                    if (closed || callbackTimedOut) return@withContext WriteResult.NotConnected
                    pending = completion
                    try { perform() } catch (error: Throwable) {
                        pending = null
                        throw error
                    }
                }
                try {
                    if (!accepted) return@withContext WriteResult.Failed(STATUS_NOT_ACCEPTED)
                    when (val status = withTimeout(timeoutMs) { completion.await() }) {
                        STATUS_SUCCESS -> WriteResult.Success
                        else -> WriteResult.Failed(status)
                    }
                } catch (timeout: TimeoutCancellationException) {
                    synchronized(callbackLock) { callbackTimedOut = true }
                    report(TIMEOUT_TRACE)
                    WriteResult.TimedOut
                } finally {
                    synchronized(callbackLock) {
                        if (pending === completion) pending = null
                    }
                }
            }
            // Propagate owner cancellation only after draining or poisoning the
            // slot, before the caller's finally block can issue cleanup.
            currentCoroutineContext().ensureActive()
            result
        }
    }

    /** Called from the GATT callback thread when the stack acknowledges a write. */
    fun onWriteComplete(status: Int) {
        synchronized(callbackLock) {
            if (callbackTimedOut) report("Ignored late GATT write callback: status=$status; connection writes barred")
            else pending?.complete(status)
        }
    }

    /** Abandons anything outstanding, e.g. when the connection drops. */
    fun cancelAll() {
        synchronized(callbackLock) {
            closed = true
            pending?.complete(STATUS_NOT_ACCEPTED)
            pending = null
        }
    }

    private fun report(line: String) { runCatching { observe(line) } }

    companion object {
        const val DEFAULT_TIMEOUT_MS = 5_000L
        const val TIMEOUT_TRACE = "GATT write callback timed out; connection writes barred"

        /** `BluetoothGatt.GATT_SUCCESS`, inlined so this class stays testable off-device. */
        const val STATUS_SUCCESS = 0

        /** Not a stack status; means the write was never accepted for delivery. */
        const val STATUS_NOT_ACCEPTED = -1
    }
}
