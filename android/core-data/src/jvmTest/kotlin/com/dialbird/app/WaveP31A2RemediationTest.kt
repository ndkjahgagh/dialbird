package com.dialbird.app

import com.dialbird.app.data.UnicodeTextUtils
import com.dialbird.app.data.config.CatchupTemplateEngine
import com.dialbird.app.data.config.DrmConfigResolver
import com.dialbird.app.data.config.SourceSecrets
import com.dialbird.app.data.config.StartupCatalogCache
import com.dialbird.app.data.config.StartupCatalogSnapshot
import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.config.UrlSecurityPolicy
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.ChannelGuideAliasRow
import com.dialbird.app.data.db.ClassificationMode
import com.dialbird.app.data.db.EpgProgramEntity
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.db.SourceType
import com.dialbird.app.data.ingest.BoundedBufferedSource
import com.dialbird.app.data.ingest.EpgSyncCoordinator
import com.dialbird.app.data.ingest.HdHomeRunClient
import com.dialbird.app.data.ingest.HdHomeRunDiscoverInfo
import com.dialbird.app.data.ingest.HdHomeRunLineupEntry
import com.dialbird.app.data.ingest.IptvHttpClient
import com.dialbird.app.data.ingest.PureXmltvPullParser
import com.dialbird.app.data.ingest.StreamingXmlCharReader
import com.dialbird.app.data.ingest.XmlDecodedEncoding
import com.dialbird.app.data.ingest.XmltvLimitExceededException
import com.dialbird.app.data.ingest.XmltvPullCallbacks
import com.dialbird.app.data.ingest.platformIsTransientSyncStreamAbort
import com.dialbird.app.data.mapping.SmartChannelMapper
import com.dialbird.app.data.playback.OriginBoundPlaybackProxy
import com.dialbird.app.sports.MetroRegionConfig
import com.dialbird.app.sports.UserMarketPrefs
import kotlinx.coroutines.runBlocking
import kotlinx.datetime.FixedOffsetTimeZone
import kotlinx.datetime.LocalDate
import kotlinx.datetime.TimeZone
import kotlinx.datetime.UtcOffset
import okhttp3.Dns
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import okio.IOException
import okio.buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.EOFException
import java.net.InetAddress
import java.net.ProtocolException
import java.net.Proxy
import javax.net.ssl.SSLException

class WaveP31A2RemediationTest {

    // ==================== M59 & M68: HDHomeRun discovery retry & hostname->LAN IP matching ====================

    @Test
    fun m59_hdHomeRunFetchLineupRetriesDiscoverAndMarksUnverifiedOnFailure() = runBlocking {
        var discoverCalls = 0
        val client = HdHomeRunClient(IptvHttpClient()) { url, _ ->
            if (url.endsWith("/discover.json")) {
                discoverCalls++
                throw IOException("transient discover error")
            }
            """[{"GuideNumber":"5.1","GuideName":"NBC","URL":"http://192.168.1.40:5004/auto/v5.1","HD":1}]"""
        }
        val res = client.fetchLineupAsync("192.168.1.40")
        assertEquals(2, discoverCalls)
        assertFalse(res.discoverVerified)
        assertEquals(1, res.candidates.size)

        var retryDiscoverCalls = 0
        val retryClient = HdHomeRunClient(IptvHttpClient()) { url, _ ->
            if (url.endsWith("/discover.json")) {
                retryDiscoverCalls++
                if (retryDiscoverCalls == 1) throw IOException("first attempt hiccup")
                """{"FriendlyName":"HDHomeRun Flex 4K","DeviceID":"1234ABCD","TunerCount":4}"""
            } else {
                """[{"GuideNumber":"5.1","GuideName":"NBC","URL":"http://192.168.1.40:5004/auto/v5.1","HD":1}]"""
            }
        }
        val okRes = retryClient.fetchLineupAsync("192.168.1.40")
        assertEquals(2, retryDiscoverCalls)
        assertTrue(okRes.discoverVerified)
        assertEquals(4, okRes.info.tunerCount)
    }

