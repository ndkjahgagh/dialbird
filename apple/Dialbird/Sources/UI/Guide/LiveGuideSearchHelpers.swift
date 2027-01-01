import SwiftUI
import DialbirdCore

/// Pure search, filtering, indexing, and timeline-segment helpers split from `LiveGuideView` (`A-MOD-1`, `A-PERF-2`).
extension LiveGuideView {
    // Match the timeline's ordering on activation without sorting the entire row a second time.
    static func currentGridProgram(in programs: [EpgProgramEntity], at nowSec: Int64) -> EpgProgramEntity? {
        programs.lazy
            .filter { $0.startEpochSec <= nowSec && $0.endEpochSec > nowSec }
            .min { $0.startEpochSec < $1.startEpochSec }
    }

    // The airings with a focusable button and the seconds each covers. One hidden by an overlapping programme has none.
    private static func visibleAirings(
        programs: [EpgProgramEntity],
        windowStart: Int64,
        geometry: GuideTimelineGeometry
    ) -> [(program: EpgProgramEntity, seconds: Range<Int64>)] {
        let windowEnd = windowStart + geometry.windowDurationSeconds
        var airings: [(program: EpgProgramEntity, seconds: Range<Int64>)] = []
        for case let .program(_, program, _) in buildTimelineSegments(
            programs: programs, windowStart: windowStart, windowEnd: windowEnd, geometry: geometry
        ) {
            let start = max(airings.last?.seconds.upperBound ?? windowStart, program.startEpochSec)
            airings.append((program, start..<min(windowEnd, program.endEpochSec)))
        }
        return airings
    }

    static func visibleProgram(
        startSec: Int64,
        programs: [EpgProgramEntity],
        windowStart: Int64,
        geometry: GuideTimelineGeometry
    ) -> EpgProgramEntity? {
        visibleAirings(programs: programs, windowStart: windowStart, geometry: geometry)
            .first { $0.program.startEpochSec == startSec }?.program
    }

    /// Keeps vertical moves in one time column. A sideways move picks a new anchor; a move to another row
    /// is redirected to the airing at the anchor, or stays where it landed when that time is a gap.
    static func anchoredFocus(
        _ key: AppleGuideProgramFocusKey,
        previous: AppleGuideProgramFocusKey?,
        anchorSec: Int64?,
        programs: [EpgProgramEntity],
        windowStart: Int64,
        geometry: GuideTimelineGeometry
    ) -> (anchorSec: Int64?, redirect: AppleGuideProgramFocusKey?) {
        let airings = visibleAirings(programs: programs, windowStart: windowStart, geometry: geometry)
        guard let focused = airings.first(where: { $0.program.startEpochSec == key.programStartEpochSec })?.seconds else {
            return (anchorSec, nil)
        }
        if let anchorSec {
            // The Now window moves on while the guide is open.
            let anchor = max(anchorSec, windowStart)
            if focused.contains(anchor) { return (anchor, nil) }
            if let previous, previous.channelId != key.channelId {
                let target = airings.first { $0.seconds.contains(anchor) }.map {
                    AppleGuideProgramFocusKey(channelId: key.channelId, programStartEpochSec: $0.program.startEpochSec)
                }
                return (anchor, target == key ? nil : target)
            }
        }
        return (focused.lowerBound + (focused.upperBound - focused.lowerBound) / 2, nil)
    }

