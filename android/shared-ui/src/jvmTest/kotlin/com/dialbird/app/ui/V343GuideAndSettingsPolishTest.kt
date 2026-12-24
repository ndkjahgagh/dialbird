package com.dialbird.app.ui

import com.dialbird.app.ui.guide.GuideTimeGrid
import com.dialbird.app.ui.guide.MAX_GUIDE_STEP_OFFSET
import com.dialbird.app.ui.settings.showTunneledPlaybackToggle
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZonedDateTime

/** v3.4.3 shared UI polish: D-39 (settings/file dialogs), D-40 (OS label), D-58 (guide local time grid). */
class V343GuideAndSettingsPolishTest {

    private fun epoch(zone: String, y: Int, mo: Int, d: Int, h: Int, mi: Int, s: Int = 0): Long =
        ZonedDateTime.of(LocalDateTime.of(y, mo, d, h, mi, s), ZoneId.of(zone)).toEpochSecond()

    private fun localTime(epochSec: Long, zone: String): LocalDateTime =
        java.time.Instant.ofEpochSecond(epochSec).atZone(ZoneId.of(zone)).toLocalDateTime()

    /** D-58: 45-minute-offset zones get local :00/:30 slot headers, not :15/:45. */
    @Test
    fun slotFloorAlignsToLocalHalfHoursInFortyFiveMinuteOffsetZones() {
        val zone = "Asia/Kathmandu" // UTC+05:45
        val now = epoch(zone, 2026, 3, 10, 19, 22, 41)
        val floor = GuideTimeGrid.localSlotFloorSec(now, ZoneId.of(zone))
        assertEquals(LocalDateTime.of(2026, 3, 10, 19, 0), localTime(floor, zone))
        // The old UTC-aligned floor would land on a :15/:45 local boundary.
        val utcFloor = (now / 1800L) * 1800L
        assertTrue(localTime(utcFloor, zone).minute in setOf(15, 45))
        // Subsequent slots stay on :00/:30.
        assertEquals(30, localTime(floor + GuideTimeGrid.SLOT_SEC, zone).minute)
        assertTrue(floor <= now && now - floor < GuideTimeGrid.SLOT_SEC)

        val utc = GuideTimeGrid.localSlotFloorSec(epoch("UTC", 2026, 3, 10, 7, 44, 59), ZoneId.of("UTC"))
        assertEquals(LocalDateTime.of(2026, 3, 10, 7, 30), localTime(utc, "UTC"))
    }

    /** D-58: "Tomorrow"/"Yesterday" are local calendar-day jumps, so DST days are 23 h / 25 h. */
    @Test
    fun dayJumpsFollowLocalCalendarDaysAcrossDst() {
        val ny = ZoneId.of("America/New_York")
        // Day before spring-forward (2026-03-08): tomorrow at the same local time is 23 h away.
        val springFloor = GuideTimeGrid.localSlotFloorSec(epoch("America/New_York", 2026, 3, 7, 20, 10), ny)
        val springTomorrow = GuideTimeGrid.dayJumpStep(springFloor, ny, 1)
        assertEquals(46, springTomorrow)
        assertEquals(
            LocalDateTime.of(2026, 3, 8, 20, 0),
            localTime(springFloor + springTomorrow * GuideTimeGrid.SLOT_SEC, "America/New_York"),
        )
        // Day before fall-back (2026-11-01): 25 h.
        val fallFloor = GuideTimeGrid.localSlotFloorSec(epoch("America/New_York", 2026, 10, 31, 9, 45), ny)
        assertEquals(50, GuideTimeGrid.dayJumpStep(fallFloor, ny, 1))
        // Ordinary days and backwards jumps are 24 h per day.
        val plainFloor = GuideTimeGrid.localSlotFloorSec(epoch("America/New_York", 2026, 6, 15, 12, 5), ny)
        assertEquals(-48, GuideTimeGrid.dayJumpStep(plainFloor, ny, -1))
        assertEquals(-96, GuideTimeGrid.dayJumpStep(plainFloor, ny, -2))
        assertEquals(0, GuideTimeGrid.dayJumpStep(plainFloor, ny, 0))
    }

