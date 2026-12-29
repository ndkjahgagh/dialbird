import XCTest
import Security
import DialbirdCore
@testable import Dialbird

final class AppleLocalizationTests: XCTestCase {

    override func setUp() {
        super.setUp()
        AppleCryptoBridge.shared.register()
        AppleSmbClient.shared.register()
        ApplePinnedHttpBridge.shared.register(provider: ApplePinnedHttpProvider.shared)
    }


    func testDialbirdFormatStringAndStringsBridge() throws {
        let bridge = AppleStringsBridge()
        bridge.setLanguageTag("en")
        XCTAssertEqual(
            dialbirdFormatString("Synced %1$@ (%2$lld channels)", args: ["TestSource", NSNumber(value: 42)]),
            "Synced TestSource (42 channels)"
        )
        XCTAssertEqual(
            dialbirdFormatString("%02d:%02d %.2f", args: [NSNumber(value: 5), NSNumber(value: 9), NSNumber(value: 3.14159)]),
            "05:09 3.14"
        )
        XCTAssertNotEqual(bridge.string(forKey: "nav_tv_guide"), "nav_tv_guide")

        // Exercise single-arg and multi-arg plural formatting without C-vararg crash.
        XCTAssertTrue(bridge.pluralString(forKey: "sources", count: 3).contains("3"))
        XCTAssertEqual(
            AppleStringsBridge.formatPluralTemplate("%1$@ · %2$lld ch", count: 14, args: ["MyIPTV"]),
            "MyIPTV · 14 ch"
        )
        XCTAssertEqual(
            AppleStringsBridge.formatPluralTemplate("Save current layout (%1$@ · %2$lld channels)", count: 4, args: ["2x2"]),
            "Save current layout (2x2 · 4 channels)"
        )
        XCTAssertEqual(
            AppleStringsBridge.formatPluralTemplate("Artwork could not load (%1$@ · %2$lld failed)", count: 2, args: ["Jellyfin"]),
            "Artwork could not load (Jellyfin · 2 failed)"
        )
        XCTAssertEqual(
            AppleStringsBridge.formatPluralTemplate("%1$lld of %2$lld tiles", count: 2, args: [4]),
            "2 of 4 tiles"
        )

        // Also invoke bridge.pluralString directly on multi-arg plural keys to ensure no EXC_BAD_ACCESS.
        let mvMsg = bridge.pluralString(forKey: "multiview_save_current_layout", count: 4, args: ["2x2"])
        XCTAssertNotEqual(mvMsg, "multiview_save_current_layout")
        XCTAssertTrue(mvMsg.contains("2x2"))
        XCTAssertTrue(mvMsg.contains("4"))
    }

    func testGermanSyncFailureUsesCatalog() {
        let bridge = AppleStringsBridge()
        bridge.setLanguageTag("de")
        let translated = bridge.syncText(resource: "err_sync_provider_timeout", count: -1, fallback: "fallback", args: [])
        XCTAssertTrue(translated.contains("Zeitüberschreitung"))
    }

    func testUnnamedChapterLabelIsSingularAndNumberedInEveryLanguage() {
        let bridge = AppleStringsBridge()
        for locale in DialbirdLocales.supported {
            bridge.setLanguageTag(locale.tag)
            let label = bridge.string(forKey: "player_chapter_number", args: [Int64(3)])
            XCTAssertTrue(label.contains("3"), "\(locale.tag): \(label)")
            XCTAssertNotEqual(label, "player_chapter_number", locale.tag)
        }
        for (tag, expected) in [("en", "Chapter 3"), ("es", "Capítulo 3"), ("fr", "Chapitre 3"), ("ru", "Глава 3")] {
            bridge.setLanguageTag(tag)
            XCTAssertEqual(bridge.string(forKey: "player_chapter_number", args: [Int64(3)]), expected)
        }
    }

