package com.dialbird.app

import com.dialbird.app.data.config.CaptionStylePrefs
import com.dialbird.app.data.config.CaptionStylePresets
import com.dialbird.app.data.config.LiveTimeshiftPolicy
import com.dialbird.app.data.config.QrMatrix
import com.dialbird.app.data.config.UserAgentPresets
import com.dialbird.app.data.ingest.DispatcharrRefreshAction
import com.dialbird.app.data.ingest.DispatcharrRefreshPolicy
import com.dialbird.app.data.ingest.SourceGroupFilter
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
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class CoreModelCommonTest {

    @Test
    fun paletteTokensExposeExpectedOledAndDaylightColors() {
        assertFalse(DialbirdPaletteTokens.ClubhouseLight.isDark)
        assertTrue(DialbirdPaletteTokens.BroadcastOledDark.isDark)
        assertEquals(0xFF000000L, DialbirdPaletteTokens.BroadcastOledDark.canvas)
        assertEquals(0xFF0B0E0DL, DialbirdPaletteTokens.CharcoalDark.canvas)
        assertTrue(DialbirdPaletteTokens.HybridTvOled.isDark)
        assertEquals(0xFF000000L, DialbirdPaletteTokens.HybridTvOled.canvas)
        assertEquals(0xFF0A1018L, DialbirdPaletteTokens.HybridTvCharcoal.canvas)
        assertFalse(DialbirdPaletteTokens.HybridTvDaylight.isDark)
        assertEquals(0xFFEFF4FAL, DialbirdPaletteTokens.HybridTvDaylight.canvas)
        assertEquals(0xFFFFFFFFL, DialbirdPaletteTokens.HybridTvDaylight.onAccent)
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
        assertEquals(9, NavSection.entries.size)
        assertEquals(3, SportsSubTab.entries.size)
        assertEquals(AppThemeMode.DARK_OLED, AppThemeMode.fromPref(null, isTvDefault = true))
        assertEquals(AppThemeMode.SYSTEM, AppThemeMode.fromPref("invalid", isTvDefault = false))
        assertEquals(AppThemeMode.SCHEDULED, AppThemeMode.fromPref("scheduled", isTvDefault = true))

        assertEquals(UserAgentPresets.TIVIMATE, UserAgentPresets.matchingPreset("TiviMate/4.7.0")?.userAgent)
        assertEquals(120, LiveTimeshiftPolicy.clamp(500))
        assertTrue(PlayQualityPolicies.shouldFollowSystemCaptions(CaptionStylePrefs()))
        assertEquals(500_000L, CaptionStylePresets.textRendererLeadUs(-500L))
        assertEquals(250L, CaptionStylePresets.cueOverlayDelayMs(250L))

        val encodedGroups = SourceGroupFilter.encodeAllowedGroups(listOf("Sports", "News", "sports"))
        val keys = SourceGroupFilter.parseAllowedKeys(encodedGroups)
        assertTrue(SourceGroupFilter.shouldInclude("SPORTS", keys))
        assertFalse(SourceGroupFilter.shouldInclude("Movies", keys))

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
}
