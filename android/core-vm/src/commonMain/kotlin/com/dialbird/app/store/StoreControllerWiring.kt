package com.dialbird.app.store

import com.dialbird.app.*
import com.dialbird.app.data.config.CaptionStylePrefs
import com.dialbird.app.data.config.JellyfinConfig
import com.dialbird.app.data.config.ParentRules
import com.dialbird.app.data.config.ParentalGate
import com.dialbird.app.data.config.PlexPlaybackMode
import com.dialbird.app.data.config.PreferencesStore
import com.dialbird.app.data.config.ResolvedPlaybackRequest
import com.dialbird.app.data.config.SourceSecretProvider
import com.dialbird.app.data.config.SourceSecrets
import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.config.UxPreferencesStore
import com.dialbird.app.data.config.WebSmbSubmission
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.ChannelPrefEntity
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.EpgProgramEntity
import com.dialbird.app.data.db.PlaybackProgressEntity
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.db.SportsReplayEntity
import com.dialbird.app.data.db.UserProfileEntity
import com.dialbird.app.data.mapping.ChannelGrouping
import com.dialbird.app.jellyfin.JellyfinClient
import com.dialbird.app.jellyfin.JellyfinItem
import com.dialbird.app.jellyfin.JellyfinPlaybackPlan
import com.dialbird.app.player.PlaybackRecoveryAction
import com.dialbird.app.player.PlayerEngineConfig
import com.dialbird.app.player.StreamDiagnosticsSnapshot
import com.dialbird.app.player.api.SlotPlaybackStatus
import com.dialbird.app.plex.PlexClient
import com.dialbird.app.plex.PlexMediaItem
import com.dialbird.app.plex.PlexSessionOwner
import com.dialbird.app.recording.Recording
import com.dialbird.app.sports.GameFeedOption
import com.dialbird.app.sports.UserMarketPrefs
import com.dialbird.app.vm.DvrController
import com.dialbird.app.vm.DvrHost
import com.dialbird.app.vm.IptvVodController
import com.dialbird.app.vm.JellyfinController
import com.dialbird.app.vm.JellyfinHost
import com.dialbird.app.vm.LanOnboardingController
import com.dialbird.app.vm.MultiViewController
import com.dialbird.app.vm.MultiViewHost
import com.dialbird.app.vm.PlexController
import com.dialbird.app.vm.PlexHost
import com.dialbird.app.vm.ProfileController
import com.dialbird.app.vm.ProfileHost
import com.dialbird.app.vm.ReminderController
import com.dialbird.app.vm.ReminderHost
import com.dialbird.app.vm.SourceSyncController
import com.dialbird.app.vm.SourceSyncHost
import com.dialbird.app.vm.SportsController
import com.dialbird.app.vm.SportsHost
import com.dialbird.app.vm.ToastController
import com.dialbird.app.vm.UserSyncController
import com.dialbird.app.vm.UxPersonalizationAndDiagnosticsController
import com.dialbird.app.vm.UxPersonalizationHost
import com.dialbird.app.vm.VodDownloadController
import com.dialbird.app.vm.localmedia.LocalMediaController
import com.dialbird.app.vm.core.CastStoreOps
import com.dialbird.app.vm.core.LanHost
import com.dialbird.app.vm.core.PlaybackHost
import com.dialbird.app.vm.core.Strings
import com.dialbird.app.vm.core.UiStateAccess
import com.dialbird.app.vm.core.VmStringKey
import com.dialbird.app.vod.VodCatalogItem
import com.dialbird.app.vod.VodEpisodeItem
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Phase 2 (`R4`): Domain-controller and Cast host adapter wiring extracted from [DialbirdStore].
 * Each factory is invoked in the exact original property initialization order inside [DialbirdStore].
 */

internal fun DialbirdStore.createUxPersonalization(): UxPersonalizationAndDiagnosticsController = UxPersonalizationAndDiagnosticsController(
    parent = parentScope,
    ui = uiStateAccess,
    prefs = prefs,
    dbProvider = dbProvider,
    secretStore = secretStore,
    tmdbSecretStore = tmdbSecretStore,
    httpClient = httpClient,
    host = object : UxPersonalizationHost {
        override suspend fun registerFollowAlert(entity: com.dialbird.app.data.db.ReminderEntity) {
            reminders.registerPersistedReminder(entity)
        }
        override fun cancelFollowAlert(id: String) = resolvedReminderAlarms.cancel(id)
        override fun forgetFollowAlerts(ruleId: String) = reminders.forgetFollowAlerts(ruleId)
        override val activeTarget: ActivePlaybackTarget? get() = this@createUxPersonalization.activeTarget
        override fun isHostForeground(): Boolean = isHostForeground
        override fun allowsChannelWithPrefs(
            channel: ChannelEntity,
            rules: ParentRules,
            channelPrefs: Map<String, ChannelPrefEntity>,
        ): Boolean = this@createUxPersonalization.allowsChannelWithPrefs(channel, rules, channelPrefs)
        override fun compileChannelPredicate(
            rules: ParentRules,
            channelPrefs: Map<String, ChannelPrefEntity>,
        ): (ChannelEntity) -> Boolean = parentalSession.compileChannelPredicate(rules, channelPrefs)
        override fun enabledChannel(channelId: String, state: MainUiState): ChannelEntity? =
            catalogProjection.enabledChannel(channelId, state)
        override suspend fun ensureEffectiveGuideIds(state: MainUiState): Map<String, String> =
            epgGuide.ensureEffectiveGuideIds(state)
        override fun resolveDisplayChannelTitle(channel: ChannelEntity, state: MainUiState): String =
            this@createUxPersonalization.resolveDisplayChannelTitle(channel, state)
        override fun resolveAuthoritativeChannel(channel: ChannelEntity): ChannelEntity =
            this@createUxPersonalization.resolveAuthoritativeChannel(channel)
        override suspend fun scheduleFollowedProgrammeRecording(
            channel: ChannelEntity,
            title: String,
            startEpochSec: Long,
            endEpochSec: Long,
        ): Boolean = dvr.scheduleFollowedProgrammeRecording(channel, title, startEpochSec, endEpochSec)
        override suspend fun scheduleFollowedProgrammeRecording(
            channel: ChannelEntity,
            title: String,
            startEpochSec: Long,
            endEpochSec: Long,
            existingRecordings: List<Recording>?,
        ): Boolean = dvr.scheduleFollowedProgrammeRecordingWithExisting(
            channel = channel,
            title = title,
            startEpochSec = startEpochSec,
            endEpochSec = endEpochSec,
            existingRecordings = existingRecordings,
        )
        override fun canAccessRecording(recording: Recording): Boolean = dvr.canAccessRecording(recording)
        override fun resolveVodCategoryName(item: VodCatalogItem, state: MainUiState): String =
            this@createUxPersonalization.resolveVodCategoryName(item, state)
        override fun resolveJellyfinViewName(item: JellyfinItem, state: MainUiState): String =
            this@createUxPersonalization.resolveJellyfinViewName(item, state)
        override fun openPlexPlayback(item: PlexMediaItem, startOver: Boolean) =
            this@createUxPersonalization.openPlexPlayback(item, startOver = startOver)
        override fun openJellyfinPlayback(item: JellyfinItem, startOver: Boolean) =
            this@createUxPersonalization.openJellyfinPlayback(item, startOver = startOver)
        override fun openContinueWatchingItem(item: PlaybackProgressEntity, startOver: Boolean) =
            this@createUxPersonalization.openContinueWatchingItem(item, startOver = startOver)
        override fun openLocalMediaEdition(editionId: String, startOver: Boolean) =
            this@createUxPersonalization.playLocalMediaEdition(editionId, startOver = startOver)
        override fun captureCurrentDiagnostics(slotIndex: Int): StreamDiagnosticsSnapshot? =
            this@createUxPersonalization.captureCurrentDiagnostics(slotIndex)
        override fun openChannelForDiagnostics(channel: ChannelEntity) {
            this@createUxPersonalization.openChannelInSinglePlayer(channel)
        }
        override fun getVodCaptionOffsetMs(scopeKey: String): Int? =
            storePlatform.getVodCaptionOffsetMs(scopeKey)
        override fun saveVodCaptionOffsetMs(scopeKey: String, offsetMs: Int) =
            storePlatform.saveVodCaptionOffsetMs(scopeKey, offsetMs)
        override fun updateCaptionOffsetMs(offsetMs: Long) =
            playbackEngine.updateCaptionOffsetMs(offsetMs)
        override fun activeVodCaptionScopeKey(): String? =
            singlePlayback.activeVodTrackScopeKey()
                ?: singlePlayback.activeOfflineDownload?.let { "offline_vod:${it.downloadId}" }
        override fun readGlobalCaptionStyle(): CaptionStylePrefs = bootstrap.readStoredCaptionStyle()
        override fun republishWatchNextForPreferenceChange() {
            val snap = uiStateHolder.value
            if (snap.isProfileSelectionRequired) return
            if (snap.enabledModules.plex) {
                val effRules = snap.effectiveParentRules
                val continueItems = if ((effRules.restricted && effRules.lockReplays) || snap.plex.homeSessionLocked) {
                    emptyList()
                } else {
                    snap.plex.hubs
                        .firstOrNull { it.hubIdentifier == com.dialbird.app.plex.PLEX_CONTINUE_WATCHING_HUB_ID }
                        ?.items
                        .orEmpty()
                }
                val activeBaseUrl = snap.plex.activeBaseUrl
                jobs.launchTracked(parentScope, ioDispatcher) {
                    val cfg = runCatching { plexSecretStore.getPlexConfig() }
                        .getOrDefault(com.dialbird.app.data.config.PlexConfig())
                    if (!cfg.isConfigured) return@launchTracked
                    resolvedPlexPlatform.publishWatchNext(continueItems, cfg, activeBaseUrl)
                }
            }
            catalogProjection.scheduleTvHomeWatchNextSync(catalogProjection.rawContinueWatching, force = true)
        }
    },
    toasts = toasts,
    strings = strings,
    ioDispatcher = ioDispatcher,
    mainImmediate = mainImmediate,
    nowMs = storePlatform::currentTimeMs,
    elapsedMs = storePlatform::elapsedRealtimeMs,
    introDbClientOverride = introDbClientOverride,
    speedTestRunnerOverride = speedTestRunnerOverride,
)

