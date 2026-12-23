package com.dialbird.app.data.ingest

import com.dialbird.app.data.config.PlatformCrypto
import com.dialbird.app.data.config.SourceSecretProvider
import com.dialbird.app.data.config.SourceSecrets
import com.dialbird.app.data.config.StreamFieldCipher
import com.dialbird.app.data.config.UrlRedactionContext
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.ClassificationMode
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.db.SourceType
import com.dialbird.app.data.db.StoredStreamIdentity
import com.dialbird.app.data.mapping.SmartChannelMapper
import com.dialbird.app.data.net.ParsedHttpUrl
import com.dialbird.app.sports.MetroRegionConfig
import com.dialbird.app.sports.UserMarketPrefs
import java.nio.file.Files
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.test.runTest
import okhttp3.Dns
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody
import okio.Buffer
import okio.IOException
import okio.Source
import okio.Timeout
import okio.buffer

class Wave1BIngestAndNetRemediationTest {

    @Test
    fun dispatcharrChannelMatcherMatchesSealedProxyAndXcChannelsDeterministically() {
        val proxyUuid = "11111111-2222-3333-4444-555555555555"
        val xcUuid = "aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee"
        val serverChannels = listOf(
            DispatcharrServerChannel(id = 42, uuid = proxyUuid.uppercase(), channelNumber = "5.1", name = "Renamed Five", tvgId = "other.id"),
            DispatcharrServerChannel(id = 99, uuid = xcUuid, channelNumber = "9", name = "Shared Name", tvgId = ""),
            DispatcharrServerChannel(id = 100, uuid = "bbbbbbbb-bbbb-cccc-dddd-eeeeeeeeeeee", channelNumber = "9", name = "Shared Name", tvgId = ""),
        )
        val cipher = StreamFieldCipher(StreamFieldCipher.newKey())

        val sealedProxyChannel = ChannelEntity(
            channelId = SmartChannelMapper.makeDeterministicChannelId("src_dsp", "dsp:$proxyUuid"),
            sourceId = "src_dsp",
            streamRef = cipher.seal("http://192.168.1.50:9191/proxy/ts/stream/$proxyUuid"),
            title = "Local Title Changed",
            tvgId = "local.only",
            channelNumber = 999,
        )
        val sealedXcChannel = ChannelEntity(
            channelId = SmartChannelMapper.makeDeterministicChannelId("src_dsp", "dsp:xc:99"),
            sourceId = "src_dsp",
            streamRef = cipher.seal("http://192.168.1.50:9191/live/user/pass/99.ts"),
            title = "Shared Name",
            channelNumber = 9,
        )

        assertTrue(sealedProxyChannel.streamRef.startsWith(StreamFieldCipher.PREFIX))
        assertEquals(42, DispatcharrChannelMatcher.resolveServerChannelId(sealedProxyChannel, serverChannels))
        assertEquals(99, DispatcharrChannelMatcher.resolveServerChannelId(sealedXcChannel, serverChannels))
    }

    @Test
    fun smartChannelMapperPreservesStandbyVisibilityDuringReclassification() {
        val source = PlaylistSourceEntity(
            id = "src_local",
            name = "Smart Raw",
            sourceType = SourceType.M3U_PLAYLIST.name,
            classificationMode = ClassificationMode.RAW_PROVIDER_SMART_FILTER.name,
        )
        val ch = ChannelEntity(
            channelId = "ch_standby_fox",
            sourceId = "src_local",
            streamRef = "https://cdn.example.com/fox.ts",
            title = "KDFW FOX 4 Dallas",
            rawGroup = "US Locals",
            bucket = "Hidden US Affiliates",
            visibility = "standby",
            callSign = "",
            sortOrder = 50_000_007,
            canonicalKey = "stale-key",
        )
        val dallasMetro = MetroRegionConfig(
            key = "DALLAS",
            displayName = "Dallas / Fort Worth",
            region = "South",
            cities = listOf("DALLAS"),
            callSigns = mapOf("FOX" to listOf("KDFW")),
        )
        val prefs = UserMarketPrefs(
            primaryMetroKeys = setOf("DALLAS"),
            regionalMetroKeys = emptySet(),
            enabledRegions = setOf("South"),
            allMetros = listOf(dallasMetro),
        )
        val updated = SmartChannelMapper.reclassifyExistingChannels(source, listOf(ch), prefs)
        assertEquals(1, updated.size)
        assertEquals("Local TV", updated.single().bucket)
        assertEquals("standby", updated.single().visibility)
    }

