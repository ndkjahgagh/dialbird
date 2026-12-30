package com.dialbird.app.store

import com.dialbird.app.ActivePlaybackTarget
import com.dialbird.app.DialbirdStore
import com.dialbird.app.IptvVodUiState
import com.dialbird.app.MainUiState
import com.dialbird.app.NavSection
import com.dialbird.app.data.mapping.CountryChannelFilter
import com.dialbird.app.data.mapping.CountryFilterMode
import com.dialbird.app.data.config.DoviProfile7Mode
import com.dialbird.app.data.config.EnabledAppModules
import com.dialbird.app.data.config.LiveTimeshiftPolicy
import com.dialbird.app.data.config.ModuleGatingPolicy
import com.dialbird.app.data.config.PlexAudioPassthroughCodec
import com.dialbird.app.data.config.PlexSubtitlePolicy
import com.dialbird.app.data.config.RemoteKeyBindings
import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.config.UrlSecurityPolicy
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.StorageMaintenancePolicy
import com.dialbird.app.data.ingest.SyncRepository
import com.dialbird.app.data.mapping.TitleOptimizer
import com.dialbird.app.data.config.UserAgentPresets
import com.dialbird.app.data.net.toParsedHttpUrlOrNull
import com.dialbird.app.player.AbrPolicy
import com.dialbird.app.player.AfrMode
import com.dialbird.app.player.AfrScope
import com.dialbird.app.player.AudioOutputMode
import com.dialbird.app.player.BroadcastLoudnessMode
import com.dialbird.app.player.LiveBufferProfile
import com.dialbird.app.player.PictureAdjustments
import com.dialbird.app.player.PlaybackConstants
import com.dialbird.app.player.PlaybackEnginePreference
import com.dialbird.app.player.PlayerEngineConfig
import com.dialbird.app.player.VideoAspectMode
import com.dialbird.app.player.VideoDecoderMode
import com.dialbird.app.player.VodTrackMatcher
import com.dialbird.app.player.api.SlotPlaybackStatus
import com.dialbird.app.ui.theme.AppThemeMode
import com.dialbird.app.vm.ParentalIdleRelockPolicy
import com.dialbird.app.vm.core.VmStringKey
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString

/**
 * Single policy-enforcing settings facade (`P0-03`, `PL-P1-00b`, `P1-20`, `P2-07`):
 * - Routes all 14 previously-unguarded persistent mutators through `requireUnlockedMutationSilent()`.
 * - Propagates `setVideoDecoderMode`, `setAudioOutputMode`, and `setStereoDownmix` live via
 *   `playbackEngine.applyLiveSettings(...)` across active single-player, preview, and multi-view slots.
 * - Uses `-100` (`EXPLICIT_MIN_AUDIO_GAIN_SENTINEL`) so per-channel `100%` overrides global boost `> 100%`
 *   without breaking legacy Room `defaultValue = "100"` (= inherit global).
 * - Stops matching `activeOfflineDownload` and active Cast sessions in `applyModuleTransitionEffects`.
 */
