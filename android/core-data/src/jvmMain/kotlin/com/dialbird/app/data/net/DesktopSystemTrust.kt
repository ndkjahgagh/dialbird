package com.dialbird.app.data.net

import com.dialbird.app.data.desktop.DesktopOs
import com.dialbird.app.data.desktop.detectDesktopOs
import com.sun.jna.platform.win32.Crypt32
import java.net.Socket
import java.security.KeyStore
import java.security.MessageDigest
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.util.Locale
import java.util.logging.Level
import java.util.logging.Logger
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngine
import javax.net.ssl.SSLSocket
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
    const val WINDOWS_DISALLOWED_STORE_NAME = "Disallowed"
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
     * Loads SHA-256 thumbprints of certificates explicitly distrusted by Windows via Win32 CryptoAPI
     * (`CertOpenSystemStore(null, "Disallowed")`), because JDK 17 SunMSCAPI only exposes `Windows-MY`
     * and `Windows-ROOT`. The current-user logical `Disallowed` store includes LocalMachine physical
     * disallowed entries on Windows.
     *
     * Returns `null` when the store cannot be read (so callers can fail closed), distinct from an
     * empty set when enumeration succeeds with zero disallowed certificates.
     */
    fun loadWindowsDisallowedThumbprints(): Set<String>? = tryLoadWindowsDisallowedThumbprints()

    /** Null means the OS store could not be read. An empty set is a successful empty enumeration. */
    internal fun tryLoadWindowsDisallowedThumbprints(): Set<String>? {
        if (!isWindowsOs()) return null
        val handle = runCatching {
            Crypt32.INSTANCE.CertOpenSystemStore(null, WINDOWS_DISALLOWED_STORE_NAME)
        }.getOrElse { t ->
            log.log(Level.WARNING, "Opening Windows $WINDOWS_DISALLOWED_STORE_NAME certificate store failed (${t.javaClass.simpleName})")
            return null
        }
        if (handle == null) {
            log.warning("Windows $WINDOWS_DISALLOWED_STORE_NAME certificate store returned null handle")
            return null
        }
        return try {
            val out = LinkedHashSet<String>()
            var ctx = Crypt32.INSTANCE.CertEnumCertificatesInStore(handle, null)
            while (ctx != null) {
                val encodedPtr = ctx.pbCertEncoded
                val encodedLen = ctx.cbCertEncoded
                if (encodedPtr != null && encodedLen > 0) {
                    out.add(sha256Hex(encodedPtr.getByteArray(0, encodedLen)))
                }
                ctx = Crypt32.INSTANCE.CertEnumCertificatesInStore(handle, ctx.pointer)
            }
            // CertEnumCertificatesInStore terminates with CRYPT_E_NOT_FOUND or ERROR_NO_MORE_FILES.
            val code = com.sun.jna.Native.getLastError()
            if (code == 0x80092004.toInt() || code == 18) out else null
        } catch (t: Throwable) {
            log.log(Level.WARNING, "Enumerating Windows $WINDOWS_DISALLOWED_STORE_NAME certificate store failed (${t.javaClass.simpleName})")
            null
        } finally {
            runCatching { Crypt32.INSTANCE.CertCloseStore(handle, 0) }
        }
    }

    internal fun sha256Hex(der: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(der)
            .joinToString("") { "%02x".format(it) }

    internal fun certSha256Hex(cert: X509Certificate): String = sha256Hex(cert.encoded)

    /**
     * Rebuilds [delegate] as an in-memory trust manager omitting any accepted issuer whose SHA-256
     * thumbprint appears in [disallowed]. This guarantees that `[leaf, intermediate]` chains whose
     * root CA is omitted on the wire cannot still build a valid PKIX path to a Windows-disallowed
     * root bundled in JDK `cacerts`. Fails closed to [RejectAllX509TrustManager] if filtering fails.
     */
    internal fun filterDisallowedTrustManager(
        delegate: X509TrustManager,
        disallowed: Set<String>,
        label: String,
    ): X509TrustManager {
        if (disallowed.isEmpty()) return delegate
        val issuers = runCatching { delegate.acceptedIssuers }.getOrElse { t ->
            log.log(
                Level.WARNING,
                "Reading accepted issuers for $label trust manager failed (${t.javaClass.simpleName}); failing closed",
            )
            return RejectAllX509TrustManager
        }
        if (issuers.isEmpty()) return delegate
        val allowed = runCatching {
            issuers.filter { certSha256Hex(it) !in disallowed }
        }.getOrElse { t ->
            log.log(
                Level.WARNING,
                "Hashing accepted issuers for $label trust manager failed (${t.javaClass.simpleName}); failing closed",
            )
            return RejectAllX509TrustManager
        }
        if (allowed.size == issuers.size) return delegate
        if (allowed.isEmpty()) return RejectAllX509TrustManager
        return runCatching {
            val ks = KeyStore.getInstance(KeyStore.getDefaultType()).apply { load(null, null) }
            allowed.forEachIndexed { idx, cert ->
                ks.setCertificateEntry("allowed-$idx", cert)
            }
            val tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
            tmf.init(ks)
            tmf.trustManagers.filterIsInstance<X509TrustManager>().first()
        }.getOrElse { t ->
            log.log(
                Level.WARNING,
                "Building filtered $label trust manager failed (${t.javaClass.simpleName}); failing closed",
            )
            RejectAllX509TrustManager
        }
    }

    /**
     * The OkHttp trust configuration for this desktop process: JDK default + Windows `ROOT` on Windows,
     * rejecting any chain containing or anchored at a certificate present in Windows `Windows-DISALLOWED`.
     * Fails closed when the Windows `Disallowed` store cannot be read or filtered, and still filters
     * JDK `cacerts` against `Disallowed` even when `Windows-ROOT` is empty or unavailable.
     * Linux and macOS use the same validated CA bundle as native playback, including macOS Deny rules.
     */
    fun platformTlsTrust(
        isWindows: Boolean = isWindowsOs(),
        osTrustManagerProvider: () -> X509TrustManager? = ::windowsRootTrustManager,
        defaultTrustManagerProvider: () -> X509TrustManager = ::defaultJvmTrustManager,
        disallowedThumbprintsProvider: () -> Set<String>? = { if (isWindowsOs()) loadWindowsDisallowedThumbprints() else emptySet() },
    ): PlatformTlsTrust? {
        if (!isWindows) {
            val os = detectDesktopOs()
            if (os == DesktopOs.WINDOWS) return null
            return buildMergedTlsTrust(os = os, defaultTrustManagerProvider = defaultTrustManagerProvider)
        }
        val rawDisallowed = runCatching { disallowedThumbprintsProvider() }.getOrElse { t ->
            log.log(
                Level.WARNING,
                "Reading Windows $WINDOWS_DISALLOWED_STORE_NAME certificate store threw (${t.javaClass.simpleName}); failing closed",
            )
            null
        }
        if (rawDisallowed == null) {
            log.warning("Windows $WINDOWS_DISALLOWED_STORE_NAME certificate store could not be read; failing closed")
            val ctx = SSLContext.getInstance("TLS")
            ctx.init(null, arrayOf(RejectAllX509TrustManager), null)
            return PlatformTlsTrust(ctx.socketFactory, RejectAllX509TrustManager, "windows-disallowed-fail-closed")
        }
        val disallowed = if (rawDisallowed.isEmpty()) {
            emptySet()
        } else {
            rawDisallowed.map { it.replace(":", "").replace(" ", "").trim().lowercase(Locale.ROOT) }
                .filter { it.isNotEmpty() }
                .toSet()
        }
        val osTrust = osTrustManagerProvider()
        if (osTrust == null && disallowed.isEmpty()) return null
        val defaultTrust = filterDisallowedTrustManager(defaultTrustManagerProvider(), disallowed, "JDK default")
        val delegates = if (osTrust != null) {
            val filteredOsTrust = filterDisallowedTrustManager(osTrust, disallowed, WINDOWS_ROOT_STORE_TYPE)
            listOf(defaultTrust, filteredOsTrust)
        } else {
            listOf(defaultTrust)
        }
        val composite = CompositeX509TrustManager(
            delegates = delegates,
            disallowedSha256Hex = disallowed,
        )
        val ctx = SSLContext.getInstance("TLS")
        ctx.init(null, arrayOf(composite), null)
        val desc = if (osTrust != null) "jvm+windows-root" else "jvm+windows-disallowed"
        log.info("TLS trust: $desc (${composite.acceptedIssuers.size} issuers, ${disallowed.size} disallowed)")
        return PlatformTlsTrust(ctx.socketFactory, composite, desc)
    }

    fun buildMergedTlsTrust(
        os: DesktopOs = detectDesktopOs(),
        osCertsProvider: ((DesktopOs) -> List<X509Certificate>)? = null,
        defaultTrustManagerProvider: () -> X509TrustManager = DesktopSystemTrust::defaultJvmTrustManager,
        windowsPlatformTrustProvider: () -> PlatformTlsTrust? = { platformTlsTrust(isWindows = true) },
        macTrustPolicyProvider: (() -> DesktopCaBundleExporter.MacOsTrustPolicy?)? = null,
    ): PlatformTlsTrust? {
        if (os == DesktopOs.WINDOWS) {
            return windowsPlatformTrustProvider()
        }
        val jvmTm = defaultTrustManagerProvider()
        val jvmCerts = runCatching { jvmTm.acceptedIssuers.toList() }.getOrElse { emptyList() }
        val mergedBundle = if (osCertsProvider == null) {
            DesktopCaBundleExporter.loadValidatedMergedCaCertificates(
                os = os,
                trustManagerCertsProvider = { jvmCerts },
                macTrustPolicyProvider = macTrustPolicyProvider,
            )
        } else {
            val providedOsCerts = runCatching { osCertsProvider(os) }.getOrElse { t ->
                log.log(Level.WARNING, "Desktop TLS trust: failed loading OS CA certs for $os (${t.javaClass.simpleName})")
                emptyList()
            }
            DesktopCaBundleExporter.loadValidatedMergedCaCertificates(
                os = os,
                trustManagerCertsProvider = { jvmCerts },
                windowsRootCertsProvider = { providedOsCerts },
                macKeychainCertsProvider = { providedOsCerts },
                linuxCaCertsProvider = { providedOsCerts },
                macTrustPolicyProvider = macTrustPolicyProvider
                    ?: if (os == DesktopOs.MACOS) ({ DesktopCaBundleExporter.loadMacOsTrustPolicy() }) else null,
            )
        }
        val macPolicy = mergedBundle.macOsTrustPolicy
        val hasMacDenies = macPolicy?.hasDenyRules == true
        if (mergedBundle.osCertificateCount == 0 && !hasMacDenies) return null

        val effectiveTm: X509TrustManager = if (mergedBundle.certificates.isEmpty()) {
            if (!hasMacDenies) return null
            // Fail closed when a macOS Deny policy removed every candidate trust anchor.
            RejectAllX509TrustManager
        } else {
            val ks = KeyStore.getInstance(KeyStore.getDefaultType()).apply { load(null, null) }
            mergedBundle.certificates.forEachIndexed { idx, cert ->
                ks.setCertificateEntry("dialbird-ca-$idx", cert)
            }
            val tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply {
                init(ks)
            }
            val baseTm = tmf.trustManagers.filterIsInstance<X509TrustManager>().firstOrNull() ?: return null
            if (hasMacDenies) {
                DenyEnforcingX509TrustManager(baseTm, macPolicy)
            } else {
                baseTm
            }
        }
        val sslContext = SSLContext.getInstance("TLS").apply {
            init(null, arrayOf(effectiveTm), null)
        }
        val desc = "jvm+os-ca-${os.name.lowercase(Locale.ROOT)}"
        log.info("Desktop TLS trust: $desc (${effectiveTm.acceptedIssuers.size} issuers)")
        return PlatformTlsTrust(sslContext.socketFactory, effectiveTm, desc)
    }

    private class DenyEnforcingX509TrustManager(
        private val delegate: X509TrustManager,
        private val macOsTrustPolicy: DesktopCaBundleExporter.MacOsTrustPolicy,
    ) : X509ExtendedTrustManager() {
        private fun checkChainNotDenied(chain: Array<out X509Certificate>?) {
            if (chain == null) return
            for (cert in chain) {
                if (macOsTrustPolicy.isDenied(cert)) {
                    throw CertificateException("Certificate is explicitly denied by macOS Keychain trust settings")
                }
            }
        }

        override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {
            checkChainNotDenied(chain)
            delegate.checkClientTrusted(chain, authType)
        }

        override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
            checkChainNotDenied(chain)
            delegate.checkServerTrusted(chain, authType)
        }

        override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?, socket: Socket?) {
            checkChainNotDenied(chain)
            if (delegate is X509ExtendedTrustManager) delegate.checkClientTrusted(chain, authType, socket)
            else delegate.checkClientTrusted(chain, authType)
        }

        override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?, socket: Socket?) {
            checkChainNotDenied(chain)
            if (delegate is X509ExtendedTrustManager) delegate.checkServerTrusted(chain, authType, socket)
            else delegate.checkServerTrusted(chain, authType)
        }

        override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?, engine: SSLEngine?) {
            checkChainNotDenied(chain)
            if (delegate is X509ExtendedTrustManager) delegate.checkClientTrusted(chain, authType, engine)
            else delegate.checkClientTrusted(chain, authType)
        }

        override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?, engine: SSLEngine?) {
            checkChainNotDenied(chain)
            if (delegate is X509ExtendedTrustManager) delegate.checkServerTrusted(chain, authType, engine)
            else delegate.checkServerTrusted(chain, authType)
        }

        override fun getAcceptedIssuers(): Array<X509Certificate> = delegate.acceptedIssuers
    }
}

