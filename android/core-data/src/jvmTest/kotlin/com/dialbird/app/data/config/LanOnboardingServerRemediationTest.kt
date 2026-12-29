package com.dialbird.app.data.config

import com.dialbird.app.data.ingest.IptvHttpClient
import kotlinx.coroutines.runBlocking
import kotlinx.datetime.LocalDate
import kotlinx.serialization.json.Json
import java.io.BufferedInputStream
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.Socket
import java.time.ZoneId
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Remediation regressions for P1-48 and P3-01 across LanOnboardingServer, LanPinAttemptLimiter,
 * LanHttpFrameParser, LanRouteDispatcher, and LanSetupPageRenderer.
 */
class LanOnboardingServerRemediationTest {

    private class StubSocket : Socket() {
        override fun setSoTimeout(timeout: Int) {
            // No-op for pure in-memory stream parsing tests.
        }
    }

    private fun stubEditorHandler(): LanPlaylistEditorHandler = LanPlaylistEditorHandler(
        isParentalRestricted = { false },
        loadCatalogSnapshot = { error("unused") },
        applyChannelEdits = { error("unused") },
        applyGroupEdits = { error("unused") },
        addExtraEpg = { _, _ -> error("unused") },
        toggleExtraEpg = { error("unused") },
        removeExtraEpg = { error("unused") },
        triggerEpgSync = { error("unused") },
        resolveProbeTargets = { error("unused") },
        baseHttpClient = IptvHttpClient.sharedBaseClient,
    )

    @Test
    fun expiryPresetScriptStaysInsideTheTargetMonth() {
        val html = LanSetupPageRenderer.render("en", editorAvailable = false, includeJellyfin = false, includeSmb = false)
        val function = "function setExpiryPreset" +
            html.substringAfter("function setExpiryPreset").substringBefore("\n}\n") + "\n}\n"
        // The day must leave the 29..31 range before the month moves, and be limited again afterwards.
        val steps = listOf("d.setDate(1);", "d.setMonth(", "d.setDate(Math.min(").map { function.indexOf(it) }
        assertTrue(steps.all { it >= 0 } && steps == steps.sorted(), function)

        val cases = listOf(
            LocalDate(2026, 8, 31) to 6,
            LocalDate(2026, 3, 31) to 6,
            LocalDate(2028, 2, 29) to 12,
            LocalDate(2026, 12, 31) to 6,
            LocalDate(2026, 5, 15) to 6,
        )
        val script = cases.joinToString("\n", prefix = "const RealDate = Date;\n") { (today, months) ->
            """
            (function () {
              class Date extends RealDate {
                constructor(...args) {
                  if (args.length) super(...args); else super(${today.year}, ${today.month.ordinal}, ${today.day}, 9, 0, 0);
                }
              }
              const field = {};
              const document = { getElementById: () => field };
              $function
              setExpiryPreset(0, $months);
              console.log(field.value);
            })();
            """.trimIndent()
        }
        // Not every build machine has a JavaScript runtime; the structural check above always applies.
        val process = try {
            ProcessBuilder("node", "-").redirectErrorStream(true).start()
        } catch (_: IOException) {
            org.junit.Assume.assumeTrue("Node.js runtime not available on PATH", false)
            return
        }
        try {
            process.outputStream.bufferedWriter().use { it.write(script) }
            val output = process.inputStream.bufferedReader().readText().trim().lines().map { it.trim() }
            assertTrue(process.waitFor(10, java.util.concurrent.TimeUnit.SECONDS), "node timed out: $output")
            assertEquals(0, process.exitValue(), output.toString())
            assertEquals(cases.map { (today, months) -> SourceExpiryPolicy.presetDateIso(today, months = months.toLong()) }, output)
            assertEquals("2027-02-28", output.first())
        } finally {
            process.destroyForcibly()
        }
    }

