package com.dialbird.app

import com.dialbird.app.data.config.CaptionStylePrefs
import com.dialbird.app.data.config.CaptionStylePresets
import com.dialbird.app.data.config.LiveTimeshiftPolicy
import com.dialbird.app.data.config.PureAes256Gcm
import com.dialbird.app.data.config.QrMatrix
import com.dialbird.app.data.config.SourceExpiryPolicy
import com.dialbird.app.data.config.SourceExpiryStatus
import com.dialbird.app.data.config.SourceSecretProvider
import com.dialbird.app.data.config.SourceSecrets
import com.dialbird.app.data.config.StreamFieldCipher
import com.dialbird.app.data.config.TmdbConfig
import com.dialbird.app.data.config.UserAgentPresets
import com.dialbird.app.data.config.UserSyncBackend
import com.dialbird.app.data.config.UserSyncConfig
import com.dialbird.app.data.ingest.CalmWorkGate
import com.dialbird.app.data.ingest.DispatcharrHttpException
import com.dialbird.app.data.ingest.DispatcharrRefreshAction
import com.dialbird.app.data.ingest.DispatcharrRefreshPolicy
import com.dialbird.app.data.ingest.SourceGroupFilter
import com.dialbird.app.player.FailoverCircuitBreaker
import com.dialbird.app.player.PlaybackEventDisposition
import com.dialbird.app.player.StreamBitrateEstimator
import com.dialbird.app.recording.AdBreakMarker
import com.dialbird.app.recording.CommercialSkipMarkers
import com.dialbird.app.recording.HlsPlaylistDurationPolicy
import com.dialbird.app.recording.PlaylistWriteThrottle
import com.dialbird.app.recording.ProviderQuota
import com.dialbird.app.recording.StreamCapacity
import com.dialbird.app.ui.PlayQualityPolicies
import com.dialbird.app.ui.theme.AppThemeMode
import com.dialbird.app.ui.theme.DialbirdPaletteTokens
import com.dialbird.app.vod.VodCategory
import com.dialbird.app.vod.VodKind
import kotlinx.coroutines.test.runTest
import kotlinx.datetime.LocalDate
import kotlinx.datetime.TimeZone
import okio.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CoreModelCommonTest {

    @Test
    fun paletteTokensExposeExpectedCinemaGlassColors() {
        assertFalse(DialbirdPaletteTokens.CinemaGlassLight.isDark)
        assertTrue(DialbirdPaletteTokens.CinemaGlassDark.isDark)
        assertEquals(0xFF000000L, DialbirdPaletteTokens.CinemaGlassDark.canvas)
        assertEquals(0xFF52D1E8L, DialbirdPaletteTokens.CinemaGlassDark.accent)
        assertEquals(0xFF5E7790L, DialbirdPaletteTokens.CinemaGlassDark.fieldOutline)
        assertEquals(0xFFE2E8EEL, DialbirdPaletteTokens.CinemaGlassLight.canvas)
        assertEquals(0xFF0B6285L, DialbirdPaletteTokens.CinemaGlassLight.accent)
        assertEquals(0xFFF5F8FAL, DialbirdPaletteTokens.CinemaGlassLight.onAccent)
        assertEquals(0xFF5B7188L, DialbirdPaletteTokens.CinemaGlassLight.fieldOutline)
        assertEquals(DialbirdPaletteTokens.CinemaGlassDark.overlayCard, DialbirdPaletteTokens.CinemaGlassLight.overlayCard)
    }

    @Test
    fun qrMatrixSupportsStructuralEqualityHashCodeAndIndexing() {
        val a = QrMatrix(
            width = 2,
            height = 2,
            bits = booleanArrayOf(true, false, false, true),
        )
        val b = QrMatrix(
            width = 2,
            height = 2,
            bits = booleanArrayOf(true, false, false, true),
        )
        val c = QrMatrix(
            width = 2,
            height = 2,
            bits = booleanArrayOf(true, true, false, true),
        )
        assertEquals(a, b)
        assertEquals(a.hashCode(), b.hashCode())
        assertNotEquals(a, c)
        assertTrue(a[0, 0])
        assertFalse(a[1, 0])
        assertFalse(a[0, 1])
        assertTrue(a[1, 1])

        assertFailsWith<IllegalArgumentException> {
            QrMatrix(width = 2, height = 2, bits = booleanArrayOf(true, false))
        }
    }

    @Test
    fun pureEnumsAndPoliciesWorkInCommonMain() {
        assertEquals(10, NavSection.entries.size)
        assertEquals(3, SportsSubTab.entries.size)
        assertEquals(AppThemeMode.SYSTEM, AppThemeMode.fromPref(null, isTvDefault = true))
        assertEquals(AppThemeMode.SYSTEM, AppThemeMode.fromPref("invalid", isTvDefault = false))
        assertEquals(AppThemeMode.DARK_OLED, AppThemeMode.fromPref("DARK_CHARCOAL", isTvDefault = false))
        assertEquals(AppThemeMode.SCHEDULED, AppThemeMode.fromPref("scheduled", isTvDefault = true))

        assertEquals(UserAgentPresets.TIVIMATE, UserAgentPresets.matchingPreset("TiviMate/4.7.0")?.userAgent)
        assertEquals("dialbird", UserAgentPresets.matchingPreset("Dialbird/3.4.0")?.id)
        assertEquals(UserAgentPresets.DIALBIRD, UserAgentPresets.matchingPreset("Dialbird/3.4.0")?.userAgent)
        assertEquals("dialbird", UserAgentPresets.matchingPreset(UserAgentPresets.DIALBIRD)?.id)
        assertEquals(UserAgentPresets.DIALBIRD, UserAgentPresets.normalizeUpgradedUserAgent("Dialbird/3.4.0"))
        assertNull(UserAgentPresets.matchingPreset("CustomAgent/1.0"))
        assertNull(UserAgentPresets.matchingPreset("   "))
        assertEquals(120, LiveTimeshiftPolicy.clamp(500))
        assertTrue(PlayQualityPolicies.shouldFollowSystemCaptions(CaptionStylePrefs()))
        assertEquals(250L, CaptionStylePresets.cueOverlayDelayMs(250L))

        val encodedGroups = SourceGroupFilter.encodeAllowedGroups(listOf("Sports", "News", "sports"))
        val keys = SourceGroupFilter.parseAllowedKeys(encodedGroups)
        assertTrue(SourceGroupFilter.shouldInclude("SPORTS", keys))
        assertFalse(SourceGroupFilter.shouldInclude("Movies", keys))

        // M27: Large providers (>500 groups) must round-trip without silent truncation.
        val largeGroups = (1..650).map { "Group $it" }
        val encodedLarge = SourceGroupFilter.encodeAllowedGroups(largeGroups)
        val parsedLargeKeys = SourceGroupFilter.parseAllowedKeys(encodedLarge)
        val parsedLargeDisplay = SourceGroupFilter.parseDisplayGroups(encodedLarge)
        assertEquals(650, parsedLargeKeys.size)
        assertEquals(650, parsedLargeDisplay.size)
        assertTrue(SourceGroupFilter.shouldInclude("Group 650", parsedLargeKeys))

        assertTrue(SourceGroupFilter.isUngrouped(""))
        assertTrue(SourceGroupFilter.isUngrouped("   "))
        assertTrue(SourceGroupFilter.isUngrouped(SourceGroupFilter.UNGROUPED_LABEL))
        assertTrue(SourceGroupFilter.isUngrouped("Uncategorized"))
        assertTrue(SourceGroupFilter.isUngrouped("uncategorized"))
        assertEquals(SourceGroupFilter.normalizeKey(""), SourceGroupFilter.normalizeKey("Uncategorized"))
        assertEquals(SourceGroupFilter.normalizeKey(SourceGroupFilter.UNGROUPED_LABEL), SourceGroupFilter.normalizeKey("Uncategorized"))
        val ungroupedOnly = SourceGroupFilter.parseAllowedKeys(
            SourceGroupFilter.encodeAllowedGroups(listOf(SourceGroupFilter.UNGROUPED_LABEL, "Uncategorized")),
        )
        assertEquals(1, ungroupedOnly.size)
        assertTrue(SourceGroupFilter.shouldInclude("", ungroupedOnly))
        assertTrue(SourceGroupFilter.shouldInclude("Uncategorized", ungroupedOnly))
        assertTrue(SourceGroupFilter.shouldInclude("(No group)", ungroupedOnly))
        assertFalse(SourceGroupFilter.shouldInclude("Sports", ungroupedOnly))

        assertTrue(PlaylistWriteThrottle.shouldWrite(pendingSegments = 1, writtenSegments = 0, msSinceLastWrite = 0L, targetDurationMs = 2_000L))
        assertEquals(6, HlsPlaylistDurationPolicy.initialTargetDurationSec(5_100_000L))
        assertEquals(
            DispatcharrRefreshAction.FULL_SOURCE_SYNC,
            DispatcharrRefreshPolicy.decide("old", "new", hasChannels = true, lastSyncEpochSec = 100L, nowSec = 120L, busy = false),
        )

        val cap = StreamCapacity()
        val quota = ProviderQuota("acct", 1)
        var paused = false
        assertTrue(cap.watch("viewer", quota) { paused = true })
        assertTrue(cap.record("dvr", quota))
        assertTrue(paused)
        assertEquals(1, CommercialSkipMarkers.normalize(listOf(AdBreakMarker(1_000L, 21_000L))).size)
        assertEquals(VodKind.MOVIE, VodCategory("1", "Movies", VodKind.MOVIE).kind)
    }

    @Test
    fun streamFieldCipherPureAesGcmAndExpiryPolicyWorkInCommonMain() {
        val key = StreamFieldCipher.newKey()
        val cipher = StreamFieldCipher(key)
        val secrets = SourceSecrets(streamStorageKey = key)
        val sealed = cipher.seal("https://cdn.example/live/123.ts")
        assertTrue(sealed.startsWith(StreamFieldCipher.PREFIX))
        assertTrue(StreamFieldCipher.isSealed(sealed))
        assertEquals("https://cdn.example/live/123.ts", StreamFieldCipher.open(sealed, secrets))
        // Legacy v1 envelope rejects non-empty AAD by default (P1-07) and requires explicit opt-in
        val aad = "src_1|ch_1".encodeToByteArray()
        assertFailsWith<IOException> {
            StreamFieldCipher.open(sealed, secrets, aad)
        }
        assertEquals(
            "https://cdn.example/live/123.ts",
            StreamFieldCipher.open(sealed, secrets, aad, allowLegacyV1WithoutAad = true),
        )
        // Unsealed plaintext is rejected by default when a streamStorageKey is configured
        assertFailsWith<IOException> {
            StreamFieldCipher.open("https://cdn.example/live/123.ts", secrets)
        }
        assertEquals(
            "https://cdn.example/live/123.ts",
            StreamFieldCipher.open("https://cdn.example/live/123.ts", secrets, allowLegacyPlaintext = true),
        )
        assertEquals(
            "https://cdn.example/live/123.ts",
            StreamFieldCipher.open("https://cdn.example/live/123.ts", SourceSecrets()),
        )

        // V2 AAD-bound envelope requires matching AAD
        val sealedV2 = cipher.seal("https://cdn.example/live/123.ts", aad)
        assertTrue(sealedV2.startsWith(StreamFieldCipher.PREFIX_V2))
        assertTrue(StreamFieldCipher.isSealed(sealedV2))
        assertEquals("https://cdn.example/live/123.ts", StreamFieldCipher.open(sealedV2, secrets, aad))
        assertFailsWith<IOException> {
            StreamFieldCipher.open(sealedV2, secrets, "src_1|ch_other".encodeToByteArray())
        }
        assertFailsWith<IOException> {
            StreamFieldCipher.open(sealedV2, secrets)
        }

        val pureKey = ByteArray(32) { it.toByte() }
        val pureIv = ByteArray(12) { (it + 10).toByte() }
        val pt = "https://stream.example.invalid/live/101.m3u8".encodeToByteArray()
        val ct = PureAes256Gcm.seal(pureKey, pureIv, pt)
        assertEquals(pt.decodeToString(), PureAes256Gcm.open(pureKey, pureIv, ct).decodeToString())
        val tampered = ct.copyOf().also { it[0] = (it[0].toInt() xor 0xFF).toByte() }
        assertFailsWith<IOException> { PureAes256Gcm.open(pureKey, pureIv, tampered) }

        assertEquals("2026-12-03", SourceExpiryPolicy.formatLocalDateIso(LocalDate(2026, 12, 3)))
        assertEquals(
            SourceExpiryStatus.EXPIRING_SOON,
            SourceExpiryPolicy.classify(expiryEpochSec = 1_800_000_100L, nowEpochSec = 1_800_000_000L),
        )
        assertEquals(
            SourceExpiryStatus.NONE,
            SourceExpiryPolicy.classify(expiryEpochSec = 1L, nowEpochSec = 1_800_000_000L),
        )
        assertEquals(429, DispatcharrHttpException(429).code)
        val eod = SourceExpiryPolicy.parseIsoDateToEndOfDayEpochSec("2028-02-29", TimeZone.UTC)
        assertEquals("2028-02-29", SourceExpiryPolicy.formatEpochSecToIsoDate(eod, TimeZone.UTC))
    }

    @Test
    fun calmGateBreakerAndBitrateEstimatorWorkInCommonMain() = runTest {
        CalmWorkGate.resetForTest()
        CalmWorkGate.recordUserInput(1_000L)
        assertFalse(CalmWorkGate.isCalm(nowUptimeMs = 2_000L))
        assertTrue(CalmWorkGate.isCalm(nowUptimeMs = 5_000L))

        val breaker = FailoverCircuitBreaker()
        val (disp, _) = breaker.classifyPlaybackEndingOrError(
            streamUrl = "https://cdn.example/stream.ts",
            isUnrecognizedFormat = true,
            nowMs = 10_000L,
        )
        assertEquals(PlaybackEventDisposition.RETRY_ALTERNATE_FORMAT_ZERO_PENALTY, disp)
        assertEquals(60_000L, FailoverCircuitBreaker.parseRetryAfterMs("60", 0L))
        assertEquals(60_000L, FailoverCircuitBreaker.parseRetryAfterMs("Thu, 1 Jan 1970 00:01:00 GMT", 0L))
        assertNull(FailoverCircuitBreaker.parseRetryAfterMs("not-a-date", 0L))

        val estimator = StreamBitrateEstimator { 0L }
        estimator.onMediaSegmentLoaded(bytesLoaded = 1_000_000L, mediaDurationMs = 2_000L, nowMs = 5_000L)
        assertEquals(4_000, estimator.estimateKbps(nowMs = 6_000L))
    }

    @Test
    fun accountRefusalWaitsOnTheSameStreamWithoutUsingAFeedHop() {
        val breaker = FailoverCircuitBreaker()
        fun classify(retry: Boolean) = breaker.classifyPlaybackEndingOrError(
            streamUrl = "https://cdn.example/stream.ts",
            httpStatusCode = 458,
            nowMs = 10_000L,
            accountRefusalRetry = retry,
        )
        assertEquals(PlaybackEventDisposition.RELOAD_SAME_URL_ZERO_PENALTY to 5_000L, classify(retry = true))
        assertEquals(PlaybackEventDisposition.FAILOVER_NEXT_FEED_WITH_BACKOFF to 500L, classify(retry = false))
    }

    @Test
    fun tmdbAndUserSyncConfigsValidateConfigurationAndDefaults() {
        assertFalse(TmdbConfig().isConfigured)
        assertFalse(TmdbConfig(enabled = true, apiReadAccessToken = "   ").isConfigured)
        assertTrue(TmdbConfig(enabled = true, apiReadAccessToken = "user-read-token-example").isConfigured)

        assertEquals(UserSyncBackend.WEBDAV, UserSyncBackend.fromString("webdav"))
        assertEquals(UserSyncBackend.SMB_NAS, UserSyncBackend.fromString("SMB_NAS"))
        assertEquals(UserSyncBackend.NONE, UserSyncBackend.fromString("invalid"))

        assertFalse(UserSyncConfig(enabled = true, backend = UserSyncBackend.WEBDAV, webDavBaseUrl = "https://dav.example.com", syncPassphrase = "short").isConfigured)
        assertTrue(UserSyncConfig(enabled = true, backend = UserSyncBackend.WEBDAV, webDavBaseUrl = "https://dav.example.com", syncPassphrase = "long-passphrase").isConfigured)
        assertTrue(UserSyncConfig(enabled = true, backend = UserSyncBackend.SMB_NAS, syncPassphrase = "long-passphrase").isConfigured)

        val minimalProvider = object : SourceSecretProvider {
            override fun getSecrets(sourceId: String) = SourceSecrets()
            override fun setSecrets(sourceId: String, secrets: SourceSecrets) {}
            override fun deleteSecrets(sourceId: String) {}
            override fun allSecrets(): Map<String, SourceSecrets> = emptyMap()
        }
        assertNull(minimalProvider.getTmdbConfig())
        assertNull(minimalProvider.getUserSyncConfig())
    }

    @Test
    fun plexConfigMatchesHomeTokensCaseInsensitivelyAndStreamCapacityUpgradesWatchToRecord() {
        val cfg = com.dialbird.app.data.config.PlexConfig(
            enabled = true,
            accountToken = "admin-tok",
            ownerUserUuid = "Owner-UUID",
            homeUserTokens = mapOf("Kid-UUID" to "kid-tok"),
        )
        assertEquals("kid-tok", cfg.effectiveTokenForUser("kid-uuid", strict = true))
        assertEquals("admin-tok", cfg.effectiveTokenForUser("owner-uuid", strict = true))

        val cap = com.dialbird.app.recording.StreamCapacity()
        val quota = com.dialbird.app.recording.ProviderQuota("acct", 1)
        assertTrue(cap.watch("slot-0", quota) {})
        // Upgrading the same owner from watch to record must not double-count against quota 1
        assertTrue(cap.record("slot-0", quota))
    }

    @Test
    fun repeatedEndsOfAConvertedTunerCountAcrossItsSessions() {
        val breaker = FailoverCircuitBreaker()
        fun end(item: String, session: Int, nowMs: Long) = breaker.classifyPlaybackEndingOrError(
            streamUrl = "https://media.example.com/videos/$item/live.m3u8?MediaSourceId=m&PlaySessionId=p$session&LiveStreamId=l$session",
            isLiveStream = true,
            isStreamEnded = true,
            isMultiViewTile = true,
            nowMs = nowMs,
        ).first
        assertEquals(PlaybackEventDisposition.RELOAD_SAME_URL_ZERO_PENALTY, end("a", 1, 1_000L))
        assertEquals(PlaybackEventDisposition.RELOAD_SAME_URL_ZERO_PENALTY, end("b", 2, 3_000L))
        assertEquals(PlaybackEventDisposition.GIVE_UP_CHANNEL_UNAVAILABLE, end("a", 3, 5_000L))
    }
}
