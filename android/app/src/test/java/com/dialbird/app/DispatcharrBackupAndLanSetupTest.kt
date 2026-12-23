package com.dialbird.app

import com.dialbird.app.data.config.BackupPlaybackSettings
import com.dialbird.app.data.config.BackupValidationException
import com.dialbird.app.data.config.ConfigBackupCodec
import com.dialbird.app.data.config.InMemorySecretStore
import com.dialbird.app.data.config.LanOnboardingServer
import com.dialbird.app.data.config.SourceSecrets
import com.dialbird.app.data.config.SourceSubmissionBuild
import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.config.WebSourceSubmission
import com.dialbird.app.data.db.ClassificationMode
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.db.SourceType
import com.dialbird.app.ui.settings.compileActiveSecretMatchers
import com.dialbird.app.ui.settings.redactFeedbackText
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.time.ZoneId

/**
 * Package B (backup codec v8, LAN phone setup, feedback redaction) for Dispatcharr sources.
 * Fixtures are sanitized fakes only (192.168.1.50:9191, example names/credentials).
 */
class DispatcharrBackupAndLanSetupTest {
    private val base = "http://192.168.1.50:9191"
    private val zone: ZoneId = ZoneId.of("UTC")

    @After
    fun tearDown() {
        StreamUrlResolver.resetConfiguredSecretsForTest()
        StreamUrlResolver.setStrictHttpsCredentialsEnabled(false)
    }

    private fun dispatcharrSource() = PlaylistSourceEntity(
        id = "src_dsp_test",
        name = "Example Dispatcharr",
        sourceType = SourceType.DISPATCHARR.name,
        classificationMode = ClassificationMode.CURATED_PASSTHROUGH.name,
        priority = 0,
        maxConnections = 3,
        providerConnectionLimit = 5,
        includeUnmatchedGroups = true,
        includeSportsReplayVod = false,
        playlistEtag = "dsp1:" + "a".repeat(64),
    )

    private fun dispatcharrSecrets() = SourceSecrets(
        dispatcharrUrl = base,
        dispatcharrProfile = "Kids",
        xtreamUsername = "exampleuser",
        xtreamPassword = "examplepass-9001",
        configuredMaxConnections = null,
        streamStorageKey = "should-not-be-exported",
        epgCacheScope = "scope-not-exported",
    )

    private fun export(includeCredentials: Boolean): String {
        val store = InMemorySecretStore()
        val src = dispatcharrSource()
        store.setSecrets(src.id, dispatcharrSecrets())
        return ConfigBackupCodec.exportJson(
            sources = listOf(src),
            secretProvider = store,
            favoriteIds = listOf("ch_dsp_1"),
            groupPrefs = emptyList(),
            myTeams = emptyList(),
            settings = BackupPlaybackSettings(),
            includeCredentials = includeCredentials,
        )
    }

    @Test
    fun v8CredentialedBackupRoundTripsDispatcharrSourceAndSecrets() {
        assertEquals(10, ConfigBackupCodec.CURRENT_SCHEMA_VERSION)
        val json = export(includeCredentials = true)
        assertTrue(ConfigBackupCodec.containsSensitiveSecrets(json))

        val decoded = ConfigBackupCodec.decodeJson(json)
        assertEquals(8, decoded.schemaVersion)
        val entry = decoded.sources.single()
        assertEquals(SourceType.DISPATCHARR, SourceType.fromString(entry.sourceType))
        assertEquals(ClassificationMode.CURATED_PASSTHROUGH.name, entry.classificationMode)
        assertEquals(5, entry.providerConnectionLimit)
        val sec = assertNotNullSecrets(entry.secrets)
        assertEquals(base, sec.dispatcharrUrl)
        assertEquals("Kids", sec.dispatcharrProfile)
        assertEquals("exampleuser", sec.xtreamUsername)
        assertEquals("examplepass-9001", sec.xtreamPassword)
        assertNull("Auto connections must survive the round trip", sec.configuredMaxConnections)
        assertEquals("", sec.streamStorageKey)
        assertEquals("", sec.epgCacheScope)

        // Plaintext credentialed backups are refused where plaintext credentials are not allowed.
        try {
            ConfigBackupCodec.decodeJson(json, allowPlaintextCredentials = false)
            fail("plaintext credentialed backup must be rejected")
        } catch (_: BackupValidationException) {
        }
    }

