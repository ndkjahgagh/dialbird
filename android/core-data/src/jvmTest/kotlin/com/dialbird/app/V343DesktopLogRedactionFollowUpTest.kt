package com.dialbird.app

import com.dialbird.app.data.config.SourceSecrets
import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.desktop.DesktopDiagnosticsLogging
import com.dialbird.app.data.desktop.StderrLineTee
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.PrintStream
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Follow-up review of D-59: fallback redaction coverage, configured-secret redaction and scrubbed init errors. */
class V343DesktopLogRedactionFollowUpTest {
    private val tempDirs = mutableListOf<File>()

    @AfterTest
    fun tearDown() {
        StreamUrlResolver.resetConfiguredSecretsForTest()
        DesktopDiagnosticsLogging.current()?.close()
        tempDirs.forEach { it.deleteRecursively() }
    }

    private fun redact(text: String) = DesktopDiagnosticsLogging.redactLogText(text)

    @Test
    fun usernameAndShortCredentialQueryParametersAreRedacted() {
        val out = redact(
            "GET http://192.168.1.50:8080/player_api.php?username=alice77&password=hunter22&action=get_live " +
                "and http://example.invalid/get.php?u=bob88&p=s3cretp&type=m3u",
        )
        assertFalse(out.contains("alice77"), out)
        assertFalse(out.contains("hunter22"), out)
        assertFalse(out.contains("bob88"), out)
        assertFalse(out.contains("s3cretp"), out)
        assertTrue(out.contains("action=get_live"), out)
        assertTrue(out.contains("type=m3u"), out)
    }

    @Test
    fun passwordAssignmentsOutsideAQueryAreRedacted() {
        val out = redact("login form body user=x password=hunter22; retry")
        assertFalse(out.contains("hunter22"), out)
    }

