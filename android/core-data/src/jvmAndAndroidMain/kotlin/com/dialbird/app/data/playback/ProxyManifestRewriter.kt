package com.dialbird.app.data.playback

import com.dialbird.app.data.net.ParsedHttpUrl
import com.dialbird.app.data.net.toParsedHttpUrlOrNull
import okhttp3.Response
import org.w3c.dom.Attr
import org.w3c.dom.Document
import org.w3c.dom.Element
import org.w3c.dom.Node
import org.xml.sax.InputSource
import org.xml.sax.SAXException
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.OutputStream
import java.io.StringReader
import java.nio.charset.StandardCharsets
import java.util.Locale
import javax.xml.XMLConstants
import javax.xml.parsers.DocumentBuilderFactory
import javax.xml.parsers.ParserConfigurationException
import javax.xml.transform.OutputKeys
import javax.xml.transform.TransformerFactory
import javax.xml.transform.TransformerConfigurationException
import javax.xml.transform.TransformerException
import javax.xml.transform.dom.DOMSource
import javax.xml.transform.stream.StreamResult

/**
 * HLS (`.m3u8`) and DASH (`.mpd`) manifest detection, sniffing, and proxy URL rewriter for
 * [OriginBoundPlaybackProxy].
 *
 * Enforces resolved-zone origin pinning and carries [ManifestLineage] (`leftLanZone` and
 * `stillSameOrigin`) forward into server-stored manifest sub-session records so public/cross-origin
 * manifests can never bounce sub-requests back into the private LAN zone or re-attach credentials.
 */