    @Test
    fun pureXmltvPullParserPropagatesTransportIoExceptionInsteadOfReplacementChar() {
        val prefix = "<tv><title>Start".encodeToByteArray() + byteArrayOf(0xF0.toByte())
        val failingSource = object : Source {
            private var sent = false
            override fun read(sink: Buffer, byteCount: Long): Long {
                if (!sent) {
                    sent = true
                    sink.write(prefix)
                    return prefix.size.toLong()
                }
                throw IOException("Simulated socket reset mid-UTF8")
            }

            override fun timeout(): Timeout = Timeout.NONE
            override fun close() = Unit
        }.buffer()

        val reader = StreamingXmlCharReader(failingSource, XmlDecodedEncoding.Utf8)
        assertFailsWith<IOException> {
            PureXmltvPullParser(reader).parse(
                object : XmltvPullCallbacks {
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
                },
            )
        }
    }

    @Test
    fun xmltvChannelAliasIndexNegativeMemoizationClearsOnInterleavedChannelDeclaration() {
        val index = XmltvChannelAliasIndex(
            activeTvgIdsLower = setOf("espn.us"),
            displayNameToTvgIdLower = mapOf("espn" to "espn.us"),
        )
        index.finalizeAliases()

        assertNull(index.targetsForProgramme("late.espn"))
        assertNull(index.targetsForProgramme("late.espn"))

        index.declareChannel("late.espn")
        index.addDisplayName("late.espn", "ESPN")
        assertEquals(listOf("espn.us"), index.targetsForProgramme("late.espn"))
    }

    @Test
    fun parsedHttpUrlBuilderHandlesMalformedPercentEscapesWithoutThrowing() {
        val built = ParsedHttpUrl.Builder()
            .scheme("https")
            .host("example.com")
            .setEncodedPathSegment(0, "bad%ZZseg")
            .build()
        assertEquals(listOf("bad%ZZseg"), built.pathSegments)

        // parseOrNull rejects malformed percent escapes uniformly across path, query, and fragment.
        assertNull(ParsedHttpUrl.parseOrNull("https://example.com/#bad%2G"))
        assertNull(ParsedHttpUrl.parseOrNull("https://example.com/bad%ZZseg"))
        assertNull(ParsedHttpUrl.parseOrNull("https://example.com/live?token=%ZZ"))
        assertEquals("ok frag", ParsedHttpUrl.parseOrNull("https://example.com/#ok%20frag")?.fragment)
        assertEquals("ok%20frag", ParsedHttpUrl.parseOrNull("https://example.com/#ok%20frag")?.encodedFragment)
    }

    @Test
    fun httpRawResponseComputesBodyTextLazilyAndRespectsPrecomputedText() {
        val lazyResp = HttpRawResponse(
            code = 200,
            finalUrl = "https://example.com/test",
            bodyBytes = "hello-lazy".encodeToByteArray(),
        )
        assertEquals("hello-lazy", lazyResp.bodyText)

        val presetResp = HttpRawResponse(
            code = 200,
            finalUrl = "https://example.com/test",
            bodyBytes = ByteArray(0),
            bodyText = "{\"ok\":true}",
        )
        assertEquals("{\"ok\":true}", presetResp.bodyText)
    }

    @Test
    fun dispatcharrIngestFingerprintMatchesLegacySha256AcrossMultiChunkPayloads() {
        val cfg = DispatcharrConfig(baseUrl = "http://192.168.1.50:9191", profile = "Kids")
        for (size in listOf(0, 128, 150_000)) {
            val bytes = ByteArray(size) { ((it * 31 + 7) and 0xFF).toByte() }
            val prefix = DispatcharrUrls.fingerprintScope(cfg).encodeToByteArray()
            val expected = ByteArray(prefix.size + 1 + bytes.size)
            prefix.copyInto(expected, 0)
            expected[prefix.size] = 0
            bytes.copyInto(expected, prefix.size + 1)
            val digest = PlatformCrypto.sha256(expected)
            val hex = digest.joinToString("") { b ->
                val v = b.toInt() and 0xFF
                v.toString(16).padStart(2, '0')
            }
            assertEquals("dsp1:$hex", DispatcharrIngest.fingerprint(cfg, bytes))
        }
    }

