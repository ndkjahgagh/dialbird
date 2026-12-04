package com.dialbird.app.recording

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import com.dialbird.app.data.config.CredentialStore
import java.io.File
import java.io.OutputStream
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.UUID

sealed class SafDeleteResult {
    data object Deleted : SafDeleteResult()
    data object NotFound : SafDeleteResult()
    data class Failed(val reason: String) : SafDeleteResult()
}

object RecordingStorage {
    const val PREFS_NAME = "dialbird_prefs"
    const val PREF_DVR_SAF_TREE_URI = "dvr_saf_tree_uri"
    const val CHASE_PLAY_MIN_BYTES = 256L * 1024L
    const val MIN_VALID_TS_BYTES = 188L
    private const val TS_MIME_TYPE = "video/mp2t"

    private val fileTimestampFormat: DateTimeFormatter =
        DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss", Locale.ROOT).withZone(ZoneOffset.UTC)
    private val unsafeFilenameChars = Regex("""[\\/:*?"<>|\u0000-\u001F]+""")

    fun readSafTreeUri(context: Context): Uri? {
        val raw = runCatching {
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .getString(PREF_DVR_SAF_TREE_URI, null)
        }.getOrNull()?.trim()
        if (raw.isNullOrEmpty()) return null
        val uri = runCatching { Uri.parse(raw) }.getOrNull() ?: return null
        return uri.takeIf { it.scheme.equals("content", ignoreCase = true) }
    }

    fun saveSafTreeUri(context: Context, treeUri: Uri?) {
        runCatching {
            val editor = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
            if (treeUri == null) editor.remove(PREF_DVR_SAF_TREE_URI)
            else editor.putString(PREF_DVR_SAF_TREE_URI, treeUri.toString())
            editor.apply()
        }
    }

    fun persistSafTreeUri(context: Context, treeUri: Uri): Boolean {
        val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        val taken = runCatching {
            context.contentResolver.takePersistableUriPermission(treeUri, flags)
            true
        }.getOrDefault(false)
        if (!taken) return false
        saveSafTreeUri(context, treeUri)
        return true
    }

    fun clearSafTreeUri(context: Context) {
        val existing = readSafTreeUri(context)
        if (existing != null) {
            runCatching {
                val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                context.contentResolver.releasePersistableUriPermission(existing, flags)
            }
        }
        saveSafTreeUri(context, null)
    }

    fun hasWritableSafTree(context: Context): Boolean {
        val treeUri = readSafTreeUri(context) ?: return false
        return isSafTreeWritable(context, treeUri)
    }

