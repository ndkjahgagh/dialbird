package com.dialbird.app.windows.desktop.player

import com.dialbird.app.data.desktop.DesktopOs
import com.dialbird.app.data.desktop.detectDesktopOs
import com.dialbird.app.data.net.DesktopSystemTrust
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
import java.util.concurrent.TimeUnit
import java.util.logging.Level
import java.util.logging.Logger
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager

/**
 * Exports trusted Desktop OS CA root certificates into a pure X.509 PEM bundle (`tls-ca-file`)
 * for `libmpv` / FFmpeg TLS verification across Windows (`Windows-ROOT`), macOS (System Roots /
 * Keychain), and Linux (`/etc/ssl/certs` + JVM [X509TrustManager]).
 *
 * Strictly fails CLOSED on export or validation errors rather than disabling `tls-verify`.
 */
internal object DesktopCaBundleExporter {
    private const val MAX_PEM_BYTES = 16 * 1024 * 1024
    private const val PROCESS_TIMEOUT_SEC = 10L
    private val log: Logger = Logger.getLogger("com.dialbird.app.tls")
    private val PEM_BLOCK_RE = Regex("""-----BEGIN ([A-Z0-9 ]+)-----(.*?)-----END \1-----""", RegexOption.DOT_MATCHES_ALL)

    data class ExportResult(
        val pemFile: File,
        val certificateCount: Int,
        val sha256Fingerprint: String,
    )

    fun exportDefaultCaBundle(
        targetFile: File,
        os: DesktopOs = detectDesktopOs(),
    ): ExportResult = exportCaBundlePem(
        targetFile = targetFile,
        os = os,
    )

    internal fun exportCaBundlePem(
        targetFile: File,
        os: DesktopOs = detectDesktopOs(),
        trustManagerCertsProvider: () -> List<X509Certificate> = ::loadDefaultTrustManagerCerts,
        windowsRootCertsProvider: () -> List<X509Certificate> = ::loadWindowsRootCerts,
        macKeychainCertsProvider: () -> List<X509Certificate> = ::loadMacKeychainCerts,
        linuxCaCertsProvider: () -> List<X509Certificate> = ::loadLinuxCaCerts,
    ): ExportResult {
        val collected = ArrayList<X509Certificate>()
        collected.addAll(trustManagerCertsProvider())
        val osCerts = when (os) {
            DesktopOs.WINDOWS -> windowsRootCertsProvider()
            DesktopOs.MACOS -> macKeychainCertsProvider()
            DesktopOs.LINUX -> linuxCaCertsProvider()
        }
        if (osCerts.isEmpty()) {
            // Not fatal (the JDK roots are still exported), but OS-only roots will not verify in libmpv.
            log.warning("CA bundle export: no OS trust-store roots found for $os; exporting JDK roots only")
        }
        collected.addAll(osCerts)

        val uniqueCerts = deduplicateAndValidate(collected)
        if (uniqueCerts.isEmpty()) {
            throw IllegalStateException("No valid trusted OS CA certificates available to export for $os")
        }

        val pemText = formatPurePemBundle(uniqueCerts)
        val parsedBack = parseAndValidatePurePem(pemText)
        if (parsedBack.isEmpty()) {
            throw IllegalStateException("Generated CA PEM bundle failed pure PEM validation")
        }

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

    internal fun validatePemBundleFile(file: File): List<X509Certificate> {
        if (!file.isFile) {
            throw IllegalStateException("CA PEM bundle does not exist: $file")
        }
        val len = file.length()
        if (len <= 0L || len > MAX_PEM_BYTES) {
            throw IllegalStateException("CA PEM bundle size out of bounds ($len bytes): $file")
        }
        val text = file.readText(StandardCharsets.US_ASCII)
        return parseAndValidatePurePem(text)
    }

    internal fun parseAndValidatePurePem(pemText: String): List<X509Certificate> {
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

    internal fun formatPurePemBundle(certs: List<X509Certificate>): String {
        val encoder = Base64.getMimeEncoder(64, "\n".toByteArray(StandardCharsets.US_ASCII))
        return buildString(certs.size * 1500) {
            for (cert in certs) {
                append("-----BEGIN CERTIFICATE-----\n")
                append(encoder.encodeToString(cert.encoded))
                append("\n-----END CERTIFICATE-----\n")
            }
        }
    }

    private fun deduplicateAndValidate(certs: List<X509Certificate>): List<X509Certificate> {
        val cf = CertificateFactory.getInstance("X.509")
        val digest = MessageDigest.getInstance("SHA-256")
        val seen = HashSet<String>()
        val out = ArrayList<X509Certificate>(certs.size)
        for (cert in certs) {
            val encoded = runCatching { cert.encoded }.getOrNull() ?: continue
            if (encoded.isEmpty()) continue
            val verified = runCatching {
                cf.generateCertificate(ByteArrayInputStream(encoded)) as X509Certificate
            }.getOrNull() ?: continue
            val fp = digest.digest(encoded).joinToString("") { "%02x".format(it) }
            if (seen.add(fp)) {
                out.add(verified)
            }
        }
        return out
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

    private fun loadMacKeychainCerts(): List<X509Certificate> {
        val out = ArrayList<X509Certificate>()
        out.addAll(loadKeyStoreCerts("KeychainStore"))
        val keychains = listOf(
            "/System/Library/Keychains/SystemRootCertificates.keychain",
            "/Library/Keychains/System.keychain",
        )
        for (kc in keychains) {
            val file = File(kc)
            if (!file.isFile) continue
            val pem = runBoundedCommand(listOf("/usr/bin/security", "find-certificate", "-a", "-p", kc))
                ?: continue
            out.addAll(extractPemCertificatesLenient(pem))
        }
        return out
    }

    private fun loadLinuxCaCerts(): List<X509Certificate> {
        val out = ArrayList<X509Certificate>()
        val bundlePaths = listOf(
            "/etc/ssl/certs/ca-certificates.crt",
            "/etc/pki/tls/certs/ca-bundle.crt",
            "/etc/ssl/ca-bundle.pem",
            "/etc/ssl/cert.pem",
        )
        for (path in bundlePaths) {
            val file = File(path)
            if (!file.isFile || file.length() > MAX_PEM_BYTES) continue
            val text = runCatching { file.readText(StandardCharsets.US_ASCII) }.getOrNull() ?: continue
            out.addAll(extractPemCertificatesLenient(text))
        }
        if (out.isEmpty()) {
            val certsDir = File("/etc/ssl/certs")
            if (certsDir.isDirectory) {
                certsDir.listFiles { f ->
                    f.isFile && (f.name.endsWith(".pem", ignoreCase = true) || f.name.endsWith(".crt", ignoreCase = true))
                }?.take(512)?.forEach { f ->
                    if (f.length() in 1L..256_000L) {
                        val text = runCatching { f.readText(StandardCharsets.US_ASCII) }.getOrNull()
                        if (text != null) out.addAll(extractPemCertificatesLenient(text))
                    }
                }
            }
        }
        return out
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
