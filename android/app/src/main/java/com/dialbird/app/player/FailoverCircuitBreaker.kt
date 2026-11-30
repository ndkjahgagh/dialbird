package com.dialbird.app.player

import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.ArrayDeque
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
 * Self-contained IPTV failover circuit breaker:
 * - Zero-penalty retries for clean live TS EOF rolls, BehindLiveWindowException,
 *   one automatic TS<->HLS format flip on UnrecognizedInputFormatException, and Dolby FFmpeg audio fallback.
 * - Caps cross-channel feed hops at <= 3 per 60s with exponential backoff (500ms, 1500ms, 3500ms).
 * - Triggers clean fallback to single-view if hardware MediaCodec instances exhaust during Multi-View.
 */
class FailoverCircuitBreaker(
    private val maxHopsPerWindow: Int = 3,
    private val windowMs: Long = 60_000L,
    private val maxConsecutiveFailuresPerUrl: Int = 5,
    private val maxRapidEofsIn10s: Int = 10,
    private val maxCodecExhaustedAttempts: Int = 2,
    private val rapidEofWindowMs: Long = 30_000L,
    private val maxBehindLiveWindowReloadsPerWindow: Int = 4,
) {
    private fun <V> boundedMap(): LinkedHashMap<String, V> =
        object : LinkedHashMap<String, V>(32, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, V>?): Boolean =
                size > MAX_TRACKED_URLS
        }

    private val failureWindowMs: Long = 600_000L
    private val hopTimestampsMs = ArrayDeque<Long>()
    private val endedTimestampsByUrl = boundedMap<ArrayDeque<Long>>()
    private val behindLiveTimestampsByUrl = boundedMap<ArrayDeque<Long>>()
    private val consecutiveFailuresByChannel = boundedMap<ArrayDeque<Long>>()
    private val consecutiveCodecExhaustedByChannel = boundedMap<ArrayDeque<Long>>()

    private fun pruneTimestampDequeMap(map: LinkedHashMap<String, ArrayDeque<Long>>, cutoffMs: Long) {
        val it = map.entries.iterator()
        while (it.hasNext()) {
            val deque = it.next().value
            while (deque.isNotEmpty() && deque.peekFirst()!! < cutoffMs) {
                deque.removeFirst()
            }
            if (deque.isEmpty()) it.remove()
        }
    }

    private fun recordWindowedAttempt(map: LinkedHashMap<String, ArrayDeque<Long>>, key: String, nowMs: Long): Int {
        val deque = map.getOrPut(key) { ArrayDeque() }
        val cutoff = nowMs - failureWindowMs
        while (deque.isNotEmpty() && deque.peekFirst()!! < cutoff) {
            deque.removeFirst()
        }
        deque.addLast(nowMs)
        return deque.size
    }

    private fun canonicalKey(streamUrl: String): String {
        val base = streamUrl.substringBefore('?')
        val query = streamUrl.substringAfter('?', "").trim()
        if (query.isEmpty()) return base
        val identifying = query.split('&')
            .mapNotNull { part ->
                val eq = part.indexOf('=')
                if (eq <= 0) {
                    null
                } else {
                    val k = part.substring(0, eq).trim().lowercase()
                    val v = part.substring(eq + 1).trim()
                    if (k in IDENTIFYING_QUERY_KEYS && v.isNotEmpty()) "$k=$v" else null
                }
            }
            .sorted()
        return if (identifying.isEmpty()) base else "$base?${identifying.joinToString("&")}"
    }

    fun resetChannelFailures(streamUrl: String? = null) {
        if (streamUrl == null) {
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
    ): Pair<PlaybackEventDisposition, Long> {
        val chanKey = canonicalKey(streamUrl)
        val pruneHorizon = nowMs - maxOf(windowMs, rapidEofWindowMs, failureWindowMs)
        pruneTimestampDequeMap(endedTimestampsByUrl, pruneHorizon)
        pruneTimestampDequeMap(behindLiveTimestampsByUrl, pruneHorizon)
        pruneTimestampDequeMap(consecutiveFailuresByChannel, pruneHorizon)
        pruneTimestampDequeMap(consecutiveCodecExhaustedByChannel, pruneHorizon)

        if (isStreamEnded) {
            if (!isLiveStream) {
                return PlaybackEventDisposition.GIVE_UP_CHANNEL_UNAVAILABLE to 0L
            }
            val deque = endedTimestampsByUrl.getOrPut(chanKey) { ArrayDeque() }
            while (deque.isNotEmpty() && (nowMs - deque.peekFirst()!!) > rapidEofWindowMs) {
                deque.removeFirst()
            }
            deque.addLast(nowMs)
            if (deque.size >= maxRapidEofsIn10s) {
                return PlaybackEventDisposition.GIVE_UP_CHANNEL_UNAVAILABLE to 0L
            }
            val delay = if (deque.size > 4) 1_000L else 0L
            return PlaybackEventDisposition.RELOAD_SAME_URL_ZERO_PENALTY to delay
        }

        if (isBehindLiveWindow) {
            val deque = behindLiveTimestampsByUrl.getOrPut(chanKey) { ArrayDeque() }
            while (deque.isNotEmpty() && (nowMs - deque.peekFirst()!!) > windowMs) {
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
                return PlaybackEventDisposition.RELOAD_SAME_URL_ZERO_PENALTY to backoffMs
            }
        }

        if (isUnrecognizedFormat && !formatFlipAlreadyAttempted) {
            return PlaybackEventDisposition.RETRY_ALTERNATE_FORMAT_ZERO_PENALTY to 100L
        }

        if (httpStatusCode == 429) {
            val attempt = recordWindowedAttempt(consecutiveFailuresByChannel, chanKey, nowMs)
            if (attempt >= maxConsecutiveFailuresPerUrl || (retryAfterMs ?: 0) > 300_000L) {
                return PlaybackEventDisposition.GIVE_UP_CHANNEL_UNAVAILABLE to 0L
            }
            val backoff = (5_000L shl (attempt - 1).coerceAtMost(5)) + Random.nextLong(0, 1_001)
            return PlaybackEventDisposition.CIRCUIT_OPEN_HOLD_CURRENT to maxOf(backoff, retryAfterMs ?: 0)
        }

        if (isAudioCodecFallbackCandidate && !audioFallbackAlreadyAttempted) {
            return PlaybackEventDisposition.RELOAD_SAME_URL_ZERO_PENALTY to 150L
        }

        if (isCodecResourceExhausted) {
            if (isMultiViewTile) {
                return PlaybackEventDisposition.FALLBACK_SINGLE_VIEW to 0L
            }
            val codecAttempts = recordWindowedAttempt(consecutiveCodecExhaustedByChannel, chanKey, nowMs)
            if (codecAttempts > maxCodecExhaustedAttempts ||
                (codecRetryAlreadyAttempted && maxCodecExhaustedAttempts <= 1)
            ) {
                return PlaybackEventDisposition.GIVE_UP_CHANNEL_UNAVAILABLE to 0L
            }
            return PlaybackEventDisposition.RELOAD_SAME_URL_ZERO_PENALTY to (250L * codecAttempts)
        }

        val failCount = recordWindowedAttempt(consecutiveFailuresByChannel, chanKey, nowMs)
        if (failCount >= maxConsecutiveFailuresPerUrl) {
            return PlaybackEventDisposition.GIVE_UP_CHANNEL_UNAVAILABLE to 0L
        }

        if (isMultiViewTile) {
            return PlaybackEventDisposition.GIVE_UP_CHANNEL_UNAVAILABLE to 0L
        }

        pruneOldHops(nowMs)
        if (hopTimestampsMs.size >= maxHopsPerWindow) {
            val holdMs = minOf(30_000L, 5_000L * (1L shl (failCount - 1).coerceIn(0, 3)))
            return PlaybackEventDisposition.CIRCUIT_OPEN_HOLD_CURRENT to holdMs
        }
        val hopIndex = hopTimestampsMs.size
        hopTimestampsMs.addLast(nowMs)
        val backoffMs = when (hopIndex) {
            0 -> 500L
            1 -> 1_500L
            else -> 3_500L
        }
        return PlaybackEventDisposition.FAILOVER_NEXT_FEED_WITH_BACKOFF to backoffMs
    }

    fun recentHopCount(nowMs: Long): Int {
        pruneOldHops(nowMs)
        return hopTimestampsMs.size
    }

    private fun pruneOldHops(nowMs: Long) {
        while (hopTimestampsMs.isNotEmpty() && (nowMs - hopTimestampsMs.peekFirst()!!) > windowMs) {
            hopTimestampsMs.removeFirst()
        }
    }

    companion object {
        private const val MAX_TRACKED_URLS = 256
        internal fun parseRetryAfterMs(value: String?, nowEpochMs: Long): Long? {
            val raw = value?.trim()?.takeIf { it.isNotEmpty() } ?: return null
            if (raw.all { it in '0'..'9' }) {
                val seconds = raw.toLongOrNull() ?: return Long.MAX_VALUE
                return seconds.coerceAtMost(Long.MAX_VALUE / 1000) * 1000
            }
            return runCatching {
                val instant = ZonedDateTime.parse(raw, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant()
                (instant.toEpochMilli() - nowEpochMs).coerceAtLeast(0L)
            }.getOrNull()
        }

        private val IDENTIFYING_QUERY_KEYS = setOf("id", "ch", "channel", "stream", "cid", "live", "v")
    }
}