internal fun DialbirdStore.createUserSync(): UserSyncController = UserSyncController(
    strings = strings,
    purgeProfileDownloads = { id -> vodDownloadController.deleteAllForProfile(id) },
    parent = parentScope,
    ui = uiStateAccess,
    dbProvider = dbProvider,
    prefs = prefs,
    secretProvider = secretStore,
    userSyncSecretStore = userSyncSecretStore,
    smbSecretStore = smbSecretStore,
    toasts = toasts,
    httpClient = httpClient,
    webDavTransport = userSyncTransport,
    onSyncApplied = {
        var failed = false
        suspend fun applyStep(step: suspend () -> Unit) {
            try {
                step()
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // Never record raw exception text, which can contain private remote paths.
                failed = true
            }
        }
        applyStep { profileController.reloadProfiles() }
        applyStep { catalogProjection.reloadProfileScopedState(uiState.value.activeProfile.id) }
        applyStep { bootstrap.reloadUxAndProfilePrefs(uiState.value.activeProfile.id) }
        applyStep { bootstrap.applyUserSyncModuleInference() }
        applyStep { bootstrap.applySyncedModules() }
        applyStep { refreshPersonalizationHealth() }
        applyStep { refreshOutboxSyncStatus() }
        applyStep { refreshUnifiedWorkCopyGroups() }
        if (failed) {
            storePlatform.recordSyncFeedbackEvent(false)
            error("Synced state could not be fully applied")
        }
    },
    syncApprovalError = { pin, changes -> profileController.syncApprovalError(pin, changes) },
    profileSessionGeneration = { profileController.profileSessionGeneration },
    ioDispatcher = ioDispatcher,
    mainImmediate = mainImmediate,
)

private fun DialbirdStore.reloadActiveMediaSection(state: MainUiState) {
    when (state.activeSection) {
        NavSection.VOD_LIBRARY -> ensureOnDemandTabLoaded()
        NavSection.HOME -> {
            if (state.jellyfin.views.isEmpty() || jellyfin.jellyfinHomeStale) loadJellyfinHome()
        }
        else -> Unit
    }
}

