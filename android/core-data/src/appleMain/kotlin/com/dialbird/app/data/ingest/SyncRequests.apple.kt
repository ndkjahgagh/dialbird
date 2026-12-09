package com.dialbird.app.data.ingest

import kotlinx.coroutines.ThreadContextElement
import kotlinx.coroutines.withContext
import kotlin.coroutines.CoroutineContext
import kotlin.native.concurrent.ThreadLocal

@ThreadLocal
private var activeNativeSyncRequests: SyncRequests? = null

private class NativeSyncThreadContextElement(
    private val requests: SyncRequests,
) : ThreadContextElement<SyncRequests?> {
    override val key: CoroutineContext.Key<*> get() = Key

    override fun updateThreadContext(context: CoroutineContext): SyncRequests? {
        val prev = activeNativeSyncRequests
        activeNativeSyncRequests = requests
        return prev
    }

    override fun restoreThreadContext(context: CoroutineContext, oldState: SyncRequests?) {
        activeNativeSyncRequests = oldState
    }

    companion object Key : CoroutineContext.Key<NativeSyncThreadContextElement>
}

internal actual fun currentThreadSyncRequests(): SyncRequests? = activeNativeSyncRequests

internal actual suspend fun <T> withPlatformSyncRequestsContext(
    requests: SyncRequests,
    block: suspend () -> T,
): T = withContext(NativeSyncThreadContextElement(requests)) {
    block()
}

@Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")
actual open class SyncRequestsBase

@Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")
actual open class SyncRequestsCompanionBase
