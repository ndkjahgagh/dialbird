import XCTest
import SwiftUI
import UIKit
import DialbirdCore
@testable import Dialbird

final class AppleUiStateTests: XCTestCase {

    func testTimerSelectionClearsOnExpiryAndNeverInventsARestoredDuration() {
        XCTAssertEqual(PlayerSleepTimer.selection(isRunning: true, chosen: 30), 30)
        XCTAssertEqual(PlayerSleepTimer.selection(isRunning: false, chosen: 30), 0)
        XCTAssertNil(PlayerSleepTimer.selection(isRunning: true, chosen: nil))
        XCTAssertNil(PlayerSleepTimer.selection(isRunning: true, chosen: 0))
        XCTAssertEqual(PlayerSleepTimer.selection(isRunning: false, chosen: nil), 0)
    }

    @MainActor
    func testSelectedCardBadgesAndStatusTokensHaveReadableContrastInBothThemes() {
        func rgb(_ color: Color) -> [Double] {
            var r: CGFloat = 0, g: CGFloat = 0, b: CGFloat = 0, a: CGFloat = 0
            XCTAssertTrue(UIColor(color).getRed(&r, green: &g, blue: &b, alpha: &a))
            return [Double(r), Double(g), Double(b)]
        }
        func luminance(_ components: [Double]) -> Double {
            let linear = components.map { value in
                value <= 0.04045 ? value / 12.92 : pow((value + 0.055) / 1.055, 2.4)
            }
            return 0.2126 * linear[0] + 0.7152 * linear[1] + 0.0722 * linear[2]
        }
        func check(_ text: Color, over background: Color, tint: Color, opacity: Double) {
            let ink = luminance(rgb(text))
            let panel = luminance(zip(rgb(background), rgb(tint)).map { $0.0 * (1 - opacity) + $0.1 * opacity })
            XCTAssertGreaterThanOrEqual((max(ink, panel) + 0.05) / (min(ink, panel) + 0.05), 4.5)
        }
        let palettes = DialbirdPaletteTokens.shared
        for palette in [palettes.CinemaGlassLight, palettes.CinemaGlassDark] {
            let theme = DialbirdTheme(tokens: palette, isTv: false)
            for card in [theme.card, theme.cardFocused] {
                check(theme.qualityBadgeText, over: card, tint: theme.accent, opacity: 0.16)
                check(theme.playingBadgeText, over: card, tint: theme.liveGreen, opacity: 0.22)
                for status in [theme.error, theme.liveGreen, theme.warning] {
                    check(status, over: card, tint: card, opacity: 0)
                }
            }
        }
    }

    func testTimelineUsesBoundedLeadingCoordinatesAndPhysicalRemoteDirections() {
        XCTAssertEqual(TimelineScrubGeometry.leadingInset(trackWidth: 100, diameter: 18, fraction: 0), 0)
        XCTAssertEqual(TimelineScrubGeometry.leadingInset(trackWidth: 100, diameter: 18, fraction: 0.5), 41)
        XCTAssertEqual(TimelineScrubGeometry.leadingInset(trackWidth: 100, diameter: 18, fraction: 1.25), 82)
        XCTAssertEqual(TimelineScrubGeometry.deltaMs(left: true, direction: .leftToRight), -15_000)
        XCTAssertEqual(TimelineScrubGeometry.deltaMs(left: false, direction: .leftToRight), 15_000)
        XCTAssertEqual(TimelineScrubGeometry.deltaMs(left: true, direction: .rightToLeft), 15_000)
        XCTAssertEqual(TimelineScrubGeometry.deltaMs(left: false, direction: .rightToLeft), -15_000)
    }

    func testPlaybackRetainsOnlyDataBrowsersAndNeverAcrossAProfileGate() {
        for section in [NavSection.home, .sports, .vodLibrary] {
            XCTAssertTrue(AppleNavPolicy.keepShell(section: section, playerOpen: true, profileBlocked: false))
            XCTAssertFalse(AppleNavPolicy.keepShell(section: section, playerOpen: true, profileBlocked: true))
        }
        for section in [NavSection.tvGuide, .favorites, .allChannels, .multiView, .recordings, .settings] {
            XCTAssertFalse(AppleNavPolicy.keepShell(section: section, playerOpen: true, profileBlocked: false))
            XCTAssertTrue(AppleNavPolicy.keepShell(section: section, playerOpen: false, profileBlocked: false))
        }
    }

    func testDemoClockTracksSeeksStallsAndDelayedCanvasUpdates() {
        XCTAssertEqual(DemoClipTimeline.position(.nan, previous: 4), 4)
        XCTAssertEqual(DemoClipTimeline.position(.infinity, previous: 4), 4)
        XCTAssertEqual(DemoClipTimeline.position(1.25, previous: 8), 1.25)
        XCTAssertEqual(DemoClipTimeline.fallbackPosition(start: 101, now: 103.75), 2.75)
        XCTAssertEqual(DemoClipTimeline.fallbackPosition(start: 101, now: 100), 0)
        XCTAssertEqual(DemoClipTimeline.fallbackPosition(start: 101, now: 121), 15)
    }

    func testAvatarForegroundCoversAllShippedSwatchesAndCustomDarkColors() {
        for color in ["#38BDF8", "#F472B6", "#34D399", "#FBBF24", "#A78BFA", "#FB7185", "#FFFFFF"] {
            XCTAssertTrue(DialbirdTheme.usesDarkForeground(hex: color), color)
        }
        XCTAssertFalse(DialbirdTheme.usesDarkForeground(hex: "#000000"))
        XCTAssertFalse(DialbirdTheme.usesDarkForeground(hex: "#303030"))
    }

    #if !os(tvOS)
    func testBackupReaderRejectsOversizeAndInvalidUtf8AndAcceptsExactLimit() throws {
        let file = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        defer { try? FileManager.default.removeItem(at: file) }
        try Data([0xFF, 0xFF]).write(to: file)
        XCTAssertNil(AppleBackupInput.read(file))
        try Data("  \r\n".utf8).write(to: file)
        XCTAssertNil(AppleBackupInput.read(file))
        try Data(repeating: 65, count: AppleBackupInput.maxBytes + 1).write(to: file)
        XCTAssertNil(AppleBackupInput.read(file))
        try Data(repeating: 65, count: AppleBackupInput.maxBytes).write(to: file)
        XCTAssertEqual(AppleBackupInput.read(file)?.utf8.count, AppleBackupInput.maxBytes)
    }
    #endif

