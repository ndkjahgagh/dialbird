package com.dialbird.app.data.ingest

import okio.BufferedSource
import okio.buffer
import okio.source
import org.tukaani.xz.XZInputStream
import java.io.ByteArrayOutputStream
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

private const val XZ_DICT_MEMORY_LIMIT_KB = 16_384 + 1_024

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
