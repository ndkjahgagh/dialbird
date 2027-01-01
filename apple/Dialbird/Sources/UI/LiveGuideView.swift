import SwiftUI
import DialbirdCore

extension EpgSearchResult {
    var guideMatchKey: AppleGuideProgramFocusKey {
        AppleGuideProgramFocusKey(channelId: channel.channelId, programStartEpochSec: program.startEpochSec)
    }
}

struct PendingInferredEndRecording: Identifiable {
    let channel: ChannelEntity
    let program: EpgProgramEntity
    let canDispatcharr: Bool
    var id: String { "\(channel.channelId):\(program.startEpochSec):\(program.endEpochSec)" }
}

struct LiveGuideView: View {
    @State var paneWidth: CGFloat = 0
    #if os(tvOS)
    @ScaledMetric(relativeTo: .body) var guideRowHeight: CGFloat = 84
    #else
    @ScaledMetric(relativeTo: .body) var guideRowHeight: CGFloat = 58
    #endif
    @State var recordingPending = false
    @State var recordingResult: String?
    @State var pendingInferredEndRecording: PendingInferredEndRecording? = nil
    @State var peers: [(peer: ChannelEntity, choice: AppleChannelGroupingChoice)] = []
    @State var canArchiveCatchup = false

    @Environment(AppModel.self) var model
    @Environment(\.dialbirdTheme) var theme
    @Environment(\.horizontalSizeClass) private var hSizeClass
    @Environment(\.scenePhase) private var scenePhase
    @State var guideNowSec = Int64(Date().timeIntervalSince1970)

    @State var inspectedChannel: ChannelEntity?
    @State var inspectedProgram: EpgProgramEntity?
    @State var pendingQuery: String?
    @State var queryRevision: UInt64 = 0
    @State var activeSavedSearch: SavedGuideSearch?
    @State var windowPrograms: [String: [EpgProgramEntity]] = [:]
    @State var loadedGridWindowKey: String = ""
    @State var gridAnchorIndex: Int = 0
    @State var readyReplayWindow: AppleGuideWindowLoad?
    @State var showSavedSearchesSheet = false
    @State var showProviderHealthSheet = false
    @State var showGroupsSheet = false
    @State var showHiddenChannelsSheet = false
    @State var programSearchSnapshot: AppleGuideProgramSearchSnapshot?
    @State var inspectedSearchKey: AppleGuideProgramSearchKey?
    @State var showChannelOptions = false
    @State var showCompactInspector = false
    @State var showKeypadSheet = false
    @State var keypadDigits = ""
    @State var translucentOverlay = false
    @State var customTitleInput = ""
    @State var customGroupInput = ""
    @State var customEpgTvgIdInput = ""
    @State var channelEpgOffsetInput: Int = 0
    @State var backupSearchQuery = ""
    @State var backupCandidates: [ChannelEntity] = []
    @State var groupingExpanded = false
    @State var groupingSearchQuery = ""
    @State var pendingGroupingChoice: AppleChannelGroupingChoice?
    @State var pendingGroupingReset = false
    @State var focusAnchorSec: Int64?
    @State var cachedChannels: [ChannelEntity] = []
    @State var cachedChannelIndex: [String: Int] = [:]
    @State var channelListRevision: UInt64 = 0
    @State var hasComputedChannels = false
    @State var lastFilterKey: AppleGuideChannelListKey?
    @State var manuallyStoppedPreviewId: String?
    @State private var requestedPreviewId: String?
    @State var lastFocusRestoreKey: AppleGuideProgramFocusKey?
    @State var lastChannelFocusRestoreId: String?
    @State var focusRestoreTask: Task<Void, Never>?
    @FocusState var focusedChannelId: String?
    @FocusState var focusedProgramKey: AppleGuideProgramFocusKey?
    @FocusState var isSearchFieldFocused: Bool

    static func shouldStopPreview(active: String?, requested: String?, focus: String) -> Bool {
        // The shared store can be hydrating the channel or checking its rating
        // before it publishes an active preview. Stop cancels that job too.
        if let requested, requested != focus { return true }
        return active.map { $0 != focus } ?? false
    }