internal class ProxyManifestRewriter(
    private val buildQueryFetchUrl: (sessionId: String, upstreamUrl: String, lineage: ManifestLineage) -> String,
    private val buildDashTemplateFetchUrl: (
        sessionId: String,
        upstreamBaseDir: String,
        restoredTail: String,
        lineage: ManifestLineage,
    ) -> String,
    private val onManifestTarget: (sessionId: String, upstreamUrl: String) -> Unit,
) {
    internal data class ManifestLineage(
        val leftLanZone: Boolean,
        val stillSameOrigin: Boolean,
    )

    private data class ResolvedEntry(
        val url: ParsedHttpUrl,
        val lineage: ManifestLineage,
    )

    fun rewriteHlsPlaylistForProxy(
        manifestText: String,
        playlistBaseUrl: ParsedHttpUrl,
        session: OriginBoundPlaybackProxy.ProxySession,
        manifestLeftLanZone: Boolean = false,
        manifestStillSameOrigin: Boolean = ProxySsrfPolicy.isEquivalentSessionOrigin(
            OriginBoundPlaybackProxy.OriginKey.from(playlistBaseUrl),
            session,
        ),
    ): okio.Buffer? {
        val lines = manifestText.removePrefix("\uFEFF").lineSequence()
        val body = okio.Buffer()
        val out = ArrayList<String>(4)
        var emitted = false
        var uriCount = 0
        var expansion = 0L
        fun flushLines(): Boolean {
            for (line in out) {
                if (emitted) body.writeByte(10)
                body.writeUtf8(line)
                if (body.size > MAX_REWRITTEN_BYTES) return false
                emitted = true
            }
            out.clear()
            return true
        }
        // Indices in [out] of tags that describe only the next URI line (#EXTINF, #EXT-X-STREAM-INF, ...). When that
        // URI is dropped they are dropped too, so they cannot attach to the following entry.
        val pendingEntryTagIdx = ArrayList<Int>(4)
        // Set when a tag describing the next URI line was dropped: that entry is dropped as well.
        var dropNextEntry = false
        // The next URI line is a variant playlist (#EXT-X-STREAM-INF), not a media segment.
        var nextEntryIsPlaylist = false
        for (rawLine in lines) {
            // Retain only tags whose segment might still need to be dropped.
            if (pendingEntryTagIdx.isEmpty() && !flushLines()) return null
            if (out.size >= 256 || rawLine.length > 64 * 1024) return null
            val trimmed = rawLine.trim()
            if (trimmed.isEmpty()) {
                out.add(rawLine)
                continue
            }
            if (trimmed.startsWith("#")) {
                val isNextUriTag = isHlsNextUriTag(trimmed)
                // FFmpeg's hls demuxer (ff_parse_key_value) also accepts unquoted attribute values and a repeated
                // URI attribute overrides an earlier one. Such a URI cannot be rewritten, and FFmpeg would open it
                // itself (http is whitelisted for the demuxer), bypassing the proxy's origin/zone/DNS policy: the
                // whole tag is dropped, like a blocked quoted URI.
                if (UNQUOTED_URI_ATTR_RE.containsMatchIn(trimmed)) {
                    if (isNextUriTag) dropNextEntry = true
                    continue
                }
                if (trimmed.contains("URI=\"", ignoreCase = true)) {
                    var tooLarge = false
                    var blockedUri = false
                    val playlistTag = isHlsPlaylistUriTag(trimmed)
                    val rewrittenTag = URI_ATTR_RE.replace(rawLine) { mr ->
                        if (tooLarge || ++uriCount > MAX_HLS_ENTRIES) {
                            tooLarge = true
                            return@replace ""
                        }
                        val rawUri = mr.groupValues[1]
                        // FFmpeg unescapes backslashes inside quoted values, so its view of where the value ends
                        // would differ from this rewriter's: never emit such a tag.
                        val resolved = if ('\\' in rawUri) {
                            null
                        } else {
                            resolvePlaylistEntry(
                                rawUri = rawUri,
                                playlistBaseUrl = playlistBaseUrl,
                                session = session,
                                manifestLeftLanZone = manifestLeftLanZone,
                                manifestStillSameOrigin = manifestStillSameOrigin,
                            )
                        }
                        if (resolved == null) {
                            blockedUri = true
                            "URI=\"\""
                        } else {
                            if (playlistTag) onManifestTarget(session.sessionId, resolved.url.toString())
                            val url = buildQueryFetchUrl(session.sessionId, resolved.url.toString(), resolved.lineage)
                            expansion += url.length
                            if (expansion > MAX_REWRITTEN_BYTES) tooLarge = true
                            "URI=\"$url\""
                        }
                    }
                    if (tooLarge) return null
                    // A blocked URI is dropped with its whole tag: an empty URI="" would resolve to the playlist
                    // itself in FFmpeg (rendition/key/init-section fetched from the manifest URL).
                    if (blockedUri) {
                        if (isNextUriTag) dropNextEntry = true
                        continue
                    }
                    if (isNextUriTag) pendingEntryTagIdx.add(out.size)
                    out.add(rewrittenTag)
                } else {
                    if (isNextUriTag) pendingEntryTagIdx.add(out.size)
                    out.add(rawLine)
                }
                if (trimmed.startsWith("#EXT-X-STREAM-INF", ignoreCase = true)) nextEntryIsPlaylist = true
            } else {
                val resolved = if (dropNextEntry) {
                    null
                } else {
                    resolvePlaylistEntry(
                        rawUri = trimmed,
                        playlistBaseUrl = playlistBaseUrl,
                        session = session,
                        manifestLeftLanZone = manifestLeftLanZone,
                        manifestStillSameOrigin = manifestStillSameOrigin,
                    )
                }
                if (resolved != null) {
                    if (nextEntryIsPlaylist) onManifestTarget(session.sessionId, resolved.url.toString())
                    if (++uriCount > MAX_HLS_ENTRIES) return null
                    val url = buildQueryFetchUrl(session.sessionId, resolved.url.toString(), resolved.lineage)
                    expansion += url.length
                    if (expansion > MAX_REWRITTEN_BYTES) return null
                    out.add(url)
                } else {
                    for (i in pendingEntryTagIdx.indices.reversed()) {
                        out.removeAt(pendingEntryTagIdx[i])
                    }
                }
                pendingEntryTagIdx.clear()
                dropNextEntry = false
                nextEntryIsPlaylist = false
            }
        }
        return body.takeIf { flushLines() }
    }

    private class DashRewriteBudget {
        var elementCount: Int = 0
        var rewrittenUrlCount: Int = 0
        var rewrittenUrlChars: Long = 0L
        var exceeded: Boolean = false

        fun consumeElement(): Boolean {
            if (++elementCount > MAX_DASH_ELEMENTS) {
                exceeded = true
                return false
            }
            return true
        }

        fun consumeRewrittenUrl(url: String): Boolean {
            if (++rewrittenUrlCount > MAX_DASH_REWRITTEN_URLS) {
                exceeded = true
                return false
            }
            rewrittenUrlChars += url.length.toLong()
            if (rewrittenUrlChars > MAX_REWRITTEN_BYTES) {
                exceeded = true
                return false
            }
            return true
        }
    }

    private class RewriteBudgetExceededException : RuntimeException()

    private class BoundedUtf8OutputStream(private val maxBytes: Long) : OutputStream() {
        private val out = ByteArrayOutputStream()
        private var written: Long = 0L

        override fun write(b: Int) {
            if (++written > maxBytes) throw RewriteBudgetExceededException()
            out.write(b)
        }

        override fun write(b: ByteArray, off: Int, len: Int) {
            if (len <= 0) return
            written += len.toLong()
            if (written > maxBytes) throw RewriteBudgetExceededException()
            out.write(b, off, len)
        }

        fun toUtf8String(): String = String(out.toByteArray(), StandardCharsets.UTF_8)
    }

    /**
     * M03: Rewrites `[playlist]` (PLS) `FileN=` lines through [buildQueryFetchUrl] and drops blocked
     * entries so libmpv never opens upstream or LAN URLs directly outside the proxy.
     * Enforces entry-count and rewritten-byte caps matching [rewriteHlsPlaylistForProxy].
     * Returns `null` when no valid playable `FileN=` entry survives policy filtering or caps are exceeded.
     */
    fun rewritePlsPlaylistForProxy(
        manifestText: String,
        playlistBaseUrl: ParsedHttpUrl,
        session: OriginBoundPlaybackProxy.ProxySession,
        manifestLeftLanZone: Boolean = false,
        manifestStillSameOrigin: Boolean = ProxySsrfPolicy.isEquivalentSessionOrigin(
            OriginBoundPlaybackProxy.OriginKey.from(playlistBaseUrl),
            session,
        ),
    ): String? {
        val lines = manifestText.removePrefix("\uFEFF").lineSequence()
        val body = okio.Buffer()
        var emitted = false
        var rewrittenCount = 0
        fun emitLine(line: String): Boolean {
            if (emitted) body.writeByte(10)
            body.writeUtf8(line)
            if (body.size > MAX_REWRITTEN_BYTES) return false
            emitted = true
            return true
        }
        for (rawLine in lines) {
            if (rawLine.length > MAX_MANIFEST_LINE_CHARS) return null
            val match = PLS_FILE_LINE_RE.matchEntire(rawLine)
            if (match != null) {
                val rawUri = match.groupValues[2]
                val resolved = resolvePlaylistEntry(
                    rawUri = rawUri,
                    playlistBaseUrl = playlistBaseUrl,
                    session = session,
                    manifestLeftLanZone = manifestLeftLanZone,
                    manifestStillSameOrigin = manifestStillSameOrigin,
                )
                if (resolved != null) {
                    if (++rewrittenCount > MAX_PLS_ENTRIES) return null
                    val proxied = buildQueryFetchUrl(session.sessionId, resolved.url.toString(), resolved.lineage)
                    if (!emitLine("File$rewrittenCount=$proxied")) return null
                }
            } else {
                val trimmed = rawLine.trim()
                if (trimmed.startsWith("NumberOfEntries=", ignoreCase = true) ||
                    trimmed.startsWith("Title", ignoreCase = true) && trimmed.contains('=') ||
                    trimmed.startsWith("Length", ignoreCase = true) && trimmed.contains('=')
                ) {
                    continue
                }
                if (!emitLine(rawLine)) return null
            }
        }
        if (rewrittenCount == 0) return null
        if (!emitLine("NumberOfEntries=$rewrittenCount")) return null
        return body.readUtf8()
    }

    fun rewriteDashManifestForProxy(
        manifestText: String,
        manifestBaseUrl: ParsedHttpUrl,
        session: OriginBoundPlaybackProxy.ProxySession,
        manifestLeftLanZone: Boolean = false,
        manifestStillSameOrigin: Boolean = ProxySsrfPolicy.isEquivalentSessionOrigin(
            OriginBoundPlaybackProxy.OriginKey.from(manifestBaseUrl),
            session,
        ),
    ): String? {
        if (manifestText.length.toLong() > MAX_REWRITTEN_BYTES) return null
        val cleanXml = manifestText.trimStart('\uFEFF')
        if (!looksLikeDashMpdBody(cleanXml)) return null
        // Parse exactly the characters checked here, even when the XML declaration names
        // another encoding. Android does not implement the Xerces-specific feature flags.
        if ('\u0000' in cleanXml || cleanXml.contains("<!DOCTYPE", ignoreCase = true) ||
            cleanXml.contains("<!ENTITY", ignoreCase = true)) return null
        val doc: Document = try {
            val dbf = DocumentBuilderFactory.newInstance().apply {
                fun secureFeature(name: String, enabled: Boolean) {
                    try {
                        setFeature(name, enabled)
                    } catch (_: ParserConfigurationException) {
                        // The unconditional DTD check and rejecting resolver remain in force.
                    }
                }
                secureFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true)
                secureFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
                secureFeature("http://xml.org/sax/features/external-general-entities", false)
                secureFeature("http://xml.org/sax/features/external-parameter-entities", false)
                secureFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false)
                try {
                    isXIncludeAware = false
                } catch (_: UnsupportedOperationException) {
                    // Older JAXP factories do not implement XInclude at all.
                }
                isExpandEntityReferences = false
                isNamespaceAware = true
            }
            dbf.newDocumentBuilder().apply {
                setEntityResolver { _, _ -> throw SAXException("External DASH entities are forbidden") }
            }.parse(InputSource(StringReader(cleanXml)))
        } catch (_: Throwable) {
            return null
        }
        val root = doc.documentElement ?: return null
        if (!localXmlName(root).equals("MPD", ignoreCase = true)) return null

        val budget = DashRewriteBudget()
        rewriteDashElement(
            element = root,
            parentBaseUrl = manifestBaseUrl,
            session = session,
            parentLeftLanZone = manifestLeftLanZone,
            parentStillSameOrigin = manifestStillSameOrigin,
            budget = budget,
            depth = 0,
        )
        if (budget.exceeded) return null

        return try {
            val tf = TransformerFactory.newInstance().apply {
                try {
                    setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true)
                } catch (_: TransformerConfigurationException) {
                    // Identity transform of an already checked DOM, with no stylesheet.
                }
                setURIResolver { _, _ -> throw TransformerException("External DASH resources are forbidden") }
                runCatching { setAttribute("http://javax.xml.XMLConstants/property/accessExternalDTD", "") }
                runCatching { setAttribute("http://javax.xml.XMLConstants/property/accessExternalStylesheet", "") }
            }
            val transformer = tf.newTransformer().apply {
                setOutputProperty(OutputKeys.ENCODING, "UTF-8")
                setOutputProperty(OutputKeys.METHOD, "xml")
                val hasXmlDecl = cleanXml.trimStart().startsWith("<?xml", ignoreCase = true)
                setOutputProperty(OutputKeys.OMIT_XML_DECLARATION, if (hasXmlDecl) "no" else "yes")
            }
            val boundedOut = BoundedUtf8OutputStream(MAX_REWRITTEN_BYTES)
            transformer.transform(DOMSource(doc), StreamResult(boundedOut))
            boundedOut.toUtf8String()
        } catch (_: Throwable) {
            null
        }
    }

    private fun rewriteDashElement(
        element: Element,
        parentBaseUrl: ParsedHttpUrl,
        session: OriginBoundPlaybackProxy.ProxySession,
        parentLeftLanZone: Boolean,
        parentStillSameOrigin: Boolean,
        budget: DashRewriteBudget,
        depth: Int,
        inheritedUrls: Map<String, String> = emptyMap(),
    ) {
        if (budget.exceeded || depth > MAX_DASH_DEPTH || !budget.consumeElement()) {
            budget.exceeded = true
            return
        }
        val childElements = ArrayList<Element>()
        val childNodes = element.childNodes
        for (i in 0 until childNodes.length) {
            val node = childNodes.item(i)
            if (node.nodeType == Node.ELEMENT_NODE && node is Element) {
                childElements.add(node)
            }
        }

        // Capture unmodified templates before walking siblings. Resolving media on
        // the AdaptationSet alone would discard each Representation's BaseURL.
        val template = childElements.firstOrNull { localXmlName(it) == "SegmentTemplate" }
        val rawUrls = inheritedUrls.toMutableMap()
        if (template != null) {
            for (name in DASH_URL_ATTR_NAMES) {
                if (template.hasAttribute(name)) rawUrls[name] = template.getAttribute(name)
            }
        }
        if (localXmlName(element) == "Representation" && inheritedUrls.isNotEmpty() &&
            childElements.none { localXmlName(it) == "SegmentList" || localXmlName(it) == "SegmentBase" }
        ) {
            val local = template ?: element.ownerDocument.createElementNS(element.namespaceURI, "SegmentTemplate").also {
                element.appendChild(it)
                childElements.add(it)
            }
            // Inherit timing and SegmentTimeline via DASH itself. Copy URL attributes
            // only, so a large shared timeline is never cloned per rendition.
            for ((name, url) in inheritedUrls) if (!local.hasAttribute(name)) local.setAttribute(name, url)
        }

        var effectiveBaseUrl = parentBaseUrl
        var effectiveLeftLanZone = parentLeftLanZone
        var effectiveStillSameOrigin = parentStillSameOrigin
        var adoptedBase = false
        for (child in childElements) {
            if (budget.exceeded) return
            val name = localXmlName(child)
            if (name.equals("BaseURL", ignoreCase = true)) {
                if (!budget.consumeElement()) return
                val rawBase = child.textContent?.trim().orEmpty()
                if (rawBase.isEmpty()) continue
                val resolvedBase = resolvePlaylistEntry(
                    rawUri = rawBase,
                    playlistBaseUrl = parentBaseUrl,
                    session = session,
                    manifestLeftLanZone = parentLeftLanZone,
                    manifestStillSameOrigin = parentStillSameOrigin,
                )
                if (resolvedBase != null) {
                    if (!adoptedBase) {
                        effectiveBaseUrl = resolvedBase.url
                        effectiveLeftLanZone = resolvedBase.lineage.leftLanZone
                        effectiveStillSameOrigin = resolvedBase.lineage.stillSameOrigin
                        adoptedBase = true
                    }
                    val proxiedBase = buildQueryFetchUrl(
                        session.sessionId,
                        resolvedBase.url.toString(),
                        resolvedBase.lineage,
                    )
                    if (!budget.consumeRewrittenUrl(proxiedBase)) return
                    child.textContent = proxiedBase
                } else {
                    element.removeChild(child)
                }
            } else if (name.equals("Location", ignoreCase = true)) {
                if (!budget.consumeElement()) return
                val rawLoc = child.textContent?.trim().orEmpty()
                if (rawLoc.isEmpty()) continue
                val proxiedLoc = rewritePlaylistEntryUri(
                    rawUri = rawLoc,
                    playlistBaseUrl = effectiveBaseUrl,
                    session = session,
                    manifestLeftLanZone = effectiveLeftLanZone,
                    manifestStillSameOrigin = effectiveStillSameOrigin,
                )
                if (proxiedLoc != null) {
                    if (!budget.consumeRewrittenUrl(proxiedLoc)) return
                    child.textContent = proxiedLoc
                } else {
                    element.removeChild(child)
                }
            }
        }

        for (attrName in DASH_URL_ATTR_NAMES) {
            if (budget.exceeded) return
            if (element.hasAttribute(attrName)) {
                val rawVal = element.getAttribute(attrName).trim()
                if (rawVal.isNotEmpty()) {
                    val proxied = rewriteDashUrlAttribute(
                        rawAttr = rawVal,
                        activeBaseUrl = effectiveBaseUrl,
                        session = session,
                        manifestLeftLanZone = effectiveLeftLanZone,
                        manifestStillSameOrigin = effectiveStillSameOrigin,
                    )
                    if (proxied != null) {
                        if (!budget.consumeRewrittenUrl(proxied)) return
                        element.setAttribute(attrName, proxied)
                    } else {
                        element.removeAttribute(attrName)
                    }
                }
            }
        }
        val attrs = element.attributes
        for (i in attrs.length - 1 downTo 0) {
            if (budget.exceeded) return
            val attr = attrs.item(i)
            val attrLocal = attr.localName ?: attr.nodeName.substringAfter(':')
            if (attrLocal == "href" && attr.nodeName.contains(":")) {
                val rawHref = attr.nodeValue?.trim().orEmpty()
                if (rawHref.isNotEmpty() && !rawHref.startsWith("urn:", ignoreCase = true)) {
                    val proxied = rewritePlaylistEntryUri(
                        rawUri = rawHref,
                        playlistBaseUrl = effectiveBaseUrl,
                        session = session,
                        manifestLeftLanZone = effectiveLeftLanZone,
                        manifestStillSameOrigin = effectiveStillSameOrigin,
                    )
                    if (proxied != null) {
                        if (!budget.consumeRewrittenUrl(proxied)) return
                        attr.nodeValue = proxied
                    } else {
                        element.removeAttributeNode(attr as Attr)
                    }
                }
            }
        }

        for (child in childElements) {
            if (budget.exceeded) return
            val name = localXmlName(child)
            if (!name.equals("BaseURL", ignoreCase = true) && !name.equals("Location", ignoreCase = true)) {
                rewriteDashElement(
                    element = child,
                    parentBaseUrl = effectiveBaseUrl,
                    session = session,
                    parentLeftLanZone = effectiveLeftLanZone,
                    parentStillSameOrigin = effectiveStillSameOrigin,
                    budget = budget,
                    depth = depth + 1,
                    inheritedUrls = rawUrls,
                )
            }
        }
    }

    private fun rewriteDashUrlAttribute(
        rawAttr: String,
        activeBaseUrl: ParsedHttpUrl,
        session: OriginBoundPlaybackProxy.ProxySession,
        manifestLeftLanZone: Boolean,
        manifestStillSameOrigin: Boolean,
    ): String? {
        val trimmed = rawAttr.trim()
        if (trimmed.isEmpty()) return null
        if (trimmed.any { it.code < 0x20 || it == '\u007F' }) return null
        if (!DASH_TEMPLATE_TOKEN_RE.containsMatchIn(trimmed)) {
            return rewritePlaylistEntryUri(
                rawUri = trimmed,
                playlistBaseUrl = activeBaseUrl,
                session = session,
                manifestLeftLanZone = manifestLeftLanZone,
                manifestStillSameOrigin = manifestStillSameOrigin,
            )
        }
        val schemeMatch = EXPLICIT_SCHEME_RE.find(trimmed)
        if (schemeMatch != null) {
            val scheme = schemeMatch.groupValues[1].lowercase(Locale.ROOT)
            if (scheme != "http" && scheme != "https") {
                return null
            }
        }
        val tokens = ArrayList<String>()
        val substituted = DASH_TEMPLATE_TOKEN_RE.replace(trimmed) { mr ->
            val idx = tokens.size
            tokens.add(mr.value)
            "__DBTMPL_${idx}__"
        }
        val resolved = activeBaseUrl.resolve(substituted) ?: return null
        val entryLineage = evaluateEntryZoneAndLineage(
            resolved = resolved,
            playlistBaseUrl = activeBaseUrl,
            session = session,
            manifestLeftLanZone = manifestLeftLanZone,
            manifestStillSameOrigin = manifestStillSameOrigin,
        ) ?: return null
        if ("__DBTMPL_" in resolved.scheme || "__DBTMPL_" in resolved.host) return null

        val resolvedStr = resolved.toString()
        val firstTokenIdx = resolvedStr.indexOf("__DBTMPL_")
        if (firstTokenIdx < 0) {
            return buildQueryFetchUrl(session.sessionId, resolvedStr, entryLineage)
        }
        val authorityStart = resolvedStr.indexOf("://").let { if (it >= 0) it + 3 else return null }
        val authoritySlash = resolvedStr.indexOf('/', authorityStart)
        if (authoritySlash < 0 || firstTokenIdx <= authoritySlash) return null
        val queryIdx = resolvedStr.indexOf('?').let { if (it >= 0) it else resolvedStr.length }
        val searchLimit = minOf(firstTokenIdx, queryIdx)
        val splitSlash = resolvedStr.lastIndexOf('/', searchLimit)
        if (splitSlash < authoritySlash) return null

        val upstreamBaseDir = resolvedStr.substring(0, splitSlash + 1)
        val parsedDir = upstreamBaseDir.toParsedHttpUrlOrNull() ?: return null
        if (!ProxySsrfPolicy.isAllowedUpstreamUrl(parsedDir, session)) return null

        val rawTail = resolvedStr.substring(splitSlash + 1)
        var restoredTail = rawTail
        for ((idx, tok) in tokens.withIndex()) {
            restoredTail = restoredTail.replace("__DBTMPL_${idx}__", tok)
        }
        return buildDashTemplateFetchUrl(session.sessionId, upstreamBaseDir, restoredTail, entryLineage)
    }

    private fun resolvePlaylistEntry(
        rawUri: String,
        playlistBaseUrl: ParsedHttpUrl,
        session: OriginBoundPlaybackProxy.ProxySession,
        manifestLeftLanZone: Boolean,
        manifestStillSameOrigin: Boolean,
    ): ResolvedEntry? {
        val trimmed = rawUri.trim()
        if (trimmed.isEmpty()) return null
        if (trimmed.any { it.code < 0x20 || it == '\u007F' }) return null
        val schemeMatch = EXPLICIT_SCHEME_RE.find(trimmed)
        if (schemeMatch != null) {
            val scheme = schemeMatch.groupValues[1].lowercase(Locale.ROOT)
            if (scheme != "http" && scheme != "https") {
                return null
            }
        }
        val resolved = playlistBaseUrl.resolve(trimmed) ?: return null
        val lineage = evaluateEntryZoneAndLineage(
            resolved = resolved,
            playlistBaseUrl = playlistBaseUrl,
            session = session,
            manifestLeftLanZone = manifestLeftLanZone,
            manifestStillSameOrigin = manifestStillSameOrigin,
        ) ?: return null
        return ResolvedEntry(resolved, lineage)
    }

    private fun evaluateEntryZoneAndLineage(
        resolved: ParsedHttpUrl,
        playlistBaseUrl: ParsedHttpUrl,
        session: OriginBoundPlaybackProxy.ProxySession,
        manifestLeftLanZone: Boolean,
        manifestStillSameOrigin: Boolean,
    ): ManifestLineage? {
        if (!ProxySsrfPolicy.isAllowedUpstreamUrl(resolved, session)) return null
        // An https manifest (even one reached from an http session through a redirect) must not list http entries.
        if (ProxySsrfPolicy.isBlockedHttpsDowngrade(playlistBaseUrl, resolved, session)) return null

        val resolvedOrigin = OriginBoundPlaybackProxy.OriginKey.from(resolved)
        val resolvedIsLoopback = ProxySsrfPolicy.isLoopbackHttpUrl(resolved.toString())
        val baseOrigin = OriginBoundPlaybackProxy.OriginKey.from(playlistBaseUrl)
        val playlistInLanZone = session.allowPrivateLan &&
            !ProxySsrfPolicy.isLoopbackHostString(session.allowedOrigin.host) &&
            session.effectiveOriginZone() == OriginBoundPlaybackProxy.OriginIpZone.PRIVATE_LAN &&
            !manifestLeftLanZone &&
            manifestStillSameOrigin &&
            ProxySsrfPolicy.isEquivalentSessionOrigin(baseOrigin, session)

        if (!playlistInLanZone && !resolvedIsLoopback) {
            if (ProxySsrfPolicy.isPrivateOrTailscaleHostString(resolved.host)) {
                return null
            }
            // If this manifest came from outside the LAN zone (e.g. after redirecting to a public CDN),
            // block bouncing back to a private-LAN session origin (including split-horizon LAN hostnames).
            if (session.effectiveOriginZone() == OriginBoundPlaybackProxy.OriginIpZone.PRIVATE_LAN &&
                ProxySsrfPolicy.isEquivalentSessionOrigin(resolvedOrigin, session)
            ) {
                return null
            }
        }

        val entryStillSameOrigin = manifestStillSameOrigin &&
            ProxySsrfPolicy.isEquivalentSessionOrigin(resolvedOrigin, session)
        val entryLeftLanZone = manifestLeftLanZone || !playlistInLanZone || !entryStillSameOrigin
        return ManifestLineage(
            leftLanZone = entryLeftLanZone,
            stillSameOrigin = entryStillSameOrigin,
        )
    }

    private fun rewritePlaylistEntryUri(
        rawUri: String,
        playlistBaseUrl: ParsedHttpUrl,
        session: OriginBoundPlaybackProxy.ProxySession,
        manifestLeftLanZone: Boolean,
        manifestStillSameOrigin: Boolean,
    ): String? {
        val resolved = resolvePlaylistEntry(
            rawUri = rawUri,
            playlistBaseUrl = playlistBaseUrl,
            session = session,
            manifestLeftLanZone = manifestLeftLanZone,
            manifestStillSameOrigin = manifestStillSameOrigin,
        ) ?: return null
        return buildQueryFetchUrl(session.sessionId, resolved.url.toString(), resolved.lineage)
    }

    private fun localXmlName(el: Element): String =
        el.localName ?: el.tagName.substringAfter(':')

    companion object {
        private const val MAX_HLS_ENTRIES = 32_768
        private const val MAX_PLS_ENTRIES = 32_768
        private const val MAX_DASH_ELEMENTS = 32_768
        private const val MAX_DASH_REWRITTEN_URLS = 32_768
        private const val MAX_DASH_DEPTH = 64
        private const val MAX_MANIFEST_LINE_CHARS = 64 * 1024
        private const val MAX_REWRITTEN_BYTES = 8L * 1024L * 1024L
        internal const val HLS_SNIFF_BYTES = 1024L
        internal const val HLS_PLAYLIST_CONTENT_TYPE = "application/vnd.apple.mpegurl"

        private val EXPLICIT_SCHEME_RE = Regex("""^([A-Za-z][A-Za-z0-9+.\-]*):""")
        private val URI_ATTR_RE = Regex("""URI="([^"]*)"""", RegexOption.IGNORE_CASE)
        private val PLS_FILE_LINE_RE = Regex("""^(\s*File\d+\s*=\s*)(.+?)\s*$""", RegexOption.IGNORE_CASE)
        private val BLOCKED_MPV_PLAYLIST_PREFIXES = listOf("[reference]", "[internetshortcut]", "# mpv edl")
        private val HEADERLESS_URL_SCHEME_RE = Regex("""^(?:[A-Za-z][A-Za-z0-9+.\-]*://|//)""")

        /**
         * A `URI=` attribute whose value is not double-quoted. FFmpeg starts an attribute key after the tag's `:`,
         * a comma, whitespace or the closing quote of the previous value; matched case-insensitively (FFmpeg compares
         * case-sensitively) to stay on the safe side.
         */
        private val UNQUOTED_URI_ATTR_RE = Regex("""(?:^|[:,\s"])URI=(?!")""", RegexOption.IGNORE_CASE)
        private val DASH_TEMPLATE_TOKEN_RE = Regex("""\$[^$\r\n]*\$""")
        private val DASH_MPD_ROOT_RE = Regex("""<(?:[A-Za-z_][\w.\-]*:)?MPD\b""", RegexOption.IGNORE_CASE)
        private val DASH_URL_ATTR_NAMES = listOf("media", "initialization", "sourceURL", "index")

        /** HLS tags that apply only to the URI line that follows them. */
        private val HLS_NEXT_URI_TAGS = listOf(
            "#EXTINF",
            "#EXT-X-BYTERANGE",
            "#EXT-X-STREAM-INF",
            "#EXT-X-PROGRAM-DATE-TIME",
            "#EXT-X-GAP",
        )

        /** HLS tags whose URI attribute references another playlist (rendition / I-frame playlist), not media data. */
        private val HLS_PLAYLIST_URI_TAGS = listOf("#EXT-X-MEDIA", "#EXT-X-I-FRAME-STREAM-INF")

        internal fun isHlsPlaylistUriTag(trimmedLine: String): Boolean =
            HLS_PLAYLIST_URI_TAGS.any { tag ->
                trimmedLine.startsWith(tag, ignoreCase = true) &&
                    (trimmedLine.length == tag.length || trimmedLine[tag.length] == ':')
            }

        internal fun isHlsNextUriTag(trimmedLine: String): Boolean =
            HLS_NEXT_URI_TAGS.any { tag ->
                trimmedLine.startsWith(tag, ignoreCase = true) &&
                    (trimmedLine.length == tag.length || trimmedLine[tag.length] == ':')
            }

        /** True if [text] (after an optional BOM and leading whitespace) is an M3U/HLS playlist. */
        internal fun looksLikeHlsPlaylistText(text: String): Boolean =
            text.trimStart('\uFEFF', ' ', '\t', '\r', '\n').startsWith("#EXTM3U")

        internal fun isHlsPlaylistResponse(url: ParsedHttpUrl, contentType: String?): Boolean {
            val ct = contentType?.lowercase(Locale.ROOT).orEmpty()
            if ("mpegurl" in ct) return true
            return url.encodedPath.endsWith(".m3u8", ignoreCase = true)
        }

        internal fun isM3uOrPlsHint(url: ParsedHttpUrl, contentType: String?): Boolean {
            val ct = contentType?.lowercase(Locale.ROOT).orEmpty()
            if ("scpls" in ct || "audio/x-pls" in ct || "application/pls" in ct || "mpegurl" in ct) return true
            val path = url.encodedPath.lowercase(Locale.ROOT)
            return path.endsWith(".pls") || path.endsWith(".m3u") || path.endsWith(".m3u8") ||
                path.endsWith(".asx") || path.endsWith(".wax") || path.endsWith(".wvx")
        }

        internal fun isPlsPlaylistResponse(url: ParsedHttpUrl, contentType: String?): Boolean {
            val ct = contentType?.lowercase(Locale.ROOT).orEmpty()
            if ("scpls" in ct || "audio/x-pls" in ct || "application/pls" in ct) return true
            return url.encodedPath.endsWith(".pls", ignoreCase = true)
        }

        internal fun looksLikePlsPlaylistText(text: String): Boolean =
            text.trimStart('\uFEFF', ' ', '\t', '\r', '\n').startsWith("[playlist]", ignoreCase = true)

        /** True for mpv playlist/EDL formats that bypass our proxy if relayed raw (`M03`). */
        internal fun looksLikeBlockedMpvPlaylistText(text: String): Boolean {
            val trimmed = text.trimStart('\uFEFF', ' ', '\t', '\r', '\n').lowercase(Locale.ROOT)
            if (trimmed.isEmpty()) return false
            return BLOCKED_MPV_PLAYLIST_PREFIXES.any { trimmed.startsWith(it) }
        }

        /** True when a non-binary body under an M3U/PLS MIME or extension looks like a headerless URL list. */
        internal fun looksLikeHeaderlessPlaylistText(bytes: ByteArray, rawText: String): Boolean {
            if (bytes.isEmpty()) return false
            // Binary MPEG-TS starts with sync byte 0x47 or contains NUL bytes.
            if (bytes[0] == 0x47.toByte() || bytes.take(512).any { it == 0.toByte() }) return false
            val lines = rawText.removePrefix("\uFEFF").lineSequence()
                .map { it.trim() }
                .filter { it.isNotEmpty() && !it.startsWith("#") }
                .take(16)
                .toList()
            if (lines.isEmpty()) return false
            return lines.any { line ->
                HEADERLESS_URL_SCHEME_RE.containsMatchIn(line) ||
                    line.contains(".m3u8", ignoreCase = true) ||
                    line.contains(".ts", ignoreCase = true) ||
                    line.contains(".aac", ignoreCase = true) ||
                    line.contains(".mp3", ignoreCase = true) ||
                    line.startsWith("/")
            }
        }

        internal fun hasAmbiguousPlaylistPrefix(bytes: ByteArray, text: String): Boolean {
            if (bytes.size >= 2) {
                val first = bytes[0].toInt() and 0xff
                val second = bytes[1].toInt() and 0xff
                if ((first == 0xff && second == 0xfe) || (first == 0xfe && second == 0xff)) return true
            }
            if (bytes.size.toLong() < HLS_SNIFF_BYTES) return false
            val prefix = text.trimStart('\uFEFF', ' ', '\t', '\r', '\n', '\u000B', '\u000C')
            return prefix.length < 16 && listOf("#EXTM3U", "[playlist]", "[reference]", "[internetshortcut]", "# mpv edl")
                .any { it.startsWith(prefix, ignoreCase = true) }
        }

        internal fun peekPrefixBytes(resp: Response, maxBytes: Long = HLS_SNIFF_BYTES): ByteArray = try {
            resp.peekBody(maxBytes).bytes()
        } catch (_: IOException) {
            ByteArray(0)
        }

        internal fun isExplicitDashManifest(url: ParsedHttpUrl, contentType: String?): Boolean {
            val ct = contentType?.lowercase(Locale.ROOT).orEmpty()
            if ("dash+xml" in ct) return true
            return url.encodedPath.endsWith(".mpd", ignoreCase = true)
        }

        internal fun isCandidateXmlForDash(contentType: String?): Boolean {
            val ct = contentType?.lowercase(Locale.ROOT).orEmpty()
            return "xml" in ct && "ttml" !in ct
        }

        internal fun looksLikeDashMpdBody(rawText: String): Boolean {
            val sample = rawText.trimStart('\uFEFF', ' ', '\t', '\r', '\n').take(4096)
            if (sample.isEmpty()) return false
            return DASH_MPD_ROOT_RE.containsMatchIn(sample)
        }

        internal fun extractDashFetchTail(target: String): String? {
            val raw = target.trimStart('/')
            var slashes = 0
            for (i in raw.indices) {
                val ch = raw[i]
                if (ch == '?') return null
                if (ch == '/') {
                    slashes++
                    if (slashes == 4) {
                        return raw.substring(i + 1)
                    }
                }
            }
            return ""
        }

        internal fun isSafeRelativeFetchTail(tail: String): Boolean {
            if (tail.isEmpty()) return true
            if (tail.startsWith("/") || '\\' in tail) return false
            if (tail.any { it.code < 0x20 || it == '\u007F' }) return false
            if (EXPLICIT_SCHEME_RE.containsMatchIn(tail.substringBefore('?'))) return false
            val pathPart = tail.substringBefore('?').substringBefore('#')
            if (pathPart.split('/').any { it == ".." }) return false
            return true
        }
    }
}
