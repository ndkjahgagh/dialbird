package com.dialbird.app

import android.view.KeyEvent
import androidx.fragment.app.FragmentActivity
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DecoderReuseEvaluation
import com.dialbird.app.cast.CastConnectionState
import com.dialbird.app.cast.CastErrorReason
import com.dialbird.app.cast.CastMediaPayload
import com.dialbird.app.cast.CastPlaybackProgress
import com.dialbird.app.cast.CastSessionUiState
import com.dialbird.app.cast.CastTargetRef
import com.dialbird.app.data.config.BackgroundSyncScope
import com.dialbird.app.data.config.FollowedProgrammeRule
import com.dialbird.app.data.config.InMemoryPreferencesStore
import com.dialbird.app.data.config.InMemorySecretStore
import com.dialbird.app.data.config.ParentRules
import com.dialbird.app.data.config.PlexConfig
import com.dialbird.app.data.config.PlexPlaybackMode
import com.dialbird.app.data.config.PlexRouteTier
import com.dialbird.app.data.config.PreferencesStore
import com.dialbird.app.data.config.ResolvedPlaybackRequest
import com.dialbird.app.data.config.SmbDvrConfig
import com.dialbird.app.data.config.SourceSecretProvider
import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.config.UxPreferencesStore
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.ChannelPrefEntity
import com.dialbird.app.data.db.ClassificationMode
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.EpgProgramEntity
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.db.SourceType
import com.dialbird.app.data.db.SportsReplayEntity
import com.dialbird.app.data.db.UserProfileEntity
import com.dialbird.app.data.ingest.GuideHealthStore
import com.dialbird.app.data.net.ParsedHttpUrl
import com.dialbird.app.jellyfin.JellyfinItem
import com.dialbird.app.jellyfin.JellyfinPlaybackPlan
import com.dialbird.app.player.AudioOutputMode
import com.dialbird.app.player.DeviceMemoryTier
import com.dialbird.app.player.DialbirdAudioSinkWrapper
import com.dialbird.app.player.DialbirdMediaSourceFactory
import com.dialbird.app.player.HdrBitstreamRewriters
import com.dialbird.app.player.MpvOptionsBuilder
import com.dialbird.app.player.MpvStreamSecurity
import com.dialbird.app.player.PlayerEngineConfig
import com.dialbird.app.player.api.SlotPlaybackConfig
import com.dialbird.app.plex.PlexMediaItem
import com.dialbird.app.plex.PlexMediaPart
import com.dialbird.app.plex.PlexMediaVersion
import com.dialbird.app.plex.PlexPartSpan
import com.dialbird.app.plex.PlexPlaybackPlan
import com.dialbird.app.recording.PlexSmbUri
import com.dialbird.app.recording.Recording
import com.dialbird.app.recording.RecordingDetailCodes
import com.dialbird.app.recording.RecordingScheduler
import com.dialbird.app.recording.SmbLoopbackHttpProxy
import com.dialbird.app.recording.SmbReadSession
import com.dialbird.app.recording.SmbRecordingStorage
import com.dialbird.app.recording.SmbSessionPool
import com.dialbird.app.recording.recordingOutcome
import com.dialbird.app.sports.GameFeedOption
import com.dialbird.app.testing.DialbirdGlobalStateRule
import com.dialbird.app.vm.JellyfinController
import com.dialbird.app.vm.JellyfinHost
import com.dialbird.app.vm.LaunchSyncAction
import com.dialbird.app.vm.LaunchSyncPolicy
import com.dialbird.app.vm.ProfileController
import com.dialbird.app.vm.ToastController
import com.dialbird.app.vm.UxPersonalizationAndDiagnosticsController
import com.dialbird.app.vm.core.AndroidCastBridge
import com.dialbird.app.vm.core.CastDevice
import com.dialbird.app.vm.core.CastPrefs
import com.dialbird.app.vm.core.CastStoreOps
import com.dialbird.app.vm.core.JellyfinPlatform
import com.dialbird.app.vm.core.KeyTokenStrings
import com.dialbird.app.vm.core.PlaybackHost
import com.dialbird.app.vm.core.UiStateAccess
import com.dialbird.app.vod.VodCatalogItem
import com.dialbird.app.vod.VodEpisodeItem
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import okhttp3.Cookie
import okhttp3.Dns
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okio.Path.Companion.toPath
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.ServerSocket
import java.net.URL
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

@UnstableApi
class ShardBRegressionTest {

    @get:Rule
    val globalState = DialbirdGlobalStateRule()

    @get:Rule
    val tempFolder = TemporaryFolder()

