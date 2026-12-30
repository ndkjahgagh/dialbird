package com.dialbird.app.localmedia

import com.dialbird.app.data.db.LocalMediaAssetEntity
import com.dialbird.app.data.db.LocalMediaTrackEntity

/** Parsed language, role, and accessibility metadata from an external subtitle filename. */
data class ParsedSubtitleMetadata(
    val baseStem: String,
    val language: String = "",
    val role: String = "",
    val label: String = "",
    val isForced: Boolean = false,
    val isSdh: Boolean = false,
    val extension: String = "",
    val parseStatus: String = "OK",
)

/** Result of matching one external subtitle asset to a local video asset in the same directory. */
data class LocalSubtitleMatch(
    val videoAssetId: String,
    val subtitleAsset: LocalMediaAssetEntity,
    val metadata: ParsedSubtitleMetadata,
    val isAmbiguous: Boolean = false,
)

/**
 * IINA-inspired bounded single-directory external subtitle matcher (G01).
 *
 * Guarantees:
 * - Strictly matches within the exact same parent directory (never scans unrelated sibling folders).
 * - Never matches across different episodes by loose basename prefix.
 * - Preserves ambiguity explicitly (`isAmbiguous = true`) rather than silently guessing.
 */
object LocalSubtitleMatcher {
    val SUPPORTED_VIDEO_EXTENSIONS: Set<String> = setOf(
        "mkv", "mp4", "m4v", "mov", "avi", "ts", "m2ts",
        "webm", "wmv", "mpg", "mpeg", "flv", "ogv",
    )

    val SUPPORTED_SUBTITLE_EXTENSIONS: Set<String> = setOf(
        "srt", "vtt", "ass", "ssa", "sub", "ttml",
    )

    private val LANGUAGE_ALIASES: Map<String, String> = mapOf(
        "en" to "en", "eng" to "en", "english" to "en",
        "fr" to "fr", "fre" to "fr", "fra" to "fr", "french" to "fr",
        "es" to "es", "spa" to "es", "spanish" to "es", "esp" to "es",
        "de" to "de", "ger" to "de", "deu" to "de", "german" to "de",
        "pt" to "pt", "por" to "pt", "portuguese" to "pt",
        "pt-br" to "pt-BR", "pt_br" to "pt-BR", "ptbr" to "pt-BR", "pob" to "pt-BR", "pb" to "pt-BR",
        "ja" to "ja", "jpn" to "ja", "jp" to "ja", "japanese" to "ja",
        "ko" to "ko", "kor" to "ko", "kr" to "ko", "korean" to "ko",
        "zh" to "zh", "chi" to "zh", "zho" to "zh", "chs" to "zh", "cht" to "zh", "cmn" to "zh", "chinese" to "zh",
        "zh-hans" to "zh", "zh-hant" to "zh", "zh-cn" to "zh", "zh-tw" to "zh",
        "ar" to "ar", "ara" to "ar", "arabic" to "ar",
        "hi" to "hi", "hin" to "hi", "hindi" to "hi",
        "it" to "it", "ita" to "it", "italian" to "it",
        "ru" to "ru", "rus" to "ru", "russian" to "ru",
        "nl" to "nl", "dut" to "nl", "nld" to "nl", "dutch" to "nl",
        "pl" to "pl", "pol" to "pl", "polish" to "pl",
        "sv" to "sv", "swe" to "sv", "swedish" to "sv",
        "tr" to "tr", "tur" to "tr", "turkish" to "tr",
        "uk" to "uk", "ukr" to "uk", "ukrainian" to "uk",
        "el" to "el", "gre" to "el", "ell" to "el", "greek" to "el",
    )

    private val FORCED_TOKENS: Set<String> = setOf("forced", "force")
    private val SDH_TOKENS: Set<String> = setOf("sdh", "hi", "cc", "ho", "hoh")
    private val COMMENTARY_TOKENS: Set<String> = setOf("commentary", "comm")
    private val DESCRIPTIVE_TOKENS: Set<String> = setOf("ad", "descriptive", "desc", "audiodescription")
    private val IGNORABLE_SUB_TAG_TOKENS: Set<String> = setOf("default", "normal", "full")

