package com.dialbird.app.data.ingest

import androidx.room.useReaderConnection
import com.dialbird.app.closeForTest
import com.dialbird.app.data.config.InMemorySecretStore
import com.dialbird.app.data.config.SourceSecrets
import com.dialbird.app.data.db.ChannelPrefEntity
import com.dialbird.app.data.db.ClassificationMode
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.EpgProgramEntity
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.db.SourceType
import com.dialbird.app.data.db.UnchangedRows
import com.dialbird.app.data.db.commitStagedGuide
import com.dialbird.app.data.db.stageAgainstLive
import com.dialbird.app.data.db.storedProgramsInWindow
import java.net.InetAddress
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import okhttp3.Dns
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody

class GuideRefreshProgressTest {
    private val now = System.currentTimeMillis() / 1000L
    private val source = PlaylistSourceEntity(
        id = "guide-progress", name = "Provider", sourceType = SourceType.M3U_PLAYLIST.name,
        classificationMode = ClassificationMode.CURATED_PASSTHROUGH.name,
        lastSyncEpochSec = 1_000L, lastSyncEpgCount = 7,
    )

    private fun time(epochSec: Long): String =
        DateTimeFormatter.ofPattern("uuuuMMddHHmmss Z").withZone(ZoneOffset.UTC).format(Instant.ofEpochSecond(epochSec))

    private class Feed(var body: String, var etag: String = "", var lastModified: String = "")

    /** Guides that a test serves besides `good.xml`, by path. */
    private val feeds = HashMap<String, Feed>()
    private val answers = ArrayList<String>()
    private var onFeed: (String) -> Unit = {}

    private fun programme(title: String, start: Long, end: Long) =
        "<programme channel=\"news\" start=\"${time(start)}\" stop=\"${time(end)}\"><title>$title</title></programme>"

    private fun guide(vararg programmes: String) = "<tv>${programmes.joinToString("")}</tv>"

    private val createdOkClients = mutableListOf<OkHttpClient>()

    /** `good.xml` answers with one programme and every guide URL that is not in [feeds] is down. */
    private fun client(guides: String): IptvHttpClient {
        val ok = OkHttpClient.Builder()
            .dns(object : Dns {
                override fun lookup(hostname: String): List<InetAddress> =
                    listOf(InetAddress.getByAddress(hostname, byteArrayOf(93.toByte(), 184.toByte(), 216.toByte(), 34)))
            })
            .addInterceptor { chain ->
                val req = chain.request()
                feeds[req.url.encodedPath]?.let { feed ->
                    onFeed(req.url.encodedPath)
                    val unchanged = (feed.etag.isNotEmpty() && req.header("If-None-Match") == feed.etag) ||
                        (feed.lastModified.isNotEmpty() && req.header("If-Modified-Since") == feed.lastModified)
                    answers += "${req.url.encodedPath} ${if (unchanged) 304 else 200}"
                    return@addInterceptor Response.Builder().request(req).protocol(Protocol.HTTP_1_1)
                        .code(if (unchanged) 304 else 200).message("fixture")
                        .header("ETag", feed.etag).header("Last-Modified", feed.lastModified)
                        .body((if (unchanged) "" else feed.body).toResponseBody("text/plain".toMediaType())).build()
                }
                val body = when (req.url.encodedPath) {
                    "/list.m3u" -> "#EXTM3U x-tvg-url=\"$guides\"\n" +
                        "#EXTINF:-1 tvg-id=\"news\" group-title=\"Local\",News\nhttps://cdn.example.com/news.ts\n"
                    "/good.xml" -> "<tv><programme channel=\"news\" start=\"${time(now)}\" stop=\"${time(now + 3_600)}\">" +
                        "<title>Headlines</title></programme></tv>"
                    else -> null
                }
                Response.Builder().request(req).protocol(Protocol.HTTP_1_1)
                    .code(if (body == null) 503 else 200).message("fixture")
                    .body(body.orEmpty().toResponseBody("text/plain".toMediaType())).build()
            }
            .build()
        createdOkClients += ok
        return IptvHttpClient(ok)
    }

    private val secrets = InMemorySecretStore()

