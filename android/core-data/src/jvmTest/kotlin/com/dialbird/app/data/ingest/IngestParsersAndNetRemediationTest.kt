package com.dialbird.app.data.ingest

import com.dialbird.app.data.config.SourceSecrets
import com.dialbird.app.data.config.StreamFieldCipher
import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.config.UrlRedactionContext
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.ClassificationMode
import com.dialbird.app.data.db.EpgProgramEntity
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.db.SourceType
import com.dialbird.app.data.db.StoredStreamIdentity
import com.dialbird.app.data.mapping.CatalogSortPolicy
import com.dialbird.app.data.mapping.ChannelGrouping
import com.dialbird.app.data.mapping.ChannelGrouping.Edit
import com.dialbird.app.data.mapping.CountryChannelFilter
import com.dialbird.app.data.mapping.MappedChannelCandidate
import com.dialbird.app.data.mapping.SmartChannelMapper
import com.dialbird.app.data.mapping.SportsReplayFilter
import com.dialbird.app.data.mapping.TitleOptimizer
import com.dialbird.app.data.mapping.TitleOptimizerConfig
import com.dialbird.app.data.net.DialbirdIpUtils
import com.dialbird.app.data.net.LanHostAddressPolicy
import com.dialbird.app.data.net.MulticastScope
import com.dialbird.app.data.net.ParsedHttpUrl
import com.dialbird.app.vod.VodCatalogItem
import com.dialbird.app.vod.VodKind
import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import okhttp3.Dns
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import okio.IOException
import okio.buffer
import org.tukaani.xz.LZMA2Options
import org.tukaani.xz.XZ
import org.tukaani.xz.XZOutputStream

class IngestParsersAndNetRemediationTest {

    private fun mockedPublicIptvClient(handler: (okhttp3.Request) -> Response): IptvHttpClient {
        val client = IptvHttpClient.createGuardedClient(
            upstreamDns = object : Dns {
                override fun lookup(hostname: String): List<InetAddress> =
                    listOf(InetAddress.getByName("203.0.113.55"))
            },
        ).newBuilder()
            .addInterceptor { chain -> handler(chain.request()) }
            .build()
        return IptvHttpClient(client)
    }

    private fun jsonResponse(request: okhttp3.Request, body: String, code: Int = 200): Response =
        Response.Builder()
            .request(request)
            .protocol(Protocol.HTTP_1_1)
            .code(code)
            .message(if (code in 200..299) "OK" else "Error")
            .body(body.toResponseBody("application/json".toMediaType()))
            .build()

    @Test
    fun netHardeningBlocksIdnFullwidthUserinfoCanonicalIpv4IsatapCloudMetadataAndRfc2365() {
        // P0-09: Reject non-ASCII / fullwidth / ideographic-dot hostnames that bypass ASCII SSRF checks.
        assertNull(ParsedHttpUrl.parseOrNull("http://127\u30020\u30020\u30021/live"))
        assertNull(ParsedHttpUrl.parseOrNull("http://\uFF11\uFF12\uFF17.\uFF10.\uFF10.\uFF11/live"))
        assertNull(ParsedHttpUrl.parseOrNull("http://localhost\u3002/live"))
        assertFailsWith<IllegalArgumentException> {
            ParsedHttpUrl.Builder().scheme("http").host("127\u30020\u30020\u30021")
        }

        // P0-09: Percent-encode unencoded '@' inside userinfo so serialized URLs cannot re-parse to a different host.
        val parsedUserinfo = assertNotNull(ParsedHttpUrl.parseOrNull("http://user@127.0.0.1@public.example/stream"))
        assertEquals("public.example", parsedUserinfo.host)
        assertEquals("user%40127.0.0.1", parsedUserinfo.encodedUsername)
        assertEquals("public.example", ParsedHttpUrl.parseOrNull(parsedUserinfo.toString())?.host)

        // P0-09: Canonicalize octal, hex, and integer IPv4 host literals to dotted-decimal.
        assertEquals("192.168.1.1", ParsedHttpUrl.parseOrNull("http://192.168.01.1/stream")?.host)
        assertEquals("127.0.0.1", ParsedHttpUrl.parseOrNull("http://0x7f000001/stream")?.host)
        assertEquals("127.0.0.1", ParsedHttpUrl.parseOrNull("http://2130706433/stream")?.host)

        // P0-09: Block ISATAP embedded loopback/metadata IPv6 addresses and AWS ECS/EKS/DNS/Time link-local endpoints.
        assertFalse(DialbirdIpUtils.isAllowedLanAddressBytes(assertNotNull(DialbirdIpUtils.parseIpv6Literal("fe80::5efe:127.0.0.1"))))
        assertFalse(DialbirdIpUtils.isAllowedLanAddressBytes(assertNotNull(DialbirdIpUtils.parseIpv6Literal("fd00::5efe:169.254.169.254"))))
        assertFalse(DialbirdIpUtils.isAllowedLanAddressBytes(byteArrayOf(169.toByte(), 254.toByte(), 170.toByte(), 2)))
        assertFalse(DialbirdIpUtils.isAllowedLanAddressBytes(byteArrayOf(169.toByte(), 254.toByte(), 170.toByte(), 23)))
        assertFalse(DialbirdIpUtils.isAllowedLanAddressBytes(byteArrayOf(169.toByte(), 254.toByte(), 169.toByte(), 253.toByte())))
        assertFalse(DialbirdIpUtils.isAllowedLanAddressBytes(byteArrayOf(169.toByte(), 254.toByte(), 169.toByte(), 123)))
        assertTrue(DialbirdIpUtils.isAllowedLanAddressBytes(byteArrayOf(192.toByte(), 168.toByte(), 1, 50)))

        // P0-09: Expanded blocked loopback/metadata hostnames & non-ASCII rejection in LanHostAddressPolicy.
        assertFalse(LanHostAddressPolicy.isSafeHostString("foo.localhost"))
        assertFalse(LanHostAddressPolicy.isSafeHostString("sub.localhost.localdomain"))
        assertFalse(LanHostAddressPolicy.isSafeHostString("ip6-localhost"))
        assertFalse(LanHostAddressPolicy.isSafeHostString("ip6-loopback"))
        assertFalse(LanHostAddressPolicy.isSafeHostString("metadata.goog"))
        assertFalse(LanHostAddressPolicy.isSafeHostString("127\u30020\u30020\u30021"))
        assertNull(LanHostAddressPolicy.parseHostAndPort("host\r\n:80"))

        // P2-26: RFC 2365 Organization-Local 239.192.0.0/14 + strictRfc2365 mode for full 239.0.0.0/8.
        assertEquals(MulticastScope.LOCAL_NETWORK, DialbirdIpUtils.classifyMulticastScope(byteArrayOf(239.toByte(), 192.toByte(), 0, 1)))
        assertEquals(MulticastScope.LOCAL_NETWORK, DialbirdIpUtils.classifyMulticastScope(byteArrayOf(239.toByte(), 1, 1, 1), strictRfc2365 = true))
        assertTrue(DialbirdIpUtils.isAdministrativelyScopedMulticast(byteArrayOf(239.toByte(), 1, 1, 1)))

        // P1-46: ParsedHttpUrl.resolve rejects non-HTTP(S) schemes and enforces RFC 3986 dot-segment normalization.
        val base = assertNotNull(ParsedHttpUrl.parseOrNull("https://example.com/a/b/c"))
        assertNull(base.resolve("file:///etc/passwd"))
        assertNull(base.resolve("javascript:alert(1)"))
        assertNull(base.resolve("ftp://example.com/file"))
        assertEquals("/a/d", base.resolve("../d")?.encodedPath)
        assertEquals("/a/", base.resolve("..")?.encodedPath)
        assertEquals("/c", ParsedHttpUrl.parseOrNull("https://example.com/a/%2e%2e/c")?.encodedPath)
        assertEquals(
            "/b",
            ParsedHttpUrl.Builder().scheme("https").host("example.com")
                .addPathSegment("a").addPathSegment("..").addPathSegment("b").build().encodedPath,
        )
    }

