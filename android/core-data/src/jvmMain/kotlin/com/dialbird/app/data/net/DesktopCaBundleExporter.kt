package com.dialbird.app.data.net

import com.dialbird.app.data.desktop.DesktopOs
import com.dialbird.app.data.desktop.detectDesktopOs
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.KeyStore
import java.security.MessageDigest
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.util.Base64
import java.util.Collections
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.logging.Level
import java.util.logging.Logger
import javax.naming.ldap.LdapName
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager

/**
 * Exports trusted Desktop OS CA root certificates into a pure X.509 PEM bundle (`tls-ca-file`)
 * for `libmpv` / FFmpeg TLS verification across Windows (`Windows-ROOT`), macOS (System Roots /
 * trust-settings-verified Keychain CAs), and Linux (`SSL_CERT_FILE` / distro bundles / `SSL_CERT_DIR`
 * + JVM [X509TrustManager]).
 *
 * Strictly enforces CA basic constraints (`basicConstraints >= 0`), certificate validity dates
 * (`checkValidity`), Windows `Disallowed` certificate exclusions, and macOS Deny / Never Trust
 * trust-settings exclusions across all OSes, and fails CLOSED on export or validation errors
 * rather than disabling `tls-verify`.
 */
object DesktopCaBundleExporter {
    private const val MAX_PEM_BYTES = 16 * 1024 * 1024
    private const val MAX_SINGLE_CERT_FILE_BYTES = 256_000L
    private const val MAX_DIR_CERT_FILES = 512
    private const val MAX_CUSTOM_DIR_CERT_FILES = 128
    private const val MAX_CACHED_BUNDLES = 16
    private const val PROCESS_TIMEOUT_SEC = 10L
    private val log: Logger = Logger.getLogger("com.dialbird.app.tls")
    private val PEM_BLOCK_RE = Regex("""-----BEGIN ([A-Z0-9 ]+)-----(.*?)-----END \1-----""", RegexOption.DOT_MATCHES_ALL)
    private val MAC_CERT_HEADER_RE = Regex("""^Cert\s+\d+\s*:\s*(.+)$""")
    private val MAC_HEX_FINGERPRINT_RE = Regex("""^[0-9a-fA-F]{40}$|^[0-9a-fA-F]{64}$""")

    private val DEFAULT_LINUX_BUNDLE_PATHS = listOf(
        "/etc/ssl/certs/ca-certificates.crt",
        "/etc/pki/tls/certs/ca-bundle.crt",
        "/etc/ssl/ca-bundle.pem",
        "/etc/ssl/cert.pem",
    )
    private val DEFAULT_LINUX_CUSTOM_CERT_DIRS = listOf(
        "/usr/local/share/ca-certificates",
    )

    private data class BundleFileStamp(
        val canonicalPath: String,
        val length: Long,
        val lastModified: Long,
    )

    private data class CachedValidatedBundle(
        val stamp: BundleFileStamp,
        val certs: List<X509Certificate>,
    )

    private data class ExportCacheKey(
        val canonicalPath: String,
        val os: DesktopOs,
    )

    private data class CachedExportResult(
        val stamp: BundleFileStamp,
        val result: ExportResult,
    )

    private val validatedBundleCache = ConcurrentHashMap<String, CachedValidatedBundle>()
    private val exportedBundleCache = ConcurrentHashMap<ExportCacheKey, CachedExportResult>()

    val validationParseCountForTest = AtomicInteger(0)
    val exportCountForTest = AtomicInteger(0)

    fun clearCachesForTest() {
        validatedBundleCache.clear()
        exportedBundleCache.clear()
        validationParseCountForTest.set(0)
        exportCountForTest.set(0)
    }

    data class ExportResult(
        val pemFile: File,
        val certificateCount: Int,
        val sha256Fingerprint: String,
    )

    data class MacOsTrustPolicy(
        val deniedSubjectNames: Set<String> = emptySet(),
        val deniedFingerprints: Set<String> = emptySet(),
        val explicitSslTrustedSubjectNames: Set<String> = emptySet(),
        val explicitSslTrustedFingerprints: Set<String> = emptySet(),
    ) {
        val hasDenyRules: Boolean
            get() = deniedFingerprints.isNotEmpty() || deniedSubjectNames.isNotEmpty()

        fun isDenied(cert: X509Certificate): Boolean {
            val fps = certificateFingerprints(cert)
            if (fps.any { it in deniedFingerprints }) return true
            val labels = certificateSubjectLabels(cert)
            return labels.any { it in deniedSubjectNames }
        }

        fun hasExplicitSslRootTrust(cert: X509Certificate): Boolean {
            if (isDenied(cert)) return false
            val fps = certificateFingerprints(cert)
            if (fps.any { it in explicitSslTrustedFingerprints }) return true
            val labels = certificateSubjectLabels(cert)
            return labels.any { it in explicitSslTrustedSubjectNames }
        }
    }

