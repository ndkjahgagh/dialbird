package com.dialbird.app.data

import com.dialbird.app.data.config.CustomSeedImporter
import com.dialbird.app.data.config.InMemoryPreferencesStore
import com.dialbird.app.data.config.InMemorySecretStore
import com.dialbird.app.data.config.PlatformTlsKeyStore
import com.dialbird.app.data.config.PlatformTlsKeyStoreRegistry
import com.dialbird.app.data.config.SourceSecretProvider
import com.dialbird.app.data.config.SourceSecrets
import com.dialbird.app.data.config.StoredTlsKeyMaterial
import com.dialbird.app.data.config.StreamFieldCipher
import com.dialbird.app.data.config.loadOrCreateTlsIdentity
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.ChannelPrefEntity
import com.dialbird.app.data.db.ClassificationMode
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.EpgProgramEntity
import com.dialbird.app.data.db.FavoriteChannelEntity
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.db.SourceType
import com.dialbird.app.data.ingest.ChannelIdRemapper
import com.dialbird.app.data.ingest.GuideHealthStore
import com.dialbird.app.data.ingest.IptvHttpClient
import com.dialbird.app.data.ingest.LocalDocumentOpener
import com.dialbird.app.data.ingest.SourceGroupFilter
import com.dialbird.app.data.ingest.SyncRepository
import com.dialbird.app.recording.Recording
import okio.Path.Companion.toPath
import com.dialbird.app.data.desktop.DesktopCredentialStore
import com.dialbird.app.data.windows.WindowsPlatformPaths
import com.sun.jna.Platform
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import okhttp3.Dns
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import okio.BufferedSource
import okio.buffer
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.net.UnknownHostException
import java.nio.file.Files
import java.util.concurrent.Callable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.Assume.assumeTrue
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

private class InMemorySecretProvider : SourceSecretProvider {
    private val secrets = ConcurrentHashMap<String, SourceSecrets>()
    private val pending = ConcurrentHashMap.newKeySet<String>()

    override fun getSecrets(sourceId: String): SourceSecrets = secrets[sourceId] ?: SourceSecrets()
    override fun setSecrets(sourceId: String, secrets: SourceSecrets) {
        this.secrets[sourceId] = secrets
    }
    override fun deleteSecrets(sourceId: String) {
        secrets.remove(sourceId)
        pending.remove(sourceId)
    }
    override fun allSecrets(): Map<String, SourceSecrets> = secrets.toMap()
    override fun markPendingDeletion(id: String) {
        pending.add(id)
    }
    override fun pendingDeletions(): Set<String> = pending.toSet()
    override fun clearPendingDeletion(id: String) {
        pending.remove(id)
    }
}

class CoreDataRemediationJvmTest {

