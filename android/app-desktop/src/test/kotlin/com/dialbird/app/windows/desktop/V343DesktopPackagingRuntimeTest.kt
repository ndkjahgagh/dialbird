package com.dialbird.app.windows.desktop

import com.dialbird.app.data.desktop.DesktopOs
import com.dialbird.app.data.net.DesktopSystemTrust
import com.dialbird.app.data.net.PlatformTrust
import com.dialbird.app.i18n.DialbirdLocales
import com.dialbird.app.vm.core.LocaleHost
import com.dialbird.app.data.net.DesktopCaBundleExporter
import com.dialbird.app.data.playback.OriginBoundPlaybackProxy
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.Signature
import java.security.cert.CertificateException
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager
import javax.security.auth.x500.X500Principal

/** D-01 (packaging), D-09 (LAN editor page), D-10 (Windows trust store) and D-28 (Access Bridge) guards. */
class V343DesktopPackagingRuntimeTest {

    private fun repoFile(relativeToRepoRoot: String): File {
        val candidates = listOf(File("../../$relativeToRepoRoot"), File("../$relativeToRepoRoot"), File(relativeToRepoRoot))
        return candidates.firstOrNull { it.isFile }
            ?: error("Cannot locate $relativeToRepoRoot from ${File(".").absoluteFile}")
    }

    @Test
    fun sharedAndroidAssetsArePackagedOnTheDesktopClasspathUnderDialbirdPrefix() {
        val cl = WindowsPlatformUiBridge::class.java.classLoader
        for (name in listOf("default_sports_config.json", "lan_editor.html", "lan_remote.html")) {
            val packaged = cl.getResourceAsStream("dialbird/$name")?.use { it.readBytes() }
            assertNotNull("desktop jar must contain dialbird/$name", packaged)
            val source = repoFile("android/app/src/main/assets/$name").readBytes()
            assertTrue("dialbird/$name must be the Android asset (single source of truth)", source.contentEquals(packaged!!))
        }
        // Only the required assets are copied, not the whole Android assets dir.
        assertNull(cl.getResource("dialbird/licenses"))

        val sports = Json.parseToJsonElement(
            String(cl.getResourceAsStream("dialbird/default_sports_config.json")!!.use { it.readBytes() }, Charsets.UTF_8),
        ) as JsonObject
        assertTrue(sports.getValue("regions").jsonArray.isNotEmpty())
        assertTrue(sports.getValue("scoreboards").jsonArray.isNotEmpty())
        assertTrue(sports.getValue("dma_directory").jsonObject.isNotEmpty())
    }

    @Test
    fun lanEditorPageResolvesAndMissingResourcesReturnNullInsteadOfBlank() {
        val html = WindowsPlatformUiBridge.readBundledResourceText("lan_editor.html")
        assertNotNull(html)
        assertTrue(html!!.contains("<html", ignoreCase = true))
        assertEquals(html, WindowsPlatformUiBridge.readBundledResourceText("/dialbird/lan_editor.html"))
        assertNull(WindowsPlatformUiBridge.readBundledResourceText("dialbird-missing-asset.html"))
        assertNull(WindowsPlatformUiBridge.readBundledResourceText(""))

        val lan = WindowsLanPlatform(
            localeHost = object : LocaleHost {},
            assetReader = { name -> WindowsPlatformUiBridge.readBundledResourceText(name) },
        )
        assertEquals(html, lan.readAssetText("lan_editor.html"))
        val remote = lan.readAssetText("lan_remote.html")
        assertTrue(remote.contains("X-Dialbird-Session"))
        assertFalse(remote.contains("/api/source") || remote.contains("/api/clone-export"))
        assertFalse(remote.contains("localStorage") || remote.contains("sessionStorage"))
        assertEquals("", lan.readAssetText("dialbird-missing-asset.html"))
    }

    private fun gradleModules(): Set<String> {
        val text = repoFile("android/app-desktop/build.gradle.kts").readText()
        val block = text.substringAfter("includeAllModules = false").substringAfter("modules(").substringBefore("\n            )")
        return Regex("\"([a-z][a-z0-9.]+)\"").findAll(block).map { it.groupValues[1] }.toSet()
    }

