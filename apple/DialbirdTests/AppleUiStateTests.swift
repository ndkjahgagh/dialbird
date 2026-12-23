import XCTest
import UIKit
import DialbirdCore
@testable import Dialbird

final class AppleUiStateTests: XCTestCase {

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

    // MARK: - Background downloads

    #if !os(tvOS)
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
        XCTAssertNil(PlayerSideGuide.currentProgram(programs, nowSec: 99))
        XCTAssertEqual(PlayerSideGuide.currentProgram(programs, nowSec: 199)?.title, "First")
        XCTAssertEqual(PlayerSideGuide.currentProgram(programs, nowSec: 200)?.title, "Second")
        XCTAssertNil(PlayerSideGuide.currentProgram(programs, nowSec: 300))
        XCTAssertNil(PlayerSideGuide.currentProgram(nil, nowSec: 100))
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

    private func makeProgram(_ title: String, start: Int64, end: Int64) -> EpgProgramEntity {
        EpgProgramEntity(
            id: start, sourceId: "source", tvgIdLower: "news", startEpochSec: start,
            endEpochSec: end, title: title, subtitle: "", description: "", category: "",
            isLive: false, isNew: false, iconUrl: "", normBlob: "", isSpecificMatchup: false,
            feedKey: 0, catchupId: "",
            contentRating: "", isPreviouslyShown: false, isPremiere: false, originalAirDate: ""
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