    private fun withRepo(guides: String, block: suspend (DialbirdDatabase, SyncRepository) -> Unit) = runBlocking {
        val db = DialbirdDatabase.buildJvmInMemoryDatabase()
        try {
            db.playlistSourceDao().upsert(source)
            secrets.setSecrets(source.id, SourceSecrets(playlistUrl = "https://provider.example.com/list.m3u"))
            block(db, SyncRepository(db = db, secretProvider = secrets, httpClient = client(guides)))
        } finally {
            createdOkClients.forEach { it.closeForTest() }
            createdOkClients.clear()
            db.close()
        }
    }

    @Test
    fun fullSyncLeavesTheSourceDueWhenEveryGuideFeedFails() = withRepo("https://guide.example.com/down.xml") { db, repo ->
        db.epgProgramDao().insertBatch(
            listOf(
                EpgProgramEntity(
                    sourceId = source.id, tvgIdLower = "news", title = "Retained",
                    startEpochSec = now, endEpochSec = now + 3_600,
                ),
            ),
        )
        val summary = repo.syncAllEnabledSources()
        assertEquals(1, summary.syncedSources)
        val saved = assertNotNull(db.playlistSourceDao().getById(source.id))
        assertEquals(1_000L, saved.lastSyncEpochSec)
        assertEquals(7, saved.lastSyncEpgCount)
        assertTrue(saved.lastSyncError.isNotBlank())
        assertEquals(1, db.epgProgramDao().countForSource(source.id))
    }

    @Test
    fun oneWorkingGuideFeedAdvancesEverySyncPathAndKeepsTheError() =
        withRepo("https://guide.example.com/down.xml,https://guide.example.com/good.xml") { db, repo ->
            suspend fun assertAdvanced() {
                val saved = assertNotNull(db.playlistSourceDao().getById(source.id))
                assertTrue(saved.lastSyncEpochSec >= now)
                assertEquals(1, saved.lastSyncEpgCount)
                assertTrue(saved.lastSyncError.isNotBlank())
                db.playlistSourceDao().upsert(saved.copy(lastSyncEpochSec = 1_000L, lastSyncEpgCount = 7))
            }
            assertNotNull(repo.syncSingleSource(source.id))
            assertAdvanced()

            val guideOnly = repo.syncEpgOnlyEnabledSources()
            assertEquals(1, guideOnly.syncedSources)
            assertEquals(0, guideOnly.failedSources)
            assertTrue(guideOnly.errorMessages.isNotEmpty())
            assertAdvanced()

            assertTrue(repo.syncAllEnabledSources().errorMessages.isNotEmpty())
            assertAdvanced()
        }

    private suspend fun DialbirdDatabase.rows() =
        storedProgramsInWindow(now - 86_400, now + 2 * 86_400).sortedBy { it.startEpochSec }

    private suspend fun DialbirdDatabase.titles() = rows().map { it.title }

    private suspend fun DialbirdDatabase.searchTitles(query: String): List<String> {
        val hits = ArrayList<String>()
        useReaderConnection { connection ->
            connection.usePrepared(
                "SELECT p.title FROM epg_programs_fts f JOIN epg_programs p ON p.id = f.docid WHERE epg_programs_fts MATCH '$query'",
            ) { while (it.step()) hits += it.getText(0) }
            // Fails when the index disagrees with the guide rows.
            connection.usePrepared("INSERT INTO epg_programs_fts(epg_programs_fts) VALUES('integrity-check')") { it.step() }
        }
        return hits
    }

