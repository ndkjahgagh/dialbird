package com.dialbird.app

import com.dialbird.app.data.config.InMemoryPreferencesStore
import com.dialbird.app.data.config.InMemorySecretStore
import com.dialbird.app.data.config.PlexConfig
import com.dialbird.app.data.config.PlexDownloadMode
import com.dialbird.app.data.config.PlexRouteTier
import com.dialbird.app.data.config.SourceSecrets
import com.dialbird.app.data.config.SyncedFavorite
import com.dialbird.app.data.config.UserSyncPayload
import com.dialbird.app.data.config.UserSyncRepository
import com.dialbird.app.data.config.jsonFlexibleBoolOrNull
import com.dialbird.app.data.config.jsonNonBlankStringOrNull
import com.dialbird.app.data.config.jsonStringIgnoreCase
import com.dialbird.app.data.config.jsonTrimmedString
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.FavoriteChannelEntity
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.db.PlexDownloadRuleEntity
import com.dialbird.app.data.db.SourceType
import com.dialbird.app.data.db.UserProfileEntity
import com.dialbird.app.data.db.VodDownloadEntity
import com.dialbird.app.data.ingest.DispatcharrChannelMatcher
import com.dialbird.app.data.ingest.DispatcharrServerChannel
import com.dialbird.app.data.ingest.IptvHttpClient
import com.dialbird.app.data.mapping.SmartChannelMapper
import com.dialbird.app.plex.PlexClient
import com.dialbird.app.plex.PlexMediaItem
import com.dialbird.app.plex.PlexMediaPart
import com.dialbird.app.plex.PlexMediaVersion
import com.dialbird.app.plex.PlexSmartDownloadManager
import com.dialbird.app.plex.PlexTranscodeDownloader
import com.dialbird.app.vod.ConcurrentDownloadCoordinator
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import okhttp3.OkHttpClient
import okio.ByteString.Companion.encodeUtf8
import okio.Path.Companion.toPath
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger

/**
 * Wave 2 (`v3.9.0`) core-data regression tests covering:
 * - `DA-7`: Dual-key Dispatcharr sync identity migration (3.9.0 <-> 3.9.0 and 3.8.1 <-> 3.9.0)
 * - `DA-R4`: O(1) reference-identity snapshot reuse in [DispatcharrChannelMatcher]
 * - `PC-2`: WAN/LAN/Relay route guard in [PlexTranscodeDownloader] & [PlexSmartDownloadManager]
 * - `PC-7`: Startup pause/cancel preemption via [ConcurrentDownloadCoordinator] control epochs
 * - `JsonObjectExt` typed helper semantics
 */
class Patch390CoreVmTests {

    private class DispatcharrSyncDevice(val sourceId: String) {
        val db = DialbirdDatabase.buildJvmInMemoryDatabase()
        val prefs = InMemoryPreferencesStore()
        val secrets = InMemorySecretStore()
        val repo = UserSyncRepository(db, prefs, secrets)

        fun channelId(uuid: String): String =
            SmartChannelMapper.makeDeterministicChannelId(sourceId, "dsp:$uuid")

        suspend fun setupDispatcharr(
            baseUrl: String = "https://dispatcharr.invalid:9191/",
            profile: String = "main",
            xcUser: String = "xc_viewer",
            apiUser: String = "",
            channelUuids: List<String> = listOf("uuid-1", "uuid-2"),
        ) {
            db.playlistSourceDao().upsert(
                PlaylistSourceEntity(
                    id = sourceId,
                    name = "Dispatcharr",
                    sourceType = SourceType.DISPATCHARR.name,
                    classificationMode = "CURATED_PASSTHROUGH",
                ),
            )
            secrets.setSecrets(
                sourceId,
                SourceSecrets(
                    dispatcharrUrl = baseUrl,
                    dispatcharrProfile = profile,
                    xtreamUsername = xcUser,
                    xtreamPassword = "xc_password",
                    dispatcharrApiUsername = apiUser,
                    dispatcharrApiPassword = if (apiUser.isNotBlank()) "api_pass" else "",
                ),
            )
            db.channelDao().insertBatch(
                channelUuids.mapIndexed { idx, uuid ->
                    ChannelEntity(
                        channelId = channelId(uuid),
                        sourceId = sourceId,
                        streamRef = "https://dispatcharr.invalid:9191/proxy/ts/stream/$uuid",
                        title = "Channel ${idx + 1}",
                    )
                },
            )
        }
    }

