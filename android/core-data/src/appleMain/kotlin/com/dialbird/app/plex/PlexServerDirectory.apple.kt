package com.dialbird.app.plex

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.convert
import kotlinx.cinterop.usePinned
import platform.Foundation.NSData
import platform.Foundation.NSXMLParser
import platform.Foundation.NSXMLParserDelegateProtocol
import platform.Foundation.dataWithBytes
import platform.darwin.NSObject
import platform.darwin.NSUInteger

@OptIn(ExperimentalForeignApi::class)
internal actual fun parseOwnedPlexServerIds(xml: String): Set<String> {
    if (xml.isBlank()) return emptySet()
    val bytes = xml.encodeToByteArray()
    val data = bytes.usePinned { pinned ->
        NSData.dataWithBytes(pinned.addressOf(0), bytes.size.convert<NSUInteger>())
    }
    val directory = PlexDirectoryDelegate()
    val parser = NSXMLParser(data)
    parser.shouldResolveExternalEntities = false
    parser.delegate = directory
    // A malformed tail must invalidate even the entries already delivered to the delegate.
    return if (parser.parse() && parser.parserError == null) directory.ids else emptySet()
}

private class PlexDirectoryDelegate : NSObject(), NSXMLParserDelegateProtocol {
    val ids = mutableSetOf<String>()
    private var depth = 0
    private var isMediaContainer = false

    override fun parser(
        parser: NSXMLParser,
        didStartElement: String,
        namespaceURI: String?,
        qualifiedName: String?,
        attributes: Map<Any?, *>,
    ) {
        depth++
        if (depth == 1) isMediaContainer = didStartElement == "MediaContainer"
        if (!isMediaContainer || depth != 2 || didStartElement != "Server") return

        val owned = (attributes["owned"] as? String)?.trim()
        if (owned != "1" && !owned.equals("true", ignoreCase = true)) return
        val id = (attributes["machineIdentifier"] ?: attributes["clientIdentifier"]) as? String
        if (!id.isNullOrBlank()) ids.add(id.trim())
    }

    override fun parser(
        parser: NSXMLParser,
        didEndElement: String,
        namespaceURI: String?,
        qualifiedName: String?,
    ) {
        depth--
    }
}