internal fun DialbirdStore.createProfileController(): ProfileController = ProfileController(
    strings = strings,
    parent = parentScope,
    ui = uiStateAccess,
    prefs = prefs,
    parental = parental,
    dbProvider = dbProvider,
    host = object : ProfileHost {
        override suspend fun onBeforeProfileSwitchCommitted(previous: UserProfileEntity, next: UserProfileEntity) {
            withContext(mainImmediate) {
                // Never transfer paired playback or administrative access between profiles.
                if (previous.id != next.id || next.isKidsProfile || next.id == ProfileController.LOCKED_PROFILE_ID) {
                    lan.stopLanOnboarding()
                }
                // H04: Switching into a Kids profile must relock any unlocked Parental Controls session.
                if (next.isKidsProfile && uiStateHolder.value.parent.unlocked) {
                    parentalSession.parentSession++
                    uiStateHolder.update { it.copy(parent = parental.rules(unlocked = false)) }
                }
                // VP2-05: Clear profile-scoped projection caches before activeProfile publishes.
                uxPersonalization.cancelFollowedEvaluation()
                catalogProjection.clearProfileIndexes()
                singlePlayback.previousPlayedChannelId = null
                castBridge.cancelPendingCastLoad()
                plexController.cancelPendingPlaybackPlan()
                val outgoingCastTarget = castBridge.activeCastTarget
                if (activeTarget != null ||
                    singlePlayback.activeOfflineDownload != null ||
                    uiStateHolder.value.singlePlayer.isSinglePlayerOpen
                ) {
                    closeSinglePlayer(resumeGuidePreview = false)
                }
                stopGuidePreview()
                // A profile change can dismiss the picker before the new catalog is ready.
                // Stop prohibited live pictures before publishing the incoming identity.
                val outgoing = uiStateHolder.value
                val containsBlockedTile = outgoing.multiView.tileChannels.any { channel ->
                    !allowsChannelWithPrefs(channel, outgoing.parent, outgoing.channelPrefs, next)
                }
                if (containsBlockedTile) releaseMultiViewPlayers()
                if (outgoingCastTarget != null) {
                    castBridge.persistNonLiveProgress(includeJellyfin = true)
                    if (outgoingCastTarget is ActivePlaybackTarget.JellyfinItemTarget ||
                        outgoingCastTarget is ActivePlaybackTarget.PlexItemTarget ||
                        !parentalSession.isTargetAllowedByRules(
                            outgoingCastTarget,
                            uiStateHolder.value.parent,
                            uiStateHolder.value.channelPrefs,
                            next,
                        )
                    ) {
                        castBridge.stopCastPlaybackIfMatches { true }
                        singlePlayback.activeCastOwnerProfileId = null
                    }
                }
            }
            singlePlayback.awaitPendingWatchProgressWrites()
        }

        override suspend fun onProfileSwitched(previous: UserProfileEntity, next: UserProfileEntity) {
            if (uiStateHolder.value.activeProfile != next) return
            uxPersonalization.cancelFollowedEvaluation()
            epgGuide.epgIndexGen.incrementAndGet()
            jobs.cancel(ParentalSessionCoordinator.JOB_EPG_RELOAD)
            jobs.cancel(ParentalSessionCoordinator.JOB_SEARCH)
            plexController.cancelPendingPlaybackPlan()
            cancelPendingPlexDownloadResolveJobsInternal()
            catalogProjection.reloadProfileScopedState(next.id)
            if (uiStateHolder.value.activeProfile != next) return
            bootstrap.reloadUxAndProfilePrefs(next.id)
            val active = activeTarget
            val curOffline = singlePlayback.activeOfflineDownload
            val curSt = uiStateHolder.value
            val effRules = ParentalGate.effectiveRules(curSt.parent, next)
            val activeAllowed = parentalSession.isTargetAllowedByRules(active, curSt.parent, curSt.channelPrefs, next)
            val offlineAllowed = curOffline == null || canAccessOfflineDownload(curOffline, curSt.copy(activeProfile = next))
            if (!activeAllowed || !offlineAllowed) {
                withContext(mainImmediate) { closeSinglePlayer() }
            }
            val previewId = curSt.guidePreviewChannelId
            if (previewId != null && !parentalSession.allowsChannelIdWithPrefs(previewId, effRules, curSt.channelPrefs, next)) {
                withContext(mainImmediate) { stopGuidePreview() }
            }
            if (curSt.multiView.tileChannels.any { !allowsChannelWithPrefs(it, effRules, curSt.channelPrefs, next) }) {
                withContext(mainImmediate) { releaseMultiViewPlayers() }
            }
            castBridge.stopCastPlaybackIfMatches { castTarget ->
                !parentalSession.isTargetAllowedByRules(castTarget, curSt.parent, curSt.channelPrefs, next)
            }
            if (next.isKidsProfile || !next.allowedGroupsJson.isNullOrBlank() || !next.countryFilterJson.isNullOrBlank()) {
                sync.clearStartupCacheSilently()
            } else if (previous.id == ProfileController.LOCKED_PROFILE_ID && uiStateHolder.value.enabledModules.iptvLive) {
                catalogProjection.launchStartupCatalogCacheLoad()
            }
            vod.clearRepoCacheForRestriction()
            jellyfin.invalidateBrowseForRestriction()
            val lockVod = effRules.restricted && effRules.lockReplays
            val rawRecs = catalogProjection.rawRecordings
            val rawDls = catalogProjection.rawVodDownloads
            val rawReps = catalogProjection.rawReplays
            val watchlistRaw = UxPreferencesStore.readVodWatchlist(prefs, profileId = next.id)
            var jellyfinShelvesCleared = false
            withContext(mainImmediate) {
                uiStateHolder.update { cur ->
                    if (cur.activeProfile != next) return@update cur
                    val filteredRecs = parentalSession.filterRecordingsForState(rawRecs, cur)
                    val filteredDls = rawDls.filter { canAccessOfflineDownload(it, cur.copy(activeProfile = next)) }
                    val filteredWatchlist = parentalSession.filterVodWatchlistForState(watchlistRaw, cur.copy(activeProfile = next))
                    val filteredDispatcharr = dvr.visibleDispatcharrRecordings(cur.copy(activeProfile = next))
                    val filteredReplays = when {
                        lockVod -> emptyList()
                        else -> rawReps.filter {
                            ParentalGate.allowsVodCategory(it.categoryName, effRules) &&
                                ProfileController.allowsVodCategory(it.categoryName, next)
                        }
                    }
                    val nextJellyfin = if (lockVod) {
                        cur.jellyfin.copy(
                            views = emptyList(),
                            selectedViewId = null,
                            resumeItems = emptyList(),
                            nextUpItems = emptyList(),
                            latestItems = emptyList(),
                            browseItems = emptyList(),
                            searchQuery = "",
                            selectedDetailItem = null,
                            detailSeasons = emptyList(),
                            selectedSeasonId = null,
                            detailEpisodes = emptyList(),
                            sessionRevision = cur.jellyfin.sessionRevision + 1,
                        )
                    } else {
                        // P0-04: Fail closed on multi-view / restricted Jellyfin caches so
                        // cross-library items from another profile can never survive a switch.
                        val allowedViews = cur.jellyfin.views.filter {
                            ParentalGate.allowsVodCategory(it.name, effRules) &&
                                ProfileController.allowsVodCategory(it.name, next)
                        }
                        val keptViewId = cur.jellyfin.selectedViewId?.takeIf { sel ->
                            allowedViews.any { it.id == sel }
                        }
                        val restrictedOrPartialViews = effRules.restricted || next.isKidsProfile ||
                            !next.allowedGroupsJson.isNullOrBlank() ||
                            allowedViews.size < cur.jellyfin.views.size
                        val failClosedMultiView = cur.jellyfin.views.size > 1 && restrictedOrPartialViews
                        jellyfinShelvesCleared = failClosedMultiView
                        if (failClosedMultiView) {
                            cur.jellyfin.copy(
                                views = allowedViews,
                                selectedViewId = keptViewId,
                                resumeItems = emptyList(),
                                nextUpItems = emptyList(),
                                latestItems = emptyList(),
                                browseItems = emptyList(),
                                searchQuery = "",
                                selectedDetailItem = null,
                                detailSeasons = emptyList(),
                                selectedSeasonId = null,
                                detailEpisodes = emptyList(),
                                sessionRevision = cur.jellyfin.sessionRevision + 1,
                            )
                        } else {
                            fun allowsCachedJfItem(item: JellyfinItem, fallbackView: String = ""): Boolean {
                                val view = item.libraryViewName.ifBlank { fallbackView }
                                if (restrictedOrPartialViews && view.isBlank()) return false
                                return ParentalGate.allowsVodCategory(view, effRules, contentRating = item.officialRating) &&
                                    ProfileController.allowsVodCategory(view, next)
                            }
                            val keptJfDetail = cur.jellyfin.selectedDetailItem?.takeIf { allowsCachedJfItem(it) }
                            cur.jellyfin.copy(
                                views = allowedViews,
                                selectedViewId = keptViewId,
                                resumeItems = cur.jellyfin.resumeItems.filter { allowsCachedJfItem(it) },
                                nextUpItems = cur.jellyfin.nextUpItems.filter { allowsCachedJfItem(it) },
                                latestItems = cur.jellyfin.latestItems.filter { allowsCachedJfItem(it) },
                                browseItems = cur.jellyfin.browseItems.filter { allowsCachedJfItem(it) },
                                selectedDetailItem = keptJfDetail,
                                detailSeasons = if (keptJfDetail == null) emptyList() else cur.jellyfin.detailSeasons,
                                selectedSeasonId = if (keptJfDetail == null) null else cur.jellyfin.selectedSeasonId,
                                detailEpisodes = if (keptJfDetail == null) emptyList() else cur.jellyfin.detailEpisodes.filter { ep ->
                                    val view = ep.libraryViewName.ifBlank { keptJfDetail.libraryViewName }
                                    if (restrictedOrPartialViews && view.isBlank()) {
                                        false
                                    } else {
                                        ParentalGate.allowsVodCategory(
                                            view,
                                            effRules,
                                            contentRating = ParentalGate.effectiveItemRating(ep.officialRating, keptJfDetail.officialRating),
                                        ) && ProfileController.allowsVodCategory(view, next)
                                    }
                                },
                            )
                        }
                    }
                    val projected = cur.copy(
                        recordings = filteredRecs,
                        vodDownloads = filteredDls,
                        vodWatchlist = filteredWatchlist,
                        dispatcharrRecordings = filteredDispatcharr,
                        sportsReplays = filteredReplays,
                        epgSearchResults = emptyList(),
                        ftsSearchChannelIds = null,
                        outboxSyncStatus = OutboxSyncStatus(),
                        unifiedWorkCopyGroups = emptyList(),
                        iptvVod = if (lockVod) {
                            IptvVodUiState()
                        } else {
                            val allowedCats = cur.iptvVod.categories.filter {
                                ParentalGate.allowsVodItem(it.name, effRules, isAdult = it.isAdult) &&
                                    ProfileController.allowsVodCategory(it.name, next)
                            }
                            val keptCatId = cur.iptvVod.selectedCategoryId?.takeIf { sel ->
                                allowedCats.any { it.id == sel }
                            }
                            val keptItems = if (cur.iptvVod.selectedCategoryId == null || keptCatId != null) {
                                cur.iptvVod.items.filter {
                                    ParentalGate.allowsVodItem(
                                        it.categoryName,
                                        effRules,
                                        contentRating = it.rating,
                                        isAdult = it.isAdult,
                                    ) && ProfileController.allowsVodCategory(it.categoryName, next)
                                }
                            } else {
                                emptyList()
                            }
                            val keptDetail = cur.iptvVod.selectedDetail?.takeIf {
                                ParentalGate.allowsVodItem(
                                    it.item.categoryName,
                                    effRules,
                                    contentRating = it.item.rating,
                                    isAdult = it.item.isAdult,
                                ) && ProfileController.allowsVodCategory(it.item.categoryName, next)
                            }
                            cur.iptvVod.copy(
                                categories = allowedCats,
                                selectedCategoryId = keptCatId,
                                items = keptItems,
                                selectedDetail = keptDetail,
                                isLoadingDetail = if (keptDetail == null) false else cur.iptvVod.isLoadingDetail,
                            )
                        },
                        jellyfin = nextJellyfin,
                    )
                    catalogProjection.projectWatchProgress(projected, catalogProjection.allProgressRows)
                }
            }
            if (uiStateHolder.value.activeProfile != next) return
            // A load the screen started for this profile may have been cancelled or cleared above,
            // and nothing else restarts it while the same section stays open.
            withContext(mainImmediate) {
                val state = uiStateHolder.value
                if (state.activeProfile != next) return@withContext
                if (jellyfinShelvesCleared) jellyfin.jellyfinHomeStale = true
                reloadActiveMediaSection(state)
            }
            if (curSt.enabledModules.plex) {
                plexController.onAppProfileSwitched(next)
                vodDownloadController.refreshPlexSmartRules(next.id)
            }
            localMediaController.onProfileChanged(next.id)
            refreshPersonalizationHealth()
            com.dialbird.app.data.config.runSuspendCatching { refreshOutboxSyncStatus() }
            scheduleUnifiedWorkCopyGroupsRefresh()
            if (curSt.enabledModules.iptvLive) {
                val rawAll = catalogProjection.catalogIndex.channels
                if (rawAll.isNotEmpty()) {
                    catalogProjection.projectCatalogOffMain(
                        sources = curSt.sources,
                        rawAllEnabled = rawAll,
                        recomputeConnectionBudget = false,
                        rebuildEpgAndSports = true,
                        triggerPostLoadActions = false,
                    )
                } else if (curSt.hasLoadedCatalog && curSt.sources.isNotEmpty()) {
                    // The startup cache contains only the previous profile's projection.
                    catalogProjection.reloadCatalogFromDb(force = true)
                }
            }
        }

        override fun onProfilePersonalizationRemoved() = uxPersonalization.reconcileFollowAlerts()

        override fun onProfileMutated(profileId: String, deleted: Boolean) {
            if (deleted) jobs.launchTracked(parentScope, ioDispatcher) {
                catalogProjection.channelGroupingMutex.withLock { ChannelGrouping.EMPTY.save(prefs, profileId) }
            }
            userSync.recordProfileChange(profileId, deleted)
        }

        override suspend fun onPurgeProfileDownloads(profileId: String) {
            vodDownloadController.deleteAllForProfile(profileId)
        }
    },
    toasts = toasts,
    ioDispatcher = ioDispatcher,
    mainImmediate = mainImmediate,
    nowMs = storePlatform::currentTimeMs,
    defaultDispatcher = defaultDispatcher,
    elapsedMs = storePlatform::elapsedRealtimeMs,
    bootCount = storePlatform::bootCount,
)


