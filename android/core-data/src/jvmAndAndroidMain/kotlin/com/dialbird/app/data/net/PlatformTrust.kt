package com.dialbird.app.data.net

import okhttp3.OkHttpClient
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.X509TrustManager

/** A TLS trust configuration that replaces OkHttp's JDK-default trust on platforms that need OS roots. */
class PlatformTlsTrust(
    val sslSocketFactory: SSLSocketFactory,
    val trustManager: X509TrustManager,
    /** Short, secret-free label for diagnostics (for example `jvm+windows-root`). */
    val description: String,
)

/**
 * Android: null, because the platform trust manager already honours the system store (and the app's
 * network security config). Desktop JVM: the JDK `cacerts` merged with the OS trust store where the
 * JDK default does not already include it (Windows `Windows-ROOT`).
 */
internal expect fun loadPlatformTlsTrust(): PlatformTlsTrust?

/**
 * Process-wide OS trust for every Dialbird OkHttp client that talks to providers (sync, EPG, artwork,
 * recording, playback proxy). Pinned clients (LAN clone/pairing) keep their own trust managers.
 */
object PlatformTrust {
    /** Resolved once; null keeps OkHttp's platform default. */
    val current: PlatformTlsTrust? by lazy { runCatching { loadPlatformTlsTrust() }.getOrNull() }

    /** Installs [current] on [builder] when the platform provides one; otherwise leaves it unchanged. */
    fun applyTo(builder: OkHttpClient.Builder): OkHttpClient.Builder {
        val trust = current ?: return builder
        return builder.sslSocketFactory(trust.sslSocketFactory, trust.trustManager)
    }
}
