package com.dialbird.app

import android.media.AudioFormat
import com.dialbird.app.data.config.BackupPlaybackSettings
import com.dialbird.app.data.config.ConfigBackupCodec
import com.dialbird.app.data.config.InMemorySecretStore
import com.dialbird.app.data.config.JellyfinConfig
import com.dialbird.app.data.config.LiveTimeshiftPolicy
import com.dialbird.app.data.config.ParentalGate
import com.dialbird.app.data.config.ParentRules
import com.dialbird.app.data.config.SourceSecrets
import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.ClassificationMode
import com.dialbird.app.data.db.EpgProgramEntity
import com.dialbird.app.data.db.PlaybackProgressEntity
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.db.SourceType
import com.dialbird.app.data.ingest.IptvHttpClient
import com.dialbird.app.data.ingest.StalkerPortal
import com.dialbird.app.data.ingest.SyncRequests
import com.dialbird.app.data.ingest.XmltvStreamParser
import com.dialbird.app.data.ingest.XtreamClient
import com.dialbird.app.data.mapping.SmartChannelMapper
import com.dialbird.app.jellyfin.JellyfinClient
import com.dialbird.app.player.DeviceCapabilitySnapshot
import com.dialbird.app.player.DeviceMediaCapabilities
import com.dialbird.app.player.LiveTimeshiftCache
import com.dialbird.app.vod.IptvVodRepository
import com.dialbird.app.vod.VodKind
import com.hierynomus.security.bc.BCSecurityProvider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.tukaani.xz.LZMA2Options
import org.tukaani.xz.XZOutputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.util.Base64
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

class V290OptimizationRegressionTest {

    @After
    fun tearDown() {
        StreamUrlResolver.resetConfiguredSecretsForTest()
    }

    private fun jsonResponse(request: okhttp3.Request, code: Int, body: String): Response =
        Response.Builder()
            .request(request)
            .protocol(Protocol.HTTP_1_1)
            .code(code)
            .message("OK")
            .body(body.toResponseBody("application/json; charset=utf-8".toMediaType()))
            .build()

    private fun textResponse(request: okhttp3.Request, code: Int, body: String): Response =
        Response.Builder()
            .request(request)
            .protocol(Protocol.HTTP_1_1)
            .code(code)
            .message("OK")
            .body(body.toResponseBody("text/plain; charset=utf-8".toMediaType()))
            .build()

    @Test
    fun smbjBcSecurityProvider_supportsFullSmbCryptoMatrixWithoutJca() {
        val provider = BCSecurityProvider()
        assertNotNull(provider.getCipher("RC4"))
        assertNotNull(provider.getCipher("DES/ECB/NoPadding"))
        assertNotNull(provider.getAEADBlockCipher("AES/GCM/NoPadding"))
        assertNotNull(provider.getAEADBlockCipher("AES/CCM/NoPadding"))
        assertNotNull(provider.getDigest("SHA256"))
        assertNotNull(provider.getDigest("SHA-512"))
        assertNotNull(provider.getDigest("MD4"))
        assertNotNull(provider.getDigest("MD5"))
        assertNotNull(provider.getMac("HmacSHA256"))
        assertNotNull(provider.getMac("AESCMAC"))
        assertNotNull(provider.getMac("HMACT64"))
        assertNotNull(provider.getDerivationFunction("KDF/Counter/HMACSHA256"))
    }

