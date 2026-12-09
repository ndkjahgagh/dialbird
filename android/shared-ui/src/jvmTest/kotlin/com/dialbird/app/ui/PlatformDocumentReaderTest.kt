package com.dialbird.app.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PlatformDocumentReaderTest {
    @Test
    fun acceptsExactUtf8ByteLimitIncludingEmpty() {
        val bytes = "€é".toByteArray(Charsets.UTF_8)
        assertEquals("€é", bytes.inputStream().use { it.readBoundedDocumentText(bytes.size) })
        assertNull(bytes.inputStream().use { it.readBoundedDocumentText(bytes.size - 1) })
        assertEquals("", byteArrayOf().inputStream().use { it.readBoundedDocumentText(0) })
    }

    @Test
    fun stopsAtTheFirstSurplusByteWithoutRelyingOnReportedSize() {
        val limit = DEFAULT_BUFFER_SIZE
        val bytes = ByteArray(limit * 3)
        bytes.inputStream().use { stream ->
            assertNull(stream.readBoundedDocumentText(limit))
            assertEquals(bytes.size - limit - 1, stream.available())
        }
    }
}
