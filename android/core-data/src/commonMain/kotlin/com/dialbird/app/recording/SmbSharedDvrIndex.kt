package com.dialbird.app.recording

import com.dialbird.app.data.config.SmbDvrConfig
import com.dialbird.app.data.platformDeviceLabel
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlin.time.Clock
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlin.concurrent.Volatile

@Serializable
data class SharedNasRecordingEntry(
    val id: String,
    val title: String,
    val channelTitle: String,
    val groupKey: String = "",
    val feedKey: String = "",
    val startMs: Long,
    val endMs: Long,
    val status: String,
    val fileName: String,
    val prePaddingMinutes: Int = 0,
    val postPaddingMinutes: Int = 0,
    val adMarkersJson: String? = null,
    val failoverCount: Int = 0,
    val originDevice: String = "",
    val updatedAtMs: Long = 0L,
    /** Blank from devices that do not publish guide ratings. */
    val contentRating: String = "",
)

@Serializable
data class SharedNasDvrIndex(
    val version: Int = 1,
    val updatedAtMs: Long = 0L,
    val entries: List<SharedNasRecordingEntry> = emptyList(),
)

/**
 * Whole-home shared DVR metadata manifest stored alongside `.ts` files on the user's LAN SMB NAS
 * (`dialbird-dvr-index.json`). Contains strictly non-sensitive recording metadata (zero credentials,
 * zero provider stream URLs) so any TV or Apple/Windows client on the same LAN configured with
 * the same SMB folder can browse, Chase-Play, stream, or delete household recordings.
 */
object SmbSharedDvrIndex {
    const val INDEX_FILE_NAME = "dialbird-dvr-index.json"
    private const val LOCK_FILE_NAME = ".dialbird-dvr-index.lock"
    private const val MAX_INDEX_ENTRIES = 500
    const val STALE_ACTIVE_GRACE_MS = 30L * 60_000L
    private val processLock = SynchronizedObject()
    private val shareLocks = HashMap<String, ShareLockEntry>()

    private class ShareLockEntry {
        val lock = SynchronizedObject()
        var activeRefs = 0
    }

    private inline fun <T> withShareLock(
        config: SmbDvrConfig,
        lockPath: String,
        crossinline block: () -> T,
    ): T {
        val targetId = SmbRecordingStorage.computeTargetId(config)
            ?: "${config.host.trim().lowercase()}/${config.share.trim().lowercase()}"
        val key = "$targetId|${lockPath.lowercase()}"
        return SmbRecordingStorage.withProcessShareLock(
            lockKey = key,
            fallback = { runLocked ->
                val entry = synchronized(processLock) {
                    shareLocks.getOrPut(key) { ShareLockEntry() }.also { it.activeRefs++ }
                }
                try {
                    synchronized(entry.lock) {
                        runLocked()
                    }
                } finally {
                    synchronized(processLock) {
                        entry.activeRefs--
                        if (entry.activeRefs <= 0 && shareLocks.size > 16) {
                            shareLocks.remove(key)
                        }
                    }
                }
            },
            block = { block() },
        )
    }
    private val SAFE_FILENAME_RE = Regex("""^[A-Za-z0-9._\- ()]{1,140}\.ts$""", RegexOption.IGNORE_CASE)
    private val CANONICAL_UUID_RE = Regex(
        """^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$""",
        RegexOption.IGNORE_CASE,
    )
    private val SYNCABLE_STATUSES = setOf(Recording.ACTIVE, Recording.COMPLETE, Recording.PARTIAL)
    private val TERMINAL_STATUSES = setOf(Recording.COMPLETE, Recording.PARTIAL, Recording.FAILED, Recording.SKIPPED)
    private val json = Json {
        ignoreUnknownKeys = true
        prettyPrint = true
        encodeDefaults = true
    }

    @Volatile
    var isDeletingHook: (String) -> Boolean = { false }

    @Volatile
    var isActivelyRecordingHook: (String) -> Boolean = { false }

    fun localDeviceLabel(): String = platformDeviceLabel()

    fun isSafeRecordingFileName(raw: String): Boolean {
        val trimmed = raw.trim()
        if (trimmed.isEmpty() || ".." in trimmed || '/' in trimmed || '\\' in trimmed) return false
        return SAFE_FILENAME_RE.matches(trimmed)
    }

    fun extractFileName(relativePath: String?): String? {
        val clean = SmbRecordingStorage.sanitizeRelativeFilePath(relativePath.orEmpty()) ?: return null
        val fileName = clean.substringAfterLast('\\')
        return fileName.takeIf(::isSafeRecordingFileName)
    }

    fun indexRelativePath(config: SmbDvrConfig, subdirOverride: String? = null): String? {
        val sub = SmbRecordingStorage.sanitizeSubdir(subdirOverride ?: config.subdir) ?: return null
        return if (sub.isEmpty()) INDEX_FILE_NAME else "$sub\\$INDEX_FILE_NAME"
    }