    @Test
    fun iptvVodRepository_xtreamCachesRawCategoryAcrossDistinctQueries() = runBlocking {
        val requestCount = AtomicInteger(0)
        val fakeHttp = OkHttpClient.Builder()
            .addInterceptor { chain ->
                requestCount.incrementAndGet()
                val req = chain.request()
                val body = """
                    [
                      {"stream_id": 1, "name": "Alpha Dawn (2024)", "container_extension": "mkv", "category_id": "10"},
                      {"stream_id": 2, "name": "Beta Horizon (2025)", "container_extension": "mp4", "category_id": "10"},
                      {"stream_id": 3, "name": "Gamma Pulse (2023)", "container_extension": "mp4", "category_id": "10"}
                    ]
                """.trimIndent()
                jsonResponse(req, 200, body)
            }
            .build()
        val repo = IptvVodRepository(httpClient = IptvHttpClient(fakeHttp))
        val source = PlaylistSourceEntity(
            id = "xt1",
            name = "Xtream",
            sourceType = SourceType.XTREAM.name,
            classificationMode = ClassificationMode.RAW_PROVIDER_SMART_FILTER.name,
        )
        val secrets = SourceSecrets(
            xtreamBaseUrl = "https://panel.example.com:8443",
            xtreamUsername = "alice",
            xtreamPassword = "pw",
        )

        val alpha = repo.getItemsAsync(source, secrets, VodKind.MOVIE, "10", "Action", page = 1, searchQuery = "alpha", globalDefaultUserAgent = "DialbirdTest")
        val beta = repo.getItemsAsync(source, secrets, VodKind.MOVIE, "10", "Action", page = 1, searchQuery = "beta", globalDefaultUserAgent = "DialbirdTest")
        val gamma = repo.getItemsAsync(source, secrets, VodKind.MOVIE, "10", "Action", page = 1, searchQuery = "GAMMA", globalDefaultUserAgent = "DialbirdTest")
        val all = repo.getItemsAsync(source, secrets, VodKind.MOVIE, "10", "Action", page = 1, searchQuery = "", globalDefaultUserAgent = "DialbirdTest")

        assertEquals(1, requestCount.get())
        assertEquals(listOf("Alpha Dawn (2024)"), alpha.items.map { it.title })
        assertEquals(listOf("Beta Horizon (2025)"), beta.items.map { it.title })
        assertEquals(listOf("Gamma Pulse (2023)"), gamma.items.map { it.title })
        assertEquals(3, all.items.size)
    }

    @Test
    fun iptvVodRepository_m3uAllCategoryFilterAndForceRefreshWork() = runBlocking {
        val requestCount = AtomicInteger(0)
        val m3uBody = """
            #EXTM3U
            #EXTINF:-1 tvg-id="" group-title="Sci-Fi",The Matrix (1999)
            https://cdn.example.com/vod/matrix.mp4
            #EXTINF:-1 tvg-id="" group-title="Comedy",Airplane! (1980)
            https://cdn.example.com/vod/airplane.mkv
        """.trimIndent()
        val fakeHttp = OkHttpClient.Builder()
            .addInterceptor { chain ->
                requestCount.incrementAndGet()
                textResponse(chain.request(), 200, m3uBody)
            }
            .build()
        val repo = IptvVodRepository(httpClient = IptvHttpClient(fakeHttp))
        val source = PlaylistSourceEntity(
            id = "m3u1",
            name = "M3U",
            sourceType = SourceType.M3U_PLAYLIST.name,
            classificationMode = ClassificationMode.RAW_PROVIDER_SMART_FILTER.name,
        )
        val secrets = SourceSecrets(playlistUrl = "https://cdn.example.com/vod.m3u")

        val first = repo.getItemsAsync(source, secrets, VodKind.MOVIE, "*", "All", page = 1, searchQuery = "matrix", globalDefaultUserAgent = "DialbirdTest")
        assertEquals(1, requestCount.get())
        assertEquals(listOf("The Matrix (1999)"), first.items.map { it.title })

        val cached = repo.getItemsAsync(source, secrets, VodKind.MOVIE, "*", "All", page = 1, searchQuery = "airplane", globalDefaultUserAgent = "DialbirdTest", forceRefresh = false)
        assertEquals(1, requestCount.get())
        assertEquals(listOf("Airplane! (1980)"), cached.items.map { it.title })

        val refreshed = repo.getItemsAsync(source, secrets, VodKind.MOVIE, "*", "All", page = 1, searchQuery = "matrix", globalDefaultUserAgent = "DialbirdTest", forceRefresh = true)
        assertEquals(2, requestCount.get())
        assertEquals(listOf("The Matrix (1999)"), refreshed.items.map { it.title })
    }

