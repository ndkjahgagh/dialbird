package com.dialbird.app

import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.execSQL
import com.dialbird.app.data.config.BackupPlaybackSettings
import com.dialbird.app.data.config.ConfigBackupCodec
import com.dialbird.app.data.config.DoviProfile7Mode
import com.dialbird.app.data.config.EnabledAppModules
import com.dialbird.app.data.config.InMemorySecretStore
import com.dialbird.app.data.config.PlexAudioPassthroughCodec
import com.dialbird.app.data.config.PlexConfig
import com.dialbird.app.data.config.PlexDownloadMode
import com.dialbird.app.data.config.PlexPlaybackMode
import com.dialbird.app.data.config.PlexRouteTier
import com.dialbird.app.data.config.PlexSmbPathMapping
import com.dialbird.app.data.config.PlexSubtitlePolicy
import com.dialbird.app.data.config.SourceSecrets
import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.PlexDownloadRuleEntity
import com.dialbird.app.data.db.PlexOfflineProgressOutboxEntity
import com.dialbird.app.data.db.UserProfileEntity
import com.dialbird.app.data.desktop.DesktopCredentialStore
import com.dialbird.app.data.desktop.DesktopOs
import com.dialbird.app.data.ingest.IptvHttpClient
import com.dialbird.app.data.ingest.LanArtworkOriginPolicy
import com.dialbird.app.player.PlayerEngineConfig
import com.dialbird.app.player.DeviceCapabilitySnapshot
import com.dialbird.app.plex.PlexClient
import com.dialbird.app.plex.PlexEndpointProbeResult
import com.dialbird.app.plex.PlexEndpointRacer
import com.dialbird.app.plex.PlexForceDirectStreamRejectedException
import com.dialbird.app.plex.PlexMediaItem
import com.dialbird.app.plex.PlexMediaPart
import com.dialbird.app.plex.PlexMediaStream
import com.dialbird.app.plex.PlexMediaVersion
import com.dialbird.app.plex.PlexPlaybackPlan
import com.dialbird.app.plex.PlexPlaybackPlanner
import com.dialbird.app.plex.PlexTimelineResponse
import com.dialbird.app.plex.PlexTranscodeDecision
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.net.URLDecoder
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import okhttp3.Dns
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class V340CoreDataPlexTest {

    @After
    fun cleanup() {
        LanArtworkOriginPolicy.clear()
        StreamUrlResolver.resetConfiguredSecretsForTest()
    }

    @Test
    fun enabledAppModulesAndPlayerEngineConfigDefaultsAndNormalization() {
        val defaultModules = EnabledAppModules()
        assertTrue(defaultModules.iptvLive)
        assertTrue(defaultModules.effectiveSports)
        assertTrue(defaultModules.effectiveDvr)
        assertFalse(defaultModules.hasAnyVod)
        assertFalse(defaultModules.isPlexOnly)
        assertEquals(defaultModules, defaultModules.ensureValidSelection())

        val disabledIptv = EnabledAppModules(iptvLive = false, sportsHub = true, dvrRecordings = true)
        assertFalse(disabledIptv.effectiveSports)
        assertFalse(disabledIptv.effectiveDvr)
        assertFalse(disabledIptv.hasAnyVod)
        val repaired = disabledIptv.ensureValidSelection()
        assertTrue(repaired.iptvLive)
        assertFalse(repaired.isPlexOnly)

        val plexOnly = EnabledAppModules(iptvLive = false, plex = true)
        assertTrue(plexOnly.isPlexOnly)
        assertTrue(plexOnly.hasAnyVod)

        assertEquals(DoviProfile7Mode.FORCE_HDR10, DoviProfile7Mode.fromString("force_hdr10"))
        assertEquals(PlexPlaybackMode.FORCE_DIRECT_STREAM, PlexPlaybackMode.fromString("FORCE_DIRECT_STREAM"))
        assertEquals(PlexRouteTier.TAILSCALE, PlexRouteTier.fromString("tailscale"))
        assertEquals(PlexSubtitlePolicy.CLIENT_SIDE_NEVER_BURN, PlexSubtitlePolicy.fromString("unknown"))
        assertEquals("1920x1080", PlexDownloadMode.TRANSCODED_1080P_8M.maxResolution)
        assertEquals(8_000, PlexDownloadMode.TRANSCODED_1080P_8M.bitrateKbps)
        assertEquals(4_000, PlexDownloadMode.TRANSCODED_720P_4M.bitrateKbps)
        assertEquals(2_000, PlexDownloadMode.TRANSCODED_480P_2M.bitrateKbps)
        assertEquals(PlexAudioPassthroughCodec.EAC3_JOC, PlexAudioPassthroughCodec.fromString("eac3_joc"))

        val lowCfg = PlayerEngineConfig(pgsHdrBrightnessPercent = 5).normalized()
        assertEquals(30, lowCfg.pgsHdrBrightnessPercent)
        val highCfg = PlayerEngineConfig(pgsHdrBrightnessPercent = 180).normalized()
        assertEquals(100, highCfg.pgsHdrBrightnessPercent)
        val defaultCfg = PlayerEngineConfig()
        assertEquals(70, defaultCfg.pgsHdrBrightnessPercent)
        assertEquals(DoviProfile7Mode.CONVERT_TO_8_1, defaultCfg.doviProfile7Mode)
        assertTrue(defaultCfg.useLibassForAss)
        assertFalse(defaultCfg.forceTrueHdPassthrough)
        assertFalse(PlexAudioPassthroughCodec.TRUEHD in defaultCfg.plexAudioPassthroughCodecs)
        assertTrue(PlexAudioPassthroughCodec.DTS_HD in defaultCfg.plexAudioPassthroughCodecs)
    }

    @Test
    fun xPlexTokenRedactionAndCredentialDetection() {
        val rawUrl = "https://192-168-0-50.abcd1234.plex.direct:32400/library/parts/42/file.mkv?X-Plex-Token=SuperSecretPlexTok99&download=1"
        val redacted = StreamUrlResolver.redactSecretsForLog("Failed opening $rawUrl", SourceSecrets())
        assertFalse(redacted.contains("SuperSecretPlexTok99"))
        assertTrue(redacted.contains("X-Plex-Token=***"))

        val extracted = StreamUrlResolver.extractUrlSecrets(rawUrl)
        assertTrue("SuperSecretPlexTok99" in extracted)
        assertFalse(StreamUrlResolver.isCredentialSafeTransport("http://192.168.0.50:32400/library/parts/1/file.mkv?X-Plex-Token=tok123"))
        assertTrue(ConfigBackupCodec.urlMayContainCredentials(rawUrl))
    }

    @Test
    fun lanTailscaleAndPlexDirectSsrfRulesAreSourceScoped() = runTest {
        val plexLanHost = "192-168-0-50.deadbeef1234.plex.direct"
        val plexTailscaleHost = "100-64-12-9.deadbeef1234.plex.direct"
        val plexWanHost = "203-0-113-55.deadbeef1234.plex.direct"
        val plexLoopbackHost = "127-0-0-1.deadbeef1234.plex.direct"
        val plexMetadataHost = "169-254-169-254.deadbeef1234.plex.direct"

        assertTrue(StreamUrlResolver.isPrivateLanHostString(plexLanHost))
        assertTrue(StreamUrlResolver.isPrivateLanHostString(plexTailscaleHost))
        assertFalse(StreamUrlResolver.isPrivateLanHostString(plexWanHost))
        assertFalse(StreamUrlResolver.isSafeHostString(plexLoopbackHost))
        assertFalse(StreamUrlResolver.isSafeHostString(plexMetadataHost))

        val plexCfg = PlexConfig(
            enabled = true,
            accountToken = "acct-tok",
            lanBaseUrls = listOf("https://$plexLanHost:32400", "http://192.168.0.50:32400"),
            tailscaleBaseUrls = listOf("https://$plexTailscaleHost:32400", "http://100.64.12.9:32400"),
            wanBaseUrls = listOf("https://$plexWanHost:32400"),
        )
        LanArtworkOriginPolicy.updateFromPlexConfig(plexCfg)
        val origins = LanArtworkOriginPolicy.configuredLanOrigins()
        assertTrue(LanArtworkOriginPolicy.Pin(plexLanHost, 32400) in origins)
        assertTrue(LanArtworkOriginPolicy.Pin("192.168.0.50", 32400) in origins)
        assertTrue(LanArtworkOriginPolicy.Pin(plexTailscaleHost, 32400) in origins)
        assertTrue(LanArtworkOriginPolicy.Pin("100.64.12.9", 32400) in origins)
        assertFalse(LanArtworkOriginPolicy.Pin(plexWanHost, 32400) in origins)

        assertNotNull(LanArtworkOriginPolicy.pinnedLanOriginFor(plexLanHost, 32400, origins))
        assertNotNull(LanArtworkOriginPolicy.pinnedLanOriginFor(plexTailscaleHost, 32400, origins))
        assertNull(LanArtworkOriginPolicy.pinnedLanOriginFor("192-168-0-99.attacker.plex.direct", 32400, origins))

        // Verify IptvHttpClient permits source-scoped LAN/Tailscale/*.plex.direct while blocking unscoped public->LAN SSRF
        val fakeDns = object : Dns {
            override fun lookup(hostname: String): List<InetAddress> = when (hostname) {
                plexLanHost -> listOf(InetAddress.getByName("192.168.0.50"))
                plexTailscaleHost -> listOf(InetAddress.getByName("100.64.12.9"))
                "unraid.tail1234.ts.net" -> listOf(InetAddress.getByName("100.64.12.9"))
                "evil-rebind.example.com" -> listOf(InetAddress.getByName("192.168.0.50"))
                else -> listOf(InetAddress.getByName("203.0.113.55"))
            }
        }
        val okClient = IptvHttpClient.createGuardedClient(upstreamDns = fakeDns, defaultAllowPrivateLan = false)
            .newBuilder()
            .addInterceptor { chain ->
                val req = chain.request()
                val body = """{"MediaContainer":{"machineIdentifier":"srv-1","version":"1.43.5"}}"""
                Response.Builder()
                    .request(req)
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(body.toResponseBody("application/json".toMediaType()))
                    .build()
            }
            .build()
        val plexClient = PlexClient(IptvHttpClient(okClient))

        val lanProbe = plexClient.probeIdentity("https://$plexLanHost:32400", "tok-1")
        assertEquals("srv-1", lanProbe.machineIdentifier)
        assertEquals(PlexRouteTier.LAN_HTTP, lanProbe.tier)

        val tsDomainProbe = plexClient.probeIdentity("https://unraid.tail1234.ts.net:32400", "tok-1")
        assertEquals("srv-1", tsDomainProbe.machineIdentifier)
        assertEquals(PlexRouteTier.TAILSCALE, tsDomainProbe.tier)

        // Non-local RFC 6598 CGNAT without local=true classifies as WAN (ISP CGNAT), not Tailscale.
        val cgnatWanProbe = plexClient.probeIdentity("https://$plexTailscaleHost:32400", "tok-1")
        assertEquals("srv-1", cgnatWanProbe.machineIdentifier)
        assertEquals(PlexRouteTier.WAN, cgnatWanProbe.tier)

        // Public host resolving to private LAN IP MUST still be blocked (no global SSRF!)
        assertFailsWith<IOException> {
            plexClient.probeIdentity("https://evil-rebind.example.com:32400", "tok-1")
        }
    }

    @Test
    fun plexClientPinAuthResourcesHomeSwitchMetadataMarkersAndTimeline() = runTest {
        val fakeDns = object : Dns {
            override fun lookup(hostname: String): List<InetAddress> = when {
                hostname == "plex.tv" -> listOf(InetAddress.getByName("203.0.113.10"))
                hostname.startsWith("192-168-0-50.") -> listOf(InetAddress.getByName("192.168.0.50"))
                else -> listOf(InetAddress.getByName("203.0.113.20"))
            }
        }
        val recordedRequests = CopyOnWriteArrayList<Pair<String, Map<String, String>>>()
        val okClient = IptvHttpClient.createGuardedClient(upstreamDns = fakeDns, defaultAllowPrivateLan = false)
            .newBuilder()
            .addInterceptor { chain ->
                val req = chain.request()
                val headersMap = req.headers.names().associateWith { req.header(it).orEmpty() }
                recordedRequests.add(req.url.toString() to headersMap)
                val urlStr = req.url.toString()
                val jsonBody = when {
                    "/api/v2/pins?" in urlStr ->
                        """{"id":99123,"code":"WXYZ","authToken":null,"expiresAt":"2026-12-05T00:00:00Z"}"""
                    "/api/v2/pins/99123" in urlStr ->
                        """{"id":99123,"code":"WXYZ","authToken":"plex-acct-token-123"}"""
                    "/api/v2/resources" in urlStr ->
                        """[{"name":"Unraid PMS","clientIdentifier":"mach-1","accessToken":"srv-tok-1","owned":true,"provides":"server","connections":[
                            {"uri":"https://192-168-0-50.abc.plex.direct:32400","protocol":"https","address":"192.168.0.50","port":32400,"local":true,"relay":false,"IPv6":false},
                            {"uri":"https://100-64-0-10.abc.plex.direct:32400","protocol":"https","address":"100.64.0.10","port":32400,"local":true,"relay":false,"IPv6":false},
                            {"uri":"https://100-64-99-9.abc.plex.direct:32400","protocol":"https","address":"100.64.99.9","port":32400,"local":false,"relay":false,"IPv6":false},
                            {"uri":"https://203-0-113-20.abc.plex.direct:32400","protocol":"https","address":"203.0.113.20","port":32400,"local":false,"relay":false,"IPv6":false}
                        ]}]"""
                    "/api/v2/home/users/u-kids/switch" in urlStr ->
                        """{"uuid":"u-kids","id":2,"title":"Kids","username":"kids","protected":true,"restricted":true,"authToken":"kids-user-tok-77"}"""
                    "/api/v2/home/users" in urlStr ->
                        """{"users":[{"uuid":"u-admin","id":1,"title":"Noah","admin":true,"protected":false},{"uuid":"u-kids","id":2,"title":"Kids","protected":true,"restricted":true}]}"""
                    "/library/metadata/555" in urlStr ->
                        """{"MediaContainer":{"Metadata":[{
                            "ratingKey":"555","key":"/library/metadata/555","type":"episode","title":"Pilot",
                            "duration":2700000,"viewOffset":120000,"index":1,"parentIndex":1,
                            "Marker":[
                                {"id":1,"type":"intro","startTimeOffset":30000,"endTimeOffset":95000},
                                {"id":2,"type":"credits","startTimeOffset":2580000,"endTimeOffset":2700000,"final":true}
                            ],
                            "Chapter":[{"id":10,"index":1,"tag":"Prologue","startTimeOffset":0,"endTimeOffset":30000}],
                            "Media":[{"id":77,"bitrate":45000,"width":3840,"height":2160,"videoCodec":"hevc","audioCodec":"truehd","audioChannels":8,"container":"mkv",
                                "Part":[{"id":88,"key":"/library/parts/88/file.mkv","file":"/data/media/TV/Show/S01E01.mkv","size":8000000000,"container":"mkv",
                                    "Stream":[
                                        {"id":1,"streamType":1,"codec":"hevc","DOVIProfile":7,"DOVIBLPresent":true,"DOVIELPresent":true,"DOVIRPUPresent":true},
                                        {"id":2,"streamType":2,"codec":"truehd","channels":8,"languageCode":"eng"},
                                        {"id":3,"streamType":3,"codec":"pgs","languageCode":"eng","key":"/library/streams/3"}
                                    ]
                                }]
                            }]
                        }]}}"""
                    else -> """{"MediaContainer":{}}"""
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

        val client = PlexClient(IptvHttpClient(okClient))
        val pin = client.createPin("client-1")
        assertEquals("https://plex.tv/api/v2/pins?strong=false", recordedRequests.first().first)
        assertEquals("https://plex.tv/link", pin.linkUrl)
        assertEquals(99123L, pin.id)
        assertEquals("WXYZ", pin.code)
        assertFalse(pin.isAuthorized)

        val authed = client.pollPin(pin.id, "client-1")
        assertTrue(authed.isAuthorized)
        assertEquals("plex-acct-token-123", authed.authToken)

        val resources = client.fetchResources(authed.authToken, "client-1")
        assertEquals(1, resources.size)
        val srv = resources.single()
        assertEquals(listOf("https://192-168-0-50.abc.plex.direct:32400"), srv.lanBaseUrls)
        assertEquals(listOf("https://100-64-0-10.abc.plex.direct:32400"), srv.tailscaleBaseUrls)
        assertEquals(
            listOf(
                "https://100-64-99-9.abc.plex.direct:32400",
                "https://203-0-113-20.abc.plex.direct:32400",
            ),
            srv.wanBaseUrls,
        )

        val users = client.fetchHomeUsers(authed.authToken, "client-1")
        assertEquals(2, users.size)
        assertTrue(users[1].protected)

        val baseUrl = srv.lanBaseUrls.first()
        val detail = client.fetchMetadataDetail(baseUrl, srv.accessToken, "client-1", "555")
        assertNotNull(detail)
        assertEquals(2, detail.markers.size)
        assertEquals("intro", detail.markers[0].type)
        assertEquals(30_000L, detail.markers[0].startTimeOffsetMs)
        assertEquals("credits", detail.markers[1].type)
        assertEquals(1, detail.chapters.size)
        assertEquals(7, detail.primaryPart?.streams?.first()?.dolbyVisionProfile)

        val (switchedUser, switchedToken) = client.switchHomeUser(authed.authToken, "u-kids", "client-1", pin = "1234")
        assertEquals("u-kids", switchedUser.uuid)
        assertEquals("kids-user-tok-77", switchedToken)
        assertTrue(recordedRequests.any { it.first.contains("/home/users/u-kids/switch?pin=1234") })

        client.reportTimeline(
            baseUrl = baseUrl,
            token = switchedToken,
            clientIdentifier = "client-1",
            sessionIdentifier = "sess-abc",
            ratingKey = "555",
            state = "playing",
            timeMs = 45_000L,
            durationMs = 2_700_000L,
        )
        val tlReq = recordedRequests.last()
        assertTrue(tlReq.first.contains("/:/timeline"))
        assertTrue(tlReq.first.contains("state=playing"))
        assertEquals("sess-abc", tlReq.second["X-Plex-Session-Identifier"])
        assertEquals("Dialbird", tlReq.second["X-Plex-Product"])
        assertEquals("client-1", tlReq.second["X-Plex-Client-Identifier"])
        assertEquals("kids-user-tok-77", tlReq.second["X-Plex-Token"])

        client.scrobble(baseUrl, switchedToken, "client-1", "555")
        assertTrue(recordedRequests.last().first.contains("/:/scrobble"))
        client.unscrobble(baseUrl, switchedToken, "client-1", "555")
        assertTrue(recordedRequests.last().first.contains("/:/unscrobble"))
    }

    @Test
    fun plexEndpointRacerPriorityCascadeAndSmbUpgradeAndFallback() = runTest {
        val cfg = PlexConfig(
            enabled = true,
            accountToken = "acct",
            serverMachineId = "mach-1",
            lanBaseUrls = listOf("http://192.168.0.50:32400"),
            tailscaleBaseUrls = listOf("http://100.64.1.2:32400"),
            wanBaseUrls = listOf("https://203-0-113-5.abc.plex.direct:32400"),
            allowSmbDirectPath = true,
            smbPathMappings = listOf(
                PlexSmbPathMapping(
                    id = "m1",
                    serverPathPrefix = "/data/media",
                    smbShare = "media",
                    smbSubdir = "",
                ),
            ),
        )

        // 1. LAN HTTP + SMB probe succeeds -> upgrades to LAN_SMB while keeping HTTP baseUrl
        val smbUpgradedRacer = PlexEndpointRacer(
            identityProbe = { baseUrl, _, _ ->
                PlexEndpointProbeResult(baseUrl = baseUrl, tier = PlexRouteTier.LAN_HTTP, machineIdentifier = "mach-1")
            },
            smbProbe = { host, share, relPath ->
                host == "192.168.0.50" && share == "media" && relPath == "Movies/Ultron.mkv"
            },
        )
        val smbRes = smbUpgradedRacer.raceBestEndpoint(cfg, sampleServerFilePath = "/data/media/Movies/Ultron.mkv")
        assertNotNull(smbRes)
        assertEquals(PlexRouteTier.LAN_SMB, smbRes.tier)
        assertEquals("http://192.168.0.50:32400", smbRes.baseUrl)
        assertEquals("plexsmb://media/Movies/Ultron.mkv", smbRes.smbPath)

        // 2. LAN HTTP + SMB probe times out (>500ms) -> stays LAN_HTTP
        val smbTimeoutRacer = PlexEndpointRacer(
            identityProbe = { baseUrl, _, _ ->
                PlexEndpointProbeResult(baseUrl = baseUrl, tier = PlexRouteTier.LAN_HTTP, machineIdentifier = "mach-1")
            },
            smbProbe = { _, _, _ ->
                delay(1_200L)
                true
            },
        )
        val httpFallbackRes = smbTimeoutRacer.raceBestEndpoint(cfg, sampleServerFilePath = "/data/media/Movies/Ultron.mkv")
        assertNotNull(httpFallbackRes)
        assertEquals(PlexRouteTier.LAN_HTTP, httpFallbackRes.tier)
        assertNull(httpFallbackRes.smbPath)

        // 3. LAN fails/times out -> Tailscale wins
        val tailscaleRacer = PlexEndpointRacer(
            identityProbe = { baseUrl, _, _ ->
                if (baseUrl.startsWith("http://192.168.")) null
                else PlexEndpointProbeResult(baseUrl = baseUrl, tier = PlexRouteTier.TAILSCALE, machineIdentifier = "mach-1")
            },
        )
        val tsRes = tailscaleRacer.raceBestEndpoint(cfg)
        assertNotNull(tsRes)
        assertEquals(PlexRouteTier.TAILSCALE, tsRes.tier)
        assertEquals("http://100.64.1.2:32400", tsRes.baseUrl)

        // 4. LAN & Tailscale fail -> WAN wins
        val wanRacer = PlexEndpointRacer(
            identityProbe = { baseUrl, _, _ ->
                if ("203-0-113-5" in baseUrl) {
                    PlexEndpointProbeResult(baseUrl = baseUrl, tier = PlexRouteTier.WAN, machineIdentifier = "mach-1")
                } else {
                    null
                }
            },
        )
        val wanRes = wanRacer.raceBestEndpoint(cfg)
        assertNotNull(wanRes)
        assertEquals(PlexRouteTier.WAN, wanRes.tier)
    }

    @Test
    fun plexPlaybackPlannerCoversAllModesAndFailClosedDirectStream() = runTest {
        val cfg = PlexConfig(
            enabled = true,
            accountToken = "acct-tok",
            serverAccessToken = "srv-tok",
            clientIdentifier = "client-xyz",
            remoteMaxBitrateKbps = 20_000,
            transcodeMaxBitrateKbps = 10_000,
            allowSmbDirectPath = true,
            smbPathMappings = listOf(PlexSmbPathMapping(serverPathPrefix = "/data/media", smbShare = "media")),
        )
        val item = PlexMediaItem(
            ratingKey = "42",
            key = "/library/metadata/42",
            type = "movie",
            title = "Avengers: Age of Ultron",
            media = listOf(
                PlexMediaVersion(
                    id = 1,
                    bitrateKbps = 68_000,
                    container = "mkv",
                    videoCodec = "hevc",
                    audioCodec = "truehd",
                    parts = listOf(
                        PlexMediaPart(
                            id = 900,
                            key = "/library/parts/900/170000/file.mkv",
                            file = "/data/media/Movies/AgeOfUltron.mkv",
                            container = "mkv",
                            streams = listOf(
                                PlexMediaStream(id = 1, streamType = 1, codec = "hevc", dolbyVisionProfile = 7),
                                PlexMediaStream(id = 2, streamType = 2, codec = "truehd", channels = 8),
                                PlexMediaStream(id = 3, streamType = 3, codec = "pgs", languageCode = "eng", key = "/library/streams/3"),
                            ),
                        ),
                    ),
                ),
            ),
        )
        val smbRoute = PlexEndpointProbeResult(
            baseUrl = "http://192.168.0.50:32400",
            tier = PlexRouteTier.LAN_SMB,
            machineIdentifier = "mach-1",
            smbPath = "plexsmb://media/Movies/AgeOfUltron.mkv",
            smbShare = "media",
            smbRelativePath = "Movies/AgeOfUltron.mkv",
        )
        val wanRoute = PlexEndpointProbeResult(
            baseUrl = "https://203-0-113-5.abc.plex.direct:32400",
            tier = PlexRouteTier.WAN,
            machineIdentifier = "mach-1",
        )

        var nextDecision = PlexTranscodeDecision(videoDecision = "copy", audioDecision = "copy", subtitleDecision = "none")
        var lastDecisionUrl = ""
        val planner = PlexPlaybackPlanner { url, _, _ ->
            lastDecisionUrl = url
            nextDecision
        }

        // 1. Offline completed file -> OFFLINE, zero network
        lastDecisionUrl = ""
        val offlinePlan = planner.planPlayback(cfg, item, route = null, localOfflinePath = "/storage/emulated/0/Movies/ultron.mkv")
        assertEquals("", lastDecisionUrl)
        assertEquals(PlexRouteTier.OFFLINE, offlinePlan.routeTier)
        assertTrue(offlinePlan.isOffline)
        assertEquals("/storage/emulated/0/Movies/ultron.mkv", offlinePlan.primaryUrl)

        // 2. FORCE_DIRECT_PLAY over LAN_SMB -> plexsmb:// + token-free HTTP fallback (auth sent via header)
        lastDecisionUrl = ""
        val directPlaySmb = planner.planPlayback(cfg, item, route = smbRoute, modeOverride = PlexPlaybackMode.FORCE_DIRECT_PLAY)
        assertEquals("", lastDecisionUrl)
        assertEquals(PlexRouteTier.LAN_SMB, directPlaySmb.routeTier)
        assertTrue(directPlaySmb.isDirectPlay)
        assertEquals("plexsmb://media/Movies/AgeOfUltron.mkv", directPlaySmb.primaryUrl)
        assertEquals("http://192.168.0.50:32400/library/parts/900/170000/file.mkv", directPlaySmb.fallbackUrl)
        assertEquals("srv-tok", directPlaySmb.headers["X-Plex-Token"])
        assertEquals(1, directPlaySmb.externalSubtitles.size)

        // 3. FORCE_DIRECT_STREAM -> copy succeeds, subtitles=none enforced
        lastDecisionUrl = ""
        val directStreamPlan = planner.planPlayback(cfg, item, route = wanRoute, modeOverride = PlexPlaybackMode.FORCE_DIRECT_STREAM)
        assertTrue(directStreamPlan.isDirectStream)
        assertTrue("subtitles=none" in lastDecisionUrl)
        assertFalse("X-Plex-Token" in lastDecisionUrl)
        assertTrue("subtitles=none" in directStreamPlan.primaryUrl)
        assertTrue("directStream=1" in directStreamPlan.primaryUrl)
        assertFalse("X-Plex-Token" in directStreamPlan.primaryUrl)
        assertEquals("srv-tok", directStreamPlan.headers["X-Plex-Token"])

        // 3b. FORCE_DIRECT_STREAM -> fails closed if PMS tries to transcode video!
        lastDecisionUrl = ""
        nextDecision = PlexTranscodeDecision(videoDecision = "transcode", generalDecisionText = "Video exceeds cap")
        assertFailsWith<PlexForceDirectStreamRejectedException> {
            planner.planPlayback(cfg, item, route = wanRoute, modeOverride = PlexPlaybackMode.FORCE_DIRECT_STREAM)
        }
        assertTrue(lastDecisionUrl.isNotEmpty())

        // 3c. A copy the device cannot decode, or of another audio track, is refused; unnamed fields and aliases pass.
        val granted = PlexTranscodeDecision(videoDecision = "copy", audioDecision = "copy")
        val limited = DeviceCapabilitySnapshot(videoCodecs = setOf("h264", "hevc"), supportsDolbyVisionDisplay = false, passthroughAudioCodecs = emptySet())
        suspend fun planGranted(decision: PlexTranscodeDecision, mode: PlexPlaybackMode): PlexPlaybackPlan {
            nextDecision = decision
            return planner.planPlayback(
                cfg, item, route = smbRoute, modeOverride = mode, canDirectPlay = false,
                selectedAudioStreamId = 2L, deviceCapabilities = limited,
            )
        }
        for (wrong in listOf(granted.copy(audioStreamId = 9L), granted.copy(videoCodec = "av1"), granted.copy(audioCodec = "mp3"))) {
            assertFailsWith<PlexForceDirectStreamRejectedException> { planGranted(wrong, PlexPlaybackMode.FORCE_DIRECT_STREAM) }
            assertTrue(planGranted(wrong, PlexPlaybackMode.AUTO).isTranscode)
        }
        for (fine in listOf(granted, granted.copy(audioStreamId = 2L, videoCodec = "h265", audioCodec = "dts"))) {
            assertTrue(planGranted(fine, PlexPlaybackMode.AUTO).isDirectStream)
        }
        // Another track in the conversion is matched in the player but never becomes the viewer's choice.
        val otherTrack = planGranted(granted.copy(audioStreamId = 9L), PlexPlaybackMode.CONTROLLED_TRANSCODE)
        assertEquals(9L, otherTrack.grantedAudioStreamId)
        assertEquals(2L, otherTrack.selectedAudioStreamId)
        val response = PlexClient.parseTranscodeDecisionResponse(
            """{"MediaContainer":{"Metadata":[{"Media":[{"Part":[{"Stream":[
                {"id":"2","streamType":2,"codec":"truehd"},{"id":"9","streamType":2,"codec":"aac","selected":true,"decision":"copy"}
            ]}]}]}]}}""",
        )
        assertEquals(9L, response.audioStreamId)

        // 4. AUTO over WAN when media bitrate (68 Mbps) > remoteMaxBitrateKbps (20 Mbps) -> CONTROLLED_TRANSCODE
        lastDecisionUrl = ""
        val wanAutoPlan = planner.planPlayback(cfg, item, route = wanRoute, modeOverride = PlexPlaybackMode.AUTO)
        assertTrue(lastDecisionUrl.isNotEmpty())
        assertTrue(wanAutoPlan.isTranscode)
        assertTrue("subtitles=none" in wanAutoPlan.primaryUrl)
        assertTrue("autoAdjustQuality=0" in wanAutoPlan.primaryUrl)
        assertTrue("maxVideoBitrate=10000" in wanAutoPlan.primaryUrl)
        assertFalse("X-Plex-Token" in wanAutoPlan.primaryUrl)
        assertEquals("srv-tok", wanAutoPlan.headers["X-Plex-Token"])
        assertEquals(1, wanAutoPlan.externalSubtitles.size)
        assertEquals("https://203-0-113-5.abc.plex.direct:32400/library/streams/3?encoding=utf-8", wanAutoPlan.externalSubtitles[0].url)

        // 5. CONTROLLED_TRANSCODE explicit
        lastDecisionUrl = ""
        val controlled = planner.planPlayback(cfg, item, route = smbRoute, modeOverride = PlexPlaybackMode.CONTROLLED_TRANSCODE)
        assertTrue(lastDecisionUrl.isNotEmpty())
        assertTrue(controlled.isTranscode)
        assertTrue("X-Plex-Client-Profile-Extra=" in controlled.primaryUrl)
        assertTrue("subtitles=none" in controlled.primaryUrl)
        assertFalse("X-Plex-Token" in controlled.primaryUrl)
    }

    @Test
    fun plexSecretStoreRoundtripAndConfigBackupBackwardCompat() {
        val memStore = InMemorySecretStore()
        val plexCfg = PlexConfig(
            enabled = true,
            accountToken = "acct-secret-1",
            clientIdentifier = "cid-1",
            serverName = "Unraid",
            serverMachineId = "mach-99",
            serverAccessToken = "srv-secret-1",
            activeHomeUserUuid = "u-2",
            homeUserTokens = mapOf("u-1" to "tok-u1", "u-2" to "tok-u2"),
            lanBaseUrls = listOf("https://192-168-0-50.xyz.plex.direct:32400"),
            smbUsername = "smbuser",
            smbPassword = "smb-secret-password",
        )
        assertEquals("tok-u2", plexCfg.effectiveTokenForUser(null))
        assertEquals("tok-u1", plexCfg.effectiveTokenForUser("u-1"))
        assertEquals("", plexCfg.effectiveTokenForUser("unknown"))

        memStore.setPlexConfig(plexCfg)
        assertEquals(plexCfg, memStore.getPlexConfig())
        memStore.clearPlexConfig()
        assertFalse(memStore.getPlexConfig().isConfigured)

        // DesktopCredentialStore AES-256-GCM vault roundtrip
        val tempDir = Files.createTempDirectory("dialbird-plex-vault-").toFile()
        try {
            val secretsFile = File(tempDir, "secrets.vault.json")
            val fixedKey = ByteArray(32) { (it * 11 + 5).toByte() }
            val keyProvider = object : DesktopCredentialStore.AesVaultKeyProvider {
                override fun getOrCreateKey(): ByteArray = fixedKey.copyOf()
            }
            val writer = DesktopCredentialStore(secretsFile, DesktopOs.LINUX, keyProvider)
            writer.setPlexConfig(plexCfg)
            val rawVault = secretsFile.readText(Charsets.UTF_8)
            assertFalse(rawVault.contains("acct-secret-1"))
            assertFalse(rawVault.contains("smb-secret-password"))
            val reader = DesktopCredentialStore(secretsFile, DesktopOs.LINUX, keyProvider)
            assertEquals(plexCfg, reader.getPlexConfig())
        } finally {
            tempDir.deleteRecursively()
        }

        // ConfigBackupCodec: export with enabledModules & decode legacy backup without enabledModules
        val modules = EnabledAppModules(iptvLive = false, plex = true, pinPlexRail = true)
        val exported = ConfigBackupCodec.exportJson(
            sources = emptyList(),
            secretProvider = memStore,
            favoriteIds = emptyList(),
            groupPrefs = emptyList(),
            myTeams = emptyList(),
            settings = BackupPlaybackSettings(enabledModules = modules),
            includeCredentials = false,
        )
        assertFalse(ConfigBackupCodec.containsSensitiveSecrets(exported))
        val decoded = ConfigBackupCodec.decodeJson(exported)
        assertEquals(modules, decoded.settings.enabledModules)

        val legacyJson = Json.encodeToString(
            com.dialbird.app.data.config.DialbirdBackupPayload.serializer(),
            com.dialbird.app.data.config.DialbirdBackupPayload(
                schemaVersion = 8,
                exportedAtEpochSec = 1_700_000_000L,
                settings = BackupPlaybackSettings(enabledModules = null),
            ),
        )
        assertFalse(legacyJson.contains("enabledModules"))
        val decodedLegacy = ConfigBackupCodec.decodeJson(legacyJson)
        assertNull(decodedLegacy.settings.enabledModules)
    }

    @Test
    fun databaseMigration9To10PreservesDataAndSupportsOutboxAndDownloadRules() = runTest {
        val tempDir = Files.createTempDirectory("dialbird-mig-9-10-").toFile()
        try {
            val dbFile = File(tempDir, "dialbird.db")
            // Seed a v9 database manually
            BundledSQLiteDriver().open(dbFile.absolutePath).use { conn ->
                conn.execSQL("CREATE TABLE IF NOT EXISTS `playlist_sources` (`id` TEXT NOT NULL, `name` TEXT NOT NULL, `sourceType` TEXT NOT NULL, `classificationMode` TEXT NOT NULL, `priority` INTEGER NOT NULL, `maxConnections` INTEGER NOT NULL, `includeUnmatchedGroups` INTEGER NOT NULL, `includeSportsReplayVod` INTEGER NOT NULL, `userAgent` TEXT NOT NULL, `epgOffsetMinutes` INTEGER NOT NULL, `enabled` INTEGER NOT NULL, `lastSyncEpochSec` INTEGER NOT NULL, `lastSyncChannelCount` INTEGER NOT NULL, `lastSyncEpgCount` INTEGER NOT NULL, `lastSyncError` TEXT NOT NULL, `accountExpiryEpochSec` INTEGER, `playlistEtag` TEXT NOT NULL, `playlistLastModified` TEXT NOT NULL, `epgEtag` TEXT NOT NULL, `epgLastModified` TEXT NOT NULL, `serverTimezone` TEXT NOT NULL, `lastSyncReadCount` INTEGER NOT NULL DEFAULT -1, `providerConnectionLimit` INTEGER, `includedGroupsJson` TEXT, `manualExpiryEpochSec` INTEGER, PRIMARY KEY(`id`))")
                conn.execSQL("CREATE TABLE IF NOT EXISTS `channels` (`channelId` TEXT NOT NULL, `sourceId` TEXT NOT NULL, `streamRef` TEXT NOT NULL, `tvgId` TEXT NOT NULL, `tvgIdLower` TEXT NOT NULL, `tvgName` TEXT NOT NULL, `title` TEXT NOT NULL, `rawGroup` TEXT NOT NULL, `bucket` TEXT NOT NULL, `visibility` TEXT NOT NULL, `channelNumber` INTEGER, `logoUrl` TEXT NOT NULL, `callSign` TEXT NOT NULL, `network` TEXT NOT NULL, `canonicalKey` TEXT NOT NULL, `secondaryNetworkKey` TEXT NOT NULL, `fpsTier` INTEGER NOT NULL, `heightPx` INTEGER NOT NULL, `hasCatchup` INTEGER NOT NULL, `catchupType` TEXT NOT NULL, `catchupDays` INTEGER NOT NULL, `catchupSource` TEXT NOT NULL, `streamUserAgent` TEXT NOT NULL, `streamReferer` TEXT NOT NULL, `normBlob` TEXT NOT NULL, `paddedBlob` TEXT NOT NULL, `sortOrder` INTEGER NOT NULL, `drmScheme` TEXT NOT NULL DEFAULT '', `drmLicenseRef` TEXT NOT NULL DEFAULT '', PRIMARY KEY(`channelId`))")
                conn.execSQL("CREATE INDEX IF NOT EXISTS `index_channels_sourceId_visibility_bucket` ON `channels` (`sourceId`, `visibility`, `bucket`)")
                conn.execSQL("CREATE INDEX IF NOT EXISTS `index_channels_canonicalKey` ON `channels` (`canonicalKey`)")
                conn.execSQL("CREATE INDEX IF NOT EXISTS `index_channels_secondaryNetworkKey` ON `channels` (`secondaryNetworkKey`)")
                conn.execSQL("CREATE INDEX IF NOT EXISTS `index_channels_tvgIdLower` ON `channels` (`tvgIdLower`)")
                conn.execSQL("CREATE INDEX IF NOT EXISTS `index_channels_callSign` ON `channels` (`callSign`)")
                conn.execSQL("CREATE INDEX IF NOT EXISTS `index_channels_network` ON `channels` (`network`)")
                conn.execSQL("CREATE INDEX IF NOT EXISTS `index_channels_visibility_sortOrder` ON `channels` (`visibility`, `sortOrder`)")
                conn.execSQL("CREATE VIRTUAL TABLE IF NOT EXISTS `channels_fts` USING FTS4(`title` TEXT NOT NULL, `rawGroup` TEXT NOT NULL, `bucket` TEXT NOT NULL, `callSign` TEXT NOT NULL, `network` TEXT NOT NULL, `normBlob` TEXT NOT NULL, content=`channels`)")
                conn.execSQL("CREATE TABLE IF NOT EXISTS `epg_programs` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `sourceId` TEXT NOT NULL, `tvgIdLower` TEXT NOT NULL, `startEpochSec` INTEGER NOT NULL, `endEpochSec` INTEGER NOT NULL, `title` TEXT NOT NULL, `subtitle` TEXT NOT NULL, `description` TEXT NOT NULL, `category` TEXT NOT NULL, `isLive` INTEGER NOT NULL, `isNew` INTEGER NOT NULL, `iconUrl` TEXT NOT NULL, `normBlob` TEXT NOT NULL, `isSpecificMatchup` INTEGER NOT NULL)")
                conn.execSQL("CREATE INDEX IF NOT EXISTS `index_epg_programs_sourceId` ON `epg_programs` (`sourceId`)")
                conn.execSQL("CREATE INDEX IF NOT EXISTS `index_epg_programs_endEpochSec_startEpochSec` ON `epg_programs` (`endEpochSec`, `startEpochSec`)")
                conn.execSQL("CREATE INDEX IF NOT EXISTS `index_epg_programs_tvgIdLower_startEpochSec_endEpochSec` ON `epg_programs` (`tvgIdLower`, `startEpochSec`, `endEpochSec`)")
                conn.execSQL("CREATE VIRTUAL TABLE IF NOT EXISTS `epg_programs_fts` USING FTS4(`title` TEXT NOT NULL, `subtitle` TEXT NOT NULL, `description` TEXT NOT NULL, `category` TEXT NOT NULL, tokenize=unicode61, content=`epg_programs`)")
                conn.execSQL("CREATE TABLE IF NOT EXISTS `sports_replays` (`replayId` TEXT NOT NULL, `sourceId` TEXT NOT NULL, `categoryName` TEXT NOT NULL, `title` TEXT NOT NULL, `streamRef` TEXT NOT NULL, `containerExt` TEXT NOT NULL, `addedEpochSec` INTEGER NOT NULL, `iconUrl` TEXT NOT NULL, `normBlob` TEXT NOT NULL, PRIMARY KEY(`replayId`))")
                conn.execSQL("CREATE INDEX IF NOT EXISTS `index_sports_replays_sourceId_addedEpochSec` ON `sports_replays` (`sourceId`, `addedEpochSec`)")
                conn.execSQL("CREATE TABLE IF NOT EXISTS `group_prefs` (`groupKey` TEXT NOT NULL, `hidden` INTEGER NOT NULL, `sortOrder` INTEGER NOT NULL, PRIMARY KEY(`groupKey`))")
                conn.execSQL("CREATE TABLE IF NOT EXISTS `user_profiles` (`id` TEXT NOT NULL, `name` TEXT NOT NULL, `avatarColor` TEXT NOT NULL DEFAULT '#38BDF8', `isKidsProfile` INTEGER NOT NULL DEFAULT 0, `pinHash` TEXT NOT NULL DEFAULT '', `allowedGroupsJson` TEXT, `countryFilterJson` TEXT, `createdAtEpochMs` INTEGER NOT NULL DEFAULT 0, PRIMARY KEY(`id`))")
                conn.execSQL("CREATE TABLE IF NOT EXISTS `favorite_channels` (`channelId` TEXT NOT NULL, `addedEpochSec` INTEGER NOT NULL, `sortOrder` INTEGER NOT NULL, `profileId` TEXT NOT NULL DEFAULT 'default', PRIMARY KEY(`profileId`, `channelId`))")
                conn.execSQL("CREATE TABLE IF NOT EXISTS `recent_channels` (`channelId` TEXT NOT NULL, `lastWatchedEpochSec` INTEGER NOT NULL, `profileId` TEXT NOT NULL DEFAULT 'default', PRIMARY KEY(`profileId`, `channelId`))")
                conn.execSQL("CREATE TABLE IF NOT EXISTS `channel_prefs` (`channelId` TEXT NOT NULL, `hidden` INTEGER NOT NULL, `customEpgTvgId` TEXT NOT NULL, `epgOffsetMinutes` INTEGER NOT NULL, `preferredVideoDecoder` TEXT NOT NULL, `preferredAudioMode` TEXT NOT NULL, `audioOffsetMs` INTEGER NOT NULL, `customSortOrder` INTEGER NOT NULL, `customTitle` TEXT, `customGroup` TEXT, `backupChannelId` TEXT, `preferredEngine` TEXT NOT NULL DEFAULT 'AUTO', `audioGainPercent` INTEGER NOT NULL DEFAULT 100, PRIMARY KEY(`channelId`))")
                conn.execSQL("CREATE TABLE IF NOT EXISTS `reminders` (`reminderId` TEXT NOT NULL, `title` TEXT NOT NULL, `subtitle` TEXT NOT NULL, `channelId` TEXT NOT NULL, `gameId` TEXT NOT NULL, `triggerEpochSec` INTEGER NOT NULL, `fired` INTEGER NOT NULL, PRIMARY KEY(`reminderId`))")
                conn.execSQL("CREATE INDEX IF NOT EXISTS `index_reminders_triggerEpochSec_fired` ON `reminders` (`triggerEpochSec`, `fired`)")
                conn.execSQL("CREATE TABLE IF NOT EXISTS `my_teams` (`teamKey` TEXT NOT NULL, `displayName` TEXT NOT NULL, `shortName` TEXT NOT NULL, `badgeCode` TEXT NOT NULL, `primaryColor` TEXT NOT NULL, `accentColor` TEXT NOT NULL, `aliasesJson` TEXT NOT NULL, `homeDmaCitiesJson` TEXT NOT NULL, `homeDmaCallSignsJson` TEXT NOT NULL, `rsnKeywordsJson` TEXT NOT NULL, `leaguesJson` TEXT NOT NULL, `enabled` INTEGER NOT NULL, `sortOrder` INTEGER NOT NULL, PRIMARY KEY(`teamKey`))")
                conn.execSQL("CREATE TABLE IF NOT EXISTS `recordings` (`id` TEXT NOT NULL, `channelId` TEXT NOT NULL, `sourceId` TEXT NOT NULL, `channelTitle` TEXT NOT NULL, `groupKey` TEXT NOT NULL, `feedKey` TEXT NOT NULL, `title` TEXT NOT NULL, `startMs` INTEGER NOT NULL, `endMs` INTEGER NOT NULL, `status` TEXT NOT NULL, `detail` TEXT NOT NULL, `safDocumentUri` TEXT, `prePaddingMinutes` INTEGER NOT NULL DEFAULT 0, `postPaddingMinutes` INTEGER NOT NULL DEFAULT 0, `detailCode` TEXT, `smbRelativePath` TEXT, `adMarkersJson` TEXT, `failoverCount` INTEGER NOT NULL DEFAULT 0, `originDevice` TEXT, `smbTargetId` TEXT, PRIMARY KEY(`id`))")
                conn.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS `index_recordings_channelId_startMs` ON `recordings` (`channelId`, `startMs`)")
                conn.execSQL("CREATE TABLE IF NOT EXISTS `playback_progress` (`itemKey` TEXT NOT NULL, `itemType` TEXT NOT NULL, `itemId` TEXT NOT NULL, `title` TEXT NOT NULL, `channelId` TEXT, `positionMs` INTEGER NOT NULL, `durationMs` INTEGER NOT NULL, `updatedAtEpochMs` INTEGER NOT NULL, `partIndex` INTEGER NOT NULL DEFAULT 0, `partPositionMs` INTEGER NOT NULL DEFAULT 0, `profileId` TEXT NOT NULL DEFAULT 'default', PRIMARY KEY(`profileId`, `itemKey`))")
                conn.execSQL("CREATE INDEX IF NOT EXISTS `index_playback_progress_profileId_updatedAtEpochMs` ON `playback_progress` (`profileId`, `updatedAtEpochMs`)")
                conn.execSQL("CREATE TABLE IF NOT EXISTS `vod_downloads` (`downloadId` TEXT NOT NULL, `profileId` TEXT NOT NULL DEFAULT 'default', `sourceId` TEXT NOT NULL, `itemKind` TEXT NOT NULL, `itemId` TEXT NOT NULL, `seriesId` TEXT, `seasonNumber` INTEGER NOT NULL, `episodeNumber` INTEGER NOT NULL, `title` TEXT NOT NULL, `subtitle` TEXT NOT NULL, `posterUrl` TEXT NOT NULL, `streamRef` TEXT NOT NULL, `localPath` TEXT NOT NULL, `bytesDownloaded` INTEGER NOT NULL DEFAULT 0, `totalBytes` INTEGER NOT NULL DEFAULT -1, `status` TEXT NOT NULL, `errorDetail` TEXT NOT NULL, `updatedAtEpochMs` INTEGER NOT NULL DEFAULT 0, PRIMARY KEY(`downloadId`))")
                conn.execSQL("CREATE INDEX IF NOT EXISTS `index_vod_downloads_profileId_updatedAtEpochMs` ON `vod_downloads` (`profileId`, `updatedAtEpochMs`)")
                conn.execSQL("CREATE TABLE IF NOT EXISTS `vod_metadata_cache` (`cacheKey` TEXT NOT NULL, `tmdbId` INTEGER, `imdbId` TEXT, `title` TEXT NOT NULL, `year` TEXT NOT NULL, `overview` TEXT NOT NULL, `posterUrl` TEXT NOT NULL, `backdropUrl` TEXT NOT NULL, `ratingVoteAvg` REAL NOT NULL, `castJson` TEXT NOT NULL, `directorsJson` TEXT NOT NULL, `genresJson` TEXT NOT NULL, `fetchedAtEpochSec` INTEGER NOT NULL, PRIMARY KEY(`cacheKey`))")
                conn.execSQL("CREATE TABLE IF NOT EXISTS `multiview_presets` (`id` TEXT NOT NULL, `name` TEXT NOT NULL, `layoutMode` TEXT NOT NULL, `channelIdsJson` TEXT NOT NULL, `createdAtEpochMs` INTEGER NOT NULL, PRIMARY KEY(`id`))")
                conn.execSQL("CREATE TABLE IF NOT EXISTS `extra_epg_sources` (`id` TEXT NOT NULL, `name` TEXT NOT NULL, `epgUrl` TEXT NOT NULL, `enabled` INTEGER NOT NULL, `etag` TEXT, `lastSyncEpochSec` INTEGER NOT NULL, `programCount` INTEGER NOT NULL, `lastError` TEXT, PRIMARY KEY(`id`))")
                conn.execSQL("CREATE TABLE IF NOT EXISTS `auto_dvr_rules` (`id` TEXT NOT NULL, `label` TEXT NOT NULL, `ruleType` TEXT NOT NULL, `matchQuery` TEXT NOT NULL, `channelId` TEXT, `prePaddingMinutes` INTEGER NOT NULL, `postPaddingMinutes` INTEGER NOT NULL, `enabled` INTEGER NOT NULL, `createdAtEpochMs` INTEGER NOT NULL, PRIMARY KEY(`id`))")
                conn.execSQL("INSERT INTO `user_profiles` (`id`, `name`) VALUES ('default', 'Default')")
                conn.execSQL("INSERT INTO `vod_downloads` (`downloadId`, `profileId`, `sourceId`, `itemKind`, `itemId`, `seasonNumber`, `episodeNumber`, `title`, `subtitle`, `posterUrl`, `streamRef`, `localPath`, `status`, `errorDetail`) VALUES ('dl-v9', 'default', 'src', 'movie', 'm1', 0, 0, 'V9 Movie', '', '', 'https://cdn.example.com/v9.mp4', '/tmp/v9.mp4', 'COMPLETED', '')")
                conn.execSQL("PRAGMA user_version = 9")
            }

            // Open with Room v10 -> triggers MIGRATION_9_10 & Room schema validation
            val db = DialbirdDatabase.buildJvmDatabase(dbFile)
            try {
                val prof = db.userProfileDao().getById(UserProfileEntity.DEFAULT_ID)
                assertNotNull(prof)
                assertNull(prof.plexHomeUserUuid)

                val dl = db.vodDownloadDao().getById("dl-v9")
                assertNotNull(dl)
                assertEquals("ORIGINAL", dl.downloadMode)
                assertEquals("[]", dl.subtitleSidecarsJson)
                assertEquals("[]", dl.markersJson)
                assertEquals("", dl.plexServerMachineId)
                assertEquals("", dl.plexUserUuid)

                db.userProfileDao().upsert(prof.copy(plexHomeUserUuid = "plex-home-1"))
                assertEquals("plex-home-1", db.userProfileDao().getById(UserProfileEntity.DEFAULT_ID)?.plexHomeUserUuid)

                val outboxItem = PlexOfflineProgressOutboxEntity(
                    profileId = UserProfileEntity.DEFAULT_ID,
                    plexUserUuid = "plex-home-1",
                    serverMachineId = "mach-1",
                    ratingKey = "555",
                    positionMs = 180_000L,
                    durationMs = 2_700_000L,
                    markedWatched = true,
                    updatedAtEpochMs = 1_700_000_000_000L,
                )
                db.plexOfflineProgressOutboxDao().upsert(outboxItem)
                assertEquals(1, db.plexOfflineProgressOutboxDao().getPending().size)
                assertNull(db.plexOfflineProgressOutboxDao().getByKey("default", "plex-home-1", "mach-1", "555")?.syncedAtEpochMs)
                db.plexOfflineProgressOutboxDao()
                    .markSyncedIfRevisionMatches("default", "plex-home-1", "mach-1", "555", 1_700_000_000_000L, 1_700_000_060_000L)
                assertTrue(db.plexOfflineProgressOutboxDao().getPending().isEmpty())
                assertEquals(1_700_000_060_000L, db.plexOfflineProgressOutboxDao().getByKey("default", "plex-home-1", "mach-1", "555")?.syncedAtEpochMs)

                val rule = PlexDownloadRuleEntity(
                    profileId = UserProfileEntity.DEFAULT_ID,
                    serverMachineId = "mach-1",
                    seriesRatingKey = "777",
                    seriesTitle = "Andor",
                    keepNextUnwatchedCount = 2,
                    autoDeleteWatchedAndSynced = true,
                    wifiOnly = true,
                    downloadMode = PlexDownloadMode.TRANSCODED_1080P_8M.name,
                    enabled = true,
                    updatedAtEpochMs = 1_700_000_000_000L,
                )
                db.plexDownloadRuleDao().upsert(rule)
                assertEquals(2, db.plexDownloadRuleDao().getByKey("default", "mach-1", "777")?.keepNextUnwatchedCount)
                assertEquals(1, db.plexDownloadRuleDao().getEnabled().size)
            } finally {
                db.close()
            }
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun plexP0ProtocolEnhancementsDirectStreamProfileHeadersTimelineClampTeardownSubtitlesStreamsAndMultiVersion() = runTest {
        // P0-2: Complete official X-Plex-* identity headers
        val builtHeaders = PlexClient.buildPlexHeaders(
            token = "tok-abc",
            clientIdentifier = "cid-99",
            platform = "Android TV",
            platformVersion = "14",
            device = "SHIELD Android TV",
            deviceName = "Dialbird (SHIELD Android TV)",
            playbackId = "pb-uuid-1234",
            extraHeaders = mapOf("X-Plex-Session-Identifier" to "sess-99"),
        )
        assertEquals("Android TV", builtHeaders["X-Plex-Platform"])
        assertEquals("14", builtHeaders["X-Plex-Platform-Version"])
        assertEquals("SHIELD Android TV", builtHeaders["X-Plex-Device"])
        assertEquals("Dialbird (SHIELD Android TV)", builtHeaders["X-Plex-Device-Name"])
        assertEquals("player", builtHeaders["X-Plex-Provides"])
        assertEquals("pb-uuid-1234", builtHeaders["X-Plex-Playback-Id"])
        assertEquals("sess-99", builtHeaders["X-Plex-Session-Identifier"])

        // P0-6: Subtitle URLs include encoding=utf-8 and format=srt for SMI
        val srtUrl = PlexClient.buildSubtitleStreamUrl("https://192-168-0-50.abc.plex.direct:32400", "/library/streams/10", "tok-1", codec = "srt")
        assertTrue(srtUrl.contains("encoding=utf-8"))
        assertFalse(srtUrl.contains("format=srt"))
        val smiUrl = PlexClient.buildSubtitleStreamUrl("https://192-168-0-50.abc.plex.direct:32400", "/library/streams/11", "tok-1", codec = "SMI")
        assertTrue(smiUrl.contains("encoding=utf-8"))
        assertTrue(smiUrl.contains("format=srt"))

        // P0-3: Transcode decision MDE / transcode codes & timeline termination parsing (JSON + XML)
        val decision = PlexClient.parseTranscodeDecisionResponse(
            """{"MediaContainer":{
                "generalDecisionCode":1001,
                "generalDecisionText":"Direct play not available; Conversion OK.",
                "mdeDecisionCode":1001,
                "mdeDecisionText":"Direct stream video",
                "transcodeDecisionCode":1001,
                "transcodeDecisionText":"Audio transcode",
                "transcodeSessionKey":"tx-sess-1",
                "Metadata":[{"Media":[{"container":"mpegts","bitrate":42000,"Part":[{"Stream":[
                    {"streamType":1,"codec":"hevc","decision":"copy"},
                    {"streamType":2,"codec":"aac","decision":"transcode"}
                ]}]}]}]
            }}""",
        )
        assertEquals(1001, decision.mdeDecisionCode)
        assertEquals("Direct stream video", decision.mdeDecisionText)
        assertEquals(1001, decision.transcodeDecisionCode)
        assertEquals("Audio transcode", decision.transcodeDecisionText)
        assertEquals("copy", decision.videoDecision)

        val jsonTerm = PlexClient.parseTimelineResponse("""{"MediaContainer":{"size":0,"terminationCode":2006,"terminationText":"Admin stopped stream"}}""")
        assertTrue(jsonTerm.isTerminated)
        assertEquals(2006, jsonTerm.terminationCode)
        assertEquals("Admin stopped stream", jsonTerm.terminationText)
        val xmlTerm = PlexClient.parseTimelineResponse("""<MediaContainer size="0" terminationCode="2005" terminationText="Bandwidth limit" />""")
        assertTrue(xmlTerm.isTerminated)
        assertEquals(2005, xmlTerm.terminationCode)
        assertEquals("Bandwidth limit", xmlTerm.terminationText)
        assertFalse(PlexClient.parseTimelineResponse("""{"MediaContainer":{"size":0}}""").isTerminated)

        // P0-1, P0-6, P0-8: Multi-version mediaIndex/partIndex, FORCE_DIRECT_STREAM Profile-Extra, location=lan|wan, skipSubtitles=1
        val cfg = PlexConfig(
            enabled = true,
            accountToken = "acct",
            serverAccessToken = "srv-tok",
            clientIdentifier = "cid-multi",
        )
        val targetPart = PlexMediaPart(
            id = 202L,
            key = "/library/parts/202/file.mkv",
            file = "/data/media/Movies/Dune.2160p.part2.mkv",
            container = "mkv",
            streams = listOf(
                PlexMediaStream(id = 1L, streamType = 1, codec = "hevc", bitDepth = 10),
                PlexMediaStream(id = 2L, streamType = 2, codec = "truehd", channels = 8),
                PlexMediaStream(id = 3L, streamType = 3, codec = "smi", languageCode = "kor", key = "/library/streams/3"),
            ),
        )
        val multiItem = PlexMediaItem(
            ratingKey = "888",
            key = "/library/metadata/888",
            type = "movie",
            title = "Dune",
            editionTitle = "IMAX Edition",
            media = listOf(
                PlexMediaVersion(
                    id = 10L,
                    bitrateKbps = 15_000,
                    container = "mp4",
                    parts = listOf(PlexMediaPart(id = 101L, key = "/library/parts/101/file.mp4", container = "mp4")),
                ),
                PlexMediaVersion(
                    id = 20L,
                    bitrateKbps = 65_000,
                    container = "mkv",
                    selected = true,
                    parts = listOf(
                        PlexMediaPart(id = 201L, key = "/library/parts/201/file.mkv", container = "mkv", accessible = false, exists = false),
                        targetPart,
                    ),
                ),
            ),
        )
        assertEquals(202L, multiItem.primaryPart?.id)

        val lanRoute = PlexEndpointProbeResult(baseUrl = "http://192.168.0.50:32400", tier = PlexRouteTier.LAN_HTTP, machineIdentifier = "m1")
        val wanRoute = PlexEndpointProbeResult(baseUrl = "https://203-0-113-5.abc.plex.direct:32400", tier = PlexRouteTier.WAN, machineIdentifier = "m1")

        var capturedDecisionUrl = ""
        val planner = PlexPlaybackPlanner { url, _, _ ->
            capturedDecisionUrl = url
            PlexTranscodeDecision(videoDecision = "copy", audioDecision = "copy", subtitleDecision = "none")
        }

        val lanDirectStream = planner.planPlayback(
            config = cfg,
            item = multiItem,
            part = targetPart,
            route = lanRoute,
            modeOverride = PlexPlaybackMode.FORCE_DIRECT_STREAM,
            platform = "Android TV",
            platformVersion = "14",
            device = "Shield",
            deviceName = "Dialbird (Shield)",
            playbackId = "pb-lan-1",
        )
        val decodedDecision = URLDecoder.decode(capturedDecisionUrl, "UTF-8")
        val decodedStart = URLDecoder.decode(lanDirectStream.primaryUrl, "UTF-8")
        assertTrue(decodedDecision.contains("X-Plex-Client-Profile-Name=Generic"))
        assertTrue(decodedDecision.contains("location=lan"))
        assertTrue(decodedDecision.contains("subtitles=none"))
        assertTrue(decodedDecision.contains("skipSubtitles=1"))
        assertTrue(decodedDecision.contains("mediaIndex=1"))
        assertTrue(decodedDecision.contains("partIndex=1"))
        assertTrue(decodedDecision.contains("X-Plex-Client-Profile-Extra="))
        assertTrue(decodedDecision.contains("videoCodec=hevc,h264,vp9,av1"))
        assertTrue(decodedDecision.contains("audioCodec=aac,ac3,eac3,dca,truehd,flac,opus"))
        assertTrue(decodedDecision.contains("name=video.bitDepth&value=10"))
        assertTrue(decodedDecision.contains("X-Plex-Platform=Android TV"))
        assertTrue(decodedDecision.contains("X-Plex-Platform-Version=14"))
        assertTrue(decodedDecision.contains("X-Plex-Device=Shield"))
        assertTrue(decodedDecision.contains("X-Plex-Device-Name=Dialbird (Shield)"))
        assertTrue(decodedDecision.contains("X-Plex-Provides=player"))
        assertTrue(decodedDecision.contains("X-Plex-Playback-Id=pb-lan-1"))
        assertTrue(decodedStart.contains("mediaIndex=1"))
        assertTrue(decodedStart.contains("partIndex=1"))
        assertTrue(decodedStart.contains("location=lan"))
        assertTrue(decodedStart.contains("skipSubtitles=1"))
        assertTrue(decodedStart.contains("X-Plex-Client-Profile-Extra="))
        assertEquals("pb-lan-1", lanDirectStream.playbackId)
        assertEquals(65_000, lanDirectStream.bitrateKbps)
        assertTrue(lanDirectStream.externalSubtitles.single().url.contains("encoding=utf-8&format=srt"))

        val wanTranscode = planner.planPlayback(
            config = cfg,
            item = multiItem,
            part = targetPart,
            route = wanRoute,
            modeOverride = PlexPlaybackMode.CONTROLLED_TRANSCODE,
        )
        val decodedWanStart = URLDecoder.decode(wanTranscode.primaryUrl, "UTF-8")
        assertTrue(decodedWanStart.contains("location=wan"))
        assertTrue(decodedWanStart.contains("X-Plex-Client-Profile-Name=Generic"))
        assertTrue(decodedWanStart.contains("skipSubtitles=1"))
        assertTrue(decodedWanStart.contains("mediaIndex=1"))
        assertTrue(decodedWanStart.contains("partIndex=1"))
        assertTrue(decodedWanStart.contains("X-Plex-Client-Profile-Extra="))

        // HTTP-level verification: P0-3 clamp, P0-5 stopTranscodeSession, P0-7 selectPartStreams & metadata fields, P0-8 fields, P0-9 /hubs includeMarkers=1
        val fakeDns = object : Dns {
            override fun lookup(hostname: String): List<InetAddress> = listOf(InetAddress.getByName("192.168.0.50"))
        }
        val recorded = CopyOnWriteArrayList<Triple<String, String, Map<String, String>>>()
        val okClient = IptvHttpClient.createGuardedClient(upstreamDns = fakeDns, defaultAllowPrivateLan = false)
            .newBuilder()
            .addInterceptor { chain ->
                val req = chain.request()
                val hdrs = req.headers.names().associateWith { req.header(it).orEmpty() }
                recorded.add(Triple(req.method, req.url.toString(), hdrs))
                val urlStr = req.url.toString()
                val body = when {
                    "/:/timeline" in urlStr ->
                        """{"MediaContainer":{"size":0,"terminationCode":2006,"terminationText":"Stopped by admin"}}"""
                    "/library/metadata/888" in urlStr ->
                        """{"MediaContainer":{"Metadata":[{
                            "ratingKey":"888","key":"/library/metadata/888","type":"movie","title":"Dune","editionTitle":"Director's Cut",
                            "Media":[{"id":20,"selected":true,"container":"mkv","Part":[
                                {"id":202,"key":"/library/parts/202/file.mkv","accessible":false,"exists":true,"Stream":[
                                    {"id":9,"streamType":3,"index":4,"codec":"srt","hearingImpaired":true,"title":"English SDH","languageTag":"en-US","key":"/library/streams/9"}
                                ]}
                            ]}]
                        }]}}"""
                    "/hubs" in urlStr ->
                        """{"MediaContainer":{"Hub":[{"hubIdentifier":"home.continue","title":"Continue","Metadata":[{"ratingKey":"888","key":"/library/metadata/888","type":"movie","title":"Dune"}]}]}}"""
                    else -> """{"MediaContainer":{"size":0}}"""
                }
                Response.Builder()
                    .request(req)
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(body.toResponseBody("application/json".toMediaType()))
                    .build()
            }
            .build()
        val client = PlexClient(IptvHttpClient(okClient))
        val base = "http://192.168.0.50:32400"

        // P0-9: /hubs appends includeMarkers=1
        client.fetchHomeHubs(base, "tok-1", "cid-1", forceRefresh = true)
        assertTrue(recorded.last().second.contains("/hubs?") && recorded.last().second.contains("includeMarkers=1"))

        // P0-7 & P0-8: parse editionTitle, selected, accessible, exists, index, hearingImpaired, title, languageTag
        val parsedItem = client.fetchMetadataDetail(base, "tok-1", "cid-1", "888", forceRefresh = true)
        assertNotNull(parsedItem)
        assertEquals("Director's Cut", parsedItem.editionTitle)
        assertTrue(parsedItem.media.single().selected)
        val parsedPart = parsedItem.media.single().parts.single()
        assertFalse(parsedPart.accessible)
        assertTrue(parsedPart.exists)
        val parsedSub = parsedPart.streams.single()
        assertEquals(4, parsedSub.index)
        assertTrue(parsedSub.hearingImpaired)
        assertEquals("English SDH", parsedSub.title)
        assertEquals("en-US", parsedSub.languageTag)

        // P0-3: EOF overshoot clamped to durationMs & termination parsed
        val tlResp: PlexTimelineResponse = client.reportTimeline(
            baseUrl = base,
            token = "tok-1",
            clientIdentifier = "cid-1",
            sessionIdentifier = "sess-eof",
            ratingKey = "888",
            state = "stopped",
            timeMs = 2_700_450L,
            durationMs = 2_700_000L,
            platform = "Android",
            platformVersion = "14",
            device = "Pixel",
            deviceName = "Dialbird (Pixel)",
            playbackId = "pb-eof-1",
        )
        assertTrue(tlResp.isTerminated)
        assertEquals(2006, tlResp.terminationCode)
        val tlCall = recorded.last()
        assertTrue(tlCall.second.contains("time=2700000"))
        assertTrue(tlCall.second.contains("duration=2700000"))
        assertEquals("Android", tlCall.third["X-Plex-Platform"])
        assertEquals("14", tlCall.third["X-Plex-Platform-Version"])
        assertEquals("Pixel", tlCall.third["X-Plex-Device"])
        assertEquals("Dialbird (Pixel)", tlCall.third["X-Plex-Device-Name"])
        assertEquals("player", tlCall.third["X-Plex-Provides"])
        assertEquals("pb-eof-1", tlCall.third["X-Plex-Playback-Id"])

        // P0-5: stopTranscodeSession
        client.stopTranscodeSession(base, "tok-1", "cid-1", "sess-tx-42")
        val stopCall = recorded.last()
        assertEquals("GET", stopCall.first)
        assertTrue(stopCall.second.contains("/video/:/transcode/universal/stop?session=sess-tx-42"))
        assertEquals("sess-tx-42", stopCall.third["X-Plex-Session-Identifier"])

        // P0-7: selectPartStreams PUT /library/parts/{partId}
        client.selectPartStreams(base, "tok-1", "cid-1", partId = 202L, audioStreamId = 2L, subtitleStreamId = 0L, allParts = true)
        val putCall = recorded.last()
        assertEquals("PUT", putCall.first)
        assertTrue(putCall.second.contains("/library/parts/202?"))
        assertTrue(putCall.second.contains("audioStreamID=2"))
        assertTrue(putCall.second.contains("subtitleStreamID=0"))
        assertTrue(putCall.second.contains("allParts=1"))
    }
}