    @Test
    fun v8EncryptedBackupRoundTripsDispatcharrSecrets() {
        val store = InMemorySecretStore()
        val src = dispatcharrSource()
        store.setSecrets(src.id, dispatcharrSecrets())
        val envelope = ConfigBackupCodec.encryptExport(ConfigBackupCodec.exportJson(
            sources = listOf(src),
            secretProvider = store,
            favoriteIds = emptyList(),
            groupPrefs = emptyList(),
            myTeams = emptyList(),
            settings = BackupPlaybackSettings(),
            includeCredentials = true,
        ), "example-passphrase")
        assertFalse(envelope.contains("examplepass-9001"))
        assertFalse(envelope.contains("192.168.1.50"))
        val decoded = ConfigBackupCodec.decodeJson(envelope, passphrase = "example-passphrase", allowPlaintextCredentials = false)
        val sec = assertNotNullSecrets(decoded.sources.single().secrets)
        assertEquals(base, sec.dispatcharrUrl)
        assertEquals("Kids", sec.dispatcharrProfile)
        assertEquals("examplepass-9001", sec.xtreamPassword)
    }

    @Test
    fun nonCredentialExportDropsDispatcharrSecretsAndStillDecodes() {
        val json = export(includeCredentials = false)
        assertFalse(json.contains("192.168.1.50"))
        assertFalse(json.contains("examplepass-9001"))
        assertFalse(ConfigBackupCodec.containsSensitiveSecrets(json))
        val decoded = ConfigBackupCodec.decodeJson(json, allowPlaintextCredentials = false)
        val entry = decoded.sources.single()
        assertEquals(SourceType.DISPATCHARR.name, entry.sourceType)
        assertNull(entry.secrets)
    }

    @Test
    fun olderSchemasStillDecodeAndNewerSchemaIsRejected() {
        val v7 = """{"app":"Dialbird","schemaVersion":7,"exportedAtEpochSec":1700000000,"includesCredentials":false,
            |"sources":[{"id":"src_m3u_1","name":"Example M3U","sourceType":"M3U_PLAYLIST","classificationMode":"RAW_PROVIDER_SMART_FILTER"}],
            |"favoriteChannelIds":[],"settings":{}}""".trimMargin()
        val decoded = ConfigBackupCodec.decodeJson(v7)
        assertEquals(7, decoded.schemaVersion)
        assertEquals(SourceType.M3U_PLAYLIST.name, decoded.sources.single().sourceType)

        // Older secrets JSON (no dispatcharr* keys) decodes with empty defaults.
        val v7WithSecrets = """{"app":"Dialbird","schemaVersion":7,"exportedAtEpochSec":1700000000,"includesCredentials":true,
            |"sources":[{"id":"src_m3u_1","name":"Example M3U","sourceType":"M3U_PLAYLIST","classificationMode":"RAW_PROVIDER_SMART_FILTER",
            |"secrets":{"playlistUrl":"https://example.com/list.m3u"}}],
            |"favoriteChannelIds":[],"settings":{}}""".trimMargin()
        val sec = assertNotNullSecrets(ConfigBackupCodec.decodeJson(v7WithSecrets).sources.single().secrets)
        assertEquals("", sec.dispatcharrUrl)
        assertEquals("", sec.dispatcharrProfile)

        for (v in 1..10) assertTrue("schema $v must be accepted", ConfigBackupCodec.isAcceptedSchemaVersion(v))
        assertFalse(ConfigBackupCodec.isAcceptedSchemaVersion(0))
        assertFalse(ConfigBackupCodec.isAcceptedSchemaVersion(11))
        val v11 = """{"app":"Dialbird","schemaVersion":11,"exportedAtEpochSec":1700000000,"includesCredentials":false,
            |"sources":[],"favoriteChannelIds":[],"settings":{}}""".trimMargin()
        try {
            ConfigBackupCodec.decodeJson(v11)
            fail("schema 11 must be rejected")
        } catch (_: BackupValidationException) {
        }
    }