    @Test
    fun syncRequestsRun_cancelsRegisteredCallImmediatelyOnJobCancellation() = runBlocking {
        val callEntered = CountDownLatch(1)
        val canceledLatch = CountDownLatch(1)
        val capturedCall = AtomicReference<okhttp3.Call?>(null)
        val client = OkHttpClient.Builder()
            .dns(object : okhttp3.Dns {
                override fun lookup(hostname: String) = listOf(java.net.InetAddress.getByAddress(byteArrayOf(203.toByte(), 0, 113, 10)))
            })
            .eventListener(
                object : okhttp3.EventListener() {
                    override fun canceled(call: okhttp3.Call) {
                        canceledLatch.countDown()
                    }
                },
            )
            .addInterceptor { chain ->
                val call = chain.call()
                capturedCall.set(call)
                callEntered.countDown()
                canceledLatch.await(5, TimeUnit.SECONDS)
                throw java.io.IOException("Canceled")
            }
            .build()
        val http = IptvHttpClient(client)
        val failure = CompletableDeferred<Throwable?>()
        val job = launch(Dispatchers.Default) {
            try {
                SyncRequests.run {
                    http.openStream("https://example.com/epg.xml").close()
                }
                failure.complete(null)
            } catch (t: Throwable) {
                failure.complete(t)
            }
        }
        assertTrue(callEntered.await(3, TimeUnit.SECONDS))
        job.cancel()
        assertTrue(canceledLatch.await(3, TimeUnit.SECONDS))
        assertTrue(capturedCall.get()?.isCanceled() == true)
        val err = failure.await()
        assertTrue(err is CancellationException || err is java.io.IOException)
    }

