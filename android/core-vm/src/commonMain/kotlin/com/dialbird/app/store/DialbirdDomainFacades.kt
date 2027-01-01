package com.dialbird.app.store

import com.dialbird.app.ActivePlaybackTarget
import com.dialbird.app.ActiveSeriesEpisodeOption
import com.dialbird.app.DialbirdStore
import com.dialbird.app.EpgSearchResult
import com.dialbird.app.GuideCombinedSearchResult
import com.dialbird.app.LiveNowSearchHit
import com.dialbird.app.MainUiState
import com.dialbird.app.NavSection
import com.dialbird.app.SavedGuideSearch
import com.dialbird.app.SavedGuideSearches
import com.dialbird.app.UnifiedContinueWatchingItem
import com.dialbird.app.data.config.LiveHandoffBookmark
import com.dialbird.app.data.config.LiveTimeshiftPolicy
import com.dialbird.app.data.config.PlexConfig
import com.dialbird.app.data.config.PlexDownloadMode
import com.dialbird.app.data.config.PlexPlaybackMode
import com.dialbird.app.data.config.PlexSmbPathMapping
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.deviceConnectionBudget
import com.dialbird.app.vm.MultiViewController
import com.dialbird.app.data.db.EpgChannelOption
import com.dialbird.app.data.db.EpgProgramEntity
import com.dialbird.app.data.db.GroupPrefEntity
import com.dialbird.app.data.db.PlaybackProgressEntity
import com.dialbird.app.data.db.PlexDownloadRuleEntity
import com.dialbird.app.data.db.SportsReplayEntity
import com.dialbird.app.data.mapping.ChannelGrouping
import com.dialbird.app.data.mapping.EffectiveGuideIdResolver
import com.dialbird.app.player.AudioOutputMode
import com.dialbird.app.player.MediaTrackOption
import com.dialbird.app.player.MultiViewBudgetPolicy
import com.dialbird.app.player.PictureAdjustments
import com.dialbird.app.player.PlaybackConstants
import com.dialbird.app.player.PlaybackDiagnosticsClipboardFormatter
import com.dialbird.app.player.PlaybackRecoveryPolicy
import com.dialbird.app.player.PlayerEngineConfig
import com.dialbird.app.player.StreamDiagnosticsSnapshot
import com.dialbird.app.player.VideoDecoderMode
import com.dialbird.app.plex.PlexMediaItem
import com.dialbird.app.recording.Recording
import com.dialbird.app.recording.StreamCapacity
import com.dialbird.app.recording.ProviderQuota
import com.dialbird.app.sports.GameEventItem
import com.dialbird.app.sports.GameFeedOption
import com.dialbird.app.vm.core.VmStringKey

/**
 * Public catalog, favorites, groups, and channel preferences facade exposed as `store.catalog`.
 */