    private fun msixModules(): Set<String> {
        val text = repoFile("windows/scripts/build-msix.ps1").readText()
        val list = Regex("--add-modules \"([^\"]+)\"").find(text)?.groupValues?.get(1) ?: error("jlink --add-modules not found")
        return list.split(',').map { it.trim() }.filter { it.isNotEmpty() }.toSet()
    }

    @Test
    fun jlinkModuleListsMatchAndIncludeWindowsTrustStoreAndAccessBridge() {
        val gradle = gradleModules()
        val msix = msixModules()
        assertEquals("app-desktop/build.gradle.kts and build-msix.ps1 jlink module lists must be identical", msix, gradle)
        for (required in listOf("jdk.crypto.mscapi", "jdk.accessibility", "jdk.crypto.ec", "java.naming", "java.security.jgss")) {
            assertTrue("jlink runtime must include $required", required in msix)
        }
        val shippedLanguages = DialbirdLocales.SUPPORTED.map { it.tag.substringBefore('-') }.toSet()
        for (script in listOf("android/app-desktop/build.gradle.kts", "windows/scripts/build-msix.ps1")) {
            val locales = Regex("--include-locales=([a-z,]+)").find(repoFile(script).readText())?.groupValues?.get(1)
            assertEquals("$script must keep locale data for every app language", shippedLanguages, locales?.split(',')?.toSet())
        }
        val script = repoFile("windows/scripts/build-msix.ps1").readText()
        assertTrue(script.contains("assistive_technologies=com.sun.java.accessibility.AccessBridge"))
        assertTrue(script.contains("dialbird/default_sports_config.json") && script.contains("dialbird/lan_editor.html"))
        assertTrue("build-msix.ps1 must support RFC 3161 timestamping (/tr /td)", script.contains("\"/tr\"") && script.contains("\"/td\""))
        assertTrue("build-msix.ps1 must support hardware/store -CertThumbprint", script.contains("\$CertThumbprint"))
        assertTrue("build-msix.ps1 must support Azure Artifact Signing dlib/dmdf", script.contains("\$AzureSigningDlibPath") && script.contains("\"/dlib\""))
        assertTrue("build-msix.ps1 must pre-sign launcher executables before packing", script.contains("Pre-signing launcher executable"))
        val gradleBuildText = repoFile("android/app-desktop/build.gradle.kts").readText()
        assertTrue(
            gradleBuildText.contains("-Djavax.accessibility.assistive_technologies=com.sun.java.accessibility.AccessBridge"),
        )
        assertTrue(
            "Windows-only jdk.accessibility must be gated on os.isWindows so Linux/macOS jlink images stay clean",
            gradleBuildText.contains("if (os.isWindows) arrayOf(\"jdk.accessibility\", \"jdk.crypto.mscapi\")"),
        )
        assertTrue(
            "macOS Info.plist must declare NSLocalNetworkUsageDescription",
            gradleBuildText.contains("NSLocalNetworkUsageDescription"),
        )
        assertTrue(
            "macOS DialbirdDesktop.icns must be checked in for native packaging",
            repoFile("android/app-desktop/src/main/packaging/DialbirdDesktop.icns").length() > 16L,
        )
        assertTrue(
            "macOS entitlements plist must be checked in for JVM JIT and LAN networking",
            repoFile("android/app-desktop/src/main/packaging/macos-entitlements.plist").readText()
                .contains("com.apple.security.cs.allow-jit"),
        )
    }

    @Test
    fun playbackProxyAndSyncShareMergedOsTrustAcrossDesktopPlatforms() {
        val proxyClient = OriginBoundPlaybackProxy.defaultClient()
        PlatformTrust.current?.let { assertSame(it.trustManager, proxyClient.x509TrustManager) }
        if (DesktopSystemTrust.isWindowsOs()) {
            val trust = PlatformTrust.current
            assertNotNull("Windows desktop must merge Windows-ROOT into OkHttp trust", trust)
            assertSame(trust!!.trustManager, proxyClient.x509TrustManager)
            assertTrue(DesktopSystemTrust.loadWindowsRootCertificates().isNotEmpty())
        } else {
            val proxyTrust = PlatformTrust.current
            if (proxyTrust != null) {
                assertSame(proxyTrust.trustManager, proxyClient.x509TrustManager)
                assertTrue(proxyTrust.trustManager.acceptedIssuers.isNotEmpty())
            } else {
                assertNotNull(proxyClient.x509TrustManager)
            }
        }
    }

