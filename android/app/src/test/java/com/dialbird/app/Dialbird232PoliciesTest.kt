package com.dialbird.app

import com.dialbird.app.data.config.BackupPlaybackSettings
import com.dialbird.app.data.config.ConfigBackupCodec
import com.dialbird.app.data.config.InMemorySecretStore
import com.dialbird.app.data.db.ChannelPrefEntity
import com.dialbird.app.data.db.SportsReplayEntity
import com.dialbird.app.data.mapping.SportsReplayFilter
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import com.dialbird.app.ui.theme.AppThemeMode
import com.dialbird.app.ui.theme.CinemaGlassDarkPalette
import com.dialbird.app.ui.theme.CinemaGlassLightPalette
import com.dialbird.app.ui.theme.formatMinuteOfDay
import com.dialbird.app.ui.theme.resolveDialbirdPalette
import com.dialbird.app.ui.theme.resolveIsDarkTheme
import com.dialbird.app.testing.DialbirdGlobalStateRule
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.util.Calendar
import java.util.TimeZone

class Dialbird232PoliciesTest {

    @get:Rule
    val globalState = DialbirdGlobalStateRule()

    private fun epochAt(hour: Int, minute: Int, tz: TimeZone = TimeZone.getTimeZone("UTC")): Long {
        return Calendar.getInstance(tz).apply {
            set(2026, Calendar.NOVEMBER, 25, hour, minute, 0)
            set(Calendar.MILLISECOND, 0)
        }.timeInMillis
    }

    @Test
    fun appThemeDefaultsPreferSystemAcrossAllPlatformsAndMigrateCharcoal() {
        assertEquals(AppThemeMode.SYSTEM, AppThemeMode.fromPref(null, isTvDefault = true))
        assertEquals(AppThemeMode.SYSTEM, AppThemeMode.fromPref(null, isTvDefault = false))
        assertEquals(AppThemeMode.DARK_OLED, AppThemeMode.fromPref("DARK_CHARCOAL", isTvDefault = true))
        assertEquals(AppThemeMode.DARK_OLED, AppThemeMode.fromPref("dark_charcoal", isTvDefault = false))
        assertEquals(AppThemeMode.LIGHT, AppThemeMode.fromPref("LIGHT", isTvDefault = true))
        assertEquals(AppThemeMode.SCHEDULED, AppThemeMode.fromPref("scheduled", isTvDefault = false))
    }

    @Test
    fun resolveIsDarkThemeHonorsStaticAndSystemModes() {
        val tz = TimeZone.getTimeZone("UTC")
        val noon = epochAt(12, 0, tz)
        assertFalse(resolveIsDarkTheme(AppThemeMode.LIGHT, systemDark = true, nowMs = noon, timeZone = tz))
        assertTrue(resolveIsDarkTheme(AppThemeMode.DARK_OLED, systemDark = false, nowMs = noon, timeZone = tz))
        assertTrue(resolveIsDarkTheme(AppThemeMode.SYSTEM, systemDark = true, nowMs = noon, timeZone = tz))
        assertFalse(resolveIsDarkTheme(AppThemeMode.SYSTEM, systemDark = false, nowMs = noon, timeZone = tz))
    }

    @Test
    fun resolveIsDarkThemeHandlesDaytimeScheduleBoundaries() {
        val tz = TimeZone.getTimeZone("America/Chicago")
        val lightStart = 7 * 60 // 07:00
        val darkStart = 20 * 60 // 20:00
        assertTrue(resolveIsDarkTheme(AppThemeMode.SCHEDULED, false, epochAt(6, 59, tz), tz, lightStart, darkStart))
        assertFalse(resolveIsDarkTheme(AppThemeMode.SCHEDULED, true, epochAt(7, 0, tz), tz, lightStart, darkStart))
        assertFalse(resolveIsDarkTheme(AppThemeMode.SCHEDULED, true, epochAt(19, 59, tz), tz, lightStart, darkStart))
        assertTrue(resolveIsDarkTheme(AppThemeMode.SCHEDULED, false, epochAt(20, 0, tz), tz, lightStart, darkStart))
        assertTrue(resolveIsDarkTheme(AppThemeMode.SCHEDULED, false, epochAt(23, 30, tz), tz, lightStart, darkStart))
    }