    @Test
    fun containsSensitiveSecretsFlagsPlaintextDispatcharrUrl() {
        // Undecodable payload falls back to the field regex, which must include dispatcharrUrl.
        val raw = """{"schemaVersion":99,"sources":[{"secrets":{"dispatcharrUrl":"$base"}}]}"""
        assertTrue(ConfigBackupCodec.containsSensitiveSecrets(raw))
        // Decodable v8 payload carrying secrets.
        val decodable = """{"app":"Dialbird","schemaVersion":8,"exportedAtEpochSec":1700000000,"includesCredentials":false,
            |"sources":[{"id":"src_dsp_1","name":"Example Dispatcharr","sourceType":"DISPATCHARR","classificationMode":"CURATED_PASSTHROUGH",
            |"secrets":{"dispatcharrUrl":"$base"}}],"favoriteChannelIds":[],"settings":{}}""".trimMargin()
        assertTrue(ConfigBackupCodec.containsSensitiveSecrets(decodable))
    }

    // ---------------------------------------------------------------- LAN phone setup

    private fun build(sub: WebSourceSubmission, lang: String = "en"): SourceSubmissionBuild =
        LanOnboardingServer.buildSourceFromSubmission(sub, lang, zone) { "src_fixed" }

    private fun ok(result: SourceSubmissionBuild): SourceSubmissionBuild.Ok {
        assertTrue("expected Ok but was $result", result is SourceSubmissionBuild.Ok)
        return result as SourceSubmissionBuild.Ok
    }

    @Test
    fun dispatcharrPresetMapsToPassthroughSourceWithAutoConnections() {
        val res = ok(
            build(
                WebSourceSubmission(
                    preset = "dispatcharr",
                    dispatcharrUrl = "192.168.1.50:9191/output/m3u/Kids%20TV",
                    autoConnections = true,
                    maxConnections = 4,
                    // Fields that must be ignored for Dispatcharr:
                    classificationMode = "RAW_PROVIDER_SMART_FILTER",
                    includeUnmatchedGroups = false,
                    includeSportsReplayVod = true,
                    epgUrl = "https://example.com/other-epg.xml",
                    exportHeaderName = "X-Api-Key",
                    exportHeaderValue = "example-token",
                    playlistUrl = "https://example.com/list.m3u",
                ),
            ),
        )
        val e = res.entity
        assertEquals("src_fixed", e.id)
        assertEquals(SourceType.DISPATCHARR.name, e.sourceType)
        assertEquals(ClassificationMode.CURATED_PASSTHROUGH.name, e.classificationMode)
        assertEquals(0, e.priority)
        assertTrue(e.includeUnmatchedGroups)
        assertFalse(e.includeSportsReplayVod)
        assertNull(e.includedGroupsJson)
        assertEquals(com.dialbird.app.data.ingest.DispatcharrConnectionBudget.SERVER_MANAGED, e.maxConnections)
        assertEquals("Dispatcharr Server (LAN or remote)", e.name)

        val s = res.secrets
        assertEquals(base, s.dispatcharrUrl)
        assertEquals("Kids TV", s.dispatcharrProfile)
        assertNull(s.configuredMaxConnections)
        assertEquals("", s.xtreamUsername)
        assertEquals("", s.xtreamPassword)
        assertEquals("", s.epgUrl)
        assertEquals("", s.playlistUrl)
        assertEquals("", s.exportHeaderName)
        assertEquals("", s.exportHeaderValue)
        assertEquals("", s.xtreamBaseUrl)
        assertEquals("", s.hdhomerunHost)
    }