    @Test
    fun boundedSourceXzXmltvAndJsonEnforceHardMemoryAndNestingLimits() {
        // P0-15: BoundedBufferedSource succeeds at exact byte limit and throws without overshooting sink.
        val exact = BoundedBufferedSource(Buffer().writeUtf8("0123456789abcdef"), maxBytes = 16L).buffer()
        assertEquals("0123456789abcdef", exact.readUtf8())

        val overRaw = BoundedBufferedSource(Buffer().writeUtf8("0123456789abcdefX"), maxBytes = 16L)
        val sink = Buffer()
        assertEquals(16L, overRaw.read(sink, 1024L))
        assertEquals(16L, sink.size)
        assertFailsWith<IOException> { overRaw.read(sink, 1024L) }
        assertEquals(16L, sink.size)

        // P0-15: PureXzSource SHA-256 verification, corrupted SHA-256 rejection, 4-byte zero padding, & dict cap.
        val xmlPayload = "<tv><programme channel=\"c1\"><title>SHA256 Test</title></programme></tv>".encodeToByteArray()
        val shaOut = ByteArrayOutputStream()
        XZOutputStream(shaOut, LZMA2Options(1), XZ.CHECK_SHA256).use { it.write(xmlPayload) }
        val shaXz = shaOut.toByteArray()
        assertEquals(xmlPayload.decodeToString(), PureXzSource(Buffer().write(shaXz)).buffer().readUtf8())

        // Flip a byte inside the SHA-256 check field (immediately before index/footer).
        val tampered = shaXz.copyOf()
        tampered[tampered.size - 30] = (tampered[tampered.size - 30].toInt() xor 0xFF).toByte()
        assertFailsWith<IOException> { PureXzSource(Buffer().write(tampered)).buffer().readByteArray() }

        // Concatenated XZ streams separated by 4-byte zero stream padding decode cleanly.
        val padded = shaXz + ByteArray(4) + shaXz
        assertEquals(
            xmlPayload.decodeToString() + xmlPayload.decodeToString(),
            PureXzSource(Buffer().write(padded)).buffer().readUtf8(),
        )

        // Reject stream whose LZMA2 dictionary exceeds maxDictBytes.
        val bigDictOut = ByteArrayOutputStream()
        XZOutputStream(bigDictOut, LZMA2Options(3), XZ.CHECK_CRC32).use { it.write(xmlPayload) }
        assertFailsWith<IOException> {
            PureXzSource(Buffer().write(bigDictOut.toByteArray()), maxDictBytes = 64 * 1024).buffer().readByteArray()
        }

        // P0-15 / P1-44: PureXmltvPullParser caps tag names (256), caps attr values (8192), handles DTD comment apostrophes.
        val giantTag = "<" + "a".repeat(300) + "/>"
        assertFailsWith<IOException> {
            PureXmltvPullParser(StreamingXmlCharReader(Buffer().writeUtf8(giantTag), XmlDecodedEncoding.Utf8)).parse(
                object : XmltvPullCallbacks {
                    override fun onStartElement(
                        tagLower: String, attrId: String?, attrChannel: String?, attrStart: String?,
                        attrStop: String?, attrSrc: String?, attrCatchupId: String?, attrSystem: String?,
                    ) = Unit
                    override fun onCharacters(text: String) = Unit
                    override fun onEndElement(tagLower: String) = Unit
                },
            )
        }

        var observedAttrId: String? = null
        val giantAttrXml = """<!DOCTYPE tv [ <!-- It's a DTD comment --> <!ELEMENT tv ANY> ]><tv><channel id="${"x".repeat(12_000)}"><display-name>One</display-name></channel></tv>"""
        PureXmltvPullParser(StreamingXmlCharReader(Buffer().writeUtf8(giantAttrXml), XmlDecodedEncoding.Utf8)).parse(
            object : XmltvPullCallbacks {
                override fun onStartElement(
                    tagLower: String, attrId: String?, attrChannel: String?, attrStart: String?,
                    attrStop: String?, attrSrc: String?, attrCatchupId: String?, attrSystem: String?,
                ) {
                    if (tagLower == "channel") observedAttrId = attrId
                }
                override fun onCharacters(text: String) = Unit
                override fun onEndElement(tagLower: String) = Unit
            },
        )
        assertEquals(8_192, observedAttrId?.length)

        // P0-15 / P2-31: PureJsonReader enforces nesting depth 256, maxStringChars, zero-alloc skipValue, & lenient trailing commas.
        val deepJson = "[".repeat(260) + "]".repeat(260)
        assertFailsWith<IOException> {
            PureJsonReader(Buffer().writeUtf8(deepJson), lenient = true).use { reader ->
                repeat(260) { reader.beginArray() }
            }
        }

        val bigStrJson = """{"skip":"${"z".repeat(500)}","keep":"ok","list":[1,2,],}"""
        PureJsonReader(Buffer().writeUtf8(bigStrJson), lenient = true, maxStringChars = 32).use { reader ->
            reader.beginObject()
            assertEquals("skip", reader.nextName())
            reader.skipValue() // zero-alloc skip bypasses maxStringChars
            assertEquals("keep", reader.nextName())
            assertEquals("ok", reader.nextString())
            assertEquals("list", reader.nextName())
            reader.beginArray()
            assertEquals("1", reader.nextString())
            assertEquals("2", reader.nextString())
            assertFalse(reader.hasNext())
            reader.endArray()
            assertFalse(reader.hasNext())
            reader.endObject()
        }
        assertFailsWith<IOException> {
            PureJsonReader(Buffer().writeUtf8("""{"big":"${"a".repeat(100)}"}"""), lenient = true, maxStringChars = 32).use { reader ->
                reader.beginObject()
                reader.nextName()
                reader.nextString()
            }
        }
    }

