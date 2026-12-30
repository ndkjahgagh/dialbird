package com.dialbird.app.localmedia

import com.dialbird.app.data.config.PlatformCrypto
import com.dialbird.app.data.db.LocalMediaAssetEntity

/**
 * Narrow, strictly read-only KMP filesystem adapter implemented per platform
 * (Android SAF, Desktop local FS, Apple security-scoped bookmarks).
 *
 * Implementations MUST NEVER expose or perform write/delete operations on user storage.
 */
interface LocalMediaPlatformFs {
    val deviceId: String

    suspend fun probeRoot(platformAccessRef: String, scope: LocalRootScope): LocalRootProbeResult

    suspend fun enumerateDirectoryBatches(
        platformAccessRef: String,
        batchSize: Int = 64,
        onBatch: suspend (List<LocalMediaFsEntry>) -> Unit,
    )

    suspend fun inspectSingleFile(platformAccessRef: String): LocalMediaFsEntry?

    suspend fun computeLightweightFingerprint(
        platformAccessRef: String,
        relativePath: String,
        providerFileId: String = "",
        sizeBytes: Long = 0L,
    ): String

    fun resolvePlayableUri(rootAccessRef: String, asset: LocalMediaAssetEntity): String?
}

/**
 * Deterministic pure-Kotlin lightweight media fingerprinter combining file size with head and tail samples.
 *
 * Uses [PlatformCrypto.sha256] (KMP-safe across Android, JVM, and Apple Native) with explicit
 * length-prefixed framing so head/tail splits cannot collide.
 */
object LocalMediaFingerprinter {
    /** Recommended sample window size read from the start and end of each local media file. */
    const val SAMPLE_WINDOW_BYTES: Int = 64 * 1024

    private val VERSION_TAG = "lmfp1:".encodeToByteArray()
    private val HEX_CHARS = "0123456789abcdef".toCharArray()

    /**
     * Produces a deterministic 64-char lowercase SHA-256 hex digest from [sizeBytes], [headBytes],
     * and [tailBytes]. Returns `""` only when [sizeBytes] is negative.
     */
    fun buildFingerprint(
        sizeBytes: Long,
        headBytes: ByteArray,
        tailBytes: ByteArray,
    ): String {
        if (sizeBytes < 0L) return ""
        val totalLen = VERSION_TAG.size + 8 + 4 + headBytes.size + 4 + tailBytes.size
        val payload = ByteArray(totalLen)
        var pos = 0
        VERSION_TAG.copyInto(payload, destinationOffset = pos)
        pos += VERSION_TAG.size
        writeLongBe(payload, pos, sizeBytes)
        pos += 8
        writeIntBe(payload, pos, headBytes.size)
        pos += 4
        headBytes.copyInto(payload, destinationOffset = pos)
        pos += headBytes.size
        writeIntBe(payload, pos, tailBytes.size)
        pos += 4
        tailBytes.copyInto(payload, destinationOffset = pos)
        return toLowerHex(PlatformCrypto.sha256(payload))
    }

    private fun writeLongBe(dst: ByteArray, offset: Int, value: Long) {
        for (i in 0 until 8) {
            dst[offset + i] = ((value ushr ((7 - i) * 8)) and 0xFFL).toByte()
        }
    }

    private fun writeIntBe(dst: ByteArray, offset: Int, value: Int) {
        for (i in 0 until 4) {
            dst[offset + i] = ((value ushr ((3 - i) * 8)) and 0xFF).toByte()
        }
    }

    private fun toLowerHex(bytes: ByteArray): String {
        val out = CharArray(bytes.size * 2)
        for (i in bytes.indices) {
            val v = bytes[i].toInt() and 0xFF
            out[i * 2] = HEX_CHARS[v ushr 4]
            out[i * 2 + 1] = HEX_CHARS[v and 0x0F]
        }
        return out.concatToString()
    }
}
