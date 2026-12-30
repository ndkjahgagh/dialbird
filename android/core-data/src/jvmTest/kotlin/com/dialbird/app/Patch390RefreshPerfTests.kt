package com.dialbird.app

import androidx.room.useReaderConnection
import androidx.room.useWriterConnection
import androidx.sqlite.execSQL
import com.dialbird.app.data.config.InMemorySecretStore
import com.dialbird.app.data.config.SourceSecrets
import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.ChannelPrefEntity
import com.dialbird.app.data.db.ClassificationMode
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.EpgProgramEntity
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.db.SourceType
import com.dialbird.app.data.db.createSchemaDatabase
import com.dialbird.app.data.ingest.GuideHealthStore
import com.dialbird.app.data.ingest.IptvHttpClient
import com.dialbird.app.data.ingest.M3uStreamParser
import com.dialbird.app.data.ingest.PureXmltvPullParser
import com.dialbird.app.data.ingest.SourceGroupFilter
import com.dialbird.app.data.ingest.StreamingXmlCharReader
import com.dialbird.app.data.ingest.SyncRepository
import com.dialbird.app.data.ingest.XmlDecodedEncoding
import com.dialbird.app.data.ingest.XmltvPullCallbacks
import com.dialbird.app.data.ingest.XmltvStreamParser
import com.dialbird.app.data.mapping.EffectiveGuideIdResolver
import com.dialbird.app.data.mapping.MappedChannelCandidate
import com.dialbird.app.data.mapping.SmartChannelMapper
import com.dialbird.app.data.mapping.TitleOptimizer
import com.dialbird.app.data.mapping.TitleOptimizerConfig
import com.dialbird.app.sports.EpgSelectionPolicy
import com.dialbird.app.sports.GuideSummaryCache
import com.dialbird.app.sports.SportsChannelMatcher
import com.dialbird.app.sports.UserMarketPrefs
import java.net.InetAddress
import java.nio.file.Files
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import okhttp3.Dns
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import okio.IOException

class Patch390RefreshPerfTests {

    private val xmltvFormatter = DateTimeFormatter.ofPattern("yyyyMMddHHmmss Z").withZone(ZoneOffset.UTC)

    private fun xmltvTs(epochSec: Long): String = xmltvFormatter.format(Instant.ofEpochSecond(epochSec))

    private suspend fun queryTexts(db: DialbirdDatabase, sql: String, column: Int = 0): List<String> {
        val out = ArrayList<String>()
        db.useReaderConnection { conn ->
            conn.usePrepared(sql) { stmt ->
                while (stmt.step()) out.add(stmt.getText(column))
            }
        }
        return out
    }

    private fun mockHttpClient(responder: (okhttp3.Request) -> Response): IptvHttpClient = IptvHttpClient(
        OkHttpClient.Builder()
            .dns(object : Dns {
                override fun lookup(hostname: String): List<InetAddress> =
                    listOf(InetAddress.getByAddress(hostname, byteArrayOf(93.toByte(), 184.toByte(), 216.toByte(), 34)))
            })
            .addInterceptor { chain -> responder(chain.request()) }
            .build(),
    )

