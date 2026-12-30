package com.dialbird.app.recording

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import androidx.core.content.edit
import androidx.core.net.toUri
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

    fun readSafTreeUri(context: Context): Uri? {
        val raw = runCatching {
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .getString(PREF_DVR_SAF_TREE_URI, null)
        }.getOrNull()?.trim()
        if (raw.isNullOrEmpty()) return null
        val uri = runCatching { raw.toUri() }.getOrNull() ?: return null
        return uri.takeIf { it.scheme.equals("content", ignoreCase = true) }
    }

    fun saveSafTreeUri(context: Context, treeUri: Uri?) {
        runCatching {
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit {
                if (treeUri == null) remove(PREF_DVR_SAF_TREE_URI)
                else putString(PREF_DVR_SAF_TREE_URI, treeUri.toString())
            }
        }
    }

    fun persistSafTreeUri(context: Context, treeUri: Uri): Boolean {
        val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        val taken = runCatching {
            context.contentResolver.takePersistableUriPermission(treeUri, flags)
            true
        }.getOrDefault(false)
        if (!taken) return false
        // Only persist the permission here. The settings controller must verify
        // creation support off the main thread before changing the selected folder.
        return true
    }

    fun clearSafTreeUri(context: Context) {
        // This changes only the destination for future captures. Saved and in-flight
        // recordings may still reference documents whose only grant is this tree.
        saveSafTreeUri(context, null)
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
                if (flagsIndex < 0 || cursor.isNull(flagsIndex)) false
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
     * Pure short-circuiting size resolution helper: avoids opening a redundant file descriptor
     * Binder IPC when `ContentResolver.query(OpenableColumns.SIZE)` already returns a valid whole-packet size.
     */
    /**
     * Typed result for SAF document size probing (`H01`) so transient provider I/O failures or
     * unseekable descriptors with stale `OpenableColumns.SIZE = 0` are never misclassified as empty.
     */
    sealed class SafSizeProbe {
        data class Present(val bytes: Long) : SafSizeProbe()
        data object Empty : SafSizeProbe()
        data object Indeterminate : SafSizeProbe()
    }

    internal fun resolveSafDocumentByteSize(
        querySize: () -> Long?,
        openStatSize: () -> Long?,
    ): Long? {
        val queriedSize = querySize()
        if (queriedSize != null && queriedSize >= MIN_VALID_TS_BYTES) return queriedSize
        val statSize = openStatSize() ?: return null
        return when {
            statSize >= 0L -> maxOf(statSize, queriedSize ?: 0L)
            // H01: stale OpenableColumns.SIZE == 0 with unseekable/pipe descriptor (statSize == -1L)
            // is indeterminate (-1L), NEVER confirmed empty (0L).
            else -> -1L
        }
    }

    fun probeSafDocumentSize(context: Context, uri: Uri, writtenBytes: Long = 0L): SafSizeProbe =
        classifySafSize(safDocumentByteSize(context, uri), writtenBytes)

    internal fun classifySafSize(size: Long?, writtenBytes: Long): SafSizeProbe {
        return when {
            size == null || size < 0L -> SafSizeProbe.Indeterminate
            size >= MIN_VALID_TS_BYTES -> SafSizeProbe.Present(size)
            // Some providers update both the cursor and the descriptor after close.
            writtenBytes >= MIN_VALID_TS_BYTES -> SafSizeProbe.Indeterminate
            else -> SafSizeProbe.Empty
        }
    }

    /**
     * Returns the readable byte size for a SAF document URI, `-1L` if readable with unknown size,
     * or `null` if the URI is unreachable, revoked, deleted, or on a detached drive.
     */
    fun safDocumentByteSize(context: Context, uri: Uri): Long? {
        return runCatching {
            resolveSafDocumentByteSize(
                querySize = {
                    try {
                        var queried: Long? = null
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
                                    queried = cursor.getLong(idx)
                                }
                            }
                        }
                        queried
                    } catch (_: UnsupportedOperationException) {
                        null
                    }
                },
                openStatSize = {
                    context.contentResolver.openFileDescriptor(uri, "r")?.use { descriptor ->
                        descriptor.statSize
                    }
                },
            )
        }.getOrNull()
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
        val uri = runCatching { uriString.toUri() }.getOrNull()
            ?: return SafDeleteResult.Failed("invalid_uri")
        val deleteError = try {
            if (DocumentsContract.deleteDocument(context.contentResolver, uri)) {
                return SafDeleteResult.Deleted
            }
            null
        } catch (_: java.io.FileNotFoundException) {
            return SafDeleteResult.NotFound
        } catch (_: SecurityException) {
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

    /**
     * D04: Determines whether a recording's leading NAS part (slot 0) must be preserved in playback URIs.
     * Transient NAS unavailability ([SmbSizeResult.Unreachable]) preserves slot 0 so local continuation
     * files (`part1.ts`) never shift into slot 0 during a brief share outage.
     */
    internal fun shouldPreserveLeadingNasPart(
        status: String,
        sizeResult: SmbSizeResult,
        internalBytes: Long,
        activeBytes: Long,
        minBytes: Long,
        hasInternalParts: Boolean,
    ): Boolean = when (sizeResult) {
        is SmbSizeResult.Found -> {
            if (status == Recording.ACTIVE) {
                if (!hasInternalParts) {
                    maxOf(sizeResult.bytes, activeBytes) >= minBytes
                } else {
                    sizeResult.bytes >= MIN_VALID_TS_BYTES &&
                        maxOf(sizeResult.bytes + internalBytes, activeBytes) >= minBytes
                }
            } else {
                sizeResult.bytes >= MIN_VALID_TS_BYTES
            }
        }
        is SmbSizeResult.Unreachable -> {
            hasInternalParts ||
                status == Recording.COMPLETE ||
                status == Recording.PARTIAL ||
                (status == Recording.ACTIVE && activeBytes >= minBytes)
        }
        is SmbSizeResult.NotFound -> false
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
            val smbRes = smbCfg?.takeIf(::matchesSmbConfig)?.let { SmbRecordingStorage.recordingSizeResult(it, smbRel) }
            if (smbRes is SmbSizeResult.Found && smbRes.bytes >= 0L) {
                return maxOf(smbRes.bytes, activeBytes)
            }
        }
        val safRaw = safDocumentUri?.takeIf { it.isNotBlank() }
        if (safRaw != null) {
            val uri = runCatching { safRaw.toUri() }.getOrNull()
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

fun Recording.hasSavedMedia(context: Context, allowSmbProbe: Boolean = true): Boolean {
        val smbRel = smbRelativePath?.takeIf { it.isNotBlank() }
        if (smbRel != null) {
            if (RecordingService.activeBytesWritten(id) >= RecordingStorage.MIN_VALID_TS_BYTES) {
                return true
            }
            if (!allowSmbProbe) {
                if (status == Recording.COMPLETE || status == Recording.PARTIAL || status == Recording.ACTIVE) return true
            } else {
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
        }
        val safRaw = safDocumentUri?.takeIf { it.isNotBlank() }
        if (safRaw != null) {
            val uri = runCatching { safRaw.toUri() }.getOrNull()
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
                    if (status == Recording.ACTIVE && internalParts.isEmpty() && activeBytes >= minBytes) {
                        primaryExternalUri = smbUri
                    } else {
                        val sizeResult = SmbRecordingStorage.recordingSizeResult(smbCfg, smbRel)
                        val internalBytes = if (internalParts.isNotEmpty()) internalMediaBytes(context) else 0L
                        if (RecordingStorage.shouldPreserveLeadingNasPart(
                                status = status,
                                sizeResult = sizeResult,
                                internalBytes = internalBytes,
                                activeBytes = activeBytes,
                                minBytes = minBytes,
                                hasInternalParts = internalParts.isNotEmpty(),
                            )
                        ) {
                            primaryExternalUri = smbUri
                        }
                    }
                }
            }
        }
        if (primaryExternalUri == null) {
            val safRaw = safDocumentUri?.takeIf { it.isNotBlank() }
            if (safRaw != null) {
                val uri = runCatching { safRaw.toUri() }.getOrNull()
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
                                    maxOf(activeBytes, internalMediaBytes(context)) >= minBytes
                                }
                            }
                            // A pipe with unknown size still represents the first saved part.
                        else -> size >= RecordingStorage.MIN_VALID_TS_BYTES || size < 0L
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
        finalizeOpenHlsPlaylistsInDir(directory(context))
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