    func testPlaybackTimelineLabelExistsInEveryLanguage() {
        let bridge = AppleStringsBridge()
        var labels: Set<String> = []
        for locale in DialbirdLocales.supported {
            bridge.setLanguageTag(locale.tag)
            labels.insert(bridge.string(forKey: "a11y_playback_timeline_slider"))
        }
        XCTAssertFalse(labels.contains("a11y_playback_timeline_slider"))
        XCTAssertEqual(labels.count, DialbirdLocales.supported.count)
    }

    func testDialbirdTimeFormatterCachingAndConsistency() throws {
        let utc = try XCTUnwrap(TimeZone(identifier: "UTC"))
        let t24 = DialbirdTimeFormatter.formatClockTime(epochSec: 1_700_000_000, use24Hour: true, timeZone: utc)
        let t24Repeat = DialbirdTimeFormatter.formatClockTime(epochSec: 1_700_000_000, use24Hour: true, timeZone: utc)
        XCTAssertEqual(t24, t24Repeat)
        XCTAssertEqual(t24, "22:13")

        let t12 = DialbirdTimeFormatter.formatClockTime(epochSec: 1_700_000_000, use24Hour: false, timeZone: utc)
        XCTAssertTrue(t12.contains("10:13"))

        let dt = DialbirdTimeFormatter.formatDateAndTime(epochMs: 1_700_000_000_000, use24Hour: true, timeZone: utc)
        XCTAssertFalse(dt.isEmpty)
        let dtEn = DialbirdTimeFormatter.formatDateAndTime(
            epochMs: 1_700_000_000_000, use24Hour: true, timeZone: utc, locale: Locale(identifier: "en_US")
        )
        let dtFr = DialbirdTimeFormatter.formatDateAndTime(
            epochMs: 1_700_000_000_000, use24Hour: true, timeZone: utc, locale: Locale(identifier: "fr_FR")
        )
        XCTAssertNotEqual(dtEn, dtFr, "L02: DialbirdTimeFormatter must vary localized date/time output by Locale")
        XCTAssertEqual(DialbirdTimeFormatter.formatDuration(ms: 3_665_000), "1:01:05")
    }

    func testVodDownloadManagerContainmentAndMultiLocalePlurals() throws {
        let tmpDir = FileManager.default.temporaryDirectory
            .appendingPathComponent("dialbird_dl_test_\(UUID().uuidString)", isDirectory: true)
        defer { try? FileManager.default.removeItem(at: tmpDir) }

        let mgr = AppleVodDownloadManager(customDirectoryURL: tmpDir)
        XCTAssertEqual(mgr.downloadsDirPath(), tmpDir.path)
        let inside = tmpDir.appendingPathComponent("demo_movie.mp4", isDirectory: false)
        let outside = tmpDir.deletingLastPathComponent()
            .appendingPathComponent("dialbird_outside_\(UUID().uuidString).mp4", isDirectory: false)
        defer { try? FileManager.default.removeItem(at: outside) }
        try Data([1]).write(to: inside)
        try Data([1]).write(to: outside)
        XCTAssertFalse(mgr.deleteLocalFile(path: outside.path))
        XCTAssertFalse(mgr.deleteLocalFile(path: "\(tmpDir.path)/../\(outside.lastPathComponent)"))
        XCTAssertTrue(FileManager.default.fileExists(atPath: outside.path))
        XCTAssertTrue(mgr.deleteLocalFile(path: inside.path))
        XCTAssertFalse(FileManager.default.fileExists(atPath: inside.path))

        // Verify new Slavic & CJK CLDR plural categories
        XCTAssertEqual(AppleStringsBridge.cldrPluralCategory(for: 1, languageTag: "ru"), "one")
        XCTAssertEqual(AppleStringsBridge.cldrPluralCategory(for: 3, languageTag: "ru"), "few")
        XCTAssertEqual(AppleStringsBridge.cldrPluralCategory(for: 12, languageTag: "ru"), "many")
        XCTAssertEqual(AppleStringsBridge.cldrPluralCategory(for: 2, languageTag: "pl"), "few")
        XCTAssertEqual(AppleStringsBridge.cldrPluralCategory(for: 5, languageTag: "ja"), "other")
        XCTAssertEqual(AppleStringsBridge.cldrPluralCategory(for: 1, languageTag: "ko"), "other")
    }