    @Test
    fun resolveIsDarkThemeHandlesOvernightWraparoundAndEqualBounds() {
        val tz = TimeZone.getTimeZone("UTC")
        // Wraparound light window: 21:00 -> 06:00
        assertFalse(resolveIsDarkTheme(AppThemeMode.SCHEDULED, true, epochAt(22, 0, tz), tz, 21 * 60, 6 * 60))
        assertFalse(resolveIsDarkTheme(AppThemeMode.SCHEDULED, true, epochAt(5, 59, tz), tz, 21 * 60, 6 * 60))
        assertTrue(resolveIsDarkTheme(AppThemeMode.SCHEDULED, false, epochAt(6, 0, tz), tz, 21 * 60, 6 * 60))
        assertTrue(resolveIsDarkTheme(AppThemeMode.SCHEDULED, false, epochAt(15, 0, tz), tz, 21 * 60, 6 * 60))
        // Equal start/end defaults to OLED dark
        assertTrue(resolveIsDarkTheme(AppThemeMode.SCHEDULED, false, epochAt(12, 0, tz), tz, 7 * 60, 7 * 60))
    }

    @Test
    fun formatMinuteOfDaySupports12hAnd24h() {
        assertEquals("12:00 AM", formatMinuteOfDay(0, use24Hour = false))
        assertEquals("7:00 AM", formatMinuteOfDay(7 * 60, use24Hour = false))
        assertEquals("12:30 PM", formatMinuteOfDay(12 * 60 + 30, use24Hour = false))
        assertEquals("8:00 PM", formatMinuteOfDay(20 * 60, use24Hour = false))
        assertEquals("00:00", formatMinuteOfDay(0, use24Hour = true))
        assertEquals("07:00", formatMinuteOfDay(7 * 60, use24Hour = true))
        assertEquals("20:00", formatMinuteOfDay(20 * 60, use24Hour = true))
    }

    @Test
    fun backupCodecRoundTripsThemeSettingsAndDecodesLegacyBackups() {
        val exported = ConfigBackupCodec.exportJson(
            sources = emptyList(),
            secretProvider = InMemorySecretStore(),
            favoriteIds = emptyList(),
            groupPrefs = emptyList(),
            channelPrefs = emptyList(),
            myTeams = emptyList(),
            settings = BackupPlaybackSettings(
                themeMode = AppThemeMode.SCHEDULED.prefValue,
                themeLightStartMin = 8 * 60 + 30,
                themeDarkStartMin = 21 * 60,
            ),
            includeCredentials = false,
        )
        val decoded = ConfigBackupCodec.decodeJson(exported)
        assertEquals("SCHEDULED", decoded.settings.themeMode)
        assertEquals(8 * 60 + 30, decoded.settings.themeLightStartMin)
        assertEquals(21 * 60, decoded.settings.themeDarkStartMin)

        // Legacy v3 backup without theme fields still decodes cleanly
        val legacy = """{"schemaVersion":3,"exportedAtEpochSec":1700000000,"includesCredentials":false,"sources":[],"favoriteChannelIds":[],"settings":{"use24HourTime":true}}"""
        val legacyDecoded = ConfigBackupCodec.decodeJson(legacy)
        assertEquals("", legacyDecoded.settings.themeMode)
        assertEquals(7 * 60, legacyDecoded.settings.themeLightStartMin)
        assertEquals(20 * 60, legacyDecoded.settings.themeDarkStartMin)
    }

    @Test
    fun sensitiveSecretDetectorFlagsStalkerAndXtreamBackupFields() {
        assertTrue(ConfigBackupCodec.containsSensitiveSecrets("""{"portalPassword":"secret"}"""))
        assertTrue(ConfigBackupCodec.containsSensitiveSecrets("""{"portalMac":"00:1A:79:AA:BB:CC"}"""))
        assertTrue(ConfigBackupCodec.containsSensitiveSecrets("""{"portalUrl":"https://portal.example/c/"}"""))
        assertTrue(ConfigBackupCodec.containsSensitiveSecrets("""{"xtreamBackupBaseUrl":"https://mirror.example"}"""))
        assertFalse(ConfigBackupCodec.containsSensitiveSecrets("""{"schemaVersion":3,"exportedAtEpochSec":1700000000,"includesCredentials":false,"sources":[],"favoriteChannelIds":[],"settings":{}}"""))
    }

