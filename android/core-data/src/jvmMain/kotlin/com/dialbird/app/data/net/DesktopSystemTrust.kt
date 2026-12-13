package com.dialbird.app.data.net

import java.net.Socket
import java.security.KeyStore
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.util.Locale
import java.util.logging.Level
import java.util.logging.Logger
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngine
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509ExtendedTrustManager
import javax.net.ssl.X509TrustManager

/**
 * Desktop OS trust integration.
 *
 * The JDK default trust manager only knows the bundled `cacerts`. On Windows, roots that exist only in the
 * Windows certificate store (enterprise or antivirus TLS-inspection roots, roots Windows pushed that the JDK
 * lacks) are exposed by SunMSCAPI as the `Windows-ROOT` KeyStore (module `jdk.crypto.mscapi`). This merges
 * both into one [X509TrustManager]: a chain is accepted when either the JDK default or the OS store trusts it.
 * When the OS store cannot be read, the failure is logged and the JDK default stays in effect.
 */
object DesktopSystemTrust {
    const val WINDOWS_ROOT_STORE_TYPE = "Windows-ROOT"
    private val log: Logger = Logger.getLogger("com.dialbird.app.tls")

    fun isWindowsOs(osName: String = System.getProperty("os.name").orEmpty()): Boolean =
        osName.lowercase(Locale.ROOT).startsWith("windows")

    /** The JDK default (cacerts / `javax.net.ssl.trustStore`) trust manager. */
    fun defaultJvmTrustManager(): X509TrustManager {
        val tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
        tmf.init(null as KeyStore?)
        return tmf.trustManagers.filterIsInstance<X509TrustManager>().first()
    }

    /**
     * Loads the Windows `ROOT` store. Returns null, with a logged warning, when SunMSCAPI is unavailable
     * (for example a jlink runtime without `jdk.crypto.mscapi`) or the store cannot be opened.
     */
    fun loadWindowsRootKeyStore(): KeyStore? = try {
        KeyStore.getInstance(WINDOWS_ROOT_STORE_TYPE).apply { load(null, null) }
    } catch (t: Throwable) {
        log.log(
            Level.WARNING,
            "Windows certificate store ($WINDOWS_ROOT_STORE_TYPE) unavailable; only the bundled JDK roots are trusted " +
                "(${t.javaClass.simpleName}: ${t.message})",
        )
        null
    }

    /** The trusted X.509 roots of the Windows `ROOT` store (empty, logged, when unavailable). */
    fun loadWindowsRootCertificates(): List<X509Certificate> {
        val ks = loadWindowsRootKeyStore() ?: return emptyList()
        return runCatching {
            val out = ArrayList<X509Certificate>()
            val aliases = ks.aliases()
            while (aliases.hasMoreElements()) {
                (ks.getCertificate(aliases.nextElement()) as? X509Certificate)?.let(out::add)
            }
            out
        }.getOrElse { t ->
            log.log(Level.WARNING, "Reading $WINDOWS_ROOT_STORE_TYPE certificates failed (${t.javaClass.simpleName})")
            emptyList()
        }
    }

    /** A trust manager backed by the Windows `ROOT` store, or null when it is unavailable or empty. */
    fun windowsRootTrustManager(): X509TrustManager? {
        val ks = loadWindowsRootKeyStore() ?: return null
        return runCatching {
            if (ks.size() == 0) {
                log.warning("$WINDOWS_ROOT_STORE_TYPE is empty; only the bundled JDK roots are trusted")
                return null
            }
            val tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
            tmf.init(ks)
            tmf.trustManagers.filterIsInstance<X509TrustManager>().firstOrNull()
        }.getOrElse { t ->
            log.log(Level.WARNING, "Building the $WINDOWS_ROOT_STORE_TYPE trust manager failed (${t.javaClass.simpleName})")
            null
        }
    }

    /**
     * The OkHttp trust configuration for this desktop process: JDK default + Windows `ROOT` on Windows.
     * Null on other desktop OSes (the JDK default is kept) or when the Windows store is unavailable.
     */
    fun platformTlsTrust(
        isWindows: Boolean = isWindowsOs(),
        osTrustManagerProvider: () -> X509TrustManager? = ::windowsRootTrustManager,
        defaultTrustManagerProvider: () -> X509TrustManager = ::defaultJvmTrustManager,
    ): PlatformTlsTrust? {
        if (!isWindows) return null
        val osTrust = osTrustManagerProvider() ?: return null
        val composite = CompositeX509TrustManager(listOf(defaultTrustManagerProvider(), osTrust))
        val ctx = SSLContext.getInstance("TLS")
        ctx.init(null, arrayOf(composite), null)
        log.info("TLS trust: JDK default roots + $WINDOWS_ROOT_STORE_TYPE (${composite.acceptedIssuers.size} issuers)")
        return PlatformTlsTrust(ctx.socketFactory, composite, "jvm+windows-root")
    }
}

/**
 * Accepts a certificate chain when any delegate accepts it (delegates are tried in order). When every
 * delegate rejects the chain, the first rejection is thrown with the others attached as suppressed.
 */
internal class CompositeX509TrustManager(delegates: List<X509TrustManager>) : X509ExtendedTrustManager() {
    private val delegates: List<X509TrustManager> = delegates.toList()

    init {
        require(this.delegates.isNotEmpty()) { "CompositeX509TrustManager needs at least one delegate" }
    }

    private val issuers: Array<X509Certificate> by lazy {
        val seen = LinkedHashSet<X509Certificate>()
        for (d in this.delegates) {
            runCatching { d.acceptedIssuers }.getOrNull()?.let { seen.addAll(it) }
        }
        seen.toTypedArray()
    }

    private inline fun firstAccepting(check: (X509TrustManager) -> Unit) {
        var firstFailure: CertificateException? = null
        for (d in delegates) {
            try {
                check(d)
                return
            } catch (e: CertificateException) {
                val first = firstFailure
                if (first == null) firstFailure = e else first.addSuppressed(e)
            }
        }
        throw firstFailure ?: CertificateException("Certificate chain not trusted")
    }

    override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) =
        firstAccepting { it.checkClientTrusted(chain, authType) }

    override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) =
        firstAccepting { it.checkServerTrusted(chain, authType) }

    override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?, socket: Socket?) =
        firstAccepting {
            if (it is X509ExtendedTrustManager) it.checkClientTrusted(chain, authType, socket) else it.checkClientTrusted(chain, authType)
        }

    override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?, socket: Socket?) =
        firstAccepting {
            if (it is X509ExtendedTrustManager) it.checkServerTrusted(chain, authType, socket) else it.checkServerTrusted(chain, authType)
        }

    override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?, engine: SSLEngine?) =
        firstAccepting {
            if (it is X509ExtendedTrustManager) it.checkClientTrusted(chain, authType, engine) else it.checkClientTrusted(chain, authType)
        }

    override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?, engine: SSLEngine?) =
        firstAccepting {
            if (it is X509ExtendedTrustManager) it.checkServerTrusted(chain, authType, engine) else it.checkServerTrusted(chain, authType)
        }

    override fun getAcceptedIssuers(): Array<X509Certificate> = issuers.clone()
}
