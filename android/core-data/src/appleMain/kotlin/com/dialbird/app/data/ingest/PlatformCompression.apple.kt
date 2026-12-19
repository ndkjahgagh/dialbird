package com.dialbird.app.data.ingest

import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.convert
import kotlinx.cinterop.free
import kotlinx.cinterop.nativeHeap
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
import platform.zlib.ZLIB_VERSION
import platform.zlib.Z_BUF_ERROR
import platform.zlib.Z_DATA_ERROR
import platform.zlib.Z_DEFAULT_COMPRESSION
import platform.zlib.Z_DEFAULT_STRATEGY
import platform.zlib.Z_DEFLATED
import platform.zlib.Z_FINISH
import platform.zlib.Z_MEM_ERROR
import platform.zlib.Z_NEED_DICT
import platform.zlib.Z_NO_FLUSH
import platform.zlib.Z_OK
import platform.zlib.Z_STREAM_END
import platform.zlib.Z_STREAM_ERROR
import platform.zlib.deflate
import platform.zlib.deflateEnd
import platform.zlib.deflateInit2_
import platform.zlib.inflate
import platform.zlib.inflateEnd
import platform.zlib.inflateInit2_
import platform.zlib.inflateReset
import platform.zlib.z_stream

@OptIn(ExperimentalForeignApi::class)
private class AppleGzipSource(
    private val upstream: BufferedSource,
) : Source {
    private val lock = SynchronizedObject()
    private var streamPtr: z_stream? = null
    private val inBuf = ByteArray(16_384)
    private val readScratch = ByteArray(16_384)
    private var inPos = 0
    private var inLen = 0
    private val outBuf = ByteArray(32_768)
    private var initialized = false
    private var memberEnded = false
    private var finished = false
    private var closed = false

    private fun releaseStreamLocked() {
        val stream = streamPtr ?: return
        streamPtr = null
        if (initialized) {
            initialized = false
            inflateEnd(stream.ptr)
        }
        nativeHeap.free(stream)
    }

    private fun ensureInitLocked(): z_stream {
        if (closed) throw IOException("Gzip stream closed")
        val existing = streamPtr
        if (initialized && existing != null) return existing
        val stream = nativeHeap.alloc<z_stream>().apply {
            memset(ptr, 0, sizeOf<z_stream>().convert())
            zalloc = null
            zfree = null
            opaque = null
            avail_in = 0u
            next_in = null
            avail_out = 0u
            next_out = null
        }
        streamPtr = stream
        // windowBits = 31 (15 + 16) enables gzip header + trailer decoding in Apple zlib.
        val rc = try {
            inflateInit2_(stream.ptr, 31, ZLIB_VERSION, sizeOf<z_stream>().convert())
        } catch (t: Throwable) {
            closed = true
            releaseStreamLocked()
            throw t
        }
        if (rc != Z_OK) {
            closed = true
            releaseStreamLocked()
            throw IOException("Failed to initialize gzip decompressor (code=$rc)")
        }
        initialized = true
        return stream
    }

    override fun read(sink: Buffer, byteCount: Long): Long {
        if (byteCount < 0L) throw IllegalArgumentException("byteCount < 0: $byteCount")
        if (byteCount == 0L) return 0L

        while (true) {
            var needMoreInput = false
            var compactSingleByte = false
            synchronized(lock) {
                if (closed) throw IOException("Gzip stream closed")
                if (finished) return -1L
                ensureInitLocked()
                if (memberEnded) {
                    val avail = inLen - inPos
                    needMoreInput = avail < 2
                    compactSingleByte = avail == 1
                } else {
                    needMoreInput = inPos >= inLen
                    compactSingleByte = false
                }
            }

            if (needMoreInput) {
                val readLimit = if (compactSingleByte) inBuf.size - 1 else inBuf.size
                val n = upstream.read(readScratch, 0, readLimit)
                synchronized(lock) {
                    if (closed) throw IOException("Gzip stream closed")
                    if (n < 0) {
                        finished = true
                        releaseStreamLocked()
                        if (memberEnded) return -1L
                        throw IOException("Truncated gzip stream")
                    }
                    if (n > 0) {
                        if (compactSingleByte && inLen - inPos == 1) {
                            inBuf[0] = inBuf[inPos]
                            readScratch.copyInto(inBuf, destinationOffset = 1, startIndex = 0, endIndex = n)
                            inPos = 0
                            inLen = 1 + n
                        } else {
                            readScratch.copyInto(inBuf, destinationOffset = 0, startIndex = 0, endIndex = n)
                            inPos = 0
                            inLen = n
                        }
                    }
                }
            }

            val produced = synchronized(lock) {
                if (closed) throw IOException("Gzip stream closed")
                if (finished) return -1L
                val stream = ensureInitLocked()

                if (memberEnded) {
                    val avail = inLen - inPos
                    if (avail < 2) return@synchronized 0
                    val b0 = inBuf[inPos].toInt() and 0xFF
                    val b1 = inBuf[inPos + 1].toInt() and 0xFF
                    if (b0 == 0x1F && b1 == 0x8B) {
                        val resetRc = inflateReset(stream.ptr)
                        if (resetRc != Z_OK) {
                            finished = true
                            releaseStreamLocked()
                            throw IOException("Failed to reset gzip decompressor for next member (code=$resetRc)")
                        }
                        memberEnded = false
                    } else {
                        // Trailing non-gzip bytes after a valid gzip member terminate the stream cleanly.
                        finished = true
                        releaseStreamLocked()
                        return -1L
                    }
                }

                if (inPos >= inLen) return@synchronized 0

                outBuf.usePinned { outPinned ->
                    inBuf.usePinned { inPinned ->
                        stream.next_in = inPinned.addressOf(inPos).reinterpret()
                        stream.avail_in = (inLen - inPos).convert()
                        val maxOut = byteCount.coerceAtMost(outBuf.size.toLong()).toInt().coerceAtLeast(1)
                        stream.next_out = outPinned.addressOf(0).reinterpret()
                        stream.avail_out = maxOut.convert()

                        val rc = inflate(stream.ptr, Z_NO_FLUSH)
                        val consumed = (inLen - inPos) - stream.avail_in.toInt()
                        inPos += consumed
                        val written = maxOut - stream.avail_out.toInt()

                        val outBytes = when (rc) {
                            Z_OK -> written
                            Z_STREAM_END -> {
                                memberEnded = true
                                written
                            }
                            Z_BUF_ERROR -> {
                                if (written == 0 && consumed == 0 && inPos < inLen) {
                                    finished = true
                                    releaseStreamLocked()
                                    throw IOException("Corrupt gzip stream (zlib Z_BUF_ERROR)")
                                }
                                written
                            }
                            Z_NEED_DICT, Z_DATA_ERROR, Z_MEM_ERROR, Z_STREAM_ERROR -> {
                                finished = true
                                releaseStreamLocked()
                                throw IOException("Corrupt gzip stream (zlib code=$rc)")
                            }
                            else -> if (written > 0) {
                                written
                            } else {
                                finished = true
                                releaseStreamLocked()
                                throw IOException("Gzip decompression error (code=$rc)")
                            }
                        }
                        if (outBytes > 0) {
                            sink.write(outBuf, 0, outBytes)
                        }
                        outBytes
                    }
                }
            }
            if (produced > 0) {
                return produced.toLong()
            }
        }
    }

    override fun timeout(): Timeout = upstream.timeout()

    override fun close() {
        val shouldCloseUpstream = synchronized(lock) {
            if (closed) {
                false
            } else {
                closed = true
                releaseStreamLocked()
                true
            }
        }
        if (shouldCloseUpstream) {
            runCatching { upstream.close() }
        }
    }
}

