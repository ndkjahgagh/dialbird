package com.dialbird.app.data.ingest

import okio.BufferedSource
import okio.buffer
import okio.source
import org.tukaani.xz.XZInputStream
import java.io.ByteArrayOutputStream
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

private const val XZ_DICT_MEMORY_LIMIT_KB = 16_384 + 1_024

class BoundedInputStream(
    delegate: InputStream,
    private val maxBytes: Long,
) : FilterInputStream(delegate) {
    private var bytesRead = 0L

    override fun read(): Int {
        SyncRequests.checkActive()
        val b = super.read()
        if (b >= 0) {
            bytesRead++
            if (bytesRead > maxBytes) {
                throw IOException("Decompressed stream exceeded $maxBytes byte limit")
            }
        }
        return b
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        if (len <= 0) return 0
        SyncRequests.checkActive()
        val n = super.read(b, off, len)
        if (n > 0) {
            bytesRead += n
            if (bytesRead > maxBytes) {
                throw IOException("Decompressed stream exceeded $maxBytes byte limit")
            }
        }
        return n
    }

    override fun skip(n: Long): Long {
        if (n <= 0L) return 0L
        SyncRequests.checkActive()
        val remaining = (maxBytes - bytesRead).coerceAtLeast(0L)
        // Request at most remaining + 1 so skipping past maxBytes triggers the limit without unbounded reads.
        val request = if (n > remaining) remaining + 1L else n
        val skipped = super.skip(request)
        if (skipped > 0L) {
            bytesRead += skipped
            if (bytesRead > maxBytes) {
                throw IOException("Decompressed stream exceeded $maxBytes byte limit")
            }
        }
        return skipped
    }
}

internal actual fun wrapGzipBufferedSource(source: BufferedSource): BufferedSource =
    GZIPInputStream(source.inputStream(), 32_768).source().buffer()

internal actual fun wrapXzBufferedSource(source: BufferedSource): BufferedSource =
    XZInputStream(source.inputStream(), XZ_DICT_MEMORY_LIMIT_KB).source().buffer()

internal actual fun platformGzipCompress(input: ByteArray): ByteArray {
    val out = ByteArrayOutputStream(maxOf(64, input.size / 4))
    GZIPOutputStream(out).use { gz ->
        if (input.isNotEmpty()) {
            gz.write(input)
        }
    }
    return out.toByteArray()
}