    private val RELEASE_METADATA_TOKENS: Set<String> = setOf(
        "2160p", "1080p", "720p", "576p", "480p", "4k", "uhd",
        "hdr", "hdr10", "hdr10plus", "dv", "dovi", "sdr",
        "bluray", "blu-ray", "bdrip", "brrip", "remux",
        "webrip", "web-dl", "webdl", "web", "hdtv", "dvdrip",
        "x264", "x265", "h264", "h265", "hevc", "av1", "avc", "vp9",
        "10bit", "8bit", "aac", "ac3", "eac3", "ddp", "ddp5", "dts", "dtshd", "truehd", "atmos", "flac",
    )

    private val EPISODE_SXXEYY_RE = Regex("""(?:^|[^a-z0-9])s(\d{1,2})[._ -]?e(\d{1,3})(?:[^a-z0-9]|$)""", RegexOption.IGNORE_CASE)
    private val EPISODE_X_RE = Regex("""(?:^|[^a-z0-9])(\d{1,2})x(\d{2,3})(?:[^a-z0-9]|$)""", RegexOption.IGNORE_CASE)
    private val EPISODE_WORD_RE = Regex("""(?:^|[^a-z0-9])(?:ep|episode)[._ -]?(\d{1,3})(?:[^a-z0-9]|$)""", RegexOption.IGNORE_CASE)

    fun isVideoFileName(fileName: String): Boolean {
        val ext = LocalMediaPathUtils.extensionOf(fileName)
        return ext.isNotEmpty() && ext in SUPPORTED_VIDEO_EXTENSIONS
    }

    fun isSubtitleFileName(fileName: String): Boolean {
        val ext = LocalMediaPathUtils.extensionOf(fileName)
        return ext.isNotEmpty() && ext in SUPPORTED_SUBTITLE_EXTENSIONS
    }

    fun classifyMediaKind(fileName: String): LocalMediaKind? = when {
        isVideoFileName(fileName) -> LocalMediaKind.VIDEO
        isSubtitleFileName(fileName) -> LocalMediaKind.SUBTITLE
        else -> null
    }

    fun normalizeLanguageTag(raw: String): String? {
        val cleaned = raw.trim().lowercase()
        if (cleaned.isEmpty()) return null
        return LANGUAGE_ALIASES[cleaned]
    }

    /** Extracts a canonical episode identifier (e.g. `"s01e02"` or `"ep02"`) when present in [stem]. */
    fun extractEpisodeSignature(stem: String): String? {
        EPISODE_SXXEYY_RE.find(stem)?.let { m ->
            val s = m.groupValues[1].toIntOrNull() ?: return@let
            val e = m.groupValues[2].toIntOrNull() ?: return@let
            return "s${s.toString().padStart(2, '0')}e${e.toString().padStart(2, '0')}"
        }
        EPISODE_X_RE.find(stem)?.let { m ->
            val s = m.groupValues[1].toIntOrNull() ?: return@let
            val e = m.groupValues[2].toIntOrNull() ?: return@let
            return "s${s.toString().padStart(2, '0')}e${e.toString().padStart(2, '0')}"
        }
        EPISODE_WORD_RE.find(stem)?.let { m ->
            val e = m.groupValues[1].toIntOrNull() ?: return@let
            return "ep${e.toString().padStart(2, '0')}"
        }
        return null
    }

