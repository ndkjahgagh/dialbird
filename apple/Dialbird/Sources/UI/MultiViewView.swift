import SwiftUI
import DialbirdCore

struct MultiViewView: View {
    @Environment(AppModel.self) private var model
    @Environment(\.dialbirdTheme) private var theme

    @State private var swapTileIndex: Int32?
    @State private var swapSearch = ""
    @State private var pickerShowLiveMatches = false
    @State private var cachedSwapChannels: [ChannelEntity] = []
    @State private var cachedSwapMatches: [GameEventItem] = []
    @State private var presetName = ""
    @State private var showSavePreset = false
    @State private var showPresetsSheet = false
    @State private var pendingPresetDeletion: (name: String, perform: () -> Void)?

    var body: some View {
        let st = model.uiState
        let mv = st.multiView

        VStack(spacing: 0) {
            multiViewHeader(st, mv: mv)

            if mv.tileChannels.isEmpty {
                emptyMultiViewState(st)
            } else {
                multiViewGrid(st, mv: mv)
                    .padding(14)
                    .frame(maxWidth: .infinity, maxHeight: .infinity)
            }
        }
        .sheet(isPresented: Binding(
            get: { swapTileIndex != nil },
            set: { if !$0 { swapTileIndex = nil } }
        )) {
            swapTileSheet(st)
        }
        .sheet(isPresented: $showSavePreset) {
            savePresetSheet(mv: mv)
        }
        .sheet(isPresented: $showPresetsSheet) {
            presetsListSheet(st)
        }
    }

    @ViewBuilder
    private func multiViewHeader(_ st: MainUiState, mv: MultiViewUiState) -> some View {
        ScrollView(.horizontal, showsIndicators: false) {
            HStack(spacing: 10) {
                Text(model.loc("nav_multi_view"))
                    .font(DialbirdTheme.font(20, weight: .bold))
                    .foregroundStyle(theme.textPrimary)

                ForEach(availablePresets(for: st.multiViewBudget), id: \.wireId) { preset in
                    Button {
                        model.store.setMultiViewLayoutPreset(preset: preset)
                    } label: {
                        DialbirdPill(title: presetLabel(preset), isSelected: mv.layoutPreset == preset)
                    }
                    .buttonStyle(.dialbirdPillFocus)
                }

                let maxAllowed = effectiveMaxTiles(st.multiViewBudget, layout: mv.layout)
                if (mv.layoutPreset == .pip || mv.layoutPreset == .focus1Plus3) && mv.tileChannels.count > 1 {
                    Button {
                        let renderedCount = min(mv.tileChannels.count, maxAllowed)
                        if renderedCount > 1 {
                            let nextIdx = (Int(mv.primaryTileIndex) + 1) % renderedCount
                            model.store.swapFocusBetweenTilesZeroRebuffer(targetTileIndex: Int32(nextIdx))
                        }
                    } label: {
                        DialbirdPill(title: model.loc("multiview_swap"), icon: "arrow.left.arrow.right")
                    }
                    .buttonStyle(.dialbirdPillFocus)
                }

                if mv.tileChannels.count < maxAllowed {
                    Button {
                        pickerShowLiveMatches = false
                        swapTileIndex = Int32(mv.tileChannels.count)
                    } label: {
                        DialbirdPill(title: model.loc("common_add"), icon: "plus.rectangle.on.rectangle")
                    }
                    .buttonStyle(.dialbirdPillFocus)
                }

                if st.enabledModules.effectiveSports && !st.effectiveParentRules.restricted {
                    Button {
                        pickerShowLiveMatches = true
                        let targetIdx = mv.tileChannels.isEmpty ? 0 : Int(mv.focusedTileIndex)
                        swapTileIndex = Int32(targetIdx)
                    } label: {
                        DialbirdPill(title: model.loc("multiview_live_matches"), icon: "sportscourt.fill")
                    }
                    .buttonStyle(.dialbirdPillFocus)
                }

                Button {
                    model.store.autoFillMultiView()
                } label: {
                    DialbirdPill(title: model.loc("multiview_autofill_sports"), icon: "sportscourt")
                }
                .buttonStyle(.dialbirdPillFocus)

                Button {
                    model.store.setMultiViewSmartScaling(enabled: !st.multiViewSmartScaling)
                } label: {
                    DialbirdPill(
                        title: model.loc("settings_multiview_smart_scaling", fallback: "Smart Scaling"),
                        isSelected: st.multiViewSmartScaling,
                        icon: "arrow.up.left.and.arrow.down.right"
                    )
                }
                .buttonStyle(.dialbirdPillFocus)

                Button {
                    presetName = ""
                    showSavePreset = true
                } label: {
                    DialbirdPill(
                        title: model.pluralLoc(
                            "multiview_save_current_layout",
                            count: max(1, mv.tileChannels.count),
                            layoutLabel(mv.layout)
                        ),
                        icon: "square.and.arrow.down"
                    )
                }
                .buttonStyle(.dialbirdPillFocus)

                Button {
                    showPresetsSheet = true
                } label: {
                    DialbirdPill(title: model.loc("multiview_presets"), icon: "tray.full")
                }
                .buttonStyle(.dialbirdPillFocus)
            }
            .padding(.horizontal, 18)
            .padding(.vertical, 12)
        }
        .background(theme.drawer.overlay(alignment: .bottom) { Divider().overlay(theme.cardDivider) })
    }

