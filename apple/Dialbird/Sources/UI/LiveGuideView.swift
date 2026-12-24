import SwiftUI
import DialbirdCore

struct AppleGuideChannelFilters: Equatable {
    let channels: [ChannelEntity]
    let prefs: [String: ChannelPrefEntity]
    let favoriteIds: Set<String>
    let section: String
    let favoritesOnly: Bool
    let replaysOnly: Bool
    let bucket: String?
}

struct AppleGuideProgramSearchKey: Equatable {
    let query: String
    let queryRevision: UInt64
    let profileId: String
    let rules: ParentRules
    let epgRevision: Int64
    let filters: AppleGuideChannelFilters
}

struct AppleGuideProgramSearchSnapshot {
    let key: AppleGuideProgramSearchKey
    let hits: [EpgSearchResult]
    let liveNowHits: [LiveNowSearchHit]

    init(key: AppleGuideProgramSearchKey, hits: [EpgSearchResult], liveNowHits: [LiveNowSearchHit] = []) {
        self.key = key
        self.hits = hits
        self.liveNowHits = liveNowHits
    }

    func results(for currentKey: AppleGuideProgramSearchKey) -> [EpgSearchResult] {
        key == currentKey ? hits : []
    }
}

private struct AppleGuideChannelListKey: Equatable {
    let profileId: String
    let catalogRevision: Int64
    let channelsCount: Int
    let favoriteIds: Set<String>
    let section: String
    let favoritesOnly: Bool
    let replaysOnly: Bool
    let bucket: String?
    let query: String
    let ftsIds: Set<String>?
}

private struct AppleGuideProgramSearchTaskKey: Equatable {
    let query: String
    let queryRevision: UInt64
    let savedSearchName: String?
    let savedSearchQuery: String?
    let savedSearchCategory: String?
    let savedSearchTime: GuideSearchTime?
    let savedSearchExcludeRecorded: Bool
    let profileId: String
    let rulesRestricted: Bool
    let rulesLockReplays: Bool
    let epgRevision: Int64
    let listKey: String
}

struct GuideTimelineGeometry: Equatable {
    let channelColumnWidth: CGFloat
    let columnGap: CGFloat
    let slotSeconds: Int64
    let slotCount: Int
    let slotWidth: CGFloat

    init(
        channelColumnWidth: CGFloat = 210,
        columnGap: CGFloat = 4,
        slotSeconds: Int64 = 1800,
        slotCount: Int = 6,
        slotWidth: CGFloat = 170
    ) {
        self.channelColumnWidth = max(0, channelColumnWidth)
        self.columnGap = max(0, columnGap)
        self.slotSeconds = max(1, slotSeconds)
        self.slotCount = max(1, slotCount)
        self.slotWidth = max(1, slotWidth)
    }

    var timelineOriginX: CGFloat {
        channelColumnWidth + columnGap
    }

    var totalGridWidth: CGFloat {
        slotWidth * CGFloat(slotCount)
    }

    var totalRowWidth: CGFloat {
        timelineOriginX + totalGridWidth
    }

    var windowDurationSeconds: Int64 {
        slotSeconds * Int64(slotCount)
    }

    func windowStart(nowSec: Int64, offsetSteps: Int) -> Int64 {
        (nowSec / slotSeconds + Int64(offsetSteps)) * slotSeconds
    }

    func offsetSteps(to epochSec: Int64, nowSec: Int64) -> Int {
        Int(max(-336, min(336, epochSec / slotSeconds - nowSec / slotSeconds)))
    }

    func offsetX(for epochSec: Int64, windowStart: Int64) -> CGFloat {
        CGFloat(epochSec - windowStart) / CGFloat(slotSeconds) * slotWidth
    }

    func x(for epochSec: Int64, windowStart: Int64) -> CGFloat {
        timelineOriginX + offsetX(for: epochSec, windowStart: windowStart)
    }

    func slotHeaderX(slotIndex: Int) -> CGFloat {
        timelineOriginX + CGFloat(slotIndex) * slotWidth
    }

    func clampedOffsetX(for epochSec: Int64, windowStart: Int64) -> CGFloat? {
        let windowEnd = windowStart + windowDurationSeconds
        guard epochSec >= windowStart && epochSec <= windowEnd else { return nil }
        return offsetX(for: epochSec, windowStart: windowStart)
    }
}

struct AppleGuideProgramFocusKey: Hashable {
    static let emptyRow = Int64.min
    let channelId: String
    let programStartEpochSec: Int64
}

/// The player replaces the guide in HybridRootView. Resolve its return target
/// against the new filtered rows, never the previous SwiftUI view's indices.
struct AppleGuideReplayReturn: Equatable {
    let profileId: String
    let sequence: Int32
    let target: AppleGuideProgramFocusKey

    func offsetSteps(nowSec: Int64, geometry: GuideTimelineGeometry) -> Int {
        geometry.offsetSteps(to: target.programStartEpochSec, nowSec: nowSec)
    }

    enum Destination: Equatable {
        case waiting
        case unavailable
        case row(Int)
    }

    func destination(rows: [ChannelEntity], filterReady: Bool, catalogReady: Bool) -> Destination {
        guard filterReady else { return .waiting }
        if let index = rows.firstIndex(where: { $0.channelId == target.channelId }) {
            return .row(index)
        }
        return catalogReady ? .unavailable : .waiting
    }
}

struct AppleGuideWindowLoad: Equatable {
    static let pageSize = 32
    let key: String
    let listRevision: UInt64
    let anchorChunk: Int
    let replay: AppleGuideReplayReturn?

    // Cover the entire anchor page and both neighbours, even on a cold replay return.
    func rowRange(count: Int) -> Range<Int> {
        let anchor = min(max(0, count - 1), anchorChunk * Self.pageSize)
        let start = max(0, anchor - Self.pageSize)
        return start..<min(count, start + 3 * Self.pageSize)
    }

    func canRestore(channelId: String, completed: AppleGuideWindowLoad?) -> Bool {
        replay?.target.channelId == channelId && completed == self
    }
}

/// The video decoder chosen for one channel. Nil follows the global setting.
enum ChannelDecoderChoice {
    static func resolve(_ stored: String?) -> VideoDecoderMode? {
        switch stored?.trimmingCharacters(in: .whitespacesAndNewlines).uppercased() {
        case "HARDWARE": return .hardware
        case "SOFTWARE": return .software
        default: return nil
        }
    }
}

struct AppleGuideProgramActionEligibility: Equatable {
    enum PrimaryAction: Equatable {
        case playCatchup
        case scheduleRecording
        case watchLive
    }

    let isLive: Bool
    let isFuture: Bool
    let isPastCatchupEligible: Bool
    let canRecord: Bool
    let canSetReminder: Bool
    let canPlayCatchup: Bool
    let primaryAction: PrimaryAction

    static func evaluate(
        channelHasCatchup: Bool,
        isCatchupAvailableForProgram: Bool,
        programStartEpochSec: Int64?,
        programEndEpochSec: Int64?,
        nowSec: Int64,
        dvrAvailable: Bool,
        isMutationRestricted: Bool,
        replaysLocked: Bool
    ) -> AppleGuideProgramActionEligibility {
        guard let start = programStartEpochSec, let end = programEndEpochSec, end > start else {
            return AppleGuideProgramActionEligibility(
                isLive: false,
                isFuture: false,
                isPastCatchupEligible: false,
                canRecord: false,
                canSetReminder: false,
                canPlayCatchup: false,
                primaryAction: .watchLive
            )
        }
        let isLive = start <= nowSec && nowSec < end
        let isFuture = start > nowSec
        let isEnded = end <= nowSec
        let canRecord = dvrAvailable && !isMutationRestricted && end > nowSec
        let canSetReminder = isFuture && !isMutationRestricted
        let isPastCatchupEligible = isEnded && channelHasCatchup && isCatchupAvailableForProgram
        let canPlayCatchup = isPastCatchupEligible && !replaysLocked
        let primaryAction: PrimaryAction
        if canPlayCatchup {
            primaryAction = .playCatchup
        } else if isFuture && canRecord {
            primaryAction = .scheduleRecording
        } else {
            primaryAction = .watchLive
        }
        return AppleGuideProgramActionEligibility(
            isLive: isLive,
            isFuture: isFuture,
            isPastCatchupEligible: isPastCatchupEligible,
            canRecord: canRecord,
            canSetReminder: canSetReminder,
            canPlayCatchup: canPlayCatchup,
            primaryAction: primaryAction
        )
    }

    static func evaluate(
        channel: ChannelEntity,
        program: EpgProgramEntity?,
        nowSec: Int64,
        dvrAvailable: Bool,
        isMutationRestricted: Bool,
        replaysLocked: Bool
    ) -> AppleGuideProgramActionEligibility {
        let catchupOk: Bool
        if let program {
            catchupOk = StreamUrlResolver.shared.isCatchupAvailable(channel: channel, program: program, nowSec: nowSec)
        } else {
            catchupOk = false
        }
        return evaluate(
            channelHasCatchup: channel.hasCatchup,
            isCatchupAvailableForProgram: catchupOk,
            programStartEpochSec: program?.startEpochSec,
            programEndEpochSec: program?.endEpochSec,
            nowSec: nowSec,
            dvrAvailable: dvrAvailable,
            isMutationRestricted: isMutationRestricted,
            replaysLocked: replaysLocked
        )
    }
}

enum AppleGuideTimelineSegment: Identifiable {
    case gap(id: String, width: CGFloat)
    case program(id: String, program: EpgProgramEntity, width: CGFloat)

    var id: String {
        switch self {
        case .gap(let id, _): return id
        case .program(let id, _, _): return id
        }
    }

    var width: CGFloat {
        switch self {
        case .gap(_, let w): return w
        case .program(_, _, let w): return w
        }
    }
}

private struct ApplePreviewDwellKey: Equatable {
    let targetChannelId: String?
    let autoPreviewEnabled: Bool
    let previewEnabled: Bool
    let singlePlayerOpen: Bool
    let castBusy: Bool
}

private struct IndexedGuideRows: RandomAccessCollection {
    let channels: [ChannelEntity]
    var startIndex: Int { channels.startIndex }
    var endIndex: Int { channels.endIndex }
    subscript(index: Int) -> (index: Int, channel: ChannelEntity) { (index, channels[index]) }
}

struct GroupingPeerRequest: Equatable {
    let id: String
    let query: String
    let revision: Int64
    let grouping: ChannelGrouping
    let profileId: String

    init(_ primary: ChannelEntity, _ query: String, _ state: MainUiState) {
        id = primary.channelId
        self.query = query
        revision = state.catalogRevision
        grouping = state.channelGrouping
        profileId = state.activeProfile.id
    }

    static func results(_ primary: ChannelEntity, _ query: String, _ state: MainUiState) async
        -> [(peer: ChannelEntity, choice: AppleChannelGroupingChoice)] {
        guard let peers = try? await ApplePlaybackState.shared.groupingPeers(state: state, primary: primary, query: query),
              !Task.isCancelled else { return [] }
        return peers.map { peer in
            let split = !primary.canonicalKey.isEmpty && primary.canonicalKey == peer.canonicalKey
            let choice: AppleChannelGroupingChoice = split
                ? .split(primaryId: primary.channelId, peerId: peer.channelId)
                : .merge(primaryId: primary.channelId, peerId: peer.channelId)
            return (peer, choice)
        }
    }
}

struct LiveGuideView: View {
    @State private var paneWidth: CGFloat = 0
    @State private var recordingPending = false
    @State private var recordingResult: String?
    @State private var peers: [(peer: ChannelEntity, choice: AppleChannelGroupingChoice)] = []

    private func programs(_ state: MainUiState, _ id: String) -> [EpgProgramEntity] {
        AppleModelBuilders.shared.programsForChannels(state: state, ids: [id])[id] ?? []
    }

    @Environment(AppModel.self) private var model
    @Environment(\.dialbirdTheme) private var theme
    @Environment(\.horizontalSizeClass) private var hSizeClass

    @State private var inspectedChannel: ChannelEntity?
    @State private var inspectedProgram: EpgProgramEntity?
    @State private var pendingQuery: String?
    @State private var queryRevision: UInt64 = 0
    @State private var activeSavedSearch: SavedGuideSearch?
    @State private var windowPrograms: [String: [EpgProgramEntity]] = [:]
    @State private var loadedGridWindowKey: String = ""
    @State private var gridAnchorIndex: Int = 0
    @State private var readyReplayWindow: AppleGuideWindowLoad?
    @State private var showSavedSearchesSheet = false
    @State private var showProviderHealthSheet = false
    @State private var showGroupsSheet = false
    @State private var showHiddenChannelsSheet = false
    @State private var programSearchSnapshot: AppleGuideProgramSearchSnapshot?
    @State private var inspectedSearchKey: AppleGuideProgramSearchKey?
    @State private var showChannelOptions = false
    @State private var showCompactInspector = false
    @State private var showKeypadSheet = false
    @State private var keypadDigits = ""
    @State private var translucentOverlay = false
    @State private var customTitleInput = ""
    @State private var customGroupInput = ""
    @State private var groupingExpanded = false
    @State private var groupingSearchQuery = ""
    @State private var pendingGroupingChoice: AppleChannelGroupingChoice?
    @State private var pendingGroupingReset = false
    @State private var focusAnchorSec: Int64?
    @State private var cachedChannels: [ChannelEntity] = []
    @State private var cachedChannelIndex: [String: Int] = [:]
    @State private var channelListRevision: UInt64 = 0
    @State private var hasComputedChannels = false
    @State private var lastFilterKey: AppleGuideChannelListKey?
    @State private var manuallyStoppedPreviewId: String?
    @State private var lastFocusRestoreKey: AppleGuideProgramFocusKey?
    @State private var lastChannelFocusRestoreId: String?
    @State private var focusRestoreTask: Task<Void, Never>?
    @FocusState private var focusedChannelId: String?
    @FocusState private var focusedProgramKey: AppleGuideProgramFocusKey?
    @FocusState private var isSearchFieldFocused: Bool

    private var isInspectorSplit: Bool {
        #if os(tvOS)
        return true
        #else
        return hSizeClass == .regular && paneWidth >= 980
        #endif
    }

