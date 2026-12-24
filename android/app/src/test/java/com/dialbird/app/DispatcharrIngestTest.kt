package com.dialbird.app

import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.config.UrlRedactionContext
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.ingest.DispatcharrClient
import com.dialbird.app.data.ingest.DispatcharrConfig
import com.dialbird.app.data.ingest.DispatcharrIngest
import com.dialbird.app.data.ingest.DispatcharrProbeError
import com.dialbird.app.data.ingest.IptvHttpClient
import com.dialbird.app.data.ingest.XmltvStreamParser
import com.dialbird.app.data.mapping.CatalogSortPolicy
import com.dialbird.app.data.mapping.CountryFilterConfig
import com.dialbird.app.data.mapping.MappedChannelCandidate
import com.dialbird.app.data.mapping.SmartChannelMapper
import com.dialbird.app.data.mapping.TitleOptimizerConfig
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.concurrent.CopyOnWriteArrayList

/** Sanitized fixtures only: fake LAN host 192.168.1.50:9191, fake names, random UUIDs, logo ids 9001+. */
class DispatcharrIngestTest {
    private val base = "http://192.168.1.50:9191"
    private val u1 = "5f0c2a7e-91b3-4d6a-8e21-3c7b9d0f4a12"
    private val u2 = "0b6e4d2c-7a19-4f38-b5c1-9e2d8a7f6b30"
    private val u3 = "c3a9f1e7-2d4b-4c6e-a8f0-1b3d5e7f9a24"
    private val u4 = "8e7d6c5b-4a39-4281-9f0e-d1c2b3a49586"
    private val u5 = "1a2b3c4d-5e6f-4a7b-8c9d-0e1f2a3b4c5d"
    private val u6 = "f9e8d7c6-b5a4-4392-8817-06f5e4d3c2b1"
    private val u7 = "2c4e6a8b-0d1f-4e3a-9b5c-7d9f1a3c5e70"
    private val u8 = "6d8f0a2c-4e6b-48d0-a1c3-e5f7091b2d34"
    private val u9 = "9b1d3f5a-7c9e-4b2d-8f6a-0c2e4a6c8e01"

    private val cfg = DispatcharrConfig(baseUrl = base)

    private val m3u = """
        #EXTM3U x-tvg-url="$base/output/epg"
        #EXTINF:-1 tvg-id="102" tvg-name="Example NBC 2" tvg-logo="$base/api/channels/logos/9001/cache/" tvg-chno="102" group-title="Locals",Example NBC 2
        $base/proxy/ts/stream/$u1
        #EXTINF:-1 tvg-id="103" tvg-name="Example CBS 3" tvg-logo="$base/api/channels/logos/9002/cache/" tvg-chno="103" group-title="Locals",Example CBS 3
        $base/proxy/ts/stream/$u2
        #EXTINF:-1 tvg-id="205.1" tvg-name="Example Sports Net" tvg-logo="https://logos.example.com/sports.png" tvg-chno="205.1" group-title="Sports",Example Sports Net
        $base/proxy/ts/stream/$u3
        #EXTINF:-1 tvg-id="206" tvg-name="Example News" tvg-chno="206" group-title="Locals",Example "Quoted" News
        $base/proxy/ts/stream/$u4
        #EXTINF:-1 tvg-id="207" tvg-name="Exemple Télé" tvg-chno="207" group-title="",Exemple Télé
        $base/proxy/ts/stream/$u5
        #EXTINF:-1 tvg-id="208" tvg-name="Example ᴴᴰ Sports" tvg-chno="208" group-title="Sports",Example ᴴᴰ Sports
        $base/proxy/ts/stream/$u6
        #EXTINF:-1 tvg-id="209" tvg-name="Example Foreign" tvg-chno="209" group-title="Sports",Example Foreign
        http://203.0.113.9:8080/proxy/ts/stream/$u7
        #EXTINF:-1 tvg-id="210" tvg-name="Example Movies" tvg-logo="http://192.168.1.77:8080/logo.png" tvg-chno="210" group-title="Movies",Example Movies
        $base/proxy/ts/stream/$u8
        #EXTINF:-1 tvg-id="211" tvg-name="Example Replay Desk" tvg-chno="211" group-title="Sports Replay",Example Replay Desk
        $base/proxy/ts/stream/$u9
    """.trimIndent() + "\n"

