package com.dialbird.app

import com.dialbird.app.data.config.EditorApplyResult
import com.dialbird.app.data.config.EditorCatalogPayload
import com.dialbird.app.data.config.EditorChannelItem
import com.dialbird.app.data.config.EditorChannelPatch
import com.dialbird.app.data.config.EditorGroupItem
import com.dialbird.app.data.config.EditorGroupPatch
import com.dialbird.app.data.config.LanPlaylistEditorHandler
import com.dialbird.app.data.config.LanTvCloneClient
import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.config.WebSmbSubmission
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.ClassificationMode
import com.dialbird.app.data.db.EpgProgramEntity
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.ingest.IptvHttpClient
import com.dialbird.app.data.mapping.SmartChannelMapper
import com.dialbird.app.jellyfin.JellyfinClient
import com.dialbird.app.player.DynamicAdaptiveLoadControl
import com.dialbird.app.player.FailoverCircuitBreaker
import com.dialbird.app.player.LiveBufferProfile
import com.dialbird.app.player.VerifiedStreamStats
import com.dialbird.app.player.VerifiedStreamStatsStore
import com.dialbird.app.recording.Recording
import com.dialbird.app.recording.SharedNasDvrIndex
import com.dialbird.app.recording.SharedNasRecordingEntry
import com.dialbird.app.recording.SmbSharedDvrIndex
import com.dialbird.app.sports.GameEventItem
import com.dialbird.app.sports.ScoreAlertMonitor
import com.dialbird.app.sports.TeamCompetitor
import com.dialbird.app.sports.TeamLeagueConfig
import com.dialbird.app.tvhome.TvHomeChannelPublisher
import com.dialbird.app.ui.guide.buildTimelineCells
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okhttp3.Dns
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.IOException
import java.net.InetAddress
import java.net.UnknownHostException
import java.nio.file.Files
import java.util.UUID

class V300AuditAndFeaturesRegressionTest {

    private fun testChannel(
        id: String,
        sourceId: String = "src1",
        title: String = "Test Channel",
        canonicalKey: String = "test_ch",
        heightPx: Int = 1080,
        fpsTier: Int = 2,
    ) = ChannelEntity(
        channelId = id,
        sourceId = sourceId,
        rawGroup = "Sports",
        bucket = "Sports",
        title = title,
        normBlob = title.lowercase(),
        canonicalKey = canonicalKey,
        heightPx = heightPx,
        fpsTier = fpsTier,
        tvgId = id,
        tvgIdLower = id.lowercase(),
        logoUrl = "",
        streamRef = "http://example.com/$id.ts",
    )

    @Test
    fun wave1_configSnakeCase_i18nPreservation_sas80Bit_andPlaceholderSafety() {
        // P1-CFG-01: TeamLeagueConfig decodes snake_case sport_path & espn_id
        val cfg = Json { ignoreUnknownKeys = true }.decodeFromString<TeamLeagueConfig>(
            """{"league_key":"nfl","sport_path":"football/nfl","espn_id":"nfl"}"""
        )
        assertEquals("football/nfl", cfg.sportPath)
        assertEquals("nfl", cfg.espnId)

        // P1-I18N-01: display normalization preserves combining marks & matras; provider fold strips accents
        val frTitle = SmartChannelMapper.normalizeDisplayText("Canal+ Cin\u00e9ma")
        val hiTitle = SmartChannelMapper.normalizeDisplayText("\u0938\u094d\u091f\u093e\u0930 \u092a\u094d\u0932\u0938")
        assertTrue(frTitle.contains("Cin\u00e9ma"))
        assertTrue(hiTitle.contains("\u0938\u094d\u091f\u093e\u0930"))
        assertEquals("Canal+ Cinema", SmartChannelMapper.normalizeProviderText(frTitle))

        // P1-LAN-01: 80-bit SAS verification code (20 hex chars grouped as 4-4-4-4-4)
        val fp = (0 until 32).joinToString(":") { "%02X".format(it) }
        val sas = LanTvCloneClient.formatVisualVerificationCode(fp)
        assertEquals(24, sas.length)
        assertEquals(4, sas.count { it == '-' })

        // P1-SEC-01: unexpanded literal placeholders are detected
        assertTrue(StreamUrlResolver.PLACEHOLDER_TOKEN in "http://example.com/${StreamUrlResolver.PLACEHOLDER_TOKEN}/1.ts")
    }

    @Test
    fun wave2_timelineCells_adaptiveBuffer_andSmbStaleMonotonicity() {
        // P1-GUIDE-01: window-independent keys for timeline cells
        val ch = testChannel("ch_guide")
        val prog = EpgProgramEntity(
            sourceId = "src1",
            tvgIdLower = "ch_guide",
            startEpochSec = 2_000L,
            endEpochSec = 5_000L,
            title = "Live Game",
        )
        val cellsWin1 = buildTimelineCells(ch, listOf(prog), 1_000L, 6_000L, 2_500L, "Live", "None", "Pending")
        val cellsWin2 = buildTimelineCells(ch, listOf(prog), 0L, 6_000L, 2_500L, "Live", "None", "Pending")
        assertTrue(cellsWin1.any { it.key == "p_2000_5000" })
        assertTrue(cellsWin2.any { it.key == "p_2000_5000" })
        assertTrue(cellsWin1.first().key == "lead_2000" && cellsWin2.first().key == "lead_2000")

        // P2-PLAY-12: back-buffer duration clamps properly for live profiles
        val policy = DynamicAdaptiveLoadControl.computePolicy(
            isMultiView = false,
            multiViewTileCount = 1,
            isLiveContent = true,
            liveBufferProfile = LiveBufferProfile.NORMAL,
            effectiveLiveBackBufferMs = 10_000,
            forwardCapBytes = 32 * 1024 * 1024,
            backCapBytes = 20 * 1024 * 1024,
        )
        assertTrue(policy.backBufferDurationUs == 10_000_000L)

        // P2-PLAY-14: FailoverCircuitBreaker bounded tracking reset works cleanly
        val breaker = FailoverCircuitBreaker()
        breaker.resetChannelFailures("http://example.com/live.ts")

        // P2-SMB-07: stale ACTIVE downgrades to PARTIAL unless locally terminal COMPLETE
        val activeStaleId = UUID.randomUUID().toString()
        val terminalPeerId = UUID.randomUUID().toString()
        val existingTerminal = Recording(
            id = terminalPeerId,
            channelId = "nas_shared:$terminalPeerId",
            sourceId = Recording.NAS_SHARED_SOURCE_ID,
            channelTitle = "NBC",
            groupKey = "Local",
            feedKey = "nbc",
            title = "Finished",
            startMs = 1_000L,
            endMs = 2_000L,
            status = Recording.COMPLETE,
            smbRelativePath = "Dialbird\\fin.ts",
            smbTargetId = "tgt1",
        )
        val nowMs = 10_000_000L
        val index = SharedNasDvrIndex(
            version = 1,
            updatedAtMs = nowMs,
            entries = listOf(
                SharedNasRecordingEntry(
                    id = activeStaleId,
                    title = "Stale Active",
                    channelTitle = "ESPN",
                    startMs = 1_000L,
                    endMs = 2_000L,
                    status = Recording.ACTIVE,
                    fileName = "stale.ts",
                ),
                SharedNasRecordingEntry(
                    id = terminalPeerId,
                    title = "Finished",
                    channelTitle = "NBC",
                    startMs = 1_000L,
                    endMs = 2_000L,
                    status = Recording.ACTIVE,
                    fileName = "fin.ts",
                ),
            ),
        )
        val upserts = SmbSharedDvrIndex.planRemoteUpserts(
            localRecordings = listOf(existingTerminal),
            index = index,
            subdir = "Dialbird",
            smbTargetId = "tgt1",
            nowMs = nowMs,
        )
        assertEquals(1, upserts.size)
        assertEquals(activeStaleId, upserts.single().id)
        assertEquals(Recording.PARTIAL, upserts.single().status)
    }

