package com.dialbird.app

import com.dialbird.app.data.db.VodDownloadDao
import com.dialbird.app.data.db.VodDownloadEntity
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map
import okhttp3.OkHttpClient
import okio.Buffer
import okio.FileHandle
import okio.FileMetadata
import okio.FileSystem
import okio.ForwardingFileSystem
import okio.ForwardingSink
import okio.ForwardingSource
import okio.Path
import okio.Sink
import okio.Source

/**
 * Thread-safe Okio [ForwardingFileSystem] wrapper for concurrent [kotlinx.coroutines.Dispatchers.IO]
 * tests sharing an in-memory [okio.fakefilesystem.FakeFileSystem], whose internal `openFiles`
 * tracking is unsynchronized.
 */
internal class SynchronizedFileSystem(
    delegate: FileSystem,
) : ForwardingFileSystem(delegate) {
    private val lock = Any()

    override fun canonicalize(path: Path): Path = synchronized(lock) { super.canonicalize(path) }

    override fun metadataOrNull(path: Path): FileMetadata? = synchronized(lock) { super.metadataOrNull(path) }

    override fun list(dir: Path): List<Path> = synchronized(lock) { super.list(dir) }

    override fun listOrNull(dir: Path): List<Path>? = synchronized(lock) { super.listOrNull(dir) }

    override fun listRecursively(dir: Path, followSymlinks: Boolean): Sequence<Path> =
        synchronized(lock) { super.listRecursively(dir, followSymlinks).toList() }.asSequence()

    override fun openReadOnly(file: Path): FileHandle = synchronized(lock) {
        SynchronizedFileHandle(super.openReadOnly(file), readWrite = false, fsLock = lock)
    }

    override fun openReadWrite(file: Path, mustCreate: Boolean, mustExist: Boolean): FileHandle = synchronized(lock) {
        SynchronizedFileHandle(super.openReadWrite(file, mustCreate, mustExist), readWrite = true, fsLock = lock)
    }

    override fun source(file: Path): Source = synchronized(lock) {
        SynchronizedSource(super.source(file), lock)
    }

    override fun sink(file: Path, mustCreate: Boolean): Sink = synchronized(lock) {
        SynchronizedSink(super.sink(file, mustCreate), lock)
    }

    override fun appendingSink(file: Path, mustExist: Boolean): Sink = synchronized(lock) {
        SynchronizedSink(super.appendingSink(file, mustExist), lock)
    }

    override fun createDirectory(dir: Path, mustCreate: Boolean) = synchronized(lock) {
        super.createDirectory(dir, mustCreate)
    }

    override fun atomicMove(source: Path, target: Path) = synchronized(lock) {
        super.atomicMove(source, target)
    }

    override fun delete(path: Path, mustExist: Boolean) = synchronized(lock) {
        super.delete(path, mustExist)
    }

    override fun createSymlink(source: Path, target: Path) = synchronized(lock) {
        super.createSymlink(source, target)
    }

    override fun close() = synchronized(lock) { super.close() }

    private class SynchronizedSource(
        delegate: Source,
        private val lock: Any,
    ) : ForwardingSource(delegate) {
        override fun read(sink: Buffer, byteCount: Long): Long = synchronized(lock) { super.read(sink, byteCount) }
        override fun close() = synchronized(lock) { super.close() }
    }

    private class SynchronizedSink(
        delegate: Sink,
        private val lock: Any,
    ) : ForwardingSink(delegate) {
        override fun write(source: Buffer, byteCount: Long) = synchronized(lock) { super.write(source, byteCount) }
        override fun flush() = synchronized(lock) { super.flush() }
        override fun close() = synchronized(lock) { super.close() }
    }

    private class SynchronizedFileHandle(
        private val delegate: FileHandle,
        readWrite: Boolean,
        private val fsLock: Any,
    ) : FileHandle(readWrite) {
        override fun protectedRead(fileOffset: Long, array: ByteArray, arrayOffset: Int, byteCount: Int): Int =
            synchronized(fsLock) { delegate.read(fileOffset, array, arrayOffset, byteCount) }

        override fun protectedWrite(fileOffset: Long, array: ByteArray, arrayOffset: Int, byteCount: Int) =
            synchronized(fsLock) { delegate.write(fileOffset, array, arrayOffset, byteCount) }

        override fun protectedFlush() = synchronized(fsLock) { delegate.flush() }

        override fun protectedResize(size: Long) = synchronized(fsLock) { delegate.resize(size) }

        override fun protectedSize(): Long = synchronized(fsLock) { delegate.size() }

        override fun protectedClose() = synchronized(fsLock) { delegate.close() }
    }
}

