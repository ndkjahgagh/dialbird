import SwiftUI
import DialbirdCore

/// Text and checks for repeating recording rules. Days are ISO numbers (1 = Monday) and times are minutes of the day.
enum RecurringRuleFormat {
    enum Problem: Equatable {
        case channel
        case days
        case time
        case overlap(String)
    }

    static let utc = TimeZone(secondsFromGMT: 0) ?? .current

    static func isRecurring(_ ruleType: String) -> Bool {
        ruleType.trimmingCharacters(in: .whitespaces).uppercased() == AutoDvrRuleTypes.shared.RECURRING
    }

    static func typeKey(_ ruleType: String) -> String {
        switch ruleType.trimmingCharacters(in: .whitespaces).uppercased() {
        case "TEAM": return "recordings_auto_dvr_type_team"
        case "CHANNEL_SHOW": return "recordings_auto_dvr_type_channel_show"
        case "RECURRING": return "recurring_type"
        default: return "recordings_auto_dvr_type_keyword"
        }
    }

    static func kotlinDays(_ days: Set<Int>) -> Set<KotlinInt> {
        Set(days.map { KotlinInt(value: Int32($0)) })
    }

    static func days(_ recurrenceRule: String) -> Set<Int> {
        Set(RecurringSchedule.shared.daysOf(recurrenceRule: recurrenceRule).map { $0.intValue })
    }

    static func weekOrder(locale: Locale) -> [Int] {
        var calendar = Calendar(identifier: .gregorian)
        calendar.locale = locale
        // Calendar counts from Sunday = 1.
        let first = (calendar.firstWeekday + 5) % 7
        return (0..<7).map { (first + $0) % 7 + 1 }
    }

    static func weekdayName(_ day: Int, locale: Locale) -> String {
        var calendar = Calendar(identifier: .gregorian)
        calendar.locale = locale
        return calendar.standaloneWeekdaySymbols[day % 7]
    }

    static func weekdayList(_ days: Set<Int>, locale: Locale) -> String {
        let ordered = weekOrder(locale: locale).filter(days.contains).map { weekdayName($0, locale: locale) }
        return ordered.formatted(.list(type: .and).locale(locale))
    }

    static func clock(_ minutes: Int, use24Hour: Bool, locale: Locale) -> String {
        DialbirdTimeFormatter.formatClockTime(epochSec: Int64(minutes) * 60, use24Hour: use24Hour, timeZone: utc, locale: locale)
    }

    static func endsNextDay(start: Int, end: Int) -> Bool {
        end <= start
    }

    /// For example "Monday to Friday · 23:00–01:00 (next day)"; empty when the stored schedule cannot be read.
    static func summary(
        _ rule: AutoDvrRuleEntity,
        use24Hour: Bool,
        locale: Locale,
        localize: (String, [Any]) -> String
    ) -> String {
        let start = Int(rule.recurrenceStartMinutes)
        let schedule = RecurringSchedule.shared
        guard (0..<1440).contains(start), schedule.isValidDuration(durationMinutes: rule.recurrenceDurationMinutes) else { return "" }
        let chosen = days(rule.recurrenceRule)
        let monthlyDay = Int(schedule.dayOfMonth(recurrenceRule: rule.recurrenceRule))
        let dayText: String
        if monthlyDay > 0 {
            dayText = localize("recurring_monthly", [Int64(monthlyDay)])
        } else if chosen.count == 7 {
            dayText = localize("recurring_every_day", [])
        } else if chosen == Set(1...5) {
            dayText = localize("recurring_weekdays", [])
        } else if !chosen.isEmpty {
            dayText = weekdayList(chosen, locale: locale)
        } else {
            return ""
        }
        let end = Int(schedule.endMinutes(startMinutes: rule.recurrenceStartMinutes, durationMinutes: rule.recurrenceDurationMinutes))
        let range = "\(clock(start, use24Hour: use24Hour, locale: locale))–\(clock(end, use24Hour: use24Hour, locale: locale))"
        return "\(dayText) · \(endsNextDay(start: start, end: end) ? localize("recurring_next_day", [range]) : range)"
    }

    static func problem(
        channelId: String?,
        days: Set<Int>,
        monthlyDay: Int,
        start: Int,
        end: Int,
        existingRules: [AutoDvrRuleEntity],
        excludingRuleId: String?
    ) -> Problem? {
        guard let channelId, !channelId.isEmpty else { return .channel }
        if days.isEmpty, monthlyDay == 0 { return .days }
        let schedule = RecurringSchedule.shared
        let duration = schedule.durationBetween(startMinutes: Int32(start), endMinutes: Int32(end))
        guard schedule.isValidDuration(durationMinutes: duration) else { return .time }
        let other = schedule.overlappingRule(
            rules: existingRules,
            channelId: channelId,
            days: kotlinDays(days),
            startMinutes: Int32(start),
            durationMinutes: duration,
            excludeRuleId: excludingRuleId ?? ""
        )
        return other.map { .overlap($0.label) }
    }
}

