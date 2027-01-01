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
import com.dialbird.app.data.ingest.AndroidArtworkLoaders
import com.dialbird.app.data.ingest.CredentialTransportException
import com.dialbird.app.data.ingest.IptvHttpClient
import com.dialbird.app.data.ingest.NonImageArtworkResponseException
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
import com.dialbird.app.tvhome.TvHomeLiveExpiryPolicy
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
import okhttp3.internal.http2.ConnectionShutdownException
import okhttp3.internal.http2.ErrorCode
import okhttp3.internal.http2.StreamResetException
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

    private val json = Json { ignoreUnknownKeys = true }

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
        val cfg = json.decodeFromString<TeamLeagueConfig>(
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

        // P1-SEC-01: unexpanded literal and percent-encoded placeholders are detected
        assertTrue(StreamUrlResolver.containsCredentialPlaceholder("http://example.com/${StreamUrlResolver.PLACEHOLDER_TOKEN}/1.ts"))
        assertTrue(StreamUrlResolver.containsCredentialPlaceholder("http://example.com/%7BM3U_TOKEN%7D/1.ts"))
        assertFalse(StreamUrlResolver.containsCredentialPlaceholder("http://example.com/live/1.ts"))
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
        assertEquals(10_000_000L, policy.backBufferDurationUs)

        // P2-PLAY-14: FailoverCircuitBreaker trips GIVE_UP on consecutive failures, clears via resetChannelFailures, and holds on max hops
        val streakBreaker = FailoverCircuitBreaker(maxHopsPerWindow = 10, maxConsecutiveFailuresPerUrl = 2)
        val liveUrl = "http://example.com/live.ts?token=abc"
        var t = 10_000L
        assertEquals(
            com.dialbird.app.player.PlaybackEventDisposition.FAILOVER_NEXT_FEED_WITH_BACKOFF,
            streakBreaker.classifyPlaybackEndingOrError(streamUrl = liveUrl, nowMs = t++).first,
        )
        assertEquals(
            com.dialbird.app.player.PlaybackEventDisposition.GIVE_UP_CHANNEL_UNAVAILABLE,
            streakBreaker.classifyPlaybackEndingOrError(streamUrl = liveUrl, nowMs = t++).first,
        )
        streakBreaker.resetChannelFailures(liveUrl)
        assertEquals(
            com.dialbird.app.player.PlaybackEventDisposition.FAILOVER_NEXT_FEED_WITH_BACKOFF,
            streakBreaker.classifyPlaybackEndingOrError(streamUrl = liveUrl, nowMs = t++).first,
        )

        val hopBreaker = FailoverCircuitBreaker(maxHopsPerWindow = 3, maxConsecutiveFailuresPerUrl = 5)
        repeat(3) {
            val (disp, _) = hopBreaker.classifyPlaybackEndingOrError(streamUrl = "http://example.com/hop$it.ts", nowMs = t++)
            assertEquals(com.dialbird.app.player.PlaybackEventDisposition.FAILOVER_NEXT_FEED_WITH_BACKOFF, disp)
        }
        assertEquals(
            com.dialbird.app.player.PlaybackEventDisposition.CIRCUIT_OPEN_HOLD_CURRENT,
            hopBreaker.classifyPlaybackEndingOrError(streamUrl = liveUrl, nowMs = t++).first,
        )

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
        val (lockedStatus, lockedCatalog, _) = handler.loadCatalogForStreaming()
        assertEquals(403, lockedStatus)
        assertNull(lockedCatalog)
        assertEquals(403, handler.handlePatchChannels("""{"patches":[]}""").first)
        assertEquals(403, handler.handlePatchGroups("""{"patches":[]}""").first)
        assertEquals(403, handler.handleEpgAction("""{"action":"sync"}""").first)
        assertEquals(403, handler.handleProbe("""{"channelIds":["c1"]}""").first)
        assertEquals(403, handler.handleCancelProbe().first)

        // The store integration test verifies catalog sanitization against seeded URLs.
        restricted = false
        val (catStatus, catalog, _) = handler.loadCatalogForStreaming()
        assertEquals(200, catStatus)
        assertEquals("ESPN HD", catalog?.channels?.single()?.title)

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
        val expired = TvHomeLiveExpiryPolicy.expiredIds(expiries, nowMs = 5_000L)
        assertEquals(setOf("game:expired1", "game:boundary"), expired)

        val parsedPlex = TvHomeChannelPublisher.parseDeepLinkParts(
            scheme = TvHomeChannelPublisher.DEEP_LINK_SCHEME,
            authority = TvHomeChannelPublisher.HOST_PLEX,
            pathSegments = listOf("mach-1", "555"),
        )
        assertEquals(TvHomeChannelPublisher.DeepLinkTarget.Plex("mach-1", "555"), parsedPlex)
        val parsedSingleSeg = TvHomeChannelPublisher.parseDeepLinkParts(
            scheme = TvHomeChannelPublisher.DEEP_LINK_SCHEME,
            authority = TvHomeChannelPublisher.HOST_PLEX,
            pathSegments = listOf("555"),
        )
        assertEquals(TvHomeChannelPublisher.DeepLinkTarget.Plex("", "555"), parsedSingleSeg)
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
            assertEquals("1440p \u2713", VerifiedStreamStatsStore.formatBadge(
                stat.copy(width = 2560, height = 1440, fps = 30, hdrFormat = "SDR")))
            assertEquals("8K60 \u2713", VerifiedStreamStatsStore.formatBadge(
                stat.copy(width = 7680, height = 4320, hdrFormat = "SDR")))
            assertTrue(statsFile.length() < 25 * 1024L)

            // Entries keep the title they were measured under; the same reading after a rename replaces it.
            assertEquals("ESPN 4K".hashCode(), store.snapshot(nowMs = 10_000L)["ch_4k"]?.titleHash)
            assertFalse(store.record("ch_4k", "ESPN 4K", 3840, 2160, 60, "Dolby Vision", nowMs = 10_000L))
            assertTrue(store.record("ch_4k", "Renamed Channel", 3840, 2160, 60, "Dolby Vision", nowMs = 10_000L))
            assertEquals("Renamed Channel".hashCode(), store.snapshot(nowMs = 10_000L)["ch_4k"]?.titleHash)
            assertNull(store.snapshot(nowMs = 10_001L + VerifiedStreamStatsStore.MAX_AGE_MS)["ch_4k"])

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
        val copyHealthy = testChannel("ch_copy", sourceId = "srcB", title = "US: ESPN (Backup 1)", canonicalKey = "")
        val copy4kVerified = testChannel("ch_copy_4k", sourceId = "srcB", title = "ESPN HEVC", canonicalKey = "")
        val verifiedMap = mapOf(
            "ch_copy_4k" to VerifiedStreamStats(3840, 2160, 60, "HDR10", "ESPN HEVC".hashCode(), 10_000L),
        )
        val ranked = SmartChannelMapper.selectFailoverPeers(
            target = target,
            candidates = listOf(deadPeer, copyHealthy, copy4kVerified, testChannel("cross_country", sourceId = "srcB", title = "UK: ESPN (Backup 1)", canonicalKey = "")),
            sourcesById = mapOf("srcA" to srcA, "srcB" to srcB),
            limit = 4,
            healthTiers = mapOf("ch_dead" to (2 to 3)),
            verifiedStats = verifiedMap,
        )
        assertEquals("ch_copy_4k", ranked.first().channelId)
        assertTrue(ranked.any { it.channelId == "ch_copy" })
        assertFalse(ranked.any { it.channelId == "cross_country" })

        // A reading taken under the channel's current title lifts it; one from before a rename is ignored.
        fun firstPeerWhenMeasuredAs(title: String) = SmartChannelMapper.selectFailoverPeers(
            target = target,
            candidates = listOf(copyHealthy, copy4kVerified),
            sourcesById = mapOf("srcA" to srcA, "srcB" to srcB),
            verifiedStats = mapOf("ch_copy" to VerifiedStreamStats(3840, 2160, 60, "HDR10", title.hashCode(), 10_000L)),
        ).first().channelId
        assertEquals("ch_copy", firstPeerWhenMeasuredAs(copyHealthy.title))
        assertEquals("ch_copy_4k", firstPeerWhenMeasuredAs("Old Name"))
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
        assertTrue(IptvHttpClient.COIL_ACCEPT_HEADER.contains("image/png", ignoreCase = true))
        assertTrue(IptvHttpClient.COIL_ACCEPT_HEADER.indexOf("image/jpeg") < IptvHttpClient.COIL_ACCEPT_HEADER.indexOf("image/webp"))

        val httpOrigin = "http://jf.example.com".toHttpUrl()
        val httpsUpgraded = "https://jf.example.com/Items/123/Images/Primary".toHttpUrl()
        assertTrue(IptvHttpClient.isAllowedJellyfinArtworkUrl(httpsUpgraded, httpOrigin))
        assertFalse(IptvHttpClient.isTrustedJellyfinAuthOrigin(httpsUpgraded, httpOrigin))

        val httpCustomPortOrigin = "http://jf.example.com:8096".toHttpUrl()
        val httpsCustomPort = "https://jf.example.com:8096/Items/123/Images/Primary".toHttpUrl()
        assertTrue(IptvHttpClient.isAllowedJellyfinArtworkUrl(httpsCustomPort, httpCustomPortOrigin))
        assertTrue(IptvHttpClient.isAllowedJellyfinArtworkUrl("https://jf.example.com/Items/123/Images/Primary".toHttpUrl(), httpCustomPortOrigin))
        assertTrue(IptvHttpClient.isAllowedJellyfinArtworkUrl("https://jf.example.com:8443/Items/123/Images/Primary".toHttpUrl(), httpCustomPortOrigin))
        assertFalse(IptvHttpClient.isTrustedJellyfinAuthOrigin("https://jf.example.com:8443/Items/123/Images/Primary".toHttpUrl(), httpCustomPortOrigin))

        // Public CDN cross-host redirects are allowed WITHOUT auth; private LAN cross-host pivots stay blocked
        val publicCdn = "https://cdn.example.com/Items/123/Images/Primary".toHttpUrl()
        assertTrue(IptvHttpClient.isAllowedJellyfinArtworkUrl(publicCdn, httpOrigin))
        assertFalse(IptvHttpClient.isTrustedJellyfinAuthOrigin(publicCdn, httpOrigin))
        assertFalse(IptvHttpClient.isAllowedJellyfinArtworkUrl("http://192.168.1.99/Items/123/Images/Primary".toHttpUrl(), httpOrigin))
        assertFalse(IptvHttpClient.isAllowedJellyfinArtworkUrl("https://other.tail123.ts.net/Items/123/Images/Primary".toHttpUrl(), httpOrigin))

        // HTTPS -> HTTP downgrades NEVER carry auth and are blocked under strictHttps
        val downgradeHttp = "http://jf.example.com/Items/123/Images/Primary".toHttpUrl()
        val httpsOrigin = "https://jf.example.com".toHttpUrl()
        assertFalse(IptvHttpClient.isTrustedJellyfinAuthOrigin(downgradeHttp, httpsOrigin))
        assertFalse(IptvHttpClient.isAllowedJellyfinArtworkUrl(downgradeHttp, httpsOrigin, strictHttps = true))
        assertTrue(IptvHttpClient.isAllowedJellyfinArtworkUrl(downgradeHttp, httpsOrigin, strictHttps = false))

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
        // Default URLs omit format=jpg (matching jellyfin-androidtv/web); forceJpg & rawOriginal support fallback modes without tokens
        val primaryUrl = JellyfinClient.buildPrimaryImageUrl("http://192.168.1.50:8096", "movie-1", "tag1", 280)
        assertEquals("http://192.168.1.50:8096/Items/movie-1/Images/Primary?tag=tag1&maxWidth=280&quality=85", primaryUrl)
        val forcedJpgUrl = JellyfinClient.buildPrimaryImageUrl("http://192.168.1.50:8096", "movie-1", "tag1", 280, forceJpg = true)
        assertEquals("http://192.168.1.50:8096/Items/movie-1/Images/Primary?tag=tag1&maxWidth=280&quality=85&format=jpg", forcedJpgUrl)
        val rawUrl = JellyfinClient.buildPrimaryImageUrl("http://192.168.1.50:8096", "movie-1", "tag1", 280, rawOriginal = true)
        assertEquals("http://192.168.1.50:8096/Items/movie-1/Images/Primary?tag=tag1", rawUrl)
        val rawTaglessUrl = JellyfinClient.buildItemImageUrl("http://192.168.1.50:8096", "movie-1", "Primary", "", 280, allowTagless = true, rawOriginal = true)
        assertEquals("http://192.168.1.50:8096/Items/movie-1/Images/Primary", rawTaglessUrl)
        val thumbUrl = JellyfinClient.buildItemImageUrl("https://jf.example.com", "ep-1", "Thumb", "ttag", 280)
        assertEquals("https://jf.example.com/Items/ep-1/Images/Thumb?tag=ttag&maxWidth=280&quality=85", thumbUrl)
        val backdropUrl = JellyfinClient.buildItemImageUrl("https://jf.example.com", "m-2", "Backdrop/0", "btag", 280)
        assertEquals("https://jf.example.com/Items/m-2/Images/Backdrop/0?tag=btag&maxWidth=360&quality=85", backdropUrl)
        // Unsafe/path-traversal imageType clamps back to Primary; empty inputs return blank
        val traversalUrl = JellyfinClient.buildItemImageUrl("https://jf.example.com", "m-2", "../../etc/passwd", "btag", 280)
        assertTrue(traversalUrl.contains("/Images/Primary?"))
        assertEquals("", JellyfinClient.buildItemImageUrl("", "m-2", "Primary", "tag", 280))
        assertEquals("", JellyfinClient.buildItemImageUrl("https://jf.example.com", "", "Primary", "tag", 280))
        assertEquals("", JellyfinClient.buildItemImageUrl("https://jf.example.com", "m-2", "Primary", "", 280))

        // Same-host safe port artwork URLs remain allowed, but Authorization ONLY attaches to exact scheme+host+port origin
        val http8096 = "http://jf.example.com:8096".toHttpUrl()
        val https8920 = "https://jf.example.com:8920".toHttpUrl()
        assertTrue(IptvHttpClient.isAllowedJellyfinArtworkUrl("https://jf.example.com:8920/Items/1/Images/Primary".toHttpUrl(), http8096))
        assertTrue(IptvHttpClient.isAllowedJellyfinArtworkUrl("https://jf.example.com:8443/Items/1/Images/Primary".toHttpUrl(), http8096))
        assertTrue(IptvHttpClient.isAllowedJellyfinArtworkUrl("https://jf.example.com/Items/1/Images/Primary".toHttpUrl(), http8096))
        assertTrue(IptvHttpClient.isAllowedJellyfinArtworkUrl("https://jf.example.com/Items/1/Images/Primary".toHttpUrl(), https8920))
        assertTrue(IptvHttpClient.isAllowedJellyfinArtworkUrl("http://jf.example.com:80/Items/1/Images/Primary".toHttpUrl(), http8096))
        assertTrue(IptvHttpClient.isTrustedJellyfinAuthOrigin("https://jf.example.com:8920/Items/1/Images/Primary".toHttpUrl(), https8920))
        assertFalse(IptvHttpClient.isTrustedJellyfinAuthOrigin("https://jf.example.com/Items/1/Images/Primary".toHttpUrl(), https8920))
        assertFalse(IptvHttpClient.isTrustedJellyfinAuthOrigin("https://jf.example.com:8443/Items/1/Images/Primary".toHttpUrl(), https8920))
        // HTTPS -> HTTP downgrade never gets auth and is rejected under strictHttps
        assertFalse(IptvHttpClient.isTrustedJellyfinAuthOrigin("http://jf.example.com:8096/Items/1/Images/Primary".toHttpUrl(), https8920))
        assertFalse(IptvHttpClient.isAllowedJellyfinArtworkUrl("http://jf.example.com:8096/Items/1/Images/Primary".toHttpUrl(), https8920, strictHttps = true))
        assertTrue(IptvHttpClient.isAllowedJellyfinArtworkUrl("http://jf.example.com:8096/Items/1/Images/Primary".toHttpUrl(), https8920, strictHttps = false))
        // Cross-host public CDN is allowed without auth; cross-host private LAN & loopback stay blocked
        assertTrue(IptvHttpClient.isAllowedJellyfinArtworkUrl("https://other.example.com:8920/Items/1/Images/Primary".toHttpUrl(), http8096))
        assertFalse(IptvHttpClient.isTrustedJellyfinAuthOrigin("https://other.example.com:8920/Items/1/Images/Primary".toHttpUrl(), http8096))
        assertFalse(IptvHttpClient.isAllowedJellyfinArtworkUrl("http://192.168.1.1/Items/1/Images/Primary".toHttpUrl(), "http://192.168.1.50:8096".toHttpUrl()))
        assertFalse(IptvHttpClient.isAllowedJellyfinArtworkUrl("http://router.local/Items/1/Images/Primary".toHttpUrl(), "http://192.168.1.50:8096".toHttpUrl()))
        assertFalse(IptvHttpClient.isAllowedJellyfinArtworkUrl("http://127.0.0.1:8096/Items/1/Images/Primary".toHttpUrl(), http8096))

        val fallbackJson = """
            {
              "TotalRecordCount": 7,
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
                  "Id": "m-primary-flat",
                  "Name": "Flat Primary Tag",
                  "Type": "Movie",
                  "PrimaryImageTag": "flat-ptag"
                },
                {
                  "Id": "m-album-tag",
                  "Name": "Album Primary Tag",
                  "Type": "Movie",
                  "AlbumId": "alb-9",
                  "AlbumPrimaryImageTag": "alb-ptag"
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
        assertEquals(7, items.size)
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
        assertEquals("Primary", items[4].primaryImageType)
        assertEquals("flat-ptag", items[4].primaryImageTag)
        assertEquals("m-primary-flat", items[4].primaryImageItemId)
        assertEquals("Primary", items[5].primaryImageType)
        assertEquals("alb-ptag", items[5].primaryImageTag)
        assertEquals("alb-9", items[5].primaryImageItemId)
        assertEquals("", items[6].primaryImageTag)
    }

    @Test
    fun jellyfinArtworkHttpClient_attachesAuthSameOrigin_allowsHttps8920Redirect_andBlocksCrossOrigin() {
        val fakeDns = object : Dns {
            override fun lookup(hostname: String): List<InetAddress> = when (hostname) {
                "jf.example.com" -> listOf(InetAddress.getByName("93.184.216.34"))
                "cdn.example.com" -> listOf(InetAddress.getByName("93.184.216.35"))
                "rebind-lan.example.com" -> listOf(InetAddress.getByName("192.168.1.1"))
                "192.168.1.50" -> listOf(InetAddress.getByName("192.168.1.50"))
                "192.168.1.1" -> listOf(InetAddress.getByName("192.168.1.1"))
                else -> throw UnknownHostException(hostname)
            }
        }
        val lanOrigin = "http://192.168.1.50:8096".toHttpUrl()
        val authVal = JellyfinClient.buildAuthorizationHeader("Shield TV", "dev-1", token = "secret-jf-token")
        IptvHttpClient.setJellyfinArtworkAuth(lanOrigin, authVal)
        try {
            // 1. Same-origin LAN request pins HTTP/1.1 and attaches Authorization, Accept, User-Agent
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
            assertEquals(listOf(Protocol.HTTP_1_1), lanClient.protocols)
            lanClient.newCall(Request.Builder().url("http://192.168.1.50:8096/Items/abc/Images/Primary?tag=1").build())
                .execute().use { resp -> assertEquals(200, resp.code) }
            assertEquals(authVal, seenReq?.header("Authorization"))
            assertEquals(IptvHttpClient.COIL_ACCEPT_HEADER, seenReq?.header("Accept"))
            assertEquals(StreamUrlResolver.DEFAULT_USER_AGENT, seenReq?.header("User-Agent"))

            // 2. Strict HTTPS prevents Authorization on cleartext HTTP origin (with configured secrets initialized)
            StreamUrlResolver.updateActiveConfiguredSecrets(emptyList())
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
            strictLanClient.newCall(Request.Builder().url("http://192.168.1.50:8096/Items/abc/Images/Primary?tag=1").build())
                .execute().use { resp -> assertEquals(200, resp.code) }
            assertNull(strictSeenReq?.header("Authorization"))

            // 3. Mismatched origin never receives another origin's Authorization header
            val publicOrigin = "http://jf.example.com:8096".toHttpUrl()
            assertNull(IptvHttpClient.resolveJellyfinArtworkAuthHeader(publicOrigin))

            // 4. Same-host HTTP:8096 -> HTTPS:8920 redirect succeeds but strips Authorization on the origin change (P1 exact-origin fix)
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
                        .header("Location", "https://jf.example.com:8920/Items/abc/Images/Primary?tag=1")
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
            redirectClient.newCall(Request.Builder().url("http://jf.example.com:8096/Items/abc/Images/Primary?tag=1").build())
                .execute().use { resp -> assertEquals(200, resp.code) }
            assertEquals(2, seenHops.size)
            assertEquals(authVal, seenHops[0].header("Authorization"))
            assertEquals(8920, seenHops[1].url.port)
            assertNull(seenHops[1].header("Authorization"))

            // 5. Cross-host redirect to public CDN succeeds AND strictly strips Authorization
            val cdnHops = mutableListOf<Request>()
            val cdnRedirectClient = IptvHttpClient.createJellyfinArtworkHttpClient(
                allowedOrigin = publicOrigin,
                upstreamDns = fakeDns,
                strictHttpsProvider = { false },
            ).newBuilder().addInterceptor { chain ->
                val r = chain.request()
                cdnHops.add(r)
                if (r.url.host == "jf.example.com") {
                    Response.Builder()
                        .request(r)
                        .protocol(Protocol.HTTP_1_1)
                        .code(302)
                        .message("Found")
                        .header("Location", "https://cdn.example.com/poster.jpg")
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
            cdnRedirectClient.newCall(Request.Builder().url("http://jf.example.com:8096/Items/abc/Images/Primary?tag=1").build())
                .execute().use { resp -> assertEquals(200, resp.code) }
            assertEquals(2, cdnHops.size)
            assertEquals(authVal, cdnHops[0].header("Authorization"))
            assertEquals("cdn.example.com", cdnHops[1].url.host)
            assertNull(cdnHops[1].header("Authorization"))

            // 5b. LAN origin redirecting to another private LAN IP OR DNS-rebind host resolving to LAN IP is blocked
            IptvHttpClient.setJellyfinArtworkAuth(lanOrigin, authVal)
            for (pivotTarget in listOf("http://192.168.1.1/admin.jpg", "https://rebind-lan.example.com/admin.jpg")) {
                val lanPivotClient = IptvHttpClient.createJellyfinArtworkHttpClient(
                    allowedOrigin = lanOrigin,
                    upstreamDns = fakeDns,
                    strictHttpsProvider = { false },
                ).newBuilder().addInterceptor { chain ->
                    Response.Builder()
                        .request(chain.request())
                        .protocol(Protocol.HTTP_1_1)
                        .code(302)
                        .message("Found")
                        .header("Location", pivotTarget)
                        .body("".toResponseBody("text/plain".toMediaType()))
                        .build()
                }.build()
                try {
                    lanPivotClient.newCall(Request.Builder().url("http://192.168.1.50:8096/Items/abc/Images/Primary?tag=1").build())
                        .execute().close()
                    fail("Expected LAN artwork pivot redirect to $pivotTarget to be blocked")
                } catch (e: IOException) {
                    val msg = e.message.orEmpty()
                    assertTrue(
                        "Unexpected block reason: $msg",
                        msg.contains("cross-origin", ignoreCase = true) ||
                            msg.contains("cross-host", ignoreCase = true),
                    )
                }
            }

            // 5c. Same-host HTTPS -> HTTP downgrade strips Authorization when !strictHttps and blocks when strictHttps
            val httpsPublicOrigin = "https://jf.example.com".toHttpUrl()
            IptvHttpClient.setJellyfinArtworkAuth(httpsPublicOrigin, authVal)
            val downgradeHops = mutableListOf<Request>()
            val downgradeClient = IptvHttpClient.createJellyfinArtworkHttpClient(
                allowedOrigin = httpsPublicOrigin,
                upstreamDns = fakeDns,
                strictHttpsProvider = { false },
            ).newBuilder().addInterceptor { chain ->
                val r = chain.request()
                downgradeHops.add(r)
                if (r.url.isHttps) {
                    Response.Builder()
                        .request(r)
                        .protocol(Protocol.HTTP_1_1)
                        .code(302)
                        .message("Found")
                        .header("Location", "http://jf.example.com/Items/abc/Images/Primary?tag=1")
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
            downgradeClient.newCall(Request.Builder().url("https://jf.example.com/Items/abc/Images/Primary?tag=1").build())
                .execute().use { resp -> assertEquals(200, resp.code) }
            assertEquals(2, downgradeHops.size)
            assertEquals(authVal, downgradeHops[0].header("Authorization"))
            assertNull(downgradeHops[1].header("Authorization"))

            val strictDowngradeClient = IptvHttpClient.createJellyfinArtworkHttpClient(
                allowedOrigin = httpsPublicOrigin,
                upstreamDns = fakeDns,
                strictHttpsProvider = { true },
            ).newBuilder().addInterceptor { chain ->
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(302)
                    .message("Found")
                    .header("Location", "http://jf.example.com/Items/abc/Images/Primary?tag=1")
                    .body("".toResponseBody("text/plain".toMediaType()))
                    .build()
            }.build()
            try {
                strictDowngradeClient.newCall(Request.Builder().url("https://jf.example.com/Items/abc/Images/Primary?tag=1").build())
                    .execute().close()
                fail("Expected strict HTTPS downgrade artwork redirect to be blocked")
            } catch (e: IOException) {
                assertTrue(
                    "Expected strict HTTPS downgrade block (CredentialTransportException or cross-origin), got: $e",
                    e is CredentialTransportException ||
                        e.message.orEmpty().contains("cross-origin", ignoreCase = true),
                )
            }

            // 6. Direct cross-origin request is still blocked
            try {
                lanClient.newCall(Request.Builder().url("https://cdn.example.com/Items/abc/Images/Primary").build())
                    .execute().close()
                fail("Expected direct cross-origin artwork request to be blocked")
            } catch (e: IOException) {
                assertTrue(e.message.orEmpty().contains("cross-origin", ignoreCase = true))
            }
        } finally {
            IptvHttpClient.clearJellyfinArtworkAuth()
            StreamUrlResolver.resetConfiguredSecretsForTest()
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
            "http://192.168.1.50:8096/Items/series-99/Images/Primary?maxWidth=280&quality=85",
            JellyfinClient.buildItemImageUrl("http://192.168.1.50:8096", items[1].primaryImageItemId, "Primary", "", 280, allowTagless = true),
        )
        assertEquals(
            "http://192.168.1.50:8096/Items/series-99/Images/Primary?maxWidth=280&quality=85&format=jpg",
            JellyfinClient.buildItemImageUrl("http://192.168.1.50:8096", items[1].primaryImageItemId, "Primary", "", 280, allowTagless = true, forceJpg = true),
        )
        assertEquals(
            "http://192.168.1.50:8096/Items/series-99/Images/Primary",
            JellyfinClient.buildItemImageUrl("http://192.168.1.50:8096", items[1].primaryImageItemId, "Primary", "", 280, allowTagless = true, rawOriginal = true),
        )

        // shutdownJellyfinImageLoader clears auth cleanly and subsequent setJellyfinArtworkAuth re-binds it
        val origin = "https://jf.example.com".toHttpUrl()
        val auth = JellyfinClient.buildAuthorizationHeader("TV", "dev-2", token = "tok-xyz")
        try {
            IptvHttpClient.setJellyfinArtworkAuth(origin, auth)
            assertEquals(auth, IptvHttpClient.resolveJellyfinArtworkAuthHeader(origin))
            AndroidArtworkLoaders.shutdownJellyfinImageLoader(null)
            assertNull(IptvHttpClient.resolveJellyfinArtworkAuthHeader(origin))
            IptvHttpClient.setJellyfinArtworkAuth(origin, auth)
            assertEquals(auth, IptvHttpClient.resolveJellyfinArtworkAuthHeader(origin))
        } finally {
            IptvHttpClient.clearJellyfinArtworkAuth()
        }

        // classifyArtworkFailure classifies errors without leaking raw URLs/hostnames/tokens
        assertEquals(
            "cross-origin-blocked",
            com.dialbird.app.ui.vod.classifyArtworkFailure(IOException("Blocked redirected cross-origin Jellyfin artwork request")),
        )
        assertEquals(
            "lan-zone-blocked",
            com.dialbird.app.ui.vod.classifyArtworkFailure(IOException("Blocked public-origin request resolving to private LAN IP")),
        )
        assertEquals(
            "tls-error",
            com.dialbird.app.ui.vod.classifyArtworkFailure(javax.net.ssl.SSLHandshakeException("cert failed for https://secret.host/?token=abc")),
        )
        assertEquals(
            "dns-error",
            com.dialbird.app.ui.vod.classifyArtworkFailure(UnknownHostException("secret.lan.host")),
        )
        assertEquals(
            "non-image (text/html)",
            com.dialbird.app.ui.vod.classifyArtworkFailure(NonImageArtworkResponseException("text/html")),
        )
        assertEquals(
            "non-image (empty)",
            com.dialbird.app.ui.vod.classifyArtworkFailure(NonImageArtworkResponseException("empty")),
        )
        assertEquals(
            "http2-reset",
            com.dialbird.app.ui.vod.classifyArtworkFailure(StreamResetException(ErrorCode.CANCEL)),
        )
        // The exact label also proves that no part of the URL leaks.
        assertEquals(
            "load-error",
            com.dialbird.app.ui.vod.classifyArtworkFailure(IOException("http://192.168.1.50:8096/secret?api_key=123")),
        )
    }

    @Test
    fun v301_lanEditorProbe_enforcesSsrfGuardWhenAPublicHostResolvesToTheLan() = runBlocking<Unit> {
        // 1. LanPlaylistEditorHandler probe enforces SafeRedirectAndSsrfInterceptor (followRedirects = false) and allowPrivateLan = false for public hosts
        val lanIpDns = object : Dns {
            override fun lookup(hostname: String): List<InetAddress> = when (hostname) {
                "public.example.com" -> listOf(InetAddress.getByName("192.168.1.99"))
                else -> listOf(InetAddress.getByName("93.184.216.34"))
            }
        }
        val networkAttempted = java.util.concurrent.atomic.AtomicBoolean(false)
        val probeClient = IptvHttpClient.createGuardedClient(upstreamDns = lanIpDns, defaultAllowPrivateLan = false)
            .newBuilder()
            .addInterceptor { _ ->
                networkAttempted.set(true)
                fail("SSRF guard must reject private LAN resolution before any network hop executes")
                error("unreachable")
            }
            .build()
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
        val probeResp = json.decodeFromString<com.dialbird.app.data.config.EditorProbeResponse>(pBody)
        assertEquals(1, probeResp.results.size)
        assertFalse(probeResp.results.single().ok)
        assertEquals("IOException", probeResp.results.single().error)
        assertFalse("Expected SSRF interceptor to short-circuit before network execution", networkAttempted.get())
    }

    @Test
    fun v301_smbPasswordReuse_blockedOnEndpointChangeOrEncryptionDowngrade() {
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
    }

    @Test
    fun v301_verifiedStreamStats_persistsMoreThan200EntriesAndLazyLoads() {
        // 3. VerifiedStreamStatsStore persists > 200 entries cleanly and lazy-loads in snapshot
        val tmpStats = Files.createTempFile("vstats_v301", ".json").toFile()
        try {
            val writerStore = VerifiedStreamStatsStore(tmpStats)
            for (i in 1..240) {
                writerStore.record("ch_${"%016x".format(i)}", "Channel $i", 1920, 1080, 60, "SDR", nowMs = 1_000_000L + i)
            }
            val readerStore = VerifiedStreamStatsStore(tmpStats)
            val restored = readerStore.snapshot(nowMs = 1_001_000L)
            assertEquals(240, restored.size)
            assertEquals("Channel 240".hashCode(), restored["ch_${"%016x".format(240)}"]?.titleHash)
        } finally {
            tmpStats.delete()
        }
    }

    @Test
    fun v301_scoreAlertMonitor_noFloodNoPhantomAlertAndSimultaneousDeltasKept() {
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
    }

    @Test
    fun v301_guideTimelineCells_preserveTheGapBeforeAnEdgeSliver() {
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
    }

    @Test
    fun v301_liveBehindOffset_handlesZeroJitterAndSlowClockFallthrough() {
        // 6. IptvPlayerPool.computeLiveBehindOffsetMs handles 0ms, minor jitter, and slow-clock fallthrough
        assertEquals(0L, com.dialbird.app.player.IptvPlayerPool.computeLiveBehindOffsetMs(0L, 600_000L, 585_000L, 595_000L))
        assertEquals(0L, com.dialbird.app.player.IptvPlayerPool.computeLiveBehindOffsetMs(-200L, 600_000L, 585_000L, 595_000L))
        assertEquals(60_000L, com.dialbird.app.player.IptvPlayerPool.computeLiveBehindOffsetMs(-120_000L, 600_000L, 540_000L, 590_000L))
    }

    @Test
    fun v301_parentalGroupLock_appliesToVodCategoriesAndVodContinueWatching() {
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
    }

    @Test
    fun v301_jellyfinHomeFeed_respectsAllowedLibrariesAndNeverStampsKidsOntoAdultItems() {
        // 7b. JellyfinClient.fetchHomeFeedAsync issues per-view ParentId queries whenever libraries are
        // filtered OR multi-view tagging is requested — NEVER querying excluded libraries and NEVER
        // mis-stamping "Kids" onto "Adult" items (P0-15).
        val jfRequests = mutableListOf<String>()
        val viewsPayload = """
            {
              "Items": [
                {"Id": "v-kids", "Name": "Kids", "CollectionType": "movies"},
                {"Id": "v-adult", "Name": "Adult", "CollectionType": "movies"}
              ]
            }
        """.trimIndent()
        val fakeClient = okhttp3.OkHttpClient.Builder()
            .addInterceptor { chain ->
                val url = chain.request().url
                val path = url.encodedPath
                val parentId = url.queryParameter("ParentId").orEmpty()
                jfRequests += if (parentId.isNotEmpty()) "$path?ParentId=$parentId" else path
                val body = when {
                    path.endsWith("/Views") -> viewsPayload
                    path.endsWith("/Items/Latest") -> when (parentId) {
                        "v-kids" -> """[{"Id": "k-latest", "Name": "Kids Latest", "Type": "Movie"}]"""
                        "v-adult" -> """[{"Id": "a-latest", "Name": "Adult Latest", "Type": "Movie"}]"""
                        else -> """[{"Id": "all-latest", "Name": "Unfiltered Latest", "Type": "Movie"}]"""
                    }
                    else -> when (parentId) {
                        "v-kids" -> """{"Items": [{"Id": "k-item", "Name": "Kids Item", "Type": "Movie"}], "TotalRecordCount": 1}"""
                        "v-adult" -> """{"Items": [{"Id": "a-item", "Name": "Adult Item", "Type": "Movie"}], "TotalRecordCount": 1}"""
                        else -> """{"Items": [{"Id": "all-item", "Name": "Unfiltered Item", "Type": "Movie"}], "TotalRecordCount": 1}"""
                    }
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
        val restrictedHome = runBlocking {
            jfClient.fetchHomeFeedAsync(
                config = jfCfg,
                allowedViewPredicate = { it.name != "Adult" },
                tagMultiViewHomeItems = true,
            )
        }
        assertEquals(listOf("Kids"), restrictedHome.views.map { it.name })
        assertTrue("Adult library must never be queried when excluded: $jfRequests", jfRequests.none { "ParentId=v-adult" in it })
        assertTrue("Allowed Kids library must be queried with ParentId=v-kids", jfRequests.any { "ParentId=v-kids" in it })
        assertEquals(listOf("Kids"), restrictedHome.resumeItems.map { it.libraryViewName })
        assertEquals(listOf("Kids"), restrictedHome.nextUpItems.map { it.libraryViewName })
        assertEquals(listOf("Kids"), restrictedHome.latestItems.map { it.libraryViewName })

        jfRequests.clear()
        val unlockedMultiHome = runBlocking {
            jfClient.fetchHomeFeedAsync(
                config = jfCfg,
                allowedViewPredicate = { true },
                tagMultiViewHomeItems = false,
            )
        }
        assertEquals(listOf("Kids", "Adult"), unlockedMultiHome.views.map { it.name })
        assertEquals(listOf(""), unlockedMultiHome.resumeItems.map { it.libraryViewName })
        assertEquals(listOf(""), unlockedMultiHome.nextUpItems.map { it.libraryViewName })
        assertEquals(listOf(""), unlockedMultiHome.latestItems.map { it.libraryViewName })

        jfRequests.clear()
        val taggedMultiHome = runBlocking {
            jfClient.fetchHomeFeedAsync(
                config = jfCfg,
                allowedViewPredicate = { true },
                tagMultiViewHomeItems = true,
            )
        }
        // Each item MUST keep its true library tag; Adult items must NEVER be stamped as "Kids".
        assertEquals(mapOf("k-item" to "Kids", "a-item" to "Adult"), taggedMultiHome.resumeItems.associate { it.id to it.libraryViewName })
        assertEquals(mapOf("k-item" to "Kids", "a-item" to "Adult"), taggedMultiHome.nextUpItems.associate { it.id to it.libraryViewName })
        assertEquals(mapOf("k-latest" to "Kids", "a-latest" to "Adult"), taggedMultiHome.latestItems.associate { it.id to it.libraryViewName })
    }

    @Test
    fun v301_sharedNasIndex_neverClobbersADeletingLocalRow() {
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
        val info = runBlocking { jfGet.probeServerCanonicalAsync("http://192.168.1.50:8096").first }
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
        assertTrue(runCatching { runBlocking { jfPost.authenticateByNameAsync("http://192.168.1.50:8096", "u", "p", "dev", "TV") } }.isFailure)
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

    @Test
    fun v302JellyfinArtworkFixes_nonImageGuard_http2ResetRetry_tailscale_dualStackLan_andCanonicalProbe() {
        val fakeDns = object : Dns {
            override fun lookup(hostname: String): List<InetAddress> = when (hostname) {
                "192.168.1.50" -> listOf(InetAddress.getByName("192.168.1.50"))
                "jellyfin.local" -> listOf(
                    InetAddress.getByName("192.168.1.50"),
                    InetAddress.getByName("2001:4860:4860::8888"),
                )
                "media.tail12345.ts.net" -> listOf(InetAddress.getByName("100.64.0.42"))
                "mixed.example.com" -> listOf(
                    InetAddress.getByName("192.168.1.20"),
                    InetAddress.getByName("93.184.216.34"),
                )
                "lan-only.example.com" -> listOf(InetAddress.getByName("192.168.1.42"))
                "jf.example.com" -> listOf(InetAddress.getByName("93.184.216.34"))
                "media.example.com" -> listOf(InetAddress.getByName("93.184.216.35"))
                else -> throw UnknownHostException(hostname)
            }
        }
        val lanOrigin = "http://192.168.1.50:8096".toHttpUrl()

        // 1. NonImageArtworkResponseException blocks 2xx HTML / JSON / SVG / 0-byte bodies before DiskCache commit
        fun executeArtworkWithResponse(
            code: Int,
            bytes: ByteArray,
            mediaType: okhttp3.MediaType?,
        ): Response {
            val client = IptvHttpClient.createJellyfinArtworkHttpClient(
                allowedOrigin = lanOrigin,
                upstreamDns = fakeDns,
                strictHttpsProvider = { false },
            ).newBuilder().addInterceptor { chain ->
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(code)
                    .message(if (code == 200) "OK" else "Not Found")
                    .body(bytes.toResponseBody(mediaType))
                    .build()
            }.build()
            return client.newCall(
                Request.Builder().url("http://192.168.1.50:8096/Items/m1/Images/Primary?tag=1").build()
            ).execute()
        }

        val rejectedCases = listOf(
            Triple("<html>challenge</html>".toByteArray(), "text/html; charset=utf-8".toMediaType(), "text/html"),
            Triple("""{"error":"waf"}""".toByteArray(), "application/json".toMediaType(), "application/json"),
            Triple("<svg/>".toByteArray(), "image/svg+xml".toMediaType(), "image/svg+xml"),
            Triple(ByteArray(0), "image/jpeg".toMediaType(), "empty"),
        )
        for ((payload, mime, expectedMime) in rejectedCases) {
            try {
                executeArtworkWithResponse(200, payload, mime).close()
                fail("Expected NonImageArtworkResponseException for $expectedMime")
            } catch (e: NonImageArtworkResponseException) {
                assertEquals(expectedMime, e.mimeType)
            }
        }
        // Valid binary/octet-stream, omitted Content-Type, and non-2xx HTML (e.g. 404) pass through cleanly
        executeArtworkWithResponse(200, ByteArray(8), "application/octet-stream".toMediaType()).use { assertEquals(200, it.code) }
        executeArtworkWithResponse(200, ByteArray(8), null).use { assertEquals(200, it.code) }
        executeArtworkWithResponse(404, "<html>not found</html>".toByteArray(), "text/html".toMediaType()).use { assertEquals(404, it.code) }

        // 2. StreamResetException & ConnectionShutdownException are retryable (NonImageArtworkResponseException is not)
        assertTrue(IptvHttpClient.isRetryableStaleStreamIo(StreamResetException(ErrorCode.CANCEL)))
        assertTrue(IptvHttpClient.isRetryableStaleStreamIo(ConnectionShutdownException()))
        assertFalse(IptvHttpClient.isRetryableStaleStreamIo(NonImageArtworkResponseException("text/html")))

        var resetAttempts = 0
        val resetHeaders = mutableListOf<String?>()
        val resetRetryClient = IptvHttpClient.createJellyfinArtworkHttpClient(
            allowedOrigin = lanOrigin,
            upstreamDns = fakeDns,
            strictHttpsProvider = { false },
        ).newBuilder().addInterceptor { chain ->
            resetAttempts++
            resetHeaders.add(chain.request().header("Connection"))
            if (resetAttempts == 1) throw StreamResetException(ErrorCode.REFUSED_STREAM)
            Response.Builder()
                .request(chain.request())
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("OK")
                .body(ByteArray(4).toResponseBody("image/jpeg".toMediaType()))
                .build()
        }.build()
        resetRetryClient.newCall(Request.Builder().url("http://192.168.1.50:8096/Items/m1/Images/Primary?tag=1").build())
            .execute().use { assertEquals(200, it.code) }
        assertEquals(2, resetAttempts)
        assertNull(resetHeaders[0])
        assertEquals("close", resetHeaders[1])

        // 3. Tailscale *.ts.net is treated as private LAN (blocked for public logos, allowed for user-configured Jellyfin)
        assertTrue(StreamUrlResolver.isPrivateLanHostString("media.tail12345.ts.net"))
        assertFalse(StreamUrlResolver.isPublicNonLanHttpUrl("https://media.tail12345.ts.net/Items/1/Images/Primary"))
        assertEquals("", StreamUrlResolver.sanitizePublicLogoUrl("https://media.tail12345.ts.net/logo.png"))

        val tsOrigin = "https://media.tail12345.ts.net".toHttpUrl()
        val tsClient = IptvHttpClient.createJellyfinArtworkHttpClient(
            allowedOrigin = tsOrigin,
            upstreamDns = fakeDns,
            strictHttpsProvider = { true },
        ).newBuilder().addInterceptor { chain ->
            val pol = chain.request().tag(IptvHttpClient.OriginZonePolicy::class.java)
            assertTrue("Expected Tailscale origin to allow private LAN CGNAT", pol?.allowPrivateLan == true)
            Response.Builder()
                .request(chain.request())
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("OK")
                .body(ByteArray(4).toResponseBody("image/jpeg".toMediaType()))
                .build()
        }.build()
        tsClient.newCall(Request.Builder().url("https://media.tail12345.ts.net/Items/m1/Images/Primary?tag=1").build())
            .execute().use { assertEquals(200, it.code) }

        // 4. Dual-stack configured LAN root (*.local resolving to RFC1918 + global IPv6) retains allowPrivateLan=true,
        // while mixed public+LAN RRset on a public hostname stays strictly blocked from pivoting to LAN
        val dualStackOrigin = "http://jellyfin.local:8096".toHttpUrl()
        var dualStackPolicy: IptvHttpClient.OriginZonePolicy? = null
        val dualStackClient = IptvHttpClient.createJellyfinArtworkHttpClient(
            allowedOrigin = dualStackOrigin,
            upstreamDns = fakeDns,
            strictHttpsProvider = { false },
        ).newBuilder().addInterceptor { chain ->
            dualStackPolicy = chain.request().tag(IptvHttpClient.OriginZonePolicy::class.java)
            Response.Builder()
                .request(chain.request())
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("OK")
                .body(ByteArray(4).toResponseBody("image/jpeg".toMediaType()))
                .build()
        }.build()
        dualStackClient.newCall(Request.Builder().url("http://jellyfin.local:8096/Items/m1/Images/Primary?tag=1").build())
            .execute().use { assertEquals(200, it.code) }
        assertTrue("Expected dual-stack LAN root to retain allowPrivateLan=true", dualStackPolicy?.allowPrivateLan == true)

        val mixedPublicClient = IptvHttpClient.createGuardedClient(
            upstreamDns = fakeDns,
            defaultAllowPrivateLan = true,
        ).newBuilder().addInterceptor { chain ->
            val req = chain.request()
            if (req.url.host == "mixed.example.com") {
                Response.Builder()
                    .request(req)
                    .protocol(Protocol.HTTP_1_1)
                    .code(302)
                    .message("Found")
                    .header("Location", "http://lan-only.example.com/admin")
                    .body("".toResponseBody("text/plain".toMediaType()))
                    .build()
            } else {
                Response.Builder()
                    .request(req)
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body("ok".toResponseBody("text/plain".toMediaType()))
                    .build()
            }
        }.build()
        try {
            mixedPublicClient.newCall(
                Request.Builder()
                    .url("https://mixed.example.com/start")
                    .tag(
                        IptvHttpClient.OriginZonePolicy::class.java,
                        IptvHttpClient.OriginZonePolicy(allowPrivateLan = true, rootOriginHost = "mixed.example.com"),
                    )
                    .build()
            ).execute().close()
            fail("Expected public hostname with mixed RRset redirecting to LAN to stay blocked")
        } catch (e: IOException) {
            assertTrue(e.message.orEmpty().contains("cross-zone", ignoreCase = true))
        }

        // 5. JellyfinClient.probeServerCanonicalAsync captures same-host canonical post-redirect origin/subpath,
        // refuses cross-host hijack (P2-33), and refuses HTTPS->HTTP downgrade
        val canonicalHttp = IptvHttpClient.createGuardedClient(
            upstreamDns = fakeDns,
            defaultAllowPrivateLan = true,
        ).newBuilder().addInterceptor { chain ->
            val req = chain.request()
            when {
                req.url.host == "jf.example.com" && !req.url.isHttps && req.url.port == 8096 -> Response.Builder()
                    .request(req)
                    .protocol(Protocol.HTTP_1_1)
                    .code(301)
                    .message("Moved Permanently")
                    .header("Location", "https://jf.example.com:8443/jellyfin/System/Info/Public")
                    .body("".toResponseBody("text/plain".toMediaType()))
                    .build()
                req.url.host == "jf.example.com" && !req.url.isHttps && req.url.port == 8097 -> Response.Builder()
                    .request(req)
                    .protocol(Protocol.HTTP_1_1)
                    .code(301)
                    .message("Moved Permanently")
                    .header("Location", "https://media.example.com:8443/jellyfin/System/Info/Public")
                    .body("".toResponseBody("text/plain".toMediaType()))
                    .build()
                req.url.host == "jf.example.com" && req.url.isHttps && req.url.port == 443 -> Response.Builder()
                    .request(req)
                    .protocol(Protocol.HTTP_1_1)
                    .code(302)
                    .message("Found")
                    .header("Location", "http://jf.example.com/System/Info/Public")
                    .body("".toResponseBody("text/plain".toMediaType()))
                    .build()
                else -> Response.Builder()
                    .request(req)
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body("""{"ServerName":"Canonical JF","Id":"srv2","Version":"10.10.6"}""".toResponseBody("application/json".toMediaType()))
                    .build()
            }
        }.build()
        val canonicalClient = JellyfinClient(canonicalHttp)
        val (canonInfo, canonUrl) = runBlocking { canonicalClient.probeServerCanonicalAsync("http://jf.example.com:8096") }
        assertEquals("Canonical JF", canonInfo.serverName)
        assertEquals("https://jf.example.com:8443/jellyfin", canonUrl)
        // Cross-host redirect must NOT overwrite the persisted canonical base URL (P2-33)
        val (_, crossHostUrl) = runBlocking { canonicalClient.probeServerCanonicalAsync("http://jf.example.com:8097") }
        assertEquals("http://jf.example.com:8097", crossHostUrl)
        // probeServerCanonicalAsync.first returns the JellyfinPublicSystemInfo
        assertEquals("Canonical JF", runBlocking { canonicalClient.probeServerCanonicalAsync("http://jf.example.com:8096").first }.serverName)
        // HTTPS input redirecting to cleartext HTTP must NOT persist the downgraded HTTP base URL
        val (_, nonDowngradedUrl) = runBlocking { canonicalClient.probeServerCanonicalAsync("https://jf.example.com") }
        assertEquals("https://jf.example.com", nonDowngradedUrl)
    }
}
