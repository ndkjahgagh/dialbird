package com.dialbird.app

import com.dialbird.app.data.config.PlexConfig
import com.dialbird.app.data.config.PlexDownloadMode
import com.dialbird.app.data.config.PlexRouteTier
import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.config.UrlRedactionContext
import com.dialbird.app.data.db.ClassificationMode
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.EpgProgramEntity
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.db.PlexDownloadRuleEntity
import com.dialbird.app.data.db.SourceType
import com.dialbird.app.data.db.UserProfileEntity
import com.dialbird.app.data.db.VodDownloadEntity
import com.dialbird.app.data.desktop.DesktopOs
import com.dialbird.app.data.ingest.GuardedHttpExecutor
import com.dialbird.app.data.ingest.HttpBufferedResponse
import com.dialbird.app.data.ingest.IptvHttpClient
import com.dialbird.app.data.ingest.M3uStreamParser
import com.dialbird.app.data.ingest.XmltvStreamParser
import com.dialbird.app.data.net.DesktopCaBundleExporter
import com.dialbird.app.data.net.DesktopSystemTrust
import com.dialbird.app.data.net.LanHostAddressPolicy
import com.dialbird.app.data.net.toParsedHttpUrlOrNull
import com.dialbird.app.plex.PlexClient
import com.dialbird.app.plex.PlexMediaItem
import com.dialbird.app.plex.PlexSmartDownloadManager
import com.dialbird.app.plex.PlexTranscodeDownloader
import com.dialbird.app.vod.VodDownloadManager
import kotlinx.coroutines.runBlocking
import okhttp3.Dns
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import okio.FileHandle
import okio.ForwardingFileSystem
import okio.ForwardingSink
import okio.IOException
import okio.Path
import okio.Path.Companion.toPath
import okio.Sink
import okio.Source
import okio.Timeout
import okio.buffer
import okio.fakefilesystem.FakeFileSystem
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.InetAddress
import java.nio.file.Files
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.PrivateKey
import java.security.PublicKey
import java.security.Signature
import java.security.cert.CertificateException
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.spec.ECGenParameterSpec
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager
import javax.security.auth.x500.X500Principal
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Targeted Wave 0 / Wave 1 regression tests for Dialbird 3.9.1 `core-data` fixes:
 * `LDD-F1`, `LDD-F2`, `A-HIGH-1`, `B-H1`, `B-H2`, `B-M5`, `B-H3`, `B-H4`, `B-H5`, `B-H6`, `B-H7`.
 */
class Review391CoreDataRegressionsTest {

    // =========================================================================
    // LDD-F1: M3U live replay-named channels stay live; VOD replay paths route to replays
    // =========================================================================

    @Test
    fun lddF1_m3uKeepsLiveReplayGroupChannelsAndRoutesReplayVodSeparately() {
        val m3u = """
            #EXTM3U
            #EXTINF:-1 group-title="UK| SOCCER REPLAY",Premier League Replay 1
            http://provider.example.com/live/user/pass/1001.ts
            #EXTINF:-1 group-title="US| NFL REPLAY",NFL Replay 24/7
            http://provider.example.com/live/user/pass/1002.ts
            #EXTINF:-1 group-title="US| NHL REPLAY",NHL Replay HD
            http://provider.example.com/live/user/pass/1003.ts
            #EXTINF:-1 group-title="US| NFL REPLAY",Chiefs vs Bills 2026
            http://provider.example.com/movie/user/pass/2001.mp4
        """.trimIndent()
        val ctx = UrlRedactionContext(sourceId = "s-ldd-f1")

        val withReplays = M3uStreamParser.parse(m3u, redactionCtx = ctx, includeSportsReplayVod = true)
        assertEquals(
            listOf("Premier League Replay 1", "NFL Replay 24/7", "NHL Replay HD"),
            withReplays.candidates.map { it.title },
            "Live #EXTINF:-1 MPEG-TS channels in replay-named groups must remain live channels",
        )
        assertEquals(
            listOf("Chiefs vs Bills 2026"),
            withReplays.discoveredReplays.map { it.title },
            "Replay VOD entries (/movie/ + .mp4) must still route to discoveredReplays when enabled",
        )

        val withoutReplays = M3uStreamParser.parse(m3u, redactionCtx = ctx, includeSportsReplayVod = false)
        assertEquals(
            listOf("Premier League Replay 1", "NFL Replay 24/7", "NHL Replay HD"),
            withoutReplays.candidates.map { it.title },
        )
        assertTrue(withoutReplays.discoveredReplays.isEmpty())
    }

    // =========================================================================
    // LDD-F2: XMLTV multi-target fan-out stats invariant
    // =========================================================================

