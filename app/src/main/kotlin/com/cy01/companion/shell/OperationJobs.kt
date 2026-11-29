package com.cy01.companion.shell

import kotlinx.coroutines.Job
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Main-dispatcher confined. Retains superseded jobs until their finally blocks finish. */
class OperationJobs {
    private val jobs = mutableSetOf<Job>()
    private val _busy = MutableStateFlow(false)
    val busy = _busy.asStateFlow()

    fun launch(scope: CoroutineScope, block: suspend CoroutineScope.() -> Unit): Job =
        track(scope.launch(block = block))

    fun track(job: Job): Job {
        jobs.add(job)
        _busy.value = true
        job.invokeOnCompletion {
            jobs.remove(job)
            _busy.value = jobs.isNotEmpty()
        }
        return job
    }

    suspend fun cancelAndJoin() {
        val pending = jobs.toList()
        pending.forEach { it.cancel() }
        pending.forEach { it.join() }
    }
}