private object RejectAllX509TrustManager : X509ExtendedTrustManager() {
    private fun reject(): Nothing = throw CertificateException("No allowed trust anchors remain")
    override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) = reject()
    override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) = reject()
    override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?, socket: Socket?) = reject()
    override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?, socket: Socket?) = reject()
    override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?, engine: SSLEngine?) = reject()
    override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?, engine: SSLEngine?) = reject()
    override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
}

/**
 * Accepts a certificate chain when any delegate accepts it (delegates are tried in order) and no
 * certificate in the chain is explicitly distrusted in [disallowedSha256Hex]. When every delegate
 * rejects the chain, the first rejection is thrown with the others attached as suppressed.
 */
internal class CompositeX509TrustManager(
    delegates: List<X509TrustManager>,
    private val disallowedSha256Hex: Set<String> = emptySet(),
) : X509ExtendedTrustManager() {
    private val delegates: List<X509TrustManager> = delegates.toList()

    init {
        require(this.delegates.isNotEmpty()) { "CompositeX509TrustManager needs at least one delegate" }
    }

    private val issuers: Array<X509Certificate> by lazy {
        val seen = LinkedHashSet<X509Certificate>()
        for (d in this.delegates) {
            runCatching { d.acceptedIssuers }.getOrNull()?.forEach { cert ->
                if (disallowedSha256Hex.isEmpty() || DesktopSystemTrust.certSha256Hex(cert) !in disallowedSha256Hex) {
                    seen.add(cert)
                }
            }
        }
        seen.toTypedArray()
    }

    private fun rejectIfDisallowed(chain: Array<out X509Certificate>?) {
        if (disallowedSha256Hex.isEmpty() || chain.isNullOrEmpty()) return
        for (cert in chain) {
            if (DesktopSystemTrust.certSha256Hex(cert) in disallowedSha256Hex) {
                throw CertificateException("Certificate is explicitly distrusted by OS store: ${cert.subjectX500Principal}")
            }
        }
    }

    private inline fun firstAccepting(chain: Array<out X509Certificate>?, check: (X509TrustManager) -> Unit) {
        rejectIfDisallowed(chain)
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

    private fun requiresExtendedValidation(socket: Socket?): Boolean {
        val sslSocket = socket as? SSLSocket ?: return false
        return !sslSocket.sslParameters?.endpointIdentificationAlgorithm.isNullOrBlank()
    }

    private fun requiresExtendedValidation(engine: SSLEngine?): Boolean =
        !engine?.sslParameters?.endpointIdentificationAlgorithm.isNullOrBlank()

    override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) =
        firstAccepting(chain) { it.checkClientTrusted(chain, authType) }

    override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) =
        firstAccepting(chain) { it.checkServerTrusted(chain, authType) }

    override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?, socket: Socket?) =
        firstAccepting(chain) {
            if (it is X509ExtendedTrustManager) {
                it.checkClientTrusted(chain, authType, socket)
            } else if (requiresExtendedValidation(socket)) {
                throw CertificateException("Delegate trust manager does not support endpoint identification")
            } else {
                it.checkClientTrusted(chain, authType)
            }
        }

    override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?, socket: Socket?) =
        firstAccepting(chain) {
            if (it is X509ExtendedTrustManager) {
                it.checkServerTrusted(chain, authType, socket)
            } else if (requiresExtendedValidation(socket)) {
                throw CertificateException("Delegate trust manager does not support endpoint identification")
            } else {
                it.checkServerTrusted(chain, authType)
            }
        }

    override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?, engine: SSLEngine?) =
        firstAccepting(chain) {
            if (it is X509ExtendedTrustManager) {
                it.checkClientTrusted(chain, authType, engine)
            } else if (requiresExtendedValidation(engine)) {
                throw CertificateException("Delegate trust manager does not support endpoint identification")
            } else {
                it.checkClientTrusted(chain, authType)
            }
        }

    override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?, engine: SSLEngine?) =
        firstAccepting(chain) {
            if (it is X509ExtendedTrustManager) {
                it.checkServerTrusted(chain, authType, engine)
            } else if (requiresExtendedValidation(engine)) {
                throw CertificateException("Delegate trust manager does not support endpoint identification")
            } else {
                it.checkServerTrusted(chain, authType)
            }
        }

    override fun getAcceptedIssuers(): Array<X509Certificate> = issuers.clone()
}