    @Test
    fun proxyTrustStoreMergesValidatedOsCaCertificatesOffWindows() {
        val osOnlyCa = generateTestCaCert("CN=Dialbird Test OS CA")
        val unrelatedCa = generateTestCaCert("CN=Dialbird Unrelated Untrusted CA")
        val jvmTm = DesktopSystemTrust.defaultJvmTrustManager()

        // Raw JVM trust manager rejects the OS-only CA.
        val rawRejected = runCatching { jvmTm.checkServerTrusted(arrayOf(osOnlyCa), "ECDHE_ECDSA") }.isFailure
        assertTrue("JDK default trust must reject OS-only CA", rawRejected)

        for (os in listOf(DesktopOs.LINUX, DesktopOs.MACOS)) {
            val merged = DesktopSystemTrust.buildMergedTlsTrust(
                os = os,
                osCertsProvider = { listOf(osOnlyCa) },
                defaultTrustManagerProvider = { jvmTm },
            )
            assertNotNull("Expected merged trust for $os", merged)
            assertTrue(merged!!.description.startsWith("jvm+os-ca-"))
            // OS-only CA is now accepted, while an unrelated CA is still rejected.
            merged.trustManager.checkServerTrusted(arrayOf(osOnlyCa), "ECDHE_ECDSA")
            var rejectedUnrelated = false
            try {
                merged.trustManager.checkServerTrusted(arrayOf(unrelatedCa), "ECDHE_ECDSA")
            } catch (_: CertificateException) {
                rejectedUnrelated = true
            }
            assertTrue("Merged trust for $os must still reject untrusted certs", rejectedUnrelated)
            // Validated JVM issuers remain present in the merged trust manager alongside the OS CA.
            val expectedValidJvmCount = DesktopCaBundleExporter.filterAndDeduplicateCaCertificates(
                jvmTm.acceptedIssuers.toList(),
            ).size
            assertTrue(merged.trustManager.acceptedIssuers.size >= expectedValidJvmCount)
        }
    }