    func testCatalogFallbackDirectionAndPluralRulesMatchTheRenderedLanguage() {
        XCTAssertEqual(DialbirdLocales.normalizedTag("zh_Hans_CN"), "zh-Hans")
        XCTAssertEqual(DialbirdLocales.normalizedTag("pt-PT"), "pt-BR")
        XCTAssertNotEqual(DialbirdLocales.normalizedTag("zh-Hant-TW"), "zh-Hans")
        let preferences = ["he-IL", "ar-EG", "fr"]
        XCTAssertEqual(DialbirdLocales.resolvedTag("", preferredLanguages: preferences), "ar")
        XCTAssertEqual(AppleStringsBridge.resolveLocaleKeys(
            languageTag: "", availableKeys: ["fr", "en", "ar"], preferredLanguages: preferences
        ).first, "ar")
        XCTAssertEqual(AppleStringsBridge.resolveLocaleKeys(
            languageTag: "xx", availableKeys: ["ar", "fr", "en"]
        ).first, "en")
        let bridge = AppleStringsBridge(loctableOverride: [
            "fr": [:],
            "en": ["items": [
                "NSStringLocalizedFormatKey": "%#@count@",
                "count": ["one": "%1$lld item", "other": "%1$lld items"]
            ]]
        ])
        bridge.setLanguageTag("fr")
        XCTAssertEqual(bridge.pluralString(forKey: "items", count: 0), "0 items")
        XCTAssertEqual(AppleStringsBridge.cldrPluralCategory(for: .min, languageTag: "en"), "other")
    }