internal actual fun wrapGzipBufferedSource(source: BufferedSource): BufferedSource =
    AppleGzipSource(source).buffer()

internal actual fun wrapXzBufferedSource(source: BufferedSource): BufferedSource =
    PureXzSource(source).buffer()

@OptIn(ExperimentalForeignApi::class)
internal actual fun platformGzipCompress(input: ByteArray): ByteArray {
    val stream = nativeHeap.alloc<z_stream>().apply {
        memset(ptr, 0, sizeOf<z_stream>().convert())
        zalloc = null
        zfree = null
        opaque = null
    }
    var initialized = false
    try {
        // windowBits = 31 (15 + 16) emits an RFC 1952 gzip header and CRC32 trailer.
        val initRc = deflateInit2_(
            stream.ptr,
            Z_DEFAULT_COMPRESSION,
            Z_DEFLATED,
            31,
            8,
            Z_DEFAULT_STRATEGY,
            ZLIB_VERSION,
            sizeOf<z_stream>().convert(),
        )
        if (initRc != Z_OK) {
            throw IOException("Failed to initialize gzip compressor (code=$initRc)")
        }
        initialized = true
        val outBuffer = Buffer()
        val chunk = ByteArray(16_384)
        val inputToPin = if (input.isEmpty()) ByteArray(1) else input
        inputToPin.usePinned { inPinned ->
            stream.next_in = if (input.isEmpty()) null else inPinned.addressOf(0).reinterpret()
            stream.avail_in = input.size.convert()
            chunk.usePinned { outPinned ->
                while (true) {
                    stream.next_out = outPinned.addressOf(0).reinterpret()
                    stream.avail_out = chunk.size.convert()
                    val rc = deflate(stream.ptr, Z_FINISH)
                    val produced = chunk.size - stream.avail_out.toInt()
                    if (produced > 0) {
                        outBuffer.write(chunk, 0, produced)
                    }
                    when (rc) {
                        Z_STREAM_END -> break
                        Z_OK, Z_BUF_ERROR -> {
                            if (produced == 0 && rc == Z_BUF_ERROR) {
                                throw IOException("Gzip compression stalled (Z_BUF_ERROR)")
                            }
                        }
                        else -> throw IOException("Gzip compression error (code=$rc)")
                    }
                }
            }
        }
        return outBuffer.readByteArray()
    } finally {
        if (initialized) {
            deflateEnd(stream.ptr)
        }
        nativeHeap.free(stream)
    }
}