    @Test
    fun proxyTrustStoreEnforcesMacOsKeychainDenyAcrossJvmAndOsRoots() {
        val jvmTrustedCa = generateTestCaCert("CN=Dialbird Valid JVM Root CA")
        val jvmDeniedBySubjectCa = generateTestCaCert("CN=Dialbird Denied JVM Root CA")
        val osDeniedByFpCa = generateTestCaCert("CN=Dialbird Denied OS Root CA")
        val osValidCa = generateTestCaCert("CN=Dialbird Valid OS Root CA")

        val jvmKs = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
            load(null, null)
            setCertificateEntry("valid-jvm", jvmTrustedCa)
            setCertificateEntry("denied-jvm", jvmDeniedBySubjectCa)
        }
        val jvmTm = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).run {
            init(jvmKs)
            trustManagers.filterIsInstance<X509TrustManager>().first()
        }
        val osDeniedSha256 = MessageDigest.getInstance("SHA-256")
            .digest(osDeniedByFpCa.encoded)
            .joinToString("") { "%02x".format(it) }
        val denyPolicy = DesktopCaBundleExporter.MacOsTrustPolicy(
            deniedSubjectNames = setOf("dialbird denied jvm root ca"),
            deniedFingerprints = setOf(osDeniedSha256),
        )

        val merged = DesktopSystemTrust.buildMergedTlsTrust(
            os = DesktopOs.MACOS,
            osCertsProvider = { listOf(osValidCa, osDeniedByFpCa) },
            defaultTrustManagerProvider = { jvmTm },
            macTrustPolicyProvider = { denyPolicy },
        )
        assertNotNull("Expected merged trust for macOS", merged)
        // Allowed JVM and OS roots are accepted.
        merged!!.trustManager.checkServerTrusted(arrayOf(jvmTrustedCa), "ECDHE_ECDSA")
        merged.trustManager.checkServerTrusted(arrayOf(osValidCa), "ECDHE_ECDSA")
        // Denied JVM root and denied OS root must BOTH be excluded and rejected.
        assertTrue(
            "Denied JVM CA must be rejected by ProxyTrustStore on macOS",
            runCatching { merged.trustManager.checkServerTrusted(arrayOf(jvmDeniedBySubjectCa), "ECDHE_ECDSA") }.isFailure,
        )
        assertTrue(
            "Denied OS CA must be rejected by ProxyTrustStore on macOS",
            runCatching { merged.trustManager.checkServerTrusted(arrayOf(osDeniedByFpCa), "ECDHE_ECDSA") }.isFailure,
        )

        // Even when OS certs are empty and every JVM CA is denied, ProxyTrustStore must fail closed (not return null).
        val onlyDeniedKs = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
            load(null, null)
            setCertificateEntry("denied-only", jvmDeniedBySubjectCa)
        }
        val onlyDeniedTm = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).run {
            init(onlyDeniedKs)
            trustManagers.filterIsInstance<X509TrustManager>().first()
        }
        val failClosed = DesktopSystemTrust.buildMergedTlsTrust(
            os = DesktopOs.MACOS,
            osCertsProvider = { emptyList() },
            defaultTrustManagerProvider = { onlyDeniedTm },
            macTrustPolicyProvider = { denyPolicy },
        )
        assertNotNull("macOS deny policy must fail closed rather than falling back to unfiltered JDK default", failClosed)
        assertTrue(
            runCatching { failClosed!!.trustManager.checkServerTrusted(arrayOf(jvmDeniedBySubjectCa), "ECDHE_ECDSA") }.isFailure,
        )
    }

    @Test
    fun gradleBuildStagesPlatformSpecificNativeInventoriesSeparatelyFromCommonLicenses() {
        val buildText = repoFile("android/app-desktop/build.gradle.kts").readText()
        assertTrue("commonDesktopLicenseFiles must exclude WINDOWS-NATIVE-INVENTORY.json", "exclude(windowsNativeInventoryFileName" in buildText)
        assertTrue("Linux builds must generate LINUX-NATIVE-INVENTORY.json", "LINUX-NATIVE-INVENTORY.json" in buildText)
        assertTrue("Windows inventory must be gated on os.isWindows", "if (os.isWindows)" in buildText)
        assertTrue(
            "stagePackagedLicenseResources must stage into common/licenses",
            "desktop-app-resources/common/licenses" in buildText,
        )
        assertFalse(
            "requiredDesktopLicenseFiles must not be checked unconditionally inside stagePackagedLicenseResources",
            buildText.substringAfter("val stagePackagedLicenseResources").substringBefore("val stageDesktopJpackageInput")
                .contains("requiredDesktopLicenseFiles"),
        )
    }

    private fun generateTestCaCert(subjectDn: String): X509Certificate {
        val kp = KeyPairGenerator.getInstance("EC").apply { initialize(256) }.generateKeyPair()
        val now = System.currentTimeMillis()
        val notBefore = Date(now - 3_600_000L)
        val notAfter = Date(now + 86_400_000L * 365L)
        val serial = ByteArray(16).also(SecureRandom()::nextBytes).apply {
            this[0] = ((this[0].toInt() and 0x7F) or 0x01).toByte()
        }
        val sigAlgId = derSeq(derTlv(0x06, byteArrayOf(0x2A, 0x86.toByte(), 0x48, 0xCE.toByte(), 0x3D, 0x04, 0x03, 0x02)))
        val principalDer = X500Principal(subjectDn).encoded
        val validity = derSeq(derTime(notBefore), derTime(notAfter))
        val basicConstraintsCa = derSeq(
            derTlv(0x06, byteArrayOf(0x55, 0x1D, 0x13)),
            derTlv(0x01, byteArrayOf(0xFF.toByte())),
            derTlv(0x04, derSeq(derTlv(0x01, byteArrayOf(0xFF.toByte())))),
        )
        val extensions = derTlv(0xA3, derSeq(basicConstraintsCa))
        val tbsCert = derSeq(
            derTlv(0xA0, derTlv(0x02, byteArrayOf(0x02))),
            derTlv(0x02, serial),
            sigAlgId,
            principalDer,
            validity,
            principalDer,
            kp.public.encoded,
            extensions,
        )
        val sig = Signature.getInstance("SHA256withECDSA").apply {
            initSign(kp.private)
            update(tbsCert)
        }.sign()
        val fullCert = derSeq(tbsCert, sigAlgId, derTlv(0x03, byteArrayOf(0x00) + sig))
        return CertificateFactory.getInstance("X.509")
            .generateCertificate(ByteArrayInputStream(fullCert)) as X509Certificate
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
            else -> {
                out.write(0x82)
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
}