    @Test
    fun channelAudioOffsetRoundTripsAndClampsThroughBackupCodec() {
        val json = ConfigBackupCodec.exportJson(
            sources = emptyList(),
            secretProvider = InMemorySecretStore(),
            favoriteIds = emptyList(),
            groupPrefs = emptyList(),
            channelPrefs = listOf(
                ChannelPrefEntity(channelId = "ch_inherit", audioOffsetMs = 0),
                ChannelPrefEntity(channelId = "ch_custom", audioOffsetMs = -150),
                ChannelPrefEntity(channelId = "ch_clamped", audioOffsetMs = -5000),
            ),
            myTeams = emptyList(),
            settings = BackupPlaybackSettings(audioSyncOffsetMs = 100),
            includeCredentials = false,
        )
        val decoded = ConfigBackupCodec.decodeJson(json)
        assertEquals(100, decoded.settings.audioSyncOffsetMs)
        val prefsById = decoded.channelPrefs.associate { it.channelId to it.toEntity() }
        assertTrue("ch_inherit" in decoded.resetChannelPrefIds)
        assertFalse(prefsById.containsKey("ch_inherit"))
        assertEquals(-150, prefsById["ch_custom"]?.audioOffsetMs)
        assertEquals(-1000, prefsById["ch_clamped"]?.audioOffsetMs)
    }

    @Test
    fun deduplicateReplaysPrefersNewerThenHigherPrioritySourceAndPreservesDistinctEvents() {
        val replays = listOf(
            SportsReplayEntity(
                replayId = "r_newer",
                sourceId = "s2",
                categoryName = "NFL Replays",
                title = "Chiefs vs Bills Full Game 1080p",
                streamRef = "ref1",
                addedEpochSec = 2000L,
            ),
            SportsReplayEntity(
                replayId = "r_older_high_prio",
                sourceId = "s1",
                categoryName = "NFL Replays",
                title = "Chiefs vs Bills Full Game 4K",
                streamRef = "ref2",
                addedEpochSec = 1900L,
            ),
            SportsReplayEntity(
                replayId = "r_tie_low_prio",
                sourceId = "s2",
                categoryName = "NBA Replays",
                title = "Lakers vs Celtics Game 7",
                streamRef = "ref3",
                addedEpochSec = 2500L,
            ),
            SportsReplayEntity(
                replayId = "r_tie_high_prio",
                sourceId = "s1",
                categoryName = "NBA Replays",
                title = "Lakers vs Celtics Game 7 1080p",
                streamRef = "ref4",
                addedEpochSec = 2500L,
            ),
        )
        val deduped = SportsReplayFilter.deduplicateReplays(
            replays = replays,
            sourcePriorityById = mapOf("s1" to 0, "s2" to 10),
        )
        assertEquals(2, deduped.size)
        assertEquals("r_tie_high_prio", deduped[0].replayId)
        assertEquals("r_newer", deduped[1].replayId)
    }

    @Test
    fun oledAndLightPalettesMeetWcagAaContrastOnAllSelectedPillFills() {
        fun contrastRatio(a: Color, b: Color): Float {
            val l1 = maxOf(a.luminance(), b.luminance())
            val l2 = minOf(a.luminance(), b.luminance())
            return (l1 + 0.05f) / (l2 + 0.05f)
        }
        val allPalettes = listOf(
            CinemaGlassLightPalette,
            CinemaGlassDarkPalette,
            resolveDialbirdPalette(AppThemeMode.LIGHT, false, epochAt(12, 0, TimeZone.getTimeZone("UTC")), TimeZone.getTimeZone("UTC")),
            resolveDialbirdPalette(AppThemeMode.DARK_OLED, true, epochAt(12, 0, TimeZone.getTimeZone("UTC")), TimeZone.getTimeZone("UTC")),
        )
        for (palette in allPalettes) {
            assertTrue("Primary text contrast", contrastRatio(palette.textPrimary, palette.card) >= 7.0f)
            assertTrue("Muted text contrast", contrastRatio(palette.textMuted, palette.card) >= 4.5f)
            assertTrue("Error text contrast", contrastRatio(palette.error, palette.card) >= 4.5f)
            assertTrue("Accent text contrast on focused card", contrastRatio(palette.accentText, palette.cardFocused) >= 4.5f)
            for (fill in listOf(palette.accent, palette.liveGreen, palette.error)) {
                val fg = if (fill.luminance() > 0.177f) Color(0xFF061820) else palette.onAccent
                assertTrue("Selected pill contrast for $fill", contrastRatio(fg, fill) >= 4.5f)
            }
        }
        val tz = TimeZone.getTimeZone("UTC")
        assertEquals(CinemaGlassDarkPalette, resolveDialbirdPalette(AppThemeMode.DARK_OLED, false, epochAt(12, 0, tz), tz))
        assertEquals(CinemaGlassLightPalette, resolveDialbirdPalette(AppThemeMode.LIGHT, true, epochAt(12, 0, tz), tz))
    }

