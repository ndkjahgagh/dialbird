package com.dialbird.app

import com.dialbird.app.cast.CastMediaPayload
import com.dialbird.app.cast.CastPlanResult
import com.dialbird.app.cast.CastStreamPlanner
import com.dialbird.app.cast.CastTargetRef
import com.dialbird.app.data.config.BackupPlaybackSettings
import com.dialbird.app.data.config.BackupValidationError
import com.dialbird.app.data.config.BackupValidationException
import com.dialbird.app.data.config.ConfigBackupCodec
import com.dialbird.app.data.config.CredentialStore
import com.dialbird.app.data.config.InMemorySecretStore
import com.dialbird.app.data.config.LanOnboardingServer
import com.dialbird.app.data.config.ParentRules
import com.dialbird.app.data.config.SmbDvrConfig
import com.dialbird.app.data.config.SourceSecrets
import com.dialbird.app.data.config.StartupCatalogCache
import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.db.AutoDvrRuleEntity
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.ChannelPrefEntity
import com.dialbird.app.data.db.EpgProgramEntity
import com.dialbird.app.data.db.ExtraEpgSourceEntity
import com.dialbird.app.data.db.GroupPrefEntity
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.db.ReminderEntity
import com.dialbird.app.data.db.SourceType
import com.dialbird.app.data.db.TvgSourcePair
import com.dialbird.app.data.ingest.HdHomeRunClient
import com.dialbird.app.data.ingest.IptvHttpClient
import com.dialbird.app.data.ingest.StalkerPortal
import com.dialbird.app.data.ingest.XmltvStreamParser
import com.dialbird.app.data.mapping.CatalogSortPolicy
import com.dialbird.app.data.mapping.CountryChannelFilter
import com.dialbird.app.data.mapping.CountryFilterConfig
import com.dialbird.app.data.mapping.TitleOptimizer
import com.dialbird.app.data.mapping.TitleOptimizerConfig
import com.dialbird.app.data.sync.PlaybackActivityGate
import com.dialbird.app.player.DeviceMemoryTier
import com.dialbird.app.player.DeviceProfile
import com.dialbird.app.player.DynamicAdaptiveLoadControl
import com.dialbird.app.player.ExternalPlayerLauncher
import com.dialbird.app.player.LiveBufferProfile
import com.dialbird.app.recording.AutoDvrRuleEvaluator
import com.dialbird.app.recording.MultipartTimeline
import com.dialbird.app.recording.ProviderQuota
import com.dialbird.app.recording.Recording
import com.dialbird.app.recording.RecordingDetailCodes
import com.dialbird.app.recording.RecordingScheduler
import com.dialbird.app.recording.SharedNasDvrIndex
import com.dialbird.app.recording.SharedNasRecordingEntry
import com.dialbird.app.recording.SmbEncryptionRequiredException
import com.dialbird.app.recording.SmbRecordingStorage
import com.dialbird.app.recording.SmbSharedDvrIndex
import com.dialbird.app.recording.finalizeOpenHlsPlaylistsInDir
import com.dialbird.app.reminder.ForegroundReminderCoordinator
import com.dialbird.app.sports.FeedHealthStore
import com.dialbird.app.sports.GameEventItem
import com.dialbird.app.sports.GuideSummaryCache
import com.dialbird.app.sports.SportsChannelMatcher
import com.dialbird.app.sports.TeamCompetitor
import com.dialbird.app.ui.settings.hasMeaningfulRedactedFeedback
import com.dialbird.app.ui.settings.redactFeedbackText
import com.hierynomus.mssmb2.SMB2Dialect
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okhttp3.FormBody
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import com.dialbird.app.testing.DialbirdGlobalStateRule
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.nio.charset.Charset
import java.nio.file.Files
import java.security.GeneralSecurityException
import java.security.KeyStoreException
import java.security.ProviderException
import java.security.UnrecoverableKeyException
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import javax.crypto.AEADBadTagException

class Astra62AuditRegressionTest {

    @get:Rule
    val globalState = DialbirdGlobalStateRule()

    @After
    fun tearDown() {
        StreamUrlResolver.setStrictHttpsCredentialsEnabled(false)
        StreamUrlResolver.resetConfiguredSecretsForTest()
        ForegroundReminderCoordinator.registerForegroundHandler(null)
        ForegroundReminderCoordinator.activeBannerReminderId = null
    }

    // #1: SMB3 strict dialect restriction & encryption classification
    @Test
    fun smb3StrictConfig_restrictsToSmb3xDialects_andClassifiesEncryptionRequired() {
        val strictCfg = SmbRecordingStorage.buildSmbConfig(encryptData = true)
        assertTrue(strictCfg.isEncryptData)
        assertTrue(strictCfg.supportedDialects.all { it.isSmb3x })
        assertTrue(SMB2Dialect.SMB_3_1_1 in strictCfg.supportedDialects)
        assertFalse(SMB2Dialect.SMB_2_1 in strictCfg.supportedDialects)

        val err = SmbEncryptionRequiredException("Server negotiated SMB2_1 without encryption")
        assertEquals("ENCRYPTION_REQUIRED", SmbRecordingStorage.classifyTestErrorCode(err, allowFallback = false))
        assertEquals("ENCRYPTION_REQUIRED", SmbRecordingStorage.classifyTestErrorCode(err, allowFallback = true))
    }

    // #2: Keystore permanent corruption classifier never wipes on transient errors
    @Test
    fun credentialStore_keysetCorruptionClassifier_distinguishesPermanentVsTransient() {
        assertFalse(CredentialStore.isPermanentKeysetCorruption(UnrecoverableKeyException("Transient keystore lock")))
        assertFalse(CredentialStore.isPermanentKeysetCorruption(KeyStoreException("Keymaster busy")))
        assertFalse(CredentialStore.isPermanentKeysetCorruption(ProviderException("AndroidKeyStore unavailable")))
        assertFalse(CredentialStore.isPermanentKeysetCorruption(IOException("Disk EBUSY")))
        assertFalse(CredentialStore.isPermanentKeysetCorruption(GeneralSecurityException("Generic transient failure")))
        assertFalse(CredentialStore.isPermanentKeysetCorruption(javax.crypto.NoSuchPaddingException("Provider hiccup")))

        assertTrue(CredentialStore.isPermanentKeysetCorruption(AEADBadTagException("Tag mismatch")))
        assertTrue(CredentialStore.isPermanentKeysetCorruption(GeneralSecurityException("cannot decrypt keyset")))
        class FakeInvalidProtocolBufferException(msg: String) : IOException(msg)
        assertTrue(CredentialStore.isPermanentKeysetCorruption(FakeInvalidProtocolBufferException("Truncated protobuf")))
    }

    // #3: Deterministic SMB targetId isolates old NAS rows from newly configured shares
    @Test
    fun smbTargetId_normalizesHostAndShare_andIsolatesDifferentShares() {
        val cfgA1 = SmbDvrConfig(enabled = true, host = "192.168.1.50", share = "Recordings")
        val cfgA2 = SmbDvrConfig(enabled = false, host = "192.168.1.50:445", share = "recordings")
        val cfgB = SmbDvrConfig(enabled = true, host = "192.168.1.60", share = "Recordings")
        val cfgC = SmbDvrConfig(enabled = true, host = "[fd12::1]", share = "DVR")
        val cfgCExpanded = SmbDvrConfig(enabled = true, host = "fd12:0:0:0:0:0:0:1", share = "dvr")

        val idA1 = SmbRecordingStorage.computeTargetId(cfgA1)
        val idA2 = SmbRecordingStorage.computeTargetId(cfgA2)
        val idB = SmbRecordingStorage.computeTargetId(cfgB)
        val idC1 = SmbRecordingStorage.computeTargetId(cfgC)
        val idC2 = SmbRecordingStorage.computeTargetId(cfgCExpanded)

        assertNotNull(idA1)
        assertEquals(idA1, idA2)
        assertNotEquals(idA1, idB)
        assertEquals(idC1, idC2)

        val rec = Recording(
            channelId = "ch_1",
            sourceId = "src_1",
            channelTitle = "CBS",
            groupKey = "Local",
            feedKey = "cbs",
            title = "Game",
            startMs = 1000L,
            endMs = 2000L,
            smbRelativePath = "Dialbird\\game.ts",
            smbTargetId = idA1,
        )
        assertTrue(rec.matchesSmbConfig(cfgA1))
        assertTrue(rec.matchesSmbConfig(cfgA2))
        assertFalse(rec.matchesSmbConfig(cfgB))
        assertFalse(rec.copy(smbTargetId = null).matchesSmbConfig(cfgA1))
    }