    fun isSafTreeWritable(context: Context, treeUri: Uri): Boolean {
        val persisted = runCatching { context.contentResolver.persistedUriPermissions }.getOrNull().orEmpty()
        val hasGrant = persisted.any { it.uri == treeUri && it.isReadPermission && it.isWritePermission }
        if (!hasGrant) return false
        return runCatching {
            val treeDocId = DocumentsContract.getTreeDocumentId(treeUri)
            val docUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, treeDocId)
            context.contentResolver.query(
                docUri,
                arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_FLAGS),
                null,
                null,
                null,
            )?.use { cursor ->
                if (!cursor.moveToFirst()) return@use false
                val flagsIndex = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_FLAGS)
                if (flagsIndex < 0 || cursor.isNull(flagsIndex)) true
                else (cursor.getInt(flagsIndex) and DocumentsContract.Document.FLAG_DIR_SUPPORTS_CREATE) != 0
            } ?: false
        }.getOrDefault(false)
    }

    fun buildSafFileName(recording: Recording): String {
        val cleanTitle = SmbRecordingStorage.sanitizeAsciiFileComponent(
            raw = recording.title,
            maxLen = 56,
            fallback = "recording",
        )
        val stamp = fileTimestampFormat.format(Instant.ofEpochMilli(recording.startMs.coerceAtLeast(0L)))
        val shortId = recording.id.take(8)
        return "Dialbird_${cleanTitle}_${stamp}_${shortId}.ts"
    }

    fun createSafTsDocument(context: Context, treeUri: Uri, displayName: String): Uri? {
        if (!isSafTreeWritable(context, treeUri)) return null
        val stripped = displayName.trim().removeSuffix(".ts").removeSuffix(".TS")
        val safeName = SmbRecordingStorage.sanitizeAsciiFileComponent(
            raw = stripped,
            maxLen = 120,
            fallback = "recording_${System.currentTimeMillis()}",
        ) + ".ts"
        return runCatching {
            val treeDocId = DocumentsContract.getTreeDocumentId(treeUri)
            val parentDocUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, treeDocId)
            DocumentsContract.createDocument(context.contentResolver, parentDocUri, TS_MIME_TYPE, safeName)
        }.getOrNull()
    }

    fun openSafOutputStream(context: Context, documentUri: Uri, mode: String = "w"): OutputStream? {
        return runCatching {
            context.contentResolver.openOutputStream(documentUri, mode)
        }.getOrNull()
    }

    /**
     * Returns the readable byte size for a SAF document URI, `-1L` if readable with unknown size,
     * or `null` if the URI is unreachable, revoked, deleted, or on a detached drive.
     */
    fun safDocumentByteSize(context: Context, uri: Uri): Long? {
        return runCatching {
            var queriedSize: Long? = null
            context.contentResolver.query(
                uri,
                arrayOf(OpenableColumns.SIZE),
                null,
                null,
                null,
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val idx = cursor.getColumnIndex(OpenableColumns.SIZE)
                    if (idx >= 0 && !cursor.isNull(idx)) {
                        queriedSize = cursor.getLong(idx)
                    }
                }
            }
            val pfd = context.contentResolver.openFileDescriptor(uri, "r") ?: return@runCatching null
            pfd.use { descriptor ->
                val statSize = descriptor.statSize
                when {
                    statSize >= 0L -> maxOf(statSize, queriedSize ?: 0L)
                    queriedSize != null && queriedSize!! >= 0L -> queriedSize!!
                    else -> -1L
                }
            }
        }.getOrNull()
    }

    fun isSafDocumentReadable(context: Context, uriString: String?): Boolean {
        if (uriString.isNullOrBlank()) return false
        val uri = runCatching { Uri.parse(uriString) }.getOrNull() ?: return false
        val size = safDocumentByteSize(context, uri) ?: return false
        return size != 0L
    }

    private enum class SafProbeState { EXISTS, DEFINITELY_MISSING, INDETERMINATE }

    private fun probeSafDocument(context: Context, uri: Uri): SafProbeState {
        return try {
            val cursor = context.contentResolver.query(
                uri,
                arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID),
                null,
                null,
                null,
            ) ?: return SafProbeState.INDETERMINATE
            cursor.use { c ->
                if (c.moveToFirst()) SafProbeState.EXISTS else SafProbeState.DEFINITELY_MISSING
            }
        } catch (_: java.io.FileNotFoundException) {
            if (DocumentsContract.isDocumentUri(context, uri)) SafProbeState.DEFINITELY_MISSING
            else SafProbeState.INDETERMINATE
        } catch (_: SecurityException) {
            SafProbeState.INDETERMINATE
        } catch (_: Exception) {
            SafProbeState.INDETERMINATE
        }
    }

    fun deleteSafDocumentResult(context: Context, uriString: String?): SafDeleteResult {
        if (uriString.isNullOrBlank()) return SafDeleteResult.NotFound
        val uri = runCatching { Uri.parse(uriString) }.getOrNull()
            ?: return SafDeleteResult.Failed("invalid_uri")
        val deleteError = try {
            if (DocumentsContract.deleteDocument(context.contentResolver, uri)) {
                return SafDeleteResult.Deleted
            }
            null
        } catch (e: java.io.FileNotFoundException) {
            return SafDeleteResult.NotFound
        } catch (e: SecurityException) {
            return SafDeleteResult.Failed("permission_denied")
        } catch (e: Exception) {
            e
        }
        // Only classify as NotFound on an authoritative missing-document result for this exact URI;
        // unavailable USB drives or provider I/O failures must stay Failed for force-remove prompt.
        if (probeSafDocument(context, uri) == SafProbeState.DEFINITELY_MISSING) {
            return SafDeleteResult.NotFound
        }
        return SafDeleteResult.Failed(deleteError?.javaClass?.simpleName ?: "delete_returned_false")
    }

    fun deleteSafDocument(context: Context, uriString: String?): Boolean =
        deleteSafDocumentResult(context, uriString) is SafDeleteResult.Deleted

    fun describeConfiguredTree(context: Context): String? {
        val treeUri = readSafTreeUri(context) ?: return null
        return runCatching {
            val treeDocId = DocumentsContract.getTreeDocumentId(treeUri)
            val docUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, treeDocId)
            context.contentResolver.query(
                docUri,
                arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME),
                null,
                null,
                null,
            )?.use { cursor ->
                if (cursor.moveToFirst() && !cursor.isNull(0)) cursor.getString(0) else null
            } ?: treeDocId
        }.getOrNull()?.takeIf { it.isNotBlank() }
    }
}

