package com.dialbird.app

import com.dialbird.app.data.config.SourceSecrets
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.ingest.DispatcharrChannelMatcher
import com.dialbird.app.data.ingest.DispatcharrConfig
import com.dialbird.app.data.ingest.DispatcharrDvrClient
import com.dialbird.app.data.ingest.DispatcharrDvrPermissionPolicy
import com.dialbird.app.data.ingest.DispatcharrDvrPrivilege
import com.dialbird.app.data.ingest.DispatcharrDvrReconciler
import com.dialbird.app.data.ingest.DispatcharrRecordingStatus
import com.dialbird.app.data.ingest.DispatcharrServerChannel
import com.dialbird.app.data.ingest.DispatcharrServerRecording
import com.dialbird.app.data.ingest.DispatcharrUrls
import com.dialbird.app.data.ingest.IptvHttpClient
import kotlinx.coroutines.runBlocking
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger

class DispatcharrDvrClientTest {
    private val cfg = DispatcharrConfig(baseUrl = "https://dvr.example.com:8443")

    private fun jsonResponse(chain: Interceptor.Chain, code: Int, body: String): Response =
        Response.Builder()
            .request(chain.request())
            .protocol(Protocol.HTTP_1_1)
            .code(code)
            .message(if (code in 200..299) "OK" else "Error")
            .body(body.toResponseBody("application/json".toMediaType()))
            .build()

    @Test
    fun permissionPolicyClassifiesNoneViewManageAndAdminUserLevel() {
        assertEquals(
            DispatcharrDvrPrivilege.MANAGE,
            DispatcharrDvrPermissionPolicy.parseUserCapability("""{"id":1,"user_level":10}""").privilege,
        )
        assertEquals(
            DispatcharrDvrPrivilege.MANAGE,
            DispatcharrDvrPermissionPolicy.parseUserCapability("""{"id":2,"user_level":1,"dvr_permission":"manage"}""").privilege,
        )
        assertEquals(
            DispatcharrDvrPrivilege.VIEW,
            DispatcharrDvrPermissionPolicy.parseUserCapability("""{"id":3,"user_level":1,"permissions":{"dvr":"view"}}""").privilege,
        )
        assertEquals(
            DispatcharrDvrPrivilege.NONE,
            DispatcharrDvrPermissionPolicy.parseUserCapability("""{"id":4,"user_level":10,"dvr_permission":"none"}""").privilege,
        )
    }

    @Test
    fun serverRoleLimitsOverrideCustomDvrAccess() {
        val streamer = DispatcharrDvrPermissionPolicy.parseUserCapability(
            """{"user_level":0,"custom_properties":{"dvr_access":"manage"}}""",
        )
        assertTrue(streamer.authenticated)
        assertEquals(DispatcharrDvrPrivilege.NONE, streamer.privilege)
        assertEquals(
            DispatcharrDvrPrivilege.NONE,
            DispatcharrDvrPermissionPolicy.parseUserCapability("""{"user_level":0}""").privilege,
        )
        assertEquals(
            DispatcharrDvrPrivilege.MANAGE,
            DispatcharrDvrPermissionPolicy.parseUserCapability(
                """{"user_level":10,"custom_properties":{"dvr_access":"none"}}""",
            ).privilege,
        )
    }

    @Test
    fun standardUserUsesCustomDvrAccessAndDefaultsToView() {
        val cases = mapOf(
            """{"dvr_access":"manage"}""" to DispatcharrDvrPrivilege.MANAGE,
            """{"dvr_access":"view"}""" to DispatcharrDvrPrivilege.VIEW,
            """{"dvr_access":"none"}""" to DispatcharrDvrPrivilege.NONE,
            """{"dvr_access":"admin"}""" to DispatcharrDvrPrivilege.VIEW,
            """{"dvr_access":null}""" to DispatcharrDvrPrivilege.VIEW,
            """{}""" to DispatcharrDvrPrivilege.VIEW,
        )
        for ((properties, expected) in cases) {
            val capability = DispatcharrDvrPermissionPolicy.parseUserCapability(
                """{"user_level":1,"custom_properties":$properties}""",
            )
            assertEquals(properties, expected, capability.privilege)
        }
        assertEquals(
            DispatcharrDvrPrivilege.VIEW,
            DispatcharrDvrPermissionPolicy.parseUserCapability("""{"user_level":1}""").privilege,
        )
    }