    // #4: StalkerPortal auth recursion guard terminates on do_auth 401 & get_profile "Authorization failed."
    @Test
    fun stalkerPortal_authFailureDuringConnectDoesNotRecurseInfinitely() {
        fun extractAction(req: Request): String {
            val fromQuery = req.url.queryParameter("action").orEmpty()
            if (fromQuery.isNotEmpty()) return fromQuery
            val fb = req.body as? FormBody ?: return ""
            for (i in 0 until fb.size) {
                if (fb.name(i) == "action") return fb.value(i)
            }
            return ""
        }

        val authCalls = AtomicInteger(0)
        val http = OkHttpClient.Builder().addInterceptor { chain ->
            val req = chain.request()
            val action = extractAction(req)
            val body = when (action) {
                "handshake" -> """{"js":{"token":"tok123"}}"""
                "do_auth" -> {
                    authCalls.incrementAndGet()
                    "Authorization failed."
                }
                else -> """{"js":{}}"""
            }
            val code = if (action == "do_auth") 401 else 200
            Response.Builder()
                .request(req)
                .protocol(Protocol.HTTP_1_1)
                .code(code)
                .message(if (code == 401) "Unauthorized" else "OK")
                .body(body.toResponseBody())
                .build()
        }.build()

        val portal = StalkerPortal(
            secrets = SourceSecrets(
                portalUrl = "https://portal.example.com/c/",
                portalMac = "00:1A:79:11:22:33",
                portalUser = "user1",
                portalPassword = "bad",
            ),
            agent = "DialbirdTest/1.0",
            http = http,
        )
        try {
            runBlocking { portal.connectAsync() }
            fail("Expected IOException on 401 do_auth failure")
        } catch (_: IOException) {
            assertEquals(1, authCalls.get())
        }

        // Also test HTTP 200 "Authorization failed." on get_profile during connect()
        val profileCalls = AtomicInteger(0)
        val http200AuthFail = OkHttpClient.Builder().addInterceptor { chain ->
            val req = chain.request()
            val action = extractAction(req)
            val body = when (action) {
                "handshake" -> """{"js":{"token":"tok123"}}"""
                "get_profile" -> {
                    profileCalls.incrementAndGet()
                    "Authorization failed."
                }
                else -> """{"js":{}}"""
            }
            Response.Builder()
                .request(req)
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("OK")
                .body(body.toResponseBody())
                .build()
        }.build()
        val portal2 = StalkerPortal(
            secrets = SourceSecrets(portalUrl = "https://portal.example.com/c/", portalMac = "00:1A:79:11:22:33"),
            agent = "DialbirdTest/1.0",
            http = http200AuthFail,
        )
        try {
            runBlocking { portal2.connectAsync() }
            fail("Expected IOException on 200 Authorization failed. during get_profile")
        } catch (_: IOException) {
            assertEquals(1, profileCalls.get())
        }
    }

    // #5 & #11: CastTargetRef round-trip & sender-side DNS destination guard
    @Test
    fun castTargetRef_andDnsDestinationGuard_workAsExpected() {
        val ref = CastTargetRef(
            type = "catchup",
            channelId = "ch_espn",
            sourceId = "src_1",
            programStartEpochSec = 1_750_000_000L,
            gameId = "g_123",
            originTeamKey = "nba:lal",
        )
        val decoded = Json.decodeFromString<CastTargetRef>(Json.encodeToString(ref))
        assertEquals(ref, decoded)

        val publicPayload = CastMediaPayload(
            url = "https://cdn.example.com/live/stream.m3u8",
            contentType = "application/x-mpegurl",
            isLive = true,
            title = "ESPN",
            subtitle = "Live",
            artworkUrl = "https://lan-art.example.com/logo.png",
            targetRef = ref,
        )
        val resolver: (String) -> Array<InetAddress> = { host ->
            when (host) {
                "cdn.example.com" -> arrayOf(InetAddress.getByName("93.184.216.34"))
                "lan-art.example.com" -> arrayOf(InetAddress.getByName("192.168.1.10"))
                "rebind.example.com" -> arrayOf(InetAddress.getByName("192.168.1.1"))
                "imds.example.com" -> arrayOf(InetAddress.getByName("169.254.169.254"))
                else -> arrayOf(InetAddress.getByName("93.184.216.34"))
            }
        }

        // Public stream with LAN artwork strips unsafe artwork but keeps public stream
        val checked = CastStreamPlanner.verifyResolvedDestinations(publicPayload, allowPrivateLan = false, dnsLookup = resolver)
        assertTrue(checked is CastPlanResult.Ready)
        assertEquals("", (checked as CastPlanResult.Ready).payload.artworkUrl)

        // DNS-to-LAN stream rejected when allowPrivateLan = false, allowed when allowPrivateLan = true
        val lanPayload = publicPayload.copy(url = "http://rebind.example.com/live/1.m3u8", artworkUrl = "")
        assertTrue(CastStreamPlanner.verifyResolvedDestinations(lanPayload, allowPrivateLan = false, dnsLookup = resolver) is CastPlanResult.Rejected)
        assertTrue(CastStreamPlanner.verifyResolvedDestinations(lanPayload, allowPrivateLan = true, dnsLookup = resolver) is CastPlanResult.Ready)

        // Cloud metadata IP always rejected even when allowPrivateLan = true
        val imdsPayload = publicPayload.copy(url = "http://imds.example.com/latest/meta-data", artworkUrl = "")
        assertTrue(CastStreamPlanner.verifyResolvedDestinations(imdsPayload, allowPrivateLan = true, dnsLookup = resolver) is CastPlanResult.Rejected)
    }

    // #12 / P0-08: Local content:// M3U playlists fail closed by default and require explicit LAN opt-in
    @Test
    fun localContentUriPlaylist_isTreatedAsPrivateLanCapable() {
        val localUri = "content://com.android.externalstorage.documents/document/primary:tv.m3u"
        assertFalse(
            StreamUrlResolver.isSourceConfiguredOnPrivateLan(
                SourceSecrets(playlistUrl = localUri),
            ),
        )
        assertTrue(
            StreamUrlResolver.isSourceConfiguredOnPrivateLan(
                SourceSecrets(playlistUrl = localUri, allowPrivateLanForLocalPlaylist = true),
            ),
        )
    }

    // #15: Dynamic Strict HTTPS opt-in blocks HTTP credentials & HTTPS->HTTP downgrades without client rebuild
    @Test
    fun strictHttpsOptIn_dynamicallyEnforcesTransportAndRedirectDowngrades() {
        val httpsSecret = SourceSecrets(
            xtreamBaseUrl = "https://secure.example.com",
            xtreamUsername = "secUser",
            xtreamPassword = "secPassWord99",
        )
        StreamUrlResolver.updateActiveConfiguredSecrets(listOf(httpsSecret))

        // Default OFF preserves HTTP IPTV compatibility
        StreamUrlResolver.setStrictHttpsCredentialsEnabled(false)
        assertTrue(StreamUrlResolver.isSafePlaybackOrProviderTransport("http://edge.example.com/live/secUser/secPassWord99/1.ts"))

        // Opt-in ON blocks cleartext credentialed HTTP immediately
        StreamUrlResolver.setStrictHttpsCredentialsEnabled(true)
        assertFalse(StreamUrlResolver.isSafePlaybackOrProviderTransport("http://edge.example.com/live/secUser/secPassWord99/1.ts"))
        assertTrue(StreamUrlResolver.isSafePlaybackOrProviderTransport("https://edge.example.com/live/secUser/secPassWord99/1.ts"))

        // Dynamic SafeRedirectAndSsrfInterceptor blocks HTTPS->HTTP downgrade when toggle flips ON
        val publicDns = IptvHttpClient.CachedIpv4FirstDns(
            upstreamDns = object : okhttp3.Dns {
                override fun lookup(hostname: String): List<InetAddress> = listOf(InetAddress.getByName("93.184.216.34"))
            }
        )
        val client = OkHttpClient.Builder()
            .followRedirects(false)
            .followSslRedirects(false)
            .addInterceptor(IptvHttpClient.SafeRedirectAndSsrfInterceptor(dns = publicDns))
            .addInterceptor { chain ->
                val url = chain.request().url.toString()
                if (url.startsWith("https://")) {
                    Response.Builder()
                        .request(chain.request())
                        .protocol(Protocol.HTTP_1_1)
                        .code(302)
                        .message("Found")
                        .header("Location", "http://edge.example.com/live/1.m3u8")
                        .body("".toResponseBody())
                        .build()
                } else {
                    Response.Builder()
                        .request(chain.request())
                        .protocol(Protocol.HTTP_1_1)
                        .code(200)
                        .message("OK")
                        .body("OK".toResponseBody())
                        .build()
                }
            }
            .build()

        // Toggle ON -> downgrade blocked
        try {
            client.newCall(Request.Builder().url("https://secure.example.com/live/1.m3u8").build()).execute().close()
            fail("Expected HTTPS->HTTP downgrade to be blocked when Strict HTTPS is enabled")
        } catch (_: IOException) {
            // Expected
        }
        // Toggle OFF -> same live client allows downgrade
        StreamUrlResolver.setStrictHttpsCredentialsEnabled(false)
        client.newCall(Request.Builder().url("https://secure.example.com/live/1.m3u8").build()).execute().use { resp ->
            assertEquals(200, resp.code)
        }
    }

