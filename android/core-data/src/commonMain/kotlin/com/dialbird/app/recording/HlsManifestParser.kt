package com.dialbird.app.recording

import kotlin.math.roundToLong

class HlsManifestParseException(message: String) : Exception(message)

sealed interface HlsPlaylist {
    val baseUri: String
}

enum class HlsPlaylistType {
    UNKNOWN,
    EVENT,
    VOD,
}

data class HlsEncryptionKey(
    val method: String,
    val uri: String? = null,
    val iv: String? = null,
    val keyFormat: String? = null,
    val keyFormatVersions: String? = null,
)

data class HlsInitSegment(
    val url: String,
    val byteRangeOffset: Long = 0L,
    val byteRangeLength: Long = -1L,
    val encryptionKey: HlsEncryptionKey? = null,
)

data class HlsMediaRendition(
    val type: String,
    val groupId: String,
    val name: String,
    val language: String? = null,
    val url: String? = null,
    val isDefault: Boolean = false,
    val isAutoselect: Boolean = false,
    val isForced: Boolean = false,
)

data class HlsVariant(
    val url: String,
    val bandwidth: Long,
    val averageBandwidth: Long? = null,
    val codecs: String? = null,
    val resolution: String? = null,
    val frameRate: Double? = null,
    val audioGroupId: String? = null,
    val videoGroupId: String? = null,
    val subtitlesGroupId: String? = null,
    val closedCaptionsGroupId: String? = null,
    val isTrickPlay: Boolean = false,
)

data class HlsMultivariantPlaylist(
    override val baseUri: String,
    val variants: List<HlsVariant>,
    val audios: List<HlsMediaRendition> = emptyList(),
    val videos: List<HlsMediaRendition> = emptyList(),
    val subtitles: List<HlsMediaRendition> = emptyList(),
    val closedCaptions: List<HlsMediaRendition> = emptyList(),
    val sessionKeys: List<HlsEncryptionKey> = emptyList(),
    val hasIndependentSegments: Boolean = false,
) : HlsPlaylist

data class HlsSegment(
    val url: String,
    val durationUs: Long,
    val title: String = "",
    val relativeDiscontinuitySequence: Int = 0,
    val initializationSegment: HlsInitSegment? = null,
    val encryptionKey: HlsEncryptionKey? = null,
    val byteRangeOffset: Long = 0L,
    val byteRangeLength: Long = -1L,
    val hasGapTag: Boolean = false,
    val programDateTime: String? = null,
)

data class HlsMediaPlaylist(
    override val baseUri: String,
    val targetDurationUs: Long,
    val mediaSequence: Long = 0L,
    val discontinuitySequence: Int = 0,
    val hasEndTag: Boolean = false,
    val playlistType: HlsPlaylistType = HlsPlaylistType.UNKNOWN,
    val hasIndependentSegments: Boolean = false,
    val protectionSchemes: String? = null,
    val segments: List<HlsSegment> = emptyList(),
) : HlsPlaylist

/**
 * Pure-Kotlin RFC 8216 HLS manifest parser supporting multivariant/master and media playlists
 * (VOD, EVENT, and live sliding windows) with zero Android or Media3 dependencies.
 */
object HlsManifestParser {

    private const val TAG_EXTM3U = "#EXTM3U"
    private const val TAG_TARGET_DURATION = "#EXT-X-TARGETDURATION:"
    private const val TAG_MEDIA_SEQUENCE = "#EXT-X-MEDIA-SEQUENCE:"
    private const val TAG_DISCONTINUITY_SEQUENCE = "#EXT-X-DISCONTINUITY-SEQUENCE:"
    private const val TAG_PLAYLIST_TYPE = "#EXT-X-PLAYLIST-TYPE:"
    private const val TAG_DISCONTINUITY = "#EXT-X-DISCONTINUITY"
    private const val TAG_ENDLIST = "#EXT-X-ENDLIST"
    private const val TAG_GAP = "#EXT-X-GAP"
    private const val TAG_INDEPENDENT_SEGMENTS = "#EXT-X-INDEPENDENT-SEGMENTS"
    private const val TAG_MAP = "#EXT-X-MAP:"
    private const val TAG_KEY = "#EXT-X-KEY:"
    private const val TAG_SESSION_KEY = "#EXT-X-SESSION-KEY:"
    private const val TAG_EXTINF = "#EXTINF:"
    private const val TAG_BYTERANGE = "#EXT-X-BYTERANGE:"
    private const val TAG_PROGRAM_DATE_TIME = "#EXT-X-PROGRAM-DATE-TIME:"
    private const val TAG_STREAM_INF = "#EXT-X-STREAM-INF:"
    private const val TAG_I_FRAME_STREAM_INF = "#EXT-X-I-FRAME-STREAM-INF:"
    private const val TAG_MEDIA = "#EXT-X-MEDIA:"
    private const val TAG_DEFINE = "#EXT-X-DEFINE:"