class StoreCatalogFacade internal constructor(
    private val store: DialbirdStore,
) {
    fun toggleFavorite(channelId: String, channelTitle: String = "") =
        store.catalogProjection.toggleFavorite(channelId, channelTitle)

    fun moveFavoriteOrder(channelId: String, delta: Int) = store.catalogProjection.moveFavoriteOrder(channelId, delta)
    fun toggleGroupHidden(groupKey: String) = store.catalogProjection.toggleGroupHidden(groupKey)
    fun setGroupsHidden(groupKeys: Set<String>, hidden: Boolean) = store.catalogProjection.setGroupsHidden(groupKeys, hidden)
    fun restoreGroupPrefsSnapshot(snapshot: Map<String, GroupPrefEntity>) = store.catalogProjection.restoreGroupPrefsSnapshot(snapshot)
    fun moveGroupOrder(groupKey: String, delta: Int) = store.catalogProjection.moveGroupOrder(groupKey, delta)
    fun setChannelHidden(channelId: String, hidden: Boolean, title: String = "") =
        store.catalogProjection.setChannelHidden(channelId, hidden, title)
    fun setChannelDecoderOverride(channelId: String, mode: VideoDecoderMode?) =
        store.catalogProjection.setChannelDecoderOverride(channelId, mode)
    fun setChannelEpgOffset(channelId: String, offsetMinutes: Int) =
        store.catalogProjection.setChannelEpgOffset(channelId, offsetMinutes)
    fun setChannelAudioModeOverride(channelId: String, mode: AudioOutputMode?) =
        store.catalogProjection.setChannelAudioModeOverride(channelId, mode)
    fun setChannelAudioOffsetMs(channelId: String, offsetMs: Int) =
        store.catalogProjection.setChannelAudioOffsetMs(channelId, offsetMs)
    fun setChannelCustomEpgTvgId(channelId: String, customTvgId: String) =
        store.catalogProjection.setChannelCustomEpgTvgId(channelId, customTvgId)
    fun resolveDisplayChannelTitle(channel: ChannelEntity, state: MainUiState = store.uiStateHolder.value): String =
        store.catalogProjection.resolveDisplayChannelTitle(channel, state)
    fun renameChannel(channelId: String, customTitle: String?) = store.catalogProjection.renameChannel(channelId, customTitle)
    fun assignChannelCustomGroup(channelId: String, customGroup: String?) =
        store.catalogProjection.assignChannelCustomGroup(channelId, customGroup)
    fun editChannelGrouping(profileId: String, edit: ChannelGrouping.Edit) =
        store.catalogProjection.editChannelGrouping(profileId, edit)
    fun setChannelBackupSlot(channelId: String, slot: Int, backupId: String?) =
        store.catalogProjection.setChannelBackupSlot(channelId, slot, backupId)
    fun setChannelBackupChannelId(channelId: String, backupChannelId: String?) =
        store.catalogProjection.setChannelBackupChannelId(channelId, backupChannelId)
    fun moveChannelOrder(channelId: String, delta: Int) = store.catalogProjection.moveChannelOrder(channelId, delta)
    fun visiblePositions(channels: List<ChannelEntity>): Map<String, Int> = store.catalogProjection.visiblePositions(channels)
    fun visibleChannel(channelId: String, state: MainUiState = store.uiStateHolder.value): ChannelEntity? =
        store.catalogProjection.visibleChannel(channelId, state)
    fun lookupEnabledChannelById(channelId: String): ChannelEntity? =
        store.catalogProjection.rawEnabledChannelsById[channelId]
            ?: store.catalogProjection.enabledChannelsById[channelId]
            ?: store.uiStateHolder.value.allEnabledChannels.firstOrNull { it.channelId == channelId }
    fun resolveAuthoritativeChannel(channel: ChannelEntity): ChannelEntity =
        store.catalogProjection.rawEnabledChannelsById[channel.channelId]
            ?: store.catalogProjection.enabledChannelsById[channel.channelId]
            ?: channel
    fun computeUnifiedContinueWatching(state: MainUiState = store.uiStateHolder.value): List<UnifiedContinueWatchingItem> =
        store.catalogProjection.computeUnifiedContinueWatching(state)
    fun refreshUnifiedContinueWatching(): List<UnifiedContinueWatchingItem> =
        store.catalogProjection.refreshUnifiedContinueWatching()
    fun setDirectoryFavoritesOnly(favOnly: Boolean) = store.navigation.setDirectoryFavoritesOnly(favOnly)
    fun consumePendingContentFocusRestore() = store.navigation.consumePendingContentFocusRestore()
}

/**
 * Public EPG, guide window loading, and search facade exposed as `store.epg`.
 */
class StoreEpgFacade internal constructor(
    private val store: DialbirdStore,
) {
    val savedGuideSearches: SavedGuideSearches get() = store.epgGuide.savedGuideSearches

    @Throws(Exception::class)
    suspend fun loadProgramsForWindow(
        channels: List<ChannelEntity>,
        windowStartSec: Long,
        windowEndSec: Long,
    ): Map<String, List<EpgProgramEntity>> = store.epgGuide.loadProgramsForWindow(channels, windowStartSec, windowEndSec)

    fun refreshGuideHealth() = store.epgGuide.refreshGuideHealth()
    fun setTvGuideReplaysOnly(replaysOnly: Boolean) = store.epgGuide.setTvGuideReplaysOnly(replaysOnly)
    fun setDirectorySearchQuery(q: String) = store.epgGuide.setDirectorySearchQuery(q)
    fun openGuideSearchModal() = store.navigation.openGuideSearchModal()

    suspend fun runSavedGuideSearch(owner: String, search: SavedGuideSearch, limit: Int = 150): List<EpgSearchResult> =
        store.epgGuide.runSavedGuideSearch(owner, search, limit)

    @Throws(Exception::class)
    suspend fun searchGuidePrograms(query: String, includeCatchupDays: Int = 7, limit: Int = 150): List<EpgSearchResult> =
        store.epgGuide.searchGuidePrograms(query, includeCatchupDays, limit)

    suspend fun searchLiveNowMatches(query: String, limit: Int = 60): List<LiveNowSearchHit> =
        store.epgGuide.searchLiveNowMatches(query, limit)

    suspend fun searchGuideProgramsAndLiveNow(
        query: String,
        includeCatchupDays: Int = 7,
        programLimit: Int = 150,
        liveLimit: Int = 60,
    ): GuideCombinedSearchResult =
        store.epgGuide.searchGuideProgramsAndLiveNow(query, includeCatchupDays, programLimit, liveLimit)

    suspend fun searchGuideChannels(query: String, limit: Int = 80): List<ChannelEntity> =
        store.epgGuide.searchGuideChannels(query, limit)

    suspend fun searchEpgChannels(query: String, limit: Int = 80): List<EpgChannelOption> =
        store.epgGuide.searchEpgChannels(query, limit)

    suspend fun previewFuzzyEpgRemap(
        sourceId: String? = null,
        minScore: Double = 0.7,
        channelId: String? = null,
    ): List<EffectiveGuideIdResolver.ProposedMapping> =
        store.epgGuide.previewFuzzyEpgRemap(sourceId, minScore, channelId)
}