/// Day and time rows of a repeating rule. `monthlyDay` is set for a monthly rule from a backup until days are picked.
struct RecurringScheduleSection: View {
    @Environment(AppModel.self) private var model
    @Environment(\.dialbirdTheme) private var theme

    @Binding var days: Set<Int>
    let monthlyDay: Int
    @Binding var start: Int
    @Binding var end: Int
    let problem: RecurringRuleFormat.Problem?

    private var use24Hour: Bool { model.shellSlice.use24HourTime }

    var body: some View {
        let locale = model.activeLocale
        Section(model.loc("recurring_days")) {
            Button(model.loc("recurring_every_day")) { days = Set(1...7) }
            Button(model.loc("recurring_weekdays")) { days = Set(1...5) }
            ForEach(RecurringRuleFormat.weekOrder(locale: locale), id: \.self) { day in
                Toggle(RecurringRuleFormat.weekdayName(day, locale: locale), isOn: Binding(
                    get: { days.contains(day) },
                    set: { isOn in
                        if isOn { days.insert(day) } else { days.remove(day) }
                    }
                ))
            }
            if monthlyDay > 0, days.isEmpty {
                Text(model.loc("recurring_monthly", Int64(monthlyDay)))
            }
            if RecurringSchedule.shared.rulesForDays(days: RecurringRuleFormat.kotlinDays(days), preferred: "").count > 1 {
                Text(model.loc("recurring_split_note"))
                    .font(DialbirdTheme.font(12))
                    .foregroundStyle(theme.textMuted)
            }
        }
        Section {
            timeRow("recurring_start_title", minutes: Binding(
                get: { start },
                set: { newStart in
                    // Moving the start keeps the length; the end is a separate choice.
                    end = (newStart + (end - start + 1440) % 1440) % 1440
                    start = newStart
                }
            ), locale: locale)
            timeRow("recurring_end_title", minutes: $end, locale: locale)
            if start != end, RecurringRuleFormat.endsNextDay(start: start, end: end) {
                Text("\(model.loc("recurring_end_title")): \(model.loc("recurring_next_day", RecurringRuleFormat.clock(end, use24Hour: use24Hour, locale: locale)))")
                    .font(DialbirdTheme.font(12))
                    .foregroundStyle(theme.textMuted)
            }
        } footer: {
            VStack(alignment: .leading, spacing: 6) {
                // The rules follow the device clock, not the time zone chosen for the guide.
                Text(model.loc("recurring_zone_note", TimeZone.current.identifier))
                if let problem {
                    Text(problemText(problem)).foregroundStyle(theme.error)
                }
            }
        }
    }

    private func problemText(_ problem: RecurringRuleFormat.Problem) -> String {
        switch problem {
        case .channel: return model.loc("recurring_err_channel")
        case .days: return model.loc("recurring_err_days")
        case .time: return model.loc("recurring_err_time")
        case .overlap(let name): return model.loc("recurring_err_overlap", name)
        }
    }

    @ViewBuilder
    private func timeRow(_ titleKey: String, minutes: Binding<Int>, locale: Locale) -> some View {
        #if os(tvOS)
        HStack {
            Text("\(model.loc(titleKey)): \(RecurringRuleFormat.clock(minutes.wrappedValue, use24Hour: use24Hour, locale: locale))")
            Spacer()
            ForEach([-60, -5, 5, 60], id: \.self) { step in
                let amount = model.loc("common_minutes_label", Int64(abs(step)))
                let title = "\(step < 0 ? "−" : "+")\(amount)"
                Button(title) {
                    minutes.wrappedValue = (minutes.wrappedValue + step + 1440) % 1440
                }
                .buttonStyle(.bordered)
                .accessibilityLabel("\(model.loc(titleKey)), \(title)")
            }
        }
        #else
        DatePicker(
            model.loc(titleKey),
            selection: Binding(
                get: { Date(timeIntervalSince1970: TimeInterval(minutes.wrappedValue * 60)) },
                set: { date in
                    let total = Int((date.timeIntervalSince1970 / 60).rounded(.down))
                    minutes.wrappedValue = ((total % 1440) + 1440) % 1440
                }
            ),
            displayedComponents: .hourAndMinute
        )
        .environment(\.timeZone, RecurringRuleFormat.utc)
        .environment(\.locale, clockLocale(locale))
        #endif
    }

    private func clockLocale(_ locale: Locale) -> Locale {
        var components = Locale.Components(locale: locale)
        components.hourCycle = use24Hour ? .zeroToTwentyThree : .oneToTwelve
        return Locale(components: components)
    }
}
