package com.dialbird.app.data.ingest

import java.io.InterruptedIOException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketTimeoutException
import java.net.UnknownHostException

internal actual fun platformClassifyDispatcharrNetworkError(e: Throwable): DispatcharrProbeError {
    var t: Throwable? = e
    while (t != null) {
        when (t) {
            is SocketTimeoutException -> return DispatcharrProbeError.TIMEOUT
            is UnknownHostException, is ConnectException, is NoRouteToHostException ->
                return DispatcharrProbeError.UNREACHABLE
            is InterruptedIOException ->
                if (t.message?.contains("timeout", ignoreCase = true) == true) return DispatcharrProbeError.TIMEOUT
        }
        t = t.cause
    }
    return DispatcharrProbeError.UNREACHABLE
}

internal actual suspend fun discoverHdhrResponderHostsAsync(timeoutMs: Long): List<String> =
    platformDiscoverHdHomeRunIps(
        queryPacket = HdHomeRunClient.buildDiscoveryRequestPacket(),
        port = HdHomeRunClient.HDHR_DISCOVERY_PORT,
        timeoutMs = timeoutMs.coerceIn(400L, 3_500L),
    )