    @Test
    fun jellyfinClient_paginationSequentialHomeReportsAndDynamicProfilesWork() {
        val capturedPlaybackInfoBody = AtomicReference<String>("")
        val capturedStartBody = AtomicReference<String>("")
        val capturedProgressBody = AtomicReference<String>("")
        val capturedStoppedBody = AtomicReference<String>("")
        val inFlight = AtomicInteger(0)
        val maxConcurrent = AtomicInteger(0)

        val fakeClient = OkHttpClient.Builder()
            .addInterceptor(Interceptor { chain ->
                val cur = inFlight.incrementAndGet()
                maxConcurrent.accumulateAndGet(cur, ::maxOf)
                try {
                    val req = chain.request()
                    val path = req.url.encodedPath
                    when {
                        path.endsWith("/Views") -> jsonResponse(
                            req,
                            200,
                            """{"Items":[{"Id":"v1","Name":"Movies","CollectionType":"movies","ImageTags":{"Primary":"tag1"}}],"TotalRecordCount":1}""",
                        )
                        path.endsWith("/Resume") -> jsonResponse(
                            req,
                            200,
                            """{"Items":[{"Id":"m1","Name":"Resume Film","Type":"Movie","RunTimeTicks":60000000000,"UserData":{"PlaybackPositionTicks":12000000000,"Played":false}}],"TotalRecordCount":1}""",
                        )
                        path.endsWith("/NextUp") -> jsonResponse(
                            req,
                            200,
                            """{"Items":[{"Id":"e1","Name":"Pilot","Type":"Episode","SeriesId":"s1","SeriesName":"Show"}],"TotalRecordCount":1}""",
                        )
                        path.endsWith("/Latest") -> jsonResponse(
                            req,
                            200,
                            """[{"Id":"m2","Name":"Latest Film","Type":"Movie","ProductionYear":2026}]""",
                        )
                        path.endsWith("/Items") -> {
                            val startIndex = req.url.queryParameter("StartIndex")?.toIntOrNull() ?: 0
                            val body = when (startIndex) {
                                0 -> {
                                    // 60 raw rows (with 1 invalid blank-Id row that filters out -> 59 parsed items, total=61)
                                    val arr = (0 until 60).joinToString(",") { idx ->
                                        if (idx == 59) """{"Id":"","Name":"Invalid","Type":"Movie"}"""
                                        else """{"Id":"item-$idx","Name":"Movie $idx","Type":"Movie"}"""
                                    }
                                    """{"Items":[$arr],"TotalRecordCount":61}"""
                                }
                                60 -> """{"Items":[{"Id":"item-60","Name":"Movie 60","Type":"Movie"}],"TotalRecordCount":61}"""
                                else -> """{"Items":[],"TotalRecordCount":61}"""
                            }
                            jsonResponse(req, 200, body)
                        }
                        path.endsWith("/PlaybackInfo") -> {
                            val buf = Buffer()
                            req.body?.writeTo(buf)
                            capturedPlaybackInfoBody.set(buf.readUtf8())
                            jsonResponse(
                                req,
                                200,
                                """{"PlaySessionId":"ps-99","MediaSources":[{"Id":"ms-1","Container":"mkv","Bitrate":8000000,"SupportsDirectPlay":true,"TranscodingUrl":"/Videos/m1/master.m3u8?api_key=leak"}]}""",
                            )
                        }
                        path.endsWith("/Sessions/Playing") -> {
                            val buf = Buffer()
                            req.body?.writeTo(buf)
                            capturedStartBody.set(buf.readUtf8())
                            jsonResponse(req, 204, "")
                        }
                        path.endsWith("/Sessions/Playing/Progress") -> {
                            val buf = Buffer()
                            req.body?.writeTo(buf)
                            capturedProgressBody.set(buf.readUtf8())
                            jsonResponse(req, 204, "")
                        }
                        path.endsWith("/Sessions/Playing/Stopped") -> {
                            val buf = Buffer()
                            req.body?.writeTo(buf)
                            capturedStoppedBody.set(buf.readUtf8())
                            jsonResponse(req, 204, "")
                        }
                        else -> jsonResponse(req, 200, "{}")
                    }
                } finally {
                    inFlight.decrementAndGet()
                }
            })
            .build()

        val client = JellyfinClient(fakeClient)
        val cfg = JellyfinConfig(
            enabled = true,
            serverUrl = "https://jf.example.com",
            serverName = "Home",
            serverId = "srv1",
            userId = "u1",
            username = "noah",
            accessToken = "tok-abc",
            deviceId = "dev1",
        )

        val home = runBlocking { client.fetchHomeFeedAsync(cfg) }
        assertTrue(maxConcurrent.get() in 1..3)
        assertEquals(1, home.views.size)
        assertEquals(1, home.resumeItems.size)
        assertEquals(1, home.nextUpItems.size)
        assertEquals(1, home.latestItems.size)

        // Pagination envelope tracks rawRowCount (60) even when 1 row was filtered/skipped (59 valid items)
        val page1 = runBlocking { client.fetchLibraryItemsAsync(cfg, "v1", startIndex = 0, limit = 60) }
        assertEquals(60, page1.rawRowCount)
        assertEquals(59, page1.items.size)
        assertEquals(61, page1.totalRecordCount)

        val page2 = runBlocking { client.fetchLibraryItemsAsync(cfg, "v1", startIndex = page1.rawRowCount, limit = 60) }
        assertEquals(1, page2.rawRowCount)
        assertEquals("item-60", page2.items.single().id)

        // Dynamic capability profiles without FFmpeg or DTS passthrough
        val caps = DeviceCapabilitySnapshot(
            videoCodecs = setOf("h264", "hevc"),
            supportsDolbyVisionDisplay = false,
            passthroughAudioCodecs = setOf("ac3", "eac3"),
        )
        val plan = runBlocking { client.fetchPlaybackPlanAsync(cfg, "m1", deviceCapabilities = caps, ffmpegAudioAvailable = false) }
        val pbJson = Json.parseToJsonElement(capturedPlaybackInfoBody.get()).jsonObject
        val directProfiles = pbJson["DeviceProfile"]!!.jsonObject["DirectPlayProfiles"]!!.jsonArray
        val firstAudioCodec = directProfiles.first().jsonObject["AudioCodec"]!!.jsonPrimitive.content
        val firstVideoCodec = directProfiles.first().jsonObject["VideoCodec"]!!.jsonPrimitive.content
        assertEquals("h264,hevc", firstVideoCodec)
        assertTrue("ac3" in firstAudioCodec && "eac3" in firstAudioCodec)
        assertFalse("dts" in firstAudioCodec)
        assertFalse("truehd" in firstAudioCodec)
        assertNotNull(plan.transcodeHlsUrl)
        assertFalse(plan.transcodeHlsUrl!!.contains("api_key"))

        // Report payloads
        runBlocking { client.reportPlaybackStartAsync(cfg, plan, positionMs = 1_500L, isTranscoding = false) }
        val startObj = Json.parseToJsonElement(capturedStartBody.get()).jsonObject
        assertEquals("DirectPlay", startObj["PlayMethod"]?.jsonPrimitive?.contentOrNull)
        assertEquals(true, startObj["CanSeek"]?.jsonPrimitive?.booleanOrNull)
        assertEquals(15_000_000L, startObj["PositionTicks"]?.jsonPrimitive?.longOrNull)

        runBlocking { client.reportPlaybackProgressAsync(cfg, plan, positionMs = 2_000L, isPaused = true, isTranscoding = true) }
        val progObj = Json.parseToJsonElement(capturedProgressBody.get()).jsonObject
        assertEquals("Transcode", progObj["PlayMethod"]?.jsonPrimitive?.contentOrNull)
        assertEquals(true, progObj["IsPaused"]?.jsonPrimitive?.booleanOrNull)

        runBlocking { client.reportPlaybackStoppedAsync(cfg, plan, positionMs = 3_000L, isTranscoding = false) }
        val stopObj = Json.parseToJsonElement(capturedStoppedBody.get()).jsonObject
        assertEquals("ps-99", stopObj["PlaySessionId"]?.jsonPrimitive?.contentOrNull)
        assertNull(stopObj["IsPaused"])
        assertNull(stopObj["CanSeek"])
    }