    @Test
    fun pinAttemptLimiterHandlesNegativeMonotonicTimestampsWithoutFalseLockout() {
        val limiter = LanPinAttemptLimiter(perPeerMaxFailures = 3, basePeerLockoutMs = 60_000L)
        val t0 = -5_000_000L
        assertEquals(LanPinAttemptLimiter.Kind.INVALID, limiter.attempt("peer-a", t0) { false }.kind)
        assertEquals(LanPinAttemptLimiter.Kind.INVALID, limiter.attempt("peer-a", t0 + 100L) { false }.kind)
        assertEquals(LanPinAttemptLimiter.Kind.PEER_LOCKED_NOW, limiter.attempt("peer-a", t0 + 200L) { false }.kind)

        val locked = limiter.attempt("peer-a", t0 + 500L) { true }
        assertEquals(LanPinAttemptLimiter.Kind.PEER_LOCKED, locked.kind)
        assertTrue(locked.retryAfterMs > 0L)

        // Once the monotonic lockout expires, a valid PIN succeeds cleanly.
        val unlocked = limiter.attempt("peer-a", t0 + 60_200L) { true }
        assertEquals(LanPinAttemptLimiter.Kind.ACCEPTED, unlocked.kind)
    }

    @Test
    fun httpFrameParserRejectsDuplicateCriticalHeadersAndClTeSmuggling() {
        val deadline = System.nanoTime() + 10_000_000_000L
        val dupHost = "POST /api/source HTTP/1.1\r\nHost: 192.168.1.5:8787\r\nHost: evil.invalid\r\nContent-Length: 2\r\n\r\n{}"
        val headDup = assertNotNull(
            LanHttpFrameParser.readHttpHead(StubSocket(), BufferedInputStream(ByteArrayInputStream(dupHost.toByteArray())), deadline),
        )
        assertEquals(400, headDup.statusErrorCode)

        val dupPin = "POST /api/source HTTP/1.1\r\nHost: 192.168.1.5:8787\r\nX-Setup-Pin: 111111\r\nX-Setup-Pin: 222222\r\n\r\n"
        val headPin = assertNotNull(
            LanHttpFrameParser.readHttpHead(StubSocket(), BufferedInputStream(ByteArrayInputStream(dupPin.toByteArray())), deadline),
        )
        assertEquals(400, headPin.statusErrorCode)

        val clTe = "POST /api/source HTTP/1.1\r\nHost: 192.168.1.5:8787\r\nTransfer-Encoding: chunked\r\nContent-Length: 5\r\n\r\n0\r\n\r\n"
        val headSmuggle = assertNotNull(
            LanHttpFrameParser.readHttpHead(StubSocket(), BufferedInputStream(ByteArrayInputStream(clTe.toByteArray())), deadline),
        )
        assertEquals(400, headSmuggle.statusErrorCode)
    }

    @Test
    fun httpFrameParserStreamsChunkedBodiesWithinCapAndRejectsOversizedBodies() {
        val deadline = System.nanoTime() + 10_000_000_000L
        val chunkedOk = "POST /api/source HTTP/1.1\r\nHost: 192.168.1.5:8787\r\nTransfer-Encoding: chunked\r\n\r\n" +
            "5\r\nhello\r\n6\r\n world\r\n0\r\n\r\n"
        val inOk = BufferedInputStream(ByteArrayInputStream(chunkedOk.toByteArray()))
        val headOk = assertNotNull(LanHttpFrameParser.readHttpHead(StubSocket(), inOk, deadline))
        assertEquals(0, headOk.statusErrorCode)
        assertTrue(headOk.isChunked)
        val bodyOk = LanHttpFrameParser.readHttpBody(StubSocket(), inOk, headOk, maxBodyBytes = 64, deadlineNanos = deadline, payloadTooLargeMessage = "too large")
        assertEquals(LanHttpFrameParser.BodyReadResult.Ok("hello world"), bodyOk)

        // Chunked body exceeding maxBodyBytes must return 413 cleanly.
        val inOver = BufferedInputStream(ByteArrayInputStream(chunkedOk.toByteArray()))
        val headOver = assertNotNull(LanHttpFrameParser.readHttpHead(StubSocket(), inOver, deadline))
        val bodyOver = LanHttpFrameParser.readHttpBody(StubSocket(), inOver, headOver, maxBodyBytes = 8, deadlineNanos = deadline, payloadTooLargeMessage = "too large")
        assertEquals(LanHttpFrameParser.BodyReadResult.Error(413, "too large"), bodyOver)

        // Content-Length exceeding cap must fail with 413 immediately without allocating.
        val hugeCl = "POST /api/source HTTP/1.1\r\nHost: 192.168.1.5:8787\r\nContent-Length: 50000000\r\n\r\n"
        val inHuge = BufferedInputStream(ByteArrayInputStream(hugeCl.toByteArray()))
        val headHuge = assertNotNull(LanHttpFrameParser.readHttpHead(StubSocket(), inHuge, deadline))
        val bodyHuge = LanHttpFrameParser.readHttpBody(StubSocket(), inHuge, headHuge, maxBodyBytes = 65_536, deadlineNanos = deadline, payloadTooLargeMessage = "too large")
        assertEquals(LanHttpFrameParser.BodyReadResult.Error(413, "too large"), bodyHuge)
    }