    static func buildTimelineSegments(
        programs: [EpgProgramEntity],
        windowStart: Int64,
        windowEnd: Int64,
        geometry: GuideTimelineGeometry
    ) -> [AppleGuideTimelineSegment] {
        let sorted = programs.sorted { $0.startEpochSec < $1.startEpochSec }
        var segments: [AppleGuideTimelineSegment] = []
        var cursorSec = windowStart
        var cursorX: CGFloat = 0
        for (idx, prog) in sorted.enumerated() {
            let clampedStart = max(cursorSec, prog.startEpochSec)
            let clampedEnd = min(windowEnd, prog.endEpochSec)
            guard clampedEnd > clampedStart else { continue }
            if clampedStart > cursorSec {
                let startX = geometry.x(for: clampedStart, windowStart: windowStart) - geometry.timelineOriginX
                let gapWidth = max(0, startX - cursorX)
                if gapWidth > 0 {
                    segments.append(.gap(id: "gap-\(cursorSec)-\(clampedStart)-\(idx)", width: gapWidth))
                }
                cursorX = startX
            }
            let endX = geometry.x(for: clampedEnd, windowStart: windowStart) - geometry.timelineOriginX
            let cellWidth = max(0, endX - cursorX)
            if cellWidth > 0 {
                segments.append(.program(id: "prog-\(prog.startEpochSec)-\(prog.endEpochSec)-\(idx)", program: prog, width: cellWidth))
            }
            cursorX = endX
            cursorSec = clampedEnd
        }
        if cursorSec < windowEnd {
            let tailWidth = max(0, geometry.totalGridWidth - cursorX)
            if tailWidth > 0 {
                segments.append(.gap(id: "tail-\(cursorSec)-\(windowEnd)", width: tailWidth))
            }
        }
        return segments
    }

    static func makeListKey(_ st: MainUiState, query: String) -> AppleGuideChannelListKey {
        let ftsIds = (query == st.directorySearchQuery) ? st.ftsSearchChannelIds : nil
        return AppleGuideChannelListKey(
            profileId: st.activeProfile.id,
            catalogRevision: st.catalogRevision,
            channelsCount: Int(st.visibleChannelCount),
            favoriteIds: st.favoriteChannelIds,
            favoriteOrder: st.favoriteOrderIds,
            hiddenUnhealthy: st.showUnhealthyFeeds ? [] : st.unhealthyChannelIds,
            section: st.activeSection.name,
            favoritesOnly: st.tvGuideFavoritesOnly,
            replaysOnly: st.activeSection == .tvGuide && st.tvGuideReplaysOnly,
            bucket: st.selectedBucket,
            query: query.trimmingCharacters(in: .whitespacesAndNewlines),
            ftsIds: ftsIds
        )
    }

    func programSearchKey(_ st: MainUiState, query: String) -> AppleGuideProgramSearchKey {
        AppleGuideProgramSearchKey(
            query: query.trimmingCharacters(in: .whitespacesAndNewlines),
            queryRevision: queryRevision,
            profileId: st.activeProfile.id,
            rules: st.effectiveParentRules,
            epgRevision: st.epgRevision,
            catalogRevision: st.catalogRevision,
            favoriteIds: st.favoriteChannelIds,
            section: st.activeSection.name,
            favoritesOnly: st.tvGuideFavoritesOnly,
            replaysOnly: st.activeSection == .tvGuide && st.tvGuideReplaysOnly,
            bucket: st.selectedBucket,
            hiddenUnhealthy: st.showUnhealthyFeeds ? [] : st.unhealthyChannelIds
        )
    }

    /// Runs the directory filter inside Kotlin (`A-PERF-2`) so Swift never bridges `channelPrefs` or non-matching rows.
    nonisolated static func computeFilteredChannels(_ st: MainUiState, query: String, ftsIds: Set<String>?) -> [ChannelEntity] {
        guard !Task.isCancelled else { return [] }
        return AppleModelBuilders.shared.filteredVisibleChannels(state: st, query: query, ftsIds: ftsIds)
    }