    @Test
    fun m3uChannelStorageUsesInstanceCipherToRetainIdsAcrossTokenRotation() {
        val key = StreamFieldCipher.newKey()
        val cipher = StreamFieldCipher(key)
        val secrets = SourceSecrets(streamStorageKey = key)
        val prior = listOf(
            StoredStreamIdentity(
                channelId = "ch_existing_1",
                streamRef = cipher.seal("https://cdn.example.com/live/101.ts?token=old"),
                tvgId = "news.1",
                title = "News 1",
                rawGroup = "News",
            ),
        )
        val storage = M3uChannelStorage(prior, secrets)
        val prepared = storage.prepare(
            ChannelEntity(
                channelId = "ch_new_candidate",
                sourceId = "src1",
                streamRef = "https://cdn.example.com/live/101.ts?token=rotated",
                tvgId = "news.1",
                tvgIdLower = "news.1",
                title = "News 1",
                rawGroup = "News",
            ),
        )
        assertEquals("ch_existing_1", prepared.channelId)
        assertTrue(prepared.streamRef.startsWith(StreamFieldCipher.PREFIX))
    }

    @Test
    fun m3uStreamParserParseVodOnDemandIgnoresKodiPropWithoutDroppingVodItems() {
        val m3u = """
            #EXTM3U
            #KODIPROP:inputstream.adaptive.license_type=widevine
            #KODIPROP:inputstream.adaptive.license_key=https://license.example.com/wv
            #EXTINF:7200 group-title="Movies",Sample Film (2025)
            https://cdn.example.com/movie/sample.mp4
        """.trimIndent()
        val catalog = M3uStreamParser.parseVodOnDemand(
            source = Buffer().writeUtf8(m3u),
            redactionCtx = UrlRedactionContext(sourceId = "src_vod"),
            allowPrivateLan = false,
        )
        assertEquals(1, catalog.totalItemCount)
        assertEquals("Sample Film (2025)", catalog.moviesByCategory["Movies"]?.single()?.title)
    }