    @Test
    fun lddF2_xmltvMultiTargetFanoutMaintainsParsedRawInvariant() {
        val xml = """
            <?xml version="1.0" encoding="UTF-8"?>
            <tv>
              <channel id="espn-feed">
                <display-name>ESPN HD</display-name>
                <display-name>ESPN East</display-name>
              </channel>
              <programme start="20261218200000 +0000" stop="20261218210000 +0000" channel="espn-feed">
                <title>SportsCenter</title>
              </programme>
              <programme start="20261218210000 +0000" stop="20261218220000 +0000" channel="espn-feed">
                <title>NBA Tonight</title>
              </programme>
              <programme start="20261218200000 +0000" stop="20261218210000 +0000" channel="unmatched-feed">
                <title>Unmatched Program</title>
              </programme>
            </tv>
        """.trimIndent()
        val emitted = ArrayList<EpgProgramEntity>()
        val stats = XmltvStreamParser.parseAndStreamBatches(
            source = Buffer().writeUtf8(xml),
            sourceId = "s-fanout",
            activeTvgIdsLower = setOf("espn.hd", "espn.east"),
            windowStartEpochSec = 0L,
            windowEndEpochSec = Long.MAX_VALUE / 2,
            displayNameToTvgIdLower = mapOf(
                "espn hd" to "espn.hd",
                "espn east" to "espn.east",
            ),
            onBatch = { emitted.addAll(it) },
        )
        assertEquals(3, stats.programsParsedRaw)
        assertEquals(1, stats.programsSkipped)
        assertEquals(4, stats.programsKept)
        assertEquals(2, stats.programsFanoutExtra)
        assertEquals(
            stats.programsParsedRaw,
            stats.programsKept - stats.programsFanoutExtra + stats.programsSkipped,
        )
        assertEquals(setOf("espn.hd", "espn.east"), emitted.map { it.tvgIdLower }.toSet())
        assertEquals(4, emitted.size)
    }

    // =========================================================================
    // A-HIGH-1: searchDistinctEpgChannels includes tvgIdLower matches alongside title matches
    // =========================================================================

    @Test
    fun aHigh1_searchDistinctEpgChannelsReturnsTvgIdMatchesEvenWhenTitlesMatchQuery() = runBlocking {
        val db = DialbirdDatabase.buildJvmInMemoryDatabase()
        try {
            db.playlistSourceDao().upsert(
                PlaylistSourceEntity(
                    id = "s-epg",
                    name = "EPG Source",
                    sourceType = SourceType.M3U_PLAYLIST.name,
                    classificationMode = ClassificationMode.CURATED_PASSTHROUGH.name,
                    enabled = true,
                ),
            )
            db.epgProgramDao().insertBatch(
                listOf(
                    EpgProgramEntity(
                        sourceId = "s-epg",
                        tvgIdLower = "foxnews.us",
                        startEpochSec = 1_000L,
                        endEpochSec = 4_600L,
                        title = "Morning Headlines",
                    ),
                    EpgProgramEntity(
                        sourceId = "s-epg",
                        tvgIdLower = "wildlife.us",
                        startEpochSec = 1_000L,
                        endEpochSec = 4_600L,
                        title = "Fox Documentary",
                    ),
                ),
            )
            val hits = db.epgProgramDao().searchDistinctEpgChannels("fox")
            val tvgIds = hits.map { it.tvgId }
            assertTrue("foxnews.us" in tvgIds, "tvgIdLower substring match must not be shadowed by title match: $tvgIds")
            assertTrue("wildlife.us" in tvgIds, "title token match must still be returned: $tvgIds")
        } finally {
            db.close()
        }
    }

    // =========================================================================
    // B-H1, B-H2, B-M5: LAN http->https upgrade, *.ts.net MagicDNS, bracketed host blocking
    // =========================================================================

