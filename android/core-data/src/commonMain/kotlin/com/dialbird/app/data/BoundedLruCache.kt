package com.dialbird.app.data

/** Access-ordered bounded LRU cache in pure Kotlin commonMain. */
internal class BoundedLruCache<K : Any, V : Any>(
    initialCapacity: Int,
    private val maxEntries: Int,
) {
    private val map = LinkedHashMap<K, V>(initialCapacity)

    val keys: MutableSet<K>
        get() = map.keys

    operator fun get(key: K): V? {
        val value = map.remove(key) ?: return null
        map[key] = value
        return value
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
