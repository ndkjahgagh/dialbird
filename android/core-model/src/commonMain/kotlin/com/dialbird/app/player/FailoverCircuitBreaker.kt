package com.dialbird.app.player

import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toInstant
import kotlin.random.Random

enum class PlaybackEventDisposition {
    RELOAD_SAME_URL_ZERO_PENALTY,
    RETRY_ALTERNATE_FORMAT_ZERO_PENALTY,
    FALLBACK_SINGLE_VIEW,
    FAILOVER_NEXT_FEED_WITH_BACKOFF,
    CIRCUIT_OPEN_HOLD_CURRENT,
    GIVE_UP_CHANNEL_UNAVAILABLE,
}

/**
 * Thread-safe, self-contained IPTV failover circuit breaker:
 * - Zero-penalty retries for clean live TS EOF rolls, BehindLiveWindowException,
 *   one automatic TS<->HLS format flip on UnrecognizedInputFormatException, and Dolby FFmpeg audio fallback.
 * - Caps cross-channel feed hops at <= 3 per 60s with exponential backoff (500ms, 1500ms, 3500ms).
 * - Triggers clean fallback to single-view if hardware MediaCodec instances exhaust during Multi-View.
 *
 * @param maxRapidEofsIn10s maximum rapid live EOF count permitted within [rapidEofWindowMs]
 *   (default 30 s; parameter name retained for source compatibility).
 * @param random injectable jitter source for HTTP 429 backoff (defaults to [Random.Default]).
 */