    var body: some View {
        let st = model.uiState
        let query = pendingQuery ?? st.directorySearchQuery
        let filterKey = Self.makeListKey(st, query: query)
        let favoriteScope = st.activeSection == .favorites || st.tvGuideFavoritesOnly
            ? "fav:\(st.favoriteChannelIds.sorted().joined(separator: ","))" : "all"
        let searchScopeKey = "\(st.activeSection.name)|\(favoriteScope)|\(st.selectedBucket ?? "")|\(st.tvGuideReplaysOnly)|\(st.catalogRevision)"
        let searchTaskKey = AppleGuideProgramSearchTaskKey(
            query: query.trimmingCharacters(in: .whitespacesAndNewlines),
            queryRevision: queryRevision,
            savedSearchName: activeSavedSearch?.name,
            savedSearchQuery: activeSavedSearch?.query,
            savedSearchCategory: activeSavedSearch?.category,
            savedSearchTime: activeSavedSearch?.time,
            savedSearchExcludeRecorded: activeSavedSearch?.excludeRecorded ?? false,
            profileId: st.activeProfile.id,
            rulesRestricted: st.effectiveParentRules.restricted,
            rulesLockReplays: st.effectiveParentRules.lockReplays,
            epgRevision: st.epgRevision,
            listKey: searchScopeKey
        )
        let displayed = cachedChannels
        let activeSearchSnap: AppleGuideProgramSearchSnapshot? = {
            guard let snap = programSearchSnapshot,
                  snap.key.query == searchTaskKey.query,
                  snap.key.queryRevision == searchTaskKey.queryRevision,
                  snap.key.profileId == st.activeProfile.id,
                  snap.key.rules == st.effectiveParentRules,
                  snap.key.epgRevision == st.epgRevision else {
                return nil
            }
            return snap
        }()
        // SWF-04: Share one lookup table across program + live-now results and reuse cachedChannelIndex first.
        let searchVisibleById: [String: ChannelEntity] = {
            guard let snap = activeSearchSnap, (!snap.hits.isEmpty || !snap.liveNowHits.isEmpty) else {
                return [:]
            }
            var wanted = Set<String>()
            for hit in snap.hits { wanted.insert(hit.channel.channelId) }
            for hit in snap.liveNowHits { wanted.insert(hit.channel.channelId) }
            return Self.resolveVisibleChannelsById(
                wantedIds: wanted,
                state: st,
                cachedChannels: cachedChannels,
                cachedChannelIndex: cachedChannelIndex,
                cacheCoversAllVisible: searchTaskKey.query.isEmpty && lastFilterKey == filterKey
            )
        }()
        let eligiblePrograms: [EpgSearchResult] = {
            guard let snap = activeSearchSnap else { return [] }
            return Self.eligibleProgramResults(snap.hits, state: st, visibleById: searchVisibleById)
        }()
        let eligibleLiveNow: [LiveNowSearchHit] = {
            guard let snap = activeSearchSnap else { return [] }
            return Self.eligibleLiveNowResults(snap.liveNowHits, state: st, visibleById: searchVisibleById)
        }()
        let currentInspection = currentInspectedChannel(
            state: st,
            displayed: displayed,
            eligiblePrograms: eligiblePrograms,
            query: searchTaskKey.query
        )
        let selectedChannel = currentInspection ?? displayed.first
        let canShowPreview = canShowInlinePreview(for: st)
        let dwellTargetId: String? = (
            canShowPreview &&
            st.autoPreviewInGuide &&
            !st.singlePlayer.isSinglePlayerOpen &&
            !showCompactInspector &&
            !showChannelOptions &&
            !showKeypadSheet &&
            !showSavedSearchesSheet &&
            !showProviderHealthSheet
        ) ? focusedChannelId.flatMap({ $0 != manuallyStoppedPreviewId ? $0 : nil }) : nil
        let dwellKey = ApplePreviewDwellKey(
            targetChannelId: dwellTargetId,
            autoPreviewEnabled: st.autoPreviewInGuide,
            previewEnabled: canShowPreview,
            singlePlayerOpen: st.singlePlayer.isSinglePlayerOpen,
            castBusy: st.cast.isConnectingOrConnected
        )

        VStack(spacing: 0) {
            guideToolbar(st, query: query, displayedCount: displayed.count)

            if st.guideHealth.shouldShowBanner {
                guideHealthBanner(st.guideHealth)
            }

            if !st.upcomingFollowedMatches.isEmpty {
                followedMatchesStrip(st)
            }

            if !isInspectorSplit,
               canShowPreview,
               ((st.autoPreviewInGuide && (st.isTvDevice || focusedChannelId != nil) && focusedChannelId != manuallyStoppedPreviewId) || st.guidePreviewChannelId != nil),
               !displayed.isEmpty,
               !showCompactInspector,
               !showChannelOptions,
               !showKeypadSheet,
               let compactPreviewCh = st.guidePreviewChannelId.flatMap({ pid in cachedChannel(pid) }) ?? selectedChannel ?? displayed.first {
                compactChannelListPreviewBar(channel: compactPreviewCh, state: st)
            }

            if isInspectorSplit {
                HStack(spacing: 0) {
                    if st.tvGuideGridMode && st.activeSection == .tvGuide {
                        epgTimeGridPane(displayed, liveNowMatches: eligibleLiveNow, programMatches: eligiblePrograms, state: st, selectedId: selectedChannel?.channelId)
                            .frame(maxWidth: .infinity, maxHeight: .infinity)
                    } else {
                        channelListPane(displayed, liveNowMatches: eligibleLiveNow, programMatches: eligiblePrograms, state: st, selectedId: selectedChannel?.channelId)
                            .frame(maxWidth: .infinity, maxHeight: .infinity)
                    }

                    if let ch = selectedChannel {
                        Divider().overlay(theme.cardDivider)
                        inspectorPane(channel: ch, state: st, selectedProgram: currentInspection == nil ? nil : inspectedProgram)
                            .frame(width: 340)
                            .background(translucentOverlay ? theme.drawer.opacity(0.76) : theme.drawer)
                    }
                }
            } else {
                channelListPane(displayed, liveNowMatches: eligibleLiveNow, programMatches: eligiblePrograms, state: st, selectedId: selectedChannel?.channelId)
            }
        }
        .background {
            GeometryReader { bounds in
                Color.clear.onChange(of: bounds.size.width, initial: true) { _, width in paneWidth = width }
            }
        }
        .onChange(of: focusedChannelId) { previous, fid in
            if let fid, fid != manuallyStoppedPreviewId {
                manuallyStoppedPreviewId = nil
            }
            let curSt = model.uiState
            guard let fid,
                  let ch = cachedChannel(fid) else {
                return
            }
            if previous != nil, let request = replayReturn(curSt), fid != request.target.channelId {
                cancelReplayReturn()
            }
            focusRestoreTask?.cancel()
            lastChannelFocusRestoreId = fid
            lastFocusRestoreKey = nil
            if curSt.isTvDevice || (curSt.previewInGuide && curSt.autoPreviewInGuide) {
                let nowSec = Int64(Date().timeIntervalSince1970)
                let curProg = (programs(curSt, ch.channelId)).first { $0.startEpochSec <= nowSec && $0.endEpochSec > nowSec }
                inspectedSearchKey = nil
                inspectedChannel = ch
                inspectedProgram = curProg
            }
        }
        .onChange(of: focusedProgramKey) { previous, pKey in
            guard let pKey else { return }
            if previous != nil, let request = replayReturn(model.uiState), request.target != pKey {
                cancelReplayReturn()
            }
            focusRestoreTask?.cancel()
            // The empty-row button only carries the anchor to the next row.
            guard pKey.programStartEpochSec != AppleGuideProgramFocusKey.emptyRow else { return }
            if model.uiState.isTvDevice {
                let geometry = GuideTimelineGeometry()
                let nowSec = Int64(Date().timeIntervalSince1970)
                let move = Self.anchoredFocus(
                    // Focus set by a restore is a new starting point, not a move from another row.
                    pKey, previous: pKey == lastFocusRestoreKey ? nil : previous, anchorSec: focusAnchorSec,
                    programs: windowPrograms[pKey.channelId] ?? programs(model.uiState, pKey.channelId),
                    windowStart: geometry.windowStart(nowSec: nowSec, offsetSteps: gridOffset(nowSec: nowSec, geometry: geometry)),
                    geometry: geometry
                )
                focusAnchorSec = move.anchorSec
                if let redirect = move.redirect {
                    focusedProgramKey = redirect
                    return
                }
            }
            lastFocusRestoreKey = pKey
            lastChannelFocusRestoreId = pKey.channelId
            if pKey.channelId != manuallyStoppedPreviewId {
                manuallyStoppedPreviewId = nil
            }
            let curSt = model.uiState
            guard let ch = cachedChannel(pKey.channelId) else { return }
            let progList = windowPrograms[pKey.channelId] ?? programs(curSt, pKey.channelId)
            if let prog = progList.first(where: { $0.startEpochSec == pKey.programStartEpochSec }) {
                inspectedSearchKey = nil
                inspectedChannel = ch
                inspectedProgram = prog
            }
        }
        .onChange(of: isSearchFieldFocused) { _, editing in
            if editing { cancelReplayReturn() }
        }
        .task(id: dwellKey) {
            guard let targetId = dwellKey.targetChannelId,
                  dwellKey.previewEnabled,
                  dwellKey.autoPreviewEnabled,
                  !dwellKey.singlePlayerOpen,
                  !dwellKey.castBusy,
                  targetId != manuallyStoppedPreviewId,
                  targetId != model.uiState.guidePreviewChannelId,
                  let ch = cachedChannel(targetId) else {
                return
            }
            do {
                try await Task.sleep(nanoseconds: 750_000_000)
            } catch {
                return
            }
            guard !Task.isCancelled else { return }
            let cur = model.uiState
            guard canShowInlinePreview(for: cur),
                  cur.autoPreviewInGuide,
                  !cur.singlePlayer.isSinglePlayerOpen,
                  !showCompactInspector,
                  !showChannelOptions,
                  !showKeypadSheet,
                  !showSavedSearchesSheet,
                  !showProviderHealthSheet,
                  focusedChannelId == ch.channelId,
                  manuallyStoppedPreviewId != ch.channelId,
                  cur.guidePreviewChannelId != ch.channelId else {
                return
            }
            let nowSec = Int64(Date().timeIntervalSince1970)
            inspectedSearchKey = nil
            inspectedChannel = ch
            inspectedProgram = (programs(cur, ch.channelId)).first { $0.startEpochSec <= nowSec && $0.endEpochSec > nowSec }
            model.store.previewChannelInGuide(channel: ch)
        }
        .task(id: st.guidePreviewChannelId.map { "\($0)|\(canShowPreview)|\(displayed.count)|\(filterKey.query)|\(st.activeSection.name)|\(st.tvGuideFavoritesOnly)|\(st.tvGuideReplaysOnly)|\(st.selectedBucket ?? "")" }) {
            if let prevId = model.uiState.guidePreviewChannelId,
               (!canShowPreview || cachedChannel(prevId) == nil) {
                model.store.stopGuidePreview()
            }
        }
        .onChange(of: showKeypadSheet) { _, open in
            if open {
                model.store.stopGuidePreview()
            }
        }
        .onChange(of: showChannelOptions) { wasOpen, open in
            if open {
                model.store.stopGuidePreview()
            } else if wasOpen {
                scheduleGuideFocusRestore()
            }
        }
        .onChange(of: showCompactInspector) { wasOpen, open in
            if open,
               let prevId = model.uiState.guidePreviewChannelId,
               inspectedChannel?.channelId != prevId {
                model.store.stopGuidePreview()
            } else if wasOpen && !open {
                scheduleGuideFocusRestore()
            }
        }
        .onChange(of: st.isMutationRestricted) { _, restricted in
            if restricted {
                showChannelOptions = false
                showSavedSearchesSheet = false
                showHiddenChannelsSheet = false
                activeSavedSearch = nil
            }
        }
        .onChange(of: st.activeProfile.id) { _, _ in
            pendingQuery = nil
            recordingResult = nil
            focusRestoreTask?.cancel()
            cancelReplayReturn()
            windowPrograms = [:]
            loadedGridWindowKey = ""
            lastFocusRestoreKey = nil
            lastChannelFocusRestoreId = nil
            inspectedChannel = nil
            inspectedProgram = nil
            inspectedSearchKey = nil
            showCompactInspector = false
            activeSavedSearch = nil
            showSavedSearchesSheet = false
            showProviderHealthSheet = false
            showChannelOptions = false
            showHiddenChannelsSheet = false
        }
        .onDisappear {
            focusRestoreTask?.cancel()
            if !model.uiState.singlePlayer.isSinglePlayerOpen { model.guideWindowStartSec = nil }
            model.store.stopGuidePreview()
        }
        .onChange(of: st.directorySearchQuery) { _, storedQuery in
            if pendingQuery == storedQuery { pendingQuery = nil }
        }
        .onChange(of: searchTaskKey) { _, _ in
            if inspectedSearchKey != nil {
                inspectedSearchKey = nil
                inspectedChannel = nil
                inspectedProgram = nil
                showCompactInspector = false
                showChannelOptions = false
            }
        }
        .task(id: searchTaskKey) {
            await refreshProgramSearch(taskKey: searchTaskKey, savedSearch: activeSavedSearch)
        }
        .background {
            if translucentOverlay {
                Rectangle().fill(.ultraThinMaterial).ignoresSafeArea()
            }
        }
        .sheet(isPresented: $showKeypadSheet) {
            keypadJumpSheet(st)
        }
        .sheet(isPresented: $showSavedSearchesSheet) {
            savedGuideSearchSheet(st, currentTerm: query.trimmingCharacters(in: .whitespacesAndNewlines))
        }
        .sheet(isPresented: $showProviderHealthSheet) {
            providerHealthSheet(st)
        }
        .sheet(isPresented: $showGroupsSheet) {
            AppleGroupsSheet()
        }
        .sheet(isPresented: $showHiddenChannelsSheet) {
            AppleHiddenChannelsSheet()
        }
        .task(id: filterKey) {
            let snapshotBox = UncheckedSendable(value: st)
            let q = filterKey.query
            let ftsIds = (query == st.directorySearchQuery) ? st.ftsSearchChannelIds : nil
            // P04: Propagate .task(id:) cancellation into the detached filter scan so superseded keystrokes stop immediately.
            let worker = Task.detached(priority: .userInitiated) {
                () -> UncheckedSendable<(channels: [ChannelEntity], index: [String: Int])> in
                let channels = Self.computeFilteredChannels(snapshotBox.value, query: q, ftsIds: ftsIds)
                return UncheckedSendable(value: (channels: channels, index: Self.channelIndex(channels)))
            }
            let computedBox = await withTaskCancellationHandler {
                await worker.value
            } onCancel: {
                worker.cancel()
            }
            if !Task.isCancelled {
                // Positions are only valid for this exact list, so both change together.
                cachedChannels = computedBox.value.channels
                cachedChannelIndex = computedBox.value.index
                lastFilterKey = filterKey
                // Filters can replace every channel without changing the row count.
                channelListRevision &+= 1
                hasComputedChannels = true
            }
        }
        .sheet(isPresented: $showCompactInspector) {
            if let ch = currentInspection {
                NavigationStack {
                    inspectorPane(channel: ch, state: st, selectedProgram: inspectedProgram)
                        .navigationTitle(model.store.resolveDisplayChannelTitle(channel: ch, state: st))
                        .toolbar {
                            ToolbarItem(placement: .cancellationAction) {
                                Button(model.loc("common_close")) { showCompactInspector = false }
                            }
                        }
                }
            }
        }
        .sheet(isPresented: $showChannelOptions) {
            if !st.isMutationRestricted, let ch = currentInspection {
                channelOptionsSheet(channel: ch, state: st)
            }
        }
    }

    @ViewBuilder
    private func guideToolbar(_ st: MainUiState, query: String, displayedCount: Int) -> some View {
        let hiddenChannelCount = st.channelPrefs.values.reduce(0) { $0 + ($1.hidden ? 1 : 0) }
        VStack(alignment: .leading, spacing: 10) {
            ViewThatFits(in: .horizontal) {
                HStack(spacing: 12) {
                    Text(sectionHeading(st.activeSection))
                        .font(DialbirdTheme.font(22, weight: .bold))
                        .foregroundStyle(theme.textPrimary)
                    Spacer()
                    Text("\(displayedCount)")
                        .font(DialbirdTheme.font(13, weight: .semibold))
                        .foregroundStyle(theme.accentText)
                    guideToolbarButtons(st, hiddenChannelCount: hiddenChannelCount)
                }
                VStack(alignment: .leading, spacing: 8) {
                    HStack(spacing: 12) {
                        Text(sectionHeading(st.activeSection))
                            .font(DialbirdTheme.font(22, weight: .bold))
                            .foregroundStyle(theme.textPrimary)
                        Spacer()
                        Text("\(displayedCount)")
                            .font(DialbirdTheme.font(13, weight: .semibold))
                            .foregroundStyle(theme.accentText)
                    }
                    ScrollView(.horizontal, showsIndicators: false) {
                        HStack(spacing: 8) {
                            guideToolbarButtons(st, hiddenChannelCount: hiddenChannelCount)
                        }
                    }
                }
            }

            HStack(spacing: 10) {
                TextField(
                    model.loc("guide_search_hint"),
                    text: Binding(
                        get: { pendingQuery ?? model.uiState.directorySearchQuery },
                        set: setSearchQuery
                    )
                )
                .focused($isSearchFieldFocused)
                .dialbirdTextFieldStyle()

            }
            ScrollView(.horizontal, showsIndicators: false) {
                HStack(spacing: 10) {
                    if !query.isEmpty || activeSavedSearch != nil {
                        Button(model.loc("common_clear")) {
                            activeSavedSearch = nil
                            setSearchQuery("")
                        }
                        .buttonStyle(.bordered)
                    }

                    if model.canUseSavedGuideSearches {
                        Button {
                            showSavedSearchesSheet = true
                        } label: {
                            DialbirdPill(
                                title: model.loc("guide_saved_searches"),
                                isSelected: activeSavedSearch != nil,
                                icon: "bookmark.fill"
                            )
                        }
                        .buttonStyle(.dialbirdPillFocus)

                        if let saved = activeSavedSearch {
                            Button {
                                activeSavedSearch = nil
                                queryRevision &+= 1
                                programSearchSnapshot = nil
                            } label: {
                                DialbirdPill(
                                    title: "\(saved.name) · \(model.loc("common_reset"))",
                                    isSelected: true,
                                    icon: "xmark.circle"
                                )
                            }
                            .buttonStyle(.dialbirdPillFocus)
                        }
                    }

                    Button {
                        model.store.setTvGuideFavoritesOnly(favOnly: !st.tvGuideFavoritesOnly)
                    } label: {
                        DialbirdPill(
                            title: model.loc("nav_favorites"),
                            isSelected: st.tvGuideFavoritesOnly,
                            icon: "star.fill"
                        )
                    }
                    .buttonStyle(.dialbirdPillFocus)

                    if st.activeSection == .tvGuide {
                        Button {
                            model.store.setTvGuideReplaysOnly(replaysOnly: !st.tvGuideReplaysOnly)
                        } label: {
                            DialbirdPill(
                                title: model.loc("guide_replays_filter"),
                                isSelected: st.tvGuideReplaysOnly,
                                icon: "clock.arrow.circlepath"
                            )
                        }
                        .buttonStyle(.dialbirdPillFocus)
                    }
                }
            }

            ScrollView(.horizontal, showsIndicators: false) {
                HStack(spacing: 8) {
                    Button {
                        model.store.selectBucket(bucket: nil)
                    } label: {
                        DialbirdPill(title: model.loc("guide_show_all_channels"), isSelected: st.selectedBucket == nil)
                    }
                    .buttonStyle(.dialbirdPillFocus)

                    ForEach(st.buckets, id: \.self) { bucket in
                        Button {
                            model.store.selectBucket(bucket: bucket)
                        } label: {
                            DialbirdPill(title: bucket, isSelected: st.selectedBucket == bucket)
                        }
                        .buttonStyle(.dialbirdPillFocus)
                    }
                }
            }
        }
        .padding(.horizontal, 18)
        .padding(.vertical, 12)
        .background((translucentOverlay ? theme.drawer.opacity(0.76) : theme.drawer).overlay(alignment: .bottom) { Divider().overlay(theme.cardDivider) })
    }