    @Test
    fun laterDaysAreOfferedAsFarAsTheGuideReaches() {
        val ny = ZoneId.of("America/New_York")
        val floor = GuideTimeGrid.localSlotFloorSec(epoch("America/New_York", 2026, 10, 30, 20, 0), ny)
        // The clock goes back on 1 November, so every later day is an hour further away.
        val dayFive = epoch("America/New_York", 2026, 11, 4, 20, 0)
        assertEquals(emptyList<Int>(), GuideTimeGrid.laterDays(floor, ny, 0L))
        assertEquals(listOf(2, 3, 4), GuideTimeGrid.laterDays(floor, ny, dayFive))
        assertEquals(listOf(2, 3, 4, 5), GuideTimeGrid.laterDays(floor, ny, dayFive + 1))
        assertEquals(listOf(2, 3, 4, 5, 6), GuideTimeGrid.laterDays(floor, ny, dayFive + 9 * 86_400L))
        assertTrue(GuideTimeGrid.dayJumpStep(floor, ny, 6) <= MAX_GUIDE_STEP_OFFSET)
    }

    /** D-58: a paged window keeps its absolute start as the clock crosses slot boundaries; "Now" follows. */
    @Test
    fun pagedWindowStaysAnchoredWhileLiveWindowFollowsClock() {
        val floor = 1_800_000_000L / 1800L * 1800L
        val next = floor + GuideTimeGrid.SLOT_SEC
        assertEquals(47, GuideTimeGrid.rebaseStepOffset(48, floor, next, -144, 96))
        assertEquals(-5, GuideTimeGrid.rebaseStepOffset(-4, floor, next, -144, 96))
        assertEquals(0, GuideTimeGrid.rebaseStepOffset(0, floor, next + 3 * GuideTimeGrid.SLOT_SEC, -144, 96))
        assertEquals(-144, GuideTimeGrid.rebaseStepOffset(-144, floor, next, -144, 96))
        assertEquals(10, GuideTimeGrid.rebaseStepOffset(10, floor, floor, -144, 96))
        // Absolute start is preserved: floor + 48 slots == next + 47 slots.
        assertEquals(floor + 48 * GuideTimeGrid.SLOT_SEC, next + 47 * GuideTimeGrid.SLOT_SEC)
    }

    /** D-39: the Android-TV-only tunneled playback toggle is hidden on Desktop. */
    @Test
    fun tunneledPlaybackToggleIsHiddenOnDesktop() {
        assertFalse(showTunneledPlaybackToggle(sdkInt = 0, isTvDevice = false, tunneledPlayback = false))
        assertFalse(showTunneledPlaybackToggle(sdkInt = 0, isTvDevice = true, tunneledPlayback = true))
        assertTrue(showTunneledPlaybackToggle(sdkInt = 34, isTvDevice = true, tunneledPlayback = false))
        assertFalse(showTunneledPlaybackToggle(sdkInt = 34, isTvDevice = false, tunneledPlayback = false))
        // A phone that already has it on can still switch it off.
        assertTrue(showTunneledPlaybackToggle(sdkInt = 34, isTvDevice = false, tunneledPlayback = true))
    }

    /** D-39 / P0-04: save-dialog outcomes distinguish cancellation and unavailable picker from failure. */
    @Test
    fun saveOutcomeHasDistinctCancelledAndUnavailableStates() {
        assertEquals(
            listOf("SAVED", "FAILED", "CANCELLED", "UNAVAILABLE"),
            DocumentSaveOutcome.entries.map { it.name },
        )
    }

    /** D-40: diagnostics OS label names the desktop OS and version instead of only "Desktop JVM". */
    @Test
    fun desktopOsLabelNamesOperatingSystem() {
        assertEquals("Windows 11 10.0 (JVM 21.0.5)", desktopOsLabel("Windows 11", "10.0", "21.0.5"))
        assertEquals("Linux 6.8.0-45-generic (JVM 17)", desktopOsLabel("Linux", "6.8.0-45-generic", "17"))
        assertEquals("Mac OS X 15.1", desktopOsLabel("Mac OS X", "15.1", null))
        assertEquals("Desktop (JVM 21)", desktopOsLabel(null, " ", "21"))
        val live = PlatformSystemInfo.osLabel
        assertTrue(live, live.startsWith(System.getProperty("os.name")))
    }
}
