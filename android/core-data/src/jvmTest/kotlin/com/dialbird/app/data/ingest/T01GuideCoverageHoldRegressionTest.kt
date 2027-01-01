package com.dialbird.app.data.ingest

import com.dialbird.app.closeForTest
import com.dialbird.app.data.config.InMemorySecretStore
import com.dialbird.app.data.config.SourceSecrets
import com.dialbird.app.data.db.ClassificationMode
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.ExtraEpgSourceEntity
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.db.SourceType
import com.dialbird.app.data.db.storedProgramsInWindow
import java.net.InetAddress
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okhttp3.Dns
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Path.Companion.toPath

/**
 * Permanent regression suite for T01 (XMLTV & inline guide coverage hold):
 * - 100 -> 1 -> recheck -> 304 -> 100 preserves all 100 live stations and original HTTP validators.
 * - 100 -> 1 (v1) -> 1 (v2), +6h elapsed persistence, and explicit user acceptance commit verified contractions.
 * - Unchanged station count with 7-day horizon collapsing to 1 hour is held.
 * - Zero programmes response retains active schedule and validators.
 * - Group-filter change invalidates baseline without false hold.
 * - Single-programme correction on a 100-channel feed replaces cleanly with zero stale duplicates.
 * - Backup feed takeover avoids false hold when a backup Xtream URL delivers full coverage.
 * - Multi-feed overlapping priorities hold a broken high-priority feed without wiping its live slots.
 * - Extra XMLTV sources enforce the same coverage hold and explicit user acceptance.
 */
class T01GuideCoverageHoldRegressionTest {

    private val baseNowSec = System.currentTimeMillis() / 1000L
    private var virtualNowMs = baseNowSec * 1000L
    private val source = PlaylistSourceEntity(
        id = "guide-t01",
        name = "Provider",
        sourceType = SourceType.M3U_PLAYLIST.name,
        classificationMode = ClassificationMode.CURATED_PASSTHROUGH.name,
        lastSyncEpochSec = 1_000L,
        lastSyncEpgCount = 7,
    )

    private class Feed(
        var body: String,
        var etag: String = "",
        var lastModified: String = "",
        var force304: Boolean = false,
    )

    private val feeds = HashMap<String, Feed>()
    private val sentIfNoneMatch = ArrayList<Pair<String, String?>>()
    private val createdOkClients = mutableListOf<OkHttpClient>()
    private var channelCount = 100
    private var sportsChannelCount = 0

    @AfterTest
    fun cleanup() {
        createdOkClients.forEach { it.closeForTest() }
        createdOkClients.clear()
        feeds.clear()
        sentIfNoneMatch.clear()
        channelCount = 100
        sportsChannelCount = 0
    }

    private fun time(epochSec: Long): String =
        DateTimeFormatter.ofPattern("uuuuMMddHHmmss Z").withZone(ZoneOffset.UTC).format(Instant.ofEpochSecond(epochSec))

    private fun programme(channel: String, title: String, start: Long, end: Long): String =
        "<programme channel=\"$channel\" start=\"${time(start)}\" stop=\"${time(end)}\"><title>$title</title></programme>"

    private fun guide(vararg programmes: String): String = "<tv>${programmes.joinToString("")}</tv>"

    private fun stationGuide(
        count: Int,
        label: String,
        startSec: Long = baseNowSec,
        durationSec: Long = 3_600L,
        hoursPerStation: Int = 1,
    ): String {
        val entries = ArrayList<String>(count * hoursPerStation)
        for (i in 1..count) {
            for (h in 0 until hoursPerStation) {
                val s = startSec + h * durationSec
                entries.add(programme("news$i", "$label $i-$h", s, s + durationSec))
            }
        }
        return "<tv>${entries.joinToString("")}</tv>"
    }

    private fun m3uBody(guides: String): String {
        val sb = StringBuilder("#EXTM3U x-tvg-url=\"$guides\"\n")
        for (i in 1..channelCount) {
            val group = if (i <= sportsChannelCount) "Sports" else "Local"
            sb.append("#EXTINF:-1 tvg-id=\"news$i\" group-title=\"$group\",News $i\n")
            sb.append("https://cdn.example.com/news$i.ts\n")
        }
        return sb.toString()
    }

    private fun client(guides: String): IptvHttpClient {
        val ok = OkHttpClient.Builder()
            .dns(object : Dns {
                override fun lookup(hostname: String): List<InetAddress> =
                    listOf(InetAddress.getByName("203.0.113.42"))
            })
            .addInterceptor { chain ->
                val req = chain.request()
                val hostAndPath = "${req.url.host}${req.url.encodedPath}"
                val feed = feeds[hostAndPath] ?: feeds[req.url.encodedPath]
                if (feed != null) {
                    val inm = req.header("If-None-Match")
                    sentIfNoneMatch += req.url.encodedPath to inm
                    val unchanged = feed.force304 ||
                        (feed.etag.isNotEmpty() && inm == feed.etag) ||
                        (feed.lastModified.isNotEmpty() && req.header("If-Modified-Since") == feed.lastModified)
                    return@addInterceptor Response.Builder()
                        .request(req)
                        .protocol(Protocol.HTTP_1_1)
                        .code(if (unchanged) 304 else 200)
                        .message("fixture")
                        .header("ETag", feed.etag)
                        .header("Last-Modified", feed.lastModified)
                        .body((if (unchanged) "" else feed.body).toResponseBody("text/plain".toMediaType()))
                        .build()
                }
                val body = when (req.url.encodedPath) {
                    "/list.m3u" -> m3uBody(guides)
                    else -> null
                }
                Response.Builder()
                    .request(req)
                    .protocol(Protocol.HTTP_1_1)
                    .code(if (body == null) 503 else 200)
                    .message("fixture")
                    .body(body.orEmpty().toResponseBody("text/plain".toMediaType()))
                    .build()
            }
            .build()
        createdOkClients += ok
        return IptvHttpClient(ok)
    }