    @ViewBuilder
    private func guideHealthBanner(_ health: GuideHealthSummary) -> some View {
        HStack(spacing: 12) {
            Image(systemName: "exclamationmark.triangle.fill")
                .foregroundStyle(theme.warning)
            VStack(alignment: .leading, spacing: 2) {
                let bannerText: String = {
                    if health.horizonFrozen {
                        let names = health.affectedSourceNames.isEmpty ? "-" : health.affectedSourceNames.joined(separator: ", ")
                        return model.loc("guide_health_frozen_body", names)
                    }
                    return health.errorSummary.isEmpty ? model.loc("guide_health_stale_title") : health.errorSummary
                }()
                Text(bannerText)
                    .font(DialbirdTheme.font(13, weight: .semibold))
                    .foregroundStyle(theme.textPrimary)
                if !health.affectedSourceNames.isEmpty {
                    Text(health.affectedSourceNames.joined(separator: ", "))
                        .font(DialbirdTheme.font(11))
                        .foregroundStyle(theme.textMuted)
                }
            }
            Spacer()
            Button(model.loc("guide_health_retry_btn")) {
                model.store.syncEpgOnlyNow()
            }
            .buttonStyle(.bordered)
        }
        .padding(.horizontal, 18)
        .padding(.vertical, 10)
        .background(theme.cardFocused)
    }

    private func replayReturn(_ st: MainUiState) -> AppleGuideReplayReturn? {
        guard st.isTvDevice, st.activeSection == .tvGuide, st.tvGuideGridMode,
              st.pendingDirectoryFocusRestore, !st.singlePlayer.isSinglePlayerOpen,
              let channelId = st.lastReturnedChannelId,
              let start = st.lastReturnedProgramStartSec?.int64Value else { return nil }
        return AppleGuideReplayReturn(
            profileId: st.activeProfile.id, sequence: st.returnToDirectoryFocusSeq,
            target: AppleGuideProgramFocusKey(channelId: channelId, programStartEpochSec: start)
        )
    }

    private func gridOffset(nowSec: Int64, geometry: GuideTimelineGeometry) -> Int {
        model.guideWindowStartSec.map { geometry.offsetSteps(to: $0, nowSec: nowSec) } ?? 0
    }

    private func setGridOffset(_ offset: Int, nowSec: Int64, geometry: GuideTimelineGeometry) {
        let steps = max(-336, min(336, offset))
        model.guideWindowStartSec = steps == 0 ? nil : geometry.windowStart(nowSec: nowSec, offsetSteps: steps)
    }

    private func cancelReplayReturn() {
        readyReplayWindow = nil
        if replayReturn(model.uiState) != nil { model.store.consumePendingDirectoryFocusRestore() }
    }

    private func replayDestination(_ request: AppleGuideReplayReturn, state st: MainUiState) -> AppleGuideReplayReturn.Destination {
        let query = pendingQuery ?? st.directorySearchQuery
        let searchReady = query.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty || st.ftsSearchChannelIds != nil
        return request.destination(
            rows: cachedChannels, filterReady: lastFilterKey == Self.makeListKey(st, query: query),
            catalogReady: st.hasLoadedCatalog && !st.isSyncing && searchReady
        )
    }

    private func restoreReplayRow(
        _ channel: ChannelEntity, load: AppleGuideWindowLoad, windowStart: Int64, geometry: GuideTimelineGeometry
    ) {
        let st = model.uiState
        guard let replay = load.replay, replay == replayReturn(st),
              replay.target.channelId == channel.channelId,
              load.listRevision == channelListRevision,
              lastFilterKey == Self.makeListKey(st, query: pendingQuery ?? st.directorySearchQuery),
              load.key == "\(windowStart)|\(windowStart + geometry.windowDurationSeconds)|\(st.epgRevision)|\(st.guideMappingRevision)|\(st.effectiveParentRules.hash())"
        else { return }
        defer { cancelReplayReturn() }
        guard !showChannelOptions, !showCompactInspector, !showKeypadSheet, !showSavedSearchesSheet,
              !showProviderHealthSheet, !isSearchFieldFocused, !st.showProfilePicker else { return }

        focusRestoreTask?.cancel()
        let program = Self.visibleProgram(
            startSec: replay.target.programStartEpochSec,
            programs: windowPrograms[channel.channelId] ?? programs(st, channel.channelId),
            windowStart: windowStart, geometry: geometry
        )
        inspectedSearchKey = nil
        inspectedChannel = channel
        inspectedProgram = program
        lastChannelFocusRestoreId = channel.channelId
        lastFocusRestoreKey = program == nil ? nil : replay.target
        if program != nil {
            focusedProgramKey = replay.target
        } else {
            // A removed or fully overlapped airing has no focusable button.
            focusedChannelId = channel.channelId
        }
    }

    @ViewBuilder
    private func epgTimeGridPane(_ channels: [ChannelEntity], liveNowMatches: [LiveNowSearchHit], programMatches: [EpgSearchResult], state st: MainUiState, selectedId: String?) -> some View {
        let nowSec = Int64(Date().timeIntervalSince1970)
        let geometry = GuideTimelineGeometry()
        let request = replayReturn(st)
        let destination = request.map { replayDestination($0, state: st) }
        let restoreIndex: Int? = {
            if case let .row(index)? = destination { return index }
            return nil
        }()
        let replay = restoreIndex == nil ? nil : request
        let offset = replay?.offsetSteps(nowSec: nowSec, geometry: geometry) ?? gridOffset(nowSec: nowSec, geometry: geometry)
        let windowStart = geometry.windowStart(nowSec: nowSec, offsetSteps: offset)
        let windowEnd = windowStart + geometry.windowDurationSeconds
        let load = AppleGuideWindowLoad(
            key: "\(windowStart)|\(windowEnd)|\(st.epgRevision)|\(st.guideMappingRevision)|\(st.effectiveParentRules.hash())",
            listRevision: channelListRevision, anchorChunk: (restoreIndex ?? gridAnchorIndex) / AppleGuideWindowLoad.pageSize,
            replay: replay
        )
        let playheadOffsetX = geometry.clampedOffsetX(for: nowSec, windowStart: windowStart)
        let tz = DialbirdTimeFormatter.resolvedTimeZone(useDeviceLocal: st.useDeviceLocalTimezone, manualId: st.manualTimezoneId)

        if channels.isEmpty {
            channelListPane(channels, liveNowMatches: liveNowMatches, programMatches: programMatches, state: st, selectedId: selectedId)
                .onChange(of: destination, initial: true) { _, result in
                    if result == .unavailable { cancelReplayReturn() }
                }
        } else {
            VStack(spacing: 0) {
                // Time-window navigation controls beyond the 3-hour viewport
                HStack(spacing: 8) {
                    Button {
                        cancelReplayReturn()
                        setGridOffset(offset - 4, nowSec: nowSec, geometry: geometry)
                    } label: {
                        DialbirdPill(title: model.loc("guide_time_jump_minus_2h"), icon: "chevron.left")
                    }
                    .buttonStyle(.dialbirdPillFocus)

                    Button {
                        cancelReplayReturn()
                        model.guideWindowStartSec = nil
                    } label: {
                        DialbirdPill(title: model.loc("common_now"), isSelected: offset == 0, icon: "clock")
                    }
                    .buttonStyle(.dialbirdPillFocus)

                    Button {
                        cancelReplayReturn()
                        setGridOffset(offset + 4, nowSec: nowSec, geometry: geometry)
                    } label: {
                        DialbirdPill(title: model.loc("guide_time_jump_plus_2h"), icon: "chevron.right")
                    }
                    .buttonStyle(.dialbirdPillFocus)

                    Button {
                        cancelReplayReturn()
                        setGridOffset(offset + 48, nowSec: nowSec, geometry: geometry)
                    } label: {
                        DialbirdPill(title: model.loc("guide_time_jump_plus_1d"), icon: "chevron.right.2")
                    }
                    .buttonStyle(.dialbirdPillFocus)

                    Spacer()

                    Text(DialbirdTimeFormatter.formatDateAndTime(epochMs: windowStart * 1000, use24Hour: st.use24HourTime, timeZone: tz, locale: model.activeLocale))
                        .font(DialbirdTheme.font(12, weight: .semibold))
                        .foregroundStyle(theme.textMuted)
                }
                .padding(.horizontal, 14)
                .padding(.vertical, 8)
                .background(theme.drawer.overlay(alignment: .bottom) { Divider().overlay(theme.cardDivider) })

                // M235: Render Live Now search matches in the default time-grid guide (tvOS & iPad).
                if !liveNowMatches.isEmpty {
                    VStack(alignment: .leading, spacing: 6) {
                        Text("\(model.loc("search_live_now_section")) (\(liveNowMatches.count))")
                            .font(DialbirdTheme.font(12, weight: .bold))
                            .foregroundStyle(theme.liveGreen)
                            .padding(.horizontal, 14)
                            .padding(.top, 8)
                        ScrollView(.horizontal, showsIndicators: false) {
                            HStack(spacing: 10) {
                                ForEach(Array(liveNowMatches.enumerated()), id: \.offset) { _, hit in
                                    let ch = hit.channel
                                    let displayTitle = model.store.resolveDisplayChannelTitle(channel: ch, state: st)
                                    let headline = !hit.verifiedGameLabel.isEmpty ? hit.verifiedGameLabel : (hit.program?.title ?? displayTitle)
                                    Button {
                                        model.store.openChannelInSinglePlayer(
                                            channel: ch,
                                            feedOptions: [],
                                            activeFeedIdx: 0,
                                            gameId: nil,
                                            originTeamKey: nil,
                                            guideProgramStartSec: hit.program.map { KotlinLong(value: $0.startEpochSec) }
                                        )
                                    } label: {
                                        VStack(alignment: .leading, spacing: 3) {
                                            HStack(spacing: 6) {
                                                Text(displayTitle)
                                                    .font(DialbirdTheme.font(13, weight: .semibold))
                                                    .foregroundStyle(theme.textPrimary)
                                                    .lineLimit(1)
                                                Spacer(minLength: 4)
                                                Text(model.loc("common_live"))
                                                    .font(DialbirdTheme.font(10, weight: .bold))
                                                    .foregroundStyle(theme.liveGreen)
                                            }
                                            Text(headline)
                                                .font(DialbirdTheme.font(11, weight: .medium))
                                                .foregroundStyle(theme.accentText)
                                                .lineLimit(1)
                                            if let prog = hit.program {
                                                Text("\(DialbirdTimeFormatter.formatClockTime(epochSec: prog.startEpochSec, use24Hour: st.use24HourTime, timeZone: tz, locale: model.activeLocale)) – \(DialbirdTimeFormatter.formatClockTime(epochSec: prog.endEpochSec, use24Hour: st.use24HourTime, timeZone: tz, locale: model.activeLocale))")
                                                    .font(DialbirdTheme.font(10))
                                                    .foregroundStyle(theme.textMuted)
                                            } else if hit.isVerifiedLiveGame {
                                                Text(model.loc("search_verified_game_badge"))
                                                    .font(DialbirdTheme.font(10, weight: .bold))
                                                    .foregroundStyle(theme.accentText)
                                            }
                                        }
                                        .padding(10)
                                        .frame(width: 240, alignment: .leading)
                                        .background(theme.drawer)
                                        .clipShape(RoundedRectangle(cornerRadius: 10, style: .continuous))
                                    }
                                    .buttonStyle(.dialbirdFocus(cornerRadius: 10))
                                }
                            }
                            .padding(.horizontal, 14)
                            .padding(.bottom, 8)
                        }
                    }
                    Divider().overlay(theme.cardDivider)
                }

                if !programMatches.isEmpty {
                    ScrollView(.horizontal, showsIndicators: false) {
                        HStack(spacing: 10) {
                            ForEach(Array(programMatches.enumerated()), id: \.offset) { _, hit in
                                Button {
                                    handleProgramMatchTap(hit)
                                } label: {
                                    VStack(alignment: .leading, spacing: 3) {
                                        Text(hit.program.title)
                                            .font(DialbirdTheme.font(13, weight: .semibold))
                                            .foregroundStyle(theme.textPrimary)
                                            .lineLimit(1)
                                        Text(model.store.resolveDisplayChannelTitle(channel: hit.channel, state: st))
                                            .font(DialbirdTheme.font(11, weight: .medium))
                                            .foregroundStyle(theme.accentText)
                                            .lineLimit(1)
                                        Text("\(DialbirdTimeFormatter.formatClockTime(epochSec: hit.program.startEpochSec, use24Hour: st.use24HourTime, timeZone: tz, locale: model.activeLocale)) – \(DialbirdTimeFormatter.formatClockTime(epochSec: hit.program.endEpochSec, use24Hour: st.use24HourTime, timeZone: tz, locale: model.activeLocale))")
                                            .font(DialbirdTheme.font(10))
                                            .foregroundStyle(theme.textMuted)
                                    }
                                    .padding(10)
                                    .frame(width: 220, alignment: .leading)
                                    .background(theme.drawer)
                                    .clipShape(RoundedRectangle(cornerRadius: 10, style: .continuous))
                                }
                                .buttonStyle(.dialbirdFocus(cornerRadius: 10))
                            }
                        }
                        .padding(.horizontal, 14)
                        .padding(.vertical, 8)
                    }
                    Divider().overlay(theme.cardDivider)
                }

                ScrollViewReader { proxy in
                ScrollView([.vertical, .horizontal]) {
                LazyVStack(alignment: .leading, spacing: 6, pinnedViews: [.sectionHeaders]) {
                    Section {
                        let favoriteIds = st.favoriteChannelIds

                        ForEach(IndexedGuideRows(channels: channels), id: \.channel.channelId) { rowIdx, ch in
                            let progs = (windowPrograms[ch.channelId] ?? programs(st, ch.channelId))
                                .filter { $0.endEpochSec > windowStart && $0.startEpochSec < windowEnd }
                            let isSelected = (ch.channelId == selectedId)
                            let isFav = favoriteIds.contains(ch.channelId)

                            HStack(spacing: geometry.columnGap) {
                                HStack(spacing: 8) {
                                    Button {
                                        let cur = Self.currentGridProgram(in: progs, at: nowSec)
                                        activateChannelRow(ch, currentProgram: cur, isSelected: isSelected, state: st)
                                    } label: {
                                        HStack(spacing: 8) {
                                            ChannelLogoBadge(logoUrl: ch.logoUrl, title: ch.title, size: 32)
                                            VStack(alignment: .leading, spacing: 2) {
                                                Text(model.store.resolveDisplayChannelTitle(channel: ch, state: st))
                                                    .font(DialbirdTheme.font(13, weight: .semibold))
                                                    .foregroundStyle(theme.textPrimary)
                                                    .lineLimit(1)
                                                if isChannelCurrentlyPlaying(ch, state: st) {
                                                    playingBadgeView()
                                                }
                                            }
                                        }
                                        .frame(maxWidth: .infinity, alignment: .leading)
                                    }
                                    .buttonStyle(.dialbirdFocus(cornerRadius: 8))
                                    .focused($focusedChannelId, equals: ch.channelId)
                                    .onAppear {
                                        // H53: Shift the lazy EPG chunk anchor when scrolling near the edge of the loaded chunk.
                                        if replay == nil && abs(rowIdx - gridAnchorIndex) >= AppleGuideWindowLoad.pageSize {
                                            gridAnchorIndex = rowIdx
                                        }
                                    }

                                    Button {
                                        model.store.toggleFavorite(channelId: ch.channelId, channelTitle: ch.title)
                                    } label: {
                                        Image(systemName: isFav ? "star.fill" : "star")
                                        .accessibilityLabel(model.loc("a11y_favorite_channel"))
                                        .accessibilityAddTraits(isFav ? .isSelected : [])
                                            .font(.system(size: 12))
                                            .foregroundStyle(isFav ? theme.accentText : theme.textSubtle)
                                            .padding(4)
                                    }
                                    .buttonStyle(.dialbirdFocus(cornerRadius: 8))
                                }
                                .padding(.horizontal, 10)
                                .frame(width: geometry.channelColumnWidth, height: 58)
                                .background(RoundedRectangle(cornerRadius: 8).fill(isSelected ? theme.cardFocused : theme.card))

                                // Timeline cells aligned strictly to GuideTimelineGeometry (0.0pt header drift).
                                ZStack(alignment: .leading) {
                                    if let playheadOffsetX {
                                        Rectangle()
                                            .fill(theme.accent.opacity(0.45))
                                            .frame(width: 2, height: 58)
                                            .offset(x: playheadOffsetX - 1)
                                            .allowsHitTesting(false)
                                    }

                                    if progs.isEmpty {
                                        Button {
                                            if let prevId = st.guidePreviewChannelId, prevId != ch.channelId {
                                                model.store.stopGuidePreview()
                                            }
                                            inspectedSearchKey = nil
                                            inspectedChannel = ch
                                            inspectedProgram = nil
                                            lastFocusRestoreKey = nil
                                            lastChannelFocusRestoreId = ch.channelId
                                        } label: {
                                            Text(ch.bucket.isEmpty ? model.loc("guide_no_schedule_info") : ch.bucket)
                                                .font(DialbirdTheme.font(12))
                                                .foregroundStyle(theme.textSubtle)
                                                .padding(.horizontal, 10)
                                                .frame(width: geometry.totalGridWidth, height: 58, alignment: .leading)
                                                .background(RoundedRectangle(cornerRadius: 8).fill(theme.card.opacity(0.6)))
                                        }
                                        .buttonStyle(.dialbirdFocus(cornerRadius: 8, focusedScale: 1.01))
                                        .focused($focusedProgramKey, equals: AppleGuideProgramFocusKey(
                                            channelId: ch.channelId, programStartEpochSec: AppleGuideProgramFocusKey.emptyRow
                                        ))
                                    } else {
                                        let segments = Self.buildTimelineSegments(
                                            programs: progs,
                                            windowStart: windowStart,
                                            windowEnd: windowEnd,
                                            geometry: geometry
                                        )
                                        HStack(spacing: 0) {
                                            ForEach(segments) { seg in
                                                switch seg {
                                                case .gap(_, let gapWidth):
                                                    let gapGutter: CGFloat = gapWidth >= 8 ? 2 : 0
                                                    let gapFillWidth = max(0, gapWidth - gapGutter * 2)
                                                    Group {
                                                        if gapFillWidth > 0 {
                                                            RoundedRectangle(cornerRadius: gapWidth >= 12 ? 8 : 3)
                                                                .fill(theme.card.opacity(0.28))
                                                                .frame(width: gapFillWidth, height: 58)
                                                        } else {
                                                            Color.clear.frame(width: gapWidth, height: 58)
                                                        }
                                                    }
                                                    .padding(.horizontal, gapGutter)
                                                    .frame(width: gapWidth, height: 58)
                                                case .program(_, let prog, let cellWidth):
                                                    let isLiveNow = prog.startEpochSec <= nowSec && prog.endEpochSec > nowSec
                                                    let pFocusKey = AppleGuideProgramFocusKey(channelId: ch.channelId, programStartEpochSec: prog.startEpochSec)
                                                    let cellGutter: CGFloat = cellWidth >= 8 ? 2 : 0
                                                    let innerWidth = max(0, cellWidth - cellGutter * 2)
                                                    let innerPad: CGFloat = cellWidth >= 56 ? 8 : (cellWidth >= 28 ? 3 : 0)
                                                    let timeText = DialbirdTimeFormatter.formatClockTime(epochSec: prog.startEpochSec, use24Hour: st.use24HourTime, timeZone: tz, locale: model.activeLocale)
                                                    Button {
                                                        if let prevId = st.guidePreviewChannelId, prevId != ch.channelId {
                                                            model.store.stopGuidePreview()
                                                        }
                                                        inspectedSearchKey = nil
                                                        inspectedChannel = ch
                                                        inspectedProgram = prog
                                                        lastFocusRestoreKey = pFocusKey
                                                        lastChannelFocusRestoreId = ch.channelId
                                                    } label: {
                                                        Group {
                                                            if cellWidth >= 28 {
                                                                VStack(alignment: .leading, spacing: 2) {
                                                                    Text(prog.title)
                                                                        .font(DialbirdTheme.font(12, weight: isLiveNow ? .bold : .medium))
                                                                        .foregroundStyle(theme.textPrimary)
                                                                        .lineLimit(1)
                                                                    Text(timeText)
                                                                        .font(DialbirdTheme.font(10))
                                                                        .foregroundStyle(isLiveNow ? theme.liveGreen : theme.textMuted)
                                                                        .lineLimit(1)
                                                                }
                                                                .padding(.horizontal, innerPad)
                                                                .frame(width: innerWidth, height: 58, alignment: .leading)
                                                            } else {
                                                                Color.clear
                                                                    .frame(width: innerWidth, height: 58)
                                                            }
                                                        }
                                                        .background(
                                                            RoundedRectangle(cornerRadius: cellWidth >= 12 ? 8 : 3)
                                                                .fill(isLiveNow ? theme.cardFocused : theme.card)
                                                        )
                                                        .overlay(
                                                            RoundedRectangle(cornerRadius: cellWidth >= 12 ? 8 : 3)
                                                                .strokeBorder(isLiveNow ? theme.accent.opacity(0.6) : theme.cardDivider, lineWidth: 1)
                                                        )
                                                        .clipped()
                                                        .padding(.horizontal, cellGutter)
                                                        .frame(width: cellWidth, height: 58, alignment: .leading)
                                                        .contentShape(Rectangle())
                                                    }
                                                    .buttonStyle(.dialbirdFocus(cornerRadius: cellWidth >= 12 ? 8 : 3, focusedScale: 1.02))
                                                    .focused($focusedProgramKey, equals: pFocusKey)
                                                    .accessibilityLabel("\(model.store.resolveDisplayChannelTitle(channel: ch, state: st)), \(prog.title), \(timeText)")
                                                }
                                            }
                                        }
                                        .frame(width: geometry.totalGridWidth, alignment: .leading)
                                    }
                                }
                                .frame(width: geometry.totalGridWidth, height: 58, alignment: .leading)
                            }
                            .frame(width: geometry.totalRowWidth, alignment: .leading)
                            .id(ch.channelId)
                            .onChange(of: readyReplayWindow, initial: true) { _, ready in
                                guard load.canRestore(channelId: ch.channelId, completed: ready) else { return }
                                restoreReplayRow(ch, load: load, windowStart: windowStart, geometry: geometry)
                            }
                        }
                    } header: {
                        // Pinned Time Header Row sharing exact GuideTimelineGeometry origin and slot widths
                        HStack(spacing: geometry.columnGap) {
                            Text(model.loc("nav_tv_guide"))
                                .font(DialbirdTheme.font(12, weight: .bold))
                                .foregroundStyle(theme.textMuted)
                                .padding(.horizontal, 10)
                                .frame(width: geometry.channelColumnWidth, alignment: .leading)

                            ZStack(alignment: .leading) {
                                ForEach(0..<geometry.slotCount, id: \.self) { idx in
                                    let t = windowStart + Int64(idx) * geometry.slotSeconds
                                    Text(DialbirdTimeFormatter.formatClockTime(epochSec: t, use24Hour: st.use24HourTime, timeZone: tz, locale: model.activeLocale))
                                        .font(DialbirdTheme.font(12, weight: .semibold))
                                        .foregroundStyle(theme.accentText)
                                        .padding(.horizontal, 6)
                                        .frame(width: geometry.slotWidth, alignment: .leading)
                                        .offset(x: geometry.slotHeaderX(slotIndex: idx) - geometry.timelineOriginX)
                                }
                            }
                            .frame(width: geometry.totalGridWidth, alignment: .leading)
                            .overlay(alignment: .bottomLeading) {
                                if let playheadOffsetX {
                                    Circle()
                                        .fill(theme.accent)
                                        .frame(width: 6, height: 6)
                                        .offset(x: playheadOffsetX - 3, y: 3)
                                        .allowsHitTesting(false)
                                }
                            }
                        }
                        .padding(.vertical, 6)
                        .frame(width: geometry.totalRowWidth, alignment: .leading)
                        .background(theme.drawer)
                    }
                }
                .padding(14)
                }
                .onChange(of: destination, initial: true) { _, result in
                    if result == .unavailable { cancelReplayReturn() }
                }
                .task(id: load) {
                    if let replay, let restoreIndex {
                        guard !Task.isCancelled, replay == replayReturn(model.uiState) else { return }
                        gridAnchorIndex = restoreIndex
                        setGridOffset(offset, nowSec: nowSec, geometry: geometry)
                        proxy.scrollTo(replay.target.channelId, anchor: .leading)
                    }
                    await loadGuideWindow(load, channels: channels, windowStart: windowStart, windowEnd: windowEnd)
                }
                }
            }
        }
    }

