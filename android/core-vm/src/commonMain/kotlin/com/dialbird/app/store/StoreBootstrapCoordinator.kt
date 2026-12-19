package com.dialbird.app.store

import com.dialbird.app.*
import com.dialbird.app.cast.CastPlaybackProgress
import com.dialbird.app.data.config.BackgroundSyncPolicy
import com.dialbird.app.data.config.BackgroundSyncScope
import com.dialbird.app.data.config.CaptionStylePrefs
import com.dialbird.app.data.config.CommercialSkipMode
import com.dialbird.app.data.config.CommercialSkipPolicy
import com.dialbird.app.data.config.DiscoveredCloneTv
import com.dialbird.app.data.config.DoviProfile7Mode
import com.dialbird.app.data.config.DvrPaddingPolicy
import com.dialbird.app.data.config.EnabledAppModules
import com.dialbird.app.data.config.FollowedProgrammeRule
import com.dialbird.app.data.config.InMemoryPreferencesStore
import com.dialbird.app.data.config.JellyfinConfig
import com.dialbird.app.data.config.LiveTimeshiftPolicy
import com.dialbird.app.data.config.ModuleGatingPolicy
import com.dialbird.app.data.config.ModuleUpgradeSignals
import com.dialbird.app.data.config.ParentRules
import com.dialbird.app.data.config.ParentalControls
import com.dialbird.app.data.config.ParentalGate
import com.dialbird.app.data.config.PlexAudioPassthroughCodec
import com.dialbird.app.data.config.PlexConfig
import com.dialbird.app.data.config.PlexDownloadMode
import com.dialbird.app.data.config.PlexPlaybackMode
import com.dialbird.app.data.config.PlexSmbPathMapping
import com.dialbird.app.data.config.PlexSubtitlePolicy
import com.dialbird.app.data.config.PreferencesStore
import com.dialbird.app.data.config.QrMatrix
import com.dialbird.app.data.config.RemoteKeyBindings
import com.dialbird.app.data.config.ResolvedPlaybackRequest
import com.dialbird.app.data.config.SmbDvrConfig
import com.dialbird.app.data.config.SourceSecretProvider
import com.dialbird.app.data.config.SourceSecrets
import com.dialbird.app.data.config.SpeedTestHistoryEntry
import com.dialbird.app.data.config.StartupCacheStats
import com.dialbird.app.data.config.StartupCatalogCache
import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.config.TmdbConfig
import com.dialbird.app.data.config.TmdbSecretStore
import com.dialbird.app.data.config.UserAgentPresets
import com.dialbird.app.data.config.UserSyncConfig
import com.dialbird.app.data.config.UserSyncResult
import com.dialbird.app.data.config.UserSyncSecretStore
import com.dialbird.app.data.config.UxPreferencesStore
import com.dialbird.app.data.config.VodWatchlistItem
import com.dialbird.app.data.config.WebDavSyncTransport
import com.dialbird.app.data.config.WebSmbSubmission
import com.dialbird.app.data.config.runSuspendCatching
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.ChannelPrefEntity
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.EpgChannelOption
import com.dialbird.app.data.db.EpgProgramEntity
import com.dialbird.app.data.db.MultiViewPresetEntity
import com.dialbird.app.data.db.PlaybackProgressEntity
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.db.PlexDownloadRuleEntity
import com.dialbird.app.data.db.SportsReplayEntity
import com.dialbird.app.data.db.UserProfileEntity
import com.dialbird.app.data.db.VodDownloadEntity
import com.dialbird.app.data.db.VodMetadataCacheEntity
import com.dialbird.app.data.ingest.DiscoveredDispatcharr
import com.dialbird.app.data.ingest.DiscoveredHdHomeRunTuner
import com.dialbird.app.data.ingest.DispatcharrProbeResult
import com.dialbird.app.data.ingest.DispatcharrServerRecording
import com.dialbird.app.data.ingest.DohProvider
import com.dialbird.app.data.ingest.HdHomeRunDiscoverInfo
import com.dialbird.app.data.ingest.IptvHttpClient
import com.dialbird.app.data.ingest.SourceGroupSummary
import com.dialbird.app.data.ingest.SyncRepository
import com.dialbird.app.data.ingest.XtreamClient
import com.dialbird.app.data.mapping.ChannelGrouping
import com.dialbird.app.data.mapping.CountryChannelFilter
import com.dialbird.app.data.mapping.CountryFilterMode
import com.dialbird.app.data.mapping.TitleOptimizer
import com.dialbird.app.data.net.ParsedHttpUrl
import com.dialbird.app.jellyfin.JellyfinClient
import com.dialbird.app.jellyfin.JellyfinItem
import com.dialbird.app.jellyfin.JellyfinMediaSegment
import com.dialbird.app.jellyfin.JellyfinPlaybackPlan
import com.dialbird.app.player.AbrPolicy
import com.dialbird.app.player.AfrMode
import com.dialbird.app.player.AfrScope
import com.dialbird.app.player.AudioOutputMode
import com.dialbird.app.player.BroadcastLoudnessMode
import com.dialbird.app.player.FailoverCircuitBreaker
import com.dialbird.app.player.LiveBufferProfile
import com.dialbird.app.player.MediaTrackOption
import com.dialbird.app.player.MultiViewBudget
import com.dialbird.app.player.MultiViewBudgetPolicy
import com.dialbird.app.player.PlaybackConstants
import com.dialbird.app.player.PlaybackEnginePreference
import com.dialbird.app.player.PlaybackRecoveryPolicy
import com.dialbird.app.player.PlayerEngineConfig
import com.dialbird.app.player.StreamDiagnosticsSnapshot
import com.dialbird.app.player.StreamFormat
import com.dialbird.app.player.TextCue
import com.dialbird.app.player.VideoDecoderMode
import com.dialbird.app.player.VodTrackMatcher
import com.dialbird.app.player.api.PlaybackEngine
import com.dialbird.app.player.api.PlayerSlotHandle
import com.dialbird.app.player.api.PlayerSlotState
import com.dialbird.app.player.api.SlotPlaybackStatus
import com.dialbird.app.plex.PlexClient
import com.dialbird.app.plex.PlexMediaItem
import com.dialbird.app.plex.PlexPlaybackPlan
import com.dialbird.app.recording.Recording
import com.dialbird.app.recording.StreamCapacity
import com.dialbird.app.sports.EspnClient
import com.dialbird.app.sports.FeedHealthStore
import com.dialbird.app.sports.GameEventItem
import com.dialbird.app.sports.GameFeedOption
import com.dialbird.app.sports.UserMarketPrefs
import com.dialbird.app.store.BackupRestoreService
import com.dialbird.app.store.CatalogProjectionCoordinator
import com.dialbird.app.store.CompositeJobRegistry
import com.dialbird.app.store.DeepLinkCoordinator
import com.dialbird.app.store.EpgGuideCoordinator
import com.dialbird.app.store.HostLifecycleCoordinator
import com.dialbird.app.store.LanEditorCoordinator
import com.dialbird.app.store.ParentalSessionCoordinator
import com.dialbird.app.store.SettingsCoordinator
import com.dialbird.app.store.SinglePlaybackCoordinator
import com.dialbird.app.store.SlicedUiStateHolder
import com.dialbird.app.ui.theme.AppThemeMode
import com.dialbird.app.vm.DvrController
import com.dialbird.app.vm.DvrHost
import com.dialbird.app.vm.IptvVodController
import com.dialbird.app.vm.JellyfinController
import com.dialbird.app.vm.JellyfinHost
import com.dialbird.app.vm.LanOnboardingController
import com.dialbird.app.vm.MultiViewController
import com.dialbird.app.vm.MultiViewHost
import com.dialbird.app.vm.OfflineDownloadPolicy
import com.dialbird.app.vm.ParentalIdleRelockPolicy
import com.dialbird.app.vm.PeriodicRefreshOutcome
import com.dialbird.app.vm.PlexController
import com.dialbird.app.vm.PlexHost
import com.dialbird.app.vm.ProfileController
import com.dialbird.app.vm.ProfileHost
import com.dialbird.app.vm.ProviderDiagnostics
import com.dialbird.app.vm.ProviderReliability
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
import com.dialbird.app.vm.core.CastBridge
import com.dialbird.app.vm.core.CastStoreOps
import com.dialbird.app.vm.core.DispatcharrChangeChecker
import com.dialbird.app.vm.core.DvrPlatform
import com.dialbird.app.vm.core.EspnFetcher
import com.dialbird.app.vm.core.InMemorySecretStore
import com.dialbird.app.vm.core.JellyfinPlatform
import com.dialbird.app.vm.core.JellyfinSecretStore
import com.dialbird.app.vm.core.JvmDvrPlatform
import com.dialbird.app.vm.core.JvmJellyfinPlatform
import com.dialbird.app.vm.core.JvmLanPlatform
import com.dialbird.app.vm.core.JvmMultiViewPlatform
import com.dialbird.app.vm.core.JvmPlexPlatform
import com.dialbird.app.vm.core.JvmReminderAlarms
import com.dialbird.app.vm.core.JvmSourceSyncPlatform
import com.dialbird.app.vm.core.JvmStorePlatformHost
import com.dialbird.app.vm.core.KeyTokenStrings
import com.dialbird.app.vm.core.LanHost
import com.dialbird.app.vm.core.LanPlatform
import com.dialbird.app.vm.core.LazyEspnFetcher
import com.dialbird.app.vm.core.LazyRoomReminderStore
import com.dialbird.app.vm.core.LocaleHost
import com.dialbird.app.vm.core.MultiViewPlatform
import com.dialbird.app.vm.core.MultiViewStore
import com.dialbird.app.vm.core.PlaybackEngineTilePlayback
import com.dialbird.app.vm.core.PlaybackHost
import com.dialbird.app.vm.core.PlaybackServiceHook
import com.dialbird.app.vm.core.PlexPlatform
import com.dialbird.app.vm.core.PlexSecretStore
import com.dialbird.app.vm.core.PreferencesSportsPrefs
import com.dialbird.app.vm.core.PreferencesSyncPrefs
import com.dialbird.app.vm.core.ReminderAlarms
import com.dialbird.app.vm.core.ReminderStore
import com.dialbird.app.vm.core.RoomMultiViewStore
import com.dialbird.app.vm.core.RoomSportsTeamStore
import com.dialbird.app.vm.core.SmbDvrSecretStore
import com.dialbird.app.vm.core.SourceSyncPlatform
import com.dialbird.app.vm.core.SportsPrefs
import com.dialbird.app.vm.core.SportsTeamStore
import com.dialbird.app.vm.core.StorePlatformHost
import com.dialbird.app.vm.core.Strings
import com.dialbird.app.vm.core.SyncPreferenceKeys
import com.dialbird.app.vm.core.SyncPrefs
import com.dialbird.app.vm.core.TilePlayback
import com.dialbird.app.vm.core.TvHomeHook
import com.dialbird.app.vm.core.UiStateAccess
import com.dialbird.app.vm.core.VmPluralKey
import com.dialbird.app.vm.core.VmStringKey
import com.dialbird.app.vm.core.VodDownloadPlatformHost
import com.dialbird.app.vm.core.vmIoDispatcher
import com.dialbird.app.vod.IntroDbClient
import com.dialbird.app.vod.IntroDbSegment
import com.dialbird.app.vod.OfflineDownloadMetadataCodec
import com.dialbird.app.vod.VodCatalogItem
import com.dialbird.app.vod.VodEpisodeItem
import com.dialbird.app.vod.VodKind
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.json.Json

