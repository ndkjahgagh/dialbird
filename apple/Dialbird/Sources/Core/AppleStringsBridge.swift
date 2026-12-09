import Foundation
import DialbirdCore

/// Localized runtime string resolver backed by `Localizable.xcstrings` across 18 languages,
/// with dynamic bundle override so language changes take effect immediately across shared screens.
final class AppleStringsBridge: NSObject, AppleStringsDelegate {
    private let lock = NSLock()
    private var activeLanguageTag: String = ""
    private var activeBundle: Bundle = .main
    private var cachedStringsDict: [String: Any]?
    private var cachedStringsDictBundlePath: String?

    func setLanguageTag(_ tag: String) {
        let clean = tag.trimmingCharacters(in: .whitespacesAndNewlines)
        lock.lock()
        defer { lock.unlock() }
        if clean == activeLanguageTag && (clean.isEmpty || activeBundle != .main) {
            return
        }
        activeLanguageTag = clean
        if clean.isEmpty {
            activeBundle = .main
            return
        }
        let candidates = [
            clean,
            clean == "zh-CN" || clean == "zh" ? "zh-Hans" : clean,
            clean == "pt" ? "pt-BR" : clean,
            String(clean.prefix(2)),
        ]
        for candidate in candidates {
            if let path = Bundle.main.path(forResource: candidate, ofType: "lproj"),
               let bundle = Bundle(path: path) {
                activeBundle = bundle
                return
            }
        }
        activeBundle = .main
    }

    func string(forKey resourceKey: String, fallback: String? = nil, args: [Any] = []) -> String {
        let (bundle, _) = currentBundleAndLang()
        let template = bundle.localizedString(forKey: resourceKey, value: fallback ?? resourceKey, table: "Localizable")
        return dialbirdFormatString(template, args: args)
    }

    func pluralString(forKey resourceKey: String, count: Int, args: [Any] = []) -> String {
        let (bundle, langTag) = currentBundleAndLang()
        let template = resolvePluralTemplate(
            bundle: bundle,
            resourceKey: resourceKey,
            count: count,
            languageTag: langTag
        )
        return Self.formatPluralTemplate(template, count: count, args: args)
    }

    /// Formats an already-resolved plural template (e.g. `"%1$lld sources"` or `"%1$@ · %2$lld ch"`)
    /// using safe Swift argument mapping without C varargs (`String.localizedStringWithFormat`).
    static func formatPluralTemplate(_ template: String, count: Int, args: [Any]) -> String {
        if args.isEmpty {
            return dialbirdFormatString(template, args: [Int64(count)])
        }
        let maxPos = highestPlaceholderPosition(in: template)
        if args.count >= maxPos && maxPos > 0 {
            return dialbirdFormatString(template, args: args)
        }
        if firstPlaceholderIsString(in: template) {
            return dialbirdFormatString(template, args: args + [Int64(count)])
        }
        return dialbirdFormatString(template, args: [Int64(count)] + args)
    }

    func str(key: VmStringKey, args: [Any]) -> String {
        string(forKey: key.name.lowercased(), args: args)
    }

    func quantity(key: VmPluralKey, count: Int32, args: [Any]) -> String {
        pluralString(forKey: key.name.lowercased(), count: Int(count), args: args)
    }

    private func currentBundleAndLang() -> (Bundle, String) {
        lock.lock()
        defer { lock.unlock() }
        return (activeBundle, activeLanguageTag)
    }

    private func loadStringsDict(for bundle: Bundle) -> [String: Any]? {
        let path = bundle.bundlePath
        lock.lock()
        if cachedStringsDictBundlePath == path {
            let cached = cachedStringsDict
            lock.unlock()
            return cached
        }
        lock.unlock()

        let url = bundle.url(forResource: "Localizable", withExtension: "stringsdict")
            ?? Bundle.main.url(forResource: "Localizable", withExtension: "stringsdict")
        let loaded = url.flatMap { NSDictionary(contentsOf: $0) as? [String: Any] }

        lock.lock()
        cachedStringsDictBundlePath = path
        cachedStringsDict = loaded
        lock.unlock()
        return loaded
    }