    func testGuideMarkerInsetsStayInsideGridAndShareOneCenter() {
        let geometry = GuideTimelineGeometry(channelColumnWidth: 132, slotWidth: 136)
        let point = geometry.offsetX(for: 2700, windowStart: 0)
        XCTAssertEqual(geometry.markerInset(at: point, width: 6) + 3, point)
        XCTAssertEqual(geometry.markerInset(at: point, width: 2) + 1, point)
        XCTAssertEqual(geometry.markerInset(at: 0, width: 2), 0)
        XCTAssertEqual(geometry.markerInset(at: geometry.totalGridWidth, width: 6), geometry.totalGridWidth - 6)
    }

    func testGuideAndCatalogHeaderCapsLeaveBodySpace() {
        XCTAssertEqual(DialbirdViewport.headerLimit(height: 300, reserved: 180), 120)
        XCTAssertEqual(DialbirdViewport.headerLimit(height: 100, reserved: 180), 40)
        XCTAssertEqual(DialbirdViewport.headerLimit(height: 0, reserved: 180), 0)
        XCTAssertEqual(DialbirdViewport.headerLimit(height: 850, reserved: 180), 670)
    }

    func testWideGamutSdrAndIncidentalAudioTrackNumberAreNotHdrOrDtsx() {
        let metrics = AppleStreamFormatClassifier.classify(
            primaries: "bt.2020", gamma: "bt.1886", audioCodec: "dts", audioTrackTitle: "EP2"
        )
        XCTAssertEqual(metrics.hdrFormat, "SDR")
        XCTAssertEqual(metrics.audioObjectFormat, "")
        XCTAssertEqual(AppleStreamFormatClassifier.classify(gamma: "smpte2084").hdrFormat, "HDR10")
        XCTAssertEqual(AppleStreamFormatClassifier.classify(audioCodec: "DTS:X P2").audioObjectFormat, "DTS:X P2")
    }

    // MARK: - TV clone selection

    func testCloneCheckResultAppliesOnlyWhileItsTvIsStillSelected() {
        let first = DiscoveredCloneTv(hostIp: "192.168.1.20", port: 8443, fingerprintPrefix: "", deviceLabel: "TV")
        let rescanned = DiscoveredCloneTv(hostIp: "192.168.1.20", port: 8443, fingerprintPrefix: "AB", deviceLabel: "Den")
        let otherHost = DiscoveredCloneTv(hostIp: "192.168.1.21", port: 8443, fingerprintPrefix: "", deviceLabel: "TV")
        let otherPort = DiscoveredCloneTv(hostIp: "192.168.1.20", port: 8444, fingerprintPrefix: "", deviceLabel: "TV")
        XCTAssertTrue(first.isStillSelected(first))
        XCTAssertTrue(first.isStillSelected(rescanned))
        XCTAssertFalse(first.isStillSelected(otherHost))
        XCTAssertFalse(first.isStillSelected(otherPort))
        XCTAssertFalse(first.isStillSelected(nil))
    }

    @MainActor
    func testPublicLogoCacheRejectsHtmlThenDecodesCorrectedImage() throws {
        let errorPage = Data("<html>temporarily unavailable</html>".utf8)
        XCTAssertNil(ApplePlexArtworkAuthStore.decodeArtwork(errorPage, pixelCap: 64))
        let valid = UIGraphicsImageRenderer(size: CGSize(width: 400, height: 200)).pngData { renderer in
            UIColor.cyan.setFill()
            renderer.fill(CGRect(x: 0, y: 0, width: 400, height: 200))
        }
        let decoded = try XCTUnwrap(ApplePlexArtworkAuthStore.decodeArtwork(valid, pixelCap: 64)?.cgImage)
        XCTAssertEqual(decoded.width, 64)
        XCTAssertEqual(decoded.height, 32)
    }

    // MARK: - Source channel filter

    @MainActor
    func testChannelFilterIsTrimmedAndRefusedOnlyWhenItHasNoRule() {
        XCTAssertEqual(SourcesManagerSheet.cleanedFilter("  group:sports, -shopping \n", type: .m3uPlaylist), "group:sports, -shopping")
        XCTAssertEqual(SourcesManagerSheet.cleanedFilter("   ", type: .xtream), "")
        XCTAssertNil(SourcesManagerSheet.cleanedFilter("-", type: .m3uPlaylist))
        XCTAssertNil(SourcesManagerSheet.cleanedFilter("group:", type: .stalker))
        XCTAssertEqual(SourcesManagerSheet.cleanedFilter("-", type: .dispatcharr), "", "Dispatcharr lineups are never filtered")
    }

    // MARK: - Background downloads

    #if !os(tvOS)
    @MainActor
    func testForegroundDownloadsPauseOnlyPendingRowsOfTheActiveProfile() {
        let rows = [
            makeDownload(id: "active", status: VodDownloadEntity.companion.STATUS_DOWNLOADING),
            makeDownload(id: "queued", status: VodDownloadEntity.companion.STATUS_QUEUED),
            makeDownload(id: "completed"),
            makeDownload(id: "paused", status: VodDownloadEntity.companion.STATUS_PAUSED),
            makeDownload(id: "failed", status: VodDownloadEntity.companion.STATUS_FAILED),
            makeDownload(id: "other", profileId: "p2", status: VodDownloadEntity.companion.STATUS_DOWNLOADING)
        ]
        XCTAssertEqual(AppModel.foregroundDownloadsToPause(rows, profileId: "p1"), ["active", "queued"])
        XCTAssertEqual(AppModel.foregroundDownloadsToPause(rows, profileId: "p2"), ["other"])
        XCTAssertTrue(AppModel.foregroundDownloadsToPause(rows, profileId: "p3").isEmpty)
    }

    @MainActor
    func testReturningToTheAppRearmsAnExpiredDownloadBackgroundTask() {
        let directory = FileManager.default.temporaryDirectory
            .appendingPathComponent("dialbird_bg_test_\(UUID().uuidString)", isDirectory: true)
        defer { try? FileManager.default.removeItem(at: directory) }
        let manager = AppleVodDownloadManager(customDirectoryURL: directory)
        var expirations: [() -> Void] = []
        var ended: [Int] = []
        manager.beginBackgroundTask = { onExpiration in
            expirations.append(onExpiration)
            return UIBackgroundTaskIdentifier(rawValue: expirations.count)
        }
        manager.endBackgroundTask = { ended.append($0.rawValue) }

        manager.handleSceneActive()
        XCTAssertEqual(expirations.count, 0, "no task without an active download")

        reportActiveDownloads(1, to: manager)
        manager.handleSceneActive()
        XCTAssertEqual(expirations.count, 1, "a held task is not started twice")

        expirations[0]()
        XCTAssertEqual(ended, [1])
        manager.handleSceneActive()
        XCTAssertEqual(expirations.count, 2)

        reportActiveDownloads(0, to: manager)
        XCTAssertEqual(ended, [1, 2])
        manager.handleSceneActive()
        XCTAssertEqual(expirations.count, 2)
    }

