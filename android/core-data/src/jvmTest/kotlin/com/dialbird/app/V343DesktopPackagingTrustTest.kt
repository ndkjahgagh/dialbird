package com.dialbird.app

import com.dialbird.app.data.config.LanOnboardingServer
import com.dialbird.app.data.config.LanPlaylistEditorHandler
import com.dialbird.app.data.ingest.IptvHttpClient
import com.dialbird.app.data.net.CompositeX509TrustManager
import com.dialbird.app.data.net.DesktopSystemTrust
import com.dialbird.app.data.net.PlatformTrust
import java.security.cert.CertificateException
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import javax.net.ssl.SSLContext
import javax.net.ssl.X509TrustManager
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** D-09 (LAN editor missing page -> 404 + hidden link) and D-10 (OS trust store merged into OkHttp trust). */
class V343DesktopPackagingTrustTest {

    private fun editorHandler(): LanPlaylistEditorHandler = LanPlaylistEditorHandler(
        isParentalRestricted = { false },
        loadCatalogSnapshot = { error("unused") },
        applyChannelEdits = { error("unused") },
        applyGroupEdits = { error("unused") },
        addExtraEpg = { _, _ -> error("unused") },
        toggleExtraEpg = { error("unused") },
        removeExtraEpg = { error("unused") },
        triggerEpgSync = { error("unused") },
        resolveProbeTargets = { error("unused") },
        baseHttpClient = IptvHttpClient.sharedBaseClient,
    )

    private fun server(html: (() -> String?)?, withHandler: Boolean = true) = LanOnboardingServer(
        onAddSource = { _, _ -> "ok" },
        onImportBackupJson = { "ok" },
        editorHandler = if (withHandler) editorHandler() else null,
        editorHtmlProvider = html,
    )

    @Test
    fun lanEditorMissingOrBlankPageIsUnavailableAndSetupPageHidesTheLink() {
        for (missing in listOf<(() -> String?)?>(null, { null }, { "" }, { "   \n" }, { throw IllegalStateException("io") })) {
            val s = server(missing)
            assertNull(s.resolveEditorHtml(), "missing/blank editor page must resolve to null (404), not an empty 200")
            assertFalse(s.isEditorAvailable())
            assertFalse(s.buildSetupHtml("en").contains("href=\"/editor?lang="), "setup page must not link to a missing editor")
        }
        val noHandler = server({ "<html>editor</html>" }, withHandler = false)
        assertNull(noHandler.resolveEditorHtml())
        assertFalse(noHandler.buildSetupHtml("en").contains("href=\"/editor?lang="))
    }

    @Test
    fun lanEditorPresentPageIsServedAndLinked() {
        val s = server({ "<html>editor</html>" })
        assertEquals("<html>editor</html>", s.resolveEditorHtml())
        assertTrue(s.isEditorAvailable())
        assertTrue(s.buildSetupHtml("en").contains("href=\"/editor?lang=en"))
    }