    internal data class ValidatedMergedCaBundle(
        val certificates: List<X509Certificate>,
        val macOsTrustPolicy: MacOsTrustPolicy? = null,
        val osCertificateCount: Int = 0,
    )

    fun exportDefaultCaBundle(
        targetFile: File,
        os: DesktopOs = detectDesktopOs(),
    ): ExportResult {
        val canonPath = canonicalPathOf(targetFile)
        val cacheKey = ExportCacheKey(canonPath, os)
        if (targetFile.isFile) {
            val currentStamp = fileStampOf(targetFile, canonPath)
            val cached = exportedBundleCache[cacheKey]
            if (cached != null && cached.stamp == currentStamp) {
                return cached.result
            }
        }
        val result = exportCaBundlePem(
            targetFile = targetFile,
            os = os,
        )
        if (targetFile.isFile) {
            val newStamp = fileStampOf(targetFile, canonPath)
            if (exportedBundleCache.size >= MAX_CACHED_BUNDLES) {
                exportedBundleCache.clear()
            }
            exportedBundleCache[cacheKey] = CachedExportResult(newStamp, result)
        }
        return result
    }

    private val defaultMacKeychainCertsProvider: () -> List<X509Certificate> = ::loadMacKeychainCerts
    private val defaultLinuxCaCertsProvider: () -> List<X509Certificate> = ::loadDefaultLinuxCaCerts

    /**
     * Loads and merges JVM trust-store roots with OS-managed CA certificates for [os], strictly
     * enforcing X.509 CA constraints (`basicConstraints >= 0`), validity dates (`checkValidity`),
     * Windows `Disallowed` exclusions, and macOS Keychain Deny / Never Trust exclusions across
     * BOTH JVM `cacerts` and OS roots.
     *
     * Shared by [exportCaBundlePem] (`libmpv` `tls-ca-file`) and [ProxyTrustStore]
     * (`OriginBoundPlaybackProxy`) so Deny policies are enforced consistently on every TLS path.
     */
    internal fun loadValidatedMergedCaCertificates(
        os: DesktopOs = detectDesktopOs(),
        trustManagerCertsProvider: () -> List<X509Certificate> = ::loadDefaultTrustManagerCerts,
        windowsRootCertsProvider: () -> List<X509Certificate> = ::loadWindowsRootCerts,
        macKeychainCertsProvider: () -> List<X509Certificate> = defaultMacKeychainCertsProvider,
        linuxCaCertsProvider: () -> List<X509Certificate> = defaultLinuxCaCertsProvider,
        macTrustPolicyProvider: (() -> MacOsTrustPolicy?)? = null,
        windowsDisallowedThumbprintsProvider: (() -> Set<String>?)? = null,
        now: Date = Date(),
    ): ValidatedMergedCaBundle {
        val macPolicy = when {
            os != DesktopOs.MACOS -> null
            macTrustPolicyProvider != null -> macTrustPolicyProvider()
            macKeychainCertsProvider === defaultMacKeychainCertsProvider -> loadMacOsTrustPolicy()
            else -> null
        }
        val windowsDisallowed: Set<String>? = when {
            os != DesktopOs.WINDOWS -> emptySet()
            windowsDisallowedThumbprintsProvider != null -> runCatching {
                windowsDisallowedThumbprintsProvider()
            }.getOrElse { t ->
                log.log(
                    Level.WARNING,
                    "CA bundle export: reading Windows ${DesktopSystemTrust.WINDOWS_DISALLOWED_STORE_NAME} store threw (${t.javaClass.simpleName}); failing closed",
                )
                null
            }
            DesktopSystemTrust.isWindowsOs() -> DesktopSystemTrust.loadWindowsDisallowedThumbprints()
            else -> emptySet()
        }
        if (windowsDisallowed == null) {
            log.warning(
                "CA bundle export: Windows ${DesktopSystemTrust.WINDOWS_DISALLOWED_STORE_NAME} store could not be read; failing closed",
            )
            return ValidatedMergedCaBundle(
                certificates = emptyList(),
                macOsTrustPolicy = macPolicy,
                osCertificateCount = 0,
            )
        }
        val collected = ArrayList<X509Certificate>()
        collected.addAll(trustManagerCertsProvider())
        val osCerts = when (os) {
            DesktopOs.WINDOWS -> windowsRootCertsProvider()
            DesktopOs.MACOS -> if (macPolicy != null && macKeychainCertsProvider === defaultMacKeychainCertsProvider) {
                loadMacKeychainCertsWithPolicy(macPolicy)
            } else {
                macKeychainCertsProvider()
            }
            DesktopOs.LINUX -> linuxCaCertsProvider()
        }
        if (osCerts.isEmpty()) {
            // Not fatal (the JDK roots are still available), but OS-only roots will not verify.
            log.warning("CA bundle export: no OS trust-store roots found for $os; using JDK roots only")
        }
        collected.addAll(osCerts)
        val deniedFingerprints = if (windowsDisallowed.isEmpty()) {
            macPolicy?.deniedFingerprints.orEmpty()
        } else {
            macPolicy?.deniedFingerprints.orEmpty() + windowsDisallowed
        }
        val uniqueCerts = deduplicateAndValidate(
            certs = collected,
            now = now,
            deniedFingerprints = deniedFingerprints,
            deniedSubjectNames = macPolicy?.deniedSubjectNames.orEmpty(),
        )
        return ValidatedMergedCaBundle(
            certificates = uniqueCerts,
            macOsTrustPolicy = macPolicy,
            osCertificateCount = osCerts.size,
        )
    }