    /// The manager applies the count on the main queue, so wait for that queue to drain.
    private func reportActiveDownloads(_ count: Int32, to manager: AppleVodDownloadManager) {
        manager.onDownloadActiveChanged(activeCount: count, activeTitle: nil)
        let applied = expectation(description: "download count applied")
        DispatchQueue.main.async { applied.fulfill() }
        wait(for: [applied], timeout: 5)
    }
    #endif

    // MARK: - Saved recording player

    func testFailedSavedRecordingShowsTheErrorStateUntilANewOpenStarts() {
        XCTAssertEqual(phase(.error), .failed)
        XCTAssertEqual(phase(.buffering, isOpening: true, openFailed: true), .failed)
        // A retry must not flash the previous attempt's error.
        XCTAssertEqual(phase(.error, isOpening: true), .loading)
        XCTAssertEqual(phase(.buffering), .loading)
        XCTAssertEqual(phase(.ready, isBuffering: true), .loading)
        XCTAssertEqual(phase(nil), .loading)
        XCTAssertEqual(phase(.ready), .playing)
    }

    func testOnlyAFinishedPartAdvancesToTheNextOne() {
        XCTAssertEqual(phase(.ended).nextPart(after: 0, partCount: 3), 1)
        XCTAssertNil(phase(.ended).nextPart(after: 2, partCount: 3))
        XCTAssertNil(phase(.error).nextPart(after: 0, partCount: 3))
        // The slot still reports the finished part while the next one opens.
        XCTAssertNil(phase(.ended, isOpening: true).nextPart(after: 1, partCount: 3))
    }

    // MARK: - Sports status text

    func testScheduledGameUsesTheViewersTimeZoneInsteadOfTheFeedText() throws {
        // 2026-12-26 21:30 UTC
        let game = makeGame(startTs: 1_798_320_600, statusDetail: "12/26 - 4:30 PM EST")
        let london = try statusText(game, zone: "Europe/London")
        XCTAssertTrue(london.contains("21:30"), london)
        XCTAssertFalse(london.contains("EST"), london)
        let tokyo = try statusText(game, zone: "Asia/Tokyo")
        XCTAssertTrue(tokyo.contains("06:30"), tokyo)
        XCTAssertTrue(tokyo.contains("27"), tokyo)
    }

    func testStatusTextWithoutAStartTimeNeverFormatsTheEpoch() throws {
        XCTAssertEqual(try statusText(makeGame(startTs: 0, statusDetail: "Provider listing")), "sports_status_provider_listing")
        XCTAssertEqual(try statusText(makeGame(startTs: 0, statusDetail: "")), "sports_status_scheduled")
        XCTAssertEqual(try statusText(makeGame(startTs: 0, statusDetail: "", isLive: true)), "common_live")
    }

    func testPostponedCanceledAndSpoilerSafeStatusText() throws {
        XCTAssertEqual(try statusText(makeGame(startTs: 1_798_320_600, statusDetail: "Postponed")), "sports_status_postponed")
        XCTAssertEqual(try statusText(makeGame(startTs: 1_798_320_600, statusDetail: "Canceled")), "sports_status_canceled")
        let live = makeGame(startTs: 1_798_320_600, statusDetail: "Q4 2:00", isLive: true)
        XCTAssertEqual(try statusText(live), "Q4 2:00")
        XCTAssertEqual(try statusText(live, spoilerSafe: true), "common_live")
        let finished = makeGame(startTs: 1_798_320_600, statusDetail: "Final/OT", isCompleted: true)
        XCTAssertEqual(try statusText(finished, spoilerSafe: true), "sports_status_final")
    }

    // MARK: - Offline downloads

    func testDeletingADownloadIsRecheckedWhenConfirmed() {
        let rows = [makeDownload(id: "a")]
        XCTAssertEqual(OfflineDownloadPresentation.confirmDelete(downloadId: "a", downloads: rows, isMutationRestricted: false), .delete)
        XCTAssertEqual(OfflineDownloadPresentation.confirmDelete(downloadId: "a", downloads: rows, isMutationRestricted: true), .restricted)
        XCTAssertEqual(OfflineDownloadPresentation.confirmDelete(downloadId: "b", downloads: rows, isMutationRestricted: false), .alreadyGone)
    }

    func testDeleteSummaryNamesTheTitleAndItsSize() {
        let size = ByteCountFormatter.string(fromByteCount: 5_000_000_000, countStyle: .file)
        XCTAssertEqual(OfflineDownloadPresentation.deleteSummary(makeDownload(id: "a", bytes: 5_000_000_000)), "Movie · Films · \(size)")
        XCTAssertEqual(OfflineDownloadPresentation.deleteSummary(makeDownload(id: "a", bytes: 0)), "Movie · Films")
    }

    func testPlexDownloadRowMatchesOnlyTheSameOwnerServerAndQuality() {
        func match(_ row: VodDownloadEntity) -> String? {
            OfflineDownloadPresentation.plexRow(
                in: [row], profileId: "p1", serverMachineId: "srv", plexUserUuid: "USER",
                ratingKey: "42", downloadMode: "ORIGINAL"
            )?.downloadId
        }
        XCTAssertEqual(match(makeDownload(id: "a")), "a")
        XCTAssertNil(match(makeDownload(id: "a", profileId: "p2")))
        XCTAssertNil(match(makeDownload(id: "a", server: "other")))
        XCTAssertNil(match(makeDownload(id: "a", user: "other")))
        XCTAssertNil(match(makeDownload(id: "a", sourceId: "jellyfin")))
        XCTAssertNil(match(makeDownload(id: "a", itemId: "43")))
        XCTAssertNil(match(makeDownload(id: "a", mode: "TRANSCODED_720P_4M")))
        XCTAssertNil(match(makeDownload(id: "a", status: VodDownloadEntity.companion.STATUS_CANCELLED)))
    }

    // MARK: - Plex versions