    // =========================================================================
    // M048 / L080 / L079: AndroidCastBridge + CastSessionController
    // =========================================================================

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun m048_l080_androidCastBridgeAdvancePlexPartHandlesFailuresAndStaleTargets() = runBlocking {
        val mainExec = Executors.newSingleThreadExecutor { r -> Thread(r, "shard-b-cast-main") }
        val testDispatcher = mainExec.asCoroutineDispatcher()
        Dispatchers.setMain(testDispatcher)
        val bridgeScope = CoroutineScope(SupervisorJob() + testDispatcher)
        try {
            val part1Span = PlexPartSpan(
                mediaId = 1L,
                partId = 10L,
                startMs = 0L,
                durationMs = 3_600_000L,
                totalMs = 7_200_000L,
            )
            val plexItem = PlexMediaItem(
                ratingKey = "plex-multi-1",
                key = "/library/metadata/plex-multi-1",
                type = "movie",
                title = "Two Part Epic",
                durationMs = 7_200_000L,
                media = listOf(
                    PlexMediaVersion(
                        parts = listOf(
                            PlexMediaPart(id = 10L, key = "/library/parts/10/part1.mkv", durationMs = 3_600_000L),
                            PlexMediaPart(id = 20L, key = "/library/parts/20/part2.mkv", durationMs = 3_600_000L),
                        ),
                    ),
                ),
            )
            fun newMultiTarget(nonce: String) = ActivePlaybackTarget.PlexItemTarget(
                item = plexItem,
                plan = PlexPlaybackPlan(
                    ratingKey = "plex-multi-1",
                    sessionIdentifier = "sess-$nonce",
                    playbackMode = PlexPlaybackMode.FORCE_DIRECT_PLAY,
                    routeTier = PlexRouteTier.LAN_HTTP,
                    primaryUrl = "https://plex.example.com:32400/library/parts/10/part1.mkv",
                    partSpan = part1Span,
                ),
            )

            val uiFlow = MutableStateFlow(
                MainUiState(
                    plex = PlexUiState(isConfigured = true, activeBaseUrl = "https://plex.example.com:32400"),
                ),
            )
            val uiAccess = object : UiStateAccess {
                override val value: MainUiState get() = uiFlow.value
                override fun update(transform: (MainUiState) -> MainUiState) = uiFlow.update(transform)
            }
            val fakeSecrets = InMemorySecretStore()
            val fakePrefsStore = InMemoryPreferencesStore()
            val fakeToasts = ToastController(bridgeScope, mainImmediate = testDispatcher)
            val fakePlayback = object : PlaybackHost {
                override val activeTarget: ActivePlaybackTarget? = null
                override fun isSinglePlayerOpen() = false
                override fun closeSinglePlayer() = Unit
                override fun openChannelInSinglePlayer(channel: ChannelEntity, gameId: String?) = Unit
                override fun slot0PositionMs(): Long? = null
                override fun stopCastPlaybackIfMatches(predicate: (ActivePlaybackTarget?) -> Boolean) = Unit
            }
            val fakeJellyfin = JellyfinController(
                parent = bridgeScope,
                ui = uiAccess,
                host = object : JellyfinHost {
                    override fun isHostForeground(): Boolean = true
                    override val activeCastTarget: ActivePlaybackTarget? = null
                    override val pendingCastTarget: ActivePlaybackTarget? = null
                    override fun castPositionMs(): Long = 0L
                    override fun slot0Status() = null
                    override fun refreshActiveConfiguredSecrets() = Unit
                    override fun cancelCastCredentialWarning() = Unit
                    override fun disconnectCast() = Unit
                    override fun openJellyfinPlayback(
                        item: JellyfinItem,
                        nextEpisode: JellyfinItem?,
                        episodeQueue: List<JellyfinItem>,
                        startOver: Boolean,
                        forceTranscode: Boolean,
                        overrideStartPositionMs: Long,
                    ) = Unit
                },
                playback = fakePlayback,
                platform = object : JellyfinPlatform {
                    override fun shutdownJellyfinImageLoader() = Unit
                    override fun clearJellyfinArtworkAuth() = Unit
                    override fun setJellyfinArtworkAuth(origin: ParsedHttpUrl, authHeader: String) = Unit
                    override fun deviceModel(): String = "Test"
                    override fun elapsedRealtime(): Long = 1_000L
                },
                secretStore = fakeSecrets,
                configMutex = Mutex(),
                toasts = fakeToasts,
                strings = KeyTokenStrings,
                ioDispatcher = testDispatcher,
                mainImmediate = testDispatcher,
            )

            val advanceCalls = ArrayList<Pair<ActivePlaybackTarget.PlexItemTarget, Long>>()
            val timelineCalls = ArrayList<Triple<String, String, Long>>()
            var advanceReturnValue = true
            var capturedOnFailure: (() -> Unit)? = null
            var targetAllowedByOps = true
            val selectedSections = ArrayList<NavSection>()

            val ops = object : CastStoreOps {
                override val scope: CoroutineScope = bridgeScope
                override val ui: UiStateAccess = uiAccess
                override val playback: PlaybackHost = fakePlayback
                override val prefs: PreferencesStore = fakePrefsStore
                override val secretStore: SourceSecretProvider = fakeSecrets
                override val dbProvider: () -> DialbirdDatabase = { error("unused") }
                override val toasts: ToastController = fakeToasts
                override val strings = KeyTokenStrings
                override val jellyfin: JellyfinController = fakeJellyfin
                override val isHostForeground: Boolean = true
                override var activeTarget: ActivePlaybackTarget? = null
                override var previousPlayedChannelId: String? = null
                override val rawEnabledChannelsById: Map<String, ChannelEntity> = emptyMap()
                override val enabledChannelsById: Map<String, ChannelEntity> = emptyMap()
                override val rawReplays: List<SportsReplayEntity> = emptyList()
                override fun selectSection(section: NavSection) { selectedSections += section }
                override fun stopGuidePreview() = Unit
                override fun releaseMultiViewPlayers() = Unit
                override fun clearSubtitleCues() = Unit
                override fun clearSavedPlayerChannelId() = Unit
                override fun clearSleepTimer() = Unit
                override fun updateScoreAlertPolling() = Unit
                override fun hasSlot0(): Boolean = false
                override fun hasActivePlayback(): Boolean = false
                override fun pauseSlot0ForCastWarning() = Unit
                override fun cancelSlot0LocalTimersBeforeCast() = Unit
                override fun releaseSlot0() = Unit
                override fun resumeSinglePlayerIfPaused() = Unit
                override fun resolveAuthoritativeChannel(channel: ChannelEntity) = channel
                override fun resolveDisplayChannelTitle(channel: ChannelEntity, state: MainUiState) = channel.title
                override fun allowsChannelWithPrefs(
                    channel: ChannelEntity,
                    rules: ParentRules,
                    channelPrefs: Map<String, ChannelPrefEntity>,
                ) = true
                override fun isTargetAllowedByRules(target: ActivePlaybackTarget?, rules: ParentRules): Boolean =
                    targetAllowedByOps
                override fun currentPlexEndpointBaseUrl(): String = "https://plex.example.com:32400"
                override fun findResidentIptvVodMatch(st: MainUiState, itemId: String): Pair<VodCatalogItem, VodEpisodeItem?>? = null
                override fun liveRequest(channel: ChannelEntity): ResolvedPlaybackRequest? = null
                override fun archiveRequest(channel: ChannelEntity, program: EpgProgramEntity): ResolvedPlaybackRequest? = null
                override fun replayRequest(replay: SportsReplayEntity): ResolvedPlaybackRequest? = null
                override fun iptvVodRequest(item: VodCatalogItem, episode: VodEpisodeItem?): ResolvedPlaybackRequest? = null
                override fun buildJellyfinCastRequest(target: ActivePlaybackTarget.JellyfinItemTarget): ResolvedPlaybackRequest? = null
                override fun persistActiveNonLiveProgress(includeJellyfin: Boolean) = Unit
                override fun stopActiveJellyfinSessionIfNeeded(target: ActivePlaybackTarget?, posMs: Long?, isPaused: Boolean) = Unit
                override fun reportJellyfinProgressAsync(plan: JellyfinPlaybackPlan, positionMs: Long, isPaused: Boolean, isTranscoding: Boolean, stopped: Boolean) = Unit
                override fun recordRecentChannelAsync(channelId: String) = Unit
                override fun saveWatchProgressInternal(itemType: String, itemId: String, title: String, channelId: String?, positionMs: Long, durationMs: Long) = Unit
                override fun clearWatchProgress(itemKey: String) = Unit
                override fun openChannelInSinglePlayer(channel: ChannelEntity, feedOptions: List<GameFeedOption>, activeFeedIdx: Int, gameId: String?, originTeamKey: String?) = Unit
                override fun openCatchupProgram(channel: ChannelEntity, program: EpgProgramEntity, gameId: String?, originTeamKey: String?, startOver: Boolean, overrideStartPositionMs: Long) = Unit
                override fun openSportsReplay(replay: SportsReplayEntity, gameId: String?, originTeamKey: String?, startOver: Boolean, overrideStartPositionMs: Long) = Unit
                override fun openIptvVodPlayback(item: VodCatalogItem, episode: VodEpisodeItem?, nextEpisode: VodEpisodeItem?, episodeQueue: List<VodEpisodeItem>, startOver: Boolean, overrideStartPositionMs: Long) = Unit
                override fun openJellyfinPlayback(item: JellyfinItem, nextEpisode: JellyfinItem?, episodeQueue: List<JellyfinItem>, startOver: Boolean, forceTranscode: Boolean, overrideStartPositionMs: Long) = Unit
                override fun openPlexPlayback(item: PlexMediaItem, nextEpisode: PlexMediaItem?, episodeQueue: List<PlexMediaItem>, startOver: Boolean, modeOverride: PlexPlaybackMode?, overrideStartPositionMs: Long) = Unit
                override fun reportPlexTimelineTransition(
                    item: PlexMediaItem,
                    sessionIdentifier: String,
                    state: String,
                    positionMs: Long,
                    durationMs: Long,
                    forceOffline: Boolean,
                    owner: com.dialbird.app.plex.PlexSessionOwner?,
                ) {
                    timelineCalls += Triple(sessionIdentifier, state, positionMs)
                }
                override fun advancePlexCastPart(
                    target: ActivePlaybackTarget.PlexItemTarget,
                    titleStartMs: Long,
                    onFailure: () -> Unit,
                ): Boolean {
                    advanceCalls += target to titleStartMs
                    capturedOnFailure = onFailure
                    return advanceReturnValue
                }
            }

            val castState = MutableStateFlow(CastSessionUiState(isSupported = true, connectionState = CastConnectionState.CONNECTED))
            val castProgress = MutableStateFlow(CastPlaybackProgress())
            val fakeDevice = object : CastDevice {
                override val state: StateFlow<CastSessionUiState> = castState
                override val progress: StateFlow<CastPlaybackProgress> = castProgress
                override var onSessionConnected: ((String, Boolean) -> Unit)? = null
                override var onSessionDisconnected: ((Long, Long) -> Unit)? = null
                override var onMediaError: ((CastErrorReason) -> Unit)? = null
                override var onMediaEnded: (() -> Unit)? = null
                override var onMediaCanceled: ((Long, Long) -> Unit)? = null
                override var onRemoteMediaHydrated: ((CastTargetRef?) -> Unit)? = null
                override fun currentRemoteTargetRef(): CastTargetRef? = null
                override fun currentRemoteContentHash(): String? = null
                override fun isRemoteMediaIdle(): Boolean = false
                override fun isAwaitingResumeHydration(): Boolean = false
                override fun currentSessionId(): String? = "cast-sess-1"
                override fun initializeIfAllowed(isTvDevice: Boolean) = Unit
                override fun hasActiveRemoteMedia(): Boolean = true
                override fun load(payload: CastMediaPayload): Boolean = true
                override fun togglePlayPause() = Unit
                override fun seekRelative(deltaMs: Long) = Unit
                override fun seekTo(positionMs: Long) = Unit
                override fun setVolume(volume: Double) = Unit
                override fun adjustVolume(delta: Double) = Unit
                override fun toggleMute() = Unit
                override fun stopRemoteMedia() = Unit
                override fun disconnect(stopCasting: Boolean, notifyDisconnected: Boolean) = Unit
                override fun handleVolumeKeyEvent(event: KeyEvent): Boolean = false
                override fun showRoutePicker(activity: FragmentActivity, isDarkPalette: Boolean) = Unit
                override fun release() = Unit
            }
            val fakeCastPrefs = object : CastPrefs {
                val acked = LinkedHashSet<String>()
                override fun lastCastSessionId(): String? = null
                override fun lastCastRefJson(): String? = null
                override fun clearLastCastRef() = Unit
                override fun putLastCastRef(json: String, sessionId: String) = Unit
                override fun isCastWarningAcknowledged(scopeKey: String): Boolean = scopeKey in acked
                override fun acknowledgeCastWarning(scopeKey: String) { acked += scopeKey }
            }

            val bridge = AndroidCastBridge(ops = ops, castDevice = fakeDevice, castPrefs = fakeCastPrefs)
            bridge.wireIfNeeded()

            // 1. Async failure callback tears down activeCastTarget and reports stopped Plex timeline
            val target1 = newMultiTarget("1")
            bridge.controller.updateActiveCastTarget(target1, CastTargetRef(type = "plex", vodItemId = "plex-multi-1"))
            fakeDevice.onMediaEnded?.invoke()
            assertEquals(1, advanceCalls.size)
            assertEquals(3_600_000L, advanceCalls[0].second)
            assertSame(target1, bridge.activeCastTarget)
            assertNotNull(capturedOnFailure)

            capturedOnFailure!!.invoke()
            assertNull(bridge.activeCastTarget)
            assertTrue(timelineCalls.any { it.first == "sess-1" && it.second == "stopped" && it.third == 3_600_000L })

            // 2. Synchronous false return from advancePlexCastPart immediately triggers teardown
            timelineCalls.clear()
            advanceReturnValue = false
            val target2 = newMultiTarget("2")
            bridge.controller.updateActiveCastTarget(target2, CastTargetRef(type = "plex", vodItemId = "plex-multi-1"))
            fakeDevice.onMediaEnded?.invoke()
            assertEquals(2, advanceCalls.size)
            assertNull(bridge.activeCastTarget)
            assertTrue(timelineCalls.any { it.first == "sess-2" && it.second == "stopped" && it.third == 3_600_000L })

            // 3. Disconnected Cast device skips ops.advancePlexCastPart and tears down immediately
            castState.value = CastSessionUiState(isSupported = true, connectionState = CastConnectionState.DISCONNECTED)
            val target3 = newMultiTarget("3")
            bridge.controller.updateActiveCastTarget(target3, CastTargetRef(type = "plex", vodItemId = "plex-multi-1"))
            fakeDevice.onMediaEnded?.invoke()
            assertEquals(2, advanceCalls.size)
            assertNull(bridge.activeCastTarget)

            // 4. Stale failure callback must NOT clear a newer activeCastTarget
            castState.value = CastSessionUiState(isSupported = true, connectionState = CastConnectionState.CONNECTED)
            advanceReturnValue = true
            val staleTarget = newMultiTarget("4")
            val newerTarget = newMultiTarget("5")
            bridge.controller.updateActiveCastTarget(staleTarget, CastTargetRef(type = "plex", vodItemId = "plex-multi-1"))
            fakeDevice.onMediaEnded?.invoke()
            val staleCallback = capturedOnFailure!!
            bridge.controller.updateActiveCastTarget(newerTarget, CastTargetRef(type = "plex", vodItemId = "plex-multi-1"))
            staleCallback.invoke()
            assertSame(newerTarget, bridge.activeCastTarget)

            // 5. L079: AndroidCastBridge delegates target parental checks via CastHost.isTargetAllowedByHost
            targetAllowedByOps = false
            assertFalse(bridge.controller.isTargetAllowedByRules(newerTarget, ParentRules(enabled = true, unlocked = false)))
            bridge.pendingCastTarget = newerTarget
            bridge.confirmCastCredentialWarning()
            assertNull(bridge.pendingCastTarget)
            assertTrue(NavSection.SETTINGS in selectedSections)
            targetAllowedByOps = true
            assertTrue(bridge.controller.isTargetAllowedByRules(newerTarget, ParentRules(enabled = true, unlocked = false)))
            assertFalse(bridge.controller.isTargetAllowedByRules(null, ParentRules(enabled = true, unlocked = false)))
            assertTrue(bridge.controller.isTargetAllowedByRules(null, ParentRules(enabled = false, unlocked = true)))
        } finally {
            bridgeScope.coroutineContext[Job]?.cancelAndJoin()
            Dispatchers.resetMain()
            mainExec.shutdownNow()
        }
    }