    private val source = PlaylistSourceEntity(
        id = "dsp-src",
        name = "Dispatcharr",
        sourceType = "DISPATCHARR",
        classificationMode = "CURATED_PASSTHROUGH",
        includeUnmatchedGroups = true,
    )

    @After
    fun tearDown() {
        StreamUrlResolver.resetConfiguredSecretsForTest()
    }

    private fun parse(text: String = m3u, c: DispatcharrConfig = cfg, ctx: UrlRedactionContext = UrlRedactionContext("dsp-src")):
        Pair<DispatcharrIngest.Stats, List<MappedChannelCandidate>> {
        val out = ArrayList<MappedChannelCandidate>()
        val stats = DispatcharrIngest.parsePlaylist(Buffer().write(text.toByteArray()), c, ctx, allowPrivateLan = true) { out.add(it) }
        return stats to out
    }

    @Test
    fun parseKeepsDispatcharrOrderNumbersTitlesGroupsAndScopedLogos() {
        val (stats, cands) = parse()
        assertEquals(8, stats.parsedCount)
        assertEquals(1, stats.skippedForeignOrigin)
        assertTrue(stats.validHeader)
        assertFalse(stats.truncated)
        assertEquals(listOf(102, 103, 205, 206, 207, 208, 210, 211), cands.map { it.channelNumber })
        assertEquals(cands.indices.toList(), cands.map { it.sortOrder })
        assertEquals("Example NBC 2", cands[0].title)
        assertEquals("Example 'Quoted' News", cands[3].title)
        assertEquals("Exemple Télé", cands[4].title)
        assertEquals("Example ᴴᴰ Sports", cands[5].title)
        assertEquals("", cands[4].rawGroup)
        assertEquals("Sports Replay", cands[7].rawGroup)
        assertEquals("$base/api/channels/logos/9001/cache/", cands[0].logoUrl)
        assertEquals("https://logos.example.com/sports.png", cands[2].logoUrl)
        assertEquals("", cands[6].logoUrl) // foreign LAN logo dropped
        assertEquals("dsp:$u1", cands[0].identityKey)
        assertTrue(cands.none { it.streamRef.contains("203.0.113.9") })
    }

    @Test
    fun lanLogosAreDroppedWhenSourceIsNotLanScoped() {
        val out = ArrayList<MappedChannelCandidate>()
        val publicCfg = DispatcharrConfig(baseUrl = "https://tv.example.com")
        val text = """
            #EXTM3U
            #EXTINF:-1 tvg-id="1" tvg-logo="http://192.168.1.50:9191/api/channels/logos/9001/cache/" tvg-chno="1" group-title="Locals",Example One
            https://tv.example.com/proxy/ts/stream/$u1
        """.trimIndent()
        DispatcharrIngest.parsePlaylist(Buffer().write(text.toByteArray()), publicCfg, UrlRedactionContext("x"), allowPrivateLan = false) { out.add(it) }
        assertEquals(1, out.size)
        assertEquals("", out[0].logoUrl)
    }

    @Test
    fun channelNumberParser() {
        assertEquals(102, DispatcharrIngest.parseChannelNumber("102"))
        assertEquals(102, DispatcharrIngest.parseChannelNumber(" 102.5 "))
        assertNull(DispatcharrIngest.parseChannelNumber("0"))
        assertNull(DispatcharrIngest.parseChannelNumber("abc"))
        assertNull(DispatcharrIngest.parseChannelNumber("1.2.3"))
        assertNull(DispatcharrIngest.parseChannelNumber(null))
    }

    private fun mapped(): List<ChannelEntity> = parse().second.map { SmartChannelMapper.mapDispatcharrCandidate(source, it) }

