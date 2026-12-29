package com.dialbird.app

import com.dialbird.app.cast.CastConnectionState
import com.dialbird.app.cast.CastSessionUiState
import com.dialbird.app.data.config.ConfigBackupCodec
import com.dialbird.app.data.config.DialbirdBackupPayload
import com.dialbird.app.data.config.DiscoveredCloneTv
import com.dialbird.app.data.config.DoviProfile7Mode
import com.dialbird.app.data.config.EnabledAppModules
import com.dialbird.app.data.config.InMemoryPreferencesStore
import com.dialbird.app.data.config.LanOnboardingEndpoint
import com.dialbird.app.data.config.ModuleGatingPolicy
import com.dialbird.app.data.config.PlexAudioPassthroughCodec
import com.dialbird.app.data.config.PlexPlaybackMode
import com.dialbird.app.data.config.PlexRouteTier
import com.dialbird.app.data.config.PlexSubtitlePolicy
import com.dialbird.app.data.config.QrMatrix
import com.dialbird.app.data.config.RemoteKeyAction
import com.dialbird.app.data.config.RemoteKeyBindings
import com.dialbird.app.data.config.SourceSecrets
import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.config.UxPreferencesStore
import com.dialbird.app.data.config.VodWatchlistItem
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.ChannelPrefEntity
import com.dialbird.app.data.db.ClassificationMode
import com.dialbird.app.data.db.FavoriteChannelEntity
import com.dialbird.app.data.db.PlaybackProgressEntity
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.db.SourceType
import com.dialbird.app.data.db.UserProfileEntity
import com.dialbird.app.data.db.VodDownloadEntity
import com.dialbird.app.data.ingest.SyncRepository
import com.dialbird.app.data.mapping.CountryFilterMode
import com.dialbird.app.jellyfin.JellyfinItem
import com.dialbird.app.jellyfin.JellyfinLibraryView
import com.dialbird.app.jellyfin.JellyfinMediaSegment
import com.dialbird.app.jellyfin.MediaSegmentType
import com.dialbird.app.player.AudioOutputMode
import com.dialbird.app.player.PlaybackEnginePreference
import com.dialbird.app.player.VideoAspectMode
import com.dialbird.app.player.VideoDecoderMode
import com.dialbird.app.player.api.PlayerSlotState
import com.dialbird.app.player.api.SlotPlaybackStatus
import com.dialbird.app.plex.PlexMediaItem
import com.dialbird.app.plex.PlexMediaPart
import com.dialbird.app.plex.PlexMediaVersion
import com.dialbird.app.plex.PlexOfflineOutboxSyncer
import com.dialbird.app.plex.PlexPartSpan
import com.dialbird.app.plex.PlexPlaybackPlan
import com.dialbird.app.vm.ProfileController
import com.dialbird.app.vm.core.CastBridge
import com.dialbird.app.vm.core.LanOnboardingCallbacks
import com.dialbird.app.vm.core.LanPlatform
import com.dialbird.app.vod.OfflineDownloadMetadataCodec
import com.dialbird.app.vod.VodCatalogItem
import com.dialbird.app.vod.VodCategory
import com.dialbird.app.vod.VodEpisodeItem
import com.dialbird.app.vod.VodKind
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Behavioral regression suite for all verified v3.5.5 `DialbirdStore` P0, P1, and P2
 * remediations running with strictly separate Main / IO / Default dispatchers.
 */
class V355StoreRemediationTest {

    // ==================== P0-01: Boot-Count Lockout Wiring ====================

    @Test
    fun p0_01_profilePinLockoutPersistsAcrossSameBootCountEvenWhenWallClockTampered() {
        val prefs = InMemoryPreferencesStore()
        val platform = ControllableStorePlatformHost(
            nowMs = 1_796_500_000_000L,
            elapsedMs = 120_000L,
            currentBootCount = 42,
        )
        lateinit var savedAdult: UserProfileEntity
        runIsolatedStoreTest(prefs = prefs, platform = platform) { store, _, _, _, _, _ ->
            store.profileController.initialize()
            val adult = store.createProfile(name = "Dad", pin = "1234")
            savedAdult = adult
            repeat(5) {
                assertFalse(store.switchProfile(adult.id, pinInput = "9999"))
            }
            val lockBeforeRestart = store.pinLockoutRemainingSeconds(ProfileController.PinGate.TARGET_PROFILE)
            assertNotNull(lockBeforeRestart)
            assertTrue(lockBeforeRestart > 0)
        }

        // Same bootCount with wall-clock advanced past expiry must still honor monotonic elapsedMs lockout.
        val restartPlatform = ControllableStorePlatformHost(
            nowMs = 1_796_600_000_000L,
            elapsedMs = 125_000L,
            currentBootCount = 42,
        )
        runIsolatedStoreTest(prefs = prefs, platform = restartPlatform) { store, db, _, _, _, _ ->
            db.userProfileDao().upsert(savedAdult)
            store.profileController.initialize()
            val lockAfterRestart = store.pinLockoutRemainingSeconds(ProfileController.PinGate.TARGET_PROFILE)
            assertNotNull(lockAfterRestart)
            assertTrue(lockAfterRestart > 0)
        }
        val rebooted = ControllableStorePlatformHost(
            nowMs = 1_796_600_000_000L,
            elapsedMs = 125_000L,
            currentBootCount = 43,
        )
        runIsolatedStoreTest(prefs = prefs, platform = rebooted) { store, db, _, _, _, _ ->
            db.userProfileDao().upsert(savedAdult)
            store.profileController.initialize()
            assertEquals(null, store.pinLockoutRemainingSeconds(ProfileController.PinGate.TARGET_PROFILE))
        }
    }

    // ==================== P0-03: D-17 Biometric Guard, 14 Mutators & Undo ====================

    @Test
    fun p0_03_biometricUnlockBlockedBehindProfileSelectionRequired() = runIsolatedStoreTest { store, _, _, _, _, _ ->
        store.submitParentPin("2468", create = true)
        store.lockParentalControls()
        store.uiStateAccess.update {
            it.copy(
                activeProfile = ProfileController.lockedPlaceholderProfile(),
                biometricParentalEnabled = true,
            )
        }
        assertTrue(store.uiState.value.isProfileSelectionRequired)
        store.unlockParentalWithBiometric()
        assertFalse(store.uiState.value.parent.unlocked)
        assertFalse(store.uiState.value.isParentPinVerified)
    }

