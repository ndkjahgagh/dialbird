package com.dialbird.app.data.ingest

import com.dialbird.app.data.config.StoredStreamHeaders
import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.config.UrlRedactionContext
import com.dialbird.app.data.config.UrlSecurityPolicy
import com.dialbird.app.data.db.SportsReplayEntity
import com.dialbird.app.data.mapping.MappedChannelCandidate
import com.dialbird.app.data.mapping.SmartChannelMapper
import com.dialbird.app.data.mapping.SportsReplayFilter
import com.dialbird.app.player.DrmScheme
import com.dialbird.app.vod.M3uVodCatalog
import com.dialbird.app.vod.VodCatalogItem
import com.dialbird.app.vod.VodCategory
import com.dialbird.app.vod.VodEpisodeItem
import com.dialbird.app.vod.VodKind
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import okio.Buffer
import okio.BufferedSource
import okio.Closeable
import okio.IOException
import okio.buffer
import okio.use

data class M3uEntryExtensions(
    val streamRef: String,
    val tvgShiftMinutes: Int = 0,
    val catchupCorrectionMinutes: Int = 0,
    val groupTags: List<String> = emptyList(),
    val streamHeaders: Map<String, String> = emptyMap(),
    val declaredRadio: Boolean = false,
)

data class M3uParseResult(
    val candidates: List<MappedChannelCandidate>,
    val discoveredEpgUrls: List<String> = emptyList(),
    val discoveredReplays: List<SportsReplayEntity> = emptyList(),
    val truncated: Boolean = false,
    val playlistTvgShiftMinutes: Int = 0,
    val entryExtensionsByStreamRef: Map<String, M3uEntryExtensions> = emptyMap(),
)

data class M3uStreamStats(
    val discoveredEpgUrls: List<String> = emptyList(),
    val discoveredReplays: List<SportsReplayEntity> = emptyList(),
    val parsedCount: Int = 0,
    val truncated: Boolean = false,
    val validHeader: Boolean = false,
    val insecureLiveEntries: Int = 0,
    val playlistTvgShiftMinutes: Int = 0,
    val entryExtensionsByStreamRef: Map<String, M3uEntryExtensions> = emptyMap(),
)

object M3uStreamParser {
    const val DEFAULT_MAX_ENTRIES = 150_000
    const val MAX_REPLAYS = 15_000
    const val DEFAULT_MAX_M3U_VOD_ITEMS = 10_000
    private const val MAX_DECOMPRESSED_BYTES = 512L * 1024L * 1024L
    private const val MAX_LINE_CHARS = 65_536
    // Live entries are bounded by maxEntries (150k) and total bytes by MAX_DECOMPRESSED_BYTES (512 MiB);
    // allow large mixed m3u_plus playlists with hundreds of thousands of VOD/series lines to complete (D-M3).
    private const val MAX_LINES = 5_000_000
    private val HEADER_EPG_URL_ATTRS = listOf("x-tvg-url", "url-tvg", "tvg-url")
    private const val MAX_HEADER_EPG_URLS = 4

    private fun isDeclaredRadio(value: String?) = when (value?.trim()?.lowercase()) {
        "true", "1", "yes" -> true
        else -> false
    }

    /** Zero-alloc check matching `(duration.toDoubleOrNull() ?: 0.0) > 0` for `#EXTINF:<duration>...`. */
    private fun hasFinitePositiveExtinfDuration(trimmed: String): Boolean {
        val colon = trimmed.indexOf(':')
        if (colon < 0) return false
        var i = colon + 1
        val len = trimmed.length
        while (i < len && trimmed[i].isWhitespace()) i++
        if (i >= len || trimmed[i] == '-') return false
        var sawDot = false
        var sawDigit = false
        var sawNonZero = false
        while (i < len) {
            val ch = trimmed[i]
            when {
                ch in '0'..'9' -> {
                    sawDigit = true
                    if (ch != '0') sawNonZero = true
                }
                ch == '.' -> {
                    if (sawDot) return false
                    sawDot = true
                }
                else -> break
            }
            i++
        }
        return sawDigit && sawNonZero
    }

    private val KNOWN_ATTR_AFTER_COMMA_RE = Regex(
        """^\s*(?:tvg-[a-z0-9-]+|group-title|channel-number|channel-id|tvc-[a-z0-9-]+|radio|aspect-ratio|audio-track|url-tvg|x-tvg-url|catchup[a-z0-9-]*|cookies?|user-agent|referrer?)\s*=\s*(?:["']|[^,\s])""",
        RegexOption.IGNORE_CASE,
    )
    private val STRIP_EXTINF_DUR_RE = Regex("""^#EXTINF:\s*-?\d+(?:\.\d+)?""")
    private val VOD_PATH_RE = Regex("""/(?:movie|movies|series|vod)/""", RegexOption.IGNORE_CASE)
    private val VOD_EXT_RE = Regex("""\.(?:mp4|mkv|avi|mov|wmv|flv|m4v)$""", RegexOption.IGNORE_CASE)
    private val SERIES_EPISODE_RE = Regex("""(?:^|[\s\-_.|])S(\d{1,2})\s*E(\d{1,3})\b|(?:^|[\s\-_.|])Season\s*(\d{1,2})\s*(?:Episode|Ep\.?)\s*(\d{1,3})\b""", RegexOption.IGNORE_CASE)
    private val MULTILINGUAL_EPISODE_RE = Regex(
        """(?:^|[\s\-_.|])(?:(?:S|T)(\d{1,2})\s*[EC](\d{1,3})\b|(\d{1,2})[xX](\d{1,3})\b|(?:Season|Temporada|Saison|Staffel)\s*(\d{1,2})\s*(?:Episode|Ep\.?|Cap(?:itulo|\.)?|Episodio|Épisode|Folge)\s*(\d{1,3})\b)""",
        RegexOption.IGNORE_CASE,
    )
    private val ARABIC_EPISODE_RE = Regex("""(?:الموسم|ج)\s*(\d{1,2})\s*(?:الحلقة|ح)\s*(\d{1,3})""")
    private val CJK_EPISODE_RE = Regex("""(?:第\s*(\d{1,2})\s*[季部]|シーズン\s*(\d{1,2})|시즌\s*(\d{1,2}))\s*(?:第\s*(\d{1,3})\s*[集話话]|エピソード\s*(\d{1,3})|(\d{1,3})\s*화)""")
    private val CJK_EPISODE_ONLY_RE = Regex("""第\s*(\d{1,3})\s*[集話话]""")
    private val MULTILINGUAL_SERIES_CUE_RE = Regex(
        """(?:\b(?:series|séries|tv\s*shows?|telenovelas?|novelas|serien|staffel|temporada|saison|episod(?:e|es|io|ios)|cap[ií]tulos?|anime)\b|مسلسلات|مسلسل|电视剧|電視劇|剧集|劇集|ドラマ|アニメ|드라마|연속극)""",
        RegexOption.IGNORE_CASE,
    )
    private val SIMPLE_INLINE_NAME_RE = Regex("""^(https?://.+?)\s+#Name:\s*(.+)$""", RegexOption.IGNORE_CASE)
    private val URI_SCHEME_RE = Regex("""^[A-Za-z][A-Za-z0-9+.\-]*:""")
    private val CLEARKEY_TOKEN_RE = Regex("""^[A-Za-z0-9_\-]{16,128}={0,2}$""")

    private class PendingM3uEntryState {
        var rawExtinfLine: String? = null
        var finiteDuration: Boolean = false
        var extGrp: String = ""
        var userAgent: String = ""
        var referer: String = ""
        var cookie: String = ""
        var drmLicenseType: String = ""
        var drmLicenseKey: String = ""
        var drmManifestType: String = ""

