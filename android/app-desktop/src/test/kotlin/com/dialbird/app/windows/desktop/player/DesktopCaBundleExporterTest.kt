package com.dialbird.app.windows.desktop.player

import com.dialbird.app.data.desktop.DesktopOs
import com.dialbird.app.data.net.DesktopCaBundleExporter
import com.sun.jna.Native
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.security.KeyPairGenerator
import java.security.SecureRandom
import java.security.Signature
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import javax.security.auth.x500.X500Principal

/**
 * Behavioral test suite for:
 * - `VP0-05`: macOS Trust Settings (`kSecTrustSettingsResultDeny` / `CSSM_TP_ACTION_DENY` / explicit
 *   SSL root trust for `System.keychain`) and cross-OS CA validation (`basicConstraints >= 0`,
 *   `checkValidity`).
 * - `VP2-DSK-04`: Linux `SSL_CERT_FILE` / `SSL_CERT_DIR`, stop after first valid distro bundle, and
 *   file-stamp memoization in `validatePemBundleFile` & `exportDefaultCaBundle`.
 * - `VP1-DSK-03` & `VP2-DSK-03`: `LibMpvNative.RenderParamList` dynamic pointer layout and
 *   single-pass Aho-Corasick LGPL scanning + `(canonicalPath, fileSize, lastModified, sha256)` cache.
 */
class DesktopCaBundleExporterTest {

    @Before
    fun setUp() {
        DesktopCaBundleExporter.clearCachesForTest()
        LibMpvNative.clearLgplAuditCacheForTest()
    }

    @After
    fun tearDown() {
        DesktopCaBundleExporter.clearCachesForTest()
        LibMpvNative.clearLgplAuditCacheForTest()
    }

    // ---------------------------------------------------------------- VP0-05: CA constraints & validity

