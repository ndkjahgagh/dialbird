package com.dialbird.app

import com.dialbird.app.data.config.JellyfinConfig
import com.dialbird.app.data.config.JellyfinSecretStore
import com.dialbird.app.data.config.SourceSecretProvider
import com.dialbird.app.data.config.SourceSecrets
import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.VodDownloadEntity
import com.dialbird.app.data.ingest.IptvHttpClient
import com.dialbird.app.jellyfin.JellyfinClient
import com.dialbird.app.jellyfin.JellyfinItem
import com.dialbird.app.jellyfin.JellyfinNetworkRoute
import com.dialbird.app.jellyfin.JellyfinPlayMethod
import com.dialbird.app.jellyfin.MediaSegmentType
import com.dialbird.app.jellyfin.ReceivedUdpDiscoveryPacket
import com.dialbird.app.jellyfin.collectDiscoveredJellyfinServers
import com.dialbird.app.jellyfin.isAllowedLanUdpReplySourceBytes
import com.dialbird.app.jellyfin.isAllowedLanUdpTargetBytes
import com.dialbird.app.player.DeviceCapabilitySnapshot
import com.dialbird.app.player.VideoLimits
import com.dialbird.app.vod.VodDownloadManager
import java.io.File
import java.net.InetAddress
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.Dns
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import okio.FileSystem
import okio.Path.Companion.toPath
import org.junit.After
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class Wave4CJellyfinHardeningTest {

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    @After
    fun cleanup() {
        StreamUrlResolver.resetConfiguredSecretsForTest()
    }

    private fun createTempDb(): Pair<DialbirdDatabase, File> {
        val dir = Files.createTempDirectory("dialbird-wave4c-").toFile()
        val db = DialbirdDatabase.buildJvmDatabase(File(dir, "test.db"))
        return db to dir
    }

    private fun fakePublicDns(): Dns = object : Dns {
        override fun lookup(hostname: String): List<InetAddress> =
            listOf(InetAddress.getByName("203.0.113.42"))
    }

    @Test
    fun deviceProfileCarriesOnlyTheDecoderLimitsThatAreKnown() {
        fun conditions(limits: Map<String, VideoLimits>): Map<String, List<String>> {
            val payload = JellyfinClient.buildPlaybackInfoPayload(
                userId = "u1",
                maxStreamingBitrateBps = 120_000_000,
                enableDirectPlay = true,
                deviceCapabilities = DeviceCapabilitySnapshot(setOf("h264", "hevc"), false, emptySet(), videoLimits = limits),
            )
            return json.parseToJsonElement(payload).jsonObject["DeviceProfile"]!!.jsonObject["CodecProfiles"]!!.jsonArray.associate { profile ->
                profile.jsonObject["Codec"]!!.jsonPrimitive.content to profile.jsonObject["Conditions"]!!.jsonArray
                    .map { it.jsonObject }
                    .filter { it["Property"]!!.jsonPrimitive.content != "VideoRangeType" }
                    .map { c -> listOf("Property", "Condition", "Value", "IsRequired").joinToString(" ") { c[it]!!.jsonPrimitive.content } }
            }
        }
        assertEquals(mapOf("hevc" to emptyList(), "av1" to emptyList(), "vp9" to emptyList<String>()), conditions(emptyMap()))
        val limited = conditions(
            mapOf(
                "h264" to VideoLimits(Int.MAX_VALUE, Int.MAX_VALUE, 8),
                "hevc" to VideoLimits(1920, 1088, 10),
            ),
        )
        assertEquals(listOf("VideoBitDepth LessThanEqual 8 false"), limited["h264"])
        assertEquals(
            listOf("Width LessThanEqual 1920 false", "Height LessThanEqual 1088 false", "VideoBitDepth LessThanEqual 10 false"),
            limited["hevc"],
        )
        assertEquals(emptyList<String>(), limited["vp9"])
    }

    @Test
    fun deviceProfileDeclaresFullContainersVideoCodecsHdrProfilesAllLgplAudioCodecsAndRichSubtitles() {
        val payload = JellyfinClient.buildPlaybackInfoPayload(
            userId = "u1",
            maxStreamingBitrateBps = 120_000_000,
            enableDirectPlay = true,
            deviceCapabilities = null,
            ffmpegAudioAvailable = true,
        )
        val root = json.parseToJsonElement(payload).jsonObject
        val profile = root["DeviceProfile"]!!.jsonObject
        val directProfile = profile["DirectPlayProfiles"]!!.jsonArray.first().jsonObject

        val containers = directProfile["Container"]!!.jsonPrimitive.content.split(",").toSet()
        for (c in listOf("mkv", "mp4", "ts", "mov", "webm")) {
            assertTrue(c in containers, "Missing container $c")
        }

        val videoCodecs = directProfile["VideoCodec"]!!.jsonPrimitive.content.split(",").toSet()
        for (v in listOf("h264", "hevc", "av1", "vp9", "mpeg2video", "vc1")) {
            assertTrue(v in videoCodecs, "Missing video codec $v")
        }

        val audioCodecs = directProfile["AudioCodec"]!!.jsonPrimitive.content.split(",").toSet()
        val expectedLgpl = listOf(
            "aac", "mp3", "mp2", "ac3", "eac3", "truehd", "dca", "dts",
            "flac", "alac", "opus", "vorbis", "pcm_s16le", "pcm_s24le", "wmav2",
        )
        for (a in expectedLgpl) {
            assertTrue(a in audioCodecs, "Missing LGPL audio codec $a")
        }

        val codecProfiles = profile["CodecProfiles"]!!.jsonArray
        val hevcRangeValue = codecProfiles
            .first { it.jsonObject["Codec"]!!.jsonPrimitive.content == "hevc" }
            .jsonObject["Conditions"]!!.jsonArray.first().jsonObject["Value"]!!.jsonPrimitive.content
        assertTrue("HDR10" in hevcRangeValue)
        assertTrue("HLG" in hevcRangeValue)
        assertTrue("DOVI" in hevcRangeValue)

        val noDvPayload = JellyfinClient.buildPlaybackInfoPayload(
            userId = "u1",
            maxStreamingBitrateBps = 120_000_000,
            enableDirectPlay = true,
            deviceCapabilities = DeviceCapabilitySnapshot(
                videoCodecs = setOf("h264", "hevc", "av1"),
                supportsDolbyVisionDisplay = false,
                passthroughAudioCodecs = setOf("ac3"),
            ),
            ffmpegAudioAvailable = true,
        )
        val noDvHevcRange = json.parseToJsonElement(noDvPayload).jsonObject["DeviceProfile"]!!
            .jsonObject["CodecProfiles"]!!.jsonArray
            .first { it.jsonObject["Codec"]!!.jsonPrimitive.content == "hevc" }
            .jsonObject["Conditions"]!!.jsonArray.first().jsonObject["Value"]!!.jsonPrimitive.content
        assertTrue("HDR10" in noDvHevcRange)
        assertTrue("HLG" in noDvHevcRange)
        assertFalse("DOVI" in noDvHevcRange.split('|'))
        assertTrue("DOVIWithHDR10" in noDvHevcRange.split('|'))
        assertTrue("DOVIWithHLG" in noDvHevcRange.split('|'))
        assertTrue("DOVIWithSDR" in noDvHevcRange.split('|'))

        val subtitleFormats = profile["SubtitleProfiles"]!!.jsonArray
            .map { it.jsonObject["Format"]!!.jsonPrimitive.content }
            .toSet()
        for (s in listOf("ass", "ssa", "srt", "vtt", "pgssub", "dvdsub")) {
            assertTrue(s in subtitleFormats, "Missing subtitle format $s")
        }
    }

    @Test
    fun playbackPlanDistinguishesDirectPlayDirectStreamAndTranscodeAndReportsPlayMethod() = runTest {
        val capturedReports = CopyOnWriteArrayList<Pair<String, String>>()
        val playbackInfoCalls = CopyOnWriteArrayList<String>()
        val activeEncodingsDeletes = CopyOnWriteArrayList<String>()
        var nextPlaybackInfoJson = ""

        val okClient = IptvHttpClient.createGuardedClient(upstreamDns = fakePublicDns(), defaultAllowPrivateLan = false)
            .newBuilder()
            .addInterceptor { chain ->
                val req = chain.request()
                val path = req.url.encodedPath
                val bodyBuf = Buffer()
                req.body?.writeTo(bodyBuf)
                val bodyText = bodyBuf.readUtf8()
                when {
                    path.endsWith("/PlaybackInfo") -> {
                        playbackInfoCalls.add(bodyText)
                        Response.Builder()
                            .request(req)
                            .protocol(Protocol.HTTP_1_1)
                            .code(200)
                            .message("OK")
                            .body(nextPlaybackInfoJson.toResponseBody("application/json".toMediaType()))
                            .build()
                    }
                    path.endsWith("/Sessions/Playing") ||
                        path.endsWith("/Sessions/Playing/Progress") ||
                        path.endsWith("/Sessions/Playing/Stopped") -> {
                        capturedReports.add(path to bodyText)
                        Response.Builder()
                            .request(req)
                            .protocol(Protocol.HTTP_1_1)
                            .code(204)
                            .message("No Content")
                            .body(ByteArray(0).toResponseBody(null))
                            .build()
                    }
                    path.endsWith("/Videos/ActiveEncodings") -> {
                        activeEncodingsDeletes.add("${req.method} ${req.url}")
                        Response.Builder()
                            .request(req)
                            .protocol(Protocol.HTTP_1_1)
                            .code(204)
                            .message("No Content")
                            .body(ByteArray(0).toResponseBody(null))
                            .build()
                    }
                    else -> Response.Builder()
                        .request(req)
                        .protocol(Protocol.HTTP_1_1)
                        .code(404)
                        .message("Not Found")
                        .body(ByteArray(0).toResponseBody(null))
                        .build()
                }
            }
            .build()

        val client = JellyfinClient(IptvHttpClient(okClient))
        val cfg = JellyfinConfig(
            enabled = true,
            serverUrl = "https://jf.example.com",
            userId = "u1",
            accessToken = "tok-1",
            deviceId = "dev-1",
        )

        // 1. DirectStream (container remux: SupportsDirectPlay = false, SupportsDirectStream = true)
        nextPlaybackInfoJson = """
            {
              "PlaySessionId": "ps-ds",
              "MediaSources": [{
                "Id": "ms-1",
                "Container": "avi",
                "SupportsDirectPlay": false,
                "SupportsDirectStream": true,
                "DirectStreamUrl": "/Videos/item-1/stream.mkv?static=false&mediaSourceId=ms-1&api_key=tok-1",
                "DefaultAudioStreamIndex": 1,
                "DefaultSubtitleStreamIndex": 2,
                "MediaStreams": [
                  {"Index": 0, "Type": "Video", "Codec": "h264", "VideoRangeType": "HDR10"},
                  {"Index": 1, "Type": "Audio", "Codec": "aac", "IsDefault": true},
                  {"Index": 2, "Type": "Subtitle", "Codec": "srt", "IsExternal": true, "DeliveryMethod": "External", "DeliveryUrl": "/Videos/item-1/ms-1/Subtitles/2/Stream.srt?api_key=tok-1"}
                ]
              }]
            }
        """.trimIndent()
        val dsPlan = client.fetchPlaybackPlanAsync(cfg, "item-1")
        // Must NOT trigger unnecessary second forceTranscode call on DirectStream!
        assertEquals(1, playbackInfoCalls.size)
        assertFalse(dsPlan.supportsDirectPlay)
        assertTrue(dsPlan.supportsDirectStream)
        assertEquals(JellyfinPlayMethod.DIRECT_STREAM, dsPlan.playMethod)
        assertNotNull(dsPlan.directStreamUrl)
        assertFalse("api_key" in dsPlan.directStreamUrl!!)
        assertEquals(1, dsPlan.selectedAudioStreamIndex)
        assertEquals(2, dsPlan.selectedSubtitleStreamIndex)
        assertEquals(dsPlan.directStreamUrl, dsPlan.effectiveStreamUrl())

        client.reportPlaybackStartAsync(cfg, dsPlan, positionMs = 0L, isTranscoding = true)
        client.reportPlaybackProgressAsync(cfg, dsPlan, positionMs = 5_000L, isPaused = true, isTranscoding = true)
        client.reportPlaybackStoppedAsync(cfg, dsPlan, positionMs = 12_000L, isTranscoding = true)

        assertEquals(3, capturedReports.size)
        val startJson = json.parseToJsonElement(capturedReports[0].second).jsonObject
        val progJson = json.parseToJsonElement(capturedReports[1].second).jsonObject
        val stopJson = json.parseToJsonElement(capturedReports[2].second).jsonObject
        assertEquals("DirectStream", startJson["PlayMethod"]?.jsonPrimitive?.contentOrNull)
        assertEquals("DirectStream", progJson["PlayMethod"]?.jsonPrimitive?.contentOrNull)
        assertEquals(true, progJson["IsPaused"]?.jsonPrimitive?.booleanOrNull)
        assertEquals(1, progJson["AudioStreamIndex"]?.jsonPrimitive?.intOrNull)
        assertEquals(2, progJson["SubtitleStreamIndex"]?.jsonPrimitive?.intOrNull)
        assertEquals("DirectStream", stopJson["PlayMethod"]?.jsonPrimitive?.contentOrNull)
        assertNull(stopJson["IsPaused"])
        assertNull(stopJson["CanSeek"])
        assertEquals(1, activeEncodingsDeletes.size)
        assertTrue(activeEncodingsDeletes.single().startsWith("DELETE "))
        assertTrue("playSessionId=ps-ds" in activeEncodingsDeletes.single())

        // 2. DirectPlay & Transcode PlayMethod reporting
        capturedReports.clear()
        activeEncodingsDeletes.clear()
        val dpPlan = dsPlan.copy(
            playSessionId = "ps-dp",
            supportsDirectPlay = true,
            supportsDirectStream = false,
            playMethod = JellyfinPlayMethod.DIRECT_PLAY,
        )
        client.reportPlaybackStoppedAsync(cfg, dpPlan, positionMs = 90_000L, isTranscoding = false)
        assertEquals("DirectPlay", json.parseToJsonElement(capturedReports.single().second).jsonObject["PlayMethod"]?.jsonPrimitive?.contentOrNull)
        assertTrue(activeEncodingsDeletes.isEmpty())

        capturedReports.clear()
        activeEncodingsDeletes.clear()
        val trPlan = dsPlan.copy(
            playSessionId = "ps-tr",
            supportsDirectPlay = false,
            supportsDirectStream = false,
            playMethod = JellyfinPlayMethod.TRANSCODE,
        )
        client.reportPlaybackStoppedAsync(cfg, trPlan, positionMs = 45_000L, isTranscoding = true)
        assertEquals("Transcode", json.parseToJsonElement(capturedReports.single().second).jsonObject["PlayMethod"]?.jsonPrimitive?.contentOrNull)
        assertEquals(1, activeEncodingsDeletes.size)
        assertTrue(activeEncodingsDeletes.single().startsWith("DELETE "))
        assertTrue("playSessionId=ps-tr" in activeEncodingsDeletes.single())
    }

    @Test
    fun offlineJellyfinDownloadUsesItemsDownloadWithStaticFallbackAndPersistsTokenFreeUrl() = runTest {
        val (db, dir) = createTempDb()
        val downloadsDir = File(dir, "downloads").apply { mkdirs() }
        val secretToken = "jf-secret-token-wave4c"
        val baseUrl = "https://jf.example.com"
        val payload = "JELLYFIN-MKV-BYTES-0123456789".encodeToByteArray()
        val seenRequests = CopyOnWriteArrayList<Triple<String, String?, String?>>()

        val okClient = IptvHttpClient.createGuardedClient(upstreamDns = fakePublicDns(), defaultAllowPrivateLan = false)
            .newBuilder()
            .addInterceptor { chain ->
                val req = chain.request()
                val url = req.url.toString()
                seenRequests.add(Triple(url, req.header("X-Emby-Token"), req.header("Authorization")))
                when {
                    "/Items/jf-movie-1/Download" in url -> Response.Builder()
                        .request(req)
                        .protocol(Protocol.HTTP_1_1)
                        .code(403)
                        .message("Forbidden")
                        .body(ByteArray(0).toResponseBody(null))
                        .build()
                    "/Videos/jf-movie-1/stream" in url && "Static=true" in url -> Response.Builder()
                        .request(req)
                        .protocol(Protocol.HTTP_1_1)
                        .code(200)
                        .message("OK")
                        .header("Content-Length", payload.size.toString())
                        .body(payload.toResponseBody("video/mp4".toMediaType()))
                        .build()
                    else -> Response.Builder()
                        .request(req)
                        .protocol(Protocol.HTTP_1_1)
                        .code(404)
                        .message("Not Found")
                        .body(ByteArray(0).toResponseBody(null))
                        .build()
                }
            }
            .build()

        val fakeVault = object : SourceSecretProvider, JellyfinSecretStore {
            override fun getSecrets(sourceId: String) = SourceSecrets()
            override fun setSecrets(sourceId: String, secrets: SourceSecrets) {}
            override fun deleteSecrets(sourceId: String) {}
            override fun allSecrets(): Map<String, SourceSecrets> = emptyMap()
            override fun getJellyfinConfig() = JellyfinConfig(
                enabled = true,
                serverUrl = baseUrl,
                userId = "u1",
                accessToken = secretToken,
                deviceId = "dev-dl",
            )
            override fun setJellyfinConfig(config: JellyfinConfig) {}
            override fun clearJellyfinConfig() {}
        }

        try {
            val mgr = VodDownloadManager(
                dao = db.vodDownloadDao(),
                downloadsDir = downloadsDir.absolutePath.toPath(),
                httpClient = IptvHttpClient(okClient),
                secretProvider = fakeVault,
            )
            val enqueued = mgr.enqueueJellyfinDownload(
                downloadId = "jf_dl_1",
                item = JellyfinItem(id = "jf-movie-1", name = "Test Film", type = "Movie"),
                serverUrl = baseUrl,
                streamRefOverride = "$baseUrl/Items/jf-movie-1/Download?api_key=$secretToken",
                containerExt = "mp4",
            )
            val persisted = db.vodDownloadDao().getById(enqueued.downloadId)!!
            assertFalse(secretToken in persisted.streamRef)
            assertFalse("api_key" in persisted.streamRef)
            assertEquals("$baseUrl/Items/jf-movie-1/Download", persisted.streamRef)

            val done = mgr.download(enqueued.downloadId, request = null)
            assertEquals(VodDownloadEntity.STATUS_COMPLETED, done.status)
            assertEquals(payload.size.toLong(), done.bytesDownloaded)
            assertEquals(payload.decodeToString(), File(done.localPath).readBytes().decodeToString())
            assertTrue(seenRequests.any { "/Items/jf-movie-1/Download" in it.first })
            val fallbackReq = seenRequests.first { "/Videos/jf-movie-1/stream" in it.first }
            assertEquals(secretToken, fallbackReq.second)
            assertTrue(fallbackReq.third?.contains(secretToken) == true)
        } finally {
            db.close()
            dir.deleteRecursively()
        }
    }

    @Test
    fun http416RangeResumeRequiresMatchingLengthAndPersistedValidator() = runTest {
        val (db, dir) = createTempDb()
        val downloadsDir = File(dir, "downloads").apply { mkdirs() }
        val completeBytes = "0123456789".encodeToByteArray() // 10 bytes
        val mismatchServerBytes = "FRESH-PAYLOAD".encodeToByteArray() // 13 bytes
        var exactFullRequests = 0

        val okClient = IptvHttpClient.createGuardedClient(upstreamDns = fakePublicDns(), defaultAllowPrivateLan = false)
            .newBuilder()
            .addInterceptor { chain ->
                val req = chain.request()
                val url = req.url.toString()
                val range = req.header("Range")
                when {
                    "/exact-complete.mp4" in url -> {
                        if (range == "bytes=${completeBytes.size}-") {
                            Response.Builder()
                                .request(req)
                                .protocol(Protocol.HTTP_1_1)
                                .code(416)
                                .message("Range Not Satisfiable")
                                .header("Content-Range", "bytes */${completeBytes.size}")
                                .header("ETag", "\"existing-video\"")
                                .body(ByteArray(0).toResponseBody(null))
                                .build()
                        } else {
                            if (req.method == "GET") exactFullRequests++
                            Response.Builder()
                                .request(req)
                                .protocol(Protocol.HTTP_1_1)
                                .code(200)
                                .message("OK")
                                .header("Content-Length", completeBytes.size.toString())
                                .body(completeBytes.toResponseBody("video/mp4".toMediaType()))
                                .build()
                        }
                    }
                    "/mismatch-reset.mp4" in url || "/changed-validator.mp4" in url -> {
                        if (range != null) {
                            Response.Builder()
                                .request(req)
                                .protocol(Protocol.HTTP_1_1)
                                .code(416)
                                .message("Range Not Satisfiable")
                                .header("Content-Range", "bytes */${mismatchServerBytes.size}")
                                .apply {
                                    if ("/changed-validator.mp4" in url) header("ETag", "\"current-video\"")
                                }
                                .body(ByteArray(0).toResponseBody(null))
                                .build()
                        } else {
                            if (req.method == "GET") assertNull(req.header("If-Range"))
                            Response.Builder()
                                .request(req)
                                .protocol(Protocol.HTTP_1_1)
                                .code(200)
                                .message("OK")
                                .header("Content-Length", mismatchServerBytes.size.toString())
                                .body(mismatchServerBytes.toResponseBody("video/mp4".toMediaType()))
                                .build()
                        }
                    }
                    else -> Response.Builder()
                        .request(req)
                        .protocol(Protocol.HTTP_1_1)
                        .code(404)
                        .message("Not Found")
                        .body(ByteArray(0).toResponseBody(null))
                        .build()
                }
            }
            .build()

        try {
            val mgr = VodDownloadManager(
                dao = db.vodDownloadDao(),
                downloadsDir = downloadsDir.absolutePath.toPath(),
                httpClient = IptvHttpClient(okClient),
                authHeadersResolver = { entry ->
                    if (entry.itemId == "changed-validator") {
                        mapOf("range" to "bytes=3-", "if-range" to "\"old-video\"")
                    } else {
                        emptyMap()
                    }
                },
            )

            val exactEntry = mgr.enqueue(
                downloadId = "dl_416_exact",
                sourceId = "jellyfin",
                itemKind = "jellyfin_movie",
                itemId = "m-exact",
                title = "Exact 416",
                streamRef = "https://jf.example.com/exact-complete.mp4",
            )
            val exactPart = File(mgr.partPathFor(exactEntry.localPath.toPath()).toString())
            exactPart.writeBytes(completeBytes)
            VodDownloadManager.writeDownloadCheckpoint(
                FileSystem.SYSTEM,
                mgr.checkpointPathFor(exactEntry.localPath.toPath()),
                VodDownloadManager.Companion.VodDownloadCheckpoint(
                    etag = "\"existing-video\"", totalBytes = completeBytes.size.toLong(),
                ),
            )
            val exactDone = mgr.download(exactEntry.downloadId)
            assertEquals(VodDownloadEntity.STATUS_COMPLETED, exactDone.status)
            assertEquals(completeBytes.size.toLong(), exactDone.bytesDownloaded)
            assertEquals(completeBytes.size.toLong(), exactDone.totalBytes)
            assertEquals("", exactDone.errorDetail)
            assertFalse(exactPart.exists())
            assertEquals(0, exactFullRequests)
            assertEquals(completeBytes.decodeToString(), File(exactDone.localPath).readBytes().decodeToString())

            val resetCases = listOf("mismatch-reset" to null, "changed-validator" to "\"old-video\"")
            for ((name, savedEtag) in resetCases) {
                val mismatchEntry = mgr.enqueue(
                    downloadId = "dl_416_$name",
                    sourceId = "jellyfin",
                    itemKind = "jellyfin_movie",
                    itemId = name,
                    title = "Mismatch 416 $name",
                    streamRef = "https://jf.example.com/$name.mp4",
                )
                val localPath = mismatchEntry.localPath.toPath()
                val mismatchPart = File(mgr.partPathFor(localPath).toString())
                mismatchPart.writeBytes("STALE-PAYLOAD".encodeToByteArray())
                assertEquals(mismatchServerBytes.size.toLong(), mismatchPart.length())
                if (savedEtag != null) {
                    VodDownloadManager.writeDownloadCheckpoint(
                        FileSystem.SYSTEM,
                        mgr.checkpointPathFor(localPath),
                        VodDownloadManager.Companion.VodDownloadCheckpoint(
                            etag = savedEtag, totalBytes = mismatchPart.length(),
                        ),
                    )
                }
                val mismatchDone = mgr.download(mismatchEntry.downloadId)
                assertEquals(VodDownloadEntity.STATUS_COMPLETED, mismatchDone.status)
                assertEquals(mismatchServerBytes.size.toLong(), mismatchDone.bytesDownloaded)
                assertEquals("", mismatchDone.errorDetail)
                assertFalse(mismatchPart.exists())
                assertEquals(mismatchServerBytes.decodeToString(), File(mismatchDone.localPath).readBytes().decodeToString())
            }
        } finally {
            db.close()
            dir.deleteRecursively()
        }
    }

    @Test
    fun http416MatchingWeakTagCannotProvePartialBytesComplete() {
        assertFalse(
            VodDownloadManager.validateComplete416Response(
                existingPartBytes = 10,
                probeTotalBytes = 10,
                probeEtag = "W/\"weak\"",
                probeLastModified = null,
                checkpoint = VodDownloadManager.Companion.VodDownloadCheckpoint(
                    etag = "W/\"weak\"", totalBytes = 10,
                ),
            ),
        )
    }

    @Test
    fun skipSegmentsParseCommercialRecapPreviewAlongsideIntroOutroAcross1010AndIntroSkipper() = runTest {
        val nextEndpointMode = AtomicReference("10_10")
        val okClient = IptvHttpClient.createGuardedClient(upstreamDns = fakePublicDns(), defaultAllowPrivateLan = false)
            .newBuilder()
            .addInterceptor { chain ->
                val req = chain.request()
                val path = req.url.encodedPath
                val mode = nextEndpointMode.get()
                when {
                    mode == "10_10" && "/MediaSegments/" in path -> Response.Builder()
                        .request(req)
                        .protocol(Protocol.HTTP_1_1)
                        .code(200)
                        .message("OK")
                        .body(
                            """
                            {
                              "Items": [
                                {"Id": "s1", "Type": "Recap", "StartTicks": 0, "EndTicks": 150000000},
                                {"Id": "s2", "Type": "Intro", "StartTicks": 150000000, "EndTicks": 450000000},
                                {"Id": "s3", "Type": "Commercial", "StartTicks": 600000000, "EndTicks": 900000000},
                                {"Id": "s4", "Type": "Outro", "StartTicks": 1200000000, "EndTicks": 1260000000},
                                {"Id": "s5", "Type": "Preview", "StartTicks": 1260000000, "EndTicks": 1290000000}
                              ]
                            }
                            """.trimIndent().toResponseBody("application/json".toMediaType()),
                        )
                        .build()
                    mode == "intro_skipper" && "/IntroSkipperSegments" in path -> Response.Builder()
                        .request(req)
                        .protocol(Protocol.HTTP_1_1)
                        .code(200)
                        .message("OK")
                        .body(
                            """
                            {
                              "Recap": {"Start": 0.0, "End": 12.5, "Valid": true},
                              "Introduction": {"Start": 12.5, "End": 42.0, "Valid": true},
                              "Commercial": {"Start": 300.0, "End": 330.0, "Valid": true},
                              "Credits": {"Start": 1200.0, "End": 1250.0, "Valid": true},
                              "Preview": {"Start": 1250.0, "End": 1275.0, "Valid": true}
                            }
                            """.trimIndent().toResponseBody("application/json".toMediaType()),
                        )
                        .build()
                    mode == "timestamps" && "/Timestamps" in path -> Response.Builder()
                        .request(req)
                        .protocol(Protocol.HTTP_1_1)
                        .code(200)
                        .message("OK")
                        .body(
                            """
                            {
                              "IntroStart": 10.0,
                              "IntroEnd": 40.0,
                              "CreditsStart": 1100.0,
                              "CreditsEnd": 1160.0,
                              "CommercialStart": 500.0,
                              "CommercialEnd": 545.0,
                              "Valid": true
                            }
                            """.trimIndent().toResponseBody("application/json".toMediaType()),
                        )
                        .build()
                    else -> Response.Builder()
                        .request(req)
                        .protocol(Protocol.HTTP_1_1)
                        .code(404)
                        .message("Not Found")
                        .body(ByteArray(0).toResponseBody(null))
                        .build()
                }
            }
            .build()

        val client = JellyfinClient(IptvHttpClient(okClient))
        val cfg = JellyfinConfig(enabled = true, serverUrl = "https://jf.example.com", userId = "u1", accessToken = "tok1")

        val segs1010 = client.fetchMediaSegments(cfg, "ep-1")
        assertEquals(
            listOf(
                MediaSegmentType.RECAP,
                MediaSegmentType.INTRO,
                MediaSegmentType.COMMERCIAL,
                MediaSegmentType.OUTRO,
                MediaSegmentType.PREVIEW,
            ),
            segs1010.map { it.type },
        )
        assertEquals(60_000L, segs1010[2].startMs)
        assertEquals(90_000L, segs1010[2].endMs)

        nextEndpointMode.set("intro_skipper")
        val segsPlugin = client.fetchMediaSegments(cfg, "ep-1")
        assertEquals(
            listOf(
                MediaSegmentType.RECAP,
                MediaSegmentType.INTRO,
                MediaSegmentType.COMMERCIAL,
                MediaSegmentType.OUTRO,
                MediaSegmentType.PREVIEW,
            ),
            segsPlugin.map { it.type },
        )
        assertEquals(12_500L, segsPlugin[1].startMs)
        assertEquals(42_000L, segsPlugin[1].endMs)

        nextEndpointMode.set("timestamps")
        val segsLegacy = client.fetchMediaSegments(cfg, "ep-1")
        assertEquals(listOf(MediaSegmentType.INTRO, MediaSegmentType.COMMERCIAL, MediaSegmentType.OUTRO), segsLegacy.map { it.type })
    }

    @Test
    fun udp7359DiscoveryReceivesServerJsonAndRespectsBoundedTimeoutAndLocalVsWanBitrateSplit() = runTest {
        assertEquals("who is JellyfinServer?", JellyfinClient.DISCOVERY_MESSAGE)

        // Target & reply source IP filtering: allow LAN/broadcast targets, reject loopback/public/metadata
        assertTrue(isAllowedLanUdpTargetBytes(InetAddress.getByName("192.168.1.77").address))
        assertTrue(isAllowedLanUdpTargetBytes(InetAddress.getByName("255.255.255.255").address))
        assertFalse(isAllowedLanUdpTargetBytes(InetAddress.getByName("127.0.0.1").address))
        assertFalse(isAllowedLanUdpTargetBytes(InetAddress.getByName("203.0.113.5").address))
        assertFalse(isAllowedLanUdpTargetBytes(InetAddress.getByName("169.254.169.254").address))

        assertTrue(isAllowedLanUdpReplySourceBytes(InetAddress.getByName("192.168.1.77").address))
        assertFalse(isAllowedLanUdpReplySourceBytes(InetAddress.getByName("255.255.255.255").address))
        assertFalse(isAllowedLanUdpReplySourceBytes(InetAddress.getByName("127.0.0.1").address))
        assertFalse(isAllowedLanUdpReplySourceBytes(InetAddress.getByName("203.0.113.5").address))
        assertFalse(isAllowedLanUdpReplySourceBytes(InetAddress.getByName("169.254.169.254").address))

        // Deterministic collector: filters spoofed public/loopback/metadata sources, parses LAN reply, honors monotonic timeout
        val packets = ArrayDeque(
            listOf(
                ReceivedUdpDiscoveryPacket(
                    sourceAddressBytes = InetAddress.getByName("203.0.113.5").address,
                    sourceHost = "203.0.113.5",
                    payload = """{"Address":"http://192.168.1.99:8096","Id":"spoof-pub","Name":"Spoofed"}""",
                ),
                ReceivedUdpDiscoveryPacket(
                    sourceAddressBytes = InetAddress.getByName("127.0.0.1").address,
                    sourceHost = "127.0.0.1",
                    payload = """{"Address":"http://192.168.1.98:8096","Id":"spoof-lo","Name":"Loopback"}""",
                ),
                ReceivedUdpDiscoveryPacket(
                    sourceAddressBytes = InetAddress.getByName("192.168.1.77").address,
                    sourceHost = "192.168.1.77",
                    payload = """{"Address":"http://192.168.1.77:8096","Id":"srv-77","Name":"Home Jellyfin"}""",
                ),
            ),
        )
        var fakeNowNs = 10_000_000_000L
        val discovered = collectDiscoveredJellyfinServers(
            timeoutMs = 1_000L,
            nanoTime = { fakeNowNs },
            receiveNext = { sliceMs ->
                if (packets.isNotEmpty()) {
                    packets.removeFirst()
                } else {
                    fakeNowNs += sliceMs * 1_000_000L
                    null
                }
            },
        )
        assertEquals(1, discovered.size)
        assertEquals("http://192.168.1.77:8096", discovered.single().address)
        assertEquals("srv-77", discovered.single().id)
        assertEquals("Home Jellyfin", discovered.single().name)

        // Flood protection: collector caps unique replies at 64 entries
        var floodIdx = 0
        val capped = collectDiscoveredJellyfinServers(
            timeoutMs = 1_000L,
            nanoTime = { 1_000_000_000L },
            receiveNext = {
                val i = floodIdx++
                ReceivedUdpDiscoveryPacket(
                    sourceAddressBytes = InetAddress.getByName("192.168.1.77").address,
                    sourceHost = "192.168.1.77",
                    payload = """{"Address":"http://192.168.1.77:${8000 + i}","Id":"srv-$i","Name":"Flood $i"}""",
                )
            },
        )
        assertEquals(64, capped.size)

        // Public/loopback/metadata-only targets short-circuit immediately without sending any UDP probe
        val blockedTargets = JellyfinClient.discoverServersAsync(
            timeoutMs = 150L,
            port = 7359,
            targetAddresses = listOf("127.0.0.1", "203.0.113.5", "169.254.169.254"),
        )
        assertTrue(blockedTargets.isEmpty())

        // Local vs WAN bitrate resolution
        assertEquals(JellyfinNetworkRoute.LOCAL_LAN, JellyfinClient.resolveNetworkRoute("http://192.168.1.77:8096", isLocalTransport = true))
        assertEquals(JellyfinNetworkRoute.REMOTE_WAN, JellyfinClient.resolveNetworkRoute("https://jellyfin.example.com", isLocalTransport = true))
        assertEquals(JellyfinNetworkRoute.REMOTE_WAN, JellyfinClient.resolveNetworkRoute("https://jellyfin.example.com", isLocalTransport = false))

        assertEquals(0, JellyfinClient.resolveEffectiveMaxBitrateBps(JellyfinNetworkRoute.LOCAL_LAN, localMaxBitrateMbps = 0, remoteMaxBitrateMbps = 6, legacyFallbackBps = 4_000_000))
        assertEquals(6_000_000, JellyfinClient.resolveEffectiveMaxBitrateBps(JellyfinNetworkRoute.REMOTE_WAN, localMaxBitrateMbps = 0, remoteMaxBitrateMbps = 6, legacyFallbackBps = 4_000_000))
        assertEquals(4_000_000, JellyfinClient.resolveEffectiveMaxBitrateBps(JellyfinNetworkRoute.LOCAL_LAN, localMaxBitrateMbps = null, remoteMaxBitrateMbps = null, legacyFallbackBps = 4_000_000))
    }
}