    @MainActor
    private func loadGuideWindow(
        _ load: AppleGuideWindowLoad, channels: [ChannelEntity], windowStart: Int64, windowEnd: Int64
    ) async {
        guard !Task.isCancelled, !channels.isEmpty else { return }
        if loadedGridWindowKey != load.key {
            loadedGridWindowKey = load.key
            windowPrograms = [:]
        }
        let chunk = Array(channels[load.rowRange(count: channels.count)])
        let missing = chunk.filter { windowPrograms[$0.channelId] == nil }
        if !missing.isEmpty {
            var fetched = try? await model.store.loadProgramsForWindow(
                channels: missing, windowStartSec: windowStart, windowEndSec: windowEnd
            )
            // A failed lookup cannot establish that a replay has disappeared. Retry a
            // transient error once and leave the return target pending on failure.
            if fetched == nil, let replay = load.replay, !Task.isCancelled {
                try? await Task.sleep(for: .milliseconds(200))
                guard !Task.isCancelled, replay == replayReturn(model.uiState),
                      loadedGridWindowKey == load.key, channelListRevision == load.listRevision else { return }
                fetched = try? await model.store.loadProgramsForWindow(
                    channels: missing, windowStartSec: windowStart, windowEndSec: windowEnd
                )
            }
            guard let fetched, !Task.isCancelled, loadedGridWindowKey == load.key,
                  channelListRevision == load.listRevision else { return }
            var merged = windowPrograms
            for ch in missing {
                merged[ch.channelId] = fetched[ch.channelId] ?? []
            }
            if merged.count > 256 {
                let keepIds = Set(chunk.map(\.channelId))
                merged = merged.filter { keepIds.contains($0.key) }
            }
            windowPrograms = merged
        }
        // A row can appear before its EPG query completes, or vice versa.
        // Publish readiness only for the exact mounted list and time window.
        if let replay = load.replay, !Task.isCancelled, replay == replayReturn(model.uiState),
           loadedGridWindowKey == load.key, channelListRevision == load.listRevision {
            readyReplayWindow = load
        }
    }

