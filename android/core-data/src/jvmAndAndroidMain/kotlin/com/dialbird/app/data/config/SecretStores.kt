package com.dialbird.app.data.config

class InMemorySecretStore : SourceSecretProvider {
    private val map = LinkedHashMap<String, SourceSecrets>()
    private val extraEpgMap = LinkedHashMap<String, String>()

    @Synchronized
    override fun getSecrets(sourceId: String): SourceSecrets = map[sourceId] ?: SourceSecrets()

    @Synchronized
    override fun setSecrets(sourceId: String, secrets: SourceSecrets) {
        map[sourceId] = secrets
    }

    @Synchronized
    override fun deleteSecrets(sourceId: String) {
        map.remove(sourceId)
    }

    @Synchronized
    override fun allSecrets(): Map<String, SourceSecrets> = LinkedHashMap(map)

    @Synchronized
    override fun getExtraEpgUrl(id: String): String = extraEpgMap[id].orEmpty()

    @Synchronized
    override fun setExtraEpgUrl(id: String, url: String) {
        val clean = url.trim()
        if (clean.isEmpty()) extraEpgMap.remove(id) else extraEpgMap[id] = clean
    }

    @Synchronized
    override fun setExtraEpgUrlsBatch(updates: Map<String, String>) {
        for ((id, url) in updates) setExtraEpgUrl(id, url)
    }

    @Synchronized
    override fun deleteExtraEpgUrl(id: String) {
        extraEpgMap.remove(id)
    }

    @Synchronized
    override fun allExtraEpgUrls(): Map<String, String> = LinkedHashMap(extraEpgMap)
}
