package com.dialbird.app.data.config

import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

class InMemorySecretStore : SourceSecretProvider, SmbDvrSecretStore, JellyfinSecretStore, PlexSecretStore, TmdbSecretStore, UserSyncSecretStore,
    CustomSeedRecoveryStore {
    private val lock = SynchronizedObject()
    private val map = LinkedHashMap<String, SourceSecrets>()
    private val pending = LinkedHashSet<String>()
    private val extraEpgMap = LinkedHashMap<String, String>()
    private var smbConfig: SmbDvrConfig = SmbDvrConfig()
    private var jellyfinConfig: JellyfinConfig = JellyfinConfig()
    private var plexConfig: PlexConfig = PlexConfig()
    private var tmdbConfig: TmdbConfig = TmdbConfig()
    private var userSyncConfig: UserSyncConfig = UserSyncConfig()
    private var seedRecovery: String? = null

    override fun readSeedRecovery(): String? = synchronized(lock) { seedRecovery }
    override fun writeSeedRecovery(value: String?) = synchronized(lock) { seedRecovery = value }

    override fun getSecrets(sourceId: String): SourceSecrets = synchronized(lock) {
        map[sourceId] ?: SourceSecrets()
    }

    override fun setSecrets(sourceId: String, secrets: SourceSecrets) {
        synchronized(lock) {
            val key = secrets.streamStorageKey.ifBlank { map[sourceId]?.streamStorageKey.orEmpty() }
            map[sourceId] = secrets.copy(streamStorageKey = key)
        }
    }

    override fun deleteSecrets(sourceId: String) {
        synchronized(lock) {
            map.remove(sourceId)
            pending.remove(sourceId)
        }
    }

    override fun markPendingDeletion(id: String) { synchronized(lock) { pending.add(id) } }
    override fun clearPendingDeletion(id: String) { synchronized(lock) { pending.remove(id) } }
    override fun pendingDeletions(): Set<String> = synchronized(lock) { pending.toSet() }

    private val json = Json { ignoreUnknownKeys = true }

    override fun rawSecretSnapshot(sourceIds: Collection<String>): Map<String, String?> = synchronized(lock) {
        val out = LinkedHashMap<String, String?>(sourceIds.size)
        for (id in sourceIds) {
            out[id] = map[id]?.let { json.encodeToString(it) }
        }
        out
    }

    override fun restoreRawSecretSnapshot(snapshot: Map<String, String?>) {
        if (snapshot.isEmpty()) return
        synchronized(lock) {
            for ((id, raw) in snapshot) {
                if (raw == null) {
                    map.remove(id)
                } else {
                    val decoded = runCatching { json.decodeFromString<SourceSecrets>(raw) }.getOrNull()
                    if (decoded != null) map[id] = decoded else map.remove(id)
                }
            }
        }
    }

    override fun allSecrets(): Map<String, SourceSecrets> = synchronized(lock) { LinkedHashMap(map) }

    override fun getExtraEpgUrl(id: String): String = synchronized(lock) { extraEpgMap[id].orEmpty() }

    override fun setExtraEpgUrl(id: String, url: String) {
        synchronized(lock) {
            val clean = url.trim()
            if (clean.isEmpty()) extraEpgMap.remove(id) else extraEpgMap[id] = clean
        }
    }

    override fun setExtraEpgUrlsBatch(updates: Map<String, String>) {
        synchronized(lock) {
            for ((id, url) in updates) setExtraEpgUrl(id, url)
        }
    }

    override fun deleteExtraEpgUrl(id: String) {
        synchronized(lock) { extraEpgMap.remove(id) }
    }

    override fun allExtraEpgUrls(): Map<String, String> = synchronized(lock) { LinkedHashMap(extraEpgMap) }

    override fun getSmbDvrConfig(): SmbDvrConfig = synchronized(lock) { smbConfig }
    override fun setSmbDvrConfig(config: SmbDvrConfig) { synchronized(lock) { smbConfig = config } }
    override fun clearSmbDvrConfig() { synchronized(lock) { smbConfig = SmbDvrConfig() } }

    override fun getJellyfinConfig(): JellyfinConfig = synchronized(lock) { jellyfinConfig }
    override fun setJellyfinConfig(config: JellyfinConfig) { synchronized(lock) { jellyfinConfig = config } }
    override fun clearJellyfinConfig() { synchronized(lock) { jellyfinConfig = JellyfinConfig() } }

    override fun getPlexConfig(): PlexConfig = synchronized(lock) { plexConfig }
    override fun setPlexConfig(config: PlexConfig) { synchronized(lock) { plexConfig = config } }
    override fun clearPlexConfig() { synchronized(lock) { plexConfig = PlexConfig() } }

    override fun getTmdbConfig(): TmdbConfig = synchronized(lock) { tmdbConfig }
    override fun setTmdbConfig(config: TmdbConfig) { synchronized(lock) { tmdbConfig = config } }
    override fun clearTmdbConfig() { synchronized(lock) { tmdbConfig = TmdbConfig() } }

    @kotlin.concurrent.Volatile private var backupExtensions: String? = null
    override fun readBackupExtensions(): String? = backupExtensions
    override fun writeBackupExtensions(value: String?) { backupExtensions = value }
    override fun getUserSyncConfig(): UserSyncConfig = synchronized(lock) { userSyncConfig }
    override fun setUserSyncConfig(config: UserSyncConfig) { synchronized(lock) { userSyncConfig = config } }
    override fun clearUserSyncConfig() { synchronized(lock) { userSyncConfig = UserSyncConfig() } }
}
