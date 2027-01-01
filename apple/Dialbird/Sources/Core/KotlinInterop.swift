import Foundation
import DialbirdCore

extension SourceType {
    /// Kotlin/Native exports `M3U_PLAYLIST` with an uppercase `U` after the digit (`m3UPlaylist`)
    /// rather than `m3uPlaylist`; expose `.m3uPlaylist` consistently across all Swift call sites.
    static var m3uPlaylist: SourceType {
        SourceType.companion.fromString(raw: "M3U_PLAYLIST")
    }
}

extension Data {
    init(kotlinByteArray: KotlinByteArray) {
        if kotlinByteArray.size <= 0 {
            self.init()
            return
        }
        self = AppleByteBridge.shared.toNSData(bytes: kotlinByteArray)
    }

    func toKotlinByteArray() -> KotlinByteArray {
        if isEmpty {
            return KotlinByteArray(size: 0)
        }
        return AppleByteBridge.shared.fromNSData(data: self)
    }
}

func toKotlinBooleanArray(_ bits: [Bool]) -> KotlinBooleanArray {
    let arr = KotlinBooleanArray(size: Int32(bits.count))
    for i in 0..<bits.count {
        arr.set(index: Int32(i), value: bits[i])
    }
    return arr
}

/// Normalizes Kotlin/Native SKIE suspend boolean return values (`Bool` or boxed `KotlinBoolean`) to `Bool`.
func dialbirdUnwrapBool(_ value: Any?) -> Bool {
    if let b = value as? Bool { return b }
    if let kb = value as? KotlinBoolean { return kb.boolValue }
    if let num = value as? NSNumber { return num.boolValue }
    return false
}

/// Formats localized printf-style templates (`%@`, `%s`, `%lld`, `%02d`, `%.2f`, `%1$@`, `%1$lld`, `%%`)
/// without C-variadic UB when Kotlin forwards boxed primitives inside `[Any]`.
func dialbirdFormatString(_ template: String, args: [Any]) -> String {
    guard !args.isEmpty, template.contains("%") else {
        return template.replacingOccurrences(of: "%%", with: "%")
    }
    var result = ""
    result.reserveCapacity(template.count + 16)
    var idx = template.startIndex
    var nextSequentialIndex = 0

    while idx < template.endIndex {
        let ch = template[idx]
        if ch != "%" {
            result.append(ch)
            idx = template.index(after: idx)
            continue
        }
        let afterPercent = template.index(after: idx)
        if afterPercent == template.endIndex {
            result.append("%")
            break
        }
        if template[afterPercent] == "%" {
            result.append("%")
            idx = template.index(after: afterPercent)
            continue
        }

        // Optional positional index e.g. %1$ or %2$
        var scan = afterPercent
        var explicitPos: Int? = nil
        var digits = ""
        while scan < template.endIndex, template[scan].isNumber {
            digits.append(template[scan])
            scan = template.index(after: scan)
        }
        if !digits.isEmpty, scan < template.endIndex, template[scan] == "$" {
            explicitPos = Int(digits)
            scan = template.index(after: scan)
        } else {
            scan = afterPercent
        }

        // Capture optional width/flags/precision like `02`, `.2`, `-10`, `+`
        let modStart = scan
        while scan < template.endIndex,
              template[scan].isNumber || template[scan] == "." || template[scan] == "-" || template[scan] == "+" {
            scan = template.index(after: scan)
        }
        let modifier = String(template[modStart..<scan])

        var consumed = false
        var spec = ""
        for length in ["lld", "llu", "ld", "lu", "d", "i", "u", "f", "@", "s"] {
            if template[scan...].hasPrefix(length) {
                spec = length
                scan = template.index(scan, offsetBy: length.count)
                consumed = true
                break
            }
        }

        if !consumed {
            result.append(ch)
            idx = afterPercent
            continue
        }

        let argIdx: Int
        if let pos = explicitPos {
            argIdx = pos - 1
        } else {
            argIdx = nextSequentialIndex
            nextSequentialIndex += 1
        }

        if argIdx >= 0 && argIdx < args.count {
            let value = args[argIdx]
            switch spec {
            case "lld", "ld", "d", "i":
                if let n = value as? NSNumber {
                    result.append(formatInteger(n.int64Value, modifier: modifier))
                } else if let i = value as? Int {
                    result.append(formatInteger(Int64(i), modifier: modifier))
                } else if let i = value as? Int64 {
                    result.append(formatInteger(i, modifier: modifier))
                } else if let i = value as? Int32 {
                    result.append(formatInteger(Int64(i), modifier: modifier))
                } else {
                    result.append(String(describing: value))
                }
            case "llu", "lu", "u":
                if let n = value as? NSNumber {
                    result.append(formatUnsignedInteger(n.uint64Value, modifier: modifier))
                } else if let u = value as? UInt64 {
                    result.append(formatUnsignedInteger(u, modifier: modifier))
                } else {
                    result.append(String(describing: value))
                }
            case "f":
                let dbl: Double? = (value as? NSNumber)?.doubleValue ?? (value as? Double) ?? (value as? Float).map(Double.init)
                if let d = dbl {
                    result.append(formatFloat(d, modifier: modifier))
                } else {
                    result.append(String(describing: value))
                }
            default:
                result.append(String(describing: value))
            }
        }
        idx = scan
    }
    return result
}