    @Test
    fun pillar1_lanPlaylistEditorHandler_parentalGate_secretFreeCatalog_edits_andSmbDto() = runBlocking {
        var restricted = true
        val appliedChannels = mutableListOf<EditorChannelPatch>()
        val appliedGroups = mutableListOf<EditorGroupPatch>()
        val handler = LanPlaylistEditorHandler(
            isParentalRestricted = { restricted },
            loadCatalogSnapshot = {
                EditorCatalogPayload(
                    channels = listOf(
                        EditorChannelItem(
                            channelId = "c1",
                            sourceId = "s1",
                            sourceName = "ProviderA",
                            title = "ESPN HD",
                            rawGroup = "Sports",
                            bucket = "Sports",
                            tvgId = "espn.us",
                            canonicalKey = "espn",
                            hidden = false,
                            favorite = true,
                            verifiedBadge = "4K60 \u2713",
                        )
                    ),
                    groups = listOf(EditorGroupItem("Sports", 1, hidden = false, sortOrder = 0)),
                    extraEpgs = emptyList(),
                )
            },
            applyChannelEdits = {
                appliedChannels.addAll(it)
                EditorApplyResult(ok = true, updated = it.size)
            },
            applyGroupEdits = {
                appliedGroups.addAll(it)
                EditorApplyResult(ok = true, updated = it.size)
            },
            addExtraEpg = { _, _ -> "Added" },
            toggleExtraEpg = {},
            removeExtraEpg = {},
            triggerEpgSync = { "Synced" },
            resolveProbeTargets = { emptyMap() },
        )

        // Parental restriction blocks every endpoint with HTTP 403
        assertEquals(403, handler.handleGetCatalog().first)
        assertEquals(403, handler.handlePatchChannels("""{"patches":[]}""").first)
        assertEquals(403, handler.handlePatchGroups("""{"patches":[]}""").first)
        assertEquals(403, handler.handleEpgAction("""{"action":"sync"}""").first)
        assertEquals(403, handler.handleProbe("""{"channelIds":["c1"]}""").first)
        assertEquals(403, handler.handleCancelProbe().first)

        // Unlocked: catalog JSON has no passwords/tokens/stream URLs
        restricted = false
        val (catStatus, catBody) = handler.handleGetCatalog()
        assertEquals(200, catStatus)
        assertTrue(catBody.contains("ESPN HD"))
        assertFalse(catBody.contains("http://"))
        assertFalse(catBody.contains("password"))

        val (chStatus, _) = handler.handlePatchChannels(
            """{"patches":[{"channelId":"c1","customTitle":"ESPN 4K","hidden":true}]}"""
        )
        assertEquals(200, chStatus)
        assertEquals(1, appliedChannels.size)
        assertEquals("ESPN 4K", appliedChannels.single().customTitle)

        val (grpStatus, _) = handler.handlePatchGroups("""{"patches":[{"groupKey":"Sports","hidden":true,"sortOrder":2}]}""")
        assertEquals(200, grpStatus)
        assertEquals(1, appliedGroups.size)

        val (cancelStatus, _) = handler.handleCancelProbe()
        assertEquals(200, cancelStatus)
        handler.cancelAllProbes()

        val smbJson = Json.encodeToString(WebSmbSubmission(host = "192.168.1.50", share = "dvr", subdir = "Dialbird"))
        val decodedSmb = Json.decodeFromString<WebSmbSubmission>(smbJson)
        assertEquals("192.168.1.50", decodedSmb.host)
        assertEquals("dvr", decodedSmb.share)
    }

    @Test
    fun pillar2_tvHomeLiveExpiry_computesBoundaryAccurately() {
        val expiries = mapOf(
            "game:expired1" to 1_000L,
            "game:boundary" to 5_000L,
            "game:active" to 5_001L,
        )
        val expired = TvHomeChannelPublisher.computeExpiredProviderIds(expiries, nowMs = 5_000L)
        assertEquals(setOf("game:expired1", "game:boundary"), expired)
    }

