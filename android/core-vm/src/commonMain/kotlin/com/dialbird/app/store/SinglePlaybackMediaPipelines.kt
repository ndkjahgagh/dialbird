package com.dialbird.app.store

import com.dialbird.app.ActivePlaybackState
import com.dialbird.app.ActiveSeriesEpisodeOption
import com.dialbird.app.DialbirdStore
import com.dialbird.app.DialbirdStoreKeys
import com.dialbird.app.MainUiState
import com.dialbird.app.NavSection
import com.dialbird.app.data.config.ParentalGate
import com.dialbird.app.data.config.PlexConfig
import com.dialbird.app.data.db.PlaybackProgressEntity
import com.dialbird.app.data.db.VodDownloadEntity
import com.dialbird.app.jellyfin.JellyfinClient
import com.dialbird.app.jellyfin.JellyfinItem
import com.dialbird.app.jellyfin.JellyfinPlayMethod
import com.dialbird.app.jellyfin.JellyfinPlaybackPlan
import com.dialbird.app.ActivePlaybackTarget
import com.dialbird.app.cast.CastConnectionState
import com.dialbird.app.player.api.ExternalSubtitleConfig
import com.dialbird.app.player.MediaTrackOption
import com.dialbird.app.player.PlaybackErrorCode
import com.dialbird.app.data.config.ResolvedPlaybackRequest
import com.dialbird.app.player.StreamFormat
import com.dialbird.app.player.VideoDecoderMode
import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.net.toParsedHttpUrlOrNull
import com.dialbird.app.plex.PlexClient
import com.dialbird.app.data.config.PlexDownloadMode
import com.dialbird.app.plex.PlexExternalSubtitle
import com.dialbird.app.plex.PlexForceDirectStreamRejectedException
import com.dialbird.app.plex.PlexMediaItem
import com.dialbird.app.plex.PlexMediaPart
import com.dialbird.app.PlexOwnership
import com.dialbird.app.data.config.PlexPlaybackMode
import com.dialbird.app.plex.PlexPlaybackPlan
import com.dialbird.app.data.config.PlexRouteTier
import com.dialbird.app.PlexTrackHandoff
import com.dialbird.app.PlexTrackMatcher
import com.dialbird.app.data.ingest.SyncRequests
import com.dialbird.app.localmedia.LocalMediaOpenRequest
import com.dialbird.app.player.ConversionEvidence
import com.dialbird.app.player.PlaybackRouteSummary
import com.dialbird.app.player.PlaybackRouteTier
import com.dialbird.app.vod.OfflineDownloadMetadataCodec
import com.dialbird.app.vod.OfflineSidecarCodec
import com.dialbird.app.vod.VodCatalogItem
import com.dialbird.app.vod.VodEpisodeItem
import com.dialbird.app.player.PlaybackConstants
import com.dialbird.app.player.PlaybackDiagnosticsClipboardFormatter
import com.dialbird.app.vm.OfflineDownloadPolicy
import com.dialbird.app.vm.PlexController
import com.dialbird.app.vm.ProfileController
import com.dialbird.app.vm.core.SynchronizedVmMap
import com.dialbird.app.vm.core.VmStringKey
import com.dialbird.app.vm.plex.PlexOfflineAlternateAvailableException
import com.dialbird.app.vm.plex.PlexOfflineAlternatePrompt
import com.dialbird.app.data.config.runSuspendCatching
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString

/**
 * On-demand media playback & download pipelines (IPTV VOD, Jellyfin, Plex, and Offline VOD)
 * routed through [SinglePlaybackCoordinator]'s unified transition and slot-0 launch helpers.
 *
 * Incorporates:
 * - `P1-14`: Preserves `videoDecoderOverride`, `preferExtAudio`, and `resumePlayback` on Jellyfin & Plex retries.
 * - `P1-15`: Uses `store.currentEngineConfig(itemId)` for IPTV VOD playback.
 * - `P1-16`: Preserves `PlaybackConstants.TIME_UNSET` across multi-part Plex `partSpan` local/title conversions.
 * - `P1-20`: Foreground guard + conditional `startWatchProgressTracker()` in `openOfflineDownloadInPlayer`,
 *   tracked download/timeline coroutines via `store.jobs`.
 * - `P3-04`: Unified slot-0 transition & launch delegation.
 * - `P3-11`: Dead `resolvePlexSmbPlaybackMetadata` / `PlexSmbPlaybackMetadata` / helpers removed.
 */
