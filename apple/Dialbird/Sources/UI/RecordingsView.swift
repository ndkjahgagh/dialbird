import SwiftUI
import DialbirdCore

struct RecordingsView: View {
    @Environment(AppModel.self) private var model
    @Environment(\.dialbirdTheme) private var theme

    @State private var activeSavedPlayback: SavedRecordingTarget?
    @State private var newRuleKeyword = ""

    var body: some View {
        let st = model.uiState
        let tz = DialbirdTimeFormatter.resolvedTimeZone(useDeviceLocal: st.useDeviceLocalTimezone, manualId: st.manualTimezoneId)

        ScrollView {
            VStack(alignment: .leading, spacing: 20) {
                headerRow(st)

                if let companion = model.companionClient.currentServer {
                    companionSection(companion)
                }

                // Local / Shared NAS / Scheduled DVR Recordings
                sectionTitle(model.loc("nav_recordings"))
                if st.recordings.isEmpty {
                    DialbirdSurfaceCard {
                        Text(model.loc("recordings_unavailable_body"))
                            .font(DialbirdTheme.font(13))
                            .foregroundStyle(theme.textMuted)
                            .frame(maxWidth: .infinity, alignment: .leading)
                    }
                } else {
                    ForEach(st.recordings, id: \.id) { rec in
                        recordingRow(rec, state: st, tz: tz)
                    }
                }

                // Dispatcharr Server Recordings
                if !st.dispatcharrRecordings.isEmpty {
                    sectionTitle(model.loc("recordings_target_dispatcharr"))
                    ForEach(st.dispatcharrRecordings, id: \.id) { drec in
                        dispatcharrRecordingRow(drec, tz: tz)
                    }
                }

                // Auto-DVR Rules
                sectionTitle(model.loc("settings_dvr_title"))
                HStack(spacing: 10) {
                    TextField("Keyword / Show Title", text: $newRuleKeyword)
                        .textFieldStyle(.roundedBorder)
                    Button(model.loc("common_add")) {
                        let clean = newRuleKeyword.trimmingCharacters(in: .whitespacesAndNewlines)
                        guard !clean.isEmpty else { return }
                        model.store.addAutoDvrRule(
                            label: clean,
                            ruleType: "KEYWORD",
                            matchQuery: clean,
                            channelId: nil,
                            prePad: 2,
                            postPad: 30
                        )
                        newRuleKeyword = ""
                    }
                    .buttonStyle(.borderedProminent)
                    .tint(theme.accent)
                }

                ForEach(st.autoDvrRules, id: \.id) { rule in
                    DialbirdSurfaceCard(padding: 12) {
                        HStack {
                            VStack(alignment: .leading, spacing: 2) {
                                Text(rule.label).font(DialbirdTheme.font(14, weight: .semibold)).foregroundStyle(theme.textPrimary)
                                Text("\(rule.ruleType) · -\(rule.prePaddingMinutes)m / +\(rule.postPaddingMinutes)m")
                                    .font(DialbirdTheme.font(11))
                                    .foregroundStyle(theme.textMuted)
                            }
                            Spacer()
                            Toggle("", isOn: Binding(
                                get: { rule.enabled },
                                set: { model.store.toggleAutoDvrRule(id: rule.id, enabled: $0) }
                            ))
                            .labelsHidden()
                            Button(role: .destructive) {
                                model.store.deleteAutoDvrRule(id: rule.id)
                            } label: {
                                Image(systemName: "trash").foregroundStyle(theme.error)
                            }
                            .buttonStyle(.plain)
                        }
                    }
                }
            }
            .padding(20)
        }
        .onAppear {
            model.refreshCompanionStatus()
        }
        .alert(
            model.loc("common_delete"),
            isPresented: Binding(
                get: { st.pendingForceRemoveRecording != nil },
                set: { if !$0 { model.store.dismissForceRemoveRecording() } }
            )
        ) {
            Button(model.loc("recordings_remove_list_only"), role: .destructive) {
                model.store.confirmForceRemoveRecordingFromList()
            }
            Button(model.loc("common_cancel"), role: .cancel) {
                model.store.dismissForceRemoveRecording()
            }
        } message: {
            if let pending = st.pendingForceRemoveRecording {
                Text("\(pending.recording.title) (\(pending.storageLabel))")
            }
        }
        #if os(tvOS)
        .fullScreenCover(item: $activeSavedPlayback) { target in
            SavedRecordingPlayerSheet(target: target) {
                activeSavedPlayback = nil
            }
        }
        #else
        .fullScreenCover(item: $activeSavedPlayback) { target in
            SavedRecordingPlayerSheet(target: target) {
                activeSavedPlayback = nil
            }
        }
        #endif
    }

