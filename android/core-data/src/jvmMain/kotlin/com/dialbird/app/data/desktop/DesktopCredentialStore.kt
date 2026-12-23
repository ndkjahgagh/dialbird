package com.dialbird.app.data.desktop

import com.dialbird.app.data.config.JellyfinConfig
import com.dialbird.app.data.config.JellyfinSecretStore
import com.dialbird.app.data.config.PlatformCrypto
import com.dialbird.app.data.config.PlexConfig
import com.dialbird.app.data.config.PlexSecretStore
import com.dialbird.app.data.config.SmbDvrConfig
import com.dialbird.app.data.config.SmbDvrSecretStore
import com.dialbird.app.data.config.SourceSecretProvider
import com.dialbird.app.data.config.SourceSecrets
import com.dialbird.app.data.config.TmdbConfig
import com.dialbird.app.data.config.TmdbSecretStore
import com.dialbird.app.data.config.UserSyncConfig
import com.dialbird.app.data.config.UserSyncSecretStore
import com.dialbird.app.data.windows.WindowsDpapi
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.PosixFilePermissions
import java.util.Base64
import java.util.concurrent.TimeUnit

/**
 * Cross-OS desktop credential vault:
 * - Windows: DPAPI (`CryptProtectData` / `CryptUnprotectData`), wire-compatible with `WindowsCredentialStore`
 * - macOS: Keychain (`security` CLI) storing the 256-bit AES-GCM master key (with `0600` local fallback)
 * - Linux: `secret-tool` (libsecret) storing the 256-bit AES-GCM master key (with `0600` local fallback)
 *
 * Fails closed (throws [IllegalStateException]) on corrupted or tampered vault envelopes.
 */
