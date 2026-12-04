package com.dialbird.app.data.ingest

import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import javax.net.ssl.SSLException

internal actual fun platformClassifySyncNetworkError(e: Throwable): SyncStringKey? {
    var t: Throwable? = e
    while (t != null) {
        when (t) {
            is SocketTimeoutException -> return SyncStringKey.ERR_PROVIDER_TIMEOUT
            is ConnectException, is NoRouteToHostException -> return SyncStringKey.ERR_PROVIDER_CONNECT
            is UnknownHostException -> return SyncStringKey.ERR_PROVIDER_HOST
            is SSLException -> return SyncStringKey.ERR_PROVIDER_SSL
        }
        t = t.cause
    }
    return null
}
