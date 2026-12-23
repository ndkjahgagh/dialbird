package com.dialbird.app

import androidx.room.useReaderConnection
import com.dialbird.app.data.config.ConfigBackupCodec
import com.dialbird.app.data.config.FollowedProgrammeRule
import com.dialbird.app.data.config.InMemoryPreferencesStore
import com.dialbird.app.data.config.InMemorySecretStore
import com.dialbird.app.data.config.ResolvedPlaybackRequest
import com.dialbird.app.data.config.SourceSecrets
import com.dialbird.app.data.config.SpeedTestHistoryEntry
import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.config.SyncedUxSettings
import com.dialbird.app.data.config.TmdbConfig
import com.dialbird.app.data.config.UserSyncBackend
import com.dialbird.app.data.config.UserSyncConfig
import com.dialbird.app.data.config.UserSyncPayload
import com.dialbird.app.data.config.UserSyncRepository
import com.dialbird.app.data.config.UserSyncResult
import com.dialbird.app.data.config.UxPreferencesStore
import com.dialbird.app.data.config.VodWatchlistItem
import com.dialbird.app.data.config.WebDavSyncTransport
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.ClassificationMode
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.EpgProgramEntity
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.db.SourceType
import com.dialbird.app.data.db.VodDownloadDao
import com.dialbird.app.data.db.VodDownloadEntity
import com.dialbird.app.data.db.VodMetadataCacheDao
import com.dialbird.app.data.db.VodMetadataCacheEntity
import com.dialbird.app.data.ingest.DohProvider
import com.dialbird.app.data.ingest.HttpBufferedResponse
import com.dialbird.app.data.ingest.HttpRawResponse
import com.dialbird.app.data.ingest.IptvHttpClient
import com.dialbird.app.data.ingest.M3uMediaCue
import com.dialbird.app.data.ingest.M3uStreamParser
import com.dialbird.app.data.ingest.PublicDohPolicy
import com.dialbird.app.data.ingest.PublicDohResolver
import com.dialbird.app.data.ingest.XmltvStreamParser
import com.dialbird.app.sports.EspnClient
import com.dialbird.app.sports.GameEventItem
import com.dialbird.app.sports.ScoreboardConfig
import com.dialbird.app.vod.IntroDbClient
import com.dialbird.app.vod.IntroDbSegmentType
import com.dialbird.app.vod.VodDownloadManager
import com.dialbird.app.vod.VodKind
import com.dialbird.app.vod.VodMetadataEnricher
import kotlinx.atomicfu.atomic
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import okio.Buffer
import okio.IOException
import okio.Path.Companion.toPath
import okio.fakefilesystem.FakeFileSystem
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

private class TestVodDownloadDao : VodDownloadDao {
    private val rows = MutableStateFlow<Map<String, VodDownloadEntity>>(emptyMap())

    override fun observeForProfile(profileId: String): Flow<List<VodDownloadEntity>> =
        rows.map { it.values.filter { e -> e.profileId == profileId } }

    override fun observeAll(): Flow<List<VodDownloadEntity>> = rows.map { it.values.toList() }

    override suspend fun getForProfile(profileId: String): List<VodDownloadEntity> =
        rows.value.values.filter { it.profileId == profileId }

    override suspend fun getAll(): List<VodDownloadEntity> = rows.value.values.toList()

    override suspend fun getById(downloadId: String): VodDownloadEntity? = rows.value[downloadId]

    override suspend fun findByItem(itemKind: String, itemId: String, profileId: String): VodDownloadEntity? =
        rows.value.values.firstOrNull { it.profileId == profileId && it.itemKind == itemKind && it.itemId == itemId }

    override suspend fun findDownloadIdIgnoringCase(downloadId: String): VodDownloadEntity? =
        getAll().firstOrNull { it.downloadId.equals(downloadId, ignoreCase = true) }

    override suspend fun findAllByItem(itemKind: String, itemId: String, profileId: String): List<VodDownloadEntity> =
        rows.value.values.filter { it.profileId == profileId && it.itemKind == itemKind && it.itemId == itemId }

    override suspend fun upsert(entity: VodDownloadEntity) {
        rows.value = rows.value + (entity.downloadId to entity)
    }

    override suspend fun updateProgress(
        downloadId: String,
        bytesDownloaded: Long,
        totalBytes: Long,
        status: String,
        errorDetail: String,
        updatedAtEpochMs: Long,
    ) {
        val cur = rows.value[downloadId] ?: return
        rows.value = rows.value + (
            downloadId to cur.copy(
                bytesDownloaded = bytesDownloaded,
                totalBytes = totalBytes,
                status = status,
                errorDetail = errorDetail,
                updatedAtEpochMs = updatedAtEpochMs,
            )
            )
    }

    override suspend fun deleteById(downloadId: String) {
        rows.value = rows.value - downloadId
    }

    override suspend fun deleteForProfile(profileId: String) {
        rows.value = rows.value.filterValues { it.profileId != profileId }
    }
}

private class TestVodMetadataCacheDao : VodMetadataCacheDao {
    private val map = LinkedHashMap<String, VodMetadataCacheEntity>()

    override suspend fun getByKey(cacheKey: String): VodMetadataCacheEntity? = map[cacheKey]