class DesktopCredentialStore internal constructor(
    val secretsFile: File,
    val os: DesktopOs = detectDesktopOs(),
    private val keyProviderOverride: AesVaultKeyProvider? = null,
) : SourceSecretProvider,
    SmbDvrSecretStore,
    JellyfinSecretStore,
    PlexSecretStore,
    TmdbSecretStore,
    UserSyncSecretStore {

    constructor(secretsFile: File) : this(secretsFile = secretsFile, os = detectDesktopOs(), keyProviderOverride = null)
    constructor(paths: DesktopPlatformPaths) : this(secretsFile = paths.secretsFile, os = paths.os, keyProviderOverride = null)

    @Serializable
    private data class VaultPayload(
        val version: Int = 1,
        val sourceSecrets: Map<String, SourceSecrets> = emptyMap(),
        val extraEpgUrls: Map<String, String> = emptyMap(),
        val smbDvrConfig: SmbDvrConfig? = null,
        val jellyfinConfig: JellyfinConfig? = null,
        val plexConfig: PlexConfig? = null,
        val tmdbConfig: TmdbConfig? = null,
        val userSyncConfig: UserSyncConfig? = null,
        val backupExtensions: String? = null,
        val pendingDeletions: List<String> = emptyList(),
    )

    internal interface AesVaultKeyProvider {
        fun readExistingKey(): ByteArray? = getOrCreateKey()
        fun createKeyOnFirstUse(): ByteArray = getOrCreateKey()
        fun getOrCreateKey(): ByteArray

        /** False while the OS key store cannot be queried, so a missing key may only be out of reach. */
        fun isKeyStoreAvailable(): Boolean = true
    }

    internal data class VaultCommandResult(
        val exitCode: Int?,
        val stdout: String,
        val stderr: String,
        val timedOut: Boolean = false,
        val spawnError: Throwable? = null,
    )

    internal interface VaultCommandRunner {
        fun run(cmd: List<String>, stdinText: String? = null): VaultCommandResult
    }

    internal sealed interface VaultKeyLookupResult {
        data class Found(val key: ByteArray) : VaultKeyLookupResult
        data object NotFound : VaultKeyLookupResult
        data class ToolUnavailable(val reason: String, val cause: Throwable? = null) : VaultKeyLookupResult
        data class Failure(val reason: String, val cause: Throwable? = null) : VaultKeyLookupResult
    }

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    private data class VaultFileStamp(
        val lastModifiedNs: Long,
        val length: Long,
    )

    private val cacheLock = Any()
    private var cachedStamp: VaultFileStamp? = null
    private var cachedVault: VaultPayload? = null

    private fun currentVaultStamp(): VaultFileStamp? = try {
        val attrs = Files.readAttributes(secretsFile.toPath(), BasicFileAttributes::class.java)
        VaultFileStamp(
            lastModifiedNs = attrs.lastModifiedTime().to(TimeUnit.NANOSECONDS),
            length = attrs.size(),
        )
    } catch (_: NoSuchFileException) {
        null
    } catch (_: Throwable) {
        if (!secretsFile.exists()) null
        else VaultFileStamp(
            lastModifiedNs = TimeUnit.MILLISECONDS.toNanos(secretsFile.lastModified()),
            length = secretsFile.length(),
        )
    }

    private fun invalidateCache() {
        synchronized(cacheLock) {
            cachedStamp = null
            cachedVault = null
        }
    }

    private val fallbackKeyFile: File
        get() = File(secretsFile.parentFile ?: File("."), ".${secretsFile.name}.key")

    private val aesKeyProvider: AesVaultKeyProvider by lazy {
        keyProviderOverride ?: CachingAesVaultKeyProvider(
            createOsVaultKeyProvider(
                os = os,
                fallbackKeyFile = fallbackKeyFile,
                vaultAccount = accountForVaultFile(secretsFile, os),
            ),
        )
    }

    private fun readVaultLocked(): VaultPayload {
        if (!secretsFile.exists()) return VaultPayload()
        val plainBytes = DesktopEncryptedVaultCodec.readDecryptedBytesLocked(
            file = secretsFile,
            os = os,
            dpapiEntropy = DPAPI_ENTROPY,
            vaultLabel = "desktop credential vault",
            keyProvider = aesKeyProvider,
            legacyKeyProviderFactory = { legacyKeyProvider(secretsFile, os) },
            hasCustomKeyProvider = keyProviderOverride != null,
            onDecryptFailure = { invalidateCache() },
        )
        return try {
            json.decodeFromString(VaultPayload.serializer(), plainBytes.toString(Charsets.UTF_8))
        } catch (e: Throwable) {
            throw IllegalStateException("Decrypted desktop credential payload is corrupted", e)
        }
    }

    private fun writeVaultLocked(vault: VaultPayload) {
        val plainBytes = json.encodeToString(VaultPayload.serializer(), vault).toByteArray(Charsets.UTF_8)
        DesktopEncryptedVaultCodec.writeEncryptedBytesLocked(
            file = secretsFile,
            plainBytes = plainBytes,
            os = os,
            useDpapi = os == DesktopOs.WINDOWS && keyProviderOverride == null,
            dpapiEntropy = DPAPI_ENTROPY,
            dpapiDescription = DPAPI_DESCRIPTION,
            keyProvider = aesKeyProvider,
            scopedAccount = keyProviderOverride == null && isCustomVault(secretsFile, os),
        )
    }

    private fun <T> readVault(block: (VaultPayload) -> T): T {
        val stamp = currentVaultStamp()
        if (stamp == null) {
            invalidateCache()
            return block(VaultPayload())
        }
        synchronized(cacheLock) {
            val cached = cachedVault
            if (cached != null && cachedStamp == stamp) {
                return block(cached)
            }
        }
        val payload = WindowsDpapi.withLockedFile(secretsFile) {
            val lockedStamp = currentVaultStamp()
            if (lockedStamp == null) {
                invalidateCache()
                VaultPayload()
            } else {
                val hit = synchronized(cacheLock) {
                    val cached = cachedVault
                    if (cached != null && cachedStamp == lockedStamp) cached else null
                }
                if (hit != null) {
                    hit
                } else {
                    val loaded = readVaultLocked()
                    val postStamp = currentVaultStamp()
                    synchronized(cacheLock) {
                        cachedStamp = postStamp
                        cachedVault = loaded
                    }
                    loaded
                }
            }
        }
        return block(payload)
    }

    private fun mutateVault(transform: (VaultPayload) -> VaultPayload) {
        WindowsDpapi.withLockedFile(secretsFile) {
            val current = readVaultLocked()
            val next = transform(current)
            if (next != current || !secretsFile.exists()) {
                writeVaultLocked(next)
            }
            val postStamp = currentVaultStamp()
            synchronized(cacheLock) {
                cachedStamp = postStamp
                cachedVault = next
            }
        }
    }

    override fun getSecrets(sourceId: String): SourceSecrets = readVault { vault ->
        vault.sourceSecrets[sourceId] ?: SourceSecrets()
    }

    override fun setSecrets(sourceId: String, secrets: SourceSecrets) {
        setSecretsBatch(mapOf(sourceId to secrets))
    }

    override fun setSecretsBatch(updates: Map<String, SourceSecrets>) {
        if (updates.isEmpty()) return
        mutateVault { vault ->
            val next = vault.sourceSecrets.toMutableMap()
            updates.forEach { (id, update) ->
                val oldKey = next[id]?.streamStorageKey.orEmpty()
                val effectiveKey = update.streamStorageKey.takeIf { it.isNotBlank() } ?: oldKey
                next[id] = if (effectiveKey == update.streamStorageKey) {
                    update
                } else {
                    update.copy(streamStorageKey = effectiveKey)
                }
            }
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
            vault.copy(sourceSecrets = vault.sourceSecrets - sourceId, pendingDeletions = vault.pendingDeletions - sourceId)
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

    override fun getPlexConfig(): PlexConfig = readVault { vault ->
        vault.plexConfig ?: PlexConfig()
    }

    override fun setPlexConfig(config: PlexConfig) {
        mutateVault { vault -> vault.copy(plexConfig = config) }
    }

    override fun clearPlexConfig() {
        mutateVault { vault -> vault.copy(plexConfig = null) }
    }

    override fun getTmdbConfig(): TmdbConfig = readVault { vault ->
        vault.tmdbConfig ?: TmdbConfig()
    }

    override fun setTmdbConfig(config: TmdbConfig) {
        mutateVault { vault -> vault.copy(tmdbConfig = config) }
    }

    override fun clearTmdbConfig() {
        mutateVault { vault -> vault.copy(tmdbConfig = null) }
    }

    override fun readBackupExtensions(): String? = readVault { it.backupExtensions }

    override fun writeBackupExtensions(value: String?) {
        mutateVault { it.copy(backupExtensions = value) }
    }

    override fun getUserSyncConfig(): UserSyncConfig = readVault { vault ->
        vault.userSyncConfig ?: UserSyncConfig()
    }

    override fun setUserSyncConfig(config: UserSyncConfig) {
        mutateVault { vault -> vault.copy(userSyncConfig = config) }
    }

    override fun clearUserSyncConfig() {
        mutateVault { vault -> vault.copy(userSyncConfig = null) }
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

    internal class CachingAesVaultKeyProvider(
        private val delegate: AesVaultKeyProvider,
    ) : AesVaultKeyProvider {
        private val lock = Any()
        private var cachedKey: ByteArray? = null

        override fun readExistingKey(): ByteArray? = synchronized(lock) {
            cachedKey?.let { return it.copyOf() }
            val existing = delegate.readExistingKey() ?: return null
            cachedKey = existing.copyOf()
            existing
        }

        override fun createKeyOnFirstUse(): ByteArray = synchronized(lock) {
            cachedKey?.let { return it.copyOf() }
            val created = delegate.createKeyOnFirstUse()
            cachedKey = created.copyOf()
            created
        }

        override fun isKeyStoreAvailable(): Boolean = delegate.isKeyStoreAvailable()

        fun clearCache() {
            synchronized(lock) {
                cachedKey?.fill(0)
                cachedKey = null
            }
            (delegate as? CachingAesVaultKeyProvider)?.clearCache()
        }

        override fun getOrCreateKey(): ByteArray = synchronized(lock) {
            readExistingKey() ?: createKeyOnFirstUse()
        }
    }

    internal class Local0600KeyFileProvider(private val keyFile: File) : AesVaultKeyProvider {
        override fun readExistingKey(): ByteArray? {
            if (!keyFile.exists()) return null
            val decoded = runCatching { Base64.getDecoder().decode(keyFile.readText(Charsets.UTF_8).trim()) }.getOrNull()
            if (decoded != null && decoded.size == 32) return decoded
            throw IllegalStateException("Desktop AES vault key file is corrupted: $keyFile")
        }

        override fun createKeyOnFirstUse(): ByteArray {
            readExistingKey()?.let { return it }
            val key = PlatformCrypto.randomBytes(32)
            WindowsDpapi.writeUtf8Atomic(keyFile, Base64.getEncoder().encodeToString(key))
            applyPosixOwnerOnlyPermissions(keyFile)
            return key
        }

        override fun getOrCreateKey(): ByteArray = readExistingKey() ?: createKeyOnFirstUse()
    }

    internal class MacOsKeychainKeyProvider(
        private val fallbackKeyFile: File,
        private val commandRunner: VaultCommandRunner = ProcessVaultCommandRunner,
        private val keychainAccount: String = accountFromFallbackKeyFile(fallbackKeyFile),
    ) : AesVaultKeyProvider {
        private val fallback = Local0600KeyFileProvider(fallbackKeyFile)

        override fun isKeyStoreAvailable(): Boolean = lookupKey() !is VaultKeyLookupResult.ToolUnavailable

        internal fun lookupKey(): VaultKeyLookupResult {
            val res = commandRunner.run(
                listOf(MACOS_SECURITY_BIN, "find-generic-password", "-a", keychainAccount, "-s", KEYCHAIN_SERVICE, "-w"),
            )
            if (res.spawnError != null || res.exitCode == 127) {
                return VaultKeyLookupResult.ToolUnavailable("macOS Keychain CLI '$MACOS_SECURITY_BIN' is unavailable", res.spawnError)
            }
            if (res.timedOut) {
                return VaultKeyLookupResult.Failure("macOS Keychain lookup timed out")
            }
            if (res.exitCode == 0) {
                val decoded = decodeBase64Key(res.stdout)
                return if (decoded != null) {
                    VaultKeyLookupResult.Found(decoded)
                } else {
                    VaultKeyLookupResult.Failure("macOS Keychain returned malformed vault key")
                }
            }
            if (res.exitCode == MACOS_ERR_SEC_ITEM_NOT_FOUND) {
                return VaultKeyLookupResult.NotFound
            }
            val detail = res.stderr.trim().ifBlank { "exitCode=${res.exitCode}" }
            return VaultKeyLookupResult.Failure("macOS Keychain lookup failed ($detail)")
        }

        private fun storeInKeychainViaStdin(b64: String): VaultCommandResult {
            // Pass secret via `/usr/bin/security -i` stdin rather than `-w <b64>` argv to prevent `ps aux` leaks.
            // Omit -U so Keychain never silently overwrites an existing vault key.
            val cmdLine = buildString {
                append("add-generic-password -a \"")
                append(escapeSecurityArg(keychainAccount))
                append("\" -s \"")
                append(escapeSecurityArg(KEYCHAIN_SERVICE))
                append("\" -w \"")
                append(escapeSecurityArg(b64))
                append("\"\n")
            }
            return commandRunner.run(listOf(MACOS_SECURITY_BIN, "-i"), stdinText = cmdLine)
        }

        private fun isKeychainStoreSuccess(storeRes: VaultCommandResult): Boolean {
            val hasErrorOutput = storeRes.stderr.contains("SecKeychain", ignoreCase = true) ||
                storeRes.stderr.contains("errSec", ignoreCase = true) ||
                storeRes.stderr.contains("error", ignoreCase = true)
            return storeRes.exitCode == 0 && !storeRes.timedOut && storeRes.spawnError == null && !hasErrorOutput
        }

        // security -i can report success even when the interactive command failed.
        private fun keychainContains(expected: ByteArray): Boolean {
            val readBack = lookupKey() as? VaultKeyLookupResult.Found ?: return false
            return try {
                readBack.key.contentEquals(expected)
            } finally {
                readBack.key.fill(0)
            }
        }

        private fun migrateFallbackKeyIfPossible(existingFallback: ByteArray) {
            val b64 = Base64.getEncoder().encodeToString(existingFallback)
            val storeRes = storeInKeychainViaStdin(b64)
            if (isKeychainStoreSuccess(storeRes) && keychainContains(existingFallback)) {
                securelyDeleteFallbackKeyFile(fallbackKeyFile)
            }
        }

        override fun readExistingKey(): ByteArray? = when (val lookup = lookupKey()) {
            is VaultKeyLookupResult.Found -> lookup.key
            is VaultKeyLookupResult.Failure -> throw IllegalStateException(lookup.reason, lookup.cause)
            is VaultKeyLookupResult.ToolUnavailable -> fallback.readExistingKey()
            is VaultKeyLookupResult.NotFound -> {
                val existingFallback = fallback.readExistingKey() ?: return null
                // Migrate legacy per-file fallback key into Keychain when available and delete plaintext .key on success.
                migrateFallbackKeyIfPossible(existingFallback)
                existingFallback
            }
        }

        override fun createKeyOnFirstUse(): ByteArray = when (val lookup = lookupKey()) {
            is VaultKeyLookupResult.Found -> lookup.key
            is VaultKeyLookupResult.Failure -> throw IllegalStateException(lookup.reason, lookup.cause)
            is VaultKeyLookupResult.ToolUnavailable -> fallback.createKeyOnFirstUse()
            is VaultKeyLookupResult.NotFound -> {
                fallback.readExistingKey()?.let { existingFallback ->
                    migrateFallbackKeyIfPossible(existingFallback)
                    return existingFallback
                }
                val key = PlatformCrypto.randomBytes(32)
                val b64 = Base64.getEncoder().encodeToString(key)
                val storeRes = storeInKeychainViaStdin(b64)
                val isDuplicate = storeRes.exitCode == MACOS_ERR_SEC_DUPLICATE_ITEM ||
                    storeRes.stderr.contains("already exists", ignoreCase = true)
                if (isKeychainStoreSuccess(storeRes) && !isDuplicate) {
                    if (!keychainContains(key)) {
                        key.fill(0)
                        throw IllegalStateException("Could not verify the new vault key in macOS Keychain")
                    }
                    key
                } else if (isDuplicate) {
                    key.fill(0)
                    when (val retry = lookupKey()) {
                        is VaultKeyLookupResult.Found -> retry.key
                        is VaultKeyLookupResult.Failure -> throw IllegalStateException(retry.reason, retry.cause)
                        else -> throw IllegalStateException("macOS Keychain reported duplicate vault key that could not be read")
                    }
                } else if (storeRes.spawnError != null || storeRes.exitCode == 127) {
                    key.fill(0)
                    fallback.createKeyOnFirstUse()
                } else {
                    key.fill(0)
                    val detail = storeRes.stderr.trim().ifBlank {
                        if (storeRes.timedOut) "timed out" else "exitCode=${storeRes.exitCode}"
                    }
                    throw IllegalStateException("Failed to store vault key in macOS Keychain ($detail)")
                }
            }
        }

        override fun getOrCreateKey(): ByteArray = readExistingKey() ?: createKeyOnFirstUse()
    }

    internal class LinuxSecretToolKeyProvider(
        private val fallbackKeyFile: File,
        private val commandRunner: VaultCommandRunner = ProcessVaultCommandRunner,
        private val keychainAccount: String = accountFromFallbackKeyFile(fallbackKeyFile),
    ) : AesVaultKeyProvider {
        private val fallback = Local0600KeyFileProvider(fallbackKeyFile)

        private fun secretToolExecutable(): String = resolveTrustedLinuxSecretToolPath()

        private fun isSecretServiceUnavailable(res: VaultCommandResult): Boolean =
            res.spawnError != null ||
                res.exitCode == 127 ||
                (
                    res.exitCode == 1 &&
                        !res.timedOut &&
                        res.stderr.isNotBlank() &&
                        LINUX_SECRET_SERVICE_UNAVAILABLE_RE.containsMatchIn(res.stderr)
                    )

        override fun isKeyStoreAvailable(): Boolean = lookupKey() !is VaultKeyLookupResult.ToolUnavailable

        internal fun lookupKey(): VaultKeyLookupResult {
            val bin = secretToolExecutable()
            val res = commandRunner.run(
                listOf(bin, "lookup", "service", KEYCHAIN_SERVICE, "account", keychainAccount),
            )
            if (res.timedOut) {
                return VaultKeyLookupResult.Failure("Linux Secret Service lookup timed out")
            }
            if (isSecretServiceUnavailable(res)) {
                val detail = res.stderr.trim().ifBlank { "Linux '$bin' is unavailable" }
                return VaultKeyLookupResult.ToolUnavailable("Linux Secret Service is unavailable ($detail)", res.spawnError)
            }
            if (res.exitCode == 0) {
                val decoded = decodeBase64Key(res.stdout)
                return if (decoded != null) {
                    VaultKeyLookupResult.Found(decoded)
                } else {
                    VaultKeyLookupResult.Failure("Linux Secret Service returned malformed or empty vault key")
                }
            }
            if (res.exitCode == 1 && res.stderr.isBlank()) {
                return VaultKeyLookupResult.NotFound
            }
            val detail = res.stderr.trim().ifBlank { "exitCode=${res.exitCode}" }
            return VaultKeyLookupResult.Failure("Linux Secret Service lookup failed ($detail)")
        }

        private fun storeInSecretTool(b64: String): VaultCommandResult =
            commandRunner.run(
                listOf(secretToolExecutable(), "store", "--label=Dialbird Credential Vault", "service", KEYCHAIN_SERVICE, "account", keychainAccount),
                stdinText = b64,
            )

        private fun migrateFallbackKeyIfPossible(existingFallback: ByteArray) {
            val storeRes = storeInSecretTool(Base64.getEncoder().encodeToString(existingFallback))
            if (storeRes.exitCode == 0 && !storeRes.timedOut && storeRes.spawnError == null) {
                val verified = when (val readBack = lookupKey()) {
                    is VaultKeyLookupResult.Found -> try {
                        readBack.key.contentEquals(existingFallback)
                    } finally {
                        readBack.key.fill(0)
                    }
                    else -> false
                }
                if (verified) {
                    securelyDeleteFallbackKeyFile(fallbackKeyFile)
                }
            }
        }

        override fun readExistingKey(): ByteArray? = when (val lookup = lookupKey()) {
            is VaultKeyLookupResult.Found -> lookup.key
            is VaultKeyLookupResult.Failure -> throw IllegalStateException(lookup.reason, lookup.cause)
            is VaultKeyLookupResult.ToolUnavailable -> fallback.readExistingKey()
            is VaultKeyLookupResult.NotFound -> {
                val existingFallback = fallback.readExistingKey() ?: return null
                // Migrate per-file fallback .key into Secret Service and wipe plaintext .key once verified.
                migrateFallbackKeyIfPossible(existingFallback)
                existingFallback
            }
        }

        override fun createKeyOnFirstUse(): ByteArray = when (val lookup = lookupKey()) {
            is VaultKeyLookupResult.Found -> lookup.key
            is VaultKeyLookupResult.Failure -> throw IllegalStateException(lookup.reason, lookup.cause)
            is VaultKeyLookupResult.ToolUnavailable -> fallback.createKeyOnFirstUse()
            is VaultKeyLookupResult.NotFound -> {
                fallback.readExistingKey()?.let { existingFallback ->
                    migrateFallbackKeyIfPossible(existingFallback)
                    return existingFallback
                }
                val key = PlatformCrypto.randomBytes(32)
                val b64 = Base64.getEncoder().encodeToString(key)
                val storeRes = storeInSecretTool(b64)
                if (storeRes.exitCode == 0) {
                    key
                } else if (!storeRes.timedOut && isSecretServiceUnavailable(storeRes)) {
                    key.fill(0)
                    fallback.createKeyOnFirstUse()
                } else {
                    key.fill(0)
                    val detail = storeRes.stderr.trim().ifBlank {
                        if (storeRes.timedOut) "timed out" else "exitCode=${storeRes.exitCode}"
                    }
                    throw IllegalStateException("Failed to store vault key in Linux Secret Service ($detail)")
                }
            }
        }

        override fun getOrCreateKey(): ByteArray = readExistingKey() ?: createKeyOnFirstUse()
    }

    private object ProcessVaultCommandRunner : VaultCommandRunner {
        private const val COMMAND_TIMEOUT_SECONDS = 15L
        private const val MAX_CAPTURED_BYTES = 64 * 1024

        private fun readBounded(stream: java.io.InputStream): String {
            val out = java.io.ByteArrayOutputStream()
            val buf = ByteArray(1024)
            var remaining = MAX_CAPTURED_BYTES
            while (true) {
                val n = stream.read(buf)
                if (n < 0) break
                if (remaining > 0) {
                    val toCopy = minOf(n, remaining)
                    out.write(buf, 0, toCopy)
                    remaining -= toCopy
                }
            }
            return out.toString(Charsets.UTF_8.name()).trim()
        }

        override fun run(cmd: List<String>, stdinText: String?): VaultCommandResult {
            val proc = try {
                ProcessBuilder(cmd).redirectErrorStream(false).start()
            } catch (e: Throwable) {
                return VaultCommandResult(
                    exitCode = null,
                    stdout = "",
                    stderr = "",
                    timedOut = false,
                    spawnError = e,
                )
            }
            var stdout = ""
            var stderr = ""
            val outReader = Thread {
                stdout = runCatching { readBounded(proc.inputStream) }.getOrDefault("")
            }.apply { isDaemon = true; name = "dialbird-vault-stdout" }
            val errReader = Thread {
                stderr = runCatching { readBounded(proc.errorStream) }.getOrDefault("")
            }.apply { isDaemon = true; name = "dialbird-vault-stderr" }
            try {
                // Drain stdout and stderr concurrently before waitFor() so full OS pipes can never deadlock.
                outReader.start()
                errReader.start()
                if (stdinText != null) {
                    proc.outputStream.bufferedWriter(Charsets.UTF_8).use { it.write(stdinText) }
                } else {
                    runCatching { proc.outputStream.close() }
                }
                if (!proc.waitFor(COMMAND_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                    proc.destroyForcibly()
                    runCatching { outReader.join(500) }
                    runCatching { errReader.join(500) }
                    return VaultCommandResult(exitCode = null, stdout = "", stderr = "", timedOut = true)
                }
                runCatching { outReader.join(2_000) }
                runCatching { errReader.join(2_000) }
                return VaultCommandResult(exitCode = proc.exitValue(), stdout = stdout, stderr = stderr)
            } finally {
                if (proc.isAlive) proc.destroyForcibly()
                runCatching { proc.inputStream.close() }
                runCatching { proc.errorStream.close() }
            }
        }
    }

    companion object {
        private val DPAPI_ENTROPY = "Dialbird.Windows.CredentialVault.DPAPI.v1".toByteArray(Charsets.UTF_8)
        private const val DPAPI_DESCRIPTION = "Dialbird Windows Credential Vault"
        private const val KEYCHAIN_SERVICE = "com.dialbird.desktop.vault"
        private val LINUX_SECRET_SERVICE_UNAVAILABLE_RE = Regex(
            """org\.freedesktop\.secrets|ServiceUnknown|Cannot autolaunch D-Bus|Could not connect|NoReply|No such interface""",
            RegexOption.IGNORE_CASE,
        )
        private const val KEYCHAIN_ACCOUNT = "dialbird"
        private const val MACOS_SECURITY_BIN = "/usr/bin/security"
        private val LINUX_SECRET_TOOL_CANDIDATES = listOf(
            "/usr/bin/secret-tool",
            "/usr/local/bin/secret-tool",
            "/bin/secret-tool",
        )
        private const val MACOS_ERR_SEC_ITEM_NOT_FOUND = 44
        private const val MACOS_ERR_SEC_DUPLICATE_ITEM = 45

        internal fun resolveTrustedLinuxSecretToolPath(): String =
            LINUX_SECRET_TOOL_CANDIDATES.firstOrNull { path ->
                val f = File(path)
                f.isFile && f.canExecute()
            } ?: LINUX_SECRET_TOOL_CANDIDATES.first()

        internal fun securelyDeleteFallbackKeyFile(file: File) {
            runCatching {
                if (!file.isFile) return
                val len = file.length().coerceIn(0L, 4096L).toInt()
                if (len > 0) {
                    java.nio.channels.FileChannel.open(
                        file.toPath(),
                        java.nio.file.StandardOpenOption.WRITE,
                    ).use { ch ->
                        ch.write(java.nio.ByteBuffer.wrap(ByteArray(len)))
                        ch.force(true)
                    }
                }
                Files.deleteIfExists(file.toPath())
            }
        }

        fun withLocalKeyFile(paths: DesktopPlatformPaths): DesktopCredentialStore =
            DesktopCredentialStore(paths.secretsFile, paths.os, Local0600KeyFileProvider(fallbackKey(paths.secretsFile)))

        internal fun fallbackKey(file: File): File = File(file.parentFile, ".${file.name}.key")

        internal fun isCustomVault(file: File, os: DesktopOs): Boolean =
            file.canonicalFile.parentFile != DesktopPlatformPaths.detect(osOverride = os, useDataDirOverrides = false).rootDir.canonicalFile

        internal fun legacyKeyProvider(file: File, os: DesktopOs): AesVaultKeyProvider =
            createOsVaultKeyProvider(os, fallbackKey(file), vaultAccount = legacyAccount(file))

        internal fun accountForVaultFile(vaultFile: File, os: DesktopOs = detectDesktopOs()): String {
            val base = legacyAccount(vaultFile)
            if (!isCustomVault(vaultFile, os)) return base
            val digest = java.security.MessageDigest.getInstance("SHA-256")
                .digest(vaultFile.canonicalPath.toByteArray(Charsets.UTF_8))
            return base + ":" + digest.take(12).joinToString("") { "%02x".format(it) }
        }

        private fun legacyAccount(vaultFile: File): String {
            val raw = vaultFile.name.trim().ifBlank { "default" }
            val sanitized = raw.replace(Regex("[^A-Za-z0-9._-]"), "_")
            return "$KEYCHAIN_ACCOUNT:$sanitized"
        }

        internal fun accountFromFallbackKeyFile(fallbackKeyFile: File): String {
            val inferredName = fallbackKeyFile.name
                .removePrefix(".")
                .removeSuffix(".key")
                .ifBlank { "default" }
            return accountForVaultFile(File(fallbackKeyFile.parentFile, inferredName))
        }

        private fun escapeSecurityArg(value: String): String =
            value.replace("\\", "\\\\").replace("\"", "\\\"")

        internal fun createOsVaultKeyProvider(
            os: DesktopOs,
            fallbackKeyFile: File,
            commandRunner: VaultCommandRunner = ProcessVaultCommandRunner,
            vaultAccount: String = accountFromFallbackKeyFile(fallbackKeyFile),
        ): AesVaultKeyProvider {
            // Restrict the local test provider to temporary vaults in an isolated Gradle worker.
            val testRoot = System.getProperty("dialbird.test.vaultRoot")
            if (!testRoot.isNullOrEmpty() && System.getProperty("org.gradle.test.worker") != null &&
                testRoot == System.getProperty("java.io.tmpdir") &&
                File(testRoot).name == "agent-vault-tests" &&
                fallbackKeyFile.canonicalFile.toPath().startsWith(File(testRoot).canonicalFile.toPath())
            ) return Local0600KeyFileProvider(fallbackKeyFile)
            return when (os) {
                DesktopOs.MACOS -> MacOsKeychainKeyProvider(fallbackKeyFile, commandRunner, vaultAccount)
                DesktopOs.LINUX -> LinuxSecretToolKeyProvider(fallbackKeyFile, commandRunner, vaultAccount)
                DesktopOs.WINDOWS -> Local0600KeyFileProvider(fallbackKeyFile)
            }
        }

        internal fun readOrFailClosedForExistingVault(
            vaultFile: File,
            keyProvider: AesVaultKeyProvider,
        ): ByteArray = keyProvider.readExistingKey()
            ?: throw IllegalStateException("Vault encryption key not found for existing encrypted vault: $vaultFile")

        internal fun resolveKeyForVaultWrite(
            vaultFile: File,
            keyProvider: AesVaultKeyProvider,
        ): ByteArray = keyProvider.readExistingKey() ?: run {
            if (vaultFile.exists()) {
                throw IllegalStateException("Refusing to create new vault key while encrypted vault already exists: $vaultFile")
            }
            keyProvider.createKeyOnFirstUse()
        }

        private fun decodeBase64Key(raw: String): ByteArray? =
            runCatching { Base64.getDecoder().decode(raw.trim()) }.getOrNull()?.takeIf { it.size == 32 }

        internal fun applyPosixOwnerOnlyPermissions(file: File) {
            runCatching {
                val path = file.toPath()
                Files.setPosixFilePermissions(path, PosixFilePermissions.fromString("rw-------"))
            }
        }
    }
}
