package com.dialbird.app.family

import android.content.Context
import android.content.pm.ApplicationInfo
import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.os.storage.StorageManager
import android.provider.DocumentsContract
import android.system.Os
import android.system.OsConstants
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal const val FAMILY_LIMIT = 12
private const val MAX_CLIP = 512_000_000L
private const val MAX_LIBRARY = 2_000_000_000L
private const val SPACE_RESERVE = 64_000_000L

// The owner approves a snapshot. A provider cannot replace its contents after approval.
internal data class FamilyClip(val slot: Int, val seconds: Int, val file: File)

internal fun fitsFamilyLibrary(bytes: Long, used: Long, free: Long): Boolean =
    bytes in 32L..MAX_CLIP && used in 0L..(MAX_LIBRARY - bytes) && free >= bytes + SPACE_RESERVE

internal object FamilyMedia {
    private val lock = Mutex()
    private val previewLock = Mutex()
    private val clipName = Regex("""clip-(\d+)-(\d+)-[0-9a-f-]{36}\.mp4""")
    private val localProviders = setOf(
        "com.android.externalstorage.documents",
        "com.android.providers.media.documents",
        "com.android.providers.downloads.documents",
    )

    internal fun isLocalDocument(scheme: String?, authority: String?): Boolean =
        scheme == "content" && authority != null && authority in localProviders

    private fun folder(context: Context) = File(context.noBackupFilesDir, "family_media")

    private fun entries(dir: File): List<FamilyClip> = dir.listFiles().orEmpty().mapNotNull { file ->
        val match = clipName.matchEntire(file.name) ?: return@mapNotNull null
        val slot = match.groupValues[1].toIntOrNull() ?: return@mapNotNull null
        val seconds = match.groupValues[2].toIntOrNull() ?: return@mapNotNull null
        if (slot !in 1..FAMILY_LIMIT || seconds <= 0 || !file.isFile) return@mapNotNull null
        FamilyClip(slot, seconds, file)
    }.sortedBy { it.slot }

    suspend fun list(context: Context) = withContext(Dispatchers.IO) {
        lock.withLock {
            val dir = folder(context)
            // A process death during import must not retain an unlisted partial video.
            File(dir, "incoming.part").delete()
            entries(dir)
        }
    }

    suspend fun remove(context: Context, clip: FamilyClip) = withContext(Dispatchers.IO) {
        lock.withLock {
            val dir = folder(context)
            check(clip in entries(dir) && clip.file.delete())
            entries(dir)
        }
    }

    suspend fun add(context: Context, uri: Uri) = withContext(Dispatchers.IO) {
        lock.withLock {
            val authority = uri.authority
            require(authority != null && isLocalDocument(uri.scheme, authority))
            require(uri.query == null && uri.fragment == null && DocumentsContract.isDocumentUri(context, uri))
            val provider = context.packageManager.resolveContentProvider(authority, 0)
            require(provider != null && provider.applicationInfo.flags and ApplicationInfo.FLAG_SYSTEM != 0)
            val dir = folder(context)
            check(dir.isDirectory || dir.mkdirs())
            val existing = entries(dir)
            val slot = (1..FAMILY_LIMIT).first { n -> existing.none { it.slot == n } }
            val used = existing.sumOf { it.file.length() }
            val temp = File(dir, "incoming.part")
            try {
                val fd = checkNotNull(context.contentResolver.openFileDescriptor(uri, "r"))
                ParcelFileDescriptor.AutoCloseInputStream(fd).use { input ->
                    val stat = Os.fstat(input.fd)
                    val size = stat.st_size
                    val freeBytes = runCatching {
                        val sm = context.getSystemService(StorageManager::class.java)
                        if (sm != null) sm.getAllocatableBytes(sm.getUuidForPath(dir)) else dir.usableSpace
                    }.getOrElse { dir.usableSpace }
                    require(OsConstants.S_ISREG(stat.st_mode) && fitsFamilyLibrary(size, used, freeBytes))
                    FileOutputStream(temp).use { output ->
                        val buffer = ByteArray(128 * 1024)
                        var left = size
                        while (left > 0L) {
                            currentCoroutineContext().ensureActive()
                            val count = input.read(buffer, 0, minOf(buffer.size.toLong(), left).toInt())
                            check(count > 0)
                            output.write(buffer, 0, count)
                            left -= count
                        }
                    }
                }
                // Never accept a playlist, link or file identified only by its display name.
                FileInputStream(temp).use {
                    require(it.skip(4) == 4L && "ftyp".all { letter -> it.read() == letter.code })
                }
                val seconds = metadata(temp) { media ->
                    require(media.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_VIDEO) == "yes")
                    require(media.extractMetadata(MediaMetadataRetriever.METADATA_KEY_MIMETYPE) == "video/mp4")
                    val ms = requireNotNull(media.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull())
                    require(ms in 1L..(Int.MAX_VALUE - 1000L))
                    ((ms + 999) / 1000).toInt()
                }
                currentCoroutineContext().ensureActive()
                check(temp.renameTo(File(dir, "clip-$slot-$seconds-" + UUID.randomUUID() + ".mp4")))
                entries(dir)
            } finally {
                temp.delete()
            }
        }
    }

    private inline fun <T> metadata(file: File, block: (MediaMetadataRetriever) -> T): T {
        val media = MediaMetadataRetriever()
        try {
            FileInputStream(file).use { media.setDataSource(it.fd, 0L, it.channel.size()) }
            return block(media)
        } finally {
            media.release()
        }
    }

    suspend fun thumbnail(clip: FamilyClip): Bitmap? = withContext(Dispatchers.IO) {
        // Serialize decodes so small TVs never need a decoder for every tile at once.
        previewLock.withLock {
            try {
                metadata(clip.file) {
                    it.getScaledFrameAtTime(0, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, 256, 144)
                }
            } catch (_: Exception) {
                null
            }
        }
    }
}