    static func resolveVisibleChannelsById(
        wantedIds: Set<String>,
        state st: MainUiState,
        cachedChannels: [ChannelEntity],
        cachedChannelIndex: [String: Int],
        cacheCoversAllVisible: Bool
    ) -> [String: ChannelEntity] {
        guard !wantedIds.isEmpty else { return [:] }
        var visibleById: [String: ChannelEntity] = [:]
        visibleById.reserveCapacity(wantedIds.count)
        var missing = Set<String>()
        for id in wantedIds {
            if !st.showUnhealthyFeeds && st.unhealthyChannelIds.contains(id) { continue }
            if let pos = cachedChannelIndex[id], cachedChannels.indices.contains(pos) {
                visibleById[id] = cachedChannels[pos]
            } else if !cacheCoversAllVisible {
                missing.insert(id)
            }
        }
        guard !missing.isEmpty else { return visibleById }
        // A-PERF-2: Resolve missing IDs inside Kotlin without bridging 40k visibleChannels to Swift.
        let resolved = AppleModelBuilders.shared.visibleChannelsByIds(state: st, ids: missing)
        for (id, ch) in resolved {
            visibleById[id] = ch
        }
        return visibleById
    }

    static func eligibleLiveNowResults(_ rawResults: [LiveNowSearchHit], state st: MainUiState) -> [LiveNowSearchHit] {
        guard !rawResults.isEmpty else { return [] }
        let wantedIds = Set(rawResults.map { $0.channel.channelId })
        let visibleById = resolveVisibleChannelsById(
            wantedIds: wantedIds,
            state: st,
            cachedChannels: [],
            cachedChannelIndex: [:],
            cacheCoversAllVisible: false
        )
        return eligibleLiveNowResults(rawResults, state: st, visibleById: visibleById)
    }

    static func eligibleLiveNowResults(
        _ rawResults: [LiveNowSearchHit],
        state st: MainUiState,
        visibleById: [String: ChannelEntity]
    ) -> [LiveNowSearchHit] {
        guard !rawResults.isEmpty else { return [] }
        let favs: Set<String> = (st.activeSection == .favorites || st.tvGuideFavoritesOnly) ? st.favoriteChannelIds : []
        return rawResults.compactMap { hit in
            guard let ch = visibleById[hit.channel.channelId],
                  ch.sourceId == hit.channel.sourceId,
                  isChannelEligibleForGuideFilters(
                      ch,
                      activeSection: st.activeSection,
                      favoriteChannelIds: favs,
                      tvGuideFavoritesOnly: st.tvGuideFavoritesOnly,
                      tvGuideReplaysOnly: st.activeSection == .tvGuide && st.tvGuideReplaysOnly,
                      selectedBucket: st.selectedBucket,
                      customGroup: st.selectedBucket != nil ? AppleModelBuilders.shared.channelPref(state: st, channelId: ch.channelId)?.customGroup : nil
                  ) else {
                return nil
            }
            return LiveNowSearchHit(
                channel: ch,
                program: hit.program,
                matchKind: hit.matchKind,
                verifiedGameLabel: hit.verifiedGameLabel,
                isVerifiedLiveGame: hit.isVerifiedLiveGame
            )
        }
    }

    static func eligibleProgramResults(_ rawResults: [EpgSearchResult], state st: MainUiState) -> [EpgSearchResult] {
        guard !rawResults.isEmpty else { return [] }
        let wantedIds = Set(rawResults.map { $0.channel.channelId })
        let visibleById = resolveVisibleChannelsById(
            wantedIds: wantedIds,
            state: st,
            cachedChannels: [],
            cachedChannelIndex: [:],
            cacheCoversAllVisible: false
        )
        return eligibleProgramResults(rawResults, state: st, visibleById: visibleById)
    }