    fun exportCaBundlePem(
        targetFile: File,
        os: DesktopOs = detectDesktopOs(),
        trustManagerCertsProvider: () -> List<X509Certificate> = ::loadDefaultTrustManagerCerts,
        windowsRootCertsProvider: () -> List<X509Certificate> = ::loadWindowsRootCerts,
        macKeychainCertsProvider: () -> List<X509Certificate> = defaultMacKeychainCertsProvider,
        linuxCaCertsProvider: () -> List<X509Certificate> = defaultLinuxCaCertsProvider,
        windowsDisallowedThumbprintsProvider: (() -> Set<String>?)? = null,
    ): ExportResult {
        exportCountForTest.incrementAndGet()
        val uniqueCerts = loadValidatedMergedCaCertificates(
            os = os,
            trustManagerCertsProvider = trustManagerCertsProvider,
            windowsRootCertsProvider = windowsRootCertsProvider,
            macKeychainCertsProvider = macKeychainCertsProvider,
            linuxCaCertsProvider = linuxCaCertsProvider,
            windowsDisallowedThumbprintsProvider = windowsDisallowedThumbprintsProvider,
        ).certificates
        if (uniqueCerts.isEmpty()) {
            throw IllegalStateException("No valid trusted OS CA certificates available to export for $os")
        }

        val pemText = formatPurePemBundle(uniqueCerts)
        val parent = targetFile.parentFile ?: File(".")
        if (!parent.exists() && !parent.mkdirs() && !parent.isDirectory) {
            throw IllegalStateException("Unable to create CA bundle parent directory: $parent")
        }
        val tmpFile = Files.createTempFile(parent.toPath(), ".${targetFile.name}.", ".tmp").toFile()
        try {
            tmpFile.writeText(pemText, StandardCharsets.US_ASCII)
            try {
                Files.move(
                    tmpFile.toPath(),
                    targetFile.toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE,
                )
            } catch (_: Throwable) {
                Files.move(
                    tmpFile.toPath(),
                    targetFile.toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                )
            }
        } catch (t: Throwable) {
            runCatching { tmpFile.delete() }
            throw IllegalStateException("Failed to write CA bundle PEM to $targetFile", t)
        }

        // Invalidate any stale entry for this path before validating the freshly written file once,
        // which also populates the memoized cache for subsequent reads.
        val canonPath = canonicalPathOf(targetFile)
        validatedBundleCache.remove(canonPath)
        val verified = validatePemBundleFile(targetFile)
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(pemText.toByteArray(StandardCharsets.US_ASCII))
            .joinToString("") { "%02x".format(it) }
        return ExportResult(
            pemFile = targetFile,
            certificateCount = verified.size,
            sha256Fingerprint = digest,
        )
    }

    fun validatePemBundleFile(file: File): List<X509Certificate> {
        if (!file.isFile) {
            throw IllegalStateException("CA PEM bundle does not exist: $file")
        }
        val len = file.length()
        if (len <= 0L || len > MAX_PEM_BYTES) {
            throw IllegalStateException("CA PEM bundle size out of bounds ($len bytes): $file")
        }
        val canonPath = canonicalPathOf(file)
        val stamp = BundleFileStamp(canonPath, len, file.lastModified())
        val cached = validatedBundleCache[canonPath]
        if (cached != null && cached.stamp == stamp) {
            return cached.certs
        }
        validationParseCountForTest.incrementAndGet()
        val text = file.readText(StandardCharsets.US_ASCII)
        val parsed = Collections.unmodifiableList(parseAndValidatePurePem(text))
        if (validatedBundleCache.size >= MAX_CACHED_BUNDLES) {
            validatedBundleCache.clear()
        }
        validatedBundleCache[canonPath] = CachedValidatedBundle(stamp, parsed)
        return parsed
    }