    private fun lockRelativePath(config: SmbDvrConfig, subdirOverride: String? = null): String? {
        val sub = SmbRecordingStorage.sanitizeSubdir(subdirOverride ?: config.subdir) ?: return null
        return if (sub.isEmpty()) LOCK_FILE_NAME else "$sub\\$LOCK_FILE_NAME"
    }

    fun decodeIndex(rawJson: String): SharedNasDvrIndex? {
        val trimmed = rawJson.trim()
        if (trimmed.isEmpty()) return null
        return runCatching { json.decodeFromString<SharedNasDvrIndex>(trimmed) }.getOrNull()
    }

    fun encodeIndex(index: SharedNasDvrIndex): String {
        val limit = 2 * 1024 * 1024
        val full = json.encodeToString(index)
        if (full.length <= limit && full.encodeToByteArray().size <= limit) return full
        // Keep every recording and rating. Commercial markers are optional. Fit
        // complete marker sets, starting with the most recently updated entries.
        val rows = index.entries.map { it.copy(adMarkersJson = null) }.toMutableList()
        var remaining = limit - json.encodeToString(index.copy(entries = rows)).encodeToByteArray().size
        require(remaining >= 0) { "Shared DVR metadata exceeds the NAS index limit" }
        for (i in rows.indices.sortedByDescending { rows[it].updatedAtMs }) {
            val original = index.entries[i]
            val markers = original.adMarkersJson ?: continue
            val cost = json.encodeToString(markers).encodeToByteArray().size - 4
            if (cost <= remaining) {
                rows[i] = original
                remaining -= cost
            }
        }
        return json.encodeToString(index.copy(entries = rows))
    }

    fun readIndex(config: SmbDvrConfig): SharedNasDvrIndex? {
        if (!config.isConfigured || !SmbRecordingStorage.isAllowedLanSmbHost(config.host)) return null
        val path = indexRelativePath(config) ?: return null
        val lockPath = lockRelativePath(config) ?: return null
        val text = withShareLock(config, lockPath) {
            (SmbRecordingStorage.readTextFileResult(config, path) as? SmbTextReadResult.Found)?.text
        } ?: return null
        return decodeIndex(text)
    }

    /**
     * Pure merge helper used by [publishRecording] — aborting on [SmbTextReadResult.ReadError]
     * or corrupt JSON so a transient NAS read error can never wipe the household index.
     */
    fun mergeEntrySafely(
        readResult: SmbTextReadResult,
        entry: SharedNasRecordingEntry,
        nowMs: Long,
    ): SharedNasDvrIndex? = mergeEntrySafelyWithEvicted(readResult, entry, nowMs)?.first

    internal fun mergeEntrySafelyWithEvicted(
        readResult: SmbTextReadResult,
        entry: SharedNasRecordingEntry,
        nowMs: Long,
    ): Pair<SharedNasDvrIndex, List<SharedNasRecordingEntry>>? {
        val existing = when (readResult) {
            is SmbTextReadResult.ReadError -> return null
            is SmbTextReadResult.NotFound -> SharedNasDvrIndex(updatedAtMs = nowMs)
            is SmbTextReadResult.Found -> {
                if (readResult.text.isBlank()) {
                    SharedNasDvrIndex(updatedAtMs = nowMs)
                } else {
                    decodeIndex(readResult.text) ?: return null
                }
            }
        }
        val normalizedEntry = if (CANONICAL_UUID_RE.matches(entry.id)) {
            entry.copy(id = entry.id.lowercase())
        } else {
            entry
        }
        val combined = (existing.entries.filterNot { it.id.equals(normalizedEntry.id, ignoreCase = true) } + normalizedEntry)
            .sortedWith(
                compareByDescending<SharedNasRecordingEntry> { maxOf(it.updatedAtMs, it.startMs) }
                    .thenByDescending { it.startMs },
            )
        val merged: List<SharedNasRecordingEntry>
        val evicted: List<SharedNasRecordingEntry>
        if (combined.size <= MAX_INDEX_ENTRIES) {
            merged = combined.sortedByDescending { it.startMs }
            evicted = emptyList()
        } else {
            val activeEntries = combined.filter {
                it.status == Recording.ACTIVE &&
                    !(it.endMs > 0L && it.endMs + STALE_ACTIVE_GRACE_MS < nowMs)
            }
            val activeIds = activeEntries.mapTo(HashSet(activeEntries.size)) { it.id.lowercase() }
            val nonActive = combined.filter { it.id.lowercase() !in activeIds }
            val nonActiveBudget = (MAX_INDEX_ENTRIES - activeEntries.size).coerceAtLeast(0)
            val nonActiveKept = nonActive.take(nonActiveBudget)
            evicted = nonActive.drop(nonActiveBudget)
            merged = (activeEntries + nonActiveKept).sortedByDescending { it.startMs }
        }
        return SharedNasDvrIndex(version = 1, updatedAtMs = nowMs, entries = merged) to evicted
    }