    /** Parses trailing subtitle metadata (language, forced, SDH, commentary/descriptive role) from [fileName]. */
    fun parseSubtitleFileName(fileName: String): ParsedSubtitleMetadata {
        val ext = LocalMediaPathUtils.extensionOf(fileName)
        val rawStem = LocalMediaPathUtils.stemOf(fileName)
        if (rawStem.isEmpty()) {
            return ParsedSubtitleMetadata(
                baseStem = "",
                label = fileName,
                extension = ext,
                parseStatus = if (ext in SUPPORTED_SUBTITLE_EXTENSIONS) "OK" else "UNSUPPORTED",
            )
        }
        val tokens = tokenizePreservingSpans(rawStem)
        var language = ""
        var role = ""
        var isForced = false
        var isSdh = false
        var consumeIdx = tokens.lastIndex

        while (consumeIdx >= 0) {
            val cur = tokens[consumeIdx]
            val lower = cur.value.lowercase()
            // Check two-token regional tag such as ".pt.br" before checking single tokens.
            if (consumeIdx > 0 && lower == "br" && tokens[consumeIdx - 1].value.equals("pt", ignoreCase = true)) {
                if (language.isEmpty()) language = "pt-BR"
                consumeIdx -= 2
                continue
            }
            if (consumeIdx > 0 && (lower == "hans" || lower == "hant" || lower == "cn" || lower == "tw") &&
                tokens[consumeIdx - 1].value.equals("zh", ignoreCase = true)
            ) {
                if (language.isEmpty()) language = "zh"
                consumeIdx -= 2
                continue
            }
            when {
                lower in FORCED_TOKENS -> {
                    isForced = true
                    consumeIdx--
                }
                lower in SDH_TOKENS -> {
                    isSdh = true
                    consumeIdx--
                }
                lower in COMMENTARY_TOKENS -> {
                    if (role.isEmpty()) role = "commentary"
                    consumeIdx--
                }
                lower in DESCRIPTIVE_TOKENS -> {
                    if (role.isEmpty()) role = "descriptive"
                    consumeIdx--
                }
                lower in IGNORABLE_SUB_TAG_TOKENS -> {
                    consumeIdx--
                }
                LANGUAGE_ALIASES.containsKey(lower) -> {
                    if (language.isEmpty()) language = LANGUAGE_ALIASES.getValue(lower)
                    consumeIdx--
                }
                else -> break
            }
        }

        val baseStem = if (consumeIdx < 0) {
            ""
        } else {
            rawStem.substring(0, tokens[consumeIdx].endExclusive).trimEnd('.', '_', '-', ' ', '(', '[')
        }
        return ParsedSubtitleMetadata(
            baseStem = baseStem,
            language = language,
            role = role,
            label = buildTrackLabel(language = language, role = role, isForced = isForced, isSdh = isSdh, fallback = fileName),
            isForced = isForced,
            isSdh = isSdh,
            extension = ext,
            parseStatus = if (ext in SUPPORTED_SUBTITLE_EXTENSIONS) "OK" else "UNSUPPORTED",
        )
    }

    /**
     * Matches external subtitles strictly within each parent directory.
     * Inputs spanning multiple directories are partitioned by parent directory first so sibling folders never interact.
     */
    fun matchAssetsByDirectory(
        videoAssets: List<LocalMediaAssetEntity>,
        subtitleAssets: List<LocalMediaAssetEntity>,
    ): List<LocalSubtitleMatch> {
        if (videoAssets.isEmpty() || subtitleAssets.isEmpty()) return emptyList()
        val videosByDir = videoAssets.groupBy { LocalMediaPathUtils.parentDirectoryOf(it.relativePath) }
        val subsByDir = subtitleAssets.groupBy { LocalMediaPathUtils.parentDirectoryOf(it.relativePath) }
        val out = ArrayList<LocalSubtitleMatch>()
        for ((dir, dirVideos) in videosByDir) {
            val dirSubs = subsByDir[dir].orEmpty()
            if (dirSubs.isEmpty()) continue
            out.addAll(matchSingleDirectory(dirVideos, dirSubs))
        }
        return out
    }

