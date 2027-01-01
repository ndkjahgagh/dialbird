package com.dialbird.app.store

import com.dialbird.app.DialbirdStore
import com.dialbird.app.DialbirdStoreKeys
import com.dialbird.app.MainUiState
import com.dialbird.app.NavSection
import com.dialbird.app.OnboardingStepKind
import com.dialbird.app.SportsSubTab
import com.dialbird.app.data.config.ParentalGate
import com.dialbird.app.data.config.VodWatchlistItem
import com.dialbird.app.data.db.UserProfileEntity
import com.dialbird.app.jellyfin.JellyfinClient
import com.dialbird.app.jellyfin.JellyfinItem
import com.dialbird.app.resolveOnboardingSteps
import com.dialbird.app.vm.OfflineDownloadPolicy
import com.dialbird.app.vm.core.VmStringKey
import com.dialbird.app.vod.OfflineDownloadMetadataCodec
import com.dialbird.app.ui.theme.AppThemeMode
import com.dialbird.app.data.db.ChannelEntity

/**
 * Navigation, onboarding, form-factor, and guide-search state coordination extracted from [DialbirdStore].
 */
internal class StoreNavigationCoordinator(
    private val store: DialbirdStore,
) {
    fun configureDeviceFormFactor(isTv: Boolean, pipSupported: Boolean) {
        val defaultMode = AppThemeMode.fromPref(store.prefs.getString("theme_mode", null), isTvDefault = isTv)
        val savedNav = store.storePlatform.savedStateGetString(DialbirdStoreKeys.KEY_NAV_SECTION)
        store.uiStateHolder.update { cur ->
            val rawSection = when {
                isTv && savedNav == null && cur.activeSection == NavSection.TV_GUIDE -> NavSection.HOME
                !isTv && cur.activeSection == NavSection.HOME -> NavSection.TV_GUIDE
                else -> cur.activeSection
            }
            val effectiveSection = if (cur.modulesConfigured) {
                DialbirdStore.resolveEnabledSection(rawSection, cur.enabledModules, showOnDemandTab = cur.showOnDemandTab)
            } else {
                rawSection
            }
            cur.copy(
                isTvDevice = isTv,
                activeSection = effectiveSection,
                supportsHandheldPip = pipSupported,
                themeMode = defaultMode,
            )
        }
        store.castBridge.onDeviceFormFactorConfigured(isTv)
    }

    fun selectSection(section: NavSection, multiViewChannels: List<ChannelEntity>? = null) {
        store.deepLinks.cancelCatchupLookup()
        if (section != NavSection.RECORDINGS) store.jobs.cancel(HostLifecycleCoordinator.JOB_WATCH_RECORDING)
        val snap = store.uiStateHolder.value
        val effectiveSection = if (snap.modulesConfigured) {
            DialbirdStore.resolveEnabledSection(section, snap.enabledModules, showOnDemandTab = snap.showOnDemandTab)
        } else if (section == NavSection.VOD_LIBRARY && !snap.showOnDemandTab) {
            NavSection.TV_GUIDE
        } else {
            section
        }
        store.storePlatform.savedStateSetString(DialbirdStoreKeys.KEY_NAV_SECTION, effectiveSection.name)
        val prev = store.uiStateHolder.value.activeSection
        // Setup, cloning and an unclaimed QR code end here. Only a paired phone may outlive Settings.
        if (effectiveSection != NavSection.SETTINGS && store.uiStateHolder.value.lanSetup.isActive) {
            store.lan.stopLanOnboarding()
        }
        if (prev == NavSection.MULTI_VIEW && effectiveSection != NavSection.MULTI_VIEW) {
            store.multiView.releaseMultiViewSlotsOnly()
        }
        if (prev != effectiveSection) {
            store.stopGuidePreview()
        }
        store.uiStateHolder.update {
            it.copy(
                activeSection = effectiveSection,
                pendingDirectoryFocusRestore = false,
                pendingContentFocusRestore = false,
                pendingOpenSources = false,
            )
        }
        if (effectiveSection == NavSection.MULTI_VIEW) {
            val requested = multiViewChannels ?: store.uiStateHolder.value.multiView.tileChannels
            if (requested.isNotEmpty()) store.assignMultiViewChannels(requested)
        }
        if (effectiveSection == NavSection.VOD_LIBRARY) {
            store.ensureOnDemandTabLoaded()
        }
        if (effectiveSection == NavSection.SPORTS) {
            store.refreshSportsData(force = false)
            store.sports.startLiveSportsTicker()
        } else {
            store.sports.stopLiveTicker()
        }
    }

    fun openSourcesInSettings() {
        selectSection(NavSection.SETTINGS)
        store.uiStateHolder.update { it.copy(pendingOpenSources = true) }
    }

    fun consumePendingOpenSources() {
        store.uiStateHolder.update { it.copy(pendingOpenSources = false) }
    }

    fun selectSportsSubTab(tab: SportsSubTab) {
        store.uiStateHolder.update { it.copy(activeSportsTab = tab) }
        if (tab == SportsSubTab.GAME_HUB || tab == SportsSubTab.MY_TEAMS) {
            store.refreshSportsData(force = false)
        }
    }

    fun selectBucket(bucket: String?) {
        store.uiStateHolder.update { it.copy(selectedBucket = bucket) }
    }

    fun setTvGuideGridMode(gridMode: Boolean) {
        store.prefs.edit { putBoolean("tv_guide_grid_mode", gridMode) }
        store.uiStateHolder.update { it.copy(tvGuideGridMode = gridMode) }
    }

    fun setTvGuideFavoritesOnly(favOnly: Boolean) {
        store.uiStateHolder.update { it.copy(tvGuideFavoritesOnly = favOnly) }
    }

    fun setDirectoryFavoritesOnly(favOnly: Boolean) {
        store.uiStateHolder.update { it.copy(directoryFavoritesOnly = favOnly) }
        refreshDirectoryShelves()
    }

    fun setShowUnhealthyFeeds(show: Boolean) {
        store.prefs.edit { putBoolean("show_unhealthy_feeds", show) }
        store.uiStateHolder.update { it.copy(showUnhealthyFeeds = show) }
        refreshDirectoryShelves()
    }

    private fun refreshDirectoryShelves() {
        val query = store.uiStateHolder.value.directorySearchQuery
        if (query.isNotBlank()) store.epgGuide.setDirectorySearchQuery(query)
    }

    fun consumePendingDirectoryFocusRestore() {
        store.uiStateHolder.update { it.copy(pendingDirectoryFocusRestore = false) }
    }

    fun consumePendingContentFocusRestore() {
        store.uiStateHolder.update { it.copy(pendingContentFocusRestore = false) }
    }

    fun openOnboardingWizard(startStep: Int = 0) {
        if (store.uiStateHolder.value.isMutationRestricted) return selectSection(NavSection.SETTINGS)
        store.stopGuidePreview()
        store.uiStateHolder.update {
            it.copy(
                showOnboardingOverlay = true,
                onboardingInitialStep = startStep.coerceIn(0, 7),
                onboardingInitialStepKind = null,
                onboardingCanDismiss = true,
            )
        }
    }

    fun openOnboardingWizard(step: OnboardingStepKind) {
        val st = store.uiStateHolder.value
        if (st.isMutationRestricted) return selectSection(NavSection.SETTINGS)
        store.stopGuidePreview()
        val steps = resolveOnboardingSteps(st.enabledModules)
        val resolvedIdx = steps.indexOf(step).let { if (it >= 0) it else 0 }
        store.uiStateHolder.update {
            it.copy(
                showOnboardingOverlay = true,
                onboardingInitialStep = resolvedIdx,
                onboardingInitialStepKind = step,
                onboardingCanDismiss = true,
            )
        }
    }

    fun openChannelSearch(query: String) {
        val trimmed = query.trim()
        store.setDirectorySearchQuery(trimmed)
        store.uiStateHolder.update {
            it.copy(
                guideSearchQuery = trimmed,
                guideSearchRequestSeq = it.guideSearchRequestSeq + 1L,
            )
        }
        selectSection(NavSection.TV_GUIDE)
    }

    /** VP1-01: Opens TV Guide search modal unconditionally even when the query is blank. */
    fun openGuideSearchModal() {
        val seed = store.uiStateHolder.value.guideSearchQuery.ifBlank { store.uiStateHolder.value.directorySearchQuery }
        openChannelSearch(seed)
    }

    fun clearGuideSearchQuery() {
        if (store.uiStateHolder.value.guideSearchQuery.isNotEmpty()) {
            store.uiStateHolder.update { it.copy(guideSearchQuery = "") }
        }
    }

    /** H58: Marks the current guide-search open request as consumed so re-entering Guide does not reopen the modal. */
    fun consumeGuideSearchRequest() {
        val st = store.uiStateHolder.value
        if (st.guideSearchConsumedSeq < st.guideSearchRequestSeq) {
            store.uiStateHolder.update { it.copy(guideSearchConsumedSeq = it.guideSearchRequestSeq) }
        }
    }

    fun focusChannelInGuide(channelId: String) {
        val cleanId = channelId.trim()
        if (cleanId.isEmpty()) return
        store.uiStateHolder.update { cur ->
            val target = store.catalogProjection.visibleChannel(cleanId, cur) ?: return@update cur
            val effBucket = cur.channelPrefs[cleanId]?.customGroup?.takeIf { it.isNotBlank() } ?: target.bucket
            val clearBucket = cur.selectedBucket != null && cur.selectedBucket != effBucket
            val clearFavs = cur.tvGuideFavoritesOnly && cleanId !in cur.favoriteChannelIds
            cur.copy(
                selectedBucket = if (clearBucket) null else cur.selectedBucket,
                tvGuideFavoritesOnly = if (clearFavs) false else cur.tvGuideFavoritesOnly,
                tvGuideReplaysOnly = false,
                replayWindowProgramsByChannelId = if (cur.tvGuideReplaysOnly) emptyMap() else cur.replayWindowProgramsByChannelId,
                lastReturnedChannelId = cleanId,
                lastReturnedProgramStartSec = null,
                pendingDirectoryFocusRestore = true,
                returnToDirectoryFocusSeq = cur.returnToDirectoryFocusSeq + 1,
            )
        }
    }

    fun finishOnboarding() {
        store.lan.stopLanOnboarding()
        store.prefs.edit { putBoolean("onboarding_completed", true) }
        store.uiStateHolder.update { cur ->
            val nextSection = DialbirdStore.resolveEnabledSection(
                cur.activeSection,
                cur.enabledModules,
                showOnDemandTab = cur.showOnDemandTab,
            )
            cur.copy(
                onboardingCompleted = true,
                showOnboardingOverlay = false,
                onboardingCanDismiss = true,
                activeSection = nextSection,
            )
        }
        val mods = store.uiStateHolder.value.enabledModules
        if (mods.iptvLive) {
            store.catalogProjection.reclassifyLocalChannelsAsync()
        }
        if (mods.effectiveSports) {
            store.refreshSportsData(force = false)
        }
        store.deepLinks.maybeExecutePendingDeepLink()
    }
}

