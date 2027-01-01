package com.dialbird.app

import com.dialbird.app.cast.CastTargetRef
import com.dialbird.app.data.config.BackupPlaybackSettings
import com.dialbird.app.data.config.BackupValidationError
import com.dialbird.app.data.config.BackupValidationException
import com.dialbird.app.data.config.ConfigBackupCodec
import com.dialbird.app.data.config.InMemorySecretStore
import com.dialbird.app.data.config.JellyfinConfig
import com.dialbird.app.data.config.JellyfinQualityPreset
import com.dialbird.app.data.config.RemoteKeyAction
import com.dialbird.app.data.config.RemoteKeyBindings
import com.dialbird.app.data.config.SourceSecrets
import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.config.UrlRedactionContext
import com.dialbird.app.data.ingest.M3uStreamParser
import com.dialbird.app.data.ingest.XtreamClient
import com.dialbird.app.jellyfin.JellyfinClient
import com.dialbird.app.player.DeviceMemoryTier
import com.dialbird.app.player.MultiViewBudgetPolicy
import com.dialbird.app.testing.DialbirdGlobalStateRule
import com.dialbird.app.vod.VodKind
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test

class VodJellyfinAndV280RegressionTest {

    @get:Rule
    val globalState = DialbirdGlobalStateRule()

    @Test
    fun zeroOverheadLiveOnlyDefaults_areEnforced() {
        val ui = MainUiState()
        assertFalse(ui.iptvVodEnabled)
        assertFalse(ui.jellyfin.isConfigured)
        assertFalse(ui.showOnDemandTab)
        assertTrue(ui.multiViewSmartScaling)
        assertFalse(JellyfinConfig().isConfigured)
    }

    @Test
    fun streamUrlResolver_resolvesXtreamSeriesRefAndTracksJellyfinTokenRedaction() {
        val secrets = SourceSecrets(
            xtreamBaseUrl = "https://panel.example.com:8443",
            xtreamBackupBaseUrl = "https://backup.example.com:8443",
            xtreamUsername = "alice",
            xtreamPassword = "secretPass123",
        )
        val primary = StreamUrlResolver.resolveStreamRef("xtream:series:98765.mkv", secrets, useBackupDns = false)
        val backup = StreamUrlResolver.resolveStreamRef("xtream:series:98765.mkv", secrets, useBackupDns = true)
        assertEquals("https://panel.example.com:8443/series/alice/secretPass123/98765.mkv", primary)
        assertEquals("https://backup.example.com:8443/series/alice/secretPass123/98765.mkv", backup)

        val jf = JellyfinConfig(
            enabled = true,
            serverUrl = "https://jellyfin.example.com",
            userId = "user-1",
            accessToken = "jf_super_secret_token_999",
        )
        StreamUrlResolver.updateActiveConfiguredSecrets(
            allSecrets = listOf(secrets),
            jellyfinConfig = jf,
        )
        assertTrue("jf_super_secret_token_999" in StreamUrlResolver.activeConfiguredSecrets())
        assertTrue("jf_super_secret_token_999" in StreamUrlResolver.httpsOnlyConfiguredSecrets())
    }