/**
 * Phase 2 (`R4`): Startup bootstrap, stored-preference hydration, custom-seed recovery,
 * and profile/UX preference reload extracted from [DialbirdStore].
 */
internal class StoreBootstrapCoordinator(
    private val store: DialbirdStore,
) {
    fun readStoredRemoteKeyBindings(): RemoteKeyBindings = store.bootstrap_readStoredRemoteKeyBindings()
    fun readStoredCaptionStyle(): CaptionStylePrefs = store.bootstrap_readStoredCaptionStyle()
    fun readStoredSourceCatchupOffsets(): Map<String, Int> = store.bootstrap_readStoredSourceCatchupOffsets()
    fun readStoredTitleOptimizerWords(): List<String> = store.bootstrap_readStoredTitleOptimizerWords()
    fun readStoredEnabledAppModules(): EnabledAppModules = store.bootstrap_readStoredEnabledAppModules()
    fun readStoredPlexPassthroughCodecs(): Set<PlexAudioPassthroughCodec> = store.bootstrap_readStoredPlexPassthroughCodecs()
    fun retryCustomSeedBootstrap() = store.bootstrap_retryCustomSeedBootstrap()
    fun continueAfterCustomSeedFailure() = store.bootstrap_continueAfterCustomSeedFailure()
    fun startBackgroundInitialization(skipCustomSeed: Boolean = false) = store.bootstrap_startBackgroundInitialization(skipCustomSeed)
    suspend fun applyUserSyncModuleInference() = store.bootstrap_applyUserSyncModuleInference()
    suspend fun applySyncedModules() = store.bootstrap_applySyncedModules()
    fun reloadUxAndProfilePrefs(profileId: String) = store.bootstrap_reloadUxAndProfilePrefs(profileId)

    companion object {
        const val PREF_DB_QUICK_CHECK_AT_MS = "db_quick_check_at_ms"
        const val PREF_DB_CLEAN_SHUTDOWN = "db_clean_shutdown"
        const val PREF_PROGRESS_PRUNED_AT_MS = "playback_progress_pruned_at_ms"
        const val QUICK_CHECK_INTERVAL_MS = 14L * 24L * 60L * 60L * 1_000L
        const val PROGRESS_PRUNE_INTERVAL_MS = 24L * 60L * 60L * 1_000L
        const val JOB_DB_INTEGRITY_CHECK = "db_integrity_quick_check"

        internal fun shouldRunIntegrityQuickCheck(
            hadCleanShutdown: Boolean,
            lastCheckAtMs: Long,
            nowMs: Long,
        ): Boolean = !hadCleanShutdown || lastCheckAtMs <= 0L || (nowMs - lastCheckAtMs) >= QUICK_CHECK_INTERVAL_MS

        internal fun shouldPrunePlaybackProgress(
            lastPrunedAtMs: Long,
            nowMs: Long,
        ): Boolean = lastPrunedAtMs <= 0L || nowMs < lastPrunedAtMs || (nowMs - lastPrunedAtMs) >= PROGRESS_PRUNE_INTERVAL_MS

        /**
         * Strictly fail-closed gate for launching [CatalogProjectionCoordinator.loadStartupCatalogCacheNow]
         * in parallel with [ProfileController.initializeReturningReachable] during cold start.
         * Returns false unless persisted profile metadata explicitly confirms the exact active profile
         * has no PIN requirement (D-17), is unrestricted, matches `PREF_ACTIVE_PROFILE_RESTRICTION_ID`,
         * and has an empty [ChannelGrouping].
         */
        internal fun canLoadStartupCatalogCacheEarly(
            prefs: PreferencesStore,
            enabledIptvLive: Boolean,
            cacheEnabled: Boolean,
            parentalEnabled: Boolean,
            isProfileSelectionRequired: Boolean,
            activeProfileId: String,
        ): Boolean {
            if (!enabledIptvLive || !cacheEnabled || parentalEnabled || isProfileSelectionRequired) return false
            val savedProfileId = prefs.getString(ProfileController.PREF_ACTIVE_PROFILE_ID, UserProfileEntity.DEFAULT_ID)
                ?.takeIf { it.isNotBlank() }
                ?: return false
            if (savedProfileId == ProfileController.LOCKED_PROFILE_ID) return false
            if (savedProfileId != activeProfileId) return false
            if (!prefs.contains(ProfileController.PREF_ACTIVE_PROFILE_REQUIRES_PIN)) return false
            if (prefs.getBoolean(ProfileController.PREF_ACTIVE_PROFILE_REQUIRES_PIN, true)) return false
            if (!prefs.contains(StartupCatalogCache.PREF_ACTIVE_PROFILE_RESTRICTED)) return false
            if (prefs.getBoolean(StartupCatalogCache.PREF_ACTIVE_PROFILE_RESTRICTED, true)) return false
            if (prefs.getString(StartupCatalogCache.PREF_ACTIVE_PROFILE_RESTRICTION_ID, null) != savedProfileId) return false
            if (!ChannelGrouping.read(prefs, savedProfileId).isEmpty) return false
            return true
        }
    }
}

