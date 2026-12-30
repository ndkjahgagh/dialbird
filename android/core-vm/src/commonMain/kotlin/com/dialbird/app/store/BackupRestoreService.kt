package com.dialbird.app.store

import com.dialbird.app.DialbirdStore
import com.dialbird.app.GuideSearchTime
import com.dialbird.app.JellyfinUiState
import com.dialbird.app.PlexUiState
import com.dialbird.app.SavedGuideSearch
import com.dialbird.app.SavedGuideSearches
import com.dialbird.app.player.AbrPolicy
import com.dialbird.app.player.AfrMode
import com.dialbird.app.player.AfrScope
import com.dialbird.app.ui.theme.AppThemeMode
import com.dialbird.app.data.config.BackgroundSyncPolicy
import com.dialbird.app.data.config.BackgroundSyncScope
import com.dialbird.app.data.config.BackupParentalContentLimits
import com.dialbird.app.data.config.BackupPlaybackSettings
import com.dialbird.app.data.config.BackupSavedGuideSearch
import com.dialbird.app.data.config.BackupValidationError
import com.dialbird.app.data.config.BackupValidationException
import com.dialbird.app.data.config.CaptionStylePrefs
import com.dialbird.app.data.config.RemoteKeyBindings
import com.dialbird.app.player.BroadcastLoudnessMode
import com.dialbird.app.data.db.ClassificationMode
import com.dialbird.app.data.config.CommercialSkipMode
import com.dialbird.app.data.config.CommercialSkipPolicy
import com.dialbird.app.data.config.BackupSourceEntry
import com.dialbird.app.data.config.ConfigBackupCodec
import com.dialbird.app.data.config.FavoriteChannelFolder
import com.dialbird.app.data.config.VodCollection
import com.dialbird.app.data.config.BackupNetworkRelaySettings
import com.dialbird.app.data.mapping.CountryChannelFilter
import com.dialbird.app.data.mapping.CountryFilterMode
import com.dialbird.app.data.config.DialbirdBackupPayload
import com.dialbird.app.data.config.DoviProfile7Mode
import com.dialbird.app.data.config.DvrPaddingPolicy
import com.dialbird.app.data.config.EnabledAppModules
import com.dialbird.app.data.config.EncryptedBackupPassphraseRequiredException
import com.dialbird.app.data.config.FollowedProgrammeRule
import com.dialbird.app.data.config.InvalidBackupPassphraseException
import com.dialbird.app.data.config.JellyfinConfig
import com.dialbird.app.data.config.JellyfinQualityPreset
import com.dialbird.app.JellyfinSkipSegmentMode
import com.dialbird.app.player.LiveBufferProfile
import com.dialbird.app.data.config.LiveTimeshiftPolicy
import com.dialbird.app.LocalizedBackupRestoreException
import com.dialbird.app.data.config.ModuleGatingPolicy
import com.dialbird.app.data.config.PreferencesEditor
import com.dialbird.app.data.config.PreferencesStore
import com.dialbird.app.data.config.ModuleUpgradeSignals
import com.dialbird.app.data.config.PlexAudioPassthroughCodec
import com.dialbird.app.data.config.PlexConfig
import com.dialbird.app.data.config.PlexSubtitlePolicy
import com.dialbird.app.data.config.SmbDvrConfig
import com.dialbird.app.data.config.SourceExpiryPolicy
import com.dialbird.app.data.config.SyncHouseholdLimitExceededException
import com.dialbird.app.data.ingest.SourceGroupFilter
import com.dialbird.app.data.config.StartupCacheStats
import com.dialbird.app.data.config.StartupCatalogCache
import com.dialbird.app.vm.core.SyncPreferenceKeys
import com.dialbird.app.data.config.SyncedUxSettings
import com.dialbird.app.data.config.TmdbConfig
import com.dialbird.app.data.config.UserAgentPresets
import com.dialbird.app.data.config.UserSyncBackend
import com.dialbird.app.data.config.UserSyncConfig
import com.dialbird.app.data.config.UserSyncRepository
import com.dialbird.app.vm.ProfileController
import com.dialbird.app.data.config.UxPreferencesStore
import com.dialbird.app.player.VodTrackMatcher
import com.dialbird.app.data.config.VodWatchlistItem
import com.dialbird.app.data.db.AutoDvrRuleEntity
import com.dialbird.app.recording.AutoDvrRuleTypes
import com.dialbird.app.data.db.ExtraEpgSourceEntity
import com.dialbird.app.data.db.GroupPrefEntity
import com.dialbird.app.data.db.MultiViewPresetEntity
import com.dialbird.app.data.db.MyTeamEntity
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.db.SourceType
import com.dialbird.app.data.db.UserProfileEntity
import com.dialbird.app.data.db.runInWriteTransaction
import com.dialbird.app.data.ingest.DispatcharrUrls
import com.dialbird.app.data.ingest.HdHomeRunClient
import com.dialbird.app.jellyfin.JellyfinClient
import com.dialbird.app.data.mapping.ChannelGrouping
import com.dialbird.app.data.mapping.SourceFilterDsl
import com.dialbird.app.data.mapping.TitleOptimizer
import com.dialbird.app.ActivePlaybackTarget
import com.dialbird.app.player.AudioOutputMode
import com.dialbird.app.data.ingest.DispatcharrConnectionBudget
import com.dialbird.app.data.config.LocalPlaylistReference
import com.dialbird.app.recording.ProviderQuota
import com.dialbird.app.player.VideoDecoderMode
import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.recording.SmbRecordingStorage
import com.dialbird.app.sports.EspnClient
import com.dialbird.app.data.ingest.StalkerPortal
import com.dialbird.app.data.ingest.SyncRepository
import com.dialbird.app.player.PlaybackConstants
import com.dialbird.app.player.PlaybackEnginePreference
import com.dialbird.app.player.PlayerEngineConfig
import com.dialbird.app.vm.ParentalIdleRelockPolicy
import com.dialbird.app.vm.SportsSelectionSanitizer
import com.dialbird.app.vm.core.VmPluralKey
import com.dialbird.app.vm.core.VmStringKey
import com.dialbird.app.vm.plex.RetiredPlexPlayback
import com.dialbird.app.vm.plex.isSamePlexIdentity
import com.dialbird.app.data.config.runSuspendCatching
import com.dialbird.app.IptvVodUiState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

// Preserve externally authored metadata. Restoring this record never activates a relay.
@kotlinx.serialization.Serializable
private data class BackupExtensions(
    val favoriteFolders: Map<String, List<FavoriteChannelFolder>> = emptyMap(),
    val vodCollections: Map<String, List<VodCollection>> = emptyMap(),
    val networkRelay: BackupNetworkRelaySettings? = null,
) {
    override fun toString(): String = "BackupExtensions([redacted])"

    companion object {
        private val json = Json { ignoreUnknownKeys = true; isLenient = true }

        fun read(raw: String?): BackupExtensions =
            if (raw.isNullOrBlank()) BackupExtensions()
            else runCatching { json.decodeFromString<BackupExtensions>(raw) }.getOrDefault(BackupExtensions())
    }
}

/**
 * Backup export, validation, atomic restore commit, and post-commit reconciliation service.
 *
 * Incorporates:
 * - `P1-11`: Releases `configMutex` and `SyncRepository.globalSyncMutex` strictly BEFORE running
 *   the `mainImmediate` UI/player/module/locale reconciliation teardown; NEVER enables
 *   `biometricParentalEnabled = true` from a restored backup without device-local enrollment.
 * - `P1-20`: Exports and restores all 11 previously missing settings (`audioGainPercent`,
 *   `playbackEnginePreference`, `doviProfile7Mode`, `pgsHdrBrightnessPercent`, `useLibassForAss`,
 *   `forceTrueHdPassthrough`, `plexAudioPassthroughCodecs`, `plexSubtitlePolicy`, `introDbEnabled`,
 *   `parentalIdleRelockMinutes`, `tvGuideGridMode`), restores UX settings from `BackupPlaybackSettings`
 *   when `payload.uxSettings == null`, and reports the actual restored favorite count across
 *   `profileFavorites` / `favoriteChannelIds`.
 */
