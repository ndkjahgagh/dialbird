package com.dialbird.app.recording

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import androidx.room.*
import com.dialbird.app.data.config.CredentialStore
import kotlinx.coroutines.flow.Flow
import java.io.File
import java.io.OutputStream
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.UUID

object RecordingDetailCodes {
    const val AFTER_BOOT = "AFTER_BOOT"
    const val STOPPED_BY_USER = "STOPPED_BY_USER"
    const val STORAGE_FALLBACK = "STORAGE_FALLBACK"
    const val STREAM_ERROR = "STREAM_ERROR"
    const val NO_SPACE = "NO_SPACE"
    const val COMPLETED = "COMPLETED"
    const val PARTIAL = "PARTIAL"
    const val SCHEDULED = "SCHEDULED"
    const val ACTIVE = "ACTIVE"
    const val ANDROID_LIMIT = "ANDROID_LIMIT"
    const val MISSED_WINDOW = "MISSED_WINDOW"
    const val INTERRUPTED = "INTERRUPTED"
    const val SOURCE_DISABLED = "SOURCE_DISABLED"
    const val PROTECTED_STREAM = "PROTECTED_STREAM"
    const val FAILOVER_RECOVERED = "FAILOVER_RECOVERED"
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
        val cleanTitle = recording.title
            .replace(unsafeFilenameChars, "_")
            .trim('_', ' ', '.')
            .take(56)
            .ifBlank { "recording" }
        val stamp = fileTimestampFormat.format(Instant.ofEpochMilli(recording.startMs.coerceAtLeast(0L)))
        val shortId = recording.id.take(8)
        return "Dialbird_${cleanTitle}_${stamp}_${shortId}.ts"
    }

    fun createSafTsDocument(context: Context, treeUri: Uri, displayName: String): Uri? {
        if (!isSafTreeWritable(context, treeUri)) return null
        val safeName = displayName
            .replace(unsafeFilenameChars, "_")
            .trim('_', ' ', '.')
            .ifBlank { "recording_${System.currentTimeMillis()}" }
            .let { if (it.endsWith(".ts", ignoreCase = true)) it else "$it.ts" }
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

    fun deleteSafDocument(context: Context, uriString: String?): Boolean {
        if (uriString.isNullOrBlank()) return false
        val uri = runCatching { Uri.parse(uriString) }.getOrNull() ?: return false
        return runCatching {
            DocumentsContract.deleteDocument(context.contentResolver, uri)
        }.getOrDefault(false)
    }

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

@Entity(tableName = "recordings", indices = [Index(value = ["channelId", "startMs"], unique = true)])
data class Recording(
    @PrimaryKey val id: String = UUID.randomUUID().toString(),
    val channelId: String, val sourceId: String, val channelTitle: String,
    val groupKey: String, val feedKey: String, val title: String,
    val startMs: Long, val endMs: Long, val status: String = SCHEDULED, val detail: String = "",
    val safDocumentUri: String? = null,
    @ColumnInfo(defaultValue = "0") val prePaddingMinutes: Int = 0,
    @ColumnInfo(defaultValue = "0") val postPaddingMinutes: Int = 0,
    val detailCode: String? = null,
    val smbRelativePath: String? = null,
    val adMarkersJson: String? = null,
    @ColumnInfo(defaultValue = "0") val failoverCount: Int = 0,
    val originDevice: String? = null,
) {
    companion object {
        const val SCHEDULED = "Scheduled"
        const val ACTIVE = "Recording"
        const val COMPLETE = "Saved"
        const val PARTIAL = "Partial"
        const val FAILED = "Failed"
        const val SKIPPED = "Skipped"
        const val PREF_DVR_SAF_TREE_URI = RecordingStorage.PREF_DVR_SAF_TREE_URI
        const val CHASE_PLAY_MIN_BYTES = RecordingStorage.CHASE_PLAY_MIN_BYTES
    }

    val isSmbStored: Boolean
        get() = !smbRelativePath.isNullOrBlank()

    val isExternalStorage: Boolean
        get() = !safDocumentUri.isNullOrBlank()

    val effectiveStorageLabel: String
        get() = when {
            isSmbStored -> "NAS (SMB)"
            isExternalStorage -> "External (SAF)"
            else -> "Internal"
        }

    fun directory(context: Context): File {
        require(UUID.fromString(id).toString() == id)
        return File(context.noBackupFilesDir, "recordings/$id")
    }

    fun media(context: Context): File? = mediaParts(context).firstOrNull()

    // Each restarted writer owns a fresh directory. This also preserves HLS playlists and
    // segment numbers that were committed by the previous process.
    fun newCaptureDirectory(context: Context): File {
        val dir = directory(context)
        if (dir.listFiles().isNullOrEmpty()) return dir
        val next = (sessions(dir).lastOrNull()?.first ?: 0) + 1
        return File(dir, "session-$next")
    }

    fun mediaParts(context: Context): List<File> {
        val dir = directory(context)
        return (listOf(dir) + sessions(dir).map { it.second }).flatMap(::partFiles)
    }

    fun bufferedBytes(context: Context): Long {
        val activeBytes = if (status == ACTIVE) RecordingService.activeBytesWritten(id) else 0L
        val smbRel = smbRelativePath?.takeIf { it.isNotBlank() }
        if (smbRel != null) {
            if (status == ACTIVE && activeBytes > 0L) return activeBytes
            val smbCfg = runCatching { CredentialStore.getInstance(context).getSmbDvrConfig() }.getOrNull()
            val smbSize = smbCfg?.let { SmbRecordingStorage.recordingByteSize(it, smbRel) }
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

    fun isChasePlayReady(context: Context): Boolean {
        if (status != ACTIVE) return false
        return resolvePlaybackUri(context) != null
    }

    fun hasSavedMedia(context: Context): Boolean {
        val smbRel = smbRelativePath?.takeIf { it.isNotBlank() }
        if (smbRel != null) {
            if (status == ACTIVE && RecordingService.activeBytesWritten(id) >= RecordingStorage.MIN_VALID_TS_BYTES) {
                return true
            }
            val smbCfg = runCatching { CredentialStore.getInstance(context).getSmbDvrConfig() }.getOrNull()
            val smbSize = smbCfg?.let { SmbRecordingStorage.recordingByteSize(it, smbRel) }
            if (smbSize != null && smbSize >= RecordingStorage.MIN_VALID_TS_BYTES) {
                return true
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

    fun resolvePlaybackUris(context: Context): List<Uri> {
        val minBytes = if (status == ACTIVE) CHASE_PLAY_MIN_BYTES else 1L
        val activeBytes = if (status == ACTIVE) RecordingService.activeBytesWritten(id) else 0L
        val smbRel = smbRelativePath?.takeIf { it.isNotBlank() }
        if (smbRel != null) {
            val smbUri = SmbRecordingStorage.buildSmbUri(smbRel)
            if (smbUri != null) {
                if (status == ACTIVE) {
                    if (activeBytes >= minBytes) return listOf(smbUri)
                } else {
                    val smbCfg = runCatching { CredentialStore.getInstance(context).getSmbDvrConfig() }.getOrNull()
                    val smbSize = smbCfg?.let { SmbRecordingStorage.recordingByteSize(it, smbRel) }
                    if (smbSize != null && smbSize >= RecordingStorage.MIN_VALID_TS_BYTES) {
                        return listOf(smbUri)
                    }
                }
            }
        }
        val safRaw = safDocumentUri?.takeIf { it.isNotBlank() }
        if (safRaw != null) {
            val uri = runCatching { Uri.parse(safRaw) }.getOrNull()
            if (uri != null) {
                val size = RecordingStorage.safDocumentByteSize(context, uri)
                if (size != null) {
                    val effectiveBytes = if (size >= 0L) maxOf(size, activeBytes) else activeBytes
                    val ready = if (status == ACTIVE) effectiveBytes >= minBytes else (size != 0L || effectiveBytes >= 1L)
                    if (ready) return listOf(uri)
                }
            }
        }
        val parts = mediaParts(context).filter { it.isFile && it.length() > 0L }
        if (parts.isEmpty()) return emptyList()
        if (status == ACTIVE) {
            val bytes = maxOf(internalMediaBytes(context), activeBytes)
            if (bytes < minBytes) return emptyList()
        }
        return parts.map { Uri.fromFile(it) }
    }

    fun resolvePlaybackUri(context: Context): Uri? = resolvePlaybackUris(context).firstOrNull()

    private fun internalMediaBytes(context: Context): Long {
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
}

@Dao
interface RecordingDao {
    @Query("SELECT * FROM recordings ORDER BY startMs DESC") fun observe(): Flow<List<Recording>>
    @Query("SELECT * FROM recordings ORDER BY startMs DESC") suspend fun getAll(): List<Recording>
    @Query("SELECT * FROM recordings WHERE id=:id") suspend fun find(id: String): Recording?
    @Query("SELECT * FROM recordings WHERE status IN ('Scheduled','Recording')") suspend fun pending(): List<Recording>
    @Insert suspend fun insert(record: Recording)
    @Query("UPDATE recordings SET status=:next, detail=:detail WHERE id=:id AND status=:expected")
    suspend fun transition(id: String, expected: String, next: String, detail: String = ""): Int
    @Query("UPDATE recordings SET status=:next, detail=:detail, detailCode=:detailCode WHERE id=:id AND status=:expected")
    suspend fun transitionWithCode(id: String, expected: String, next: String, detail: String = "", detailCode: String? = null): Int
    @Query("UPDATE recordings SET safDocumentUri=:safDocumentUri WHERE id=:id")
    suspend fun updateSafDocumentUri(id: String, safDocumentUri: String?): Int
    @Query("UPDATE recordings SET smbRelativePath=:smbRelativePath WHERE id=:id")
    suspend fun updateSmbRelativePath(id: String, smbRelativePath: String?): Int
    @Query("UPDATE recordings SET adMarkersJson=:adMarkersJson, failoverCount=:failoverCount WHERE id=:id")
    suspend fun updateCaptureMetadata(id: String, adMarkersJson: String?, failoverCount: Int): Int
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(record: Recording)
    @Query("SELECT * FROM recordings WHERE smbRelativePath IS NOT NULL AND smbRelativePath != ''")
    suspend fun getAllSmbStored(): List<Recording>
    @Query("DELETE FROM recordings WHERE id=:id AND status != 'Recording'") suspend fun deleteIdle(id: String): Int
}
