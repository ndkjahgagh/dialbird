import XCTest
import DialbirdCore
@testable import Dialbird

final class AppleGuideSearchTests: XCTestCase {
    @MainActor
    func testMultiViewPickerUsesProductionVisibleChannelSearch() {
        let fixture = AppleTestFixtures.makeContainer(prefix: "guide_mv")
        defer { fixture.cleanup() }
        let state = fixture.container.uiState.value
        XCTAssertTrue(AppleModelBuilders.shared.searchVisibleChannels(state: state, query: "", limit: 120).isEmpty)
        XCTAssertTrue(AppleModelBuilders.shared.searchVisibleChannels(state: state, query: "missing", limit: 120).isEmpty)
    }

    @MainActor
    func testPublishedProgramHitsRequireCurrentQueryProfileGuideAndUnhealthyContext() {
        let fixture = AppleTestFixtures.makeContainer(prefix: "guide_key")
        defer { fixture.cleanup() }
        let state = fixture.container.uiState.value
        let matching = searchKey(
            query: "news",
            queryRevision: 1,
            profileId: state.activeProfile.id,
            rules: state.effectiveParentRules,
            epgRevision: state.epgRevision,
            catalogRevision: state.catalogRevision,
            hiddenUnhealthy: state.showUnhealthyFeeds ? [] : state.unhealthyChannelIds
        )

        // Production matchesSearchContext (shared by LiveGuideView.body, handleProgramMatchTap, and currentInspectedChannel).
        XCTAssertTrue(matching.matchesSearchContext(query: "news", queryRevision: 1, state: state))
        XCTAssertFalse(matching.matchesSearchContext(query: "weather", queryRevision: 1, state: state))
        XCTAssertFalse(matching.matchesSearchContext(query: "news", queryRevision: 2, state: state))
        XCTAssertFalse(
            searchKey(
                profileId: "other",
                rules: state.effectiveParentRules,
                epgRevision: state.epgRevision
            ).matchesSearchContext(query: "news", queryRevision: 1, state: state)
        )
        XCTAssertFalse(
            searchKey(
                profileId: state.activeProfile.id,
                rules: ParentRules(
                    enabled: true, unlocked: false, channels: [], groups: [], lockReplays: true,
                    blockAdult: false, maxRating: nil
                ),
                epgRevision: state.epgRevision
            ).matchesSearchContext(query: "news", queryRevision: 1, state: state)
        )
        XCTAssertFalse(
            searchKey(
                profileId: state.activeProfile.id,
                rules: state.effectiveParentRules,
                epgRevision: state.epgRevision + 1
            ).matchesSearchContext(query: "news", queryRevision: 1, state: state)
        )

        // D41: Unhealthy channel filter divergence invalidates search context in all 3 production call sites.
        var hidden = matching
        hidden.hiddenUnhealthy = ["channel"]
        XCTAssertFalse(hidden.matchesSearchContext(query: "news", queryRevision: 1, state: state))
        XCTAssertNotEqual(matching, hidden)
        XCTAssertNotEqual(matching, searchKey(catalogRevision: matching.catalogRevision + 1))
        XCTAssertNotEqual(matching, searchKey(favoriteIds: ["different-channel"]))
        XCTAssertNotEqual(matching, searchKey(favoritesOnly: true))
        XCTAssertNotEqual(matching, searchKey(replaysOnly: true))
        XCTAssertNotEqual(matching, searchKey(bucket: "Sports"))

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
        let fixture = AppleTestFixtures.makeContainer(prefix: "guide_eligible")
        defer { fixture.cleanup() }
        let store = fixture.container.store

        let old = channel(streamRef: "old")
        let current = channel(streamRef: "current")
        let hit = searchResult(channel: old)
        let visibleById = [current.channelId: current]

        store.selectSection(section: .tvGuide)
        store.setTvGuideFavoritesOnly(favOnly: false)
        store.setTvGuideReplaysOnly(replaysOnly: false)
        let rehydrated = LiveGuideView.eligibleProgramResults([hit], state: fixture.container.uiState.value, visibleById: visibleById)
        let result = try XCTUnwrap(rehydrated.first)
        XCTAssertEqual(result.channel.streamRef, "current")
        XCTAssertEqual(result.program.title, hit.program.title)

        // Source mismatch in visibleById rejects stale hit.
        let wrongSource = channel(sourceId: "replacement", streamRef: "current")
        XCTAssertTrue(
            LiveGuideView.eligibleProgramResults(
                [hit], state: fixture.container.uiState.value, visibleById: [wrongSource.channelId: wrongSource]
            ).isEmpty
        )

        // tvGuideFavoritesOnly enforces favorite membership.
        store.setTvGuideFavoritesOnly(favOnly: true)
        XCTAssertTrue(
            LiveGuideView.eligibleProgramResults([hit], state: fixture.container.uiState.value, visibleById: visibleById).isEmpty
        )
        store.setTvGuideFavoritesOnly(favOnly: false)

        // NavSection.favorites enforces favorite membership even when tvGuideFavoritesOnly is false.
        store.selectSection(section: .favorites)
        XCTAssertTrue(
            LiveGuideView.eligibleProgramResults([hit], state: fixture.container.uiState.value, visibleById: visibleById).isEmpty
        )
        XCTAssertTrue(
            LiveGuideView.isChannelEligibleForGuideFilters(
                current, activeSection: .favorites, favoriteChannelIds: [current.channelId],
                tvGuideFavoritesOnly: false, tvGuideReplaysOnly: false, selectedBucket: nil, customGroup: nil
            )
        )

        // Leaving Guide preserves its hidden replays-only filter for the next Guide visit only.
        XCTAssertFalse(current.hasCatchup)
        store.setTvGuideReplaysOnly(replaysOnly: true)
        store.selectSection(section: .tvGuide)
        XCTAssertTrue(
            LiveGuideView.eligibleProgramResults([hit], state: fixture.container.uiState.value, visibleById: visibleById).isEmpty
        )
        store.selectSection(section: .allChannels)
        XCTAssertEqual(
            LiveGuideView.eligibleProgramResults([hit], state: fixture.container.uiState.value, visibleById: visibleById).count,
            1
        )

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
        rules: ParentRules = ParentRules(
            enabled: false, unlocked: false, channels: [], groups: [], lockReplays: false,
            blockAdult: false, maxRating: nil
        ),
        epgRevision: Int64 = 1,
        catalogRevision: Int64 = 1,
        favoriteIds: Set<String> = ["channel"],
        section: String = "TV_GUIDE",
        favoritesOnly: Bool = false,
        replaysOnly: Bool = false,
        bucket: String? = nil,
        hiddenUnhealthy: Set<String> = []
    ) -> AppleGuideProgramSearchKey {
        AppleGuideProgramSearchKey(
            query: query,
            queryRevision: queryRevision,
            profileId: profileId,
            rules: rules,
            epgRevision: epgRevision,
            catalogRevision: catalogRevision,
            favoriteIds: favoriteIds,
            section: section,
            favoritesOnly: favoritesOnly,
            replaysOnly: replaysOnly,
            bucket: bucket,
            hiddenUnhealthy: hiddenUnhealthy
        )
    }

    private func channel(
        channelId: String = "channel", sourceId: String = "source", streamRef: String, title: String = "News"
    ) -> ChannelEntity {
        AppleTestFixtures.makeChannel(
            channelId: channelId,
            sourceId: sourceId,
            streamRef: streamRef,
            tvgId: "news",
            tvgName: "News",
            title: title,
            heightPx: 720
        )
    }

    private func searchResult(channel: ChannelEntity) -> EpgSearchResult {
        EpgSearchResult(
            channel: channel,
            program: AppleTestFixtures.makeProgram(
                id: 1,
                sourceId: channel.sourceId,
                tvgIdLower: channel.tvgIdLower,
                startEpochSec: 10,
                endEpochSec: 20,
                title: "News at ten",
                isLive: true
            )
        )
    }
}