    @Test
    fun m68_hdHomeRunMapLineupAcceptsResolvedLanIpAndRejectsPublicResolution() {
        val client = HdHomeRunClient()
        val info = HdHomeRunDiscoverInfo(friendlyName = "HDHomeRun", deviceId = "ABCD1234", tunerCount = 2)
        val entries = listOf(
            HdHomeRunLineupEntry(
                guideNumber = "2.1",
                guideName = "CBS",
                url = "http://192.168.1.40:5004/auto/v2.1",
                hd = 1,
            ),
            HdHomeRunLineupEntry(
                guideNumber = "4.1",
                guideName = "OtherHost",
                url = "http://192.168.1.99:5004/auto/v4.1",
                hd = 1,
            ),
        )
        val lanBytes = listOf(byteArrayOf(192.toByte(), 168.toByte(), 1, 40))
        val matched = client.mapLineupEntries(
            host = "hdhr.local",
            info = info,
            entries = entries,
            resolvedHostIps = lanBytes,
        )
        assertEquals(1, matched.candidates.size)
        assertEquals("http://192.168.1.40:5004/auto/v2.1", matched.candidates[0].streamRef)

        val mixedPublicAndLan = listOf(
            byteArrayOf(192.toByte(), 168.toByte(), 1, 40),
            byteArrayOf(8, 8, 8, 8),
        )
        val rejected = client.mapLineupEntries(
            host = "hdhr.local",
            info = info,
            entries = entries,
            resolvedHostIps = mixedPublicAndLan,
        )
        assertTrue(rejected.candidates.isEmpty())
    }

    // ==================== M61-M64: Catch-up timezone, timestamp, correction sign, base-time clamp ====================

    @Test
    fun m61_m62_m63_m64_catchupTimezoneTimestampCorrectionAndBaseClamp() {
        assertEquals(TimeZone.UTC, CatchupTemplateEngine.resolveCatchupServerTimeZone("", fallbackToSystemDefault = false))
        assertEquals(
            TimeZone.currentSystemDefault(),
            CatchupTemplateEngine.resolveCatchupServerTimeZone("", fallbackToSystemDefault = true),
        )
        assertEquals(
            FixedOffsetTimeZone(UtcOffset(hours = 2)),
            CatchupTemplateEngine.resolveCatchupServerTimeZone("+02:00"),
        )

        val source = PlaylistSourceEntity(
            id = "src-m63",
            name = "Archive",
            sourceType = SourceType.M3U_PLAYLIST.name,
            classificationMode = ClassificationMode.CURATED_PASSTHROUGH.name,
            serverTimezone = "UTC",
        )
        val secrets = SourceSecrets(playlistUrl = "https://archive.example.com/list.m3u")
        val channel = ChannelEntity(
            channelId = "ch-m63",
            sourceId = source.id,
            streamRef = "https://archive.example.com/live/1.m3u8",
            title = "News",
            hasCatchup = true,
            catchupType = "default",
            catchupDays = 3,
            catchupCorrectionMinutes = 60, // +1h provider ahead -> negated to -60m
            catchupSource = "https://archive.example.com/p?s={start}&e={end}&ts={timestamp}&dur={duration:60}.m3u8",
        )
        val startSec = 1_796_428_800L // 00:00Z
        val endSec = startSec + 5400L // 01:30Z (in progress at nowSec = 01:00Z)
        val nowSec = startSec + 3600L // 01:00Z
        val program = EpgProgramEntity(
            sourceId = source.id,
            tvgIdLower = "news.us",
            startEpochSec = startSec,
            endEpochSec = endSec,
            title = "Live News",
        )
        val req = StreamUrlResolver.resolveCatchupPlayback(
            channel = channel,
            program = program,
            source = source,
            secrets = secrets,
            nowEpochSec = nowSec,
        )
        assertNotNull(req)
        // Base end clamped to nowSec (01:00Z) BEFORE -60m shift -> start=23:00Z, end=00:00Z, dur=60m, ts=nowSec
        assertEquals(
            "https://archive.example.com/p?s=${startSec - 3600L}&e=${nowSec - 3600L}&ts=$nowSec&dur=60.m3u8",
            req!!.url,
        )
    }

