package com.dialbird.app.data.ingest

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