        fun resetHeadersOnly() {
            extGrp = ""
            userAgent = ""
            referer = ""
            cookie = ""
            drmLicenseType = ""
            drmLicenseKey = ""
            drmManifestType = ""
        }

        fun resetAll() {
            rawExtinfLine = null
            finiteDuration = false
            resetHeadersOnly()
        }

        /** Consumes `#EXTGRP:`, `#EXTVLCOPT:`, `#KODIPROP:`, and `#EXTINF` directives. Returns `true` if handled. */
        fun consumeDirective(trimmed: String, parseKodiProps: Boolean): Boolean {
            if (trimmed.startsWith("#EXTGRP:", ignoreCase = true)) {
                extGrp = trimmed.substringAfter(':').trim()
                return true
            }
            if (trimmed.startsWith("#EXTVLCOPT:", ignoreCase = true)) {
                val opt = trimmed.substringAfter(':').trim()
                when {
                    opt.startsWith("http-user-agent=", ignoreCase = true) ->
                        userAgent = opt.substringAfter('=').trim()
                    opt.startsWith("http-referrer=", ignoreCase = true) ->
                        referer = opt.substringAfter('=').trim()
                    opt.startsWith("http-cookie=", ignoreCase = true) ->
                        cookie = opt.substringAfter('=').trim()
                }
                return true
            }
            if (parseKodiProps && trimmed.startsWith("#KODIPROP:", ignoreCase = true)) {
                val prop = trimmed.substringAfter(':').trim()
                val eqIdx = prop.indexOf('=')
                if (eqIdx > 0) {
                    val key = prop.substring(0, eqIdx).trim().lowercase()
                    val value = prop.substring(eqIdx + 1).trim()
                    when (key) {
                        "inputstream.adaptive.license_type" -> drmLicenseType = value
                        "inputstream.adaptive.license_key" -> drmLicenseKey = value
                        "inputstream.adaptive.manifest_type" -> drmManifestType = value
                    }
                }
                return true
            }
            if (trimmed.startsWith("#EXTINF", ignoreCase = true)) {
                if (rawExtinfLine != null) resetHeadersOnly()
                finiteDuration = hasFinitePositiveExtinfDuration(trimmed)
                // Defer parseExtinfLine until after the stream URL VOD/series fast-reject (R3).
                rawExtinfLine = trimmed
                return true
            }
            return false
        }
    }

    /** Buffered line reader scanning a contiguous `ByteArray(8192)` (avoiding per-byte Okio `Buffer.get` walks). */
    private class BoundedUtf8LineReader(private val source: BufferedSource) {
        private val buf = ByteArray(8192)
        private var pos = 0
        private var limit = 0
        private var eof = false
        private var lineSb = StringBuilder(256)

        private fun ensureBuffered(minBytes: Int): Boolean {
            if (limit - pos >= minBytes) return true
            if (eof) return false
            val rem = limit - pos
            if (pos > 0) {
                if (rem > 0) buf.copyInto(buf, destinationOffset = 0, startIndex = pos, endIndex = limit)
                pos = 0
                limit = rem
            }
            while (limit < minBytes) {
                val n = source.read(buf, limit, buf.size - limit)
                if (n < 0) {
                    eof = true
                    return false
                }
                if (n == 0) continue
                limit += n
            }
            return true
        }

        fun isExhausted(): Boolean = pos >= limit && (eof || !ensureBuffered(1))

        var discarded = false
            private set

        private fun discardLine(): String {
            discarded = true
            while (pos < limit || ensureBuffered(1)) {
                val b = buf[pos++].toInt()
                if (b == '\n'.code || b == '\r'.code) break
            }
            return ""
        }

        fun readLine(): String? {
            discarded = false
            if (pos >= limit && !ensureBuffered(1)) return null
            if (lineSb.capacity() > 4096) {
                lineSb = StringBuilder(256)
            } else {
                lineSb.setLength(0)
            }
            val sb = lineSb
            while (pos < limit || ensureBuffered(1)) {
                val start = pos
                while (pos < limit) {
                    val b = buf[pos].toInt()
                    if (b < 0 || b == '\n'.code || b == '\r'.code) break
                    pos++
                }
                if (pos > start) {
                    val runLen = pos - start
                    if (sb.length + runLen > MAX_LINE_CHARS) {
                        return discardLine()
                    }
                    for (i in 0 until runLen) sb.append(buf[start + i].toInt().toChar())
                }
                if (pos >= limit) continue
                val b0 = buf[pos].toInt() and 0xFF
                if (b0 == '\n'.code) {
                    pos++
                    return sb.toString()
                }
                if (b0 == '\r'.code) {
                    pos++
                    if ((pos < limit || ensureBuffered(1)) && (buf[pos].toInt() and 0xFF) == '\n'.code) {
                        pos++
                    }
                    return sb.toString()
                }
                val cp = readUtf8CodePointFromBuf()
                val charCount = if (cp in 0x10000..0x10FFFF) 2 else 1
                if (sb.length + charCount > MAX_LINE_CHARS) {
                    return discardLine()
                }
                appendUtf16CodePoint(sb, cp)
            }
            return sb.toString()
        }

        private fun readUtf8CodePointFromBuf(): Int {
            val b0 = buf[pos].toInt() and 0xFF
            // A legacy playlist can mix Windows-1252 labels with UTF-8 names. Only consume
            // the lead byte on malformed input, preserving following characters and newlines.
            val width = when (b0) {
                in 0xC2..0xDF -> 2
                in 0xE0..0xEF -> 3
                in 0xF0..0xF4 -> 4
                else -> 0
            }
            if (width != 0 && ensureBuffered(width)) {
                var cp = b0 and (0x7F shr width)
                var i = 1
                while (i < width) {
                    val next = buf[pos + i].toInt() and 0xff
                    if (next !in 0x80..0xbf) break
                    cp = (cp shl 6) or (next and 0x3f)
                    i++
                }
                if (i == width && (width < 3 || cp >= 0x800) && (width < 4 || cp >= 0x10000) &&
                    cp !in 0xd800..0xdfff && cp <= 0x10ffff
                ) {
                    pos += width
                    return cp
                }
            }
            pos++
            return XmlCharsetSniffer.windows1252CodePoint(b0)
        }
    }

    fun parseGroupTitleAndTags(rawGroup: String): Pair<String, List<String>> {
        val clean = SmartChannelMapper.sanitizeMetadataField(SmartChannelMapper.normalizeDisplayText(rawGroup))
        if (clean.isEmpty()) return "" to emptyList()
        if (';' !in clean) return clean to listOf(clean)
        val tags = clean.split(';')
            .map { SmartChannelMapper.sanitizeMetadataField(it) }
            .filter { it.isNotEmpty() }
        if (tags.isEmpty()) return "" to emptyList()
        return tags.first() to tags.distinct()
    }

    private data class EpisodeMatchInfo(
        val season: Int,
        val episode: Int,
        val matchStart: Int,
    )