internal fun DialbirdStore.createPlaybackHost(): PlaybackHost = object : PlaybackHost {
    override val activeTarget: ActivePlaybackTarget? get() = this@createPlaybackHost.activeTarget
    override fun isSinglePlayerOpen(): Boolean = uiStateHolder.value.singlePlayer.isSinglePlayerOpen
    override fun closeSinglePlayer() = this@createPlaybackHost.closeSinglePlayer()
    override fun stopGuidePreviewIfMatches(predicate: (ChannelEntity?) -> Boolean) =
        singlePlayback.stopGuidePreviewIfMatchesInternal(predicate)
    override fun openChannelInSinglePlayer(channel: ChannelEntity, gameId: String?) {
        this@createPlaybackHost.openChannelInSinglePlayer(channel, gameId = gameId)
    }
    override fun slot0PositionMs(): Long? =
        if (playbackEngine.hasSlot(0)) slot0HandleInternal().currentPositionMs() else null
    override fun stopCastPlaybackIfMatches(predicate: (ActivePlaybackTarget?) -> Boolean) =
        castBridge.stopCastPlaybackIfMatches(predicate)
}


internal fun DialbirdStore.createVodDownloadController(): VodDownloadController = VodDownloadController(
    strings = strings,
    parent = parentScope,
    ui = uiStateAccess,
    dbProvider = dbProvider,
    secretStore = secretStore,
    httpClient = httpClient,
    platform = resolvedVodDownloadPlatform,
    toasts = toasts,
    playback = playbackHost,
    openOfflineFile = { entity -> singlePlayback.mediaPipelines.openOfflineDownloadInPlayer(entity) },
    ioDispatcher = ioDispatcher,
    mainImmediate = mainImmediate,
    plexConfigProvider = { plexSecretStore.getPlexConfig() },
    plexRouteProvider = { plexController.currentEndpoint?.let { it.baseUrl to it.tier } },
    isPlexDownloadRoute = { cfg, url -> plexController.isDownloadRoute(cfg, url) },
    filterAccessibleDownloads = { rows, st -> rows.filter { canAccessOfflineDownload(it, st) } },
    onRawDownloadsRefreshed = { rows ->
        catalogProjection.rawVodDownloads = rows
        catalogProjection.hasLoadedVodDownloads = true
        scheduleUnifiedWorkCopyGroupsRefresh()
    },
    iptvResumeRequestResolver = { entry ->
        val cached = vod.repo?.findCachedItemOrEpisode(
            sourceId = entry.sourceId,
            itemKind = entry.itemKind,
            itemId = entry.itemId,
            seriesId = entry.seriesId,
        )
        if (cached != null) {
            singlePlayback.mediaPipelines.iptvVodRequest(cached.first, cached.second)
        } else {
            val source = dbProvider().playlistSourceDao().getById(entry.sourceId)
            val secrets = secretStore.getSecrets(entry.sourceId)
            // Standalone direct downloads have no playlist entry to rehydrate.
            if (source?.enabled == true && source.sourceType == com.dialbird.app.data.db.SourceType.M3U_PLAYLIST.name &&
                secrets.playlistUrl.isNotBlank()
            ) {
                val repo = vod.getOrCreateIptvVodRepo()
                val ua = prefs.getString("default_user_agent").orEmpty().ifBlank { StreamUrlResolver.DEFAULT_USER_AGENT }
                repo.getCategoriesAsync(source, secrets, com.dialbird.app.vod.VodKind.MOVIE, ua)
                repo.findCachedItemOrEpisode(entry.sourceId, entry.itemKind, entry.itemId, entry.seriesId)?.let {
                    singlePlayback.mediaPipelines.iptvVodRequest(it.first, it.second)
                }
            } else if (source?.enabled == true &&
                source.sourceType != com.dialbird.app.data.db.SourceType.STALKER.name &&
                entry.streamRef.isNotBlank()
            ) {
                val url = StreamUrlResolver.resolveStreamRef(entry.streamRef, secrets, useBackupDns = false)
                val allowLan = StreamUrlResolver.isSourceConfiguredOnPrivateLan(secrets)
                val safe = if (allowLan) StreamUrlResolver.isSafeHttpUrl(url) else StreamUrlResolver.isPublicNonLanHttpUrl(url)
                if (safe) {
                    val globalUa = prefs.getString("default_user_agent").orEmpty().ifBlank { StreamUrlResolver.DEFAULT_USER_AGENT }
                    val ua = com.dialbird.app.vod.IptvVodRepository.effectiveUserAgent(source, globalUa)
                    val headers = LinkedHashMap<String, String>(StreamUrlResolver.safeCustomHeadersForUrl(url, secrets))
                    ResolvedPlaybackRequest(
                        url = url,
                        userAgent = ua,
                        headers = headers,
                        allowPrivateLan = allowLan,
                    )
                } else {
                    null
                }
            } else {
                null
            }
        }
    },
)