class SettingsCoordinator internal constructor(
    private val store: DialbirdStore,
) {
    private fun requireUnlocked(): Boolean = store.parentalSession.requireUnlockedMutationSilent()

    fun setUseDeviceLocalTimezone(useLocal: Boolean) {
        store.prefs.edit { putBoolean("use_device_local_timezone", useLocal) }
        store.uiStateHolder.update { it.copy(useDeviceLocalTimezone = useLocal) }
    }

    fun setManualTimezoneId(tzId: String) {
        val clean = tzId.trim()
        store.prefs.edit { putString("manual_timezone_id", clean) }
        store.uiStateHolder.update { it.copy(manualTimezoneId = clean) }
    }

    fun setUse24HourTime(use24h: Boolean) {
        store.prefs.edit { putBoolean("use_24h_time", use24h) }
        store.uiStateHolder.update { it.copy(use24HourTime = use24h) }
    }

    fun setAutoResumeLastChannel(enabled: Boolean) {
        if (!requireUnlocked()) return
        store.prefs.edit { putBoolean("auto_resume_last_channel", enabled) }
        store.uiStateHolder.update { it.copy(autoResumeLastChannel = enabled) }
    }

    fun setDefaultUserAgent(ua: String) {
        if (!requireUnlocked()) return
        val sanitized = StreamUrlResolver.sanitizeHeaderValue(ua).trim()
        val clean = if (sanitized.isBlank()) {
            StreamUrlResolver.DEFAULT_USER_AGENT
        } else {
            UserAgentPresets.normalizeUpgradedUserAgent(sanitized)
        }
        store.prefs.edit { putString("default_user_agent", clean) }
        store.uiStateHolder.update { it.copy(defaultUserAgent = clean) }
        store.showToast(store.str(VmStringKey.ERR_DEFAULT_UA_UPDATED))
    }

    fun setAfrMode(mode: AfrMode) {
        store.prefs.edit { putString("afr_mode", mode.name) }
        store.uiStateHolder.update { it.copy(afrMode = mode) }
        applyLiveAvEngineSettingsIfOpen()
    }

    fun setAfrSwitchDelayMs(delayMs: Int) {
        val safe = delayMs.coerceIn(0, 3000)
        store.prefs.edit { putInt("afr_switch_delay_ms", safe) }
        store.uiStateHolder.update { it.copy(afrSwitchDelayMs = safe) }
    }

    fun setLiveBufferProfile(profile: LiveBufferProfile) {
        store.prefs.edit { putString("live_buffer_profile", profile.name) }
        store.uiStateHolder.update { it.copy(liveBufferProfile = profile) }
    }

    fun setAudioOutputMode(mode: AudioOutputMode) {
        store.prefs.edit { putString("audio_output_mode", mode.name) }
        store.uiStateHolder.update { it.copy(audioOutputMode = mode) }
        // PL-P1-00b: propagate live to active engine slots immediately.
        applyLiveAvEngineSettingsIfOpen()
    }

    fun setVideoDecoderMode(mode: VideoDecoderMode) {
        store.prefs.edit { putString("video_decoder_mode", mode.name) }
        store.uiStateHolder.update { it.copy(videoDecoderMode = mode) }
        // PL-P1-00b: propagate live to active engine slots immediately.
        applyLiveAvEngineSettingsIfOpen()
    }

    fun setAbrPolicy(policy: AbrPolicy) {
        store.prefs.edit { putString("abr_policy", policy.name) }
        store.uiStateHolder.update { it.copy(abrPolicy = policy) }
        applyLiveAvEngineSettingsIfOpen()
    }

    fun setTunneledPlayback(enabled: Boolean) {
        store.prefs.edit { putBoolean("tunneled_playback", enabled) }
        store.uiStateHolder.update { it.copy(tunneledPlayback = enabled) }
        applyLiveAvEngineSettingsIfOpen()
    }

    fun setAudioSyncOffsetMs(offsetMs: Int) {
        val clamped = offsetMs.coerceIn(-1000, 1000)
        store.prefs.edit { putInt("audio_sync_offset_ms", clamped) }
        store.uiStateHolder.update { it.copy(audioSyncOffsetMs = clamped) }
        val st = store.uiStateHolder.value
        val activeCh = when {
            st.singlePlayer.isSinglePlayerOpen -> st.singlePlayer.activeChannelId
            st.guidePreviewChannelId != null -> st.guidePreviewChannelId
            else -> null
        }
        val chOverride = activeCh?.let { st.channelPrefs[it]?.audioOffsetMs }?.takeIf { it != 0 }
        store.playbackEngine.updateAudioSyncOffsetMs(chOverride ?: clamped)
    }

    fun setStereoDownmix(enabled: Boolean) {
        store.prefs.edit { putBoolean("stereo_downmix", enabled) }
        store.uiStateHolder.update { it.copy(stereoDownmix = enabled) }
        // PL-P1-00b: propagate live to active engine slots immediately.
        applyLiveAvEngineSettingsIfOpen()
    }

    fun setBroadcastLoudnessMode(mode: BroadcastLoudnessMode) {
        store.prefs.edit { putString("broadcast_loudness_mode", mode.name) }
        store.playbackEngine.updateBroadcastLoudnessMode(mode)
        store.uiStateHolder.update { it.copy(broadcastLoudnessMode = mode) }
        applyLiveAvEngineSettingsIfOpen()
    }

    fun setAfrScope(scope: AfrScope) {
        store.prefs.edit { putString("afr_scope", scope.name) }
        store.uiStateHolder.update { it.copy(afrScope = scope) }
    }

    fun setAutoPlayNextEpisode(enabled: Boolean) {
        store.prefs.edit { putBoolean("auto_play_next_episode", enabled) }
        store.uiStateHolder.update { it.copy(autoPlayNextEpisode = enabled) }
    }

    fun setPreferredVodAudioLang(langCode: String) {
        val norm = VodTrackMatcher.normalizeLanguageCode(langCode)
        store.prefs.edit { putString("preferred_vod_audio_lang", norm) }
        store.uiStateHolder.update { it.copy(preferredVodAudioLang = norm) }
    }

    fun setPreferredVodSubtitleLang(langCode: String) {
        val norm = VodTrackMatcher.normalizeLanguageCode(langCode)
        store.prefs.edit { putString("preferred_vod_subtitle_lang", norm) }
        store.uiStateHolder.update { it.copy(preferredVodSubtitleLang = norm) }
    }

    internal fun persistEnabledAppModules(modules: EnabledAppModules, configured: Boolean = true, commit: Boolean = true) {
        ModuleGatingPolicy.persistModules(store.prefs, modules, configured, commit = commit)
    }

    fun setEnabledAppModules(next: EnabledAppModules) {
        if (store.uiStateHolder.value.isMutationRestricted) {
            store.selectSection(NavSection.SETTINGS)
            return
        }
        val normalized = next.ensureValidSelection()
        if (normalized != next) {
            store.showToast(store.str(VmStringKey.MODULES_AT_LEAST_ONE_REQUIRED))
        }
        val prev = store.uiStateHolder.value.enabledModules
        persistEnabledAppModules(normalized, configured = true, commit = false)
        store.userSync.recordModulesChanged(normalized)
        store.uiStateHolder.update { cur ->
            val provisionallyUpdated = cur.copy(
                enabledModules = normalized,
                modulesConfigured = true,
                iptvVodEnabled = normalized.iptvVod,
                iptvVod = if (normalized.iptvVod) cur.iptvVod else IptvVodUiState(),
            )
            val showVod = provisionallyUpdated.showOnDemandTab
            val nextSection = DialbirdStore.resolveEnabledSection(cur.activeSection, normalized, showOnDemandTab = showVod)
            val nextOnDemandKey = when {
                !showVod -> ""
                cur.selectedOnDemandSourceKey == "plex" && !normalized.plex -> ""
                cur.selectedOnDemandSourceKey == "jellyfin" && !normalized.jellyfin -> ""
                cur.selectedOnDemandSourceKey.isNotBlank() &&
                    cur.selectedOnDemandSourceKey != "plex" &&
                    cur.selectedOnDemandSourceKey != "jellyfin" &&
                    !normalized.iptvVod -> ""
                else -> cur.selectedOnDemandSourceKey
            }
            provisionallyUpdated.copy(
                activeSection = nextSection,
                selectedOnDemandSourceKey = nextOnDemandKey,
            )
        }
        store.storePlatform.onEnabledAppModulesChanged(normalized)
        applyModuleTransitionEffects(prev = prev, normalized = normalized)
    }

    internal fun applyModuleTransitionEffects(
        prev: EnabledAppModules,
        normalized: EnabledAppModules,
    ) {
        val curActiveTarget = store.activeTarget
        val curOffline = store.singlePlayback.activeOfflineDownload
        if (!normalized.iptvLive && prev.iptvLive) {
            store.sync.shutdownForModuleDisabled()
            store.releaseMultiViewPlayers()
            store.stopGuidePreview()
            store.jobs.cancel(ParentalSessionCoordinator.JOB_EPG_RELOAD)
            store.jobs.cancel(JOB_GUIDE_HEALTH)
            store.jobs.cancel(JOB_REPLAY_GUIDE_LOAD)
            store.jobs.cancel(JOB_RECLASSIFY)
            store.uxPersonalization.cancelFollowedEvaluation()
            store.uxPersonalization.dismissCatchupDiagnostics()
            store.jobs.cancel(JOB_TV_HOME_SYNC)
            store.jobs.cancel(JOB_TV_HOME_WATCH_NEXT)
            store.jobs.cancel(JOB_ZAP_DEBOUNCE)
            store.singlePlayback.cancelSlot0Recovery()
            store.reminders.stopWatcher()
            store.reminders.dismissReminderBanner(acknowledge = false)
            store.reminders.syncForegroundReminderHandler()
            // P1-20: stop active Cast sessions for disabled iptvLive module.
            store.castBridge.stopCastPlaybackIfMatches {
                it is ActivePlaybackTarget.LiveChannel ||
                    it is ActivePlaybackTarget.CatchupProgram ||
                    it is ActivePlaybackTarget.ReplayVod
            }
            val offlineIsLiveCatchup = curOffline != null && curOffline.itemKind.equals("catchup", ignoreCase = true)
            if (curActiveTarget is ActivePlaybackTarget.LiveChannel ||
                curActiveTarget is ActivePlaybackTarget.CatchupProgram ||
                curActiveTarget is ActivePlaybackTarget.ReplayVod ||
                offlineIsLiveCatchup
            ) {
                store.closeSinglePlayer()
            }
        }
        if (!normalized.effectiveSports && prev.effectiveSports) {
            store.sports.shutdownForModuleDisabled()
        }
        if (!normalized.effectiveDvr && prev.effectiveDvr) {
            store.dvr.shutdownForModuleDisabled()
        }
        if (!normalized.iptvVod && prev.iptvVod) {
            store.vod.resetForDisabled()
            store.uxPersonalization.cancelTmdbEnrichment()
            store.castBridge.stopCastPlaybackIfMatches { it is ActivePlaybackTarget.IptvVodItem }
            val offlineIsIptvVod = curOffline != null &&
                curOffline.sourceId != "plex" &&
                curOffline.sourceId != "jellyfin" &&
                !curOffline.itemKind.equals("catchup", ignoreCase = true)
            if (curActiveTarget is ActivePlaybackTarget.IptvVodItem || offlineIsIptvVod) {
                store.closeSinglePlayer()
            }
        }
        if (!normalized.jellyfin && prev.jellyfin) {
            store.jellyfin.shutdownForModuleDisabled()
            store.castBridge.stopCastPlaybackIfMatches { it is ActivePlaybackTarget.JellyfinItemTarget }
            val offlineIsJellyfin = curOffline != null && curOffline.sourceId == "jellyfin"
            if (curActiveTarget is ActivePlaybackTarget.JellyfinItemTarget || offlineIsJellyfin) {
                store.closeSinglePlayer()
            }
        }
        if (!normalized.plex && prev.plex) {
            store.cancelPendingPlexDownloadResolveJobsInternal()
            store.plexController.shutdownForModuleDisabled()
            store.castBridge.stopCastPlaybackIfMatches { it is ActivePlaybackTarget.PlexItemTarget }
            val offlineIsPlex = curOffline != null && curOffline.sourceId == "plex"
            if (curActiveTarget is ActivePlaybackTarget.PlexItemTarget || offlineIsPlex) {
                store.closeSinglePlayer()
            }
        }
        if (!normalized.localMedia && prev.localMedia) {
            store.localMediaController.cancelActiveScan()
            if (curActiveTarget is ActivePlaybackTarget.LocalMediaItem) {
                store.closeSinglePlayer()
            }
        }

        if (normalized.iptvLive && !prev.iptvLive) {
            if (store.hostLifecycle.isHostForeground && !store.uiStateHolder.value.isInPictureInPictureMode) {
                store.reminders.startReminderWatcher()
                store.reminders.syncForegroundReminderHandler()
            }
            store.multiView.startDecoderCapProbe()
            store.catalogProjection.launchStartupCatalogCacheLoad()
            store.sync.startDispatcharrWatcherIfNeeded()
            store.jobs.launchTracked(store.parentScope) {
                store.catalogProjection.reloadCatalogFromDb(force = true)
                store.sync.maybeSyncOnLaunch()
            }
        }
        if (normalized.effectiveSports && !prev.effectiveSports) {
            store.jobs.launchTracked(store.parentScope) {
                store.sports.bootstrap()
                store.sports.setSportsForeground(store.hostLifecycle.isHostForeground && !store.uiStateHolder.value.isInPictureInPictureMode)
                store.sports.startLiveSportsTicker()
                store.sports.refreshSportsData(force = true)
            }
        }
        if (normalized.effectiveDvr && !prev.effectiveDvr) {
            store.jobs.launchTracked(store.parentScope) {
                val smbCfg = withContext(store.ioDispatcher) {
                    runCatching { store.smbSecretStore.getSmbDvrConfig() }
                        .getOrDefault(com.dialbird.app.data.config.SmbDvrConfig())
                }
                if (smbCfg.isConfigured && store.uiStateHolder.value.smbDvr.enabled) {
                    store.dvr.syncSharedNasDvrLibrary(silent = true)
                }
                if (store.hostLifecycle.isHostForeground) store.storePlatform.reconcileAlarmsAndRecordings()
            }
        }
        if (normalized.jellyfin && !prev.jellyfin) {
            store.jobs.launchTracked(store.parentScope) {
                val cfg = withContext(store.ioDispatcher) {
                    runCatching { store.jellyfinSecretStore.getJellyfinConfig() }.getOrDefault(com.dialbird.app.data.config.JellyfinConfig())
                }
                if (cfg.isConfigured && store.uiStateHolder.value.enabledModules.jellyfin) {
                    store.jellyfin.syncJellyfinArtworkAuth(cfg)
                    store.uiStateHolder.update { cur ->
                        cur.copy(jellyfin = store.jellyfin.jellyfinConfigToUiState(cfg, cur.jellyfin))
                    }
                    store.loadJellyfinHome(forceRefresh = false)
                }
            }
        }
        if (normalized.plex && !prev.plex) {
            store.jobs.launchTracked(store.parentScope) {
                store.plexController.initializeFromStore()
                store.vodDownloadController.refreshPlexSmartRules(store.uiStateHolder.value.activeProfile.id)
                if (store.hostLifecycle.isHostForeground && store.uiStateHolder.value.enabledModules.plex) {
                    store.plexController.onForeground()
                }
            }
        }
        if (normalized.localMedia && !prev.localMedia) {
            store.jobs.launchTracked(store.parentScope) {
                store.localMediaController.refresh(store.uiStateHolder.value.activeProfile.id)
            }
        }
        store.sync.reschedulePeriodicSyncAsync(forceUpdate = true)
    }

    internal fun applyLiveAvEngineSettingsIfOpen() {
        val st = store.uiStateHolder.value
        val slot0 = store.playbackEngine.slots.value[0]
        if (store.playbackEngine.hasSlot(0) && slot0?.isMultiView != true) {
            val activeCh = st.singlePlayer.activeChannelId.takeIf { it.isNotEmpty() }
                ?: st.guidePreviewChannelId
            store.playbackEngine.applyLiveSettings(
                slotId = 0,
                config = store.currentEngineConfig(activeCh),
                aspectMode = st.singlePlayer.aspectMode,
            )
        }
        val mvChannels = st.multiView.tileChannels
        val mvTileCount = mvChannels.size.coerceIn(1, 4)
        for ((slotId, slotState) in store.playbackEngine.slots.value) {
            if (!slotState.isMultiView) continue
            val chId = slotState.channelId.takeIf { it.isNotEmpty() } ?: mvChannels.getOrNull(slotId)?.channelId
            store.playbackEngine.applyLiveSettings(
                slotId = slotId,
                config = store.currentEngineConfig(chId).copy(multiViewTileCount = mvTileCount),
                aspectMode = VideoAspectMode.FIT,
            )
        }
    }

    fun setDoviProfile7Mode(mode: DoviProfile7Mode) {
        store.prefs.edit { putString("dovi_profile7_mode", mode.name) }
        store.uiStateHolder.update { it.copy(doviProfile7Mode = mode) }
        applyLiveAvEngineSettingsIfOpen()
    }

    fun setPgsHdrBrightnessPercent(percent: Int) {
        val clamped = percent.coerceIn(
            PlayerEngineConfig.MIN_PGS_HDR_BRIGHTNESS_PERCENT,
            PlayerEngineConfig.MAX_PGS_HDR_BRIGHTNESS_PERCENT,
        )
        store.prefs.edit { putInt("pgs_hdr_brightness_percent", clamped) }
        store.uiStateHolder.update { it.copy(pgsHdrBrightnessPercent = clamped) }
        applyLiveAvEngineSettingsIfOpen()
    }

    fun setUseLibassForAss(enabled: Boolean) {
        store.prefs.edit { putBoolean("use_libass_for_ass", enabled) }
        store.uiStateHolder.update { it.copy(useLibassForAss = enabled) }
        applyLiveAvEngineSettingsIfOpen()
    }

    fun setForceTrueHdPassthrough(enabled: Boolean) {
        store.prefs.edit { putBoolean("force_truehd_passthrough", enabled) }
        store.uiStateHolder.update { it.copy(forceTrueHdPassthrough = enabled) }
        applyLiveAvEngineSettingsIfOpen()
    }

    fun setPlexAudioPassthroughCodecs(codecs: Set<PlexAudioPassthroughCodec>) {
        val encoded = codecs.map { it.name }.toSet()
        store.prefs.edit { putStringSet("plex_audio_passthrough_codecs", encoded) }
        store.uiStateHolder.update { it.copy(plexAudioPassthroughCodecs = codecs.toSet()) }
        applyLiveAvEngineSettingsIfOpen()
    }

    fun setPlexSubtitlePolicy(policy: PlexSubtitlePolicy) {
        store.prefs.edit { putString("plex_subtitle_policy", policy.name) }
        store.uiStateHolder.update { it.copy(plexSubtitlePolicy = policy) }
        applyLiveAvEngineSettingsIfOpen()
    }

    fun setPreviewInGuide(enabled: Boolean) {
        store.prefs.edit { putBoolean("preview_in_guide", enabled) }
        store.uiStateHolder.update { it.copy(previewInGuide = enabled) }
        if (!enabled) store.stopGuidePreview()
    }

    fun setAutoPreviewInGuide(enabled: Boolean) {
        store.prefs.edit { putBoolean("auto_preview_in_guide", enabled) }
        store.uiStateHolder.update { it.copy(autoPreviewInGuide = enabled) }
    }

    fun setShowCornerClock(enabled: Boolean) {
        store.prefs.edit { putBoolean("show_corner_clock", enabled) }
        store.uiStateHolder.update { it.copy(showCornerClock = enabled) }
    }

    fun setInvertChannelUpDown(enabled: Boolean) {
        store.prefs.edit { putBoolean("invert_ch_up_down", enabled) }
        store.uiStateHolder.update { it.copy(invertChannelUpDown = enabled) }
    }

    fun setThemeMode(mode: AppThemeMode) {
        if (!requireUnlocked()) return
        store.prefs.edit { putString("theme_mode", mode.prefValue) }
        store.uiStateHolder.update { it.copy(themeMode = mode) }
    }

    fun setThemeLightStartMin(minuteOfDay: Int) {
        if (!requireUnlocked()) return
        val cur = store.uiStateHolder.value
        val next = resolveNonEqualThemeScheduleMinute(
            currentMin = cur.themeLightStartMin,
            requestedMin = minuteOfDay,
            otherMin = cur.themeDarkStartMin,
        )
        store.prefs.edit { putInt("theme_light_start_min", next) }
        store.uiStateHolder.update { it.copy(themeLightStartMin = next) }
    }

    fun setThemeDarkStartMin(minuteOfDay: Int) {
        if (!requireUnlocked()) return
        val cur = store.uiStateHolder.value
        val next = resolveNonEqualThemeScheduleMinute(
            currentMin = cur.themeDarkStartMin,
            requestedMin = minuteOfDay,
            otherMin = cur.themeLightStartMin,
        )
        store.prefs.edit { putInt("theme_dark_start_min", next) }
        store.uiStateHolder.update { it.copy(themeDarkStartMin = next) }
    }

    fun setAppLanguage(tag: String) {
        val normalized = store.localeHost.normalizeLanguageTag(tag)
        store.localeHost.writeStoredLanguageTag(normalized)
        store.uiStateHolder.update { cur -> cur.copy(appLanguageTag = normalized) }
        if (!store.uiStateHolder.value.isSyncing) {
            val cur = store.uiStateHolder.value
            store.sync.publishSyncStatusText(store.sync.computeIdleSyncStatusText(cur.sources, cur.visibleChannels.size))
        }
        store.lan.setDefaultLanguage(normalized.ifEmpty { store.localeHost.activeLocaleTag() })
        store.localeHost.applyApplicationLocale(normalized)
        store.catalogProjection.scheduleTvHomeChannelSync()
    }

    fun setLiveTimeshiftSeconds(sec: Int) {
        if (!requireUnlocked()) return
        val clamped = LiveTimeshiftPolicy.clamp(sec)
        store.prefs.edit { putInt("live_timeshift_sec", clamped) }
        store.storePlatform.clearLiveTimeshiftCache()
        store.uiStateHolder.update { it.copy(liveTimeshiftSec = clamped) }
    }

    fun setRemoteKeyBindings(bindings: RemoteKeyBindings) {
        if (!requireUnlocked()) return
        val encoded = store.prefJson.encodeToString(bindings)
        store.prefs.edit { putString("remote_key_bindings_json", encoded) }
        store.uiStateHolder.update { it.copy(remoteKeyBindings = bindings) }
    }

    fun setBgAudioEnabled(enabled: Boolean) {
        if (!requireUnlocked()) return
        store.prefs.edit { putBoolean("bg_audio_enabled", enabled) }
        store.uiStateHolder.update { it.copy(bgAudioEnabled = enabled) }
        if (!enabled && store.playbackServiceHook.isRunning) {
            store.hostLifecycle.backgroundLiveAudioActive = false
            store.playbackServiceHook.stop()
        }
    }

    fun setParentalIdleRelockMinutes(minutes: Int) {
        if (!requireUnlocked()) return
        val clean = ParentalIdleRelockPolicy.clamp(minutes)
        store.prefs.edit { putInt(ParentalIdleRelockPolicy.PREF_KEY, clean) }
        store.uiStateHolder.update { it.copy(parentalIdleRelockMinutes = clean) }
    }

    fun setBiometricParentalEnabled(enabled: Boolean) {
        if (!requireUnlocked()) return
        if (!enabled) {
            store.prefs.edit { putBoolean("biometric_parental_enabled", false) }
            store.uiStateHolder.update { it.copy(biometricParentalEnabled = false) }
            store.jobs.launchTracked(store.parentScope, store.ioDispatcher) { store.storePlatform.deleteBiometricKey() }
            return
        }
        store.jobs.launchTracked(store.parentScope) {
            val enrolled = withContext(store.ioDispatcher) { store.storePlatform.enrollBiometricKey() }
            if (store.uiStateHolder.value.isMutationRestricted) return@launchTracked
            if (enrolled) {
                store.prefs.edit { putBoolean("biometric_parental_enabled", true) }
                store.uiStateHolder.update { it.copy(biometricParentalEnabled = true) }
            } else {
                store.prefs.edit { putBoolean("biometric_parental_enabled", false) }
                store.uiStateHolder.update { it.copy(biometricParentalEnabled = false) }
                store.showToast(store.str(VmStringKey.PARENTAL_BIOMETRIC_UNAVAILABLE))
            }
        }
    }

    fun handleBiometricKeyInvalidated() {
        store.prefs.edit { putBoolean("biometric_parental_enabled", false) }
        store.uiStateHolder.update { it.copy(biometricParentalEnabled = false) }
        store.jobs.launchTracked(store.parentScope, store.ioDispatcher) { store.storePlatform.deleteBiometricKey() }
    }

    fun setStrictHttpsCredentials(enabled: Boolean) {
        if (!requireUnlocked()) return
        store.prefs.edit { putBoolean(StreamUrlResolver.PREF_STRICT_HTTPS_CREDENTIALS, enabled) }
        store.storePlatform.syncStrictHttpsPref(enabled)
        store.uiStateHolder.update { it.copy(strictHttpsCredentials = enabled) }
    }

    internal fun reprojectForDisplaySettings() {
        store.jobs.launchKeyed(store.parentScope, JOB_DISPLAY_SETTINGS_REPROJECT) {
            val st = store.uiStateHolder.value
            val raw = store.catalogProjection.catalogIndex.channels.ifEmpty { st.allEnabledChannels }
            store.catalogProjection.projectCatalogOffMain(
                sources = st.sources,
                rawAllEnabled = raw,
                rebuildEpgAndSports = true,
            )
        }
    }

    fun setAllowedCountries(codes: Set<String>) {
        if (!requireUnlocked()) return
        val normalized = CountryChannelFilter.normalizeAllowedSet(codes)
        store.prefs.edit { putStringSet("allowed_countries", HashSet(normalized)) }
        store.uiStateHolder.update { it.copy(allowedCountries = normalized) }
        reprojectForDisplaySettings()
    }

    fun toggleAllowedCountry(code: String) {
        if (!requireUnlocked()) return
        val norm = code.trim().uppercase()
        if (norm.isEmpty()) return
        val cur = store.uiStateHolder.value.allowedCountries
        val next = if (norm in cur) cur - norm else cur + norm
        setAllowedCountries(next)
    }

    fun setCountryFilterIncludeUntagged(include: Boolean) {
        if (!requireUnlocked()) return
        store.prefs.edit { putBoolean("country_filter_include_untagged", include) }
        store.uiStateHolder.update { it.copy(countryFilterIncludeUntagged = include) }
        reprojectForDisplaySettings()
    }

    fun setCountryFilterMode(mode: CountryFilterMode) {
        if (!requireUnlocked()) return
        store.prefs.edit { putString("country_filter_mode", mode.name) }
        store.uiStateHolder.update { it.copy(countryFilterMode = mode) }
        reprojectForDisplaySettings()
    }

    fun setTitleOptimizerEnabled(enabled: Boolean) {
        if (!requireUnlocked()) return
        store.prefs.edit { putBoolean("title_optimizer_enabled", enabled) }
        store.uiStateHolder.update { it.copy(titleOptimizerEnabled = enabled) }
        reprojectForDisplaySettings()
    }

    fun setTitleOptimizerStripCountryPrefixes(strip: Boolean) {
        if (!requireUnlocked()) return
        store.prefs.edit { putBoolean("title_optimizer_strip_country", strip) }
        store.uiStateHolder.update { it.copy(titleOptimizerStripCountryPrefixes = strip) }
        reprojectForDisplaySettings()
    }

    fun setTitleOptimizerWords(words: List<String>) {
        if (!requireUnlocked()) return
        val normalized = TitleOptimizer.normalizeWords(words)
        store.prefs.edit { putString("title_optimizer_words_json", store.prefJson.encodeToString(normalized)) }
        store.uiStateHolder.update { it.copy(titleOptimizerWords = normalized) }
        reprojectForDisplaySettings()
    }

    fun resetTitleOptimizerWords() {
        if (!requireUnlocked()) return
        store.prefs.edit { remove("title_optimizer_words_json") }
        store.uiStateHolder.update { it.copy(titleOptimizerWords = TitleOptimizer.DEFAULT_WORDS) }
        reprojectForDisplaySettings()
    }

    internal fun resolveEffectiveAudioGainPercent(channelId: String? = null, state: MainUiState = store.uiStateHolder.value): Int {
        val raw = channelId?.let { state.channelPrefs[it]?.audioGainPercent }
        val chGain = when {
            raw == null -> null
            raw == EXPLICIT_MIN_AUDIO_GAIN_SENTINEL -> PlaybackConstants.MIN_AUDIO_GAIN_PERCENT
            raw == PlaybackConstants.MIN_AUDIO_GAIN_PERCENT -> null
            else -> raw
        }
        return PlaybackConstants.clampAudioGainPercent(chGain ?: state.audioGainPercent)
    }

    internal fun resolveChannelPreferredEngine(
        channelId: String? = null,
        state: MainUiState = store.uiStateHolder.value,
    ): PlaybackEnginePreference {
        val chPref = channelId?.let { state.channelPrefs[it]?.preferredEngine }
            ?.takeIf { !it.equals(PlaybackEnginePreference.AUTO.name, ignoreCase = true) }
            ?.let { PlaybackEnginePreference.fromString(it) }
        return chPref ?: state.playbackEnginePreference
    }

    fun setAudioGainPercent(percent: Int, channelId: String? = null) {
        if (!requireUnlocked()) return
        if (channelId != null) {
            if (!store.parentalSession.allowsChannelIdWithPrefs(channelId)) return
            val st = store.uiStateHolder.value
            val isResetToGlobal = percent <= 0
            val clamped = PlaybackConstants.clampAudioGainPercent(percent)
            val storedValue = when {
                isResetToGlobal -> PlaybackConstants.MIN_AUDIO_GAIN_PERCENT
                clamped == PlaybackConstants.MIN_AUDIO_GAIN_PERCENT &&
                    st.audioGainPercent > PlaybackConstants.MIN_AUDIO_GAIN_PERCENT -> EXPLICIT_MIN_AUDIO_GAIN_SENTINEL
                else -> clamped
            }
            store.catalogProjection.updateChannelPrefAsync(channelId) { it.copy(audioGainPercent = storedValue) }
            val activeSlot0 = (st.singlePlayer.isSinglePlayerOpen && st.singlePlayer.activeChannelId == channelId) ||
                (!st.singlePlayer.isSinglePlayerOpen && st.guidePreviewChannelId == channelId)
            if (activeSlot0) {
                val effective = if (isResetToGlobal) st.audioGainPercent else clamped
                store.uiStateHolder.update { cur ->
                    cur.copy(singlePlayer = cur.singlePlayer.copy(audioGainPercent = effective))
                }
                if (store.playbackEngine.hasSlot(0)) {
                    store.slot0HandleInternal().setAudioGainPercent(effective)
                }
            }
            return
        }

        val clamped = PlaybackConstants.clampAudioGainPercent(percent)
        store.prefs.edit { putInt("audio_gain_percent", clamped) }
        val activeChannelId = store.uiStateHolder.value.singlePlayer.activeChannelId
        store.uiStateHolder.update { cur ->
            val updated = cur.copy(audioGainPercent = clamped)
            val effective = resolveEffectiveAudioGainPercent(activeChannelId, updated)
            updated.copy(
                singlePlayer = updated.singlePlayer.copy(audioGainPercent = effective),
            )
        }
        if (store.playbackEngine.hasSlot(0)) {
            val effective = resolveEffectiveAudioGainPercent(activeChannelId, store.uiStateHolder.value)
            store.slot0HandleInternal().setAudioGainPercent(effective)
        }
    }

    fun setPlaybackEnginePreference(pref: PlaybackEnginePreference, channelId: String? = null): Boolean {
        if (!requireUnlocked()) return false
        val before = resolveChannelPreferredEngine(channelId)
        if (channelId != null) {
            if (!store.parentalSession.allowsChannelIdWithPrefs(channelId)) return false
            // Retry can run in this same input event, before the Room observer emits.
            store.uiStateHolder.update { state ->
                val current = state.channelPrefs[channelId] ?: com.dialbird.app.data.db.ChannelPrefEntity(channelId)
                state.copy(channelPrefs = state.channelPrefs + (channelId to current.copy(preferredEngine = pref.name)))
            }
            store.catalogProjection.updateChannelPrefAsync(channelId) { it.copy(preferredEngine = pref.name) }
            return before != resolveChannelPreferredEngine(channelId)
        }
        store.prefs.edit { putString("playback_engine_preference", pref.name) }
        store.uiStateHolder.update { it.copy(playbackEnginePreference = pref) }
        return before != pref
    }

    fun resetRemoteKeyBindings() = setRemoteKeyBindings(RemoteKeyBindings())
    fun setShowStatsForNerds(show: Boolean) { store.uiStateHolder.update { it.copy(showStatsForNerds = show) } }
    fun toggleStatsForNerds() { store.uiStateHolder.update { it.copy(showStatsForNerds = !it.showStatsForNerds) } }
    fun openSourcesInSettings() = store.navigation.openSourcesInSettings()
    fun consumePendingOpenSources() = store.navigation.consumePendingOpenSources()
    suspend fun setTmdbReadTokenOnIo(token: String) =
        withContext(store.ioDispatcher) { store.uxPersonalization.setTmdbReadToken(token) }
    suspend fun clearUserSyncConfigOnIo() =
        withContext(store.ioDispatcher) { store.userSync.clearUserSyncConfig() }
    fun switchProfileAsync(profileId: String, pinInput: String? = null, targetPinInput: String? = null) {
        store.jobs.launchTracked(store.parentScope) { store.switchProfile(profileId, pinInput, targetPinInput) }
    }

    fun getUdpxyBaseUrl(): String = store.prefs.getString(SyncRepository.PREF_UDPXY_BASE_URL).orEmpty()

    fun setUdpxyBaseUrl(rawUrl: String): Boolean {
        if (store.uiStateHolder.value.isMutationRestricted || store.uiStateHolder.value.isProfileSelectionRequired) return false
        val clean = rawUrl.trim().trimEnd('/')
        if (clean == getUdpxyBaseUrl()) return true
        if (clean.isEmpty()) {
            store.prefs.edit(commit = false) { remove(SyncRepository.PREF_UDPXY_BASE_URL) }
            store.sync.resyncPlaylistsForRelayChange()
            return true
        }
        if (!StreamUrlResolver.isSafeHttpUrl(clean) || '?' in clean || '#' in clean) return false
        val parsed = clean.toParsedHttpUrlOrNull() ?: return false
        if ((parsed.scheme.lowercase() != "http" && parsed.scheme.lowercase() != "https") ||
            !UrlSecurityPolicy.isPrivateLanHostString(parsed.host) ||
            '@' in clean.substringAfter("://").substringBefore('/')
        ) return false
        store.prefs.edit(commit = false) { putString(SyncRepository.PREF_UDPXY_BASE_URL, clean) }
        store.sync.resyncPlaylistsForRelayChange()
        return true
    }

    fun isDummyEpgFallbackEnabled(): Boolean =
        store.prefs.getBoolean(EpgGuideCoordinator.PREF_DUMMY_EPG_FALLBACK, false)

    fun setDummyEpgFallbackEnabled(enabled: Boolean) {
        if (store.uiStateHolder.value.isMutationRestricted || store.uiStateHolder.value.isProfileSelectionRequired) return
        store.prefs.edit(commit = false) { putBoolean(EpgGuideCoordinator.PREF_DUMMY_EPG_FALLBACK, enabled) }
    }

    /** Sizes every app-managed directory on [DialbirdStore.ioDispatcher]. Returns null while settings are locked. */
    suspend fun measureStorageBreakdown(): StorageMaintenancePolicy.StorageBreakdown? {
        if (store.uiStateHolder.value.isMutationRestricted || store.uiStateHolder.value.isProfileSelectionRequired) return null
        return withContext(store.ioDispatcher) {
            val (dbBytes, freeBytes) = DialbirdDatabase.measureSqlitePageStats(store.db)
            val dirs = store.storePlatform.measureStorageDirSizes()
            StorageMaintenancePolicy.StorageBreakdown(
                databaseBytes = dbBytes,
                walBytes = dirs.walBytes,
                freelistBytes = freeBytes,
                artworkCacheBytes = dirs.artworkCacheBytes,
                playbackCacheBytes = dirs.playbackCacheBytes,
                offlineDownloadsBytes = dirs.offlineDownloadsBytes,
                recordingsBytes = dirs.recordingsBytes,
                usableDiskBytes = store.storePlatform.usableDiskBytes(),
                availableRamBytes = DialbirdDatabase.availableRamBytes(),
            )
        }
    }

    /**
     * Clears only data the app recreates: artwork, the startup snapshot and temporary playback files. Playback files
     * stay while any player has media open, paused included. Returns null while settings are locked.
     */
    suspend fun quickCleanCaches(): StorageMaintenancePolicy.QuickCleanResult? {
        if (store.uiStateHolder.value.isMutationRestricted || store.uiStateHolder.value.isProfileSelectionRequired) return null
        store.sync.clearStartupCacheSilently()
        return withContext(store.ioDispatcher) {
            store.storePlatform.clearArtworkCache()
            val mediaOpen = store.hostLifecycle.savedRecordingOpen || store.playbackEngine.slots.value.values.any {
                it.status == SlotPlaybackStatus.BUFFERING || it.status == SlotPlaybackStatus.READY
            }
            if (mediaOpen) {
                StorageMaintenancePolicy.QuickCleanResult.PLAYBACK_FILES_KEPT
            } else {
                store.storePlatform.clearPlaybackCache()
                StorageMaintenancePolicy.QuickCleanResult.CLEARED
            }
        }
    }

    suspend fun runSafeVacuum(force: Boolean = false): StorageMaintenancePolicy.VacuumEligibility? {
        if (store.uiStateHolder.value.isMutationRestricted || store.uiStateHolder.value.isProfileSelectionRequired) return null
        return withContext(store.ioDispatcher) {
            if (store.uiStateHolder.value.isMutationRestricted || store.uiStateHolder.value.isProfileSelectionRequired) return@withContext null
            if (SyncRepository.hasRunningRecordingsHook()) return@withContext null
            if (!SyncRepository.globalSyncMutex.tryLock()) return@withContext null
            try {
                DialbirdDatabase.runSafeVacuum(
                    db = store.db,
                    usableDiskBytes = store.storePlatform.usableDiskBytes(),
                    force = force,
                    availableRamBytes = DialbirdDatabase.availableRamBytes(),
                )
            } finally {
                SyncRepository.globalSyncMutex.unlock()
            }
        }
    }

    fun setOfflineMaxStorageGb(gb: Int) {
        if (store.uiStateHolder.value.isMutationRestricted || store.uiStateHolder.value.isProfileSelectionRequired) {
            store.showToast(store.str(VmStringKey.PARENTAL_ACCESS_REQUIRED))
            return
        }
        val clamped = gb.coerceIn(0, 1024)
        store.prefs.edit(commit = false) {
            putInt(DialbirdStore.PREF_OFFLINE_MAX_STORAGE_GB, clamped)
            remove(DialbirdStore.PREF_OFFLINE_MAX_STORAGE_BYTES)
        }
        store.uiStateHolder.update { it.copy(offlineMaxStorageGb = clamped) }
    }

    fun setPictureAdjustments(adjustments: PictureAdjustments) {
        val norm = adjustments.normalized()
        store.uiStateHolder.update { it.copy(pictureAdjustments = norm) }
        val effective = if (store.uiStateHolder.value.pictureCompareOriginal) PictureAdjustments.DEFAULT else norm
        store.playbackEngine.updatePictureAdjustments(0, effective)
    }

    fun setPictureCompareOriginal(compare: Boolean) {
        store.uiStateHolder.update { it.copy(pictureCompareOriginal = compare) }
        val effective = if (compare) PictureAdjustments.DEFAULT else store.uiStateHolder.value.pictureAdjustments.normalized()
        store.playbackEngine.updatePictureAdjustments(0, effective)
    }

    fun resetPictureAdjustments() {
        val def = PictureAdjustments.DEFAULT
        store.uiStateHolder.update { it.copy(pictureAdjustments = def, pictureCompareOriginal = false) }
        store.playbackEngine.updatePictureAdjustments(0, def)
    }

    companion object {
        /**
         * Sentinel persisted in `ChannelPrefEntity.audioGainPercent` (preserving Room v12 schema
         * where `100` means "inherit global") when a channel explicitly overrides a global boost
         * `> 100%` back down to `100%` (`P2-07`). Preserved by `BackupChannelPrefEntry` & `UserSync`.
         */
        const val EXPLICIT_MIN_AUDIO_GAIN_SENTINEL = -100

        internal const val JOB_GUIDE_HEALTH = "guide_health"
        internal const val JOB_REPLAY_GUIDE_LOAD = "replay_guide_load"
        internal const val JOB_RECLASSIFY = "reclassify"
        internal const val JOB_TV_HOME_SYNC = "tv_home_sync"
        internal const val JOB_TV_HOME_WATCH_NEXT = "tv_home_watch_next"
        internal const val JOB_ZAP_DEBOUNCE = "zap_debounce"
        internal const val JOB_ERROR_RECOVERY = "error_recovery"
        internal const val JOB_TUNE_DEADLINE = "tune_deadline"
        internal const val JOB_STALL_WATCHDOG = "stall_watchdog"
        internal const val JOB_DISPLAY_SETTINGS_REPROJECT = "display_settings_reproject"

        internal fun resolveNonEqualThemeScheduleMinute(
            currentMin: Int,
            requestedMin: Int,
            otherMin: Int,
        ): Int {
            val clamped = ((requestedMin % 1440) + 1440) % 1440
            val other = ((otherMin % 1440) + 1440) % 1440
            if (clamped != other) return clamped
            val cur = ((currentMin % 1440) + 1440) % 1440
            return if (cur != other) cur else (other + 30) % 1440
        }
    }
}
