import Foundation
import DialbirdCore

/// Localized runtime string resolver backed by `Localizable.xcstrings` across 7 languages,
/// with dynamic bundle override so language changes take effect immediately across shared screens.
final class AppleStringsBridge: NSObject, AppleStringsDelegate {
    private let lock = NSLock()
    private var activeLanguageTag: String = ""
    private var activeBundle: Bundle = .main

    func setLanguageTag(_ tag: String) {
        lock.lock()
        defer { lock.unlock() }
        let clean = tag.trimmingCharacters(in: .whitespacesAndNewlines)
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
        let bundle: Bundle = {
            lock.lock()
            defer { lock.unlock() }
            return activeBundle
        }()
        let template = bundle.localizedString(forKey: resourceKey, value: fallback ?? resourceKey, table: "Localizable")
        return dialbirdFormatString(template, args: args)
    }

    func pluralString(forKey resourceKey: String, count: Int, args: [Any] = []) -> String {
        let bundle: Bundle = {
            lock.lock()
            defer { lock.unlock() }
            return activeBundle
        }()
        let raw = bundle.localizedString(forKey: resourceKey, value: resourceKey, table: "Localizable")
        let formattedCount = String.localizedStringWithFormat(raw, Int64(count))
        if args.isEmpty {
            return formattedCount
        }
        return dialbirdFormatString(formattedCount, args: [Int64(count)] + args)
    }

    func str(key: VmStringKey, args: [Any]) -> String {
        string(forKey: key.name.lowercased(), args: args)
    }

    func quantity(key: VmPluralKey, count: Int32, args: [Any]) -> String {
        pluralString(forKey: key.name.lowercased(), count: Int(count), args: args)
    }
}
