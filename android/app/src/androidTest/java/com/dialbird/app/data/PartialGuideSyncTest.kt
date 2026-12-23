package com.dialbird.app.data

import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.dialbird.app.data.config.InMemorySecretStore
import com.dialbird.app.data.config.SourceSecrets
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.PlaylistSourceEntity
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

@RunWith(AndroidJUnit4::class)
class PartialGuideSyncTest {
    @Test fun partialFeedRetryKeepsBothPreviouslyPublishedSchedules() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(InstrumentationRegistry.getInstrumentation().targetContext, DialbirdDatabase::class.java).build()
        val now = Instant.now()
        val format = DateTimeFormatter.ofPattern("yyyyMMddHHmmss").withZone(ZoneOffset.UTC)
        val start = format.format(now.minusSeconds(60)) + " +0000"
        val end = format.format(now.plusSeconds(3600)) + " +0000"
        var revision = "old"
        var failB = false
        var moveA = false
        val http = OkHttpClient.Builder().addInterceptor { chain ->
            val req = chain.request()
            val name = req.url.encodedPath.substringAfterLast('/')
            val status = if (name == "b" && failB) 503 else 200
            val actualStart = if (moveA && name == "a") format.format(now.plusSeconds(240)) + " +0000" else start
            val body = if (name == "playlist") {
                """#EXTM3U x-tvg-url="https://fixture.example/a,https://fixture.example/b"
                    |#EXTINF:-1 tvg-id="a" group-title="Sports",Sports A
                    |https://fixture.example/live/a
                    |#EXTINF:-1 tvg-id="b" group-title="Sports",Sports B
                    |https://fixture.example/live/b
                """.trimMargin()
            } else """<tv><programme channel="$name" start="$actualStart" stop="$end"><title>$name $revision</title></programme></tv>"""
            Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(status).message("fixture").body(body.toResponseBody()).build()
        }.build()
        try {
            val secrets = InMemorySecretStore()
            secrets.setSecrets("fixture", SourceSecrets(playlistUrl = "https://fixture.example/playlist"))
            db.playlistSourceDao().upsert(PlaylistSourceEntity("fixture", "Fixture", "M3U_PLAYLIST", "CURATED_PASSTHROUGH", 0))
            val repo = SyncRepository(db, secrets, IptvHttpClient(http))
            suspend fun titles() = db.epgProgramDao().getProgramsForTvgsInWindow(listOf("a", "b"), now.epochSecond - 600, now.epochSecond + 4000).map { it.title }.sorted()
            assertNull(repo.syncSingleSource("fixture"))
            assertEquals(listOf("a old", "b old"), titles())
            val publishedRevision = SyncRepository.epgRevision.value
            revision = "new"
            failB = true
            // Option A: healthy feed 'a' publishes its new schedule while failed feed 'b' retains its prior schedule.
            assertNotNull(repo.syncSingleSource("fixture"))
            assertEquals(listOf("a new", "b old"), titles())
            assertTrue(SyncRepository.epgRevision.value > publishedRevision)
            moveA = true
            assertNotNull(repo.syncSingleSource("fixture"))
            assertEquals(listOf("a new", "b old"), titles())
            val scheduled = db.epgProgramDao().searchProgramsForAutoDvrFtsRaw("new", now.epochSecond - 600, now.epochSecond + 4000)
            assertEquals(now.epochSecond + 240, scheduled.single().startEpochSec)
            val partialRevision = SyncRepository.epgRevision.value
            failB = false
            assertNull(repo.syncSingleSource("fixture"))
            assertEquals(listOf("a new", "b new"), titles())
            assertTrue(SyncRepository.epgRevision.value > partialRevision)
            repo.setSourceEnabled("fixture", false)
            assertEquals(false, db.playlistSourceDao().getById("fixture")?.enabled)
            repo.deleteSource("fixture")
            repo.setSourceEnabled("fixture", true)
            assertNull(db.playlistSourceDao().getById("fixture"))
            assertTrue(titles().isEmpty())
        } finally { db.close() }
    }

    @Test fun truncatedMultiBatchXmltvFeedIsDiscardedAndPreservesExistingSchedule() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(InstrumentationRegistry.getInstrumentation().targetContext, DialbirdDatabase::class.java).build()
        val now = Instant.now()
        val format = DateTimeFormatter.ofPattern("yyyyMMddHHmmss").withZone(ZoneOffset.UTC)
        val start = format.format(now.minusSeconds(60)) + " +0000"
        val end = format.format(now.plusSeconds(3600)) + " +0000"
        var truncateB = false
        val http = OkHttpClient.Builder().addInterceptor { chain ->
            val req = chain.request()
            val name = req.url.encodedPath.substringAfterLast('/')
            val body = when (name) {
                "playlist" -> """#EXTM3U x-tvg-url="https://fixture.example/a,https://fixture.example/b"
                    |#EXTINF:-1 tvg-id="a" group-title="Sports",Sports A
                    |https://fixture.example/live/a
                    |#EXTINF:-1 tvg-id="b" group-title="Sports",Sports B
                    |https://fixture.example/live/b
                """.trimMargin()
                "a" -> """<tv><programme channel="a" start="$start" stop="$end"><title>a ${if (truncateB) "fresh" else "old"}</title></programme></tv>"""
                else -> if (!truncateB) {
                    """<tv><programme channel="b" start="$start" stop="$end"><title>b old</title></programme></tv>"""
                } else {
                    // Emit >2000 programmes so batch flush runs, then truncate XML mid-tag.
                    buildString {
                        append("<tv>")
                        for (i in 0 until 2100) {
                            val s = format.format(now.plusSeconds(i * 60L)) + " +0000"
                            val e = format.format(now.plusSeconds((i + 1) * 60L)) + " +0000"
                            append("""<programme channel="b" start="$s" stop="$e"><title>b partial $i</title></programme>""")
                        }
                        append("""<programme channel="b" start="$start" stop="$end"><title>truncated""")
                    }
                }
            }
            Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(200).message("OK").body(body.toResponseBody()).build()
        }.build()
        try {
            val secrets = InMemorySecretStore()
            secrets.setSecrets("fixture", SourceSecrets(playlistUrl = "https://fixture.example/playlist"))
            db.playlistSourceDao().upsert(PlaylistSourceEntity("fixture", "Fixture", "M3U_PLAYLIST", "CURATED_PASSTHROUGH", 0))
            val repo = SyncRepository(db, secrets, IptvHttpClient(http))
            suspend fun titles() = db.epgProgramDao().getProgramsForTvgsInWindow(listOf("a", "b"), now.epochSecond - 600, now.epochSecond + 4000).map { it.title }.sorted()
            assertNull(repo.syncSingleSource("fixture"))
            assertEquals(listOf("a old", "b old"), titles())
            truncateB = true
            assertNotNull(repo.syncSingleSource("fixture"))
            // Healthy feed 'a' commits cleanly, while truncated feed 'b' is discarded and preserves "b old".
            assertEquals(listOf("a fresh", "b old"), titles())
        } finally { db.close() }
    }
}