/**
 * Public single-player, live handoff, diagnostics, and transport facade exposed as `store.playback`.
 */
class StorePlaybackFacade internal constructor(
    private val store: DialbirdStore,
) {
    fun currentEngineConfig(channelId: String? = null): PlayerEngineConfig {
        val st = store.uiStateHolder.value
        val chPref = channelId?.let { st.channelPrefs[it] }
        val spOverride = if (channelId == st.singlePlayer.activeChannelId) st.singlePlayer.videoDecoderOverride else null
        val prefDec = spOverride
            ?: chPref?.preferredVideoDecoder?.takeIf { it != "AUTO" }?.let { VideoDecoderMode.fromString(it) }
            ?: st.videoDecoderMode
        val prefAudio = chPref?.preferredAudioMode?.takeIf { it != "AUTO" }?.let { AudioOutputMode.fromString(it) }
            ?: st.audioOutputMode
        val audioOffset = (chPref?.audioOffsetMs?.takeIf { it != 0 } ?: st.audioSyncOffsetMs).coerceIn(-1000, 1000)
        val audioGain = store.settings.resolveEffectiveAudioGainPercent(channelId, st)
        val enginePref = store.settings.resolveChannelPreferredEngine(channelId, st)
        return PlayerEngineConfig(
            liveBufferProfile = st.liveBufferProfile,
            audioOutputMode = prefAudio,
            videoDecoderMode = prefDec,
            abrPolicy = st.abrPolicy,
            tunneledPlayback = st.tunneledPlayback,
            stereoDownmix = st.stereoDownmix,
            afrMode = st.afrMode,
            audioSyncOffsetMs = audioOffset,
            multiViewTileCount = st.multiView.tileChannels.size.coerceAtLeast(1),
            liveBackBufferMs = if (st.liveTimeshiftSec > 0) minOf(st.liveTimeshiftSec, LiveTimeshiftPolicy.RAM_MAX_SEC) * 1000 else 0,
            liveTimeshiftSec = st.liveTimeshiftSec,
            broadcastLoudnessMode = st.broadcastLoudnessMode,
            audioGainPercent = audioGain,
            playbackEnginePreference = enginePref,
            doviProfile7Mode = st.doviProfile7Mode,
            pgsHdrBrightnessPercent = st.pgsHdrBrightnessPercent,
            useLibassForAss = st.useLibassForAss,
            forceTrueHdPassthrough = st.forceTrueHdPassthrough,
            plexAudioPassthroughCodecs = st.plexAudioPassthroughCodecs,
            plexSubtitlePolicy = st.plexSubtitlePolicy,
        )
    }

    fun canOfferSoftwareDecodingForCurrentError(): Boolean {
        val st = store.uiStateHolder.value
        val sp = st.singlePlayer
        if (!sp.isSinglePlayerOpen || sp.errorMessage == null) return false
        val category = PlaybackRecoveryPolicy.classifyFailure(
            errorCode = sp.errorCode,
            httpStatusCode = sp.lastFailureHttpCode,
            isDecoderFailure = sp.isDecoderFailure,
        )
        return PlaybackRecoveryPolicy.shouldOfferSoftwareDecoding(
            category = category,
            currentDecoderOverride = sp.videoDecoderOverride,
            defaultDecoderMode = st.videoDecoderMode,
            supportsSoftwareDecoding = store.playbackEngine.supportsSoftwareVideoOrAudioDecoding(),
        )
    }

    fun buildRedactedPlaybackDetailsText(): String =
        store.uxPersonalization.buildRedactedSupportExport(
            appVersion = store.storePlatform.appVersionName(),
            redactor = store.storePlatform::redactDiagnosticText,
        )

    fun addGameToMultiView(game: GameEventItem, feedIndex: Int) {
        if (!game.isLive || game.isCompleted || !store.uiStateHolder.value.enabledModules.effectiveSports) return
        val channelId = game.feeds.getOrNull(feedIndex)?.channelId ?: return
        addLiveChannelToMultiView(channelId)
    }

    /** Preflight before leaving single playback. A failed add must leave that player untouched. */
    fun startLiveMultiView(): Boolean = enterLiveMultiView(null)

    fun addLiveChannelToMultiView(channelId: String): Boolean = enterLiveMultiView(channelId)

    private fun enterLiveMultiView(addId: String?): Boolean {
        val state = store.uiStateHolder.value
        val player = state.singlePlayer
        val budget = state.multiViewBudget
        fun reject(key: VmStringKey): Boolean {
            store.showToast(store.str(key))
            return false
        }
        if (!store.isHostForeground || !state.enabledModules.iptvLive || state.isProfileSelectionRequired ||
            !budget.isMultiViewSupported || state.cast.isConnectingOrConnected || state.isInPictureInPictureMode
        ) return reject(VmStringKey.ERR_MULTIVIEW_UNAVAILABLE)
        if (state.canReturnToMultiView) {
            if (addId != null) return reject(VmStringKey.ERR_MULTIVIEW_UNAVAILABLE)
            store.returnToMultiView()
            return true
        }
        val enabled = state.sources.filter { it.enabled }.associateBy { it.id }
        fun resolve(id: String): ChannelEntity? = store.catalogProjection.enabledChannel(id, state)?.takeIf {
            it.sourceId in enabled && state.channelPrefs[id]?.hidden != true && store.allowsChannelWithPrefs(it)
        }
        val current = if (player.isSinglePlayerOpen) {
            if (!player.isLiveStream) return reject(VmStringKey.ERR_MULTIVIEW_UNAVAILABLE)
            val live = resolve(player.activeChannelId) ?: return reject(VmStringKey.ERR_CHANNEL_UNAVAILABLE)
            if (live.sourceId != player.activeSourceId) return reject(VmStringKey.ERR_CHANNEL_UNAVAILABLE)
            live
        } else null
        val tiles = if (current != null) listOf(current) else state.multiView.tileChannels
        val requested = if (addId != null) {
            val channel = resolve(addId)?.takeUnless { it.channelId in state.unhealthyChannelIds }
                ?: return reject(VmStringKey.ERR_CHANNEL_UNAVAILABLE)
            val duplicate = tiles.indexOfFirst { store.multiView.isSameMultiViewFeed(it, channel) }
            if (duplicate >= 0) {
                if (current == null) store.selectSection(NavSection.MULTI_VIEW)
                store.showToast(store.str(VmStringKey.ERR_MULTIVIEW_ALREADY_ON_TILE, channel.title, duplicate + 1))
                return false
            }
            tiles + channel
        } else if (current != null) tiles else return false
        val maxTiles = budget.maxTilesForLayout(state.multiView.layout)
        if (requested.size > maxTiles) return reject(VmStringKey.SPORTS_MULTIVIEW_FULL)
        val companion = current != null && addId == null
        val required = if (companion) 2 else requested.size
        if (required > maxTiles) return reject(VmStringKey.ERR_MULTIVIEW_BUDGET_ALLOC)
        val reserved = externalReservations(state, tiles, required)
            ?: return reject(VmStringKey.ERR_MULTIVIEW_BUDGET_ALLOC)
        if (companion) {
            // The initial picker needs a real second feed. Two decoders alone are insufficient
            // if a recorder occupies the last connection or all channels alias the same feed.
            fun account(id: String) = budget.accountBySource[id] ?: id
            val currentAccount = account(requested.first().sourceId)
            val free = enabled.values.groupBy { account(it.id) }.filter { (key, aliases) ->
                val used = (reserved[key] ?: 0) + if (key == currentAccount) 1 else 0
                aliases.minOf { it.deviceConnectionBudget } > used
            }.keys
            if (free.isEmpty() || state.visibleChannels.none { candidate ->
                    candidate.sourceId in enabled && account(candidate.sourceId) in free &&
                        candidate.channelId !in state.unhealthyChannelIds &&
                        state.channelPrefs[candidate.channelId]?.hidden != true &&
                        !store.multiView.isSameMultiViewFeed(requested.first(), candidate) &&
                        store.allowsChannelWithPrefs(candidate)
                }
            ) return reject(VmStringKey.ERR_MULTIVIEW_BUDGET_ALLOC)
        }
        // Do not silently replace the selected game with a same-network channel.
        val assigned = MultiViewBudgetPolicy.assignChannelsRespectingSourceLimits(
            requestedChannels = requested,
            allEnabledChannels = emptyList(),
            sourcesById = enabled,
            maxTiles = maxTiles,
            accountBySource = budget.accountBySource,
            reservedByAccount = reserved,
        )
        if (assigned.size != requested.size) return reject(VmStringKey.ERR_MULTIVIEW_BUDGET_ALLOC)
        val origin = current?.let {
            MultiViewController.LiveGridOrigin(
                state.activeProfile.id, state.catalogRevision, state.activeSection, it.channelId,
                it.sourceId, it.canonicalKey, player.gameId, state.lastReturnedTeamKey, player.feedOptions,
            )
        }
        if (current != null) store.closeSinglePlayer()
        store.selectSection(NavSection.MULTI_VIEW, assigned)
        if (origin != null) {
            store.multiView.liveGridOrigin = origin
            if (companion) store.multiView.offerLiveCompanion(origin.channelId)
        }
        return true
    }

    private fun externalReservations(
        state: MainUiState,
        tiles: List<ChannelEntity>,
        required: Int,
    ): Map<String, Int>? {
        val budget = state.multiViewBudget
        fun account(id: String) = budget.accountBySource[id] ?: id
        val reserved = state.recordings.asSequence()
            .filter { it.status == Recording.ACTIVE && it.sourceId != Recording.NAS_SHARED_SOURCE_ID }
            .groupingBy { account(it.sourceId) }.eachCount().toMutableMap()
        // Leases may precede Room's ACTIVE row. Exclude only our retained or retiring viewers.
        val retained = tiles.indices.filter { index ->
            store.playbackEngine.capacityLeaseOwner(index)?.let { StreamCapacity.device.owns(it) } == true
        }
        val owned = retained.groupingBy { account(tiles[it].sourceId) }.eachCount()
        for (key in state.sources.map { account(it.id) }.distinct()) {
            val otherUsage = StreamCapacity.device.accountUsage(key) - (owned[key] ?: 0)
            if (otherUsage > (reserved[key] ?: 0)) reserved[key] = otherUsage
        }
        val external = maxOf(StreamCapacity.device.totalUsage() - retained.size, reserved.values.sum())
        return reserved.takeIf { external + required <= ProviderQuota.DEVICE_LIMIT }
    }

    /** Only called after modal, zoom and toolbar Back handlers have declined the event. */
    fun returnFromLiveMultiView(): Boolean {
        val origin = store.multiView.liveGridOrigin ?: return false
        val state = store.uiStateHolder.value
        if (!store.isHostForeground || state.activeSection != NavSection.MULTI_VIEW ||
            state.singlePlayer.isSinglePlayerOpen || state.isProfileSelectionRequired ||
            !state.enabledModules.iptvLive || state.cast.isConnectingOrConnected || state.isInPictureInPictureMode ||
            state.activeProfile.id != origin.profileId || state.catalogRevision != origin.catalogRevision
        ) return false
        val tiles = state.multiView.tileChannels
        val index = tiles.indexOfFirst { it.channelId == origin.channelId && it.sourceId == origin.sourceId }
        if (index < 0 || index in state.multiView.tileErrors) return false
        val channel = store.catalogProjection.enabledChannel(origin.channelId, state) ?: return false
        if (channel.sourceId != origin.sourceId || channel.canonicalKey != origin.canonicalKey ||
            state.channelPrefs[channel.channelId]?.hidden == true || channel.channelId in state.unhealthyChannelIds ||
            !store.allowsChannelWithPrefs(channel) || !store.allowsChannelWithPrefs(store.resolveAuthoritativeChannel(channel))
        ) return false
        val enabled = state.sources.filter { it.enabled }.associateBy { it.id }
        val reserved = externalReservations(state, tiles, 1) ?: return false
        val available = MultiViewBudgetPolicy.assignChannelsRespectingSourceLimits(
            requestedChannels = listOf(channel), allEnabledChannels = emptyList(), sourcesById = enabled,
            maxTiles = 1, accountBySource = state.multiViewBudget.accountBySource, reservedByAccount = reserved,
        )
        if (available.isEmpty()) return false
        val feeds = origin.feeds.filter { feed ->
            val candidate = store.catalogProjection.enabledChannel(feed.channelId, state) ?: return@filter false
            candidate.sourceId == feed.sourceId && candidate.sourceId in enabled &&
                state.channelPrefs[feed.channelId]?.hidden != true && store.allowsChannelWithPrefs(candidate)
        }
        val dnsIndex = store.multiView.currentTileDnsIndex(index, channel.channelId)
        store.selectSection(origin.section.takeUnless { it == NavSection.MULTI_VIEW } ?: NavSection.TV_GUIDE)
        store.singlePlayback.openChannelInSinglePlayerInternal(
            channel = channel, feedOptions = feeds, activeFeedIdx = feeds.indexOfFirst { it.channelId == channel.channelId }.coerceAtLeast(0),
            gameId = origin.gameId, originTeamKey = origin.originTeamKey,
            preservePromotedMultiView = false, preferredDnsIndex = dnsIndex,
        )
        return true
    }

    fun loadFreshLiveHandoff(): LiveHandoffBookmark? = store.singlePlayback.loadFreshLiveHandoff()
    fun resumeLiveHandoff(): Boolean = store.singlePlayback.resumeLiveHandoff()
    fun dismissLiveHandoff() = store.singlePlayback.dismissLiveHandoff()
    fun canPromoteHomeResume(item: PlaybackProgressEntity): Boolean = store.singlePlayback.canPromoteHomeResume(item)
    fun openRecording(recordingId: String) = store.deepLinks.openRecording(recordingId)
    fun consumePendingOpenRecordingId() = store.deepLinks.consumePendingOpenRecordingId()
    fun canRecordAndWatch(channel: ChannelEntity, desktop: Boolean): Boolean =
        store.singlePlayback.canRecordAndWatch(channel, desktop)
    fun recordAndWatch(
        channel: ChannelEntity,
        title: String,
        startMs: Long,
        endMs: Long,
        postPadding: Int,
        desktop: Boolean,
        unavailableMessage: String,
    ) = store.singlePlayback.recordAndWatch(channel, title, startMs, endMs, postPadding, desktop, unavailableMessage)

    fun openChannelInSinglePlayer(
        channel: ChannelEntity,
        feedOptions: List<GameFeedOption> = emptyList(),
        activeFeedIdx: Int = 0,
        gameId: String? = null,
        originTeamKey: String? = null,
        guideProgramStartSec: Long? = null,
    ) = store.singlePlayback.openChannelInSinglePlayer(channel, feedOptions, activeFeedIdx, gameId, originTeamKey, guideProgramStartSec)

    fun openCatchupProgram(
        channel: ChannelEntity,
        program: EpgProgramEntity,
        gameId: String? = null,
        originTeamKey: String? = null,
        startOver: Boolean = false,
        overrideStartPositionMs: Long = PlaybackConstants.TIME_UNSET,
    ) = store.singlePlayback.openCatchupProgram(channel, program, gameId, originTeamKey, startOver, overrideStartPositionMs)

    fun openSportsReplay(
        replay: SportsReplayEntity,
        gameId: String? = null,
        originTeamKey: String? = null,
        startOver: Boolean = false,
        overrideStartPositionMs: Long = PlaybackConstants.TIME_UNSET,
    ) = store.singlePlayback.openSportsReplay(replay, gameId, originTeamKey, startOver, overrideStartPositionMs)

    fun startOverCurrentProgram() = store.singlePlayback.startOverCurrentProgram()
    fun setPlaybackSpeed(speed: Float) = store.singlePlayback.setPlaybackSpeed(speed)
    fun captureCurrentDiagnostics(slotIndex: Int = 0): StreamDiagnosticsSnapshot? =
        store.singlePlayback.captureCurrentDiagnostics(slotIndex)
    fun zapChannel(delta: Int) = store.singlePlayback.zapChannel(delta)
    fun recallLastChannel() = store.singlePlayback.recallLastChannel()
    fun closeSinglePlayer(resumeGuidePreview: Boolean = false) = store.singlePlayback.closeSinglePlayer(resumeGuidePreview)
    fun togglePauseSinglePlayer() = store.singlePlayback.togglePauseSinglePlayer()
    fun seekToSinglePlayer(positionMs: Long) = store.singlePlayback.seekToSinglePlayer(positionMs)
    fun seekRelativeSinglePlayer(deltaMs: Long) = store.singlePlayback.seekRelativeSinglePlayer(deltaMs)
    fun jumpToLiveEdge() = store.singlePlayback.jumpToLiveEdge()
    fun getLiveBehindOffsetMs(): Long = store.singlePlayback.getLiveBehindOffsetMs()
    fun cycleAspectMode() = store.singlePlayback.cycleAspectMode()
    fun refreshTrackOptions(slotIndex: Int = 0) = store.singlePlayback.refreshTrackOptions(slotIndex)
    fun selectAudioTrack(option: MediaTrackOption) = store.singlePlayback.selectAudioTrack(option)
    fun selectSubtitleTrack(option: MediaTrackOption?) = store.singlePlayback.selectSubtitleTrack(option)
    fun activateAddedPlexSubtitle(item: PlexMediaItem, streamId: Long, session: String) =
        store.singlePlayback.activateAddedPlexSubtitle(item, streamId, session)
    fun switchSinglePlayerDecoder(mode: VideoDecoderMode) = store.singlePlayback.switchSinglePlayerDecoder(mode)
    fun retryCurrentStream(forceSoftwareDecoder: Boolean = false, resumePlayback: Boolean = true) =
        store.singlePlayback.retryCurrentStream(forceSoftwareDecoder, resumePlayback)
    fun tryNextBackupFeed() = store.singlePlayback.tryNextBackupFeed()
    fun getAdjacentSeriesEpisodes(): List<ActiveSeriesEpisodeOption> = store.singlePlayback.getAdjacentSeriesEpisodes()
    fun switchActiveSeriesEpisode(episodeId: String): Boolean = store.singlePlayback.switchActiveSeriesEpisode(episodeId)
    fun confirmUpNextNow() = store.singlePlayback.confirmUpNextNow()
    fun cancelUpNextCountdown() = store.singlePlayback.cancelUpNextCountdown()
    fun playNextEpisode() = store.singlePlayback.playNextEpisode()
    fun skipActiveMediaSegment() = store.singlePlayback.skipActiveMediaSegment()
    fun setPictureAdjustments(adjustments: PictureAdjustments) = store.settings.setPictureAdjustments(adjustments)
    fun setPictureCompareOriginal(compare: Boolean) = store.settings.setPictureCompareOriginal(compare)
    fun resetPictureAdjustments() = store.settings.resetPictureAdjustments()
}