    @Test
    fun mapDispatcharrCandidateIsPassthrough() {
        val rows = mapped()
        rows.forEachIndexed { idx, row ->
            assertEquals("visible", row.visibility)
            assertEquals(row.rawGroup, row.bucket)
            assertEquals("dsp:${row.channelId}", row.canonicalKey)
            assertEquals("", row.secondaryNetworkKey)
            assertEquals(idx, row.sortOrder)
        }
        assertEquals("Example ᴴᴰ Sports", rows[5].title)
        assertEquals("Uncategorized", rows[4].bucket)
        assertEquals("Sports Replay", rows[7].bucket)
        assertEquals("102", rows[0].tvgIdLower)
        assertEquals("205.1", rows[2].tvgIdLower)
        assertEquals(205, rows[2].channelNumber)
        assertEquals(SmartChannelMapper.makeDeterministicChannelId("dsp-src", "dsp:$u1"), rows[0].channelId)
        assertTrue(SmartChannelMapper.isDispatcharrSource(source))
        assertFalse(SmartChannelMapper.isDispatcharrSource(source.copy(sourceType = "M3U_PLAYLIST")))
        assertTrue(SmartChannelMapper.reclassifyExistingChannels(source, rows, com.dialbird.app.sports.UserMarketPrefs()).isEmpty())
    }

    @Test
    fun dedupNeverTouchesDispatcharrRows() {
        val dsp = mapped()[0]
        val m3uSource = PlaylistSourceEntity(id = "m3u", name = "m3u", sourceType = "M3U_PLAYLIST", classificationMode = "CURATED_PASSTHROUGH", priority = -5)
        val m3uRow = ChannelEntity(
            channelId = "m3u-1",
            sourceId = "m3u",
            streamRef = "https://provider.example/1.ts",
            title = "Example NBC 2",
            bucket = "Locals",
            canonicalKey = "lin:EXAMPLE NBC 2",
            visibility = "visible",
        )
        val diffs = SmartChannelMapper.computeDeduplicationDiffs(
            listOf(dsp, m3uRow),
            mapOf(source.id to source, m3uSource.id to m3uSource),
        )
        assertTrue(diffs.isEmpty())
    }

    @Test
    fun catalogSortKeepsDispatcharrTitlesAndVisibilityAndNumberOrder() {
        val rows = mapped().map { it.copy(title = if (it.channelNumber == 103) "US: Example CBS 3 HD" else it.title) }
        val (visible, _) = CatalogSortPolicy.filterAndSortVisible(
            allEnabled = rows.reversed(),
            hiddenGroups = emptySet(),
            groupPrefs = emptyMap(),
            channelPrefs = emptyMap(),
            countryFilter = CountryFilterConfig(allowedCountries = setOf("FR"), includeUntagged = false),
            titleOptimizer = TitleOptimizerConfig(enabled = true),
            sourceTypeBySourceId = mapOf(source.id to "DISPATCHARR"),
            sourcePriorityById = mapOf(source.id to source.priority),
        )
        assertEquals(rows.size, visible.size)
        assertEquals("US: Example CBS 3 HD", visible.first { it.channelNumber == 103 }.title)
        assertEquals(listOf(102, 103, 205, 206, 207, 208, 210, 211), visible.map { it.channelNumber })
    }

    @Test
    fun epgMatchesByTvgId() {
        val rows = mapped()
        val fmt = DateTimeFormatter.ofPattern("yyyyMMddHHmmss Z").withZone(ZoneOffset.UTC)
        val now = Instant.now()
        val start = fmt.format(now.minusSeconds(600))
        val stop = fmt.format(now.plusSeconds(3000))
        val xml = """
            <?xml version="1.0" encoding="UTF-8"?>
            <tv>
              <channel id="102"><display-name>Example NBC 2</display-name><icon src="$base/api/channels/logos/9001/cache/"/></channel>
              <programme start="$start" stop="$stop" channel="102"><title>Example Evening News</title><category>News</category><episode-num system="onscreen">S1E2</episode-num></programme>
              <programme start="$start" stop="$stop" channel="999"><title>Unrelated</title></programme>
            </tv>
        """.trimIndent()
        val kept = CopyOnWriteArrayList<String>()
        val stats = XmltvStreamParser.parseAndStreamBatches(
            source = Buffer().write(xml.toByteArray()),
            sourceId = source.id,
            activeTvgIdsLower = rows.map { it.tvgIdLower }.toSet(),
            windowStartEpochSec = now.epochSecond - 14 * 3600,
            windowEndEpochSec = now.epochSecond + 62 * 3600,
        ) { batch -> batch.forEach { kept.add(it.tvgIdLower) } }
        assertEquals(1, stats.programsKept)
        assertEquals(listOf("102"), kept.toList())
    }

