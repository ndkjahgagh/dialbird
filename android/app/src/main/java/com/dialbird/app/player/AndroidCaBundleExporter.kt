package com.dialbird.app.player

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.ByteArrayInputStream
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.PosixFilePermissions
import java.security.KeyStore
import java.security.MessageDigest
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.util.Base64
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/**
 * Exports Android system/user CA certificates into a pure PEM bundle (`tls-ca-file`) once off
 * the main thread for libmpv / mbedtls TLS verification.
 *
 * Checks `/apex/com.android.conscrypt/cacerts` first, falls back to `/system/etc/security/cacerts`,
 * and merges `KeyStore.getInstance("AndroidCAStore")` when available, deduplicating certificates
 * and stripping any OpenSSL human-readable headers so mbedtls receives strictly pure PEM blocks.
 *
 * Hardens temp PEM permissions to owner-only (`0600`) prior to atomic rename and caches validated
 * bundle paths in memory per process boot (invalidating only if the cached file disappears) so
 * repeated fallback opens never re-scan system CA directories.
 */
internal class AndroidCaBundleExporter(
    private val outputFile: File,
    private val apexConscryptDir: File = File(DEFAULT_APEX_CONSCRYPT_DIR),
    private val systemCacertsDir: File = File(DEFAULT_SYSTEM_CACERTS_DIR),
    private val androidKeyStoreProvider: () -> KeyStore? = ::loadDefaultAndroidCaStore,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val includeUserCAs: Boolean = false,
) {
    sealed interface CaBundleResult {
        data class Success(
            val pemFile: File,
            val certificateCount: Int,
            val usedApexConscrypt: Boolean,
            val usedSystemFallback: Boolean,
            val usedAndroidCaStore: Boolean,
        ) : CaBundleResult

        data class Failure(
            val reason: String,
            val cause: Throwable? = null,
        ) : CaBundleResult
    }

    private data class ProcessCacheKey(
        val outputPath: String,
        val apexPath: String,
        val systemPath: String,
        val includeUserCAs: Boolean,
    )

    private val mutex = Mutex()
    private val cacheKey: ProcessCacheKey = ProcessCacheKey(
        outputPath = canonicalOrAbsolutePath(outputFile),
        apexPath = canonicalOrAbsolutePath(apexConscryptDir),
        systemPath = canonicalOrAbsolutePath(systemCacertsDir),
        includeUserCAs = includeUserCAs,
    )

    @Volatile
    private var cachedSuccess: CaBundleResult.Success? = null

    @Volatile
    private var exportAttemptsCount: Int = 0

    internal val exportAttempts: Int
        get() = exportAttemptsCount

    private fun lookupValidCachedSuccess(): CaBundleResult.Success? {
        cachedSuccess?.let { existing ->
            if (existing.pemFile.isFile && existing.pemFile.length() > 0L) {
                return existing
            }
            cachedSuccess = null
            processCache.remove(cacheKey, existing)
        }
        processCache[cacheKey]?.let { processExisting ->
            if (processExisting.pemFile.isFile && processExisting.pemFile.length() > 0L) {
                cachedSuccess = processExisting
                return processExisting
            }
            processCache.remove(cacheKey, processExisting)
        }
        return null
    }

    suspend fun ensureCaBundlePem(): CaBundleResult {
        lookupValidCachedSuccess()?.let { return it }
        return mutex.withLock {
            lookupValidCachedSuccess()?.let { return@withLock it }
            withContext(ioDispatcher) {
                exportAttemptsCount++
                val result = runCatching { exportBlocking() }.getOrElse { err ->
                    CaBundleResult.Failure("CA bundle export failed: ${err.message ?: err::class.simpleName}", err)
                }
                if (result is CaBundleResult.Success) {
                    cachedSuccess = result
                    processCache[cacheKey] = result
                } else {
                    cachedSuccess = null
                    processCache.remove(cacheKey)
                }
                result
            }
        }
    }

    private fun exportBlocking(): CaBundleResult {
        val certFactory = CertificateFactory.getInstance("X.509")
        val digest = MessageDigest.getInstance("SHA-256")
        val uniqueCerts = LinkedHashMap<String, X509Certificate>()

        var usedApex = false
        var usedSystem = false
        var usedKeyStore = false

        fun addCert(cert: X509Certificate): Boolean {
            val encoded = runCatching { cert.encoded }.getOrNull() ?: return false
            if (encoded.isEmpty()) return false
            val fp = digest.digest(encoded).joinToString("") { "%02x".format(Locale.US, it) }
            digest.reset()
            uniqueCerts.putIfAbsent(fp, cert)
            return true
        }

        // 1. Prefer Android 14+ updatable APEX Conscrypt CA store
        val apexLoaded = loadCertificatesFromDirectory(apexConscryptDir, certFactory, ::addCert)
        if (apexLoaded > 0) {
            usedApex = true
        } else {
            // 2. Fallback to legacy /system/etc/security/cacerts
            val systemLoaded = loadCertificatesFromDirectory(systemCacertsDir, certFactory, ::addCert)
            if (systemLoaded > 0) {
                usedSystem = true
            }
        }

        // 3. Also consult AndroidCAStore as fallback for system CAs (excluding user-installed
        //    "user:*" CAs by default to match network_security_config.xml <certificates src="system" />)
        val ks = runCatching { androidKeyStoreProvider() }.getOrNull()
        if (ks != null) {
            val ksLoaded = loadCertificatesFromKeyStore(ks, ::addCert)
            if (ksLoaded > 0) {
                usedKeyStore = true
            }
        }

        if (uniqueCerts.isEmpty()) {
            val hasValidExistingPem = outputFile.isFile && runCatching {
                val head = outputFile.readText(Charsets.US_ASCII)
                head.contains(PEM_BEGIN) && head.contains(PEM_END)
            }.getOrDefault(false)
            if (!hasValidExistingPem) {
                runCatching { outputFile.delete() }
            }
            return CaBundleResult.Failure("No valid CA certificates found in APEX Conscrypt, system cacerts, or AndroidCAStore")
        }

        val targetParent = outputFile.parentFile ?: File(".")
        if (!targetParent.exists() && !targetParent.mkdirs()) {
            return CaBundleResult.Failure("Failed to create CA bundle directory: ${targetParent.path}")
        }

        val tmpFile = Files.createTempFile(targetParent.toPath(), "${outputFile.name}.", ".tmp").toFile()
        val encoder = Base64.getMimeEncoder(PEM_LINE_LENGTH, PEM_LINE_SEPARATOR)
        try {
            hardenOwnerOnlyPermissions(tmpFile)
            tmpFile.outputStream().bufferedWriter(Charsets.US_ASCII).use { writer ->
                for (cert in uniqueCerts.values) {
                    writer.write(PEM_BEGIN)
                    writer.write("\n")
                    writer.write(encoder.encodeToString(cert.encoded))
                    writer.write("\n")
                    writer.write(PEM_END)
                    writer.write("\n")
                }
                writer.flush()
            }
            if (!tmpFile.isFile || tmpFile.length() <= 0L) {
                runCatching { tmpFile.delete() }
                return CaBundleResult.Failure("Exported CA bundle file was empty")
            }
            // Enforce owner-only 0600 permissions before atomic rename into final bundle path.
            hardenOwnerOnlyPermissions(tmpFile)
            moveReplacing(tmpFile, outputFile)
        } catch (t: Throwable) {
            runCatching { tmpFile.delete() }
            return CaBundleResult.Failure("Failed to write pure PEM CA bundle: ${t.message}", t)
        }

        if (!outputFile.isFile || outputFile.length() <= 0L) {
            return CaBundleResult.Failure("CA bundle file missing or empty after write")
        }

        return CaBundleResult.Success(
            pemFile = outputFile,
            certificateCount = uniqueCerts.size,
            usedApexConscrypt = usedApex,
            usedSystemFallback = usedSystem,
            usedAndroidCaStore = usedKeyStore,
        )
    }

    private fun moveReplacing(source: File, target: File) {
        try {
            Files.move(
                source.toPath(),
                target.toPath(),
                StandardCopyOption.REPLACE_EXISTING,
                StandardCopyOption.ATOMIC_MOVE,
            )
        } catch (_: Throwable) {
            Files.move(
                source.toPath(),
                target.toPath(),
                StandardCopyOption.REPLACE_EXISTING,
            )
        }
    }

    private fun loadCertificatesFromDirectory(
        dir: File,
        certFactory: CertificateFactory,
        onCert: (X509Certificate) -> Boolean,
    ): Int {
        if (!dir.isDirectory || !dir.canRead()) return 0
        val files = runCatching { dir.listFiles() }.getOrNull() ?: return 0
        var count = 0
        for (file in files.sortedBy { it.name }) {
            if (!file.isFile || !file.canRead()) continue
            val bytes = runCatching { file.readBytes() }.getOrNull() ?: continue
            if (bytes.isEmpty()) continue
            val parsed = parseX509Certificates(bytes, certFactory)
            for (cert in parsed) {
                if (onCert(cert)) count++
            }
        }
        return count
    }

    private fun loadCertificatesFromKeyStore(
        keyStore: KeyStore,
        onCert: (X509Certificate) -> Boolean,
    ): Int {
        val aliases = runCatching { keyStore.aliases() }.getOrNull() ?: return 0
        var count = 0
        while (aliases.hasMoreElements()) {
            val alias = aliases.nextElement() ?: continue
            if (!includeUserCAs && alias.startsWith("user:", ignoreCase = true)) continue
            val cert = runCatching { keyStore.getCertificate(alias) }.getOrNull() as? X509Certificate ?: continue
            if (onCert(cert)) count++
        }
        return count
    }

    companion object {
        const val DEFAULT_APEX_CONSCRYPT_DIR = "/apex/com.android.conscrypt/cacerts"
        const val DEFAULT_SYSTEM_CACERTS_DIR = "/system/etc/security/cacerts"
        private const val PEM_BEGIN = "-----BEGIN CERTIFICATE-----"
        private const val PEM_END = "-----END CERTIFICATE-----"
        private const val PEM_LINE_LENGTH = 64
        private val PEM_LINE_SEPARATOR = "\n".toByteArray(Charsets.US_ASCII)
        private val PEM_BLOCK_REGEX = Regex(
            """-----BEGIN CERTIFICATE-----\s*([A-Za-z0-9+/=\s]+?)\s*-----END CERTIFICATE-----""",
        )
        private val OWNER_ONLY_POSIX_PERMS = PosixFilePermissions.fromString("rw-------")
        private val processCache = ConcurrentHashMap<ProcessCacheKey, CaBundleResult.Success>()

        private fun canonicalOrAbsolutePath(file: File): String =
            runCatching { file.canonicalPath }.getOrDefault(file.absolutePath)

        internal fun clearProcessCacheForTest() {
            processCache.clear()
        }

        /**
         * Restricts [file] to owner-only read/write (`0600`) using `java.io.File` permission
         * toggles plus POSIX permissions where supported.
         */
        internal fun hardenOwnerOnlyPermissions(file: File): Boolean {
            val clearRead = runCatching { file.setReadable(false, false) }.getOrDefault(false)
            val clearWrite = runCatching { file.setWritable(false, false) }.getOrDefault(false)
            runCatching { file.setExecutable(false, false) }
            val ownerRead = runCatching { file.setReadable(true, true) }.getOrDefault(false)
            val ownerWrite = runCatching { file.setWritable(true, true) }.getOrDefault(false)
            val posixOk = runCatching {
                Files.setPosixFilePermissions(file.toPath(), OWNER_ONLY_POSIX_PERMS)
                true
            }.getOrDefault(false)
            return posixOk || (clearRead && clearWrite && ownerRead && ownerWrite)
        }

        private fun loadDefaultAndroidCaStore(): KeyStore? = runCatching {
            KeyStore.getInstance("AndroidCAStore").apply { load(null) }
        }.getOrNull()

        internal fun parseX509Certificates(
            bytes: ByteArray,
            certFactory: CertificateFactory = CertificateFactory.getInstance("X.509"),
        ): List<X509Certificate> {
            val text = bytes.toString(Charsets.UTF_8)
            val matches = PEM_BLOCK_REGEX.findAll(text).toList()
            if (matches.isNotEmpty()) {
                val certs = ArrayList<X509Certificate>(matches.size)
                val decoder = Base64.getMimeDecoder()
                for (m in matches) {
                    val b64Body = m.groupValues[1]
                    runCatching {
                        val der = decoder.decode(b64Body)
                        val cert = certFactory.generateCertificate(ByteArrayInputStream(der)) as? X509Certificate
                        if (cert != null) certs.add(cert)
                    }
                }
                return certs
            }
            return runCatching {
                certFactory.generateCertificates(ByteArrayInputStream(bytes))
                    .filterIsInstance<X509Certificate>()
            }.getOrDefault(emptyList())
        }
    }
}