    private val SCHEME_RE = Regex("^[A-Za-z][A-Za-z0-9+.-]*:")
    private val VAR_REF_RE = Regex("""\{\$([A-Za-z0-9_-]+)\}""")

    fun parse(baseUri: String, manifestText: String): HlsPlaylist {
        val rawLines = normalizeLines(manifestText)
        val firstNonEmptyIdx = rawLines.indexOfFirst { it.isNotEmpty() }
        if (firstNonEmptyIdx < 0 || !rawLines[firstNonEmptyIdx].startsWith(TAG_EXTM3U)) {
            throw HlsManifestParseException("Input does not start with the #EXTM3U header.")
        }

        val variables = LinkedHashMap<String, String>()
        var isMaster = false
        for (i in (firstNonEmptyIdx + 1) until rawLines.size) {
            val line = rawLines[i]
            if (line.startsWith(TAG_STREAM_INF) ||
                line.startsWith(TAG_I_FRAME_STREAM_INF) ||
                line.startsWith(TAG_MEDIA)
            ) {
                isMaster = true
                break
            }
            if (line.startsWith(TAG_EXTINF) ||
                line.startsWith(TAG_TARGET_DURATION) ||
                line.startsWith(TAG_MEDIA_SEQUENCE) ||
                line == TAG_ENDLIST
            ) {
                break
            }
        }

        return if (isMaster) {
            parseMasterPlaylist(baseUri, rawLines, firstNonEmptyIdx + 1, variables)
        } else {
            parseMediaPlaylist(baseUri, rawLines, firstNonEmptyIdx + 1, variables)
        }
    }

    private fun normalizeLines(text: String): List<String> {
        val stripped = if (text.startsWith("\uFEFF")) text.substring(1) else text
        val out = ArrayList<String>()
        var start = 0
        val len = stripped.length
        while (start <= len) {
            var end = start
            while (end < len && stripped[end] != '\n' && stripped[end] != '\r') {
                end++
            }
            out.add(stripped.substring(start, end).trim())
            if (end >= len) break
            start = if (stripped[end] == '\r' && end + 1 < len && stripped[end + 1] == '\n') {
                end + 2
            } else {
                end + 1
            }
        }
        return out
    }

