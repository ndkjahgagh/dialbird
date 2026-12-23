package com.dialbird.app.data.windows

import com.dialbird.app.data.config.PlatformTlsKeyStore
import com.dialbird.app.data.config.PlatformTlsKeyStoreRegistry
import com.dialbird.app.data.config.StoredTlsKeyMaterial
import com.dialbird.app.data.desktop.DamagedVaultException
import com.dialbird.app.data.desktop.DamagedVaultKeyException
import com.dialbird.app.data.desktop.DesktopCredentialStore
import com.dialbird.app.data.desktop.DesktopEncryptedVaultCodec
import com.dialbird.app.data.desktop.DesktopOs
import com.dialbird.app.data.desktop.DesktopPlatformPaths
import com.dialbird.app.data.desktop.detectDesktopOs
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import java.io.File
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.BasicFileAttributes
import java.security.SecureRandom
import java.util.Base64
import java.util.Collections
import java.util.concurrent.CancellationException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

@Serializable
data class PairedCompanionClient(
    val clientId: String,
    val label: String,
    val certSha256Fingerprint: String? = null,
    val bearerToken: String,
    val createdAtMs: Long,
) {
    override fun toString(): String =
        "PairedCompanionClient(clientId=$clientId, label=$label, certSha256Fingerprint=$certSha256Fingerprint, bearerToken=***, createdAtMs=$createdAtMs)"
}

/**
 * Cross-OS protected store for EC P-256 TLS keypairs ([PlatformTlsKeyStore]) and paired
 * Apple/LAN DVR Companion clients (`LanDvrCompanionServer`):
 * - Windows: DPAPI (`CryptProtectData` / `CryptUnprotectData`)
 * - macOS/Linux: AES-256-GCM backed by [DesktopCredentialStore]'s OS-native vault key provider
 *   (macOS Keychain `security`, Linux `secret-tool`, or `0600` fallback when CLI unavailable).
 */
