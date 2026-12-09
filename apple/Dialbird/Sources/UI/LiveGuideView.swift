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

    func results(for currentKey: AppleGuideProgramSearchKey) -> [EpgSearchResult] {
        key == currentKey ? hits : []
    }
}

private struct AppleGuideChannelListKey: Equatable {
    let filters: AppleGuideChannelFilters
    let query: String
    let ftsIds: Set<String>?
}

private struct ApplePreviewDwellKey: Equatable {
    let targetChannelId: String?
    let autoPreviewEnabled: Bool
    let previewEnabled: Bool
    let singlePlayerOpen: Bool
    let castBusy: Bool
}

struct LiveGuideView: View {
    @Environment(AppModel.self) private var model
    @Environment(\.dialbirdTheme) private var theme
    @Environment(\.horizontalSizeClass) private var hSizeClass

    @State private var inspectedChannel: ChannelEntity?
    @State private var inspectedProgram: EpgProgramEntity?
    @State private var pendingQuery: String?
    @State private var queryRevision: UInt64 = 0
    @State private var programSearchSnapshot: AppleGuideProgramSearchSnapshot?
    @State private var inspectedSearchKey: AppleGuideProgramSearchKey?
    @State private var showChannelOptions = false
    @State private var showCompactInspector = false
    @State private var showKeypadSheet = false
    @State private var keypadDigits = ""
    @State private var translucentOverlay = false
    @State private var customTitleInput = ""
    @State private var customGroupInput = ""
    @State private var cachedChannels: [ChannelEntity] = []
    @State private var lastFilterKey: AppleGuideChannelListKey?
    @State private var manuallyStoppedPreviewId: String?
    @FocusState private var focusedChannelId: String?
    @FocusState private var isSearchFieldFocused: Bool

    private var isInspectorSplit: Bool {
        #if os(tvOS)
        return true
        #else
        return hSizeClass == .regular
        #endif
    }