fun Recording.directory(context: Context): File {
        require(UUID.fromString(id).toString() == id)
        return File(context.noBackupFilesDir, "recordings/$id")
    }

fun Recording.media(context: Context): File? = mediaParts(context).firstOrNull()

    // Each restarted writer owns a fresh directory. This also preserves HLS playlists and
    // segment numbers that were committed by the previous process.
fun Recording.newCaptureDirectory(context: Context): File {
        val dir = directory(context)
        if (dir.listFiles().isNullOrEmpty()) return dir
        val next = (sessions(dir).lastOrNull()?.first ?: 0) + 1
        return File(dir, "session-$next")
    }

fun Recording.mediaParts(context: Context): List<File> {
        val dir = directory(context)
        return (listOf(dir) + sessions(dir).map { it.second }).flatMap(::partFiles)
    }

fun Recording.bufferedBytes(context: Context): Long {
        val activeBytes = if (status == Recording.ACTIVE) RecordingService.activeBytesWritten(id) else 0L
        val smbRel = smbRelativePath?.takeIf { it.isNotBlank() }
        if (smbRel != null) {
            if (status == Recording.ACTIVE && activeBytes > 0L) return activeBytes
            val smbCfg = runCatching { CredentialStore.getInstance(context).getSmbDvrConfig() }.getOrNull()
            val smbSize = smbCfg?.takeIf(::matchesSmbConfig)?.let { SmbRecordingStorage.recordingByteSize(it, smbRel) }
            if (smbSize != null && smbSize >= 0L) {
                return maxOf(smbSize, activeBytes)
            }
        }
        val safRaw = safDocumentUri?.takeIf { it.isNotBlank() }
        if (safRaw != null) {
            val uri = runCatching { Uri.parse(safRaw) }.getOrNull()
            val safSize = uri?.let { RecordingStorage.safDocumentByteSize(context, it) }
            if (safSize != null && safSize >= 0L) {
                return maxOf(safSize, activeBytes)
            }
        }
        return maxOf(internalMediaBytes(context), activeBytes)
    }

fun Recording.isChasePlayReady(context: Context): Boolean {
        if (status != Recording.ACTIVE) return false
        return resolvePlaybackUri(context) != null
    }

fun Recording.hasSavedMedia(context: Context): Boolean {
        val smbRel = smbRelativePath?.takeIf { it.isNotBlank() }
        if (smbRel != null) {
            if (RecordingService.activeBytesWritten(id) >= RecordingStorage.MIN_VALID_TS_BYTES) {
                return true
            }
            val smbCfg = runCatching { CredentialStore.getInstance(context).getSmbDvrConfig() }.getOrNull()
            if (smbCfg != null && matchesSmbConfig(smbCfg)) {
                when (val res = SmbRecordingStorage.recordingSizeResult(smbCfg, smbRel)) {
                    is SmbSizeResult.Found -> if (res.bytes >= RecordingStorage.MIN_VALID_TS_BYTES) return true
                    is SmbSizeResult.Unreachable -> {
                        // Never assume an unreachable NAS deleted saved media for an existing recording.
                        if (status == Recording.COMPLETE || status == Recording.PARTIAL || status == Recording.ACTIVE) return true
                    }
                    is SmbSizeResult.NotFound -> Unit
                }
            }
        }
        val safRaw = safDocumentUri?.takeIf { it.isNotBlank() }
        if (safRaw != null) {
            val uri = runCatching { Uri.parse(safRaw) }.getOrNull()
            if (uri != null) {
                val size = RecordingStorage.safDocumentByteSize(context, uri)
                if (size != null && (size >= RecordingStorage.MIN_VALID_TS_BYTES || size < 0L)) {
                    return true
                }
            }
        }
        return media(context) != null
    }

