package com.dialbird.app.data.ingest

import okio.Buffer
import okio.buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.tukaani.xz.LZMA2Options
import org.tukaani.xz.XZ
import org.tukaani.xz.XZOutputStream
import java.io.ByteArrayOutputStream

class PureXzAndJsonParityJvmTest {
    @Test
    fun stateOnlyResetAfterRawChunkRestartsLiteralProbabilities() {
        fun entries(range: IntRange) = range.joinToString("") { i ->
            """<programme channel="ch.$i" start="20261204000000 +0000" stop="20261204010000 +0000"><title>Match #$i Highlights</title></programme>"""
        }
        val first = """<?xml version="1.0" encoding="UTF-8"?><tv>""" + entries(0 until 600)
        val second = entries(600 until 1200) + "</tv>"
        val out = ByteArrayOutputStream()
        XZOutputStream(out, LZMA2Options(3), XZ.CHECK_CRC64).use { xz ->
            xz.write(first.encodeToByteArray())
            xz.flush()
            xz.write(10)
            xz.flush()
            xz.write(second.encodeToByteArray())
        }
        val decoded = PureXzSource(Buffer().write(out.toByteArray())).buffer().use { it.readUtf8() }
        assertEquals("$first\n$second", decoded)
    }

    @Test
    fun pureXzSourceMatchesTukaaniXzAcrossLzma2AndUncompressedChunks() {
        val sampleXml = buildString {
            append("""<?xml version="1.0" encoding="UTF-8"?><tv>""")
            repeat(600) { i ->
                append("""<programme channel="ch.$i" start="20261204000000 +0000" stop="20261204010000 +0000"><title>Match #$i &amp; Highlights ⚽</title></programme>""")
            }
            append("</tv>")
        }
        val payload = sampleXml.toByteArray(Charsets.UTF_8)

        for (checkType in listOf(XZ.CHECK_CRC32, XZ.CHECK_CRC64, XZ.CHECK_NONE)) {
            val out = ByteArrayOutputStream()
            XZOutputStream(out, LZMA2Options(3), checkType).use { xz ->
                xz.write(payload)
            }
            val compressed = out.toByteArray()
            val buf = Buffer().write(compressed)
            val decoded = PureXzSource(buf).buffer().use { it.readByteArray() }
            assertEquals(sampleXml, decoded.decodeToString())
        }

        // Also verify incompressible random-like payload triggering LZMA2 uncompressed chunks
        val uncompressible = kotlin.random.Random(48291).nextBytes(90_000)
        val out2 = ByteArrayOutputStream()
        XZOutputStream(out2, LZMA2Options(1), XZ.CHECK_CRC64).use { xz ->
            xz.write(uncompressible)
        }
        assertTrue(out2.size() >= uncompressible.size)
        val dec2 = PureXzSource(Buffer().write(out2.toByteArray())).buffer().use { it.readByteArray() }
        assertTrue(uncompressible.contentEquals(dec2))
    }

    @Test
    fun pureJsonReaderHandlesXtreamEdgesLeniently() {
        val raw = ")]}'\n\uFEFF" + """
            {
              /* comment */
              "user_info": {
                "auth": 1,
                "status": "Active",
                "max_connections": "3",
                "allowed_output_formats": ["ts", "m3u8", true],
                extra_nested: {"skip": [1, {"a": "b"}], "z": null}
              },
              "items": [
                {"stream_id": 123, "name": "News \uD83C\uDF0D Café", "floatNum": 1.5, "bigNum": 999999999999}
              ]
            }
        """.trimIndent()
        PureJsonReader(Buffer().writeUtf8(raw), lenient = true).use { reader ->
            assertEquals(PureJsonToken.BEGIN_OBJECT, reader.peek())
            reader.beginObject()
            assertEquals("user_info", reader.nextName())
            reader.beginObject()
            var maxConn = ""
            val formats = mutableListOf<String>()
            while (reader.hasNext()) {
                when (reader.nextName()) {
                    "auth" -> assertEquals("1", reader.nextString())
                    "status" -> assertEquals("Active", reader.nextString())
                    "max_connections" -> maxConn = reader.nextString()
                    "allowed_output_formats" -> {
                        reader.beginArray()
                        while (reader.hasNext()) {
                            if (reader.peek() == PureJsonToken.BOOLEAN) {
                                assertTrue(reader.nextBoolean())
                            } else {
                                formats.add(reader.nextString())
                            }
                        }
                        reader.endArray()
                    }
                    else -> reader.skipValue()
                }
            }
            reader.endObject()
            assertEquals("3", maxConn)
            assertEquals(listOf("ts", "m3u8"), formats)

            assertEquals("items", reader.nextName())
            reader.beginArray()
            reader.beginObject()
            assertEquals("stream_id", reader.nextName())
            assertEquals("123", reader.nextString())
            assertEquals("name", reader.nextName())
            assertEquals("News \uD83C\uDF0D Café", reader.nextString())
            assertEquals("floatNum", reader.nextName())
            assertEquals("1.5", reader.nextString())
            assertEquals("bigNum", reader.nextName())
            assertEquals("999999999999", reader.nextString())
            reader.endObject()
            assertFalse(reader.hasNext())
            reader.endArray()
            assertFalse(reader.hasNext())
            reader.endObject()
            assertEquals(PureJsonToken.END_DOCUMENT, reader.peek())
        }
    }
}