    @Test
    fun jsonEscapeNeutralizesScriptBreakoutAndLineSeparators() {
        val escaped = LanHttpFrameParser.jsonEscape("</script>&<tag>\u2028\u2029")
        assertFalse(escaped.contains("</script>"), escaped)
        assertFalse(escaped.contains("<"), escaped)
        assertFalse(escaped.contains(">"), escaped)
        assertFalse(escaped.contains("&"), escaped)
        assertTrue(escaped.contains("\\u003c/script\\u003e"), escaped)
        assertTrue(escaped.contains("\\u2028"), escaped)
        assertTrue(escaped.contains("\\u2029"), escaped)
    }

    @Test
    fun routeDispatcherChecksPinBeforeReadingBodyAndAllowsBlankJellyfinUrlAndRedactsErrors() = runBlocking {
        val deadline = System.nanoTime() + 10_000_000_000L
        var capturedJfUrl: String? = null
        var throwSensitive = false
        var smbSaved = false

        val dispatcher = LanRouteDispatcher(
            json = Json { ignoreUnknownKeys = true; coerceInputValues = true },
            onAddSource = { _, _ -> "added" },
            onImportBackupJson = { "imported" },
            onExportBackupJson = { "complete payload" },
            onImportBackupJsonWithPassphrase = null,
            zoneIdProvider = { ZoneId.of("UTC") },
            onConfigureJellyfin = { url, _, _ ->
                if (throwSensitive) throw IOException("upstream failed password=TopSecretLeak99")
                capturedJfUrl = url
                "saved"
            },
            onConfigureSmb = { smbSaved = true; "saved" },
            editorHandler = null,
            resolveEditorHtml = { null },
            buildSetupHtml = { "<html>setup</html>" },
            verifyPin = { _, supplied, _ ->
                if (supplied == "123456") PinCheckResult(ok = true)
                else PinCheckResult(ok = false, httpStatus = 403, errorCode = "INVALID_PIN", message = "Invalid PIN")
            },
            onSessionBurned = {},
            validateFieldLengths = { _, _ -> null },
        )

        val session = LanRouteDispatcher.SessionSnapshot(cloneExportMode = false, cloneIncludeCredentials = false)

        for (body in listOf("""{"enabled":true}""", """{"enabled":true,"host":"192.168.1.2","share":"  "}""")) {
            val out = ByteArrayOutputStream()
            dispatcher.dispatch(
                socket = StubSocket(), input = BufferedInputStream(ByteArrayInputStream(body.toByteArray())), out = out,
                head = LanHttpFrameParser.ParsedHttpHead(
                    method = "POST", path = "/api/smb",
                    headers = mapOf("x-setup-pin" to "123456", "content-length" to body.length.toString()),
                    contentLength = body.length.toLong(),
                ),
                peerKey = "192.168.1.50", lang = "en", deadlineNanos = deadline, session = session,
            )
            assertTrue(out.toString("UTF-8").startsWith("HTTP/1.1 400"))
            assertFalse(smbSaved)
        }
        val cloneOut = ByteArrayOutputStream()
        var transferFinished = false
        dispatcher.dispatch(
            socket = StubSocket(), input = BufferedInputStream(ByteArrayInputStream("{}".toByteArray())), out = cloneOut,
            head = LanHttpFrameParser.ParsedHttpHead(
                method = "POST", path = "/api/clone-export",
                headers = mapOf("x-setup-pin" to "123456", "content-length" to "2"), contentLength = 2L,
            ),
            peerKey = "192.168.1.50", lang = "en", deadlineNanos = deadline,
            session = LanRouteDispatcher.SessionSnapshot(true, false) {
                transferFinished = cloneOut.toString("UTF-8").endsWith("""{"ok":true,"backupJson":"complete payload"}""")
            },
        )
        assertTrue(transferFinished, cloneOut.toString("UTF-8"))

        // 1. Bad PIN with oversized Content-Length must reject with 403 BEFORE consuming body bytes.
        val bodyBytes = ByteArray(1024) { 'A'.code.toByte() }
        val inputBadPin = BufferedInputStream(ByteArrayInputStream(bodyBytes))
        val outBadPin = ByteArrayOutputStream()
        dispatcher.dispatch(
            socket = StubSocket(),
            input = inputBadPin,
            out = outBadPin,
            head = LanHttpFrameParser.ParsedHttpHead(
                method = "POST",
                path = "/api/restore",
                headers = mapOf("x-setup-pin" to "000000", "content-length" to "1500000"),
                contentLength = 1_500_000L,
            ),
            peerKey = "192.168.1.50",
            lang = "en",
            deadlineNanos = deadline,
            session = session,
        )
        val badPinResp = outBadPin.toString("UTF-8")
        assertTrue(badPinResp.startsWith("HTTP/1.1 403"), badPinResp)
        assertEquals(1024, inputBadPin.available(), "body stream must remain untouched when PIN check fails")

        // 2. Blank Jellyfin serverUrl is allowed (matching optional field UI label).
        val jfPayload = """{"serverUrl":"","username":"alice","password":"pw"}""".toByteArray()
        val outJfOk = ByteArrayOutputStream()
        dispatcher.dispatch(
            socket = StubSocket(),
            input = BufferedInputStream(ByteArrayInputStream(jfPayload)),
            out = outJfOk,
            head = LanHttpFrameParser.ParsedHttpHead(
                method = "POST",
                path = "/api/jellyfin",
                headers = mapOf("x-setup-pin" to "123456", "content-length" to jfPayload.size.toString()),
                contentLength = jfPayload.size.toLong(),
            ),
            peerKey = "192.168.1.50",
            lang = "en",
            deadlineNanos = deadline,
            session = session,
        )
        val jfOkResp = outJfOk.toString("UTF-8")
        assertTrue(jfOkResp.startsWith("HTTP/1.1 200"), jfOkResp)
        assertEquals("", capturedJfUrl)

        // 3. Non-allowlisted IOException message must NOT leak internal secrets in the HTTP error response.
        throwSensitive = true
        val outJfErr = ByteArrayOutputStream()
        dispatcher.dispatch(
            socket = StubSocket(),
            input = BufferedInputStream(ByteArrayInputStream(jfPayload)),
            out = outJfErr,
            head = LanHttpFrameParser.ParsedHttpHead(
                method = "POST",
                path = "/api/jellyfin",
                headers = mapOf("x-setup-pin" to "123456", "content-length" to jfPayload.size.toString()),
                contentLength = jfPayload.size.toLong(),
            ),
            peerKey = "192.168.1.50",
            lang = "en",
            deadlineNanos = deadline,
            session = session,
        )
        val jfErrResp = outJfErr.toString("UTF-8")
        assertTrue(jfErrResp.startsWith("HTTP/1.1 503"), jfErrResp)
        assertFalse(jfErrResp.contains("TopSecretLeak99"), "raw IOException message must not be reflected: $jfErrResp")
    }

