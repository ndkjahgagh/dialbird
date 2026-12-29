import SwiftUI
import DialbirdCore

/// Pin row controls and the header together without publishing scroll offsets as view state.
private struct PinnedGuideColumn: ViewModifier {
    @Environment(\.layoutDirection) private var direction

    func body(content: Content) -> some View {
        let rtl = direction == .rightToLeft
        content
            .visualEffect { effect, geometry in
                effect.offset(x: GuideTimelineGeometry.channelPinOffset(
                    viewport: geometry.bounds(of: .scrollView(axis: .horizontal)),
                    columnWidth: geometry.size.width,
                    rightToLeft: rtl
                ))
            }
            .zIndex(2)
    }
}

/// DST-safe 7-day time-grid pane + windowed EPG loader split from `LiveGuideView` (`A-MOD-1`, `A-PARITY-1`, `A-PERF-3`).
extension LiveGuideView {
    var activeGridGeometry: GuideTimelineGeometry {
        isInspectorSplit
            ? GuideTimelineGeometry()
            : GuideTimelineGeometry(channelColumnWidth: 132, columnGap: 4, slotSeconds: 1800, slotCount: 6, slotWidth: 136)
    }

    func replayReturn(_ st: MainUiState) -> AppleGuideReplayReturn? {
        guard st.activeSection == .tvGuide || st.activeSection == .favorites || st.activeSection == .allChannels,
              st.pendingDirectoryFocusRestore, !st.singlePlayer.isSinglePlayerOpen,
              !st.showProfilePicker, !st.isProfileSelectionRequired,
              let channelId = st.lastReturnedChannelId, !channelId.isEmpty else { return nil }
        let start = st.lastReturnedProgramStartSec?.int64Value ?? AppleGuideProgramFocusKey.emptyRow
        return AppleGuideReplayReturn(
            profileId: st.activeProfile.id, sequence: st.returnToDirectoryFocusSeq,
            target: AppleGuideProgramFocusKey(channelId: channelId, programStartEpochSec: start)
        )
    }

    func gridOffset(nowSec: Int64, geometry: GuideTimelineGeometry, timeZone: TimeZone) -> Int {
        model.guideWindowStartSec.map { geometry.offsetSteps(to: $0, nowSec: nowSec, timeZone: timeZone) } ?? 0
    }

    func setGridOffset(_ offset: Int, nowSec: Int64, geometry: GuideTimelineGeometry, timeZone: TimeZone) {
        let steps = max(-336, min(336, offset))
        model.guideWindowStartSec = steps == 0 ? nil : geometry.windowStart(nowSec: nowSec, offsetSteps: steps, timeZone: timeZone)
    }

    func cancelReplayReturn() {
        readyReplayWindow = nil
        if replayReturn(model.currentState) != nil { model.store.consumePendingDirectoryFocusRestore() }
    }

    func replayDestination(_ request: AppleGuideReplayReturn, state st: MainUiState) -> AppleGuideReplayReturn.Destination {
        let query = pendingQuery ?? st.directorySearchQuery
        let searchReady = query.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty || st.ftsSearchChannelIds != nil
        return request.destination(
            rows: cachedChannels, filterReady: lastFilterKey == Self.makeListKey(st, query: query),
            catalogReady: st.hasLoadedCatalog && !st.isSyncing && searchReady
        )
    }