    /** Matches subtitles to videos that MUST all live in the exact same parent directory. */
    fun matchSingleDirectory(
        videosInDir: List<LocalMediaAssetEntity>,
        subtitlesInDir: List<LocalMediaAssetEntity>,
    ): List<LocalSubtitleMatch> {
        if (videosInDir.isEmpty() || subtitlesInDir.isEmpty()) return emptyList()
        val dirSet = videosInDir.mapTo(HashSet()) { LocalMediaPathUtils.parentDirectoryOf(it.relativePath) }
        if (dirSet.size > 1) {
            return matchAssetsByDirectory(videosInDir, subtitlesInDir)
        }
        val expectedDir = dirSet.first()
        val sameDirSubtitles = subtitlesInDir.filter { LocalMediaPathUtils.parentDirectoryOf(it.relativePath) == expectedDir }
        if (sameDirSubtitles.isEmpty()) return emptyList()

        val videoInfos = videosInDir.map { asset ->
            val stem = LocalMediaPathUtils.stemOf(asset.fileName)
            VideoCandidate(
                asset = asset,
                rawStem = stem,
                normStem = LocalMediaPathUtils.normalizeMatchKey(stem),
                coreStem = stripTrailingReleaseTokens(stem),
                episodeSig = extractEpisodeSignature(stem),
            )
        }
        val dirHasAnyEpisode = videoInfos.any { it.episodeSig != null }
        val results = ArrayList<LocalSubtitleMatch>()

        for (sub in sameDirSubtitles) {
            if (!isSubtitleFileName(sub.fileName)) continue
            val rawSubStem = LocalMediaPathUtils.stemOf(sub.fileName)
            val parsed = parseSubtitleFileName(sub.fileName)
            val subNormBase = LocalMediaPathUtils.normalizeMatchKey(parsed.baseStem)
            val subCoreBase = stripTrailingReleaseTokens(parsed.baseStem)
            val subEpisodeSig = extractEpisodeSignature(rawSubStem)

            // Tier 1a: Strict exact stem match (Movie.mkv <-> Movie.srt, Movie.en.srt, Movie.fr.forced.srt, IT.mkv <-> IT.srt).
            val strictExactMatches = ArrayList<Pair<VideoCandidate, ParsedSubtitleMetadata>>()
            for (v in videoInfos) {
                if (subEpisodeSig != null && v.episodeSig != null && subEpisodeSig != v.episodeSig) {
                    continue
                }
                if (subEpisodeSig != null && v.episodeSig == null) {
                    continue
                }
                val strictMeta = matchStrictExactStem(v, rawSubStem, sub.fileName, parsed)
                if (strictMeta != null) {
                    strictExactMatches.add(v to strictMeta)
                }
            }

            if (strictExactMatches.isNotEmpty()) {
                val ambiguous = strictExactMatches.size > 1
                for ((v, meta) in strictExactMatches) {
                    results.add(
                        LocalSubtitleMatch(
                            videoAssetId = v.asset.assetId,
                            subtitleAsset = sub,
                            metadata = meta,
                            isAmbiguous = ambiguous,
                        ),
                    )
                }
                continue
            }

            // Tier 1b: Video-anchored stem + release metadata + subtitle tags
            // (e.g., Movie.mkv <-> Movie.2024.1080p.eng.sdh.vtt).
            val anchoredReleaseMatches = ArrayList<Pair<VideoCandidate, ParsedSubtitleMetadata>>()
            for (v in videoInfos) {
                if (subEpisodeSig != null && v.episodeSig != null && subEpisodeSig != v.episodeSig) {
                    continue
                }
                if (subEpisodeSig != null && v.episodeSig == null) {
                    continue
                }
                val anchoredMeta = matchAnchoredReleaseSuffix(v, rawSubStem, sub.fileName)
                if (anchoredMeta != null) {
                    anchoredReleaseMatches.add(v to anchoredMeta)
                }
            }

            if (anchoredReleaseMatches.isNotEmpty()) {
                val ambiguous = anchoredReleaseMatches.size > 1
                for ((v, meta) in anchoredReleaseMatches) {
                    results.add(
                        LocalSubtitleMatch(
                            videoAssetId = v.asset.assetId,
                            subtitleAsset = sub,
                            metadata = meta,
                            isAmbiguous = ambiguous,
                        ),
                    )
                }
                continue
            }

            // Tier 2: Single video in directory.
            if (videoInfos.size == 1) {
                val only = videoInfos.single()
                if (subEpisodeSig != null && only.episodeSig != null && subEpisodeSig != only.episodeSig) {
                    // Never match a different episode's subtitle even when only one episode is present.
                    continue
                }
                val isLanguageOrPrefixMatch = parsed.baseStem.isEmpty() ||
                    (subCoreBase.isNotEmpty() && subCoreBase == only.coreStem) ||
                    (subNormBase.isNotEmpty() && isWordPrefix(only.normStem, subNormBase)) ||
                    (only.normStem.isNotEmpty() && isWordPrefix(subNormBase, only.normStem))
                results.add(
                    LocalSubtitleMatch(
                        videoAssetId = only.asset.assetId,
                        subtitleAsset = sub,
                        metadata = parsed,
                        isAmbiguous = !isLanguageOrPrefixMatch,
                    ),
                )
                continue
            }

            // Tier 3: Multiple videos in directory.
            // NEVER match across episodes by loose basename prefix (e.g., Show S01E01.mkv + Show S01E02.mkv with Show.en.srt).
            if (dirHasAnyEpisode || subEpisodeSig != null) {
                if (subEpisodeSig != null) {
                    val sameEpisodeVideos = videoInfos.filter {
                        it.episodeSig == subEpisodeSig &&
                            (subCoreBase.isEmpty() || isWordPrefix(it.coreStem, subCoreBase) || isWordPrefix(subCoreBase, it.coreStem))
                    }
                    if (sameEpisodeVideos.isNotEmpty()) {
                        val ambiguous = sameEpisodeVideos.size > 1
                        for (v in sameEpisodeVideos) {
                            results.add(
                                LocalSubtitleMatch(
                                    videoAssetId = v.asset.assetId,
                                    subtitleAsset = sub,
                                    metadata = parsed,
                                    isAmbiguous = ambiguous,
                                ),
                            )
                        }
                    }
                }
                continue
            }

            // Non-episodic directory: first check unique release-stripped core stem match
            // (e.g. Movie A.2024.1080p.mkv + Movie B.2024.1080p.mkv with Movie A.en.srt).
            if (subCoreBase.isNotEmpty()) {
                val coreMatches = videoInfos.filter { it.coreStem == subCoreBase }
                if (coreMatches.size == 1) {
                    results.add(
                        LocalSubtitleMatch(
                            videoAssetId = coreMatches.single().asset.assetId,
                            subtitleAsset = sub,
                            metadata = parsed,
                            isAmbiguous = false,
                        ),
                    )
                    continue
                }
            }

            // Multiple videos sharing a similar stem (e.g., Movie Theatrical.mkv + Movie Extended.mkv
            // with Movie.en.srt): attach explicitly as AMBIGUOUS rather than silently guessing one.
            if (subNormBase.isNotEmpty()) {
                val similarStemVideos = videoInfos.filter { v ->
                    isWordPrefix(v.normStem, subNormBase) ||
                        (subCoreBase.isNotEmpty() && v.coreStem == subCoreBase)
                }
                if (similarStemVideos.size > 1) {
                    for (v in similarStemVideos) {
                        results.add(
                            LocalSubtitleMatch(
                                videoAssetId = v.asset.assetId,
                                subtitleAsset = sub,
                                metadata = parsed,
                                isAmbiguous = true,
                            ),
                        )
                    }
                }
            }
        }

        return results
    }