    private fun findSeriesEpisodeMatch(normTitle: String): EpisodeMatchInfo? {
        SERIES_EPISODE_RE.find(normTitle)?.let { m ->
            val s = m.groupValues[1].toIntOrNull() ?: m.groupValues[3].toIntOrNull()
            val e = m.groupValues[2].toIntOrNull() ?: m.groupValues[4].toIntOrNull()
            if (s != null && e != null) return EpisodeMatchInfo(s, e.coerceAtLeast(1), m.range.first)
        }
        MULTILINGUAL_EPISODE_RE.find(normTitle)?.let { m ->
            val s = m.groupValues[1].toIntOrNull()
                ?: m.groupValues[3].toIntOrNull()
                ?: m.groupValues[5].toIntOrNull()
            val e = m.groupValues[2].toIntOrNull()
                ?: m.groupValues[4].toIntOrNull()
                ?: m.groupValues[6].toIntOrNull()
            if (s != null && e != null) return EpisodeMatchInfo(s, e.coerceAtLeast(1), m.range.first)
        }
        ARABIC_EPISODE_RE.find(normTitle)?.let { m ->
            val s = m.groupValues[1].toIntOrNull()
            val e = m.groupValues[2].toIntOrNull()
            if (s != null && e != null) return EpisodeMatchInfo(s, e.coerceAtLeast(1), m.range.first)
        }
        CJK_EPISODE_RE.find(normTitle)?.let { m ->
            val s = m.groupValues[1].toIntOrNull()
                ?: m.groupValues[2].toIntOrNull()
                ?: m.groupValues[3].toIntOrNull()
            val e = m.groupValues[4].toIntOrNull()
                ?: m.groupValues[5].toIntOrNull()
                ?: m.groupValues[6].toIntOrNull()
            if (s != null && e != null) return EpisodeMatchInfo(s, e.coerceAtLeast(1), m.range.first)
        }
        CJK_EPISODE_ONLY_RE.find(normTitle)?.let { m ->
            val e = m.groupValues[1].toIntOrNull()
            if (e != null) return EpisodeMatchInfo(1, e.coerceAtLeast(1), m.range.first)
        }
        return null
    }

    fun parse(
        text: String,
        redactionCtx: UrlRedactionContext,
        maxEntries: Int = DEFAULT_MAX_ENTRIES,
        includeSportsReplayVod: Boolean = false,
        allowPrivateLan: Boolean = true,
        lanOrigin: LanArtworkOriginPolicy.Pin? = null,
    ): M3uParseResult = parse(
        source = Buffer().writeUtf8(text),
        redactionCtx = redactionCtx,
        maxEntries = maxEntries,
        includeSportsReplayVod = includeSportsReplayVod,
        allowPrivateLan = allowPrivateLan,
        lanOrigin = lanOrigin,
    )

    fun parse(
        source: BufferedSource,
        redactionCtx: UrlRedactionContext,
        maxEntries: Int = DEFAULT_MAX_ENTRIES,
        includeSportsReplayVod: Boolean = false,
        allowPrivateLan: Boolean = true,
        lanOrigin: LanArtworkOriginPolicy.Pin? = null,
    ): M3uParseResult {
        val candidates = ArrayList<MappedChannelCandidate>(512)
        val stats = openStreamSession(
            source = source,
            redactionCtx = redactionCtx,
            maxEntries = maxEntries,
            includeSportsReplayVod = includeSportsReplayVod,
            allowPrivateLan = allowPrivateLan,
            logoSanitizer = { StreamUrlResolver.sanitizeSourceScopedLogoUrl(it, lanOrigin) },
            channelNumberParser = ::defaultChannelNumber,
            acceptStreamUrl = null,
            rewriteStreamUrl = null,
            detectVodEntries = true,
            collectEntryExtensions = true,
        ).use { session ->
            while (true) {
                val candidate = session.nextCandidate() ?: break
                candidates.add(candidate)
            }
            session.finishStats()
        }
        return M3uParseResult(
            candidates = candidates,
            discoveredEpgUrls = stats.discoveredEpgUrls,
            discoveredReplays = stats.discoveredReplays,
            truncated = stats.truncated,
            playlistTvgShiftMinutes = stats.playlistTvgShiftMinutes,
            entryExtensionsByStreamRef = stats.entryExtensionsByStreamRef,
        )
    }

    fun parseStreaming(
        text: String,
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
    ): M3uStreamStats = parseStreaming(
        source = Buffer().writeUtf8(text),
        redactionCtx = redactionCtx,
        maxEntries = maxEntries,
        includeSportsReplayVod = includeSportsReplayVod,
        allowPrivateLan = allowPrivateLan,
        logoSanitizer = logoSanitizer,
        channelNumberParser = channelNumberParser,
        acceptStreamUrl = acceptStreamUrl,
        rewriteStreamUrl = rewriteStreamUrl,
        detectVodEntries = detectVodEntries,
        onCandidate = onCandidate,
    )

    private const val MAX_COMMUNITY_PLAYLIST_BYTES = 8L * 1024L * 1024L

    /**
     * Streaming M3U parser with bounded clean-room fallback for community `TXT #genre#` and JSON
     * channel-array playlists (`CommunityPlaylistAdapter`). Starts with `#EXTM3U` / `#EXTINF`
     * always stay on the zero-buffer streaming M3U path. [acceptLiveGroup] filters emitted live
     * channels only. Parsed counts, limits and sort order refer to the full playlist.
     */
    suspend fun parseStreamingWithCommunityFallbackAsync(
        source: BufferedSource,
        redactionCtx: UrlRedactionContext,
        maxEntries: Int = DEFAULT_MAX_ENTRIES,
        includeSportsReplayVod: Boolean = false,
        allowPrivateLan: Boolean = false,
        rewriteStreamUrl: ((String) -> String)? = null,
        acceptLiveGroup: ((String) -> Boolean)? = null,
        lanOrigin: LanArtworkOriginPolicy.Pin? = null,
        onCandidate: suspend (MappedChannelCandidate) -> Unit,
    ): M3uStreamStats {
        val isGzip = source.request(2) &&
            (source.buffer[0].toInt() and 0xFF) == 0x1F &&
            (source.buffer[1].toInt() and 0xFF) == 0x8B
        val peekSource: BufferedSource = if (isGzip) {
            BoundedBufferedSource(wrapGzipBufferedSource(source), MAX_DECOMPRESSED_BYTES).buffer()
        } else {
            BoundedBufferedSource(source, MAX_DECOMPRESSED_BYTES).buffer()
        }
        val probe = peekSource.peek().use { p ->
            p.request(4096L)
            val count = minOf(4096L, p.buffer.size)
            if (count > 0L) p.readUtf8(count) else ""
        }
        val trimmedProbe = probe.trimStart('\uFEFF', ' ', '\t', '\r', '\n')
        val looksLikeCommunity = !trimmedProbe.startsWith("#EXTM3U", ignoreCase = true) &&
            !trimmedProbe.startsWith("#EXTINF", ignoreCase = true) &&
            (trimmedProbe.startsWith("[") || trimmedProbe.contains(",#genre#", ignoreCase = true) || trimmedProbe.contains(", #genre#", ignoreCase = true))
        if (!looksLikeCommunity) {
            return parseStreamingAsyncInternal(
                source = peekSource,
                redactionCtx = redactionCtx,
                maxEntries = maxEntries,
                includeSportsReplayVod = includeSportsReplayVod,
                allowPrivateLan = allowPrivateLan,
                rewriteStreamUrl = rewriteStreamUrl,
                acceptLiveGroup = acceptLiveGroup,
                logoSanitizer = { StreamUrlResolver.sanitizeSourceScopedLogoUrl(it, lanOrigin) },
                alreadyBounded = true,
                onCandidate = onCandidate,
            )
        }
        val rawText = peekSource.use {
            if (it.request(MAX_COMMUNITY_PLAYLIST_BYTES + 1L)) {
                return M3uStreamStats(parsedCount = 0, validHeader = false, truncated = true)
            }
            it.readUtf8()
        }
        val entries = CommunityPlaylistAdapter.parseAuto(rawText, allowPrivateLan = allowPrivateLan)
        var parsed = 0
        var accepted = 0
        var insecure = 0
        var truncated = false
        for ((idx, entry) in entries.withIndex()) {
            if ((idx and 0xFF) == 0) SyncRequests.checkActiveSuspend()
            val (cleanUrl, pipe) = entry.uris.firstNotNullOfOrNull { rawUri ->
                val pipe = StreamUrlResolver.splitUrlAndPipeHeaders(rawUri)
                val cleanUrl = rewriteStreamUrl?.invoke(pipe.cleanUrl) ?: pipe.cleanUrl
                if (StreamUrlResolver.containsCredentialPlaceholder(cleanUrl)) return@firstNotNullOfOrNull null
                val allowed = if (allowPrivateLan) {
                    UrlSecurityPolicy.isSafeHttpUrl(cleanUrl)
                } else {
                    UrlSecurityPolicy.isPublicNonLanHttpUrl(cleanUrl)
                }
                if (!allowed) return@firstNotNullOfOrNull null
                val credentialed = pipe.userAgent.isNotBlank() || pipe.referer.isNotBlank() ||
                    pipe.cookie.isNotBlank() || pipe.extraHeaders.isNotEmpty()
                if (!StreamUrlResolver.isCredentialSafeTransport(cleanUrl, credentialed = credentialed)) {
                    insecure++
                    if (StreamUrlResolver.isStrictHttpsCredentialsEnabled()) return@firstNotNullOfOrNull null
                }
                cleanUrl to pipe
            } ?: continue
            val safeGroup = SmartChannelMapper.sanitizeMetadataField(entry.group)
            val wanted = acceptLiveGroup == null || acceptLiveGroup(safeGroup)
            if (wanted && accepted++ >= maxEntries) {
                truncated = true
                break
            }
            parsed++
            if (!wanted) continue
            val tokenized = StreamUrlResolver.tokenizeUrlForStorage(cleanUrl, redactionCtx)
            val safeTitle = SmartChannelMapper.sanitizeMetadataField(entry.name)
            onCandidate(
                MappedChannelCandidate(
                    streamRef = tokenized,
                    tvgId = "",
                    tvgName = safeTitle.ifBlank { "Channel ${idx + 1}" },
                    title = safeTitle.ifBlank { "Channel ${idx + 1}" },
                    rawGroup = safeGroup,
                    channelNumber = null,
                    logoUrl = "",
                    sortOrder = idx,
                    streamUserAgent = pipe.userAgent,
                    streamReferer = pipe.referer,
                    streamHeaders = entryStreamHeaders(pipe.cookie, pipe.extraHeaders),
                ),
            )
        }
        return M3uStreamStats(
            parsedCount = parsed,
            validHeader = parsed > 0,
            truncated = truncated,
            insecureLiveEntries = insecure,
        )
    }