    @Test
    fun bH1_bH2_bM5_lanSchemeUpgradeTailscaleMagicDnsAndBracketedHostBlocking() {
        // B-H1: GuardedHttpExecutor allows single same-host LAN http -> https upgrade, blocks pivots.
        val lanIpBytes = byteArrayOf(192.toByte(), 168.toByte(), 1, 25)
        val otherLanBytes = byteArrayOf(192.toByte(), 168.toByte(), 1, 99)
        val initialZone = GuardedHttpExecutor.RedirectChainZone(
            startedPublic = false,
            lanOnly = false,
            lanHost = "192.168.1.25",
            lanPort = 8096,
            lanIsHttps = false,
        )
        val upgraded = GuardedHttpExecutor.zoneAfterRedirect(
            zone = initialZone,
            nextUrl = "https://192.168.1.25:8920/System/Info".toParsedHttpUrlOrNull()!!,
            targetAddresses = listOf(lanIpBytes),
        )
        assertTrue(upgraded.lanIsHttps)
        assertEquals(8920, upgraded.lanPort)

        // Post-upgrade cross-port pivot stays blocked.
        assertFailsWith<IOException> {
            GuardedHttpExecutor.zoneAfterRedirect(
                zone = upgraded,
                nextUrl = "https://192.168.1.25:9443/admin".toParsedHttpUrlOrNull()!!,
                targetAddresses = listOf(lanIpBytes),
            )
        }
        // Same-scheme HTTP cross-port pivot stays blocked.
        assertFailsWith<IOException> {
            GuardedHttpExecutor.zoneAfterRedirect(
                zone = initialZone,
                nextUrl = "http://192.168.1.25:9999/admin".toParsedHttpUrlOrNull()!!,
                targetAddresses = listOf(lanIpBytes),
            )
        }
        // Cross-host LAN upgrade stays blocked.
        assertFailsWith<IOException> {
            GuardedHttpExecutor.zoneAfterRedirect(
                zone = initialZone,
                nextUrl = "https://192.168.1.99:8920/System/Info".toParsedHttpUrlOrNull()!!,
                targetAddresses = listOf(otherLanBytes),
            )
        }

        // B-H1 end-to-end through IptvHttpClient SafeRedirectAndSsrfInterceptor.
        val lanDns = object : Dns {
            override fun lookup(hostname: String): List<InetAddress> =
                listOf(InetAddress.getByAddress(lanIpBytes))
        }
        IptvHttpClient.createGuardedClient(upstreamDns = lanDns, defaultAllowPrivateLan = true)
            .newBuilder()
            .addInterceptor { chain ->
                val req = chain.request()
                when {
                    req.url.encodedPath == "/upgrade" && !req.url.isHttps -> Response.Builder()
                        .request(req).protocol(Protocol.HTTP_1_1).code(302).message("Found")
                        .header("Location", "https://192.168.1.25:8920/upgrade")
                        .body(ByteArray(0).toResponseBody(null))
                        .build()
                    req.url.encodedPath == "/cross-port" -> Response.Builder()
                        .request(req).protocol(Protocol.HTTP_1_1).code(302).message("Found")
                        .header("Location", "http://192.168.1.25:9999/secret")
                        .body(ByteArray(0).toResponseBody(null))
                        .build()
                    else -> Response.Builder()
                        .request(req).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                        .body("UPGRADED_OK".toResponseBody("text/plain".toMediaType()))
                        .build()
                }
            }
            .build()
            .useForTest { client ->
                val upgradeReq = Request.Builder()
                    .url("http://192.168.1.25:8096/upgrade")
                    .tag(
                        IptvHttpClient.OriginZonePolicy::class.java,
                        IptvHttpClient.OriginZonePolicy(allowPrivateLan = true, lanOnly = false, rootOriginHost = "192.168.1.25"),
                    )
                    .build()
                client.newCall(upgradeReq).execute().use { resp ->
                    assertEquals(200, resp.code)
                    assertEquals("UPGRADED_OK", resp.body!!.string())
                    assertTrue(resp.request.url.isHttps)
                    assertEquals(8920, resp.request.url.port)
                }

                val pivotReq = Request.Builder()
                    .url("http://192.168.1.25:8096/cross-port")
                    .tag(
                        IptvHttpClient.OriginZonePolicy::class.java,
                        IptvHttpClient.OriginZonePolicy(allowPrivateLan = true, lanOnly = false, rootOriginHost = "192.168.1.25"),
                    )
                    .build()
                assertFailsWith<IOException> {
                    client.newCall(pivotReq).execute().use {}
                }
            }

        // B-H2: Tailscale MagicDNS (*.ts.net) allowed while bare ts.net / public IPs are rejected,
        // and raw CGNAT IPs (100.64.0.0/10) remain distinct from MagicDNS while permitted as LAN literals.
        assertTrue(LanHostAddressPolicy.isTailscaleMagicDnsHost("plex.tail1234.ts.net"))
        assertTrue(LanHostAddressPolicy.isTailscaleMagicDnsHost("NAS.TAILNET.TS.NET."))
        assertTrue(LanHostAddressPolicy.isAllowedLanHostString("plex.tail1234.ts.net"))
        assertTrue(LanHostAddressPolicy.isAllowedLanHostString("plex.tail1234.ts.net:32400"))
        assertFalse(LanHostAddressPolicy.isTailscaleMagicDnsHost("ts.net"))
        assertFalse(LanHostAddressPolicy.isTailscaleMagicDnsHost(".ts.net"))
        assertFalse(LanHostAddressPolicy.isTailscaleMagicDnsHost("100.64.0.1"))
        assertFalse(LanHostAddressPolicy.isAllowedLanHostString("ts.net"))
        assertFalse(LanHostAddressPolicy.isAllowedLanHostString(".ts.net"))
        assertFalse(LanHostAddressPolicy.isAllowedLanHostString("203.0.113.10"))
        assertTrue(LanHostAddressPolicy.isAllowedLanHostString("100.64.0.1"))

        // B-M5: Bracketed non-IPv6 literals like "[localhost.]" and "[169.254.169.254.]" are blocked.
        for (bad in listOf("[localhost.]", "[169.254.169.254.]", "[127.0.0.1]", "localhost.", "169.254.169.254.")) {
            assertFalse(LanHostAddressPolicy.isSafeHostString(bad), "Unsafe host must be blocked: $bad")
        }
        assertFalse(StreamUrlResolver.isSafeHttpUrl("http://[localhost.]/admin"))
        assertFalse(StreamUrlResolver.isSafeHttpUrl("http://[169.254.169.254.]/latest/meta-data/"))
        assertTrue(LanHostAddressPolicy.isSafeHostString("example.com"))
        assertTrue(LanHostAddressPolicy.isSafeHostString("[2001:db8::1]"))
    }