    fun publishRecording(
        config: SmbDvrConfig,
        recording: Recording,
        deviceLabel: String = localDeviceLabel(),
        subdirOverride: String? = null,
    ): Boolean {
        if (!config.isConfigured || !SmbRecordingStorage.isAllowedLanSmbHost(config.host)) return false
        val fileName = extractFileName(recording.smbRelativePath) ?: return false
        val effectiveSubdir = subdirOverride ?: recording.smbRelativePath
            ?.let { SmbRecordingStorage.sanitizeRelativeFilePath(it)?.substringBeforeLast('\\', "") }
            ?: config.subdir
        val path = indexRelativePath(config, effectiveSubdir) ?: return false
        val lockPath = lockRelativePath(config, effectiveSubdir) ?: return false
        val nowMs = Clock.System.now().toEpochMilliseconds()
        val entry = SharedNasRecordingEntry(
            id = recording.id,
            title = recording.title.take(140),
            channelTitle = recording.channelTitle.take(100),
            groupKey = recording.groupKey.take(64),
            feedKey = recording.feedKey.take(80),
            startMs = recording.startMs,
            endMs = recording.endMs,
            status = recording.status,
            fileName = fileName,
            prePaddingMinutes = recording.prePaddingMinutes,
            postPaddingMinutes = recording.postPaddingMinutes,
            adMarkersJson = recording.adMarkersJson,
            failoverCount = recording.failoverCount,
            originDevice = recording.originDevice?.takeIf { it.isNotBlank() } ?: deviceLabel,
            updatedAtMs = nowMs,
            contentRating = recording.contentRating.take(64),
        )
        return withShareLock(config, lockPath) {
            SmbRecordingStorage.withExclusiveIndexLockSession(config, lockPath) { session ->
                val readRes = session.readTextFileResult(path)
                val updated = mergeEntrySafely(readRes, entry, nowMs) ?: return@withExclusiveIndexLockSession false
                session.writeTextFileAtomic(
                    cleanPath = path,
                    content = encodeIndex(updated),
                )
            }
        }
    }

    fun removeRecording(
        config: SmbDvrConfig,
        recordingId: String,
        subdirOverride: String? = null,
    ): Boolean {
        if (!config.isConfigured || !SmbRecordingStorage.isAllowedLanSmbHost(config.host)) return false
        val path = indexRelativePath(config, subdirOverride) ?: return false
        val lockPath = lockRelativePath(config, subdirOverride) ?: return false
        return withShareLock(config, lockPath) {
            SmbRecordingStorage.withExclusiveIndexLockSession(config, lockPath) { session ->
                val readRes = session.readTextFileResult(path)
                val existing = when (readRes) {
                    is SmbTextReadResult.NotFound -> return@withExclusiveIndexLockSession true
                    is SmbTextReadResult.ReadError -> return@withExclusiveIndexLockSession false
                    is SmbTextReadResult.Found -> {
                        if (readRes.text.isBlank()) return@withExclusiveIndexLockSession true
                        decodeIndex(readRes.text) ?: return@withExclusiveIndexLockSession false
                    }
                }
                val filtered = existing.entries.filterNot { it.id.equals(recordingId, ignoreCase = true) }
                if (filtered.size == existing.entries.size) return@withExclusiveIndexLockSession true
                session.writeTextFileAtomic(
                    cleanPath = path,
                    content = encodeIndex(
                        SharedNasDvrIndex(
                            version = 1,
                            updatedAtMs = Clock.System.now().toEpochMilliseconds(),
                            entries = filtered,
                        ),
                    ),
                )
            }
        }
    }

    private fun detailCodeForRemoteStatus(status: String): String = when (status) {
        Recording.ACTIVE -> RecordingDetailCodes.ACTIVE
        Recording.PARTIAL -> RecordingDetailCodes.PARTIAL
        else -> RecordingDetailCodes.COMPLETED
    }