    private fun openStreamSession(
        source: BufferedSource,
        redactionCtx: UrlRedactionContext,
        maxEntries: Int,
        includeSportsReplayVod: Boolean,
        allowPrivateLan: Boolean,
        logoSanitizer: (String?) -> String,
        channelNumberParser: (String?) -> Int?,
        acceptStreamUrl: ((String) -> Boolean)?,
        rewriteStreamUrl: ((String) -> String)?,
        detectVodEntries: Boolean,
        collectEntryExtensions: Boolean = false,
        alreadyBounded: Boolean = false,
    ): M3uStreamSession {
        val effective: BufferedSource = if (alreadyBounded) {
            source
        } else {
            val isGzip = source.request(2) &&
                (source.buffer[0].toInt() and 0xFF) == 0x1F &&
                (source.buffer[1].toInt() and 0xFF) == 0x8B
            val rawEffective: BufferedSource = if (isGzip) wrapGzipBufferedSource(source) else source
            BoundedBufferedSource(rawEffective, MAX_DECOMPRESSED_BYTES).buffer()
        }
        return M3uStreamSession(
            reader = effective,
            redactionCtx = redactionCtx,
            maxEntries = maxEntries,
            includeSportsReplayVod = includeSportsReplayVod,
            allowPrivateLan = allowPrivateLan,
            logoSanitizer = logoSanitizer,
            channelNumberParser = channelNumberParser,
            acceptStreamUrl = acceptStreamUrl,
            rewriteStreamUrl = rewriteStreamUrl,
            detectVodEntries = detectVodEntries,
            collectEntryExtensions = collectEntryExtensions,
        )
    }