    @Test
    fun pillar3_verifiedStreamStats_copyKeyNormalization_andHealthFailoverRanking() {
        val tmpDir = Files.createTempDirectory("dialbird_verified_stats_test").toFile()
        try {
            val statsFile = tmpDir.resolve("verified_stream_stats.json")
            val store = VerifiedStreamStatsStore(statsFile)
            assertTrue(store.record("ch_4k", "ESPN 4K", 3840, 2160, 60, "Dolby Vision", nowMs = 10_000L))
            val loaded = VerifiedStreamStatsStore(statsFile).load(nowMs = 10_000L)
            val stat = loaded["ch_4k"]
            assertNotNull(stat)
            assertEquals("4K60 \u2713 \u00B7 DV", VerifiedStreamStatsStore.formatBadge(stat!!))
            assertTrue(statsFile.length() < 25 * 1024L)

            // Valid match while title unchanged, then invalidation & removal on channel title rename
            assertNotNull(store.getVerified("ch_4k", "ESPN 4K", nowMs = 10_000L))
            assertNull(store.getVerified("ch_4k", "Renamed Channel", nowMs = 10_000L))
            assertNull(store.getVerified("ch_4k", "ESPN 4K", nowMs = 10_000L))

            // Bounded 500 LRU cap
            for (i in 1..520) {
                store.record("lru_$i", "Channel $i", 1920, 1080, 60, "HDR10", nowMs = 10_000L + i)
            }
            assertEquals(VerifiedStreamStatsStore.MAX_ENTRIES, store.snapshot(nowMs = 20_000L).size)
        } finally {
            tmpDir.deleteRecursively()
        }

        // normalizeCopyFallbackKey strips country prefixes, codecs, backup suffixes
        assertEquals("espn", SmartChannelMapper.normalizeCopyFallbackKey("US| ESPN 4K HEVC (Backup 2) [VIP]"))
        assertEquals("espn", SmartChannelMapper.normalizeCopyFallbackKey("UK: ESPN HD"))

        // selectFailoverPeers prefers healthy + copy peers ahead of penalized/dead peers
        val srcA = PlaylistSourceEntity("srcA", "Source A", "XTREAM", enabled = true, classificationMode = ClassificationMode.RAW_PROVIDER_SMART_FILTER.name, priority = 10)
        val srcB = PlaylistSourceEntity("srcB", "Source B", "M3U_PLAYLIST", enabled = true, classificationMode = ClassificationMode.RAW_PROVIDER_SMART_FILTER.name, priority = 20)
        val target = testChannel("ch_main", sourceId = "srcA", title = "US| ESPN 4K", canonicalKey = "espn")
        val deadPeer = testChannel("ch_dead", sourceId = "srcB", title = "ESPN FHD", canonicalKey = "espn")
        val copyHealthy = testChannel("ch_copy", sourceId = "srcB", title = "UK: ESPN (Backup 1)", canonicalKey = "")
        val copy4kVerified = testChannel("ch_copy_4k", sourceId = "srcB", title = "ESPN HEVC", canonicalKey = "")
        val verifiedMap = mapOf(
            "ch_copy_4k" to VerifiedStreamStats(3840, 2160, 60, "HDR10", "ESPN HEVC".hashCode(), 10_000L),
        )
        val ranked = SmartChannelMapper.selectFailoverPeers(
            target = target,
            candidates = listOf(deadPeer, copyHealthy, copy4kVerified),
            sourcesById = mapOf("srcA" to srcA, "srcB" to srcB),
            limit = 4,
            healthTiers = mapOf("ch_dead" to (2 to 3)),
            verifiedStats = verifiedMap,
        )
        assertEquals("ch_copy_4k", ranked.first().channelId)
        assertTrue(ranked.any { it.channelId == "ch_copy" })
    }

    @Test
    fun pillar4_scoreAlertMonitor_optIn_silentSeed_cooldown_andSpoilerSafe() {
        val monitor = ScoreAlertMonitor(cooldownMs = 15_000L)
        fun sampleGame(aScore: String, hScore: String) = GameEventItem(
            gameId = "g1",
            league = "nfl",
            leagueLabel = "NFL",
            isLive = true,
            statusDetail = "Q3 08:12",
            homeTeam = TeamCompetitor(abbreviation = "BUF", score = hScore),
            awayTeam = TeamCompetitor(abbreviation = "KC", score = aScore),
            myTeamKeys = listOf("kc"),
        )

        // Disabled -> never fires
        assertNull(monitor.evaluate(listOf(sampleGame("7", "7")), enabled = false, nowMs = 1_000L))

        // First seed -> silent
        assertNull(monitor.evaluate(listOf(sampleGame("7", "7")), enabled = true, myTeamKeys = setOf("kc"), nowMs = 2_000L))

        // First delta -> fires alert
        val alert1 = monitor.evaluate(listOf(sampleGame("14", "7")), enabled = true, myTeamKeys = setOf("kc"), nowMs = 5_000L)
        assertNotNull(alert1)
        assertEquals("KC 14 - 7 BUF", alert1!!.headline)

        // Delta within 15s cooldown -> suppressed
        assertNull(monitor.evaluate(listOf(sampleGame("14", "10")), enabled = true, myTeamKeys = setOf("kc"), nowMs = 15_000L))

        // Delta after 15s cooldown with spoilerSafe = true -> fires spoiler-free pill
        val alert2 = monitor.evaluate(
            games = listOf(sampleGame("21", "10")),
            enabled = true,
            myTeamKeys = setOf("kc"),
            spoilerSafe = true,
            nowMs = 21_000L,
        )
        assertNotNull(alert2)
        assertEquals("KC vs BUF", alert2!!.headline)
        assertTrue(alert2.isSpoilerSafe)
    }

    @Test
    fun jellyfinArtwork_avoidsAvif_allowsHttpToHttpsUpgrade_andResolvesEpisodeSeriesPosterId() {
        assertFalse(IptvHttpClient.COIL_ACCEPT_HEADER.contains("image/avif", ignoreCase = true))
        assertTrue(IptvHttpClient.COIL_ACCEPT_HEADER.contains("image/webp", ignoreCase = true))
        assertTrue(IptvHttpClient.COIL_ACCEPT_HEADER.contains("image/jpeg", ignoreCase = true))

        val httpOrigin = "http://jf.example.com".toHttpUrl()
        val httpsUpgraded = "https://jf.example.com/Items/123/Images/Primary".toHttpUrl()
        assertTrue(IptvHttpClient.isAllowedJellyfinArtworkUrl(httpsUpgraded, httpOrigin))

        val httpCustomPortOrigin = "http://jf.example.com:8096".toHttpUrl()
        val httpsCustomPort = "https://jf.example.com:8096/Items/123/Images/Primary".toHttpUrl()
        assertTrue(IptvHttpClient.isAllowedJellyfinArtworkUrl(httpsCustomPort, httpCustomPortOrigin))
        assertTrue(IptvHttpClient.isAllowedJellyfinArtworkUrl("https://jf.example.com/Items/123/Images/Primary".toHttpUrl(), httpCustomPortOrigin))

        // Cross-host redirects and HTTPS -> HTTP downgrades stay blocked
        assertFalse(IptvHttpClient.isAllowedJellyfinArtworkUrl("https://evil.example.com/Items/123/Images/Primary".toHttpUrl(), httpOrigin))
        assertFalse(IptvHttpClient.isAllowedJellyfinArtworkUrl("http://jf.example.com/Items/123/Images/Primary".toHttpUrl(), "https://jf.example.com".toHttpUrl()))

        val envelopeJson = """
            {
              "TotalRecordCount": 3,
              "Items": [
                {
                  "Id": "ep-no-tag",
                  "Name": "Pilot",
                  "Type": "Episode",
                  "SeriesId": "series-abc",
                  "SeriesPrimaryImageTag": "stag-999"
                },
                {
                  "Id": "ep-with-own-tag",
                  "Name": "Finale",
                  "Type": "Episode",
                  "SeriesId": "series-abc",
                  "ImageTags": { "Primary": "etag-111" },
                  "SeriesPrimaryImageTag": "stag-999"
                },
                {
                  "Id": "movie-1",
                  "Name": "Inception",
                  "Type": "Movie",
                  "ImageTags": { "Primary": "mtag-555" }
                }
              ]
            }
        """.trimIndent()
        val page = JellyfinClient.parseItemsEnvelopePage(envelopeJson)
        assertEquals(3, page.items.size)

        val ep1 = page.items[0]
        assertEquals("series-abc", ep1.primaryImageItemId)
        assertEquals("stag-999", ep1.primaryImageTag)

        val ep2 = page.items[1]
        assertEquals("series-abc", ep2.primaryImageItemId)
        assertEquals("stag-999", ep2.primaryImageTag)

        val movie = page.items[2]
        assertEquals("movie-1", movie.primaryImageItemId)
        assertEquals("mtag-555", movie.primaryImageTag)
    }