    static func eligibleProgramResults(
        _ rawResults: [EpgSearchResult],
        state st: MainUiState,
        visibleById: [String: ChannelEntity]
    ) -> [EpgSearchResult] {
        guard !rawResults.isEmpty else { return [] }
        let favs: Set<String> = (st.activeSection == .favorites || st.tvGuideFavoritesOnly) ? st.favoriteChannelIds : []
        return rawResults.compactMap { hit in
            guard let ch = visibleById[hit.channel.channelId],
                  ch.sourceId == hit.channel.sourceId,
                  ch.tvgIdLower == hit.channel.tvgIdLower,
                  isChannelEligibleForGuideFilters(
                      ch,
                      activeSection: st.activeSection,
                      favoriteChannelIds: favs,
                      tvGuideFavoritesOnly: st.tvGuideFavoritesOnly,
                      tvGuideReplaysOnly: st.activeSection == .tvGuide && st.tvGuideReplaysOnly,
                      selectedBucket: st.selectedBucket,
                      customGroup: st.selectedBucket != nil ? AppleModelBuilders.shared.channelPref(state: st, channelId: ch.channelId)?.customGroup : nil
                  ) else { return nil }
            return EpgSearchResult(channel: ch, program: hit.program)
        }
    }

    static func eligibleProgramResults(
        _ rawResults: [EpgSearchResult],
        visibleChannels: [ChannelEntity],
        activeSection: NavSection,
        favoriteChannelIds: Set<String>,
        tvGuideFavoritesOnly: Bool,
        tvGuideReplaysOnly: Bool,
        selectedBucket: String?,
        channelPrefs: [String: ChannelPrefEntity]
    ) -> [EpgSearchResult] {
        guard !rawResults.isEmpty else { return [] }
        let wantedIds = Set(rawResults.map { $0.channel.channelId })
        var visibleById: [String: ChannelEntity] = [:]
        visibleById.reserveCapacity(wantedIds.count)
        for ch in visibleChannels {
            if wantedIds.contains(ch.channelId), visibleById[ch.channelId] == nil {
                visibleById[ch.channelId] = ch
                if visibleById.count == wantedIds.count { break }
            }
        }
        let favs: Set<String> = (activeSection == .favorites || tvGuideFavoritesOnly) ? favoriteChannelIds : []
        let prefs: [String: ChannelPrefEntity] = selectedBucket != nil ? channelPrefs : [:]
        return rawResults.compactMap { hit in
            guard let ch = visibleById[hit.channel.channelId],
                  ch.sourceId == hit.channel.sourceId,
                  ch.tvgIdLower == hit.channel.tvgIdLower,
                  isChannelEligibleForGuideFilters(
                      ch,
                      activeSection: activeSection,
                      favoriteChannelIds: favs,
                      tvGuideFavoritesOnly: tvGuideFavoritesOnly,
                      tvGuideReplaysOnly: tvGuideReplaysOnly,
                      selectedBucket: selectedBucket,
                      channelPrefs: prefs
                  ) else { return nil }
            return EpgSearchResult(channel: ch, program: hit.program)
        }
    }

    static func isChannelEligibleForGuideFilters(
        _ ch: ChannelEntity,
        activeSection: NavSection,
        favoriteChannelIds: Set<String>,
        tvGuideFavoritesOnly: Bool,
        tvGuideReplaysOnly: Bool,
        selectedBucket: String?,
        channelPrefs: [String: ChannelPrefEntity]
    ) -> Bool {
        isChannelEligibleForGuideFilters(
            ch,
            activeSection: activeSection,
            favoriteChannelIds: favoriteChannelIds,
            tvGuideFavoritesOnly: tvGuideFavoritesOnly,
            tvGuideReplaysOnly: tvGuideReplaysOnly,
            selectedBucket: selectedBucket,
            customGroup: selectedBucket != nil ? channelPrefs[ch.channelId]?.customGroup : nil
        )
    }

    private static func isChannelEligibleForGuideFilters(
        _ ch: ChannelEntity,
        activeSection: NavSection,
        favoriteChannelIds: Set<String>,
        tvGuideFavoritesOnly: Bool,
        tvGuideReplaysOnly: Bool,
        selectedBucket: String?,
        customGroup: String?
    ) -> Bool {
        if (activeSection == .favorites || tvGuideFavoritesOnly) && !favoriteChannelIds.contains(ch.channelId) {
            return false
        }
        if activeSection == .tvGuide && tvGuideReplaysOnly && !ch.hasCatchup {
            return false
        }
        if let bucket = selectedBucket {
            let effectiveGroup: String
            if let customGroup, !customGroup.isEmpty {
                effectiveGroup = customGroup
            } else {
                effectiveGroup = ch.bucket
            }
            if effectiveGroup != bucket {
                return false
            }
        }
        return true
    }