    private fun legacy381Digest(values: List<String>): String =
        values.joinToString("") { "${it.length}:$it" }.encodeUtf8().sha256().hex()

    @Test
    fun da7_dispatcharrDualKeySyncMatchesAcrossApiUsernameDifferences() = runBlocking {
        val dvrDevice = DispatcharrSyncDevice("dsp_dvr")
        val watchOnlyDevice = DispatcharrSyncDevice("dsp_watch")
        val otherProfileDevice = DispatcharrSyncDevice("dsp_kids")
        try {
            dvrDevice.setupDispatcharr(profile = "main", xcUser = "xc_viewer", apiUser = "dvr_admin")
            watchOnlyDevice.setupDispatcharr(profile = "main", xcUser = "xc_viewer", apiUser = "")
            otherProfileDevice.setupDispatcharr(profile = "kids", xcUser = "xc_viewer", apiUser = "")

            dvrDevice.db.favoriteDao().upsert(
                FavoriteChannelEntity(channelId = dvrDevice.channelId("uuid-1"), addedEpochSec = 100L),
            )

            val exported = dvrDevice.repo.exportLocalPayload("dvr-dev", 1_000L)
            assertEquals(UserSyncPayload.CURRENT_SYNC_SCHEMA_VERSION, exported.schemaVersion)
            assertTrue(
                "Export must publish legacy 3.8.1 Dispatcharr keys for mixed-version sync",
                exported.legacySourceKeys["dsp_dvr"]?.size == 2,
            )

            val wire = UserSyncRepository.syncPayloadJson.encodeToString(exported)
            val decoded = UserSyncRepository.syncPayloadJson.decodeFromString<UserSyncPayload>(wire)

            val watchSnap = watchOnlyDevice.repo.exportLocalPayload("watch-dev", 2_000L)
            val watchMerged = UserSyncRepository.mergeSyncPayloads(watchSnap, decoded)
            watchOnlyDevice.repo.applyMergedPayload(watchMerged, watchSnap, 2_000L)
            assertEquals(
                listOf(watchOnlyDevice.channelId("uuid-1")),
                watchOnlyDevice.db.favoriteDao().getAll().map { it.channelId },
            )

            // Different Dispatcharr profile must NEVER collide.
            val kidsSnap = otherProfileDevice.repo.exportLocalPayload("kids-dev", 2_000L)
            val kidsMerged = UserSyncRepository.mergeSyncPayloads(kidsSnap, decoded)
            otherProfileDevice.repo.applyMergedPayload(kidsMerged, kidsSnap, 2_000L)
            assertTrue(otherProfileDevice.db.favoriteDao().getAll().isEmpty())
        } finally {
            dvrDevice.db.close()
            watchOnlyDevice.db.close()
            otherProfileDevice.db.close()
        }
    }