    @ViewBuilder
    private func channelListPane(_ channels: [ChannelEntity], liveNowMatches: [LiveNowSearchHit], programMatches: [EpgSearchResult], state st: MainUiState, selectedId: String?) -> some View {
        let nowSec = Int64(Date().timeIntervalSince1970)
        let tz = DialbirdTimeFormatter.resolvedTimeZone(useDeviceLocal: st.useDeviceLocalTimezone, manualId: st.manualTimezoneId)

        ScrollView {
            LazyVStack(spacing: 8) {
                if !liveNowMatches.isEmpty {
                    Text("\(model.loc("search_live_now_section")) (\(liveNowMatches.count))")
                        .font(DialbirdTheme.font(12, weight: .bold))
                        .foregroundStyle(theme.liveGreen)
                        .frame(maxWidth: .infinity, alignment: .leading)
                    ForEach(Array(liveNowMatches.enumerated()), id: \.offset) { _, hit in
                        let ch = hit.channel
                        let displayTitle = model.store.resolveDisplayChannelTitle(channel: ch, state: st)
                        let headline = !hit.verifiedGameLabel.isEmpty ? hit.verifiedGameLabel : (hit.program?.title ?? displayTitle)
                        DialbirdSurfaceCard(isSelected: inspectedChannel?.channelId == ch.channelId, padding: 10) {
                            Button {
                                model.store.openChannelInSinglePlayer(
                                    channel: ch,
                                    feedOptions: [],
                                    activeFeedIdx: 0,
                                    gameId: nil,
                                    originTeamKey: nil,
                                    guideProgramStartSec: hit.program.map { KotlinLong(value: $0.startEpochSec) }
                                )
                            } label: {
                                HStack(spacing: 12) {
                                    ChannelLogoBadge(logoUrl: ch.logoUrl, title: displayTitle, size: 36)
                                    VStack(alignment: .leading, spacing: 3) {
                                        HStack(spacing: 6) {
                                            Text(displayTitle)
                                                .font(DialbirdTheme.font(14, weight: .semibold))
                                                .foregroundStyle(theme.textPrimary)
                                                .lineLimit(1)
                                            QualityTagBadge(heightPx: ch.heightPx, fpsTier: ch.fpsTier)
                                            if hit.isVerifiedLiveGame {
                                                Text(model.loc("search_verified_game_badge"))
                                                    .font(DialbirdTheme.font(10, weight: .bold))
                                                    .foregroundStyle(theme.accentText)
                                            }
                                        }
                                        if let prog = hit.program {
                                            Text("\(headline) · \(DialbirdTimeFormatter.formatClockTime(epochSec: prog.startEpochSec, use24Hour: st.use24HourTime, timeZone: tz, locale: model.activeLocale)) – \(DialbirdTimeFormatter.formatClockTime(epochSec: prog.endEpochSec, use24Hour: st.use24HourTime, timeZone: tz, locale: model.activeLocale))")
                                                .font(DialbirdTheme.font(12))
                                                .foregroundStyle(theme.textMuted)
                                                .lineLimit(1)
                                        } else {
                                            Text(headline)
                                                .font(DialbirdTheme.font(12))
                                                .foregroundStyle(theme.textMuted)
                                                .lineLimit(1)
                                        }
                                    }
                                    Spacer()
                                    Text(model.loc("common_live"))
                                        .font(DialbirdTheme.font(10, weight: .bold))
                                        .foregroundStyle(theme.liveGreen)
                                }
                            }
                            .buttonStyle(.dialbirdFocus(cornerRadius: 10))
                        }
                    }
                }

                // M235: Keep channelListPane's existing Live Now section without duplicating the grid strip.
                if !programMatches.isEmpty {
                    Text(model.loc("guide_showing_epg_matches", Int64(programMatches.count)))
                        .font(DialbirdTheme.font(12, weight: .semibold))
                        .foregroundStyle(theme.accentText)
                        .frame(maxWidth: .infinity, alignment: .leading)
                    ForEach(Array(programMatches.enumerated()), id: \.offset) { _, hit in
                        let displayTitle = model.store.resolveDisplayChannelTitle(channel: hit.channel, state: st)
                        let isLiveNow = hit.program.startEpochSec <= nowSec && hit.program.endEpochSec > nowSec
                        DialbirdSurfaceCard(isSelected: inspectedChannel?.channelId == hit.channel.channelId && inspectedProgram?.startEpochSec == hit.program.startEpochSec, padding: 10) {
                            Button {
                                handleProgramMatchTap(hit)
                            } label: {
                                HStack(spacing: 12) {
                                    ChannelLogoBadge(logoUrl: hit.channel.logoUrl, title: displayTitle, size: 36)
                                    VStack(alignment: .leading, spacing: 3) {
                                        Text(hit.program.title)
                                            .font(DialbirdTheme.font(14, weight: .semibold))
                                            .foregroundStyle(theme.textPrimary)
                                            .lineLimit(1)
                                        Text("\(displayTitle) · \(DialbirdTimeFormatter.formatClockTime(epochSec: hit.program.startEpochSec, use24Hour: st.use24HourTime, timeZone: tz, locale: model.activeLocale)) – \(DialbirdTimeFormatter.formatClockTime(epochSec: hit.program.endEpochSec, use24Hour: st.use24HourTime, timeZone: tz, locale: model.activeLocale))")
                                            .font(DialbirdTheme.font(12))
                                            .foregroundStyle(theme.textMuted)
                                            .lineLimit(1)
                                    }
                                    Spacer()
                                    if isLiveNow {
                                        Text(model.loc("common_live"))
                                            .font(DialbirdTheme.font(10, weight: .bold))
                                            .foregroundStyle(theme.accentText)
                                    } else if hit.program.endEpochSec <= nowSec &&
                                                StreamUrlResolver.shared.isCatchupAvailable(channel: hit.channel, program: hit.program, nowSec: nowSec) &&
                                                !(st.effectiveParentRules.restricted && st.effectiveParentRules.lockReplays) {
                                        Text(model.loc("guide_catchup_badge"))
                                            .font(DialbirdTheme.font(10, weight: .bold))
                                            .foregroundStyle(theme.accentText)
                                    }
                                }
                            }
                            .buttonStyle(.dialbirdFocus(cornerRadius: 10))
                        }
                    }
                }

                if channels.isEmpty && programMatches.isEmpty && liveNowMatches.isEmpty {
                    if !hasComputedChannels && st.visibleChannelCount > 0 {
                        ProgressView()
                            .frame(maxWidth: .infinity)
                            .padding(.vertical, 32)
                    } else {
                        DialbirdSurfaceCard {
                            VStack(alignment: .leading, spacing: 8) {
                                Text(st.tvGuideFavoritesOnly ? model.loc("guide_no_favorites_title") : model.loc("guide_no_channels_title"))
                                    .font(DialbirdTheme.font(16, weight: .bold))
                                    .foregroundStyle(theme.textPrimary)
                                Text(st.tvGuideFavoritesOnly ? model.loc("guide_no_favorites_body") : model.loc("guide_no_channels_body"))
                                    .font(DialbirdTheme.font(13))
                                    .foregroundStyle(theme.textMuted)
                            }
                            .frame(maxWidth: .infinity, alignment: .leading)
                        }
                    }
                } else {
                    let favoriteIds = st.favoriteChannelIds
                    ForEach(channels, id: \.channelId) { ch in
                        let progs = programs(st, ch.channelId)
                        let cur = progs.first { $0.startEpochSec <= nowSec && $0.endEpochSec > nowSec }
                        let next = progs.first { $0.startEpochSec >= (cur?.endEpochSec ?? nowSec) }
                        let isFav = favoriteIds.contains(ch.channelId)
                        let isSelected = (ch.channelId == selectedId)

                        // Keep row action and accessory buttons as siblings (never nested Button inside Button).
                        DialbirdSurfaceCard(isSelected: isSelected, padding: 12) {
                            HStack(spacing: 12) {
                                Button {
                                    activateChannelRow(ch, currentProgram: cur, isSelected: isSelected, state: st)
                                } label: {
                                    HStack(spacing: 12) {
                                        ChannelLogoBadge(logoUrl: ch.logoUrl, title: ch.title, size: 42)
                                        VStack(alignment: .leading, spacing: 4) {
                                            HStack(spacing: 6) {
                                                if let num = ch.channelNumber {
                                                    Text("\(num)")
                                                        .font(DialbirdTheme.font(12, weight: .bold))
                                                        .foregroundStyle(theme.textSubtle)
                                                }
                                                Text(model.store.resolveDisplayChannelTitle(channel: ch, state: st))
                                                    .font(DialbirdTheme.font(15, weight: .semibold))
                                                    .foregroundStyle(theme.textPrimary)
                                                    .lineLimit(1)
                                                if isChannelCurrentlyPlaying(ch, state: st) {
                                                    playingBadgeView()
                                                }
                                                QualityTagBadge(heightPx: ch.heightPx, fpsTier: ch.fpsTier)
                                                if model.store.isChannelOrSourceCatchupCapable(channel: ch, state: st) {
                                                    Image(systemName: "clock.arrow.circlepath")
                                                        .font(.system(size: 11))
                                                        .foregroundStyle(theme.accentText)
                                                }
                                            }

                                            if let cur {
                                                let tStart = DialbirdTimeFormatter.formatClockTime(epochSec: cur.startEpochSec, use24Hour: st.use24HourTime, timeZone: tz, locale: model.activeLocale)
                                                let tEnd = DialbirdTimeFormatter.formatClockTime(epochSec: cur.endEpochSec, use24Hour: st.use24HourTime, timeZone: tz, locale: model.activeLocale)
                                                Text("\(cur.title) (\(tStart) - \(tEnd))")
                                                    .font(DialbirdTheme.font(13, weight: .medium))
                                                    .foregroundStyle(theme.textMuted)
                                                    .lineLimit(1)
                                                let frac = cur.endEpochSec > cur.startEpochSec
                                                    ? min(1.0, max(0.0, Double(nowSec - cur.startEpochSec) / Double(cur.endEpochSec - cur.startEpochSec)))
                                                    : 0.0
                                                ProgressView(value: frac)
                                                    .tint(theme.accent)
                                            } else {
                                                Text(ch.bucket.isEmpty ? model.loc("guide_no_schedule_info") : ch.bucket)
                                                    .font(DialbirdTheme.font(12))
                                                    .foregroundStyle(theme.textSubtle)
                                            }

                                            if let next {
                                                let nextStart = DialbirdTimeFormatter.formatClockTime(
                                                    epochSec: next.startEpochSec,
                                                    use24Hour: st.use24HourTime,
                                                    timeZone: tz,
                                                    locale: model.activeLocale
                                                )
                                                Text(model.loc("guide_next_program", nextStart, next.title))
                                                    .font(DialbirdTheme.font(11))
                                                    .foregroundStyle(theme.textSubtle)
                                                    .lineLimit(1)
                                            }
                                        }
                                        .frame(maxWidth: .infinity, alignment: .leading)
                                    }
                                }
                                .buttonStyle(.dialbirdFocus(cornerRadius: 10, focusedScale: 1.01))
                                .focused($focusedChannelId, equals: ch.channelId)

                                Button {
                                    model.store.toggleFavorite(channelId: ch.channelId, channelTitle: ch.title)
                                } label: {
                                    Image(systemName: isFav ? "star.fill" : "star")
                                        .accessibilityLabel(model.loc("a11y_favorite_channel"))
                                        .accessibilityAddTraits(isFav ? .isSelected : [])
                                        .foregroundStyle(isFav ? theme.accentText : theme.textSubtle)
                                        .padding(6)
                                }
                                .buttonStyle(.dialbirdFocus(cornerRadius: 8))

                                if !isInspectorSplit {
                                    Button {
                                        if let prevId = st.guidePreviewChannelId, prevId != ch.channelId {
                                            model.store.stopGuidePreview()
                                        }
                                        inspectedSearchKey = nil
                                        inspectedChannel = ch
                                        inspectedProgram = cur
                                        showCompactInspector = true
                                    } label: {
                                        Image(systemName: "ellipsis.circle")
                                            .accessibilityLabel(model.loc("a11y_channel_options_for", ch.title))
                                            .foregroundStyle(theme.textMuted)
                                            .padding(6)
                                    }
                                    .buttonStyle(.dialbirdFocus(cornerRadius: 8))
                                }
                            }
                        }
                    }
                }
            }
            .padding(16)
        }
    }

    @ViewBuilder
    private func inspectorPane(channel ch: ChannelEntity, state st: MainUiState, selectedProgram: EpgProgramEntity?) -> some View {
        let nowSec = Int64(Date().timeIntervalSince1970)
        let progs = programs(st, ch.channelId)
        let targetProg = selectedProgram ?? progs.first { $0.startEpochSec <= nowSec && $0.endEpochSec > nowSec }
        let tz = DialbirdTimeFormatter.resolvedTimeZone(useDeviceLocal: st.useDeviceLocalTimezone, manualId: st.manualTimezoneId)

        ScrollView {
            VStack(alignment: .leading, spacing: 14) {
                if showCompactInspector, let result = recordingResult { Text(result).font(.callout) }
                if canShowInlinePreview(for: st) && st.guidePreviewChannelId == ch.channelId {
                    ZStack(alignment: .topTrailing) {
                        VideoSlotSurface(slotId: 0, engine: model.playbackEngine, aspectMode: .fit)
                            .frame(height: 175)
                            .clipShape(RoundedRectangle(cornerRadius: 12))
                        if st.guidePreviewChannelId != nil {
                            Button {
                                manuallyStoppedPreviewId = st.guidePreviewChannelId
                                model.store.stopGuidePreview()
                            } label: {
                                let dark = theme.darkOverlayTheme
                                Image(systemName: "xmark.circle.fill")
                                    .font(.system(size: 18, weight: .semibold))
                                    .foregroundStyle(dark.overlayText)
                                    .padding(6)
                                    .background(Circle().fill(dark.overlayCard))
                                    .padding(4)
                            }
                            .buttonStyle(.dialbirdFocus(cornerRadius: 10))
                            .accessibilityLabel(model.loc("a11y_stop_preview"))
                        }
                    }
                }

                HStack(spacing: 10) {
                    ChannelLogoBadge(logoUrl: ch.logoUrl, title: ch.title, size: 46)
                    VStack(alignment: .leading, spacing: 2) {
                        Text(model.store.resolveDisplayChannelTitle(channel: ch, state: st))
                            .font(DialbirdTheme.font(17, weight: .bold))
                            .foregroundStyle(theme.textPrimary)
                        Text(ch.bucket)
                            .font(DialbirdTheme.font(12))
                            .foregroundStyle(theme.textMuted)
                        if st.channelGrouping.isManaged(id: ch.channelId) {
                            Text(model.loc(st.channelGrouping.isSplit(id: ch.channelId) ? "feed_group_split_status" : "feed_group_merged_status"))
                                .font(DialbirdTheme.font(11, weight: .semibold))
                                .foregroundStyle(theme.accentText)
                        }
                    }
                }

                let replaysLocked = st.effectiveParentRules.restricted && st.effectiveParentRules.lockReplays
                let canDispatcharr = model.store.canRecordOnDispatcharr(channel: ch)
                let canRecordProvider = model.isCompanionPaired || canDispatcharr
                let dvrAvailable = st.enabledModules.effectiveDvr && canRecordProvider
                let eligibility = AppleGuideProgramActionEligibility.evaluate(
                    channel: ch,
                    program: targetProg,
                    nowSec: nowSec,
                    dvrAvailable: dvrAvailable,
                    isMutationRestricted: st.isMutationRestricted,
                    replaysLocked: replaysLocked
                )

                HStack(spacing: 8) {
                    if eligibility.primaryAction == .playCatchup, let prog = targetProg {
                        Button(model.loc("guide_play_catchup_replay")) {
                            showCompactInspector = false
                            model.store.openCatchupProgram(
                                channel: ch,
                                program: prog,
                                gameId: nil,
                                originTeamKey: nil,
                                startOver: false,
                                overrideStartPositionMs: PlaybackConstants.shared.TIME_UNSET
                            )
                        }
                        .buttonStyle(.borderedProminent)
                        .tint(theme.accent)

                        Button(model.loc("guide_watch_live")) {
                            showCompactInspector = false
                            model.store.openChannelInSinglePlayer(
                                channel: ch,
                                feedOptions: [],
                                activeFeedIdx: 0,
                                gameId: nil,
                                originTeamKey: nil,
                                guideProgramStartSec: nil
                            )
                        }
                        .buttonStyle(.bordered)
                    } else if eligibility.primaryAction == .scheduleRecording, let prog = targetProg {
                        Button(model.loc("guide_schedule_recording")) {
                            scheduleGuideRecording(channel: ch, program: prog, state: st, canDispatcharr: canDispatcharr)
                        }
                        .disabled(recordingPending)
                        .buttonStyle(.borderedProminent)
                        .tint(theme.accent)

                        Button(model.loc("guide_watch_live")) {
                            showCompactInspector = false
                            model.store.openChannelInSinglePlayer(
                                channel: ch,
                                feedOptions: [],
                                activeFeedIdx: 0,
                                gameId: nil,
                                originTeamKey: nil,
                                guideProgramStartSec: nil
                            )
                        }
                        .buttonStyle(.bordered)
                    } else {
                        Button(model.loc("guide_watch_live")) {
                            showCompactInspector = false
                            model.store.openChannelInSinglePlayer(
                                channel: ch,
                                feedOptions: [],
                                activeFeedIdx: 0,
                                gameId: nil,
                                originTeamKey: nil,
                                guideProgramStartSec: targetProg.map { KotlinLong(value: $0.startEpochSec) }
                            )
                        }
                        .buttonStyle(.borderedProminent)
                        .tint(theme.accent)
                    }

                    if !st.isMutationRestricted {
                        Button(model.loc("common_options")) {
                            customTitleInput = model.store.resolveDisplayChannelTitle(channel: ch, state: st)
                            customGroupInput = st.channelPrefs[ch.channelId]?.customGroup ?? ""
                            groupingExpanded = false
                            groupingSearchQuery = ""
                            pendingGroupingChoice = nil
                            pendingGroupingReset = false
                            inspectedChannel = ch
                            lastChannelFocusRestoreId = ch.channelId
                            showCompactInspector = false
                            showChannelOptions = true
                        }
                        .buttonStyle(.bordered)
                    }
                }

                if let prog = targetProg {
                    let isFollowed = st.followedProgrammes.contains {
                        !$0.deleted &&
                        $0.titleQuery.caseInsensitiveCompare(prog.title) == .orderedSame &&
                        ($0.channelId == nil || $0.channelId == ch.channelId)
                    }
                    DialbirdSurfaceCard(padding: 12) {
                        VStack(alignment: .leading, spacing: 6) {
                            Text(prog.title)
                                .font(DialbirdTheme.font(15, weight: .bold))
                                .foregroundStyle(theme.textPrimary)
                            Text("\(DialbirdTimeFormatter.formatClockTime(epochSec: prog.startEpochSec, use24Hour: st.use24HourTime, timeZone: tz, locale: model.activeLocale)) - \(DialbirdTimeFormatter.formatClockTime(epochSec: prog.endEpochSec, use24Hour: st.use24HourTime, timeZone: tz, locale: model.activeLocale))")
                                .font(DialbirdTheme.font(12, weight: .medium))
                                .foregroundStyle(theme.accentText)
                            if !prog.description_.isEmpty {
                                Text(prog.description_)
                                    .font(DialbirdTheme.font(12))
                                    .foregroundStyle(theme.textMuted)
                            }
                            ScrollView(.horizontal, showsIndicators: false) {
                                HStack(spacing: 8) {
                                    Button {
                                        _ = model.store.toggleFollowProgramme(
                                            title: prog.title,
                                            channelId: ch.channelId,
                                            channelName: ch.title,
                                            notifyBeforeMinutes: 10,
                                            notifyEnabled: true,
                                            // M251: Follow Program should not silently enable auto-record (Android/Desktop parity).
                                            autoRecord: false
                                        )
                                    } label: {
                                        Label(
                                            model.loc(isFollowed ? "guide_following_programme" : "guide_follow_programme"),
                                            systemImage: isFollowed ? "bell.fill" : "bell"
                                        )
                                    }
                                    .buttonStyle(.bordered)
                                    .tint(isFollowed ? theme.accent : nil)

                                    if st.enabledModules.effectiveDvr && !st.isMutationRestricted && prog.endEpochSec > nowSec {
                                        if eligibility.canRecord && eligibility.primaryAction != .scheduleRecording {
                                            Button(model.loc("guide_record_program")) {
                                                scheduleGuideRecording(channel: ch, program: prog, state: st, canDispatcharr: canDispatcharr)
                                            }
                                            .disabled(recordingPending)
                                            .buttonStyle(.bordered)
                                        } else if !canRecordProvider {
                                            VStack(alignment: .leading, spacing: 2) {
                                                Button(model.loc("guide_record_program")) {}
                                                    .buttonStyle(.bordered)
                                                    .disabled(true)
                                                Text(model.loc("companion_pair_subtitle"))
                                                    .font(DialbirdTheme.font(10))
                                                    .foregroundStyle(theme.textSubtle)
                                                    .lineLimit(1)
                                            }
                                        }
                                    }

                                    if eligibility.canSetReminder {
                                        let reminder = ReminderLookup.forProgram(
                                            channelId: ch.channelId, startEpochSec: prog.startEpochSec, in: st.reminders
                                        )
                                        Button(model.loc(reminder == nil ? "guide_set_reminder" : "guide_cancel_reminder")) {
                                            if let reminder {
                                                model.store.cancelReminder(reminderId: reminder.reminderId)
                                            } else {
                                                model.store.scheduleReminder(
                                                    title: prog.title,
                                                    subtitle: ch.title,
                                                    channelId: ch.channelId,
                                                    gameId: "",
                                                    triggerEpochSec: prog.startEpochSec
                                                )
                                            }
                                        }
                                        .buttonStyle(.bordered)
                                        .tint(reminder == nil ? nil : theme.accent)
                                    }
                                }
                            }
                        }
                        .frame(maxWidth: .infinity, alignment: .leading)
                    }
                }

                if !progs.isEmpty {
                    Text(model.loc("nav_tv_guide"))
                        .font(DialbirdTheme.font(13, weight: .bold))
                        .foregroundStyle(theme.textMuted)
                    ForEach(Array(progs.prefix(12).enumerated()), id: \.offset) { _, prog in
                        Button {
                            // The default split-view channel may not have been focused yet.
                            inspectedChannel = ch
                            inspectedProgram = prog
                            inspectedSearchKey = nil
                        } label: {
                            HStack {
                                Text(DialbirdTimeFormatter.formatClockTime(epochSec: prog.startEpochSec, use24Hour: st.use24HourTime, timeZone: tz, locale: model.activeLocale))
                                    .font(DialbirdTheme.font(11, weight: .semibold))
                                    .foregroundStyle(theme.accentText)
                                Text(prog.title)
                                    .font(DialbirdTheme.font(12))
                                    .foregroundStyle(theme.textPrimary)
                                    .lineLimit(1)
                                Spacer()
                            }
                            .padding(.vertical, 4)
                        }
                        .buttonStyle(.dialbirdFocus(cornerRadius: 8))
                    }
                }
            }
            .padding(16)
        }
    }

