package com.dialbird.app.store

import com.dialbird.app.*
import com.dialbird.app.data.config.BackgroundSyncPolicy
import com.dialbird.app.data.config.BackgroundSyncScope
import com.dialbird.app.data.config.CaptionStylePrefs
import com.dialbird.app.data.config.CatchupTemplateEngine
import com.dialbird.app.data.config.CommercialSkipMode
import com.dialbird.app.data.config.CommercialSkipPolicy
import com.dialbird.app.data.config.DoviProfile7Mode
import com.dialbird.app.data.config.DvrPaddingPolicy
import com.dialbird.app.data.config.EnabledAppModules
import com.dialbird.app.data.config.JellyfinConfig
import com.dialbird.app.data.config.LiveTimeshiftPolicy
import com.dialbird.app.data.config.ModuleGatingPolicy
import com.dialbird.app.data.config.ModuleUpgradeSignals
import com.dialbird.app.data.config.PlexAudioPassthroughCodec
import com.dialbird.app.data.config.PlexConfig
import com.dialbird.app.data.config.PlexSubtitlePolicy
import com.dialbird.app.data.config.PreferencesStore
import com.dialbird.app.data.config.RemoteKeyBindings
import com.dialbird.app.data.config.SmbDvrConfig
import com.dialbird.app.data.config.StartupCacheStats
import com.dialbird.app.data.config.StartupCatalogCache
import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.config.UserAgentPresets
import com.dialbird.app.data.config.UxPreferencesStore
import com.dialbird.app.data.config.runSuspendCatching
import com.dialbird.app.data.db.UserProfileEntity
import com.dialbird.app.data.ingest.DohProvider
import com.dialbird.app.data.mapping.ChannelGrouping
import com.dialbird.app.data.mapping.CountryChannelFilter
import com.dialbird.app.data.mapping.CountryFilterMode
import com.dialbird.app.data.mapping.TitleOptimizer
import com.dialbird.app.player.AbrPolicy
import com.dialbird.app.player.AfrMode
import com.dialbird.app.player.AfrScope
import com.dialbird.app.player.AudioOutputMode
import com.dialbird.app.player.BroadcastLoudnessMode
import com.dialbird.app.player.LiveBufferProfile
import com.dialbird.app.player.PlaybackConstants
import com.dialbird.app.player.PlaybackEnginePreference
import com.dialbird.app.player.PlayerEngineConfig
import com.dialbird.app.player.VideoDecoderMode
import com.dialbird.app.player.VodTrackMatcher
import com.dialbird.app.recording.Recording
import com.dialbird.app.ui.theme.AppThemeMode
import com.dialbird.app.vm.ParentalIdleRelockPolicy
import com.dialbird.app.vm.ProfileController
import com.dialbird.app.vm.core.SyncPreferenceKeys
import com.dialbird.app.vm.core.VmStringKey
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.decodeFromString

/**
 * Phase 2 (`R4`): Startup bootstrap, stored-preference hydration, custom-seed recovery,
 * and profile/UX preference reload extracted from [DialbirdStore].
 */
