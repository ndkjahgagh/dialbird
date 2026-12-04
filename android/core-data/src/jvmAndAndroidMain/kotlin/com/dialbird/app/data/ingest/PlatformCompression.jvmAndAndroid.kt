package com.dialbird.app.data.ingest

import okio.BufferedSource
import okio.buffer
import okio.source
import org.tukaani.xz.XZInputStream
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.util.zip.GZIPInputStream

private const val XZ_DICT_MEMORY_LIMIT_KB = 65_536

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
}

internal actual fun wrapGzipBufferedSource(source: BufferedSource): BufferedSource =
    GZIPInputStream(source.inputStream(), 32_768).source().buffer()

internal actual fun wrapXzBufferedSource(source: BufferedSource): BufferedSource =
    XZInputStream(source.inputStream(), XZ_DICT_MEMORY_LIMIT_KB).source().buffer()
