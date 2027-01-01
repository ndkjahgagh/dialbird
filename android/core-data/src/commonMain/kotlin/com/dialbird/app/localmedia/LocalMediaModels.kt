package com.dialbird.app.localmedia

import com.dialbird.app.data.db.LocalMediaAssetEntity
import com.dialbird.app.data.db.LocalMediaEditionEntity
import com.dialbird.app.data.db.LocalMediaProgressEntity
import com.dialbird.app.data.db.LocalMediaRootEntity
import com.dialbird.app.data.db.LocalMediaTrackEntity
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** Access scope granted by the user for a local media root (G01). */
enum class LocalRootScope {
    DIRECTORY,
    SINGLE_FILE,
    ;

    companion object {
        fun fromString(raw: String?): LocalRootScope =
            entries.firstOrNull { it.name.equals(raw?.trim(), ignoreCase = true) } ?: DIRECTORY
    }
}

/** Current OS permission / mount status observed when probing a local media root (G01). */
enum class LocalPermissionStatus {
    GRANTED,
    DISCONNECTED,
    REVOKED,
    ;

    companion object {
        fun fromString(raw: String?): LocalPermissionStatus =
            entries.firstOrNull { it.name.equals(raw?.trim(), ignoreCase = true) } ?: DISCONNECTED
    }
}

/** Availability state for an indexed local asset or edition (G01). */
enum class LocalAssetAvailability {
    AVAILABLE,
    DISCONNECTED,
    MISSING,
    AMBIGUOUS,
    ;

    companion object {
        fun fromString(raw: String?): LocalAssetAvailability =
            entries.firstOrNull { it.name.equals(raw?.trim(), ignoreCase = true) } ?: MISSING
    }
}

/** Indexed media asset category inside a local library root (G01). */
enum class LocalMediaKind {
    VIDEO,
    SUBTITLE,
    ;

    companion object {
        fun fromString(raw: String?): LocalMediaKind =
            entries.firstOrNull { it.name.equals(raw?.trim(), ignoreCase = true) } ?: VIDEO
    }
}

/** Single filesystem entry yielded by a platform local-media adapter during scanning or single-file inspection. */
data class LocalMediaFsEntry(
    val providerFileId: String = "",
    val relativePath: String,
    val fileName: String,
    val isDirectory: Boolean = false,
    val sizeBytes: Long = 0L,
    val modifiedEpochMs: Long = 0L,
    val mimeType: String = "",
    val accessible: Boolean = true,
    val inaccessibleReason: String = "",
)

/** Result of probing a registered root before scanning or playback. */
data class LocalRootProbeResult(
    val permissionStatus: LocalPermissionStatus,
    val volumeId: String = "",
    val displayName: String = "",
)

/** A child directory or file skipped during a scan without aborting indexing. */
data class LocalSkippedEntry(
    val relativePath: String,
    val reason: String,
)

/** Live and terminal scan status emitted by [LocalMediaScanner]. */
data class LocalMediaScanProgress(
    val rootId: String,
    val isRunning: Boolean = false,
    val scannedCount: Int = 0,
    val videoCount: Int = 0,
    val subtitleCount: Int = 0,
    val skippedCount: Int = 0,
    val skippedEntries: List<LocalSkippedEntry> = emptyList(),
    val isCanceled: Boolean = false,
    val completed: Boolean = false,
    val errorMessage: String? = null,
    val volumeMismatch: Boolean = false,
)

/** Hydrated playable local edition joined with its root, ordered parts, tracks, profile progress, and external IDs. */
data class LocalMediaEditionWithDetails(
    val root: LocalMediaRootEntity,
    val edition: LocalMediaEditionEntity,
    val parts: List<LocalMediaAssetEntity>,
    val tracks: List<LocalMediaTrackEntity>,
    val progress: LocalMediaProgressEntity?,
    val externalIds: Map<String, String> = emptyMap(),
)

private val localMediaExternalIdJson = Json { ignoreUnknownKeys = true; isLenient = false }

/**
 * Deterministically encodes external metadata IDs (e.g. `imdb`, `tmdb`, `tvdb`) into a canonical
 * JSON object string for [LocalMediaEditionEntity.externalIdsJson], or `""` when empty (G02).
 */
fun encodeExternalIdsJson(externalIds: Map<String, String>): String {
    if (externalIds.isEmpty()) return ""
    val normalized = LinkedHashMap<String, String>()
    for ((rawKey, rawVal) in externalIds.entries.sortedWith(
        compareBy<Map.Entry<String, String>>({ it.key.trim().lowercase() }, { it.key }, { it.value }),
    )) {
        val key = rawKey.trim().lowercase()
        val trimmedVal = rawVal.trim()
        if (key.isEmpty() || trimmedVal.isEmpty()) continue
        normalized[key] = if (key == "imdb") trimmedVal.lowercase() else trimmedVal
    }
    if (normalized.isEmpty()) return ""
    return buildJsonObject {
        for ((k, v) in normalized) {
            put(k, v)
        }
    }.toString()
}