    @Test
    fun xmltvStreamParser_parsesXzCompressedXmltvStream() {
        val xml = """
            <?xml version="1.0" encoding="UTF-8"?>
            <tv>
              <programme start="20261128120000 +0000" stop="20261128130000 +0000" channel="espn.us">
                <title>SportsCenter Live</title>
                <desc>Top highlights and scores.</desc>
              </programme>
            </tv>
        """.trimIndent().toByteArray(Charsets.UTF_8)
        val baos = ByteArrayOutputStream()
        XZOutputStream(baos, LZMA2Options(LZMA2Options.PRESET_MIN)).use { xz ->
            xz.write(xml)
        }
        val parsed = ArrayList<EpgProgramEntity>()
        val stats = XmltvStreamParser.parseAndStreamBatches(
            source = Buffer().write(baos.toByteArray()),
            sourceId = "src1",
            activeTvgIdsLower = setOf("espn.us"),
            windowStartEpochSec = 0L,
            windowEndEpochSec = Long.MAX_VALUE / 2,
        ) { batch -> parsed.addAll(batch) }

        assertEquals(1, stats.programsKept)
        assertEquals(1, parsed.size)
        assertEquals("SportsCenter Live", parsed.single().title)
        assertEquals("espn.us", parsed.single().tvgIdLower)
    }

