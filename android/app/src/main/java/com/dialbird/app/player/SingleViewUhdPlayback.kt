package com.dialbird.app.player

import androidx.media3.common.MimeTypes

/**
 * The TCL's HEVC decoder can receive a 60 Hz TS without a declared frame rate. Ask only
 * for decode throughput. Inventing a content rate would change presentation timing.
 */
internal fun needsUhdOperatingRate(
    singleLiveTs: Boolean,
    codec: String,
    mime: String?,
    width: Int,
    height: Int,
    declaredFps: Float,
    hasOperatingRate: Boolean,
): Boolean = singleLiveTs && codec == "c2.mtk.hevc.decoder" && mime == MimeTypes.VIDEO_H265 &&
    width == 3840 && height == 2160 && !(declaredFps > 0f) && !hasOperatingRate

/** Main-thread state for an adaptive UHD track. A fixed transport stream cannot downshift. */
internal class UhdFrameRateRecovery {
    private var previousLimit: Int? = null
    private var firstBurstMs: Long? = null
    private var retryAtMs = 0L
    private var cooldownMs = INITIAL_COOLDOWN_MS
    val limited: Boolean get() = previousLimit != null

    fun shouldLimit(nowMs: Long, currentLimit: Int, hasLowerRate: Boolean): Boolean {
        if (limited || currentLimit <= 30 || !hasLowerRate) {
            firstBurstMs = null
            return false
        }
        // A single drop notification during startup or a rendition switch is insufficient.
        val first = firstBurstMs
        if (first == null || nowMs - first !in 1L..30_000L) {
            firstBurstMs = nowMs
            return false
        }
        firstBurstMs = null
        previousLimit = currentLimit
        retryAtMs = nowMs + cooldownMs
        cooldownMs = minOf(cooldownMs * 2, 240_000L)
        return true
    }

    fun retry(nowMs: Long, stable: Boolean, currentLimit: Int, tierLimit: Int?): Int? {
        if (!limited || !stable || nowMs < retryAtMs) return null
        return release(currentLimit, tierLimit)
    }

    fun reset(currentLimit: Int, tierLimit: Int?): Int? {
        firstBurstMs = null
        cooldownMs = INITIAL_COOLDOWN_MS
        return release(currentLimit, tierLimit)
    }

    private fun release(currentLimit: Int, tierLimit: Int?): Int? {
        val original = previousLimit ?: return null
        previousLimit = null
        // A decoder step-down or a subsequent selector change takes precedence.
        return minOf(original, tierLimit ?: original).takeIf { currentLimit == 30 && it > 30 }
    }

    private companion object {
        const val INITIAL_COOLDOWN_MS = 24_000L
    }
}