    @Test
    fun da7_dispatcharrLegacy381PayloadMigratesAndMergesTombstonesWith390() = runBlocking {
        val upgradedDevice = DispatcharrSyncDevice("dsp_new")
        val sharedIdDevice = DispatcharrSyncDevice("dsp_shared")
        try {
            upgradedDevice.setupDispatcharr(profile = "main", xcUser = "xc_viewer", apiUser = "dvr_admin")
            sharedIdDevice.setupDispatcharr(profile = "main", xcUser = "xc_viewer", apiUser = "dvr_admin")

            // Simulate a 3.8.1 peer whose Dispatcharr source digest included dispatcharrApiUsername (4 fields).
            val endpoint = listOf("https", "dispatcharr.invalid", "9191", "", "", "", "")
            val legacySrcKeyWithApiUser = legacy381Digest(
                listOf("DISPATCHARR") + endpoint + listOf("main", "xc_viewer", "dvr_admin"),
            )
            val legacySrcKeyBlankApiUser = legacy381Digest(
                listOf("DISPATCHARR") + endpoint + listOf("main", "xc_viewer", ""),
            )
            val ch1StreamHash = legacy381Digest(listOf("https://dispatcharr.invalid:9191/proxy/ts/stream/uuid-1"))
            val ch2StreamHash = legacy381Digest(listOf("https://dispatcharr.invalid:9191/proxy/ts/stream/uuid-2"))

            // Case 1: Different sourceId from a 3.8.1 peer (with blank apiUser) imports favorite cleanly on 3.9.0.
            val legacyRemoteImport = UserSyncPayload(
                schemaVersion = 3,
                exportedAtEpochMs = 2_000L,
                deviceId = "peer-381-a",
                favorites = listOf(
                    SyncedFavorite(
                        profileId = UserProfileEntity.DEFAULT_ID,
                        channelId = "old_381_ch1",
                        addedEpochSec = 10L,
                        updatedAtEpochMs = 1_500L,
                        deleted = false,
                    ),
                ),
                sourceKeys = mapOf("old_381_src" to legacySrcKeyBlankApiUser),
                channelKeys = mapOf("old_381_ch1" to "$legacySrcKeyBlankApiUser:$ch1StreamHash"),
                legacySourceKeys = emptyMap(),
            )
            val snapUpgraded = upgradedDevice.repo.exportLocalPayload("dev-390", 2_000L)
            val mergedImport = UserSyncRepository.mergeSyncPayloads(snapUpgraded, legacyRemoteImport)
            upgradedDevice.repo.applyMergedPayload(mergedImport, snapUpgraded, 2_000L)
            assertEquals(
                listOf(upgradedDevice.channelId("uuid-1")),
                upgradedDevice.db.favoriteDao().getAll().map { it.channelId },
            )

            // Case 2: Shared sourceId (e.g. upgraded device vs 3.8.1 device from backup) — tombstone from 3.8.1 wins.
            sharedIdDevice.db.favoriteDao().upsert(
                FavoriteChannelEntity(channelId = sharedIdDevice.channelId("uuid-2"), addedEpochSec = 1L),
            )
            val localSnap = sharedIdDevice.repo.exportLocalPayload("dev-390-shared", 3_000L)
            val legacyRemoteTombstone = UserSyncPayload(
                schemaVersion = 3,
                exportedAtEpochMs = 4_000L,
                deviceId = "peer-381-b",
                favorites = listOf(
                    SyncedFavorite(
                        profileId = UserProfileEntity.DEFAULT_ID,
                        channelId = sharedIdDevice.channelId("uuid-2"),
                        addedEpochSec = 1L,
                        updatedAtEpochMs = 3_900L,
                        deleted = true,
                    ),
                ),
                sourceKeys = mapOf("dsp_shared" to legacySrcKeyWithApiUser),
                channelKeys = mapOf(sharedIdDevice.channelId("uuid-2") to "$legacySrcKeyWithApiUser:$ch2StreamHash"),
                legacySourceKeys = emptyMap(),
            )
            val mergedTombstone = UserSyncRepository.mergeSyncPayloads(localSnap, legacyRemoteTombstone)
            assertTrue(
                "align() must merge 3.8.1 Dispatcharr tombstone onto canonical channelId without disambiguation",
                mergedTombstone.favorites.single { it.channelId == sharedIdDevice.channelId("uuid-2") }.deleted,
            )
            sharedIdDevice.repo.applyMergedPayload(mergedTombstone, localSnap, 4_000L)
            assertTrue(
                "3.8.1 tombstone must remove matching 3.9.0 Dispatcharr favorite",
                sharedIdDevice.db.favoriteDao().getAll().isEmpty(),
            )
        } finally {
            upgradedDevice.db.close()
            sharedIdDevice.db.close()
        }
    }