    @Test
    fun xtreamAllowedOutputFormatsShortEpgAndUrlFailoverWork() {
        val tsAndHls = """{"user_info":{"auth":1,"status":"Active","max_connections":"2","allowed_output_formats":["m3u8","ts"]}}"""
        val hlsOnly = """{"user_info":{"auth":1,"status":"Active","max_connections":"1","allowed_output_formats":["m3u8"]}}"""
        val emptyFormats = """{"user_info":{"auth":1,"status":"Active","max_connections":"1"}}"""

        val info1 = XtreamClient.parseAccountInfo(Buffer().write(tsAndHls.toByteArray()))
        val info2 = XtreamClient.parseAccountInfo(Buffer().write(hlsOnly.toByteArray()))
        val info3 = XtreamClient.parseAccountInfo(Buffer().write(emptyFormats.toByteArray()))

        assertEquals(listOf("m3u8", "ts"), info1.allowedOutputFormats)
        assertEquals("ts", XtreamClient.pickPreferredLiveExtension(info1.allowedOutputFormats))
        assertEquals("m3u8", XtreamClient.pickPreferredLiveExtension(info2.allowedOutputFormats))
        assertEquals("ts", XtreamClient.pickPreferredLiveExtension(info3.allowedOutputFormats))

        assertEquals(
            "https://panel.example.com:8443/live/alice/pw/555.m3u8",
            StreamUrlResolver.alternateXtreamLiveUrl("https://panel.example.com:8443/live/alice/pw/555.ts"),
        )
        assertEquals(
            "https://panel.example.com:8443/live/alice/pw/555.ts",
            StreamUrlResolver.alternateXtreamLiveUrl("https://panel.example.com:8443/live/alice/pw/555.m3u8"),
        )
        assertEquals(
            "https://panel.example.com:8443/live/alice/pw/555.m3u8?token=abc",
            StreamUrlResolver.alternateXtreamLiveUrl("https://panel.example.com:8443/live/alice/pw/555.ts?token=abc"),
        )
        assertNull(StreamUrlResolver.alternateXtreamLiveUrl("https://cdn.example.com/hls/master.mp4"))

        val b64Title = Base64.getEncoder().encodeToString("Premiere Match".toByteArray(Charsets.UTF_8))
        val b64Desc = Base64.getEncoder().encodeToString("Live kickoff coverage".toByteArray(Charsets.UTF_8))
        val shortEpgJson = """
            {
              "epg_listings": [
                {"title":"$b64Title","description":"$b64Desc","start_timestamp":"1764331200","stop_timestamp":"1764334800","channel_id":"Sports.One"},
                {"title":"Late News","description":"Plain fallback","start_timestamp":"1764334800","stop_timestamp":"1764338400"}
              ]
            }
        """.trimIndent()
        val programs = XtreamClient.parseShortEpg(Buffer().write(shortEpgJson.toByteArray()), "src1", "xtream:999")
        assertEquals(2, programs.size)
        assertEquals("Premiere Match", programs[0].title)
        assertEquals("Live kickoff coverage", programs[0].description)
        assertEquals("sports.one", programs[0].tvgIdLower)
        assertEquals("Late News", programs[1].title)
        assertEquals("xtream:999", programs[1].tvgIdLower)
    }

    @Test
    fun catchupOffsetAndV7BackupRoundTripWork() {
        val ch = ChannelEntity(
            channelId = "ch1",
            sourceId = "xt1",
            title = "Sports HD",
            bucket = "US Sports",
            streamRef = "xtream:live:42.ts",
            tvgIdLower = "sports.hd",
            hasCatchup = true,
            catchupDays = 3,
            catchupType = "xc",
        )
        val prog = EpgProgramEntity(
            sourceId = "xt1",
            tvgIdLower = "sports.hd",
            startEpochSec = 1_750_000_000L,
            endEpochSec = 1_750_003_600L,
            title = "Championship",
        )
        val src = PlaylistSourceEntity(
            id = "xt1",
            name = "Xtream",
            sourceType = SourceType.XTREAM.name,
            classificationMode = ClassificationMode.RAW_PROVIDER_SMART_FILTER.name,
        )
        val secrets = SourceSecrets(
            xtreamBaseUrl = "https://panel.example.com:8443",
            xtreamUsername = "alice",
            xtreamPassword = "pw",
        )
        val baseUrl = StreamUrlResolver.resolveCatchupPlayback(ch, prog, src, secrets, catchupOffsetMinutes = 0, nowEpochSec = 1_750_010_000L)!!.url
        val shiftedPlus = StreamUrlResolver.resolveCatchupPlayback(ch, prog, src, secrets, catchupOffsetMinutes = 15, nowEpochSec = 1_750_010_000L)!!.url
        val shiftedMinus = StreamUrlResolver.resolveCatchupPlayback(ch, prog, src, secrets, catchupOffsetMinutes = -30, nowEpochSec = 1_750_010_000L)!!.url
        assertTrue(baseUrl.endsWith("/60/2025-06-15:15-06/42.ts"))
        assertTrue(shiftedPlus.endsWith("/60/2025-06-15:15-21/42.ts"))
        assertTrue(shiftedMinus.endsWith("/60/2025-06-15:14-36/42.ts"))

        val secretStore = InMemorySecretStore().apply { setSecrets("xt1", secrets) }
        val offsets = mapOf("xt1" to -30)
        val plain = ConfigBackupCodec.exportJson(
            sources = listOf(src),
            secretProvider = secretStore,
            favoriteIds = emptyList(),
            groupPrefs = emptyList(),
            myTeams = emptyList(),
            settings = BackupPlaybackSettings(),
            includeCredentials = false,
            sourceCatchupOffsets = offsets,
        )
        val decodedPlain = ConfigBackupCodec.decodeJson(plain, allowPlaintextCredentials = false)
        assertEquals(-30, decodedPlain.sources.single().catchupOffsetMinutes)

        val encrypted = ConfigBackupCodec.encryptExport(ConfigBackupCodec.exportJson(
            sources = listOf(src),
            secretProvider = secretStore,
            favoriteIds = emptyList(),
            groupPrefs = emptyList(),
            myTeams = emptyList(),
            settings = BackupPlaybackSettings(),
            includeCredentials = true,
            sourceCatchupOffsets = mapOf("xt1" to 45),
        ), "backup-password-999")
        val decodedEnc = ConfigBackupCodec.decodeJson(encrypted, passphrase = "backup-password-999", allowPlaintextCredentials = false)
        assertEquals(45, decodedEnc.sources.single().catchupOffsetMinutes)

        // Legacy v7 JSON without catchupOffsetMinutes defaults cleanly to 0
        val legacyJson = plain.replace(""","catchupOffsetMinutes":-30""", "").replace(""""catchupOffsetMinutes":-30,""", "")
        val decodedLegacy = ConfigBackupCodec.decodeJson(legacyJson, allowPlaintextCredentials = false)
        assertEquals(0, decodedLegacy.sources.single().catchupOffsetMinutes)
    }

