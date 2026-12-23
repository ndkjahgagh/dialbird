import XCTest
import DialbirdCore
@testable import Dialbird

final class AppleUiStateTests: XCTestCase {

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

    // MARK: - Fixtures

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