    // ==================== M60, M70, M262, P15, P16: SmartChannelMapper & EPG aliases ====================

    @Test
    fun m60_europeanDayMonthDatesAndTimeNotMisreadAsDate() {
        val ref = LocalDate(2026, 12, 15)
        // European "15 Dec" fresh
        assertTrue(SmartChannelMapper.isActiveDynamicEvent("Arsenal vs Chelsea 15 Dec", refDate = ref))
        // Stale European "10 Nov" rejected
        assertFalse(SmartChannelMapper.isActiveDynamicEvent("Arsenal vs Chelsea 10 Nov", refDate = ref))
        // "May 12:30" is a time after "May", must NOT be misparsed as May 12 (stale)
        assertTrue(SmartChannelMapper.isActiveDynamicEvent("May 12:30 Live Boxing Fight vs Main", refDate = ref))
        // European slash DD/MM with day > 12 (15/12) auto-detected
        assertTrue(SmartChannelMapper.isActiveDynamicEvent("Liverpool vs Everton 15/12", refDate = ref))
        // Ambiguous slash 10/12 with dayFirst = true (10 Dec vs ref 15 Dec -> -5 days -> stale)
        assertFalse(SmartChannelMapper.isActiveDynamicEvent("Match A vs B 10/12", refDate = ref, dayFirst = true))
        // Ambiguous slash 15/12 with dayFirst = true (15 Dec -> 0 days -> fresh)
        assertTrue(SmartChannelMapper.isActiveDynamicEvent("Match A vs B 15/12", refDate = ref, dayFirst = true))
    }

    @Test
    fun m70_canonicalChannelIdentityPreservesTimeshiftPlusAndChannelNames() {
        val itv = SmartChannelMapper.canonicalChannelIdentity(
            channelId = "c1", title = "ITV HD", rawGroup = "UK", bucket = "UK",
            visibility = "visible", callSign = "", network = "",
        ).first
        val itvPlus1 = SmartChannelMapper.canonicalChannelIdentity(
            channelId = "c2", title = "ITV +1 HD", rawGroup = "UK", bucket = "UK",
            visibility = "visible", callSign = "", network = "",
        ).first
        assertNotEquals(itv, itvPlus1)
        assertTrue(itvPlus1.contains("PLUS1"))

        val ch4 = SmartChannelMapper.canonicalChannelIdentity(
            channelId = "c3", title = "Channel 4 HD", rawGroup = "UK", bucket = "UK",
            visibility = "visible", callSign = "", network = "",
        ).first
        // A8 collapses the letter-digit gap ("Channel 4" == "Channel4", "TV 8" == "TV8").
        assertEquals("lin:CHANNEL4@UK", ch4)

        val usaNet = SmartChannelMapper.canonicalChannelIdentity(
            channelId = "c4", title = "USA Network HD", rawGroup = "US", bucket = "US Entertainment",
            visibility = "visible", callSign = "", network = "USA NETWORK",
        ).first
        assertEquals("lin:USA NETWORK", usaNet)
    }