    private fun withRepo(
        guides: String,
        sourceEntity: PlaylistSourceEntity = source,
        secretsInit: (InMemorySecretStore) -> Unit = {
            it.setSecrets(sourceEntity.id, SourceSecrets(playlistUrl = "https://provider.example.com/list.m3u"))
        },
        block: suspend (DialbirdDatabase, SyncRepository, GuideHealthStore) -> Unit,
    ) = runBlocking {
        virtualNowMs = baseNowSec * 1000L
        val db = DialbirdDatabase.buildJvmInMemoryDatabase()
        val secrets = InMemorySecretStore().apply(secretsInit)
        val healthStore = GuideHealthStore(storagePath = null)
        try {
            db.playlistSourceDao().upsert(sourceEntity)
            val repo = SyncRepository(
                db = db,
                secretProvider = secrets,
                httpClient = client(guides),
                guideHealthStore = healthStore,
            ).apply {
                clockNowMs = { virtualNowMs }
            }
            block(db, repo, healthStore)
        } finally {
            db.close()
        }
    }

    private suspend fun DialbirdDatabase.liveRows() =
        storedProgramsInWindow(baseNowSec - 86_400, baseNowSec + 8 * 86_400)

    @Test
    fun smallGuideThenRecheckAnd304PreservesAll100StationsUntilFullRecovery() =
        withRepo("https://guide.example.com/a.xml") { db, repo, healthStore ->
            val feed = Feed(stationGuide(100, "Old"), etag = "\"one\"").also { feeds["/a.xml"] = it }
            repo.syncAllEnabledSources()
            assertEquals(100, db.liveRows().size)
            assertEquals("\"one\"", db.playlistSourceDao().getById(source.id)?.epgEtag)
            assertFalse(healthStore.snapshot()[source.id]?.hasHeldGuideFeed == true)

            // 100 -> 1: HOLD, retain all 100 live stations and keep old validator "\"one\"".
            feed.body = stationGuide(1, "New")
            feed.etag = "\"two\""
            val shrunkSummary = repo.syncEpgOnlyEnabledSources()
            assertEquals(1, shrunkSummary.failedSources)
            assertTrue(shrunkSummary.errorMessages.isNotEmpty())
            assertEquals(100, db.liveRows().size)
            assertEquals(100, db.liveRows().map { it.tvgIdLower }.toSet().size)
            assertTrue(db.liveRows().all { it.title.startsWith("Old ") })
            assertEquals("\"one\"", db.playlistSourceDao().getById(source.id)?.epgEtag)
            assertTrue(healthStore.snapshot()[source.id]?.hasHeldGuideFeed == true)

            // Immediate recheck of the SAME broken response ("\"two\"") stays HELD and never pins "\"two\"".
            sentIfNoneMatch.clear()
            val recheckSummary = repo.syncEpgOnlyEnabledSources()
            assertEquals(1, recheckSummary.failedSources)
            assertEquals(listOf<Pair<String, String?>>("/a.xml" to "\"one\""), sentIfNoneMatch)
            assertEquals(100, db.liveRows().size)
            assertEquals("\"one\"", db.playlistSourceDao().getById(source.id)?.epgEtag)

            // Even if the server responds 304, the 100 live rows remain completely intact.
            feed.force304 = true
            repo.syncEpgOnlyEnabledSources()
            assertEquals(100, db.liveRows().size)
            assertTrue(db.liveRows().all { it.title.startsWith("Old ") })

            // Recovery: full 100-station guide with "\"three\"" replaces cleanly and clears held state.
            feed.force304 = false
            feed.body = stationGuide(100, "Restored")
            feed.etag = "\"three\""
            val recoveredSummary = repo.syncEpgOnlyEnabledSources()
            assertEquals(1, recoveredSummary.syncedSources)
            assertEquals(0, recoveredSummary.failedSources)
            assertEquals(100, db.liveRows().size)
            assertTrue(db.liveRows().all { it.title.startsWith("Restored ") })
            assertEquals("\"three\"", db.playlistSourceDao().getById(source.id)?.epgEtag)
            assertFalse(healthStore.snapshot()[source.id]?.hasHeldGuideFeed == true)
        }