    // =========================================================================
    // L072: Sibling-host domain cookies in DialbirdInMemoryPlaybackCookieJar
    // =========================================================================

    @Test
    fun l072_inMemoryPlaybackCookieJarMatchesSiblingSubdomainDomainCookiesAndPrunesExpired() {
        val jar = DialbirdMediaSourceFactory.DialbirdInMemoryPlaybackCookieJar()
        val originUrl = "https://cdn1.example.com/live/master.m3u8".toHttpUrl()
        val siblingUrl = "https://cdn2.example.com/live/seg01.ts".toHttpUrl()
        val wrongPathUrl = "https://cdn2.example.com/vod/movie.mkv".toHttpUrl()
        val insecureUrl = "http://cdn2.example.com/live/seg01.ts".toHttpUrl()
        val unrelatedUrl = "https://notexample.com/live/seg01.ts".toHttpUrl()
        val futureExpiresAt = System.currentTimeMillis() + 3_600_000L

        val domainCookie = Cookie.Builder()
            .name("sid")
            .value("abc123")
            .domain("example.com")
            .path("/live")
            .secure()
            .expiresAt(futureExpiresAt)
            .build()
        val hostOnlyCookie = Cookie.Builder()
            .name("edge")
            .value("node1")
            .hostOnlyDomain("cdn1.example.com")
            .path("/live")
            .secure()
            .expiresAt(futureExpiresAt)
            .build()
        jar.saveFromResponse(originUrl, listOf(domainCookie, hostOnlyCookie))

        val originLoaded = jar.loadForRequest(originUrl).associate { it.name to it.value }
        assertEquals(mapOf("sid" to "abc123", "edge" to "node1"), originLoaded)

        // Sibling subdomain receives domain cookie (not host-only cookie).
        val siblingLoaded = jar.loadForRequest(siblingUrl).associate { it.name to it.value }
        assertEquals(mapOf("sid" to "abc123"), siblingLoaded)

        // Path, scheme (Secure), and domain boundaries remain strictly enforced.
        assertTrue(jar.loadForRequest(wrongPathUrl).isEmpty())
        assertTrue(jar.loadForRequest(insecureUrl).isEmpty())
        assertTrue(jar.loadForRequest(unrelatedUrl).isEmpty())

        // Expiring the cookie removes it from subsequent requests.
        val expiredCookie = Cookie.Builder()
            .name("sid")
            .value("abc123")
            .domain("example.com")
            .path("/live")
            .secure()
            .expiresAt(System.currentTimeMillis() - 1_000L)
            .build()
        jar.saveFromResponse(originUrl, listOf(expiredCookie))
        assertTrue(jar.loadForRequest(siblingUrl).isEmpty())
    }

