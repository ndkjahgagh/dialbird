package com.dialbird.app.data.windows

import com.dialbird.app.data.config.PlatformTlsKeyStore
import com.dialbird.app.data.config.PlatformTlsKeyStoreRegistry
import com.dialbird.app.data.config.StoredTlsKeyMaterial
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.security.SecureRandom
import java.util.Base64

@Serializable
data class PairedCompanionClient(
    val clientId: String,
    val label: String,
    val certSha256Fingerprint: String? = null,
    val bearerToken: String,
    val createdAtMs: Long,
)

/**
 * Windows DPAPI-protected store for EC P-256 TLS keypairs ([PlatformTlsKeyStore]) and paired
 * Apple/LAN DVR Companion clients (`LanDvrCompanionServer`).
 */
class WindowsTlsKeyStore(
    val tlsKeysFile: File,
    val pairedClientsFile: File,
) : PlatformTlsKeyStore {

    constructor(paths: WindowsPlatformPaths) : this(
        tlsKeysFile = paths.tlsKeysFile,
        pairedClientsFile = paths.pairedClientsFile,
    )

    @Serializable
    private data class DpapiEnvelope(
        val version: Int = 1,
        val ciphertextBase64: String,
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

    private fun readDecryptedJsonLocked(file: File, entropy: ByteArray): String {
        val raw = file.readText(Charsets.UTF_8)
        if (raw.isBlank()) throw IllegalStateException("DPAPI key file is empty/corrupted: $file")
        val env = json.decodeFromString(DpapiEnvelope.serializer(), raw)
        val cipher = Base64.getDecoder().decode(env.ciphertextBase64)
        return WindowsDpapi.unprotect(cipher, entropy).toString(Charsets.UTF_8)
    }

    private fun writeEncryptedJsonLocked(
        file: File,
        plainJson: String,
        entropy: ByteArray,
        description: String,
    ) {
        val cipher = WindowsDpapi.protect(plainJson.toByteArray(Charsets.UTF_8), entropy, description)
        val env = DpapiEnvelope(version = 1, ciphertextBase64 = Base64.getEncoder().encodeToString(cipher))
        WindowsDpapi.writeUtf8Atomic(file, json.encodeToString(DpapiEnvelope.serializer(), env))
    }

    companion object {
        private val KEYS_ENTROPY = "Dialbird.Windows.TlsKeyVault.DPAPI.v1".toByteArray(Charsets.UTF_8)
        private val CLIENTS_ENTROPY = "Dialbird.Windows.CompanionClients.DPAPI.v1".toByteArray(Charsets.UTF_8)
    }
}