internal fun DialbirdStore.bootstrap_readStoredRemoteKeyBindings(): RemoteKeyBindings {
    val raw = prefs.getString("remote_key_bindings_json", null)?.takeIf { it.isNotBlank() }
        ?: return RemoteKeyBindings()
    return runCatching { prefJson.decodeFromString<RemoteKeyBindings>(raw) }.getOrDefault(RemoteKeyBindings())
}


internal fun DialbirdStore.bootstrap_readStoredCaptionStyle(): CaptionStylePrefs {
    val raw = prefs.getString("caption_style_json", null)?.takeIf { it.isNotBlank() }
        ?: return CaptionStylePrefs()
    return runCatching { prefJson.decodeFromString<CaptionStylePrefs>(raw).normalized() }
        .getOrDefault(CaptionStylePrefs())
}


internal fun DialbirdStore.bootstrap_readStoredSourceCatchupOffsets(): Map<String, Int> {
    val raw = prefs.getString("source_catchup_offsets_json", null)?.takeIf { it.isNotBlank() }
        ?: return emptyMap()
    return runCatching {
        prefJson.decodeFromString<Map<String, Int>>(raw)
            .mapValues { (_, v) -> v.coerceIn(-720, 720) }
            .filterValues { it != 0 }
    }.getOrDefault(emptyMap())
}