    @Test
    fun xtreamVodParsers_parseMoviesSeriesAndEpisodesCleanly() {
        val vodJson = """
            [
              {"stream_id": 101, "name": "Interstellar (2014)", "stream_icon": "https://cdn.example.com/interstellar.jpg", "rating": "8.7", "added": "1700000000", "container_extension": "mkv", "category_id": "10"},
              {"stream_id": 102, "name": "Local Blocked", "stream_icon": "http://192.168.1.1/admin.png", "container_extension": "mp4", "category_id": "10"}
            ]
        """.trimIndent()
        val vodRes = XtreamClient.parseVodStreams(
            source = Buffer().write(vodJson.toByteArray()),
            sourceId = "src1",
            categoryId = "10",
            categoryName = "Sci-Fi",
            maxItems = 50,
        )
        assertEquals(2, vodRes.items.size)
        assertEquals("xtream:vod:101.mkv", vodRes.items[0].streamRef)
        assertEquals("2014", vodRes.items[0].year)
        assertEquals("https://cdn.example.com/interstellar.jpg", vodRes.items[0].posterUrl)
        // Private LAN logo URLs on IPTV VOD must stay blocked by sanitizePublicLogoUrl
        assertEquals("", vodRes.items[1].posterUrl)

        val seriesJson = """
            [
              {"series_id": 500, "name": "Andor", "cover": "https://cdn.example.com/andor.jpg", "rating": "8.4", "releaseDate": "2022-09-21", "category_id": "20"}
            ]
        """.trimIndent()
        val seriesRes = XtreamClient.parseSeriesList(
            source = Buffer().write(seriesJson.toByteArray()),
            sourceId = "src1",
            categoryId = "20",
            categoryName = "Drama",
            maxItems = 50,
        )
        assertEquals(1, seriesRes.items.size)
        assertEquals(VodKind.SERIES, seriesRes.items[0].kind)
        assertEquals("500", seriesRes.items[0].providerItemId)

        val seriesInfoJson = """
            {
              "info": {"plot": "Rebellion begins.", "genre": "Sci-Fi", "director": "Tony Gilroy", "cast": "Diego Luna"},
              "episodes": {
                "1": [
                  {"id": "8001", "episode_num": 1, "season": 1, "title": "Kassa", "container_extension": "mp4", "info": {"duration_secs": 2400, "plot": "Episode 1 plot"}},
                  {"id": "8002", "episode_num": 2, "season": 1, "title": "That Would Be Me", "container_extension": "mkv", "info": {"duration": "00:38:00"}}
                ]
              }
            }
        """.trimIndent()
        val detail = XtreamClient.parseSeriesInfo(Buffer().write(seriesInfoJson.toByteArray()), seriesRes.items[0])
        assertEquals("Rebellion begins.", detail.plot)
        assertEquals(2, detail.seasons[1]?.size)
        assertEquals("xtream:series:8001.mp4", detail.seasons[1]?.get(0)?.streamRef)
        assertEquals("xtream:series:8002.mkv", detail.seasons[1]?.get(1)?.streamRef)
        assertEquals(2280, detail.seasons[1]?.get(1)?.durationSec)
    }

    @Test
    fun m3uParseVodOnDemand_groupsMoviesAndSeriesWithoutAffectingLiveParser() {
        val m3u = """
            #EXTM3U
            #EXTINF:-1 group-title="Live News",CNN HD
            https://live.example.com/live/u/p/100.ts
            #EXTINF:-1 group-title="Action Movies" tvg-logo="https://cdn.example.com/m1.jpg",Dune (2021)
            https://vod.example.com/movie/u/p/200.mp4
            #EXTINF:-1 group-title="Sci-Fi Shows",Severance S01E01 Good News About Hell
            https://vod.example.com/series/u/p/301.mkv
            #EXTINF:-1 group-title="Sci-Fi Shows",Severance S01E02 Half Loop
            https://vod.example.com/series/u/p/302.mkv
        """.trimIndent()
        val ctx = UrlRedactionContext(sourceId = "m3u1", xtreamUsername = "u", xtreamPassword = "p")

        // Live sync parser still returns ONLY the live channel
        val liveOnly = M3uStreamParser.parse(Buffer().write(m3u.toByteArray()), ctx, includeSportsReplayVod = false)
        assertEquals(1, liveOnly.candidates.size)
        assertEquals("CNN HD", liveOnly.candidates[0].title)

        // On-demand VOD parser captures the movie and collapses both episodes under 1 Series
        val vodCatalog = M3uStreamParser.parseVodOnDemand(Buffer().write(m3u.toByteArray()), ctx)
        assertEquals(3, vodCatalog.totalItemCount)
        assertEquals(1, vodCatalog.movieCategories.size)
        assertEquals(1, vodCatalog.moviesByCategory["Action Movies"]?.size)
        assertEquals(1, vodCatalog.seriesCategories.size)
        val show = vodCatalog.seriesByCategory["Sci-Fi Shows"]?.firstOrNull()
        assertNotNull(show)
        assertEquals("Severance", show?.title)
        val eps = vodCatalog.seriesEpisodesById[show!!.id]?.get(1).orEmpty()
        assertEquals(2, eps.size)
        assertEquals(1, eps[0].episodeNumber)
        assertEquals(2, eps[1].episodeNumber)
    }