    @Test
    fun verifiedContractionCommitsOnDistinctPublicationElapsedWindowOrUserAccept() {
        // 1) Distinct second publication (etag v1 -> v2) confirms permanent contraction.
        withRepo("https://guide.example.com/a.xml") { db, repo, healthStore ->
            val feed = Feed(stationGuide(100, "Full"), etag = "\"v0\"").also { feeds["/a.xml"] = it }
            repo.syncAllEnabledSources()
            assertEquals(100, db.liveRows().size)

            feed.body = stationGuide(1, "Reduced")
            feed.etag = "\"v1\""
            repo.syncEpgOnlyEnabledSources()
            assertEquals(100, db.liveRows().size)
            assertTrue(healthStore.snapshot()[source.id]?.hasHeldGuideFeed == true)

            feed.etag = "\"v2\""
            val confirmed = repo.syncEpgOnlyEnabledSources()
            assertEquals(1, confirmed.syncedSources)
            assertEquals(0, confirmed.failedSources)
            assertEquals(1, db.liveRows().size)
            assertEquals("Reduced 1-0", db.liveRows().single().title)
            assertEquals("\"v2\"", db.playlistSourceDao().getById(source.id)?.epgEtag)
            assertFalse(healthStore.snapshot()[source.id]?.hasHeldGuideFeed == true)
        }

        // 2) Same reduced feed persisting >= 6h confirms permanent contraction.
        withRepo("https://guide.example.com/a.xml") { db, repo, healthStore ->
            val feed = Feed(stationGuide(100, "Full", durationSec = 10L * 3_600L), etag = "\"v0\"").also { feeds["/a.xml"] = it }
            repo.syncAllEnabledSources()
            assertEquals(100, db.liveRows().size)

            feed.body = stationGuide(1, "Reduced", durationSec = 10L * 3_600L)
            feed.etag = "\"v1\""
            repo.syncEpgOnlyEnabledSources()
            assertEquals(100, db.liveRows().size)

            virtualNowMs += GuideCoverageGuard.HELD_CONFIRMATION_MIN_AGE_MS + 60_000L
            val confirmed = repo.syncEpgOnlyEnabledSources()
            assertEquals(1, confirmed.syncedSources)
            assertEquals(1, db.liveRows().size)
            assertFalse(healthStore.snapshot()[source.id]?.hasHeldGuideFeed == true)
        }

        // 3) Explicit user acceptance commits immediately even with identical ETag & body.
        withRepo("https://guide.example.com/a.xml") { db, repo, healthStore ->
            val feed = Feed(stationGuide(100, "Full"), etag = "\"v0\"").also { feeds["/a.xml"] = it }
            repo.syncAllEnabledSources()
            assertEquals(100, db.liveRows().size)

            feed.body = stationGuide(1, "Reduced")
            feed.etag = "\"v1\""
            repo.syncEpgOnlyEnabledSources()
            assertEquals(100, db.liveRows().size)
            assertTrue(healthStore.snapshot()[source.id]?.hasHeldGuideFeed == true)

            repo.acceptHeldGuideFeed(source.id)
            val accepted = repo.syncEpgOnlyEnabledSources()
            assertEquals(1, accepted.syncedSources)
            assertEquals(1, db.liveRows().size)
            assertFalse(healthStore.snapshot()[source.id]?.hasHeldGuideFeed == true)
        }
    }

    @Test
    fun sevenDayHorizonCollapsingToOneHourWithUnchangedStationCountIsHeld() =
        withRepo("https://guide.example.com/a.xml") { db, repo, healthStore ->
            channelCount = 10
            // 10 stations x 7 days (168 1-hour programmes each) = 1,680 station-hours.
            val feed = Feed(stationGuide(10, "Week", hoursPerStation = 168), etag = "\"week1\"").also { feeds["/a.xml"] = it }
            repo.syncAllEnabledSources()
            assertEquals(1_680, db.liveRows().size)

            // Same 10 stations, but horizon collapses to 1 hour (10 station-hours).
            feed.body = stationGuide(10, "Short", hoursPerStation = 1)
            feed.etag = "\"short1\""
            val summary = repo.syncEpgOnlyEnabledSources()
            assertEquals(1, summary.failedSources)
            assertEquals(1_680, db.liveRows().size)
            assertEquals("\"week1\"", db.playlistSourceDao().getById(source.id)?.epgEtag)
            assertTrue(healthStore.snapshot()[source.id]?.hasHeldGuideFeed == true)
        }

    @Test
    fun zeroProgrammesResponsePreservesLiveGuideAndValidators() =
        withRepo("https://guide.example.com/a.xml") { db, repo, _ ->
            channelCount = 100
            val feed = Feed(stationGuide(100, "Full"), etag = "\"full\"").also { feeds["/a.xml"] = it }
            repo.syncAllEnabledSources()
            assertEquals(100, db.liveRows().size)

            feed.body = "<tv></tv>"
            feed.etag = "\"empty\""
            val summary = repo.syncEpgOnlyEnabledSources()
            assertEquals(1, summary.failedSources)
            assertEquals(100, db.liveRows().size)
            assertEquals("\"full\"", db.playlistSourceDao().getById(source.id)?.epgEtag)
        }