    @Test
    fun aRefreshWritesOnlyTheListingsThatChanged() = withRepo("https://guide.example.com/a.xml") { db, repo ->
        val listings = Array(8) { programme("Show $it", now + it * 3_600, now + (it + 1) * 3_600) }
        val feed = Feed(guide(*listings)).also { feeds["/a.xml"] = it }
        repo.syncAllEnabledSources()
        val first = db.rows()
        assertEquals(8, first.size)
        val revision = SyncRepository.epgRevision.value

        assertEquals(1, repo.syncEpgOnlyEnabledSources().syncedSources)
        assertEquals(first, db.rows())
        assertEquals(first.map { it.id }, db.rows().map { it.id })
        assertEquals(revision, SyncRepository.epgRevision.value)
        assertTrue(assertNotNull(db.playlistSourceDao().getById(source.id)).lastSyncEpochSec >= now)

        listings[3] = programme("Replacement", now + 3 * 3_600, now + 4 * 3_600)
        feed.body = guide(*listings)
        repo.syncEpgOnlyEnabledSources()
        assertEquals(first.map { it.id } - first[3].id, db.rows().map { it.id } - db.rows()[3].id)
        assertEquals("Replacement", db.titles()[3])
        assertEquals(listOf("Replacement"), db.searchTitles("replacement"))
        assertTrue(SyncRepository.epgRevision.value > revision)

        feed.body = guide(*listings.filterIndexed { index, _ -> index != 5 }.toTypedArray())
        repo.syncEpgOnlyEnabledSources()
        assertEquals(7, db.rows().size)
        assertTrue("Show 5" !in db.titles())
        assertEquals(6, db.searchTitles("show").size)
        assertEquals(0, db.epgProgramDao().countStagingForSource("${source.id}__staging"))

        // A change to most of the guide takes the bulk path, which must leave the same index.
        feed.body = guide(*Array(8) { programme("Fresh $it", now + it * 3_600, now + (it + 1) * 3_600) })
        repo.syncEpgOnlyEnabledSources()
        assertEquals(8, db.searchTitles("fresh").size)
        assertEquals(emptyList(), db.searchTitles("show"))
    }

    @Test
    fun aCommitIsRefusedWhenListingsItReliesOnAreGone() = withRepo("https://guide.example.com/a.xml") { db, _ ->
        val dao = db.epgProgramDao()
        fun row(title: String, start: Long) = EpgProgramEntity(
            sourceId = source.id, tvgIdLower = "news", title = title, startEpochSec = start, endEpochSec = start + 3_600, feedKey = 5L,
        )
        dao.insertBatch(listOf(row("Kept", now), row("Later", now + 3_600)))
        val unchanged = UnchangedRows()
        db.stageAgainstLive(source.id, "stage", listOf(row("Kept", now), row("New", now + 3_600)), unchanged, 5L)
        assertEquals(1, unchanged.count)
        dao.pruneExpiredChunk(now + 3_601)
        assertFailsWith<java.io.IOException> {
            db.commitStagedGuide("stage", source.id, mapOf(5L to unchanged)) {
                dao.commitStagingPrograms("stage", source.id, mapOf(5L to unchanged))
            }
        }
        assertEquals(listOf("Later"), db.titles())
    }

    @Test
    fun aLongGuideLosesOnlyTheListingsLeftOut() = withRepo("https://guide.example.com/a.xml") { db, _ ->
        val dao = db.epgProgramDao()
        val rows = List(12_000) {
            EpgProgramEntity(sourceId = source.id, tvgIdLower = "ch${it % 40}", title = "Show $it", startEpochSec = now + it / 40, endEpochSec = now + it / 40 + 1, feedKey = -5L)
        }
        dao.insertBatch(rows)
        val stored = db.rows()
        val left = setOf(0, 4_999, 5_000, 11_999)
        val unchanged = UnchangedRows()
        db.stageAgainstLive(source.id, "stage", rows.filterIndexed { index, _ -> index !in left }, unchanged, -5L)
        assertEquals(0, dao.countStagingForSource("stage"))
        assertTrue(db.commitStagedGuide("stage", source.id, mapOf(-5L to unchanged)) {
            dao.commitStagingPrograms("stage", source.id, mapOf(-5L to unchanged))
        })
        assertEquals(stored.filter { it.title.removePrefix("Show ").toInt() !in left }, db.rows())
    }

