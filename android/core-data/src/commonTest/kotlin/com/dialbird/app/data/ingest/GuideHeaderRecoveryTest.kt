package com.dialbird.app.data.ingest

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import okio.Buffer
import okio.IOException
import okio.Source
import okio.Timeout
import okio.buffer

class GuideHeaderRecoveryTest {
    @Test
    fun cp1254PunctuationAndTurkishLettersDoNotUseIsoC1Controls() {
        for (encoding in listOf("windows-1254", "CP1254")) {
            val xml = Buffer()
                .writeUtf8("""<?xml version="1.0" encoding="$encoding"?><tv><programme channel="news" start="20261221080000 +0000" stop="20261221090000 +0000"><title>""")
                .writeByte(0x93).writeByte(0x80).writeByte(0xD0).writeByte(0x94)
                .writeUtf8("</title></programme></tv>")
            val result = mutableListOf<String>()
            XmltvStreamParser.parseAndStreamBatches(xml, "fixture", setOf("news"), 0L, 2_000_000_000L) {
                result.addAll(it.map { row -> row.title })
            }
            assertEquals(listOf("\u201C\u20AC\u011E\u201D"), result)
        }
        assertEquals('\u0080', platformResolveSingleByteCharsetTable("ISO-8859-9")!![0x80])
    }

    @Test
    fun interruptedGzipHeaderClosesThePreparedSource() {
        // Exercise an eager JVM header read and a later read during charset detection.
        for (length in listOf(6, 10)) verifyInterruptedRead(length)
    }

    private fun verifyInterruptedRead(headerLength: Int) {
        var sent = false
        var closed = false
        val source = object : Source {
            override fun timeout() = Timeout.NONE
            override fun close() { closed = true }
            override fun read(sink: Buffer, byteCount: Long): Long {
                if (sent) throw IOException("interrupted header")
                sent = true
                sink.write(byteArrayOf(0x1f, 0x8b.toByte(), 8, 0, 0, 0, 0, 0, 0, 0), 0, headerLength)
                return headerLength.toLong()
            }
        }
        assertFailsWith<IOException> {
            XmltvStreamParser.parseAndStreamBatches(source.buffer(), "fixture", setOf("news"), 0L, 2_000_000_000L) {}
        }
        assertTrue(closed)
    }
}
