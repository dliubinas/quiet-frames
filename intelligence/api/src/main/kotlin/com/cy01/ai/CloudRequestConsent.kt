package com.cy01.ai

import kotlinx.coroutines.ensureActive
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/**
 * Carries the consent snapshot of an app request down to the provider's transport.
 * The gate checks that snapshot and enqueues the call under the same lock as revocation.
 * Only the nonblocking enqueue belongs inside the gate. The transport still owns cancellation.
 */
class CloudRequestConsent(
    private val withConsent: (() -> Unit) -> Unit,
) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<CloudRequestConsent> {
        fun dispatch(context: CoroutineContext, enqueue: () -> Unit) {
            val consent = context[Key]
            val start = {
                context.ensureActive()
                enqueue()
            }
            if (consent == null) start() else consent.withConsent(start)
        }
    }
}
