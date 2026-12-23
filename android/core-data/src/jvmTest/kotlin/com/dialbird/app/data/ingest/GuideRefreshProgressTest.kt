package com.dialbird.app.data.ingest

import com.dialbird.app.data.config.InMemorySecretStore
import com.dialbird.app.data.config.SourceSecrets
import com.dialbird.app.data.db.ClassificationMode
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.EpgProgramEntity
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.db.SourceType
import java.net.InetAddress
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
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

    /** `good.xml` answers with one programme and every other guide URL is down. */
    private fun client(guides: String): IptvHttpClient = IptvHttpClient(
        OkHttpClient.Builder()
            .dns(object : Dns {
                override fun lookup(hostname: String): List<InetAddress> =
                    listOf(InetAddress.getByAddress(hostname, byteArrayOf(93.toByte(), 184.toByte(), 216.toByte(), 34)))
            })
            .addInterceptor { chain ->
                val req = chain.request()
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
            .build(),
    )

    private fun withRepo(guides: String, block: suspend (DialbirdDatabase, SyncRepository) -> Unit) = runBlocking {
        val db = DialbirdDatabase.buildJvmInMemoryDatabase()
        try {
            db.playlistSourceDao().upsert(source)
            val secrets = InMemorySecretStore().apply {
                setSecrets(source.id, SourceSecrets(playlistUrl = "https://provider.example.com/list.m3u"))
            }
            block(db, SyncRepository(db = db, secretProvider = secrets, httpClient = client(guides)))
        } finally {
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
}