    @Test
    fun severalFeedsAreAskedOnlyForWhatChanged() =
        withRepo("https://guide.example.com/a.xml,https://guide.example.com/b.xml") { db, repo ->
            val a = Feed(guide(programme("A one", now, now + 3_600)), etag = "\"a1\"").also { feeds["/a.xml"] = it }
            val b = Feed(
                guide(programme("B one", now, now + 3_600), programme("B two", now + 3_600, now + 7_200)),
                lastModified = "Tue, 01 Dec 2026 10:00:00 GMT",
            ).also { feeds["/b.xml"] = it }
            suspend fun refresh(): List<String> {
                answers.clear()
                repo.syncEpgOnlyEnabledSources()
                return answers.toList()
            }
            repo.syncAllEnabledSources()
            assertEquals(listOf("A one", "B two"), db.titles())
            assertEquals(listOf("/a.xml 304", "/b.xml 304"), refresh())
            assertEquals(listOf("A one", "B two"), db.titles())

            // The higher feed lets go of a slot, so the unchanged lower feed has to be read again to fill it.
            a.body = guide(programme("A late", now + 7_200, now + 10_800), programme("A now", now - 3_600, now))
            a.etag = "\"a2\""
            assertEquals(listOf("/a.xml 200", "/b.xml 200"), refresh())
            assertEquals(listOf("A now", "B one", "B two", "A late"), db.titles())
            assertEquals(listOf("/a.xml 304", "/b.xml 304"), refresh())

            // While the lower feed fails, a change above it still means the lower one is read again later.
            a.body = guide(programme("A one", now, now + 3_600), programme("A late", now + 7_200, now + 10_800))
            a.etag = "\"a3\""
            feeds.remove("/b.xml")
            refresh()
            feeds["/b.xml"] = b
            assertEquals(listOf("/a.xml 304", "/b.xml 200"), refresh())
            assertEquals(listOf("A now", "A one", "B two", "A late"), db.titles())

            // A new listing in the higher feed replaces the one that the lower feed repeats unchanged.
            a.body = guide(programme("A one", now, now + 3_600), programme("A two", now + 3_600, now + 7_200))
            a.etag = "\"a4\""
            assertEquals(listOf("/a.xml 200", "/b.xml 200"), refresh())
            assertEquals(listOf("A now", "A one", "A two", "A late"), db.titles())
        }

    @Test
    fun aListingThatLosesItsSlotLeavesRoomForALowerFeed() =
        withRepo("https://guide.example.com/a.xml,https://guide.example.com/b.xml,https://guide.example.com/c.xml") { db, repo ->
            feeds["/a.xml"] = Feed(guide(programme("A one", now, now + 3_600)))
            feeds["/b.xml"] = Feed(guide(programme("B long", now, now + 7_200), programme("B late", now + 10_800, now + 14_400)))
            val c = Feed("").also { feeds["/c.xml"] = it }
            suspend fun refreshed(vararg own: String): List<String> {
                c.body = guide(*own)
                repo.syncEpgOnlyEnabledSources()
                return db.titles()
            }
            val before = programme("C now", now - 3_600, now)
            val after = programme("C later", now + 7_200, now + 10_800)
            c.body = guide(before, after)
            repo.syncAllEnabledSources()
            assertEquals(listOf("C now", "A one", "C later", "B late"), db.titles())

            // The long listing of the second feed never shows, so only the first feed limits the third one here.
            val added = programme("C two", now + 3_600, now + 7_200)
            assertEquals(listOf("C now", "A one", "C two", "C later", "B late"), refreshed(before, added, after))
            val changed = programme("C new", now + 3_600, now + 7_200)
            assertEquals(listOf("C now", "A one", "C new", "C later", "B late"), refreshed(before, changed, after))
            assertEquals(listOf("C now", "A one", "C new", "C later", "B late"), refreshed(before, changed, after))

            // New listings of the second feed do show, so they still displace the third one.
            feeds.getValue("/b.xml").body = guide(programme("B two", now + 3_600, now + 7_200), programme("B late", now + 10_800, now + 14_400))
            assertEquals(listOf("C now", "A one", "B two", "C later", "B late"), refreshed(before, programme("C more", now + 3_600, now + 7_200), after))
        }

    @Test
    fun feedsAreReadAgainAfterASingleGuideReplacedThem() =
        withRepo("https://guide.example.com/a.xml,https://guide.example.com/b.xml") { db, repo ->
            feeds["/a.xml"] = Feed(guide(programme("A one", now, now + 3_600)), etag = "\"a1\"")
            feeds["/b.xml"] = Feed(guide(programme("B two", now + 3_600, now + 7_200)), etag = "\"b1\"")
            feeds["/own.xml"] = Feed(guide(programme("Own", now, now + 3_600)), etag = "\"c1\"")
            suspend fun useGuide(url: String) = secrets.setSecrets(source.id, secrets.getSecrets(source.id).copy(epgUrl = url))
            repo.syncAllEnabledSources()
            assertEquals(listOf("A one", "B two"), db.titles())

            useGuide("https://guide.example.com/own.xml")
            repo.syncEpgOnlyEnabledSources()
            assertEquals(listOf("Own"), db.titles())

            useGuide("")
            repo.syncEpgOnlyEnabledSources()
            assertEquals(listOf("A one", "B two"), db.titles())
        }

