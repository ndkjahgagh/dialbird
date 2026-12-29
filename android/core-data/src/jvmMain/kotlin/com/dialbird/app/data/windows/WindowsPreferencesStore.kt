package com.dialbird.app.data.windows

import com.dialbird.app.data.config.PreferencesEditor
import com.dialbird.app.data.config.PreferencesStore
import com.dialbird.app.data.desktop.DesktopCredentialStore
import com.dialbird.app.data.desktop.DesktopEncryptedVaultCodec
import com.dialbird.app.data.desktop.DesktopOs
import com.dialbird.app.data.desktop.DesktopPlatformPaths
import com.sun.jna.Platform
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
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi

/** Encrypts and authenticates the sealed parental store payload (DPAPI on Windows, OS-keyed AES-GCM on macOS/Linux, fakes in tests). */
internal interface PrefsPayloadProtector {
    val protectionTag: String get() = WindowsPreferencesStore.PROTECTION_DPAPI
    fun protect(plaintext: ByteArray): ByteArray
    fun unprotect(ciphertext: ByteArray): ByteArray
}

/** Windows DPAPI, CurrentUser scope, with Dialbird-specific entropy so other apps' blobs never decrypt here. */
internal object DpapiParentalPayloadProtector : PrefsPayloadProtector {
    private val entropy = "Dialbird.ParentalPrefs.v1".encodeToByteArray()
    override val protectionTag: String = WindowsPreferencesStore.PROTECTION_DPAPI
    override fun protect(plaintext: ByteArray): ByteArray =
        WindowsDpapi.protect(plaintext, entropy, "Dialbird parental controls")

    override fun unprotect(ciphertext: ByteArray): ByteArray = WindowsDpapi.unprotect(ciphertext, entropy)
}

/**
 * macOS / Linux AES-256-GCM payload protector backed by [DesktopCredentialStore]'s OS vault key provider
 * (macOS Keychain `/usr/bin/security`, Linux `/usr/bin/secret-tool`, or `0600` key fallback when headless).
 */
internal class AesGcmParentalPayloadProtector(
    private val targetFile: File,
    private val keyProvider: DesktopCredentialStore.AesVaultKeyProvider,
) : PrefsPayloadProtector {
    constructor(targetFile: File, os: DesktopOs) : this(
        targetFile = targetFile,
        keyProvider = DesktopCredentialStore.CachingAesVaultKeyProvider(
            DesktopCredentialStore.createOsVaultKeyProvider(
                os = os,
                fallbackKeyFile = DesktopCredentialStore.fallbackKey(targetFile),
                vaultAccount = DesktopCredentialStore.accountForVaultFile(targetFile, os),
            ),
        ),
    )

    override val protectionTag: String = WindowsPreferencesStore.PROTECTION_AES_GCM

    override fun protect(plaintext: ByteArray): ByteArray =
        DesktopEncryptedVaultCodec.sealAesGcmRaw(targetFile, plaintext, keyProvider)

    override fun unprotect(ciphertext: ByteArray): ByteArray =
        DesktopEncryptedVaultCodec.openAesGcmRaw(targetFile, ciphertext, keyProvider)
}

/**
 * D-43 sealing for the parental store: [protector] encrypts the file (null = plaintext, non-Windows) and the
 * sealed marker, kept in the main `prefs.json`, records that a PIN-protected store exists so that deleting,
 * replacing or editing the parental file fails closed instead of silently turning Parental Controls off.
 */
internal class ParentalStoreSeal(
    val protector: PrefsPayloadProtector?,
    val isSealed: () -> Boolean,
    val setSealed: (Boolean) -> Unit,
    val sealedProtection: () -> String? = { null },
)

/**
 * Atomic JSON-backed [PreferencesStore] persisted under `LocalState\Dialbird\prefs.json`
 * with cross-process advisory locking, mtime refresh, and change-listener notification.
 *
 * The parental store ([openParentalStore]) is sealed: on Windows its contents are DPAPI-protected, a legacy
 * plaintext file is migrated on first read, and a store that was sealed but is now missing, unreadable, replaced
 * with plaintext or stripped of its PIN verifier is treated as "Parental Controls on, locked, PIN unknown" (fail
 * closed). A local administrator (or the same Windows user) can still reset it by removing both the parental file
 * and the `parental_store_sealed` key from `prefs.json`; that is deliberate, DPAPI cannot stop file deletion.
 */
