package com.dialbird.app.data.config

import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.ChannelPrefEntity
import com.dialbird.app.data.db.PlaybackProgressEntity
import com.dialbird.app.recording.Recording
import com.dialbird.app.sports.GameEventItem
import java.util.Locale

/**
 * Single authoritative parental-control evaluator used across catalog filtering,
 * Android TV Home / Watch Next publishing, DVR recordings, search, multi-view,
 * deep links, and backup/clone imports.
 */
object ParentalGate {
    private val REPLAY_LIKE_TYPES = setOf("replay", "vod", "catchup", "iptv_vod")
    private val RECORDING_TYPES = setOf("recording", "dvr")

    /**
     * External launcher surfaces (Android TV Home row & Watch Next) are visible on a
     * shared screen and must NEVER publish parentally restricted metadata even while the
     * app itself is temporarily unlocked.
     */
    fun forExternalLauncher(rules: ParentRules): ParentRules =
        if (rules.enabled) rules.copy(unlocked = false) else rules

    fun allowsExternalHandoff(rules: ParentRules): Boolean =
        !(rules.enabled && !rules.unlocked)

    fun allowsVodCategory(categoryName: String, rules: ParentRules): Boolean {
        if (!rules.restricted) return true
        if (rules.lockReplays) return false
        if (rules.groups.isEmpty()) return true
        val clean = categoryName.trim()
        if (clean.isEmpty()) return false
        return rules.groups.none { it.trim().equals(clean, ignoreCase = true) }
    }

    fun allowsChannel(
        channel: ChannelEntity,
        rules: ParentRules,
        customGroup: String? = null,
    ): Boolean {
        if (!rules.allows(channel)) return false
        val effCustom = customGroup?.trim().orEmpty()
        if (effCustom.isNotEmpty() && rules.blocks(channel.channelId, effCustom, channel.canonicalKey)) {
            return false
        }
        return true
    }

    /**
     * Evaluates a channel ID against the live catalog. When parental controls are
     * restricted, unresolvable channel IDs fail closed so deleted/unknown entries
     * cannot bypass group or feed locks.
     */
    fun allowsChannelId(
        channelId: String?,
        channelsById: Map<String, ChannelEntity>,
        rules: ParentRules,
        channelPrefs: Map<String, ChannelPrefEntity> = emptyMap(),
    ): Boolean {
        if (!rules.restricted) return true
        val id = channelId?.trim().orEmpty()
        if (id.isEmpty()) return false
        val ch = channelsById[id] ?: return false
        return allowsChannel(ch, rules, channelPrefs[id]?.customGroup)
    }

    fun normalizeTitleForMatch(title: String): String =
        com.dialbird.app.data.mapping.SmartChannelMapper.normalizeProviderText(title).uppercase(Locale.US)

    fun allowsRecording(
        recording: Recording,
        channelsById: Map<String, ChannelEntity>,
        rules: ParentRules,
        channelPrefs: Map<String, ChannelPrefEntity> = emptyMap(),
        channelsByFeedKey: Map<String, List<ChannelEntity>>? = null,
        channelsByNormTitle: Map<String, List<ChannelEntity>>? = null,
    ): Boolean {
        if (!rules.restricted) return true
        if (rules.blocks(recording.channelId, recording.groupKey, recording.feedKey)) return false
        val ch = channelsById[recording.channelId]
        if (ch != null) return allowsChannel(ch, rules, channelPrefs[ch.channelId]?.customGroup)
        // Shared NAS recordings from another TV use synthetic channelIds; cross-check against local
        // catalog entries by feedKey and normalized channel title so custom groups / mode differences
        // on this device cannot be bypassed.
        if (recording.sourceId == Recording.NAS_SHARED_SOURCE_ID) {
            if (recording.groupKey.isBlank()) return false
            val feedKey = recording.feedKey.trim()
            if (feedKey.isNotEmpty()) {
                val feedMatches = if (channelsByFeedKey != null) {
                    channelsByFeedKey[feedKey].orEmpty()
                } else {
                    channelsById.values.filter { it.canonicalKey == feedKey }
                }
                if (feedMatches.any { !allowsChannel(it, rules, channelPrefs[it.channelId]?.customGroup) }) {
                    return false
                }
            }
            val normTitle = normalizeTitleForMatch(recording.channelTitle)
            if (normTitle.isNotEmpty()) {
                val titleMatches = if (channelsByNormTitle != null) {
                    channelsByNormTitle[normTitle].orEmpty()
                } else {
                    channelsById.values.filter { normalizeTitleForMatch(it.title) == normTitle }
                }
                if (titleMatches.any { !allowsChannel(it, rules, channelPrefs[it.channelId]?.customGroup) }) {
                    return false
                }
            }
            return true
        }
        return false
    }

