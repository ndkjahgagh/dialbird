package com.dialbird.app.data.ingest

import com.dialbird.app.data.db.EpgProgramEntity
import okio.buffer
import okio.source
import java.io.BufferedInputStream
import java.io.InputStream
import java.nio.charset.Charset

internal actual fun platformResolveSingleByteCharsetTable(charsetName: String): CharArray? {
    val cs = runCatching { Charset.forName(charsetName) }.getOrNull() ?: return null
    val asciiCompatible = runCatching {
        "<".toByteArray(cs).contentEquals(byteArrayOf(0x3C))
    }.getOrDefault(false)
    if (!asciiCompatible) return null
    return CharArray(256) { i ->
        String(byteArrayOf(i.toByte()), cs).firstOrNull() ?: '\uFFFD'
    }
}

@Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")
actual open class XmltvStreamParserBase actual constructor() {
    fun parseAndStreamBatches(
        rawStream: InputStream,
        sourceId: String,
        activeTvgIdsLower: Set<String>,
        windowStartEpochSec: Long,
        windowEndEpochSec: Long,
        epgOffsetMinutes: Int = 0,
        displayNameToTvgIdLower: Map<String, String> = emptyMap(),
        batchSize: Int = 500,
        fallbackCharset: Charset? = null,
        fallbackTargets: List<XmltvFallbackTarget> = emptyList(),
        onBatch: (List<EpgProgramEntity>) -> Unit,
    ): XmltvParseStats = XmltvStreamParser.parseAndStreamBatches(
        source = rawStream.source().buffer(),
        sourceId = sourceId,
        activeTvgIdsLower = activeTvgIdsLower,
        windowStartEpochSec = windowStartEpochSec,
        windowEndEpochSec = windowEndEpochSec,
        epgOffsetMinutes = epgOffsetMinutes,
        displayNameToTvgIdLower = displayNameToTvgIdLower,
        batchSize = batchSize,
        fallbackCharsetName = fallbackCharset?.name(),
        fallbackTargets = fallbackTargets,
        onBatch = onBatch,
    )

    fun detectCharsetAndSkipBom(stream: BufferedInputStream, fallbackCharset: Charset? = null): Charset {
        val sniffBytes = 1024
        stream.mark(sniffBytes)
        val buf = ByteArray(sniffBytes)
        var n = 0
        while (n < buf.size) {
            val r = stream.read(buf, n, buf.size - n)
            if (r <= 0) break
            n += r
        }
        stream.reset()
        if (n == 0) return fallbackCharset ?: Charsets.UTF_8

        fun u(i: Int): Int = buf[i].toInt() and 0xFF
        fun skipExact(count: Int) {
            var rem = count
            while (rem > 0) {
                if (stream.read() < 0) break
                rem--
            }
        }
        if (n >= 4 && u(0) == 0x00 && u(1) == 0x00 && u(2) == 0xFE && u(3) == 0xFF) {
            runCatching { Charset.forName("UTF-32BE") }.getOrNull()?.let { skipExact(4); return it }
        }
        if (n >= 4 && u(0) == 0xFF && u(1) == 0xFE && u(2) == 0x00 && u(3) == 0x00) {
            runCatching { Charset.forName("UTF-32LE") }.getOrNull()?.let { skipExact(4); return it }
        }
        if (n >= 3 && u(0) == 0xEF && u(1) == 0xBB && u(2) == 0xBF) {
            skipExact(3); return Charsets.UTF_8
        }
        if (n >= 2 && u(0) == 0xFE && u(1) == 0xFF) {
            skipExact(2); return Charsets.UTF_16BE
        }
        if (n >= 2 && u(0) == 0xFF && u(1) == 0xFE) {
            skipExact(2); return Charsets.UTF_16LE
        }
        val encodingMatch = Regex("""\bencoding\s*=\s*(?:"([A-Za-z][A-Za-z0-9._+-]*)"|'([A-Za-z][A-Za-z0-9._+-]*)')""")
            .find(String(buf, 0, n, Charsets.ISO_8859_1))
        val encName = encodingMatch?.let { it.groupValues[1].ifEmpty { it.groupValues[2] } }
        if (!encName.isNullOrBlank()) {
            val declared = runCatching { Charset.forName(encName) }.getOrNull()
            if (declared != null && runCatching { "<".toByteArray(declared).contentEquals(byteArrayOf(0x3C)) }.getOrDefault(false)) {
                return declared
            }
        }
        return if (fallbackCharset != null && runCatching { "<".toByteArray(fallbackCharset).contentEquals(byteArrayOf(0x3C)) }.getOrDefault(false)) {
            fallbackCharset
        } else {
            Charsets.UTF_8
        }
    }
}