internal fun DialbirdStore.bootstrap_readStoredTitleOptimizerWords(): List<String> {
    val raw = prefs.getString("title_optimizer_words_json", null)
        ?: return TitleOptimizer.DEFAULT_WORDS
    return runCatching {
        TitleOptimizer.normalizeWords(prefJson.decodeFromString<List<String>>(raw))
    }.getOrElse { TitleOptimizer.DEFAULT_WORDS }
}


internal fun DialbirdStore.bootstrap_readStoredEnabledAppModules(): EnabledAppModules =
    ModuleGatingPolicy.readPersistedModulesOrNull(prefs) ?: EnabledAppModules()


internal fun DialbirdStore.bootstrap_readStoredPlexPassthroughCodecs(): Set<PlexAudioPassthroughCodec> {
    if (!prefs.contains("plex_audio_passthrough_codecs")) {
        return PlayerEngineConfig.DEFAULT_PLEX_PASSTHROUGH_CODECS
    }
    return prefs.getStringSet("plex_audio_passthrough_codecs", emptySet())
        .mapNotNull { PlexAudioPassthroughCodec.fromStringOrNull(it) }
        .toSet()
}


internal fun DialbirdStore.bootstrap_retryCustomSeedBootstrap() {
    if (runCustomSeedBootstrap == null) return
    val cur = uiStateHolder.value
    if (cur.customSeedImportError == null || cur.customSeedImportPending) return
    hostLifecycle.hasCompletedSeedBootstrapGate = false
    uiStateHolder.update { it.copy(customSeedImportPending = true, customSeedImportError = null) }
    startBackgroundInitialization(skipCustomSeed = false)
}


internal fun DialbirdStore.bootstrap_continueAfterCustomSeedFailure() {
    val cur = uiStateHolder.value
    if (cur.customSeedImportError == null || cur.customSeedRecoveryRequired || cur.customSeedImportPending) return
    uiStateHolder.update { it.copy(customSeedImportPending = false, customSeedImportError = null) }
    startBackgroundInitialization(skipCustomSeed = true)
}


