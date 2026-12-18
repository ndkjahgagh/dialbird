package com.dialbird.app.data.ingest

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.withContext
import kotlin.coroutines.CoroutineContext
import kotlin.native.concurrent.ThreadLocal

@ThreadLocal
private var activeNativeSyncRequests: SyncRequests? = null

private class NativeSyncBindingDispatcher(
    private val delegate: CoroutineDispatcher,
    private val requests: SyncRequests,
) : CoroutineDispatcher() {
    override fun isDispatchNeeded(context: CoroutineContext): Boolean = true

    override fun dispatch(context: CoroutineContext, block: Runnable) {
        delegate.dispatch(
            context,
            Runnable {
                val prev = activeNativeSyncRequests
                activeNativeSyncRequests = requests
                try {
                    block.run()
                } finally {
                    activeNativeSyncRequests = prev
                }
            },
        )
    }
}

internal actual fun currentThreadSyncRequests(): SyncRequests? = activeNativeSyncRequests

internal actual suspend fun <T> withPlatformSyncRequestsContext(
    requests: SyncRequests,
    block: suspend () -> T,
): T = withContext(NativeSyncBindingDispatcher(Dispatchers.IO, requests)) {
    block()
}

@Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")
actual open class SyncRequestsBase

@Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")
actual open class SyncRequestsCompanionBase