    func testADownloadedPlexVersionDoesNotStandInForAnotherVersion() throws {
        func title(_ media: String) throws -> PlexMediaItem {
            let json = """
            {"MediaContainer":{"Metadata":[{"ratingKey":"42","key":"/library/metadata/42","type":"movie","title":"Movie","Media":[\(media)]}]}}
            """
            return try XCTUnwrap(PlexClient.Companion.shared.parseMetadataListResponse(rawJson: json).first)
        }
        let first = #"{"id":1,"Part":[{"id":10,"key":"/library/parts/10/a.mkv"}]}"#
        let second = #"{"id":2,"Part":[{"id":20,"key":"/library/parts/20/a.mp4"}]}"#
        func downloadId(_ item: PlexMediaItem, _ mode: PlexDownloadMode) -> String? {
            OfflineDownloadPresentation.plexVersionDownloadId(
                for: item, mode: mode, profileId: "p1", serverMachineId: " srv ", plexUserUuid: "user"
            )
        }
        let movie = try title(first + "," + second)
        let other = movie.withSelectedVersion(partId: 20)
        for mode in [PlexDownloadMode.original, PlexDownloadMode.companion.fromString(raw: "TRANSCODED_720P_4M")] {
            func match(_ row: VodDownloadEntity, _ item: PlexMediaItem) -> String? {
                OfflineDownloadPresentation.plexRow(
                    in: [row], profileId: "p1", serverMachineId: "srv", plexUserUuid: "user",
                    ratingKey: "42", downloadMode: mode.name, downloadId: downloadId(item, mode)
                )?.downloadId
            }
            let firstId = try XCTUnwrap(downloadId(movie, mode))
            let otherId = try XCTUnwrap(downloadId(other, mode))
            XCTAssertNotEqual(firstId, otherId)
            XCTAssertEqual(match(makeDownload(id: firstId, mode: mode.name), movie), firstId)
            XCTAssertNil(match(makeDownload(id: firstId, mode: mode.name), other))
            XCTAssertEqual(match(makeDownload(id: otherId, mode: mode.name), other), otherId)
            XCTAssertNil(match(makeDownload(id: otherId, mode: mode.name), movie))
        }
        let single = try title(first)
        XCTAssertNil(downloadId(single, .original), "one version keeps matching by title")
    }

    func testPlexVersionsAreOfferedOnlyWhenThereIsAChoice() throws {
        func title(_ media: String) throws -> PlexMediaItem {
            let json = """
            {"MediaContainer":{"Metadata":[{"ratingKey":"42","key":"/library/metadata/42","type":"movie","title":"Movie","Media":[\(media)]}]}}
            """
            return try XCTUnwrap(PlexClient.Companion.shared.parseMetadataListResponse(rawJson: json).first)
        }
        func options(_ item: PlexMediaItem) -> [PlexVersionOption] {
            PlexBadgeHelper.versionOptions(for: item) { "Version \($0)" }
        }
        let ultraHd = #"{"id":1,"width":3840,"height":2160,"bitrate":60000,"audioCodec":"truehd","Part":[{"id":10,"key":"/library/parts/10/a.mkv"}]}"#
        let fullHd = #"{"id":2,"width":1920,"height":1080,"bitrate":10000,"audioCodec":"aac","Part":[{"id":20,"key":"/library/parts/20/a.mp4"}]}"#
        let sameFormat = #"{"id":3,"width":1920,"height":1080,"bitrate":10000,"audioCodec":"aac","Part":[{"id":30,"key":"/library/parts/30/a.mp4"}]}"#
        let split = #"{"id":4,"height":1080,"Part":[{"id":40,"key":"/library/parts/40/a.mp4"},{"id":41,"key":"/library/parts/41/a.mp4"}]}"#

        let single = try title(fullHd)
        let splitTitle = try title(split)
        XCTAssertTrue(options(single).isEmpty)
        XCTAssertTrue(options(splitTitle).isEmpty)

        let movie = try title(ultraHd + "," + fullHd)
        XCTAssertEqual(options(movie), [
            PlexVersionOption(id: 10, label: "4K · TrueHD · 60 Mbps"),
            PlexVersionOption(id: 20, label: "1080p · AAC · 10 Mbps"),
        ])
        XCTAssertEqual(movie.withSelectedVersion(partId: 20).primaryPart?.id, 20)

        let untagged = #"{"id":5,"Part":[{"id":50,"key":"/library/parts/50/a.mp4"}]}"#
        let unknown = try title(fullHd + "," + untagged)
        XCTAssertEqual(options(unknown).last?.label, "Version 2")
        let twins = try title(fullHd + "," + sameFormat)
        XCTAssertEqual(options(twins).map(\.label), [
            "1080p · AAC · 10 Mbps · Version 1",
            "1080p · AAC · 10 Mbps · Version 2",
        ])
    }

    // MARK: - User-Agent recovery

    func testUserAgentOverrideIsOfferedOnlyWhenItCanBeApplied() {
        let cases: [(PlaybackRecoveryHint, Int32?)] = [
            (.none, 403), (.authHttp403, nil), (.providerHttp456, nil), (.none, 456), (.none, 458), (.none, 511),
        ]
        for (hint, code) in cases {
            XCTAssertTrue(PlayerUserAgentRecovery.isOffered(hint: hint, httpCode: code, isMutationRestricted: false))
            XCTAssertFalse(PlayerUserAgentRecovery.isOffered(hint: hint, httpCode: code, isMutationRestricted: true))
        }
        XCTAssertFalse(PlayerUserAgentRecovery.isOffered(hint: .notFound, httpCode: 404, isMutationRestricted: false))
    }

    // MARK: - Player prompts and controls

    func testRecordingFocusNeverRestoresToAnAbsentVideoSurface() {
        typealias Focus = SavedRecordingPlayerSheet.PlayerFocusTarget
        XCTAssertEqual(Focus.target(controls: true, tracks: false, failed: false, commercial: false), .playPause)
        XCTAssertEqual(Focus.target(controls: false, tracks: false, failed: false, commercial: false), .videoSurface)
        XCTAssertEqual(Focus.target(controls: true, tracks: false, failed: false, commercial: true), .skipCommercial)
        XCTAssertEqual(Focus.target(controls: false, tracks: false, failed: true, commercial: true), .retry)
        XCTAssertNil(Focus.target(controls: true, tracks: true, failed: false, commercial: true))
    }

    func testPromptsTakeFocusOnlyWhileTheControlsAreHidden() {
        func target(
            controls: Bool = false, panel: Bool = false, recovery: Bool = false, upNext: Bool = false, skip: Bool = false
        ) -> String? {
            PlayerPromptFocus.target(
                showControls: controls, hasOpenPanel: panel, showsRecovery: recovery, showsUpNext: upNext, showsSkip: skip
            )
        }
        XCTAssertEqual(target(), PlayerPromptFocus.surface)
        XCTAssertEqual(target(skip: true), PlayerPromptFocus.skip)
        XCTAssertEqual(target(upNext: true), PlayerPromptFocus.upNext)
        XCTAssertEqual(target(upNext: true, skip: true), PlayerPromptFocus.upNext)
        XCTAssertEqual(target(recovery: true, upNext: true, skip: true), PlayerPromptFocus.retry)
        XCTAssertEqual(target(controls: true, recovery: true), PlayerPromptFocus.retry)
        XCTAssertNil(target(controls: true, upNext: true, skip: true))
        XCTAssertNil(target(panel: true, recovery: true, upNext: true, skip: true))
    }

