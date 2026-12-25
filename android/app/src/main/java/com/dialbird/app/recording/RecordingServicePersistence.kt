package com.dialbird.app.recording

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionException
import java.util.concurrent.ExecutorService
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

private val smbFinalizeThreadCounter = AtomicInteger(1)

internal val smbFinalizeExecutor: ExecutorService by lazy {
    ThreadPoolExecutor(
        2,
        4,
        30L,
        TimeUnit.SECONDS,
        ArrayBlockingQueue(8),
        { runnable ->
            Thread(runnable, "dialbird-dvr-smb-fin-${smbFinalizeThreadCounter.getAndIncrement()}").apply {
                isDaemon = true
            }
        },
        ThreadPoolExecutor.AbortPolicy(),
    ).apply {
        allowCoreThreadTimeOut(true)
    }
}

internal fun tryFinalizeStopOnceImpl(
    stopFinalized: AtomicBoolean,
    onStopForeground: () -> Unit,
    onStopSelf: () -> Unit,
): Boolean {
    if (!stopFinalized.compareAndSet(false, true)) return false
    onStopForeground()
    onStopSelf()
    return true
}

internal suspend fun <T> runBoundedBlockingImpl(
    timeoutMs: Long,
    executor: ExecutorService,
    block: () -> T,
): RecordingService.Companion.BoundedOutcome<T> {
    if (timeoutMs <= 0L) return RecordingService.Companion.BoundedOutcome.TimedOut
    val future = CompletableFuture<T>()
    try {
        executor.execute {
            try {
                future.complete(block())
            } catch (t: Throwable) {
                future.completeExceptionally(t)
            }
        }
    } catch (_: RejectedExecutionException) {
        return RecordingService.Companion.BoundedOutcome.TimedOut
    }
    val result = withTimeoutOrNull(timeoutMs) {
        suspendCancellableCoroutine<RecordingService.Companion.BoundedOutcome<T>> { cont ->
            cont.invokeOnCancellation { future.cancel(true) }
            future.whenComplete { value, err ->
                if (cont.isActive) {
                    if (err == null) {
                        cont.resumeWith(Result.success(RecordingService.Companion.BoundedOutcome.Completed(value)))
                    } else {
                        val cause = (err as? CompletionException)?.cause ?: err
                        cont.resumeWith(Result.failure(cause))
                    }
                }
            }
        }
    }
    if (result == null) {
        future.cancel(true)
        return RecordingService.Companion.BoundedOutcome.TimedOut
    }
    return result
}

internal suspend fun persistPathWithRetryImpl(
    maxAttempts: Int,
    retryDelayMs: Long,
    write: suspend () -> Int,
): Boolean {
    val attempts = maxAttempts.coerceAtLeast(1)
    for (attempt in 1..attempts) {
        val rows = try {
            write()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            0
        }
        if (rows > 0) return true
        if (attempt < attempts && retryDelayMs > 0L) {
            delay(retryDelayMs * attempt)
        }
    }
    return false
}

internal fun persistExternalDestinationSyncImpl(
    timeoutMs: Long,
    maxAttempts: Int,
    retryDelayMs: Long,
    write: suspend () -> Int,
): Boolean {
    return try {
        runBlocking(Dispatchers.IO) {
            withTimeoutOrNull(timeoutMs.coerceAtLeast(1L)) {
                persistPathWithRetryImpl(
                    maxAttempts = maxAttempts,
                    retryDelayMs = retryDelayMs,
                    write = write,
                )
            } ?: false
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: InterruptedException) {
        Thread.currentThread().interrupt()
        throw CancellationException("External destination persistence interrupted").apply { initCause(e) }
    }
}

internal suspend fun persistFinalRecordingStateImpl(
    maxAttempts: Int,
    retryDelayMs: Long,
    runInTransaction: suspend (suspend () -> Unit) -> Unit,
    persistSmbPath: suspend () -> Int,
    persistSafUri: suspend () -> Int,
    persistCaptureMetadata: suspend () -> Int,
    transitionStatus: suspend () -> Int,
    requireExternalPathPersisted: Boolean,
): Boolean {
    val attempts = maxAttempts.coerceAtLeast(1)
    for (attempt in 1..attempts) {
        val committed = try {
            runInTransaction {
                val smbRows = persistSmbPath()
                val safRows = persistSafUri()
                if (requireExternalPathPersisted && (smbRows <= 0 || safRows <= 0)) {
                    throw IllegalStateException("External recording destination path could not be persisted")
                }
                val metaRows = persistCaptureMetadata()
                val statusRows = transitionStatus()
                if (metaRows <= 0 || statusRows <= 0) {
                    throw IllegalStateException("Final recording status transition affected 0 rows (meta=$metaRows, status=$statusRows)")
                }
            }
            true
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            false
        }
        if (committed) return true
        if (attempt < attempts && retryDelayMs > 0L) {
            delay(retryDelayMs * attempt)
        }
    }
    return false
}

internal fun <T> runBoundedFailoverStepImpl(
    parentScope: CoroutineScope,
    dispatcher: CoroutineDispatcher,
    timeoutMs: Long,
    isCancelled: () -> Boolean,
    onJobCreated: (Job) -> Unit,
    onJobCleared: (Job) -> Unit,
    block: suspend () -> T,
): T? {
    if (isCancelled() || !parentScope.isActive) {
        throw CancellationException("Recording failover cancelled")
    }
    val job = parentScope.async(dispatcher) {
        block()
    }
    onJobCreated(job)
    if (isCancelled() || !parentScope.isActive) {
        job.cancel()
        onJobCleared(job)
        throw CancellationException("Recording failover cancelled")
    }
    return try {
        runBlocking {
            withTimeoutOrNull(timeoutMs.coerceAtLeast(1L)) {
                job.await()
            }.also { result ->
                if (result == null && job.isActive) job.cancel()
            }
        }
    } catch (e: CancellationException) {
        job.cancel()
        throw e
    } catch (e: InterruptedException) {
        job.cancel()
        Thread.currentThread().interrupt()
        throw CancellationException("Recording failover interrupted").apply { initCause(e) }
    } catch (_: Exception) {
        null
    } finally {
        onJobCleared(job)
    }
}

internal fun rollbackRecordingQuotaBoundedImpl(
    timeoutMs: Long,
    dispatcher: CoroutineDispatcher,
    transferOnMain: () -> Boolean,
): Boolean {
    return try {
        runBlocking(Dispatchers.Default) {
            withContext(NonCancellable) {
                withTimeoutOrNull(timeoutMs.coerceAtLeast(1L)) {
                    withContext(dispatcher) {
                        transferOnMain()
                    }
                } ?: false
            }
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: InterruptedException) {
        Thread.currentThread().interrupt()
        false
    } catch (_: Exception) {
        false
    }
}

internal suspend fun awaitFinalizationsWithinGraceImpl(
    finalizations: List<CompletableDeferred<Unit>>,
    graceMs: Long,
): Boolean {
    if (finalizations.isEmpty()) return true
    return withTimeoutOrNull(graceMs.coerceAtLeast(1L)) {
        finalizations.awaitAll()
        true
    } ?: false
}