    static func resolveInspectedChannel(
        inspectedChannel: ChannelEntity?,
        inspectedProgram: EpgProgramEntity?,
        displayed: [ChannelEntity],
        eligiblePrograms: [EpgSearchResult],
        query: String,
        index: [String: Int]? = nil
    ) -> ChannelEntity? {
        guard let inspectedChannel else { return nil }
        // M17: For an EPG programme selection whose station name doesn't match the query, resolve
        // against current eligibleProgramResults so the inspector never blanks or picks an unrelated channel.
        if let prog = inspectedProgram {
            if let matched = eligiblePrograms.first(where: {
                $0.channel.channelId == inspectedChannel.channelId &&
                    $0.channel.sourceId == inspectedChannel.sourceId &&
                    $0.program == prog
            }) {
                return matched.channel
            }
            if !query.isEmpty {
                return nil
            }
        }
        if let index {
            guard let position = index[inspectedChannel.channelId] else { return nil }
            if displayed.indices.contains(position) {
                let candidate = displayed[position]
                if candidate.channelId == inspectedChannel.channelId && candidate.sourceId == inspectedChannel.sourceId {
                    return candidate
                }
            }
        }
        // The index keeps the first row for an ID; another source can own a later one.
        return displayed.first {
            $0.channelId == inspectedChannel.channelId && $0.sourceId == inspectedChannel.sourceId
        }
    }

    /// First row wins, like a scan from the top of the list.
    nonisolated static func channelIndex(_ channels: [ChannelEntity]) -> [String: Int] {
        Dictionary(
            channels.enumerated().map { ($0.element.channelId, $0.offset) },
            uniquingKeysWith: { first, _ in first }
        )
    }

    func cachedChannel(_ channelId: String) -> ChannelEntity? {
        guard let position = cachedChannelIndex[channelId], cachedChannels.indices.contains(position) else { return nil }
        return cachedChannels[position]
    }

    func currentInspectedChannel(
        state: MainUiState,
        displayed: [ChannelEntity],
        eligiblePrograms: [EpgSearchResult],
        query: String
    ) -> ChannelEntity? {
        if let inspectedSearchKey,
           (inspectedSearchKey.query != query ||
               inspectedSearchKey.queryRevision != queryRevision ||
               inspectedSearchKey.profileId != state.activeProfile.id ||
               inspectedSearchKey.rules != state.effectiveParentRules ||
               inspectedSearchKey.epgRevision != state.epgRevision) {
            return nil
        }
        // Selecting a different airing inside a search result's inspector does
        // not require the new airing's title to match the station search.
        if inspectedSearchKey == nil, !query.isEmpty, let channel = inspectedChannel, let program = inspectedProgram,
           let result = eligiblePrograms.first(where: {
               $0.channel.channelId == channel.channelId && $0.channel.sourceId == channel.sourceId &&
                   $0.channel.tvgIdLower == channel.tvgIdLower
           }),
           AppleModelBuilders.shared.programsInWindowForChannel(
               state: state,
               channelId: channel.channelId,
               windowStartSec: program.startEpochSec,
               windowEndSec: max(program.startEpochSec + 1, program.endEpochSec)
           ).contains(program) {
            return result.channel
        }
        return Self.resolveInspectedChannel(
            inspectedChannel: inspectedChannel,
            inspectedProgram: inspectedProgram,
            displayed: displayed,
            eligiblePrograms: eligiblePrograms,
            query: inspectedSearchKey == nil ? "" : query,
            index: cachedChannelIndex
        )
    }
}