    private func previewFocusChanged(to id: String) {
        if id != manuallyStoppedPreviewId { manuallyStoppedPreviewId = nil }
        if Self.shouldStopPreview(active: model.currentState.guidePreviewChannelId, requested: requestedPreviewId, focus: id) {
            requestedPreviewId = nil
            model.store.stopGuidePreview()
        }
    }

    var isInspectorSplit: Bool {
        #if os(tvOS)
        return true
        #else
        return hSizeClass == .regular && paneWidth >= 980
        #endif
    }

    var body: some View {
        // A-PERF-1: Subscribe strictly to catalog + EPG + tvOS shell slices instead of monolithic `uiState`.
        let _ = model.catalogSlice
        let _ = model.epgSlice
        let _ = model.shellSlice.isTvDevice
        let st = model.currentState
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
            listKey: searchScopeKey,
            hiddenUnhealthy: filterKey.hiddenUnhealthy
        )
        let displayed = cachedChannels
        let activeSearchSnap: AppleGuideProgramSearchSnapshot? = {
            guard let snap = programSearchSnapshot,
                  snap.key.query == searchTaskKey.query,
                  snap.key.queryRevision == searchTaskKey.queryRevision,
                  snap.key.profileId == st.activeProfile.id,
                  snap.key.rules == st.effectiveParentRules,
                  snap.key.hiddenUnhealthy == searchTaskKey.hiddenUnhealthy,
                  snap.key.epgRevision == st.epgRevision else {
                return nil
            }
            return snap
        }()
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
        let previewFocus = focusedProgramKey?.channelId ?? focusedChannelId
        let dwellTargetId: String? = (
            canShowPreview &&
            st.autoPreviewInGuide &&
            !st.singlePlayer.isSinglePlayerOpen &&
            !showCompactInspector &&
            !showChannelOptions &&
            !showKeypadSheet &&
            !showSavedSearchesSheet &&
            !showProviderHealthSheet
        ) ? previewFocus.flatMap({ $0 != manuallyStoppedPreviewId ? $0 : nil }) : nil
        let dwellKey = ApplePreviewDwellKey(
            targetChannelId: dwellTargetId,
            autoPreviewEnabled: st.autoPreviewInGuide,
            previewEnabled: canShowPreview,
            singlePlayerOpen: st.singlePlayer.isSinglePlayerOpen,
            castBusy: st.cast.isConnectingOrConnected
        )