class FailoverCircuitBreaker(
    private val maxHopsPerWindow: Int = 3,
    private val windowMs: Long = 60_000L,
    private val maxConsecutiveFailuresPerUrl: Int = 5,
    private val maxRapidEofsIn10s: Int = 10,
    private val maxCodecExhaustedAttempts: Int = 2,
    private val rapidEofWindowMs: Long = 30_000L,
    private val maxBehindLiveWindowReloadsPerWindow: Int = 4,
    private val random: Random = Random.Default,
) {
    private val lock = SynchronizedObject()
    private val failureWindowMs: Long = 600_000L
    private val hopTimestampsMs = ArrayDeque<Long>()
    private val endedTimestampsByUrl = LinkedHashMap<String, ArrayDeque<Long>>()
    private val behindLiveTimestampsByUrl = LinkedHashMap<String, ArrayDeque<Long>>()
    private val consecutiveFailuresByChannel = LinkedHashMap<String, ArrayDeque<Long>>()
    private val consecutiveCodecExhaustedByChannel = LinkedHashMap<String, ArrayDeque<Long>>()

    private fun getOrPutBoundedLocked(
        map: LinkedHashMap<String, ArrayDeque<Long>>,
        key: String,
    ): ArrayDeque<Long> {
        val existing = map.remove(key)
        val deque = existing ?: ArrayDeque()
        map[key] = deque
        while (map.size > MAX_TRACKED_URLS) {
            val eldestKey = map.keys.firstOrNull() ?: break
            map.remove(eldestKey)
        }
        return deque
    }

    private fun pruneTimestampDequeMapLocked(map: LinkedHashMap<String, ArrayDeque<Long>>, cutoffMs: Long) {
        val it = map.entries.iterator()
        while (it.hasNext()) {
            val deque = it.next().value
            while (deque.isNotEmpty() && deque.first() < cutoffMs) {
                deque.removeFirst()
            }
            if (deque.isEmpty()) it.remove()
        }
    }

    private fun recordWindowedAttemptLocked(
        map: LinkedHashMap<String, ArrayDeque<Long>>,
        key: String,
        nowMs: Long,
    ): Int {
        val deque = getOrPutBoundedLocked(map, key)
        val cutoff = nowMs - failureWindowMs
        while (deque.isNotEmpty() && deque.first() < cutoff) {
            deque.removeFirst()
        }
        deque.addLast(nowMs)
        return deque.size
    }

    private fun isVolatileQueryKey(key: String): Boolean =
        key in VOLATILE_QUERY_KEYS ||
            key.endsWith("_token") ||
            key.endsWith("-token") ||
            key.endsWith("_sig") ||
            key.endsWith("_signature") ||
            key.endsWith("_expires") ||
            key.endsWith("_nonce") ||
            key.endsWith("_session")

    private fun canonicalKey(streamUrl: String): String {
        val withoutFragment = streamUrl.substringBefore('#')
        val base = withoutFragment.substringBefore('?')
        val query = withoutFragment.substringAfter('?', "").trim()
        if (query.isEmpty()) return base
        val retained = query.split('&')
            .mapNotNull { part ->
                val trimmed = part.trim()
                if (trimmed.isEmpty()) return@mapNotNull null
                val eq = trimmed.indexOf('=')
                if (eq < 0) {
                    val k = trimmed.lowercase()
                    if (isVolatileQueryKey(k)) null else k
                } else if (eq == 0) {
                    null
                } else {
                    val k = trimmed.substring(0, eq).trim().lowercase()
                    val v = trimmed.substring(eq + 1).trim()
                    if (k.isEmpty() || v.isEmpty() || isVolatileQueryKey(k)) null else "$k=$v"
                }
            }
            .sorted()
        return if (retained.isEmpty()) base else "$base?${retained.joinToString("&")}"
    }

    fun resetChannelFailures(streamUrl: String? = null) {
        synchronized(lock) {
            if (streamUrl == null) {
                hopTimestampsMs.clear()
                consecutiveFailuresByChannel.clear()
                consecutiveCodecExhaustedByChannel.clear()
                endedTimestampsByUrl.clear()
                behindLiveTimestampsByUrl.clear()
            } else {
                val key = canonicalKey(streamUrl)
                consecutiveFailuresByChannel.remove(key)
                consecutiveCodecExhaustedByChannel.remove(key)
                endedTimestampsByUrl.remove(key)
                endedTimestampsByUrl.remove(streamUrl)
                behindLiveTimestampsByUrl.remove(key)
                behindLiveTimestampsByUrl.remove(streamUrl)
            }
        }
    }

    fun classifyPlaybackEndingOrError(
        streamUrl: String,
        isLiveStream: Boolean = true,
        isStreamEnded: Boolean = false,
        httpStatusCode: Int? = null,
        isBehindLiveWindow: Boolean = false,
        isUnrecognizedFormat: Boolean = false,
        formatFlipAlreadyAttempted: Boolean = false,
        isMultiViewTile: Boolean = false,
        isCodecResourceExhausted: Boolean = false,
        codecRetryAlreadyAttempted: Boolean = false,
        nowMs: Long,
        isAudioCodecFallbackCandidate: Boolean = false,
        audioFallbackAlreadyAttempted: Boolean = false,
        retryAfterMs: Long? = null,
        accountRefusalRetry: Boolean = false,
    ): Pair<PlaybackEventDisposition, Long> = synchronized(lock) {
        val chanKey = canonicalKey(streamUrl)
        val pruneHorizon = nowMs - maxOf(windowMs, rapidEofWindowMs, failureWindowMs)
        pruneTimestampDequeMapLocked(endedTimestampsByUrl, pruneHorizon)
        pruneTimestampDequeMapLocked(behindLiveTimestampsByUrl, pruneHorizon)
        pruneTimestampDequeMapLocked(consecutiveFailuresByChannel, pruneHorizon)
        pruneTimestampDequeMapLocked(consecutiveCodecExhaustedByChannel, pruneHorizon)

        if (isStreamEnded) {
            if (!isLiveStream) {
                return@synchronized PlaybackEventDisposition.GIVE_UP_CHANNEL_UNAVAILABLE to 0L
            }
            val deque = getOrPutBoundedLocked(endedTimestampsByUrl, chanKey)
            while (deque.isNotEmpty() && (nowMs - deque.first()) > rapidEofWindowMs) {
                deque.removeFirst()
            }
            deque.addLast(nowMs)
            if (deque.size >= maxRapidEofsIn10s || (isMultiViewTile && deque.size >= 2)) {
                return@synchronized PlaybackEventDisposition.GIVE_UP_CHANNEL_UNAVAILABLE to 0L
            }
            val delay = if (deque.size > 4) 1_000L else 0L
            return@synchronized PlaybackEventDisposition.RELOAD_SAME_URL_ZERO_PENALTY to delay
        }

        if (isBehindLiveWindow) {
            val deque = getOrPutBoundedLocked(behindLiveTimestampsByUrl, chanKey)
            while (deque.isNotEmpty() && (nowMs - deque.first()) > windowMs) {
                deque.removeFirst()
            }
            if (deque.size < maxBehindLiveWindowReloadsPerWindow) {
                deque.addLast(nowMs)
                val backoffMs = when (deque.size) {
                    1 -> 300L
                    2 -> 600L
                    3 -> 1_000L
                    else -> 1_500L
                }
                return@synchronized PlaybackEventDisposition.RELOAD_SAME_URL_ZERO_PENALTY to backoffMs
            }
        }

        if (isUnrecognizedFormat && !formatFlipAlreadyAttempted) {
            return@synchronized PlaybackEventDisposition.RETRY_ALTERNATE_FORMAT_ZERO_PENALTY to 100L
        }

        if (httpStatusCode == 429) {
            val attempt = recordWindowedAttemptLocked(consecutiveFailuresByChannel, chanKey, nowMs)
            if (attempt >= maxConsecutiveFailuresPerUrl || (retryAfterMs ?: 0) > 300_000L) {
                return@synchronized PlaybackEventDisposition.GIVE_UP_CHANNEL_UNAVAILABLE to 0L
            }
            val backoff = (5_000L shl (attempt - 1).coerceAtMost(5)) + random.nextLong(0, 1_001)
            return@synchronized PlaybackEventDisposition.CIRCUIT_OPEN_HOLD_CURRENT to maxOf(backoff, retryAfterMs ?: 0)
        }

        if (isAudioCodecFallbackCandidate && !audioFallbackAlreadyAttempted) {
            return@synchronized PlaybackEventDisposition.RELOAD_SAME_URL_ZERO_PENALTY to 150L
        }

        if (isCodecResourceExhausted) {
            if (isMultiViewTile) {
                return@synchronized PlaybackEventDisposition.FALLBACK_SINGLE_VIEW to 0L
            }
            val codecAttempts = recordWindowedAttemptLocked(consecutiveCodecExhaustedByChannel, chanKey, nowMs)
            if (codecRetryAlreadyAttempted || codecAttempts > maxCodecExhaustedAttempts) {
                return@synchronized PlaybackEventDisposition.GIVE_UP_CHANNEL_UNAVAILABLE to 0L
            }
            return@synchronized PlaybackEventDisposition.RELOAD_SAME_URL_ZERO_PENALTY to (250L * codecAttempts)
        }

        val failCount = recordWindowedAttemptLocked(consecutiveFailuresByChannel, chanKey, nowMs)
        if (failCount >= maxConsecutiveFailuresPerUrl) {
            return@synchronized PlaybackEventDisposition.GIVE_UP_CHANNEL_UNAVAILABLE to 0L
        }

        // The provider may still be releasing the previous connection.
        if (accountRefusalRetry) return@synchronized PlaybackEventDisposition.RELOAD_SAME_URL_ZERO_PENALTY to 5_000L

        if (isMultiViewTile) {
            return@synchronized PlaybackEventDisposition.GIVE_UP_CHANNEL_UNAVAILABLE to 0L
        }

        pruneOldHopsLocked(nowMs)
        if (hopTimestampsMs.size >= maxHopsPerWindow) {
            val holdMs = minOf(30_000L, 5_000L * (1L shl (failCount - 1).coerceIn(0, 3)))
            return@synchronized PlaybackEventDisposition.CIRCUIT_OPEN_HOLD_CURRENT to holdMs
        }
        val hopIndex = hopTimestampsMs.size
        hopTimestampsMs.addLast(nowMs)
        val backoffMs = when (hopIndex) {
            0 -> 500L
            1 -> 1_500L
            else -> 3_500L
        }
        PlaybackEventDisposition.FAILOVER_NEXT_FEED_WITH_BACKOFF to backoffMs
    }

    private fun pruneOldHopsLocked(nowMs: Long) {
        while (hopTimestampsMs.isNotEmpty() && (nowMs - hopTimestampsMs.first()) > windowMs) {
            hopTimestampsMs.removeFirst()
        }
    }

    companion object {
        private const val MAX_TRACKED_URLS = 256

        private val MONTHS = mapOf(
            "jan" to 1, "feb" to 2, "mar" to 3, "apr" to 4, "may" to 5, "jun" to 6,
            "jul" to 7, "aug" to 8, "sep" to 9, "oct" to 10, "nov" to 11, "dec" to 12,
        )

        private val RFC1123_RE = Regex(
            """^(?:[A-Za-z]{3},\s+)?(\d{1,2})\s+([A-Za-z]{3})\s+(\d{4})\s+(\d{2}):(\d{2}):(\d{2})\s+(GMT|UTC|UT|[-+](?:[01]\d|2[0-3])[0-5]\d)$""",
            RegexOption.IGNORE_CASE,
        )

        private fun parseRfc1123EpochMs(raw: String): Long? {
            val m = RFC1123_RE.matchEntire(raw) ?: return null
            val day = m.groupValues[1].toIntOrNull() ?: return null
            val month = MONTHS[m.groupValues[2].lowercase()] ?: return null
            val year = m.groupValues[3].toIntOrNull() ?: return null
            val hour = m.groupValues[4].toIntOrNull() ?: return null
            val minute = m.groupValues[5].toIntOrNull() ?: return null
            val second = m.groupValues[6].toIntOrNull() ?: return null
            val tzRaw = m.groupValues[7]
            val tzOffsetSec = when {
                tzRaw.equals("GMT", ignoreCase = true) ||
                    tzRaw.equals("UTC", ignoreCase = true) ||
                    tzRaw.equals("UT", ignoreCase = true) -> 0
                tzRaw.length == 5 && (tzRaw[0] == '+' || tzRaw[0] == '-') -> {
                    val sign = if (tzRaw[0] == '-') -1 else 1
                    val hh = tzRaw.substring(1, 3).toIntOrNull() ?: return null
                    val mm = tzRaw.substring(3, 5).toIntOrNull() ?: return null
                    if (hh !in 0..23 || mm !in 0..59) return null
                    sign * (hh * 3600 + mm * 60)
                }
                else -> return null
            }
            return runCatching {
                val instant = LocalDateTime(year, month, day, hour, minute, second).toInstant(TimeZone.UTC)
                (instant.epochSeconds - tzOffsetSec) * 1000L
            }.getOrNull()
        }

        fun parseRetryAfterMs(value: String?, nowEpochMs: Long): Long? {
            val raw = value?.trim()?.takeIf { it.isNotEmpty() } ?: return null
            if (raw.all { it in '0'..'9' }) {
                val seconds = raw.toLongOrNull() ?: return Long.MAX_VALUE
                return seconds.coerceAtMost(Long.MAX_VALUE / 1000) * 1000
            }
            val targetMs = parseRfc1123EpochMs(raw) ?: return null
            return (targetMs - nowEpochMs).coerceAtLeast(0L)
        }

        private val VOLATILE_QUERY_KEYS = setOf(
            "token", "tok", "auth", "sig", "signature", "hmac", "hash",
            "expires", "exp", "e", "t", "ts", "time", "timestamp", "nonce",
            "session", "sid", "session_id", "playsessionid", "livestreamid", "jwt", "access_token", "api_key",
            "apikey", "key", "k", "wmsauthsign", "md5", "st", "hdnts", "hdnea",
            "policy", "key-pair-id", "x-amz-signature", "x-amz-credential",
            "x-amz-date", "x-amz-expires", "x-amz-security-token",
            "x-plex-token", "x-plex-session-identifier",
            "cache", "cb", "_", "rand", "rnd", "r",
        )
    }
}