    fun filterLiveGames(
        games: List<GameEventItem>,
        channelsById: Map<String, ChannelEntity>,
        rules: ParentRules,
        channelPrefs: Map<String, ChannelPrefEntity> = emptyMap(),
    ): List<GameEventItem> {
        if (!rules.restricted) return games
        return games.filter { game ->
            val chId = game.primaryChannelId?.takeIf { it.isNotBlank() } ?: return@filter false
            val ch = channelsById[chId] ?: return@filter false
            allowsChannel(ch, rules, channelPrefs[chId]?.customGroup)
        }
    }

    fun filterContinueWatching(
        items: List<PlaybackProgressEntity>,
        rules: ParentRules,
        recordings: List<Recording>,
        allEnabledChannels: List<ChannelEntity>,
        liveReplayIds: Set<String>? = null,
        pruneMissingTargets: Boolean = false,
        excludeIptvVod: Boolean = false,
        channelPrefs: Map<String, ChannelPrefEntity> = emptyMap(),
        channelsByIdOverride: Map<String, ChannelEntity>? = null,
        channelsByFeedKey: Map<String, List<ChannelEntity>>? = null,
        channelsByNormTitle: Map<String, List<ChannelEntity>>? = null,
    ): List<PlaybackProgressEntity> {
        if (items.isEmpty()) return emptyList()
        if (!rules.restricted && !pruneMissingTargets && !excludeIptvVod) {
            return items.filter { it.title.isNotBlank() && it.itemId.isNotBlank() }
        }
        val chById = channelsByIdOverride ?: allEnabledChannels.associateBy { it.channelId }
        val recById = recordings.associateBy { it.id }
        return items.filter { item ->
            if (item.title.isBlank() || item.itemId.isBlank()) return@filter false
            val typeLower = item.itemType.lowercase(Locale.ROOT)
            when (typeLower) {
                in REPLAY_LIKE_TYPES -> {
                    if (excludeIptvVod && typeLower == "iptv_vod") return@filter false
                    if (rules.restricted && rules.lockReplays) return@filter false
                    if (pruneMissingTargets && (typeLower == "replay" || typeLower == "vod") &&
                        liveReplayIds != null && item.itemId !in liveReplayIds
                    ) {
                        return@filter false
                    }
                    val chId = item.channelId?.takeIf { it.isNotBlank() }
                    if (typeLower == "iptv_vod") {
                        if (rules.restricted && (rules.lockReplays || (rules.groups.isNotEmpty() && (chId == null || !allowsVodCategory(chId, rules))))) {
                            return@filter false
                        }
                    } else if (chId != null) {
                        val ch = chById[chId]
                        if (ch != null) {
                            if (rules.restricted && !allowsChannel(ch, rules, channelPrefs[chId]?.customGroup)) return@filter false
                        } else {
                            if (rules.restricted || pruneMissingTargets) return@filter false
                        }
                    } else if (typeLower == "catchup" && (rules.restricted || pruneMissingTargets)) {
                        return@filter false
                    }
                    true
                }
                in RECORDING_TYPES -> {
                    val rec = recById[item.itemId]
                    if (rec != null) {
                        allowsRecording(rec, chById, rules, channelPrefs, channelsByFeedKey, channelsByNormTitle)
                    } else if (pruneMissingTargets || rules.restricted) {
                        false
                    } else {
                        true
                    }
                }
                else -> {
                    val chId = item.channelId?.takeIf { it.isNotBlank() } ?: item.itemId
                    val ch = chById[chId]
                    if (ch != null) {
                        !rules.restricted || allowsChannel(ch, rules, channelPrefs[chId]?.customGroup)
                    } else {
                        !rules.restricted && !pruneMissingTargets
                    }
                }
            }
        }
    }
}
