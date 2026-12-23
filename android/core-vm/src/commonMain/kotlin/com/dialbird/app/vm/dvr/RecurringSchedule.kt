package com.dialbird.app.vm.dvr

import com.dialbird.app.data.db.AutoDvrRuleEntity
import com.dialbird.app.recording.AutoDvrRuleTypes

/** Converts between what the rule editors show and the recurrence values the rule evaluator reads. Days are ISO (1 = Monday). */
object RecurringSchedule {
    const val MAX_DURATION_MINUTES = 480
    const val DEFAULT_START_MINUTES = 20 * 60
    const val DEFAULT_DURATION_MINUTES = 60
    private const val DAY_MINUTES = 1440
    private const val WEEK_MINUTES = 7 * DAY_MINUTES

    val everyDay: Set<Int> = (1..7).toSet()
    val weekdays: Set<Int> = (1..5).toSet()

    /**
     * A stored rule holds every day, Monday to Friday, or one day of the week. Other selections therefore
     * need several rules; [preferred] is returned first when it is still part of the selection.
     */
    fun rulesForDays(days: Set<Int>, preferred: String = ""): List<String> {
        val chosen = days.filter { it in 1..7 }.sorted().toSet()
        val rules = when {
            chosen.size == 7 -> listOf("DAILY")
            chosen.containsAll(weekdays) -> listOf("WEEKDAYS") + (chosen - weekdays).map { "WEEKLY:$it" }
            else -> chosen.map { "WEEKLY:$it" }
        }
        val keep = preferred.trim().uppercase()
        return if (keep in rules) listOf(keep) + (rules - keep) else rules
    }

    /** The weekdays of a stored rule; empty for a monthly or unreadable rule. */
    fun daysOf(recurrenceRule: String): Set<Int> {
        val raw = recurrenceRule.trim().uppercase()
        return when {
            raw == "DAILY" -> everyDay
            raw == "WEEKDAYS" -> weekdays
            raw.startsWith("WEEKLY:") -> setOfNotNull(raw.removePrefix("WEEKLY:").toIntOrNull()?.takeIf { it in 1..7 })
            else -> emptySet()
        }
    }

    /** The day of the month of a monthly rule, which only a backup can bring in; 0 for every other rule. */
    fun dayOfMonth(recurrenceRule: String): Int {
        val raw = recurrenceRule.trim().uppercase()
        if (!raw.startsWith("MONTHLY:")) return 0
        return raw.removePrefix("MONTHLY:").toIntOrNull()?.takeIf { it in 1..31 } ?: 0
    }

    /** Minutes from [startMinutes] to [endMinutes]; an earlier end is on the next day, and equal times give 0. */
    fun durationBetween(startMinutes: Int, endMinutes: Int): Int = (endMinutes - startMinutes).mod(DAY_MINUTES)

    fun endMinutes(startMinutes: Int, durationMinutes: Int): Int = (startMinutes + durationMinutes).mod(DAY_MINUTES)

    fun endsNextDay(startMinutes: Int, durationMinutes: Int): Boolean = startMinutes + durationMinutes >= DAY_MINUTES

    fun isValidDuration(durationMinutes: Int): Boolean = durationMinutes in 1..MAX_DURATION_MINUTES

    fun isValidRecurrence(recurrenceRule: String): Boolean =
        daysOf(recurrenceRule).isNotEmpty() || dayOfMonth(recurrenceRule) > 0

    /**
     * An enabled repeating rule on the same channel whose time overlaps. The evaluator books only one of
     * two overlapping recordings on a channel, so the editors refuse the second rule. Monthly rules are
     * left out: they meet a weekday only on some dates.
     */
    fun overlappingRule(
        rules: List<AutoDvrRuleEntity>,
        channelId: String,
        days: Set<Int>,
        startMinutes: Int,
        durationMinutes: Int,
        excludeRuleId: String = "",
    ): AutoDvrRuleEntity? = rules.firstOrNull { rule ->
        rule.enabled && rule.id != excludeRuleId && rule.channelId == channelId &&
            AutoDvrRuleTypes.normalize(rule.ruleType) == AutoDvrRuleTypes.RECURRING &&
            rule.recurrenceStartMinutes in 0 until DAY_MINUTES && isValidDuration(rule.recurrenceDurationMinutes) &&
            daysOf(rule.recurrenceRule).any { otherDay ->
                val otherStart = (otherDay - 1) * DAY_MINUTES + rule.recurrenceStartMinutes
                days.any { day ->
                    val start = (day - 1) * DAY_MINUTES + startMinutes
                    (otherStart - start).mod(WEEK_MINUTES) < durationMinutes ||
                        (start - otherStart).mod(WEEK_MINUTES) < rule.recurrenceDurationMinutes
                }
            }
    }

    /** The enabled rule that [rule] would overlap once it is enabled; null for every other kind of rule. */
    fun overlapWhenEnabled(rules: List<AutoDvrRuleEntity>, rule: AutoDvrRuleEntity): AutoDvrRuleEntity? {
        val channelId = rule.channelId ?: return null
        if (AutoDvrRuleTypes.normalize(rule.ruleType) != AutoDvrRuleTypes.RECURRING) return null
        if (rule.recurrenceStartMinutes !in 0 until DAY_MINUTES || !isValidDuration(rule.recurrenceDurationMinutes)) return null
        return overlappingRule(
            rules = rules,
            channelId = channelId,
            days = daysOf(rule.recurrenceRule),
            startMinutes = rule.recurrenceStartMinutes,
            durationMinutes = rule.recurrenceDurationMinutes,
            excludeRuleId = rule.id,
        )
    }
}
