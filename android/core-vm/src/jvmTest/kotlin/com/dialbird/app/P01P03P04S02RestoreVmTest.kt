package com.dialbird.app

import com.dialbird.app.data.config.BackupSourceEntry
import com.dialbird.app.data.config.CorruptPersonalizationStoreException
import com.dialbird.app.data.config.DialbirdBackupPayload
import com.dialbird.app.data.config.EnabledAppModules
import com.dialbird.app.data.config.FollowedProgrammeRule
import com.dialbird.app.data.config.InMemoryPreferencesStore
import com.dialbird.app.data.config.InMemorySecretStore
import com.dialbird.app.data.config.JellyfinConfig
import com.dialbird.app.data.config.ParentRules
import com.dialbird.app.data.config.PlexConfig
import com.dialbird.app.data.config.PlexDownloadMode
import com.dialbird.app.data.config.PlexPlaybackMode
import com.dialbird.app.data.config.ResolvedPlaybackRequest
import com.dialbird.app.data.config.SourceSecrets
import com.dialbird.app.data.config.SyncHouseholdLimitExceededException
import com.dialbird.app.data.config.UxPreferenceKeys
import com.dialbird.app.data.config.UxPreferencesStore
import com.dialbird.app.data.config.VodWatchlistItem
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.ClassificationMode
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.PlaybackProgressEntity
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.db.PlexOfflineProgressOutboxEntity
import com.dialbird.app.data.db.SourceType
import com.dialbird.app.data.db.UserProfileEntity
import com.dialbird.app.data.db.VodDownloadEntity
import com.dialbird.app.data.ingest.HttpBufferedResponse
import com.dialbird.app.data.ingest.IptvHttpClient
import com.dialbird.app.jellyfin.JellyfinExternalSubtitle
import com.dialbird.app.jellyfin.JellyfinItem
import com.dialbird.app.jellyfin.JellyfinMediaSegment
import com.dialbird.app.jellyfin.MediaSegmentType
import com.dialbird.app.plex.PlexMediaItem
import com.dialbird.app.plex.PlexMediaPart
import com.dialbird.app.plex.PlexMediaStream
import com.dialbird.app.plex.PlexMediaVersion
import com.dialbird.app.plex.PlexOfflineOutboxSyncer
import com.dialbird.app.recording.ProviderQuota
import com.dialbird.app.recording.StreamCapacity
import com.dialbird.app.recording.StreamConsumerKind
import com.dialbird.app.recording.forSource
import com.dialbird.app.vm.OfflineDownloadPolicy
import com.dialbird.app.vm.ToastController
import com.dialbird.app.vm.VodDownloadController
import com.dialbird.app.vm.core.JvmVodDownloadPlatformHost
import com.dialbird.app.vm.core.PlaybackHost
import com.dialbird.app.vm.core.UiStateAccess
import com.dialbird.app.vm.core.VodDownloadPlatformHost
import com.dialbird.app.vm.plex.PlexEndpointRouter
import com.dialbird.app.vm.plex.PlexOfflineAlternateAvailableException
import com.dialbird.app.vod.OfflineDownloadMetadataCodec
import com.dialbird.app.vod.OfflineSidecarCodec
import com.dialbird.app.vod.VodDownloadManager
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import okio.Path.Companion.toPath
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Permanent asserting VM regression tests covering Wave 2A-1 deliverables:
 * - P01: Plex offline edition pinning, multi-part version distinction, legacy ambiguity confirmation,
 *        and opt-in alternate playback without overwriting the viewer's explicit edition pin.
 * - P03: Jellyfin verified serverId offline download access across LAN<->WAN URL rotation and
 *        safe outbox scope migration guarded by matching serverId + userId.
 * - P04: VodDownloadController forwarding Jellyfin subtitle sidecars, markers, containerExt,
 *        posterUrl/posterHeaders, and jellyfinServerId, plus surfacing mandatory sidecar failures.
 * - P05: Plex persistSelectedPartStreams defaulting to allParts=false and blocking locked/restricted sessions.
 * - S01 & S02: BackupRestoreService preflight rejecting damaged personalization stores and
 *              merged 501-rule / 5001-watchlist overflows with zero partial secret or Room mutations.
 * - S04: Plex offline progress outbox baseline & actionType recording plus conflict/blocked resolution helpers.
 * - T05: VodDownloadController acquiring StreamConsumerKind.BACKGROUND_DOWNLOAD leases that never
 *        preempt active LIVE_VIEWER leases and cleanly yield when a LIVE_VIEWER arrives.
 */
class P01P03P04S02RestoreVmTest {

    private class FakeUi(initial: MainUiState) : UiStateAccess {
        val flow = MutableStateFlow(initial)
        override val value: MainUiState get() = flow.value
        override fun update(transform: (MainUiState) -> MainUiState) = flow.update(transform)
    }

    private class FakePlaybackHost : PlaybackHost {
        override var activeTarget: ActivePlaybackTarget? = null
        override fun isSinglePlayerOpen(): Boolean = false
        override fun closeSinglePlayer() = Unit
        override fun openChannelInSinglePlayer(channel: ChannelEntity, gameId: String?) = Unit
        override fun slot0PositionMs(): Long? = null
        override fun stopCastPlaybackIfMatches(predicate: (ActivePlaybackTarget?) -> Boolean) = Unit
    }

    private fun buildPlexTwoVersions(): PlexMediaItem = PlexMediaItem(
        ratingKey = "42",
        key = "/library/metadata/42",
        type = "movie",
        title = "Edition Pin Movie",
        durationMs = 7_200_000L,
        media = listOf(
            PlexMediaVersion(
                id = 1L,
                height = 1080,
                videoCodec = "h264",
                container = "mp4",
                parts = listOf(
                    PlexMediaPart(
                        id = 1L,
                        key = "/library/parts/1/file.mp4",
                        durationMs = 6_600_000L,
                        container = "mp4",
                        streams = listOf(
                            PlexMediaStream(id = 11L, streamType = 2, language = "French", languageCode = "fra"),
                        ),
                    ),
                ),
            ),
            PlexMediaVersion(
                id = 2L,
                height = 2160,
                videoCodec = "hevc",
                container = "mp4",
                parts = listOf(
                    PlexMediaPart(
                        id = 2L,
                        key = "/library/parts/2/file.mp4",
                        durationMs = 7_800_000L,
                        container = "mp4",
                        streams = listOf(
                            PlexMediaStream(id = 21L, streamType = 2, language = "English", languageCode = "eng"),
                        ),
                    ),
                ),
            ),
        ),
    )