    @Test
    fun dispatcharrManualJobsAndNestedStatusesAreVisibleToTheDvr() {
        val client = DispatcharrDvrClient()
        val items = client.parseRecordings(
            cfg,
            """[
                {"id":1,"channel":42,"start_time":"2099-04-03T10:00:00Z","end_time":"2099-04-03T10:01:00Z",
                 "task_id":"test","custom_properties":{"title":"Manual"}},
                {"id":2,"channel":42,"custom_properties":{"status":"recording","file_url":"/api/channels/recordings/2/hls/index.m3u8"}},
                {"id":3,"channel":42,"custom_properties":{"status":"completed","program":{"title":"From guide"}}},
                {"id":4,"channel":42,"custom_properties":{"status":"interrupted","interrupted_reason":"Stream lost"}},
                {"id":5,"channel":42,"custom_properties":{"status":"stopped","bytes_written":1234}},
                {"id":6,"channel":42,"custom_properties":{"status":"stopped"}},
                {"id":7,"channel":42,"task_id":"old","start_time":"2020-01-01T10:00:00Z","end_time":"2020-01-01T12:00:00Z"}
            ]""",
        )
        assertEquals(DispatcharrRecordingStatus.SCHEDULED, items[0].status)
        assertEquals("Manual", items[0].title)
        assertEquals(DispatcharrRecordingStatus.RECORDING, items[1].status)
        assertEquals("${cfg.baseUrl}/api/channels/recordings/2/hls/index.m3u8", items[1].fileUrl)
        assertEquals(DispatcharrRecordingStatus.COMPLETED, items[2].status)
        assertEquals("From guide", items[2].title)
        assertEquals(DispatcharrRecordingStatus.FAILED, items[3].status)
        assertEquals("Stream lost", items[3].errorMessage)
        assertEquals(DispatcharrRecordingStatus.STOPPED, items[4].status)
        assertEquals(DispatcharrUrls.recordingFileUrl(cfg, 5), items[4].fileUrl)
        assertTrue(items[5].fileUrl.isEmpty())
        assertEquals(DispatcharrRecordingStatus.UNKNOWN, items[6].status)
    }

    @Test
    fun nestedRecordingUrlsStayInsideTheConfiguredOriginAndBasePath() {
        val base = DispatcharrConfig("https://server.example.net/dispatcharr")
        val records = DispatcharrDvrClient().parseRecordings(
            base,
            """[
                {"id":41,"custom_properties":{"file_url":"/api/channels/recordings/41/hls/index.m3u8"}},
                {"id":42,"custom_properties":{"file_url":"https://other.example.net/elsewhere"}},
                {"id":43,"custom_properties":{"file_url":"/api/channels/recordings/99/hls/index.m3u8"}}
            ]""",
        )
        assertEquals("${base.baseUrl}/api/channels/recordings/41/hls/index.m3u8", records[0].fileUrl)
        assertEquals(DispatcharrUrls.recordingFileUrl(base, 42), records[1].fileUrl)
        assertEquals(DispatcharrUrls.recordingFileUrl(base, 43), records[2].fileUrl)
    }

    @Test
    fun integerAndFractionalChannelNumbersSurviveFloatSerialization() {
        val channels = DispatcharrDvrClient().parseChannels(
            """[{"id":1,"channel_number":103.0},{"id":2,"channel_number":7.2},{"id":3,"channel_number":null}]""",
        )
        assertEquals(listOf("103", "7.2", ""), channels.map { it.channelNumber })
    }

    @Test
    fun channelMatcherResolvesByProxyUuidXcIdNumberAndTvgId() {
        val serverChannels = listOf(
            DispatcharrServerChannel(id = 42, uuid = "11111111-2222-3333-4444-555555555555", channelNumber = "5.1", name = "Fox 5", tvgId = "fox5.us"),
            DispatcharrServerChannel(id = 99, uuid = "aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee", channelNumber = "9", name = "News 9", tvgId = "news9.us"),
        )
        val byUuid = ChannelEntity(
            channelId = "dsp:1",
            sourceId = "s1",
            streamRef = "https://dvr.example.com:8443/proxy/ts/stream/11111111-2222-3333-4444-555555555555",
            title = "FOX",
        )
        val byXc = ChannelEntity(
            channelId = "dsp:2",
            sourceId = "s1",
            streamRef = "https://dvr.example.com:8443/live/u/p/99.ts",
            title = "News",
        )
        val byTvg = ChannelEntity(
            channelId = "dsp:3",
            sourceId = "s1",
            streamRef = "https://dvr.example.com:8443/other",
            title = "Different Name",
            tvgId = "FOX5.US",
        )
        assertEquals(42, DispatcharrChannelMatcher.resolveServerChannelId(byUuid, serverChannels))
        assertEquals(99, DispatcharrChannelMatcher.resolveServerChannelId(byXc, serverChannels))
        assertEquals(42, DispatcharrChannelMatcher.resolveServerChannelId(byTvg, serverChannels))
        val ambiguous = serverChannels + serverChannels.first().copy(id = 84, uuid = "different")
        assertEquals(null, DispatcharrChannelMatcher.resolveServerChannelId(byTvg, ambiguous))
        assertEquals(42, DispatcharrChannelMatcher.resolveServerChannelId(byUuid, ambiguous))
    }

