package com.dialbird.app.data.ingest

import com.dialbird.app.closeForTest
import com.dialbird.app.data.config.CatchupTemplateEngine
import com.dialbird.app.data.config.InMemorySecretStore
import com.dialbird.app.data.config.SourceSecrets
import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.ClassificationMode
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.EpgProgramEntity
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.db.SourceType
import java.net.InetAddress
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import okhttp3.Dns
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody

/**
 * Permanent Round 2 regression suite for T02 (archive-only playlist refreshes across M3U, Xtream,
 * and Dispatcharr):
 * - Toggling `catchup-days="0"` (unspecified -> zero -> unspecified) without changing title, URL,
 *   or order MUST bypass both raw and mapped lineup fingerprints and update `ChannelEntity.catchupDisabled`.
 * - Xtream `tv_archive=0` + `tv_archive_duration=0` vs omitted duration updates DB on archive-only refresh.
 * - Dispatcharr archive-only toggle updates DB without needing a title/URL change.
 * - Preserves `WaveP21ARemediationTest` invariants (`catchupDays=0, catchupType="", catchupSource="",
 *   hasCatchup=false, catchupDisabled=true`).
 */
class T02CatchupDisabledRegressionTest {

    private val createdClients = mutableListOf<OkHttpClient>()

    @AfterTest
    fun cleanup() {
        createdClients.forEach { it.closeForTest() }
        createdClients.clear()
        StreamUrlResolver.resetConfiguredSecretsForTest()
    }

    private fun fakeDns(): Dns = object : Dns {
        override fun lookup(hostname: String): List<InetAddress> =
            listOf(InetAddress.getByName("203.0.113.42"))
    }