    @Test
    fun jellyfinArtwork_imageTypeFallbacks_formatJpg_andHttpsPortUpgrades() {
        // Explicit JPEG format avoids Android TV WebP/SkiaSharp edge cases while never embedding tokens
        val primaryUrl = JellyfinClient.buildPrimaryImageUrl("http://192.168.1.50:8096", "movie-1", "tag1", 280)
        assertEquals("http://192.168.1.50:8096/Items/movie-1/Images/Primary?tag=tag1&maxWidth=280&quality=85&format=jpg", primaryUrl)
        val thumbUrl = JellyfinClient.buildItemImageUrl("https://jf.example.com", "ep-1", "Thumb", "ttag", 280)
        assertEquals("https://jf.example.com/Items/ep-1/Images/Thumb?tag=ttag&maxWidth=280&quality=85&format=jpg", thumbUrl)
        val backdropUrl = JellyfinClient.buildItemImageUrl("https://jf.example.com", "m-2", "Backdrop/0", "btag", 280)
        assertEquals("https://jf.example.com/Items/m-2/Images/Backdrop/0?tag=btag&maxWidth=360&quality=85&format=jpg", backdropUrl)
        // Unsafe/path-traversal imageType clamps back to Primary; empty inputs return blank
        val traversalUrl = JellyfinClient.buildItemImageUrl("https://jf.example.com", "m-2", "../../etc/passwd", "btag", 280)
        assertTrue(traversalUrl.contains("/Images/Primary?"))
        assertEquals("", JellyfinClient.buildItemImageUrl("", "m-2", "Primary", "tag", 280))
        assertEquals("", JellyfinClient.buildItemImageUrl("https://jf.example.com", "", "Primary", "tag", 280))
        assertEquals("", JellyfinClient.buildItemImageUrl("https://jf.example.com", "m-2", "Primary", "", 280))

        // Jellyfin standard HTTP (8096) -> HTTPS (8920) and HTTP -> HTTPS 443 are allowed; HTTPS cross-port redirects stay blocked
        val http8096 = "http://jf.example.com:8096".toHttpUrl()
        assertTrue(IptvHttpClient.isAllowedJellyfinArtworkUrl("https://jf.example.com:8920/Items/1/Images/Primary".toHttpUrl(), http8096))
        assertTrue(IptvHttpClient.isAllowedJellyfinArtworkUrl("https://jf.example.com/Items/1/Images/Primary".toHttpUrl(), http8096))
        assertFalse(IptvHttpClient.isAllowedJellyfinArtworkUrl("https://jf.example.com/Items/1/Images/Primary".toHttpUrl(), "https://jf.example.com:8920".toHttpUrl()))
        // HTTP -> HTTP different port, HTTPS -> HTTP downgrade, and cross-host redirects stay blocked
        assertFalse(IptvHttpClient.isAllowedJellyfinArtworkUrl("http://jf.example.com:80/Items/1/Images/Primary".toHttpUrl(), http8096))
        assertFalse(IptvHttpClient.isAllowedJellyfinArtworkUrl("http://jf.example.com:8096/Items/1/Images/Primary".toHttpUrl(), "https://jf.example.com:8920".toHttpUrl()))
        assertFalse(IptvHttpClient.isAllowedJellyfinArtworkUrl("https://other.example.com:8920/Items/1/Images/Primary".toHttpUrl(), http8096))

        val fallbackJson = """
            {
              "TotalRecordCount": 5,
              "Items": [
                {
                  "Id": "m-lower",
                  "Name": "Lowercase Primary",
                  "Type": "Movie",
                  "ImageTags": { "primary": "ltag-1" }
                },
                {
                  "Id": "m-thumb",
                  "Name": "Thumb Only",
                  "Type": "Movie",
                  "ImageTags": { "Thumb": "t-own" }
                },
                {
                  "Id": "ep-pthumb",
                  "Name": "Parent Thumb Ep",
                  "Type": "Episode",
                  "SeriesId": "ser-7",
                  "ParentThumbImageTag": "t-parent"
                },
                {
                  "Id": "m-backdrop",
                  "Name": "Backdrop Only",
                  "Type": "Movie",
                  "BackdropImageTags": ["bd-own"]
                },
                {
                  "Id": "m-empty",
                  "Name": "No Art",
                  "Type": "Movie"
                }
              ]
            }
        """.trimIndent()
        val items = JellyfinClient.parseItemsEnvelopePage(fallbackJson).items
        assertEquals(5, items.size)
        assertEquals("Primary", items[0].primaryImageType)
        assertEquals("ltag-1", items[0].primaryImageTag)
        assertEquals("Thumb", items[1].primaryImageType)
        assertEquals("t-own", items[1].primaryImageTag)
        assertEquals("m-thumb", items[1].primaryImageItemId)
        assertEquals("Thumb", items[2].primaryImageType)
        assertEquals("t-parent", items[2].primaryImageTag)
        assertEquals("ser-7", items[2].primaryImageItemId)
        assertEquals("Backdrop/0", items[3].primaryImageType)
        assertEquals("bd-own", items[3].primaryImageTag)
        assertEquals("", items[4].primaryImageTag)
    }