fun Recording.resolvePlaybackUris(context: Context): List<Uri> {
        val minBytes = if (status == Recording.ACTIVE) Recording.CHASE_PLAY_MIN_BYTES else RecordingStorage.MIN_VALID_TS_BYTES
        val activeBytes = if (status == Recording.ACTIVE) RecordingService.activeBytesWritten(id) else 0L
        val internalParts = mediaParts(context).filter { it.isFile && it.length() > 0L }
        val internalUris = internalParts.map { Uri.fromFile(it) }

        var primaryExternalUri: Uri? = null
        val smbRel = smbRelativePath?.takeIf { it.isNotBlank() }
        if (smbRel != null) {
            val smbUri = SmbRecordingStorage.buildSmbUri(smbRel)
            if (smbUri != null) {
                val smbCfg = runCatching { CredentialStore.getInstance(context).getSmbDvrConfig() }.getOrNull()
                    ?.takeIf(::matchesSmbConfig)
                if (smbCfg != null) {
                    if (status == Recording.ACTIVE) {
                        if (internalParts.isEmpty()) {
                            val smbSize = if (activeBytes >= minBytes) activeBytes
                            else SmbRecordingStorage.recordingByteSize(smbCfg, smbRel) ?: 0L
                            if (smbSize >= minBytes) primaryExternalUri = smbUri
                        } else {
                            val smbSize = SmbRecordingStorage.recordingByteSize(smbCfg, smbRel) ?: 0L
                            if (smbSize >= RecordingStorage.MIN_VALID_TS_BYTES &&
                                maxOf(smbSize + internalMediaBytes(context), activeBytes) >= minBytes
                            ) {
                                primaryExternalUri = smbUri
                            }
                        }
                    } else {
                        val smbSize = SmbRecordingStorage.recordingByteSize(smbCfg, smbRel)
                        if (smbSize != null && smbSize >= RecordingStorage.MIN_VALID_TS_BYTES) {
                            primaryExternalUri = smbUri
                        }
                    }
                }
            }
        }
        if (primaryExternalUri == null) {
            val safRaw = safDocumentUri?.takeIf { it.isNotBlank() }
            if (safRaw != null) {
                val uri = runCatching { Uri.parse(safRaw) }.getOrNull()
                if (uri != null) {
                    val size = RecordingStorage.safDocumentByteSize(context, uri)
                    if (size != null) {
                        val ready = when {
                            status == Recording.ACTIVE -> {
                                if (size >= 0L) {
                                    if (internalParts.isEmpty()) size >= minBytes
                                    else size >= RecordingStorage.MIN_VALID_TS_BYTES &&
                                        maxOf(size + internalMediaBytes(context), activeBytes) >= minBytes
                                } else {
                                    internalParts.isEmpty() && activeBytes >= minBytes
                                }
                            }
                            else -> size >= RecordingStorage.MIN_VALID_TS_BYTES || (size < 0L && internalParts.isEmpty())
                        }
                        if (ready) primaryExternalUri = uri
                    }
                }
            }
        }
        if (primaryExternalUri != null) {
            return if (internalUris.isNotEmpty()) listOf(primaryExternalUri) + internalUris else listOf(primaryExternalUri)
        }
        if (internalParts.isEmpty()) return emptyList()
        if (status == Recording.ACTIVE) {
            val bytes = maxOf(internalMediaBytes(context), activeBytes)
            if (bytes < minBytes) return emptyList()
        }
        return internalUris
    }

fun Recording.resolvePlaybackUri(context: Context): Uri? = resolvePlaybackUris(context).firstOrNull()

private fun Recording.internalMediaBytes(context: Context): Long {
        val dir = directory(context)
        if (!dir.isDirectory) return 0L
        return (listOf(dir) + sessions(dir).map { it.second }).sumOf { folder ->
            folder.listFiles().orEmpty()
                .filter { it.isFile && !it.name.endsWith(".tmp") }
                .sumOf { it.length() }
        }
    }

private fun sessions(dir: File) = dir.listFiles().orEmpty().mapNotNull { file ->
        if (file.isDirectory && file.name.startsWith("session-"))
            file.name.removePrefix("session-").toIntOrNull()?.let { it to file } else null
    }.sortedBy { it.first }

fun Recording.finalizeOpenHlsPlaylists(context: Context) {
        val dir = directory(context)
        if (!dir.isDirectory) return
        val folders = listOf(dir) + sessions(dir).map { it.second }
        for (folder in folders) {
            finalizeOpenHlsPlaylistsInDir(folder)
        }
    }

private fun partFiles(dir: File): List<File> {
        val playlist = File(dir, "index.m3u8")
        if (playlist.isFile && playlist.length() > 0) return listOf(playlist)
        return dir.listFiles().orEmpty().mapNotNull { file ->
            val index = when {
                file.name == "stream.ts" -> 0
                file.name.startsWith("stream-") && file.extension == "ts" ->
                    file.nameWithoutExtension.removePrefix("stream-").toIntOrNull()?.takeIf { it > 0 }
                else -> null
            }
            if (index != null && file.isFile && file.length() >= RecordingStorage.MIN_VALID_TS_BYTES) index to file else null
        }.sortedBy { it.first }.map { it.second }
    }

