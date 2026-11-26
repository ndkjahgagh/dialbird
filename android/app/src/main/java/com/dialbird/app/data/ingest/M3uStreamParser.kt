package com.dialbird.app.data.ingest

import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.config.UrlRedactionContext
import com.dialbird.app.data.db.SportsReplayEntity
import com.dialbird.app.data.mapping.MappedChannelCandidate
import com.dialbird.app.data.mapping.SmartChannelMapper
import com.dialbird.app.data.mapping.SportsReplayFilter
import java.io.BufferedInputStream
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.io.InputStreamReader
import java.io.Reader
import java.security.MessageDigest
import java.util.Locale
import java.util.zip.GZIPInputStream

internal class BoundedInputStream(
    delegate: InputStream,
    private val maxBytes: Long,
) : FilterInputStream(delegate) {
    private var bytesRead = 0L

    override fun read(): Int {
        SyncRequests.checkActive()
        val b = super.read()
        if (b >= 0) {
            bytesRead++
            if (bytesRead > maxBytes) {
                throw IOException("Decompressed stream exceeded $maxBytes byte limit")
            }
        }
        return b
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        if (len <= 0) return 0
        SyncRequests.checkActive()
        val n = super.read(b, off, len)
        if (n > 0) {
            bytesRead += n
            if (bytesRead > maxBytes) {
                throw IOException("Decompressed stream exceeded $maxBytes byte limit")
            }
        }
        return n
    }
}

data class M3uParseResult(
    val candidates: List<MappedChannelCandidate>,
    val discoveredEpgUrls: List<String> = emptyList(),
    val discoveredReplays: List<SportsReplayEntity> = emptyList(),
    val truncated: Boolean = false,
) {
    val discoveredEpgUrl: String
        get() = discoveredEpgUrls.firstOrNull().orEmpty()
}

data class M3uStreamStats(
    val discoveredEpgUrls: List<String> = emptyList(),
    val discoveredReplays: List<SportsReplayEntity> = emptyList(),
    val parsedCount: Int = 0,
    val truncated: Boolean = false,
    val validHeader: Boolean = false,
    val insecureLiveEntries: Int = 0,
)

object M3uStreamParser {
    const val DEFAULT_MAX_ENTRIES = 150_000
    const val MAX_REPLAYS = 15_000
    private const val MAX_DECOMPRESSED_BYTES = 128L * 1024L * 1024L
    private const val MAX_LINE_CHARS = 65_536
    private const val MAX_LINES = 500_000

    private val KNOWN_ATTR_AFTER_COMMA_RE = Regex(
        """^\s*(?:tvg-[a-z0-9-]+|group-title|channel-number|channel-id|tvc-[a-z0-9-]+|radio|aspect-ratio|audio-track|url-tvg|x-tvg-url|catchup[a-z0-9-]*)\s*=\s*(?:["']|[^,\s])""",
        RegexOption.IGNORE_CASE,
    )
    private val STRIP_EXTINF_DUR_RE = Regex("""^#EXTINF:\s*-?\d+(?:\.\d+)?""")
    private val CR_LF_RE = Regex("""[\r\n]+""")
    private val LOGO_BASIC_AUTH_RE = Regex("""https?://[^/@\s]+@""", RegexOption.IGNORE_CASE)
    private val VOD_PATH_RE = Regex("""/(?:movie|movies|series|vod)/""", RegexOption.IGNORE_CASE)
    private val VOD_EXT_RE = Regex("""\.(?:mp4|mkv|avi|mov|wmv|flv|m4v)$""", RegexOption.IGNORE_CASE)

    fun parse(
        rawStream: InputStream,
        redactionCtx: UrlRedactionContext,
        maxEntries: Int = DEFAULT_MAX_ENTRIES,
        includeSportsReplayVod: Boolean = false,
    ): M3uParseResult {
        val candidates = ArrayList<MappedChannelCandidate>(512)
        val stats = parseStreaming(
            rawStream = rawStream,
            redactionCtx = redactionCtx,
            maxEntries = maxEntries,
            includeSportsReplayVod = includeSportsReplayVod,
        ) { cand ->
            candidates.add(cand)
        }
        return M3uParseResult(
            candidates = candidates,
            discoveredEpgUrls = stats.discoveredEpgUrls,
            discoveredReplays = stats.discoveredReplays,
            truncated = stats.truncated,
        )
    }