    @Test
    fun p01_offlinePinRejectsWrongEditionAndAllowsConfirmedAlternateWithoutClearingPin() {
        val dir = Files.createTempDirectory("dialbird-p01-pin-").toFile()
        val base = "http://192.168.1.50:32400"
        val config = PlexConfig(
            enabled = true,
            accountToken = "tok-123",
            clientIdentifier = "cid-p01",
            serverName = "Home",
            serverMachineId = "m1",
            serverAccessToken = "srv-tok",
            lanBaseUrls = listOf(base),
        )
        val deterministicDns = okhttp3.Dns { host ->
            if (host == "192.168.1.50" || host == "192.168.0.50" || host == "127.0.0.1") {
                listOf(java.net.InetAddress.getByName(host))
            } else {
                listOf(java.net.InetAddress.getByAddress(host, byteArrayOf(93, 184.toByte(), 216.toByte(), 34)))
            }
        }
        val http = IptvHttpClient.createGuardedClient(
            upstreamDns = deterministicDns,
            defaultAllowPrivateLan = true,
        ).newBuilder()
            .addInterceptor { chain ->
                val path = chain.request().url.encodedPath
                val body = when (path) {
                    "/identity" -> """{"MediaContainer":{"machineIdentifier":"m1","version":"1.41.0"}}"""
                    else -> """{"MediaContainer":{}}"""
                }
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .header("Content-Length", body.length.toString())
                    .body(body.toResponseBody("application/json".toMediaType()))
                    .build()
            }
            .build()
        try {
            runIsolatedStoreTest(
                secrets = InMemorySecretStore().apply { setPlexConfig(config) },
                httpClient = IptvHttpClient(http),
                vodDownloadPlatform = JvmVodDownloadPlatformHost(dir.absolutePath),
            ) { store, db, _, _, _, _ ->
                store.uiStateAccess.update {
                    it.copy(enabledModules = EnabledAppModules(iptvLive = true, plex = true), modulesConfigured = true)
                }
                store.plexController.initializeFromStore()
                val controller = store.plexController
                assertNotNull(controller.currentEndpoint)

                val title = buildPlexTwoVersions()
                val firstFile = dir.resolve("first.mp4").apply { writeText("first") }
                db.vodDownloadDao().upsert(
                    VodDownloadEntity(
                        downloadId = "first",
                        profileId = UserProfileEntity.DEFAULT_ID,
                        sourceId = "plex",
                        itemKind = "plex_movie",
                        itemId = "42",
                        title = title.title,
                        streamRef = "$base/library/parts/1/file.mp4",
                        localPath = firstFile.absolutePath,
                        downloadMode = PlexDownloadMode.ORIGINAL.name,
                        plexServerMachineId = "m1",
                        status = VodDownloadEntity.STATUS_COMPLETED,
                        updatedAtEpochMs = 10L,
                    ),
                )
                db.playbackProgressDao().upsert(
                    PlaybackProgressEntity(
                        itemKey = PlaybackProgressEntity.buildKey("offline_vod", "first"),
                        itemType = "offline_vod",
                        itemId = "first",
                        title = title.title,
                        positionMs = 123_000L,
                        durationMs = 6_600_000L,
                        updatedAtEpochMs = 20L,
                        profileId = UserProfileEntity.DEFAULT_ID,
                    ),
                )

                // Pin version 2 and invalidate endpoint to simulate going offline (DialbirdReviewPlex.offlinePin).
                assertTrue(controller.selectPlaybackPart(title, 2L))
                val router = controller.javaClass.getDeclaredField("endpointRouter")
                    .apply { isAccessible = true }
                    .get(controller) as PlexEndpointRouter
                assertTrue(router.invalidateEndpointIfMatches(assertNotNull(controller.currentEndpoint).baseUrl))
                assertNull(controller.currentEndpoint)

                val altEx = assertFailsWith<PlexOfflineAlternateAvailableException> {
                    controller.planPlayback(
                        item = title,
                        part = title.primaryPart,
                        modeOverride = PlexPlaybackMode.FORCE_DIRECT_PLAY,
                        registerActiveSession = false,
                    )
                }
                assertEquals("42", altEx.prompt.ratingKey)
                assertEquals(2L, altEx.prompt.requestedPartId)
                assertEquals("first", altEx.prompt.downloadedDownloadId)
                assertEquals(1L, altEx.prompt.downloadedPartId)
                assertEquals(6_600_000L, altEx.prompt.downloadedDurationMs)
                assertEquals(listOf("French"), altEx.prompt.downloadedLanguages)
                assertEquals(123_000L, altEx.prompt.downloadedResumePositionMs)
                assertEquals(firstFile.absolutePath, altEx.prompt.localPath)
                assertFalse(altEx.prompt.isLegacyAmbiguousCopy)

                // Explicitly confirming the alternate copy plays first.mp4 bound to part 1 WITHOUT mutating the pin to 2L!
                val (_, altPlan) = controller.planPlayback(
                    item = title,
                    part = title.primaryPart,
                    modeOverride = PlexPlaybackMode.FORCE_DIRECT_PLAY,
                    registerActiveSession = true,
                    allowAlternateOfflineDownloadId = "first",
                )
                assertTrue(altPlan.isOffline)
                assertEquals(firstFile.absolutePath, altPlan.primaryUrl)
                assertEquals(1L, altPlan.activePartId)
                assertEquals(2L, controller.selectedPartIdFor("42"))

                // Multi-file version: parts 101 and 102 belong to Version 10; Version 20 has part 201.
                val multiPartMovie = PlexMediaItem(
                    ratingKey = "99",
                    key = "/library/metadata/99",
                    type = "movie",
                    title = "Split Cut",
                    media = listOf(
                        PlexMediaVersion(
                            id = 10L,
                            container = "mp4",
                            parts = listOf(
                                PlexMediaPart(id = 101L, key = "/library/parts/101/cd1.mp4", container = "mp4"),
                                PlexMediaPart(id = 102L, key = "/library/parts/102/cd2.mp4", container = "mp4"),
                            ),
                        ),
                        PlexMediaVersion(
                            id = 20L,
                            container = "mp4",
                            parts = listOf(
                                PlexMediaPart(id = 201L, key = "/library/parts/201/ext.mp4", container = "mp4"),
                            ),
                        ),
                    ),
                )
                val splitFile = dir.resolve("split-v1.mp4").apply { writeText("split") }
                db.vodDownloadDao().upsert(
                    VodDownloadEntity(
                        downloadId = "split-v1",
                        profileId = UserProfileEntity.DEFAULT_ID,
                        sourceId = "plex",
                        itemKind = "plex_movie",
                        itemId = "99",
                        title = "Split Cut",
                        streamRef = "$base/library/parts/101/cd1.mp4",
                        localPath = splitFile.absolutePath,
                        downloadMode = PlexDownloadMode.ORIGINAL.name,
                        plexServerMachineId = "m1",
                        status = VodDownloadEntity.STATUS_COMPLETED,
                        updatedAtEpochMs = 30L,
                    ),
                )
                // Selecting part 102 (constituent part of the SAME downloaded version 10) matches offline!
                val (_, sameVersionPlan) = controller.planPlayback(
                    item = multiPartMovie,
                    part = multiPartMovie.media[0].parts[1],
                    modeOverride = PlexPlaybackMode.FORCE_DIRECT_PLAY,
                    registerActiveSession = false,
                )
                assertTrue(sameVersionPlan.isOffline)
                assertEquals(splitFile.absolutePath, sameVersionPlan.primaryUrl)

                // Selecting part 201 (different edition) offline must prompt instead of substituting version 10.
                assertTrue(controller.selectPlaybackPart(multiPartMovie, 201L))
                val splitAltEx = assertFailsWith<PlexOfflineAlternateAvailableException> {
                    controller.planPlayback(
                        item = multiPartMovie,
                        part = multiPartMovie.primaryPart,
                        modeOverride = PlexPlaybackMode.FORCE_DIRECT_PLAY,
                        registerActiveSession = false,
                    )
                }
                assertEquals("split-v1", splitAltEx.prompt.downloadedDownloadId)
                assertEquals(201L, splitAltEx.prompt.requestedPartId)

                // Legacy ambiguous transcoded copy on a 2-version movie requires confirmation while offline.
                db.vodDownloadDao().deleteById("first")
                db.vodDownloadDao().upsert(
                    VodDownloadEntity(
                        downloadId = "legacy-unnamed",
                        profileId = UserProfileEntity.DEFAULT_ID,
                        sourceId = "plex",
                        itemKind = "plex_movie",
                        itemId = "42",
                        title = title.title,
                        streamRef = "",
                        localPath = firstFile.absolutePath,
                        downloadMode = PlexDownloadMode.TRANSCODED_720P_4M.name,
                        plexServerMachineId = "m1",
                        status = VodDownloadEntity.STATUS_COMPLETED,
                        updatedAtEpochMs = 40L,
                    ),
                )
                val legacyEx = assertFailsWith<PlexOfflineAlternateAvailableException> {
                    controller.planPlayback(
                        item = title,
                        part = title.primaryPart,
                        modeOverride = PlexPlaybackMode.FORCE_DIRECT_PLAY,
                        registerActiveSession = false,
                    )
                }
                assertTrue(legacyEx.prompt.isLegacyAmbiguousCopy)
                assertEquals("legacy-unnamed", legacyEx.prompt.downloadedDownloadId)
            }
        } finally {
            http.shutdownForTest()
            dir.deleteRecursively()
        }
    }