    @Test
    fun p0_03_all14PersistentMutatorsBlockedWhenMutationRestricted() = runIsolatedStoreTest { store, _, _, prefs, _, _ ->
        store.submitParentPin("1357", create = true)
        store.lockParentalControls()
        assertTrue(store.uiState.value.isMutationRestricted)

        val before = store.uiState.value
        store.setAutoResumeLastChannel(true)
        store.setDefaultUserAgent("EvilAgent/1.0")
        store.setLiveTimeshiftSeconds(600)
        store.setRemoteKeyBindings(RemoteKeyBindings(red = RemoteKeyAction.LAST_CHANNEL))
        store.setBgAudioEnabled(true)
        store.setAllowedCountries(setOf("US"))
        store.toggleAllowedCountry("GB")
        store.setCountryFilterIncludeUntagged(false)
        store.setCountryFilterMode(CountryFilterMode.EXCLUDE_SELECTED)
        store.setTitleOptimizerEnabled(true)
        store.setTitleOptimizerStripCountryPrefixes(false)
        store.setTitleOptimizerWords(listOf("FHD"))
        store.resetTitleOptimizerWords()
        store.setAudioGainPercent(180)
        store.setPlaybackEnginePreference(PlaybackEnginePreference.COMPATIBILITY)

        val after = store.uiState.value
        assertEquals(before.autoResumeLastChannel, after.autoResumeLastChannel)
        assertEquals(before.defaultUserAgent, after.defaultUserAgent)
        assertEquals(before.liveTimeshiftSec, after.liveTimeshiftSec)
        assertEquals(before.remoteKeyBindings, after.remoteKeyBindings)
        assertEquals(before.bgAudioEnabled, after.bgAudioEnabled)
        assertEquals(before.allowedCountries, after.allowedCountries)
        assertEquals(before.countryFilterIncludeUntagged, after.countryFilterIncludeUntagged)
        assertEquals(before.countryFilterMode, after.countryFilterMode)
        assertEquals(before.titleOptimizerEnabled, after.titleOptimizerEnabled)
        assertEquals(before.titleOptimizerStripCountryPrefixes, after.titleOptimizerStripCountryPrefixes)
        assertEquals(before.audioGainPercent, after.audioGainPercent)
        assertEquals(before.playbackEnginePreference, after.playbackEnginePreference)
        assertFalse(prefs.getBoolean("auto_resume_last_channel", false))
        assertEquals(100, prefs.getInt("audio_gain_percent", 100))
    }

    @Test
    fun p0_03_toggleFavoriteUndoRefusesCrossProfileResurrection() = runIsolatedStoreTest { store, db, _, _, _, _ ->
        store.profileController.initialize()
        val kids = store.createProfile(name = "Kids", isKidsProfile = true)
        val ch = ChannelEntity(channelId = "ch-fav", sourceId = "src-1", streamRef = "1", title = "Sports 1")
        db.channelDao().insertBatch(listOf(ch))
        db.favoriteDao().upsert(FavoriteChannelEntity(channelId = ch.channelId, profileId = UserProfileEntity.DEFAULT_ID, sortOrder = 1))
        store.uiStateAccess.update {
            it.copy(
                favoriteChannelIds = setOf(ch.channelId),
                favoriteOrderIds = listOf(ch.channelId),
                allEnabledChannels = listOf(ch),
                visibleChannels = listOf(ch),
            )
        }

        store.toggleFavorite(ch.channelId, ch.title)
        assertTrue(awaitCondition { store.toastState.value?.action != null })
        assertTrue(awaitCondition { db.favoriteDao().getAll(UserProfileEntity.DEFAULT_ID).isEmpty() })

        assertTrue(store.switchProfile(kids.id))
        store.invokeToastAction()
        delay(100L)
        assertTrue(db.favoriteDao().getAll(UserProfileEntity.DEFAULT_ID).isEmpty())
        assertTrue(db.favoriteDao().getAll(kids.id).isEmpty())
    }

    // ==================== P0-04: Jellyfin Multi-View Fail-Closed on Profile Switch ====================

    @Test
    fun p0_04_jellyfinMultiViewCacheFailsClosedOnSwitchToKidsProfile() = runIsolatedStoreTest { store, _, _, _, _, _ ->
        store.profileController.initialize()
        val kids = store.createProfile(
            name = "Kids",
            isKidsProfile = true,
            allowedGroupsJson = """["Kids"]""",
        )
        val leakedMovie = JellyfinItem(
            id = "jf-adult-1",
            name = "Die Hard",
            type = "Movie",
            officialRating = "R",
            libraryViewName = "Kids",
        )
        store.uiStateAccess.update { cur ->
            cur.copy(
                jellyfin = cur.jellyfin.copy(
                    isConfigured = true,
                    views = listOf(
                        JellyfinLibraryView(id = "v-kids", name = "Kids"),
                        JellyfinLibraryView(id = "v-movies", name = "Movies"),
                    ),
                    resumeItems = listOf(leakedMovie),
                    nextUpItems = listOf(leakedMovie),
                    latestItems = listOf(leakedMovie),
                    browseItems = listOf(leakedMovie),
                    selectedDetailItem = leakedMovie,
                    sessionRevision = 1,
                ),
            )
        }

        assertTrue(store.switchProfile(kids.id))
        val jfAfter = store.uiState.value.jellyfin
        assertTrue(jfAfter.resumeItems.isEmpty())
        assertTrue(jfAfter.nextUpItems.isEmpty())
        assertTrue(jfAfter.latestItems.isEmpty())
        assertTrue(jfAfter.browseItems.isEmpty())
        assertNull(jfAfter.selectedDetailItem)
        assertTrue(jfAfter.sessionRevision > 1)
    }

    // ==================== UI-SH-P0-2: Unconditional stopLanOnboarding on Relock ====================

    @Test
    fun uiShP0_2_relockMethodsStopLanOnboardingEvenWhenParentalDisabled() {
        val stopCalls = AtomicInteger(0)
        val fakeLan = object : LanPlatform {
            override fun resolveLocalLanIp(): String = "192.168.1.10"
            override fun generateQrMatrix(url: String, sizePx: Int): QrMatrix? = null
            override fun readAssetText(assetName: String): String = ""
            override fun storedLanguageTag(): String = "en"
            override fun activeLocaleTag(): String = "en"
            override fun discoverSharingTvs(): List<DiscoveredCloneTv> = emptyList()
            override fun probeServerCertificateFingerprint(host: String, port: Int): String = ""
            override fun pullBackupJson(host: String, port: Int, pin: String, expectedFingerprintPrefix: String): String = ""
            override fun createOnboardingEndpoint(callbacks: LanOnboardingCallbacks): LanOnboardingEndpoint =
                object : LanOnboardingEndpoint {
                    @Volatile override var isRunning: Boolean = false
                    override val currentGeneration: Long = 1L
                    override val boundHostIp: String = "192.168.1.10"
                    override val activePin: String = "123456"
                    override val certificateFingerprint: String = "AABBCC"
                    override fun setDefaultLanguage(langTag: String) = Unit
                    override fun start(
                        scope: CoroutineScope,
                        port: Int,
                        bindHostIp: String?,
                        langTag: String?,
                        cloneExportMode: Boolean,
                        cloneIncludeCredentials: Boolean,
                    ): Int {
                        isRunning = true
                        return port
                    }
                    override fun stop(notifyTimeout: Boolean) {
                        isRunning = false
                        stopCalls.incrementAndGet()
                    }
                    override fun stopIfGeneration(expectedGen: Long, notifyTimeout: Boolean) {
                        stop(notifyTimeout)
                    }
                }
        }
        runIsolatedStoreTest(lanPlatform = fakeLan) { store, _, _, _, _, _ ->
            assertFalse(store.uiState.value.parent.enabled)

            store.startLanOnboarding()
            assertTrue(awaitCondition { store.uiState.value.lanSetup.isActive })
            store.lockKidsSettings()
            assertTrue(awaitCondition { !store.uiState.value.lanSetup.isActive && stopCalls.get() >= 1 })

            store.startLanOnboarding()
            assertTrue(awaitCondition { store.uiState.value.lanSetup.isActive })
            store.relockOnHostDeactivated()
            assertTrue(awaitCondition { !store.uiState.value.lanSetup.isActive && stopCalls.get() >= 2 })

            store.startLanOnboarding()
            assertTrue(awaitCondition { store.uiState.value.lanSetup.isActive })
            store.relockForPictureInPicture()
            assertTrue(awaitCondition { !store.uiState.value.lanSetup.isActive && stopCalls.get() >= 3 })
        }
    }

