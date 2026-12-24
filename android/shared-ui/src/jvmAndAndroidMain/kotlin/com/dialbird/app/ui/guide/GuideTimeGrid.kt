package com.dialbird.app.ui.guide

import java.time.Instant
import java.time.ZoneId

/**
 * D-58: TV Guide timeline math in the guide's active (local) time zone.
 *
 * Slots are 30 minutes of real time aligned to local :00/:30 boundaries (so zones with a 45-minute
 * offset such as Asia/Kathmandu read 7:00, 7:30… rather than 7:15, 7:45…), day pills jump by local
 * calendar days (23 h / 25 h across DST changes), and a paged window stays put as wall-clock time advances.
 */
internal object GuideTimeGrid {
    const val SLOT_SEC = 1800L

    /** Start of the local 30-minute slot that contains [nowEpochSec] in [zone]. */
    fun localSlotFloorSec(nowEpochSec: Long, zone: ZoneId): Long {
        val local = Instant.ofEpochSecond(nowEpochSec).atZone(zone)
        return nowEpochSec - ((local.minute % 30) * 60L + local.second)
    }

    /**
     * Step offset (in 30-minute slots, relative to [slotFloorSec]) that lands on the same local time of day
     * [dayDelta] calendar days away in [zone].
     */
    fun dayJumpStep(slotFloorSec: Long, zone: ZoneId, dayDelta: Int): Int {
        if (dayDelta == 0) return 0
        val target = Instant.ofEpochSecond(slotFloorSec).atZone(zone).plusDays(dayDelta.toLong())
        return Math.floorDiv(target.toEpochSecond() - slotFloorSec, SLOT_SEC).toInt()
    }

    /** The days from the day after tomorrow on that a guide ending at [guideEndSec] still covers. */
    fun laterDays(slotFloorSec: Long, zone: ZoneId, guideEndSec: Long): List<Int> =
        (2..6).filter { slotFloorSec + dayJumpStep(slotFloorSec, zone, it) * SLOT_SEC < guideEndSec }

    /**
     * Keeps a paged (non-"Now") window anchored to the same absolute start when the slot floor advances
     * from [previousFloorSec] to [newFloorSec]; the live "Now" window (offset 0) keeps following the clock.
     */
    fun rebaseStepOffset(stepOffset: Int, previousFloorSec: Long, newFloorSec: Long, minStep: Int, maxStep: Int): Int {
        if (stepOffset == 0 || previousFloorSec == newFloorSec) return stepOffset
        val advancedSteps = Math.floorDiv(newFloorSec - previousFloorSec, SLOT_SEC)
        // Reaching 0 means the paged window now coincides with the live window, which then follows the clock.
        return (stepOffset - advancedSteps).coerceIn(minStep.toLong(), maxStep.toLong()).toInt()
    }

    /**
     * Determines whether a day-jump pill ([dayDelta] calendar days from [slotFloorSec] in [zone])
     * should be highlighted for [windowStartSec] and [windowStepOffset].
     *
     * The "Now" pill (`dayDelta == 0`) highlights only at the live `Now` offset (`windowStepOffset == 0`),
     * while relative day pills (`-2`, `-1`, `+1`, etc.) match by local calendar [java.time.LocalDate] in
     * [zone] so paging > 6 hours within Yesterday or Tomorrow preserves the active day highlight.
     */
    fun isDayJumpSelected(
        dayDelta: Int,
        windowStepOffset: Int,
        slotFloorSec: Long,
        windowStartSec: Long,
        zone: ZoneId,
    ): Boolean {
        if (dayDelta == 0) return windowStepOffset == 0
        val todayDate = Instant.ofEpochSecond(slotFloorSec).atZone(zone).toLocalDate()
        val windowDate = Instant.ofEpochSecond(windowStartSec).atZone(zone).toLocalDate()
        return windowDate.isEqual(todayDate.plusDays(dayDelta.toLong()))
    }
}
