import XCTest
import Security
import DialbirdCore
@testable import Dialbird

final class AppleTopShelfAndModelsTests: XCTestCase {

    func testChannelHintsRequireAnExplicitFrameRateAndPreferTitle() {
        let policy = ChannelDirectoryPolicy.shared
        XCTAssertEqual(policy.formatChannelHint(heightPx: 1080, title: "Sports FHD", tvgName: ""), "FHD")
        XCTAssertEqual(policy.formatChannelHint(heightPx: 1080, title: "Sports 50fps", tvgName: "Sports 60fps"), "FHD50")
        XCTAssertEqual(policy.formatChannelHint(heightPx: 720, title: "Sports", tvgName: "Sports 60fps"), "HD60")
    }

    override func setUp() {
        super.setUp()
        AppleCryptoBridge.shared.register()
        AppleSmbClient.shared.register()
        ApplePinnedHttpBridge.shared.register(provider: ApplePinnedHttpProvider.shared)
    }


    func testShelfRoutesSupportedResumeTargetsRejectsUnknownAndExpiresUnrefreshedGames() throws {
        // A-BUG-4: Plex, Jellyfin, offline VOD, IPTV VOD, and recordings all deep-link cleanly.
        let plexUrl = try XCTUnwrap(TopShelfDeepLink.deepLinkUrl(forItemKey: "plex:srv1:42"))
        XCTAssertEqual(plexUrl.host, "plex")
        let jellyfinUrl = try XCTUnwrap(TopShelfDeepLink.deepLinkUrl(forItemKey: "jellyfin:item-99"))
        XCTAssertEqual(jellyfinUrl.absoluteString, "dialbird://jellyfin/item-99")
        let offlineUrl = try XCTUnwrap(TopShelfDeepLink.deepLinkUrl(forItemKey: "offline_vod:123"))
        XCTAssertEqual(offlineUrl.absoluteString, "dialbird://offline_vod/123")
        let iptvVodUrl = try XCTUnwrap(TopShelfDeepLink.deepLinkUrl(forItemKey: "iptv_vod:123"))
        XCTAssertEqual(iptvVodUrl.host, "vod")
        XCTAssertNotNil(TopShelfDeepLink.deepLinkUrl(forItemKey: "recording:123"))

        // Unroutable schemes and malformed keys are still rejected.
        XCTAssertNil(TopShelfDeepLink.deepLinkUrl(forItemKey: "unknown:123"))
        XCTAssertNil(TopShelfDeepLink.deepLinkUrl(forItemKey: "plex:"))
        XCTAssertNil(TopShelfDeepLink.deepLinkUrl(forItemKey: "plex:srv:"))
        XCTAssertNil(TopShelfDeepLink.deepLinkUrl(forItemKey: "jellyfin:"))
        XCTAssertNil(TopShelfDeepLink.deepLinkUrl(forItemKey: "offline_vod:"))
        XCTAssertNil(TopShelfDeepLink.deepLinkUrl(forItemKey: "catchup:missingstart"))

        let suite = "shelf-expiry-\(UUID().uuidString)"
        let defaults = try XCTUnwrap(UserDefaults(suiteName: suite))
        defer { defaults.removePersistentDomain(forName: suite) }
        let game = TopShelfSportsEntry(gameId: "g", title: "Fixture", leagueLabel: "League", statusDetail: "Q1")
        for now in [Int64(1_000), Int64(1_600)] {
            TopShelfSportsStore.sync(sportsEnabled: true, parentalRestricted: false, games: [game], suiteName: suite, now: now)
        }
        XCTAssertEqual(TopShelfSportsStore.load(from: defaults, now: 2_000)?.liveGames, [game])
        XCTAssertEqual(TopShelfSportsStore.load(from: defaults, now: 2_500)?.liveGames, [])
        // A policy or screen refresh with a stale game must keep its original successful poll timestamp.
        TopShelfSportsStore.sync(sportsEnabled: true, parentalRestricted: false, games: [game], suiteName: suite, now: 1_600)
        XCTAssertEqual(TopShelfSportsStore.load(from: defaults, now: 2_600)?.liveGames, [])
        TopShelfSportsStore.sync(sportsEnabled: true, parentalRestricted: false, games: [game], suiteName: suite, now: 2_600)
        XCTAssertEqual(TopShelfSportsStore.load(from: defaults, now: 2_601)?.liveGames, [game])
    }

