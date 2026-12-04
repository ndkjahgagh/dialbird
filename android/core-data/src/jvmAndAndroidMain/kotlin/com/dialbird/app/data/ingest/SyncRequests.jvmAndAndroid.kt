package com.dialbird.app.data.ingest

import kotlinx.coroutines.asContextElement
import kotlinx.coroutines.withContext
import okhttp3.Call
import java.util.IdentityHashMap

private val activeSyncThreadLocal = ThreadLocal<SyncRequests?>()

internal actual fun currentThreadSyncRequests(): SyncRequests? = activeSyncThreadLocal.get()

internal actual suspend fun <T> withPlatformSyncRequestsContext(
    requests: SyncRequests,
    block: suspend () -> T,
): T = withContext(activeSyncThreadLocal.asContextElement(requests)) {
    block()
}

@Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")
actual open class SyncRequestsBase {
    private val callHandles = IdentityHashMap<Call, SyncCancelHandle>()

    fun register(call: Call) {
        val self = this as SyncRequests
        val handle = SyncCancelHandle { call.cancel() }
        synchronized(callHandles) {
            callHandles[call] = handle
        }
        try {
            self.registerCancel(handle)
        } catch (t: Throwable) {
            synchronized(callHandles) { callHandles.remove(call) }
            throw t
        }
    }

    fun unregister(call: Call) {
        val self = this as SyncRequests
        val handle = synchronized(callHandles) { callHandles.remove(call) } ?: return
        self.unregisterCancel(handle)
    }
}

@Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")
actual open class SyncRequestsCompanionBase {
    fun register(call: Call) = activeSyncThreadLocal.get()?.register(call)
    fun unregister(call: Call) = activeSyncThreadLocal.get()?.unregister(call)
}