internal fun DialbirdStore.createReminders(): ReminderController = ReminderController(
    parent = parentScope,
    ui = uiStateAccess,
    host = object : ReminderHost {
        override fun isHostForeground(): Boolean = isHostForeground
        override fun isSavedRecordingOpen(): Boolean = hostLifecycle.savedRecordingOpen
        override fun enabledChannel(channelId: String): ChannelEntity? = catalogProjection.enabledChannelsById[channelId]
        override fun hasEnabledChannel(channelId: String): Boolean = catalogProjection.enabledChannelsById.containsKey(channelId)
        override suspend fun allowsProgramme(
            reminder: com.dialbird.app.data.db.ReminderEntity,
            rules: com.dialbird.app.data.config.ParentRules,
        ): Boolean {
            return com.dialbird.app.data.config.runSuspendCatching {
                val channel = catalogProjection.enabledChannelsById[reminder.channelId]
                    ?: db.channelDao().getById(reminder.channelId)
                val pref = uiStateHolder.value.channelPrefs[reminder.channelId]
                    ?: db.channelPrefDao().getById(reminder.channelId)
                com.dialbird.app.vm.ReminderProgrammePolicy.allows(
                    db, reminder, channel, pref, rules, rules,
                )
            }.getOrDefault(false)
        }
        override fun allowsChannelId(channelId: String): Boolean = parentalSession.allowsChannelIdWithPrefs(channelId)
        override fun allowsStoredChannel(channel: ChannelEntity, customGroup: String?): Boolean =
            parentalSession.allowsChannelWithPrefs(
                channel,
                channelPrefs = mapOf(
                    channel.channelId to ChannelPrefEntity(channelId = channel.channelId, customGroup = customGroup),
                ),
            )
        override fun tune(channel: ChannelEntity, gameId: String?) {
            openChannelInSinglePlayer(channel, gameId = gameId)
        }
        override fun isHostWindowHidden(): Boolean = hostLifecycle.reminderWindowHidden
    },
    store = resolvedReminderStore,
    alarms = resolvedReminderAlarms,
    toasts = toasts,
    strings = strings,
    ioDispatcher = ioDispatcher,
    mainImmediate = mainImmediate,
    nowMs = storePlatform::currentTimeMs,
)

internal fun DialbirdStore.createDvr(): DvrController = DvrController(
    parent = parentScope,
    ui = uiStateAccess,
    host = object : DvrHost {
        override fun openSettings() = selectSection(NavSection.SETTINGS)
        override fun refreshActiveConfiguredSecrets() = refreshActiveConfiguredSecretsInternal()
        override fun resolveAuthoritativeChannel(channel: ChannelEntity): ChannelEntity =
            this@createDvr.resolveAuthoritativeChannel(channel)
        override suspend fun strictestBroadcastRating(channel: ChannelEntity, startSec: Long, endSec: Long): String =
            epgGuide.strictestBroadcastRating(channel, startSec, endSec)
        override fun allowsChannelWithPrefs(
            channel: ChannelEntity,
            rules: ParentRules,
            channelPrefs: Map<String, ChannelPrefEntity>,
            profile: UserProfileEntity,
        ): Boolean = this@createDvr.allowsChannelWithPrefs(channel, rules, channelPrefs, profile)
        override fun catalogIndex(): CatalogIndex = catalogProjection.catalogIndex
        override suspend fun ensureEffectiveGuideIds(state: MainUiState): Map<String, String> =
            epgGuide.ensureEffectiveGuideIds(state)
        override fun onLocalTrashChanged() {
            uxPersonalization.refreshUnifiedContinueWatching()
            catalogProjection.scheduleTvHomeWatchNextSync(uiStateHolder.value.continueWatching)
            scheduleUnifiedWorkCopyGroupsRefresh()
        }
        override fun recordProgressDeleted(profileId: String, itemKey: String, previousUpdatedAtMs: Long) =
            userSync.recordProgressDeleted(profileId, itemKey, previousUpdatedAtMs)
    },
    platform = resolvedDvrPlatform,
    secretStore = smbSecretStore,
    dbProvider = dbProvider,
    configMutex = configMutex,
    toasts = toasts,
    strings = strings,
    ioDispatcher = ioDispatcher,
    mainImmediate = mainImmediate,
    nowMs = storePlatform::currentTimeMs,
    sourceSecretProvider = secretStore,
)


internal fun DialbirdStore.createLocalMediaController(): LocalMediaController = LocalMediaController(
    parent = parentScope,
    dbProvider = dbProvider,
    platform = resolvedLocalMediaPlatform,
    ioDispatcher = ioDispatcher,
    nowMs = storePlatform::currentTimeMs,
    initialProfileId = uiStateHolder.value.activeProfile.id,
)

internal fun DialbirdStore.createJellyfinLiveTuner(): JellyfinLiveTuner {
    val client = JellyfinClient(httpClient = httpClient)
    return JellyfinLiveTuner(
        slots = playbackEngine.slots,
        server = object : JellyfinLiveServer {
            override suspend fun open(
                config: JellyfinConfig,
                itemId: String,
                forceTranscode: Boolean,
                onOpened: (String) -> Unit,
            ): JellyfinPlaybackPlan = client.fetchPlaybackPlanAsync(
                config = config,
                itemId = itemId,
                forceTranscode = forceTranscode,
                deviceName = jellyfin.jellyfinDeviceName(),
                deviceCapabilities = storePlatform.deviceCapabilities(),
                ffmpegAudioAvailable = playbackEngine.supportsJellyfinFfmpegAudio(),
                onLiveStreamOpened = onOpened,
            )

            override suspend fun close(config: JellyfinConfig, liveStreamId: String): Boolean =
                client.closeLiveStreamAsync(config, liveStreamId, jellyfin.jellyfinDeviceName())

            override suspend fun stopTranscode(config: JellyfinConfig, playSessionId: String) =
                client.stopActiveTranscodeAsync(config, playSessionId, jellyfin.jellyfinDeviceName())
        },
        prefs = prefs,
        config = { runCatching { jellyfinSecretStore.getJellyfinConfig() }.getOrDefault(JellyfinConfig()) },
        requestFor = { plan -> singlePlayback.mediaPipelines.buildJellyfinPlaybackRequest(plan, usingTranscode = false) },
        nowMs = storePlatform::currentTimeMs,
        serial = runCatching { ioDispatcher.limitedParallelism(1) }.getOrDefault(ioDispatcher),
        onWaitingForPreviousTuner = { waiting ->
            uiStateHolder.update { cur ->
                if (cur.waitingForPreviousTuner == waiting) cur else cur.copy(waitingForPreviousTuner = waiting)
            }
        },
        onRecoveryAction = { action: PlaybackRecoveryAction, detailCode: String ->
            uxPersonalization.recordRecoveryEvent(
                sessionId = uiStateHolder.value.singlePlayer.activeChannelId.ifBlank { "jellyfin_live_tuner" },
                selectionRevision = singlePlayback.currentSelectionRevision(),
                action = action,
                detailCode = detailCode,
            )
        },
    )
}

internal fun DialbirdStore.createJellyfin(): JellyfinController = JellyfinController(
    parent = parentScope,
    ui = uiStateAccess,
    host = object : JellyfinHost {
        override fun isHostForeground(): Boolean = isHostForeground
        override val activeCastTarget: ActivePlaybackTarget? get() = castBridge.activeCastTarget
        override val pendingCastTarget: ActivePlaybackTarget? get() = castBridge.pendingCastTarget
        override fun castPositionMs(): Long = castBridge.castProgress.value.positionMs
        override fun slot0Status(): SlotPlaybackStatus? = slotState0Internal()?.status
        override fun refreshActiveConfiguredSecrets() = refreshActiveConfiguredSecretsInternal()
        override fun cancelCastCredentialWarning() = castBridge.cancelCastCredentialWarning()
        override fun disconnectCast() = this@createJellyfin.disconnectCast()
        override suspend fun closeLiveTv() {
            sync.setJellyfinLiveTvEnabled(false)
            jellyfinLiveTuner.closeAll().join()
        }
        override fun refreshLiveTv() = sync.refreshJellyfinLiveTv()
        override fun openJellyfinPlayback(
            item: JellyfinItem,
            nextEpisode: JellyfinItem?,
            episodeQueue: List<JellyfinItem>,
            startOver: Boolean,
            forceTranscode: Boolean,
            overrideStartPositionMs: Long,
        ) = this@createJellyfin.openJellyfinPlayback(
            item = item,
            nextEpisode = nextEpisode,
            episodeQueue = episodeQueue,
            startOver = startOver,
            forceTranscode = forceTranscode,
            overrideStartPositionMs = overrideStartPositionMs,
        )
    },
    playback = playbackHost,
    platform = resolvedJellyfinPlatform,
    secretStore = jellyfinSecretStore,
    configMutex = configMutex,
    toasts = toasts,
    strings = strings,
    clientFactory = { JellyfinClient(httpClient = httpClient) },
    ioDispatcher = ioDispatcher,
    mainImmediate = mainImmediate,
    prefs = prefs,
    dbProvider = dbProvider,
)


