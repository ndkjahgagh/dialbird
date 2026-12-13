package com.dialbird.app.data

/** Access-ordered bounded LRU cache in pure Kotlin commonMain. */
internal class BoundedLruCache<K : Any, V : Any>(
    initialCapacity: Int,
    private val maxEntries: Int,
) {
    private val map = LinkedHashMap<K, V>(initialCapacity)

    val size: Int
        get() = map.size

    fun isEmpty(): Boolean = map.isEmpty()

    val keys: MutableSet<K>
        get() = map.keys

    fun keysSnapshot(): List<K> = map.keys.toList()

    fun entriesSnapshot(): List<Pair<K, V>> = map.entries.map { it.key to it.value }

    operator fun get(key: K): V? {
        val value = map.remove(key) ?: return null
        map[key] = value
        return value
    }

    inline fun getOrPut(key: K, defaultValue: () -> V): V {
        val existing = get(key)
        if (existing != null) return existing
        val created = defaultValue()
        set(key, created)
        return created
    }

    operator fun set(key: K, value: V) {
        map.remove(key)
        map[key] = value
        while (map.size > maxEntries) {
            val it = map.entries.iterator()
            if (!it.hasNext()) break
            it.next()
            it.remove()
        }
    }

    fun remove(key: K): V? = map.remove(key)

    fun clear() {
        map.clear()
    }
}