    @Test
    fun m262_unicodePreservedAcrossSearchBlobEpgIdentityCopyKeyAndGuideAliases() {
        assertEquals("КАНАЛ 1", SmartChannelMapper.normalizeSearchBlob("Канал 1!"))
        assertEquals("канал1", UnicodeTextUtils.collapseLetterDigitGap("канал 1"))
        val epgId = SmartChannelMapper.normalizeEpgIdentity("Канал 1 HD")
        assertNotNull(epgId)
        assertEquals("канал1", epgId!!.baseKey)

        val copyKey = SmartChannelMapper.normalizeCopyFallbackKey("العربية HD")
        assertEquals("العربية", copyKey)
        // Pure digits must return empty copy key & not be recorded as a guide alias
        assertEquals("", SmartChannelMapper.normalizeCopyFallbackKey("12345"))
        val aliases = EpgSyncCoordinator.guideAliases(
            listOf(
                ChannelGuideAliasRow(sourceId = "s1", tvgIdLower = "num.1", title = "101", tvgName = "101", catchupDays = 0),
                ChannelGuideAliasRow(sourceId = "s1", tvgIdLower = "ru.1", title = "Первый Канал", tvgName = "", catchupDays = 0),
            ),
        )
        assertFalse(aliases.containsKey("101"))
        assertEquals("ПЕРВЫИ КАНАЛ", SmartChannelMapper.normalizeSearchBlob("Первый Канал"))
        assertEquals("ru.1", aliases[SmartChannelMapper.normalizeSearchBlob("Первый Канал")])
    }

    @Test
    fun p15_p16_combinedCityMatcherAndSinglePassNetworkAliases() {
        val metro = MetroRegionConfig(
            key = "houston",
            displayName = "Houston",
            region = "South",
            cities = listOf("Houston"),
            callSigns = mapOf("CBS" to listOf("KHOU"), "NBC" to listOf("KPRC")),
        )
        val matcher = SmartChannelMapper.compileMarketMatcher(
            UserMarketPrefs(primaryMetroKeys = setOf("houston"), allMetros = listOf(metro)),
        )
        assertNotNull(matcher.combinedCityRegex)
        assertEquals("KHOU", SmartChannelMapper.inferLocalCallSign("US | CBS Houston HD", "US Local", matcher))
        assertEquals("FS1", SmartChannelMapper.detectNetwork("Sports", "Fox Sports 1 HD", ""))
        assertEquals("CBSSN", SmartChannelMapper.detectNetwork("Sports", "CBS Sports Network", ""))
        assertEquals("BTN", SmartChannelMapper.detectNetwork("Sports", "Big Ten Network", ""))
    }

    // ==================== M69 & P20: XMLTV ratio guard & pull parser fast-skip ====================

    @Test
    fun m69_boundedSourceRatioGuardThrowsXmltvLimitExceededException() {
        val rawPayload = ByteArray(2048) { 'A'.code.toByte() }
        val bounded = BoundedBufferedSource(
            delegate = Buffer().write(rawPayload),
            maxBytes = 10_000L,
            compressedBytesRead = { 2L },
            ratioCheckMinBytes = 512L,
            maxCompressionRatio = 200L,
        ).buffer()
        try {
            bounded.readByteArray()
            fail("Expected XmltvLimitExceededException from ratio guard")
        } catch (_: XmltvLimitExceededException) {
            // expected
        }
    }

    @Test
    fun p20_pureXmltvPullParserSkipsTextAndCdataWhenUnwantedAndSkipsWhitespaceOnly() {
        val xml = """
            <tv>
              <programme channel="c1" start="20261205000000 +0000" stop="20261205010000 +0000">
                <credits>Ignored Text <![CDATA[Ignored CDATA]]></credits>
                <title>   </title>
                <desc>Real Desc</desc>
              </programme>
            </tv>
        """.trimIndent()
        val seen = mutableListOf<String>()
        var currentTag = ""
        val callbacks = object : XmltvPullCallbacks {
            override fun wantsText(): Boolean = currentTag == "title" || currentTag == "desc"
            override fun onStartElement(
                tagLower: String,
                attrId: String?,
                attrChannel: String?,
                attrStart: String?,
                attrStop: String?,
                attrSrc: String?,
                attrCatchupId: String?,
                attrSystem: String?,
            ) {
                currentTag = tagLower
            }
            override fun onCharacters(text: String) {
                seen.add("$currentTag:$text")
            }
            override fun onEndElement(tagLower: String) {
                if (currentTag == tagLower) currentTag = ""
            }
        }
        val reader = StreamingXmlCharReader(Buffer().writeUtf8(xml), XmlDecodedEncoding.Utf8)
        PureXmltvPullParser(reader).parse(callbacks)
        assertEquals(listOf("desc:Real Desc"), seen)
    }

