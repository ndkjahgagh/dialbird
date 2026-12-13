package com.dialbird.app.data.ingest

import com.dialbird.app.data.config.StoredStreamHeaders
import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.config.UrlRedactionContext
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
import kotlinx.datetime.Clock
import okio.Buffer
import okio.BufferedSource
import okio.Closeable
import okio.EOFException
import okio.IOException
import okio.buffer
import okio.use

@Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")
expect open class M3uStreamParserBase()

enum class M3uMediaCue {
    LIVE,
    VOD,
    SERIES,
    SPORTS,
}

data class M3uEntryExtensions(
    val streamRef: String,
    val tvgShiftMinutes: Int = 0,
    val catchupCorrectionMinutes: Int = 0,
    val groupPrimary: String = "",
    val groupTags: List<String> = emptyList(),
    val streamCookie: String = "",
    val streamHeaders: Map<String, String> = emptyMap(),
    val detectedMediaCue: M3uMediaCue = M3uMediaCue.LIVE,
    val declaredRadio: Boolean = false,
)

data class M3uParseResult(
    val candidates: List<MappedChannelCandidate>,
    val discoveredEpgUrls: List<String> = emptyList(),
    val discoveredReplays: List<SportsReplayEntity> = emptyList(),
    val truncated: Boolean = false,
    val playlistTvgShiftMinutes: Int = 0,
    val entryExtensionsByStreamRef: Map<String, M3uEntryExtensions> = emptyMap(),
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
    val playlistTvgShiftMinutes: Int = 0,
    val entryExtensionsByStreamRef: Map<String, M3uEntryExtensions> = emptyMap(),
)

object M3uStreamParser : M3uStreamParserBase() {
    const val DEFAULT_MAX_ENTRIES = 150_000
    const val MAX_REPLAYS = 15_000
    const val DEFAULT_MAX_M3U_VOD_ITEMS = 10_000
    private const val MAX_DECOMPRESSED_BYTES = 128L * 1024L * 1024L
    private const val MAX_LINE_CHARS = 65_536
    // Live entries are bounded by maxEntries (150k) and total bytes by MAX_DECOMPRESSED_BYTES (128 MiB);
    // allow large mixed m3u_plus playlists with hundreds of thousands of VOD/series lines to complete (D-M3).
    private const val MAX_LINES = 5_000_000
    private val HEADER_EPG_URL_ATTRS = listOf("x-tvg-url", "url-tvg", "tvg-url")
    private const val MAX_HEADER_EPG_URLS = 4

