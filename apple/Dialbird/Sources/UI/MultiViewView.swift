import SwiftUI
import DialbirdCore

struct MultiViewView: View {
    @Environment(AppModel.self) private var model
    @Environment(\.dialbirdTheme) private var theme

    @State private var swapTileIndex: Int32?
    @State private var swapSearch = ""
    @State private var pickerShowLiveMatches = false
    @State private var presetName = ""
    @State private var showSavePreset = false
    @State private var showPresetsSheet = false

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
                    .buttonStyle(.plain)
                }

                let maxAllowed = effectiveMaxTiles(st.multiViewBudget, layout: mv.layout)
                if mv.tileChannels.count < maxAllowed {
                    Button {
                        pickerShowLiveMatches = false
                        swapTileIndex = Int32(mv.tileChannels.count)
                    } label: {
                        DialbirdPill(title: model.loc("common_add"), icon: "plus.rectangle.on.rectangle")
                    }
                    .buttonStyle(.plain)
                }

                if st.enabledModules.effectiveSports && !st.effectiveParentRules.restricted {
                    Button {
                        pickerShowLiveMatches = true
                        let targetIdx = mv.tileChannels.isEmpty ? 0 : Int(mv.focusedTileIndex)
                        swapTileIndex = Int32(targetIdx)
                    } label: {
                        DialbirdPill(title: model.loc("multiview_live_matches"), icon: "sportscourt.fill")
                    }
                    .buttonStyle(.plain)
                }

                Button {
                    model.store.autoFillMultiView()
                } label: {
                    DialbirdPill(title: model.loc("multiview_autofill_sports"), icon: "sportscourt")
                }
                .buttonStyle(.plain)

                Button {
                    model.store.setMultiViewSmartScaling(enabled: !st.multiViewSmartScaling)
                } label: {
                    DialbirdPill(
                        title: model.loc("settings_multiview_smart_scaling", fallback: "Smart Scaling"),
                        isSelected: st.multiViewSmartScaling,
                        icon: "arrow.up.left.and.arrow.down.right"
                    )
                }
                .buttonStyle(.plain)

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
                .buttonStyle(.plain)

                Button {
                    showPresetsSheet = true
                } label: {
                    DialbirdPill(title: model.loc("multiview_presets"), icon: "tray.full")
                }
                .buttonStyle(.plain)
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
                        ZStack(alignment: .bottomTrailing) {
                            tileCard(index: primaryIdx, channel: channels[primaryIdx], state: st, mv: mv)
                                .frame(maxWidth: .infinity, maxHeight: .infinity)
                            tileCard(index: secondaryIdx, channel: channels[secondaryIdx], state: st, mv: mv)
                                .frame(
                                    width: max(180, geo.size.width * (isPortrait ? 0.42 : 0.28)),
                                    height: max(110, geo.size.height * (isPortrait ? 0.22 : 0.28))
                                )
                                .shadow(color: .black.opacity(0.45), radius: 10, x: 0, y: 4)
                                .padding(14)
                        }
                    } else if preset == .focus1Plus3 && count >= 2 {
                        let secondaryIndices = (0..<min(count, 4)).filter { $0 != primaryIdx }
                        if isPortrait {
                            VStack(spacing: 10) {
                                tileCard(index: primaryIdx, channel: channels[primaryIdx], state: st, mv: mv)
                                    .frame(maxWidth: .infinity)
                                    .frame(height: max(160, geo.size.height * 0.56))
                                HStack(spacing: 10) {
                                    ForEach(secondaryIndices, id: \.self) { idx in
                                        tileCard(index: idx, channel: channels[idx], state: st, mv: mv)
                                            .frame(maxWidth: .infinity, maxHeight: .infinity)
                                    }
                                }
                            }
                        } else {
                            HStack(spacing: 10) {
                                tileCard(index: primaryIdx, channel: channels[primaryIdx], state: st, mv: mv)
                                    .frame(width: max(220, geo.size.width * 0.68))
                                    .frame(maxHeight: .infinity)
                                VStack(spacing: 10) {
                                    ForEach(secondaryIndices, id: \.self) { idx in
                                        tileCard(index: idx, channel: channels[idx], state: st, mv: mv)
                                            .frame(maxWidth: .infinity, maxHeight: .infinity)
                                    }
                                }
                            }
                        }
                    } else if preset == .twoSideBySide || count <= 2 {
                        if isPortrait {
                            VStack(spacing: 10) {
                                ForEach(0..<min(count, 2), id: \.self) { idx in
                                    tileCard(index: idx, channel: channels[idx], state: st, mv: mv)
                                        .frame(maxWidth: .infinity, maxHeight: .infinity)
                                }
                            }
                        } else {
                            HStack(spacing: 10) {
                                ForEach(0..<min(count, 2), id: \.self) { idx in
                                    tileCard(index: idx, channel: channels[idx], state: st, mv: mv)
                                        .frame(maxWidth: .infinity, maxHeight: .infinity)
                                }
                            }
                        }
                    } else {
                        // 2x2 viewport-filling layout
                        VStack(spacing: 10) {
                            HStack(spacing: 10) {
                                ForEach(0..<min(count, 2), id: \.self) { idx in
                                    tileCard(index: idx, channel: channels[idx], state: st, mv: mv)
                                        .frame(maxWidth: .infinity, maxHeight: .infinity)
                                }
                            }
                            if count > 2 {
                                HStack(spacing: 10) {
                                    ForEach(2..<min(count, 4), id: \.self) { idx in
                                        tileCard(index: idx, channel: channels[idx], state: st, mv: mv)
                                            .frame(maxWidth: .infinity, maxHeight: .infinity)
                                    }
                                }
                            }
                        }
                    }
                }
                .opacity(zoomedIdx == nil ? 1 : 0)
                .allowsHitTesting(zoomedIdx == nil)

                if let zoomed = zoomedIdx, zoomed >= 0, zoomed < count {
                    tileCard(index: zoomed, channel: channels[zoomed], state: st, mv: mv, isZoomedOverlay: true)
                        .frame(maxWidth: .infinity, maxHeight: .infinity)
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
        isZoomedOverlay: Bool = false
    ) -> some View {
        let isFocused = (Int32(index) == mv.focusedTileIndex)
        let hasAudio = (Int32(index) == mv.audioPlayingTileIndex)
        let isZoomed = (mv.zoomedTileIndex?.intValue == index)
        let errMsg = mv.tileErrors[KotlinInt(value: Int32(index))]

        ZStack(alignment: .bottomLeading) {
            VideoSlotSurface(slotId: index, engine: model.playbackEngine, aspectMode: .fit)
                .clipShape(RoundedRectangle(cornerRadius: 12))
                .contentShape(Rectangle())
                .onTapGesture {
                    model.store.swapFocusBetweenTilesZeroRebuffer(targetTileIndex: Int32(index))
                }

            if let errMsg {
                VStack(spacing: 8) {
                    Text(errMsg)
                        .font(DialbirdTheme.font(12, weight: .semibold))
                        .foregroundStyle(theme.overlayText)
                    Button(model.loc("common_retry")) {
                        model.store.retryMultiViewTile(
                            tileIndex: Int32(index),
                            resetRecovery: true,
                            forcedFormat: .auto,
                            preferExtAudio: false
                        )
                    }
                    .buttonStyle(.borderedProminent)
                    .tint(theme.accent)
                }
                .frame(maxWidth: .infinity, maxHeight: .infinity)
                .background(theme.overlayCard.opacity(0.85))
            }

            HStack(spacing: 8) {
                Button {
                    model.store.swapFocusBetweenTilesZeroRebuffer(targetTileIndex: Int32(index))
                } label: {
                    Image(systemName: hasAudio ? "speaker.wave.2.fill" : "speaker.slash.fill")
                        .foregroundStyle(hasAudio ? theme.liveGreen : theme.overlayTextMuted)
                }
                .buttonStyle(.plain)

                Text(model.store.resolveDisplayChannelTitle(channel: channel, state: st))
                    .font(DialbirdTheme.font(12, weight: .semibold))
                    .foregroundStyle(theme.overlayText)
                    .lineLimit(1)

                Spacer()

                Button {
                    if isZoomedOverlay {
                        model.store.clearTileZoomZeroRebuffer()
                    } else {
                        model.store.focusAndZoomTileZeroRebuffer(tileIndex: Int32(index), toggleZoom: true)
                    }
                } label: {
                    Image(systemName: isZoomed ? "arrow.down.right.and.arrow.up.left" : "viewfinder")
                        .foregroundStyle(isZoomed ? theme.accentText : theme.overlayText)
                }
                .buttonStyle(.plain)
                .accessibilityLabel(model.loc(isZoomed ? "multiview_unzoom_tile" : "multiview_zoom_tile"))

                Button {
                    pickerShowLiveMatches = false
                    swapTileIndex = Int32(index)
                } label: {
                    Image(systemName: "arrow.triangle.2.circlepath")
                        .foregroundStyle(theme.overlayText)
                }
                .buttonStyle(.plain)

                Button {
                    model.store.promoteMultiViewTileToFullscreen(tileIndex: Int32(index))
                } label: {
                    Image(systemName: "arrow.up.left.and.arrow.down.right")
                        .foregroundStyle(theme.overlayText)
                }
                .buttonStyle(.plain)
            }
            .padding(10)
            .background(theme.overlayCard.opacity(0.82))
        }
        .overlay(
            RoundedRectangle(cornerRadius: 12, style: .continuous)
                .strokeBorder(isFocused ? theme.focusRing : theme.cardDivider, lineWidth: isFocused ? 2.5 : 1)
        )
    }

    @ViewBuilder
    private func swapTileSheet(_ st: MainUiState) -> some View {
        let q = swapSearch.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
        let filtered = q.isEmpty ? st.visibleChannels : st.visibleChannels.filter {
            $0.title.lowercased().contains(q) || $0.bucket.lowercased().contains(q)
        }
        let sportsAllowed = st.enabledModules.effectiveSports && !st.effectiveParentRules.restricted
        let liveMatches = sportsAllowed ? model.store.liveMatchOptionsForTilePicker() : []
        let filteredMatches = q.isEmpty ? liveMatches : liveMatches.filter {
            $0.title.lowercased().contains(q) || $0.leagueLabel.lowercased().contains(q)
        }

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
                    List(filtered.prefix(120), id: \.channelId) { ch in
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
            .navigationTitle(model.loc("multiview_replace_tile_title"))
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button(model.loc("common_close")) { swapTileIndex = nil }
                }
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
                            model.store.deleteMultiViewPreset(id: preset.id)
                        } label: {
                            Image(systemName: "trash")
                        }
                    }
                }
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
        case .grid2x2: return model.loc("multiview_layout_2x2")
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