    override suspend fun upsert(entity: VodMetadataCacheEntity) {
        map[entity.cacheKey] = entity
    }

    override suspend fun pruneOlderThan(cutoffSec: Long) {
        map.entries.removeAll { it.value.fetchedAtEpochSec < cutoffSec }
    }

    override suspend fun deleteAll() {
        map.clear()
    }
}

class Wave7ACoreDataUxAndPvrTest {

    companion object {
        private val LEGACY_JSON = Json { ignoreUnknownKeys = true }
    }

    @AfterTest
    fun cleanup() {
        StreamUrlResolver.resetConfiguredSecretsForTest()
        StreamUrlResolver.clearProgrammeCatchupIds()
        IptvHttpClient.configureDoh(false, DohProvider.CLOUDFLARE.id)
    }

    @Test
    fun streamUrlResolverKodiCatchupPlaceholdersUnitsCustomFormatsAndCorrections() {
        StreamUrlResolver.clearProgrammeCatchupIds()
        val source = PlaylistSourceEntity(
            id = "src-kodi",
            name = "Kodi PVR",
            sourceType = SourceType.M3U_PLAYLIST.name,
            classificationMode = ClassificationMode.CURATED_PASSTHROUGH.name,
            serverTimezone = "UTC",
        )
        val secrets = SourceSecrets(playlistUrl = "https://archive.example.com/list.m3u")
        val channel = ChannelEntity(
            channelId = "ch-kodi-1",
            sourceId = source.id,
            streamRef = "https://archive.example.com/live/ch1.m3u8",
            title = "Channel One",
            hasCatchup = true,
            catchupType = "default",
            catchupDays = 7,
            catchupSource = "https://archive.example.com/replay/{catchup-id}/start={utc:YmdHM}&s2=\${start:Ymd-H-M}&end=\${end:Y-m-dTH:M:S}&now=\${now}&lutc={lutc}&ts=\${timestamp}&off={offset:60}&dur={duration:60}.m3u8",
        )
        // 2026-12-05T00:00:00Z = 1796428800, 2026-12-05T01:30:00Z = 1796434200 (90 min = 5400s)
        val startSec = 1_796_428_800L
        val endSec = 1_796_434_200L
        val nowSec = startSec + 7200L // 120 minutes after start

        val program = EpgProgramEntity(
            sourceId = source.id,
            tvgIdLower = "ch1.us",
            startEpochSec = startSec,
            endEpochSec = endSec,
            title = "Late Show",
        )
        StreamUrlResolver.registerProgrammeCatchupId(source.id, "ch1.us", startSec, "cid-98765")
        try {
            // Apply per-channel catchup-correction = +1 hour (+60 min)
            StreamUrlResolver.registerChannelTimeOffsets(
                channelId = channel.channelId,
                tvgShiftMinutes = 120,
                catchupCorrectionMinutes = StreamUrlResolver.parseCatchupCorrectionMinutes("1"),
            )
            assertEquals(120, StreamUrlResolver.getChannelTvgShiftMinutes(channel.channelId))
            assertEquals(60, StreamUrlResolver.getChannelCatchupCorrectionMinutes(channel.channelId))
            assertEquals(-90, StreamUrlResolver.parseTvgShiftMinutes("-1.5"))
            assertEquals(90, StreamUrlResolver.parseTvgShiftMinutes("+01:30"))

            val req = StreamUrlResolver.resolveCatchupPlayback(
                channel = channel,
                program = program,
                source = source,
                secrets = secrets,
                nowEpochSec = nowSec,
            )
            assertNotNull(req)
            // With +1h catchup-correction (negated per M63 to -60m): start becomes 2026-12-04T23:00Z, end becomes 2026-12-05T00:30Z -> 90m duration, 180m offset, ${timestamp} -> nowSec (M62)
            assertEquals(
                "https://archive.example.com/replay/cid-98765/start=202612042300&s2=20261204-23-00&end=2026-12-05T00:30:00&now=$nowSec&lutc=$nowSec&ts=$nowSec&off=180&dur=90.m3u8",
                req.url,
            )
        } finally {
            StreamUrlResolver.registerChannelTimeOffsets(channel.channelId, 0, 0)
            StreamUrlResolver.clearProgrammeCatchupIds()
        }
    }

