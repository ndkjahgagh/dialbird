package com.dialbird.app.store

import com.dialbird.app.ActiveSeriesEpisodeOption
import com.dialbird.app.DialbirdStore
import com.dialbird.app.player.UpNextPlaybackPolicy
import com.dialbird.app.jellyfin.JellyfinMediaSegment
import com.dialbird.app.JellyfinTrickplayTileSpec
import com.dialbird.app.ActivePlaybackTarget
import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.plex.seekPreviewPath
import kotlinx.coroutines.delay
import kotlin.math.abs


/**
 * Phase 2 (`R2`): Up-Next countdown, adjacent series episode switching, Jellyfin MediaSegments
 * auto-skip, and Plex seek preview extracted from [SinglePlaybackCoordinator].
 */
internal class SinglePlaybackUpNextDelegate(
    private val store: DialbirdStore,
    private val playback: SinglePlaybackCoordinator,
) {
    // ==================== UP-NEXT, EPISODE SWITCHER & MEDIA SEGMENTS ====================

    fun startUpNextCountdown(expectedTarget: ActivePlaybackTarget?) {
        val initialSec = UpNextPlaybackPolicy.COUNTDOWN_SEC
        store.setUpNextCountdownSecInternal(initialSec)
        store.uiStateHolder.update { it.copy(singlePlayer = it.singlePlayer.copy(upNextCountdownSec = initialSec)) }
        store.jobs.launchKeyed(store.parentScope, HostLifecycleCoordinator.JOB_UP_NEXT) {
            for (sec in initialSec downTo 1) {
                if (!store.hostLifecycle.isHostForeground || store.activeTarget !== expectedTarget || !store.uiStateHolder.value.singlePlayer.isSinglePlayerOpen) {
                    store.setUpNextCountdownSecInternal(0)
                    store.uiStateHolder.update { it.copy(singlePlayer = it.singlePlayer.copy(upNextCountdownSec = 0)) }
                    return@launchKeyed
                }
                store.setUpNextCountdownSecInternal(sec)
                delay(1_000L)
            }
            store.setUpNextCountdownSecInternal(0)
            store.uiStateHolder.update { it.copy(singlePlayer = it.singlePlayer.copy(upNextCountdownSec = 0)) }
            if (store.hostLifecycle.isHostForeground && store.activeTarget === expectedTarget && store.uiStateHolder.value.singlePlayer.isSinglePlayerOpen) {
                playNextEpisode()
            }
        }
    }

    fun confirmUpNextNow() {
        store.jobs.cancel(HostLifecycleCoordinator.JOB_UP_NEXT)
        store.setUpNextCountdownSecInternal(0)
        store.uiStateHolder.update { it.copy(singlePlayer = it.singlePlayer.copy(upNextCountdownSec = 0)) }
        playNextEpisode()
    }

    fun cancelUpNextCountdown() {
        store.jobs.cancel(HostLifecycleCoordinator.JOB_UP_NEXT)
        store.setUpNextCountdownSecInternal(0)
        store.uiStateHolder.update { it.copy(singlePlayer = it.singlePlayer.copy(upNextCountdownSec = 0)) }
    }

    fun playNextEpisode() {
        store.jobs.cancel(HostLifecycleCoordinator.JOB_UP_NEXT)
        store.setUpNextCountdownSecInternal(0)
        store.uiStateHolder.update { cur ->
            if (cur.singlePlayer.upNextCountdownSec == 0) cur
            else cur.copy(singlePlayer = cur.singlePlayer.copy(upNextCountdownSec = 0))
        }
        when (val target = store.activeTarget) {
            is ActivePlaybackTarget.IptvVodItem -> {
                val st = store.uiStateHolder.value
                if (!playback.mediaPipelines.isIptvVodItemAllowed(target.item, st)) return
                val nextEp = target.nextEpisode ?: return
                val allEps = target.episodeQueue.ifEmpty {
                    st.iptvVod.selectedDetail?.seasons?.entries?.sortedBy { it.key }?.flatMap { it.value }.orEmpty()
                }
                val idx = allEps.indexOfFirst { it.id == nextEp.id }
                val following = if (idx >= 0) allEps.getOrNull(idx + 1) else null
                playback.mediaPipelines.openIptvVodPlayback(target.item, episode = nextEp, nextEpisode = following, episodeQueue = allEps, startOver = true)
            }
            is ActivePlaybackTarget.JellyfinItemTarget -> {
                val st = store.uiStateHolder.value
                val rawEps = target.episodeQueue.ifEmpty { st.jellyfin.detailEpisodes }
                val allowedEps = rawEps.filter { playback.mediaPipelines.isJellyfinEpisodeAllowed(it, target.item.libraryViewName, st) }
                val nextEp = target.nextEpisode?.takeIf { playback.mediaPipelines.isJellyfinEpisodeAllowed(it, target.item.libraryViewName, st) }
                    ?: run {
                        val curIdx = allowedEps.indexOfFirst { it.id == target.item.id }
                        if (curIdx >= 0) allowedEps.getOrNull(curIdx + 1) else null
                    }
                    ?: return
                val idx = allowedEps.indexOfFirst { it.id == nextEp.id }
                val following = if (idx >= 0) allowedEps.getOrNull(idx + 1) else null
                playback.mediaPipelines.openJellyfinPlayback(nextEp, nextEpisode = following, episodeQueue = allowedEps, startOver = true)
            }
            is ActivePlaybackTarget.PlexItemTarget -> {
                val st = store.uiStateHolder.value
                val rawEps = target.episodeQueue.ifEmpty { st.plex.detailChildren }
                val allowedEps = rawEps.filter { playback.mediaPipelines.isPlexEpisodeAllowed(it, target.item.librarySectionTitle, st) }
                val nextEp = target.nextEpisode?.takeIf { playback.mediaPipelines.isPlexEpisodeAllowed(it, target.item.librarySectionTitle, st) }
                    ?: run {
                        val curIdx = allowedEps.indexOfFirst { it.ratingKey == target.item.ratingKey }
                        if (curIdx >= 0) allowedEps.getOrNull(curIdx + 1) else null
                    }
                    ?: return
                val idx = allowedEps.indexOfFirst { it.ratingKey == nextEp.ratingKey }
                val following = if (idx >= 0) allowedEps.getOrNull(idx + 1) else null
                playback.mediaPipelines.openPlexPlayback(nextEp, nextEpisode = following, episodeQueue = allowedEps, startOver = true)
            }
            is ActivePlaybackTarget.CatchupProgram -> {
                val nowEpochSec = store.storePlatform.currentTimeMs() / 1000L
                val nextCu = target.nextProgram ?: UpNextPlaybackPolicy.findNextCatchupProgram(
                    channelPrograms = store.uiStateHolder.value.epgByChannelId[target.channel.channelId].orEmpty(),
                    current = target.program,
                    nowEpochSec = nowEpochSec,
                    isCatchupAvailable = { StreamUrlResolver.isCatchupAvailable(target.channel, it, nowEpochSec) },
                ) ?: return
                playback.openCatchupProgram(
                    channel = target.channel,
                    program = nextCu,
                    gameId = target.gameId,
                    originTeamKey = target.originTeamKey,
                    startOver = true,
                )
            }
            else -> Unit
        }
    }

    fun getAdjacentSeriesEpisodes(): List<ActiveSeriesEpisodeOption> {
        val st = store.uiStateHolder.value
        val options = st.singlePlayer.adjacentEpisodes
        if (options.isEmpty()) return emptyList()
        return when (val target = store.activeTarget) {
            is ActivePlaybackTarget.IptvVodItem -> {
                if (!playback.mediaPipelines.isIptvVodItemAllowed(target.item, st)) emptyList() else options
            }
            is ActivePlaybackTarget.JellyfinItemTarget -> {
                val allowedIds = target.episodeQueue
                    .filter { playback.mediaPipelines.isJellyfinEpisodeAllowed(it, target.item.libraryViewName, st) }
                    .mapTo(HashSet()) { it.id }
                if (allowedIds.isEmpty()) {
                    val allowedFallback = st.jellyfin.detailEpisodes
                        .filter { playback.mediaPipelines.isJellyfinEpisodeAllowed(it, target.item.libraryViewName, st) }
                        .mapTo(HashSet()) { it.id }
                    options.filter { it.episodeId in allowedFallback }
                } else {
                    options.filter { it.episodeId in allowedIds }
                }
            }
            is ActivePlaybackTarget.PlexItemTarget -> {
                val allowedIds = target.episodeQueue
                    .filter { playback.mediaPipelines.isPlexEpisodeAllowed(it, target.item.librarySectionTitle, st) }
                    .mapTo(HashSet()) { it.ratingKey }
                if (allowedIds.isEmpty()) {
                    val allowedFallback = st.plex.detailChildren
                        .filter { playback.mediaPipelines.isPlexEpisodeAllowed(it, target.item.librarySectionTitle, st) }
                        .mapTo(HashSet()) { it.ratingKey }
                    options.filter { it.episodeId in allowedFallback }
                } else {
                    options.filter { it.episodeId in allowedIds }
                }
            }
            else -> options
        }
    }

    fun switchActiveSeriesEpisode(episodeId: String): Boolean {
        val cleanId = episodeId.trim()
        if (cleanId.isEmpty()) return false
        val st = store.uiStateHolder.value
        return when (val target = store.activeTarget) {
            is ActivePlaybackTarget.IptvVodItem -> {
                if (!playback.mediaPipelines.isIptvVodItemAllowed(target.item, st)) return false
                val eps = target.episodeQueue.ifEmpty {
                    st.iptvVod.selectedDetail?.seasons?.entries?.sortedBy { it.key }?.flatMap { it.value }.orEmpty()
                }
                val idx = eps.indexOfFirst { it.id == cleanId }
                if (idx < 0) return false
                playback.mediaPipelines.openIptvVodPlayback(
                    item = target.item,
                    episode = eps[idx],
                    nextEpisode = eps.getOrNull(idx + 1),
                    episodeQueue = eps,
                    startOver = false,
                )
                true
            }
            is ActivePlaybackTarget.JellyfinItemTarget -> {
                val eps = target.episodeQueue.ifEmpty { st.jellyfin.detailEpisodes }
                    .filter { playback.mediaPipelines.isJellyfinEpisodeAllowed(it, target.item.libraryViewName, st) }
                val idx = eps.indexOfFirst { it.id == cleanId }
                if (idx < 0) return false
                playback.mediaPipelines.openJellyfinPlayback(
                    item = eps[idx],
                    nextEpisode = eps.getOrNull(idx + 1),
                    episodeQueue = eps,
                    startOver = false,
                )
                true
            }
            is ActivePlaybackTarget.PlexItemTarget -> {
                val eps = target.episodeQueue.ifEmpty { st.plex.detailChildren }
                    .filter { playback.mediaPipelines.isPlexEpisodeAllowed(it, target.item.librarySectionTitle, st) }
                val idx = eps.indexOfFirst { it.ratingKey == cleanId }
                if (idx < 0) return false
                playback.mediaPipelines.openPlexPlayback(
                    item = eps[idx],
                    nextEpisode = eps.getOrNull(idx + 1),
                    episodeQueue = eps,
                    startOver = false,
                )
                true
            }
            else -> false
        }
    }

    fun skipActiveMediaSegment() {
        val sp = store.uiStateHolder.value.singlePlayer
        if (!sp.isSinglePlayerOpen || sp.isLiveStream || !store.playbackEngine.hasSlot(0)) return
        val handle = store.slot0HandleInternal()
        // P1-16: Convert local multi-part Plex time to title time and seek via seekToSinglePlayer.
        val posMs = playback.playerTitlePosition(handle.currentPositionMs() ?: 0L)
        val segment = store.jellyfin.activeSkipSegment(posMs) ?: return
        val targetMs = segment.endMs.coerceAtLeast(posMs)
        playback.seekToSinglePlayerInternal(targetMs, requireSeekable = false)
    }

    fun evaluateJellyfinAutoSkipAtPosition(positionMs: Long): JellyfinMediaSegment? {
        if (!store.playbackEngine.hasSlot(0)) return null
        // P1-16: Accept either already-title-time (PlayerScreen) or raw local part time (Apple/Swift)
        // without double-offsetting, and jump via seekToSinglePlayerInternal so multi-part Plex spans convert accurately.
        val span = playback.activePlexSpan()
        val titlePosMs = if (span != null) {
            val local = store.slot0HandleInternal().currentPositionMs()?.coerceAtLeast(0L)
            val expectedTitle = local?.let(span::titleTime)
            when {
                expectedTitle != null && abs(positionMs - expectedTitle) <= abs(positionMs - local) -> positionMs
                span.contains(positionMs) -> positionMs
                else -> span.titleTime(positionMs)
            }
        } else {
            positionMs
        }
        return store.jellyfin.evaluateAutoSkipAtPosition(titlePosMs) { targetMs ->
            playback.seekToSinglePlayerInternal(targetMs, requireSeekable = false)
        }
    }

    fun buildActivePlexSeekPreview(positionMs: Long): JellyfinTrickplayTileSpec? {
        val target = store.activeTarget as? ActivePlaybackTarget.PlexItemTarget ?: return null
        val state = store.uiStateHolder.value
        if (!state.enabledModules.plex || state.plex.homeSessionLocked || target.plan.isOffline) return null
        val base = state.plex.activeBaseUrl.trimEnd('/')
        if (base.isBlank() || base != target.plan.apiBaseUrl.trimEnd('/')) return null
        val path = target.item.primaryMedia?.seekPreviewPath(positionMs) ?: return null
        return JellyfinTrickplayTileSpec(
            imageUrl = base + path,
            authHeaderValue = "",
            allowPrivateLan = target.plan.allowPrivateLan,
            tileIndex = 0,
            row = 0,
            column = 0,
            tileWidthPx = 160,
            tileHeightPx = 90,
            gridColumns = 1,
            gridRows = 1,
            offsetInTileMs = 0,
            sessionOnly = true,
        )
    }
}
