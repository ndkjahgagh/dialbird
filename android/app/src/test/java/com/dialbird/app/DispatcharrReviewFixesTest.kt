package com.dialbird.app

import com.dialbird.app.data.config.ConfigBackupCodec
import com.dialbird.app.data.config.SourceSecrets
import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.config.UrlRedactionContext
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.db.SourceType
import com.dialbird.app.data.ingest.CredentialTransportException
import com.dialbird.app.data.ingest.DispatcharrClient
import com.dialbird.app.data.ingest.DispatcharrConfig
import com.dialbird.app.data.ingest.DispatcharrIngest
import com.dialbird.app.data.ingest.DispatcharrProbeError
import com.dialbird.app.data.ingest.DispatcharrUrls
import com.dialbird.app.data.ingest.IptvHttpClient
import com.dialbird.app.data.ingest.PrivateLanResolutionBlocked
import com.dialbird.app.data.mapping.MappedChannelCandidate
import com.dialbird.app.data.mapping.SmartChannelMapper
import com.dialbird.app.sports.FeedHealthStore
import com.dialbird.app.sports.GameEventItem
import com.dialbird.app.sports.SportsChannelMatcher
import com.dialbird.app.sports.TeamCompetitor
import com.dialbird.app.ui.settings.DispatcharrEditorValidation
import com.dialbird.shared.ui.generated.resources.Res
import com.dialbird.shared.ui.generated.resources.source_dispatcharr_err_https_required
import com.dialbird.shared.ui.generated.resources.source_dispatcharr_err_lan_blocked
import kotlinx.coroutines.runBlocking
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

/** Regression tests for the adversarial review of the Dispatcharr integration (sanitized fakes only). */
class DispatcharrReviewFixesTest {

    @After
    fun tearDown() {
        StreamUrlResolver.resetConfiguredSecretsForTest()
    }

    private val dspSource = PlaylistSourceEntity("dsp_src", "Example Dispatcharr", SourceType.DISPATCHARR.name, "CURATED_PASSTHROUGH")

    private fun dspRow(idx: Int, title: String, group: String, chno: Int? = idx + 100): ChannelEntity =
        SmartChannelMapper.mapDispatcharrCandidate(
            dspSource,
            MappedChannelCandidate(
                streamRef = "http://192.168.1.50:9191/proxy/ts/stream/00000000-0000-4000-8000-00000000000$idx",
                tvgId = chno?.toString().orEmpty(),
                tvgName = title,
                title = title,
                rawGroup = group,
                channelNumber = chno,
                logoUrl = "",
                sortOrder = idx,
                identityKey = "dsp:00000000-0000-4000-8000-00000000000$idx",
            ),
        )

    private fun matcher() = SportsChannelMatcher(
        myTeams = emptyList(),
        dmaDirectory = emptyMap(),
        feedHealthStore = FeedHealthStore(),
        allMetros = emptyList(),
    )

    private fun index(rows: List<ChannelEntity>) = SportsChannelMatcher.CatalogIndex(
        channels = rows,
        sourcesById = mapOf(dspSource.id to dspSource),
        epgBySourceAndTvgIdLower = emptyMap(),
        epgByTvgIdLower = emptyMap(),
        replays = emptyList(),
    )

    private fun game(networks: List<String>, league: String = "nba") = GameEventItem(
        gameId = "g1",
        league = league,
        leagueLabel = league.uppercase(),
        title = "Bulls at Knicks",
        startTs = 1_700_000_000L,
        isLive = true,
        statusDetail = "Q1 10:00",
        broadcastNetworks = networks,
        homeTeam = TeamCompetitor(espnId = "1", name = "New York Knicks", shortName = "NYK", abbreviation = "NYK", location = "New York", nickname = "Knicks", score = "0"),
        awayTeam = TeamCompetitor(espnId = "2", name = "Chicago Bulls", shortName = "CHI", abbreviation = "CHI", location = "Chicago", nickname = "Bulls", score = "0"),
    )

    // ---- Finding: sports matching keyed on Dialbird bucket names --------------------------------------------