    @ViewBuilder
    private func channelOptionsSheet(channel ch: ChannelEntity, state st: MainUiState) -> some View {
        let grouping = st.channelGrouping
        let canEditGrouping = !st.isMutationRestricted && st.channelGroupingProfileId == st.activeProfile.id
        let eligibleSources = ChannelGrouping.Companion.shared.eligibleSources(sources: st.sources)
        let isManaged = grouping.isManaged(id: ch.channelId)
        let showGroupingSection = canEditGrouping && (isManaged || ChannelGrouping.Companion.shared.eligible(row: ch, sources: eligibleSources))
        let providerBySourceId = Dictionary(
            st.sources.map { ($0.id, $0.name.isEmpty ? model.loc("provider_health_fallback") : $0.name) },
            uniquingKeysWith: { first, _ in first }
        )

        NavigationStack {
            Form {
                Section(model.loc("guide_ctx_rename_channel")) {
                    TextField(model.loc("guide_ctx_custom_channel_name"), text: $customTitleInput)
                    Button(model.loc("guide_ctx_save_name")) {
                        model.store.renameChannel(channelId: ch.channelId, customTitle: customTitleInput)
                        showChannelOptions = false
                    }
                    Button(model.loc("guide_ctx_reset_name")) {
                        model.store.renameChannel(channelId: ch.channelId, customTitle: nil)
                        showChannelOptions = false
                    }
                }
                Section(model.loc("guide_ctx_assign_group")) {
                    TextField(model.loc("guide_ctx_custom_group_name"), text: $customGroupInput)
                    Button(model.loc("common_save")) {
                        model.store.assignChannelCustomGroup(channelId: ch.channelId, customGroup: customGroupInput)
                        showChannelOptions = false
                    }
                }

                if !st.isMutationRestricted {
                    Section(model.loc("guide_ctx_per_channel_decoder")) {
                        Picker(model.loc("guide_ctx_per_channel_decoder"), selection: Binding<VideoDecoderMode?>(
                            get: { ChannelDecoderChoice.resolve(st.channelPrefs[ch.channelId]?.preferredVideoDecoder) },
                            set: { model.container.setChannelDecoderOverride(channelId: ch.channelId, mode: $0) }
                        )) {
                            Text(model.loc("common_auto_global")).tag(VideoDecoderMode?.none)
                            Text(model.loc("player_decoder_hardware")).tag(VideoDecoderMode?.some(.hardware))
                            Text(model.loc("player_decoder_software")).tag(VideoDecoderMode?.some(.software))
                        }
                        .pickerStyle(.segmented)
                    }
                }

                if showGroupingSection {
                    Section(model.loc("feed_group_manage")) {
                        if isManaged {
                            Text(model.loc(grouping.isSplit(id: ch.channelId) ? "feed_group_split_status" : "feed_group_merged_status"))
                                .font(DialbirdTheme.font(13, weight: .semibold))
                                .foregroundStyle(theme.accentText)
                        }

                        if grouping.canBePrimary(id: ch.channelId) {
                            Button(model.loc(groupingExpanded ? "common_hide" : "feed_group_manage")) {
                                groupingExpanded.toggle()
                                pendingGroupingChoice = nil
                            }
                        }

                        if groupingExpanded {
                            Text(model.loc("feed_group_help"))
                                .font(DialbirdTheme.font(12))
                                .foregroundStyle(.secondary)

                            TextField(model.loc("guide_ctx_backup_search"), text: $groupingSearchQuery)
                                .dialbirdTextFieldStyle()

                                .task(id: GroupingPeerRequest(ch, groupingSearchQuery, st)) {
                                    peers = []
                                    let matches = await GroupingPeerRequest.results(ch, groupingSearchQuery, st)
                                    if !Task.isCancelled { peers = matches }
                                }
                            if peers.isEmpty {
                                Text(model.loc("feed_group_empty"))
                                    .font(DialbirdTheme.font(12))
                                    .foregroundStyle(.secondary)
                            } else {
                                ForEach(peers, id: \.peer.channelId) { entry in
                                    let providerName = providerBySourceId[entry.peer.sourceId] ?? model.loc("provider_health_fallback")
                                    let peerLabel = "\(entry.peer.title) · \(providerName)"
                                    let actionKey: String = {
                                        switch entry.choice {
                                        case .split: return "feed_group_split"
                                        case .merge: return "feed_group_merge"
                                        }
                                    }()
                                    VStack(alignment: .leading, spacing: 6) {
                                        Button(model.loc(actionKey, peerLabel)) {
                                            pendingGroupingReset = false
                                            pendingGroupingChoice = entry.choice
                                        }
                                        if pendingGroupingChoice == entry.choice {
                                            HStack(spacing: 10) {
                                                Button(model.loc("common_cancel")) {
                                                    pendingGroupingChoice = nil
                                                }
                                                .buttonStyle(.bordered)
                                                Button(model.loc("common_confirm")) {
                                                    model.applyChannelGroupingChoice(entry.choice)
                                                    pendingGroupingChoice = nil
                                                    groupingExpanded = false
                                                }
                                                .buttonStyle(.borderedProminent)
                                                .tint(theme.accent)
                                            }
                                        }
                                    }
                                }
                            }
                        }

                        if isManaged {
                            Button(model.loc("feed_group_reset"), role: .destructive) {
                                pendingGroupingChoice = nil
                                pendingGroupingReset = true
                            }
                            if pendingGroupingReset {
                                HStack(spacing: 10) {
                                    Button(model.loc("common_cancel")) {
                                        pendingGroupingReset = false
                                    }
                                    .buttonStyle(.bordered)
                                    Button(model.loc("common_confirm"), role: .destructive) {
                                        model.resetChannelGrouping(channelId: ch.channelId)
                                        pendingGroupingReset = false
                                    }
                                    .buttonStyle(.borderedProminent)
                                }
                            }
                        }
                    }
                }

                if model.store.isChannelOrSourceCatchupCapable(channel: ch, state: st) &&
                    !(st.effectiveParentRules.restricted && st.effectiveParentRules.lockReplays) {
                    Section(model.loc("common_catchup")) {
                        Button(model.loc("guide_synthetic_catchup")) {
                            let nowSec = Int64(Date().timeIntervalSince1970)
                            showChannelOptions = false
                            model.store.playSyntheticCatchup(
                                channel: ch,
                                program: nil,
                                startEpochSec: nowSec - 3600,
                                durationMinutes: 60
                            )
                        }
                    }
                }

                Section {
                    Button(model.loc("guide_ctx_hide_channel"), role: .destructive) {
                        model.store.setChannelHidden(channelId: ch.channelId, hidden: true, title: ch.title)
                        showChannelOptions = false
                    }
                }
            }
            .navigationTitle(model.store.resolveDisplayChannelTitle(channel: ch, state: st))
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button(model.loc("common_close")) { showChannelOptions = false }
                }
            }
        }
    }

    private func scheduleGuideRecording(
        channel ch: ChannelEntity,
        program prog: EpgProgramEntity,
        state st: MainUiState,
        canDispatcharr: Bool
    ) {
        guard !recordingPending, !model.uiState.isMutationRestricted else { return }
        recordingPending = true
        recordingResult = nil
        Task { @MainActor in
            defer { recordingPending = false }
            do {
                let err: String?
                if canDispatcharr {
                    err = try await model.store.scheduleDispatcharrRecording(
                        channel: ch,
                        title: prog.title,
                        startMs: prog.startEpochSec * 1000,
                        endMs: prog.endEpochSec * 1000,
                        prePaddingMin: st.dvrPrePaddingMin,
                        postPaddingMin: st.dvrPostPaddingMin
                    )
                } else {
                    err = try await model.store.addRecording(
                        channel: ch,
                        title: prog.title,
                        startMs: prog.startEpochSec * 1000,
                        endMs: prog.endEpochSec * 1000,
                        prePaddingMin: st.dvrPrePaddingMin,
                        postPaddingMin: st.dvrPostPaddingMin
                    )
                }
                guard st.activeProfile.id == model.uiState.activeProfile.id else { return }
                recordingResult = err.flatMap { $0.isEmpty ? nil : $0 } ?? model.loc("err_recording_scheduled")
            } catch {
                recordingResult = model.loc("err_recording_schedule_failed")
            }
            if !showCompactInspector, let result = recordingResult {
                model.store.showToast(msg: result, action: nil)
            }
        }
    }

    private func scheduleGuideFocusRestore() {
        focusRestoreTask?.cancel()
        focusRestoreTask = Task { @MainActor in
            do {
                try await Task.sleep(nanoseconds: 120_000_000)
            } catch {
                return
            }
            let curSt = model.uiState
            guard !Task.isCancelled, !showChannelOptions, !showCompactInspector,
                  !showKeypadSheet, !showSavedSearchesSheet, !showProviderHealthSheet,
                  !isSearchFieldFocused, !curSt.singlePlayer.isSinglePlayerOpen,
                  lastFilterKey == Self.makeListKey(curSt, query: pendingQuery ?? curSt.directorySearchQuery),
                  let cid = lastChannelFocusRestoreId ?? inspectedChannel?.channelId,
                  let channel = cachedChannel(cid) else { return }
            let geometry = GuideTimelineGeometry()
            let nowSec = Int64(Date().timeIntervalSince1970)
            let start = geometry.windowStart(nowSec: nowSec, offsetSteps: gridOffset(nowSec: nowSec, geometry: geometry))
            if isInspectorSplit && curSt.tvGuideGridMode && curSt.activeSection == .tvGuide,
               loadedGridWindowKey == "\(start)|\(start + geometry.windowDurationSeconds)|\(curSt.epgRevision)|\(curSt.guideMappingRevision)|\(curSt.effectiveParentRules.hash())",
               let key = lastFocusRestoreKey, key.channelId == cid,
               let program = Self.visibleProgram(
                   startSec: key.programStartEpochSec,
                   programs: windowPrograms[cid] ?? programs(curSt, cid),
                   windowStart: start, geometry: geometry
               ) {
                inspectedSearchKey = nil
                inspectedChannel = channel
                inspectedProgram = program
                focusedProgramKey = key
            } else {
                if lastFocusRestoreKey != nil {
                    lastFocusRestoreKey = nil
                    inspectedProgram = nil
                }
                focusedChannelId = cid
            }
        }
    }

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

    private static func makeListKey(_ st: MainUiState, query: String) -> AppleGuideChannelListKey {
        // Opt #5: O(1) catalog/prefs key via monotonic catalogRevision instead of hashing
        // all 50k ChannelEntity rows synchronously on every SwiftUI body evaluation.
        let ftsIds = (query == st.directorySearchQuery) ? st.ftsSearchChannelIds : nil
        return AppleGuideChannelListKey(
            profileId: st.activeProfile.id,
            catalogRevision: st.catalogRevision,
            channelsCount: Int(st.visibleChannelCount),
            favoriteIds: st.favoriteChannelIds,
            section: st.activeSection.name,
            favoritesOnly: st.tvGuideFavoritesOnly,
            replaysOnly: st.activeSection == .tvGuide && st.tvGuideReplaysOnly,
            bucket: st.selectedBucket,
            query: query.trimmingCharacters(in: .whitespacesAndNewlines),
            ftsIds: ftsIds
        )
    }

    private func programSearchKey(_ st: MainUiState, query: String) -> AppleGuideProgramSearchKey {
        AppleGuideProgramSearchKey(
            query: query.trimmingCharacters(in: .whitespacesAndNewlines),
            queryRevision: queryRevision,
            profileId: st.activeProfile.id,
            rules: st.effectiveParentRules,
            epgRevision: st.epgRevision,
            filters: AppleGuideChannelFilters(
                channels: st.visibleChannels,
                prefs: st.channelPrefs,
                favoriteIds: st.favoriteChannelIds,
                section: st.activeSection.name,
                favoritesOnly: st.tvGuideFavoritesOnly,
                replaysOnly: st.activeSection == .tvGuide && st.tvGuideReplaysOnly,
                bucket: st.selectedBucket
            )
        )
    }

    nonisolated private static func computeFilteredChannels(_ st: MainUiState, query: String, ftsIds: Set<String>?) -> [ChannelEntity] {
        // P04: Hoist bridged Kotlin Set/Map once outside the per-channel loop and check cancellation periodically.
        let visible = st.visibleChannels
        let favoritesOnly = (st.activeSection == .favorites || st.tvGuideFavoritesOnly)
        let replaysOnly = st.activeSection == .tvGuide && st.tvGuideReplaysOnly
        let selectedBucket = st.selectedBucket
        let lowerQuery = query.lowercased()
        let hasQuery = !lowerQuery.isEmpty
        let favs: Set<String> = favoritesOnly ? st.favoriteChannelIds : []
        let prefs: [String: ChannelPrefEntity] = (selectedBucket != nil || hasQuery) ? st.channelPrefs : [:]

        var result: [ChannelEntity] = []
        result.reserveCapacity(min(visible.count, 512))
        for (idx, ch) in visible.enumerated() {
            if (idx & 1023) == 0 && Task.isCancelled {
                return []
            }
            if favoritesOnly && !favs.contains(ch.channelId) {
                continue
            }
            if replaysOnly && !ch.hasCatchup {
                continue
            }
            let pref = (selectedBucket != nil || hasQuery) ? prefs[ch.channelId] : nil
            if let bucket = selectedBucket {
                let effectiveGroup: String
                if let customGroup = pref?.customGroup, !customGroup.isEmpty {
                    effectiveGroup = customGroup
                } else {
                    effectiveGroup = ch.bucket
                }
                if effectiveGroup != bucket {
                    continue
                }
            }
            if hasQuery {
                let matched = (ftsIds?.contains(ch.channelId) ?? false)
                    || ch.title.lowercased().contains(lowerQuery)
                    || ch.bucket.lowercased().contains(lowerQuery)
                    || (pref?.customTitle?.lowercased().contains(lowerQuery) ?? false)
                    || (pref?.customGroup?.lowercased().contains(lowerQuery) ?? false)
                if !matched {
                    continue
                }
            }
            result.append(ch)
        }
        return result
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
            if let pos = cachedChannelIndex[id], cachedChannels.indices.contains(pos) {
                visibleById[id] = cachedChannels[pos]
            } else if !cacheCoversAllVisible {
                missing.insert(id)
            }
        }
        guard !missing.isEmpty else { return visibleById }
        for ch in st.visibleChannels {
            if missing.contains(ch.channelId), visibleById[ch.channelId] == nil {
                visibleById[ch.channelId] = ch
                missing.remove(ch.channelId)
                if missing.isEmpty { break }
            }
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
        let prefs: [String: ChannelPrefEntity] = st.selectedBucket != nil ? st.channelPrefs : [:]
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
                      channelPrefs: prefs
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
        return eligibleProgramResults(
            rawResults,
            visibleChannels: st.visibleChannels,
            activeSection: st.activeSection,
            favoriteChannelIds: (st.activeSection == .favorites || st.tvGuideFavoritesOnly) ? st.favoriteChannelIds : [],
            tvGuideFavoritesOnly: st.tvGuideFavoritesOnly,
            tvGuideReplaysOnly: st.activeSection == .tvGuide && st.tvGuideReplaysOnly,
            selectedBucket: st.selectedBucket,
            channelPrefs: st.selectedBucket != nil ? st.channelPrefs : [:]
        )
    }

    static func eligibleProgramResults(
        _ rawResults: [EpgSearchResult],
        state st: MainUiState,
        visibleById: [String: ChannelEntity]
    ) -> [EpgSearchResult] {
        guard !rawResults.isEmpty else { return [] }
        let favs: Set<String> = (st.activeSection == .favorites || st.tvGuideFavoritesOnly) ? st.favoriteChannelIds : []
        let prefs: [String: ChannelPrefEntity] = st.selectedBucket != nil ? st.channelPrefs : [:]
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
                      channelPrefs: prefs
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
        if (activeSection == .favorites || tvGuideFavoritesOnly) && !favoriteChannelIds.contains(ch.channelId) {
            return false
        }
        if activeSection == .tvGuide && tvGuideReplaysOnly && !ch.hasCatchup {
            return false
        }
        if let bucket = selectedBucket {
            let effectiveGroup: String
            if let customGroup = channelPrefs[ch.channelId]?.customGroup, !customGroup.isEmpty {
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

    private func canShowInlinePreview(for st: MainUiState) -> Bool {
        GuideAutoPreviewPolicy.shared.canShowInlinePreview(
            previewInGuideEnabled: st.previewInGuide,
            surfaceMode: (isInspectorSplit && st.tvGuideGridMode && st.activeSection == .tvGuide) ? .guideTimeGrid : .channelList,
            isPhoneCompact: !isInspectorSplit,
            isCompactKeyboardOpen: isSearchFieldFocused,
            isReorderMode: false,
            isCastActive: st.cast.isConnectingOrConnected
        )
    }

    private func activateChannelRow(_ ch: ChannelEntity, currentProgram cur: EpgProgramEntity?, isSelected: Bool, state st: MainUiState) {
        inspectedSearchKey = nil
        inspectedChannel = ch
        inspectedProgram = cur
        let canShowPreview = canShowInlinePreview(for: st)
        if canShowPreview {
            if st.guidePreviewChannelId != ch.channelId && (!st.autoPreviewInGuide || (!st.isTvDevice && focusedChannelId == nil)) {
                manuallyStoppedPreviewId = nil
                model.store.previewChannelInGuide(channel: ch)
            } else {
                model.store.openChannelInSinglePlayer(
                    channel: ch,
                    feedOptions: [],
                    activeFeedIdx: 0,
                    gameId: nil,
                    originTeamKey: nil,
                    guideProgramStartSec: cur.map { KotlinLong(value: $0.startEpochSec) }
                )
            }
        } else if !isInspectorSplit || isSelected {
            if let prevId = st.guidePreviewChannelId, prevId != ch.channelId {
                model.store.stopGuidePreview()
            }
            model.store.openChannelInSinglePlayer(
                channel: ch,
                feedOptions: [],
                activeFeedIdx: 0,
                gameId: nil,
                originTeamKey: nil,
                guideProgramStartSec: cur.map { KotlinLong(value: $0.startEpochSec) }
            )
        } else if let prevId = st.guidePreviewChannelId, prevId != ch.channelId {
            model.store.stopGuidePreview()
        }
    }

    @ViewBuilder
    private func compactChannelListPreviewBar(channel ch: ChannelEntity, state st: MainUiState) -> some View {
        let nowSec = Int64(Date().timeIntervalSince1970)
        let progs = programs(st, ch.channelId)
        let cur = progs.first { $0.startEpochSec <= nowSec && $0.endEpochSec > nowSec }
        let isPreviewing = st.guidePreviewChannelId == ch.channelId

        HStack(spacing: 10) {
            ZStack {
                if isPreviewing {
                    VideoSlotSurface(slotId: 0, engine: model.playbackEngine, aspectMode: .fit)
                } else {
                    ZStack {
                        theme.drawer
                        ChannelLogoBadge(logoUrl: ch.logoUrl, title: ch.title, size: 32)
                    }
                }
            }
            .frame(width: 112, height: 63)
            .clipShape(RoundedRectangle(cornerRadius: 8))
            .overlay(
                RoundedRectangle(cornerRadius: 8)
                    .strokeBorder(isPreviewing ? theme.accentText : theme.borderSubtle, lineWidth: 1.5)
            )

            VStack(alignment: .leading, spacing: 2) {
                Text(model.store.resolveDisplayChannelTitle(channel: ch, state: st))
                    .font(DialbirdTheme.font(12, weight: .bold))
                    .foregroundStyle(theme.accentText)
                    .lineLimit(1)
                Text(cur?.title ?? (ch.bucket.isEmpty ? model.loc("guide_no_schedule_info") : ch.bucket))
                    .font(DialbirdTheme.font(14, weight: .bold))
                    .foregroundStyle(theme.textPrimary)
                    .lineLimit(1)
            }
            .frame(maxWidth: .infinity, alignment: .leading)

            Button(model.loc("guide_watch_live")) {
                model.store.openChannelInSinglePlayer(
                    channel: ch,
                    feedOptions: [],
                    activeFeedIdx: 0,
                    gameId: nil,
                    originTeamKey: nil,
                    guideProgramStartSec: cur.map { KotlinLong(value: $0.startEpochSec) }
                )
            }
            .buttonStyle(.borderedProminent)
            .tint(theme.liveGreen)

            if st.guidePreviewChannelId != nil {
                Button {
                    manuallyStoppedPreviewId = st.guidePreviewChannelId
                    model.store.stopGuidePreview()
                } label: {
                    Image(systemName: "xmark")
                        .font(.system(size: 13, weight: .bold))
                        .padding(6)
                }
                .buttonStyle(.bordered)
                .accessibilityLabel(model.loc("a11y_stop_preview"))
            }
        }
        .padding(.horizontal, 14)
        .padding(.vertical, 8)
        .background(theme.drawer.overlay(alignment: .bottom) { Divider().overlay(theme.cardDivider) })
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

    private func cachedChannel(_ channelId: String) -> ChannelEntity? {
        guard let position = cachedChannelIndex[channelId], cachedChannels.indices.contains(position) else { return nil }
        return cachedChannels[position]
    }

    private func currentInspectedChannel(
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
           }), programs(state, channel.channelId).contains(program) {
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

    @ViewBuilder
    private func guideToolbarButtons(_ st: MainUiState, hiddenChannelCount: Int) -> some View {
        if isInspectorSplit && st.activeSection == .tvGuide {
            Button {
                cancelReplayReturn()
                model.store.setTvGuideGridMode(gridMode: !st.tvGuideGridMode)
            } label: {
                DialbirdPill(
                    title: st.tvGuideGridMode
                        ? model.loc("guide_time_grid_mode", fallback: "Time Grid")
                        : model.loc("guide_list_mode", fallback: "List"),
                    isSelected: st.tvGuideGridMode,
                    icon: st.tvGuideGridMode ? "rectangle.grid.1x2" : "list.bullet"
                )
            }
            .buttonStyle(.dialbirdPillFocus)
        }

        if !st.isMutationRestricted && st.enabledChannelCount > 0 {
            Button {
                showGroupsSheet = true
            } label: {
                let grpTitle = st.hiddenGroups.isEmpty
                    ? model.loc("browse_groups")
                    : model.loc("browse_groups_hidden_count", Int64(st.hiddenGroups.count))
                DialbirdPill(title: grpTitle, isSelected: showGroupsSheet, icon: "line.3.horizontal.decrease.circle")
            }
            .buttonStyle(.dialbirdPillFocus)
        }

        if !st.isMutationRestricted && hiddenChannelCount > 0 {
            Button {
                showHiddenChannelsSheet = true
            } label: {
                DialbirdPill(
                    title: "\(model.loc("common_show")) (\(hiddenChannelCount))",
                    isSelected: showHiddenChannelsSheet,
                    icon: "eye.slash"
                )
            }
            .buttonStyle(.dialbirdPillFocus)
        }

        if !st.effectiveParentRules.restricted && st.sources.contains(where: { $0.enabled }) {
            let healthSummary = providerHealthIndicator(st)
            Button {
                showProviderHealthSheet = true
            } label: {
                DialbirdPill(
                    title: healthSummary.label,
                    isSelected: healthSummary.hasIssue,
                    icon: healthSummary.icon
                )
            }
            .buttonStyle(.dialbirdPillFocus)
        }

        Button {
            withAnimation(.easeInOut(duration: 0.18)) {
                translucentOverlay.toggle()
            }
        } label: {
            DialbirdPill(
                title: model.loc("guide_overlay_mode"),
                isSelected: translucentOverlay,
                icon: "rectangle.on.rectangle.angled"
            )
        }
        .buttonStyle(.dialbirdPillFocus)

        Button {
            keypadDigits = ""
            showKeypadSheet = true
        } label: {
            DialbirdPill(title: model.loc("guide_keypad_jump"), icon: "number")
        }
        .buttonStyle(.dialbirdPillFocus)

        Button {
            model.store.syncEpgOnlyNow()
        } label: {
            DialbirdPill(title: model.loc("common_refresh"), icon: "arrow.clockwise")
        }
        .buttonStyle(.dialbirdPillFocus)
    }

    private func handleProgramMatchTap(_ displayedHit: EpgSearchResult) {
        let st = model.uiState
        let query = (pendingQuery ?? st.directorySearchQuery).trimmingCharacters(in: .whitespacesAndNewlines)
        guard let snap = programSearchSnapshot,
              snap.key.query == query,
              snap.key.queryRevision == queryRevision,
              snap.key.profileId == st.activeProfile.id,
              snap.key.rules == st.effectiveParentRules,
              snap.key.epgRevision == st.epgRevision else { return }
        let hits = Self.eligibleProgramResults(snap.hits, state: st)
        guard let hit = hits.first(where: {
            $0.channel.channelId == displayedHit.channel.channelId && $0.program == displayedHit.program
        }) else { return }
        let wasSame = inspectedChannel?.channelId == hit.channel.channelId &&
            inspectedProgram?.startEpochSec == hit.program.startEpochSec
        inspectedChannel = hit.channel
        inspectedProgram = hit.program
        inspectedSearchKey = snap.key
        // An airing can end while the results are on screen. Decide at tap time.
        let playback = AppleGuideProgramActionEligibility.evaluate(
            channel: hit.channel, program: hit.program, nowSec: Int64(Date().timeIntervalSince1970),
            dvrAvailable: false, isMutationRestricted: st.isMutationRestricted,
            replaysLocked: st.effectiveParentRules.restricted && st.effectiveParentRules.lockReplays
        )
        if playback.isLive && (!isInspectorSplit || wasSame) {
            model.store.openChannelInSinglePlayer(
                channel: hit.channel,
                feedOptions: [],
                activeFeedIdx: 0,
                gameId: nil,
                originTeamKey: nil,
                guideProgramStartSec: KotlinLong(value: hit.program.startEpochSec)
            )
        } else if playback.canPlayCatchup && (!isInspectorSplit || wasSame) {
            model.store.openCatchupProgram(
                channel: hit.channel,
                program: hit.program,
                gameId: nil,
                originTeamKey: nil,
                startOver: false,
                overrideStartPositionMs: PlaybackConstants.shared.TIME_UNSET
            )
        } else if !isInspectorSplit {
            if let prevId = st.guidePreviewChannelId, prevId != hit.channel.channelId {
                model.store.stopGuidePreview()
            }
            showCompactInspector = true
        } else if let prevId = st.guidePreviewChannelId, prevId != hit.channel.channelId {
            model.store.stopGuidePreview()
        }
    }

    private func setSearchQuery(_ query: String) {
        guard query != (pendingQuery ?? model.uiState.directorySearchQuery) else { return }
        activeSavedSearch = nil
        pendingQuery = query == model.uiState.directorySearchQuery ? nil : query
        queryRevision &+= 1
        programSearchSnapshot = nil
        model.store.setDirectorySearchQuery(q: query)
    }

    @MainActor
    private func refreshProgramSearch(taskKey: AppleGuideProgramSearchTaskKey, savedSearch: SavedGuideSearch?) async {
        guard !Task.isCancelled else { return }
        programSearchSnapshot = nil
        if let savedSearch {
            guard savedSearch.valid() else { return }
            let hits = await model.runSavedGuideSearch(savedSearch, limit: 150)
            let current = model.uiState
            let currentQuery = (pendingQuery ?? current.directorySearchQuery).trimmingCharacters(in: .whitespacesAndNewlines)
            guard !Task.isCancelled,
                  current.activeProfile.id == taskKey.profileId,
                  current.epgRevision == taskKey.epgRevision,
                  queryRevision == taskKey.queryRevision,
                  currentQuery == taskKey.query,
                  activeSavedSearch == savedSearch else { return }
            let snapKey = programSearchKey(current, query: currentQuery)
            programSearchSnapshot = AppleGuideProgramSearchSnapshot(key: snapKey, hits: hits)
            return
        }
        guard taskKey.query.count >= 2 else { return }
        do {
            try await Task.sleep(nanoseconds: 150_000_000)
            let combined = try await ApplePlaybackState.shared.searchFilteredGuide(store: model.store, query: taskKey.query)
            let hits = combined.programHits
            let liveHits = combined.liveNowHits
            let current = model.uiState
            let currentQuery = (pendingQuery ?? current.directorySearchQuery).trimmingCharacters(in: .whitespacesAndNewlines)
            guard !Task.isCancelled,
                  current.activeProfile.id == taskKey.profileId,
                  current.epgRevision == taskKey.epgRevision,
                  queryRevision == taskKey.queryRevision,
                  currentQuery == taskKey.query,
                  activeSavedSearch == nil else { return }
            let snapKey = programSearchKey(current, query: currentQuery)
            programSearchSnapshot = AppleGuideProgramSearchSnapshot(key: snapKey, hits: hits, liveNowHits: liveHits)
        } catch {
            return
        }
    }

    private func isChannelCurrentlyPlaying(_ ch: ChannelEntity, state st: MainUiState) -> Bool {
        if st.singlePlayer.isSinglePlayerOpen && st.singlePlayer.activeChannelId == ch.channelId {
            return true
        }
        if st.previewInGuide && st.guidePreviewChannelId == ch.channelId {
            return true
        }
        return false
    }

    @ViewBuilder
    private func playingBadgeView() -> some View {
        HStack(spacing: 3) {
            Image(systemName: "play.fill")
                .font(.system(size: 8, weight: .bold))
            Text(model.loc("guide_playing_now"))
                .font(DialbirdTheme.font(10, weight: .bold))
        }
        .padding(.horizontal, 6)
        .padding(.vertical, 2)
        .background(Capsule().fill(theme.liveGreen.opacity(0.22)))
        .foregroundStyle(theme.liveGreen)
    }

    @ViewBuilder
    private func followedMatchesStrip(_ st: MainUiState) -> some View {
        let tz = DialbirdTimeFormatter.resolvedTimeZone(useDeviceLocal: st.useDeviceLocalTimezone, manualId: st.manualTimezoneId)
        ScrollView(.horizontal, showsIndicators: false) {
            HStack(spacing: 8) {
                Label(model.loc("guide_followed_upcoming"), systemImage: "bell.badge.fill")
                    .font(DialbirdTheme.font(12, weight: .bold))
                    .foregroundStyle(theme.accentText)
                let keyedMatches = Array(st.upcomingFollowedMatches.prefix(8)).map { match in
                    (id: "\(match.ruleId)|\(match.channelId)|\(match.startEpochSec)", match: match)
                }
                ForEach(keyedMatches, id: \.id) { entry in
                    let match = entry.match
                    Button {
                        if let ch = st.allEnabledChannels.first(where: { $0.channelId == match.channelId }) {
                            model.store.openChannelInSinglePlayer(
                                channel: ch,
                                feedOptions: [],
                                activeFeedIdx: 0,
                                gameId: nil,
                                originTeamKey: nil,
                                guideProgramStartSec: KotlinLong(value: match.startEpochSec)
                            )
                        }
                    } label: {
                        let clock = DialbirdTimeFormatter.formatClockTime(epochSec: match.startEpochSec, use24Hour: st.use24HourTime, timeZone: tz, locale: model.activeLocale)
                        DialbirdPill(title: "\(match.programTitle) · \(match.channelTitle) · \(clock)", isSelected: false)
                    }
                    .buttonStyle(.dialbirdPillFocus)
                }
            }
            .padding(.horizontal, 18)
            .padding(.vertical, 8)
        }
        .background(theme.cardFocused.opacity(0.65))
    }

    @ViewBuilder
    private func keypadJumpSheet(_ st: MainUiState) -> some View {
        NavigationStack {
            VStack(spacing: 16) {
                Text(keypadDigits.isEmpty ? "—" : keypadDigits)
                    .font(DialbirdTheme.font(34, weight: .bold).monospacedDigit())
                    .foregroundStyle(theme.textPrimary)
                    .frame(maxWidth: .infinity)
                    .padding(.vertical, 14)
                    .background(RoundedRectangle(cornerRadius: 12).fill(theme.card))

                let rows: [[String]] = [
                    ["1", "2", "3"],
                    ["4", "5", "6"],
                    ["7", "8", "9"],
                    ["C", "0", "⌫"]
                ]
                ForEach(rows, id: \.self) { row in
                    HStack(spacing: 12) {
                        ForEach(row, id: \.self) { key in
                            Button {
                                switch key {
                                case "C":
                                    keypadDigits = ""
                                case "⌫":
                                    if !keypadDigits.isEmpty { keypadDigits.removeLast() }
                                default:
                                    if keypadDigits.count < 6 { keypadDigits.append(key) }
                                }
                            } label: {
                                Text(key)
                                    .font(DialbirdTheme.font(20, weight: .bold))
                                    .frame(maxWidth: .infinity, minHeight: 48)
                                    .background(RoundedRectangle(cornerRadius: 10).fill(theme.pillIdle))
                                    .foregroundStyle(theme.textPrimary)
                            }
                            .buttonStyle(.dialbirdFocus(cornerRadius: 10))
                        }
                    }
                }

                Button(model.loc("guide_keypad_tune")) {
                    let entry = keypadDigits
                    showKeypadSheet = false
                    _ = model.store.jumpToChannelNumber(numberStr: entry)
                }
                .buttonStyle(.borderedProminent)
                .tint(theme.accent)
                .disabled(keypadDigits.isEmpty)
            }
            .padding(20)
            .navigationTitle(model.loc("guide_keypad_title"))
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button(model.loc("common_close")) { showKeypadSheet = false }
                }
            }
        }
    }

    private func providerHealthIndicator(_ st: MainUiState) -> (label: String, icon: String, hasIssue: Bool) {
        let enabledSources = st.sources.filter { $0.enabled }
        let snapshots = model.providerHealthBySource
        var hasError = st.guideHealth.shouldShowBanner
        var lowestReliability: Int?
        for src in enabledSources {
            if !src.lastSyncError.isEmpty { hasError = true }
            if let gh = st.guideHealthBySource[src.id], !gh.lastGuideError.isEmpty { hasError = true }
            if let health = snapshots[src.id] {
                if let check = health.check,
                   (check.status == .inactive || check.status == .failed || check.status == .timeout) {
                    hasError = true
                }
                if let rel = health.reliability?.intValue {
                    lowestReliability = min(lowestReliability ?? rel, rel)
                    if rel < 80 { hasError = true }
                }
            }
        }
        let baseTitle = model.loc("provider_health_title")
        if let rel = lowestReliability {
            return ("\(baseTitle) · \(rel)%", hasError ? "exclamationmark.triangle.fill" : "checkmark.shield.fill", hasError)
        }
        return (baseTitle, hasError ? "exclamationmark.triangle.fill" : "heart.text.square", hasError)
    }

    @ViewBuilder
    private func savedGuideSearchSheet(_ st: MainUiState, currentTerm: String) -> some View {
        SavedGuideSearchSheetView(
            initialTerm: currentTerm,
            selected: activeSavedSearch,
            onRun: { chosen in
                activeSavedSearch = chosen
                pendingQuery = chosen.query == model.uiState.directorySearchQuery ? nil : chosen.query
                queryRevision &+= 1
                programSearchSnapshot = nil
                model.store.setDirectorySearchQuery(q: chosen.query)
                showSavedSearchesSheet = false
            },
            onRemoved: {
                activeSavedSearch = nil
                queryRevision &+= 1
                programSearchSnapshot = nil
                showSavedSearchesSheet = false
            },
            onDismiss: {
                showSavedSearchesSheet = false
            }
        )
    }

    @ViewBuilder
    private func providerHealthSheet(_ st: MainUiState) -> some View {
        ProviderHealthSheet()
    }

    private func sectionHeading(_ section: NavSection) -> String {
        switch section {
        case .favorites: return model.loc("nav_favorites")
        case .allChannels: return model.loc("nav_all_channels")
        default: return model.loc("nav_tv_guide")
        }
    }
}

private struct SavedGuideSearchSheetView: View {
    @Environment(AppModel.self) private var model
    @Environment(\.dialbirdTheme) private var theme

    let initialTerm: String
    let selected: SavedGuideSearch?
    let onRun: (SavedGuideSearch) -> Void
    let onRemoved: () -> Void
    let onDismiss: () -> Void

    @State private var name: String = ""
    @State private var query: String = ""
    @State private var category: String = ""
    @State private var time: GuideSearchTime = .any
    @State private var excludeRecorded: Bool = false
    @State private var failed = false
    @State private var didInit = false

    var body: some View {
        let entries = model.savedGuideSearches()
        let trimmedName = name.trimmingCharacters(in: .whitespacesAndNewlines)
        let trimmedQuery = query.trimmingCharacters(in: .whitespacesAndNewlines)
        let replacing = entries.first { $0.name.caseInsensitiveCompare(trimmedName) == .orderedSame }
        let maxCount = Int(SavedGuideSearches.Companion.shared.MAX_COUNT)
        let isFull = entries.count >= maxCount && replacing == nil
        let isValid = !trimmedName.isEmpty && !trimmedQuery.isEmpty && trimmedName.count <= 40 && trimmedQuery.count <= 100 && category.count <= 40

        NavigationStack {
            Form {
                if !entries.isEmpty {
                    Section(model.loc("guide_saved_searches")) {
                        ScrollView(.horizontal, showsIndicators: false) {
                            HStack(spacing: 8) {
                                ForEach(entries, id: \.name) { entry in
                                    Button {
                                        if model.canUseSavedGuideSearches {
                                            onRun(entry)
                                        }
                                    } label: {
                                        DialbirdPill(title: entry.name, isSelected: selected == entry, icon: "magnifyingglass")
                                    }
                                    .buttonStyle(.dialbirdPillFocus)
                                }
                            }
                            .padding(.vertical, 4)
                        }
                    }
                }

                Section {
                    TextField(model.loc("guide_search_name"), text: Binding(
                        get: { name },
                        set: { name = String($0.prefix(40)) }
                    ))
                    .dialbirdTextFieldStyle()

                    TextField(model.loc("guide_search_input_label"), text: Binding(
                        get: { query },
                        set: { query = String($0.prefix(100)) }
                    ))
                    .dialbirdTextFieldStyle()

                    TextField(model.loc("guide_search_category"), text: Binding(
                        get: { category },
                        set: { category = String($0.prefix(40)) }
                    ))
                    .dialbirdTextFieldStyle()

                    ScrollView(.horizontal, showsIndicators: false) {
                        HStack(spacing: 8) {
                            ForEach([GuideSearchTime.any, .weeknights, .weekends], id: \.self) { slot in
                                Button {
                                    time = slot
                                } label: {
                                    DialbirdPill(title: timeLabel(slot), isSelected: time == slot)
                                }
                                .buttonStyle(.dialbirdPillFocus)
                            }
                        }
                        .padding(.vertical, 2)
                    }

                    Toggle(model.loc("guide_search_skip_dvr"), isOn: $excludeRecorded)
                }

                Section {
                    let infoKey: String = {
                        if failed { return "guide_search_error" }
                        if isFull { return "guide_search_full" }
                        return "guide_search_info"
                    }()
                    Text(model.loc(infoKey))
                        .font(DialbirdTheme.font(12))
                        .foregroundStyle(failed ? theme.error : .secondary)

                    Button(model.loc(replacing != nil ? "guide_search_update" : "common_save")) {
                        let ok = model.saveGuideSearch(
                            name: trimmedName,
                            query: trimmedQuery,
                            category: category.trimmingCharacters(in: .whitespacesAndNewlines),
                            time: time,
                            excludeRecorded: excludeRecorded
                        )
                        if ok {
                            let refreshed = model.savedGuideSearches()
                            if let saved = refreshed.first(where: { $0.name.caseInsensitiveCompare(trimmedName) == .orderedSame }) ?? refreshed.first {
                                onRun(saved)
                            } else {
                                onDismiss()
                            }
                        } else {
                            failed = true
                        }
                    }
                    .buttonStyle(.borderedProminent)
                    .tint(theme.accent)
                    .disabled(!isValid || isFull)

                    if let replacing, replacing == selected {
                        Button(model.loc("common_delete"), role: .destructive) {
                            if model.removeGuideSearch(replacing) {
                                onRemoved()
                            } else {
                                failed = true
                            }
                        }
                    }
                }
            }
            .navigationTitle(model.loc("guide_saved_searches"))
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button(model.loc("common_close")) { onDismiss() }
                }
            }
            .onAppear {
                guard !didInit else { return }
                didInit = true
                if let selected {
                    name = selected.name
                    query = selected.query
                    category = selected.category
                    time = selected.time
                    excludeRecorded = selected.excludeRecorded
                } else {
                    query = String(initialTerm.prefix(100))
                }
            }
        }
    }

    private func timeLabel(_ slot: GuideSearchTime) -> String {
        switch slot {
        case .weeknights: return model.loc("guide_search_weeknights")
        case .weekends: return model.loc("guide_search_weekends")
        default: return model.loc("guide_search_any_time")
        }
    }
}