    // =========================================================================
    // B-H3 & B-H4: Windows Disallowed filtering in DesktopCaBundleExporter & fail-closed DesktopSystemTrust
    // =========================================================================

    @Test
    fun bH3_bH4_desktopCaBundleExporterExcludesDisallowedAndDesktopSystemTrustFailsClosed() {
        val kpg = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }
        val goodKp = kpg.generateKeyPair()
        val goodLeafKp = kpg.generateKeyPair()
        val badKp = kpg.generateKeyPair()
        val badLeafKp = kpg.generateKeyPair()

        val goodRoot = signTestEcCert(1, "CN=Good Win Root CA", "CN=Good Win Root CA", goodKp.public, goodKp.private, isCa = true)
        val goodLeaf = signTestEcCert(2, "CN=Good Win Root CA", "CN=good.example.invalid", goodLeafKp.public, goodKp.private, isCa = false)
        val badRoot = signTestEcCert(3, "CN=Bad Win Root CA", "CN=Bad Win Root CA", badKp.public, badKp.private, isCa = true)
        val badLeaf = signTestEcCert(4, "CN=Bad Win Root CA", "CN=bad.example.invalid", badLeafKp.public, badKp.private, isCa = false)
        val badThumbprint = DesktopSystemTrust.certSha256Hex(badRoot)

        // B-H3: DesktopCaBundleExporter excludes Windows Disallowed thumbprints from both JVM and Windows-ROOT.
        val merged = DesktopCaBundleExporter.loadValidatedMergedCaCertificates(
            os = DesktopOs.WINDOWS,
            trustManagerCertsProvider = { listOf(goodRoot, badRoot) },
            windowsRootCertsProvider = { listOf(badRoot) },
            windowsDisallowedThumbprintsProvider = { setOf(badThumbprint) },
        )
        assertEquals(listOf(goodRoot), merged.certificates)

        // B-H3: Fail closed when Windows Disallowed store returns null or throws.
        val dir = Files.createTempDirectory("dialbird-b-h3-").toFile()
        try {
            assertTrue(
                DesktopCaBundleExporter.loadValidatedMergedCaCertificates(
                    os = DesktopOs.WINDOWS,
                    trustManagerCertsProvider = { listOf(goodRoot) },
                    windowsRootCertsProvider = { listOf(goodRoot) },
                    windowsDisallowedThumbprintsProvider = { null },
                ).certificates.isEmpty(),
            )
            assertFailsWith<IllegalStateException> {
                DesktopCaBundleExporter.exportCaBundlePem(
                    targetFile = File(dir, "ca-null.pem"),
                    os = DesktopOs.WINDOWS,
                    trustManagerCertsProvider = { listOf(goodRoot) },
                    windowsRootCertsProvider = { listOf(goodRoot) },
                    windowsDisallowedThumbprintsProvider = { null },
                )
            }
            assertFailsWith<IllegalStateException> {
                DesktopCaBundleExporter.exportCaBundlePem(
                    targetFile = File(dir, "ca-throw.pem"),
                    os = DesktopOs.WINDOWS,
                    trustManagerCertsProvider = { listOf(goodRoot) },
                    windowsRootCertsProvider = { listOf(goodRoot) },
                    windowsDisallowedThumbprintsProvider = { throw SecurityException("Disallowed store unavailable") },
                )
            }
        } finally {
            dir.deleteRecursively()
        }

        // B-H4: DesktopSystemTrust fails closed when Disallowed read returns null or throws.
        val bothTm = trustManagerFrom(goodRoot, badRoot)
        for (provider in listOf<() -> Set<String>?>(
            { null },
            { throw SecurityException("CryptoAPI failed") },
        )) {
            val failClosed = assertNotNull(
                DesktopSystemTrust.platformTlsTrust(
                    isWindows = true,
                    osTrustManagerProvider = { bothTm },
                    defaultTrustManagerProvider = { bothTm },
                    disallowedThumbprintsProvider = provider,
                ),
            )
            assertEquals("windows-disallowed-fail-closed", failClosed.description)
            assertTrue(failClosed.trustManager.acceptedIssuers.isEmpty())
            assertFailsWith<CertificateException> {
                failClosed.trustManager.checkServerTrusted(arrayOf(goodLeaf, goodRoot), "ECDHE_ECDSA")
            }
        }