    @Test
    fun groupFilterChangeInvalidatesBaselineAndAcceptsReducedLineupGuide() =
        withRepo("https://guide.example.com/a.xml") { db, repo, healthStore ->
            channelCount = 100
            sportsChannelCount = 5
            val feed = Feed(stationGuide(100, "Initial"), etag = "\"g1\"").also { feeds["/a.xml"] = it }
            repo.syncAllEnabledSources()
            assertEquals(100, db.liveRows().size)

            // User restricts source to Sports group (5 channels) and refreshes
            // (mirrors SourceSyncController.persistSource resetting lastSyncReadCount on filter change).
            val current = assertNotNull(db.playlistSourceDao().getById(source.id))
            db.playlistSourceDao().upsert(
                current.copy(
                    includedGroupsJson = """["Sports"]""",
                    lastSyncReadCount = -1,
                ),
            )
            feed.body = stationGuide(5, "SportsOnly")
            feed.etag = "\"g2\""
            val summary = repo.syncAllEnabledSources()
            assertEquals(1, summary.syncedSources)
            assertEquals(0, summary.failedSources)
            assertEquals(5, db.channelDao().countForSource(source.id))
            assertEquals(5, db.liveRows().size)
            assertTrue(db.liveRows().all { it.title.startsWith("SportsOnly ") })
            assertFalse(healthStore.snapshot()[source.id]?.hasHeldGuideFeed == true)

            // Explicit baseline reset also clears stored baselines cleanly.
            repo.resetGuideBaselinesForSource(source.id)
            assertTrue(healthStore.snapshot()[source.id]?.feedBaselines.orEmpty().isEmpty())
        }

    @Test
    fun singleProgrammeCorrectionOn100ChannelFeedReplacesWithoutDuplicatesOrHold() =
        withRepo("https://guide.example.com/a.xml") { db, repo, healthStore ->
            channelCount = 100
            val baselineProgrammes = (1..100).map { i ->
                programme("news$i", "Title $i", baseNowSec, baseNowSec + 3_600L)
            }
            val feed = Feed(guide(*baselineProgrammes.toTypedArray()), etag = "\"c1\"").also { feeds["/a.xml"] = it }
            repo.syncAllEnabledSources()
            assertEquals(100, db.liveRows().size)

            // Replace only station 1's programme while keeping all 99 other stations intact.
            val corrected = baselineProgrammes.toMutableList().apply {
                this[0] = programme("news1", "Corrected 1", baseNowSec, baseNowSec + 3_600L)
            }
            feed.body = guide(*corrected.toTypedArray())
            feed.etag = "\"c2\""
            val summary = repo.syncEpgOnlyEnabledSources()
            assertEquals(1, summary.syncedSources)
            assertEquals(0, summary.failedSources)
            val rows = db.liveRows()
            assertEquals(100, rows.size)
            assertEquals("Corrected 1", rows.single { it.tvgIdLower == "news1" }.title)
            assertEquals("Title 2", rows.single { it.tvgIdLower == "news2" }.title)
            assertFalse(healthStore.snapshot()[source.id]?.hasHeldGuideFeed == true)
        }

    @Test
    fun xtreamBackupFeedTakeoverAvoidsHoldWhenBackupDeliversFullCoverage() {
        val xtSource = PlaylistSourceEntity(
            id = "xt-t01",
            name = "Xtream",
            sourceType = SourceType.XTREAM.name,
            classificationMode = ClassificationMode.CURATED_PASSTHROUGH.name,
        )
        runBlocking {
            virtualNowMs = baseNowSec * 1000L
            val db = DialbirdDatabase.buildJvmInMemoryDatabase()
            val healthStore = GuideHealthStore(storagePath = null)
            val secrets = InMemorySecretStore().apply {
                setSecrets(
                    xtSource.id,
                    SourceSecrets(
                        xtreamBaseUrl = "https://primary.example.com",
                        xtreamBackupBaseUrl = "https://backup.example.com",
                        xtreamUsername = "u",
                        xtreamPassword = "p",
                    ),
                )
            }
            try {
                db.playlistSourceDao().upsert(xtSource)
                // Pre-seed 20 channels mapped to news1..news20.
                db.channelDao().insertBatch(
                    (1..20).map { i ->
                        com.dialbird.app.data.db.ChannelEntity(
                            channelId = "xt_$i",
                            sourceId = xtSource.id,
                            streamRef = "xtream:live:$i.ts",
                            tvgId = "news$i",
                            tvgIdLower = "news$i",
                            title = "News $i",
                            visibility = "visible",
                        )
                    },
                )
                feeds["primary.example.com/xmltv.php"] = Feed(stationGuide(20, "Primary"), etag = "\"p1\"")
                feeds["backup.example.com/xmltv.php"] = Feed(stationGuide(20, "Backup"), etag = "\"b1\"")
                val repo = SyncRepository(
                    db = db,
                    secretProvider = secrets,
                    httpClient = client(""),
                    guideHealthStore = healthStore,
                ).apply { clockNowMs = { virtualNowMs } }

                assertEquals(1, repo.syncEpgOnlyEnabledSources().syncedSources)
                assertEquals(20, db.liveRows().size)

                // Primary collapses 20 -> 1, while backup delivers all 20 stations cleanly.
                feeds["primary.example.com/xmltv.php"] = Feed(stationGuide(1, "BrokenPrimary"), etag = "\"p2\"")
                feeds["backup.example.com/xmltv.php"] = Feed(stationGuide(20, "BackupFull"), etag = "\"b2\"")
                val summary = repo.syncEpgOnlyEnabledSources()
                assertEquals(1, summary.syncedSources)
                assertEquals(0, summary.failedSources)
                assertEquals(20, db.liveRows().size)
                assertTrue(db.liveRows().all { it.title.startsWith("BackupFull ") })
                assertFalse(healthStore.snapshot()[xtSource.id]?.hasHeldGuideFeed == true)
            } finally {
                db.close()
            }
        }
    }

