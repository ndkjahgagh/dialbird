package com.dialbird.app.apple

import com.dialbird.app.ChannelDiagnostics30sState
import com.dialbird.app.DialbirdStore
import com.dialbird.app.GuideCombinedSearchResult
import com.dialbird.app.NavSection
import com.dialbird.app.MainUiState
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.SourceType
import com.dialbird.app.data.mapping.ChannelGrouping
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/** Expose the current sample independently of the large catalog state. */
object ApplePlaybackState {
    fun diagnostics(store: DialbirdStore): ChannelDiagnostics30sState = store.channelDiagnostics30sFlow.value

    /** Apply the directory filters before limiting either result set. */
    @Throws(Exception::class)
    suspend fun searchFilteredGuide(store: DialbirdStore, query: String): GuideCombinedSearchResult =
        withContext(store.ioDispatcher) {
            val current = store.uiState.value
            val favoritesOnly = current.activeSection == NavSection.FAVORITES || current.tvGuideFavoritesOnly
            val replaysOnly = current.activeSection == NavSection.TV_GUIDE && current.tvGuideReplaysOnly
            val state = current.copy(visibleChannels = current.visibleChannels.filter { channel ->
                val bucket = current.channelPrefs[channel.channelId]?.customGroup?.takeIf { it.isNotEmpty() } ?: channel.bucket
                (!favoritesOnly || channel.channelId in current.favoriteChannelIds) &&
                    (!replaysOnly || channel.hasCatchup) &&
                    (current.selectedBucket == null || current.selectedBucket == bucket)
            })
            val hits = store.epgGuide.collectEligibleGuideMatches(state, query.trim(), includeCatchupDays = 7, limit = 80)
            val live = store.epgGuide.collectLiveNowMatches(
                state, query.trim(), limit = 40, precomputedEpg = hits, includeChannelNameMatches = false,
            )
            GuideCombinedSearchResult(programHits = hits, liveNowHits = live)
        }

    /** The channels that an auto-record rule can be made for. */
    fun permittedChannels(store: DialbirdStore, state: MainUiState): List<ChannelEntity> =
        state.allEnabledChannels.filter { channel ->
            !SourceType.playsOnlyInApp(channel.sourceId) &&
                store.allowsChannelWithPrefs(channel, state.parent, state.channelPrefs, state.activeProfile)
        }

    /** Bounded query over auto-record-eligible channels avoiding bridging 40k items on @MainActor. */
    fun searchPermittedChannels(
        store: DialbirdStore,
        state: MainUiState,
        query: String,
        limit: Int = 120,
    ): List<ChannelEntity> {
        val cap = limit.coerceAtLeast(1)
        val q = query.trim()
        val out = ArrayList<ChannelEntity>(minOf(cap, 120))
        for (channel in state.allEnabledChannels) {
            if (SourceType.playsOnlyInApp(channel.sourceId)) continue
            if (q.isNotEmpty() &&
                !channel.title.contains(q, ignoreCase = true) &&
                !channel.bucket.contains(q, ignoreCase = true)
            ) continue
            if (!store.allowsChannelWithPrefs(channel, state.parent, state.channelPrefs, state.activeProfile)) continue
            out.add(channel)
            if (out.size >= cap) break
        }
        return out
    }

    suspend fun groupingPeers(
        state: MainUiState,
        primary: ChannelEntity,
        query: String,
    ): List<ChannelEntity> = withContext(Dispatchers.Default) {
        val sources = ChannelGrouping.eligibleSources(state.sources)
        val names = state.sources.associate { it.id to it.name }
        val text = query.trim()
        val results = ArrayList<ChannelEntity>(40)
        for (peer in state.allEnabledChannels) {
            ensureActive()
            if (peer.sourceId == primary.sourceId || peer.channelId == primary.channelId) continue
            if (text.isNotEmpty() && !peer.title.contains(text, ignoreCase = true) &&
                !peer.bucket.contains(text, ignoreCase = true) &&
                !names[peer.sourceId].orEmpty().contains(text, ignoreCase = true)
            ) continue
            if (state.channelGrouping.choice(primary, peer, sources) == null) continue
            results.add(peer)
            if (results.size == 40) break
        }
        results
    }

    fun saveRemotePart(
        store: DialbirdStore,
        profileId: String,
        itemId: String,
        title: String,
        channelId: String?,
        positionMs: Long,
        durationMs: Long,
        partIndex: Int,
        partPositionMs: Long,
        isLastPart: Boolean,
    ) = store.singlePlayback.saveWatchProgressInternal(
        itemType = "recording",
        itemId = itemId,
        title = title,
        channelId = channelId,
        positionMs = positionMs,
        durationMs = durationMs,
        partIndex = partIndex,
        partPositionMs = partPositionMs,
        isLastPart = isLastPart,
        profileId = profileId,
    )
}
