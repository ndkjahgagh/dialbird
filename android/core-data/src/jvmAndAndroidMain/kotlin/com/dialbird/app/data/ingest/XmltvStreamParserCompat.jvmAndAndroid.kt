package com.dialbird.app.data.ingest

import com.dialbird.app.data.db.EpgProgramEntity
import okio.buffer
import okio.source
import java.io.InputStream
import java.nio.charset.Charset

internal actual fun platformResolveSingleByteCharsetTable(charsetName: String): CharArray? {
    val cs = runCatching { Charset.forName(charsetName) }.getOrNull() ?: return null
    val isSingleByte = runCatching { cs.newEncoder().maxBytesPerChar() <= 1.0f }.getOrDefault(false)
    if (!isSingleByte) return null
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
}