private struct AppleGroupsSheet: View {
    private struct GroupRow: Identifiable {
        let name: String
        let folded: String
        let count: Int
        var id: String { name }
    }

    @Environment(AppModel.self) private var model
    @Environment(\.dialbirdTheme) private var theme
    @Environment(\.dismiss) private var dismiss

    @State private var searchQuery = ""
    @State private var undoSnapshot: [String: GroupPrefEntity]?
    @State private var cachedRows: [GroupRow] = []
    @State private var isLoading = true

    var body: some View {
        let st = model.uiState
        let q = searchQuery.trimmingCharacters(in: .whitespacesAndNewlines)
        let filteredRows = q.isEmpty ? cachedRows : cachedRows.filter { $0.name.localizedCaseInsensitiveContains(q) }
        let filteredNames = filteredRows.map(\.name)
        let foldedHidden = Set(st.hiddenGroups.map { CatalogSortPolicy.shared.foldGroupKey(raw: $0) })
        let maxPrefs = Int(ConfigBackupCodec.shared.MAX_GROUP_PREFS)
        let overLimit = st.groupPrefs.count > maxPrefs || (cachedRows.count > maxPrefs && st.hiddenGroups.count > maxPrefs)
        let cacheKey = "\(st.catalogRevision)|\(st.enabledChannelCount)"

        NavigationStack {
            List {
                Section {
                    TextField(model.loc("browse_groups_search_placeholder"), text: $searchQuery)
                        .dialbirdTextFieldStyle()
                    HStack(spacing: 8) {
                        Button(model.loc("browse_groups_all_on")) {
                            undoSnapshot = st.groupPrefs
                            model.store.setGroupsHidden(groupKeys: Set(filteredNames), hidden: false)
                        }
                        .buttonStyle(.bordered)
                        .disabled(filteredNames.isEmpty || st.isMutationRestricted)

                        Button(model.loc("browse_groups_all_off")) {
                            undoSnapshot = st.groupPrefs
                            model.store.setGroupsHidden(groupKeys: Set(filteredNames), hidden: true)
                        }
                        .buttonStyle(.bordered)
                        .disabled(filteredNames.isEmpty || st.isMutationRestricted)

                        Button(model.loc("common_undo")) {
                            if let snap = undoSnapshot {
                                undoSnapshot = nil
                                model.store.restoreGroupPrefsSnapshot(snapshot: snap)
                            }
                        }
                        .buttonStyle(.borderedProminent)
                        .tint(theme.accent)
                        .disabled(undoSnapshot == nil || st.isMutationRestricted)
                    }
                    if overLimit {
                        Text(model.loc("browse_groups_limit_warning", Int64(maxPrefs)))
                            .font(.caption)
                            .foregroundStyle(theme.error)
                    }
                }
                Section {
                    if isLoading && cachedRows.isEmpty {
                        ProgressView().frame(maxWidth: .infinity)
                    } else {
                        ForEach(filteredRows) { row in
                            let isHidden = foldedHidden.contains(row.folded)
                            Toggle(isOn: Binding(
                                get: { !isHidden },
                                set: { _ in
                                    undoSnapshot = st.groupPrefs
                                    model.store.toggleGroupHidden(groupKey: row.name)
                                }
                            )) {
                                HStack {
                                    Text(row.name)
                                    Spacer()
                                    Text("\(row.count)")
                                        .foregroundStyle(.secondary)
                                }
                            }
                            .disabled(st.isMutationRestricted)
                        }
                    }
                }
            }
            .navigationTitle(model.loc("browse_channel_groups"))
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button(model.loc("common_done")) { dismiss() }
                }
            }
            .task(id: cacheKey) {
                let snapshotBox = UncheckedSendable(value: st)
                let worker = Task.detached(priority: .userInitiated) { () -> [GroupRow] in
                    let prefs = snapshotBox.value.channelPrefs
                    var map: [String: Int] = [:]
                    for (idx, ch) in snapshotBox.value.allEnabledChannels.enumerated() {
                        if (idx & 1023) == 0 && Task.isCancelled { return [] }
                        let raw = prefs[ch.channelId]?.customGroup?.trimmingCharacters(in: .whitespacesAndNewlines)
                        let grp = (raw?.isEmpty == false ? raw! : ch.bucket)
                        if !grp.isEmpty { map[grp, default: 0] += 1 }
                    }
                    return map.keys.sorted().map { name in
                        GroupRow(
                            name: name,
                            folded: CatalogSortPolicy.shared.foldGroupKey(raw: name),
                            count: map[name] ?? 0
                        )
                    }
                }
                let rows = await withTaskCancellationHandler {
                    await worker.value
                } onCancel: {
                    worker.cancel()
                }
                guard !Task.isCancelled else { return }
                cachedRows = rows
                isLoading = false
            }
        }
    }
}

