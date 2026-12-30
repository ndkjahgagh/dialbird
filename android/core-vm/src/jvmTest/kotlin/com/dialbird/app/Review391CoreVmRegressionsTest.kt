package com.dialbird.app

import com.dialbird.app.data.config.EnabledAppModules
import com.dialbird.app.data.config.InMemoryPreferencesStore
import com.dialbird.app.data.config.InMemorySecretStore
import com.dialbird.app.data.config.ParentRules
import com.dialbird.app.data.config.ParentalControls
import com.dialbird.app.data.config.ParentalGate
import com.dialbird.app.data.config.PlexConfig
import com.dialbird.app.data.config.PlexPlaybackMode
import com.dialbird.app.data.config.PlexRouteTier
import com.dialbird.app.data.config.ResolvedPlaybackRequest
import com.dialbird.app.data.config.SourceSecrets
import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.ClassificationMode
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.EpgProgramEntity
import com.dialbird.app.data.db.PlaybackProgressEntity
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.db.ReminderEntity
import com.dialbird.app.data.db.SourceType
import com.dialbird.app.data.db.UserProfileEntity
import com.dialbird.app.data.ingest.HttpBufferedResponse
import com.dialbird.app.data.ingest.IptvHttpClient
import com.dialbird.app.player.api.SlotPlaybackStatus
import com.dialbird.app.plex.PlexClient
import com.dialbird.app.plex.PlexMediaItem
import com.dialbird.app.plex.PlexMediaPart
import com.dialbird.app.plex.PlexMediaVersion
import com.dialbird.app.plex.PlexPartSpan
import com.dialbird.app.plex.PlexPlaybackPlan
import com.dialbird.app.plex.PlexSessionOwner
import com.dialbird.app.vm.OfflineDownloadPolicy
import com.dialbird.app.vm.PlexController
import com.dialbird.app.vm.PlexHost
import com.dialbird.app.vm.ProfileController
import com.dialbird.app.vm.ReminderController
import com.dialbird.app.vm.ReminderHost
import com.dialbird.app.vm.ReminderProgrammePolicy
import com.dialbird.app.vm.ToastController
import com.dialbird.app.vm.VodDownloadController
import com.dialbird.app.vm.VodTransferRegistry
import com.dialbird.app.vm.core.JvmDvrPlatform
import com.dialbird.app.vm.core.KeyTokenStrings
import com.dialbird.app.vm.core.PlaybackHost
import com.dialbird.app.vm.core.PlexPlatform
import com.dialbird.app.vm.core.ReminderAlarms
import com.dialbird.app.vm.core.ReminderStore
import com.dialbird.app.vm.core.UiStateAccess
import com.dialbird.app.vm.core.VodDownloadPlatformHost
import com.dialbird.app.vod.VodCatalogItem
import com.dialbird.app.vod.VodCategory
import com.dialbird.app.vod.VodDetailInfo
import com.dialbird.app.vod.VodDownloadManager
import com.dialbird.app.vod.VodKind
import java.io.File
import java.net.InetAddress
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import okhttp3.Dns
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import okio.Path.Companion.toPath