internal fun DialbirdStore.createPlexController(): PlexController = PlexController(
    parent = parentScope,
    ui = uiStateAccess,
    host = object : PlexHost {
        override fun isHostForeground(): Boolean = isHostForeground
        override val activeCastTarget: ActivePlaybackTarget? get() = castBridge.activeCastTarget
        override val pendingCastTarget: ActivePlaybackTarget? get() = castBridge.pendingCastTarget
        override fun castPositionMs(): Long = castBridge.castProgress.value.positionMs
        override fun slot0Status(): SlotPlaybackStatus? = slotState0Internal()?.status
        override fun refreshActiveConfiguredSecrets() = refreshActiveConfiguredSecretsInternal()
        override fun cancelCastCredentialWarning() = castBridge.cancelCastCredentialWarning()
        override fun disconnectCast() = this@createPlexController.disconnectCast()
        override fun openPlexPlayback(
            item: PlexMediaItem,
            nextEpisode: PlexMediaItem?,
            episodeQueue: List<PlexMediaItem>,
            startOver: Boolean,
            modeOverride: PlexPlaybackMode?,
            overrideStartPositionMs: Long,
        ) = this@createPlexController.openPlexPlayback(
            item = item,
            nextEpisode = nextEpisode,
            episodeQueue = episodeQueue,
            startOver = startOver,
            modeOverride = modeOverride,
            overrideStartPositionMs = overrideStartPositionMs,
        )
    },
    playback = playbackHost,
    platform = resolvedPlexPlatform,
    secretStore = plexSecretStore,
    dbProvider = dbProvider,
    configMutex = configMutex,
    toasts = toasts,
    strings = strings,
    clientFactory = { PlexClient(httpClient = httpClient) },
    ioDispatcher = ioDispatcher,
    mainImmediate = mainImmediate,
    clock = storePlatform::currentTimeMs,
    onOutboxFlushed = {
        jobs.launchTracked(parentScope) {
            refreshOutboxSyncStatus()
            if (!uiStateHolder.value.enabledModules.plex) return@launchTracked
            vodDownloadController.pruneWatchedPlexDownloadsIfSynced(
                profileId = uiStateHolder.value.activeProfile.id,
            )
        }
    },
    onSmartDownloadSyncRequested = { cfg, baseUrl, tier ->
        jobs.launchTracked(parentScope) {
            if (!uiStateHolder.value.enabledModules.plex) return@launchTracked
            vodDownloadController.evaluatePlexSmartRules(cfg, baseUrl, tier)
        }
    },
    onAccountReplaced = { vodDownloadController.cancelPlexSmartSync() },
    resolveOfflineDownload = { vodDownloadController.playableOfflineDownload(it) },
    onFlushJellyfinOutbox = { jellyfin.flushOfflineProgress() },
)


internal fun DialbirdStore.createVod(): IptvVodController = IptvVodController(
    parent = parentScope,
    ui = uiStateAccess,
    playback = playbackHost,
    secretStore = secretStore,
    strings = strings,
    repoFactory = { storePlatform.createVodRepository(httpClient) },
    ioDispatcher = ioDispatcher,
)


internal fun DialbirdStore.createSports(): SportsController = SportsController(
    parent = parentScope,
    ui = uiStateAccess,
    host = object : SportsHost {
        override fun isHostForeground(): Boolean = isHostForeground
        override fun catalogGen(): Long = catalogProjection.catalogProjectionGen.get()
        override suspend fun queryChannelProgramsAsync(
            channels: List<ChannelEntity>,
            windowStartSec: Long,
            windowEndSec: Long,
        ): Map<String, List<EpgProgramEntity>> =
            epgGuide.queryChannelPrograms(channels, windowStartSec, windowEndSec)
        override suspend fun queryChannelProgramsForSportsMatchAsync(
            channels: List<ChannelEntity>,
            windowStartSec: Long,
            windowEndSec: Long,
        ): Map<String, List<EpgProgramEntity>> =
            epgGuide.queryChannelPrograms(channels, windowStartSec, windowEndSec, sportsMatchSlim = true)
        override fun scheduleTvHomeChannelSync() = catalogProjection.scheduleTvHomeChannelSync()
        override fun reclassifyLocalChannelsAsync() = catalogProjection.reclassifyLocalChannelsAsync()
        override fun onSportsMatchesUpdated() {
            if (uiStateHolder.value.enabledModules.effectiveDvr) {
                dvr.evaluateAutoDvrRules()
            }
        }
    },
    sportsConfigLoader = sportsConfigLoader,
    feedHealthStore = feedHealthStore,
    store = resolvedSportsTeamStore,
    prefs = resolvedSportsPrefs,
    espnClient = resolvedEspnFetcher,
    ioDispatcher = ioDispatcher,
    defaultDispatcher = defaultDispatcher,
    mainImmediate = mainImmediate,
    clock = storePlatform::currentTimeMs,
    strings = strings,
)


internal fun DialbirdStore.createSync(): SourceSyncController = SourceSyncController(
    parent = parentScope,
    ui = uiStateAccess,
    host = object : SourceSyncHost {
        override fun onSourceProgressRemoved(rows: List<com.dialbird.app.data.db.PlaybackProgressEntity>) =
            userSync.recordSourceProgressRemoved(rows)
        override fun openSettings() = selectSection(NavSection.SETTINGS)
        override fun isHostForeground(): Boolean = isHostForeground
        override fun catalogGen(): Long = catalogProjection.catalogProjectionGen.get()
        override fun buildUserMarketPrefs(): UserMarketPrefs = this@createSync.buildUserMarketPrefs()
        override suspend fun reloadCatalogFromDb() = catalogProjection.reloadCatalogFromDb()
        override fun rebuildEpgAndSportsIndex() = epgGuide.rebuildEpgAndSportsIndex()
        override fun refreshSportsData(force: Boolean) = this@createSync.refreshSportsData(force = force)
        override fun evaluateAutoDvrRules() {
            if (uiStateHolder.value.enabledModules.effectiveDvr) dvr.evaluateAutoDvrRules()
            uxPersonalization.evaluateFollowedProgrammesAsync()
        }
        override fun clearVodSourceCache(sourceId: String) {
            vod.clearSourceCache(sourceId)
            streamFormatHintCache.invalidateSource(sourceId)
            com.dialbird.app.data.config.HeadUnsupportedCache.shared.invalidateSource(sourceId)
        }
        override fun onGuideHealthUpdated() = this@createSync.refreshGuideHealth()
        override fun recordSyncEvent(completed: Boolean) = storePlatform.recordSyncFeedbackEvent(completed)
        override fun onSourceSecretsChanged(sourceId: String?) {
            dvr.invalidateDispatcharrCredentialCache(sourceId)
        }
        override fun evictDispatcharrLogins(baseUrl: String) {
            dvr.evictDispatcharrLogins(baseUrl)
        }
    },
    playback = playbackHost,
    platform = resolvedSourceSyncPlatform,
    prefs = resolvedSyncPrefs,
    secretStore = secretStore,
    dbProvider = dbProvider,
    syncRepositoryFactory = { syncRepository },
    configMutex = configMutex,
    toasts = toasts,
    strings = strings,
    ioDispatcher = ioDispatcher,
    mainImmediate = mainImmediate,
    nowMs = storePlatform::currentTimeMs,
    httpClient = httpClient,
    dispatcharrChangeCheckerOverride = dispatcharrChangeCheckerOverride,
)

