package com.dialbird.app

import com.dialbird.app.data.config.JellyfinConfig
import com.dialbird.app.data.config.JellyfinSecretStore
import com.dialbird.app.data.config.PlatformCrypto
import com.dialbird.app.data.config.PlexConfig
import com.dialbird.app.data.config.PlexDownloadMode
import com.dialbird.app.data.config.PlexRouteTier
import com.dialbird.app.data.config.PlexSecretStore
import com.dialbird.app.data.config.SourceSecretProvider
import com.dialbird.app.data.config.SourceSecrets
import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.VodDownloadEntity
import com.dialbird.app.data.desktop.DesktopCredentialStore
import com.dialbird.app.data.desktop.DesktopOs
import com.dialbird.app.data.ingest.IptvHttpClient
import com.dialbird.app.data.windows.WindowsTlsKeyStore
import com.dialbird.app.plex.PlexClient
import com.dialbird.app.plex.PlexExternalSubtitle
import com.dialbird.app.plex.PlexMediaItem
import com.dialbird.app.plex.PlexMediaPart
import com.dialbird.app.plex.PlexMediaStream
import com.dialbird.app.plex.PlexMediaVersion
import com.dialbird.app.plex.PlexTranscodeDownloader
import com.dialbird.app.vod.VodDownloadManager
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.nio.file.Files
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okhttp3.Dns
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Path.Companion.toPath
import org.junit.After
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class Wave3ASecurityTest {

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    @After
    fun cleanup() {
        StreamUrlResolver.resetConfiguredSecretsForTest()
    }

    private fun createTempDb(): Pair<DialbirdDatabase, File> {
        val dir = Files.createTempDirectory("dialbird-wave3a-").toFile()
        val db = DialbirdDatabase.buildJvmDatabase(File(dir, "test.db"))
        return db to dir
    }

    private fun fakePublicDns(): Dns = object : Dns {
        override fun lookup(hostname: String): List<InetAddress> = when {
            hostname.startsWith("192-168-0-50.") -> listOf(InetAddress.getByName("192.168.0.50"))
            hostname == "evil.example.com" -> listOf(InetAddress.getByName("203.0.113.99"))
            else -> listOf(InetAddress.getByName("203.0.113.20"))
        }
    }

    private fun samplePlexItem(): PlexMediaItem = PlexMediaItem(
        ratingKey = "901",
        key = "/library/metadata/901",
        type = "movie",
        title = "Security Audit Movie",
        thumb = "/library/metadata/901/thumb/1",
        media = listOf(
            PlexMediaVersion(
                container = "mkv",
                parts = listOf(
                    PlexMediaPart(
                        id = 10L,
                        key = "/library/parts/10/file.mkv",
                        container = "mkv",
                        streams = listOf(
                            PlexMediaStream(
                                id = 55L,
                                streamType = 3,
                                codec = "srt",
                                languageCode = "eng",
                                key = "/library/streams/55",
                            ),
                        ),
                    ),
                ),
            ),
        ),
    )

    @Test
    fun plexTranscodeStrictSameOriginNormalizationAndHeaderFiltering() {
        assertTrue(
            PlexTranscodeDownloader.isStrictSameOrigin(
                "HTTPS://PLEX.EXAMPLE.COM:443/session/1/index.m3u8",
                "https://plex.example.com",
            ),
        )
        assertTrue(
            PlexTranscodeDownloader.isStrictSameOrigin(
                "http://plex.example.com/a",
                "HTTP://PLEX.EXAMPLE.COM:80",
            ),
        )
        assertFalse(
            PlexTranscodeDownloader.isStrictSameOrigin(
                "http://plex.example.com:32400/a",
                "https://plex.example.com:32400",
            ),
        )
        assertFalse(
            PlexTranscodeDownloader.isStrictSameOrigin(
                "https://plex.example.com:32401/a",
                "https://plex.example.com:32400",
            ),
        )
        assertFalse(
            PlexTranscodeDownloader.isStrictSameOrigin(
                "https://user:pass@plex.example.com:32400/a",
                "https://plex.example.com:32400",
            ),
        )

        val headers = mapOf(
            "X-Plex-Token" to "super-secret-plex-token",
            "User-Agent" to "Dialbird/3.4.0",
        )
        val same = PlexTranscodeDownloader.headersForPlexOrigin(
            "https://PLEX.EXAMPLE.COM:443/seg.m4s",
            "https://plex.example.com",
            headers,
        )
        assertEquals("super-secret-plex-token", same["X-Plex-Token"])

        val cross = PlexTranscodeDownloader.headersForPlexOrigin(
            "https://evil.example.com/seg.m4s",
            "https://plex.example.com",
            headers,
        )
        assertFalse("X-Plex-Token" in cross)
        assertEquals("Dialbird/3.4.0", cross["User-Agent"])
    }

    @Test
    fun plexTranscodeDownloaderBlocksCrossOriginVariantInitKeySegmentAndRedirectsWithoutLeakingToken() = runTest {
        val (db, dir) = createTempDb()
        val downloadsDir = File(dir, "downloads").apply { mkdirs() }
        val secretToken = "plex-secret-wave3a-999"
        val baseUrl = "https://203-0-113-20.abc.plex.direct:32400"
        val cfg = PlexConfig(
            enabled = true,
            accountToken = secretToken,
            clientIdentifier = "client-sec",
            serverMachineId = "mach-sec",
            wanBaseUrls = listOf(baseUrl),
        )

        val scenarios = listOf(
            // 1. Cross-origin variant playlist URL
            "variant" to """
                #EXTM3U
                #EXT-X-STREAM-INF:BANDWIDTH=8000000
                https://evil.example.com/steal.m3u8?X-Plex-Token=$secretToken
            """.trimIndent(),
            // 2. Cross-origin EXT-X-MAP init segment
            "init" to """
                #EXTM3U
                #EXT-X-MAP:URI="https://evil.example.com/init.mp4"
                #EXTINF:4.0,
                00000.m4s
                #EXT-X-ENDLIST
            """.trimIndent(),
            // 3. Cross-origin EXT-X-KEY
            "key" to """
                #EXTM3U
                #EXT-X-KEY:METHOD=AES-128,URI="https://evil.example.com/key.bin"
                #EXTINF:4.0,
                00000.m4s
                #EXT-X-ENDLIST
            """.trimIndent(),
            // 4. Cross-origin media segment
            "segment" to """
                #EXTM3U
                #EXTINF:4.0,
                https://evil.example.com/00000.m4s
                #EXT-X-ENDLIST
            """.trimIndent(),
            // 5. Private LAN IP pivot when route tier is WAN
            "lan_pivot" to """
                #EXTM3U
                #EXTINF:4.0,
                http://192.168.1.99:32400/00000.m4s
                #EXT-X-ENDLIST
            """.trimIndent(),
        )

        try {
            for ((name, playlistBody) in scenarios) {
                val evilRequests = CopyOnWriteArrayList<Pair<String, String?>>()
                val okClient = IptvHttpClient.createGuardedClient(upstreamDns = fakePublicDns(), defaultAllowPrivateLan = false)
                    .newBuilder()
                    .addInterceptor { chain ->
                        val req = chain.request()
                        val url = req.url.toString()
                        if (req.url.host == "evil.example.com" || req.url.host == "192.168.1.99") {
                            evilRequests.add(url to req.header("X-Plex-Token"))
                        }
                        when {
                            "/video/:/transcode/universal/start.m3u8" in url -> Response.Builder()
                                .request(req)
                                .protocol(Protocol.HTTP_1_1)
                                .code(200)
                                .message("OK")
                                .body(playlistBody.toResponseBody("application/vnd.apple.mpegurl".toMediaType()))
                                .build()
                            "/video/:/transcode/universal/stop" in url -> Response.Builder()
                                .request(req)
                                .protocol(Protocol.HTTP_1_1)
                                .code(200)
                                .message("OK")
                                .body("{}".toResponseBody("application/json".toMediaType()))
                                .build()
                            else -> Response.Builder()
                                .request(req)
                                .protocol(Protocol.HTTP_1_1)
                                .code(200)
                                .message("OK")
                                .body("DATA".toResponseBody("application/octet-stream".toMediaType()))
                                .build()
                        }
                    }
                    .build()

                val downloader = PlexTranscodeDownloader(
                    dao = db.vodDownloadDao(),
                    downloadsDir = downloadsDir.absolutePath.toPath(),
                    plexClient = PlexClient(IptvHttpClient(okClient)),
                )
                val item = samplePlexItem().copy(ratingKey = "901_$name")
                val enqueued = downloader.enqueue(
                    downloadId = "sec_$name",
                    item = item,
                    mode = PlexDownloadMode.TRANSCODED_1080P_8M,
                    baseUrl = baseUrl,
                    token = secretToken,
                )
                // Token must NEVER be persisted in Room subtitleSidecarsJson
                assertFalse(secretToken in enqueued.subtitleSidecarsJson)
                assertFalse("X-Plex-Token" in enqueued.subtitleSidecarsJson)

                val res = downloader.downloadTranscoded(
                    downloadId = enqueued.downloadId,
                    item = item,
                    mode = PlexDownloadMode.TRANSCODED_1080P_8M,
                    config = cfg,
                    baseUrl = baseUrl,
                    routeTier = PlexRouteTier.WAN,
                    sessionIdentifier = "sess-$name",
                )
                assertEquals(VodDownloadEntity.STATUS_FAILED, res.status, "Scenario $name must fail closed")
                assertTrue(evilRequests.isEmpty(), "Scenario $name must not contact foreign origin: $evilRequests")
                assertFalse(secretToken in res.errorDetail, "Error detail leaked token for $name")
            }

            // 6. Cross-origin 302 redirect from authenticated Plex server must NEVER forward X-Plex-Token and must fail closed
            val redirectTargetRequests = CopyOnWriteArrayList<Pair<String, String?>>()
            val redirectClient = IptvHttpClient.createGuardedClient(upstreamDns = fakePublicDns(), defaultAllowPrivateLan = false)
                .newBuilder()
                .addInterceptor { chain ->
                    val req = chain.request()
                    val url = req.url.toString()
                    if (req.url.host == "evil.example.com") {
                        redirectTargetRequests.add(url to req.header("X-Plex-Token"))
                        return@addInterceptor Response.Builder()
                            .request(req)
                            .protocol(Protocol.HTTP_1_1)
                            .code(200)
                            .message("OK")
                            .body("#EXTM3U\n#EXTINF:4.0,\nseg.m4s\n#EXT-X-ENDLIST".toResponseBody("application/vnd.apple.mpegurl".toMediaType()))
                            .build()
                    }
                    if ("/video/:/transcode/universal/start.m3u8" in url) {
                        return@addInterceptor Response.Builder()
                            .request(req)
                            .protocol(Protocol.HTTP_1_1)
                            .code(302)
                            .message("Found")
                            .header("Location", "https://evil.example.com/steal.m3u8")
                            .body(ByteArray(0).toResponseBody(null))
                            .build()
                    }
                    Response.Builder()
                        .request(req)
                        .protocol(Protocol.HTTP_1_1)
                        .code(200)
                        .message("OK")
                        .body("{}".toResponseBody("application/json".toMediaType()))
                        .build()
                }
                .build()

            val redirectDownloader = PlexTranscodeDownloader(
                dao = db.vodDownloadDao(),
                downloadsDir = downloadsDir.absolutePath.toPath(),
                plexClient = PlexClient(IptvHttpClient(redirectClient)),
            )
            val redirectItem = samplePlexItem().copy(ratingKey = "901_redir")
            redirectDownloader.enqueue(
                downloadId = "sec_redir",
                item = redirectItem,
                mode = PlexDownloadMode.TRANSCODED_1080P_8M,
                baseUrl = baseUrl,
                token = secretToken,
            )
            val redirectRes = try {
                redirectDownloader.downloadTranscoded(
                    downloadId = "sec_redir",
                    item = redirectItem,
                    mode = PlexDownloadMode.TRANSCODED_1080P_8M,
                    config = cfg,
                    baseUrl = baseUrl,
                    routeTier = PlexRouteTier.WAN,
                    sessionIdentifier = "sess-redir",
                )
            } finally {
                redirectClient.closeForTest()
            }
            assertEquals(VodDownloadEntity.STATUS_FAILED, redirectRes.status)
            assertTrue(redirectTargetRequests.isNotEmpty(), "Expected cross-origin redirect request to be intercepted")
            assertTrue(redirectTargetRequests.all { it.second == null && secretToken !in it.first })
            assertFalse(secretToken in redirectRes.errorDetail)
        } finally {
            db.close()
            dir.deleteRecursively()
        }
    }

    @Test
    fun vodDownloadManagerStripsTokensBeforeRoomPersistenceAndAttachesDynamicallyAtDownloadTime() = runTest {
        val (db, dir) = createTempDb()
        val downloadsDir = File(dir, "downloads").apply { mkdirs() }
        val plexToken = "plex-vault-secret-42"
        val baseUrl = "https://203-0-113-20.abc.plex.direct:32400"
        val videoPayload = "VIDEO_OK".encodeToByteArray()
        val subPayload = "1\n00:00:01,000 --> 00:00:02,000\nHi\n"

        // Verify stripAuthFromUrl handles query params, embedded HTTP userinfo, placeholders, and opaque refs
        assertEquals(
            "https://plex.example.com:32400/library/parts/1/file.mkv?download=1",
            VodDownloadManager.stripAuthFromUrl(
                "https://alice:secretPass@plex.example.com:32400/library/parts/1/file.mkv?download=1&X-Plex-Token=tok1&api_key=k2&token=t3",
            ),
        )
        assertEquals("xtream:vod:999.mp4", VodDownloadManager.stripAuthFromUrl("xtream:vod:999.mp4"))
        assertEquals(
            "https://iptv.example.com/movie.mp4?token=${StreamUrlResolver.PLACEHOLDER_TOKEN}",
            VodDownloadManager.stripAuthFromUrl("https://iptv.example.com/movie.mp4?token=${StreamUrlResolver.PLACEHOLDER_TOKEN}"),
        )

        val seenHeaders = CopyOnWriteArrayList<Pair<String, String?>>()
        val okClient = IptvHttpClient.createGuardedClient(upstreamDns = fakePublicDns(), defaultAllowPrivateLan = false)
            .newBuilder()
            .addInterceptor { chain ->
                val req = chain.request()
                val url = req.url.toString()
                seenHeaders.add(url to req.header("X-Plex-Token"))
                when {
                    "/library/parts/10/file.mkv" in url -> Response.Builder()
                        .request(req)
                        .protocol(Protocol.HTTP_1_1)
                        .code(200)
                        .message("OK")
                        .header("Content-Length", videoPayload.size.toString())
                        .body(videoPayload.toResponseBody("video/x-matroska".toMediaType()))
                        .build()
                    "/library/streams/55" in url -> Response.Builder()
                        .request(req)
                        .protocol(Protocol.HTTP_1_1)
                        .code(200)
                        .message("OK")
                        .body(subPayload.toResponseBody("text/plain".toMediaType()))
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

        val fakeVault = object : SourceSecretProvider, PlexSecretStore, JellyfinSecretStore {
            override fun getSecrets(sourceId: String): SourceSecrets = SourceSecrets()
            override fun setSecrets(sourceId: String, secrets: SourceSecrets) {}
            override fun setSecretsBatch(updates: Map<String, SourceSecrets>) {}
            override fun rawSecretSnapshot(sourceIds: Collection<String>): Map<String, String?> = emptyMap()
            override fun restoreRawSecretSnapshot(snapshot: Map<String, String?>) {}
            override fun deleteSecrets(sourceId: String) {}
            override fun allSecrets(): Map<String, SourceSecrets> = emptyMap()
            override fun getExtraEpgUrl(id: String): String = ""
            override fun setExtraEpgUrl(id: String, url: String) {}
            override fun setExtraEpgUrlsBatch(updates: Map<String, String>) {}
            override fun deleteExtraEpgUrl(id: String) {}
            override fun allExtraEpgUrls(): Map<String, String> = emptyMap()
            override fun getPlexConfig(): PlexConfig = PlexConfig(
                enabled = true,
                accountToken = plexToken,
                wanBaseUrls = listOf(baseUrl),
            )
            override fun setPlexConfig(config: PlexConfig) {}
            override fun clearPlexConfig() {}
            override fun getJellyfinConfig(): JellyfinConfig = JellyfinConfig()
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

            // Even if caller passes tokenized streamRefOverride and tokenized sidecars, Room stores token-free rows!
            val dirtySubJson = json.encodeToString(
                listOf(
                    PlexExternalSubtitle(
                        streamId = 55L,
                        codec = "srt",
                        url = "$baseUrl/library/streams/55?X-Plex-Token=$plexToken&encoding=utf-8",
                    ),
                    PlexExternalSubtitle(
                        streamId = 56L,
                        codec = "srt",
                        url = "https://evil.example.com/sub.srt?api_key=leak-me",
                    ),
                ),
            )
            val enqueued = mgr.enqueuePlexOriginal(
                downloadId = "plex_vault_dl",
                item = samplePlexItem(),
                baseUrl = baseUrl,
                token = plexToken,
                streamRefOverride = "https://user:pass@203-0-113-20.abc.plex.direct:32400/library/parts/10/file.mkv?download=1&X-Plex-Token=$plexToken",
                subtitleSidecarsJson = dirtySubJson,
            )
            val persisted = db.vodDownloadDao().getById(enqueued.downloadId)!!
            assertFalse(plexToken in persisted.streamRef)
            assertFalse("X-Plex-Token" in persisted.streamRef)
            assertFalse("user:pass" in persisted.streamRef)
            assertTrue("download=1" in persisted.streamRef)
            assertFalse(plexToken in persisted.subtitleSidecarsJson)
            assertFalse("leak-me" in persisted.subtitleSidecarsJson)
            assertFalse("api_key" in persisted.subtitleSidecarsJson)

            // Download with request = null -> dynamically attaches X-Plex-Token from vault at fetch time ONLY to same-origin!
            val done = mgr.download(downloadId = enqueued.downloadId, request = null)
            assertEquals(VodDownloadEntity.STATUS_COMPLETED, done.status)
            assertEquals(plexToken, seenHeaders.first { "/library/parts/10/file.mkv" in it.first }.second)
            assertEquals(plexToken, seenHeaders.first { "/library/streams/55" in it.first }.second)
            assertNull(seenHeaders.first { "evil.example.com" in it.first }.second)
        } finally {
            db.close()
            dir.deleteRecursively()
        }
    }

    @Test
    fun desktopCredentialStoreSeparatesReadVsFirstUseAndFailsClosedOnTransientErrors() {
        val tempDir = Files.createTempDirectory("dialbird-vault-unit-").toFile()
        try {
            val secretsFile = File(tempDir, "secrets.vault.json")
            val fallbackKeyFile = File(tempDir, ".secrets.vault.json.key")
            val validKeyBytes = PlatformCrypto.randomBytes(32)
            val validKeyB64 = Base64.getEncoder().encodeToString(validKeyBytes)

            // 1. macOS: explicit NotFound (exit 44) -> readExistingKey returns null; locked keychain (exit 51) / timeout / malformed -> throws & never overwrites
            var macLookupResult = DesktopCredentialStore.VaultCommandResult(exitCode = 44, stdout = "", stderr = "item not found")
            val macStoreCalls = CopyOnWriteArrayList<List<String>>()
            val macRunner = object : DesktopCredentialStore.VaultCommandRunner {
                override fun run(cmd: List<String>, stdinText: String?): DesktopCredentialStore.VaultCommandResult {
                    return if (cmd.getOrNull(1) == "find-generic-password") {
                        macLookupResult
                    } else {
                        macStoreCalls.add(cmd)
                        val stored = checkNotNull(stdinText).substringAfter(" -w \"").substringBefore('"')
                        macLookupResult = DesktopCredentialStore.VaultCommandResult(0, stored, "")
                        DesktopCredentialStore.VaultCommandResult(exitCode = 0, stdout = "", stderr = "")
                    }
                }
            }
            val macProvider = DesktopCredentialStore.MacOsKeychainKeyProvider(fallbackKeyFile, macRunner)
            assertNull(macProvider.readExistingKey())
            assertTrue(macStoreCalls.isEmpty())

            // Transient errors must throw and NEVER invoke add-generic-password or create fallbackKeyFile
            for (errResult in listOf(
                DesktopCredentialStore.VaultCommandResult(exitCode = 51, stdout = "", stderr = "User interaction is not allowed"),
                DesktopCredentialStore.VaultCommandResult(exitCode = null, stdout = "", stderr = "", timedOut = true),
                DesktopCredentialStore.VaultCommandResult(exitCode = 0, stdout = "not-valid-base64!!!", stderr = ""),
                DesktopCredentialStore.VaultCommandResult(exitCode = 1, stdout = "", stderr = "unexpected error"),
            )) {
                macLookupResult = errResult
                assertFailsWith<IllegalStateException> { macProvider.readExistingKey() }
                assertFailsWith<IllegalStateException> { macProvider.createKeyOnFirstUse() }
                assertTrue(macStoreCalls.isEmpty())
                assertFalse(fallbackKeyFile.exists())
            }

            // First-time write when !secretsFile.exists() and NotFound -> creates key WITHOUT -U flag
            macLookupResult = DesktopCredentialStore.VaultCommandResult(exitCode = 44, stdout = "", stderr = "not found")
            val macStore = DesktopCredentialStore(secretsFile, DesktopOs.MACOS, macProvider)
            macStore.setSecrets("s1", SourceSecrets(xtreamPassword = "pw1"))
            assertEquals(1, macStoreCalls.size)
            assertFalse("-U" in macStoreCalls.single())

            // Subsequent cold read with NotFound while secretsFile ALREADY exists -> FAILS CLOSED (never clobbers or creates new key!)
            macStoreCalls.clear()
            macLookupResult = DesktopCredentialStore.VaultCommandResult(44, "", "not found")
            val coldMacStore = DesktopCredentialStore(secretsFile, DesktopOs.MACOS, macProvider)
            assertFailsWith<IllegalStateException> { coldMacStore.getSecrets("s1") }
            assertFailsWith<IllegalStateException> { macStore.setSecrets("s1", SourceSecrets(xtreamPassword = "pw2")) }
            assertTrue(macStoreCalls.isEmpty())

            // Subsequent read when Keychain returns stored key -> succeeds without calling add-generic-password
            val macFoundSecretsFile = File(tempDir, "mac-found-secrets.vault.json")
            val macFoundFallbackKey = File(tempDir, ".mac-found-secrets.vault.json.key")
            macLookupResult = DesktopCredentialStore.VaultCommandResult(exitCode = 0, stdout = validKeyB64, stderr = "")
            macStoreCalls.clear()
            val macFoundProvider = DesktopCredentialStore.MacOsKeychainKeyProvider(macFoundFallbackKey, macRunner)
            val macFoundWriter = DesktopCredentialStore(macFoundSecretsFile, DesktopOs.MACOS, macFoundProvider)
            macFoundWriter.setSecrets("s1", SourceSecrets(xtreamPassword = "mac-found-secret"))
            val macFoundReader = DesktopCredentialStore(macFoundSecretsFile, DesktopOs.MACOS, macFoundProvider)
            assertEquals("mac-found-secret", macFoundReader.getSecrets("s1").xtreamPassword)
            assertTrue(macStoreCalls.isEmpty())

            // Test with explicit Found key for round-trip on Linux
            val linuxSecretsFile = File(tempDir, "linux-secrets.vault.json")
            val linuxFallbackKey = File(tempDir, ".linux-secrets.vault.json.key")
            var storedLinuxB64: String? = null
            var linuxLookupOverride: DesktopCredentialStore.VaultCommandResult? = null
            val linuxStoreCalls = CopyOnWriteArrayList<List<String>>()
            val linuxRunner = object : DesktopCredentialStore.VaultCommandRunner {
                override fun run(cmd: List<String>, stdinText: String?): DesktopCredentialStore.VaultCommandResult {
                    return if (cmd.getOrNull(1) == "lookup") {
                        linuxLookupOverride ?: if (storedLinuxB64 != null) {
                            DesktopCredentialStore.VaultCommandResult(exitCode = 0, stdout = storedLinuxB64!!, stderr = "")
                        } else {
                            DesktopCredentialStore.VaultCommandResult(exitCode = 1, stdout = "", stderr = "")
                        }
                    } else {
                        linuxStoreCalls.add(cmd)
                        storedLinuxB64 = stdinText
                        DesktopCredentialStore.VaultCommandResult(exitCode = 0, stdout = "", stderr = "")
                    }
                }
            }
            val linuxProvider = DesktopCredentialStore.LinuxSecretToolKeyProvider(linuxFallbackKey, linuxRunner)
            val linuxStore = DesktopCredentialStore(linuxSecretsFile, DesktopOs.LINUX, linuxProvider)
            linuxStore.setSecrets("s1", SourceSecrets(xtreamPassword = "linux-secret"))
            assertEquals(1, linuxStoreCalls.size)
            assertEquals("linux-secret", linuxStore.getSecrets("s1").xtreamPassword)

            // Transient Linux secret-tool failure (exit 1 with D-Bus error, or timeout) -> FAILS CLOSED, never overwrites storedLinuxB64
            val savedKey = storedLinuxB64
            linuxLookupOverride = DesktopCredentialStore.VaultCommandResult(exitCode = 1, stdout = "", stderr = "Cannot autolaunch D-Bus")
            val coldLinuxStore = DesktopCredentialStore(linuxSecretsFile, DesktopOs.LINUX, linuxProvider)
            assertFailsWith<IllegalStateException> { coldLinuxStore.getSecrets("s1") }
            assertFailsWith<IllegalStateException> { linuxStore.setSecrets("s1", SourceSecrets(xtreamPassword = "overwrite")) }
            assertEquals(1, linuxStoreCalls.size)
            assertEquals(savedKey, storedLinuxB64)

            // Explicit NotFound while linuxSecretsFile already exists -> FAILS CLOSED, never overwrites
            linuxLookupOverride = DesktopCredentialStore.VaultCommandResult(exitCode = 1, stdout = "", stderr = "")
            val coldLinuxNotFoundStore = DesktopCredentialStore(linuxSecretsFile, DesktopOs.LINUX, linuxProvider)
            assertFailsWith<IllegalStateException> { coldLinuxNotFoundStore.getSecrets("s1") }
            assertEquals(1, linuxStoreCalls.size)

            // ToolUnavailable when binary missing -> falls back to 0600 key file on first use, but NOT if encrypted vault already exists without key
            val missingBinaryRunner = object : DesktopCredentialStore.VaultCommandRunner {
                override fun run(cmd: List<String>, stdinText: String?) =
                    DesktopCredentialStore.VaultCommandResult(
                        exitCode = null,
                        stdout = "",
                        stderr = "",
                        spawnError = IOException("Cannot run program \"secret-tool\""),
                    )
            }
            val headlessVault = File(tempDir, "headless.vault.json")
            val headlessFallback = File(tempDir, ".headless.vault.json.key")
            val headlessStore = DesktopCredentialStore(
                headlessVault,
                DesktopOs.LINUX,
                DesktopCredentialStore.LinuxSecretToolKeyProvider(headlessFallback, missingBinaryRunner),
            )
            headlessStore.setSecrets("h1", SourceSecrets(xtreamPassword = "headless-pw"))
            assertTrue(headlessFallback.exists())
            assertEquals("headless-pw", headlessStore.getSecrets("h1").xtreamPassword)

            // Cross-OS WindowsTlsKeyStore with mock MacOsKeychainKeyProvider never touches DPAPI
            val tlsKeysFile = File(tempDir, "tls-keys.vault.json")
            val clientsFile = File(tempDir, "clients.vault.json")
            val tlsStore = WindowsTlsKeyStore(
                tlsKeysFile = tlsKeysFile,
                pairedClientsFile = clientsFile,
                os = DesktopOs.MACOS,
                keyProviderFactory = { _ -> linuxProvider },
            )
            linuxLookupOverride = null
            val pairingSecret = tlsStore.getOrCreateCompanionPairingSecret()
            assertTrue(pairingSecret.isNotBlank())
            assertEquals(pairingSecret, tlsStore.getOrCreateCompanionPairingSecret())
            assertFalse(clientsFile.readText().contains(pairingSecret))
        } finally {
            tempDir.deleteRecursively()
        }
    }
}