    fun parseStreaming(
        rawStream: InputStream,
        redactionCtx: UrlRedactionContext,
        maxEntries: Int = DEFAULT_MAX_ENTRIES,
        includeSportsReplayVod: Boolean = false,
        onCandidate: (MappedChannelCandidate) -> Unit,
    ): M3uStreamStats {
        val buffered = BufferedInputStream(rawStream, 32_768)
        buffered.mark(4)
        val b0 = buffered.read()
        val b1 = buffered.read()
        buffered.reset()
        val isGzip = (b0 == 0x1F && b1 == 0x8B)
        val rawEffective: InputStream = if (isGzip) GZIPInputStream(buffered, 32_768) else buffered
        val effectiveStream = BoundedInputStream(rawEffective, MAX_DECOMPRESSED_BYTES)

        val discoveredEpgUrls = ArrayList<String>(4)
        val discoveredReplays = ArrayList<SportsReplayEntity>()
        val seenReplayIds = HashSet<String>()
        var truncated = false
        var validHeader = false
        var insecureLiveEntries = 0

        var pendingAttrs: Map<String, String>? = null
        var pendingTitle = ""
        var finiteDuration = false
        var pendingExtGrp = ""
        var pendingUserAgent = ""
        var pendingReferer = ""
        var orderIdx = 0
        var lineCount = 0

        InputStreamReader(effectiveStream, Charsets.UTF_8).buffered(32_768).use { reader ->
            var firstLine = true
            while (lineCount < MAX_LINES) {
                var line = readBoundedLine(reader) ?: break
                lineCount++
                if (firstLine) {
                    firstLine = false
                    if (line.startsWith("\uFEFF")) {
                        line = line.substring(1)
                    }
                }
                val trimmed = line.trim()
                if (trimmed.isEmpty()) continue

                if (trimmed.startsWith("#EXTM3U", ignoreCase = true)) {
                    validHeader = true
                    val headerAttrs = parseAttributes(trimmed.substring(7))
                    val rawHeader = headerAttrs["x-tvg-url"]?.takeIf { it.isNotBlank() }
                        ?: headerAttrs["url-tvg"]?.takeIf { it.isNotBlank() }
                        ?: ""
                    for (part in rawHeader.split(',')) {
                        val clean = part.trim()
                        if (clean.isNotEmpty() && StreamUrlResolver.isSafeHttpUrl(clean) && clean !in discoveredEpgUrls) {
                            discoveredEpgUrls.add(clean)
                        }
                    }
                    continue
                }
                if (trimmed.startsWith("#EXTGRP:", ignoreCase = true)) {
                    pendingExtGrp = trimmed.substringAfter(':').trim()
                    continue
                }
                if (trimmed.startsWith("#EXTVLCOPT:", ignoreCase = true)) {
                    val opt = trimmed.substringAfter(':').trim()
                    when {
                        opt.startsWith("http-user-agent=", ignoreCase = true) ->
                            pendingUserAgent = opt.substringAfter('=').trim()
                        opt.startsWith("http-referrer=", ignoreCase = true) ->
                            pendingReferer = opt.substringAfter('=').trim()
                    }
                    continue
                }
                if (trimmed.startsWith("#EXTINF", ignoreCase = true)) {
                    if (pendingAttrs != null) {
                        // Orphan #EXTINF without a URL resets stale per-entry directives
                        pendingExtGrp = ""
                        pendingUserAgent = ""
                        pendingReferer = ""
                    }
                    val duration = trimmed.substringAfter(':').takeWhile { it.isDigit() || it == '.' || it == '-' }
                    finiteDuration = (duration.toDoubleOrNull() ?: 0.0) > 0
                    val (attrs, disp) = parseExtinfLine(trimmed)
                    pendingAttrs = attrs
                    pendingTitle = disp
                    continue
                }
                if (trimmed.startsWith("#")) continue

                val attrs = pendingAttrs
                if (attrs == null) {
                    pendingExtGrp = ""
                    pendingUserAgent = ""
                    pendingReferer = ""
                    continue
                }

                val parsedPipe = StreamUrlResolver.splitUrlAndPipeHeaders(trimmed)
                val rawUrl = parsedPipe.cleanUrl
                val isHttp = StreamUrlResolver.isSafeHttpUrl(rawUrl)

                val rawGrp = attrs["group-title"]?.takeIf { it.isNotBlank() } ?: pendingExtGrp
                val tvgId = attrs["tvg-id"].orEmpty().trim()
                val tvgName = attrs["tvg-name"].orEmpty().trim()
                val logoUrl = sanitizeLogoUrl(attrs["tvg-logo"])
                val chNum = (attrs["tvg-chno"] ?: attrs["channel-number"])
                    ?.trim()
                    ?.takeIf { it.all(Char::isDigit) && it.isNotEmpty() }
                    ?.toIntOrNull()
                    ?.takeIf { it >= 1 }

                val catchupType = (attrs["catchup"] ?: attrs["catchup-type"] ?: "").trim().lowercase(Locale.US)
                val catchupDays = (attrs["catchup-days"] ?: attrs["tvg-rec"] ?: attrs["timeshift"] ?: "")
                    .trim()
                    .toIntOrNull()
                    ?.coerceIn(0, 30)
                    ?: 0
                val rawCatchupSource = attrs["catchup-source"].orEmpty().trim()
                val hasCatchup = catchupType.isNotEmpty() || catchupDays > 0 || rawCatchupSource.isNotEmpty()

                val title = pendingTitle.ifBlank { tvgName }.ifBlank { "Untitled" }
                val streamUa = StreamUrlResolver.sanitizeHeaderValue(
                    parsedPipe.userAgent.ifBlank { attrs["user-agent"] ?: pendingUserAgent },
                )
                val streamRefUrl = StreamUrlResolver.sanitizeHeaderValue(
                    parsedPipe.referer.ifBlank { attrs["referrer"] ?: attrs["referer"] ?: pendingReferer },
                )

                pendingAttrs = null
                pendingTitle = ""
                pendingExtGrp = ""
                pendingUserAgent = ""
                pendingReferer = ""

                if (!isHttp) continue

                // Enforce Live TV vs Sports Replay scope: exclude general Movie/Series VOD URLs on mixed M3U playlists
                val pathBeforeQuery = rawUrl.substringBefore('?')
                val isVodMedia = finiteDuration || SportsReplayFilter.isExplicitReplayCategory(rawGrp) ||
                    VOD_PATH_RE.containsMatchIn(pathBeforeQuery) || VOD_EXT_RE.containsMatchIn(pathBeforeQuery)
                if (isVodMedia) {
                    if (includeSportsReplayVod && !pathBeforeQuery.contains("/series/", true) && SportsReplayFilter.isReplayItem(rawGrp, title)) {
                        if (discoveredReplays.size >= MAX_REPLAYS) { truncated = true; break }
                        val tokenizedVod = StreamUrlResolver.tokenizeUrlForStorage(rawUrl, redactionCtx)
                        val replayId = makeM3uReplayId(redactionCtx.sourceId, tokenizedVod)
                        if (seenReplayIds.add(replayId)) {
                            val cleanTitle = SmartChannelMapper.sanitizeMetadataField(SmartChannelMapper.normalizeProviderText(title))
                            val ext = pathBeforeQuery.substringAfterLast('.', "mp4")
                                .lowercase(Locale.US)
                                .takeIf { it.length in 2..6 && it.all(Char::isLetterOrDigit) }
                                ?: "mp4"
                            discoveredReplays.add(
                                SportsReplayEntity(
                                    replayId = replayId,
                                    sourceId = redactionCtx.sourceId,
                                    categoryName = rawGrp,
                                    title = cleanTitle,
                                    streamRef = tokenizedVod,
                                    containerExt = ext,
                                    addedEpochSec = System.currentTimeMillis() / 1000L,
                                    iconUrl = logoUrl,
                                    normBlob = SmartChannelMapper.normalizeSearchBlob(cleanTitle),
                                ),
                            )
                        }
                    }
                    continue
                }

                if (orderIdx >= maxEntries) {
                    truncated = true
                    break
                }

                if (rawUrl.startsWith("http://", true) && !StreamUrlResolver.isCredentialSafeTransport(rawUrl, streamRefUrl.isNotBlank())) {
                    insecureLiveEntries++
                }
                val tokenizedRef = StreamUrlResolver.tokenizeUrlForStorage(rawUrl, redactionCtx)
                val tokenizedCatchup = if (rawCatchupSource.isNotEmpty() &&
                    (!rawCatchupSource.startsWith("http", ignoreCase = true) || StreamUrlResolver.isSafeHttpUrl(rawCatchupSource))
                ) {
                    StreamUrlResolver.tokenizeUrlForStorage(rawCatchupSource, redactionCtx)
                } else {
                    ""
                }

                onCandidate(
                    MappedChannelCandidate(
                        streamRef = tokenizedRef,
                        tvgId = tvgId,
                        tvgName = tvgName,
                        title = title,
                        rawGroup = rawGrp,
                        channelNumber = chNum,
                        logoUrl = logoUrl,
                        hasCatchup = hasCatchup,
                        catchupType = catchupType,
                        catchupDays = catchupDays,
                        catchupSource = tokenizedCatchup,
                        streamUserAgent = streamUa,
                        streamReferer = streamRefUrl,
                        sortOrder = orderIdx++,
                    ),
                )
            }
            if (lineCount >= MAX_LINES && reader.read() >= 0) truncated = true
        }

        return M3uStreamStats(
            discoveredEpgUrls = discoveredEpgUrls,
            discoveredReplays = discoveredReplays,
            parsedCount = orderIdx,
            truncated = truncated,
            validHeader = validHeader,
            insecureLiveEntries = insecureLiveEntries,
        )
    }