    // =========================================================================
    // L074 / L075: HEVC Annex-B SPS parsing + resolution-change reuse guard
    // =========================================================================

    @Test
    fun l074_l075_hevcAnnexBSpsParsingAndResolutionChangeReuseGuard() {
        val sps4kL51 = buildAnnexBHevcSps(profileIdc = 2, levelIdc = 153, width = 3840, height = 2160)
        val sps4kL51WithVpsAndSei = byteArrayOf(0x00, 0x00, 0x00, 0x01, 0x40, 0x01, 0x0C) +
            sps4kL51 +
            byteArrayOf(0x00, 0x00, 0x01, 0x4E, 0x01, 0x05, 0x01)
        val sps4kL50 = buildAnnexBHevcSps(profileIdc = 2, levelIdc = 150, width = 3840, height = 2160)
        val sps1080pL40 = buildAnnexBHevcSps(profileIdc = 1, levelIdc = 120, width = 1920, height = 1080)

        val parsed4k = HdrBitstreamRewriters.parseHevcConfigParameters(sps4kL51WithVpsAndSei)
        assertNotNull(parsed4k)
        assertEquals(2, parsed4k!!.generalProfileIdc)
        assertEquals(153, parsed4k.generalLevelIdc)
        assertEquals(3840, parsed4k.codedWidth)
        assertEquals(2160, parsed4k.codedHeight)

        val fmt4kA = Format.Builder()
            .setSampleMimeType(MimeTypes.VIDEO_H265)
            .setWidth(3840)
            .setHeight(2160)
            .setFrameRate(59.94f)
            .setInitializationData(listOf(sps4kL51))
            .build()
        val fmt4kB = fmt4kA.buildUpon()
            .setFrameRate(29.97f)
            .setInitializationData(listOf(sps4kL51WithVpsAndSei))
            .build()
        val fmt4kDifferentLevel = fmt4kA.buildUpon()
            .setInitializationData(listOf(sps4kL50))
            .build()
        val fmt1080p = Format.Builder()
            .setSampleMimeType(MimeTypes.VIDEO_H265)
            .setWidth(1920)
            .setHeight(1080)
            .setFrameRate(29.97f)
            .setInitializationData(listOf(sps1080pL40))
            .build()

        // L074: Same HEVC SPS profile/level/dims with extra VPS/SEI NALs reuses MTK/Amlogic decoder cleanly.
        assertTrue(HdrBitstreamRewriters.hasEquivalentCodecInitParameters(fmt4kA, fmt4kB))
        assertEquals(
            0,
            HdrBitstreamRewriters.evaluateCodecReuseDiscardReasons("c2.mtk.hevc.decoder", fmt4kA, fmt4kB),
        )
        assertNull(HdrBitstreamRewriters.evaluateCodecReuseOverride("c2.mtk.hevc.decoder", fmt4kA, fmt4kB))

        // L074: Genuine HEVC level change at same resolution triggers DISCARD_REASON_INITIALIZATION_DATA_CHANGED.
        assertFalse(HdrBitstreamRewriters.hasEquivalentCodecInitParameters(fmt4kA, fmt4kDifferentLevel))
        val levelDiscard = HdrBitstreamRewriters.evaluateCodecReuseDiscardReasons(
            "c2.amlogic.hevc.decoder",
            fmt4kA,
            fmt4kDifferentLevel,
        )
        assertTrue((levelDiscard and DecoderReuseEvaluation.DISCARD_REASON_INITIALIZATION_DATA_CHANGED) != 0)

        // L075: Adaptive resolution changes defer to Media3's own evaluation (0 / null override).
        assertEquals(
            0,
            HdrBitstreamRewriters.evaluateCodecReuseDiscardReasons("c2.mtk.hevc.decoder", fmt4kA, fmt1080p),
        )
        assertNull(HdrBitstreamRewriters.evaluateCodecReuseOverride("c2.mtk.hevc.decoder", fmt4kA, fmt1080p))
    }

    // =========================================================================
    // L076: MpvOptionsBuilder non-timeshift demuxer-max-back-bytes by RAM tier
    // =========================================================================

