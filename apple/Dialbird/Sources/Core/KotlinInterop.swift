import Foundation
import DialbirdCore

extension Data {
    init(kotlinByteArray: KotlinByteArray) {
        let count = Int(kotlinByteArray.size)
        var bytes = [UInt8](repeating: 0, count: max(0, count))
        for i in 0..<count {
            bytes[i] = UInt8(bitPattern: kotlinByteArray.get(index: Int32(i)))
        }
        self.init(bytes)
    }

    func toKotlinByteArray() -> KotlinByteArray {
        let arr = KotlinByteArray(size: Int32(count))
        withUnsafeBytes { raw in
            guard let ptr = raw.bindMemory(to: Int8.self).baseAddress else { return }
            for i in 0..<count {
                arr.set(index: Int32(i), value: ptr[i])
            }
        }
        return arr
    }
}

func toKotlinBooleanArray(_ bits: [Bool]) -> KotlinBooleanArray {
    let arr = KotlinBooleanArray(size: Int32(bits.count))
    for i in 0..<bits.count {
        arr.set(index: Int32(i), value: bits[i])
    }
    return arr
}

/// Formats localized printf-style templates (`%@`, `%s`, `%lld`, `%d`, `%1$@`, `%1$lld`, `%%`)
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

        // Skip optional width/flags like `02` or `.1`
        while scan < template.endIndex,
              template[scan].isNumber || template[scan] == "." || template[scan] == "-" || template[scan] == "+" {
            scan = template.index(after: scan)
        }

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
                    result.append(String(n.int64Value))
                } else {
                    result.append(String(describing: value))
                }
            case "llu", "lu", "u":
                if let n = value as? NSNumber {
                    result.append(String(n.uint64Value))
                } else {
                    result.append(String(describing: value))
                }
            case "f":
                if let n = value as? NSNumber {
                    result.append(String(format: "%.1f", n.doubleValue))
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

enum DialbirdTimeFormatter {
    static func resolvedTimeZone(useDeviceLocal: Bool, manualId: String) -> TimeZone {
        if !useDeviceLocal, !manualId.isEmpty, let tz = TimeZone(identifier: manualId) {
            return tz
        }
        return .current
    }

    static func formatClockTime(
        epochSec: Int64,
        use24Hour: Bool,
        timeZone: TimeZone = .current
    ) -> String {
        let formatter = DateFormatter()
        formatter.timeZone = timeZone
        formatter.locale = Locale(identifier: use24Hour ? "en_GB" : "en_US_POSIX")
        formatter.dateFormat = use24Hour ? "HH:mm" : "h:mm a"
        return formatter.string(from: Date(timeIntervalSince1970: TimeInterval(epochSec)))
    }

    static func formatDateAndTime(
        epochMs: Int64,
        use24Hour: Bool,
        timeZone: TimeZone = .current
    ) -> String {
        let formatter = DateFormatter()
        formatter.timeZone = timeZone
        formatter.locale = Locale.current
        formatter.dateStyle = .medium
        formatter.timeStyle = .short
        if use24Hour {
            formatter.locale = Locale(identifier: "en_GB")
        }
        return formatter.string(from: Date(timeIntervalSince1970: TimeInterval(epochMs) / 1000.0))
    }

    static func formatDuration(ms: Int64) -> String {
        let totalSec = max(0, ms / 1000)
        let hours = totalSec / 3600
        let mins = (totalSec % 3600) / 60
        let secs = totalSec % 60
        if hours > 0 {
            return String(format: "%d:%02d:%02d", hours, mins, secs)
        }
        return String(format: "%d:%02d", mins, secs)
    }
}
