package com.dialbird.app.data.ingest

import io.ktor.client.network.sockets.ConnectTimeoutException
import io.ktor.client.network.sockets.SocketTimeoutException
import io.ktor.client.plugins.HttpRequestTimeoutException

internal actual fun platformClassifySyncNetworkError(e: Throwable): SyncStringKey? {
    var t: Throwable? = e
    while (t != null) {
        if (t is DarwinNetworkIOException && t.nsDomain == "NSURLErrorDomain") {
            when (t.nsCode) {
                -1001L -> return SyncStringKey.ERR_PROVIDER_TIMEOUT
                in -1206L..-1200L -> return SyncStringKey.ERR_PROVIDER_SSL
            }
        }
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

internal actual fun platformIsTransientSyncStreamAbort(e: Throwable): Boolean {
    var t: Throwable? = e
    while (t != null) {
        if (t is DarwinNetworkIOException && (
                (t.nsDomain == "NSURLErrorDomain" && t.nsCode == -1005L) ||
                    (t.nsDomain == "NSPOSIXErrorDomain" && (t.nsCode == 54L || t.nsCode == 32L))
                )
        ) {
            return true
        }
        val msg = t.message.orEmpty()
        if (msg.contains("connection abort", ignoreCase = true) ||
            msg.contains("Connection reset", ignoreCase = true) ||
            msg.contains("NSURLErrorNetworkConnectionLost", ignoreCase = true) ||
            msg.contains("-1005")
        ) {
            return true
        }
        t = t.cause
    }
    return false
}

internal actual fun platformPrepareTransientSyncRetry(httpClient: IptvHttpClient) = Unit