    @ViewBuilder
    private func headerRow(_ st: MainUiState) -> some View {
        HStack(spacing: 10) {
            Text(model.loc("nav_recordings"))
                .font(DialbirdTheme.font(24, weight: .bold))
                .foregroundStyle(theme.textPrimary)
            Spacer()
            if st.smbDvr.enabled {
                Button {
                    model.store.syncSharedNasDvrLibrary(silent: false)
                } label: {
                    DialbirdPill(title: model.loc("recordings_nas_sync_btn"), isSelected: st.isSyncingNasLibrary, icon: "externaldrive.connected.to.line.below")
                }
                .buttonStyle(.plain)
            }
            Button {
                model.refreshCompanionStatus()
                model.store.refreshDispatcharrDvr(silent: false)
            } label: {
                DialbirdPill(title: model.loc("recordings_refresh_server"), icon: "arrow.clockwise")
            }
            .buttonStyle(.plain)
        }
    }

    @ViewBuilder
    private func companionSection(_ server: CompanionServerRecord) -> some View {
        DialbirdSurfaceCard {
            VStack(alignment: .leading, spacing: 8) {
                HStack {
                    Image(systemName: "desktopcomputer")
                        .foregroundStyle(theme.liveGreen)
                    Text("LAN DVR Companion: \(server.friendlyName) (\(server.host):\(server.port))")
                        .font(DialbirdTheme.font(14, weight: .bold))
                        .foregroundStyle(theme.textPrimary)
                    Spacer()
                    if let status = model.companionStatus {
                        Text("\(status.activeCount) active · \(status.scheduledCount) scheduled")
                            .font(DialbirdTheme.font(12, weight: .medium))
                            .foregroundStyle(theme.accentText)
                    }
                }
                ForEach(model.companionRecordings.prefix(6)) { item in
                    HStack {
                        VStack(alignment: .leading, spacing: 2) {
                            Text(item.title).font(DialbirdTheme.font(13, weight: .semibold)).foregroundStyle(theme.textPrimary)
                            Text("\(item.channelTitle) · \(item.status)")
                                .font(DialbirdTheme.font(11))
                                .foregroundStyle(theme.textMuted)
                        }
                        Spacer()
                        if item.streamReady, let loop = model.companionClient.playbackLoopbackUrl(recordingId: item.id, partIndex: 0) {
                            Button(model.loc("common_play")) {
                                activeSavedPlayback = SavedRecordingTarget(id: item.id, title: item.title, urls: [loop], recording: nil, headers: [:])
                            }
                            .buttonStyle(.borderedProminent)
                            .tint(theme.accent)
                        }
                    }
                }
            }
        }
    }

    @ViewBuilder
    private func recordingRow(_ rec: Recording, state st: MainUiState, tz: TimeZone) -> some View {
        DialbirdSurfaceCard(padding: 14) {
            HStack(spacing: 12) {
                VStack(alignment: .leading, spacing: 4) {
                    HStack(spacing: 8) {
                        Text(rec.title)
                            .font(DialbirdTheme.font(15, weight: .bold))
                            .foregroundStyle(theme.textPrimary)
                        Text(rec.status.uppercased())
                            .font(DialbirdTheme.font(10, weight: .bold))
                            .padding(.horizontal, 7)
                            .padding(.vertical, 2)
                            .background(Capsule().fill(rec.status == Recording.Companion.shared.ACTIVE ? theme.liveGreen.opacity(0.2) : theme.pillIdle))
                            .foregroundStyle(rec.status == Recording.Companion.shared.ACTIVE ? theme.liveGreen : theme.accentText)
                    }
                    Text("\(rec.channelTitle) · \(rec.effectiveStorageLabel) · \(DialbirdTimeFormatter.formatDateAndTime(epochMs: rec.startMs, use24Hour: st.use24HourTime, timeZone: tz))")
                        .font(DialbirdTheme.font(12))
                        .foregroundStyle(theme.textMuted)
                    if !rec.detail.isEmpty {
                        Text(rec.detail)
                            .font(DialbirdTheme.font(11))
                            .foregroundStyle(theme.textSubtle)
                    }
                }
                Spacer()
                if rec.status == Recording.Companion.shared.ACTIVE {
                    if model.store.canChasePlayRecording(item: rec) {
                        Button(model.loc("recordings_play_chase_play")) {
                            openSavedRecording(rec)
                        }
                        .buttonStyle(.borderedProminent)
                        .tint(theme.accent)
                    }
                    Button(model.loc("common_stop")) {
                        model.store.stopRecording(item: rec)
                    }
                    .buttonStyle(.bordered)
                } else {
                    let uris = model.store.resolveRecordingPlaybackUriStrings(item: rec)
                    if !uris.isEmpty {
                        Button(model.loc("common_play")) {
                            openSavedRecording(rec, preloadedUris: uris)
                        }
                        .buttonStyle(.borderedProminent)
                        .tint(theme.accent)
                    }
                    Button(role: .destructive) {
                        model.store.removeRecording(item: rec)
                    } label: {
                        Image(systemName: "trash").foregroundStyle(theme.error)
                    }
                    .buttonStyle(.plain)
                }
            }
        }
    }