    @Test
    fun m3uHardeningFixesTruncatedUtf8CatchupClearKeyInsecureHeadersAndLanLogoPin() {
        val ctx = UrlRedactionContext(sourceId = "src_m3u")

        // P1-43: Truncated multibyte UTF-8 at EOF finishes cleanly without spinning.
        val truncatedBytes = "#EXTM3U\n#EXTINF:-1,Chan ".encodeToByteArray() + byteArrayOf(0xE2.toByte(), 0x82.toByte())
        val truncResult = M3uStreamParser.parse(Buffer().write(truncatedBytes), ctx, allowPrivateLan = false)
        assertEquals(0, truncResult.candidates.size)

        // P1-43: Catchup-source validation, ClearKey syntax validation, & LAN artwork pin scoping.
        val m3u = """
            #EXTM3U
            #EXTINF:-1 tvg-logo="http://192.168.1.50:8080/good.png" catchup="default" catchup-days="3" catchup-source="//evil.example/a",Bad SchemeRel Catchup
            https://cdn.example.com/live/1.ts
            #EXTINF:-1 tvg-logo="http://192.168.1.99:8080/evil.png" catchup="default" catchup-days="3" catchup-source="file:///etc/passwd",Bad File Catchup
            https://cdn.example.com/live/2.ts
            #EXTINF:-1 catchup="default" catchup-days="3" catchup-source="?utc={utc}",Good Relative Catchup
            https://cdn.example.com/live/3.ts
            #KODIPROP:inputstream.adaptive.license_type=clearkey
            #KODIPROP:inputstream.adaptive.license_key=file:///etc/passwd
            #EXTINF:-1,Bad ClearKey File Scheme
            https://cdn.example.com/live/4.ts
            #KODIPROP:inputstream.adaptive.license_type=clearkey
            #KODIPROP:inputstream.adaptive.license_key=not a valid clearkey
            #EXTINF:-1,Bad ClearKey Garbage
            https://cdn.example.com/live/5.ts
            #KODIPROP:inputstream.adaptive.license_type=clearkey
            #KODIPROP:inputstream.adaptive.license_key=00112233445566778899aabbccddeeff:ffeeddccbbaa99887766554433221100
            #EXTINF:-1,Good ClearKey Hex
            https://cdn.example.com/live/6.ts
        """.trimIndent()
        val parsed = M3uStreamParser.parse(
            text = m3u,
            redactionCtx = ctx,
            allowPrivateLan = true,
            lanOrigin = LanArtworkOriginPolicy.pinOf("192.168.1.50", 8080),
        )
        assertEquals(6, parsed.candidates.size)
        assertEquals("http://192.168.1.50:8080/good.png", parsed.candidates[0].logoUrl)
        assertEquals("", parsed.candidates[0].catchupSource)
        assertEquals("", parsed.candidates[1].logoUrl)
        assertEquals("", parsed.candidates[1].catchupSource)
        assertEquals("?utc={utc}", parsed.candidates[2].catchupSource)
        assertEquals("", parsed.candidates[3].drmLicenseRef)
        assertEquals("", parsed.candidates[4].drmLicenseRef)
        assertEquals("00112233445566778899aabbccddeeff:ffeeddccbbaa99887766554433221100", parsed.candidates[5].drmLicenseRef)

        // P1-43: HTTP live entries carrying cookie/custom headers increment insecureLiveEntries.
        val insecureM3u = """
            #EXTM3U
            #EXTVLCOPT:http-cookie=session=secret123
            #EXTINF:-1,Insecure Cookie Live
            http://cdn.example.com/live/9.ts
        """.trimIndent()
        val stats = M3uStreamParser.parseStreaming(text = insecureM3u, redactionCtx = ctx, allowPrivateLan = false) {}
        assertEquals(1, stats.insecureLiveEntries)
    }