    @Test
    fun anExtraGuideIsReusedByItsLastModifiedDate() = withRepo("https://guide.example.com/a.xml") { db, repo ->
        feeds["/a.xml"] = Feed(guide())
        feeds["/extra.xml"] = Feed(guide(programme("Extra", now, now + 3_600)), lastModified = "Tue, 01 Dec 2026 10:00:00 GMT")
        repo.syncAllEnabledSources()
        val extra = listOf(ExtraEpgInput(id = "extra", name = "Extra", epgUrl = "https://guide.example.com/extra.xml"))
        db.extraEpgSourceDao().upsert(com.dialbird.app.data.db.ExtraEpgSourceEntity(id = "extra", name = "Extra", epgUrl = "https://guide.example.com/extra.xml", enabled = true))
        assertEquals(1, repo.syncExtraEpgSources(extra).single().programCount)
        val revision = SyncRepository.epgRevision.value
        answers.clear()
        assertEquals(1, repo.syncExtraEpgSources(extra).single().programCount)
        assertEquals(listOf("/extra.xml 304"), answers)
        // The same document sent again in full changes nothing either.
        feeds.getValue("/extra.xml").lastModified = "Wed, 02 Dec 2026 10:00:00 GMT"
        assertEquals(1, repo.syncExtraEpgSources(extra).single().programCount)
        assertEquals("/extra.xml 200", answers.last())
        assertEquals(revision, SyncRepository.epgRevision.value)
        assertEquals(1, db.epgProgramDao().countForSource("extra"))
    }

    @Test
    fun aStoredGuideIsShownWhenTheRestOfTheRefreshIsCancelled() = withRepo("https://guide.example.com/a.xml") { db, repo ->
        feeds["/a.xml"] = Feed(guide())
        feeds["/one.xml"] = Feed(guide(programme("One", now, now + 3_600)))
        feeds["/two.xml"] = Feed(guide(programme("Two", now, now + 3_600)))
        repo.syncAllEnabledSources()
        val revision = SyncRepository.epgRevision.value
        val extras = listOf("one", "two").map { ExtraEpgInput(id = it, name = it, epgUrl = "https://guide.example.com/$it.xml") }
        for (e in extras) db.extraEpgSourceDao().upsert(com.dialbird.app.data.db.ExtraEpgSourceEntity(id = e.id, name = e.name, epgUrl = e.epgUrl, enabled = true))
        coroutineScope {
            val refresh = launch(start = CoroutineStart.LAZY) { repo.syncExtraEpgSources(extras) }
            onFeed = { if (it == "/two.xml") refresh.cancel() }
            refresh.join()
            assertTrue(refresh.isCancelled)
        }
        assertEquals(listOf(1, 0), extras.map { db.epgProgramDao().countForSource(it.id) })
        assertTrue(SyncRepository.epgRevision.value > revision)
    }

    @Test
    fun everyCommitThatChangesTheGuideIsShownAtOnce() = withRepo("https://guide.example.com/a.xml") { db, _ ->
        val row = EpgProgramEntity(sourceId = source.id, tvgIdLower = "news", title = "New", startEpochSec = now, endEpochSec = now + 3_600)
        suspend fun commit(): Long {
            val revision = SyncRepository.epgRevision.value
            val unchanged = UnchangedRows()
            db.stageAgainstLive(source.id, "stage", listOf(row), unchanged)
            db.commitStagedGuide("stage", source.id, mapOf(0L to unchanged)) {
                db.epgProgramDao().commitStagingPrograms("stage", source.id, mapOf(0L to unchanged))
            }
            return SyncRepository.epgRevision.value - revision
        }
        assertEquals(1, commit())
        assertEquals(0, commit())
    }

    /** Makes the guide wanted for [count] ids: the playlist's own one and ids that the user picked by hand. */
    private suspend fun DialbirdDatabase.wantGuideIds(count: Int) {
        for (pref in channelPrefDao().getAll()) channelPrefDao().upsert(pref.copy(customEpgTvgId = ""))
        for (i in 1 until count) channelPrefDao().upsert(ChannelPrefEntity(channelId = "own$i", customEpgTvgId = "Own.$i"))
    }