internal fun DialbirdStore.bootstrap_startBackgroundInitialization(skipCustomSeed: Boolean = false) {
    val initialSnap = uiStateHolder.value
    val initialUiSaf = initialSnap.dvrSafFolderLabel
    val initialUiSmb = initialSnap.smbDvr
    val initialUiExtra = initialSnap.extraEpgDisplayHosts
    if (runCustomSeedBootstrap == null || skipCustomSeed) {
        if (initialSnap.enabledModules.iptvLive) {
            multiView.startDecoderCapProbe()
            jobs.launchTracked(parentScope, ioDispatcher) {
                storePlatform.getVodTrackPref("__warmup__")
                val loadedVerified = storePlatform.readVerifiedStreamStats()
                if (loadedVerified.isNotEmpty()) {
                    withContext(mainImmediate) {
                        uiStateHolder.update { it.copy(verifiedStreamStats = loadedVerified + it.verifiedStreamStats) }
                    }
                }
            }
        } else {
            jobs.launchTracked(parentScope, ioDispatcher) {
                storePlatform.getVodTrackPref("__warmup__")
            }
        }
    }
    jobs.launchKeyed(parentScope, HostLifecycleCoordinator.JOB_BACKGROUND_INIT, ioDispatcher) {
        val earlyCacheEligible = (runCustomSeedBootstrap == null || skipCustomSeed) &&
            StoreBootstrapCoordinator.canLoadStartupCatalogCacheEarly(
                prefs = prefs,
                enabledIptvLive = uiStateHolder.value.enabledModules.iptvLive,
                cacheEnabled = uiStateHolder.value.startupCatalogCacheEnabled,
                parentalEnabled = runCatching { parental.rules().enabled }.getOrDefault(true),
                isProfileSelectionRequired = uiStateHolder.value.isProfileSelectionRequired,
                activeProfileId = uiStateHolder.value.activeProfile.id,
            )
        var earlyCacheJob = if (earlyCacheEligible) {
            async(ioDispatcher) {
                runSuspendCatching { catalogProjection.loadStartupCatalogCacheNow(allowAutoResume = false) }
            }
        } else {
            null
        }
        try {
        if (!skipCustomSeed && runCustomSeedBootstrap != null) {
            val seedOutcome = runCustomSeedBootstrap.invoke()
            if (seedOutcome.state == CustomSeedBootstrapState.FAILED) {
                val errMsg = seedOutcome.errorMessage?.takeIf { it.isNotBlank() }
                    ?: str(VmStringKey.ERR_SOURCE_CHANGE_FAILED)
                withContext(mainImmediate) {
                    uiStateHolder.update {
                        it.copy(
                            customSeedImportPending = false,
                            customSeedImportError = errMsg,
                            customSeedRecoveryRequired = seedOutcome.recoveryRequired,
                        )
                    }
                }
                return@launchKeyed
            }
            val modulesConfiguredAfterSeed = prefs.getBoolean("modules_configured", false)
            val onboardingDoneAfterSeed = prefs.getBoolean("onboarding_completed", false)
            val modulesAfterSeed = readStoredEnabledAppModules()
            withContext(mainImmediate) {
                uiStateHolder.update { cur ->
                    val resolvedSectionAfterSeed = if (modulesConfiguredAfterSeed) {
                        DialbirdStore.resolveEnabledSection(cur.activeSection, modulesAfterSeed, showOnDemandTab = modulesAfterSeed.hasAnyVod)
                    } else {
                        cur.activeSection
                    }
                    cur.copy(
                        customSeedImportPending = false,
                        customSeedImportError = null,
                        customSeedRecoveryRequired = false,
                        onboardingCompleted = onboardingDoneAfterSeed,
                        showOnboardingOverlay = !onboardingDoneAfterSeed,
                        onboardingCanDismiss = onboardingDoneAfterSeed,
                        modulesConfigured = modulesConfiguredAfterSeed,
                        enabledModules = modulesAfterSeed,
                        iptvVodEnabled = modulesAfterSeed.iptvVod,
                        activeSection = resolvedSectionAfterSeed,
                        startupCatalogCacheEnabled = prefs.getBoolean(StartupCatalogCache.PREF_ENABLED, cur.startupCatalogCacheEnabled),
                        syncOnLaunch = prefs.getBoolean("sync_on_launch", cur.syncOnLaunch),
                        syncOnMetered = prefs.getBoolean("sync_on_metered", cur.syncOnMetered),
                        epgRefreshIntervalHours = BackgroundSyncPolicy.clampIntervalHours(prefs.getInt("epg_refresh_hours", cur.epgRefreshIntervalHours)),
                    )
                }
            }
            storePlatform.getVodTrackPref("__warmup__")
            if (modulesAfterSeed.iptvLive) {
                multiView.startDecoderCapProbe()
                val loadedVerified = storePlatform.readVerifiedStreamStats()
                if (loadedVerified.isNotEmpty()) {
                    withContext(mainImmediate) {
                        uiStateHolder.update { it.copy(verifiedStreamStats = loadedVerified + it.verifiedStreamStats) }
                    }
                }
            }
        }
        val prevColdProfile = uiStateHolder.value.activeProfile
        // H35: ProfileController.initializeReturningReachable() performs the single cold-start Room
        // profile read and returns false when Room is unreachable, avoiding a redundant second getAll().
        val dbReachable = runSuspendCatching { profileController.initializeReturningReachable() }.getOrDefault(false)
        val resolvedColdProfile = uiStateHolder.value.activeProfile
        val profileDisallowsEarlyCache = resolvedColdProfile.id != prevColdProfile.id ||
            uiStateHolder.value.isProfileSelectionRequired ||
            resolvedColdProfile.isKidsProfile ||
            !resolvedColdProfile.allowedGroupsJson.isNullOrBlank() ||
            !resolvedColdProfile.countryFilterJson.isNullOrBlank() ||
            !ChannelGrouping.read(prefs, resolvedColdProfile.id).isEmpty
        val pendingEarlyCache = earlyCacheJob
        if (pendingEarlyCache != null && (!dbReachable || profileDisallowsEarlyCache)) {
            pendingEarlyCache.cancel()
            runSuspendCatching { pendingEarlyCache.join() }
            earlyCacheJob = null
            if (catalogProjection.catalogProjectionGen.get() == 0L) {
                withContext(mainImmediate) {
                    if (catalogProjection.catalogProjectionGen.get() == 0L) {
                        catalogProjection.enabledChannelsById = emptyMap()
                        uiStateHolder.update { cur ->
                            if (!cur.catalogFromDatabase && cur.hasLoadedCatalog) {
                                cur.copy(
                                    hasLoadedCatalog = false,
                                    sources = emptyList(),
                                    visibleChannels = emptyList(),
                                    allEnabledChannels = emptyList(),
                                    catalogRevision = cur.catalogRevision + 1L,
                                    buckets = emptyList(),
                                    selectedBucket = null,
                                    favoriteOrderIds = if (catalogProjection.hasLoadedFavoritesFromRoom) cur.favoriteOrderIds else emptyList(),
                                    favoriteChannelIds = if (catalogProjection.hasLoadedFavoritesFromRoom) cur.favoriteChannelIds else emptySet(),
                                    recentChannelIds = if (catalogProjection.hasLoadedRecentsFromRoom) cur.recentChannelIds else emptyList(),
                                    epgByChannelId = emptyMap(),
                                    epgSummaryEpochSec = 0L,
                                    startupCacheStats = StartupCacheStats(),
                                )
                            } else {
                                cur
                            }
                        }
                    }
                }
            }
        }
        if (!dbReachable) {
            runSuspendCatching { reloadUxAndProfilePrefs(resolvedColdProfile.id) }
            withContext(mainImmediate) {
                showToast(str(VmStringKey.ERR_DATABASE_INTEGRITY_WARNING, "Database unavailable (check device storage)"))
            }
            return@launchKeyed
        }
        if (resolvedColdProfile != prevColdProfile) {
            runSuspendCatching { catalogProjection.reloadProfileScopedState(resolvedColdProfile.id) }
            runSuspendCatching { reloadUxAndProfilePrefs(resolvedColdProfile.id) }
            if (uiStateHolder.value.enabledModules.plex && !uiStateHolder.value.isProfileSelectionRequired) {
                runSuspendCatching { plexController.onAppProfileSwitched(resolvedColdProfile) }
            }
        } else {
            runSuspendCatching { reloadUxAndProfilePrefs(resolvedColdProfile.id) }
        }
        uxPersonalization.warmCaptionOffsetsOnIo()
        val pendingEarlyCacheAfterWarm = earlyCacheJob
        if (pendingEarlyCacheAfterWarm != null) {
            pendingEarlyCacheAfterWarm.await()
            val afterEarly = uiStateHolder.value
            if (catalogProjection.catalogProjectionGen.get() == 0L &&
                !afterEarly.hasLoadedCatalog &&
                resolvedColdProfile != prevColdProfile &&
                afterEarly.enabledModules.iptvLive
            ) {
                catalogProjection.loadStartupCatalogCacheNow()
            } else if (catalogProjection.catalogProjectionGen.get() == 0L &&
                afterEarly.hasLoadedCatalog &&
                !afterEarly.catalogFromDatabase &&
                !afterEarly.isSyncing &&
                afterEarly.visibleChannels.isNotEmpty()
            ) {
                withContext(mainImmediate) {
                    deepLinks.maybeAutoResumeLastChannel(uiStateHolder.value.visibleChannels)
                }
            }
        } else if (uiStateHolder.value.enabledModules.iptvLive) {
            catalogProjection.loadStartupCatalogCacheNow()
        }
        withContext(mainImmediate) {
            catalogProjection.observeDatabase()
        }
        sync.migrateLegacyExtraEpgUrlsLocked()
        runSuspendCatching { sync.migrateDispatcharrConnections() }
        var startupCredGen = -1L
        var startupPlexCredGen = -1L
        var extraHosts: Map<String, String> = emptyMap()
        var recoveredKeystore = false
        var smbCfg = SmbDvrConfig()
        var jfCfg = JellyfinConfig()
        var plexCfg = PlexConfig()
        var tmdbCfg = TmdbConfig()
        var safLabel: String? = null
        configMutex.withLock {
            startupCredGen = jellyfin.jellyfinCredentialGen.get()
            startupPlexCredGen = plexController.plexCredentialGen.get()
            extraHosts = sync.buildExtraEpgDisplayHosts()
            refreshActiveConfiguredSecretsInternal()
            recoveredKeystore = storePlatform.consumeCredentialStoreCorruptionRecoveryFlag()
            smbCfg = runCatching { smbSecretStore.getSmbDvrConfig() }.getOrDefault(SmbDvrConfig())
            jfCfg = runCatching { jellyfinSecretStore.getJellyfinConfig() }.getOrDefault(JellyfinConfig())
            plexCfg = runCatching { plexSecretStore.getPlexConfig() }.getOrDefault(PlexConfig())
            tmdbCfg = runCatching { tmdbSecretStore.getTmdbConfig() }.getOrDefault(TmdbConfig())
            safLabel = resolvedDvrPlatform.describeConfiguredTree()
        }

        val curBeforeInfer = uiStateHolder.value
        val (effectiveModules, effectiveConfigured) = resolveStartupModules(
            prefs = prefs,
            currentModules = curBeforeInfer.enabledModules,
            modulesAlreadyConfigured = curBeforeInfer.modulesConfigured,
        ) {
            val hasIptvSources = runSuspendCatching { db.playlistSourceDao().getAll().isNotEmpty() }.getOrDefault(false)
            val hasDvrData = smbCfg.isConfigured ||
                runSuspendCatching { db.recordingDao().getAll().isNotEmpty() || db.autoDvrRuleDao().getAll().isNotEmpty() }.getOrDefault(false)
            val hasMyTeams = runSuspendCatching { db.myTeamDao().getEnabled().isNotEmpty() }.getOrDefault(false)
            ModuleUpgradeSignals(
                onboardingCompleted = curBeforeInfer.onboardingCompleted,
                hasIptvSources = hasIptvSources,
                hasDvrData = hasDvrData,
                hasMyTeams = hasMyTeams,
                iptvVodConfigured = curBeforeInfer.iptvVodEnabled,
                plexConfigured = plexCfg.isConfigured,
                jellyfinConfigured = jfCfg.isConfigured,
            )
        }
        if (effectiveConfigured && (!curBeforeInfer.modulesConfigured || effectiveModules != curBeforeInfer.enabledModules)) {
            settings.persistEnabledAppModules(effectiveModules, configured = true)
            withContext(mainImmediate) {
                uiStateHolder.update { cur ->
                    val provisional = cur.copy(
                        enabledModules = effectiveModules,
                        modulesConfigured = true,
                        iptvVodEnabled = effectiveModules.iptvVod,
                        jellyfin = if (effectiveModules.jellyfin && jellyfin.jellyfinCredentialGen.get() == startupCredGen) {
                            jellyfin.jellyfinConfigToUiState(jfCfg, cur.jellyfin)
                        } else {
                            cur.jellyfin
                        },
                        plex = if (effectiveModules.plex && plexController.plexCredentialGen.get() == startupPlexCredGen) {
                            plexController.plexConfigToStartupUiState(plexCfg, cur.plex)
                        } else {
                            cur.plex
                        },
                    )
                    provisional.copy(
                        activeSection = DialbirdStore.resolveEnabledSection(
                            provisional.activeSection,
                            effectiveModules,
                            showOnDemandTab = provisional.showOnDemandTab,
                        ),
                    )
                }
            }
        } else if (effectiveConfigured) {
            settings.persistEnabledAppModules(effectiveModules, configured = true)
        }
        if (effectiveModules.iptvLive && !initialSnap.enabledModules.iptvLive) {
            multiView.startDecoderCapProbe()
            catalogProjection.launchStartupCatalogCacheLoad()
        }
        // P69: Defer initial PeriodicSyncWorker.schedule/cancel to the single cold-start call below.
        storePlatform.onEnabledAppModulesChanged(effectiveModules, schedulePeriodicSync = false)

        // P1-20: Open the deferred foreground-start gate ONLY AFTER profile initialization,
        // Room observers, and startup module resolution have all completed.
        withContext(mainImmediate) {
            hostLifecycle.hasCompletedSeedBootstrapGate = true
            if (hostLifecycle.deferredForegroundStartPending && hostLifecycle.isHostForeground) {
                hostLifecycle.deferredForegroundStartPending = false
                hostLifecycle.onForegroundStart()
            }
        }

        val shouldHydrateJellyfin = effectiveModules.jellyfin
        userSync.initialize()
        if (shouldHydrateJellyfin && jellyfin.jellyfinCredentialGen.get() == startupCredGen) {
            if (recoveredKeystore && !jfCfg.isConfigured) {
                storePlatform.shutdownJellyfinImageLoader()
            }
            jellyfin.syncJellyfinArtworkAuth(jfCfg)
        }
        val nowPruneMs = storePlatform.currentTimeMs()
        val lastPrunedAtMs = prefs.getLong(StoreBootstrapCoordinator.PREF_PROGRESS_PRUNED_AT_MS, 0L)
        if (StoreBootstrapCoordinator.shouldPrunePlaybackProgress(lastPrunedAtMs, nowPruneMs)) {
            val cutoffMs = nowPruneMs - 30L * 86_400_000L
            val pruned = runSuspendCatching {
                db.playbackProgressDao().pruneOlderThan(cutoffMs)
                true
            }.getOrDefault(false)
            if (pruned) {
                prefs.edit(commit = false) {
                    putLong(StoreBootstrapCoordinator.PREF_PROGRESS_PRUNED_AT_MS, nowPruneMs)
                }
            }
        }
        withContext(mainImmediate) {
            uiStateHolder.update { cur ->
                cur.copy(
                    dvrSafFolderLabel = if (cur.dvrSafFolderLabel == initialUiSaf) (safLabel ?: cur.dvrSafFolderLabel) else cur.dvrSafFolderLabel,
                    smbDvr = if (cur.smbDvr == initialUiSmb) dvr.smbConfigToUiState(smbCfg) else cur.smbDvr,
                    jellyfin = if (shouldHydrateJellyfin && jellyfin.jellyfinCredentialGen.get() == startupCredGen) {
                        jellyfin.jellyfinConfigToUiState(jfCfg, cur.jellyfin)
                    } else {
                        cur.jellyfin
                    },
                    plex = if (effectiveModules.plex && plexController.plexCredentialGen.get() == startupPlexCredGen) {
                        plexController.plexConfigToStartupUiState(plexCfg, cur.plex)
                    } else {
                        cur.plex
                    },
                    tmdbConfigured = tmdbCfg.isConfigured,
                    extraEpgDisplayHosts = if (cur.extraEpgDisplayHosts == initialUiExtra) extraHosts else cur.extraEpgDisplayHosts,
                    startupCredentialsHydrated = true,
                )
            }
            if (recoveredKeystore) {
                showToast(str(VmStringKey.ERR_KEYSTORE_RECOVERED))
            }
            // H37: Startup profile & Plex state are now hydrated; release any held cold-start Plex deep link.
            startupStateHydrated = true
            deepLinks.maybeExecutePendingDeepLink()
        }
        if (effectiveModules.effectiveDvr && smbCfg.isConfigured && uiStateHolder.value.smbDvr.enabled) {
            dvr.syncSharedNasDvrLibrary(silent = true)
        }
        // M154: Reconcile any offline downloads left DOWNLOADING/QUEUED by prior process death.
        runSuspendCatching { vodDownloadController.reconcileInterruptedDownloadsOnce() }
        if (effectiveModules.plex) {
            plexController.initializeFromStore()
            vodDownloadController.refreshPlexSmartRules(uiStateHolder.value.activeProfile.id)
        }
        if (effectiveModules.effectiveSports) {
            withContext(mainImmediate) {
                sports.bootstrap()
            }
        }
        val hadCleanShutdown = prefs.getBoolean(StoreBootstrapCoordinator.PREF_DB_CLEAN_SHUTDOWN, true)
        val lastQuickCheckAtMs = prefs.getLong(StoreBootstrapCoordinator.PREF_DB_QUICK_CHECK_AT_MS, 0L)
        prefs.edit(commit = false) { putBoolean(StoreBootstrapCoordinator.PREF_DB_CLEAN_SHUTDOWN, false) }
        val stSnap = uiStateHolder.value
        resolvedSourceSyncPlatform.schedulePeriodicSync(
            intervalHours = stSnap.epgRefreshIntervalHours,
            enabled = stSnap.bgSyncEnabled && (effectiveModules.iptvLive || effectiveModules.plex),
            allowMetered = stSnap.syncOnMetered,
            forceUpdate = false,
        )
        withContext(mainImmediate) {
            if (effectiveModules.effectiveSports) {
                refreshSportsData(force = false)
            }
            if (effectiveModules.iptvLive) {
                sync.maybeSyncOnLaunch()
            }
        }
        if (StoreBootstrapCoordinator.shouldRunIntegrityQuickCheck(hadCleanShutdown, lastQuickCheckAtMs, storePlatform.currentTimeMs())) {
            scheduleDeferredIntegrityQuickCheck(initialDelayMs = 15_000L)
        }
        } finally {
            withContext(mainImmediate) {
                if (!hostLifecycle.hasCompletedSeedBootstrapGate) {
                    hostLifecycle.hasCompletedSeedBootstrapGate = true
                    if (hostLifecycle.deferredForegroundStartPending && hostLifecycle.isHostForeground) {
                        hostLifecycle.deferredForegroundStartPending = false
                        hostLifecycle.onForegroundStart()
                    }
                }
                if (!startupStateHydrated) {
                    startupStateHydrated = true
                    deepLinks.maybeExecutePendingDeepLink()
                }
            }
        }
    }
}