/**
 * Targeted regression tests covering Wave 2 `core-vm` fixes (`VM-H-01`, `VM-H-02`, `VM-H-04`,
 * `VM-H-05`, `VM-H-06`, `VM-H-07`, `VM-H-08`, `VM-H-09`, `VM-H-10`, `VM-H-11`, `VM-H-12`,
 * `VM-H-16`, `VM-H-17`, and `VM-H-18`).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class Review391CoreVmRegressionsTest {

    private class FakeUi(initial: MainUiState) : UiStateAccess {
        val flow = MutableStateFlow(initial)
        override val value: MainUiState get() = flow.value
        override fun update(transform: (MainUiState) -> MainUiState) = flow.update(transform)
    }

    private class RecordingPlaybackHost(
        @Volatile override var activeTarget: ActivePlaybackTarget? = null,
        @Volatile var slotPositionMs: Long? = null,
    ) : PlaybackHost {
        val closeCalls = AtomicInteger(0)
        override fun isSinglePlayerOpen(): Boolean = activeTarget != null
        override fun closeSinglePlayer() {
            closeCalls.incrementAndGet()
            activeTarget = null
        }
        override fun openChannelInSinglePlayer(channel: ChannelEntity, gameId: String?) = Unit
        override fun slot0PositionMs(): Long? = slotPositionMs
        override fun stopCastPlaybackIfMatches(predicate: (ActivePlaybackTarget?) -> Boolean) = Unit
    }

    private class MinimalPlexHost : PlexHost {
        override fun isHostForeground(): Boolean = true
        override val activeCastTarget: ActivePlaybackTarget? = null
        override val pendingCastTarget: ActivePlaybackTarget? = null
        override fun castPositionMs(): Long = 0L
        override fun slot0Status(): SlotPlaybackStatus? = SlotPlaybackStatus.READY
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

    private data class RecordedHttpCall(
        val method: String,
        val url: String,
        val token: String?,
        val stateParam: String?,
        val timeParam: String?,
    )

    private fun buildMockPlexClient(
        recorded: CopyOnWriteArrayList<RecordedHttpCall>,
        machineId: String = "srv-391",
        switchUserUuid: String = "u-child",
        switchUserToken: String = "tok-child",
        singleUser: Boolean = false,
    ): OkHttpClient {
        val dns = object : Dns {
            override fun lookup(hostname: String): List<InetAddress> = listOf(
                InetAddress.getByName(if (hostname == "plex.tv") "203.0.113.10" else "192.168.0.50"),
            )
        }
        return IptvHttpClient.createGuardedClient(upstreamDns = dns, defaultAllowPrivateLan = true)
            .newBuilder()
            .addInterceptor { chain ->
                val req = chain.request()
                val url = req.url.toString()
                recorded += RecordedHttpCall(
                    method = req.method,
                    url = url,
                    token = req.header("X-Plex-Token"),
                    stateParam = req.url.queryParameter("state"),
                    timeParam = req.url.queryParameter("time"),
                )
                val body = when {
                    "/identity" in url ->
                        """{"MediaContainer":{"machineIdentifier":"$machineId","version":"1.41.0"}}"""
                    "/api/v2/home/users/u-owner/switch" in url ->
                        """{"id":1,"uuid":"u-owner","title":"Owner","admin":true,"protected":false,"restricted":false,"authToken":"tok-owner"}"""
                    "/api/v2/home/users/$switchUserUuid/switch" in url ->
                        """{"id":2,"uuid":"$switchUserUuid","title":"Child","admin":false,"protected":false,"restricted":true,"authToken":"$switchUserToken"}"""
                    "/api/v2/home/users" in url && singleUser ->
                        """{"users":[{"id":1,"uuid":"u-owner","title":"Owner","admin":true,"protected":false,"restricted":false}]}"""
                    "/api/v2/home/users" in url ->
                        """{"users":[{"id":1,"uuid":"u-owner","title":"Owner","admin":true,"protected":false,"restricted":false},{"id":2,"uuid":"$switchUserUuid","title":"Child","admin":false,"protected":false,"restricted":true}]}"""
                    else -> """{"MediaContainer":{"size":0}}"""
                }
                Response.Builder()
                    .request(req)
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(body.toResponseBody("application/json".toMediaType()))
                    .build()
            }
            .build()
    }

    @Test
    fun vmH01_followProgrammeReminderWithLeadTimeChecksRatingOnRestrictedProfile() = runIsolatedStoreTest { _, db, _, _, _, platform ->
        val source = PlaylistSourceEntity(
            id = "src-h01",
            name = "Family Source",
            sourceType = SourceType.M3U_PLAYLIST.name,
            classificationMode = ClassificationMode.CURATED_PASSTHROUGH.name,
            enabled = true,
            epgOffsetMinutes = 0,
        )
        val channel = ChannelEntity(
            channelId = "ch_h01",
            sourceId = source.id,
            streamRef = "https://example.com/live.ts",
            tvgId = "tvg.h01",
            tvgIdLower = "tvg.h01",
            title = "Family Channel",
            visibility = "visible",
            tvgShiftMinutes = 30,
        )
        val baseStart = (platform.nowMs / 1000L) + 7_200L
        val lateStart = baseStart + 3_600L
        db.playlistSourceDao().upsert(source)
        db.channelDao().insertBatch(listOf(channel))
        db.epgProgramDao().insertBatch(
            listOf(
                EpgProgramEntity(
                    sourceId = source.id,
                    tvgIdLower = "tvg.h01",
                    startEpochSec = baseStart,
                    endEpochSec = baseStart + 1_800L,
                    title = "Morning Cartoons",
                    contentRating = "TV-G",
                ),
                EpgProgramEntity(
                    sourceId = source.id,
                    tvgIdLower = "tvg.h01",
                    startEpochSec = lateStart,
                    endEpochSec = lateStart + 1_800L,
                    title = "Late Thriller",
                    contentRating = "TV-MA",
                ),
            ),
        )

        // Follow-a-Programme reminders fire notifyBeforeMinutes (10 min = 600s) before providerStartEpochSec.
        val allowedFollow = ReminderEntity(
            reminderId = "follow_rule1_${channel.channelId}_$baseStart",
            title = "Morning Cartoons",
            channelId = channel.channelId,
            triggerEpochSec = baseStart - 600L,
        )
        val blockedFollow = ReminderEntity(
            reminderId = "follow_rule2_${channel.channelId}_$lateStart",
            title = "Late Thriller",
            channelId = channel.channelId,
            triggerEpochSec = lateStart - 600L,
        )
        val kidsRules = ParentalGate.effectiveRules(
            ParentRules(enabled = false),
            UserProfileEntity(id = "kid-h01", name = "Kid", isKidsProfile = true),
        )

        assertTrue(
            ReminderProgrammePolicy.allows(db, allowedFollow, channel, pref = null, ownerRules = kidsRules, activeRules = kidsRules),
            "Follow-a-Programme reminder with notifyBeforeMinutes=10 must be allowed on Kids profile when rating is TV-G",
        )
        assertFalse(
            ReminderProgrammePolicy.allows(db, blockedFollow, channel, pref = null, ownerRules = kidsRules, activeRules = kidsRules),
            "Follow-a-Programme reminder with notifyBeforeMinutes=10 must be blocked on Kids profile when rating is TV-MA",
        )
    }

    @Test
    fun vmH02_vmH04_adultIptvVodItemPurgedOnProfileSwitchAndRejectedByOfflineDownloadPolicy() = runIsolatedStoreTest { store, _, _, _, _, _ ->
        // VM-H-04: Kids settings unlocked removes mutation lock while Kids effectiveParentRules still enforce blockAdult=true.
        val kidsUnlockedSettingsState = MainUiState(
            activeProfile = UserProfileEntity(id = "kid-h04", name = "Kid", isKidsProfile = true),
            kidsSettingsUnlocked = true,
            parent = ParentRules(enabled = false),
        )
        assertFalse(kidsUnlockedSettingsState.isMutationRestricted)
        assertTrue(kidsUnlockedSettingsState.effectiveParentRules.restricted)
        assertTrue(
            OfflineDownloadPolicy.allowsEnqueue(
                categoryName = "Family Movies",
                contentRating = "G",
                state = kidsUnlockedSettingsState,
                isAdult = false,
            ),
            "Non-adult G-rated VOD item must remain enqueueable when mutation lock is cleared",
        )
        assertFalse(
            OfflineDownloadPolicy.allowsEnqueue(
                categoryName = "Family Movies",
                contentRating = "G",
                state = kidsUnlockedSettingsState,
                isAdult = true,
            ),
            "Provider-flagged isAdult=true VOD item must be rejected by OfflineDownloadPolicy regardless of benign category/rating",
        )

        // VM-H-02: Applying parental restriction must purge isAdult=true IPTV VOD categories, items, and
        // selectedDetail while keeping benign items, and switching to a Kids profile must never leave adult VOD behind.
        assertNull(store.submitParentPin("2468", create = true))
        store.changeParentRules(store.uiState.value.parent.copy(blockAdult = true))
        assertTrue(awaitCondition { store.uiState.value.parent.blockAdult })
        val kid = store.createProfile(name = "Kid H02", isKidsProfile = true)
        val safeCat = VodCategory(id = "cat-fam", name = "Family Movies", kind = VodKind.MOVIE, isAdult = false)
        val adultCat = VodCategory(id = "cat-adult", name = "Featured", kind = VodKind.MOVIE, isAdult = true)
        val safeItem = VodCatalogItem(
            id = "vod-safe",
            sourceId = "src-h02",
            kind = VodKind.MOVIE,
            title = "Safe Adventure",
            categoryId = safeCat.id,
            categoryName = safeCat.name,
            rating = "G",
            isAdult = false,
        )
        val adultItem = VodCatalogItem(
            id = "vod-adult",
            sourceId = "src-h02",
            kind = VodKind.MOVIE,
            title = "Flagged Feature",
            categoryId = safeCat.id,
            categoryName = safeCat.name,
            rating = "G",
            isAdult = true,
        )
        fun seedIptvVodState() {
            store.uiStateHolder.update { cur ->
                cur.copy(
                    iptvVod = IptvVodUiState(
                        selectedSourceId = "src-h02",
                        selectedKind = VodKind.MOVIE,
                        categories = listOf(safeCat, adultCat),
                        selectedCategoryId = safeCat.id,
                        items = listOf(safeItem, adultItem),
                        selectedDetail = VodDetailInfo(item = adultItem),
                        isLoadingDetail = true,
                    ),
                )
            }
        }
        seedIptvVodState()
        store.lockParentalControls()
        assertTrue(awaitCondition { store.uiState.value.parent.restricted })
        val lockedVod = store.uiState.value.iptvVod
        assertEquals(listOf(safeCat.id), lockedVod.categories.map { it.id })
        assertEquals(listOf(safeItem.id), lockedVod.items.map { it.id })
        assertNull(lockedVod.selectedDetail)
        assertFalse(lockedVod.isLoadingDetail)

        assertNull(store.submitParentPin("2468", create = false))
        seedIptvVodState()
        assertTrue(store.switchProfile(kid.id))
        assertTrue(awaitCondition { store.uiState.value.activeProfile.id == kid.id })
        val kidVod = store.uiState.value.iptvVod
        assertTrue(kidVod.categories.none { it.isAdult })
        assertTrue(kidVod.items.none { it.isAdult })
        assertNull(kidVod.selectedDetail)
        assertFalse(kidVod.isLoadingDetail)
        val kidRules = ParentalGate.effectiveRules(ParentRules(enabled = false), kid)
        assertTrue(ParentalGate.allowsVodItem(safeCat.name, kidRules, isAdult = safeCat.isAdult))
        assertFalse(ParentalGate.allowsVodItem(adultCat.name, kidRules, isAdult = adultCat.isAdult))
        assertFalse(ParentalGate.allowsVodItem(adultItem.categoryName, kidRules, contentRating = adultItem.rating, isAdult = adultItem.isAdult))
    }

    @Test
    fun vmH05_catchupDeepLinkEnforcesProgrammeRatingUnderExternalLauncherRules() = runIsolatedStoreTest { store, db, engine, _, secrets, platform ->
        engine.autoEmitReadyOnOpen = true
        // Create PIN & set ceiling TV-PG while keeping parental temporarily unlocked:
        // external catch-up deep links must still enforce locked rules via ParentalGate.forExternalLauncher.
        assertNull(store.submitParentPin("2468", create = true))
        store.changeParentRules(store.uiState.value.parent.copy(maxRating = "TV-PG"))
        assertTrue(awaitCondition { store.uiState.value.parent.maxRating == "TV-PG" && store.uiState.value.parent.unlocked })

        val source = PlaylistSourceEntity(
            id = "src-h05",
            name = "Catchup Source",
            sourceType = SourceType.XTREAM.name,
            classificationMode = ClassificationMode.CURATED_PASSTHROUGH.name,
            enabled = true,
        )
        val channel = ChannelEntity(
            channelId = "ch-h05",
            sourceId = source.id,
            streamRef = "xtream:live:505",
            tvgId = "cu.h05",
            tvgIdLower = "cu.h05",
            title = "Archive Channel",
            bucket = "General",
            visibility = "visible",
            hasCatchup = true,
            catchupType = "xc",
            catchupDays = 7,
        )
        secrets.setSecrets(
            source.id,
            SourceSecrets(xtreamBaseUrl = "https://archive.example.com", xtreamUsername = "u", xtreamPassword = "p"),
        )
        val nowSec = platform.nowMs / 1000L
        val maStart = nowSec - 7_200L
        val gStart = nowSec - 14_400L
        db.playlistSourceDao().upsert(source)
        db.channelDao().insertBatch(listOf(channel))
        db.epgProgramDao().insertBatch(
            listOf(
                EpgProgramEntity(
                    sourceId = source.id,
                    tvgIdLower = "cu.h05",
                    startEpochSec = maStart,
                    endEpochSec = maStart + 3_600L,
                    title = "Mature Late Show",
                    contentRating = "TV-MA",
                ),
                EpgProgramEntity(
                    sourceId = source.id,
                    tvgIdLower = "cu.h05",
                    startEpochSec = gStart,
                    endEpochSec = gStart + 3_600L,
                    title = "Family Quiz",
                    contentRating = "TV-G",
                ),
            ),
        )
        store.catalogProjection.reloadCatalogFromDb(force = true)
        assertTrue(awaitCondition { store.singlePlayback.lookupEnabledChannelById(channel.channelId) != null })
        store.onForegroundStart()
        store.uiStateHolder.update { it.copy(onboardingCompleted = true, showOnboardingOverlay = false) }
        store.selectSection(NavSection.TV_GUIDE)

        // Blocked TV-MA catch-up deep link must redirect to Settings even while parental session is temporarily unlocked.
        store.handleDeepLinkCatchup(channel.channelId, maStart)
        assertTrue(awaitCondition { store.uiState.value.activeSection == NavSection.SETTINGS })
        assertFalse(store.uiState.value.singlePlayer.isSinglePlayerOpen)
        assertTrue(engine.openCalls.isEmpty())

        // Allowed TV-G catch-up deep link must open playback cleanly.
        store.selectSection(NavSection.TV_GUIDE)
        store.handleDeepLinkCatchup(channel.channelId, gStart)
        assertTrue(awaitCondition { store.uiState.value.singlePlayer.isSinglePlayerOpen && engine.openCalls.isNotEmpty() })
        assertEquals(channel.channelId, store.uiState.value.singlePlayer.activeChannelId)
    }

    @Test
    fun vmH06_rebindingPlexHomeUserOnKidsOrPinProfileRequiresAuthorizingPin() = runIsolatedStoreTest { store, db, _, _, _, _ ->
        store.profileController.initialize()
        assertNotNull(store.updateProfile(UserProfileEntity.DEFAULT_ID, pin = "1111"))
        val kid = store.createProfile(name = "Kid H06", isKidsProfile = true, plexHomeUserUuid = "plex-kid-1")
        val pinAdult = store.createProfile(name = "Guest H06", isKidsProfile = false, pin = "2222", plexHomeUserUuid = "plex-guest-1")

        assertTrue(ProfileController.changesPlexHomeUser(kid, plexHomeUserUuid = "plex-admin", clearPlexHomeUserUuid = false))
        assertTrue(
            ProfileController.widensKidsScope(
                existing = kid,
                allowedGroupsJson = null,
                countryFilterJson = null,
                clearAllowedGroups = false,
                clearCountryFilter = false,
                plexHomeUserUuid = "plex-admin",
                clearPlexHomeUserUuid = false,
            ),
        )
        assertEquals(
            ProfileController.ProfileManageAuth.ADMIN_ONLY,
            ProfileController.manageAuthRequirement(
                existing = kid,
                changesPin = false,
                turnsOffKids = false,
                widensKidsScope = false,
                changesPlexHomeUser = true,
                deleting = false,
                adminPinSet = true,
                parentalEnabled = false,
                parentPinVerified = false,
            ),
        )
        assertEquals(
            ProfileController.ProfileManageAuth.TARGET_OR_ADMIN,
            ProfileController.manageAuthRequirement(
                existing = pinAdult,
                changesPin = false,
                turnsOffKids = false,
                widensKidsScope = false,
                changesPlexHomeUser = true,
                deleting = false,
                adminPinSet = true,
                parentalEnabled = false,
                parentPinVerified = false,
            ),
        )

        // Kids profile: rebinding or clearing plexHomeUserUuid without admin PIN must fail.
        assertFailsWith<IllegalStateException> {
            store.updateProfile(kid.id, plexHomeUserUuid = "plex-admin", authPin = null)
        }
        assertFailsWith<IllegalStateException> {
            store.updateProfile(kid.id, clearPlexHomeUserUuid = true, authPin = "9999")
        }
        assertEquals("plex-kid-1", db.userProfileDao().getById(kid.id)?.plexHomeUserUuid)

        // Kids profile: valid admin PIN succeeds.
        val updatedKid = store.updateProfile(kid.id, plexHomeUserUuid = "plex-kid-2", authPin = "1111")
        assertEquals("plex-kid-2", updatedKid?.plexHomeUserUuid)

        // PIN-protected adult profile: rebinding without PIN or with wrong PIN fails; target PIN succeeds.
        assertFailsWith<IllegalStateException> {
            store.updateProfile(pinAdult.id, plexHomeUserUuid = "plex-admin", authPin = null)
        }
        assertFailsWith<IllegalStateException> {
            store.updateProfile(pinAdult.id, clearPlexHomeUserUuid = true, authPin = "9999")
        }
        assertEquals("plex-guest-1", db.userProfileDao().getById(pinAdult.id)?.plexHomeUserUuid)

        val updatedAdult = store.updateProfile(pinAdult.id, plexHomeUserUuid = "plex-guest-2", authPin = "2222")
        assertEquals("plex-guest-2", updatedAdult?.plexHomeUserUuid)
    }

    @Test
    fun vmH07_plexHomeSwitchRetiresActivePlaybackWithPreviousUserToken(): Unit = runBlocking {
        val tempDir = Files.createTempDirectory("dialbird-vmh07-").toFile()
        val db = DialbirdDatabase.buildJvmDatabase(File(tempDir, "test.db"))
        val (mainExec, mainDisp) = newDaemonSingleThreadDispatcher("vmh07-main")
        val scope = CoroutineScope(SupervisorJob() + mainDisp)
        val recorded = CopyOnWriteArrayList<RecordedHttpCall>()
        val okClient = buildMockPlexClient(recorded, machineId = "srv-h07", switchUserUuid = "u-child", switchUserToken = "tok-child")
        var controller: PlexController? = null
        try {
            Dispatchers.setMain(mainDisp)
            val secrets = InMemorySecretStore().apply {
                setPlexConfig(
                    PlexConfig(
                        enabled = true,
                        accountToken = "acct-tok",
                        serverName = "HomePlex",
                        serverMachineId = "srv-h07",
                        lanBaseUrls = listOf("http://192.168.0.50:32400"),
                        serverAccessToken = "srv-owner-tok",
                        ownerUserUuid = "u-owner",
                        activeHomeUserUuid = "u-owner",
                        homeUserTokens = mapOf("u-owner" to "tok-owner"),
                        verifiedSingleUnprotectedOwnerUuid = "u-owner",
                        clientIdentifier = "dialbird-h07",
                    ),
                )
            }
            val movie = PlexMediaItem(
                ratingKey = "101",
                key = "/library/metadata/101",
                type = "movie",
                title = "Active Film",
                durationMs = 600_000L,
            )
            val activeOwnerTarget = ActivePlaybackTarget.PlexItemTarget(
                item = movie,
                plan = PlexPlaybackPlan(
                    ratingKey = "101",
                    sessionIdentifier = "sess-h07",
                    playbackMode = PlexPlaybackMode.FORCE_DIRECT_PLAY,
                    routeTier = PlexRouteTier.LAN_HTTP,
                    primaryUrl = "http://192.168.0.50:32400/library/parts/1/file.mkv",
                    apiBaseUrl = "http://192.168.0.50:32400",
                    token = "tok-owner",
                    isDirectPlay = true,
                    owner = PlexSessionOwner(UserProfileEntity.DEFAULT_ID, "u-owner", "srv-h07"),
                ),
            )
            val playback = RecordingPlaybackHost(
                activeTarget = null,
                slotPositionMs = 42_000L,
            )
            val ui = FakeUi(
                MainUiState(
                    enabledModules = EnabledAppModules(iptvLive = false, plex = true),
                    modulesConfigured = true,
                    activeProfile = UserProfileEntity(id = UserProfileEntity.DEFAULT_ID, name = "Default"),
                ),
            )
            val ctrl = PlexController(
                parent = scope,
                ui = ui,
                host = MinimalPlexHost(),
                playback = playback,
                platform = object : PlexPlatform {
                    override fun platformName(): String = "JVM"
                    override fun deviceModel(): String = "JVM"
                },
                secretStore = secrets,
                dbProvider = { db },
                configMutex = Mutex(),
                toasts = ToastController(scope, mainImmediate = mainDisp),
                strings = KeyTokenStrings,
                clientFactory = { PlexClient(IptvHttpClient(okClient)) },
                ioDispatcher = Dispatchers.IO,
                mainImmediate = mainDisp,
            ).also { controller = it }

            withContext(mainDisp) {
                ctrl.initializeFromStore()
            }
            assertTrue(
                awaitCondition { ui.value.plex.homeUsersHydrated && ui.value.plex.homeSessionLocked },
                "Multi-user Home roster hydration should complete before interactive user switching",
            )
            withContext(mainDisp) {
                assertTrue(ctrl.switchHomeUser("u-owner"))
                assertNotNull(ctrl.raceEndpoints(forceRefresh = true))
                playback.activeTarget = activeOwnerTarget
                assertTrue(ctrl.switchHomeUser("u-child"))
            }

            assertTrue(
                awaitCondition {
                    recorded.any { "/:/timeline" in it.url && it.stateParam == "stopped" }
                },
                "Switching Plex Home users must report a stopped timeline for the retired playback session",
            )
            assertEquals(1, playback.closeCalls.get(), "Switching Plex Home users must close active single-player playback")
            assertNull(playback.activeTarget)
            val stopCall = recorded.first { "/:/timeline" in it.url && it.stateParam == "stopped" }
            assertEquals("tok-owner", stopCall.token, "Retired playback stop report must authenticate as previous user, never next user")
            assertEquals("42000", stopCall.timeParam)
            assertEquals("u-child", secrets.getPlexConfig().activeHomeUserUuid)
        } finally {
            closeDatabaseAfterWork(scope, db, onBeforeJoin = {
                withContext(mainDisp) { controller?.onCleared() }
            })
            StreamUrlResolver.resetConfiguredSecretsForTest()
            okClient.shutdownForTest()
            Dispatchers.resetMain()
            mainDisp.close()
            mainExec.shutdownNow()
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun vmH08_setItemWatchedUsesStrictHomeUserTokenWithoutOwnerFallback(): Unit = runBlocking {
        val tempDir = Files.createTempDirectory("dialbird-vmh08-").toFile()
        val db = DialbirdDatabase.buildJvmDatabase(File(tempDir, "test.db"))
        val (mainExec, mainDisp) = newDaemonSingleThreadDispatcher("vmh08-main")
        val scope = CoroutineScope(SupervisorJob() + mainDisp)
        val recorded = CopyOnWriteArrayList<RecordedHttpCall>()
        val okClient = buildMockPlexClient(recorded, machineId = "srv-h08")
        var controller: PlexController? = null
        try {
            Dispatchers.setMain(mainDisp)
            val missingChildTokenCfg = PlexConfig(
                enabled = true,
                accountToken = "acct-tok",
                serverName = "HomePlex",
                serverMachineId = "srv-h08",
                lanBaseUrls = listOf("http://192.168.0.50:32400"),
                serverAccessToken = "srv-owner-fallback",
                ownerUserUuid = "u-owner",
                activeHomeUserUuid = "u-child",
                homeUserTokens = mapOf("u-owner" to "tok-owner"),
                clientIdentifier = "dialbird-h08",
            )
            assertTrue(missingChildTokenCfg.hasTrackedHomeUsers)
            assertEquals("", missingChildTokenCfg.effectiveTokenForUser("u-child", strict = true))
            val secrets = InMemorySecretStore().apply { setPlexConfig(missingChildTokenCfg) }
            val ui = FakeUi(
                MainUiState(
                    enabledModules = EnabledAppModules(iptvLive = false, plex = true),
                    modulesConfigured = true,
                    activeProfile = UserProfileEntity(
                        id = UserProfileEntity.DEFAULT_ID,
                        name = "Default",
                        plexHomeUserUuid = "u-child",
                    ),
                ),
            )
            val ctrl = PlexController(
                parent = scope,
                ui = ui,
                host = MinimalPlexHost(),
                playback = RecordingPlaybackHost(),
                platform = object : PlexPlatform {
                    override fun platformName(): String = "JVM"
                    override fun deviceModel(): String = "JVM"
                },
                secretStore = secrets,
                dbProvider = { db },
                configMutex = Mutex(),
                toasts = ToastController(scope, mainImmediate = mainDisp),
                strings = KeyTokenStrings,
                clientFactory = { PlexClient(IptvHttpClient(okClient)) },
                ioDispatcher = Dispatchers.IO,
                mainImmediate = mainDisp,
            ).also { controller = it }

            val item = PlexMediaItem(ratingKey = "555", key = "/library/metadata/555", type = "movie", title = "Movie")
            withContext(mainDisp) {
                ctrl.initializeFromStore()
                assertTrue(ui.value.plex.homeSessionLocked, "Missing active Home user token must lock the Plex Home session")
                // Missing active user token: must refuse without falling back to owner/serverAccessToken.
                assertFalse(ctrl.setItemWatched(item, watched = true))
            }
            assertTrue(
                recorded.none { "/:/scrobble" in it.url },
                "setItemWatched must not send /:/scrobble using owner fallback token when active Home user token is absent",
            )

            // Once the active Home user's own token is present, route racing and scrobble succeed with that exact user token.
            secrets.setPlexConfig(
                missingChildTokenCfg.copy(
                    homeUserTokens = mapOf("u-owner" to "tok-owner", "u-child" to "tok-child"),
                ),
            )
            withContext(mainDisp) {
                ui.update { it.copy(plex = it.plex.copy(homeSessionLocked = false, activeHomeUserUuid = "u-child")) }
                assertNotNull(ctrl.raceEndpoints(forceRefresh = true))
                assertTrue(ctrl.setItemWatched(item, watched = true))
            }
            val scrobble = recorded.single { "/:/scrobble" in it.url }
            assertEquals("tok-child", scrobble.token)

            // Even with a live cached endpoint and unlocked UI, dropping the active user's token must refuse without owner fallback.
            secrets.setPlexConfig(missingChildTokenCfg)
            withContext(mainDisp) {
                assertFalse(ctrl.setItemWatched(item, watched = false))
            }
            assertTrue(
                recorded.none { "/:/unscrobble" in it.url },
                "setItemWatched(false) must not fall back to owner/serverAccessToken when active Home user token disappears",
            )
        } finally {
            closeDatabaseAfterWork(scope, db, onBeforeJoin = {
                withContext(mainDisp) { controller?.onCleared() }
            })
            StreamUrlResolver.resetConfiguredSecretsForTest()
            okClient.shutdownForTest()
            Dispatchers.resetMain()
            mainDisp.close()
            mainExec.shutdownNow()
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun vmH09_backgroundPipAndTrayPopoutRelockParentalWhilePreservingAllowedPlayback() = runIsolatedStoreTest { store, db, engine, _, _, _ ->
        engine.autoEmitReadyOnOpen = true
        store.configureDeviceFormFactor(isTv = false, pipSupported = true)

        val source = PlaylistSourceEntity(
            id = "src-h09",
            name = "Live Source",
            sourceType = SourceType.M3U_PLAYLIST.name,
            classificationMode = ClassificationMode.CURATED_PASSTHROUGH.name,
            enabled = true,
        )
        val allowedChannel = ChannelEntity(
            channelId = "ch-family-h09",
            sourceId = source.id,
            streamRef = "https://example.com/family.ts",
            title = "Family Live",
            rawGroup = "Kids",
            bucket = "Kids",
            visibility = "visible",
            isAdult = false,
        )
        val blockedChannel = ChannelEntity(
            channelId = "ch-adult-h09",
            sourceId = source.id,
            streamRef = "https://example.com/adult.ts",
            title = "Adult Live",
            rawGroup = "Adult",
            bucket = "Adult",
            visibility = "visible",
            isAdult = true,
        )
        db.playlistSourceDao().upsert(source)
        db.channelDao().insertBatch(listOf(allowedChannel, blockedChannel))
        store.catalogProjection.reloadCatalogFromDb(force = true)
        assertTrue(awaitCondition { store.singlePlayback.lookupEnabledChannelById(allowedChannel.channelId) != null })

        assertNull(store.submitParentPin("1234", create = true))
        store.changeParentRules(store.uiState.value.parent.copy(blockAdult = true, maxRating = null))
        assertTrue(awaitCondition { store.uiState.value.parent.enabled && store.uiState.value.parent.unlocked })

        // 1. onBackgroundStop(keepPictureInPicture = true) with allowed playback: relocks parental, keeps PiP alive.
        store.openChannelInSinglePlayer(allowedChannel)
        assertTrue(store.uiState.value.singlePlayer.isSinglePlayerOpen)
        assertTrue(store.canEnterPictureInPicture())
        store.onBackgroundStop(keepPictureInPicture = true)
        assertFalse(store.uiState.value.parent.unlocked, "PiP background transition must relock parental controls")
        assertTrue(store.uiState.value.singlePlayer.isSinglePlayerOpen, "Allowed playback must stay open during PiP background stop")

        // 2. onBackgroundStop(keepPictureInPicture = true) with blocked playback: relocks parental AND stops blocked playback.
        store.onForegroundStart()
        assertNull(store.submitParentPin("1234", create = false))
        assertTrue(store.uiState.value.parent.unlocked)
        assertTrue(awaitCondition { store.singlePlayback.lookupEnabledChannelById(blockedChannel.channelId) != null })
        store.openChannelInSinglePlayer(blockedChannel)
        assertTrue(store.uiState.value.singlePlayer.isSinglePlayerOpen)
        store.onBackgroundStop(keepPictureInPicture = true)
        assertFalse(store.uiState.value.parent.unlocked)
        assertFalse(store.uiState.value.singlePlayer.isSinglePlayerOpen, "Disallowed playback must stop even when PiP is requested")

        // 3. onHostWindowHiddenToTray(playbackVisibleElsewhere = true) with allowed playback: relocks parental, keeps pop-out running.
        store.onForegroundStart()
        assertNull(store.submitParentPin("1234", create = false))
        assertTrue(store.uiState.value.parent.unlocked)
        assertTrue(awaitCondition { store.singlePlayback.lookupEnabledChannelById(allowedChannel.channelId) != null })
        store.openChannelInSinglePlayer(allowedChannel)
        assertTrue(store.uiState.value.singlePlayer.isSinglePlayerOpen)
        store.onHostWindowHiddenToTray(playbackVisibleElsewhere = true)
        assertFalse(store.uiState.value.parent.unlocked, "Tray hide with pop-out must relock parental controls")
        assertTrue(store.uiState.value.singlePlayer.isSinglePlayerOpen, "Allowed pop-out playback must stay running when main window hides to tray")

        // 4. onHostWindowHiddenToTray(playbackVisibleElsewhere = false) while unlocked: relocks parental AND stops unlocked playback.
        store.onHostWindowShownFromTray()
        assertNull(store.submitParentPin("1234", create = false))
        assertTrue(store.uiState.value.parent.unlocked)
        assertTrue(store.uiState.value.singlePlayer.isSinglePlayerOpen)
        store.onHostWindowHiddenToTray(playbackVisibleElsewhere = false)
        assertFalse(store.uiState.value.parent.unlocked)
        assertFalse(
            store.uiState.value.singlePlayer.isSinglePlayerOpen,
            "Non-popout tray hide from an unlocked session must stop playback instead of leaving it open",
        )
    }

    @Test
    fun vmH10_multiPartPlexBackgroundStopDoesNotDoubleApplyPartSpanOffset() {
        val recorded = CopyOnWriteArrayList<RecordedHttpCall>()
        val okClient = buildMockPlexClient(recorded, machineId = "srv-h10", singleUser = true)
        try {
            runIsolatedStoreTest(
                httpClient = IptvHttpClient(okClient),
            ) { store, _, engine, _, secrets, _ ->
                secrets.setPlexConfig(
                    PlexConfig(
                        enabled = true,
                        accountToken = "acct-tok",
                        serverName = "HomePlex",
                        serverMachineId = "srv-h10",
                        lanBaseUrls = listOf("http://192.168.0.50:32400"),
                        serverAccessToken = "tok-h10",
                        ownerUserUuid = "u-owner",
                        activeHomeUserUuid = "u-owner",
                        homeUserTokens = mapOf("u-owner" to "tok-h10"),
                        verifiedSingleUnprotectedOwnerUuid = "u-owner",
                        clientIdentifier = "dialbird-h10",
                    ),
                )
                store.uiStateHolder.update {
                    it.copy(
                        enabledModules = it.enabledModules.copy(plex = true),
                        modulesConfigured = true,
                    )
                }
                store.plexController.initializeFromStore()
                assertNotNull(store.plexController.raceEndpoints(forceRefresh = true))

                val part1 = PlexMediaPart(id = 101L, key = "/library/parts/101/p1.mkv", durationMs = 1_000_000L)
                val part2 = PlexMediaPart(id = 202L, key = "/library/parts/202/p2.mkv", durationMs = 1_500_000L)
                val item = PlexMediaItem(
                    ratingKey = "910",
                    key = "/library/metadata/910",
                    type = "movie",
                    title = "Two Part Epic",
                    durationMs = 2_500_000L,
                    media = listOf(PlexMediaVersion(id = 10L, parts = listOf(part1, part2))),
                )
                val span = PlexPartSpan(mediaId = 10L, partId = 202L, startMs = 1_000_000L, durationMs = 1_500_000L, totalMs = 2_500_000L)
                val plan = PlexPlaybackPlan(
                    ratingKey = "910",
                    sessionIdentifier = "sess-h10",
                    playbackMode = PlexPlaybackMode.FORCE_DIRECT_PLAY,
                    routeTier = PlexRouteTier.LAN_HTTP,
                    primaryUrl = "http://192.168.0.50:32400/library/parts/202/p2.mkv",
                    apiBaseUrl = "http://192.168.0.50:32400",
                    token = "tok-h10",
                    isDirectPlay = true,
                    partSpan = span,
                    activePartId = 202L,
                    owner = PlexSessionOwner(UserProfileEntity.DEFAULT_ID, "u-owner", "srv-h10"),
                )
                store.activeTarget = ActivePlaybackTarget.PlexItemTarget(item = item, plan = plan)
                store.singlePlayback.activePlexSessionId = plan.sessionIdentifier
                // Simulate HostLifecycleCoordinator storing whole-title resume time (part2 local 200_000ms => title 1_200_000ms)
                // after slot 0 has stopped and reports 0ms.
                engine.slotPositions[0] = 0L
                store.plexController.plexBackgroundResumePosMs = 1_200_000L

                store.singlePlayback.stopActivePlexSessionIfNeeded(target = store.activeTarget, posMs = null)
                assertTrue(
                    awaitCondition { recorded.any { "/:/timeline" in it.url && it.stateParam == "stopped" } },
                    "stopActivePlexSessionIfNeeded must report a stopped Plex timeline",
                )
                val stopCall = recorded.last { "/:/timeline" in it.url && it.stateParam == "stopped" }
                assertEquals(
                    "1200000",
                    stopCall.timeParam,
                    "Whole-title plexBackgroundResumePosMs must not have partSpan.startMs applied a second time",
                )
            }
        } finally {
            StreamUrlResolver.resetConfiguredSecretsForTest()
            okClient.shutdownForTest()
        }
    }

    @Test
    fun vmH11_catchupContinueWatchingResumeParsesChannelIdContainingColons() = runIsolatedStoreTest { store, db, engine, _, secrets, platform ->
        engine.autoEmitReadyOnOpen = true
        val source = PlaylistSourceEntity(
            id = "src-h11",
            name = "Xtream Source",
            sourceType = SourceType.XTREAM.name,
            classificationMode = ClassificationMode.CURATED_PASSTHROUGH.name,
            enabled = true,
        )
        val colonChannelId = "xtream:provider:101"
        val channel = ChannelEntity(
            channelId = colonChannelId,
            sourceId = source.id,
            streamRef = "xtream:live:101",
            tvgId = "colon.101",
            tvgIdLower = "colon.101",
            title = "Colon Archive Channel",
            bucket = "General",
            visibility = "visible",
            hasCatchup = true,
            catchupType = "xc",
            catchupDays = 7,
        )
        secrets.setSecrets(
            source.id,
            SourceSecrets(xtreamBaseUrl = "https://archive.example.com", xtreamUsername = "u", xtreamPassword = "p"),
        )
        val nowSec = platform.nowMs / 1000L
        val progStartSec = nowSec - 7_200L
        db.playlistSourceDao().upsert(source)
        db.channelDao().insertBatch(listOf(channel))
        db.epgProgramDao().insertBatch(
            listOf(
                EpgProgramEntity(
                    sourceId = source.id,
                    tvgIdLower = "colon.101",
                    startEpochSec = progStartSec,
                    endEpochSec = progStartSec + 3_600L,
                    title = "Evening Documentary",
                    contentRating = "TV-PG",
                ),
            ),
        )
        store.catalogProjection.reloadCatalogFromDb(force = true)
        assertTrue(awaitCondition { store.singlePlayback.lookupEnabledChannelById(colonChannelId) != null })

        // channelId = null exercises the fallback parser over itemId ("<channelId>:<startEpochSec>").
        val progress = PlaybackProgressEntity(
            itemKey = PlaybackProgressEntity.buildKey("catchup", "$colonChannelId:$progStartSec"),
            itemType = "catchup",
            itemId = "$colonChannelId:$progStartSec",
            title = "Evening Documentary",
            channelId = null,
            positionMs = 120_000L,
            durationMs = 3_600_000L,
            updatedAtEpochMs = platform.nowMs - 60_000L,
        )
        store.openContinueWatchingItem(progress)
        assertTrue(
            awaitCondition { store.uiState.value.singlePlayer.isSinglePlayerOpen && engine.openCalls.isNotEmpty() },
            "Continue-watching catch-up resume must resolve channelIds containing ':' via substringBeforeLast/AfterLast",
        )
        assertEquals(colonChannelId, store.uiState.value.singlePlayer.activeChannelId)
    }

    @Test
    fun vmH12_runSafeVacuumDispatchesToIoDispatcher(): Unit = runBlocking {
        val tempDir = Files.createTempDirectory("dialbird-vmh12-").toFile()
        val db = DialbirdDatabase.buildJvmDatabase(File(tempDir, "test.db"))
        val (mainExec, mainDisp) = newDaemonSingleThreadDispatcher("vmh12-main")
        val (ioExec, ioDisp) = newDaemonSingleThreadDispatcher("vmh12-vacuum-io")
        val scope = CoroutineScope(SupervisorJob() + mainDisp)
        val offlineOk = OkHttpClient.Builder()
            .addInterceptor { throw java.io.IOException("Offline unit test client") }
            .build()
        val observedThread = AtomicReference<String?>(null)
        var store: DialbirdStore? = null
        try {
            Dispatchers.setMain(mainDisp)
            val prefs = InMemoryPreferencesStore()
            val platform = object : ControllableStorePlatformHost() {
                override fun usableDiskBytes(): Long {
                    observedThread.set(Thread.currentThread().name)
                    return 50L * 1024L * 1024L * 1024L
                }
            }
            val created = DialbirdStore(
                parentScope = scope,
                prefs = prefs,
                parental = ParentalControls(
                    prefs = prefs,
                    elapsed = platform::elapsedRealtimeMs,
                    wall = platform::currentTimeMs,
                    bootCount = platform::bootCount,
                ),
                secretStore = InMemorySecretStore(),
                dbProvider = { db },
                playbackEngine = StoreTestPlaybackEngine(),
                storePlatform = platform,
                dvrPlatform = JvmDvrPlatform(prefs),
                httpClient = IptvHttpClient(offlineOk),
                ioDispatcher = ioDisp,
                defaultDispatcher = Dispatchers.Default,
                mainImmediate = mainDisp,
                autoStartStartupLoads = false,
            ).also { store = it }

            val eligibility = withContext(mainDisp) {
                created.onForegroundStart()
                created.runSafeVacuum(force = true)
            }
            assertNotNull(eligibility, "runSafeVacuum should complete and return eligibility on sufficient disk space")
            assertTrue(
                observedThread.get()?.startsWith("vmh12-vacuum-io") == true,
                "runSafeVacuum must execute on ioDispatcher, not mainImmediate (was: ${observedThread.get()})",
            )
        } finally {
            closeDatabaseAfterWork(scope, db, store = store, onBeforeJoin = {
                withContext(mainDisp) { store?.onCleared() }
            })
            offlineOk.shutdownForTest()
            Dispatchers.resetMain()
            ioDisp.close()
            ioExec.shutdownNow()
            mainDisp.close()
            mainExec.shutdownNow()
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun vmH16_plexEndDecisionFinishesWhenStreamExceedsMetadataDurationByOverFiveSeconds() {
        // Single-part natural EOF where observed playhead exceeds metadata duration by 8s (>5s, >3s tolerance).
        assertEquals(
            PlexEndDecision.FINISH,
            PlexEndDecision.classify(
                position = 1_008_000L,
                duration = 1_000_000L,
                span = null,
                transportInterrupted = false,
                retryAvailable = true,
            ),
        )
        // Multi-part non-final part overshoot advances to NEXT_PART.
        val firstPart = PlexPartSpan(mediaId = 1L, partId = 101L, startMs = 0L, durationMs = 1_000_000L, totalMs = 2_000_000L)
        assertEquals(
            PlexEndDecision.NEXT_PART,
            PlexEndDecision.classify(
                position = 1_008_000L,
                duration = 2_000_000L,
                span = firstPart,
                transportInterrupted = false,
                retryAvailable = true,
            ),
        )
        // Multi-part final part overshoot finishes cleanly.
        val lastPart = PlexPartSpan(mediaId = 1L, partId = 102L, startMs = 1_000_000L, durationMs = 1_000_000L, totalMs = 2_000_000L)
        assertEquals(
            PlexEndDecision.FINISH,
            PlexEndDecision.classify(
                position = 1_008_000L,
                duration = 2_000_000L,
                span = lastPart,
                transportInterrupted = false,
                retryAvailable = true,
            ),
        )
        // Genuine mid-stream truncation still retries or reports INTERRUPTED.
        assertEquals(
            PlexEndDecision.RETRY,
            PlexEndDecision.classify(
                position = 500_000L,
                duration = 1_000_000L,
                span = null,
                transportInterrupted = true,
                retryAvailable = true,
            ),
        )
        assertEquals(
            PlexEndDecision.INTERRUPTED,
            PlexEndDecision.classify(
                position = 500_000L,
                duration = 1_000_000L,
                span = null,
                transportInterrupted = false,
                retryAvailable = true,
            ),
        )
    }

    @Test
    fun vmH17_appleStyleSystemDeliveredReminderEnforcesExternalLauncherAndProgrammeRating() = runIsolatedStoreTest { _, db, _, _, _, platform ->
        val (mainExec, mainDisp) = newDaemonSingleThreadDispatcher("vmh17-main")
        val scope = CoroutineScope(SupervisorJob() + mainDisp)
        var controller: ReminderController? = null
        try {
            val source = PlaylistSourceEntity(
                id = "src-h17",
                name = "Guide Source",
                sourceType = SourceType.M3U_PLAYLIST.name,
                classificationMode = ClassificationMode.CURATED_PASSTHROUGH.name,
                enabled = true,
            )
            val channel = ChannelEntity(
                channelId = "ch-h17",
                sourceId = source.id,
                streamRef = "https://example.com/live.ts",
                tvgId = "tvg.h17",
                tvgIdLower = "tvg.h17",
                title = "General Network",
                visibility = "visible",
            )
            val nowSec = platform.nowMs / 1000L
            val gStart = nowSec + 3_600L
            val maStart = nowSec + 7_200L
            db.playlistSourceDao().upsert(source)
            db.channelDao().insertBatch(listOf(channel))
            db.epgProgramDao().insertBatch(
                listOf(
                    EpgProgramEntity(
                        sourceId = source.id,
                        tvgIdLower = "tvg.h17",
                        startEpochSec = gStart,
                        endEpochSec = gStart + 1_800L,
                        title = "Family Documentary",
                        contentRating = "TV-G",
                    ),
                    EpgProgramEntity(
                        sourceId = source.id,
                        tvgIdLower = "tvg.h17",
                        startEpochSec = maStart,
                        endEpochSec = maStart + 1_800L,
                        title = "Mature Crime",
                        contentRating = "TV-MA",
                    ),
                ),
            )
            val gReminder = ReminderEntity(
                reminderId = "epg_${channel.channelId}_$gStart",
                title = "Family Documentary",
                channelId = channel.channelId,
                triggerEpochSec = gStart,
            )
            val maReminder = ReminderEntity(
                reminderId = "epg_${channel.channelId}_$maStart",
                title = "Mature Crime",
                channelId = channel.channelId,
                triggerEpochSec = maStart,
            )
            db.reminderDao().upsert(gReminder)
            db.reminderDao().upsert(maReminder)

            // Parental controls are temporarily unlocked, yet system-delivered Apple notifications
            // must enforce ParentalGate.forExternalLauncher (locked) + ReminderProgrammePolicy.
            val unlockedRules = ParentRules(enabled = true, unlocked = true, maxRating = "TV-PG")
            val scheduledIds = CopyOnWriteArrayList<String>()
            val cancelledIds = CopyOnWriteArrayList<String>()
            val ui = FakeUi(
                MainUiState(
                    parent = unlockedRules,
                    reminders = listOf(gReminder, maReminder),
                ),
            )
            val alarms = object : ReminderAlarms {
                override val deliversWithoutAppCode: Boolean = true
                override var activeBannerReminderId: String? = null
                override fun schedule(reminder: ReminderEntity): Boolean {
                    scheduledIds += reminder.reminderId
                    return true
                }
                override fun cancel(reminderId: String) {
                    cancelledIds += reminderId
                }
                override fun postNotificationNow(reminder: ReminderEntity): Boolean = true
                override fun parentRules(): ParentRules = unlockedRules
                override fun registerForegroundEntityHandler(handler: ((ReminderEntity) -> Boolean)?) = Unit
                override fun registerForegroundHandler(handler: ((String) -> Boolean)?) = Unit
            }
            val storePort = object : ReminderStore {
                override suspend fun pruneExpired(cutoffSec: Long) = Unit
                override suspend fun getById(reminderId: String): ReminderEntity? = db.reminderDao().getById(reminderId)
                override suspend fun upsert(reminder: ReminderEntity) = db.reminderDao().upsert(reminder)
                override suspend fun markFired(reminderId: String) = db.reminderDao().markFired(reminderId)
                override suspend fun deleteById(reminderId: String) = db.reminderDao().deleteById(reminderId)
                override suspend fun channelById(channelId: String): ChannelEntity? = db.channelDao().getById(channelId)
                override suspend fun customGroupFor(channelId: String): String? = db.channelPrefDao().getById(channelId)?.customGroup
            }
            val host = object : ReminderHost {
                override fun isHostForeground(): Boolean = true
                override fun isSavedRecordingOpen(): Boolean = false
                override fun enabledChannel(channelId: String): ChannelEntity? = if (channelId == channel.channelId) channel else null
                override fun hasEnabledChannel(channelId: String): Boolean = channelId == channel.channelId
                override fun allowsChannelId(channelId: String): Boolean = channelId == channel.channelId
                override fun allowsStoredChannel(channel: ChannelEntity, customGroup: String?): Boolean = true
                override suspend fun allowsProgramme(reminder: ReminderEntity, rules: ParentRules): Boolean =
                    ReminderProgrammePolicy.allows(db, reminder, channel, pref = null, ownerRules = rules, activeRules = rules)
                override fun tune(channel: ChannelEntity, gameId: String?) = Unit
            }
            val ctrl = ReminderController(
                parent = scope,
                ui = ui,
                host = host,
                store = storePort,
                alarms = alarms,
                toasts = ToastController(scope, mainImmediate = mainDisp),
                strings = KeyTokenStrings,
                ioDispatcher = Dispatchers.IO,
                mainImmediate = mainDisp,
                nowMs = { platform.nowMs },
            ).also { controller = it }

            assertNull(
                ctrl.registerPersistedReminder(maReminder),
                "TV-MA reminder must be refused for system-delivered scheduling even during temporary parental unlock",
            )
            assertFalse(maReminder.reminderId in scheduledIds)
            assertTrue(maReminder.reminderId in cancelledIds)

            assertEquals(
                true,
                ctrl.registerPersistedReminder(gReminder),
                "TV-G reminder must still be scheduled under external launcher rules",
            )
            assertTrue(gReminder.reminderId in scheduledIds)
        } finally {
            withContext(NonCancellable) {
                withContext(mainDisp) { controller?.onCleared() }
                scope.coroutineContext[Job]?.cancelAndJoin()
            }
            mainDisp.close()
            mainExec.shutdownNow()
        }
    }

    @Test
    fun vmH18_vodDownloadControllerOnClearedDetachesTimeoutHandlerWithoutClobberingReplacement(): Unit = runBlocking {
        val tempDir = Files.createTempDirectory("dialbird-vmh18-").toFile()
        val dlDir = tempDir.resolve("downloads").apply { mkdirs() }
        val db = DialbirdDatabase.buildJvmDatabase(File(tempDir, "test.db"))
        val (mainExec, mainDisp) = newDaemonSingleThreadDispatcher("vmh18-main")
        val registryScope = CoroutineScope(SupervisorJob() + mainDisp)
        val scope1 = CoroutineScope(SupervisorJob() + mainDisp)
        val scope2 = CoroutineScope(SupervisorJob() + mainDisp)
        val mgrOk = OkHttpClient()
        val ctrlOk = OkHttpClient()
        val streamOpened = CompletableDeferred<Unit>()
        val releaseStream = CompletableDeferred<Unit>()
        var ctrl1: VodDownloadController? = null
        var ctrl2: VodDownloadController? = null
        try {
            val registry = VodTransferRegistry(registryScope)
            val platform = object : VodDownloadPlatformHost {
                override val transferRegistry: VodTransferRegistry = registry
                override fun downloadsDirPath(): String = dlDir.absolutePath
                override fun isWifiConnected(): Boolean = true
                override fun maxOfflineStorageBytes(): Long = 500L * 1024L * 1024L
            }
            val manager = VodDownloadManager(
                dao = db.vodDownloadDao(),
                downloadsDir = dlDir.absolutePath.toPath(),
                httpClient = IptvHttpClient(mgrOk),
                streamOpener = { url, _, _, _ ->
                    streamOpened.complete(Unit)
                    releaseStream.await()
                    HttpBufferedResponse(
                        source = Buffer().writeUtf8("DATA"),
                        code = 200,
                        finalUrl = url,
                        contentLength = 4L,
                    )
                },
            )
            val ui = FakeUi(MainUiState(enabledModules = EnabledAppModules(iptvVod = true)))
            val c1 = VodDownloadController(
                parent = scope1,
                ui = ui,
                dbProvider = { db },
                secretStore = InMemorySecretStore(),
                httpClient = IptvHttpClient(ctrlOk),
                platform = platform,
                toasts = ToastController(scope1, mainImmediate = mainDisp),
                playback = RecordingPlaybackHost(),
                openOfflineFile = {},
                ioDispatcher = Dispatchers.IO,
                mainImmediate = mainDisp,
                managerOverride = manager,
            ).also { ctrl1 = it }

            c1.enqueueVodDownload(
                sourceId = "src-h18",
                itemKind = "iptv_movie",
                itemId = "m18",
                title = "Long Download",
                streamRef = "https://example.com/long.mp4",
                resolvedRequest = ResolvedPlaybackRequest(
                    url = "https://example.com/long.mp4",
                    userAgent = "Dialbird/3.9.1",
                ),
            )
            withTimeout(5_000L) { streamOpened.await() }
            assertTrue(awaitCondition { registry.timeoutHandler != null }, "Active transfer must register timeoutHandler")

            // Clearing ctrl1 must detach its timeoutHandler while leaving the shared registry transfer alive.
            withContext(mainDisp) { c1.onCleared() }
            assertNull(registry.timeoutHandler, "VodDownloadController.onCleared() must detach its timeoutHandler from VodTransferRegistry")

            registry.handleServiceTimeout()
            assertTrue(awaitCondition { registry.activeJobs.size == 0 })
            withTimeout(5_000L) {
                while (db.vodDownloadDao().getAll().singleOrNull()?.status != "PAUSED") kotlinx.coroutines.delay(20L)
            }
            // Model another transfer starting as the replacement owner attaches.
            val next = Job()
            registry.activeJobs.replace("next", next)

            // A replacement controller attaching to the same registry with active jobs installs its own timeoutHandler.
            val c2 = VodDownloadController(
                parent = scope2,
                ui = ui,
                dbProvider = { db },
                secretStore = InMemorySecretStore(),
                httpClient = IptvHttpClient(ctrlOk),
                platform = platform,
                toasts = ToastController(scope2, mainImmediate = mainDisp),
                playback = RecordingPlaybackHost(),
                openOfflineFile = {},
                ioDispatcher = Dispatchers.IO,
                mainImmediate = mainDisp,
                managerOverride = manager,
            ).also { ctrl2 = it }
            val replacementHandler = registry.timeoutHandler
            assertNotNull(replacementHandler, "Replacement VodDownloadController must re-attach timeoutHandler for active transfers")

            // Re-clearing the old controller must NOT clobber the replacement controller's timeoutHandler.
            withContext(mainDisp) { c1.onCleared() }
            assertTrue(
                registry.timeoutHandler === replacementHandler,
                "Cleared old controller must not overwrite or detach a newer controller's timeoutHandler",
            )

            next.cancel()
            registry.activeJobs.remove("next", next)
            // Finishing the transfer and clearing ctrl2 leaves timeoutHandler cleanly detached.
            releaseStream.complete(Unit)
            assertTrue(awaitCondition { registry.activeJobs.size == 0 })
            withContext(mainDisp) { c2.onCleared() }
            assertNull(registry.timeoutHandler)
        } finally {
            releaseStream.complete(Unit)
            withContext(NonCancellable) {
                withContext(mainDisp) {
                    ctrl1?.onCleared()
                    ctrl2?.onCleared()
                }
                scope1.coroutineContext[Job]?.cancelAndJoin()
                scope2.coroutineContext[Job]?.cancelAndJoin()
            }
            closeDatabaseAfterWork(registryScope, db)
            mgrOk.shutdownForTest()
            ctrlOk.shutdownForTest()
            mainDisp.close()
            mainExec.shutdownNow()
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun reg02_creatingAndEditingNonKidsAdultAndDefaultProfilesPreservesGroupAndCountryFilters() = runIsolatedStoreTest { store, db, _, _, _, _ ->
        store.profileController.initialize()
        val adultGroups = """["Sports","News"]"""
        val adultCountries = """{"mode":"INCLUDE_ONLY","includeUntagged":false,"allowedCountries":["US","UK"]}"""

        // 1. Creating a non-Kids adult profile with allowedGroupsJson & countryFilterJson must persist both.
        val createdAdult = store.createProfile(
            name = "Adult Filtered",
            avatarColor = "#38BDF8",
            isKidsProfile = false,
            allowedGroupsJson = adultGroups,
            countryFilterJson = adultCountries,
        )
        assertFalse(createdAdult.isKidsProfile)
        assertEquals(adultGroups, createdAdult.allowedGroupsJson)
        assertEquals(adultCountries, createdAdult.countryFilterJson)
        val persistedAdult = db.userProfileDao().getById(createdAdult.id)
        assertNotNull(persistedAdult)
        assertEquals(adultGroups, persistedAdult.allowedGroupsJson)
        assertEquals(adultCountries, persistedAdult.countryFilterJson)

        // 2. Editing an adult profile with isKidsProfile = false (as Android/TV/Desktop ProfileEditorDialog
        //    always passes) to rename or recolor must preserve its saved group & country filters.
        val renamedAdult = store.updateProfile(
            profileId = createdAdult.id,
            name = "Adult Renamed",
            avatarColor = "#F97316",
            isKidsProfile = false,
        )
        assertNotNull(renamedAdult)
        assertEquals("Adult Renamed", renamedAdult.name)
        assertEquals(adultGroups, renamedAdult.allowedGroupsJson)
        assertEquals(adultCountries, renamedAdult.countryFilterJson)
        val persistedAfterRename = db.userProfileDao().getById(createdAdult.id)
        assertEquals(adultGroups, persistedAfterRename?.allowedGroupsJson)
        assertEquals(adultCountries, persistedAfterRename?.countryFilterJson)

        // 3. Updating Default admin profile with isKidsProfile = false must also save and preserve both filters.
        val defaultGroups = """["Movies","Local"]"""
        val defaultCountries = """{"mode":"INCLUDE_ONLY","includeUntagged":false,"allowedCountries":["CA"]}"""
        val updatedDefault = store.updateProfile(
            profileId = UserProfileEntity.DEFAULT_ID,
            isKidsProfile = false,
            allowedGroupsJson = defaultGroups,
            countryFilterJson = defaultCountries,
        )
        assertNotNull(updatedDefault)
        assertFalse(updatedDefault.isKidsProfile)
        assertEquals(defaultGroups, updatedDefault.allowedGroupsJson)
        assertEquals(defaultCountries, updatedDefault.countryFilterJson)

        val renamedDefault = store.updateProfile(
            profileId = UserProfileEntity.DEFAULT_ID,
            name = "Home Default",
            isKidsProfile = false,
        )
        assertNotNull(renamedDefault)
        assertEquals(defaultGroups, renamedDefault.allowedGroupsJson)
        assertEquals(defaultCountries, renamedDefault.countryFilterJson)
        val persistedDefault = db.userProfileDao().getById(UserProfileEntity.DEFAULT_ID)
        assertEquals(defaultGroups, persistedDefault?.allowedGroupsJson)
        assertEquals(defaultCountries, persistedDefault?.countryFilterJson)

        // 4. Explicit clearAllowedGroups / clearCountryFilter flags still clear both cleanly.
        val clearedAdult = store.updateProfile(
            profileId = createdAdult.id,
            isKidsProfile = false,
            clearAllowedGroups = true,
            clearCountryFilter = true,
        )
        assertNotNull(clearedAdult)
        assertNull(clearedAdult.allowedGroupsJson)
        assertNull(clearedAdult.countryFilterJson)
    }
}
