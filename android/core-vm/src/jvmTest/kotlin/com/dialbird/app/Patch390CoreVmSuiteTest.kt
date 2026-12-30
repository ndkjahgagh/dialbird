package com.dialbird.app

import com.dialbird.app.data.config.FollowedProgrammeRule
import com.dialbird.app.data.config.InMemorySecretStore
import com.dialbird.app.data.config.PlexConfig
import com.dialbird.app.data.config.PlexPlaybackMode
import com.dialbird.app.data.config.PlexRouteTier
import com.dialbird.app.data.config.SourceSecrets
import com.dialbird.app.data.config.UxPreferencesStore
import com.dialbird.app.data.db.AutoDvrRuleEntity
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.EpgProgramEntity
import com.dialbird.app.data.db.FavoriteChannelEntity
import com.dialbird.app.data.db.GroupPrefEntity
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.db.SourceType
import com.dialbird.app.data.db.UserProfileEntity
import com.dialbird.app.data.ingest.IptvHttpClient
import com.dialbird.app.player.api.SlotPlaybackStatus
import com.dialbird.app.plex.PLEX_CONTINUE_WATCHING_HUB_ID
import com.dialbird.app.plex.PlexClient
import com.dialbird.app.plex.PlexHub
import com.dialbird.app.plex.PlexMediaItem
import com.dialbird.app.recording.AutoDvrRuleTypes
import com.dialbird.app.recording.Recording
import com.dialbird.app.recording.ScheduledWindowTrim
import com.dialbird.app.store.CatalogIndex
import com.dialbird.app.vm.PlexController
import com.dialbird.app.vm.PlexHost
import com.dialbird.app.vm.ToastController
import com.dialbird.app.vm.core.DvrPlatform
import com.dialbird.app.vm.core.JvmDvrPlatform
import com.dialbird.app.vm.core.KeyTokenStrings
import com.dialbird.app.vm.core.PlaybackHost
import com.dialbird.app.vm.core.PlexPlatform
import com.dialbird.app.vm.core.UiStateAccess
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Wave 2 (`v3.9.0`) core-vm regression tests covering:
 * - `C1`: Narrow `CatalogSourceKey` + EPG-only rebuild on `epgOffsetMinutes` change
 * - `C3`: Lazy `CatalogIndex.byFeedKey` and `byTvgIdLower`
 * - `C5`: Early-exit `MainUiState.catchupCapableSourceIds`
 * - `C7`: Single cold-start projection with hidden groups + initial favorites
 * - `B4`: `effectiveGuideIds` wiring in `AutoDvrDelegate` & `FollowAndWatchlistDelegate` (Rule 3)
 * - `DA-R2`: Metadata-only fast path & secret persistence for Dispatcharr DVR API credential edits
 * - `PU-R5`: Relay does not stamp `lastHomeSmartDownloadSyncAtMs` throttle
 * - `RD-17`: `setHideUnstartedEpisodeSpoilers` republishes Watch Next on value changes
 */
class Patch390CoreVmSuiteTest {

