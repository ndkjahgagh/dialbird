package com.dialbird.app

import androidx.room.useWriterConnection
import com.dialbird.app.data.config.BackupValidationError
import com.dialbird.app.data.config.BackupValidationException
import com.dialbird.app.data.config.ConfigBackupCodec
import com.dialbird.app.data.config.CustomSeedImporter
import com.dialbird.app.data.config.CustomSeedRecoveryStore
import com.dialbird.app.data.config.InMemoryPreferencesStore
import com.dialbird.app.data.config.InMemorySecretStore
import com.dialbird.app.data.config.PreferencesEditor
import com.dialbird.app.data.config.PreferencesStore
import com.dialbird.app.data.config.PlexConfig
import com.dialbird.app.data.config.ResolvedPlaybackRequest
import com.dialbird.app.data.config.SourceSecretProvider
import com.dialbird.app.data.config.SourceSecrets
import com.dialbird.app.data.config.StreamFieldCipher
import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.config.SyncedChannelPref
import com.dialbird.app.data.config.SyncedFavorite
import com.dialbird.app.data.config.SyncedWatchProgress
import com.dialbird.app.data.config.UserSyncBackend
import com.dialbird.app.data.config.UserSyncConfig
import com.dialbird.app.data.config.UserSyncPayload
import com.dialbird.app.data.config.UserSyncRepository
import com.dialbird.app.data.config.UserSyncResult
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.ChannelPrefEntity
import com.dialbird.app.data.db.ClassificationMode
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.EpgProgramEntity
import com.dialbird.app.data.db.ExtraEpgSourceEntity
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.db.PlexOfflineProgressOutboxEntity
import com.dialbird.app.data.db.SourceType
import com.dialbird.app.data.ingest.DispatcharrConfig
import com.dialbird.app.data.ingest.DispatcharrIngest
import com.dialbird.app.data.ingest.GuideHealthPolicy
import com.dialbird.app.data.ingest.GuideHealthStore
import com.dialbird.app.data.ingest.IptvHttpClient
import com.dialbird.app.data.ingest.PureXmltvPullParser
import com.dialbird.app.data.ingest.StreamingXmlCharReader
import com.dialbird.app.data.ingest.SyncRepository
import com.dialbird.app.data.ingest.XmlDecodedEncoding
import com.dialbird.app.data.ingest.XmltvPullCallbacks
import com.dialbird.app.data.ingest.XmltvStreamParser
import com.dialbird.app.data.ingest.XtreamClient
import com.dialbird.app.plex.PlexClient
import com.dialbird.app.plex.PlexOfflineOutboxSyncer
import com.dialbird.app.recording.LiveCapture
import com.dialbird.app.vod.VodDownloadManager
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import okhttp3.Dns
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import okio.IOException
import okio.Path.Companion.toPath
import okio.Source
import okio.Timeout
import okio.buffer
import okio.fakefilesystem.FakeFileSystem
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.InetAddress
import java.nio.file.Files
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.GZIPOutputStream
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class V340CodexAuditCoreDataTest {

    @AfterTest
    fun resetStaticState() {
        StreamUrlResolver.resetConfiguredSecretsForTest()
    }

    private fun testHttpClient(handler: (okhttp3.Request) -> Response): IptvHttpClient {
        val client = OkHttpClient.Builder()
            .dns(
                object : Dns {
                    override fun lookup(hostname: String): List<InetAddress> =
                        listOf(InetAddress.getByAddress(hostname, byteArrayOf(93.toByte(), 184.toByte(), 216.toByte(), 34)))
                },
            )
            .addInterceptor { chain -> handler(chain.request()) }
            .build()
        return IptvHttpClient(client)
    }

    private fun okResponse(
        req: okhttp3.Request,
        body: String,
        contentType: String = "text/plain",
        headers: Map<String, String> = emptyMap(),
    ): Response = Response.Builder()
        .request(req)
        .protocol(Protocol.HTTP_1_1)
        .code(200)
        .message("OK")
        .apply { headers.forEach { (k, v) -> header(k, v) } }
        .body(body.toResponseBody(contentType.toMediaType()))
        .build()

    private fun xmltvTime(epochSec: Long): String =
        DateTimeFormatter.ofPattern("uuuuMMddHHmmss Z").withZone(ZoneOffset.UTC).format(Instant.ofEpochSecond(epochSec))

    private fun programme(channel: String, start: Long, stop: Long, title: String, description: String = ""): String =
        """<programme channel="$channel" start="${xmltvTime(start)}" stop="${xmltvTime(stop)}"><title>$title</title><desc>$description</desc></programme>"""

    private fun interruptedXmltv(req: okhttp3.Request, prefix: String): Response {
        val remaining = Buffer().writeUtf8(prefix)
        val interruptedBody = object : ResponseBody() {
            private val bufferedSource = object : Source {
                override fun read(sink: Buffer, byteCount: Long): Long {
                    if (remaining.exhausted()) throw IOException("unexpected end of stream")
                    return remaining.read(sink, byteCount)
                }

                override fun timeout(): Timeout = Timeout.NONE
                override fun close() = Unit
            }.buffer()

            override fun contentType() = "application/xml".toMediaType()
            override fun contentLength(): Long = -1L
            override fun source() = bufferedSource
        }
        return okResponse(req, "").newBuilder().body(interruptedBody).build()
    }

    @Test
    fun d06PartialMultiFeedRefreshKeepsUnrefreshedProgramsOnSharedChannels() = runTest {
        val dir = Files.createTempDirectory("dialbird-d06-shared-guide").toFile()
        val db = DialbirdDatabase.buildJvmDatabase(File(dir, "test.db"))
        try {
            val src = PlaylistSourceEntity(
                id = "shared-guide",
                name = "Shared guide",
                sourceType = SourceType.M3U_PLAYLIST.name,
                classificationMode = ClassificationMode.CURATED_PASSTHROUGH.name,
                epgEtag = "previous",
                epgLastModified = "previous-date",
            )
            val secrets = InMemorySecretStore()
            secrets.setSecrets(src.id, SourceSecrets(
                playlistUrl = "https://provider.example.com/list.m3u",
                discoveredEpgUrls = listOf("https://guide.example.com/healthy.xml", "https://guide.example.com/failed.xml"),
            ))
            db.playlistSourceDao().upsert(src)
            db.channelDao().insertBatch(listOf(ChannelEntity(
                channelId = "shared-channel", sourceId = src.id, streamRef = "https://provider.example.com/channel.ts",
                tvgId = "shared", tvgIdLower = "shared", title = "Shared channel", visibility = "visible",
            )))
            val start = Instant.now().epochSecond
            val stop = start + 3_600
            db.epgProgramDao().insertBatch(listOf(
                EpgProgramEntity(sourceId = src.id, tvgIdLower = "shared", startEpochSec = start, endEpochSec = stop,
                    title = "Refreshed show", description = "Old metadata"),
                EpgProgramEntity(sourceId = src.id, tvgIdLower = "shared", startEpochSec = start, endEpochSec = stop,
                    title = "Coincident show from failed feed"),
                EpgProgramEntity(sourceId = src.id, tvgIdLower = "shared", startEpochSec = stop, endEpochSec = stop + 3_600,
                    title = "Later show from failed feed"),
            ))
            val repo = SyncRepository(db = db, secretProvider = secrets, httpClient = testHttpClient { req ->
                if (req.url.encodedPath == "/healthy.xml") {
                    okResponse(req, "<tv>" + programme("shared", start, stop, "Refreshed show", "New metadata") + "</tv>")
                } else {
                    okResponse(req, "<tv>" + programme("shared", start, stop, "Truncated attempt"))
                }
            })

            val result = repo.syncEpgOnlyEnabledSources()
            val actual = db.epgProgramDao().getProgramsForSourceChannelInWindow(src.id, "shared", start - 1, stop + 7_200)
            assertTrue(result.errorMessages.isNotEmpty())
            // P1-39: Higher-priority refreshed feed supersedes overlapping legacy/lower-priority slot (eliminating
            // duplicate coincident guide entries) while preserving non-overlapping rows from the failed feed.
            assertEquals(
                setOf("Refreshed show", "Later show from failed feed"),
                actual.map { it.title }.toSet(),
            )
            assertEquals("New metadata", actual.single { it.title == "Refreshed show" }.description)
            val persisted = db.playlistSourceDao().getById(src.id)!!
            assertEquals("previous", persisted.epgEtag)
            assertEquals("previous-date", persisted.epgLastModified)
        } finally {
            db.close()
            dir.deleteRecursively()
        }
    }

    @Test
    fun backupRecognizesOpaqueFilenameStemsAndAdultFilterAllowsSpanishOrdinals() {
        for (suffix in listOf("", ".xml", ".xml.gz")) {
            assertTrue(ConfigBackupCodec.urlMayContainCredentials("https://epg.example.com/feed/a0b1c2d3e4f56789$suffix"))
        }
        assertFalse(ConfigBackupCodec.urlMayContainCredentials("https://epg.example.com/feed/schedule.xml.gz"))
        for (name in listOf("La Sexta", "Sexto", "Sexton News", "Sextet", "Sextant", "Sextuplets")) {
            assertFalse(com.dialbird.app.data.config.ParentalGate.isAdultCategory(name), name)
        }
        for (name in listOf(
            "Sex", "Sexe", "Sexo", "Sexy", "Sexual", "Sexxx", "SEXFILME", "Sexfilm", "SEXKANAL", "SEXSHOP",
            "Sexting", "Sexchat", "SexTV", "Sex Videos", "Sextape", "Sextoys", "Sextube",
        )) {
            assertTrue(com.dialbird.app.data.config.ParentalGate.isAdultCategory(name), name)
        }
    }

    @Test
    fun manualArchiveRequiresTheTemplateIdOnlyWhenReferenced() {
        val channel = ChannelEntity(
            channelId = "ch", sourceId = "s", title = "News", streamRef = "https://tv.example.com/live.ts",
            hasCatchup = true, catchupDays = 3, catchupSource = "https://tv.example.com/archive/{catchup-id}.ts",
        )
        fun archive(id: String) = StreamUrlResolver.resolveManualArchivePlaybackAtDnsIndex(
            channel, null, SourceSecrets(), startEpochSec = 1_700_000_000L,
            nowEpochSec = 1_700_010_000L, catchupId = id,
        )
        assertNull(archive(" "))
        assertTrue(assertNotNull(archive("abc")).url.contains("abc"))
    }

    @Test
    fun d08D18XtreamEditorDropsFormerHostsAndKeepsLiteralMirrorPaths() {
        val first = "https://first-mirror.example.com/channel,pack;v2"
        val second = "https://second-mirror.example.com/account"
        val previous = SourceSecrets(
            xtreamBaseUrl = "https://provider.example.com",
            xtreamBackupBaseUrl = "https://backup.example.com/legacy",
            xtreamFallbackBaseUrls = listOf(first, second),
            xtreamUsername = "previous-user",
            xtreamPassword = "previous-password",
        )
        val renamed = StreamUrlResolver.resolveXtreamEditorEndpoints(
            previous, "https://provider.example.com/", "previous-user", "previous-password",
            previous.xtreamBackupBaseUrl, previous.xtreamFallbackBaseUrls,
        )
        assertEquals(previous.xtreamBackupBaseUrl, renamed.backupBaseUrl)
        val rotated = StreamUrlResolver.resolveXtreamEditorEndpoints(
            previous, previous.xtreamBaseUrl, "updated", "updated", previous.xtreamBackupBaseUrl,
            previous.xtreamFallbackBaseUrls,
        )
        assertEquals(renamed, rotated)
        assertEquals(listOf(first, second), renamed.fallbackBaseUrls)
        assertEquals(listOf(first, second), StreamUrlResolver.parseXtreamEditorFallbackUrls("$first, $second"))
        assertEquals(listOf(first, second), StreamUrlResolver.parseXtreamEditorFallbackUrls(",; $first, $second; ,"))
        assertEquals(listOf(first, second), StreamUrlResolver.parseXtreamEditorFallbackUrls("$first;$second;"))
        assertEquals(emptyList(), StreamUrlResolver.parseXtreamEditorFallbackUrls(""))
        assertEquals(emptyList(), StreamUrlResolver.parseXtreamEditorFallbackUrls("   \n\t  "))
        assertEquals(emptyList(), StreamUrlResolver.parseXtreamEditorFallbackUrls(" , ; , \n ; "))

        val replacement = StreamUrlResolver.resolveXtreamEditorEndpoints(
            previous, "https://replacement.example.com", "replacement-user", "replacement-password",
            "https://BACKUP.example.com/another-path",
            listOf(first, second, "https://new-mirror.example.com"),
        )
        assertEquals("", replacement.backupBaseUrl)
        assertEquals(listOf("https://new-mirror.example.com"), replacement.fallbackBaseUrls)
    }

    // D06: Structural XMLTV completeness validation inside PullParser.parseStep
    @Test
    fun d06XmltvRejectsTruncatedAndMalformedDocuments() = runTest {
        val malformedInputs = listOf(
            "",
            "<rss><channel/></rss>",
            "<tv><programme start=\"20261208000000 +0000\" channel=\"ch1\"><title>Unclosed",
            "<tv><channel id=\"ch1\"><live/",
            "<tv><channel id=\"unterminated>",
            "<tv><!-- unterminated comment</tv>",
            "<tv><programme><![CDATA[unterminated</tv>",
            "<tv><channel></programme></tv>",
            "<tv></tv><tv></tv>",
        )
        for (xml in malformedInputs) {
            assertFailsWith<IOException>(message = "Expected IOException for XML: $xml") {
                XmltvStreamParser.parseAndStreamBatchesAsync(
                    source = Buffer().writeUtf8(xml),
                    sourceId = "s",
                    activeTvgIdsLower = setOf("ch1"),
                    windowStartEpochSec = 0L,
                    windowEndEpochSec = Long.MAX_VALUE,
                ) {}
            }
            assertFailsWith<IOException>(message = "Expected PureXmltvPullParser IOException for XML: $xml") {
                val parser = PureXmltvPullParser(StreamingXmlCharReader(Buffer().writeUtf8(xml), XmlDecodedEncoding.Utf8))
                val cb = object : XmltvPullCallbacks {
                    override fun onStartElement(
                        tagLower: String,
                        attrId: String?,
                        attrChannel: String?,
                        attrStart: String?,
                        attrStop: String?,
                        attrSrc: String?,
                        attrCatchupId: String?,
                        attrSystem: String?,
                    ) = Unit

                    override fun onCharacters(text: String) = Unit
                    override fun onEndElement(tagLower: String) = Unit
                }
                while (parser.parseStep(cb)) Unit
            }
        }
    }

    // D05 & D24: M3U transient retry resets rawCount and persists provisional counts atomically even when Pass 2 EPG fails
    @Test
    fun d05AndD24ResetReadCountAndSaveProvisionalCountsAtomically() = runTest {
        val dir = Files.createTempDirectory("dialbird-d05").toFile()
        val db = DialbirdDatabase.buildJvmDatabase(File(dir, "test.db"))
        try {
            val secretsStore = InMemorySecretStore()
            val healthDir = File(dir, "health.json").absolutePath.toPath()
            val healthStore = GuideHealthStore(storagePath = healthDir)
            val src = PlaylistSourceEntity(
                id = "src_m3u",
                name = "Test M3U",
                sourceType = SourceType.M3U_PLAYLIST.name,
                classificationMode = ClassificationMode.CURATED_PASSTHROUGH.name,
            )
            db.playlistSourceDao().upsert(src)
            secretsStore.setSecrets(
                src.id,
                SourceSecrets(
                    playlistUrl = "https://primary.example.com/list.m3u",
                    epgUrl = "https://primary.example.com/guide.xml",
                ),
            )

            var playlistAttempts = 0
            var epgAttempts = 0
            val repo = SyncRepository(
                db = db,
                secretProvider = secretsStore,
                httpClient = testHttpClient { req ->
                    val path = req.url.encodedPath
                    if (path.endsWith("/guide.xml")) {
                        epgAttempts++
                        Response.Builder()
                            .request(req)
                            .protocol(Protocol.HTTP_1_1)
                            .code(503)
                            .message("Service Unavailable")
                            .body("epg down".toResponseBody("text/plain".toMediaType()))
                            .build()
                    } else {
                        playlistAttempts++
                        if (playlistAttempts == 1) {
                            throw java.io.EOFException("unexpected end of stream")
                        }
                        okResponse(
                            req,
                            """
                            #EXTM3U
                            #EXTINF:-1 tvg-id="ch1" group-title="News",News One
                            https://stream.example.com/live1.ts
                            #EXTINF:-1 tvg-id="ch2" group-title="Sports",Sports One
                            https://stream.example.com/live2.ts
                            """.trimIndent(),
                            headers = mapOf("ETag" to "\"v2\"", "Last-Modified" to "Tue, 08 Dec 2026 10:00:00 GMT"),
                        )
                    }
                },
                guideHealthStore = healthStore,
            )

            val summary = repo.syncAllEnabledSources()
            assertEquals(1, summary.syncedSources)
            assertTrue(playlistAttempts >= 2, "Expected transient retry after EOFException")
            assertTrue(epgAttempts >= 1, "Expected Pass 2 EPG attempt")
            assertTrue(summary.errorMessages.isNotEmpty(), "Expected Pass 2 EPG failure warning")
            val updated = db.playlistSourceDao().getById(src.id)!!
            // rawCount must reset on retry (2, not accumulated) and provisional counts survive Pass 2 EPG error.
            assertEquals(2, updated.lastSyncReadCount)
            assertEquals(2, updated.lastSyncChannelCount)
            assertEquals("\"v2\"", updated.playlistEtag)
            assertTrue(updated.lastSyncError.contains("503"))
        } finally {
            db.close()
            dir.deleteRecursively()
        }
    }

    // D07 & D23: SyncRepository passes plexConfig and preserves unresolved playlist errors during EPG-only refresh
    @Test
    fun d07AndD23PassPlexConfigAndPreservePlaylistErrorAcrossEpgRefresh() = runTest {
        val dir = Files.createTempDirectory("dialbird-d23").toFile()
        val db = DialbirdDatabase.buildJvmDatabase(File(dir, "test.db"))
        try {
            val secretsStore = InMemorySecretStore()
            secretsStore.setPlexConfig(
                PlexConfig(
                    enabled = true,
                    accountToken = "plex-tok-secret",
                    serverAccessToken = "srv-tok-secret",
                    wanBaseUrls = listOf("https://plex.example.com:32400"),
                ),
            )
            val healthDir = File(dir, "guide_health.json").absolutePath.toPath()
            val healthStore = GuideHealthStore(storagePath = healthDir)
            val src = PlaylistSourceEntity(
                id = "src_m3u_err",
                name = "Flaky Provider",
                sourceType = SourceType.M3U_PLAYLIST.name,
                classificationMode = ClassificationMode.CURATED_PASSTHROUGH.name,
            )
            db.playlistSourceDao().upsert(src)
            db.channelDao().insertBatch(
                listOf(
                    ChannelEntity(
                        channelId = "ch_existing",
                        sourceId = src.id,
                        streamRef = "https://cdn.example.com/1.ts",
                        tvgId = "epg.one",
                        tvgIdLower = "epg.one",
                        title = "Channel One",
                        visibility = "visible",
                    ),
                ),
            )

            var failPlaylist = true
            val start = Instant.now().epochSecond
            val httpClient = testHttpClient { req ->
                val url = req.url.toString()
                when {
                    "list.m3u" in url && failPlaylist -> Response.Builder()
                        .request(req).protocol(Protocol.HTTP_1_1).code(502).message("Bad Gateway")
                        .body("".toResponseBody(null)).build()
                    "epg.xml" in url -> okResponse(
                        req,
                        "<tv>" + programme("epg.one", start, start + 3_600, "Live Broadcast") + "</tv>",
                        contentType = "application/xml",
                    )
                    else -> okResponse(
                        req,
                        """
                        #EXTM3U
                        #EXTINF:-1 tvg-id="epg.one" group-title="General",Channel One
                        https://cdn.example.com/1.ts
                        """.trimIndent(),
                    )
                }
            }
            val repo = SyncRepository(db = db, secretProvider = secretsStore, httpClient = httpClient, guideHealthStore = healthStore)
            secretsStore.setSecrets(
                src.id,
                SourceSecrets(
                    playlistUrl = "https://cdn.example.com/list.m3u",
                    epgUrl = "https://cdn.example.com/epg.xml",
                ),
            )

            // 1. Playlist sync fails -> recorded in GuideHealthStore & DB, and SyncRepository registered Plex token with StreamUrlResolver
            val firstSummary = repo.syncAllEnabledSources()
            assertEquals(1, firstSummary.failedSources)
            assertTrue("plex-tok-secret" in StreamUrlResolver.activeConfiguredSecrets())
            assertFalse(StreamUrlResolver.isCredentialSafeTransport("http://untrusted.example.com/?token=plex-tok-secret"))

            // 2. The next process reads the previous outcome before a guide-only refresh.
            failPlaylist = false
            val reloadedStore = GuideHealthStore(storagePath = healthDir)
            val restartedRepo = SyncRepository(
                db = db, secretProvider = secretsStore, httpClient = httpClient, guideHealthStore = reloadedStore,
            )
            val epgSummary = restartedRepo.syncEpgOnlyEnabledSources()
            val afterSrc = db.playlistSourceDao().getById(src.id)!!
            assertTrue(afterSrc.lastSyncError.isNotBlank(), "Playlist failure must remain visible across EPG-only refresh")
            val policySummary = GuideHealthPolicy.evaluate(
                enabledSources = listOf(afterSrc),
                entriesBySourceId = reloadedStore.snapshot(),
                extraEpgSources = emptyList(),
                totalVisibleChannels = 1,
                totalGuidePrograms = 1,
                isSyncing = false,
            )
            assertTrue(policySummary.hasPlaylistSyncError)
            assertEquals(1, epgSummary.syncedSources)
            assertEquals(0, epgSummary.failedSources)

            // 3. Once playlist sync succeeds again, lastPlaylistError & lastSyncError clear cleanly
            val recoveredSummary = restartedRepo.syncAllEnabledSources()
            assertEquals(1, recoveredSummary.syncedSources)
            assertEquals("", db.playlistSourceDao().getById(src.id)!!.lastSyncError)
            assertEquals("", reloadedStore.snapshot()[src.id]?.lastPlaylistError.orEmpty())
        } finally {
            db.close()
            dir.deleteRecursively()
        }
    }

    @Test
    fun d22InterruptedXmltvBodyAndFailedPromotionUseOnlyThePublishedMirrorStats() = runTest {
        val dir = Files.createTempDirectory("dialbird-d22").toFile()
        val db = DialbirdDatabase.buildJvmDatabase(File(dir, "test.db"))
        try {
            val secretsStore = InMemorySecretStore()
            val src = PlaylistSourceEntity(
                id = "src_xt",
                name = "Xtream Mirror Source",
                sourceType = SourceType.XTREAM.name,
                classificationMode = ClassificationMode.CURATED_PASSTHROUGH.name,
            )
            db.playlistSourceDao().upsert(src)
            val sec = SourceSecrets(
                xtreamBaseUrl = "https://bad-primary.example.com",
                xtreamBackupBaseUrl = "https://good-backup.example.com",
                xtreamUsername = "u1",
                xtreamPassword = "p1",
            )
            secretsStore.setSecrets(src.id, sec)
            db.channelDao().insertBatch(
                listOf(
                    ChannelEntity(
                        channelId = "xt_ch_1",
                        sourceId = src.id,
                        streamRef = "xtream:live:101.ts",
                        tvgId = "xt1",
                        tvgIdLower = "xt1",
                        title = "Backup Sports",
                        visibility = "visible",
                    ),
                ),
            )

            db.useWriterConnection { connection ->
                connection.usePrepared(
                    """CREATE TRIGGER reject_primary_promotion BEFORE UPDATE OF sourceId ON epg_programs
                        WHEN NEW.sourceId = 'src_xt' AND OLD.title = 'Rejected guide'
                        BEGIN SELECT RAISE(ABORT, 'test promotion failure'); END"""
                ) { it.step() }
                connection.usePrepared(
                    """CREATE TRIGGER reject_primary_promotion_insert BEFORE INSERT ON epg_programs
                        WHEN NEW.sourceId = 'src_xt' AND NEW.title = 'Rejected guide'
                        BEGIN SELECT RAISE(ABORT, 'test promotion failure'); END"""
                ) { it.step() }
            }
            val start = Instant.now().epochSecond
            val attempts = CopyOnWriteArrayList<String>()
            val health = GuideHealthStore()
            var interruptPrimary = true
            var interruptBackup = false
            val repo = SyncRepository(
                db = db,
                secretProvider = secretsStore,
                httpClient = testHttpClient { req ->
                    attempts += req.url.host
                    if (req.url.host == "bad-primary.example.com") {
                        val body = "<tv>" + programme("xt1", start, start + 3_600, "Rejected guide")
                        if (interruptPrimary) interruptedXmltv(req, body) else okResponse(req, "$body</tv>")
                    } else {
                        val body = "<tv>" + programme("xt1", start, start + 3_600, "Recovered Guide Show")
                        if (interruptBackup) interruptedXmltv(req, body) else okResponse(req, "$body</tv>")
                    }
                },
                guideHealthStore = health,
            )
            for (interrupt in listOf(true, false)) {
                interruptPrimary = interrupt
                attempts.clear()
                val summary = repo.syncEpgOnlyEnabledSources()
                assertEquals(1, summary.syncedSources)
                assertEquals(0, summary.failedSources)
                assertEquals("bad-primary.example.com", attempts.first())
                assertEquals("good-backup.example.com", attempts.last())
                assertEquals(1, db.epgProgramDao().countForSource(src.id))
                assertEquals(1, health.snapshot().getValue(src.id).programsParsedRaw)
                assertEquals(1, health.snapshot().getValue(src.id).programsKept)
            }

            interruptPrimary = true
            interruptBackup = true
            val summary = repo.syncEpgOnlyEnabledSources()
            assertEquals(1, summary.failedSources)
            val cached = db.epgProgramDao().getProgramsForSourceChannelInWindow(src.id, "xt1", start - 1, start + 7_200)
            assertEquals("Recovered Guide Show", cached.single().title)
        } finally {
            db.close()
            dir.deleteRecursively()
        }
    }

    // D17: Encrypt backup rejects >2 MiB envelopes; UserSync compacts aged tombstones and skips untouched default channel prefs
    @Test
    fun d17EnforcesBackupCeilingAndSkipsDefaultChannelPrefs() = runTest {
        val dir = Files.createTempDirectory("dialbird-d17").toFile()
        val db = DialbirdDatabase.buildJvmDatabase(File(dir, "test.db"))
        try {
            // 1. Encrypt oversize payload fails before returning
            val hugePlaintext = "{\"padding\":\"" + "A".repeat(ConfigBackupCodec.MAX_BACKUP_BYTES) + "\"}"
            val exc = assertFailsWith<BackupValidationException> {
                ConfigBackupCodec.encryptBackupJson(hugePlaintext, "StrongPassphrase123!")
            }
            assertEquals(BackupValidationError.TOO_LARGE, exc.code)

            // 2. Untouched default ChannelPrefEntity rows omitted from UserSyncPayload export
            db.channelPrefDao().upsertAll(
                listOf(
                    ChannelPrefEntity(channelId = "default_ch"),
                    ChannelPrefEntity(channelId = "custom_ch", customTitle = "Renamed ESPN"),
                ),
            )
            val syncRepo = UserSyncRepository(
                db = db,
                prefs = InMemoryPreferencesStore(),
                secretProvider = InMemorySecretStore(),
                webDavTransport = com.dialbird.app.data.config.WebDavSyncTransport(testHttpClient { req ->
                    okResponse(req, "")
                }),
            )
            val exported = syncRepo.exportLocalPayload(deviceId = "dev-1", exportedAtMs = 5_000_000_000_000L)
            assertEquals(listOf("custom_ch"), exported.channelPrefs.map { it.channelId })

            // 3. Aged tombstones compacted out of mergeSyncPayloads
            val oldTs = 1_000L
            val nowTs = 20_000_000_000L
            val local = UserSyncPayload(
                exportedAtEpochMs = nowTs,
                deviceId = "d1",
                favorites = listOf(SyncedFavorite(profileId = "default", channelId = "old_del", updatedAtEpochMs = oldTs, deleted = true)),
                watchProgress = listOf(SyncedWatchProgress(profileId = "default", itemKey = "k", itemType = "vod", itemId = "1", title = "", positionMs = 0L, durationMs = 0L, updatedAtEpochMs = oldTs, deleted = true)),
                channelPrefs = listOf(SyncedChannelPref(channelId = "old_cp", updatedAtEpochMs = oldTs, deleted = true)),
            )
            val remote = UserSyncPayload(exportedAtEpochMs = nowTs, deviceId = "d2")
            val merged = UserSyncRepository.mergeSyncPayloads(local, remote)
            assertTrue(merged.favorites.isEmpty())
            assertTrue(merged.watchProgress.isEmpty())
            assertTrue(merged.channelPrefs.isEmpty())
        } finally {
            db.close()
            dir.deleteRecursively()
        }
    }

    // D19 & D20: Visible FTS channel IDs & ranked visible EPG search
    @Test
    fun d19AndD20DaoSearchIdsAndRankedVisiblePrograms() = runTest {
        val dir = Files.createTempDirectory("dialbird-d19").toFile()
        val db = DialbirdDatabase.buildJvmDatabase(File(dir, "test.db"))
        try {
            db.playlistSourceDao().upsert(
                PlaylistSourceEntity(
                    id = "s1",
                    name = "S1",
                    sourceType = SourceType.M3U_PLAYLIST.name,
                    classificationMode = ClassificationMode.CURATED_PASSTHROUGH.name,
                    priority = 1,
                ),
            )
            db.channelDao().insertBatch(
                listOf(
                    ChannelEntity(
                        channelId = "ch_espn",
                        sourceId = "s1",
                        streamRef = "https://s.example.com/espn.ts",
                        tvgId = "espn.us",
                        tvgIdLower = "espn.us",
                        title = "ESPN HD",
                        visibility = "visible",
                    ),
                    ChannelEntity(
                        channelId = "ch_hidden",
                        sourceId = "s1",
                        streamRef = "https://s.example.com/espn2.ts",
                        tvgId = "espn.hidden",
                        tvgIdLower = "espn.hidden",
                        title = "ESPN Hidden",
                        visibility = "hidden_pool",
                    ),
                ),
            )
            val matchedIds = db.channelDao().searchVisibleFtsIds("espn*", limit = 100_000)
            assertEquals(listOf("ch_espn"), matchedIds)

            val now = 1_700_000_000L
            db.epgProgramDao().insertBatch(
                listOf(
                    EpgProgramEntity(sourceId = "s1", tvgIdLower = "espn.us", startEpochSec = now - 7200, endEpochSec = now - 3600, title = "ESPN Replay Earlier"),
                    EpgProgramEntity(sourceId = "s1", tvgIdLower = "espn.us", startEpochSec = now + 3600, endEpochSec = now + 7200, title = "ESPN Upcoming Show"),
                    EpgProgramEntity(sourceId = "s1", tvgIdLower = "espn.us", startEpochSec = now - 600, endEpochSec = now + 1800, title = "ESPN Live Center"),
                    EpgProgramEntity(sourceId = "s1", tvgIdLower = "espn.hidden", startEpochSec = now - 600, endEpochSec = now + 1800, title = "ESPN Hidden Live"),
                ),
            )
            val ranked = db.epgProgramDao().searchVisibleProgramsRankedFts(
                ftsQuery = "espn*",
                tvgIdsLower = listOf("espn.us"),
                nowEpochSec = now,
                minEndSec = now - 86_400L,
                limit = 10,
            )
            assertEquals(
                listOf("ESPN Live Center", "ESPN Upcoming Show", "ESPN Replay Earlier"),
                ranked.map { it.title },
            )
        } finally {
            db.close()
            dir.deleteRecursively()
        }
    }

    // D26 & D27: LiveCapture finite multi-host failover & XtreamClient.fetchShortEpgWithFailoverAsync
    @Test
    fun d26AndD27DvrFailoverOrderAndShortEpgMirrorFailover() = runTest {
        val primarySrc = PlaylistSourceEntity(
            id = "xt1",
            name = "Primary XT",
            sourceType = SourceType.XTREAM.name,
            classificationMode = ClassificationMode.CURATED_PASSTHROUGH.name,
        )
        val peerSrc = PlaylistSourceEntity(
            id = "xt2",
            name = "Peer XT",
            sourceType = SourceType.XTREAM.name,
            classificationMode = ClassificationMode.CURATED_PASSTHROUGH.name,
        )
        val secretsMap = mapOf(
            "xt1" to SourceSecrets(
                xtreamBaseUrl = "https://p1.example.com",
                xtreamBackupBaseUrl = "https://p2.example.com",
                xtreamFallbackBaseUrls = listOf("https://p3.example.com"),
                xtreamUsername = "u1",
                xtreamPassword = "pw1",
            ),
            "xt2" to SourceSecrets(
                xtreamBaseUrl = "https://peer1.example.com",
                xtreamBackupBaseUrl = "https://peer2.example.com",
                xtreamUsername = "u2",
                xtreamPassword = "pw2",
            ),
        )
        val primaryCh = ChannelEntity(channelId = "c1", sourceId = "xt1", streamRef = "xtream:live:10.ts", title = "Ch")
        val peerCh = ChannelEntity(channelId = "c2", sourceId = "xt2", streamRef = "xtream:live:20.ts", title = "Ch Peer")

        val specs = LiveCapture.buildOrderedDvrFailoverSpecs(
            primaryChannel = primaryCh,
            primarySource = primarySrc,
            primarySecrets = secretsMap.getValue("xt1"),
            primaryUrl = "https://p1.example.com/live/u1/pw1/10.ts",
            peers = listOf(peerCh to peerSrc),
            secretsForSource = { secretsMap.getValue(it) },
            globalDefaultUserAgent = "Dialbird",
        )
        assertEquals(
            listOf("p2.example.com", "p3.example.com", "peer1.example.com", "peer2.example.com"),
            specs.map { okhttp3.HttpUrl.run { it.url.substringAfter("://").substringBefore("/") } },
        )

        // D27: fetchShortEpgWithFailoverAsync starts at preferredDnsIndex and fails over across mirrors
        val triedHosts = CopyOnWriteArrayList<String>()
        val client = XtreamClient(
            testHttpClient { req ->
                val host = req.url.host
                triedHosts.add(host)
                if (host == "p2.example.com") {
                    Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(503).message("Unavailable")
                        .body("".toResponseBody(null)).build()
                } else {
                    okResponse(
                        req,
                        """{"epg_listings":[{"id":"1","title":"U2FtcGxlIFNob3c=","start_timestamp":"1700000000","stop_timestamp":"1700003600","description":""}]}""",
                        contentType = "application/json",
                    )
                }
            },
        )
        val epgItems = client.fetchShortEpgWithFailoverAsync(
            sourceId = "xt1",
            secrets = secretsMap.getValue("xt1"),
            streamId = "10",
            userAgent = "Dialbird",
            preferredDnsIndex = 1,
        )
        assertEquals(listOf("p2.example.com", "p3.example.com"), triedHosts.toList())
        assertEquals(1, epgItems.size)
        assertEquals("Sample Show", epgItems.single().title)
    }

    @Test
    fun d32CustomSeedRollsBackAfterTheVaultWasChangedAndRecoversAnInterruptedRollback() = runTest {
        val dir = Files.createTempDirectory("dialbird-d32").toFile()
        val db = DialbirdDatabase.buildJvmDatabase(File(dir, "test.db"))
        val backing = InMemorySecretStore()
        val prefs = InMemoryPreferencesStore()
        var writes = 0
        var failRestore = false
        val secretStore = object : SourceSecretProvider by backing, CustomSeedRecoveryStore by backing {
            override fun setSecretsBatch(updates: Map<String, SourceSecrets>) {
                backing.setSecretsBatch(updates)
                writes++
            }

            override fun restoreRawSecretSnapshot(snapshot: Map<String, String?>) {
                if (failRestore) throw IOException("fixture vault unavailable")
                backing.restoreRawSecretSnapshot(snapshot)
            }
        }
        try {
            val original = PlaylistSourceEntity(
                id = "old_src",
                name = "Existing",
                sourceType = SourceType.M3U_PLAYLIST.name,
                classificationMode = ClassificationMode.CURATED_PASSTHROUGH.name,
            )
            db.playlistSourceDao().upsert(original)
            backing.setSecrets(original.id, SourceSecrets(playlistUrl = "https://existing.example.com/a.m3u"))
            db.useWriterConnection { connection ->
                connection.usePrepared(
                    """CREATE TRIGGER reject_seed_source BEFORE INSERT ON playlist_sources
                        WHEN NEW.id = 'src_seed_new'
                        BEGIN SELECT RAISE(ABORT, 'test source commit failure'); END"""
                ) { it.step() }
            }
            val payload = CustomSeedImporter.parseSeedJson(
                """
                {
                  "seedId": "seed-rollback-test",
                  "replaceExisting": true,
                  "sources": [
                    {
                      "id": "old_src",
                      "name": "Replaced",
                      "sourceType": "M3U_PLAYLIST",
                      "playlistUrl": "https://new.example.com/replacement.m3u"
                    },
                    {
                      "id": "src_seed_new",
                      "name": "Seeded",
                      "sourceType": "M3U_PLAYLIST",
                      "playlistUrl": "https://new.example.com/list.m3u"
                    }
                  ]
                }
                """.trimIndent(),
            )!!
            for (interruptRollback in listOf(false, true)) {
                failRestore = interruptRollback
                assertFailsWith<Exception> {
                    CustomSeedImporter.applyPayloadSuspend(payload, prefs, db, secretStore)
                }
                assertEquals(original, db.playlistSourceDao().getById(original.id))
                assertNull(db.playlistSourceDao().getById("src_seed_new"))
                if (interruptRollback) {
                    assertTrue(prefs.getBoolean(CustomSeedImporter.PREF_SEED_RECOVERY_PENDING))
                    assertNotNull(backing.readSeedRecovery())
                    assertEquals("https://new.example.com/replacement.m3u", backing.getSecrets(original.id).playlistUrl)
                    CustomSeedImporter.recoverPendingImport(prefs, { db }, backing)
                }
                assertEquals("https://existing.example.com/a.m3u", backing.getSecrets(original.id).playlistUrl)
                assertFalse("src_seed_new" in backing.allSecrets())
                assertNull(prefs.getString(CustomSeedImporter.PREF_SEED_APPLIED_ID))
                assertFalse(prefs.getBoolean(CustomSeedImporter.PREF_SEED_RECOVERY_PENDING))
                assertNull(backing.readSeedRecovery())
            }
            assertEquals(2, writes)
        } finally {
            db.close()
            dir.deleteRecursively()
        }
    }

    @Test
    fun d32CommittedSqliteSeedIsFinalizedOnRestartAfterRevisionMarkerWriteFails() = runTest {
        val dir = Files.createTempDirectory("dialbird-d32-commit-recovery").toFile()
        val dbFile = File(dir, "test.db")
        val backing = InMemorySecretStore()
        val storedPrefs = InMemoryPreferencesStore()
        var failNextPreferenceWrite = false
        val prefs = object : PreferencesStore by storedPrefs {
            override fun edit(commit: Boolean, block: PreferencesEditor.() -> Unit): Boolean =
                if (failNextPreferenceWrite) {
                    failNextPreferenceWrite = false
                    false
                } else {
                    storedPrefs.edit(commit, block)
                }
        }
        try {
            val source = PlaylistSourceEntity(
                id = "account",
                name = "Original",
                sourceType = SourceType.M3U_PLAYLIST.name,
                classificationMode = ClassificationMode.CURATED_PASSTHROUGH.name,
            )
            val retired = source.copy(id = "retired", name = "Retired")
            val old = SourceSecrets(playlistUrl = "https://original.example.com/list.m3u")
            val replacement = SourceSecrets(playlistUrl = "https://replacement.example.com/list.m3u")
            val db = DialbirdDatabase.buildJvmDatabase(dbFile)
            try {
                db.playlistSourceDao().upsert(source)
                db.playlistSourceDao().upsert(retired)
                backing.setSecrets(source.id, old)
                backing.setSecrets(retired.id, old)
                assertFailsWith<IllegalStateException> {
                    CustomSeedImporter.applyPayloadSuspend(
                        payload = CustomSeedImporter.CustomSeedPayload(
                            seedId = "revision-two",
                            replaceExisting = true,
                            entries = listOf(CustomSeedImporter.SeedEntry(source.copy(name = "Updated"), replacement)),
                        ),
                        prefs = prefs,
                        db = db,
                        secretStore = backing,
                        clearStartupCache = { failNextPreferenceWrite = true },
                        digest = "fixture-digest",
                    )
                }
                assertTrue(prefs.getBoolean(CustomSeedImporter.PREF_SEED_RECOVERY_PENDING))
                assertNull(prefs.getString(CustomSeedImporter.PREF_SEED_APPLIED_ID))
            } finally {
                db.close()
            }
            val restarted = DialbirdDatabase.buildJvmDatabase(dbFile)
            try {
                CustomSeedImporter.recoverPendingImport(prefs, { restarted }, backing)
                assertEquals("Updated", restarted.playlistSourceDao().getById(source.id)?.name)
                assertEquals(replacement, backing.getSecrets(source.id))
                assertNull(restarted.playlistSourceDao().getById(retired.id))
                assertFalse(retired.id in backing.allSecrets())
                assertEquals("revision-two", prefs.getString(CustomSeedImporter.PREF_SEED_APPLIED_ID))
                assertEquals("fixture-digest", prefs.getString(CustomSeedImporter.PREF_SEED_SHA256))
                assertFalse(prefs.getBoolean(CustomSeedImporter.PREF_SEED_RECOVERY_PENDING))
                assertNull(backing.readSeedRecovery())
            } finally {
                restarted.close()
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    // D34: HTTP 416 resume rejects stale .part when ETag / Last-Modified mismatches and restarts from byte 0
    @Test
    fun d34ValidateComplete416RejectsMismatchedValidators() {
        val ckpt = VodDownloadManager.Companion.VodDownloadCheckpoint(
            etag = "\"v1\"",
            lastModified = "Mon, 07 Dec 2026 00:00:00 GMT",
            totalBytes = 1024L,
        )
        assertTrue(
            VodDownloadManager.validateComplete416Response(
                existingPartBytes = 1024L,
                probeTotalBytes = 1024L,
                probeEtag = "\"v1\"",
                probeLastModified = "Mon, 07 Dec 2026 00:00:00 GMT",
                checkpoint = ckpt,
            ),
        )
        assertFalse(
            VodDownloadManager.validateComplete416Response(
                existingPartBytes = 1024L,
                probeTotalBytes = 1024L,
                probeEtag = "\"v2\"",
                probeLastModified = "Mon, 07 Dec 2026 00:00:00 GMT",
                checkpoint = ckpt,
            ),
        )
        assertFalse(
            VodDownloadManager.validateComplete416Response(
                existingPartBytes = 1024L,
                probeTotalBytes = 1024L,
                probeEtag = "\"v2\"",
                probeLastModified = "",
                checkpoint = null,
            ),
        )
    }

    // D49 / D10 [PlexConfig]: homeSessionLocked returns blank token for both implicit and explicit userUuid
    @Test
    fun d49LockedPlexConfigWithholdsTokenEvenNonStrict() = runTest {
        val cfg = PlexConfig(
            enabled = true,
            accountToken = "acct-tok",
            serverAccessToken = "srv-tok",
            ownerUserUuid = "owner-1",
            activeHomeUserUuid = "member-1",
            homeUserTokens = mapOf("owner-1" to "srv-tok", "member-1" to "member-tok"),
            homeSessionLocked = true,
        )
        assertTrue(cfg.hasTrackedHomeUsers)
        assertEquals("", cfg.effectiveTokenForUser(userUuid = null, strict = false))
        assertEquals("", cfg.effectiveTokenForUser(userUuid = null, strict = true))
        assertEquals("", cfg.effectiveTokenForUser(userUuid = "member-1", strict = true))
        assertEquals("", cfg.effectiveTokenForUser(userUuid = "member-1", strict = false))
        assertEquals("", cfg.effectiveTokenForUser(userUuid = "owner-1", strict = true))

        val dir = Files.createTempDirectory("dialbird-d10-outbox-lock").toFile()
        val db = DialbirdDatabase.buildJvmDatabase(File(dir, "test.db"))
        try {
            db.plexOfflineProgressOutboxDao().upsert(
                PlexOfflineProgressOutboxEntity(
                    profileId = "default",
                    plexUserUuid = "member-1",
                    serverMachineId = "srv-1",
                    ratingKey = "101",
                    positionMs = 120_000L,
                    durationMs = 600_000L,
                    markedWatched = false,
                    updatedAtEpochMs = 1_000L,
                ),
            )
            val networkCalls = AtomicInteger(0)
            val flushed = PlexOfflineOutboxSyncer.flushPending(
                db = db,
                plexClient = PlexClient(testHttpClient { req ->
                    networkCalls.incrementAndGet()
                    okResponse(req, """{"MediaContainer":{"size":0}}""", "application/json")
                }),
                config = cfg.copy(serverMachineId = "srv-1", lanBaseUrls = listOf("https://plex.example.com")),
                baseUrl = "https://plex.example.com",
                deviceName = "DialbirdTest",
                nowEpochMs = { 2_000L },
                expectedServerMachineId = "srv-1",
            )
            assertEquals(0, flushed)
            assertEquals(0, networkCalls.get())
            assertEquals(1, db.plexOfflineProgressOutboxDao().getPending().size)
        } finally {
            db.close()
            dir.deleteRecursively()
        }
    }

    @Test
    fun d23DispatcharrUnchangedFingerprintClearsStalePlaylistErrorWithoutUnneededEpgRefresh() = runTest {
        val dir = Files.createTempDirectory("dialbird-d23-dispatcharr").toFile()
        val db = DialbirdDatabase.buildJvmDatabase(File(dir, "test.db"))
        try {
            val baseUrl = "https://dispatcharr.example.com"
            val cfg = DispatcharrConfig(baseUrl = baseUrl)
            val m3uBody = "#EXTM3U\n#EXTINF:-1 tvg-id=\"ch1\" tvg-chno=\"101\",News One\n$baseUrl/proxy/ts/stream/11111111-1111-1111-1111-111111111111\n"
            val fp = DispatcharrIngest.fingerprint(cfg, m3uBody.encodeToByteArray())
            val nowSec = 1_750_000_000L
            val src = PlaylistSourceEntity(
                id = "src-dsp",
                name = "Dispatcharr Main",
                sourceType = SourceType.DISPATCHARR.name,
                classificationMode = ClassificationMode.CURATED_PASSTHROUGH.name,
                enabled = true,
                lastSyncEpochSec = nowSec - 120L,
                lastSyncChannelCount = 1,
                lastSyncEpgCount = 5,
                playlistEtag = fp,
            )
            db.playlistSourceDao().upsert(src)
            db.channelDao().insertBatch(
                listOf(
                    ChannelEntity(
                        channelId = "dsp-ch1",
                        sourceId = src.id,
                        streamRef = "$baseUrl/proxy/ts/stream/11111111-1111-1111-1111-111111111111",
                        tvgId = "ch1",
                        tvgIdLower = "ch1",
                        title = "News One",
                        visibility = "visible",
                    ),
                ),
            )
            val secrets = InMemorySecretStore()
            secrets.setSecrets(src.id, SourceSecrets(dispatcharrUrl = baseUrl))
            val healthStore = GuideHealthStore(storagePath = "/guide_health.json".toPath(), fileSystem = FakeFileSystem())
            healthStore.recordPlaylistSync(src.id, src.name, nowSec - 120L, errorMessage = "")
            healthStore.recordGuideResult(
                sourceId = src.id,
                sourceName = src.name,
                attemptEpochSec = nowSec - 120L,
                succeeded = true,
                epgConfigured = true,
                programsParsedRaw = 5,
                programsUnmatchedChannel = 0,
                programsKept = 5,
                emptyFeedReturned = false,
                errorMessage = "",
            )

            val failM3u = AtomicBoolean(true)
            val epgHits = AtomicInteger(0)
            val repo = SyncRepository(
                db = db,
                secretProvider = secrets,
                httpClient = testHttpClient { req ->
                    when {
                        req.url.encodedPath.endsWith("/output/m3u") -> {
                            if (failM3u.get()) {
                                Response.Builder()
                                    .request(req)
                                    .protocol(Protocol.HTTP_1_1)
                                    .code(502)
                                    .message("Bad Gateway")
                                    .body("upstream error".toResponseBody("text/plain".toMediaType()))
                                    .build()
                            } else {
                                okResponse(req, m3uBody, "audio/x-mpegurl")
                            }
                        }
                        req.url.encodedPath.endsWith("/output/epg") -> {
                            epgHits.incrementAndGet()
                            okResponse(
                                req,
                                "<tv>" + programme("ch1", nowSec, nowSec + 3600L, "Evening News") + "</tv>",
                                "application/xml",
                            )
                        }
                        else -> okResponse(req, """{"version":"0.12.0"}""", "application/json")
                    }
                },
                guideHealthStore = healthStore,
            )

            // 1. Transient M3U check failure records playlist failure and lastSyncError
            val failedCheck = repo.checkDispatcharrSourcesForChanges(isBusy = { false }, nowSec = nowSec)
            assertEquals(1, failedCheck.errors.size)
            assertTrue(db.playlistSourceDao().getById(src.id)!!.lastSyncError.isNotBlank())
            assertTrue(healthStore.snapshot()[src.id]!!.lastPlaylistError.isNotBlank())
            assertEquals("", healthStore.snapshot()[src.id]!!.lastGuideError)

            // 2. Subsequent check succeeds with unchanged M3U fingerprint: clears stale errors WITHOUT triggering EPG_ONLY
            failM3u.set(false)
            val recoveredCheck = repo.checkDispatcharrSourcesForChanges(isBusy = { false }, nowSec = nowSec + 30L)
            assertTrue(recoveredCheck.errors.isEmpty())
            assertTrue(recoveredCheck.refreshedSourceIds.isEmpty())
            assertTrue(recoveredCheck.epgRefreshedSourceIds.isEmpty())
            assertEquals(0, epgHits.get())
            assertEquals("", healthStore.snapshot()[src.id]!!.lastPlaylistError)
            assertEquals("", db.playlistSourceDao().getById(src.id)!!.lastSyncError)

            // 3. When lastGuideError WAS actually non-blank, unchanged M3U fingerprint still triggers EPG_ONLY recovery
            healthStore.recordGuideResult(
                sourceId = src.id,
                sourceName = src.name,
                attemptEpochSec = nowSec + 40L,
                succeeded = false,
                epgConfigured = true,
                programsParsedRaw = 0,
                programsUnmatchedChannel = 0,
                programsKept = 0,
                emptyFeedReturned = false,
                errorMessage = "XMLTV 503",
            )
            db.playlistSourceDao().updateSyncError(src.id, "XMLTV 503")
            val delayed = repo.checkDispatcharrSourcesForChanges(isBusy = { false }, nowSec = nowSec + 60L)
            assertTrue(delayed.epgRefreshedSourceIds.isEmpty())
            assertEquals(0, epgHits.get())
            val guideRecoveryCheck = repo.checkDispatcharrSourcesForChanges(isBusy = { false }, nowSec = nowSec + 1_840L)
            assertEquals(listOf(src.id), guideRecoveryCheck.epgRefreshedSourceIds)
            assertEquals(1, epgHits.get())
            assertEquals("", healthStore.snapshot()[src.id]!!.lastGuideError)
            assertEquals("", db.playlistSourceDao().getById(src.id)!!.lastSyncError)
        } finally {
            db.close()
            dir.deleteRecursively()
        }
    }

    @Test
    fun d32SeedJournalWriteFailureLeavesPendingFlagFalseAndPreservesExistingSecrets() = runTest {
        val dir = Files.createTempDirectory("dialbird-d32-journal-order").toFile()
        val db = DialbirdDatabase.buildJvmDatabase(File(dir, "test.db"))
        try {
            val prefs = InMemoryPreferencesStore()
            val backingSecrets = InMemorySecretStore()
            db.playlistSourceDao().upsert(
                PlaylistSourceEntity(
                    id = "src_xt",
                    name = "Existing XC",
                    sourceType = SourceType.XTREAM.name,
                    classificationMode = ClassificationMode.RAW_PROVIDER_SMART_FILTER.name,
                    enabled = true,
                ),
            )
            backingSecrets.setSecrets(
                "src_xt",
                SourceSecrets(
                    xtreamBaseUrl = "https://existing.example.com",
                    xtreamUsername = "existing-user",
                    xtreamPassword = "existing-password",
                ),
            )
            val seedJson = """
                {
                  "seedId": "seed-journal-test",
                  "replaceExisting": true,
                  "sources": [
                    {
                      "id": "src_xt",
                      "name": "Replacement XC",
                      "sourceType": "XTREAM",
                      "classificationMode": "RAW_PROVIDER_SMART_FILTER",
                      "xtreamBaseUrl": "https://replacement.example.com",
                      "xtreamUsername": "new-user",
                      "xtreamPassword": "new-password"
                    }
                  ]
                }
            """.trimIndent()

            // 1. Initial vault.writeSeedRecovery failure must leave PREF_SEED_RECOVERY_PENDING == false and preserve existing secrets
            val failingVaultStore = object : SourceSecretProvider by backingSecrets, CustomSeedRecoveryStore by backingSecrets {
                override fun writeSeedRecovery(serialized: String?) {
                    throw IllegalStateException("Simulated vault journal write failure")
                }
            }
            assertFailsWith<IllegalStateException> {
                CustomSeedImporter.applyJsonIfNeededSuspend(
                    rawJson = seedJson,
                    prefs = prefs,
                    db = db,
                    secretStore = failingVaultStore,
                )
            }
            assertFalse(prefs.getBoolean(CustomSeedImporter.PREF_SEED_RECOVERY_PENDING, false))
            assertNull(backingSecrets.readSeedRecovery())
            assertEquals("existing-password", backingSecrets.getSecrets("src_xt").xtreamPassword)
            assertNull(prefs.getString(CustomSeedImporter.PREF_SEED_APPLIED_ID, null))

            // 2. If prefs commit fails after journal write, journal is rolled back to null and pending flag stays false
            val failingPrefs = object : PreferencesStore by prefs {
                override fun edit(commit: Boolean, block: PreferencesEditor.() -> Unit): Boolean = false
            }
            assertFailsWith<IllegalStateException> {
                CustomSeedImporter.applyJsonIfNeededSuspend(
                    rawJson = seedJson,
                    prefs = failingPrefs,
                    db = db,
                    secretStore = backingSecrets,
                )
            }
            assertFalse(prefs.getBoolean(CustomSeedImporter.PREF_SEED_RECOVERY_PENDING, false))
            assertNull(backingSecrets.readSeedRecovery())
            assertEquals("existing-password", backingSecrets.getSecrets("src_xt").xtreamPassword)
        } finally {
            db.close()
            dir.deleteRecursively()
        }
    }

    @Test
    fun d20MultiChunkRankedProgramSearchMergesTiersPrioritiesAndHonorsLimit() = runTest {
        val dir = Files.createTempDirectory("dialbird-d20-multichunk").toFile()
        val db = DialbirdDatabase.buildJvmDatabase(File(dir, "test.db"))
        try {
            val now = 1_750_000_000L
            db.playlistSourceDao().upsertAll(
                listOf(
                    PlaylistSourceEntity(
                        id = "src-low",
                        name = "Low Priority",
                        sourceType = SourceType.M3U_PLAYLIST.name,
                        classificationMode = ClassificationMode.CURATED_PASSTHROUGH.name,
                        priority = 30,
                        enabled = true,
                    ),
                    PlaylistSourceEntity(
                        id = "src-high",
                        name = "High Priority",
                        sourceType = SourceType.M3U_PLAYLIST.name,
                        classificationMode = ClassificationMode.CURATED_PASSTHROUGH.name,
                        priority = 5,
                        enabled = true,
                    ),
                ),
            )
            db.extraEpgSourceDao().upsert(
                ExtraEpgSourceEntity(
                    id = "extra-epg",
                    name = "Extra Guide",
                    epgUrl = "",
                    enabled = true,
                ),
            )
            val allTvgs = (0 until 950).map { idx -> "tvg-%04d".format(idx) }
            // Put matching programmes in BOTH chunk 0 (0..899) and chunk 1 (900..949)
            db.epgProgramDao().insertBatch(
                listOf(
                    // Tier 0 (live): chunk 0 priority 30 vs chunk 1 priority 5 vs chunk 1 extra_epg (COALESCE 1000)
                    EpgProgramEntity(
                        sourceId = "src-low",
                        tvgIdLower = "tvg-0010",
                        startEpochSec = now - 600L,
                        endEpochSec = now + 1800L,
                        title = "Championship Live LowPrio",
                    ),
                    EpgProgramEntity(
                        sourceId = "src-high",
                        tvgIdLower = "tvg-0920",
                        startEpochSec = now - 300L,
                        endEpochSec = now + 1800L,
                        title = "Championship Live HighPrio",
                    ),
                    EpgProgramEntity(
                        sourceId = "extra-epg",
                        tvgIdLower = "tvg-0921",
                        startEpochSec = now - 900L,
                        endEpochSec = now + 1800L,
                        title = "Championship Live ExtraEpg",
                    ),
                    // Tier 1 (upcoming, ascending startEpochSec): chunk 1 earlier than chunk 0
                    EpgProgramEntity(
                        sourceId = "src-low",
                        tvgIdLower = "tvg-0020",
                        startEpochSec = now + 3600L,
                        endEpochSec = now + 7200L,
                        title = "Championship Upcoming Later",
                    ),
                    EpgProgramEntity(
                        sourceId = "src-low",
                        tvgIdLower = "tvg-0922",
                        startEpochSec = now + 900L,
                        endEpochSec = now + 4500L,
                        title = "Championship Upcoming Sooner",
                    ),
                    // Tier 2 (past catch-up, descending startEpochSec): chunk 1 more recent than chunk 0
                    EpgProgramEntity(
                        sourceId = "src-high",
                        tvgIdLower = "tvg-0030",
                        startEpochSec = now - 7200L,
                        endEpochSec = now - 3600L,
                        title = "Championship Catchup Older",
                    ),
                    EpgProgramEntity(
                        sourceId = "src-low",
                        tvgIdLower = "tvg-0923",
                        startEpochSec = now - 3600L,
                        endEpochSec = now - 600L,
                        title = "Championship Catchup Newer",
                    ),
                ),
            )

            val expectedAll7 = listOf(
                "Championship Live HighPrio",
                "Championship Live LowPrio",
                "Championship Live ExtraEpg",
                "Championship Upcoming Sooner",
                "Championship Upcoming Later",
                "Championship Catchup Newer",
                "Championship Catchup Older",
            )

            val ftsTop5 = db.epgProgramDao().searchVisibleProgramsRankedFts(
                ftsQuery = "championship",
                tvgIdsLower = allTvgs,
                nowEpochSec = now,
                minEndSec = now - 10_800L,
                limit = 5,
            )
            assertEquals(expectedAll7.take(5), ftsTop5.map { it.title })

            val likeTop5 = db.epgProgramDao().searchVisibleProgramsRankedLike(
                query = "Championship",
                tvgIdsLower = allTvgs,
                nowEpochSec = now,
                minEndSec = now - 10_800L,
                limit = 5,
            )
            assertEquals(expectedAll7.take(5), likeTop5.map { it.title })

            val ftsAll7 = db.epgProgramDao().searchVisibleProgramsRankedFts(
                ftsQuery = "championship",
                tvgIdsLower = allTvgs,
                nowEpochSec = now,
                minEndSec = now - 10_800L,
                limit = 7,
            )
            assertEquals(expectedAll7, ftsAll7.map { it.title })
            assertEquals(
                emptyList(),
                db.epgProgramDao().searchVisibleProgramsRankedLike("Championship", allTvgs, now, now - 10_800L, limit = 0),
            )
        } finally {
            db.close()
            dir.deleteRecursively()
        }
    }

    @Test
    fun d27XtreamEpgFallbackRotatesModularlyPastFailedPrimaryDns() = runTest {
        val dir = Files.createTempDirectory("dialbird-d27-xtream-epg-rot").toFile()
        val db = DialbirdDatabase.buildJvmDatabase(File(dir, "test.db"))
        try {
            val src = PlaylistSourceEntity(
                id = "src-xt-rot",
                name = "Xtream Rotated",
                sourceType = SourceType.XTREAM.name,
                classificationMode = ClassificationMode.CURATED_PASSTHROUGH.name,
                enabled = true,
            )
            db.playlistSourceDao().upsert(src)
            val secrets = InMemorySecretStore()
            secrets.setSecrets(
                src.id,
                SourceSecrets(
                    xtreamBaseUrl = "https://xt0.example.com",
                    xtreamBackupBaseUrl = "https://xt1.example.com",
                    xtreamFallbackBaseUrls = listOf("https://xt2.example.com", "https://xt3.example.com"),
                    xtreamUsername = "demo",
                    xtreamPassword = "pw",
                ),
            )
            val nowSec = Instant.now().epochSecond
            val xmltvAttemptHosts = CopyOnWriteArrayList<String>()
            val repo = SyncRepository(
                db = db,
                secretProvider = secrets,
                httpClient = testHttpClient { req ->
                    val host = req.url.host
                    val path = req.url.encodedPath
                    when {
                        path.endsWith("/player_api.php") -> {
                            if (host == "xt0.example.com") {
                                Response.Builder()
                                    .request(req).protocol(Protocol.HTTP_1_1).code(503).message("Primary Down")
                                    .body("down".toResponseBody("text/plain".toMediaType())).build()
                            } else {
                                val action = req.url.queryParameter("action").orEmpty()
                                val json = when (action) {
                                    "get_live_categories" -> """[{"category_id":"1","category_name":"News"}]"""
                                    "get_live_streams" -> """[{"stream_id":101,"name":"News HD","epg_channel_id":"epg1","category_id":"1"}]"""
                                    else -> """{"user_info":{"auth":1,"status":"Active","max_connections":"2","allowed_output_formats":["ts"]}}"""
                                }
                                okResponse(req, json, "application/json")
                            }
                        }
                        path.endsWith("/xmltv.php") -> {
                            xmltvAttemptHosts.add(host)
                            if (host == "xt2.example.com") {
                                okResponse(
                                    req,
                                    "<tv>" + programme("epg1", nowSec, nowSec + 3600L, "Rotated Mirror Show") + "</tv>",
                                    "application/xml",
                                )
                            } else {
                                Response.Builder()
                                    .request(req).protocol(Protocol.HTTP_1_1).code(502).message("Mirror EPG Down")
                                    .body("epg down".toResponseBody("text/plain".toMediaType())).build()
                            }
                        }
                        else -> okResponse(req, "", "text/plain")
                    }
                },
            )

            val summary = repo.syncAllEnabledSources()
            assertEquals(1, summary.syncedSources)
            // Pass 1 failed on xt0 and succeeded on xt1 (preferredXtreamDnsIndex = 1);
            // Pass 2 XMLTV must try xt1 first, then rotate forward to untried xt2 BEFORE retrying failed xt0!
            assertEquals(listOf("xt1.example.com", "xt2.example.com"), xmltvAttemptHosts.distinct())
            assertFalse("xt0.example.com" in xmltvAttemptHosts)
            val progs = db.epgProgramDao().getProgramsForSourceChannelInWindow(src.id, "epg1", nowSec - 60L, nowSec + 7200L)
            assertEquals(listOf("Rotated Mirror Show"), progs.map { it.title })
        } finally {
            db.close()
            dir.deleteRecursively()
        }
    }
}