    @Test
    fun m3uStreamParserParsesKodiTagsSemicolonGroupsPipeCookiesAndMultilingualCues() {
        val m3u = """
            #EXTM3U x-tvg-url="https://epg.example.com/guide.xml" tvg-shift="2"
            #EXTINF:-1 tvg-id="sports.es" group-title="Sports;HD;60fps" catchup="default" catchup-days="5" catchup-correction="-0.5" cookies="cf=1",Deportes Live
            https://cdn.example.com/live/sports.m3u8|User-Agent=VLC/3.0&Referer=https://ref.example.com/?a=1&b=2&Cookie=session=abc123
            #EXTINF:-1 tvg-id="news.fr" group-title="Actualités",France Info En Direct
            https://cdn.example.com/live/franceinfo.m3u8
            #EXTINF:3600 group-title="Películas 4K",Cine Español (2024)
            https://cdn.example.com/movies/cine.mp4
            #EXTINF:1800 group-title="مسلسلات عربية",مسلسل رائع الموسم 2 الحلقة 5
            https://cdn.example.com/series/show_ep5.mkv
            #EXTINF:1800 group-title="电视剧",星际迷航 第1季 第3集
            https://cdn.example.com/series/trek_ep3.mp4
        """.trimIndent()

        val ctx = StreamUrlResolver.buildRedactionContext("src-m3u", SourceSecrets())
        val parsed = M3uStreamParser.parse(m3u, ctx)

        assertEquals(120, parsed.playlistTvgShiftMinutes)
        assertEquals(2, parsed.candidates.size)

        val sports = parsed.candidates[0]
        assertEquals("Sports", sports.rawGroup)
        assertEquals("VLC/3.0", sports.streamUserAgent)
        assertEquals("https://ref.example.com/?a=1&b=2", sports.streamReferer)

        val ext = parsed.entryExtensionsByStreamRef[sports.streamRef]
        assertNotNull(ext)
        assertEquals(120, ext.tvgShiftMinutes)
        assertEquals(-30, ext.catchupCorrectionMinutes)
        assertEquals("Sports", ext.groupPrimary)
        assertEquals(listOf("Sports", "HD", "60fps"), ext.groupTags)
        assertEquals("session=abc123", ext.streamCookie)

        // Multilingual classification checks
        assertEquals(M3uMediaCue.SPORTS, M3uStreamParser.classifyMultilingualMediaCue("Deportes;HD", "Fútbol en Vivo"))
        assertEquals(M3uMediaCue.VOD, M3uStreamParser.classifyMultilingualMediaCue("Películas 4K", "Estreno"))
        assertEquals(M3uMediaCue.VOD, M3uStreamParser.classifyMultilingualMediaCue("Cinéma", "Le Film"))
        assertEquals(M3uMediaCue.VOD, M3uStreamParser.classifyMultilingualMediaCue("Filmes", "Ação"))
        assertEquals(M3uMediaCue.VOD, M3uStreamParser.classifyMultilingualMediaCue("Filme & Kino", "Tatort"))
        assertEquals(M3uMediaCue.VOD, M3uStreamParser.classifyMultilingualMediaCue("أفلام عربية", "فيلم جديد"))
        assertEquals(M3uMediaCue.VOD, M3uStreamParser.classifyMultilingualMediaCue("电影", "流浪地球"))
        assertEquals(M3uMediaCue.SERIES, M3uStreamParser.classifyMultilingualMediaCue("مسلسلات", "الموسم 1 الحلقة 2"))
        assertEquals(M3uMediaCue.SERIES, M3uStreamParser.classifyMultilingualMediaCue("电视剧", "第1季 第2集"))
        assertEquals(M3uMediaCue.LIVE, M3uStreamParser.classifyMultilingualMediaCue("Bandeiras Ao Vivo", "Canal 1"))

        assertEquals(1 to 2, M3uStreamParser.parseSeriesEpisodeHint("Mi Serie Temporada 1 Capitulo 2"))
        assertEquals(2 to 4, M3uStreamParser.parseSeriesEpisodeHint("Ma Série Saison 2 Épisode 4"))
        assertEquals(3 to 5, M3uStreamParser.parseSeriesEpisodeHint("Meine Serie Staffel 3 Folge 5"))
        assertEquals(1 to 2, M3uStreamParser.parseSeriesEpisodeHint("الموسم 1 الحلقة 2"))
        assertEquals(1 to 3, M3uStreamParser.parseSeriesEpisodeHint("星际迷航 第1季 第3集"))

        // On-demand VOD parser groups multilingual series
        val vodCatalog = M3uStreamParser.parseVodOnDemand(m3u, ctx)
        assertEquals(3, vodCatalog.totalItemCount)
        assertTrue(vodCatalog.moviesByCategory.containsKey("Películas 4K"))
        assertTrue(vodCatalog.seriesByCategory.containsKey("مسلسلات عربية"))
        assertTrue(vodCatalog.seriesByCategory.containsKey("电视剧"))
        val arSeries = vodCatalog.seriesByCategory["مسلسلات عربية"]!!.first()
        val arEps = vodCatalog.seriesEpisodesById[arSeries.id]!![2]!!
        assertEquals(5, arEps.first().episodeNumber)
    }

