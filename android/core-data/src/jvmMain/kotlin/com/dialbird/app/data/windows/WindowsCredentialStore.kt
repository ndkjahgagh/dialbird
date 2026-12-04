package com.dialbird.app.data.windows

import com.dialbird.app.data.config.JellyfinConfig
import com.dialbird.app.data.config.JellyfinSecretStore
import com.dialbird.app.data.config.SmbDvrConfig
import com.dialbird.app.data.config.SmbDvrSecretStore
import com.dialbird.app.data.config.SourceSecretProvider
import com.dialbird.app.data.config.SourceSecrets
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.util.Base64

/**
 * Windows DPAPI-backed encrypted credential store shared atomically between `DialbirdDesktop.exe`
 * and headless `dialbird-dvr-agent.exe` via `LocalState\Dialbird\secrets.dpapi.json`.
 *
 * Fails closed (throws an explicit exception) if an existing secrets file has been corrupted or
 * tampered with rather than silently returning blank secrets.
 */
class WindowsCredentialStore(
    val secretsFile: File,
) : SourceSecretProvider, SmbDvrSecretStore, JellyfinSecretStore {

    constructor(paths: WindowsPlatformPaths) : this(paths.secretsFile)

    @Serializable
    private data class DpapiEnvelope(
        val version: Int = 1,
        val ciphertextBase64: String,
    )

    @Serializable
    private data class VaultPayload(
        val version: Int = 1,
        val sourceSecrets: Map<String, SourceSecrets> = emptyMap(),
        val extraEpgUrls: Map<String, String> = emptyMap(),
        val smbDvrConfig: SmbDvrConfig? = null,
        val jellyfinConfig: JellyfinConfig? = null,
        val pendingDeletions: List<String> = emptyList(),
    )

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    private fun readVaultLocked(): VaultPayload {
        if (!secretsFile.exists()) return VaultPayload()
        val rawText = secretsFile.readText(Charsets.UTF_8)
        if (rawText.isBlank()) {
            throw IllegalStateException("Encrypted Windows credential file is empty/corrupted: $secretsFile")
        }
        val envelope = try {
            json.decodeFromString(DpapiEnvelope.serializer(), rawText)
        } catch (e: Throwable) {
            throw IllegalStateException("Encrypted Windows credential envelope is malformed", e)
        }
        if (envelope.version != 1) {
            throw IllegalStateException("Unsupported DPAPI credential envelope version: ${envelope.version}")
        }
        val cipherBytes = try {
            Base64.getDecoder().decode(envelope.ciphertextBase64)
        } catch (e: Throwable) {
            throw IllegalStateException("Encrypted Windows credential ciphertext is invalid Base64", e)
        }
        val plainBytes = WindowsDpapi.unprotect(cipherBytes, ENTROPY)
        return try {
            json.decodeFromString(VaultPayload.serializer(), plainBytes.toString(Charsets.UTF_8))
        } catch (e: Throwable) {
            throw IllegalStateException("Decrypted Windows credential payload is corrupted", e)
        }
    }

    private fun writeVaultLocked(vault: VaultPayload) {
        val plainBytes = json.encodeToString(VaultPayload.serializer(), vault).toByteArray(Charsets.UTF_8)
        val cipherBytes = WindowsDpapi.protect(plainBytes, ENTROPY, DESCRIPTION)
        val envelope = DpapiEnvelope(
            version = 1,
            ciphertextBase64 = Base64.getEncoder().encodeToString(cipherBytes),
        )
        WindowsDpapi.writeUtf8Atomic(secretsFile, json.encodeToString(DpapiEnvelope.serializer(), envelope))
    }

    private fun <T> readVault(block: (VaultPayload) -> T): T =
        WindowsDpapi.withLockedFile(secretsFile) { block(readVaultLocked()) }

    private fun mutateVault(transform: (VaultPayload) -> VaultPayload) {
        WindowsDpapi.withLockedFile(secretsFile) {
            val current = readVaultLocked()
            val next = transform(current)
            if (next != current || !secretsFile.exists()) {
                writeVaultLocked(next)
            }
        }
    }

    override fun getSecrets(sourceId: String): SourceSecrets = readVault { vault ->
        vault.sourceSecrets[sourceId] ?: SourceSecrets()
    }

    override fun setSecrets(sourceId: String, secrets: SourceSecrets) {
        mutateVault { vault ->
            vault.copy(sourceSecrets = vault.sourceSecrets + (sourceId to secrets))
        }
    }

    override fun setSecretsBatch(updates: Map<String, SourceSecrets>) {
        if (updates.isEmpty()) return
        mutateVault { vault ->
            val next = vault.sourceSecrets.toMutableMap()
            updates.forEach { (id, s) -> next[id] = s }
            vault.copy(sourceSecrets = next)
        }
    }

    override fun rawSecretSnapshot(sourceIds: Collection<String>): Map<String, String?> = readVault { vault ->
        sourceIds.associateWith { id ->
            vault.sourceSecrets[id]?.let { json.encodeToString(SourceSecrets.serializer(), it) }
        }
    }

    override fun restoreRawSecretSnapshot(snapshot: Map<String, String?>) {
        if (snapshot.isEmpty()) return
        mutateVault { vault ->
            val next = vault.sourceSecrets.toMutableMap()
            snapshot.forEach { (id, raw) ->
                if (raw == null) {
                    next.remove(id)
                } else {
                    next[id] = json.decodeFromString(SourceSecrets.serializer(), raw)
                }
            }
            vault.copy(sourceSecrets = next)
        }
    }

    override fun deleteSecrets(sourceId: String) {
        mutateVault { vault ->
            vault.copy(sourceSecrets = vault.sourceSecrets - sourceId)
        }
    }

    override fun allSecrets(): Map<String, SourceSecrets> = readVault { vault -> vault.sourceSecrets }

    override fun getExtraEpgUrl(id: String): String = readVault { vault ->
        vault.extraEpgUrls[id] ?: ""
    }

    override fun setExtraEpgUrl(id: String, url: String) {
        mutateVault { vault ->
            val next = vault.extraEpgUrls.toMutableMap()
            if (url.isBlank()) next.remove(id) else next[id] = url
            vault.copy(extraEpgUrls = next)
        }
    }

    override fun setExtraEpgUrlsBatch(updates: Map<String, String>) {
        if (updates.isEmpty()) return
        mutateVault { vault ->
            val next = vault.extraEpgUrls.toMutableMap()
            updates.forEach { (id, url) ->
                if (url.isBlank()) next.remove(id) else next[id] = url
            }
            vault.copy(extraEpgUrls = next)
        }
    }

    override fun deleteExtraEpgUrl(id: String) {
        mutateVault { vault ->
            vault.copy(extraEpgUrls = vault.extraEpgUrls - id)
        }
    }

    override fun allExtraEpgUrls(): Map<String, String> = readVault { vault -> vault.extraEpgUrls }

    override fun getSmbDvrConfig(): SmbDvrConfig = readVault { vault ->
        vault.smbDvrConfig ?: SmbDvrConfig()
    }

    override fun setSmbDvrConfig(config: SmbDvrConfig) {
        mutateVault { vault -> vault.copy(smbDvrConfig = config) }
    }

    override fun clearSmbDvrConfig() {
        mutateVault { vault -> vault.copy(smbDvrConfig = null) }
    }

    override fun getJellyfinConfig(): JellyfinConfig = readVault { vault ->
        vault.jellyfinConfig ?: JellyfinConfig()
    }

    override fun setJellyfinConfig(config: JellyfinConfig) {
        mutateVault { vault -> vault.copy(jellyfinConfig = config) }
    }

    override fun clearJellyfinConfig() {
        mutateVault { vault -> vault.copy(jellyfinConfig = null) }
    }

    override fun markPendingDeletion(id: String) {
        mutateVault { vault ->
            val next = (vault.pendingDeletions + id).distinct()
            vault.copy(pendingDeletions = next)
        }
    }

    override fun pendingDeletions(): Set<String> = readVault { vault ->
        vault.pendingDeletions.toSet()
    }

    override fun clearPendingDeletion(id: String) {
        mutateVault { vault ->
            vault.copy(pendingDeletions = vault.pendingDeletions.filterNot { it == id })
        }
    }

    companion object {
        private val ENTROPY = "Dialbird.Windows.CredentialVault.DPAPI.v1".toByteArray(Charsets.UTF_8)
        private const val DESCRIPTION = "Dialbird Windows Credential Vault"
    }
}