    private fun isDeclaredRadio(value: String?) = when (value?.trim()?.lowercase()) {
        "true", "1", "yes" -> true
        else -> false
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
    private val MULTILINGUAL_VOD_CUE_RE = Regex(
        """(?:\b(?:vod|movies?|films?|cinema|cin[eé]ma|pel[ií]culas?|cine|estrenos|filmes|lan[cç]amentos|filme|kino)\b|افلام|أفلام|سينما|电影|電影|映画|영화|劇場版)""",
        RegexOption.IGNORE_CASE,
    )
    private val MULTILINGUAL_SPORTS_CUE_RE = Regex(
        """(?:\b(?:sports?|deportes?|esportes?|f[uú]tbol|futebol|fu[sß]ball|bundesliga|ppv|replays?|ufc|mma|boxing|nfl|nba|nhl|mlb|mls|f1|formula\s*1|tennis|golf|soccer|cricket|rugby|beinsports?)\b|رياضة|رياضه|بي\s*ان\s*سبورت|دوري|كأس|体育|體育|スポーツ|스포츠)""",
        RegexOption.IGNORE_CASE,
    )
    private val MULTILINGUAL_LIVE_CUE_RE = Regex(
        """(?:\b(?:live(?:\s+tv)?|en\s+vivo|ao\s+vivo|en\s+direct|directo|channels?|canales|canais|cha[iî]nes|sender|fernsehen|nachrichten|24/7)\b|مباشر|بث\s+مباشر|قنوات|直播|频道|頻道|テレビ|ライブ|생방송|실시간)""",
        RegexOption.IGNORE_CASE,
    )
    private val SIMPLE_INLINE_NAME_RE = Regex("""^(https?://.+?)\s+#Name:\s*(.+)$""", RegexOption.IGNORE_CASE)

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
            if (s != null && e != null) return EpisodeMatchInfo(s.coerceAtLeast(1), e.coerceAtLeast(1), m.range.first)
        }
        MULTILINGUAL_EPISODE_RE.find(normTitle)?.let { m ->
            val s = m.groupValues[1].toIntOrNull()
                ?: m.groupValues[3].toIntOrNull()
                ?: m.groupValues[5].toIntOrNull()
            val e = m.groupValues[2].toIntOrNull()
                ?: m.groupValues[4].toIntOrNull()
                ?: m.groupValues[6].toIntOrNull()
            if (s != null && e != null) return EpisodeMatchInfo(s.coerceAtLeast(1), e.coerceAtLeast(1), m.range.first)
        }
        ARABIC_EPISODE_RE.find(normTitle)?.let { m ->
            val s = m.groupValues[1].toIntOrNull()
            val e = m.groupValues[2].toIntOrNull()
            if (s != null && e != null) return EpisodeMatchInfo(s.coerceAtLeast(1), e.coerceAtLeast(1), m.range.first)
        }
        CJK_EPISODE_RE.find(normTitle)?.let { m ->
            val s = m.groupValues[1].toIntOrNull()
                ?: m.groupValues[2].toIntOrNull()
                ?: m.groupValues[3].toIntOrNull()
            val e = m.groupValues[4].toIntOrNull()
                ?: m.groupValues[5].toIntOrNull()
                ?: m.groupValues[6].toIntOrNull()
            if (s != null && e != null) return EpisodeMatchInfo(s.coerceAtLeast(1), e.coerceAtLeast(1), m.range.first)
        }
        CJK_EPISODE_ONLY_RE.find(normTitle)?.let { m ->
            val e = m.groupValues[1].toIntOrNull()
            if (e != null) return EpisodeMatchInfo(1, e.coerceAtLeast(1), m.range.first)
        }
        return null
    }

    fun parseSeriesEpisodeHint(title: String): Pair<Int, Int>? =
        findSeriesEpisodeMatch(SmartChannelMapper.normalizeDisplayText(title))?.let { it.season to it.episode }

    fun classifyMultilingualMediaCue(
        groupTitle: String,
        title: String,
        streamUrl: String = "",
    ): M3uMediaCue {
        val normGroup = SmartChannelMapper.normalizeDisplayText(groupTitle)
        val normTitle = SmartChannelMapper.normalizeDisplayText(title)
        val combined = "$normGroup $normTitle".trim()
        val pathBeforeQuery = streamUrl.substringBefore('?')
        if (pathBeforeQuery.contains("/series/", ignoreCase = true) ||
            parseSeriesEpisodeHint(normTitle) != null ||
            MULTILINGUAL_SERIES_CUE_RE.containsMatchIn(normGroup)
        ) {
            return M3uMediaCue.SERIES
        }
        if (SportsReplayFilter.isExplicitReplayCategory(normGroup) ||
            MULTILINGUAL_SPORTS_CUE_RE.containsMatchIn(combined)
        ) {
            return M3uMediaCue.SPORTS
        }
        if (VOD_PATH_RE.containsMatchIn(pathBeforeQuery) ||
            VOD_EXT_RE.containsMatchIn(pathBeforeQuery) ||
            (MULTILINGUAL_VOD_CUE_RE.containsMatchIn(normGroup) && !MULTILINGUAL_LIVE_CUE_RE.containsMatchIn(normGroup))
        ) {
            return M3uMediaCue.VOD
        }
        if (MULTILINGUAL_LIVE_CUE_RE.containsMatchIn(combined)) {
            return M3uMediaCue.LIVE
        }
        return M3uMediaCue.LIVE
    }

    fun parse(
        text: String,
        redactionCtx: UrlRedactionContext,
        maxEntries: Int = DEFAULT_MAX_ENTRIES,
        includeSportsReplayVod: Boolean = false,
        allowPrivateLan: Boolean = true,
    ): M3uParseResult = parse(
        source = Buffer().writeUtf8(text),
        redactionCtx = redactionCtx,
        maxEntries = maxEntries,
        includeSportsReplayVod = includeSportsReplayVod,
        allowPrivateLan = allowPrivateLan,
    )

    fun parse(
        source: BufferedSource,
        redactionCtx: UrlRedactionContext,
        maxEntries: Int = DEFAULT_MAX_ENTRIES,
        includeSportsReplayVod: Boolean = false,
        allowPrivateLan: Boolean = true,
    ): M3uParseResult {
        val candidates = ArrayList<MappedChannelCandidate>(512)
        val stats = openStreamSession(
            source = source,
            redactionCtx = redactionCtx,
            maxEntries = maxEntries,
            includeSportsReplayVod = includeSportsReplayVod,
            allowPrivateLan = allowPrivateLan,
            logoSanitizer = StreamUrlResolver::sanitizePublicLogoUrl,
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
    ): M3uStreamSession {
        val isGzip = source.request(2) &&
            (source.buffer[0].toInt() and 0xFF) == 0x1F &&
            (source.buffer[1].toInt() and 0xFF) == 0x8B
        val rawEffective: BufferedSource = if (isGzip) wrapGzipBufferedSource(source) else source
        val effective = BoundedBufferedSource(rawEffective, MAX_DECOMPRESSED_BYTES).buffer()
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
        private val discoveredEpgUrls = ArrayList<String>(4)
        private val discoveredReplays = ArrayList<SportsReplayEntity>()
        private val seenReplayIds = HashSet<String>()
        private val entryExtensionsByStreamRef =
            if (collectEntryExtensions) LinkedHashMap<String, M3uEntryExtensions>() else null
        private var playlistTvgShiftMinutes = 0
        private var truncated = false
        private var validHeader = false
        private var insecureLiveEntries = 0
        private var pendingAttrs: Map<String, String>? = null
        private var pendingTitle = ""
        private var finiteDuration = false
        private var pendingExtGrp = ""
        private var pendingUserAgent = ""
        private var pendingReferer = ""
        private var pendingCookie = ""
        private var pendingDrmLicenseType = ""
        private var pendingDrmLicenseKey = ""
        private var orderIdx = 0
        private var lineCount = 0
        private var firstLine = true
        private var done = false

        private fun isAllowedUrl(candidateUrl: String): Boolean =
            if (allowPrivateLan) StreamUrlResolver.isSafeHttpUrl(candidateUrl)
            else StreamUrlResolver.isPublicNonLanHttpUrl(candidateUrl)

        fun nextCandidate(): MappedChannelCandidate? {
            if (done) return null
            while (lineCount < MAX_LINES) {
                var line = readBoundedUtf8Line(reader) ?: run {
                    done = true
                    return null
                }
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
                    val rawShift = headerAttrs["tvg-shift"]
                    if (!rawShift.isNullOrBlank()) {
                        playlistTvgShiftMinutes = StreamUrlResolver.parseTvgShiftMinutes(rawShift)
                    }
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
                        opt.startsWith("http-cookie=", ignoreCase = true) ->
                            pendingCookie = opt.substringAfter('=').trim()
                    }
                    continue
                }
                if (trimmed.startsWith("#KODIPROP:", ignoreCase = true)) {
                    val prop = trimmed.substringAfter(':').trim()
                    val eqIdx = prop.indexOf('=')
                    if (eqIdx > 0) {
                        val key = prop.substring(0, eqIdx).trim().lowercase()
                        val value = prop.substring(eqIdx + 1).trim()
                        when (key) {
                            "inputstream.adaptive.license_type" -> pendingDrmLicenseType = value
                            "inputstream.adaptive.license_key" -> pendingDrmLicenseKey = value
                        }
                    }
                    continue
                }
                if (trimmed.startsWith("#EXTINF", ignoreCase = true)) {
                    if (pendingAttrs != null) {
                        pendingExtGrp = ""
                        pendingUserAgent = ""
                        pendingReferer = ""
                        pendingCookie = ""
                        pendingDrmLicenseType = ""
                        pendingDrmLicenseKey = ""
                    }
                    val duration = trimmed.substringAfter(':').trimStart().takeWhile { it.isDigit() || it == '.' || it == '-' }
                    finiteDuration = (duration.toDoubleOrNull() ?: 0.0) > 0
                    val (attrs, disp) = parseExtinfLine(trimmed)
                    pendingAttrs = attrs
                    pendingTitle = disp
                    continue
                }
                if (trimmed.startsWith("#")) continue

                val inlineMatch = if (pendingAttrs == null) SIMPLE_INLINE_NAME_RE.matchEntire(trimmed) else null
                val attrs: Map<String, String>
                val streamLine: String
                val inlineTitle: String
                if (pendingAttrs != null) {
                    attrs = pendingAttrs!!
                    streamLine = trimmed
                    inlineTitle = ""
                } else if (inlineMatch != null) {
                    attrs = emptyMap()
                    streamLine = inlineMatch.groupValues[1].trim()
                    inlineTitle = inlineMatch.groupValues[2].trim()
                    finiteDuration = false
                } else {
                    pendingExtGrp = ""
                    pendingUserAgent = ""
                    pendingReferer = ""
                    pendingCookie = ""
                    pendingDrmLicenseType = ""
                    pendingDrmLicenseKey = ""
                    continue
                }

                val parsedPipe = StreamUrlResolver.splitUrlAndPipeHeaders(streamLine)
                val rawUrl = parsedPipe.cleanUrl.let { u -> rewriteStreamUrl?.invoke(u) ?: u }
                val rawGrpFull = attrs["group-title"]?.takeIf { it.isNotBlank() } ?: pendingExtGrp
                val (rawGrp, groupTags) = parseGroupTitleAndTags(rawGrpFull)
                val tvgId = attrs["tvg-id"].orEmpty().trim()
                val tvgName = attrs["tvg-name"].orEmpty().trim()
                val title = pendingTitle.ifBlank { inlineTitle }.ifBlank { tvgName }.ifBlank { "Untitled" }
                val rawCatchupSource = attrs["catchup-source"].orEmpty().trim()
                val rawLogo = attrs["tvg-logo"]
                val rawChNo = attrs["tvg-chno"] ?: attrs["channel-number"]
                val catchupType = (attrs["catchup"] ?: attrs["catchup-type"] ?: "").trim().lowercase()
                val rawCatchupDays = attrs["catchup-days"] ?: attrs["tvg-rec"] ?: attrs["timeshift"]
                val rawUa = parsedPipe.userAgent.ifBlank { attrs["user-agent"] ?: pendingUserAgent }
                val rawRef = parsedPipe.referer.ifBlank { attrs["referrer"] ?: attrs["referer"] ?: pendingReferer }
                val rawCookie = parsedPipe.cookie.ifBlank { attrs["cookies"] ?: attrs["cookie"] ?: pendingCookie }
                val tvgShiftMinutes = attrs["tvg-shift"]?.takeIf { it.isNotBlank() }
                    ?.let(StreamUrlResolver::parseTvgShiftMinutes)
                    ?: playlistTvgShiftMinutes
                val catchupCorrectionMinutes = StreamUrlResolver.parseCatchupCorrectionMinutes(attrs["catchup-correction"])
                val rawDrmType = pendingDrmLicenseType
                val rawDrmKey = pendingDrmLicenseKey

                pendingAttrs = null
                pendingTitle = ""
                pendingExtGrp = ""
                pendingUserAgent = ""
                pendingReferer = ""
                pendingCookie = ""
                pendingDrmLicenseType = ""
                pendingDrmLicenseKey = ""

                if (!isAllowedUrl(rawUrl) || StreamUrlResolver.containsCredentialPlaceholder(rawUrl)) continue
                if (acceptStreamUrl != null && !acceptStreamUrl(rawUrl)) continue

                val pathBeforeQuery = rawUrl.substringBefore('?')
                // An explicit station declaration beats duration-only VOD heuristics. Track evidence still
                // decides presentation, so a mislabeled TV stream retains all video and recovery behavior.
                val declaredRadio = isDeclaredRadio(attrs["radio"])
                val isVodMedia = detectVodEntries && ((finiteDuration && !declaredRadio) || SportsReplayFilter.isExplicitReplayCategory(rawGrp) ||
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
                                    streamRef = tokenizedVod,
                                    containerExt = ext,
                                    addedEpochSec = Clock.System.now().epochSeconds,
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
                    done = true
                    return null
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
                val drmScheme = parseKodiDrmScheme(rawDrmType)
                val drmLicenseRef = sanitizeKodiDrmLicenseKey(drmScheme, rawDrmKey, ::isAllowedUrl)
                val cleanCookie = StreamUrlResolver.sanitizeHeaderValue(rawCookie)
                if (collectEntryExtensions && entryExtensionsByStreamRef != null) {
                    val mediaCue = classifyMultilingualMediaCue(rawGrpFull, title, rawUrl)
                    if (declaredRadio || tvgShiftMinutes != 0 ||
                        catchupCorrectionMinutes != 0 ||
                        groupTags.size > 1 ||
                        cleanCookie.isNotEmpty() ||
                        parsedPipe.extraHeaders.isNotEmpty() ||
                        mediaCue != M3uMediaCue.LIVE
                    ) {
                        if (entryExtensionsByStreamRef.size < 25_000) {
                            entryExtensionsByStreamRef[tokenizedRef] = M3uEntryExtensions(
                                streamRef = tokenizedRef,
                                tvgShiftMinutes = tvgShiftMinutes,
                                catchupCorrectionMinutes = catchupCorrectionMinutes,
                                groupPrimary = rawGrp,
                                groupTags = groupTags,
                                streamCookie = cleanCookie,
                                streamHeaders = parsedPipe.extraHeaders,
                                detectedMediaCue = mediaCue,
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
                    sortOrder = orderIdx++,
                    drmScheme = if (drmLicenseRef.isNotEmpty()) drmScheme else "",
                    drmLicenseRef = drmLicenseRef,
                    tvgShiftMinutes = tvgShiftMinutes,
                    catchupCorrectionMinutes = catchupCorrectionMinutes,
                    streamHeaders = entryStreamHeaders(cleanCookie, parsedPipe.extraHeaders),
                )
            }
            if (!truncated && lineCount >= MAX_LINES && !reader.exhausted()) truncated = true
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
    ).use { session ->
        while (true) {
            val candidate = session.nextCandidate() ?: break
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
        return if (drmScheme == DrmScheme.CLEARKEY.name) clean else ""
    }

    private fun readBoundedUtf8Line(source: BufferedSource): String? {
        if (!source.request(1)) return null
        val sb = StringBuilder(256)
        while (source.request(1)) {
            val buf = source.buffer
            val first = buf[0].toInt() and 0xFF
            if (first == '\n'.code) {
                source.skip(1)
                return sb.toString()
            }
            if (first == '\r'.code) {
                source.skip(1)
                if (source.request(1) && source.buffer[0] == '\n'.code.toByte()) {
                    source.skip(1)
                }
                return sb.toString()
            }
            if (first < 0x80) {
                val room = MAX_LINE_CHARS - sb.length
                if (room <= 0) throw IOException("Playlist line exceeds $MAX_LINE_CHARS characters")
                val limit = minOf(buf.size, room.toLong()).toInt()
                var asciiLen = 0
                while (asciiLen < limit) {
                    val b = buf[asciiLen.toLong()].toInt() and 0xFF
                    if (b >= 0x80 || b == '\n'.code || b == '\r'.code) break
                    asciiLen++
                }
                if (asciiLen > 0) {
                    sb.append(source.readUtf8(asciiLen.toLong()))
                } else {
                    source.skip(1)
                    sb.append(first.toChar())
                }
            } else {
                val cp = try {
                    source.readUtf8CodePoint()
                } catch (_: EOFException) {
                    '\uFFFD'.code
                }
                val charCount = if (cp > 0xFFFF) 2 else 1
                if (sb.length + charCount > MAX_LINE_CHARS) {
                    throw IOException("Playlist line exceeds $MAX_LINE_CHARS characters")
                }
                if (cp <= 0xFFFF) {
                    sb.append(cp.toChar())
                } else {
                    val offset = cp - 0x10000
                    sb.append(((offset ushr 10) + 0xD800).toChar())
                    sb.append(((offset and 0x3FF) + 0xDC00).toChar())
                }
            }
        }
        return sb.toString()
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
    ): M3uVodCatalog = parseVodOnDemand(
        source = Buffer().writeUtf8(text),
        redactionCtx = redactionCtx,
        allowPrivateLan = allowPrivateLan,
        maxItems = maxItems,
    )

    fun parseVodOnDemand(
        source: BufferedSource,
        redactionCtx: UrlRedactionContext,
        allowPrivateLan: Boolean = true,
        maxItems: Int = DEFAULT_MAX_M3U_VOD_ITEMS,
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

        var pendingAttrs: Map<String, String>? = null
        var pendingTitle = ""
        var finiteDuration = false
        var pendingExtGrp = ""
        var pendingUserAgent = ""
        var pendingReferer = ""
        var pendingCookie = ""
        var totalCaptured = 0
        var truncated = false
        var lineCount = 0

        effective.use { reader ->
            var firstLine = true
            while (lineCount < MAX_LINES) {
                var line = readBoundedUtf8Line(reader) ?: break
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
                        opt.startsWith("http-cookie=", ignoreCase = true) ->
                            pendingCookie = opt.substringAfter('=').trim()
                    }
                    continue
                }
                if (trimmed.startsWith("#EXTINF", ignoreCase = true)) {
                    if (pendingAttrs != null) {
                        pendingExtGrp = ""
                        pendingUserAgent = ""
                        pendingReferer = ""
                        pendingCookie = ""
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
                    pendingCookie = ""
                    continue
                }

                val parsedPipe = StreamUrlResolver.splitUrlAndPipeHeaders(trimmed)
                val rawUrl = parsedPipe.cleanUrl
                val rawGrpFull = (attrs["group-title"]?.takeIf { it.isNotBlank() } ?: pendingExtGrp).trim()
                val (rawGrp, _) = parseGroupTitleAndTags(rawGrpFull)
                val rawTitle = pendingTitle.ifBlank { attrs["tvg-name"].orEmpty().trim() }.ifBlank { "Untitled" }
                val rawLogo = attrs["tvg-logo"]
                val rawUa = parsedPipe.userAgent.ifBlank { attrs["user-agent"] ?: pendingUserAgent }
                val rawRef = parsedPipe.referer.ifBlank { attrs["referrer"] ?: attrs["referer"] ?: pendingReferer }
                val rawCookie = parsedPipe.cookie.ifBlank { attrs["cookies"] ?: attrs["cookie"] ?: pendingCookie }

                pendingAttrs = null
                pendingTitle = ""
                pendingExtGrp = ""
                pendingUserAgent = ""
                pendingReferer = ""
                pendingCookie = ""

                if (!isAllowedUrl(rawUrl) || StreamUrlResolver.containsCredentialPlaceholder(rawUrl)) continue
                val pathBeforeQuery = rawUrl.substringBefore('?')
                val isVodMedia = (finiteDuration && !isDeclaredRadio(attrs["radio"])) || VOD_PATH_RE.containsMatchIn(pathBeforeQuery) || VOD_EXT_RE.containsMatchIn(pathBeforeQuery)
                if (!isVodMedia) continue

                if (totalCaptured >= maxItems) {
                    truncated = true
                    break
                }

                val logoUrl = StreamUrlResolver.sanitizePublicLogoUrl(rawLogo)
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

                val epMatch = findSeriesEpisodeMatch(cleanTitle)
                val isSeriesPath = pathBeforeQuery.contains("/series/", ignoreCase = true) ||
                    MULTILINGUAL_SERIES_CUE_RE.containsMatchIn(rawGrp)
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