internal fun finalizeOpenHlsPlaylistsInDir(folder: File) {
    if (!folder.isDirectory) return
    for (file in folder.listFiles().orEmpty()) {
        if (!file.isFile || !file.name.endsWith(".m3u8")) continue
        runCatching {
            val text = file.readText()
            if ("#EXT-X-STREAM-INF" in text) return@runCatching
            if ("#EXT-X-ENDLIST" in text && "#EXT-X-PLAYLIST-TYPE:EVENT" !in text) return@runCatching
            var updated = text.replace("#EXT-X-PLAYLIST-TYPE:EVENT", "#EXT-X-PLAYLIST-TYPE:VOD")
            if (!updated.endsWith("\n")) updated += "\n"
            if ("#EXT-X-ENDLIST" !in updated) updated += "#EXT-X-ENDLIST\n"
            val tmp = File(folder, "${file.name}.fin.tmp")
            tmp.writeText(updated)
            try {
                java.nio.file.Files.move(
                    tmp.toPath(),
                    file.toPath(),
                    java.nio.file.StandardCopyOption.ATOMIC_MOVE,
                    java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                )
            } catch (_: java.nio.file.AtomicMoveNotSupportedException) {
                java.nio.file.Files.move(
                    tmp.toPath(),
                    file.toPath(),
                    java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                )
            } finally {
                if (tmp.exists()) tmp.delete()
            }
        }
    }
}

internal class MultipartTimeline(initialPartCount: Int) {
    @Volatile
    private var durationsMs = LongArray(initialPartCount.coerceAtLeast(1)) { -1L }
    private val lock = Any()

    constructor(initialDurationsMs: LongArray) : this(initialDurationsMs.size) {
        if (initialDurationsMs.isNotEmpty()) {
            initialDurationsMs.copyInto(durationsMs)
        }
    }

    val partCount: Int
        get() = synchronized(lock) { durationsMs.size }

    fun prefillFromUris(uris: List<Uri>) {
        val currentSize = synchronized(lock) { durationsMs.size }
        uris.forEachIndexed { idx, uri ->
            if (idx >= currentSize) return@forEachIndexed
            if (!uri.scheme.equals("file", ignoreCase = true)) return@forEachIndexed
            val path = uri.path ?: return@forEachIndexed
            val file = File(path)
            if (file.isFile && file.name.endsWith(".m3u8", ignoreCase = true)) {
                val dur = parseLocalHlsDurationMs(file)
                if (dur > 0L) updatePartDuration(idx, dur)
            }
        }
    }

    fun updatePartDuration(partIndex: Int, durationMs: Long) {
        if (durationMs <= 0L) return
        synchronized(lock) {
            if (partIndex in durationsMs.indices) {
                durationsMs[partIndex] = durationMs
            }
        }
    }

    fun syncFromTimeline(timeline: androidx.media3.common.Timeline) {
        if (timeline.isEmpty) return
        val window = androidx.media3.common.Timeline.Window()
        synchronized(lock) {
            val count = minOf(durationsMs.size, timeline.windowCount)
            for (i in 0 until count) {
                timeline.getWindow(i, window)
                val dur = window.durationMs
                if (dur != androidx.media3.common.C.TIME_UNSET && dur > 0L) {
                    durationsMs[i] = dur
                }
            }
        }
    }

    fun expandTo(newPartCount: Int) {
        synchronized(lock) {
            if (newPartCount > durationsMs.size) {
                val expanded = LongArray(newPartCount) { idx -> if (idx < durationsMs.size) durationsMs[idx] else -1L }
                durationsMs = expanded
            }
        }
    }

    fun knownPrefixMsOrNull(partIndex: Int): Long? = synchronized(lock) {
        var sum = 0L
        val limit = partIndex.coerceIn(0, durationsMs.size)
        for (i in 0 until limit) {
            val d = durationsMs[i]
            if (d <= 0L) return null
            sum += d
        }
        sum
    }

    fun knownPrefixMs(partIndex: Int): Long = knownPrefixMsOrNull(partIndex) ?: 0L