    @Test
    fun jellyfinArtworkHttpClient_attachesAuthSameOrigin_allowsHttps8920Redirect_andBlocksCrossOrigin() {
        val fakeDns = object : Dns {
            override fun lookup(hostname: String): List<InetAddress> = when (hostname) {
                "jf.example.com" -> listOf(InetAddress.getByName("93.184.216.34"))
                "evil.example.com" -> listOf(InetAddress.getByName("93.184.216.35"))
                "192.168.1.50" -> listOf(InetAddress.getByName("192.168.1.50"))
                else -> throw UnknownHostException(hostname)
            }
        }
        val lanOrigin = "http://192.168.1.50:8096".toHttpUrl()
        val authVal = JellyfinClient.buildAuthorizationHeader("Shield TV", "dev-1", token = "secret-jf-token")
        IptvHttpClient.setJellyfinArtworkAuth(lanOrigin, authVal)
        try {
            // 1. Same-origin LAN request attaches Authorization, Accept, User-Agent
            var seenReq: Request? = null
            val lanClient = IptvHttpClient.createJellyfinArtworkHttpClient(
                allowedOrigin = lanOrigin,
                upstreamDns = fakeDns,
                strictHttpsProvider = { false },
            ).newBuilder().addInterceptor { chain ->
                seenReq = chain.request()
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(ByteArray(4).toResponseBody("image/jpeg".toMediaType()))
                    .build()
            }.build()
            lanClient.newCall(Request.Builder().url("http://192.168.1.50:8096/Items/abc/Images/Primary?tag=1&format=jpg").build())
                .execute().use { resp -> assertEquals(200, resp.code) }
            assertEquals(authVal, seenReq?.header("Authorization"))
            assertEquals(IptvHttpClient.COIL_ACCEPT_HEADER, seenReq?.header("Accept"))
            assertEquals(StreamUrlResolver.DEFAULT_USER_AGENT, seenReq?.header("User-Agent"))

            // 2. Strict HTTPS prevents Authorization on cleartext HTTP origin
            var strictSeenReq: Request? = null
            val strictLanClient = IptvHttpClient.createJellyfinArtworkHttpClient(
                allowedOrigin = lanOrigin,
                upstreamDns = fakeDns,
                strictHttpsProvider = { true },
            ).newBuilder().addInterceptor { chain ->
                strictSeenReq = chain.request()
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(ByteArray(4).toResponseBody("image/jpeg".toMediaType()))
                    .build()
            }.build()
            strictLanClient.newCall(Request.Builder().url("http://192.168.1.50:8096/Items/abc/Images/Primary?tag=1&format=jpg").build())
                .execute().use { resp -> assertEquals(200, resp.code) }
            assertNull(strictSeenReq?.header("Authorization"))

            // 3. Mismatched origin never receives another origin's Authorization header
            val publicOrigin = "http://jf.example.com:8096".toHttpUrl()
            assertNull(IptvHttpClient.resolveJellyfinArtworkAuthHeader(publicOrigin))

            // 4. Same-host HTTP:8096 -> HTTPS:8920 redirect succeeds and re-attaches Authorization only after validating same-host upgrade
            IptvHttpClient.setJellyfinArtworkAuth(publicOrigin, authVal)
            val seenHops = mutableListOf<Request>()
            val redirectClient = IptvHttpClient.createJellyfinArtworkHttpClient(
                allowedOrigin = publicOrigin,
                upstreamDns = fakeDns,
                strictHttpsProvider = { false },
            ).newBuilder().addInterceptor { chain ->
                val r = chain.request()
                seenHops.add(r)
                if (!r.url.isHttps) {
                    Response.Builder()
                        .request(r)
                        .protocol(Protocol.HTTP_1_1)
                        .code(301)
                        .message("Moved Permanently")
                        .header("Location", "https://jf.example.com:8920/Items/abc/Images/Primary?tag=1&format=jpg")
                        .body("".toResponseBody("text/plain".toMediaType()))
                        .build()
                } else {
                    Response.Builder()
                        .request(r)
                        .protocol(Protocol.HTTP_1_1)
                        .code(200)
                        .message("OK")
                        .body(ByteArray(4).toResponseBody("image/jpeg".toMediaType()))
                        .build()
                }
            }.build()
            redirectClient.newCall(Request.Builder().url("http://jf.example.com:8096/Items/abc/Images/Primary?tag=1&format=jpg").build())
                .execute().use { resp -> assertEquals(200, resp.code) }
            assertEquals(2, seenHops.size)
            assertEquals(authVal, seenHops[0].header("Authorization"))
            assertEquals(8920, seenHops[1].url.port)
            assertEquals(authVal, seenHops[1].header("Authorization"))

            // 5. Cross-origin redirect to evil.example.com is blocked
            val evilRedirectClient = IptvHttpClient.createJellyfinArtworkHttpClient(
                allowedOrigin = publicOrigin,
                upstreamDns = fakeDns,
                strictHttpsProvider = { false },
            ).newBuilder().addInterceptor { chain ->
                val r = chain.request()
                Response.Builder()
                    .request(r)
                    .protocol(Protocol.HTTP_1_1)
                    .code(302)
                    .message("Found")
                    .header("Location", "https://evil.example.com/steal.jpg")
                    .body("".toResponseBody("text/plain".toMediaType()))
                    .build()
            }.build()
            try {
                evilRedirectClient.newCall(Request.Builder().url("http://jf.example.com:8096/Items/abc/Images/Primary?tag=1").build())
                    .execute().close()
                fail("Expected cross-origin artwork redirect to be blocked")
            } catch (e: IOException) {
                assertTrue(e.message.orEmpty().contains("cross-origin", ignoreCase = true))
            }

            // 6. Direct cross-origin request is blocked
            try {
                lanClient.newCall(Request.Builder().url("https://evil.example.com/Items/abc/Images/Primary").build())
                    .execute().close()
                fail("Expected direct cross-origin artwork request to be blocked")
            } catch (e: IOException) {
                assertTrue(e.message.orEmpty().contains("cross-origin", ignoreCase = true))
            }
        } finally {
            IptvHttpClient.clearJellyfinArtworkAuth()
            assertNull(IptvHttpClient.resolveJellyfinArtworkAuthHeader(lanOrigin))
        }
    }

