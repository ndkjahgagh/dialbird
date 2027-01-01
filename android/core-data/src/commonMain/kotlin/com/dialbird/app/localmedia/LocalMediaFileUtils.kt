package com.dialbird.app.localmedia

/**
 * Shared KMP-safe utilities for local-media MIME inference, display-name sanitization,
 * relative-path safety validation, bounded prefix reads, and head/tail fingerprinting (G01).
 */
object LocalMediaFileUtils {
    /** Returns the canonical MIME type for supported video and subtitle extensions, or `""` if unknown. */
    fun guessMimeType(fileName: String): String =
        when (LocalMediaPathUtils.extensionOf(fileName)) {
            "mp4", "m4v" -> "video/mp4"
            "mkv" -> "video/x-matroska"
            "webm" -> "video/webm"
            "ts", "m2ts" -> "video/mp2t"
            "mov" -> "video/quicktime"
            "avi" -> "video/x-msvideo"
            "srt" -> "application/x-subrip"
            "vtt" -> "text/vtt"
            "ttml" -> "application/ttml+xml"
            "ass", "ssa" -> "text/x-ssa"
            else -> ""
        }

    /**
     * Strips control/bidi characters, replaces path separators (`/`, `\`) with `_`, trims surrounding
     * whitespace and trailing dots while preserving leading dots on dotfiles (e.g. `.hidden.mp4`),
     * and rejects bare `"."`, `".."`, or dot-only names by returning `""`.
     */
    fun sanitizeDisplayName(raw: String): String {
        val cleaned = raw
            .filterNot {
                it.isISOControl() ||
                    it in '\u200E'..'\u200F' ||
                    it in '\u202A'..'\u202E' ||
                    it in '\u2066'..'\u2069'
            }
            .replace('/', '_')
            .replace('\\', '_')
            .trim()
            .trimEnd('.')
            .trim()
        return if (cleaned.isEmpty() || cleaned == "." || cleaned == ".." || cleaned.all { it == '.' }) "" else cleaned
    }

    /**
     * Validates a canonical forward-slash relative media path (G01):
     * rejects blank strings, NUL/control chars, `:`, NTFS alternate data streams, `\`, leading/trailing `/`,
     * empty segments (`//`), `.`, and `..`.
     */
    fun isSafeRelativeMediaPath(path: String): Boolean {
        if (path.isEmpty()) return false
        if (path.startsWith('/') || path.endsWith('/')) return false
        for (ch in path) {
            if (ch == '\u0000' || ch.code < 0x20 || ch == '\u007F' || ch == ':' || ch == '\\') {
                return false
            }
        }
        for (seg in path.split('/')) {
            if (seg.isEmpty() || seg == "." || seg == "..") return false
        }
        return true
    }

    /**
     * Reads up to [targetLength] bytes into [buffer] by looping [readFn] until full or EOF (`<= 0`).
     * Safe for non-seekable streams (e.g., Android SAF `FileInputStream`) that return short reads.
     */
    fun readFixedPrefixFully(
        readFn: (buffer: ByteArray, offset: Int, length: Int) -> Int,
        buffer: ByteArray,
        targetLength: Int = buffer.size,
    ): Int {
        val limit = targetLength.coerceIn(0, buffer.size)
        var total = 0
        while (total < limit) {
            val read = readFn(buffer, total, limit - total)
            if (read <= 0) break
            total += read
        }
        return total
    }

    /**
     * Shared bounded head/tail SHA-256 fingerprint computation delegating framing to
     * [LocalMediaFingerprinter.buildFingerprint].
     *
     * - `sizeBytes < 0L`: returns `""`.
     * - `sizeBytes == 0L`: hashes empty head and tail with length `0`.
     * - `sizeBytes <= windowBytes`: calls [readHead] once and reuses head as tail.
     * - `sizeBytes > windowBytes`: calls [readHead] for the first window and [readAt] for the trailing window.
     * Returns `""` if a non-empty file yields zero bytes on read.
     */
    fun computeBoundedHeadTailFingerprint(
        sizeBytes: Long,
        readAt: (offset: Long, dst: ByteArray) -> Int,
        readHead: (dst: ByteArray) -> Int = { dst -> readAt(0L, dst) },
        windowBytes: Int = LocalMediaFingerprinter.SAMPLE_WINDOW_BYTES,
    ): String {
        if (sizeBytes < 0L) return ""
        val safeWindow = windowBytes.coerceAtLeast(1)
        if (sizeBytes == 0L) {
            return LocalMediaFingerprinter.buildFingerprint(0L, ByteArray(0), ByteArray(0))
        }
        val headLen = minOf(sizeBytes, safeWindow.toLong()).toInt()
        val headBuf = ByteArray(headLen)
        val headRead = readHead(headBuf).coerceIn(0, headLen)
        if (headRead <= 0) return ""
        val effectiveHead = if (headRead == headLen) headBuf else headBuf.copyOf(headRead)

        val effectiveTail = if (sizeBytes > safeWindow.toLong()) {
            val tailLen = minOf(sizeBytes, safeWindow.toLong()).toInt()
            val tailBuf = ByteArray(tailLen)
            val tailRead = readAt(sizeBytes - tailLen.toLong(), tailBuf).coerceIn(0, tailLen)
            if (tailRead <= 0) return ""
            if (tailRead == tailLen) tailBuf else tailBuf.copyOf(tailRead)
        } else {
            effectiveHead
        }
        return LocalMediaFingerprinter.buildFingerprint(sizeBytes, effectiveHead, effectiveTail)
    }
}