    @Test
    fun xmltvParserExtractsCatchupIdAndEpisodeNumbersWithoutSchemaBump() {
        StreamUrlResolver.clearProgrammeCatchupIds()
        val xmltv = """
            <?xml version="1.0" encoding="UTF-8"?>
            <tv>
              <channel id="ch1.us"><display-name>Channel 1</display-name></channel>
              <programme start="20261205000000 +0000" stop="20261205010000 +0000" channel="ch1.us" catchup-id="arch-42">
                <title>Mystery Show</title>
                <sub-title>Pilot</sub-title>
                <episode-num system="xmltv_ns">0.1.0/2</episode-num>
              </programme>
              <programme start="20261205010000 +0000" stop="20261205020000 +0000" channel="ch1.us" catchup-id="arch-43">
                <title>Another Show</title>
                <episode-num system="onscreen">S3E7</episode-num>
              </programme>
            </tv>
        """.trimIndent()

        val programs = ArrayList<EpgProgramEntity>()
        val stats = XmltvStreamParser.parseAndStreamBatches(
            source = Buffer().writeUtf8(xmltv),
            sourceId = "src-xml",
            activeTvgIdsLower = setOf("ch1.us"),
            windowStartEpochSec = 1_796_400_000L,
            windowEndEpochSec = 1_796_500_000L,
        ) { batch ->
            programs.addAll(batch)
        }

        assertEquals(2, stats.programsKept)
        assertEquals("S01E02 · Pilot", programs[0].subtitle)
        assertEquals("S03E07", programs[1].subtitle)

        val key0 = XmltvStreamParser.programCatchupKey("src-xml", "ch1.us", programs[0].startEpochSec)
        val key1 = XmltvStreamParser.programCatchupKey("src-xml", "ch1.us", programs[1].startEpochSec)
        assertEquals("arch-42", stats.catchupIdsByProgramKey[key0])
        assertEquals("arch-43", stats.catchupIdsByProgramKey[key1])
        assertEquals("arch-42", StreamUrlResolver.resolveProgrammeCatchupId(programs[0]))
        assertEquals("arch-43", StreamUrlResolver.resolveProgrammeCatchupId(programs[1]))
        assertEquals("S02E11", XmltvStreamParser.parseEpisodeNum("onscreen", "2x11"))
        StreamUrlResolver.clearProgrammeCatchupIds()
    }

    @Test
    fun vodMetadataEnricherStripsReleaseTagsHandlesMultiYearAndIntroDbIsOptIn() = runTest {
        assertEquals(
            "Dune: Part Two" to "2024",
            VodMetadataEnricher.extractTitleAndYear("Dune: Part Two (2024) [4K UHD IMAX REMUX DV Atmos]"),
        )
        assertEquals(
            "Blade Runner 2049" to "2017",
            VodMetadataEnricher.extractTitleAndYear("Blade Runner 2049 (2017) 4K HDR10+"),
        )
        assertEquals(
            "2001: A Space Odyssey" to "1968",
            VodMetadataEnricher.extractTitleAndYear("2001: A Space Odyssey (1968) [Remastered]"),
        )
        assertEquals(
            "The Matrix" to "1999",
            VodMetadataEnricher.extractTitleAndYear("The.Matrix.1999.2160p.UHD.BluRay.REMUX.HEVC.Atmos"),
        )
        assertEquals("1917", VodMetadataEnricher.cleanSearchTitle("1917"))

        // Enricher year-fallback + localization test
        val cacheDao = TestVodMetadataCacheDao()
        val secretStore = InMemorySecretStore()
        secretStore.setTmdbConfig(TmdbConfig(enabled = true, apiReadAccessToken = "token-123"))
        val requestedUrls = ArrayList<String>()
        val enricher = VodMetadataEnricher(
            cacheDao = cacheDao,
            secretProvider = secretStore,
            rawExecutor = { spec ->
                requestedUrls.add(spec.url)
                if ("/search/movie" in spec.url && "&year=" in spec.url) {
                    HttpRawResponse(200, spec.url, ByteArray(0), """{"results":[]}""")
                } else if ("/search/movie" in spec.url) {
                    HttpRawResponse(
                        200,
                        spec.url,
                        ByteArray(0),
                        """{"results":[{"id":77,"title":"Blade Runner 2049","release_date":"2017-10-06","overview":"Sci-fi","vote_average":8.0,"genre_ids":[878]}]}""",
                    )
                } else {
                    HttpRawResponse(200, spec.url, ByteArray(0), """{"cast":[],"crew":[]}""")
                }
            },
        )
        val enriched = enricher.enrichOrGetCached(
            kind = VodKind.MOVIE,
            title = "Blade Runner 2049 (2016) [4K UHD Atmos]",
            language = "en-US",
        )
        assertNotNull(enriched)
        assertEquals(77, enriched.tmdbId)
        assertTrue(requestedUrls.any { "language=en-US" in it })

        // IntroDbClient: zero calls when disabled or offline
        val introCalls = atomic(0)
        var enabled = false
        var online = true
        var returnBad = false
        val introClient = IntroDbClient(
            enabledProvider = { enabled },
            isOnlineProvider = { online },
            rawExecutor = { spec ->
                introCalls.incrementAndGet()
                if (returnBad) {
                    HttpRawResponse(500, spec.url, ByteArray(0), "Server error")
                } else {
                    HttpRawResponse(
                        200,
                        spec.url,
                        ByteArray(0),
                        """
                            {
                              "outro": {"start_sec": 1320.5, "end_sec": 1380.0},
                              "intro": {"start_sec": 12.0, "end_sec": 58.5},
                              "recap": {"start_ms": 0, "end_ms": 10000}
                            }
                        """.trimIndent(),
                    )
                }
            },
        )
        assertTrue(introClient.fetchSegments(imdbId = "tt0944947", season = 1, episode = 1).isEmpty())
        assertEquals(0, introCalls.value)

        enabled = true
        online = false
        assertTrue(introClient.fetchSegments(imdbId = "tt0944947", season = 1, episode = 1).isEmpty())
        assertEquals(0, introCalls.value)

        online = true
        val segs = introClient.fetchSegments(imdbId = "tt0944947", season = 1, episode = 1)
        assertEquals(3, segs.size)
        assertEquals(IntroDbSegmentType.RECAP, segs[0].type)
        assertEquals(IntroDbSegmentType.INTRO, segs[1].type)
        assertEquals(12_000L, segs[1].startMs)
        assertEquals(58_500L, segs[1].endMs)
        assertEquals(IntroDbSegmentType.OUTRO, segs[2].type)
        assertEquals(1, introCalls.value)

        // Cached on repeat lookup
        assertEquals(3, introClient.fetchSegments(imdbId = "tt0944947", season = 1, episode = 1).size)
        assertEquals(1, introCalls.value)

        // Fail-open on 500
        returnBad = true
        assertTrue(introClient.fetchSegments(tmdbId = 1399, season = 1, episode = 2).isEmpty())
    }

