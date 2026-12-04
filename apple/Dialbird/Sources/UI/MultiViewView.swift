import SwiftUI
import DialbirdCore

struct MultiViewView: View {
    @Environment(AppModel.self) private var model
    @Environment(\.dialbirdTheme) private var theme

    @State private var swapTileIndex: Int32?
    @State private var swapSearch = ""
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
            savePresetSheet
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

                ForEach(st.multiViewBudget.allowedLayouts, id: \.self) { layout in
                    Button {
                        model.store.setMultiViewLayout(layout: layout)
                    } label: {
                        DialbirdPill(title: layoutLabel(layout), isSelected: mv.layout == layout)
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
                        title: model.loc("settings_multiview_smart_scaling", fallback: "Smart Scale"),
                        isSelected: st.multiViewSmartScaling,
                        icon: "arrow.up.left.and.arrow.down.right"
                    )
                }
                .buttonStyle(.plain)

                Button {
                    presetName = ""
                    showSavePreset = true
                } label: {
                    DialbirdPill(title: model.loc("multiview_save_current_layout"), icon: "square.and.arrow.down")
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
        let count = mv.tileChannels.count
        if mv.layout == "1+3" && count >= 2 {
            HStack(spacing: 10) {
                tileCard(index: 0, channel: mv.tileChannels[0], state: st, mv: mv)
                    .frame(maxWidth: .infinity, maxHeight: .infinity)
                VStack(spacing: 10) {
                    ForEach(1..<min(count, 4), id: \.self) { idx in
                        tileCard(index: idx, channel: mv.tileChannels[idx], state: st, mv: mv)
                    }
                }
                .frame(width: 280)
            }
        } else {
            let cols = mv.layout == "2-split" ? [GridItem(.flexible(), spacing: 10), GridItem(.flexible(), spacing: 10)]
                : [GridItem(.flexible(), spacing: 10), GridItem(.flexible(), spacing: 10)]
            LazyVGrid(columns: cols, spacing: 10) {
                ForEach(Array(mv.tileChannels.enumerated()), id: \.offset) { idx, ch in
                    tileCard(index: idx, channel: ch, state: st, mv: mv)
                        .frame(minHeight: 200)
                }
            }
        }
    }

    @ViewBuilder
    private func tileCard(index: Int, channel: ChannelEntity, state st: MainUiState, mv: MultiViewUiState) -> some View {
        let isFocused = (Int32(index) == mv.focusedTileIndex)
        let hasAudio = (Int32(index) == mv.audioPlayingTileIndex)
        let errMsg = mv.tileErrors[KotlinInt(value: Int32(index))]

        ZStack(alignment: .bottomLeading) {
            VideoSlotSurface(slotId: index, engine: model.playbackEngine, aspectMode: .fit)
                .clipShape(RoundedRectangle(cornerRadius: 12))

            if let errMsg {
                VStack(spacing: 8) {
                    Text(errMsg)
                        .font(DialbirdTheme.font(12, weight: .semibold))
                        .foregroundStyle(theme.overlayText)
                    Button(model.loc("common_retry")) {
                        model.store.retryMultiViewTile(tileIndex: Int32(index), forceSoftwareDecoder: false)
                    }
                    .buttonStyle(.borderedProminent)
                    .tint(theme.accent)
                }
                .frame(maxWidth: .infinity, maxHeight: .infinity)
                .background(theme.overlayCard.opacity(0.85))
            }

            HStack(spacing: 8) {
                Button {
                    model.store.focusMultiViewTile(tileIndex: Int32(index))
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
        NavigationStack {
            VStack(spacing: 10) {
                TextField(model.loc("multiview_search_channels_hint"), text: $swapSearch)
                    .textFieldStyle(.roundedBorder)
                    .padding(.horizontal)
                List(filtered.prefix(120), id: \.channelId) { ch in
                    Button {
                        if let tileIdx = swapTileIndex {
                            model.store.swapMultiViewTile(tileIndex: tileIdx, newChannel: ch)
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
            .navigationTitle(model.loc("multiview_replace_tile_title"))
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button(model.loc("common_close")) { swapTileIndex = nil }
                }
            }
        }
    }

    @ViewBuilder
    private var savePresetSheet: some View {
        NavigationStack {
            Form {
                TextField(model.loc("multiview_preset_name_hint"), text: $presetName)
                Button(model.loc("common_save")) {
                    model.store.saveCurrentMultiViewPreset(name: presetName.isEmpty ? "Multi-View" : presetName)
                    showSavePreset = false
                }
            }
            .navigationTitle(model.loc("multiview_save_current_layout"))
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

    private func layoutLabel(_ layout: String) -> String {
        switch layout {
        case "2-split": return model.loc("multiview_layout_2split")
        case "2x2": return model.loc("multiview_layout_2x2")
        case "1+3": return model.loc("multiview_layout_1plus3")
        default: return layout
        }
    }
}
