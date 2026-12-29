package com.dialbird.app.data

import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.dialbird.app.data.config.InMemorySecretStore
import com.dialbird.app.data.config.SourceSecrets
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.ingest.ExtraEpgInput
import com.dialbird.app.data.ingest.IptvHttpClient
import com.dialbird.app.data.ingest.SyncRepository
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

/** Refreshes through the SQLite of the device, which on Android 9 and 10 is much older than the one in the other tests. */
@RunWith(AndroidJUnit4::class)
class GuideRefreshOldSqliteTest {
    private val now = System.currentTimeMillis() / 1000L
    private val format = DateTimeFormatter.ofPattern("yyyyMMddHHmmss Z").withZone(ZoneOffset.UTC)

    /** [slots] half-hour programmes on each of 20 channels, from [first] on. */
    private fun guide(name: String, slots: Int, first: Int = 0, changed: Int = -1) = buildString {
        append("<tv>")
        repeat(20 * slots) { i ->
            val start = now + (first + i / 20) * 1_800L
            append("<programme channel=\"ch${i % 20}\" start=\"${format.format(Instant.ofEpochSecond(start))}\" ")
            append("stop=\"${format.format(Instant.ofEpochSecond(start + 1_800))}\"><title>${if (i == changed) "Changed" else name} $i</title></programme>")
        }
        append("</tv>")
    }

    private fun playlist(last: String) = buildString {
        append("#EXTM3U x-tvg-url=\"https://fixture.example/a,https://fixture.example/b\"\n")
        repeat(1_600) { append("#EXTINF:-1 tvg-id=\"ch$it\" group-title=\"News\",${if (it == 1_599) last else "Channel $it"}\nhttps://fixture.example/live/$it\n") }
    }

    @Test fun guidesAndLineupsAreRefreshedOnTheSystemDatabase() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(InstrumentationRegistry.getInstrumentation().targetContext, DialbirdDatabase::class.java).build()
        // The second guide repeats 10 slots of the first one and adds 10 of its own.
        val bodies = hashMapOf("playlist" to playlist("Last"), "a" to guide("A", 40), "b" to guide("B", 20, first = 30), "extra" to guide("Extra", 40))
        val http = OkHttpClient.Builder().addInterceptor { chain ->
            val body = bodies.getValue(chain.request().url.encodedPath.substringAfterLast('/'))
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("fixture").body(body.toResponseBody()).build()
        }.build()
        try {
            val secrets = InMemorySecretStore()
            secrets.setSecrets("fixture", SourceSecrets(playlistUrl = "https://fixture.example/playlist"))
            db.playlistSourceDao().upsert(PlaylistSourceEntity("fixture", "Fixture", "M3U_PLAYLIST", "CURATED_PASSTHROUGH", 0))
            val repo = SyncRepository(db, secrets, IptvHttpClient(http))
            suspend fun programmes() = db.epgProgramDao()
                .getProgramsForTvgsInWindow(List(20) { "ch$it" }, now - 60, now + 48 * 3_600L)
                .filter { it.sourceId == "fixture" }.associate { it.id to it.title }
            suspend fun extraProgrammes() = db.epgProgramDao()
                .getProgramsForTvgsInWindow(List(20) { "ch$it" }, now - 60, now + 48 * 3_600L)
                .filter { it.sourceId == "extra" }.associate { it.id to it.title }
            suspend fun channels() = db.channelDao().getAllEnabledChannels().associate { it.tvgId to it.title }

            assertNull(repo.syncSingleSource("fixture"))
            val first = programmes()
            assertEquals(1_000, first.size)
            assertEquals(200, first.values.count { it.startsWith("B ") })
            assertEquals(1_600, channels().size)

            var revision = SyncRepository.epgRevision.value
            assertNull(repo.syncSingleSource("fixture"))
            assertEquals(first, programmes())
            assertTrue(SyncRepository.epgRevision.value >= revision)

            // Only the last channel differs, so the ones before it are staged from the stored rows.
            bodies["playlist"] = playlist("Renamed")
            bodies["a"] = guide("A", 40, changed = 777)
            assertNull(repo.syncSingleSource("fixture"))
            assertEquals(first.filterValues { it != "A 777" }, programmes().filterValues { it != "Changed 777" })
            assertEquals(1_000, programmes().size)
            assertEquals(1_600, channels().size)
            assertEquals("Renamed", channels()["ch1599"])
            assertEquals("Channel 0", channels()["ch0"])
            assertEquals(1, db.epgProgramDao().searchProgramsForAutoDvrFtsRaw("changed", now - 60, now + 48 * 3_600L).size)
            assertTrue(SyncRepository.epgRevision.value > revision)

            val extra = listOf(ExtraEpgInput(id = "extra", name = "Extra", epgUrl = "https://fixture.example/extra"))
            db.extraEpgSourceDao().upsert(com.dialbird.app.data.db.ExtraEpgSourceEntity(id = "extra", name = "Extra", epgUrl = "https://fixture.example/extra", enabled = true))
            suspend fun refreshExtra() = repo.syncExtraEpgSources(extra).single().also { assertNull(it.error) }.programCount
            assertEquals(800, refreshExtra())
            val firstExtra = extraProgrammes()
            assertEquals(800, firstExtra.size)
            assertTrue(firstExtra.values.contains("Extra 5"))

            revision = SyncRepository.epgRevision.value
            assertEquals(800, refreshExtra())
            assertEquals(firstExtra, extraProgrammes())
            assertTrue(SyncRepository.epgRevision.value >= revision)

            bodies["extra"] = guide("Extra", 40, changed = 5)
            revision = SyncRepository.epgRevision.value
            assertEquals(800, refreshExtra())
            assertTrue(
                "Expected epgRevision to advance monotonically beyond $revision",
                SyncRepository.epgRevision.value > revision,
            )
            val updatedExtra = extraProgrammes()
            assertEquals(800, updatedExtra.size)
            assertTrue("Expected updated EpgProgramEntity row 'Changed 5' in test DB", updatedExtra.values.contains("Changed 5"))
            assertFalse("Expected superseded 'Extra 5' row to be replaced in test DB", updatedExtra.values.contains("Extra 5"))
            assertEquals(firstExtra.filterValues { it != "Extra 5" }, updatedExtra.filterValues { it != "Changed 5" })
        } finally {
            runCatching { http.dispatcher.executorService.shutdown() }
            runCatching { http.connectionPool.evictAll() }
            db.close()
        }
    }
}