    private class FakeTm(private val accepts: Boolean, private val issuer: X509Certificate? = null) : X509TrustManager {
        var serverChecks = 0
        override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) = check()
        override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
            serverChecks++
            check()
        }
        private fun check() {
            if (!accepts) throw CertificateException("rejected")
        }
        override fun getAcceptedIssuers(): Array<X509Certificate> = listOfNotNull(issuer).toTypedArray()
    }

    /** Self-signed test root (CN=dialbird-trust-test.invalid, private key discarded); not in any JDK trust store. */
    private fun osOnlyRoot(): X509Certificate = CertificateFactory.getInstance("X.509").generateCertificate(
        """
        -----BEGIN CERTIFICATE-----
        MIIBZjCCAQugAwIBAgIIB2hM3Lf7MpEwCgYIKoZIzj0EAwIwJjEkMCIGA1UEAxMb
        ZGlhbGJpcmQtdHJ1c3QtdGVzdC5pbnZhbGlkMCAXDTI2MTIxMDE0MjA0MFoYDzIx
        MjYxMTE2MTQyMDQwWjAmMSQwIgYDVQQDExtkaWFsYmlyZC10cnVzdC10ZXN0Lmlu
        dmFsaWQwWTATBgcqhkjOPQIBBggqhkjOPQMBBwNCAASsdlCLkrjYGboRP7Cmk6u1
        tsErLRYnVLhJUza35pYaKCpl2IRuJIybpETr3D+yijnksn6Zy+kE/rLpqqffMZ95
        oyEwHzAdBgNVHQ4EFgQUn/uGwSblg+6QyjJkPQ6GXJFjW6YwCgYIKoZIzj0EAwID
        SQAwRgIhAIJhF4AV75mbf1t+kNyyjx7M79Sc8H4+uJeO6GSnaH42AiEApXQaq/ur
        KTcrH29vAlDZSCuAVFbGSnrMQJBqU2su7fU=
        -----END CERTIFICATE-----
        """.trimIndent().byteInputStream(),
    ) as X509Certificate

    @Test
    fun compositeTrustAcceptsWhenAnyDelegateTrustsAndRejectsWhenNoneDo() {
        val jdk = FakeTm(accepts = false)
        val os = FakeTm(accepts = true)
        CompositeX509TrustManager(listOf(jdk, os)).checkServerTrusted(emptyArray(), "RSA")
        assertEquals(1, jdk.serverChecks)
        assertEquals(1, os.serverChecks)

        val first = FakeTm(accepts = true)
        val second = FakeTm(accepts = true)
        CompositeX509TrustManager(listOf(first, second)).checkServerTrusted(emptyArray(), "RSA")
        assertEquals(0, second.serverChecks, "later delegates are not consulted once one trusts the chain")

        val err = assertFailsWith<CertificateException> {
            CompositeX509TrustManager(listOf(FakeTm(false), FakeTm(false))).checkServerTrusted(emptyArray(), "RSA")
        }
        assertEquals(1, err.suppressed.size, "every delegate rejection is reported")
        assertFailsWith<IllegalArgumentException> { CompositeX509TrustManager(emptyList()) }
    }

    @Test
    fun platformTrustMergesOsStoreOnlyOnWindowsAndKeepsJdkRoots() {
        val jdkTm = DesktopSystemTrust.defaultJvmTrustManager()
        assertTrue(jdkTm.acceptedIssuers.isNotEmpty())
        assertNull(DesktopSystemTrust.platformTlsTrust(isWindows = false))
        assertNull(DesktopSystemTrust.platformTlsTrust(isWindows = true, osTrustManagerProvider = { null }))

        val osRoot = osOnlyRoot()
        val osTm = FakeTm(accepts = true, issuer = osRoot)
        val trust = assertNotNull(
            DesktopSystemTrust.platformTlsTrust(
                isWindows = true,
                osTrustManagerProvider = { osTm },
                defaultTrustManagerProvider = { jdkTm },
                disallowedThumbprintsProvider = { emptySet() },
            ),
        )
        assertEquals("jvm+windows-root", trust.description)
        assertEquals(jdkTm.acceptedIssuers.toSet() + osRoot, trust.trustManager.acceptedIssuers.toSet())
        // A root only the OS store trusts (TLS-inspection / enterprise CA): the JDK rejects it, the merge accepts it.
        val chain = arrayOf(osRoot)
        assertFailsWith<CertificateException> { jdkTm.checkServerTrusted(chain, "ECDHE_ECDSA") }
        trust.trustManager.checkServerTrusted(chain, "ECDHE_ECDSA")
        assertEquals(1, osTm.serverChecks)
        // With an OS store that does not trust it either, the chain is still rejected (no trust widening).
        val strict = assertNotNull(
            DesktopSystemTrust.platformTlsTrust(
                isWindows = true,
                osTrustManagerProvider = { FakeTm(accepts = false) },
                defaultTrustManagerProvider = { jdkTm },
                disallowedThumbprintsProvider = { emptySet() },
            ),
        )
        assertFailsWith<CertificateException> { strict.trustManager.checkServerTrusted(chain, "ECDHE_ECDSA") }
    }

    @Test
    fun windowsDisallowedThumbprintsRejectTrustedChainsAndFilterIssuers() {
        val osRoot = osOnlyRoot()
        val thumbprint = DesktopSystemTrust.certSha256Hex(osRoot)
        val jdkAccepting = FakeTm(accepts = true, issuer = osRoot)
        val osAccepting = FakeTm(accepts = true, issuer = osRoot)
        val trust = assertNotNull(
            DesktopSystemTrust.platformTlsTrust(
                isWindows = true,
                osTrustManagerProvider = { osAccepting },
                defaultTrustManagerProvider = { jdkAccepting },
                disallowedThumbprintsProvider = { setOf(thumbprint) },
            ),
        )
        assertFalse(osRoot in trust.trustManager.acceptedIssuers.toSet(), "disallowed root must be excluded from acceptedIssuers")
        assertFailsWith<CertificateException> {
            trust.trustManager.checkServerTrusted(arrayOf(osRoot), "ECDHE_ECDSA")
        }
        assertEquals(0, jdkAccepting.serverChecks, "disallowed chain must fail before delegating")
    }

    @Test
    fun compositeTrustRejectsNonExtendedDelegateWhenEndpointIdentificationEnabled() {
        val plainAccepting = FakeTm(accepts = true)
        val composite = CompositeX509TrustManager(listOf(plainAccepting))
        val engine = SSLContext.getDefault().createSSLEngine("example.invalid", 443)
        engine.sslParameters = engine.sslParameters.apply { endpointIdentificationAlgorithm = "HTTPS" }
        assertFailsWith<CertificateException> {
            composite.checkServerTrusted(arrayOf(osOnlyRoot()), "ECDHE_ECDSA", engine)
        }
    }

    @Test
    fun windowsRootStoreIsReadableOnWindowsAndSharedClientsUseIt() {
        if (!DesktopSystemTrust.isWindowsOs()) {
            assertNull(PlatformTrust.current)
            return
        }
        // Full JDK test runtime ships jdk.crypto.mscapi; the packaged runtime does too (jlink module lists).
        assertTrue(DesktopSystemTrust.loadWindowsRootCertificates().isNotEmpty(), "Windows-ROOT must be readable")
        val trust = assertNotNull(PlatformTrust.current)
        assertSame(trust.trustManager, IptvHttpClient.sharedBaseClient.x509TrustManager)
        assertSame(trust.trustManager, IptvHttpClient.createGuardedClient().x509TrustManager)
        assertSame(trust.trustManager, IptvHttpClient.createArtworkHttpClient().x509TrustManager)
    }
}
