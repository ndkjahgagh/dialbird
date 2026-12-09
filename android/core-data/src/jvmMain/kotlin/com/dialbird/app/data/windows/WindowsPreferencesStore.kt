package com.dialbird.app.data.windows

import com.dialbird.app.data.config.PreferencesEditor
import com.dialbird.app.data.config.PreferencesStore
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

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

    private val prefsPath: Path = prefsFile.toPath().toAbsolutePath().normalize()
    private val inProcessLock = Any()
    private val listeners = CopyOnWriteArrayList<(Set<String>) -> Unit>()
    private var entries = HashMap<String, StoredEntry>()
    private var lastLoadedStamp: Pair<Long, Long> = -1L to -1L
    private var lastStatMonoNs: Long = 0L
    private var lastSeenInProcessGen: Long = -1L

    init {
        reloadFromDisk(notifyOnChange = false)
    }

    fun openParentalStore(paths: WindowsPlatformPaths): WindowsPreferencesStore {
        require(prefsFile.absoluteFile == paths.prefsFile.absoluteFile)
        val target = paths.parentalPrefsFile
        WindowsDpapi.withLockedFile(prefsFile) {
            if (!prefsFile.isFile) return@withLockedFile
            val raw = prefsFile.readText(Charsets.UTF_8)
            if (raw.isBlank()) return@withLockedFile
            val shared = json.decodeFromString(StoredPrefsFile.serializer(), raw)
            if ("verifier" !in shared.entries) return@withLockedFile
            val parental = shared.entries.filterKeys { it in parentalKeys }
            WindowsDpapi.withLockedFile(target) {
                if (!target.exists()) {
                    WindowsDpapi.writeUtf8Atomic(target, json.encodeToString(StoredPrefsFile.serializer(), shared.copy(entries = parental)))
                }
                WindowsDpapi.writeUtf8Atomic(prefsFile, json.encodeToString(StoredPrefsFile.serializer(), shared.copy(entries = shared.entries - parental.keys)))
                inProcessGenerationFor(prefsPath).incrementAndGet()
            }
        }
        return WindowsPreferencesStore(target)
    }

    fun addListener(listener: (Set<String>) -> Unit) {
        listeners.addIfAbsent(listener)
    }

    fun removeListener(listener: (Set<String>) -> Unit) {
        listeners.remove(listener)
    }

    fun reloadIfChanged(): Set<String> = reloadFromDisk(notifyOnChange = true)

    private fun currentFileStamp(): Pair<Long, Long> = try {
        val attrs = Files.readAttributes(prefsPath, BasicFileAttributes::class.java)
        attrs.lastModifiedTime().to(TimeUnit.NANOSECONDS) to attrs.size()
    } catch (_: NoSuchFileException) {
        -1L to -1L
    } catch (_: Throwable) {
        if (prefsFile.exists()) TimeUnit.MILLISECONDS.toNanos(prefsFile.lastModified()) to prefsFile.length()
        else -1L to -1L
    }

    private fun loadCurrentEntriesLocked() {
        WindowsDpapi.withLockedFile(prefsFile) {
            val loaded = if (prefsFile.exists()) {
                val raw = prefsFile.readText(Charsets.UTF_8)
                if (raw.isBlank()) StoredPrefsFile() else json.decodeFromString(StoredPrefsFile.serializer(), raw)
            } else {
                StoredPrefsFile()
            }
            entries = HashMap(loaded.entries)
            lastLoadedStamp = currentFileStamp()
            lastSeenInProcessGen = inProcessGenerationFor(prefsPath).get()
            lastStatMonoNs = System.nanoTime()
        }
    }

    private fun reloadFromDisk(notifyOnChange: Boolean): Set<String> {
        val changedKeys = synchronized(inProcessLock) {
            val gen = inProcessGenerationFor(prefsPath).get()
            val stamp = currentFileStamp()
            lastStatMonoNs = System.nanoTime()
            if (stamp == lastLoadedStamp && gen == lastSeenInProcessGen && (entries.isNotEmpty() || stamp.first < 0L)) {
                return emptySet()
            }
            val previous = entries
            loadCurrentEntriesLocked()
            (previous.keys + entries.keys).filter { k -> previous[k] != entries[k] }.toSet()
        }
        if (notifyOnChange && changedKeys.isNotEmpty()) {
            listeners.forEach { listener -> runCatching { listener(changedKeys) } }
        }
        return changedKeys
    }

    private fun refreshBeforeReadLocked() {
        val gen = inProcessGenerationFor(prefsPath).get()
        val nowMono = System.nanoTime()
        if (gen == lastSeenInProcessGen && (nowMono - lastStatMonoNs) < STAT_COALESCE_NS) {
            return
        }
        val stamp = currentFileStamp()
        lastStatMonoNs = nowMono
        if (stamp != lastLoadedStamp || gen != lastSeenInProcessGen) {
            loadCurrentEntriesLocked()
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
                lastStatMonoNs = System.nanoTime()
                lastSeenInProcessGen = inProcessGenerationFor(prefsPath).incrementAndGet()
                diff
            }
        }
        if (changedKeys.isNotEmpty()) {
            listeners.forEach { listener -> runCatching { listener(changedKeys) } }
        }
        return true
    }

    companion object {
        private val parentalKeys = setOf("salt", "verifier", "channels", "groups", "replays", "blockAdult", "maxRating",
            "attempts", "lockoutLevel", "lockoutDurationMs", "retry", "retryElapsed", "retryBoot")
        private const val STAT_COALESCE_NS = 50_000_000L // 50 ms
        private val inProcessGenerations = ConcurrentHashMap<Path, AtomicLong>()

        private fun inProcessGenerationFor(path: Path): AtomicLong =
            inProcessGenerations.computeIfAbsent(path) { AtomicLong(0L) }
    }
}