internal fun DialbirdStore.scheduleDeferredIntegrityQuickCheck(
    initialDelayMs: Long = 15_000L,
    force: Boolean = false,
) {
    jobs.launchKeyed(parentScope, StoreBootstrapCoordinator.JOB_DB_INTEGRITY_CHECK, ioDispatcher) {
        if (initialDelayMs > 0L) kotlinx.coroutines.delay(initialDelayMs)
        fun isStoreBusy(): Boolean {
            val st = uiStateHolder.value
            return st.isSyncing ||
                st.singlePlayer.isSinglePlayerOpen ||
                st.multiView.tileChannels.isNotEmpty() ||
                st.recordings.any { it.status == com.dialbird.app.recording.Recording.ACTIVE }
        }
        if (!force) {
            var attempts = 0
            while (attempts < 8 && isStoreBusy()) {
                attempts++
                kotlinx.coroutines.delay(15_000L)
            }
            if (isStoreBusy()) return@launchKeyed
        }
        val dbCheck = runSuspendCatching { db.runIntegrityQuickCheck() }.getOrNull()
        if (dbCheck != null) {
            if (dbCheck.ok) {
                prefs.edit(commit = false) {
                    putLong(StoreBootstrapCoordinator.PREF_DB_QUICK_CHECK_AT_MS, storePlatform.currentTimeMs())
                }
            } else {
                withContext(mainImmediate) {
                    showToast(str(VmStringKey.ERR_DATABASE_INTEGRITY_WARNING, dbCheck.messages.firstOrNull().orEmpty()))
                }
            }
        }
    }
}