    private class M3uStreamSession(
        private val reader: BufferedSource,
        private val redactionCtx: UrlRedactionContext,
        private val maxEntries: Int,
        private val includeSportsReplayVod: Boolean,
        private val allowPrivateLan: Boolean,
        private val logoSanitizer: (String?) -> String,
        private val channelNumberParser: (String?) -> Int?,
        private val acceptStreamUrl: ((String) -> Boolean)?,
        private val rewriteStreamUrl: ((String) -> String)?,
        private val detectVodEntries: Boolean,
        private val collectEntryExtensions: Boolean,
    ) : Closeable {
        private val lineReader = BoundedUtf8LineReader(reader)
        private val discoveredEpgUrls = ArrayList<String>(4)
        private val discoveredReplays = ArrayList<SportsReplayEntity>()
        private val seenReplayIds = HashSet<String>()
        private val entryExtensionsByStreamRef =
            if (collectEntryExtensions) LinkedHashMap<String, M3uEntryExtensions>() else null
        private val pending = PendingM3uEntryState()
        private var playlistTvgShiftMinutes = 0
        private var playlistCatchupType = ""
        private var playlistCatchupDays: String? = null
        private var playlistCatchupSource = ""
        private var playlistCatchupCorrectionMinutes = 0
        private var lastRawGrpFull: String? = null
        private var lastParsedGrp: Pair<String, List<String>> = "" to emptyList()
        private var truncated = false
        private var validHeader = false
        private var insecureLiveEntries = 0
        private var orderIdx = 0
        private var acceptedCount = 0
        private var lineCount = 0
        private var firstLine = true
        private var done = false

        private fun isAllowedUrl(candidateUrl: String): Boolean =
            if (allowPrivateLan) StreamUrlResolver.isSafeHttpUrl(candidateUrl)
            else StreamUrlResolver.isPublicNonLanHttpUrl(candidateUrl)

        fun nextCandidate(acceptLiveGroup: ((String) -> Boolean)? = null, job: Job? = null): MappedChannelCandidate? {
            if (done) return null
            while (lineCount < MAX_LINES) {
                // Discovery and heavily filtered lists may not yield a single candidate to the caller.
                if ((lineCount and 0xFF) == 0) {
                    job?.ensureActive()
                    SyncRequests.checkActive()
                }
                var line = lineReader.readLine() ?: run {
                    done = true
                    return null
                }
                lineCount++
                if (lineReader.discarded) {
                    pending.resetAll()
                    continue
                }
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
                    val rawShift = headerAttrs["tvg-shift"]
                    if (!rawShift.isNullOrBlank()) {
                        playlistTvgShiftMinutes = StreamUrlResolver.parseTvgShiftMinutes(rawShift)
                    }
                    (headerAttrs["catchup"] ?: headerAttrs["catchup-type"])
                        ?.trim()
                        ?.takeIf { it.isNotEmpty() }
                        ?.let { playlistCatchupType = it.lowercase() }
                    (headerAttrs["catchup-days"] ?: headerAttrs["tvg-rec"] ?: headerAttrs["timeshift"])
                        ?.trim()
                        ?.takeIf { it.isNotEmpty() }
                        ?.let { playlistCatchupDays = it }
                    headerAttrs["catchup-source"]
                        ?.trim()
                        ?.takeIf { it.isNotEmpty() }
                        ?.let { playlistCatchupSource = it }
                    headerAttrs["catchup-correction"]
                        ?.takeIf { it.isNotBlank() }
                        ?.let { playlistCatchupCorrectionMinutes = StreamUrlResolver.parseCatchupCorrectionMinutes(it) }
                    // Union every header guide attribute panels emit (x-tvg-url, url-tvg, tvg-url), each
                    // comma-separated, de-duplicated and capped at 4 feeds like the sync layer.
                    for (attrName in HEADER_EPG_URL_ATTRS) {
                        val rawHeader = headerAttrs[attrName]?.takeIf { it.isNotBlank() } ?: continue
                        for (part in rawHeader.split(',')) {
                            val clean = part.trim()
                            if (discoveredEpgUrls.size < MAX_HEADER_EPG_URLS &&
                                clean.isNotEmpty() && isAllowedUrl(clean) && clean !in discoveredEpgUrls
                            ) {
                                discoveredEpgUrls.add(clean)
                            }
                        }
                    }
                    continue
                }
                if (pending.consumeDirective(trimmed, parseKodiProps = true)) continue
                if (trimmed.startsWith("#")) continue

                val rawExtinf = pending.rawExtinfLine
                val inlineMatch = if (rawExtinf == null) SIMPLE_INLINE_NAME_RE.matchEntire(trimmed) else null
                val streamLine: String
                val inlineTitle: String
                val finiteDuration: Boolean
                if (rawExtinf != null) {
                    streamLine = trimmed
                    inlineTitle = ""
                    finiteDuration = pending.finiteDuration
                } else if (inlineMatch != null) {
                    streamLine = inlineMatch.groupValues[1].trim()
                    inlineTitle = inlineMatch.groupValues[2].trim()
                    finiteDuration = false
                } else {
                    pending.resetHeadersOnly()
                    continue
                }

                // R3: Fast-reject VOD/series URLs and non-radio finite durations BEFORE parsing #EXTINF attributes.
                if (detectVodEntries && !includeSportsReplayVod && rewriteStreamUrl == null) {
                    val quickPath = streamLine.substringBefore('|').substringBefore('?')
                    if (VOD_PATH_RE.containsMatchIn(quickPath) ||
                        VOD_EXT_RE.containsMatchIn(quickPath) ||
                        (finiteDuration && (rawExtinf == null || !rawExtinf.contains("radio", ignoreCase = true)))
                    ) {
                        pending.resetAll()
                        continue
                    }
                }

                val attrs: Map<String, String>
                val parsedTitle: String
                if (rawExtinf != null) {
                    val parsed = parseExtinfLine(rawExtinf)
                    attrs = parsed.first
                    parsedTitle = parsed.second
                } else {
                    attrs = emptyMap()
                    parsedTitle = ""
                }

                val declaredRadio = isDeclaredRadio(attrs["radio"])
                if (detectVodEntries && !includeSportsReplayVod && rewriteStreamUrl == null && finiteDuration && !declaredRadio) {
                    pending.resetAll()
                    continue
                }

                val parsedPipe = StreamUrlResolver.splitUrlAndPipeHeaders(streamLine)
                val rawUrl = parsedPipe.cleanUrl.let { u -> rewriteStreamUrl?.invoke(u) ?: u }
                val rawGrpFull = attrs["group-title"]?.takeIf { it.isNotBlank() } ?: pending.extGrp
                val (rawGrp, groupTags) = if (rawGrpFull == lastRawGrpFull) {
                    lastParsedGrp
                } else {
                    parseGroupTitleAndTags(rawGrpFull).also { parsed ->
                        lastRawGrpFull = rawGrpFull
                        lastParsedGrp = parsed
                    }
                }
                val tvgName = attrs["tvg-name"].orEmpty().trim()
                val title = parsedTitle.ifBlank { inlineTitle }.ifBlank { tvgName }.ifBlank { "Untitled" }
                val rawLogo = attrs["tvg-logo"]
                val rawUa = parsedPipe.userAgent.ifBlank { attrs["user-agent"] ?: pending.userAgent }
                val rawRef = parsedPipe.referer.ifBlank { attrs["referrer"] ?: attrs["referer"] ?: pending.referer }
                val rawCookie = parsedPipe.cookie.ifBlank { attrs["cookies"] ?: attrs["cookie"] ?: pending.cookie }
                val rawDrmType = pending.drmLicenseType
                val rawDrmKey = pending.drmLicenseKey
                val rawDrmManifestType = pending.drmManifestType

                pending.resetAll()

                if (!isAllowedUrl(rawUrl) || StreamUrlResolver.containsCredentialPlaceholder(rawUrl)) continue
                if (acceptStreamUrl != null && !acceptStreamUrl(rawUrl)) continue

                val pathBeforeQuery = rawUrl.substringBefore('?')
                // An explicit station declaration beats duration-only VOD heuristics. Track evidence still
                // decides presentation, so a mislabeled TV stream retains all video and recovery behavior.
                // Do NOT treat replay-named categories alone as VOD: live #EXTINF:-1 MPEG-TS/HLS channels
                // in replay-named groups (e.g. "UK| SOCCER REPLAY") stay live unless backed by VOD evidence.
                val isVodMedia = detectVodEntries && ((finiteDuration && !declaredRadio) ||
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
                                .lowercase()
                                .takeIf { it.length in 2..6 && it.all(Char::isLetterOrDigit) }
                                ?: "mp4"
                            val logoUrl = logoSanitizer(rawLogo)
                            discoveredReplays.add(
                                SportsReplayEntity(
                                    replayId = replayId,
                                    sourceId = redactionCtx.sourceId,
                                    categoryName = rawGrp,
                                    title = cleanTitle,
                                    streamRef = StreamUrlResolver.packReplayRef(
                                tokenizedVod, rawUa, rawRef,
                                StoredStreamHeaders.encode(entryStreamHeaders(StreamUrlResolver.sanitizeHeaderValue(rawCookie), parsedPipe.extraHeaders)),
                            ),
                                    containerExt = ext,
                                    addedEpochSec = 0L, // A refresh does not establish the broadcast date.
                                    iconUrl = logoUrl,
                                    normBlob = SmartChannelMapper.normalizeSearchBlob(cleanTitle),
                                ),
                            )
                        }
                    }
                    continue
                }

                val wanted = acceptLiveGroup == null || acceptLiveGroup(rawGrp)
                if (wanted && acceptedCount++ >= maxEntries) {
                    truncated = true
                    done = true
                    return null
                }

                val streamRefUrl = StreamUrlResolver.sanitizeHeaderValue(rawRef)
                val cleanCookie = StreamUrlResolver.sanitizeHeaderValue(rawCookie)

                if (rawUrl.startsWith("http://", true) &&
                    !StreamUrlResolver.isCredentialSafeTransport(
                        rawUrl,
                        streamRefUrl.isNotBlank() || cleanCookie.isNotEmpty() || parsedPipe.extraHeaders.isNotEmpty(),
                    )
                ) {
                    insecureLiveEntries++
                }
                val sortOrder = orderIdx++
                if (!wanted) continue