    // ==================== PL-P1-00b: Live Settings Propagation ====================

    @Test
    fun plP1_00b_decoderAudioAndStereoSettingsPropagateLiveToSlot0() = runIsolatedStoreTest { store, _, engine, _, _, _ ->
        engine.seedSlotState(PlayerSlotState(slotId = 0, channelId = "ch-live", status = SlotPlaybackStatus.READY, isPlaying = true))
        store.uiStateAccess.update {
            it.copy(singlePlayer = it.singlePlayer.copy(isSinglePlayerOpen = true, activeChannelId = "ch-live"))
        }

        store.setVideoDecoderMode(VideoDecoderMode.SOFTWARE)
        store.setAudioOutputMode(AudioOutputMode.SOFTWARE_PCM)
        store.setStereoDownmix(true)

        assertTrue(engine.liveSettingsCalls.size >= 3)
        val last = engine.liveSettingsCalls.last()
        assertEquals(0, last.slotId)
        assertEquals(VideoDecoderMode.SOFTWARE, last.config.videoDecoderMode)
        assertEquals(AudioOutputMode.SOFTWARE_PCM, last.config.audioOutputMode)
        assertTrue(last.config.stereoDownmix)
    }

    // ==================== UI-SH-P1-00b: Watchlist Entry Enforces Module Gates ====================

    @Test
    fun uiShP1_00b_openWatchlistEntryEnforcesEnabledModules() = runIsolatedStoreTest { store, _, _, _, _, _ ->
        val source = PlaylistSourceEntity(
            id = "watchlist-source", name = "IPTV", sourceType = SourceType.M3U_PLAYLIST.name,
            classificationMode = ClassificationMode.RAW_PROVIDER_SMART_FILTER.name, enabled = true,
        )
        store.uiStateAccess.update {
            it.copy(
                modulesConfigured = true,
                sources = listOf(source),
                enabledModules = EnabledAppModules(iptvLive = true, plex = false, jellyfin = false, iptvVod = true),
                iptvVodEnabled = true,
                activeSection = NavSection.HOME,
            )
        }
        assertTrue(store.uiState.value.showOnDemandTab)
        val plex = VodWatchlistItem(
            profileId = store.uiState.value.activeProfile.id, itemKey = "plex:123", itemKind = "PLEX_MOVIE",
            itemId = "123", sourceId = "plex", title = "Plex Movie",
        )
        val jellyfin = plex.copy(
            itemKey = "jellyfin:456", itemKind = "JELLYFIN_MOVIE", itemId = "456",
            sourceId = "jellyfin", title = "Jellyfin Movie",
        )
        for (item in listOf(plex, jellyfin)) {
            store.openWatchlistEntry(item)
            assertEquals(NavSection.HOME, store.uiState.value.activeSection)
        }
        for (item in listOf(plex, jellyfin)) {
            store.uiStateAccess.update {
                it.copy(
                    activeSection = NavSection.HOME,
                    enabledModules = it.enabledModules.copy(plex = item == plex, jellyfin = item == jellyfin),
                )
            }
            store.openWatchlistEntry(item)
            assertEquals(NavSection.VOD_LIBRARY, store.uiState.value.activeSection)
        }
    }

    // ==================== Jellyfin Watchlist Identity ====================

    private fun jellyfinEpisode(id: String, rating: String = "TV-G") = JellyfinItem(
        id = id, name = "Episode $id", type = "Episode", seriesId = "show-1", seriesName = "Dark Harbor",
        officialRating = rating, libraryViewName = "Shows",
    )

    private val jellyfinSeries = JellyfinItem(
        id = "show-1", name = "Dark Harbor", type = "Series", officialRating = "TV-G", libraryViewName = "Shows",
    )

    private fun listedJellyfinIds(store: DialbirdStore): List<String> =
        store.uiState.value.vodWatchlist.filter { !it.deleted }.map { it.itemId }

    @Test
    fun jellyfinEpisodesAndSeriesShareOneWatchlistEntry() = runIsolatedStoreTest { store, _, _, _, _, _ ->
        assertTrue(store.toggleJellyfinWatchlist(jellyfinEpisode("ep-1"), posterUrl = ""))
        assertEquals(listOf("show-1"), listedJellyfinIds(store))
        for (item in listOf(jellyfinEpisode("ep-1"), jellyfinEpisode("ep-2"), jellyfinSeries)) {
            assertTrue(store.isInJellyfinWatchlist(item), item.id)
        }

        assertFalse(store.toggleJellyfinWatchlist(jellyfinEpisode("ep-2"), posterUrl = ""))
        assertTrue(listedJellyfinIds(store).isEmpty())
        assertFalse(store.isInJellyfinWatchlist(jellyfinSeries))
    }

    @Test
    fun jellyfinWatchlistEntrySavedUnderAnEpisodeIdCanStillBeRemoved() = runIsolatedStoreTest { store, _, _, _, _, _ ->
        store.toggleVodWatchlist("ep-1", "jellyfin_series", "jellyfin", "Dark Harbor")
        assertTrue(store.isInJellyfinWatchlist(jellyfinEpisode("ep-1")))

        assertFalse(store.toggleJellyfinWatchlist(jellyfinEpisode("ep-1"), posterUrl = ""))
        assertTrue(listedJellyfinIds(store).isEmpty())
    }

    @Test
    fun jellyfinWatchlistChecksTheRatingOfTheEpisodeInHand() = runIsolatedStoreTest { store, _, _, _, _, _ ->
        store.uiStateAccess.update {
            it.copy(
                activeProfile = UserProfileEntity(id = "kid-1", name = "Kid", isKidsProfile = true),
                kidsSettingsUnlocked = true,
            )
        }
        assertFalse(store.toggleJellyfinWatchlist(jellyfinEpisode("ep-1", rating = "TV-MA"), posterUrl = ""))
        assertFalse(store.toggleJellyfinWatchlist(jellyfinEpisode("ep-1", rating = ""), posterUrl = ""))
        assertTrue(listedJellyfinIds(store).isEmpty())

        assertTrue(store.toggleJellyfinWatchlist(jellyfinEpisode("ep-1", rating = "TV-G"), posterUrl = ""))
        assertEquals(listOf("show-1"), listedJellyfinIds(store))
    }

