import Foundation

/// Single source of truth for the 18 bundled Apple localizations (matching `Localizable.xcstrings`
/// and `Info-iOS.plist`/`Info-tvOS.plist`), shared by `AppleStringsBridge`, `OnboardingView`, and `SettingsView`.
struct DialbirdLocaleOption: Identifiable, Hashable, Sendable {
    var id: String { tag }
    let tag: String
    let nativeName: String
}

enum DialbirdLocales {
    static let supported: [DialbirdLocaleOption] = [
        DialbirdLocaleOption(tag: "en", nativeName: "English"),
        DialbirdLocaleOption(tag: "es", nativeName: "Español"),
        DialbirdLocaleOption(tag: "fr", nativeName: "Français"),
        DialbirdLocaleOption(tag: "de", nativeName: "Deutsch"),
        DialbirdLocaleOption(tag: "it", nativeName: "Italiano"),
        DialbirdLocaleOption(tag: "pt-BR", nativeName: "Português (Brasil)"),
        DialbirdLocaleOption(tag: "nl", nativeName: "Nederlands"),
        DialbirdLocaleOption(tag: "pl", nativeName: "Polski"),
        DialbirdLocaleOption(tag: "tr", nativeName: "Türkçe"),
        DialbirdLocaleOption(tag: "sv", nativeName: "Svenska"),
        DialbirdLocaleOption(tag: "el", nativeName: "Ελληνικά"),
        DialbirdLocaleOption(tag: "uk", nativeName: "Українська"),
        DialbirdLocaleOption(tag: "ru", nativeName: "Русский"),
        DialbirdLocaleOption(tag: "zh-Hans", nativeName: "简体中文"),
        DialbirdLocaleOption(tag: "ja", nativeName: "日本語"),
        DialbirdLocaleOption(tag: "ko", nativeName: "한국어"),
        DialbirdLocaleOption(tag: "hi", nativeName: "हिन्दी"),
        DialbirdLocaleOption(tag: "ar", nativeName: "العربية"),
    ]

    static func options(systemDefaultLabel: String) -> [DialbirdLocaleOption] {
        [DialbirdLocaleOption(tag: "", nativeName: systemDefaultLabel)] + supported
    }

    // Use the language actually served by the catalog, even when the system's
    // first choice is unavailable or a synced preference came from a different platform.
    static func resolvedTag(_ raw: String, preferredLanguages: [String]? = nil) -> String {
        let clean = normalizedTag(raw)
        let candidates = clean.isEmpty ? (preferredLanguages ?? Locale.preferredLanguages) : [clean]
        for candidate in candidates {
            let tag = normalizedTag(candidate)
            if supported.contains(where: { $0.tag == tag }) { return tag }
        }
        return "en"
    }

    static func normalizedTag(_ raw: String) -> String {
        let clean = raw.trimmingCharacters(in: .whitespacesAndNewlines)
            .replacingOccurrences(of: "_", with: "-")
        if clean.isEmpty { return "" }
        let lower = clean.lowercased()
        if lower == "zh" || ["zh-cn", "zh-sg", "zh-hans"].contains(where: {
            lower == $0 || lower.hasPrefix($0 + "-")
        }) {
            return "zh-Hans"
        }
        if lower == "pt" || lower.hasPrefix("pt-") {
            return "pt-BR"
        }
        if let exact = supported.first(where: { $0.tag.caseInsensitiveCompare(clean) == .orderedSame }) {
            return exact.tag
        }
        let base = lower.split(separator: "-").first.map(String.init) ?? lower
        if let matched = supported.first(where: { $0.tag.lowercased() == base }) {
            return matched.tag
        }
        return clean
    }
}