private func padDigits(_ digits: String, sign: String, modifier: String) -> String {
    let zeroPad = modifier.drop(while: { $0 == "+" || $0 == "-" }).hasPrefix("0")
    let leftAlign = modifier.contains("-")
    let widthStr = modifier.split(separator: ".").first.map {
        $0.filter { $0.isNumber }
    } ?? ""
    let width = Int(widthStr) ?? 0
    if width <= sign.count + digits.count {
        return sign + digits
    }
    let padCount = width - (sign.count + digits.count)
    if leftAlign {
        return sign + digits + String(repeating: " ", count: padCount)
    } else if zeroPad {
        return sign + String(repeating: "0", count: padCount) + digits
    } else {
        return String(repeating: " ", count: padCount) + sign + digits
    }
}

private func formatInteger(_ value: Int64, modifier: String) -> String {
    let showPlus = modifier.contains("+")
    let absStr = value == Int64.min ? "9223372036854775808" : String(abs(value))
    let sign = value < 0 ? "-" : (showPlus ? "+" : "")
    return padDigits(absStr, sign: sign, modifier: modifier)
}

private func formatUnsignedInteger(_ value: UInt64, modifier: String) -> String {
    padDigits(String(value), sign: "", modifier: modifier)
}

private func formatFloat(_ value: Double, modifier: String) -> String {
    let precision: Int
    if let dotIdx = modifier.firstIndex(of: ".") {
        let afterDot = modifier[modifier.index(after: dotIdx)...].prefix(while: { $0.isNumber })
        precision = min(12, max(0, Int(afterDot) ?? 1))
    } else {
        precision = 1
    }
    return String(format: "%.\(precision)f", value)
}

protocol TimeZonePreferenceBearing {
    var useDeviceLocalTimezone: Bool { get }
    var manualTimezoneId: String { get }
}

extension MainUiState: TimeZonePreferenceBearing {}

enum DialbirdTimeFormatter {
    private final class FormatterCacheStore: @unchecked Sendable {
        let lock = NSLock()
        private var cache: [String: DateFormatter] = [:]

        func format(
            forKey key: String,
            date: Date,
            build: () -> DateFormatter
        ) -> String {
            lock.lock()
            defer { lock.unlock() }
            let formatter: DateFormatter
            if let existing = cache[key] {
                formatter = existing
            } else {
                let created = build()
                if cache.count > 32 {
                    cache.removeAll(keepingCapacity: true)
                }
                cache[key] = created
                formatter = created
            }
            return formatter.string(from: date)
        }
    }

    private static let cacheStore = FormatterCacheStore()