    @Test
    fun originScopedHeadersAndTokenOriginChecksRejectCrossPortAndCrossScheme() {
        assertTrue(DispatcharrUrls.isExactTokenOrigin("https://dvr.example.com:8443", "https://dvr.example.com:8443/api/channels/recordings/5/file/"))
        assertFalse(DispatcharrUrls.isExactTokenOrigin("https://dvr.example.com:8443", "https://dvr.example.com:9443/api/channels/recordings/5/file/"))
        assertFalse(DispatcharrUrls.isExactTokenOrigin("https://dvr.example.com:8443", "http://dvr.example.com:8443/api/channels/recordings/5/file/"))

        val secrets = SourceSecrets(dispatcharrUrl = cfg.baseUrl, dispatcharrApiToken = "jwt-secret-token")
        assertEquals(
            mapOf("Authorization" to "Bearer jwt-secret-token"),
            DispatcharrDvrClient.buildAuthorizedPlaybackHeaders(cfg, "https://dvr.example.com:8443/api/channels/recordings/5/file/", secrets),
        )
        assertEquals(
            emptyMap<String, String>(),
            DispatcharrDvrClient.buildAuthorizedPlaybackHeaders(cfg, "https://other.example.com/file.ts", secrets),
        )
    }

    @Test
    fun clientRefreshesExpiredJwtOn401AndReconcilesTimeoutWithoutDuplicatePost() = runBlocking {
        val tokenCalls = AtomicInteger(0)
        val meCalls = AtomicInteger(0)
        val postCalls = AtomicInteger(0)
        val listCalls = AtomicInteger(0)
        val capturedPostAuth = java.util.concurrent.atomic.AtomicReference<String?>(null)
        val capturedPostBody = java.util.concurrent.atomic.AtomicReference<String>("")
        val capturedListAuth = java.util.concurrent.atomic.AtomicReference<String?>(null)
        var jobCreatedOnServer = false

        val interceptor = Interceptor { chain ->
            val req = chain.request()
            val path = req.url.encodedPath
            when {
                path.endsWith("/api/accounts/token/") -> {
                    val count = tokenCalls.incrementAndGet()
                    jsonResponse(chain, 200, """{"access":"fresh_jwt_$count"}""")
                }
                path.endsWith("/api/accounts/users/me/") -> {
                    val auth = req.header("Authorization")
                    val c = meCalls.incrementAndGet()
                    if (c == 1 && auth == "Bearer stale_jwt") {
                        jsonResponse(chain, 401, """{"detail":"token expired"}""")
                    } else if (auth == "Bearer fresh_jwt_1") {
                        jsonResponse(chain, 200, """{"id":7,"user_level":10,"dvr_permission":"manage"}""")
                    } else {
                        jsonResponse(chain, 403, """{}""")
                    }
                }
                path.endsWith("/api/channels/recordings/") && req.method == "GET" -> {
                    listCalls.incrementAndGet()
                    capturedListAuth.set(req.header("Authorization"))
                    val body = if (jobCreatedOnServer) {
                        """[{"id":501,"channel":42,"title":"Live Match","start_time":"2026-12-03T18:00:00Z","end_time":"2026-12-03T19:00:00Z","status":"scheduled"}]"""
                    } else {
                        "[]"
                    }
                    jsonResponse(chain, 200, body)
                }
                path.endsWith("/api/channels/recordings/") && req.method == "POST" -> {
                    postCalls.incrementAndGet()
                    capturedPostAuth.set(req.header("Authorization"))
                    val buf = okio.Buffer()
                    req.body?.writeTo(buf)
                    capturedPostBody.set(buf.readUtf8())
                    // Server actually saved the job, then socket timed out before response returned!
                    jobCreatedOnServer = true
                    throw IOException("Simulated read timeout after commit")
                }
                else -> jsonResponse(chain, 404, "{}")
            }
        }

        val http = IptvHttpClient(OkHttpClient.Builder().addInterceptor(interceptor).build())
        val client = DispatcharrDvrClient(http)
        var savedToken = ""
        val secrets = SourceSecrets(
            dispatcharrUrl = cfg.baseUrl,
            dispatcharrApiUsername = "dvruser",
            dispatcharrApiPassword = "dvrpass_value",
            dispatcharrApiToken = "stale_jwt",
        )

        val cap = client.authenticateAndCheckCapability(cfg, secrets) { savedToken = it }
        assertTrue(cap.authenticated)
        assertEquals(DispatcharrDvrPrivilege.MANAGE, cap.privilege)
        assertEquals("fresh_jwt_1", savedToken)
        assertEquals(1, tokenCalls.get())

        val refreshedSecrets = secrets.copy(dispatcharrApiToken = savedToken)
        val rec = client.scheduleRecording(
            cfg = cfg,
            secrets = refreshedSecrets,
            channelId = 42,
            title = "Live Match",
            startEpochSec = DispatcharrDvrClient.parseIsoEpochSec("2026-12-03T18:00:00Z"),
            endEpochSec = DispatcharrDvrClient.parseIsoEpochSec("2026-12-03T19:00:00Z"),
        )
        assertEquals(501L, rec.id)
        assertEquals(DispatcharrRecordingStatus.SCHEDULED, rec.status)
        assertEquals(1, postCalls.get()) // Idempotently reconciled without second POST!
        assertTrue(listCalls.get() >= 2)
        assertEquals("Bearer fresh_jwt_1", capturedPostAuth.get())
        assertEquals("Bearer fresh_jwt_1", capturedListAuth.get())
        val postJson = capturedPostBody.get()
        assertTrue("POST body must include channel=42: $postJson", postJson.contains("\"channel\":42"))
        val parsed = kotlinx.serialization.json.Json.parseToJsonElement(postJson) as kotlinx.serialization.json.JsonObject
        val title = kotlinx.serialization.json.JsonPrimitive("Live Match")
        assertEquals(title, parsed["title"])
        assertEquals(title, (parsed.getValue("custom_properties") as kotlinx.serialization.json.JsonObject)["title"])
        assertTrue("POST body must include start_time: $postJson", postJson.contains("2026-12-03T18:00:00Z"))
        assertTrue("POST body must include end_time: $postJson", postJson.contains("2026-12-03T19:00:00Z"))
    }