internal suspend fun DialbirdStore.bootstrap_applyUserSyncModuleInference() {
    val cur = uiStateHolder.value
    if (cur.modulesConfigured) return
    val signals = withContext(ioDispatcher) {
        val smb = runCatching { smbSecretStore.getSmbDvrConfig() }.getOrDefault(SmbDvrConfig())
        val jf = runCatching { jellyfinSecretStore.getJellyfinConfig() }.getOrDefault(JellyfinConfig())
        val plex = runCatching { plexSecretStore.getPlexConfig() }.getOrDefault(PlexConfig())
        val hasSources = runSuspendCatching { db.playlistSourceDao().getAll().isNotEmpty() }.getOrDefault(false)
        val hasDvr = smb.isConfigured ||
            runSuspendCatching { db.recordingDao().getAll().isNotEmpty() || db.autoDvrRuleDao().getAll().isNotEmpty() }.getOrDefault(false)
        val hasTeams = runSuspendCatching { db.myTeamDao().getEnabled().isNotEmpty() }.getOrDefault(false)
        ModuleUpgradeSignals(
            onboardingCompleted = cur.onboardingCompleted,
            hasIptvSources = hasSources,
            hasDvrData = hasDvr,
            hasMyTeams = hasTeams,
            iptvVodConfigured = cur.iptvVodEnabled,
            plexConfigured = plex.isConfigured,
            jellyfinConfigured = jf.isConfigured,
        )
    }
    val (resolved, configured) = ModuleGatingPolicy.resolveModulesForUpgradeOrRestore(
        prefs = prefs,
        currentModules = cur.enabledModules,
        modulesAlreadyConfigured = cur.modulesConfigured,
        signals = signals,
    )
    if (!configured) return
    val prev = uiStateHolder.value.enabledModules
    settings.persistEnabledAppModules(resolved, configured = true)
    withContext(mainImmediate) {
        uiStateHolder.update { state ->
            val provisional = state.copy(
                enabledModules = resolved,
                modulesConfigured = true,
                iptvVodEnabled = resolved.iptvVod,
            )
            provisional.copy(
                activeSection = DialbirdStore.resolveEnabledSection(
                    provisional.activeSection,
                    resolved,
                    showOnDemandTab = provisional.showOnDemandTab,
                ),
            )
        }
        storePlatform.onEnabledAppModulesChanged(resolved)
        settings.applyModuleTransitionEffects(prev = prev, normalized = resolved)
    }
}