    // #16: Full-line sensitive HTTP header & Bearer redaction
    @Test
    fun feedbackRedaction_stripsFullHeaderLinesAndBearerTokens() {
        val raw = """
            Playback failed!
            Authorization: Bearer eyJhbGciOiJIUzI1NiJ9.secretPayload.sig123
            Cookie: session_id=abc999; token=xyz888
            X-API-Key: my-super-secret-key
            bearer anotherToken12345
        """.trimIndent()
        val redacted = redactFeedbackText(raw)
        assertFalse("eyJhbGciOiJIUzI1NiJ9" in redacted)
        assertFalse("secretPayload" in redacted)
        assertFalse("abc999" in redacted)
        assertFalse("xyz888" in redacted)
        assertFalse("my-super-secret-key" in redacted)
        assertFalse("anotherToken12345" in redacted)
        assertTrue(hasMeaningfulRedactedFeedback("Playback failed after channel switch"))
        assertFalse(hasMeaningfulRedactedFeedback(redactFeedbackText("Authorization: Bearer secretToken123")))
        assertFalse(hasMeaningfulRedactedFeedback(redactFeedbackText("Cookie: session_id=abc999; token=xyz888")))
    }

    // #17, #19, #20, #43: Encrypted Extra EPG backup, compact JSON / default filtering, ID collisions, typed exceptions
    @Test
    fun backupCodec_protectsExtraEpgUrls_filtersDefaults_andRejectsIdCollisions() {
        val store = InMemorySecretStore()
        store.setExtraEpgUrl("xepg_1", "https://guide.example.com/xmltv?token=superSecretToken123")
        val extra = ExtraEpgSourceEntity(id = "xepg_1", name = "My Guide", epgUrl = "", enabled = true)
        val defaultPref = ChannelPrefEntity(channelId = "ch_default")
        val customPref = ChannelPrefEntity(channelId = "ch_custom", customSortOrder = 2)
        assertTrue(defaultPref.isDefault())
        assertFalse(customPref.isDefault())

        // Sanitized export redacts credentialed Extra EPG URL and omits default channelPrefs
        val sanitized = ConfigBackupCodec.exportJson(
            sources = emptyList(),
            secretProvider = store,
            favoriteIds = emptyList(),
            groupPrefs = emptyList(),
            channelPrefs = listOf(defaultPref, customPref),
            myTeams = emptyList(),
            settings = BackupPlaybackSettings(strictHttpsCredentials = true),
            includeCredentials = false,
            extraEpgSources = listOf(extra),
        )
        assertFalse("superSecretToken123" in sanitized)
        val decodedSanitized = ConfigBackupCodec.decodeJson(sanitized, allowPlaintextCredentials = false)
        assertEquals(listOf("ch_custom"), decodedSanitized.channelPrefs.map { it.channelId })
        assertEquals(listOf("ch_default"), decodedSanitized.resetChannelPrefIds)
        // Compact JSON (no pretty indentation)
        assertFalse("\n  " in sanitized)

        // Encrypted export preserves Extra EPG URL + strictHttpsCredentials
        val enc = ConfigBackupCodec.encryptExport(ConfigBackupCodec.exportJson(
            sources = emptyList(),
            secretProvider = store,
            favoriteIds = emptyList(),
            groupPrefs = emptyList(),
            channelPrefs = listOf(defaultPref, customPref),
            myTeams = emptyList(),
            settings = BackupPlaybackSettings(strictHttpsCredentials = true),
            includeCredentials = true,
            extraEpgSources = listOf(extra),
        ), "café测试1234!")
        val decoded = ConfigBackupCodec.decodeJson(enc, passphrase = "café测试1234!", allowPlaintextCredentials = false)
        assertEquals("https://guide.example.com/xmltv?token=superSecretToken123", decoded.extraEpgSources.single().epgUrl)
        assertEquals(true, decoded.settings.strictHttpsCredentials)

        // Colliding playlist source ID and extra EPG source ID -> typed BackupValidationException
        val collidingJson = """
            {
              "app":"Dialbird",
              "schemaVersion":5,
              "exportedAtEpochSec":1700000000,
              "includesCredentials":false,
              "settings":{},
              "favoriteChannelIds":[],
              "sources":[{"id":"shared_id","name":"Src"}],
              "extraEpgSources":[{"id":"shared_id","name":"EPG"}]
            }
        """.trimIndent()
        try {
            ConfigBackupCodec.decodeJson(collidingJson, allowPlaintextCredentials = false)
            fail("Expected COLLIDING_SOURCE_AND_EPG_ID exception")
        } catch (e: BackupValidationException) {
            assertEquals(BackupValidationError.COLLIDING_SOURCE_AND_EPG_ID, e.code)
        }
    }

    // #23 & #24: IPv6 canonicalization & HDHomeRun IPv6 authority parsing
    @Test
    fun lanIpAndHdHomeRun_handleIpv6UlaAuthoritiesCleanly() {
        assertEquals("fd12::1", LanOnboardingServer.canonicalizeLanIp(InetAddress.getByName("fd12:0:0:0:0:0:0:1")))
        assertEquals("192.168.1.50", LanOnboardingServer.canonicalizeLanIp(InetAddress.getByName("192.168.1.50")))

        assertEquals("[fd12::40]", HdHomeRunClient.normalizeHost("fd12:0:0:0:0:0:0:40"))
        assertEquals("[fd12::40]:8080", HdHomeRunClient.normalizeHost("[fd12:0:0:0:0:0:0:40]:8080"))
        assertEquals("192.168.1.40:5004", HdHomeRunClient.normalizeHost("http://192.168.1.40:5004/lineup.json"))
        assertTrue(HdHomeRunClient.isValidLanHost("[fd12::40]"))
        assertFalse(HdHomeRunClient.isValidLanHost("[2001:4860:4860::8888]"))
    }

    // #27: XMLTV UTF-16LE/BE & ISO-8859-1 encoding detection
    @Test
    fun xmltvParser_decodesUtf16BomAndIso88591DeclaredEncoding() {
        val nowSec = System.currentTimeMillis() / 1000L
        val fmt = java.time.format.DateTimeFormatter.ofPattern("yyyyMMddHHmmss").withZone(java.time.ZoneOffset.UTC)
        val start = fmt.format(java.time.Instant.ofEpochSecond(nowSec - 60)) + " +0000"
        val stop = fmt.format(java.time.Instant.ofEpochSecond(nowSec + 3600)) + " +0000"

        val utf16Xml = """<?xml version="1.0" encoding="UTF-16"?><tv><programme channel="espn" start="$start" stop="$stop"><title>Fútbol Live</title></programme></tv>"""
        val utf16Out = ByteArrayOutputStream().apply {
            write(byteArrayOf(0xFF.toByte(), 0xFE.toByte())) // UTF-16LE BOM
            write(utf16Xml.toByteArray(Charsets.UTF_16LE))
        }
        val utf16Rows = mutableListOf<EpgProgramEntity>()
        XmltvStreamParser.parseAndStreamBatches(
            source = Buffer().write(utf16Out.toByteArray()),
            sourceId = "s1",
            activeTvgIdsLower = setOf("espn"),
            windowStartEpochSec = nowSec - 3600,
            windowEndEpochSec = nowSec + 7200,
        ) { utf16Rows.addAll(it) }
        assertEquals("Fútbol Live", utf16Rows.single().title)

        val latin1Xml = """<?xml version="1.0" encoding="ISO-8859-1"?><tv><programme channel="espn" start="$start" stop="$stop"><title>Café Night</title></programme></tv>"""
        val latin1Rows = mutableListOf<EpgProgramEntity>()
        XmltvStreamParser.parseAndStreamBatches(
            source = Buffer().write(latin1Xml.toByteArray(Charset.forName("ISO-8859-1"))),
            sourceId = "s1",
            activeTvgIdsLower = setOf("espn"),
            windowStartEpochSec = nowSec - 3600,
            windowEndEpochSec = nowSec + 7200,
        ) { latin1Rows.addAll(it) }
        assertEquals("Café Night", latin1Rows.single().title)
    }

    // #28: GuideSummaryCache single-winner fallback & supplying-source offset
    @Test
    fun guideSummaryCache_appliesSupplyingSourceOffsetAndSingleFallbackWinner() {
        val srcA = PlaylistSourceEntity("src_a", "A", SourceType.M3U_PLAYLIST.name, "RAW_PROVIDER_SMART_FILTER", priority = 1, epgOffsetMinutes = 0, enabled = true)
        val srcB = PlaylistSourceEntity("src_b", "B", SourceType.M3U_PLAYLIST.name, "RAW_PROVIDER_SMART_FILTER", priority = 2, epgOffsetMinutes = 60, enabled = true)
        val srcDisabled = PlaylistSourceEntity("src_off", "Off", SourceType.M3U_PLAYLIST.name, "RAW_PROVIDER_SMART_FILTER", priority = 0, epgOffsetMinutes = -60, enabled = false)
        val ch = ChannelEntity(channelId = "ch_a", sourceId = "src_a", title = "ESPN", tvgIdLower = "espn.us", streamRef = "https://cdn.example.com/1.ts")
        val now = 1_700_005_000L
        val progs = listOf(
            EpgProgramEntity(sourceId = "src_off", tvgIdLower = "espn.us", startEpochSec = 1_700_000_000L, endEpochSec = 1_700_003_600L, title = "Disabled Src Show"),
            EpgProgramEntity(sourceId = "src_b", tvgIdLower = "espn.us", startEpochSec = 1_700_000_000L, endEpochSec = 1_700_003_600L, title = "Enabled Fallback Show"),
        )
        val resolved = GuideSummaryCache.resolveProgramsByChannel(
            channels = listOf(ch),
            programs = progs,
            channelPrefs = emptyMap(),
            sourcesById = listOf(srcA, srcB, srcDisabled).associateBy { it.id },
            windowStartSec = now - 3600L,
            windowEndSec = now + 7200L,
        )
        val item = resolved["ch_a"]!!.single()
        assertEquals("Enabled Fallback Show", item.title)
        // Supplying source src_b has +60m offset -> shifted +3600s
        assertEquals(1_700_003_600L, item.startEpochSec)
        assertEquals(1_700_007_200L, item.endEpochSec)
    }