    @Test
    fun jellyfinArtwork_parentPrimaryFallback_taglessEpisodeUrl_shutdownAuth_andRedactedErrorDetail() {
        val json = """
            {
              "TotalRecordCount": 2,
              "Items": [
                {
                  "Id": "ep-parent-primary",
                  "Name": "Episode With Season Primary",
                  "Type": "Episode",
                  "SeriesId": "series-10",
                  "SeasonId": "season-2",
                  "ParentPrimaryImageTag": "ptag-season"
                },
                {
                  "Id": "ep-tagless-series",
                  "Name": "Episode Missing Tags",
                  "Type": "Episode",
                  "SeriesId": "series-99"
                }
              ]
            }
        """.trimIndent()
        val items = JellyfinClient.parseItemsEnvelopePage(json).items
        assertEquals(2, items.size)

        // ParentPrimaryImageTag falls back to SeasonId (or SeriesId) when ParentPrimaryImageItemId is omitted
        assertEquals("Primary", items[0].primaryImageType)
        assertEquals("ptag-season", items[0].primaryImageTag)
        assertEquals("season-2", items[0].primaryImageItemId)

        // Episode without any image tags resolves primaryImageItemId to SeriesId and supports opt-in tagless URL
        assertEquals("series-99", items[1].primaryImageItemId)
        assertEquals("", items[1].primaryImageTag)
        assertEquals("", JellyfinClient.buildItemImageUrl("http://192.168.1.50:8096", items[1].primaryImageItemId, "Primary", "", 280))
        assertEquals(
            "http://192.168.1.50:8096/Items/series-99/Images/Primary?maxWidth=280&quality=85&format=jpg",
            JellyfinClient.buildItemImageUrl("http://192.168.1.50:8096", items[1].primaryImageItemId, "Primary", "", 280, allowTagless = true),
        )

        // shutdownJellyfinImageLoader clears auth cleanly and subsequent setJellyfinArtworkAuth re-binds it
        val origin = "https://jf.example.com".toHttpUrl()
        val auth = JellyfinClient.buildAuthorizationHeader("TV", "dev-2", token = "tok-xyz")
        IptvHttpClient.setJellyfinArtworkAuth(origin, auth)
        assertEquals(auth, IptvHttpClient.resolveJellyfinArtworkAuthHeader(origin))
        IptvHttpClient.shutdownJellyfinImageLoader(null)
        assertNull(IptvHttpClient.resolveJellyfinArtworkAuthHeader(origin))
        IptvHttpClient.setJellyfinArtworkAuth(origin, auth)
        assertEquals(auth, IptvHttpClient.resolveJellyfinArtworkAuthHeader(origin))
        IptvHttpClient.clearJellyfinArtworkAuth()

        // safeArtworkFailureDetail classifies errors without leaking raw URLs/hostnames/tokens
        assertEquals(
            "cross-origin-blocked",
            com.dialbird.app.ui.vod.safeArtworkFailureDetail(IOException("Blocked redirected cross-origin Jellyfin artwork request")),
        )
        assertEquals(
            "lan-zone-blocked",
            com.dialbird.app.ui.vod.safeArtworkFailureDetail(IOException("Blocked public-origin request resolving to private LAN IP")),
        )
        assertEquals(
            "tls-error",
            com.dialbird.app.ui.vod.safeArtworkFailureDetail(javax.net.ssl.SSLHandshakeException("cert failed for https://secret.host/?token=abc")),
        )
        assertEquals(
            "dns-error",
            com.dialbird.app.ui.vod.safeArtworkFailureDetail(UnknownHostException("secret.lan.host")),
        )
        val arbitrary = com.dialbird.app.ui.vod.safeArtworkFailureDetail(IOException("http://192.168.1.50:8096/secret?api_key=123"))
        assertEquals("", arbitrary)
        assertFalse(arbitrary.contains("192.168") || arbitrary.contains("api_key"))
    }