/**
 * M78: Applies modules persisted by an incoming User Sync to the live store state without
 * going through [SettingsCoordinator.setEnabledAppModules] (which checks isMutationRestricted
 * and re-stamps modules as locally edited).
 */
internal suspend fun DialbirdStore.bootstrap_applySyncedModules() {
    val synced = ModuleGatingPolicy.readPersistedModulesOrNull(prefs)?.ensureValidSelection() ?: return
    val cur = uiStateHolder.value
    if (cur.modulesConfigured && cur.enabledModules == synced) return
    val prev = cur.enabledModules
    withContext(mainImmediate) {
        uiStateHolder.update { state ->
            val provisional = state.copy(
                enabledModules = synced,
                modulesConfigured = true,
                iptvVodEnabled = synced.iptvVod,
            )
            provisional.copy(
                activeSection = DialbirdStore.resolveEnabledSection(
                    provisional.activeSection,
                    synced,
                    showOnDemandTab = provisional.showOnDemandTab,
                ),
            )
        }
        storePlatform.onEnabledAppModulesChanged(synced)
        settings.applyModuleTransitionEffects(prev = prev, normalized = synced)
    }
}


internal fun DialbirdStore.bootstrap_reloadUxAndProfilePrefs(profileId: String) {
    uxPersonalization.reloadUxAndProfilePrefs(profileId)
    val trashedForProfile = dvr.trashedIds(prefs, profileId)
    uiStateHolder.update { cur ->
        val filteredWatchlist = parentalSession.filterVodWatchlistForState(cur.vodWatchlist, cur)
        val withTrash = if (cur.trashedRecordingIds == trashedForProfile) cur else cur.copy(trashedRecordingIds = trashedForProfile)
        val next = if (filteredWatchlist === withTrash.vodWatchlist) withTrash else withTrash.copy(vodWatchlist = filteredWatchlist)
        val unified = computeUnifiedContinueWatching(next)
        if (unified == next.unifiedContinueWatching && next === cur) cur else next.copy(unifiedContinueWatching = unified)
    }
}