    @Test
    fun xmltvHardeningGuardsTier1FallbackWhitespaceTitlesAndUnmatchedStats() {
        // P1-44: Whitespace-only <title> does not lock; Tier-1 fallback cannot hijack declared channel; late unmatched increments counter.
        val xml = """
            <?xml version="1.0" encoding="UTF-8"?>
            <tv>
              <channel id="espn.us"><display-name>ESPN</display-name></channel>
              <channel id="other.feed"><display-name>ESPN</display-name></channel>
              <programme channel="espn.us" start="20260615180000 +0000" stop="20260615190000 +0000">
                <title>   </title>
                <title>Real SportsCenter</title>
              </programme>
              <programme channel="other.feed" start="20260615180000 +0000" stop="20260615190000 +0000">
                <title>Hijack Attempt</title>
              </programme>
              <programme channel="late.unknown" start="20260615180000 +0000" stop="20260615190000 +0000">
                <title>Unmatched Late Show</title>
              </programme>
              <channel id="late.unknown"><display-name>Completely Unknown</display-name></channel>
            </tv>
        """.trimIndent()

        val programs = mutableListOf<EpgProgramEntity>()
        val stats = XmltvStreamParser.parseAndStreamBatches(
            source = Buffer().writeUtf8(xml),
            sourceId = "src_stage_1",
            activeTvgIdsLower = setOf("espn.us"),
            displayNameToTvgIdLower = mapOf("espn" to "espn.us"),
            windowStartEpochSec = 0L,
            windowEndEpochSec = 2_000_000_000L,
            canonicalSourceId = "src_real",
        ) { programs.addAll(it) }

        assertEquals(listOf("Real SportsCenter"), programs.map { it.title })
        assertTrue(stats.programsUnmatchedChannel >= 1)
    }

    @Test
    fun xtreamHardeningValidatesEpisodeIdDefaultsAuthToZeroSupportsPhpMapsAndIsoEpg() {
        // P1-43: Missing auth field defaults to 0 (unauthenticated / inactive).
        assertFalse(XtreamClient.parseAccountInfo(Buffer().writeUtf8("{}")).active)
        assertFalse(XtreamClient.parseAccountInfo(Buffer().writeUtf8("""{"user_info":{"status":"Active"}}""")).active)
        assertTrue(XtreamClient.parseAccountInfo(Buffer().writeUtf8("""{"user_info":{"auth":1,"status":"Active"}}""")).active)

        // P1-43: PHP object-encoded category & live stream maps + LAN artwork pin scoping.
        val cats = XtreamClient.parseCategoriesMap(
            Buffer().writeUtf8("""{"0":{"category_id":"1","category_name":"Sports"}}"""),
        )
        assertEquals(mapOf("1" to "Sports"), cats)

        val live = mutableListOf<MappedChannelCandidate>()
        XtreamClient.parseLiveStreamsStreaming(
            source = Buffer().writeUtf8(
                """{"0":{"stream_id":10,"name":"ESPN","category_id":"1","stream_icon":"http://192.168.1.50:8080/espn.png"},"1":{"stream_id":11,"name":"CNN","category_id":"1","stream_icon":"http://192.168.1.99:8080/cnn.png"}}""",
            ),
            categoriesById = cats,
            lanOrigin = LanArtworkOriginPolicy.pinOf("192.168.1.50", 8080),
        ) { live.add(it) }
        assertEquals(2, live.size)
        assertEquals("http://192.168.1.50:8080/espn.png", live[0].logoUrl)
        assertEquals("", live[1].logoUrl)

        // P1-43: Flat episodes array + epId strict allowlist rejecting path traversal / pipe injection.
        val seriesItem = VodCatalogItem(
            id = "ser_1", sourceId = "src_xc", kind = VodKind.SERIES,
            title = "Series", categoryId = "1", categoryName = "Drama",
        )
        val detail = XtreamClient.parseSeriesInfo(
            source = Buffer().writeUtf8(
                """{"episodes":[{"id":"../evil","season":1,"episode_num":1,"title":"Bad Traversal"},{"id":"12|hdr","season":1,"episode_num":2,"title":"Bad Pipe"},{"id":"ep_101","season":1,"episode_num":3,"title":"Good Ep","container_extension":"mp4"}]}""",
            ),
            item = seriesItem,
        )
        val eps = detail.seasons[1].orEmpty()
        assertEquals(1, eps.size)
        assertEquals("Good Ep", eps.single().title)
        assertEquals("xtream:series:ep_101.mp4", eps.single().streamRef)

        // P2-27: Avoid mangling short unpadded plain titles ("M3U8", "M2M2") while decoding real Base64 + ISO EPG fallback.
        assertEquals("M3U8", XtreamClient.decodeXtreamBase64OrPlain("M3U8"))
        assertEquals("M2M2", XtreamClient.decodeXtreamBase64OrPlain("M2M2"))
        assertEquals("SportsCenter", XtreamClient.decodeXtreamBase64OrPlain("U3BvcnRzQ2VudGVy"))

        val shortEpg = XtreamClient.parseShortEpg(
            source = Buffer().writeUtf8(
                """{"epg_listings":{"0":{"title":"U3BvcnRzQ2VudGVy","description":"TGl2ZQ==","start":"2026-06-15 18:00:00","end":"2026-06-15 19:00:00"}}}""",
            ),
            sourceId = "src_xc",
            fallbackTvgIdLower = "espn.us",
        )
        assertEquals(1, shortEpg.size)
        assertEquals("SportsCenter", shortEpg.single().title)
        assertEquals(3600L, shortEpg.single().endEpochSec - shortEpg.single().startEpochSec)
    }