    /** Converts a [LocalSubtitleMatch] into a persisted [LocalMediaTrackEntity] bound to [editionId]. */
    fun toTrackEntity(
        editionId: String,
        match: LocalSubtitleMatch,
    ): LocalMediaTrackEntity = LocalMediaTrackEntity(
        trackId = "lmt:$editionId:${match.subtitleAsset.assetId}",
        editionId = editionId,
        sourceAssetId = match.subtitleAsset.assetId,
        kind = LocalMediaTrackEntity.KIND_SUBTITLE,
        language = match.metadata.language,
        role = match.metadata.role,
        label = match.metadata.label,
        isForced = match.metadata.isForced,
        isSdh = match.metadata.isSdh,
        isExternal = true,
        parseStatus = match.metadata.parseStatus,
        isAmbiguous = match.isAmbiguous,
    )

    private fun matchStrictExactStem(
        video: VideoCandidate,
        rawSubStem: String,
        subFileName: String,
        parsed: ParsedSubtitleMetadata,
    ): ParsedSubtitleMetadata? {
        val ext = LocalMediaPathUtils.extensionOf(subFileName)
        // Exact raw stem match (also protects short titles such as "IT.mkv" <-> "IT.srt").
        if (rawSubStem.equals(video.rawStem, ignoreCase = true)) {
            return ParsedSubtitleMetadata(
                baseStem = video.rawStem,
                label = subFileName,
                extension = ext,
                parseStatus = "OK",
            )
        }
        // Parsed base stem equals video stem (exact or separator-normalized).
        if (parsed.baseStem.equals(video.rawStem, ignoreCase = true) ||
            (parsed.baseStem.isNotEmpty() && LocalMediaPathUtils.normalizeMatchKey(parsed.baseStem) == video.normStem)
        ) {
            return parsed
        }
        return null
    }

