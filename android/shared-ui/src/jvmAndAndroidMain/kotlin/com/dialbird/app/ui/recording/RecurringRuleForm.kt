package com.dialbird.app.ui.recording

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.toggleableState
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.dialbird.app.data.db.AutoDvrRuleEntity
import com.dialbird.app.i18n.LocaleFormatters
import com.dialbird.app.ui.DialbirdCheckGlyph
import com.dialbird.app.ui.theme.*
import com.dialbird.app.vm.dvr.RecurringSchedule
import com.dialbird.shared.ui.generated.resources.*
import org.jetbrains.compose.resources.stringResource
import java.time.DayOfWeek
import java.time.ZoneOffset
import java.time.format.TextStyle
import java.time.temporal.WeekFields
import java.util.Locale
import java.util.TimeZone

internal fun recurringTimeLabel(minutesOfDay: Int, use24Hour: Boolean, locale: Locale): String =
    LocaleFormatters.formatTime(minutesOfDay * 60_000L, ZoneOffset.UTC, use24Hour, locale)

private fun daysInWeekOrder(locale: Locale): List<Int> {
    val first = WeekFields.of(locale).firstDayOfWeek
    return (0L..6L).map { first.plus(it).value }
}

/** For example "Mon, Wed · 23:30–01:00 (next day)"; blank when the stored schedule cannot be read. */
@Composable
internal fun recurringScheduleSummary(rule: AutoDvrRuleEntity, use24Hour: Boolean, locale: Locale): String {
    val start = rule.recurrenceStartMinutes
    val duration = rule.recurrenceDurationMinutes
    if (start !in 0..1439 || !RecurringSchedule.isValidDuration(duration)) return ""
    val isRtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val days = RecurringSchedule.daysOf(rule.recurrenceRule)
    val dayOfMonth = RecurringSchedule.dayOfMonth(rule.recurrenceRule)
    val dayText = when {
        dayOfMonth > 0 -> stringResource(Res.string.recurring_monthly, dayOfMonth)
        days == RecurringSchedule.everyDay -> stringResource(Res.string.recurring_every_day)
        days == RecurringSchedule.weekdays -> stringResource(Res.string.recurring_weekdays)
        days.isEmpty() -> return ""
        else -> days.joinToString(", ") { DayOfWeek.of(it).getDisplayName(TextStyle.FULL_STANDALONE, locale) }
    }
    val range = LocaleFormatters.bidiWrap(
        "${recurringTimeLabel(start, use24Hour, locale)}–" +
            recurringTimeLabel(RecurringSchedule.endMinutes(start, duration), use24Hour, locale),
        isRtl,
    )
    val timeText = if (RecurringSchedule.endsNextDay(start, duration)) {
        stringResource(Res.string.recurring_next_day, range)
    } else {
        range
    }
    return "$dayText · $timeText"
}

/** Day and time fields of a repeating rule. [monthlyDay] is set for a monthly rule from a backup until days are picked. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun RecurringScheduleFields(
    days: Set<Int>,
    monthlyDay: Int,
    startMinutes: Int,
    endMinutes: Int,
    use24Hour: Boolean,
    locale: Locale,
    startFocusRequester: FocusRequester,
    endFocusRequester: FocusRequester,
    onDaysChange: (Set<Int>) -> Unit,
    onPickStart: () -> Unit,
    onPickEnd: () -> Unit,
) {
    val isRtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val weekOrder = remember(locale) { daysInWeekOrder(locale) }
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(stringResource(Res.string.recurring_days), color = DialbirdTextMuted, fontSize = 12.sp)
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            DialbirdActionPill(
                label = stringResource(Res.string.recurring_every_day),
                selected = days == RecurringSchedule.everyDay,
                selectable = true,
            ) { onDaysChange(RecurringSchedule.everyDay) }
            DialbirdActionPill(
                label = stringResource(Res.string.recurring_weekdays),
                selected = days == RecurringSchedule.weekdays,
                selectable = true,
            ) { onDaysChange(RecurringSchedule.weekdays) }
        }
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            weekOrder.forEach { day ->
                val chosen = day in days
                DialbirdActionPill(
                    label = remember(day, locale) { DayOfWeek.of(day).getDisplayName(TextStyle.FULL_STANDALONE, locale) },
                    selected = chosen,
                    leadingIcon = if (chosen) { { tint -> DialbirdCheckGlyph(tint) } } else null,
                    accentTint = DialbirdGold,
                    role = Role.Checkbox,
                    modifier = Modifier.semantics { toggleableState = ToggleableState(chosen) },
                ) { onDaysChange(if (chosen) days - day else days + day) }
            }
        }
        if (monthlyDay > 0 && days.isEmpty()) {
            Text(stringResource(Res.string.recurring_monthly, monthlyDay), color = DialbirdAccentText, fontSize = 13.sp)
        }
        if (remember(days) { RecurringSchedule.rulesForDays(days).size > 1 }) {
            Text(stringResource(Res.string.recurring_split_note), color = DialbirdTextMuted, fontSize = 12.sp)
        }
    }
    val duration = RecurringSchedule.durationBetween(startMinutes, endMinutes)
    val startText = LocaleFormatters.bidiWrap(recurringTimeLabel(startMinutes, use24Hour, locale), isRtl)
    val endText = LocaleFormatters.bidiWrap(recurringTimeLabel(endMinutes, use24Hour, locale), isRtl).let {
        if (duration > 0 && RecurringSchedule.endsNextDay(startMinutes, duration)) {
            stringResource(Res.string.recurring_next_day, it)
        } else {
            it
        }
    }
    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        DialbirdActionPill(
            label = "${stringResource(Res.string.recurring_start_title)}: $startText",
            focusRequester = startFocusRequester,
            onClick = onPickStart,
        )
        DialbirdActionPill(
            label = "${stringResource(Res.string.recurring_end_title)}: $endText",
            focusRequester = endFocusRequester,
            onClick = onPickEnd,
        )
    }
    // The evaluator reads the clock of the device, not the time zone chosen for the guide.
    Text(
        stringResource(Res.string.recurring_zone_note, LocaleFormatters.bidiWrap(TimeZone.getDefault().id, isRtl)),
        color = DialbirdTextMuted,
        fontSize = 12.sp,
    )
}
