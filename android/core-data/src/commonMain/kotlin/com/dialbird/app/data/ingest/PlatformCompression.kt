package com.dialbird.app.data.ingest

import okio.Buffer
import okio.BufferedSource
import okio.IOException
import okio.Source
import okio.Timeout

/**
 * Bounded [Source] wrapper that enforces a hard byte cap and checks cooperative [SyncRequests]
 * cancellation on every read across JVM, Android, and Apple targets.
 */
class BoundedBufferedSource(
    private val delegate: BufferedSource,
    private val maxBytes: Long,
    private val syncRequests: SyncRequests? = SyncRequests.currentOrNull(),
) : Source {
    private var bytesRead = 0L

    override fun read(sink: Buffer, byteCount: Long): Long {
        if (byteCount <= 0L) return 0L
        syncRequests?.checkActive() ?: SyncRequests.checkActive()
        val n = delegate.read(sink, byteCount)
        if (n > 0L) {
            bytesRead += n
            if (bytesRead > maxBytes) {
                throw IOException("Decompressed stream exceeded $maxBytes byte limit")
            }
        }
        return n
    }

    override fun timeout(): Timeout = delegate.timeout()

    override fun close() {
        delegate.close()
    }
}

internal expect fun wrapGzipBufferedSource(source: BufferedSource): BufferedSource

internal expect fun wrapXzBufferedSource(source: BufferedSource): BufferedSource