    private fun matchAnchoredReleaseSuffix(
        video: VideoCandidate,
        rawSubStem: String,
        subFileName: String,
    ): ParsedSubtitleMetadata? {
        val ext = LocalMediaPathUtils.extensionOf(subFileName)
        // Video-anchored prefix: subtitle stem begins with video stem + separator, and every remaining
        // token is either a recognized subtitle tag or release metadata (e.g. Movie.mkv <-> Movie.2024.1080p.eng.sdh.vtt).
        if (rawSubStem.length > video.rawStem.length &&
            rawSubStem.startsWith(video.rawStem, ignoreCase = true) &&
            isSeparatorChar(rawSubStem[video.rawStem.length])
        ) {
            val suffix = rawSubStem.substring(video.rawStem.length)
            return parseAnchoredSuffix(
                videoStem = video.rawStem,
                suffix = suffix,
                subFileName = subFileName,
                ext = ext,
            )
        }
        return null
    }

    private fun parseAnchoredSuffix(
        videoStem: String,
        suffix: String,
        subFileName: String,
        ext: String,
    ): ParsedSubtitleMetadata? {
        val tokens = tokenizePreservingSpans(suffix)
        if (tokens.isEmpty()) {
            return ParsedSubtitleMetadata(baseStem = videoStem, label = subFileName, extension = ext, parseStatus = "OK")
        }
        var language = ""
        var role = ""
        var isForced = false
        var isSdh = false
        var idx = 0
        while (idx < tokens.size) {
            val lower = tokens[idx].value.lowercase()
            if (idx + 1 < tokens.size && lower == "pt" && tokens[idx + 1].value.equals("br", ignoreCase = true)) {
                if (language.isEmpty()) language = "pt-BR"
                idx += 2
                continue
            }
            if (idx + 1 < tokens.size && lower == "zh" &&
                tokens[idx + 1].value.lowercase() in setOf("hans", "hant", "cn", "tw")
            ) {
                if (language.isEmpty()) language = "zh"
                idx += 2
                continue
            }
            when {
                lower in FORCED_TOKENS -> isForced = true
                lower in SDH_TOKENS -> isSdh = true
                lower in COMMENTARY_TOKENS -> if (role.isEmpty()) role = "commentary"
                lower in DESCRIPTIVE_TOKENS -> if (role.isEmpty()) role = "descriptive"
                lower in IGNORABLE_SUB_TAG_TOKENS -> Unit
                LANGUAGE_ALIASES.containsKey(lower) -> if (language.isEmpty()) language = LANGUAGE_ALIASES.getValue(lower)
                isReleaseMetadataToken(lower) -> Unit
                else -> return null
            }
            idx++
        }
        return ParsedSubtitleMetadata(
            baseStem = videoStem,
            language = language,
            role = role,
            label = buildTrackLabel(language = language, role = role, isForced = isForced, isSdh = isSdh, fallback = subFileName),
            isForced = isForced,
            isSdh = isSdh,
            extension = ext,
            parseStatus = "OK",
        )
    }