    private fun readBoundedLine(reader: Reader): String? {
        val sb = StringBuilder(256)
        var anyRead = false
        while (true) {
            val ch = reader.read()
            if (ch < 0) return if (anyRead) sb.toString() else null
            anyRead = true
            if (ch == '\n'.code) break
            if (ch == '\r'.code) {
                reader.mark(1)
                val next = reader.read()
                if (next != '\n'.code && next >= 0) {
                    reader.reset()
                }
                break
            }
            if (sb.length >= MAX_LINE_CHARS) throw IOException("Playlist line exceeds $MAX_LINE_CHARS characters")
            sb.append(ch.toChar())
        }
        return sb.toString()
    }

    internal fun parseExtinfLine(line: String): Pair<Map<String, String>, String> {
        val commaIdx = findDisplayNameComma(line)
        val attrSection = if (commaIdx >= 0) line.substring(0, commaIdx) else line
        var rawDisplay = if (commaIdx >= 0) line.substring(commaIdx + 1).trim() else ""
        val attrs = parseAttributes(attrSection)
        if (commaIdx < 0) {
            val strippedDuration = STRIP_EXTINF_DUR_RE.replace(attrSection, "").trim()
            if (strippedDuration.isNotEmpty() && !strippedDuration.contains('=')) {
                rawDisplay = strippedDuration
            }
        }
        return attrs to SmartChannelMapper.sanitizeMetadataField(rawDisplay)
    }