    func testControlsHideTimerRestartsWhenAnErrorClears() {
        func triggers(_ error: String?, paused: Bool = false) -> [Bool] {
            PlayerControlsAutoHide.triggers(isPaused: paused, errorMessage: error)
        }
        XCTAssertNotEqual(triggers("Stream unavailable"), triggers(nil))
        XCTAssertNotEqual(triggers(nil, paused: true), triggers(nil))

        func allowed(controls: Bool = true, paused: Bool = false, error: String? = nil, scrubbing: Bool = false, panel: Bool = false) -> Bool {
            PlayerControlsAutoHide.isAllowed(
                showControls: controls, isPaused: paused, errorMessage: error, isScrubbing: scrubbing, hasOpenPanel: panel
            )
        }
        XCTAssertTrue(allowed())
        XCTAssertFalse(allowed(error: "Stream unavailable"))
        XCTAssertFalse(allowed(controls: false))
        XCTAssertFalse(allowed(paused: true))
        XCTAssertFalse(allowed(scrubbing: true))
        XCTAssertFalse(allowed(panel: true))
    }

    @MainActor
    func testSideGuideProgrammeRollsOverAtItsBoundary() {
        let programs = [makeProgram("First", start: 100, end: 200), makeProgram("Second", start: 200, end: 300)]
        XCTAssertNil(EpgSelectionPolicy.shared.selectCurrentAndNext(programs: programs, nowSec: 99).first)
        XCTAssertEqual(EpgSelectionPolicy.shared.selectCurrentAndNext(programs: programs, nowSec: 199).first?.title, "First")
        XCTAssertEqual(EpgSelectionPolicy.shared.selectCurrentAndNext(programs: programs, nowSec: 200).first?.title, "Second")
        XCTAssertNil(EpgSelectionPolicy.shared.selectCurrentAndNext(programs: programs, nowSec: 300).first)
        XCTAssertNil(EpgSelectionPolicy.shared.selectCurrentAndNext(programs: [], nowSec: 100).first)
    }

    /// The host stands in for the player overlay: its body runs on every position update and contains the side guide.
    @MainActor
    func testSideGuideIsNotRebuiltByPositionUpdates() async throws {
        let model = try XCTUnwrap(AppModel.running)
        let scene = try XCTUnwrap(UIApplication.shared.connectedScenes.compactMap { $0 as? UIWindowScene }.first)
        let position = SideGuidePosition()
        let window = UIWindow(windowScene: scene)
        window.rootViewController = UIHostingController(rootView: SideGuideHost(position: position).environment(model))
        window.isHidden = false
        defer {
            window.isHidden = true
            window.rootViewController = nil
        }
        try await Task.sleep(nanoseconds: 500_000_000)
        XCTAssertGreaterThan(PlayerSideGuide.bodyEvaluations, 0)

        let guideBefore = PlayerSideGuide.bodyEvaluations
        let hostBefore = position.hostEvaluations
        for step in 1...20 {
            position.ms = step * 500
            try await Task.sleep(nanoseconds: 50_000_000)
        }
        XCTAssertGreaterThanOrEqual(position.hostEvaluations - hostBefore, 15, "the host must follow the position")
        // The running app can still publish a few state changes of its own.
        XCTAssertLessThanOrEqual(
            PlayerSideGuide.bodyEvaluations - guideBefore,
            5,
            "host=\(position.hostEvaluations - hostBefore), guide=\(PlayerSideGuide.bodyEvaluations - guideBefore)"
        )
    }

    // MARK: - Repeating recording rules

    func testProgramSearchShowsDatesInTheSelectedZoneAcrossMidnight() throws {
        let zone = try XCTUnwrap(TimeZone(secondsFromGMT: 3_600))
        let locale = Locale(identifier: "en_GB")
        func window(_ start: Int64) -> String {
            DialbirdTimeFormatter.programWindow(startSec: start, endSec: start + 3_600, use24Hour: true, timeZone: zone, locale: locale)
        }
        XCTAssertNotEqual(window(0), window(86_400))
        let overnightEnd = DialbirdTimeFormatter.formatDateAndTime(epochMs: 84_600_000, use24Hour: true, timeZone: zone, locale: locale)
        XCTAssertTrue(window(81_000).hasSuffix(overnightEnd))
        XCTAssertEqual(DialbirdTimeFormatter.programWindow(startSec: .max, endSec: .max, use24Hour: true, timeZone: zone, locale: locale), "")
    }

    func testCustomRecurringDaysShowEveryDayInLocalWeekOrder() {
        let gb = RecurringRuleFormat.weekdayList([1, 3, 7], locale: Locale(identifier: "en_GB"))
        XCTAssertTrue(gb.hasPrefix("Monday"))
        XCTAssertTrue(gb.contains("Wednesday"))
        XCTAssertTrue(gb.hasSuffix("Sunday"))
        let us = RecurringRuleFormat.weekdayList([1, 3, 7], locale: Locale(identifier: "en_US"))
        XCTAssertTrue(us.hasPrefix("Sunday"))
        XCTAssertTrue(us.hasSuffix("Wednesday"))
    }

    func testRepeatingRuleSummaryNamesDaysAndMarksTheNextDay() {
        let locale = Locale(identifier: "en_GB")
        func summary(_ recurrence: String, start: Int32, duration: Int32) -> String {
            RecurringRuleFormat.summary(
                makeRecurringRule(recurrence, start: start, duration: duration), use24Hour: true, locale: locale,
                localize: { key, args in ([key] + args.map { "\($0)" }).joined(separator: " ") }
            )
        }
        XCTAssertEqual(summary("WEEKLY:7", start: 600, duration: 60), "Sunday · 10:00–11:00")
        XCTAssertEqual(summary("WEEKDAYS", start: 1380, duration: 120), "recurring_weekdays · recurring_next_day 23:00–01:00")
        XCTAssertEqual(summary("MONTHLY:3", start: 0, duration: 30), "recurring_monthly 3 · 00:00–00:30")
        XCTAssertEqual(summary("WEEKLY:9", start: 0, duration: 30), "")
        XCTAssertEqual(RecurringRuleFormat.typeKey("RECURRING"), "recurring_type")
        XCTAssertEqual(RecurringRuleFormat.weekOrder(locale: Locale(identifier: "en_US")), [7, 1, 2, 3, 4, 5, 6])
        XCTAssertEqual(RecurringRuleFormat.weekOrder(locale: locale), [1, 2, 3, 4, 5, 6, 7])
    }