    @Test
    fun l076_mpvOptionsBuilderBoundsNonTimeshiftDemuxerMaxBackBytesByMemoryTier() {
        val req = ResolvedPlaybackRequest(url = "https://cdn.example.invalid/live/ch.ts", userAgent = "Dialbird/3.6")
        val expectedNonTimeshift = mapOf(
            DeviceMemoryTier.LOW to "4MiB",
            DeviceMemoryTier.STANDARD to "8MiB",
            DeviceMemoryTier.HIGH to "16MiB",
        )
        for ((tier, expectedBytes) in expectedNonTimeshift) {
            val vodOpts = MpvOptionsBuilder.buildRuntimeMpvOptions(
                request = req,
                config = SlotPlaybackConfig(channelId = "vod_1", isLive = false),
                memoryTier = tier,
            )
            assertEquals(expectedBytes, vodOpts["demuxer-max-back-bytes"])

            val liveNoTimeshiftOpts = MpvOptionsBuilder.buildRuntimeMpvOptions(
                request = req,
                config = SlotPlaybackConfig(
                    channelId = "live_1",
                    isLive = true,
                    engineConfig = PlayerEngineConfig(liveTimeshiftSec = 0),
                ),
                memoryTier = tier,
                timeshiftCacheDir = null,
            )
            assertEquals(expectedBytes, liveNoTimeshiftOpts["demuxer-max-back-bytes"])
        }
    }

    // =========================================================================
    // L077: Non-HTTP authority parsing with underscores and spaces
    // =========================================================================

    @Test
    fun l077_mpvStreamSecurityToleratesUnderscoresAndSpacesInNonHttpUrlsWhileEnforcingLanPolicy() {
        val publicDns = object : Dns {
            override fun lookup(hostname: String): List<InetAddress> =
                listOf(InetAddress.getByAddress(hostname, byteArrayOf(93.toByte(), 184.toByte(), 216.toByte(), 34.toByte())))
        }
        val lanDns = object : Dns {
            override fun lookup(hostname: String): List<InetAddress> =
                listOf(InetAddress.getByAddress(hostname, byteArrayOf(192.toByte(), 168.toByte(), 1, 50)))
        }
        val publicClient = OkHttpClient.Builder().dns(publicDns).build()
        val lanClient = OkHttpClient.Builder().dns(lanDns).build()

        val rtspReq = ResolvedPlaybackRequest(
            url = "rtsp://edge_1.example.com:554/live stream/ch 1.ts",
            userAgent = "Dialbird/3.6",
            allowPrivateLan = false,
        )
        assertTrue(
            MpvStreamSecurity.resolveAuthenticatedRedirects(rtspReq, httpClient = publicClient)
                is MpvStreamSecurity.RedirectResolutionResult.Success,
        )
        assertTrue(
            MpvStreamSecurity.resolveAuthenticatedRedirects(rtspReq, httpClient = lanClient)
                is MpvStreamSecurity.RedirectResolutionResult.Blocked,
        )
        assertTrue(
            MpvStreamSecurity.resolveAuthenticatedRedirects(rtspReq.copy(allowPrivateLan = true), httpClient = lanClient)
                is MpvStreamSecurity.RedirectResolutionResult.Success,
        )
        assertTrue(
            MpvStreamSecurity.resolveAuthenticatedRedirects(
                rtspReq.copy(url = "rtsp:///missing-host/stream"),
                httpClient = publicClient,
            ) is MpvStreamSecurity.RedirectResolutionResult.Blocked,
        )
    }

    // =========================================================================
    // L088: SmbLoopbackHttpProxy recovery after accept() IOException
    // =========================================================================

    @Test
    fun l088_smbLoopbackHttpProxyRecoversAndRebindsAfterAcceptIoException() {
        val payload = ByteArray(4096) { (it * 7 and 0xFF).toByte() }
        val proxy = SmbLoopbackHttpProxy(
            sessionOpener = { _, _ ->
                object : SmbReadSession {
                    override val fileLength: Long get() = payload.size.toLong()
                    override fun readAt(offset: Long, dst: ByteArray, dstOffset: Int, length: Int): Int {
                        if (offset >= payload.size) return 0
                        val n = minOf(length, payload.size - offset.toInt())
                        System.arraycopy(payload, offset.toInt(), dst, dstOffset, n)
                        return n
                    }
                    override fun close() = Unit
                }
            },
        )
        try {
            val cfg = SmbDvrConfig(enabled = true, host = "192.168.1.60", share = "dvr")
            val url1 = checkNotNull(proxy.registerTarget(cfg, "show\\ep1.ts"))
            val port1 = proxy.portOrZero()
            assertTrue(port1 > 0)

            // Simulate OS-level ServerSocket failure in acceptLoop().
            val ssField = SmbLoopbackHttpProxy::class.java.getDeclaredField("serverSocket").apply {
                isAccessible = true
            }
            val ss = checkNotNull(ssField.get(proxy) as? ServerSocket)
            val acceptThread = checkNotNull(
                SmbLoopbackHttpProxy::class.java.getDeclaredField("acceptThread").apply {
                    isAccessible = true
                }.get(proxy) as? Thread,
            )
            ss.close()

            // The port is given up before the thread ends, so its exit is the event to wait for.
            acceptThread.join(30_000L)
            assertFalse("accept thread must end once its socket is closed", acceptThread.isAlive)
            assertEquals("accept() IOException must reset boundPort to 0", 0, proxy.portOrZero())

            // Next registerTarget must rebind cleanly and serve HTTP Range requests. Occupy the old
            // port meanwhile, because the OS may otherwise hand the same one out again.
            val portHolder = runCatching {
                ServerSocket(port1, 1, InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1)))
            }.getOrNull()
            val url2 = try {
                checkNotNull(proxy.registerTarget(cfg, "show\\ep2.ts"))
            } finally {
                portHolder?.close()
            }
            val port2 = proxy.portOrZero()
            assertTrue(port2 > 0)
            assertNotEquals(port1, port2)
            assertNotEquals(url1, url2)