    func testFailedOrEmptyGroupDiscoveryRequiresExplicitImportAllForASavedFilter() {
        for phase in [SourceGroupPhase.failed, .empty] {
            for filter in [#"["News"]"#, "invalid JSON"] {
                var selection = GroupSelection()
                XCTAssertTrue(phase.allowsImportAll(isDraft: false, includedGroupsJson: filter))
                XCTAssertFalse(selection.canSave(in: phase, isDraft: false, includedGroupsJson: filter))
                selection.importAll()
                XCTAssertTrue(selection.selected.isEmpty)
                XCTAssertTrue(selection.canSave(in: phase, isDraft: false, includedGroupsJson: filter))
                XCTAssertFalse(selection.canSave(in: phase, isDraft: true, includedGroupsJson: filter))
                XCTAssertFalse(selection.canSave(in: .loading, isDraft: false, includedGroupsJson: filter))
            }
            for filter: String? in [nil, "", "  ", "[]"] {
                XCTAssertFalse(phase.allowsImportAll(isDraft: false, includedGroupsJson: filter))
            }
        }
    }

    func testGroupFilterNeverTreatsDeselectionAsImportAll() {
        let news = GroupChoice("News")
        var selection = GroupSelection(saved: [news], available: [news.id])
        XCTAssertTrue(selection.canSave(in: .ready, isDraft: false, includedGroupsJson: #"["News"]"#))
        XCTAssertFalse(selection.canSave(in: .failed, isDraft: false, includedGroupsJson: #"["News"]"#))
        selection.toggle(news.id)
        XCTAssertFalse(selection.canSave(in: .ready, isDraft: false, includedGroupsJson: #"["News"]"#))
        selection.importAll()
        XCTAssertTrue(selection.canSave(in: .ready, isDraft: true, includedGroupsJson: nil))
        selection.toggle(news.id)
        XCTAssertFalse(selection.importsAll)
    }

    func testTopShelfDeepLinkEscaping() throws {
        // Channel ID containing colons inside catchup key must survive intact.
        let catchupUrl = try XCTUnwrap(TopShelfDeepLink.deepLinkUrl(forItemKey: "catchup:src1:ch:42:1700000000"))
        let comps = try XCTUnwrap(URLComponents(url: catchupUrl, resolvingAgainstBaseURL: false))
        let query = Dictionary(uniqueKeysWithValues: (comps.queryItems ?? []).compactMap { item in item.value.map { (item.name, $0) } })
        XCTAssertEqual(catchupUrl.host, "catchup")
        XCTAssertEqual(query["channelId"], "src1:ch:42")
        XCTAssertEqual(query["startSec"], "1700000000")

        // Slashes in IDs must be percent-encoded so URL path routing stays single-segment.
        let chUrl = try XCTUnwrap(TopShelfDeepLink.channelDeepLinkUrl(channelId: "group/ch1"))
        XCTAssertEqual(chUrl.absoluteString, "dialbird://channel/group%2Fch1")

        let recUrl = try XCTUnwrap(TopShelfDeepLink.deepLinkUrl(forItemKey: "recording:nas/rec1"))
        XCTAssertEqual(recUrl.absoluteString, "dialbird://recording/nas%2Frec1")

        let repUrl = try XCTUnwrap(TopShelfDeepLink.deepLinkUrl(forItemKey: "replay:league/rep1"))
        XCTAssertEqual(repUrl.absoluteString, "dialbird://replay/league%2Frep1")
    }

    func testPaletteTokensAndUserAgentPresets() throws {
        let tokens = DialbirdPaletteTokens.shared
        XCTAssertFalse(tokens.CinemaGlassLight.isDark)
        XCTAssertTrue(tokens.CinemaGlassDark.isDark)
        XCTAssertEqual(tokens.CinemaGlassDark.canvas, 0xFF000000)
        XCTAssertEqual(tokens.CinemaGlassLight.canvas, 0xFFE2E8EE)
        XCTAssertEqual(tokens.CinemaGlassLight.overlayCard, tokens.CinemaGlassDark.overlayCard)

        let themeLight = DialbirdTheme.resolve(
            mode: .light,
            systemScheme: .dark,
            lightStartMin: 420,
            darkStartMin: 1200,
            isTv: true
        )
        XCTAssertFalse(themeLight.isDark)

        let presets = UserAgentPresets.shared.PRESETS
        XCTAssertGreaterThanOrEqual(presets.count, 3)
        XCTAssertTrue(presets.contains { $0.label == "TiviMate" })
    }

    func testLanBridgeQrMatrixGeneration() throws {
        let matrix = AppleLanBridge.shared.generateQrMatrix(url: "https://192.168.1.50:8443", sizePx: 128)
        XCTAssertNotNil(matrix)
        if let matrix {
            XCTAssertGreaterThan(matrix.width, 0)
            XCTAssertEqual(matrix.width, matrix.height)
            XCTAssertEqual(Int(matrix.bits.size), Int(matrix.width * matrix.height))
        }
    }

    @MainActor
    func testContainerAndCountryExcludeModeLifecycle() async throws {
        let suite = "filter-test-\(UUID().uuidString)"
        defer { UserDefaults.standard.removePersistentDomain(forName: suite) }
        let tmpDb = FileManager.default.temporaryDirectory
            .appendingPathComponent("dialbird_test_\(UUID().uuidString).db")
            .path
        defer { try? FileManager.default.removeItem(atPath: tmpDb) }

        let engine = ApplePlaybackEngine()
        let keychain = AppleKeychainStore(service: "com.dialbird.test.\(UUID().uuidString)")
        let strings = AppleStringsBridge()

        let container = DialbirdAppleContainer(
            dbPath: tmpDb,
            playbackEngine: engine,
            isTvDevice: false,
            appVersion: "3.5.4",
            supportsPip: true,
            deviceModelName: "iPhoneTest",
            keychainStore: keychain,
            dvrDelegate: nil,
            lanBridgeDelegate: AppleLanBridge.shared,
            preferencesSuiteName: suite,
            strings: AppleStringsBridgeFactory.shared.create(delegate: strings),
            sportsBundleJsonLoader: { nil },
            onLocaleChanged: { _ in },
            onClearJellyfinArtworkCache: { },
            onClearPlexArtworkCache: { },
            dolbyVisionAvailable: { KotlinBoolean(bool: false) },
            onLocalPlaybackActive: { _ in },
            platformDownloadsDir: nil,
            vodDownloadPlatformHost: nil,
            reminderDelegate: nil
        )
        container.store.setCountryFilterMode(mode: .excludeSelected)
        container.store.toggleAllowedCountry(code: "UK")
        XCTAssertEqual(container.uiState.value.countryFilterMode, .excludeSelected)
        XCTAssertEqual(container.uiState.value.allowedCountries, Set(["UK"]))

        let slot = engine.acquireSlot(slotId: 0)
        // T05: An idle slot with no active provider quota lease must report false.
        XCTAssertFalse(slot.ownsCapacityLease())
        XCTAssertGreaterThanOrEqual(engine.recommendedMaxMultiViewSlots(), 2)
        container.store.setSavedRecordingOpen(open: true)
        XCTAssertFalse(container.displayPlaybackActive)
        let config = AppleModelBuilders.shared.makeRecordingPlaybackConfig(
            recordingId: "fixture", startPositionMs: nil,
            engineConfig: container.store.currentEngineConfig(channelId: nil),
            aspectMode: container.uiState.value.singlePlayer.aspectMode
        )
        engine.beginOrUpdateSlotOpening(slotId: 0, config: config, streamUrl: "https://example.invalid/movie.ts")
        engine.updateSlotPlaybackStatus(slotId: 0, status: .ready, isPlaying: true, isBuffering: false, isConnecting: false)
        XCTAssertTrue(container.displayPlaybackActive)
        engine.updateSlotPlayWhenReady(slotId: 0, playWhenReady: false, isPlaying: false)
        XCTAssertFalse(container.displayPlaybackActive)
        engine.updateSlotPlayWhenReady(slotId: 0, playWhenReady: true, isPlaying: true)
        XCTAssertTrue(container.displayPlaybackActive)
        engine.updateSlotPlaybackStatus(slotId: 0, status: .ended, isPlaying: false, isBuffering: false, isConnecting: false)
        XCTAssertFalse(container.displayPlaybackActive)
        engine.updateSlotPlaybackStatus(slotId: 0, status: .error, isPlaying: false, isBuffering: false, isConnecting: false)
        XCTAssertFalse(container.displayPlaybackActive)
        container.store.setSavedRecordingOpen(open: false)
        engine.releaseSlot(slotId: 0)
        // A second request must join the original shutdown, even during profile bootstrap.
        container.dispose()
        try await container.disposeAndJoin()
    }

    /// C08: Kotlin exceptions from @Throws suspend APIs must surface as Swift errors (not abort the process).
    @MainActor
    func testRestoreBadBackupJsonThrowsSwiftErrorInsteadOfTerminating() async throws {
        let tmpDb = FileManager.default.temporaryDirectory
            .appendingPathComponent("dialbird_test_\(UUID().uuidString).db")
            .path
        defer { try? FileManager.default.removeItem(atPath: tmpDb) }

        let strings = AppleStringsBridge()
        let container = DialbirdAppleContainer(
            dbPath: tmpDb,
            playbackEngine: ApplePlaybackEngine(),
            isTvDevice: false,
            appVersion: "3.5.4",
            supportsPip: true,
            deviceModelName: "iPhoneTest",
            keychainStore: AppleKeychainStore(service: "com.dialbird.test.\(UUID().uuidString)"),
            dvrDelegate: nil,
            lanBridgeDelegate: AppleLanBridge.shared,
            preferencesSuiteName: nil,
            strings: AppleStringsBridgeFactory.shared.create(delegate: strings),
            sportsBundleJsonLoader: { nil },
            onLocaleChanged: { _ in },
            onClearJellyfinArtworkCache: { },
            onClearPlexArtworkCache: { },
            dolbyVisionAvailable: { KotlinBoolean(bool: false) },
            onLocalPlaybackActive: { _ in },
            platformDownloadsDir: nil,
            vodDownloadPlatformHost: nil,
            reminderDelegate: nil
        )
        var restoreError: Error?
        do {
            _ = try await container.store.importBackupJson(
                rawJson: "{ this is not a dialbird backup",
                passphrase: nil,
                allowPlaintextCredentials: false
            )
        } catch {
            restoreError = error
        }
        XCTAssertNotNil(restoreError)

        var exportError: Error?
        do {
            _ = try await container.store.exportBackupJson(includeCredentials: true, passphrase: nil)
        } catch {
            exportError = error
        }
        XCTAssertNotNil(exportError)
        try await container.disposeAndJoin()
    }

    func testKidsProfileIsolationAndPinGate() throws {
        let pinHash = ProfileController.Companion.shared.hashPin(pin: "2468")
        XCTAssertTrue(ProfileController.Companion.shared.verifyPinHash(pin: "2468", encodedHash: pinHash))
        XCTAssertFalse(ProfileController.Companion.shared.verifyPinHash(pin: "0000", encodedHash: pinHash))

        let kidsProfile = UserProfileEntity(
            id: "prof-kids",
            name: "Little Bird",
            avatarColor: "#F472B6",
            isKidsProfile: true,
            pinHash: "",
            allowedGroupsJson: "[\"Kids\"]",
            countryFilterJson: "[\"US\"]",
            createdAtEpochMs: 0,
            plexHomeUserUuid: nil
        )
        let kidsChannel = ChannelEntity(
            channelId: "ch-kids",
            sourceId: "src-1",
            streamRef: "https://cdn.example.com/kids.m3u8",
            tvgId: "",
            tvgIdLower: "",
            tvgName: "",
            title: "US Cartoons HD",
            rawGroup: "Kids",
            bucket: "Kids",
            visibility: "visible",
            channelNumber: nil,
            logoUrl: "",
            callSign: "",
            network: "",
            canonicalKey: "",
            secondaryNetworkKey: "",
            fpsTier: 1,
            heightPx: 720,
            hasCatchup: false,
            catchupType: "",
            catchupDays: 0,
            catchupSource: "",
            streamUserAgent: "",
            streamReferer: "",
            normBlob: "us cartoons hd",
            paddedBlob: " us cartoons hd ",
            sortOrder: 0,
            drmScheme: "",
            drmLicenseRef: "",
            tvgShiftMinutes: 0,
            catchupCorrectionMinutes: 0,
            streamHeadersRef: "",
            isAdult: false,
            catchupDisabled: false
        )
        let sportsChannel = ChannelEntity(
            channelId: "ch-sports",
            sourceId: "src-1",
            streamRef: "https://cdn.example.com/sports.m3u8",
            tvgId: "",
            tvgIdLower: "",
            tvgName: "",
            title: "US Sports Live",
            rawGroup: "Sports",
            bucket: "Sports",
            visibility: "visible",
            channelNumber: nil,
            logoUrl: "",
            callSign: "",
            network: "",
            canonicalKey: "",
            secondaryNetworkKey: "",
            fpsTier: 1,
            heightPx: 1080,
            hasCatchup: false,
            catchupType: "",
            catchupDays: 0,
            catchupSource: "",
            streamUserAgent: "",
            streamReferer: "",
            normBlob: "us sports live",
            paddedBlob: " us sports live ",
            sortOrder: 1,
            drmScheme: "",
            drmLicenseRef: "",
            tvgShiftMinutes: 0,
            catchupCorrectionMinutes: 0,
            streamHeadersRef: "",
            isAdult: false,
            catchupDisabled: false
        )

        XCTAssertTrue(ProfileController.Companion.shared.allowsChannel(channel: kidsChannel, profile: kidsProfile, customGroup: nil, sourceType: nil))
        XCTAssertFalse(ProfileController.Companion.shared.allowsChannel(channel: sportsChannel, profile: kidsProfile, customGroup: nil, sourceType: nil))
        XCTAssertTrue(ProfileController.Companion.shared.allowsVodCategory(categoryName: "Kids", profile: kidsProfile))
        XCTAssertFalse(ProfileController.Companion.shared.allowsVodCategory(categoryName: "Action", profile: kidsProfile))
    }

    func testEnabledAppModulesRoutingAndOnboardingSteps() throws {
        let plexOnly = EnabledAppModules(
            iptvLive: false,
            sportsHub: false,
            dvrRecordings: false,
            iptvVod: false,
            plex: true,
            jellyfin: false,
            pinPlexRail: false,
            localMedia: false
        )
        XCTAssertTrue(plexOnly.isPlexOnly)
        XCTAssertTrue(plexOnly.hasAnyVod)
        XCTAssertFalse(plexOnly.effectiveSports)
        XCTAssertFalse(plexOnly.effectiveDvr)
        XCTAssertTrue(AppleOnboardingPlanner.hasPrimaryModule(plexOnly))
        XCTAssertEqual(
            AppleOnboardingPlanner.resolveSteps(modules: plexOnly),
            [.welcomeLanguage, .modules, .plexSignIn, .ready]
        )

        // Satellite-only selection without a primary module must be rejected by onboarding planner.
        let satelliteOnly = EnabledAppModules(
            iptvLive: false,
            sportsHub: true,
            dvrRecordings: true,
            iptvVod: false,
            plex: false,
            jellyfin: false,
            pinPlexRail: false,
            localMedia: false
        )
        XCTAssertFalse(AppleOnboardingPlanner.hasPrimaryModule(satelliteOnly))

        let plexNav = AppleNavPolicy.visibleSections(modules: plexOnly, showOnDemandTab: true)
        XCTAssertEqual(plexNav.map(\.section), [.home, .vodLibrary, .settings])
        XCTAssertEqual(plexNav.first(where: { $0.section == .vodLibrary })?.titleKey, "plex_label")

        let hybrid = EnabledAppModules(
            iptvLive: true,
            sportsHub: true,
            dvrRecordings: true,
            iptvVod: true,
            plex: true,
            jellyfin: false,
            pinPlexRail: true,
            localMedia: false
        )
        let hybridNav = AppleNavPolicy.visibleSections(modules: hybrid, showOnDemandTab: true)
        XCTAssertTrue(hybridNav.contains(where: { $0.section == .tvGuide }))
        XCTAssertTrue(hybridNav.contains(where: { $0.section == .sports }))
        XCTAssertTrue(hybridNav.contains(where: { $0.section == .recordings }))
        XCTAssertTrue(hybridNav.contains(where: { $0.section == .multiView }))
        XCTAssertEqual(hybridNav.first(where: { $0.section == .vodLibrary })?.titleKey, "plex_label")

        let hybridNoMultiView = AppleNavPolicy.visibleSections(
            modules: hybrid,
            showOnDemandTab: true,
            isMultiViewSupported: false
        )
        XCTAssertFalse(hybridNoMultiView.contains(where: { $0.section == .multiView }))
    }

    func testWave7TopShelfSportsGatingAndDeepLinks() throws {
        let suite = "group.com.dialbird.test.\(UUID().uuidString)"
        let defaults = try XCTUnwrap(UserDefaults(suiteName: suite))
        defer { defaults.removePersistentDomain(forName: suite) }

        let sampleGames = [
            TopShelfSportsEntry(
                gameId: "nba_1",
                title: "BOS vs LAL",
                leagueLabel: "NBA",
                statusDetail: "Q4 2:10",
                channelId: "espn:hd",
                artworkUrl: nil
            )
        ]

        TopShelfSportsStore.sync(sportsEnabled: true, parentalRestricted: false, games: sampleGames, suiteName: suite)
        let loaded = try XCTUnwrap(TopShelfSportsStore.load(from: defaults))
        XCTAssertTrue(loaded.sportsEnabled)
        XCTAssertEqual(loaded.liveGames.count, 1)

        TopShelfSportsStore.sync(sportsEnabled: true, parentalRestricted: true, games: sampleGames, suiteName: suite)
        let restricted = try XCTUnwrap(TopShelfSportsStore.load(from: defaults))
        XCTAssertTrue(restricted.parentalRestricted)
        XCTAssertTrue(restricted.liveGames.isEmpty)

        // Reset the fixture before testing the independent module toggle.
        TopShelfSportsStore.sync(sportsEnabled: true, parentalRestricted: false, games: sampleGames, suiteName: suite)
        TopShelfSportsStore.sync(sportsEnabled: false, parentalRestricted: false, games: sampleGames, suiteName: suite)
        let gatedOff = try XCTUnwrap(TopShelfSportsStore.load(from: defaults))
        XCTAssertFalse(gatedOff.sportsEnabled)
        XCTAssertTrue(gatedOff.liveGames.isEmpty)

        let sportUrl = try XCTUnwrap(TopShelfDeepLink.sportsGameDeepLinkUrl(gameId: "nba_1", channelId: "espn:hd"))
        XCTAssertTrue(sportUrl.absoluteString.hasPrefix("dialbird://channel/"))
        XCTAssertTrue(sportUrl.absoluteString.contains("gameId=nba_1"))
    }

    func testCountryFilterConfigEncodeParsePreservesModeAndIncludeUntagged() throws {
        let cfg = CountryFilterConfig(
            allowedCountries: Set(["US", "CA"]),
            includeUntagged: false,
            mode: .excludeSelected
        )
        let raw = try XCTUnwrap(ProfileController.Companion.shared.encodeCountryFilter(filter: cfg))
        let parsed = try XCTUnwrap(ProfileController.Companion.shared.parseCountryFilter(rawJson: raw))
        XCTAssertEqual(parsed.allowedCountries, Set(["US", "CA"]))
        XCTAssertFalse(parsed.includeUntagged)
        XCTAssertEqual(parsed.mode, .excludeSelected)
    }

    func testBundledLicensesChunkingAndRecordingMediaSourceDetection() throws {
        let inventoryJson = #"{"notices":["Apache-2.0.txt","THIRD-PARTY-NOTICES.txt","LGPL-2.1.txt"]}"#
        let orderedFiles = LicensesSheet.resolvedLicenseFileNames(inventoryJson: inventoryJson)
        XCTAssertEqual(
            orderedFiles,
            ["THIRD-PARTY-NOTICES.txt", "NATIVE-SOURCE-OFFER.txt", "Apache-2.0.txt", "LGPL-2.1.txt"]
        )
        let fallbackFiles = LicensesSheet.resolvedLicenseFileNames(inventoryJson: "invalid-json")
        XCTAssertEqual(fallbackFiles.first, "THIRD-PARTY-NOTICES.txt")
        XCTAssertTrue(fallbackFiles.contains("LGPL-3.0-GPL-reference.txt"))

        let sampleLines = (1...45).map { idx in
            idx % 10 == 0 ? "" : "License line \(idx) with copyright and attribution clause."
        }
        let sampleText = sampleLines.joined(separator: "\r\n")
        let chunks = LicensesSheet.chunkLicenseText(sampleText, maxLinesPerChunk: 12, maxCharsPerChunk: 600)
        XCTAssertGreaterThan(chunks.count, 3)
        for chunk in chunks {
            XCTAssertLessThanOrEqual(chunk.components(separatedBy: "\n").count, 12)
            XCTAssertLessThanOrEqual(chunk.count, 600)
        }
        let expectedNonBlank = sampleLines.filter { !$0.isEmpty }
        let actualNonBlank = chunks
            .flatMap { $0.components(separatedBy: "\n") }
            .filter { !$0.trimmingCharacters(in: .whitespaces).isEmpty }
        XCTAssertEqual(actualNonBlank, expectedNonBlank)

        let entries = LicensesSheet.loadBundledLicenseEntries { asset in
            switch asset {
            case "Licenses/APPLE-NATIVE-INVENTORY.json":
                return inventoryJson
            case "Licenses/THIRD-PARTY-NOTICES.txt":
                return "AMSMB2 (MIT/LGPL)\n\nMPVKit (LGPL)"
            case "Licenses/Apache-2.0.txt":
                return sampleText
            default:
                return ""
            }
        }
        XCTAssertEqual(entries.map(\.file), ["THIRD-PARTY-NOTICES.txt", "Apache-2.0.txt"])
        XCTAssertGreaterThan(entries[1].chunks.count, 1)

        func makeRecording(
            safDocumentUri: String? = nil,
            smbRelativePath: String? = nil,
            originDevice: String? = "iPhone"
        ) -> Recording {
            Recording(
                id: "rec-1",
                channelId: "ch-1",
                sourceId: "src-1",
                channelTitle: "News",
                groupKey: "grp",
                feedKey: "feed",
                title: "Tonight",
                startMs: 1_000,
                endMs: 2_000,
                status: Recording.Companion.shared.COMPLETE,
                detail: "",
                safDocumentUri: safDocumentUri,
                prePaddingMinutes: 0,
                postPaddingMinutes: 0,
                detailCode: nil,
                smbRelativePath: smbRelativePath,
                adMarkersJson: nil,
                failoverCount: 0,
                originDevice: originDevice,
                smbTargetId: nil,
                contentRating: "",
                autoRuleId: nil,
                userOverridden: false,
                programUid: "",
                alarmRevision: 0,
                appliedAlarmRevision: 0
            )
        }

        XCTAssertFalse(RecordingsView.hasPlayableMediaSource(makeRecording(), hasPairedCompanion: false))
        XCTAssertTrue(RecordingsView.hasPlayableMediaSource(makeRecording(safDocumentUri: "file:///recordings/a.ts"), hasPairedCompanion: false))
        XCTAssertTrue(RecordingsView.hasPlayableMediaSource(makeRecording(smbRelativePath: "DialbirdDVR/a.ts"), hasPairedCompanion: false))
        XCTAssertTrue(RecordingsView.hasPlayableMediaSource(makeRecording(originDevice: "Windows Companion"), hasPairedCompanion: false))
        XCTAssertTrue(RecordingsView.hasPlayableMediaSource(makeRecording(), hasPairedCompanion: true))
        XCTAssertTrue(
            RecordingsView.hasPlayableMediaSource(
                makeRecording(),
                hasPairedCompanion: true,
                isCompanionReplayLocked: false
            )
        )
        XCTAssertFalse(
            RecordingsView.hasPlayableMediaSource(
                makeRecording(),
                hasPairedCompanion: true,
                isCompanionReplayLocked: true
            )
        )
        XCTAssertFalse(
            RecordingsView.hasPlayableMediaSource(
                makeRecording(originDevice: "Windows Companion"),
                hasPairedCompanion: true,
                isCompanionReplayLocked: true
            )
        )
        XCTAssertTrue(
            RecordingsView.hasPlayableMediaSource(
                makeRecording(smbRelativePath: "DialbirdDVR/a.ts"),
                hasPairedCompanion: true,
                isCompanionReplayLocked: true
            )
        )
    }

    func testTopShelfAndAsyncImageUrlValidatorsBlockSsrfAndLanPivot() throws {
        // TopShelfImageUrlValidator: valid public HTTPS artwork passes.
        XCTAssertNotNil(TopShelfImageUrlValidator.validatedHttpImageUrl("https://cdn.example.com/posters/movie.jpg"))

        // Loopback, metadata, RFC1918, ULA, IPv4-mapped IPv6 (hex & dotted), NAT64, creds, and tokens rejected.
        let blockedTopShelfUrls = [
            "http://127.0.0.1/logo.png",
            "http://[::1]/logo.png",
            "http://[::ffff:7f00:1]/logo.png",
            "http://[0:0:0:0:0:ffff:a9fe:a9fe]/latest/meta-data",
            "http://[::ffff:192.168.1.50]/thumb.jpg",
            "http://[64:ff9b::127.0.0.1]/logo.png",
            "http://[64:ff9b::10.0.0.5]/logo.png",
            "http://[fd12:3456:789a::1]/logo.png",
            "http://[fe80::1%25en0]/logo.png",
            "http://192.168.1.50:32400/thumb.jpg",
            "http://10.0.0.5/thumb.jpg",
            "http://172.16.0.5/thumb.jpg",
            "http://2130706433/logo.png",
            "http://0x7f000001/logo.png",
            "http://plex.local/thumb.jpg",
            "https://user:pass@cdn.example.com/logo.png",
            "https://cdn.example.com/logo.png?X-Plex-Token=secret",
            "file:///etc/passwd",
        ]
        for raw in blockedTopShelfUrls {
            XCTAssertNil(TopShelfImageUrlValidator.validatedHttpImageUrl(raw), "Expected TopShelfImageUrlValidator to reject \(raw)")
        }

        // ApplePlexArtworkAuthStore.isSafeImageUrl:
        // - Always blocks loopback, metadata, and embedded userinfo credentials.
        for raw in [
            "http://127.0.0.1:8080/logo.png",
            "http://169.254.169.254/latest/meta-data",
            "http://[::ffff:169.254.169.254]/meta",
            "https://user:pass@cdn.example.com/logo.png",
        ] {
            let url = try XCTUnwrap(URL(string: raw))
            XCTAssertFalse(ApplePlexArtworkAuthStore.isSafeImageUrl(url, attachMediaServerAuth: false), raw)
            XCTAssertFalse(ApplePlexArtworkAuthStore.isSafeImageUrl(url, attachMediaServerAuth: true), raw)
        }

        // - Private LAN media server artwork allowed ONLY when attachMediaServerAuth == true.
        let lanPlexUrl = try XCTUnwrap(URL(string: "http://192.168.1.50:32400/library/metadata/1/thumb"))
        XCTAssertFalse(ApplePlexArtworkAuthStore.isSafeImageUrl(lanPlexUrl, attachMediaServerAuth: false))
        XCTAssertTrue(ApplePlexArtworkAuthStore.isSafeImageUrl(lanPlexUrl, attachMediaServerAuth: true))

        // - Public HTTPS artwork allowed in both modes.
        let publicLogoUrl = try XCTUnwrap(URL(string: "https://cdn.example.com/logos/espn.png"))
        XCTAssertTrue(ApplePlexArtworkAuthStore.isSafeImageUrl(publicLogoUrl, attachMediaServerAuth: false))
        XCTAssertTrue(ApplePlexArtworkAuthStore.isSafeImageUrl(publicLogoUrl, attachMediaServerAuth: true))

        // - M237: Configured LAN source logos are allowed even when attachMediaServerAuth == false.
        let dispatcharrLogoUrl = try XCTUnwrap(URL(string: "http://192.168.1.20:9191/api/channels/logos/12/cache/"))
        LanArtworkOriginPolicy.shared.clear()
        XCTAssertFalse(ApplePlexArtworkAuthStore.isSafeImageUrl(dispatcharrLogoUrl, attachMediaServerAuth: false))
        LanArtworkOriginPolicy.shared.updateFromSecrets(allSecrets: [
            AppleModelBuilders.shared.makeSourceSecrets(
                playlistUrl: "",
                epgUrl: "",
                xtreamBaseUrl: "",
                xtreamBackupBaseUrl: "",
                xtreamUsername: "",
                xtreamPassword: "",
                portalUrl: "",
                portalMac: "",
                portalUser: "",
                portalPassword: "",
                hdhomerunHost: "",
                dispatcharrUrl: "http://192.168.1.20:9191",
                dispatcharrProfile: "",
                dispatcharrApiUsername: "",
                dispatcharrApiPassword: "",
                dispatcharrApiToken: "",
                exportHeaderName: "",
                exportHeaderValue: "",
                configuredMaxConnections: nil,
                sharedConnectionAccount: "",
                xtreamFallbackBaseUrls: []
            )
        ])
        defer { LanArtworkOriginPolicy.shared.clear() }
        XCTAssertTrue(ApplePlexArtworkAuthStore.isSafeImageUrl(dispatcharrLogoUrl, attachMediaServerAuth: false))
        XCTAssertFalse(ApplePlexArtworkAuthStore.isSafeImageUrl(lanPlexUrl, attachMediaServerAuth: false))
    }
}
