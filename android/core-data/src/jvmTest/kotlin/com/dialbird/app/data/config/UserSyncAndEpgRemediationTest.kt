package com.dialbird.app.data.config

import com.dialbird.app.closeForTest
import com.dialbird.app.data.db.ChannelPrefEntity
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.EpgProgramEntity
import com.dialbird.app.data.db.FavoriteChannelEntity
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.db.UserProfileEntity
import com.dialbird.app.data.db.VodDownloadEntity
import com.dialbird.app.data.ingest.ChannelIdRemapper
import com.dialbird.app.data.ingest.EpgSyncCoordinator
import com.dialbird.app.data.ingest.ExtraEpgInput
import com.dialbird.app.data.ingest.HttpRawResponse
import com.dialbird.app.data.ingest.IptvHttpClient
import com.dialbird.app.data.ingest.SyncRepository
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Path.Companion.toPath
import okio.fakefilesystem.FakeFileSystem
import java.io.EOFException
import java.io.IOException
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class UserSyncAndEpgRemediationTest {
    @AfterTest
    fun tearDown() {
        StreamUrlResolver.resetConfiguredSecretsForTest()
    }

    @Test
    fun syncPurgesOnlyAcceptedDeletionsWithDownloadRowsAvailableToTheTransferManager() = runBlocking {
        val db = DialbirdDatabase.buildJvmInMemoryDatabase()
        try {
            val purged = mutableListOf<String>()
            val repo = UserSyncRepository(
                db, InMemoryPreferencesStore(), InMemorySecretStore(),
                purgeProfileDownloads = { id ->
                    assertEquals(listOf("dl-$id"), db.vodDownloadDao().getForProfile(id).map { it.downloadId })
                    purged += id
                    db.vodDownloadDao().deleteForProfile(id)
                },
            )
            for (id in listOf("child", "adult")) {
                db.userProfileDao().upsert(UserProfileEntity(id = id, name = id, isKidsProfile = id == "child"))
                db.vodDownloadDao().upsert(
                    VodDownloadEntity(
                        downloadId = "dl-$id", profileId = id, sourceId = "playlist", itemKind = "movie",
                        itemId = "m", title = "Test", streamRef = "ref", localPath = "/media/$id.mp4",
                        status = VodDownloadEntity.STATUS_PAUSED,
                    ),
                )
            }
            val incoming = UserSyncPayload(
                exportedAtEpochMs = 10_000L, deviceId = "dev-b",
                profiles = listOf("adult", "child").map {
                    SyncedProfile(id = it, name = "", updatedAtEpochMs = 10_000L, deleted = true)
                },
            )
            repo.applyMergedPayload(incoming)
            assertEquals(listOf("adult"), purged)
            assertEquals(listOf("child"), db.vodDownloadDao().getAll().map { it.profileId })
        } finally {
            db.close()
        }
    }

    @Test
    fun userSyncP141FixesEvictionClobberClampingSidecarDeletionErrorRedactionAndWeakEtag() = runBlocking {
        val db = DialbirdDatabase.buildJvmInMemoryDatabase()
        val prefs = InMemoryPreferencesStore()
        val secrets = InMemorySecretStore()
        val deletedFiles = mutableListOf<String>()
        try {
            // 1) Missing/evicted channelPrefUpdatedAt defaults to 1L (never exportedAtMs), and orphan deletes emit no phantom tombstone.
            db.channelPrefDao().upsert(ChannelPrefEntity(channelId = "ch-ancient", customTitle = "Old Title"))
            val repo = UserSyncRepository(
                db = db,
                prefs = prefs,
                secretProvider = secrets,
                nowMs = { 9_000_000L },
                deleteDownloadFile = { path -> deletedFiles.add(path); true },
            )
            val exported = repo.exportLocalPayload(deviceId = "dev-a", exportedAtMs = 9_000_000L)
            assertEquals(1L, exported.channelPrefs.single { it.channelId == "ch-ancient" }.updatedAtEpochMs)

            // Recording an update then removing the DB row (e.g. orphan prune) must NOT emit a deleted=true tombstone.
            repo.recordChannelPrefUpdated("ch-orphan", 5_000L)
            val exportedWithoutOrphan = repo.exportLocalPayload(deviceId = "dev-a", exportedAtMs = 9_000_000L)
            assertFalse(exportedWithoutOrphan.channelPrefs.any { it.channelId == "ch-orphan" && it.deleted })

            // Explicit recordChannelPrefDeleted DOES emit deleted=true.
            repo.recordChannelPrefDeleted("ch-explicit-del", 6_000L)
            val exportedWithExplicitDel = repo.exportLocalPayload(deviceId = "dev-a", exportedAtMs = 9_000_000L)
            assertTrue(exportedWithExplicitDel.channelPrefs.any { it.channelId == "ch-explicit-del" && it.deleted })

            // 2) SyncedChannelPref clamps bounds, blocks self-loop backupChannelId, and preserves -100 explicit 100% sentinel (#140).
            //    Profile deletion cleans up both localPath AND local subtitle sidecars (preserving files shared with surviving profiles).
            db.userProfileDao().upsert(UserProfileEntity(id = "default", name = "Default"))
            db.userProfileDao().upsert(UserProfileEntity(id = "p-del", name = "Temp"))
            db.vodDownloadDao().upsert(
                VodDownloadEntity(
                    downloadId = "dl-del",
                    profileId = "p-del",
                    sourceId = "s1",
                    itemKind = "movie",
                    itemId = "m1",
                    title = "Movie",
                    posterUrl = "/local/posters/m1.jpg",
                    streamRef = "ref",
                    localPath = "/local/videos/m1.mp4",
                    status = VodDownloadEntity.STATUS_COMPLETED,
                    subtitleSidecarsJson = """[{"streamId":1,"codec":"srt","url":"/local/subs/m1.en.srt"},{"streamId":2,"codec":"srt","url":"https://remote.example.invalid/sub.srt"}]""",
                ),
            )
            val shared = VodDownloadEntity(
                downloadId = "shared-del", profileId = "p-del", sourceId = "s1", itemKind = "movie",
                itemId = "m2", title = "Shared", streamRef = "ref", localPath = "/local/videos/shared.mp4",
                posterUrl = "/local/posters/shared.jpg", status = VodDownloadEntity.STATUS_COMPLETED,
                subtitleSidecarsJson = """[{"streamId":3,"codec":"srt","url":"/local/subs/shared.srt"}]""",
            )
            db.vodDownloadDao().upsert(shared)
            db.vodDownloadDao().upsert(shared.copy(downloadId = "shared-kept", profileId = "default"))
            val incoming = UserSyncPayload(
                exportedAtEpochMs = 10_000_000L,
                deviceId = "dev-b",
                profiles = listOf(SyncedProfile(id = "p-del", name = "", updatedAtEpochMs = 10_000_000L, deleted = true)),
                channelPrefs = listOf(
                    SyncedChannelPref(
                        channelId = "ch-clamp",
                        epgOffsetMinutes = 99_999,
                        audioOffsetMs = -99_999,
                        customTitle = "A".repeat(120),
                        customGroup = "B".repeat(100),
                        backupChannelId = "ch-clamp",
                        preferredEngine = "",
                        audioGainPercent = -100,
                        updatedAtEpochMs = 10_000_000L,
                    ),
                ),
            )
            repo.applyMergedPayload(incoming)
            val clamped = assertNotNull(db.channelPrefDao().getById("ch-clamp"))
            assertEquals(720, clamped.epgOffsetMinutes)
            assertEquals(-1000, clamped.audioOffsetMs)
            assertEquals(80, clamped.customTitle?.length)
            assertEquals(60, clamped.customGroup?.length)
            assertNull(clamped.backupChannelId)
            assertEquals("AUTO", clamped.preferredEngine)
            assertEquals(-100, clamped.audioGainPercent)
            for (suffix in listOf("", ".part", ".ckpt", ".ckpt.tmp")) {
                assertTrue("/local/videos/m1.mp4$suffix" in deletedFiles)
            }
            assertEquals(listOf("shared-kept"), db.vodDownloadDao().getAll().map { it.downloadId })
            assertFalse(deletedFiles.any { "shared" in it }, "Shared media, partials, poster and subtitle must survive")
            assertTrue("/local/posters/m1.jpg" in deletedFiles)
            assertTrue("/local/subs/m1.en.srt" in deletedFiles)
            assertFalse("https://remote.example.invalid/sub.srt" in deletedFiles)

            // 3) Weak ETag + Last-Modified sends If-Unmodified-Since; syncNow serializes concurrent callers & redacts all secrets on failure.
            val seenIfUnmodifiedSince = mutableListOf<String?>()
            var maxConcurrentOps = 0
            var activeOps = 0
            val opLock = Mutex()
            val cfg = UserSyncConfig(
                enabled = true,
                backend = UserSyncBackend.WEBDAV,
                webDavBaseUrl = "https://dav.example.invalid/sync",
                webDavUsername = "davuser",
                webDavPassword = "dav pass@123",
                syncPassphrase = "my-sync-passphrase",
            )
            var storedBlob: String? = null
            val transport = WebDavSyncTransport(
                rawExecutor = { spec ->
                    opLock.withLock {
                        activeOps++
                        if (activeOps > maxConcurrentOps) maxConcurrentOps = activeOps
                    }
                    try {
                        delay(25)
                        when (spec.method) {
                            "GET" -> if (storedBlob == null) {
                                HttpRawResponse(404, spec.url, ByteArray(0), "")
                            } else {
                                HttpRawResponse(
                                    code = 200,
                                    finalUrl = spec.url,
                                    bodyBytes = storedBlob!!.encodeToByteArray(),
                                    bodyText = storedBlob!!,
                                    headers = mapOf(
                                        "ETag" to listOf("W/\"weak-1\""),
                                        "Last-Modified" to listOf("Wed, 10 Dec 2026 12:00:00 GMT"),
                                    ),
                                )
                            }
                            "PUT" -> {
                                seenIfUnmodifiedSince.add(spec.headers["If-Unmodified-Since"])
                                storedBlob = spec.rawBody!!.decodeToString()
                                HttpRawResponse(200, spec.url, ByteArray(0), "")
                            }
                            else -> HttpRawResponse(201, spec.url, ByteArray(0), "")
                        }
                    } finally {
                        opLock.withLock { activeOps-- }
                    }
                },
            )
            val syncRepo = UserSyncRepository(db, prefs, secrets, webDavTransport = transport, nowMs = { 12_000_000L })
            val results = listOf(
                async { syncRepo.syncNow(configOverride = cfg, deviceId = "d1") },
                async { syncRepo.syncNow(configOverride = cfg, deviceId = "d2") },
            ).awaitAll()
            assertTrue(results.all { it is UserSyncResult.Success })
            assertEquals(1, maxConcurrentOps, "syncNow() must serialize concurrent callers via syncMutex")
            assertEquals("Wed, 10 Dec 2026 12:00:00 GMT", seenIfUnmodifiedSince.last())

            // Error redaction scrubs webDavBaseUrl, webDavUsername, encoded password, and syncPassphrase.
            val failTransport = WebDavSyncTransport(
                rawExecutor = {
                    throw IOException("Failed https://davuser:dav%20pass@123@dav.example.invalid/sync with pass my-sync-passphrase")
                },
            )
            val failRepo = UserSyncRepository(db, prefs, secrets, webDavTransport = failTransport)
            val failed = failRepo.syncNow(configOverride = cfg) as UserSyncResult.Failed
            assertFalse("davuser" in failed.reason, failed.reason)
            assertFalse("dav%20pass" in failed.reason, failed.reason)
            assertFalse("my-sync-passphrase" in failed.reason, failed.reason)
        } finally {
            db.close()
        }

        // 4) UxPreferencesStore clock-skew tombstone advancement & corrupt JSON preservation (P1-41, P2-29).
        val uxPrefs = InMemoryPreferencesStore()
        val futureItem = VodWatchlistItem(
            itemKey = "m:1",
            itemKind = "movie",
            itemId = "1",
            title = "Future Peer",
            updatedAtEpochMs = 5_000_000L,
        )
        UxPreferencesStore.toggleVodWatchlistItem(uxPrefs, UserProfileEntity.DEFAULT_ID, futureItem, "m:1", nowMs = 5_000_000L)
        UxPreferencesStore.toggleVodWatchlistItem(uxPrefs, UserProfileEntity.DEFAULT_ID, futureItem, "m:1", nowMs = 4_000_000L)
        val wlTombstone = UxPreferencesStore.readVodWatchlist(uxPrefs, includeDeleted = true).single()
        assertTrue(wlTombstone.deleted)
        assertEquals(5_000_001L, wlTombstone.updatedAtEpochMs)

        UxPreferencesStore.toggleFollowedProgramme(
            uxPrefs,
            UserProfileEntity.DEFAULT_ID,
            titleQuery = "News",
            channelId = null,
            createRule = { FollowedProgrammeRule(id = "r1", titleQuery = "News", updatedAtEpochMs = 8_000_000L) },
            nowMs = 8_000_000L,
        )
        UxPreferencesStore.removeFollowedProgramme(uxPrefs, UserProfileEntity.DEFAULT_ID, "r1", nowMs = 7_000_000L)
        val fpTombstone = UxPreferencesStore.readFollowedProgrammes(uxPrefs, includeDeleted = true).single()
        assertTrue(fpTombstone.deleted)
        assertEquals(8_000_001L, fpTombstone.updatedAtEpochMs)

        // Corrupt JSON is NOT overwritten by a watchlist edit.
        uxPrefs.edit(commit = true) { putString(UxPreferenceKeys.KEY_VOD_WATCHLIST_JSON, "{corrupt-watchlist") }
        UxPreferencesStore.toggleVodWatchlistItem(
            uxPrefs,
            UserProfileEntity.DEFAULT_ID,
            VodWatchlistItem(itemKey = "m:2", itemKind = "movie", itemId = "2", title = "New"),
            effectiveKey = "m:2",
        )
        assertEquals("{corrupt-watchlist", uxPrefs.getString(UxPreferenceKeys.KEY_VOD_WATCHLIST_JSON))
    }

    @Test
    fun channelIdRemapperChainSwapDeleteSourceSecretPurgeAndExtraEpgMergedCountP145P201() = runBlocking {
        val db = DialbirdDatabase.buildJvmInMemoryDatabase()
        val secrets = InMemorySecretStore()
        try {
            // 1) Chain-swap old1 -> old2, old2 -> new3 preserves BOTH prefs without losing old1 or creating self-loop backup.
            db.channelPrefDao().upsertAll(
                listOf(
                    ChannelPrefEntity(channelId = "old1", customTitle = "Pref One", backupChannelId = "old1"),
                    ChannelPrefEntity(channelId = "old2", customTitle = "Pref Two", backupChannelId = "old1"),
                ),
            )
            ChannelIdRemapper.remapChannelIdsLocked(db, mapOf("old1" to "old2", "old2" to "new3"))
            assertNull(db.channelPrefDao().getById("old1"))
            val atOld2 = assertNotNull(db.channelPrefDao().getById("old2"))
            val atNew3 = assertNotNull(db.channelPrefDao().getById("new3"))
            assertEquals("Pref One", atOld2.customTitle)
            assertNull(atOld2.backupChannelId, "Self-loop backupChannelId must be cleared")
            assertEquals("Pref Two", atNew3.customTitle)
            assertEquals("old2", atNew3.backupChannelId)

            // 2) deleteSource purges secrets from StreamUrlResolver in-memory active secret set immediately.
            db.playlistSourceDao().upsert(PlaylistSourceEntity("s-del", "Del", "M3U_PLAYLIST", "CURATED_PASSTHROUGH"))
            secrets.setSecrets("s-del", SourceSecrets(playlistUrl = "https://del.example.invalid/list.m3u?token=unique-del-secret-999"))
            StreamUrlResolver.updateActiveConfiguredSecrets(allSecrets = secrets.allSecrets().values)
            assertTrue("unique-del-secret-999" in StreamUrlResolver.activeConfiguredSecrets())
            val repo = SyncRepository(db, secrets)
            repo.deleteSource("s-del")
            assertFalse("unique-del-secret-999" in StreamUrlResolver.activeConfiguredSecrets())

            // 3) syncExtraEpgSources retries transient EOFException and returns merged row count (P1-45, P2-01).
            db.playlistSourceDao().upsert(PlaylistSourceEntity("s-live", "Live", "M3U_PLAYLIST", "CURATED_PASSTHROUGH"))
            db.channelDao().insertBatch(
                listOf(
                    com.dialbird.app.data.db.ChannelEntity(
                        channelId = "ch-live",
                        sourceId = "s-live",
                        streamRef = "https://cdn.example.invalid/live.ts",
                        tvgId = "espn.us",
                        tvgIdLower = "espn.us",
                        title = "ESPN",
                        visibility = "visible",
                    ),
                ),
            )
            val nowSec = kotlin.time.Clock.System.now().epochSeconds
            fun fmtXmltv(sec: Long): String {
                val z = java.time.Instant.ofEpochSecond(sec).atZone(java.time.ZoneOffset.UTC)
                return "%04d%02d%02d%02d%02d%02d +0000".format(z.year, z.monthValue, z.dayOfMonth, z.hour, z.minute, z.second)
            }
            val extraUrl = "https://epg.example.invalid/extra.xml"
            val extraFeedKey = com.dialbird.app.data.ingest.GuideFeedKeys.forSource("extra-1", listOf(extraUrl)).getValue(extraUrl)
            // Seed an earlier catch-up programme for extra-1 that survives outside the fresh feed horizon.
            db.epgProgramDao().insertBatch(
                listOf(
                    EpgProgramEntity(
                        sourceId = "extra-1",
                        tvgIdLower = "espn.us",
                        startEpochSec = nowSec - 10_000L,
                        endEpochSec = nowSec - 7_200L,
                        feedKey = extraFeedKey,
                        title = "Earlier Preserved Show",
                    ),
                ),
            )
            var extraAttempts = 0
            val extraOkClient = OkHttpClient.Builder()
                .addInterceptor { chain ->
                    extraAttempts++
                    if (extraAttempts == 1) throw EOFException("unexpected end of stream")
                    val xml = """
                        <tv>
                          <channel id="espn.us"><display-name>ESPN</display-name></channel>
                          <programme start="${fmtXmltv(nowSec + 600L)}" stop="${fmtXmltv(nowSec + 4_200L)}" channel="espn.us">
                            <title>Fresh Show</title>
                          </programme>
                        </tv>
                    """.trimIndent()
                    Response.Builder()
                        .request(chain.request())
                        .protocol(Protocol.HTTP_1_1)
                        .code(200)
                        .message("OK")
                        .body(xml.toResponseBody("application/xml".toMediaType()))
                        .build()
                }
                .build()
            try {
                val extraClient = IptvHttpClient(extraOkClient)
                val extraRepo = SyncRepository(db, secrets, httpClient = extraClient)
                db.extraEpgSourceDao().upsert(com.dialbird.app.data.db.ExtraEpgSourceEntity(id = "extra-1", name = "Extra", epgUrl = extraUrl, enabled = true))
                val extraResults = extraRepo.syncExtraEpgSources(listOf(ExtraEpgInput("extra-1", "Extra", extraUrl)))
                assertEquals(1, extraResults.size)
                assertNull(extraResults.single().error)
                assertTrue(extraAttempts >= 2, "Expected transient retry in syncExtraEpgSources")
                // Merged total = 2 (Earlier Preserved Show + Fresh Show), not just delta 1!
                assertEquals(2, extraResults.single().programCount)
            } finally {
                extraOkClient.closeForTest()
            }

            // P2-21: Streaming computeEpgScope is deterministic.
            val sA = EpgSyncCoordinator.computeEpgScope(extraUrl, 1L, 3, setOf("b", "a"), mapOf("k" to "v"))
            val sB = EpgSyncCoordinator.computeEpgScope(extraUrl, 1L, 3, setOf("a", "b"), mapOf("k" to "v"))
            assertEquals(sA, sB)
        } finally {
            db.close()
        }
    }

    @Test
    fun lanPlaylistEditorHandlerP145SharesSemaphoreCancelsChildJobCleanlyAndCatchesErrors() = runBlocking {
        val lock = Mutex()
        var active = 0
        var maxActive = 0
        val peakReached = CompletableDeferred<Unit>()
        val runner = object : EditorProbeRunner {
            override suspend fun probeTarget(target: EditorProbeTarget, timeoutMs: Long): EditorProbeResult {
                val current = lock.withLock {
                    active++
                    if (active > maxActive) maxActive = active
                    active
                }
                if (current >= LanPlaylistEditorHandler.PROBE_CONCURRENCY) {
                    peakReached.complete(Unit)
                }
                return try {
                    withTimeout(2_000L) { peakReached.await() }
                    EditorProbeResult(channelId = target.channelId, ok = true, statusCode = 200)
                } finally {
                    lock.withLock { active-- }
                }
            }

            override fun cancelAll() = Unit
        }
        val handler = LanPlaylistEditorHandler(
            isParentalRestricted = { false },
            loadCatalogSnapshot = { EditorCatalogPayload(channels = emptyList(), groups = emptyList(), extraEpgs = emptyList()) },
            applyChannelEdits = { EditorApplyResult(ok = true) },
            applyGroupEdits = { EditorApplyResult(ok = true) },
            addExtraEpg = { _, _ -> "ok" },
            toggleExtraEpg = { throw IllegalStateException("db error") },
            removeExtraEpg = { throw IllegalStateException("db error") },
            triggerEpgSync = { throw IllegalStateException("sync error") },
            resolveProbeTargets = { ids ->
                ids.associateWith { id -> EditorProbeTarget(id, "https://stream.example.invalid/$id.ts") }
            },
            probeRunner = runner,
        )

        // Uncaught exceptions in toggle/remove/sync return structured 500 JSON instead of crashing.
        assertEquals(500, handler.handleEpgAction("""{"action":"toggle","id":"e1"}""").first)
        assertEquals(500, handler.handleEpgAction("""{"action":"remove","id":"e1"}""").first)
        assertEquals(500, handler.handleEpgAction("""{"action":"sync"}""").first)

        // Shared probeSemaphore caps concurrent handleProbe requests at PROBE_CONCURRENCY (5).
        val req1 = """{"channelIds":["c1","c2","c3","c4","c5"]}"""
        val req2 = """{"channelIds":["c6","c7","c8","c9","c10"]}"""
        val (r1, r2) = listOf(
            async { handler.handleProbe(req1) },
            async { handler.handleProbe(req2) },
        ).awaitAll()
        assertEquals(200, r1.first)
        assertEquals(200, r2.first)
        assertTrue(maxActive > 1, "Expected concurrent probes (> 1), saw $maxActive")
        assertTrue(maxActive <= LanPlaylistEditorHandler.PROBE_CONCURRENCY, "Expected <= 5 concurrent probes, saw $maxActive")

        // cancelAllProbes() cancels the child probe job and returns HTTP 200 ok=false WITHOUT cancelling caller coroutine.
        val slowStarted = CompletableDeferred<Unit>()
        val slowHandler = LanPlaylistEditorHandler(
            isParentalRestricted = { false },
            loadCatalogSnapshot = { EditorCatalogPayload(channels = emptyList(), groups = emptyList(), extraEpgs = emptyList()) },
            applyChannelEdits = { EditorApplyResult(ok = true) },
            applyGroupEdits = { EditorApplyResult(ok = true) },
            addExtraEpg = { _, _ -> "ok" },
            toggleExtraEpg = {},
            removeExtraEpg = {},
            triggerEpgSync = { "ok" },
            resolveProbeTargets = { ids ->
                slowStarted.complete(Unit)
                delay(5_000)
                ids.associateWith { id -> EditorProbeTarget(id, "https://stream.example.invalid/$id.ts") }
            },
            probeRunner = runner,
        )
        val probeDeferred = async { slowHandler.handleProbe("""{"channelIds":["c1"]}""") }
        slowStarted.await()
        slowHandler.cancelAllProbes()
        val (cancelCode, cancelBody) = probeDeferred.await()
        assertEquals(200, cancelCode)
        assertTrue("\"ok\":false" in cancelBody, cancelBody)
    }

    @Test
    fun configBackupP228AndLanTvCloneAndStartupCatalogCacheP229() {
        // 1) All 11 new BackupPlaybackSettings fields (#137), -100 audioGain sentinel (#140), trimmed IDs, AAD tamper check.
        val settings = BackupPlaybackSettings(
            audioGainPercent = 140,
            playbackEnginePreference = "COMPATIBILITY",
            doviProfile7Mode = "PASSTHROUGH",
            pgsHdrBrightnessPercent = 85,
            useLibassForAss = false,
            forceTrueHdPassthrough = true,
            plexAudioPassthroughCodecs = listOf("ac3", "eac3"),
            plexSubtitlePolicy = "BURN_WHEN_NEEDED",
            introDbEnabled = true,
            parentalIdleRelockMinutes = 15,
            tvGuideGridMode = true,
        )
        val plain = ConfigBackupCodec.exportJson(
            sources = emptyList(),
            secretProvider = InMemorySecretStore(),
            favoriteIds = listOf("ch1", "ch1", "ch2"),
            groupPrefs = emptyList(),
            channelPrefs = listOf(ChannelPrefEntity(channelId = "ch1", audioGainPercent = -100)),
            myTeams = emptyList(),
            settings = settings,
            includeCredentials = false,
            plexConfig = PlexConfig(
                enabled = true,
                accountToken = "tok-secret",
                lanBaseUrls = listOf("http://192.168.1.50:32400", "https://plex.example.invalid/token/AbCdEf1234567890XyZ"),
            ),
        )
        val decoded = ConfigBackupCodec.decodeJson(plain, allowPlaintextCredentials = false)
        assertEquals(140, decoded.settings.audioGainPercent)
        assertEquals("COMPATIBILITY", decoded.settings.playbackEnginePreference)
        assertEquals(listOf("ac3", "eac3"), decoded.settings.plexAudioPassthroughCodecs)
        assertEquals(15, decoded.settings.parentalIdleRelockMinutes)
        assertEquals(true, decoded.settings.tvGuideGridMode)
        assertEquals(-100, decoded.channelPrefs.single().toEntity().audioGainPercent)
        assertEquals(listOf("ch1", "ch2"), decoded.resolvedFavoriteEntities().map { it.channelId })
        assertEquals(listOf("http://192.168.1.50:32400"), decoded.plexConfig?.lanBaseUrls)

        // Trimmed IDs catch whitespace-padded duplicates & source/extraEpg collisions.
        val dupIdsJson = """
            {
              "app":"Dialbird","schemaVersion":8,"exportedAtEpochSec":1700000000,"includesCredentials":false,
              "sources":[{"id":"src1","name":"A"},{"id":" src1 ","name":"B"}],
              "favoriteChannelIds":[],"settings":{}
            }
        """.trimIndent()
        val dupErr = assertFailsWith<BackupValidationException> { ConfigBackupCodec.decodeJson(dupIdsJson) }
        assertEquals(BackupValidationError.INVALID_SOURCE_ID, dupErr.code)

        // v7 AES-GCM AAD detects envelope metadata tampering; containsSensitiveSecrets catches sneaky extra keys & streamStorageKey.
        val enc = ConfigBackupCodec.encryptBackupJson(plain, "strong-passphrase")
        assertTrue("\"envelopeVersion\":7" in enc)
        assertEquals(plain, ConfigBackupCodec.decryptBackupJson(enc, "strong-passphrase"))
        val tamperedApp = enc.replace("\"Dialbird\"", "\"Tampered\"")
        assertFailsWith<InvalidBackupPassphraseException> { ConfigBackupCodec.decryptBackupJson(tamperedApp, "strong-passphrase") }

        val sneakyEnvelope = enc.dropLast(1) + ""","streamStorageKey":"secret-key-value"}"""
        assertTrue(ConfigBackupCodec.containsSensitiveSecrets(sneakyEnvelope))
        assertTrue(ConfigBackupCodec.containsSensitiveSecrets("""{"streamStorageKey":"abc123"}"""))

        // 2) LanTvCloneClient requires exact 64-hex SHA-256 fingerprint (rejects 32-hex prefix).
        val hex32 = "0123456789ABCDEF0123456789ABCDEF"
        val hex64 = hex32 + hex32
        assertEquals("", LanTvCloneClient.formatVisualVerificationCode(hex32))
        assertEquals(24, LanTvCloneClient.formatVisualVerificationCode(hex64).length)

        // 3) StartupCatalogCache handles parent == null relative target path cleanly.
        val fs = FakeFileSystem()
        val snap = StartupCatalogSnapshot(
            version = StartupCatalogCache.CURRENT_VERSION,
            savedAtEpochSec = 1_700_000_000L,
            totalVisibleCount = 0,
            sources = emptyList(),
            buckets = emptyList(),
            channels = emptyList(),
        )
        val (saved, stats) = StartupCatalogCache.saveWithStatsPath(
            enabled = true,
            parentalEnabled = false,
            target = "startup_catalog_v1.json".toPath(),
            snapshot = snap,
            fs = fs,
        )
        assertTrue(saved)
        assertTrue(stats.exists)
        assertNotNull(StartupCatalogCache.readPath(true, false, "startup_catalog_v1.json".toPath(), fs))
    }

    @Test
    fun undeletableProfileMediaDoesNotStopTheRestOfTheSyncAndIsRetried() = runBlocking {
        val db = DialbirdDatabase.buildJvmInMemoryDatabase()
        try {
            val attempts = mutableListOf<String>()
            val prefs = InMemoryPreferencesStore()
            val repo = UserSyncRepository(
                db, prefs, InMemorySecretStore(),
                nowMs = { 20_000L },
                purgeProfileDownloads = { id ->
                    attempts += id
                    check(id != "locked") { "File in use" }
                },
            )
            for (id in listOf("locked", "free")) db.userProfileDao().upsert(UserProfileEntity(id = id, name = id))
            val incoming = UserSyncPayload(
                exportedAtEpochMs = 10_000L, deviceId = "dev-b",
                profiles = listOf("locked", "free").map {
                    SyncedProfile(id = it, name = "", updatedAtEpochMs = 10_000L, deleted = true)
                },
                uxSettings = SyncedUxSettings(rewindOnResumeSec = 7, updatedAtEpochMs = 10_000L),
                vodWatchlist = listOf(
                    VodWatchlistItem(itemKey = "plex:plex:1", itemKind = "plex", itemId = "1", sourceId = "plex", title = "Saved", updatedAtEpochMs = 10_000L),
                ),
                followedProgrammes = listOf(FollowedProgrammeRule(id = "rule", titleQuery = "News", updatedAtEpochMs = 10_000L)),
                enabledAppModules = EnabledAppModules(plex = true),
                enabledAppModulesUpdatedAtEpochMs = 10_000L,
            )
            repo.applyMergedPayload(incoming)
            assertEquals(listOf("locked", "free"), attempts)
            assertEquals(setOf("locked", "free"), repo.loadTombstones().profileTombstones.keys)
            assertEquals(7, UxPreferencesStore.readUxSettings(prefs).rewindOnResumeSec)
            assertEquals(listOf("Saved"), UxPreferencesStore.readVodWatchlist(prefs).map { it.title })
            assertEquals(listOf("rule"), UxPreferencesStore.readFollowedProgrammes(prefs).map { it.id })
            assertEquals(true, ModuleGatingPolicy.readPersistedModulesOrNull(prefs)?.plex)

            repo.applyMergedPayload(incoming)
            assertEquals(listOf("locked", "free", "locked", "free"), attempts)
        } finally {
            db.close()
        }
    }

    @Test
    fun bulkRemovalsStayDeletedAfterAnotherDeviceSyncs() = runBlocking {
        var now = 1_700_000_000_000L
        var remote: String? = null
        val transport = WebDavSyncTransport(
            rawExecutor = { spec ->
                if (spec.method == "PUT") {
                    remote = checkNotNull(spec.rawBody).decodeToString()
                    HttpRawResponse(204, spec.url, ByteArray(0))
                } else {
                    remote?.let { HttpRawResponse(200, spec.url, it.encodeToByteArray(), headers = mapOf("ETag" to listOf("\"fixture-version\""))) }
                        ?: HttpRawResponse(404, spec.url, ByteArray(0))
                }
            },
        )
        val config = UserSyncConfig(
            enabled = true, backend = UserSyncBackend.WEBDAV, webDavBaseUrl = "https://dav.example.com/sync",
            webDavUsername = "alice", webDavPassword = "fixture-password", syncPassphrase = "fixture-passphrase",
        )
        val dbA = DialbirdDatabase.buildJvmInMemoryDatabase()
        val dbB = DialbirdDatabase.buildJvmInMemoryDatabase()
        try {
            val a = UserSyncRepository(dbA, InMemoryPreferencesStore(), InMemorySecretStore(), transport, nowMs = { now })
            val b = UserSyncRepository(dbB, InMemoryPreferencesStore(), InMemorySecretStore(), transport, nowMs = { now })
            suspend fun UserSyncRepository.sync(): UserSyncPayload {
                now += 1_000L
                val result = syncNow(config, deviceId = if (this === a) "a" else "b")
                return assertIs<UserSyncResult.Success>(result, result.toString()).mergedPayload.also { now += 1_000L }
            }
            val favorites = (1..700).map { "fav-$it" }
            val prefs = (1..2_100).map { "pref-$it" }
            dbA.favoriteDao().upsertAll(favorites.map { FavoriteChannelEntity(channelId = it, addedEpochSec = 1L) })
            dbA.channelPrefDao().upsertAll(prefs.map { ChannelPrefEntity(channelId = it, hidden = true) })
            a.sync()
            b.sync()
            assertEquals(favorites.size, dbB.favoriteDao().getAllAcrossProfiles().size)
            assertEquals(prefs.size, dbB.channelPrefDao().getAll().size)

            dbA.favoriteDao().deleteAllProfiles()
            a.recordFavoriteChanges(UserProfileEntity.DEFAULT_ID, emptyList(), favorites)
            prefs.chunked(400).forEach { dbA.channelPrefDao().deleteByIds(it) }
            a.recordChannelPrefsDeleted(prefs)
            a.sync()
            b.sync()
            val last = a.sync()
            for (db in listOf(dbA, dbB)) {
                assertTrue(db.favoriteDao().getAllAcrossProfiles().isEmpty())
                assertTrue(db.channelPrefDao().getAll().isEmpty())
            }
            assertEquals(favorites.toSet(), last.favorites.filter { it.deleted }.map { it.channelId }.toSet())
            assertEquals(prefs.toSet(), last.channelPrefs.filter { it.deleted }.map { it.channelId }.toSet())
        } finally {
            dbA.close()
            dbB.close()
        }
    }

    @Test
    fun oversizedUploadPreservesUnsentDeletions() {
        val active = SyncedFavorite(channelId = "active", updatedAtEpochMs = 1L)
        val payload = UserSyncPayload(
            favorites = listOf(active) + (1..3_000).map {
                SyncedFavorite(channelId = "gone-$it", updatedAtEpochMs = 1_000L + it, deleted = true)
            },
        )
        fun decode(json: String) = UserSyncRepository.syncPayloadJson.decodeFromString<UserSyncPayload>(json)
        var attempts = 0
        assertFailsWith<BackupValidationException> {
            UserSyncRepository.encryptWithinSizeLimit(payload) { json ->
                attempts++
                assertEquals(payload.favorites, decode(json).favorites)
                throw BackupValidationException(BackupValidationError.TOO_LARGE, "Too large")
            }
        }
        assertEquals(1, attempts)
        assertFailsWith<BackupValidationException> {
            UserSyncRepository.encryptWithinSizeLimit(payload.copy(favorites = listOf(active))) {
                throw BackupValidationException(BackupValidationError.TOO_LARGE, "Too large")
            }
        }
    }
}