    fun parseAndValidatePurePem(pemText: String): List<X509Certificate> {
        if (pemText.isBlank()) {
            throw IllegalStateException("CA PEM bundle is empty")
        }
        val certFactory = CertificateFactory.getInstance("X.509")
        val decoder = Base64.getMimeDecoder()
        val certs = ArrayList<X509Certificate>()
        var lastEnd = 0
        for (match in PEM_BLOCK_RE.findAll(pemText)) {
            val gap = pemText.substring(lastEnd, match.range.first)
            if (gap.isNotBlank()) {
                throw IllegalStateException("CA PEM bundle contains unexpected non-PEM text")
            }
            lastEnd = match.range.last + 1
            val label = match.groupValues[1].trim()
            if (label != "CERTIFICATE") {
                throw IllegalStateException("CA PEM bundle contains forbidden PEM block: $label")
            }
            val b64Body = match.groupValues[2].trim()
            if (b64Body.isEmpty()) {
                throw IllegalStateException("CA PEM bundle contains empty CERTIFICATE block")
            }
            val der = try {
                decoder.decode(b64Body)
            } catch (t: Throwable) {
                throw IllegalStateException("CA PEM bundle contains malformed Base64 certificate data", t)
            }
            val parsed = try {
                certFactory.generateCertificate(ByteArrayInputStream(der)) as X509Certificate
            } catch (t: Throwable) {
                throw IllegalStateException("CA PEM bundle contains invalid X.509 certificate", t)
            }
            certs.add(parsed)
        }
        if (lastEnd < pemText.length && pemText.substring(lastEnd).isNotBlank()) {
            throw IllegalStateException("CA PEM bundle contains trailing non-PEM text")
        }
        if (certs.isEmpty()) {
            throw IllegalStateException("CA PEM bundle contains zero valid X.509 certificates")
        }
        return certs
    }

    fun formatPurePemBundle(certs: List<X509Certificate>): String {
        val encoder = Base64.getMimeEncoder(64, "\n".toByteArray(StandardCharsets.US_ASCII))
        return buildString(certs.size * 1500) {
            for (cert in certs) {
                append("-----BEGIN CERTIFICATE-----\n")
                append(encoder.encodeToString(cert.encoded))
                append("\n-----END CERTIFICATE-----\n")
            }
        }
    }

    /**
     * Deduplicates and strictly validates candidate CA root certificates across ALL OSes:
     * - Must re-parse cleanly as X.509 DER.
     * - Must carry CA `basicConstraints >= 0` (excludes non-CA leaf certificates).
     * - Must pass `checkValidity(now)` (excludes expired and not-yet-valid certificates).
     * - Must not match any explicitly denied fingerprint or subject label (macOS Deny / Never Trust).
     */
    fun filterAndDeduplicateCaCertificates(
        certs: List<X509Certificate>,
        now: Date = Date(),
        deniedFingerprints: Set<String> = emptySet(),
        deniedSubjectNames: Set<String> = emptySet(),
    ): List<X509Certificate> {
        val cf = CertificateFactory.getInstance("X.509")
        val sha256Digest = MessageDigest.getInstance("SHA-256")
        val sha1Digest = if (deniedFingerprints.isNotEmpty()) MessageDigest.getInstance("SHA-1") else null
        val normalizedDeniedFps = if (deniedFingerprints.isEmpty()) {
            emptySet()
        } else {
            deniedFingerprints.map { it.replace(":", "").replace(" ", "").trim().lowercase(Locale.ROOT) }.toSet()
        }
        val normalizedDeniedSubjects = if (deniedSubjectNames.isEmpty()) {
            emptySet()
        } else {
            deniedSubjectNames.map { it.trim().lowercase(Locale.ROOT) }.filter { it.isNotEmpty() }.toSet()
        }
        val seen = HashSet<String>()
        val out = ArrayList<X509Certificate>(certs.size)
        for (cert in certs) {
            val encoded = runCatching { cert.encoded }.getOrNull() ?: continue
            if (encoded.isEmpty()) continue
            val verified = runCatching {
                cf.generateCertificate(ByteArrayInputStream(encoded)) as X509Certificate
            }.getOrNull() ?: continue
            // Reject non-CA leaf certificates (basicConstraints == -1).
            if (verified.basicConstraints < 0) continue
            // Reject expired and not-yet-valid certificates.
            if (runCatching { verified.checkValidity(now) }.isFailure) continue
            val fp256 = hexDigest(sha256Digest, encoded)
            if (normalizedDeniedFps.isNotEmpty()) {
                if (fp256 in normalizedDeniedFps) continue
                val fp1 = sha1Digest?.let { hexDigest(it, encoded) }
                if (fp1 != null && fp1 in normalizedDeniedFps) continue
            }
            if (normalizedDeniedSubjects.isNotEmpty()) {
                val labels = certificateSubjectLabels(verified)
                if (labels.any { it in normalizedDeniedSubjects }) continue
            }
            if (seen.add(fp256)) {
                out.add(verified)
            }
        }
        return out
    }