    @Test
    fun jsonQuotedPasswordsAndPinsAreRedacted() {
        val out = redact(
            """payload={"password": "my secret pass 99", "pin": "246810", "passwd": 'quoted pw 7', "action": "save"}""",
        )
        assertFalse(out.contains("my secret pass 99"), out)
        assertFalse(out.contains("246810"), out)
        assertFalse(out.contains("quoted pw 7"), out)
        assertTrue(out.contains(""""action": "save""""), out)
    }

    @Test
    fun plexEmbyMediaBrowserAndApiKeyTokensAreRedactedAcrossFormats() {
        val out = redact(
            "headers:\n" +
                "X-Plex-Token: plexTokSecret11\n" +
                "X-Emby-Token: embyTokSecret22\n" +
                "X-MediaBrowser-Token: mbTokSecret33\n" +
                "X-Api-Key: apiKeySecret44\n" +
                "url=https://plex.example.invalid/library/sections?view=all&X-Plex-Token=plexQuery55&pin=9876\n" +
                """json={"X-Plex-Token":"plexJson66","X-Emby-Token":"embyJson77","X-Api-Key":"apiJson88"}""" + "\n" +
                "map={X-Plex-Token=plexMap99, X-Emby-Token=embyMap00, User-Agent=Dialbird}\n" +
                "pipe=https://example.invalid/v.m3u8|User-Agent=Dialbird&X-Plex-Token=plexPipe12&X-Api-Key=apiPipe34",
        )
        for (secret in listOf(
            "plexTokSecret11",
            "embyTokSecret22",
            "mbTokSecret33",
            "apiKeySecret44",
            "plexQuery55",
            "9876",
            "plexJson66",
            "embyJson77",
            "apiJson88",
            "plexMap99",
            "embyMap00",
            "plexPipe12",
            "apiPipe34",
        )) {
            assertFalse(out.contains(secret), "$secret leaked in: $out")
        }
        assertTrue(out.contains("view=all"), out)
        assertTrue(out.contains("User-Agent=Dialbird"), out)
    }

    @Test
    fun rootThreeSegmentXtreamLiveUrlsAreRedacted() {
        val out = redact("open failed: http://example.invalid:8080/alice77/hunter22/12345.ts (HTTP 403)")
        assertFalse(out.contains("alice77"), out)
        assertFalse(out.contains("hunter22"), out)
        assertTrue(out.contains("http://example.invalid:8080/***/***/12345.ts"), out)

        val bare = redact("stream http://192.168.1.50/bob88/s3cretp/987")
        assertFalse(bare.contains("bob88") || bare.contains("s3cretp"), bare)
        assertTrue(bare.contains("/***/***/987"), bare)

        val prefixed = redact("http://example.invalid/live/alice77/hunter22/12345.ts")
        assertFalse(prefixed.contains("alice77") || prefixed.contains("hunter22"), prefixed)
    }

    @Test
    fun cookieAndAuthorizationHeaderValuesAreRedacted() {
        val out = redact(
            "request headers: Cookie: PHPSESSID=abc123secret; token=zz99\n" +
                "Set-Cookie: sid=topsecret42; Path=/\n" +
                "Authorization: Basic YWxpY2U6aHVudGVyMjI=\n" +
                "Proxy-Authorization: Digest qopsecret\n" +
                "mpv url http://example.invalid/s.m3u8|Cookie=cdnsecret77&User-Agent=Dialbird",
        )
        for (secret in listOf("abc123secret", "zz99", "topsecret42", "YWxpY2U6aHVudGVyMjI=", "qopsecret", "cdnsecret77")) {
            assertFalse(out.contains(secret), "$secret leaked: $out")
        }
        assertTrue(out.contains("User-Agent=Dialbird"), out)
    }

    @Test
    fun registeredConfiguredSecretsAreRedactedEvenWhenNoPatternMatches() {
        StreamUrlResolver.updateActiveConfiguredSecrets(
            listOf(
                SourceSecrets(
                    xtreamBaseUrl = "http://example.invalid:8080",
                    xtreamUsername = "agentuser91",
                    xtreamPassword = "Zq7PlainPw",
                ),
            ),
        )
        val out = redact("Xtream login agentuser91 with Zq7PlainPw failed")
        assertFalse(out.contains("agentuser91"), out)
        assertFalse(out.contains("Zq7PlainPw"), out)
    }

    @Test
    fun fileHandlerInitFailureIsReportedThroughTheRedactor() {
        val root = Files.createTempDirectory("dialbird-log-init").toFile().also { tempDirs += it }
        // A regular file where the Logs directory should be: mkdirs fails and the message carries the path.
        val blocked = File(root, "password=hunter22").apply { writeText("not a directory") }
        val captured = ByteArrayOutputStream()
        val originalErr = System.err
        System.setErr(PrintStream(captured, true, Charsets.UTF_8))
        try {
            assertNull(DesktopDiagnosticsLogging.install(blocked, "init-failure", captureStderr = false, installCrashHandler = false))
        } finally {
            System.setErr(originalErr)
        }
        val text = captured.toString(Charsets.UTF_8)
        assertTrue(text.contains("file logging disabled"), text)
        assertFalse(text.contains("hunter22"), text)
    }

    @Test
    fun rootXtreamUrlsAreRedactedWhateverTerminatesThem() {
        val cases = listOf(
            // ffmpeg / mpv `<url>: <error>`
            "http://example.invalid:8080/alice77/hunter22/123.ts: Input/output error" to "http://example.invalid:8080/***/***/123.ts: Input/output error",
            // URL ending a sentence
            "Failed http://example.invalid/alice77/hunter22/123." to "Failed http://example.invalid/***/***/123.",
            "Failed http://example.invalid/alice77/hunter22/123.ts." to "Failed http://example.invalid/***/***/123.ts.",
            // Kodi/mpv pipe headers
            "http://192.168.1.50/alice77/hunter22/123.ts|User-Agent=VLC" to "http://192.168.1.50/***/***/123.ts|User-Agent=VLC",
            "http://192.168.1.50/alice77/hunter22/123&x=1" to "http://192.168.1.50/***/***/123&x=1",
        )
        for ((input, expected) in cases) assertEquals(expected, redact(input))
        // Ordinary deeper paths are not mistaken for credentials.
        assertEquals("http://example.invalid/a/b/123.tsx2/c", redact("http://example.invalid/a/b/123.tsx2/c"))
        assertEquals("http://example.invalid/img/logo/12345abc", redact("http://example.invalid/img/logo/12345abc"))
    }

    @Test
    fun jsonAndMapFormsOfCredentialHeadersAreRedacted() {
        val json = redact("""headers={"Authorization":"Basic YWxpY2U6aHVudGVyMjI=","Accept":"*/*","Cookie": "sid=jsonsecret9"}""")
        assertFalse(json.contains("YWxpY2U6aHVudGVyMjI="), json)
        assertFalse(json.contains("jsonsecret9"), json)
        assertTrue(json.contains(""""Accept":"*/*""""), json)
        assertTrue(json.contains(""""Authorization":"***""""), json)

        val map = redact("request headers {Cookie=sid=mapsecret1; a=2, Authorization=Basic mapsecret2, User-Agent=Dialbird}")
        assertEquals("request headers {Cookie=***, Authorization=***, User-Agent=Dialbird}", map)

        // Pipe headers keep their other entries readable.
        val pipe = redact("http://example.invalid/s.m3u8|Cookie=cdnsecret77&User-Agent=Dialbird")
        assertFalse(pipe.contains("cdnsecret77"), pipe)
        assertTrue(pipe.contains("User-Agent=Dialbird"), pipe)
    }

    @Test
    fun stderrTeeForwardsOnlyRedactedLinesToTheOriginalStream() {
        val original = ByteArrayOutputStream()
        val logged = mutableListOf<String>()
        val tee = StderrLineTee(original, Charsets.UTF_8) { logged += it }
        val out = PrintStream(tee, true, Charsets.UTF_8)
        out.print("open http://example.invalid:8080/teeuser1/")
        out.print("teepass1/77.ts: Connection refused")
        out.println()
        out.println()
        out.println("password=hunter22 rejected")
        val forwarded = original.toString(Charsets.UTF_8)
        val nl = System.lineSeparator()
        assertEquals(
            "open http://example.invalid:8080/***/***/77.ts: Connection refused$nl${nl}password=*** rejected$nl",
            forwarded,
        )
        assertEquals(2, logged.size)
    }

    @Test
    fun stderrUnbrokenFieldDoesNotExposeCredentialTail() {
        val output = ByteArrayOutputStream()
        val logged = mutableListOf<String>()
        val tee = StderrLineTee(output, Charsets.UTF_8) { logged += it }
        tee.write(("x".repeat(16_370) + "&password=BoundarySecret99\nnormal\n").encodeToByteArray())
        assertFalse(output.toString(Charsets.UTF_8).contains("Secret99"))
        assertTrue(logged.none { "Secret99" in it })
        assertEquals("normal", logged.last())
    }

    @Test
    fun stderrTeeSplitsOversizedLineAtBoundaryWithoutLeakingBoundaryCredential() {
        val original = ByteArrayOutputStream()
        val logged = mutableListOf<String>()
        val tee = StderrLineTee(original, Charsets.UTF_8) { logged += it }
        val out = PrintStream(tee, true, Charsets.UTF_8)
        // Place a whitespace-delimited credential right across the 16 KiB boundary.
        val pad = "a".repeat(16_370)
        out.println("$pad password=BoundarySecret99 tail")
        out.flush()
        val forwarded = original.toString(Charsets.UTF_8)
        assertFalse(forwarded.contains("BoundarySecret99"), "boundary split must not cleave and leak credentials")
        assertTrue(logged.none { it.contains("BoundarySecret99") }, "logged chunks must not leak credentials")
        assertTrue(forwarded.contains("password=***"), "redacted credential token must still appear intact")
    }

    @Test
    fun uncaughtExceptionTraceOnTheOriginalStderrIsRedacted() {
        val root = Files.createTempDirectory("dialbird-crash-redact").toFile().also { tempDirs += it }
        val captured = ByteArrayOutputStream()
        val realErr = System.err
        val before = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler(null)
        System.setErr(PrintStream(captured, true, Charsets.UTF_8))
        try {
            val installation = DesktopDiagnosticsLogging.install(File(root, "Logs"), "crash-redact")
            kotlin.test.assertNotNull(installation)
            val worker = Thread {
                throw IllegalStateException("open http://example.invalid/crashuser5/crashpass5/9.ts failed")
            }.apply { name = "crash-redact-worker" }
            worker.start()
            worker.join(5_000)
            installation.close()
        } finally {
            System.setErr(realErr)
            Thread.setDefaultUncaughtExceptionHandler(before)
        }
        val text = captured.toString(Charsets.UTF_8)
        assertTrue(text.contains("Exception in thread \"crash-redact-worker\""), text)
        assertTrue(text.contains("IllegalStateException"), text)
        assertFalse(text.contains("crashuser5"), text)
        assertFalse(text.contains("crashpass5"), text)
    }

    @Test
    fun agentLogFamiliesAreDistinctPerRole() {
        assertEquals("dvr-agent-daemon", DesktopDiagnosticsLogging.AGENT_DAEMON_LOG_BASE_NAME)
        assertEquals("dvr-agent-worker-record", DesktopDiagnosticsLogging.agentWorkerLogBaseName("RECORD"))
        assertEquals("dvr-agent-worker-recover", DesktopDiagnosticsLogging.agentWorkerLogBaseName("recover"))
        assertEquals("dvr-agent-worker-worker", DesktopDiagnosticsLogging.agentWorkerLogBaseName("%/"))
        assertTrue(
            DesktopDiagnosticsLogging.WORKER_FILE_COUNT * DesktopDiagnosticsLogging.WORKER_LIMIT_BYTES <
                DesktopDiagnosticsLogging.DEFAULT_FILE_COUNT * DesktopDiagnosticsLogging.DEFAULT_LIMIT_BYTES,
        )
    }
}