        // B-H4: Even when Windows-ROOT is unavailable, JDK roots are still filtered against Disallowed.
        val jdkOnlyFiltered = assertNotNull(
            DesktopSystemTrust.platformTlsTrust(
                isWindows = true,
                osTrustManagerProvider = { null },
                defaultTrustManagerProvider = { bothTm },
                disallowedThumbprintsProvider = { setOf(badThumbprint) },
            ),
        )
        assertEquals("jvm+windows-disallowed", jdkOnlyFiltered.description)
        jdkOnlyFiltered.trustManager.checkServerTrusted(arrayOf(goodLeaf, goodRoot), "ECDHE_ECDSA")
        assertFailsWith<CertificateException> {
            jdkOnlyFiltered.trustManager.checkServerTrusted(arrayOf(badLeaf, badRoot), "ECDHE_ECDSA")
        }
    }

    // =========================================================================
    // B-H5: PlexTranscodeDownloader flush-failure & short-file retry safety
    // =========================================================================

    @Test
    fun bH5_plexTranscodeDownloaderAbortsOnFlushFailureAndTruncatedPartBeforeRetry() = runBlocking {
        val cfg = PlexConfig(
            accountToken = "tok-bh5",
            serverAccessToken = "tok-bh5",
            clientIdentifier = "cid-bh5",
            lanBaseUrls = listOf("http://192.168.1.20:32400"),
        )
        val item = PlexMediaItem(ratingKey = "505", key = "/library/metadata/505", type = "movie", title = "RetrySafety")
        val playlistFetcher: suspend (String, Map<String, String>, Boolean) -> String = { url, _, _ ->
            if ("start.m3u8" in url) {
                "#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=2000000\nindex.m3u8\n"
            } else {
                "#EXTM3U\n#EXTINF:4.0,\nseg0.ts\n#EXTINF:4.0,\nseg1.ts\n#EXT-X-ENDLIST\n"
            }
        }

        // Subtest A: Flush failure during retry closePartSink(swallowFlushErrors = false) aborts cleanly.
        val flushFsBase = FakeFileSystem()
        val dirA = "/bh5_flush".toPath().also { flushFsBase.createDirectories(it) }
        val failNextFlush = AtomicBoolean(false)
        val flushFaultFs = object : ForwardingFileSystem(flushFsBase) {
            override fun sink(file: Path, mustCreate: Boolean): Sink = wrapPartSink(file, super.sink(file, mustCreate))
            override fun appendingSink(file: Path, mustExist: Boolean): Sink = wrapPartSink(file, super.appendingSink(file, mustExist))
            private fun wrapPartSink(file: Path, delegate: Sink): Sink {
                if (!file.name.endsWith(".part")) return delegate
                return object : ForwardingSink(delegate) {
                    override fun flush() {
                        if (failNextFlush.compareAndSet(true, false)) {
                            throw IOException("Simulated disk flush failure")
                        }
                        super.flush()
                    }
                }
            }
        }
        val seg1AttemptsA = AtomicInteger(0)
        val daoA = SharedFakeVodDownloadDao()
        val downloaderA = PlexTranscodeDownloader(
            dao = daoA,
            downloadsDir = dirA,
            plexClient = PlexClient(IptvHttpClient()),
            fileSystem = flushFaultFs,
            textFetcher = playlistFetcher,
            streamOpener = { url, _, _, _ ->
                if (url.endsWith("seg0.ts")) {
                    HttpBufferedResponse(Buffer().writeUtf8("0123456789ABCDEF"), 200, url, contentLength = 16L)
                } else {
                    seg1AttemptsA.incrementAndGet()
                    val failingSrc = object : Source {
                        override fun read(sink: Buffer, byteCount: Long): Long {
                            failNextFlush.set(true)
                            throw IOException("transient segment drop")
                        }
                        override fun timeout(): Timeout = Timeout.NONE
                        override fun close() = Unit
                    }.buffer()
                    HttpBufferedResponse(failingSrc, 200, url, contentLength = -1L)
                }
            },
            maxSegmentRetries = 2,
            sleeper = {},
        )
        val enqueuedA = downloaderA.enqueue("bh5_flush", item = item, mode = PlexDownloadMode.TRANSCODED_720P_4M, baseUrl = "http://192.168.1.20:32400", token = "tok-bh5")
        val resA = downloaderA.downloadTranscoded("bh5_flush", item, PlexDownloadMode.TRANSCODED_720P_4M, cfg, "http://192.168.1.20:32400", PlexRouteTier.LAN_HTTP)
        assertEquals(VodDownloadEntity.STATUS_FAILED, resA.status)
        assertEquals(1, seg1AttemptsA.get(), "Flush failure during retry cleanup must abort rather than splice on retry")
        assertFalse(flushFsBase.exists(enqueuedA.localPath.toPath()))

        // Subtest B: Externally truncated .part (< startOffset) before segment retry aborts cleanly.
        val truncFsBase = FakeFileSystem()
        val dirB = "/bh5_trunc".toPath().also { truncFsBase.createDirectories(it) }
        val truncateOnNextOpen = AtomicBoolean(false)
        val truncFaultFs = object : ForwardingFileSystem(truncFsBase) {
            override fun openReadWrite(file: Path, mustCreate: Boolean, mustExist: Boolean): FileHandle {
                val handle = super.openReadWrite(file, mustCreate, mustExist)
                if (file.name.endsWith(".part") && truncateOnNextOpen.compareAndSet(true, false)) {
                    handle.resize(4L)
                }
                return handle
            }
        }
        val seg1AttemptsB = AtomicInteger(0)
        val daoB = SharedFakeVodDownloadDao()
        val downloaderB = PlexTranscodeDownloader(
            dao = daoB,
            downloadsDir = dirB,
            plexClient = PlexClient(IptvHttpClient()),
            fileSystem = truncFaultFs,
            textFetcher = playlistFetcher,
            streamOpener = { url, _, _, _ ->
                if (url.endsWith("seg0.ts")) {
                    HttpBufferedResponse(Buffer().writeUtf8("0123456789ABCDEF"), 200, url, contentLength = 16L)
                } else {
                    seg1AttemptsB.incrementAndGet()
                    truncateOnNextOpen.set(true)
                    throw IOException("transient segment drop")
                }
            },
            maxSegmentRetries = 2,
            sleeper = {},
        )
        val enqueuedB = downloaderB.enqueue("bh5_trunc", item = item, mode = PlexDownloadMode.TRANSCODED_720P_4M, baseUrl = "http://192.168.1.20:32400", token = "tok-bh5")
        val resB = downloaderB.downloadTranscoded("bh5_trunc", item, PlexDownloadMode.TRANSCODED_720P_4M, cfg, "http://192.168.1.20:32400", PlexRouteTier.LAN_HTTP)
        assertEquals(VodDownloadEntity.STATUS_FAILED, resB.status)
        assertEquals(1, seg1AttemptsB.get(), "Short .part file (< startOffset) must abort rather than silently splice")
        assertFalse(truncFsBase.exists(enqueuedB.localPath.toPath()))
    }

    // =========================================================================
    // B-H6: PlexSmartDownloadManager 2-pass prune frees quota before 100% quota stop
    // =========================================================================

    @Test
    fun bH6_plexSmartDownloadManagerPrunesLaterRulesBeforeEnforcingFullQuotaStop() = runBlocking {
        val db = DialbirdDatabase.buildJvmInMemoryDatabase()
        val dir = Files.createTempDirectory("dialbird-bh6-").toFile()
        val downloadsDir = File(dir, "downloads").apply { mkdirs() }
        val baseUrl = "https://203-0-113-55.abc.plex.direct:32400"
        val cfg = PlexConfig(
            enabled = true,
            accountToken = "tok-bh6",
            serverAccessToken = "tok-bh6",
            clientIdentifier = "cid-bh6",
            serverMachineId = "mach-bh6",
            wanBaseUrls = listOf(baseUrl),
        )
        val okClient = IptvHttpClient.createGuardedClient(
            upstreamDns = object : Dns {
                override fun lookup(hostname: String): List<InetAddress> =
                    listOf(InetAddress.getByName("203.0.113.55"))
            },
            defaultAllowPrivateLan = false,
        ).newBuilder()
            .addInterceptor { chain ->
                val req = chain.request()
                val path = req.url.encodedPath
                when (path) {
                    "/library/metadata/show-a/allLeaves" -> Response.Builder()
                        .request(req).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                        .body(
                            """{"MediaContainer":{"Metadata":[{"ratingKey":"ep-a1","key":"/library/metadata/ep-a1","type":"episode","title":"Show A Ep 1","grandparentRatingKey":"show-a","grandparentTitle":"Show A","parentIndex":1,"index":1,"duration":60000,"viewCount":0,"Media":[{"id":1,"container":"mkv","Part":[{"id":101,"key":"/library/parts/101/file.mkv","size":100,"container":"mkv","Stream":[{"id":1,"streamType":1,"codec":"h264"}]}]}]}]}}"""
                                .toResponseBody("application/json".toMediaType()),
                        )
                        .build()
                    "/library/metadata/show-b/allLeaves" -> Response.Builder()
                        .request(req).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                        .body(
                            """{"MediaContainer":{"Metadata":[{"ratingKey":"ep-b1","key":"/library/metadata/ep-b1","type":"episode","title":"Show B Ep 1","grandparentRatingKey":"show-b","grandparentTitle":"Show B","parentIndex":1,"index":1,"duration":60000,"viewCount":1}]}}"""
                                .toResponseBody("application/json".toMediaType()),
                        )
                        .build()
                    "/library/parts/101/file.mkv" -> {
                        val bytes = ByteArray(100) { 0x55 }
                        Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                            .header("Content-Length", bytes.size.toString())
                            .body(bytes.toResponseBody("video/x-matroska".toMediaType()))
                            .build()
                    }
                    else -> Response.Builder()
                        .request(req).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                        .body("""{"MediaContainer":{"Metadata":[]}}""".toResponseBody("application/json".toMediaType()))
                        .build()
                }
            }
            .build()

        try {
            db.userProfileDao().upsert(UserProfileEntity(id = "default", name = "Default"))
            // Rule A (evaluated first because updatedAtEpochMs is newer) wants to download ep-a1 (100 bytes).
            val ruleA = PlexDownloadRuleEntity(
                profileId = "default",
                serverMachineId = "mach-bh6",
                seriesRatingKey = "show-a",
                seriesTitle = "Show A",
                keepNextUnwatchedCount = 1,
                autoDeleteWatchedAndSynced = false,
                wifiOnly = false,
                downloadMode = PlexDownloadMode.ORIGINAL.name,
                enabled = true,
                updatedAtEpochMs = 2_000L,
            )
            // Rule B (evaluated second) owns an already-watched 500-byte file filling 100% of the 500-byte quota.
            val ruleB = PlexDownloadRuleEntity(
                profileId = "default",
                serverMachineId = "mach-bh6",
                seriesRatingKey = "show-b",
                seriesTitle = "Show B",
                keepNextUnwatchedCount = 1,
                autoDeleteWatchedAndSynced = true,
                wifiOnly = false,
                downloadMode = PlexDownloadMode.ORIGINAL.name,
                enabled = true,
                updatedAtEpochMs = 1_000L,
            )
            db.plexDownloadRuleDao().upsert(ruleA)
            db.plexDownloadRuleDao().upsert(ruleB)

            val watchedId = VodDownloadManager.buildScopedPlexDownloadId("default", "mach-bh6", "", "plex_episode", "ep-b1")
            val watchedFile = File(downloadsDir, "watched-b1.mkv").apply { writeBytes(ByteArray(500) { 0x33 }) }
            db.vodDownloadDao().upsert(
                VodDownloadEntity(
                    downloadId = watchedId,
                    profileId = "default",
                    sourceId = "plex",
                    itemKind = "plex_episode",
                    itemId = "ep-b1",
                    seriesId = "show-b",
                    title = "Show B Ep 1",
                    streamRef = "",
                    localPath = watchedFile.absolutePath,
                    bytesDownloaded = 500L,
                    totalBytes = 500L,
                    status = VodDownloadEntity.STATUS_COMPLETED,
                    plexServerMachineId = "mach-bh6",
                    plexUserUuid = "",
                ),
            )

            val mgr = PlexSmartDownloadManager(
                db = db,
                plexClient = PlexClient(IptvHttpClient(okClient)),
                downloadsDir = downloadsDir.absolutePath.toPath(),
                isWifiConnected = { true },
                maxStorageBytes = 500L, // 100% full before Pass 1 prunes watched-b1.mkv
            )
            mgr.markSmartOwnedDownload(watchedId, PlexSmartDownloadManager.ruleOwnershipKey(ruleB, "mach-bh6"))

            val result = mgr.evaluateAndSync(cfg, baseUrl)
            assertEquals(1, result.prunedCount, "Pass 1 must prune watched episode from rule B despite 100% quota")
            assertEquals(1, result.enqueuedCount, "Pass 2 must download rule A's episode after Pass 1 frees quota")
            assertEquals(0, result.skippedQuota)
            assertFalse(watchedFile.exists())
            assertTrue(
                db.vodDownloadDao().getForProfile("default").any {
                    it.itemId == "ep-a1" && it.status == VodDownloadEntity.STATUS_COMPLETED
                },
            )
        } finally {
            okClient.closeForTest()
            db.close()
            dir.deleteRecursively()
        }
    }

    // =========================================================================
    // B-H7: PlexClient.parseTranscodeDecisionResponse honors selected == true Media/Part
    // =========================================================================

    @Test
    fun bH7_plexClientParseTranscodeDecisionPrefersSelectedMediaAndPart() {
        val rawJson = """
            {
              "MediaContainer": {
                "generalDecisionCode": 1001,
                "generalDecisionText": "Direct play not available; Conversion OK.",
                "Metadata": [
                  {
                    "Media": [
                      {
                        "id": 10,
                        "container": "mkv",
                        "videoCodec": "hevc",
                        "bitrate": 20000,
                        "selected": false,
                        "Part": [
                          {
                            "id": 100,
                            "key": "/library/parts/100/4k.mkv",
                            "container": "mkv",
                            "selected": false,
                            "decision": "directplay",
                            "Stream": [
                              {"id": 101, "streamType": 1, "codec": "hevc", "decision": "copy"},
                              {"id": 102, "streamType": 2, "codec": "truehd", "decision": "copy"}
                            ]
                          }
                        ]
                      },
                      {
                        "id": 20,
                        "container": "mp4",
                        "videoCodec": "h264",
                        "bitrate": 8000,
                        "selected": true,
                        "Part": [
                          {
                            "id": 200,
                            "key": "/library/parts/200/part0.mp4",
                            "container": "mp4",
                            "selected": false,
                            "decision": "directplay",
                            "Stream": [
                              {"id": 201, "streamType": 1, "codec": "hevc", "decision": "copy"}
                            ]
                          },
                          {
                            "id": 201,
                            "key": "/library/parts/201/selected.mp4",
                            "container": "mp4",
                            "selected": true,
                            "decision": "transcode",
                            "Stream": [
                              {"id": 301, "streamType": 1, "codec": "h264", "decision": "transcode", "selected": true},
                              {"id": 302, "streamType": 2, "codec": "aac", "decision": "transcode", "selected": true}
                            ]
                          }
                        ]
                      }
                    ]
                  }
                ]
              }
            }
        """.trimIndent()

        val decision = PlexClient.parseTranscodeDecisionResponse(rawJson)
        assertEquals("transcode", decision.videoDecision)
        assertEquals("transcode", decision.audioDecision)
        assertEquals("mp4", decision.container)
        assertEquals("h264", decision.videoCodec)
        assertEquals("aac", decision.audioCodec)
        assertEquals(8000, decision.bitrateKbps)
        assertEquals(302L, decision.audioStreamId)
    }

    // --- Minimal DER / X.509 helpers for self-contained CA tests ---

    private fun derSeq(vararg parts: ByteArray): ByteArray {
        val body = ByteArrayOutputStream()
        for (p in parts) body.write(p)
        return derTlv(0x30, body.toByteArray())
    }

    private fun derTlv(tag: Int, content: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(tag)
        val len = content.size
        when {
            len < 0x80 -> out.write(len)
            len <= 0xFF -> {
                out.write(0x81)
                out.write(len)
            }
            len <= 0xFFFF -> {
                out.write(0x82)
                out.write((len shr 8) and 0xFF)
                out.write(len and 0xFF)
            }
            else -> {
                out.write(0x83)
                out.write((len shr 16) and 0xFF)
                out.write((len shr 8) and 0xFF)
                out.write(len and 0xFF)
            }
        }
        out.write(content)
        return out.toByteArray()
    }

    private fun derTime(date: Date): ByteArray {
        val utc = TimeZone.getTimeZone("UTC")
        val cal = Calendar.getInstance(utc).apply { time = date }
        return if (cal.get(Calendar.YEAR) in 1950..2049) {
            val fmt = SimpleDateFormat("yyMMddHHmmss'Z'", Locale.US).apply { timeZone = utc }
            derTlv(0x17, fmt.format(date).toByteArray(Charsets.US_ASCII))
        } else {
            val fmt = SimpleDateFormat("yyyyMMddHHmmss'Z'", Locale.US).apply { timeZone = utc }
            derTlv(0x18, fmt.format(date).toByteArray(Charsets.US_ASCII))
        }
    }

    private fun signTestEcCert(
        serial: Int,
        issuerDn: String,
        subjectDn: String,
        subjectPublicKey: PublicKey,
        issuerPrivateKey: PrivateKey,
        isCa: Boolean,
    ): X509Certificate {
        val now = System.currentTimeMillis()
        val sigAlgId = derSeq(derTlv(0x06, byteArrayOf(0x2A, 0x86.toByte(), 0x48, 0xCE.toByte(), 0x3D, 0x04, 0x03, 0x02)))
        val validity = derSeq(derTime(Date(now - 86_400_000L)), derTime(Date(now + 86_400_000L * 30L)))
        val basicConstraintsVal = if (isCa) derSeq(derTlv(0x01, byteArrayOf(0xFF.toByte()))) else derSeq()
        val basicConstraintsExt = derSeq(
            derTlv(0x06, byteArrayOf(0x55, 0x1D, 0x13)),
            derTlv(0x01, byteArrayOf(0xFF.toByte())),
            derTlv(0x04, basicConstraintsVal),
        )
        val tbsCert = derSeq(
            derTlv(0xA0, derTlv(0x02, byteArrayOf(0x02))),
            derTlv(0x02, byteArrayOf(serial.toByte())),
            sigAlgId,
            X500Principal(issuerDn).encoded,
            validity,
            X500Principal(subjectDn).encoded,
            subjectPublicKey.encoded,
            derTlv(0xA3, derSeq(basicConstraintsExt)),
        )
        val signature = Signature.getInstance("SHA256withECDSA").apply {
            initSign(issuerPrivateKey)
            update(tbsCert)
        }.sign()
        val fullCert = derSeq(tbsCert, sigAlgId, derTlv(0x03, byteArrayOf(0x00) + signature))
        return CertificateFactory.getInstance("X.509")
            .generateCertificate(ByteArrayInputStream(fullCert)) as X509Certificate
    }

    private fun trustManagerFrom(vararg certs: X509Certificate): X509TrustManager {
        val ks = KeyStore.getInstance(KeyStore.getDefaultType()).apply { load(null, null) }
        certs.forEachIndexed { idx, cert -> ks.setCertificateEntry("cert-$idx", cert) }
        val tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
        tmf.init(ks)
        return tmf.trustManagers.filterIsInstance<X509TrustManager>().first()
    }
}