    internal fun deduplicateAndValidate(
        certs: List<X509Certificate>,
        now: Date = Date(),
        deniedFingerprints: Set<String> = emptySet(),
        deniedSubjectNames: Set<String> = emptySet(),
    ): List<X509Certificate> = filterAndDeduplicateCaCertificates(
        certs = certs,
        now = now,
        deniedFingerprints = deniedFingerprints,
        deniedSubjectNames = deniedSubjectNames,
    )

    /**
     * Parses `security dump-trust-settings` (user domain) and `security dump-trust-settings -d`
     * (admin domain) text outputs into a [MacOsTrustPolicy].
     *
     * Any certificate marked `kSecTrustSettingsResultDeny`, `CSSM_TP_ACTION_DENY`, `Deny`, or
     * `Never Trust` (globally or for SSL/X.509) is placed in the deny set. Only certificates with
     * explicit general SSL/root trust (`kSecTrustSettingsResultTrustRoot`,
     * `kSecTrustSettingsResultTrustAsRoot`, or unrestricted `Number of trust settings : 0` without
     * a single-host `Policy String`) are placed in the explicit SSL trust set.
     */
    fun parseMacOsTrustSettings(
        userDump: String?,
        adminDump: String?,
    ): MacOsTrustPolicy {
        val deniedNames = LinkedHashSet<String>()
        val deniedFps = LinkedHashSet<String>()
        val trustedNames = LinkedHashSet<String>()
        val trustedFps = LinkedHashSet<String>()

        fun parseSingleDump(rawDump: String?) {
            if (rawDump.isNullOrBlank()) return
            var currentLabel: String? = null
            val currentFps = LinkedHashSet<String>()
            var declaredCount: Int? = null
            var inSetting = false
            var settingPolicyOid: String? = null
            var settingPolicyString: String? = null
            var settingResult: String? = null
            var certHasDeny = false
            var certHasExplicitSslTrust = false

            fun finalizeSetting() {
                if (!inSetting) return
                val policyAllowed = settingPolicyOid == null || isSslOrBasicX509Policy(settingPolicyOid!!)
                val res = settingResult ?: "kSecTrustSettingsResultTrustRoot"
                if (policyAllowed) {
                    if (isMacDenyTrustResult(res)) {
                        certHasDeny = true
                    } else if (settingPolicyString.isNullOrBlank() && isMacTrustRootResult(res)) {
                        certHasExplicitSslTrust = true
                    }
                }
                inSetting = false
                settingPolicyOid = null
                settingPolicyString = null
                settingResult = null
            }

            fun finalizeCert() {
                finalizeSetting()
                val label = currentLabel?.trim()?.lowercase(Locale.ROOT)?.takeIf { it.isNotEmpty() }
                if (label != null || currentFps.isNotEmpty()) {
                    // Per macOS SecTrustSettings docs, "Number of trust settings : 0" in user/admin domain
                    // denotes unrestricted "Always Trust" for that certificate.
                    val effectiveTrusted = !certHasDeny && (certHasExplicitSslTrust || declaredCount == 0)
                    if (certHasDeny) {
                        if (label != null) deniedNames.add(label)
                        deniedFps.addAll(currentFps)
                    } else if (effectiveTrusted) {
                        if (label != null) trustedNames.add(label)
                        trustedFps.addAll(currentFps)
                    }
                }
                currentLabel = null
                currentFps.clear()
                declaredCount = null
                certHasDeny = false
                certHasExplicitSslTrust = false
            }

            for (rawLine in rawDump.replace("\r\n", "\n").replace('\r', '\n').split('\n')) {
                val trimmed = rawLine.trim()
                if (trimmed.isEmpty()) continue
                val certMatch = MAC_CERT_HEADER_RE.matchEntire(trimmed)
                if (certMatch != null) {
                    finalizeCert()
                    currentLabel = certMatch.groupValues[1].trim()
                    continue
                }
                if (currentLabel == null && currentFps.isEmpty()) continue

                if (trimmed.startsWith("Trust Setting ", ignoreCase = true) && trimmed.endsWith(":")) {
                    finalizeSetting()
                    inSetting = true
                    continue
                }
                val colonIdx = trimmed.indexOf(':')
                if (colonIdx <= 0) continue
                val key = trimmed.substring(0, colonIdx).trim().lowercase(Locale.ROOT)
                val value = trimmed.substring(colonIdx + 1).trim()
                when {
                    key == "number of trust settings" -> {
                        declaredCount = value.toIntOrNull()
                    }
                    key == "sha-256" || key == "sha256" || key == "sha-256 hash" ||
                        key == "sha-1" || key == "sha1" || key == "sha-1 hash" -> {
                        val cleanHex = value.replace(":", "").replace(" ", "").lowercase(Locale.ROOT)
                        if (MAC_HEX_FINGERPRINT_RE.matches(cleanHex)) {
                            currentFps.add(cleanHex)
                        }
                    }
                    inSetting && key == "policy oid" -> {
                        settingPolicyOid = value
                    }
                    inSetting && key == "policy string" -> {
                        settingPolicyString = value
                    }
                    inSetting && (key == "trust settings result" || key == "result" || key == "result type") -> {
                        settingResult = value
                    }
                }
            }
            finalizeCert()
        }

        parseSingleDump(adminDump)
        parseSingleDump(userDump)

        // Deny ALWAYS wins across user and admin domains (fail-closed).
        trustedNames.removeAll(deniedNames)
        trustedFps.removeAll(deniedFps)

        return MacOsTrustPolicy(
            deniedSubjectNames = deniedNames,
            deniedFingerprints = deniedFps,
            explicitSslTrustedSubjectNames = trustedNames,
            explicitSslTrustedFingerprints = trustedFps,
        )
    }

