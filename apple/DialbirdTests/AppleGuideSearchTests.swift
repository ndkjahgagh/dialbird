import XCTest
import DialbirdCore
@testable import Dialbird

final class AppleGuideSearchTests: XCTestCase {
    @MainActor
    func testMultiViewPickerLimitsMatchesAfterFiltering() {
        let channels = (0..<130).map { index in
            channel(streamRef: String(index), title: index < 5 ? "Sports" : "News")
        }
        let all = MultiViewView.swapPickerChannels(channels, query: "")
        XCTAssertEqual(all.count, 120)
        XCTAssertEqual(all.last?.streamRef, "119")
        let news = MultiViewView.swapPickerChannels(channels, query: "news")
        XCTAssertEqual(news.count, 120)
        XCTAssertEqual(news.first?.streamRef, "5")
        XCTAssertEqual(news.last?.streamRef, "124")
        XCTAssertEqual(MultiViewView.swapPickerChannels(channels, query: "General").count, 120)
        XCTAssertTrue(MultiViewView.swapPickerChannels(channels, query: "missing").isEmpty)
    }

    func testPublishedProgramHitsRequireCurrentQueryProfileGuideAndChannelSnapshot() {
        let original = channel(streamRef: "old")
        let hit = searchResult(channel: original)
        let first = searchKey()
        let snapshot = AppleGuideProgramSearchSnapshot(key: first, hits: [hit])

        XCTAssertEqual(snapshot.results(for: first).count, 1)
        XCTAssertTrue(snapshot.results(for: searchKey(query: "weather")).isEmpty)
        XCTAssertTrue(snapshot.results(for: searchKey(queryRevision: 2)).isEmpty)
        XCTAssertTrue(snapshot.results(for: searchKey(profileId: "other")).isEmpty)
        XCTAssertTrue(snapshot.results(for: searchKey(epgRevision: 2)).isEmpty)
        XCTAssertTrue(snapshot.results(for: searchKey(catalogRevision: 2)).isEmpty)
        XCTAssertTrue(snapshot.results(for: searchKey(favoriteIds: ["different-channel"])).isEmpty)
        XCTAssertTrue(snapshot.results(for: searchKey(favoritesOnly: true)).isEmpty)
        XCTAssertTrue(snapshot.results(for: searchKey(replaysOnly: true)).isEmpty)
        XCTAssertTrue(snapshot.results(for: searchKey(bucket: "Sports")).isEmpty)
        var hidden = first
        hidden.hiddenUnhealthy = ["channel"]
        XCTAssertTrue(snapshot.results(for: hidden).isEmpty)
        let prior = AppleGuideProgramSearchSnapshot(key: hidden, hits: [hit])
        XCTAssertTrue(prior.results(for: first).isEmpty)
        var task = AppleGuideProgramSearchTaskKey(
            query: "news", queryRevision: 1, savedSearchName: nil, savedSearchQuery: nil,
            savedSearchCategory: nil, savedSearchTime: nil, savedSearchExcludeRecorded: false,
            profileId: "p", rulesRestricted: false, rulesLockReplays: false, epgRevision: 1, listKey: "all"
        )
        let healthy = task
        task.hiddenUnhealthy = ["channel"]
        XCTAssertNotEqual(task, healthy)
    }

    @MainActor
    func testProgramMatchesUseTheCurrentEligibleChannelInsteadOfTheSearchCopy() throws {
        let old = channel(streamRef: "old")
        let current = channel(streamRef: "current")
        let hit = searchResult(channel: old)

        let rehydrated = LiveGuideView.eligibleProgramResults(
            [hit], visibleChannels: [current], activeSection: .tvGuide, favoriteChannelIds: [current.channelId],
            tvGuideFavoritesOnly: true, tvGuideReplaysOnly: false, selectedBucket: nil, channelPrefs: [:]
        )
        let result = try XCTUnwrap(rehydrated.first)
        XCTAssertEqual(result.channel.streamRef, "current")
        XCTAssertEqual(result.program.title, hit.program.title)

        XCTAssertTrue(LiveGuideView.eligibleProgramResults(
            [hit], visibleChannels: [current], activeSection: .tvGuide, favoriteChannelIds: [],
            tvGuideFavoritesOnly: true, tvGuideReplaysOnly: false, selectedBucket: nil, channelPrefs: [:]
        ).isEmpty)
        XCTAssertTrue(LiveGuideView.eligibleProgramResults(
            [hit], visibleChannels: [channel(sourceId: "replacement", streamRef: "current")],
            activeSection: .tvGuide, favoriteChannelIds: [], tvGuideFavoritesOnly: false,
            tvGuideReplaysOnly: false, selectedBucket: nil, channelPrefs: [:]
        ).isEmpty)

        // NavSection.favorites enforces favorite membership even when tvGuideFavoritesOnly is false.
        XCTAssertTrue(LiveGuideView.eligibleProgramResults(
            [hit], visibleChannels: [current], activeSection: .favorites, favoriteChannelIds: [],
            tvGuideFavoritesOnly: false, tvGuideReplaysOnly: false, selectedBucket: nil, channelPrefs: [:]
        ).isEmpty)
        XCTAssertEqual(LiveGuideView.eligibleProgramResults(
            [hit], visibleChannels: [current], activeSection: .favorites, favoriteChannelIds: [current.channelId],
            tvGuideFavoritesOnly: false, tvGuideReplaysOnly: false, selectedBucket: nil, channelPrefs: [:]
        ).count, 1)

        // Leaving Guide preserves its hidden filter for the next visit only.
        XCTAssertFalse(current.hasCatchup)
        for section in [NavSection.tvGuide, NavSection.favorites, NavSection.allChannels] {
            let matches = LiveGuideView.eligibleProgramResults(
                [hit], visibleChannels: [current], activeSection: section, favoriteChannelIds: [current.channelId],
                tvGuideFavoritesOnly: false, tvGuideReplaysOnly: true, selectedBucket: nil, channelPrefs: [:]
            )
            XCTAssertEqual(matches.count, section == .tvGuide ? 0 : 1)
        }

        // M17: EPG-only match resolves against eligibleProgramResults even when displayed station list is empty.
        let resolved = LiveGuideView.resolveInspectedChannel(
            inspectedChannel: current,
            inspectedProgram: hit.program,
            displayed: [],
            eligiblePrograms: rehydrated,
            query: "news"
        )
        XCTAssertEqual(resolved?.channelId, current.channelId)
        XCTAssertEqual(resolved?.streamRef, "current")
    }

