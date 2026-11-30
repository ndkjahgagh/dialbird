package com.dialbird.app.recording

import android.os.Build
import com.dialbird.app.data.config.SmbDvrConfig
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.util.Locale
import java.util.UUID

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
 * zero provider stream URLs) so any TV on the same LAN configured with the same SMB folder can
 * browse, Chase-Play, stream, or delete household recordings.
 */
object SmbSharedDvrIndex {
    const val INDEX_FILE_NAME = "dialbird-dvr-index.json"
    private const val LOCK_FILE_NAME = ".dialbird-dvr-index.lock"
    private const val MAX_INDEX_ENTRIES = 500
    internal const val STALE_ACTIVE_GRACE_MS = 30L * 60_000L
    private val processLock = Any()
    private val SAFE_FILENAME_RE = Regex("""^[A-Za-z0-9._\- ()]{1,140}\.ts$""", RegexOption.IGNORE_CASE)
    private val SYNCABLE_STATUSES = setOf(Recording.ACTIVE, Recording.COMPLETE, Recording.PARTIAL)
    private val TERMINAL_STATUSES = setOf(Recording.COMPLETE, Recording.PARTIAL, Recording.FAILED, Recording.SKIPPED)
    private val json = Json {
        ignoreUnknownKeys = true
        prettyPrint = true
        encodeDefaults = true
    }

    fun localDeviceLabel(): String {
        val model = runCatching { Build.MODEL.orEmpty().trim() }.getOrDefault("")
        val brand = runCatching { Build.BRAND.orEmpty().trim() }.getOrDefault("")
        return when {
            model.isNotEmpty() && brand.isNotEmpty() && !model.startsWith(brand, ignoreCase = true) ->
                "$brand $model".take(40)
            model.isNotEmpty() -> model.take(40)
            else -> "Dialbird TV"
        }
    }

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

    fun encodeIndex(index: SharedNasDvrIndex): String = json.encodeToString(index)

    fun readIndex(config: SmbDvrConfig): SharedNasDvrIndex? {
        if (!config.isConfigured || !SmbRecordingStorage.isAllowedLanSmbHost(config.host)) return null
        val path = indexRelativePath(config) ?: return null
        val text = (SmbRecordingStorage.readTextFileResult(config, path) as? SmbTextReadResult.Found)?.text ?: return null
        return decodeIndex(text)
    }

    /**
     * Pure merge helper used by [publishRecording] — aborting on [SmbTextReadResult.ReadError]
     * or corrupt JSON so a transient NAS read error can never wipe the household index.
     */
    internal fun mergeEntrySafely(
        readResult: SmbTextReadResult,
        entry: SharedNasRecordingEntry,
        nowMs: Long,
    ): SharedNasDvrIndex? {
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
        val merged = (existing.entries.filterNot { it.id == entry.id } + entry)
            .sortedByDescending { it.startMs }
            .take(MAX_INDEX_ENTRIES)
        return SharedNasDvrIndex(version = 1, updatedAtMs = nowMs, entries = merged)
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
        val nowMs = System.currentTimeMillis()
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
        )
        return synchronized(processLock) {
            SmbRecordingStorage.withExclusiveIndexLock(config, lockPath) { share ->
                val readRes = SmbRecordingStorage.readTextFileResult(share, path)
                val updated = mergeEntrySafely(readRes, entry, nowMs) ?: return@withExclusiveIndexLock false
                SmbRecordingStorage.writeTextFileAtomic(
                    share = share,
                    cleanPath = path,
                    content = encodeIndex(updated),
                )
            } ?: false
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
        return synchronized(processLock) {
            SmbRecordingStorage.withExclusiveIndexLock(config, lockPath) { share ->
                val readRes = SmbRecordingStorage.readTextFileResult(share, path)
                val existing = when (readRes) {
                    is SmbTextReadResult.NotFound -> return@withExclusiveIndexLock true
                    is SmbTextReadResult.ReadError -> return@withExclusiveIndexLock false
                    is SmbTextReadResult.Found -> {
                        if (readRes.text.isBlank()) return@withExclusiveIndexLock true
                        decodeIndex(readRes.text) ?: return@withExclusiveIndexLock false
                    }
                }
                val filtered = existing.entries.filterNot { it.id == recordingId }
                if (filtered.size == existing.entries.size) return@withExclusiveIndexLock true
                SmbRecordingStorage.writeTextFileAtomic(
                    share = share,
                    cleanPath = path,
                    content = encodeIndex(SharedNasDvrIndex(version = 1, updatedAtMs = System.currentTimeMillis(), entries = filtered)),
                )
            } ?: false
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
        nowMs: Long = System.currentTimeMillis(),
    ): List<Recording> {
        val cleanSubdir = SmbRecordingStorage.sanitizeSubdir(subdir) ?: return emptyList()
        val localById = localRecordings.associateBy { it.id }
        val localSmbPaths = localRecordings
            .filter { smbTargetId == null || it.smbTargetId == smbTargetId }
            .mapNotNull { it.smbRelativePath?.lowercase(Locale.ROOT) }
            .toHashSet()
        val out = ArrayList<Recording>()
        for (entry in index.entries) {
            val validUuid = runCatching { UUID.fromString(entry.id).toString() == entry.id }.getOrDefault(false)
            if (!validUuid) continue
            if (!isSafeRecordingFileName(entry.fileName)) continue
            if (entry.status !in SYNCABLE_STATUSES) continue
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
            val existing = localById[entry.id]
            if (existing != null) {
                // Locally owned recordings are authoritative; never let a stale NAS manifest regress them.
                if (existing.sourceId != Recording.NAS_SHARED_SOURCE_ID) continue
                if (existing.status == Recording.DELETING || RecordingScheduler.isDeleting(existing.id)) continue
                if (RecordingService.isRunning(existing.id)) continue
                // Terminal peer rows never regress back to ACTIVE (including stale ACTIVE zombie entries).
                if (existing.status in TERMINAL_STATUSES && entry.status == Recording.ACTIVE) continue
                val effectiveTargetId = smbTargetId ?: existing.smbTargetId
                val changed = existing.status != effectiveStatus ||
                    existing.endMs != entry.endMs ||
                    existing.adMarkersJson != entry.adMarkersJson ||
                    existing.smbRelativePath != relPath ||
                    existing.smbTargetId != effectiveTargetId ||
                    existing.detailCode != nextDetailCode
                if (changed) {
                    out.add(
                        existing.copy(
                            title = entry.title.ifBlank { existing.title },
                            endMs = entry.endMs,
                            status = effectiveStatus,
                            detailCode = nextDetailCode,
                            smbRelativePath = relPath,
                            smbTargetId = effectiveTargetId,
                            adMarkersJson = entry.adMarkersJson ?: existing.adMarkersJson,
                            failoverCount = maxOf(existing.failoverCount, entry.failoverCount),
                            originDevice = entry.originDevice.takeIf { it.isNotBlank() } ?: existing.originDevice,
                        )
                    )
                }
            } else if (relPath.lowercase(Locale.ROOT) !in localSmbPaths && !RecordingScheduler.isDeleting(entry.id)) {
                out.add(
                    Recording(
                        id = entry.id,
                        channelId = "${Recording.NAS_SHARED_SOURCE_ID}:${entry.id}",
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
                    )
                )
            }
        }
        return out
    }
}