    /**
     * Filters macOS Keychain certificates using [trustPolicy]:
     * - [systemRootCerts] (from Apple's `SystemRootCertificates.keychain`) are kept unless denied.
     * - [systemKeychainCerts] (from `/Library/Keychains/System.keychain` and `KeychainStore`) are
     *   accepted ONLY when [trustPolicy.hasExplicitSslRootTrust] is true (never blindly trusted).
     * - All surviving certificates pass [filterAndDeduplicateCaCertificates] (`basicConstraints >= 0`
     *   and `checkValidity(now)`).
     */
    fun filterMacOsKeychainCertificates(
        systemRootCerts: List<X509Certificate>,
        systemKeychainCerts: List<X509Certificate>,
        trustPolicy: MacOsTrustPolicy,
        now: Date = Date(),
    ): List<X509Certificate> {
        val accepted = ArrayList<X509Certificate>(systemRootCerts.size + systemKeychainCerts.size)
        for (cert in systemRootCerts) {
            if (!trustPolicy.isDenied(cert)) {
                accepted.add(cert)
            }
        }
        for (cert in systemKeychainCerts) {
            if (trustPolicy.hasExplicitSslRootTrust(cert)) {
                accepted.add(cert)
            }
        }
        return filterAndDeduplicateCaCertificates(
            certs = accepted,
            now = now,
            deniedFingerprints = trustPolicy.deniedFingerprints,
            deniedSubjectNames = trustPolicy.deniedSubjectNames,
        )
    }

    private fun isSslOrBasicX509Policy(rawPolicyOid: String): Boolean {
        val norm = rawPolicyOid.trim().lowercase(Locale.ROOT)
        return norm == "ssl" ||
            norm == "applessl" ||
            norm == "apple ssl" ||
            norm == "apple x509 basic" ||
            norm == "x509 basic" ||
            norm == "basic x.509" ||
            norm == "x509basic" ||
            norm == "1.2.840.113635.100.1.3" ||
            norm == "1.2.840.113635.100.1.2"
    }

    private fun isMacDenyTrustResult(rawResult: String): Boolean {
        val norm = rawResult.trim().lowercase(Locale.ROOT)
        return "deny" in norm ||
            "never trust" in norm ||
            norm == "ksectrustsettingsresultdeny" ||
            norm == "cssm_tp_action_deny" ||
            norm == "3"
    }

    private fun isMacTrustRootResult(rawResult: String): Boolean {
        val norm = rawResult.trim().lowercase(Locale.ROOT)
        return norm == "ksectrustsettingsresulttrustroot" ||
            norm == "ksectrustsettingsresulttrustasroot" ||
            norm == "trust root" ||
            norm == "trust as root" ||
            norm == "always trust" ||
            norm == "1" ||
            norm == "2"
    }

    private fun loadDefaultTrustManagerCerts(): List<X509Certificate> = runCatching {
        val tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
        tmf.init(null as KeyStore?)
        tmf.trustManagers
            .filterIsInstance<X509TrustManager>()
            .flatMap { it.acceptedIssuers.toList() }
    }.getOrElse { t ->
        log.log(Level.WARNING, "CA bundle export: JDK default trust manager unavailable (${t.javaClass.simpleName})")
        emptyList()
    }

    /** SunMSCAPI `Windows-ROOT` (module `jdk.crypto.mscapi`); failures are logged by [DesktopSystemTrust]. */
    private fun loadWindowsRootCerts(): List<X509Certificate> = DesktopSystemTrust.loadWindowsRootCertificates()

    internal fun loadMacOsTrustPolicy(): MacOsTrustPolicy {
        val securityBin = File("/usr/bin/security")
        if (!securityBin.isFile) return MacOsTrustPolicy()
        val userDump = runBoundedCommand(listOf(securityBin.path, "dump-trust-settings"))
        val adminDump = runBoundedCommand(listOf(securityBin.path, "dump-trust-settings", "-d"))
        return parseMacOsTrustSettings(userDump = userDump, adminDump = adminDump)
    }

    private fun loadMacKeychainCerts(): List<X509Certificate> =
        loadMacKeychainCertsWithPolicy(loadMacOsTrustPolicy())