internal class StoreBootstrapCoordinator(
    private val store: DialbirdStore,
) {
    fun buildInitialUiState(
        autoStartStartupLoads: Boolean,
        initialCustomSeedPresent: Boolean,
        hasCustomSeedBootstrap: Boolean,
    ): MainUiState {
        return with(store) {
        val isTv = storePlatform.isTvDevice()
        val savedCap = prefs.getInt("mv_decoder_cap", 2).coerceIn(1, 4)
        val onboardingDone = prefs.getBoolean("onboarding_completed", false)
        val modulesConfiguredPref = prefs.getBoolean("modules_configured", false)
        val initialModules = readStoredEnabledAppModules()
        val restoredSectionRaw = storePlatform.savedStateGetString(DialbirdStoreKeys.KEY_NAV_SECTION)
            ?.let { saved -> NavSection.entries.firstOrNull { it.name == saved } }
            ?: if (modulesConfiguredPref && initialModules.isPlexOnly) NavSection.VOD_LIBRARY else NavSection.TV_GUIDE
        val restoredSection = if (modulesConfiguredPref) {
            DialbirdStore.resolveEnabledSection(restoredSectionRaw, initialModules, showOnDemandTab = initialModules.hasAnyVod)
        } else {
            restoredSectionRaw
        }
        // Never restore private directory text or group names before the profile and grants are known.
        storePlatform.savedStateSetString(DialbirdStoreKeys.KEY_SELECTED_BUCKET, null)
        storePlatform.savedStateSetString(DialbirdStoreKeys.KEY_DIRECTORY_SEARCH, null)
        val initialUx = UxPreferencesStore.readUxSettings(prefs)
        val initialWatchlist = if (autoStartStartupLoads) emptyList() else
            UxPreferencesStore.readVodWatchlist(prefs, profileId = UserProfileEntity.DEFAULT_ID)
        val initialFollowed = if (autoStartStartupLoads) emptyList() else
            UxPreferencesStore.readFollowedProgrammes(prefs, profileId = UserProfileEntity.DEFAULT_ID)
        val initialSpeedHistory = if (autoStartStartupLoads) emptyList() else UxPreferencesStore.readSpeedTestHistory(prefs)
        val pendingCustomSeed = initialCustomSeedPresent && hasCustomSeedBootstrap
        val initialState = MainUiState(
            parent = parental.rules(),
            activeSection = restoredSection,
            tvGuideGridMode = prefs.getBoolean("tv_guide_grid_mode", true),
            isTvDevice = isTv,
            supportsHandheldPip = storePlatform.supportsHandheldPip(),
            onboardingCompleted = onboardingDone,
            showOnboardingOverlay = !onboardingDone || pendingCustomSeed,
            customSeedImportPending = pendingCustomSeed,
            customSeedImportError = null,
            onboardingCanDismiss = onboardingDone,
            selectedRegions = prefs.getStringSet("selected_regions", emptySet()).orEmpty().toSet(),
            selectedMetros = prefs.getStringSet("selected_metros", emptySet()).orEmpty().toSet(),
            enabledLeagues = prefs.getStringSet("enabled_leagues", emptySet()).orEmpty().toSet(),
            useDeviceLocalTimezone = prefs.getBoolean("use_device_local_timezone", true),
            manualTimezoneId = prefs.getString("manual_timezone_id", "").orEmpty(),
            use24HourTime = prefs.getBoolean("use_24h_time", false),
            autoResumeLastChannel = prefs.getBoolean("auto_resume_last_channel", false),
            defaultUserAgent = UserAgentPresets.normalizeUpgradedUserAgent(
                prefs.getString("default_user_agent", StreamUrlResolver.DEFAULT_USER_AGENT)
                    ?: StreamUrlResolver.DEFAULT_USER_AGENT,
            ).ifBlank { StreamUrlResolver.DEFAULT_USER_AGENT },
            multiViewDecoderCap = savedCap,
            bgSyncEnabled = prefs.getBoolean(SyncPreferenceKeys.PREF_BG_SYNC_ENABLED, true),
            bgSyncScope = BackgroundSyncScope.fromString(prefs.getString(SyncPreferenceKeys.PREF_BG_SYNC_SCOPE, null)),
            syncOnLaunch = prefs.getBoolean("sync_on_launch", true),
            syncOnMetered = prefs.getBoolean("sync_on_metered", false),
            epgRefreshIntervalHours = BackgroundSyncPolicy.clampIntervalHours(prefs.getInt("epg_refresh_hours", 12)),
            startupCatalogCacheEnabled = prefs.getBoolean(StartupCatalogCache.PREF_ENABLED, true),
            showUnhealthyFeeds = prefs.getBoolean("show_unhealthy_feeds", true),
            afrMode = AfrMode.fromString(prefs.getString("afr_mode", AfrMode.SEAMLESS_ONLY.name)),
            afrSwitchDelayMs = prefs.getInt("afr_switch_delay_ms", 0).coerceIn(0, 3000),
            liveBufferProfile = LiveBufferProfile.fromString(prefs.getString("live_buffer_profile", LiveBufferProfile.NORMAL.name)),
            audioOutputMode = AudioOutputMode.fromString(prefs.getString("audio_output_mode", AudioOutputMode.AUTO.name)),
            videoDecoderMode = VideoDecoderMode.fromString(prefs.getString("video_decoder_mode", VideoDecoderMode.HARDWARE.name)),
            abrPolicy = AbrPolicy.fromString(prefs.getString("abr_policy", AbrPolicy.AUTO_ABR.name)),
            tunneledPlayback = prefs.getBoolean("tunneled_playback", false),
            audioSyncOffsetMs = prefs.getInt("audio_sync_offset_ms", 0).coerceIn(-1000, 1000),
            stereoDownmix = prefs.getBoolean("stereo_downmix", false),
            previewInGuide = prefs.getBoolean("preview_in_guide", false),
            showCornerClock = prefs.getBoolean("show_corner_clock", false),
            invertChannelUpDown = prefs.getBoolean("invert_ch_up_down", false),
            themeMode = AppThemeMode.fromPref(prefs.getString("theme_mode", null), isTvDefault = isTv),
            themeLightStartMin = prefs.getInt("theme_light_start_min", 7 * 60).coerceIn(0, 1439),
            themeDarkStartMin = prefs.getInt("theme_dark_start_min", 20 * 60).coerceIn(0, 1439),
            lastChannelId = null,
            appLanguageTag = localeHost.readEffectiveLanguageTag(),
            dvrSafTreeUri = resolvedDvrPlatform.readConfiguredSafTreeUri(),
            dvrPrePaddingMin = DvrPaddingPolicy.clampPre(prefs.getInt("dvr_pre_padding_min", 0)),
            dvrPostPaddingMin = DvrPaddingPolicy.clampPost(prefs.getInt("dvr_post_padding_min", 15)),
            liveTimeshiftSec = LiveTimeshiftPolicy.clamp(prefs.getInt("live_timeshift_sec", 0)),
            remoteKeyBindings = readStoredRemoteKeyBindings(),
            captionStyle = readStoredCaptionStyle(),
            bgAudioEnabled = prefs.getBoolean("bg_audio_enabled", false),
            biometricParentalEnabled = prefs.getBoolean("biometric_parental_enabled", false),
            parentalIdleRelockMinutes = ParentalIdleRelockPolicy.clamp(
                prefs.getInt(ParentalIdleRelockPolicy.PREF_KEY, ParentalIdleRelockPolicy.DEFAULT_MINUTES),
            ),
            commercialSkipMode = CommercialSkipMode.fromString(prefs.getString("commercial_skip_mode", CommercialSkipMode.PROMPT.name)),
            commercialJumpSec = CommercialSkipPolicy.clampJumpSec(prefs.getInt("commercial_jump_sec", CommercialSkipPolicy.DEFAULT_JUMP_SEC)),
            strictHttpsCredentials = storePlatform.hydrateStrictHttpsPref().also {
                CatchupTemplateEngine.hydrateXtreamTimeshiftFormats(prefs)
            },
            allowedCountries = CountryChannelFilter.normalizeAllowedSet(
                prefs.getStringSet("allowed_countries", emptySet()).orEmpty(),
            ),
            countryFilterIncludeUntagged = prefs.getBoolean("country_filter_include_untagged", true),
            countryFilterMode = CountryFilterMode.fromString(
                prefs.getString("country_filter_mode", CountryFilterMode.INCLUDE_ONLY.name),
            ),
            titleOptimizerEnabled = prefs.getBoolean("title_optimizer_enabled", TitleOptimizer.DEFAULT_ENABLED),
            titleOptimizerStripCountryPrefixes = prefs.getBoolean("title_optimizer_strip_country", true),
            titleOptimizerWords = readStoredTitleOptimizerWords(),
            iptvVodEnabled = prefs.getBoolean("iptv_vod_enabled", false),
            multiViewSmartScaling = prefs.getBoolean("mv_smart_scaling", true),
            sourceCatchupOffsets = readStoredSourceCatchupOffsets(),
            scoreAlertsEnabled = prefs.getBoolean("score_alerts_enabled", false),
            scoreAlertsSpoilerSafe = prefs.getBoolean("score_alerts_spoiler_safe", false),
            autoPreviewInGuide = prefs.getBoolean("auto_preview_in_guide", false),
            afrScope = AfrScope.fromString(prefs.getString("afr_scope", AfrScope.ALL.name)),
            broadcastLoudnessMode = BroadcastLoudnessMode.fromString(
                prefs.getString("broadcast_loudness_mode", BroadcastLoudnessMode.OFF.name),
            ),
            autoPlayNextEpisode = prefs.getBoolean("auto_play_next_episode", true),
            preferredVodAudioLang = VodTrackMatcher.normalizeLanguageCode(prefs.getString("preferred_vod_audio_lang", "")),
            preferredVodSubtitleLang = VodTrackMatcher.normalizeLanguageCode(prefs.getString("preferred_vod_subtitle_lang", "")),
            audioGainPercent = PlaybackConstants.clampAudioGainPercent(
                prefs.getInt("audio_gain_percent", PlaybackConstants.MIN_AUDIO_GAIN_PERCENT),
            ),
            playbackEnginePreference = PlaybackEnginePreference.fromString(
                prefs.getString("playback_engine_preference", PlaybackEnginePreference.AUTO.name),
            ),
            enabledModules = initialModules,
            modulesConfigured = modulesConfiguredPref,
            doviProfile7Mode = DoviProfile7Mode.fromString(
                prefs.getString("dovi_profile7_mode", DoviProfile7Mode.CONVERT_TO_8_1.name),
            ),
            pgsHdrBrightnessPercent = prefs.getInt("pgs_hdr_brightness_percent", 70)
                .coerceIn(PlayerEngineConfig.MIN_PGS_HDR_BRIGHTNESS_PERCENT, PlayerEngineConfig.MAX_PGS_HDR_BRIGHTNESS_PERCENT),
            useLibassForAss = prefs.getBoolean("use_libass_for_ass", true),
            forceTrueHdPassthrough = prefs.getBoolean("force_truehd_passthrough", false),
            plexAudioPassthroughCodecs = readStoredPlexPassthroughCodecs(),
            plexSubtitlePolicy = PlexSubtitlePolicy.fromString(
                prefs.getString("plex_subtitle_policy", PlexSubtitlePolicy.CLIENT_SIDE_NEVER_BURN.name),
            ),
            showFormatBadges = initialUx.showFormatBadges,
            subUseMargins = initialUx.subUseMargins,
            simpleTvMode = initialUx.simpleTvMode,
            rewindOnResumeSec = initialUx.rewindOnResumeSec,
            watchedThresholdPercent = initialUx.watchedThresholdPercent,
            dohEnabled = initialUx.dohEnabled,
            dohProvider = DohProvider.fromId(initialUx.dohProvider),
            vodWatchlist = initialWatchlist,
            followedProgrammes = initialFollowed,
            introDbEnabled = prefs.getBoolean("introdb_enabled", false),
            hideUnstartedEpisodeSpoilers = prefs.getBoolean("hide_unstarted_episode_spoilers", false),
            jellyfinSkipMode = prefs.getString("jellyfin_skip_mode", null)?.let { raw ->
                JellyfinSkipSegmentMode.entries.firstOrNull { it.name.equals(raw, ignoreCase = true) }
            } ?: JellyfinSkipSegmentMode.PROMPT,
            offlineMaxStorageGb = DialbirdStore.readStoredOfflineMaxStorageGb(prefs),
            speedTest = SpeedTestUiState(
                lastResult = initialSpeedHistory.firstOrNull(),
                history = initialSpeedHistory,
            ),
        )
        initialState.copy(vodWatchlist = parentalSession.filterVodWatchlistForState(initialWatchlist, initialState))
        }
    }

    fun readStoredRemoteKeyBindings(): RemoteKeyBindings {
        return with(store) {
            val raw = prefs.getString("remote_key_bindings_json", null)?.takeIf { it.isNotBlank() }
                ?: return RemoteKeyBindings()
            runCatching { prefJson.decodeFromString<RemoteKeyBindings>(raw) }.getOrDefault(RemoteKeyBindings())
        }
    }

    fun readStoredCaptionStyle(): CaptionStylePrefs {
        return with(store) {
            val raw = prefs.getString("caption_style_json", null)?.takeIf { it.isNotBlank() }
                ?: return CaptionStylePrefs()
            runCatching { prefJson.decodeFromString<CaptionStylePrefs>(raw).normalized() }
                .getOrDefault(CaptionStylePrefs())
        }
    }

    fun readStoredSourceCatchupOffsets(): Map<String, Int> {
        return with(store) {
            val raw = prefs.getString("source_catchup_offsets_json", null)?.takeIf { it.isNotBlank() }
                ?: return emptyMap()
            runCatching {
                prefJson.decodeFromString<Map<String, Int>>(raw)
                    .mapValues { (_, v) -> v.coerceIn(-720, 720) }
                    .filterValues { it != 0 }
            }.getOrDefault(emptyMap())
        }
    }

    fun readStoredTitleOptimizerWords(): List<String> {
        return with(store) {
            val raw = prefs.getString("title_optimizer_words_json", null)
                ?: return TitleOptimizer.DEFAULT_WORDS
            runCatching {
                TitleOptimizer.normalizeWords(prefJson.decodeFromString<List<String>>(raw))
            }.getOrElse { TitleOptimizer.DEFAULT_WORDS }
        }
    }

    fun readStoredEnabledAppModules(): EnabledAppModules =
        ModuleGatingPolicy.readPersistedModulesOrNull(store.prefs) ?: EnabledAppModules()

    fun readStoredPlexPassthroughCodecs(): Set<PlexAudioPassthroughCodec> {
        return with(store) {
            if (!prefs.contains("plex_audio_passthrough_codecs")) {
                return PlayerEngineConfig.DEFAULT_PLEX_PASSTHROUGH_CODECS
            }
            prefs.getStringSet("plex_audio_passthrough_codecs", emptySet())
                .mapNotNull { PlexAudioPassthroughCodec.fromStringOrNull(it) }
                .toSet()
        }
    }

    fun retryCustomSeedBootstrap() {
        with(store) {
            if (runCustomSeedBootstrap == null) return
            val cur = uiStateHolder.value
            if (cur.customSeedImportError == null || cur.customSeedImportPending) return
            hostLifecycle.hasCompletedSeedBootstrapGate = false
            uiStateHolder.update { it.copy(customSeedImportPending = true, customSeedImportError = null) }
            this@StoreBootstrapCoordinator.startBackgroundInitialization(skipCustomSeed = false)
        }
    }

    fun continueAfterCustomSeedFailure() {
        with(store) {
            val cur = uiStateHolder.value
            if (cur.customSeedImportError == null || cur.customSeedRecoveryRequired || cur.customSeedImportPending) return
            uiStateHolder.update { it.copy(customSeedImportPending = false, customSeedImportError = null) }
            this@StoreBootstrapCoordinator.startBackgroundInitialization(skipCustomSeed = true)
        }
    }

    fun startBackgroundInitialization(skipCustomSeed: Boolean = false) {
        with(store) {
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
                canLoadStartupCatalogCacheEarly(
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
            var hydrationCompleted = false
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
                            catalogProjection.clearProfileIndexes()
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
                runSuspendCatching { this@StoreBootstrapCoordinator.reloadUxAndProfilePrefs(resolvedColdProfile.id) }
                withContext(mainImmediate) {
                    showToast(str(VmStringKey.ERR_DATABASE_UNAVAILABLE))
                }
                return@launchKeyed
            }
            if (resolvedColdProfile != prevColdProfile) {
                runSuspendCatching { catalogProjection.reloadProfileScopedState(resolvedColdProfile.id) }
                runSuspendCatching { this@StoreBootstrapCoordinator.reloadUxAndProfilePrefs(resolvedColdProfile.id) }
                if (uiStateHolder.value.enabledModules.plex && !uiStateHolder.value.isProfileSelectionRequired) {
                    runSuspendCatching { plexController.onAppProfileSwitched(resolvedColdProfile) }
                }
            } else {
                runSuspendCatching { this@StoreBootstrapCoordinator.reloadUxAndProfilePrefs(resolvedColdProfile.id) }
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
            // S02: Recover any interrupted two-phase sync apply checkpoint BEFORE initializing or running sync.
            runSuspendCatching { userSync.recoverPendingApplyCheckpointIfNeeded() }
            userSync.initialize()
            // S01: Surface any corrupt personalization store health on startup before sync/edits.
            refreshPersonalizationHealth()
            // S03/S04/P03: Surface pending/conflict/blocked offline outbox entries on startup.
            runSuspendCatching { refreshOutboxSyncStatus() }
            if (shouldHydrateJellyfin && jellyfin.jellyfinCredentialGen.get() == startupCredGen) {
                if (recoveredKeystore && !jfCfg.isConfigured) {
                    storePlatform.shutdownJellyfinImageLoader()
                }
                jellyfin.syncJellyfinArtworkAuth(jfCfg)
            }
            val nowPruneMs = storePlatform.currentTimeMs()
            val lastPrunedAtMs = prefs.getLong(PREF_PROGRESS_PRUNED_AT_MS, 0L)
            if (shouldPrunePlaybackProgress(lastPrunedAtMs, nowPruneMs)) {
                val cutoffMs = nowPruneMs - 30L * 86_400_000L
                val pruned = runSuspendCatching {
                    db.playbackProgressDao().pruneOlderThan(cutoffMs)
                    true
                }.getOrDefault(false)
                if (pruned) {
                    prefs.edit(commit = false) {
                        putLong(PREF_PROGRESS_PRUNED_AT_MS, nowPruneMs)
                    }
                }
            }
            uxPersonalization.refreshTmdbConfiguration()
            hydrationCompleted = true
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
                // The foreground start above ran before the server was known.
                if (shouldHydrateJellyfin) jellyfin.flushOfflineProgress()
            }
            if (effectiveModules.effectiveDvr && smbCfg.isConfigured && uiStateHolder.value.smbDvr.enabled) {
                dvr.syncSharedNasDvrLibrary(silent = true)
            }
            // D01: Reconcile any unresolved Dispatcharr booking intents left across timeouts or restarts.
            if (effectiveModules.effectiveDvr) {
                runSuspendCatching { dvr.reconcilePendingDispatcharrBookings() }
            }
            // G01: Hydrate local library roots & profile-scoped editions when Local Media is enabled.
            if (effectiveModules.localMedia) {
                runSuspendCatching { localMediaController.refresh(uiStateHolder.value.activeProfile.id) }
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
            val hadCleanShutdown = hostLifecycle.previousShutdownWasClean
            val lastQuickCheckAtMs = prefs.getLong(PREF_DB_QUICK_CHECK_AT_MS, 0L)
            prefs.edit(commit = false) { putBoolean(PREF_DB_CLEAN_SHUTDOWN, hostLifecycle.backgroundedSinceLaunch) }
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
            if (shouldRunIntegrityQuickCheck(hadCleanShutdown, lastQuickCheckAtMs, storePlatform.currentTimeMs())) {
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
                    if (hydrationCompleted && !startupStateHydrated) {
                        startupStateHydrated = true
                        deepLinks.maybeExecutePendingDeepLink()
                    }
                }
            }
        }
        }
    }

    fun scheduleDeferredIntegrityQuickCheck(
        initialDelayMs: Long = 15_000L,
        force: Boolean = false,
    ) {
        with(store) {
        jobs.launchKeyed(parentScope, JOB_DB_INTEGRITY_CHECK, ioDispatcher) {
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
                        putLong(PREF_DB_QUICK_CHECK_AT_MS, storePlatform.currentTimeMs())
                    }
                } else {
                    withContext(mainImmediate) {
                        showToast(str(VmStringKey.ERR_DATABASE_INTEGRITY_WARNING, dbCheck.messages.firstOrNull().orEmpty()))
                    }
                }
            }
        }
        }
    }

    suspend fun applyUserSyncModuleInference() {
        with(store) {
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
    }

    /**
     * M78: Applies modules persisted by an incoming User Sync to the live store state without
     * going through [SettingsCoordinator.setEnabledAppModules] (which checks isMutationRestricted
     * and re-stamps modules as locally edited).
     */
    suspend fun applySyncedModules() {
        with(store) {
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
    }

    fun reloadUxAndProfilePrefs(profileId: String) {
        with(store) {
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
    }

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