/**
 * Public module-gated Plex facade exposed as `store.plex`.
 */
class StorePlexFacade internal constructor(
    private val store: DialbirdStore,
) {
    fun startPinAuth() {
        if (!store.uiStateHolder.value.enabledModules.plex) return
        store.plexController.startPinAuth()
    }

    fun cancelAuth() = store.plexController.cancelAuth()

    fun loadHomeUsers() {
        if (!store.uiStateHolder.value.enabledModules.plex) return
        store.plexController.loadHomeUsers()
    }

    @Throws(Exception::class)
    suspend fun switchHomeUser(userUuid: String, pin: String? = null): Boolean {
        val st = store.uiStateHolder.value
        if (!st.enabledModules.plex) return false
        if (!st.allowsPlexHomeSwitchTo(userUuid)) {
            store.showToast(store.str(VmStringKey.PARENTAL_ACCESS_REQUIRED))
            return false
        }
        return store.plexController.switchHomeUser(userUuid, pin)
    }

    @Throws(Exception::class)
    suspend fun configureServerManually(
        baseUrl: String,
        token: String,
        serverName: String = "",
        machineId: String = "",
        allowSmbDirectPath: Boolean? = null,
        smbHostOverride: String? = null,
    ): Boolean = store.plexController.configurePlexServerManually(
        baseUrl, token, serverName, machineId, allowSmbDirectPath, smbHostOverride,
    )

    fun upsertSmbMapping(mapping: PlexSmbPathMapping) = store.plexController.upsertSmbMapping(mapping)
    fun removeSmbMapping(mappingIdOrPrefix: String) = store.plexController.removeSmbMapping(mappingIdOrPrefix)

    fun updateSmbCredentials(
        allowSmbDirectPath: Boolean,
        smbHostOverride: String = "",
        smbUsername: String = "",
        smbPassword: String = "",
        keepExistingPassword: Boolean = true,
        smbDomain: String = "",
        smbAllowUnencryptedSmb2Fallback: Boolean = false,
    ) = store.plexController.updateSmbCredentials(
        allowSmbDirectPath, smbHostOverride, smbUsername, smbPassword,
        keepExistingPassword, smbDomain, smbAllowUnencryptedSmb2Fallback,
    )

    @Throws(Exception::class)
    suspend fun updateSmbCredentialsAndGet(
        allowSmbDirectPath: Boolean,
        smbHostOverride: String = "",
        smbUsername: String = "",
        smbPassword: String = "",
        keepExistingPassword: Boolean = true,
        smbDomain: String = "",
        smbAllowUnencryptedSmb2Fallback: Boolean = false,
    ): PlexConfig? = store.plexController.updateSmbCredentialsAndGet(
        allowSmbDirectPath, smbHostOverride, smbUsername, smbPassword,
        keepExistingPassword, smbDomain, smbAllowUnencryptedSmb2Fallback,
    )

    fun setPreferredPlaybackMode(mode: PlexPlaybackMode) = store.plexController.setPreferredPlaybackMode(mode)
    fun setRemoteMaxBitrateKbps(kbps: Int) = store.plexController.setRemoteMaxBitrateKbps(kbps)
    fun setTranscodeMaxBitrateKbps(kbps: Int) = store.plexController.setTranscodeMaxBitrateKbps(kbps)

    fun disconnect() {
        if (!store.parentalSession.requireUnlockedMutation()) return
        store.plexController.disconnectPlex()
    }

    fun raceEndpoints(forceRefresh: Boolean = false) {
        if (!store.uiStateHolder.value.enabledModules.plex) return
        store.plexController.raceEndpointsAsync(forceRefresh)
    }

    suspend fun observeVisibleHome() = store.plexController.observeVisibleHome()

    fun loadHomeHubs(forceRefresh: Boolean = false) {
        if (!store.uiStateHolder.value.enabledModules.plex) return
        if (!forceRefresh && store.uiStateHolder.value.plex.hubs.isNotEmpty() && !store.plexController.plexHomeStale) return
        store.plexController.loadHomeHubs(forceRefresh)
    }

    fun selectSection(sectionKey: String?) {
        if (!store.uiStateHolder.value.enabledModules.plex) return
        store.plexController.selectSection(sectionKey)
    }

    fun loadSectionItems(sectionKey: String, limit: Int = 60, offset: Int = 0) {
        if (!store.uiStateHolder.value.enabledModules.plex) return
        store.plexController.loadSectionItems(sectionKey, limit, offset)
    }

    fun loadChildren(ratingKey: String) {
        if (!store.uiStateHolder.value.enabledModules.plex) return
        store.plexController.loadChildren(ratingKey)
    }

    fun openItemDetail(item: PlexMediaItem) {
        if (!store.uiStateHolder.value.enabledModules.plex) return
        store.plexController.openItemDetail(item)
    }

    fun dismissDetail() = store.plexController.dismissDetail()

    fun search(query: String) {
        if (!store.uiStateHolder.value.enabledModules.plex) return
        store.plexController.search(query)
    }

    @Throws(Exception::class)
    suspend fun setItemWatched(item: PlexMediaItem, watched: Boolean): Boolean =
        store.plexController.setItemWatched(item, watched)

    fun enqueueDownload(
        item: PlexMediaItem,
        mode: PlexDownloadMode = PlexDownloadMode.ORIGINAL,
        onSettled: () -> Unit = {},
    ) = store.singlePlayback.mediaPipelines.enqueuePlexDownload(item, mode, onSettled)

    @Throws(Exception::class)
    suspend fun upsertSmartRule(rule: PlexDownloadRuleEntity) = store.vodDownloadController.upsertPlexSmartRule(rule)

    @Throws(Exception::class)
    suspend fun deleteSmartRule(
        profileId: String = store.uiStateHolder.value.activeProfile.id,
        serverMachineId: String,
        seriesRatingKey: String,
    ) = store.vodDownloadController.deletePlexSmartRule(profileId, serverMachineId, seriesRatingKey)

    fun changeActivePlaybackMode(mode: PlexPlaybackMode) {
        val target = store.activeTarget as? ActivePlaybackTarget.PlexItemTarget ?: return
        val position = if (store.playbackEngine.hasSlot(0)) store.slot0HandleInternal().currentPositionMs() else null
        val titleMs = position?.takeIf { it >= 0L }?.let(store.singlePlayback::playerTitlePosition)
            ?: store.singlePlayback.rememberedNonLivePositionMs() ?: target.plan.partSpan?.startMs ?: 0L
        store.singlePlayback.mediaPipelines.planPlexPlayback(
            item = target.item, nextEpisode = target.nextEpisode, episodeQueue = target.episodeQueue,
            startOver = false, modeOverride = mode, overrideStartPositionMs = titleMs,
            selectedAudioStreamId = null, selectedSubtitleStreamId = null, replacingSession = target,
        )
    }

    fun openPlayback(
        item: PlexMediaItem,
        nextEpisode: PlexMediaItem? = null,
        episodeQueue: List<PlexMediaItem> = emptyList(),
        startOver: Boolean = false,
        modeOverride: PlexPlaybackMode? = null,
        overrideStartPositionMs: Long = PlaybackConstants.TIME_UNSET,
        selectedAudioStreamId: Long? = null,
        selectedSubtitleStreamId: Long? = null,
        automaticSubtitles: Boolean = false,
    ) = store.singlePlayback.mediaPipelines.openPlexPlayback(
        item, nextEpisode, episodeQueue, startOver, modeOverride,
        overrideStartPositionMs, selectedAudioStreamId, selectedSubtitleStreamId, automaticSubtitles,
    )
}
