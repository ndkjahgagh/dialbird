package com.dialbird.app.data.ingest

internal actual fun platformResolveSingleByteCharsetTable(charsetName: String): CharArray? {
    val norm = charsetName.trim().uppercase().replace('_', '-')
    return when (norm) {
        "ISO-8859-15", "LATIN9", "LATIN-9" -> CharArray(256) { i ->
            when (i) {
                0xA4 -> '\u20AC'
                0xA6 -> '\u0160'
                0xA8 -> '\u0161'
                0xB4 -> '\u017D'
                0xB8 -> '\u017E'
                0xBC -> '\u0152'
                0xBD -> '\u0153'
                0xBE -> '\u0178'
                else -> i.toChar()
            }
        }
        "ISO-8859-1", "ISO8859-1", "LATIN1", "US-ASCII", "ASCII" -> CharArray(256) { it.toChar() }
        else -> null
    }
}

@Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")
actual open class XmltvStreamParserBase actual constructor()