    @Test
    fun ramOnlyLiveTimeshiftPolicyAndOrphanSweepWork() {
        assertEquals(listOf(0, 30, 120), LiveTimeshiftPolicy.OPTIONS_SEC)
        assertEquals(120, LiveTimeshiftPolicy.RAM_MAX_SEC)
        assertEquals(0, LiveTimeshiftPolicy.clamp(-10))
        assertEquals(120, LiveTimeshiftPolicy.clamp(120))
        assertEquals(120, LiveTimeshiftPolicy.clamp(900))
        assertEquals(120, LiveTimeshiftPolicy.clamp(1800))
        assertEquals(120, LiveTimeshiftPolicy.clamp(3600))

        val cacheRoot = Files.createTempDirectory("dialbird_ts_test").toFile()
        try {
            val sessionDir = File(cacheRoot, "dialbird_timeshift_sessions").apply { mkdirs() }
            File(sessionDir, "timeshift_deadbeef.bin").apply { writeText("stale") }
            val unrelated = File(sessionDir, "keep_me.txt").apply { writeText("keep") }
            val mpvDir = File(cacheRoot, "mpv_timeshift")
            File(mpvDir, "slot_0_1").apply { mkdirs() }.resolve("cache.tmp").writeText("stale")
            LiveTimeshiftCache.sweepOrphanSessionFiles(cacheRoot)
            assertFalse(mpvDir.exists())
            assertTrue(sessionDir.listFiles().orEmpty().none { it.name == "timeshift_deadbeef.bin" })
            assertTrue(unrelated.exists())
        } finally {
            cacheRoot.deleteRecursively()
        }
    }

