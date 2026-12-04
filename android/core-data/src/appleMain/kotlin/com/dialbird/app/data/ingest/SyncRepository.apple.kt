package com.dialbird.app.data.ingest

import io.ktor.client.network.sockets.ConnectTimeoutException
import io.ktor.client.network.sockets.SocketTimeoutException
import io.ktor.client.plugins.HttpRequestTimeoutException

internal actual fun platformClassifySyncNetworkError(e: Throwable): SyncStringKey? {
    var t: Throwable? = e
    while (t != null) {
        if (t is HttpRequestTimeoutException ||
            t is ConnectTimeoutException ||
            t is SocketTimeoutException ||
            t.message?.contains("timed out", ignoreCase = true) == true ||
            t.message?.contains("timeout", ignoreCase = true) == true
        ) {
            return SyncStringKey.ERR_PROVIDER_TIMEOUT
        }
        val msg = t.message.orEmpty()
        if (msg.contains("SSL", ignoreCase = true) ||
            msg.contains("TLS", ignoreCase = true) ||
            msg.contains("certificate", ignoreCase = true) ||
            msg.contains("NSURLErrorServerCertificate", ignoreCase = true)
        ) {
            return SyncStringKey.ERR_PROVIDER_SSL
        }
        t = t.cause
    }
    return null
}