    func testRepeatingRuleProblemsAreReportedInOrder() {
        let other = makeRecurringRule("DAILY", start: 1380, duration: 120)
        func problem(
            channel: String? = "ch", days: Set<Int> = [1], monthlyDay: Int = 0, start: Int = 600, end: Int = 660,
            excluding: String? = nil
        ) -> RecurringRuleFormat.Problem? {
            RecurringRuleFormat.problem(
                channelId: channel, days: days, monthlyDay: monthlyDay, start: start, end: end,
                existingRules: [other], excludingRuleId: excluding
            )
        }
        XCTAssertNil(problem())
        XCTAssertEqual(problem(channel: nil, days: []), .channel)
        XCTAssertEqual(problem(days: []), .days)
        XCTAssertNil(problem(days: [], monthlyDay: 5))
        XCTAssertEqual(problem(end: 600), .time)
        XCTAssertEqual(problem(start: 0, end: 481), .time)
        XCTAssertEqual(problem(start: 30, end: 90), .overlap("Show"))
        XCTAssertNil(problem(start: 30, end: 90, excluding: "rule"))
        XCTAssertNil(problem(channel: "elsewhere", start: 30, end: 90))
    }

    /// The shared store refuses the switch in the rule list and names the other rule in a toast.
    func testARefusedRuleSwitchNamesTheOtherRuleInEveryLanguage() {
        let late = AutoDvrRuleEntity(
            id: "late", label: "Late", ruleType: "RECURRING", matchQuery: "Late", channelId: "ch",
            prePaddingMinutes: 0, postPaddingMinutes: 0, enabled: false, createdAtEpochMs: 0, newOnly: false,
            recurrenceRule: "WEEKLY:1", recurrenceStartMinutes: 30, recurrenceDurationMinutes: 60
        )
        let early = makeRecurringRule("DAILY", start: 0, duration: 60)
        XCTAssertEqual(RecurringSchedule.shared.overlapWhenEnabled(rules: [late, early], rule: late)?.label, "Show")

        let bridge = AppleStringsBridge()
        for locale in DialbirdLocales.supported {
            bridge.setLanguageTag(locale.tag)
            let message = bridge.str(key: .recurringErrOverlap, args: ["Show"])
            XCTAssertTrue(message.contains("Show"), "\(locale.tag): \(message)")
        }
        bridge.setLanguageTag("en")
        XCTAssertEqual(
            bridge.str(key: .recurringErrOverlap, args: ["Show"]), "This time overlaps the rule “Show” on the same channel."
        )
    }

    // MARK: - Jellyfin server discovery

    func testServerDiscoveryIsOfferedOnlyInBuildsSignedForMulticast() {
        XCTAssertTrue(JellyfinLanDiscovery.allowsBroadcast(entitlementsFile: "Dialbird/Dialbird.entitlements"))
        XCTAssertFalse(JellyfinLanDiscovery.allowsBroadcast(entitlementsFile: "Dialbird/Dialbird-NoMulticast.entitlements"))
        XCTAssertFalse(JellyfinLanDiscovery.allowsBroadcast(entitlementsFile: "Dialbird/DialbirdTV-NoMulticast.entitlements"))
        XCTAssertFalse(JellyfinLanDiscovery.allowsBroadcast(entitlementsFile: ""))
        XCTAssertFalse(JellyfinLanDiscovery.allowsBroadcast(entitlementsFile: nil))
        XCTAssertNotNil(Bundle.main.object(forInfoDictionaryKey: JellyfinLanDiscovery.entitlementsInfoKey))
    }

    // MARK: - Pending reminders

    func testReminderLookupFindsOnlyTheMatchingProgrammeOrGame() {
        let show = makeReminder(id: "epg_news_100", channelId: "news", start: 100)
        let game = makeReminder(id: "game_g1", channelId: "sports", gameId: "g1", start: 200)
        let pending = [show, game]
        XCTAssertEqual(ReminderLookup.forProgram(channelId: "news", startEpochSec: 100, in: pending)?.reminderId, "epg_news_100")
        XCTAssertNil(ReminderLookup.forProgram(channelId: "news", startEpochSec: 200, in: pending))
        XCTAssertNil(ReminderLookup.forProgram(channelId: "sports", startEpochSec: 100, in: pending))
        XCTAssertEqual(ReminderLookup.forGame(gameId: "g1", in: pending)?.reminderId, "game_g1")
        XCTAssertNil(ReminderLookup.forGame(gameId: "g2", in: pending))
        XCTAssertNil(ReminderLookup.forGame(gameId: "", in: pending))
    }

    // MARK: - Channel decoder

    func testChannelDecoderChoiceFollowsTheGlobalSettingUnlessTheChannelHasOne() {
        XCTAssertEqual(ChannelDecoderChoice.resolve("SOFTWARE"), .software)
        XCTAssertEqual(ChannelDecoderChoice.resolve("hardware"), .hardware)
        XCTAssertNil(ChannelDecoderChoice.resolve("AUTO"))
        XCTAssertNil(ChannelDecoderChoice.resolve(""))
        XCTAssertNil(ChannelDecoderChoice.resolve(nil))
    }

    #if !os(tvOS)
    // MARK: - Reminder notifications

    func testForegroundReminderIsHiddenWhenItsChannelIsNotAllowed() {
        func presents(
            id: String? = "r1", channelId: String = "news", blocked: Bool = false, banner: String? = nil
        ) -> Bool {
            AppleReminderBridge.shouldPresent(
                reminderId: id, channelId: channelId, isPresentationBlocked: blocked, activeBannerId: banner,
                allowsChannel: { $0 == "news" }
            )
        }
        XCTAssertTrue(presents())
        XCTAssertTrue(presents(banner: "r2"))
        XCTAssertFalse(presents(channelId: "adult"))
        XCTAssertFalse(presents(channelId: ""))
        XCTAssertFalse(presents(id: nil))
        XCTAssertFalse(presents(blocked: true))
        XCTAssertFalse(presents(banner: "r1"))
    }
    #endif

    // MARK: - Fixtures

    private func makeRecurringRule(_ recurrence: String, start: Int32, duration: Int32) -> AutoDvrRuleEntity {
        AutoDvrRuleEntity(
            id: "rule", label: "Show", ruleType: "RECURRING", matchQuery: "Show", channelId: "ch",
            prePaddingMinutes: 2, postPaddingMinutes: 30, enabled: true, createdAtEpochMs: 0, newOnly: false,
            recurrenceRule: recurrence, recurrenceStartMinutes: start, recurrenceDurationMinutes: duration
        )
    }