            val conn = (URL(url2).openConnection() as HttpURLConnection).apply {
                setRequestProperty("Range", "bytes=100-163")
                connectTimeout = 2_000
                readTimeout = 2_000
            }
            assertEquals(206, conn.responseCode)
            val body = conn.inputStream.use { it.readBytes() }
            assertArrayEquals(payload.copyOfRange(100, 164), body)
        } finally {
            proxy.close()
        }
    }

    @Test
    fun smbLoopbackHttpProxyGivesUpItsPortWhenTheSocketClosesBeforeTheAcceptThreadRuns() {
        val pending = ArrayList<Thread>()
        val proxy = SmbLoopbackHttpProxy(
            sessionOpener = { _, _ -> error("no session expected") },
            startAcceptThread = { pending.add(it) },
        )
        try {
            val cfg = SmbDvrConfig(enabled = true, host = "192.168.1.60", share = "dvr")
            checkNotNull(proxy.registerTarget(cfg, "show\\ep1.ts"))
            assertTrue(proxy.portOrZero() > 0)
            val ssField = SmbLoopbackHttpProxy::class.java.getDeclaredField("serverSocket").apply {
                isAccessible = true
            }
            (ssField.get(proxy) as ServerSocket).close()

            val lateThread = pending.single()
            lateThread.start()
            lateThread.join(30_000L)
            assertFalse(lateThread.isAlive)
            assertEquals(0, proxy.portOrZero())

            // A thread that ends late must not take the port of the socket that replaced its own.
            checkNotNull(proxy.registerTarget(cfg, "show\\ep2.ts"))
            (ssField.get(proxy) as ServerSocket).close()
            checkNotNull(proxy.registerTarget(cfg, "show\\ep3.ts"))
            val currentPort = proxy.portOrZero()
            assertTrue(currentPort > 0)
            assertEquals(3, pending.size)
            pending[1].start()
            pending[1].join(30_000L)
            assertFalse(pending[1].isAlive)
            assertEquals(currentPort, proxy.portOrZero())
        } finally {
            proxy.close()
        }
    }

    // =========================================================================
    // L089: Filenames containing ".." vs traversal segments
    // =========================================================================

    @Test
    fun l089_plexSmbUriAcceptsDoubleDotInFilenamesWhileRejectingAllDotTraversalSegments() {
        val parsedPlex = PlexSmbUri.parseAnySmbUri("plexsmb://Media4K/Movies/Movie..Part1.mkv")
        assertNotNull(parsedPlex)
        assertEquals("Media4K", parsedPlex!!.shareName)
        assertEquals("Movies\\Movie..Part1.mkv", parsedPlex.relativePath)

        val parsedSmbHost = PlexSmbUri.parseAnySmbUri("smb://192.168.1.50/Media4K/Movies/Movie..Part1.mkv")
        assertNotNull(parsedSmbHost)
        assertFalse(parsedSmbHost!!.isDvrAuthority)
        assertEquals("Media4K", parsedSmbHost.shareName)
        assertEquals("Movies\\Movie..Part1.mkv", parsedSmbHost.relativePath)

        val parsedDvr = PlexSmbUri.parseAnySmbUri("smb://${SmbRecordingStorage.SMB_URI_AUTHORITY}/Show..2026/Ep..01.ts")
        assertNotNull(parsedDvr)
        assertTrue(parsedDvr!!.isDvrAuthority)
        assertEquals("Show..2026\\Ep..01.ts", parsedDvr.relativePath)

        assertNull(PlexSmbUri.parseAnySmbUri("plexsmb://Media4K/../secret.mkv"))
        assertNull(PlexSmbUri.parseAnySmbUri("plexsmb://Media4K/.../secret.mkv"))
        assertNull(PlexSmbUri.parseAnySmbUri("plexsmb://Media4K/./secret.mkv"))
        assertNull(PlexSmbUri.parseAnySmbUri("plexsmb://Media..4K/Movies/file.mkv"))
    }

    // =========================================================================
    // L090: SmbSessionPool global eviction before getOrPut on release
    // =========================================================================

    @Test
    fun l090_smbSessionPoolPoolsReleasedLeaseWhenGlobalEvictionEvictsItsOwnRouteEntry() {
        val openedIds = AtomicInteger(0)
        val closedSessions = ArrayList<Int>()
        val pool = SmbSessionPool(
            sessionOpener = { _, _ ->
                val id = openedIds.incrementAndGet()
                object : SmbReadSession {
                    override val fileLength: Long get() = 1024L
                    override fun readAt(offset: Long, dst: ByteArray, dstOffset: Int, length: Int): Int = 0
                    override fun close() {
                        closedSessions += id
                    }
                }
            },
            idleTtlMs = 20_000L,
            maxIdlePerRoute = 2,
            maxTotalIdle = 2,
            enableBackgroundReaper = false,
        )
        try {
            val cfg = SmbDvrConfig(enabled = true, host = "192.168.1.50", share = "media")
            // Hold A1 open while A2 and B1 populate the 2-slot global idle pool (A2 is oldest).
            val leaseA1 = pool.acquire("A", cfg, "a.mkv")
            pool.acquire("A", cfg, "a.mkv").close() // session #2 (A2) -> idle[0]
            pool.acquire("B", cfg, "b.mkv").close() // session #3 (B1) -> idle[1]
            assertEquals(2, pool.idleSessionCount())

            // Releasing A1 triggers global eviction of A2 (removing route "A"'s deque) before getOrPut("A").
            leaseA1.close()
            assertEquals(2, pool.idleSessionCount())
            assertEquals(listOf(2), closedSessions)

            // Re-acquiring route "A" must reuse A1 (session #1) rather than opening a 4th session.
            pool.acquire("A", cfg, "a.mkv").use { reusedA ->
                assertTrue(reusedA.reused)
            }
            assertEquals(3, openedIds.get())
        } finally {
            pool.close()
        }
    }

    // =========================================================================
    // L093 / M050: ExternalPlayerTargetSnapshot account validation & multi-part Plex
    // =========================================================================

    @Test
    fun l093_externalPlayerTargetSnapshotAcceptsAccountEnforcesJellyfinHashUserAndPlexHomeLock() {
        val baseState = MainUiState(
            activeProfile = UserProfileEntity(id = "prof_1", name = "Adult"),
            jellyfin = JellyfinUiState(
                isConfigured = true,
                serverUrl = "https://jf.example.com:8920",
                userId = "jf-user-1",
            ),
            plex = PlexUiState(
                isConfigured = true,
                serverMachineId = "plex-machine-1",
                activeHomeUserUuid = "home-uuid-1",
                homeSessionLocked = false,
            ),
        )

        val jfTarget = ActivePlaybackTarget.JellyfinItemTarget(
            item = JellyfinItem(id = "jf-item-1", name = "Film", type = "Movie"),
            plan = JellyfinPlaybackPlan(
                itemId = "jf-item-1",
                mediaSourceId = "ms-1",
                playSessionId = "ps-1",
                directPlayUrl = "https://jf.example.com:8920/Videos/jf-item-1/stream",
            ),
        )
        val jfSnap = checkNotNull(DeepLinkAndSearchRouter.ExternalPlayerTargetSnapshot.capture(jfTarget, baseState))
        assertTrue(jfSnap.acceptsAccount(baseState))
        assertFalse(jfSnap.acceptsAccount(baseState.copy(jellyfin = baseState.jellyfin.copy(isConfigured = false))))
        assertFalse(jfSnap.acceptsAccount(baseState.copy(jellyfin = baseState.jellyfin.copy(userId = "jf-user-2"))))
        assertFalse(jfSnap.acceptsAccount(baseState.copy(jellyfin = baseState.jellyfin.copy(serverUrl = "https://other.example.com"))))
        assertFalse(jfSnap.acceptsAccount(baseState.copy(activeProfile = UserProfileEntity(id = ProfileController.LOCKED_PROFILE_ID, name = "Locked"))))

        val plexTarget = ActivePlaybackTarget.PlexItemTarget(
            item = PlexMediaItem(ratingKey = "88", key = "/library/metadata/88", type = "movie", title = "Epic"),
            plan = PlexPlaybackPlan(
                ratingKey = "88",
                sessionIdentifier = "px-1",
                playbackMode = PlexPlaybackMode.AUTO,
                routeTier = PlexRouteTier.LAN_HTTP,
                primaryUrl = "https://plex.lan/part1.mkv",
            ),
        )
        val plexSnap = checkNotNull(DeepLinkAndSearchRouter.ExternalPlayerTargetSnapshot.capture(plexTarget, baseState))
        assertTrue(plexSnap.acceptsAccount(baseState))
        assertFalse(plexSnap.acceptsAccount(baseState.copy(plex = baseState.plex.copy(homeSessionLocked = true))))
        assertFalse(plexSnap.acceptsAccount(baseState.copy(plex = baseState.plex.copy(serverMachineId = "plex-machine-2"))))
        assertFalse(plexSnap.acceptsAccount(baseState.copy(plex = baseState.plex.copy(activeHomeUserUuid = "home-uuid-2"))))
    }

    @Test
    fun m050_multiPartPlexTitleTimeAndWatchedThresholdNeverCompleteBeforeFinalPart() {
        val part1 = PlexPartSpan(mediaId = 1L, partId = 10L, startMs = 0L, durationMs = 3_600_000L, totalMs = 7_200_000L)
        val part2 = PlexPartSpan(mediaId = 1L, partId = 20L, startMs = 3_600_000L, durationMs = 3_600_000L, totalMs = 7_200_000L)

        // Part 1 finishing at 100% local time has endMs < totalMs -> never marks movie watched.
        val p1TitlePos = part1.titleTime(3_600_000L)
        assertEquals(3_600_000L, p1TitlePos)
        assertFalse(part1.endMs == part1.totalMs)

        // Part 2 at 50 min local = 110 min title (91.7% of 120 min) -> crosses 90% threshold on final span.
        val p2TitlePos = part2.titleTime(3_000_000L)
        assertEquals(6_600_000L, p2TitlePos)
        assertTrue(part2.endMs == part2.totalMs)
        assertTrue(
            UxPersonalizationAndDiagnosticsController.hasReachedWatchedThreshold(
                positionMs = p2TitlePos,
                durationMs = part2.totalMs,
                thresholdPercent = 90,
            ),
        )
        assertFalse(
            UxPersonalizationAndDiagnosticsController.hasReachedWatchedThreshold(
                positionMs = part2.titleTime(600_000L), // 70 / 120 min = 58.3%
                durationMs = part2.totalMs,
                thresholdPercent = 90,
            ),
        )
    }

    // =========================================================================
    // M053 / L094 / L095 / L086: Split sync plan, GuideHealth, Follow Auto-DVR, Stop outcome
    // =========================================================================

    @Test
    fun m053_launchSyncPolicySplitsFirstSyncCatalogAndGuideOnlySourcesIntoDisjointSets() {
        val nowSec = 1_700_100_000L
        val neverSynced = PlaylistSourceEntity(
            id = "src-new",
            name = "New Source",
            sourceType = SourceType.M3U_PLAYLIST.name,
            classificationMode = ClassificationMode.RAW_PROVIDER_SMART_FILTER.name,
            enabled = true,
            lastSyncEpochSec = 0L,
        )
        val staleGuideOnly = PlaylistSourceEntity(
            id = "src-stale-guide",
            name = "Existing Source",
            sourceType = SourceType.M3U_PLAYLIST.name,
            classificationMode = ClassificationMode.RAW_PROVIDER_SMART_FILTER.name,
            enabled = true,
            lastSyncEpochSec = nowSec - (20L * 3600L),
        )
        val plan = LaunchSyncPolicy.planDueSources(
            enabled = listOf(neverSynced, staleGuideOnly),
            extraEnabled = emptyList(),
            nowSec = nowSec,
            intervalHours = 12,
            scope = BackgroundSyncScope.EPG_ONLY,
        )
        assertEquals(LaunchSyncAction.FULL_SYNC, plan.action)
        assertEquals(setOf("src-new"), plan.duePlaylistIds)
        assertEquals(setOf("src-stale-guide"), plan.guideOnlyPlaylistIds)
    }

    @Test
    fun l094_guideHealthStoreTracksExtraEpgFailuresAndResetsStreakOnSuccess() {
        val root = tempFolder.newFolder("guide_health")
        val path = File(root, GuideHealthStore.FILE_NAME).absolutePath.toPath()
        val store = GuideHealthStore(storagePath = path)

        store.recordExtraEpgOutcome("epg_1", "Sports XMLTV", attemptEpochSec = 1_700_000_000L, errorMessage = "HTTP 503", nowMs = 1_700_000_000_000L)
        store.recordExtraEpgOutcome("epg_1", "Sports XMLTV", attemptEpochSec = 1_700_003_600L, errorMessage = "HTTP 503", nowMs = 1_700_003_600_000L)
        val failedEntry = store.snapshot()[GuideHealthStore.extraEpgKey("epg_1")]
        assertNotNull(failedEntry)
        assertEquals(2, failedEntry!!.consecutiveFailures)
        assertEquals("HTTP 503", failedEntry.lastGuideError)
        assertEquals(0L, failedEntry.lastGuideSuccessEpochSec)

        store.recordExtraEpgOutcome("epg_1", "Sports XMLTV", attemptEpochSec = 1_700_007_200L, errorMessage = null, nowMs = 1_700_007_200_000L)
        val recoveredEntry = store.snapshot()[GuideHealthStore.extraEpgKey("epg_1")]
        assertNotNull(recoveredEntry)
        assertEquals(0, recoveredEntry!!.consecutiveFailures)
        assertEquals("", recoveredEntry.lastGuideError)
        assertEquals(1_700_007_200L, recoveredEntry.lastGuideSuccessEpochSec)
    }

    @Test
    fun l095_uxPreferencesStoreRoundTripsFollowAutoRecordRulesForDefaultProfile() {
        val prefs = InMemoryPreferencesStore()
        UxPreferencesStore.toggleFollowedProgramme(
            prefs = prefs,
            profileId = UserProfileEntity.DEFAULT_ID,
            titleQuery = "F1 Grand Prix",
            channelId = "ch_f1",
            createRule = {
                FollowedProgrammeRule(
                    id = "rule_1",
                    profileId = UserProfileEntity.DEFAULT_ID,
                    titleQuery = "F1 Grand Prix",
                    channelId = "ch_f1",
                    autoRecord = true,
                )
            },
            nowMs = 1_700_000_000_000L,
        )
        val loaded = UxPreferencesStore.readFollowedProgrammes(prefs, profileId = UserProfileEntity.DEFAULT_ID)
        assertEquals(1, loaded.size)
        assertEquals("F1 Grand Prix", loaded[0].titleQuery)
        assertEquals("ch_f1", loaded[0].channelId)
        assertTrue(loaded[0].autoRecord)
    }

    @Test
    fun l086_stoppedUnplayableRecordingMapsToStoppedByUserAndSuppressesNotification() {
        val stoppedFailed = recordingOutcome(playable = false, stopped = true)
        assertEquals(Recording.FAILED, stoppedFailed.status)
        assertEquals(RecordingDetailCodes.STOPPED_BY_USER, stoppedFailed.detailCode)
        assertFalse(RecordingScheduler.shouldNotifyRecordingOutcome(stoppedFailed.status, stoppedFailed.detailCode))

        val stoppedComplete = recordingOutcome(playable = true, stopped = true)
        assertEquals(Recording.COMPLETE, stoppedComplete.status)
        assertEquals(RecordingDetailCodes.STOPPED_BY_USER, stoppedComplete.detailCode)
        assertFalse(RecordingScheduler.shouldNotifyRecordingOutcome(stoppedComplete.status, stoppedComplete.detailCode))
    }

    // =========================================================================
    // H09 & M040 pure-JVM constituent checks
    // =========================================================================

    @Test
    fun h09_stalkerSchemeRejectedAsDirectMpvUrlUntilPortalMaterializesHttpsTarget() = runBlocking {
        assertFalse(MpvStreamSecurity.isAllowedPlaybackUrl("stalker://portal/123"))
        val portalReq = ResolvedPlaybackRequest(
            url = "stalker://portal/123",
            userAgent = "Dialbird/3.6",
            resolvePortalLinkSuspend = {
                ResolvedPlaybackRequest(
                    url = "https://cdn.example.invalid/live/stream.ts",
                    userAgent = "Dialbird/3.6",
                )
            },
        )
        val materialized = portalReq.materializeAsync()
        assertEquals("https://cdn.example.invalid/live/stream.ts", materialized.url)
        assertTrue(MpvStreamSecurity.isAllowedPlaybackUrl(materialized.url))

        val publicClient = OkHttpClient.Builder()
            .dns(object : Dns {
                override fun lookup(hostname: String): List<InetAddress> =
                    listOf(InetAddress.getByAddress(hostname, byteArrayOf(93.toByte(), 184.toByte(), 216.toByte(), 34.toByte())))
            })
            .build()
        assertTrue(
            MpvStreamSecurity.resolveAuthenticatedRedirects(materialized, httpClient = publicClient, isLive = true)
                is MpvStreamSecurity.RedirectResolutionResult.Success,
        )
    }

    @Test
    fun m040_tunnelingPolicyDisablesAtNonUnitySpeedAndRestoresAt1x() {
        val tunneledLiveCfg = PlayerEngineConfig(
            audioOutputMode = AudioOutputMode.AUTO,
            tunneledPlayback = true,
        )
        assertTrue(
            DialbirdAudioSinkWrapper.shouldEnableTunneling(
                config = tunneledLiveCfg,
                isMultiView = false,
                isLiveContent = true,
                isTvDevice = true,
                bluetoothAudioActive = false,
                playbackSpeed = 1.0f,
            ),
        )
        assertFalse(
            DialbirdAudioSinkWrapper.shouldEnableTunneling(
                config = tunneledLiveCfg,
                isMultiView = false,
                isLiveContent = true,
                isTvDevice = true,
                bluetoothAudioActive = false,
                playbackSpeed = 1.5f,
            ),
        )
        assertTrue(
            DialbirdAudioSinkWrapper.shouldEnableTunneling(
                config = tunneledLiveCfg,
                isMultiView = false,
                isLiveContent = true,
                isTvDevice = true,
                bluetoothAudioActive = false,
                playbackSpeed = 1.0f,
            ),
        )
    }

    // =========================================================================
    // Helpers
    // =========================================================================

    private fun buildAnnexBHevcSps(
        profileIdc: Int,
        levelIdc: Int,
        width: Int,
        height: Int,
    ): ByteArray {
        val bits = ArrayList<Int>(256)
        fun writeBits(value: Int, count: Int) {
            for (shift in (count - 1) downTo 0) {
                bits.add((value ushr shift) and 1)
            }
        }
        fun writeUe(value: Int) {
            val codeNum = value + 1
            var numBits = 0
            var tmp = codeNum
            while (tmp > 0) {
                numBits++
                tmp = tmp ushr 1
            }
            repeat(numBits - 1) { bits.add(0) }
            writeBits(codeNum, numBits)
        }

        // sps_video_parameter_set_id(4), sps_max_sub_layers_minus1(3), sps_temporal_id_nesting_flag(1)
        writeBits(0, 4)
        writeBits(0, 3)
        writeBits(1, 1)

        // profile_tier_level(1, 0)
        writeBits(0, 2) // general_profile_space
        writeBits(0, 1) // general_tier_flag
        writeBits(profileIdc, 5)
        // general_profile_compatibility_flags (32 bits)
        writeBits(0x20, 8)
        writeBits(0, 8)
        writeBits(0, 8)
        writeBits(0, 8)
        // constraint bytes (6 bytes)
        writeBits(0x90, 8)
        repeat(5) { writeBits(0, 8) }
        // general_level_idc
        writeBits(levelIdc, 8)

        writeUe(0) // sps_seq_parameter_set_id
        writeUe(1) // chroma_format_idc = 4:2:0
        writeUe(width)
        writeUe(height)
        writeBits(0, 1) // conformance_window_flag
        writeUe(2) // bit_depth_luma_minus8
        writeUe(2) // bit_depth_chroma_minus8
        writeUe(4) // log2_max_pic_order_cnt_lsb_minus4
        writeBits(0, 1) // sps_sub_layer_ordering_info_present_flag
        writeUe(4) // sps_max_dec_pic_buffering_minus1[0]
        writeUe(2) // sps_max_num_reorder_pics[0]
        writeUe(0) // sps_max_latency_increase_plus1[0]
        writeUe(0) // log2_min_luma_coding_block_size_minus3
        writeUe(3) // log2_diff_max_min_luma_coding_block_size
        writeUe(0) // log2_min_luma_transform_block_size_minus2
        writeUe(3) // log2_diff_max_min_luma_transform_block_size
        writeUe(2) // max_transform_hierarchy_depth_inter
        writeUe(2) // max_transform_hierarchy_depth_intra
        writeBits(0, 1) // scaling_list_enabled_flag
        writeBits(1, 1) // amp_enabled_flag
        writeBits(1, 1) // sample_adaptive_offset_enabled_flag
        writeBits(0, 1) // pcm_enabled_flag
        writeUe(0) // num_short_term_ref_pic_sets
        writeBits(0, 1) // long_term_ref_pics_present_flag
        writeBits(1, 1) // sps_temporal_mvp_enabled_flag
        writeBits(1, 1) // strong_intra_smoothing_enabled_flag
        writeBits(0, 1) // vui_parameters_present_flag
        writeBits(0, 1) // sps_extension_present_flag
        writeBits(1, 1) // rbsp_stop_one_bit
        while (bits.size % 8 != 0) bits.add(0)

        val rbsp = ByteArray(bits.size / 8) { byteIdx ->
            var v = 0
            for (b in 0 until 8) {
                v = (v shl 1) or bits[byteIdx * 8 + b]
            }
            v.toByte()
        }
        // Wrap with Annex-B 3-byte start code + HEVC SPS NAL header (type 33 -> 0x42, 0x01) + emulation prevention.
        val out = ArrayList<Byte>(rbsp.size + 8)
        out.add(0x00)
        out.add(0x00)
        out.add(0x01)
        out.add(0x42)
        out.add(0x01)
        var zeroCount = 0
        for (byte in rbsp) {
            val unsigned = byte.toInt() and 0xFF
            if (zeroCount >= 2 && unsigned <= 0x03) {
                out.add(0x03)
                zeroCount = 0
            }
            out.add(byte)
            zeroCount = if (unsigned == 0) zeroCount + 1 else 0
        }
        return out.toByteArray()
    }
}
