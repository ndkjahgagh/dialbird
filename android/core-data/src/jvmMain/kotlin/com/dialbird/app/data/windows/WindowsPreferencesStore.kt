package com.dialbird.app.data.windows

import com.dialbird.app.data.config.PreferencesEditor
import com.dialbird.app.data.config.PreferencesStore
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Atomic JSON-backed [PreferencesStore] persisted under `LocalState\Dialbird\prefs.json`
 * with cross-process advisory locking, mtime refresh, and change-listener notification.
 */
class WindowsPreferencesStore(
    val prefsFile: File,
) : PreferencesStore {

    constructor(paths: WindowsPlatformPaths) : this(paths.prefsFile)

    @Serializable
    private data class StoredEntry(
        val type: String,
        val boolVal: Boolean? = null,
        val intVal: Int? = null,
        val longVal: Long? = null,
        val strVal: String? = null,
        val setVal: List<String>? = null,
    )

    @Serializable
    private data class StoredPrefsFile(
        val version: Int = 1,
        val entries: Map<String, StoredEntry> = emptyMap(),
    )

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = false
        prettyPrint = true
    }

    private val inProcessLock = Any()
    private val listeners = CopyOnWriteArrayList<(Set<String>) -> Unit>()
    private var entries = HashMap<String, StoredEntry>()
    private var lastLoadedStamp: Pair<Long, Long> = -1L to -1L

    init {
        reloadFromDisk(notifyOnChange = false)
    }

    fun addListener(listener: (Set<String>) -> Unit) {
        listeners.addIfAbsent(listener)
    }

    fun removeListener(listener: (Set<String>) -> Unit) {
        listeners.remove(listener)
    }

    fun reloadIfChanged(): Set<String> = reloadFromDisk(notifyOnChange = true)

    private fun currentFileStamp(): Pair<Long, Long> =
        if (prefsFile.exists()) prefsFile.lastModified() to prefsFile.length() else -1L to -1L

    private fun reloadFromDisk(notifyOnChange: Boolean): Set<String> {
        val changedKeys = synchronized(inProcessLock) {
            val stamp = currentFileStamp()
            if (stamp == lastLoadedStamp && entries.isNotEmpty()) {
                return emptySet()
            }
            val loaded = WindowsDpapi.withLockedFile(prefsFile) {
                if (!prefsFile.exists()) {
                    StoredPrefsFile()
                } else {
                    val raw = prefsFile.readText(Charsets.UTF_8)
                    if (raw.isBlank()) StoredPrefsFile() else json.decodeFromString(StoredPrefsFile.serializer(), raw)
                }
            }
            val previous = HashMap(entries)
            entries = HashMap(loaded.entries)
            lastLoadedStamp = currentFileStamp()
            (previous.keys + entries.keys).filter { k -> previous[k] != entries[k] }.toSet()
        }
        if (notifyOnChange && changedKeys.isNotEmpty()) {
            listeners.forEach { listener -> runCatching { listener(changedKeys) } }
        }
        return changedKeys
    }

    private fun refreshBeforeReadLocked() {
        val stamp = currentFileStamp()
        if (stamp != lastLoadedStamp) {
            val loaded = WindowsDpapi.withLockedFile(prefsFile) {
                if (!prefsFile.exists()) {
                    StoredPrefsFile()
                } else {
                    val raw = prefsFile.readText(Charsets.UTF_8)
                    if (raw.isBlank()) StoredPrefsFile() else json.decodeFromString(StoredPrefsFile.serializer(), raw)
                }
            }
            entries = HashMap(loaded.entries)
            lastLoadedStamp = currentFileStamp()
        }
    }

    override fun getBoolean(key: String, defaultValue: Boolean): Boolean = synchronized(inProcessLock) {
        refreshBeforeReadLocked()
        val e = entries[key] ?: return defaultValue
        e.boolVal ?: e.strVal?.toBooleanStrictOrNull() ?: defaultValue
    }

    override fun getInt(key: String, defaultValue: Int): Int = synchronized(inProcessLock) {
        refreshBeforeReadLocked()
        val e = entries[key] ?: return defaultValue
        e.intVal ?: e.longVal?.toInt() ?: e.strVal?.toIntOrNull() ?: defaultValue
    }

    override fun getLong(key: String, defaultValue: Long): Long = synchronized(inProcessLock) {
        refreshBeforeReadLocked()
        val e = entries[key] ?: return defaultValue
        e.longVal ?: e.intVal?.toLong() ?: e.strVal?.toLongOrNull() ?: defaultValue
    }

    override fun getString(key: String, defaultValue: String?): String? = synchronized(inProcessLock) {
        refreshBeforeReadLocked()
        val e = entries[key] ?: return defaultValue
        e.strVal ?: defaultValue
    }

    override fun getStringSet(key: String, defaultValue: Set<String>): Set<String> = synchronized(inProcessLock) {
        refreshBeforeReadLocked()
        val e = entries[key] ?: return defaultValue
        e.setVal?.toSet() ?: defaultValue
    }

    override fun contains(key: String): Boolean = synchronized(inProcessLock) {
        refreshBeforeReadLocked()
        key in entries
    }

    override fun edit(commit: Boolean, block: PreferencesEditor.() -> Unit): Boolean {
        val changedKeys = synchronized(inProcessLock) {
            WindowsDpapi.withLockedFile(prefsFile) {
                val diskEntries = if (!prefsFile.exists()) {
                    HashMap()
                } else {
                    val raw = prefsFile.readText(Charsets.UTF_8)
                    if (raw.isBlank()) HashMap()
                    else HashMap(json.decodeFromString(StoredPrefsFile.serializer(), raw).entries)
                }
                val staged = HashMap(diskEntries)
                val editor = object : PreferencesEditor {
                    override fun putBoolean(key: String, value: Boolean) = apply {
                        staged[key] = StoredEntry(type = "bool", boolVal = value)
                    }

                    override fun putInt(key: String, value: Int) = apply {
                        staged[key] = StoredEntry(type = "int", intVal = value)
                    }

                    override fun putLong(key: String, value: Long) = apply {
                        staged[key] = StoredEntry(type = "long", longVal = value)
                    }

                    override fun putString(key: String, value: String?) = apply {
                        if (value == null) staged.remove(key)
                        else staged[key] = StoredEntry(type = "str", strVal = value)
                    }

                    override fun putStringSet(key: String, value: Set<String>) = apply {
                        staged[key] = StoredEntry(type = "set", setVal = value.toList())
                    }

                    override fun remove(key: String) = apply { staged.remove(key) }
                    override fun clear() = apply { staged.clear() }
                }
                editor.block()
                val diff = (diskEntries.keys + staged.keys).filter { k -> diskEntries[k] != staged[k] }.toSet()
                if (diff.isNotEmpty() || !prefsFile.exists()) {
                    val encoded = json.encodeToString(
                        StoredPrefsFile.serializer(),
                        StoredPrefsFile(version = 1, entries = staged.toSortedMap()),
                    )
                    WindowsDpapi.writeUtf8Atomic(prefsFile, encoded)
                }
                entries = staged
                lastLoadedStamp = currentFileStamp()
                diff
            }
        }
        if (changedKeys.isNotEmpty()) {
            listeners.forEach { listener -> runCatching { listener(changedKeys) } }
        }
        return true
    }
}
