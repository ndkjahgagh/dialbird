package com.dialbird.app.jellyfin

import com.dialbird.app.closeForTest
import com.dialbird.app.data.config.JellyfinConfig
import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.ingest.IptvHttpClient
import com.dialbird.app.player.ConversionEvidence
import java.net.InetAddress
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.Dns
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import okio.IOException

/**
 * Permanent regression suite for P02 & P03-data:
 * - Decoder recovery pins the original MediaSourceId across server reordering and fails closed if absent.
 * - Direct-play-disabled requests disallow DirectStream and VideoStreamCopy.
 * - TranscodingUrls carrying VideoCodec=copy or CopyVideoStream=true are rejected when video transcode is required.
 * - Item detail parsing populates primaryMediaSourceId from MediaSources[0].Id.
 */
class P02JellyfinNegotiationRegressionTest {

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }
    private val createdClients = mutableListOf<okhttp3.OkHttpClient>()

    @AfterTest
    fun cleanup() {
        createdClients.forEach { it.closeForTest() }
        createdClients.clear()
        StreamUrlResolver.resetConfiguredSecretsForTest()
    }

    private fun fakePublicDns(): Dns = object : Dns {
        override fun lookup(hostname: String): List<InetAddress> =
            listOf(InetAddress.getByName("203.0.113.42"))
    }

    private fun mediaSourceJson(id: String, videoCodecParam: String = "h264"): String =
        """{"Id":"$id","Bitrate":4000000,"Container":"mkv","SupportsDirectPlay":true,"SupportsDirectStream":true,"TranscodingUrl":"/Videos/film/master.m3u8?MediaSourceId=$id&VideoCodec=$videoCodecParam","MediaStreams":[{"Index":0,"Type":"Video","Codec":"hevc"},{"Index":1,"Type":"Audio","Codec":"aac","IsDefault":true}]}"""

    @Test
    fun retryWithReorderedSourcesPinsOriginalMediaSourceAndNeverSwitchesEdition() {
        val initialRaw = """{"PlaySessionId":"ps-1","MediaSources":[${mediaSourceJson("B")},${mediaSourceJson("A")}]}"""
        val initial = JellyfinClient.parsePlaybackInfoResponse(
            serverUrl = "https://jf.example.com",
            itemId = "film",
            rawJson = initialRaw,
            maxBitrateBps = 8_000_000,
            authHeaderValue = "",
            allowPrivateLan = false,
            forceTranscode = false,
        )
        assertEquals("B", initial.mediaSourceId)
        assertEquals(JellyfinPlayMethod.DIRECT_PLAY, initial.playMethod)
        assertFalse(initial.videoCodecCopied)
        assertFalse(initial.confirmedVideoTranscode)
        assertEquals(ConversionEvidence.SERVER_DECLARED_COPY, initial.conversionEvidence)

        // Server reorders MediaSources to [A, B] during decoder recovery.
        val reorderedRaw = """{"PlaySessionId":"ps-2","MediaSources":[${mediaSourceJson("A")},${mediaSourceJson("B")}]}"""
        val recovered = JellyfinClient.parsePlaybackInfoResponse(
            serverUrl = "https://jf.example.com",
            itemId = "film",
            rawJson = reorderedRaw,
            maxBitrateBps = 8_000_000,
            authHeaderValue = "",
            allowPrivateLan = false,
            forceTranscode = true,
            preferredMediaSourceId = initial.mediaSourceId,
        )
        assertEquals("B", recovered.mediaSourceId)
        assertEquals(JellyfinPlayMethod.TRANSCODE, recovered.playMethod)
        assertFalse(recovered.videoCodecCopied)
        assertTrue(recovered.confirmedVideoTranscode)
        assertEquals(ConversionEvidence.SERVER_DECLARED_TRANSCODE, recovered.conversionEvidence)
        assertNotNull(recovered.transcodeHlsUrl)
        assertTrue("MediaSourceId=B" in recovered.transcodeHlsUrl!!)
    }

    @Test
    fun missingPreferredMediaSourceFailsClosedInsteadOfSwitchingToAnotherVersion() {
        val missingBRaw = """{"PlaySessionId":"ps-3","MediaSources":[${mediaSourceJson("A")},${mediaSourceJson("C")}]}"""
        val err = assertFailsWith<IOException> {
            JellyfinClient.parsePlaybackInfoResponse(
                serverUrl = "https://jf.example.com",
                itemId = "film",
                rawJson = missingBRaw,
                maxBitrateBps = 8_000_000,
                authHeaderValue = "",
                allowPrivateLan = false,
                forceTranscode = true,
                preferredMediaSourceId = "B",
            )
        }
        assertTrue("B" in err.message.orEmpty(), "Expected missing source ID in message: ${err.message}")
    }

    @Test
    fun buildPlaybackInfoPayloadDisallowsDirectStreamAndVideoCopyWhenDirectPlayDisabled() {
        val forcedBody = json.parseToJsonElement(
            JellyfinClient.buildPlaybackInfoPayload(
                userId = "u1",
                maxStreamingBitrateBps = 8_000_000,
                enableDirectPlay = false,
                mediaSourceId = "B",
            ),
        ).jsonObject
        assertEquals(false, forcedBody["EnableDirectPlay"]?.jsonPrimitive?.booleanOrNull)
        assertEquals(false, forcedBody["EnableDirectStream"]?.jsonPrimitive?.booleanOrNull)
        assertEquals(true, forcedBody["EnableTranscoding"]?.jsonPrimitive?.booleanOrNull)
        assertEquals(false, forcedBody["AllowVideoStreamCopy"]?.jsonPrimitive?.booleanOrNull)
        assertEquals(false, forcedBody["AllowAudioStreamCopy"]?.jsonPrimitive?.booleanOrNull)
        assertEquals("B", forcedBody["MediaSourceId"]?.jsonPrimitive?.contentOrNull)

        // Direct play enabled retains stream copy permissions and omits blank MediaSourceId.
        val directBody = json.parseToJsonElement(
            JellyfinClient.buildPlaybackInfoPayload(
                userId = "u1",
                maxStreamingBitrateBps = 8_000_000,
                enableDirectPlay = true,
            ),
        ).jsonObject
        assertEquals(true, directBody["EnableDirectPlay"]?.jsonPrimitive?.booleanOrNull)
        assertEquals(true, directBody["EnableDirectStream"]?.jsonPrimitive?.booleanOrNull)
        assertEquals(true, directBody["AllowVideoStreamCopy"]?.jsonPrimitive?.booleanOrNull)
        assertEquals(true, directBody["AllowAudioStreamCopy"]?.jsonPrimitive?.booleanOrNull)
        assertNull(directBody["MediaSourceId"])

        // Video-only transcode recovery can disallow video copy while preserving compatible audio copy.
        val videoOnlyBody = json.parseToJsonElement(
            JellyfinClient.buildPlaybackInfoPayload(
                userId = "u1",
                maxStreamingBitrateBps = 8_000_000,
                enableDirectPlay = false,
                mediaSourceId = "B",
                allowVideoStreamCopy = false,
                allowAudioStreamCopy = true,
            ),
        ).jsonObject
        assertEquals(false, videoOnlyBody["AllowVideoStreamCopy"]?.jsonPrimitive?.booleanOrNull)
        assertEquals(true, videoOnlyBody["AllowAudioStreamCopy"]?.jsonPrimitive?.booleanOrNull)
    }

    @Test
    fun videoCodecCopyTranscodeUrlIsRejectedWhenVideoTranscodeRequired() {
        assertTrue(JellyfinClient.isVideoStreamCopyTranscodeUrl("https://jf.example.com/Videos/film/master.m3u8?VideoCodec=copy"))
        assertTrue(JellyfinClient.isVideoStreamCopyTranscodeUrl("https://jf.example.com/Videos/film/master.m3u8?videoCodec=COPY"))
        assertTrue(JellyfinClient.isVideoStreamCopyTranscodeUrl("https://jf.example.com/Videos/film/master.m3u8?VideoCodec=h264,copy"))
        assertTrue(JellyfinClient.isVideoStreamCopyTranscodeUrl("https://jf.example.com/Videos/film/master.m3u8?CopyVideoStream=true"))
        assertFalse(JellyfinClient.isVideoStreamCopyTranscodeUrl("https://jf.example.com/Videos/film/master.m3u8?VideoCodec=h264"))

        val copyRaw = """{"PlaySessionId":"ps-copy","MediaSources":[${mediaSourceJson("B", "copy")},${mediaSourceJson("A", "copy")}]}"""
        assertFailsWith<IOException> {
            JellyfinClient.parsePlaybackInfoResponse(
                serverUrl = "https://jf.example.com",
                itemId = "film",
                rawJson = copyRaw,
                maxBitrateBps = 8_000_000,
                authHeaderValue = "",
                allowPrivateLan = false,
                forceTranscode = true,
                preferredMediaSourceId = "B",
            )
        }

        val copyFlagRaw = """{"PlaySessionId":"ps-copy2","MediaSources":[{"Id":"B","Bitrate":4000000,"Container":"mkv","SupportsDirectPlay":false,"TranscodingUrl":"/Videos/film/master.m3u8?MediaSourceId=B&CopyVideoStream=true","MediaStreams":[{"Index":0,"Type":"Video","Codec":"hevc"}]}]}"""
        assertFailsWith<IOException> {
            JellyfinClient.parsePlaybackInfoResponse(
                serverUrl = "https://jf.example.com",
                itemId = "film",
                rawJson = copyFlagRaw,
                maxBitrateBps = 8_000_000,
                authHeaderValue = "",
                allowPrivateLan = false,
                forceTranscode = true,
                preferredMediaSourceId = "B",
            )
        }
    }

    @Test
    fun fetchPlaybackPlanAsyncForwardsPinnedSourceAndItemDetailParsesPrimaryMediaSourceId(): Unit = runBlocking {
        val postedBodies = CopyOnWriteArrayList<String>()
        var nextTranscodeCodec = "h264"
        val okClient = IptvHttpClient.createGuardedClient(upstreamDns = fakePublicDns(), defaultAllowPrivateLan = false)
            .newBuilder()
            .addInterceptor { chain ->
                val req = chain.request()
                val buf = Buffer()
                req.body?.writeTo(buf)
                val body = when {
                    req.url.encodedPath.endsWith("/PlaybackInfo") -> {
                        postedBodies.add(buf.readUtf8())
                        """{"PlaySessionId":"ps-live","MediaSources":[${mediaSourceJson("A", nextTranscodeCodec)},${mediaSourceJson("B", nextTranscodeCodec)}]}"""
                    }
                    req.url.encodedPath.endsWith("/Users/u1/Items/film") -> {
                        """{"Id":"film","Name":"Test Film","Type":"Movie","RunTimeTicks":6000000000,"MediaSources":[{"Id":"version42","Container":"mkv"},{"Id":"version99","Container":"mp4"}]}"""
                    }
                    else -> "{}"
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
        createdClients += okClient

        val client = JellyfinClient(IptvHttpClient(okClient))
        val cfg = JellyfinConfig(
            enabled = true,
            serverUrl = "https://jf.example.com",
            userId = "u1",
            accessToken = "test-token",
            deviceId = "dev-p02",
        )

        val detail = client.fetchItemDetailAsync(cfg, "film")
        assertEquals("version42", detail.primaryMediaSourceId)

        val plan = client.fetchPlaybackPlanAsync(
            config = cfg,
            itemId = "film",
            forceTranscode = true,
            mediaSourceId = "B",
        )
        assertEquals("B", plan.mediaSourceId)
        assertEquals(JellyfinPlayMethod.TRANSCODE, plan.playMethod)
        assertTrue(plan.confirmedVideoTranscode)
        assertFalse(plan.videoCodecCopied)

        val sent = json.parseToJsonElement(postedBodies.single()).jsonObject
        assertEquals("B", sent["MediaSourceId"]?.jsonPrimitive?.contentOrNull)
        assertEquals(false, sent["EnableDirectPlay"]?.jsonPrimitive?.booleanOrNull)
        assertEquals(false, sent["EnableDirectStream"]?.jsonPrimitive?.booleanOrNull)
        assertEquals(false, sent["AllowVideoStreamCopy"]?.jsonPrimitive?.booleanOrNull)

        // If the server still attempts VideoCodec=copy on forced recovery, fetchPlaybackPlanAsync fails closed.
        nextTranscodeCodec = "copy"
        assertFailsWith<IOException> {
            client.fetchPlaybackPlanAsync(
                config = cfg,
                itemId = "film",
                forceTranscode = true,
                mediaSourceId = "B",
            )
        }
    }

    @Test
    fun conflictingInnerMediaSourceIdInTranscodingUrlIsRejectedWhileOmittedParamRemainsValid() {
        assertTrue(
            JellyfinClient.hasConflictingMediaSourceId(
                "https://jf.example.com/Videos/film/master.m3u8?MediaSourceId=A&VideoCodec=h264",
                "B",
            ),
        )
        assertTrue(
            JellyfinClient.hasConflictingMediaSourceId(
                "https://jf.example.com/Videos/film/master.m3u8?mediasourceid=A",
                "B",
            ),
        )
        assertFalse(
            JellyfinClient.hasConflictingMediaSourceId(
                "https://jf.example.com/Videos/film/master.m3u8?MediaSourceId=B&VideoCodec=h264",
                "B",
            ),
        )
        assertFalse(
            JellyfinClient.hasConflictingMediaSourceId(
                "https://jf.example.com/Videos/film/master.m3u8?VideoCodec=h264",
                "B",
            ),
        )

        // Pinned source B whose TranscodingUrl explicitly names A must be rejected on forced transcode.
        val conflictingRaw = """{"PlaySessionId":"ps-conflict","MediaSources":[{"Id":"B","Bitrate":4000000,"Container":"mkv","SupportsDirectPlay":true,"TranscodingUrl":"/Videos/film/master.m3u8?MediaSourceId=A&VideoCodec=h264","MediaStreams":[{"Index":0,"Type":"Video","Codec":"hevc"}]}]}"""
        val err1 = assertFailsWith<JellyfinClient.ConflictingMediaSourceIdException> {
            JellyfinClient.parsePlaybackInfoResponse(
                serverUrl = "https://jf.example.com",
                itemId = "film",
                rawJson = conflictingRaw,
                maxBitrateBps = 8_000_000,
                authHeaderValue = "",
                allowPrivateLan = false,
                forceTranscode = true,
                preferredMediaSourceId = "B",
            )
        }
        assertTrue(err1 is IOException)

        // Unpinned source B disallowing DirectPlay whose TranscodingUrl names A must also be rejected.
        val unpinnedConflictingRaw = """{"PlaySessionId":"ps-conflict2","MediaSources":[{"Id":"B","Bitrate":4000000,"Container":"mkv","SupportsDirectPlay":false,"TranscodingUrl":"/Videos/film/master.m3u8?mediasourceid=A&VideoCodec=h264","MediaStreams":[{"Index":0,"Type":"Video","Codec":"hevc"}]}]}"""
        val err2 = assertFailsWith<JellyfinClient.ConflictingMediaSourceIdException> {
            JellyfinClient.parsePlaybackInfoResponse(
                serverUrl = "https://jf.example.com",
                itemId = "film",
                rawJson = unpinnedConflictingRaw,
                maxBitrateBps = 8_000_000,
                authHeaderValue = "",
                allowPrivateLan = false,
                forceTranscode = false,
            )
        }
        assertTrue(err2 is IOException)

        // Duplicate MediaSourceId params with one conflicting value must be rejected.
        assertTrue(
            JellyfinClient.hasConflictingMediaSourceId(
                "https://jf.example.com/Videos/film/master.m3u8?MediaSourceId=B&MediaSourceId=A",
                "B",
            ),
        )

        // B-M8: Contradictory DirectStreamUrl must fail closed even when a valid TranscodingUrl is present.
        val conflictingDirectStreamRaw = """{"PlaySessionId":"ps-ds","MediaSources":[{"Id":"B","Bitrate":4000000,"Container":"mkv","SupportsDirectPlay":false,"SupportsDirectStream":true,"DirectStreamUrl":"/Videos/film/stream?MediaSourceId=A","TranscodingUrl":"/Videos/film/master.m3u8?MediaSourceId=B&VideoCodec=h264","MediaStreams":[{"Index":0,"Type":"Video","Codec":"hevc"}]}]}"""
        assertFailsWith<JellyfinClient.ConflictingMediaSourceIdException> {
            JellyfinClient.parsePlaybackInfoResponse(
                serverUrl = "https://jf.example.com",
                itemId = "film",
                rawJson = conflictingDirectStreamRaw,
                maxBitrateBps = 8_000_000,
                authHeaderValue = "",
                allowPrivateLan = false,
                forceTranscode = false,
                preferredMediaSourceId = "B",
            )
        }

        // B-M8: Unpinned multi-source selection skips candidate with conflicting DirectStreamUrl and picks clean source.
        val unpinnedMultiSourceRaw = """{"PlaySessionId":"ps-ms","MediaSources":[
            {"Id":"BAD","Bitrate":4000000,"Container":"mkv","SupportsDirectPlay":false,"SupportsDirectStream":true,"DirectStreamUrl":"/Videos/film/stream?MediaSourceId=OTHER","MediaStreams":[{"Index":0,"Type":"Video","Codec":"hevc"}]},
            {"Id":"GOOD","Bitrate":4000000,"Container":"mkv","SupportsDirectPlay":true,"MediaStreams":[{"Index":0,"Type":"Video","Codec":"h264"}]}
        ]}"""
        val pickedGood = JellyfinClient.parsePlaybackInfoResponse(
            serverUrl = "https://jf.example.com",
            itemId = "film",
            rawJson = unpinnedMultiSourceRaw,
            maxBitrateBps = 8_000_000,
            authHeaderValue = "",
            allowPrivateLan = false,
            forceTranscode = false,
        )
        assertEquals("GOOD", pickedGood.mediaSourceId)

        // UUID-normalized wantedSourceId matches hyphenated vs compact 32-char UUID.
        val uuidRaw = """{"PlaySessionId":"ps-uuid","MediaSources":[{"Id":"11111111222233334444555555555555","Bitrate":4000000,"Container":"mkv","SupportsDirectPlay":true,"MediaStreams":[{"Index":0,"Type":"Video","Codec":"h264"}]}]}"""
        val uuidPlan = JellyfinClient.parsePlaybackInfoResponse(
            serverUrl = "https://jf.example.com",
            itemId = "film",
            rawJson = uuidRaw,
            maxBitrateBps = 8_000_000,
            authHeaderValue = "",
            allowPrivateLan = false,
            preferredMediaSourceId = "11111111-2222-3333-4444-555555555555",
        )
        assertEquals("11111111222233334444555555555555", uuidPlan.mediaSourceId)
        assertEquals(ConversionEvidence.SERVER_DECLARED_COPY, uuidPlan.conversionEvidence)

        // Missing SupportsDirectPlay must not claim SERVER_DECLARED_COPY.
        val missingFlagRaw = """{"PlaySessionId":"ps-mf","MediaSources":[{"Id":"B","Bitrate":4000000,"Container":"mkv","MediaStreams":[{"Index":0,"Type":"Video","Codec":"h264"}]}]}"""
        val missingFlagPlan = JellyfinClient.parsePlaybackInfoResponse(
            serverUrl = "https://jf.example.com",
            itemId = "film",
            rawJson = missingFlagRaw,
            maxBitrateBps = 8_000_000,
            authHeaderValue = "",
            allowPrivateLan = false,
            preferredMediaSourceId = "B",
        )
        assertEquals(JellyfinPlayMethod.DIRECT_PLAY, missingFlagPlan.playMethod)
        assertEquals(ConversionEvidence.UNKNOWN, missingFlagPlan.conversionEvidence)

        // When DirectPlay is selected, a contradicting TranscodingUrl is stripped rather than leaked.
        val directPlan = JellyfinClient.parsePlaybackInfoResponse(
            serverUrl = "https://jf.example.com",
            itemId = "film",
            rawJson = conflictingRaw,
            maxBitrateBps = 8_000_000,
            authHeaderValue = "",
            allowPrivateLan = false,
            forceTranscode = false,
            preferredMediaSourceId = "B",
        )
        assertEquals(JellyfinPlayMethod.DIRECT_PLAY, directPlan.playMethod)
        assertNull(directPlan.transcodeHlsUrl)
        assertEquals(ConversionEvidence.SERVER_DECLARED_COPY, directPlan.conversionEvidence)

        // Compatibility: TranscodingUrl omitting MediaSourceId remains accepted.
        val omittedParamRaw = """{"PlaySessionId":"ps-ok","MediaSources":[{"Id":"B","Bitrate":4000000,"Container":"mkv","SupportsDirectPlay":true,"TranscodingUrl":"/Videos/film/master.m3u8?VideoCodec=h264","MediaStreams":[{"Index":0,"Type":"Video","Codec":"hevc"}]}]}"""
        val okPlan = JellyfinClient.parsePlaybackInfoResponse(
            serverUrl = "https://jf.example.com",
            itemId = "film",
            rawJson = omittedParamRaw,
            maxBitrateBps = 8_000_000,
            authHeaderValue = "",
            allowPrivateLan = false,
            forceTranscode = true,
            preferredMediaSourceId = "B",
        )
        assertEquals("B", okPlan.mediaSourceId)
        assertEquals(JellyfinPlayMethod.TRANSCODE, okPlan.playMethod)
        assertTrue(okPlan.confirmedVideoTranscode)
        assertEquals(ConversionEvidence.SERVER_DECLARED_TRANSCODE, okPlan.conversionEvidence)
    }

    @Test
    fun conversionEvidenceDistinguishesOpaqueCopyAndDeclaredTranscodeUrls() {
        val opaqueRaw = """{"PlaySessionId":"ps-op","MediaSources":[{"Id":"sat","Container":"mkv","SupportsDirectPlay":true,"TranscodingUrl":"/Videos/movie/master.m3u8","MediaStreams":[{"Index":0,"Type":"Video","Codec":"hevc"}]}]}"""
        val opaquePlan = JellyfinClient.parsePlaybackInfoResponse(
            serverUrl = "https://jf.example.com",
            itemId = "movie",
            rawJson = opaqueRaw,
            maxBitrateBps = 8_000_000,
            authHeaderValue = "",
            allowPrivateLan = false,
            forceTranscode = true,
            preferredMediaSourceId = "sat",
        )
        assertEquals(JellyfinPlayMethod.TRANSCODE, opaquePlan.playMethod)
        assertEquals(ConversionEvidence.UNKNOWN, opaquePlan.conversionEvidence)
        assertFalse(opaquePlan.confirmedVideoTranscode)
        assertFalse(opaquePlan.videoCodecCopied)

        // Optional copy transcode (when forceTranscode == false and DirectPlay == false) reports SERVER_DECLARED_COPY.
        val copyNonForcedRaw = """{"PlaySessionId":"ps-cp","MediaSources":[{"Id":"sat","Container":"mkv","SupportsDirectPlay":false,"TranscodingUrl":"/Videos/movie/master.m3u8?VideoCodec=copy","MediaStreams":[{"Index":0,"Type":"Video","Codec":"hevc"}]}]}"""
        val copyPlan = JellyfinClient.parsePlaybackInfoResponse(
            serverUrl = "https://jf.example.com",
            itemId = "movie",
            rawJson = copyNonForcedRaw,
            maxBitrateBps = 8_000_000,
            authHeaderValue = "",
            allowPrivateLan = false,
            forceTranscode = false,
            preferredMediaSourceId = "sat",
        )
        assertEquals(JellyfinPlayMethod.TRANSCODE, copyPlan.playMethod)
        assertEquals(ConversionEvidence.SERVER_DECLARED_COPY, copyPlan.conversionEvidence)
        assertFalse(copyPlan.confirmedVideoTranscode)
        assertTrue(copyPlan.videoCodecCopied)

        assertEquals(
            ConversionEvidence.SERVER_DECLARED_COPY,
            JellyfinClient.classifyTranscodeUrlVideoConversion("https://jf.example.com/Videos/movie/master.m3u8?VideoCodec=h264&VideoCodec=copy"),
        )
    }

    @Test
    fun parseItemsAndDetailNormalizeProviderIdsLowercaseAndTrimBlankValues(): Unit = runBlocking {
        val raw = """
            {
              "TotalRecordCount": 2,
              "Items": [
                {
                  "Id": "m-1",
                  "Name": "The Matrix",
                  "Type": "Movie",
                  "ProviderIds": {
                    "Imdb": " tt0133093 ",
                    "Tmdb": "603",
                    "TVDB": "   ",
                    "FakeBool": true,
                    "FakeNum": 12345
                  }
                },
                {
                  "Id": "s-1",
                  "Name": "Andor",
                  "Type": "Series",
                  "ProviderIds": {
                    "Tvdb": "393189",
                    "IMDb": "tt9253284"
                  }
                }
              ]
            }
        """.trimIndent()
        val page = JellyfinClient.parseItemsEnvelopePage(raw)
        assertEquals(2, page.items.size)
        assertEquals(mapOf("imdb" to "tt0133093", "tmdb" to "603"), page.items[0].providerIds)
        assertEquals(mapOf("tvdb" to "393189", "imdb" to "tt9253284"), page.items[1].providerIds)

        val arrayItems = JellyfinClient.parseItemsArrayOrEnvelope(
            """[{"Id":"m-2","Name":"No Providers","Type":"Movie"}]""",
        )
        assertEquals(emptyMap(), arrayItems.single().providerIds)

        // Verify fetchItemDetailAsync parses ProviderIds strictly and fetchPlaybackPlanAsync fails closed on malformed JSON.
        var playbackReply = "{bad-json"
        val okClient = IptvHttpClient.createGuardedClient(upstreamDns = fakePublicDns(), defaultAllowPrivateLan = false)
            .newBuilder()
            .addInterceptor { chain ->
                val req = chain.request()
                val body = when {
                    req.url.encodedPath.endsWith("/Users/u1/Items/m-1") ->
                        """{"Id":"m-1","Name":"The Matrix","Type":"Movie","ProviderIds":{"IMDb":" tt0133093 ","Tmdb":"603","Bool":true}}"""
                    req.url.encodedPath.endsWith("/PlaybackInfo") -> playbackReply
                    else -> "{}"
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
        createdClients += okClient
        val client = JellyfinClient(IptvHttpClient(okClient))
        val cfg = JellyfinConfig(
            enabled = true,
            serverUrl = "https://jf.example.com",
            userId = "u1",
            accessToken = "tok",
            deviceId = "dev-p02-detail",
        )
        val detail = client.fetchItemDetailAsync(cfg, "m-1")
        assertEquals(mapOf("imdb" to "tt0133093", "tmdb" to "603"), detail.providerIds)
        assertFailsWith<IOException> {
            client.fetchPlaybackPlanAsync(cfg, itemId = "m-1", forceTranscode = true)
        }
    }
}