    private func resolvePluralTemplate(
        bundle: Bundle,
        resourceKey: String,
        count: Int,
        languageTag: String
    ) -> String {
        if let dict = loadStringsDict(for: bundle),
           let entry = dict[resourceKey] as? [String: Any],
           let formatKey = entry["NSStringLocalizedFormatKey"] as? String {
            let category = Self.cldrPluralCategory(for: count, languageTag: languageTag)
            var resolved = formatKey
            let pattern = #"%#@([^@]+)@"#
            if let regex = try? NSRegularExpression(pattern: pattern) {
                let matches = regex.matches(in: formatKey, range: NSRange(formatKey.startIndex..., in: formatKey))
                for match in matches.reversed() {
                    guard let fullRange = Range(match.range, in: formatKey),
                          let varRange = Range(match.range(at: 1), in: formatKey) else { continue }
                    let varName = String(formatKey[varRange])
                    if let varDict = entry[varName] as? [String: Any] {
                        let chosen = (varDict[category] as? String)
                            ?? (varDict["other"] as? String)
                            ?? (varDict["one"] as? String)
                            ?? ""
                        resolved.replaceSubrange(fullRange, with: chosen)
                    }
                }
            }
            if !resolved.isEmpty && !resolved.contains("%#@") {
                return resolved
            }
        }
        let raw = bundle.localizedString(forKey: resourceKey, value: resourceKey, table: "Localizable")
        return raw
    }

    static func cldrPluralCategory(for count: Int, languageTag: String) -> String {
        let n = abs(count)
        let lang = (languageTag.isEmpty ? (Locale.current.language.languageCode?.identifier ?? "en") : languageTag)
            .lowercased()
        if lang.hasPrefix("zh") || lang.hasPrefix("ja") || lang.hasPrefix("ko") {
            return "other"
        }
        if lang.hasPrefix("ar") {
            if n == 0 { return "zero" }
            if n == 1 { return "one" }
            if n == 2 { return "two" }
            let mod100 = n % 100
            if (3...10).contains(mod100) { return "few" }
            if (11...99).contains(mod100) { return "many" }
            return "other"
        }
        if lang.hasPrefix("uk") || lang.hasPrefix("ru") {
            let mod10 = n % 10
            let mod100 = n % 100
            if mod10 == 1 && mod100 != 11 { return "one" }
            if (2...4).contains(mod10) && !(12...14).contains(mod100) { return "few" }
            if mod10 == 0 || (5...9).contains(mod10) || (11...14).contains(mod100) { return "many" }
            return "other"
        }
        if lang.hasPrefix("pl") {
            if n == 1 { return "one" }
            let mod10 = n % 10
            let mod100 = n % 100
            if (2...4).contains(mod10) && !(12...14).contains(mod100) { return "few" }
            if (0...1).contains(mod10) || (5...9).contains(mod10) || (12...14).contains(mod100) { return "many" }
            return "other"
        }
        if lang.hasPrefix("fr") || lang.hasPrefix("hi") || lang.hasPrefix("pt") {
            return (n == 0 || n == 1) ? "one" : "other"
        }
        return n == 1 ? "one" : "other"
    }

    private static func highestPlaceholderPosition(in template: String) -> Int {
        guard let regex = try? NSRegularExpression(pattern: #"%(\d+)\$"#) else { return 0 }
        let matches = regex.matches(in: template, range: NSRange(template.startIndex..., in: template))
        var maxPos = 0
        for m in matches {
            if let r = Range(m.range(at: 1), in: template), let v = Int(template[r]) {
                maxPos = max(maxPos, v)
            }
        }
        if maxPos == 0, let seqRegex = try? NSRegularExpression(pattern: #"(?<!%)%[0-9.\-+]*[a-zA-Z@]+"#) {
            return seqRegex.numberOfMatches(in: template, range: NSRange(template.startIndex..., in: template))
        }
        return maxPos
    }

    private static func firstPlaceholderIsString(in template: String) -> Bool {
        if let regex = try? NSRegularExpression(pattern: #"%1\$[0-9.\-+]*([@s])"#),
           regex.firstMatch(in: template, range: NSRange(template.startIndex..., in: template)) != nil {
            return true
        }
        if let seq = try? NSRegularExpression(pattern: #"(?<!%)%[0-9.\-+]*([a-zA-Z@]+)"#),
           let m = seq.firstMatch(in: template, range: NSRange(template.startIndex..., in: template)),
           let r = Range(m.range(at: 1), in: template) {
            let spec = template[r]
            return spec == "@" || spec == "s"
        }
        return false
    }
}