    @Test
    fun multiFeedOverlappingPrioritiesHoldBrokenPrimaryWithoutWipingItsSlots() =
        withRepo("https://guide.example.com/a.xml,https://guide.example.com/b.xml") { db, repo, healthStore ->
            channelCount = 20
            val feedA = Feed(stationGuide(20, "High"), etag = "\"a1\"").also { feeds["/a.xml"] = it }
            val feedB = Feed(
                stationGuide(20, "Low", startSec = baseNowSec + 3_600L),
                etag = "\"b1\"",
            ).also { feeds["/b.xml"] = it }
            repo.syncAllEnabledSources()
            assertEquals(40, db.liveRows().size)

            // High-priority feed A collapses 20 -> 1 while low-priority feed B updates normally.
            feedA.body = stationGuide(1, "BrokenHigh")
            feedA.etag = "\"a2\""
            feedB.body = stationGuide(20, "LowUpdated", startSec = baseNowSec + 3_600L)
            feedB.etag = "\"b2\""
            val summary = repo.syncEpgOnlyEnabledSources()
            assertTrue(summary.errorMessages.isNotEmpty())
            assertTrue(healthStore.snapshot()[source.id]?.hasHeldGuideFeed == true)
            val rows = db.liveRows()
            assertEquals(40, rows.size)
            assertEquals(20, rows.count { it.title.startsWith("High ") })
            assertEquals(20, rows.count { it.title.startsWith("LowUpdated ") })
        }

    @Test
    fun extraEpgSourceContractionIsHeldAndRespectsUserAcceptance() =
        withRepo("https://guide.example.com/a.xml") { db, repo, healthStore ->
            channelCount = 20
            feeds["/a.xml"] = Feed("<tv></tv>")
            val extraFeed = Feed(stationGuide(20, "ExtraFull"), etag = "\"e1\"").also { feeds["/extra.xml"] = it }
            repo.syncAllEnabledSources()
            db.extraEpgSourceDao().upsert(
                ExtraEpgSourceEntity(
                    id = "extra-t01",
                    name = "Extra Guide",
                    epgUrl = "https://guide.example.com/extra.xml",
                    enabled = true,
                ),
            )
            val extraInput = listOf(
                ExtraEpgInput(id = "extra-t01", name = "Extra Guide", epgUrl = "https://guide.example.com/extra.xml"),
            )
            val first = repo.syncExtraEpgSources(extraInput).single()
            assertNull(first.error)
            assertEquals(20, first.programCount)
            assertEquals("\"e1\"", first.etag)

            // Contraction 20 -> 1 is held and preserves existing 20 rows + etag.
            extraFeed.body = stationGuide(1, "ExtraSmall")
            extraFeed.etag = "\"e2\""
            val held = repo.syncExtraEpgSources(
                listOf(extraInput.single().copy(etag = first.etag)),
            ).single()
            assertNotNull(held.error)
            assertEquals(20, held.programCount)
            assertEquals("\"e1\"", held.etag)
            assertEquals(20, db.epgProgramDao().countForSource("extra-t01"))
            val extraHealthKey = GuideHealthStore.extraEpgKey("extra-t01")!!
            assertTrue(healthStore.snapshot()[extraHealthKey]?.hasHeldGuideFeed == true)

            // User acceptance commits the reduced extra EPG cleanly.
            repo.acceptHeldGuideFeed("extra-t01")
            val accepted = repo.syncExtraEpgSources(
                listOf(extraInput.single().copy(etag = held.etag)),
            ).single()
            assertNull(accepted.error)
            assertEquals(1, accepted.programCount)
            assertEquals("\"e2\"", accepted.etag)
            assertFalse(healthStore.snapshot()[extraHealthKey]?.hasHeldGuideFeed == true)
        }