    private fun parseMasterPlaylist(
        baseUri: String,
        lines: List<String>,
        startIdx: Int,
        variables: MutableMap<String, String>,
    ): HlsMultivariantPlaylist {
        val variants = ArrayList<HlsVariant>()
        val audios = ArrayList<HlsMediaRendition>()
        val videos = ArrayList<HlsMediaRendition>()
        val subtitles = ArrayList<HlsMediaRendition>()
        val closedCaptions = ArrayList<HlsMediaRendition>()
        val sessionKeys = ArrayList<HlsEncryptionKey>()
        var hasIndependentSegments = false
        var pendingStreamAttrs: Map<String, String>? = null

        for (i in startIdx until lines.size) {
            val rawLine = lines[i]
            if (rawLine.isEmpty()) continue
            val line = substituteVariables(rawLine, variables)
            when {
                line.startsWith(TAG_DEFINE) -> {
                    parseDefine(line.removePrefix(TAG_DEFINE), baseUri, variables)
                }
                line == TAG_INDEPENDENT_SEGMENTS -> {
                    hasIndependentSegments = true
                }
                line.startsWith(TAG_SESSION_KEY) -> {
                    val attrs = parseAttributes(line.removePrefix(TAG_SESSION_KEY))
                    parseKeyAttributes(attrs, baseUri)?.let { sessionKeys.add(it) }
                }
                line.startsWith(TAG_MEDIA) -> {
                    val attrs = parseAttributes(line.removePrefix(TAG_MEDIA))
                    val type = attrs["TYPE"]?.uppercase().orEmpty()
                    val groupId = attrs["GROUP-ID"].orEmpty()
                    val name = attrs["NAME"].orEmpty()
                    val uri = attrs["URI"]?.takeIf { it.isNotEmpty() }?.let { resolveUri(baseUri, it) }
                    val rendition = HlsMediaRendition(
                        type = type,
                        groupId = groupId,
                        name = name,
                        language = attrs["LANGUAGE"],
                        url = uri,
                        isDefault = attrs["DEFAULT"].equals("YES", ignoreCase = true),
                        isAutoselect = attrs["AUTOSELECT"].equals("YES", ignoreCase = true),
                        isForced = attrs["FORCED"].equals("YES", ignoreCase = true),
                    )
                    when (type) {
                        "AUDIO" -> audios.add(rendition)
                        "VIDEO" -> videos.add(rendition)
                        "SUBTITLES" -> subtitles.add(rendition)
                        "CLOSED-CAPTIONS" -> closedCaptions.add(rendition)
                    }
                }
                line.startsWith(TAG_I_FRAME_STREAM_INF) -> {
                    val attrs = parseAttributes(line.removePrefix(TAG_I_FRAME_STREAM_INF))
                    val rawUri = attrs["URI"]?.takeIf { it.isNotEmpty() } ?: continue
                    val bw = attrs["BANDWIDTH"]?.toLongOrNull() ?: 0L
                    variants.add(
                        HlsVariant(
                            url = resolveUri(baseUri, rawUri),
                            bandwidth = bw,
                            averageBandwidth = attrs["AVERAGE-BANDWIDTH"]?.toLongOrNull(),
                            codecs = attrs["CODECS"],
                            resolution = attrs["RESOLUTION"],
                            videoGroupId = attrs["VIDEO"],
                            isTrickPlay = true,
                        ),
                    )
                }
                line.startsWith(TAG_STREAM_INF) -> {
                    pendingStreamAttrs = parseAttributes(line.removePrefix(TAG_STREAM_INF))
                }
                line.startsWith("#") -> {
                    // Comment or unrecognized playlist tag.
                }
                else -> {
                    val attrs = pendingStreamAttrs
                    if (attrs != null) {
                        pendingStreamAttrs = null
                        val bw = attrs["BANDWIDTH"]?.toLongOrNull() ?: 0L
                        variants.add(
                            HlsVariant(
                                url = resolveUri(baseUri, line),
                                bandwidth = bw,
                                averageBandwidth = attrs["AVERAGE-BANDWIDTH"]?.toLongOrNull(),
                                codecs = attrs["CODECS"],
                                resolution = attrs["RESOLUTION"],
                                frameRate = attrs["FRAME-RATE"]?.toDoubleOrNull()?.takeIf { it.isFinite() && it > 0.0 },
                                audioGroupId = attrs["AUDIO"],
                                videoGroupId = attrs["VIDEO"],
                                subtitlesGroupId = attrs["SUBTITLES"],
                                closedCaptionsGroupId = attrs["CLOSED-CAPTIONS"],
                                isTrickPlay = false,
                            ),
                        )
                    }
                }
            }
        }

        return HlsMultivariantPlaylist(
            baseUri = baseUri,
            variants = variants,
            audios = audios,
            videos = videos,
            subtitles = subtitles,
            closedCaptions = closedCaptions,
            sessionKeys = sessionKeys,
            hasIndependentSegments = hasIndependentSegments,
        )
    }