    private fun parseAttributes(attrSection: String): Map<String, String> {
        val attrs = LinkedHashMap<String, String>()
        var i = 0
        val len = attrSection.length
        while (i < len) {
            if (!isAttrKeyChar(attrSection[i])) {
                i++
                continue
            }
            val keyStart = i
            while (i < len && isAttrKeyChar(attrSection[i])) i++
            val keyEnd = i
            var eqPos = i
            while (eqPos < len && (attrSection[eqPos] == ' ' || attrSection[eqPos] == '\t')) eqPos++
            if (eqPos < len && attrSection[eqPos] == '=') {
                var valPos = eqPos + 1
                while (valPos < len && (attrSection[valPos] == ' ' || attrSection[valPos] == '\t')) valPos++
                if (valPos < len && (attrSection[valPos] == '"' || attrSection[valPos] == '\'')) {
                    val q = attrSection[valPos]
                    val valStart = valPos + 1
                    val valEnd = attrSection.indexOf(q, valStart)
                    val key = attrSection.substring(keyStart, keyEnd).lowercase(Locale.US)
                    if (valEnd >= 0) {
                        val value = CR_LF_RE.replace(attrSection.substring(valStart, valEnd), " ").trim()
                        if (key.isNotEmpty()) attrs[key] = value
                        i = valEnd + 1
                        continue
                    } else {
                        // Unclosed quote: capture rest safely up to comma/end without re-parsing inside value
                        val commaFallback = attrSection.indexOf(',', valStart).let { if (it >= 0) it else len }
                        val value = CR_LF_RE.replace(attrSection.substring(valStart, commaFallback), " ").trim()
                        if (key.isNotEmpty() && value.isNotEmpty()) attrs[key] = value
                        i = commaFallback + 1
                        continue
                    }
                } else if (valPos < len) {
                    val valStart = valPos
                    while (valPos < len && attrSection[valPos] != ' ' && attrSection[valPos] != '\t' && attrSection[valPos] != ',') {
                        valPos++
                    }
                    val key = attrSection.substring(keyStart, keyEnd).lowercase(Locale.US)
                    val value = attrSection.substring(valStart, valPos).trim()
                    if (key.isNotEmpty() && value.isNotEmpty()) {
                        attrs[key] = value
                    }
                    i = valPos + 1
                    continue
                }
            }
        }
        return attrs
    }