    private func makeReminder(id: String, channelId: String, gameId: String = "", start: Int64) -> ReminderEntity {
        ReminderEntity(
            reminderId: id, title: "Show", subtitle: "", channelId: channelId, gameId: gameId,
            triggerEpochSec: start, fired: false
        )
    }

    private func makeProgram(_ title: String, start: Int64, end: Int64) -> EpgProgramEntity {
        EpgProgramEntity(
            id: start, sourceId: "source", tvgIdLower: "news", startEpochSec: start,
            endEpochSec: end, title: title, subtitle: "", description: "", category: "",
            isLive: false, isNew: false, iconUrl: "", normBlob: "", isSpecificMatchup: false,
            feedKey: 0, catchupId: "",
            contentRating: "", isPreviouslyShown: false, isPremiere: false, originalAirDate: "",
            isEndTimeInferred: false
        )
    }

    private func phase(
        _ status: SlotPlaybackStatus?,
        isBuffering: Bool = false,
        isOpening: Bool = false,
        openFailed: Bool = false
    ) -> SavedRecordingPlaybackPhase {
        .resolve(status: status, isBuffering: isBuffering, isOpening: isOpening, openFailed: openFailed)
    }

    private func statusText(_ game: GameEventItem, zone: String = "Europe/London", spoilerSafe: Bool = false) throws -> String {
        SportsGameStatusText.resolve(
            game: game,
            spoilerSafe: spoilerSafe,
            alwaysIncludeDate: true,
            use24Hour: true,
            timeZone: try XCTUnwrap(TimeZone(identifier: zone)),
            locale: Locale(identifier: "en_GB"),
            localize: { $0 }
        )
    }

    private func makeGame(
        startTs: Int64,
        statusDetail: String,
        isLive: Bool = false,
        isCompleted: Bool = false
    ) -> GameEventItem {
        let team = TeamCompetitor(
            espnId: "", name: "", shortName: "", abbreviation: "", location: "", nickname: "", score: "", rank: nil
        )
        return GameEventItem(
            gameId: "g1", espnEventId: "", league: "nfl", leagueLabel: "NFL", title: "Away at Home", shortTitle: "",
            startTs: startTs, statusName: "", statusDetail: statusDetail, isLive: isLive, isCompleted: isCompleted,
            period: 0, homeTeam: team, awayTeam: team, broadcastNetworks: [], isTop25: false, bestRank: nil,
            isSec: false, myTeamKeys: [], feeds: [], primaryChannelId: nil, catchupChannelId: nil,
            catchupProgram: nil, matchedReplay: nil
        )
    }

    // MARK: - Wave 5: Guide DST math, entity copy helpers, Plex offline picker, loopback HTTP parser

    func testGuideTimelineGeometryDstAndFractionalOffsetZone() throws {
        let geometry = GuideTimelineGeometry()
        let ny = try XCTUnwrap(TimeZone(identifier: "America/New_York"))
        var nyCal = Calendar(identifier: .gregorian)
        nyCal.timeZone = ny

        // 2026-03-07 20:00 EST -> 2026-03-08 20:00 EDT crosses US spring-forward (23 hours = 46 half-hour steps).
        let beforeSpring = try XCTUnwrap(nyCal.date(from: DateComponents(year: 2026, month: 3, day: 7, hour: 20, minute: 0)))
        let springFloor = geometry.localSlotFloorSec(nowSec: Int64(beforeSpring.timeIntervalSince1970), timeZone: ny)
        XCTAssertEqual(geometry.dayJumpStep(slotFloorSec: springFloor, timeZone: ny, dayDelta: 1), 46)

        // 2026-10-31 20:00 EDT -> 2026-11-01 20:00 EST crosses US fall-back (25 hours = 50 half-hour steps).
        let beforeFall = try XCTUnwrap(nyCal.date(from: DateComponents(year: 2026, month: 10, day: 31, hour: 20, minute: 0)))
        let fallFloor = geometry.localSlotFloorSec(nowSec: Int64(beforeFall.timeIntervalSince1970), timeZone: ny)
        XCTAssertEqual(geometry.dayJumpStep(slotFloorSec: fallFloor, timeZone: ny, dayDelta: 1), 50)

        // Asia/Kathmandu (+05:45) must floor 07:42 local to 07:30 local (NOT 07:15/07:45 UTC half-hour).
        let ktm = try XCTUnwrap(TimeZone(identifier: "Asia/Kathmandu"))
        var ktmCal = Calendar(identifier: .gregorian)
        ktmCal.timeZone = ktm
        let ktmDate = try XCTUnwrap(ktmCal.date(from: DateComponents(year: 2026, month: 6, day: 15, hour: 7, minute: 42, second: 18)))
        let ktmFloor = geometry.localSlotFloorSec(nowSec: Int64(ktmDate.timeIntervalSince1970), timeZone: ktm)
        let flooredComps = ktmCal.dateComponents([.hour, .minute, .second], from: Date(timeIntervalSince1970: TimeInterval(ktmFloor)))
        XCTAssertEqual(flooredComps.hour, 7)
        XCTAssertEqual(flooredComps.minute, 30)
        XCTAssertEqual(flooredComps.second, 0)

        // Day selection highlights Now only at offset 0 and Tomorrow anywhere on tomorrow's local date.
        XCTAssertTrue(geometry.isDayJumpSelected(dayDelta: 0, windowStepOffset: 0, slotFloorSec: springFloor, windowStartSec: springFloor, timeZone: ny))
        XCTAssertFalse(geometry.isDayJumpSelected(dayDelta: 0, windowStepOffset: 2, slotFloorSec: springFloor, windowStartSec: springFloor + 3600, timeZone: ny))
        let tomorrowStart = springFloor + Int64(46) * 1800
        XCTAssertTrue(geometry.isDayJumpSelected(dayDelta: 1, windowStepOffset: 46, slotFloorSec: springFloor, windowStartSec: tomorrowStart, timeZone: ny))
        XCTAssertEqual(geometry.dayJumpStep(slotFloorSec: springFloor, timeZone: ny, dayDelta: 2), 94)
        XCTAssertEqual(geometry.dayJumpStep(slotFloorSec: springFloor, timeZone: ny, dayDelta: 4), 190)
    }