private struct AppleHiddenChannelsSheet: View {
    private struct HiddenRow: Identifiable {
        let channelId: String
        let title: String
        let bucket: String
        var id: String { channelId }
    }

    @Environment(AppModel.self) private var model
    @Environment(\.dialbirdTheme) private var theme
    @Environment(\.dismiss) private var dismiss

    @State private var hiddenRows: [HiddenRow] = []
    @State private var isLoading = true

    var body: some View {
        let st = model.uiState
        let cacheKey = "\(st.catalogRevision)|\(st.enabledChannelCount)"

        NavigationStack {
            List {
                if !hiddenRows.isEmpty {
                    Section {
                        Button(model.loc("guide_show_all_channels")) {
                            guard !model.uiState.isMutationRestricted else { return }
                            for row in hiddenRows {
                                model.store.setChannelHidden(channelId: row.channelId, hidden: false, title: row.title)
                            }
                            hiddenRows = []
                        }
                        .disabled(st.isMutationRestricted)
                    }
                }
                Section {
                    if isLoading && hiddenRows.isEmpty {
                        ProgressView().frame(maxWidth: .infinity)
                    } else if hiddenRows.isEmpty {
                        Text(model.loc("guide_no_channels_title"))
                            .foregroundStyle(.secondary)
                    } else {
                        ForEach(hiddenRows) { row in
                            HStack(spacing: 12) {
                                VStack(alignment: .leading, spacing: 2) {
                                    Text(row.title)
                                        .foregroundStyle(theme.textPrimary)
                                    if !row.bucket.isEmpty {
                                        Text(row.bucket)
                                            .font(.caption)
                                            .foregroundStyle(.secondary)
                                    }
                                }
                                Spacer()
                                Button(model.loc("common_show")) {
                                    guard !model.uiState.isMutationRestricted else { return }
                                    model.store.setChannelHidden(channelId: row.channelId, hidden: false, title: row.title)
                                    hiddenRows.removeAll { $0.channelId == row.channelId }
                                }
                                .buttonStyle(.bordered)
                                .disabled(st.isMutationRestricted)
                            }
                        }
                    }
                }
            }
            .navigationTitle(model.loc("guide_show_all_channels"))
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button(model.loc("common_done")) { dismiss() }
                }
            }
            .task(id: cacheKey) {
                let snapshotBox = UncheckedSendable(value: st)
                let worker = Task.detached(priority: .userInitiated) { () -> [HiddenRow] in
                    let prefs = snapshotBox.value.channelPrefs
                    let hiddenIds = Set(prefs.compactMap { $0.value.hidden ? $0.key : nil })
                    guard !hiddenIds.isEmpty else { return [] }
                    var found: [HiddenRow] = []
                    for (idx, ch) in snapshotBox.value.allEnabledChannels.enumerated() {
                        if (idx & 1023) == 0 && Task.isCancelled { return [] }
                        if hiddenIds.contains(ch.channelId) {
                            let custom = prefs[ch.channelId]?.customTitle?.trimmingCharacters(in: .whitespacesAndNewlines)
                            let title = (custom?.isEmpty == false ? custom! : ch.title)
                            found.append(HiddenRow(channelId: ch.channelId, title: title, bucket: ch.bucket))
                        }
                    }
                    return found.sorted { $0.title.localizedCaseInsensitiveCompare($1.title) == .orderedAscending }
                }
                let rows = await withTaskCancellationHandler {
                    await worker.value
                } onCancel: {
                    worker.cancel()
                }
                guard !Task.isCancelled else { return }
                hiddenRows = rows
                isLoading = false
            }
        }
    }
}
