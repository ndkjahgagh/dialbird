package com.dialbird.app.vod

import com.dialbird.app.data.config.SourceSecretProvider
import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.config.TmdbConfig
import com.dialbird.app.data.db.VodMetadataCacheDao
import com.dialbird.app.data.db.VodMetadataCacheEntity
import com.dialbird.app.data.ingest.HttpRawResponse
import com.dialbird.app.data.ingest.HttpRequestSpec
import com.dialbird.app.data.ingest.IptvHttpClient
import com.dialbird.app.data.net.urlEncodeFormUtf8
import kotlinx.coroutines.CancellationException
import kotlin.time.Clock
import kotlinx.serialization.SerializationException
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import okio.IOException

/**
 * Opt-in user-key TMDB metadata enricher.
 * Makes ZERO network calls unless the user has explicitly configured their own TMDB API Read Access
 * Token in [TmdbConfig] (stored securely in CredentialStore).
 */
class VodMetadataEnricher(
    private val cacheDao: VodMetadataCacheDao,
    private val secretProvider: SourceSecretProvider? = null,
    private val httpClient: IptvHttpClient = IptvHttpClient(),
    private val nowEpochSec: () -> Long = { Clock.System.now().epochSeconds },
    private val tmdbConfigProvider: () -> TmdbConfig? = { secretProvider?.getTmdbConfig() },
    internal val rawExecutor: (suspend (HttpRequestSpec) -> HttpRawResponse)? = null,
) {
    /** Called only by the opt-in skip-segment integration. Resolve the series, not an episode. */
    suspend fun resolveImdbId(kind: VodKind, title: String, year: String, explicitTmdbId: Int?): String? {
        val key = buildCacheKey(kind, title, year)
        val cached = cacheDao.getByKey(key)
        // enrichOrGetCached applies the shorter lifetime of a recorded miss.
        val entry = if (explicitTmdbId == null && (cached == null || isNegativeCacheEntry(cached))) {
            enrichOrGetCached(kind, title, year)
        } else {
            cached
        }
        val id = explicitTmdbId ?: entry?.tmdbId ?: return null
        if (entry?.tmdbId == id) entry.imdbId?.takeIf { it.startsWith("tt") }?.let { return it }
        val config = tmdbConfigProvider()?.takeIf { it.isConfigured } ?: return null
        val token = StreamUrlResolver.sanitizeHeaderValue(config.apiReadAccessToken)
        if (token.isBlank() || id <= 0) return null
        val type = if (kind == VodKind.MOVIE) "movie" else "tv"
        return try {
            val response = executeTmdbGet("$TMDB_BASE_URL/$type/$id/external_ids", token)
            if (response.code !in 200..299) return null
            val ids = json.parseToJsonElement(response.bodyText) as? JsonObject ?: return null
            val imdb = (ids["imdb_id"] as? JsonPrimitive)?.contentOrNull
                ?.takeIf { IMDB_ID_RE.matches(it) } ?: return null
            val current = cacheDao.getByKey(key)
            if (current?.tmdbId == id) cacheDao.upsert(current.copy(imdbId = imdb))
            imdb
        } catch (c: CancellationException) {
            throw c
        } catch (_: IOException) {
            null
        } catch (_: SerializationException) {
            null
        } catch (_: IllegalArgumentException) {
            null
        }
    }

    suspend fun enrichOrGetCached(
        kind: VodKind,
        title: String,
        year: String = "",
        ttlSec: Long = DEFAULT_TTL_SEC,
        tmdbConfigOverride: TmdbConfig? = null,
        language: String = "",
    ): VodMetadataCacheEntity? {
        val (cleanTitle, extractedYear) = extractTitleAndYear(title, year)
        if (cleanTitle.isEmpty()) return null
        val cleanYear = extractedYear
        val cleanLang = sanitizeLanguageTag(language)
        val cacheKey = buildCacheKey(kind, cleanTitle, cleanYear, cleanLang)
        val nowSec = nowEpochSec()

        val cachedRaw = cacheDao.getByKey(cacheKey)
        if (cachedRaw != null) {
            val isMiss = isNegativeCacheEntry(cachedRaw)
            val effectiveTtl = if (isMiss) minOf(ttlSec, NEGATIVE_CACHE_TTL_SEC) else ttlSec
            if ((nowSec - cachedRaw.fetchedAtEpochSec) in 0L until effectiveTtl) {
                return if (isMiss) null else cachedRaw
            }
        }
        val cached = cachedRaw?.takeUnless(::isNegativeCacheEntry)

        val config = tmdbConfigOverride ?: tmdbConfigProvider()
        val rawToken = config?.takeIf { it.isConfigured }?.apiReadAccessToken.orEmpty()
        val token = StreamUrlResolver.sanitizeHeaderValue(rawToken)
        if (token.isEmpty()) {
            return cached
        }

        val mediaType = if (kind == VodKind.MOVIE) "movie" else "tv"
        val yearParam = if (cleanYear.isNotEmpty()) {
            if (kind == VodKind.MOVIE) "&year=$cleanYear" else "&first_air_date_year=$cleanYear"
        } else {
            ""
        }
        val langParam = if (cleanLang.isNotEmpty()) "&language=${urlEncodeFormUtf8(cleanLang)}" else ""
        val searchUrl = "$TMDB_BASE_URL/search/$mediaType?query=${urlEncodeFormUtf8(cleanTitle)}&include_adult=false$yearParam$langParam"

        return try {
            val searchResp = executeTmdbGet(searchUrl, token)
            if (searchResp.code == 404) {
                recordNegativeCache(cacheKey, cleanTitle, cleanYear, nowSec)
                return null
            }
            if (searchResp.code !in 200..299) {
                return cached
            }
            var searchObj = runCatching { json.parseToJsonElement(searchResp.bodyText) as? JsonObject }.getOrNull()
            if (searchObj == null) {
                // Non-JSON / truncated proxy error page is transient — never poison the 24h negative cache.
                return cached
            }
            var results = searchObj["results"] as? JsonArray ?: return cached
            var fallbackTransientFailure = false
            // Clean fallback: if year-constrained search yields no results, retry without year constraint once.
            if (results.isNullOrEmpty() && yearParam.isNotEmpty()) {
                val fallbackUrl = "$TMDB_BASE_URL/search/$mediaType?query=${urlEncodeFormUtf8(cleanTitle)}&include_adult=false$langParam"
                val fbResp = runCatching { executeTmdbGet(fallbackUrl, token) }
                    .onFailure { if (it is CancellationException) throw it }
                    .getOrNull()
                when {
                    fbResp == null -> {
                        fallbackTransientFailure = true
                    }
                    fbResp.code == 404 -> {
                        // Authoritative miss on fallback
                    }
                    fbResp.code !in 200..299 -> {
                        fallbackTransientFailure = true
                    }
                    else -> {
                        val fbObj = runCatching { json.parseToJsonElement(fbResp.bodyText) as? JsonObject }.getOrNull()
                        if (fbObj == null) {
                            fallbackTransientFailure = true
                        } else {
                            val fbResults = fbObj["results"] as? JsonArray ?: return cached
                            if (!fbResults.isNullOrEmpty()) {
                                searchObj = fbObj
                                results = fbResults
                            }
                        }
                    }
                }
            }
            val top = results?.firstOrNull() as? JsonObject
            val tmdbId = (top?.get("id") as? JsonPrimitive)?.intOrNull
            if (top == null || tmdbId == null) {
                if (fallbackTransientFailure || results.isNotEmpty()) {
                    return cached
                }
                recordNegativeCache(cacheKey, cleanTitle, cleanYear, nowSec)
                return null
            }

            val creditsUrl = "$TMDB_BASE_URL/$mediaType/$tmdbId/credits${if (cleanLang.isNotEmpty()) "?language=${urlEncodeFormUtf8(cleanLang)}" else ""}"
            val creditsResp = runCatching { executeTmdbGet(creditsUrl, token) }
                .onFailure { if (it is CancellationException) throw it }
                .getOrNull()

            var creditsComplete = false
            val (castList, directorsList) = when {
                creditsResp != null && creditsResp.code in 200..299 -> {
                    val parsedCredits = parseCreditsOrNull(creditsResp.bodyText)
                    if (parsedCredits != null) {
                        creditsComplete = true
                        parsedCredits
                    } else {
                        emptyList<String>() to emptyList()
                    }
                }
                creditsResp != null && creditsResp.code == 404 -> {
                    creditsComplete = true
                    emptyList<String>() to emptyList()
                }
                else -> emptyList<String>() to emptyList()
            }

            val resolvedTitle = (top["title"] as? JsonPrimitive)?.contentOrNull
                ?: (top["name"] as? JsonPrimitive)?.contentOrNull
                ?: cleanTitle
            val dateRaw = (top["release_date"] as? JsonPrimitive)?.contentOrNull
                ?: (top["first_air_date"] as? JsonPrimitive)?.contentOrNull
                ?: cleanYear
            val resolvedYear = extractFourDigitYear(dateRaw).ifBlank { cleanYear }
            val overview = (top["overview"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty().take(2000)
            val posterPath = (top["poster_path"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
            val backdropPath = (top["backdrop_path"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
            val posterUrl = if (posterPath.startsWith("/")) "$TMDB_IMAGE_BASE/w500$posterPath" else ""
            val backdropUrl = if (backdropPath.startsWith("/")) "$TMDB_IMAGE_BASE/w780$backdropPath" else ""
            val voteAvg = (top["vote_average"] as? JsonPrimitive)?.doubleOrNull?.takeIf { it.isFinite() } ?: 0.0
            val genreNames = parseGenreIds(top["genre_ids"] as? JsonArray)

            val effectiveCastJson = if (creditsComplete) {
                json.encodeToString(castList)
            } else if (cached != null && cached.tmdbId == tmdbId) {
                cached.castJson
            } else {
                "[]"
            }
            val effectiveDirectorsJson = if (creditsComplete) {
                json.encodeToString(directorsList)
            } else if (cached != null && cached.tmdbId == tmdbId) {
                cached.directorsJson
            } else {
                "[]"
            }

            val entry = VodMetadataCacheEntity(
                cacheKey = cacheKey,
                tmdbId = tmdbId,
                imdbId = cached?.takeIf { it.tmdbId == tmdbId }?.imdbId,
                title = resolvedTitle,
                year = resolvedYear,
                overview = overview,
                posterUrl = posterUrl,
                backdropUrl = backdropUrl,
                ratingVoteAvg = voteAvg,
                castJson = effectiveCastJson,
                directorsJson = effectiveDirectorsJson,
                genresJson = json.encodeToString(genreNames),
                fetchedAtEpochSec = nowSec,
            )
            // Do not lock transient credits network/5xx failures into the 30-day cache.
            if (creditsComplete) {
                cacheDao.upsert(entry)
            }
            entry
        } catch (c: CancellationException) {
            throw c
        } catch (_: Throwable) {
            cached
        }
    }

    private suspend fun recordNegativeCache(
        cacheKey: String,
        title: String,
        year: String,
        nowSec: Long,
    ) {
        cacheDao.upsert(
            VodMetadataCacheEntity(
                cacheKey = cacheKey,
                tmdbId = null,
                imdbId = NEGATIVE_CACHE_SENTINEL,
                title = title,
                year = year,
                fetchedAtEpochSec = nowSec,
            ),
        )
    }

    private suspend fun executeTmdbGet(url: String, bearerToken: String): HttpRawResponse {
        val cleanToken = StreamUrlResolver.sanitizeHeaderValue(bearerToken)
        val spec = HttpRequestSpec(
            url = url,
            method = "GET",
            headers = mapOf(
                "Authorization" to "Bearer $cleanToken",
                "Accept" to "application/json",
            ),
            userAgent = StreamUrlResolver.DEFAULT_USER_AGENT,
            allowPrivateLan = false,
            connectTimeoutMs = 8_000L,
            readTimeoutMs = 12_000L,
            callTimeoutMs = 15_000L,
            maxResponseBytes = 2L * 1024L * 1024L,
            registerWithSyncRequests = false,
        )
        return rawExecutor?.invoke(spec) ?: httpClient.executeRawAsync(spec)
    }

    companion object {
        const val DEFAULT_TTL_SEC: Long = 30L * 86_400L
        const val NEGATIVE_CACHE_TTL_SEC: Long = 86_400L
        private const val NEGATIVE_CACHE_SENTINEL = "__tmdb_miss__"
        private const val TMDB_BASE_URL = "https://api.themoviedb.org/3"
        private const val TMDB_IMAGE_BASE = "https://image.tmdb.org/t/p"
        private const val MIN_RELEASE_YEAR = 1900
        private const val MAX_RELEASE_YEAR = 2035
        private const val MAX_CLEAN_PASSES = 10

        private fun isNegativeCacheEntry(entry: VodMetadataCacheEntity): Boolean =
            entry.tmdbId == null && entry.imdbId == NEGATIVE_CACHE_SENTINEL

        private val json = Json {
            ignoreUnknownKeys = true
            isLenient = true
        }
        private val BRACKETED_YEAR_RE = Regex("""[\[(]\s*((?:19|20)\d{2})\s*[\])]""")
        private val ISO_DATE_YEAR_RE = Regex("""^((?:19|20)\d{2})-\d{2}-\d{2}\b""")
        private val YEAR_RE = Regex("""\b((?:19|20)\d{2})\b""")
        private val LEADING_PREFIX_RE = Regex(
            """^(?:\[(?:EN|ENG|US|UK|FR|ES|DE|PT|IT|AR|4K|UHD|HD)\]\s*|(?:\|?(?:EN|ENG|US|UK|FR|ES|DE|PT|IT|AR|4K|UHD|FHD|HD)\|?)\s*[:|\-]\s+)""",
        )
        private val BRACKETED_RELEASE_BLOCK_RE = Regex(
            """\s*[\[(][^\]\)]*\b(?:4K|UHD|FHD|HD|SD|2160P|1080P|720P|480P|IMAX|REMUX|BLU-?RAY|BDRIP|WEBRIP|WEB-DL|HDR10\+?|HDR|DV|DOLBY\s*VISION|ATMOS|TRUEHD|DTS(?:-HD)?|AAC|AC3|EAC3|HEVC|H\.?265|H\.?264|X265|X264|10BIT|MULTI|DUAL\s*AUDIO|SUB|DUB|VOSTFR|EXTENDED|UNRATED|DIRECTOR'?S\s*CUT|REMASTERED|PROPER|REPACK)\b[^\]\)]*[\])]\s*""",
            RegexOption.IGNORE_CASE,
        )
        private val TRAILING_RELEASE_TOKENS_RE = Regex(
            """(?:\s+(?:4K|UHD|FHD|HD|SD|2160P|1080P|720P|480P|IMAX|REMUX|BLU-?RAY|BDRIP|WEBRIP|WEB-DL|HDR10\+?|HDR|DV|DOLBY\s*VISION|ATMOS|TRUEHD|DTS(?:-HD)?|AAC|AC3|EAC3|HEVC|H\.?265|H\.?264|X265|X264|10BIT|MULTI|DUAL\s*AUDIO|SUBBED|DUBBED|VOSTFR|EXTENDED|UNRATED|REMASTERED|PROPER|REPACK))+$""",
            RegexOption.IGNORE_CASE,
        )
        private val SCENE_DOT_DETECTOR_RE = Regex(
            """\.(?:19\d{2}|20\d{2}|2160p|1080p|720p|4K|UHD|IMAX|REMUX|BluRay|WEB-DL|WEBRip|HEVC|x265|x264|Atmos)\b""",
            RegexOption.IGNORE_CASE,
        )
        private val TRAILING_BARE_RELEASE_YEAR_RE = Regex("""\s+((?:19|20)\d{2})\s*$""")
        private val LANG_TAG_RE = Regex("""^[a-z]{2}(?:-[A-Z]{2})?$""")
        private val IMDB_ID_RE = Regex("""tt\d{5,12}""")
        private val MULTI_SPACE_RE = Regex("""\s+""")

        private val TMDB_GENRE_NAMES: Map<Int, String> = mapOf(
            28 to "Action", 12 to "Adventure", 16 to "Animation", 35 to "Comedy",
            80 to "Crime", 99 to "Documentary", 18 to "Drama", 10751 to "Family",
            14 to "Fantasy", 36 to "History", 27 to "Horror", 10402 to "Music",
            9648 to "Mystery", 10749 to "Romance", 878 to "Sci-Fi", 10770 to "TV Movie",
            53 to "Thriller", 10752 to "War", 37 to "Western",
            10759 to "Action & Adventure", 10762 to "Kids", 10763 to "News",
            10764 to "Reality", 10765 to "Sci-Fi & Fantasy", 10766 to "Soap",
            10767 to "Talk", 10768 to "War & Politics",
        )

        private data class ParsedTitleParts(
            val cleanTitle: String,
            val extractedReleaseYear: String,
        )

        private fun parseTitleParts(rawTitle: String): ParsedTitleParts {
            var s = rawTitle.trim()
            if (s.isEmpty()) return ParsedTitleParts("", "")
            val isSceneDot = ' ' !in s && SCENE_DOT_DETECTOR_RE.containsMatchIn(s)
            if (isSceneDot) {
                s = s.replace('.', ' ')
            }
            var hadBracketedYear = false
            var extractedYear = ""
            var hadReleaseTags = isSceneDot
            // Run to a fixpoint so cleanSearchTitle is strictly idempotent even with chained prefixes/tags.
            var cleanPasses = 0
            while (cleanPasses++ < MAX_CLEAN_PASSES) {
                val before = s
                s = LEADING_PREFIX_RE.replace(s, "")
                val afterBracketTags = BRACKETED_RELEASE_BLOCK_RE.replace(s, " ")
                if (afterBracketTags != s) hadReleaseTags = true
                s = afterBracketTags
                val afterTrailingTags = TRAILING_RELEASE_TOKENS_RE.replace(s, "")
                if (afterTrailingTags != s) hadReleaseTags = true
                s = afterTrailingTags
                s = BRACKETED_YEAR_RE.replace(s) { mr ->
                    // Strip bracketed year if there is meaningful title text outside it
                    val rest = s.removeRange(mr.range).trim()
                    if (rest.isNotEmpty()) {
                        hadBracketedYear = true
                        extractedYear = mr.groupValues[1]
                        " "
                    } else {
                        mr.value
                    }
                }
                s = MULTI_SPACE_RE.replace(s, " ").trim().trimEnd('-', '|', ':', '·')
                if (s == before) break
            }
            // Strip trailing bare release year only when scene/release tags were present, no bracketed
            // year was already stripped, and the year is a plausible release year (so bare-year titles
            // like "1917" and futuristic titles like "Blade Runner 2049" never lose their title year).
            if (!hadBracketedYear && hadReleaseTags) {
                TRAILING_BARE_RELEASE_YEAR_RE.find(s)?.let { m ->
                    val candidateYear = m.groupValues[1]
                    val yearNum = candidateYear.toIntOrNull()
                    val prefix = s.substring(0, m.range.first).trim()
                    if (prefix.isNotEmpty() &&
                        !prefix.all(Char::isDigit) &&
                        yearNum != null &&
                        yearNum in MIN_RELEASE_YEAR..MAX_RELEASE_YEAR
                    ) {
                        s = prefix
                        extractedYear = candidateYear
                    }
                }
            }
            // Re-run trailing punctuation & leading prefix cleanup once more in case bare-year strip exposed one.
            var finalizePasses = 0
            while (finalizePasses++ < MAX_CLEAN_PASSES) {
                val before = s
                s = LEADING_PREFIX_RE.replace(s, "")
                s = MULTI_SPACE_RE.replace(s, " ").trim().trimEnd('-', '|', ':', '·')
                if (s == before) break
            }
            val finalTitle = s.ifBlank { rawTitle.trim() }
            return ParsedTitleParts(cleanTitle = finalTitle, extractedReleaseYear = extractedYear)
        }

        fun cleanSearchTitle(rawTitle: String): String = parseTitleParts(rawTitle).cleanTitle

        fun extractFourDigitYear(raw: String): String {
            val trimmed = raw.trim()
            if (trimmed.isEmpty()) return ""
            ISO_DATE_YEAR_RE.find(trimmed)?.let { return it.groupValues[1] }
            BRACKETED_YEAR_RE.findAll(trimmed).lastOrNull()?.let { return it.groupValues[1] }
            val bareMatches = YEAR_RE.findAll(trimmed).toList()
            if (bareMatches.isEmpty()) return ""
            return bareMatches.last().groupValues[1]
        }

        fun extractTitleAndYear(rawTitle: String, explicitYear: String = ""): Pair<String, String> {
            val parsed = parseTitleParts(rawTitle)
            val cleanYear = extractFourDigitYear(explicitYear).ifBlank { parsed.extractedReleaseYear }
            return parsed.cleanTitle to cleanYear
        }

        fun buildCacheKey(kind: VodKind, title: String, year: String = "", language: String = ""): String {
            val (clean, normYear) = extractTitleAndYear(title, year)
            val normTitle = clean.lowercase()
            val normLang = sanitizeLanguageTag(language).lowercase()
            return if (normLang.isEmpty()) {
                "${kind.name.lowercase()}:$normTitle:$normYear"
            } else {
                "${kind.name.lowercase()}:$normTitle:$normYear:$normLang"
            }
        }

        private fun sanitizeLanguageTag(raw: String): String {
            val trimmed = raw.trim()
            return if (LANG_TAG_RE.matches(trimmed)) trimmed else ""
        }

        private fun parseCreditsOrNull(rawJson: String): Pair<List<String>, List<String>>? {
            val obj = runCatching { json.parseToJsonElement(rawJson) as? JsonObject }.getOrNull()
                ?: return null
            if (obj["cast"] !is JsonArray || obj["crew"] !is JsonArray) return null
        val cast = (obj["cast"] as? JsonArray)
                ?.mapNotNull { el ->
                    val c = el as? JsonObject ?: return@mapNotNull null
                    val name = (c["name"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
                    val order = (c["order"] as? JsonPrimitive)?.intOrNull ?: Int.MAX_VALUE
                    if (name.isEmpty()) null else order to name
                }
                ?.sortedBy { it.first }
                ?.map { it.second }
                ?.distinct()
                ?.take(12)
                .orEmpty()

            val crewArray = obj["crew"] as? JsonArray
            val directors = crewArray
                ?.mapNotNull { el ->
                    val c = el as? JsonObject ?: return@mapNotNull null
                    val job = (c["job"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
                    val name = (c["name"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
                    if (name.isNotEmpty() && job.equals("Director", ignoreCase = true)) name else null
                }
                ?.distinct()
                ?.take(6)
                .orEmpty()
            return cast to directors
        }

        private fun parseGenreIds(array: JsonArray?): List<String> =
            array?.mapNotNull { (it as? JsonPrimitive)?.intOrNull?.let(TMDB_GENRE_NAMES::get) }
                ?.distinct()
                .orEmpty()

        fun castNames(entry: VodMetadataCacheEntity): List<String> = decodeStringList(entry.castJson)

        fun directorNames(entry: VodMetadataCacheEntity): List<String> = decodeStringList(entry.directorsJson)

        fun genreNames(entry: VodMetadataCacheEntity): List<String> = decodeStringList(entry.genresJson)

        fun matchesPerson(entry: VodMetadataCacheEntity, query: String): Boolean {
            val q = query.trim()
            if (q.isEmpty()) return false
            return castNames(entry).any { it.contains(q, ignoreCase = true) } ||
                directorNames(entry).any { it.contains(q, ignoreCase = true) }
        }

        fun matchesPerson(castCsv: String, directorCsv: String, query: String): Boolean {
            val q = query.trim()
            if (q.isEmpty()) return false
            val people = (castCsv.split(',') + directorCsv.split(',')).map { it.trim() }.filter { it.isNotEmpty() }
            return people.any { it.contains(q, ignoreCase = true) }
        }

        private fun decodeStringList(rawJson: String): List<String> =
            runCatching { json.decodeFromString<List<String>>(rawJson) }.getOrDefault(emptyList())
    }
}
