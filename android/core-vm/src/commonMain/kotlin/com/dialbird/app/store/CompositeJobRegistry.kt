package com.dialbird.app.store

import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext

/**
 * Thread-safe lifecycle registry for all keyed and ad-hoc store coroutines (`P1-20`).
 *
 * Keyed jobs (`replace`) cancel any previous job under the same key atomically before storing the
 * replacement; ad-hoc jobs (`track`) remove themselves on completion; [cancelAll] guarantees
 * deterministic teardown in `DialbirdStore.onCleared()` with zero leaked background coroutines.
 */
internal class CompositeJobRegistry {
    private val lock = SynchronizedObject()
    private val keyed = HashMap<String, Job>()
    private val tracked = LinkedHashSet<Job>()
    private var cleared = false

    // H35: Prevent uncaught exceptions in background store jobs on SupervisorJob scopes from terminating the process.
    private val defaultExceptionHandler = CoroutineExceptionHandler { _, throwable ->
        println("DialbirdStore background coroutine error: ${throwable::class.simpleName}: ${throwable.message}")
    }

    private fun withDefaultHandler(context: CoroutineContext): CoroutineContext =
        if (context[CoroutineExceptionHandler] == null) defaultExceptionHandler + context else context

    fun get(key: String): Job? = synchronized(lock) { keyed[key] }

    fun isActive(key: String): Boolean = synchronized(lock) { keyed[key]?.isActive == true }

    fun replace(key: String, job: Job?): Job? {
        var prev: Job? = null
        var cancelIncoming = false
        synchronized(lock) {
            prev = keyed.remove(key)
            if (cleared) {
                cancelIncoming = job != null
            } else {
                cancelIncoming = false
                if (job != null) {
                    keyed[key] = job
                }
            }
        }
        prev?.cancel()
        if (cancelIncoming) {
            job?.cancel()
        } else if (job != null) {
            job.invokeOnCompletion {
                synchronized(lock) {
                    if (keyed[key] === job) keyed.remove(key)
                }
            }
        }
        return job
    }

    fun launchKeyed(
        scope: CoroutineScope,
        key: String,
        context: CoroutineContext = EmptyCoroutineContext,
        block: suspend CoroutineScope.() -> Unit,
    ): Job {
        val job = scope.launch(context = withDefaultHandler(context), start = CoroutineStart.LAZY, block = block)
        replace(key, job)
        if (!isCleared()) {
            job.start()
        }
        return job
    }

    fun cancel(key: String) {
        val prev = synchronized(lock) { keyed.remove(key) }
        prev?.cancel()
    }

    fun track(job: Job): Job {
        val cancelNow = synchronized(lock) {
            if (cleared) {
                true
            } else {
                tracked.add(job)
                false
            }
        }
        if (cancelNow) {
            job.cancel()
        } else {
            job.invokeOnCompletion {
                synchronized(lock) { tracked.remove(job) }
            }
        }
        return job
    }

    fun launchTracked(
        scope: CoroutineScope,
        context: CoroutineContext = EmptyCoroutineContext,
        block: suspend CoroutineScope.() -> Unit,
    ): Job {
        val job = scope.launch(context = withDefaultHandler(context), start = CoroutineStart.LAZY, block = block)
        track(job)
        if (!isCleared()) {
            job.start()
        }
        return job
    }

    fun activeTrackedSnapshot(): List<Job> = synchronized(lock) {
        tracked.filter { it.isActive }
    }

    fun isCleared(): Boolean = synchronized(lock) { cleared }

    fun cancelAll() {
        val toCancel = synchronized(lock) {
            cleared = true
            val all = ArrayList<Job>(keyed.size + tracked.size)
            all.addAll(keyed.values)
            all.addAll(tracked)
            keyed.clear()
            tracked.clear()
            all
        }
        for (job in toCancel) {
            job.cancel()
        }
    }
}