    @Test
    fun syncRepositoryReclassifyMarketsUsesDeferredFtsAndStagingCleanupSurvivesCancellation() = runTest {
        val tempDir = Files.createTempDirectory("dialbird-wave1b-sync-").toFile()
        val db = DialbirdDatabase.buildJvmDatabase(tempDir.resolve("dialbird.db"))
        val secretMap = ConcurrentHashMap<String, SourceSecrets>()
        val secretProvider = object : SourceSecretProvider {
            override fun getSecrets(sourceId: String): SourceSecrets = secretMap[sourceId] ?: SourceSecrets()
            override fun setSecrets(sourceId: String, secrets: SourceSecrets) {
                secretMap[sourceId] = secrets
            }
            override fun deleteSecrets(sourceId: String) {
                secretMap.remove(sourceId)
            }
            override fun allSecrets(): Map<String, SourceSecrets> = secretMap.toMap()
            override fun markPendingDeletion(id: String) = Unit
            override fun pendingDeletions(): Set<String> = emptySet()
            override fun clearPendingDeletion(id: String) = Unit
        }
        try {
            val src = PlaylistSourceEntity(
                id = "src_m3u",
                name = "Smart",
                sourceType = SourceType.M3U_PLAYLIST.name,
                classificationMode = ClassificationMode.RAW_PROVIDER_SMART_FILTER.name,
                enabled = true,
                lineupDigest = "stored",
            )
            db.playlistSourceDao().upsert(src)
            db.channelDao().insertBatch(
                listOf(
                    ChannelEntity(
                        channelId = "ch_dfw_fox",
                        sourceId = src.id,
                        streamRef = "https://cdn.example.com/fox4.ts",
                        tvgId = "kdfw.us",
                        tvgIdLower = "kdfw.us",
                        title = "KDFW FOX 4 Dallas",
                        rawGroup = "US Locals",
                        bucket = "Hidden US Affiliates",
                        visibility = "hidden",
                        sortOrder = 50_000_001,
                    ),
                ),
            )
            val repo = SyncRepository(db = db, secretProvider = secretProvider)
            val dallasMetro = MetroRegionConfig(
                key = "DALLAS",
                displayName = "Dallas / Fort Worth",
                region = "South",
                cities = listOf("DALLAS"),
                callSigns = mapOf("FOX" to listOf("KDFW")),
            )
            repo.reclassifyLocalChannelsForMarkets(
                UserMarketPrefs(
                    primaryMetroKeys = setOf("DALLAS"),
                    regionalMetroKeys = emptySet(),
                    enabledRegions = setOf("South"),
                    allMetros = listOf(dallasMetro),
                ),
            )
            assertEquals("Local TV", db.channelDao().getById("ch_dfw_fox")?.bucket)
            assertEquals("", db.playlistSourceDao().getById(src.id)?.lineupDigest)
            assertEquals("visible", db.channelDao().getById("ch_dfw_fox")?.visibility)
            assertEquals(1, db.channelDao().searchAllVisibleFtsIds("KDFW*", setOf("ch_dfw_fox")).size)

            // Verify cancellation during EPG download/staging leaves zero __staging rows in DB
            val streamStarted = CountDownLatch(1)
            val releaseBody = CountDownLatch(1)
            val format = java.time.format.DateTimeFormatter.ofPattern("yyyyMMddHHmmss Z").withZone(java.time.ZoneOffset.UTC)
            val start = java.time.Instant.now()
            val xml = Buffer().writeUtf8(buildString {
                append("<tv>")
                repeat(1600) { index ->
                    val begin = start.plusSeconds(index * 60L)
                    append("""<programme channel="kdfw.us" start="${format.format(begin)}" stop="${format.format(begin.plusSeconds(60L))}"><title>Show $index</title></programme>""")
                }
            })
            val hangingClient = IptvHttpClient.createGuardedClient(
                upstreamDns = object : Dns {
                    override fun lookup(hostname: String) = listOf(java.net.InetAddress.getByName("203.0.113.55"))
                },
            ).newBuilder()
                .addInterceptor { chain ->
                    val hanging = object : Source {
                        override fun read(sink: Buffer, byteCount: Long): Long {
                            if (xml.size > 0) return xml.read(sink, byteCount)
                            streamStarted.countDown()
                            releaseBody.await(15, TimeUnit.SECONDS)
                            throw IOException("Canceled mid-guide")
                        }
                        override fun timeout() = Timeout.NONE
                        override fun close() { releaseBody.countDown() }
                    }.buffer()
                    Response.Builder()
                        .request(chain.request())
                        .protocol(Protocol.HTTP_1_1)
                        .code(200)
                        .message("OK")
                        .body(object : ResponseBody() {
                            override fun contentType() = "application/xml".toMediaType()
                            override fun contentLength() = -1L
                            override fun source() = hanging
                        })
                        .build()
                }
                .build()

            secretProvider.setSecrets(
                src.id,
                SourceSecrets(
                    playlistUrl = "https://cdn.example.com/p.m3u",
                    epgUrl = "https://cdn.example.com/epg.xml",
                ),
            )
            val hangingRepo = SyncRepository(
                db = db,
                secretProvider = secretProvider,
                httpClient = IptvHttpClient(hangingClient),
            )
            val syncJob = async(Dispatchers.IO) {
                hangingRepo.syncEpgOnlyEnabledSources()
            }
            try {
                assertTrue(streamStarted.await(12, TimeUnit.SECONDS), "Guide stream did not reach its blocking read")
                assertTrue(db.epgProgramDao().countStagingForSource("${src.id}__staging") >= 500,
                    "At least one dedicated staging batch must have been inserted before cancellation")
            } finally {
                syncJob.cancel()
                releaseBody.countDown()
                syncJob.cancelAndJoin()
            }
            assertEquals(0, db.epgProgramDao().countStagingForSource("${src.id}__staging"))
            assertEquals(0, db.epgProgramDao().countStagingForSource("${src.id}__staging_feed"))
        } finally {
            db.close()
            tempDir.deleteRecursively()
        }
    }
}