    // ==================== M94: Transient stream abort classification ====================

    @Test
    fun m94_transientSyncStreamAbortChecksExclusionsBeforeTransientCauses() {
        assertTrue(platformIsTransientSyncStreamAbort(EOFException()))
        assertTrue(platformIsTransientSyncStreamAbort(ProtocolException("unexpected end of stream")))
        assertFalse(platformIsTransientSyncStreamAbort(ProtocolException("too many follow-up requests")))
        assertFalse(platformIsTransientSyncStreamAbort(RuntimeException(SSLException("handshake failed", EOFException()))))
        assertFalse(platformIsTransientSyncStreamAbort(IOException("limit", XmltvLimitExceededException("too big"))))
    }

    // ==================== M131: Kodi 4-part DRM license_key parsing ====================

    @Test
    fun m131_drmConfigResolverParsesFourPartKodiLicenseKeyAndRejectsCustomPostData() {
        val baseChannel = ChannelEntity(
            channelId = "ch-drm",
            sourceId = "s1",
            streamRef = "https://cdn.example.com/live.mpd",
            title = "DRM",
            drmScheme = "WIDEVINE",
        )
        val ok = DrmConfigResolver.resolveDrmConfig(
            channel = baseChannel.copy(drmLicenseRef = "https://lic.example.com/wv|X-Auth=tok123|R{SSM}|R"),
            secrets = SourceSecrets(),
            allowPrivateLan = false,
            expandTokens = { raw, _ -> raw },
        )
        assertNotNull(ok)
        assertEquals("https://lic.example.com/wv", ok!!.licenseUrl)
        assertEquals(mapOf("X-Auth" to "tok123"), ok.headers)

        val rejected = DrmConfigResolver.resolveDrmConfig(
            channel = baseChannel.copy(drmLicenseRef = "https://lic.example.com/wv|X-Auth=tok123|{\"c\":\"b{SSM}\"}|R"),
            secrets = SourceSecrets(),
            allowPrivateLan = false,
            expandTokens = { raw, _ -> raw },
        )
        assertNull(rejected)
    }

    // ==================== M183 & M192: Proxy.NO_PROXY and dual-stack LAN-only filtering ====================

    @Test
    fun m192_httpClientsBypassSystemProxy() {
        assertEquals(Proxy.NO_PROXY, IptvHttpClient.sharedBaseClient.proxy)
        assertEquals(Proxy.NO_PROXY, IptvHttpClient.createGuardedClient().proxy)
        assertEquals(Proxy.NO_PROXY, IptvHttpClient.createArtworkHttpClient().proxy)
        assertEquals(Proxy.NO_PROXY, OriginBoundPlaybackProxy.defaultClient().proxy)
    }