    @Test
    fun dispatcharrPresetWithXcCredentialsAndManualConnections() {
        val res = ok(
            build(
                WebSourceSubmission(
                    name = "Example Home TV",
                    preset = "Dispatcharr",
                    dispatcharrUrl = "$base/",
                    dispatcharrProfile = "  Sports  ",
                    xtreamUsername = " exampleuser ",
                    xtreamPassword = "examplepass-9001",
                    autoConnections = false,
                    maxConnections = 9,
                ),
                lang = "fr",
            ),
        )
        assertEquals("Example Home TV", res.entity.name)
        assertEquals(5, res.entity.maxConnections)
        assertEquals(5, res.secrets.configuredMaxConnections)
        assertEquals(base, res.secrets.dispatcharrUrl)
        assertEquals("Sports", res.secrets.dispatcharrProfile)
        assertEquals("exampleuser", res.secrets.xtreamUsername)
        assertEquals("examplepass-9001", res.secrets.xtreamPassword)
    }

    @Test
    fun dispatcharrPresetRejectsBadUrlAndHalfCredentials() {
        val badUrls = listOf("", "ftp://192.168.1.50:9191", "http://user:pw@192.168.1.50:9191", "http://169.254.169.254/")
        for (url in badUrls) {
            val r = build(WebSourceSubmission(preset = "dispatcharr", dispatcharrUrl = url))
            assertTrue("url should be rejected (case ${badUrls.indexOf(url)})", r is SourceSubmissionBuild.Rejected)
            assertEquals(
                "Enter a valid Dispatcharr URL, e.g. http://192.168.1.50:9191",
                (r as SourceSubmissionBuild.Rejected).error,
            )
        }
        val userOnly = build(WebSourceSubmission(preset = "dispatcharr", dispatcharrUrl = base, xtreamUsername = "exampleuser"))
        assertEquals(
            "Enter both the XC username and password, or leave both blank",
            (userOnly as SourceSubmissionBuild.Rejected).error,
        )
        val passOnly = build(WebSourceSubmission(preset = "dispatcharr", dispatcharrUrl = base, xtreamPassword = "examplepass"), lang = "es")
        assertTrue(passOnly is SourceSubmissionBuild.Rejected)
        assertFalse((passOnly as SourceSubmissionBuild.Rejected).error.startsWith("Enter"))

        // Strict-HTTPS mode never accepts XC credentials over cleartext http, but allows them over https.
        StreamUrlResolver.setStrictHttpsCredentialsEnabled(true)
        val strictHttp = build(
            WebSourceSubmission(preset = "dispatcharr", dispatcharrUrl = base, xtreamUsername = "exampleuser", xtreamPassword = "examplepass"),
        )
        assertTrue(strictHttp is SourceSubmissionBuild.Rejected)
        ok(
            build(
                WebSourceSubmission(
                    preset = "dispatcharr",
                    dispatcharrUrl = "https://tv.example.com/dispatcharr",
                    xtreamUsername = "exampleuser",
                    xtreamPassword = "examplepass",
                ),
            ),
        )
        // No-auth LAN use is unaffected by strict mode.
        ok(build(WebSourceSubmission(preset = "dispatcharr", dispatcharrUrl = base)))
    }