    @Test
    fun jellyfinClient_securityNormalizationAuthHeaderAndPlaybackInfo() {
        assertEquals("http://192.168.1.50:8096", JellyfinClient.normalizeServerUrl("192.168.1.50:8096/"))
        assertEquals("https://media.example.com", JellyfinClient.normalizeServerUrl("https://media.example.com/?foo=bar"))

        for (bad in listOf("http://127.0.0.1:8096", "http://169.254.169.254", "https://user:pass@media.example.com", "http://evil\\@192.168.1.50:8096")) {
            val failed = runCatching { JellyfinClient.normalizeServerUrl(bad) }.isFailure
            assertTrue("Expected unsafe Jellyfin URL to fail: $bad", failed)
        }

        val authHdr = JellyfinClient.buildAuthorizationHeader("Living Room \"TV\"", "dev-123", "2.8.0", "tok_abc")
        assertTrue(authHdr.startsWith("MediaBrowser Client=\"Dialbird\""))
        assertTrue("Token=\"tok_abc\"" in authHdr)
        assertFalse("\n" in authHdr)

        // Artwork URLs must NEVER carry accessToken/api_key
        val imgUrl = JellyfinClient.buildPrimaryImageUrl("http://192.168.1.50:8096", "item123", "tagXYZ", 360)
        assertTrue(imgUrl.startsWith("http://192.168.1.50:8096/Items/item123/Images/Primary"))
        assertFalse("api_key" in imgUrl.lowercase())
        assertFalse("token" in imgUrl.lowercase())

        // Same-origin enforcement blocks cross-origin transcode/subtitle pivots
        assertNull(JellyfinClient.resolveSafeSameOriginPath("https://jf.example.com", "https://evil.example.com/master.m3u8"))
        val safeTranscode = JellyfinClient.resolveSafeSameOriginPath(
            "https://jf.example.com",
            "/videos/item1/master.m3u8?PlaySessionId=ps1&api_key=SECRET123",
        )
        assertEquals("https://jf.example.com/videos/item1/master.m3u8?PlaySessionId=ps1", safeTranscode)

        val playbackInfoJson = """
            {
              "PlaySessionId": "sess-42",
              "MediaSources": [
                {
                  "Id": "ms-1",
                  "Container": "mkv",
                  "Bitrate": 8500000,
                  "SupportsDirectPlay": true,
                  "TranscodingUrl": "/videos/item1/master.m3u8?PlaySessionId=sess-42&api_key=LEAKED",
                  "MediaStreams": [
                    {"Type": "Subtitle", "Index": 2, "Language": "eng", "DisplayTitle": "English", "Codec": "vtt", "IsExternal": true, "DeliveryUrl": "/Videos/item1/ms-1/Subtitles/2/Stream.vtt?api_key=LEAKED", "IsDefault": true},
                    {"Type": "Subtitle", "Index": 3, "Language": "spa", "DisplayTitle": "Evil", "Codec": "srt", "IsExternal": true, "DeliveryUrl": "https://attacker.example.com/evil.srt"}
                  ]
                }
              ]
            }
        """.trimIndent()
        val plan = JellyfinClient.parsePlaybackInfoResponse(
            serverUrl = "https://jf.example.com",
            itemId = "item1",
            rawJson = playbackInfoJson,
            maxBitrateBps = 0,
            authHeaderValue = authHdr,
            allowPrivateLan = false,
        )
        assertTrue(plan.supportsDirectPlay)
        assertEquals("https://jf.example.com/Videos/item1/stream?static=true&mediaSourceId=ms-1", plan.directPlayUrl)
        assertEquals("https://jf.example.com/videos/item1/master.m3u8?PlaySessionId=sess-42", plan.transcodeHlsUrl)
        assertEquals(2, plan.externalSubtitles.size)
        val safeSub = plan.externalSubtitles.single { it.index == 2 }
        assertEquals("https://jf.example.com/Videos/item1/ms-1/Subtitles/2/Stream.vtt", safeSub.deliveryUrl)
        assertTrue(safeSub.isAvailableForDownload)
        assertEquals("", safeSub.unavailableReason)
        val blockedSub = plan.externalSubtitles.single { it.index == 3 }
        assertEquals("", blockedSub.deliveryUrl)
        assertFalse(blockedSub.isAvailableForDownload)
        assertEquals("unsafe_or_cross_origin_delivery_url", blockedSub.unavailableReason)
    }