    @Test
    fun jellyfinSeriesWatchlistEntryOpensFromALoadedEpisode() = runIsolatedStoreTest { store, _, _, _, _, _ ->
        store.uiStateAccess.update {
            it.copy(
                modulesConfigured = true,
                enabledModules = EnabledAppModules(iptvLive = true, jellyfin = true),
                jellyfin = it.jellyfin.copy(
                    enabled = true,
                    isConfigured = true,
                    serverUrl = "https://jf.example.invalid",
                    nextUpItems = listOf(jellyfinEpisode("ep-7")),
                ),
            )
        }
        store.openWatchlistEntry(
            VodWatchlistItem(
                profileId = store.uiState.value.activeProfile.id, itemKey = "jellyfin:show-1", itemKind = "jellyfin_series",
                itemId = "show-1", sourceId = "jellyfin", title = "Dark Harbor",
            ),
        )
        val detail = assertNotNull(store.uiState.value.jellyfin.selectedDetailItem)
        assertEquals("show-1", detail.id)
        assertEquals("Series", detail.type)
        assertEquals("", store.uiState.value.jellyfin.searchQuery)
    }

    // ==================== P1-11 & P1-20: Backup Lock Release, Biometric Reset & 11 Settings ====================

    @Test
    fun p1_11_and_p1_20_backupRoundTrips11SettingsNeverRestoresBiometricAndReportsProfileFavorites() = runIsolatedStoreTest { store, db, _, prefs, _, platform ->
        val src = PlaylistSourceEntity(
            id = "src-bkp",
            name = "Backup IPTV",
            sourceType = SourceType.M3U_PLAYLIST.name,
            classificationMode = ClassificationMode.RAW_PROVIDER_SMART_FILTER.name,
            enabled = true,
        )
        val ch = ChannelEntity(channelId = "ch-bkp-1", sourceId = src.id, streamRef = "http://example.com/1.m3u8", title = "Channel 1")
        db.playlistSourceDao().upsert(src)
        db.channelDao().insertBatch(listOf(ch))
        db.favoriteDao().upsert(FavoriteChannelEntity(channelId = ch.channelId, profileId = UserProfileEntity.DEFAULT_ID, sortOrder = 1))
        store.uiStateAccess.update {
            it.copy(
                sources = listOf(src),
                allEnabledChannels = listOf(ch),
                visibleChannels = listOf(ch),
            )
        }

        store.setAudioGainPercent(155)
        store.setPlaybackEnginePreference(PlaybackEnginePreference.COMPATIBILITY)
        store.setDoviProfile7Mode(DoviProfile7Mode.PASS_RAW)
        store.setPgsHdrBrightnessPercent(85)
        store.setUseLibassForAss(false)
        store.setForceTrueHdPassthrough(true)
        store.setPlexAudioPassthroughCodecs(setOf(PlexAudioPassthroughCodec.AC3, PlexAudioPassthroughCodec.EAC3))
        store.setPlexSubtitlePolicy(PlexSubtitlePolicy.ALLOW_BURN_IF_FORCED)
        store.setIntroDbEnabled(true)
        store.setParentalIdleRelockMinutes(30)
        store.setTvGuideGridMode(false)

        val exportedJson = store.exportBackupJson(includeCredentials = false)
        val decoded = ConfigBackupCodec.decodeJson(exportedJson)
        assertEquals(155, decoded.settings.audioGainPercent)
        assertEquals(PlaybackEnginePreference.COMPATIBILITY.name, decoded.settings.playbackEnginePreference)
        assertEquals(DoviProfile7Mode.PASS_RAW.name, decoded.settings.doviProfile7Mode)
        assertEquals(85, decoded.settings.pgsHdrBrightnessPercent)
        assertFalse(decoded.settings.useLibassForAss)
        assertTrue(decoded.settings.forceTrueHdPassthrough)
        assertEquals(setOf("AC3", "EAC3"), decoded.settings.plexAudioPassthroughCodecs?.toSet())
        assertEquals(PlexSubtitlePolicy.ALLOW_BURN_IF_FORCED.name, decoded.settings.plexSubtitlePolicy)
        assertTrue(decoded.settings.introDbEnabled)
        assertEquals(30, decoded.settings.parentalIdleRelockMinutes)
        assertEquals(false, decoded.settings.tvGuideGridMode)

        store.uiStateAccess.update { it.copy(biometricParentalEnabled = true) }
        val payloadWithBio = decoded.copy(
            settings = decoded.settings.copy(biometricParentalEnabled = true),
            uxSettings = null,
        )
        val forgedJson = Json { encodeDefaults = true }.encodeToString(DialbirdBackupPayload.serializer(), payloadWithBio)

        val passphrase = "local-backup-test-only"
        val withCredentials = store.exportBackupJson(includeCredentials = true, passphrase = passphrase)
        store.setAudioGainPercent(100)
        store.setPlaybackEnginePreference(PlaybackEnginePreference.AUTO)
        store.setDoviProfile7Mode(DoviProfile7Mode.FORCE_HDR10)
        store.setPgsHdrBrightnessPercent(100)
        store.setUseLibassForAss(true)
        store.setForceTrueHdPassthrough(false)
        store.setPlexAudioPassthroughCodecs(setOf(PlexAudioPassthroughCodec.AC3))
        store.setPlexSubtitlePolicy(PlexSubtitlePolicy.CLIENT_SIDE_NEVER_BURN)
        store.setIntroDbEnabled(false)
        store.setParentalIdleRelockMinutes(15)
        store.setTvGuideGridMode(true)
        store.importBackupJson(forgedJson)
        assertFalse(store.configMutex.isLocked)
        assertFalse(SyncRepository.globalSyncMutex.isLocked)
        assertFalse(store.uiState.value.biometricParentalEnabled)
        assertFalse(prefs.getBoolean("biometric_parental_enabled", true))
        assertTrue(platform.biometricKeyDeletedCount >= 1)
        assertEquals(155, store.uiState.value.audioGainPercent)
        assertEquals(PlaybackEnginePreference.COMPATIBILITY, store.uiState.value.playbackEnginePreference)
        assertEquals(DoviProfile7Mode.PASS_RAW, store.uiState.value.doviProfile7Mode)
        assertEquals(85, store.uiState.value.pgsHdrBrightnessPercent)
        assertFalse(store.uiState.value.useLibassForAss)
        assertTrue(store.uiState.value.forceTrueHdPassthrough)
        assertEquals(setOf(PlexAudioPassthroughCodec.AC3, PlexAudioPassthroughCodec.EAC3), store.uiState.value.plexAudioPassthroughCodecs)
        assertEquals(PlexSubtitlePolicy.ALLOW_BURN_IF_FORCED, store.uiState.value.plexSubtitlePolicy)
        assertTrue(store.uiState.value.introDbEnabled)
        assertEquals(30, store.uiState.value.parentalIdleRelockMinutes)
        assertFalse(store.uiState.value.tvGuideGridMode)
        val restored = store.importBackupJson(withCredentials, passphrase = passphrase)
        assertTrue("FAVORITES#1" in restored, restored)
    }