    @Test
    fun publicDohPolicyBypassesPrivateLanAndSupportsProvidersAndPoliteVodDownloads() = runTest {
        // Default disabled
        IptvHttpClient.configureDoh(enabled = false, providerId = "cloudflare")
        assertFalse(IptvHttpClient.isDohEnabled())
        assertEquals(DohProvider.CLOUDFLARE, IptvHttpClient.currentDohProvider())

        // Bypass checks for RFC1918, link-local, ULA, loopback, .local, numeric IPs, DoH hosts
        for (bypassHost in listOf(
            "192.168.1.50",
            "10.0.0.1",
            "172.16.5.4",
            "100.64.0.10",
            "169.254.169.254",
            "127.0.0.1",
            "::1",
            "[fe80::1]",
            "[fd00::1]",
            "localhost",
            "nas.local",
            "router.lan",
            "plexserver",
            "1.1.1.1",
            "cloudflare-dns.com",
            "dns.quad9.net",
            "dns.google",
        )) {
            assertTrue(PublicDohPolicy.shouldBypassDoh(bypassHost), "Expected DoH bypass for $bypassHost")
        }
        assertFalse(PublicDohPolicy.shouldBypassDoh("api.example.com"))

        // Provider endpoints
        assertEquals("https://cloudflare-dns.com/dns-query?name=api.example.com&type=A", PublicDohPolicy.buildDohQueryUrl(DohProvider.CLOUDFLARE, "api.example.com", "A"))
        assertEquals("https://dns.google/resolve?name=api.example.com&type=AAAA", PublicDohPolicy.buildDohQueryUrl(DohProvider.GOOGLE, "api.example.com", "AAAA"))
        assertTrue(PublicDohPolicy.buildDohQueryUrl(DohProvider.QUAD9, "api.example.com", "A").startsWith("https://dns.quad9.net/dns-query?dns="))

        // DNS-JSON parsing rejects private/loopback poisoned answers while keeping public IP
        val jsonResp = """
            {"Status":0,"Answer":[{"type":1,"data":"192.168.1.1"},{"type":1,"data":"127.0.0.1"},{"type":1,"data":"93.184.216.34"}]}
        """.trimIndent()
        val parsedJsonIps = PublicDohPolicy.parseDohJsonAddresses(jsonResp)
        assertEquals(1, parsedJsonIps.size)
        assertEquals(listOf(93, 184, 216, 34), parsedJsonIps.first().map { it.toInt() and 0xFF })

        // RFC 8484 wireformat query & response parsing
        val wireQuery = PublicDohPolicy.encodeDnsWireQuery("api.example.com", 1)
        assertTrue(wireQuery.size > 12)
        // Construct minimal DNS wire response with 1 A record = 93.184.216.34
        val wireResp = byteArrayOf(
            0x00, 0x00, // ID
            0x81.toByte(), 0x80.toByte(), // Response, NOERROR
            0x00, 0x01, // QDCOUNT=1
            0x00, 0x01, // ANCOUNT=1
            0x00, 0x00, 0x00, 0x00,
        ) + wireQuery.copyOfRange(12, wireQuery.size) + byteArrayOf(
            0xC0.toByte(), 0x0C, // Pointer to QNAME
            0x00, 0x01, // Type A
            0x00, 0x01, // Class IN
            0x00, 0x00, 0x00, 0x3C, // TTL 60
            0x00, 0x04, // RDLENGTH 4
            93, 184.toByte(), 216.toByte(), 34,
        )
        val wireIps = PublicDohPolicy.parseDnsWireAddresses(wireResp)
        assertEquals(1, wireIps.size)
        assertEquals(listOf(93, 184, 216, 34), wireIps.first().map { it.toInt() and 0xFF })

        try {
            IptvHttpClient.configureDoh(enabled = true, providerId = "quad9")
            assertTrue(IptvHttpClient.isDohEnabled())
            assertEquals(DohProvider.QUAD9, IptvHttpClient.currentDohProvider())
            assertTrue(
                PublicDohResolver.resolveHostSuspend("192.168.1.50") { _, _ ->
                    error("Must not hit DoH for RFC1918")
                }.isEmpty(),
            )
        } finally {
            IptvHttpClient.configureDoh(enabled = false, providerId = "cloudflare")
        }

        // Polite IPTV VodDownloadManager: per-host concurrency=1 & 429/503 exponential backoff
        val fs = FakeFileSystem()
        val dir = "/vod_dl".toPath()
        fs.createDirectories(dir)
        val dao = TestVodDownloadDao()
        val activeCount = atomic(0)
        val peakActive = atomic(0)
        val attemptCounts = HashMap<String, Int>()
        val backoffDelays = ArrayList<Long>()
        val mgr = VodDownloadManager(
            dao = dao,
            downloadsDir = dir,
            fileSystem = fs,
            maxConcurrentPerIptvHost = 1,
            minHostRequestIntervalMs = 0L,
            baseRateLimitBackoffMs = 100L,
            maxRateLimitRetries = 3,
            delayFn = { ms -> backoffDelays.add(ms) },
            streamOpener = { url, _, _, _ ->
                val cur = activeCount.incrementAndGet()
                while (true) {
                    val prev = peakActive.value
                    if (cur <= prev || peakActive.compareAndSet(prev, cur)) break
                }
                try {
                    delay(20)
                    val n = (attemptCounts[url] ?: 0) + 1
                    attemptCounts[url] = n
                    if ("m1.mp4" in url && n == 1) {
                        throw IOException("HTTP 429")
                    }
                    if ("m1.mp4" in url && n == 2) {
                        throw IOException("HTTP 503")
                    }
                    val payload = "movie-bytes-$url".encodeToByteArray()
                    HttpBufferedResponse(
                        source = Buffer().write(payload),
                        code = 200,
                        finalUrl = url,
                        contentLength = payload.size.toLong(),
                    )
                } finally {
                    activeCount.decrementAndGet()
                }
            },
        )
        mgr.enqueue("dl-1", sourceId = "src-iptv", itemKind = "movie", itemId = "1", title = "M1", streamRef = "https://xt.example.com/m1.mp4")
        mgr.enqueue("dl-2", sourceId = "src-iptv", itemKind = "movie", itemId = "2", title = "M2", streamRef = "https://xt.example.com/m2.mp4")
        val jobs = listOf(
            async { mgr.download("dl-1", ResolvedPlaybackRequest("https://xt.example.com/m1.mp4", "UA")) },
            async { mgr.download("dl-2", ResolvedPlaybackRequest("https://xt.example.com/m2.mp4", "UA")) },
        )
        val results = jobs.awaitAll()
        assertTrue(results.all { it.status == VodDownloadEntity.STATUS_COMPLETED })
        assertEquals(1, peakActive.value)
        assertEquals(2, backoffDelays.size)
        assertTrue(backoffDelays[1] > backoffDelays[0], "Backoff should increase exponentially: $backoffDelays")
    }