    @Test
    fun dispatcharrRowsGetHiddenSportsMatchBucketWithoutChangingVisibleBucket() {
        val local = dspRow(1, "KXAS NBC 5 Example", "Locals")
        val feed = dspRow(2, "NBA: Example Knicks Feed", "Team Feeds")
        val event = dspRow(3, "Example Bulls vs Knicks", "Favorite Team Games")
        val news = dspRow(4, "Example News Now", "News")
        assertEquals("Locals", local.bucket)
        assertEquals("US Local TV", SmartChannelMapper.sportsMatchBucket(local))
        assertEquals("Team Feeds", feed.bucket)
        assertEquals("Hidden US Team Feeds", SmartChannelMapper.sportsMatchBucket(feed))
        assertEquals("Live Events", SmartChannelMapper.sportsMatchBucket(event))
        assertEquals("News", SmartChannelMapper.sportsMatchBucket(news))
        // Non-Dispatcharr rows are untouched.
        val m3u = ChannelEntity(channelId = "m1", sourceId = "m", title = "Example", bucket = "Locals", streamRef = "https://cdn.example.com/1.ts")
        assertEquals("Locals", SmartChannelMapper.sportsMatchBucket(m3u))
        assertEquals("Locals", index(listOf(m3u)).matchBucket(m3u))
    }

    @Test
    fun dispatcharrLocalAffiliateGetsBroadcastNetworkSuggestion() {
        val local = dspRow(1, "KXAS NBC 5 Example", "Locals")
        assertEquals("NBC", SmartChannelMapper.canonicalizeBroadcastNetwork(local.network))
        val feeds = matcher().matchFeeds(game(listOf("NBC")), index(listOf(local)), nowMs = 1_700_000_500_000L).feeds
        assertTrue("local affiliate in a Dispatcharr group must be suggested", feeds.any { it.channelId == local.channelId })
    }

    @Test
    fun dispatcharrTeamFeedAndEventChannelsMatchGames() {
        val feed = dspRow(2, "NBA: Example Knicks Feed", "Team Feeds")
        val event = dspRow(3, "Example Bulls vs Knicks", "Favorite Team Games")
        val unrelated = dspRow(4, "Example News Now", "News")
        val feeds = matcher().matchFeeds(game(emptyList()), index(listOf(feed, event, unrelated)), nowMs = 1_700_000_500_000L).feeds
        val ids = feeds.map { it.channelId }.toSet()
        assertTrue(feed.channelId in ids)
        assertTrue(event.channelId in ids)
        assertFalse(unrelated.channelId in ids)
    }

    // ---- Finding: https base + http stream URLs -------------------------------------------------------------

    @Test
    fun httpsBaseUpgradesSameOriginHttpStreamUrls() {
        val cfg = DispatcharrConfig(baseUrl = "https://tv.example.com/dispatcharr", username = "exampleuser", password = "examplepass1")
        assertEquals(
            "https://tv.example.com/dispatcharr/live/exampleuser/examplepass1/42",
            DispatcharrUrls.upgradeToBaseScheme(cfg, "http://tv.example.com/dispatcharr/live/exampleuser/examplepass1/42"),
        )
        // Foreign host and already-https URLs are unchanged; an http base never rewrites.
        assertEquals("http://other.example.com/x", DispatcharrUrls.upgradeToBaseScheme(cfg, "http://other.example.com/x"))
        val lan = DispatcharrConfig(baseUrl = "http://192.168.1.50:9191")
        assertEquals("http://192.168.1.50:9191/proxy/ts/stream/x", DispatcharrUrls.upgradeToBaseScheme(lan, "http://192.168.1.50:9191/proxy/ts/stream/x"))

        val m3u = "#EXTM3U\n#EXTINF:-1 tvg-id=\"7\" tvg-chno=\"7\" group-title=\"Locals\",Example Seven\n" +
            "http://tv.example.com/dispatcharr/live/exampleuser/examplepass1/42\n"
        val refs = ArrayList<String>()
        DispatcharrIngest.parsePlaylist(
            Buffer().write(m3u.toByteArray()),
            cfg,
            StreamUrlResolver.buildRedactionContext("dsp_src", SourceSecrets(dispatcharrUrl = cfg.baseUrl, xtreamUsername = "exampleuser", xtreamPassword = "examplepass1")),
            allowPrivateLan = false,
        ) { refs.add(it.streamRef) }
        assertEquals(1, refs.size)
        assertTrue(refs.single().startsWith("https://tv.example.com/dispatcharr/live/"))
        assertFalse(refs.single().contains("examplepass1"))
    }

    // ---- Finding: XC-mode EPG ids for decimal / unnumbered channels -----------------------------------------

    private fun cand(tvgId: String, num: Int?) = MappedChannelCandidate(
        streamRef = "s$tvgId", tvgId = tvgId, tvgName = "", title = "Example $tvgId", rawGroup = "Locals",
        channelNumber = num, logoUrl = "",
    )