    private fun parseMediaPlaylist(
        baseUri: String,
        lines: List<String>,
        startIdx: Int,
        variables: MutableMap<String, String>,
    ): HlsMediaPlaylist {
        var targetDurationUs = 0L
        var mediaSequence = 0L
        var discontinuitySequence = 0
        var hasEndTag = false
        var playlistType = HlsPlaylistType.UNKNOWN
        var hasIndependentSegments = false
        var protectionSchemes: String? = null

        var relativeDiscontinuitySeq = 0
        val activeKeysByFormat = LinkedHashMap<String, HlsEncryptionKey>()
        var currentKey: HlsEncryptionKey? = null
        var currentInitSegment: HlsInitSegment? = null

        fun refreshCurrentKeyAndProtection() {
            currentKey = activeKeysByFormat["identity"] ?: activeKeysByFormat.values.firstOrNull()
            val activeDrm = activeKeysByFormat.values.firstOrNull { isDrmProtectedKey(it) }
            protectionSchemes = activeDrm?.let { it.keyFormat ?: it.method }
        }

        var pendingDurationUs: Long? = null
        var pendingTitle = ""
        var pendingByteRange: Pair<Long?, Long>? = null // (explicitOffset, length)
        var pendingGap = false
        var pendingProgramDateTime: String? = null

        var lastSegmentUri: String? = null
        var lastSegmentByteRangeEnd = 0L
        val segments = ArrayList<HlsSegment>()

        for (i in startIdx until lines.size) {
            val rawLine = lines[i]
            if (rawLine.isEmpty()) continue
            val line = substituteVariables(rawLine, variables)
            when {
                line.startsWith(TAG_DEFINE) -> {
                    parseDefine(line.removePrefix(TAG_DEFINE), baseUri, variables)
                }
                line.startsWith(TAG_TARGET_DURATION) -> {
                    val sec = line.removePrefix(TAG_TARGET_DURATION).trim().toLongOrNull()
                        ?: throw HlsManifestParseException("Invalid #EXT-X-TARGETDURATION: $line")
                    targetDurationUs = sec.coerceAtLeast(0L) * 1_000_000L
                }
                line.startsWith(TAG_MEDIA_SEQUENCE) -> {
                    mediaSequence = line.removePrefix(TAG_MEDIA_SEQUENCE).trim().toLongOrNull()
                        ?: throw HlsManifestParseException("Invalid #EXT-X-MEDIA-SEQUENCE: $line")
                }
                line.startsWith(TAG_DISCONTINUITY_SEQUENCE) -> {
                    discontinuitySequence = line.removePrefix(TAG_DISCONTINUITY_SEQUENCE).trim().toIntOrNull()
                        ?: throw HlsManifestParseException("Invalid #EXT-X-DISCONTINUITY-SEQUENCE: $line")
                }
                line.startsWith(TAG_PLAYLIST_TYPE) -> {
                    playlistType = when (line.removePrefix(TAG_PLAYLIST_TYPE).trim().uppercase()) {
                        "VOD" -> HlsPlaylistType.VOD
                        "EVENT" -> HlsPlaylistType.EVENT
                        else -> HlsPlaylistType.UNKNOWN
                    }
                }
                line == TAG_INDEPENDENT_SEGMENTS -> {
                    hasIndependentSegments = true
                }
                line == TAG_ENDLIST -> {
                    hasEndTag = true
                }
                line == TAG_DISCONTINUITY -> {
                    relativeDiscontinuitySeq++
                }
                line == TAG_GAP -> {
                    pendingGap = true
                }
                line.startsWith(TAG_PROGRAM_DATE_TIME) -> {
                    pendingProgramDateTime = line.removePrefix(TAG_PROGRAM_DATE_TIME).trim()
                }
                line.startsWith(TAG_KEY) -> {
                    val attrs = parseAttributes(line.removePrefix(TAG_KEY))
                    val method = attrs["METHOD"]?.trim()?.uppercase().orEmpty()
                    if (method == "NONE") {
                        activeKeysByFormat.clear()
                        refreshCurrentKeyAndProtection()
                    } else {
                        val parsed = parseKeyAttributes(attrs, baseUri)
                        if (parsed != null) {
                            val fmtKey = parsed.keyFormat?.trim()?.lowercase()?.takeIf { it.isNotEmpty() } ?: "identity"
                            activeKeysByFormat[fmtKey] = parsed
                            refreshCurrentKeyAndProtection()
                        }
                    }
                }
                line.startsWith(TAG_MAP) -> {
                    val attrs = parseAttributes(line.removePrefix(TAG_MAP))
                    val rawUri = attrs["URI"]?.takeIf { it.isNotEmpty() }
                        ?: throw HlsManifestParseException("Missing URI in #EXT-X-MAP: $line")
                    val resolvedMapUri = resolveUri(baseUri, rawUri)
                    val byteRange = attrs["BYTERANGE"]?.let { parseByteRangeSpec(it) }
                    currentInitSegment = HlsInitSegment(
                        url = resolvedMapUri,
                        byteRangeOffset = byteRange?.first ?: 0L,
                        byteRangeLength = byteRange?.second ?: -1L,
                        encryptionKey = currentKey,
                    )
                }
                line.startsWith(TAG_BYTERANGE) -> {
                    val spec = parseByteRangeSpec(line.removePrefix(TAG_BYTERANGE).trim())
                        ?: throw HlsManifestParseException("Invalid #EXT-X-BYTERANGE: $line")
                    pendingByteRange = spec
                }
                line.startsWith(TAG_EXTINF) -> {
                    val body = line.removePrefix(TAG_EXTINF)
                    val commaIdx = body.indexOf(',')
                    val durStr = (if (commaIdx >= 0) body.substring(0, commaIdx) else body).trim()
                    val title = if (commaIdx >= 0 && commaIdx + 1 < body.length) {
                        body.substring(commaIdx + 1).trim()
                    } else {
                        ""
                    }
                    val durSec = durStr.toDoubleOrNull()?.takeIf { it.isFinite() }
                        ?: throw HlsManifestParseException("Invalid #EXTINF duration: $line")
                    pendingDurationUs = (durSec * 1_000_000.0).roundToLong().coerceAtLeast(0L)
                    pendingTitle = title
                }
                line.startsWith("#") -> {
                    // Other tags (#EXT-X-VERSION, #EXT-X-PART, #EXT-X-SERVER-CONTROL, etc.) or comments.
                }
                else -> {
                    val durationUs = pendingDurationUs ?: continue
                    val resolvedUrl = resolveUri(baseUri, line)
                    val br = pendingByteRange
                    val byteRangeOffset: Long
                    val byteRangeLength: Long
                    if (br != null) {
                        val explicitOff = br.first
                        byteRangeLength = br.second
                        byteRangeOffset = explicitOff ?: if (lastSegmentUri == resolvedUrl) {
                            lastSegmentByteRangeEnd
                        } else {
                            0L
                        }
                        lastSegmentUri = resolvedUrl
                        lastSegmentByteRangeEnd = byteRangeOffset + byteRangeLength
                    } else {
                        byteRangeOffset = 0L
                        byteRangeLength = -1L
                        lastSegmentUri = resolvedUrl
                        lastSegmentByteRangeEnd = 0L
                    }
                    segments.add(
                        HlsSegment(
                            url = resolvedUrl,
                            durationUs = durationUs,
                            title = pendingTitle,
                            relativeDiscontinuitySequence = relativeDiscontinuitySeq,
                            initializationSegment = currentInitSegment,
                            encryptionKey = currentKey,
                            byteRangeOffset = byteRangeOffset,
                            byteRangeLength = byteRangeLength,
                            hasGapTag = pendingGap,
                            programDateTime = pendingProgramDateTime,
                        ),
                    )
                    pendingDurationUs = null
                    pendingTitle = ""
                    pendingByteRange = null
                    pendingGap = false
                    pendingProgramDateTime = null
                }
            }
        }

        val effectiveTargetUs = if (targetDurationUs > 0L) {
            targetDurationUs
        } else {
            val maxSegUs = segments.maxOfOrNull { it.durationUs } ?: 0L
            if (maxSegUs > 0L) {
                ((maxSegUs + 999_999L) / 1_000_000L) * 1_000_000L
            } else {
                0L
            }
        }

        return HlsMediaPlaylist(
            baseUri = baseUri,
            targetDurationUs = effectiveTargetUs,
            mediaSequence = mediaSequence,
            discontinuitySequence = discontinuitySequence,
            hasEndTag = hasEndTag,
            playlistType = playlistType,
            hasIndependentSegments = hasIndependentSegments,
            protectionSchemes = protectionSchemes,
            segments = segments,
        )
    }