    // ==================== P1-13: Non-Plex VOD EOF Completion ====================

    @Test
    fun p1_13_nonPlexVodCleanEofWithZeroDurationStartsUpNextCountdown() = runIsolatedStoreTest { store, _, engine, _, _, _ ->
        val ep1 = VodEpisodeItem(id = "ep-1", seasonNumber = 1, episodeNumber = 1, title = "Pilot", streamRef = "http://example.com/e1.mp4")
        val ep2 = VodEpisodeItem(id = "ep-2", seasonNumber = 1, episodeNumber = 2, title = "Second", streamRef = "http://example.com/e2.mp4")
        val series = VodCatalogItem(id = "ser-1", sourceId = "src-vod", kind = VodKind.SERIES, title = "Show", categoryId = "1", categoryName = "Drama")
        store.activeTarget = ActivePlaybackTarget.IptvVodItem(item = series, episode = ep1, nextEpisode = ep2, episodeQueue = listOf(ep1, ep2))
        engine.seedSlotState(PlayerSlotState(slotId = 0, channelId = ep1.id, isLive = false, status = SlotPlaybackStatus.READY, playWhenReady = true, isPlaying = true, prepGen = 1L))
        engine.slotPositions[0] = 60_000L
        engine.slotDurations[0] = 0L
        store.uiStateAccess.update {
            it.copy(
                autoPlayNextEpisode = true,
                singlePlayer = ActivePlaybackState(
                    isSinglePlayerOpen = true,
                    activeChannelId = ep1.id,
                    activeSourceId = "src-vod",
                    isLiveStream = false,
                    title = "Pilot",
                    hasNextEpisode = true,
                    nextEpisodeTitle = "Second",
                ),
            )
        }

        engine.emitStreamEnded(0)
        assertTrue(awaitCondition { store.uiState.value.singlePlayer.upNextCountdownSec > 0 })
        assertNull(store.uiState.value.singlePlayer.errorMessage)
    }

    // ==================== P1-15: IPTV VOD Engine Config ====================

    @Test
    fun p1_15_iptvVodPlaybackUsesPerChannelEngineConfig() = runIsolatedStoreTest { store, _, engine, _, secrets, _ ->
        val src = PlaylistSourceEntity(
            id = "src-vod",
            name = "Xtream VOD",
            sourceType = SourceType.XTREAM.name,
            classificationMode = ClassificationMode.RAW_PROVIDER_SMART_FILTER.name,
            enabled = true,
        )
        secrets.setSecrets(src.id, SourceSecrets(xtreamBaseUrl = "https://vod.example.com", xtreamUsername = "u", xtreamPassword = "p"))
        val movie = VodCatalogItem(
            id = "mv-42",
            sourceId = src.id,
            kind = VodKind.MOVIE,
            title = "Space Movie",
            categoryId = "cat-1",
            categoryName = "Sci-Fi",
            streamRef = "42",
            containerExt = "mp4",
        )
        store.uiStateAccess.update {
            it.copy(
                enabledModules = EnabledAppModules(iptvLive = true, iptvVod = true),
                iptvVodEnabled = true,
                sources = listOf(src),
                channelPrefs = mapOf(
                    movie.id to ChannelPrefEntity(
                        channelId = movie.id,
                        preferredVideoDecoder = VideoDecoderMode.SOFTWARE.name,
                        audioGainPercent = 165,
                    ),
                ),
            )
        }

        store.openIptvVodPlayback(movie)
        assertTrue(awaitCondition { engine.openCalls.isNotEmpty() })
        val opened = engine.openCalls.last()
        assertEquals(VideoDecoderMode.SOFTWARE, opened.config.engineConfig.videoDecoderMode)
        assertEquals(165, opened.config.engineConfig.audioGainPercent)
    }

    // ==================== P1-16: Multi-Part Plex Title Time Skip & Auto-Skip ====================

    @Test
    fun p1_16_multiPartPlexSkipAndAutoSkipUseTitleTimeWithoutDoubleOffset() = runIsolatedStoreTest { store, _, engine, _, _, _ ->
        val part1 = PlexMediaPart(id = 1L, key = "/library/parts/1/file.mkv", durationMs = 600_000L)
        val part2 = PlexMediaPart(id = 2L, key = "/library/parts/2/file.mkv", durationMs = 600_000L)
        val item = PlexMediaItem(
            ratingKey = "900",
            key = "/library/metadata/900",
            type = "movie",
            title = "Two-Part Epic",
            durationMs = 1_200_000L,
            media = listOf(PlexMediaVersion(id = 10L, parts = listOf(part1, part2), selected = true)),
        )
        val plan = PlexPlaybackPlan(
            ratingKey = "900",
            sessionIdentifier = "sess-mp",
            playbackMode = PlexPlaybackMode.FORCE_DIRECT_PLAY,
            routeTier = PlexRouteTier.LAN_HTTP,
            primaryUrl = "http://192.168.1.50:32400/library/parts/2/file.mkv",
            isDirectPlay = true,
            partSpan = PlexPartSpan(
                mediaId = 10L,
                partId = 2L,
                startMs = 600_000L,
                durationMs = 600_000L,
                totalMs = 1_200_000L,
            ),
            activePartId = 2L,
        )
        val introOnPart2 = JellyfinMediaSegment(
            id = "seg-1",
            type = MediaSegmentType.INTRO,
            startMs = 620_000L,
            endMs = 680_000L,
        )
        store.activeTarget = ActivePlaybackTarget.PlexItemTarget(item = item, plan = plan)
        engine.seedSlotState(PlayerSlotState(slotId = 0, channelId = "plex:900", isLive = false, status = SlotPlaybackStatus.READY, isPlaying = true, prepGen = 1L))
        engine.slotPositions[0] = 30_000L
        engine.slotDurations[0] = 600_000L
        store.uiStateAccess.update {
            it.copy(
                jellyfinSkipMode = JellyfinSkipSegmentMode.AUTO_SKIP,
                singlePlayer = ActivePlaybackState(
                    isSinglePlayerOpen = true,
                    activeChannelId = "plex:900",
                    isLiveStream = false,
                    isPlexPlayback = true,
                    activeMediaSegments = listOf(introOnPart2),
                ),
            )
        }

        store.skipActiveMediaSegment()
        assertEquals(80_000L, engine.seekCalls.last().second)

        engine.seekCalls.clear()
        engine.slotPositions[0] = 30_000L
        val skippedTitle = store.evaluateJellyfinAutoSkipAtPosition(630_000L)
        assertNotNull(skippedTitle)
        assertEquals(80_000L, engine.seekCalls.last().second)
    }