    @Test
    fun xcEpgIdsFollowDispatcharrCollisionFreeIntegerMap() {
        val out = DispatcharrIngest.remapXcEpgChannelIds(
            listOf(cand("205", 205), cand("205.1", 205), cand("77", null), cand("206", 206), cand("78", null), cand("custom.id", 9)),
        )
        assertEquals(listOf("205", "207", "1", "206", "2", "custom.id"), out.map { it.tvgId })
        // Nothing to remap: same list back.
        val ints = listOf(cand("1", 1), cand("2", 2))
        assertEquals(ints, DispatcharrIngest.remapXcEpgChannelIds(ints))
    }

    @Test
    fun parsePlaylistRemapsOnlyInXcMode() {
        val m3u = "#EXTM3U\n" +
            "#EXTINF:-1 tvg-id=\"205\" tvg-chno=\"205\" group-title=\"Sports\",Example Sports\n" +
            "http://192.168.1.50:9191/live/exampleuser/examplepass1/11\n" +
            "#EXTINF:-1 tvg-id=\"205.1\" tvg-chno=\"205.1\" group-title=\"Sports\",Example Sports Alt\n" +
            "http://192.168.1.50:9191/live/exampleuser/examplepass1/12\n"
        fun ids(cfg: DispatcharrConfig): List<String> {
            val out = ArrayList<String>()
            DispatcharrIngest.parsePlaylist(Buffer().write(m3u.toByteArray()), cfg, UrlRedactionContext("dsp_src"), allowPrivateLan = true) {
                out.add(it.tvgId)
            }
            return out
        }
        assertEquals(listOf("205", "206"), ids(DispatcharrConfig("http://192.168.1.50:9191", username = "exampleuser", password = "examplepass1")))
        assertEquals(listOf("205", "205.1"), ids(DispatcharrConfig("http://192.168.1.50:9191")))
    }

    // ---- Finding: backup schema bumped for every export ----------------------------------------------------

    @Test
    fun exportSchemaIsEightOnlyWithDispatcharrSource() {
        assertEquals(7, ConfigBackupCodec.exportSchemaVersion(listOf(SourceType.M3U_PLAYLIST.name, SourceType.HDHOMERUN.name)))
        assertEquals(7, ConfigBackupCodec.exportSchemaVersion(emptyList()))
        assertEquals(8, ConfigBackupCodec.exportSchemaVersion(listOf(SourceType.XTREAM.name, SourceType.DISPATCHARR.name)))
        assertTrue(ConfigBackupCodec.isAcceptedSchemaVersion(7))
        assertTrue(ConfigBackupCodec.isAcceptedSchemaVersion(8))
    }

    // ---- Finding: Test connection says "unreachable" when Dialbird blocked the request ----------------------

    @Test
    fun probeErrorsDistinguishLocalPolicyBlocks() {
        assertEquals(DispatcharrProbeError.HTTPS_REQUIRED, DispatcharrClient.mapNetworkError(CredentialTransportException(false)))
        assertEquals(
            DispatcharrProbeError.LAN_ADDRESS_BLOCKED,
            DispatcharrClient.mapNetworkError(IOException("wrapped", PrivateLanResolutionBlocked.exception())),
        )
        assertEquals(DispatcharrProbeError.UNREACHABLE, DispatcharrClient.mapNetworkError(java.net.ConnectException("refused")))
        assertEquals(Res.string.source_dispatcharr_err_https_required, DispatcharrEditorValidation.probeErrorRes(DispatcharrProbeError.HTTPS_REQUIRED))
        assertEquals(Res.string.source_dispatcharr_err_lan_blocked, DispatcharrEditorValidation.probeErrorRes(DispatcharrProbeError.LAN_ADDRESS_BLOCKED))
    }

