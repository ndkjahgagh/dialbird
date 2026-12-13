package com.dialbird.app.plex

import java.io.StringReader
import javax.xml.XMLConstants
import javax.xml.parsers.ParserConfigurationException
import javax.xml.parsers.SAXParserFactory
import org.xml.sax.Attributes
import org.xml.sax.InputSource
import org.xml.sax.SAXException
import org.xml.sax.SAXNotRecognizedException
import org.xml.sax.SAXNotSupportedException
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
        val factory = SAXParserFactory.newInstance().apply {
            isNamespaceAware = false
            try {
                isXIncludeAware = false
            } catch (_: UnsupportedOperationException) {
                // Android's Expat factory has no XInclude support, even for setting false.
            }
            setOptionalFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true)
            setOptionalFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
            setOptionalFeature("http://xml.org/sax/features/external-general-entities", false)
            setOptionalFeature("http://xml.org/sax/features/external-parameter-entities", false)
            setOptionalFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false)
        }
        factory.newSAXParser().parse(InputSource(StringReader(xml)), handler)
    } catch (_: SAXException) {
        // A truncated or DOCTYPE/entity-bearing document must not confirm any IDs parsed before the error.
        return emptySet()
    } catch (_: ParserConfigurationException) {
        return emptySet()
    }
    return ids
}

private fun SAXParserFactory.setOptionalFeature(name: String, value: Boolean) {
    try {
        setFeature(name, value)
    } catch (_: SAXNotRecognizedException) {
        // Older Android Expat parsers may not recognize every Xerces-specific feature flag;
        // caller-side DOCTYPE rejection and resolveEntity still fail closed.
    } catch (_: SAXNotSupportedException) {
        // Same as above.
    } catch (_: ParserConfigurationException) {
        // Some providers use this for an unsupported optional feature.
    } catch (_: UnsupportedOperationException) {
        // The factory may lack a feature setter. Parser creation and parsing still fail closed.
    }
}