class WindowsTlsKeyStore internal constructor(
    val tlsKeysFile: File,
    val pairedClientsFile: File,
    val os: DesktopOs = detectDesktopOs(),
    private val keyProviderFactory: ((File) -> DesktopCredentialStore.AesVaultKeyProvider)? = null,
) : PlatformTlsKeyStore {

    constructor(
        tlsKeysFile: File,
        pairedClientsFile: File,
    ) : this(
        tlsKeysFile = tlsKeysFile,
        pairedClientsFile = pairedClientsFile,
        os = detectDesktopOs(),
        keyProviderFactory = null,
    )

    constructor(paths: WindowsPlatformPaths) : this(
        tlsKeysFile = paths.tlsKeysFile,
        pairedClientsFile = paths.pairedClientsFile,
        os = detectDesktopOs(),
        keyProviderFactory = null,
    )

    constructor(paths: DesktopPlatformPaths) : this(
        tlsKeysFile = paths.tlsKeysFile,
        pairedClientsFile = paths.pairedClientsFile,
        os = paths.os,
        keyProviderFactory = null,
    )

    @Serializable
    private data class StoredKeyEntryDto(
        val pkcs8Base64: String,
        val certChainDerBase64: List<String>,
    )

    @Serializable
    private data class TlsKeyVault(
        val version: Int = 1,
        val keys: Map<String, StoredKeyEntryDto> = emptyMap(),
    )

    @Serializable
    private data class CompanionClientsVault(
        val version: Int = 1,
        val clients: List<PairedCompanionClient> = emptyList(),
        val pairingSecret: String = "",
    )

    private data class FileStamp(
        val exists: Boolean,
        val lastModifiedEpochSec: Long,
        val lastModifiedNanos: Int,
        val size: Long,
        val fileKey: Any?,
    )

    private data class CachedPairedClients(
        val stamp: FileStamp,
        val clients: List<PairedCompanionClient>,
    )

    @Volatile
    private var cachedPairedClients: CachedPairedClients? = null

    internal val pairedClientsVaultReadCount = AtomicInteger(0)

    private val usesDpapi: Boolean get() = os == DesktopOs.WINDOWS && keyProviderFactory == null

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    fun registerGlobally(): WindowsTlsKeyStore {
        PlatformTlsKeyStoreRegistry.register(this)
        return this
    }

    override fun load(alias: String): StoredTlsKeyMaterial? = WindowsDpapi.withLockedFile(tlsKeysFile) {
        val vault = readKeyVaultLocked()
        val dto = vault.keys[alias] ?: return@withLockedFile null
        val encoder = Base64.getDecoder()
        StoredTlsKeyMaterial(
            pkcs8PrivateKey = encoder.decode(dto.pkcs8Base64),
            certDerChain = dto.certChainDerBase64.map { encoder.decode(it) },
        )
    }

    override fun save(alias: String, material: StoredTlsKeyMaterial) {
        WindowsDpapi.withLockedFile(tlsKeysFile) {
            val current = readKeyVaultLocked()
            val enc = Base64.getEncoder()
            val dto = StoredKeyEntryDto(
                pkcs8Base64 = enc.encodeToString(material.pkcs8PrivateKey),
                certChainDerBase64 = material.certDerChain.map { enc.encodeToString(it) },
            )
            val next = current.copy(keys = current.keys + (alias to dto))
            writeEncryptedJsonLocked(
                file = tlsKeysFile,
                plainJson = json.encodeToString(TlsKeyVault.serializer(), next),
                entropy = KEYS_ENTROPY,
                description = "Dialbird Windows TLS Keys",
            )
        }
    }

    override fun delete(alias: String) {
        WindowsDpapi.withLockedFile(tlsKeysFile) {
            if (!tlsKeysFile.exists()) return@withLockedFile
            val current = readKeyVaultLocked()
            if (alias !in current.keys) return@withLockedFile
            val next = current.copy(keys = current.keys - alias)
            writeEncryptedJsonLocked(
                file = tlsKeysFile,
                plainJson = json.encodeToString(TlsKeyVault.serializer(), next),
                entropy = KEYS_ENTROPY,
                description = "Dialbird Windows TLS Keys",
            )
        }
    }

    override fun loadOrCreate(
        alias: String,
        rotateKey: Boolean,
        isValid: (StoredTlsKeyMaterial) -> Boolean,
        create: () -> StoredTlsKeyMaterial,
    ): StoredTlsKeyMaterial = WindowsDpapi.withLockedFile(tlsKeysFile) {
        val current = readKeyVaultLocked()
        val dec = Base64.getDecoder()
        if (!rotateKey) {
            current.keys[alias]?.let { dto ->
                val loaded = StoredTlsKeyMaterial(
                    pkcs8PrivateKey = dec.decode(dto.pkcs8Base64),
                    certDerChain = dto.certChainDerBase64.map { dec.decode(it) },
                )
                if (isValid(loaded)) return@withLockedFile loaded
                loaded.pkcs8PrivateKey.fill(0)
            }
        }
        val created = create()
        val enc = Base64.getEncoder()
        val dto = StoredKeyEntryDto(
            pkcs8Base64 = enc.encodeToString(created.pkcs8PrivateKey),
            certChainDerBase64 = created.certDerChain.map { enc.encodeToString(it) },
        )
        val next = current.copy(keys = current.keys + (alias to dto))
        writeEncryptedJsonLocked(
            file = tlsKeysFile,
            plainJson = json.encodeToString(TlsKeyVault.serializer(), next),
            entropy = KEYS_ENTROPY,
            description = "Dialbird Windows TLS Keys",
        )
        created
    }

    fun getOrCreateCompanionPairingSecret(): String = WindowsDpapi.withLockedFile(pairedClientsFile) {
        val current = readClientsVaultLocked()
        if (current.pairingSecret.isNotBlank()) return@withLockedFile current.pairingSecret
        val bytes = ByteArray(24).also(SecureRandom()::nextBytes)
        val secret = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
        val next = current.copy(pairingSecret = secret)
        cachedPairedClients = null
        writeEncryptedJsonLocked(
            file = pairedClientsFile,
            plainJson = json.encodeToString(CompanionClientsVault.serializer(), next),
            entropy = CLIENTS_ENTROPY,
            description = "Dialbird LAN Companion Clients",
        )
        updatePairedClientsCacheLocked(next.clients)
        secret
    }

    /**
     * Fail-closed variant of [getOrCreateCompanionPairingSecret] for callers where the LAN companion is optional
     * (desktop UI startup): when the pairing vault cannot be keyed (e.g. Linux Secret Service down) or decrypted
     * (e.g. DPAPI after a profile copy / password reset) this returns null instead of throwing, and never touches
     * or regenerates the existing [pairedClientsFile]. [onFailure] receives the cause so the caller can log a
     * redacted warning; the cause message may contain local paths, so do not surface it verbatim.
     */
    fun companionPairingSecretOrNull(onFailure: (Throwable) -> Unit = {}): String? =
        try {
            getOrCreateCompanionPairingSecret()
        } catch (e: Throwable) {
            if (e is VirtualMachineError) throw e
            runCatching { onFailure(e) }
            null
        }

    fun listPairedClients(): List<PairedCompanionClient> {
        val cached = cachedPairedClients
        val currentStamp = readFileStamp(pairedClientsFile)
        if (cached != null && currentStamp != null && cached.stamp == currentStamp) {
            return cached.clients
        }
        return WindowsDpapi.withLockedFile(pairedClientsFile) {
            val lockedStampBefore = readFileStamp(pairedClientsFile)
            val lockedCached = cachedPairedClients
            if (lockedCached != null && lockedStampBefore != null && lockedCached.stamp == lockedStampBefore) {
                return@withLockedFile lockedCached.clients
            }
            val clients = snapshotPairedClients(readClientsVaultLocked().clients)
            val lockedStampAfter = readFileStamp(pairedClientsFile)
            cachedPairedClients = if (lockedStampBefore != null && lockedStampBefore == lockedStampAfter) {
                CachedPairedClients(lockedStampAfter, clients)
            } else {
                null
            }
            clients
        }
    }

    /**
     * M02: Rotates the LAN Companion pairing secret and optionally revokes all previously paired clients.
     *
     * With [clearClients] nothing in the old vault is needed, so one that cannot be decrypted is moved aside and
     * replaced. It stays in place, and this throws, when the new vault cannot be written or its key may only be
     * temporarily out of reach.
     */
    fun rotateCompanionPairingSecret(clearClients: Boolean = false): String = WindowsDpapi.withLockedFile(pairedClientsFile) {
        var unreadable = false
        val current = try {
            readClientsVaultLocked()
        } catch (e: RuntimeException) {
            if (!clearClients || !isVaultLost(pairedClientsFile, CLIENTS_ENTROPY, e) { readClientsVaultLocked() }) throw e
            unreadable = true
            CompanionClientsVault()
        }
        val bytes = ByteArray(24).also(SecureRandom()::nextBytes)
        val secret = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
        val nextClients = if (clearClients) emptyList() else current.clients
        val next = current.copy(clients = nextClients, pairingSecret = secret)
        cachedPairedClients = null
        val write = {
            writeEncryptedJsonLocked(
                file = pairedClientsFile,
                plainJson = json.encodeToString(CompanionClientsVault.serializer(), next),
                entropy = CLIENTS_ENTROPY,
                description = "Dialbird LAN Companion Clients",
            )
        }
        if (unreadable || (clearClients && damagedKeyFile(pairedClientsFile) != null)) {
            replaceLostVault(pairedClientsFile, write)
        } else {
            write()
        }
        updatePairedClientsCacheLocked(nextClients)
        secret
    }

    /**
     * Replaces a TLS key vault that can no longer be decrypted with an empty one, so that the next [loadOrCreate] makes
     * a new identity. The old file is kept beside it, and so is its key file when that is what is damaged. Returns false
     * when the vault is missing or readable and its key is not damaged. Throws, with
     * the vault left in place, when the new one cannot be written or the key may only be temporarily out of reach.
     */
    fun replaceUnreadableTlsKeyVault(): Boolean = WindowsDpapi.withLockedFile(tlsKeysFile) {
        try {
            readKeyVaultLocked()
            // Without a vault nothing is lost, but a damaged key would still keep a new one from being written.
            if (damagedKeyFile(tlsKeysFile) == null) return@withLockedFile false
        } catch (e: RuntimeException) {
            if (!isVaultLost(tlsKeysFile, KEYS_ENTROPY, e) { readKeyVaultLocked() }) throw e
        }
        replaceLostVault(tlsKeysFile) {
            writeEncryptedJsonLocked(
                file = tlsKeysFile,
                plainJson = json.encodeToString(TlsKeyVault.serializer(), TlsKeyVault()),
                entropy = KEYS_ENTROPY,
                description = "Dialbird Windows TLS Keys",
            )
        }
        true
    }

    /**
     * True when a retry cannot help: [file] is damaged in a way no key can undo, or reading it failed with [failure]
     * although the OS key store works.
     */
    private fun isVaultLost(file: File, entropy: ByteArray, failure: RuntimeException, readAgain: () -> Unit): Boolean {
        fun isUnreadable(e: RuntimeException) =
            e !is CancellationException && (e is IllegalStateException || e is SerializationException)
        // Not a question of keys, and on Linux without a Secret Service the key store never becomes available.
        if (failure is DamagedVaultException || failure is DamagedVaultKeyException) return true
        if (!isUnreadable(failure) || !isKeyStoreWorking(file, entropy)) return false
        // The key store may have come back only after the first read.
        return try {
            readAgain()
            false
        } catch (e: RuntimeException) {
            isUnreadable(e)
        }
    }

    private fun isKeyStoreWorking(file: File, entropy: ByteArray): Boolean {
        if (usesDpapi) {
            val probe = ByteArray(16).also(SecureRandom()::nextBytes)
            return try {
                WindowsDpapi.unprotect(WindowsDpapi.protect(probe, entropy, "Dialbird key store check"), entropy).contentEquals(probe)
            } catch (_: IllegalStateException) {
                false
            }
        }
        val provider = keyProviderFor(file)
        // While the key store is down the provider may hand out an old fallback key, so a key alone proves nothing.
        if (!provider.isKeyStoreAvailable()) return false
        provider.readExistingKey()?.fill(0)
        return true
    }

    /** The local key file of the vault [file], when that is where its key is kept and it cannot be read. */
    private fun damagedKeyFile(file: File): File? {
        if (usesDpapi) return null
        return try {
            keyProviderFor(file).readExistingKey()?.fill(0)
            null
        } catch (e: DamagedVaultKeyException) {
            e.keyFile
        }
    }

    /**
     * Moves [file], and its key file when that is damaged, aside and runs [write] to create the replacement.
     * Puts the originals back if that fails.
     */
    private fun replaceLostVault(file: File, write: () -> Unit) {
        val suffix = ".unreadable.${System.currentTimeMillis()}"
        val moved = ArrayList<Pair<File, File>>(2)
        try {
            for (original in listOfNotNull(file.takeIf { it.exists() }, damagedKeyFile(file))) {
                val setAside = File(original.parentFile ?: File("."), ".${original.name.removePrefix(".")}$suffix")
                Files.move(original.toPath(), setAside.toPath())
                moved.add(original to setAside)
            }
            write()
        } catch (t: Throwable) {
            for ((original, setAside) in moved.asReversed()) {
                runCatching { Files.move(setAside.toPath(), original.toPath(), StandardCopyOption.REPLACE_EXISTING) }
                    .onFailure { t.addSuppressed(it) }
            }
            throw t
        }
    }

    /**
     * Adds or replaces [client]. When [requiredPairingSecret] is given, it is compared with the stored secret under the
     * same file lock as the write, so a pairing that overlaps [rotateCompanionPairingSecret] cannot outlive the rotation.
     * Returns false, without writing, when that secret is no longer current.
     */
    fun upsertPairedClient(client: PairedCompanionClient, requiredPairingSecret: String? = null): Boolean =
        WindowsDpapi.withLockedFile(pairedClientsFile) {
            val current = readClientsVaultLocked()
            if (requiredPairingSecret != null && (
                    current.pairingSecret.isBlank() ||
                        !java.security.MessageDigest.isEqual(
                            current.pairingSecret.toByteArray(Charsets.UTF_8),
                            requiredPairingSecret.toByteArray(Charsets.UTF_8),
                        )
                    )
            ) {
                return@withLockedFile false
            }
            val normFp = client.certSha256Fingerprint?.trim()?.filter { it.isLetterOrDigit() }?.uppercase(java.util.Locale.ROOT)
                ?.takeIf { it.isNotEmpty() }
            // M02: Deduplicate on re-pair ONLY when a non-null mTLS client cert fingerprint is present;
            // Apple URLSession clients pair without client certs and must not evict each other.
            val nextClients = current.clients.filterNot { existing ->
                existing.clientId == client.clientId || (
                    normFp != null &&
                        existing.certSha256Fingerprint?.trim()?.filter { it.isLetterOrDigit() }?.uppercase(java.util.Locale.ROOT) == normFp
                    )
            } + client
            val next = current.copy(clients = nextClients)
            cachedPairedClients = null
            writeEncryptedJsonLocked(
                file = pairedClientsFile,
                plainJson = json.encodeToString(CompanionClientsVault.serializer(), next),
                entropy = CLIENTS_ENTROPY,
                description = "Dialbird LAN Companion Clients",
            )
            updatePairedClientsCacheLocked(nextClients)
            true
        }

    /** M02: Self-revokes the paired client matching [bearerToken] (and optional [peerCertFp]). */
    fun removePairedClientByToken(bearerToken: String, peerCertFp: String?): Boolean {
        val cleanToken = bearerToken.trim()
        if (cleanToken.isEmpty()) return false
        val tokenBytes = cleanToken.toByteArray(Charsets.UTF_8)
        val normPeer = peerCertFp?.filter { it.isLetterOrDigit() }?.uppercase(java.util.Locale.ROOT)?.takeIf { it.isNotEmpty() }
        return WindowsDpapi.withLockedFile(pairedClientsFile) {
            val current = readClientsVaultLocked()
            val nextClients = current.clients.filterNot { existing ->
                val tokenMatch = java.security.MessageDigest.isEqual(
                    existing.bearerToken.toByteArray(Charsets.UTF_8),
                    tokenBytes,
                )
                if (!tokenMatch) return@filterNot false
                val boundFp = existing.certSha256Fingerprint?.filter { it.isLetterOrDigit() }?.uppercase(java.util.Locale.ROOT)
                    ?.takeIf { it.isNotEmpty() }
                boundFp == null || (
                    normPeer != null &&
                        java.security.MessageDigest.isEqual(
                            boundFp.toByteArray(Charsets.US_ASCII),
                            normPeer.toByteArray(Charsets.US_ASCII),
                        )
                    )
            }
            if (nextClients.size == current.clients.size) return@withLockedFile false
            cachedPairedClients = null
            writeEncryptedJsonLocked(
                file = pairedClientsFile,
                plainJson = json.encodeToString(CompanionClientsVault.serializer(), current.copy(clients = nextClients)),
                entropy = CLIENTS_ENTROPY,
                description = "Dialbird LAN Companion Clients",
            )
            updatePairedClientsCacheLocked(nextClients)
            true
        }
    }

    private fun readFileStamp(file: File): FileStamp? = try {
        val attrs = Files.readAttributes(file.toPath(), BasicFileAttributes::class.java)
        val instant = attrs.lastModifiedTime().toInstant()
        FileStamp(
            exists = true,
            lastModifiedEpochSec = instant.epochSecond,
            lastModifiedNanos = instant.nano,
            size = attrs.size(),
            fileKey = attrs.fileKey(),
        )
    } catch (_: NoSuchFileException) {
        MISSING_FILE_STAMP
    } catch (_: Throwable) {
        null
    }

    private fun snapshotPairedClients(clients: List<PairedCompanionClient>): List<PairedCompanionClient> =
        if (clients.isEmpty()) emptyList() else Collections.unmodifiableList(ArrayList(clients))

    private fun updatePairedClientsCacheLocked(clients: List<PairedCompanionClient>) {
        val stamp = readFileStamp(pairedClientsFile)
        cachedPairedClients = if (stamp != null) {
            CachedPairedClients(stamp, snapshotPairedClients(clients))
        } else {
            null
        }
    }

    private fun readKeyVaultLocked(): TlsKeyVault {
        if (!tlsKeysFile.exists()) return TlsKeyVault()
        val plain = readDecryptedJsonLocked(tlsKeysFile, KEYS_ENTROPY)
        return json.decodeFromString(TlsKeyVault.serializer(), plain)
    }

    private fun readClientsVaultLocked(): CompanionClientsVault {
        pairedClientsVaultReadCount.incrementAndGet()
        if (!pairedClientsFile.exists()) return CompanionClientsVault()
        val plain = readDecryptedJsonLocked(pairedClientsFile, CLIENTS_ENTROPY)
        return json.decodeFromString(CompanionClientsVault.serializer(), plain)
    }

    private val cachedKeyProviders = ConcurrentHashMap<String, DesktopCredentialStore.AesVaultKeyProvider>()

    private fun keyProviderFor(file: File): DesktopCredentialStore.AesVaultKeyProvider {
        val cacheKey = runCatching { file.canonicalPath }.getOrElse { file.absolutePath }
        return cachedKeyProviders.computeIfAbsent(cacheKey) {
            val baseProvider = keyProviderFactory?.invoke(file) ?: run {
                val fallbackKeyFile = File(file.parentFile ?: File("."), ".${file.name}.key")
                DesktopCredentialStore.createOsVaultKeyProvider(
                    os = os,
                    fallbackKeyFile = fallbackKeyFile,
                    vaultAccount = DesktopCredentialStore.accountForVaultFile(file, os),
                )
            }
            if (baseProvider is DesktopCredentialStore.CachingAesVaultKeyProvider) {
                baseProvider
            } else {
                DesktopCredentialStore.CachingAesVaultKeyProvider(baseProvider)
            }
        }
    }

    private fun readDecryptedJsonLocked(file: File, entropy: ByteArray): String {
        val plainBytes = DesktopEncryptedVaultCodec.readDecryptedBytesLocked(
            file = file,
            os = os,
            dpapiEntropy = entropy,
            vaultLabel = "TLS vault",
            keyProvider = keyProviderFor(file),
            legacyKeyProviderFactory = { DesktopCredentialStore.legacyKeyProvider(file, os) },
            hasCustomKeyProvider = keyProviderFactory != null,
        )
        return plainBytes.toString(Charsets.UTF_8)
    }

    private fun writeEncryptedJsonLocked(
        file: File,
        plainJson: String,
        entropy: ByteArray,
        description: String,
    ) {
        val plainBytes = plainJson.toByteArray(Charsets.UTF_8)
        DesktopEncryptedVaultCodec.writeEncryptedBytesLocked(
            file = file,
            plainBytes = plainBytes,
            os = os,
            useDpapi = usesDpapi,
            dpapiEntropy = entropy,
            dpapiDescription = description,
            keyProvider = keyProviderFor(file),
            scopedAccount = keyProviderFactory == null && DesktopCredentialStore.isCustomVault(file, os),
        )
    }

    companion object {
        fun withLocalKeyFiles(paths: DesktopPlatformPaths): WindowsTlsKeyStore =
            WindowsTlsKeyStore(paths.tlsKeysFile, paths.pairedClientsFile, paths.os) { file ->
                DesktopCredentialStore.Local0600KeyFileProvider(DesktopCredentialStore.fallbackKey(file))
            }

        private val KEYS_ENTROPY = "Dialbird.Windows.TlsKeyVault.DPAPI.v1".toByteArray(Charsets.UTF_8)
        private val CLIENTS_ENTROPY = "Dialbird.Windows.CompanionClients.DPAPI.v1".toByteArray(Charsets.UTF_8)
        private val MISSING_FILE_STAMP = FileStamp(
            exists = false,
            lastModifiedEpochSec = 0L,
            lastModifiedNanos = 0,
            size = 0L,
            fileKey = null,
        )
    }
}
