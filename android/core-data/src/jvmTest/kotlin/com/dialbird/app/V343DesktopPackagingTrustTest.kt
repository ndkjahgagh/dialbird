package com.dialbird.app

import com.dialbird.app.data.config.LanOnboardingServer
import com.dialbird.app.data.config.LanPlaylistEditorHandler
import com.dialbird.app.data.desktop.DesktopOs
import com.dialbird.app.data.desktop.detectDesktopOs
import com.dialbird.app.data.ingest.IptvHttpClient
import com.dialbird.app.data.net.CompositeX509TrustManager
import com.dialbird.app.data.net.DesktopCaBundleExporter
import com.dialbird.app.data.net.DesktopSystemTrust
import com.dialbird.app.data.net.PlatformTrust
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.PrivateKey
import java.security.PublicKey
import java.security.Signature
import java.security.cert.CertificateException
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.spec.ECGenParameterSpec
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager
import javax.security.auth.x500.X500Principal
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
    fun windowsTrustMergesOsStoreAndKeepsJdkRoots() {
        val jdkTm = DesktopSystemTrust.defaultJvmTrustManager()
        assertTrue(jdkTm.acceptedIssuers.isNotEmpty())
        assertNull(DesktopSystemTrust.buildMergedTlsTrust(os = com.dialbird.app.data.desktop.DesktopOs.LINUX, osCertsProvider = { emptyList() }))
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

    private fun derSeq(vararg parts: ByteArray): ByteArray {
        val body = ByteArrayOutputStream()
        for (p in parts) body.write(p)
        return derTlv(0x30, body.toByteArray())
    }

    private fun derTlv(tag: Int, content: ByteArray): ByteArray {
        val out = ByteArrayOutputStream(content.size + 6)
        out.write(tag)
        val len = content.size
        when {
            len < 0x80 -> out.write(len)
            len <= 0xFF -> {
                out.write(0x81)
                out.write(len)
            }
            len <= 0xFFFF -> {
                out.write(0x82)
                out.write((len shr 8) and 0xFF)
                out.write(len and 0xFF)
            }
            else -> {
                out.write(0x83)
                out.write((len shr 16) and 0xFF)
                out.write((len shr 8) and 0xFF)
                out.write(len and 0xFF)
            }
        }
        out.write(content)
        return out.toByteArray()
    }

    private fun derTime(date: Date): ByteArray {
        val utc = TimeZone.getTimeZone("UTC")
        val cal = Calendar.getInstance(utc).apply { time = date }
        return if (cal.get(Calendar.YEAR) in 1950..2049) {
            val fmt = SimpleDateFormat("yyMMddHHmmss'Z'", Locale.US).apply { timeZone = utc }
            derTlv(0x17, fmt.format(date).toByteArray(Charsets.US_ASCII))
        } else {
            val fmt = SimpleDateFormat("yyyyMMddHHmmss'Z'", Locale.US).apply { timeZone = utc }
            derTlv(0x18, fmt.format(date).toByteArray(Charsets.US_ASCII))
        }
    }

    private fun signTestEcCert(
        serial: Int,
        issuerDn: String,
        subjectDn: String,
        subjectPublicKey: PublicKey,
        issuerPrivateKey: PrivateKey,
        isCa: Boolean,
    ): X509Certificate {
        val now = System.currentTimeMillis()
        val sigAlgId = derSeq(derTlv(0x06, byteArrayOf(0x2A, 0x86.toByte(), 0x48, 0xCE.toByte(), 0x3D, 0x04, 0x03, 0x02)))
        val validity = derSeq(derTime(Date(now - 86_400_000L)), derTime(Date(now + 86_400_000L * 30L)))
        val basicConstraintsVal = if (isCa) derSeq(derTlv(0x01, byteArrayOf(0xFF.toByte()))) else derSeq()
        val basicConstraintsExt = derSeq(
            derTlv(0x06, byteArrayOf(0x55, 0x1D, 0x13)),
            derTlv(0x01, byteArrayOf(0xFF.toByte())),
            derTlv(0x04, basicConstraintsVal),
        )
        val tbsCert = derSeq(
            derTlv(0xA0, derTlv(0x02, byteArrayOf(0x02))),
            derTlv(0x02, byteArrayOf(serial.toByte())),
            sigAlgId,
            X500Principal(issuerDn).encoded,
            validity,
            X500Principal(subjectDn).encoded,
            subjectPublicKey.encoded,
            derTlv(0xA3, derSeq(basicConstraintsExt)),
        )
        val signature = Signature.getInstance("SHA256withECDSA").apply {
            initSign(issuerPrivateKey)
            update(tbsCert)
        }.sign()
        val fullCert = derSeq(tbsCert, sigAlgId, derTlv(0x03, byteArrayOf(0x00) + signature))
        return CertificateFactory.getInstance("X.509")
            .generateCertificate(ByteArrayInputStream(fullCert)) as X509Certificate
    }

    private fun trustManagerFrom(vararg certs: X509Certificate): X509TrustManager {
        val ks = KeyStore.getInstance(KeyStore.getDefaultType()).apply { load(null, null) }
        certs.forEachIndexed { idx, cert -> ks.setCertificateEntry("cert-$idx", cert) }
        val tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
        tmf.init(ks)
        return tmf.trustManagers.filterIsInstance<X509TrustManager>().first()
    }

    @Test
    fun windowsDisallowedRootRejectsLeafIntermediateChainWhenRootOmitted() {
        val kpg = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }
        val badRootKp = kpg.generateKeyPair()
        val interKp = kpg.generateKeyPair()
        val leafKp = kpg.generateKeyPair()
        val goodRootKp = kpg.generateKeyPair()
        val goodLeafKp = kpg.generateKeyPair()

        val badRootDn = "CN=Disallowed Test Root CA"
        val interDn = "CN=Disallowed Test Intermediate CA"
        val leafDn = "CN=leaf.disallowed.invalid"
        val goodRootDn = "CN=Allowed Test Root CA"
        val goodLeafDn = "CN=leaf.allowed.invalid"

        val badRoot = signTestEcCert(1, badRootDn, badRootDn, badRootKp.public, badRootKp.private, isCa = true)
        val intermediate = signTestEcCert(2, badRootDn, interDn, interKp.public, badRootKp.private, isCa = true)
        val leaf = signTestEcCert(3, interDn, leafDn, leafKp.public, interKp.private, isCa = false)
        val goodRoot = signTestEcCert(4, goodRootDn, goodRootDn, goodRootKp.public, goodRootKp.private, isCa = true)
        val goodLeaf = signTestEcCert(5, goodRootDn, goodLeafDn, goodLeafKp.public, goodRootKp.private, isCa = false)

        val defaultWithBoth = trustManagerFrom(badRoot, goodRoot)
        val osWithGoodOnly = trustManagerFrom(goodRoot)

        // Baseline: without disallow list, [leaf, intermediate] (root omitted) chains to badRoot in defaultTrust and is accepted.
        val baseline = assertNotNull(
            DesktopSystemTrust.platformTlsTrust(
                isWindows = true,
                osTrustManagerProvider = { osWithGoodOnly },
                defaultTrustManagerProvider = { defaultWithBoth },
                disallowedThumbprintsProvider = { emptySet() },
            ),
        )
        baseline.trustManager.checkServerTrusted(arrayOf(leaf, intermediate), "ECDHE_ECDSA")

        // F-01: disallowing badRoot must strip it from defaultTrust anchors so [leaf, intermediate] (root omitted) is rejected.
        val badThumbprint = DesktopSystemTrust.certSha256Hex(badRoot)
        val filtered = assertNotNull(
            DesktopSystemTrust.platformTlsTrust(
                isWindows = true,
                osTrustManagerProvider = { osWithGoodOnly },
                defaultTrustManagerProvider = { defaultWithBoth },
                disallowedThumbprintsProvider = { setOf(badThumbprint) },
            ),
        )
        assertFalse(badRoot in filtered.trustManager.acceptedIssuers.toSet())
        assertTrue(goodRoot in filtered.trustManager.acceptedIssuers.toSet())
        assertFailsWith<CertificateException> {
            filtered.trustManager.checkServerTrusted(arrayOf(leaf, intermediate), "ECDHE_ECDSA")
        }
        // Unrelated allowed roots remain trusted.
        filtered.trustManager.checkServerTrusted(arrayOf(goodLeaf), "ECDHE_ECDSA")

        // Edge case: when all issuers of defaultTrust are disallowed, must reject rather than falling back to unfiltered defaultTrust.
        val defaultOnlyBad = trustManagerFrom(badRoot)
        val allDisallowedDefault = assertNotNull(
            DesktopSystemTrust.platformTlsTrust(
                isWindows = true,
                osTrustManagerProvider = { osWithGoodOnly },
                defaultTrustManagerProvider = { defaultOnlyBad },
                disallowedThumbprintsProvider = { setOf(badThumbprint) },
            ),
        )
        assertFailsWith<CertificateException> {
            allDisallowedDefault.trustManager.checkServerTrusted(arrayOf(leaf, intermediate), "ECDHE_ECDSA")
        }
        allDisallowedDefault.trustManager.checkServerTrusted(arrayOf(goodLeaf), "ECDHE_ECDSA")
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
    fun nonWindowsMergedTrustIncludesValidatedOsCertsAndRejectsEmptyOrDenied() {
        val jdkTm = DesktopSystemTrust.defaultJvmTrustManager()
        assertNull(
            DesktopSystemTrust.buildMergedTlsTrust(
                os = DesktopOs.LINUX,
                osCertsProvider = { emptyList() },
                defaultTrustManagerProvider = { jdkTm },
            ),
        )
        assertNull(
            DesktopSystemTrust.buildMergedTlsTrust(
                os = DesktopOs.MACOS,
                osCertsProvider = { emptyList() },
                defaultTrustManagerProvider = { jdkTm },
                macTrustPolicyProvider = { null },
            ),
        )

        val kpg = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }
        val osCaKp = kpg.generateKeyPair()
        val osLeafKp = kpg.generateKeyPair()
        val untrustedKp = kpg.generateKeyPair()
        val osCaDn = "CN=OS Synthetic Test Root CA"
        val osCa = signTestEcCert(10, osCaDn, osCaDn, osCaKp.public, osCaKp.private, isCa = true)
        val osLeaf = signTestEcCert(11, osCaDn, "CN=leaf.os-ca.invalid", osLeafKp.public, osCaKp.private, isCa = false)
        val untrustedRoot = signTestEcCert(12, "CN=Untrusted Root CA", "CN=Untrusted Root CA", untrustedKp.public, untrustedKp.private, isCa = true)

        val linuxTrust = assertNotNull(
            DesktopSystemTrust.buildMergedTlsTrust(
                os = DesktopOs.LINUX,
                osCertsProvider = { listOf(osCa) },
                defaultTrustManagerProvider = { jdkTm },
            ),
        )
        assertEquals("jvm+os-ca-linux", linuxTrust.description)
        assertTrue(osCa in linuxTrust.trustManager.acceptedIssuers.toSet())
        assertFailsWith<CertificateException> { jdkTm.checkServerTrusted(arrayOf(osLeaf, osCa), "ECDHE_ECDSA") }
        linuxTrust.trustManager.checkServerTrusted(arrayOf(osLeaf, osCa), "ECDHE_ECDSA")
        assertFailsWith<CertificateException> {
            linuxTrust.trustManager.checkServerTrusted(arrayOf(untrustedRoot), "ECDHE_ECDSA")
        }

        val macTrust = assertNotNull(
            DesktopSystemTrust.buildMergedTlsTrust(
                os = DesktopOs.MACOS,
                osCertsProvider = { listOf(osCa) },
                defaultTrustManagerProvider = { jdkTm },
                macTrustPolicyProvider = { null },
            ),
        )
        assertEquals("jvm+os-ca-macos", macTrust.description)
        assertTrue(osCa in macTrust.trustManager.acceptedIssuers.toSet())
        macTrust.trustManager.checkServerTrusted(arrayOf(osLeaf, osCa), "ECDHE_ECDSA")
        assertFailsWith<CertificateException> {
            macTrust.trustManager.checkServerTrusted(arrayOf(untrustedRoot), "ECDHE_ECDSA")
        }

        val denyPolicy = DesktopCaBundleExporter.MacOsTrustPolicy(
            deniedFingerprints = setOf(DesktopSystemTrust.certSha256Hex(osCa)),
        )
        val macDeniedTrust = assertNotNull(
            DesktopSystemTrust.buildMergedTlsTrust(
                os = DesktopOs.MACOS,
                osCertsProvider = { emptyList() },
                defaultTrustManagerProvider = { trustManagerFrom(osCa) },
                macTrustPolicyProvider = { denyPolicy },
            ),
        )
        assertEquals("jvm+os-ca-macos", macDeniedTrust.description)
        assertFailsWith<CertificateException> {
            macDeniedTrust.trustManager.checkServerTrusted(arrayOf(osLeaf, osCa), "ECDHE_ECDSA")
        }

        val hostNonWinTrust = DesktopSystemTrust.platformTlsTrust(isWindows = false)
        val hostOs = detectDesktopOs()
        if (hostOs == DesktopOs.WINDOWS) {
            assertNull(hostNonWinTrust)
        } else {
            val expectedHost = DesktopSystemTrust.buildMergedTlsTrust(os = hostOs)
            if (expectedHost == null) {
                assertNull(hostNonWinTrust)
            } else {
                val actualHost = assertNotNull(hostNonWinTrust)
                assertEquals(expectedHost.description, actualHost.description)
                assertTrue(actualHost.description.startsWith("jvm+os-ca-"))
            }
        }
    }

    @Test
    fun windowsRootStoreIsReadableOnWindowsAndSharedClientsUseIt() {
        if (!DesktopSystemTrust.isWindowsOs()) {
            val hostOs = detectDesktopOs()
            val expected = DesktopSystemTrust.buildMergedTlsTrust(os = hostOs)
            if (expected == null) {
                assertNull(PlatformTrust.current)
                return
            }
            val trust = assertNotNull(PlatformTrust.current)
            assertEquals(expected.description, trust.description)
            assertTrue(
                trust.description.startsWith("jvm+os-ca-"),
                "Expected jvm+os-ca-* description on $hostOs, got ${trust.description}",
            )
            assertSame(trust.trustManager, IptvHttpClient.sharedBaseClient.x509TrustManager)
            IptvHttpClient.createGuardedClient().useForTest { guarded ->
                assertSame(trust.trustManager, guarded.x509TrustManager)
            }
            IptvHttpClient.createArtworkHttpClient().useForTest { artwork ->
                assertSame(trust.trustManager, artwork.x509TrustManager)
            }
            return
        }
        // Full JDK test runtime ships jdk.crypto.mscapi; the packaged runtime does too (jlink module lists).
        assertTrue(DesktopSystemTrust.loadWindowsRootCertificates().isNotEmpty(), "Windows-ROOT must be readable")
        val trust = assertNotNull(PlatformTrust.current)
        assertEquals("jvm+windows-root", trust.description)
        assertSame(trust.trustManager, IptvHttpClient.sharedBaseClient.x509TrustManager)
        IptvHttpClient.createGuardedClient().useForTest { guarded ->
            assertSame(trust.trustManager, guarded.x509TrustManager)
        }
        IptvHttpClient.createArtworkHttpClient().useForTest { artwork ->
            assertSame(trust.trustManager, artwork.x509TrustManager)
        }
    }
}