    var body: some View {
        let st = model.uiState
        let query = pendingQuery ?? st.directorySearchQuery
        let searchKey = programSearchKey(st, query: query)
        let filterKey = AppleGuideChannelListKey(
            filters: searchKey.filters,
            query: searchKey.query,
            ftsIds: query == st.directorySearchQuery ? st.ftsSearchChannelIds : nil
        )
        let displayed = (lastFilterKey == filterKey) ? cachedChannels : Self.computeFilteredChannels(st, key: filterKey)
        let eligiblePrograms = Self.eligibleProgramResults(programSearchSnapshot?.results(for: searchKey) ?? [], state: st)
        let currentInspection = currentInspectedChannel(state: st, displayed: displayed, searchKey: searchKey)
        let selectedChannel = currentInspection ?? displayed.first
        let canShowPreview = canShowInlinePreview(for: st)
        let dwellTargetId: String? = (
            canShowPreview &&
            st.autoPreviewInGuide &&
            !st.singlePlayer.isSinglePlayerOpen &&
            !showCompactInspector &&
            !showChannelOptions &&
            !showKeypadSheet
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
               let compactPreviewCh = st.guidePreviewChannelId.flatMap({ pid in displayed.first { $0.channelId == pid } }) ?? selectedChannel ?? displayed.first {
                compactChannelListPreviewBar(channel: compactPreviewCh, state: st)
            }

            if isInspectorSplit {
                HStack(spacing: 0) {
                    if st.tvGuideGridMode && st.activeSection == .tvGuide {
                        epgTimeGridPane(displayed, programMatches: eligiblePrograms, state: st, selectedId: selectedChannel?.channelId)
                            .frame(maxWidth: .infinity, maxHeight: .infinity)
                    } else {
                        channelListPane(displayed, programMatches: eligiblePrograms, state: st, selectedId: selectedChannel?.channelId)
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
                channelListPane(displayed, programMatches: eligiblePrograms, state: st, selectedId: selectedChannel?.channelId)
            }
        }
        .onChange(of: focusedChannelId) { _, fid in
            if let fid, fid != manuallyStoppedPreviewId {
                manuallyStoppedPreviewId = nil
            }
            let curSt = model.uiState
            guard let fid,
                  let ch = displayed.first(where: { $0.channelId == fid }) else {
                return
            }
            if curSt.isTvDevice || (curSt.previewInGuide && curSt.autoPreviewInGuide) {
                let nowSec = Int64(Date().timeIntervalSince1970)
                inspectedSearchKey = nil
                inspectedChannel = ch
                inspectedProgram = (curSt.epgByChannelId[ch.channelId] ?? []).first { $0.startEpochSec <= nowSec && $0.endEpochSec > nowSec }
            }
        }
        .task(id: dwellKey) {
            guard let targetId = dwellKey.targetChannelId,
                  dwellKey.previewEnabled,
                  dwellKey.autoPreviewEnabled,
                  !dwellKey.singlePlayerOpen,
                  !dwellKey.castBusy,
                  targetId != manuallyStoppedPreviewId,
                  targetId != model.uiState.guidePreviewChannelId,
                  let ch = displayed.first(where: { $0.channelId == targetId }) else {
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
                  focusedChannelId == ch.channelId,
                  manuallyStoppedPreviewId != ch.channelId,
                  cur.guidePreviewChannelId != ch.channelId else {
                return
            }
            let nowSec = Int64(Date().timeIntervalSince1970)
            inspectedSearchKey = nil
            inspectedChannel = ch
            inspectedProgram = (cur.epgByChannelId[ch.channelId] ?? []).first { $0.startEpochSec <= nowSec && $0.endEpochSec > nowSec }
            model.store.previewChannelInGuide(channel: ch)
        }
        .task(id: st.guidePreviewChannelId.map { "\($0)|\(canShowPreview)|\(displayed.count)|\(filterKey.query)|\(st.activeSection.name)|\(st.tvGuideFavoritesOnly)|\(st.tvGuideReplaysOnly)|\(st.selectedBucket ?? "")" }) {
            if let prevId = model.uiState.guidePreviewChannelId,
               (!canShowPreview || !displayed.contains(where: { $0.channelId == prevId })) {
                model.store.stopGuidePreview()
            }
        }
        .onChange(of: showKeypadSheet) { _, open in
            if open {
                model.store.stopGuidePreview()
            }
        }
        .onChange(of: showChannelOptions) { _, open in
            if open {
                model.store.stopGuidePreview()
            }
        }
        .onChange(of: showCompactInspector) { _, open in
            if open,
               let prevId = model.uiState.guidePreviewChannelId,
               inspectedChannel?.channelId != prevId {
                model.store.stopGuidePreview()
            }
        }
        .onChange(of: st.isMutationRestricted) { _, restricted in
            if restricted {
                showChannelOptions = false
            }
        }
        .onDisappear {
            model.store.stopGuidePreview()
        }
        .onChange(of: st.directorySearchQuery) { _, storedQuery in
            if pendingQuery == storedQuery { pendingQuery = nil }
        }
        .onChange(of: searchKey) { _, currentKey in
            if let inspectedSearchKey, inspectedSearchKey != currentKey {
                self.inspectedSearchKey = nil
                inspectedChannel = nil
                inspectedProgram = nil
                showCompactInspector = false
                showChannelOptions = false
            }
        }
        .task(id: searchKey) {
            await refreshProgramSearch(searchKey)
        }
        .background {
            if translucentOverlay {
                Rectangle().fill(.ultraThinMaterial).ignoresSafeArea()
            }
        }
        .sheet(isPresented: $showKeypadSheet) {
            keypadJumpSheet(st)
        }
        .task(id: filterKey) {
            let snapshot = st
            let computed = await Task.detached(priority: .userInitiated) {
                Self.computeFilteredChannels(snapshot, key: filterKey)
            }.value
            if !Task.isCancelled {
                cachedChannels = computed
                lastFilterKey = filterKey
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
        VStack(alignment: .leading, spacing: 10) {
            HStack(spacing: 12) {
                Text(sectionHeading(st.activeSection))
                    .font(DialbirdTheme.font(22, weight: .bold))
                    .foregroundStyle(theme.textPrimary)

                Spacer()

                Text("\(displayedCount)")
                    .font(DialbirdTheme.font(13, weight: .semibold))
                    .foregroundStyle(theme.accentText)

                if isInspectorSplit && st.activeSection == .tvGuide {
                    Button {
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
                    .buttonStyle(.plain)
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
                .buttonStyle(.plain)

                Button {
                    keypadDigits = ""
                    showKeypadSheet = true
                } label: {
                    DialbirdPill(title: model.loc("guide_keypad_jump"), icon: "number")
                }
                .buttonStyle(.plain)

                Button {
                    model.store.syncEpgOnlyNow()
                } label: {
                    DialbirdPill(title: model.loc("common_refresh"), icon: "arrow.clockwise")
                }
                .buttonStyle(.plain)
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

                if !query.isEmpty {
                    Button(model.loc("common_clear")) {
                        setSearchQuery("")
                    }
                    .buttonStyle(.bordered)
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
                .buttonStyle(.plain)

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
                    .buttonStyle(.plain)
                }
            }

            ScrollView(.horizontal, showsIndicators: false) {
                HStack(spacing: 8) {
                    Button {
                        model.store.selectBucket(bucket: nil)
                    } label: {
                        DialbirdPill(title: model.loc("guide_show_all_channels"), isSelected: st.selectedBucket == nil)
                    }
                    .buttonStyle(.plain)

                    ForEach(st.buckets, id: \.self) { bucket in
                        Button {
                            model.store.selectBucket(bucket: bucket)
                        } label: {
                            DialbirdPill(title: bucket, isSelected: st.selectedBucket == bucket)
                        }
                        .buttonStyle(.plain)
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
                Text(health.errorSummary.isEmpty ? model.loc("guide_health_stale_title") : health.errorSummary)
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

    @ViewBuilder
    private func epgTimeGridPane(_ channels: [ChannelEntity], programMatches: [EpgSearchResult], state st: MainUiState, selectedId: String?) -> some View {
        let nowSec = Int64(Date().timeIntervalSince1970)
        let windowStart = (nowSec / 1800) * 1800
        let slotSeconds: Int64 = 1800
        let slotCount = 6
        let slotWidth: CGFloat = 170
        let windowEnd = windowStart + Int64(slotCount) * slotSeconds
        let totalGridWidth = slotWidth * CGFloat(slotCount)
        let tz = DialbirdTimeFormatter.resolvedTimeZone(useDeviceLocal: st.useDeviceLocalTimezone, manualId: st.manualTimezoneId)

        if channels.isEmpty {
            channelListPane(channels, programMatches: programMatches, state: st, selectedId: selectedId)
        } else {
            VStack(spacing: 0) {
                if !programMatches.isEmpty {
                    ScrollView(.horizontal, showsIndicators: false) {
                        HStack(spacing: 10) {
                            ForEach(Array(programMatches.enumerated()), id: \.offset) { _, hit in
                                Button {
                                    handleProgramMatchTap(hit, nowSec: nowSec)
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
                                        Text("\(DialbirdTimeFormatter.formatClockTime(epochSec: hit.program.startEpochSec, use24Hour: st.use24HourTime, timeZone: tz)) – \(DialbirdTimeFormatter.formatClockTime(epochSec: hit.program.endEpochSec, use24Hour: st.use24HourTime, timeZone: tz))")
                                            .font(DialbirdTheme.font(10))
                                            .foregroundStyle(theme.textMuted)
                                    }
                                    .padding(10)
                                    .frame(width: 220, alignment: .leading)
                                    .background(theme.drawer)
                                    .clipShape(RoundedRectangle(cornerRadius: 10, style: .continuous))
                                }
                                .buttonStyle(.plain)
                            }
                        }
                        .padding(.horizontal, 14)
                        .padding(.vertical, 8)
                    }
                    Divider().overlay(theme.cardDivider)
                }

                ScrollView([.vertical, .horizontal]) {
                LazyVStack(alignment: .leading, spacing: 6) {
                    // Time Header Row
                    HStack(spacing: 0) {
                        Text(model.loc("nav_tv_guide"))
                            .font(DialbirdTheme.font(12, weight: .bold))
                            .foregroundStyle(theme.textMuted)
                            .frame(width: 210, alignment: .leading)
                            .padding(.horizontal, 10)

                        ForEach(0..<slotCount, id: \.self) { idx in
                            let t = windowStart + Int64(idx) * slotSeconds
                            Text(DialbirdTimeFormatter.formatClockTime(epochSec: t, use24Hour: st.use24HourTime, timeZone: tz))
                                .font(DialbirdTheme.font(12, weight: .semibold))
                                .foregroundStyle(theme.accentText)
                                .frame(width: slotWidth, alignment: .leading)
                                .padding(.horizontal, 6)
                        }
                    }
                    .padding(.vertical, 6)
                    .background(theme.drawer)

                    ForEach(channels, id: \.channelId) { ch in
                        let progs = (st.epgByChannelId[ch.channelId] ?? []).filter {
                            $0.endEpochSec > windowStart && $0.startEpochSec < windowEnd
                        }
                        let isSelected = (ch.channelId == selectedId)
                        let isFav = st.favoriteChannelIds.contains(ch.channelId)

                        HStack(spacing: 4) {
                            HStack(spacing: 8) {
                                Button {
                                    let cur = progs.first { $0.startEpochSec <= nowSec && $0.endEpochSec > nowSec }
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
                                .buttonStyle(.plain)
                                .focused($focusedChannelId, equals: ch.channelId)

                                Button {
                                    model.store.toggleFavorite(channelId: ch.channelId, channelTitle: ch.title)
                                } label: {
                                    Image(systemName: isFav ? "star.fill" : "star")
                                        .font(.system(size: 12))
                                        .foregroundStyle(isFav ? theme.accentText : theme.textSubtle)
                                }
                                .buttonStyle(.plain)
                            }
                            .padding(.horizontal, 10)
                            .frame(width: 210, height: 58)
                            .background(RoundedRectangle(cornerRadius: 8).fill(isSelected ? theme.cardFocused : theme.card))

                            // Timeline cells
                            if progs.isEmpty {
                                Button {
                                    if let prevId = st.guidePreviewChannelId, prevId != ch.channelId {
                                        model.store.stopGuidePreview()
                                    }
                                    inspectedSearchKey = nil
                                    inspectedChannel = ch
                                    inspectedProgram = nil
                                } label: {
                                    Text(ch.bucket.isEmpty ? model.loc("guide_no_schedule_info") : ch.bucket)
                                        .font(DialbirdTheme.font(12))
                                        .foregroundStyle(theme.textSubtle)
                                        .frame(width: totalGridWidth, height: 58, alignment: .leading)
                                        .padding(.horizontal, 10)
                                        .background(RoundedRectangle(cornerRadius: 8).fill(theme.card.opacity(0.6)))
                                }
                                .buttonStyle(.plain)
                            } else {
                                HStack(spacing: 4) {
                                    ForEach(Array(progs.prefix(8).enumerated()), id: \.offset) { _, prog in
                                        let clampedStart = max(windowStart, prog.startEpochSec)
                                        let clampedEnd = min(windowEnd, prog.endEpochSec)
                                        let spanSec = max(300, clampedEnd - clampedStart)
                                        let cellWidth = max(90, CGFloat(spanSec) / CGFloat(slotSeconds) * slotWidth - 4)
                                        let isLiveNow = prog.startEpochSec <= nowSec && prog.endEpochSec > nowSec
                                        Button {
                                            if let prevId = st.guidePreviewChannelId, prevId != ch.channelId {
                                                model.store.stopGuidePreview()
                                            }
                                            inspectedSearchKey = nil
                                            inspectedChannel = ch
                                            inspectedProgram = prog
                                        } label: {
                                            VStack(alignment: .leading, spacing: 2) {
                                                Text(prog.title)
                                                    .font(DialbirdTheme.font(12, weight: isLiveNow ? .bold : .medium))
                                                    .foregroundStyle(theme.textPrimary)
                                                    .lineLimit(1)
                                                Text(DialbirdTimeFormatter.formatClockTime(epochSec: prog.startEpochSec, use24Hour: st.use24HourTime, timeZone: tz))
                                                    .font(DialbirdTheme.font(10))
                                                    .foregroundStyle(isLiveNow ? theme.liveGreen : theme.textMuted)
                                            }
                                            .padding(.horizontal, 8)
                                            .frame(width: cellWidth, height: 58, alignment: .leading)
                                            .background(
                                                RoundedRectangle(cornerRadius: 8)
                                                    .fill(isLiveNow ? theme.cardFocused : theme.card)
                                            )
                                            .overlay(
                                                RoundedRectangle(cornerRadius: 8)
                                                    .strokeBorder(isLiveNow ? theme.accent.opacity(0.6) : theme.cardDivider, lineWidth: 1)
                                            )
                                        }
                                        .buttonStyle(.plain)
                                    }
                                }
                                .frame(minWidth: totalGridWidth, alignment: .leading)
                            }
                        }
                    }
                }
                .padding(14)
            }
            }
        }
    }

    @ViewBuilder
    private func channelListPane(_ channels: [ChannelEntity], programMatches: [EpgSearchResult], state st: MainUiState, selectedId: String?) -> some View {
        let nowSec = Int64(Date().timeIntervalSince1970)
        let tz = DialbirdTimeFormatter.resolvedTimeZone(useDeviceLocal: st.useDeviceLocalTimezone, manualId: st.manualTimezoneId)

        ScrollView {
            LazyVStack(spacing: 8) {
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
                                handleProgramMatchTap(hit, nowSec: nowSec)
                            } label: {
                                HStack(spacing: 12) {
                                    ChannelLogoBadge(logoUrl: hit.channel.logoUrl, title: displayTitle, size: 36)
                                    VStack(alignment: .leading, spacing: 3) {
                                        Text(hit.program.title)
                                            .font(DialbirdTheme.font(14, weight: .semibold))
                                            .foregroundStyle(theme.textPrimary)
                                            .lineLimit(1)
                                        Text("\(displayTitle) · \(DialbirdTimeFormatter.formatClockTime(epochSec: hit.program.startEpochSec, use24Hour: st.use24HourTime, timeZone: tz)) – \(DialbirdTimeFormatter.formatClockTime(epochSec: hit.program.endEpochSec, use24Hour: st.use24HourTime, timeZone: tz))")
                                            .font(DialbirdTheme.font(12))
                                            .foregroundStyle(theme.textMuted)
                                            .lineLimit(1)
                                    }
                                    Spacer()
                                    if isLiveNow {
                                        Text(model.loc("common_live"))
                                            .font(DialbirdTheme.font(10, weight: .bold))
                                            .foregroundStyle(theme.accentText)
                                    } else if hit.program.endEpochSec <= nowSec && hit.channel.hasCatchup {
                                        Text(model.loc("guide_catchup_badge"))
                                            .font(DialbirdTheme.font(10, weight: .bold))
                                            .foregroundStyle(theme.accentText)
                                    }
                                }
                            }
                            .buttonStyle(.plain)
                        }
                    }
                }

                if channels.isEmpty && programMatches.isEmpty {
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
                } else {
                    ForEach(channels, id: \.channelId) { ch in
                        let progs = st.epgByChannelId[ch.channelId] ?? []
                        let cur = progs.first { $0.startEpochSec <= nowSec && $0.endEpochSec > nowSec }
                        let next = progs.first { $0.startEpochSec >= (cur?.endEpochSec ?? nowSec) }
                        let isFav = st.favoriteChannelIds.contains(ch.channelId)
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
                                                let tStart = DialbirdTimeFormatter.formatClockTime(epochSec: cur.startEpochSec, use24Hour: st.use24HourTime, timeZone: tz)
                                                let tEnd = DialbirdTimeFormatter.formatClockTime(epochSec: cur.endEpochSec, use24Hour: st.use24HourTime, timeZone: tz)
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
                                                Text("\(model.loc("guide_next_program")): \(next.title)")
                                                    .font(DialbirdTheme.font(11))
                                                    .foregroundStyle(theme.textSubtle)
                                                    .lineLimit(1)
                                            }
                                        }
                                        .frame(maxWidth: .infinity, alignment: .leading)
                                    }
                                }
                                .buttonStyle(.plain)
                                .focused($focusedChannelId, equals: ch.channelId)

                                Button {
                                    model.store.toggleFavorite(channelId: ch.channelId, channelTitle: ch.title)
                                } label: {
                                    Image(systemName: isFav ? "star.fill" : "star")
                                        .foregroundStyle(isFav ? theme.accentText : theme.textSubtle)
                                        .padding(6)
                                }
                                .buttonStyle(.plain)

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
                                            .foregroundStyle(theme.textMuted)
                                            .padding(6)
                                    }
                                    .buttonStyle(.plain)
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
        let progs = st.epgByChannelId[ch.channelId] ?? []
        let targetProg = selectedProgram ?? progs.first { $0.startEpochSec <= nowSec && $0.endEpochSec > nowSec }
        let tz = DialbirdTimeFormatter.resolvedTimeZone(useDeviceLocal: st.useDeviceLocalTimezone, manualId: st.manualTimezoneId)

        ScrollView {
            VStack(alignment: .leading, spacing: 14) {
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
                                Image(systemName: "xmark.circle.fill")
                                    .font(.system(size: 18, weight: .semibold))
                                    .foregroundStyle(.white)
                                    .padding(8)
                            }
                            .buttonStyle(.plain)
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
                    }
                }

                let isCatchupCapable = model.store.isChannelOrSourceCatchupCapable(channel: ch, state: st)

                HStack(spacing: 8) {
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

                    if isCatchupCapable {
                        Button(model.loc("guide_synthetic_catchup")) {
                            showCompactInspector = false
                            model.store.playSyntheticCatchup(
                                channel: ch,
                                program: nil,
                                startEpochSec: nowSec - 3600,
                                durationMinutes: 60
                            )
                        }
                        .buttonStyle(.bordered)
                    }

                    if !st.isMutationRestricted {
                        Button(model.loc("common_options")) {
                            customTitleInput = ch.title
                            customGroupInput = st.channelPrefs[ch.channelId]?.customGroup ?? ""
                            inspectedChannel = ch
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
                            Text("\(DialbirdTimeFormatter.formatClockTime(epochSec: prog.startEpochSec, use24Hour: st.use24HourTime, timeZone: tz)) - \(DialbirdTimeFormatter.formatClockTime(epochSec: prog.endEpochSec, use24Hour: st.use24HourTime, timeZone: tz))")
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
                                            autoRecord: st.enabledModules.effectiveDvr && !st.isMutationRestricted
                                        )
                                    } label: {
                                        Label(
                                            model.loc(isFollowed ? "guide_following_programme" : "guide_follow_programme"),
                                            systemImage: isFollowed ? "bell.fill" : "bell"
                                        )
                                    }
                                    .buttonStyle(.bordered)
                                    .tint(isFollowed ? theme.accent : nil)

                                    if st.enabledModules.effectiveDvr && !st.isMutationRestricted {
                                        Button(model.loc("guide_record_program")) {
                                            Task {
                                                _ = try? await model.store.addRecording(
                                                    channel: ch,
                                                    title: prog.title,
                                                    startMs: prog.startEpochSec * 1000,
                                                    endMs: prog.endEpochSec * 1000,
                                                    prePaddingMin: st.dvrPrePaddingMin,
                                                    postPaddingMin: st.dvrPostPaddingMin
                                                )
                                            }
                                        }
                                        .buttonStyle(.bordered)
                                    }

                                    if prog.startEpochSec > nowSec {
                                        Button(model.loc("guide_set_reminder")) {
                                            model.store.scheduleReminder(
                                                title: prog.title,
                                                subtitle: ch.title,
                                                channelId: ch.channelId,
                                                gameId: "",
                                                triggerEpochSec: prog.startEpochSec
                                            )
                                        }
                                        .buttonStyle(.bordered)
                                    } else if isCatchupCapable {
                                        Button(model.loc("common_catchup")) {
                                            showCompactInspector = false
                                            if ch.hasCatchup {
                                                model.store.openCatchupProgram(
                                                    channel: ch,
                                                    program: prog,
                                                    gameId: nil,
                                                    originTeamKey: nil,
                                                    startOver: false,
                                                    overrideStartPositionMs: PlaybackConstants.shared.TIME_UNSET
                                                )
                                            } else {
                                                model.store.playSyntheticCatchup(
                                                    channel: ch,
                                                    program: prog,
                                                    startEpochSec: prog.startEpochSec,
                                                    durationMinutes: 60
                                                )
                                            }
                                        }
                                        .buttonStyle(.bordered)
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
                            inspectedProgram = prog
                        } label: {
                            HStack {
                                Text(DialbirdTimeFormatter.formatClockTime(epochSec: prog.startEpochSec, use24Hour: st.use24HourTime, timeZone: tz))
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
                        .buttonStyle(.plain)
                    }
                }
            }
            .padding(16)
        }
    }

    @ViewBuilder
    private func channelOptionsSheet(channel ch: ChannelEntity, state st: MainUiState) -> some View {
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
                Section {
                    Button(model.loc("guide_ctx_hide_channel"), role: .destructive) {
                        model.store.setChannelHidden(channelId: ch.channelId, hidden: true, title: ch.title)
                        showChannelOptions = false
                    }
                }
            }
            .navigationTitle(ch.title)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button(model.loc("common_close")) { showChannelOptions = false }
                }
            }
        }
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
                replaysOnly: st.tvGuideReplaysOnly,
                bucket: st.selectedBucket
            )
        )
    }

    private static func computeFilteredChannels(_ st: MainUiState, key: AppleGuideChannelListKey) -> [ChannelEntity] {
        var base = st.visibleChannels
        if st.activeSection == .favorites || st.tvGuideFavoritesOnly {
            base = base.filter { st.favoriteChannelIds.contains($0.channelId) }
        }
        if st.tvGuideReplaysOnly {
            base = base.filter { $0.hasCatchup }
        }
        if let bucket = st.selectedBucket {
            base = base.filter { ch in
                let customGroup = st.channelPrefs[ch.channelId]?.customGroup
                let effectiveGroup = (customGroup?.isEmpty == false) ? customGroup! : ch.bucket
                return effectiveGroup == bucket
            }
        }
        let q = key.query
        if !q.isEmpty {
            let lower = q.lowercased()
            let ftsIds = key.ftsIds
            base = base.filter { ch in
                let pref = st.channelPrefs[ch.channelId]
                let customTitle = pref?.customTitle?.lowercased() ?? ""
                let customGroup = pref?.customGroup?.lowercased() ?? ""
                return ch.title.lowercased().contains(lower) ||
                    ch.bucket.lowercased().contains(lower) ||
                    customTitle.contains(lower) ||
                    customGroup.contains(lower) ||
                    (ftsIds?.contains(ch.channelId) ?? false)
            }
        }
        return base
    }

    static func eligibleProgramResults(_ rawResults: [EpgSearchResult], state st: MainUiState) -> [EpgSearchResult] {
        eligibleProgramResults(
            rawResults,
            visibleChannels: st.visibleChannels,
            activeSection: st.activeSection,
            favoriteChannelIds: st.favoriteChannelIds,
            tvGuideFavoritesOnly: st.tvGuideFavoritesOnly,
            tvGuideReplaysOnly: st.tvGuideReplaysOnly,
            selectedBucket: st.selectedBucket,
            channelPrefs: st.channelPrefs
        )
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
        let visibleById = Dictionary(visibleChannels.map { ($0.channelId, $0) }, uniquingKeysWith: { first, _ in first })
        return rawResults.compactMap { hit in
            guard let ch = visibleById[hit.channel.channelId],
                  ch.sourceId == hit.channel.sourceId,
                  ch.tvgIdLower == hit.channel.tvgIdLower,
                  isChannelEligibleForGuideFilters(
                      ch,
                      activeSection: activeSection,
                      favoriteChannelIds: favoriteChannelIds,
                      tvGuideFavoritesOnly: tvGuideFavoritesOnly,
                      tvGuideReplaysOnly: tvGuideReplaysOnly,
                      selectedBucket: selectedBucket,
                      channelPrefs: channelPrefs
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
        if tvGuideReplaysOnly && !ch.hasCatchup {
            return false
        }
        if let bucket = selectedBucket {
            let customGroup = channelPrefs[ch.channelId]?.customGroup
            let effectiveGroup = (customGroup?.isEmpty == false) ? customGroup! : ch.bucket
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
        let progs = st.epgByChannelId[ch.channelId] ?? []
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
                Text(cur?.title ?? (ch.bucket.isEmpty ? model.loc("guide_live_broadcast_title") : ch.bucket))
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

    private func currentInspectedChannel(state: MainUiState, displayed: [ChannelEntity], searchKey: AppleGuideProgramSearchKey) -> ChannelEntity? {
        _ = state
        guard inspectedSearchKey == nil || inspectedSearchKey == searchKey, let inspectedChannel else { return nil }
        return displayed.first {
            $0.channelId == inspectedChannel.channelId && $0.sourceId == inspectedChannel.sourceId
        }
    }

    private func handleProgramMatchTap(_ displayedHit: EpgSearchResult, nowSec: Int64) {
        let st = model.uiState
        let searchKey = programSearchKey(st, query: pendingQuery ?? st.directorySearchQuery)
        let hits = Self.eligibleProgramResults(programSearchSnapshot?.results(for: searchKey) ?? [], state: st)
        guard let hit = hits.first(where: {
            $0.channel.channelId == displayedHit.channel.channelId && $0.program == displayedHit.program
        }) else { return }
        let wasSame = inspectedChannel?.channelId == hit.channel.channelId &&
            inspectedProgram?.startEpochSec == hit.program.startEpochSec
        inspectedChannel = hit.channel
        inspectedProgram = hit.program
        inspectedSearchKey = searchKey
        let isLiveNow = hit.program.startEpochSec <= nowSec && hit.program.endEpochSec > nowSec
        let isPastCatchup = hit.program.endEpochSec <= nowSec && hit.channel.hasCatchup
        if (isLiveNow || isPastCatchup) && (!isInspectorSplit || wasSame) {
            model.store.openChannelInSinglePlayer(
                channel: hit.channel,
                feedOptions: [],
                activeFeedIdx: 0,
                gameId: nil,
                originTeamKey: nil,
                guideProgramStartSec: isLiveNow ? nil : KotlinLong(value: hit.program.startEpochSec)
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
        pendingQuery = query == model.uiState.directorySearchQuery ? nil : query
        queryRevision &+= 1
        programSearchSnapshot = nil
        model.store.setDirectorySearchQuery(q: query)
    }

    @MainActor
    private func refreshProgramSearch(_ key: AppleGuideProgramSearchKey) async {
        guard !Task.isCancelled else { return }
        programSearchSnapshot = nil
        guard key.query.count >= 2 else { return }
        do {
            try await Task.sleep(nanoseconds: 150_000_000)
            let hits = try await model.store.searchGuidePrograms(query: key.query, includeCatchupDays: 7, limit: 80)
            let current = model.uiState
            guard !Task.isCancelled,
                  key == programSearchKey(current, query: pendingQuery ?? current.directorySearchQuery) else { return }
            programSearchSnapshot = AppleGuideProgramSearchSnapshot(key: key, hits: hits)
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
        if !st.singlePlayer.isSinglePlayerOpen && st.lastChannelId == ch.channelId {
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
                ForEach(st.upcomingFollowedMatches.prefix(8), id: \.ruleId) { match in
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
                        let clock = DialbirdTimeFormatter.formatClockTime(epochSec: match.startEpochSec, use24Hour: st.use24HourTime, timeZone: tz)
                        DialbirdPill(title: "\(match.programTitle) · \(match.channelTitle) · \(clock)", isSelected: false)
                    }
                    .buttonStyle(.plain)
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
                            .buttonStyle(.plain)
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

    private func sectionHeading(_ section: NavSection) -> String {
        switch section {
        case .favorites: return model.loc("nav_favorites")
        case .allChannels: return model.loc("nav_all_channels")
        default: return model.loc("nav_tv_guide")
        }
    }
}