        let scaffold = guideContentScaffold(
            state: st,
            query: query,
            displayed: displayed,
            eligibleLiveNow: eligibleLiveNow,
            eligiblePrograms: eligiblePrograms,
            currentInspection: currentInspection,
            selectedChannel: selectedChannel,
            canShowPreview: canShowPreview,
            previewFocus: previewFocus
        )
        let withFocus = applyGuideFocusObservers(
            scaffold,
            state: st,
            filterKey: filterKey,
            displayedCount: displayed.count,
            canShowPreview: canShowPreview,
            dwellKey: dwellKey
        )
        let withLifecycle = applyGuideLifecycleTasks(
            withFocus,
            state: st,
            query: query,
            filterKey: filterKey,
            searchTaskKey: searchTaskKey,
            currentInspection: currentInspection
        )
        applyGuideSheetsAndAlerts(
            withLifecycle,
            state: st,
            query: query,
            currentInspection: currentInspection
        )
    }

    @ViewBuilder
    private func guideContentScaffold(
        state st: MainUiState,
        query: String,
        displayed: [ChannelEntity],
        eligibleLiveNow: [LiveNowSearchHit],
        eligiblePrograms: [EpgSearchResult],
        currentInspection: ChannelEntity?,
        selectedChannel: ChannelEntity?,
        canShowPreview: Bool,
        previewFocus: String?
    ) -> some View {
        DialbirdHeaderLayout(reserved: guideRowHeight + 128) {
            guideToolbar(st, query: query, displayedCount: displayed.count)

            if st.guideHealth.shouldShowBanner {
                guideHealthBanner(st.guideHealth)
            }

            if !st.upcomingFollowedMatches.isEmpty {
                followedMatchesStrip(st)
            }

            if !isInspectorSplit,
               canShowPreview,
               ((st.autoPreviewInGuide && (st.isTvDevice || previewFocus != nil) && previewFocus != manuallyStoppedPreviewId) || st.guidePreviewChannelId != nil),
               !displayed.isEmpty,
               !showCompactInspector,
               !showChannelOptions,
               !showKeypadSheet,
               let compactPreviewCh = st.guidePreviewChannelId.flatMap({ pid in cachedChannel(pid) }) ?? selectedChannel ?? displayed.first {
                compactChannelListPreviewBar(channel: compactPreviewCh, state: st)
            }
        } content: {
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
                            #if os(tvOS)
                            .focusSection()
                            #endif
                            .frame(width: 340)
                            .background(translucentOverlay ? theme.drawer.opacity(0.76) : theme.drawer)
                    }
                }
            } else if st.tvGuideGridMode && st.activeSection == .tvGuide {
                // A-PARITY-1: Enable Time Grid on iPhone and Split-View iPad.
                epgTimeGridPane(displayed, liveNowMatches: eligibleLiveNow, programMatches: eligiblePrograms, state: st, selectedId: selectedChannel?.channelId)
                    .frame(maxWidth: .infinity, maxHeight: .infinity)
            } else {
                channelListPane(displayed, liveNowMatches: eligibleLiveNow, programMatches: eligiblePrograms, state: st, selectedId: selectedChannel?.channelId)
            }
        }
        .background {
            GeometryReader { bounds in
                Color.clear.onChange(of: bounds.size.width, initial: true) { _, width in paneWidth = width }
            }
        }
    }

    private func applyGuideFocusObservers<Content: View>(
        _ content: Content,
        state st: MainUiState,
        filterKey: AppleGuideChannelListKey,
        displayedCount: Int,
        canShowPreview: Bool,
        dwellKey: ApplePreviewDwellKey
    ) -> some View {
        let previewWatchKey: String? = st.guidePreviewChannelId.map {
            "\($0)|\(canShowPreview)|\(displayedCount)|\(filterKey.query)|\(st.activeSection.name)|\(st.tvGuideFavoritesOnly)|\(st.tvGuideReplaysOnly)|\(st.selectedBucket ?? "")"
        }
        return content
            .onChange(of: focusedChannelId) { previous, fid in
                guard let fid else { return }
                previewFocusChanged(to: fid)
                let curSt = model.currentState
                guard let ch = cachedChannel(fid) else { return }
                if previous != nil, let request = replayReturn(curSt), fid != request.target.channelId {
                    cancelReplayReturn()
                }
                focusRestoreTask?.cancel()
                lastChannelFocusRestoreId = fid
                lastFocusRestoreKey = nil
                if curSt.isTvDevice || (curSt.previewInGuide && curSt.autoPreviewInGuide) {
                    let nowSec = Int64(Date().timeIntervalSince1970)
                    let curProg = AppleModelBuilders.shared.nowAndNextProgram(state: curSt, channelId: ch.channelId, nowSec: nowSec).current
                    inspectedSearchKey = nil
                    inspectedChannel = ch
                    inspectedProgram = curProg
                }
            }
            .onChange(of: focusedProgramKey) { previous, pKey in
                guard let pKey else { return }
                let curSt = model.currentState
                if previous != nil, let request = replayReturn(curSt), request.target != pKey {
                    cancelReplayReturn()
                }
                focusRestoreTask?.cancel()
                previewFocusChanged(to: pKey.channelId)
                if pKey.programStartEpochSec == AppleGuideProgramFocusKey.emptyRow {
                    inspectedSearchKey = nil
                    inspectedChannel = cachedChannel(pKey.channelId)
                    inspectedProgram = nil
                    lastFocusRestoreKey = nil
                    lastChannelFocusRestoreId = pKey.channelId
                    // Keep focusAnchorSec so the next scheduled row stays at the same time.
                    return
                }
                let geometry = activeGridGeometry
                let nowSec = Int64(Date().timeIntervalSince1970)
                let tz = DialbirdTimeFormatter.resolvedTimeZone(useDeviceLocal: curSt.useDeviceLocalTimezone, manualId: curSt.manualTimezoneId)
                let wStart = geometry.windowStart(nowSec: nowSec, offsetSteps: gridOffset(nowSec: nowSec, geometry: geometry, timeZone: tz), timeZone: tz)
                let wEnd = wStart + geometry.windowDurationSeconds
                let progList = windowPrograms[pKey.channelId]
                    ?? AppleModelBuilders.shared.programsInWindowForChannel(
                        state: curSt, channelId: pKey.channelId, windowStartSec: wStart, windowEndSec: wEnd
                    )
                if curSt.isTvDevice {
                    let move = Self.anchoredFocus(
                        pKey, previous: pKey == lastFocusRestoreKey ? nil : previous, anchorSec: focusAnchorSec,
                        programs: progList,
                        windowStart: wStart,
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
                guard let ch = cachedChannel(pKey.channelId) else { return }
                inspectedSearchKey = nil
                inspectedChannel = ch
                inspectedProgram = progList.first { $0.startEpochSec == pKey.programStartEpochSec }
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
                      targetId != model.currentState.guidePreviewChannelId,
                      let ch = cachedChannel(targetId) else {
                    return
                }
                do {
                    try await Task.sleep(nanoseconds: 750_000_000)
                } catch {
                    return
                }
                guard !Task.isCancelled else { return }
                let cur = model.currentState
                guard canShowInlinePreview(for: cur),
                      cur.autoPreviewInGuide,
                      !cur.singlePlayer.isSinglePlayerOpen,
                      !showCompactInspector,
                      !showChannelOptions,
                      !showKeypadSheet,
                      !showSavedSearchesSheet,
                      !showProviderHealthSheet,
                      (focusedProgramKey?.channelId ?? focusedChannelId) == ch.channelId,
                      manuallyStoppedPreviewId != ch.channelId,
                      cur.guidePreviewChannelId != ch.channelId else {
                    return
                }
                let nowSec = Int64(Date().timeIntervalSince1970)
                inspectedSearchKey = nil
                inspectedChannel = ch
                if focusedProgramKey == nil {
                    inspectedProgram = AppleModelBuilders.shared.nowAndNextProgram(state: cur, channelId: ch.channelId, nowSec: nowSec).current
                }
                requestedPreviewId = ch.channelId
                model.store.previewChannelInGuide(channel: ch)
            }
            .task(id: previewWatchKey) {
                if let prevId = model.currentState.guidePreviewChannelId,
                   (!canShowPreview || cachedChannel(prevId) == nil) {
                    model.store.stopGuidePreview()
                }
            }
            .onChange(of: showKeypadSheet) { _, open in
                if open { model.store.stopGuidePreview() }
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
                   let prevId = model.currentState.guidePreviewChannelId,
                   inspectedChannel?.channelId != prevId {
                    model.store.stopGuidePreview()
                } else if wasOpen && !open {
                    scheduleGuideFocusRestore()
                }
            }
    }

    private func applyGuideLifecycleTasks<Content: View>(
        _ content: Content,
        state st: MainUiState,
        query: String,
        filterKey: AppleGuideChannelListKey,
        searchTaskKey: AppleGuideProgramSearchTaskKey,
        currentInspection: ChannelEntity?
    ) -> some View {
        content
            .task(id: scenePhase) {
                guard scenePhase == .active else { return }
                while !Task.isCancelled {
                    let now = Int64(Date().timeIntervalSince1970)
                    guideNowSec = now
                    try? await Task.sleep(nanoseconds: UInt64(60 - now % 60) * 1_000_000_000)
                }
            }
            .onChange(of: st.isMutationRestricted) { _, restricted in
                if restricted {
                    showChannelOptions = false
                    showSavedSearchesSheet = false
                    showHiddenChannelsSheet = false
                    activeSavedSearch = nil
                    pendingInferredEndRecording = nil
                }
            }
            .onChange(of: st.activeProfile.id) { _, _ in
                pendingQuery = nil
                recordingResult = nil
                pendingInferredEndRecording = nil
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
                if !model.currentState.singlePlayer.isSinglePlayerOpen { model.guideWindowStartSec = nil }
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
            .task(id: filterKey) {
                let snapshotBox = UncheckedSendable(value: st)
                let q = filterKey.query
                let ftsIds = (query == st.directorySearchQuery) ? st.ftsSearchChannelIds : nil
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
                    cachedChannels = computedBox.value.channels
                    cachedChannelIndex = computedBox.value.index
                    lastFilterKey = filterKey
                    channelListRevision &+= 1
                    hasComputedChannels = true
                }
            }
            .onChange(of: currentInspection == nil) { _, isEmpty in
                if isEmpty {
                    showCompactInspector = false
                    showChannelOptions = false
                }
            }
    }

    private func applyGuideSheetsAndAlerts<Content: View>(
        _ content: Content,
        state st: MainUiState,
        query: String,
        currentInspection: ChannelEntity?
    ) -> some View {
        let inferredEndBinding = Binding<Bool>(
            get: { pendingInferredEndRecording != nil },
            set: { if !$0 { pendingInferredEndRecording = nil } }
        )
        return content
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
                AppleGroupsSheet().id(st.activeProfile.id)
            }
            .sheet(isPresented: $showHiddenChannelsSheet) {
                AppleHiddenChannelsSheet().id(st.activeProfile.id)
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
                } else {
                    Color.clear.onAppear { showCompactInspector = false }
                }
            }
            .sheet(isPresented: $showChannelOptions) {
                if !st.isMutationRestricted, let ch = currentInspection {
                    channelOptionsSheet(channel: ch, state: st)
                } else {
                    Color.clear.onAppear { showChannelOptions = false }
                }
            }
            .alert(
                model.loc("guide_inferred_end_record_title"),
                isPresented: inferredEndBinding,
                presenting: pendingInferredEndRecording
            ) { pending in
                Button(model.loc("guide_inferred_end_record_extra_pad_btn")) {
                    let extraPad: Int32 = max(model.currentState.dvrPostPaddingMin, 30)
                    pendingInferredEndRecording = nil
                    scheduleGuideRecording(
                        channel: pending.channel,
                        program: pending.program,
                        state: model.currentState,
                        canDispatcharr: pending.canDispatcharr,
                        postPaddingOverride: extraPad
                    )
                }
                Button(model.loc("guide_inferred_end_record_default_btn")) {
                    pendingInferredEndRecording = nil
                    scheduleGuideRecording(
                        channel: pending.channel,
                        program: pending.program,
                        state: model.currentState,
                        canDispatcharr: pending.canDispatcharr,
                        postPaddingOverride: nil
                    )
                }
                Button(model.loc("common_cancel"), role: .cancel) {
                    pendingInferredEndRecording = nil
                }
            } message: { pending in
                Text(model.loc("guide_inferred_end_record_body", pending.program.title))
            }
    }

    @ViewBuilder
    private func guideToolbar(_ st: MainUiState, query: String, displayedCount: Int) -> some View {
        // A-PERF-2: Count hidden channels in Kotlin without bridging channelPrefs Map to Swift.
        let hiddenChannelCount = Int(AppleModelBuilders.shared.hiddenChannelCount(state: st))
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
                    DialbirdShelf {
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
                        get: { pendingQuery ?? model.currentState.directorySearchQuery },
                        set: setSearchQuery
                    )
                )
                .focused($isSearchFieldFocused)
                .dialbirdTextFieldStyle()
            }

            DialbirdShelf {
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

            DialbirdShelf {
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
        let heldIds = model.catalogSlice.heldGuideSourceIds
        HStack(spacing: 12) {
            Image(systemName: "exclamationmark.triangle.fill")
                .foregroundStyle(theme.warning)
            VStack(alignment: .leading, spacing: 2) {
                let bannerText: String = {
                    if health.hasHeldGuideFeed {
                        return health.heldGuideSummary.isEmpty ? model.loc("err_guide_shrank") : health.heldGuideSummary
                    }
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
            if health.hasHeldGuideFeed && !heldIds.isEmpty && !model.shellSlice.isMutationRestricted {
                Button(model.loc("guide_health_accept_reduced_btn")) {
                    Task {
                        for sourceId in heldIds {
                            await model.acceptHeldGuideFeed(sourceId: sourceId)
                        }
                    }
                }
                .buttonStyle(.dialbirdPrimary)
                .tint(theme.accent)
            }
            Button(model.loc("guide_health_retry_btn")) {
                model.store.syncEpgOnlyNow()
            }
            .buttonStyle(.bordered)
        }
        .padding(.horizontal, 18)
        .padding(.vertical, 10)
        .background(theme.cardFocused)
    }

    @ViewBuilder
    func channelListPane(_ channels: [ChannelEntity], liveNowMatches: [LiveNowSearchHit], programMatches: [EpgSearchResult], state st: MainUiState, selectedId: String?) -> some View {
        let pending = replayReturn(st).map {
            AppleGuideListReturn(request: $0, destination: replayDestination($0, state: st))
        }
        ScrollViewReader { proxy in
            channelListContent(channels, liveNowMatches: liveNowMatches, programMatches: programMatches, state: st, selectedId: selectedId)
                .task(id: pending) {
                    guard let pending, pending.request == replayReturn(model.currentState) else { return }
                    if pending.destination == .unavailable { cancelReplayReturn() }
                    guard case .row = pending.destination, !channels.isEmpty else { return }
                    let id = pending.request.target.channelId
                    proxy.scrollTo(AppleGuideListAnchor(channelId: id), anchor: .center)
                    await Task.yield()
                    guard !Task.isCancelled, pending.request == replayReturn(model.currentState),
                          !isSearchFieldFocused, !showCompactInspector, !showChannelOptions,
                          let channel = cachedChannel(id) else { return }
                    inspectedSearchKey = nil
                    inspectedChannel = channel
                    inspectedProgram = nil
                    lastFocusRestoreKey = nil
                    lastChannelFocusRestoreId = id
                    focusedChannelId = id
                    cancelReplayReturn()
                }
        }
    }

    @ViewBuilder
    private func channelListContent(_ channels: [ChannelEntity], liveNowMatches: [LiveNowSearchHit], programMatches: [EpgSearchResult], state st: MainUiState, selectedId: String?) -> some View {
        let nowSec = guideNowSec
        let tz = DialbirdTimeFormatter.resolvedTimeZone(useDeviceLocal: st.useDeviceLocalTimezone, manualId: st.manualTimezoneId)

        ScrollView {
            LazyVStack(spacing: 8) {
                if !liveNowMatches.isEmpty {
                    Text("\(model.loc("search_live_now_section")) (\(liveNowMatches.count))")
                        .font(DialbirdTheme.font(12, weight: .bold))
                        .foregroundStyle(theme.liveGreen)
                        .frame(maxWidth: .infinity, alignment: .leading)
                    ForEach(liveNowMatches, id: \.channel.channelId) { hit in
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
                                            QualityTagBadge(channel: ch)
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

                if !programMatches.isEmpty {
                    Text(model.loc("guide_showing_epg_matches", Int64(programMatches.count)))
                        .font(DialbirdTheme.font(12, weight: .semibold))
                        .foregroundStyle(theme.accentText)
                        .frame(maxWidth: .infinity, alignment: .leading)
                    ForEach(programMatches, id: \.guideMatchKey) { hit in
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
                                        Text("\(displayTitle) · \(DialbirdTimeFormatter.programWindow(startSec: hit.program.startEpochSec, endSec: hit.program.endEpochSec, use24Hour: st.use24HourTime, timeZone: tz, locale: model.activeLocale))")
                                            .font(DialbirdTheme.font(12))
                                            .foregroundStyle(theme.textMuted)
                                            .lineLimit(3)
                                            .multilineTextAlignment(.leading)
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
                        // A-PERF-3: Bridge only current+next program pair instead of all 7 days per row.
                        let nowNext = AppleModelBuilders.shared.nowAndNextProgram(state: st, channelId: ch.channelId, nowSec: nowSec)
                        let cur = nowNext.current
                        let next = nowNext.next
                        let isFav = favoriteIds.contains(ch.channelId)
                        let isSelected = (ch.channelId == selectedId)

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
                                                QualityTagBadge(channel: ch)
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
                        .id(AppleGuideListAnchor(channelId: ch.channelId))
                    }
                }
            }
            .padding(16)
        }
    }

    func canShowInlinePreview(for st: MainUiState) -> Bool {
        GuideAutoPreviewPolicy.shared.canShowInlinePreview(
            previewInGuideEnabled: st.previewInGuide,
            surfaceMode: (st.tvGuideGridMode && st.activeSection == .tvGuide) ? .guideTimeGrid : .channelList,
            isPhoneCompact: !isInspectorSplit,
            isCompactKeyboardOpen: isSearchFieldFocused,
            isReorderMode: false,
            isCastActive: st.cast.isConnectingOrConnected
        )
    }

    func activateChannelRow(_ ch: ChannelEntity, currentProgram cur: EpgProgramEntity?, isSelected: Bool, state st: MainUiState) {
        inspectedSearchKey = nil
        inspectedChannel = ch
        inspectedProgram = cur
        let canShowPreview = canShowInlinePreview(for: st)
        if canShowPreview {
            if st.guidePreviewChannelId != ch.channelId && (!st.autoPreviewInGuide || (!st.isTvDevice && focusedChannelId == nil)) {
                manuallyStoppedPreviewId = nil
                requestedPreviewId = ch.channelId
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

    func scheduleGuideFocusRestore() {
        focusRestoreTask?.cancel()
        focusRestoreTask = Task { @MainActor in
            do {
                try await Task.sleep(nanoseconds: 120_000_000)
            } catch {
                return
            }
            let curSt = model.currentState
            guard !Task.isCancelled, !showChannelOptions, !showCompactInspector,
                  !showKeypadSheet, !showSavedSearchesSheet, !showProviderHealthSheet,
                  !isSearchFieldFocused, !curSt.singlePlayer.isSinglePlayerOpen,
                  lastFilterKey == Self.makeListKey(curSt, query: pendingQuery ?? curSt.directorySearchQuery),
                  let cid = lastChannelFocusRestoreId ?? inspectedChannel?.channelId,
                  let channel = cachedChannel(cid) else { return }
            let geometry = activeGridGeometry
            let nowSec = Int64(Date().timeIntervalSince1970)
            let tz = DialbirdTimeFormatter.resolvedTimeZone(useDeviceLocal: curSt.useDeviceLocalTimezone, manualId: curSt.manualTimezoneId)
            let start = geometry.windowStart(nowSec: nowSec, offsetSteps: gridOffset(nowSec: nowSec, geometry: geometry, timeZone: tz), timeZone: tz)
            let end = start + geometry.windowDurationSeconds
            let fallbackProgs = AppleModelBuilders.shared.programsInWindowForChannel(
                state: curSt, channelId: cid, windowStartSec: start, windowEndSec: end
            )
            if curSt.tvGuideGridMode && curSt.activeSection == .tvGuide,
               loadedGridWindowKey == "\(start)|\(end)|\(curSt.epgRevision)|\(curSt.guideMappingRevision)|\(curSt.effectiveParentRules.hash())",
               let key = lastFocusRestoreKey, key.channelId == cid,
               let program = Self.visibleProgram(
                   startSec: key.programStartEpochSec,
                   programs: windowPrograms[cid] ?? fallbackProgs,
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

    @ViewBuilder
    private func guideToolbarButtons(_ st: MainUiState, hiddenChannelCount: Int) -> some View {
        // A-PARITY-1: Allow switching between Time Grid and List on iPhone, iPad, and tvOS.
        if st.activeSection == .tvGuide {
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

    func handleProgramMatchTap(_ displayedHit: EpgSearchResult) {
        let st = model.currentState
        let query = (pendingQuery ?? st.directorySearchQuery).trimmingCharacters(in: .whitespacesAndNewlines)
        guard let snap = programSearchSnapshot,
              snap.key.query == query,
              snap.key.queryRevision == queryRevision,
              snap.key.profileId == st.activeProfile.id,
              snap.key.rules == st.effectiveParentRules,
              snap.key.hiddenUnhealthy == (st.showUnhealthyFeeds ? [] : st.unhealthyChannelIds),
              snap.key.epgRevision == st.epgRevision else { return }
        let wanted = Set(snap.hits.map { $0.channel.channelId })
        let visibleById = Self.resolveVisibleChannelsById(
            wantedIds: wanted,
            state: st,
            cachedChannels: cachedChannels,
            cachedChannelIndex: cachedChannelIndex,
            cacheCoversAllVisible: false
        )
        let hits = Self.eligibleProgramResults(snap.hits, state: st, visibleById: visibleById)
        guard let hit = hits.first(where: {
            $0.channel.channelId == displayedHit.channel.channelId && $0.program == displayedHit.program
        }) else { return }
        let wasSame = inspectedChannel?.channelId == hit.channel.channelId &&
            inspectedProgram?.startEpochSec == hit.program.startEpochSec
        inspectedChannel = hit.channel
        inspectedProgram = hit.program
        inspectedSearchKey = snap.key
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
        guard query != (pendingQuery ?? model.currentState.directorySearchQuery) else { return }
        activeSavedSearch = nil
        pendingQuery = query == model.currentState.directorySearchQuery ? nil : query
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
            let current = model.currentState
            let currentQuery = (pendingQuery ?? current.directorySearchQuery).trimmingCharacters(in: .whitespacesAndNewlines)
            guard !Task.isCancelled,
                  current.activeProfile.id == taskKey.profileId,
                  current.epgRevision == taskKey.epgRevision,
                  queryRevision == taskKey.queryRevision,
                  currentQuery == taskKey.query,
                  activeSavedSearch == savedSearch else { return }
            let snapKey = programSearchKey(current, query: currentQuery)
            guard snapKey.hiddenUnhealthy == taskKey.hiddenUnhealthy else { return }
            programSearchSnapshot = AppleGuideProgramSearchSnapshot(key: snapKey, hits: hits)
            return
        }
        guard taskKey.query.count >= 2 else { return }
        do {
            try await Task.sleep(nanoseconds: 150_000_000)
            let combined = try await ApplePlaybackState.shared.searchFilteredGuide(store: model.store, query: taskKey.query)
            let hits = combined.programHits
            let liveHits = combined.liveNowHits
            let current = model.currentState
            let currentQuery = (pendingQuery ?? current.directorySearchQuery).trimmingCharacters(in: .whitespacesAndNewlines)
            guard !Task.isCancelled,
                  current.activeProfile.id == taskKey.profileId,
                  current.epgRevision == taskKey.epgRevision,
                  queryRevision == taskKey.queryRevision,
                  currentQuery == taskKey.query,
                  activeSavedSearch == nil else { return }
            let snapKey = programSearchKey(current, query: currentQuery)
            guard snapKey.hiddenUnhealthy == taskKey.hiddenUnhealthy else { return }
            programSearchSnapshot = AppleGuideProgramSearchSnapshot(key: snapKey, hits: hits, liveNowHits: liveHits)
        } catch {
            return
        }
    }

    func isChannelCurrentlyPlaying(_ ch: ChannelEntity, state st: MainUiState) -> Bool {
        if st.singlePlayer.isSinglePlayerOpen && st.singlePlayer.activeChannelId == ch.channelId {
            return true
        }
        if st.previewInGuide && st.guidePreviewChannelId == ch.channelId {
            return true
        }
        return false
    }

    @ViewBuilder
    func playingBadgeView() -> some View {
        HStack(spacing: 3) {
            Image(systemName: "play.fill")
                .font(.system(size: 8, weight: .bold))
            Text(model.loc("guide_playing_now"))
                .font(DialbirdTheme.font(10, weight: .bold))
        }
        .padding(.horizontal, 6)
        .padding(.vertical, 2)
        .background(Capsule().fill(theme.liveGreen.opacity(0.22)))
        .foregroundStyle(theme.playingBadgeText)
    }

    @ViewBuilder
    private func followedMatchesStrip(_ st: MainUiState) -> some View {
        let tz = DialbirdTimeFormatter.resolvedTimeZone(useDeviceLocal: st.useDeviceLocalTimezone, manualId: st.manualTimezoneId)
        DialbirdShelf {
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
                        // A-PERF-2: O(1) lookup via DialbirdStore instead of bridging 40k allEnabledChannels.
                        if let ch = model.store.lookupEnabledChannelById(channelId: match.channelId) {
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

    private func sectionHeading(_ section: NavSection) -> String {
        switch section {
        case .favorites: return model.loc("nav_favorites")
        case .allChannels: return model.loc("nav_all_channels")
        default: return model.loc("nav_tv_guide")
        }
    }
}
