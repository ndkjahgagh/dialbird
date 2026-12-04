package com.dialbird.app.data.config

import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized

class InMemorySecretStore : SourceSecretProvider {
    private val lock = SynchronizedObject()
    private val map = LinkedHashMap<String, SourceSecrets>()
    private val extraEpgMap = LinkedHashMap<String, String>()

    override fun getSecrets(sourceId: String): SourceSecrets = synchronized(lock) {
        map[sourceId] ?: SourceSecrets()
    }

    override fun setSecrets(sourceId: String, secrets: SourceSecrets) {
        synchronized(lock) { map[sourceId] = secrets }
    }

    override fun deleteSecrets(sourceId: String) {
        synchronized(lock) { map.remove(sourceId) }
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
}
