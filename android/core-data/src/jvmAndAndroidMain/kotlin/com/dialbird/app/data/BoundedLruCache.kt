package com.dialbird.app.data

/**
 * Access-ordered bounded LRU cache backed by [java.util.LinkedHashMap] composition
 * (avoiding anonymous Java map subclasses inside KMP intermediate source sets).
 */
internal class BoundedLruCache<K : Any, V : Any>(
    initialCapacity: Int,
    private val maxEntries: Int,
) {
    private val map = java.util.LinkedHashMap<K, V>(initialCapacity, 0.75f, true)

    val keys: MutableSet<K>
        get() = map.keys

    operator fun get(key: K): V? = map[key]

    operator fun set(key: K, value: V) {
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