    @Test
    fun editorAvailabilityIsNonStickyAndSetupHtmlPreservesNonSecretDraftIds() {
        val calls = AtomicInteger(0)
        val server = LanOnboardingServer(
            onAddSource = { _, _ -> "ok" },
            onImportBackupJson = { "ok" },
            editorHandler = stubEditorHandler(),
            editorHtmlProvider = { if (calls.incrementAndGet() == 1) null else "<html>editor</html>" },
        )
        // First probe returns null (transient failure); second probe succeeds and must not be stuck false.
        assertFalse(server.isEditorAvailable())
        assertTrue(server.isEditorAvailable())

        val html = server.buildSetupHtml("en")
        for (nonSecret in listOf("'jfUrl'", "'jfUser'", "'smbHost'", "'smbShare'", "'smbSubdir'", "'smbUser'", "'smbDomain'")) {
            assertTrue(html.contains(nonSecret), "expected non-secret draft field $nonSecret in setup HTML")
        }
        val draftLine = html.lineSequence().firstOrNull { "var DRAFT_IDS =" in it }.orEmpty()
        assertTrue(draftLine.isNotEmpty(), "DRAFT_IDS declaration missing")
        for (secret in listOf("'pin'", "'xPass'", "'portalPass'", "'hdrVal'", "'dspPass'", "'jfPass'", "'smbPass'", "'bakPass'")) {
            assertFalse(draftLine.contains(secret), "secret field $secret must never be in DRAFT_IDS: $draftLine")
        }
    }
}