class WindowsPreferencesStore internal constructor(
    val prefsFile: File,
    private val seal: ParentalStoreSeal?,
) : PreferencesStore {

    constructor(prefsFile: File) : this(prefsFile, null)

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
        /** Sealed parental store only: [PROTECTION_DPAPI] with the protected inner file in [payload]. */
        val protection: String? = null,
        val payload: String? = null,
    )

    /** Result of reading a sealed parental store from disk. */
    private sealed class SealedRead {
        /** [rewrite]: re-write the store (migrate plaintext to DPAPI) and/or restore the sealed marker. */
        class Loaded(val entries: Map<String, StoredEntry>, val rewrite: Boolean) : SealedRead()
        object Tampered : SealedRead()
        class Unavailable(val transientIo: Boolean = false) : SealedRead()
    }

    private data class DiskEntriesLoad(
        val entries: HashMap<String, StoredEntry>,
        val cacheStamp: Boolean = true,
    )

    private data class PrefsFileStamp(
        val lastModifiedNs: Long,
        val creationTimeNs: Long,
        val size: Long,
        val fileKey: Any?,
    )

    /** M39: Three-state read result so transient I/O errors are never mistaken for a missing file. */
    private sealed class DiskPrefsRead {
        object Missing : DiskPrefsRead()
        object Unreadable : DiskPrefsRead()
        class Loaded(val file: StoredPrefsFile) : DiskPrefsRead()
    }

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = false
        prettyPrint = false
    }

    private val prefsPath: Path = prefsFile.toPath().toAbsolutePath().normalize()
    private val inProcessLock = Any()
    private val listeners = CopyOnWriteArrayList<(Set<String>) -> Unit>()
    private var entries = HashMap<String, StoredEntry>()
    private var lastLoadedStamp: PrefsFileStamp = UNLOADED_FILE_STAMP
    private var lastStatMonoNs: Long = 0L
    private var lastSeenInProcessGen: Long = -1L
    internal var retryClockNs: () -> Long = System::nanoTime
    private var lastUnprotectFailureNs: Long? = null

    init {
        synchronized(inProcessLock) { loadCurrentEntriesLocked() }
    }

    /**
     * Opens the dedicated, sealed parental store (`parental-prefs.json`), first moving any legacy parental keys out
     * of this shared store. Sealed on ALL desktop OSes: DPAPI on Windows, OS-keyed AES-256-GCM on macOS/Linux.
     */
    fun openParentalStore(paths: WindowsPlatformPaths): WindowsPreferencesStore {
        val os = paths.asDesktopPaths().os
        val protector: PrefsPayloadProtector = if (Platform.isWindows() && os == DesktopOs.WINDOWS) {
            DpapiParentalPayloadProtector
        } else {
            AesGcmParentalPayloadProtector(paths.parentalPrefsFile, os)
        }
        return openParentalStore(paths, protector)
    }

    /** Convenience overload accepting [DesktopPlatformPaths] directly. */
    fun openParentalStore(paths: DesktopPlatformPaths): WindowsPreferencesStore {
        val protector: PrefsPayloadProtector = if (Platform.isWindows() && paths.os == DesktopOs.WINDOWS) {
            DpapiParentalPayloadProtector
        } else {
            AesGcmParentalPayloadProtector(paths.parentalPrefsFile, paths.os)
        }
        return openParentalStore(WindowsPlatformPaths.fromDesktopPaths(paths), protector)
    }

    internal fun openParentalStore(paths: WindowsPlatformPaths, protector: PrefsPayloadProtector?): WindowsPreferencesStore {
        require(prefsFile.absoluteFile == paths.prefsFile.absoluteFile)
        require(seal == null) { "openParentalStore must be called on the shared prefs store" }
        val target = paths.parentalPrefsFile
        migrateLegacyParentalKeys(target)
        return WindowsPreferencesStore(
            target,
            ParentalStoreSeal(
                protector = protector,
                isSealed = { readDiskEntryLockedFile(KEY_PARENTAL_STORE_SEALED)?.boolVal == true },
                setSealed = { sealed ->
                    check(edit(commit = true) {
                        if (sealed) {
                            putBoolean(KEY_PARENTAL_STORE_SEALED, true)
                            putString(KEY_PARENTAL_STORE_SEALED_PROTECTION, protector?.protectionTag ?: "plaintext")
                        } else {
                            remove(KEY_PARENTAL_STORE_SEALED)
                            remove(KEY_PARENTAL_STORE_SEALED_PROTECTION)
                        }
                    }) { "Could not persist parental store seal" }
                },
                sealedProtection = { readDiskEntryLockedFile(KEY_PARENTAL_STORE_SEALED_PROTECTION)?.strVal },
            ),
        )
    }

    /**
     * Moves pre-split parental keys from this shared file into [target]. Never holds the shared-file lock while
     * taking the parental lock: the sealed parental store takes the parental lock first and then this file's lock
     * (sealed marker), so nesting the other way could deadlock across the app and the DVR agent.
     */
    private fun migrateLegacyParentalKeys(target: File) {
        val legacyRead = WindowsDpapi.withLockedFile(prefsFile) { readStoredFileStatusFromDisk(prefsFile) }
        val legacy = (legacyRead as? DiskPrefsRead.Loaded)?.file ?: return
        if ("verifier" !in legacy.entries) return
        val parental = legacy.entries.filterKeys { it in parentalKeys }
        WindowsDpapi.withLockedFile(target) {
            if (!target.exists()) {
                // Written as plaintext; the sealed store DPAPI-protects it on first read (when not yet sealed).
                WindowsDpapi.writeUtf8Atomic(target, json.encodeToString(StoredPrefsFile.serializer(), StoredPrefsFile(entries = parental)))
            }
        }
        WindowsDpapi.withLockedFile(prefsFile) {
            val current = (readStoredFileStatusFromDisk(prefsFile) as? DiskPrefsRead.Loaded)?.file ?: return@withLockedFile
            val remaining = current.entries.filterKeys { it !in parentalKeys }
            if (remaining.size != current.entries.size) {
                WindowsDpapi.writeUtf8Atomic(prefsFile, json.encodeToString(StoredPrefsFile.serializer(), current.copy(entries = remaining)))
                inProcessGenerationFor(prefsPath).incrementAndGet()
            }
        }
    }

    private fun readTextWithRetry(file: File): String? {
        for (attempt in 0 until DISK_READ_MAX_ATTEMPTS) {
            try {
                return file.readText(Charsets.UTF_8)
            } catch (_: java.io.IOException) {
                if (attempt + 1 < DISK_READ_MAX_ATTEMPTS) {
                    try {
                        Thread.sleep(25L * (attempt + 1))
                    } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                        return null
                    }
                }
            }
        }
        return null
    }

    private fun readStoredFileStatusFromDisk(file: File): DiskPrefsRead {
        if (!file.isFile) return DiskPrefsRead.Missing
        val raw = readTextWithRetry(file) ?: return DiskPrefsRead.Unreadable
        if (raw.isBlank()) return DiskPrefsRead.Missing
        return try {
            DiskPrefsRead.Loaded(json.decodeFromString(StoredPrefsFile.serializer(), raw))
        } catch (e: Throwable) {
            // Only unsealed prefs.json quarantines and recovers cleanly; sealed parental stores use readSealedLocked()
            // and always fail closed on decode failure.
            if (seal != null) throw e
            val backup = File(file.parentFile ?: File("."), "${file.name}.corrupt.${System.currentTimeMillis()}")
            runCatching { Files.move(file.toPath(), backup.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING) }
            System.err.println(
                "Dialbird: preferences file ${file.name} was corrupted (${e.javaClass.simpleName}); quarantined and reset.",
            )
            DiskPrefsRead.Missing
        }
    }

    /** Reads one entry straight from disk under the file lock, without touching this instance's cache/listeners. */
    private fun readDiskEntryLockedFile(key: String): StoredEntry? =
        WindowsDpapi.withLockedFile(prefsFile) {
            when (val status = readStoredFileStatusFromDisk(prefsFile)) {
                is DiskPrefsRead.Loaded -> status.file.entries[key]
                DiskPrefsRead.Missing -> null
                DiskPrefsRead.Unreadable -> throw java.io.IOException("Transient unreadable preferences file: ${prefsFile.name}")
            }
        }

    /** Current on-disk entries; caller holds the file lock. Returns null on transient unreadable unsealed store. */
    private fun readDiskEntriesLocked(): DiskEntriesLoad? {
        val sealing = seal ?: return when (val status = readStoredFileStatusFromDisk(prefsFile)) {
            is DiskPrefsRead.Loaded -> DiskEntriesLoad(HashMap(status.file.entries))
            DiskPrefsRead.Missing -> DiskEntriesLoad(HashMap())
            DiskPrefsRead.Unreadable -> null
        }
        lastUnprotectFailureNs = null
        return when (val read = readSealedLocked(sealing)) {
            is SealedRead.Loaded -> {
                if (read.rewrite) {
                    // M160: Opportunistic re-seal must never throw out of the constructor/read path when OS keyring is unavailable.
                    try {
                        writeSealedLocked(sealing, read.entries)
                    } catch (e: Exception) {
                        System.err.println(
                            "Dialbird: could not seal parental store (${e.javaClass.simpleName}); will retry later",
                        )
                    }
                }
                DiskEntriesLoad(HashMap(read.entries))
            }
            is SealedRead.Unavailable -> {
                lastUnprotectFailureNs = retryClockNs()
                DiskEntriesLoad(HashMap(failClosedEntries), cacheStamp = !read.transientIo)
            }
            SealedRead.Tampered -> {
                System.err.println(
                    "Dialbird: parental controls store ${prefsFile.name} is missing, unreadable or was modified outside " +
                        "Dialbird; Parental Controls stay on and locked.",
                )
                DiskEntriesLoad(HashMap(failClosedEntries))
            }
        }
    }

    @OptIn(ExperimentalEncodingApi::class)
    private fun readSealedLocked(sealing: ParentalStoreSeal): SealedRead {
        val sealedResult = runCatching { sealing.isSealed() }
        val sealed = sealedResult.getOrDefault(true)
        val raw = if (prefsFile.isFile) {
            runCatching { readTextWithRetry(prefsFile) }.getOrNull()
                ?: return SealedRead.Unavailable(transientIo = true)
        } else {
            ""
        }
        if (raw.isBlank()) {
            if (sealedResult.isFailure) return SealedRead.Unavailable(transientIo = true)
            return if (sealed) SealedRead.Tampered else SealedRead.Loaded(emptyMap(), rewrite = false)
        }
        val outer = runCatching { json.decodeFromString(StoredPrefsFile.serializer(), raw) }.getOrNull()
            ?: return SealedRead.Tampered
        if (outer.protection != null) {
            val protector = sealing.protector ?: return SealedRead.Tampered
            val acceptedTag = outer.protection == protector.protectionTag
            if (!acceptedTag) return SealedRead.Tampered
            val bytes = runCatching { Base64.Default.decode(outer.payload.orEmpty()) }.getOrNull()
                ?: return SealedRead.Tampered
            // A locked OS keyring and an authentication error can both fail here. Keep access
            // closed and retry the complete authenticated read, never the plaintext fallback.
            val clear = runCatching { protector.unprotect(bytes) }.getOrNull()
                ?: return SealedRead.Unavailable(transientIo = false)
            val inner = runCatching {
                json.decodeFromString(StoredPrefsFile.serializer(), clear.decodeToString())
            }.getOrNull() ?: return SealedRead.Tampered
            if (inner.protection != null) return SealedRead.Tampered
            val hasVerifier = "verifier" in inner.entries
            if (sealed && !hasVerifier) return SealedRead.Tampered
            // A valid protected store with a PIN but no marker (marker removed or a crash between writes): re-seal.
            return SealedRead.Loaded(inner.entries, rewrite = hasVerifier && !sealed)
        }
        val hasVerifier = "verifier" in outer.entries
        if (sealed) {
            // H03: Legacy 3.4.3-3.5.4 macOS/Linux stores wrote plaintext + parental_store_sealed=true with no
            // parental_store_sealed_protection tag. Migrate those to the active protector; if a protection tag
            // is present (or unreadable -> "unknown"), a plaintext file is tampered.
            if (sealing.protector != null && hasVerifier &&
                runCatching { sealing.sealedProtection() }.getOrDefault("unknown") == null
            ) {
                return SealedRead.Loaded(outer.entries, rewrite = true)
            }
            // A sealed DPAPI/AES store was replaced with plaintext, or its PIN verifier was stripped.
            if (sealing.protector != null || !hasVerifier) return SealedRead.Tampered
            return SealedRead.Loaded(outer.entries, rewrite = false)
        }
        // Legacy plaintext: migrate to DPAPI (Windows) and/or record the marker once a PIN exists.
        return SealedRead.Loaded(outer.entries, rewrite = sealing.protector != null || hasVerifier)
    }

    /**
     * Persists sealed entries; caller holds this file's lock. The marker is set only after the store with a PIN
     * is on disk and cleared before a store without one is written, so a crash in between never fails closed
     * on a legitimately disabled store.
     */
    @OptIn(ExperimentalEncodingApi::class)
    private fun writeSealedLocked(sealing: ParentalStoreSeal, staged: Map<String, StoredEntry>) {
        val hasVerifier = "verifier" in staged
        if (!hasVerifier) sealing.setSealed(false)
        val inner = json.encodeToString(StoredPrefsFile.serializer(), StoredPrefsFile(version = 1, entries = staged.toSortedMap()))
        val encoded = when (val protector = sealing.protector) {
            null -> inner
            else -> json.encodeToString(
                StoredPrefsFile.serializer(),
                StoredPrefsFile(
                    version = 2,
                    protection = protector.protectionTag,
                    payload = Base64.Default.encode(protector.protect(inner.encodeToByteArray())),
                ),
            )
        }
        WindowsDpapi.writeUtf8Atomic(prefsFile, encoded)
        DesktopCredentialStore.applyPosixOwnerOnlyPermissions(prefsFile)
        if (hasVerifier) sealing.setSealed(true)
    }

    fun addListener(listener: (Set<String>) -> Unit) {
        listeners.addIfAbsent(listener)
    }

    fun removeListener(listener: (Set<String>) -> Unit) {
        listeners.remove(listener)
    }

    private fun currentFileStamp(): PrefsFileStamp = try {
        val attrs = Files.readAttributes(prefsPath, BasicFileAttributes::class.java)
        PrefsFileStamp(
            lastModifiedNs = attrs.lastModifiedTime().to(TimeUnit.NANOSECONDS),
            creationTimeNs = attrs.creationTime().to(TimeUnit.NANOSECONDS),
            size = attrs.size(),
            fileKey = attrs.fileKey(),
        )
    } catch (_: NoSuchFileException) {
        MISSING_FILE_STAMP
    } catch (_: Throwable) {
        if (prefsFile.exists()) {
            PrefsFileStamp(
                lastModifiedNs = TimeUnit.MILLISECONDS.toNanos(prefsFile.lastModified()),
                creationTimeNs = -1L,
                size = prefsFile.length(),
                fileKey = null,
            )
        } else {
            MISSING_FILE_STAMP
        }
    }

    private fun loadCurrentEntriesLocked() {
        WindowsDpapi.withLockedFile(prefsFile) {
            val loaded = readDiskEntriesLocked() ?: return@withLockedFile
            entries = loaded.entries
            lastLoadedStamp = if (loaded.cacheStamp) currentFileStamp() else UNLOADED_FILE_STAMP
            lastSeenInProcessGen = inProcessGenerationFor(prefsPath).get()
            lastStatMonoNs = System.nanoTime()
        }
    }

    private fun refreshBeforeReadLocked() {
        val gen = inProcessGenerationFor(prefsPath).get()
        val nowMono = System.nanoTime()
        if (lastUnprotectFailureNs?.let { retryClockNs() - it >= 5_000_000_000L } == true) {
            loadCurrentEntriesLocked()
            return
        }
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
        e.intVal ?: e.longVal?.takeIf { it in Int.MIN_VALUE.toLong()..Int.MAX_VALUE.toLong() }?.toInt()
            ?: e.strVal?.toIntOrNull() ?: defaultValue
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
        var rejectedTampered = false
        val changedKeys = synchronized(inProcessLock) {
            WindowsDpapi.withLockedFile(prefsFile) {
                val sealing = seal
                val diskEntries: HashMap<String, StoredEntry> = if (sealing != null) {
                    when (val read = readSealedLocked(sealing)) {
                        is SealedRead.Loaded -> HashMap(read.entries)
                        is SealedRead.Unavailable -> {
                            lastUnprotectFailureNs = retryClockNs()
                            // Never overwrite a locked/unreadable parental store on disk or allow remove("verifier") to unseal it.
                            entries = HashMap(failClosedEntries)
                            lastLoadedStamp = if (read.transientIo) UNLOADED_FILE_STAMP else currentFileStamp()
                            lastStatMonoNs = System.nanoTime()
                            lastSeenInProcessGen = inProcessGenerationFor(prefsPath).get()
                            rejectedTampered = true
                            return@withLockedFile emptySet()
                        }
                        SealedRead.Tampered -> {
                            // Never overwrite a tampered parental store on disk or allow remove("verifier") to unseal it.
                            entries = HashMap(failClosedEntries)
                            lastLoadedStamp = currentFileStamp()
                            lastStatMonoNs = System.nanoTime()
                            lastSeenInProcessGen = inProcessGenerationFor(prefsPath).get()
                            rejectedTampered = true
                            return@withLockedFile emptySet()
                        }
                    }
                } else {
                    when (val status = readStoredFileStatusFromDisk(prefsFile)) {
                        is DiskPrefsRead.Loaded -> HashMap(status.file.entries)
                        DiskPrefsRead.Missing -> HashMap()
                        DiskPrefsRead.Unreadable -> {
                            rejectedTampered = true
                            return@withLockedFile emptySet()
                        }
                    }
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
                    if (sealing != null) {
                        writeSealedLocked(sealing, staged)
                    } else {
                        val encoded = json.encodeToString(
                            StoredPrefsFile.serializer(),
                            StoredPrefsFile(version = 1, entries = staged.toSortedMap()),
                        )
                        WindowsDpapi.writeUtf8Atomic(prefsFile, encoded)
                    }
                }
                entries = staged
                lastLoadedStamp = currentFileStamp()
                lastStatMonoNs = System.nanoTime()
                lastSeenInProcessGen = inProcessGenerationFor(prefsPath).incrementAndGet()
                diff
            }
        }
        if (rejectedTampered) return false
        if (changedKeys.isNotEmpty()) {
            listeners.forEach { listener -> runCatching { listener(changedKeys) } }
        }
        return true
    }

    companion object {
        /** Main-prefs marker: the parental store holds a PIN and is sealed (D-43). Never part of backups. */
        const val KEY_PARENTAL_STORE_SEALED = "parental_store_sealed"
        /** H03: Records which protector tag sealed the parental store so legacy 3.4.3-3.5.4 plaintext stores can migrate. */
        const val KEY_PARENTAL_STORE_SEALED_PROTECTION = "parental_store_sealed_protection"
        internal const val PROTECTION_DPAPI = "dpapi-v1"
        internal const val PROTECTION_AES_GCM = "aes-gcm-v1"
        private const val DISK_READ_MAX_ATTEMPTS = 5
        private val MISSING_FILE_STAMP = PrefsFileStamp(lastModifiedNs = -1L, creationTimeNs = -1L, size = -1L, fileKey = null)
        private val UNLOADED_FILE_STAMP = PrefsFileStamp(lastModifiedNs = -2L, creationTimeNs = -2L, size = -2L, fileKey = null)

        /** Sentinel verifier that never matches a PIN (no salt), so a tampered store stays locked. */
        internal const val FAIL_CLOSED_VERIFIER = com.dialbird.app.data.config.ParentalControls.INTEGRITY_FAILED_VERIFIER
        private val failClosedEntries: Map<String, StoredEntry> = mapOf(
            "verifier" to StoredEntry(type = "str", strVal = FAIL_CLOSED_VERIFIER),
            "blockAdult" to StoredEntry(type = "bool", boolVal = true),
        )

        /** M160: Read-only fail-closed store fallback if opening the parental store throws unexpectedly at startup. */
        fun failClosedParentalStore(): PreferencesStore = object : PreferencesStore {
            override fun getBoolean(key: String, defaultValue: Boolean): Boolean =
                if (key == "blockAdult") true else defaultValue
            override fun getInt(key: String, defaultValue: Int): Int = defaultValue
            override fun getLong(key: String, defaultValue: Long): Long = defaultValue
            override fun getString(key: String, defaultValue: String?): String? =
                if (key == "verifier") FAIL_CLOSED_VERIFIER else defaultValue
            override fun getStringSet(key: String, defaultValue: Set<String>): Set<String> = defaultValue
            override fun contains(key: String): Boolean = key == "verifier" || key == "blockAdult"
            override fun edit(commit: Boolean, block: PreferencesEditor.() -> Unit): Boolean = false
        }

        private val parentalKeys = setOf("salt", "verifier", "channels", "groups", "replays", "blockAdult", "maxRating",
            "attempts", "lockoutLevel", "lockoutDurationMs", "retry", "retryElapsed", "retryBoot")
        private const val STAT_COALESCE_NS = 50_000_000L // 50 ms
        private val inProcessGenerations = ConcurrentHashMap<Path, AtomicLong>()

        private fun inProcessGenerationFor(path: Path): AtomicLong =
            inProcessGenerations.computeIfAbsent(path) { AtomicLong(0L) }
    }
}
