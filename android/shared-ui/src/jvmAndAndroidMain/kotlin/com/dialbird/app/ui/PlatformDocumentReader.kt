package com.dialbird.app.ui

import java.io.ByteArrayOutputStream
import java.io.InputStream

internal fun InputStream.readBoundedDocumentText(maxBytes: Int): String? {
    if (maxBytes < 0) return null
    val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
    val output = ByteArrayOutputStream(minOf(maxBytes, buffer.size))
    var remaining = maxBytes.toLong()
    while (true) {
        val count = read(buffer, 0, minOf(buffer.size.toLong(), remaining + 1).toInt())
        if (count == -1) return output.toString(Charsets.UTF_8.name())
        if (count == 0 || count > remaining) return null
        output.write(buffer, 0, count)
        remaining -= count
    }
}
