package com.dialbird.app.data.ingest

import okio.Buffer
import okio.BufferedSource
import okio.IOException
import okio.Source
import okio.Timeout
import okio.buffer
import okio.use

/**
 * Thrown when an XMLTV stream exceeds the decompressed byte cap, decompression ratio guard,
 * or per-feed kept programme cap (`M69`). Non-retryable across transient retry and backup DNS loops.
 */
class XmltvLimitExceededException(message: String) : IOException(message)

/**
 * Pass-through [Source] that tracks raw compressed bytes read from an underlying [BufferedSource].
 */
internal class CountingSource(
    private val delegate: BufferedSource,
) : Source {
    var bytesRead: Long = 0L
        private set

    override fun read(sink: Buffer, byteCount: Long): Long {
        val n = delegate.read(sink, byteCount)
        if (n > 0L) bytesRead += n
        return n
    }

    override fun timeout(): Timeout = delegate.timeout()

    override fun close() {
        delegate.close()
    }
}

/**
 * Bounded [Source] wrapper that enforces a hard byte cap, optional compression-ratio zip-bomb guard,
 * and checks cooperative [SyncRequests] cancellation on every read across JVM, Android, and Apple targets.
 */
class BoundedBufferedSource(
    private val delegate: BufferedSource,
    private val maxBytes: Long,
    private val syncRequests: SyncRequests? = SyncRequests.currentOrNull(),
    private val compressedBytesRead: (() -> Long)? = null,
    private val ratioCheckMinBytes: Long = DEFAULT_RATIO_CHECK_MIN_BYTES,
    private val maxCompressionRatio: Long = DEFAULT_MAX_COMPRESSION_RATIO,
) : Source {
    private var bytesRead = 0L

    override fun read(sink: Buffer, byteCount: Long): Long {
        if (byteCount <= 0L) return 0L
        syncRequests?.checkActive() ?: SyncRequests.checkActive()
        val remaining = maxBytes - bytesRead
        if (remaining <= 0L) {
            val probeBuf = Buffer()
            val probe = delegate.read(probeBuf, 1L)
            if (probe > 0L) {
                probeBuf.clear()
                throw XmltvLimitExceededException("Decompressed stream exceeded $maxBytes byte limit")
            }
            return probe
        }
        val toRead = minOf(byteCount, remaining)
        val n = delegate.read(sink, toRead)
        if (n > 0L) {
            bytesRead += n
            if (bytesRead > maxBytes) {
                throw XmltvLimitExceededException("Decompressed stream exceeded $maxBytes byte limit")
            }
            if (compressedBytesRead != null && bytesRead > ratioCheckMinBytes) {
                val compressed = compressedBytesRead.invoke().coerceAtLeast(1L)
                if (bytesRead / compressed > maxCompressionRatio) {
                    throw XmltvLimitExceededException(
                        "Decompressed stream exceeded ${maxCompressionRatio}x compression ratio guard ($bytesRead bytes from $compressed compressed bytes)",
                    )
                }
            }
        }
        return n
    }

    override fun timeout(): Timeout = delegate.timeout()

    override fun close() {
        delegate.close()
    }

    companion object {
        const val DEFAULT_RATIO_CHECK_MIN_BYTES = 64L * 1024L * 1024L
        const val DEFAULT_MAX_COMPRESSION_RATIO = 200L
    }
}

internal expect fun wrapGzipBufferedSource(source: BufferedSource): BufferedSource

internal expect fun wrapXzBufferedSource(source: BufferedSource): BufferedSource

internal expect fun platformGzipCompress(input: ByteArray): ByteArray

internal fun platformGzipDecompressBounded(input: ByteArray, maxBytes: Int): ByteArray =
    BoundedBufferedSource(
        delegate = wrapGzipBufferedSource(Buffer().write(input)),
        maxBytes = maxBytes.toLong(),
    ).buffer().use { it.readByteArray() }