internal class BackupRestoreService(
    private val store: DialbirdStore,
) {
    // Collect the existing preference codecs' editor blocks and make one synchronous write.
    internal class RestorePreferences(private val delegate: PreferencesStore) : PreferencesStore by delegate {
        private val changes = mutableListOf<PreferencesEditor.() -> Unit>()

        override fun edit(commit: Boolean, block: PreferencesEditor.() -> Unit): Boolean {
            changes.add(block)
            return true
        }

        fun persist(): Boolean = delegate.edit(commit = true) {
            for (change in changes) change()
        }
    }

    private data class ValidatedRestorePersonalization(
        val mergedWatchlist: List<VodWatchlistItem>?,
        val mergedFollowed: List<FollowedProgrammeRule>?,
    )

    /**
     * S01 & S02 preflight guard executed strictly BEFORE mutating secrets or committing Room rows:
     * 1. Verifies both local personalization stores are healthy (failing closed with
     *    `CorruptPersonalizationStoreException` so damaged stores are never overwritten).
     * 2. Computes the effective merged watchlist and followed-programme lists and verifies
     *    their active counts stay within household caps (`<= 5,000` watchlist, `<= 500` follows),
     *    failing closed with [SyncHouseholdLimitExceededException] on overflow.
     */
    private fun preflightValidateRestorePersonalization(
        payload: DialbirdBackupPayload,
        restoreNowMs: Long,
    ): ValidatedRestorePersonalization {
        UserSyncRepository.validatePersonalizationStoreHealth(store.prefs)

        val mergedWatchlist = if (payload.vodWatchlist.isNotEmpty()) {
            val existingWatchlist = UxPreferencesStore.readVodWatchlist(store.prefs, profileId = null, includeDeleted = true)
            val merged = LinkedHashMap<Pair<String, String>, VodWatchlistItem>()
            for (item in existingWatchlist) {
                merged[item.profileId.ifBlank { UserProfileEntity.DEFAULT_ID } to item.itemKey] = item
            }
            for (item in payload.vodWatchlist) {
                if (!item.deleted && item.itemKey.isNotBlank()) {
                    val pid = item.profileId.ifBlank { UserProfileEntity.DEFAULT_ID }
                    merged[pid to item.itemKey] = item.copy(
                        profileId = pid,
                        updatedAtEpochMs = maxOf(item.updatedAtEpochMs, restoreNowMs),
                    )
                }
            }
            val list = merged.values.toList()
            val activeCount = list.count { !it.deleted }
            if (activeCount > UxPreferencesStore.MAX_VOD_WATCHLIST_ITEMS) {
                throw SyncHouseholdLimitExceededException(
                    collectionName = "vodWatchlist",
                    activeCount = activeCount,
                    maxAllowed = UxPreferencesStore.MAX_VOD_WATCHLIST_ITEMS,
                    message = "Household VodWatchlist limit exceeded ($activeCount / ${UxPreferencesStore.MAX_VOD_WATCHLIST_ITEMS}). Remove at least ${activeCount - UxPreferencesStore.MAX_VOD_WATCHLIST_ITEMS} items before restoring.",
                )
            }
            list
        } else {
            null
        }

        val mergedFollowed = if (payload.followedProgrammes.isNotEmpty()) {
            val existingFollowed = UxPreferencesStore.readFollowedProgrammes(store.prefs, profileId = null, includeDeleted = true)
            val merged = LinkedHashMap<Pair<String, String>, FollowedProgrammeRule>()
            for (rule in existingFollowed) {
                merged[rule.profileId.ifBlank { UserProfileEntity.DEFAULT_ID } to rule.id] = rule
            }
            for (rule in payload.followedProgrammes) {
                if (!rule.deleted && rule.id.isNotBlank() && rule.titleQuery.isNotBlank()) {
                    val pid = rule.profileId.ifBlank { UserProfileEntity.DEFAULT_ID }
                    merged[pid to rule.id] = rule.copy(
                        profileId = pid,
                        updatedAtEpochMs = maxOf(rule.updatedAtEpochMs, restoreNowMs),
                    )
                }
            }
            val list = merged.values.toList()
            val activeCount = list.count { !it.deleted }
            if (activeCount > UxPreferencesStore.MAX_FOLLOWED_PROGRAMMES) {
                throw SyncHouseholdLimitExceededException(
                    collectionName = "followedProgrammes",
                    activeCount = activeCount,
                    maxAllowed = UxPreferencesStore.MAX_FOLLOWED_PROGRAMMES,
                    message = "Household FollowedProgrammes limit exceeded ($activeCount / ${UxPreferencesStore.MAX_FOLLOWED_PROGRAMMES}). Remove at least ${activeCount - UxPreferencesStore.MAX_FOLLOWED_PROGRAMMES} rules before restoring.",
                )
            }
            list
        } else {
            null
        }

        return ValidatedRestorePersonalization(
            mergedWatchlist = mergedWatchlist,
            mergedFollowed = mergedFollowed,
        )
    }

    suspend fun exportBackupJson(includeCredentials: Boolean, passphrase: String? = null): String =
        withContext(store.ioDispatcher) {
            val st = store.uiStateHolder.value
            if (includeCredentials) {
                check(!st.isMutationRestricted) { store.str(VmStringKey.PARENTAL_UNLOCK_BEFORE_EXPORT) }
                require(!passphrase.isNullOrBlank()) {
                    store.str(VmStringKey.SETTINGS_BACKUP_PASSPHRASE_REQUIRED, ConfigBackupCodec.MIN_PASSPHRASE_LENGTH)
                }
            }
            exportBackupPayloadInternal(
                includeCredentials = includeCredentials,
                passphrase = passphrase,
                allowPlaintextForPinnedLanClone = false,
            )
        }

    suspend fun exportQuickClonePayload(includeCredentials: Boolean): String =
        withContext(store.ioDispatcher) {
            val st = store.uiStateHolder.value
            if (includeCredentials) {
                check(!st.isMutationRestricted) { store.str(VmStringKey.PARENTAL_UNLOCK_BEFORE_EXPORT) }
            }
            exportBackupPayloadInternal(
                includeCredentials = includeCredentials,
                passphrase = null,
                allowPlaintextForPinnedLanClone = includeCredentials,
            )
        }

    private suspend fun exportBackupPayloadInternal(
        includeCredentials: Boolean,
        passphrase: String?,
        allowPlaintextForPinnedLanClone: Boolean = false,
    ): String {
        val st = store.uiStateHolder.value
        val settingsPayload = BackupPlaybackSettings(
            useDeviceLocalTimezone = st.useDeviceLocalTimezone,
            manualTimezoneId = st.manualTimezoneId,
            use24HourTime = st.use24HourTime,
            autoResumeLastChannel = st.autoResumeLastChannel,
            defaultUserAgent = st.defaultUserAgent,
            multiViewDecoderCap = st.multiViewDecoderCap,
            epgRefreshIntervalHours = st.epgRefreshIntervalHours,
            bgSyncEnabled = st.bgSyncEnabled,
            bgSyncScope = st.bgSyncScope.name,
            syncOnLaunch = st.syncOnLaunch,
            startupCatalogCacheEnabled = st.startupCatalogCacheEnabled,
            syncOnMetered = st.syncOnMetered,
            showUnhealthyFeeds = st.showUnhealthyFeeds,
            afrMode = st.afrMode.name,
            afrSwitchDelayMs = st.afrSwitchDelayMs,
            liveBufferProfile = st.liveBufferProfile.name,
            audioOutputMode = st.audioOutputMode.name,
            videoDecoderMode = st.videoDecoderMode.name,
            abrPolicy = st.abrPolicy.name,
            tunneledPlayback = st.tunneledPlayback,
            audioSyncOffsetMs = st.audioSyncOffsetMs,
            stereoDownmix = st.stereoDownmix,
            previewInGuide = st.previewInGuide,
            showCornerClock = st.showCornerClock,
            invertChannelUpDown = st.invertChannelUpDown,
            themeMode = st.themeMode.prefValue,
            themeLightStartMin = st.themeLightStartMin,
            themeDarkStartMin = st.themeDarkStartMin,
            onboardingCompleted = st.onboardingCompleted,
            selectedRegions = st.selectedRegions.toList(),
            selectedMetros = st.selectedMetros.toList(),
            enabledLeagues = st.enabledLeagues.toList(),
            appLanguageTag = st.appLanguageTag,
            dvrPrePaddingMin = st.dvrPrePaddingMin,
            dvrPostPaddingMin = st.dvrPostPaddingMin,
            liveTimeshiftSec = st.liveTimeshiftSec,
            bgAudioEnabled = st.bgAudioEnabled,
            biometricParentalEnabled = st.biometricParentalEnabled,
            remoteKeyBindings = st.remoteKeyBindings,
            captionStyle = st.captionStyle.normalized(),
            commercialSkipMode = st.commercialSkipMode.name,
            commercialJumpSec = st.commercialJumpSec,
            strictHttpsCredentials = st.strictHttpsCredentials,
            allowedCountries = st.allowedCountries.toList().sorted(),
            countryFilterIncludeUntagged = st.countryFilterIncludeUntagged,
            countryFilterMode = st.countryFilterMode.name,
            titleOptimizerEnabled = st.titleOptimizerEnabled,
            titleOptimizerStripCountryPrefixes = st.titleOptimizerStripCountryPrefixes,
            titleOptimizerWords = st.titleOptimizerWords,
            multiViewSmartScaling = st.multiViewSmartScaling,
            iptvVodEnabled = st.iptvVodEnabled,
            autoPreviewInGuide = st.autoPreviewInGuide,
            afrScope = st.afrScope.name,
            broadcastLoudnessMode = st.broadcastLoudnessMode.name,
            autoPlayNextEpisode = st.autoPlayNextEpisode,
            preferredVodAudioLang = st.preferredVodAudioLang,
            preferredVodSubtitleLang = st.preferredVodSubtitleLang,
            enabledModules = if (st.modulesConfigured) st.enabledModules else null,
            dohEnabled = st.dohEnabled,
            dohProvider = st.dohProvider.name,
            showFormatBadges = st.showFormatBadges,
            subUseMargins = st.subUseMargins,
            simpleTvMode = st.simpleTvMode,
            rewindOnResumeSec = st.rewindOnResumeSec,
            watchedThresholdPercent = st.watchedThresholdPercent,
            jellyfinSkipMode = st.jellyfinSkipMode.name,
            audioGainPercent = st.audioGainPercent,
            playbackEnginePreference = st.playbackEnginePreference.name,
            doviProfile7Mode = st.doviProfile7Mode.name,
            pgsHdrBrightnessPercent = st.pgsHdrBrightnessPercent,
            useLibassForAss = st.useLibassForAss,
            forceTrueHdPassthrough = st.forceTrueHdPassthrough,
            plexAudioPassthroughCodecs = st.plexAudioPassthroughCodecs.map { it.name }.sorted(),
            plexSubtitlePolicy = st.plexSubtitlePolicy.name,
            introDbEnabled = st.introDbEnabled,
            parentalIdleRelockMinutes = st.parentalIdleRelockMinutes,
            tvGuideGridMode = st.tvGuideGridMode,
        )
        val allProfileFavorites = store.db.favoriteDao().getAllAcrossProfiles()
        val allProfiles = store.db.userProfileDao().getAll()
        val plexConfigForBackup = store.plexSecretStore.getPlexConfig().takeIf {
            it.enabled || it.accountToken.isNotBlank() || it.serverAccessToken.isNotBlank() || it.serverMachineId.isNotBlank()
        }
        val tmdbConfigForBackup = store.tmdbSecretStore.getTmdbConfig().takeIf {
            it.enabled || it.apiReadAccessToken.isNotBlank()
        }
        val userSyncConfigForBackup = store.userSyncSecretStore.getUserSyncConfig().takeIf {
            it.enabled || it.backend != UserSyncBackend.NONE
        }
        val uxSettingsForBackup = UxPreferencesStore.readUxSettings(store.prefs)
        val vodWatchlistForBackup = UxPreferencesStore.readVodWatchlist(store.prefs, profileId = null, includeDeleted = false)
        val followedForBackup = UxPreferencesStore.readFollowedProgrammes(store.prefs, profileId = null, includeDeleted = false)
        // D-44: only a PIN-protected device carries content limits, so restoring a backup from an unprotected one
        // never clears another device's limits. The PIN, locked channels and locked groups are never exported.
        val parentalLimitsForBackup = st.parent.takeIf { it.enabled }?.let {
            BackupParentalContentLimits(blockAdult = it.blockAdult, maxRating = it.maxRating)
        }
        // M28: Export per-profile manual channel groupings, saved guide searches, and score-alert settings.
        val exportProfileIds = (allProfiles.map { it.id } + UserProfileEntity.DEFAULT_ID).distinct()
        val channelGroupingsForBackup = LinkedHashMap<String, Map<String, String>>()
        val guideSearchesForBackup = LinkedHashMap<String, List<BackupSavedGuideSearch>>()
        val guideSearchJson = Json { ignoreUnknownKeys = true; coerceInputValues = true }
        for (pid in exportProfileIds) {
            val links = ChannelGrouping.read(store.prefs, pid).toLinksMap()
            if (links.isNotEmpty()) {
                channelGroupingsForBackup[pid] = links
            }
            val rawSearches = store.prefs.getString("guide_searches_v1_$pid")
            if (!rawSearches.isNullOrBlank()) {
                val parsed = runCatching { guideSearchJson.decodeFromString<List<SavedGuideSearch>>(rawSearches) }
                    .getOrDefault(emptyList())
                    .filter { it.valid() }
                    .distinctBy { it.name.trim().lowercase() }
                    .take(SavedGuideSearches.MAX_COUNT)
                if (parsed.isNotEmpty()) {
                    guideSearchesForBackup[pid] = parsed.map { s ->
                        BackupSavedGuideSearch(
                            name = s.name.trim(),
                            query = s.query.trim(),
                            category = s.category.trim(),
                            time = s.time.name,
                            excludeRecorded = s.excludeRecorded,
                        )
                    }
                }
            }
        }
        val extensions = BackupExtensions.read(store.secretStore.readBackupExtensions())
        val scoreAlertsEnabledForBackup = st.scoreAlertsEnabled
        val scoreAlertsSpoilerSafeForBackup = st.scoreAlertsSpoilerSafe
        val encryptWith = passphrase?.takeIf { includeCredentials && it.isNotBlank() }
        if (includeCredentials && encryptWith == null) {
            check(allowPlaintextForPinnedLanClone) {
                store.str(VmStringKey.SETTINGS_BACKUP_PASSPHRASE_REQUIRED, ConfigBackupCodec.MIN_PASSPHRASE_LENGTH)
            }
        }
        val plain = ConfigBackupCodec.exportJson(
            sources = store.db.playlistSourceDao().getAll(),
            secretProvider = store.secretStore,
            favoriteIds = store.db.favoriteDao().getAllIds(),
            groupPrefs = store.db.groupPrefDao().getAll().filterNot {
                !it.hidden && it.sortOrder == com.dialbird.app.data.mapping.CatalogSortPolicy.DEFAULT_GROUP_SORT_ORDER
            },
            channelPrefs = store.db.channelPrefDao().getAll(),
            myTeams = store.db.myTeamDao().getAll(),
            settings = settingsPayload,
            includeCredentials = includeCredentials,
            multiViewPresets = store.db.multiViewPresetDao().getAll(),
            extraEpgSources = store.db.extraEpgSourceDao().getAll(),
            autoDvrRules = store.db.autoDvrRuleDao().getAll(),
            smbDvrConfig = store.smbSecretStore.getSmbDvrConfig(),
            jellyfinConfig = store.jellyfinSecretStore.getJellyfinConfig(),
            sourceCatchupOffsets = st.sourceCatchupOffsets,
            sourceFilters = store.sync.readSourceFilters(),
            profileFavorites = allProfileFavorites,
            profiles = allProfiles,
            plexConfig = plexConfigForBackup,
            tmdbConfig = tmdbConfigForBackup,
            userSyncConfig = userSyncConfigForBackup,
            uxSettings = uxSettingsForBackup,
            vodWatchlist = vodWatchlistForBackup,
            followedProgrammes = followedForBackup,
            parentalContentLimits = parentalLimitsForBackup,
            channelGroupings = channelGroupingsForBackup,
            guideSearches = guideSearchesForBackup,
            scoreAlertsEnabled = scoreAlertsEnabledForBackup,
            scoreAlertsSpoilerSafe = scoreAlertsSpoilerSafeForBackup,
            favoriteFolders = extensions.favoriteFolders,
            vodCollections = extensions.vodCollections,
            networkRelay = extensions.networkRelay,
        )
        return if (encryptWith == null) plain else ConfigBackupCodec.encryptExport(plain, encryptWith)
    }

    private fun failBackupValidation(msg: String, cause: Throwable? = null): Nothing {
        throw LocalizedBackupRestoreException(msg, cause)
    }

    private fun mapBackupValidationError(err: BackupValidationException): String = when (err.code) {
        BackupValidationError.TOO_LARGE -> store.str(VmStringKey.ERR_BACKUP_TOO_LARGE)
        BackupValidationError.PLAINTEXT_CREDENTIALS_REJECTED -> store.str(VmStringKey.ERR_BACKUP_PLAINTEXT_CREDS_BLOCKED)
        BackupValidationError.INVALID_SOURCE_ID -> store.str(VmStringKey.ERR_BACKUP_INVALID_SOURCE_ID)
        BackupValidationError.INVALID_PRESET_ID -> store.str(VmStringKey.ERR_BACKUP_INVALID_PRESET_ID)
        BackupValidationError.INVALID_EXTRA_EPG_ID -> store.str(VmStringKey.ERR_BACKUP_INVALID_EXTRA_EPG_ID)
        BackupValidationError.INVALID_RULE_ID -> store.str(VmStringKey.ERR_BACKUP_INVALID_AUTODVR)
        BackupValidationError.COLLIDING_SOURCE_AND_EPG_ID -> store.str(VmStringKey.ERR_BACKUP_ID_COLLISION)
        BackupValidationError.INVALID_FORMAT,
        BackupValidationError.UNSUPPORTED_VERSION,
        BackupValidationError.INCOMPLETE,
        -> store.str(VmStringKey.ERR_BACKUP_INVALID_JSON)
    }

    private data class PostCommitReconcile(
        val st: BackupPlaybackSettings,
        val safeUa: String,
        val safeCap: Int,
        val safeRefresh: Int,
        val safeScope: BackgroundSyncScope,
        val safeAfrMode: AfrMode,
        val safeAfrDelay: Int,
        val safeBuf: LiveBufferProfile,
        val safeAudio: AudioOutputMode,
        val safeVideo: VideoDecoderMode,
        val safeAbr: AbrPolicy,
        val safeAudioOffset: Int,
        val safeThemeMode: AppThemeMode,
        val safeLightStart: Int,
        val safeDarkStart: Int,
        val safePrePad: Int,
        val safePostPad: Int,
        val safeTimeshift: Int,
        val safeBgAudio: Boolean,
        val safeBio: Boolean,
        val shouldClearBiometricKey: Boolean,
        val safeKeys: RemoteKeyBindings,
        val safeCaps: CaptionStylePrefs,
        val safeSkipMode: CommercialSkipMode,
        val safeSkipJump: Int,
        val safeStrictHttps: Boolean,
        val safeAllowedCountries: Set<String>,
        val safeIncludeUntagged: Boolean,
        val safeCountryFilterMode: CountryFilterMode,
        val safeTitleOptEnabled: Boolean,
        val safeTitleOptStripCountry: Boolean,
        val safeTitleOptWords: List<String>,
        val safeMultiViewSmartScaling: Boolean,
        val safeAutoPreviewInGuide: Boolean,
        val safeAfrScope: AfrScope,
        val safeLoudnessMode: BroadcastLoudnessMode,
        val safeAutoPlayNextEpisode: Boolean,
        val safeVodAudioLang: String,
        val safeVodSubLang: String,
        val safeJellyfinSkipMode: JellyfinSkipSegmentMode,
        val safeAudioGain: Int,
        val safeEnginePref: PlaybackEnginePreference,
        val safeDoviMode: DoviProfile7Mode,
        val safePgsHdr: Int,
        val safeUseLibass: Boolean,
        val safeForceTrueHd: Boolean,
        val safePlexPassthrough: Set<PlexAudioPassthroughCodec>,
        val safePlexSubtitlePolicy: PlexSubtitlePolicy,
        val safeIntroDbEnabled: Boolean,
        val safeParentalIdleRelockMin: Int,
        val safeTvGuideGridMode: Boolean,
        val onboardingDone: Boolean,
        val effectiveRestoredModules: EnabledAppModules,
        val restoredModulesConfigured: Boolean,
        val prevModulesBeforeRestore: EnabledAppModules,
        val restoredOffsets: Map<String, Int>,
        val restoredMarkets: SportsSelectionSanitizer.SanitizedSportsSelection,
        val restoredSmbConfig: SmbDvrConfig?,
        val restoredJellyfinConfig: JellyfinConfig?,
        val restoredJfCredGen: Long,
        val previousJellyfinForStop: JellyfinConfig,
        val nextPlex: PlexConfig?,
        val plexIdentityChanged: Boolean,
        val retiredPlexPlayback: RetiredPlexPlayback?,
        val nextTmdb: TmdbConfig?,
        val updatedExtraHosts: Map<String, String>,
        val prevAppLanguageTag: String,
        val restoredFavoriteCount: Int,
        val restoredScoreAlertsEnabled: Boolean? = null,
        val restoredScoreAlertsSpoilerSafe: Boolean? = null,
    )

    suspend fun importBackupJson(
        rawJson: String,
        passphrase: String? = null,
        allowPlaintextCredentials: Boolean = false,
    ): String = importBackupInternal(
        rawJson = rawJson,
        decodedOverride = null,
        passphrase = passphrase,
        allowPlaintextCredentials = allowPlaintextCredentials,
    )

    /** P188: Restores a pre-decoded backup payload from Preview without re-running PBKDF2 / JSON parsing. */
    suspend fun importDecodedBackup(
        decoded: com.dialbird.app.data.config.DialbirdBackupPayload,
        allowPlaintextCredentials: Boolean = false,
    ): String = importBackupInternal(
        rawJson = null,
        decodedOverride = decoded,
        passphrase = null,
        allowPlaintextCredentials = allowPlaintextCredentials,
    )

    private suspend fun importBackupInternal(
        rawJson: String?,
        decodedOverride: com.dialbird.app.data.config.DialbirdBackupPayload?,
        passphrase: String?,
        allowPlaintextCredentials: Boolean,
    ): String {
        if (store.uiStateHolder.value.isMutationRestricted) {
            failBackupValidation(store.str(VmStringKey.PARENTAL_UNLOCK_BEFORE_EXPORT))
        }
        val payload = withContext(store.defaultDispatcher) {
            val decoded = decodedOverride ?: try {
                ConfigBackupCodec.decodeJson(
                    rawJson = rawJson.orEmpty(),
                    passphrase = passphrase,
                    allowPlaintextCredentials = allowPlaintextCredentials,
                )
            } catch (e: EncryptedBackupPassphraseRequiredException) {
                failBackupValidation(store.str(VmStringKey.SETTINGS_BACKUP_PASSPHRASE_REQUIRED, ConfigBackupCodec.MIN_PASSPHRASE_LENGTH), e)
            } catch (e: InvalidBackupPassphraseException) {
                failBackupValidation(store.str(VmStringKey.SETTINGS_BACKUP_PASSPHRASE_INVALID), e)
            } catch (e: BackupValidationException) {
                failBackupValidation(mapBackupValidationError(e), e)
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                failBackupValidation(store.str(VmStringKey.ERR_BACKUP_INVALID_JSON), e)
            }
            if (!decoded.includesCredentials && decoded.sources.any { it.secrets != null }) {
                failBackupValidation(store.str(VmStringKey.ERR_BACKUP_SANITIZED_CREDS))
            }
            if (!decoded.includesCredentials && (decoded.settings.smbPassword.isNotBlank() || decoded.settings.smbUsername.isNotBlank() || decoded.settings.jellyfinAccessToken.isNotBlank())) {
                failBackupValidation(store.str(VmStringKey.ERR_BACKUP_SANITIZED_CREDS))
            }
            if (!decoded.includesCredentials && (
                    decoded.plexConfig?.let { pc ->
                        pc.accountToken.isNotBlank() || pc.serverAccessToken.isNotBlank() ||
                            pc.homeUserTokens.values.any { it.isNotBlank() } ||
                            pc.smbUsername.isNotBlank() || pc.smbPassword.isNotBlank()
                    } == true ||
                        decoded.tmdbConfig?.apiReadAccessToken?.isNotBlank() == true ||
                        decoded.userSyncConfig?.let { uc ->
                            uc.webDavUsername.isNotBlank() || uc.webDavPassword.isNotBlank() || uc.syncPassphrase.isNotBlank()
                        } == true
                    )
            ) {
                failBackupValidation(store.str(VmStringKey.ERR_BACKUP_SANITIZED_CREDS))
            }
            decoded.userSyncConfig?.webDavBaseUrl?.trim()?.takeIf { it.isNotBlank() }?.let { url ->
                if (!StreamUrlResolver.isSafeHttpUrl(url)) {
                    failBackupValidation(store.str(VmStringKey.ERR_BACKUP_UNSAFE_PLAYLIST_URL))
                }
            }
            decoded.plexConfig?.let { pc ->
                if ((pc.lanBaseUrls + pc.tailscaleBaseUrls + pc.wanBaseUrls).any { it.isNotBlank() && !StreamUrlResolver.isSafeHttpUrl(it) }) {
                    failBackupValidation(store.str(VmStringKey.ERR_BACKUP_UNSAFE_PLAYLIST_URL))
                }
                if (pc.smbHostOverride.isNotBlank()) {
                    val plexSmbOk = withContext(store.ioDispatcher) { SmbRecordingStorage.isAllowedLanSmbHost(pc.smbHostOverride) }
                    if (!plexSmbOk) failBackupValidation(store.str(VmStringKey.ERR_BACKUP_UNSAFE_SMB_HOST))
                }
            }
            val effectiveRestoredStrictHttps = decoded.settings.strictHttpsCredentials ?: store.uiStateHolder.value.strictHttpsCredentials
            if (decoded.includesCredentials && decoded.settings.jellyfinServerUrl.isNotBlank()) {
                if (runCatching { JellyfinClient.normalizeServerUrl(decoded.settings.jellyfinServerUrl, requireHttps = effectiveRestoredStrictHttps) }.isFailure) {
                    failBackupValidation(store.str(VmStringKey.ERR_BACKUP_UNSAFE_PLAYLIST_URL))
                }
            }
            if (decoded.autoDvrRules.size > ConfigBackupCodec.MAX_AUTO_DVR_RULES) {
                failBackupValidation(store.str(VmStringKey.ERR_BACKUP_TOO_MANY_AUTODVR))
            }
            // Dropping an unusable filter would import the channels it was meant to hide.
            if (decoded.sources.any { !SourceFilterDsl.isValid(restoredSourceFilter(it).orEmpty()) }) {
                failBackupValidation(store.str(VmStringKey.ERR_BACKUP_INVALID_JSON))
            }
            for (rule in decoded.autoDvrRules) {
                // A recurring rule follows the clock, so it needs a channel and a time instead of a search term.
                val clockRule = AutoDvrRuleTypes.normalize(rule.ruleType) == AutoDvrRuleTypes.RECURRING &&
                    !rule.channelId.isNullOrBlank() && rule.recurrenceRule.isNotBlank() &&
                    rule.recurrenceStartMinutes in 0..1439 && rule.recurrenceDurationMinutes in 1..480
                if (rule.id.isBlank() || (rule.matchQuery.isBlank() && !clockRule)) {
                    failBackupValidation(store.str(VmStringKey.ERR_BACKUP_INVALID_AUTODVR))
                }
            }
            if (decoded.settings.smbHost.isNotBlank()) {
                val lanAllowed = withContext(store.ioDispatcher) { SmbRecordingStorage.isAllowedLanSmbHost(decoded.settings.smbHost) }
                if (!lanAllowed) failBackupValidation(store.str(VmStringKey.ERR_BACKUP_UNSAFE_SMB_HOST))
            }
            if (decoded.settings.smbShare.isNotBlank() && SmbRecordingStorage.sanitizeShareName(decoded.settings.smbShare) == null) {
                failBackupValidation(store.str(VmStringKey.ERR_BACKUP_INVALID_SMB_SHARE))
            }
            if (decoded.settings.smbSubdir.isNotBlank() && SmbRecordingStorage.sanitizeSubdir(decoded.settings.smbSubdir) == null) {
                failBackupValidation(store.str(VmStringKey.ERR_BACKUP_INVALID_SMB_SUBDIR))
            }
            if (decoded.myTeams.size > ConfigBackupCodec.MAX_MY_TEAMS) {
                failBackupValidation(store.str(VmStringKey.ERR_BACKUP_TOO_MANY_TEAMS))
            }
            if (decoded.multiViewPresets.size > ConfigBackupCodec.MAX_MULTI_VIEW_PRESETS) {
                failBackupValidation(store.str(VmStringKey.ERR_BACKUP_TOO_MANY_PRESETS))
            }
            for (preset in decoded.multiViewPresets) {
                val chArr = runCatching { Json.parseToJsonElement(preset.channelIdsJson) }.getOrNull() as? JsonArray
                if (chArr == null || chArr.size > 16) failBackupValidation(store.str(VmStringKey.ERR_BACKUP_INVALID_PRESET_CHANNELS))
                for (elem in chArr) {
                    val prim = elem as? JsonPrimitive
                    if (prim == null || !prim.isString || prim.content.isBlank()) {
                        failBackupValidation(store.str(VmStringKey.ERR_BACKUP_INVALID_PRESET_CHANNEL_ID))
                    }
                }
            }
            if (decoded.extraEpgSources.size > ConfigBackupCodec.MAX_EXTRA_EPG_SOURCES) {
                failBackupValidation(store.str(VmStringKey.ERR_BACKUP_TOO_MANY_EXTRA_EPG))
            }
            if (decoded.sources.size > ConfigBackupCodec.MAX_PLAYLIST_SOURCES) {
                failBackupValidation(store.str(VmStringKey.ERR_BACKUP_TOO_MANY_SOURCES, ConfigBackupCodec.MAX_PLAYLIST_SOURCES))
            }
            for (epg in decoded.extraEpgSources) {
                if (ConfigBackupCodec.isReservedSourceId(epg.id)) {
                    failBackupValidation(store.str(VmStringKey.ERR_BACKUP_INVALID_EXTRA_EPG_ID))
                }
                if (epg.epgUrl.isNotBlank()) {
                    if (!StreamUrlResolver.isSafeHttpUrl(epg.epgUrl)) {
                        failBackupValidation(store.str(VmStringKey.ERR_BACKUP_UNSAFE_EXTRA_EPG_URL))
                    }
                    if (!decoded.includesCredentials && ConfigBackupCodec.urlMayContainCredentials(epg.epgUrl)) {
                        failBackupValidation(store.str(VmStringKey.ERR_BACKUP_SANITIZED_AUTH_EPG))
                    }
                }
            }
            for (team in decoded.myTeams) {
                val arr = runCatching { Json.parseToJsonElement(team.leaguesJson) }.getOrNull() as? JsonArray
                if (arr == null || arr.size > 16) failBackupValidation(store.str(VmStringKey.ERR_BACKUP_INVALID_TEAM_LEAGUES))
                for (item in arr) {
                    val obj = item as? JsonObject ?: failBackupValidation(store.str(VmStringKey.ERR_BACKUP_INVALID_TEAM_LEAGUE_ENTRY))
                    val sportPath = ((obj["sport_path"] as? JsonPrimitive)?.content ?: (obj["sportPath"] as? JsonPrimitive)?.content).orEmpty()
                    val espnId = ((obj["espn_id"] as? JsonPrimitive)?.content ?: (obj["espnId"] as? JsonPrimitive)?.content).orEmpty()
                    if (!EspnClient.SAFE_SPORT_PATH_RE.matches(sportPath) || !EspnClient.SAFE_ESPN_ID_RE.matches(espnId)) {
                        failBackupValidation(store.str(VmStringKey.ERR_BACKUP_UNSAFE_TEAM_ENDPOINT))
                    }
                }
            }
            for (s in decoded.sources) {
                if (ConfigBackupCodec.isReservedSourceId(s.id)) {
                    failBackupValidation(store.str(VmStringKey.ERR_BACKUP_INVALID_SOURCE_ID))
                }
                s.secrets?.let { sec ->
                    if (LocalPlaylistReference.isLocal(sec.playlistUrl)) {
                        val localRef = sec.playlistUrl.trim()
                        if (LocalPlaylistReference.isRemoteShare(localRef)) {
                            val chosen = withContext(store.ioDispatcher) { store.storePlatform.hasRecordedLocalDocumentChoice(localRef) }
                            if (!chosen) failBackupValidation(store.str(VmStringKey.ERR_BACKUP_SELECT_LOCAL_DOC))
                        }
                        val readable = withContext(store.ioDispatcher) { store.storePlatform.hasPersistedReadUriPermission(localRef) }
                        if (!readable) {
                            failBackupValidation(store.str(VmStringKey.ERR_BACKUP_SELECT_LOCAL_DOC))
                        }
                    } else if (sec.playlistUrl.isNotBlank() && !StreamUrlResolver.isSafeHttpUrl(sec.playlistUrl)) {
                        failBackupValidation(store.str(VmStringKey.ERR_BACKUP_UNSAFE_PLAYLIST_URL))
                    }
                    if (sec.epgUrl.isNotBlank() && !StreamUrlResolver.isSafeHttpUrl(sec.epgUrl)) {
                        failBackupValidation(store.str(VmStringKey.ERR_BACKUP_UNSAFE_EPG_URL))
                    }
                    if (sec.xtreamBaseUrl.isNotBlank() && !StreamUrlResolver.isSafeHttpUrl(sec.xtreamBaseUrl)) {
                        failBackupValidation(store.str(VmStringKey.ERR_BACKUP_UNSAFE_XTREAM_URL))
                    }
                    if (sec.xtreamBackupBaseUrl.isNotBlank() && !StreamUrlResolver.isSafeHttpUrl(sec.xtreamBackupBaseUrl)) {
                        failBackupValidation(store.str(VmStringKey.ERR_BACKUP_UNSAFE_XTREAM_BACKUP_URL))
                    }
                    if (sec.xtreamFallbackBaseUrls.any { it.isNotBlank() && !StreamUrlResolver.isSafeHttpUrl(it) }) {
                        failBackupValidation(store.str(VmStringKey.ERR_BACKUP_UNSAFE_XTREAM_BACKUP_URL))
                    }
                    if (sec.portalUrl.isNotBlank() && runCatching { StalkerPortal.endpointsParsed(sec.portalUrl) }.isFailure) {
                        failBackupValidation(store.str(VmStringKey.ERR_BACKUP_UNSAFE_PORTAL_URL))
                    }
                    if (sec.portalMac.isNotBlank() && !StalkerPortal.validMac(sec.portalMac)) {
                        failBackupValidation(store.str(VmStringKey.ERR_BACKUP_INVALID_PORTAL_MAC))
                    }
                    if (sec.hdhomerunHost.isNotBlank()) {
                        val hdhrLanOk = withContext(store.ioDispatcher) { HdHomeRunClient.isValidLanBase(sec.hdhomerunHost) }
                        if (!hdhrLanOk) failBackupValidation(store.str(VmStringKey.ERR_BACKUP_UNSAFE_HDHR_HOST))
                    }
                    if (sec.dispatcharrUrl.isNotBlank() && DispatcharrUrls.normalizeBaseUrl(sec.dispatcharrUrl) == null) {
                        failBackupValidation(store.str(VmStringKey.ERR_BACKUP_UNSAFE_DISPATCHARR_URL))
                    }
                    if (sec.exportHeaderName.isNotBlank() && !StreamUrlResolver.isValidCustomHeaderName(sec.exportHeaderName)) {
                        failBackupValidation(store.str(VmStringKey.ERR_BACKUP_INVALID_HEADER_NAME))
                    }
                }
            }
            decoded
        }

        // M155: Run the entire commit and post-commit reconciliation on store.parentScope so closing
        // the calling onboarding/settings dialog (or desktop idle re-lock) cannot cancel profile reload
        // or User Sync initialization after the DB transaction commits.
        return store.parentScope.async {
        var postCommit: PostCommitReconcile? = null
        var preparedCommit: (suspend () -> Unit)? = null
        var shouldReloadProfilesAfterCommit = false
        var shouldReinitUserSyncAfterCommit = false
        val changedFilterIds = mutableSetOf<String>()
        var databaseCommitted = false
        store.sync.cancelSyncJob()
        withContext(store.ioDispatcher) {
            DialbirdStore.runAtomicBackupCommit(
                withLocks = { block ->
                    store.configMutex.withLock {
                        SyncRepository.globalSyncMutex.withLock {
                            block()
                        }
                    }
                },
                validateUnderLocks = {
                    check(!store.uiStateHolder.value.isMutationRestricted) { store.str(VmStringKey.PARENTAL_ACCESS_REQUIRED) }
                    val existingPlaylistSources = store.db.playlistSourceDao().getAll()
                    val existingPlaylistById = existingPlaylistSources.associateBy { it.id }
                    val existingPlaylistIds = existingPlaylistById.keys
                    val existingExtraEpgIds = store.db.extraEpgSourceDao().getAll().map { it.id }.toSet()
                    val incomingSourceIds = payload.sources.map { it.id }.toSet()
                    val incomingExtraEpgIds = payload.extraEpgSources.map { it.id }.toSet()
                    // A restore merges by ID. Check the resulting catalog under the same locks
                    // as the commit, before preparing or replacing any credentials.
                    if ((existingPlaylistIds + incomingSourceIds).size > ConfigBackupCodec.MAX_PLAYLIST_SOURCES) {
                        failBackupValidation(store.str(VmStringKey.ERR_BACKUP_TOO_MANY_SOURCES, ConfigBackupCodec.MAX_PLAYLIST_SOURCES))
                    }
                    if (incomingSourceIds.any { it in incomingExtraEpgIds || it in existingExtraEpgIds } ||
                        incomingExtraEpgIds.any { it in existingPlaylistIds }
                    ) {
                        failBackupValidation(store.str(VmStringKey.ERR_BACKUP_ID_COLLISION))
                    }
                    val restoreNowMs = store.storePlatform.currentTimeMs()
                    // S01 & S02: Validate local personalization store health and merged household caps
                    // strictly BEFORE preparing or mutating any secrets or Room rows.
                    val initialPersonalization = preflightValidateRestorePersonalization(payload, restoreNowMs)

                    val savedSourceFilters = store.sync.readSourceFilters()
                    val preserveMetaAndValidatorsIds = HashSet<String>()
                    val replacements = if (payload.includesCredentials) {
                        payload.sources.mapNotNull { source ->
                            source.secrets?.let { secret ->
                                val sType = SourceType.fromString(source.sourceType)
                                val cleanSec = StreamUrlResolver.sanitizeSecretsForSourceType(sType, secret)
                                val isDispatcharrSrc = sType == SourceType.DISPATCHARR
                                val requestedConn = if (isDispatcharrSrc) {
                                    cleanSec.configuredMaxConnections?.coerceIn(1, ProviderQuota.DEVICE_LIMIT)
                                } else {
                                    (cleanSec.configuredMaxConnections ?: source.maxConnections).coerceIn(1, ProviderQuota.DEVICE_LIMIT)
                                }
                                val existingSec = store.secretStore.getSecrets(source.id)
                                val preservedStorageKey = existingSec.streamStorageKey
                                val normalizedHdhr = if (sType == SourceType.HDHOMERUN && cleanSec.hdhomerunHost.isNotBlank()) {
                                    HdHomeRunClient.normalizeBase(cleanSec.hdhomerunHost)
                                } else ""
                                val normalizedDispatcharr = if (isDispatcharrSrc && cleanSec.dispatcharrUrl.isNotBlank()) {
                                    DispatcharrUrls.normalizeBaseUrl(cleanSec.dispatcharrUrl)
                                } else null
                                val existing = existingPlaylistById[source.id]
                                val targetClassification = if (isDispatcharrSrc) ClassificationMode.CURATED_PASSTHROUGH else ClassificationMode.fromString(source.classificationMode)
                                val targetUnmatched = if (isDispatcharrSrc) true else source.includeUnmatchedGroups
                                val targetReplays = if (isDispatcharrSrc) false else source.includeSportsReplayVod
                                val targetIncludedJson = if (isDispatcharrSrc) null else source.includedGroupsJson
                                val sameAllFilters = existing != null &&
                                    existing.sourceType == sType.name &&
                                    ClassificationMode.fromString(existing.classificationMode) == targetClassification &&
                                    existing.includeUnmatchedGroups == targetUnmatched &&
                                    existing.includeSportsReplayVod == targetReplays &&
                                    SourceGroupFilter.parseAllowedKeys(existing.includedGroupsJson) == SourceGroupFilter.parseAllowedKeys(targetIncludedJson) &&
                                    sourceFilterUnchanged(source, savedSourceFilters)
                                val sameEpgIdentity = existingSec.playlistUrl.trim() == cleanSec.playlistUrl.trim() &&
                                    existingSec.epgUrl.trim() == cleanSec.epgUrl.trim() &&
                                    existingSec.exportHeaderName == cleanSec.exportHeaderName &&
                                    existingSec.exportHeaderValue == StreamUrlResolver.sanitizeHeaderValue(cleanSec.exportHeaderValue) &&
                                    existingSec.xtreamBaseUrl.trim().trimEnd('/') == cleanSec.xtreamBaseUrl.trim().trimEnd('/') &&
                                    existingSec.xtreamUsername.trim() == cleanSec.xtreamUsername.trim() &&
                                    existingSec.xtreamPassword == cleanSec.xtreamPassword &&
                                    existingSec.portalUrl.trim().trimEnd('/') == cleanSec.portalUrl.trim().trimEnd('/') &&
                                    existingSec.portalMac.trim().equals(cleanSec.portalMac.trim(), ignoreCase = true) &&
                                    existingSec.hdhomerunHost.trim().trimEnd('/') == normalizedHdhr.trimEnd('/') &&
                                    existingSec.dispatcharrUrl.trim().trimEnd('/') == normalizedDispatcharr?.baseUrl.orEmpty().trimEnd('/') &&
                                    existingSec.dispatcharrProfile.trim() == cleanSec.dispatcharrProfile.trim().ifEmpty { normalizedDispatcharr?.profileFromPath.orEmpty() }
                                val resolvedScope = if (sameAllFilters && sameEpgIdentity) {
                                    preserveMetaAndValidatorsIds.add(source.id)
                                    existingSec.epgCacheScope
                                } else ""
                                source.id to cleanSec.copy(
                                    configuredMaxConnections = requestedConn,
                                    exportHeaderValue = StreamUrlResolver.sanitizeHeaderValue(cleanSec.exportHeaderValue),
                                    hdhomerunHost = normalizedHdhr,
                                    dispatcharrUrl = normalizedDispatcharr?.baseUrl.orEmpty(),
                                    dispatcharrProfile = cleanSec.dispatcharrProfile.trim().ifEmpty { normalizedDispatcharr?.profileFromPath.orEmpty() },
                                    streamStorageKey = preservedStorageKey,
                                    epgCacheScope = resolvedScope,
                                    discoveredEpgUrls = cleanSec.discoveredEpgUrls.filter(StreamUrlResolver::isSafeHttpUrl),
                                )
                            }
                        }.toMap()
                    } else {
                        payload.sources.mapNotNull { s ->
                            val existing = existingPlaylistById[s.id] ?: return@mapNotNull null
                            val sType = SourceType.fromString(s.sourceType)
                            if (existing.sourceType != sType.name) return@mapNotNull null
                            val isDispatcharrSrc = sType == SourceType.DISPATCHARR
                            val targetClassification = if (isDispatcharrSrc) ClassificationMode.CURATED_PASSTHROUGH else ClassificationMode.fromString(s.classificationMode)
                            val targetUnmatched = if (isDispatcharrSrc) true else s.includeUnmatchedGroups
                            val targetReplays = if (isDispatcharrSrc) false else s.includeSportsReplayVod
                            val targetIncludedJson = if (isDispatcharrSrc) null else s.includedGroupsJson
                            val sameAllFilters = ClassificationMode.fromString(existing.classificationMode) == targetClassification &&
                                existing.includeUnmatchedGroups == targetUnmatched &&
                                existing.includeSportsReplayVod == targetReplays &&
                                SourceGroupFilter.parseAllowedKeys(existing.includedGroupsJson) == SourceGroupFilter.parseAllowedKeys(targetIncludedJson) &&
                                sourceFilterUnchanged(s, savedSourceFilters)
                            if (sameAllFilters) return@mapNotNull null
                            if (s.enabled) changedFilterIds.add(s.id)
                            val existingSec = store.secretStore.getSecrets(s.id)
                            if (existingSec.epgCacheScope.isEmpty()) return@mapNotNull null
                            s.id to existingSec.copy(epgCacheScope = "")
                        }.toMap()
                    }
                    val rawSecretSnapshotBefore = store.secretStore.rawSecretSnapshot(replacements.keys)
                    val previousParsedSecrets = replacements.keys.associateWith { id ->
                        store.secretStore.getSecrets(id).takeIf { id in existingPlaylistIds || id in rawSecretSnapshotBefore }
                    }

                    val existingExtraUrls = store.secretStore.allExtraEpgUrls()
                    val extraEpgReplacements = LinkedHashMap<String, String>()
                    for (e in payload.extraEpgSources) {
                        val clean = e.epgUrl.trim()
                        if (clean.isNotEmpty()) extraEpgReplacements[e.id] = clean
                    }
                    val previousExtraExisting = extraEpgReplacements.keys.filter { it in existingExtraUrls }.associateWith { existingExtraUrls[it].orEmpty() }
                    val newlyAddedExtraKeys = extraEpgReplacements.keys.filter { it !in existingExtraUrls }

                    val previousSmb = store.smbSecretStore.getSmbDvrConfig()
                    val previousJellyfin = store.jellyfinSecretStore.getJellyfinConfig()
                    val previousPlex = store.plexSecretStore.getPlexConfig()
                    val previousTmdb = store.tmdbSecretStore.getTmdbConfig()
                    val previousUserSync = store.userSyncSecretStore.getUserSyncConfig()
                    // H08: Only overwrite existing Plex/TMDB/UserSync configs when the backup actually contains a configured section.
                    val incomingPlex = payload.plexConfig?.takeIf {
                        it.enabled || it.accountToken.isNotBlank() || it.serverAccessToken.isNotBlank() || it.serverMachineId.isNotBlank()
                    }
                    val incomingTmdb = payload.tmdbConfig?.takeIf {
                        it.enabled || it.apiReadAccessToken.isNotBlank()
                    }
                    val incomingUserSync = payload.userSyncConfig?.takeIf {
                        it.enabled || it.backend != UserSyncBackend.NONE
                    }
                    val nextPlex = incomingPlex?.let { pc ->
                        val safeLan = pc.lanBaseUrls.filter(StreamUrlResolver::isSafeHttpUrl)
                        val safeTs = pc.tailscaleBaseUrls.filter(StreamUrlResolver::isSafeHttpUrl)
                        val safeWan = pc.wanBaseUrls.filter(StreamUrlResolver::isSafeHttpUrl)
                        if (payload.includesCredentials) {
                            pc.copy(
                                clientIdentifier = pc.clientIdentifier.ifBlank { previousPlex.clientIdentifier },
                                lanBaseUrls = safeLan,
                                tailscaleBaseUrls = safeTs,
                                wanBaseUrls = safeWan,
                                smbHostOverride = pc.smbHostOverride.trim(),
                            )
                        } else {
                            val sameServer = previousPlex.serverMachineId.isNotBlank() &&
                                pc.serverMachineId.isNotBlank() &&
                                previousPlex.serverMachineId == pc.serverMachineId
                            val preserveAuthorizedOrigins = sameServer && (
                                previousPlex.accountToken.isNotBlank() ||
                                    previousPlex.serverAccessToken.isNotBlank() ||
                                    previousPlex.homeUserTokens.isNotEmpty() ||
                                    previousPlex.smbPassword.isNotBlank()
                                )
                            pc.copy(
                                enabled = if (sameServer) previousPlex.enabled && pc.enabled else false,
                                accountToken = if (sameServer) previousPlex.accountToken else "",
                                clientIdentifier = previousPlex.clientIdentifier.ifBlank { pc.clientIdentifier },
                                serverAccessToken = if (sameServer) previousPlex.serverAccessToken else "",
                                activeHomeUserUuid = if (sameServer) previousPlex.activeHomeUserUuid else "",
                                activeHomeUserTitle = if (sameServer) previousPlex.activeHomeUserTitle else "",
                                homeUserTokens = if (sameServer) previousPlex.homeUserTokens else emptyMap(),
                                smbUsername = if (sameServer) previousPlex.smbUsername else "",
                                smbPassword = if (sameServer) previousPlex.smbPassword else "",
                                lanBaseUrls = if (preserveAuthorizedOrigins) previousPlex.lanBaseUrls else safeLan,
                                tailscaleBaseUrls = if (preserveAuthorizedOrigins) previousPlex.tailscaleBaseUrls else safeTs,
                                wanBaseUrls = if (preserveAuthorizedOrigins) previousPlex.wanBaseUrls else safeWan,
                                smbHostOverride = if (preserveAuthorizedOrigins) previousPlex.smbHostOverride else pc.smbHostOverride.trim(),
                            )
                        }
                    }
                    val nextTmdb = incomingTmdb?.let { tc ->
                        if (payload.includesCredentials) {
                            tc
                        } else {
                            tc.copy(
                                enabled = tc.enabled && previousTmdb.apiReadAccessToken.isNotBlank(),
                                apiReadAccessToken = previousTmdb.apiReadAccessToken,
                            )
                        }
                    }
                    val nextUserSync = incomingUserSync?.let { uc ->
                        if (payload.includesCredentials) {
                            uc
                        } else {
                            val sameEndpoint = previousUserSync.backend == uc.backend &&
                                previousUserSync.webDavBaseUrl == uc.webDavBaseUrl &&
                                previousUserSync.smbRelativePath == uc.smbRelativePath
                            uc.copy(
                                enabled = if (sameEndpoint) uc.enabled && previousUserSync.syncPassphrase.length >= 8 else false,
                                webDavUsername = if (sameEndpoint) previousUserSync.webDavUsername else "",
                                webDavPassword = if (sameEndpoint) previousUserSync.webDavPassword else "",
                                syncPassphrase = if (sameEndpoint) previousUserSync.syncPassphrase else "",
                            )
                        }
                    }
                    val stCfg = payload.settings
                    val restoredStrictHttpsForUrl = stCfg.strictHttpsCredentials ?: store.uiStateHolder.value.strictHttpsCredentials
                    val shouldUpdateJellyfin = payload.schemaVersion >= 7 &&
                        payload.includesCredentials &&
                        (stCfg.jellyfinEnabled || stCfg.jellyfinServerUrl.isNotBlank() || stCfg.jellyfinAccessToken.isNotBlank())
                    val restoredJfBitrate = JellyfinQualityPreset.fromBitrateBps(stCfg.jellyfinMaxStreamingBitrateBps).maxBitrateBps
                    val nextJellyfin = when {
                        shouldUpdateJellyfin -> {
                            val cleanJfUrl = runCatching {
                                JellyfinClient.normalizeServerUrl(stCfg.jellyfinServerUrl, requireHttps = restoredStrictHttpsForUrl)
                            }.getOrDefault("")
                            JellyfinConfig(
                                enabled = stCfg.jellyfinEnabled && cleanJfUrl.isNotEmpty() && stCfg.jellyfinAccessToken.isNotBlank() && stCfg.jellyfinUserId.isNotBlank(),
                                serverUrl = cleanJfUrl,
                                serverName = stCfg.jellyfinServerName.trim(),
                                serverId = stCfg.jellyfinServerId.trim(),
                                userId = stCfg.jellyfinUserId.trim(),
                                username = stCfg.jellyfinUsername.trim(),
                                accessToken = stCfg.jellyfinAccessToken.trim(),
                                deviceId = previousJellyfin.deviceId.ifBlank { JellyfinClient.generateDeviceId() },
                                maxStreamingBitrateBps = restoredJfBitrate,
                            )
                        }
                        !payload.includesCredentials && payload.schemaVersion >= 7 && previousJellyfin.isConfigured &&
                            previousJellyfin.maxStreamingBitrateBps != restoredJfBitrate -> {
                            previousJellyfin.copy(maxStreamingBitrateBps = restoredJfBitrate)
                        }
                        else -> null
                    }
                    val shouldUpdateSmb = payload.schemaVersion >= 4 &&
                        (stCfg.smbEnabled || stCfg.smbHost.isNotBlank() || stCfg.smbShare.isNotBlank())
                    val nextSmb = if (shouldUpdateSmb) {
                        val cleanHost = stCfg.smbHost.trim()
                        val cleanShare = SmbRecordingStorage.sanitizeShareName(stCfg.smbShare).orEmpty()
                        val cleanSubdir = SmbRecordingStorage.sanitizeSubdir(stCfg.smbSubdir)?.ifEmpty { "Dialbird" } ?: "Dialbird"
                        val sameTarget = previousSmb.host.equals(cleanHost, ignoreCase = true) &&
                            previousSmb.share.equals(cleanShare, ignoreCase = true)
                        val preserveSanitizedSecurity = !payload.includesCredentials && sameTarget && previousSmb.password.isNotEmpty()
                        SmbDvrConfig(
                            enabled = if (preserveSanitizedSecurity) previousSmb.enabled else (stCfg.smbEnabled && cleanHost.isNotEmpty() && cleanShare.isNotEmpty()),
                            host = cleanHost,
                            share = cleanShare,
                            subdir = cleanSubdir,
                            username = when {
                                payload.includesCredentials -> stCfg.smbUsername.trim()
                                sameTarget -> previousSmb.username
                                else -> ""
                            },
                            password = when {
                                payload.includesCredentials -> stCfg.smbPassword
                                sameTarget -> previousSmb.password
                                else -> ""
                            },
                            domain = if (preserveSanitizedSecurity) previousSmb.domain else stCfg.smbDomain.trim(),
                            allowUnencryptedSmb2Fallback = if (preserveSanitizedSecurity) previousSmb.allowUnencryptedSmb2Fallback else stCfg.smbAllowUnencryptedSmb2Fallback,
                        )
                    } else null

                    val previousExtensions = store.secretStore.readBackupExtensions()
                    val nextExtensions = if (payload.favoriteFolders.isNotEmpty() ||
                        payload.vodCollections.isNotEmpty() || payload.networkRelay != null
                    ) {
                        val old = BackupExtensions.read(previousExtensions)
                        Json.encodeToString(
                            BackupExtensions(
                                favoriteFolders = old.favoriteFolders + payload.favoriteFolders,
                                vodCollections = old.vodCollections + payload.vodCollections,
                                // A redacted export cannot overwrite an existing authenticated relay.
                                networkRelay = if (payload.includesCredentials) payload.networkRelay ?: old.networkRelay
                                    else old.networkRelay ?: payload.networkRelay,
                            ),
                        ).also { require(it.encodeToByteArray().size <= ConfigBackupCodec.MAX_BACKUP_BYTES) }
                    } else null

                    preparedCommit = {
                        check(!store.uiStateHolder.value.isMutationRestricted) { store.str(VmStringKey.PARENTAL_ACCESS_REQUIRED) }
                        var restoredFavCount = 0
                        var restoredJfCredGen = -1L
                        val updatedExtraHosts: Map<String, String>
                        val plexIdentityChanged = nextPlex != null && !isSamePlexIdentity(previousPlex, nextPlex)
                        val retiredPlexPlayback = if (nextPlex != null) {
                            withContext(store.mainImmediate) { store.plexController.retireActivePlayback(previousPlex) }
                        } else {
                            null
                        }
                        var validatedPersonalization: ValidatedRestorePersonalization = initialPersonalization
                        try {
                            // Parental controls can lock during the main-thread hop above.
                            check(!store.uiStateHolder.value.isMutationRestricted) { store.str(VmStringKey.PARENTAL_ACCESS_REQUIRED) }
                            // Re-validate store health and merged household caps after the main-thread hop
                            // and strictly BEFORE writing any secrets or Room rows (S01, S02).
                            validatedPersonalization = preflightValidateRestorePersonalization(payload, restoreNowMs)
                            store.secretStore.setSecretsBatch(replacements)
                            if (extraEpgReplacements.isNotEmpty()) store.secretStore.setExtraEpgUrlsBatch(extraEpgReplacements)
                            if (nextSmb != null) store.smbSecretStore.setSmbDvrConfig(nextSmb)
                            if (nextJellyfin != null) store.jellyfinSecretStore.setJellyfinConfig(nextJellyfin)
                            if (nextPlex != null) store.plexSecretStore.setPlexConfig(nextPlex)
                            if (nextTmdb != null) store.tmdbSecretStore.setTmdbConfig(nextTmdb)
                            if (nextUserSync != null) store.userSyncSecretStore.setUserSyncConfig(nextUserSync)
                            if (nextExtensions != null) store.secretStore.writeBackupExtensions(nextExtensions)
                            restoredFavCount = store.db.runInWriteTransaction {
                                restoreDatabaseRows(payload, existingExtraUrls, preserveMetaAndValidatorsIds)
                            }
                            databaseCommitted = true
                            // Restored rows can enable or disable an extra guide that already has programmes.
                            if (payload.extraEpgSources.isNotEmpty()) SyncRepository.invalidateGuideProjection()
                            if (nextJellyfin != null) {
                                restoredJfCredGen = store.jellyfin.jellyfinCredentialGen.incrementAndGet()
                                store.jellyfin.jellyfinSessionGen.incrementAndGet()
                                store.jellyfin.jellyfinAuthAttemptGen.incrementAndGet()
                            }
                            updatedExtraHosts = store.sync.buildExtraEpgDisplayHosts()
                            if (nextPlex != null) store.plexController.onRestoredAccountSaved(plexIdentityChanged)
                        } catch (failure: Exception) {
                            retiredPlexPlayback?.let(store.plexController::releaseRetiredPlayback)
                            if (nextExtensions != null) {
                                runCatching { store.secretStore.writeBackupExtensions(previousExtensions) }
                                    .onFailure { failure.addSuppressed(it) }
                            }
                            if (failure is CancellationException) throw failure
                            if (rawSecretSnapshotBefore.isNotEmpty()) {
                                runCatching { store.secretStore.restoreRawSecretSnapshot(rawSecretSnapshotBefore) }.onFailure { failure.addSuppressed(it) }
                            } else {
                                for ((id, prevSec) in previousParsedSecrets) {
                                    runCatching {
                                        if (prevSec != null) store.secretStore.setSecrets(id, prevSec) else store.secretStore.deleteSecrets(id)
                                    }.onFailure { failure.addSuppressed(it) }
                                }
                            }
                            if (previousExtraExisting.isNotEmpty()) {
                                runCatching { store.secretStore.setExtraEpgUrlsBatch(previousExtraExisting) }.onFailure { failure.addSuppressed(it) }
                            }
                            for (newExtraKey in newlyAddedExtraKeys) {
                                runCatching { store.secretStore.deleteExtraEpgUrl(newExtraKey) }.onFailure { failure.addSuppressed(it) }
                            }
                            if (nextSmb != null) runCatching { store.smbSecretStore.setSmbDvrConfig(previousSmb) }.onFailure { failure.addSuppressed(it) }
                            if (nextJellyfin != null) runCatching { store.jellyfinSecretStore.setJellyfinConfig(previousJellyfin) }.onFailure { failure.addSuppressed(it) }
                            if (nextPlex != null) runCatching { store.plexSecretStore.setPlexConfig(previousPlex) }.onFailure { failure.addSuppressed(it) }
                            if (nextTmdb != null) runCatching { store.tmdbSecretStore.setTmdbConfig(previousTmdb) }.onFailure { failure.addSuppressed(it) }
                            if (nextUserSync != null) runCatching { store.userSyncSecretStore.setUserSyncConfig(previousUserSync) }.onFailure { failure.addSuppressed(it) }
                            store.refreshActiveConfiguredSecretsInternal()
                            throw failure
                        }
                        store.refreshActiveConfiguredSecretsInternal()
                        store.storePlatform.clearStartupCatalogCache()
                        val st = payload.settings
                        val curState = store.uiStateHolder.value
                        val sanitizedUa = StreamUrlResolver.sanitizeHeaderValue(st.defaultUserAgent)
                        val safeUa = if (sanitizedUa.isBlank()) {
                            StreamUrlResolver.DEFAULT_USER_AGENT
                        } else {
                            UserAgentPresets.normalizeUpgradedUserAgent(sanitizedUa)
                        }
                        val safeCap = st.multiViewDecoderCap.coerceIn(1, 4)
                        val safeRefresh = BackgroundSyncPolicy.clampIntervalHours(st.epgRefreshIntervalHours)
                        val safeScope = BackgroundSyncScope.fromString(st.bgSyncScope)
                        val safeAfrMode = AfrMode.fromString(st.afrMode)
                        val safeAfrDelay = st.afrSwitchDelayMs.coerceIn(0, 3000)
                        val safeBuf = LiveBufferProfile.fromString(st.liveBufferProfile)
                        val safeAudio = AudioOutputMode.fromString(st.audioOutputMode)
                        val safeVideo = VideoDecoderMode.fromString(st.videoDecoderMode)
                        val safeAbr = AbrPolicy.fromString(st.abrPolicy)
                        val safeAudioOffset = st.audioSyncOffsetMs.coerceIn(-1000, 1000)
                        val safeThemeMode = if (st.themeMode.isNotBlank()) AppThemeMode.fromPref(st.themeMode, isTvDefault = curState.isTvDevice) else curState.themeMode
                        val safeLightStart = if (st.themeMode.isNotBlank()) st.themeLightStartMin.coerceIn(0, 1439) else curState.themeLightStartMin
                        val safeDarkStart = if (st.themeMode.isNotBlank()) st.themeDarkStartMin.coerceIn(0, 1439) else curState.themeDarkStartMin
                        val safePrePad = if (payload.schemaVersion >= 4) DvrPaddingPolicy.clampPre(st.dvrPrePaddingMin) else curState.dvrPrePaddingMin
                        val safePostPad = if (payload.schemaVersion >= 4) DvrPaddingPolicy.clampPost(st.dvrPostPaddingMin) else curState.dvrPostPaddingMin
                        val safeTimeshift = if (payload.schemaVersion >= 4) LiveTimeshiftPolicy.clamp(st.liveTimeshiftSec) else curState.liveTimeshiftSec
                        val safeBgAudio = if (payload.schemaVersion >= 4) st.bgAudioEnabled else curState.bgAudioEnabled
                        // P1-11: Never restore biometricParentalEnabled=true from a backup without local hardware enrollment.
                        val safeBio = false
                        val shouldClearBiometricKey = curState.biometricParentalEnabled
                        val safeKeys = if (payload.schemaVersion >= 4) st.remoteKeyBindings else curState.remoteKeyBindings
                        val safeCaps = if (payload.schemaVersion >= 4) st.captionStyle.normalized() else curState.captionStyle
                        val safeSkipMode = if (payload.schemaVersion >= 5) CommercialSkipMode.fromString(st.commercialSkipMode) else curState.commercialSkipMode
                        val safeSkipJump = if (payload.schemaVersion >= 5) CommercialSkipPolicy.clampJumpSec(st.commercialJumpSec) else curState.commercialJumpSec
                        val safeStrictHttps = st.strictHttpsCredentials ?: curState.strictHttpsCredentials
                        val safeAllowedCountries = if (payload.schemaVersion >= 6) CountryChannelFilter.normalizeAllowedSet(st.allowedCountries) else curState.allowedCountries
                        val safeIncludeUntagged = if (payload.schemaVersion >= 6) st.countryFilterIncludeUntagged else curState.countryFilterIncludeUntagged
                        val safeCountryFilterMode = if (payload.schemaVersion >= 6) CountryFilterMode.fromString(st.countryFilterMode) else curState.countryFilterMode
                        val safeTitleOptEnabled = if (payload.schemaVersion >= 6) st.titleOptimizerEnabled else curState.titleOptimizerEnabled
                        val safeTitleOptStripCountry = if (payload.schemaVersion >= 6) st.titleOptimizerStripCountryPrefixes else curState.titleOptimizerStripCountryPrefixes
                        val safeTitleOptWords = if (payload.schemaVersion >= 6) {
                            st.titleOptimizerWords?.let(TitleOptimizer::normalizeWords) ?: TitleOptimizer.DEFAULT_WORDS
                        } else curState.titleOptimizerWords
                        val safeMultiViewSmartScaling = if (payload.schemaVersion >= 7) st.multiViewSmartScaling else curState.multiViewSmartScaling
                        val safeIptvVodEnabled = if (payload.schemaVersion >= 7) st.iptvVodEnabled else curState.iptvVodEnabled
                        val safeAutoPreviewInGuide = if (payload.schemaVersion >= 7) st.autoPreviewInGuide else curState.autoPreviewInGuide
                        val safeAfrScope = if (payload.schemaVersion >= 7) AfrScope.fromString(st.afrScope) else curState.afrScope
                        val safeLoudnessMode = if (payload.schemaVersion >= 7) BroadcastLoudnessMode.fromString(st.broadcastLoudnessMode) else curState.broadcastLoudnessMode
                        val safeAutoPlayNextEpisode = if (payload.schemaVersion >= 7) st.autoPlayNextEpisode else curState.autoPlayNextEpisode
                        val safeVodAudioLang = if (payload.schemaVersion >= 7) VodTrackMatcher.normalizeLanguageCode(st.preferredVodAudioLang) else curState.preferredVodAudioLang
                        val safeVodSubLang = if (payload.schemaVersion >= 7) VodTrackMatcher.normalizeLanguageCode(st.preferredVodSubtitleLang) else curState.preferredVodSubtitleLang
                        val safeJellyfinSkipMode = JellyfinSkipSegmentMode.entries.firstOrNull {
                            it.name.equals(st.jellyfinSkipMode.trim(), ignoreCase = true)
                        } ?: curState.jellyfinSkipMode
                        // P1-20: Restore all 11 previously missing playback/Plex/guide/relock/IntroDB settings.
                        val safeAudioGain = if (payload.schemaVersion >= 7) {
                            PlaybackConstants.clampAudioGainPercent(st.audioGainPercent)
                        } else curState.audioGainPercent
                        val safeEnginePref = if (payload.schemaVersion >= 7) {
                            PlaybackEnginePreference.fromString(st.playbackEnginePreference)
                        } else curState.playbackEnginePreference
                        val safeDoviMode = if (payload.schemaVersion >= 7) {
                            DoviProfile7Mode.fromString(st.doviProfile7Mode)
                        } else curState.doviProfile7Mode
                        val safePgsHdr = if (payload.schemaVersion >= 7) {
                            st.pgsHdrBrightnessPercent.coerceIn(
                                PlayerEngineConfig.MIN_PGS_HDR_BRIGHTNESS_PERCENT,
                                PlayerEngineConfig.MAX_PGS_HDR_BRIGHTNESS_PERCENT,
                            )
                        } else curState.pgsHdrBrightnessPercent
                        val safeUseLibass = if (payload.schemaVersion >= 7) st.useLibassForAss else curState.useLibassForAss
                        val safeForceTrueHd = if (payload.schemaVersion >= 7) st.forceTrueHdPassthrough else curState.forceTrueHdPassthrough
                        val safePlexPassthrough = st.plexAudioPassthroughCodecs
                            ?.mapNotNull { PlexAudioPassthroughCodec.fromStringOrNull(it) }
                            ?.toSet()
                            ?: curState.plexAudioPassthroughCodecs
                        val safePlexSubtitlePolicy = if (payload.schemaVersion >= 7) {
                            PlexSubtitlePolicy.fromString(st.plexSubtitlePolicy)
                        } else curState.plexSubtitlePolicy
                        val safeIntroDbEnabled = if (payload.schemaVersion >= 7) st.introDbEnabled else curState.introDbEnabled
                        val safeParentalIdleRelockMin = st.parentalIdleRelockMinutes
                            ?.let(ParentalIdleRelockPolicy::clamp)
                            ?: curState.parentalIdleRelockMinutes
                        val safeTvGuideGridMode = st.tvGuideGridMode ?: curState.tvGuideGridMode

                        val onboardingDone = st.onboardingCompleted || payload.sources.isNotEmpty()
                        val plexCfgAfterRestore = nextPlex ?: previousPlex
                        val hasDbSourcesAfterRestore = runSuspendCatching { store.db.playlistSourceDao().getAll().isNotEmpty() }.getOrDefault(false)
                        val hasDbDvrAfterRestore = runSuspendCatching {
                            store.db.recordingDao().getAll().isNotEmpty() || store.db.autoDvrRuleDao().getAll().isNotEmpty()
                        }.getOrDefault(false)
                        val (effectiveRestoredModules, restoredModulesConfigured) = ModuleGatingPolicy.resolveModulesForUpgradeOrRestore(
                            prefs = store.prefs,
                            currentModules = curState.enabledModules,
                            modulesAlreadyConfigured = curState.modulesConfigured,
                            signals = ModuleUpgradeSignals(
                                onboardingCompleted = onboardingDone,
                                hasIptvSources = payload.sources.isNotEmpty() || hasDbSourcesAfterRestore,
                                hasDvrData = payload.autoDvrRules.isNotEmpty() ||
                                    (nextSmb?.enabled == true) ||
                                    hasDbDvrAfterRestore,
                                hasMyTeams = payload.myTeams.isNotEmpty(),
                                iptvVodConfigured = safeIptvVodEnabled,
                                plexConfigured = !curState.modulesConfigured && plexCfgAfterRestore.isConfigured,
                                jellyfinConfigured = nextJellyfin?.isConfigured
                                    ?: (!curState.modulesConfigured && previousJellyfin.isConfigured),
                                explicitModulesOverride = st.enabledModules?.ensureValidSelection(),
                                isPreToggleBackupRestore = st.enabledModules == null,
                            ),
                        )
                        val prevModulesBeforeRestore = curState.enabledModules

                        val restoredOffsets = buildMap {
                            putAll(curState.sourceCatchupOffsets)
                            for (src in payload.sources) {
                                val clampedOff = src.catchupOffsetMinutes.coerceIn(-720, 720)
                                if (clampedOff == 0) remove(src.id) else put(src.id, clampedOff)
                            }
                        }
                        val restoredFilters = store.sync.readSourceFilters().toMutableMap()
                        for (src in payload.sources) {
                            val filter = restoredSourceFilter(src) ?: continue
                            if (filter.isEmpty()) restoredFilters.remove(src.id) else restoredFilters[src.id] = filter
                        }
                        val encodedFilters = if (restoredFilters.isEmpty()) null else store.prefJson.encodeToString<Map<String, String>>(restoredFilters)
                        val encodedKeys = store.prefJson.encodeToString(safeKeys)
                        val encodedCaps = store.prefJson.encodeToString(safeCaps)
                        val encodedTitleWords = if (safeTitleOptWords == TitleOptimizer.DEFAULT_WORDS) null else store.prefJson.encodeToString(safeTitleOptWords)
                        val encodedOffsets = if (restoredOffsets.isEmpty()) null else store.prefJson.encodeToString(restoredOffsets)
                        val allowedCountriesCopy = HashSet(safeAllowedCountries)
                        val restoredMarkets = SportsSelectionSanitizer.sanitizeImported(
                            selectedRegions = st.selectedRegions,
                            selectedMetros = st.selectedMetros,
                            enabledLeagues = st.enabledLeagues,
                            availableMetros = curState.availableMetros,
                            availableLeagues = curState.availableLeagues,
                        )
                        val regionsCopy = restoredMarkets.selectedRegions.toHashSet()
                        val metrosCopy = restoredMarkets.selectedMetros.toHashSet()
                        val leaguesCopy = restoredMarkets.enabledLeagues?.toHashSet()
                        val stagedPrefs = RestorePreferences(store.prefs)
                        stagedPrefs.edit {
                            putBoolean("use_device_local_timezone", st.useDeviceLocalTimezone)
                            putString("manual_timezone_id", st.manualTimezoneId.trim())
                            putBoolean("use_24h_time", st.use24HourTime)
                            putBoolean("auto_resume_last_channel", st.autoResumeLastChannel)
                            putString("default_user_agent", safeUa)
                            putInt("mv_decoder_cap", safeCap)
                            putBoolean(SyncPreferenceKeys.PREF_BG_SYNC_ENABLED, st.bgSyncEnabled)
                            putString(SyncPreferenceKeys.PREF_BG_SYNC_SCOPE, safeScope.name)
                            putBoolean("sync_on_launch", st.syncOnLaunch)
                            putBoolean(StartupCatalogCache.PREF_ENABLED, st.startupCatalogCacheEnabled)
                            putBoolean("sync_on_metered", st.syncOnMetered)
                            putInt("epg_refresh_hours", safeRefresh)
                            putBoolean("show_unhealthy_feeds", st.showUnhealthyFeeds)
                            putString("afr_mode", safeAfrMode.name)
                            putInt("afr_switch_delay_ms", safeAfrDelay)
                            putString("live_buffer_profile", safeBuf.name)
                            putString("audio_output_mode", safeAudio.name)
                            putString("video_decoder_mode", safeVideo.name)
                            putString("abr_policy", safeAbr.name)
                            putBoolean("tunneled_playback", st.tunneledPlayback)
                            putInt("audio_sync_offset_ms", safeAudioOffset)
                            putBoolean("stereo_downmix", st.stereoDownmix)
                            putBoolean("preview_in_guide", st.previewInGuide)
                            putBoolean("show_corner_clock", st.showCornerClock)
                            putBoolean("invert_ch_up_down", st.invertChannelUpDown)
                            putString("theme_mode", safeThemeMode.prefValue)
                            putInt("theme_light_start_min", safeLightStart)
                            putInt("theme_dark_start_min", safeDarkStart)
                            putInt("dvr_pre_padding_min", safePrePad)
                            putInt("dvr_post_padding_min", safePostPad)
                            putInt("live_timeshift_sec", safeTimeshift)
                            putBoolean("bg_audio_enabled", safeBgAudio)
                            putBoolean("biometric_parental_enabled", safeBio)
                            putString("remote_key_bindings_json", encodedKeys)
                            putString("caption_style_json", encodedCaps)
                            putString("commercial_skip_mode", safeSkipMode.name)
                            putInt("commercial_jump_sec", safeSkipJump)
                            putBoolean(StreamUrlResolver.PREF_STRICT_HTTPS_CREDENTIALS, safeStrictHttps)
                            putStringSet("allowed_countries", allowedCountriesCopy)
                            putBoolean("country_filter_include_untagged", safeIncludeUntagged)
                            putString("country_filter_mode", safeCountryFilterMode.name)
                            putBoolean("title_optimizer_enabled", safeTitleOptEnabled)
                            putBoolean("title_optimizer_strip_country", safeTitleOptStripCountry)
                            putBoolean("mv_smart_scaling", safeMultiViewSmartScaling)
                            putBoolean("iptv_vod_enabled", safeIptvVodEnabled)
                            putBoolean("auto_preview_in_guide", safeAutoPreviewInGuide)
                            putString("afr_scope", safeAfrScope.name)
                            putString("broadcast_loudness_mode", safeLoudnessMode.name)
                            putBoolean("auto_play_next_episode", safeAutoPlayNextEpisode)
                            putString("preferred_vod_audio_lang", safeVodAudioLang)
                            putString("preferred_vod_subtitle_lang", safeVodSubLang)
                            putString("jellyfin_skip_mode", safeJellyfinSkipMode.name)
                            putInt("audio_gain_percent", safeAudioGain)
                            putString("playback_engine_preference", safeEnginePref.name)
                            putString("dovi_profile7_mode", safeDoviMode.name)
                            putInt("pgs_hdr_brightness_percent", safePgsHdr)
                            putBoolean("use_libass_for_ass", safeUseLibass)
                            putBoolean("force_truehd_passthrough", safeForceTrueHd)
                            if (st.plexAudioPassthroughCodecs != null) {
                                putStringSet("plex_audio_passthrough_codecs", safePlexPassthrough.mapTo(HashSet()) { it.name })
                            }
                            putString("plex_subtitle_policy", safePlexSubtitlePolicy.name)
                            putBoolean("introdb_enabled", safeIntroDbEnabled)
                            putInt(ParentalIdleRelockPolicy.PREF_KEY, safeParentalIdleRelockMin)
                            putBoolean("tv_guide_grid_mode", safeTvGuideGridMode)
                            if (encodedTitleWords == null) remove("title_optimizer_words_json")
                            else putString("title_optimizer_words_json", encodedTitleWords)
                            putStringSet("selected_regions", regionsCopy)
                            putStringSet("selected_metros", metrosCopy)
                            // An empty/absent league list (older or desktop backups) means "default to all leagues",
                            // never "no leagues": persisting an empty set would disable every league permanently.
                            if (leaguesCopy == null) remove("enabled_leagues") else putStringSet("enabled_leagues", leaguesCopy)
                            putBoolean("onboarding_completed", onboardingDone)
                            if (encodedOffsets == null) remove("source_catchup_offsets_json")
                            else putString("source_catchup_offsets_json", encodedOffsets)
                            if (encodedFilters == null) remove(SyncRepository.PREF_SOURCE_FILTER_DSL_JSON)
                            else putString(SyncRepository.PREF_SOURCE_FILTER_DSL_JSON, encodedFilters)
                        }
                        // P1-20: Fall back to BackupPlaybackSettings's 7 UX fields when payload.uxSettings is absent.
                        val uxToRestore = payload.uxSettings?.normalized()
                            ?: if (payload.schemaVersion >= 7) {
                                SyncedUxSettings(
                                    showFormatBadges = st.showFormatBadges,
                                    subUseMargins = st.subUseMargins,
                                    simpleTvMode = st.simpleTvMode,
                                    rewindOnResumeSec = st.rewindOnResumeSec,
                                    watchedThresholdPercent = st.watchedThresholdPercent,
                                    dohEnabled = st.dohEnabled,
                                    dohProvider = st.dohProvider,
                                ).normalized()
                            } else null
                        uxToRestore?.let { ux ->
                            UxPreferencesStore.writeUxSettings(stagedPrefs, ux, restoreNowMs)
                        }
                        validatedPersonalization.mergedWatchlist?.let { mergedWatchlist ->
                            UxPreferencesStore.replaceVodWatchlistAll(stagedPrefs, mergedWatchlist)
                        }
                        validatedPersonalization.mergedFollowed?.let { mergedFollowed ->
                            UxPreferencesStore.replaceFollowedProgrammesAll(stagedPrefs, mergedFollowed)
                        }
                        // M28: Restore manual channel groupings, saved guide searches, and score-alert settings.
                        for ((rawPid, links) in payload.channelGroupings) {
                            val pid = rawPid.trim()
                            if (pid.isEmpty()) continue
                            ChannelGrouping.fromLinksOrNull(links)?.save(stagedPrefs, pid)
                        }
                        val restoreGuideSearchJson = Json { ignoreUnknownKeys = true; coerceInputValues = true }
                        for ((rawPid, searches) in payload.guideSearches) {
                            val pid = rawPid.trim()
                            if (pid.isEmpty()) continue
                            val cleaned = searches.map { s ->
                                SavedGuideSearch(
                                    name = s.name.trim(),
                                    query = s.query.trim(),
                                    category = s.category.trim(),
                                    time = runCatching { GuideSearchTime.valueOf(s.time.trim()) }
                                        .getOrDefault(GuideSearchTime.ANY),
                                    excludeRecorded = s.excludeRecorded,
                                )
                            }.filter { it.valid() }
                                .distinctBy { it.name.trim().lowercase() }
                                .take(SavedGuideSearches.MAX_COUNT)
                            stagedPrefs.edit() {
                                if (cleaned.isEmpty()) remove("guide_searches_v1_$pid")
                                else putString("guide_searches_v1_$pid", restoreGuideSearchJson.encodeToString(cleaned))
                            }
                        }
                        payload.scoreAlertsEnabled?.let { enabled ->
                            stagedPrefs.edit() { putBoolean("score_alerts_enabled", enabled) }
                        }
                        payload.scoreAlertsSpoilerSafe?.let { spoilerSafe ->
                            stagedPrefs.edit() { putBoolean("score_alerts_spoiler_safe", spoilerSafe) }
                        }
                        if (restoredModulesConfigured) {
                            ModuleGatingPolicy.persistModules(stagedPrefs, effectiveRestoredModules, configured = true)
                        }
                        check(stagedPrefs.persist())
                        store.storePlatform.syncStrictHttpsPref(safeStrictHttps)
                        payload.scoreAlertsEnabled?.let { store.resolvedSportsPrefs.putScoreAlertsEnabled(it) }
                        payload.scoreAlertsSpoilerSafe?.let { store.resolvedSportsPrefs.putScoreAlertsSpoilerSafe(it) }
                        if (payload.profiles.isNotEmpty()) {
                            shouldReloadProfilesAfterCommit = true
                        }
                        if (nextUserSync != null) {
                            shouldReinitUserSyncAfterCommit = true
                        }
                        postCommit = PostCommitReconcile(
                            st = st,
                            safeUa = safeUa,
                            safeCap = safeCap,
                            safeRefresh = safeRefresh,
                            safeScope = safeScope,
                            safeAfrMode = safeAfrMode,
                            safeAfrDelay = safeAfrDelay,
                            safeBuf = safeBuf,
                            safeAudio = safeAudio,
                            safeVideo = safeVideo,
                            safeAbr = safeAbr,
                            safeAudioOffset = safeAudioOffset,
                            safeThemeMode = safeThemeMode,
                            safeLightStart = safeLightStart,
                            safeDarkStart = safeDarkStart,
                            safePrePad = safePrePad,
                            safePostPad = safePostPad,
                            safeTimeshift = safeTimeshift,
                            safeBgAudio = safeBgAudio,
                            safeBio = safeBio,
                            shouldClearBiometricKey = shouldClearBiometricKey,
                            safeKeys = safeKeys,
                            safeCaps = safeCaps,
                            safeSkipMode = safeSkipMode,
                            safeSkipJump = safeSkipJump,
                            safeStrictHttps = safeStrictHttps,
                            safeAllowedCountries = safeAllowedCountries,
                            safeIncludeUntagged = safeIncludeUntagged,
                            safeCountryFilterMode = safeCountryFilterMode,
                            safeTitleOptEnabled = safeTitleOptEnabled,
                            safeTitleOptStripCountry = safeTitleOptStripCountry,
                            safeTitleOptWords = safeTitleOptWords,
                            safeMultiViewSmartScaling = safeMultiViewSmartScaling,
                            safeAutoPreviewInGuide = safeAutoPreviewInGuide,
                            safeAfrScope = safeAfrScope,
                            safeLoudnessMode = safeLoudnessMode,
                            safeAutoPlayNextEpisode = safeAutoPlayNextEpisode,
                            safeVodAudioLang = safeVodAudioLang,
                            safeVodSubLang = safeVodSubLang,
                            safeJellyfinSkipMode = safeJellyfinSkipMode,
                            safeAudioGain = safeAudioGain,
                            safeEnginePref = safeEnginePref,
                            safeDoviMode = safeDoviMode,
                            safePgsHdr = safePgsHdr,
                            safeUseLibass = safeUseLibass,
                            safeForceTrueHd = safeForceTrueHd,
                            safePlexPassthrough = safePlexPassthrough,
                            safePlexSubtitlePolicy = safePlexSubtitlePolicy,
                            safeIntroDbEnabled = safeIntroDbEnabled,
                            safeParentalIdleRelockMin = safeParentalIdleRelockMin,
                            safeTvGuideGridMode = safeTvGuideGridMode,
                            onboardingDone = onboardingDone,
                            effectiveRestoredModules = effectiveRestoredModules,
                            restoredModulesConfigured = restoredModulesConfigured,
                            prevModulesBeforeRestore = prevModulesBeforeRestore,
                            restoredOffsets = restoredOffsets,
                            restoredMarkets = restoredMarkets,
                            restoredSmbConfig = nextSmb,
                            restoredJellyfinConfig = nextJellyfin,
                            restoredJfCredGen = restoredJfCredGen,
                            previousJellyfinForStop = previousJellyfin,
                            nextPlex = nextPlex,
                            plexIdentityChanged = plexIdentityChanged,
                            retiredPlexPlayback = retiredPlexPlayback,
                            nextTmdb = nextTmdb,
                            updatedExtraHosts = updatedExtraHosts,
                            prevAppLanguageTag = curState.appLanguageTag,
                            restoredFavoriteCount = restoredFavCount,
                            restoredScoreAlertsEnabled = payload.scoreAlertsEnabled,
                            restoredScoreAlertsSpoilerSafe = payload.scoreAlertsSpoilerSafe,
                        )
                    }
                },
                commitUnderLocks = {
                    try {
                        preparedCommit?.invoke()
                    } catch (failure: Exception) {
                        if (failure is CancellationException || !databaseCommitted) throw failure
                        failBackupValidation(store.str(VmStringKey.ERR_BACKUP_PARTIAL_RESTORE), failure)
                    }
                },
            )
        }

        // P1-11: BOTH configMutex and SyncRepository.globalSyncMutex are now released before main-thread
        // UI/player/module/locale reconciliation runs — preventing deadlock/re-entrancy lock inversion.
        val rc = postCommit
        if (rc != null) {
            if (rc.nextTmdb != null) store.uxPersonalization.refreshTmdbConfiguration()
            if (rc.shouldClearBiometricKey) {
                withContext(store.ioDispatcher) {
                    runCatching { store.storePlatform.deleteBiometricKey() }
                }
            }
            withContext(store.mainImmediate) {
                store.playbackEngine.updateAudioSyncOffsetMs(rc.safeAudioOffset)
                store.playbackEngine.updateCaptionOffsetMs(rc.safeCaps.offsetMs)
                store.playbackEngine.updateBroadcastLoudnessMode(rc.safeLoudnessMode)
                if (rc.restoredJellyfinConfig != null && store.jellyfin.jellyfinCredentialGen.get() == rc.restoredJfCredGen) {
                    val prevCastJf = store.castBridge.activeCastTarget as? ActivePlaybackTarget.JellyfinItemTarget
                    val prevLocalJf = store.activeTarget as? ActivePlaybackTarget.JellyfinItemTarget
                    val prevJfTarget = prevCastJf ?: prevLocalJf
                    val observedJfPosMs = if (prevCastJf != null) {
                        store.castBridge.castProgress.value.positionMs.coerceAtLeast(0L)
                    } else {
                        (if (store.playbackEngine.hasSlot(0)) store.slot0HandleInternal().currentPositionMs() else null)?.takeIf { it >= 0L }
                            ?: store.jellyfin.jellyfinBackgroundResumePosMs.takeIf { it > 0L }
                            ?: 0L
                    }
                    val prevJfPosMs = prevJfTarget?.let {
                        store.jellyfin.resolveSafeReportPositionMs(it.plan.playSessionId, observedJfPosMs)
                    } ?: observedJfPosMs
                    store.jellyfinLiveTuner.closeAll()
                    val oldJfClient = store.jellyfin.swapClientForRestore()
                    store.castBridge.stopCastPlaybackIfMatches { it is ActivePlaybackTarget.JellyfinItemTarget }
                    if (store.uiStateHolder.value.singlePlayer.isSinglePlayerOpen && store.activeTarget is ActivePlaybackTarget.JellyfinItemTarget) {
                        store.closeSinglePlayer()
                    }
                    if (oldJfClient != null && prevJfTarget != null && prevJfTarget.plan.playSessionId.isNotBlank() &&
                        rc.previousJellyfinForStop.isConfigured
                    ) {
                        store.jellyfin.reportStoppedForRestore(
                            oldJfClient = oldJfClient,
                            previousJellyfinForStop = rc.previousJellyfinForStop,
                            prevJfTarget = prevJfTarget,
                            prevJfPosMs = prevJfPosMs,
                            devName = store.jellyfin.jellyfinDeviceName(),
                        )
                    } else {
                        oldJfClient?.clearCache()
                    }
                    store.storePlatform.shutdownJellyfinImageLoader()
                    if (rc.effectiveRestoredModules.jellyfin) {
                        rc.restoredJellyfinConfig
                            .takeIf { rc.restoredJfCredGen >= 0L && store.jellyfin.jellyfinCredentialGen.get() == rc.restoredJfCredGen }
                            ?.let(store.jellyfin::syncJellyfinArtworkAuth)
                    } else {
                        store.resolvedJellyfinPlatform.clearJellyfinArtworkAuth()
                    }
                }
                rc.retiredPlexPlayback?.let { store.plexController.adoptRestoredAccount(it, rc.plexIdentityChanged) }
                if (rc.nextPlex != null || !rc.effectiveRestoredModules.plex) {
                    store.castBridge.stopCastPlaybackIfMatches { it is ActivePlaybackTarget.PlexItemTarget }
                    if (store.uiStateHolder.value.singlePlayer.isSinglePlayerOpen && store.activeTarget is ActivePlaybackTarget.PlexItemTarget) {
                        store.closeSinglePlayer()
                    }
                    store.resolvedPlexPlatform.clearPlexArtworkAuth()
                }
                // The caches are keyed by source ID, which a restore can point at another provider.
                for (source in payload.sources) store.vod.clearSourceCache(source.id)
                store.uiStateHolder.update {
                    it.copy(
                        useDeviceLocalTimezone = rc.st.useDeviceLocalTimezone,
                        manualTimezoneId = rc.st.manualTimezoneId.trim(),
                        use24HourTime = rc.st.use24HourTime,
                        autoResumeLastChannel = rc.st.autoResumeLastChannel,
                        defaultUserAgent = rc.safeUa,
                        multiViewDecoderCap = rc.safeCap,
                        bgSyncEnabled = rc.st.bgSyncEnabled,
                        bgSyncScope = rc.safeScope,
                        syncOnLaunch = rc.st.syncOnLaunch,
                        startupCatalogCacheEnabled = rc.st.startupCatalogCacheEnabled,
                        startupCacheStats = StartupCacheStats(),
                        syncOnMetered = rc.st.syncOnMetered,
                        epgRefreshIntervalHours = rc.safeRefresh,
                        showUnhealthyFeeds = rc.st.showUnhealthyFeeds,
                        afrMode = rc.safeAfrMode,
                        afrSwitchDelayMs = rc.safeAfrDelay,
                        liveBufferProfile = rc.safeBuf,
                        audioOutputMode = rc.safeAudio,
                        videoDecoderMode = rc.safeVideo,
                        abrPolicy = rc.safeAbr,
                        tunneledPlayback = rc.st.tunneledPlayback,
                        audioSyncOffsetMs = rc.safeAudioOffset,
                        stereoDownmix = rc.st.stereoDownmix,
                        previewInGuide = rc.st.previewInGuide,
                        showCornerClock = rc.st.showCornerClock,
                        invertChannelUpDown = rc.st.invertChannelUpDown,
                        themeMode = rc.safeThemeMode,
                        themeLightStartMin = rc.safeLightStart,
                        themeDarkStartMin = rc.safeDarkStart,
                        dvrPrePaddingMin = rc.safePrePad,
                        dvrPostPaddingMin = rc.safePostPad,
                        liveTimeshiftSec = rc.safeTimeshift,
                        bgAudioEnabled = rc.safeBgAudio,
                        biometricParentalEnabled = rc.safeBio,
                        remoteKeyBindings = rc.safeKeys,
                        captionStyle = rc.safeCaps,
                        commercialSkipMode = rc.safeSkipMode,
                        commercialJumpSec = rc.safeSkipJump,
                        strictHttpsCredentials = rc.safeStrictHttps,
                        allowedCountries = rc.safeAllowedCountries,
                        countryFilterIncludeUntagged = rc.safeIncludeUntagged,
                        countryFilterMode = rc.safeCountryFilterMode,
                        titleOptimizerEnabled = rc.safeTitleOptEnabled,
                        titleOptimizerStripCountryPrefixes = rc.safeTitleOptStripCountry,
                        titleOptimizerWords = rc.safeTitleOptWords,
                        multiViewSmartScaling = rc.safeMultiViewSmartScaling,
                        iptvVodEnabled = rc.effectiveRestoredModules.iptvVod,
                        autoPreviewInGuide = rc.safeAutoPreviewInGuide,
                        afrScope = rc.safeAfrScope,
                        broadcastLoudnessMode = rc.safeLoudnessMode,
                        autoPlayNextEpisode = rc.safeAutoPlayNextEpisode,
                        preferredVodAudioLang = rc.safeVodAudioLang,
                        preferredVodSubtitleLang = rc.safeVodSubLang,
                        enabledModules = rc.effectiveRestoredModules,
                        modulesConfigured = rc.restoredModulesConfigured,
                        iptvVod = if (rc.effectiveRestoredModules.iptvVod && payload.sources.isEmpty()) it.iptvVod else IptvVodUiState(),
                        extraEpgDisplayHosts = rc.updatedExtraHosts.ifEmpty { it.extraEpgDisplayHosts },
                        selectedRegions = rc.restoredMarkets.selectedRegions,
                        selectedMetros = rc.restoredMarkets.selectedMetros,
                        enabledLeagues = rc.restoredMarkets.effectiveEnabledLeagues,
                        selectedLeague = it.selectedLeague.takeIf(rc.restoredMarkets.effectiveEnabledLeagues::contains) ?: "all",
                        onboardingCompleted = rc.onboardingDone,
                        showOnboardingOverlay = !rc.onboardingDone,
                        smbDvr = rc.restoredSmbConfig?.let { restored -> store.dvr.smbConfigToUiState(restored) } ?: it.smbDvr,
                        jellyfin = if (!rc.effectiveRestoredModules.jellyfin) {
                            JellyfinUiState(sessionRevision = it.jellyfin.sessionRevision + 1)
                        } else {
                            rc.restoredJellyfinConfig
                                ?.takeIf { rc.restoredJfCredGen >= 0L && store.jellyfin.jellyfinCredentialGen.get() == rc.restoredJfCredGen }
                                ?.let { restored ->
                                    store.jellyfin.jellyfinConfigToUiState(
                                        restored,
                                        JellyfinUiState(sessionRevision = it.jellyfin.sessionRevision + 1),
                                    )
                                } ?: it.jellyfin
                        },
                        jellyfinSkipMode = rc.safeJellyfinSkipMode,
                        plex = if (!rc.effectiveRestoredModules.plex) {
                            PlexUiState()
                        } else if (rc.nextPlex != null) {
                            store.plexController.plexConfigToUiState(
                                rc.nextPlex,
                                if (rc.plexIdentityChanged) {
                                    PlexUiState(smartRules = it.plex.smartRules, sessionRevision = it.plex.sessionRevision + 1)
                                } else {
                                    it.plex
                                },
                            )
                        } else {
                            it.plex
                        },
                        sourceCatchupOffsets = rc.restoredOffsets,
                        audioGainPercent = rc.safeAudioGain,
                        playbackEnginePreference = rc.safeEnginePref,
                        doviProfile7Mode = rc.safeDoviMode,
                        pgsHdrBrightnessPercent = rc.safePgsHdr,
                        useLibassForAss = rc.safeUseLibass,
                        forceTrueHdPassthrough = rc.safeForceTrueHd,
                        plexAudioPassthroughCodecs = rc.safePlexPassthrough,
                        plexSubtitlePolicy = rc.safePlexSubtitlePolicy,
                        introDbEnabled = rc.safeIntroDbEnabled,
                        parentalIdleRelockMinutes = rc.safeParentalIdleRelockMin,
                        tvGuideGridMode = rc.safeTvGuideGridMode,
                        scoreAlertsEnabled = rc.restoredScoreAlertsEnabled ?: it.scoreAlertsEnabled,
                        scoreAlertsSpoilerSafe = rc.restoredScoreAlertsSpoilerSafe ?: it.scoreAlertsSpoilerSafe,
                    )
                }
                store.settings.applyLiveAvEngineSettingsIfOpen()
                if (!rc.effectiveRestoredModules.iptvVod) store.vod.resetForDisabled()
                if (rc.nextPlex != null || !rc.effectiveRestoredModules.plex) store.vodDownloadController.cancelPlexSmartSync()
                store.uxPersonalization.reloadUxAndProfilePrefs(store.uiStateHolder.value.activeProfile.id)
                store.parentalSession.restoreParentalContentLimits(payload.parentalContentLimits)
                if (rc.effectiveRestoredModules.plex && rc.nextPlex != null) {
                    store.jobs.launchTracked(store.parentScope) { store.plexController.initializeFromStore() }
                }
                store.uiStateHolder.update { cur ->
                    val showVod = cur.showOnDemandTab
                    val nextSection = if (cur.modulesConfigured) {
                        DialbirdStore.resolveEnabledSection(cur.activeSection, rc.effectiveRestoredModules, showOnDemandTab = showVod)
                    } else {
                        cur.activeSection
                    }
                    if (nextSection == cur.activeSection) cur else cur.copy(activeSection = nextSection)
                }
                store.storePlatform.onEnabledAppModulesChanged(rc.effectiveRestoredModules)
                store.settings.applyModuleTransitionEffects(prev = rc.prevModulesBeforeRestore, normalized = rc.effectiveRestoredModules)
                if (rc.effectiveRestoredModules.jellyfin &&
                    rc.prevModulesBeforeRestore.jellyfin &&
                    rc.restoredJellyfinConfig?.isConfigured == true &&
                    rc.restoredJfCredGen >= 0L &&
                    store.jellyfin.jellyfinCredentialGen.get() == rc.restoredJfCredGen
                ) {
                    store.loadJellyfinHome(forceRefresh = true)
                }
                store.multiView.refreshProfileBudget()
                store.settings.reprojectForDisplaySettings()
                store.sync.reschedulePeriodicSyncAsync(forceUpdate = true)
                val finalMods = store.uiStateHolder.value.enabledModules
                if (finalMods.iptvLive && ((payload.includesCredentials && payload.sources.any { it.enabled }) ||
                        changedFilterIds.isNotEmpty())
                ) {
                    store.jobs.launchTracked(store.parentScope) {
                        store.sync.cancelSyncJob()
                        if (payload.includesCredentials) store.sync.syncAllSources()
                        else store.sync.syncSources(changedFilterIds)
                    }
                } else if (finalMods.effectiveDvr && payload.autoDvrRules.isNotEmpty()) {
                    store.jobs.launchTracked(store.parentScope) { store.dvr.evaluateAutoDvrRules() }
                }
            }
        }
        if (shouldReloadProfilesAfterCommit) {
            store.profileController.reloadProfiles()
        }
        if (shouldReinitUserSyncAfterCommit) {
            store.userSync.initialize()
        }
        // M29: Stamp monotonic sync timestamps & clear tombstones for restored rows in one batch so the
        // next User Sync does not undo a backup restore on a synced device.
        val hasSyncConfiguredOrHistory = withContext(store.ioDispatcher) {
            runCatching { store.userSyncSecretStore.getUserSyncConfig().isConfigured }.getOrDefault(false) ||
                store.userSync.hasSyncedBefore()
        }
        if (rc != null && hasSyncConfiguredOrHistory) {
            val restoredFavPairs = payload.resolvedFavoriteEntities(
                defaultAddedEpochSec = store.storePlatform.currentTimeMs() / 1000L,
            ).map { it.profileId to it.channelId }
            withContext(store.ioDispatcher) {
                store.userSync.recordRestoreCommitBatch(
                    profileIds = payload.profiles.map { it.id },
                    favorites = restoredFavPairs,
                    channelPrefIds = payload.channelPrefs.map { it.channelId },
                    resetChannelPrefIds = payload.resetChannelPrefIds.distinct(),
                    groupPrefKeys = payload.groupPrefs.map { it.groupKey },
                )
                if (rc.restoredModulesConfigured) {
                    store.userSync.recordModulesChanged(rc.effectiveRestoredModules)
                }
            }
        } else if (rc != null && payload.resetChannelPrefIds.isNotEmpty()) {
            withContext(store.ioDispatcher) {
                store.userSync.recordChannelPrefsDeleted(payload.resetChannelPrefIds.distinct())
            }
        }
        val restoredFavoriteCount = rc?.restoredFavoriteCount
            ?: payload.resolvedFavoriteEntities(defaultAddedEpochSec = store.storePlatform.currentTimeMs() / 1000L).size
        val resultMessage = if (payload.includesCredentials) {
            store.str(
                VmStringKey.SETTINGS_BACKUP_RESTORED_WITH_CREDS,
                store.quantity(VmPluralKey.SOURCES, payload.sources.size),
                store.quantity(VmPluralKey.FAVORITES, restoredFavoriteCount),
            )
        } else {
            store.quantity(VmPluralKey.SETTINGS_BACKUP_RESTORED_SANITIZED, payload.sources.size)
        }
        // M175: Apply restored app language AFTER reloadProfiles/userSync.initialize complete so Activity
        // recreation or Desktop key(locale) re-key cannot cancel post-commit hydration, and surface outcome via toast.
        val pendingRestoredLang = if (rc != null && payload.schemaVersion >= 4) {
            store.localeHost.normalizeLanguageTag(rc.st.appLanguageTag).takeIf { it != rc.prevAppLanguageTag }
        } else {
            null
        }
        if (pendingRestoredLang != null) {
            withContext(store.mainImmediate) {
                store.settings.setAppLanguage(pendingRestoredLang)
                store.toasts.showToast(resultMessage)
            }
        }
        resultMessage
        }.await()
    }

    /** The filter a restored source gets, or null when the backup does not say and the saved one stays. */
    private fun restoredSourceFilter(source: BackupSourceEntry): String? =
        if (SourceType.fromString(source.sourceType) == SourceType.DISPATCHARR) "" else source.filterExpression?.trim()

    private fun sourceFilterUnchanged(source: BackupSourceEntry, saved: Map<String, String>): Boolean =
        restoredSourceFilter(source).let { it == null || it == saved[source.id].orEmpty() }

    private suspend fun restoreDatabaseRows(
        payload: DialbirdBackupPayload,
        existingExtraUrls: Map<String, String> = emptyMap(),
        preserveMetaAndValidatorsIds: Set<String> = emptySet(),
    ): Int {
        val mergedPresetCount = (store.db.multiViewPresetDao().getAll().mapTo(HashSet()) { it.id } + payload.multiViewPresets.map { it.id }).size
        if (mergedPresetCount > ConfigBackupCodec.MAX_MULTI_VIEW_PRESETS) {
            failBackupValidation(store.str(VmStringKey.ERR_BACKUP_TOO_MANY_PRESETS))
        }
        val mergedExtraEpgCount = (store.db.extraEpgSourceDao().getAll().mapTo(HashSet()) { it.id } + payload.extraEpgSources.map { it.id }).size
        if (mergedExtraEpgCount > ConfigBackupCodec.MAX_EXTRA_EPG_SOURCES) {
            failBackupValidation(store.str(VmStringKey.ERR_BACKUP_TOO_MANY_EXTRA_EPG))
        }
        val mergedTeamsCount = (store.db.myTeamDao().getAllKeys().toHashSet() + payload.myTeams.map { it.teamKey }).size
        if (mergedTeamsCount > ConfigBackupCodec.MAX_MY_TEAMS) {
            failBackupValidation(store.str(VmStringKey.ERR_BACKUP_TOO_MANY_TEAMS))
        }
        val mergedAutoDvrCount = (store.db.autoDvrRuleDao().getAll().mapTo(HashSet()) { it.id } + payload.autoDvrRules.map { it.id }).size
        if (mergedAutoDvrCount > ConfigBackupCodec.MAX_AUTO_DVR_RULES) {
            failBackupValidation(store.str(VmStringKey.ERR_BACKUP_TOO_MANY_AUTODVR))
        }

        val savedSourceFilters = store.sync.readSourceFilters()
        for (s in payload.sources) {
            val existing = store.db.playlistSourceDao().getById(s.id)
            val sType = SourceType.fromString(s.sourceType)
            val isDispatcharrSrc = sType == SourceType.DISPATCHARR
            val targetClassification = if (isDispatcharrSrc) ClassificationMode.CURATED_PASSTHROUGH else ClassificationMode.fromString(s.classificationMode)
            val targetUnmatched = if (isDispatcharrSrc) true else s.includeUnmatchedGroups
            val targetReplays = if (isDispatcharrSrc) false else s.includeSportsReplayVod
            val targetIncludedJson = if (isDispatcharrSrc) null else s.includedGroupsJson
            val preserveExistingMeta = existing != null &&
                existing.sourceType == sType.name &&
                (!payload.includesCredentials || s.id in preserveMetaAndValidatorsIds)
            val preservePlaylistValidators = preserveExistingMeta &&
                ClassificationMode.fromString(existing.classificationMode) == targetClassification &&
                existing.includeUnmatchedGroups == targetUnmatched &&
                existing.includeSportsReplayVod == targetReplays &&
                SourceGroupFilter.parseAllowedKeys(existing.includedGroupsJson) == SourceGroupFilter.parseAllowedKeys(targetIncludedJson) &&
                sourceFilterUnchanged(s, savedSourceFilters)
            val knownLimit = if (sType == SourceType.XTREAM && preserveExistingMeta) {
                existing?.providerConnectionLimit?.coerceIn(1, ProviderQuota.DEVICE_LIMIT)
            } else null
            val requested = (s.secrets?.configuredMaxConnections ?: s.maxConnections).coerceIn(1, ProviderQuota.DEVICE_LIMIT)
            val effectiveMax = when {
                isDispatcharrSrc -> {
                    // A credentials-free restore keeps this device's manual selection, if any.
                    val override = when {
                        payload.includesCredentials -> s.secrets?.configuredMaxConnections
                        preserveExistingMeta -> store.secretStore.getSecrets(s.id).configuredMaxConnections
                        else -> null
                    }
                    DispatcharrConnectionBudget.effective(override)
                }
                sType == SourceType.XTREAM -> minOf(requested, knownLimit ?: 1)
                else -> requested
            }
            store.db.playlistSourceDao().upsert(
                PlaylistSourceEntity(
                    id = s.id,
                    name = s.name.trim().ifBlank { "Restored Source" },
                    sourceType = sType.name,
                    classificationMode = targetClassification.name,
                    priority = if (isDispatcharrSrc) 0 else s.priority.coerceIn(0, 100),
                    maxConnections = effectiveMax,
                    providerConnectionLimit = knownLimit,
                    includeUnmatchedGroups = targetUnmatched,
                    includeSportsReplayVod = targetReplays,
                    userAgent = s.userAgent.trim(),
                    epgOffsetMinutes = s.epgOffsetMinutes.coerceIn(-720, 720),
                    enabled = s.enabled,
                    lastSyncEpochSec = if (preservePlaylistValidators) existing?.lastSyncEpochSec ?: 0L else 0L,
                    lastSyncReadCount = if (preservePlaylistValidators) existing?.lastSyncReadCount ?: -1 else -1,
                    lastSyncChannelCount = if (preserveExistingMeta) existing?.lastSyncChannelCount ?: 0 else 0,
                    lastSyncEpgCount = if (preserveExistingMeta) existing?.lastSyncEpgCount ?: 0 else 0,
                    lastSyncError = if (preserveExistingMeta) existing?.lastSyncError.orEmpty() else "",
                    accountExpiryEpochSec = if (preserveExistingMeta) existing?.accountExpiryEpochSec else null,
                    playlistEtag = if (preservePlaylistValidators) existing?.playlistEtag.orEmpty() else "",
                    playlistLastModified = if (preservePlaylistValidators) existing?.playlistLastModified.orEmpty() else "",
                    epgEtag = if (preservePlaylistValidators) existing?.epgEtag.orEmpty() else "",
                    epgLastModified = if (preservePlaylistValidators) existing?.epgLastModified.orEmpty() else "",
                    serverTimezone = if (preserveExistingMeta) existing?.serverTimezone.orEmpty() else "",
                    includedGroupsJson = targetIncludedJson,
                    manualExpiryEpochSec = SourceExpiryPolicy.sanitizeEpochSec(s.manualExpiryEpochSec),
                ),
            )
        }
        if (payload.groupPrefs.isNotEmpty()) {
            store.db.groupPrefDao().upsertAll(payload.groupPrefs.map { GroupPrefEntity(it.groupKey, it.hidden, it.sortOrder) })
        }
        if (payload.resetChannelPrefIds.isNotEmpty()) {
            val resetIds = payload.resetChannelPrefIds.distinct()
            store.db.channelPrefDao().deleteByIdsChunked(resetIds)
        }
        if (payload.channelPrefs.isNotEmpty()) {
            store.db.channelPrefDao().upsertAll(
                payload.channelPrefs.map { it.toEntity() },
            )
        }
        if (payload.multiViewPresets.isNotEmpty()) {
            store.db.multiViewPresetDao().upsertAll(
                payload.multiViewPresets.map { p ->
                    MultiViewPresetEntity(
                        id = p.id,
                        name = p.name.trim().take(60).ifBlank { "Multi-View Preset" },
                        layoutMode = p.layoutMode.trim().ifBlank { "2-split" },
                        channelIdsJson = p.channelIdsJson,
                        createdAtEpochMs = p.createdAtEpochMs.coerceAtLeast(0L),
                    )
                },
            )
        }
        if (payload.extraEpgSources.isNotEmpty()) {
            val existingExtraById = store.db.extraEpgSourceDao().getAll().associateBy { it.id }
            val restoredExtras = payload.extraEpgSources.mapNotNull { e ->
                val existing = existingExtraById[e.id]
                val prevUrl = existingExtraUrls[e.id]?.takeIf { it.isNotBlank() } ?: existing?.epgUrl.orEmpty()
                val effectiveUrl = e.epgUrl.trim().ifBlank { if (!payload.includesCredentials) prevUrl else "" }
                if (effectiveUrl.isBlank()) return@mapNotNull null
                val sameUrl = prevUrl == effectiveUrl
                ExtraEpgSourceEntity(
                    id = e.id,
                    name = e.name.trim().take(64).ifBlank { store.str(VmStringKey.SETTINGS_EXTRA_EPG_DEFAULT_NAME) },
                    epgUrl = "",
                    enabled = e.enabled,
                    etag = if (sameUrl) existing?.etag else null,
                    lastSyncEpochSec = if (sameUrl) existing?.lastSyncEpochSec ?: 0L else 0L,
                    programCount = if (sameUrl) existing?.programCount ?: 0 else 0,
                    lastError = null,
                )
            }
            if (restoredExtras.isNotEmpty()) store.db.extraEpgSourceDao().upsertAll(restoredExtras)
        }
        if (payload.myTeams.isNotEmpty()) {
            store.db.myTeamDao().upsertAll(
                payload.myTeams.map {
                    MyTeamEntity(
                        teamKey = it.teamKey,
                        displayName = it.displayName,
                        shortName = it.shortName,
                        badgeCode = it.badgeCode,
                        primaryColor = it.primaryColor,
                        accentColor = it.accentColor,
                        aliasesJson = it.aliasesJson,
                        homeDmaCitiesJson = it.homeDmaCitiesJson,
                        homeDmaCallSignsJson = it.homeDmaCallSignsJson,
                        rsnKeywordsJson = it.rsnKeywordsJson,
                        leaguesJson = it.leaguesJson,
                        enabled = it.enabled,
                        sortOrder = it.sortOrder,
                    )
                },
            )
        }
        if (payload.autoDvrRules.isNotEmpty()) {
            store.db.autoDvrRuleDao().upsertAll(
                payload.autoDvrRules.map { r ->
                    AutoDvrRuleEntity(
                        id = r.id.trim(),
                        label = r.label.trim().take(80).ifBlank { r.matchQuery.trim().take(80) }
                            .ifBlank { r.recurrenceRule.trim().take(80) },
                        ruleType = AutoDvrRuleTypes.normalize(r.ruleType),
                        matchQuery = r.matchQuery.trim().take(120),
                        channelId = r.channelId?.trim()?.takeIf { it.isNotEmpty() },
                        prePaddingMinutes = DvrPaddingPolicy.clampPre(r.prePaddingMinutes),
                        postPaddingMinutes = DvrPaddingPolicy.clampPost(r.postPaddingMinutes),
                        enabled = r.enabled,
                        createdAtEpochMs = r.createdAtEpochMs.coerceAtLeast(0L),
                        newOnly = r.newOnly,
                        recurrenceRule = r.recurrenceRule.trim().uppercase().take(24),
                        recurrenceStartMinutes = r.recurrenceStartMinutes.coerceIn(-1, 1439),
                        recurrenceDurationMinutes = r.recurrenceDurationMinutes.coerceIn(0, 480),
                    )
                },
            )
        }
        val restoredFavs = payload.resolvedFavoriteEntities(defaultAddedEpochSec = store.storePlatform.currentTimeMs() / 1000L)
        if (restoredFavs.isNotEmpty()) {
            store.db.favoriteDao().upsertAll(restoredFavs)
        }
        if (payload.profiles.isNotEmpty()) {
            val existingProfilesById = store.db.userProfileDao().getAll().associateBy { it.id }
            val uiState = store.uiStateHolder.value
            val adminPinSet = existingProfilesById.values.any {
                it.id == UserProfileEntity.DEFAULT_ID && !it.isKidsProfile && it.pinHash.isNotBlank()
            }
            val restoredProfiles = payload.profiles.map { p ->
                val incoming = p.toEntity()
                val existing = existingProfilesById[incoming.id]
                if (existing == null) {
                    incoming
                } else {
                    // M11: Preserve existing PIN whenever incoming pinHash is blank (both credentialed and sanitized modes),
                    // and enforce ProfileController.manageAuthRequirement before changing a protected PIN, turning Kids off,
                    // or widening a Kids profile's allowed groups/country filter.
                    val effectivePin = if (payload.includesCredentials && incoming.pinHash.isNotBlank()) {
                        incoming.pinHash
                    } else {
                        existing.pinHash
                    }
                    val changesPin = effectivePin != existing.pinHash
                    val turnsOffKids = existing.isKidsProfile && !incoming.isKidsProfile
                    val widensKidsScope = existing.isKidsProfile && ProfileController.widensKidsScope(
                        existing = existing,
                        allowedGroupsJson = incoming.allowedGroupsJson,
                        countryFilterJson = incoming.countryFilterJson,
                        clearAllowedGroups = incoming.allowedGroupsJson.isNullOrBlank(),
                        clearCountryFilter = incoming.countryFilterJson.isNullOrBlank(),
                        plexHomeUserUuid = incoming.plexHomeUserUuid,
                        clearPlexHomeUserUuid = incoming.plexHomeUserUuid.isNullOrBlank(),
                    )
                    val changesPlexHomeUser = ProfileController.changesPlexHomeUser(
                        existing = existing,
                        plexHomeUserUuid = incoming.plexHomeUserUuid,
                        clearPlexHomeUserUuid = incoming.plexHomeUserUuid.isNullOrBlank(),
                    )
                    val auth = ProfileController.manageAuthRequirement(
                        existing = existing,
                        changesPin = changesPin,
                        turnsOffKids = turnsOffKids,
                        widensKidsScope = widensKidsScope,
                        changesPlexHomeUser = changesPlexHomeUser,
                        deleting = false,
                        adminPinSet = adminPinSet,
                        parentalEnabled = uiState.parent.enabled,
                        parentPinVerified = uiState.isParentPinVerified,
                    )
                    if (auth != ProfileController.ProfileManageAuth.NONE) {
                        incoming.copy(
                            pinHash = existing.pinHash,
                            isKidsProfile = existing.isKidsProfile,
                            allowedGroupsJson = existing.allowedGroupsJson,
                            countryFilterJson = existing.countryFilterJson,
                            plexHomeUserUuid = existing.plexHomeUserUuid,
                        )
                    } else {
                        incoming.copy(pinHash = effectivePin)
                    }
                }
            }
            store.db.userProfileDao().upsertAll(restoredProfiles)
        }
        return restoredFavs.size
    }
}
