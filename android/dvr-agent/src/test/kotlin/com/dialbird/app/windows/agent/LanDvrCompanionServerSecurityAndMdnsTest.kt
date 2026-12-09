package com.dialbird.app.windows.agent

import com.dialbird.app.data.config.ModulePreferenceKeys
import com.dialbird.app.data.config.PairingTls
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.ClassificationMode
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.db.SourceType
import com.dialbird.app.data.windows.PairedCompanionClient
import com.dialbird.app.data.windows.WindowsPlatformPaths
import com.dialbird.app.data.windows.WindowsPreferencesStore
import com.dialbird.app.data.windows.WindowsTlsKeyStore
import com.dialbird.app.recording.Recording
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.net.Inet4Address
import java.net.InetAddress
import java.security.cert.X509Certificate
import java.util.concurrent.atomic.AtomicLong
import javax.net.ssl.HostnameVerifier
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.X509TrustManager

class LanDvrCompanionServerSecurityAndMdnsTest {

    private fun createPinnedClient(expectedFp: String): OkHttpClient {
        val tm = object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {}
            override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
                val cert = chain?.firstOrNull() ?: throw SecurityException("Missing cert")
                if (!PairingTls.certificateFingerprint(cert).equals(expectedFp, ignoreCase = true)) {
                    throw SecurityException("Fingerprint mismatch")
                }
            }
            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
        }
        val ctx = SSLContext.getInstance("TLS").apply { init(null, arrayOf(tm), null) }
        return OkHttpClient.Builder()
            .sslSocketFactory(ctx.socketFactory, tm)
            .hostnameVerifier(HostnameVerifier { _, _ -> true })
            .build()
    }

    @Test
    fun enforcesBothCertAndBearerWhenCertBoundAndBearerOnlyWhenUnbound() {
        val tempDir = java.nio.file.Files.createTempDirectory("dialbird-companion-auth-").toFile()
        try {
            val paths = WindowsPlatformPaths.detect(tempDir).ensureDirectories()
            val tlsStore = WindowsTlsKeyStore(paths.asDesktopPaths())
            tlsStore.upsertPairedClient(
                PairedCompanionClient(
                    clientId = "bound-client",
                    label = "CertBound",
                    certSha256Fingerprint = "AA:BB:CC:DD",
                    bearerToken = "token-bound",
                    createdAtMs = 1L,
                ),
            )
            tlsStore.upsertPairedClient(
                PairedCompanionClient(
                    clientId = "apple-client",
                    label = "AppleTV",
                    certSha256Fingerprint = null,
                    bearerToken = "token-apple",
                    createdAtMs = 2L,
                ),
            )

            val server = LanDvrCompanionServer(
                paths = paths,
                bindAddress = InetAddress.getByName("127.0.0.1"),
                requestedPort = 0,
                allowLoopback = true,
                scheduleWindowsTasks = false,
            )
            // Bound client: Bearer alone must be rejected; Cert alone must be rejected; BOTH must pass.
            assertFalse(server.isAuthorized(mapOf("authorization" to "Bearer token-bound"), null))
            assertFalse(server.isAuthorized(emptyMap(), "AABBCCDD"))
            assertFalse(server.isAuthorized(mapOf("authorization" to "Bearer token-bound"), "11223344"))
            assertTrue(server.isAuthorized(mapOf("authorization" to "Bearer token-bound"), "aabbccdd"))

            // Apple URLSession client (no bound client cert): Bearer alone passes.
            assertTrue(server.isAuthorized(mapOf("authorization" to "Bearer token-apple"), null))
            assertFalse(server.isAuthorized(mapOf("authorization" to "Bearer wrong-token"), null))
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun pairRateLimiterHttpLimitsRange416HeadAndCrossDeviceScheduling() = runBlocking {
        val tempDir = java.nio.file.Files.createTempDirectory("dialbird-companion-http-").toFile()
        val clockMs = AtomicLong(1_000_000L)
        val server = LanDvrCompanionServer(
            paths = WindowsPlatformPaths.detect(tempDir).ensureDirectories(),
            bindAddress = InetAddress.getByName("127.0.0.1"),
            requestedPort = 0,
            allowLoopback = true,
            scheduleWindowsTasks = false,
            nowMsProvider = { clockMs.get() },
        )
        try {
            val paths = WindowsPlatformPaths.detect(tempDir).ensureDirectories()
            val db = DialbirdDatabase.buildJvmDatabase(paths.databaseFile)
            val recId = "rec_stream_1"
            try {
                db.playlistSourceDao().upsert(
                    PlaylistSourceEntity(
                        id = "win-src-1",
                        name = "Windows M3U",
                        sourceType = SourceType.M3U_PLAYLIST.name,
                        classificationMode = ClassificationMode.CURATED_PASSTHROUGH.name,
                        enabled = true,
                    ),
                )
                db.channelDao().insertBatch(
                    listOf(
                        ChannelEntity(
                            channelId = "win-ch-1",
                            sourceId = "win-src-1",
                            streamRef = "http://203.0.113.10/live/espn.ts",
                            canonicalKey = "espn_hd",
                            tvgId = "ESPN.us",
                            tvgIdLower = "espn.us",
                            title = "ESPN HD",
                        ),
                    ),
                )
                val recDir = paths.dvrRecordingDir(recId).apply { mkdirs() }
                File(recDir, "part-000.ts").writeBytes(ByteArray(512) { idx -> if (idx % 188 == 0) 0x47 else 0x11 })
                db.recordingDao().upsert(
                    Recording(
                        id = recId,
                        channelId = "win-ch-1",
                        sourceId = "win-src-1",
                        channelTitle = "ESPN HD",
                        groupKey = "Sports",
                        feedKey = "espn_hd",
                        title = "Game",
                        startMs = 1000L,
                        endMs = 2000L,
                        status = Recording.COMPLETE,
                    ),
                )
            } finally {
                db.close()
            }

            seedCompanionOwner(paths)
            val port = server.start()
            val client = createPinnedClient(server.fingerprint)
            val base = "https://127.0.0.1:$port"
            val secret = server.pairingSecret()

            // 5 failed pair attempts lock out the IP -> 6th attempt returns 429 even with valid secret.
            repeat(5) {
                client.newCall(
                    Request.Builder()
                        .url("$base/api/dvr/pair")
                        .post("""{"label":"Attacker","pairSecret":"wrong"}""".toRequestBody("application/json".toMediaType()))
                        .build(),
                ).execute().use { resp -> assertEquals(403, resp.code) }
            }
            client.newCall(
                Request.Builder()
                    .url("$base/api/dvr/pair")
                    .post("""{"label":"Locked","pairSecret":"$secret"}""".toRequestBody("application/json".toMediaType()))
                    .build(),
            ).execute().use { resp ->
                assertEquals(429, resp.code)
                assertNotNull(resp.header("Retry-After"))
            }

            // Advance clock past 5-minute lockout -> pair succeeds.
            clockMs.addAndGet(305_000L)
            val bearer = client.newCall(
                Request.Builder()
                    .url("$base/api/dvr/pair")
                    .post("""{"label":"AppleTV","pairSecret":"$secret"}""".toRequestBody("application/json".toMediaType()))
                    .build(),
            ).execute().use { resp ->
                assertEquals(200, resp.code)
                Json.parseToJsonElement(resp.body!!.string()).jsonObject["bearerToken"]!!.jsonPrimitive.content
            }

            // Invalid Range (end < start) must return 416.
            client.newCall(
                Request.Builder()
                    .url("$base/api/dvr/recordings/$recId/stream")
                    .header("Authorization", "Bearer $bearer")
                    .header("Range", "bytes=200-100")
                    .build(),
            ).execute().use { resp -> assertEquals(416, resp.code) }

            // HEAD on stream returns 200 with Content-Length and empty body.
            client.newCall(
                Request.Builder()
                    .url("$base/api/dvr/recordings/$recId/stream")
                    .header("Authorization", "Bearer $bearer")
                    .head()
                    .build(),
            ).execute().use { resp ->
                assertEquals(200, resp.code)
                assertEquals("512", resp.header("Content-Length"))
                assertEquals(0, resp.body!!.bytes().size)
            }

            // Oversized headers (>= 64 KB) must return 431 via raw SSL socket.
            val sslCtx = SSLContext.getInstance("TLS").apply {
                init(null, arrayOf(object : X509TrustManager {
                    override fun checkClientTrusted(c: Array<out X509Certificate>?, a: String?) {}
                    override fun checkServerTrusted(c: Array<out X509Certificate>?, a: String?) {}
                    override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
                }), null)
            }
            (sslCtx.socketFactory as SSLSocketFactory).createSocket("127.0.0.1", port).use { sock ->
                val out = sock.getOutputStream()
                val bigHdr = "X-Pad: " + "A".repeat(66 * 1024) + "\r\n"
                out.write("GET /api/dvr/probe HTTP/1.1\r\nHost: 127.0.0.1\r\n$bigHdr\r\n".toByteArray(Charsets.ISO_8859_1))
                out.flush()
                val statusLine = sock.getInputStream().bufferedReader().readLine()
                assertTrue("Expected 431, got: $statusLine", statusLine.contains("431"))
            }

            // Content-Length > 4 MB returns 413.
            (sslCtx.socketFactory as SSLSocketFactory).createSocket("127.0.0.1", port).use { sock ->
                val out = sock.getOutputStream()
                out.write(
                    "POST /api/dvr/pair HTTP/1.1\r\nHost: 127.0.0.1\r\nContent-Length: ${5 * 1024 * 1024}\r\n\r\n"
                        .toByteArray(Charsets.ISO_8859_1),
                )
                out.flush()
                val statusLine = sock.getInputStream().bufferedReader().readLine()
                assertTrue("Expected 413, got: $statusLine", statusLine.contains("413"))
            }

            // Cross-device Apple Companion schedule matches Windows channel via feedKey/title.
            val crossSchedJson = """
                {
                  "id":"apple_sched_1",
                  "channelId":"apple-only-ch-999",
                  "sourceId":"apple-only-src-999",
                  "channelTitle":"ESPN HD",
                  "feedKey":"espn_hd",
                  "title":"SportsCenter",
                  "startMs":${clockMs.get() + 60_000L},
                  "endMs":${clockMs.get() + 120_000L}
                }
            """.trimIndent()
            client.newCall(
                Request.Builder()
                    .url("$base/api/dvr/recordings/schedule")
                    .header("Authorization", "Bearer $bearer")
                    .post(crossSchedJson.toRequestBody("application/json".toMediaType()))
                    .build(),
            ).execute().use { resp ->
                assertEquals(201, resp.code)
                val obj = Json.parseToJsonElement(resp.body!!.string()).jsonObject
                assertEquals("win-ch-1", obj["channelId"]!!.jsonPrimitive.content)
                assertEquals("win-src-1", obj["sourceId"]!!.jsonPrimitive.content)
            }

            // Unsafe metadata SSRF URL in streamUrl must be rejected with 400.
            val ssrfSchedJson = """
                {
                  "id":"apple_ssrf_1",
                  "channelId":"unknown-ch",
                  "sourceId":"unknown-src",
                  "title":"Bad Stream",
                  "startMs":${clockMs.get() + 60_000L},
                  "endMs":${clockMs.get() + 120_000L},
                  "streamUrl":"http://169.254.169.254/latest/meta-data/"
                }
            """.trimIndent()
            client.newCall(
                Request.Builder()
                    .url("$base/api/dvr/recordings/schedule")
                    .header("Authorization", "Bearer $bearer")
                    .post(ssrfSchedJson.toRequestBody("application/json".toMediaType()))
                    .build(),
            ).execute().use { resp -> assertEquals(400, resp.code) }

            // Path traversal / invalid id on cancel must return 400.
            client.newCall(
                Request.Builder()
                    .url("$base/api/dvr/recordings/..%2Fevil/cancel")
                    .header("Authorization", "Bearer $bearer")
                    .post(ByteArray(0).toRequestBody(null))
                    .build(),
            ).execute().use { resp -> assertEquals(400, resp.code) }
        } finally {
            server.close()
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun mdnsAdvertiserBuildsValidBonjourRecordsAndParsesQueries() {
        val advertiser = MdnsCompanionAdvertiser(
            servicePort = 44789,
            fingerprint = "ABCDEF0123456789ABCDEF0123456789",
            instanceName = "Dialbird-Workstation",
            hostLabel = "workstation",
        )
        val ipv4 = InetAddress.getByAddress(byteArrayOf(192.toByte(), 0, 2, 42)) as Inet4Address
        val packet = advertiser.buildAnnouncementPacket(ipv4 = ipv4, ttlSeconds = 120)
        // Header: Flags = 0x8400 (Response + AA), ANCOUNT = 5
        assertEquals(0x84, packet[2].toInt() and 0xFF)
        assertEquals(0x00, packet[3].toInt() and 0xFF)
        assertEquals(5, packet[7].toInt() and 0xFF)

        val ascii = String(packet, Charsets.ISO_8859_1)
        assertTrue(ascii.contains("_dialbird-dvr"))
        assertTrue(ascii.contains("_tcp"))
        assertTrue(ascii.contains("Dialbird-Workstation"))
        assertTrue(ascii.contains("app=DialbirdDvrAgent"))
        assertTrue(ascii.contains("workstation"))

        // Synthetic mDNS query for _dialbird-dvr._tcp.local. (PTR)
        val query = byteArrayOf(
            0x00, 0x00, 0x00, 0x00, 0x00, 0x01, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00,
            13, '_'.code.toByte(), 'd'.code.toByte(), 'i'.code.toByte(), 'a'.code.toByte(), 'l'.code.toByte(),
            'b'.code.toByte(), 'i'.code.toByte(), 'r'.code.toByte(), 'd'.code.toByte(), '-'.code.toByte(),
            'd'.code.toByte(), 'v'.code.toByte(), 'r'.code.toByte(),
            4, '_'.code.toByte(), 't'.code.toByte(), 'c'.code.toByte(), 'p'.code.toByte(),
            5, 'l'.code.toByte(), 'o'.code.toByte(), 'c'.code.toByte(), 'a'.code.toByte(), 'l'.code.toByte(),
            0,
            0x00, 12, // PTR
            0x00, 0x01, // IN
        )
        val parsed = MdnsCompanionAdvertiser.parseQueryQuestions(query, query.size)
        assertEquals(1, parsed.size)
        assertEquals("_dialbird-dvr._tcp.local.", parsed[0].name)
        assertEquals(MdnsCompanionAdvertiser.TYPE_PTR, parsed[0].qtype)

        // parseByteRange edge check: end < start -> null (416)
        assertNull(LanDvrCompanionServer.parseByteRange("bytes=50-10", 1000L))
    }

    @Test
    fun mdnsAdvertiserUsesFull64HexCompactFingerprintFiltersQtypesAndAvoidsHostCacheFlush() {
        val fullFp64 = "0123456789ABCDEF0123456789ABCDEF0123456789ABCDEF0123456789ABCDEF"
        val colonFp = fullFp64.chunked(2).joinToString(":")
        val advertiser = MdnsCompanionAdvertiser(
            servicePort = 44789,
            fingerprint = colonFp,
            instanceName = "Dialbird-PC",
            hostLabel = "mypc",
        )
        val ipv4 = InetAddress.getByAddress(byteArrayOf(192.toByte(), 0, 2, 10)) as Inet4Address
        val packet = advertiser.buildAnnouncementPacket(ipv4 = ipv4, ttlSeconds = 120)
        val ascii = String(packet, Charsets.ISO_8859_1)
        assertTrue("Expected full 64-hex fp in TXT record", ascii.contains("fp=$fullFp64"))

        // Last RR is A mypc.local.: class bytes immediately follow TYPE_A (0x0001) and must be CLASS_IN (0x0001), NOT 0x8001.
        // Trailing layout: TYPE_A (2) + CLASS (2) + TTL (4) + RDLENGTH (2) + IPv4 (4) = 14 bytes from end.
        val aRecordClassHi = packet[packet.size - 12].toInt() and 0xFF
        val aRecordClassLo = packet[packet.size - 11].toInt() and 0xFF
        assertEquals(0x00, aRecordClassHi)
        assertEquals(0x01, aRecordClassLo)

        assertTrue(
            advertiser.shouldRespondToQuestions(
                listOf(
                    MdnsCompanionAdvertiser.DnsQuestion(
                        name = advertiser.serviceFqdn,
                        qtype = MdnsCompanionAdvertiser.TYPE_PTR,
                        qclass = MdnsCompanionAdvertiser.CLASS_IN,
                        unicastResponse = false,
                    ),
                ),
            ),
        )
        assertFalse(
            "AAAA query for OS hostname.local. must not trigger IPv4 announcement",
            advertiser.shouldRespondToQuestions(
                listOf(
                    MdnsCompanionAdvertiser.DnsQuestion(
                        name = advertiser.hostFqdn,
                        qtype = 28, // AAAA
                        qclass = MdnsCompanionAdvertiser.CLASS_IN,
                        unicastResponse = false,
                    ),
                ),
            ),
        )
        assertTrue(
            advertiser.shouldRespondToQuestions(
                listOf(
                    MdnsCompanionAdvertiser.DnsQuestion(
                        name = advertiser.hostFqdn,
                        qtype = MdnsCompanionAdvertiser.TYPE_A,
                        qclass = MdnsCompanionAdvertiser.CLASS_IN,
                        unicastResponse = false,
                    ),
                ),
            ),
        )

        // Reserved label prefix bits (0x40 / 0x80) must be rejected by readDnsName / parseQueryQuestions.
        val badLabelQuery = byteArrayOf(
            0x00, 0x00, 0x00, 0x00, 0x00, 0x01, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00,
            0x41, 'a'.code.toByte(), 0x00,
            0x00, 12, 0x00, 1,
        )
        assertTrue(MdnsCompanionAdvertiser.parseQueryQuestions(badLabelQuery, badLabelQuery.size).isEmpty())
    }

    @Test
    fun companionServerEnforcesDvrModuleGateApplyPaddingActiveStopProtectionAndPreAuthRejection() = runBlocking {
        val tempDir = java.nio.file.Files.createTempDirectory("dialbird-companion-gate-").toFile()
        val clockMs = AtomicLong(10_000_000L)
        try {
            val paths = WindowsPlatformPaths.detect(tempDir).ensureDirectories()
            val prefs = WindowsPreferencesStore(paths)

            // 1. Disabled DVR module refuses server start().
            prefs.edit { putBoolean(ModulePreferenceKeys.PREF_MODULE_DVR, false) }
            val disabledServer = LanDvrCompanionServer(
                paths = paths,
                bindAddress = InetAddress.getByName("127.0.0.1"),
                requestedPort = 0,
                allowLoopback = true,
                scheduleWindowsTasks = false,
            )
            var refusedStart = false
            try {
                disabledServer.start()
            } catch (_: IllegalStateException) {
                refusedStart = true
            } finally {
                disabledServer.close()
            }
            assertTrue("LanDvrCompanionServer.start() must fail closed when DVR module is disabled", refusedStart)

            // Re-enable DVR module and seed DB.
            prefs.edit { putBoolean(ModulePreferenceKeys.PREF_MODULE_DVR, true) }
            val db = DialbirdDatabase.buildJvmDatabase(paths.databaseFile)
            try {
                db.playlistSourceDao().upsert(
                    PlaylistSourceEntity(
                        id = "src-g",
                        name = "M3U",
                        sourceType = SourceType.M3U_PLAYLIST.name,
                        classificationMode = ClassificationMode.CURATED_PASSTHROUGH.name,
                        enabled = true,
                    ),
                )
                db.channelDao().insertBatch(
                    listOf(
                        ChannelEntity(
                            channelId = "ch-g",
                            sourceId = "src-g",
                            streamRef = "http://203.0.113.10/live/g.ts",
                            canonicalKey = "g_hd",
                            title = "G HD",
                        ),
                    ),
                )
                db.recordingDao().upsert(
                    Recording(
                        id = "rec_active_locked",
                        channelId = "ch-g",
                        sourceId = "src-g",
                        channelTitle = "G HD",
                        groupKey = "News",
                        feedKey = "g_hd",
                        title = "Locked Live Capture",
                        startMs = clockMs.get() - 5_000L,
                        endMs = clockMs.get() + 60_000L,
                        status = Recording.ACTIVE,
                    ),
                )
            } finally {
                db.close()
            }

            val server = LanDvrCompanionServer(
                paths = paths,
                bindAddress = InetAddress.getByName("127.0.0.1"),
                requestedPort = 0,
                allowLoopback = true,
                scheduleWindowsTasks = false,
                nowMsProvider = { clockMs.get() },
            )
            try {
                seedCompanionOwner(paths)
                val port = server.start()
                val client = createPinnedClient(server.fingerprint)
                val base = "https://127.0.0.1:$port"
                val secret = server.pairingSecret()
                val bearer = client.newCall(
                    Request.Builder()
                        .url("$base/api/dvr/pair")
                        .post("""{"label":"Test","pairSecret":"$secret"}""".toRequestBody("application/json".toMediaType()))
                        .build(),
                ).execute().use { resp ->
                    assertEquals(200, resp.code)
                    Json.parseToJsonElement(resp.body!!.string()).jsonObject["bearerToken"]!!.jsonPrimitive.content
                }

                // 2. Unauthenticated request with large Content-Length returns 401 immediately without waiting on body.
                val sslCtx = SSLContext.getInstance("TLS").apply {
                    init(null, arrayOf(object : X509TrustManager {
                        override fun checkClientTrusted(c: Array<out X509Certificate>?, a: String?) {}
                        override fun checkServerTrusted(c: Array<out X509Certificate>?, a: String?) {}
                        override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
                    }), null)
                }
                (sslCtx.socketFactory as SSLSocketFactory).createSocket("127.0.0.1", port).use { sock ->
                    val out = sock.getOutputStream()
                    out.write(
                        "POST /api/dvr/recordings/schedule HTTP/1.1\r\nHost: 127.0.0.1\r\nContent-Length: 1048576\r\n\r\n"
                            .toByteArray(Charsets.ISO_8859_1),
                    )
                    out.flush()
                    val statusLine = sock.getInputStream().bufferedReader().readLine()
                    assertTrue("Expected 401 before reading slow body, got: $statusLine", statusLine.contains("401"))
                }

                // 3. applyPadding = true expands startMs / endMs by pre/post padding.
                val baseStart = clockMs.get() + 600_000L
                val baseEnd = baseStart + 1_800_000L
                val padJson = """
                    {
                      "id":"rec_padded_1",
                      "channelId":"ch-g",
                      "sourceId":"src-g",
                      "title":"Padded Show",
                      "startMs":$baseStart,
                      "endMs":$baseEnd,
                      "prePaddingMinutes":2,
                      "postPaddingMinutes":5,
                      "applyPadding":true
                    }
                """.trimIndent()
                client.newCall(
                    Request.Builder()
                        .url("$base/api/dvr/recordings/schedule")
                        .header("Authorization", "Bearer $bearer")
                        .post(padJson.toRequestBody("application/json".toMediaType()))
                        .build(),
                ).execute().use { resp ->
                    assertEquals(201, resp.code)
                    val obj = Json.parseToJsonElement(resp.body!!.string()).jsonObject
                    assertEquals((baseStart - 120_000L).toString(), obj["startMs"]!!.jsonPrimitive.content)
                    assertEquals((baseEnd + 300_000L).toString(), obj["endMs"]!!.jsonPrimitive.content)
                }

                // 4. Held recording lock returns 409 on cancel/delete WITHOUT downgrading ACTIVE -> PARTIAL.
                WindowsRecordingStorage.tryAcquireRecordingLock(paths, "rec_active_locked")!!.use {
                    client.newCall(
                        Request.Builder()
                            .url("$base/api/dvr/recordings/rec_active_locked/cancel")
                            .header("Authorization", "Bearer $bearer")
                            .post(ByteArray(0).toRequestBody(null))
                            .build(),
                    ).execute().use { resp -> assertEquals(409, resp.code) }

                    val checkDb = DialbirdDatabase.buildJvmDatabase(paths.databaseFile)
                    try {
                        assertEquals(Recording.ACTIVE, checkDb.recordingDao().find("rec_active_locked")?.status)
                    } finally {
                        checkDb.close()
                    }
                }

                // 5. Disabling DVR module dynamically rejects subsequent /schedule calls with 403.
                prefs.edit { putBoolean(ModulePreferenceKeys.PREF_MODULE_DVR, false) }
                client.newCall(
                    Request.Builder()
                        .url("$base/api/dvr/recordings/schedule")
                        .header("Authorization", "Bearer $bearer")
                        .post(padJson.toRequestBody("application/json".toMediaType()))
                        .build(),
                ).execute().use { resp -> assertEquals(403, resp.code) }
            } finally {
                server.close()
            }
        } finally {
            tempDir.deleteRecursively()
        }
    }
}