    @Test
    fun backupCodecV7_handlesVodFlagsAndJellyfinSecretsSecurely() {
        val secrets = InMemorySecretStore()
        val jfCfg = JellyfinConfig(
            enabled = true,
            serverUrl = "https://jf.example.com",
            serverName = "Home Jellyfin",
            serverId = "srv-1",
            userId = "u-1",
            username = "noah",
            accessToken = "jf_secret_token_abc",
            maxStreamingBitrateBps = 4_000_000,
        )
        val settings = BackupPlaybackSettings(
            multiViewSmartScaling = false,
            iptvVodEnabled = true,
        )

        // 1. Sanitized export preserves non-secret flags and strips Jellyfin token/URL/enabled
        val sanitizedJson = ConfigBackupCodec.exportJson(
            sources = emptyList(),
            secretProvider = secrets,
            favoriteIds = emptyList(),
            groupPrefs = emptyList(),
            myTeams = emptyList(),
            settings = settings,
            includeCredentials = false,
            jellyfinConfig = jfCfg,
        )
        assertFalse(ConfigBackupCodec.containsSensitiveSecrets(sanitizedJson))
        val sanitizedDecoded = ConfigBackupCodec.decodeJson(sanitizedJson, allowPlaintextCredentials = false)
        assertEquals(ConfigBackupCodec.PRE_DISPATCHARR_SCHEMA_VERSION, sanitizedDecoded.schemaVersion) // no DISPATCHARR source -> v7
        assertFalse(sanitizedDecoded.settings.multiViewSmartScaling)
        assertTrue(sanitizedDecoded.settings.iptvVodEnabled)
        assertFalse(sanitizedDecoded.settings.jellyfinEnabled)
        assertEquals("", sanitizedDecoded.settings.jellyfinAccessToken)
        assertEquals("", sanitizedDecoded.settings.jellyfinServerUrl)
        assertEquals(4_000_000, sanitizedDecoded.settings.jellyfinMaxStreamingBitrateBps)

        // 2. Encrypted export preserves full Jellyfin session
        val encryptedJson = ConfigBackupCodec.encryptExport(ConfigBackupCodec.exportJson(
            sources = emptyList(),
            secretProvider = secrets,
            favoriteIds = emptyList(),
            groupPrefs = emptyList(),
            myTeams = emptyList(),
            settings = settings,
            includeCredentials = true,
            jellyfinConfig = jfCfg,
        ), "strong-passphrase-123")
        val encDecoded = ConfigBackupCodec.decodeJson(encryptedJson, passphrase = "strong-passphrase-123", allowPlaintextCredentials = false)
        assertTrue(encDecoded.settings.jellyfinEnabled)
        assertEquals("https://jf.example.com", encDecoded.settings.jellyfinServerUrl)
        assertEquals("jf_secret_token_abc", encDecoded.settings.jellyfinAccessToken)

        // 3. Plaintext backup carrying jellyfinAccessToken is rejected when allowPlaintextCredentials = false
        val plaintextWithToken = ConfigBackupCodec.exportJson(
            sources = emptyList(),
            secretProvider = secrets,
            favoriteIds = emptyList(),
            groupPrefs = emptyList(),
            myTeams = emptyList(),
            settings = settings,
            includeCredentials = true,
            jellyfinConfig = jfCfg,
        )
        assertTrue(ConfigBackupCodec.containsSensitiveSecrets(plaintextWithToken))
        try {
            ConfigBackupCodec.decodeJson(plaintextWithToken, allowPlaintextCredentials = false)
            fail("Expected PLAINTEXT_CREDENTIALS_REJECTED")
        } catch (ex: BackupValidationException) {
            assertEquals(BackupValidationError.PLAINTEXT_CREDENTIALS_REJECTED, ex.code)
        }
    }