    @Test
    fun c1_catalogSourceKeyIgnoresMetadataWritesAndTriggersEpgOnlyOnOffsetChange() = runIsolatedStoreTest { store, db, _, _, _, _ ->
        val src = PlaylistSourceEntity(
            id = "src-c1",
            name = "Original Name",
            sourceType = SourceType.XTREAM.name,
            classificationMode = "CURATED_PASSTHROUGH",
            priority = 0,
            maxConnections = 1,
            epgOffsetMinutes = 0,
            enabled = true,
        )
        // Unit check on CatalogSourceKey equality: metadata fields are excluded, sourceType is preserved.
        assertEquals(
            store.catalogProjection.sourceKeysOf(listOf(src)),
            store.catalogProjection.sourceKeysOf(
                listOf(src.copy(name = "Renamed", epgOffsetMinutes = 60, maxConnections = 4, lastSyncEpochSec = 999L)),
            ),
        )
        assertNotEquals(
            store.catalogProjection.sourceKeysOf(listOf(src)),
            store.catalogProjection.sourceKeysOf(listOf(src.copy(sourceType = SourceType.M3U_PLAYLIST.name))),
        )
        assertNotEquals(
            store.catalogProjection.sourceKeysOf(listOf(src)),
            store.catalogProjection.sourceKeysOf(listOf(src.copy(priority = 2))),
        )

        db.playlistSourceDao().upsert(src)
        db.channelDao().insertBatch(
            listOf(
                ChannelEntity(
                    channelId = "ch-c1",
                    sourceId = "src-c1",
                    streamRef = "xtream:live:1.ts",
                    tvgId = "c1.us",
                    tvgIdLower = "c1.us",
                    title = "C1 Channel",
                    rawGroup = "News",
                    bucket = "News",
                ),
            ),
        )
        store.catalogProjection.observeDatabase()
        assertTrue(
            "Initial catalog projection must publish",
            awaitCondition { store.catalogProjection.catalogProjectionGen.get() >= 1L && store.uiState.value.sources.size == 1 },
        )
        assertTrue("Initial EPG index must run", awaitCondition { store.epgGuide.epgIndexGen.get() >= 1L })
        val projGenBefore = store.catalogProjection.catalogProjectionGen.get()
        val epgGenBefore = store.epgGuide.epgIndexGen.get()

        // Metadata-only rename + epgOffsetMinutes update: must NOT re-project catalog, MUST update UI sources & rebuild EPG.
        db.playlistSourceDao().updateSourceMetadata(
            id = "src-c1",
            name = "Renamed Source",
            priority = 0,
            epgOffsetMinutes = 60,
            manualExpiryEpochSec = null,
            maxConnections = 2,
        )
        assertTrue(
            "UI sources must reflect metadata rename",
            awaitCondition { store.uiState.value.sources.firstOrNull()?.name == "Renamed Source" },
        )
        assertTrue(
            "epgOffsetMinutes change must trigger EPG-only rebuild",
            awaitCondition { store.epgGuide.epgIndexGen.get() > epgGenBefore },
        )
        delay(100L)
        assertEquals(
            "Metadata-only source edit must NOT trigger a full catalog projection",
            projGenBefore,
            store.catalogProjection.catalogProjectionGen.get(),
        )
    }

    @Test
    fun c3_and_c5_catalogIndexSecondaryMapsAndCatchupCapableSourceIds() {
        val ch1 = ChannelEntity(
            channelId = "c1",
            sourceId = "xc1",
            streamRef = "xtream:live:1.ts",
            tvgId = "espn.us",
            tvgIdLower = "espn.us",
            title = "ESPN HD",
            canonicalKey = "espn_us",
            hasCatchup = true,
        )
        val ch2 = ChannelEntity(
            channelId = "c2",
            sourceId = "st1",
            streamRef = "stalker:1",
            tvgId = "tnt.us",
            tvgIdLower = "tnt.us",
            title = "TNT HD",
            canonicalKey = "tnt_us",
            hasCatchup = true,
        )
        val index = CatalogIndex(listOf(ch1, ch2))
        assertEquals(ch1, index.byId["c1"])
        assertEquals(listOf(ch1), index.byFeedKey["espn_us"])
        assertEquals(listOf(ch2), index.byTvgIdLower["tnt.us"])
        assertEquals(listOf(ch1), index.byNormTitle["ESPN HD"])

        val state = MainUiState(
            sources = listOf(
                PlaylistSourceEntity("xc1", "XC", SourceType.XTREAM.name, "CURATED_PASSTHROUGH", enabled = true),
                PlaylistSourceEntity("st1", "Stalker", SourceType.STALKER.name, "CURATED_PASSTHROUGH", enabled = true),
                PlaylistSourceEntity("xc2", "Disabled", SourceType.XTREAM.name, "CURATED_PASSTHROUGH", enabled = false),
            ),
            allEnabledChannels = listOf(
                ch1,
                ch2,
                ch1.copy(channelId = "c3", sourceId = "xc2", hasCatchup = true),
            ),
        )
        assertEquals(setOf("xc1"), state.catchupCapableSourceIds)
    }