                val tvgId = attrs["tvg-id"].orEmpty().trim()
                val logoUrl = logoSanitizer(rawLogo)
                val chNum = channelNumberParser(attrs["tvg-chno"] ?: attrs["channel-number"])
                val ownCatchupSource = attrs["catchup-source"].orEmpty().trim()
                val ownCatchupType = (attrs["catchup"] ?: attrs["catchup-type"] ?: "").trim().lowercase()
                val ownCatchupDays = (attrs["catchup-days"] ?: attrs["tvg-rec"] ?: attrs["timeshift"])
                    ?.takeIf { it.isNotBlank() }
                // An explicit zero (or catchup="none") opts this channel out of archive playback and sibling fallback (T02).
                val ownDeclinesType = ownCatchupType == "none"
                val ownDeclinesZero = ownCatchupDays?.trim()?.toIntOrNull() == 0 &&
                    ownCatchupType.isEmpty() && ownCatchupSource.isEmpty()
                val declinesCatchup = ownDeclinesType || ownDeclinesZero
                val headerDeclinesType = playlistCatchupType == "none"
                val headerDeclinesZero = playlistCatchupDays?.trim()?.toIntOrNull() == 0 &&
                    playlistCatchupType.isEmpty() && playlistCatchupSource.isEmpty()
                val ownDeclaresAny = ownCatchupType.isNotEmpty() || ownCatchupDays != null || ownCatchupSource.isNotEmpty()
                val effectiveDeclinesCatchup = declinesCatchup || (!ownDeclaresAny && (headerDeclinesType || headerDeclinesZero))
                val effectivePlaylistCatchupType = if (headerDeclinesType) "" else playlistCatchupType
                val effectivePlaylistCatchupSource = if (headerDeclinesType || headerDeclinesZero) "" else playlistCatchupSource
                val rawCatchupSource = if (effectiveDeclinesCatchup) "" else ownCatchupSource.ifEmpty { effectivePlaylistCatchupSource }
                val catchupType = if (effectiveDeclinesCatchup) "" else ownCatchupType.ifEmpty { effectivePlaylistCatchupType }
                val rawCatchupDays = if (effectiveDeclinesCatchup) "0" else (ownCatchupDays ?: playlistCatchupDays)
                val catchupDays = (rawCatchupDays ?: "")
                    .trim()
                    .toIntOrNull()
                    ?.coerceIn(0, 30)
                    ?: 0
                val hasCatchup = !effectiveDeclinesCatchup && (catchupType.isNotEmpty() || catchupDays > 0 || rawCatchupSource.isNotEmpty())
                val catchupDisabled = effectiveDeclinesCatchup && !hasCatchup
                val tvgShiftMinutes = attrs["tvg-shift"]?.takeIf { it.isNotBlank() }
                    ?.let(StreamUrlResolver::parseTvgShiftMinutes)
                    ?: playlistTvgShiftMinutes
                val catchupCorrectionMinutes = attrs["catchup-correction"]?.takeIf { it.isNotBlank() }
                    ?.let(StreamUrlResolver::parseCatchupCorrectionMinutes)
                    ?: playlistCatchupCorrectionMinutes
                val streamUa = StreamUrlResolver.sanitizeHeaderValue(rawUa)
                val tokenizedRef = StreamUrlResolver.tokenizeUrlForStorage(rawUrl, redactionCtx)
                val tokenizedCatchup = if (rawCatchupSource.isNotEmpty() &&
                    !StreamUrlResolver.containsCredentialPlaceholder(rawCatchupSource) &&
                    isAllowedCatchupSource(rawCatchupSource, ::isAllowedUrl)
                ) {
                    StreamUrlResolver.tokenizeUrlForStorage(rawCatchupSource, redactionCtx)
                } else {
                    ""
                }
                val drmScheme = parseKodiDrmScheme(rawDrmType)
                val sanitizedDrmLicense = sanitizeKodiDrmLicenseKey(drmScheme, rawDrmKey, ::isAllowedUrl)
                val drmLicenseRef = com.dialbird.app.data.config.DrmConfigResolver.encodeLicenseRefWithManifestType(
                    licenseRef = sanitizedDrmLicense,
                    manifestType = rawDrmManifestType,
                )
                if (collectEntryExtensions && entryExtensionsByStreamRef != null) {
                    if (declaredRadio || tvgShiftMinutes != 0 ||
                        catchupCorrectionMinutes != 0 ||
                        groupTags.size > 1 ||
                        cleanCookie.isNotEmpty() ||
                        parsedPipe.extraHeaders.isNotEmpty()
                    ) {
                        if (entryExtensionsByStreamRef.size < 25_000) {
                            entryExtensionsByStreamRef[tokenizedRef] = M3uEntryExtensions(
                                streamRef = tokenizedRef,
                                tvgShiftMinutes = tvgShiftMinutes,
                                catchupCorrectionMinutes = catchupCorrectionMinutes,
                                groupTags = groupTags,
                                streamHeaders = parsedPipe.extraHeaders,
                                declaredRadio = declaredRadio,
                            )
                        }
                    }
                }