    @Test
    fun credentialTransportAllowsOrdinaryHttpSegmentsAndBlocksKnownSecretsOrPlaceholdersOverHttp() {
        val resolver = com.dialbird.app.data.config.StreamUrlResolver
        // Ordinary HTTP 3-segment & HLS segment paths without known secrets are allowed
        assertTrue(resolver.isCredentialSafeTransport("http://edge.example:8080/hls/espn/1957.ts"))
        assertTrue(resolver.isCredentialSafeTransport("http://edge.example:8080/alice/SecretPass123/54321.ts"))
        assertTrue(resolver.isCredentialSafeTransport("https://edge.example:8080/alice/SecretPass123/54321.ts"))
        // Configured secrets (raw & URL-encoded) are blocked over cleartext HTTP
        val knownSecrets = listOf("alice", "SecretPass+123")
        assertFalse(resolver.isCredentialSafeTransport("http://edge.example:8080/alice/SecretPass+123/54321.ts", knownSecrets = knownSecrets))
        assertFalse(resolver.isCredentialSafeTransport("http://edge.example:8080/alice/SecretPass%2B123/54321.ts", knownSecrets = knownSecrets))
        assertTrue(resolver.isCredentialSafeTransport("https://edge.example:8080/alice/SecretPass%2B123/54321.ts", knownSecrets = knownSecrets))
        // Non-blocking heuristic detects cleartext Xtream-like paths while ignoring generic HLS segments
        assertTrue(resolver.looksLikePlaintextXtreamPath("http://edge.example:8080/alice/SecretPass123/54321.ts"))
        assertFalse(resolver.looksLikePlaintextXtreamPath("http://edge.example:8080/hls/espn/1957.ts"))
        // Unexpanded placeholders over HTTP remain blocked
        assertFalse(resolver.isCredentialSafeTransport("http://edge.example/stream/{M3U_TOKEN}/index.m3u8"))
        assertTrue(resolver.isCredentialSafeTransport("http://192.168.1.50:5004/auto/v2.1"))
    }

    @Test
    fun redactSecretsForLogMasksStalkerCredentials() {
        val secrets = com.dialbird.app.data.config.SourceSecrets(
            portalUser = "stalkerUser99",
            portalPassword = "stalkerPass77",
            portalMac = "00:1A:79:AA:BB:CC",
        )
        val redacted = com.dialbird.app.data.config.StreamUrlResolver.redactSecretsForLog(
            "Handshake failed for stalkerUser99 / stalkerPass77 on 00:1A:79:AA:BB:CC",
            secrets,
        )
        assertFalse(redacted.contains("stalkerUser99"))
        assertFalse(redacted.contains("stalkerPass77"))
        assertFalse(redacted.contains("00:1A:79:AA:BB:CC"))
    }

    @Test
    fun backupCodecFlagsEpgUrlsAndRoundTripsProviderConnectionLimit() {
        assertTrue(ConfigBackupCodec.containsSensitiveSecrets("""{"epgUrl":"https://user:pass@epg.example/xmltv.xml"}"""))
        assertTrue(ConfigBackupCodec.containsSensitiveSecrets("""{"discoveredEpgUrls":["https://epg.example/a.xml"]}"""))
        val src = com.dialbird.app.data.db.PlaylistSourceEntity(
            id = "src_xt",
            name = "Xtream",
            sourceType = "XTREAM",
            classificationMode = "RAW_PROVIDER_SMART_FILTER",
            maxConnections = 3,
            providerConnectionLimit = 3,
        )
        val exported = ConfigBackupCodec.exportJson(
            sources = listOf(src),
            secretProvider = InMemorySecretStore(),
            favoriteIds = emptyList(),
            groupPrefs = emptyList(),
            channelPrefs = emptyList(),
            myTeams = emptyList(),
            settings = BackupPlaybackSettings(),
            includeCredentials = false,
        )
        val decoded = ConfigBackupCodec.decodeJson(exported)
        assertEquals(3, decoded.sources.single().providerConnectionLimit)
    }

