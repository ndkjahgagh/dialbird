package com.dialbird.app.data

import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.CoroutineDispatcher
import okio.FileSystem

internal expect val platformIoDispatcher: CoroutineDispatcher

internal expect fun platformFileSystem(): FileSystem

/** M23: Returns usable free space in bytes on the volume containing [path], or -1L if unavailable. */
internal expect fun platformUsableSpaceBytes(path: okio.Path): Long

/** M23: Minimum headroom to preserve on the target volume during offline VOD downloads. */
internal expect fun platformFreeSpaceReserveBytes(): Long

internal expect fun platformNormalizeNfkd(text: String): String

internal expect fun platformNormalizeNfc(text: String): String

internal expect fun platformCountryDisplayName(isoCode: String): String

internal expect fun platformDeviceLabel(): String

internal expect fun platformFormatSportsDateTime(
    epochMs: Long,
    skeleton: String,
    fallbackPattern: String,
    timeZoneId: String,
    localeTag: String,
): String

internal expect fun platformCurrentTimeZoneId(): String

internal expect fun platformDefaultLocaleTag(): String

internal expect fun unicodeIgnoreCaseRegex(pattern: String): Regex

internal class SynchronizedHashMap<K, V> {
    private val lock = SynchronizedObject()
    private val map = HashMap<K, V>()

    operator fun get(key: K): V? = synchronized(lock) { map[key] }

    operator fun set(key: K, value: V) {
        synchronized(lock) { map[key] = value }
    }

    fun getOrPut(key: K, defaultValue: () -> V): V = synchronized(lock) {
        map.getOrPut(key, defaultValue)
    }

    fun compute(key: K, remapping: (K, V?) -> V?): V? = synchronized(lock) {
        val next = remapping(key, map[key])
        if (next == null) {
            map.remove(key)
        } else {
            map[key] = next
        }
        next
    }

    fun computeIfPresent(key: K, remapping: (K, V) -> V?): V? = synchronized(lock) {
        val cur = map[key] ?: return null
        val next = remapping(key, cur)
        if (next == null) {
            map.remove(key)
        } else {
            map[key] = next
        }
        next
    }

    fun remove(key: K): V? = synchronized(lock) { map.remove(key) }

    fun keysSnapshot(): List<K> = synchronized(lock) { map.keys.toList() }

    fun clear() {
        synchronized(lock) { map.clear() }
    }
}

internal expect val appleHlsTranscoding: Boolean