internal class SinglePlaybackMediaPipelines(
    private val store: DialbirdStore,
    private val playback: SinglePlaybackCoordinator,
) {
    private val plexDownloadResolveJobs = SynchronizedVmMap<String, Job>()

    internal data class AcceptedOfflineAlternateDecision(
        val downloadId: String,
        val partId: Long?,
        val resumePositionMs: Long,
        val startOver: Boolean,
    )

    private data class PendingPlexAlternateOpen(
        val item: PlexMediaItem,
        val nextEpisode: PlexMediaItem?,
        val episodeQueue: List<PlexMediaItem>,
        val startOver: Boolean,
        val modeOverride: PlexPlaybackMode?,
        val overrideStartPositionMs: Long,
        val selectedAudioStreamId: Long?,
        val selectedSubtitleStreamId: Long?,
        val replacingSession: ActivePlaybackTarget.PlexItemTarget?,
        val automaticSubtitles: Boolean,
        val exactPosition: Long?,
        val resumeAfterEnd: Boolean,
        val videoDecoderOverride: VideoDecoderMode?,
        val preferExtAudio: Boolean,
        val resumePlayback: Boolean?,
        val prompt: PlexOfflineAlternatePrompt,
    )

    private var pendingPlexAlternateOpen: PendingPlexAlternateOpen? = null

    fun confirmPlayPlexOfflineAlternate(startOver: Boolean? = null) {
        val pending = pendingPlexAlternateOpen ?: return
        pendingPlexAlternateOpen = null
        store.uiStateHolder.update { cur ->
            if (cur.pendingPlexOfflineAlternatePrompt == null) cur
            else cur.copy(pendingPlexOfflineAlternatePrompt = null)
        }
        val effectiveStartOver = startOver ?: pending.startOver
        val decision = AcceptedOfflineAlternateDecision(
            downloadId = pending.prompt.downloadedDownloadId,
            partId = pending.prompt.downloadedPartId,
            resumePositionMs = pending.prompt.downloadedResumePositionMs.coerceAtLeast(0L),
            startOver = effectiveStartOver,
        )
        openPlexOfflineAlternate(pending, decision)
    }

    private fun openPlexOfflineAlternate(
        pending: PendingPlexAlternateOpen,
        decision: AcceptedOfflineAlternateDecision,
    ) {
        planPlexPlayback(
            item = pending.item,
            nextEpisode = pending.nextEpisode,
            episodeQueue = pending.episodeQueue,
            startOver = decision.startOver,
            modeOverride = pending.modeOverride,
            overrideStartPositionMs = if (decision.startOver || decision.resumePositionMs <= 0L) {
                PlaybackConstants.TIME_UNSET
            } else {
                decision.resumePositionMs
            },
            selectedAudioStreamId = pending.selectedAudioStreamId,
            selectedSubtitleStreamId = pending.selectedSubtitleStreamId,
            replacingSession = pending.replacingSession,
            automaticSubtitles = pending.automaticSubtitles,
            exactPosition = pending.exactPosition,
            resumeAfterEnd = pending.resumeAfterEnd,
            videoDecoderOverride = pending.videoDecoderOverride,
            preferExtAudio = pending.preferExtAudio,
            resumePlayback = pending.resumePlayback,
            allowAlternateOfflineDownloadId = decision.downloadId,
            acceptedOfflineAlternate = decision,
        )
    }

    fun dismissPlexOfflineAlternatePrompt() {
        pendingPlexAlternateOpen = null
        store.uiStateHolder.update { cur ->
            if (cur.pendingPlexOfflineAlternatePrompt == null) cur
            else cur.copy(pendingPlexOfflineAlternatePrompt = null)
        }
    }

    private fun reportPlanningFailure(id: String, message: String) {
        store.uiStateHolder.update { state ->
            val player = state.singlePlayer
            if (!player.isSinglePlayerOpen || player.activeChannelId != id || !player.isBuffering) state
            else state.copy(singlePlayer = player.copy(
                isBuffering = false, errorMessage = message, errorCode = PlaybackErrorCode.UNAVAILABLE,
            ))
        }
        store.showToast(message)
    }

    fun selectOnDemandSource(sourceKey: String) {
        val st = store.uiStateHolder.value
        if (!st.showOnDemandTab) return
        store.uiStateHolder.update { it.copy(selectedOnDemandSourceKey = sourceKey) }
        when (sourceKey) {
            "plex" -> {
                if (st.enabledModules.plex && st.plex.isConfigured &&
                    (st.plex.sections.isEmpty() || store.plexController.plexHomeStale) &&
                    !st.plex.isLoadingHome
                ) {
                    store.plexController.loadHomeHubs(forceRefresh = false)
                }
            }
            "jellyfin" -> {
                if (st.enabledModules.jellyfin && st.jellyfin.isConfigured &&
                    (st.jellyfin.views.isEmpty() || store.jellyfin.jellyfinHomeStale) &&
                    !st.jellyfin.isLoadingHome
                ) {
                    store.loadJellyfinHome(forceRefresh = false)
                }
            }
            else -> if (st.enabledModules.iptvVod && st.iptvVodEnabled) store.vod.selectIptvVodSource(sourceKey)
        }
    }

    fun ensureOnDemandTabLoaded() {
        val st = store.uiStateHolder.value
        if (!st.showOnDemandTab) return
        val mods = st.enabledModules
        val desiredKey = st.selectedOnDemandSourceKey.takeIf { key ->
            (key == "plex" && mods.plex) ||
                (key == "jellyfin" && mods.jellyfin && st.jellyfin.isConfigured) ||
                (mods.iptvVod && st.iptvVodEnabled && st.vodCapableSources.any { it.id == key })
        } ?: when {
            mods.plex -> "plex"
            mods.jellyfin && st.jellyfin.isConfigured -> "jellyfin"
            mods.iptvVod && st.iptvVodEnabled -> st.vodCapableSources.firstOrNull()?.id.orEmpty()
            else -> ""
        }
        if (desiredKey.isEmpty()) return
        if (desiredKey != st.selectedOnDemandSourceKey) {
            store.uiStateHolder.update { it.copy(selectedOnDemandSourceKey = desiredKey) }
        }
        when (desiredKey) {
            "plex" -> {
                if (st.plex.isConfigured &&
                    (store.plexController.plexHomeStale || (st.plex.sections.isEmpty() && st.plex.hubs.isEmpty())) &&
                    !st.plex.isLoadingHome
                ) {
                    store.plexController.loadHomeHubs(forceRefresh = false)
                }
            }
            "jellyfin" -> {
                if ((store.jellyfin.jellyfinHomeStale || (st.jellyfin.views.isEmpty() && st.jellyfin.resumeItems.isEmpty() && st.jellyfin.latestItems.isEmpty())) &&
                    !st.jellyfin.isLoadingHome
                ) {
                    store.loadJellyfinHome(forceRefresh = false)
                }
            }
            else -> {
                val curVod = st.iptvVod
                if (curVod.selectedSourceId != desiredKey || (curVod.categories.isEmpty() && !curVod.isLoadingCategories)) {
                    store.vod.selectIptvVodSource(desiredKey)
                }
            }
        }
    }

    fun refreshActiveOnDemand() {
        val st = store.uiStateHolder.value
        if (!st.showOnDemandTab) return
        if (st.selectedOnDemandSourceKey == "plex" || (st.selectedOnDemandSourceKey.isEmpty() && st.enabledModules.plex)) {
            if (st.plex.isConfigured) store.plexController.loadHomeHubs(forceRefresh = true)
            return
        }
        if (st.selectedOnDemandSourceKey == "jellyfin" || (st.selectedOnDemandSourceKey.isEmpty() && st.enabledModules.jellyfin && st.jellyfin.isConfigured)) {
            if (st.enabledModules.jellyfin) {
                if (st.jellyfin.searchQuery.isNotBlank()) store.retryActiveJellyfinView()
                else store.loadJellyfinHome(forceRefresh = true)
            }
            return
        }
        val sourceId = st.iptvVod.selectedSourceId ?: st.vodCapableSources.firstOrNull()?.id ?: return
        val source = st.vodCapableSources.firstOrNull { it.id == sourceId } ?: return
        store.vod.clearSourceCache(sourceId)
        store.uiStateHolder.update { cur -> cur.copy(iptvVod = cur.iptvVod.copy(isLoadingCategories = true, errorMessage = null)) }
        store.vod.loadIptvVodCategoriesInternal(source, st.iptvVod.selectedKind, forceRefresh = true)
    }

    fun findResidentIptvVodMatch(st: MainUiState, itemId: String): Pair<VodCatalogItem, VodEpisodeItem?>? {
        val detail = st.iptvVod.selectedDetail
        if (detail != null) {
            if (detail.item.id == itemId || detail.item.savedItemId == itemId) return detail.item to null
            for (eps in detail.seasons.values) {
                val ep = eps.firstOrNull { it.id == itemId || it.savedItemId == itemId }
                if (ep != null) return detail.item to ep
            }
        }
        val listItem = st.iptvVod.items.firstOrNull { it.id == itemId || it.savedItemId == itemId }
        if (listItem != null) return listItem to null
        return null
    }

    // ==================== PARENTAL RATING & EPISODE ELIGIBILITY ====================

    fun jellyfinParentalRating(item: JellyfinItem, state: MainUiState): String {
        if (item.officialRating.isNotBlank()) return item.officialRating.trim()
        val seriesId = item.seriesId.trim()
        if (seriesId.isEmpty()) return ""
        val candidates = sequenceOf(state.jellyfin.selectedDetailItem).filterNotNull() +
            state.jellyfin.browseItems.asSequence() +
            state.jellyfin.resumeItems.asSequence() +
            state.jellyfin.nextUpItems.asSequence() +
            state.jellyfin.latestItems.asSequence()
        return ParentalGate.effectiveItemRating(
            item.officialRating,
            candidates.firstOrNull { it.id == seriesId && it.officialRating.isNotBlank() }?.officialRating,
        )
    }

    fun plexParentalRating(item: PlexMediaItem, state: MainUiState): String {
        if (item.contentRating.isNotBlank()) return item.contentRating.trim()
        val gpKey = item.grandparentRatingKey.trim()
        val pKey = item.parentRatingKey.trim()
        if (gpKey.isEmpty() && pKey.isEmpty()) return ""
        val candidates = sequenceOf(state.plex.detailItem).filterNotNull() +
            state.plex.detailChildren.asSequence() +
            state.plex.sectionItems.asSequence() +
            state.plex.searchResults.asSequence() +
            state.plex.hubs.asSequence().flatMap { it.items.asSequence() }
        return ParentalGate.effectiveItemRating(
            item.contentRating,
            candidates.firstOrNull { candidate ->
                val rk = candidate.ratingKey.trim()
                rk.isNotEmpty() &&
                    candidate.contentRating.isNotBlank() &&
                    (rk == gpKey || rk == pKey)
            }?.contentRating,
        )
    }

    fun iptvVodParentalRating(item: VodCatalogItem, state: MainUiState): String =
        ParentalGate.effectiveItemRating(
            item.rating,
            state.iptvVod.selectedDetail?.item
                ?.takeIf { it.id == item.id && it.rating.isNotBlank() }
                ?.rating
                ?: state.iptvVod.items.firstOrNull { it.id == item.id && it.rating.isNotBlank() }?.rating,
        )

    fun isJellyfinEpisodeAllowed(
        episode: JellyfinItem,
        fallbackViewName: String,
        state: MainUiState = store.uiStateHolder.value,
    ): Boolean {
        val effRules = ParentalGate.effectiveRules(state.parent, state.activeProfile)
        if (effRules.restricted && effRules.lockReplays) return false
        val viewName = episode.libraryViewName.ifBlank { fallbackViewName }
        val rating = jellyfinParentalRating(episode, state)
        return ParentalGate.allowsVodCategory(viewName, effRules, contentRating = rating) &&
            ParentalGate.allowsRating(rating, effRules) &&
            ProfileController.allowsVodCategory(viewName, state.activeProfile)
    }

    fun isPlexEpisodeAllowed(
        episode: PlexMediaItem,
        fallbackSectionTitle: String,
        state: MainUiState = store.uiStateHolder.value,
    ): Boolean {
        val effRules = ParentalGate.effectiveRules(state.parent, state.activeProfile)
        if (effRules.restricted && effRules.lockReplays) return false
        val sectionTitle = episode.librarySectionTitle.ifBlank { fallbackSectionTitle }
        val rating = plexParentalRating(episode, state)
        return ParentalGate.allowsVodCategory(sectionTitle, effRules, contentRating = rating) &&
            ParentalGate.allowsRating(rating, effRules) &&
            ProfileController.allowsVodCategory(sectionTitle, state.activeProfile)
    }

    fun isIptvVodItemAllowed(
        item: VodCatalogItem,
        state: MainUiState = store.uiStateHolder.value,
    ): Boolean {
        val effectiveCategory = store.resolveVodCategoryName(item, state)
        val effRules = ParentalGate.effectiveRules(state.parent, state.activeProfile)
        if (effRules.restricted && effRules.lockReplays) return false
        val rating = iptvVodParentalRating(item, state)
        return ParentalGate.allowsVodItem(effectiveCategory, effRules, contentRating = rating, isAdult = item.isAdult) &&
            ParentalGate.allowsRating(rating, effRules) &&
            ProfileController.allowsVodCategory(effectiveCategory, state.activeProfile)
    }

    // ==================== IPTV VOD PIPELINE ====================

    fun openIptvVodPlayback(
        item: VodCatalogItem,
        episode: VodEpisodeItem? = null,
        nextEpisode: VodEpisodeItem? = null,
        episodeQueue: List<VodEpisodeItem> = emptyList(),
        startOver: Boolean = false,
        overrideStartPositionMs: Long = PlaybackConstants.TIME_UNSET,
    ) {
        val st = store.uiStateHolder.value
        val effectiveCategory = store.resolveVodCategoryName(item, st)
        val effRules = ParentalGate.effectiveRules(st.parent, st.activeProfile)
        if (!st.enabledModules.iptvVod ||
            !st.iptvVodEnabled ||
            (effRules.restricted && effRules.lockReplays) ||
            !ParentalGate.allowsVodItem(effectiveCategory, effRules, isAdult = item.isAdult) ||
            !ParentalGate.allowsRating(item.rating, effRules) ||
            !ProfileController.allowsVodCategory(effectiveCategory, st.activeProfile)
        ) {
            store.selectSection(NavSection.SETTINGS)
            return
        }
        val normalizedItem = if (item.categoryName == effectiveCategory) item else item.copy(categoryName = effectiveCategory)
        val itemId = episode?.id ?: item.id
        val resumePosMs = when {
            startOver -> PlaybackConstants.TIME_UNSET
            overrideStartPositionMs != PlaybackConstants.TIME_UNSET && overrideStartPositionMs > 0L ->
                playback.applyRewindOnResume(overrideStartPositionMs)
            else -> playback.resolveResumablePositionMs(PlaybackProgressEntity.buildKey("iptv_vod", itemId))
                .takeIf { it != PlaybackConstants.TIME_UNSET }
                ?: playback.resolveResumablePositionMs(PlaybackProgressEntity.buildKey("vod", itemId))
        }
        val effectiveQueue = episodeQueue.ifEmpty {
            st.iptvVod.selectedDetail?.seasons?.entries?.sortedBy { it.key }?.flatMap { it.value }.orEmpty()
        }
        val resolvedNextEpisode = nextEpisode ?: if (effectiveQueue.isNotEmpty()) {
            val epIdx = effectiveQueue.indexOfFirst { it.id == itemId }
            if (epIdx >= 0) effectiveQueue.getOrNull(epIdx + 1) else null
        } else {
            null
        }
        val target = ActivePlaybackTarget.IptvVodItem(
            item = normalizedItem,
            episode = episode,
            nextEpisode = resolvedNextEpisode,
            episodeQueue = effectiveQueue,
        )
        if (playback.tryRouteToCast(target, resumePosMs)) return

        val adjacentEps = effectiveQueue.map { ep ->
            ActiveSeriesEpisodeOption(
                episodeId = ep.id,
                title = ep.title,
                seasonNumber = ep.seasonNumber,
                episodeNumber = ep.episodeNumber,
                isCurrent = ep.id == itemId,
            )
        }
        val displayTitle = episode?.let { "${item.title} · S${it.seasonNumber}E${it.episodeNumber}" } ?: item.title
        val subtitle = episode?.title?.takeIf { it.isNotBlank() && it != item.title } ?: item.categoryName
        playback.beginLocalTargetTransition(
            target = target,
            ownerProfileId = st.activeProfile.id,
        ) { cur ->
            cur.copy(
                guidePreviewChannelId = null,
                canReturnToMultiView = false,
                singlePlayer = ActivePlaybackState(
                    isSinglePlayerOpen = true,
                    title = displayTitle,
                    subtitle = subtitle,
                    activeChannelId = itemId,
                    activeSourceId = item.sourceId,
                    isLiveStream = false,
                    isCatchupPlayback = false,
                    isReplayPlayback = false,
                    isIptvVodPlayback = true,
                    hasNextEpisode = resolvedNextEpisode != null,
                    nextEpisodeTitle = resolvedNextEpisode?.let { "S${it.seasonNumber}E${it.episodeNumber} · ${it.title}" }.orEmpty(),
                    adjacentEpisodes = adjacentEps,
                    activeEpisodeId = episode?.id.orEmpty(),
                    isBuffering = true,
                    errorCode = PlaybackErrorCode.NONE,
                    playbackSpeed = 1.0f,
                    aspectMode = cur.singlePlayer.aspectMode,
                    audioGainPercent = store.settings.resolveEffectiveAudioGainPercent(itemId, cur),
                ),
            )
        }
        startIptvVodPlayback(
            target = target,
            preferExtAudio = false,
            forcedFormat = StreamFormat.AUTO,
            useBackupDns = false,
            resume = false,
            resumePlayback = true,
            initialStartPositionMs = resumePosMs,
        )
        store.uxPersonalization.launchIntroDbLookupIfEnabled(normalizedItem, episode)
    }

    fun iptvVodRequest(
        item: VodCatalogItem,
        episode: VodEpisodeItem? = null,
        useBackupDns: Boolean = false,
    ): ResolvedPlaybackRequest? = iptvVodRequestAtDnsIndex(
        item = item,
        episode = episode,
        backupDnsIndex = if (useBackupDns) 1 else 0,
    )

    fun iptvVodRequestAtDnsIndex(
        item: VodCatalogItem,
        episode: VodEpisodeItem? = null,
        backupDnsIndex: Int = 0,
    ): ResolvedPlaybackRequest? {
        val state = store.uiStateHolder.value
        val source = state.sources.firstOrNull { it.id == item.sourceId && it.enabled } ?: return null
        val secrets = playback.withPlaybackSecrets(source.id) { it } ?: return null
        val req = try {
            store.vod.getOrCreateIptvVodRepo().resolvePlaybackAtDnsIndex(
                source = source,
                secrets = secrets,
                item = item,
                episode = episode,
                globalDefaultUserAgent = state.defaultUserAgent,
                backupDnsIndex = backupDnsIndex,
            )
        } catch (c: CancellationException) {
            throw c
        } catch (_: Throwable) {
            return null
        }
        val chId = episode?.id ?: item.id
        return req.copy(
            quota = playback.quotaFor(state, source.id),
            preferredEngine = store.settings.resolveChannelPreferredEngine(chId, state),
        )
    }

    fun iptvVodRequestCandidates(
        item: VodCatalogItem,
        episode: VodEpisodeItem? = null,
        preferredDnsIndex: Int = 0,
    ): List<ResolvedPlaybackRequest> {
        val state = store.uiStateHolder.value
        val source = state.sources.firstOrNull { it.id == item.sourceId && it.enabled } ?: return emptyList()
        return playback.withPlaybackSecrets(source.id) { secrets ->
            val candCount = StreamUrlResolver.resolveXtreamBaseCandidates(secrets).size.coerceAtLeast(1)
            val seenUrls = HashSet<String>()
            val quota = playback.quotaFor(state, source.id)
            val chId = episode?.id ?: item.id
            val preferredEngine = store.settings.resolveChannelPreferredEngine(chId, state)
            playback.orderedDnsIndices(candCount, preferredDnsIndex).mapNotNull { dnsIdx ->
                val req = try {
                    store.vod.getOrCreateIptvVodRepo().resolvePlaybackAtDnsIndex(
                        source = source,
                        secrets = secrets,
                        item = item,
                        episode = episode,
                        globalDefaultUserAgent = state.defaultUserAgent,
                        backupDnsIndex = dnsIdx,
                    )
                } catch (c: CancellationException) {
                    throw c
                } catch (_: Throwable) {
                    return@mapNotNull null
                }
                if (req.url.isBlank() || !seenUrls.add(req.url)) null
                else req.copy(quota = quota, preferredEngine = preferredEngine)
            }
        }.orEmpty()
    }

    fun startIptvVodPlayback(
        target: ActivePlaybackTarget.IptvVodItem,
        preferExtAudio: Boolean,
        forcedFormat: StreamFormat,
        useBackupDns: Boolean,
        resume: Boolean = true,
        resumePlayback: Boolean? = null,
        initialStartPositionMs: Long = PlaybackConstants.TIME_UNSET,
        preserveTrackOverrides: Boolean = false,
    ) = startIptvVodPlaybackAtDnsIndex(
        target = target,
        preferExtAudio = preferExtAudio,
        forcedFormat = forcedFormat,
        backupDnsIndex = if (useBackupDns) 1 else 0,
        resume = resume,
        resumePlayback = resumePlayback,
        initialStartPositionMs = initialStartPositionMs,
        preserveTrackOverrides = preserveTrackOverrides,
    )

    fun startIptvVodPlaybackAtDnsIndex(
        target: ActivePlaybackTarget.IptvVodItem,
        preferExtAudio: Boolean,
        forcedFormat: StreamFormat,
        backupDnsIndex: Int,
        resume: Boolean = true,
        resumePlayback: Boolean? = null,
        initialStartPositionMs: Long = PlaybackConstants.TIME_UNSET,
        preserveTrackOverrides: Boolean = false,
    ) {
        if (!store.hostLifecycle.isHostForeground) return
        playback.singlePlayerBackupDnsIndex = backupDnsIndex
        val itemId = target.episode?.id ?: target.item.id
        val req = iptvVodRequestAtDnsIndex(target.item, target.episode, backupDnsIndex) ?: run {
            playback.stopStaleSlot0(itemId, isLive = false)
            store.uiStateHolder.update { cur ->
                cur.copy(
                    singlePlayer = cur.singlePlayer.copy(
                        isBuffering = false,
                        errorMessage = store.str(VmStringKey.ERR_SOURCE_CREDS_UNAVAILABLE),
                        errorCode = PlaybackErrorCode.UNAVAILABLE,
                    ),
                )
            }
            return
        }
        val prevState = store.slotState0Internal()?.takeIf { resume && !it.isLive && it.channelId == itemId }
        val prevPos = if (prevState != null && store.playbackEngine.hasSlot(0)) {
            store.slot0HandleInternal().currentPositionMs()?.takeIf { it > 0L }
        } else null
        val startPosition = prevPos ?: initialStartPositionMs
        val wantPlay = resumePlayback ?: prevState?.takeIf { it.hasMediaItem }?.playWhenReady ?: true
        // P1-15: Pass itemId into currentEngineConfig so per-item audio gain/decoder/engine overrides apply.
        playback.dispatchSlot0Open(
            request = req,
            channelId = itemId,
            isLive = false,
            forcedFormat = forcedFormat,
            playWhenReady = wantPlay,
            startPositionMs = startPosition,
            isVodReplay = true,
            bypassVodDiskCache = true,
            preserveTrackOverrides = preserveTrackOverrides,
            preferExtAudio = preferExtAudio,
            backupDnsAttempted = backupDnsIndex > 0,
            trackNonLiveProgress = true,
        )
    }

    fun canEnqueueIptvVodDownload(
        item: VodCatalogItem,
        episode: VodEpisodeItem? = null,
        showToastOnFailure: Boolean = false,
    ): Boolean {
        val st = store.uiStateHolder.value
        if (!st.enabledModules.iptvVod || !st.iptvVodEnabled) {
            if (showToastOnFailure) store.showToast(store.str(VmStringKey.ERR_MODULE_DISABLED, "IPTV VOD"))
            return false
        }
        val effectiveCategory = store.resolveVodCategoryName(item, st)
        val effectiveRating = iptvVodParentalRating(item, st)
        if (!OfflineDownloadPolicy.allowsEnqueue(effectiveCategory, effectiveRating, st, isAdult = item.isAdult)) {
            if (showToastOnFailure) store.showToast(store.str(VmStringKey.ERR_VOD_DOWNLOADS_PARENTAL))
            return false
        }
        val normalizedItem = if (item.categoryName == effectiveCategory && item.rating == effectiveRating) {
            item
        } else {
            item.copy(categoryName = effectiveCategory, rating = effectiveRating)
        }
        val req = iptvVodRequest(normalizedItem, episode)
        if (req == null || req.url.isBlank()) {
            if (showToastOnFailure) store.showToast(store.str(VmStringKey.ERR_SOURCE_CREDS_UNAVAILABLE))
            return false
        }
        return store.vodDownloadController.canEnqueueIptvVodDownload(
            item = normalizedItem,
            episode = episode,
            resolvedRequest = req,
            showToastOnFailure = showToastOnFailure,
        )
    }

    /**
     * T05: Validates IPTV VOD download eligibility (module, parental controls, credentials/URL,
     * writable storage, not already queued/completed) BEFORE closing active playback on a
     * 1-connection plan so failed/ineligible downloads never kill active viewing.
     */
    fun downloadActiveIptvVodItem(): Boolean {
        val target = store.activeTarget as? ActivePlaybackTarget.IptvVodItem ?: return false
        val st = store.uiStateHolder.value
        if (!st.enabledModules.iptvVod || !st.iptvVodEnabled) {
            store.showToast(store.str(VmStringKey.ERR_MODULE_DISABLED, "IPTV VOD"))
            return false
        }
        val item = target.item
        val episode = target.episode
        val effectiveCategory = store.resolveVodCategoryName(item, st)
        val effectiveRating = iptvVodParentalRating(item, st)
        if (!OfflineDownloadPolicy.allowsEnqueue(effectiveCategory, effectiveRating, st, isAdult = item.isAdult)) {
            store.showToast(store.str(VmStringKey.ERR_VOD_DOWNLOADS_PARENTAL))
            return false
        }
        val normalizedItem = if (item.categoryName == effectiveCategory && item.rating == effectiveRating) {
            item
        } else {
            item.copy(categoryName = effectiveCategory, rating = effectiveRating)
        }
        val req = iptvVodRequest(normalizedItem, episode)
        if (req == null || req.url.isBlank()) {
            store.showToast(store.str(VmStringKey.ERR_SOURCE_CREDS_UNAVAILABLE))
            return false
        }
        if (!store.vodDownloadController.canEnqueueIptvVodDownload(
                item = normalizedItem,
                episode = episode,
                resolvedRequest = req,
                showToastOnFailure = true,
            )
        ) {
            return false
        }
        val quota = playback.quotaFor(st, normalizedItem.sourceId)
        if (quota.limit <= 1) {
            playback.closeSinglePlayer(resumeGuidePreview = false)
        }
        return runCatching {
            store.vodDownloadController.enqueueIptvVodDownload(normalizedItem, episode, req).isNotBlank()
        }.getOrDefault(false)
    }

    fun enqueueIptvVodDownload(
        item: VodCatalogItem,
        episode: VodEpisodeItem? = null,
    ): String {
        val st = store.uiStateHolder.value
        if (!st.enabledModules.iptvVod || !st.iptvVodEnabled) return ""
        val effectiveCategory = store.resolveVodCategoryName(item, st)
        val effectiveRating = iptvVodParentalRating(item, st)
        if (!OfflineDownloadPolicy.allowsEnqueue(effectiveCategory, effectiveRating, st, isAdult = item.isAdult)) {
            store.showToast(store.str(VmStringKey.ERR_VOD_DOWNLOADS_PARENTAL))
            return ""
        }
        val normalizedItem = if (item.categoryName == effectiveCategory && item.rating == effectiveRating) {
            item
        } else {
            item.copy(categoryName = effectiveCategory, rating = effectiveRating)
        }
        val req = iptvVodRequest(normalizedItem, episode)
        if (req == null || req.url.isBlank()) {
            store.showToast(store.str(VmStringKey.ERR_SOURCE_CREDS_UNAVAILABLE))
            return ""
        }
        return store.vodDownloadController.enqueueIptvVodDownload(normalizedItem, episode, req)
    }

    // ==================== JELLYFIN PIPELINE ====================

    fun openJellyfinPlayback(
        item: JellyfinItem,
        nextEpisode: JellyfinItem? = null,
        episodeQueue: List<JellyfinItem> = emptyList(),
        startOver: Boolean = false,
        forceTranscode: Boolean = false,
        overrideStartPositionMs: Long = PlaybackConstants.TIME_UNSET,
    ) = openJellyfinPlaybackInternal(
        item = item,
        nextEpisode = nextEpisode,
        episodeQueue = episodeQueue,
        startOver = startOver,
        forceTranscode = forceTranscode,
        overrideStartPositionMs = overrideStartPositionMs,
        videoDecoderOverride = null,
        preferExtAudio = false,
        resumePlayback = true,
    )

    internal fun openJellyfinPlaybackInternal(
        item: JellyfinItem,
        nextEpisode: JellyfinItem? = null,
        episodeQueue: List<JellyfinItem> = emptyList(),
        startOver: Boolean = false,
        forceTranscode: Boolean = false,
        overrideStartPositionMs: Long = PlaybackConstants.TIME_UNSET,
        videoDecoderOverride: VideoDecoderMode? = null,
        preferExtAudio: Boolean = false,
        resumePlayback: Boolean = true,
    ) {
        val st = store.uiStateHolder.value
        val playbackOwnerProfileId = st.activeProfile.id
        val resolvedViewName = store.resolveJellyfinViewName(item, st)
        val effRules = ParentalGate.effectiveRules(st.parent, st.activeProfile)
        val initialRating = jellyfinParentalRating(item, st)
        if (!st.enabledModules.jellyfin ||
            !st.jellyfin.isConfigured ||
            (effRules.restricted && effRules.lockReplays) ||
            !ParentalGate.allowsVodCategory(resolvedViewName, effRules) ||
            !ParentalGate.allowsRating(initialRating, effRules) ||
            !ProfileController.allowsVodCategory(resolvedViewName, st.activeProfile)
        ) {
            store.selectSection(NavSection.SETTINGS)
            return
        }
        val normalizedItem = if (item.libraryViewName == resolvedViewName && item.officialRating == initialRating) {
            item
        } else {
            item.copy(
                libraryViewName = resolvedViewName,
                officialRating = if (item.officialRating.isBlank()) initialRating else item.officialRating,
            )
        }
        store.jellyfin.jellyfinPlaybackPlanJob?.cancel()
        store.jellyfin.cancelPendingEpisodeQueue()
        store.jellyfin.jellyfinBackgroundResumePosMs = PlaybackConstants.TIME_UNSET
        val planGen = store.jellyfin.jellyfinPlaybackPlanGen.incrementAndGet()
        val sessionGen = store.jellyfin.jellyfinSessionGen.get()
        val client = store.jellyfin.getOrCreateJellyfinClient()
        val initialQueue = episodeQueue.ifEmpty { st.jellyfin.detailEpisodes }.map { ep ->
            if (ep.libraryViewName.isBlank() && resolvedViewName.isNotBlank()) ep.copy(libraryViewName = resolvedViewName) else ep
        }
        val ffmpegOk = store.playbackEngine.supportsJellyfinFfmpegAudio()
        fun isStillAllowed(state: MainUiState): Boolean {
            val rules = ParentalGate.effectiveRules(state.parent, state.activeProfile)
            return store.jellyfin.jellyfinSessionGen.get() == sessionGen &&
                state.activeProfile.id == playbackOwnerProfileId &&
                state.enabledModules.jellyfin &&
                state.jellyfin.isConfigured &&
                !(rules.restricted && rules.lockReplays) &&
                ParentalGate.allowsVodCategory(resolvedViewName, rules) &&
                ParentalGate.allowsRating(jellyfinParentalRating(normalizedItem, state), rules) &&
                ProfileController.allowsVodCategory(resolvedViewName, state.activeProfile)
        }
        store.jellyfin.jellyfinPlaybackPlanJob = store.jellyfin.playbackPlanScope.launch {
            val cfg = withContext(store.ioDispatcher) { store.jellyfinSecretStore.getJellyfinConfig() }
            if (!cfg.isConfigured || store.jellyfin.jellyfinSessionGen.get() != sessionGen) return@launch
            var resolvedQueue = initialQueue
            // Not a child of this job: the local transition below cancels it, and the list may land later.
            val seasonFetch: Deferred<List<JellyfinItem>>? =
                if (initialQueue.isEmpty() && normalizedItem.type.equals("Episode", true) && normalizedItem.seriesId.isNotBlank()) {
                    store.jellyfin.playbackPlanScope.async(store.ioDispatcher) {
                        runSuspendCatching {
                            SyncRequests.run {
                                client.fetchEpisodesAsync(cfg, normalizedItem.seriesId, normalizedItem.seasonId, store.jellyfin.jellyfinDeviceName())
                            }.map { ep ->
                                if (ep.libraryViewName.isBlank() && resolvedViewName.isNotBlank()) ep.copy(libraryViewName = resolvedViewName) else ep
                            }
                        }.getOrDefault(emptyList())
                    }
                } else {
                    null
                }
            var seasonFetchHandedOff = false
            var unopenedPlan: JellyfinPlaybackPlan? = null
            try {
                var resolvedNextEpisode = nextEpisode?.let { ne ->
                    if (ne.libraryViewName.isBlank() && resolvedViewName.isNotBlank()) ne.copy(libraryViewName = resolvedViewName) else ne
                }
                val planResult = withContext(store.ioDispatcher) {
                    runSuspendCatching {
                        val caps = store.storePlatform.deviceCapabilities()
                        SyncRequests.run {
                            client.fetchPlaybackPlanAsync(
                                config = cfg,
                                itemId = normalizedItem.id,
                                forceTranscode = forceTranscode,
                                deviceName = store.jellyfin.jellyfinDeviceName(),
                                deviceCapabilities = caps,
                                ffmpegAudioAvailable = ffmpegOk,
                            )
                        }.also { unopenedPlan = it }
                    }
                }
                // A receiver gets its target once, so Cast waits for the list. Local playback does not.
                if (seasonFetch != null && planResult.isSuccess &&
                    (seasonFetch.isCompleted || store.uiStateHolder.value.cast.isConnectingOrConnected)
                ) {
                    resolvedQueue = seasonFetch.await()
                }
                val curState = store.uiStateHolder.value
                if (store.jellyfin.jellyfinPlaybackPlanGen.get() != planGen || !isStillAllowed(curState)) return@launch
                val allowedQueue = resolvedQueue.filter { ep ->
                    isJellyfinEpisodeAllowed(ep, resolvedViewName, curState)
                }
                resolvedNextEpisode = resolvedNextEpisode?.takeIf { ne ->
                    isJellyfinEpisodeAllowed(ne, resolvedViewName, curState)
                } ?: episodeAfter(allowedQueue, normalizedItem.id)
                val plan = planResult.getOrElse { err ->
                    if (err is CancellationException) throw err
                    val safeErr = err.message?.let(PlaybackDiagnosticsClipboardFormatter::scrubEndpointsAndCredentials)
                        ?.takeIf { it.isNotBlank() }
                        ?: store.str(VmStringKey.JELLYFIN_ERR_PLAYBACK_FAILED)
                    reportPlanningFailure(item.id, safeErr)
                    return@launch
                }
                val useTranscode = (forceTranscode ||
                    plan.playMethod == JellyfinPlayMethod.TRANSCODE ||
                    (!plan.supportsDirectPlay && plan.playMethod != JellyfinPlayMethod.DIRECT_STREAM)) &&
                    plan.transcodeHlsUrl != null
                val target = ActivePlaybackTarget.JellyfinItemTarget(
                    item = normalizedItem,
                    plan = plan,
                    usingTranscode = useTranscode,
                    nextEpisode = resolvedNextEpisode,
                    episodeQueue = allowedQueue,
                )
                val resumePosMs = when {
                    startOver -> PlaybackConstants.TIME_UNSET
                    overrideStartPositionMs != PlaybackConstants.TIME_UNSET && overrideStartPositionMs > 0L ->
                        playback.applyRewindOnResume(overrideStartPositionMs)
                    item.resumePositionMs >= 5_000L && (item.durationMs <= 0L || !playback.hasReachedWatchedThreshold(item.resumePositionMs, item.durationMs)) ->
                        playback.applyRewindOnResume(item.resumePositionMs)
                    else -> PlaybackConstants.TIME_UNSET
                }
                if (playback.tryRouteToCast(target, resumePosMs)) {
                    unopenedPlan = null
                    return@launch
                }
                if (!store.hostLifecycle.isHostForeground) return@launch

                val adjacentEps = jellyfinEpisodeOptions(allowedQueue, item.id)
                val epPrefix = if (item.seasonNumber != null && item.episodeNumber != null) {
                    "S${item.seasonNumber}E${item.episodeNumber} · "
                } else ""
                val title = if (item.seriesName.isNotBlank()) "${item.seriesName}: $epPrefix${item.name}" else item.name
                unopenedPlan = null
                playback.beginLocalTargetTransition(
                    target = target,
                    ownerProfileId = playbackOwnerProfileId,
                ) { cur ->
                    cur.copy(
                        guidePreviewChannelId = null,
                        canReturnToMultiView = false,
                        singlePlayer = ActivePlaybackState(
                            isSinglePlayerOpen = true,
                            title = title,
                            subtitle = cur.jellyfin.serverName.ifBlank { store.str(VmStringKey.JELLYFIN_LABEL) },
                            activeChannelId = item.id,
                            activeSourceId = "jellyfin",
                            isLiveStream = false,
                            isCatchupPlayback = false,
                            isReplayPlayback = false,
                            isJellyfinPlayback = true,
                            isJellyfinTranscoding = useTranscode,
                            hasNextEpisode = resolvedNextEpisode != null,
                            nextEpisodeTitle = resolvedNextEpisode?.name.orEmpty(),
                            adjacentEpisodes = adjacentEps,
                            activeEpisodeId = if (allowedQueue.isNotEmpty()) item.id else "",
                            isBuffering = true,
                            isPaused = !resumePlayback,
                            errorCode = PlaybackErrorCode.NONE,
                            playbackSpeed = 1.0f,
                            videoDecoderOverride = videoDecoderOverride,
                            aspectMode = cur.singlePlayer.aspectMode,
                            audioGainPercent = store.settings.resolveEffectiveAudioGainPercent(item.id, cur),
                        ),
                    )
                }
                startJellyfinSlotPlayback(
                    target = target,
                    preferExtAudio = preferExtAudio,
                    initialStartPositionMs = resumePosMs,
                    resumePlayback = resumePlayback,
                )
                if (seasonFetch != null && resolvedQueue.isEmpty()) {
                    seasonFetchHandedOff = true
                    store.jellyfin.jellyfinEpisodeQueueJob = store.jellyfin.playbackPlanScope.launch {
                        try {
                            val seasonEps = seasonFetch.await()
                            val state = store.uiStateHolder.value
                            if (isStillAllowed(state)) {
                                attachJellyfinEpisodeQueue(
                                    itemId = normalizedItem.id,
                                    queue = seasonEps.filter { ep -> isJellyfinEpisodeAllowed(ep, resolvedViewName, state) },
                                )
                            }
                        } finally {
                            seasonFetch.cancel()
                        }
                    }
                }
            } finally {
                if (!seasonFetchHandedOff) seasonFetch?.cancel()
                unopenedPlan?.let(store.jellyfin::discardPlaybackPlan)
            }
        }
    }

    private fun episodeAfter(queue: List<JellyfinItem>, itemId: String): JellyfinItem? {
        val idx = queue.indexOfFirst { it.id == itemId }
        return if (idx >= 0) queue.getOrNull(idx + 1) else null
    }

    private fun jellyfinEpisodeOptions(queue: List<JellyfinItem>, currentId: String): List<ActiveSeriesEpisodeOption> =
        queue.map { ep ->
            ActiveSeriesEpisodeOption(
                episodeId = ep.id,
                title = ep.name,
                seasonNumber = ep.seasonNumber ?: 0,
                episodeNumber = ep.episodeNumber ?: 0,
                isCurrent = ep.id == currentId,
            )
        }

    /** Adds a season list that landed after [itemId] started, on this device or on a receiver it moved to. */
    private fun attachJellyfinEpisodeQueue(itemId: String, queue: List<JellyfinItem>) {
        if (queue.isEmpty()) return
        val targets = listOf(store.activeTarget, store.castBridge.activeCastTarget, store.castBridge.pendingCastTarget)
            .filterIsInstance<ActivePlaybackTarget.JellyfinItemTarget>()
            .filter { it.item.id == itemId && it.episodeQueue.isEmpty() }
        if (targets.isEmpty()) return
        for (target in targets) {
            target.episodeQueue = queue
            if (target.nextEpisode == null) target.nextEpisode = episodeAfter(queue, itemId)
        }
        val next = targets.first().nextEpisode
        store.uiStateHolder.update { cur ->
            val player = cur.singlePlayer
            if (!player.isSinglePlayerOpen || !player.isJellyfinPlayback || player.activeChannelId != itemId) {
                cur
            } else {
                cur.copy(
                    singlePlayer = player.copy(
                        hasNextEpisode = next != null,
                        nextEpisodeTitle = next?.name.orEmpty(),
                        adjacentEpisodes = if (cur.cast.isConnected) player.adjacentEpisodes else jellyfinEpisodeOptions(queue, itemId),
                        activeEpisodeId = if (cur.cast.isConnected) player.activeEpisodeId else itemId,
                    ),
                )
            }
        }
    }

    fun buildJellyfinPlaybackRequest(plan: JellyfinPlaybackPlan, usingTranscode: Boolean): ResolvedPlaybackRequest {
        val url = plan.effectiveStreamUrl(forceTranscode = usingTranscode)
        val headers = if (plan.authHeaderValue.isNotBlank()) mapOf("Authorization" to plan.authHeaderValue) else emptyMap()
        return ResolvedPlaybackRequest(
            url = url,
            userAgent = StreamUrlResolver.DEFAULT_USER_AGENT,
            headers = headers,
            allowPrivateLan = plan.allowPrivateLan,
            preferredEngine = store.settings.resolveChannelPreferredEngine(plan.itemId, store.uiStateHolder.value),
        )
    }

    fun buildJellyfinCastRequest(target: ActivePlaybackTarget.JellyfinItemTarget): ResolvedPlaybackRequest? {
        val cfg = store.jellyfinSecretStore.getJellyfinConfig()
        if (!cfg.isConfigured) return null
        val baseUrl = target.plan.effectiveStreamUrl(forceTranscode = target.usingTranscode)
        val parsed = baseUrl.toParsedHttpUrlOrNull() ?: return null
        val authHeader = target.plan.authHeaderValue.trim()
        if (authHeader.isEmpty()) return null
        val isTranscodeHls = target.usingTranscode || baseUrl.contains(".m3u8", ignoreCase = true)
        val castUrl = if (isTranscodeHls) {
            // M147: Jellyfin DynamicHlsController requires auth on transcoded HLS manifests, and
            // Chromecast Default Media Receiver cannot send custom headers. Attach api_key only when
            // transport security permits (HTTPS, private LAN, or strict HTTPS disabled).
            val canAttachQueryToken = parsed.scheme.equals("https", ignoreCase = true) ||
                target.plan.allowPrivateLan ||
                !store.uiStateHolder.value.strictHttpsCredentials
            if (!canAttachQueryToken || cfg.accessToken.isBlank()) return null
            parsed.newBuilder()
                .removeAllQueryParameters("api_key")
                .addQueryParameter("api_key", cfg.accessToken)
                .build()
                .toString()
        } else {
            parsed.newBuilder().removeAllQueryParameters("api_key").build().toString()
        }
        val headers = mapOf("Authorization" to authHeader)
        return ResolvedPlaybackRequest(
            url = castUrl,
            userAgent = StreamUrlResolver.DEFAULT_USER_AGENT,
            headers = headers,
            allowPrivateLan = target.plan.allowPrivateLan,
        )
    }

    fun startJellyfinSlotPlayback(
        target: ActivePlaybackTarget.JellyfinItemTarget,
        preferExtAudio: Boolean,
        initialStartPositionMs: Long,
        resumePlayback: Boolean = true,
        preserveTrackOverrides: Boolean = false,
    ) {
        if (!store.hostLifecycle.isHostForeground) {
            store.jellyfin.discardPlaybackPlan(target.plan)
            return
        }
        val req = buildJellyfinPlaybackRequest(target.plan, target.usingTranscode)
        val extSubs = target.plan.externalSubtitles.map { sub ->
            ExternalSubtitleConfig(
                url = sub.deliveryUrl,
                mimeType = sub.mimeType,
                language = sub.language,
                label = sub.displayTitle,
                isDefault = sub.isDefault,
                isForced = sub.isForced,
            )
        }
        val fmt = if (target.usingTranscode && !target.plan.transcodeHlsUrl.isNullOrBlank()) StreamFormat.HLS else StreamFormat.AUTO
        playback.dispatchSlot0Open(
            request = req,
            channelId = target.item.id,
            isLive = false,
            forcedFormat = fmt,
            playWhenReady = resumePlayback,
            startPositionMs = initialStartPositionMs,
            isVodReplay = false,
            bypassVodDiskCache = true,
            preserveTrackOverrides = preserveTrackOverrides,
            preferExtAudio = preferExtAudio,
            externalSubtitles = extSubs,
            trackNonLiveProgress = false,
        )
        val effectiveEvidence = if (!target.usingTranscode) {
            ConversionEvidence.SERVER_DECLARED_COPY
        } else {
            target.plan.conversionEvidence
        }
        val requestedMethod = if (target.usingTranscode) "TRANSCODE" else target.plan.playMethod.name
        val serverDeclaredMethod = when (effectiveEvidence) {
            ConversionEvidence.SERVER_DECLARED_TRANSCODE -> "TRANSCODE"
            ConversionEvidence.SERVER_DECLARED_COPY -> target.plan.playMethod.name
            else -> ""
        }
        val confirmedMethod = when (effectiveEvidence) {
            ConversionEvidence.SERVER_DECLARED_TRANSCODE -> "TRANSCODE"
            ConversionEvidence.SERVER_DECLARED_COPY -> "DIRECT_PLAY"
            else -> ""
        }
        val requestedVideoCodec = if (target.usingTranscode) {
            target.plan.transcodeHlsUrl
                ?.toParsedHttpUrlOrNull()
                ?.let { url -> url.queryParameter("VideoCodec") ?: url.queryParameter("videoCodec") }
                ?.trim()
                ?.takeUnless { it.equals("copy", ignoreCase = true) }
                .orEmpty()
        } else {
            ""
        }
        val tuneTiming = if (store.playbackEngine.hasSlot(0)) {
            store.slot0HandleInternal().tuneTimingBreakdown()
        } else {
            null
        }
        playback.publishRouteSummary(
            PlaybackRouteSummary(
                sessionId = target.plan.playSessionId.ifBlank { target.item.id },
                selectionRevision = playback.currentSelectionRevision(),
                providerKind = "JELLYFIN",
                routeTier = if (target.plan.allowPrivateLan) PlaybackRouteTier.LAN_HTTP else PlaybackRouteTier.WAN,
                requestedMethod = requestedMethod,
                confirmedMethod = confirmedMethod,
                serverDeclaredMethod = serverDeclaredMethod,
                requestedVideoCodec = requestedVideoCodec,
                conversionReason = if (target.usingTranscode) "video_transcode" else "",
                conversionEvidence = effectiveEvidence,
                tuneTiming = tuneTiming,
            ),
        )
        store.jellyfin.loadMediaSegmentsForPlayback(target.item.id)
        store.jellyfin.loadSeekMetadataForPlayback(target)
        store.jellyfin.reportPlaybackStart(target, initialStartPositionMs)
        store.jellyfin.recordSessionStartPosition(target.plan.playSessionId, initialStartPositionMs)
        store.jellyfin.startJellyfinProgressHeartbeat(target)
    }

    fun stopActiveJellyfinSessionIfNeeded(
        target: ActivePlaybackTarget? = store.activeTarget,
        posMs: Long? = null,
        isPaused: Boolean = true,
    ) = store.jellyfin.stopActiveJellyfinSessionIfNeeded(target, posMs, isPaused)

    fun reportJellyfinProgressAsync(
        plan: JellyfinPlaybackPlan,
        positionMs: Long,
        isPaused: Boolean,
        isTranscoding: Boolean,
        stopped: Boolean,
    ) = store.jellyfin.reportJellyfinProgressAsync(plan, positionMs, isPaused, isTranscoding, stopped)

    fun enqueueJellyfinDownload(item: JellyfinItem) {
        val st = store.uiStateHolder.value
        val resolvedViewName = store.resolveJellyfinViewName(item, st)
        val initialRating = jellyfinParentalRating(item, st)
        if (!st.enabledModules.jellyfin ||
            !st.jellyfin.isConfigured ||
            !OfflineDownloadPolicy.allowsEnqueue(resolvedViewName, initialRating, st)
        ) {
            return store.selectSection(NavSection.SETTINGS)
        }
        val normalizedItem = if (item.libraryViewName == resolvedViewName && item.officialRating == initialRating) {
            item
        } else {
            item.copy(
                libraryViewName = resolvedViewName,
                officialRating = if (item.officialRating.isBlank()) initialRating else item.officialRating,
            )
        }
        val initialProfileId = st.activeProfile.id
        val initialSession = store.jellyfin.jellyfinSessionGen.get()
        val initialServer = OfflineDownloadMetadataCodec.canonicalizeServerUrl(st.jellyfin.serverUrl)
        val initialUser = st.jellyfin.userId.trim()
        val client = store.jellyfin.getOrCreateJellyfinClient()
        // P1-20: Track enqueue resolution job in CompositeJobRegistry so teardown cancels it cleanly.
        store.jobs.launchTracked(store.parentScope) {
            data class ResolvedJellyfinDownload(
                val streamUrl: String,
                val headers: Map<String, String>,
                val allowPrivateLan: Boolean,
                val containerExt: String,
                val subtitleSidecarsJson: String,
                val markersJson: String,
                val serverId: String,
            )
            val resolved = withContext(store.ioDispatcher) {
                runSuspendCatching {
                    val cfg = store.jellyfinSecretStore.getJellyfinConfig()
                    if (!cfg.isConfigured || store.jellyfin.jellyfinSessionGen.get() != initialSession ||
                        OfflineDownloadMetadataCodec.canonicalizeServerUrl(cfg.serverUrl) != initialServer ||
                        !cfg.userId.trim().equals(initialUser, ignoreCase = true)
                    ) return@runSuspendCatching null
                    val devName = store.jellyfin.jellyfinDeviceName()
                    val plan = SyncRequests.run {
                        client.fetchPlaybackPlanAsync(
                            config = cfg,
                            itemId = normalizedItem.id,
                            forceTranscode = false,
                            deviceName = devName,
                            deviceCapabilities = store.storePlatform.deviceCapabilities(),
                            ffmpegAudioAvailable = store.playbackEngine.supportsJellyfinFfmpegAudio(),
                        )
                    }
                    val headers = if (plan.authHeaderValue.isNotBlank()) {
                        mapOf("Authorization" to plan.authHeaderValue)
                    } else {
                        emptyMap()
                    }
                    val segments = runSuspendCatching {
                        SyncRequests.run { client.fetchMediaSegments(cfg, normalizedItem.id, devName) }
                    }.getOrDefault(emptyList())
                    val activeSelectedSubIdx = (store.activeTarget as? ActivePlaybackTarget.JellyfinItemTarget)
                        ?.takeIf { it.item.id == normalizedItem.id }
                        ?.plan
                        ?.selectedSubtitleStreamIndex
                        ?.takeIf { it >= 0 }
                    val selectedSubIndices = setOfNotNull(
                        plan.selectedSubtitleStreamIndex?.takeIf { it >= 0 },
                        activeSelectedSubIdx,
                    )
                    val sidecarsJson = OfflineSidecarCodec.encodeJellyfinSubtitles(
                        subtitles = plan.externalSubtitles,
                        selectedStreamIndices = selectedSubIndices,
                    )
                    val markersJson = OfflineSidecarCodec.encodeJellyfinMarkers(segments)
                    store.jellyfin.discardPlaybackPlan(plan)
                    ResolvedJellyfinDownload(
                        streamUrl = plan.directPlayUrl,
                        headers = headers,
                        allowPrivateLan = plan.allowPrivateLan,
                        containerExt = plan.container.ifBlank { "mp4" },
                        subtitleSidecarsJson = sidecarsJson,
                        markersJson = markersJson,
                        serverId = cfg.serverId.trim(),
                    )
                }.getOrNull()
            }
            if (resolved == null || resolved.streamUrl.isBlank()) {
                store.showToast(store.str(VmStringKey.JELLYFIN_ERR_PLAYBACK_FAILED))
                return@launchTracked
            }
            val curState = store.uiStateHolder.value
            val curEffRules = ParentalGate.effectiveRules(curState.parent, curState.activeProfile)
            val curViewName = store.resolveJellyfinViewName(normalizedItem, curState)
            val curRating = jellyfinParentalRating(normalizedItem, curState)
            if (store.jellyfin.jellyfinSessionGen.get() != initialSession ||
                OfflineDownloadMetadataCodec.canonicalizeServerUrl(curState.jellyfin.serverUrl) != initialServer ||
                !curState.jellyfin.userId.trim().equals(initialUser, ignoreCase = true) ||
                !curState.enabledModules.jellyfin ||
                !curState.jellyfin.isConfigured ||
                curState.activeProfile.id != initialProfileId ||
                (curEffRules.restricted && curEffRules.lockReplays) ||
                !ParentalGate.allowsVodCategory(curViewName, curEffRules) ||
                !ParentalGate.allowsRating(curRating, curEffRules) ||
                !ProfileController.allowsVodCategory(curViewName, curState.activeProfile)
            ) {
                return@launchTracked
            }
            val posterUrl = if (curState.jellyfin.serverUrl.isNotBlank()) {
                JellyfinClient.buildItemImageUrl(
                    serverUrl = curState.jellyfin.serverUrl,
                    itemId = normalizedItem.primaryImageItemId.ifBlank { normalizedItem.id },
                    imageType = normalizedItem.primaryImageType.ifBlank { "Primary" },
                    tag = normalizedItem.primaryImageTag,
                )
            } else {
                ""
            }
            val itemForEnqueue = if (normalizedItem.libraryViewName == curViewName && normalizedItem.officialRating == curRating) {
                normalizedItem
            } else {
                normalizedItem.copy(libraryViewName = curViewName, officialRating = curRating)
            }
            store.vodDownloadController.enqueueJellyfinDownload(
                item = itemForEnqueue,
                streamUrl = resolved.streamUrl,
                authHeaders = resolved.headers,
                allowPrivateLan = resolved.allowPrivateLan,
                posterUrl = posterUrl,
                containerExt = resolved.containerExt,
                subtitleSidecarsJson = resolved.subtitleSidecarsJson,
                markersJson = resolved.markersJson,
                posterHeaders = resolved.headers,
                jellyfinServerId = resolved.serverId,
            )
        }
    }

    // ==================== PLEX PIPELINE ====================

    fun cancelPendingPlexDownloadResolveJobs() {
        for (job in plexDownloadResolveJobs.snapshot().values) {
            job.cancel()
        }
        plexDownloadResolveJobs.clear()
    }

    /** [onSettled] runs exactly once, on any thread, when planning ends for any reason, including refusal. */
    fun enqueuePlexDownload(
        item: PlexMediaItem,
        mode: PlexDownloadMode = PlexDownloadMode.ORIGINAL,
        onSettled: () -> Unit = {},
    ) {
        val st = store.uiStateHolder.value
        val effRules = ParentalGate.effectiveRules(st.parent, st.activeProfile)
        val preFlightRating = plexParentalRating(item, st).ifBlank { effRules.maxRating.orEmpty() }
        if (!st.enabledModules.plex ||
            st.plex.homeSessionLocked ||
            !OfflineDownloadPolicy.allowsEnqueue(item.librarySectionTitle, preFlightRating, st)
        ) {
            store.selectSection(NavSection.SETTINGS)
            onSettled()
            return
        }
        val initialProfileId = st.activeProfile.id
        val initialServerMachineId = st.plex.serverMachineId.trim()
        val initialHomeUserUuid = st.plex.activeHomeUserUuid.trim()
        val initialCredGen = store.plexController.plexCredentialGen.get()
        val jobKey = item.ratingKey.ifBlank { item.key }
        val job = store.parentScope.launch(start = CoroutineStart.LAZY) {
            val self = coroutineContext[Job]
            try {
                val planResult = withContext(store.ioDispatcher) {
                    runSuspendCatching {
                        store.plexController.planPlayback(
                            deviceCapabilities = store.storePlatform.deviceCapabilities(),
                            ffmpegAudioAvailable = store.playbackEngine.supportsJellyfinFfmpegAudio(),
                            item = item,
                            part = item.primaryPart,
                            modeOverride = if (mode != PlexDownloadMode.ORIGINAL) {
                                PlexPlaybackMode.CONTROLLED_TRANSCODE
                            } else {
                                PlexPlaybackMode.FORCE_DIRECT_PLAY
                            },
                            registerActiveSession = false,
                            ignoreOffline = true,
                        )
                    }
                }
                val (resolvedItem, plan) = planResult.getOrElse { err ->
                    if (err is CancellationException) throw err
                    val safeErr = err.message?.let(PlaybackDiagnosticsClipboardFormatter::scrubEndpointsAndCredentials)
                        ?.takeIf { it.isNotBlank() }
                        ?: store.str(VmStringKey.PLEX_ERR_PLAYBACK_FAILED)
                    store.showToast(safeErr)
                    return@launch
                }
                val cfg = withContext(store.ioDispatcher) { runCatching { store.plexSecretStore.getPlexConfig() }.getOrDefault(PlexConfig()) }
                val curState = store.uiStateHolder.value
                val effectiveSection = resolvedItem.librarySectionTitle.ifBlank { item.librarySectionTitle }
                val effectiveRating = ParentalGate.effectiveItemRating(
                    resolvedItem.contentRating.ifBlank { item.contentRating },
                    plexParentalRating(resolvedItem, curState).ifBlank { plexParentalRating(item, curState) },
                )
                if (!curState.enabledModules.plex ||
                    store.plexController.plexCredentialGen.get() != initialCredGen ||
                    curState.plex.homeSessionLocked ||
                    curState.activeProfile.id != initialProfileId ||
                    curState.plex.serverMachineId.trim() != initialServerMachineId ||
                    !curState.plex.activeHomeUserUuid.trim().equals(initialHomeUserUuid, ignoreCase = true) ||
                    !OfflineDownloadPolicy.allowsEnqueue(effectiveSection, effectiveRating, curState)
                ) {
                    return@launch
                }
                // M84: Refuse partial 1-of-N downloads for multi-part split Plex movies so they never replace full online playback.
                val partCount = resolvedItem.primaryMedia?.parts?.size ?: item.primaryMedia?.parts?.size ?: 0
                if (partCount > 1) {
                    store.showToast(store.str(VmStringKey.VOD_ERR_LOAD_FAILED))
                    return@launch
                }
                val originalPart = resolvedItem.primaryPart
                val request = if (mode == PlexDownloadMode.ORIGINAL) {
                    val httpUrl = if (plan.apiBaseUrl.isNotBlank() && originalPart != null && originalPart.key.isNotBlank()) {
                        PlexClient.buildDirectFileUrl(plan.apiBaseUrl, originalPart.key, plan.token, download = true)
                    } else {
                        plan.fallbackUrl?.takeIf { it.isNotBlank() } ?: plan.primaryUrl
                    }
                    // The URL is also stored as the row's server reference. An SMB route is not one.
                    if (!httpUrl.startsWith("http://", ignoreCase = true) && !httpUrl.startsWith("https://", ignoreCase = true)) {
                        store.showToast(store.str(VmStringKey.PLEX_ERR_PLAYBACK_FAILED))
                        return@launch
                    }
                    ResolvedPlaybackRequest(
                        url = httpUrl,
                        userAgent = StreamUrlResolver.DEFAULT_USER_AGENT,
                        headers = plan.headers,
                        allowPrivateLan = plan.allowPrivateLan,
                        preferredEngine = store.settings.resolveChannelPreferredEngine(resolvedItem.ratingKey, curState),
                    )
                } else {
                    null
                }
                val markersJson = runCatching { store.prefJson.encodeToString(resolvedItem.markers) }.getOrDefault("[]")
                val sidecarsJson = runCatching { store.prefJson.encodeToString(plan.externalSubtitles) }.getOrDefault("[]")
                val normalizedResolvedItem = if (resolvedItem.librarySectionTitle == effectiveSection &&
                    resolvedItem.contentRating == effectiveRating
                ) {
                    resolvedItem
                } else {
                    resolvedItem.copy(
                        librarySectionTitle = effectiveSection,
                        contentRating = effectiveRating,
                    )
                }
                store.vodDownloadController.enqueuePlexDownload(
                    item = normalizedResolvedItem,
                    mode = mode,
                    subtitleSidecarsJson = sidecarsJson,
                    markersJson = markersJson,
                    resolvedRequest = request,
                    serverMachineId = initialServerMachineId,
                    plexUserUuid = initialHomeUserUuid,
                    plexConfig = cfg,
                    plexBaseUrl = plan.apiBaseUrl,
                    routeTier = plan.routeTier,
                )
            } finally {
                if (self != null) plexDownloadResolveJobs.remove(jobKey, self)
            }
        }
        job.invokeOnCompletion { onSettled() }
        store.jobs.track(job)
        plexDownloadResolveJobs.replace(jobKey, job)?.cancel()
        if (store.jobs.isCleared()) {
            plexDownloadResolveJobs.remove(jobKey, job)
        } else {
            job.start()
        }
    }

    fun openPlexPlayback(
        item: PlexMediaItem,
        nextEpisode: PlexMediaItem? = null,
        episodeQueue: List<PlexMediaItem> = emptyList(),
        startOver: Boolean = false,
        modeOverride: PlexPlaybackMode? = null,
        overrideStartPositionMs: Long = PlaybackConstants.TIME_UNSET,
        selectedAudioStreamId: Long? = null,
        selectedSubtitleStreamId: Long? = null,
        automaticSubtitles: Boolean = false,
        allowAlternateOfflineDownloadId: String? = null,
    ) = planPlexPlayback(
        item = item,
        nextEpisode = nextEpisode,
        episodeQueue = episodeQueue,
        startOver = startOver,
        modeOverride = modeOverride,
        overrideStartPositionMs = overrideStartPositionMs,
        selectedAudioStreamId = selectedAudioStreamId,
        selectedSubtitleStreamId = selectedSubtitleStreamId,
        replacingSession = null,
        automaticSubtitles = automaticSubtitles,
        allowAlternateOfflineDownloadId = allowAlternateOfflineDownloadId,
    )

    fun reopenPlexAt(
        target: ActivePlaybackTarget.PlexItemTarget,
        titleMs: Long,
        resume: Boolean,
        mode: PlexPlaybackMode = target.plan.playbackMode,
    ) {
        planPlexPlayback(
            item = target.item,
            nextEpisode = target.nextEpisode,
            episodeQueue = target.episodeQueue,
            startOver = false,
            modeOverride = mode,
            overrideStartPositionMs = titleMs,
            selectedAudioStreamId = null,
            selectedSubtitleStreamId = null,
            replacingSession = target,
            exactPosition = titleMs,
            resumeAfterEnd = resume,
        )
    }

    internal fun planPlexPlayback(
        item: PlexMediaItem,
        nextEpisode: PlexMediaItem?,
        episodeQueue: List<PlexMediaItem>,
        startOver: Boolean,
        modeOverride: PlexPlaybackMode?,
        overrideStartPositionMs: Long,
        selectedAudioStreamId: Long?,
        selectedSubtitleStreamId: Long?,
        replacingSession: ActivePlaybackTarget.PlexItemTarget?,
        automaticSubtitles: Boolean = false,
        exactPosition: Long? = null,
        resumeAfterEnd: Boolean = false,
        videoDecoderOverride: VideoDecoderMode? = null,
        preferExtAudio: Boolean = false,
        resumePlayback: Boolean? = null,
        castPartFailure: (() -> Unit)? = null,
        allowPartSpanRetry: Boolean = true,
        allowAlternateOfflineDownloadId: String? = null,
        acceptedOfflineAlternate: AcceptedOfflineAlternateDecision? = null,
    ) {
        if (allowAlternateOfflineDownloadId == null && acceptedOfflineAlternate == null) {
            dismissPlexOfflineAlternatePrompt()
        }
        val st = store.uiStateHolder.value
        val playbackOwnerProfileId = st.activeProfile.id
        if (!st.enabledModules.plex) {
            castPartFailure?.invoke()
            return
        }
        val effRules = ParentalGate.effectiveRules(st.parent, st.activeProfile)
        if (st.plex.homeSessionLocked ||
            (effRules.restricted && effRules.lockReplays) ||
            !ParentalGate.allowsVodCategory(item.librarySectionTitle, effRules) ||
            !ParentalGate.allowsRating(plexParentalRating(item, st), effRules) ||
            !ProfileController.allowsVodCategory(item.librarySectionTitle, st.activeProfile)
        ) {
            store.selectSection(NavSection.SETTINGS)
            castPartFailure?.invoke()
            return
        }
        store.plexController.plexPlaybackPlanJob?.cancel()
        store.plexController.plexBackgroundResumePosMs = PlaybackConstants.TIME_UNSET
        val planGen = store.plexController.plexPlaybackPlanGen.incrementAndGet()
        val sessionGen = store.plexController.plexSessionGen.get()
        val initialQueue = episodeQueue.ifEmpty {
            if (item.type.equals("episode", ignoreCase = true) &&
                item.grandparentRatingKey.isNotBlank() &&
                st.plex.detailChildren.any { it.ratingKey == item.ratingKey }
            ) {
                st.plex.detailChildren
            } else {
                emptyList()
            }
        }

        val trackScope = PlexOwnership.tracks(playbackOwnerProfileId, st.plex, item)
        fun resolveAcceptedAlternateStartMs(mediaDurationMs: Long): Long {
            val alt = acceptedOfflineAlternate ?: return PlaybackConstants.TIME_UNSET
            if (alt.startOver || alt.resumePositionMs <= 0L) return PlaybackConstants.TIME_UNSET
            if (mediaDurationMs > 0L && playback.hasReachedWatchedThreshold(alt.resumePositionMs, mediaDurationMs)) {
                return PlaybackConstants.TIME_UNSET
            }
            return playback.applyRewindOnResume(alt.resumePositionMs)
        }
        fun startAt(media: PlexMediaItem): Long = when {
            acceptedOfflineAlternate != null -> resolveAcceptedAlternateStartMs(media.durationMs)
            exactPosition != null -> exactPosition
            replacingSession != null -> overrideStartPositionMs
            startOver -> PlaybackConstants.TIME_UNSET
            overrideStartPositionMs > 0L -> playback.applyRewindOnResume(overrideStartPositionMs)
            media.viewOffsetMs >= 5_000L && (media.durationMs <= 0L ||
                !playback.hasReachedWatchedThreshold(media.viewOffsetMs, media.durationMs)) -> playback.applyRewindOnResume(media.viewOffsetMs)
            else -> PlaybackConstants.TIME_UNSET
        }
        val priorPart = replacingSession?.let(::selectedPlexPart)
        val effectiveAutomaticSubtitles = automaticSubtitles ||
            (selectedSubtitleStreamId == null && replacingSession?.plan?.automaticSubtitles == true)
        store.plexController.plexPlaybackPlanJob = store.plexController.playbackPlanScope.launch {
            var candidate: PlexPlaybackPlan? = null
            var submittedToReceiver = false
            try {
                val planResult = withContext(store.ioDispatcher) {
                    runSuspendCatching {
                        store.plexController.planPlayback(
                            deviceCapabilities = store.storePlatform.deviceCapabilities(),
                            ffmpegAudioAvailable = store.playbackEngine.supportsJellyfinFfmpegAudio(),
                            item = item,
                            part = item.primaryPart,
                            modeOverride = modeOverride,
                            selectedAudioStreamId = selectedAudioStreamId ?: replacingSession?.plan?.selectedAudioStreamId,
                            selectedSubtitleStreamId = selectedSubtitleStreamId ?: replacingSession?.plan?.selectedSubtitleStreamId,
                            registerActiveSession = false,
                            positionForItem = { startAt(it).coerceAtLeast(0L) },
                            previousPart = priorPart,
                            savedTracks = trackScope?.let { store.storePlatform.getVodTrackPref(it) },
                            automaticSubtitles = effectiveAutomaticSubtitles,
                            allowAlternateOfflineDownloadId = acceptedOfflineAlternate?.downloadId ?: allowAlternateOfflineDownloadId,
                        ).also { candidate = it.second }
                    }
                }
                val curState = store.uiStateHolder.value
                val curEffRules = ParentalGate.effectiveRules(curState.parent, curState.activeProfile)
                if (store.plexController.plexPlaybackPlanGen.get() != planGen ||
                    store.plexController.plexSessionGen.get() != sessionGen ||
                    !curState.enabledModules.plex ||
                    curState.plex.homeSessionLocked ||
                    (curEffRules.restricted && curEffRules.lockReplays) ||
                    !ParentalGate.allowsVodCategory(item.librarySectionTitle, curEffRules) ||
                    !ParentalGate.allowsRating(plexParentalRating(item, curState), curEffRules) ||
                    !ProfileController.allowsVodCategory(item.librarySectionTitle, curState.activeProfile)
                ) {
                    return@launch
                }
                val (resolvedItem, stagedPlan) = planResult.getOrElse { err ->
                    if (err is CancellationException) throw err
                    if (err is PlexOfflineAlternateAvailableException) {
                        // P01: Never silently switch to a downloaded alternate version; surface prompt & clear spinner.
                        pendingPlexAlternateOpen = PendingPlexAlternateOpen(
                            item = item,
                            nextEpisode = nextEpisode,
                            episodeQueue = episodeQueue,
                            startOver = startOver,
                            modeOverride = modeOverride,
                            overrideStartPositionMs = overrideStartPositionMs,
                            selectedAudioStreamId = selectedAudioStreamId,
                            selectedSubtitleStreamId = selectedSubtitleStreamId,
                            replacingSession = replacingSession,
                            automaticSubtitles = effectiveAutomaticSubtitles,
                            exactPosition = exactPosition,
                            resumeAfterEnd = resumeAfterEnd,
                            videoDecoderOverride = videoDecoderOverride,
                            preferExtAudio = preferExtAudio,
                            resumePlayback = resumePlayback,
                            prompt = err.prompt,
                        )
                        store.uiStateHolder.update { cur ->
                            val sp = cur.singlePlayer
                            cur.copy(
                                pendingPlexOfflineAlternatePrompt = err.prompt,
                                singlePlayer = if (sp.isSinglePlayerOpen && sp.activeChannelId == item.ratingKey && sp.isBuffering) {
                                    sp.copy(isBuffering = false)
                                } else {
                                    sp
                                },
                            )
                        }
                        return@launch
                    }
                    val msg = when (err) {
                        is PlexForceDirectStreamRejectedException -> store.str(VmStringKey.PLEX_ERR_DIRECT_STREAM_REJECTED)
                        else -> err.message?.let(PlaybackDiagnosticsClipboardFormatter::scrubEndpointsAndCredentials)
                            ?.takeIf { it.isNotBlank() }
                            ?: store.str(VmStringKey.PLEX_ERR_PLAYBACK_FAILED)
                    }
                    reportPlanningFailure(item.ratingKey, msg)
                    return@launch
                }
                val plan = stagedPlan.copy(trackScope = trackScope)
                val effectiveSection = resolvedItem.librarySectionTitle.ifBlank { item.librarySectionTitle }
                val effectiveRating = ParentalGate.effectiveItemRating(
                    resolvedItem.contentRating.ifBlank { item.contentRating },
                    plexParentalRating(resolvedItem, store.uiStateHolder.value).ifBlank { plexParentalRating(item, store.uiStateHolder.value) },
                )
                val latestState = store.uiStateHolder.value
                val latestEffRules = ParentalGate.effectiveRules(latestState.parent, latestState.activeProfile)
                val latestEffectiveRating = ParentalGate.effectiveItemRating(effectiveRating, plexParentalRating(item, latestState))
                if (latestState.activeProfile.id != playbackOwnerProfileId ||
                    !latestState.enabledModules.plex ||
                    latestState.plex.homeSessionLocked ||
                    (latestEffRules.restricted && latestEffRules.lockReplays) ||
                    !ParentalGate.allowsVodCategory(effectiveSection, latestEffRules) ||
                    !ParentalGate.allowsRating(latestEffectiveRating, latestEffRules) ||
                    !ProfileController.allowsVodCategory(effectiveSection, latestState.activeProfile)
                ) {
                    return@launch
                }
                val sourceQueue = if (initialQueue.isEmpty() &&
                    !plan.isOffline &&
                    resolvedItem.type.equals("episode", ignoreCase = true)
                ) {
                    val seasonKey = resolvedItem.parentRatingKey.ifBlank { item.parentRatingKey }
                    if (seasonKey.isNotBlank()) {
                        withContext(store.ioDispatcher) {
                            runSuspendCatching {
                                store.plexController.fetchEpisodeSeasonQueueAsync(seasonKey)
                            }.getOrDefault(emptyList())
                        }
                    } else {
                        emptyList()
                    }
                } else {
                    initialQueue
                }
                val postQueueState = store.uiStateHolder.value
                val postQueueEffRules = ParentalGate.effectiveRules(postQueueState.parent, postQueueState.activeProfile)
                val postQueueEffectiveRating = ParentalGate.effectiveItemRating(effectiveRating, plexParentalRating(item, postQueueState))
                if (store.plexController.plexPlaybackPlanGen.get() != planGen ||
                    store.plexController.plexSessionGen.get() != sessionGen ||
                    postQueueState.activeProfile.id != playbackOwnerProfileId ||
                    !postQueueState.enabledModules.plex ||
                    postQueueState.plex.homeSessionLocked ||
                    (postQueueEffRules.restricted && postQueueEffRules.lockReplays) ||
                    !ParentalGate.allowsVodCategory(effectiveSection, postQueueEffRules) ||
                    !ParentalGate.allowsRating(postQueueEffectiveRating, postQueueEffRules) ||
                    !ProfileController.allowsVodCategory(effectiveSection, postQueueState.activeProfile)
                ) {
                    return@launch
                }
                val allowedQueue = sourceQueue.filter { ep ->
                    isPlexEpisodeAllowed(ep, effectiveSection, postQueueState)
                }
                val resolvedNextEpisode = nextEpisode?.takeIf { ne ->
                    isPlexEpisodeAllowed(ne, effectiveSection, postQueueState)
                } ?: if (allowedQueue.isNotEmpty()) {
                    val idx = allowedQueue.indexOfFirst { it.ratingKey == resolvedItem.ratingKey }
                    if (idx >= 0) allowedQueue.getOrNull(idx + 1) else null
                } else {
                    null
                }
                val targetItem = if (resolvedItem.librarySectionTitle == effectiveSection &&
                    resolvedItem.contentRating == postQueueEffectiveRating
                ) {
                    resolvedItem
                } else {
                    resolvedItem.copy(
                        librarySectionTitle = effectiveSection,
                        contentRating = postQueueEffectiveRating,
                    )
                }
                val target = ActivePlaybackTarget.PlexItemTarget(
                    item = targetItem,
                    plan = plan,
                    nextEpisode = resolvedNextEpisode,
                    episodeQueue = allowedQueue,
                )
                // Planning may take time. Sample the current playback clock and pause state at handoff.
                val handoff = if (replacingSession != null) {
                    if (!store.hostLifecycle.isHostForeground || postQueueState.cast.isConnectingOrConnected) return@launch
                    PlexTrackHandoff.capture(
                        previous = replacingSession,
                        current = store.activeTarget,
                        player = postQueueState.singlePlayer,
                        currentPositionMs = if (store.playbackEngine.hasSlot(0)) {
                            store.slot0HandleInternal().currentPositionMs()?.let(playback::playerTitlePosition)
                        } else null,
                        originalPositionMs = overrideStartPositionMs,
                    ) ?: return@launch
                } else null
                val incomplete = !plan.isOffline && plan.partSpan == null && (resolvedItem.primaryMedia?.parts?.size ?: 0) > 1
                val resumePosMs = when {
                    acceptedOfflineAlternate != null -> resolveAcceptedAlternateStartMs(resolvedItem.durationMs)
                    exactPosition != null -> exactPosition
                    handoff != null -> handoff.positionMs
                    incomplete -> PlaybackConstants.TIME_UNSET
                    else -> startAt(resolvedItem)
                }
                if (resumePosMs != PlaybackConstants.TIME_UNSET && plan.partSpan?.contains(resumePosMs.coerceAtLeast(0L)) == false) {
                    if (replacingSession != null && castPartFailure == null && allowPartSpanRetry) {
                        val retryPosMs = resumePosMs.coerceAtLeast(0L)
                        candidate?.let { store.plexController.settlePlayback(it, false, null, null) }
                        candidate = null
                        planPlexPlayback(
                            item = targetItem,
                            nextEpisode = resolvedNextEpisode,
                            episodeQueue = allowedQueue,
                            startOver = false,
                            modeOverride = modeOverride,
                            overrideStartPositionMs = retryPosMs,
                            selectedAudioStreamId = selectedAudioStreamId,
                            selectedSubtitleStreamId = selectedSubtitleStreamId,
                            replacingSession = replacingSession,
                            automaticSubtitles = effectiveAutomaticSubtitles,
                            exactPosition = retryPosMs,
                            resumeAfterEnd = resumeAfterEnd,
                            videoDecoderOverride = videoDecoderOverride,
                            preferExtAudio = preferExtAudio,
                            resumePlayback = resumePlayback ?: !(handoff?.paused == true),
                            castPartFailure = null,
                            allowPartSpanRetry = false,
                            allowAlternateOfflineDownloadId = allowAlternateOfflineDownloadId,
                            acceptedOfflineAlternate = acceptedOfflineAlternate,
                        )
                    } else {
                        reportPlanningFailure(item.ratingKey, store.str(VmStringKey.PLEX_ERR_PLAYBACK_FAILED))
                    }
                    return@launch
                }
                val effectivePlayWhenReady = resumePlayback ?: (!(!resumeAfterEnd && handoff?.paused == true))
                val paused = !effectivePlayWhenReady
                val castState = store.uiStateHolder.value.cast
                if (castPartFailure != null && (!castState.isConnected ||
                        plan.partSpan?.startMs != exactPosition)
                ) return@launch
                if (castState.isConnected) {
                    candidate = null
                    store.castBridge.requestCastForTarget(target, if (resumePosMs == PlaybackConstants.TIME_UNSET) 0L else resumePosMs)
                    submittedToReceiver = true
                    return@launch
                }
                if (castState.connectionState == CastConnectionState.CONNECTING) {
                    candidate = null
                    store.castBridge.pendingCastTarget = target
                    store.castBridge.pendingCastStartPosMs = if (resumePosMs == PlaybackConstants.TIME_UNSET) 0L else resumePosMs
                    return@launch
                }
                if (!store.hostLifecycle.isHostForeground) return@launch

                val effectiveDecoderOverride = videoDecoderOverride ?: handoff?.decoder
                val effectivePreferExtAudio = preferExtAudio || effectiveDecoderOverride == VideoDecoderMode.SOFTWARE
                val audioPick = selectedAudioStreamId?.let { plan.selectedAudioStreamId }
                val subtitlePick = selectedSubtitleStreamId?.let { plan.selectedSubtitleStreamId }
                val adjacentEps = allowedQueue.map { ep ->
                    val sNum = ep.parentIndex ?: 0
                    val eNum = ep.index ?: 0
                    ActiveSeriesEpisodeOption(
                        episodeId = ep.ratingKey,
                        title = ep.title,
                        seasonNumber = sNum,
                        episodeNumber = eNum,
                        isCurrent = ep.ratingKey == resolvedItem.ratingKey,
                    )
                }
                val epPrefix = if (resolvedItem.parentIndex != null && resolvedItem.index != null) {
                    "S${resolvedItem.parentIndex}E${resolvedItem.index} · "
                } else ""
                val title = if (resolvedItem.grandparentTitle.isNotBlank()) {
                    "${resolvedItem.grandparentTitle}: $epPrefix${resolvedItem.title}"
                } else {
                    resolvedItem.title
                }
                val playMethodLabel = when {
                    plan.isOffline -> "OFFLINE"
                    plan.isDirectPlay -> "DIRECT_PLAY"
                    plan.isDirectStream -> "DIRECT_STREAM"
                    else -> "TRANSCODE"
                }
                val videoDecisionLabel = when {
                    plan.isOffline || plan.isDirectPlay || plan.isDirectStream -> "copy"
                    else -> "transcode"
                }
                val segments = store.plexController.markersToMediaSegments(resolvedItem.markers, resolvedItem.ratingKey)
                val confirmedOfflineDlId = if (plan.isOffline) {
                    acceptedOfflineAlternate?.downloadId
                        ?: allowAlternateOfflineDownloadId?.trim()?.takeIf { it.isNotEmpty() }
                } else {
                    null
                }
                playback.beginLocalTargetTransition(
                    target = target,
                    ownerProfileId = playbackOwnerProfileId,
                    beforeStateCommit = {
                        store.plexController.settlePlayback(plan, true, audioPick, subtitlePick)
                        candidate = null
                        playback.activePlexSessionId = plan.sessionIdentifier
                        playback.activePlexOfflineDownloadId = confirmedOfflineDlId
                        playback.activePlexOfflineDownloadProfileId = if (confirmedOfflineDlId != null) playbackOwnerProfileId else null
                        if (replacingSession == null) playback.plexEndRetryUsed = false
                        playback.interruptedPosition = null
                    },
                ) { cur ->
                    cur.copy(
                        guidePreviewChannelId = null,
                        canReturnToMultiView = false,
                        singlePlayer = ActivePlaybackState(
                            isSinglePlayerOpen = true,
                            title = title,
                            subtitle = cur.plex.serverName.ifBlank { store.str(VmStringKey.PLEX_LABEL) },
                            activeChannelId = resolvedItem.ratingKey,
                            activeSourceId = "plex",
                            isLiveStream = false,
                            isCatchupPlayback = false,
                            isReplayPlayback = false,
                            isPlexPlayback = true,
                            activePlexPlayMethod = playMethodLabel,
                            activePlexRouteTier = plan.routeTier.name,
                            activePlexVideoDecision = videoDecisionLabel,
                            isOfflinePlayback = plan.isOffline,
                            activeMediaSegments = segments,
                            hasNextEpisode = resolvedNextEpisode != null,
                            nextEpisodeTitle = resolvedNextEpisode?.title.orEmpty(),
                            adjacentEpisodes = adjacentEps,
                            activeEpisodeId = if (allowedQueue.isNotEmpty()) resolvedItem.ratingKey else "",
                            isBuffering = true,
                            errorCode = PlaybackErrorCode.NONE,
                            isPaused = paused,
                            playbackSpeed = handoff?.speed ?: 1.0f,
                            videoDecoderOverride = effectiveDecoderOverride,
                            aspectMode = cur.singlePlayer.aspectMode,
                            audioGainPercent = store.settings.resolveEffectiveAudioGainPercent(resolvedItem.ratingKey, cur),
                        ),
                    )
                }
                startPlexSlotPlayback(
                    target = target,
                    preferExtAudio = effectivePreferExtAudio,
                    initialTitlePositionMs = resumePosMs,
                    resumePlayback = effectivePlayWhenReady,
                )
                if (trackScope != null && (audioPick != null || subtitlePick != null || automaticSubtitles)) {
                    val streams = selectedPlexPart(target)?.streams.orEmpty()
                    store.jobs.launchTracked(store.parentScope, store.ioDispatcher) {
                        streams.firstOrNull { it.isAudio && it.id == audioPick }?.let {
                            store.storePlatform.saveVodAudioPref(trackScope, PlexTrackMatcher.descriptor(it))
                        }
                        when {
                            automaticSubtitles -> store.storePlatform.resetVodSubtitlePref(trackScope)
                            subtitlePick == 0L -> store.storePlatform.saveVodSubtitlePref(trackScope, null)
                            subtitlePick != null -> streams.firstOrNull { it.isSubtitle && it.id == subtitlePick }?.let {
                                store.storePlatform.saveVodSubtitlePref(trackScope, PlexTrackMatcher.descriptor(it))
                            }
                        }
                    }
                }
            } finally {
                candidate?.let { store.plexController.settlePlayback(it, false, null, null) }
                if (!submittedToReceiver && planGen == store.plexController.plexPlaybackPlanGen.get()) {
                    castPartFailure?.invoke()
                }
            }
        }
    }

    fun selectedPlexPart(target: ActivePlaybackTarget.PlexItemTarget): PlexMediaPart? {
        val selectedPartId = target.plan.activePartId ?: store.plexController.selectedPartIdFor(target.item.ratingKey)
        return target.item.media.asSequence().flatMap { it.parts.asSequence() }
            .firstOrNull { it.id == selectedPartId } ?: target.item.primaryPart
    }

    fun deferredPlexSubtitles(
        target: ActivePlaybackTarget.PlexItemTarget,
        nativeTracks: List<MediaTrackOption>,
    ) = PlexTrackMatcher.deferredSubtitles(target.plan, selectedPlexPart(target), nativeTracks, playback.singlePlayerTargetSeq)

    fun rememberPlexTrackChange(option: MediaTrackOption?, subtitles: Boolean) {
        val target = store.activeTarget as? ActivePlaybackTarget.PlexItemTarget ?: return
        val part = selectedPlexPart(target)
        val slot = store.slotState0Internal()
        val options = if (subtitles) slot?.subtitleTracks.orEmpty() else slot?.audioTracks.orEmpty()
        val plan = PlexTrackMatcher.afterSelection(target, part, option, options, subtitles)
        store.activeTarget = target.copy(plan = plan)
        if (part != null) {
            val streamId = if (subtitles) plan.selectedSubtitleStreamId else plan.selectedAudioStreamId
            store.plexController.rememberLocalTrackChoice(part.id, subtitles, streamId)
        }
    }

    fun toLocalOrRemoteUri(raw: String): String {
        val trimmed = raw.trim()
        if (trimmed.isEmpty() ||
            trimmed.startsWith("http://", ignoreCase = true) ||
            trimmed.startsWith("https://", ignoreCase = true) ||
            trimmed.startsWith("content://", ignoreCase = true)
        ) {
            return trimmed
        }
        // H19: Always percent-encode local file paths and raw file:// URIs (e.g., spaces in titles or
        // macOS "Application Support") so desktop java.net.URI validation accepts offline Plex files & sidecars.
        return localPathToFileUri(trimmed)
    }

    fun toExternalSubtitleConfigs(subs: List<PlexExternalSubtitle>): List<ExternalSubtitleConfig> =
        subs.mapNotNull { sub ->
            val resolvedUrl = toLocalOrRemoteUri(sub.url)
            if (resolvedUrl.isEmpty()) return@mapNotNull null
            val mimeType = when (sub.codec.trim().lowercase()) {
                "vtt", "webvtt" -> "text/vtt"
                "ass", "ssa" -> "text/x-ssa"
                "ttml", "dfxp", "xml" -> "application/ttml+xml"
                "pgs", "hdmv_pgs_subtitle" -> "application/pgs"
                "dvd_subtitle", "vobsub" -> "application/vobsub"
                else -> "application/x-subrip"
            }
            ExternalSubtitleConfig(
                url = resolvedUrl,
                mimeType = mimeType,
                language = sub.languageCode.ifBlank { sub.language },
                label = sub.displayTitle,
                isDefault = sub.isDefault,
                isForced = sub.isForced,
                isHearingImpaired = sub.isHearingImpaired,
                streamId = sub.streamId,
            )
        }

    fun buildPlexPlaybackRequest(plan: PlexPlaybackPlan, ratingKey: String): ResolvedPlaybackRequest {
        val smbUri = plan.smbPath?.trim()?.takeIf { it.isNotEmpty() && !plan.isOffline }
        val httpFallbackUrl = if (smbUri != null) resolvePlexHttpFallbackUrl(plan) else null
        val rawUrl = smbUri ?: plan.primaryUrl
        val url = if (plan.isOffline) toLocalOrRemoteUri(rawUrl) else rawUrl
        val effectiveHeaders = buildMap {
            putAll(plan.headers)
            if (smbUri != null && httpFallbackUrl != null) {
                put(DialbirdStoreKeys.PLEX_SMB_FALLBACK_URL_HEADER, httpFallbackUrl)
            } else {
                remove(DialbirdStoreKeys.PLEX_SMB_FALLBACK_URL_HEADER)
            }
        }
        return ResolvedPlaybackRequest(
            url = url,
            userAgent = StreamUrlResolver.DEFAULT_USER_AGENT,
            headers = effectiveHeaders,
            allowPrivateLan = plan.allowPrivateLan,
            preferredEngine = store.settings.resolveChannelPreferredEngine(ratingKey, store.uiStateHolder.value),
        )
    }

    private fun resolvePlexHttpFallbackUrl(plan: PlexPlaybackPlan): String? =
        plan.fallbackUrl?.trim()?.takeIf {
            it.startsWith("http://", ignoreCase = true) || it.startsWith("https://", ignoreCase = true)
        } ?: plan.primaryUrl.trim().takeIf {
            it.startsWith("http://", ignoreCase = true) || it.startsWith("https://", ignoreCase = true)
        }

    fun startPlexSlotPlayback(
        target: ActivePlaybackTarget.PlexItemTarget,
        preferExtAudio: Boolean,
        initialTitlePositionMs: Long,
        resumePlayback: Boolean = true,
        preserveTrackOverrides: Boolean = false,
    ) {
        if (!store.hostLifecycle.isHostForeground) return
        // Plan changes, explicit decoder switches and watchdog retries all use
        // whole-title time. Only the local decoder receives a part-relative offset.
        val initialStartPositionMs = if (initialTitlePositionMs == PlaybackConstants.TIME_UNSET) {
            PlaybackConstants.TIME_UNSET
        } else {
            target.plan.partSpan?.localTime(initialTitlePositionMs) ?: initialTitlePositionMs
        }
        val req = buildPlexPlaybackRequest(target.plan, target.item.ratingKey)
        val extSubs = if (target.plan.clientSubtitlesDisabled) emptyList()
        else toExternalSubtitleConfigs(target.plan.externalSubtitles)
        val fmt = if (target.plan.isDirectStream || target.plan.isTranscode) StreamFormat.HLS else StreamFormat.AUTO
        playback.dispatchSlot0Open(
            request = req,
            channelId = target.item.ratingKey,
            isLive = false,
            forcedFormat = fmt,
            playWhenReady = resumePlayback,
            startPositionMs = initialStartPositionMs,
            isVodReplay = false,
            bypassVodDiskCache = true,
            preserveTrackOverrides = preserveTrackOverrides,
            preferExtAudio = preferExtAudio,
            externalSubtitles = extSubs,
            subtitlesDisabled = target.plan.clientSubtitlesDisabled,
            startWatchdog = !target.plan.isOffline,
            trackNonLiveProgress = false,
        )
        val mappedTier = when {
            target.plan.isOffline -> PlaybackRouteTier.OFFLINE
            !target.plan.smbPath.isNullOrBlank() || target.plan.routeTier == PlexRouteTier.LAN_SMB -> PlaybackRouteTier.LAN_SMB
            target.plan.routeTier == PlexRouteTier.LAN_HTTP -> PlaybackRouteTier.LAN_HTTP
            target.plan.routeTier == PlexRouteTier.TAILSCALE -> PlaybackRouteTier.TAILSCALE
            target.plan.routeTier == PlexRouteTier.RELAY -> PlaybackRouteTier.RELAY
            else -> PlaybackRouteTier.WAN
        }
        val requestedMethod = when {
            target.plan.isOffline -> "OFFLINE"
            target.plan.isDirectPlay -> "DIRECT_PLAY"
            target.plan.isDirectStream -> "DIRECT_STREAM"
            else -> "TRANSCODE"
        }
        val offlineSubWarning = if (target.plan.isOffline) {
            val activeDlId = playback.activePlexOfflineDownloadId
            val candidates = store.uiStateHolder.value.vodDownloads.ifEmpty {
                store.catalogProjection.rawVodDownloads
            }
            val matchingDl = candidates.firstOrNull { dl ->
                val rebased = store.vodDownloadController.rebaseDownloadForCurrentDir(dl)
                (activeDlId != null && dl.downloadId == activeDlId) ||
                    (dl.sourceId == "plex" && dl.itemId == target.item.ratingKey &&
                        (dl.localPath == target.plan.primaryUrl ||
                            rebased.localPath == target.plan.primaryUrl ||
                            localPathToFileUri(dl.localPath) == req.url ||
                            localPathToFileUri(rebased.localPath) == req.url))
            }
            matchingDl?.let { store.vodDownloadController.missingMandatorySubtitleWarning(it) }.orEmpty()
        } else {
            ""
        }
        val tuneTiming = if (store.playbackEngine.hasSlot(0)) {
            store.slot0HandleInternal().tuneTimingBreakdown()
        } else {
            null
        }
        playback.publishRouteSummary(
            PlaybackRouteSummary(
                sessionId = target.plan.sessionIdentifier.ifBlank { target.item.ratingKey },
                selectionRevision = playback.currentSelectionRevision(),
                providerKind = "PLEX",
                routeTier = mappedTier,
                requestedMethod = requestedMethod,
                confirmedMethod = if (target.plan.isTranscode) "" else requestedMethod,
                conversionReason = if (target.plan.isTranscode) "plex_transcode" else "",
                tuneTiming = tuneTiming,
                unavailableSubtitleNote = offlineSubWarning,
            ),
        )
        val span = target.plan.partSpan
        val durationFallback = span?.totalMs ?: plexReportDuration(target, null)
        // P1-16: Guard TIME_UNSET before converting through span.titleTime(...).
        val reportLocalStartMs = initialStartPositionMs.takeIf { it != PlaybackConstants.TIME_UNSET && it >= 0L } ?: 0L
        val reportTitleStartMs = span?.titleTime(reportLocalStartMs) ?: reportLocalStartMs
        store.plexController.reportTimelineTransition(
            item = target.item,
            sessionIdentifier = target.plan.sessionIdentifier,
            state = if (resumePlayback) "playing" else "paused",
            positionMs = reportTitleStartMs,
            durationMs = durationFallback,
            forceOffline = target.plan.isOffline,
            owner = target.plan.owner,
        )
        store.plexController.startTimelineHeartbeat(
            item = target.item,
            part = target.item.primaryPart,
            positionMsProvider = {
                // P06: Strictly use confirmed slot-0 position, mapped once via partSpan.
                val local = (playback.confirmedSlot0PositionMs() ?: 0L).coerceAtLeast(0L)
                span?.titleTime(local) ?: local
            },
            durationMsProvider = {
                plexReportDuration(target, if (store.playbackEngine.hasSlot(0)) store.slot0HandleInternal().durationMs() else null)
            },
            pausedProvider = { store.uiStateHolder.value.singlePlayer.isPaused },
            sessionIdentifier = target.plan.sessionIdentifier,
            owner = target.plan.owner,
        )
    }

    fun plexReportDuration(target: ActivePlaybackTarget.PlexItemTarget, local: Long?): Long {
        target.plan.partSpan?.let { return it.totalMs }
        // Unknown file boundaries must not turn a partial file into a completed movie.
        if (!target.plan.isOffline && (target.item.primaryMedia?.parts?.size ?: 0) > 1) return 0L
        return maxOf(local ?: 0L, target.item.primaryPart?.durationMs ?: 0L, target.item.durationMs)
    }

    internal fun persistConfirmedPlexOfflineAlternateProgress(
        target: ActivePlaybackTarget.PlexItemTarget,
        titlePosMs: Long,
        durMs: Long,
        markCompleted: Boolean,
    ) {
        if (!target.plan.isOffline) return
        val dlId = playback.activePlexOfflineDownloadId?.trim()?.takeIf { it.isNotEmpty() } ?: return
        val profileId = playback.activePlexOfflineDownloadProfileId
            ?: playback.activePlaybackOwnerProfileId
            ?: store.uiStateHolder.value.activeProfile.id
        val key = PlaybackProgressEntity.buildKey("offline_vod", dlId)
        val effDur = durMs.takeIf { it > 0L } ?: target.item.durationMs.coerceAtLeast(0L)
        if (markCompleted || (effDur > 0L && playback.hasReachedWatchedThreshold(titlePosMs, effDur))) {
            playback.progress.clearWatchProgress(key, profileId)
        } else if (titlePosMs >= 5_000L) {
            playback.progress.saveWatchProgressInternal(
                itemType = "offline_vod",
                itemId = dlId,
                title = target.item.title,
                channelId = null,
                positionMs = titlePosMs,
                durationMs = effDur,
                profileId = profileId,
            )
        }
    }

    fun reportPlexTimelineTransition(
        target: ActivePlaybackTarget.PlexItemTarget,
        state: String,
        overridePositionMs: Long? = null,
    ) {
        // P06: Never fall back to unconfirmed pendingSeekPositionMs.
        val posMs = overridePositionMs ?: playback.confirmedSlot0PositionMs() ?: 0L
        val durMs = (if (store.playbackEngine.hasSlot(0)) store.slot0HandleInternal().durationMs() else null)
            ?.takeIf { it > 0L }
            ?: target.item.primaryPart?.durationMs?.takeIf { it > 0L }
            ?: target.item.durationMs
        val titlePosMs = target.plan.partSpan?.titleTime(posMs) ?: posMs.coerceAtLeast(0L)
        val reportDurMs = plexReportDuration(target, durMs)
        store.plexController.reportTimelineTransition(
            item = target.item,
            sessionIdentifier = target.plan.sessionIdentifier,
            state = state,
            positionMs = titlePosMs,
            durationMs = reportDurMs,
            forceOffline = target.plan.isOffline,
            owner = target.plan.owner,
        )
        persistConfirmedPlexOfflineAlternateProgress(
            target = target,
            titlePosMs = titlePosMs,
            durMs = reportDurMs,
            markCompleted = false,
        )
    }

    fun stopActivePlexSessionIfNeeded(
        target: ActivePlaybackTarget? = store.activeTarget,
        posMs: Long? = null,
    ) {
        store.plexController.stopTimelineHeartbeat()
        val plexTarget = target as? ActivePlaybackTarget.PlexItemTarget ?: return
        if (playback.activePlexSessionId == null) return
        playback.activePlexSessionId = null
        // P06: Strictly report confirmed slot-0 position on stop.
        val rawPos = posMs ?: playback.confirmedSlot0PositionMs()
        val partSpan = plexTarget.plan.partSpan
        // plexBackgroundResumePosMs is already stored in whole-title time by HostLifecycleCoordinator;
        // apply partSpan.titleTime only to part-relative player offsets.
        val titlePosMs = when {
            rawPos != null && rawPos > 0L -> partSpan?.titleTime(rawPos) ?: rawPos
            store.plexController.plexBackgroundResumePosMs > 0L -> store.plexController.plexBackgroundResumePosMs
            rawPos != null && rawPos >= 0L -> partSpan?.titleTime(rawPos) ?: rawPos
            else -> 0L
        }.coerceAtLeast(0L)
        val durMs = (if (store.playbackEngine.hasSlot(0)) store.slot0HandleInternal().durationMs() else null)
            ?.takeIf { it > 0L }
            ?: plexTarget.item.primaryPart?.durationMs?.takeIf { it > 0L }
            ?: plexTarget.item.durationMs
        val reportDurMs = plexReportDuration(plexTarget, durMs)
        store.plexController.reportTimelineTransition(
            item = plexTarget.item,
            sessionIdentifier = plexTarget.plan.sessionIdentifier,
            state = "stopped",
            positionMs = titlePosMs,
            durationMs = reportDurMs,
            forceOffline = plexTarget.plan.isOffline,
            owner = plexTarget.plan.owner,
        )
        persistConfirmedPlexOfflineAlternateProgress(
            target = plexTarget,
            titlePosMs = titlePosMs,
            durMs = reportDurMs,
            markCompleted = false,
        )
    }

    // ==================== OFFLINE VOD PIPELINE ====================

    fun openOfflineDownloadInPlayer(
        download: VodDownloadEntity,
        startOver: Boolean = false,
        preferExtAudio: Boolean = false,
        playWhenReady: Boolean = true,
        overrideStartPositionMs: Long = PlaybackConstants.TIME_UNSET,
        preserveDecoderOverride: VideoDecoderMode? = null,
    ) {
        // P1-20: Never start local offline playback while host is backgrounded.
        if (!store.hostLifecycle.isHostForeground) return
        val st = store.uiStateHolder.value
        if (!store.parentalSession.canAccessOfflineDownload(download, st)) {
            store.showToast(store.str(VmStringKey.ERR_OFFLINE_DOWNLOAD_UNAVAILABLE_PROFILE))
            return store.selectSection(NavSection.SETTINGS)
        }
        val effectiveDownload = store.vodDownloadController.rebaseDownloadForCurrentDir(download)
        val fileUrl = localPathToFileUri(effectiveDownload.localPath)
        val progressKey = PlaybackProgressEntity.buildKey("offline_vod", effectiveDownload.downloadId)
        val resumePosMs = when {
            startOver -> PlaybackConstants.TIME_UNSET
            overrideStartPositionMs != PlaybackConstants.TIME_UNSET -> overrideStartPositionMs
            else -> playback.resolveResumablePositionMs(progressKey)
        }
        val isPlexOffline = effectiveDownload.sourceId == "plex"
        val isJellyfinOffline = effectiveDownload.sourceId == "jellyfin"
        val offlineSegments = if (isPlexOffline || isJellyfinOffline) {
            store.plexController.offlineMarkersToSegments(effectiveDownload.markersJson, effectiveDownload.itemId)
        } else {
            emptyList()
        }
        // P04: Reconstruct acquired local offline sidecars for both Plex and Jellyfin, strictly excluding remote URLs.
        val offlineSubtitles = if (isPlexOffline || isJellyfinOffline) {
            val acquired = OfflineSidecarCodec.acquiredSidecars(effectiveDownload.subtitleSidecarsJson)
                .map { it.toPlexExternalSubtitle() }
            val candidates = if (acquired.isNotEmpty() || isJellyfinOffline) {
                acquired
            } else {
                PlexController.decodeOfflineSidecars(effectiveDownload.subtitleSidecarsJson)
            }.filter { sub ->
                val u = sub.url.trim()
                u.isNotEmpty() &&
                    !u.startsWith("http://", ignoreCase = true) &&
                    !u.startsWith("https://", ignoreCase = true)
            }
            toExternalSubtitleConfigs(candidates)
        } else {
            emptyList()
        }
        // P04: Surface missing mandatory (forced or selected) external subtitle diagnostics when opened offline.
        val unavailableSubtitleNote = store.vodDownloadController.missingMandatorySubtitleWarning(effectiveDownload).orEmpty()
        if (unavailableSubtitleNote.isNotBlank()) {
            store.showToast(unavailableSubtitleNote)
        }

        playback.beginLocalTargetTransition(
            target = null,
            ownerProfileId = effectiveDownload.profileId,
            offlineDownload = effectiveDownload,
        ) { cur ->
            cur.copy(
                guidePreviewChannelId = null,
                canReturnToMultiView = false,
                singlePlayer = ActivePlaybackState(
                    isSinglePlayerOpen = true,
                    title = download.title,
                    subtitle = download.subtitle.ifBlank { "Offline Download" },
                    activeChannelId = download.downloadId,
                    activeSourceId = download.sourceId,
                    isLiveStream = false,
                    isCatchupPlayback = false,
                    isReplayPlayback = false,
                    isOfflinePlayback = true,
                    isIptvVodPlayback = !isPlexOffline && !isJellyfinOffline,
                    isPlexPlayback = isPlexOffline,
                    isJellyfinPlayback = isJellyfinOffline,
                    activePlexPlayMethod = if (isPlexOffline) "OFFLINE" else "",
                    activePlexRouteTier = if (isPlexOffline) PlexRouteTier.OFFLINE.name else "",
                    activeMediaSegments = offlineSegments,
                    isBuffering = true,
                    isPaused = !playWhenReady,
                    errorCode = PlaybackErrorCode.NONE,
                    playbackSpeed = 1.0f,
                    aspectMode = cur.singlePlayer.aspectMode,
                    videoDecoderOverride = preserveDecoderOverride,
                    audioGainPercent = store.settings.resolveEffectiveAudioGainPercent(download.downloadId, cur),
                ),
            )
        }
        playback.publishRouteSummary(
            PlaybackRouteSummary(
                sessionId = download.downloadId,
                selectionRevision = playback.currentSelectionRevision(),
                providerKind = when {
                    isPlexOffline -> "PLEX_OFFLINE"
                    isJellyfinOffline -> "JELLYFIN_OFFLINE"
                    else -> "IPTV_OFFLINE"
                },
                routeTier = PlaybackRouteTier.OFFLINE,
                requestedMethod = "OFFLINE",
                confirmedMethod = "OFFLINE",
                unavailableSubtitleNote = unavailableSubtitleNote,
            ),
        )
        playback.dispatchSlot0Open(
            request = ResolvedPlaybackRequest(
                url = fileUrl,
                userAgent = StreamUrlResolver.DEFAULT_USER_AGENT,
                allowPrivateLan = false,
                preferredEngine = store.settings.resolveChannelPreferredEngine(download.downloadId, store.uiStateHolder.value),
            ),
            channelId = download.downloadId,
            isLive = false,
            forcedFormat = StreamFormat.AUTO,
            playWhenReady = playWhenReady,
            startPositionMs = resumePosMs,
            isVodReplay = true,
            bypassVodDiskCache = true,
            preferExtAudio = preferExtAudio,
            externalSubtitles = offlineSubtitles,
            startWatchdog = false,
            trackNonLiveProgress = true,
        )
    }

    // ==================== LOCAL MEDIA PIPELINE (G01) ====================

    fun openLocalMediaEdition(
        editionId: String,
        startOver: Boolean = false,
    ) {
        val st = store.uiStateHolder.value
        val effRules = ParentalGate.effectiveRules(st.parent, st.activeProfile)
        if (!st.enabledModules.localMedia || (effRules.restricted && effRules.lockReplays)) {
            store.selectSection(NavSection.SETTINGS)
            return
        }
        val profileId = st.activeProfile.id
        store.jobs.launchTracked(store.parentScope) {
            val req = store.localMediaController.buildOpenRequest(profileId = profileId, editionId = editionId)
            withContext(store.mainImmediate) {
                val latest = store.localMediaController.state.value
                store.uiStateHolder.update { cur ->
                    if (cur.localMedia == latest) cur else cur.copy(localMedia = latest)
                }
                if (req == null) {
                    val errMsg = latest.errorMessage?.takeIf { it.isNotBlank() }
                        ?: store.str(VmStringKey.ERR_REPLAY_UNAVAILABLE)
                    store.showToast(errMsg)
                    return@withContext
                }
                if (store.uiStateHolder.value.activeProfile.id != profileId) return@withContext
                openLocalMediaRequest(req, startOver = startOver)
            }
        }
    }

    fun openLocalMediaRequest(
        request: LocalMediaOpenRequest,
        startOver: Boolean = false,
    ) {
        if (!store.hostLifecycle.isHostForeground) return
        val st = store.uiStateHolder.value
        val effRules = ParentalGate.effectiveRules(st.parent, st.activeProfile)
        if (!st.enabledModules.localMedia || (effRules.restricted && effRules.lockReplays)) {
            store.selectSection(NavSection.SETTINGS)
            return
        }
        if (request.partAccessRefs.isEmpty()) return
        val activePartIdx = if (startOver) {
            0
        } else {
            request.partAssetIds.indexOf(request.resumePartAssetId).coerceAtLeast(0)
                .coerceAtMost(request.partAccessRefs.lastIndex)
        }
        val resumePosMs = when {
            startOver -> PlaybackConstants.TIME_UNSET
            request.resumePartPositionMs >= 5_000L -> playback.applyRewindOnResume(request.resumePartPositionMs)
            else -> PlaybackConstants.TIME_UNSET
        }
        val target = ActivePlaybackTarget.LocalMediaItem(
            editionId = request.editionId,
            rootId = request.rootId,
            title = request.title,
            cutLabel = request.cutLabel,
            partAssetIds = request.partAssetIds,
            activePartIndex = activePartIdx,
            partAccessRefs = request.partAccessRefs,
            durationMs = request.durationMs,
            externalSubtitles = request.externalSubtitles,
        )
        // G01: Local device files cannot be cast directly without a streaming server.
        if (playback.tryRouteToCast(target, resumePosMs)) return

        playback.beginLocalTargetTransition(
            target = target,
            ownerProfileId = st.activeProfile.id,
        ) { cur ->
            cur.copy(
                guidePreviewChannelId = null,
                canReturnToMultiView = false,
                singlePlayer = ActivePlaybackState(
                    isSinglePlayerOpen = true,
                    title = target.title,
                    subtitle = target.cutLabel.ifBlank { "Local Media" },
                    activeChannelId = target.editionId,
                    activeSourceId = "local_media",
                    isLiveStream = false,
                    isCatchupPlayback = false,
                    isReplayPlayback = false,
                    isOfflinePlayback = true,
                    isBuffering = true,
                    isPaused = false,
                    errorCode = PlaybackErrorCode.NONE,
                    playbackSpeed = 1.0f,
                    aspectMode = cur.singlePlayer.aspectMode,
                    audioGainPercent = store.settings.resolveEffectiveAudioGainPercent(target.editionId, cur),
                ),
            )
        }
        startLocalMediaSlotPlayback(
            target = target,
            initialPartPositionMs = resumePosMs,
            preferExtAudio = false,
            resumePlayback = true,
        )
    }

    fun startLocalMediaSlotPlayback(
        target: ActivePlaybackTarget.LocalMediaItem,
        initialPartPositionMs: Long,
        preferExtAudio: Boolean = false,
        resumePlayback: Boolean = true,
        preserveTrackOverrides: Boolean = false,
    ) {
        if (!store.hostLifecycle.isHostForeground) return
        val accessRef = target.partAccessRefs.getOrNull(target.activePartIndex)?.trim().orEmpty()
        if (accessRef.isEmpty()) return
        val playableUrl = toLocalOrRemoteUri(accessRef)
        val expectedSeq = playback.singlePlayerTargetSeq
        playback.publishRouteSummary(
            PlaybackRouteSummary(
                sessionId = target.editionId,
                selectionRevision = playback.currentSelectionRevision(),
                providerKind = "LOCAL_MEDIA",
                routeTier = PlaybackRouteTier.LOCAL_FILE,
                requestedMethod = "LOCAL_FILE",
                confirmedMethod = "LOCAL_FILE",
            ),
        )
        if (target.externalSubtitles.isEmpty()) {
            playback.dispatchSlot0Open(
                request = ResolvedPlaybackRequest(
                    url = playableUrl,
                    userAgent = StreamUrlResolver.DEFAULT_USER_AGENT,
                    allowPrivateLan = false,
                    quota = null,
                    preferredEngine = store.settings.resolveChannelPreferredEngine(target.editionId, store.uiStateHolder.value),
                ),
                channelId = target.editionId,
                isLive = false,
                forcedFormat = StreamFormat.AUTO,
                playWhenReady = resumePlayback,
                startPositionMs = initialPartPositionMs,
                isVodReplay = true,
                bypassVodDiskCache = true,
                preserveTrackOverrides = preserveTrackOverrides,
                preferExtAudio = preferExtAudio,
                externalSubtitles = emptyList(),
                startWatchdog = false,
                trackNonLiveProgress = true,
            )
        } else {
            store.jobs.launchTracked(store.parentScope) {
                val resolvedSubs = store.localMediaController.resolveExternalSubtitleConfigs(
                    rootId = target.rootId,
                    tracks = target.externalSubtitles,
                )
                withContext(store.mainImmediate) {
                    if (playback.singlePlayerTargetSeq != expectedSeq || !store.hostLifecycle.isHostForeground) {
                        return@withContext
                    }
                    playback.dispatchSlot0Open(
                        request = ResolvedPlaybackRequest(
                            url = playableUrl,
                            userAgent = StreamUrlResolver.DEFAULT_USER_AGENT,
                            allowPrivateLan = false,
                            quota = null,
                            preferredEngine = store.settings.resolveChannelPreferredEngine(target.editionId, store.uiStateHolder.value),
                        ),
                        channelId = target.editionId,
                        isLive = false,
                        forcedFormat = StreamFormat.AUTO,
                        playWhenReady = resumePlayback,
                        startPositionMs = initialPartPositionMs,
                        isVodReplay = true,
                        bypassVodDiskCache = true,
                        preserveTrackOverrides = preserveTrackOverrides,
                        preferExtAudio = preferExtAudio,
                        externalSubtitles = resolvedSubs,
                        startWatchdog = false,
                        trackNonLiveProgress = true,
                    )
                }
            }
        }
    }

    companion object {
        fun localPathToFileUri(rawPath: String): String =
            com.dialbird.app.store.localPathToFileUri(rawPath)
    }
}

