package com.dialbird.app.data.ingest

import com.dialbird.app.data.config.StreamUrlResolver
import okhttp3.Interceptor
import java.io.IOException

@Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")
actual open class LanArtworkOriginPolicyBase {
    /** Network interceptor preserving LAN-pinned artwork SSRF confinement on OkHttp. */
    fun hopGuardNetworkInterceptor(): Interceptor = Interceptor { chain ->
        val req = chain.request()
        val pin = req.tag(LanArtworkOriginPolicy.Pin::class.java)
        val peerAddr = chain.connection()?.socket()?.inetAddress
        if (pin != null && peerAddr != null &&
            !LanArtworkOriginPolicy.isHopAllowed(pin, req.url.host, req.url.port, StreamUrlResolver.isPrivateLanAddress(peerAddr))
        ) {
            runCatching { chain.connection()?.socket()?.close() }
            throw IOException("Blocked LAN artwork redirect to a different private LAN host")
        }
        chain.proceed(req)
    }
}