    @Test
    fun c7_coldStartWithHiddenGroupsDoesNotDuplicateProjectionOnInitialFavorites() = runIsolatedStoreTest { store, db, _, _, _, _ ->
        db.playlistSourceDao().upsert(
            PlaylistSourceEntity(
                id = "src-c7",
                name = "C7 Source",
                sourceType = SourceType.XTREAM.name,
                classificationMode = "CURATED_PASSTHROUGH",
                enabled = true,
            ),
        )
        db.channelDao().insertBatch(
            listOf(
                ChannelEntity(
                    channelId = "ch-fav-hidden",
                    sourceId = "src-c7",
                    streamRef = "xtream:live:10.ts",
                    title = "Hidden Fav",
                    rawGroup = "HiddenGroup",
                    bucket = "HiddenGroup",
                ),
                ChannelEntity(
                    channelId = "ch-nonfav-hidden",
                    sourceId = "src-c7",
                    streamRef = "xtream:live:11.ts",
                    title = "Hidden NonFav",
                    rawGroup = "HiddenGroup",
                    bucket = "HiddenGroup",
                ),
            ),
        )
        db.groupPrefDao().upsert(GroupPrefEntity(groupKey = "HiddenGroup", hidden = true))
        db.favoriteDao().upsert(FavoriteChannelEntity(channelId = "ch-fav-hidden", addedEpochSec = 100L))

        store.catalogProjection.observeDatabase()
        assertTrue(
            "Initial projection and Room favorites load must complete",
            awaitCondition {
                store.catalogProjection.catalogProjectionGen.get() >= 1L &&
                    store.catalogProjection.hasLoadedFavoritesFromRoom &&
                    "ch-fav-hidden" in store.uiState.value.favoriteChannelIds
            },
        )
        delay(120L)
        assertEquals(
            "Cold start with hidden groups + initial favorites must project strictly once",
            1L,
            store.catalogProjection.catalogProjectionGen.get(),
        )
        val shownIds = store.uiState.value.visibleChannels.map { it.channelId }.toSet()
        assertTrue("Favorite inside hidden group must stay visible", "ch-fav-hidden" in shownIds)
        assertFalse("Non-favorite inside hidden group must stay hidden", "ch-nonfav-hidden" in shownIds)
    }

    @Test
    fun b4_autoDvrAndFollowedProgrammesUseEffectiveGuideIdsForRule3Channels() {
        val scheduledAuto = CopyOnWriteArrayList<Recording>()
        val platform = ControllableStorePlatformHost(nowMs = 1_800_000_000_000L)
        val nowSec = platform.nowMs / 1000L
        val prefs = com.dialbird.app.data.config.InMemoryPreferencesStore()
        val recordingPlatform = object : DvrPlatform by JvmDvrPlatform(prefs) {
            override suspend fun scheduleAutoDvrRecording(
                item: Recording,
                prePaddingMinutes: Int,
                postPaddingMinutes: Int,
                trims: List<ScheduledWindowTrim>,
            ) {
                scheduledAuto.add(item)
            }
        }
        runIsolatedStoreTest(
            prefs = prefs,
            platform = platform,
            dvrPlatform = recordingPlatform,
        ) { store, db, _, _, _, _ ->
            val src = PlaylistSourceEntity(
                id = "src-b4",
                name = "B4 Source",
                sourceType = SourceType.XTREAM.name,
                classificationMode = "CURATED_PASSTHROUGH",
                enabled = true,
            )
            db.playlistSourceDao().upsert(src)
            val donor = ChannelEntity(
                channelId = "ch-donor",
                sourceId = "src-b4",
                streamRef = "xtream:live:1.ts",
                tvgId = "espn.us",
                tvgIdLower = "espn.us",
                title = "ESPN HD",
                canonicalKey = "espn_us",
                rawGroup = "Sports",
                bucket = "Sports",
            )
            val copyWithoutTvg = ChannelEntity(
                channelId = "ch-copy-blank-tvg",
                sourceId = "src-b4",
                streamRef = "xtream:live:2.ts",
                tvgId = "",
                tvgIdLower = "",
                title = "ESPN Backup",
                canonicalKey = "espn_us",
                rawGroup = "Sports",
                bucket = "Sports",
            )
            db.channelDao().insertBatch(listOf(donor, copyWithoutTvg))
            db.epgProgramDao().insertBatch(
                listOf(
                    EpgProgramEntity(
                        sourceId = "src-b4",
                        tvgIdLower = "espn.us",
                        startEpochSec = nowSec + 3_600L,
                        endEpochSec = nowSec + 7_200L,
                        title = "Championship Finals",
                    ),
                ),
            )
            db.autoDvrRuleDao().upsert(
                AutoDvrRuleEntity(
                    id = "rule-b4",
                    label = "Finals on Copy",
                    ruleType = AutoDvrRuleTypes.CHANNEL_SHOW,
                    matchQuery = "Championship Finals",
                    channelId = "ch-copy-blank-tvg",
                    enabled = true,
                ),
            )
            val followRule = FollowedProgrammeRule(
                id = "follow-b4",
                profileId = UserProfileEntity.DEFAULT_ID,
                titleQuery = "Championship Finals",
                channelId = "ch-copy-blank-tvg",
                channelName = "ESPN Backup",
                createdAtEpochMs = platform.nowMs,
                updatedAtEpochMs = platform.nowMs,
            )
            UxPreferencesStore.replaceFollowedProgrammesAll(prefs, listOf(followRule))
            store.uiStateHolder.update {
                it.copy(
                    sources = listOf(src),
                    allEnabledChannels = listOf(donor, copyWithoutTvg),
                    visibleChannels = listOf(donor, copyWithoutTvg),
                    followedProgrammes = listOf(followRule),
                    // Deliberately leave effectiveGuideIds empty to verify both delegates also resolve Rule 3 fallback!
                    effectiveGuideIds = emptyMap(),
                )
            }

            store.dvr.evaluateAutoDvrRules()
            assertTrue(
                "AutoDvrDelegate must schedule recording on blank-tvgId Rule 3 copy channel",
                awaitCondition { scheduledAuto.any { it.channelId == "ch-copy-blank-tvg" && it.title == "Championship Finals" } },
            )

            store.uxPersonalization.evaluateFollowedProgrammesAsync()
            assertTrue(
                "FollowAndWatchlistDelegate must match upcoming programme on blank-tvgId Rule 3 copy channel",
                awaitCondition {
                    store.uiState.value.upcomingFollowedMatches.any {
                        it.channelId == "ch-copy-blank-tvg" && it.programTitle == "Championship Finals"
                    }
                },
            )
        }
    }

