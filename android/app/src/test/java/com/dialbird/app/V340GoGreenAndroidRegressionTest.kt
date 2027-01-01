package com.dialbird.app

import android.view.KeyEvent
import androidx.fragment.app.FragmentActivity
import com.dialbird.app.cast.CastConnectionState
import com.dialbird.app.cast.CastErrorReason
import com.dialbird.app.cast.CastLease
import com.dialbird.app.cast.CastMediaPayload
import com.dialbird.app.cast.CastPlaybackProgress
import com.dialbird.app.cast.CastSessionUiState
import com.dialbird.app.cast.CastTargetRef
import com.dialbird.app.cast.CastPlanResult
import com.dialbird.app.cast.CastStreamPlanner
import com.dialbird.app.data.config.ParentRules
import com.dialbird.app.data.config.PlexConfig
import com.dialbird.app.data.config.SmbDvrConfig
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.ChannelPrefEntity
import com.dialbird.app.data.db.ClassificationMode
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.db.SourceType
import com.dialbird.app.data.db.SportsReplayEntity
import com.dialbird.app.data.db.UserProfileEntity
import com.dialbird.app.data.sync.PlaybackActivityGate
import com.dialbird.app.plex.PlexMediaItem
import com.dialbird.app.player.AndroidMpvPlaybackEngine
import com.dialbird.app.player.IptvPlayerPool
import com.dialbird.app.player.MpvOptionsBuilder
import com.dialbird.app.player.MpvSurfaceCoordinator
import com.dialbird.app.player.api.ExternalSubtitleConfig
import com.dialbird.app.data.config.ResolvedPlaybackRequest
import com.dialbird.app.recording.PlexSmbMedia3DataSource
import com.dialbird.app.recording.StreamCapacity
import com.dialbird.app.tvhome.TvHomeChannelPublisher
import com.dialbird.app.vm.CastHost
import com.dialbird.app.vm.CastSessionController
import com.dialbird.app.vm.ToastController
import com.dialbird.app.vm.core.CastDevice
import com.dialbird.app.vm.core.CastPrefs
import com.dialbird.app.vm.core.PlaybackHost
import com.dialbird.app.vm.core.Strings
import com.dialbird.app.vm.core.UiStateAccess
import com.dialbird.app.vm.core.VmPluralKey
import com.dialbird.app.vm.core.VmStringKey
import com.dialbird.app.vod.VodCatalogItem
import com.dialbird.app.vod.VodDownloadService
import com.dialbird.app.vod.VodEpisodeItem
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class V340GoGreenAndroidRegressionTest {
    private val dispatcher = StandardTestDispatcher()

    @Before
    fun setUp() {
        Dispatchers.setMain(dispatcher)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
        PlaybackActivityGate.resetForTests()
        VodDownloadService.setRunningForTest(false)
    }

    // -------------------------------------------------------------------------
    // B100: PlexSmbMedia3DataSource.resolveReadOnlySmbConfig host allowlist
    // -------------------------------------------------------------------------
    @Test
    fun plexSmbResolveReadOnlySmbConfigRejectsUntrustedUriHostOverrideAndAcceptsAuthorizedHost() {
        val plexCfg = PlexConfig(
            enabled = true,
            accountToken = "tok",
            smbHostOverride = "192.168.0.50",
            lanBaseUrls = listOf("https://192-168-0-50.abc.plex.direct:32400"),
            smbUsername = "media",
            smbPassword = "secret",
        )
        val fallbackCfg = SmbDvrConfig(
            enabled = true,
            host = "192.168.0.60",
            share = "DVR",
            username = "dvr",
            password = "pw",
        )

        val untrusted = PlexSmbMedia3DataSource.resolveReadOnlySmbConfig(
            shareName = "Movies",
            plexConfig = plexCfg,
            fallbackSmbDvrConfig = fallbackCfg,
            uriHostOverride = "192.168.0.250",
        )
        assertNull("Untrusted uriHostOverride must be rejected fail-closed", untrusted)

        val trustedPlexHost = PlexSmbMedia3DataSource.resolveReadOnlySmbConfig(
            shareName = "Movies",
            plexConfig = plexCfg,
            fallbackSmbDvrConfig = fallbackCfg,
            uriHostOverride = "192.168.0.50",
        )
        assertNotNull(trustedPlexHost)
        assertEquals("192.168.0.50", trustedPlexHost!!.host)
        assertEquals("Movies", trustedPlexHost.share)
    }

    // -------------------------------------------------------------------------
    // B108: VodDownloadService.stopForegroundAndSelf records exact startId
    // -------------------------------------------------------------------------
    @Test
    fun vodDownloadServiceStopForegroundAndSelfRecordsExactStartId() {
        VodDownloadService.setRunningForTest(true)
        val service = VodDownloadService()
        service.stopForegroundAndSelf(77)
        assertEquals(77, service.lastStoppedStartIdForTest)
        assertFalse(VodDownloadService.isRunning)
    }

    // -------------------------------------------------------------------------
    // B103 + B106 + B107: Scoped Cast warning ack, contentHash check, fail-closed cache miss
    // -------------------------------------------------------------------------
    @Test
    fun castSessionControllerScopesWarningAckEnforcesContentHashAndFailsClosedOnCacheMiss() = runTest(dispatcher) {
        val parent = CoroutineScope(SupervisorJob(backgroundScope.coroutineContext[Job]) + dispatcher)
        val uiFlow = MutableStateFlow(
            MainUiState(
                activeProfile = UserProfileEntity(id = "prof_a", name = "Profile A"),
                parent = ParentRules(enabled = false, unlocked = true, lockReplays = false),
                hasLoadedCatalog = true,
            ),
        )
        val ui = object : UiStateAccess {
            override val value: MainUiState get() = uiFlow.value
            override fun update(transform: (MainUiState) -> MainUiState) = uiFlow.update(transform)
        }
        val host = object : CastHost {
            override fun isTargetAllowedByHost(target: ActivePlaybackTarget, rules: ParentRules) = true
            val channels = mapOf("ch-1" to ChannelEntity(channelId = "ch-1", sourceId = "src-1", streamRef = "u", title = "News"))
            override fun isHostForeground() = true
            override fun stopGuidePreview() = Unit
            override fun releaseMultiViewPlayers() = Unit
            override fun requestCastForTarget(target: ActivePlaybackTarget, startPositionMs: Long) = Unit
            override fun executeCastTarget(target: ActivePlaybackTarget, startPositionMs: Long) = Unit
            override fun commitCastSinglePlayerState(target: ActivePlaybackTarget) = Unit
            override fun persistCastNonLiveProgress(markCompleted: Boolean, overridePosMs: Long?, overrideDurMs: Long?, includeJellyfin: Boolean) = Unit
            override fun stopActiveJellyfinSessionIfNeeded(target: ActivePlaybackTarget?, posMs: Long?, isPaused: Boolean) = Unit
            override fun resumeSinglePlayerIfPaused() = Unit
            override fun clearSleepTimer() = Unit
            override fun selectSection(section: NavSection) = Unit
            override fun allowsChannelWithPrefs(channel: ChannelEntity, rules: ParentRules, channelPrefs: Map<String, ChannelPrefEntity>) = true
            override fun updateScoreAlertPolling() = Unit
            override fun hasSlot0() = false
            override fun hasActivePlayback() = false
            override fun rawEnabledChannelsById() = channels
            override fun enabledChannelsById() = channels
            override fun rawReplays() = emptyList<SportsReplayEntity>()
            override fun findResidentIptvVodMatch(st: MainUiState, itemId: String): Pair<VodCatalogItem, VodEpisodeItem?>? = null
        }
        val playback = object : PlaybackHost {
            override var activeTarget: ActivePlaybackTarget? = null
            override fun isSinglePlayerOpen() = false
            override fun closeSinglePlayer() = Unit
            override fun openChannelInSinglePlayer(channel: ChannelEntity, gameId: String?) = Unit
            override fun slot0PositionMs(): Long? = null
            override fun stopCastPlaybackIfMatches(predicate: (ActivePlaybackTarget?) -> Boolean) = Unit
        }
        val device = object : CastDevice {
            val stateFlow = MutableStateFlow(
                CastSessionUiState(isSupported = true, deviceName = "Living Room TV", deviceId = "cast-dev-living"),
            )
            val progressFlow = MutableStateFlow(CastPlaybackProgress())
            override val state: StateFlow<CastSessionUiState> get() = stateFlow
            override val progress: StateFlow<CastPlaybackProgress> get() = progressFlow
            override var onSessionConnected: ((String, Boolean) -> Unit)? = null
            override var onSessionDisconnected: ((Long, Long) -> Unit)? = null
            override var onMediaError: ((CastErrorReason) -> Unit)? = null
            override var onMediaEnded: (() -> Unit)? = null
            override var onMediaCanceled: ((Long, Long) -> Unit)? = null
            override var onRemoteMediaHydrated: ((CastTargetRef?) -> Unit)? = null
            var remoteRef: CastTargetRef? = null
            var remoteHash: String? = null
            var sessionId: String? = "sid-cast-1"
            val disconnects = ArrayList<Boolean>()

            override fun currentRemoteTargetRef() = remoteRef
            override fun currentRemoteContentHash() = remoteHash
            override fun isRemoteMediaIdle() = false
            override fun isAwaitingResumeHydration() = false
            override fun currentSessionId() = sessionId
            override fun initializeIfAllowed(isTvDevice: Boolean) = Unit
            override fun hasActiveRemoteMedia() = true
            override fun load(payload: CastMediaPayload) = true
            override fun togglePlayPause() = Unit
            override fun seekRelative(deltaMs: Long) = Unit
            override fun seekTo(positionMs: Long) = Unit
            override fun setVolume(volume: Double) = Unit
            override fun adjustVolume(delta: Double) = Unit
            override fun toggleMute() = Unit
            override fun stopRemoteMedia() = Unit
            override fun disconnect(stopCasting: Boolean, notifyDisconnected: Boolean) {
                disconnects += stopCasting
                stateFlow.value = stateFlow.value.copy(connectionState = CastConnectionState.DISCONNECTED)
            }
            override fun handleVolumeKeyEvent(event: KeyEvent) = true
            override fun showRoutePicker(activity: FragmentActivity, isDarkPalette: Boolean) = Unit
            override fun release() = Unit
        }
        val scopedAcks = HashSet<String>()
        val prefs = object : CastPrefs {
            var sid: String? = null
            var json: String? = null
            override fun lastCastSessionId() = sid
            override fun lastCastRefJson() = json
            override fun clearLastCastRef() { sid = null; json = null }
            override fun putLastCastRef(json: String, sessionId: String) { this.json = json; sid = sessionId }
            override fun isCastWarningAcknowledged(scopeKey: String) = scopeKey in scopedAcks
            override fun acknowledgeCastWarning(scopeKey: String) { scopedAcks += scopeKey }
        }
        val strings = object : Strings {
            override fun str(key: VmStringKey, vararg args: Any) = key.name
            override fun quantity(key: VmPluralKey, count: Int, vararg args: Any) = key.name
        }

        val controller = CastSessionController(
            parent = parent,
            ui = ui,
            host = host,
            playback = playback,
            castController = device,
            prefs = prefs,
            toasts = ToastController(parent, mainImmediate = dispatcher),
            strings = strings,
            castLease = CastLease(StreamCapacity()),
        )
        try {
            controller.wireCastControllerIfNeeded()
            runCurrent()

            // Warning ack is isolated by (profileId, deviceId) — never friendlyName alone.
            assertFalse(controller.hasAcknowledgedCastWarning())
            controller.acknowledgeCastWarning()
            assertTrue(controller.hasAcknowledgedCastWarning())
            ui.update { it.copy(activeProfile = UserProfileEntity(id = "prof_b", name = "Profile B")) }
            assertFalse("Ack from Profile A must NOT bleed into Profile B", controller.hasAcknowledgedCastWarning())
            ui.update { it.copy(activeProfile = UserProfileEntity(id = "prof_a", name = "Profile A")) }
            device.stateFlow.value = device.stateFlow.value.copy(deviceName = "Living Room TV", deviceId = "cast-dev-rogue")
            assertFalse("Ack from deviceId A must NOT bleed into different deviceId with same friendlyName", controller.hasAcknowledgedCastWarning())
            device.stateFlow.value = device.stateFlow.value.copy(deviceName = "Bedroom TV", deviceId = "cast-dev-bedroom")
            assertFalse("Ack from Living Room TV must NOT bleed into Bedroom TV", controller.hasAcknowledgedCastWarning())

            // B106: Empty or mismatched contentHash must NOT adopt when remoteHash is non-empty; exact match adopts
            device.stateFlow.value = device.stateFlow.value.copy(connectionState = CastConnectionState.CONNECTED)
            device.remoteHash = "hash-remote-nonempty"
            device.onRemoteMediaHydrated!!.invoke(CastTargetRef(type = "live", channelId = "ch-1", sourceId = "src-1", contentHash = ""))
            assertNull("Empty local contentHash must not match non-empty remoteHash", controller.activeCastTarget)
            device.onRemoteMediaHydrated!!.invoke(CastTargetRef(type = "live", channelId = "ch-1", sourceId = "src-1", contentHash = "hash-remote-nonempty"))
            assertNotNull("Matching non-empty contentHash must adopt active target", controller.activeCastTarget)

            // B107: Activate parental lock -> restricted cache-miss VOD fails closed (disconnects, no synthesis)
            controller.disconnectCast()
            ui.update {
                it.copy(
                    parent = ParentRules(enabled = true, unlocked = false, lockReplays = false, maxRating = "PG"),
                    hasLoadedCatalog = true,
                    iptvVodEnabled = true,
                    sources = listOf(
                        PlaylistSourceEntity(
                            id = "src-1",
                            name = "LAN",
                            sourceType = SourceType.M3U_PLAYLIST.name,
                            classificationMode = ClassificationMode.CURATED_PASSTHROUGH.name,
                            enabled = true,
                        ),
                    ),
                )
            }
            device.disconnects.clear()
            device.remoteHash = "hash-vod"
            device.stateFlow.value = device.stateFlow.value.copy(connectionState = CastConnectionState.CONNECTED)
            device.onRemoteMediaHydrated!!.invoke(CastTargetRef(type = "vod", sourceId = "src-1", vodItemId = "missing-999", contentHash = "hash-vod"))
            assertTrue("Restricted cache-miss VOD must fail closed via disconnect", device.disconnects.isNotEmpty())
            assertNull(controller.activeCastTarget)
        } finally {
            controller.onCleared()
            parent.coroutineContext[Job]?.cancel()
        }
    }

    // -------------------------------------------------------------------------
    // B104 + B105: TvHomeChannelPublisher Plex Watch Next rating filter
    // -------------------------------------------------------------------------
    @Test
    fun tvHomeChannelPublisherSelectEligiblePlexWatchNextFiltersContentRatings() {
        val rules = ParentRules(enabled = true, unlocked = false, maxRating = "PG-13")
        val items = listOf(
            PlexMediaItem(
                ratingKey = "10",
                key = "/library/metadata/10",
                type = "movie",
                title = "Family Adventure",
                contentRating = "PG",
                librarySectionTitle = "Movies",
                viewOffsetMs = 60_000L,
                durationMs = 1_000_000L,
            ),
            PlexMediaItem(
                ratingKey = "20",
                key = "/library/metadata/20",
                type = "movie",
                title = "Restricted Thriller",
                contentRating = "R",
                librarySectionTitle = "Movies",
                viewOffsetMs = 60_000L,
                durationMs = 1_000_000L,
            ),
            PlexMediaItem(
                ratingKey = "30",
                key = "/library/metadata/30",
                type = "episode",
                title = "Adult Animation",
                contentRating = "TV-MA",
                librarySectionTitle = "Shows",
                viewOffsetMs = 60_000L,
                durationMs = 1_000_000L,
            ),
        )
        val eligible = TvHomeChannelPublisher.selectEligiblePlexWatchNextItems(
            items = items,
            rules = rules,
            serverMachineId = "srv-1",
            activeProfile = UserProfileEntity(id = "default", name = "Default"),
        )
        assertEquals(listOf("10"), eligible.map { it.ratingKey })
    }

    @Test
    fun androidMpvAudioFocusRetentionVoRestoreAndSmbSubtitleOriginValidation() {
        val tracker = AndroidMpvPlaybackEngine.MpvAudioFocusTracker()
        tracker.onRequestResult(android.media.AudioManager.AUDIOFOCUS_REQUEST_GRANTED)
        assertTrue(tracker.audioFocusRegistered)
        assertTrue(tracker.hasAudioFocus)

        // Transient focus loss marks slot 0 as transiently paused and preserves registration across "pause" echo
        tracker.onTransientLoss()
        tracker.markTransientPaused(0)
        assertFalse(tracker.hasAudioFocus)
        assertTrue(tracker.audioFocusRegistered)
        assertFalse(
            "AUDIOFOCUS_LOSS_TRANSIENT + mpv pause echo must NOT abandon AudioFocusRequest",
            tracker.shouldAbandonOnIdle(shouldHoldFocus = false) { id -> id == 0 },
        )

        // Regaining focus restores slot 0 and keeps focus registered
        val resumedSlots = tracker.onFocusGain()
        assertEquals(setOf(0), resumedSlots)
        assertTrue(tracker.hasAudioFocus)
        assertTrue(tracker.audioFocusRegistered)

        // Permanent loss clears transient holders and permits abandon when idle
        tracker.markTransientPaused(0)
        tracker.onPermanentLoss()
        assertTrue(tracker.shouldAbandonOnIdle(shouldHoldFocus = false) { id -> id == 0 })
        tracker.onAbandoned()
        assertFalse(tracker.audioFocusRegistered)

        // setBackgroundAudioOnly(false) restores activeVo only when nativeSurfaceAttached == true
        assertEquals("gpu-next", MpvSurfaceCoordinator.resolveForegroundRestoreVo(backgroundAudioOnly = false, nativeSurfaceAttached = true, activeVo = "gpu-next"))
        assertNull(MpvSurfaceCoordinator.resolveForegroundRestoreVo(backgroundAudioOnly = true, nativeSurfaceAttached = true, activeVo = "gpu-next"))
        assertNull(MpvSurfaceCoordinator.resolveForegroundRestoreVo(backgroundAudioOnly = false, nativeSurfaceAttached = false, activeVo = "gpu-next"))

        // Plex SMB fallback-origin subtitle validation preserves X-Plex-Token only for the matching PMS origin
        val resolvedWithFallback = ResolvedPlaybackRequest(
            url = "plexsmb://Movies/Film.mkv",
            userAgent = "Dialbird/3.4",
            headers = mapOf(
                IptvPlayerPool.PLEX_SMB_FALLBACK_URL_HEADER to "https://192.168.1.50:32400/library/parts/1/file.mkv",
                "X-Plex-Token" to "secret-tok",
            ),
            allowPrivateLan = true,
        )
        val proxyLoadRequest = ResolvedPlaybackRequest(
            url = "http://127.0.0.1:45678/stream/1",
            userAgent = "Dialbird/3.4",
            headers = emptyMap(),
            allowPrivateLan = true,
        )
        val subMainRequest = MpvOptionsBuilder.resolveSubtitleValidationRequest(resolvedWithFallback, proxyLoadRequest)
        assertEquals("https://192.168.1.50:32400/library/parts/1/file.mkv", subMainRequest.url)
        assertEquals("secret-tok", subMainRequest.headers["X-Plex-Token"])
        assertFalse(subMainRequest.headers.containsKey(IptvPlayerPool.PLEX_SMB_FALLBACK_URL_HEADER))

        val sentTokens = LinkedHashMap<String, String?>()
        val mockSubClient = okhttp3.OkHttpClient.Builder()
            .addInterceptor { chain ->
                sentTokens[chain.request().url.toString()] = chain.request().header("X-Plex-Token")
                okhttp3.Response.Builder()
                    .request(chain.request())
                    .protocol(okhttp3.Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body("".toResponseBody(null))
                    .build()
            }
            .build()
        val validSub = ExternalSubtitleConfig(url = "https://192.168.1.50:32400/library/streams/9.srt", mimeType = "application/x-subrip", language = "en", label = "English")
        val maliciousLanSub = ExternalSubtitleConfig(url = "http://192.168.1.99/evil.srt", mimeType = "application/x-subrip", language = "en", label = "Bad")
        val validated = MpvOptionsBuilder.validateExternalSubtitles(
            subtitles = listOf(validSub, maliciousLanSub),
            mainRequest = subMainRequest,
            mainIsVerifiedLocal = false,
            subtitleHttpClient = mockSubClient,
        )
        assertEquals(listOf("https://192.168.1.50:32400/library/streams/9.srt"), validated.map { it.url })
        assertEquals("secret-tok", sentTokens["https://192.168.1.50:32400/library/streams/9.srt"])
        assertNull(sentTokens["http://192.168.1.99/evil.srt"])

        // A Plex stream takes subtitles only from its own server, also on a public address without private headers.
        val plexSub = validSub.copy(url = "https://203-0-113-20.abc.plex.direct:32400/library/streams/9.srt")
        assertEquals(
            listOf(plexSub.url),
            MpvOptionsBuilder.validateExternalSubtitles(
                subtitles = listOf(plexSub, validSub.copy(url = "https://203.0.113.50/other.srt")),
                mainRequest = ResolvedPlaybackRequest(url = "https://203-0-113-20.abc.plex.direct:32400/a.mkv", userAgent = "Dialbird/3.4"),
                mainIsVerifiedLocal = false,
                subtitleHttpClient = mockSubClient.newBuilder().dns { listOf(java.net.InetAddress.getByName("203.0.113.20")) }.build(),
            ).map { it.url },
        )
    }

    @Test
    fun castStreamPlannerAllowsPublicWellKnownNat64AndRejectsPrivateOrImdsNat64() {
        val publicNat64 = java.net.InetAddress.getByAddress(
            "nat64-public.example",
            byteArrayOf(0x00, 0x64, 0xff.toByte(), 0x9b.toByte(), 0, 0, 0, 0, 0, 0, 0, 0, 93, 184.toByte(), 216.toByte(), 34),
        )
        val privateNat64 = java.net.InetAddress.getByAddress(
            "nat64-lan.example",
            byteArrayOf(0x00, 0x64, 0xff.toByte(), 0x9b.toByte(), 0, 0, 0, 0, 0, 0, 0, 0, 192.toByte(), 168.toByte(), 1, 1),
        )
        val imdsNat64 = java.net.InetAddress.getByAddress(
            "nat64-imds.example",
            byteArrayOf(0x00, 0x64, 0xff.toByte(), 0x9b.toByte(), 0, 0, 0, 0, 0, 0, 0, 0, 169.toByte(), 254.toByte(), 169.toByte(), 254.toByte()),
        )

        val publicPayload = CastMediaPayload(url = "https://nat64-public.example/live/ch1.m3u8", contentType = "application/x-mpegurl", isLive = true, title = "Public NAT64", subtitle = "", artworkUrl = "")
        val publicRes = CastStreamPlanner.verifyResolvedDestinations(publicPayload, allowPrivateLan = false) { arrayOf(publicNat64) }
        assertTrue("Public RFC 6052 Well-Known NAT64 must be allowed: $publicRes", publicRes is CastPlanResult.Ready)

        val lanPayload = CastMediaPayload(url = "https://nat64-lan.example/live/ch2.m3u8", contentType = "application/x-mpegurl", isLive = true, title = "LAN NAT64", subtitle = "", artworkUrl = "")
        val lanRejected = CastStreamPlanner.verifyResolvedDestinations(lanPayload, allowPrivateLan = false) { arrayOf(privateNat64) }
        assertTrue("Private NAT64 must be rejected when allowPrivateLan=false", lanRejected is CastPlanResult.Rejected)

        val imdsPayload = CastMediaPayload(url = "https://nat64-imds.example/live/ch3.m3u8", contentType = "application/x-mpegurl", isLive = true, title = "IMDS NAT64", subtitle = "", artworkUrl = "")
        val imdsRejected = CastStreamPlanner.verifyResolvedDestinations(imdsPayload, allowPrivateLan = true) { arrayOf(imdsNat64) }
        assertTrue("IMDS NAT64 must always be rejected even when allowPrivateLan=true", imdsRejected is CastPlanResult.Rejected)
    }
}