    @Test
    fun strictHttpsRequiresHttpsOnlyForXcCredentials() {
        val lanXc = DispatcharrConfig("http://192.168.1.50:9191", username = "exampleuser", password = "examplepass1")
        assertTrue(DispatcharrUrls.requiresHttpsForCredentials(lanXc, strictHttpsCredentials = true))
        assertFalse(DispatcharrUrls.requiresHttpsForCredentials(lanXc, strictHttpsCredentials = false))
        assertFalse(DispatcharrUrls.requiresHttpsForCredentials(DispatcharrConfig("http://192.168.1.50:9191"), strictHttpsCredentials = true))
        assertFalse(DispatcharrUrls.requiresHttpsForCredentials(lanXc.copy(baseUrl = "https://tv.example.com"), strictHttpsCredentials = true))

        assertEquals(
            DispatcharrEditorValidation.Error.HTTPS_REQUIRED,
            DispatcharrEditorValidation.validateError("http://192.168.1.50:9191", "exampleuser", "examplepass1", strictHttpsCredentials = true),
        )
        assertNull(DispatcharrEditorValidation.validateError("http://192.168.1.50:9191", "", "", strictHttpsCredentials = true))
        assertNull(DispatcharrEditorValidation.validateError("http://192.168.1.50:9191", "exampleuser", "examplepass1"))

        StreamUrlResolver.setStrictHttpsCredentialsEnabled(true)
        try {
            val noNetClient = IptvHttpClient(
                okhttp3.OkHttpClient.Builder()
                    .addInterceptor { _ -> error("Strict HTTPS guard must reject before any network request") }
                    .build(),
            )
            val res = runBlocking { DispatcharrClient(noNetClient).probeAsync("http://192.168.1.50:9191", "", "exampleuser", "examplepass1") }
            assertEquals(DispatcharrProbeError.HTTPS_REQUIRED, res.error)
        } finally {
            StreamUrlResolver.setStrictHttpsCredentialsEnabled(false)
        }
    }

    // ---- Finding: blocking HDHomeRun save probe ------------------------------------------------------------

    @Test
    fun hdhrSaveProbeOnlyForDispatcharrShapedNewAddresses() {
        assertFalse(DispatcharrEditorValidation.shouldProbeHdhrOnSave("192.168.1.40", null))
        assertFalse(DispatcharrEditorValidation.shouldProbeHdhrOnSave("192.168.1.40:80", null))
        assertTrue(DispatcharrEditorValidation.shouldProbeHdhrOnSave("192.168.1.50:9191", null))
        assertTrue(DispatcharrEditorValidation.shouldProbeHdhrOnSave("192.168.1.50:9191/hdhr", null))
        assertTrue(DispatcharrEditorValidation.shouldProbeHdhrOnSave("192.168.1.50/hdhr", null))
        // Unchanged from the saved source: never probe again.
        assertFalse(DispatcharrEditorValidation.shouldProbeHdhrOnSave("192.168.1.50:9191/hdhr", "http://192.168.1.50:9191/hdhr/"))
        assertTrue(DispatcharrEditorValidation.shouldProbeHdhrOnSave("192.168.1.50:9191/hdhr", "192.168.1.40"))
        assertFalse(DispatcharrEditorValidation.shouldProbeHdhrOnSave("", null))
    }

    // ---- Finding: Plex-style HDHR path to Dispatcharr blocked in strict-HTTPS mode ------------------------

    @Test
    fun hdhrDispatcharrPathOriginGetsProxyExemption() {
        val uuid = "3f2b8c1e-5a6d-4e7f-9a0b-1c2d3e4f5a6b"
        val proxyUrl = "http://192.168.1.50:9191/proxy/ts/stream/$uuid?output_format=mpegts"
        assertFalse(StreamUrlResolver.isSafePlaybackOrProviderTransport(proxyUrl, enforceHttpsOnlySecrets = true))
        StreamUrlResolver.updateActiveConfiguredSecrets(listOf(SourceSecrets(hdhomerunHost = "192.168.1.50:9191/hdhr")))
        assertTrue(StreamUrlResolver.isSafePlaybackOrProviderTransport(proxyUrl, enforceHttpsOnlySecrets = true))
        // Other hosts/ports and other path shapes stay blocked.
        assertFalse(StreamUrlResolver.isSafePlaybackOrProviderTransport("http://192.168.1.51:9191/proxy/ts/stream/$uuid", enforceHttpsOnlySecrets = true))
        assertFalse(StreamUrlResolver.isSafePlaybackOrProviderTransport("http://192.168.1.50:9192/proxy/ts/stream/$uuid", enforceHttpsOnlySecrets = true))
        assertFalse(StreamUrlResolver.isSafePlaybackOrProviderTransport("http://192.168.1.50:9191/a1b2c3d4e5f6a7b8c9d0/$uuid", enforceHttpsOnlySecrets = true))
        assertNotNull(StreamUrlResolver.hdhomerunProxyOriginPin("192.168.1.50:9191/hdhr"))
        assertNull(StreamUrlResolver.hdhomerunProxyOriginPin("tv.example.com:9191/hdhr"))
        assertNull(StreamUrlResolver.hdhomerunProxyOriginPin(""))
    }
}