    @Test
    fun p05_persistSelectedPartStreamsDefaultsSinglePartAndBlocksLockedOrRestricted() {
        val base = "http://192.168.1.50:32400"
        val putRequests = CopyOnWriteArrayList<String>()
        val config = PlexConfig(
            enabled = true,
            accountToken = "tok-123",
            clientIdentifier = "cid-p05",
            serverName = "Home",
            serverMachineId = "m1",
            serverAccessToken = "srv-tok",
            lanBaseUrls = listOf(base),
        )
        val deterministicDns = okhttp3.Dns { host ->
            if (host == "192.168.1.50" || host == "192.168.0.50" || host == "127.0.0.1") {
                listOf(java.net.InetAddress.getByName(host))
            } else {
                listOf(java.net.InetAddress.getByAddress(host, byteArrayOf(93, 184.toByte(), 216.toByte(), 34)))
            }
        }
        val http = IptvHttpClient.createGuardedClient(
            upstreamDns = deterministicDns,
            defaultAllowPrivateLan = true,
        ).newBuilder()
            .addInterceptor { chain ->
                val req = chain.request()
                if (req.method == "PUT") {
                    putRequests += req.url.toString()
                }
                val body = if (req.url.encodedPath == "/identity") {
                    """{"MediaContainer":{"machineIdentifier":"m1","version":"1.41.0"}}"""
                } else {
                    """{"MediaContainer":{}}"""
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
        try {
            runIsolatedStoreTest(
                secrets = InMemorySecretStore().apply { setPlexConfig(config) },
                httpClient = IptvHttpClient(http),
            ) { store, _, _, _, _, _ ->
                store.uiStateAccess.update {
                    it.copy(enabledModules = EnabledAppModules(iptvLive = true, plex = true), modulesConfigured = true)
                }
                store.plexController.initializeFromStore()
                assertNotNull(store.plexController.currentEndpoint)

                // Default allParts is now false so single-part edits do not clobber other parts.
                assertTrue(store.plexController.persistSelectedPartStreams(partId = 202L, audioStreamId = 22L))
                val defaultPut = putRequests.last()
                assertTrue("/library/parts/202?" in defaultPut, defaultPut)
                assertTrue("audioStreamID=22" in defaultPut, defaultPut)
                assertFalse("allParts=1" in defaultPut, defaultPut)

                // Locked Plex home session must block without firing PUT.
                putRequests.clear()
                store.uiStateAccess.update { it.copy(plex = it.plex.copy(homeSessionLocked = true)) }
                assertFalse(store.plexController.persistSelectedPartStreams(partId = 202L, subtitleStreamId = 23L))
                assertTrue(putRequests.isEmpty())

                // Parental mutation restriction must also block without firing PUT.
                store.uiStateAccess.update {
                    it.copy(
                        plex = it.plex.copy(homeSessionLocked = false),
                        parent = ParentRules(enabled = true, unlocked = false),
                    )
                }
                assertFalse(store.plexController.persistSelectedPartStreams(partId = 202L, subtitleStreamId = 23L))
                assertTrue(putRequests.isEmpty())
            }
        } finally {
            http.shutdownForTest()
        }
    }

    @Test
    fun s04_plexOutboxPopulatesBaselineActionTypeAndExposesResolutionHelpers() {
        val base = "http://192.168.1.50:32400"
        val config = PlexConfig(
            enabled = true,
            accountToken = "tok-123",
            clientIdentifier = "cid-s04",
            serverName = "Home",
            serverMachineId = "m1",
            serverAccessToken = "srv-tok",
            lanBaseUrls = listOf(base),
        )
        runIsolatedStoreTest(
            secrets = InMemorySecretStore().apply { setPlexConfig(config) },
        ) { store, db, _, _, _, _ ->
            val knownMovie = PlexMediaItem(
                ratingKey = "77",
                key = "/library/metadata/77",
                type = "movie",
                title = "Rewatch Film",
                durationMs = 3_600_000L,
                viewCount = 1,
                viewOffsetMs = 0L,
                lastViewedAt = 1_700_000_000L,
            )
            store.uiStateAccess.update {
                it.copy(
                    enabledModules = EnabledAppModules(iptvLive = true, plex = true),
                    modulesConfigured = true,
                    plex = it.plex.copy(isConfigured = true, serverMachineId = "m1", detailItem = knownMovie),
                )
            }

            store.plexController.queueOfflineProgress(
                ratingKey = "77",
                positionMs = 420_000L,
                durationMs = 3_600_000L,
                markedWatched = false,
                actionType = PlexOfflineProgressOutboxEntity.ACTION_EXPLICIT_RESTART,
            )

            val queued = db.plexOfflineProgressOutboxDao().getByKey(
                profileId = UserProfileEntity.DEFAULT_ID,
                plexUserUuid = "",
                serverMachineId = "m1",
                ratingKey = "77",
            )
            assertNotNull(queued)
            assertEquals(PlexOfflineProgressOutboxEntity.ACTION_EXPLICIT_RESTART, queued.actionType)
            assertTrue(queued.baselineKnown)
            assertTrue(queued.baselineWatched)
            assertEquals(0L, queued.baselinePositionMs)
            assertEquals(1_700_000_000_000L, queued.baselineLastPlayedMs)
            assertEquals(420_000L, queued.lastConfirmedPositionMs)
            assertTrue(queued.lastConfirmedEpochMs > 0L)

            // Mark row as CONFLICT and verify PlexController resolution helper transitions it cleanly.
            db.plexOfflineProgressOutboxDao().markConflictIfRevisionMatches(
                profileId = queued.profileId,
                plexUserUuid = queued.plexUserUuid,
                serverMachineId = queued.serverMachineId,
                ratingKey = queued.ratingKey,
                expectedUpdatedAtEpochMs = queued.updatedAtEpochMs,
                expectedQueueRevision = queued.queueRevision,
                remoteWatched = true,
                remotePositionMs = 2_520_000L,
                remoteLastPlayedMs = 0L,
                errorMsg = "Diverged",
            )
            val conflicts = store.plexController.getOutboxConflicts("m1")
            assertEquals(1, conflicts.size)
            assertTrue(store.plexController.resolveOutboxConflictUseServer(conflicts.single()))
            assertTrue(store.plexController.getOutboxConflicts("m1").isEmpty())
        }
    }

    @Test
    fun p03_offlineDownloadPolicyMatchesJellyfinByServerIdAcrossUrlRotationAndBlocksMismatch() {
        val lanUrl = "http://192.168.1.50:8096"
        val wanUrl = "https://example.com:8920"
        val entryWithServerId = VodDownloadEntity(
            downloadId = "jf-dl-1",
            profileId = UserProfileEntity.DEFAULT_ID,
            sourceId = "jellyfin",
            itemKind = "jellyfin_movie",
            itemId = "jf-item-1",
            title = "Rotated Film",
            streamRef = "$lanUrl/Items/jf-item-1/Download",
            localPath = "/tmp/jf-item-1.mkv",
            status = VodDownloadEntity.STATUS_COMPLETED,
            markersJson = OfflineDownloadMetadataCodec.encode(
                serverIdentity = lanUrl,
                userIdentity = "u1",
                jellyfinServerId = "jf-srv-uuid-1",
            ),
        )
        val rotatedState = MainUiState(
            enabledModules = EnabledAppModules(jellyfin = true),
            jellyfin = JellyfinUiState(
                enabled = true,
                isConfigured = true,
                serverUrl = wanUrl,
                userId = "u1",
            ),
        )

        // Same verified serverId + userId across LAN -> WAN reverse-proxy URL rotation MUST allow access.
        assertTrue(
            OfflineDownloadPolicy.canAccess(
                entry = entryWithServerId,
                state = rotatedState,
                activeJellyfinServerId = "jf-srv-uuid-1",
            ),
        )
        // Different verified serverId MUST be blocked even if the URL matches the old LAN URL!
        val reusedUrlState = rotatedState.copy(
            jellyfin = rotatedState.jellyfin.copy(serverUrl = lanUrl),
        )
        assertFalse(
            OfflineDownloadPolicy.canAccess(
                entry = entryWithServerId,
                state = reusedUrlState,
                activeJellyfinServerId = "jf-srv-uuid-different",
            ),
        )
        // Different userId on the same serverId MUST be blocked!
        val differentUserState = rotatedState.copy(
            jellyfin = rotatedState.jellyfin.copy(userId = "u2"),
        )
        assertFalse(
            OfflineDownloadPolicy.canAccess(
                entry = entryWithServerId,
                state = differentUserState,
                activeJellyfinServerId = "jf-srv-uuid-1",
            ),
        )

        // Legacy download without jellyfinServerId falls back to canonicalized URL equality.
        val legacyEntry = entryWithServerId.copy(
            markersJson = OfflineDownloadMetadataCodec.encode(
                serverIdentity = lanUrl,
                userIdentity = "u1",
                jellyfinServerId = "",
            ),
        )
        assertTrue(
            OfflineDownloadPolicy.canAccess(
                entry = legacyEntry,
                state = reusedUrlState,
                activeJellyfinServerId = "jf-srv-uuid-1",
            ),
        )
        assertFalse(
            OfflineDownloadPolicy.canAccess(
                entry = legacyEntry,
                state = rotatedState,
                activeJellyfinServerId = "jf-srv-uuid-1",
            ),
        )
    }

    @Test
    fun p03_jellyfinAuthMigratesLegacyOutboxOnlyWhenServerIdAndUserMatch() {
        val lanUrl = "http://192.168.1.50:8096"
        val wanUrl = "https://example.com:8920"
        val returnedServerId = java.util.concurrent.atomic.AtomicReference("jf-srv-1")
        val returnedUserId = java.util.concurrent.atomic.AtomicReference("u1")
        val deterministicDns = okhttp3.Dns { host ->
            if (host == "192.168.1.50" || host == "192.168.0.50" || host == "127.0.0.1") {
                listOf(java.net.InetAddress.getByName(host))
            } else {
                listOf(java.net.InetAddress.getByAddress(host, byteArrayOf(93, 184.toByte(), 216.toByte(), 34)))
            }
        }
        val http = IptvHttpClient.createGuardedClient(
            upstreamDns = deterministicDns,
            defaultAllowPrivateLan = true,
        ).newBuilder()
            .addInterceptor { chain ->
                val path = chain.request().url.encodedPath
                val body = when {
                    path.endsWith("/System/Info/Public") ->
                        """{"ServerName":"HomeJF","Id":"${returnedServerId.get()}","Version":"10.9.0"}"""
                    path.endsWith("/Users/AuthenticateByName") ->
                        """{"User":{"Id":"${returnedUserId.get()}","Name":"viewer"},"AccessToken":"tok-123","ServerId":"${returnedServerId.get()}"}"""
                    else -> "{}"
                }
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(body.toResponseBody("application/json".toMediaType()))
                    .build()
            }
            .build()
        try {
            val initialSecrets = InMemorySecretStore().apply {
                setJellyfinConfig(
                    JellyfinConfig(
                        enabled = true,
                        serverUrl = lanUrl,
                        serverName = "HomeJF",
                        serverId = "jf-srv-1",
                        userId = "u1",
                        username = "viewer",
                        accessToken = "tok-123",
                        deviceId = "dev-p03",
                    ),
                )
            }
            runIsolatedStoreTest(
                secrets = initialSecrets,
                httpClient = IptvHttpClient(http),
            ) { store, db, _, _, _, _ ->
                val dao = db.plexOfflineProgressOutboxDao()
                val legacyScope = PlexOfflineOutboxSyncer.jellyfinServerId(lanUrl)
                val canonicalScope = PlexOfflineOutboxSyncer.jellyfinServerId(wanUrl, "jf-srv-1")

                // Seed legacy URL-keyed rows for u1 and u2.
                dao.upsert(
                    PlexOfflineProgressOutboxEntity(
                        profileId = UserProfileEntity.DEFAULT_ID,
                        plexUserUuid = "u1",
                        serverMachineId = legacyScope,
                        ratingKey = "film-u1",
                        positionMs = 60_000L,
                        durationMs = 3_600_000L,
                        updatedAtEpochMs = 1_000L,
                    ),
                )
                dao.upsert(
                    PlexOfflineProgressOutboxEntity(
                        profileId = UserProfileEntity.DEFAULT_ID,
                        plexUserUuid = "u2",
                        serverMachineId = legacyScope,
                        ratingKey = "film-u2",
                        positionMs = 90_000L,
                        durationMs = 3_600_000L,
                        updatedAtEpochMs = 1_000L,
                    ),
                )

                // Rotate LAN -> WAN with same verified serverId + userId: u1 migrates, u2 stays untouched.
                store.jellyfin.configureJellyfinFromLan(wanUrl, "viewer", "secret")
                val migratedU1 = dao.getByKey(UserProfileEntity.DEFAULT_ID, "u1", canonicalScope, "film-u1")
                assertNotNull(migratedU1)
                assertEquals("jf-srv-1", migratedU1.providerServerId)
                assertNull(dao.getByKey(UserProfileEntity.DEFAULT_ID, "u1", legacyScope, "film-u1"))
                assertNotNull(dao.getByKey(UserProfileEntity.DEFAULT_ID, "u2", legacyScope, "film-u2"))

                // An unrelated server reusing the old LAN URL with a DIFFERENT serverId must NOT adopt u1's rows!
                returnedServerId.set("jf-srv-other")
                store.jellyfin.configureJellyfinFromLan(lanUrl, "viewer", "secret")
                val untouchedU1 = dao.getByKey(UserProfileEntity.DEFAULT_ID, "u1", canonicalScope, "film-u1")
                assertNotNull(untouchedU1)
                assertNull(
                    dao.getByKey(
                        UserProfileEntity.DEFAULT_ID,
                        "u1",
                        PlexOfflineOutboxSyncer.jellyfinServerId(lanUrl, "jf-srv-other"),
                        "film-u1",
                    ),
                )
            }
        } finally {
            http.shutdownForTest()
        }
    }

    @Test
    fun t05_backgroundDownloadNeverPreemptsLiveViewerAndYieldsToLiveViewer(): Unit = runBlocking {
        val tempDir = Files.createTempDirectory("dialbird-t05-cap-").toFile()
        val dlDir = tempDir.resolve("downloads").apply { mkdirs() }
        val db = DialbirdDatabase.buildJvmDatabase(tempDir.resolve("test.db"))
        val (mainExec, mainDisp) = newDaemonSingleThreadDispatcher("voddl-t05")
        val scope = CoroutineScope(SupervisorJob() + mainDisp)
        val liveViewer1 = Any()
        val liveViewer2 = Any()
        val mgrOkHttp = OkHttpClient()
        val ctrlOkHttp = OkHttpClient()
        val releaseStream = CompletableDeferred<Unit>()
        var controller: VodDownloadController? = null
        try {
            val source = PlaylistSourceEntity(
                id = "src-t05-single",
                name = "SingleConn",
                sourceType = SourceType.M3U_PLAYLIST.name,
                classificationMode = ClassificationMode.CURATED_PASSTHROUGH.name,
                maxConnections = 1,
                providerConnectionLimit = 1,
            )
            val quota = ProviderQuota.forSource("src-t05-single", listOf(source), emptyMap())
            val ui = FakeUi(
                MainUiState(
                    sources = listOf(source),
                    enabledModules = EnabledAppModules(iptvLive = true, iptvVod = true),
                ),
            )
            val streamOpened = CompletableDeferred<Unit>()
            val streamCancelled = CompletableDeferred<Unit>()
            val manager = VodDownloadManager(
                dao = db.vodDownloadDao(),
                downloadsDir = dlDir.absolutePath.toPath(),
                httpClient = IptvHttpClient(mgrOkHttp),
                streamOpener = { url, _, _, _ ->
                    streamOpened.complete(Unit)
                    try {
                        releaseStream.await()
                    } catch (c: kotlinx.coroutines.CancellationException) {
                        streamCancelled.complete(Unit)
                        throw c
                    }
                    HttpBufferedResponse(
                        source = Buffer().writeUtf8("DATA"),
                        code = 200,
                        finalUrl = url,
                        contentLength = 4L,
                    )
                },
            )
            val platform = object : VodDownloadPlatformHost {
                override fun downloadsDirPath(): String = dlDir.absolutePath
                override fun isWifiConnected(): Boolean = true
                override fun maxOfflineStorageBytes(): Long = 500L * 1024L * 1024L
            }
            val ctrl = VodDownloadController(
                parent = scope,
                ui = ui,
                dbProvider = { db },
                secretStore = InMemorySecretStore(),
                httpClient = IptvHttpClient(ctrlOkHttp),
                platform = platform,
                toasts = ToastController(scope, mainImmediate = mainDisp),
                playback = FakePlaybackHost(),
                openOfflineFile = {},
                ioDispatcher = Dispatchers.IO,
                mainImmediate = mainDisp,
                managerOverride = manager,
            ).also { controller = it }

            // 1. Active LIVE_VIEWER holds the 1-connection plan: background download MUST NOT preempt it.
            val viewer1Preempted = AtomicBoolean(false)
            assertTrue(
                StreamCapacity.device.watch(
                    owner = liveViewer1,
                    quota = quota,
                    consumerKind = StreamConsumerKind.LIVE_VIEWER,
                    isAudible = { true },
                ) { viewer1Preempted.set(true) },
            )
            val blockedDlId = ctrl.enqueueVodDownload(
                sourceId = "src-t05-single",
                itemKind = "iptv_movie",
                itemId = "m-blocked",
                title = "Blocked Movie",
                streamRef = "https://example.com/blocked.mp4",
                resolvedRequest = ResolvedPlaybackRequest(url = "https://example.com/blocked.mp4", userAgent = "Dialbird/3.9.2"),
            )
            assertTrue(
                awaitCondition(5_000L) {
                    db.vodDownloadDao().getById(blockedDlId)?.status == VodDownloadEntity.STATUS_PAUSED
                },
            )
            assertFalse(viewer1Preempted.get(), "BACKGROUND_DOWNLOAD must never preempt an active LIVE_VIEWER")
            assertTrue(StreamCapacity.device.owns(liveViewer1))
            StreamCapacity.device.release(liveViewer1)

            // 2. Now background download acquires the free 1-connection slot as BACKGROUND_DOWNLOAD...
            val activeDlId = ctrl.enqueueVodDownload(
                sourceId = "src-t05-single",
                itemKind = "iptv_movie",
                itemId = "m-active",
                title = "Background Movie",
                streamRef = "https://example.com/active.mp4",
                resolvedRequest = ResolvedPlaybackRequest(url = "https://example.com/active.mp4", userAgent = "Dialbird/3.9.2"),
            )
            withTimeout(5_000L) { streamOpened.await() }
            assertTrue(
                StreamCapacity.device.activeLeases().any {
                    it.account == quota.account && it.consumerKind == StreamConsumerKind.BACKGROUND_DOWNLOAD
                },
            )

            // ...and when LIVE_VIEWER arrives on the 1-connection plan, it cleanly preempts and pauses the download!
            val dlJob = ctrl.activeJobForTest(activeDlId)
            assertTrue(
                StreamCapacity.device.watch(
                    owner = liveViewer2,
                    quota = quota,
                    consumerKind = StreamConsumerKind.LIVE_VIEWER,
                    isAudible = { true },
                ) {},
            )
            withTimeout(5_000L) { streamCancelled.await() }
            if (dlJob != null) {
                withTimeout(5_000L) { dlJob.join() }
            }
            assertTrue(
                awaitCondition(5_000L) {
                    db.vodDownloadDao().getById(activeDlId)?.status == VodDownloadEntity.STATUS_PAUSED
                },
            )
        } finally {
            releaseStream.cancel()
            StreamCapacity.device.release(liveViewer1)
            StreamCapacity.device.release(liveViewer2)
            closeDatabaseAfterWork(scope, db, onBeforeJoin = { controller?.onCleared() })
            mgrOkHttp.shutdownForTest()
            ctrlOkHttp.shutdownForTest()
            mainExec.shutdownNow()
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun p04_vodDownloadControllerForwardsJellyfinSidecarsMarkersPosterAndSurfacesMandatoryFailures() {
        val dir = Files.createTempDirectory("dialbird-p04-jf-").toFile()
        val base = "http://192.168.1.50:8096"
        val videoPayload = "MKV-PAYLOAD-BYTES"
        val frenchSrt = "1\n00:00:01,000 --> 00:00:03,000\nBonjour\n"
        val posterPayload = "PNG-BYTES"
        val seenPosterHeader = java.util.concurrent.atomic.AtomicReference<String?>(null)
        val deterministicDns = okhttp3.Dns { host ->
            if (host == "192.168.1.50" || host == "192.168.0.50" || host == "127.0.0.1") {
                listOf(java.net.InetAddress.getByName(host))
            } else {
                listOf(java.net.InetAddress.getByAddress(host, byteArrayOf(93, 184.toByte(), 216.toByte(), 34)))
            }
        }
        val http = IptvHttpClient.createGuardedClient(
            upstreamDns = deterministicDns,
            defaultAllowPrivateLan = true,
        ).newBuilder()
            .addInterceptor { chain ->
                val req = chain.request()
                val path = req.url.encodedPath
                when {
                    path.endsWith("/Download") -> Response.Builder()
                        .request(req)
                        .protocol(Protocol.HTTP_1_1)
                        .code(200)
                        .message("OK")
                        .header("Content-Length", videoPayload.length.toString())
                        .body(videoPayload.toResponseBody("video/x-matroska".toMediaType()))
                        .build()
                    path.endsWith("/Subtitles/2/Stream.srt") -> Response.Builder()
                        .request(req)
                        .protocol(Protocol.HTTP_1_1)
                        .code(200)
                        .message("OK")
                        .header("Content-Length", frenchSrt.length.toString())
                        .body(frenchSrt.toResponseBody("text/plain".toMediaType()))
                        .build()
                    path.endsWith("/Subtitles/3/Stream.srt") -> Response.Builder()
                        .request(req)
                        .protocol(Protocol.HTTP_1_1)
                        .code(404)
                        .message("Not Found")
                        .body("missing".toResponseBody("text/plain".toMediaType()))
                        .build()
                    path.endsWith("/Images/Primary") -> {
                        seenPosterHeader.set(req.header("Authorization"))
                        Response.Builder()
                            .request(req)
                            .protocol(Protocol.HTTP_1_1)
                            .code(200)
                            .message("OK")
                            .header("Content-Length", posterPayload.length.toString())
                            .body(posterPayload.toResponseBody("image/png".toMediaType()))
                            .build()
                    }
                    else -> Response.Builder()
                        .request(req)
                        .protocol(Protocol.HTTP_1_1)
                        .code(404)
                        .message("Not Found")
                        .body("".toResponseBody("text/plain".toMediaType()))
                        .build()
                }
            }
            .build()
        try {
            val secrets = InMemorySecretStore().apply {
                setJellyfinConfig(
                    JellyfinConfig(
                        enabled = true,
                        serverUrl = base,
                        serverName = "HomeJF",
                        serverId = "jf-srv-p04",
                        userId = "u1",
                        username = "viewer",
                        accessToken = "tok-123",
                        deviceId = "dev-p04",
                    ),
                )
            }
            runIsolatedStoreTest(
                secrets = secrets,
                httpClient = IptvHttpClient(http),
                vodDownloadPlatform = JvmVodDownloadPlatformHost(dir.absolutePath),
            ) { store, db, _, _, _, _ ->
                store.uiStateAccess.update {
                    it.copy(
                        enabledModules = EnabledAppModules(jellyfin = true),
                        modulesConfigured = true,
                        jellyfin = JellyfinUiState(
                            enabled = true,
                            isConfigured = true,
                            serverUrl = base,
                            serverName = "HomeJF",
                            userId = "u1",
                        ),
                    )
                }
                val item = JellyfinItem(
                    id = "film-p04",
                    name = "Amelie",
                    type = "Movie",
                    officialRating = "PG-13",
                    libraryViewName = "Movies",
                )
                val subs = listOf(
                    JellyfinExternalSubtitle(
                        index = 2,
                        language = "fre",
                        displayTitle = "French",
                        codec = "srt",
                        deliveryUrl = "$base/Videos/film-p04/film-p04/Subtitles/2/Stream.srt",
                        isDefault = false,
                        isForced = false,
                    ),
                    JellyfinExternalSubtitle(
                        index = 3,
                        language = "eng",
                        displayTitle = "English Forced",
                        codec = "srt",
                        deliveryUrl = "$base/Videos/film-p04/film-p04/Subtitles/3/Stream.srt",
                        isDefault = false,
                        isForced = true,
                    ),
                )
                val segments = listOf(
                    JellyfinMediaSegment(id = "seg-1", type = MediaSegmentType.INTRO, startMs = 10_000L, endMs = 45_000L),
                )
                val authHeaders = mapOf("Authorization" to "MediaBrowser Token=\"tok-123\"")
                val dlId = store.vodDownloadController.enqueueJellyfinDownload(
                    item = item,
                    streamUrl = "$base/Items/film-p04/Download",
                    authHeaders = authHeaders,
                    allowPrivateLan = true,
                    posterUrl = "$base/Items/film-p04/Images/Primary",
                    containerExt = "mkv",
                    subtitleSidecarsJson = OfflineSidecarCodec.encodeJellyfinSubtitles(subs),
                    markersJson = OfflineSidecarCodec.encodeJellyfinMarkers(segments),
                    posterHeaders = authHeaders,
                    jellyfinServerId = "jf-srv-p04",
                )
                assertTrue(dlId.isNotBlank())
                assertTrue(
                    awaitCondition(10_000L) {
                        db.vodDownloadDao().getById(dlId)?.status in setOf(
                            VodDownloadEntity.STATUS_COMPLETED,
                            VodDownloadEntity.STATUS_FAILED,
                        )
                    },
                )
                val row = assertNotNull(db.vodDownloadDao().getById(dlId))
                assertEquals(VodDownloadEntity.STATUS_COMPLETED, row.status, row.errorDetail)
                assertTrue(row.localPath.endsWith(".mkv"), row.localPath)
                assertTrue(File(row.localPath).exists())
                assertFalse(row.posterUrl.startsWith("http"), row.posterUrl)
                assertTrue(File(row.posterUrl).exists())
                assertEquals(authHeaders["Authorization"], seenPosterHeader.get())

                val env = OfflineDownloadMetadataCodec.decode(row.markersJson)
                assertEquals("jf-srv-p04", env.jellyfinServerId)
                assertEquals(1, env.markers.size)
                assertEquals("intro", env.markers.single().type)

                // Mandatory forced subtitle returned 404 -> surfaced cleanly before going offline!
                assertTrue(store.vodDownloadController.hasFailedMandatorySidecars(row))
                assertEquals(1, store.vodDownloadController.failedSidecarCount(row))
                val acquired = OfflineSidecarCodec.acquiredSidecars(row.subtitleSidecarsJson)
                assertEquals(1, acquired.size)
                assertEquals(frenchSrt, File(acquired.single().url).readText())
            }
        } finally {
            http.shutdownForTest()
            dir.deleteRecursively()
        }
    }

    @Test
    fun s01_backupRestorePreflightRejectsDamagedPersonalizationStoreWithZeroMutations() {
        val prefs = InMemoryPreferencesStore()
        val originalMovie = VodWatchlistItem(
            profileId = UserProfileEntity.DEFAULT_ID,
            itemKey = "plex:keep-me",
            itemKind = "plex_movie",
            itemId = "keep-me",
            sourceId = "plex",
            title = "Keep Me",
            addedAtEpochMs = 1_000L,
            updatedAtEpochMs = 1_000L,
        )
        UxPreferencesStore.replaceVodWatchlistAll(prefs, listOf(originalMovie))
        // Corrupt the edit journal while leaving the valid base snapshot intact.
        prefs.edit(commit = true) {
            putString(UxPreferenceKeys.KEY_VOD_WATCHLIST_JSON + "_edits", "{malformed")
        }

        val payload = DialbirdBackupPayload(
            includesCredentials = true,
            sources = listOf(
                BackupSourceEntry(
                    id = "src-restored",
                    name = "Restored Source",
                    secrets = SourceSecrets(playlistUrl = "https://example.com/playlist.m3u"),
                ),
            ),
            favoriteChannelIds = listOf("ch-1"),
            vodWatchlist = listOf(
                VodWatchlistItem(
                    profileId = UserProfileEntity.DEFAULT_ID,
                    itemKey = "plex:incoming",
                    itemKind = "plex_movie",
                    itemId = "incoming",
                    sourceId = "plex",
                    title = "Incoming",
                    addedAtEpochMs = 2_000L,
                    updatedAtEpochMs = 2_000L,
                ),
            ),
        )

        runIsolatedStoreTest(prefs = prefs) { store, db, _, storePrefs, secrets, _ ->
            assertFailsWith<CorruptPersonalizationStoreException> {
                store.importDecodedBackup(payload, allowPlaintextCredentials = true)
            }
            // Zero partial Room or secret mutations, and the recoverable base watchlist item survives!
            assertTrue(db.playlistSourceDao().getAll().isEmpty())
            assertTrue(db.favoriteDao().getAllAcrossProfiles().isEmpty())
            assertEquals("", secrets.getSecrets("src-restored").playlistUrl)
            assertEquals(listOf("plex:keep-me"), UxPreferencesStore.readVodWatchlist(storePrefs).map { it.itemKey })
        }
    }

    @Test
    fun s02_backupRestorePreflightRejects501FollowedRulesOverflowWithZeroMutations() {
        val prefs = InMemoryPreferencesStore()
        val localRules = (1..250).map { idx ->
            FollowedProgrammeRule(
                id = "local-rule-$idx",
                profileId = UserProfileEntity.DEFAULT_ID,
                titleQuery = "Local Show $idx",
                createdAtEpochMs = idx.toLong(),
                updatedAtEpochMs = idx.toLong(),
            )
        }
        UxPreferencesStore.replaceFollowedProgrammesAll(prefs, localRules)

        val incomingRules = (1..251).map { idx ->
            FollowedProgrammeRule(
                id = "remote-rule-$idx",
                profileId = UserProfileEntity.DEFAULT_ID,
                titleQuery = "Remote Show $idx",
                createdAtEpochMs = 1_000L + idx,
                updatedAtEpochMs = 1_000L + idx,
            )
        }
        val payload = DialbirdBackupPayload(
            includesCredentials = true,
            sources = listOf(
                BackupSourceEntry(
                    id = "src-501",
                    name = "Overflow Source",
                    secrets = SourceSecrets(playlistUrl = "https://example.com/overflow.m3u"),
                ),
            ),
            favoriteChannelIds = listOf("ch-overflow"),
            followedProgrammes = incomingRules,
        )

        runIsolatedStoreTest(prefs = prefs) { store, db, _, storePrefs, secrets, _ ->
            val ex = assertFailsWith<SyncHouseholdLimitExceededException> {
                store.importDecodedBackup(payload, allowPlaintextCredentials = true)
            }
            assertEquals("followedProgrammes", ex.collectionName)
            assertEquals(501, ex.activeCount)
            assertEquals(UxPreferencesStore.MAX_FOLLOWED_PROGRAMMES, ex.maxAllowed)

            // Zero Room, secret, or preference mutations!
            assertTrue(db.playlistSourceDao().getAll().isEmpty())
            assertTrue(db.favoriteDao().getAllAcrossProfiles().isEmpty())
            assertEquals("", secrets.getSecrets("src-501").playlistUrl)
            assertEquals(250, UxPreferencesStore.readFollowedProgrammes(storePrefs).size)
        }
    }

    @Test
    fun s02_backupRestorePreflightRejects5001WatchlistOverflowWithZeroMutations() {
        val prefs = InMemoryPreferencesStore()
        val localItems = (1..2_500).map { idx ->
            VodWatchlistItem(
                profileId = UserProfileEntity.DEFAULT_ID,
                itemKey = "plex:local-$idx",
                itemKind = "plex_movie",
                itemId = "local-$idx",
                sourceId = "plex",
                title = "Local Movie $idx",
                addedAtEpochMs = idx.toLong(),
                updatedAtEpochMs = idx.toLong(),
            )
        }
        UxPreferencesStore.replaceVodWatchlistAll(prefs, localItems)

        val incomingItems = (1..2_501).map { idx ->
            VodWatchlistItem(
                profileId = UserProfileEntity.DEFAULT_ID,
                itemKey = "plex:remote-$idx",
                itemKind = "plex_movie",
                itemId = "remote-$idx",
                sourceId = "plex",
                title = "Remote Movie $idx",
                addedAtEpochMs = 10_000L + idx,
                updatedAtEpochMs = 10_000L + idx,
            )
        }
        val payload = DialbirdBackupPayload(
            includesCredentials = true,
            sources = listOf(
                BackupSourceEntry(
                    id = "src-5001",
                    name = "Overflow Watchlist Source",
                    secrets = SourceSecrets(playlistUrl = "https://example.com/watchlist.m3u"),
                ),
            ),
            favoriteChannelIds = listOf("ch-wl-overflow"),
            vodWatchlist = incomingItems,
        )

        runIsolatedStoreTest(prefs = prefs) { store, db, _, storePrefs, secrets, _ ->
            val ex = assertFailsWith<SyncHouseholdLimitExceededException> {
                store.importDecodedBackup(payload, allowPlaintextCredentials = true)
            }
            assertEquals("vodWatchlist", ex.collectionName)
            assertEquals(5_001, ex.activeCount)
            assertEquals(UxPreferencesStore.MAX_VOD_WATCHLIST_ITEMS, ex.maxAllowed)

            // Zero Room, secret, or preference mutations!
            assertTrue(db.playlistSourceDao().getAll().isEmpty())
            assertTrue(db.favoriteDao().getAllAcrossProfiles().isEmpty())
            assertEquals("", secrets.getSecrets("src-5001").playlistUrl)
            assertEquals(2_500, UxPreferencesStore.readVodWatchlist(storePrefs).size)
        }
    }
}
