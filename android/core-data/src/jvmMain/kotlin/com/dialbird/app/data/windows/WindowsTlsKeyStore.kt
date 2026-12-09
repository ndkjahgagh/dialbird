package com.dialbird.app.data.windows

import com.dialbird.app.data.config.PlatformCrypto
import com.dialbird.app.data.config.PlatformTlsKeyStore
import com.dialbird.app.data.config.PlatformTlsKeyStoreRegistry
import com.dialbird.app.data.config.StoredTlsKeyMaterial
import com.dialbird.app.data.desktop.DesktopCredentialStore
import com.dialbird.app.data.desktop.DesktopOs
import com.dialbird.app.data.desktop.DesktopPlatformPaths
import com.dialbird.app.data.desktop.detectDesktopOs
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap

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
    private data class EncryptedEnvelope(
        val version: Int = 1,
        val algorithm: String? = null,
        val ivBase64: String? = null,
        val ciphertextBase64: String,
        val scopedAccount: Boolean = false,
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

    fun getOrCreateCompanionPairingSecret(): String = WindowsDpapi.withLockedFile(pairedClientsFile) {
        val current = readClientsVaultLocked()
        if (current.pairingSecret.isNotBlank()) return@withLockedFile current.pairingSecret
        val bytes = ByteArray(24).also(SecureRandom()::nextBytes)
        val secret = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
        val next = current.copy(pairingSecret = secret)
        writeEncryptedJsonLocked(
            file = pairedClientsFile,
            plainJson = json.encodeToString(CompanionClientsVault.serializer(), next),
            entropy = CLIENTS_ENTROPY,
            description = "Dialbird LAN Companion Clients",
        )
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

    fun listPairedClients(): List<PairedCompanionClient> = WindowsDpapi.withLockedFile(pairedClientsFile) {
        readClientsVaultLocked().clients
    }

    fun upsertPairedClient(client: PairedCompanionClient) {
        WindowsDpapi.withLockedFile(pairedClientsFile) {
            val current = readClientsVaultLocked()
            val nextClients = current.clients.filterNot { it.clientId == client.clientId } + client
            val next = current.copy(clients = nextClients)
            writeEncryptedJsonLocked(
                file = pairedClientsFile,
                plainJson = json.encodeToString(CompanionClientsVault.serializer(), next),
                entropy = CLIENTS_ENTROPY,
                description = "Dialbird LAN Companion Clients",
            )
        }
    }

    fun removePairedClient(clientId: String): Boolean = WindowsDpapi.withLockedFile(pairedClientsFile) {
        val current = readClientsVaultLocked()
        val nextClients = current.clients.filterNot { it.clientId == clientId }
        if (nextClients.size == current.clients.size) return@withLockedFile false
        writeEncryptedJsonLocked(
            file = pairedClientsFile,
            plainJson = json.encodeToString(CompanionClientsVault.serializer(), current.copy(clients = nextClients)),
            entropy = CLIENTS_ENTROPY,
            description = "Dialbird LAN Companion Clients",
        )
        true
    }

    private fun readKeyVaultLocked(): TlsKeyVault {
        if (!tlsKeysFile.exists()) return TlsKeyVault()
        val plain = readDecryptedJsonLocked(tlsKeysFile, KEYS_ENTROPY)
        return json.decodeFromString(TlsKeyVault.serializer(), plain)
    }

    private fun readClientsVaultLocked(): CompanionClientsVault {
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
            DesktopCredentialStore.CachingAesVaultKeyProvider(baseProvider)
        }
    }

    private fun readDecryptedJsonLocked(file: File, entropy: ByteArray): String {
        val raw = file.readText(Charsets.UTF_8)
        if (raw.isBlank()) throw IllegalStateException("Encrypted TLS key file is empty/corrupted: $file")
        val env = try {
            json.decodeFromString(EncryptedEnvelope.serializer(), raw)
        } catch (e: Throwable) {
            throw IllegalStateException("Encrypted TLS key envelope is malformed: $file", e)
        }
        val cipher = try {
            Base64.getDecoder().decode(env.ciphertextBase64)
        } catch (e: Throwable) {
            throw IllegalStateException("Encrypted TLS key ciphertext is invalid Base64: $file", e)
        }
        val plainBytes = when (env.version) {
            1 -> {
                if (os != DesktopOs.WINDOWS) {
                    throw IllegalStateException("Windows DPAPI TLS vault cannot be decrypted on ${os.name}")
                }
                WindowsDpapi.unprotect(cipher, entropy)
            }
            2 -> {
                if (env.algorithm != ALG_AES_256_GCM) {
                    throw IllegalStateException("Unsupported TLS vault algorithm: ${env.algorithm}")
                }
                val iv = try {
                    Base64.getDecoder().decode(env.ivBase64 ?: "")
                } catch (e: Throwable) {
                    throw IllegalStateException("Invalid AES-GCM IV in TLS vault: $file", e)
                }
                if (iv.size != 12 || cipher.size < 16) {
                    throw IllegalStateException("Malformed AES-GCM envelope in TLS vault: $file")
                }
                val legacy = keyProviderFactory == null && !env.scopedAccount && DesktopCredentialStore.isCustomVault(file, os)
                val provider = if (legacy) DesktopCredentialStore.legacyKeyProvider(file, os) else keyProviderFor(file)
                val key = DesktopCredentialStore.readOrFailClosedForExistingVault(file, provider)
                try {
                    PlatformCrypto.openAesGcm(key, iv, cipher).also {
                        if (legacy) keyProviderFor(file).getOrCreateKey().fill(0)
                    }
                } catch (e: Throwable) {
                    throw IllegalStateException("Failed to verify/decrypt AES-256-GCM TLS vault: $file", e)
                } finally {
                    key.fill(0)
                }
            }
            else -> throw IllegalStateException("Unsupported TLS vault envelope version: ${env.version}")
        }
        return plainBytes.toString(Charsets.UTF_8)
    }

    private fun writeEncryptedJsonLocked(
        file: File,
        plainJson: String,
        entropy: ByteArray,
        description: String,
    ) {
        val plainBytes = plainJson.toByteArray(Charsets.UTF_8)
        val useDpapi = os == DesktopOs.WINDOWS && keyProviderFactory == null
        val env = if (useDpapi) {
            val cipher = WindowsDpapi.protect(plainBytes, entropy, description)
            EncryptedEnvelope(
                version = 1,
                ciphertextBase64 = Base64.getEncoder().encodeToString(cipher),
            )
        } else {
            val iv = PlatformCrypto.randomBytes(12)
            val key = DesktopCredentialStore.resolveKeyForVaultWrite(file, keyProviderFor(file))
            val cipher = try {
                PlatformCrypto.sealAesGcm(key, iv, plainBytes)
            } finally {
                key.fill(0)
            }
            EncryptedEnvelope(
                version = 2,
                scopedAccount = keyProviderFactory == null && DesktopCredentialStore.isCustomVault(file, os),
                algorithm = ALG_AES_256_GCM,
                ivBase64 = Base64.getEncoder().encodeToString(iv),
                ciphertextBase64 = Base64.getEncoder().encodeToString(cipher),
            )
        }
        WindowsDpapi.writeUtf8Atomic(file, json.encodeToString(EncryptedEnvelope.serializer(), env))
        DesktopCredentialStore.applyPosixOwnerOnlyPermissions(file)
    }

    companion object {
        fun withLocalKeyFiles(paths: DesktopPlatformPaths): WindowsTlsKeyStore =
            WindowsTlsKeyStore(paths.tlsKeysFile, paths.pairedClientsFile, paths.os) { file ->
                DesktopCredentialStore.Local0600KeyFileProvider(DesktopCredentialStore.fallbackKey(file))
            }

        private const val ALG_AES_256_GCM = "AES-256-GCM"
        private val KEYS_ENTROPY = "Dialbird.Windows.TlsKeyVault.DPAPI.v1".toByteArray(Charsets.UTF_8)
        private val CLIENTS_ENTROPY = "Dialbird.Windows.CompanionClients.DPAPI.v1".toByteArray(Charsets.UTF_8)
    }
}