    @Test
    fun xcModeTokenizesCredentialsInStreamRefs() {
        val xcCfg = DispatcharrConfig(baseUrl = base, username = "exampleuser", password = "examplepass")
        val text = """
            #EXTM3U
            #EXTINF:-1 tvg-id="102" tvg-name="Example NBC 2" tvg-chno="102" group-title="Locals",Example NBC 2
            $base/live/exampleuser/examplepass/42
            #EXTINF:-1 tvg-id="103" tvg-name="Example CBS 3" tvg-chno="103" group-title="Locals",Example CBS 3
            $base/live/exampleuser/examplepass/43
        """.trimIndent()
        val (stats, cands) = parse(
            text,
            xcCfg,
            UrlRedactionContext("dsp-src", xtreamUsername = "exampleuser", xtreamPassword = "examplepass"),
        )
        assertEquals(2, stats.parsedCount)
        assertEquals("dsp:xc:42", cands[0].identityKey)
        assertEquals("dsp:xc:43", cands[1].identityKey)
        cands.forEach {
            assertFalse(it.streamRef.contains("examplepass"))
            assertTrue(it.streamRef.contains(StreamUrlResolver.PLACEHOLDER_XTREAM_PASS))
        }
    }

    @Test
    fun fingerprintIsStableAndScoped() {
        val bytes = m3u.toByteArray()
        val fp = DispatcharrIngest.fingerprint(cfg, bytes)
        assertTrue(fp.startsWith("dsp1:"))
        assertEquals(5 + 64, fp.length)
        assertEquals(fp, DispatcharrIngest.fingerprint(cfg, bytes.copyOf()))
        val changed = bytes.copyOf().also { it[it.size - 2] = (it[it.size - 2] + 1).toByte() }
        assertNotEquals(fp, DispatcharrIngest.fingerprint(cfg, changed))
        assertNotEquals(fp, DispatcharrIngest.fingerprint(cfg.copy(profile = "Kids"), bytes))
        assertNotEquals(fp, DispatcharrIngest.fingerprint(cfg.copy(username = "u", password = "p"), bytes))
    }

    // ---- DispatcharrClient.probe with a faked HTTP layer ----

    private class Fake(val routes: (String) -> Pair<Int, String>) {
        val requests = CopyOnWriteArrayList<Request>()
        val client: OkHttpClient = OkHttpClient.Builder().addInterceptor { chain ->
            val req = chain.request()
            requests.add(req)
            val (code, body) = routes(req.url.encodedPath)
            Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(code).message("x")
                .body(body.toResponseBody("text/plain".toMediaType())).build()
        }.build()
    }

    private val discoverJson = """{"FriendlyName":"Dispatcharr HDHomeRun","ModelNumber":"HDTC-2US","TunerCount":101,"BaseURL":"$base/hdhr"}"""

    private fun okRoutes(path: String): Pair<Int, String> = when {
        path == "/api/core/version/" -> 200 to """{"version":"0.34.1","timestamp":null}"""
        path.endsWith("/discover.json") -> 200 to discoverJson
        path.startsWith("/output/m3u") -> 200 to m3u
        else -> 404 to "nope"
    }