    @Test
    fun disjointAndAlternatingSingleStationFeedsNeverConfirmEachOther() =
        withRepo("https://guide.example.com/a.xml") { db, repo, healthStore ->
            val feed = Feed(stationGuide(100, "Baseline"), etag = "\"baseline\"").also { feeds["/a.xml"] = it }
            repo.syncAllEnabledSources()
            assertEquals(100, db.liveRows().map { it.tvgIdLower }.toSet().size)
            assertEquals("\"baseline\"", db.playlistSourceDao().getById(source.id)?.epgEtag)

            // Publication A: station 1 only -> HELD.
            feed.body = guide(programme("news1", "A 1", baseNowSec, baseNowSec + 3_600L))
            feed.etag = "\"A\""
            val sumA = repo.syncEpgOnlyEnabledSources()
            assertEquals(1, sumA.failedSources)
            assertEquals(100, db.liveRows().map { it.tvgIdLower }.toSet().size)
            assertTrue(healthStore.snapshot()[source.id]?.hasHeldGuideFeed == true)
            assertEquals("\"baseline\"", db.playlistSourceDao().getById(source.id)?.epgEtag)

            // Publication B: station 2 only (0% overlap with A) -> MUST STAY HELD!
            feed.body = guide(programme("news2", "B 2", baseNowSec, baseNowSec + 3_600L))
            feed.etag = "\"B\""
            val sumB = repo.syncEpgOnlyEnabledSources()
            assertEquals(1, sumB.failedSources)
            assertEquals(100, db.liveRows().map { it.tvgIdLower }.toSet().size)
            assertTrue(healthStore.snapshot()[source.id]?.hasHeldGuideFeed == true)
            assertEquals("\"baseline\"", db.playlistSourceDao().getById(source.id)?.epgEtag)

            // Alternating back to station 1 -> STILL HELD (0% overlap with held B)!
            feed.body = guide(programme("news1", "C 1", baseNowSec, baseNowSec + 3_600L))
            feed.etag = "\"C\""
            val sumC = repo.syncEpgOnlyEnabledSources()
            assertEquals(1, sumC.failedSources)
            assertEquals(100, db.liveRows().map { it.tvgIdLower }.toSet().size)
            assertTrue(healthStore.snapshot()[source.id]?.hasHeldGuideFeed == true)
            assertEquals("\"baseline\"", db.playlistSourceDao().getById(source.id)?.epgEtag)

            // Recovery: full 1..100 guide commits cleanly.
            feed.body = stationGuide(100, "Restored")
            feed.etag = "\"restored\""
            val sumRestored = repo.syncEpgOnlyEnabledSources()
            assertEquals(1, sumRestored.syncedSources)
            assertEquals(0, sumRestored.failedSources)
            assertEquals(100, db.liveRows().map { it.tvgIdLower }.toSet().size)
            assertFalse(healthStore.snapshot()[source.id]?.hasHeldGuideFeed == true)
            assertEquals("\"restored\"", db.playlistSourceDao().getById(source.id)?.epgEtag)
        }

    @Test
    fun heldConfirmationRequiresMaterialStationOverlapAndNonEmptyTrackedStationIds() {
        val heldEmptyIds = FeedGuideBaseline(
            acceptedDistinctStations = 100,
            acceptedStationHours = 100.0,
            acceptedProgramCount = 100,
            heldCandidateStations = 10,
            heldCandidateStationHours = 10.0,
            heldCandidateProgramCount = 10,
            heldCandidateFingerprint = "10:10:100",
            heldCandidateValidator = "\"v1\"|",
            heldCandidateBodyDigest = "d1",
            heldAtEpochMs = 1_000L,
            heldCandidateStationIds = emptyList(),
        )
        val incomingTen = FeedCoverageMetrics(
            distinctStations = 10,
            stationHours = 10.0,
            programCount = 10,
            fingerprint = "10:10:100",
            bodyDigest = "d2",
            stationDigest = GuideCoverageGuard.computeStationDigest((1..10).map { "news$it" }.sorted()),
            stationIds = (1..10).map { "news$it" }.sorted(),
        )
        assertFalse(
            GuideCoverageGuard.isCompatibleHeldConfirmation(heldEmptyIds, incomingTen, "\"v2\"|", 2_000L),
            "Legacy/empty heldCandidateStationIds must never confirm a contraction when heldCandidateStations > 0",
        )

        val prevIds = (1..10).map { "news$it" }.sorted()
        val heldWithIds = heldEmptyIds.copy(
            heldCandidateStationIds = prevIds,
            heldCandidateStationDigest = GuideCoverageGuard.computeStationDigest(prevIds),
        )
        // 4/10 overlap (40%) -> below 50% threshold -> stays held.
        val lowOverlapIds = ((1..4).map { "news$it" } + (11..16).map { "news$it" }).sorted()
        val lowOverlap = incomingTen.copy(
            stationIds = lowOverlapIds,
            stationDigest = GuideCoverageGuard.computeStationDigest(lowOverlapIds),
        )
        assertFalse(GuideCoverageGuard.isCompatibleHeldConfirmation(heldWithIds, lowOverlap, "\"v2\"|", 2_000L))

        // 5/10 overlap (50%) with changed validator -> meets threshold -> confirms.
        val halfOverlapIds = ((1..5).map { "news$it" } + (11..15).map { "news$it" }).sorted()
        val halfOverlap = incomingTen.copy(
            stationIds = halfOverlapIds,
            stationDigest = GuideCoverageGuard.computeStationDigest(halfOverlapIds),
        )
        assertTrue(GuideCoverageGuard.isCompatibleHeldConfirmation(heldWithIds, halfOverlap, "\"v2\"|", 2_000L))

        // Empty incoming identity must also fail closed even when distinctStations > 0.
        val emptyIncoming = incomingTen.copy(stationIds = emptyList(), stationDigest = "", stationSketch = "")
        assertFalse(GuideCoverageGuard.hasMaterialStationOverlap(heldWithIds, emptyIncoming))
    }

