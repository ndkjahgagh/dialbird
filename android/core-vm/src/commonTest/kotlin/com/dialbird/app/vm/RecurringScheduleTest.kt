package com.dialbird.app.vm

import com.dialbird.app.data.db.AutoDvrRuleEntity
import com.dialbird.app.recording.AutoDvrRuleEvaluator
import com.dialbird.app.recording.AutoDvrRuleTypes
import com.dialbird.app.vm.dvr.RecurringSchedule
import kotlinx.datetime.TimeZone
import kotlinx.datetime.isoDayNumber
import kotlinx.datetime.toLocalDateTime
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant

class RecurringScheduleTest {

    private fun rule(
        recurrence: String,
        start: Int,
        duration: Int,
        id: String = "r",
        channelId: String = "ch",
        enabled: Boolean = true,
    ) = AutoDvrRuleEntity(
        id = id, label = "Show", ruleType = AutoDvrRuleTypes.RECURRING, matchQuery = "Show", channelId = channelId,
        enabled = enabled, recurrenceRule = recurrence, recurrenceStartMinutes = start, recurrenceDurationMinutes = duration,
    )

    @Test
    fun everyDaySelectionIsBookedOnExactlyThoseDays() {
        // 2026-01-05 is a Monday.
        val monday = Instant.parse("2026-01-05T00:00:00Z").epochSeconds
        for (bits in 1..127) {
            val days = (1..7).filter { bits and (1 shl (it - 1)) != 0 }.toSet()
            val booked = RecurringSchedule.rulesForDays(days).flatMap { recurrence ->
                AutoDvrRuleEvaluator.expandRecurringOccurrencesUtc(
                    rule(recurrence, start = 600, duration = 30), monday, horizonDays = 6, maxOccurrences = 7, timeZone = TimeZone.UTC,
                )
            }.map { Instant.fromEpochSeconds(it.first).toLocalDateTime(TimeZone.UTC).dayOfWeek.isoDayNumber }
            assertEquals(days.sorted(), booked.sorted())
        }
        assertEquals(listOf("DAILY"), RecurringSchedule.rulesForDays(RecurringSchedule.everyDay))
        assertEquals(listOf("WEEKDAYS", "WEEKLY:6"), RecurringSchedule.rulesForDays(setOf(6, 1, 2, 3, 4, 5)))
        assertEquals(emptyList(), RecurringSchedule.rulesForDays(emptySet()))
    }

    @Test
    fun anEditedRuleKeepsItsOwnDayFirst() {
        assertEquals(listOf("WEEKLY:3", "WEEKLY:1"), RecurringSchedule.rulesForDays(setOf(1, 3), preferred = "weekly:3"))
        assertEquals(listOf("WEEKLY:1", "WEEKLY:3"), RecurringSchedule.rulesForDays(setOf(1, 3), preferred = "WEEKLY:5"))
    }

    @Test
    fun storedRulesReadBackAsDays() {
        assertEquals(setOf(1, 2, 3, 4, 5), RecurringSchedule.daysOf("weekdays"))
        assertEquals(setOf(7), RecurringSchedule.daysOf("WEEKLY:7"))
        assertEquals(emptySet(), RecurringSchedule.daysOf("WEEKLY:8"))
        assertEquals(emptySet(), RecurringSchedule.daysOf("MONTHLY:3"))
        assertEquals(3, RecurringSchedule.dayOfMonth("MONTHLY:3"))
        assertEquals(0, RecurringSchedule.dayOfMonth("MONTHLY:32"))
        assertFalse(RecurringSchedule.isValidRecurrence("YEARLY"))
    }

    @Test
    fun anEndBeforeTheStartIsOnTheNextDay() {
        assertEquals(120, RecurringSchedule.durationBetween(23 * 60, 60))
        assertEquals(60, RecurringSchedule.endMinutes(23 * 60, 120))
        assertTrue(RecurringSchedule.endsNextDay(23 * 60, 120))
        assertFalse(RecurringSchedule.endsNextDay(20 * 60, 60))
        assertFalse(RecurringSchedule.isValidDuration(RecurringSchedule.durationBetween(600, 600)))
        assertTrue(RecurringSchedule.isValidDuration(RecurringSchedule.durationBetween(0, 480)))
        assertFalse(RecurringSchedule.isValidDuration(RecurringSchedule.durationBetween(0, 481)))
    }

    @Test
    fun overlapIsFoundAcrossMidnightAndTheEndOfTheWeek() {
        val sundayNight = rule("WEEKLY:7", start = 23 * 60, duration = 120)
        fun overlap(days: Set<Int>, start: Int, duration: Int, channel: String = "ch", exclude: String = "", other: AutoDvrRuleEntity = sundayNight) =
            RecurringSchedule.overlappingRule(listOf(other), channel, days, start, duration, exclude)?.id

        assertEquals("r", overlap(setOf(1), 30, 60))
        assertEquals("r", overlap(setOf(7), 22 * 60, 480))
        assertNull(overlap(setOf(1), 60, 60), "back to back is allowed")
        assertNull(overlap(setOf(7), 22 * 60, 60), "back to back is allowed")
        assertNull(overlap(setOf(2), 30, 60))
        assertNull(overlap(setOf(1), 30, 60, channel = "other"))
        assertNull(overlap(setOf(1), 30, 60, exclude = "r"))
        assertNull(overlap(setOf(1), 30, 60, other = sundayNight.copy(enabled = false)))
        assertNull(overlap(setOf(1), 30, 60, other = sundayNight.copy(recurrenceRule = "MONTHLY:1")))
    }

    @Test
    fun enablingARuleFindsOnlyAnotherEnabledRuleInItsWay() {
        val early = rule("DAILY", start = 600, duration = 60, id = "early")
        val late = rule("WEEKLY:1", start = 630, duration = 60, id = "late", enabled = false)
        fun conflict(rule: AutoDvrRuleEntity, other: AutoDvrRuleEntity = early) =
            RecurringSchedule.overlapWhenEnabled(listOf(rule, other), rule)?.id

        assertEquals("early", conflict(late))
        assertNull(conflict(late, other = early.copy(enabled = false)))
        assertNull(conflict(late.copy(recurrenceStartMinutes = 660)), "back to back is allowed")
        assertNull(conflict(late.copy(channelId = "other")))
        assertNull(conflict(late.copy(recurrenceStartMinutes = -1)))
        assertNull(conflict(late.copy(ruleType = AutoDvrRuleTypes.CHANNEL_SHOW)))
    }
}
