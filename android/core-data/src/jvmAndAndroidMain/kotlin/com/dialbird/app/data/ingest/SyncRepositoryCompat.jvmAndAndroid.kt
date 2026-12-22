package com.dialbird.app.data.ingest

import okhttp3.internal.http2.ConnectionShutdownException
import okhttp3.internal.http2.StreamResetException
import java.io.EOFException
import java.net.BindException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.ProtocolException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import javax.net.ssl.SSLException

internal actual fun platformClassifySyncNetworkError(e: Throwable): SyncStringKey? {
    var t: Throwable? = e
    while (t != null) {
        if (t is java.io.InterruptedIOException && t.message.equals("timeout", ignoreCase = true)) {
            return SyncStringKey.ERR_PROVIDER_TIMEOUT
        }
        when (t) {
            is SocketTimeoutException -> return SyncStringKey.ERR_PROVIDER_TIMEOUT
            is ConnectException, is NoRouteToHostException -> return SyncStringKey.ERR_PROVIDER_CONNECT
            is UnknownHostException -> return SyncStringKey.ERR_PROVIDER_HOST
            is SSLException -> return SyncStringKey.ERR_PROVIDER_SSL
            is SocketException -> return SyncStringKey.ERR_PROVIDER_CONNECT
        }
        t = t.cause
    }
    return null
}

internal actual fun platformIsTransientSyncStreamAbort(e: Throwable): Boolean {
    var t: Throwable? = e
    var hops = 0
    while (t != null && hops < 32) {
        if (t is java.io.InterruptedIOException && t.message.equals("timeout", ignoreCase = true)) return false
        when (t) {
            is SSLException,
            is UnknownHostException,
            is ConnectException,
            is NoRouteToHostException,
            is BindException,
            is CredentialTransportException,
            is XmltvLimitExceededException -> return false
        }
        t = t.cause
        hops++
    }
    t = e
    hops = 0
    while (t != null && hops < 32) {
        when (t) {
            is ConnectionShutdownException,
            is StreamResetException,
            is SocketException,
            is EOFException -> return true
            is ProtocolException -> {
                if (t.message.orEmpty().contains("unexpected end of stream", ignoreCase = true)) {
                    return true
                }
            }
        }
        t = t.cause
        hops++
    }
    return false
}

internal actual fun platformPrepareTransientSyncRetry(httpClient: IptvHttpClient) {
    runCatching { httpClient.client.connectionPool.evictAll() }
}