    @Test
    fun windowsPlatformPathsRejectsTraversalAndControlCharacters() {
        val tempDir = Files.createTempDirectory("dialbird-paths-").toFile()
        try {
            val paths = WindowsPlatformPaths.detect(overrideRootDir = tempDir)
            val valid = paths.dvrRecordingDir("rec_2026-12-04.part")
            assertEquals(File(paths.recordingsDir, "rec_2026-12-04.part").canonicalPath, valid.canonicalPath)

            for (bad in listOf("", "   ", ".", "..", "../escape", "..\\escape", "a/b", "a\\b", "rec\u0000bad", "rec\nbad")) {
                assertFailsWith<IllegalArgumentException>("Expected rejection for '$bad'") {
                    paths.dvrRecordingDir(bad)
                }
            }
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun windowsCredentialStorePreservesKeyOnBlankWriteAndAllowsExplicitRotation() {
        assumeTrue("Requires Windows DPAPI", Platform.isWindows())
        val tempDir = Files.createTempDirectory("dialbird-wincred-").toFile()
        try {
            val store = DesktopCredentialStore(File(tempDir, "secrets.dpapi.json"))
            val initialKey = StreamFieldCipher.newKey()
            store.setSecrets("src-1", SourceSecrets(playlistUrl = "https://example.com/a.m3u", streamStorageKey = initialKey))
            assertEquals(initialKey, store.getSecrets("src-1").streamStorageKey)

            // Blank streamStorageKey must NOT wipe an existing non-empty key.
            store.setSecrets("src-1", SourceSecrets(playlistUrl = "https://example.com/b.m3u", streamStorageKey = ""))
            val afterBlank = store.getSecrets("src-1")
            assertEquals("https://example.com/b.m3u", afterBlank.playlistUrl)
            assertEquals(initialKey, afterBlank.streamStorageKey)

            // Explicit non-blank rotation must update the key.
            val rotatedKey = StreamFieldCipher.newKey()
            store.setSecretsBatch(mapOf("src-1" to SourceSecrets(playlistUrl = "https://example.com/b.m3u", streamStorageKey = rotatedKey)))
            assertEquals(rotatedKey, store.getSecrets("src-1").streamStorageKey)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun pairingTlsColdInitIsThreadSafeAndReturnsSingleIdentity() {
        val saves = ConcurrentHashMap<String, StoredTlsKeyMaterial>()
        val store = object : PlatformTlsKeyStore {
            override fun load(alias: String): StoredTlsKeyMaterial? = saves[alias]
            override fun save(alias: String, material: StoredTlsKeyMaterial) {
                saves[alias] = material
            }
            override fun delete(alias: String) {
                saves.remove(alias)
            }
        }
        val alias = "test-concurrent-cold-init-${System.nanoTime()}"
        PlatformTlsKeyStoreRegistry.register(store)
        val pool = Executors.newFixedThreadPool(8)
        try {
            val startGate = CountDownLatch(1)
            val tasks = (1..8).map {
                Callable {
                    startGate.await(5, TimeUnit.SECONDS)
                    loadOrCreateTlsIdentity(alias = alias, rotateKey = false)
                }
            }
            val futures = tasks.map { pool.submit(it) }
            startGate.countDown()
            val results = futures.map { it.get(15, TimeUnit.SECONDS) }
            val expectedDer = results.first().certificateChain.first().encoded
            for (res in results) {
                assertTrue(expectedDer.contentEquals(res.certificateChain.first().encoded))
            }
        } finally {
            pool.shutdownNow()
            PlatformTlsKeyStoreRegistry.unregister(store)
        }
    }

    @Test
    fun privateLanRedirectHostPinningAllowsSameHostPortAndBlocksCrossHostPortAndPublicBounce() {
        fun ip(s: String): InetAddress = InetAddress.getByName(s)
        val fakeDns = object : Dns {
            override fun lookup(hostname: String): List<InetAddress> = when (hostname) {
                "192.168.1.50" -> listOf(ip("192.168.1.50"))
                "192.168.1.99" -> listOf(ip("192.168.1.99"))
                "lan-other.example.com" -> listOf(ip("10.0.0.5"))
                "public-bounce.example.com" -> listOf(ip("203.0.113.10"))
                else -> throw UnknownHostException(hostname)
            }
        }

        fun clientWithRedirectSequence(hops: Map<String, String>) =
            IptvHttpClient.createGuardedClient(
                upstreamDns = fakeDns,
                defaultAllowPrivateLan = true,
            ).newBuilder().addInterceptor { chain ->
                val req = chain.request()
                val key = "${req.url.host}:${req.url.port}${req.url.encodedPath}"
                val loc = hops[key]
                if (loc != null) {
                    Response.Builder()
                        .request(req)
                        .protocol(Protocol.HTTP_1_1)
                        .code(302)
                        .message("Found")
                        .header("Location", loc)
                        .body("".toResponseBody("text/plain".toMediaType()))
                        .build()
                } else {
                    Response.Builder()
                        .request(req)
                        .protocol(Protocol.HTTP_1_1)
                        .code(200)
                        .message("OK")
                        .body("ok".toResponseBody("text/plain".toMediaType()))
                        .build()
                }
            }.build()

        // 1. Same LAN host & port redirect is allowed.
        val sameHostClient = clientWithRedirectSequence(
            mapOf("192.168.1.50:8080/start" to "http://192.168.1.50:8080/final"),
        )
        sameHostClient.newCall(Request.Builder().url("http://192.168.1.50:8080/start").build()).execute().use { resp ->
            assertEquals(200, resp.code)
        }

        // 2. Different LAN host is blocked.
        val crossHostClient = clientWithRedirectSequence(
            mapOf("192.168.1.50:8080/start" to "http://192.168.1.99:8080/admin"),
        )
        val crossHostErr = assertFailsWith<IOException> {
            crossHostClient.newCall(Request.Builder().url("http://192.168.1.50:8080/start").build()).execute()
        }
        assertTrue(crossHostErr.message.orEmpty().contains("private-LAN", ignoreCase = true))

        // 3. Different port on same LAN host is blocked.
        val crossPortClient = clientWithRedirectSequence(
            mapOf("192.168.1.50:8080/start" to "http://192.168.1.50:9090/admin"),
        )
        assertFailsWith<IOException> {
            crossPortClient.newCall(Request.Builder().url("http://192.168.1.50:8080/start").build()).execute()
        }

        // 4. Bouncing through a public host back into LAN (even original host!) is blocked.
        val bounceClient = clientWithRedirectSequence(
            mapOf(
                "192.168.1.50:8080/start" to "https://public-bounce.example.com/hop",
                "public-bounce.example.com:443/hop" to "http://192.168.1.50:8080/secret",
            ),
        )
        val bounceErr = assertFailsWith<IOException> {
            bounceClient.newCall(Request.Builder().url("http://192.168.1.50:8080/start").build()).execute()
        }
        assertTrue(bounceErr.message.orEmpty().contains("bouncing", ignoreCase = true))
    }

    @Test
    fun coroutineCancellationAbortsBlockingOkHttpCalls() = runBlocking {
        val callStarted = CountDownLatch(1)
        val callCancelled = CountDownLatch(1)
        val blockingClient = IptvHttpClient.createGuardedClient(
            upstreamDns = object : Dns {
                override fun lookup(hostname: String): List<InetAddress> = listOf(InetAddress.getByName("203.0.113.20"))
            },
        ).newBuilder()
            .eventListener(
                object : okhttp3.EventListener() {
                    override fun canceled(call: okhttp3.Call) {
                        callCancelled.countDown()
                    }
                },
            )
            .addInterceptor { chain ->
                callStarted.countDown()
                callCancelled.await(5, TimeUnit.SECONDS)
                if (chain.call().isCanceled()) {
                    throw IOException("Canceled")
                }
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body("ok".toResponseBody("text/plain".toMediaType()))
                    .build()
            }
            .build()

        val httpClient = IptvHttpClient(blockingClient)
        val job = async(Dispatchers.Default) {
            httpClient.fetchTextAsync(url = "https://stream.example.com/test.txt")
        }
        assertTrue(callStarted.await(3, TimeUnit.SECONDS))
        delay(30)
        job.cancel()
        assertFailsWith<CancellationException> {
            job.await()
        }
        assertTrue(callCancelled.await(3, TimeUnit.SECONDS))
    }

    @Test
    fun daosSanitizeFtsQueriesAndSyncRepositoryBatchesAndGuardsEmptyGroupFilterWipe() = runBlocking {
        val tempDir = Files.createTempDirectory("dialbird-sync-test-").toFile()
        val db = DialbirdDatabase.buildJvmDatabase(tempDir.resolve("dialbird.db"))
        try {
            val playlistBody = buildString {
                appendLine("#EXTM3U")
                appendLine("#EXTINF:-1 tvg-id=\"espn.us\" group-title=\"Sports\",ESPN HD")
                appendLine("https://cdn.example.com/live/espn.ts")
                appendLine("#EXTINF:-1 tvg-id=\"uncat.1\" group-title=\"\",Local Public Access")
                appendLine("https://cdn.example.com/live/local.ts")
            }
            val opener = object : LocalDocumentOpener {
                override fun openBufferedSource(uriString: String): BufferedSource =
                    Buffer().writeUtf8(playlistBody)
            }
            val secrets = InMemorySecretProvider()
            secrets.setSecrets("src-m3u", SourceSecrets(playlistUrl = "content://local/test.m3u"))
            db.playlistSourceDao().upsert(
                PlaylistSourceEntity(
                    id = "src-m3u",
                    name = "Test M3U",
                    sourceType = SourceType.M3U_PLAYLIST.name,
                    classificationMode = ClassificationMode.CURATED_PASSTHROUGH.name,
                    maxConnections = 2,
                    includedGroupsJson = SourceGroupFilter.encodeAllowedGroups(listOf(SourceGroupFilter.UNGROUPED_LABEL, "Sports")),
                ),
            )

            val repo = SyncRepository(
                db = db,
                secretProvider = secrets,
                localDocumentOpener = opener,
            )
            val summary = repo.syncAllEnabledSources()
            assertEquals(1, summary.syncedSources)
            assertEquals(0, summary.failedSources)
            assertEquals(2, summary.totalVisibleChannels)

            // Verify FTS4 index was rebuilt and raw operator syntax does not crash DAOs.
            val visibleIds = db.channelDao().getBySource("src-m3u").map { it.channelId }.toSet()
            assertEquals(1, db.channelDao().searchAllVisibleFtsIds("espn*", visibleIds).size)
            assertEquals(0, db.channelDao().searchAllVisibleFtsIds("AND OR NOT", visibleIds).size)
            assertEquals(1, db.channelDao().searchAllVisibleFtsIds("\"espn\" (OR)", visibleIds).size)

            db.epgProgramDao().insertBatch(
                listOf(
                    EpgProgramEntity(
                        sourceId = "src-m3u",
                        tvgIdLower = "espn.us",
                        startEpochSec = 1000L,
                        endEpochSec = 5000L,
                        title = "Monday Night Football",
                    ),
                ),
            )
            suspend fun guideHits(query: String) = db.epgProgramDao()
                .searchWinningProgramsFtsPage(query, "src-m3u", listOf("espn.us"), minEndSec = 500L, afterId = 0L, pageSize = 10).size
            assertEquals(1, guideHits("monday* AND football*"))
            assertEquals(0, guideHits("NOT \"("))
            assertEquals(0, guideHits("title:football\""))
            assertEquals(0, db.epgProgramDao().searchProgramsForAutoDvrFts("NEAR/2 (", windowStartSec = 0L, windowEndSec = 9999L).size)

            // Now set a group filter matching 0 channels and verify guardEmptyCatalogOverwrite preserves the 2 channels!
            val existingSource = db.playlistSourceDao().getById("src-m3u")!!
            db.playlistSourceDao().upsert(
                existingSource.copy(
                    includedGroupsJson = SourceGroupFilter.encodeAllowedGroups(listOf("NonExistentGroup")),
                ),
            )
            val wipeAttempt = repo.syncAllEnabledSources()
            assertEquals(0, wipeAttempt.syncedSources)
            assertEquals(1, wipeAttempt.failedSources)
            assertEquals(2, db.channelDao().countForSource("src-m3u"))
            assertFalse(wipeAttempt.errorMessages.isEmpty())
        } finally {
            db.close()
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun h06_orphanPruneGuardSurvivesConsecutiveShortSyncsUsingDurableHealthyBaseline() = runBlocking {
        val tempDir = Files.createTempDirectory("dialbird-h06-test-").toFile()
        val db = DialbirdDatabase.buildJvmDatabase(tempDir.resolve("dialbird.db"))
        try {
            val fullPlaylist = buildString {
                appendLine("#EXTM3U")
                for (i in 1..20) {
                    appendLine("#EXTINF:-1 tvg-id=\"ch$i.us\" group-title=\"Sports\",Channel $i")
                    appendLine("https://cdn.example.com/live/ch$i.ts")
                }
            }
            val stubPlaylist = buildString {
                appendLine("#EXTM3U")
                appendLine("#EXTINF:-1 tvg-id=\"ch1.us\" group-title=\"Sports\",Channel 1")
                appendLine("https://cdn.example.com/live/ch1.ts")
            }
            var currentBody = fullPlaylist
            val opener = object : LocalDocumentOpener {
                override fun openBufferedSource(uriString: String): BufferedSource =
                    Buffer().writeUtf8(currentBody)
            }
            val secrets = InMemorySecretProvider()
            secrets.setSecrets("src-h06", SourceSecrets(playlistUrl = "content://local/h06.m3u"))
            db.playlistSourceDao().upsert(
                PlaylistSourceEntity(
                    id = "src-h06",
                    name = "H06 Provider",
                    sourceType = SourceType.M3U_PLAYLIST.name,
                    classificationMode = ClassificationMode.CURATED_PASSTHROUGH.name,
                    maxConnections = 2,
                ),
            )
            val healthStore = GuideHealthStore(storagePath = tempDir.resolve(GuideHealthStore.FILE_NAME).absolutePath.toPath())
            val repo = SyncRepository(
                db = db,
                secretProvider = secrets,
                localDocumentOpener = opener,
                guideHealthStore = healthStore,
            )

            // Sync 1: Healthy 20-channel catalog + user favorite & pref on Channel 20.
            assertEquals(20, repo.syncAllEnabledSources().totalVisibleChannels)
            assertEquals(20, healthStore.getLastHealthyChannelCount("src-h06"))
            val ch20 = db.channelDao().getBySource("src-h06").first { it.title == "Channel 20" }
            db.favoriteDao().upsert(FavoriteChannelEntity(profileId = "default", channelId = ch20.channelId, addedEpochSec = 100L))
            db.channelPrefDao().upsert(ChannelPrefEntity(channelId = ch20.channelId, customTitle = "My Ch 20"))

            // Sync 2 holds the short list back. Sync 3 agrees with it, so it is accepted without pruning saved data.
            currentBody = stubPlaylist
            assertEquals(1, repo.syncAllEnabledSources().failedSources)
            assertEquals(20, db.channelDao().countForSource("src-h06"))
            assertTrue(db.favoriteDao().getAllIdsAcrossProfiles().contains(ch20.channelId))
            assertEquals("My Ch 20", db.channelPrefDao().getById(ch20.channelId)?.customTitle)

            assertEquals(1, repo.syncAllEnabledSources().syncedSources)
            assertEquals(1, db.channelDao().countForSource("src-h06"))
            assertEquals(0, healthStore.snapshot()["src-h06"]?.heldReadCount)
            assertTrue(db.favoriteDao().getAllIdsAcrossProfiles().contains(ch20.channelId))
            assertEquals("My Ch 20", db.channelPrefDao().getById(ch20.channelId)?.customTitle)
            assertEquals(20, healthStore.getLastHealthyChannelCount("src-h06"))

            // Sync 4: Provider recovers -> favorite and pref still intact.
            currentBody = fullPlaylist
            assertEquals(20, repo.syncAllEnabledSources().totalVisibleChannels)
            assertTrue(db.favoriteDao().getAllIdsAcrossProfiles().contains(ch20.channelId))
            assertEquals("My Ch 20", db.channelPrefDao().getById(ch20.channelId)?.customTitle)
        } finally {
            db.close()
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun m50_customSeedReapplyPreservesUserDataForKeptSourceId() = runBlocking {
        val tempDir = Files.createTempDirectory("dialbird-m50-test-").toFile()
        val db = DialbirdDatabase.buildJvmDatabase(tempDir.resolve("dialbird.db"))
        try {
            val prefs = InMemoryPreferencesStore()
            val secretStore = InMemorySecretStore()
            val keptSecrets = SourceSecrets(playlistUrl = "https://seed.example/kept.m3u")
            val removedSecrets = SourceSecrets(playlistUrl = "https://seed.example/removed.m3u")

            val seed1 = CustomSeedImporter.CustomSeedPayload(
                seedId = "seed-v1",
                replaceExisting = true,
                entries = listOf(
                    CustomSeedImporter.SeedEntry(
                        entity = PlaylistSourceEntity(
                            id = "src-kept",
                            name = "Kept Source",
                            sourceType = SourceType.M3U_PLAYLIST.name,
                            classificationMode = ClassificationMode.CURATED_PASSTHROUGH.name,
                        ),
                        secrets = keptSecrets,
                    ),
                    CustomSeedImporter.SeedEntry(
                        entity = PlaylistSourceEntity(
                            id = "src-removed",
                            name = "Removed Source",
                            sourceType = SourceType.M3U_PLAYLIST.name,
                            classificationMode = ClassificationMode.CURATED_PASSTHROUGH.name,
                        ),
                        secrets = removedSecrets,
                    ),
                ),
            )
            assertTrue(CustomSeedImporter.applyPayloadSuspend(seed1, prefs, db, secretStore, digest = "digest-1"))

            db.channelDao().insertBatch(
                listOf(
                    ChannelEntity(channelId = "ch-kept", sourceId = "src-kept", title = "Kept Ch", streamRef = "u1"),
                    ChannelEntity(channelId = "ch-removed", sourceId = "src-removed", title = "Removed Ch", streamRef = "u2"),
                ),
            )
            db.favoriteDao().upsert(FavoriteChannelEntity(profileId = "default", channelId = "ch-kept", addedEpochSec = 10L))
            db.favoriteDao().upsert(FavoriteChannelEntity(profileId = "default", channelId = "ch-removed", addedEpochSec = 11L))
            db.channelPrefDao().upsert(ChannelPrefEntity(channelId = "ch-kept", customTitle = "Renamed Kept"))
            db.channelPrefDao().upsert(ChannelPrefEntity(channelId = "ch-removed", customTitle = "Renamed Removed"))

            val learnedSecrets = keptSecrets.copy(
                streamStorageKey = "fixture-key", discoveredEpgUrls = listOf("https://seed.example/guide.xml"),
                configuredMaxConnections = 4, sharedConnectionAccount = "account", epgCacheScope = "scope",
            )
            secretStore.setSecrets("src-kept", learnedSecrets)
            val learnedSource = seed1.entries.first().entity.copy(
                lastSyncEpochSec = 100L, lastSyncChannelCount = 1, lastSyncReadCount = 2,
                accountExpiryEpochSec = 200L, manualExpiryEpochSec = 300L, providerConnectionLimit = 4,
                includedGroupsJson = """["Sports"]""", serverTimezone = "Europe/Paris", playlistEtag = "etag",
            )
            db.playlistSourceDao().upsert(learnedSource)
            // Re-apply seed with changed digest & updated name for src-kept, removing src-removed.
            val seed2 = CustomSeedImporter.CustomSeedPayload(
                seedId = "seed-v1",
                replaceExisting = true,
                entries = listOf(
                    CustomSeedImporter.SeedEntry(
                        entity = PlaylistSourceEntity(
                            id = "src-kept",
                            name = "Kept Source Updated",
                            sourceType = SourceType.M3U_PLAYLIST.name,
                            classificationMode = ClassificationMode.CURATED_PASSTHROUGH.name,
                        ),
                        secrets = keptSecrets,
                    ),
                ),
            )
            assertTrue(CustomSeedImporter.applyPayloadSuspend(seed2.copy(replaceExisting = false), prefs, db, secretStore, digest = "merge"))
            val expected = learnedSource.copy(name = "Kept Source Updated")
            assertEquals(expected, db.playlistSourceDao().getAll().single { it.id == "src-kept" })
            assertEquals(learnedSecrets, secretStore.getSecrets("src-kept"))
            assertEquals("Removed Ch", db.channelDao().getById("ch-removed")?.title)
            assertTrue(CustomSeedImporter.applyPayloadSuspend(seed2, prefs, db, secretStore, digest = "digest-2"))
            assertEquals(expected, db.playlistSourceDao().getAll().single { it.id == "src-kept" })
            assertEquals(learnedSecrets, secretStore.getSecrets("src-kept"))

            // Kept source preserves favorites, prefs, and channels; removed source is cleaned up.
            val favIds = db.favoriteDao().getAllIdsAcrossProfiles()
            assertTrue("ch-kept" in favIds)
            assertFalse("ch-removed" in favIds)
            assertEquals("Renamed Kept", db.channelPrefDao().getById("ch-kept")?.customTitle)
            assertEquals(null, db.channelPrefDao().getById("ch-removed"))
            assertEquals("Kept Ch", db.channelDao().getById("ch-kept")?.title)
            assertEquals(null, db.channelDao().getById("ch-removed"))
        } finally {
            db.close()
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun m51_channelIdRemapperUpdatesScheduledRecordingsSafelyAcrossChainSwaps() = runBlocking {
        val tempDir = Files.createTempDirectory("dialbird-m51-test-").toFile()
        val db = DialbirdDatabase.buildJvmDatabase(tempDir.resolve("dialbird.db"))
        try {
            val recA = Recording(
                id = "rec-a",
                channelId = "old1",
                sourceId = "src-1",
                channelTitle = "Sports 1",
                groupKey = "sports",
                feedKey = "sports1",
                title = "Game A",
                startMs = 1_000_000L,
                endMs = 2_000_000L,
                status = "Scheduled",
            )
            val recB = Recording(
                id = "rec-b",
                channelId = "old2",
                sourceId = "src-1",
                channelTitle = "Sports 2",
                groupKey = "sports",
                feedKey = "sports2",
                title = "Game B",
                startMs = 1_000_000L,
                endMs = 2_000_000L,
                status = "Scheduled",
            )
            db.recordingDao().insert(recA)
            db.recordingDao().insert(recB)

            // Pending recording channelIds must be reported by collectUserReferencedIds.
            val refs = ChannelIdRemapper.collectUserReferencedIds(db)
            assertTrue("old1" in refs)
            assertTrue("old2" in refs)

            // Chained swap (old1 -> old2, old2 -> new3) with identical startMs must remap cleanly without collision.
            ChannelIdRemapper.remapChannelIdsLocked(db, mapOf("old1" to "old2", "old2" to "new3"))
            assertEquals("old2", db.recordingDao().find("rec-a")?.channelId)
            assertEquals("new3", db.recordingDao().find("rec-b")?.channelId)
        } finally {
            db.close()
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun h12_sanitizeRequestHeadersPreservesCookieAndStripsOnCrossOriginRedirect() = runBlocking {
        val sanitized = com.dialbird.app.data.ingest.IptvHttpSecurity.sanitizeRequestHeaders(
            userAgent = "Dialbird/3.5.7",
            headers = mapOf("Cookie" to "sid=abc123\r\nEvil: 1", "Referer" to "https://origin.example/"),
        )
        assertEquals("sid=abc123Evil: 1", sanitized["Cookie"])
        assertEquals("https://origin.example/", sanitized["Referer"])
        // User-entered custom header validator must still reject Cookie.
        assertFalse(com.dialbird.app.data.config.StreamUrlResolver.isValidCustomHeaderName("Cookie"))

        // Wire-level verification: Cookie reaches same-origin request and is stripped on cross-origin redirect.
        val seenCookies = java.util.concurrent.CopyOnWriteArrayList<Pair<String, String?>>()
        val fakeDns = object : Dns {
            override fun lookup(hostname: String): List<InetAddress> = listOf(InetAddress.getByName("93.184.216.34"))
        }
        val okClient = IptvHttpClient.createGuardedClient(upstreamDns = fakeDns, defaultAllowPrivateLan = false)
            .newBuilder()
            .addInterceptor { chain ->
                val req = chain.request()
                seenCookies.add(req.url.host to req.header("Cookie"))
                if (req.url.host == "origin.example") {
                    Response.Builder()
                        .request(req)
                        .protocol(Protocol.HTTP_1_1)
                        .code(302)
                        .message("Found")
                        .header("Location", "https://cdn.other.example/video.ts")
                        .body("".toResponseBody("text/plain".toMediaType()))
                        .build()
                } else {
                    Response.Builder()
                        .request(req)
                        .protocol(Protocol.HTTP_1_1)
                        .code(200)
                        .message("OK")
                        .body("TS_DATA".toResponseBody("application/octet-stream".toMediaType()))
                        .build()
                }
            }
            .build()
        val http = IptvHttpClient(okClient)
        http.openStreamBufferedAsync(
            url = "https://origin.example/live.ts",
            headers = mapOf("Cookie" to "sid=abc123"),
        ).use { resp ->
            assertEquals("TS_DATA", resp.source.readUtf8())
        }
        assertEquals(listOf("origin.example" to "sid=abc123", "cdn.other.example" to null), seenCookies.toList())
    }

    @Test
    fun h10_vodDownloadRebasesStaleContainerPathAndDeletesOrphanedRecord() = runBlocking {
        val tempDir = Files.createTempDirectory("dialbird-h10-test-").toFile()
        val dirA = tempDir.resolve("container-old/downloads").apply { mkdirs() }
        val dirB = tempDir.resolve("container-new/downloads").apply { mkdirs() }
        val db = DialbirdDatabase.buildJvmDatabase(tempDir.resolve("dialbird.db"))
        try {
            val fileName = "Movie_dl1.mp4"
            val movedFile = dirB.resolve(fileName).apply { writeText("VIDEO_BYTES") }
            val stalePath = dirA.resolve(fileName).absolutePath

            db.vodDownloadDao().upsert(
                com.dialbird.app.data.db.VodDownloadEntity(
                    downloadId = "dl1",
                    profileId = "default",
                    sourceId = "iptv",
                    itemKind = "iptv_movie",
                    itemId = "m1",
                    title = "Movie",
                    streamRef = "https://example.com/m1.mp4",
                    localPath = stalePath,
                    bytesDownloaded = 11L,
                    totalBytes = 11L,
                    status = com.dialbird.app.data.db.VodDownloadEntity.STATUS_COMPLETED,
                ),
            )
            val mgr = com.dialbird.app.vod.VodDownloadManager(
                dao = db.vodDownloadDao(),
                downloadsDir = dirB.absolutePath.toPath(),
                httpClient = IptvHttpClient(),
            )
            // download() rebases stale dirA path onto dirB and updates Room row.
            val loaded = mgr.download("dl1")
            assertEquals(movedFile.absolutePath.toPath().normalized().toString(), loaded.localPath)
            assertEquals(com.dialbird.app.data.db.VodDownloadEntity.STATUS_COMPLETED, loaded.status)

            // cancel(deleteRecord=true) deletes both the rebased file and Room row.
            mgr.cancel("dl1", deleteRecord = true)
            assertFalse(movedFile.exists())
            assertEquals(null, db.vodDownloadDao().getById("dl1"))

            // Unresolvable stale container path still deletes Room row on cancel(deleteRecord=true) without touching dirA.
            val untouchedOutside = dirA.resolve("outside_only.mp4").apply { writeText("DO_NOT_DELETE") }
            db.vodDownloadDao().upsert(
                com.dialbird.app.data.db.VodDownloadEntity(
                    downloadId = "dl_orphan",
                    profileId = "default",
                    sourceId = "iptv",
                    itemKind = "iptv_movie",
                    itemId = "m2",
                    title = "Orphan",
                    streamRef = "https://example.com/m2.mp4",
                    localPath = untouchedOutside.absolutePath,
                    status = com.dialbird.app.data.db.VodDownloadEntity.STATUS_COMPLETED,
                ),
            )
            mgr.cancel("dl_orphan", deleteRecord = true)
            assertEquals(null, db.vodDownloadDao().getById("dl_orphan"))
            assertTrue(untouchedOutside.exists())
        } finally {
            db.close()
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun h41_vodDownloadAutoResumesMidBodyIoExceptionOnRangeServer() = runBlocking {
        val tempDir = Files.createTempDirectory("dialbird-h41-test-").toFile()
        val dlDir = tempDir.resolve("downloads").apply { mkdirs() }
        val db = DialbirdDatabase.buildJvmDatabase(tempDir.resolve("dialbird.db"))
        try {
            val fullPayload = "0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZ".encodeToByteArray()
            val seenRanges = java.util.concurrent.CopyOnWriteArrayList<String?>()
            var callCount = 0
            val mgr = com.dialbird.app.vod.VodDownloadManager(
                dao = db.vodDownloadDao(),
                downloadsDir = dlDir.absolutePath.toPath(),
                httpClient = IptvHttpClient(),
                delayFn = { /* instant backoff in test */ },
                streamOpener = { url, _, headers, _ ->
                    val range = headers.entries.firstOrNull { it.key.equals("Range", ignoreCase = true) }?.value
                    seenRanges.add(range)
                    callCount++
                    if (callCount == 1) {
                        // First call delivers 10 bytes then throws mid-body IOException (connection reset).
                        val faultySource = object : okio.Source {
                            private var sent = false
                            override fun read(sink: Buffer, byteCount: Long): Long {
                                if (!sent) {
                                    sent = true
                                    sink.write(fullPayload, 0, 10)
                                    return 10L
                                }
                                throw okio.IOException("Connection reset by peer")
                            }
                            override fun timeout(): okio.Timeout = okio.Timeout.NONE
                            override fun close() {}
                        }
                        com.dialbird.app.data.ingest.HttpBufferedResponse(
                            source = faultySource.buffer(),
                            code = 200,
                            finalUrl = url,
                            contentLength = fullPayload.size.toLong(),
                            etagHeader = "\"etag-h41\"",
                        )
                    } else {
                        val start = range?.removePrefix("bytes=")?.substringBefore('-')?.toIntOrNull() ?: 0
                        val rem = fullPayload.copyOfRange(start, fullPayload.size)
                        com.dialbird.app.data.ingest.HttpBufferedResponse(
                            source = Buffer().write(rem),
                            code = 206,
                            finalUrl = url,
                            contentLength = rem.size.toLong(),
                            contentRangeHeader = "bytes $start-${fullPayload.size - 1}/${fullPayload.size}",
                            etagHeader = "\"etag-h41\"",
                        )
                    }
                },
            )
            mgr.enqueue(
                downloadId = "dl_h41",
                sourceId = "iptv",
                itemKind = "iptv_movie",
                itemId = "m41",
                title = "ResumeMovie",
                streamRef = "https://example.com/m41.mp4",
            )
            val result = mgr.download(
                downloadId = "dl_h41",
                request = com.dialbird.app.data.config.ResolvedPlaybackRequest(
                    url = "https://example.com/m41.mp4",
                    userAgent = "Dialbird/3.5.7",
                ),
            )
            assertEquals(com.dialbird.app.data.db.VodDownloadEntity.STATUS_COMPLETED, result.status)
            assertEquals(listOf(null, "bytes=10-"), seenRanges.toList())
            assertEquals(fullPayload.decodeToString(), File(result.localPath).readText())
        } finally {
            db.close()
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun aDownloadThatKeepsAdvancingOutlivesTheResumeLimit() = runBlocking {
        val tempDir = Files.createTempDirectory("dialbird-resumes-").toFile()
        val db = DialbirdDatabase.buildJvmDatabase(tempDir.resolve("dialbird.db"))
        try {
            // Every reply drops the connection after delivering the next piece.
            suspend fun download(id: String, pieces: List<Int>): String {
                val total = pieces.sum()
                val left = ArrayDeque(pieces)
                val mgr = com.dialbird.app.vod.VodDownloadManager(
                    dao = db.vodDownloadDao(),
                    downloadsDir = tempDir.resolve("downloads").absolutePath.toPath(),
                    httpClient = IptvHttpClient(),
                    delayFn = {},
                    streamOpener = { url, _, headers, _ ->
                        val start = headers.entries.firstOrNull { it.key.equals("Range", ignoreCase = true) }
                            ?.value?.removePrefix("bytes=")?.substringBefore('-')?.toInt() ?: 0
                        val piece = Buffer().write(ByteArray(left.removeFirst()))
                        val dropping = object : okio.Source by piece {
                            override fun read(sink: Buffer, byteCount: Long): Long {
                                if (piece.exhausted() && left.isNotEmpty()) throw okio.IOException("Connection reset by peer")
                                return piece.read(sink, byteCount)
                            }
                        }
                        com.dialbird.app.data.ingest.HttpBufferedResponse(
                            source = dropping.buffer(),
                            code = if (start == 0) 200 else 206,
                            finalUrl = url,
                            contentLength = (total - start).toLong(),
                            contentRangeHeader = if (start == 0) null else "bytes $start-${total - 1}/$total",
                            etagHeader = "\"v1\"",
                        )
                    },
                )
                val url = "https://example.com/$id.mp4"
                mgr.enqueue(downloadId = id, sourceId = "iptv", itemKind = "iptv_movie", itemId = id, title = id, streamRef = url)
                return mgr.download(id, com.dialbird.app.data.config.ResolvedPlaybackRequest(url = url, userAgent = "test")).status
            }
            val small = List(50) { 1_000 }
            assertEquals(
                com.dialbird.app.data.db.VodDownloadEntity.STATUS_COMPLETED,
                download("advancing", small + (8 * 1024 * 1024) + small),
            )
            assertEquals(com.dialbird.app.data.db.VodDownloadEntity.STATUS_FAILED, download("crawling", small + small))
        } finally {
            db.close()
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun h17_interruptedRecoverableMatchesUppercaseDetailCodesOnly() = runBlocking {
        val tempDir = Files.createTempDirectory("dialbird-h17-test-").toFile()
        val db = DialbirdDatabase.buildJvmDatabase(tempDir.resolve("dialbird.db"))
        try {
            val now = 1_700_000_000_000L
            db.recordingDao().insert(
                Recording(
                    id = "rec-int-1",
                    channelId = "ch-1",
                    sourceId = "src-1",
                    channelTitle = "Ch 1",
                    groupKey = "news",
                    feedKey = "ch1",
                    title = "Show 1",
                    startMs = now - 60_000L,
                    endMs = now + 120_000L,
                    status = Recording.PARTIAL,
                    detailCode = com.dialbird.app.recording.RecordingDetailCodes.INTERRUPTED,
                ),
            )
            db.recordingDao().insert(
                Recording(
                    id = "rec-int-2",
                    channelId = "ch-2",
                    sourceId = "src-1",
                    channelTitle = "Ch 2",
                    groupKey = "news",
                    feedKey = "ch2",
                    title = "Show 2",
                    startMs = now - 60_000L,
                    endMs = now + 120_000L,
                    status = Recording.PARTIAL,
                    detailCode = com.dialbird.app.recording.RecordingDetailCodes.INTERRUPTED_RESUMED,
                ),
            )
            db.recordingDao().insert(
                Recording(
                    id = "rec-failed",
                    channelId = "ch-3",
                    sourceId = "src-1",
                    channelTitle = "Ch 3",
                    groupKey = "news",
                    feedKey = "ch3",
                    title = "Failed Show",
                    startMs = now - 60_000L,
                    endMs = now + 120_000L,
                    status = Recording.FAILED,
                    detailCode = com.dialbird.app.recording.RecordingDetailCodes.INTERRUPTED,
                ),
            )
            db.recordingDao().insert(
                Recording(
                    id = "rec-expired",
                    channelId = "ch-4",
                    sourceId = "src-1",
                    channelTitle = "Ch 4",
                    groupKey = "news",
                    feedKey = "ch4",
                    title = "Expired Show",
                    startMs = now - 120_000L,
                    endMs = now - 1_000L,
                    status = Recording.PARTIAL,
                    detailCode = com.dialbird.app.recording.RecordingDetailCodes.INTERRUPTED,
                ),
            )

            val recoverable = db.recordingDao().interruptedRecoverable(now).map { it.id }.toSet()
            assertEquals(setOf("rec-int-1", "rec-int-2"), recoverable)
        } finally {
            db.close()
            tempDir.deleteRecursively()
        }
    }
}