    @Test
    fun multiViewSmartScalingPolicy_capsMiniatureTilesByTierAndLayout() {
        // Low-RAM stick in 1+3 layout: unfocused miniature tile capped at 960x540@30 (2.5 Mbps)
        val lowMini = MultiViewBudgetPolicy.computeTileVideoCap(
            layout = "1+3",
            tileIndex = 2,
            focusedTileIndex = 0,
            tileCount = 4,
            memoryTier = DeviceMemoryTier.LOW,
            smartScalingEnabled = true,
        )
        assertEquals(960, lowMini.maxWidth)
        assertEquals(540, lowMini.maxHeight)
        assertEquals(30, lowMini.maxFrameRate)
        assertEquals(2_500_000, lowMini.maxBitrateBps)

        // Standard device in 2x2: focused tile gets 720p@60, unfocused miniature tile gets 720p@30 (4.5 Mbps)
        val stdFocused = MultiViewBudgetPolicy.computeTileVideoCap("2x2", 1, 1, 4, DeviceMemoryTier.STANDARD, true)
        val stdUnfocused = MultiViewBudgetPolicy.computeTileVideoCap("2x2", 2, 1, 4, DeviceMemoryTier.STANDARD, true)
        assertEquals(1280, stdFocused.maxWidth)
        assertEquals(60, stdFocused.maxFrameRate)
        assertEquals(1280, stdUnfocused.maxWidth)
        assertEquals(30, stdUnfocused.maxFrameRate)
        assertEquals(4_500_000, stdUnfocused.maxBitrateBps)

        // High-RAM device hero tile in 1+3 gets full 1080p@60 uncapped bitrate
        val highHero = MultiViewBudgetPolicy.computeTileVideoCap("1+3", 0, 0, 4, DeviceMemoryTier.HIGH, true)
        assertEquals(1920, highHero.maxWidth)
        assertEquals(1080, highHero.maxHeight)
        assertEquals(60, highHero.maxFrameRate)

        // Disabled toggle removes smart-scaling caps (allows 4K/60+, P1-40).
        val disabledCap = MultiViewBudgetPolicy.computeTileVideoCap("2x2", 3, 0, 4, DeviceMemoryTier.LOW, false)
        assertEquals(Int.MAX_VALUE, disabledCap.maxWidth)
        assertEquals(Int.MAX_VALUE, disabledCap.maxHeight)
        assertEquals(Int.MAX_VALUE, disabledCap.maxFrameRate)
        assertEquals(Int.MAX_VALUE, disabledCap.maxBitrateBps)
    }

    @Test
    fun remoteKeyActionsAndCastTargetRef_roundTripNewV280Variants() {
        val bindings = RemoteKeyBindings(
            green = RemoteKeyAction.AUDIO_TRACK,
            yellow = RemoteKeyAction.SUBTITLE_TRACK,
        )
        val encoded = Json.encodeToString(bindings)
        val decoded = Json.decodeFromString<RemoteKeyBindings>(encoded)
        assertEquals(RemoteKeyAction.AUDIO_TRACK, decoded.green)
        assertEquals(RemoteKeyAction.SUBTITLE_TRACK, decoded.yellow)

        val jfRef = CastTargetRef(type = "jellyfin", sourceId = "jellyfin", vodItemId = "jf-movie-99")
        val parsedJf = Json.decodeFromString<CastTargetRef>(Json.encodeToString(jfRef))
        assertEquals("jellyfin", parsedJf.type)
        assertEquals("jf-movie-99", parsedJf.vodItemId)

        val vodRef = CastTargetRef(type = "vod", sourceId = "src1", vodItemId = "xc_ser:src1:5", vodEpisodeId = "xc_ep:src1:501")
        val parsedVod = Json.decodeFromString<CastTargetRef>(Json.encodeToString(vodRef))
        assertEquals("vod", parsedVod.type)
        assertEquals("xc_ep:src1:501", parsedVod.vodEpisodeId)

        assertEquals(JellyfinQualityPreset.HD_720P_4M, JellyfinQualityPreset.fromBitrateBps(4_000_000))
        assertEquals(JellyfinQualityPreset.AUTO_DIRECT, JellyfinQualityPreset.fromBitrateBps(0))
    }
}