/** Releases dispatcher threads, idle pooled sockets, and cache handles for per-test OkHttp clients. */
internal fun OkHttpClient.closeForTest() {
    runCatching { dispatcher.cancelAll() }
    runCatching { dispatcher.executorService.shutdown() }
    runCatching { connectionPool.evictAll() }
    runCatching { cache?.close() }
}

internal inline fun <T> OkHttpClient.useForTest(block: (OkHttpClient) -> T): T = try {
    block(this)
} finally {
    closeForTest()
}

/**
 * Shared thread-safe [VodDownloadDao] fake matching real Room semantics:
 * live [MutableStateFlow]-backed [observeForProfile] and `ORDER BY updatedAtEpochMs DESC`.
 */
internal class SharedFakeVodDownloadDao : VodDownloadDao {
    private val lock = Any()
    private val rows = MutableStateFlow<Map<String, VodDownloadEntity>>(emptyMap())

    override fun observeForProfile(profileId: String): Flow<List<VodDownloadEntity>> =
        rows.map { map ->
            map.values
                .filter { it.profileId == profileId }
                .sortedByDescending { it.updatedAtEpochMs }
        }

    override suspend fun getForProfile(profileId: String): List<VodDownloadEntity> =
        rows.value.values
            .filter { it.profileId == profileId }
            .sortedByDescending { it.updatedAtEpochMs }

    override suspend fun completedPlexEpisodes(
        profileId: String, server: String, series: String?, user: String?,
    ): List<VodDownloadEntity> = getForProfile(profileId).filter {
        it.sourceId == "plex" && it.itemKind == "plex_episode" && it.status == VodDownloadEntity.STATUS_COMPLETED &&
            it.plexServerMachineId == server && (series == null || it.seriesId == series) &&
            (user == null || it.plexUserUuid == user)
    }

    override suspend fun getAll(): List<VodDownloadEntity> =
        rows.value.values.sortedByDescending { it.updatedAtEpochMs }

    override suspend fun getById(downloadId: String): VodDownloadEntity? =
        rows.value[downloadId]

    override suspend fun findDownloadIdIgnoringCase(downloadId: String): VodDownloadEntity? =
        getAll().firstOrNull { it.downloadId.equals(downloadId, ignoreCase = true) }

    override suspend fun findAllByItem(itemKind: String, itemId: String, profileId: String): List<VodDownloadEntity> =
        rows.value.values
            .filter { it.profileId == profileId && it.itemKind == itemKind && it.itemId == itemId }
            .sortedByDescending { it.updatedAtEpochMs }

    override suspend fun upsert(entity: VodDownloadEntity) {
        synchronized(lock) {
            rows.value = rows.value + (entity.downloadId to entity)
        }
    }

    override suspend fun updateProgress(
        downloadId: String,
        bytesDownloaded: Long,
        totalBytes: Long,
        status: String,
        errorDetail: String,
        updatedAtEpochMs: Long,
    ) {
        synchronized(lock) {
            val cur = rows.value[downloadId] ?: return
            rows.value = rows.value + (
                downloadId to cur.copy(
                    bytesDownloaded = bytesDownloaded,
                    totalBytes = totalBytes,
                    status = status,
                    errorDetail = errorDetail,
                    updatedAtEpochMs = updatedAtEpochMs,
                )
                )
        }
    }

    override suspend fun deleteById(downloadId: String) {
        synchronized(lock) {
            rows.value = rows.value - downloadId
        }
    }

    override suspend fun deleteForProfile(profileId: String) {
        synchronized(lock) {
            rows.value = rows.value.filterValues { it.profileId != profileId }
        }
    }
}
