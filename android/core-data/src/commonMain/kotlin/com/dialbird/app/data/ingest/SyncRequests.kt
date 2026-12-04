package com.dialbird.app.data.ingest

import kotlinx.atomicfu.atomic
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.coroutines.CoroutineContext

fun interface SyncCancelHandle {
    fun cancel()
}

internal class SyncRequestsContextElement(
    val requests: SyncRequests,
) : CoroutineContext.Element {
    override val key: CoroutineContext.Key<*> get() = Key

    companion object Key : CoroutineContext.Key<SyncRequestsContextElement>
}

@Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")
expect open class SyncRequestsBase()

@Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")
expect open class SyncRequestsCompanionBase()

internal expect fun currentThreadSyncRequests(): SyncRequests?

internal expect suspend fun <T> withPlatformSyncRequestsContext(
    requests: SyncRequests,
    block: suspend () -> T,
): T

/** Owns network/stream cancellation for one refresh across coroutines, OkHttp, and Ktor. */
class SyncRequests : SyncRequestsBase() {
    private val lock = SynchronizedObject()
    private val hooks = LinkedHashSet<SyncCancelHandle>()
    private val cancelled = atomic(false)

    fun registerCancel(handle: SyncCancelHandle) {
        synchronized(lock) {
            checkActive()
            hooks.add(handle)
        }
    }

    fun unregisterCancel(handle: SyncCancelHandle) {
        synchronized(lock) {
            hooks.remove(handle)
        }
    }

    internal fun cancel() {
        val snapshot = synchronized(lock) {
            cancelled.value = true
            hooks.toList().also { hooks.clear() }
        }
        for (h in snapshot) {
            runCatching { h.cancel() }
        }
    }

    fun checkActive() {
        if (cancelled.value) throw CancellationException("Sync cancelled")
    }

    companion object : SyncRequestsCompanionBase() {
        fun currentOrNull(): SyncRequests? = currentThreadSyncRequests()

        suspend fun currentSuspendOrNull(): SyncRequests? =
            currentCoroutineContext()[SyncRequestsContextElement]?.requests ?: currentThreadSyncRequests()

        fun checkActive() = currentThreadSyncRequests()?.checkActive()

        suspend fun checkActiveSuspend() {
            currentCoroutineContext().ensureActive()
            currentSuspendOrNull()?.checkActive()
        }

        fun registerCancel(handle: SyncCancelHandle) = currentThreadSyncRequests()?.registerCancel(handle)

        fun unregisterCancel(handle: SyncCancelHandle) = currentThreadSyncRequests()?.unregisterCancel(handle)

        suspend fun <T> run(block: suspend () -> T): T = coroutineScope {
            val requests = SyncRequests()
            val watcher = launch(Dispatchers.IO, start = CoroutineStart.UNDISPATCHED) {
                try {
                    awaitCancellation()
                } finally {
                    requests.cancel()
                }
            }
            try {
                withContext(Dispatchers.IO + SyncRequestsContextElement(requests)) {
                    withPlatformSyncRequestsContext(requests, block)
                }
            } finally {
                watcher.cancel()
            }
        }
    }
}

object IngestRegexes {
    val MATCHUP_HINT_RE = Regex("""(?:@|\b(?:VS\.?|AT|V\.?)\b)""", RegexOption.IGNORE_CASE)
    val CR_LF_RE = Regex("""[\r\n]+""")
    val YEAR_HINT_RE = Regex("""\b(19\d{2}|20\d{2})\b""")
}