    @Test
    fun probeReportsVersionTunersChannelsAndGroups() {
        val fake = Fake(::okRoutes)
        val res = runBlocking { DispatcharrClient(IptvHttpClient(fake.client)).probeAsync("192.168.1.50:9191", "", "", "") }
        assertTrue(res.error?.name ?: "", res.ok)
        assertEquals("0.34.1", res.version)
        assertEquals(101, res.tunerCount)
        assertEquals("Dispatcharr HDHomeRun", res.friendlyName)
        assertEquals(8, res.channelCount)
        assertEquals(5, res.groupCount) // Locals, Sports, Uncategorized, Movies, Sports Replay
        assertEquals(base, res.normalizedBaseUrl)
        val tag = fake.requests.first().tag(IptvHttpClient.OriginZonePolicy::class.java)
        assertEquals(true, tag?.allowPrivateLan)
        assertEquals(true, tag?.lanOnly)
        assertEquals("192.168.1.50", tag?.rootOriginHost)
    }

    @Test
    fun probeMapsErrors() {
        fun probeWith(profile: String = "", routes: (String) -> Pair<Int, String>) =
            runBlocking { DispatcharrClient(IptvHttpClient(Fake(routes).client)).probeAsync(base, profile, "", "") }

        assertEquals(DispatcharrProbeError.AUTH_REQUIRED, probeWith { p -> if (p.startsWith("/output")) 401 to "" else okRoutes(p) }.error)
        assertEquals(DispatcharrProbeError.FORBIDDEN, probeWith { p -> if (p.startsWith("/output")) 403 to "" else okRoutes(p) }.error)
        assertEquals(DispatcharrProbeError.PROFILE_NOT_FOUND, probeWith("Missing") { p -> if (p.startsWith("/output")) 404 to "" else okRoutes(p) }.error)
        assertEquals(DispatcharrProbeError.NOT_DISPATCHARR, probeWith { p -> if (p.startsWith("/output")) 404 to "" else okRoutes(p) }.error)
        assertEquals(DispatcharrProbeError.NOT_DISPATCHARR, probeWith { p -> if (p.startsWith("/api")) 200 to "<html>router</html>" else okRoutes(p) }.error)
        assertEquals(DispatcharrProbeError.NOT_DISPATCHARR, probeWith { p -> if (p.startsWith("/api")) 404 to "" else okRoutes(p) }.error)
        assertEquals(DispatcharrProbeError.EMPTY_PLAYLIST, probeWith { p -> if (p.startsWith("/output")) 200 to "#EXTM3U\n" else okRoutes(p) }.error)
        assertEquals(
            DispatcharrProbeError.INVALID_URL,
            runBlocking { DispatcharrClient(IptvHttpClient(Fake(::okRoutes).client)).probeAsync("ftp://x", "", "", "") }.error,
        )
        // discover.json is best effort
        val noDiscover = probeWith { p -> if (p.endsWith("discover.json")) 500 to "" else okRoutes(p) }
        assertTrue(noDiscover.ok)
        assertNull(noDiscover.tunerCount)
    }

    @Test
    fun probeUsesXcEndpointsWhenCredentialsAreSet() {
        val paths = CopyOnWriteArrayList<String>()
        val fake = Fake { p ->
            paths.add(p)
            when (p) {
                "/get.php" -> 200 to "#EXTM3U\n#EXTINF:-1 tvg-chno=\"1\" group-title=\"Locals\",Example One\n$base/live/exampleuser/examplepass/1\n"
                else -> okRoutes(p)
            }
        }
        val res = runBlocking { DispatcharrClient(IptvHttpClient(fake.client)).probeAsync(base, "Kids", "exampleuser", "examplepass") }
        assertTrue(res.ok)
        assertEquals(1, res.channelCount)
        assertTrue(paths.contains("/get.php"))
        assertTrue(paths.contains("/hdhr/discover.json"))
    }

    @Test
    fun discoveryTargetsAreLanOnlyAndBounded() {
        val targets = DispatcharrClient.buildDiscoveryTargets(
            listOf("192.168.1.50", "192.168.1.60:8080", "8.8.8.8", "nas.local") + (1..40).map { "10.0.0.$it" },
        )
        assertTrue(targets.size <= 16)
        assertEquals("http://192.168.1.50:9191", targets[0])
        assertTrue("http://192.168.1.60:8080" in targets)
        assertTrue(targets.none { it.contains("8.8.8.8") })
    }
}