    @Test
    fun filterAndDeduplicateExcludesExpiredNotYetValidAndNonCaLeafCertificates() {
        val nowMs = System.currentTimeMillis()
        val now = Date(nowMs)
        val dayMs = 86_400_000L

        val validCa = generateCert(
            subjectDn = "CN=Dialbird Valid Root CA",
            isCa = true,
            notBefore = Date(nowMs - 30 * dayMs),
            notAfter = Date(nowMs + 365 * dayMs),
        )
        val expiredCa = generateCert(
            subjectDn = "CN=Dialbird Expired Root CA",
            isCa = true,
            notBefore = Date(nowMs - 400 * dayMs),
            notAfter = Date(nowMs - 2 * dayMs),
        )
        val futureCa = generateCert(
            subjectDn = "CN=Dialbird Future Root CA",
            isCa = true,
            notBefore = Date(nowMs + 5 * dayMs),
            notAfter = Date(nowMs + 365 * dayMs),
        )
        val leafCert = generateCert(
            subjectDn = "CN=leaf.example.invalid",
            isCa = false,
            notBefore = Date(nowMs - 30 * dayMs),
            notAfter = Date(nowMs + 365 * dayMs),
        )

        assertTrue("CA cert must have basicConstraints >= 0", validCa.basicConstraints >= 0)
        assertTrue("Leaf cert must have basicConstraints < 0", leafCert.basicConstraints < 0)

        val filtered = DesktopCaBundleExporter.filterAndDeduplicateCaCertificates(
            certs = listOf(validCa, validCa, expiredCa, futureCa, leafCert),
            now = now,
        )
        assertEquals(listOf(validCa), filtered)

        val tempDir = Files.createTempDirectory("dialbird-ca-filter-").toFile()
        try {
            val pemFile = File(tempDir, "bundle.pem")
            val exported = DesktopCaBundleExporter.exportCaBundlePem(
                targetFile = pemFile,
                os = DesktopOs.LINUX,
                trustManagerCertsProvider = { listOf(expiredCa, leafCert) },
                linuxCaCertsProvider = { listOf(validCa, futureCa, leafCert) },
            )
            assertEquals(1, exported.certificateCount)
            val parsed = DesktopCaBundleExporter.validatePemBundleFile(pemFile)
            assertEquals(1, parsed.size)
            assertEquals(validCa.subjectX500Principal, parsed.single().subjectX500Principal)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    // ---------------------------------------------------------------- VP0-05: macOS trust settings

    @Test
    fun macOsTrustSettingsExcludesDeniedCertsAndRequiresExplicitSslRootTrustForSystemKeychain() {
        val nowMs = System.currentTimeMillis()
        val now = Date(nowMs)
        val dayMs = 86_400_000L

        val appleRootValid = generateCert("CN=Apple Built-In Root CA", isCa = true, Date(nowMs - dayMs), Date(nowMs + 365 * dayMs))
        val appleRootDenied = generateCert("CN=Distrusted Built-In Root CA", isCa = true, Date(nowMs - dayMs), Date(nowMs + 365 * dayMs))
        val sysCssmDenied = generateCert("CN=CSSM Denied Root CA", isCa = true, Date(nowMs - dayMs), Date(nowMs + 365 * dayMs))
        val sysNeverTrust = generateCert("CN=Never Trust Enterprise CA", isCa = true, Date(nowMs - dayMs), Date(nowMs + 365 * dayMs))
        val sysUnconfigured = generateCert("CN=Unconfigured System Keychain CA", isCa = true, Date(nowMs - dayMs), Date(nowMs + 365 * dayMs))
        val sysCodeSignOnly = generateCert("CN=Code Signing Only CA", isCa = true, Date(nowMs - dayMs), Date(nowMs + 365 * dayMs))
        val sysHostScoped = generateCert("CN=Single Host Scoped CA", isCa = true, Date(nowMs - dayMs), Date(nowMs + 365 * dayMs))
        val sysExplicitSslCa = generateCert("CN=Trusted Corporate SSL Root CA", isCa = true, Date(nowMs - dayMs), Date(nowMs + 365 * dayMs))
        val sysExplicitSslLeaf = generateCert("CN=Trusted Leaf Not CA", isCa = false, Date(nowMs - dayMs), Date(nowMs + 365 * dayMs))
        val sysExplicitSslExpired = generateCert("CN=Trusted Expired SSL CA", isCa = true, Date(nowMs - 400 * dayMs), Date(nowMs - dayMs))
        val sysAdminTrustedUserDenied = generateCert("CN=Admin Trusted User Denied CA", isCa = true, Date(nowMs - dayMs), Date(nowMs + 365 * dayMs))

        val adminDump = """
            Cert 0: CSSM Denied Root CA
               Number of trust settings : 1
               Trust Setting 0:
                  Policy OID : SSL
                  Trust Settings Result : CSSM_TP_ACTION_DENY
            Cert 1: Never Trust Enterprise CA
               Number of trust settings : 1
               Trust Setting 0:
                  Result Type : kSecTrustSettingsResultDeny
            Cert 2: Code Signing Only CA
               Number of trust settings : 1
               Trust Setting 0:
                  Policy OID : Code Signing
                  Result Type : kSecTrustSettingsResultTrustRoot
            Cert 3: Single Host Scoped CA
               Number of trust settings : 1
               Trust Setting 0:
                  Policy OID : SSL
                  Policy String : internal.only.example
                  Trust Settings Result : kSecTrustSettingsResultTrustAsRoot
            Cert 4: Trusted Corporate SSL Root CA
               Number of trust settings : 1
               Trust Setting 0:
                  Policy OID : SSL
                  Trust Settings Result : kSecTrustSettingsResultTrustRoot
            Cert 5: Trusted Leaf Not CA
               Number of trust settings : 1
               Trust Setting 0:
                  Policy OID : SSL
                  Trust Settings Result : kSecTrustSettingsResultTrustRoot
            Cert 6: Trusted Expired SSL CA
               Number of trust settings : 1
               Trust Setting 0:
                  Policy OID : SSL
                  Trust Settings Result : kSecTrustSettingsResultTrustRoot
            Cert 7: Admin Trusted User Denied CA
               Number of trust settings : 1
               Trust Setting 0:
                  Policy OID : SSL
                  Trust Settings Result : kSecTrustSettingsResultTrustRoot
        """.trimIndent()

        val userDump = """
            Cert 0: Distrusted Built-In Root CA
               Number of trust settings : 1
               Trust Setting 0:
                  Policy OID : SSL
                  Trust Settings Result : kSecTrustSettingsResultDeny
            Cert 1: Admin Trusted User Denied CA
               Number of trust settings : 1
               Trust Setting 0:
                  Policy OID : SSL
                  Trust Settings Result : kSecTrustSettingsResultDeny
        """.trimIndent()

        val policy = DesktopCaBundleExporter.parseMacOsTrustSettings(userDump = userDump, adminDump = adminDump)
        assertTrue(policy.isDenied(appleRootDenied))
        assertTrue(policy.isDenied(sysCssmDenied))
        assertTrue(policy.isDenied(sysNeverTrust))
        assertTrue("User Deny must override Admin TrustRoot", policy.isDenied(sysAdminTrustedUserDenied))
        assertFalse(policy.hasExplicitSslRootTrust(sysUnconfigured))
        assertFalse(policy.hasExplicitSslRootTrust(sysCodeSignOnly))
        assertFalse(policy.hasExplicitSslRootTrust(sysHostScoped))
        assertTrue(policy.hasExplicitSslRootTrust(sysExplicitSslCa))

        val filtered = DesktopCaBundleExporter.filterMacOsKeychainCertificates(
            systemRootCerts = listOf(appleRootValid, appleRootDenied),
            systemKeychainCerts = listOf(
                sysCssmDenied,
                sysNeverTrust,
                sysUnconfigured,
                sysCodeSignOnly,
                sysHostScoped,
                sysExplicitSslCa,
                sysExplicitSslLeaf,
                sysExplicitSslExpired,
                sysAdminTrustedUserDenied,
            ),
            trustPolicy = policy,
            now = now,
        )
        assertEquals(
            setOf(appleRootValid.subjectX500Principal, sysExplicitSslCa.subjectX500Principal),
            filtered.map { it.subjectX500Principal }.toSet(),
        )
    }

    @Test
    fun macOsTrustSettingsAcceptsAppleX509BasicAndOmittedResultType() {
        val nowMs = System.currentTimeMillis()
        val now = Date(nowMs)
        val dayMs = 86_400_000L

        val appleX509BasicCa = generateCert("CN=Apple X509 Basic Root CA", isCa = true, Date(nowMs - dayMs), Date(nowMs + 365 * dayMs))
        val x509BasicCa = generateCert("CN=X509 Basic Root CA", isCa = true, Date(nowMs - dayMs), Date(nowMs + 365 * dayMs))
        val omittedResultSslCa = generateCert("CN=Omitted Result SSL CA", isCa = true, Date(nowMs - dayMs), Date(nowMs + 365 * dayMs))
        val omittedResultBasicCa = generateCert("CN=Omitted Result Apple X509 Basic CA", isCa = true, Date(nowMs - dayMs), Date(nowMs + 365 * dayMs))
        val omittedResultCodeSignCa = generateCert("CN=Omitted Result Code Signing CA", isCa = true, Date(nowMs - dayMs), Date(nowMs + 365 * dayMs))
        val deniedAppleX509BasicCa = generateCert("CN=Denied Apple X509 Basic CA", isCa = true, Date(nowMs - dayMs), Date(nowMs + 365 * dayMs))

        val adminDump = """
            SecTrustSettingsCopyCertificates: found 6 certs
            Cert 0: Apple X509 Basic Root CA
               Number of trust settings : 1
               Trust Setting 0:
                  Policy OID : Apple X509 Basic
                  Result Type : kSecTrustSettingsResultTrustRoot
            Cert 1: X509 Basic Root CA
               Number of trust settings : 1
               Trust Setting 0:
                  Policy OID : X509 Basic
                  Trust Settings Result : kSecTrustSettingsResultTrustAsRoot
            Cert 2: Omitted Result SSL CA
               Number of trust settings : 1
               Trust Setting 0:
                  Policy OID : SSL
            Cert 3: Omitted Result Apple X509 Basic CA
               Number of trust settings : 1
               Trust Setting 0:
                  Policy OID : Apple X509 Basic
            Cert 4: Omitted Result Code Signing CA
               Number of trust settings : 1
               Trust Setting 0:
                  Policy OID : Code Signing
            Cert 5: Denied Apple X509 Basic CA
               Number of trust settings : 1
               Trust Setting 0:
                  Policy OID : Apple X509 Basic
                  Result Type : kSecTrustSettingsResultDeny
        """.trimIndent()

        val policy = DesktopCaBundleExporter.parseMacOsTrustSettings(userDump = "", adminDump = adminDump)
        assertTrue(policy.hasExplicitSslRootTrust(appleX509BasicCa))
        assertTrue(policy.hasExplicitSslRootTrust(x509BasicCa))
        assertTrue(policy.hasExplicitSslRootTrust(omittedResultSslCa))
        assertTrue(policy.hasExplicitSslRootTrust(omittedResultBasicCa))
        assertFalse(policy.hasExplicitSslRootTrust(omittedResultCodeSignCa))
        assertTrue(policy.isDenied(deniedAppleX509BasicCa))
        assertFalse(policy.hasExplicitSslRootTrust(deniedAppleX509BasicCa))

        val filtered = DesktopCaBundleExporter.filterMacOsKeychainCertificates(
            systemRootCerts = emptyList(),
            systemKeychainCerts = listOf(
                appleX509BasicCa,
                x509BasicCa,
                omittedResultSslCa,
                omittedResultBasicCa,
                omittedResultCodeSignCa,
                deniedAppleX509BasicCa,
            ),
            trustPolicy = policy,
            now = now,
        )
        assertEquals(
            setOf(
                appleX509BasicCa.subjectX500Principal,
                x509BasicCa.subjectX500Principal,
                omittedResultSslCa.subjectX500Principal,
                omittedResultBasicCa.subjectX500Principal,
            ),
            filtered.map { it.subjectX500Principal }.toSet(),
        )
    }

    // ---------------------------------------------------------------- VP2-DSK-04: Linux env vars & memoization

    @Test
    fun linuxCaLoaderHonorsSslCertFileAndSslCertDirAndStopsAfterFirstValidDistroBundle() {
        val tempDir = Files.createTempDirectory("dialbird-linux-ca-").toFile()
        try {
            val nowMs = System.currentTimeMillis()
            val dayMs = 86_400_000L
            val caDistro1 = generateCert("CN=Distro Bundle One CA", isCa = true, Date(nowMs - dayMs), Date(nowMs + 365 * dayMs))
            val caDistro2 = generateCert("CN=Distro Bundle Two CA", isCa = true, Date(nowMs - dayMs), Date(nowMs + 365 * dayMs))
            val caEnvFile = generateCert("CN=SSL_CERT_FILE Custom CA", isCa = true, Date(nowMs - dayMs), Date(nowMs + 365 * dayMs))
            val caEnvDir = generateCert("CN=SSL_CERT_DIR Custom CA", isCa = true, Date(nowMs - dayMs), Date(nowMs + 365 * dayMs))

            val bundle1 = File(tempDir, "distro1.crt").apply {
                writeText(DesktopCaBundleExporter.formatPurePemBundle(listOf(caDistro1)), StandardCharsets.US_ASCII)
            }
            val bundle2 = File(tempDir, "distro2.crt").apply {
                writeText(DesktopCaBundleExporter.formatPurePemBundle(listOf(caDistro2)), StandardCharsets.US_ASCII)
            }
            val envFile = File(tempDir, "custom-bundle.pem").apply {
                writeText(DesktopCaBundleExporter.formatPurePemBundle(listOf(caEnvFile)), StandardCharsets.US_ASCII)
            }
            val envDir = File(tempDir, "cert-dir").apply { mkdirs() }
            File(envDir, "local-ca.pem").writeText(
                DesktopCaBundleExporter.formatPurePemBundle(listOf(caEnvDir)),
                StandardCharsets.US_ASCII,
            )

            // 1. Without SSL_CERT_FILE: stops after the FIRST valid distro bundle (bundle2 is not parsed).
            val distroOnly = DesktopCaBundleExporter.loadLinuxCaCerts(
                sslCertFileEnv = null,
                sslCertDirEnv = null,
                distroBundlePaths = listOf(File(tempDir, "missing.crt").absolutePath, bundle1.absolutePath, bundle2.absolutePath),
                customCertDirs = emptyList(),
                fallbackCertsDir = File(tempDir, "no-fallback").absolutePath,
            )
            assertEquals(listOf(caDistro1.subjectX500Principal), distroOnly.map { it.subjectX500Principal })

            // 2. With SSL_CERT_FILE and SSL_CERT_DIR: honors both and does not redundantly parse distro bundles.
            val envLoaded = DesktopCaBundleExporter.loadLinuxCaCerts(
                sslCertFileEnv = envFile.absolutePath,
                sslCertDirEnv = envDir.absolutePath,
                distroBundlePaths = listOf(bundle1.absolutePath, bundle2.absolutePath),
                customCertDirs = emptyList(),
                fallbackCertsDir = File(tempDir, "no-fallback").absolutePath,
            )
            assertEquals(
                setOf(caEnvFile.subjectX500Principal, caEnvDir.subjectX500Principal),
                envLoaded.map { it.subjectX500Principal }.toSet(),
            )
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun validatePemBundleFileAndExportDefaultCaBundleMemoizeAndInvalidateOnFileChange() {
        val tempDir = Files.createTempDirectory("dialbird-ca-memo-").toFile()
        try {
            val pemFile = File(tempDir, "ca-bundle.pem")
            val first = DesktopCaBundleExporter.exportDefaultCaBundle(pemFile)
            assertTrue(first.certificateCount >= 1)
            assertEquals(1, DesktopCaBundleExporter.exportCountForTest.get())
            assertEquals(1, DesktopCaBundleExporter.validationParseCountForTest.get())

            // Repeat export on unchanged file hits export memoization cache (0 extra exports or parses).
            val second = DesktopCaBundleExporter.exportDefaultCaBundle(pemFile)
            assertEquals(first, second)
            assertEquals(1, DesktopCaBundleExporter.exportCountForTest.get())
            assertEquals(1, DesktopCaBundleExporter.validationParseCountForTest.get())

            // Repeated validatePemBundleFile hits validation memoization cache.
            repeat(3) {
                val validated = DesktopCaBundleExporter.validatePemBundleFile(pemFile)
                assertEquals(first.certificateCount, validated.size)
            }
            assertEquals(1, DesktopCaBundleExporter.validationParseCountForTest.get())

            // Mutate file length & mtime -> invalidates both validation and export caches.
            pemFile.appendText("\n", StandardCharsets.US_ASCII)
            pemFile.setLastModified(pemFile.lastModified() + 5_000L)
            val reparsed = DesktopCaBundleExporter.validatePemBundleFile(pemFile)
            assertEquals(first.certificateCount, reparsed.size)
            assertEquals(2, DesktopCaBundleExporter.validationParseCountForTest.get())

            val reexported = DesktopCaBundleExporter.exportDefaultCaBundle(pemFile)
            assertEquals(first.certificateCount, reexported.certificateCount)
            assertEquals(2, DesktopCaBundleExporter.exportCountForTest.get())
        } finally {
            tempDir.deleteRecursively()
        }
    }

    // ---------------------------------------------------------------- VP1-DSK-03 & VP2-DSK-03: LibMpvNative

    @Test
    fun renderParamLayoutComputesStrideAndDataOffsetFromPointerSize() {
        val layout32 = LibMpvNative.computeRenderParamLayout(pointerSize = 4)
        assertEquals(4, layout32.pointerSize)
        assertEquals(4L, layout32.dataOffset)
        assertEquals(8L, layout32.entrySize)

        val layout64 = LibMpvNative.computeRenderParamLayout(pointerSize = 8)
        assertEquals(8, layout64.pointerSize)
        assertEquals(8L, layout64.dataOffset)
        assertEquals(16L, layout64.entrySize)

        val expectedHost = LibMpvNative.computeRenderParamLayout(Native.POINTER_SIZE)
        val paramList = LibMpvNative.RenderParamList(4)
        assertEquals(expectedHost.entrySize, paramList.entrySize)
        assertEquals(expectedHost.dataOffset, paramList.dataOffset)
        assertEquals(4L * expectedHost.entrySize, paramList.memory.size())
    }

    @Test
    fun singlePassLgplScannerDetectsCrossChunkBoundaryMarkersAndCachesAuditVerdict() {
        val tempDir = Files.createTempDirectory("dialbird-lgpl-cache-").toFile()
        try {
            // 1. Marker split directly across the 256 KB streaming read boundary + mixed-case marker.
            val boundaryFile = File(tempDir, "libmpv-boundary.dll")
            val payload = ByteArray(300 * 1024) { 0x20 }
            val splitMarker = "--enable-gpl".toByteArray(StandardCharsets.US_ASCII)
            System.arraycopy(splitMarker, 0, payload, (256 * 1024) - 5, splitMarker.size)
            val mixedMarker = "X265_Encoder_Open".toByteArray(StandardCharsets.US_ASCII)
            System.arraycopy(mixedMarker, 0, payload, 280 * 1024, mixedMarker.size)
            boundaryFile.writeBytes(payload)

            val tainted = LibMpvNative.verifyLgplBinary(boundaryFile)
            assertFalse(tainted.isLgplVerified)
            assertTrue("--enable-gpl" in tainted.gplMarkersFound)
            assertTrue("x265_encoder_open" in tainted.gplMarkersFound)

            // 2. Clean binary verdict cached in memory and persisted via optional stamp file keyed by (path, size, mtime, sha256).
            LibMpvNative.clearLgplAuditCacheForTest()
            val cleanFile = File(tempDir, "libmpv-clean.dll").apply {
                writeBytes("PE..Configuration: -Dgpl=false\nList of enabled features: ffmpeg libplacebo\n".toByteArray(StandardCharsets.US_ASCII))
            }
            val stampFile = File(tempDir, "lgpl-audit.stamp")

            val r1 = LibMpvNative.verifyLgplBinaryWithCache(cleanFile, stampFile)
            assertTrue(r1.isLgplVerified)
            assertEquals(1, LibMpvNative.lgplScanCountForTest.get())
            val key = LibMpvNative.cachedAuditKeyForTest(cleanFile)
            assertNotNull(key)
            assertEquals(cleanFile.canonicalPath, key!!.canonicalPath)
            assertEquals(cleanFile.length(), key.fileSize)
            assertEquals(cleanFile.lastModified(), key.lastModifiedMillis)
            assertEquals(64, key.sha256.length)
            assertTrue(stampFile.isFile)

            // In-memory cache hit skips scanning completely.
            val r2 = LibMpvNative.verifyLgplBinaryWithCache(cleanFile, stampFile)
            assertTrue(r2.isLgplVerified)
            assertEquals(1, LibMpvNative.lgplScanCountForTest.get())

            // Cold-start reload from stamp file verifies SHA-256 and skips Aho-Corasick rescan.
            LibMpvNative.clearLgplAuditCacheForTest()
            val r3 = LibMpvNative.verifyLgplBinaryWithCache(cleanFile, stampFile)
            assertTrue(r3.isLgplVerified)
            assertEquals(0, LibMpvNative.lgplScanCountForTest.get())

            // Replacing file contents with GPL marker invalidates cache and triggers a fresh scan.
            cleanFile.writeBytes("PE..Configuration: -Dgpl=false\ncontaminated-with-libx264-marker..".toByteArray(StandardCharsets.US_ASCII))
            cleanFile.setLastModified(cleanFile.lastModified() + 5_000L)
            val r4 = LibMpvNative.verifyLgplBinaryWithCache(cleanFile, stampFile)
            assertFalse(r4.isLgplVerified)
            assertTrue("libx264" in r4.gplMarkersFound)
            assertEquals(1, LibMpvNative.lgplScanCountForTest.get())

            // L223: reject mpv 'gpl' feature token, missing -Dgpl=false, and librubberband.
            val gplFeatFile = File(tempDir, "libmpv-gpl-feat.dll").apply {
                writeBytes("Configuration: -Dgpl=false\nList of enabled features: ffmpeg gpl libplacebo\n".toByteArray(StandardCharsets.US_ASCII))
            }
            val rFeat = LibMpvNative.verifyLgplBinary(gplFeatFile)
            assertFalse(rFeat.isLgplVerified)
            assertTrue("mpv-feature:gpl" in rFeat.gplMarkersFound)

            val missingOptFile = File(tempDir, "libmpv-no-dgpl.dll").apply {
                writeBytes("PE..stripped-default-gpl-mpv..".toByteArray(StandardCharsets.US_ASCII))
            }
            val rMissing = LibMpvNative.verifyLgplBinary(missingOptFile)
            assertFalse(rMissing.isLgplVerified)
            assertTrue("missing:-Dgpl=false" in rMissing.gplMarkersFound)

            val rubberbandFile = File(tempDir, "libmpv-rubberband.dll").apply {
                writeBytes("Configuration: -Dgpl=false\nlibrubberband\n".toByteArray(StandardCharsets.US_ASCII))
            }
            val rRb = LibMpvNative.verifyLgplBinary(rubberbandFile)
            assertFalse(rRb.isLgplVerified)
            assertTrue("librubberband" in rRb.gplMarkersFound)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    // ---------------------------------------------------------------- Pure-JDK X.509 v3 test cert builder

    private fun generateCert(
        subjectDn: String,
        isCa: Boolean,
        notBefore: Date,
        notAfter: Date,
    ): X509Certificate {
        val kp = KeyPairGenerator.getInstance("EC").apply { initialize(256) }.generateKeyPair()
        val serial = ByteArray(16).also(SecureRandom()::nextBytes).apply {
            this[0] = ((this[0].toInt() and 0x7F) or 0x01).toByte()
        }
        val sigAlgId = derSeq(derTlv(0x06, byteArrayOf(0x2A, 0x86.toByte(), 0x48, 0xCE.toByte(), 0x3D, 0x04, 0x03, 0x02)))
        val principalDer = X500Principal(subjectDn).encoded
        val validity = derSeq(derTime(notBefore), derTime(notAfter))
        val bcValue = if (isCa) derSeq(derTlv(0x01, byteArrayOf(0xFF.toByte()))) else derSeq()
        val basicConstraintsExt = derSeq(
            derTlv(0x06, byteArrayOf(0x55, 0x1D, 0x13)),
            derTlv(0x01, byteArrayOf(0xFF.toByte())),
            derTlv(0x04, bcValue),
        )
        val extensions = derTlv(0xA3, derSeq(basicConstraintsExt))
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
