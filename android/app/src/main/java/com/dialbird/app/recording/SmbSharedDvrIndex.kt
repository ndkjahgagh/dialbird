package com.dialbird.app.recording

import android.os.Build
import com.dialbird.app.data.config.SmbDvrConfig
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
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
    private const val MAX_INDEX_ENTRIES = 500
    private val SAFE_FILENAME_RE = Regex("""^[A-Za-z0-9._\- ()]{1,140}\.ts$""", RegexOption.IGNORE_CASE)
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

    fun indexRelativePath(config: SmbDvrConfig): String? {
        val sub = SmbRecordingStorage.sanitizeSubdir(config.subdir) ?: return null
        return if (sub.isEmpty()) INDEX_FILE_NAME else "$sub\\$INDEX_FILE_NAME"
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
        val text = SmbRecordingStorage.readTextFile(config, path) ?: return null
        return decodeIndex(text)
    }

    fun publishRecording(
        config: SmbDvrConfig,
        recording: Recording,
        deviceLabel: String = localDeviceLabel(),
    ): Boolean {
        if (!config.isConfigured || !SmbRecordingStorage.isAllowedLanSmbHost(config.host)) return false
        val fileName = extractFileName(recording.smbRelativePath) ?: return false
        val path = indexRelativePath(config) ?: return false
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
        val existing = readIndex(config) ?: SharedNasDvrIndex(updatedAtMs = nowMs)
        val merged = (existing.entries.filterNot { it.id == entry.id } + entry)
            .sortedByDescending { it.startMs }
            .take(MAX_INDEX_ENTRIES)
        return SmbRecordingStorage.writeTextFileAtomic(
            config = config,
            relativePath = path,
            content = encodeIndex(SharedNasDvrIndex(version = 1, updatedAtMs = nowMs, entries = merged)),
        )
    }

    fun removeRecording(config: SmbDvrConfig, recordingId: String): Boolean {
        if (!config.isConfigured || !SmbRecordingStorage.isAllowedLanSmbHost(config.host)) return false
        val path = indexRelativePath(config) ?: return false
        val existing = readIndex(config) ?: return true
        val filtered = existing.entries.filterNot { it.id == recordingId }
        if (filtered.size == existing.entries.size) return true
        return SmbRecordingStorage.writeTextFileAtomic(
            config = config,
            relativePath = path,
            content = encodeIndex(SharedNasDvrIndex(version = 1, updatedAtMs = System.currentTimeMillis(), entries = filtered)),
        )
    }

    /**
     * Pure merge planner: turns sanitized remote NAS entries into local [Recording] rows to upsert,
     * never overwriting a recording actively capturing on this device and strictly rebuilding each
     * `smbRelativePath` within [subdir].
     */
    fun planRemoteUpserts(
        localRecordings: List<Recording>,
        index: SharedNasDvrIndex,
        subdir: String,
    ): List<Recording> {
        val cleanSubdir = SmbRecordingStorage.sanitizeSubdir(subdir) ?: return emptyList()
        val localById = localRecordings.associateBy { it.id }
        val localSmbPaths = localRecordings.mapNotNull { it.smbRelativePath?.lowercase() }.toHashSet()
        val out = ArrayList<Recording>()
        for (entry in index.entries) {
            val validUuid = runCatching { UUID.fromString(entry.id).toString() == entry.id }.getOrDefault(false)
            if (!validUuid) continue
            if (!isSafeRecordingFileName(entry.fileName)) continue
            if (entry.status !in setOf(Recording.ACTIVE, Recording.COMPLETE, Recording.PARTIAL)) continue
            val relPath = if (cleanSubdir.isEmpty()) entry.fileName else "$cleanSubdir\\${entry.fileName}"
            val existing = localById[entry.id]
            if (existing != null) {
                if (RecordingService.isRunning(existing.id)) continue
                val changed = existing.status != entry.status ||
                    existing.endMs != entry.endMs ||
                    existing.adMarkersJson != entry.adMarkersJson ||
                    existing.smbRelativePath != relPath
                if (changed) {
                    out.add(
                        existing.copy(
                            title = entry.title.ifBlank { existing.title },
                            endMs = entry.endMs,
                            status = entry.status,
                            smbRelativePath = relPath,
                            adMarkersJson = entry.adMarkersJson ?: existing.adMarkersJson,
                            failoverCount = maxOf(existing.failoverCount, entry.failoverCount),
                            originDevice = entry.originDevice.takeIf { it.isNotBlank() } ?: existing.originDevice,
                        )
                    )
                }
            } else if (relPath.lowercase() !in localSmbPaths) {
                out.add(
                    Recording(
                        id = entry.id,
                        channelId = "nas_shared:${entry.id}",
                        sourceId = "nas_shared",
                        channelTitle = entry.channelTitle.ifBlank { "Shared NAS DVR" },
                        groupKey = entry.groupKey,
                        feedKey = entry.feedKey,
                        title = entry.title.ifBlank { entry.fileName.removeSuffix(".ts") },
                        startMs = entry.startMs,
                        endMs = entry.endMs,
                        status = entry.status,
                        detail = "",
                        prePaddingMinutes = entry.prePaddingMinutes,
                        postPaddingMinutes = entry.postPaddingMinutes,
                        detailCode = if (entry.status == Recording.ACTIVE) RecordingDetailCodes.ACTIVE else RecordingDetailCodes.COMPLETED,
                        smbRelativePath = relPath,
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