    fun cumulativePositionMsOrNull(partIndex: Int, partPositionMs: Long): Long? {
        val prefix = knownPrefixMsOrNull(partIndex) ?: return null
        return prefix + partPositionMs.coerceAtLeast(0L)
    }

    fun cumulativePositionMs(partIndex: Int, partPositionMs: Long): Long =
        knownPrefixMs(partIndex) + partPositionMs.coerceAtLeast(0L)

    fun totalDurationMs(fallbackDurationMs: Long): Long = synchronized(lock) {
        var knownSum = 0L
        var allKnown = true
        for (d in durationsMs) {
            if (d > 0L) knownSum += d else allKnown = false
        }
        if (allKnown && knownSum > 0L) knownSum else maxOf(knownSum, fallbackDurationMs.coerceAtLeast(0L))
    }

    fun resolvePartAndOffset(cumulativeTargetMs: Long): Pair<Int, Long>? = synchronized(lock) {
        var rem = cumulativeTargetMs.coerceAtLeast(0L)
        for (i in durationsMs.indices) {
            val d = durationsMs[i]
            if (d <= 0L) {
                return if (i == 0) 0 to rem else null
            }
            if (rem < d || i == durationsMs.lastIndex) {
                val maxPos = if (i == durationsMs.lastIndex) (d - 1_000L).coerceAtLeast(0L) else (d - 1L).coerceAtLeast(0L)
                return i to rem.coerceIn(0L, maxPos)
            }
            rem -= d
        }
        null
    }

    fun resolveRelativeJump(currentPartIndex: Int, currentPartPosMs: Long, deltaMs: Long): Pair<Int, Long> = synchronized(lock) {
        var idx = currentPartIndex.coerceIn(0, durationsMs.lastIndex)
        val safePos = currentPartPosMs.coerceAtLeast(0L)
        var target = if (deltaMs > 0L && safePos > Long.MAX_VALUE - deltaMs) Long.MAX_VALUE else safePos + deltaMs
        if (deltaMs >= 0L) {
            while (idx < durationsMs.lastIndex) {
                val d = durationsMs[idx]
                if (d <= 0L || target < d) break
                target -= d
                idx++
            }
            val d = durationsMs[idx]
            val maxPos = if (idx == durationsMs.lastIndex) {
                (d - 1_000L).coerceAtLeast(0L)
            } else {
                (d - 1L).coerceAtLeast(0L)
            }
            val clamped = if (d > 0L) target.coerceIn(0L, maxPos) else target.coerceAtLeast(0L)
            idx to clamped
        } else {
            while (idx > 0 && target < 0L) {
                val prevDur = durationsMs[idx - 1]
                if (prevDur <= 0L) {
                    target = 0L
                    break
                }
                idx--
                target += prevDur
            }
            idx to target.coerceAtLeast(0L)
        }
    }

    companion object {
        private const val MAX_LOCAL_HLS_MANIFEST_BYTES = 4L * 1024L * 1024L
        private val EXTINF_RE = Regex("""^#EXTINF:([0-9]+(?:\.[0-9]+)?)""")

        internal fun parseLocalHlsDurationMs(playlistFile: File): Long = runCatching {
            if (!playlistFile.isFile || playlistFile.length() > MAX_LOCAL_HLS_MANIFEST_BYTES) {
                return@runCatching -1L
            }
            var isMaster = false
            var totalSec = 0.0
            playlistFile.bufferedReader().useLines { lines ->
                for (rawLine in lines) {
                    val trimmed = rawLine.trim()
                    if (trimmed.startsWith("#EXT-X-STREAM-INF")) {
                        isMaster = true
                        break
                    }
                    val match = EXTINF_RE.find(trimmed)
                    if (match != null) {
                        totalSec += match.groupValues[1].toDoubleOrNull() ?: 0.0
                    }
                }
            }
            if (isMaster) {
                val sub = File(playlistFile.parentFile, "video.m3u8")
                if (!sub.isFile || sub.length() > MAX_LOCAL_HLS_MANIFEST_BYTES) return@runCatching -1L
                totalSec = 0.0
                sub.bufferedReader().useLines { lines ->
                    for (rawLine in lines) {
                        val match = EXTINF_RE.find(rawLine.trim())
                        if (match != null) {
                            totalSec += match.groupValues[1].toDoubleOrNull() ?: 0.0
                        }
                    }
                }
            }
            if (totalSec > 0.0) (totalSec * 1000.0).toLong() else -1L
        }.getOrDefault(-1L)
    }
}