    private fun parseDefine(
        rawAttrs: String,
        baseUri: String,
        variables: MutableMap<String, String>,
    ) {
        val attrs = parseAttributes(rawAttrs)
        val name = attrs["NAME"]?.takeIf { it.isNotEmpty() }
        val value = attrs["VALUE"]
        if (name != null && value != null) {
            variables[name] = value
            return
        }
        val queryParam = attrs["QUERYPARAM"]?.takeIf { it.isNotEmpty() } ?: return
        extractQueryParam(baseUri, queryParam)?.let { variables[queryParam] = it }
    }

    private fun substituteVariables(
        line: String,
        variables: Map<String, String>,
    ): String {
        if (variables.isEmpty() || "{\$" !in line) return line
        return VAR_REF_RE.replace(line) { match ->
            val key = match.groupValues[1]
            variables[key] ?: match.value
        }
    }

    private fun parseKeyAttributes(
        attrs: Map<String, String>,
        baseUri: String,
    ): HlsEncryptionKey? {
        val method = attrs["METHOD"]?.trim()?.uppercase().orEmpty()
        if (method.isEmpty() || method == "NONE") return null
        val uri = attrs["URI"]?.takeIf { it.isNotEmpty() }?.let { resolveUri(baseUri, it) }
        return HlsEncryptionKey(
            method = method,
            uri = uri,
            iv = attrs["IV"],
            keyFormat = attrs["KEYFORMAT"],
            keyFormatVersions = attrs["KEYFORMATVERSIONS"],
        )
    }