    // #29: SportsChannelMatcher attachment cache updates live score/clock without staleness
    @Test
    fun sportsMatcher_attachmentCacheAppliesFreshScoreAndClock() {
        val ch = ChannelEntity(
            channelId = "ch_espn",
            sourceId = "s1",
            title = "ESPN HD",
            bucket = "US Sports",
            network = "ESPN",
            visibility = "visible",
            streamRef = "https://cdn.example.com/1.ts",
        )
        val src = PlaylistSourceEntity("s1", "S1", SourceType.M3U_PLAYLIST.name, "RAW_PROVIDER_SMART_FILTER")
        val idx = SportsChannelMatcher.CatalogIndex(
            channels = listOf(ch),
            sourcesById = mapOf("s1" to src),
            epgBySourceAndTvgIdLower = emptyMap(),
            epgByTvgIdLower = emptyMap(),
            replays = emptyList(),
        )
        val matcher = SportsChannelMatcher(
            myTeams = emptyList(),
            dmaDirectory = emptyMap(),
            feedHealthStore = FeedHealthStore(),
            allMetros = emptyList(),
        )
        val gameQ1 = GameEventItem(
            gameId = "g1",
            league = "nba",
            leagueLabel = "NBA",
            title = "Bulls at Knicks",
            startTs = 1_700_000_000L,
            isLive = true,
            statusDetail = "Q1 10:00",
            broadcastNetworks = listOf("ESPN"),
            homeTeam = TeamCompetitor(espnId = "1", name = "Knicks", shortName = "NYK", abbreviation = "NYK", location = "New York", nickname = "Knicks", score = "10"),
            awayTeam = TeamCompetitor(espnId = "2", name = "Bulls", shortName = "CHI", abbreviation = "CHI", location = "Chicago", nickname = "Bulls", score = "8"),
        )
        val attachment = matcher.matchFeeds(gameQ1, idx, nowMs = 1_700_000_500_000L)
        assertTrue(attachment.feeds.isNotEmpty())
        val gameQ4 = gameQ1.copy(
            statusDetail = "Q4 01:12",
            homeTeam = gameQ1.homeTeam.copy(score = "98"),
            awayTeam = gameQ1.awayTeam.copy(score = "99"),
        )
        val applied = attachment.applyTo(gameQ4)
        assertEquals("Q4 01:12", applied.statusDetail)
        assertEquals("98", applied.homeTeam.score)
        assertEquals("99", applied.awayTeam.score)
        assertEquals(attachment.feeds, applied.feeds)
    }

    // #30, #31, #34: Device-wide 5-stream sweep, per-candidate trim isolation, owner-authoritative NAS merge
    @Test
    fun dvrSchedulerSweep_autoDvrPerCandidateTrims_andNasOwnerMonotonicity() {
        val intervals = (0 until 5).map { 1_000_000L to 4_600_000L }
        assertEquals(5, RecordingScheduler.peakConcurrentInWindow(intervals, 1_000_000L, 4_600_000L))
        assertEquals(ProviderQuota.DEVICE_LIMIT, RecordingScheduler.peakConcurrentInWindow(intervals, 2_000_000L, 3_000_000L))
        assertEquals(0, RecordingScheduler.peakConcurrentInWindow(intervals, 4_600_000L, 6_000_000L))

        // Per-candidate trims isolate start vs end trims
        val ch = ChannelEntity(channelId = "ch_1", sourceId = "src_1", title = "Sports", tvgIdLower = "espn", streamRef = "https://cdn.example.com/1.ts")
        val rule = AutoDvrRuleEntity(id = "r1", label = "All", ruleType = "KEYWORD", matchQuery = "Game")
        val existingMid = Recording(
            id = "rec_mid",
            channelId = "ch_1",
            sourceId = "src_1",
            channelTitle = "Sports",
            groupKey = "US Sports",
            feedKey = "espn",
            title = "Middle Show",
            startMs = 3_300_000L, // raw 3600s, pre 5m
            endMs = 7_800_000L,   // raw 7200s, post 10m
            prePaddingMinutes = 5,
            postPaddingMinutes = 10,
            status = Recording.SCHEDULED,
        )
        val progBefore = EpgProgramEntity(sourceId = "src_1", tvgIdLower = "espn", startEpochSec = 100L, endEpochSec = 3_600L, title = "Game Before")
        val progAfter = EpgProgramEntity(sourceId = "src_1", tvgIdLower = "espn", startEpochSec = 7_200L, endEpochSec = 10_800L, title = "Game After")
        val plan = AutoDvrRuleEvaluator.planNewProgramsToSchedule(
            rules = listOf(rule),
            upcomingPrograms = listOf(progBefore, progAfter),
            channels = listOf(ch),
            existingRecordings = listOf(existingMid),
            nowSec = 0L,
        )
        assertEquals(2, plan.candidates.size)
        val beforeTrim = plan.candidates[0].requiredTrims.single()
        val afterTrim = plan.candidates[1].requiredTrims.single()
        assertTrue(beforeTrim.trimStart && !beforeTrim.trimEnd)
        assertTrue(!afterTrim.trimStart && afterTrim.trimEnd)

        // NAS merge: local owner authoritative + terminal peer never regresses + PARTIAL detailCode
        val recId = UUID.randomUUID().toString()
        val peerId = UUID.randomUUID().toString()
        val partialId = UUID.randomUUID().toString()
        val localOwned = Recording(
            id = recId, channelId = "ch_1", sourceId = "src_1", channelTitle = "NBC",
            groupKey = "Local", feedKey = "nbc", title = "Owned", startMs = 1000L, endMs = 5000L,
            status = Recording.COMPLETE, smbRelativePath = "Dialbird\\owned.ts", smbTargetId = "tgt1",
        )
        val localPeerTerminal = Recording(
            id = peerId, channelId = "nas_shared:$peerId", sourceId = Recording.NAS_SHARED_SOURCE_ID,
            channelTitle = "ABC", groupKey = "Local", feedKey = "abc", title = "Peer",
            startMs = 1000L, endMs = 5000L, status = Recording.COMPLETE,
            smbRelativePath = "Dialbird\\peer.ts", smbTargetId = "tgt1",
        )
        val index = SharedNasDvrIndex(
            version = 1,
            updatedAtMs = 9000L,
            entries = listOf(
                SharedNasRecordingEntry(recId, "Owned", "NBC", startMs = 1000L, endMs = 5000L, status = Recording.ACTIVE, fileName = "owned.ts"),
                SharedNasRecordingEntry(peerId, "Peer", "ABC", startMs = 1000L, endMs = 5000L, status = Recording.ACTIVE, fileName = "peer.ts"),
                SharedNasRecordingEntry(partialId, "Partial Game", "FOX", startMs = 1000L, endMs = 5000L, status = Recording.PARTIAL, fileName = "partial.ts"),
            ),
        )
        val upserts = SmbSharedDvrIndex.planRemoteUpserts(
            localRecordings = listOf(localOwned, localPeerTerminal),
            index = index,
            subdir = "Dialbird",
            smbTargetId = "tgt1",
        )
        assertEquals(1, upserts.size)
        assertEquals(partialId, upserts.single().id)
        assertEquals(RecordingDetailCodes.PARTIAL, upserts.single().detailCode)
        assertEquals("tgt1", upserts.single().smbTargetId)
    }