    func testEntityUpdatingHelpersPreserveUntouchedFields() {
        let modules = EnabledAppModules(
            iptvLive: true, sportsHub: false, dvrRecordings: true, iptvVod: false,
            plex: true, jellyfin: false, pinPlexRail: true, localMedia: false
        )
        let toggled = modules.updating(jellyfin: true, pinPlexRail: false)
        XCTAssertTrue(toggled.iptvLive)
        XCTAssertFalse(toggled.sportsHub)
        XCTAssertTrue(toggled.dvrRecordings)
        XCTAssertFalse(toggled.iptvVod)
        XCTAssertTrue(toggled.plex)
        XCTAssertTrue(toggled.jellyfin)
        XCTAssertFalse(toggled.pinPlexRail)

        let rules = ParentRules(
            enabled: true, unlocked: false, channels: ["ch1"], groups: ["Adult"],
            lockReplays: true, blockAdult: true, maxRating: "PG-13"
        )
        let updatedRules = rules.updating(unlocked: true, maxRating: .some(nil))
        XCTAssertTrue(updatedRules.enabled)
        XCTAssertTrue(updatedRules.unlocked)
        XCTAssertEqual(updatedRules.channels, ["ch1"])
        XCTAssertEqual(updatedRules.groups, ["Adult"])
        XCTAssertNil(updatedRules.maxRating)

        let cap = CaptionStylePrefs(textScalePercent: 100, textColorArgb: -1, bgAlphaPercent: 70, edgeType: 1, offsetMs: 0)
        let biggerCap = cap.updating(textScalePercent: 150, edgeType: 2)
        XCTAssertEqual(biggerCap.textScalePercent, 150)
        XCTAssertEqual(biggerCap.bgAlphaPercent, 70)
        XCTAssertEqual(biggerCap.edgeType, 2)
    }

    func testHasCompletedPlexDownloadMatchesSingleAndMultiVersion() throws {
        func title(_ media: String) throws -> PlexMediaItem {
            let json = """
            {"MediaContainer":{"Metadata":[{"ratingKey":"42","key":"/library/metadata/42","type":"movie","title":"Movie","Media":[\(media)]}]}}
            """
            return try XCTUnwrap(PlexClient.Companion.shared.parseMetadataListResponse(rawJson: json).first)
        }
        let first = #"{"id":1,"Part":[{"id":10,"key":"/library/parts/10/a.mkv"}]}"#
        let second = #"{"id":2,"Part":[{"id":20,"key":"/library/parts/20/a.mp4"}]}"#

        let single = try title(first)
        let completed = makeDownload(id: "d1", status: VodDownloadEntity.companion.STATUS_COMPLETED)
        let downloading = makeDownload(id: "d2", status: VodDownloadEntity.companion.STATUS_DOWNLOADING)
        XCTAssertTrue(OfflineDownloadPresentation.hasCompletedPlexDownload(
            for: single, in: [completed], profileId: "p1", serverMachineId: "srv", plexUserUuid: "user"
        ))
        XCTAssertFalse(OfflineDownloadPresentation.hasCompletedPlexDownload(
            for: single, in: [downloading], profileId: "p1", serverMachineId: "srv", plexUserUuid: "user"
        ))

        let multi = try title(first + "," + second)
        let other = multi.withSelectedVersion(partId: 20)
        let firstId = try XCTUnwrap(OfflineDownloadPresentation.plexVersionDownloadId(
            for: multi, mode: .original, profileId: "p1", serverMachineId: "srv", plexUserUuid: "user"
        ))
        let multiCompleted = makeDownload(id: firstId, status: VodDownloadEntity.companion.STATUS_COMPLETED)
        XCTAssertTrue(OfflineDownloadPresentation.hasCompletedPlexDownload(
            for: multi, in: [multiCompleted], profileId: "p1", serverMachineId: "srv", plexUserUuid: "user"
        ))
        XCTAssertFalse(OfflineDownloadPresentation.hasCompletedPlexDownload(
            for: other, in: [multiCompleted], profileId: "p1", serverMachineId: "srv", plexUserUuid: "user"
        ))
    }

    func testLoopbackHttpServerRequestParser() throws {
        let valid = Data("get /stream/token?x=1 HTTP/1.1\r\nHost: 127.0.0.1\r\nRange: bytes=0-1023\r\n".utf8)
        let parsed = try XCTUnwrap(AppleLoopbackHttpServer.parseRequest(from: valid))
        XCTAssertEqual(parsed.method, "GET")
        XCTAssertEqual(parsed.rawTarget, "/stream/token?x=1")
        XCTAssertEqual(parsed.headerValue("range"), "bytes=0-1023")
        XCTAssertEqual(parsed.headerValue("host"), "127.0.0.1")
        XCTAssertNil(parsed.headerValue("authorization"))

        XCTAssertNil(AppleLoopbackHttpServer.parseRequest(from: Data("MALFORMED".utf8)))
        XCTAssertNil(AppleLoopbackHttpServer.parseRequest(from: Data([0xFF, 0xFE])))
    }

    private func makeDownload(
        id: String,
        profileId: String = "p1",
        sourceId: String = "plex",
        itemId: String = "42",
        bytes: Int64 = 0,
        status: String = VodDownloadEntity.companion.STATUS_COMPLETED,
        mode: String = "ORIGINAL",
        server: String = "srv",
        user: String = "user"
    ) -> VodDownloadEntity {
        VodDownloadEntity(
            downloadId: id, profileId: profileId, sourceId: sourceId, itemKind: "plex_movie", itemId: itemId,
            seriesId: nil, seasonNumber: 0, episodeNumber: 0, title: "Movie", subtitle: "Films", posterUrl: "",
            streamRef: "", localPath: "", bytesDownloaded: bytes, totalBytes: -1, status: status, errorDetail: "",
            updatedAtEpochMs: 0, downloadMode: mode, subtitleSidecarsJson: "[]", markersJson: "[]",
            plexServerMachineId: server, plexUserUuid: user, localPosterPath: "", localBackdropPath: ""
        )
    }
}

@Observable
private final class SideGuidePosition {
    var ms = 0
    @ObservationIgnored var hostEvaluations = 0
}

private struct SideGuideHost: View {
    let position: SideGuidePosition
    @Environment(\.dialbirdTheme) private var theme
    @State private var showSideGuide = true
    @State private var sideGuideClose = PlayerSideGuideCloseAction()

    var body: some View {
        let _ = (position.hostEvaluations += 1)
        let dark = theme.darkOverlayTheme
        ZStack {
            Text("\(position.ms)")
            if showSideGuide {
                HStack {
                    Spacer()
                    PlayerSideGuide(onClose: sideGuideClose)
                        .equatable()
                        .environment(\.dialbirdTheme, dark)
                        .environment(\.colorScheme, .dark)
                        .onAppear {
                            sideGuideClose.close = { withAnimation { showSideGuide = false } }
                        }
                        .onDisappear {
                            sideGuideClose.close = {}
                        }
                }
            }
        }
    }
}