    @Test
    fun providerFlagsAreFilteredBeforeWatchlistReloadAndEditPublication() =
        runIsolatedStoreTest { store, _, _, prefs, _, _ ->
            val owner = store.uiState.value.activeProfile.id
            fun entry(id: String, flag: Boolean?) = VodWatchlistItem(
                profileId = owner, itemKey = "iptv_movie:source:$id", itemKind = "iptv_movie",
                itemId = id, sourceId = "source", title = "Feature $id", isAdult = flag,
            )
            val rows = listOf(entry("1", true), entry("2", null), entry("3", false))
            UxPreferencesStore.replaceVodWatchlistAll(prefs, rows + entry("4", false).copy(profileId = "other"))
            store.submitParentPin("4321", create = true)
            store.changeParentRules(store.uiState.value.parent.copy(blockAdult = true, lockReplays = false))
            store.uiStateAccess.update {
                it.copy(
                    enabledModules = EnabledAppModules(iptvLive = true, iptvVod = true),
                    modulesConfigured = true,
                    vodWatchlist = rows,
                    iptvVod = it.iptvVod.copy(
                        categories = listOf(VodCategory("a", "Features", VodKind.MOVIE, isAdult = true)),
                        selectedCategoryId = "a",
                    ),
                )
            }
            store.lockParentalControls()
            assertTrue(store.uiState.value.iptvVod.categories.isEmpty())
            assertNull(store.uiState.value.iptvVod.selectedCategoryId)
            // Exercise the two publishers directly, before any later projection can mask a leak.
            store.uxPersonalization.reloadUxAndProfilePrefs(owner)
            assertEquals(listOf("3"), store.uiState.value.vodWatchlist.map { it.itemId })
            assertTrue(store.uxPersonalization.toggleVodWatchlist(entry("5", false)))
            assertEquals(setOf("3", "5"), store.uiState.value.vodWatchlist.map { it.itemId }.toSet())
            store.uxPersonalization.reloadUxAndProfilePrefs("other")
            assertEquals(setOf("3", "5"), store.uiState.value.vodWatchlist.map { it.itemId }.toSet())
            assertNull(store.submitParentPin("4321", create = false))
            assertEquals(setOf("1", "2", "3", "5"), store.uiState.value.vodWatchlist.map { it.itemId }.toSet())
        }

    // ==================== P1-19: Watchlist Partial Restore on Unlock ====================

    @Test
    fun p1_19_applyParentRulesRestoresFullWatchlistOnUnlockEvenWhenNonEmpty() = runIsolatedStoreTest { store, _, _, prefs, _, _ ->
        val safeItem = VodWatchlistItem(
            profileId = UserProfileEntity.DEFAULT_ID,
            itemKey = "movie:src1:1",
            itemKind = "MOVIE",
            itemId = "1",
            sourceId = "src1",
            title = "G Movie",
            categoryName = "Family",
            contentRating = "G",
        )
        val adultItem = VodWatchlistItem(
            profileId = UserProfileEntity.DEFAULT_ID,
            itemKey = "movie:src1:2",
            itemKind = "MOVIE",
            itemId = "2",
            sourceId = "src1",
            title = "R Movie",
            categoryName = "Action",
            contentRating = "R",
        )
        UxPreferencesStore.replaceVodWatchlistAll(prefs, listOf(safeItem, adultItem))
        store.uiStateAccess.update {
            it.copy(
                enabledModules = EnabledAppModules(iptvLive = true, iptvVod = true),
                modulesConfigured = true,
                vodWatchlist = listOf(safeItem, adultItem),
            )
        }
        store.submitParentPin("4321", create = true)
        store.changeParentRules(store.uiState.value.parent.copy(maxRating = "PG"))
        store.lockParentalControls()

        assertEquals(listOf("1"), store.uiState.value.vodWatchlist.map { it.itemId })

        assertNull(store.submitParentPin("4321", create = false))
        assertEquals(setOf("1", "2"), store.uiState.value.vodWatchlist.map { it.itemId }.toSet())
    }

    // ==================== P1-20: Module Disable Stops Offline & Cast + DeepLink + External Progress ====================

    @Test
    fun p1_20_disablingModuleStopsActiveOfflineDownloadAndCast() {
        val castDisconnects = AtomicInteger(0)
        val fakeCastFactory: (com.dialbird.app.vm.core.CastStoreOps) -> CastBridge = { ops ->
            object : CastBridge by CastBridge.NoOp {
                private var currentTarget: ActivePlaybackTarget? = ActivePlaybackTarget.IptvVodItem(
                    item = VodCatalogItem(id = "v1", sourceId = "s1", kind = VodKind.MOVIE, title = "M", categoryId = "c", categoryName = "Cat"),
                )
                override val activeCastTarget: ActivePlaybackTarget? get() = currentTarget
                override val isConnectingOrConnected: Boolean get() = currentTarget != null
                override fun disconnectCast() {
                    castDisconnects.incrementAndGet()
                    currentTarget = null
                    ops.ui.update { it.copy(cast = CastSessionUiState()) }
                }
                override fun stopCastPlaybackIfMatches(predicate: (ActivePlaybackTarget?) -> Boolean) {
                    if (predicate(currentTarget)) disconnectCast()
                }
            }
        }
        runIsolatedStoreTest(castBridgeFactory = fakeCastFactory) { store, _, engine, _, _, _ ->
            store.uiStateAccess.update {
                it.copy(
                    modulesConfigured = true,
                    enabledModules = EnabledAppModules(iptvLive = true, iptvVod = true),
                    cast = CastSessionUiState(connectionState = CastConnectionState.CONNECTED),
                )
            }
            val dl = VodDownloadEntity(
                downloadId = "dl-1",
                profileId = UserProfileEntity.DEFAULT_ID,
                sourceId = "src-1",
                itemKind = "MOVIE",
                itemId = "m1",
                title = "Offline Movie",
                streamRef = "http://example.com/m1.mp4",
                localPath = "/tmp/m1.mp4",
                status = VodDownloadEntity.STATUS_COMPLETED,
            )
            store.singlePlayback.activeOfflineDownload = dl
            engine.seedSlotState(PlayerSlotState(slotId = 0, channelId = dl.downloadId, isLive = false, status = SlotPlaybackStatus.READY))
            store.uiStateAccess.update {
                it.copy(singlePlayer = ActivePlaybackState(isSinglePlayerOpen = true, activeChannelId = dl.downloadId, isOfflinePlayback = true))
            }

            store.setEnabledAppModules(EnabledAppModules(iptvLive = true, iptvVod = false))
            assertNull(store.singlePlayback.activeOfflineDownload)
            assertFalse(store.uiState.value.singlePlayer.isSinglePlayerOpen)
            assertTrue(castDisconnects.get() >= 1)
        }
    }

