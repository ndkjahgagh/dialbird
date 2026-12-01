package com.dialbird.app.data.ingest

import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.config.UrlRedactionContext
import com.dialbird.app.data.db.SportsReplayEntity
import com.dialbird.app.data.mapping.MappedChannelCandidate
import com.dialbird.app.data.mapping.SmartChannelMapper
import com.dialbird.app.data.mapping.SportsReplayFilter
import com.dialbird.app.vod.M3uVodCatalog
import com.dialbird.app.vod.VodCatalogItem
import com.dialbird.app.vod.VodCategory
import com.dialbird.app.vod.VodEpisodeItem
import com.dialbird.app.vod.VodKind
import java.io.BufferedInputStream
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.io.InputStreamReader
import java.io.Reader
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
    const val DEFAULT_MAX_M3U_VOD_ITEMS = 10_000
    private const val MAX_DECOMPRESSED_BYTES = 128L * 1024L * 1024L
    private const val MAX_LINE_CHARS = 65_536
    // Live entries are bounded by maxEntries (150k) and total bytes by MAX_DECOMPRESSED_BYTES (128 MiB);
    // allow large mixed m3u_plus playlists with hundreds of thousands of VOD/series lines to complete (D-M3).
    private const val MAX_LINES = 5_000_000

    private val KNOWN_ATTR_AFTER_COMMA_RE = Regex(
        """^\s*(?:tvg-[a-z0-9-]+|group-title|channel-number|channel-id|tvc-[a-z0-9-]+|radio|aspect-ratio|audio-track|url-tvg|x-tvg-url|catchup[a-z0-9-]*)\s*=\s*(?:["']|[^,\s])""",
        RegexOption.IGNORE_CASE,
    )
    private val STRIP_EXTINF_DUR_RE = Regex("""^#EXTINF:\s*-?\d+(?:\.\d+)?""")
    private val VOD_PATH_RE = Regex("""/(?:movie|movies|series|vod)/""", RegexOption.IGNORE_CASE)
    private val VOD_EXT_RE = Regex("""\.(?:mp4|mkv|avi|mov|wmv|flv|m4v)$""", RegexOption.IGNORE_CASE)
    private val SERIES_EPISODE_RE = Regex("""(?:^|[\s\-_.|])S(\d{1,2})\s*E(\d{1,3})\b|(?:^|[\s\-_.|])Season\s*(\d{1,2})\s*(?:Episode|Ep\.?)\s*(\d{1,3})\b""", RegexOption.IGNORE_CASE)

    fun parse(
        rawStream: InputStream,
        redactionCtx: UrlRedactionContext,
        maxEntries: Int = DEFAULT_MAX_ENTRIES,
        includeSportsReplayVod: Boolean = false,
        allowPrivateLan: Boolean = true,
    ): M3uParseResult {
        val candidates = ArrayList<MappedChannelCandidate>(512)
        val stats = parseStreaming(
            rawStream = rawStream,
            redactionCtx = redactionCtx,
            maxEntries = maxEntries,
            includeSportsReplayVod = includeSportsReplayVod,
            allowPrivateLan = allowPrivateLan,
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
        allowPrivateLan: Boolean = true,
        logoSanitizer: (String?) -> String = StreamUrlResolver::sanitizePublicLogoUrl,
        channelNumberParser: (String?) -> Int? = ::defaultChannelNumber,
        acceptStreamUrl: ((String) -> Boolean)? = null,
        rewriteStreamUrl: ((String) -> String)? = null,
        detectVodEntries: Boolean = true,
        onCandidate: (MappedChannelCandidate) -> Unit,
    ): M3uStreamStats {
        fun isAllowedUrl(candidateUrl: String): Boolean =
            if (allowPrivateLan) StreamUrlResolver.isSafeHttpUrl(candidateUrl)
            else StreamUrlResolver.isPublicNonLanHttpUrl(candidateUrl)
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
                        if (clean.isNotEmpty() && isAllowedUrl(clean) && clean !in discoveredEpgUrls) {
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
                    val duration = trimmed.substringAfter(':').trimStart().takeWhile { it.isDigit() || it == '.' || it == '-' }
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
                val rawUrl = parsedPipe.cleanUrl.let { u -> rewriteStreamUrl?.invoke(u) ?: u }
                val rawGrp = attrs["group-title"]?.takeIf { it.isNotBlank() } ?: pendingExtGrp
                val tvgId = attrs["tvg-id"].orEmpty().trim()
                val tvgName = attrs["tvg-name"].orEmpty().trim()
                val title = pendingTitle.ifBlank { tvgName }.ifBlank { "Untitled" }
                val rawCatchupSource = attrs["catchup-source"].orEmpty().trim()
                val rawLogo = attrs["tvg-logo"]
                val rawChNo = attrs["tvg-chno"] ?: attrs["channel-number"]
                val catchupType = (attrs["catchup"] ?: attrs["catchup-type"] ?: "").trim().lowercase(Locale.US)
                val rawCatchupDays = attrs["catchup-days"] ?: attrs["tvg-rec"] ?: attrs["timeshift"]
                val rawUa = parsedPipe.userAgent.ifBlank { attrs["user-agent"] ?: pendingUserAgent }
                val rawRef = parsedPipe.referer.ifBlank { attrs["referrer"] ?: attrs["referer"] ?: pendingReferer }

                pendingAttrs = null
                pendingTitle = ""
                pendingExtGrp = ""
                pendingUserAgent = ""
                pendingReferer = ""

                if (!isAllowedUrl(rawUrl) || StreamUrlResolver.containsCredentialPlaceholder(rawUrl)) continue
                if (acceptStreamUrl != null && !acceptStreamUrl(rawUrl)) continue

                // Enforce Live TV vs Sports Replay scope BEFORE logo/header sanitization on discarded entries
                val pathBeforeQuery = rawUrl.substringBefore('?')
                // Curated managers (Dispatcharr) publish only live channels: never reclassify one of them as VOD
                // (e.g. a group named "Sports Replay") and drop it.
                val isVodMedia = detectVodEntries && (finiteDuration || SportsReplayFilter.isExplicitReplayCategory(rawGrp) ||
                    VOD_PATH_RE.containsMatchIn(pathBeforeQuery) || VOD_EXT_RE.containsMatchIn(pathBeforeQuery))
                if (isVodMedia) {
                    if (includeSportsReplayVod &&
                        discoveredReplays.size < MAX_REPLAYS &&
                        !pathBeforeQuery.contains("/series/", true) &&
                        SportsReplayFilter.isReplayItem(rawGrp, title)
                    ) {
                        val tokenizedVod = StreamUrlResolver.tokenizeUrlForStorage(rawUrl, redactionCtx)
                        val replayId = "rep_${SmartChannelMapper.sha256Hex16(redactionCtx.sourceId, tokenizedVod)}"
                        if (seenReplayIds.add(replayId)) {
                            val cleanTitle = SmartChannelMapper.sanitizeMetadataField(SmartChannelMapper.normalizeDisplayText(title))
                            val ext = pathBeforeQuery.substringAfterLast('.', "mp4")
                                .lowercase(Locale.US)
                                .takeIf { it.length in 2..6 && it.all(Char::isLetterOrDigit) }
                                ?: "mp4"
                            val logoUrl = StreamUrlResolver.sanitizePublicLogoUrl(rawLogo)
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

                val logoUrl = logoSanitizer(rawLogo)
                val chNum = channelNumberParser(rawChNo)
                val catchupDays = (rawCatchupDays ?: "")
                    .trim()
                    .toIntOrNull()
                    ?.coerceIn(0, 30)
                    ?: 0
                val hasCatchup = catchupType.isNotEmpty() || catchupDays > 0 || rawCatchupSource.isNotEmpty()
                val streamUa = StreamUrlResolver.sanitizeHeaderValue(rawUa)
                val streamRefUrl = StreamUrlResolver.sanitizeHeaderValue(rawRef)

                if (rawUrl.startsWith("http://", true) && !StreamUrlResolver.isCredentialSafeTransport(rawUrl, streamRefUrl.isNotBlank())) {
                    insecureLiveEntries++
                }
                val tokenizedRef = StreamUrlResolver.tokenizeUrlForStorage(rawUrl, redactionCtx)
                val tokenizedCatchup = if (rawCatchupSource.isNotEmpty() &&
                    !StreamUrlResolver.containsCredentialPlaceholder(rawCatchupSource) &&
                    (!rawCatchupSource.startsWith("http", ignoreCase = true) || isAllowedUrl(rawCatchupSource))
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

    /** Default (digits-only, >= 1) `tvg-chno` / `channel-number` parser. */
    internal fun defaultChannelNumber(raw: String?): Int? =
        raw
            ?.trim()
            ?.takeIf { it.all(Char::isDigit) && it.isNotEmpty() }
            ?.toIntOrNull()
            ?.takeIf { it >= 1 }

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
                        val value = IngestRegexes.CR_LF_RE.replace(attrSection.substring(valStart, valEnd), " ").trim()
                        if (key.isNotEmpty()) attrs[key] = value
                        i = valEnd + 1
                        continue
                    } else {
                        // Unclosed quote: capture rest safely up to comma/end without re-parsing inside value
                        val commaFallback = attrSection.indexOf(',', valStart).let { if (it >= 0) it else len }
                        val value = IngestRegexes.CR_LF_RE.replace(attrSection.substring(valStart, commaFallback), " ").trim()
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

    /**
     * Strictly on-demand M3U VOD scanner — NEVER invoked during Live TV sync.
     * Captures Movie and Series VOD lines up to [maxItems] in memory without touching Room.
     */
    fun parseVodOnDemand(
        rawStream: InputStream,
        redactionCtx: UrlRedactionContext,
        allowPrivateLan: Boolean = true,
        maxItems: Int = DEFAULT_MAX_M3U_VOD_ITEMS,
    ): M3uVodCatalog {
        fun isAllowedUrl(candidateUrl: String): Boolean =
            if (allowPrivateLan) StreamUrlResolver.isSafeHttpUrl(candidateUrl)
            else StreamUrlResolver.isPublicNonLanHttpUrl(candidateUrl)

        val buffered = BufferedInputStream(rawStream, 32_768)
        buffered.mark(4)
        val b0 = buffered.read()
        val b1 = buffered.read()
        buffered.reset()
        val isGzip = (b0 == 0x1F && b1 == 0x8B)
        val rawEffective: InputStream = if (isGzip) GZIPInputStream(buffered, 32_768) else buffered
        val effectiveStream = BoundedInputStream(rawEffective, MAX_DECOMPRESSED_BYTES)

        val moviesByCat = LinkedHashMap<String, MutableList<VodCatalogItem>>()
        val seriesByCat = LinkedHashMap<String, LinkedHashMap<String, VodCatalogItem>>()
        val seriesEpisodes = LinkedHashMap<String, MutableMap<Int, MutableList<VodEpisodeItem>>>()
        val seenMovieIds = HashSet<String>()
        val seenEpisodeIds = HashSet<String>()

        var pendingAttrs: Map<String, String>? = null
        var pendingTitle = ""
        var finiteDuration = false
        var pendingExtGrp = ""
        var pendingUserAgent = ""
        var pendingReferer = ""
        var totalCaptured = 0
        var truncated = false
        var lineCount = 0

        InputStreamReader(effectiveStream, Charsets.UTF_8).buffered(32_768).use { reader ->
            var firstLine = true
            while (lineCount < MAX_LINES) {
                var line = readBoundedLine(reader) ?: break
                lineCount++
                if (firstLine) {
                    firstLine = false
                    if (line.startsWith("\uFEFF")) line = line.substring(1)
                }
                val trimmed = line.trim()
                if (trimmed.isEmpty()) continue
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
                        pendingExtGrp = ""
                        pendingUserAgent = ""
                        pendingReferer = ""
                    }
                    val duration = trimmed.substringAfter(':').trimStart().takeWhile { it.isDigit() || it == '.' || it == '-' }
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
                val rawGrp = (attrs["group-title"]?.takeIf { it.isNotBlank() } ?: pendingExtGrp).trim()
                val rawTitle = pendingTitle.ifBlank { attrs["tvg-name"].orEmpty().trim() }.ifBlank { "Untitled" }
                val rawLogo = attrs["tvg-logo"]
                val rawUa = parsedPipe.userAgent.ifBlank { attrs["user-agent"] ?: pendingUserAgent }
                val rawRef = parsedPipe.referer.ifBlank { attrs["referrer"] ?: attrs["referer"] ?: pendingReferer }

                pendingAttrs = null
                pendingTitle = ""
                pendingExtGrp = ""
                pendingUserAgent = ""
                pendingReferer = ""

                if (!isAllowedUrl(rawUrl) || StreamUrlResolver.containsCredentialPlaceholder(rawUrl)) continue
                val pathBeforeQuery = rawUrl.substringBefore('?')
                val isVodMedia = finiteDuration || VOD_PATH_RE.containsMatchIn(pathBeforeQuery) || VOD_EXT_RE.containsMatchIn(pathBeforeQuery)
                if (!isVodMedia) continue

                if (totalCaptured >= maxItems) {
                    truncated = true
                    break
                }

                val logoUrl = StreamUrlResolver.sanitizePublicLogoUrl(rawLogo)
                val streamUa = StreamUrlResolver.sanitizeHeaderValue(rawUa)
                val streamRefUrl = StreamUrlResolver.sanitizeHeaderValue(rawRef)

                val cleanTitle = SmartChannelMapper.sanitizeMetadataField(SmartChannelMapper.normalizeDisplayText(rawTitle))
                val tokenizedRef = StreamUrlResolver.tokenizeUrlForStorage(rawUrl, redactionCtx)
                val ext = pathBeforeQuery.substringAfterLast('.', "mp4")
                    .lowercase(Locale.US)
                    .takeIf { it.length in 2..6 && it.all(Char::isLetterOrDigit) }
                    ?: "mp4"

                val epMatch = SERIES_EPISODE_RE.find(cleanTitle)
                val isSeriesPath = pathBeforeQuery.contains("/series/", ignoreCase = true)
                if (epMatch != null || isSeriesPath) {
                    val seasonNum = (epMatch?.groupValues?.getOrNull(1)?.toIntOrNull()
                        ?: epMatch?.groupValues?.getOrNull(3)?.toIntOrNull()
                        ?: 1).coerceAtLeast(1)
                    val epNum = (epMatch?.groupValues?.getOrNull(2)?.toIntOrNull()
                        ?: epMatch?.groupValues?.getOrNull(4)?.toIntOrNull()
                        ?: 1).coerceAtLeast(1)
                    val seriesName = if (epMatch != null) {
                        cleanTitle.substring(0, epMatch.range.first)
                            .trimEnd(' ', '-', '_', '|', ':')
                            .ifBlank { cleanTitle }
                    } else {
                        cleanTitle
                    }
                    val catName = rawGrp.ifBlank { "Series" }
                    val seriesKey = "${catName.lowercase(Locale.US)}|${seriesName.lowercase(Locale.US)}"
                    val seriesId = "m3u_ser_${SmartChannelMapper.sha256Hex16(redactionCtx.sourceId, seriesKey)}"
                    val epId = "m3u_ep_${SmartChannelMapper.sha256Hex16(redactionCtx.sourceId, tokenizedRef)}"
                    if (!seenEpisodeIds.add(epId)) continue
                    val catSeries = seriesByCat.getOrPut(catName) { LinkedHashMap() }
                    if (seriesId !in catSeries) {
                        catSeries[seriesId] = VodCatalogItem(
                            id = seriesId,
                            sourceId = redactionCtx.sourceId,
                            kind = VodKind.SERIES,
                            title = seriesName,
                            categoryId = catName,
                            categoryName = catName,
                            posterUrl = logoUrl,
                            year = IngestRegexes.YEAR_HINT_RE.find(seriesName)?.groupValues?.getOrNull(1).orEmpty(),
                            containerExt = ext,
                        )
                    }
                    val epMap = seriesEpisodes.getOrPut(seriesId) { sortedMapOf() }
                    epMap.getOrPut(seasonNum) { ArrayList() }.add(
                        VodEpisodeItem(
                            id = epId,
                            seasonNumber = seasonNum,
                            episodeNumber = epNum,
                            title = cleanTitle,
                            posterUrl = logoUrl,
                            streamRef = tokenizedRef,
                            containerExt = ext,
                            streamUserAgent = streamUa,
                            streamReferer = streamRefUrl,
                        ),
                    )
                    totalCaptured++
                } else {
                    val movieId = "m3u_vod_${SmartChannelMapper.sha256Hex16(redactionCtx.sourceId, tokenizedRef)}"
                    if (!seenMovieIds.add(movieId)) continue
                    val catName = rawGrp.ifBlank { "Movies" }
                    moviesByCat.getOrPut(catName) { ArrayList() }.add(
                        VodCatalogItem(
                            id = movieId,
                            sourceId = redactionCtx.sourceId,
                            kind = VodKind.MOVIE,
                            title = cleanTitle,
                            categoryId = catName,
                            categoryName = catName,
                            posterUrl = logoUrl,
                            year = IngestRegexes.YEAR_HINT_RE.find(cleanTitle)?.groupValues?.getOrNull(1).orEmpty(),
                            streamRef = tokenizedRef,
                            containerExt = ext,
                            streamUserAgent = streamUa,
                            streamReferer = streamRefUrl,
                        ),
                    )
                    totalCaptured++
                }
            }
        }
        if (lineCount >= MAX_LINES) truncated = true

        val movieCategories = moviesByCat.keys.map { VodCategory(id = it, name = it, kind = VodKind.MOVIE) }
        val seriesCategories = seriesByCat.keys.map { VodCategory(id = it, name = it, kind = VodKind.SERIES) }
        val sortedSeriesByCat = seriesByCat.mapValues { (_, map) -> map.values.toList() }
        val sortedEpisodes = seriesEpisodes.mapValues { (_, seasons) ->
            seasons.mapValues { (_, eps) -> eps.sortedWith(compareBy<VodEpisodeItem> { it.episodeNumber }.thenBy { it.title }) }
        }
        return M3uVodCatalog(
            movieCategories = movieCategories,
            seriesCategories = seriesCategories,
            moviesByCategory = moviesByCat,
            seriesByCategory = sortedSeriesByCat,
            seriesEpisodesById = sortedEpisodes,
            totalItemCount = totalCaptured,
            truncated = truncated,
        )
    }
}
