package com.dialbird.app.vod

import com.dialbird.app.data.BoundedLruCache
import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.ingest.HttpRawResponse
import com.dialbird.app.data.ingest.HttpRequestSpec
import com.dialbird.app.data.ingest.IptvHttpClient
import com.dialbird.app.data.net.urlEncodeFormUtf8
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.CancellationException
import kotlin.time.Clock
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.longOrNull

enum class IntroDbSegmentType {
    INTRO,
    OUTRO,
    RECAP,
    PREVIEW,
}

@Serializable
data class IntroDbSegment(
    val type: IntroDbSegmentType,
    val startMs: Long,
    val endMs: Long,
    val confidence: Double = 1.0,
    val source: String = "introdb",
) {
    init {
        require(confidence.isFinite()) { "IntroDbSegment confidence must be finite" }
    }
}

/**
 * Opt-in community intro/outro/recap timestamp lookup client by IMDb ID.
 * Disabled by default (`enabledProvider = { false }`): performs ZERO network calls when disabled
 * or offline, enforces strict short timeouts, and fails open with `emptyList()`.
 */
class IntroDbClient(
    private val httpClient: IptvHttpClient = IptvHttpClient(),
    private val enabledProvider: () -> Boolean = { false },
    private val isOnlineProvider: () -> Boolean = { true },
    private val baseUrl: String = DEFAULT_BASE_URL,
    internal val rawExecutor: (suspend (HttpRequestSpec) -> HttpRawResponse)? = null,
    private val nowMs: () -> Long = { Clock.System.now().toEpochMilliseconds() },
) {
    private data class CachedSegments(
        val segments: List<IntroDbSegment>,
        val cachedAtMs: Long,
    )

    private val cacheLock = SynchronizedObject()
    private val cache = BoundedLruCache<String, CachedSegments>(64, 256)

    /**
     * Fetches skip segments from IntroDB for a validated IMDb ID (`tt...`).
     * [tmdbId] is retained for caller compatibility; IntroDB's `/segments` API requires an IMDb ID,
     * so requests without a valid [imdbId] return `emptyList()` without hitting the network.
     */
    @Suppress("UNUSED_PARAMETER")
    suspend fun fetchSegments(
        imdbId: String? = null,
        tmdbId: Int? = null,
        season: Int? = null,
        episode: Int? = null,
        enabledOverride: Boolean? = null,
    ): List<IntroDbSegment> {
        val enabled = enabledOverride ?: enabledProvider()
        if (!enabled || !isOnlineProvider()) return emptyList()

        val cleanBase = baseUrl.trim().trimEnd('/')
        if (!StreamUrlResolver.isPublicNonLanHttpUrl(cleanBase)) return emptyList()

        val cleanImdb = imdbId?.trim()?.takeIf { IMDB_ID_RE.matches(it) } ?: return emptyList()

        val cleanSeason = season?.takeIf { it > 0 }
        val cleanEpisode = episode?.takeIf { it > 0 }
        val cacheKey = "$cleanImdb|${cleanSeason ?: 0}|${cleanEpisode ?: 0}"
        val now = nowMs()
        synchronized(cacheLock) {
            val cached = cache[cacheKey]
            if (cached != null) {
                val ttl = if (cached.segments.isEmpty()) EMPTY_CACHE_TTL_MS else POSITIVE_CACHE_TTL_MS
                if ((now - cached.cachedAtMs) in 0L until ttl) {
                    cached.segments
                } else {
                    cache.remove(cacheKey)
                    null
                }
            } else {
                null
            }
        }?.let { return it }

        val queryParts = ArrayList<String>(4)
        queryParts.add("imdb_id=${urlEncodeFormUtf8(cleanImdb)}")
        if (season == null && episode == null) queryParts.add("is_movie=true")
        else if (cleanSeason == null || cleanEpisode == null) return emptyList()
        if (cleanSeason != null) queryParts.add("season=$cleanSeason")
        if (cleanEpisode != null) queryParts.add("episode=$cleanEpisode")
        val url = "$cleanBase/segments?${queryParts.joinToString("&")}"

        return try {
            val spec = HttpRequestSpec(
                url = url,
                method = "GET",
                headers = mapOf("Accept" to "application/json"),
                userAgent = StreamUrlResolver.DEFAULT_USER_AGENT,
                allowPrivateLan = false,
                connectTimeoutMs = CONNECT_TIMEOUT_MS,
                readTimeoutMs = READ_TIMEOUT_MS,
                callTimeoutMs = CALL_TIMEOUT_MS,
                maxResponseBytes = MAX_RESPONSE_BYTES,
                registerWithSyncRequests = false,
            )
            val resp = rawExecutor?.invoke(spec) ?: httpClient.executeRawAsync(spec)
            if (resp.code !in 200..299) {
                return emptyList()
            }
            val parsed = parseSegmentsResponseOrNull(resp.bodyText) ?: return emptyList()
            synchronized(cacheLock) {
                cache[cacheKey] = CachedSegments(segments = parsed, cachedAtMs = nowMs())
            }
            parsed
        } catch (c: CancellationException) {
            throw c
        } catch (_: Throwable) {
            emptyList()
        }
    }

    fun clearCache() {
        synchronized(cacheLock) {
            cache.clear()
        }
    }

    companion object {
        const val DEFAULT_BASE_URL = "https://api.introdb.app"
        const val EMPTY_CACHE_TTL_MS: Long = 5L * 60L * 1000L
        const val POSITIVE_CACHE_TTL_MS: Long = 6L * 60L * 60L * 1000L
        private const val CONNECT_TIMEOUT_MS = 2_500L
        private const val READ_TIMEOUT_MS = 3_500L
        private const val CALL_TIMEOUT_MS = 4_500L
        private const val MAX_RESPONSE_BYTES = 256L * 1024L
        private val IMDB_ID_RE = Regex("""^tt\d{5,12}$""")

        private val json = Json {
            ignoreUnknownKeys = true
            isLenient = true
        }

        private fun parseSegmentsResponseOrNull(rawJson: String): List<IntroDbSegment>? {
            val trimmed = rawJson.trim()
            if (trimmed.isEmpty()) return null
            val root = runCatching { json.parseToJsonElement(trimmed) }.getOrNull() ?: return null
            val out = ArrayList<IntroDbSegment>(4)
            when (root) {
                is JsonArray -> {
                    for (el in root) {
                        val obj = el as? JsonObject ?: continue
                        parseSegmentObject(obj, null)?.let(out::add)
                    }
                }
                is JsonObject -> {
                    val arrayField = (root["segments"] as? JsonArray) ?: (root["items"] as? JsonArray)
                    if (arrayField != null) {
                        for (el in arrayField) {
                            val obj = el as? JsonObject ?: continue
                            parseSegmentObject(obj, null)?.let(out::add)
                        }
                    }
                    for ((key, defaultType) in KEYED_SEGMENT_TYPES) {
                        val sub = root[key] as? JsonObject ?: continue
                        parseSegmentObject(sub, defaultType)?.let(out::add)
                    }
                }
                else -> return null
            }
            return out
                .filter { it.startMs >= 0L && it.endMs > it.startMs }
                .distinctBy { Triple(it.type, it.startMs, it.endMs) }
                .sortedBy { it.startMs }
        }

        fun parseSegmentsResponse(rawJson: String): List<IntroDbSegment> =
            parseSegmentsResponseOrNull(rawJson).orEmpty()

        private val KEYED_SEGMENT_TYPES = listOf(
            "intro" to IntroDbSegmentType.INTRO,
            "outro" to IntroDbSegmentType.OUTRO,
            "recap" to IntroDbSegmentType.RECAP,
            "preview" to IntroDbSegmentType.PREVIEW,
        )

        private fun parseSegmentObject(
            obj: JsonObject,
            fallbackType: IntroDbSegmentType?,
        ): IntroDbSegment? {
            val rawType = (obj["type"] as? JsonPrimitive)?.contentOrNull?.trim()?.lowercase()
            val segType = when (rawType) {
                "intro", "opening", "op" -> IntroDbSegmentType.INTRO
                "outro", "ending", "ed", "credits" -> IntroDbSegmentType.OUTRO
                "recap" -> IntroDbSegmentType.RECAP
                "preview" -> IntroDbSegmentType.PREVIEW
                else -> fallbackType
            } ?: return null

            val startMs = extractTimestampMs(obj, isStart = true) ?: return null
            val endMs = extractTimestampMs(obj, isStart = false) ?: return null
            if (startMs < 0L || endMs <= startMs) return null
            val rawConf = (obj["confidence"] as? JsonPrimitive)?.doubleOrNull
            // Reject NaN/Infinite confidence values so they never poison downstream JSON serialization.
            if (rawConf != null && !rawConf.isFinite()) return null
            val conf = rawConf?.coerceIn(0.0, 1.0) ?: 1.0
            return IntroDbSegment(
                type = segType,
                startMs = startMs,
                endMs = endMs,
                confidence = conf,
            )
        }

        private fun extractTimestampMs(obj: JsonObject, isStart: Boolean): Long? {
            val msKeys = if (isStart) listOf("start_ms", "startMs") else listOf("end_ms", "endMs")
            for (k in msKeys) {
                (obj[k] as? JsonPrimitive)?.longOrNull?.let { return it }
            }
            val secKeys = if (isStart) listOf("start_sec", "startSec", "start") else listOf("end_sec", "endSec", "end")
            for (k in secKeys) {
                val prim = obj[k] as? JsonPrimitive ?: continue
                val secDouble = prim.doubleOrNull ?: continue
                if (secDouble.isFinite() && secDouble >= 0.0) {
                    return kotlin.math.round(secDouble * 1000.0).toLong()
                }
            }
            return null
        }
    }
}