    func restoreReplayRow(
        _ channel: ChannelEntity, load: AppleGuideWindowLoad, windowStart: Int64, geometry: GuideTimelineGeometry
    ) {
        let st = model.currentState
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
        let windowEnd = windowStart + geometry.windowDurationSeconds
        let fallbackProgs = AppleModelBuilders.shared.programsInWindowForChannel(
            state: st, channelId: channel.channelId, windowStartSec: windowStart, windowEndSec: windowEnd
        )
        let program = replay.hasProgram ? Self.visibleProgram(
            startSec: replay.target.programStartEpochSec,
            programs: windowPrograms[channel.channelId] ?? fallbackProgs,
            windowStart: windowStart, geometry: geometry
        ) : nil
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
    func epgTimeGridPane(_ channels: [ChannelEntity], liveNowMatches: [LiveNowSearchHit], programMatches: [EpgSearchResult], state st: MainUiState, selectedId: String?) -> some View {
        let nowSec = guideNowSec
        let geometry = activeGridGeometry
        let tz = DialbirdTimeFormatter.resolvedTimeZone(useDeviceLocal: st.useDeviceLocalTimezone, manualId: st.manualTimezoneId)
        let slotFloorSec = geometry.localSlotFloorSec(nowSec: nowSec, timeZone: tz)
        let request = replayReturn(st)
        let destination = request.map { replayDestination($0, state: st) }
        let restoreIndex: Int? = {
            if case let .row(index)? = destination { return index }
            return nil
        }()
        let replay = restoreIndex == nil ? nil : request
        let offset = replay.flatMap {
            $0.hasProgram ? $0.offsetSteps(nowSec: nowSec, geometry: geometry, timeZone: tz) : nil
        } ?? gridOffset(nowSec: nowSec, geometry: geometry, timeZone: tz)
        let windowStart = geometry.windowStart(nowSec: nowSec, offsetSteps: offset, timeZone: tz)
        let windowEnd = windowStart + geometry.windowDurationSeconds
        let load = AppleGuideWindowLoad(
            key: "\(windowStart)|\(windowEnd)|\(st.epgRevision)|\(st.guideMappingRevision)|\(st.effectiveParentRules.hash())",
            listRevision: channelListRevision, anchorChunk: (restoreIndex ?? gridAnchorIndex) / AppleGuideWindowLoad.pageSize,
            replay: replay
        )
        let playheadOffsetX = geometry.clampedOffsetX(for: nowSec, windowStart: windowStart)
        let dayJumpDeltas: [Int] = [-2, -1, 0, 1, 2, 3, 4, 5, 6]

        if channels.isEmpty {
            channelListPane(channels, liveNowMatches: liveNowMatches, programMatches: programMatches, state: st, selectedId: selectedId)
                .onChange(of: destination, initial: true) { _, result in
                    if result == .unavailable { cancelReplayReturn() }
                }
        } else {
            DialbirdHeaderLayout(reserved: guideRowHeight + 60) {
                // A-PARITY-1: DST-safe 7-day calendar jump pills + +/-2h window controls.
                HStack(spacing: 8) {
                    ScrollView(.horizontal, showsIndicators: false) {
                        HStack(spacing: 6) {
                            Button {
                                cancelReplayReturn()
                                setGridOffset(offset - 4, nowSec: nowSec, geometry: geometry, timeZone: tz)
                            } label: {
                                DialbirdPill(title: model.loc("guide_time_jump_minus_2h"), icon: "chevron.backward")
                            }
                            .buttonStyle(.dialbirdPillFocus)

                            ForEach(dayJumpDeltas, id: \.self) { delta in
                                let isSelectedDay = geometry.isDayJumpSelected(
                                    dayDelta: delta,
                                    windowStepOffset: offset,
                                    slotFloorSec: slotFloorSec,
                                    windowStartSec: windowStart,
                                    timeZone: tz
                                )
                                Button {
                                    cancelReplayReturn()
                                    if delta == 0 {
                                        model.guideWindowStartSec = nil
                                    } else {
                                        let step = geometry.dayJumpStep(slotFloorSec: slotFloorSec, timeZone: tz, dayDelta: delta)
                                        setGridOffset(step, nowSec: nowSec, geometry: geometry, timeZone: tz)
                                    }
                                } label: {
                                    DialbirdPill(
                                        title: GuideTimelineGeometry.dayJumpLabel(
                                            dayDelta: delta,
                                            slotFloorSec: slotFloorSec,
                                            timeZone: tz,
                                            locale: model.activeLocale,
                                            model: model
                                        ),
                                        isSelected: isSelectedDay,
                                        icon: delta == 0 ? "clock" : nil
                                    )
                                }
                                .buttonStyle(.dialbirdPillFocus)
                            }

                            Button {
                                cancelReplayReturn()
                                setGridOffset(offset + 4, nowSec: nowSec, geometry: geometry, timeZone: tz)
                            } label: {
                                DialbirdPill(title: model.loc("guide_time_jump_plus_2h"), icon: "chevron.forward")
                            }
                            .buttonStyle(.dialbirdPillFocus)
                        }
                    }

                    if isInspectorSplit {
                        Text(DialbirdTimeFormatter.formatDateAndTime(epochMs: windowStart * 1000, use24Hour: st.use24HourTime, timeZone: tz, locale: model.activeLocale))
                            .font(DialbirdTheme.font(12, weight: .semibold))
                            .foregroundStyle(theme.textMuted)
                            .fixedSize()
                    }
                }
                .padding(.horizontal, 14)
                .padding(.vertical, 8)
                .background(theme.drawer.overlay(alignment: .bottom) { Divider().overlay(theme.cardDivider) })

                gridSearchMatchesStrip(liveNowMatches: liveNowMatches, programMatches: programMatches, state: st, timeZone: tz)
            } content: {
                ScrollViewReader { proxy in
                    ScrollView([.vertical, .horizontal]) {
                        LazyVStack(alignment: .leading, spacing: 6, pinnedViews: [.sectionHeaders]) {
                            Section {
                                let favoriteIds = st.favoriteChannelIds

                                ForEach(IndexedGuideRows(channels: channels), id: \.channel.channelId) { rowIdx, ch in
                                    let progs = windowPrograms[ch.channelId]
                                        ?? AppleModelBuilders.shared.programsInWindowForChannel(
                                            state: st,
                                            channelId: ch.channelId,
                                            windowStartSec: windowStart,
                                            windowEndSec: windowEnd
                                        )
                                    let isSelected = (ch.channelId == selectedId)
                                    let isFav = favoriteIds.contains(ch.channelId)

                                    gridChannelRow(
                                        rowIdx: rowIdx,
                                        channel: ch,
                                        programs: progs,
                                        isSelected: isSelected,
                                        isFav: isFav,
                                        nowSec: nowSec,
                                        windowStart: windowStart,
                                        windowEnd: windowEnd,
                                        geometry: geometry,
                                        playheadOffsetX: playheadOffsetX,
                                        timeZone: tz,
                                        replay: replay,
                                        load: load,
                                        state: st
                                    )
                                }
                            } header: {
                                gridTimelineHeader(
                                    windowStart: windowStart,
                                    geometry: geometry,
                                    playheadOffsetX: playheadOffsetX,
                                    timeZone: tz,
                                    state: st
                                )
                            }
                        }
                        .padding(14)
                    }
                    #if os(tvOS)
                    .focusSection()
                    #endif
                    .onChange(of: destination, initial: true) { _, result in
                        if result == .unavailable { cancelReplayReturn() }
                    }
                    .task(id: load) {
                        if let replay, let restoreIndex {
                            guard !Task.isCancelled, replay == replayReturn(model.currentState) else { return }
                            gridAnchorIndex = restoreIndex
                            setGridOffset(offset, nowSec: nowSec, geometry: geometry, timeZone: tz)
                            proxy.scrollTo(replay.target.channelId, anchor: .leading)
                        }
                        await loadGuideWindow(load, channels: channels, windowStart: windowStart, windowEnd: windowEnd)
                    }
                }
            }
        }
    }

    @ViewBuilder
    private func gridSearchMatchesStrip(
        liveNowMatches: [LiveNowSearchHit],
        programMatches: [EpgSearchResult],
        state st: MainUiState,
        timeZone tz: TimeZone
    ) -> some View {
        if !liveNowMatches.isEmpty {
            VStack(alignment: .leading, spacing: 6) {
                Text("\(model.loc("search_live_now_section")) (\(liveNowMatches.count))")
                    .font(DialbirdTheme.font(12, weight: .bold))
                    .foregroundStyle(theme.liveGreen)
                    .padding(.horizontal, 14)
                    .padding(.top, 8)
                DialbirdShelf {
                    LazyHStack(spacing: 10) {
                        ForEach(liveNowMatches, id: \.channel.channelId) { hit in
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
            DialbirdShelf {
                LazyHStack(spacing: 10) {
                    ForEach(programMatches, id: \.guideMatchKey) { hit in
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
                                Text("\(DialbirdTimeFormatter.programWindow(startSec: hit.program.startEpochSec, endSec: hit.program.endEpochSec, use24Hour: st.use24HourTime, timeZone: tz, locale: model.activeLocale))")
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
    }

    @ViewBuilder
    private func gridTimelineHeader(
        windowStart: Int64,
        geometry: GuideTimelineGeometry,
        playheadOffsetX: CGFloat?,
        timeZone tz: TimeZone,
        state st: MainUiState
    ) -> some View {
        HStack(spacing: geometry.columnGap) {
            Text(model.loc("nav_tv_guide"))
                .font(DialbirdTheme.font(12, weight: .bold))
                .foregroundStyle(theme.textMuted)
                .padding(.horizontal, 10)
                .frame(width: geometry.channelColumnWidth, alignment: .leading)
                .background(theme.drawer)
                .modifier(PinnedGuideColumn())

            HStack(spacing: 0) {
                ForEach(0..<geometry.slotCount, id: \.self) { idx in
                    let t = windowStart + Int64(idx) * geometry.slotSeconds
                    Text(DialbirdTimeFormatter.formatClockTime(epochSec: t, use24Hour: st.use24HourTime, timeZone: tz, locale: model.activeLocale))
                        .font(DialbirdTheme.font(12, weight: .semibold))
                        .foregroundStyle(theme.accentText)
                        .padding(.horizontal, 6)
                        .frame(width: geometry.slotWidth, alignment: .leading)
                }
            }
            .frame(width: geometry.totalGridWidth, alignment: .leading)
            .overlay(alignment: .bottomLeading) {
                if let playheadOffsetX {
                    Circle()
                        .fill(theme.accent)
                        .frame(width: 6, height: 6)
                        .padding(.leading, geometry.markerInset(at: playheadOffsetX, width: 6))
                        .offset(y: 3)
                        .accessibilityHidden(true)
                        .allowsHitTesting(false)
                }
            }
        }
        .padding(.vertical, 6)
        .frame(width: geometry.totalRowWidth, alignment: .leading)
        .background(theme.drawer)
    }

    private func inspectGridProgram(_ program: EpgProgramEntity, channel: ChannelEntity, state: MainUiState) {
        if let preview = state.guidePreviewChannelId, preview != channel.channelId {
            model.store.stopGuidePreview()
        }
        inspectedSearchKey = nil
        inspectedChannel = channel
        inspectedProgram = program
        lastFocusRestoreKey = AppleGuideProgramFocusKey(
            channelId: channel.channelId, programStartEpochSec: program.startEpochSec
        )
        lastChannelFocusRestoreId = channel.channelId
        if !isInspectorSplit { showCompactInspector = true }
    }

    @ViewBuilder
    private func gridChannelRow(
        rowIdx: Int,
        channel ch: ChannelEntity,
        programs progs: [EpgProgramEntity],
        isSelected: Bool,
        isFav: Bool,
        nowSec: Int64,
        windowStart: Int64,
        windowEnd: Int64,
        geometry: GuideTimelineGeometry,
        playheadOffsetX: CGFloat?,
        timeZone tz: TimeZone,
        replay: AppleGuideReplayReturn?,
        load: AppleGuideWindowLoad,
        state st: MainUiState
    ) -> some View {
        let segments = progs.isEmpty ? [] : Self.buildTimelineSegments(
            programs: progs, windowStart: windowStart, windowEnd: windowEnd, geometry: geometry
        )
        #if !os(tvOS)
        let compact = segments.filter { $0.compactProgram != nil }
        #endif
        HStack(spacing: geometry.columnGap) {
            HStack(spacing: 6) {
                Button {
                    let cur = Self.currentGridProgram(in: progs, at: nowSec)
                    activateChannelRow(ch, currentProgram: cur, isSelected: isSelected, state: st)
                } label: {
                    HStack(spacing: 6) {
                        #if os(tvOS)
                        ChannelLogoBadge(logoUrl: ch.logoUrl, title: ch.title, size: isInspectorSplit ? 32 : 26)
                        #else
                        if compact.isEmpty || isInspectorSplit {
                            ChannelLogoBadge(logoUrl: ch.logoUrl, title: ch.title, size: isInspectorSplit ? 32 : 26)
                        }
                        #endif
                        VStack(alignment: .leading, spacing: 2) {
                            Text(model.store.resolveDisplayChannelTitle(channel: ch, state: st))
                                .font(DialbirdTheme.font(isInspectorSplit ? 13 : 12, weight: .semibold))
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
                    if replay == nil && abs(rowIdx - gridAnchorIndex) >= AppleGuideWindowLoad.pageSize {
                        gridAnchorIndex = rowIdx
                    }
                }

                #if !os(tvOS)
                if !compact.isEmpty {
                    Menu {
                        ForEach(compact) { segment in
                            if let program = segment.compactProgram {
                                let time = DialbirdTimeFormatter.formatClockTime(
                                    epochSec: program.startEpochSec, use24Hour: st.use24HourTime, timeZone: tz, locale: model.activeLocale
                                )
                                Button("\(time) · \(program.title)") {
                                    inspectGridProgram(program, channel: ch, state: st)
                                }
                            }
                        }
                    } label: {
                        Image(systemName: "list.bullet")
                            .frame(width: 44, height: 44)
                            .contentShape(Rectangle())
                    }
                    .accessibilityLabel("\(model.loc("nav_tv_guide")), \(model.store.resolveDisplayChannelTitle(channel: ch, state: st))")
                }
                #endif
                if isInspectorSplit {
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
            }
            .padding(.horizontal, isInspectorSplit ? 10 : 6)
            .frame(width: geometry.channelColumnWidth, height: guideRowHeight)
            .background(RoundedRectangle(cornerRadius: 8).fill(isSelected ? theme.cardFocused : theme.card))
            .background(theme.canvas)
            .modifier(PinnedGuideColumn())

            ZStack(alignment: .leading) {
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
                        if !isInspectorSplit {
                            showCompactInspector = true
                        }
                    } label: {
                        Text(ch.bucket.isEmpty ? model.loc("guide_no_schedule_info") : ch.bucket)
                            .font(DialbirdTheme.font(12))
                            .foregroundStyle(theme.textSubtle)
                            .padding(.horizontal, 10)
                            .frame(width: geometry.totalGridWidth, height: guideRowHeight, alignment: .leading)
                            .background(RoundedRectangle(cornerRadius: 8).fill(theme.card.opacity(0.6)))
                    }
                    .buttonStyle(.dialbirdFocus(cornerRadius: 8, focusedScale: 1.01))
                    .focused($focusedProgramKey, equals: AppleGuideProgramFocusKey(
                        channelId: ch.channelId, programStartEpochSec: AppleGuideProgramFocusKey.emptyRow
                    ))
                } else {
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
                                            .frame(width: gapFillWidth, height: guideRowHeight)
                                    } else {
                                        Color.clear.frame(width: gapWidth, height: guideRowHeight)
                                    }
                                }
                                .padding(.horizontal, gapGutter)
                                .frame(width: gapWidth, height: guideRowHeight)
                            case .program(_, let prog, let cellWidth):
                                let isLiveNow = prog.startEpochSec <= nowSec && prog.endEpochSec > nowSec
                                let pFocusKey = AppleGuideProgramFocusKey(channelId: ch.channelId, programStartEpochSec: prog.startEpochSec)
                                let cellGutter: CGFloat = cellWidth >= 8 ? 2 : 0
                                let innerWidth = max(0, cellWidth - cellGutter * 2)
                                let innerPad: CGFloat = cellWidth >= 56 ? 8 : (cellWidth >= 28 ? 3 : 0)
                                let timeText = DialbirdTimeFormatter.formatClockTime(epochSec: prog.startEpochSec, use24Hour: st.use24HourTime, timeZone: tz, locale: model.activeLocale)
                                Button {
                                    inspectGridProgram(prog, channel: ch, state: st)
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
                                            .frame(width: innerWidth, height: guideRowHeight, alignment: .leading)
                                        } else {
                                            Capsule().fill(theme.accentText)
                                                .frame(width: min(4, innerWidth), height: guideRowHeight * 0.5)
                                                .frame(width: innerWidth, height: guideRowHeight)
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
                                    .frame(width: cellWidth, height: guideRowHeight, alignment: .leading)
                                    .contentShape(Rectangle())
                                }
                                .buttonStyle(.dialbirdFocus(cornerRadius: cellWidth >= 12 ? 8 : 3, focusedScale: 1.02))
                                .focused($focusedProgramKey, equals: pFocusKey)
                                .overlay(alignment: prog.endEpochSec > windowEnd - geometry.slotSeconds ? .trailing : .leading) {
                                    if cellWidth < AppleGuideTimelineSegment.minimumTouchWidth && focusedProgramKey == pFocusKey {
                                        Text("\(timeText) · \(prog.title)")
                                            .font(DialbirdTheme.font(12, weight: .bold))
                                            .lineLimit(2)
                                            .foregroundStyle(theme.textPrimary)
                                            .padding(.horizontal, 8)
                                            .frame(width: geometry.slotWidth, height: guideRowHeight, alignment: .leading)
                                            .background(RoundedRectangle(cornerRadius: 8).fill(theme.cardFocused))
                                            .overlay(RoundedRectangle(cornerRadius: 8).strokeBorder(theme.focusRing, lineWidth: 3))
                                            .allowsHitTesting(false)
                                            .accessibilityHidden(true)
                                    }
                                }
                                .zIndex(focusedProgramKey == pFocusKey ? 1 : 0)
                                .accessibilityLabel("\(model.store.resolveDisplayChannelTitle(channel: ch, state: st)), \(prog.title), \(timeText)")
                            }
                        }
                    }
                    .frame(width: geometry.totalGridWidth, alignment: .leading)
                }
            }
            .frame(width: geometry.totalGridWidth, height: guideRowHeight, alignment: .leading)
            .overlay(alignment: .leading) {
                if let playheadOffsetX {
                    Rectangle()
                        .fill(theme.accent.opacity(0.8))
                        .frame(width: 2)
                        .padding(.leading, geometry.markerInset(at: playheadOffsetX, width: 2))
                        .allowsHitTesting(false)
                        .accessibilityHidden(true)
                }
            }
        }
        .frame(width: geometry.totalRowWidth, alignment: .leading)
        .id(ch.channelId)
        .onChange(of: readyReplayWindow, initial: true) { _, ready in
            guard load.canRestore(channelId: ch.channelId, completed: ready) else { return }
            restoreReplayRow(ch, load: load, windowStart: windowStart, geometry: geometry)
        }
    }

    @MainActor
    func loadGuideWindow(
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
            if fetched == nil, let replay = load.replay, !Task.isCancelled {
                try? await Task.sleep(for: .milliseconds(200))
                guard !Task.isCancelled, replay == replayReturn(model.currentState),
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
        if let replay = load.replay, !Task.isCancelled, replay == replayReturn(model.currentState),
           loadedGridWindowKey == load.key, channelListRevision == load.listRevision {
            readyReplayWindow = load
        }
    }
}