    private fun findDisplayNameComma(headerLine: String): Int {
        var idx = findUnquotedComma(headerLine, 0)
        while (idx >= 0) {
            val after = headerLine.substring(idx + 1)
            if (!KNOWN_ATTR_AFTER_COMMA_RE.containsMatchIn(after)) {
                return idx
            }
            idx = findUnquotedComma(headerLine, idx + 1)
        }
        return -1
    }

    private fun findUnquotedComma(s: String, startAt: Int): Int {
        var quote: Char? = null
        var expectQuoteAfterEq = false
        for (i in startAt until s.length) {
            val ch = s[i]
            if (quote != null) {
                if (ch == quote) quote = null
            } else {
                when {
                    ch == '=' -> expectQuoteAfterEq = true
                    ch == ' ' || ch == '\t' -> Unit
                    expectQuoteAfterEq && (ch == '"' || ch == '\'') -> {
                        quote = ch
                        expectQuoteAfterEq = false
                    }
                    ch == ',' -> return i
                    else -> expectQuoteAfterEq = false
                }
            }
        }
        return -1
    }

    private fun isAttrKeyChar(ch: Char): Boolean =
        ch in 'A'..'Z' || ch in 'a'..'z' || ch in '0'..'9' || ch == '_' || ch == '-'

    private fun sanitizeLogoUrl(raw: String?): String {
        val t = raw?.trim().orEmpty()
        if (t.isEmpty() || !StreamUrlResolver.isSafeHttpUrl(t)) return ""
        if (StreamUrlResolver.extractTokenFromUrl(t).isNotEmpty() || LOGO_BASIC_AUTH_RE.containsMatchIn(t)) return ""
        return t.take(1024)
    }

    private fun makeM3uReplayId(sourceId: String, streamRef: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest("$sourceId|$streamRef".toByteArray(Charsets.UTF_8))
            .take(8)
            .joinToString("") { "%02x".format(it) }
        return "rep_$digest"
    }
}