    private val day6 = now + 6 * 86_400
    private val weekGuide = guide(
        programme("Today", now, now + 3_600),
        programme("Day 2", now + 50 * 3_600, now + 51 * 3_600),
        programme("Day 6", day6, day6 + 3_600),
    )

    @Test
    fun aWeekIsKeptOnlyForAFewChannels() = withRepo("https://guide.example.com/a.xml") { db, repo ->
        feeds["/a.xml"] = Feed(weekGuide)
        feeds["/extra.xml"] = Feed(weekGuide)
        val extra = listOf(ExtraEpgInput(id = "extra", name = "Extra", epgUrl = "https://guide.example.com/extra.xml"))
        db.extraEpgSourceDao().upsert(com.dialbird.app.data.db.ExtraEpgSourceEntity(id = "extra", name = "Extra", epgUrl = "https://guide.example.com/extra.xml", enabled = true))
        suspend fun counts(wanted: Int): List<Int> {
            db.wantGuideIds(wanted)
            repo.syncEpgOnlyEnabledSources()
            repo.syncExtraEpgSources(extra)
            return listOf(source.id, "extra").map { db.epgProgramDao().countForSource(it) }
        }
        repo.syncAllEnabledSources()
        assertEquals(listOf(3, 3), counts(750))
        assertEquals(day6 + 3_600, repo.readGuideHealthSnapshot().getValue("extra:extra").maxProgramEndEpochSec)
        assertEquals(listOf(2, 2), counts(751))
        assertEquals(listOf(3, 3), counts(750))
    }

    @Test
    fun anUnchangedGuideIsReadAgainWhenItsLengthChanges() = withRepo("https://guide.example.com/a.xml") { db, roomy ->
        feeds["/a.xml"] = Feed(weekGuide, etag = "\"a1\"")
        feeds["/extra.xml"] = Feed(weekGuide, etag = "\"e1\"")
        val extra = listOf(ExtraEpgInput(id = "week", name = "Extra", epgUrl = "https://guide.example.com/extra.xml", etag = "\"e1\""))
        db.extraEpgSourceDao().upsert(com.dialbird.app.data.db.ExtraEpgSourceEntity(id = "week", name = "Extra", epgUrl = "https://guide.example.com/extra.xml", enabled = true))
        val small = SyncRepository(
            db = db, secretProvider = secrets, httpClient = client("https://guide.example.com/a.xml"), lowMemoryDevice = true,
        )
        suspend fun SyncRepository.refresh(): List<Int> {
            answers.clear()
            syncEpgOnlyEnabledSources()
            syncExtraEpgSources(extra)
            return listOf(source.id, "week").map { db.epgProgramDao().countForSource(it) }
        }
        roomy.syncAllEnabledSources()
        assertEquals(listOf(3, 3), roomy.refresh())
        assertEquals(listOf(3, 3), roomy.refresh())
        assertEquals(listOf("/a.xml 304", "/extra.xml 304"), answers)
        assertEquals(listOf(2, 2), small.refresh())
        assertEquals(listOf("/a.xml 200", "/extra.xml 200"), answers)
        assertEquals(listOf(3, 3), roomy.refresh())
    }

    @Test
    fun aGuideThatGrowsOnceAWeekIsNotReportedAsFrozen() = withRepo("https://guide.example.com/a.xml") { db, _ ->
        feeds["/a.xml"] = Feed(weekGuide)
        val store = GuideHealthStore(storagePath = null)
        store.recordGuideResult(
            sourceId = source.id, sourceName = source.name, attemptEpochSec = now - 3 * 86_400, succeeded = true, epgConfigured = true,
            programsParsedRaw = 3, programsUnmatchedChannel = 0, programsKept = 3, emptyFeedReturned = false, errorMessage = "",
            maxProgramEndEpochSec = day6 + 3_600,
        )
        assertTrue(GuideHealthPolicy.isHorizonFrozen(store.snapshot().getValue(source.id), now))
        SyncRepository(
            db = db, secretProvider = secrets, httpClient = client("https://guide.example.com/a.xml"), guideHealthStore = store,
        ).syncAllEnabledSources()
        val entry = store.snapshot().getValue(source.id)
        assertEquals(day6 + 3_600, entry.maxProgramEndEpochSec)
        assertFalse(GuideHealthPolicy.isHorizonFrozen(entry, now))
    }
}
