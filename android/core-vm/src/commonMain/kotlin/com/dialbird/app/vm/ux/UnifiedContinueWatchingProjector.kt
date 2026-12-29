package com.dialbird.app.vm.ux

import com.dialbird.app.ContinueWatchingSource
import com.dialbird.app.MainUiState
import com.dialbird.app.UnifiedContinueWatchingItem
import com.dialbird.app.data.config.ParentalGate
import com.dialbird.app.data.db.PlaybackProgressEntity
import com.dialbird.app.player.PlaybackConstants
import com.dialbird.app.recording.Recording
import com.dialbird.app.vm.OfflineDownloadPolicy
import com.dialbird.app.vm.ProfileController

/**
 * Fail-closed Unified Continue Watching projection across IPTV VOD, Offline Downloads,
 * DVR Recordings, Replays, Catch-Up, Plex, and Jellyfin.
 */
internal class UnifiedContinueWatchingProjector(
    private val ctx: UxSharedContext,
) {
    fun computeUnifiedContinueWatching(state: MainUiState = ctx.ui.value): List<UnifiedContinueWatchingItem> {
        val threshold = state.watchedThresholdPercent.coerceIn(75, 98)
        val out = ArrayList<UnifiedContinueWatchingItem>()
        val seenKeys = HashSet<String>()

        fun completionPercentOf(posMs: Long, durMs: Long): Int =
            if (durMs > 0L) ((posMs.coerceIn(0L, durMs).toDouble() / durMs.toDouble()) * 100.0).toInt().coerceIn(0, 100) else 0

        val downloads = state.vodDownloads.associateBy { it.downloadId }
        val recordingsById = state.recordings.associateBy { it.id }
        val replaysLocked = state.effectiveParentRules.restricted && state.effectiveParentRules.lockReplays
        for (p in state.continueWatching) {
            if (p.durationMs > 0L && hasReachedWatchedThreshold(p.positionMs, p.durationMs, threshold)) continue
            if (!ParentalGate.allowsEpgProgramRating(p.contentRating, state.effectiveParentRules)) continue
            var matchedRecording: Recording? = null
            val src = when (p.itemType.lowercase()) {
                "iptv_vod", "vod" -> {
                    if (replaysLocked) continue
                    if (!state.enabledModules.iptvVod && p.itemType.equals("iptv_vod", true)) continue
                    ContinueWatchingSource.IPTV_VOD
                }
                "offline_vod" -> {
                    val entry = downloads[p.itemId] ?: continue
                    if (!OfflineDownloadPolicy.canAccess(entry, state)) continue
                    ContinueWatchingSource.OFFLINE_VOD
                }
                "recording", "dvr" -> {
                    if (!state.enabledModules.effectiveDvr || replaysLocked) continue
                    // Fail closed: never surface progress for deleted, trashed, or profile-filtered recordings.
                    val rec = recordingsById[p.itemId] ?: continue
                    if (rec.id in state.trashedRecordingIds) continue
                    if (!ctx.host.canAccessRecording(rec)) continue
                    matchedRecording = rec
                    ContinueWatchingSource.DVR_RECORDING
                }
                "replay" -> {
                    if (replaysLocked) continue
                    ContinueWatchingSource.REPLAY
                }
                "catchup" -> {
                    if (!state.enabledModules.iptvLive || replaysLocked) continue
                    ContinueWatchingSource.CATCHUP
                }
                else -> continue
            }
            if (!seenKeys.add(p.itemKey)) continue
            out.add(
                UnifiedContinueWatchingItem(
                    key = p.itemKey,
                    source = src,
                    title = p.title,
                    positionMs = p.positionMs,
                    durationMs = p.durationMs,
                    updatedAtEpochMs = p.updatedAtEpochMs,
                    completionPercent = completionPercentOf(p.positionMs, p.durationMs),
                    progressEntity = p,
                    recording = matchedRecording,
                ),
            )
        }

        if (state.enabledModules.plex && !state.plex.homeSessionLocked && !replaysLocked) {
            val plexItems = state.plex.hubs
                .asSequence()
                .filter { hub ->
                    hub.hubIdentifier.contains("ondeck", ignoreCase = true) ||
                        hub.hubIdentifier.contains("continue", ignoreCase = true) ||
                        hub.title.contains("continue", ignoreCase = true) ||
                        hub.title.contains("on deck", ignoreCase = true)
                }
                .flatMap { it.items.asSequence() }
                .distinctBy { it.ratingKey }
            for (item in plexItems) {
                if (item.viewOffsetMs < 5_000L) continue
                if (item.durationMs > 0L && hasReachedWatchedThreshold(item.viewOffsetMs, item.durationMs, threshold)) continue
                if (!ParentalGate.allowsVodCategory(item.librarySectionTitle, state.effectiveParentRules, item.contentRating) ||
                    !ProfileController.allowsVodCategory(item.librarySectionTitle, state.activeProfile)
                ) continue
                val key = "plex:${item.ratingKey}"
                if (!seenKeys.add(key)) continue
                val title = if (item.grandparentTitle.isNotBlank() && item.parentIndex != null && item.index != null) {
                    "${item.grandparentTitle} · S${item.parentIndex}E${item.index} · ${item.title}"
                } else {
                    item.title
                }
                val localProgMs = state.progressByKey[key]?.updatedAtEpochMs ?: 0L
                val remoteLastViewedMs = if (item.lastViewedAt > 0L) item.lastViewedAt * 1000L else 0L
                out.add(
                    UnifiedContinueWatchingItem(
                        key = key,
                        source = ContinueWatchingSource.PLEX,
                        title = title,
                        subtitle = item.librarySectionTitle,
                        posterUrl = item.thumb,
                        positionMs = item.viewOffsetMs,
                        durationMs = item.durationMs,
                        updatedAtEpochMs = maxOf(localProgMs, remoteLastViewedMs),
                        completionPercent = completionPercentOf(item.viewOffsetMs, item.durationMs),
                        plexItem = item,
                    ),
                )
            }
        }

        if (state.enabledModules.jellyfin && !replaysLocked) {
            for (item in state.jellyfin.resumeItems) {
                if (item.resumePositionMs < 5_000L) continue
                if (item.durationMs > 0L && hasReachedWatchedThreshold(item.resumePositionMs, item.durationMs, threshold)) continue
                val viewName = ctx.host.resolveJellyfinViewName(item, state)
                if (!ParentalGate.allowsVodCategory(viewName, state.effectiveParentRules, item.officialRating) ||
                    !ProfileController.allowsVodCategory(viewName, state.activeProfile)
                ) continue
                val key = "jellyfin:${item.id}"
                if (!seenKeys.add(key)) continue
                val title = if (item.seriesName.isNotBlank() && item.seasonNumber != null && item.episodeNumber != null) {
                    "${item.seriesName} · S${item.seasonNumber}E${item.episodeNumber} · ${item.name}"
                } else {
                    item.name
                }
                val localProgMs = state.progressByKey[key]?.updatedAtEpochMs ?: 0L
                out.add(
                    UnifiedContinueWatchingItem(
                        key = key,
                        source = ContinueWatchingSource.JELLYFIN,
                        title = title,
                        subtitle = viewName,
                        positionMs = item.resumePositionMs,
                        durationMs = item.durationMs,
                        updatedAtEpochMs = maxOf(localProgMs, item.lastPlayedEpochMs),
                        completionPercent = completionPercentOf(item.resumePositionMs, item.durationMs),
                        jellyfinItem = item,
                    ),
                )
            }
        }

        if (state.enabledModules.effectiveDvr && !replaysLocked) {
            for (rec in state.recordings) {
                if (rec.status != Recording.COMPLETE && rec.status != Recording.PARTIAL) continue
                if (rec.id in state.trashedRecordingIds) continue
                if (!ctx.host.canAccessRecording(rec)) continue
                val key = PlaybackProgressEntity.buildKey("recording", rec.id)
                if (key in seenKeys) continue
                val prog = state.progressByKey[key] ?: continue
                if (prog.positionMs < 5_000L) continue
                if (prog.durationMs > 0L && hasReachedWatchedThreshold(prog.positionMs, prog.durationMs, threshold)) continue
                if (!ParentalGate.allowsEpgProgramRating(prog.contentRating, state.effectiveParentRules)) continue
                seenKeys.add(key)
                out.add(
                    UnifiedContinueWatchingItem(
                        key = key,
                        source = ContinueWatchingSource.DVR_RECORDING,
                        title = rec.title.ifBlank { rec.channelTitle },
                        subtitle = rec.channelTitle,
                        positionMs = prog.positionMs,
                        durationMs = prog.durationMs,
                        updatedAtEpochMs = prog.updatedAtEpochMs,
                        completionPercent = completionPercentOf(prog.positionMs, prog.durationMs),
                        progressEntity = prog,
                        recording = rec,
                    ),
                )
            }
        }

        return out.sortedWith(
            compareByDescending<UnifiedContinueWatchingItem> { it.updatedAtEpochMs }
                .thenByDescending { it.completionPercent in 1 until threshold }
                .thenByDescending { it.completionPercent },
        )
    }

    fun refreshUnifiedContinueWatching(): List<UnifiedContinueWatchingItem> {
        val computed = computeUnifiedContinueWatching(ctx.ui.value)
        ctx.ui.update { it.copy(unifiedContinueWatching = computed) }
        return computed
    }

    fun openUnifiedContinueWatchingItem(item: UnifiedContinueWatchingItem, startOver: Boolean = false) {
        when (item.source) {
            ContinueWatchingSource.PLEX -> item.plexItem?.let { ctx.host.openPlexPlayback(it, startOver) }
            ContinueWatchingSource.JELLYFIN -> item.jellyfinItem?.let { ctx.host.openJellyfinPlayback(it, startOver) }
            else -> item.progressEntity?.let { ctx.host.openContinueWatchingItem(it, startOver) }
        }
    }

    companion object {
        fun hasReachedWatchedThreshold(
            positionMs: Long,
            durationMs: Long,
            thresholdPercent: Int,
        ): Boolean {
            if (durationMs <= 0L || positionMs <= 0L) return false
            val clampedThreshold = thresholdPercent.coerceIn(75, 98)
            return positionMs.toDouble() * 100.0 >= durationMs.toDouble() * clampedThreshold.toDouble()
        }

        fun applyRewindOnResume(
            resumePositionMs: Long,
            rewindSec: Int,
        ): Long {
            if (resumePositionMs <= 0L || resumePositionMs == PlaybackConstants.TIME_UNSET) return resumePositionMs
            val safeRewindSec = rewindSec.coerceIn(0, 30)
            val rewindMs = safeRewindSec * 1000L
            return if (rewindMs > 0L && resumePositionMs > rewindMs) {
                (resumePositionMs - rewindMs).coerceAtLeast(0L)
            } else {
                resumePositionMs
            }
        }
    }
}