    private fun loadMacKeychainCertsWithPolicy(trustPolicy: MacOsTrustPolicy): List<X509Certificate> {
        val systemRootCerts = ArrayList<X509Certificate>()
        val systemRootFile = File("/System/Library/Keychains/SystemRootCertificates.keychain")
        if (systemRootFile.isFile) {
            val pem = runBoundedCommand(
                listOf("/usr/bin/security", "find-certificate", "-a", "-p", systemRootFile.path),
            )
            if (pem != null) {
                systemRootCerts.addAll(extractPemCertificatesLenient(pem))
            }
        }

        val systemKeychainCerts = ArrayList<X509Certificate>()
        systemKeychainCerts.addAll(loadKeyStoreCerts("KeychainStore"))
        val systemKeychainFile = File("/Library/Keychains/System.keychain")
        if (systemKeychainFile.isFile) {
            val pem = runBoundedCommand(
                listOf("/usr/bin/security", "find-certificate", "-a", "-p", systemKeychainFile.path),
            )
            if (pem != null) {
                systemKeychainCerts.addAll(extractPemCertificatesLenient(pem))
            }
        }
        return filterMacOsKeychainCertificates(
            systemRootCerts = systemRootCerts,
            systemKeychainCerts = systemKeychainCerts,
            trustPolicy = trustPolicy,
        )
    }

    private fun loadDefaultLinuxCaCerts(): List<X509Certificate> = loadLinuxCaCerts()

    fun loadLinuxCaCerts(
        sslCertFileEnv: String? = System.getenv("SSL_CERT_FILE"),
        sslCertDirEnv: String? = System.getenv("SSL_CERT_DIR"),
        distroBundlePaths: List<String> = DEFAULT_LINUX_BUNDLE_PATHS,
        customCertDirs: List<String> = DEFAULT_LINUX_CUSTOM_CERT_DIRS,
        fallbackCertsDir: String = "/etc/ssl/certs",
    ): List<X509Certificate> {
        val out = ArrayList<X509Certificate>()
        var loadedPrimaryBundle = false

        val envFile = sslCertFileEnv?.trim()?.takeIf { it.isNotEmpty() }?.let(::File)
        if (envFile != null && envFile.isFile && envFile.length() in 1L..MAX_PEM_BYTES) {
            val text = runCatching { envFile.readText(StandardCharsets.US_ASCII) }.getOrNull()
            if (text != null) {
                val parsed = extractPemCertificatesLenient(text)
                if (parsed.isNotEmpty()) {
                    out.addAll(parsed)
                    loadedPrimaryBundle = true
                }
            }
        }

        // Stop after the first valid distro bundle instead of redundantly parsing all 4 aliases.
        if (!loadedPrimaryBundle) {
            for (path in distroBundlePaths) {
                val file = File(path)
                if (!file.isFile || file.length() !in 1L..MAX_PEM_BYTES) continue
                val text = runCatching { file.readText(StandardCharsets.US_ASCII) }.getOrNull() ?: continue
                val parsed = extractPemCertificatesLenient(text)
                if (parsed.isNotEmpty()) {
                    out.addAll(parsed)
                    loadedPrimaryBundle = true
                    break
                }
            }
        }

        // Honor SSL_CERT_DIR (one or more directories separated by File.pathSeparatorChar).
        val envDirs = sslCertDirEnv?.trim()?.takeIf { it.isNotEmpty() }
            ?.split(File.pathSeparatorChar)
            ?.map { it.trim() }
            ?.filter { it.isNotEmpty() }
            .orEmpty()
        for (dirPath in envDirs) {
            readCertsFromDirectory(File(dirPath), MAX_DIR_CERT_FILES, out)
        }

        // Also pick up local custom CA certificates if present.
        for (customDir in customCertDirs) {
            readCertsFromDirectory(File(customDir), MAX_CUSTOM_DIR_CERT_FILES, out)
        }

        if (out.isEmpty()) {
            readCertsFromDirectory(File(fallbackCertsDir), MAX_DIR_CERT_FILES, out)
        }
        return out
    }

    private fun readCertsFromDirectory(dir: File, maxFiles: Int, target: MutableList<X509Certificate>) {
        if (!dir.isDirectory) return
        dir.listFiles { f ->
            f.isFile && (f.name.endsWith(".pem", ignoreCase = true) || f.name.endsWith(".crt", ignoreCase = true))
        }?.sortedBy { it.name }?.take(maxFiles)?.forEach { f ->
            if (f.length() in 1L..MAX_SINGLE_CERT_FILE_BYTES) {
                val text = runCatching { f.readText(StandardCharsets.US_ASCII) }.getOrNull()
                if (text != null) target.addAll(extractPemCertificatesLenient(text))
            }
        }
    }