    @ViewBuilder
    private func emptyMultiViewState(_ st: MainUiState) -> some View {
        VStack(spacing: 14) {
            Spacer()
            Text(model.loc("multiview_watch_together_title"))
                .font(DialbirdTheme.font(20, weight: .bold))
                .foregroundStyle(theme.textPrimary)
            Text(model.loc("multiview_needs_two_title"))
                .font(DialbirdTheme.font(14))
                .foregroundStyle(theme.textMuted)
            HStack(spacing: 12) {
                Button(model.loc("multiview_autofill_sports")) {
                    model.store.autoFillMultiView()
                }
                .buttonStyle(.borderedProminent)
                .tint(theme.accent)

                Button(model.loc("multiview_choose_channels")) {
                    swapTileIndex = 0
                }
                .buttonStyle(.bordered)
            }
            Spacer()
        }
        .padding(24)
    }

    @ViewBuilder
    private func multiViewGrid(_ st: MainUiState, mv: MultiViewUiState) -> some View {
        GeometryReader { geo in
            let channels = mv.tileChannels
            let count = channels.count
            let isPortrait = geo.size.height > geo.size.width
            let preset = mv.layoutPreset
            let primaryIdx = min(max(0, Int(mv.primaryTileIndex)), max(0, count - 1))
            let zoomedIdx = mv.zoomedTileIndex?.intValue

            ZStack {
                Group {
                    if preset == .pip && count >= 2 {
                        let secondaryIdx = (primaryIdx == 0) ? 1 : 0
                        let pipW = max(120, geo.size.width * (isPortrait ? 0.38 : 0.30))
                        let maxPipH = max(72, geo.size.height * 0.40)
                        let pipH = min(maxPipH, max(72, pipW * 9.0 / 16.0))
                        ZStack(alignment: .bottomTrailing) {
                            tileCard(
                                index: primaryIdx,
                                channel: channels[primaryIdx],
                                state: st,
                                mv: mv,
                                suppressVideoSurface: zoomedIdx == primaryIdx
                            )
                            .frame(maxWidth: .infinity, maxHeight: .infinity)
                            .zIndex(1)

                            tileCard(
                                index: secondaryIdx,
                                channel: channels[secondaryIdx],
                                state: st,
                                mv: mv,
                                isPipSecondary: true,
                                suppressVideoSurface: zoomedIdx == secondaryIdx
                            )
                            .frame(width: pipW, height: pipH)
                            .shadow(color: .black.opacity(0.45), radius: 10, x: 0, y: 4)
                            .padding(16)
                            .zIndex(2)
                        }
                    } else if preset == .focus1Plus3 && count >= 2 {
                        let secondaryIndices = (0..<min(count, 4)).filter { $0 != primaryIdx }
                        if isPortrait {
                            VStack(spacing: 10) {
                                tileCard(
                                    index: primaryIdx,
                                    channel: channels[primaryIdx],
                                    state: st,
                                    mv: mv,
                                    suppressVideoSurface: zoomedIdx == primaryIdx
                                )
                                .frame(maxWidth: .infinity)
                                .frame(height: max(160, geo.size.height * 0.56))
                                HStack(spacing: 10) {
                                    ForEach(secondaryIndices, id: \.self) { idx in
                                        tileCard(
                                            index: idx,
                                            channel: channels[idx],
                                            state: st,
                                            mv: mv,
                                            suppressVideoSurface: zoomedIdx == idx
                                        )
                                        .frame(maxWidth: .infinity, maxHeight: .infinity)
                                    }
                                }
                            }
                        } else {
                            HStack(spacing: 10) {
                                tileCard(
                                    index: primaryIdx,
                                    channel: channels[primaryIdx],
                                    state: st,
                                    mv: mv,
                                    suppressVideoSurface: zoomedIdx == primaryIdx
                                )
                                .frame(width: max(220, geo.size.width * 0.68))
                                .frame(maxHeight: .infinity)
                                VStack(spacing: 10) {
                                    ForEach(secondaryIndices, id: \.self) { idx in
                                        tileCard(
                                            index: idx,
                                            channel: channels[idx],
                                            state: st,
                                            mv: mv,
                                            suppressVideoSurface: zoomedIdx == idx
                                        )
                                        .frame(maxWidth: .infinity, maxHeight: .infinity)
                                    }
                                }
                            }
                        }
                    } else if preset == .twoSideBySide || count <= 2 {
                        if isPortrait {
                            VStack(spacing: 10) {
                                ForEach(0..<min(count, 2), id: \.self) { idx in
                                    tileCard(
                                        index: idx,
                                        channel: channels[idx],
                                        state: st,
                                        mv: mv,
                                        suppressVideoSurface: zoomedIdx == idx
                                    )
                                    .frame(maxWidth: .infinity, maxHeight: .infinity)
                                }
                            }
                        } else {
                            HStack(spacing: 10) {
                                ForEach(0..<min(count, 2), id: \.self) { idx in
                                    tileCard(
                                        index: idx,
                                        channel: channels[idx],
                                        state: st,
                                        mv: mv,
                                        suppressVideoSurface: zoomedIdx == idx
                                    )
                                    .frame(maxWidth: .infinity, maxHeight: .infinity)
                                }
                            }
                        }
                    } else {
                        // 2x2 viewport-filling layout
                        VStack(spacing: 10) {
                            HStack(spacing: 10) {
                                ForEach(0..<min(count, 2), id: \.self) { idx in
                                    tileCard(
                                        index: idx,
                                        channel: channels[idx],
                                        state: st,
                                        mv: mv,
                                        suppressVideoSurface: zoomedIdx == idx
                                    )
                                    .frame(maxWidth: .infinity, maxHeight: .infinity)
                                }
                            }
                            if count > 2 {
                                HStack(spacing: 10) {
                                    ForEach(2..<min(count, 4), id: \.self) { idx in
                                        tileCard(
                                            index: idx,
                                            channel: channels[idx],
                                            state: st,
                                            mv: mv,
                                            suppressVideoSurface: zoomedIdx == idx
                                        )
                                        .frame(maxWidth: .infinity, maxHeight: .infinity)
                                    }
                                }
                            }
                        }
                    }
                }
                .opacity(zoomedIdx == nil ? 1 : 0)
                .allowsHitTesting(zoomedIdx == nil)
                .disabled(zoomedIdx != nil)

                if let zoomed = zoomedIdx, zoomed >= 0, zoomed < count {
                    tileCard(
                        index: zoomed,
                        channel: channels[zoomed],
                        state: st,
                        mv: mv,
                        isZoomedOverlay: true,
                        suppressVideoSurface: false
                    )
                    .frame(maxWidth: .infinity, maxHeight: .infinity)
                    .zIndex(3)
                    #if os(tvOS)
                    .onExitCommand {
                        model.store.clearTileZoomZeroRebuffer()
                    }
                    #endif
                }
            }
        }
    }