private val WINDOWS_DRIVE_SEGMENT_RE = Regex("^[A-Za-z]:$")
private val HEX_UPPER = "0123456789ABCDEF".toCharArray()

/**
 * RC-01: Converts a native filesystem path (Windows or POSIX) into an RFC 3986 percent-encoded
 * `file:///` URI so spaces, `#`, `%`, `?`, brackets, and non-ASCII characters in filenames or
 * parent directories pass strict URI validation without breaking canonical-root checks.
 */
fun localPathToFileUri(rawPath: String): String {
            val trimmed = rawPath.trim()
            if (trimmed.isEmpty()) return ""
            var pathPart = trimmed
            if (pathPart.startsWith("file://", ignoreCase = true)) {
                val hasIllegalUriChar = pathPart.any { ch ->
                    ch.code <= 0x20 || ch.code >= 0x7F || ch == '#' || ch == '?' || ch == '\\' || ch == '[' || ch == ']'
                }
                if (!hasIllegalUriChar) return pathPart
                pathPart = pathPart.substring(7)
                if (pathPart.length >= 3 && pathPart[0] == '/' && pathPart[1].isLetter() && pathPart[2] == ':') {
                    pathPart = pathPart.substring(1)
                }
            } else if (pathPart.startsWith("file:/", ignoreCase = true)) {
                val hasIllegalUriChar = pathPart.any { ch ->
                    ch.code <= 0x20 || ch.code >= 0x7F || ch == '#' || ch == '?' || ch == '\\' || ch == '[' || ch == ']'
                }
                pathPart = pathPart.substring(5)
                if (pathPart.length >= 3 && pathPart[0] == '/' && pathPart[1].isLetter() && pathPart[2] == ':') {
                    pathPart = pathPart.substring(1)
                }
                if (!hasIllegalUriChar) {
                    return if (pathPart.startsWith("/")) "file://$pathPart" else "file:///$pathPart"
                }
            }
            val normalized = pathPart.replace('\\', '/')
            val isPosixAbs = normalized.startsWith("/")
            val segments = normalized.split('/')
            val encodedSegments = segments.mapIndexed { idx, seg ->
                if (idx == 0 && !isPosixAbs && WINDOWS_DRIVE_SEGMENT_RE.matches(seg)) {
                    seg
                } else {
                    encodeFileUriSegment(seg)
                }
            }
            val joined = encodedSegments.joinToString("/")
            return if (isPosixAbs) "file://$joined" else "file:///$joined"
        }

        private fun encodeFileUriSegment(segment: String): String {
            if (segment.isEmpty()) return ""
            val bytes = segment.encodeToByteArray()
            val out = StringBuilder(bytes.size * 2)
            for (b in bytes) {
                val unsigned = b.toInt() and 0xFF
                val isSafeAscii = (unsigned in 'A'.code..'Z'.code) ||
                    (unsigned in 'a'.code..'z'.code) ||
                    (unsigned in '0'.code..'9'.code) ||
                    unsigned == '-'.code ||
                    unsigned == '.'.code ||
                    unsigned == '_'.code ||
                    unsigned == '~'.code ||
                    unsigned == '!'.code ||
                    unsigned == '$'.code ||
                    unsigned == '&'.code ||
                    unsigned == '\''.code ||
                    unsigned == '('.code ||
                    unsigned == ')'.code ||
                    unsigned == '*'.code ||
                    unsigned == '+'.code ||
                    unsigned == ','.code ||
                    unsigned == ';'.code ||
                    unsigned == '='.code ||
                    unsigned == '@'.code
                if (isSafeAscii) {
                    out.append(unsigned.toChar())
                } else {
                    out.append('%')
                    out.append(HEX_UPPER[(unsigned ushr 4) and 0x0F])
                    out.append(HEX_UPPER[unsigned and 0x0F])
                }
            }
            return out.toString()
        }
