package com.dialbird.app.data.ingest

import kotlinx.cinterop.CPointer
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.UByteVar
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.convert
import kotlinx.cinterop.nativeHeap
import kotlinx.cinterop.free
import kotlinx.cinterop.ptr
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.sizeOf
import kotlinx.cinterop.usePinned
import okio.Buffer
import okio.BufferedSource
import okio.IOException
import okio.Source
import okio.Timeout
import okio.buffer
import platform.posix.memset
import platform.zlib.Z_DATA_ERROR
import platform.zlib.Z_MEM_ERROR
import platform.zlib.Z_NEED_DICT
import platform.zlib.Z_NO_FLUSH
import platform.zlib.Z_OK
import platform.zlib.Z_STREAM_END
import platform.zlib.Z_STREAM_ERROR
import platform.zlib.ZLIB_VERSION
import platform.zlib.inflate
import platform.zlib.inflateEnd
import platform.zlib.inflateInit2_
import platform.zlib.z_stream

@OptIn(ExperimentalForeignApi::class)
private class AppleGzipSource(
    private val upstream: BufferedSource,
) : Source {
    private val streamPtr = nativeHeap.alloc<z_stream>().apply {
        memset(ptr, 0, sizeOf<z_stream>().convert())
        zalloc = null
        zfree = null
        opaque = null
        avail_in = 0u
        next_in = null
        avail_out = 0u
        next_out = null
    }
    private val inBuf = ByteArray(16_384)
    private var inPos = 0
    private var inLen = 0
    private val outBuf = ByteArray(32_768)
    private var initialized = false
    private var finished = false
    private var closed = false

    private fun ensureInit() {
        if (initialized) return
        // windowBits = 31 (15 + 16) enables gzip header + trailer decoding in Apple zlib.
        val rc = try {
            inflateInit2_(streamPtr.ptr, 31, ZLIB_VERSION, sizeOf<z_stream>().convert())
        } catch (t: Throwable) {
            closed = true
            nativeHeap.free(streamPtr)
            throw t
        }
        if (rc != Z_OK) {
            closed = true
            nativeHeap.free(streamPtr)
            throw IOException("Failed to initialize gzip decompressor (code=$rc)")
        }
        initialized = true
    }

    override fun read(sink: Buffer, byteCount: Long): Long {
        if (closed) throw IOException("Gzip stream closed")
        if (byteCount <= 0L) return 0L
        if (finished) return -1L
        ensureInit()

        while (true) {
            if (inPos >= inLen) {
                val n = upstream.read(inBuf, 0, inBuf.size)
                if (n < 0) {
                    finished = true
                    throw IOException("Truncated gzip stream")
                }
                inPos = 0
                inLen = n
            }

            val produced = outBuf.usePinned { outPinned ->
                inBuf.usePinned { inPinned ->
                    streamPtr.next_in = inPinned.addressOf(inPos).reinterpret()
                    streamPtr.avail_in = (inLen - inPos).convert()
                    val maxOut = byteCount.coerceAtMost(outBuf.size.toLong()).toInt().coerceAtLeast(1)
                    streamPtr.next_out = outPinned.addressOf(0).reinterpret()
                    streamPtr.avail_out = maxOut.convert()

                    val rc = inflate(streamPtr.ptr, Z_NO_FLUSH)
                    val consumed = (inLen - inPos) - streamPtr.avail_in.toInt()
                    inPos += consumed
                    val written = maxOut - streamPtr.avail_out.toInt()

                    when (rc) {
                        Z_OK -> written
                        Z_STREAM_END -> {
                            finished = true
                            written
                        }
                        Z_NEED_DICT, Z_DATA_ERROR, Z_MEM_ERROR, Z_STREAM_ERROR ->
                            throw IOException("Corrupt gzip stream (zlib code=$rc)")
                        else -> if (written > 0) written else throw IOException("Gzip decompression error (code=$rc)")
                    }
                }
            }
            if (produced > 0) {
                sink.write(outBuf, 0, produced)
                return produced.toLong()
            }
            if (finished) return -1L
        }
    }

    override fun timeout(): Timeout = upstream.timeout()

    override fun close() {
        if (!closed) {
            closed = true
            if (initialized) {
                inflateEnd(streamPtr.ptr)
                initialized = false
            }
            nativeHeap.free(streamPtr)
            runCatching { upstream.close() }
        }
    }
}

internal actual fun wrapGzipBufferedSource(source: BufferedSource): BufferedSource =
    AppleGzipSource(source).buffer()

internal actual fun wrapXzBufferedSource(source: BufferedSource): BufferedSource =
    PureXzSource(source).buffer()