    @ViewBuilder
    private func dispatcharrRecordingRow(_ rec: DispatcharrServerRecording, tz: TimeZone) -> some View {
        DialbirdSurfaceCard(padding: 14) {
            HStack {
                VStack(alignment: .leading, spacing: 4) {
                    Text(rec.title.isEmpty ? rec.channelName : rec.title)
                        .font(DialbirdTheme.font(15, weight: .bold))
                        .foregroundStyle(theme.textPrimary)
                    Text("\(rec.channelName) · \(rec.status.name)")
                        .font(DialbirdTheme.font(12))
                        .foregroundStyle(theme.textMuted)
                }
                Spacer()
                Button(model.loc("common_play")) {
                    Task {
                        if let resolved = try? await model.store.resolveDispatcharrRecordingPlayback(rec: rec) {
                            let url = resolved.first ?? ""
                            let hdrs = (resolved.second as? [String: String]) ?? [:]
                            let title = (resolved.third as String?) ?? rec.title
                            if !url.isEmpty {
                                activeSavedPlayback = SavedRecordingTarget(id: "d:\(rec.id)", title: title, urls: [url], recording: nil, headers: hdrs)
                            }
                        }
                    }
                }
                .buttonStyle(.borderedProminent)
                .tint(theme.accent)

                Button(role: .destructive) {
                    model.store.deleteDispatcharrRecording(rec: rec)
                } label: {
                    Image(systemName: "trash").foregroundStyle(theme.error)
                }
                .buttonStyle(.plain)
            }
        }
    }

    private func openSavedRecording(_ rec: Recording, preloadedUris: [String]? = nil) {
        let uris = preloadedUris ?? model.store.resolveRecordingPlaybackUriStrings(item: rec)
        guard !uris.isEmpty else {
            model.store.showToast(msg: model.loc("err_recording_unavailable"), action: nil)
            return
        }
        activeSavedPlayback = SavedRecordingTarget(id: rec.id, title: rec.title, urls: uris, recording: rec, headers: [:])
    }

    @ViewBuilder
    private func sectionTitle(_ title: String) -> some View {
        Text(title)
            .font(DialbirdTheme.font(17, weight: .bold))
            .foregroundStyle(theme.textPrimary)
    }
}

private struct SavedRecordingTarget: Identifiable {
    let id: String
    let title: String
    let urls: [String]
    let recording: Recording?
    let headers: [String: String]
}

private struct SavedRecordingPlayerSheet: View {
    @Environment(AppModel.self) private var model
    let target: SavedRecordingTarget
    let onClose: () -> Void
    @State private var isPaused = false

    var body: some View {
        ZStack(alignment: .topLeading) {
            Color.black.ignoresSafeArea()
            VideoSlotSurface(slotId: 0, engine: model.playbackEngine, aspectMode: model.uiState.singlePlayer.aspectMode)
                .ignoresSafeArea()

            HStack(spacing: 12) {
                Button(model.loc("common_close")) {
                    closePlayback()
                }
                .buttonStyle(.borderedProminent)

                Text(target.title)
                    .font(DialbirdTheme.font(16, weight: .bold))
                    .foregroundStyle(.white)

                Spacer()

                Button(isPaused ? model.loc("common_play") : model.loc("common_pause")) {
                    let slot = model.playbackEngine.acquireSlot(slotId: 0)
                    if isPaused { slot.play() } else { slot.pause() }
                    isPaused.toggle()
                }
                .buttonStyle(.bordered)
            }
            .padding(20)
        }
        .onAppear {
            model.store.setSavedRecordingOpen(open: true)
            let url = target.urls.first ?? ""
            let req = AppleModelBuilders.shared.makePlaybackRequest(
                url: url,
                userAgent: model.uiState.defaultUserAgent,
                headers: target.headers
            )
            let startMs: KotlinLong? = target.recording.map {
                let saved = model.store.getSavedWatchProgressMs(itemType: "recording", itemId: $0.id)
                return KotlinLong(value: saved)
            }
            let cfg = AppleModelBuilders.shared.makeRecordingPlaybackConfig(
                recordingId: target.id,
                startPositionMs: startMs,
                engineConfig: model.store.currentEngineConfig(channelId: nil),
                aspectMode: model.uiState.singlePlayer.aspectMode
            )
            Task {
                let handle = model.playbackEngine.acquireSlot(slotId: 0)
                try? await handle.open(request: req, config: cfg)
            }
        }
        .onDisappear {
            closePlayback()
        }
    }

    private func closePlayback() {
        let handle = model.playbackEngine.acquireSlot(slotId: 0)
        if let rec = target.recording {
            let pos = handle.currentPositionMs()?.int64Value ?? 0
            let dur = handle.durationMs()?.int64Value ?? 0
            model.store.saveRecordingWatchProgress(
                recording: rec,
                positionMs: pos,
                durationMs: dur,
                partIndex: 0,
                partPositionMs: pos,
                isLastPart: true
            )
        }
        model.playbackEngine.releaseSlot(slotId: 0)
        model.store.setSavedRecordingOpen(open: false)
        onClose()
    }
}