    @ViewBuilder
    private func tileCard(
        index: Int,
        channel: ChannelEntity,
        state st: MainUiState,
        mv: MultiViewUiState,
        isZoomedOverlay: Bool = false,
        isPipSecondary: Bool = false,
        suppressVideoSurface: Bool = false
    ) -> some View {
        let isFocused = (Int32(index) == mv.focusedTileIndex)
        let hasAudio = (Int32(index) == mv.audioPlayingTileIndex)
        let isZoomed = (mv.zoomedTileIndex?.intValue == index)
        let isSecondarySlot = (mv.layoutPreset == .pip || mv.layoutPreset == .focus1Plus3)
            && !isZoomedOverlay
            && Int32(index) != mv.primaryTileIndex
        let errMsg = mv.tileErrors[KotlinInt(value: Int32(index))]
        let displayTitle = model.store.resolveDisplayChannelTitle(channel: channel, state: st)
        let dark = theme.darkOverlayTheme

        ZStack(alignment: .bottomLeading) {
            Button {
                if isPipSecondary {
                    model.store.swapFocusBetweenTilesZeroRebuffer(targetTileIndex: Int32(index))
                } else {
                    model.store.focusMultiViewTile(tileIndex: Int32(index))
                }
            } label: {
                Group {
                    if suppressVideoSurface {
                        Color.black
                    } else {
                        VideoSlotSurface(slotId: index, engine: model.playbackEngine, aspectMode: .fit)
                    }
                }
                .clipShape(RoundedRectangle(cornerRadius: 12))
                .contentShape(Rectangle())
            }
            .buttonStyle(.dialbirdFocus(cornerRadius: 12, focusedScale: 1.02))
            .accessibilityLabel(model.loc("a11y_multiview_tile", Int64(index + 1), displayTitle))

            if let errMsg {
                VStack(spacing: 8) {
                    Text(errMsg)
                        .font(DialbirdTheme.font(12, weight: .semibold))
                        .foregroundStyle(dark.overlayText)
                    Button {
                        model.store.retryMultiViewTile(
                            tileIndex: Int32(index),
                            resetRecovery: true,
                            forcedFormat: .auto,
                            preferExtAudio: false
                        )
                    } label: {
                        Text(model.loc("common_retry"))
                            .foregroundStyle(dark.onAccent)
                    }
                    .buttonStyle(.borderedProminent)
                    .tint(dark.accent)
                }
                .frame(maxWidth: .infinity, maxHeight: .infinity)
                .background(dark.overlayCard)
                .environment(\.dialbirdTheme, dark)
                .environment(\.colorScheme, .dark)
            }

            ViewThatFits(in: .horizontal) {
                HStack(spacing: 8) {
                    Button {
                        model.store.focusMultiViewTile(tileIndex: Int32(index))
                    } label: {
                        Image(systemName: hasAudio ? "speaker.wave.2.fill" : "speaker.slash.fill")
                            .foregroundStyle(hasAudio ? dark.liveGreen : dark.overlayTextMuted)
                            .padding(4)
                    }
                    .buttonStyle(.dialbirdFocus(cornerRadius: 8))
                    .accessibilityLabel(model.loc(hasAudio ? "multiview_audio_on" : "multiview_muted"))

                    Text(displayTitle)
                        .font(DialbirdTheme.font(12, weight: .semibold))
                        .foregroundStyle(dark.overlayText)
                        .lineLimit(1)

                    Spacer()

                    if isSecondarySlot {
                        Button {
                            model.store.swapFocusBetweenTilesZeroRebuffer(targetTileIndex: Int32(index))
                        } label: {
                            Image(systemName: "arrow.left.arrow.right")
                                .foregroundStyle(dark.accentText)
                                .padding(4)
                        }
                        .buttonStyle(.dialbirdFocus(cornerRadius: 8))
                        .accessibilityLabel(model.loc("multiview_swap"))
                    }

                    Button {
                        if isZoomedOverlay {
                            model.store.clearTileZoomZeroRebuffer()
                        } else {
                            model.store.focusAndZoomTileZeroRebuffer(tileIndex: Int32(index), toggleZoom: true)
                        }
                    } label: {
                        Image(systemName: isZoomed ? "arrow.down.right.and.arrow.up.left" : "viewfinder")
                            .foregroundStyle(isZoomed ? dark.accentText : dark.overlayText)
                            .padding(4)
                    }
                    .buttonStyle(.dialbirdFocus(cornerRadius: 8))
                    .accessibilityLabel(model.loc(isZoomed ? "multiview_unzoom_tile" : "multiview_zoom_tile"))

                    Button {
                        pickerShowLiveMatches = false
                        swapTileIndex = Int32(index)
                    } label: {
                        Image(systemName: "arrow.triangle.2.circlepath")
                            .foregroundStyle(dark.overlayText)
                            .padding(4)
                    }
                    .buttonStyle(.dialbirdFocus(cornerRadius: 8))
                    .accessibilityLabel(model.loc("multiview_replace_channel"))

                    Button {
                        model.store.promoteMultiViewTileToFullscreen(tileIndex: Int32(index))
                    } label: {
                        Image(systemName: "arrow.up.left.and.arrow.down.right")
                            .foregroundStyle(dark.overlayText)
                            .padding(4)
                    }
                    .buttonStyle(.dialbirdFocus(cornerRadius: 8))
                    .accessibilityLabel(model.loc("multiview_fullscreen"))
                }
                HStack(spacing: 4) {
                    Button {
                        model.store.focusMultiViewTile(tileIndex: Int32(index))
                    } label: {
                        Image(systemName: hasAudio ? "speaker.wave.2.fill" : "speaker.slash.fill")
                            .foregroundStyle(hasAudio ? dark.liveGreen : dark.overlayTextMuted)
                            .padding(4)
                    }
                    .buttonStyle(.dialbirdFocus(cornerRadius: 8))
                    .accessibilityLabel(model.loc(hasAudio ? "multiview_audio_on" : "multiview_muted"))
                    Menu {
                        if isSecondarySlot {
                            Button(model.loc("multiview_swap")) {
                                model.store.swapFocusBetweenTilesZeroRebuffer(targetTileIndex: Int32(index))
                            }
                        }
                        Button(model.loc(isZoomed ? "multiview_unzoom_tile" : "multiview_zoom_tile")) {
                            if isZoomedOverlay { model.store.clearTileZoomZeroRebuffer() }
                            else { model.store.focusAndZoomTileZeroRebuffer(tileIndex: Int32(index), toggleZoom: true) }
                        }
                        Button(model.loc("multiview_replace_channel")) {
                            pickerShowLiveMatches = false
                            swapTileIndex = Int32(index)
                        }
                        Button(model.loc("multiview_fullscreen")) {
                            model.store.promoteMultiViewTileToFullscreen(tileIndex: Int32(index))
                        }
                    } label: {
                        Image(systemName: "ellipsis.circle")
                            .foregroundStyle(dark.overlayText)
                            .padding(4)
                    }
                    .buttonStyle(.dialbirdFocus(cornerRadius: 8))
                    .accessibilityLabel(model.loc("a11y_channel_options_for", displayTitle))
                }
            }
            .padding(isPipSecondary ? 6 : 10)
            .background(dark.overlayCard)
            .environment(\.dialbirdTheme, dark)
            .environment(\.colorScheme, .dark)
        }
        .clipShape(RoundedRectangle(cornerRadius: 12, style: .continuous))
        .overlay(
            RoundedRectangle(cornerRadius: 12, style: .continuous)
                .strokeBorder(isFocused ? theme.focusRing : theme.cardDivider, lineWidth: isFocused ? 2.5 : 1)
        )
    }

