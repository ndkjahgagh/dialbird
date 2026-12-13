package com.dialbird.app.plex

import java.io.StringReader
import javax.xml.parsers.SAXParserFactory
import org.xml.sax.Attributes
import org.xml.sax.InputSource
import org.xml.sax.SAXException
import org.xml.sax.helpers.DefaultHandler

internal actual fun parseOwnedPlexServerIds(xml: String): Set<String> {
    val ids = mutableSetOf<String>()
    val handler = object : DefaultHandler() {
        private var depth = 0

        override fun resolveEntity(publicId: String?, systemId: String?): InputSource =
            throw SAXException("External XML entities are disabled")

        override fun startElement(uri: String, localName: String, qName: String, attributes: Attributes) {
            depth++
            if (depth == 1 && qName != "MediaContainer") throw SAXException("Unexpected server directory")
            if (depth != 2 || qName != "Server") return
            val owned = attributes.getValue("owned")
            if (owned != "1" && !owned.equals("true", ignoreCase = true)) return
            val id = attributes.getValue("machineIdentifier") ?: attributes.getValue("clientIdentifier")
            if (!id.isNullOrBlank()) ids.add(id.trim())
        }

        override fun endElement(uri: String, localName: String, qName: String) {
            depth--
        }
    }
    try {
        SAXParserFactory.newInstance().newSAXParser().parse(InputSource(StringReader(xml)), handler)
    } catch (_: SAXException) {
        // A truncated document must not confirm any IDs parsed before the error.
        return emptySet()
    }
    return ids
}
