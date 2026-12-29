import Foundation
import DialbirdCore

/// Localized runtime string resolver backed by compiled `Localizable.xcstrings` (`Localizable.loctable`)
/// across 18 languages, supporting instant in-app locale switching and CLDR plural resolution across all
/// 27 plural keys without relying on legacy `.lproj` or `.stringsdict` bundles.
final class AppleStringsBridge: NSObject, AppleStringsDelegate, @unchecked Sendable {
    private static let missingSentinel = "\u{0000}__DIALBIRD_MISSING_LOC_KEY__"
    private static let pluralVarRegex = try? NSRegularExpression(pattern: #"%(?:(\d+)\$)?#@([^@]+)@"#)
    private static let unpositionedIntSpecRegex = try? NSRegularExpression(pattern: #"(%%)|%([0-9.\-+']*(?:ll|l)?[diu])"#)
    private static let positionalIndexRegex = try? NSRegularExpression(pattern: #"%(\d+)\$"#)
    private static let sequentialSpecRegex = try? NSRegularExpression(pattern: #"(?<!%)%[0-9.\-+]*[a-zA-Z@]+"#)
    private static let firstStringPosRegex = try? NSRegularExpression(pattern: #"%1\$[0-9.\-+]*([@s])"#)
    private static let firstSeqSpecRegex = try? NSRegularExpression(pattern: #"(?<!%)%[0-9.\-+]*([a-zA-Z@]+)"#)

    private let lock = NSLock()
    private let rootBundle: Bundle
    private let usingLoctableOverride: Bool
    private var localeChangeObserver: NSObjectProtocol?
    private var activeLanguageTag: String = ""
    private var activeBundle: Bundle
    private var activeLocale: Locale = .autoupdatingCurrent
    private var loctableLoaded = false
    private var loctableGeneration: UInt64 = 0
    private var cachedLoctable: [String: [String: Any]]?
    private var cachedLoctableKeys: Set<String> = []
    private var cachedLocaleKeysTag: String?
    private var cachedLocaleKeysPreferred: [String] = []
    private var cachedResolvedLocaleKeys: [String] = []
    private var cachedStringsDict: [String: Any]?
    private var cachedStringsDictBundlePath: String?

    init(bundle: Bundle = .main, loctableOverride: [String: [String: Any]]? = nil) {
        self.rootBundle = bundle
        self.activeBundle = bundle
        self.usingLoctableOverride = (loctableOverride != nil)
        if let loctableOverride {
            self.cachedLoctable = loctableOverride
            self.cachedLoctableKeys = Set(loctableOverride.keys)
            self.loctableLoaded = true
        }
        super.init()
        self.localeChangeObserver = NotificationCenter.default.addObserver(
            forName: NSLocale.currentLocaleDidChangeNotification,
            object: nil,
            queue: nil
        ) { [weak self] _ in
            guard let self else { return }
            self.lock.lock()
            self.cachedLocaleKeysTag = nil
            self.cachedLocaleKeysPreferred = []
            self.cachedResolvedLocaleKeys = []
            if !self.usingLoctableOverride {
                self.loctableGeneration &+= 1
                self.loctableLoaded = false
                self.cachedLoctable = nil
                self.cachedLoctableKeys = []
            }
            self.lock.unlock()
        }
    }

    deinit {
        if let observer = localeChangeObserver {
            NotificationCenter.default.removeObserver(observer)
        }
    }

    var currentLanguageTag: String {
        lock.lock()
        defer { lock.unlock() }
        return activeLanguageTag
    }

    func setLanguageTag(_ tag: String) {
        let normalized = DialbirdLocales.normalizedTag(tag)
        lock.lock()
        defer { lock.unlock() }
        if normalized == activeLanguageTag {
            return
        }
        activeLanguageTag = normalized
        cachedLocaleKeysTag = nil
        cachedLocaleKeysPreferred = []
        cachedResolvedLocaleKeys = []
        if !usingLoctableOverride {
            loctableGeneration &+= 1
            loctableLoaded = false
            cachedLoctable = nil
            cachedLoctableKeys = []
        }
        if normalized.isEmpty {
            activeLocale = .autoupdatingCurrent
            activeBundle = rootBundle
            return
        }
        activeLocale = Locale(identifier: normalized)
        // Also support legacy .lproj bundles if ever present alongside .loctable.
        let candidates = [
            normalized,
            normalized.replacingOccurrences(of: "-", with: "_"),
            String(normalized.prefix(2)),
        ]
        for candidate in candidates {
            if let path = rootBundle.path(forResource: candidate, ofType: "lproj"),
               let bundle = Bundle(path: path) {
                activeBundle = bundle
                return
            }
        }
        activeBundle = rootBundle
    }

    func string(forKey resourceKey: String, fallback: String? = nil, args: [Any] = []) -> String {
        let (bundle, langTag, locale, expectedGen) = currentSnapshot()

        // 1. Primary path: compiled Localizable.loctable (from Localizable.xcstrings) with exact runtime locale.
        if let (loctable, localeKeys) = loadLoctableSnapshot(for: langTag, expectedGen: expectedGen) {
            for locKey in localeKeys {
                if let raw = loctable[locKey]?[resourceKey] as? String {
                    return dialbirdFormatString(raw, args: args)
                }
            }
        }

        // 2. Native iOS/tvOS 16+ String Catalog locale lookup.
        let nativeLocalized = String(
            localized: String.LocalizationValue(resourceKey),
            table: "Localizable",
            bundle: bundle,
            locale: locale
        )
        if !nativeLocalized.isEmpty && nativeLocalized != resourceKey {
            return dialbirdFormatString(nativeLocalized, args: args)
        }

        // 3. Legacy bundle fallback.
        let legacy = bundle.localizedString(forKey: resourceKey, value: Self.missingSentinel, table: "Localizable")
        if legacy != Self.missingSentinel {
            return dialbirdFormatString(legacy, args: args)
        }
        return dialbirdFormatString(fallback ?? resourceKey, args: args)
    }

    func pluralString(forKey resourceKey: String, count: Int, args: [Any] = []) -> String {
        let (bundle, langTag, locale, expectedGen) = currentSnapshot()
        let template = resolvePluralTemplate(
            bundle: bundle,
            resourceKey: resourceKey,
            count: count,
            languageTag: langTag,
            locale: locale,
            expectedGen: expectedGen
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

    func syncText(resource: String, count: Int32, fallback: String, args: [Any]) -> String {
        let result = count < 0 ? string(forKey: resource, fallback: fallback, args: args)
                               : pluralString(forKey: resource, count: Int(count), args: args)
        return result.isEmpty || result == resource ? fallback : result
    }

    func str(key: VmStringKey, args: [Any]) -> String {
        string(forKey: key.name.lowercased(), args: args)
    }

    func quantity(key: VmPluralKey, count: Int32, args: [Any]) -> String {
        pluralString(forKey: key.name.lowercased(), count: Int(count), args: args)
    }

    private func currentSnapshot() -> (Bundle, String, Locale, UInt64) {
        lock.lock()
        defer { lock.unlock() }
        return (activeBundle, activeLanguageTag, activeLocale, loctableGeneration)
    }

    private func loadLoctableSnapshot(for languageTag: String, expectedGen: UInt64) -> ([String: [String: Any]], [String])? {
        lock.lock()
        if loctableLoaded {
            let cached = cachedLoctable
            let cachedTagMatch = (cachedLocaleKeysTag == languageTag)
            let cachedKeys = cachedResolvedLocaleKeys
            let available = cachedLoctableKeys
            let isOverride = usingLoctableOverride
            lock.unlock()
            if let cached {
                if cachedTagMatch && !cachedKeys.isEmpty {
                    return (cached, cachedKeys)
                }
                let resolved = resolvedLocaleKeys(for: languageTag, availableKeys: available)
                let allPresent = isOverride || resolved.allSatisfy { cached[$0] != nil || !available.contains($0) }
                if allPresent {
                    return (cached, resolved)
                }
            } else {
                return nil
            }
        } else {
            lock.unlock()
        }

        let preferred = languageTag.isEmpty ? Locale.preferredLanguages : []
        var loaded: [String: [String: Any]]? = nil
        var loadedAvailable: Set<String> = []
        var loadedResolved: [String] = []
        autoreleasepool {
            if let url = rootBundle.url(forResource: "Localizable", withExtension: "loctable"),
               let data = try? Data(contentsOf: url, options: .mappedIfSafe),
               let plist = (try? PropertyListSerialization.propertyList(from: data, options: [], format: nil)) as? NSDictionary {
                var available = Set<String>()
                for rawKey in plist.allKeys {
                    if let key = rawKey as? String, plist.object(forKey: key) is NSDictionary {
                        available.insert(key)
                    }
                }
                let resolved = Self.resolveLocaleKeys(
                    languageTag: languageTag,
                    availableKeys: available,
                    preferredLanguages: preferred
                )
                // P168: Bridge only the resolved locale tables instead of copying all 18 locales into Swift.
                var parsed: [String: [String: Any]] = [:]
                for locKey in resolved {
                    if let table = plist.object(forKey: locKey) as? [String: Any] {
                        parsed[locKey] = table
                    }
                }
                if !parsed.isEmpty {
                    loaded = parsed
                    loadedAvailable = available
                    loadedResolved = resolved
                }
            }
        }

        lock.lock()
        // Only commit a partial .loctable load if both the generation AND languageTag captured atomically
        // in currentSnapshot() still match the active locale state.
        if !usingLoctableOverride &&
            loctableGeneration == expectedGen &&
            activeLanguageTag == languageTag &&
            !loctableLoaded {
            cachedLoctable = loaded
            cachedLoctableKeys = loadedAvailable
            cachedLocaleKeysTag = languageTag
            cachedLocaleKeysPreferred = preferred
            cachedResolvedLocaleKeys = loadedResolved
            loctableLoaded = true
        }
        lock.unlock()
        guard let loaded else { return nil }
        return (loaded, loadedResolved)
    }

    private func resolvedLocaleKeys(for languageTag: String, availableKeys: Set<String>) -> [String] {
        // P145: Check tag cache BEFORE touching Locale.preferredLanguages on every lookup.
        lock.lock()
        if cachedLocaleKeysTag == languageTag && !cachedResolvedLocaleKeys.isEmpty {
            let result = cachedResolvedLocaleKeys
            lock.unlock()
            return result
        }
        let available = cachedLoctableKeys.isEmpty ? availableKeys : cachedLoctableKeys
        lock.unlock()

        let preferred = languageTag.isEmpty ? Locale.preferredLanguages : []
        let resolved = Self.resolveLocaleKeys(
            languageTag: languageTag,
            availableKeys: available,
            preferredLanguages: preferred
        )

        lock.lock()
        if activeLanguageTag == languageTag {
            if cachedLoctableKeys.isEmpty {
                cachedLoctableKeys = available
            }
            cachedLocaleKeysTag = languageTag
            cachedLocaleKeysPreferred = preferred
            cachedResolvedLocaleKeys = resolved
        }
        lock.unlock()
        return resolved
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
            ?? rootBundle.url(forResource: "Localizable", withExtension: "stringsdict")
        let loaded = url.flatMap { NSDictionary(contentsOf: $0) as? [String: Any] }

        lock.lock()
        cachedStringsDictBundlePath = path
        cachedStringsDict = loaded
        lock.unlock()
        return loaded
    }

    static func resolveLocaleKeys(
        languageTag: String,
        availableKeys: Set<String>,
        preferredLanguages: [String]? = nil
    ) -> [String] {
        guard !availableKeys.isEmpty else { return [] }
        // Foundation can choose the first available localization if none match.
        // A Set's order must never decide the fallback language.
        let availableList = availableKeys.sorted { lhs, rhs in
            if lhs == "en" || rhs == "en" { return lhs == "en" && rhs != "en" }
            return lhs < rhs
        }
        var ordered: [String] = []
        func appendUnique(_ key: String) {
            if availableKeys.contains(key), !ordered.contains(key) {
                ordered.append(key)
            }
        }
        func matchCaseInsensitive(_ candidate: String) {
            let dash = candidate.replacingOccurrences(of: "_", with: "-")
            let under = candidate.replacingOccurrences(of: "-", with: "_")
            if let exact = availableKeys.first(where: { $0.caseInsensitiveCompare(dash) == .orderedSame }) {
                appendUnique(exact)
            }
            if let exactUnder = availableKeys.first(where: { $0.caseInsensitiveCompare(under) == .orderedSame }) {
                appendUnique(exactUnder)
            }
        }

        let clean = DialbirdLocales.normalizedTag(languageTag)
        matchCaseInsensitive(DialbirdLocales.resolvedTag(clean, preferredLanguages: preferredLanguages))
        if !clean.isEmpty {
            matchCaseInsensitive(clean)
            for pref in Bundle.preferredLocalizations(from: availableList, forPreferences: [clean, languageTag]) {
                appendUnique(pref)
            }
            let base = clean.split(whereSeparator: { $0 == "-" || $0 == "_" }).first.map(String.init) ?? ""
            if !base.isEmpty {
                matchCaseInsensitive(base)
            }
        } else {
            let prefs = preferredLanguages ?? Locale.preferredLanguages
            for pref in Bundle.preferredLocalizations(from: availableList, forPreferences: prefs) {
                appendUnique(pref)
            }
            for pref in prefs {
                let norm = DialbirdLocales.normalizedTag(pref)
                if !norm.isEmpty {
                    matchCaseInsensitive(norm)
                }
            }
        }
        matchCaseInsensitive("en")
        return ordered
    }

    /// Resolves a compiled `.loctable` / `.stringsdict` plural dictionary entry (or `.xcstrings`
    /// `variations.plural` structure) into a concrete localized format template for `count`.
    static func resolvePluralEntry(_ entry: [String: Any], count: Int, languageTag: String) -> String? {
        let category = cldrPluralCategory(for: count, languageTag: languageTag)

        // Case 1: Compiled .loctable / .stringsdict NSStringLocalizedFormatKey with %#@var@ or %N$#@var@ substitutions.
        if let formatKey = entry["NSStringLocalizedFormatKey"] as? String {
            var resolved = formatKey
            if let regex = pluralVarRegex {
                for _ in 0..<4 {
                    let matches = regex.matches(in: resolved, range: NSRange(resolved.startIndex..., in: resolved))
                    if matches.isEmpty { break }
                    var didReplace = false
                    for match in matches.reversed() {
                        guard let fullRange = Range(match.range, in: resolved),
                              let varRange = Range(match.range(at: 2), in: resolved) else { continue }
                        let varName = String(resolved[varRange])
                        guard let varDict = entry[varName] as? [String: Any] else { continue }
                        var chosen = extractCategoryString(from: varDict, category: category) ?? ""
                        if match.range(at: 1).location != NSNotFound,
                           let posRange = Range(match.range(at: 1), in: resolved),
                           let pos = Int(resolved[posRange]), pos > 0 {
                            chosen = repositionUnindexedIntSpecifiers(in: chosen, position: pos)
                        }
                        resolved.replaceSubrange(fullRange, with: chosen)
                        didReplace = true
                    }
                    if !didReplace { break }
                }
            }
            let hasUnresolvedVar = pluralVarRegex?.firstMatch(
                in: resolved,
                range: NSRange(resolved.startIndex..., in: resolved)
            ) != nil
            if !resolved.isEmpty && !hasUnresolvedVar {
                return resolved
            }
        }

        // Case 2: Nested variations.plural dictionary.
        if let variations = entry["variations"] as? [String: Any],
           let plural = variations["plural"] as? [String: Any],
           let chosen = extractCategoryString(from: plural, category: category) {
            return chosen
        }

        // Case 3: Flat plural-category dictionary ({"one": "...", "other": "..."}).
        if let chosen = extractCategoryString(from: entry, category: category) {
            return chosen
        }
        return nil
    }

    private static func repositionUnindexedIntSpecifiers(in text: String, position: Int) -> String {
        guard let regex = unpositionedIntSpecRegex else { return text }
        let matches = regex.matches(in: text, range: NSRange(text.startIndex..., in: text))
        guard !matches.isEmpty else { return text }
        var result = text
        for match in matches.reversed() {
            guard match.range(at: 2).location != NSNotFound,
                  let fullRange = Range(match.range, in: result),
                  let specRange = Range(match.range(at: 2), in: result) else { continue }
            let spec = result[specRange]
            result.replaceSubrange(fullRange, with: "%\(position)$\(spec)")
        }
        return result
    }

    private static func extractCategoryString(from dict: [String: Any], category: String) -> String? {
        let fallbackOrder = [category, "other", "one", "many", "few", "two", "zero"]
        for key in fallbackOrder {
            if let s = dict[key] as? String {
                return s
            }
            if let nested = dict[key] as? [String: Any],
               let unit = nested["stringUnit"] as? [String: Any],
               let val = unit["value"] as? String {
                return val
            }
        }
        return nil
    }

    private func resolvePluralTemplate(
        bundle: Bundle,
        resourceKey: String,
        count: Int,
        languageTag: String,
        locale: Locale,
        expectedGen: UInt64
    ) -> String {
        // 1. Primary path: compiled Localizable.loctable from Localizable.xcstrings.
        if let (loctable, localeKeys) = loadLoctableSnapshot(for: languageTag, expectedGen: expectedGen) {
            for locKey in localeKeys {
                guard let value = loctable[locKey]?[resourceKey] else { continue }
                // A key absent in the selected language follows the source table's plural rules.
                let effectiveTag = locKey
                if let dict = value as? [String: Any],
                   let resolved = Self.resolvePluralEntry(dict, count: count, languageTag: effectiveTag) {
                    return resolved
                }
                if let flat = value as? String, !flat.isEmpty {
                    return flat
                }
            }
        }

        // 2. Legacy Localizable.stringsdict fallback.
        if let dict = loadStringsDict(for: bundle),
           let entry = dict[resourceKey] as? [String: Any],
           let resolved = Self.resolvePluralEntry(entry, count: count, languageTag: languageTag) {
            return resolved
        }

        // 3. Native iOS/tvOS 16+ String Catalog fallback.
        let native = String(
            localized: String.LocalizationValue(resourceKey),
            table: "Localizable",
            bundle: bundle,
            locale: locale
        )
        if !native.isEmpty && native != resourceKey {
            return native
        }
        return bundle.localizedString(forKey: resourceKey, value: resourceKey, table: "Localizable")
    }

    static func cldrPluralCategory(for count: Int, languageTag: String) -> String {
        let n = count.magnitude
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
        guard let regex = positionalIndexRegex else { return 0 }
        let matches = regex.matches(in: template, range: NSRange(template.startIndex..., in: template))
        var maxPos = 0
        for m in matches {
            if let r = Range(m.range(at: 1), in: template), let v = Int(template[r]) {
                maxPos = max(maxPos, v)
            }
        }
        if maxPos == 0, let seqRegex = sequentialSpecRegex {
            return seqRegex.numberOfMatches(in: template, range: NSRange(template.startIndex..., in: template))
        }
        return maxPos
    }

    private static func firstPlaceholderIsString(in template: String) -> Bool {
        if let regex = firstStringPosRegex,
           regex.firstMatch(in: template, range: NSRange(template.startIndex..., in: template)) != nil {
            return true
        }
        if let seq = firstSeqSpecRegex,
           let m = seq.firstMatch(in: template, range: NSRange(template.startIndex..., in: template)),
           let r = Range(m.range(at: 1), in: template) {
            let spec = template[r]
            return spec == "@" || spec == "s"
        }
        return false
    }
}
