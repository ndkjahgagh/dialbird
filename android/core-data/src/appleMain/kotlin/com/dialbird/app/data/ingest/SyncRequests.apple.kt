package com.dialbird.app.data.ingest

import kotlin.native.concurrent.ThreadLocal

@ThreadLocal
private var activeNativeSyncRequests: SyncRequests? = null

internal actual fun currentThreadSyncRequests(): SyncRequests? = activeNativeSyncRequests

internal actual suspend fun <T> withPlatformSyncRequestsContext(
    requests: SyncRequests,
    block: suspend () -> T,
): T {
    val prev = activeNativeSyncRequests
    activeNativeSyncRequests = requests
    return try {
        block()
    } finally {
        activeNativeSyncRequests = prev
    }
}

@Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")
actual open class SyncRequestsBase

@Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")
actual open class SyncRequestsCompanionBase