    @Test
    fun finishedJellyfinDownloadIsQueuedForTheAccountThatDownloadedIt() = runIsolatedStoreTest { store, db, _, _, _, _ ->
        store.singlePlayback.activeOfflineDownload = VodDownloadEntity(
            downloadId = "dl-jf",
            profileId = UserProfileEntity.DEFAULT_ID,
            sourceId = "jellyfin",
            itemKind = "jellyfin_movie",
            itemId = "jf-1",
            title = "Offline Film",
            streamRef = "",
            localPath = "/tmp/jf-1.mp4",
            status = VodDownloadEntity.STATUS_COMPLETED,
            markersJson = OfflineDownloadMetadataCodec.encode(serverIdentity = "http://media.example.com:8096", userIdentity = "u1"),
        )
        store.singlePlayback.progress.persistCurrentNonLiveProgress(markCompleted = true)
        val row = withTimeout(5_000) {
            var found = db.plexOfflineProgressOutboxDao().getPending().firstOrNull()
            while (found == null) {
                delay(15)
                found = db.plexOfflineProgressOutboxDao().getPending().firstOrNull()
            }
            found
        }
        assertEquals(PlexOfflineOutboxSyncer.jellyfinServerId("http://media.example.com:8096/"), row.serverMachineId)
        assertEquals(listOf("u1", "jf-1"), listOf(row.plexUserUuid, row.ratingKey))
        assertTrue(row.markedWatched)
    }

    @Test
    fun p1_20_and_appP1_13_and_appP2_7_offlineDeepLinkAndExternalWatchProgress() = runIsolatedStoreTest { store, db, _, _, _, _ ->
        val tmpFile = File.createTempFile("dialbird-dl-", ".mp4")
        tmpFile.writeBytes(byteArrayOf(0, 1, 2, 3))
        try {
            val dl = VodDownloadEntity(
                downloadId = "dl-deep-1",
                profileId = UserProfileEntity.DEFAULT_ID,
                sourceId = "src-1",
                itemKind = "MOVIE",
                itemId = "m9",
                title = "Deep Linked Movie",
                streamRef = "http://example.com/m9.mp4",
                localPath = tmpFile.absolutePath,
                status = VodDownloadEntity.STATUS_COMPLETED,
            )
            db.vodDownloadDao().upsert(dl)
            store.uiStateAccess.update {
                it.copy(
                    onboardingCompleted = true,
                    showOnboardingOverlay = false,
                    enabledModules = EnabledAppModules(iptvLive = true, iptvVod = true),
                    vodDownloads = listOf(dl),
                )
            }

            store.handleDeepLinkOfflineVod(dl.downloadId)
            assertTrue(awaitCondition { store.uiState.value.singlePlayer.isSinglePlayerOpen && store.uiState.value.singlePlayer.isOfflinePlayback })

            store.recordExternalWatchProgress(
                profileId = UserProfileEntity.DEFAULT_ID,
                itemType = "iptv_vod",
                itemId = "m9",
                title = "Deep Linked Movie",
                channelId = null,
                positionMs = 45_000L,
                durationMs = 120_000L,
                completed = false,
            )
            assertTrue(
                awaitCondition {
                    val saved = db.playbackProgressDao().getByKey(
                        PlaybackProgressEntity.buildKey("iptv_vod", "m9"),
                        UserProfileEntity.DEFAULT_ID,
                    )
                    saved != null && saved.positionMs == 45_000L
                },
            )
        } finally {
            tmpFile.delete()
        }
    }

    @Test
    fun p1_20_deferredOnForegroundStartRunsOnlyAfterSeedBootstrapAndProfileInit() {
        val bootstrapGate = AtomicBoolean(false)
        val bootstrapDone = AtomicBoolean(false)
        runIsolatedStoreTest(
            autoStartStartupLoads = true,
            initialCustomSeedPresent = true,
            runCustomSeedBootstrap = {
                while (!bootstrapGate.get()) delay(15L)
                bootstrapDone.set(true)
                CustomSeedBootstrapResult(state = CustomSeedBootstrapState.NONE_OR_DONE)
            },
        ) { store, _, _, _, _, _ ->
            store.onForegroundStart()
            assertTrue(store.hostLifecycle.deferredForegroundStartPending)
            assertFalse(store.hostLifecycle.hasCompletedSeedBootstrapGate)

            bootstrapGate.set(true)
            assertTrue(awaitCondition(timeoutMs = 5_000L) { store.hostLifecycle.hasCompletedSeedBootstrapGate && !store.hostLifecycle.deferredForegroundStartPending })
            assertTrue(bootstrapDone.get())
        }
    }

    // ==================== P2-02 / P2-07: Sliced Flows, 100% Audio Gain Override & Secret Redaction ====================

    @Test
    fun p2_07_perChannel100PercentAudioGainOverrides150PercentGlobalGain() = runIsolatedStoreTest { store, db, _, _, _, _ ->
        val ch = ChannelEntity(channelId = "ch-gain", sourceId = "src-1", streamRef = "1", title = "Loud Channel")
        db.channelDao().insertBatch(listOf(ch))
        store.catalogProjection.catalogIndex = com.dialbird.app.store.CatalogIndex(listOf(ch))
        store.uiStateAccess.update { it.copy(allEnabledChannels = listOf(ch), visibleChannels = listOf(ch)) }

        store.setAudioGainPercent(150)
        assertEquals(150, store.currentEngineConfig(ch.channelId).audioGainPercent)

        store.setAudioGainPercent(100, channelId = ch.channelId)
        assertTrue(awaitCondition { db.channelPrefDao().getById(ch.channelId)?.audioGainPercent == -100 })
        val pref = db.channelPrefDao().getById(ch.channelId)!!
        store.uiStateAccess.update { it.copy(channelPrefs = mapOf(ch.channelId to pref)) }
        assertEquals(100, store.currentEngineConfig(ch.channelId).audioGainPercent)
    }

    @Test
    fun p2_07_diagnosticSecretRedactionAndOnClearedFlush() = runIsolatedStoreTest { store, _, _, _, _, platform ->
        store.setPgsHdrBrightnessPercent(85)
        assertEquals(85, store.uiState.value.pgsHdrBrightnessPercent)

        StreamUrlResolver.updateActiveConfiguredSecrets(
            allSecrets = emptyList(),
            extraSecrets = setOf("SuperSecretToken99"),
        )
        try {
            val redacted = platform.redactDiagnosticText("url=https://host/live?pass=supersecrettoken99")
            assertFalse(redacted.contains("supersecrettoken99", ignoreCase = true))
        } finally {
            StreamUrlResolver.updateActiveConfiguredSecrets(allSecrets = emptyList())
        }

        val flushesBefore = platform.flushPlatformStoresCount
        store.onCleared()
        assertTrue(platform.flushPlatformStoresCount > flushesBefore)
    }