/**
 * Decodes [LocalMediaEditionEntity.externalIdsJson] into a normalized map of provider key to ID value (G02).
 * Returns an empty map for blank, empty-object, or malformed JSON values; ignores non-string primitives.
 */
fun decodeExternalIdsJson(raw: String): Map<String, String> {
    val trimmed = raw.trim()
    if (trimmed.isEmpty() || trimmed == "{}") return emptyMap()
    val obj = runCatching { localMediaExternalIdJson.parseToJsonElement(trimmed) as? JsonObject }.getOrNull()
        ?: return emptyMap()
    if (obj.isEmpty()) return emptyMap()
    val out = LinkedHashMap<String, String>(obj.size)
    for ((rawKey, elem) in obj.entries.sortedWith(
        compareBy<Map.Entry<String, kotlinx.serialization.json.JsonElement>>({ it.key.trim().lowercase() }, { it.key }),
    )) {
        val prim = elem as? JsonPrimitive ?: continue
        if (prim is JsonNull || !prim.isString) continue
        val key = rawKey.trim().lowercase()
        val value = prim.content.trim()
        if (key.isEmpty() || value.isEmpty()) continue
        out[key] = if (key == "imdb") value.lowercase() else value
    }
    return out
}

/**
 * Returns true when [storedVolumeId] is non-blank and [probedVolumeId] either fails to report a
 * volume identity (fail-closed) or identifies a different volume (case-insensitive after trim) (G01).
 */
internal fun isVolumeMismatch(storedVolumeId: String, probedVolumeId: String): Boolean {
    val stored = storedVolumeId.trim()
    val probed = probedVolumeId.trim()
    if (stored.isEmpty()) return false
    if (probed.isEmpty()) return true
    return !probed.equals(stored, ignoreCase = true)
}

/** Validated, read-only local playback open request ready for platform players. */
data class LocalMediaOpenRequest(
    val rootId: String,
    val editionId: String,
    val partAssetIds: List<String>,
    val partAccessRefs: List<String>,
    val title: String,
    val cutLabel: String,
    val externalSubtitles: List<LocalMediaTrackEntity>,
    val resumePartAssetId: String,
    val resumePartPositionMs: Long,
    val durationMs: Long,
)

/** Pure-Kotlin path utilities shared across Android, Desktop, and Apple Native targets. */
internal object LocalMediaPathUtils {
    /** Normalizes relative paths to forward-slash form without leading `./` or `/` or trailing `/`. */
    fun normalizeRelativePath(raw: String): String {
        val replaced = raw.trim().replace('\\', '/')
        if (replaced.isEmpty()) return ""
        val segments = ArrayList<String>()
        for (part in replaced.split('/')) {
            if (part.isEmpty() || part == ".") continue
            segments.add(part)
        }
        return segments.joinToString("/")
    }

    /** Returns the normalized parent directory of [relativePath], or `""` when at the root. */
    fun parentDirectoryOf(relativePath: String): String {
        val norm = normalizeRelativePath(relativePath)
        val slash = norm.lastIndexOf('/')
        return if (slash < 0) "" else norm.substring(0, slash)
    }

    /** Returns the trailing filename component of [relativePath]. */
    fun fileNameOf(relativePath: String): String {
        val norm = normalizeRelativePath(relativePath)
        val slash = norm.lastIndexOf('/')
        return if (slash < 0) norm else norm.substring(slash + 1)
    }

    /** Extracts lowercase file extension without leading dot, returning `""` for dotfiles or extensionless names. */
    fun extensionOf(fileName: String): String {
        val trimmed = fileName.trim()
        if (trimmed.isEmpty() || trimmed.startsWith(".")) return ""
        val dot = trimmed.lastIndexOf('.')
        if (dot <= 0 || dot == trimmed.lastIndex) return ""
        return trimmed.substring(dot + 1).lowercase()
    }

    /** Extracts filename without its final extension, returning `""` for hidden dotfiles. */
    fun stemOf(fileName: String): String {
        val trimmed = fileName.trim()
        if (trimmed.isEmpty() || trimmed.startsWith(".")) return ""
        val dot = trimmed.lastIndexOf('.')
        return if (dot <= 0) trimmed else trimmed.substring(0, dot)
    }

    /** Collapses non-alphanumeric separator runs into single spaces and lowercases for matching. */
    fun normalizeMatchKey(text: String): String {
        if (text.isBlank()) return ""
        val sb = StringBuilder(text.length)
        var pendingSpace = false
        for (c in text) {
            if (c.isLetterOrDigit()) {
                if (pendingSpace && sb.isNotEmpty()) sb.append(' ')
                sb.append(c.lowercaseChar())
                pendingSpace = false
            } else {
                pendingSpace = true
            }
        }
        return sb.toString()
    }
}
