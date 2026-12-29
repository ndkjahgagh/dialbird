package com.dialbird.app.store

import com.dialbird.app.ActivePlaybackTarget
import com.dialbird.app.DialbirdStore
import com.dialbird.app.IptvVodUiState
import com.dialbird.app.MainUiState
import com.dialbird.app.NavSection
import com.dialbird.app.data.config.BackupParentalContentLimits
import com.dialbird.app.data.config.JellyfinConfig
import com.dialbird.app.data.config.ParentRules
import com.dialbird.app.data.config.ParentalGate
import com.dialbird.app.data.config.ParentalUserMessageException
import com.dialbird.app.data.config.PlexConfig
import com.dialbird.app.data.config.UxPreferencesStore
import com.dialbird.app.data.config.VodWatchlistItem
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.ChannelPrefEntity
import com.dialbird.app.data.db.PlaybackProgressEntity
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.db.UserProfileEntity
import com.dialbird.app.data.db.VodDownloadEntity
import com.dialbird.app.jellyfin.JellyfinItem
import com.dialbird.app.recording.Recording
import com.dialbird.app.vm.OfflineDownloadPolicy
import com.dialbird.app.vm.ProfileController
import com.dialbird.app.vm.withProviderTitle
import com.dialbird.app.vm.core.VmStringKey
import com.dialbird.app.vod.OfflineDownloadMetadataCodec
import com.dialbird.app.vod.VodKind
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.concurrent.Volatile

/**
 * Single policy-enforcing parental & session-lock gateway (`P0-03`, `UI-SH-P0-2`, `UI-SH-P1-00b`, `P1-19`):
 * - Centralizes `requireUnlockedMutation()` for all persistent mutators.
 * - Guards `unlockParentalWithBiometric()` against D-17 locked startup placeholder (`isProfileSelectionRequired`).
 * - Unconditionally calls `lan.stopLanOnboarding()` in `lockKidsSettings()`, `relockOnHostDeactivated()`,
 *   and `relockForPictureInPicture()` BEFORE checking `parent.enabled`.
 * - Reloads full `vodWatchlist` from `UxPreferencesStore` whenever unlocking restores partial filters.
 * - Enforces `enabledModules` inside `openWatchlistEntry()`.
 */
