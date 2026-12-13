package com.dialbird.app.data.ingest

import io.ktor.client.network.sockets.ConnectTimeoutException
import io.ktor.client.network.sockets.SocketTimeoutException
import io.ktor.client.plugins.HttpRequestTimeoutException

internal actual fun platformClassifyDispatcharrNetworkError(e: Throwable): DispatcharrProbeError {
    var t: Throwable? = e
    while (t != null) {
        if (t is DarwinNetworkIOException && t.nsDomain == "NSURLErrorDomain" && t.nsCode == -1001L) {
            return DispatcharrProbeError.TIMEOUT
        }
        if (t is HttpRequestTimeoutException ||
            t is ConnectTimeoutException ||
            t is SocketTimeoutException ||
            t.message?.contains("timed out", ignoreCase = true) == true ||
            t.message?.contains("timeout", ignoreCase = true) == true
        ) {
            return DispatcharrProbeError.TIMEOUT
        }
        t = t.cause
    }
    return DispatcharrProbeError.UNREACHABLE
}

internal actual suspend fun discoverHdhrResponderHostsAsync(timeoutMs: Long): List<String> =
    HdHomeRunClient().discoverLanTunersAsync(timeoutMs).map { it.host }

@Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")
actual open class DispatcharrClientBase actual constructor()