    @Test
    fun m3uArchiveOnlyToggleUnspecifiedToZeroAndBackUpdatesDatabaseAndRefusesFallback() = runBlocking {
        val db = DialbirdDatabase.buildJvmInMemoryDatabase()
        try {
            val source = PlaylistSourceEntity(
                id = "t02-m3u-refresh",
                name = "M3U TV",
                sourceType = SourceType.M3U_PLAYLIST.name,
                classificationMode = ClassificationMode.CURATED_PASSTHROUGH.name,
            )
            db.playlistSourceDao().upsert(source)
            val secrets = InMemorySecretStore().apply {
                setSecrets(source.id, SourceSecrets(playlistUrl = "https://provider.example.com/list.m3u"))
            }
            var body = ""
            var reads = 0
            val ok = OkHttpClient.Builder()
                .dns(fakeDns())
                .addInterceptor { chain ->
                    val req = chain.request()
                    val isPlaylist = req.url.encodedPath == "/list.m3u"
                    if (isPlaylist) reads++
                    Response.Builder()
                        .request(req)
                        .protocol(Protocol.HTTP_1_1)
                        .message("OK")
                        .code(if (isPlaylist) 200 else 503)
                        .body((if (isPlaylist) body else "").toResponseBody("text/plain".toMediaType()))
                        .build()
                }
                .build()
            createdClients += ok
            val repo = SyncRepository(db = db, secretProvider = secrets, httpClient = IptvHttpClient(ok))

            suspend fun refresh(attrs: String): ChannelEntity {
                body = "#EXTM3U\n" +
                    "#EXTINF:-1 tvg-id=\"a\" group-title=\"Local\" $attrs,News\nhttps://cdn.example.com/1.ts\n" +
                    "#EXTINF:-1 tvg-id=\"b\" group-title=\"Local\" catchup=\"shift\" catchup-days=\"7\",Sports\nhttps://cdn.example.com/2.ts\n"
                val prevReads = reads
                assertEquals(1, repo.syncAllEnabledSources().syncedSources)
                assertTrue(reads > prevReads)
                val rows = db.channelDao().getAllEnabledChannels()
                assertEquals(2, rows.size)
                assertTrue(rows.single { it.tvgId == "b" }.hasCatchup)
                return rows.single { it.tvgId == "a" }
            }

            // 1. Unspecified initially -> catchupDisabled == false, fallback permitted.
            val initial = refresh("")
            assertFalse(initial.catchupDisabled)
            assertFalse(initial.hasCatchup)
            assertTrue(CatchupTemplateEngine.canUseSourceCatchupFallback(initial))

            // 2. Archive-only change to catchup-days="0" (identical title, URL, order) -> MUST update DB!
            val revBeforeDisable = SyncRepository.catalogRevision.value
            val disabled = refresh("""catchup-days="0"""")
            assertEquals(initial.channelId, disabled.channelId)
            assertTrue(disabled.catchupDisabled, "Archive-only catchup-days=\"0\" must persist catchupDisabled=true")
            assertFalse(disabled.hasCatchup)
            assertEquals(0, disabled.catchupDays)
            assertEquals("", disabled.catchupType)
            assertEquals("", disabled.catchupSource)
            assertTrue(SyncRepository.catalogRevision.value > revBeforeDisable)
            assertEquals(
                CatchupTemplateEngine.ChannelArchiveCapability.EXPLICITLY_DISABLED,
                CatchupTemplateEngine.classifyArchiveCapability(disabled),
            )
            assertFalse(CatchupTemplateEngine.canUseSourceCatchupFallback(disabled))
            val pastProgram = EpgProgramEntity(
                sourceId = source.id,
                tvgIdLower = "a",
                startEpochSec = 1_796_400_000L,
                endEpochSec = 1_796_403_600L,
                title = "Past News",
            )
            assertNull(
                StreamUrlResolver.resolveCatchupPlayback(
                    channel = disabled,
                    program = pastProgram,
                    source = source,
                    secrets = SourceSecrets(),
                    nowEpochSec = 1_796_410_000L,
                ),
            )

            // 3. Archive-only toggle back to unspecified -> MUST clear catchupDisabled back to false!
            val revBeforeRestore = SyncRepository.catalogRevision.value
            val restored = refresh("")
            assertEquals(initial.channelId, restored.channelId)
            assertFalse(restored.catchupDisabled, "Removing catchup-days=\"0\" must persist catchupDisabled=false")
            assertTrue(CatchupTemplateEngine.canUseSourceCatchupFallback(restored))
            assertTrue(SyncRepository.catalogRevision.value > revBeforeRestore)

            // 4. Unchanged refresh MUST still hit the fast path without bumping catalogRevision.
            val revBeforeUnchanged = SyncRepository.catalogRevision.value
            val unchanged = refresh("")
            assertEquals(initial.channelId, unchanged.channelId)
            assertEquals(revBeforeUnchanged, SyncRepository.catalogRevision.value)
        } finally {
            db.close()
        }
    }

    @Test
    fun xtreamArchiveOnlyToggleUpdatesCatchupDisabledWithoutChangingTitleOrUrl() = runBlocking {
        val db = DialbirdDatabase.buildJvmInMemoryDatabase()
        try {
            val source = PlaylistSourceEntity(
                id = "t02-xtream-refresh",
                name = "Xtream TV",
                sourceType = SourceType.XTREAM.name,
                classificationMode = ClassificationMode.CURATED_PASSTHROUGH.name,
            )
            db.playlistSourceDao().upsert(source)
            val secrets = InMemorySecretStore().apply {
                setSecrets(
                    source.id,
                    SourceSecrets(
                        xtreamBaseUrl = "https://xt.example.com",
                        xtreamUsername = "u",
                        xtreamPassword = "p",
                    ),
                )
            }
            var includeExplicitZeroDuration = false
            var streamListReads = 0
            val ok = OkHttpClient.Builder()
                .dns(fakeDns())
                .addInterceptor { chain ->
                    val req = chain.request()
                    if (req.url.encodedPath.endsWith("/xmltv.php")) {
                        return@addInterceptor Response.Builder()
                            .request(req)
                            .protocol(Protocol.HTTP_1_1)
                            .code(200)
                            .message("OK")
                            .body("<tv></tv>".toResponseBody("application/xml".toMediaType()))
                            .build()
                    }
                    val action = req.url.queryParameter("action").orEmpty()
                    if (action == "get_live_streams") streamListReads++
                    val jsonBody = when (action) {
                        "" -> """{"user_info":{"auth":1,"status":"Active","max_connections":"2","exp_date":null},"server_info":{"timezone":"UTC"}}"""
                        "get_live_categories" -> """[{"category_id":"1","category_name":"News"}]"""
                        "get_live_streams" -> {
                            val durField = if (includeExplicitZeroDuration) ""","tv_archive_duration":0""" else ""
                            """[
                                {"stream_id":101,"name":"News One","category_id":"1","epg_channel_id":"news1","tv_archive":0$durField},
                                {"stream_id":102,"name":"Sports One","category_id":"1","epg_channel_id":"sports1","tv_archive":1,"tv_archive_duration":7}
                            ]"""
                        }
                        else -> "[]"
                    }
                    Response.Builder()
                        .request(req)
                        .protocol(Protocol.HTTP_1_1)
                        .code(200)
                        .message("OK")
                        .body(jsonBody.toResponseBody("application/json".toMediaType()))
                        .build()
                }
                .build()
            createdClients += ok
            val repo = SyncRepository(db = db, secretProvider = secrets, httpClient = IptvHttpClient(ok))

            includeExplicitZeroDuration = false
            val reads0 = streamListReads
            assertEquals(1, repo.syncAllEnabledSources().syncedSources)
            assertTrue(streamListReads > reads0)
            val chInitial = db.channelDao().getBySource(source.id).single { it.tvgIdLower == "news1" }
            assertFalse(chInitial.catchupDisabled)
            assertTrue(db.channelDao().getBySource(source.id).single { it.tvgIdLower == "sports1" }.hasCatchup)

            includeExplicitZeroDuration = true
            val reads1 = streamListReads
            val rev1 = SyncRepository.catalogRevision.value
            assertEquals(1, repo.syncAllEnabledSources().syncedSources)
            assertTrue(streamListReads > reads1)
            val chDisabled = db.channelDao().getBySource(source.id).single { it.tvgIdLower == "news1" }
            assertEquals(chInitial.channelId, chDisabled.channelId)
            assertTrue(chDisabled.catchupDisabled, "Xtream archive-only tv_archive_duration=0 must persist catchupDisabled=true")
            assertTrue(SyncRepository.catalogRevision.value > rev1)
            assertTrue(db.channelDao().getBySource(source.id).single { it.tvgIdLower == "sports1" }.hasCatchup)
            assertNull(
                StreamUrlResolver.resolveCatchupPlayback(
                    channel = chDisabled,
                    program = EpgProgramEntity(
                        sourceId = source.id,
                        tvgIdLower = "news1",
                        startEpochSec = 1_796_400_000L,
                        endEpochSec = 1_796_403_600L,
                        title = "Past",
                    ),
                    source = source,
                    secrets = secrets.getSecrets(source.id),
                    nowEpochSec = 1_796_410_000L,
                ),
            )

            includeExplicitZeroDuration = false
            val reads2 = streamListReads
            val rev2 = SyncRepository.catalogRevision.value
            assertEquals(1, repo.syncAllEnabledSources().syncedSources)
            assertTrue(streamListReads > reads2)
            val chRestored = db.channelDao().getBySource(source.id).single { it.tvgIdLower == "news1" }
            assertEquals(chInitial.channelId, chRestored.channelId)
            assertFalse(chRestored.catchupDisabled, "Xtream reverting to omitted duration must persist catchupDisabled=false")
            assertTrue(SyncRepository.catalogRevision.value > rev2)

            val revUnchanged = SyncRepository.catalogRevision.value
            assertEquals(1, repo.syncAllEnabledSources().syncedSources)
            assertEquals(revUnchanged, SyncRepository.catalogRevision.value)
        } finally {
            db.close()
        }
    }

    @Test
    fun dispatcharrArchiveOnlyToggleUpdatesCatchupDisabledWithoutChangingTitleOrUrl() = runBlocking {
        val db = DialbirdDatabase.buildJvmInMemoryDatabase()
        try {
            val source = PlaylistSourceEntity(
                id = "t02-dsp-refresh",
                name = "Dispatcharr",
                sourceType = SourceType.DISPATCHARR.name,
                classificationMode = ClassificationMode.CURATED_PASSTHROUGH.name,
            )
            db.playlistSourceDao().upsert(source)
            val secrets = InMemorySecretStore().apply {
                setSecrets(source.id, SourceSecrets(dispatcharrUrl = "https://dsp.example.com"))
            }
            var attrs = ""
            var m3uReads = 0
            val ok = OkHttpClient.Builder()
                .dns(fakeDns())
                .addInterceptor { chain ->
                    val req = chain.request()
                    val path = req.url.encodedPath
                    val body = when {
                        path.endsWith("/output/m3u") -> {
                            m3uReads++
                            "#EXTM3U\n" +
                                "#EXTINF:-1 tvg-id=\"ch1\" tvg-chno=\"1\" group-title=\"News\" $attrs,News 1\n" +
                                "https://dsp.example.com/proxy/ts/stream/uuid-1\n" +
                                "#EXTINF:-1 tvg-id=\"ch2\" tvg-chno=\"2\" group-title=\"Sports\" catchup=\"shift\" catchup-days=\"7\",Sports 2\n" +
                                "https://dsp.example.com/proxy/ts/stream/uuid-2\n"
                        }
                        else -> "<tv></tv>"
                    }
                    Response.Builder()
                        .request(req)
                        .protocol(Protocol.HTTP_1_1)
                        .code(200)
                        .message("OK")
                        .body(body.toResponseBody("text/plain".toMediaType()))
                        .build()
                }
                .build()
            createdClients += ok
            val repo = SyncRepository(db = db, secretProvider = secrets, httpClient = IptvHttpClient(ok))

            attrs = ""
            val r0 = m3uReads
            assertEquals(1, repo.syncAllEnabledSources().syncedSources)
            assertTrue(m3uReads > r0)
            val initial = db.channelDao().getBySource(source.id).single { it.tvgIdLower == "ch1" }
            assertFalse(initial.catchupDisabled)
            assertTrue(db.channelDao().getBySource(source.id).single { it.tvgIdLower == "ch2" }.hasCatchup)

            attrs = """catchup-days="0""""
            val r1 = m3uReads
            val rev1 = SyncRepository.catalogRevision.value
            assertEquals(1, repo.syncAllEnabledSources().syncedSources)
            assertTrue(m3uReads > r1)
            val disabled = db.channelDao().getBySource(source.id).single { it.tvgIdLower == "ch1" }
            assertEquals(initial.channelId, disabled.channelId)
            assertTrue(disabled.catchupDisabled, "Dispatcharr archive-only catchup-days=\"0\" must persist catchupDisabled=true")
            assertTrue(SyncRepository.catalogRevision.value > rev1)
            assertTrue(db.channelDao().getBySource(source.id).single { it.tvgIdLower == "ch2" }.hasCatchup)
            assertNull(
                StreamUrlResolver.resolveCatchupPlayback(
                    channel = disabled,
                    program = EpgProgramEntity(
                        sourceId = source.id,
                        tvgIdLower = "ch1",
                        startEpochSec = 1_796_400_000L,
                        endEpochSec = 1_796_403_600L,
                        title = "Past",
                    ),
                    source = source,
                    secrets = secrets.getSecrets(source.id),
                    nowEpochSec = 1_796_410_000L,
                ),
            )

            attrs = ""
            val r2 = m3uReads
            val rev2 = SyncRepository.catalogRevision.value
            assertEquals(1, repo.syncAllEnabledSources().syncedSources)
            assertTrue(m3uReads > r2)
            val restored = db.channelDao().getBySource(source.id).single { it.tvgIdLower == "ch1" }
            assertEquals(initial.channelId, restored.channelId)
            assertFalse(restored.catchupDisabled)
            assertTrue(SyncRepository.catalogRevision.value > rev2)

            val revUnchanged = SyncRepository.catalogRevision.value
            assertEquals(1, repo.syncAllEnabledSources().syncedSources)
            assertEquals(revUnchanged, SyncRepository.catalogRevision.value)
        } finally {
            db.close()
        }
    }
}