    static func resolvedTimeZone(useDeviceLocal: Bool, manualId: String) -> TimeZone {
        if !useDeviceLocal, !manualId.isEmpty, let tz = TimeZone(identifier: manualId) {
            return tz
        }
        return .current
    }

    static func resolvedTimeZone<T: TimeZonePreferenceBearing>(for prefs: T) -> TimeZone {
        resolvedTimeZone(useDeviceLocal: prefs.useDeviceLocalTimezone, manualId: prefs.manualTimezoneId)
    }

    private static func formatCached(
        kind: String,
        date: Date,
        template24: String,
        template12: String,
        fallback24: String,
        fallback12: String,
        use24Hour: Bool,
        timeZone: TimeZone,
        locale: Locale
    ) -> String {
        let calId = Calendar.current.identifier
        let key = "\(kind)|\(use24Hour)|\(timeZone.identifier)|\(locale.identifier)|\(calId)"
        return cacheStore.format(forKey: key, date: date) {
            let f = DateFormatter()
            f.timeZone = timeZone
            var components = Locale.Components(identifier: locale.identifier)
            components.hourCycle = use24Hour ? .zeroToTwentyThree : .oneToTwelve
            f.locale = Locale(components: components)
            let template = use24Hour ? template24 : template12
            f.dateFormat = DateFormatter.dateFormat(fromTemplate: template, options: 0, locale: f.locale)
                ?? (use24Hour ? fallback24 : fallback12)
            return f
        }
    }

    static func formatClockTime(
        epochSec: Int64,
        use24Hour: Bool,
        timeZone: TimeZone = .current,
        locale: Locale = .current
    ) -> String {
        formatCached(
            kind: "clock",
            date: Date(timeIntervalSince1970: TimeInterval(epochSec)),
            template24: "Hm",
            template12: "hm",
            fallback24: "HH:mm",
            fallback12: "h:mm a",
            use24Hour: use24Hour,
            timeZone: timeZone,
            locale: locale
        )
    }

    static func formatDateAndTime(
        epochMs: Int64,
        use24Hour: Bool,
        timeZone: TimeZone = .current,
        locale: Locale = .current
    ) -> String {
        // L02: respect the active app locale with localized date+time template instead of hardcoding en_GB.
        formatCached(
            kind: "datetime",
            date: Date(timeIntervalSince1970: TimeInterval(epochMs) / 1000.0),
            template24: "yMMMdHm",
            template12: "yMMMdhm",
            fallback24: "d MMM yyyy HH:mm",
            fallback12: "MMM d, yyyy h:mm a",
            use24Hour: use24Hour,
            timeZone: timeZone,
            locale: locale
        )
    }

    static func programWindow(
        startSec: Int64, endSec: Int64, use24Hour: Bool, timeZone: TimeZone, locale: Locale
    ) -> String {
        let start = startSec.multipliedReportingOverflow(by: 1_000)
        let end = endSec.multipliedReportingOverflow(by: 1_000)
        guard !start.overflow, !end.overflow else { return "" }
        let from = formatDateAndTime(epochMs: start.partialValue, use24Hour: use24Hour, timeZone: timeZone, locale: locale)
        var calendar = Calendar.current
        calendar.timeZone = timeZone
        let sameDay = calendar.isDate(Date(timeIntervalSince1970: TimeInterval(startSec)),
                                      inSameDayAs: Date(timeIntervalSince1970: TimeInterval(endSec)))
        let to = sameDay
            ? formatClockTime(epochSec: endSec, use24Hour: use24Hour, timeZone: timeZone, locale: locale)
            : formatDateAndTime(epochMs: end.partialValue, use24Hour: use24Hour, timeZone: timeZone, locale: locale)
        return "\(from) – \(to)"
    }

    static func formatDuration(ms: Int64) -> String {
        let totalSec = max(0, ms / 1000)
        let hours = totalSec / 3600
        let mins = (totalSec % 3600) / 60
        let secs = totalSec % 60
        if hours > 0 {
            return String(format: "%lld:%02lld:%02lld", hours, mins, secs)
        }
        return String(format: "%lld:%02lld", mins, secs)
    }
}