/**
 * Watchlist enrichment and parental-gated toggle orchestration extracted from [DialbirdStore].
 */
internal class StoreWatchlistCoordinator(
    private val store: DialbirdStore,
) {
    fun toggleVodWatchlist(item: VodWatchlistItem): Boolean {
        val st = store.uiStateHolder.value
        val effRules = ParentalGate.effectiveRules(st.parent, st.activeProfile)
        if (effRules.restricted && effRules.lockReplays) {
            store.showToast(store.str(VmStringKey.PARENTAL_ACCESS_REQUIRED))
            return false
        }
        val alreadyListed = store.isInVodWatchlist(item.itemKey) ||
            store.isInVodWatchlist(item.itemId, item.itemKind, item.sourceId)
        val enriched = enrichWatchlistItem(item, st)
        if (!alreadyListed &&
            (enriched.categoryName.isNotBlank() || enriched.contentRating.isNotBlank() ||
                (effRules.restricted && (!effRules.maxRating.isNullOrBlank() || effRules.groups.isNotEmpty())) ||
                !st.activeProfile.allowedGroupsJson.isNullOrBlank()) &&
            !OfflineDownloadPolicy.allowsEnqueue(enriched.categoryName, enriched.contentRating, st)
        ) {
            store.showToast(store.str(VmStringKey.PARENTAL_ACCESS_REQUIRED))
            return false
        }
        val toggled = store.uxPersonalization.toggleVodWatchlist(enriched)
        store.uiStateHolder.update { cur ->
            val filtered = store.parentalSession.filterVodWatchlistForState(cur.vodWatchlist, cur)
            if (filtered.size == cur.vodWatchlist.size) cur else cur.copy(vodWatchlist = filtered)
        }
        return toggled
    }

    /** An episode is saved as its series, so all its episodes and the series page share one entry. */
    private fun jellyfinWatchlistId(item: JellyfinItem): String =
        if (item.type.equals("Episode", ignoreCase = true)) item.seriesId.trim().ifEmpty { item.id } else item.id

    private fun jellyfinWatchlistKind(item: JellyfinItem): String =
        if (item.type.equals("Series", ignoreCase = true) || item.type.equals("Episode", ignoreCase = true)) {
            "jellyfin_series"
        } else {
            "jellyfin_movie"
        }

    fun isInJellyfinWatchlist(item: JellyfinItem): Boolean {
        val kind = jellyfinWatchlistKind(item)
        // Earlier versions saved the episode's own id. Those entries still count as listed.
        return store.isInVodWatchlist(jellyfinWatchlistId(item), kind, "jellyfin") ||
            store.isInVodWatchlist(item.id, kind, "jellyfin")
    }

    fun toggleJellyfinWatchlist(item: JellyfinItem, posterUrl: String): Boolean {
        val st = store.uiStateHolder.value
        val kind = jellyfinWatchlistKind(item)
        val watchlistId = jellyfinWatchlistId(item)
        if (watchlistId != item.id && store.isInVodWatchlist(item.id, kind, "jellyfin")) {
            toggleVodWatchlist(item.id, kind, "jellyfin")
            if (!store.isInVodWatchlist(watchlistId, kind, "jellyfin")) return false
        }
        val series = if (watchlistId == item.id) {
            null
        } else {
            (sequenceOf(st.jellyfin.selectedDetailItem).filterNotNull() +
                st.jellyfin.browseItems + st.jellyfin.latestItems + st.jellyfin.resumeItems + st.jellyfin.nextUpItems)
                .firstOrNull { it.id == watchlistId }
        }
        // The series is often not loaded, so take the rating and library from the episode in hand.
        val rating = series?.let { store.singlePlayback.jellyfinParentalRating(it, st) }.orEmpty()
            .ifBlank { store.singlePlayback.jellyfinParentalRating(item, st) }
        return toggleVodWatchlist(
            VodWatchlistItem(
                profileId = st.activeProfile.id.ifBlank { UserProfileEntity.DEFAULT_ID },
                itemKey = store.uxPersonalization.buildVodWatchlistKey(watchlistId, kind, "jellyfin"),
                itemKind = kind,
                itemId = watchlistId,
                sourceId = "jellyfin",
                title = item.seriesName.ifBlank { item.name },
                posterUrl = posterUrl,
                year = (series ?: item).productionYear?.toString().orEmpty(),
                contentRating = rating,
                categoryName = store.resolveJellyfinViewName(item, st),
            ),
        )
    }

    private fun enrichWatchlistItem(item: VodWatchlistItem, st: MainUiState): VodWatchlistItem {
        val kindLower = item.itemKind.lowercase()
        val isPlex = "plex" in kindLower || item.sourceId == "plex"
        val isJellyfin = !isPlex && ("jellyfin" in kindLower || item.sourceId == "jellyfin")
        return when {
            isPlex -> {
                val plexItem = (sequenceOf(st.plex.detailItem).filterNotNull() +
                    st.plex.detailChildren +
                    st.plex.hubs.asSequence().flatMap { it.items } +
                    st.plex.sectionItems +
                    st.plex.searchResults).firstOrNull { it.ratingKey == item.itemId }
                item.copy(
                    serverIdentity = item.serverIdentity.ifBlank { st.plex.serverMachineId.trim() },
                    userIdentity = item.userIdentity.ifBlank { st.plex.activeHomeUserUuid.trim() },
                    contentRating = item.contentRating.ifBlank {
                        plexItem?.let { store.singlePlayback.plexParentalRating(it, st) }.orEmpty()
                    },
                    categoryName = item.categoryName.ifBlank { plexItem?.librarySectionTitle.orEmpty() },
                )
            }
            isJellyfin -> {
                val jfItem = (sequenceOf(st.jellyfin.selectedDetailItem).filterNotNull() +
                    st.jellyfin.browseItems +
                    st.jellyfin.resumeItems +
                    st.jellyfin.nextUpItems +
                    st.jellyfin.latestItems +
                    st.jellyfin.detailEpisodes).firstOrNull { it.id == item.itemId }
                item.copy(
                    serverIdentity = item.serverIdentity.ifBlank {
                        OfflineDownloadMetadataCodec.canonicalizeServerUrl(st.jellyfin.serverUrl)
                    },
                    userIdentity = item.userIdentity.ifBlank { st.jellyfin.userId.trim() },
                    contentRating = item.contentRating.ifBlank {
                        jfItem?.let { store.singlePlayback.jellyfinParentalRating(it, st) }.orEmpty()
                    },
                    categoryName = item.categoryName.ifBlank {
                        jfItem?.let { store.resolveJellyfinViewName(it, st) }.orEmpty()
                    },
                )
            }
            else -> {
                val vodMatch = store.findResidentIptvVodMatch(st, item.itemId)?.first
                    ?: (sequenceOf(st.iptvVod.selectedDetail?.item).filterNotNull() + st.iptvVod.items)
                        .firstOrNull {
                            (it.id == item.itemId || it.providerItemId == item.itemId) &&
                                (item.sourceId.isBlank() || it.sourceId == item.sourceId)
                        }
                item.copy(
                    isAdult = vodMatch?.isAdult ?: item.isAdult,
                    contentRating = item.contentRating.ifBlank {
                        vodMatch?.let { store.singlePlayback.iptvVodParentalRating(it, st) }.orEmpty()
                    },
                    categoryName = item.categoryName.ifBlank {
                        vodMatch?.let { store.resolveVodCategoryName(it, st) }.orEmpty()
                    },
                )
            }
        }
    }

    fun toggleVodWatchlist(
        itemId: String,
        itemKind: String,
        sourceId: String = "",
        title: String = "",
        posterUrl: String = "",
        year: String = "",
    ): Boolean {
        val st = store.uiStateHolder.value
        val resolvedPoster = posterUrl.ifBlank {
            if (itemKind.contains("jellyfin", ignoreCase = true) && st.jellyfin.serverUrl.isNotBlank()) {
                val jf = (st.jellyfin.browseItems.asSequence() + st.jellyfin.resumeItems + st.jellyfin.nextUpItems +
                    st.jellyfin.latestItems + st.jellyfin.detailEpisodes)
                    .firstOrNull { it.id == itemId }
                if (jf != null) {
                    JellyfinClient.buildItemImageUrl(
                        serverUrl = st.jellyfin.serverUrl,
                        itemId = jf.primaryImageItemId.ifBlank { jf.id },
                        imageType = jf.primaryImageType.ifBlank { "Primary" },
                        tag = jf.primaryImageTag,
                    )
                } else {
                    ""
                }
            } else {
                ""
            }
        }
        return toggleVodWatchlist(
            VodWatchlistItem(
                profileId = st.activeProfile.id.ifBlank { UserProfileEntity.DEFAULT_ID },
                itemKey = store.uxPersonalization.buildVodWatchlistKey(itemId, itemKind, sourceId),
                itemKind = itemKind,
                itemId = itemId,
                sourceId = sourceId,
                title = title,
                posterUrl = resolvedPoster,
                year = year,
            ),
        )
    }
}