    private fun loadKeyStoreCerts(type: String): List<X509Certificate> = runCatching {
        val ks = KeyStore.getInstance(type)
        ks.load(null, null)
        val out = ArrayList<X509Certificate>()
        val aliases = ks.aliases()
        while (aliases.hasMoreElements()) {
            val alias = aliases.nextElement()
            (ks.getCertificate(alias) as? X509Certificate)?.let(out::add)
        }
        out
    }.getOrElse { t ->
        log.log(Level.WARNING, "CA bundle export: KeyStore $type unavailable (${t.javaClass.simpleName}: ${t.message})")
        emptyList()
    }

    private fun extractPemCertificatesLenient(pemText: String): List<X509Certificate> {
        val cf = CertificateFactory.getInstance("X.509")
        val decoder = Base64.getMimeDecoder()
        val out = ArrayList<X509Certificate>()
        for (match in PEM_BLOCK_RE.findAll(pemText)) {
            if (match.groupValues[1].trim() != "CERTIFICATE") continue
            val der = runCatching { decoder.decode(match.groupValues[2].trim()) }.getOrNull() ?: continue
            val cert = runCatching { cf.generateCertificate(ByteArrayInputStream(der)) as X509Certificate }.getOrNull()
                ?: continue
            out.add(cert)
        }
        return out
    }

    private fun certificateFingerprints(cert: X509Certificate): List<String> {
        val encoded = runCatching { cert.encoded }.getOrNull() ?: return emptyList()
        val sha256 = hexDigest(MessageDigest.getInstance("SHA-256"), encoded)
        val sha1 = hexDigest(MessageDigest.getInstance("SHA-1"), encoded)
        return listOf(sha256, sha1)
    }

    internal fun certificateSubjectLabels(cert: X509Certificate): Set<String> {
        val out = LinkedHashSet<String>()
        val dn = runCatching { cert.subjectX500Principal.name }.getOrNull()?.trim().orEmpty()
        if (dn.isNotEmpty()) {
            out.add(dn.lowercase(Locale.ROOT))
            runCatching {
                val ldap = LdapName(dn)
                var foundCn = false
                for (rdn in ldap.rdns) {
                    val value = rdn.value?.toString()?.trim()?.takeIf { it.isNotEmpty() } ?: continue
                    if (rdn.type.equals("CN", ignoreCase = true)) {
                        out.add(value.lowercase(Locale.ROOT))
                        foundCn = true
                    }
                }
                if (!foundCn) {
                    for (rdn in ldap.rdns) {
                        val value = rdn.value?.toString()?.trim()?.takeIf { it.isNotEmpty() } ?: continue
                        if (rdn.type.equals("O", ignoreCase = true) || rdn.type.equals("OU", ignoreCase = true)) {
                            out.add(value.lowercase(Locale.ROOT))
                        }
                    }
                }
            }
        }
        return out
    }

    private fun hexDigest(md: MessageDigest, bytes: ByteArray): String =
        md.digest(bytes).joinToString("") { "%02x".format(it) }

    private fun canonicalPathOf(file: File): String =
        runCatching { file.canonicalPath }.getOrDefault(file.absolutePath)

    private fun fileStampOf(file: File, canonicalPath: String = canonicalPathOf(file)): BundleFileStamp =
        BundleFileStamp(canonicalPath = canonicalPath, length = file.length(), lastModified = file.lastModified())

    private fun runBoundedCommand(cmd: List<String>): String? = runCatching {
        val proc = ProcessBuilder(cmd).redirectErrorStream(false).start()
        runCatching { proc.outputStream.close() }
        val baos = ByteArrayOutputStream()
        val stdoutReader = Thread {
            runCatching {
                proc.inputStream.use { inp ->
                    val buf = ByteArray(8192)
                    var total = 0
                    while (total < MAX_PEM_BYTES) {
                        val n = inp.read(buf, 0, minOf(buf.size, MAX_PEM_BYTES - total))
                        if (n <= 0) break
                        baos.write(buf, 0, n)
                        total += n
                    }
                }
            }
        }.apply { isDaemon = true; start() }
        val stderrDrainer = Thread {
            runCatching {
                proc.errorStream.use { err ->
                    val buf = ByteArray(4096)
                    var discarded = 0
                    while (discarded < 64 * 1024) {
                        val n = err.read(buf)
                        if (n <= 0) break
                        discarded += n
                    }
                }
            }
        }.apply { isDaemon = true; start() }
        val finished = try {
            proc.waitFor(PROCESS_TIMEOUT_SEC, TimeUnit.SECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }
        try {
            if (!finished) {
                proc.destroyForcibly()
                return@runCatching null
            }
            if (proc.exitValue() != 0) return@runCatching null
            runCatching { stdoutReader.join(1_000L) }
            baos.toString(StandardCharsets.US_ASCII)
        } finally {
            runCatching { proc.inputStream.close() }
            runCatching { proc.errorStream.close() }
            runCatching { stdoutReader.join(300L) }
            runCatching { stderrDrainer.join(300L) }
        }
    }.getOrNull()
}