    @Test
    fun daR4_dispatcharrChannelMatcherReusesIndexAndDetectsSnapshotChanges() {
        val ch1 = ChannelEntity(
            channelId = SmartChannelMapper.makeDeterministicChannelId("src-1", "dsp:abc-1"),
            sourceId = "src-1",
            streamRef = "https://dsp.invalid/proxy/ts/stream/abc-1",
            title = "ESPN HD",
            tvgId = "espn.us",
            channelNumber = 206,
        )
        val ch2 = ChannelEntity(
            channelId = SmartChannelMapper.makeDeterministicChannelId("src-1", "dsp:abc-2"),
            sourceId = "src-1",
            streamRef = "https://dsp.invalid/proxy/ts/stream/abc-2",
            title = "TNT HD",
            tvgId = "tnt.us",
            channelNumber = 245,
        )
        val snapshotA = mutableListOf(
            DispatcharrServerChannel(id = 101, uuid = "abc-1", channelNumber = "206", name = "ESPN HD", tvgId = "espn.us"),
        )
        assertEquals(101, DispatcharrChannelMatcher.resolveServerChannelId(ch1, snapshotA))
        assertNull(DispatcharrChannelMatcher.resolveServerChannelId(ch2, snapshotA))

        // Mutating a plain MutableList (size/last changes) must invalidate the cached index.
        snapshotA.add(
            DispatcharrServerChannel(id = 202, uuid = "abc-2", channelNumber = "245", name = "TNT HD", tvgId = "tnt.us"),
        )
        assertEquals(202, DispatcharrChannelMatcher.resolveServerChannelId(ch2, snapshotA))

        // A brand-new snapshot with updated server IDs must re-index cleanly.
        val snapshotB = listOf(
            DispatcharrServerChannel(id = 901, uuid = "abc-1", channelNumber = "206", name = "ESPN HD", tvgId = "espn.us"),
        )
        assertEquals(901, DispatcharrChannelMatcher.resolveServerChannelId(ch1, snapshotB))
    }

    @Test
    fun pc2_plexRouteTierGuardBlocksPrivateLanOnRelay() = runBlocking {
        val dir = Files.createTempDirectory("dialbird-patch390-pc2-").toFile()
        val db = DialbirdDatabase.buildJvmDatabase(File(dir, "test.db"))
        val httpCalls = AtomicInteger(0)
        val offlineClient = IptvHttpClient(
            OkHttpClient.Builder()
                .addInterceptor {
                    httpCalls.incrementAndGet()
                    throw IOException("Unexpected network call on RELAY")
                }
                .build(),
        )
        try {
            val plexClient = PlexClient(offlineClient)
            val downloadsDir = File(dir, "downloads").apply { mkdirs() }.absolutePath.toPath()
            val downloader = PlexTranscodeDownloader(
                dao = db.vodDownloadDao(),
                downloadsDir = downloadsDir,
                plexClient = plexClient,
            )

            assertFalse(downloader.resolveAllowPrivateLan("http://192.168.1.50:32400", PlexRouteTier.RELAY))
            assertFalse(downloader.resolveAllowPrivateLan("https://203-0-113-5.plex.direct:8443", PlexRouteTier.RELAY))
            assertFalse(downloader.resolveAllowPrivateLan("https://plex.example.com:32400", PlexRouteTier.WAN))
            assertTrue(downloader.resolveAllowPrivateLan("http://192.168.1.50:32400", PlexRouteTier.LAN_HTTP))
            assertTrue(downloader.resolveAllowPrivateLan("https://192-168-1-50.plex.direct:32400", PlexRouteTier.LAN_HTTP))
            assertTrue(downloader.resolveAllowPrivateLan("http://100.64.0.10:32400", PlexRouteTier.TAILSCALE))

            db.plexDownloadRuleDao().upsert(
                PlexDownloadRuleEntity(
                    profileId = UserProfileEntity.DEFAULT_ID,
                    serverMachineId = "srv-pc2",
                    seriesRatingKey = "show-1",
                    seriesTitle = "Test Show",
                    keepNextUnwatchedCount = 2,
                    autoDeleteWatchedAndSynced = false,
                    wifiOnly = false,
                    downloadMode = PlexDownloadMode.TRANSCODED_720P_4M.name,
                    enabled = true,
                ),
            )
            val smartManager = PlexSmartDownloadManager(
                db = db,
                plexClient = plexClient,
                downloadsDir = downloadsDir,
            )
            val cfg = PlexConfig(
                enabled = true,
                accountToken = "acc-tok",
                serverAccessToken = "srv-tok",
                clientIdentifier = "client-pc2",
                serverMachineId = "srv-pc2",
                wanBaseUrls = listOf("https://203.0.113.10:32400"),
            )
            val result = smartManager.evaluateAndSync(
                config = cfg,
                baseUrl = "https://203-0-113-99.plex.direct:8443",
                routeTier = PlexRouteTier.RELAY,
            )
            assertEquals(PlexSmartDownloadManager.SmartSyncResult(), result)
            assertEquals("Relay route must short-circuit smart downloads with zero HTTP calls", 0, httpCalls.get())
        } finally {
            db.close()
            dir.deleteRecursively()
        }
    }