    /**
     * Pure merge planner: turns sanitized remote NAS entries into local [Recording] rows to upsert.
     * Locally owned rows (`sourceId != NAS_SHARED_SOURCE_ID`) are always authoritative over the
     * shared manifest, terminal peer rows never regress to `ACTIVE`, and paths are strictly rebuilt
     * within [subdir] and bound to [smbTargetId].
     */
    fun planRemoteUpserts(
        localRecordings: List<Recording>,
        index: SharedNasDvrIndex,
        subdir: String,
        smbTargetId: String? = null,
        nowMs: Long = Clock.System.now().toEpochMilliseconds(),
        isDeletingFn: (String) -> Boolean = isDeletingHook,
        isActivelyRecordingFn: (String) -> Boolean = isActivelyRecordingHook,
    ): List<Recording> {
        val cleanSubdir = SmbRecordingStorage.sanitizeSubdir(subdir) ?: return emptyList()
        val localById = localRecordings.associateBy { it.id.lowercase() }
        val localSmbPaths = localRecordings
            .filter { smbTargetId == null || it.smbTargetId == smbTargetId }
            .mapNotNull { it.smbRelativePath?.lowercase() }
            .toHashSet()
        val out = ArrayList<Recording>()
        for (entry in index.entries) {
            if (!CANONICAL_UUID_RE.matches(entry.id)) continue
            if (!isSafeRecordingFileName(entry.fileName)) continue
            if (entry.status !in SYNCABLE_STATUSES) continue
            val normalizedId = entry.id.lowercase()
            val effectiveStatus = if (entry.status == Recording.ACTIVE &&
                entry.endMs > 0L &&
                entry.endMs + STALE_ACTIVE_GRACE_MS < nowMs
            ) {
                Recording.PARTIAL
            } else {
                entry.status
            }
            val relPath = if (cleanSubdir.isEmpty()) entry.fileName else "$cleanSubdir\\${entry.fileName}"
            val nextDetailCode = detailCodeForRemoteStatus(effectiveStatus)
            val existing = localById[normalizedId]
            val deleting = isDeletingFn(normalizedId) || (normalizedId != entry.id && isDeletingFn(entry.id))
            if (existing != null) {
                if (existing.sourceId != Recording.NAS_SHARED_SOURCE_ID) continue
                if (existing.status == Recording.DELETING || deleting || isDeletingFn(existing.id)) continue
                if (isActivelyRecordingFn(existing.id) || isActivelyRecordingFn(normalizedId)) continue
                if (existing.status in TERMINAL_STATUSES && entry.status == Recording.ACTIVE) continue
                val effectiveTargetId = smbTargetId ?: existing.smbTargetId
                val nextTitle = entry.title.ifBlank { existing.title }
                val nextAdMarkers = entry.adMarkersJson ?: existing.adMarkersJson
                val nextFailoverCount = maxOf(existing.failoverCount, entry.failoverCount)
                val nextOriginDevice = entry.originDevice.takeIf { it.isNotBlank() } ?: existing.originDevice
                val nextContentRating = entry.contentRating.trim().ifEmpty { existing.contentRating }
                val changed = existing.title != nextTitle ||
                    existing.status != effectiveStatus ||
                    existing.endMs != entry.endMs ||
                    existing.adMarkersJson != nextAdMarkers ||
                    existing.smbRelativePath != relPath ||
                    existing.smbTargetId != effectiveTargetId ||
                    existing.detailCode != nextDetailCode ||
                    existing.failoverCount != nextFailoverCount ||
                    existing.originDevice != nextOriginDevice ||
                    existing.contentRating != nextContentRating
                if (changed) {
                    out.add(
                        existing.copy(
                            title = nextTitle,
                            endMs = entry.endMs,
                            status = effectiveStatus,
                            detailCode = nextDetailCode,
                            smbRelativePath = relPath,
                            smbTargetId = effectiveTargetId,
                            adMarkersJson = nextAdMarkers,
                            failoverCount = nextFailoverCount,
                            originDevice = nextOriginDevice,
                            contentRating = nextContentRating,
                        ),
                    )
                }
            } else if (relPath.lowercase() !in localSmbPaths && !deleting) {
                out.add(
                    Recording(
                        id = normalizedId,
                        channelId = "${Recording.NAS_SHARED_SOURCE_ID}:$normalizedId",
                        sourceId = Recording.NAS_SHARED_SOURCE_ID,
                        channelTitle = entry.channelTitle.ifBlank { "Shared NAS DVR" },
                        groupKey = entry.groupKey,
                        feedKey = entry.feedKey,
                        title = entry.title.ifBlank { entry.fileName.removeSuffix(".ts") },
                        startMs = entry.startMs,
                        endMs = entry.endMs,
                        status = effectiveStatus,
                        detail = "",
                        prePaddingMinutes = entry.prePaddingMinutes,
                        postPaddingMinutes = entry.postPaddingMinutes,
                        detailCode = nextDetailCode,
                        smbRelativePath = relPath,
                        smbTargetId = smbTargetId,
                        adMarkersJson = entry.adMarkersJson,
                        failoverCount = entry.failoverCount,
                        originDevice = entry.originDevice.takeIf { it.isNotBlank() } ?: "NAS",
                        contentRating = entry.contentRating.trim(),
                    ),
                )
            }
        }
        return out
    }
}