    nonisolated static func swapPickerChannels(_ channels: [ChannelEntity], query: String) -> [ChannelEntity] {
        let limit = 120
        guard !query.isEmpty else { return Array(channels.prefix(limit)) }
        var matches: [ChannelEntity] = []
        matches.reserveCapacity(min(limit, channels.count))
        for channel in channels {
            if Task.isCancelled { return [] }
            guard channel.title.localizedCaseInsensitiveContains(query) ||
                channel.bucket.localizedCaseInsensitiveContains(query) else { continue }
            matches.append(channel)
            if matches.count == limit { break }
        }
        return matches
    }

    private func recomputeSwapPickerLists(_ st: MainUiState) async {
        let q = swapSearch.trimmingCharacters(in: .whitespacesAndNewlines)
        let sportsAllowed = st.enabledModules.effectiveSports && !st.effectiveParentRules.restricted
        if pickerShowLiveMatches && sportsAllowed {
            let liveMatches = model.store.liveMatchOptionsForTilePicker()
            cachedSwapMatches = q.isEmpty ? liveMatches : liveMatches.filter {
                $0.title.localizedCaseInsensitiveContains(q) || $0.leagueLabel.localizedCaseInsensitiveContains(q)
            }
            cachedSwapChannels = []
        } else {
            cachedSwapMatches = []
            let snapshot = UncheckedSendable(value: st)
            let worker = Task.detached(priority: .userInitiated) {
                UncheckedSendable(
                    value: AppleModelBuilders.shared.searchVisibleChannels(
                        state: snapshot.value,
                        query: q,
                        limit: 120
                    )
                )
            }
            let result = await withTaskCancellationHandler(operation: { await worker.value }, onCancel: { worker.cancel() })
            if !Task.isCancelled { cachedSwapChannels = result.value }
        }
    }