    @Test
    fun stalkerValidMacCanonicalAudioAndV290HardeningHelpersWork() {
        assertTrue(StalkerPortal.validMac("00:1a:79:ab:cd:ef"))
        assertTrue(StalkerPortal.validMac("00:1A:79:12:34:56"))
        assertFalse(StalkerPortal.validMac("not-a-mac"))
        assertFalse(StalkerPortal.validMac("00:1A:79:12:34"))

        // Stalker VOD pagination edge cases
        assertFalse(StalkerPortal.computeVodHasMore(page = 3, rowCount = 5, pageSize = 10, total = 25))
        assertFalse(StalkerPortal.computeVodHasMore(page = 1, rowCount = 0, pageSize = 14, total = 50))
        assertTrue(StalkerPortal.computeVodHasMore(page = 1, rowCount = 14, pageSize = 14, total = 28))
        assertFalse(StalkerPortal.computeVodHasMore(page = 2, rowCount = 14, pageSize = 14, total = 28))
        assertTrue(StalkerPortal.computeVodHasMore(page = 1, rowCount = 14, pageSize = 14, total = null))
        assertFalse(StalkerPortal.computeVodHasMore(page = 1, rowCount = 5, pageSize = 14, total = null))
        assertTrue(StalkerPortal.computeVodHasMore(page = 1, rowCount = 10, pageSize = null, total = 25))
        assertTrue(StalkerPortal.computeVodHasMore(page = 2, rowCount = 10, pageSize = null, total = 25))

        // Jellyfin URL normalization with explicit requireHttps & credential rejection
        assertEquals(
            "https://jf.example.com:8096",
            JellyfinClient.normalizeServerUrl("https://jf.example.com:8096/", requireHttps = true),
        )
        assertEquals(
            "http://jf.example.com:8096",
            JellyfinClient.normalizeServerUrl("jf.example.com:8096", requireHttps = false),
        )
        assertThrows(IllegalArgumentException::class.java) {
            JellyfinClient.normalizeServerUrl("http://jf.example.com:8096", requireHttps = true)
        }
        assertThrows(IllegalArgumentException::class.java) {
            JellyfinClient.normalizeServerUrl("https://user:pass@jf.example.com", requireHttps = false)
        }

        // Shared sha256Hex16 & single-parse logo sanitizer
        val h1 = SmartChannelMapper.sha256Hex16("src1", "keyA")
        assertEquals(16, h1.length)
        assertEquals(h1, SmartChannelMapper.sha256Hex16("src1", "keyA"))
        assertNotEquals(h1, SmartChannelMapper.sha256Hex16("src2", "keyA"))
        assertEquals("", StreamUrlResolver.sanitizePublicLogoUrl("https://u:p@cdn.example.com/logo.png"))
        assertEquals("https://cdn.example.com/logo.png", StreamUrlResolver.sanitizePublicLogoUrl("https://cdn.example.com/logo.png"))

        // ParentalGate excludes iptv_vod when excludeIptvVod = true (TV Watch Next / Launcher)
        val iptvVodProg = PlaybackProgressEntity(
            itemKey = PlaybackProgressEntity.buildKey("iptv_vod", "vod_42"),
            itemType = "iptv_vod",
            itemId = "vod_42",
            title = "Secret Movie",
            positionMs = 60_000L,
            durationMs = 120_000L,
            updatedAtEpochMs = 1_000L,
        )
        val launcherVisible = ParentalGate.filterContinueWatching(
            items = listOf(iptvVodProg),
            rules = ParentRules(enabled = false),
            recordings = emptyList(),
            allEnabledChannels = emptyList(),
            excludeIptvVod = true,
        )
        assertTrue(launcherVisible.isEmpty())
        val appVisible = ParentalGate.filterContinueWatching(
            items = listOf(iptvVodProg),
            rules = ParentRules(enabled = false),
            recordings = emptyList(),
            allEnabledChannels = emptyList(),
            excludeIptvVod = false,
        )
        assertEquals(1, appVisible.size)

        val setA = setOf(AudioFormat.ENCODING_AC3, AudioFormat.ENCODING_E_AC3)
        val setB = setOf(AudioFormat.ENCODING_E_AC3, AudioFormat.ENCODING_AC3)
        val setDts = setOf(AudioFormat.ENCODING_AC3, AudioFormat.ENCODING_DTS)

        assertEquals(
            DeviceMediaCapabilities.buildAudioCapabilitiesSignature({ it in setA }, 8),
            DeviceMediaCapabilities.buildAudioCapabilitiesSignature({ it in setB }, 8),
        )
        assertNotEquals(
            DeviceMediaCapabilities.buildAudioCapabilitiesSignature({ it in setA }, 8),
            DeviceMediaCapabilities.buildAudioCapabilitiesSignature({ it in setA }, 6),
        )
        assertNotEquals(
            DeviceMediaCapabilities.buildAudioCapabilitiesSignature({ it in setA }, 8),
            DeviceMediaCapabilities.buildAudioCapabilitiesSignature({ it in setDts }, 8),
        )
    }
}