                return MappedChannelCandidate(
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
                    sortOrder = sortOrder,
                    drmScheme = if (drmLicenseRef.isNotEmpty()) drmScheme else "",
                    drmLicenseRef = drmLicenseRef,
                    tvgShiftMinutes = tvgShiftMinutes,
                    catchupCorrectionMinutes = catchupCorrectionMinutes,
                    streamHeaders = entryStreamHeaders(cleanCookie, parsedPipe.extraHeaders),
                    catchupDisabled = catchupDisabled,
                )
            }
            if (!truncated && lineCount >= MAX_LINES && !lineReader.isExhausted()) truncated = true
            done = true
            return null
        }

        fun finishStats(): M3uStreamStats = M3uStreamStats(
            discoveredEpgUrls = discoveredEpgUrls,
            discoveredReplays = discoveredReplays,
            parsedCount = orderIdx,
            truncated = truncated,
            validHeader = validHeader,
            insecureLiveEntries = insecureLiveEntries,
            playlistTvgShiftMinutes = playlistTvgShiftMinutes,
            entryExtensionsByStreamRef = entryExtensionsByStreamRef ?: emptyMap(),
        )

        override fun close() {
            reader.close()
        }
    }

    suspend fun parseStreamingAsync(
        source: BufferedSource,
        redactionCtx: UrlRedactionContext,
        maxEntries: Int = DEFAULT_MAX_ENTRIES,
        includeSportsReplayVod: Boolean = false,
        allowPrivateLan: Boolean = true,
        logoSanitizer: (String?) -> String = StreamUrlResolver::sanitizePublicLogoUrl,
        channelNumberParser: (String?) -> Int? = ::defaultChannelNumber,
        acceptStreamUrl: ((String) -> Boolean)? = null,
        rewriteStreamUrl: ((String) -> String)? = null,
        detectVodEntries: Boolean = true,
        acceptLiveGroup: ((String) -> Boolean)? = null,
        onCandidate: suspend (MappedChannelCandidate) -> Unit,
    ): M3uStreamStats = parseStreamingAsyncInternal(
        source = source,
        redactionCtx = redactionCtx,
        maxEntries = maxEntries,
        includeSportsReplayVod = includeSportsReplayVod,
        allowPrivateLan = allowPrivateLan,
        logoSanitizer = logoSanitizer,
        channelNumberParser = channelNumberParser,
        acceptStreamUrl = acceptStreamUrl,
        rewriteStreamUrl = rewriteStreamUrl,
        detectVodEntries = detectVodEntries,
        acceptLiveGroup = acceptLiveGroup,
        alreadyBounded = false,
        onCandidate = onCandidate,
    )

    private suspend fun parseStreamingAsyncInternal(
        source: BufferedSource,
        redactionCtx: UrlRedactionContext,
        maxEntries: Int = DEFAULT_MAX_ENTRIES,
        includeSportsReplayVod: Boolean = false,
        allowPrivateLan: Boolean = true,
        logoSanitizer: (String?) -> String = StreamUrlResolver::sanitizePublicLogoUrl,
        channelNumberParser: (String?) -> Int? = ::defaultChannelNumber,
        acceptStreamUrl: ((String) -> Boolean)? = null,
        rewriteStreamUrl: ((String) -> String)? = null,
        detectVodEntries: Boolean = true,
        acceptLiveGroup: ((String) -> Boolean)? = null,
        alreadyBounded: Boolean = false,
        onCandidate: suspend (MappedChannelCandidate) -> Unit,
    ): M3uStreamStats = openStreamSession(
        source = source,
        redactionCtx = redactionCtx,
        maxEntries = maxEntries,
        includeSportsReplayVod = includeSportsReplayVod,
        allowPrivateLan = allowPrivateLan,
        logoSanitizer = logoSanitizer,
        channelNumberParser = channelNumberParser,
        acceptStreamUrl = acceptStreamUrl,
        rewriteStreamUrl = rewriteStreamUrl,
        detectVodEntries = detectVodEntries,
        alreadyBounded = alreadyBounded,
    ).use { session ->
        val job = currentCoroutineContext()[Job]
        while (true) {
            val candidate = session.nextCandidate(acceptLiveGroup, job) ?: break
            onCandidate(candidate)
        }
        session.finishStats()
    }

    fun parseStreaming(
        source: BufferedSource,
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
    ): M3uStreamStats = openStreamSession(
        source = source,
        redactionCtx = redactionCtx,
        maxEntries = maxEntries,
        includeSportsReplayVod = includeSportsReplayVod,
        allowPrivateLan = allowPrivateLan,
        logoSanitizer = logoSanitizer,
        channelNumberParser = channelNumberParser,
        acceptStreamUrl = acceptStreamUrl,
        rewriteStreamUrl = rewriteStreamUrl,
        detectVodEntries = detectVodEntries,
    ).use { session ->
        while (true) {
            val candidate = session.nextCandidate() ?: break
            onCandidate(candidate)
        }
        session.finishStats()
    }

    /** Per-entry Cookie plus pipe extras (Origin) restricted to the persisted [StoredStreamHeaders] allow-list. */
    internal fun entryStreamHeaders(cleanCookie: String, extraHeaders: Map<String, String>): Map<String, String> {
        if (cleanCookie.isEmpty() && extraHeaders.isEmpty()) return emptyMap()
        val out = LinkedHashMap<String, String>()
        if (cleanCookie.isNotEmpty()) out["Cookie"] = cleanCookie
        for ((rawName, value) in extraHeaders) {
            val name = StoredStreamHeaders.canonicalName(rawName) ?: continue
            if (value.isNotEmpty() && name !in out) out[name] = value
        }
        return out
    }

    /** Default (digits-only, >= 1) `tvg-chno` / `channel-number` parser. */
    fun defaultChannelNumber(raw: String?): Int? =
        raw
            ?.trim()
            ?.takeIf { it.all(Char::isDigit) && it.isNotEmpty() }
            ?.toIntOrNull()
            ?.takeIf { it >= 1 }

    internal fun parseKodiDrmScheme(rawType: String): String =
        when (rawType.trim().lowercase()) {
            "clearkey", "org.w3.clearkey" -> DrmScheme.CLEARKEY.name
            "widevine", "com.widevine.alpha" -> DrmScheme.WIDEVINE.name
            else -> ""
        }

    internal fun isAllowedCatchupSource(raw: String, isAllowedUrl: (String) -> Boolean): Boolean {
        val clean = raw.trim()
        if (clean.isEmpty() || clean.length > 4_096) return false
        if (clean.any { it.code < 0x20 || it.code == 0x7F } || '\\' in clean) return false
        if (clean.startsWith("http://", ignoreCase = true) || clean.startsWith("https://", ignoreCase = true)) {
            return isAllowedUrl(clean)
        }
        if (clean.startsWith("//")) return false
        if (clean.startsWith("?") || clean.startsWith("/")) return true
        if (URI_SCHEME_RE.containsMatchIn(clean)) return false
        return true
    }

    internal fun sanitizeKodiDrmLicenseKey(
        drmScheme: String,
        rawKey: String,
        isAllowedUrl: (String) -> Boolean,
    ): String {
        if (drmScheme.isEmpty()) return ""
        val clean = rawKey.replace("\r", "").replace("\n", "").replace("\u0000", "").trim()
        if (clean.isEmpty() || clean.length > 8_192) return ""
        if (clean.startsWith("http://", ignoreCase = true) || clean.startsWith("https://", ignoreCase = true)) {
            val split = StreamUrlResolver.splitUrlAndPipeHeaders(clean)
            if (!isAllowedUrl(split.cleanUrl) || StreamUrlResolver.containsCredentialPlaceholder(clean)) {
                return ""
            }
            return clean
        }
        if (drmScheme != DrmScheme.CLEARKEY.name) return ""
        if (URI_SCHEME_RE.containsMatchIn(clean) || clean.startsWith("//")) return ""
        return if (isValidClearKeySyntax(clean)) clean else ""
    }

    private fun isValidClearKeySyntax(raw: String): Boolean {
        if (raw.startsWith("{")) {
            val root = runCatching { Json.parseToJsonElement(raw) as? JsonObject }.getOrNull() ?: return false
            val keys = root["keys"] as? JsonArray ?: return false
            if (keys.isEmpty()) return false
            return keys.any { el ->
                val obj = el as? JsonObject ?: return@any false
                val kid = (obj["kid"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
                val key = (obj["k"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
                kid.isNotEmpty() && key.isNotEmpty() &&
                    CLEARKEY_TOKEN_RE.matches(kid) && CLEARKEY_TOKEN_RE.matches(key)
            }
        }
        var validPairs = 0
        for (entry in raw.split(',', ';', ' ', '\t')) {
            val token = entry.trim()
            if (token.isEmpty()) continue
            val colon = token.indexOf(':')
            if (colon <= 0 || colon >= token.length - 1 || token.indexOf(':', colon + 1) >= 0) return false
            val kid = token.substring(0, colon).trim().replace("-", "")
            val key = token.substring(colon + 1).trim().replace("-", "")
            if (!CLEARKEY_TOKEN_RE.matches(kid) || !CLEARKEY_TOKEN_RE.matches(key)) return false
            validPairs++
        }
        return validPairs > 0
    }

    fun parseExtinfLine(line: String): Pair<Map<String, String>, String> {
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
                    val key = attrSection.substring(keyStart, keyEnd).lowercase()
                    if (valEnd >= 0) {
                        val rawValue = attrSection.substring(valStart, valEnd)
                        val value = if (rawValue.indexOf('\n') >= 0 || rawValue.indexOf('\r') >= 0) {
                            IngestRegexes.CR_LF_RE.replace(rawValue, " ").trim()
                        } else {
                            rawValue.trim()
                        }
                        if (key.isNotEmpty()) attrs[key] = value
                        i = valEnd + 1
                        continue
                    } else {
                        // Unclosed quote: capture rest safely up to comma/end without re-parsing inside value
                        val commaFallback = attrSection.indexOf(',', valStart).let { if (it >= 0) it else len }
                        val rawValue = attrSection.substring(valStart, commaFallback)
                        val value = if (rawValue.indexOf('\n') >= 0 || rawValue.indexOf('\r') >= 0) {
                            IngestRegexes.CR_LF_RE.replace(rawValue, " ").trim()
                        } else {
                            rawValue.trim()
                        }
                        if (key.isNotEmpty() && value.isNotEmpty()) attrs[key] = value
                        i = commaFallback + 1
                        continue
                    }
                } else if (valPos < len) {
                    val valStart = valPos
                    while (valPos < len && attrSection[valPos] != ' ' && attrSection[valPos] != '\t' && attrSection[valPos] != ',') {
                        valPos++
                    }
                    val key = attrSection.substring(keyStart, keyEnd).lowercase()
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
     * Captures Movie and Series VOD lines up to [maxItems] in memory without touching storage.
     */
    fun parseVodOnDemand(
        text: String,
        redactionCtx: UrlRedactionContext,
        allowPrivateLan: Boolean = true,
        maxItems: Int = DEFAULT_MAX_M3U_VOD_ITEMS,
        lanOrigin: LanArtworkOriginPolicy.Pin? = null,
    ): M3uVodCatalog = parseVodOnDemand(
        source = Buffer().writeUtf8(text),
        redactionCtx = redactionCtx,
        allowPrivateLan = allowPrivateLan,
        maxItems = maxItems,
        lanOrigin = lanOrigin,
    )

    fun parseVodOnDemand(
        source: BufferedSource,
        redactionCtx: UrlRedactionContext,
        allowPrivateLan: Boolean = true,
        maxItems: Int = DEFAULT_MAX_M3U_VOD_ITEMS,
        lanOrigin: LanArtworkOriginPolicy.Pin? = null,
    ): M3uVodCatalog {
        fun isAllowedUrl(candidateUrl: String): Boolean =
            if (allowPrivateLan) StreamUrlResolver.isSafeHttpUrl(candidateUrl)
            else StreamUrlResolver.isPublicNonLanHttpUrl(candidateUrl)

        val isGzip = source.request(2) &&
            (source.buffer[0].toInt() and 0xFF) == 0x1F &&
            (source.buffer[1].toInt() and 0xFF) == 0x8B
        val rawEffective: BufferedSource = if (isGzip) wrapGzipBufferedSource(source) else source
        val effective = BoundedBufferedSource(rawEffective, MAX_DECOMPRESSED_BYTES).buffer()

        val moviesByCat = LinkedHashMap<String, MutableList<VodCatalogItem>>()
        val seriesByCat = LinkedHashMap<String, LinkedHashMap<String, VodCatalogItem>>()
        val seriesEpisodes = LinkedHashMap<String, LinkedHashMap<Int, MutableList<VodEpisodeItem>>>()
        val seenMovieIds = HashSet<String>()
        val seenEpisodeIds = HashSet<String>()
        // A one-way item hash alone cannot identify a removed playlist. Keep that
        // legacy key as the first component and append an opaque ownership tag.
        val ownerTag = SmartChannelMapper.sha256Hex16(redactionCtx.sourceId, "m3u-progress")

        val pending = PendingM3uEntryState()
        var totalCaptured = 0
        var truncated = false
        var lineCount = 0

        effective.use { reader ->
            val lineReader = BoundedUtf8LineReader(reader)
            var firstLine = true
            while (lineCount < MAX_LINES) {
                var line = lineReader.readLine() ?: break
                lineCount++
                if (lineReader.discarded) {
                    pending.resetAll()
                    continue
                }
                if (firstLine) {
                    firstLine = false
                    if (line.startsWith("\uFEFF")) line = line.substring(1)
                }
                val trimmed = line.trim()
                if (trimmed.isEmpty()) continue
                if (pending.consumeDirective(trimmed, parseKodiProps = false)) continue
                if (trimmed.startsWith("#")) continue

                val rawExtinf = pending.rawExtinfLine
                if (rawExtinf == null) {
                    pending.resetHeadersOnly()
                    continue
                }
                val finiteDuration = pending.finiteDuration
                if (!finiteDuration) {
                    val quickPath = trimmed.substringBefore('|').substringBefore('?')
                    if (!VOD_PATH_RE.containsMatchIn(quickPath) && !VOD_EXT_RE.containsMatchIn(quickPath)) {
                        pending.resetAll()
                        continue
                    }
                }
                val (attrs, parsedTitle) = parseExtinfLine(rawExtinf)

                val parsedPipe = StreamUrlResolver.splitUrlAndPipeHeaders(trimmed)
                val rawUrl = parsedPipe.cleanUrl
                val rawGrpFull = (attrs["group-title"]?.takeIf { it.isNotBlank() } ?: pending.extGrp).trim()
                val (rawGrp, _) = parseGroupTitleAndTags(rawGrpFull)
                val rawTitle = parsedTitle.ifBlank { attrs["tvg-name"].orEmpty().trim() }.ifBlank { "Untitled" }
                val rawLogo = attrs["tvg-logo"]
                val rawUa = parsedPipe.userAgent.ifBlank { attrs["user-agent"] ?: pending.userAgent }
                val rawRef = parsedPipe.referer.ifBlank { attrs["referrer"] ?: attrs["referer"] ?: pending.referer }
                val rawCookie = parsedPipe.cookie.ifBlank { attrs["cookies"] ?: attrs["cookie"] ?: pending.cookie }

                pending.resetAll()

                if (!isAllowedUrl(rawUrl) || StreamUrlResolver.containsCredentialPlaceholder(rawUrl)) continue
                val pathBeforeQuery = rawUrl.substringBefore('?')
                val isVodMedia = (finiteDuration && !isDeclaredRadio(attrs["radio"])) || VOD_PATH_RE.containsMatchIn(pathBeforeQuery) || VOD_EXT_RE.containsMatchIn(pathBeforeQuery)
                if (!isVodMedia) continue

                if (totalCaptured >= maxItems) {
                    truncated = true
                    break
                }

                val logoUrl = StreamUrlResolver.sanitizeSourceScopedLogoUrl(rawLogo, lanOrigin)
                val streamUa = StreamUrlResolver.sanitizeHeaderValue(rawUa)
                val streamRefUrl = StreamUrlResolver.sanitizeHeaderValue(rawRef)
                // Same per-entry Cookie/Origin handling as live entries (D-30), so M3U movies and episodes that
                // need the playlist session cookie play like the live channels of the same playlist.
                val streamHeadersRef = StoredStreamHeaders.encode(
                    entryStreamHeaders(StreamUrlResolver.sanitizeHeaderValue(rawCookie), parsedPipe.extraHeaders),
                )

                val cleanTitle = SmartChannelMapper.sanitizeMetadataField(SmartChannelMapper.normalizeDisplayText(rawTitle))
                val tokenizedRef = StreamUrlResolver.tokenizeUrlForStorage(rawUrl, redactionCtx)
                val ext = pathBeforeQuery.substringAfterLast('.', "mp4")
                    .lowercase()
                    .takeIf { it.length in 2..6 && it.all(Char::isLetterOrDigit) }
                    ?: "mp4"

                val movie = pathBeforeQuery.contains("/movie/", ignoreCase = true) ||
                    pathBeforeQuery.contains("/movies/", ignoreCase = true)
                val epMatch = if (movie) null else findSeriesEpisodeMatch(cleanTitle)
                val isSeriesPath = !movie && (pathBeforeQuery.contains("/series/", ignoreCase = true) ||
                    MULTILINGUAL_SERIES_CUE_RE.containsMatchIn(rawGrp))
                if (epMatch != null || isSeriesPath) {
                    val seasonNum = epMatch?.season ?: 1
                    val epNum = epMatch?.episode ?: 1
                    val seriesName = if (epMatch != null) {
                        cleanTitle.substring(0, epMatch.matchStart)
                            .trimEnd(' ', '-', '_', '|', ':')
                            .ifBlank { cleanTitle }
                    } else {
                        cleanTitle
                    }
                    val catName = rawGrp.ifBlank { "Series" }
                    val seriesKey = "${catName.lowercase()}|${seriesName.lowercase()}"
                    val seriesId = "m3u_ser_${SmartChannelMapper.sha256Hex16(redactionCtx.sourceId, seriesKey)}"
                    val epId = "m3u_ep_${SmartChannelMapper.sha256Hex16(redactionCtx.sourceId, tokenizedRef)}:$ownerTag"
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
                    val epMap = seriesEpisodes.getOrPut(seriesId) { LinkedHashMap() }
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
                            streamHeadersRef = streamHeadersRef,
                        ),
                    )
                    totalCaptured++
                } else {
                    val movieId = "m3u_vod_${SmartChannelMapper.sha256Hex16(redactionCtx.sourceId, tokenizedRef)}"
                    if (!seenMovieIds.add(movieId)) continue
                    val catName = rawGrp.ifBlank { "Movies" }
                    moviesByCat.getOrPut(catName) { ArrayList() }.add(
                        VodCatalogItem(
                            id = "$movieId:$ownerTag",
                            providerItemId = movieId,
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
                            streamHeadersRef = streamHeadersRef,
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
            seasons.keys.sorted().associateWith { seasonKey ->
                seasons[seasonKey]!!.sortedWith(compareBy<VodEpisodeItem> { it.episodeNumber }.thenBy { it.title })
            }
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