    private fun isReleaseMetadataToken(lower: String): Boolean {
        if (lower in RELEASE_METADATA_TOKENS) return true
        if (lower.length == 4 && lower.all { it.isDigit() }) {
            val yr = lower.toIntOrNull() ?: return false
            return yr in 1900..2099
        }
        return false
    }

    private fun stripTrailingReleaseTokens(stem: String): String {
        val norm = LocalMediaPathUtils.normalizeMatchKey(stem)
        if (norm.isEmpty()) return ""
        val words = norm.split(' ').toMutableList()
        while (words.size > 1 && isReleaseMetadataToken(words.last())) {
            words.removeAt(words.lastIndex)
        }
        return words.joinToString(" ")
    }

    private fun isWordPrefix(fullNorm: String, prefixNorm: String): Boolean {
        if (prefixNorm.isEmpty() || fullNorm.length < prefixNorm.length) return false
        if (fullNorm == prefixNorm) return true
        return fullNorm.startsWith(prefixNorm) && fullNorm[prefixNorm.length] == ' '
    }

    private fun isSeparatorChar(c: Char): Boolean =
        c == '.' || c == '-' || c == '_' || c == ' ' || c == '[' || c == '('

    private fun buildTrackLabel(
        language: String,
        role: String,
        isForced: Boolean,
        isSdh: Boolean,
        fallback: String,
    ): String {
        val base = language.ifBlank { "" }.uppercase()
        val badges = ArrayList<String>(3)
        if (isForced) badges.add("Forced")
        if (isSdh) badges.add("SDH")
        if (role == "commentary") badges.add("Commentary")
        if (role == "descriptive") badges.add("Descriptive")
        return when {
            base.isNotEmpty() && badges.isNotEmpty() -> "$base (${badges.joinToString(", ")})"
            base.isNotEmpty() -> base
            badges.isNotEmpty() -> badges.joinToString(", ")
            else -> fallback
        }
    }

    private data class TokenSpan(val value: String, val start: Int, val endExclusive: Int)

    private fun tokenizePreservingSpans(text: String): List<TokenSpan> {
        val out = ArrayList<TokenSpan>()
        var i = 0
        val n = text.length
        while (i < n) {
            if (!isTokenChar(text, i)) {
                i++
                continue
            }
            val start = i
            while (i < n && isTokenChar(text, i)) i++
            out.add(TokenSpan(text.substring(start, i), start, i))
        }
        return out
    }

    /** Preserves BCP-47 hyphenated tags like `pt-BR` or `zh-Hans` as single tokens while splitting on standalone hyphens. */
    private fun isTokenChar(text: String, idx: Int): Boolean {
        val c = text[idx]
        if (c.isLetterOrDigit()) return true
        if (c == '-' && idx > 0 && idx + 1 < text.length && text[idx - 1].isLetter() && text[idx + 1].isLetter()) {
            val prev2 = if (idx >= 2 && text[idx - 2].isLetter() && (idx == 2 || !text[idx - 3].isLetterOrDigit())) {
                text.substring(idx - 2, idx).lowercase()
            } else {
                ""
            }
            if (prev2 == "pt" || prev2 == "zh") return true
        }
        return false
    }

    private data class VideoCandidate(
        val asset: LocalMediaAssetEntity,
        val rawStem: String,
        val normStem: String,
        val coreStem: String,
        val episodeSig: String?,
    )
}