    private fun isDrmProtectedKey(key: HlsEncryptionKey): Boolean {
        if (key.method.startsWith("SAMPLE-AES", ignoreCase = true)) return true
        val fmt = key.keyFormat?.trim()?.lowercase()
        return !fmt.isNullOrEmpty() && fmt != "identity"
    }

    private fun parseByteRangeSpec(raw: String): Pair<Long?, Long>? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return null
        val atIdx = trimmed.indexOf('@')
        return if (atIdx < 0) {
            val len = trimmed.toLongOrNull()?.takeIf { it >= 0L } ?: return null
            null to len
        } else {
            val len = trimmed.substring(0, atIdx).trim().toLongOrNull()?.takeIf { it >= 0L } ?: return null
            val off = trimmed.substring(atIdx + 1).trim().toLongOrNull()?.takeIf { it >= 0L } ?: return null
            off to len
        }
    }

    internal fun parseAttributes(raw: String): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        val n = raw.length
        var i = 0
        while (i < n) {
            while (i < n && (raw[i] == ',' || raw[i].isWhitespace())) i++
            if (i >= n) break
            val eqIdx = raw.indexOf('=', i)
            if (eqIdx < 0) break
            val key = raw.substring(i, eqIdx).trim().uppercase()
            i = eqIdx + 1
            while (i < n && raw[i].isWhitespace()) i++
            if (i >= n) break
            val value: String
            if (raw[i] == '"') {
                i++
                val startVal = i
                while (i < n && raw[i] != '"') {
                    i++
                }
                value = raw.substring(startVal, i)
                if (i < n && raw[i] == '"') i++
                while (i < n && raw[i] != ',') i++
            } else {
                val commaIdx = raw.indexOf(',', i)
                val endIdx = if (commaIdx < 0) n else commaIdx
                value = raw.substring(i, endIdx).trim()
                i = endIdx
            }
            if (key.isNotEmpty()) {
                out[key] = value
            }
        }
        return out
    }

    /** RFC 3986 §5.2 relative URI resolution for HLS playlists, maps, keys, and segments. */
    fun resolveUri(baseUri: String, reference: String): String {
        val ref = reference.trim()
        if (ref.isEmpty()) return baseUri
        if (SCHEME_RE.containsMatchIn(ref)) return ref

        val baseParts = splitUri(baseUri) ?: return ref
        if (ref.startsWith("//")) {
            return if (baseParts.scheme.isNotEmpty()) "${baseParts.scheme}:$ref" else ref
        }
        if (ref.startsWith("#")) {
            return buildUri(baseParts.scheme, baseParts.authority, baseParts.path, baseParts.query, ref.substring(1))
        }
        if (ref.startsWith("?")) {
            val fragIdx = ref.indexOf('#')
            val q = if (fragIdx >= 0) ref.substring(1, fragIdx) else ref.substring(1)
            val f = if (fragIdx >= 0) ref.substring(fragIdx + 1) else null
            return buildUri(baseParts.scheme, baseParts.authority, baseParts.path, q, f)
        }

        val refParts = splitUriComponents(ref)
        val mergedPath = if (refParts.path.startsWith("/")) {
            removeDotSegments(refParts.path)
        } else {
            val baseDir = when {
                baseParts.authority != null && baseParts.path.isEmpty() -> "/"
                else -> {
                    val lastSlash = baseParts.path.lastIndexOf('/')
                    if (lastSlash >= 0) baseParts.path.substring(0, lastSlash + 1) else ""
                }
            }
            removeDotSegments(baseDir + refParts.path)
        }

        return buildUri(baseParts.scheme, baseParts.authority, mergedPath, refParts.query, refParts.fragment)
    }

    private data class UriParts(
        val scheme: String,
        val authority: String?,
        val path: String,
        val query: String?,
        val fragment: String?,
    )

    private fun splitUri(uri: String): UriParts? {
        val schemeMatch = SCHEME_RE.find(uri) ?: return null
        val scheme = uri.substring(0, schemeMatch.range.last)
        val rest = uri.substring(schemeMatch.range.last + 1)
        val authority: String?
        val afterAuth: String
        if (rest.startsWith("//")) {
            val afterSlashes = rest.substring(2)
            var authEnd = afterSlashes.length
            for (idx in afterSlashes.indices) {
                val ch = afterSlashes[idx]
                if (ch == '/' || ch == '?' || ch == '#') {
                    authEnd = idx
                    break
                }
            }
            authority = afterSlashes.substring(0, authEnd)
            afterAuth = afterSlashes.substring(authEnd)
        } else {
            authority = null
            afterAuth = rest
        }
        val comp = splitUriComponents(afterAuth)
        return UriParts(scheme, authority, comp.path, comp.query, comp.fragment)
    }

    private fun splitUriComponents(rest: String): UriParts {
        val fragIdx = rest.indexOf('#')
        val fragment = if (fragIdx >= 0) rest.substring(fragIdx + 1) else null
        val beforeFrag = if (fragIdx >= 0) rest.substring(0, fragIdx) else rest
        val queryIdx = beforeFrag.indexOf('?')
        val query = if (queryIdx >= 0) beforeFrag.substring(queryIdx + 1) else null
        val path = if (queryIdx >= 0) beforeFrag.substring(0, queryIdx) else beforeFrag
        return UriParts("", null, path, query, fragment)
    }

    private fun buildUri(
        scheme: String,
        authority: String?,
        path: String,
        query: String?,
        fragment: String?,
    ): String = buildString {
        if (scheme.isNotEmpty()) {
            append(scheme).append(':')
        }
        if (authority != null) {
            append("//").append(authority)
        }
        append(path)
        if (query != null) {
            append('?').append(query)
        }
        if (fragment != null) {
            append('#').append(fragment)
        }
    }

    private fun removeDotSegments(path: String): String {
        val leadingSlash = path.startsWith("/")
        val trailingSlash = path.endsWith("/") || path == "." || path.endsWith("/.") ||
            path == ".." || path.endsWith("/..")
        val out = ArrayList<String>()
        for (seg in path.split('/')) {
            when (seg) {
                "", "." -> Unit
                ".." -> if (out.isNotEmpty()) out.removeAt(out.lastIndex)
                else -> out.add(seg)
            }
        }
        return buildString {
            if (leadingSlash) append('/')
            append(out.joinToString("/"))
            if (trailingSlash && out.isNotEmpty() && !endsWith('/')) append('/')
        }
    }

    private fun extractQueryParam(uri: String, key: String): String? {
        val queryStart = uri.indexOf('?')
        if (queryStart < 0) return null
        val fragIdx = uri.indexOf('#', queryStart)
        val query = if (fragIdx >= 0) uri.substring(queryStart + 1, fragIdx) else uri.substring(queryStart + 1)
        for (pair in query.split('&')) {
            val eq = pair.indexOf('=')
            if (eq > 0 && pair.substring(0, eq) == key) {
                return pair.substring(eq + 1)
            }
        }
        return null
    }
}