    @Test
    fun shortEpgWallClockTimesUseTheServerZoneUnlessTheRowNamesItsOwn() {
        fun startOf(fields: String, zone: String): Long = XtreamClient.parseShortEpg(
            source = Buffer().writeUtf8("""{"epg_listings":[{"title":"Evening Show",$fields}]}"""),
            sourceId = "src_xc",
            fallbackTvgIdLower = "one",
            serverTimezone = zone,
        ).single().startEpochSec

        fun utc(text: String): Long = java.time.Instant.parse(text).epochSecond

        val summer = """"start":"2026-07-01 20:00:00","end":"2026-07-01 21:00:00""""
        assertEquals(utc("2026-07-01T18:00:00Z"), startOf(summer, "Europe/Berlin"))
        assertEquals(utc("2026-07-01T20:00:00Z"), startOf(summer, ""))
        assertEquals(utc("2026-07-01T20:00:00Z"), startOf(summer, "Not/AZone"))
        assertEquals(
            utc("2026-01-01T19:00:00Z"),
            startOf(""""start":"2026-01-01 20:00:00","end":"2026-01-01 21:00:00"""", "Europe/Berlin"),
        )
        assertEquals(
            utc("2026-07-02T00:00:00Z"),
            startOf(""""start":"2026-07-01T20:00:00-04:00","end":"2026-07-01T21:00:00-04:00"""", "Europe/Berlin"),
        )
        val stamp = utc("2026-07-01T15:00:00Z")
        assertEquals(
            stamp,
            startOf("""$summer,"start_timestamp":"$stamp","stop_timestamp":"${stamp + 3_600L}"""", "Europe/Berlin"),
        )
    }

    @Test
    fun hdHomeRunPinsStreamHostRejectsUserinfoAndValidatesDiscoveryCrc32() {
        val client = HdHomeRunClient()
        val info = HdHomeRunDiscoverInfo(friendlyName = "HDHR", deviceId = "12345678", tunerCount = 2)
        val entries = listOf(
            HdHomeRunLineupEntry(guideNumber = "2.1", guideName = "CBS", url = "http://192.168.1.40:5004/auto/v2.1", hd = 1),
            HdHomeRunLineupEntry(guideNumber = "5.1", guideName = "CrossHost", url = "http://192.168.1.99:5004/auto/v5.1", hd = 1),
            HdHomeRunLineupEntry(guideNumber = "7.1", guideName = "Userinfo", url = "http://user:pass@192.168.1.40:5004/auto/v7.1", hd = 1),
        )
        val mapped = client.mapLineupEntries("192.168.1.40", info, entries)
        assertEquals(1, mapped.candidates.size)
        assertEquals("http://192.168.1.40:5004/auto/v2.1", mapped.candidates.single().streamRef)

        // P1-46 / P3-10: Build a valid 0x0003 discovery reply signed with IEEE CRC32, then verify tamper rejection.
        val replyBody = byteArrayOf(0x00, 0x03, 0x00, 0x06, 0x01, 0x04, 0x00, 0x00, 0x00, 0x01)
        val crc = Crc32Util.computeUnsigned(replyBody)
        val packet = ByteArray(replyBody.size + 4)
        replyBody.copyInto(packet)
        packet[replyBody.size] = (crc and 0xFF).toByte()
        packet[replyBody.size + 1] = ((crc ushr 8) and 0xFF).toByte()
        packet[replyBody.size + 2] = ((crc ushr 16) and 0xFF).toByte()
        packet[replyBody.size + 3] = ((crc ushr 24) and 0xFF).toByte()

        assertTrue(HdHomeRunClient.isDiscoveryReplyPacket(packet, packet.size))
        val badCrc = packet.copyOf().also { it[it.lastIndex] = (it[it.lastIndex].toInt() xor 0x01).toByte() }
        assertFalse(HdHomeRunClient.isDiscoveryReplyPacket(badCrc, badCrc.size))
        assertFalse(HdHomeRunClient.isDiscoveryReplyPacket(packet, packet.size - 1))
    }

    @Test
    fun stalkerHardeningStripsFfrtEnforcesDowngradeReauthsOnJsonErrorPaginatesEpisodesAndStreamsChannels(): Unit = runBlocking {
        val handshakes = AtomicInteger(0)
        val channelAttempts = AtomicInteger(0)
        val http = mockedPublicIptvClient { req ->
            val action = req.url.queryParameter("action").orEmpty()
            val page = req.url.queryParameter("p").orEmpty()
            val cmd = req.url.queryParameter("cmd").orEmpty()
            when (action) {
                "handshake" -> {
                    val n = handshakes.incrementAndGet()
                    jsonResponse(req, """{"js":{"token":"tok_$n"}}""")
                }
                "get_profile" -> jsonResponse(req, """{"js":{"id":"1","blocked":"0"}}""")
                "get_genres" -> jsonResponse(req, """{"js":[{"id":"1","title":"News"}]}""")
                "get_all_channels" -> {
                    if (channelAttempts.incrementAndGet() == 1) {
                        jsonResponse(req, """{"text":"Authorization failed"}""")
                    } else {
                        jsonResponse(
                            req,
                            """{"js":{"data":[{"id":"10","name":"BBC","number":"1","tv_genre_id":"1","cmd":"ffrt http://cdn.example/1","logo":"https://cdn.example/bbc.png"}]}}""",
                        )
                    }
                }
                "get_ordered_list" -> {
                    when (page) {
                        "1" -> jsonResponse(req, """{"js":{"total_items":"2","max_page_items":"1","data":[{"id":"e1","name":"Ep 1","series_number":"1","cmd":"cmd1"}]}}""")
                        else -> jsonResponse(req, """{"js":{"total_items":"2","max_page_items":"1","data":[{"id":"e2","name":"Ep 2","series_number":"2","cmd":"cmd2"}]}}""")
                    }
                }
                "create_link" -> {
                    val outCmd = if (cmd == "downgrade") {
                        "FFMPEG http://portal.example/live/1.ts?token=secret123"
                    } else {
                        "ffrt2 https://portal.example/live/1.ts"
                    }
                    jsonResponse(req, """{"js":{"cmd":"$outCmd"}}""")
                }
                else -> jsonResponse(req, """{"js":{}}""")
            }
        }
        val portal = StalkerPortal(
            secrets = SourceSecrets(portalUrl = "https://portal.example/portal.php", portalMac = "00:1A:79:11:22:33"),
            agent = "DialbirdTest/1.0",
            httpClient = http,
        )
        portal.connectAsync()
        assertEquals(1, handshakes.get())

        val channels = mutableListOf<MappedChannelCandidate>()
        portal.channelsAsync { cand, _ -> channels.add(cand) }
        assertEquals(2, handshakes.get()) // re-authenticated on HTTP 200 {"text":"Authorization failed"}
        assertEquals(1, channels.size)
        assertEquals("BBC", channels.single().title)

        val detail = portal.vodSeriesEpisodesAsync(
            VodCatalogItem(
                id = "s1", sourceId = "src_st", kind = VodKind.SERIES,
                title = "Show", categoryId = "1", categoryName = "Drama", providerItemId = "99",
            ),
        )
        assertEquals(listOf("Ep 1", "Ep 2"), detail.seasons[1]?.map { it.title })

        val tuned = portal.tuneAsync("good")
        assertEquals("https://portal.example/live/1.ts", tuned.url)

        assertFailsWith<CredentialTransportException> {
            portal.tuneAsync("downgrade")
        }
    }

    @Test
    fun dispatcharrClientAndDvrHardeningCoversVersionValidationDvrAccessSessionRefreshPaginationAndSubpathHls(): Unit = runBlocking {
        // P2-27: DispatcharrClient.fetchVersionAsync rejects empty/missing version JSON.
        val emptyVersionClient = DispatcharrClient(mockedPublicIptvClient { req -> jsonResponse(req, "{}") })
        val cfgRoot = DispatcharrConfig(baseUrl = "https://dispatcharr.example")
        assertFailsWith<IOException> { emptyVersionClient.fetchVersionAsync(cfgRoot) }

        val validVersionClient = DispatcharrClient(mockedPublicIptvClient { req -> jsonResponse(req, """{"version":"0.34.1"}""") })
        assertEquals("0.34.1", validVersionClient.fetchVersionAsync(cfgRoot))

        // P1-44: Case-insensitive dvr_access normalization + CRLF auth sanitization + strict HTTPS playback header guard.
        assertEquals(
            DispatcharrDvrPrivilege.NONE,
            DispatcharrDvrPermissionPolicy.parseUserCapability("""{"user_level":1,"custom_properties":{"dvr_access":"None"}}""").privilege,
        )
        assertEquals(
            DispatcharrDvrPrivilege.MANAGE,
            DispatcharrDvrPermissionPolicy.parseUserCapability("""{"user_level":1,"custom_properties":{"dvr_access":"MANAGE"}}""").privilege,
        )
        assertFalse("\r" in DispatcharrDvrClient.formatAuthHeaderValue("tok\r\nEvil: 1"))
        assertFalse("\n" in DispatcharrDvrClient.formatAuthHeaderValue("tok\r\nEvil: 1"))

        val prevStrict = StreamUrlResolver.isStrictHttpsCredentialsEnabled()
        try {
            StreamUrlResolver.setStrictHttpsCredentialsEnabled(true)
            val httpCfg = DispatcharrConfig(baseUrl = "http://192.168.1.50:9191")
            assertTrue(
                DispatcharrDvrClient.buildAuthorizedPlaybackHeaders(
                    httpCfg,
                    "http://192.168.1.50:9191/api/channels/recordings/1/file/",
                    SourceSecrets(dispatcharrApiToken = "tok_lan"),
                ).isEmpty(),
            )
            val dvrStrict = DispatcharrDvrClient(mockedPublicIptvClient { req -> jsonResponse(req, "{}") })
            assertFailsWith<CredentialTransportException> {
                dvrStrict.listRecordings(
                    httpCfg,
                    SourceSecrets(dispatcharrApiUsername = "u", dispatcharrApiPassword = "p"),
                )
            }
        } finally {
            StreamUrlResolver.setStrictHttpsCredentialsEnabled(prevStrict)
        }

        // P1-44: Single JWT refresh carried across pages + reverse-proxy http:// next upgrade + STOPPED bytes_written + subpath HLS.
        val cfgSubpath = DispatcharrConfig(baseUrl = "https://dispatcharr.example/dispatcharr")
        val loginCalls = AtomicInteger(0)
        val dvrHttp = mockedPublicIptvClient { req ->
            val path = req.url.encodedPath
            when {
                path.endsWith("/api/accounts/token/") -> {
                    loginCalls.incrementAndGet()
                    jsonResponse(req, """{"access":"fresh_jwt"}""")
                }
                req.header("Authorization") != "Bearer fresh_jwt" -> jsonResponse(req, """{"detail":"expired"}""", code = 401)
                req.url.queryParameter("page") == "2" -> jsonResponse(
                    req,
                    """{"next":null,"results":[{"id":2,"channel":10,"start_time":"2026-06-15T18:00:00Z","end_time":"2026-06-15T19:00:00Z","status":"stopped","custom_properties":{"bytes_written":0}}]}""",
                )
                else -> jsonResponse(
                    req,
                    """{"next":"http://dispatcharr.example/dispatcharr/api/channels/recordings/?page=2","results":[{"id":1,"channel":10,"start_time":"2026-06-15T17:00:00Z","end_time":"2026-06-15T18:00:00Z","status":"stopped","file_url":"/api/channels/recordings/1/hls/index.m3u8"}]}""",
                )
            }
        }
        val dvrClient = DispatcharrDvrClient(dvrHttp)
        val recs = dvrClient.listRecordings(
            cfg = cfgSubpath,
            secrets = SourceSecrets(dispatcharrApiToken = "stale_jwt", dispatcharrApiUsername = "u", dispatcharrApiPassword = "p"),
        )
        assertEquals(1, loginCalls.get())
        assertEquals(2, recs.size)
        assertEquals("https://dispatcharr.example/dispatcharr/api/channels/recordings/1/hls/index.m3u8", recs[0].fileUrl)
        assertEquals("", recs[1].fileUrl)

        // P2-22: Pre-indexed DispatcharrChannelMatcher resolves deterministically.
        val uuid = "11111111-2222-3333-4444-555555555555"
        val serverChannels = listOf(DispatcharrServerChannel(id = 77, uuid = uuid, channelNumber = "7", name = "Seven"))
        val chEntity = ChannelEntity(
            channelId = SmartChannelMapper.makeDeterministicChannelId("src_dsp", "dsp:$uuid"),
            sourceId = "src_dsp",
            streamRef = "https://dispatcharr.example/proxy/ts/stream/$uuid",
            title = "Seven",
        )
        assertEquals(77, DispatcharrChannelMatcher.resolveServerChannelId(chEntity, serverChannels))

        // P1-47: Distinct Dispatcharr servers are NOT redundant failover hops; same Dispatcharr server IS.
        val types = mapOf("dsp1" to SourceType.DISPATCHARR.name, "dsp2" to SourceType.DISPATCHARR.name)
        val d1 = ChannelEntity(channelId = "a", sourceId = "dsp1", streamRef = "u1", title = "NBC")
        val d1Same = ChannelEntity(channelId = "b", sourceId = "dsp1", streamRef = "u2", title = "NBC")
        val d2Other = ChannelEntity(channelId = "c", sourceId = "dsp2", streamRef = "u3", title = "NBC")
        assertTrue(DispatcharrFailoverPolicy.isRedundantHop(d1, d1Same, types))
        assertFalse(DispatcharrFailoverPolicy.isRedundantHop(d1, d2Other, types))
    }

    @Test
    fun parallelDispatcharrCallsShareOneSignInPerAccount(): Unit = runBlocking {
        val cfg = DispatcharrConfig(baseUrl = "https://dispatcharr.example")
        val logins = AtomicInteger(0)
        val refusals = java.util.concurrent.CountDownLatch(2)
        val valid = java.util.concurrent.atomic.AtomicReference("")
        val client = DispatcharrDvrClient(mockedPublicIptvClient { req ->
            when {
                req.url.encodedPath.endsWith("/api/accounts/token/") -> {
                    valid.set("jwt${logins.incrementAndGet()}")
                    jsonResponse(req, """{"access":"${valid.get()}"}""")
                }
                req.header("Authorization") == "Bearer ${valid.get()}" -> jsonResponse(req, """{"results":[]}""")
                else -> {
                    refusals.countDown()
                    refusals.await(10, java.util.concurrent.TimeUnit.SECONDS)
                    jsonResponse(req, "{}", code = 401)
                }
            }
        })
        val secrets = SourceSecrets(dispatcharrApiToken = "stale", dispatcharrApiUsername = "u", dispatcharrApiPassword = "p")
        val issued = java.util.concurrent.CopyOnWriteArrayList<String>()
        List(2) { async(Dispatchers.IO) { client.listRecordings(cfg, secrets) { issued += it } } }.awaitAll()
        assertEquals(1, logins.get())
        assertEquals(listOf("jwt1", "jwt1"), issued)

        // The shared token can expire too, and another password never borrows it.
        valid.set("expired")
        client.listRecordings(cfg, secrets)
        assertEquals(2, logins.get())
        client.listRecordings(cfg, secrets.copy(dispatcharrApiToken = "", dispatcharrApiPassword = "changed"))
        assertEquals(3, logins.get())
    }

    @Test
    fun l236_dispatcharrPaginationRejectsCrossOriginNextUrl(): Unit = runBlocking {
        val cfg = DispatcharrConfig(baseUrl = "https://dispatcharr.example")
        val secrets = SourceSecrets(dispatcharrApiToken = "tok-valid")
        for (badNext in listOf("https://evil.example/api/channels/recordings/?page=2", "https://dispatcharr.example:9443/api/channels/recordings/?page=2")) {
            val requestedUrls = mutableListOf<String>()
            val http = mockedPublicIptvClient { req ->
                requestedUrls.add(req.url.toString())
                jsonResponse(req, """{"next":"$badNext","results":[]}""")
            }
            val client = DispatcharrDvrClient(http)
            val err = assertFailsWith<IOException> {
                client.listRecordings(cfg = cfg, secrets = secrets)
            }
            assertEquals("Invalid Dispatcharr pagination origin", err.message)
            assertEquals(1, requestedUrls.size)
        }
    }

    @Test
    fun guideHealthM3uStorageAndMappingPoliciesRemediations() {
        // P2-24: GuideHealthPolicy surfaces GUIDE_STALE when live totalGuidePrograms == 0 after a prior sync.
        val src = PlaylistSourceEntity(
            id = "s1", name = "Main", sourceType = SourceType.M3U_PLAYLIST.name,
            classificationMode = ClassificationMode.CURATED_PASSTHROUGH.name,
            lastSyncEpochSec = 1_700_000_000L, lastSyncEpgCount = 500,
        )
        val entry = SourceGuideHealthEntry(
            sourceId = "s1", sourceName = "Main", epgConfigured = true,
            lastGuideSuccessEpochSec = 1_700_000_000L, programsKept = 500,
        )
        val summary = GuideHealthPolicy.evaluate(
            enabledSources = listOf(src),
            entriesBySourceId = mapOf("s1" to entry),
            extraEpgSources = emptyList(),
            totalVisibleChannels = 20,
            totalGuidePrograms = 0,
            isSyncing = false,
            nowEpochSec = 1_700_000_100L,
        )
        assertEquals(GuideHealthStatus.GUIDE_STALE, summary.status)
        assertTrue(summary.shouldShowBanner)

        // P1-07 / P2-31: M3uChannelStorage migrates legacy plaintext streamRef and disambiguates generic /playlist.m3u8 by host.
        val key = StreamFieldCipher.newKey()
        val secrets = SourceSecrets(streamStorageKey = key)
        val legacyPrior = listOf(
            StoredStreamIdentity("ch_legacy", "https://cdn1.example.com/live/101.ts?token=old", "n1", "News", "News"),
        )
        val storage = M3uChannelStorage(legacyPrior, secrets)
        val migrated = storage.prepare(
            ChannelEntity("ch_new", "s1", "https://cdn1.example.com/live/101.ts?token=new", tvgId = "n1", title = "News", rawGroup = "News"),
        )
        assertEquals("ch_legacy", migrated.channelId)
        val genA = storage.prepare(ChannelEntity("g1", "s1", "https://cdn1.example.com/playlist.m3u8", title = "Generic", rawGroup = "TV"))
        val genB = storage.prepare(ChannelEntity("g2", "s1", "https://cdn2.example.com/playlist.m3u8", title = "Generic", rawGroup = "TV"))
        assertNotEquals(genA.channelId, genB.channelId)

        // P1-46 / P1-47 / P2-31: SmartChannelMapper failover guard, Dispatcharr catch-up preservation, lowercase copy prefix.
        val sMap = mapOf(
            "s1" to PlaylistSourceEntity("s1", "S1", SourceType.M3U_PLAYLIST.name, ClassificationMode.CURATED_PASSTHROUGH.name, priority = 0),
            "s2" to PlaylistSourceEntity("s2", "S2", SourceType.M3U_PLAYLIST.name, ClassificationMode.CURATED_PASSTHROUGH.name, priority = 1),
        )
        val target = ChannelEntity("t", "s1", "u1", title = "ESPN", canonicalKey = "lin:ESPN", secondaryNetworkKey = "")
        val unrelated = ChannelEntity("u", "s2", "u2", title = "Cooking Network", canonicalKey = "lin:COOKING", secondaryNetworkKey = "")
        assertTrue(SmartChannelMapper.selectFailoverPeers(target, listOf(unrelated), sMap).isEmpty())
        assertEquals("cnn", SmartChannelMapper.normalizeCopyFallbackKey("us| cnn hd"))

        val dspSrc = PlaylistSourceEntity("dsp", "DSP", SourceType.DISPATCHARR.name, ClassificationMode.CURATED_PASSTHROUGH.name)
        val dspMapped = SmartChannelMapper.mapDispatcharrCandidate(
            dspSrc,
            MappedChannelCandidate(
                streamRef = "https://dsp.example/1.ts",
                tvgId = "1",
                tvgName = "NBC",
                title = "NBC",
                rawGroup = "Locals",
                channelNumber = 4,
                logoUrl = "",
                hasCatchup = true,
                catchupType = "append",
                catchupDays = 3,
                catchupSource = "?utc={utc}",
                catchupCorrectionMinutes = 30,
            ),
        )
        assertTrue(dspMapped.hasCatchup)
        assertEquals("append", dspMapped.catchupType)
        assertEquals(3, dspMapped.catchupDays)
        assertEquals("?utc={utc}", dspMapped.catchupSource)
        assertEquals(30, dspMapped.catchupCorrectionMinutes)

        // P2-31: CatalogSortPolicy promotes highest-ranked standby peer instead of arbitrary first.
        val visHidden = ChannelEntity("v1", "s1", "u1", title = "ESPN", bucket = "Sports", canonicalKey = "lin:ESPN", visibility = "visible")
        val lowStandby = ChannelEntity("st_low", "s2", "u2", title = "ESPN SD", bucket = "Sports", canonicalKey = "lin:ESPN", visibility = "standby", fpsTier = 1, heightPx = 720)
        val highStandby = ChannelEntity("st_hi", "s1", "u3", title = "ESPN 4K", bucket = "Sports", canonicalKey = "lin:ESPN", visibility = "standby", fpsTier = 2, heightPx = 2160)
        val (sortedVis, _) = CatalogSortPolicy.filterAndSortVisible(
            allEnabled = listOf(visHidden, lowStandby, highStandby),
            hiddenGroups = emptySet(),
            groupPrefs = emptyMap(),
            channelPrefs = mapOf("v1" to com.dialbird.app.data.db.ChannelPrefEntity(channelId = "v1", hidden = true)),
            sourcePriorityById = mapOf("s1" to 0, "s2" to 5),
        )
        assertEquals(listOf("st_hi"), sortedVis.map { it.channelId })

        // P2-31: ChannelGrouping Edit.Reset cleans up orphaned rules even when byId no longer contains the primary.
        val gA = ChannelEntity("one", "s1", "r1", title = "One", bucket = "TV", canonicalKey = "k1")
        val gB = ChannelEntity("two", "s2", "r2", title = "Two", bucket = "TV", canonicalKey = "k2")
        val eligible = setOf("s1", "s2")
        val merged = assertNotNull(ChannelGrouping.EMPTY.edited(Edit.Merge("one", "two"), mapOf("one" to gA, "two" to gB), eligible))
        val orphanReset = assertNotNull(merged.edited(Edit.Reset("one"), emptyMap(), eligible))
        assertTrue(orphanReset.isEmpty)

        // P2-31: CountryChannelFilter VALID_ISO_2 fallback with strict delimiter & media-token guards.
        assertEquals("IS", CountryChannelFilter.detectFromTitle("IS| RUV"))
        assertEquals("IS", CountryChannelFilter.detectFromTvgId("ruv.is"))
        assertNull(CountryChannelFilter.detectFromTitle("IS THE NEWS"))
        assertNull(CountryChannelFilter.detectFromTitle("SD| ESPN"))
        assertNull(CountryChannelFilter.detectFromTvgId("pluto.tv"))

        // P2-31: SportsReplayFilter allows non-boxing matchups with (YYYY) in replay/league categories while rejecting movies.
        assertTrue(SportsReplayFilter.isReplayItem("NBA Replays", "Lakers vs Celtics (2025)"))
        assertFalse(SportsReplayFilter.isReplayItem("Sports", "Ford v Ferrari (2019)"))

        // P2-31: TitleOptimizer applies word boundaries to multi-word custom tokens.
        val multiWordOpt = TitleOptimizer.compile(
            TitleOptimizerConfig(enabled = true, stripCountryPrefixes = false, words = listOf("Live TV")),
        )
        assertEquals("ESPN", multiWordOpt.clean("ESPN Live TV"))
        assertEquals("ALive TVStation", multiWordOpt.clean("ALive TVStation"))
    }
}