    @Test
    fun daR2_editingDispatcharrDvrApiCredsIsMetadataOnlyAndPersistsSecrets() = runIsolatedStoreTest { store, db, _, _, secrets, _ ->
        val baseSecrets = SourceSecrets(
            dispatcharrUrl = "https://dsp.invalid:9191",
            dispatcharrProfile = "main",
            xtreamUsername = "xc_user",
            xtreamPassword = "xc_pass",
            dispatcharrApiUsername = "old_api_user",
            dispatcharrApiPassword = "old_api_pass",
            dispatcharrApiToken = "old_token",
            configuredMaxConnections = 2,
        )
        val editedSecrets = baseSecrets.copy(
            dispatcharrApiUsername = "new_api_user",
            dispatcharrApiPassword = "new_api_pass",
            dispatcharrApiToken = "new_token",
        )
        assertEquals(
            store.sync.normalizedSecretsForMetadataCheck(baseSecrets, keepDiscovered = true),
            store.sync.normalizedSecretsForMetadataCheck(editedSecrets, keepDiscovered = true),
        )

        val src = PlaylistSourceEntity(
            id = "dsp-r2",
            name = "My Dispatcharr",
            sourceType = SourceType.DISPATCHARR.name,
            classificationMode = "CURATED_PASSTHROUGH",
            priority = 0,
            maxConnections = 2,
            includeUnmatchedGroups = true,
            lastSyncEpochSec = 1_750_000_000L,
            lineupDigest = "digest-keep-me",
            enabled = true,
        )
        db.playlistSourceDao().upsert(src)
        secrets.setSecrets("dsp-r2", baseSecrets)

        store.sync.persistSource(src, editedSecrets)

        val storedSecrets = secrets.getSecrets("dsp-r2")
        assertEquals("new_api_user", storedSecrets.dispatcharrApiUsername)
        assertEquals("new_api_pass", storedSecrets.dispatcharrApiPassword)
        assertEquals("new_token", storedSecrets.dispatcharrApiToken)

        val storedRow = db.playlistSourceDao().getById("dsp-r2")
        assertEquals(
            "Metadata-only fast path must preserve lineupDigest without resetting sync state",
            "digest-keep-me",
            storedRow?.lineupDigest,
        )
        assertEquals(1_750_000_000L, storedRow?.lastSyncEpochSec)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun puR5_plexLibraryDelegateDoesNotStampSmartSyncThrottleOnRelay() = runBlocking {
        val (mainExecutor, mainDisp) = newDaemonSingleThreadDispatcher("dialbird-pur5-main")
        Dispatchers.setMain(mainDisp)
        val tempDir = Files.createTempDirectory("dialbird-patch390-pur5-").toFile()
        val db = DialbirdDatabase.buildJvmDatabase(File(tempDir, "test.db"))
        val scope = CoroutineScope(SupervisorJob() + mainDisp)
        var okClient: OkHttpClient? = null
        var controller: PlexController? = null
        try {
            val lanHost = "192.168.1.50"
            val lanBase = "http://$lanHost:32400"
            val relayHost = "203-0-113-99.plex.direct"
            val relayBase = "https://$relayHost:8443"
            val reachableHosts = AtomicReference(setOf(relayHost))

            val rawOkClient = OkHttpClient.Builder().addInterceptor { chain ->
                val req = chain.request()
                val host = req.url.host
                val path = req.url.encodedPath
                val body = when {
                    host == "plex.tv" ->
                        """[{"name":"Den","clientIdentifier":"srv-pur5","provides":"server","connections":[{"uri":"$relayBase","local":false,"relay":true}]}]"""
                    host !in reachableHosts.get() -> throw IOException("unreachable: $host")
                    path == "/identity" -> """{"MediaContainer":{"machineIdentifier":"srv-pur5"}}"""
                    path == "/library/sections" -> """{"MediaContainer":{"Directory":[{"key":"1","title":"Movies","type":"movie"}]}}"""
                    else -> """{"MediaContainer":{"size":0}}"""
                }
                Response.Builder()
                    .request(req)
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(body.toResponseBody("application/json".toMediaType()))
                    .build()
            }.build().also { okClient = it }
            val httpClient = IptvHttpClient(rawOkClient)
            val cfg = PlexConfig(
                enabled = true,
                accountToken = "acc-tok",
                serverAccessToken = "srv-tok",
                clientIdentifier = "client-pur5",
                serverName = "Den",
                serverMachineId = "srv-pur5",
                lanBaseUrls = listOf(lanBase),
                wanBaseUrls = emptyList(),
            )
            val secrets = InMemorySecretStore().apply { setPlexConfig(cfg) }
            val uiFlow = MutableStateFlow(
                MainUiState(
                    enabledModules = MainUiState().enabledModules.copy(plex = true),
                    plex = PlexUiState(isConfigured = true, serverMachineId = "srv-pur5"),
                ),
            )
            val uiAccess = object : UiStateAccess {
                override val value: MainUiState get() = uiFlow.value
                override fun update(transform: (MainUiState) -> MainUiState) = uiFlow.update(transform)
            }
            val nowMs = AtomicLong(10_000_000L)
            val smartSyncCalls = CopyOnWriteArrayList<Triple<PlexConfig, String, PlexRouteTier>>()
            val host = object : PlexHost {
                override fun isHostForeground(): Boolean = true
                override val activeCastTarget: ActivePlaybackTarget? = null
                override val pendingCastTarget: ActivePlaybackTarget? = null
                override fun castPositionMs(): Long = 0L
                override fun slot0Status(): SlotPlaybackStatus? = null
                override fun refreshActiveConfiguredSecrets() = Unit
                override fun cancelCastCredentialWarning() = Unit
                override fun disconnectCast() = Unit
                override fun openPlexPlayback(
                    item: PlexMediaItem,
                    nextEpisode: PlexMediaItem?,
                    episodeQueue: List<PlexMediaItem>,
                    startOver: Boolean,
                    modeOverride: PlexPlaybackMode?,
                    overrideStartPositionMs: Long,
                ) = Unit
            }
            val playback = object : PlaybackHost {
                override var activeTarget: ActivePlaybackTarget? = null
                override fun isSinglePlayerOpen(): Boolean = false
                override fun closeSinglePlayer() = Unit
                override fun openChannelInSinglePlayer(channel: ChannelEntity, gameId: String?) = Unit
                override fun slot0PositionMs(): Long? = null
                override fun stopCastPlaybackIfMatches(predicate: (ActivePlaybackTarget?) -> Boolean) = Unit
            }
            val createdController = PlexController(
                parent = scope,
                ui = uiAccess,
                host = host,
                playback = playback,
                platform = PlexPlatform.NoOp,
                secretStore = secrets,
                dbProvider = { db },
                configMutex = Mutex(),
                toasts = ToastController(scope, mainImmediate = mainDisp),
                strings = KeyTokenStrings,
                clientFactory = { PlexClient(httpClient = httpClient) },
                ioDispatcher = Dispatchers.IO,
                mainImmediate = mainDisp,
                clock = nowMs::get,
                onSmartDownloadSyncRequested = { c, url, tier ->
                    smartSyncCalls.add(Triple(c, url, tier))
                },
            )
            controller = createdController

            // 1) Load home over RELAY: must succeed, skip smart sync, and NOT stamp throttle timestamp.
            withContext(mainDisp) { createdController.loadHomeHubs(forceRefresh = false) }
            assertTrue(
                "Home load over Relay must finish",
                awaitCondition { !uiFlow.value.plex.isLoadingHome && uiFlow.value.plex.sections.isNotEmpty() },
            )
            assertEquals(PlexRouteTier.RELAY, createdController.currentEndpoint?.tier)
            assertTrue("Relay must never invoke smart download sync", smartSyncCalls.isEmpty())

            // 2) Switch to LAN within 60 s (well below 30 min throttle): non-force home load MUST trigger smart sync.
            reachableHosts.set(setOf(lanHost, relayHost))
            nowMs.addAndGet(60_000L)
            val raced = withContext(mainDisp) { createdController.raceEndpoints(forceRefresh = true) }
            assertEquals(PlexRouteTier.LAN_HTTP, raced?.tier)
            withContext(mainDisp) { createdController.loadHomeHubs(forceRefresh = false) }
            assertTrue(
                "First non-Relay home load must invoke smart download sync immediately",
                awaitCondition { smartSyncCalls.size == 1 },
            )
            assertEquals(PlexRouteTier.LAN_HTTP, smartSyncCalls.single().third)

            // 3) Another non-force load 60 s later over LAN must now be throttled.
            nowMs.addAndGet(60_000L)
            withContext(mainDisp) { createdController.loadHomeHubs(forceRefresh = false) }
            assertTrue(awaitCondition { !uiFlow.value.plex.isLoadingHome })
            delay(80L)
            assertEquals("Subsequent LAN load within throttle window must stay throttled", 1, smartSyncCalls.size)
        } finally {
            try {
                closeDatabaseAfterWork(
                    scope = scope,
                    db = db,
                    onBeforeJoin = { withContext(mainDisp) { controller?.onCleared() } },
                )
            } finally {
                okClient?.shutdownForTest()
                tempDir.deleteRecursively()
                Dispatchers.resetMain()
                mainDisp.close()
                mainExecutor.shutdownNow()
            }
        }
    }

    @Test
    fun rd17_setHideUnstartedEpisodeSpoilersRepublishesWatchNext() {
        // Publish the count and its payload together. An independent counter can
        // become visible while the background callback is still mapping the keys.
        val lastPublishedKeys = CopyOnWriteArrayList<List<String>>()
        val plexPlatform = object : PlexPlatform {
            override fun publishWatchNext(items: List<PlexMediaItem>, plexConfig: PlexConfig, activeBaseUrl: String) {
                lastPublishedKeys.add(items.map { it.ratingKey })
            }
        }
        val secrets = InMemorySecretStore().apply {
            setPlexConfig(
                PlexConfig(
                    enabled = true,
                    accountToken = "acc-tok",
                    serverAccessToken = "srv-tok",
                    clientIdentifier = "client-rd17",
                    serverMachineId = "srv-rd17",
                    lanBaseUrls = listOf("http://192.168.1.50:32400"),
                ),
            )
        }
        runIsolatedStoreTest(
            secrets = secrets,
            plexPlatform = plexPlatform,
        ) { store, _, _, _, _, _ ->
            val ep = PlexMediaItem(
                ratingKey = "ep-99",
                key = "/library/metadata/ep-99",
                type = "episode",
                title = "Spoiler Episode",
            )
            store.uiStateHolder.update {
                it.copy(
                    enabledModules = it.enabledModules.copy(plex = true),
                    plex = it.plex.copy(
                        isConfigured = true,
                        serverMachineId = "srv-rd17",
                        activeBaseUrl = "http://192.168.1.50:32400",
                        hubs = listOf(
                            PlexHub(
                                hubIdentifier = PLEX_CONTINUE_WATCHING_HUB_ID,
                                title = "Continue Watching",
                                items = listOf(ep),
                            ),
                        ),
                    ),
                )
            }

            store.setHideUnstartedEpisodeSpoilers(true)
            assertTrue(
                "Enabling hideUnstartedEpisodeSpoilers must republish Watch Next",
                awaitCondition { lastPublishedKeys.size == 1 },
            )
            assertEquals(listOf("ep-99"), lastPublishedKeys.last())

            // Setting the same value again must be a no-op.
            store.setHideUnstartedEpisodeSpoilers(true)
            delay(80L)
            assertEquals(1, lastPublishedKeys.size)

            // Toggling back off must republish Watch Next again.
            store.setHideUnstartedEpisodeSpoilers(false)
            assertTrue(
                "Disabling hideUnstartedEpisodeSpoilers must republish Watch Next",
                awaitCondition { lastPublishedKeys.size == 2 },
            )
            assertEquals(listOf("ep-99"), lastPublishedKeys.last())
        }
    }
}