internal class ParentalSessionCoordinator(
    private val store: DialbirdStore,
) {
    @Volatile var parentSession: Long = 0L

    fun requireUnlockedMutation(): Boolean {
        if (!store.uiStateHolder.value.isMutationRestricted) return true
        store.showToast(store.str(VmStringKey.PARENTAL_ACCESS_REQUIRED))
        store.selectSection(NavSection.SETTINGS)
        return false
    }

    fun requireUnlockedMutationSilent(): Boolean = !store.uiStateHolder.value.isMutationRestricted

    fun canAccessOfflineDownload(
        entry: VodDownloadEntity,
        state: MainUiState = store.uiStateHolder.value,
    ): Boolean = OfflineDownloadPolicy.canAccess(entry, state)

    fun compileChannelPredicate(
        rules: ParentRules = store.uiStateHolder.value.parent,
        channelPrefs: Map<String, ChannelPrefEntity> = store.uiStateHolder.value.channelPrefs,
        profile: UserProfileEntity = store.uiStateHolder.value.activeProfile,
        sources: List<PlaylistSourceEntity> = store.uiStateHolder.value.sources,
    ): (ChannelEntity) -> Boolean {
        val effRules = ParentalGate.effectiveRules(rules, profile)
        val hasProfileGroupOrCountry = !profile.allowedGroupsJson.isNullOrBlank() || !profile.countryFilterJson.isNullOrBlank()
        val profilePredicate = if (hasProfileGroupOrCountry) ProfileController.compileChannelFilter(profile) else null
        if (!effRules.restricted && (profilePredicate == null || profilePredicate.isUnrestricted)) {
            return { true }
        }
        val sourceTypeById = if (hasProfileGroupOrCountry) {
            HashMap<String, String>(sources.size).apply {
                for (src in sources) put(src.id, src.sourceType)
            }
        } else {
            emptyMap()
        }
        val checkCountry = !profile.countryFilterJson.isNullOrBlank()
        return { channel ->
            val customGroup = channelPrefs[channel.channelId]?.customGroup
            (!effRules.restricted || ParentalGate.allowsChannel(
                channel = channel,
                rules = effRules,
                customGroup = customGroup,
            )) && (profilePredicate == null || profilePredicate.allows(
                channel = if (checkCountry) channel.withProviderTitle(store.resolveAuthoritativeChannel(channel)) else channel,
                customGroup = customGroup,
                sourceType = sourceTypeById[channel.sourceId],
            ))
        }
    }

    fun allowsChannelWithPrefs(
        channel: ChannelEntity,
        rules: ParentRules = store.uiStateHolder.value.parent,
        channelPrefs: Map<String, ChannelPrefEntity> = store.uiStateHolder.value.channelPrefs,
        profile: UserProfileEntity = store.uiStateHolder.value.activeProfile,
    ): Boolean {
        val effRules = ParentalGate.effectiveRules(rules, profile)
        val customGroup = channelPrefs[channel.channelId]?.customGroup
        if (effRules.restricted && !ParentalGate.allowsChannel(
                channel = channel,
                rules = effRules,
                customGroup = customGroup,
            )
        ) {
            return false
        }
        if (!profile.allowedGroupsJson.isNullOrBlank() || !profile.countryFilterJson.isNullOrBlank()) {
            val sourceType = store.uiStateHolder.value.sources.firstOrNull { it.id == channel.sourceId }?.sourceType
            val forProfile = if (profile.countryFilterJson.isNullOrBlank()) channel
                else channel.withProviderTitle(store.resolveAuthoritativeChannel(channel))
            if (!ProfileController.allowsChannel(forProfile, profile, customGroup, sourceType)) return false
        }
        return true
    }

    fun allowsChannelIdWithPrefs(
        channelId: String,
        rules: ParentRules = store.uiStateHolder.value.parent,
        channelPrefs: Map<String, ChannelPrefEntity> = store.uiStateHolder.value.channelPrefs,
        profile: UserProfileEntity = store.uiStateHolder.value.activeProfile,
    ): Boolean {
        val effRules = ParentalGate.effectiveRules(rules, profile)
        val hasProfileFilter = !profile.allowedGroupsJson.isNullOrBlank() || !profile.countryFilterJson.isNullOrBlank()
        if (!effRules.restricted && !hasProfileFilter) return true
        val raw = store.catalogProjection.rawEnabledChannelsById[channelId] ?: return false
        return allowsChannelWithPrefs(raw, effRules, channelPrefs, profile)
    }

    fun isTargetAllowedByRules(
        target: ActivePlaybackTarget?,
        rules: ParentRules,
        channelPrefs: Map<String, ChannelPrefEntity> = store.uiStateHolder.value.channelPrefs,
        profile: UserProfileEntity = store.uiStateHolder.value.activeProfile,
    ): Boolean {
        val effRules = ParentalGate.effectiveRules(rules, profile)
        if (target == null) return true
        val st = store.uiStateHolder.value
        return when (target) {
            is ActivePlaybackTarget.LiveChannel ->
                allowsChannelWithPrefs(target.channel, effRules, channelPrefs, profile)
            is ActivePlaybackTarget.CatchupProgram ->
                !(effRules.restricted && effRules.lockReplays) &&
                    ParentalGate.allowsEpgProgramRating(target.program.contentRating, effRules) &&
                    allowsChannelWithPrefs(target.channel, effRules, channelPrefs, profile)
            is ActivePlaybackTarget.ReplayVod ->
                !(effRules.restricted && effRules.lockReplays) &&
                    ParentalGate.allowsVodCategory(target.replay.categoryName, effRules) &&
                    ProfileController.allowsVodCategory(target.replay.categoryName, profile)
            is ActivePlaybackTarget.IptvVodItem -> {
                val cat = store.resolveVodCategoryName(target.item, st)
                !(effRules.restricted && effRules.lockReplays) &&
                    ParentalGate.allowsVodItem(
                        cat,
                        effRules,
                        contentRating = store.singlePlayback.iptvVodParentalRating(target.item, st),
                        isAdult = target.item.isAdult,
                    ) &&
                    ProfileController.allowsVodCategory(cat, profile)
            }
            is ActivePlaybackTarget.JellyfinItemTarget -> {
                val viewName = store.resolveJellyfinViewName(target.item, st)
                !(effRules.restricted && effRules.lockReplays) &&
                    ParentalGate.allowsVodCategory(viewName, effRules, contentRating = store.singlePlayback.jellyfinParentalRating(target.item, st)) &&
                    ProfileController.allowsVodCategory(viewName, profile)
            }
            is ActivePlaybackTarget.PlexItemTarget ->
                !st.plex.homeSessionLocked &&
                    !(effRules.restricted && effRules.lockReplays) &&
                    ParentalGate.allowsVodCategory(target.item.librarySectionTitle, effRules, contentRating = store.singlePlayback.plexParentalRating(target.item, st)) &&
                    ProfileController.allowsVodCategory(target.item.librarySectionTitle, profile)
        }
    }

    fun canEnterPictureInPicture(): Boolean {
        if (store.uiStateHolder.value.cast.isConnectingOrConnected) return false
        val st = store.uiStateHolder.value
        val lockedRules = ParentalGate.effectiveRules(st.parent, st.activeProfile).copy(unlocked = false)
        val target = store.activeTarget
        if (target == null) {
            val offline = store.singlePlayback.activeOfflineDownload ?: return false
            return canAccessOfflineDownload(offline, st.copy(parent = lockedRules))
        }
        return isTargetAllowedByRules(target, lockedRules, st.channelPrefs, st.activeProfile)
    }

    fun lockKidsSettings() {
        // UI-SH-P0-2: unconditionally shut down LAN onboarding/TV-clone HTTPS server on Kids lock.
        store.lan.stopLanOnboarding()
        store.profileController.lockKidsSettings()
    }

    fun relockOnHostDeactivated() {
        // UI-SH-P0-2: unconditionally stop LAN onboarding BEFORE checking parent.enabled.
        store.lan.stopLanOnboarding()
        lockKidsSettings()
        if (!store.uiStateHolder.value.parent.enabled) return
        parentSession++
        if (!store.uiStateHolder.value.parent.unlocked) return
        store.singlePlayback.promotedMultiViewSnapshot = null
        store.castBridge.castToLocalHandoffJob?.cancel()
        store.castBridge.castToLocalHandoffJob = null
        store.castBridge.pendingCastTarget = null
        store.castBridge.pendingCastStartPosMs = 0L
        store.uiStateHolder.update { it.copy(showCastCredentialWarning = false, canReturnToMultiView = false) }
        applyParentRules(store.parental.rules(unlocked = false))
    }

    fun relockForPictureInPicture() {
        // UI-SH-P0-2: unconditionally stop LAN onboarding BEFORE checking parent.enabled.
        store.lan.stopLanOnboarding()
        lockKidsSettings()
        if (!store.uiStateHolder.value.parent.enabled) return
        parentSession++
        if (!store.uiStateHolder.value.parent.unlocked) return
        if (!canEnterPictureInPicture()) {
            lockParentalControls()
            return
        }
        applyParentRules(store.parental.rules())
    }

    fun setInPictureInPictureMode(inPip: Boolean) {
        if (store.uiStateHolder.value.isInPictureInPictureMode == inPip) return
        store.uiStateHolder.update { it.copy(isInPictureInPictureMode = inPip) }
        store.reminders.syncForegroundReminderHandler()
        store.sports.setSportsForeground(store.hostLifecycle.isHostForeground && !inPip)
        if (inPip) {
            relockForPictureInPicture()
            store.reminders.stopWatcher()
            store.dismissReminderBanner(acknowledge = false)
        } else if (store.hostLifecycle.isHostForeground) {
            store.reminders.startReminderWatcher()
        }
    }

    suspend fun submitParentPin(pin: String, create: Boolean): String? = withContext(NonCancellable) {
        val generation = parentSession
        if (create && store.uiStateHolder.value.parent.enabled) return@withContext store.str(VmStringKey.PARENTAL_ALREADY_ENABLED)
        if (create && store.uiStateHolder.value.isKidsModeRestricted) return@withContext store.str(VmStringKey.PARENTAL_ACCESS_REQUIRED)
        try {
            val accepted = withContext(store.defaultDispatcher) {
                if (create) { store.parental.setPin(pin); true } else store.parental.verify(pin)
            }
            if (!accepted) store.str(VmStringKey.PARENTAL_INCORRECT_PIN) else {
                applyParentRules(
                    store.parental.rules(
                        unlocked = store.hostLifecycle.isHostForeground &&
                            !store.uiStateHolder.value.isInPictureInPictureMode &&
                            generation == parentSession,
                    ),
                )
                null
            }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            if (e is ParentalUserMessageException && !e.message.isNullOrBlank()) {
                e.message
            } else {
                store.str(VmStringKey.PARENTAL_UPDATE_FAILED)
            }
        }
    }

    fun unlockParentalWithBiometric() {
        val st = store.uiStateHolder.value
        // P0-03: never unlock parental session while D-17 cold-start locked placeholder is active.
        if (st.isProfileSelectionRequired) return
        if (!st.parent.enabled || !st.biometricParentalEnabled) return
        if (!store.hostLifecycle.isHostForeground || st.isInPictureInPictureMode) return
        applyParentRules(store.parental.rules(unlocked = true))
    }

    fun changeParentRules(rules: ParentRules) {
        val st = store.uiStateHolder.value
        // H04: Never allow parental rule mutation while Kids mode is restricted.
        if (!st.parent.unlocked || st.isKidsModeRestricted) return
        store.parental.save(rules)
        val saved = store.parental.rules(true)
        store.uiStateHolder.update { it.copy(parent = saved) }
        if (saved.enabled) {
            store.sync.clearStartupCacheSilently()
            if (saved.lockReplays) {
                store.resolvedSourceSyncPlatform.clearVodReplayCache()
            }
        } else {
            store.sync.scheduleStartupCatalogCacheSave()
        }
        store.tvHomeHook.invalidateCache()
        store.catalogProjection.scheduleTvHomeChannelSync()
        store.catalogProjection.scheduleTvHomeWatchNextSync(store.catalogProjection.rawContinueWatching)
        syncPlexWatchNextForParentalRules(ParentalGate.effectiveRules(saved, store.uiStateHolder.value.activeProfile))
        store.epgGuide.rebuildEpgAndSportsIndex()
        store.sports.updateScoreAlertPolling()
    }

    /**
     * `M17`: Re-publishes or clears launcher Plex Watch Next rows whenever parental rules change
     * (including when Live TV is off or on-demand is locked so `loadHomeHubs` will not run).
     */
    private fun syncPlexWatchNextForParentalRules(effRules: ParentRules) {
        val snap = store.uiStateHolder.value
        if (!snap.enabledModules.plex) return
        val continueItems = if (effRules.restricted && effRules.lockReplays) {
            emptyList()
        } else {
            snap.plex.hubs
                .firstOrNull { it.hubIdentifier == com.dialbird.app.plex.PLEX_CONTINUE_WATCHING_HUB_ID }
                ?.items
                .orEmpty()
        }
        val activeBaseUrl = snap.plex.activeBaseUrl
        store.jobs.launchTracked(store.parentScope, store.ioDispatcher) {
            val cfg = runCatching { store.plexSecretStore.getPlexConfig() }.getOrDefault(PlexConfig())
            if (!cfg.isConfigured) return@launchTracked
            store.resolvedPlexPlatform.publishWatchNext(continueItems, cfg, activeBaseUrl)
        }
    }

    fun disableParentalControls() {
        val st = store.uiStateHolder.value
        // H04: Never allow disabling Parental Controls while Kids mode is restricted.
        if (!st.parent.unlocked || st.isKidsModeRestricted) return
        store.parental.disable()
        store.prefs.edit { putBoolean("biometric_parental_enabled", false) }
        store.uiStateHolder.update { it.copy(biometricParentalEnabled = false) }
        store.jobs.launchTracked(store.parentScope, store.ioDispatcher) {
            store.storePlatform.deleteBiometricKey()
        }
        applyParentRules(store.parental.rules())
    }

    fun lockParentalControls() {
        lockKidsSettings()
        if (!store.uiStateHolder.value.parent.enabled) return
        parentSession++
        store.singlePlayback.promotedMultiViewSnapshot = null
        store.lan.stopLanOnboarding()
        store.castBridge.castToLocalHandoffJob?.cancel()
        store.castBridge.castToLocalHandoffJob = null
        store.jobs.cancel(JOB_GUIDE_PREVIEW)
        store.multiView.cancelHydrate()
        store.castBridge.pendingCastTarget = null
        store.castBridge.pendingCastStartPosMs = 0L
        store.uiStateHolder.update { it.copy(showCastCredentialWarning = false) }
        val lockedRules = store.parental.rules(unlocked = false)
        store.castBridge.onParentalRulesChanged(lockedRules)
        store.closeSinglePlayer()
        store.stopGuidePreview()
        store.releaseMultiViewPlayers()
        store.dismissReminderBanner(acknowledge = false)
        store.selectSection(NavSection.TV_GUIDE)
        applyParentRules(lockedRules)
    }

    fun applyParentRules(rules: ParentRules) {
        store.jobs.cancel(JOB_PARENT_FILTER)
        store.jobs.cancel(JOB_SEARCH)
        store.sports.cancelMatchJob()
        store.uxPersonalization.cancelFollowedEvaluation()
        store.jobs.cancel(JOB_EPG_RELOAD)
        store.epgGuide.epgIndexGen.incrementAndGet()
        store.multiView.cancelBudgetRefresh()
        store.catalogProjection.catalogProjectionGen.incrementAndGet()
        store.sports.catalogIndex = null
        store.sports.invalidateMatchCache()
        val curSnap = store.uiStateHolder.value
        val effRules = ParentalGate.effectiveRules(rules, curSnap.activeProfile)
        if (effRules.enabled) {
            store.sync.clearStartupCacheSilently()
            if (effRules.lockReplays) {
                store.resolvedSourceSyncPlatform.clearVodReplayCache()
            }
            if (effRules.restricted) {
                store.castBridge.onParentalRulesChanged(effRules)
                store.castBridge.stopCastPlaybackIfMatches { castTarget ->
                    !isTargetAllowedByRules(castTarget, rules, curSnap.channelPrefs, curSnap.activeProfile)
                }
                store.jellyfin.cancelAuthForRestriction()
                store.plexController.cancelAuth()
                if (effRules.lockReplays || effRules.groups.isNotEmpty() || effRules.blockAdult || effRules.maxRating != null) {
                    store.vod.cancelJobsForRestriction()
                    store.jellyfin.invalidateBrowseForRestriction()
                    store.vod.clearRepoCacheForRestriction()
                    store.jellyfin.client?.clearCache()
                    store.plexController.getOrCreateClient().clearCache()
                    store.storePlatform.shutdownJellyfinImageLoader()
                    store.resolvedPlexPlatform.clearPlexArtworkAuth()
                }
                val activeOfflineDisallowed = store.singlePlayback.activeOfflineDownload?.let {
                    !canAccessOfflineDownload(it, curSnap.copy(parent = rules))
                } == true
                if (!isTargetAllowedByRules(store.activeTarget, rules, curSnap.channelPrefs, curSnap.activeProfile) || activeOfflineDisallowed) {
                    store.closeSinglePlayer(resumeGuidePreview = false)
                }
                val previewId = store.uiStateHolder.value.guidePreviewChannelId
                val curAfterClose = store.uiStateHolder.value
                if (store.jobs.isActive(JOB_GUIDE_PREVIEW) ||
                    (previewId != null && !allowsChannelIdWithPrefs(previewId, effRules, curAfterClose.channelPrefs, curAfterClose.activeProfile))
                ) {
                    store.stopGuidePreview()
                }
                if (curSnap.multiView.tileChannels.any { !allowsChannelWithPrefs(it, effRules, curSnap.channelPrefs, curSnap.activeProfile) }) {
                    store.releaseMultiViewPlayers()
                }
            }
        }
        val curReplays = store.catalogProjection.rawReplays
        val curRecs = store.catalogProjection.rawRecordings
        val curDownloads = store.catalogProjection.rawVodDownloads
        // P1-19: always reload full watchlist from prefs when not lockReplays-restricted so partially-filtered items restore on unlock.
        val restoredWatchlist = if (!(effRules.restricted && effRules.lockReplays)) {
            UxPreferencesStore.readVodWatchlist(store.prefs, profileId = curSnap.activeProfile.id)
        } else {
            emptyList()
        }
        if (effRules.restricted) {
            store.catalogProjection.clearProfileIndexes()
        }
        store.uiStateHolder.update { cur ->
            val lockVod = effRules.restricted && effRules.lockReplays
            val filterVodByGroups = effRules.restricted && !effRules.lockReplays &&
                (effRules.groups.isNotEmpty() || effRules.blockAdult || effRules.maxRating != null)
            val filteredIptvVod = when {
                lockVod -> IptvVodUiState()
                filterVodByGroups -> {
                    val allowedCats = cur.iptvVod.categories.filter {
                        ParentalGate.allowsVodItem(it.name, effRules, isAdult = it.isAdult) &&
                            ProfileController.allowsVodCategory(it.name, cur.activeProfile)
                    }
                    val selCatAllowed = cur.iptvVod.selectedCategoryId?.let { selId -> allowedCats.any { it.id == selId } } ?: false
                    val allowedItems = if (cur.iptvVod.selectedCategoryId == null || selCatAllowed) {
                        cur.iptvVod.items.filter {
                            ParentalGate.allowsVodItem(it.categoryName, effRules, contentRating = it.rating, isAdult = it.isAdult) &&
                                ProfileController.allowsVodCategory(it.categoryName, cur.activeProfile)
                        }
                    } else emptyList()
                    val allowedDetail = cur.iptvVod.selectedDetail?.takeIf {
                        ParentalGate.allowsVodItem(it.item.categoryName, effRules, contentRating = it.item.rating, isAdult = it.item.isAdult) &&
                            ProfileController.allowsVodCategory(it.item.categoryName, cur.activeProfile)
                    }
                    cur.iptvVod.copy(
                        categories = allowedCats,
                        selectedCategoryId = if (selCatAllowed) cur.iptvVod.selectedCategoryId else null,
                        items = allowedItems,
                        isLoadingCategories = false,
                        isLoadingItems = false,
                        selectedDetail = allowedDetail,
                        isLoadingDetail = if (allowedDetail == null) false else cur.iptvVod.isLoadingDetail,
                    )
                }
                else -> cur.iptvVod
            }
            val nextJellyfin = when {
                lockVod -> cur.jellyfin.copy(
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
                filterVodByGroups -> cur.jellyfin.copy(
                    views = cur.jellyfin.views.filter { ParentalGate.allowsVodCategory(it.name, effRules) },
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
                else -> cur.jellyfin
            }
            val nextPlex = when {
                lockVod -> cur.plex.copy(
                    sections = emptyList(),
                    selectedSectionKey = null,
                    hubs = emptyList(),
                    sectionItems = emptyList(),
                    detailItem = null,
                    detailChildren = emptyList(),
                    searchQuery = "",
                    searchResults = emptyList(),
                    sessionRevision = cur.plex.sessionRevision + 1,
                )
                filterVodByGroups -> cur.plex.copy(
                    sections = cur.plex.sections.filter { ParentalGate.allowsVodCategory(it.title, effRules) },
                    selectedSectionKey = null,
                    hubs = emptyList(),
                    sectionItems = emptyList(),
                    detailItem = null,
                    detailChildren = emptyList(),
                    searchQuery = "",
                    searchResults = emptyList(),
                    sessionRevision = cur.plex.sessionRevision + 1,
                )
                else -> cur.plex
            }
            val stateWithRules = cur.copy(parent = rules)
            val filteredRecs = filterRecordingsForState(curRecs.ifEmpty { cur.recordings }, stateWithRules)
            val filteredDownloads = curDownloads.filter { canAccessOfflineDownload(it, stateWithRules) }
            val filteredWatchlist = filterVodWatchlistForState(restoredWatchlist, stateWithRules)
            val filteredDispatcharr = store.dvr.visibleDispatcharrRecordings(stateWithRules)
            val base = cur.copy(
                parent = rules,
                activeSection = if (lockVod && cur.activeSection == NavSection.VOD_LIBRARY) {
                    DialbirdStore.resolveEnabledSection(NavSection.TV_GUIDE, cur.enabledModules, showOnDemandTab = false)
                } else {
                    cur.activeSection
                },
                selectedBucket = null,
                recordings = filteredRecs,
                vodDownloads = filteredDownloads,
                vodWatchlist = filteredWatchlist,
                sportsReplays = when {
                    lockVod -> emptyList()
                    else -> curReplays.filter {
                        ParentalGate.allowsVodCategory(it.categoryName, effRules) &&
                            ProfileController.allowsVodCategory(it.categoryName, cur.activeProfile)
                    }
                },
                iptvVod = filteredIptvVod,
                jellyfin = nextJellyfin,
                plex = nextPlex,
                dispatcharrRecordings = filteredDispatcharr,
                epgSearchResults = emptyList(),
                liveNowSearchResults = emptyList(),
                ftsSearchChannelIds = null,
                directorySearchQuery = "",
                guideSearchQuery = "",
                games = emptyList(),
                myTeams = emptyList(),
                showOnboardingOverlay = if (cur.onboardingCompleted) false else cur.showOnboardingOverlay,
                canReturnToMultiView = false,
                pendingOpenRecordingId = null,
            )
            if (effRules.restricted) {
                base.copy(
                    hasLoadedCatalog = false,
                    catalogFromDatabase = false,
                    allEnabledChannels = emptyList(),
                    visibleChannels = emptyList(),
                    catalogRevision = cur.catalogRevision + 1L,
                    buckets = emptyList(),
                    availableCustomGroups = emptyList(),
                    continueWatching = emptyList(),
                    progressByKey = emptyMap(),
                    unifiedContinueWatching = emptyList(),
                    epgByChannelId = emptyMap(),
                    replayWindowProgramsByChannelId = emptyMap(),
                    upcomingFollowedMatches = emptyList(),
                    providerEvents = emptyList(),
                    activeScoreAlert = null,
                )
            } else {
                base
            }
        }
        // Called directly as well as from the state observer: a relock can be the last code to run before suspension.
        store.reminders.reconcileDeliveryAccess()
        if (curSnap.effectiveParentRules.restricted && !effRules.restricted) {
            store.jellyfin.jellyfinHomeStale = true
            val source = curSnap.vodCapableSources.firstOrNull { it.id == curSnap.iptvVod.selectedSourceId }
            if (source != null && curSnap.enabledModules.iptvVod) {
                store.vod.loadIptvVodCategoriesInternal(source, curSnap.iptvVod.selectedKind, forceRefresh = true)
            }
        }
        val postUpdateGen = store.catalogProjection.catalogProjectionGen.incrementAndGet()
        val shouldResyncJellyfinAuth = curSnap.enabledModules.jellyfin && curSnap.jellyfin.isConfigured && !(effRules.restricted && effRules.lockReplays)
        val shouldResyncPlexAuth = curSnap.enabledModules.plex && curSnap.plex.isConfigured && !(effRules.restricted && effRules.lockReplays)
        val resyncSessionGen = store.jellyfin.jellyfinSessionGen.get()
        val resyncPlexGen = store.plexController.plexSessionGen.get()
        store.jobs.launchKeyed(store.parentScope, JOB_PARENT_FILTER) {
            if (shouldResyncJellyfinAuth) {
                launch(store.ioDispatcher) {
                    val cfg = runCatching { store.jellyfinSecretStore.getJellyfinConfig() }.getOrDefault(JellyfinConfig())
                    val curRules = store.uiStateHolder.value.effectiveParentRules
                    if (cfg.isConfigured &&
                        store.jellyfin.jellyfinSessionGen.get() == resyncSessionGen &&
                        !(curRules.restricted && curRules.lockReplays)
                    ) {
                        store.jellyfin.syncJellyfinArtworkAuth(cfg)
                    }
                }
            }
            if (shouldResyncPlexAuth) {
                launch(store.ioDispatcher) {
                    val pCfg = runCatching { store.plexSecretStore.getPlexConfig() }.getOrDefault(PlexConfig())
                    val curRules = store.uiStateHolder.value.effectiveParentRules
                    if (pCfg.isConfigured &&
                        store.plexController.plexSessionGen.get() == resyncPlexGen &&
                        !(curRules.restricted && curRules.lockReplays)
                    ) {
                        store.plexController.syncPlexArtworkAuth(pCfg)
                        store.plexController.bumpHomeRevision()
                    }
                }
            }
            val latestState = store.uiStateHolder.value
            if (latestState.parent != rules) return@launchKeyed
            if (store.catalogProjection.catalogProjectionGen.get() != postUpdateGen && latestState.hasLoadedCatalog) return@launchKeyed
            if (!store.uiStateHolder.value.enabledModules.iptvLive) {
                val cwItems = store.catalogProjection.allProgressRows
                withContext(store.mainImmediate) {
                    store.uiStateHolder.update { cur -> store.catalogProjection.projectWatchProgress(cur, cwItems) }
                }
                return@launchKeyed
            }
            val cachedRaw = store.catalogProjection.catalogIndex.channels
            when {
                cachedRaw.isNotEmpty() -> {
                    store.catalogProjection.projectCatalogOffMain(
                        sources = store.uiStateHolder.value.sources,
                        rawAllEnabled = cachedRaw,
                        recomputeConnectionBudget = true,
                        rebuildEpgAndSports = true,
                        triggerPostLoadActions = false,
                    )
                }
                curSnap.allEnabledChannels.isNotEmpty() -> {
                    store.catalogProjection.projectCatalogOffMain(
                        sources = curSnap.sources,
                        rawAllEnabled = curSnap.allEnabledChannels,
                        recomputeConnectionBudget = true,
                        rebuildEpgAndSports = true,
                        triggerPostLoadActions = false,
                    )
                }
                else -> store.catalogProjection.reloadCatalogFromDb(force = true)
            }
        }
        store.tvHomeHook.invalidateCache()
        syncPlexWatchNextForParentalRules(effRules)
        store.sports.updateScoreAlertPolling()
    }

    fun restoreParentalContentLimits(limits: BackupParentalContentLimits?) {
        limits ?: return
        val st = store.uiStateHolder.value
        if (st.isMutationRestricted) return
        val current = st.parent
        val next = current.copy(
            blockAdult = limits.blockAdult,
            maxRating = ParentalGate.normalizeMaxRatingChoice(limits.maxRating),
        )
        if (next.blockAdult == current.blockAdult && next.maxRating == current.maxRating) return
        if (current.unlocked) {
            changeParentRules(next)
            return
        }
        if (current.enabled) return
        store.parental.save(next)
        store.uiStateHolder.update { it.copy(parent = store.parental.rules(unlocked = false)) }
    }

    fun openWatchlistEntry(entry: VodWatchlistItem) {
        val st = store.uiStateHolder.value
        val effRules = ParentalGate.effectiveRules(st.parent, st.activeProfile)
        if (effRules.restricted && effRules.lockReplays) {
            store.selectSection(NavSection.SETTINGS)
            return
        }
        if (!st.showOnDemandTab) return
        if (entry.profileId.isNotBlank() && entry.profileId != st.activeProfile.id) return
        val itemRating = entry.contentRating.trim()
        val itemCategory = entry.categoryName.trim()
        val hasRatingCeiling = effRules.restricted && !effRules.maxRating.isNullOrBlank()
        val hasGroupGate = (effRules.restricted && effRules.groups.isNotEmpty()) ||
            !st.activeProfile.allowedGroupsJson.isNullOrBlank()
        if (effRules.restricted) {
            if (hasRatingCeiling && itemRating.isEmpty()) return
            if (itemRating.isNotEmpty()) {
                if (!ParentalGate.allowsRating(itemRating, effRules)) return
                if (effRules.blockAdult && ParentalGate.isAdultCategory(itemRating)) return
            }
            if (effRules.blockAdult && ParentalGate.isAdultCategory(entry.title)) return
        }
        if (hasGroupGate || itemCategory.isNotEmpty()) {
            if (!ParentalGate.allowsVodCategory(itemCategory, effRules, itemRating.ifEmpty { null }) ||
                !ProfileController.allowsVodCategory(itemCategory, st.activeProfile)
            ) {
                return
            }
        }
        val kindLower = entry.itemKind.lowercase()
        val isPlex = "plex" in kindLower || entry.sourceId == "plex"
        val isJellyfin = !isPlex && ("jellyfin" in kindLower || entry.sourceId == "jellyfin")
        val entryServer = entry.serverIdentity.trim()
        val entryUser = entry.userIdentity.trim()
        when {
            isPlex -> {
                // UI-SH-P1-00b: enforce enabledModules before opening Plex watchlist entry.
                if (!st.enabledModules.plex || st.plex.homeSessionLocked) return
                val activeServer = st.plex.serverMachineId.trim()
                if (entryServer.isNotEmpty() && activeServer.isNotEmpty() && entryServer != activeServer) return
                val activeUser = st.plex.activeHomeUserUuid.trim()
                if (entryUser.isNotEmpty()) {
                    if (!entryUser.equals(activeUser, ignoreCase = true)) return
                } else if (entryServer.isNotEmpty() && activeUser.isNotEmpty()) {
                    return
                }
                val plexItem = st.plex.hubs.asSequence().flatMap { it.items.asSequence() }
                    .plus(st.plex.sectionItems.asSequence())
                    .plus(st.plex.searchResults.asSequence())
                    .firstOrNull { it.ratingKey == entry.itemId }
                if (plexItem != null) {
                    if (!ParentalGate.allowsVodCategory(plexItem.librarySectionTitle, effRules, plexItem.contentRating) ||
                        !ProfileController.allowsVodCategory(plexItem.librarySectionTitle, st.activeProfile)
                    ) return
                    store.selectOnDemandSource("plex")
                    store.selectSection(NavSection.VOD_LIBRARY)
                    store.openPlexItemDetail(plexItem)
                } else {
                    store.selectOnDemandSource("plex")
                    store.selectSection(NavSection.VOD_LIBRARY)
                    store.searchPlex(entry.title)
                }
            }
            isJellyfin -> {
                // UI-SH-P1-00b: enforce enabledModules before opening Jellyfin watchlist entry.
                if (!st.enabledModules.jellyfin) return
                if (entryServer.isNotEmpty()) {
                    if (!st.jellyfin.isConfigured) return
                    val activeServer = OfflineDownloadMetadataCodec.canonicalizeServerUrl(st.jellyfin.serverUrl)
                    if (OfflineDownloadMetadataCodec.canonicalizeServerUrl(entryServer) != activeServer) return
                }
                val activeUser = st.jellyfin.userId.trim()
                if (entryUser.isNotEmpty() && !entryUser.equals(activeUser, ignoreCase = true)) return
                val residentItems = st.jellyfin.resumeItems + st.jellyfin.nextUpItems + st.jellyfin.latestItems + st.jellyfin.browseItems
                // A series is saved from any of its episodes, so often only an episode of it is loaded.
                val jfItem = residentItems.firstOrNull { it.id == entry.itemId }
                    ?: residentItems.firstOrNull { it.type.equals("Episode", ignoreCase = true) && it.seriesId == entry.itemId }
                        ?.let { episode ->
                            JellyfinItem(
                                id = episode.seriesId,
                                name = episode.seriesName.ifBlank { entry.title },
                                type = "Series",
                                officialRating = store.singlePlayback.jellyfinParentalRating(episode, st),
                                libraryViewName = store.resolveJellyfinViewName(episode, st),
                            )
                        }
                if (jfItem != null) {
                    val viewName = store.resolveJellyfinViewName(jfItem, st)
                    if (!ParentalGate.allowsVodCategory(viewName, effRules, jfItem.officialRating) ||
                        !ProfileController.allowsVodCategory(viewName, st.activeProfile)
                    ) return
                    store.selectOnDemandSource("jellyfin")
                    store.selectSection(NavSection.VOD_LIBRARY)
                    store.openJellyfinDetail(jfItem)
                } else {
                    store.selectOnDemandSource("jellyfin")
                    store.selectSection(NavSection.VOD_LIBRARY)
                    store.updateJellyfinSearchQuery(entry.title)
                }
            }
            else -> {
                // UI-SH-P1-00b: enforce enabledModules before opening IPTV VOD watchlist entry.
                if (!st.enabledModules.iptvVod || (effRules.restricted && effRules.blockAdult && entry.isAdult != false)) return
                val vodMatch = st.iptvVod.items.firstOrNull {
                    (it.id == entry.itemId || it.providerItemId == entry.itemId) &&
                        (entry.sourceId.isBlank() || it.sourceId == entry.sourceId)
                }
                if (vodMatch != null) {
                    val effCat = store.resolveVodCategoryName(vodMatch, st)
                    if (!ParentalGate.allowsVodItem(effCat, effRules, vodMatch.rating, vodMatch.isAdult) ||
                        !ProfileController.allowsVodCategory(effCat, st.activeProfile)
                    ) return
                    store.selectOnDemandSource(vodMatch.sourceId)
                    store.selectSection(NavSection.VOD_LIBRARY)
                    store.openIptvVodDetail(vodMatch)
                } else {
                    if (entry.sourceId.isNotBlank()) {
                        store.selectOnDemandSource(entry.sourceId)
                    }
                    store.selectSection(NavSection.VOD_LIBRARY)
                    store.vod.openSavedItem(
                        entry.sourceId.ifBlank { st.iptvVod.selectedSourceId.orEmpty() }, entry.itemId,
                        if ("series" in kindLower) VodKind.SERIES else VodKind.MOVIE, entry.title,
                    )
                }
            }
        }
    }

    private class EpgPreferenceCache(
        val channels: List<ChannelEntity>,
        val rules: ParentRules,
        val preferences: Map<String, ChannelPrefEntity>,
        val sanitized: Map<String, ChannelPrefEntity>,
    )
    private val epgPreferenceCache = com.dialbird.app.vm.core.VmAtomicReference<EpgPreferenceCache?>(null)

    fun sanitizeChannelPrefsForParental(
        chPrefs: Map<String, ChannelPrefEntity>,
        rules: ParentRules,
    ): Map<String, ChannelPrefEntity> {
        if (!rules.restricted || chPrefs.isEmpty() || chPrefs.values.none { it.customEpgTvgId.isNotBlank() }) {
            return chPrefs
        }
        val rawChannels = store.catalogProjection.catalogIndex.channels
        if (rawChannels.isEmpty()) {
            val sanitized = HashMap<String, ChannelPrefEntity>(chPrefs.size)
            for ((chId, pref) in chPrefs) {
                sanitized[chId] = if (pref.customEpgTvgId.isNotBlank()) pref.copy(customEpgTvgId = "") else pref
            }
            return sanitized
        }
        epgPreferenceCache.get()?.let { cached ->
            if (cached.channels === rawChannels && cached.rules == rules && cached.preferences === chPrefs) return cached.sanitized
        }
        fun cache(result: Map<String, ChannelPrefEntity>): Map<String, ChannelPrefEntity> {
            epgPreferenceCache.set(EpgPreferenceCache(rawChannels, rules, chPrefs, result))
            return result
        }
        val blockedCustomTvgs = HashSet<String>()
        val allowedNativeTvgs = HashSet<String>()
        for (ch in rawChannels) {
            val tvg = ch.tvgIdLower
            if (tvg.isEmpty()) continue
            if (ParentalGate.allowsChannel(ch, rules, chPrefs[ch.channelId]?.customGroup)) {
                allowedNativeTvgs.add(tvg)
            } else {
                blockedCustomTvgs.add(tvg)
            }
        }
        if (blockedCustomTvgs.isEmpty()) return cache(chPrefs)
        var mutated = false
        val sanitized = HashMap<String, ChannelPrefEntity>(chPrefs.size)
        for ((chId, pref) in chPrefs) {
            val rawCustomTvg = pref.customEpgTvgId.trim().lowercase()
            if (rawCustomTvg.isNotEmpty() && rawCustomTvg in blockedCustomTvgs && rawCustomTvg !in allowedNativeTvgs) {
                sanitized[chId] = pref.copy(customEpgTvgId = "")
                mutated = true
            } else {
                sanitized[chId] = pref
            }
        }
        return cache(if (mutated) sanitized else chPrefs)
    }

    fun filterRecordingsForState(
        recordings: List<Recording>,
        state: MainUiState,
    ): List<Recording> {
        if (recordings.isEmpty()) return emptyList()
        val effRules = ParentalGate.effectiveRules(state.parent, state.activeProfile)
        val hasProfileGroupFilter = !state.activeProfile.allowedGroupsJson.isNullOrBlank()
        val hasProfileCountryFilter = ProfileController.parseCountryFilter(state.activeProfile.countryFilterJson)?.isActive == true
        if (!effRules.restricted && !hasProfileGroupFilter && !hasProfileCountryFilter) return recordings
        val raw = store.catalogProjection.catalogIndex.ifEmpty(state.allEnabledChannels)
        val sourceTypesById = if (hasProfileCountryFilter) state.sources.associate { it.id to it.sourceType } else emptyMap()
        val profilePredicate = if (hasProfileGroupFilter || hasProfileCountryFilter) {
            ProfileController.compileChannelFilter(state.activeProfile)
        } else {
            null
        }
        return recordings.filter { rec ->
            if (effRules.restricted && !ParentalGate.allowsRecording(
                    recording = rec,
                    channelsById = raw.byId,
                    rules = effRules,
                    channelPrefs = state.channelPrefs,
                    channelsByFeedKey = if (rec.sourceId == Recording.NAS_SHARED_SOURCE_ID && rec.feedKey.isNotBlank() && rec.channelId !in raw.byId) raw.byFeedKey else null,
                    channelsByNormTitle = if (rec.sourceId == Recording.NAS_SHARED_SOURCE_ID && rec.channelId !in raw.byId) raw.byNormTitle else null,
                )
            ) {
                return@filter false
            }
            if (profilePredicate != null) {
                val ch = raw.byId[rec.channelId]
                if (ch != null) {
                    profilePredicate.allows(
                        channel = ch,
                        customGroup = state.channelPrefs[ch.channelId]?.customGroup,
                        sourceType = sourceTypesById[ch.sourceId],
                    )
                } else if (rec.sourceId == Recording.NAS_SHARED_SOURCE_ID) {
                    !hasProfileCountryFilter &&
                        (!hasProfileGroupFilter || ProfileController.allowsVodCategory(rec.groupKey, state.activeProfile))
                } else {
                    false
                }
            } else {
                true
            }
        }
    }

    fun filterVodWatchlistForState(
        items: List<VodWatchlistItem>,
        state: MainUiState,
    ): List<VodWatchlistItem> = visibleWatchlist(items, state)

    fun filterContinueWatchingForParent(
        items: List<PlaybackProgressEntity>,
        parent: ParentRules,
        recordings: List<Recording>,
        channelPrefs: Map<String, ChannelPrefEntity> = emptyMap(),
        activeProfile: UserProfileEntity = store.uiStateHolder.value.activeProfile,
        vodDownloads: List<VodDownloadEntity> = store.catalogProjection.currentRawDownloads(store.uiStateHolder.value),
        stateForOfflineCheck: MainUiState = store.uiStateHolder.value.copy(parent = parent, activeProfile = activeProfile),
        raw: CatalogIndex = store.catalogProjection.catalogIndex.ifEmpty(stateForOfflineCheck.allEnabledChannels),
    ): List<PlaybackProgressEntity> {
        val effRules = ParentalGate.effectiveRules(parent, activeProfile)
        var needSharedFeedLookup = false
        var needSharedTitleLookup = false
        if (effRules.restricted && items.isNotEmpty()) {
            for (rec in recordings) {
                if (rec.sourceId == Recording.NAS_SHARED_SOURCE_ID && rec.channelId !in raw.byId) {
                    needSharedTitleLookup = true
                    if (rec.feedKey.isNotBlank()) {
                        needSharedFeedLookup = true
                        break
                    }
                }
            }
        }
        val parentFiltered = ParentalGate.filterContinueWatching(
            items = items,
            rules = effRules,
            recordings = recordings,
            allEnabledChannels = raw.channels,
            channelPrefs = channelPrefs,
            channelsByIdOverride = raw.byId,
            channelsByFeedKey = if (needSharedFeedLookup) raw.byFeedKey else null,
            channelsByNormTitle = if (needSharedTitleLookup) raw.byNormTitle else null,
        )
        val hasProfileGroupFilter = !activeProfile.allowedGroupsJson.isNullOrBlank()
        val hasProfileCountryFilter = ProfileController.parseCountryFilter(activeProfile.countryFilterJson)?.isActive == true
        val profilePredicate = if (hasProfileGroupFilter || hasProfileCountryFilter) {
            ProfileController.compileChannelFilter(activeProfile)
        } else {
            null
        }
        val sourceTypesById = if (hasProfileCountryFilter) {
            stateForOfflineCheck.sources.associate { it.id to it.sourceType }
        } else {
            emptyMap()
        }
        val downloadsById = if (vodDownloads.isNotEmpty()) vodDownloads.associateBy { it.downloadId } else emptyMap()
        return parentFiltered.filter { item ->
            if (item.profileId != activeProfile.id) return@filter false
            val typeLower = item.itemType.lowercase()
            when {
                typeLower == "offline_vod" -> {
                    val dl = downloadsById[item.itemId]
                    dl != null && canAccessOfflineDownload(dl, stateForOfflineCheck)
                }
                typeLower == "iptv_vod" -> {
                    if (effRules.hasRatingCeiling) {
                        val vodMatch = store.findResidentIptvVodMatch(stateForOfflineCheck, item.itemId) ?: return@filter false
                        if (!ParentalGate.allowsRating(store.singlePlayback.iptvVodParentalRating(vodMatch.first, stateForOfflineCheck), effRules)) {
                            return@filter false
                        }
                    }
                    val cat = item.channelId?.trim().orEmpty()
                    !hasProfileGroupFilter || ProfileController.allowsVodCategory(cat, activeProfile)
                }
                item.channelId != null -> {
                    if (profilePredicate == null) return@filter true
                    val ch = raw.byId[item.channelId] ?: return@filter false
                    profilePredicate.allows(
                        channel = ch,
                        customGroup = channelPrefs[ch.channelId]?.customGroup,
                        sourceType = sourceTypesById[ch.sourceId],
                    )
                }
                else -> !hasProfileGroupFilter
            }
        }
    }

    companion object {
        // Apply the same policy *before* each UI publication, including preference reloads
        // and edits that read the whole stored list while a profile is restricted.
        internal fun visibleWatchlist(
            items: List<VodWatchlistItem>,
            state: MainUiState,
        ): List<VodWatchlistItem> {
            if (items.isEmpty()) return emptyList()
            val effRules = ParentalGate.effectiveRules(state.parent, state.activeProfile)
            if (effRules.restricted && effRules.lockReplays) return emptyList()
            val profileId = state.activeProfile.id
            val hasGroupGate = (effRules.restricted && effRules.groups.isNotEmpty()) ||
                !state.activeProfile.allowedGroupsJson.isNullOrBlank()
            val hasRatingCeiling = effRules.restricted && !effRules.maxRating.isNullOrBlank()
            return items.filter { item ->
                if (item.deleted) return@filter false
                if (item.profileId.isNotBlank() && item.profileId != profileId) return@filter false
                val itemRating = item.contentRating.trim()
                val itemCategory = item.categoryName.trim()
                if (effRules.restricted) {
                    if (hasRatingCeiling && itemRating.isEmpty()) return@filter false
                    if (itemRating.isNotEmpty()) {
                        if (!ParentalGate.allowsRating(itemRating, effRules)) return@filter false
                        if (effRules.blockAdult && ParentalGate.isAdultCategory(itemRating)) return@filter false
                    }
                }
                if (hasGroupGate || itemCategory.isNotEmpty()) {
                    if (!ParentalGate.allowsVodCategory(itemCategory, effRules, itemRating.ifEmpty { null }) ||
                        !ProfileController.allowsVodCategory(itemCategory, state.activeProfile)
                    ) {
                        return@filter false
                    }
                }
                val kindLower = item.itemKind.lowercase()
                val entryServer = item.serverIdentity.trim()
                val entryUser = item.userIdentity.trim()
                when {
                    "plex" in kindLower || item.sourceId == "plex" -> {
                        if (state.plex.homeSessionLocked) return@filter false
                        if (state.modulesConfigured && !state.enabledModules.plex) return@filter false
                        val activeServer = state.plex.serverMachineId.trim()
                        if (entryServer.isNotEmpty() && activeServer.isNotEmpty() && entryServer != activeServer) return@filter false
                        val activeUser = state.plex.activeHomeUserUuid.trim()
                        if (entryUser.isNotEmpty()) {
                            if (!entryUser.equals(activeUser, ignoreCase = true)) return@filter false
                        } else if (entryServer.isNotEmpty() && activeUser.isNotEmpty()) {
                            return@filter false
                        }
                    }
                    "jellyfin" in kindLower || item.sourceId == "jellyfin" -> {
                        if (state.modulesConfigured && !state.enabledModules.jellyfin) return@filter false
                        if (entryServer.isNotEmpty()) {
                            if (!state.jellyfin.isConfigured) return@filter false
                            val activeServer = OfflineDownloadMetadataCodec.canonicalizeServerUrl(state.jellyfin.serverUrl)
                            if (OfflineDownloadMetadataCodec.canonicalizeServerUrl(entryServer) != activeServer) return@filter false
                        }
                        val activeUser = state.jellyfin.userId.trim()
                        if (entryUser.isNotEmpty() && !entryUser.equals(activeUser, ignoreCase = true)) return@filter false
                    }
                    else -> {
                        if (state.modulesConfigured && !state.enabledModules.iptvVod) return@filter false
                        if (effRules.restricted && effRules.blockAdult && (item.isAdult != false || ParentalGate.isAdultCategory(item.title))) return@filter false
                    }
                }
                true
            }
        }

        internal const val JOB_PARENT_FILTER = "parent_filter"
        internal const val JOB_GUIDE_PREVIEW = "guide_preview"
        internal const val JOB_SEARCH = "search"
        internal const val JOB_EPG_RELOAD = "epg_reload"
    }
}