    @Test
    fun sportsReplayFilterAllowsChampionshipStagesAndHandlesMinLongTimestamp() {
        assertTrue(SportsReplayFilter.isReplayItem("Golf Replays", "PGA Championship - Day 1"))
        assertTrue(SportsReplayFilter.isReplayItem("Sports Replays", "NCAA Men's Basketball Championship Semifinal"))
        assertFalse(SportsReplayFilter.isReplayItem("Sports", "Grand Prix (1966)"))
        val replays = listOf(
            SportsReplayEntity("r_corrupt", "s1", "NFL Replays", "Chiefs vs Bills Game 1", "ref1", addedEpochSec = Long.MIN_VALUE),
            SportsReplayEntity("r_valid", "s1", "NFL Replays", "Chiefs vs Bills Game 1", "ref2", addedEpochSec = 1_700_000_000L),
        )
        val deduped = SportsReplayFilter.deduplicateReplays(replays, mapOf("s1" to 0))
        assertEquals("r_valid", deduped.single().replayId)
    }

    @Test
    fun multiViewBudgetCountsStandbySecondaryProviderChannels() {
        val srcA = com.dialbird.app.data.db.PlaylistSourceEntity(id = "a", name = "A", sourceType = "M3U_PLAYLIST", classificationMode = "RAW_PROVIDER_SMART_FILTER", maxConnections = 1, enabled = true)
        val srcB = com.dialbird.app.data.db.PlaylistSourceEntity(id = "b", name = "B", sourceType = "M3U_PLAYLIST", classificationMode = "RAW_PROVIDER_SMART_FILTER", maxConnections = 1, enabled = true)
        val allChannels = listOf(
            com.dialbird.app.data.db.ChannelEntity(channelId = "a1", sourceId = "a", title = "ESPN", streamRef = "r1", visibility = "visible"),
            com.dialbird.app.data.db.ChannelEntity(channelId = "a2", sourceId = "a", title = "FS1", streamRef = "r2", visibility = "visible"),
            com.dialbird.app.data.db.ChannelEntity(channelId = "b1", sourceId = "b", title = "ESPN", streamRef = "r3", visibility = "standby"),
            com.dialbird.app.data.db.ChannelEntity(channelId = "b2", sourceId = "b", title = "FS1", streamRef = "r4", visibility = "standby"),
        )
        val budget = com.dialbird.app.player.MultiViewBudgetPolicy.computeBudget(
            enabledSources = listOf(srcA, srcB),
            deviceDecoderCap = 2,
            eligibleChannels = allChannels,
            maxDistinctVisibleChannels = 2,
        )
        assertTrue(budget.isMultiViewSupported)
        assertEquals(2, budget.maxConcurrentTiles)
    }

    @Test
    fun circuitBreakerDoesNotRecordSinglePlayerHopsForMultiViewTiles() {
        val cb = com.dialbird.app.player.FailoverCircuitBreaker()
        val (disp, _) = cb.classifyPlaybackEndingOrError(
            streamUrl = "https://example.com/live/1.ts",
            isLiveStream = true,
            isStreamEnded = false,
            httpStatusCode = 404,
            isMultiViewTile = true,
            nowMs = 1_000L,
        )
        assertEquals(com.dialbird.app.player.PlaybackEventDisposition.GIVE_UP_CHANNEL_UNAVAILABLE, disp)
        // A recorded hop would push this first single-player failover to the 1_500 ms step.
        assertEquals(
            com.dialbird.app.player.PlaybackEventDisposition.FAILOVER_NEXT_FEED_WITH_BACKOFF to 500L,
            cb.classifyPlaybackEndingOrError(streamUrl = "https://example.com/live/2.ts", nowMs = 1_000L),
        )
    }
}