    @Test
    fun reconcilerIgnoresCompletedOrDifferentChannelJobs() {
        val candidate = DispatcharrServerRecording(
            id = 10L,
            channelId = 42,
            title = "Show A",
            startEpochSec = 1000L,
            endEpochSec = 4600L,
            status = DispatcharrRecordingStatus.COMPLETED,
        )
        assertNull(
            DispatcharrDvrReconciler.findMatchingActiveRecording(
                existing = listOf(candidate),
                channelId = 42,
                startEpochSec = 1000L,
                endEpochSec = 4600L,
                title = "Show A",
            ),
        )
        assertNull(
            DispatcharrDvrReconciler.findMatchingActiveRecording(
                existing = listOf(candidate.copy(channelId = 43, status = DispatcharrRecordingStatus.SCHEDULED)),
                channelId = 42,
                startEpochSec = 1000L,
                endEpochSec = 4600L,
                title = "Show A",
            ),
        )
    }

    @Test
    fun listRecordingsAndFetchRecordingForPlaybackEnrichBlankChannelNameFromCachedChannels() = runBlocking {
        val channelCalls = AtomicInteger(0)
        val interceptor = Interceptor { chain ->
            val path = chain.request().url.encodedPath
            when {
                path.endsWith("/api/channels/channels/") -> {
                    channelCalls.incrementAndGet()
                    jsonResponse(chain, 200, """[{"id":42,"name":"News 42","channel_number":"42"}]""")
                }
                path.endsWith("/api/channels/recordings/") -> jsonResponse(
                    chain,
                    200,
                    """[{"id":701,"channel":42,"title":"Evening Report","start_time":"2026-12-03T18:00:00Z","end_time":"2026-12-03T19:00:00Z","status":"completed"}]""",
                )
                path.endsWith("/api/channels/recordings/701/") -> jsonResponse(
                    chain,
                    200,
                    """{"id":701,"channel":42,"title":"Evening Report","start_time":"2026-12-03T18:00:00Z","end_time":"2026-12-03T19:00:00Z","status":"completed"}""",
                )
                else -> jsonResponse(chain, 404, "{}")
            }
        }
        val client = DispatcharrDvrClient(IptvHttpClient(OkHttpClient.Builder().addInterceptor(interceptor).build()))
        val secrets = SourceSecrets(dispatcharrUrl = cfg.baseUrl, dispatcharrApiToken = "jwt-ok")

        val listed = client.listRecordings(cfg, secrets, sourceId = "dsp-1", sourceName = "Main")
        assertEquals(1, listed.size)
        assertEquals("News 42", listed.single().channelName)
        assertEquals(1, channelCalls.get())

        val detail = client.fetchRecordingForPlayback(
            cfg = cfg,
            secrets = secrets,
            recording = listed.single().copy(channelName = ""),
            userAgent = "DialbirdTest/1.0",
            onTokenRefreshed = {},
        )
        assertEquals("News 42", detail?.channelName)
        assertEquals(1, channelCalls.get())
    }
}