    @Test
    fun migration19To20ReplacesEpgIndexesAddsRawLineupDigestAndPreservesRows(): Unit = runBlocking {
        val dir = Files.createTempDirectory("dialbird-mig-19-20-").toFile()
        val dbFile = dir.resolve("dialbird.db")
        try {
            createSchemaDatabase(dbFile, 19) { conn ->
                val v19Indexes = HashSet<String>()
                conn.prepare("PRAGMA index_list(`epg_programs`)").use { stmt ->
                    while (stmt.step()) v19Indexes.add(stmt.getText(1))
                }
                assertTrue(
                    "index_epg_programs_tvgIdLower_startEpochSec_endEpochSec" in v19Indexes,
                    "v19 should contain legacy EPG index: $v19Indexes",
                )
                conn.execSQL(
                    "INSERT INTO playlist_sources (id, name, sourceType, classificationMode, priority, maxConnections, " +
                        "includeUnmatchedGroups, includeSportsReplayVod, userAgent, epgOffsetMinutes, enabled, lastSyncEpochSec, " +
                        "lastSyncChannelCount, lastSyncEpgCount, lastSyncError, playlistEtag, playlistLastModified, epgEtag, " +
                        "epgLastModified, serverTimezone, lineupDigest) VALUES " +
                        "('src1', 'Main', 'M3U_PLAYLIST', 'CURATED_PASSTHROUGH', 1, 2, 0, 0, '', 0, 1, 1000, 1, 1, '', '', '', '', '', 'UTC', '1:abc'), " +
                        "('srcXt', 'Xtream', 'XTREAM', 'CURATED_PASSTHROUGH', 2, 2, 0, 0, '', 0, 1, 1000, 1, 1, '', '', '', '', '', 'UTC', '2:xt')",
                )
                conn.execSQL(
                    "INSERT INTO epg_programs (sourceId, tvgIdLower, startEpochSec, endEpochSec, title, subtitle, description, " +
                        "category, isLive, isNew, iconUrl, normBlob, isSpecificMatchup, feedKey) VALUES " +
                        "('src1', 'espn.us', 1000, 4600, 'SportsCenter', '', '', 'Sports', 1, 0, '', 'sportscenter', 0, 7)",
                )
            }
            val db = DialbirdDatabase.buildJvmDatabase(dbFile)
            try {
                assertEquals(listOf("23"), queryTexts(db, "PRAGMA user_version"))
                val epgIndexes = queryTexts(
                    db,
                    "SELECT name FROM sqlite_master WHERE type = 'index' AND tbl_name = 'epg_programs' AND sql IS NOT NULL",
                ).toSet()
                assertFalse("index_epg_programs_tvgIdLower_startEpochSec_endEpochSec" in epgIndexes)
                assertTrue("index_epg_programs_tvgIdLower_endEpochSec_startEpochSec_sourceId" in epgIndexes)
                assertTrue("index_epg_programs_sourceId_endEpochSec_tvgIdLower" in epgIndexes)

                val migratedSource = assertNotNull(db.playlistSourceDao().getById("src1"))
                assertEquals("", migratedSource.rawLineupDigest)
                // MIGRATION_22_23 clears M3U/Dispatcharr lineup validators once so existing playlists backfill catchupDisabled (T02).
                assertEquals("", migratedSource.lineupDigest)
                val migratedXtream = assertNotNull(db.playlistSourceDao().getById("srcXt"))
                assertEquals("2:xt", migratedXtream.lineupDigest)

                val progs = db.epgProgramDao().getSlimProgramsForTvgsInWindow(listOf("espn.us"), 0L, 10_000L)
                assertEquals(1, progs.size)
                assertEquals("SportsCenter", progs.single().title)
                assertEquals(7L, progs.single().feedKey)
            } finally {
                db.close()
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun v20CoveringIndexesUsedByHotEpgQueries(): Unit = runBlocking {
        val db = DialbirdDatabase.buildJvmInMemoryDatabase()
        try {
            db.playlistSourceDao().upsert(
                PlaylistSourceEntity("src1", "Primary", SourceType.M3U_PLAYLIST.name, ClassificationMode.CURATED_PASSTHROUGH.name, priority = 1),
            )
            db.playlistSourceDao().upsert(
                PlaylistSourceEntity("src2", "Secondary", SourceType.M3U_PLAYLIST.name, ClassificationMode.CURATED_PASSTHROUGH.name, priority = 2),
            )
            val rows = ArrayList<EpgProgramEntity>(200)
            for (ch in 0 until 20) {
                for (slot in 0 until 10) {
                    val start = 1_750_000_000L + slot * 3_600L
                    rows.add(
                        EpgProgramEntity(
                            sourceId = if (ch % 2 == 0) "src1" else "src2",
                            tvgIdLower = "ch$ch.us",
                            startEpochSec = start,
                            endEpochSec = start + 3_600L,
                            title = "Show $ch-$slot",
                        ),
                    )
                }
            }
            db.epgProgramDao().insertBatch(rows)
            db.useReaderConnection { conn ->
                conn.usePrepared("ANALYZE") { it.step() }
            }

            val pairsPlan = queryTexts(
                db,
                "EXPLAIN QUERY PLAN SELECT DISTINCT tvgIdLower, sourceId FROM epg_programs " +
                    "WHERE tvgIdLower IN ('ch0.us','ch1.us') AND endEpochSec > 1750000000 AND startEpochSec < 1750036000",
                column = 3,
            ).joinToString(" | ")
            assertTrue(
                "COVERING INDEX index_epg_programs_tvgIdLower_endEpochSec_startEpochSec_sourceId" in pairsPlan,
                "Expected covering index for pairs query, got: $pairsPlan",
            )

            val supplyPlan = queryTexts(
                db,
                "EXPLAIN QUERY PLAN SELECT tvgIdLower, sourceId, MAX(endEpochSec) AS maxEndEpochSec FROM epg_programs " +
                    "WHERE tvgIdLower IN ('ch0.us','ch1.us') AND endEpochSec > 1750000000 AND startEpochSec < 1750036000 " +
                    "GROUP BY tvgIdLower, sourceId",
                column = 3,
            ).joinToString(" | ")
            assertTrue(
                "COVERING INDEX index_epg_programs_tvgIdLower_endEpochSec_startEpochSec_sourceId" in supplyPlan,
                "Expected covering index for supply query, got: $supplyPlan",
            )

            val maxEndPlan = queryTexts(
                db,
                "EXPLAIN QUERY PLAN SELECT MAX(endEpochSec) FROM epg_programs WHERE sourceId = 'src1'",
                column = 3,
            ).joinToString(" | ")
            assertTrue(
                "index_epg_programs_sourceId_endEpochSec_tvgIdLower" in maxEndPlan,
                "Expected sourceId covering index for MAX(endEpochSec), got: $maxEndPlan",
            )

            val activeDistinctPlan = queryTexts(
                db,
                "EXPLAIN QUERY PLAN SELECT DISTINCT tvgIdLower FROM epg_programs WHERE endEpochSec >= 1750000000 " +
                    "AND (sourceId IN (SELECT id FROM playlist_sources WHERE enabled = 1) " +
                    "OR sourceId IN (SELECT id FROM extra_epg_sources WHERE enabled = 1))",
                column = 3,
            ).joinToString(" | ")
            assertTrue(
                "COVERING INDEX" in activeDistinctPlan && "epg_programs" in activeDistinctPlan,
                "Expected covering index for getActiveDistinctTvgIds, got: $activeDistinctPlan",
            )

            val slimWindowPlan = queryTexts(
                db,
                "EXPLAIN QUERY PLAN SELECT e.id, e.sourceId, e.tvgIdLower, e.startEpochSec, e.endEpochSec, e.title, e.subtitle, " +
                    "'' AS description, e.category, e.isLive, e.isNew, '' AS iconUrl, '' AS normBlob, " +
                    "e.isSpecificMatchup, e.feedKey, e.catchupId, " +
                    "e.contentRating, e.isPreviouslyShown, e.isPremiere, '' AS originalAirDate " +
                    "FROM epg_programs e " +
                    "LEFT JOIN playlist_sources s ON e.sourceId = s.id " +
                    "LEFT JOIN extra_epg_sources x ON e.sourceId = x.id " +
                    "WHERE (s.enabled = 1 OR x.enabled = 1) AND e.tvgIdLower IN ('ch0.us','ch1.us') " +
                    "AND e.endEpochSec > 1750000000 AND e.startEpochSec < 1750036000",
                column = 3,
            ).joinToString(" | ")
            assertTrue(
                "index_epg_programs_tvgIdLower_endEpochSec_startEpochSec_sourceId" in slimWindowPlan,
                "Expected new index for slim window query, got: $slimWindowPlan",
            )
            assertFalse(
                "USE TEMP B-TREE FOR ORDER BY" in slimWindowPlan,
                "Slim window query should not build a temp B-tree for ORDER BY: $slimWindowPlan",
            )
        } finally {
            db.close()
        }
    }

    @Test
    fun xmltvPurePullParserSkipsRejectedSubtreesAndHandlesEdgeSyntax(): Unit = runBlocking {
        val now = 1_750_000_000L
        val xml = buildString {
            append("""<tv>""")
            // Rejected programme with nested tags, CDATA containing </programme>, comment containing </programme>, and '>' inside attr
            append("""<programme channel="ignored.us" start="${xmltvTs(now)}" stop="${xmltvTs(now + 3600)}">""")
            append("""<title lang="en>fr">Ignored Title</title>""")
            append("""<desc><![CDATA[fake </programme> inside cdata]]></desc>""")
            append("""<!-- fake </programme> inside comment -->""")
            append("""<sub-title>Nested &amp; skipped</sub-title>""")
            append("""</programme>""")
            // Damaged unclosed rejected programme followed immediately by an accepted programme
            append("""<programme channel="ignored2.us" start="${xmltvTs(now)}" stop="${xmltvTs(now + 3600)}"><title>Unclosed</title>""")
            append("""<programme channel="kept.us" start="${xmltvTs(now)}" stop="${xmltvTs(now + 3600)}">""")
            append("""<title>Real News</title><desc>Details &amp; More</desc></programme>""")
            append("""</tv>""")
        }

        val rows = ArrayList<EpgProgramEntity>()
        val stats = XmltvStreamParser.parseAndStreamBatchesAsync(
            source = Buffer().writeUtf8(xml),
            sourceId = "src1",
            activeTvgIdsLower = setOf("kept.us"),
            windowStartEpochSec = now - 3600,
            windowEndEpochSec = now + 7200,
        ) { rows.addAll(it) }

        assertEquals(1, stats.programsKept)
        assertEquals(1, rows.size)
        assertEquals("Real News", rows.single().title)
        assertEquals("Details & More", rows.single().description)

        // Verify truncated document inside a skipped subtree still throws IOException.
        val truncatedXml = """<tv><programme channel="ignored.us" start="${xmltvTs(now)}" stop="${xmltvTs(now + 3600)}"><title>Cut off"""
        assertFailsWith<IOException> {
            PureXmltvPullParser(StreamingXmlCharReader(Buffer().writeUtf8(truncatedXml), XmlDecodedEncoding.Utf8)).parse(
                object : XmltvPullCallbacks {
                    override fun shouldSkipElement(tagLower: String): Boolean = tagLower == "programme"
                    override fun onStartElement(
                        tagLower: String,
                        attrId: String?,
                        attrChannel: String?,
                        attrStart: String?,
                        attrStop: String?,
                        attrSrc: String?,
                        attrCatchupId: String?,
                        attrSystem: String?,
                    ) {}
                    override fun onCharacters(text: String) {}
                    override fun onEndElement(tagLower: String) {}
                },
            )
        }
        Unit
    }

    @Test
    fun xmltvRd13PreservesOriginalRawSpellingAcrossOpenRowFlush(): Unit = runBlocking {
        val now = 1_750_000_000L
        // RD-13: An open-ended overlapping programme from an alternate spelling ("espn.us") must keep its own
        // rawSpelling when flushed at EOF (even though a later expired programme uses the primary spelling "ESPN.US"),
        // so it does NOT clip the primary spelling's programme.
        val xml = buildString {
            append("""<tv>""")
            append("""<programme channel="ESPN.US" start="${xmltvTs(now)}" stop="${xmltvTs(now + 7200)}"><title>Primary Block</title></programme>""")
            append("""<programme channel="espn.us" start="${xmltvTs(now + 1800)}"><title>Alt Overlapping Open</title></programme>""")
            append("""<programme channel="ESPN.US" start="${xmltvTs(now - 86400 * 10)}" stop="${xmltvTs(now - 86400 * 10 + 3600)}"><title>Expired Primary</title></programme>""")
            append("""</tv>""")
        }
        val rows = ArrayList<EpgProgramEntity>()
        val stats = XmltvStreamParser.parseAndStreamBatchesAsync(
            source = Buffer().writeUtf8(xml),
            sourceId = "src1",
            activeTvgIdsLower = setOf("espn.us"),
            windowStartEpochSec = now - 3600,
            windowEndEpochSec = now + 10_800,
        ) { rows.addAll(it) }

        assertEquals(1, stats.programsKept)
        assertEquals(listOf("Primary Block"), rows.map { it.title })
        assertEquals(now + 7200, rows[0].endEpochSec)
    }

    @Test
    fun xmltvTargetSlotsHandlesUnsortedAndOverlappingFeed(): Unit = runBlocking {
        val now = 1_750_000_000L
        // Deliberately reversed order + duplicate start + overlapping program
        val xml = buildString {
            append("""<tv>""")
            append("""<programme channel="ch1" start="${xmltvTs(now + 7200)}" stop="${xmltvTs(now + 10800)}"><title>Third</title></programme>""")
            append("""<programme channel="ch1" start="${xmltvTs(now)}" stop="${xmltvTs(now + 3600)}"><title>First</title></programme>""")
            append("""<programme channel="ch1" start="${xmltvTs(now)}" stop="${xmltvTs(now + 3600)}"><title>First Dup</title></programme>""")
            append("""<programme channel="ch1" start="${xmltvTs(now + 3600)}" stop="${xmltvTs(now + 7200)}"><title>Second</title></programme>""")
            append("""</tv>""")
        }
        val rows = ArrayList<EpgProgramEntity>()
        val stats = XmltvStreamParser.parseAndStreamBatchesAsync(
            source = Buffer().writeUtf8(xml),
            sourceId = "src1",
            activeTvgIdsLower = setOf("ch1"),
            windowStartEpochSec = now - 3600,
            windowEndEpochSec = now + 14_400,
        ) { rows.addAll(it) }

        assertEquals(3, stats.programsKept)
        assertEquals(setOf("First", "Second", "Third"), rows.map { it.title }.toSet())
    }

    @Test
    fun m3uDeferredExtinfRejectsVodFastAndPreservesFiniteDurationRadio() {
        val m3u = """
            #EXTM3U
            #EXTINF:180 tvg-id="jazz.fm" radio="true" group-title="Radio",Jazz FM
            https://cdn.example.com/radio/jazz.aac
            #EXTINF:5400 tvg-id="vod1" group-title="Movies",Action Movie
            https://cdn.example.com/movie/12345.mp4
            #EXTINF:-1 tvg-id="news.us" group-title="News",Live News HD
            https://cdn.example.com/live/news.ts
            #EXTINF:120 tvg-id="nonradio" group-title="Clips",Short Clip
            https://cdn.example.com/live/clip.ts
        """.trimIndent()
        val redactionCtx = StreamUrlResolver.buildRedactionContext("src1", SourceSecrets())
        val accepted = ArrayList<MappedChannelCandidate>()
        M3uStreamParser.parseStreaming(
            text = m3u,
            redactionCtx = redactionCtx,
            allowPrivateLan = false,
        ) { accepted.add(it) }

        assertEquals(listOf("Jazz FM", "Live News HD"), accepted.map { it.title })
        assertEquals(listOf("jazz.fm", "news.us"), accepted.map { it.tvgId })
    }

    @Test
    fun r1aR1bRawLineupDigestShortCircuitsUnchangedM3uAndRetainsInstalledIdsAcrossMutation(): Unit = runBlocking {
        val db = DialbirdDatabase.buildJvmInMemoryDatabase()
        try {
            val source = PlaylistSourceEntity(
                id = "m3u-r1b",
                name = "Large M3U",
                sourceType = SourceType.M3U_PLAYLIST.name,
                classificationMode = ClassificationMode.CURATED_PASSTHROUGH.name,
            )
            db.playlistSourceDao().upsert(source)
            val secrets = InMemorySecretStore().apply {
                setSecrets(source.id, SourceSecrets(playlistUrl = "https://provider.example.com/list.m3u"))
            }

            fun buildPlaylist(tokenFor550: String, titleFor599: String): String = buildString {
                append("#EXTM3U\n")
                for (i in 0 until 600) {
                    val title = if (i == 599) titleFor599 else "Channel $i"
                    val query = if (i == 550) "?token=$tokenFor550" else ""
                    append("#EXTINF:-1 tvg-id=\"ch$i\" group-title=\"General\",$title\n")
                    append("https://cdn.example.com/live/$i.ts$query\n")
                }
            }

            var activeBody = buildPlaylist(tokenFor550 = "tokA", titleFor599 = "Channel 599")
            val http = mockHttpClient { req ->
                Response.Builder()
                    .request(req)
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    // Intentionally omit ETag / Last-Modified so rawLineupDigest handles unchanged detection.
                    .body(activeBody.toResponseBody("text/plain".toMediaType()))
                    .build()
            }
            val repo = SyncRepository(db = db, secretProvider = secrets, httpClient = http)

            // 1) Initial full import
            val rev0 = SyncRepository.catalogRevision.value
            val sum1 = repo.syncAllEnabledSources()
            assertEquals(1, sum1.syncedSources)
            assertEquals(rev0 + 1, SyncRepository.catalogRevision.value)
            assertEquals(600, db.channelDao().countForSource(source.id))
            val savedSrc1 = assertNotNull(db.playlistSourceDao().getById(source.id))
            assertTrue(savedSrc1.rawLineupDigest.startsWith("v1|600|"), "Expected rawLineupDigest populated: ${savedSrc1.rawLineupDigest}")

            val ch550Before = assertNotNull(db.channelDao().getBySource(source.id).firstOrNull { it.tvgId == "ch550" })

            // 2) Identical playlist without HTTP validators: rawLineupDigest short-circuits cleanly!
            val rev1 = SyncRepository.catalogRevision.value
            val sum2 = repo.syncAllEnabledSources()
            assertEquals(1, sum2.syncedSources)
            assertEquals(rev1, SyncRepository.catalogRevision.value, "Identical M3U must not bump catalogRevision")
            assertEquals(600, db.channelDao().countForSource(source.id))

            // 3) Mutate past first 500-row prefix: rotate URL query token on ch550 AND rename ch599
            activeBody = buildPlaylist(tokenFor550 = "tokB", titleFor599 = "Channel 599 Renamed")
            val rev2 = SyncRepository.catalogRevision.value
            val sum3 = repo.syncAllEnabledSources()
            assertEquals(1, sum3.syncedSources)
            assertEquals(rev2 + 1, SyncRepository.catalogRevision.value)
            val allAfter = db.channelDao().getBySource(source.id)
            assertEquals(600, allAfter.size)
            val ch550After = assertNotNull(allAfter.firstOrNull { it.tvgId == "ch550" })
            assertEquals(ch550Before.channelId, ch550After.channelId, "Token rotation past prefix must retain installedId")
            val ch599After = assertNotNull(allAfter.firstOrNull { it.tvgId == "ch599" })
            assertEquals("Channel 599 Renamed", ch599After.title)
        } finally {
            db.close()
        }
    }

    @Test
    fun b1LiveEventsOnlySourceWithZeroRescuedDoesNotMarkLineupAdjusted(): Unit = runBlocking {
        val db = DialbirdDatabase.buildJvmInMemoryDatabase()
        try {
            val source = PlaylistSourceEntity(
                id = "events-only",
                name = "PPV Source",
                sourceType = SourceType.M3U_PLAYLIST.name,
                classificationMode = ClassificationMode.RAW_PROVIDER_SMART_FILTER.name,
            )
            db.playlistSourceDao().upsert(source)
            val secrets = InMemorySecretStore().apply {
                setSecrets(source.id, SourceSecrets(playlistUrl = "https://provider.example.com/events.m3u"))
            }
            val eventsM3u = """
                #EXTM3U
                #EXTINF:-1 tvg-id="ppv1" group-title="US PPV Events",UFC 320 Fight Night Live
                https://cdn.example.com/live/ppv1.ts
                #EXTINF:-1 tvg-id="ppv2" group-title="US PPV Events",Lakers vs Celtics Live
                https://cdn.example.com/live/ppv2.ts
            """.trimIndent()
            val http = mockHttpClient { req ->
                Response.Builder()
                    .request(req)
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(eventsM3u.toResponseBody("text/plain".toMediaType()))
                    .build()
            }
            val repo = SyncRepository(db = db, secretProvider = secrets, httpClient = http)
            val res1 = repo.syncAllEnabledSources()
            assertEquals(1, res1.syncedSources)
            val stored = assertNotNull(db.playlistSourceDao().getById(source.id))
            assertFalse(
                stored.lineupDigest.startsWith("~"),
                "RD-R7: Zero rescued rows must NOT mark lineupDigest adjusted: ${stored.lineupDigest}",
            )
            val revBefore = SyncRepository.catalogRevision.value
            val res2 = repo.syncAllEnabledSources()
            assertEquals(1, res2.syncedSources)
            assertEquals(revBefore, SyncRepository.catalogRevision.value)
        } finally {
            db.close()
        }
    }

    @Test
    fun b5PostCommitCatalogPublicationAndDeferredFtsDeleteSource(): Unit = runBlocking {
        val db = DialbirdDatabase.buildJvmInMemoryDatabase()
        try {
            val srcA = PlaylistSourceEntity("srcA", "Alpha", SourceType.M3U_PLAYLIST.name, ClassificationMode.CURATED_PASSTHROUGH.name, priority = 1)
            val srcB = PlaylistSourceEntity("srcB", "Beta", SourceType.M3U_PLAYLIST.name, ClassificationMode.CURATED_PASSTHROUGH.name, priority = 2)
            db.playlistSourceDao().upsert(srcA)
            db.playlistSourceDao().upsert(srcB)
            db.channelDao().insertBatch(
                listOf(
                    ChannelEntity(
                        channelId = "chA", sourceId = "srcA", streamRef = "https://cdn.example.com/a.ts",
                        tvgId = "a.us", tvgIdLower = "a.us", tvgName = "Alpha News", title = "Alpha News",
                        rawGroup = "News", bucket = "News", visibility = "visible",
                        canonicalKey = "lin:ALPHA NEWS", normBlob = "ALPHA NEWS", paddedBlob = " ALPHA NEWS ",
                    ),
                    ChannelEntity(
                        channelId = "chB", sourceId = "srcB", streamRef = "https://cdn.example.com/b.ts",
                        tvgId = "b.us", tvgIdLower = "b.us", tvgName = "Beta Sports", title = "Beta Sports",
                        rawGroup = "Sports", bucket = "Sports", visibility = "visible",
                        canonicalKey = "lin:BETA SPORTS", normBlob = "BETA SPORTS", paddedBlob = " BETA SPORTS ",
                    ),
                ),
            )
            val now = 1_750_000_000L
            db.epgProgramDao().insertBatch(
                listOf(
                    EpgProgramEntity(sourceId = "srcA", tvgIdLower = "a.us", startEpochSec = now, endEpochSec = now + 3600, title = "Alpha Bulletin"),
                    EpgProgramEntity(sourceId = "srcB", tvgIdLower = "b.us", startEpochSec = now, endEpochSec = now + 3600, title = "Beta Match"),
                ),
            )

            val repo = SyncRepository(db = db, secretProvider = InMemorySecretStore())

            // setSourceEnabled publishes strictly once after commit, and 0 times for unknown source.
            val revUnknown = SyncRepository.catalogRevision.value
            repo.setSourceEnabled("does-not-exist", false)
            assertEquals(revUnknown, SyncRepository.catalogRevision.value)

            var observedEnabledOnBump: Boolean? = null
            val revToggle = SyncRepository.catalogRevision.value
            val observer = launch(start = CoroutineStart.UNDISPATCHED) {
                SyncRepository.catalogRevision.first { it > revToggle }
                observedEnabledOnBump = db.playlistSourceDao().getById("srcA")?.enabled
            }
            repo.setSourceEnabled("srcA", false)
            observer.join()
            assertEquals(revToggle + 1, SyncRepository.catalogRevision.value)
            assertEquals(false, observedEnabledOnBump, "Observer reacting to catalogRevision must see committed DB state")

            // deleteSource wraps FTS deferred rebuild, bumps catalogRevision ONCE (not twice), and keeps srcB FTS intact.
            val revBeforeDelete = SyncRepository.catalogRevision.value
            val epgBeforeDelete = SyncRepository.epgRevision.value
            repo.deleteSource("srcA")
            assertEquals(revBeforeDelete + 1, SyncRepository.catalogRevision.value, "deleteSource must bump catalogRevision exactly once")
            assertEquals(epgBeforeDelete + 1, SyncRepository.epgRevision.value, "deleteSource with EPG rows must invalidate guide projection")
            assertNull(db.playlistSourceDao().getById("srcA"))
            assertEquals(0, db.channelDao().countForSource("srcA"))
            assertEquals(0, db.epgProgramDao().countForSource("srcA"))
            assertEquals(0, db.channelDao().searchChannelsLike("Alpha").size)
            assertEquals(listOf("chB"), db.channelDao().searchChannelsLike("Beta").map { it.channelId })
            assertEquals(0, db.epgProgramDao().searchProgramsForAutoDvrFtsRaw("Alpha", now - 60, now + 7200).size)
            assertEquals(1, db.epgProgramDao().searchProgramsForAutoDvrFtsRaw("Beta", now - 60, now + 7200).size)
        } finally {
            db.close()
        }
    }

    @Test
    fun guideSummaryCacheOrderIndependentBuildSummaryMapAndSortedResolve() {
        val now = 1_750_000_000L
        val src = PlaylistSourceEntity(
            id = "src1",
            name = "Src",
            sourceType = SourceType.M3U_PLAYLIST.name,
            classificationMode = ClassificationMode.CURATED_PASSTHROUGH.name,
            priority = 1,
            epgOffsetMinutes = 60, // +1 hour source offset
        )
        val chNormal = ChannelEntity(
            channelId = "ch1", sourceId = "src1", streamRef = "https://cdn.example.com/1.ts",
            tvgId = "news.us", tvgIdLower = "news.us", title = "News", rawGroup = "News",
            bucket = "News", visibility = "visible", canonicalKey = "lin:NEWS",
            tvgShiftMinutes = -30, // net offset with src(+60) + pref(+30) + shift(-30) = +60m
        )
        val chOverlap = ChannelEntity(
            channelId = "ch2", sourceId = "src1", streamRef = "https://cdn.example.com/2.ts",
            tvgId = "overlap.us", tvgIdLower = "overlap.us", title = "Overlap", rawGroup = "News",
            bucket = "News", visibility = "visible", canonicalKey = "lin:OVERLAP",
        )
        val chUpcomingOnly = ChannelEntity(
            channelId = "ch3", sourceId = "src1", streamRef = "https://cdn.example.com/3.ts",
            tvgId = "future.us", tvgIdLower = "future.us", title = "Future", rawGroup = "News",
            bucket = "News", visibility = "visible", canonicalKey = "lin:FUTURE",
        )
        val prefs = mapOf("ch1" to ChannelPrefEntity(channelId = "ch1", epgOffsetMinutes = 30))
        val sourcesById = mapOf("src1" to src)

        // Net offset for ch1 is +3600s, for ch2/ch3 is +3600s (from src.epgOffsetMinutes = 60).
        // Deliberately supply programs in unsorted / reversed order!
        val programs = listOf(
            // ch1 (net +3600): effective [now+7200, now+10800] (later)
            EpgProgramEntity(id = 3, sourceId = "src1", tvgIdLower = "news.us", startEpochSec = now + 3600, endEpochSec = now + 7200, title = "Late", description = "Long desc"),
            // ch1 (net +3600): effective [now+1800, now+5400] (next)
            EpgProgramEntity(id = 2, sourceId = "src1", tvgIdLower = "news.us", startEpochSec = now - 1800, endEpochSec = now + 1800, title = "Next Show", description = "Strip me"),
            // ch1 (net +3600): effective [now-1800, now+1800] (current)
            EpgProgramEntity(id = 1, sourceId = "src1", tvgIdLower = "news.us", startEpochSec = now - 5400, endEpochSec = now - 1800, title = "Current Show", description = "Strip me"),
            // ch2 overlapping: effective [now-900, now+1800] and [now-1800, now+3600]
            EpgProgramEntity(id = 11, sourceId = "src1", tvgIdLower = "overlap.us", startEpochSec = now - 4500, endEpochSec = now - 1800, title = "Overlap Second"),
            EpgProgramEntity(id = 10, sourceId = "src1", tvgIdLower = "overlap.us", startEpochSec = now - 5400, endEpochSec = now, title = "Overlap First"),
            // ch3 upcoming only: effective [now+3600, now+7200] and [now+1800, now+3600]
            EpgProgramEntity(id = 21, sourceId = "src1", tvgIdLower = "future.us", startEpochSec = now, endEpochSec = now + 3600, title = "Future Later"),
            EpgProgramEntity(id = 20, sourceId = "src1", tvgIdLower = "future.us", startEpochSec = now - 1800, endEpochSec = now, title = "Future First"),
        )

        val channels = listOf(chNormal, chOverlap, chUpcomingOnly)
        val resolved = GuideSummaryCache.resolveProgramsByChannel(
            channels = channels,
            programs = programs,
            channelPrefs = prefs,
            sourcesById = sourcesById,
            windowStartSec = now,
            windowEndSec = now + GuideSummaryCache.SEARCH_HORIZON,
        )
        // resolveProgramsByChannel MUST sort per-channel programs ascending despite unsorted input
        assertEquals(listOf("Current Show", "Next Show", "Late"), resolved.getValue("ch1").map { it.title })
        assertEquals(listOf("Overlap First", "Overlap Second"), resolved.getValue("ch2").map { it.title })
        assertEquals(listOf("Future First", "Future Later"), resolved.getValue("ch3").map { it.title })

        val summary = GuideSummaryCache.buildSummaryMap(
            channels = channels,
            programs = programs,
            channelPrefs = prefs,
            sourcesById = sourcesById,
            nowEpochSec = now,
        )
        for (ch in channels) {
            val (expectedCur, expectedNext) = EpgSelectionPolicy.selectCurrentAndNext(resolved.getValue(ch.channelId), now)
            val expected = listOfNotNull(expectedCur?.strippedForSummary(), expectedNext?.strippedForSummary())
            assertEquals(expected, summary[ch.channelId], "Summary mismatch for ${ch.channelId}")
        }
        assertEquals("", summary.getValue("ch1")[0].description, "Summary entries must be stripped")
    }

    @Test
    fun lazyIndexesNormBlobDedupAndTitleOptimizerGenerationalCache() {
        // R5: normalizeDisplayText ASCII fast-path and non-duplicated normBlob when tvgName == title
        assertEquals("ESPN HD Live", SmartChannelMapper.normalizeDisplayText("ESPN   HD  Live"))
        val src = PlaylistSourceEntity("s1", "S1", SourceType.M3U_PLAYLIST.name, ClassificationMode.CURATED_PASSTHROUGH.name)
        val mapper = SmartChannelMapper.streamingMapper(src, 1_750_000_000L, UserMarketPrefs())
        val mapped = assertNotNull(
            mapper(
                MappedChannelCandidate(
                    streamRef = "https://cdn.example.com/espn.ts",
                    tvgId = "espn.us",
                    tvgName = "ESPN HD",
                    title = "ESPN HD",
                    rawGroup = "Sports",
                    channelNumber = null,
                    logoUrl = "",
                ),
            ),
        )
        assertEquals("ESPN HD", mapped.normBlob)
        assertEquals(" ESPN HD ", mapped.paddedBlob)

        // C4: EffectiveGuideIdResolver Rule 4 (callSign+network) and Rule 5 (country+compactName)
        val chRule4 = ChannelEntity(
            channelId = "c4", sourceId = "s1", streamRef = "https://cdn.example.com/c4.ts",
            tvgId = "", tvgIdLower = "dialbird-name:c4", title = "KDFW FOX 4", rawGroup = "US Local",
            bucket = "Local TV", visibility = "visible", callSign = "KDFW", network = "FOX", canonicalKey = "cs:KDFW",
        )
        val chRule5 = ChannelEntity(
            channelId = "c5", sourceId = "s1", streamRef = "https://cdn.example.com/c5.ts",
            tvgId = "", tvgIdLower = "dialbird-name:c5", title = "UK: Sky Sports Main Event HD", rawGroup = "UK Sports",
            bucket = "Sports", visibility = "visible", canonicalKey = "lin:SKY SPORT MAIN EVENT@UK",
        )
        val resolvedIds = EffectiveGuideIdResolver.resolveAll(
            channels = listOf(chRule4, chRule5),
            channelPrefs = emptyMap(),
            availableTvgIds = setOf("kdfw-fox.us", "skysportsmainevent.uk"),
        )
        assertEquals("kdfw-fox.us", resolvedIds["c4"])
        assertEquals("skysportsmainevent.uk", resolvedIds["c5"])

        // C3 / DATA-3: SportsChannelMatcher.CatalogIndex lazy failover maps work on demand
        val copyA = mapped
        val copyB = mapped.copy(channelId = "ch_copy_b", sourceId = "s2", title = "US | ESPN FHD 60FPS")
        val idx = SportsChannelMatcher.CatalogIndex(
            channels = listOf(copyA, copyB),
            sourcesById = mapOf("s1" to src, "s2" to src.copy(id = "s2", priority = 2)),
            epgBySourceAndTvgIdLower = emptyMap(),
            epgByTvgIdLower = emptyMap(),
        )
        assertEquals(2, idx.candidatesByCanonKey[copyA.canonicalKey]?.size)
        assertTrue(idx.candidatesByCopyKey.values.any { it.size == 2 })

        // C5: TitleOptimizer generational cache handles >66k distinct titles cleanly without corruption
        val compiled = TitleOptimizer.compile(TitleOptimizerConfig())
        for (i in 0 until 66_000) {
            val cleaned = compiled.clean("US | Channel $i HD")
            if (i == 0 || i == 65_999) {
                assertEquals("Channel $i", cleaned)
            }
        }
        assertEquals("Channel 12345", compiled.clean("US | Channel 12345 HD"))
        assertNotEquals("", compiled.clean("UK | BBC One FHD"))
    }

    @Test
    fun data1SmartFilterChunk0DiscardedFallbackPreservesChunk0AndNeverCommitsZeroOnChunk1Divergence(): Unit = runBlocking {
        val db = DialbirdDatabase.buildJvmInMemoryDatabase()
        try {
            val source = PlaylistSourceEntity(
                id = "m3u-data1-full",
                name = "Alphabetical Smart M3U",
                sourceType = SourceType.M3U_PLAYLIST.name,
                classificationMode = ClassificationMode.RAW_PROVIDER_SMART_FILTER.name,
            )
            db.playlistSourceDao().upsert(source)
            val secrets = InMemorySecretStore().apply {
                setSecrets(source.id, SourceSecrets(playlistUrl = "https://provider.example.com/alpha.m3u"))
            }

            fun buildPlaylist(chunk1Group: String?, chunk1Count: Int): String = buildString {
                append("#EXTM3U\n")
                // Chunk 0 (0..499): wholly rejected by Smart Filter -> staged as import_fallback
                for (i in 0 until 500) {
                    append("#EXTINF:-1 tvg-id=\"af$i\" group-title=\"AF|Local\",Local Alpha $i\n")
                    append("https://cdn.example.com/live/af_$i.ts\n")
                }
                // Chunk 1 (500..): Smart-matched visible on Sync 1, then diverged/dropped on later syncs
                if (chunk1Group != null) {
                    for (i in 0 until chunk1Count) {
                        append("#EXTINF:-1 tvg-id=\"c1_$i\" group-title=\"$chunk1Group\",News Feed $i\n")
                        append("https://cdn.example.com/live/c1_$i.ts\n")
                    }
                }
            }

            var activeBody = buildPlaylist(chunk1Group = "US | News", chunk1Count = 100)
            val http = mockHttpClient { req ->
                Response.Builder()
                    .request(req)
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(activeBody.toResponseBody("text/plain".toMediaType()))
                    .build()
            }
            val repo = SyncRepository(db = db, secretProvider = secrets, httpClient = http)

            // Sync 1: Chunk 0's 500 import_fallback rows are discarded because Chunk 1 has 100 Smart-matched visible rows.
            // DATA-1: rawLineupDigest MUST NOT be persisted when import_fallback rows were discarded.
            val sum1 = repo.syncAllEnabledSources()
            assertEquals(1, sum1.syncedSources)
            assertEquals(100, db.channelDao().countVisibleForSource(source.id))
            val srcAfter1 = assertNotNull(db.playlistSourceDao().getById(source.id))
            assertEquals("", srcAfter1.rawLineupDigest, "Discarded import_fallback must suppress rawLineupDigest")

            // Sync 2: Chunk 0 unchanged, Chunk 1 renamed to unrecognized group -> all 600 channels must be rescued.
            activeBody = buildPlaylist(chunk1Group = "ZZ|Other", chunk1Count = 100)
            val sum2 = repo.syncAllEnabledSources()
            assertEquals(1, sum2.syncedSources)
            val visAfter2 = db.channelDao().getBySource(source.id).filter { it.visibility == "visible" }
            assertEquals(600, visAfter2.size, "Must rescue Chunk 0 (500) + Chunk 1 (100) without losing Chunk 0")
            assertEquals(500, visAfter2.count { it.rawGroup == "AF|Local" })

            // Sync 3: Restore visible Chunk 1, then drop Chunk 1 completely (500 >= half of 600 -> passes shrink guard).
            activeBody = buildPlaylist(chunk1Group = "US | News", chunk1Count = 100)
            repo.syncAllEnabledSources()
            assertEquals(100, db.channelDao().countVisibleForSource(source.id))
            assertEquals("", assertNotNull(db.playlistSourceDao().getById(source.id)).rawLineupDigest)

            activeBody = buildPlaylist(chunk1Group = null, chunk1Count = 0)
            val sum4 = repo.syncAllEnabledSources()
            assertEquals(1, sum4.syncedSources)
            val visAfter4 = db.channelDao().getBySource(source.id).filter { it.visibility == "visible" }
            assertEquals(500, visAfter4.size, "Dropping Chunk 1 visible rows must rescue Chunk 0 instead of committing 0 channels")
        } finally {
            db.close()
        }
    }

    @Test
    fun data1SmartFilterAllowedGroupKeysDoesNotPermanentlyLoseSelectedGroupFromChunk0(): Unit = runBlocking {
        val db = DialbirdDatabase.buildJvmInMemoryDatabase()
        try {
            val source = PlaylistSourceEntity(
                id = "m3u-data1-groups",
                name = "Selected Groups Smart M3U",
                sourceType = SourceType.M3U_PLAYLIST.name,
                classificationMode = ClassificationMode.RAW_PROVIDER_SMART_FILTER.name,
                includedGroupsJson = SourceGroupFilter.encodeAllowedGroups(listOf("US | Movies", "US | News")),
            )
            db.playlistSourceDao().upsert(source)
            val secrets = InMemorySecretStore().apply {
                setSecrets(source.id, SourceSecrets(playlistUrl = "https://provider.example.com/groups.m3u"))
            }

            fun buildPlaylist(includeVisibleMovieInChunk1: Boolean): String = buildString {
                append("#EXTM3U\n")
                // Chunk 0 (0..499): selected group "US | Movies" rows dropped by US_24_7_LOOP_RE -> import_fallback
                for (i in 0 until 500) {
                    append("#EXTINF:-1 tvg-id=\"m$i\" group-title=\"US | Movies\",24/7 Classic Film $i\n")
                    append("https://cdn.example.com/live/m_$i.ts\n")
                }
                // Chunk 1 (500..): 1 Smart-matched visible row of "US | Movies" + 100 visible rows of "US | News"
                if (includeVisibleMovieInChunk1) {
                    append("#EXTINF:-1 tvg-id=\"hbo\" group-title=\"US | Movies\",HBO Action\n")
                    append("https://cdn.example.com/live/hbo.ts\n")
                }
                for (i in 0 until 100) {
                    append("#EXTINF:-1 tvg-id=\"n$i\" group-title=\"US | News\",Headline News $i\n")
                    append("https://cdn.example.com/live/n_$i.ts\n")
                }
            }

            var activeBody = buildPlaylist(includeVisibleMovieInChunk1 = true)
            val http = mockHttpClient { req ->
                Response.Builder()
                    .request(req)
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(activeBody.toResponseBody("text/plain".toMediaType()))
                    .build()
            }
            val repo = SyncRepository(db = db, secretProvider = secrets, httpClient = http)

            // Sync 1: "US | Movies" has 1 visible row in Chunk 1, so Chunk 0's 500 import_fallback rows are discarded
            // with adjusted = false; rawLineupDigest MUST NOT be saved.
            val sum1 = repo.syncAllEnabledSources()
            assertEquals(1, sum1.syncedSources)
            assertEquals(101, db.channelDao().countVisibleForSource(source.id))
            assertEquals("", assertNotNull(db.playlistSourceDao().getById(source.id)).rawLineupDigest)

            // Sync 2: Chunk 0 unchanged, Chunk 1 removes the single visible "US | Movies" row.
            // restoreSelectedGroups() MUST restore all 500 Chunk 0 "US | Movies" channels (zero permanent group loss).
            activeBody = buildPlaylist(includeVisibleMovieInChunk1 = false)
            val sum2 = repo.syncAllEnabledSources()
            assertEquals(1, sum2.syncedSources)
            val visAfter2 = db.channelDao().getBySource(source.id).filter { it.visibility == "visible" }
            assertEquals(600, visAfter2.size)
            assertEquals(500, visAfter2.count { it.rawGroup == "US | Movies" })
            assertEquals(100, visAfter2.count { it.rawGroup == "US | News" })
        } finally {
            db.close()
        }
    }

    @Test
    fun data1SaturatedSortOrderDisablesRawFastPathAndPrefixAdoption(): Unit = runBlocking {
        val db = DialbirdDatabase.buildJvmInMemoryDatabase()
        try {
            val source = PlaylistSourceEntity(
                id = "m3u-data1-sat",
                name = "Saturated SortOrder M3U",
                sourceType = SourceType.M3U_PLAYLIST.name,
                classificationMode = ClassificationMode.CURATED_PASSTHROUGH.name,
                enabled = false,
            )
            db.playlistSourceDao().upsert(source)
            db.channelDao().insertBatch(
                listOf(
                    ChannelEntity(
                        channelId = "sat_499", sourceId = source.id, streamRef = "https://cdn.example.com/499.ts",
                        tvgId = "c499", tvgIdLower = "c499", title = "Ch 499", rawGroup = "General",
                        bucket = "General", visibility = "visible", canonicalKey = "lin:CH 499",
                        sortOrder = 50_000_499,
                    ),
                    ChannelEntity(
                        channelId = "sat_999998", sourceId = source.id, streamRef = "https://cdn.example.com/999998.ts",
                        tvgId = "c999998", tvgIdLower = "c999998", title = "Ch 999998", rawGroup = "General",
                        bucket = "General", visibility = "visible", canonicalKey = "lin:CH 999998",
                        sortOrder = 50_999_998,
                    ),
                    ChannelEntity(
                        channelId = "sat_999999", sourceId = source.id, streamRef = "https://cdn.example.com/999999.ts",
                        tvgId = "c999999", tvgIdLower = "c999999", title = "Ch 999999", rawGroup = "General",
                        bucket = "General", visibility = "visible", canonicalKey = "lin:CH 999999",
                        sortOrder = 50_999_999,
                    ),
                ),
            )
            assertTrue(db.channelDao().hasSaturatedSortOrder(source.id))
            assertEquals(
                setOf("sat_499", "sat_999998"),
                db.channelDao().getStoredPrefixForFastPath(source.id, 999_998).map { it.channelId }.toSet(),
            )
            assertTrue(
                db.channelDao().getStoredPrefixForFastPath(source.id, 999_999).isEmpty(),
                "maxOrderIdx >= 999_999 must never adopt saturated rows",
            )
            assertTrue(db.channelDao().getStoredPrefixForFastPath(source.id, 1_000_000).isEmpty())

            // End-to-end: a stored saturated sortOrder row disables rawLineupDigest short-circuiting.
            val src2 = source.copy(id = "m3u-data1-sat-e2e", enabled = true)
            db.playlistSourceDao().upsert(src2)
            val secrets = InMemorySecretStore().apply {
                setSecrets(src2.id, SourceSecrets(playlistUrl = "https://provider.example.com/sat.m3u"))
            }
            val body = buildString {
                append("#EXTM3U\n")
                for (i in 0 until 600) {
                    append("#EXTINF:-1 tvg-id=\"ch$i\" group-title=\"General\",Channel $i\n")
                    append("https://cdn.example.com/live/s_$i.ts\n")
                }
            }
            val http = mockHttpClient { req ->
                Response.Builder()
                    .request(req)
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(body.toResponseBody("text/plain".toMediaType()))
                    .build()
            }
            val repo = SyncRepository(db = db, secretProvider = secrets, httpClient = http)
            val sum1 = repo.syncAllEnabledSources()
            assertEquals(1, sum1.syncedSources)
            assertEquals(0, sum1.failedSources)
            assertTrue(assertNotNull(db.playlistSourceDao().getById(src2.id)).rawLineupDigest.startsWith("v1|600|"))
            assertFalse(db.channelDao().hasSaturatedSortOrder(src2.id))

            // Inject a saturated stored sortOrder (and clear lineupDigest while retaining rawLineupDigest) ->
            // next sync must disable raw fast-path instead of short-circuiting, and re-ingest cleanly.
            db.useWriterConnection { conn ->
                conn.usePrepared("UPDATE channels SET sortOrder = 50999999 WHERE sourceId = '${src2.id}' AND tvgId = 'ch599'") { it.step() }
                conn.usePrepared("UPDATE playlist_sources SET lineupDigest = '' WHERE id = '${src2.id}'") { it.step() }
            }
            assertTrue(assertNotNull(db.playlistSourceDao().getById(src2.id)).rawLineupDigest.startsWith("v1|600|"))
            assertTrue(db.channelDao().hasSaturatedSortOrder(src2.id))
            val revBefore = SyncRepository.catalogRevision.value
            val sum2 = repo.syncAllEnabledSources()
            assertEquals(1, sum2.syncedSources)
            assertEquals(0, sum2.failedSources)
            assertEquals(revBefore + 1, SyncRepository.catalogRevision.value, "Saturated stored sortOrder must bypass rawLineupDigest short-circuit")
            assertFalse(db.channelDao().hasSaturatedSortOrder(src2.id))
        } finally {
            db.close()
        }
    }

    @Test
    fun data6Unchanged304EpgReusesPreviousMaxProgramEndEpochSec(): Unit = runBlocking {
        val db = DialbirdDatabase.buildJvmInMemoryDatabase()
        try {
            val now = Instant.now().epochSecond
            val source = PlaylistSourceEntity(
                id = "m3u-data6-304",
                name = "EPG 304 Source",
                sourceType = SourceType.M3U_PLAYLIST.name,
                classificationMode = ClassificationMode.CURATED_PASSTHROUGH.name,
            )
            db.playlistSourceDao().upsert(source)
            val secrets = InMemorySecretStore().apply {
                setSecrets(
                    source.id,
                    SourceSecrets(
                        playlistUrl = "https://provider.example.com/list.m3u",
                        epgUrl = "https://provider.example.com/guide.xml",
                    ),
                )
            }
            val m3u = "#EXTM3U\n#EXTINF:-1 tvg-id=\"news.us\" group-title=\"News\",News HD\nhttps://cdn.example.com/live/news.ts\n"
            var epgEtag = "\"epg-v1\""
            var epgEndSec = now + 7200L
            var epg304Count = 0
            val http = mockHttpClient { req ->
                if (req.url.encodedPath.endsWith(".m3u")) {
                    Response.Builder()
                        .request(req)
                        .protocol(Protocol.HTTP_1_1)
                        .code(200)
                        .message("OK")
                        .body(m3u.toResponseBody("text/plain".toMediaType()))
                        .build()
                } else {
                    if (req.header("If-None-Match") == epgEtag) {
                        epg304Count++
                        Response.Builder()
                            .request(req)
                            .protocol(Protocol.HTTP_1_1)
                            .code(304)
                            .message("Not Modified")
                            .body(ByteArray(0).toResponseBody(null))
                            .build()
                    } else {
                        val xml = "<tv><programme channel=\"news.us\" start=\"${xmltvTs(now)}\" stop=\"${xmltvTs(epgEndSec)}\"><title>News Live</title></programme></tv>"
                        Response.Builder()
                            .request(req)
                            .protocol(Protocol.HTTP_1_1)
                            .code(200)
                            .message("OK")
                            .header("ETag", epgEtag)
                            .body(xml.toResponseBody("application/xml".toMediaType()))
                            .build()
                    }
                }
            }
            val healthStore = GuideHealthStore()
            val repo = SyncRepository(db = db, secretProvider = secrets, httpClient = http, guideHealthStore = healthStore)

            // Sync 1: 200 OK commits EPG and records maxProgramEndEpochSec = now + 7200.
            repo.syncAllEnabledSources()
            assertEquals(now + 7200L, healthStore.snapshot()[source.id]?.maxProgramEndEpochSec)

            // Mutate endEpochSec directly in DB; on 304 (!committedNewPrograms), recordGuideHealthLocked must reuse
            // prevHealth.maxProgramEndEpochSec (now + 7200) instead of running maxEndEpochSecForSource (now + 10800).
            db.useWriterConnection { conn ->
                conn.usePrepared("UPDATE epg_programs SET endEpochSec = ${now + 10800L} WHERE sourceId = '${source.id}'") { it.step() }
            }
            repo.syncAllEnabledSources()
            assertEquals(1, epg304Count, "Expected conditional EPG 304 hit")
            assertEquals(now + 7200L, healthStore.snapshot()[source.id]?.maxProgramEndEpochSec)

            // Sync 3: New EPG 200 OK (committedNewPrograms == true) must recompute maxProgramEndEpochSec via DB.
            epgEtag = "\"epg-v2\""
            epgEndSec = now + 14400L
            repo.syncAllEnabledSources()
            assertEquals(now + 14400L, healthStore.snapshot()[source.id]?.maxProgramEndEpochSec)
        } finally {
            db.close()
        }
    }
}