    func testAppleStringsBridgeRuntimeLocaleSwitchingAndPlurals() throws {
        XCTAssertEqual(DialbirdLocales.supported.count, 18)
        XCTAssertEqual(DialbirdLocales.normalizedTag("zh-CN"), "zh-Hans")
        XCTAssertEqual(DialbirdLocales.normalizedTag("zh"), "zh-Hans")
        XCTAssertEqual(DialbirdLocales.normalizedTag("pt"), "pt-BR")
        XCTAssertEqual(DialbirdLocales.normalizedTag("es_MX"), "es")
        let localeOptions = DialbirdLocales.options(systemDefaultLabel: "System Default")
        XCTAssertEqual(localeOptions.first { $0.tag.isEmpty }?.nativeName, "System Default")
        XCTAssertEqual(localeOptions.first { $0.tag == "fr" }?.nativeName, "Français")

        let loctable: [String: [String: Any]] = [
            "en": [
                "nav_tv_guide": "TV Guide",
                "sources": [
                    "NSStringLocalizedFormatKey": "%#@count@",
                    "count": [
                        "one": "%1$lld source",
                        "other": "%1$lld sources"
                    ]
                ],
                "onboarding_source_channels": [
                    "variations": [
                        "plural": [
                            "one": ["stringUnit": ["value": "%1$@ · %2$lld channel"]],
                            "other": ["stringUnit": ["value": "%1$@ · %2$lld channels"]]
                        ]
                    ]
                ],
                // Compiled .loctable representation for positional multi-arg plurals (%2$#@var@).
                "multiview_save_current_layout": [
                    "NSStringLocalizedFormatKey": "%2$#@count@",
                    "count": [
                        "one": "Save current layout (%1$@ · %2$lld channel)",
                        "other": "Save current layout (%1$@ · %2$lld channels)"
                    ]
                ],
                // Compiled .loctable representation with inline %2$#@var@ and unpositioned %lld inside varDict.
                "jellyfin_artwork_load_failed": [
                    "NSStringLocalizedFormatKey": "Artwork could not load (%1$@ · %2$#@failed@)",
                    "failed": [
                        "one": "%lld failed",
                        "other": "%lld failed"
                    ]
                ]
            ],
            "es": [
                "nav_tv_guide": "Guía de TV",
                "sources": [
                    "one": "%1$lld fuente",
                    "other": "%1$lld fuentes"
                ]
            ],
            "ru": [
                "nav_tv_guide": "Телепрограмма",
                "sources": [
                    "one": "%1$lld источник",
                    "few": "%1$lld источника",
                    "many": "%1$lld источников",
                    "other": "%1$lld источника"
                ]
            ],
            "ar": [
                "nav_tv_guide": "دليل التلفزيون",
                "sources": [
                    "zero": "لا توجد مصادر",
                    "one": "مصدر واحد",
                    "two": "مصدران",
                    "few": "%1$lld مصادر",
                    "many": "%1$lld مصدراً",
                    "other": "%1$lld مصدر"
                ]
            ]
        ]

        let bridge = AppleStringsBridge(loctableOverride: loctable)

        bridge.setLanguageTag("en")
        XCTAssertEqual(bridge.currentLanguageTag, "en")
        XCTAssertEqual(bridge.string(forKey: "nav_tv_guide"), "TV Guide")
        XCTAssertEqual(bridge.pluralString(forKey: "sources", count: 1), "1 source")
        XCTAssertEqual(bridge.pluralString(forKey: "sources", count: 5), "5 sources")
        XCTAssertEqual(bridge.pluralString(forKey: "onboarding_source_channels", count: 1, args: ["Home"]), "Home · 1 channel")
        XCTAssertEqual(bridge.pluralString(forKey: "onboarding_source_channels", count: 8, args: ["Home"]), "Home · 8 channels")
        XCTAssertEqual(
            bridge.pluralString(forKey: "multiview_save_current_layout", count: 1, args: ["1x1"]),
            "Save current layout (1x1 · 1 channel)"
        )
        XCTAssertEqual(
            bridge.pluralString(forKey: "multiview_save_current_layout", count: 4, args: ["2x2"]),
            "Save current layout (2x2 · 4 channels)"
        )
        XCTAssertEqual(
            bridge.pluralString(forKey: "jellyfin_artwork_load_failed", count: 2, args: ["Jellyfin"]),
            "Artwork could not load (Jellyfin · 2 failed)"
        )

        // Instant runtime switch to Spanish without .lproj bundles.
        bridge.setLanguageTag("es")
        XCTAssertEqual(bridge.currentLanguageTag, "es")
        XCTAssertEqual(bridge.string(forKey: "nav_tv_guide"), "Guía de TV")
        XCTAssertEqual(bridge.pluralString(forKey: "sources", count: 1), "1 fuente")
        XCTAssertEqual(bridge.pluralString(forKey: "sources", count: 4), "4 fuentes")

        // Russian CLDR one / few / many plural rules.
        bridge.setLanguageTag("ru")
        XCTAssertEqual(bridge.string(forKey: "nav_tv_guide"), "Телепрограмма")
        XCTAssertEqual(bridge.pluralString(forKey: "sources", count: 1), "1 источник")
        XCTAssertEqual(bridge.pluralString(forKey: "sources", count: 3), "3 источника")
        XCTAssertEqual(bridge.pluralString(forKey: "sources", count: 12), "12 источников")

        // Arabic CLDR zero / one / two / few / many plural rules.
        bridge.setLanguageTag("ar")
        XCTAssertEqual(bridge.pluralString(forKey: "sources", count: 0), "لا توجد مصادر")
        XCTAssertEqual(bridge.pluralString(forKey: "sources", count: 1), "مصدر واحد")
        XCTAssertEqual(bridge.pluralString(forKey: "sources", count: 2), "مصدران")
        XCTAssertEqual(bridge.pluralString(forKey: "sources", count: 5), "5 مصادر")
        XCTAssertEqual(bridge.pluralString(forKey: "sources", count: 15), "15 مصدراً")

        // Reset back to system default cleanly.
        bridge.setLanguageTag("")
        XCTAssertEqual(bridge.currentLanguageTag, "")
    }
}