internal fun DialbirdStore.createMultiView(): MultiViewController = MultiViewController(
    parent = parentScope,
    ui = uiStateAccess,
    host = object : MultiViewHost {
        override fun enabledChannel(channelId: String, state: MainUiState): ChannelEntity? =
            catalogProjection.enabledChannel(channelId, state)
        override fun enabledChannelsByFeedKey(canonicalKey: String, state: MainUiState): List<ChannelEntity> =
            catalogProjection.enabledChannelsByFeedKey(canonicalKey, state)
        override fun providerPenalty(sourceId: String) = reliability.penalty(sourceId)
        override fun isHostForeground(): Boolean = isHostForeground
        override fun allowsChannelWithPrefs(
            channel: ChannelEntity,
            rules: ParentRules,
            channelPrefs: Map<String, ChannelPrefEntity>,
        ): Boolean = this@createMultiView.allowsChannelWithPrefs(channel, rules, channelPrefs)
        override fun compileChannelPredicate(
            rules: ParentRules,
            channelPrefs: Map<String, ChannelPrefEntity>,
        ): (ChannelEntity) -> Boolean = parentalSession.compileChannelPredicate(rules, channelPrefs)
        override suspend fun allowsCurrentBroadcast(channel: ChannelEntity): Boolean =
            epgGuide.allowsCurrentBroadcast(this@createMultiView.resolveAuthoritativeChannel(channel))
        override fun resolveAuthoritativeChannel(channel: ChannelEntity): ChannelEntity =
            this@createMultiView.resolveAuthoritativeChannel(channel)
        override fun liveRequest(channel: ChannelEntity): ResolvedPlaybackRequest? =
            this@createMultiView.liveRequest(channel)
        override fun liveRequestAtDnsIndex(channel: ChannelEntity, backupDnsIndex: Int): ResolvedPlaybackRequest? =
            singlePlayback.liveRequestAtDnsIndex(channel, backupDnsIndex)
        override fun xtreamDnsCandidateCount(sourceId: String): Int =
            (singlePlayback.withPlaybackSecrets(sourceId) { StreamUrlResolver.resolveXtreamBaseCandidates(it).size } ?: 1)
                .coerceAtLeast(1)
        override fun currentEngineConfig(channelId: String?): PlayerEngineConfig =
            this@createMultiView.currentEngineConfig(channelId)
        override fun selectSection(section: NavSection) {
            this@createMultiView.selectSection(section)
        }
        override fun openPromotedTile(channel: ChannelEntity) =
            openPromotedTile(channel, preferredDnsIndex = 0)
        override fun openPromotedTile(channel: ChannelEntity, preferredDnsIndex: Int) {
            singlePlayback.openChannelInSinglePlayerInternal(
                channel = channel,
                feedOptions = emptyList(),
                activeFeedIdx = 0,
                gameId = null,
                originTeamKey = null,
                preservePromotedMultiView = true,
                preferredDnsIndex = preferredDnsIndex,
            )
        }
        override fun refreshActiveConfiguredSecrets() = refreshActiveConfiguredSecretsInternal()
    },
    playback = playbackHost,
    playerPool = jellyfinLiveTuner.tiles(resolvedTilePlayback),
    platform = resolvedMultiViewPlatform,
    store = resolvedMultiViewStore,
    secretStore = secretStore,
    circuitBreaker = circuitBreaker,
    configMutex = configMutex,
    toasts = toasts,
    strings = strings,
    initialDecoderCap = uiStateHolder.value.multiViewDecoderCap,
    ioDispatcher = ioDispatcher,
    defaultDispatcher = defaultDispatcher,
    mainImmediate = mainImmediate,
    nowMs = storePlatform::currentTimeMs,
).also { it.attachStreamFormatHintCache(streamFormatHintCache) }

internal fun DialbirdStore.createLan(): LanOnboardingController = LanOnboardingController(
    parent = parentScope,
    ui = uiStateAccess,
    host = object : LanHost {
        override fun openSettings() = selectSection(NavSection.SETTINGS)
        override suspend fun persistSource(source: PlaylistSourceEntity, secrets: SourceSecrets) {
            check(!uiStateHolder.value.isMutationRestricted) { str(VmStringKey.PARENTAL_ACCESS_REQUIRED) }
            sync.persistSource(source, secrets)
        }
        override fun syncSingleSource(sourceId: String) = this@createLan.syncSingleSource(sourceId)
        override suspend fun importBackupJson(raw: String, passphrase: String?, allowPlaintextCredentials: Boolean): String =
            this@createLan.importBackupJson(raw, passphrase, allowPlaintextCredentials)
        override suspend fun exportQuickClonePayload(includeCredentials: Boolean): String =
            backupRestore.exportQuickClonePayload(includeCredentials = includeCredentials)
        override suspend fun configureJellyfin(serverUrl: String, username: String, password: String): String {
            check(!uiStateHolder.value.isMutationRestricted) { str(VmStringKey.PARENTAL_ACCESS_REQUIRED) }
            return jellyfin.configureJellyfinFromLan(serverUrl, username, password)
        }
        override suspend fun configureSmb(sub: WebSmbSubmission): String {
            check(!uiStateHolder.value.isMutationRestricted) { str(VmStringKey.PARENTAL_ACCESS_REQUIRED) }
            return dvr.configureSmbFromLan(sub)
        }
        override fun timeZone(): kotlinx.datetime.TimeZone {
            val cur = uiStateHolder.value
            return localeHost.displayTimeZone(cur.useDeviceLocalTimezone, cur.manualTimezoneId)
        }
    },
    platform = resolvedLanPlatform,
    toasts = toasts,
    strings = strings,
    editorHandlerFactory = { lanEditor.buildHandler() },
    phoneFactory = { LanPhoneRemote(this) },
    ioDispatcher = ioDispatcher,
    mainImmediate = mainImmediate,
)


