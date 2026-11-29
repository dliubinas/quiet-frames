package com.cy01.link.service

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.CancellationException

/**
 * Serializes foreground-type transitions and makes a failed promotion terminal.
 * Keeping this separate from [android.app.Service] makes the failure ordering
 * directly testable without relying on an Android service test harness.
 */
internal class LinkServiceTransitionCoordinator(
    private val promote: (capturing: Boolean, bleCapturing: Boolean) -> Unit,
    private val owner: LinkServiceOwner?,
    private val stopService: () -> Unit,
) {
    private val mutex = Mutex()
    private var capturePromotionRejected = false
    private var terminalNotified = false

    suspend fun onStart(capturing: Boolean, bleCapturing: Boolean = false) = mutex.withLock {
        if (terminalNotified || (capturePromotionRejected && capturing)) return@withLock
        val promotionFailure = try {
            promote(capturing, bleCapturing)
            null
        } catch (failure: SecurityException) {
            failure
        } catch (failure: IllegalStateException) {
            failure
        }
        if (promotionFailure == null) {
            owner?.onLinkServiceReady(capturing)
            return@withLock
        }
        if (!capturing) {
            terminate(promotionFailure.message ?: "Foreground service promotion was rejected")
            return@withLock
        }

        // Do not narrow while AudioRecord/capture may still be running. The
        // owner is awaited before connectedDevice promotion is attempted.
        capturePromotionRejected = true
        val message = promotionFailure.message ?: "Microphone foreground promotion was rejected"
        val serviceOwner = owner
        val captureStopFailure = try {
            serviceOwner?.stopCaptureForServiceFailure(message)
            null
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (failureToStop: Exception) {
            failureToStop
        }
        if (captureStopFailure != null || serviceOwner == null) {
            val detail = captureStopFailure?.message
                ?: "no capture owner was registered"
            terminate("$message; capture shutdown failed: $detail")
            return@withLock
        }

        val narrowingFailure = try {
            promote(false, bleCapturing)
            null
        } catch (failure: SecurityException) {
            failure
        } catch (failure: IllegalStateException) {
            failure
        }
        if (narrowingFailure != null) {
            terminate(
                "$message; connectedDevice promotion was also rejected: " +
                    (narrowingFailure.message ?: narrowingFailure.javaClass.simpleName),
            )
            return@withLock
        }
        serviceOwner.onLinkServiceReady(false)
    }

    fun onDestroy() {
        if (!terminalNotified) {
            terminalNotified = true
            owner?.onLinkServiceStopped("Link service destroyed")
        }
    }

    private fun terminate(message: String) {
        terminalNotified = true
        owner?.onLinkServiceStopped(message)
        stopService()
    }
}