    @ViewBuilder
    private func swapTileSheet(_ st: MainUiState) -> some View {
        let sportsAllowed = st.enabledModules.effectiveSports && !st.effectiveParentRules.restricted
        let filtered = cachedSwapChannels
        let filteredMatches = cachedSwapMatches
        let taskKey = "\(st.catalogRevision)|\(swapSearch)|\(pickerShowLiveMatches)|\(sportsAllowed)"

        NavigationStack {
            VStack(spacing: 10) {
                if sportsAllowed {
                    Picker("", selection: $pickerShowLiveMatches) {
                        Text(model.loc("multiview_all_channels")).tag(false)
                        Text(model.loc("multiview_live_matches")).tag(true)
                    }
                    .pickerStyle(.segmented)
                    .padding(.horizontal)
                }

                TextField(model.loc("multiview_search_channels_hint"), text: $swapSearch)
                    .dialbirdTextFieldStyle()
                    .padding(.horizontal)

                if pickerShowLiveMatches && sportsAllowed {
                    if filteredMatches.isEmpty {
                        Spacer()
                        Text(model.loc("multiview_no_live_matches"))
                            .font(DialbirdTheme.font(14))
                            .foregroundStyle(.secondary)
                        Spacer()
                    } else {
                        List(filteredMatches, id: \.gameId) { game in
                            Button {
                                if let tileIdx = swapTileIndex {
                                    _ = model.store.assignLiveMatchToTile(slotIndex: tileIdx, game: game, feedIndex: 0)
                                }
                                swapTileIndex = nil
                            } label: {
                                VStack(alignment: .leading, spacing: 4) {
                                    HStack {
                                        Text(game.leagueLabel)
                                            .font(.caption.bold())
                                            .foregroundStyle(theme.liveGreen)
                                        Spacer()
                                        Text(game.statusDetail)
                                            .font(.caption)
                                            .foregroundStyle(.secondary)
                                    }
                                    Text(game.title)
                                        .font(.headline)
                                    if !game.broadcastNetworks.isEmpty {
                                        Text(game.broadcastNetworks.joined(separator: " · "))
                                            .font(.caption)
                                            .foregroundStyle(.secondary)
                                    }
                                }
                            }
                        }
                    }
                } else {
                    List(filtered, id: \.channelId) { ch in
                        Button {
                            if let tileIdx = swapTileIndex {
                                _ = model.store.assignChannelToTile(slotIndex: tileIdx, channel: ch)
                            }
                            swapTileIndex = nil
                        } label: {
                            HStack(spacing: 10) {
                                ChannelLogoBadge(logoUrl: ch.logoUrl, title: ch.title, size: 32)
                                VStack(alignment: .leading) {
                                    Text(ch.title)
                                    Text(ch.bucket).font(.caption).foregroundStyle(.secondary)
                                }
                            }
                        }
                    }
                }
            }
            .navigationTitle(model.loc("multiview_replace_tile_title", Int64((swapTileIndex ?? 0) + 1)))
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button(model.loc("common_close")) { swapTileIndex = nil }
                }
            }
            .task(id: taskKey) {
                if !swapSearch.isEmpty {
                    try? await Task.sleep(nanoseconds: 120_000_000)
                    guard !Task.isCancelled else { return }
                }
                await recomputeSwapPickerLists(model.uiState)
            }
        }
    }

    @ViewBuilder
    private func savePresetSheet(mv: MultiViewUiState) -> some View {
        NavigationStack {
            Form {
                TextField(model.loc("multiview_preset_name_hint"), text: $presetName)
                Button(model.loc("common_save")) {
                    model.store.saveCurrentMultiViewPreset(name: presetName.isEmpty ? "Multi-View" : presetName)
                    showSavePreset = false
                }
            }
            .navigationTitle(
                model.pluralLoc(
                    "multiview_save_current_layout",
                    count: max(1, mv.tileChannels.count),
                    layoutLabel(mv.layout)
                )
            )
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button(model.loc("common_cancel")) { showSavePreset = false }
                }
            }
        }
    }

    @ViewBuilder
    private func presetsListSheet(_ st: MainUiState) -> some View {
        NavigationStack {
            List {
                ForEach(st.multiViewPresets, id: \.id) { preset in
                    HStack {
                        Button(preset.name) {
                            model.store.loadMultiViewPreset(preset: preset)
                            showPresetsSheet = false
                        }
                        Spacer()
                        Button(role: .destructive) {
                            pendingPresetDeletion = (preset.name, { model.store.deleteMultiViewPreset(id: preset.id) })
                        } label: {
                            Image(systemName: "trash")
                        }
                        .accessibilityLabel(model.loc("common_delete"))
                        .disabled(st.isMutationRestricted)
                    }
                    .buttonStyle(.bordered)
                }
            }
            .onDisappear { pendingPresetDeletion = nil }
            .onChange(of: st.activeProfile.id) { _, _ in pendingPresetDeletion = nil }
            .alert(model.loc("multiview_delete_preset_title"), isPresented: Binding(
                get: { pendingPresetDeletion != nil }, set: { if !$0 { pendingPresetDeletion = nil } }
            ), presenting: pendingPresetDeletion) { pending in
                Button(model.loc("common_delete"), role: .destructive) {
                    guard !model.uiState.isMutationRestricted else { return }
                    pending.perform()
                }
                Button(model.loc("common_cancel"), role: .cancel) {}
            } message: { pending in
                Text(model.loc("multiview_delete_preset_body", pending.name))
            }
            .navigationTitle(model.loc("multiview_presets_title"))
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button(model.loc("common_close")) { showPresetsSheet = false }
                }
            }
        }
    }

    private func availablePresets(for budget: MultiViewBudget) -> [MultiViewLayoutPreset] {
        model.store.availableMultiViewLayoutPresets(budget: budget)
    }

    private func effectiveMaxTiles(_ budget: MultiViewBudget, layout: String) -> Int {
        Int(budget.maxTilesForLayout(layout: layout))
    }

    private func presetLabel(_ preset: MultiViewLayoutPreset) -> String {
        switch preset {
        case .twoSideBySide: return model.loc("multiview_layout_side_by_side")
        case .pip: return model.loc("multiview_layout_pip")
        case .grid2X2: return model.loc("multiview_layout_2x2")
        case .focus1Plus3: return model.loc("multiview_layout_1plus3")
        default: return preset.wireId
        }
    }

    private func layoutLabel(_ layout: String) -> String {
        switch layout {
        case "2-split", "TWO_SIDE_BY_SIDE": return model.loc("multiview_layout_side_by_side")
        case "PIP": return model.loc("multiview_layout_pip")
        case "2x2": return model.loc("multiview_layout_2x2")
        case "1+3": return model.loc("multiview_layout_1plus3")
        default: return layout
        }
    }
}
