package com.dialbird.app.data.ingest

/**
 * Appends a Unicode scalar value [codePoint] to [out] as UTF-16 code units, replacing invalid
 * or lone-surrogate code points with `U+FFFD`.
 */
internal fun appendUtf16CodePoint(out: StringBuilder, codePoint: Int) {
    when {
        codePoint in 0..0xFFFF && codePoint !in 0xD800..0xDFFF -> out.append(codePoint.toChar())
        codePoint in 0x10000..0x10FFFF -> {
            val u = codePoint - 0x10000
            out.append((0xD800 or (u ushr 10)).toChar())
            out.append((0xDC00 or (u and 0x3FF)).toChar())
        }
        else -> out.append('\uFFFD')
    }
}
