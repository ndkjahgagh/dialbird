package com.dialbird.app.data.config

import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * Canonical JSON payload persisted by document-vault secret stores (Desktop DPAPI/AES-GCM vault
 * and [InMemorySecretStore]). Field names and defaults are wire-compatible with `v1` desktop vaults.
 */
@Serializable
data class SecretVaultPayload(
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

/**
 * Storage key naming schema for key-value secret backends (Android `EncryptedSharedPreferences`,
 * Apple Keychain). Preserves each platform's exact persisted key names for 100% backward compatibility.
 */
data class SecretKeySchema(
    val sourcePrefix: String,
    val extraEpgPrefix: String,
    val pendingDeletePrefix: String,
    val smbDvrKey: String,
    val jellyfinKey: String,
    val plexKey: String,
    val tmdbKey: String,
    val userSyncKey: String,
    val backupExtensionsKey: String = "backup_extensions_v9",
) {
    fun sourceKey(sourceId: String): String = "$sourcePrefix$sourceId"
    fun extraEpgKey(id: String): String = "$extraEpgPrefix$id"
    fun pendingDeleteKey(id: String): String = "$pendingDeletePrefix$id"

    companion object {
        val ANDROID = SecretKeySchema(
            sourcePrefix = "src_",
            extraEpgPrefix = "xepg_url_",
            pendingDeletePrefix = "pending_delete_",
            smbDvrKey = "smb_dvr_config",
            jellyfinKey = "jellyfin_config",
            plexKey = "plex_config",
            tmdbKey = "tmdb_config",
            userSyncKey = "user_sync_config",
            backupExtensionsKey = "backup_extensions_v9",
        )

        val APPLE = SecretKeySchema(
            sourcePrefix = "src:",
            extraEpgPrefix = "xepg:",
            pendingDeletePrefix = "pdel:",
            smbDvrKey = "smb_config",
            jellyfinKey = "jellyfin_config",
            plexKey = "plex_config",
            tmdbKey = "tmdb_config",
            userSyncKey = "user_sync_config",
            backupExtensionsKey = "backup_extensions_v9",
        )
    }
}

/** Result of a checked raw credential read distinguishing missing (`value == null, failed == false`) from I/O error. */
data class RawSecretRead(
    val value: String?,
    val failed: Boolean = false,
)

/**
 * KMP-safe in-memory cache shared by [KeyValueSecretStore] instances (e.g. Android's process-wide
 * [CredentialStore] cache). Cleared atomically on vault recovery.
 */
class SecretStoreCache {
    private val lock = SynchronizedObject()
    private val sourceSecrets = LinkedHashMap<String, SourceSecrets>()
    private val extraEpgUrls = LinkedHashMap<String, String>()
    private val typedConfigs = HashMap<String, Any?>()
    private val typedLoaded = HashSet<String>()

    @kotlin.concurrent.Volatile
    var allSecretsHydrated: Boolean = false
        private set

    fun getSourceSecret(sourceId: String): SourceSecrets? = synchronized(lock) { sourceSecrets[sourceId] }

    fun putSourceSecret(sourceId: String, secrets: SourceSecrets) = synchronized(lock) {
        sourceSecrets[sourceId] = secrets
    }

    fun putSourceSecrets(updates: Map<String, SourceSecrets>) = synchronized(lock) {
        sourceSecrets.putAll(updates)
    }

    fun removeSourceSecret(sourceId: String) = synchronized(lock) {
        sourceSecrets.remove(sourceId)
    }

    fun snapshotSourceSecrets(): Map<String, SourceSecrets> = synchronized(lock) {
        LinkedHashMap(sourceSecrets)
    }

    fun getExtraEpgUrl(id: String): String? = synchronized(lock) { extraEpgUrls[id] }

    fun putExtraEpgUrl(id: String, url: String) = synchronized(lock) {
        extraEpgUrls[id] = url
    }

    fun removeExtraEpgUrl(id: String) = synchronized(lock) {
        extraEpgUrls.remove(id)
    }

    fun snapshotExtraEpgUrls(): Map<String, String> = synchronized(lock) {
        LinkedHashMap(extraEpgUrls)
    }

    fun hydrateAll(secrets: Map<String, SourceSecrets>, extraEpgs: Map<String, String>) = synchronized(lock) {
        sourceSecrets.clear()
        sourceSecrets.putAll(secrets)
        extraEpgUrls.clear()
        extraEpgUrls.putAll(extraEpgs)
        allSecretsHydrated = true
    }

    fun isTypedLoaded(key: String): Boolean = synchronized(lock) { key in typedLoaded }

    @Suppress("UNCHECKED_CAST")
    fun <T> getTypedOrNull(key: String): T? = synchronized(lock) { typedConfigs[key] as? T }

    fun <T> setTyped(key: String, value: T?) = synchronized(lock) {
        typedConfigs[key] = value
        typedLoaded.add(key)
    }

    fun clearAll() = synchronized(lock) {
        allSecretsHydrated = false
        sourceSecrets.clear()
        extraEpgUrls.clear()
        typedConfigs.clear()
        typedLoaded.clear()
    }
}

/**
 * Shared KMP `commonMain` base implementing Dialbird's 6 secret-store interfaces with canonical
 * JSON serialization, `streamStorageKey` preservation, key normalization, and snapshot/restore helpers.
 */
abstract class BaseSecretStore :
    SourceSecretProvider,
    SmbDvrSecretStore,
    JellyfinSecretStore,
    PlexSecretStore,
    TmdbSecretStore,
    UserSyncSecretStore {

    protected val json: Json = SHARED_JSON

    protected fun mergeSourceSecrets(existing: SourceSecrets?, update: SourceSecrets): SourceSecrets {
        val oldKey = existing?.streamStorageKey.orEmpty()
        val effectiveKey = update.streamStorageKey.takeIf { it.isNotBlank() } ?: oldKey
        return if (effectiveKey == update.streamStorageKey) update else update.copy(streamStorageKey = effectiveKey)
    }

    protected fun encodeSourceSecrets(secrets: SourceSecrets): String =
        json.encodeToString(SourceSecrets.serializer(), secrets)

    protected fun decodeSourceSecretsOrNull(raw: String): SourceSecrets? =
        runCatching { json.decodeFromString(SourceSecrets.serializer(), raw) }.getOrNull()

    protected fun decodeSourceSecretsStrict(raw: String): SourceSecrets =
        json.decodeFromString(SourceSecrets.serializer(), raw)

    protected fun <T> encodeConfig(serializer: KSerializer<T>, config: T): String =
        json.encodeToString(serializer, config)

    protected fun <T> decodeConfigOrNull(serializer: KSerializer<T>, raw: String): T? =
        runCatching { json.decodeFromString(serializer, raw) }.getOrNull()

    protected fun encodeVaultPayload(payload: SecretVaultPayload): String =
        json.encodeToString(SecretVaultPayload.serializer(), payload)

    protected fun decodeVaultPayload(raw: String): SecretVaultPayload =
        json.decodeFromString(SecretVaultPayload.serializer(), raw)

    override fun setSecrets(sourceId: String, secrets: SourceSecrets) {
        setSecretsBatch(mapOf(sourceId to secrets))
    }

    override fun setExtraEpgUrl(id: String, url: String) {
        setExtraEpgUrlsBatch(mapOf(id to url))
    }

    abstract override fun getSmbDvrConfig(): SmbDvrConfig
    abstract override fun getJellyfinConfig(): JellyfinConfig
    abstract override fun getPlexConfig(): PlexConfig
    abstract override fun getTmdbConfig(): TmdbConfig
    abstract override fun getUserSyncConfig(): UserSyncConfig

    companion object {
        val SHARED_JSON: Json = Json {
            ignoreUnknownKeys = true
            encodeDefaults = true
        }
    }
}

/**
 * Shared `commonMain` secret store for whole-document encrypted vaults (`DesktopCredentialStore`
 * and `InMemorySecretStore`). Subclasses only supply locked [readPayload] and [mutatePayload].
 */
abstract class DocumentSecretStore(
    private val trimExtraEpgUrls: Boolean = true,
    private val strictRestoreSnapshot: Boolean = false,
) : BaseSecretStore() {

    protected abstract fun <T> readPayload(block: (SecretVaultPayload) -> T): T
    protected abstract fun mutatePayload(transform: (SecretVaultPayload) -> SecretVaultPayload)

    override fun getSecrets(sourceId: String): SourceSecrets = readPayload { vault ->
        vault.sourceSecrets[sourceId] ?: SourceSecrets()
    }

    override fun setSecretsBatch(updates: Map<String, SourceSecrets>) {
        if (updates.isEmpty()) return
        mutatePayload { vault ->
            val next = LinkedHashMap(vault.sourceSecrets)
            updates.forEach { (id, update) ->
                next[id] = mergeSourceSecrets(next[id], update)
            }
            vault.copy(sourceSecrets = next)
        }
    }

    override fun rawSecretSnapshot(sourceIds: Collection<String>): Map<String, String?> = readPayload { vault ->
        val out = LinkedHashMap<String, String?>(sourceIds.size)
        for (id in sourceIds) {
            out[id] = vault.sourceSecrets[id]?.let(::encodeSourceSecrets)
        }
        out
    }

    override fun restoreRawSecretSnapshot(snapshot: Map<String, String?>) {
        if (snapshot.isEmpty()) return
        mutatePayload { vault ->
            val next = LinkedHashMap(vault.sourceSecrets)
            snapshot.forEach { (id, raw) ->
                if (raw == null) {
                    next.remove(id)
                } else if (strictRestoreSnapshot) {
                    next[id] = decodeSourceSecretsStrict(raw)
                } else {
                    val decoded = decodeSourceSecretsOrNull(raw)
                    if (decoded != null) next[id] = decoded else next.remove(id)
                }
            }
            vault.copy(sourceSecrets = next)
        }
    }

    override fun deleteSecrets(sourceId: String) {
        mutatePayload { vault ->
            vault.copy(
                sourceSecrets = vault.sourceSecrets - sourceId,
                pendingDeletions = vault.pendingDeletions - sourceId,
            )
        }
    }

    override fun allSecrets(): Map<String, SourceSecrets> = readPayload { vault ->
        LinkedHashMap(vault.sourceSecrets)
    }

    override fun getExtraEpgUrl(id: String): String = readPayload { vault ->
        vault.extraEpgUrls[id] ?: ""
    }

    override fun setExtraEpgUrlsBatch(updates: Map<String, String>) {
        if (updates.isEmpty()) return
        mutatePayload { vault ->
            val next = LinkedHashMap(vault.extraEpgUrls)
            updates.forEach { (id, rawUrl) ->
                val value = if (trimExtraEpgUrls) rawUrl.trim() else rawUrl
                if (value.isBlank()) next.remove(id) else next[id] = value
            }
            vault.copy(extraEpgUrls = next)
        }
    }

    override fun deleteExtraEpgUrl(id: String) {
        mutatePayload { vault ->
            vault.copy(extraEpgUrls = vault.extraEpgUrls - id)
        }
    }

    override fun allExtraEpgUrls(): Map<String, String> = readPayload { vault ->
        LinkedHashMap(vault.extraEpgUrls)
    }

    override fun getSmbDvrConfig(): SmbDvrConfig = readPayload { it.smbDvrConfig ?: SmbDvrConfig() }
    override fun setSmbDvrConfig(config: SmbDvrConfig) = mutatePayload { it.copy(smbDvrConfig = config) }
    override fun clearSmbDvrConfig() = mutatePayload { it.copy(smbDvrConfig = null) }

    override fun getJellyfinConfig(): JellyfinConfig = readPayload { it.jellyfinConfig ?: JellyfinConfig() }
    override fun setJellyfinConfig(config: JellyfinConfig) = mutatePayload { it.copy(jellyfinConfig = config) }
    override fun clearJellyfinConfig() = mutatePayload { it.copy(jellyfinConfig = null) }

    override fun getPlexConfig(): PlexConfig = readPayload { it.plexConfig ?: PlexConfig() }
    override fun setPlexConfig(config: PlexConfig) = mutatePayload { it.copy(plexConfig = config) }
    override fun clearPlexConfig() = mutatePayload { it.copy(plexConfig = null) }

    override fun getTmdbConfig(): TmdbConfig = readPayload { it.tmdbConfig ?: TmdbConfig() }
    override fun setTmdbConfig(config: TmdbConfig) = mutatePayload { it.copy(tmdbConfig = config) }
    override fun clearTmdbConfig() = mutatePayload { it.copy(tmdbConfig = null) }

    override fun readBackupExtensions(): String? = readPayload { it.backupExtensions }
    override fun writeBackupExtensions(value: String?) = mutatePayload { it.copy(backupExtensions = value) }

    override fun getUserSyncConfig(): UserSyncConfig = readPayload { it.userSyncConfig ?: UserSyncConfig() }
    override fun setUserSyncConfig(config: UserSyncConfig) = mutatePayload { it.copy(userSyncConfig = config) }
    override fun clearUserSyncConfig() = mutatePayload { it.copy(userSyncConfig = null) }

    override fun markPendingDeletion(id: String) {
        mutatePayload { vault ->
            val next = (vault.pendingDeletions + id).distinct()
            vault.copy(pendingDeletions = next)
        }
    }

    override fun pendingDeletions(): Set<String> = readPayload { it.pendingDeletions.toSet() }

    override fun clearPendingDeletion(id: String) {
        mutatePayload { vault ->
            vault.copy(pendingDeletions = vault.pendingDeletions.filterNot { it == id })
        }
    }
}

/**
 * Shared `commonMain` secret store for per-key encrypted key-value backends (Android
 * `EncryptedSharedPreferences` and Apple Keychain). Subclasses implement only thin raw storage
 * and locking hooks while inheriting JSON encoding/decoding, caching, batch updates, and snapshot logic.
 */
abstract class KeyValueSecretStore(
    protected val schema: SecretKeySchema,
    protected val cache: SecretStoreCache? = null,
    private val trimExtraEpgUrls: Boolean = true,
    private val failOnCheckedReadError: Boolean = false,
) : BaseSecretStore() {

    protected abstract fun <T> withStorageLock(block: () -> T): T
    protected open fun beforeRead() {}
    protected open fun ensureStorageReady() {}

    protected abstract fun readRawLocked(key: String): String?
    protected open fun readRawCheckedLocked(key: String): RawSecretRead =
        RawSecretRead(readRawLocked(key), failed = false)

    protected open fun containsRawKeyLocked(key: String): Boolean = readRawLocked(key) != null
    protected abstract fun writeRawLocked(key: String, value: String?, errorLabel: String)

    protected open fun writeBatchRawLocked(updates: Map<String, String?>, errorLabel: String) {
        for ((k, v) in updates) {
            writeRawLocked(k, v, errorLabel)
        }
    }

    protected abstract fun allKeysLocked(): Set<String>

    protected open fun allStringEntriesLocked(): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        for (k in allKeysLocked()) {
            val v = readRawLocked(k) ?: continue
            out[k] = v
        }
        return out
    }

    protected open fun markPendingDeletionRawLocked(key: String) {
        writeRawLocked(key, "1", "stage source removal")
    }

    protected open fun removeSourceAndPendingRawLocked(sourceKey: String, pendingKey: String) {
        writeBatchRawLocked(mapOf(sourceKey to null, pendingKey to null), "remove source credentials")
    }

    private fun ensureAllHydratedLocked() {
        val c = cache ?: return
        if (c.allSecretsHydrated) return
        val tempSecrets = LinkedHashMap<String, SourceSecrets>()
        val tempExtras = LinkedHashMap<String, String>()
        for ((k, v) in allStringEntriesLocked()) {
            when {
                k.startsWith(schema.sourcePrefix) -> {
                    decodeSourceSecretsOrNull(v)?.let { tempSecrets[k.removePrefix(schema.sourcePrefix)] = it }
                }
                k.startsWith(schema.extraEpgPrefix) -> {
                    val clean = if (trimExtraEpgUrls) v.trim() else v
                    if (clean.isNotEmpty()) tempExtras[k.removePrefix(schema.extraEpgPrefix)] = clean
                }
            }
        }
        c.hydrateAll(tempSecrets, tempExtras)
    }

    override fun getSecrets(sourceId: String): SourceSecrets {
        beforeRead()
        cache?.let { c ->
            c.getSourceSecret(sourceId)?.let { return it }
            if (c.allSecretsHydrated) return SourceSecrets()
        }
        ensureStorageReady()
        return withStorageLock {
            beforeRead()
            cache?.let { c ->
                c.getSourceSecret(sourceId)?.let { return@withStorageLock it }
                if (c.allSecretsHydrated) return@withStorageLock SourceSecrets()
            }
            val raw = readRawLocked(schema.sourceKey(sourceId)) ?: return@withStorageLock SourceSecrets()
            decodeSourceSecretsOrNull(raw)?.also { cache?.putSourceSecret(sourceId, it) } ?: SourceSecrets()
        }
    }

    override fun setSecretsBatch(updates: Map<String, SourceSecrets>) {
        if (updates.isEmpty()) return
        ensureStorageReady()
        withStorageLock {
            val merged = LinkedHashMap<String, SourceSecrets>(updates.size)
            val encoded = LinkedHashMap<String, String?>(updates.size)
            for ((id, update) in updates) {
                val existing = if (update.streamStorageKey.isBlank()) {
                    cache?.getSourceSecret(id)
                        ?: readRawLocked(schema.sourceKey(id))?.let(::decodeSourceSecretsOrNull)
                } else {
                    null
                }
                val item = mergeSourceSecrets(existing, update)
                merged[id] = item
                encoded[schema.sourceKey(id)] = encodeSourceSecrets(item)
            }
            writeBatchRawLocked(encoded, "save source credentials")
            cache?.putSourceSecrets(merged)
        }
    }

    override fun markPendingDeletion(id: String) {
        ensureStorageReady()
        withStorageLock {
            markPendingDeletionRawLocked(schema.pendingDeleteKey(id))
        }
    }

    override fun pendingDeletions(): Set<String> {
        ensureStorageReady()
        return withStorageLock {
            allKeysLocked()
                .filter { it.startsWith(schema.pendingDeletePrefix) }
                .mapTo(LinkedHashSet()) { it.removePrefix(schema.pendingDeletePrefix) }
        }
    }

    override fun clearPendingDeletion(id: String) {
        ensureStorageReady()
        withStorageLock {
            writeRawLocked(schema.pendingDeleteKey(id), null, "finish source removal")
        }
    }

    override fun deleteSecrets(sourceId: String) {
        ensureStorageReady()
        withStorageLock {
            removeSourceAndPendingRawLocked(schema.sourceKey(sourceId), schema.pendingDeleteKey(sourceId))
            cache?.removeSourceSecret(sourceId)
        }
    }

    override fun rawSecretSnapshot(sourceIds: Collection<String>): Map<String, String?> {
        ensureStorageReady()
        return withStorageLock {
            val out = LinkedHashMap<String, String?>(sourceIds.size)
            for (id in sourceIds) {
                val k = schema.sourceKey(id)
                out[id] = if (failOnCheckedReadError) {
                    val res = readRawCheckedLocked(k)
                    check(!res.failed) { "Credential read failed for source credentials" }
                    res.value
                } else {
                    if (containsRawKeyLocked(k)) readRawLocked(k) else null
                }
            }
            out
        }
    }

    override fun restoreRawSecretSnapshot(snapshot: Map<String, String?>) {
        if (snapshot.isEmpty()) return
        ensureStorageReady()
        withStorageLock {
            val rawUpdates = LinkedHashMap<String, String?>(snapshot.size)
            for ((id, raw) in snapshot) {
                rawUpdates[schema.sourceKey(id)] = raw
            }
            writeBatchRawLocked(rawUpdates, "restore credential snapshot")
            cache?.let { c ->
                for ((id, raw) in snapshot) {
                    if (raw == null) {
                        c.removeSourceSecret(id)
                    } else {
                        val decoded = decodeSourceSecretsOrNull(raw)
                        if (decoded != null) c.putSourceSecret(id, decoded) else c.removeSourceSecret(id)
                    }
                }
            }
        }
    }

    override fun allSecrets(): Map<String, SourceSecrets> {
        beforeRead()
        ensureStorageReady()
        return withStorageLock {
            beforeRead()
            val c = cache
            if (c != null) {
                ensureAllHydratedLocked()
                c.snapshotSourceSecrets()
            } else {
                val out = LinkedHashMap<String, SourceSecrets>()
                for (k in allKeysLocked()) {
                    if (!k.startsWith(schema.sourcePrefix)) continue
                    val raw = readRawLocked(k) ?: continue
                    decodeSourceSecretsOrNull(raw)?.let { out[k.removePrefix(schema.sourcePrefix)] = it }
                }
                out
            }
        }
    }

    override fun getExtraEpgUrl(id: String): String {
        beforeRead()
        cache?.let { c ->
            c.getExtraEpgUrl(id)?.let { return it }
            if (c.allSecretsHydrated) return ""
        }
        ensureStorageReady()
        return withStorageLock {
            beforeRead()
            cache?.let { c ->
                c.getExtraEpgUrl(id)?.let { return@withStorageLock it }
                if (c.allSecretsHydrated) return@withStorageLock ""
            }
            val raw = readRawLocked(schema.extraEpgKey(id))
                ?.let { if (trimExtraEpgUrls) it.trim() else it }
                .orEmpty()
            if (raw.isNotEmpty()) cache?.putExtraEpgUrl(id, raw)
            raw
        }
    }

    override fun setExtraEpgUrlsBatch(updates: Map<String, String>) {
        if (updates.isEmpty()) return
        ensureStorageReady()
        withStorageLock {
            val cleaned = LinkedHashMap<String, String>(updates.size)
            val rawUpdates = LinkedHashMap<String, String?>(updates.size)
            for ((id, rawUrl) in updates) {
                val clean = if (trimExtraEpgUrls) rawUrl.trim() else rawUrl
                cleaned[id] = clean
                rawUpdates[schema.extraEpgKey(id)] = clean.takeIf { it.isNotBlank() }
            }
            writeBatchRawLocked(rawUpdates, "save extra EPG credentials")
            cache?.let { c ->
                for ((id, clean) in cleaned) {
                    if (clean.isBlank()) c.removeExtraEpgUrl(id) else c.putExtraEpgUrl(id, clean)
                }
            }
        }
    }

    override fun deleteExtraEpgUrl(id: String) {
        ensureStorageReady()
        withStorageLock {
            writeRawLocked(schema.extraEpgKey(id), null, "remove extra EPG credentials")
            cache?.removeExtraEpgUrl(id)
        }
    }

    override fun allExtraEpgUrls(): Map<String, String> {
        beforeRead()
        ensureStorageReady()
        return withStorageLock {
            beforeRead()
            val c = cache
            if (c != null) {
                ensureAllHydratedLocked()
                c.snapshotExtraEpgUrls()
            } else {
                val out = LinkedHashMap<String, String>()
                for (k in allKeysLocked()) {
                    if (!k.startsWith(schema.extraEpgPrefix)) continue
                    val raw = readRawLocked(k) ?: continue
                    val clean = if (trimExtraEpgUrls) raw.trim() else raw
                    if (clean.isNotEmpty()) out[k.removePrefix(schema.extraEpgPrefix)] = clean
                }
                out
            }
        }
    }

    protected fun <T> readTypedConfig(
        key: String,
        serializer: KSerializer<T>,
        defaultValue: () -> T,
    ): T {
        beforeRead()
        cache?.let { c ->
            if (c.isTypedLoaded(key)) return c.getTypedOrNull<T>(key) ?: defaultValue()
        }
        ensureStorageReady()
        return withStorageLock {
            beforeRead()
            cache?.let { c ->
                if (c.isTypedLoaded(key)) return@withStorageLock c.getTypedOrNull<T>(key) ?: defaultValue()
            }
            val parsed = readRawLocked(key)?.let { decodeConfigOrNull(serializer, it) }
            cache?.setTyped(key, parsed)
            parsed ?: defaultValue()
        }
    }

    protected fun <T> writeTypedConfig(
        key: String,
        label: String,
        serializer: KSerializer<T>,
        config: T,
    ) {
        ensureStorageReady()
        withStorageLock {
            writeRawLocked(key, encodeConfig(serializer, config), "save $label")
            cache?.setTyped(key, config)
        }
    }

    protected fun clearTypedConfig(key: String, label: String) {
        ensureStorageReady()
        withStorageLock {
            writeRawLocked(key, null, "clear $label")
            cache?.setTyped<Any>(key, null)
        }
    }

    override fun getSmbDvrConfig(): SmbDvrConfig =
        readTypedConfig(schema.smbDvrKey, SmbDvrConfig.serializer()) { SmbDvrConfig() }

    override fun setSmbDvrConfig(config: SmbDvrConfig) =
        writeTypedConfig(schema.smbDvrKey, "SMB DVR configuration", SmbDvrConfig.serializer(), config)

    override fun clearSmbDvrConfig() =
        clearTypedConfig(schema.smbDvrKey, "SMB DVR configuration")

    override fun getJellyfinConfig(): JellyfinConfig =
        readTypedConfig(schema.jellyfinKey, JellyfinConfig.serializer()) { JellyfinConfig() }

    override fun setJellyfinConfig(config: JellyfinConfig) =
        writeTypedConfig(schema.jellyfinKey, "Jellyfin configuration", JellyfinConfig.serializer(), config)

    override fun clearJellyfinConfig() =
        clearTypedConfig(schema.jellyfinKey, "Jellyfin configuration")

    override fun getPlexConfig(): PlexConfig =
        readTypedConfig(schema.plexKey, PlexConfig.serializer()) { PlexConfig() }

    override fun setPlexConfig(config: PlexConfig) =
        writeTypedConfig(schema.plexKey, "Plex configuration", PlexConfig.serializer(), config)

    override fun clearPlexConfig() =
        clearTypedConfig(schema.plexKey, "Plex configuration")

    override fun getTmdbConfig(): TmdbConfig =
        readTypedConfig(schema.tmdbKey, TmdbConfig.serializer()) { TmdbConfig() }

    override fun setTmdbConfig(config: TmdbConfig) =
        writeTypedConfig(schema.tmdbKey, "TMDB configuration", TmdbConfig.serializer(), config)

    override fun clearTmdbConfig() =
        clearTypedConfig(schema.tmdbKey, "TMDB configuration")

    override fun readBackupExtensions(): String? {
        ensureStorageReady()
        return withStorageLock {
            if (failOnCheckedReadError) {
                val res = readRawCheckedLocked(schema.backupExtensionsKey)
                check(!res.failed) { "Credential read failed for backup extensions" }
                res.value
            } else {
                readRawLocked(schema.backupExtensionsKey)
            }
        }
    }

    override fun writeBackupExtensions(value: String?) {
        ensureStorageReady()
        withStorageLock {
            writeRawLocked(schema.backupExtensionsKey, value, "persist backup extensions")
        }
    }

    override fun getUserSyncConfig(): UserSyncConfig =
        readTypedConfig(schema.userSyncKey, UserSyncConfig.serializer()) { UserSyncConfig() }

    override fun setUserSyncConfig(config: UserSyncConfig) =
        writeTypedConfig(schema.userSyncKey, "user sync configuration", UserSyncConfig.serializer(), config)

    override fun clearUserSyncConfig() =
        clearTypedConfig(schema.userSyncKey, "user sync configuration")
}