    @Test
    fun cvm02_applyLiveAvEngineSettingsUsesMultiViewTileCountAndFitForSlot0Tile() = runIsolatedStoreTest { store, _, engine, _, _, _ ->
        val ch0 = ChannelEntity(channelId = "mv-0", sourceId = "src-1", streamRef = "1", title = "Tile 0")
        val ch1 = ChannelEntity(channelId = "mv-1", sourceId = "src-1", streamRef = "2", title = "Tile 1")
        engine.seedSlotState(
            PlayerSlotState(
                slotId = 0,
                channelId = ch0.channelId,
                isMultiView = true,
                status = SlotPlaybackStatus.READY,
                isPlaying = true,
            ),
        )
        engine.seedSlotState(
            PlayerSlotState(
                slotId = 1,
                channelId = ch1.channelId,
                isMultiView = true,
                status = SlotPlaybackStatus.READY,
                isPlaying = true,
            ),
        )
        store.uiStateAccess.update {
            it.copy(
                singlePlayer = it.singlePlayer.copy(aspectMode = VideoAspectMode.FILL),
                multiView = MultiViewUiState(tileChannels = listOf(ch0, ch1)),
            )
        }
        engine.liveSettingsCalls.clear()

        store.setStereoDownmix(true)

        val slot0Calls = engine.liveSettingsCalls.filter { it.slotId == 0 }
        val slot1Calls = engine.liveSettingsCalls.filter { it.slotId == 1 }
        assertEquals(1, slot0Calls.size)
        assertEquals(1, slot1Calls.size)
        assertEquals(VideoAspectMode.FIT, slot0Calls.single().aspectMode)
        assertEquals(2, slot0Calls.single().config.multiViewTileCount)
        assertEquals(VideoAspectMode.FIT, slot1Calls.single().aspectMode)
        assertEquals(2, slot1Calls.single().config.multiViewTileCount)
    }

    @Test
    fun cvm04_disablingIptvVodPersistsModulesAndEnsuresValidSelection() {
        val prefs = InMemoryPreferencesStore()
        runIsolatedStoreTest(prefs = prefs) { store, _, _, _, _, _ ->
            store.uiStateAccess.update {
                it.copy(
                    enabledModules = EnabledAppModules(
                        iptvLive = false,
                        sportsHub = false,
                        dvrRecordings = false,
                        iptvVod = true,
                        plex = false,
                        jellyfin = false,
                    ),
                    iptvVodEnabled = true,
                    iptvVod = IptvVodUiState(selectedSourceId = "src-vod", searchQuery = "action"),
                    activeSection = NavSection.VOD_LIBRARY,
                )
            }

            store.setEnabledAppModules(store.uiState.value.enabledModules.copy(iptvVod = false))

            val st = store.uiState.value
            assertFalse(st.iptvVodEnabled)
            assertFalse(st.enabledModules.iptvVod)
            assertTrue(st.enabledModules.iptvLive)
            assertTrue(st.modulesConfigured)
            assertEquals(IptvVodUiState(), st.iptvVod)
            assertEquals(NavSection.HOME, st.activeSection)
            val persisted = ModuleGatingPolicy.readPersistedModulesOrNull(prefs)
            assertNotNull(persisted)
            assertFalse(persisted.iptvVod)
            assertTrue(persisted.iptvLive)
        }
    }

    @Test
    fun enablingIptvVodPersistsModulesAndKeepsStateAndSection() {
        val prefs = InMemoryPreferencesStore()
        runIsolatedStoreTest(prefs = prefs) { store, _, _, _, _, _ ->
            val vodState = IptvVodUiState(selectedSourceId = "src-vod", searchQuery = "q")
            val source = PlaylistSourceEntity(
                id = "src-vod", name = "VOD", sourceType = SourceType.M3U_PLAYLIST.name,
                classificationMode = ClassificationMode.RAW_PROVIDER_SMART_FILTER.name, enabled = true,
            )
            store.uiStateAccess.update {
                it.copy(
                    enabledModules = EnabledAppModules(iptvLive = true, iptvVod = false),
                    iptvVodEnabled = false,
                    sources = listOf(source),
                    iptvVod = vodState,
                    activeSection = NavSection.VOD_LIBRARY,
                )
            }

            store.setEnabledAppModules(store.uiState.value.enabledModules.copy(iptvVod = true))

            val st = store.uiState.value
            assertTrue(st.iptvVodEnabled)
            assertTrue(st.enabledModules.iptvVod)
            assertEquals(vodState, st.iptvVod)
            assertEquals(NavSection.VOD_LIBRARY, st.activeSection)
            assertEquals(true, ModuleGatingPolicy.readPersistedModulesOrNull(prefs)?.iptvVod)
        }
    }

    @Test
    fun cvm08_applyParentRulesClearsUpcomingFollowedMatchesWhenRestricted() = runIsolatedStoreTest { store, _, _, _, _, _ ->
        store.submitParentPin("2468", create = true)
        store.uiStateAccess.update {
            it.copy(
                upcomingFollowedMatches = listOf(
                    FollowedProgrammeMatch(
                        ruleId = "r1",
                        channelId = "ch-1",
                        channelTitle = "News HD",
                        programTitle = "Evening News",
                        startEpochSec = 100_000L,
                        endEpochSec = 103_600L,
                    ),
                ),
            )
        }
        store.lockParentalControls()
        assertTrue(store.uiState.value.upcomingFollowedMatches.isEmpty())
    }

    @Test
    fun cvm11_compiledProfileChannelFilterMatchesAllowsChannelSemantics() {
        val profile = UserProfileEntity(
            id = "p-filter",
            name = "Filtered",
            isKidsProfile = false,
            allowedGroupsJson = """["News","Sports"]""",
            countryFilterJson = """{"mode":"INCLUDE_ONLY","includeUntagged":false,"allowedCountries":["US"]}""",
        )
        val predicate = ProfileController.compileChannelFilter(profile)
        val channels = listOf(
            ChannelEntity(channelId = "1", sourceId = "s", streamRef = "1", title = "US: News 1", bucket = "news", rawGroup = "US | News"),
            ChannelEntity(channelId = "2", sourceId = "s", streamRef = "2", title = "UK: News 1", bucket = "News", rawGroup = "UK | News"),
            ChannelEntity(channelId = "3", sourceId = "s", streamRef = "3", title = "US: Movies 1", bucket = "Movies", rawGroup = "US | Movies"),
            ChannelEntity(channelId = "4", sourceId = "s", streamRef = "4", title = "US: Custom", bucket = "Movies", rawGroup = "US | Movies"),
        )
        for (ch in channels) {
            val customGroup = if (ch.channelId == "4") "SPORTS" else null
            assertEquals(
                ProfileController.allowsChannel(ch, profile, customGroup = customGroup, sourceType = SourceType.M3U_PLAYLIST.name),
                predicate.allows(ch, customGroup = customGroup, sourceType = SourceType.M3U_PLAYLIST.name),
            )
        }
    }
}