    @Test
    fun minHashSketchPreventsFalseConfirmAndFalseHoldAbove256Stations() {
        // B-H6 False-confirm case: 456 held (aaa001..aaa256 + b001..b200) vs 456 incoming (aaa001..aaa128 + z001..z328).
        // True overlap = 128/456 = 28% (<50%); old alphabetical .take(256) falsely returned true (128/256 = 50%).
        val heldFalseConfirmIds = ((1..256).map { "aaa${it.toString().padStart(3, '0')}" } +
            (1..200).map { "b${it.toString().padStart(3, '0')}" }).sorted()
        val incFalseConfirmIds = ((1..128).map { "aaa${it.toString().padStart(3, '0')}" } +
            (1..328).map { "z${it.toString().padStart(3, '0')}" }).sorted()
        val heldFc = FeedGuideBaseline(
            acceptedDistinctStations = 1000,
            acceptedStationHours = 1000.0,
            acceptedProgramCount = 1000,
            heldCandidateStations = heldFalseConfirmIds.size,
            heldCandidateStationHours = 456.0,
            heldCandidateProgramCount = 456,
            heldCandidateFingerprint = "456:456:4560",
            heldCandidateValidator = "\"v1\"|",
            heldCandidateBodyDigest = "d1",
            heldAtEpochMs = 1_000L,
            heldCandidateStationDigest = GuideCoverageGuard.computeStationDigest(heldFalseConfirmIds),
            heldCandidateStationSketch = StationOverlapSketch.encode(heldFalseConfirmIds),
        )
        val incFc = FeedCoverageMetrics(
            distinctStations = incFalseConfirmIds.size,
            stationHours = 456.0,
            programCount = 456,
            fingerprint = "456:456:4560",
            bodyDigest = "d2",
            stationDigest = GuideCoverageGuard.computeStationDigest(incFalseConfirmIds),
            stationSketch = StationOverlapSketch.encode(incFalseConfirmIds),
        )
        assertFalse(
            GuideCoverageGuard.hasMaterialStationOverlap(heldFc, incFc),
            "28% overlap across 456 stations must NEVER confirm a contraction",
        )

        // B-H6 False-hold case: 500 held (b001..b500) vs 500 incoming (a001..a200 + b001..b300).
        // True overlap = 300/500 = 60% (>=50%); old alphabetical .take(256) falsely held (56/256 = 21.8%).
        val heldFalseHoldIds = (1..500).map { "b${it.toString().padStart(3, '0')}" }
        val incFalseHoldIds = ((1..200).map { "a${it.toString().padStart(3, '0')}" } +
            (1..300).map { "b${it.toString().padStart(3, '0')}" }).sorted()
        val heldFh = heldFc.copy(
            heldCandidateStations = heldFalseHoldIds.size,
            heldCandidateStationHours = 500.0,
            heldCandidateProgramCount = 500,
            heldCandidateStationDigest = GuideCoverageGuard.computeStationDigest(heldFalseHoldIds),
            heldCandidateStationSketch = StationOverlapSketch.encode(heldFalseHoldIds),
        )
        val incFh = incFc.copy(
            distinctStations = incFalseHoldIds.size,
            stationHours = 500.0,
            programCount = 500,
            stationDigest = GuideCoverageGuard.computeStationDigest(incFalseHoldIds),
            stationSketch = StationOverlapSketch.encode(incFalseHoldIds),
        )
        assertTrue(
            GuideCoverageGuard.hasMaterialStationOverlap(heldFh, incFh),
            "60% overlap across 500 stations must confirm a permanent contraction",
        )

        // Cross-boundary e1: (60 stations) vs m1: (66 stations, 50 shared -> 50/66 = 75.8% overlap) must confirm.
        val e1Ids = (1..60).map { "st$it" }
        val m1Ids = (11..76).map { "st$it" }
        assertTrue(
            StationOverlapSketch.hasMaterialOverlap(
                sketchA = StationOverlapSketch.encode(e1Ids),
                countA = e1Ids.size,
                sketchB = StationOverlapSketch.encode(m1Ids),
                countB = m1Ids.size,
            ),
        )
    }