    @MainActor
    func testIndexedInspectionMatchesAFullScanWithoutReadingTheList() {
        func row(_ id: String, source: String = "source", ref: String) -> ChannelEntity {
            channel(channelId: id, sourceId: source, streamRef: ref)
        }
        func inspect(_ target: ChannelEntity, in rows: [ChannelEntity], index: [String: Int]?) -> String? {
            LiveGuideView.resolveInspectedChannel(
                inspectedChannel: target, inspectedProgram: nil, displayed: rows,
                eligiblePrograms: [], query: "", index: index
            )?.streamRef
        }
        let rows = [
            row("a", ref: "0"), row("b", ref: "1"), row("b", ref: "2"),
            row("b", source: "other", ref: "3"), row("c", ref: "4"),
        ]
        let index = LiveGuideView.channelIndex(rows)
        XCTAssertEqual(index, ["a": 0, "b": 1, "c": 4])

        let targets = rows + [row("missing", ref: "x"), row("c", source: "other", ref: "x")]
        for target in targets {
            XCTAssertEqual(inspect(target, in: rows, index: index), inspect(target, in: rows, index: nil))
        }
        XCTAssertEqual(inspect(row("b", source: "other", ref: "x"), in: rows, index: index), "3")

        // Only a scan could find this row, so a nil result shows the index answered on its own.
        XCTAssertNil(inspect(rows[4], in: rows, index: ["a": 0]))
        // A position from another list must not select the wrong channel.
        XCTAssertEqual(inspect(rows[4], in: rows, index: ["c": 0]), "4")
        XCTAssertEqual(inspect(rows[4], in: rows, index: ["c": 99]), "4")
    }

    private func searchKey(
        query: String = "news",
        queryRevision: UInt64 = 1,
        profileId: String = "primary",
        epgRevision: Int64 = 1,
        catalogRevision: Int64 = 1,
        favoriteIds: Set<String> = ["channel"],
        section: String = "TV_GUIDE",
        favoritesOnly: Bool = false,
        replaysOnly: Bool = false,
        bucket: String? = nil
    ) -> AppleGuideProgramSearchKey {
        AppleGuideProgramSearchKey(
            query: query,
            queryRevision: queryRevision,
            profileId: profileId,
            rules: ParentRules(
                enabled: false, unlocked: false, channels: [], groups: [], lockReplays: false,
                blockAdult: false, maxRating: nil
            ),
            epgRevision: epgRevision,
            catalogRevision: catalogRevision,
            favoriteIds: favoriteIds,
            section: section,
            favoritesOnly: favoritesOnly,
            replaysOnly: replaysOnly,
            bucket: bucket
        )
    }

    private func channel(
        channelId: String = "channel", sourceId: String = "source", streamRef: String, title: String = "News"
    ) -> ChannelEntity {
        ChannelEntity(
            channelId: channelId, sourceId: sourceId, streamRef: streamRef, tvgId: "news", tvgIdLower: "news",
            tvgName: "News", title: title, rawGroup: "General", bucket: "General", visibility: "visible",
            channelNumber: nil, logoUrl: "", callSign: "", network: "", canonicalKey: "", secondaryNetworkKey: "",
            fpsTier: 1, heightPx: 720, hasCatchup: false, catchupType: "", catchupDays: 0, catchupSource: "",
            streamUserAgent: "", streamReferer: "", normBlob: "", paddedBlob: " ", sortOrder: 0,
            drmScheme: "", drmLicenseRef: "",
            tvgShiftMinutes: 0, catchupCorrectionMinutes: 0, streamHeadersRef: "", isAdult: false, catchupDisabled: false
        )
    }

    private func searchResult(channel: ChannelEntity) -> EpgSearchResult {
        EpgSearchResult(
            channel: channel,
            program: EpgProgramEntity(
                id: 1, sourceId: channel.sourceId, tvgIdLower: channel.tvgIdLower, startEpochSec: 10,
                endEpochSec: 20, title: "News at ten", subtitle: "", description: "", category: "",
                isLive: true, isNew: false, iconUrl: "", normBlob: "", isSpecificMatchup: false,
                feedKey: 0, catchupId: "",
                contentRating: "", isPreviouslyShown: false, isPremiere: false, originalAirDate: "",
                isEndTimeInferred: false
            )
        )
    }
}