    @Test
    fun otherPresetsKeepPreviousMappingAndHdhrAcceptsBasePath() {
        val m3u = ok(
            build(
                WebSourceSubmission(
                    preset = "m3u",
                    playlistUrl = "https://example.com/list.m3u",
                    epgUrl = "https://example.com/epg.xml",
                    maxConnections = 3,
                    dispatcharrUrl = base,
                    dispatcharrProfile = "Kids",
                ),
            ),
        )
        assertEquals(SourceType.M3U_PLAYLIST.name, m3u.entity.sourceType)
        assertEquals(3, m3u.entity.maxConnections)
        assertEquals(3, m3u.secrets.configuredMaxConnections)
        assertEquals("https://example.com/epg.xml", m3u.secrets.epgUrl)
        assertEquals("", m3u.secrets.dispatcharrUrl)
        assertEquals("", m3u.secrets.dispatcharrProfile)

        val xtreamMissing = build(WebSourceSubmission(preset = "xtream", xtreamBaseUrl = "https://provider.example.com"))
        assertTrue(xtreamMissing is SourceSubmissionBuild.Rejected)

        val hdhr = ok(build(WebSourceSubmission(preset = "hdhomerun", hdhomerunHost = "http://192.168.1.50:9191/hdhr/")))
        assertEquals("192.168.1.50:9191/hdhr", hdhr.secrets.hdhomerunHost)
        val hdhrPublic = build(WebSourceSubmission(preset = "hdhomerun", hdhomerunHost = "203.0.113.7:9191/hdhr"))
        assertTrue(hdhrPublic is SourceSubmissionBuild.Rejected)

        assertTrue(build(WebSourceSubmission(preset = "plex")) is SourceSubmissionBuild.Rejected)
    }

    @Test
    fun fieldLengthsCoverDispatcharrFieldsAndSetupPageOffersDispatcharr() {
        val server = LanOnboardingServer(onAddSource = { _, _ -> "ok" }, onImportBackupJson = { "ok" })
        assertNull(server.validateSubmissionFieldLengths(WebSourceSubmission(preset = "dispatcharr", dispatcharrUrl = base, dispatcharrProfile = "Kids")))
        assertNotNull(server.validateSubmissionFieldLengths(WebSourceSubmission(dispatcharrUrl = "$base/" + "x".repeat(2048))))
        assertNotNull(server.validateSubmissionFieldLengths(WebSourceSubmission(dispatcharrProfile = "p".repeat(129))))
        assertNull(server.validateSubmissionFieldLengths(WebSourceSubmission(dispatcharrProfile = "p".repeat(128))))

        for ((lang, _) in LanOnboardingServer.SUPPORTED_LANGUAGES) {
            val html = server.buildSetupHtml(lang)
            assertTrue("missing dispatcharr option in $lang", html.contains("""<option value="dispatcharr">"""))
            assertTrue("missing dispatcharr fields in $lang", html.contains("""id="dispatcharrFields""""))
            assertTrue("missing dspAuto in $lang", html.contains("""id="dspAuto""""))
            assertTrue("missing autoConnections payload in $lang", html.contains("autoConnections:"))
            val draftIds = html.substringAfter("var DRAFT_IDS = [").substringBefore("];")
            assertTrue(draftIds.contains("'dspUrl'"))
            assertFalse("password must never be persisted in drafts", draftIds.contains("'dspPass'"))
        }
    }

    // ---------------------------------------------------------------- feedback redaction

    @Test
    fun feedbackRedactionRemovesDispatcharrXcCredentials() {
        val fullUrl = "stream failed: http://192.168.1.50:9191/live/exampleuser/examplepass-9001/123 (HTTP 502)"
        val cleanFull = redactFeedbackText(fullUrl, emptyList())
        assertFalse(cleanFull.contains("examplepass-9001"))
        assertFalse(cleanFull.contains("192.168.1.50"))

        // A bare path without scheme/host is caught by the active configured-secret matchers.
        StreamUrlResolver.updateActiveConfiguredSecrets(listOf(dispatcharrSecrets().copy(xtreamPassword = "examplepass-9001")))
        val barePath = "retry /live/exampleuser/examplepass-9001/123 failed"
        val cleanBare = redactFeedbackText(barePath, compileActiveSecretMatchers())
        assertFalse(cleanBare.contains("examplepass-9001"))
        assertFalse(cleanBare.contains("exampleuser"))
    }

    private fun assertNotNullSecrets(s: SourceSecrets?): SourceSecrets {
        assertNotNull(s)
        return s!!
    }
}