    @Test
    fun pc7_plexTranscodeDownloaderPreemptsStartupOnPauseAndCancel() = runBlocking {
        withTimeout(10_000L) {
            val dir = Files.createTempDirectory("dialbird-patch390-pc7-").toFile()
            val db = DialbirdDatabase.buildJvmDatabase(File(dir, "test.db"))
            val textFetchCount = AtomicInteger(0)
            try {
                val downloadsDir = File(dir, "downloads").apply { mkdirs() }.absolutePath.toPath()
                val plexClient = PlexClient(
                    IptvHttpClient(
                        OkHttpClient.Builder()
                            .addInterceptor { throw IOException("No network expected") }
                            .build(),
                    ),
                )
                val downloader = PlexTranscodeDownloader(
                    dao = db.vodDownloadDao(),
                    downloadsDir = downloadsDir,
                    plexClient = plexClient,
                    ioDispatcher = Dispatchers.IO,
                    textFetcher = { _, _, _ ->
                        textFetchCount.incrementAndGet()
                        throw IOException("Should be preempted before network fetch")
                    },
                )
                val cfg = PlexConfig(
                    enabled = true,
                    accountToken = "acc-tok",
                    serverAccessToken = "srv-tok",
                    clientIdentifier = "client-pc7",
                    serverMachineId = "srv-pc7",
                    lanBaseUrls = listOf("http://192.168.1.50:32400"),
                )
                val item = PlexMediaItem(
                    ratingKey = "101",
                    key = "/library/metadata/101",
                    type = "movie",
                    title = "Preempted Film",
                    durationMs = 600_000L,
                    media = listOf(
                        PlexMediaVersion(
                            bitrateKbps = 8_000,
                            parts = listOf(PlexMediaPart(id = 1L, key = "/library/parts/1/file.mkv", container = "mkv")),
                        ),
                    ),
                )

                // 1) Startup pause preemption
                val pauseId = "pc7_pause_id"
                downloader.enqueue(
                    downloadId = pauseId,
                    item = item,
                    mode = PlexDownloadMode.TRANSCODED_720P_4M,
                    baseUrl = "http://192.168.1.50:32400",
                    token = "srv-tok",
                    plexServerMachineId = "srv-pc7",
                )
                val pauseKey = "${downloadsDir.normalized()}|$pauseId"
                val pauseClaimHeld = CompletableDeferred<Unit>()
                val releasePauseClaim = CompletableDeferred<Unit>()
                val pauseHolder = async(Dispatchers.IO) {
                    ConcurrentDownloadCoordinator.withClaim(pauseKey) {
                        pauseClaimHeld.complete(Unit)
                        releasePauseClaim.await()
                    }
                }
                pauseClaimHeld.await()
                val pausedTransfer = async(start = CoroutineStart.UNDISPATCHED) {
                    downloader.downloadTranscoded(
                        downloadId = pauseId,
                        item = item,
                        mode = PlexDownloadMode.TRANSCODED_720P_4M,
                        config = cfg,
                        baseUrl = "http://192.168.1.50:32400",
                        routeTier = PlexRouteTier.LAN_HTTP,
                    )
                }
                val pauseCall = async(start = CoroutineStart.UNDISPATCHED) {
                    downloader.pause(pauseId, userInitiated = true)
                }
                releasePauseClaim.complete(Unit)
                val pausedEntity = pausedTransfer.await()
                pauseCall.await()
                pauseHolder.await()
                assertEquals(VodDownloadEntity.STATUS_PAUSED, pausedEntity.status)
                assertEquals(0, textFetchCount.get())

                // 2) Startup cancel preemption
                val cancelId = "pc7_cancel_id"
                downloader.enqueue(
                    downloadId = cancelId,
                    item = item,
                    mode = PlexDownloadMode.TRANSCODED_720P_4M,
                    baseUrl = "http://192.168.1.50:32400",
                    token = "srv-tok",
                    plexServerMachineId = "srv-pc7",
                )
                val cancelKey = "${downloadsDir.normalized()}|$cancelId"
                val cancelClaimHeld = CompletableDeferred<Unit>()
                val releaseCancelClaim = CompletableDeferred<Unit>()
                val cancelHolder = async(Dispatchers.IO) {
                    ConcurrentDownloadCoordinator.withClaim(cancelKey) {
                        cancelClaimHeld.complete(Unit)
                        releaseCancelClaim.await()
                    }
                }
                cancelClaimHeld.await()
                val cancelledTransfer = async(start = CoroutineStart.UNDISPATCHED) {
                    downloader.downloadTranscoded(
                        downloadId = cancelId,
                        item = item,
                        mode = PlexDownloadMode.TRANSCODED_720P_4M,
                        config = cfg,
                        baseUrl = "http://192.168.1.50:32400",
                        routeTier = PlexRouteTier.LAN_HTTP,
                    )
                }
                val cancelCall = async(start = CoroutineStart.UNDISPATCHED) {
                    downloader.cancel(cancelId, deleteRecord = false)
                }
                releaseCancelClaim.complete(Unit)
                val cancelledEntity = cancelledTransfer.await()
                assertTrue(cancelCall.await())
                cancelHolder.await()
                assertEquals(VodDownloadEntity.STATUS_CANCELLED, cancelledEntity.status)
                assertEquals(0, textFetchCount.get())
            } finally {
                db.close()
                dir.deleteRecursively()
            }
        }
    }

    @Test
    fun jsonObjectExtPreservesTypedParsingSemantics() {
        val obj = Json.parseToJsonElement(
            """
            {
              "trimmed": "  hello  ",
              "blank": "   ",
              "num": 42,
              "MixedCase": "  found  ",
              "boolTrue": true,
              "strOne": "1",
              "strZero": "0",
              "strBad": "maybe"
            }
            """.trimIndent(),
        ) as JsonObject

        assertEquals("hello", obj.jsonTrimmedString("trimmed"))
        assertEquals("", obj.jsonTrimmedString("missing"))
        assertNull(obj.jsonNonBlankStringOrNull("blank"))
        assertNull(obj.jsonNonBlankStringOrNull("num"))
        assertEquals("  hello  ", obj.jsonNonBlankStringOrNull("trimmed"))
        assertEquals("found", obj.jsonStringIgnoreCase("mixedcase"))
        assertEquals(true, obj.jsonFlexibleBoolOrNull("boolTrue"))
        assertEquals(true, obj.jsonFlexibleBoolOrNull("strOne"))
        assertEquals(false, obj.jsonFlexibleBoolOrNull("strZero"))
        assertNull(obj.jsonFlexibleBoolOrNull("strBad"))
    }
}