    // #38 & #39: MultipartTimeline cumulative math & HLS EVENT -> VOD finalization
    @Test
    fun multipartTimeline_andHlsEventFinalization_workCorrectly() {
        val timeline = MultipartTimeline(2)
        timeline.updatePartDuration(0, 120_000L)
        timeline.updatePartDuration(1, 180_000L)

        assertEquals(150_000L, timeline.cumulativePositionMsOrNull(1, 30_000L))
        assertEquals(300_000L, timeline.totalDurationMs(0L))
        assertEquals(1 to 40_000L, timeline.resolvePartAndOffset(160_000L))
        // Relative +60s jump from 90s in Part 0 crosses smoothly into 30s of Part 1
        assertEquals(1 to 30_000L, timeline.resolveRelativeJump(0, 90_000L, 60_000L))

        val tmpDir = Files.createTempDirectory("dialbird_hls_fin_test").toFile()
        try {
            val pl = File(tmpDir, "index.m3u8")
            pl.writeText(
                "#EXTM3U\n#EXT-X-VERSION:7\n#EXT-X-TARGETDURATION:6\n#EXT-X-PLAYLIST-TYPE:EVENT\n#EXT-X-MEDIA-SEQUENCE:0\n#EXTINF:6.000000,\nindex-0.ts\n"
            )
            finalizeOpenHlsPlaylistsInDir(tmpDir)
            val finalized = pl.readText()
            assertTrue("#EXT-X-PLAYLIST-TYPE:VOD" in finalized)
            assertFalse("#EXT-X-PLAYLIST-TYPE:EVENT" in finalized)
            assertTrue("#EXT-X-ENDLIST" in finalized)
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    // #41 & #42: Foreground reminder coordinator & exact AWS IPv6 IMDS /128 guard
    @Test
    fun foregroundReminderCoordinator_andExactAwsIpv6ImdsGuard() {
        var handledId = ""
        ForegroundReminderCoordinator.registerForegroundEntityHandler { rem ->
            handledId = rem.reminderId
            true
        }
        val rem = ReminderEntity(
            reminderId = "rem_42",
            title = "Tip-Off",
            subtitle = "ESPN",
            channelId = "ch_1",
            triggerEpochSec = 1_700_000_000L,
        )
        assertTrue(ForegroundReminderCoordinator.tryHandleInForeground(rem))
        assertEquals("rem_42", handledId)
        ForegroundReminderCoordinator.registerForegroundHandler(null)

        val imdsV6 = InetAddress.getByName("fd00:ec2::254")
        val unrelatedUla = InetAddress.getByName("fd00:ec2:1234::10")
        assertTrue(StreamUrlResolver.isBlockedSpecialAddress(imdsV6))
        assertFalse(StreamUrlResolver.isBlockedSpecialAddress(unrelatedUla))
        assertFalse(SmbRecordingStorage.isAllowedLanInetAddress(imdsV6))
        assertTrue(SmbRecordingStorage.isAllowedLanInetAddress(unrelatedUla))
    }

    // Perf #1: CatalogSortPolicy matches legacy multi-key sort order
    @Test
    fun catalogSortPolicy_sortsDeterministicallyWithoutBoxing() {
        val channels = listOf(
            ChannelEntity(channelId = "c3", sourceId = "s1", streamRef = "https://cdn.example.com/3.ts", title = "Bravo", bucket = "News", channelNumber = 10, sortOrder = 2, visibility = "visible"),
            ChannelEntity(channelId = "c1", sourceId = "s1", streamRef = "https://cdn.example.com/1.ts", title = "Alpha", bucket = "Sports", channelNumber = 5, sortOrder = 1, visibility = "visible"),
            ChannelEntity(channelId = "c2", sourceId = "s1", streamRef = "https://cdn.example.com/2.ts", title = "CustomFirst", bucket = "News", channelNumber = 99, sortOrder = 9, visibility = "visible"),
        )
        val groupPrefs = mapOf(
            "News" to GroupPrefEntity("News", hidden = false, sortOrder = 1),
            "Sports" to GroupPrefEntity("Sports", hidden = false, sortOrder = 2),
        )
        val chPrefs = mapOf(
            "c2" to ChannelPrefEntity(channelId = "c2", customSortOrder = 1),
        )
        val (sorted, buckets) = CatalogSortPolicy.filterAndSortVisible(
            allEnabled = channels,
            hiddenGroups = emptySet(),
            groupPrefs = groupPrefs,
            channelPrefs = chPrefs,
            parent = ParentRules(),
            sourcePriorityById = emptyMap(),
        )
        assertEquals(listOf("c2", "c3", "c1"), sorted.map { it.channelId })
        assertEquals(listOf("News", "Sports"), buckets)
    }

    // Perf #2 & #28: StartupCatalogCache removes 60s stale grace
    @Test
    fun startupCatalogCache_dropsExpiredProgramsImmediatelyWithoutStaleGrace() {
        val src = PlaylistSourceEntity("s1", "S1", SourceType.M3U_PLAYLIST.name, "RAW_PROVIDER_SMART_FILTER")
        val ch = ChannelEntity(channelId = "ch_1", sourceId = "s1", title = "News", tvgIdLower = "news", streamRef = "https://cdn.example.com/1.ts")
        val ended30sAgo = EpgProgramEntity(sourceId = "s1", tvgIdLower = "news", startEpochSec = 1_700_000_000L, endEpochSec = 1_700_003_600L, title = "Finished Show")
        val current = EpgProgramEntity(sourceId = "s1", tvgIdLower = "news", startEpochSec = 1_700_003_600L, endEpochSec = 1_700_007_200L, title = "Live Now")
        val snap = StartupCatalogCache.buildSnapshot(
            sources = listOf(src),
            visibleChannels = listOf(ch),
            buckets = listOf("News"),
            favoriteOrderIds = emptyList(),
            recentChannelIds = emptyList(),
            epgByChannelId = mapOf("ch_1" to listOf(ended30sAgo, current)),
            nowEpochSec = 1_700_003_590L,
        )
        val at30sLater = StartupCatalogCache.toEpgSummaryMap(snap, nowEpochSec = 1_700_003_630L)["ch_1"].orEmpty()
        assertEquals(listOf("Live Now"), at30sLater.map { it.title })
    }

    // v2.7.0: Country Channel Filter multi-signal detection & HDHomeRun passthrough
    @Test
    fun countryChannelFilter_detectsMultiSignalAndAvoidsFalsePositives() {
        val usGroup = ChannelEntity(channelId = "1", sourceId = "s1", streamRef = "x", title = "ESPN", rawGroup = "US| SPORTS", tvgIdLower = "espn")
        val frTitle = ChannelEntity(channelId = "2", sourceId = "s1", streamRef = "x", title = "FR: TF1 HD", rawGroup = "General", tvgIdLower = "tf1")
        val ukTvg = ChannelEntity(channelId = "3", sourceId = "s1", streamRef = "x", title = "BBC One", rawGroup = "Entertainment", tvgIdLower = "bbc1.uk")
        val flagChannel = ChannelEntity(channelId = "4", sourceId = "s1", streamRef = "x", title = "🇺🇸 Fox News", rawGroup = "News")
        val ambiguousEnglish = ChannelEntity(channelId = "5", sourceId = "s1", streamRef = "x", title = "IN THE NEWS", rawGroup = "IT ENTERTAINMENT")
        val untagged = ChannelEntity(channelId = "6", sourceId = "s1", streamRef = "x", title = "Local Weather", rawGroup = "Misc")
        val ota = ChannelEntity(channelId = "7", sourceId = "hdhr_1", streamRef = "x", title = "WLS-DT", rawGroup = "Antenna")

        assertEquals("US", CountryChannelFilter.detectCountry(usGroup))
        assertEquals("FR", CountryChannelFilter.detectCountry(frTitle))
        assertEquals("UK", CountryChannelFilter.detectCountry(ukTvg))
        assertEquals("US", CountryChannelFilter.detectCountry(flagChannel))
        // "IN" and "IT" followed only by spaces must NOT misclassify English titles/groups as India/Italy
        assertNull(CountryChannelFilter.detectCountry(ambiguousEnglish))
        assertNull(CountryChannelFilter.detectCountry(untagged))

        val usOnlyNoUntagged = CountryFilterConfig(allowedCountries = setOf("US"), includeUntagged = false)
        assertTrue(CountryChannelFilter.matches(usGroup, usOnlyNoUntagged))
        assertTrue(CountryChannelFilter.matches(flagChannel, usOnlyNoUntagged))
        assertFalse(CountryChannelFilter.matches(frTitle, usOnlyNoUntagged))
        assertFalse(CountryChannelFilter.matches(ukTvg, usOnlyNoUntagged))
        assertFalse(CountryChannelFilter.matches(untagged, usOnlyNoUntagged))
        // HDHomeRun local OTA channels always pass
        assertTrue(CountryChannelFilter.matches(ota, usOnlyNoUntagged, SourceType.HDHOMERUN.name))

        val usWithUntagged = CountryFilterConfig(allowedCountries = setOf("US"), includeUntagged = true)
        assertTrue(CountryChannelFilter.matches(untagged, usWithUntagged))
    }

    // v2.7.0: Non-destructive Title Optimizer & CatalogSortPolicy customTitle precedence
    @Test
    fun titleOptimizer_cleansTagsPreservesWordsAndRespectsCustomTitle() {
        val cfg = TitleOptimizerConfig(enabled = true, stripCountryPrefixes = true, words = TitleOptimizer.DEFAULT_WORDS)
        val compiled = TitleOptimizer.compile(cfg)
        assertEquals("ESPN", compiled.clean("US| ESPN HD (HEVC) [VIP]"))
        assertEquals("TF1", compiled.clean("🇫🇷 FR: TF1 4K UHD 1080p"))
        assertEquals("SHIELD TV", compiled.clean("UK - SHIELD TV FHD"))
        // Fallback prevents blank channel titles
        assertEquals("4K VIP", compiled.clean("4K VIP"))

        val ch1 = ChannelEntity(channelId = "c1", sourceId = "s1", streamRef = "x", title = "US| ESPN HD [VIP]", rawGroup = "US| SPORTS", bucket = "Sports")
        val ch2 = ChannelEntity(channelId = "c2", sourceId = "s1", streamRef = "x", title = "US| NBC 4K", rawGroup = "US| NEWS", bucket = "News")
        val ch3 = ChannelEntity(channelId = "c3", sourceId = "s1", streamRef = "x", title = "FR| TF1 HD", rawGroup = "FR| TV", bucket = "TV")
        val prefs = mapOf("c2" to ChannelPrefEntity(channelId = "c2", customTitle = "My Custom NBC"))
        val (visible, _) = CatalogSortPolicy.filterAndSortVisible(
            allEnabled = listOf(ch1, ch2, ch3),
            hiddenGroups = emptySet(),
            groupPrefs = emptyMap(),
            channelPrefs = prefs,
            countryFilter = CountryFilterConfig(allowedCountries = setOf("US"), includeUntagged = false),
            titleOptimizer = cfg,
            sourcePriorityById = emptyMap(),
        )
        // "ESPN" sorts before "My Custom NBC" alphabetically
        assertEquals(listOf("c1", "c2"), visible.map { it.channelId })
        assertEquals("My Custom NBC", visible.first { it.channelId == "c2" }.title)
        assertEquals("ESPN", visible.first { it.channelId == "c1" }.title)
        // Raw entity untouched
        assertEquals("US| ESPN HD [VIP]", ch1.title)
    }

    // v2.7.0: Conservative DeviceProfile, DynamicAdaptiveLoadControl & PlaybackActivityGate
    @Test
    fun deviceProfile_loadControl_andPlaybackGate_enforceSafetyBounds() {
        // 3 GB TV box with 128 MB heap cap -> LOW tier (conservative min)
        assertEquals(DeviceMemoryTier.LOW, DeviceProfile.computeTier(3L * 1024 * 1024 * 1024, 128))
        assertEquals(DeviceMemoryTier.STANDARD, DeviceProfile.computeTier(2L * 1024 * 1024 * 1024, 256))
        assertEquals(DeviceMemoryTier.HIGH, DeviceProfile.computeTier(6L * 1024 * 1024 * 1024, 512))

        val lowPolicy = DynamicAdaptiveLoadControl.computePolicy(
            isMultiView = false,
            multiViewTileCount = 1,
            isLiveContent = true,
            liveBufferProfile = LiveBufferProfile.EXTRA_LARGE,
            effectiveLiveBackBufferMs = 120_000,
            forwardCapBytes = DeviceProfile.media3ForwardBufferCapBytes(DeviceMemoryTier.LOW, 128L * 1024 * 1024),
            backCapBytes = DeviceProfile.media3BackBufferCapBytes(DeviceMemoryTier.LOW, 128L * 1024 * 1024),
        )
        assertTrue(lowPolicy.targetBufferBytes <= 36 * 1024 * 1024)
        // RAM-aligned live back-buffer cap: LOW (16 MiB) -> 16s, HIGH (48 MiB) -> 48s
        assertEquals(16_000_000L, lowPolicy.backBufferDurationUs)
        val highPolicy = DynamicAdaptiveLoadControl.computePolicy(
            isMultiView = false,
            multiViewTileCount = 1,
            isLiveContent = true,
            liveBufferProfile = LiveBufferProfile.NORMAL,
            effectiveLiveBackBufferMs = 120_000,
            forwardCapBytes = DeviceProfile.media3ForwardBufferCapBytes(DeviceMemoryTier.HIGH, 512L * 1024 * 1024),
            backCapBytes = DeviceProfile.media3BackBufferCapBytes(DeviceMemoryTier.HIGH, 512L * 1024 * 1024),
        )
        assertEquals(48_000_000L, highPolicy.backBufferDurationUs)

        // Single DynamicAdaptiveLoadControl updates policy without teardown
        val lc = DynamicAdaptiveLoadControl(lowPolicy)
        val vodPolicy = DynamicAdaptiveLoadControl.computePolicy(
            isMultiView = false,
            multiViewTileCount = 1,
            isLiveContent = false,
            liveBufferProfile = LiveBufferProfile.NORMAL,
            effectiveLiveBackBufferMs = 0,
            forwardCapBytes = 32 * 1024 * 1024,
            backCapBytes = 24 * 1024 * 1024,
        )
        lc.updatePolicy(vodPolicy)
        // H45: 56 MiB combined VOD cap (< 96 MiB) omits the 15s time-retained back buffer to prevent forward starvation
        assertEquals(0L, lc.currentPolicy().backBufferDurationUs)

        // PlaybackActivityGate cooldown
        PlaybackActivityGate.resetForTests()
        var nowMs = 10_000L
        PlaybackActivityGate.elapsedClockMs = { nowMs }
        assertFalse(PlaybackActivityGate.isPlaybackActiveOrRecent())
        PlaybackActivityGate.setLocalPlaybackActive(true)
        assertTrue(PlaybackActivityGate.isPlaybackActiveOrRecent())
        PlaybackActivityGate.setLocalPlaybackActive(false)
        nowMs = 25_000L
        assertTrue(PlaybackActivityGate.isPlaybackActiveOrRecent(30_000L))
        nowMs = 45_000L
        assertFalse(PlaybackActivityGate.isPlaybackActiveOrRecent(30_000L))
        PlaybackActivityGate.resetForTests()
    }

    // v2.7.0 D03/D05/D06/D13/D16/D17/D26/D29 regression coverage
    @Test
    fun v270AuditFixes_securityBackupEpgAndDvrRegressions() {
        // D06: IPv4-embedded IPv6 literal detection (NAT64 64:ff9b:: + IPv4-mapped)
        assertTrue(StreamUrlResolver.isEmbeddedIpv4Address(InetAddress.getByName("64:ff9b::192.168.1.10")))
        assertFalse(StreamUrlResolver.isEmbeddedIpv4Address(InetAddress.getByName("2606:4700:4700::1111")))

        // D05: ExternalPlayerLauncher blocks private LAN when allowPrivateLan=false
        val blockedReq = com.dialbird.app.data.config.ResolvedPlaybackRequest(
            url = "https://public.example.com/live.m3u8",
            userAgent = "Dialbird",
            allowPrivateLan = false,
        )
        assertEquals(
            ExternalPlayerLauncher.Result.BLOCKED_DESTINATION,
            ExternalPlayerLauncher.validateDestination(blockedReq) { arrayOf(InetAddress.getByName("192.168.1.25")) },
        )
        assertNull(
            ExternalPlayerLauncher.validateDestination(blockedReq) { arrayOf(InetAddress.getByName("93.184.216.34")) },
        )
        assertEquals(
            ExternalPlayerLauncher.Result.INVALID_STREAM,
            ExternalPlayerLauncher.validateDestination(blockedReq.copy(url = "jellyfin:a1", allowPrivateLan = true)) { error("Looked up $it") },
        )

        // D13: Reserved source IDs rejected
        assertTrue(ConfigBackupCodec.isReservedSourceId("nas_shared"))
        assertTrue(ConfigBackupCodec.isReservedSourceId("src__staging"))
        assertTrue(ConfigBackupCodec.isReservedSourceId("__stg__abc"))
        assertFalse(ConfigBackupCodec.isReservedSourceId("src_primary"))

        // D17: Winning-source EPG resolution prefers channel's own source, then lowest priority
        val ch = ChannelEntity(channelId = "c1", sourceId = "src_b", streamRef = "x", title = "ESPN", tvgIdLower = "espn.us")
        val sources = mapOf(
            "src_a" to PlaylistSourceEntity("src_a", "A", SourceType.M3U_PLAYLIST.name, "RAW_PROVIDER_SMART_FILTER", priority = 0),
            "src_b" to PlaylistSourceEntity("src_b", "B", SourceType.M3U_PLAYLIST.name, "RAW_PROVIDER_SMART_FILTER", priority = 5),
        )
        val winners = GuideSummaryCache.resolveWinningSourceByChannel(
            channels = listOf(ch),
            availableTvgSources = listOf(TvgSourcePair("espn.us", "src_a"), TvgSourcePair("espn.us", "src_b")),
            channelPrefs = emptyMap(),
            sourcesById = sources,
        )
        assertEquals("src_b", winners["c1"])

        // D29: Only progressive stream(-N).ts files are appendable; HLS segment_001.ts is NOT
        assertTrue(com.dialbird.app.recording.SavedRecordingDataSourceFactory.isAppendableProgressiveTsFile("stream.ts"))
        assertTrue(com.dialbird.app.recording.SavedRecordingDataSourceFactory.isAppendableProgressiveTsFile("Dialbird/rec1/stream-2.ts"))
        assertFalse(com.dialbird.app.recording.SavedRecordingDataSourceFactory.isAppendableProgressiveTsFile("Dialbird/rec1/seg_00001.ts"))

        // D26: MultipartTimeline fails closed (null) when prior part duration is unknown
        val tl = MultipartTimeline(longArrayOf(-1L, 60_000L))
        assertNull(tl.cumulativePositionMsOrNull(1, 5_000L))
        tl.updatePartDuration(0, 30_000L)
        assertEquals(35_000L, tl.cumulativePositionMsOrNull(1, 5_000L))
        tl.expandTo(3)
        assertEquals(3, tl.partCount)
    }

    // Round 3 All-Google Max-Effort Review Regressions (Security, Playback, DVR, Country/Title/Sort)
    @Test
    fun round3GoogleMaxReview_securityUrlIpv6TransportAndFeedbackRedaction() {
        // Backslash-@ parser-differential SSRF rejected in isSafeHttpUrl, ExternalPlayerLauncher, and CastStreamPlanner
        val backslashUrl = "http://127.0.0.1\\@public.example.com/live.ts"
        assertFalse(StreamUrlResolver.isSafeHttpUrl(backslashUrl))
        assertEquals(
            ExternalPlayerLauncher.Result.INVALID_STREAM,
            ExternalPlayerLauncher.validateDestination(
                com.dialbird.app.data.config.ResolvedPlaybackRequest(url = backslashUrl, userAgent = "Dialbird")
            ),
        )
        assertTrue(
            CastStreamPlanner.plan(
                rawUrl = backslashUrl,
                sourceType = SourceType.M3U_PLAYLIST,
                isLive = true,
                title = "Test",
            ) is CastPlanResult.Rejected
        )

        // RFC 8215 non-zero subnet & non-/96 NAT64 fail-closed + RFC 5214 ISATAP embedded IPv4 detection
        assertTrue(StreamUrlResolver.isBlockedSpecialAddress(InetAddress.getByName("64:ff9b:1:abcd::127.0.0.1")))
        assertTrue(StreamUrlResolver.isBlockedSpecialAddress(InetAddress.getByName("64:ff9b:1::a9fe:a9fe:0:0")))
        assertTrue(StreamUrlResolver.isBlockedSpecialAddress(InetAddress.getByName("2001:db8::5efe:169.254.169.254")))
        assertTrue(StreamUrlResolver.isPrivateLanAddress(InetAddress.getByName("2001:db8::5efe:192.168.1.50")))
        assertTrue(StreamUrlResolver.isEmbeddedIpv4Address(InetAddress.getByName("2001:db8::5efe:192.168.1.50")))

        // ExternalPlayerLauncher allows public RFC 6052 Well-Known NAT64 (64:ff9b::/96 -> public IPv4)
        // for IPv6-only mobile carriers (matching CastStreamPlanner, APP-P1-9), while still blocking
        // private-LAN NAT64 (when allowPrivateLan=false), IMDS NAT64, and non-NAT64 embedded IPv4 (ISATAP/6to4).
        val publicReq = com.dialbird.app.data.config.ResolvedPlaybackRequest(
            url = "https://public.example.com/live.m3u8",
            userAgent = "Dialbird",
            allowPrivateLan = false,
        )
        assertNull(
            "Public RFC 6052 Well-Known NAT64 must be allowed",
            ExternalPlayerLauncher.validateDestination(publicReq) {
                arrayOf(InetAddress.getByName("64:ff9b::8.8.8.8"))
            },
        )
        assertEquals(
            ExternalPlayerLauncher.Result.BLOCKED_DESTINATION,
            ExternalPlayerLauncher.validateDestination(publicReq) {
                arrayOf(InetAddress.getByName("64:ff9b::10.0.0.1"))
            },
        )
        assertEquals(
            ExternalPlayerLauncher.Result.BLOCKED_DESTINATION,
            ExternalPlayerLauncher.validateDestination(publicReq.copy(allowPrivateLan = true)) {
                arrayOf(InetAddress.getByName("64:ff9b::169.254.169.254"))
            },
        )
        assertEquals(
            ExternalPlayerLauncher.Result.BLOCKED_DESTINATION,
            ExternalPlayerLauncher.validateDestination(publicReq.copy(allowPrivateLan = true)) {
                arrayOf(InetAddress.getByName("2001:db8::5efe:8.8.8.8"))
            },
        )

        // Strict HTTPS rejects opaque >=16-char path tokens & credentialed Referer over http://
        StreamUrlResolver.setStrictHttpsCredentialsEnabled(true)
        assertFalse(StreamUrlResolver.isCredentialSafeTransport("http://cdn.example.com/a1b2c3d4e5f67890abcd/live.m3u8"))
        assertTrue(
            StreamUrlResolver.headersContainSensitiveMaterial(
                mapOf("Referer" to "https://portal.example.com/watch?token=abc123")
            )
        )
        assertFalse(
            StreamUrlResolver.headersContainSensitiveMaterial(
                mapOf("Referer" to "https://portal.example.com/player")
            )
        )

        // Cross-zone HLS/DASH manifest sub-request pivot from public rootOriginHost to private LAN IP is blocked
        val pivotDns = IptvHttpClient.CachedIpv4FirstDns(
            upstreamDns = object : okhttp3.Dns {
                override fun lookup(hostname: String): List<InetAddress> = when (hostname) {
                    "public-cdn.example.com" -> listOf(InetAddress.getByName("93.184.216.34"))
                    "lan-router.local" -> listOf(InetAddress.getByName("192.168.1.1"))
                    else -> listOf(InetAddress.getByName("93.184.216.34"))
                }
            }
        )
        val pivotClient = OkHttpClient.Builder()
            .followRedirects(false)
            .followSslRedirects(false)
            .addInterceptor(IptvHttpClient.SafeRedirectAndSsrfInterceptor(dns = pivotDns))
            .addInterceptor { chain ->
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body("OK".toResponseBody())
                    .build()
            }
            .build()
        val pivotReq = Request.Builder()
            .url("http://lan-router.local/admin")
            .tag(
                IptvHttpClient.OriginZonePolicy::class.java,
                IptvHttpClient.OriginZonePolicy(allowPrivateLan = true, rootOriginHost = "public-cdn.example.com"),
            )
            .build()
        try {
            pivotClient.newCall(pivotReq).execute().close()
            fail("Expected public-origin manifest sub-request pivoting to LAN IP to be blocked")
        } catch (_: IOException) {
            // Expected
        }

        // FeedbackDialog redacts quoted JSON credentials, SMB password, and 3-4 char secrets safely
        StreamUrlResolver.updateActiveConfiguredSecrets(
            allSecrets = listOf(SourceSecrets(xtreamBaseUrl = "https://x.example.com", xtreamUsername = "usr", xtreamPassword = "p@s")),
            smbDvrConfig = SmbDvrConfig(enabled = true, host = "192.168.1.10", share = "DVR", password = "NasSecretPassword9"),
        )
        val jsonLeak = """Error JSON: {"password": "mySecretValue", "apikey": "k998877"} smb=NasSecretPassword9 pin p@s in passport"""
        val redacted = redactFeedbackText(jsonLeak)
        assertFalse("mySecretValue" in redacted)
        assertFalse("k998877" in redacted)
        assertFalse("NasSecretPassword9" in redacted)
        assertFalse(" p@s " in redacted)
        assertTrue("passport" in redacted)

        // VodReplayCache SHA-256 fallback key never contains raw credentials
        val key = com.dialbird.app.player.VodReplayCache.sha256CacheKey("https://tv.example.com/movie/alice/supersecret/123.mp4")
        assertTrue(key.startsWith("vod_sha256:"))
        assertFalse("supersecret" in key)
    }

    @Test
    fun round3GoogleMaxReview_countryTitleSortLoadControlTimelineAndDeviceProfile() {
        // CountryChannelFilter: US-CA stays US, EU/UK symmetry, CH 7 & De Pelicula not false-matched, {US}, TÜRKİYE, unlisted flag
        assertEquals("US", CountryChannelFilter.detectFromGroup("US-CA | ABC 7"))
        assertEquals("US", CountryChannelFilter.detectFromGroup("US-IL: NBC Chicago"))
        assertEquals("CA", CountryChannelFilter.detectFromGroup("CA-NL: CBC"))
        assertEquals("UK", CountryChannelFilter.detectFromGroup("EU/UK: BBC One"))
        assertEquals("BBC One", CountryChannelFilter.stripLeadingCountryPrefix("EU/UK: BBC One"))
        assertNull(CountryChannelFilter.detectFromTitle("CH 7 News"))
        assertEquals("CH", CountryChannelFilter.detectFromTitle("CH| SRF 1"))
        assertNull(CountryChannelFilter.detectFromTitle("De Pelicula"))
        assertEquals("DE", CountryChannelFilter.detectFromTitle("DE Das Erste"))
        assertEquals("US", CountryChannelFilter.detectFromTitle("{US} ESPN"))
        assertEquals("TR", CountryChannelFilter.detectFromGroup("TÜRK\u0130YE | Spor"))
        // Unlisted ISO country flag (Iceland 🇮🇸) normalizes & is toggleable
        val icelandCh = ChannelEntity(channelId = "is1", sourceId = "s1", streamRef = "x", title = "\uD83C\uDDEE\uD83C\uDDF8 RUV")
        assertEquals("IS", CountryChannelFilter.detectCountry(icelandCh))
        assertEquals("IS", CountryChannelFilter.normalizeCode("IS"))
        assertTrue(CountryChannelFilter.matches(icelandCh, CountryFilterConfig(setOf("IS"), includeUntagged = false)))

        // TitleOptimizer: paired brackets, dangling separators, repeated separators, Unicode case, surrogate-safe truncation
        val opt = TitleOptimizer.compile(TitleOptimizerConfig(enabled = true, stripCountryPrefixes = true, words = TitleOptimizer.DEFAULT_WORDS + "Été"))
        assertEquals("ESPN (East)", opt.clean("US| ESPN (HD - East)"))
        assertEquals("ESPN (East)", opt.clean("US| ESPN (East - HD)"))
        assertEquals("ESPN | Sports", opt.clean("ESPN | HD | Sports"))
        assertEquals("BBC - News", opt.clean("BBC - 4K - News"))
        assertEquals("Spider-Man", opt.clean("Spider-Man HD"))
        assertEquals("Festival", opt.clean("ÉTÉ Festival"))
        val surrogateInput = "a".repeat(39) + "\uD83D\uDD25" // emoji spans indices 39..40
        val normWords = TitleOptimizer.normalizeWords(listOf(surrogateInput))
        assertEquals(1, normWords.size)
        assertFalse(Character.isHighSurrogate(normWords[0].last()))

        // CatalogSortPolicy enforces full ParentRules.allows(ch) even when called directly
        val blockedById = ChannelEntity(channelId = "adult_1", sourceId = "s1", streamRef = "x", title = "Late Night", bucket = "General")
        val allowedCh = ChannelEntity(channelId = "ok_1", sourceId = "s1", streamRef = "x", title = "News", bucket = "General")
        val parent = ParentRules(enabled = true, unlocked = false, channels = setOf("adult_1"))
        val (vis, _) = CatalogSortPolicy.filterAndSortVisible(
            allEnabled = listOf(blockedById, allowedCh),
            hiddenGroups = emptySet(),
            groupPrefs = emptyMap(),
            channelPrefs = emptyMap(),
            parent = parent,
            sourcePriorityById = emptyMap(),
        )
        assertEquals(listOf("ok_1"), vis.map { it.channelId })

        // DynamicAdaptiveLoadControl: VOD includes back-buffer headroom, no back-buffer livelock, shouldStartPlayback > 0 buffered
        val vodPol = DynamicAdaptiveLoadControl.computePolicy(
            isMultiView = false,
            multiViewTileCount = 1,
            isLiveContent = false,
            liveBufferProfile = LiveBufferProfile.NORMAL,
            effectiveLiveBackBufferMs = 0,
            forwardCapBytes = 32 * 1024 * 1024,
            backCapBytes = 24 * 1024 * 1024,
        )
        assertTrue(vodPol.targetBufferBytes > 32 * 1024 * 1024)
        val tinyAllocator = androidx.media3.exoplayer.upstream.DefaultAllocator(true, 1024 * 1024)
        val tinyPol = DynamicAdaptiveLoadControl.BufferPolicy(
            minBufferUs = 4_000_000L,
            maxBufferUs = 10_000_000L,
            bufferForPlaybackUs = 800_000L,
            bufferForPlaybackAfterRebufferUs = 2_000_000L,
            targetBufferBytes = 2 * 1024 * 1024,
            backBufferDurationUs = 15_000_000L,
            retainBackBufferFromKeyframe = true,
        )
        val lc = DynamicAdaptiveLoadControl(tinyPol, tinyAllocator)
        val pid = androidx.media3.exoplayer.analytics.PlayerId.UNSET
        lc.onPrepared(pid)
        // Fill allocator to targetBufferBytes (2 MiB) simulating retained back-buffer
        val a1 = tinyAllocator.allocate()
        val a2 = tinyAllocator.allocate()
        try {
            val zeroBufParams = androidx.media3.exoplayer.LoadControl.Parameters(
                pid,
                androidx.media3.common.Timeline.EMPTY,
                androidx.media3.exoplayer.source.MediaSource.MediaPeriodId(Any()),
                0L,
                0L,
                1.0f,
                true,
                false,
                androidx.media3.common.C.TIME_UNSET,
                androidx.media3.common.C.TIME_UNSET,
            )
            // Must allow emergency forward loading when bufferedDurationUs == 0 and back-buffer is enabled
            assertTrue(lc.shouldContinueLoading(zeroBufParams))
            // Must NOT start playback with 0ms forward buffer even though allocator is full
            assertFalse(lc.shouldStartPlayback(zeroBufParams))
        } finally {
            tinyAllocator.release(a1)
            tinyAllocator.release(a2)
        }

        // MultipartTimeline.resolveRelativeJump clamps non-last part to d-1, last part to d-1000, overflow-safe
        val tl = MultipartTimeline(longArrayOf(60_000L, 60_000L))
        assertEquals(0 to 59_500L, tl.resolveRelativeJump(0, 59_000L, 500L))
        assertEquals(1 to 59_000L, tl.resolveRelativeJump(1, 59_500L, Long.MAX_VALUE))

        // DeviceProfile overflow safety for Long.MAX_VALUE heap
        assertEquals(64 * 1024 * 1024, DeviceProfile.media3ForwardBufferCapBytes(DeviceMemoryTier.HIGH, Long.MAX_VALUE))
        assertEquals(48 * 1024 * 1024, DeviceProfile.media3BackBufferCapBytes(DeviceMemoryTier.HIGH, Long.MAX_VALUE))

        // Round 4 fixes:
        // 1. Hydrogen P2: session-N/ rotation marks earlier stream.ts non-appendable
        val tmpRecDir = Files.createTempDirectory("dialbird_chase_rot_test").toFile()
        try {
            val rootTs = File(tmpRecDir, "stream.ts").apply { writeBytes(ByteArray(188)) }
            assertTrue(com.dialbird.app.recording.SavedRecordingDataSourceFactory.isAppendableProgressiveTsFile(rootTs.absolutePath))
            val session1 = File(tmpRecDir, "session-1").apply { mkdirs() }
            val session1Ts = File(session1, "stream.ts").apply { writeBytes(ByteArray(188)) }
            assertFalse(com.dialbird.app.recording.SavedRecordingDataSourceFactory.isAppendableProgressiveTsFile(rootTs.absolutePath))
            assertTrue(com.dialbird.app.recording.SavedRecordingDataSourceFactory.isAppendableProgressiveTsFile(session1Ts.absolutePath))
        } finally {
            tmpRecDir.deleteRecursively()
        }

        // 2. Neon P1: MPEG-TS audio-only bitrate does not collapse video buffer target to 4 MiB
        assertEquals(
            0L,
            DynamicAdaptiveLoadControl.resolveEffectiveBitrateBps(
                listOf(
                    androidx.media3.common.C.TRACK_TYPE_VIDEO to 0L,
                    androidx.media3.common.C.TRACK_TYPE_AUDIO to 192_000L,
                )
            ),
        )
        assertEquals(
            8_192_000L,
            DynamicAdaptiveLoadControl.resolveEffectiveBitrateBps(
                listOf(
                    androidx.media3.common.C.TRACK_TYPE_VIDEO to 8_000_000L,
                    androidx.media3.common.C.TRACK_TYPE_AUDIO to 192_000L,
                )
            ),
        )

        // 3. Neon P2: FeedbackDialog redacts quoted Cookie & Digest Authorization headers to EOL without truncating
        val cookieAndDigest = """
            Failed playback
            Cookie: session="deadbeef1234"; auth_sig=998877665544
            Authorization: Digest username="alice", realm="iptv", nonce="dcd98b7102dd2f0e", response="6629fae49393a05397450978507c4ef1"
            {"Authorization": "Bearer jsonTok999", "note": "keepVisibleNote"}
        """.trimIndent()
        val redHeaders = redactFeedbackText(cookieAndDigest)
        assertFalse("deadbeef1234" in redHeaders)
        assertFalse("998877665544" in redHeaders)
        assertFalse("dcd98b7102dd2f0e" in redHeaders)
        assertFalse("6629fae49393a05397450978507c4ef1" in redHeaders)
        assertFalse("jsonTok999" in redHeaders)
        assertTrue("keepVisibleNote" in redHeaders)

        // 4. Neon P2: 3-4 char secrets do not false-match User-Agent: Dialbird/2.5 (Android)
        assertFalse(
            StreamUrlResolver.headersContainSensitiveMaterial(
                headers = mapOf("User-Agent" to StreamUrlResolver.DEFAULT_USER_AGENT),
                knownSecrets = listOf("bird", "2.5", "And"),
            )
        )
        assertTrue(
            StreamUrlResolver.headersContainSensitiveMaterial(
                headers = mapOf("User-Agent" to "bird"),
                knownSecrets = listOf("bird"),
            )
        )
    }
}