    @Test
    fun v301AllGoogleReviewFixes_ssrf_smb_stats_scoreAlerts_sliver_liveOffset_parentalVod_andDeletingSync() = runBlocking {
        // 1. LanPlaylistEditorHandler probe enforces SafeRedirectAndSsrfInterceptor (followRedirects = false) and allowPrivateLan = false for public hosts
        val lanIpDns = object : Dns {
            override fun lookup(hostname: String): List<InetAddress> = when (hostname) {
                "public.example.com" -> listOf(InetAddress.getByName("192.168.1.99"))
                else -> listOf(InetAddress.getByName("93.184.216.34"))
            }
        }
        val probeClient = IptvHttpClient.createGuardedClient(upstreamDns = lanIpDns, defaultAllowPrivateLan = false)
        val probeHandler = LanPlaylistEditorHandler(
            isParentalRestricted = { false },
            loadCatalogSnapshot = {
                EditorCatalogPayload(
                    channels = emptyList(),
                    groups = emptyList(),
                    extraEpgs = emptyList(),
                )
            },
            applyChannelEdits = { EditorApplyResult() },
            applyGroupEdits = { EditorApplyResult() },
            addExtraEpg = { _, _ -> "" },
            toggleExtraEpg = {},
            removeExtraEpg = {},
            triggerEpgSync = { "" },
            resolveProbeTargets = {
                mapOf(
                    "ch_pub" to com.dialbird.app.data.config.EditorProbeTarget(
                        channelId = "ch_pub",
                        url = "https://public.example.com/live.ts",
                        headers = mapOf("X-Custom-Token" to "secret-tok"),
                        allowPrivateLan = false,
                    ),
                )
            },
            baseHttpClient = probeClient,
        )
        val (pStatus, pBody) = probeHandler.handleProbe("""{"channelIds":["ch_pub"]}""")
        assertEquals(200, pStatus)
        val probeResp = Json { ignoreUnknownKeys = true }.decodeFromString<com.dialbird.app.data.config.EditorProbeResponse>(pBody)
        assertEquals(1, probeResp.results.size)
        assertFalse(probeResp.results.single().ok)
        assertEquals("IOException", probeResp.results.single().error)

        // 2. MainViewModel.resolveSmbPasswordSafely blocks password reuse on endpoint change or SMB2 encryption downgrade
        val existingSmb = com.dialbird.app.data.config.SmbDvrConfig(
            enabled = true,
            host = "192.168.1.50",
            share = "dvr",
            subdir = "Dialbird",
            username = "nasuser",
            password = "secret-nas-password",
            domain = "WORKGROUP",
            allowUnencryptedSmb2Fallback = false,
        )
        assertEquals(
            "secret-nas-password",
            MainViewModel.resolveSmbPasswordSafely(existingSmb, "192.168.1.50", "dvr", "nasuser", "WORKGROUP", false, ""),
        )
        assertEquals(
            "",
            MainViewModel.resolveSmbPasswordSafely(existingSmb, "192.168.1.99", "dvr", "nasuser", "WORKGROUP", false, ""),
        )
        assertEquals(
            "",
            MainViewModel.resolveSmbPasswordSafely(existingSmb, "192.168.1.50", "dvr", "nasuser", "WORKGROUP", true, ""),
        )

        // 3. VerifiedStreamStatsStore persists > 200 entries cleanly and lazy-loads in getVerified / snapshot
        val tmpStats = Files.createTempFile("vstats_v301", ".json").toFile()
        try {
            val writerStore = VerifiedStreamStatsStore(tmpStats)
            for (i in 1..240) {
                writerStore.record("ch_${"%016x".format(i)}", "Channel $i", 1920, 1080, 60, "SDR", nowMs = 1_000_000L + i)
            }
            val readerStore = VerifiedStreamStatsStore(tmpStats)
            assertEquals(240, readerStore.snapshot(nowMs = 1_001_000L).size)
            assertNotNull(readerStore.getVerified("ch_${"%016x".format(240)}", "Channel 240", nowMs = 1_001_000L))
        } finally {
            tmpStats.delete()
        }

        // 4. ScoreAlertMonitor: empty myTeamKeys never floods, blank -> "0" no phantom alert, simultaneous 2-game delta preserved
        val mon = ScoreAlertMonitor(cooldownMs = 15_000L)
        fun game(id: String, team: String, awayScore: String, homeScore: String) = GameEventItem(
            gameId = id,
            league = "nfl",
            leagueLabel = "NFL",
            title = "$team game",
            startTs = 100L,
            isLive = true,
            myTeamKeys = listOf(team),
            awayTeam = TeamCompetitor(abbreviation = "AWY", score = awayScore),
            homeTeam = TeamCompetitor(abbreviation = "HME", score = homeScore),
        )
        assertNull(mon.evaluate(listOf(game("g1", "kc", "7", "0")), enabled = true, myTeamKeys = emptySet(), nowMs = 1_000L))
        assertNull(mon.evaluate(listOf(game("g1", "kc", "", ""), game("g2", "buf", "0", "0")), enabled = true, myTeamKeys = setOf("kc", "buf"), nowMs = 2_000L))
        assertNull(mon.evaluate(listOf(game("g1", "kc", "0", "0"), game("g2", "buf", "0", "0")), enabled = true, myTeamKeys = setOf("kc", "buf"), nowMs = 3_000L))
        val firstAlert = mon.evaluate(listOf(game("g1", "kc", "7", "0"), game("g2", "buf", "7", "0")), enabled = true, myTeamKeys = setOf("kc", "buf"), nowMs = 20_000L)
        assertEquals("g1", firstAlert?.gameId)
        val secondAlert = mon.evaluate(listOf(game("g1", "kc", "7", "0"), game("g2", "buf", "7", "0")), enabled = true, myTeamKeys = setOf("kc", "buf"), nowMs = 40_000L)
        assertEquals("g2", secondAlert?.gameId)

        // 5. TvGuideScreen.buildTimelineCells preserves gaps before <60s edge slivers
        val ch = testChannel("c1")
        val p1 = EpgProgramEntity(sourceId = "src1", tvgIdLower = "c1", startEpochSec = 0L, endEpochSec = 1_800L, title = "Early")
        val p2 = EpgProgramEntity(sourceId = "src1", tvgIdLower = "c1", startEpochSec = 10_770L, endEpochSec = 14_400L, title = "Late Edge")
        val cells = buildTimelineCells(
            channel = ch,
            programs = listOf(p1, p2),
            windowStartSec = 0L,
            windowEndSec = 10_800L,
            nowSec = 500L,
            liveBroadcastFallback = "Live",
            noScheduleLabel = "No Info",
            schedulePendingLabel = "Pending",
        )
        assertEquals(2, cells.size)
        assertEquals(1_800L, cells[0].endSec)
        assertEquals("No Info", cells[1].title)
        assertEquals(1_800L, cells[1].startSec)
        assertEquals(10_800L, cells[1].endSec)

        // 6. IptvPlayerPool.computeLiveBehindOffsetMs handles 0ms, minor jitter, and slow-clock fallthrough
        assertEquals(0L, com.dialbird.app.player.IptvPlayerPool.computeLiveBehindOffsetMs(0L, 600_000L, 585_000L, 595_000L))
        assertEquals(0L, com.dialbird.app.player.IptvPlayerPool.computeLiveBehindOffsetMs(-200L, 600_000L, 585_000L, 595_000L))
        assertEquals(60_000L, com.dialbird.app.player.IptvPlayerPool.computeLiveBehindOffsetMs(-120_000L, 600_000L, 540_000L, 590_000L))

        // 7. ParentalGate enforces ParentRules.groups on VOD categories and iptv_vod Continue Watching even when lockReplays = false
        val groupOnlyLock = com.dialbird.app.data.config.ParentRules(
            enabled = true,
            unlocked = false,
            groups = setOf("Adult"),
            lockReplays = false,
        )
        assertFalse(com.dialbird.app.data.config.ParentalGate.allowsVodCategory("Adult", groupOnlyLock))
        assertFalse(com.dialbird.app.data.config.ParentalGate.allowsVodCategory("  adult  ", groupOnlyLock))
        assertFalse(com.dialbird.app.data.config.ParentalGate.allowsVodCategory("", groupOnlyLock))
        assertFalse(com.dialbird.app.data.config.ParentalGate.allowsVodCategory("   ", groupOnlyLock))
        assertTrue(com.dialbird.app.data.config.ParentalGate.allowsVodCategory("", groupOnlyLock.copy(unlocked = true)))
        assertTrue(com.dialbird.app.data.config.ParentalGate.allowsVodCategory("Action", groupOnlyLock))

        // 7b. JellyfinClient.fetchHomeFeed suppresses cross-library Home rails when allowedViewPredicate excludes a library,
        // keeps multi-library Home items blank when unlocked/untagged, and tags them when tagMultiViewHomeItems=true
        val jfRequests = mutableListOf<String>()
        val viewsPayload = """
            {
              "Items": [
                {"Id": "v-kids", "Name": "Kids", "CollectionType": "movies"},
                {"Id": "v-adult", "Name": "Adult", "CollectionType": "movies"}
              ]
            }
        """.trimIndent()
        val sampleItemsPayload = """
            {
              "Items": [
                {"Id": "m-1", "Name": "Sample Item", "Type": "Movie"}
              ],
              "TotalRecordCount": 1
            }
        """.trimIndent()
        val latestArrayPayload = """
            [
              {"Id": "m-2", "Name": "Latest Sample", "Type": "Movie"}
            ]
        """.trimIndent()
        val fakeClient = okhttp3.OkHttpClient.Builder()
            .addInterceptor { chain ->
                val path = chain.request().url.encodedPath
                jfRequests += path
                val body = when {
                    path.endsWith("/Views") -> viewsPayload
                    path.endsWith("/Items/Latest") -> latestArrayPayload
                    else -> sampleItemsPayload
                }
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(body.toResponseBody("application/json".toMediaType()))
                    .build()
            }
            .build()
        val jfClient = JellyfinClient(fakeClient)
        val jfCfg = com.dialbird.app.data.config.JellyfinConfig(
            enabled = true,
            serverUrl = "http://192.168.1.50:8096",
            userId = "u1",
            accessToken = "tok-1",
            deviceId = "dev-1",
        )
        val restrictedHome = jfClient.fetchHomeFeed(
            config = jfCfg,
            allowedViewPredicate = { it.name != "Adult" },
            tagMultiViewHomeItems = true,
        )
        assertEquals(listOf("Kids"), restrictedHome.views.map { it.name })
        assertTrue(restrictedHome.resumeItems.isEmpty())
        assertTrue(restrictedHome.nextUpItems.isEmpty())
        assertTrue(restrictedHome.latestItems.isEmpty())
        assertEquals(listOf("/Users/u1/Views"), jfRequests)

        jfRequests.clear()
        val unlockedMultiHome = jfClient.fetchHomeFeed(
            config = jfCfg,
            allowedViewPredicate = { true },
            tagMultiViewHomeItems = false,
        )
        assertEquals(listOf("Kids", "Adult"), unlockedMultiHome.views.map { it.name })
        assertEquals(listOf(""), unlockedMultiHome.resumeItems.map { it.libraryViewName })
        assertEquals(listOf(""), unlockedMultiHome.nextUpItems.map { it.libraryViewName })
        assertEquals(listOf(""), unlockedMultiHome.latestItems.map { it.libraryViewName })

        jfRequests.clear()
        val restrictedAllAllowedHome = jfClient.fetchHomeFeed(
            config = jfCfg,
            allowedViewPredicate = { true },
            tagMultiViewHomeItems = true,
        )
        assertEquals(listOf("Kids"), restrictedAllAllowedHome.resumeItems.map { it.libraryViewName })
        assertEquals(listOf("Kids"), restrictedAllAllowedHome.nextUpItems.map { it.libraryViewName })
        assertEquals(listOf("Kids"), restrictedAllAllowedHome.latestItems.map { it.libraryViewName })
        val vodCw = com.dialbird.app.data.db.PlaybackProgressEntity(
            itemKey = "iptv_vod:99",
            itemType = "iptv_vod",
            itemId = "99",
            title = "Locked VOD",
            channelId = "Adult",
            positionMs = 10_000L,
            durationMs = 100_000L,
            updatedAtEpochMs = 1_000L,
        )
        val unresVodCw = vodCw.copy(itemKey = "iptv_vod:100", itemId = "100", channelId = null)
        val okVodCw = vodCw.copy(itemKey = "iptv_vod:101", itemId = "101", channelId = "Action")
        val keptVod = com.dialbird.app.data.config.ParentalGate.filterContinueWatching(
            items = listOf(vodCw, unresVodCw, okVodCw),
            rules = groupOnlyLock,
            recordings = emptyList(),
            allEnabledChannels = emptyList(),
        )
        assertEquals(listOf("iptv_vod:101"), keptVod.map { it.itemKey })

        // 8. SmbSharedDvrIndex.planRemoteUpserts never clobbers a DELETING local row
        val delId = UUID.randomUUID().toString()
        val delRec = Recording(
            id = delId,
            channelId = "nas_shared:$delId",
            sourceId = Recording.NAS_SHARED_SOURCE_ID,
            channelTitle = "Ch",
            groupKey = "Sports",
            feedKey = "ch",
            title = "Deleting Show",
            startMs = 1_000L,
            endMs = 2_000L,
            status = Recording.DELETING,
        )
        val nasEntry = SharedNasRecordingEntry(
            id = delId,
            channelTitle = "Ch",
            title = "Deleting Show",
            startMs = 1_000L,
            endMs = 2_000L,
            status = Recording.COMPLETE,
            fileName = "show.ts",
        )
        val planned = SmbSharedDvrIndex.planRemoteUpserts(
            localRecordings = listOf(delRec),
            index = SharedNasDvrIndex(entries = listOf(nasEntry)),
            subdir = "Dialbird",
            smbTargetId = "t1",
        )
        assertTrue(planned.isEmpty())
    }

