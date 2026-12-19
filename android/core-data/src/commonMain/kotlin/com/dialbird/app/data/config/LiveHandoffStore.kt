package com.dialbird.app.data.config

import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/**
 * Profile-scoped Live Handoff bookmark ("Continue Live Show · -MM:SS behind") persisted for 24 h.
 * Eligible only for catch-up-capable channels watched >= 120 s and stopped with > 30 s left.
 */
@Serializable
data class LiveHandoffBookmark(
    val profileId: String,
    val channelId: String,
    val sourceId: String,
    val programTitle: String,
    val programStartEpochSec: Long,
    val programEndEpochSec: Long,
    val resumePositionMs: Long,
    val savedAtEpochSec: Long,
) {
    fun behindSeconds(nowEpochSec: Long): Long {
        val elapsedIntoShow = (nowEpochSec - programStartEpochSec).coerceAtLeast(0L)
        val posSec = (resumePositionMs / 1_000L).coerceAtLeast(0L)
        return (elapsedIntoShow - posSec).coerceAtLeast(0L)
    }

    fun formatBehindLabel(nowEpochSec: Long): String {
        val behind = behindSeconds(nowEpochSec)
        val mins = behind / 60L
        val secs = behind % 60L
        val mm = mins.toString().padStart(2, '0')
        val ss = secs.toString().padStart(2, '0')
        return "-$mm:$ss behind"
    }
}

object LiveHandoffPolicy {
    const val MIN_WATCHED_SEC = 120L
    const val MIN_REMAINING_SEC = 30L
    const val TTL_SEC = 24L * 3600L

    fun shouldRecord(
        hasCatchup: Boolean,
        watchedSec: Long,
        programStartEpochSec: Long,
        programEndEpochSec: Long,
        stoppedAtEpochSec: Long,
    ): Boolean {
        if (!hasCatchup) return false
        if (watchedSec < MIN_WATCHED_SEC) return false
        if (programEndEpochSec <= programStartEpochSec) return false
        val remaining = programEndEpochSec - stoppedAtEpochSec
        return remaining > MIN_REMAINING_SEC
    }

    fun isFresh(bookmark: LiveHandoffBookmark, nowEpochSec: Long): Boolean =
        nowEpochSec >= bookmark.savedAtEpochSec && (nowEpochSec - bookmark.savedAtEpochSec) <= TTL_SEC
}

class LiveHandoffStore(
    private val prefs: PreferencesStore,
) {
    private val json = Json { ignoreUnknownKeys = true }

    private fun keyFor(profileId: String): String = "live_handoff_${profileId.trim().ifEmpty { "default" }}"

    fun save(bookmark: LiveHandoffBookmark) {
        prefs.edit(commit = false) {
            putString(keyFor(bookmark.profileId), json.encodeToString(bookmark))
        }
    }

    fun loadFresh(profileId: String, nowEpochSec: Long): LiveHandoffBookmark? {
        val key = keyFor(profileId)
        val raw = prefs.getString(key, null) ?: return null
        val parsed = runCatching { json.decodeFromString<LiveHandoffBookmark>(raw) }.getOrNull() ?: run {
            clear(profileId)
            return null
        }
        if (parsed.profileId != profileId || !LiveHandoffPolicy.isFresh(parsed, nowEpochSec)) {
            clear(profileId)
            return null
        }
        return parsed
    }

    fun clear(profileId: String) {
        prefs.edit(commit = false) { remove(keyFor(profileId)) }
    }
}