internal fun DialbirdStore.createCastStoreOps(): CastStoreOps = object : CastStoreOps {
    override val scope: CoroutineScope get() = parentScope
    override val ui: UiStateAccess get() = uiStateAccess
    override val playback: PlaybackHost get() = playbackHost
    override val prefs: PreferencesStore get() = this@createCastStoreOps.prefs
    override val secretStore: SourceSecretProvider get() = this@createCastStoreOps.secretStore
    override val dbProvider: () -> DialbirdDatabase get() = this@createCastStoreOps.dbProvider
    override val toasts: ToastController get() = this@createCastStoreOps.toasts
    override val strings: Strings get() = this@createCastStoreOps.strings
    override val jellyfin: JellyfinController get() = this@createCastStoreOps.jellyfin
    override val isHostForeground: Boolean get() = this@createCastStoreOps.isHostForeground
    override var activeTarget: ActivePlaybackTarget?
        get() = this@createCastStoreOps.activeTarget
        set(value) { this@createCastStoreOps.activeTarget = value }
    override var previousPlayedChannelId: String?
        get() = singlePlayback.previousPlayedChannelId
        set(value) { singlePlayback.previousPlayedChannelId = value }
    override val rawEnabledChannelsById: Map<String, ChannelEntity> get() = catalogProjection.rawEnabledChannelsById
    override val enabledChannelsById: Map<String, ChannelEntity> get() = catalogProjection.enabledChannelsById
    override val rawReplays: List<SportsReplayEntity> get() = catalogProjection.rawReplays

    override fun clearSubtitleCues() = clearSubtitleCuesInternal()
    override fun clearSavedPlayerChannelId() = storePlatform.savedStateSetString(DialbirdStoreKeys.KEY_PLAYER_CHANNEL_ID, null)
    override fun clearSleepTimer() {
        setSleepTimerEndsAtMsInternal(null)
        jobs.cancel(HostLifecycleCoordinator.JOB_SLEEP_TIMER)
    }
    override fun hasSlot0(): Boolean = playbackEngine.hasSlot(0)
    override fun hasActivePlayback(): Boolean = playbackEngine.hasActivePlayback()
    override fun pauseSlot0ForCastWarning() {
        if (playbackEngine.hasSlot(0)) {
            slot0HandleInternal().pause()
        }
    }
    override fun cancelSlot0LocalTimersBeforeCast() {
        singlePlayback.cancelSlot0Recovery()
        jobs.cancel(HostLifecycleCoordinator.JOB_AFR_RESYNC)
        jobs.cancel(HostLifecycleCoordinator.JOB_WATCH_PROGRESS)
        hostLifecycle.backgroundLiveAudioActive = false
        playbackServiceHook.stop()
    }
    override fun releaseSlot0() { playbackEngine.releaseSlot(0) }
    override fun stopGuidePreview() = this@createCastStoreOps.stopGuidePreview()
    override fun releaseMultiViewPlayers() = this@createCastStoreOps.releaseMultiViewPlayers()
    override fun selectSection(section: NavSection) = this@createCastStoreOps.selectSection(section)
    override fun updateScoreAlertPolling() = sports.updateScoreAlertPolling()
    override fun resumeSinglePlayerIfPaused() = this@createCastStoreOps.resumeSinglePlayerIfPaused()
    override fun resolveAuthoritativeChannel(channel: ChannelEntity): ChannelEntity =
        this@createCastStoreOps.resolveAuthoritativeChannel(channel)
    override fun resolveDisplayChannelTitle(channel: ChannelEntity, state: MainUiState): String =
        this@createCastStoreOps.resolveDisplayChannelTitle(channel, state)
    override fun allowsChannelWithPrefs(
        channel: ChannelEntity,
        rules: ParentRules,
        channelPrefs: Map<String, ChannelPrefEntity>,
    ): Boolean = this@createCastStoreOps.allowsChannelWithPrefs(channel, rules, channelPrefs)
    override fun isTargetAllowedByRules(target: ActivePlaybackTarget?, rules: ParentRules): Boolean =
        this@createCastStoreOps.isTargetAllowedByRules(target, rules)
    override fun currentPlexEndpointBaseUrl(): String =
        plexController.currentEndpoint?.baseUrl.orEmpty().trim()
    override fun findResidentIptvVodMatch(st: MainUiState, itemId: String) =
        this@createCastStoreOps.findResidentIptvVodMatch(st, itemId)
    override fun liveRequest(channel: ChannelEntity) = this@createCastStoreOps.liveRequest(channel)
    override fun archiveRequest(channel: ChannelEntity, program: EpgProgramEntity) =
        singlePlayback.archiveRequest(channel, program)
    override fun replayRequest(replay: SportsReplayEntity) = singlePlayback.replayRequest(replay)
    override fun iptvVodRequest(item: VodCatalogItem, episode: VodEpisodeItem?) =
        singlePlayback.mediaPipelines.iptvVodRequest(item, episode)
    override fun buildJellyfinCastRequest(target: ActivePlaybackTarget.JellyfinItemTarget) =
        singlePlayback.mediaPipelines.buildJellyfinCastRequest(target)
    override fun persistActiveNonLiveProgress(includeJellyfin: Boolean) =
        singlePlayback.persistActiveNonLiveProgress(includeJellyfin)
    override fun stopPlexTimelineHeartbeat() = plexController.stopTimelineHeartbeat()
    override fun stopActiveJellyfinSessionIfNeeded(target: ActivePlaybackTarget?, posMs: Long?, isPaused: Boolean) =
        singlePlayback.stopActiveJellyfinSessionIfNeeded(target, posMs, isPaused)
    override fun reportJellyfinProgressAsync(
        plan: JellyfinPlaybackPlan,
        positionMs: Long,
        isPaused: Boolean,
        isTranscoding: Boolean,
        stopped: Boolean,
    ) = singlePlayback.mediaPipelines.reportJellyfinProgressAsync(plan, positionMs, isPaused, isTranscoding, stopped)
    override fun bindCastProgressOwner(profileId: String?) {
        singlePlayback.activeCastOwnerProfileId = profileId
    }
    override fun confirmCastHandoff(request: ActivePlaybackTarget.CatchupProgram) {
        singlePlayback.confirmCastHandoff(request)
    }
    override fun recordRecentChannelAsync(channelId: String) {
        val profileId = singlePlayback.activeCastOwnerProfileId ?: return
        if (profileId == uiStateHolder.value.activeProfile.id && profileId != ProfileController.LOCKED_PROFILE_ID) {
            singlePlayback.recordConfirmedChannel(profileId, channelId)
        }
    }
    override fun saveWatchProgressInternal(
        itemType: String,
        itemId: String,
        title: String,
        channelId: String?,
        positionMs: Long,
        durationMs: Long,
    ) {
        val owner = singlePlayback.activeCastOwnerProfileId ?: return
        singlePlayback.saveWatchProgressInternal(itemType, itemId, title, channelId, positionMs, durationMs, profileId = owner)
    }
    override fun clearWatchProgress(itemKey: String) {
        val owner = singlePlayback.activeCastOwnerProfileId ?: return
        singlePlayback.clearWatchProgress(itemKey, owner)
    }
    override fun openChannelInSinglePlayer(
        channel: ChannelEntity,
        feedOptions: List<GameFeedOption>,
        activeFeedIdx: Int,
        gameId: String?,
        originTeamKey: String?,
    ) = this@createCastStoreOps.openChannelInSinglePlayer(channel, feedOptions, activeFeedIdx, gameId, originTeamKey)
    override fun openCatchupProgram(
        channel: ChannelEntity,
        program: EpgProgramEntity,
        gameId: String?,
        originTeamKey: String?,
        startOver: Boolean,
        overrideStartPositionMs: Long,
    ) = this@createCastStoreOps.openCatchupProgram(channel, program, gameId, originTeamKey, startOver, overrideStartPositionMs)
    override fun openSportsReplay(
        replay: SportsReplayEntity,
        gameId: String?,
        originTeamKey: String?,
        startOver: Boolean,
        overrideStartPositionMs: Long,
    ) = this@createCastStoreOps.openSportsReplay(replay, gameId, originTeamKey, startOver, overrideStartPositionMs)
    override fun openIptvVodPlayback(
        item: VodCatalogItem,
        episode: VodEpisodeItem?,
        nextEpisode: VodEpisodeItem?,
        episodeQueue: List<VodEpisodeItem>,
        startOver: Boolean,
        overrideStartPositionMs: Long,
    ) = this@createCastStoreOps.openIptvVodPlayback(item, episode, nextEpisode, episodeQueue, startOver, overrideStartPositionMs)
    override fun openJellyfinPlayback(
        item: JellyfinItem,
        nextEpisode: JellyfinItem?,
        episodeQueue: List<JellyfinItem>,
        startOver: Boolean,
        forceTranscode: Boolean,
        overrideStartPositionMs: Long,
    ) = this@createCastStoreOps.openJellyfinPlayback(
        item = item,
        nextEpisode = nextEpisode,
        episodeQueue = episodeQueue,
        startOver = startOver,
        forceTranscode = forceTranscode,
        overrideStartPositionMs = overrideStartPositionMs,
    )
    override fun advancePlexCastPart(
        target: ActivePlaybackTarget.PlexItemTarget,
        titleStartMs: Long,
        onFailure: () -> Unit,
    ): Boolean {
        singlePlayback.mediaPipelines.planPlexPlayback(
            item = target.item,
            nextEpisode = target.nextEpisode,
            episodeQueue = target.episodeQueue,
            startOver = false,
            modeOverride = target.plan.playbackMode,
            overrideStartPositionMs = titleStartMs,
            selectedAudioStreamId = target.plan.selectedAudioStreamId,
            selectedSubtitleStreamId = target.plan.selectedSubtitleStreamId,
            replacingSession = null,
            exactPosition = titleStartMs,
            castPartFailure = onFailure,
        )
        return true
    }
    override fun openPlexPlayback(
        item: PlexMediaItem,
        nextEpisode: PlexMediaItem?,
        episodeQueue: List<PlexMediaItem>,
        startOver: Boolean,
        modeOverride: PlexPlaybackMode?,
        overrideStartPositionMs: Long,
    ) = this@createCastStoreOps.openPlexPlayback(
        item = item,
        nextEpisode = nextEpisode,
        episodeQueue = episodeQueue,
        startOver = startOver,
        modeOverride = modeOverride,
        overrideStartPositionMs = overrideStartPositionMs,
    )
    override fun reportPlexTimelineTransition(
        item: PlexMediaItem,
        sessionIdentifier: String,
        state: String,
        positionMs: Long,
        durationMs: Long,
        forceOffline: Boolean,
        owner: PlexSessionOwner?,
    ) = plexController.reportTimelineTransition(
        item = item,
        sessionIdentifier = sessionIdentifier,
        state = state,
        positionMs = positionMs,
        durationMs = durationMs,
        forceOffline = forceOffline,
        owner = owner,
    )
}