    @Test
    fun syncedUxPreferencesWatchlistFollowRulesAndE2eSyncRoundtrip() = runTest {
        val prefsA = InMemoryPreferencesStore()
        val prefsB = InMemoryPreferencesStore()

        // Test clamping & persistence in UxPreferencesStore
        val savedUx = UxPreferencesStore.writeUxSettings(
            prefsA,
            SyncedUxSettings(
                showFormatBadges = false,
                subUseMargins = true,
                simpleTvMode = true,
                rewindOnResumeSec = 99,
                watchedThresholdPercent = 50,
                dohEnabled = true,
                dohProvider = "quad9",
            ),
            updatedAtMs = 1_700_000_010_000L,
        )
        assertEquals(30, savedUx.rewindOnResumeSec)
        assertEquals(75, savedUx.watchedThresholdPercent)
        assertEquals("quad9", savedUx.dohProvider)

        UxPreferencesStore.upsertVodWatchlistItem(
            prefsA,
            VodWatchlistItem(
                profileId = "default",
                itemKey = "movie:550",
                itemKind = "MOVIE",
                itemId = "550",
                title = "Fight Club",
                year = "1999",
            ),
            nowMs = 1_700_000_011_000L,
        )
        assertTrue(UxPreferencesStore.isInVodWatchlist(prefsA, "default", "movie:550"))
        assertFalse(UxPreferencesStore.isInVodWatchlist(prefsA, "kids", "movie:550"))

        val followRule = FollowedProgrammeRule(
            id = "rule-1",
            profileId = "default",
            titleQuery = "Monday Night Football",
            channelId = "ch-espn",
            notifyBeforeMinutes = 15,
            notifyEnabled = true,
            autoRecord = true,
        )
        UxPreferencesStore.upsertFollowedProgramme(prefsA, followRule, nowMs = 1_700_000_012_000L)
        assertTrue(UxPreferencesStore.matchesFollowedProgramme(followRule, "Monday Night Football: Cowboys vs Eagles", "ch-espn"))
        assertFalse(UxPreferencesStore.matchesFollowedProgramme(followRule, "Monday Night Football", "ch-other"))

        UxPreferencesStore.appendSpeedTestHistory(
            prefsA,
            SpeedTestHistoryEntry(
                id = "spd-1",
                testedAtEpochMs = 1_700_000_013_000L,
                targetLabel = "Primary CDN",
                downloadMbps = 245.6,
                latencyMs = 18L,
            ),
        )

        // Backward compatibility with v3.3 payload JSON (schemaVersion = 1 without new keys)
        val legacyJson = """{"app":"Dialbird","schemaVersion":1,"exportedAtEpochMs":1000,"deviceId":"old"}"""
        val decodedLegacy = LEGACY_JSON.decodeFromString<UserSyncPayload>(legacyJson)
        assertEquals(1, decodedLegacy.schemaVersion)
        assertNull(decodedLegacy.uxSettings)
        assertTrue(decodedLegacy.vodWatchlist.isEmpty())

        // Full E2E encrypted WebDAV sync from Device A -> Device B
        val tempDir = Files.createTempDirectory("dialbird-wave7a-sync-").toFile()
        val dbA = DialbirdDatabase.buildJvmDatabase(File(tempDir, "a.db"))
        val dbB = DialbirdDatabase.buildJvmDatabase(File(tempDir, "b.db"))
        try {
            val dbVersion = dbA.useReaderConnection { conn ->
                conn.usePrepared("PRAGMA user_version") { stmt ->
                    if (stmt.step()) stmt.getInt(0) else 0
                }
            }
            assertEquals(17, dbVersion) // Room v17 adds the recording guide rating; v16 adds XMLTV rating/rerun/premiere/date, multi-slot backups, artwork paths, auto-DVR fields, drops redundant sourceId index.
            val storage = LinkedHashMap<String, String>()
            val transport = WebDavSyncTransport(
                rawExecutor = { spec ->
                    when (spec.method) {
                        "GET" -> {
                            val txt = storage[spec.url]
                            if (txt == null) HttpRawResponse(404, spec.url, ByteArray(0), "")
                            else HttpRawResponse(200, spec.url, txt.encodeToByteArray(), txt)
                        }
                        "PUT" -> {
                            storage[spec.url] = spec.rawBody!!.decodeToString()
                            HttpRawResponse(201, spec.url, ByteArray(0), "")
                        }
                        else -> HttpRawResponse(405, spec.url, ByteArray(0), "")
                    }
                },
            )
            val syncCfg = UserSyncConfig(
                enabled = true,
                backend = UserSyncBackend.WEBDAV,
                webDavBaseUrl = "https://dav.example.com/dialbird",
                webDavUsername = "u",
                webDavPassword = "p",
                syncPassphrase = "strong-passphrase-wave7a",
            )
            val secrets = InMemorySecretStore().apply { setUserSyncConfig(syncCfg) }

            val repoA = UserSyncRepository(dbA, prefsA, secrets, webDavTransport = transport, nowMs = { 1_700_000_020_000L })
            val resA = repoA.syncNow(deviceId = "dev-a")
            assertTrue(resA is UserSyncResult.Success)
            assertEquals(1, storage.size)
            val decrypted = ConfigBackupCodec.decryptBackupJson(storage.values.first(), syncCfg.syncPassphrase)
            assertTrue("Fight Club" in decrypted)

            val repoB = UserSyncRepository(dbB, prefsB, secrets, webDavTransport = transport, nowMs = { 1_700_000_030_000L })
            val resB = repoB.syncNow(deviceId = "dev-b")
            assertTrue(resB is UserSyncResult.Success)

            val uxB = UxPreferencesStore.readUxSettings(prefsB)
            assertFalse(uxB.showFormatBadges)
            assertTrue(uxB.subUseMargins)
            assertTrue(uxB.simpleTvMode)
            assertEquals(30, uxB.rewindOnResumeSec)
            assertEquals(75, uxB.watchedThresholdPercent)
            assertTrue(uxB.dohEnabled)
            assertEquals("quad9", uxB.dohProvider)
            assertTrue(UxPreferencesStore.isInVodWatchlist(prefsB, "default", "movie:550"))
            assertEquals(1, UxPreferencesStore.readFollowedProgrammes(prefsB, "default").size)
            assertEquals(1, UxPreferencesStore.readSpeedTestHistory(prefsB).size)

            // Test watchlist tombstone propagation
            UxPreferencesStore.removeVodWatchlistItem(prefsA, "default", "movie:550", nowMs = 1_700_000_040_000L)
            assertTrue(repoA.syncNow(deviceId = "dev-a") is UserSyncResult.Success)
            assertTrue(repoB.syncNow(deviceId = "dev-b") is UserSyncResult.Success)
            assertFalse(UxPreferencesStore.isInVodWatchlist(prefsB, "default", "movie:550"))
        } finally {
            IptvHttpClient.configureDoh(false, "cloudflare")
            dbA.close()
            dbB.close()
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun espnStandingsBoxScoreParsingAnd403ExponentialBackoff() = runTest {
        var nowMs = 1_700_000_000_000L
        val calls = ArrayList<String>()
        var failCode: Int? = null
        val standingsJson = """
            {
              "season": {"displayName": "2026-27"},
              "children": [
                {
                  "name": "Eastern Conference",
                  "standings": {
                    "entries": [
                      {
                        "team": {"id": "2", "displayName": "Boston Celtics", "abbreviation": "BOS"},
                        "stats": [
                          {"name": "wins", "abbreviation": "W", "displayValue": "20"},
                          {"name": "losses", "abbreviation": "L", "displayValue": "5"},
                          {"name": "winPercent", "abbreviation": "PCT", "displayValue": ".800"},
                          {"name": "gamesBehind", "abbreviation": "GB", "displayValue": "-"},
                          {"name": "streak", "abbreviation": "STRK", "displayValue": "W4"},
                          {"name": "playoffSeed", "abbreviation": "SEED", "displayValue": "1"}
                        ]
                      }
                    ]
                  }
                }
              ]
            }
        """.trimIndent()
        val summaryJson = """
            {
              "header": {
                "competitions": [{
                  "status": {"type": {"shortDetail": "Q4 2:15"}},
                  "competitors": [
                    {"homeAway": "home", "score": "108", "linescores": [{"displayValue": "28"}, {"displayValue": "26"}], "team": {"id": "2", "displayName": "Boston Celtics", "abbreviation": "BOS"}},
                    {"homeAway": "away", "score": "102", "linescores": [{"displayValue": "24"}, {"displayValue": "25"}], "team": {"id": "13", "displayName": "Los Angeles Lakers", "abbreviation": "LAL"}}
                  ]
                }]
              },
              "boxscore": {
                "teams": [
                  {"homeAway": "away", "team": {"id": "13", "displayName": "Los Angeles Lakers", "abbreviation": "LAL"}, "statistics": [{"name": "fieldGoalPct", "label": "FG%", "displayValue": "46.2%"}]},
                  {"homeAway": "home", "team": {"id": "2", "displayName": "Boston Celtics", "abbreviation": "BOS"}, "statistics": [{"name": "fieldGoalPct", "label": "FG%", "displayValue": "51.0%"}]}
                ],
                "players": [
                  {
                    "team": {"id": "2"},
                    "statistics": [{
                      "name": "starters",
                      "labels": ["PTS", "REB", "AST"],
                      "athletes": [
                        {"athlete": {"id": "4065648", "displayName": "Jayson Tatum", "jersey": "0", "position": {"abbreviation": "SF"}}, "stats": ["32", "8", "5"]}
                      ]
                    }]
                  }
                ]
              },
              "leaders": [
                {"team": {"abbreviation": "BOS"}, "leaders": [{"shortDisplayName": "PTS", "leaders": [{"displayValue": "32", "athlete": {"shortName": "J. Tatum"}}]}]}
              ]
            }
        """.trimIndent()

        val client = EspnClient(
            nowMillis = { nowMs },
            baseRateLimitBackoffMs = 30_000L,
            maxRateLimitBackoffMs = 300_000L,
            jitterMsProvider = { max -> max.coerceAtMost(500L) },
            textFetcher = { url ->
                calls.add(url)
                failCode?.let { throw IOException("HTTP $it") }
                when {
                    "/standings" in url -> standingsJson
                    "/summary" in url -> summaryJson
                    else -> """{"events":[]}"""
                }
            },
        )

        val standings = client.fetchLeagueStandings("nba", "NBA", "basketball/nba")
        assertNotNull(standings)
        assertEquals("2026-27", standings.seasonLabel)
        assertEquals(1, standings.groups.size)
        assertEquals("Eastern Conference", standings.groups[0].name)
        val row = standings.groups[0].entries[0]
        assertEquals("Boston Celtics", row.teamName)
        assertEquals("20", row.wins)
        assertEquals("5", row.losses)
        assertEquals(1, row.seed)

        val box = client.fetchGameBoxScore(
            GameEventItem(gameId = "nba_401", espnEventId = "401", league = "nba", isLive = true),
            sportPath = "basketball/nba",
        )
        assertNotNull(box)
        assertEquals("Q4 2:15", box.statusDetail)
        assertEquals("108", box.homeTeam?.score)
        assertEquals("51.0%", box.homeTeam?.teamStats?.firstOrNull()?.displayValue)
        assertEquals("Jayson Tatum", box.homeTeam?.playerCategories?.firstOrNull()?.athletes?.firstOrNull()?.displayName)
        assertEquals(listOf("PTS" to "32", "REB" to "8", "AST" to "5"), box.homeTeam?.playerCategories?.firstOrNull()?.athletes?.firstOrNull()?.stats)
        assertEquals("102", box.awayTeam?.score)
        assertTrue(box.leadersSummary.first().contains("J. Tatum"))

        // Verify HTTP 403 exponential backoff stops tight refresh loops
        calls.clear()
        failCode = 403
        val sb = ScoreboardConfig(key = "nba", label = "NBA", sportPath = "basketball/nba")
        val snap1 = client.fetchMyTeamsAndLeague(emptyList(), sb, listOf(sb), forceRefresh = true)
        assertTrue(snap1.scoresStale)
        assertTrue(client.isEndpointBackedOff("scoreboard:nba"))
        val callsAfterFirst403 = calls.size
        assertTrue(callsAfterFirst403 > 0)

        // Immediate tight retry must NOT call the network while backed off
        nowMs += 5_000L
        client.fetchMyTeamsAndLeague(emptyList(), sb, listOf(sb), forceRefresh = true)
        assertEquals(callsAfterFirst403, calls.size)

        // After first backoff expires (30s + 500ms jitter), second 403 doubles backoff to ~60s
        nowMs += 31_000L
        client.fetchMyTeamsAndLeague(emptyList(), sb, listOf(sb), forceRefresh = true)
        assertTrue(calls.size > callsAfterFirst403)
        val blockedUntil2 = client.backoffUntilMs("scoreboard:nba")!!
        assertTrue(blockedUntil2 - nowMs >= 60_000L)

        // Recovery after backoff expires clears backoff state
        failCode = null
        nowMs = blockedUntil2 + 1_000L
        val recovered = client.fetchMyTeamsAndLeague(emptyList(), sb, listOf(sb), forceRefresh = true)
        assertFalse(recovered.scoresStale)
        assertFalse(client.isEndpointBackedOff("scoreboard:nba"))
    }
}