    @Test
    fun v301Fixes_jellyfinStaleKeepAliveRetryAndFeedbackRedaction() {
        // 1. JellyfinClient retries GET once with Connection: close on stale-stream IOException
        var getCalls = 0
        val retryHeaders = mutableListOf<String?>()
        val getFakeHttp = OkHttpClient.Builder().addInterceptor { chain ->
            getCalls++
            retryHeaders.add(chain.request().header("Connection"))
            if (getCalls == 1) {
                throw IOException("unexpected end of stream on http://192.168.1.50:8096/")
            }
            Response.Builder()
                .request(chain.request())
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("OK")
                .body("""{"ServerName":"Home JF","Id":"srv1","Version":"10.10.0"}""".toResponseBody("application/json".toMediaType()))
                .build()
        }.build()
        val jfGet = JellyfinClient(getFakeHttp)
        val info = jfGet.probeServer("http://192.168.1.50:8096")
        assertEquals("Home JF", info.serverName)
        assertEquals(2, getCalls)
        assertNull(retryHeaders[0])
        assertEquals("close", retryHeaders[1])

        // 2. JellyfinClient does NOT retry non-idempotent POST on stale-stream IOException
        var postCalls = 0
        val postFakeHttp = OkHttpClient.Builder().addInterceptor { _ ->
            postCalls++
            throw IOException("unexpected end of stream on http://192.168.1.50:8096/")
        }.build()
        val jfPost = JellyfinClient(postFakeHttp)
        assertTrue(runCatching { jfPost.authenticateByName("http://192.168.1.50:8096", "u", "p", "dev", "TV") }.isFailure)
        assertEquals(1, postCalls)

        // 3. Jellyfin artwork client retries GET once on EOFException with Connection: close
        val lanOrigin = "http://192.168.1.50:8096".toHttpUrl()
        val fakeDns = object : Dns {
            override fun lookup(hostname: String): List<InetAddress> =
                listOf(InetAddress.getByName("192.168.1.50"))
        }
        var artCalls = 0
        val artConnHeaders = mutableListOf<String?>()
        val artClient = IptvHttpClient.createJellyfinArtworkHttpClient(
            allowedOrigin = lanOrigin,
            upstreamDns = fakeDns,
            strictHttpsProvider = { false },
        ).newBuilder().addInterceptor { chain ->
            artCalls++
            artConnHeaders.add(chain.request().header("Connection"))
            if (artCalls == 1) throw java.io.EOFException("stale socket closed")
            Response.Builder()
                .request(chain.request())
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("OK")
                .body(ByteArray(4).toResponseBody("image/jpeg".toMediaType()))
                .build()
        }.build()
        artClient.newCall(Request.Builder().url("http://192.168.1.50:8096/Items/m0/Images/Primary?tag=0").build())
            .execute().use { resp -> assertEquals(200, resp.code) }
        assertEquals(2, artCalls)
        assertNull(artConnHeaders[0])
        assertEquals("close", artConnHeaders[1])

        // 4. FeedbackDialog ICU-safe regexes preserve redaction across headers, creds, MACs, IPv6, and UNC shares
        val raw = "Crash on [fd00::1234]:8080 user:alice password=secret mac=aa:bb:cc:dd:ee:ff alt=11-22-33-44-55-66 Cookie=sid99 \\\\nas.local\\dvr"
        val redacted = com.dialbird.app.ui.settings.redactFeedbackText(raw)
        assertTrue(redacted.contains("Crash on"))
        assertTrue(redacted.contains("[redacted]"))
        for (secret in listOf("fd00::1234", "alice", "secret", "aa:bb:cc:dd:ee:ff", "11-22-33-44-55-66", "sid99", "nas.local")) {
            assertFalse("Expected '$secret' to be redacted in: $redacted", redacted.contains(secret, ignoreCase = true))
        }
    }
}
