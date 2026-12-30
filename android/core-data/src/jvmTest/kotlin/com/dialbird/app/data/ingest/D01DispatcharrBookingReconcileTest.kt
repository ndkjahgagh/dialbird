package com.dialbird.app.data.ingest

import com.dialbird.app.data.config.SourceSecrets
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * Permanent regression suite for D01 (Dispatcharr uncertain-booking reconciliation,
 * 3-tier strict matching, clientRequestId correlation, and ambiguity handling).
 * Converts the `DialbirdReviewDispatcharr` diagnostic fixture into asserting tests.
 */
class D01DispatcharrBookingReconcileTest {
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
    fun timeoutAfterCommitWithForwardStartClampAdoptsRecordingInSinglePost() = runBlocking {
        val tokenCalls = AtomicInteger(0)
        val meCalls = AtomicInteger(0)
        val postCalls = AtomicInteger(0)
        val listCalls = AtomicInteger(0)
        val capturedPostBody = AtomicReference("")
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
                    val body = if (jobCreatedOnServer) {
                        // Server clamped start_time forward by +10s while preserving exact end_time.
                        """[{"id":501,"channel":42,"title":"Live Match","start_time":"2026-12-03T18:00:10Z","end_time":"2026-12-03T19:00:00Z","status":"scheduled"}]"""
                    } else {
                        "[]"
                    }
                    jsonResponse(chain, 200, body)
                }
                path.endsWith("/api/channels/recordings/") && req.method == "POST" -> {
                    postCalls.incrementAndGet()
                    val buf = okio.Buffer()
                    req.body?.writeTo(buf)
                    capturedPostBody.set(buf.readUtf8())
                    jobCreatedOnServer = true
                    throw IOException("Simulated read timeout after commit")
                }
                else -> jsonResponse(chain, 404, "{}")
            }
        }

        val client = DispatcharrDvrClient(IptvHttpClient(OkHttpClient.Builder().addInterceptor(interceptor).build()))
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

        val refreshedSecrets = secrets.copy(dispatcharrApiToken = savedToken)
        val adopted = client.scheduleRecording(
            cfg = cfg,
            secrets = refreshedSecrets,
            channelId = 42,
            title = "Live Match",
            startEpochSec = DispatcharrDvrClient.parseIsoEpochSec("2026-12-03T18:00:00Z"),
            endEpochSec = DispatcharrDvrClient.parseIsoEpochSec("2026-12-03T19:00:00Z"),
            clientRequestId = "req-d01-clamp-1",
        )

        assertEquals(501L, adopted.id)
        assertEquals(DispatcharrRecordingStatus.SCHEDULED, adopted.status)
        assertEquals("Must adopt server-clamped booking in 1 POST without duplicating", 1, postCalls.get())
        assertTrue("Expected pre-check + post-timeout reconcile GETs", listCalls.get() >= 2)

        val parsedPost = Json.parseToJsonElement(capturedPostBody.get()) as JsonObject
        val customProps = parsedPost.getValue("custom_properties") as JsonObject
        assertEquals(JsonPrimitive("req-d01-clamp-1"), customProps["dialbird_request_id"])
    }

    @Test
    fun tier1ClientRequestIdMatchesEvenWhenServerRenamesAndShiftsWindow() = runBlocking {
        val postCalls = AtomicInteger(0)
        var created = false
        val interceptor = Interceptor { chain ->
            val req = chain.request()
            val path = req.url.encodedPath
            when {
                path.endsWith("/api/channels/recordings/") && req.method == "GET" -> {
                    val body = if (created) {
                        """[{"id":777,"channel":42,"title":"Server Renamed Event","start_time":"2026-12-03T18:05:00Z","end_time":"2026-12-03T19:05:00Z","status":"scheduled","custom_properties":{"title":"Server Renamed Event","dialbird_request_id":"req-uuid-tier1"}}]"""
                    } else {
                        "[]"
                    }
                    jsonResponse(chain, 200, body)
                }
                path.endsWith("/api/channels/recordings/") && req.method == "POST" -> {
                    postCalls.incrementAndGet()
                    created = true
                    throw IOException("Timeout after commit")
                }
                else -> jsonResponse(chain, 404, "{}")
            }
        }

        val client = DispatcharrDvrClient(IptvHttpClient(OkHttpClient.Builder().addInterceptor(interceptor).build()))
        val secrets = SourceSecrets(dispatcharrUrl = cfg.baseUrl, dispatcharrApiToken = "test_token")
        val rec = client.scheduleRecording(
            cfg = cfg,
            secrets = secrets,
            channelId = 42,
            title = "Original Title",
            startEpochSec = DispatcharrDvrClient.parseIsoEpochSec("2026-12-03T18:00:00Z"),
            endEpochSec = DispatcharrDvrClient.parseIsoEpochSec("2026-12-03T19:00:00Z"),
            clientRequestId = "req-uuid-tier1",
        )
        assertEquals(777L, rec.id)
        assertEquals("req-uuid-tier1", rec.clientRequestId)
        assertEquals(1, postCalls.get())

        // A retry with the same clientRequestId adopts during pre-check with zero additional POSTs.
        val second = client.scheduleRecording(
            cfg = cfg,
            secrets = secrets,
            channelId = 42,
            title = "Original Title",
            startEpochSec = DispatcharrDvrClient.parseIsoEpochSec("2026-12-03T18:00:00Z"),
            endEpochSec = DispatcharrDvrClient.parseIsoEpochSec("2026-12-03T19:00:00Z"),
            clientRequestId = "req-uuid-tier1",
        )
        assertEquals(777L, second.id)
        assertEquals(1, postCalls.get())
    }

    @Test
    fun ambiguousMultiMatchThrowsAmbiguousExceptionAndReturnsNullFromLegacyFinder() = runBlocking {
        val postCalls = AtomicInteger(0)
        var created = false
        val interceptor = Interceptor { chain ->
            val req = chain.request()
            val path = req.url.encodedPath
            when {
                path.endsWith("/api/channels/recordings/") && req.method == "GET" -> {
                    val body = if (created) {
                        """[
                            {"id":801,"channel":42,"title":"Live Match","start_time":"2026-12-03T18:00:05Z","end_time":"2026-12-03T19:00:00Z","status":"scheduled"},
                            {"id":802,"channel":42,"title":"Live Match","start_time":"2026-12-03T18:00:12Z","end_time":"2026-12-03T19:00:00Z","status":"scheduled"}
                        ]"""
                    } else {
                        "[]"
                    }
                    jsonResponse(chain, 200, body)
                }
                path.endsWith("/api/channels/recordings/") && req.method == "POST" -> {
                    postCalls.incrementAndGet()
                    created = true
                    throw IOException("Timeout after commit")
                }
                else -> jsonResponse(chain, 404, "{}")
            }
        }

        val client = DispatcharrDvrClient(IptvHttpClient(OkHttpClient.Builder().addInterceptor(interceptor).build()))
        val secrets = SourceSecrets(dispatcharrUrl = cfg.baseUrl, dispatcharrApiToken = "test_token")
        try {
            client.scheduleRecording(
                cfg = cfg,
                secrets = secrets,
                channelId = 42,
                title = "Live Match",
                startEpochSec = DispatcharrDvrClient.parseIsoEpochSec("2026-12-03T18:00:00Z"),
                endEpochSec = DispatcharrDvrClient.parseIsoEpochSec("2026-12-03T19:00:00Z"),
            )
            fail("Expected DispatcharrBookingAmbiguousException on multiple matching candidates")
        } catch (e: DispatcharrBookingAmbiguousException) {
            assertEquals(listOf(801L, 802L), e.candidates.map { it.id })
        }
        assertEquals(1, postCalls.get())
    }

    @Test
    fun reconcilerThreeTiersAndAllWindowNegativeCasesHoldStrictly() {
        val base = DispatcharrServerRecording(
            id = 1L,
            channelId = 42,
            title = "Show",
            startEpochSec = 1000L,
            endEpochSec = 1300L,
            status = DispatcharrRecordingStatus.SCHEDULED,
            clientRequestId = "req-1",
        )

        // Tier 1: exact clientRequestId match wins even over another exact-window row.
        val tier1 = DispatcharrDvrReconciler.reconcileActiveRecording(
            recordings = listOf(base.copy(id = 2L, clientRequestId = ""), base.copy(startEpochSec = 1025L)),
            channelId = 42,
            startEpochSec = 1000L,
            endEpochSec = 1300L,
            title = "Different Title",
            clientRequestId = "req-1",
        )
        assertEquals(DispatcharrDvrReconciler.ReconcileResult.Matched(base.copy(startEpochSec = 1025L), tier = 1), tier1)

        // Tier 2: exact (start, end) preserves renamed-title matching.
        val tier2 = DispatcharrDvrReconciler.reconcileActiveRecording(
            recordings = listOf(base.copy(clientRequestId = "")),
            channelId = 42,
            startEpochSec = 1000L,
            endEpochSec = 1300L,
            title = "Server renamed this recording",
        )
        assertEquals(DispatcharrDvrReconciler.ReconcileResult.Matched(base.copy(clientRequestId = ""), tier = 2), tier2)

        // Tier 3: bounded start drift (-15..+30s) with strict endEpochSec and case-insensitive title match.
        val clampedPlus30 = base.copy(id = 3L, startEpochSec = 1030L, title = "SHOW", clientRequestId = "")
        val clampedMinus15 = base.copy(id = 4L, startEpochSec = 985L, clientRequestId = "")
        assertEquals(
            DispatcharrDvrReconciler.ReconcileResult.Matched(clampedPlus30, tier = 3),
            DispatcharrDvrReconciler.reconcileActiveRecording(listOf(clampedPlus30), 42, 1000L, 1300L, "show"),
        )
        assertEquals(
            DispatcharrDvrReconciler.ReconcileResult.Matched(clampedMinus15, tier = 3),
            DispatcharrDvrReconciler.reconcileActiveRecording(listOf(clampedMinus15), 42, 1000L, 1300L, "Show"),
        )

        // Out-of-bounds drift, mismatched end, or mismatched title MUST return NotFound / null.
        assertEquals(
            DispatcharrDvrReconciler.ReconcileResult.NotFound,
            DispatcharrDvrReconciler.reconcileActiveRecording(
                listOf(base.copy(startEpochSec = 1031L, clientRequestId = "")), 42, 1000L, 1300L, "Show",
            ),
        )
        assertEquals(
            DispatcharrDvrReconciler.ReconcileResult.NotFound,
            DispatcharrDvrReconciler.reconcileActiveRecording(
                listOf(base.copy(startEpochSec = 984L, clientRequestId = "")), 42, 1000L, 1300L, "Show",
            ),
        )
        assertEquals(
            DispatcharrDvrReconciler.ReconcileResult.NotFound,
            DispatcharrDvrReconciler.reconcileActiveRecording(
                listOf(base.copy(startEpochSec = 1010L, endEpochSec = 1310L, clientRequestId = "")), 42, 1000L, 1300L, "Show",
            ),
        )
        assertEquals(
            DispatcharrDvrReconciler.ReconcileResult.NotFound,
            DispatcharrDvrReconciler.reconcileActiveRecording(
                listOf(base.copy(startEpochSec = 1010L, title = "Other Show", clientRequestId = "")), 42, 1000L, 1300L, "Show",
            ),
        )

        // DispatcharrWindowTest negative cases remain strictly null.
        val first = base.copy(clientRequestId = "")
        val rounded = first.copy(id = 2L, startEpochSec = 1020L, endEpochSec = 1320L)
        assertNull(DispatcharrDvrReconciler.findMatchingActiveRecording(listOf(rounded), 42, 1000L, 1300L, "Show"))
        assertNull(DispatcharrDvrReconciler.findMatchingActiveRecording(listOf(first), 42, 1300L, 1600L, "Show"))
        assertNull(DispatcharrDvrReconciler.findMatchingActiveRecording(listOf(first), 42, 1290L, 1610L, "Show"))
        assertNull(DispatcharrDvrReconciler.findMatchingActiveRecording(listOf(first), 42, 700L, 1000L, "Show"))
        val padded = first.copy(endEpochSec = 1420L)
        assertNull(DispatcharrDvrReconciler.findMatchingActiveRecording(listOf(padded), 42, 1120L, 1540L, "Show"))
        assertNull(DispatcharrDvrReconciler.findMatchingActiveRecording(listOf(first.copy(endEpochSec = 1900L)), 42, 1300L, 2200L, "Show"))

        // Ambiguous returns null from legacy finder.
        val dupA = first.copy(id = 10L)
        val dupB = first.copy(id = 11L)
        assertTrue(
            DispatcharrDvrReconciler.reconcileActiveRecording(listOf(dupA, dupB), 42, 1000L, 1300L, "Show")
                is DispatcharrDvrReconciler.ReconcileResult.Ambiguous,
        )
        assertNull(DispatcharrDvrReconciler.findMatchingActiveRecording(listOf(dupA, dupB), 42, 1000L, 1300L, "Show"))
    }
}