    @Test
    fun m183_lanOnlyBlocksPublicOnlyHostAndAllowsDualStackWithLanIp() {
        val publicIp = InetAddress.getByAddress(byteArrayOf(93.toByte(), 184.toByte(), 216.toByte(), 34))
        val lanIp = InetAddress.getByAddress(byteArrayOf(192.toByte(), 168.toByte(), 1, 25))
        val lanReq = Request.Builder()
            .url("http://dual.local:8080/discover.json")
            .tag(
                IptvHttpClient.OriginZonePolicy::class.java,
                IptvHttpClient.OriginZonePolicy(allowPrivateLan = true, lanOnly = true, rootOriginHost = "dual.local"),
            )
            .build()

        IptvHttpClient.createGuardedClient(
            upstreamDns = object : Dns {
                override fun lookup(hostname: String): List<InetAddress> = listOf(publicIp)
            },
        ).useForTest { publicOnlyClient ->
            try {
                publicOnlyClient.newCall(lanReq).execute().use {}
                fail("Expected public-only host to be blocked by lanOnly")
            } catch (e: IOException) {
                assertTrue(e.message.orEmpty().contains("LAN-only", ignoreCase = true))
            }
        }

        // Dual-stack host resolving to both public and private LAN IPs must be allowed under lanOnly,
        // with LanOnlyFilteringDns stripping the public address so only the private LAN IP can be dialed.
        var filteredAddrs: List<InetAddress>? = null
        lateinit var dualStackClient: OkHttpClient
        dualStackClient = IptvHttpClient.createGuardedClient(
            upstreamDns = object : Dns {
                override fun lookup(hostname: String): List<InetAddress> = listOf(publicIp, lanIp)
            },
        ).newBuilder()
            .addInterceptor { chain ->
                filteredAddrs = dualStackClient.dns.lookup(chain.request().url.host)
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body("""{"FriendlyName":"HDHomeRun"}""".toResponseBody("application/json".toMediaType()))
                    .build()
            }
            .build()
        dualStackClient.useForTest { client ->
            client.newCall(lanReq).execute().use { resp ->
                assertEquals(200, resp.code)
                assertTrue(resp.body!!.string().contains("HDHomeRun"))
            }
        }
        assertEquals(listOf(lanIp), filteredAddrs)
    }

    // ==================== P19 & P49: Streaming StartupCatalogCache decode & compiled secrets ====================

    @Test
    fun p19_startupCatalogCacheDecodeValidatesVersionWithoutDomTree() {
        val snap = StartupCatalogSnapshot(
            version = StartupCatalogCache.CURRENT_VERSION,
            savedAtEpochSec = 1_796_428_800L,
            totalVisibleCount = 0,
            sources = emptyList(),
            buckets = listOf("US Sports"),
            channels = emptyList(),
        )
        val encoded = StartupCatalogCache.encode(snap)
        val decoded = StartupCatalogCache.decode(encoded)
        assertNotNull(decoded)
        assertEquals(listOf("US Sports"), decoded!!.buckets)

        // Missing version field must be rejected
        assertNull(StartupCatalogCache.decode("""{"savedAtEpochSec":1,"totalVisibleCount":0,"sources":[],"buckets":[],"channels":[]}"""))
        // Wrong version field must be rejected
        assertNull(StartupCatalogCache.decode("""{"version":99,"savedAtEpochSec":1,"totalVisibleCount":0,"sources":[],"buckets":[],"channels":[]}"""))
    }

    @Test
    fun p49_compiledSecretsFastPathSanitizesPublicLogoUrls() {
        try {
            StreamUrlResolver.updateActiveConfiguredSecrets(
                listOf(SourceSecrets(xtreamUsername = "mySecretUser99", xtreamPassword = "mySecretPass99")),
            )
            assertEquals("", UrlSecurityPolicy.sanitizePublicLogoUrl("https://cdn.example.com/logos/mySecretUser99.png", StreamUrlResolver.activeConfiguredSecrets()))
            assertEquals("", UrlSecurityPolicy.sanitizePublicLogoUrl("https://provider.example.com/live/u/p/12345.png", StreamUrlResolver.activeConfiguredSecrets()))
            assertEquals(
                "https://cdn.example.com/logos/espn.png",
                UrlSecurityPolicy.sanitizePublicLogoUrl("https://cdn.example.com/logos/espn.png", StreamUrlResolver.activeConfiguredSecrets()),
            )
        } finally {
            StreamUrlResolver.resetConfiguredSecretsForTest()
        }
    }
}
