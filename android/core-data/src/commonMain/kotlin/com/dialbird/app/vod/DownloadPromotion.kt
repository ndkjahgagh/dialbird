package com.dialbird.app.vod

import com.dialbird.app.data.db.VodDownloadDao
import com.dialbird.app.data.db.VodDownloadEntity
import okio.FileSystem
import okio.IOException
import okio.Path
import okio.Path.Companion.toPath

/** The claimed Room row is also the promotion journal. Its owner, sidecars and exact
 * byte count are durable before the rename. A crash on either side can be replayed. */
internal object DownloadPromotion {
    internal const val STAGED = "Finalizing download"

    class Pending(cause: Throwable) : IOException("Could not record completed download", cause)

    suspend fun commit(
        dao: VodDownloadDao,
        files: FileSystem,
        target: Path,
        completed: VodDownloadEntity,
    ): VodDownloadEntity {
        val part = "$target.part".toPath()
        if (completed.bytesDownloaded <= 0L || completed.bytesDownloaded != completed.totalBytes ||
            files.metadata(part).size != completed.totalBytes
        ) throw IOException("Incomplete media file before promotion")
        dao.upsert(completed.copy(status = VodDownloadEntity.STATUS_DOWNLOADING, errorDetail = STAGED))
        OfflineSidecarFetcher.safeAtomicMove(files, part, target)
        return finish(dao, files, target, completed)
    }

    suspend fun recover(
        dao: VodDownloadDao,
        files: FileSystem,
        directory: Path,
        row: VodDownloadEntity,
        now: Long,
    ): VodDownloadEntity? {
        if (row.status != VodDownloadEntity.STATUS_DOWNLOADING || row.errorDetail != STAGED ||
            row.totalBytes <= 0L || row.totalBytes != row.bytesDownloaded
        ) return null
        val (entry, target) = OfflineSidecarFetcher.rebaseEntryIfNeeded(row, directory, files)
        if (target == null || target.parent != directory) return null
        val part = "$target.part".toPath()
        val source = if (files.exists(part)) part else target
        val metadata = files.metadataOrNull(source) ?: return null
        if (!metadata.isRegularFile || metadata.symlinkTarget != null || metadata.size != row.totalBytes) return null
        if (source == part) OfflineSidecarFetcher.safeAtomicMove(files, part, target)
        return finish(dao, files, target, entry.copy(
            status = VodDownloadEntity.STATUS_COMPLETED, errorDetail = "", updatedAtEpochMs = now,
        ))
    }

    private suspend fun finish(
        dao: VodDownloadDao,
        files: FileSystem,
        target: Path,
        completed: VodDownloadEntity,
    ): VodDownloadEntity {
        try {
            dao.upsert(completed)
        } catch (failure: Throwable) {
            // Leave the staged row and its sidecars intact for the next attempt.
            throw Pending(failure)
        }
        runCatching { files.delete("$target.ckpt".toPath(), mustExist = false) }
        return completed
    }
}
