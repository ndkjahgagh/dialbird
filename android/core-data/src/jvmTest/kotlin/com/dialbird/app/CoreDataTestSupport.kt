package com.dialbird.app

import com.dialbird.app.data.db.DialbirdDatabase
import okhttp3.Dns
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
import java.io.File
import java.net.InetAddress
import java.nio.file.Files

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

/** Shared deterministic OkHttp [Dns] fixture for offline/SSRF unit tests. */
internal fun fakePublicDns(
    lanHosts: Set<String> = emptySet(),
    publicIp: String = "203.0.113.42",
    lanIp: String = "192.168.0.50",
    overrides: Map<String, String> = emptyMap(),
): Dns = object : Dns {
    override fun lookup(hostname: String): List<InetAddress> = when {
        hostname in overrides -> listOf(InetAddress.getByName(overrides.getValue(hostname)))
        hostname in lanHosts || hostname.startsWith("192-168-0-50.") ->
            listOf(InetAddress.getByName(lanIp))
        else -> listOf(InetAddress.getByName(publicIp))
    }
}

/** Opens an in-memory [DialbirdDatabase] for the duration of [block] and guarantees closure. */
internal inline fun <T> withInMemoryDb(block: (DialbirdDatabase) -> T): T {
    val db = DialbirdDatabase.buildJvmInMemoryDatabase()
    return try {
        block(db)
    } finally {
        db.close()
    }
}

/** Opens a file-backed [DialbirdDatabase] in a temp directory and cleans up both DB and directory. */
internal inline fun <T> withTempDb(
    prefix: String,
    dbName: String = "dialbird.db",
    block: (DialbirdDatabase, File) -> T,
): T {
    val dir = Files.createTempDirectory(prefix).toFile()
    val db = DialbirdDatabase.buildJvmDatabase(File(dir, dbName))
    return try {
        block(db, dir)
    } finally {
        db.close()
        dir.deleteRecursively()
    }
}
