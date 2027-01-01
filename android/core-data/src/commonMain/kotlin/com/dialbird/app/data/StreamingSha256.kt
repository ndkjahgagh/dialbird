package com.dialbird.app.data

import okio.Buffer
import okio.ByteString
import okio.HashingSink
import okio.blackholeSink

/**
 * Reusable O(1)-memory streaming SHA-256 hasher backed by Okio [HashingSink.sha256].
 * Centralizes scratch buffering and null-delimited UTF-8 field framing across sync checkpoints,
 * playlist ingest digests, and EPG cache-scope hashes.
 */
internal class StreamingSha256 {
    private var sink = HashingSink.sha256(blackholeSink())
    private val scratch = Buffer()

    fun addUtf8(s: String): StreamingSha256 {
        scratch.writeUtf8(s)
        flushIfLarge()
        return this
    }

    fun addField(s: String): StreamingSha256 {
        scratch.writeUtf8(s).writeByte(0)
        flushIfLarge()
        return this
    }

    fun addByte(v: Int): StreamingSha256 {
        scratch.writeByte(v)
        flushIfLarge()
        return this
    }

    fun addBool(v: Boolean): StreamingSha256 = addByte(if (v) 1 else 0)

    fun addInt(v: Int): StreamingSha256 {
        scratch.writeInt(v)
        flushIfLarge()
        return this
    }

    fun addLong(v: Long): StreamingSha256 {
        scratch.writeLong(v)
        flushIfLarge()
        return this
    }

    fun addBytes(bytes: ByteArray, offset: Int = 0, byteCount: Int = bytes.size - offset): StreamingSha256 {
        var pos = offset
        val end = offset + byteCount
        while (pos < end) {
            val chunk = minOf(CHUNK_BYTES, end - pos)
            scratch.write(bytes, pos, chunk)
            flush()
            pos += chunk
        }
        return this
    }

    fun reset() {
        scratch.clear()
        sink = HashingSink.sha256(blackholeSink())
    }

    fun hash(): ByteString {
        flush()
        return sink.hash
    }

    fun hex(): String = hash().hex()

    fun base64(): String = hash().base64()

    fun base64Prefix(bytes: Int): String = hash().substring(0, bytes).base64()

    private fun flushIfLarge() {
        if (scratch.size >= FLUSH_THRESHOLD_BYTES) flush()
    }

    private fun flush() {
        if (scratch.size > 0L) {
            sink.write(scratch, scratch.size)
        }
    }

    companion object {
        private const val FLUSH_THRESHOLD_BYTES = 4096L
        private const val CHUNK_BYTES = 65_536
    }
}