    @Test
    fun guideHealthStoreCompactsOversizedLegacyFileWithoutWipingUnrelatedSources() {
        val tempDir = java.nio.file.Files.createTempDirectory("dialbird-t01-health-").toFile()
        try {
            val file = java.io.File(tempDir, GuideHealthStore.FILE_NAME)
            val path = file.absolutePath.toPath()
            val hugeIds = (1..256).map { "channel-station-long-id-$it.us-east" }
            // Write a >256 KiB legacy JSON file with 60 entries containing raw 256-ID arrays.
            val legacyEntries = (1..60).map { idx ->
                SourceGuideHealthEntry(
                    sourceId = "src-$idx",
                    sourceName = "Source $idx",
                    hasHeldGuideFeed = true,
                    updatedAtMs = 1_000L + idx,
                    feedBaselines = mapOf(
                        "0" to FeedGuideBaseline(
                            acceptedDistinctStations = 500,
                            acceptedStationHours = 500.0,
                            acceptedProgramCount = 500,
                            heldCandidateStations = 256,
                            heldCandidateStationHours = 256.0,
                            heldCandidateProgramCount = 256,
                            heldCandidateFingerprint = "256:256:2560",
                            heldAtEpochMs = 2_000L + idx,
                            heldCandidateStationIds = hugeIds,
                        ),
                    ),
                )
            }
            val oversizedText = Json { encodeDefaults = true }.encodeToString(legacyEntries)
            assertTrue(oversizedText.encodeToByteArray().size > GuideHealthStore.MAX_DISK_BYTES)
            file.writeText(oversizedText)

            val reloaded = GuideHealthStore(storagePath = path)
            val snap = reloaded.snapshot()
            assertEquals(60, snap.size, "Oversized legacy file must compact and retain all entries")
            assertTrue(file.length() <= GuideHealthStore.MAX_DISK_BYTES, "Compacted file must fit <= 256 KiB")
            val sampleBaseline = assertNotNull(snap["src-1"]?.feedBaselines?.get("0"))
            assertTrue(sampleBaseline.heldCandidateStationSketch.isNotBlank())
            assertTrue(sampleBaseline.heldCandidateStationIds.isEmpty())
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun guideHealthPolicyPreservesDepthAndLogoDiagnosticsAcrossErrorBranchesAndAggregatesExtraDepth() {
        val src = PlaylistSourceEntity(
            id = "s1",
            name = "Src 1",
            sourceType = SourceType.M3U_PLAYLIST.name,
            classificationMode = ClassificationMode.CURATED_PASSTHROUGH.name,
            lastSyncEpochSec = 1_000L,
            lastSyncChannelCount = 10,
            lastSyncEpgCount = 0,
        )
        val extra = ExtraEpgSourceEntity(
            id = "ex1",
            name = "Extra 1",
            epgUrl = "https://guide.example.com/ex.xml",
            enabled = true,
        )
        val logos = LogoDiagnosticsSummary(totalVisibleChannels = 10, missingLogoUrlCount = 4, logoLoadFailureCount = 1)
        val srcEntry = SourceGuideHealthEntry(
            sourceId = "s1",
            sourceName = "Src 1",
            epgConfigured = true,
            lastGuideAttemptEpochSec = 1_000L,
            programsParsedRaw = 100,
            programsKept = 0,
            programsUnmatchedChannel = 100,
            depthMetrics = GuideDepthMetrics(onNowCount = 2),
            logoDiagnostics = logos,
        )
        val extraEntry = SourceGuideHealthEntry(
            sourceId = GuideHealthStore.extraEpgKey("ex1")!!,
            sourceName = "Extra 1",
            depthMetrics = GuideDepthMetrics(onNowCount = 3, inferredEndCount = 1),
        )
        val unmatched = GuideHealthPolicy.evaluate(
            enabledSources = listOf(src),
            entriesBySourceId = mapOf("s1" to srcEntry, extraEntry.sourceId to extraEntry),
            extraEpgSources = listOf(extra),
            totalVisibleChannels = 10,
            totalGuidePrograms = 0,
            isSyncing = false,
            nowEpochSec = 1_000L,
        )
        assertEquals(GuideHealthStatus.NO_CHANNELS_MATCHED, unmatched.status)
        assertEquals(logos, unmatched.logoDiagnostics)
        assertEquals(GuideDepthMetrics(onNowCount = 5, inferredEndCount = 1), unmatched.depthMetrics)

        val noGuideEntry = srcEntry.copy(epgConfigured = false, programsParsedRaw = 0, programsUnmatchedChannel = 0)
        val noGuide = GuideHealthPolicy.evaluate(
            enabledSources = listOf(src),
            entriesBySourceId = mapOf("s1" to noGuideEntry),
            extraEpgSources = emptyList(),
            totalVisibleChannels = 10,
            totalGuidePrograms = 0,
            isSyncing = false,
            nowEpochSec = 1_000L,
        )
        assertEquals(GuideHealthStatus.NO_GUIDE_CONFIGURED, noGuide.status)
        assertEquals(logos, noGuide.logoDiagnostics)
        assertEquals(2, noGuide.depthMetrics.onNowCount)

        val staleZeroEntry = srcEntry.copy(lastGuideSuccessEpochSec = 900L, programsParsedRaw = 0, programsUnmatchedChannel = 0)
        val staleZero = GuideHealthPolicy.evaluate(
            enabledSources = listOf(src),
            entriesBySourceId = mapOf("s1" to staleZeroEntry, extraEntry.sourceId to extraEntry),
            extraEpgSources = listOf(extra),
            totalVisibleChannels = 10,
            totalGuidePrograms = 0,
            isSyncing = false,
            nowEpochSec = 1_000L,
        )
        assertEquals(GuideHealthStatus.GUIDE_STALE, staleZero.status)
        assertEquals(logos, staleZero.logoDiagnostics)
        assertEquals(5, staleZero.depthMetrics.onNowCount)
    }
}
