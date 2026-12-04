import SwiftUI
import AVKit
import DialbirdCore

struct PlayerOverlayView: View {
    @Environment(AppModel.self) private var model
    @Environment(\.dialbirdTheme) private var theme

    @State private var showControls = true
    @State private var showSideGuide = false
    @State private var showTracksSheet = false
    @State private var showUserAgentPicker = false
    @State private var currentPosMs: Int64 = 0
    @State private var totalDurMs: Int64 = 0
    @State private var pollTask: Task<Void, Never>?

    var body: some View {
        let st = model.uiState
        let sp = st.singlePlayer

        ZStack {
            Color.black.ignoresSafeArea()

            VideoSlotSurface(slotId: 0, engine: model.playbackEngine, aspectMode: sp.aspectMode)
                .ignoresSafeArea()
                .onTapGesture {
                    withAnimation(.easeInOut(duration: 0.2)) {
                        showControls.toggle()
                    }
                }

            if let err = sp.errorMessage {
                errorRecoveryOverlay(sp, state: st, message: err)
            } else if sp.isBuffering {
                ProgressView(model.loc("player_buffering_stream"))
                    .padding(18)
                    .background(.ultraThinMaterial, in: RoundedRectangle(cornerRadius: 14))
            }

            if showControls {
                controlsChrome(sp, state: st)
            }

            if showSideGuide {
                HStack {
                    Spacer()
                    sideMiniGuide(state: st)
                }
                .transition(.move(edge: .trailing))
            }

            if st.showStatsForNerds, let snap = model.store.captureCurrentDiagnostics(slotIndex: 0) {
                VStack {
                    HStack {
                        statsOverlay(snap)
                        Spacer()
                    }
                    Spacer()
                }
                .padding(20)
            }

            if sp.upNextCountdownSec > 0 && !sp.nextEpisodeTitle.isEmpty {
                VStack {
                    Spacer()
                    HStack(spacing: 12) {
                        Text(model.loc("vod_up_next_in", Int64(sp.upNextCountdownSec)))
                            .font(DialbirdTheme.font(14, weight: .bold))
                            .foregroundStyle(theme.overlayText)
                        Text(sp.nextEpisodeTitle)
                            .font(DialbirdTheme.font(13))
                            .foregroundStyle(theme.overlayTextMuted)
                        Button(model.loc("vod_play_now")) {
                            model.store.confirmUpNextNow()
                        }
                        .buttonStyle(.borderedProminent)
                        .tint(theme.accent)
                        Button(model.loc("common_cancel")) {
                            model.store.cancelUpNextCountdown()
                        }
                        .buttonStyle(.bordered)
                    }
                    .padding(14)
                    .background(RoundedRectangle(cornerRadius: 14).fill(theme.overlayCard))
                    .padding(.bottom, 90)
                }
            }
        }
        .sheet(isPresented: $showTracksSheet) {
            tracksAndOptionsSheet(sp, state: st)
        }
        .sheet(isPresented: $showUserAgentPicker) {
            userAgentRecoverySheet(state: st)
        }
        .onAppear {
            startPositionPolling()
        }
        .onDisappear {
            pollTask?.cancel()
        }
        #if os(tvOS)
        .onPlayPauseCommand {
            model.store.togglePauseSinglePlayer()
        }
        .onExitCommand {
            if showSideGuide {
                withAnimation { showSideGuide = false }
            } else if showControls {
                withAnimation { showControls = false }
            } else if st.canReturnToMultiView {
                model.store.returnToMultiView()
            } else {
                model.store.closeSinglePlayer()
            }
        }
        #endif
    }

    @ViewBuilder
    private func controlsChrome(_ sp: ActivePlaybackState, state st: MainUiState) -> some View {
        VStack(spacing: 0) {
            // Top Bar
            HStack(spacing: 12) {
                Button {
                    if st.canReturnToMultiView {
                        model.store.returnToMultiView()
                    } else {
                        model.store.closeSinglePlayer()
                    }
                } label: {
                    Image(systemName: "chevron.left.circle.fill")
                        .font(.system(size: 26))
                        .foregroundStyle(theme.overlayText)
                }
                .buttonStyle(.plain)

                VStack(alignment: .leading, spacing: 2) {
                    Text(sp.title)
                        .font(DialbirdTheme.font(18, weight: .bold))
                        .foregroundStyle(theme.overlayText)
                        .lineLimit(1)
                    Text(sp.currentProgramTitle.isEmpty ? sp.subtitle : sp.currentProgramTitle)
                        .font(DialbirdTheme.font(13))
                        .foregroundStyle(theme.overlayTextMuted)
                        .lineLimit(1)
                }

                Spacer()

                if sp.decodedHeight > 0 {
                    Text("\(sp.decodedWidth)x\(sp.decodedHeight)")
                        .font(DialbirdTheme.font(11, weight: .bold))
                        .padding(.horizontal, 8)
                        .padding(.vertical, 4)
                        .background(Capsule().fill(theme.overlayPillIdle))
                        .foregroundStyle(theme.overlayText)
                }

                #if !os(tvOS)
                AirPlayRoutePickerRepresentable()
                    .frame(width: 32, height: 32)
                #endif

                Button {
                    withAnimation { showSideGuide.toggle() }
                } label: {
                    DialbirdPill(title: model.loc("nav_tv_guide"), isSelected: showSideGuide, icon: "sidebar.right")
                }
                .buttonStyle(.plain)
            }
            .padding(18)
            .background(theme.overlayCard.opacity(0.88))

            Spacer()

            // Bottom Bar
            VStack(spacing: 12) {
                if !sp.isLiveStream || sp.isSeekable {
                    HStack(spacing: 10) {
                        Text(DialbirdTimeFormatter.formatDuration(ms: currentPosMs))
                            .font(DialbirdTheme.font(12, weight: .medium))
                            .foregroundStyle(theme.overlayTextMuted)
                        if totalDurMs > 0 {
                            #if !os(tvOS)
                            Slider(
                                value: Binding(
                                    get: { Double(currentPosMs) },
                                    set: { val in
                                        currentPosMs = Int64(val)
                                        model.store.seekToSinglePlayer(positionMs: Int64(val))
                                    }
                                ),
                                in: 0...Double(totalDurMs)
                            )
                            .tint(theme.accent)
                            #else
                            ProgressView(value: Double(currentPosMs), total: Double(totalDurMs))
                                .tint(theme.accent)
                            #endif
                            Text(DialbirdTimeFormatter.formatDuration(ms: totalDurMs))
                                .font(DialbirdTheme.font(12, weight: .medium))
                                .foregroundStyle(theme.overlayTextMuted)
                        } else {
                            Spacer()
                        }
                    }
                }

                ScrollView(.horizontal, showsIndicators: false) {
                    HStack(spacing: 10) {
                        Button {
                            model.store.togglePauseSinglePlayer()
                        } label: {
                            DialbirdPill(
                                title: sp.isPaused ? model.loc("common_play") : model.loc("common_pause"),
                                isSelected: !sp.isPaused,
                                icon: sp.isPaused ? "play.fill" : "pause.fill"
                            )
                        }
                        .buttonStyle(.plain)

                        if sp.isLiveStream {
                            Button { model.store.zapChannel(delta: -1) } label: {
                                DialbirdPill(title: model.loc("player_ch_down"), icon: "chevron.down")
                            }.buttonStyle(.plain)

                            Button { model.store.zapChannel(delta: 1) } label: {
                                DialbirdPill(title: model.loc("player_ch_up"), icon: "chevron.up")
                            }.buttonStyle(.plain)

                            if st.lastChannelId != nil {
                                Button { model.store.recallLastChannel() } label: {
                                    DialbirdPill(title: model.loc("player_last_ch"), icon: "arrow.uturn.backward")
                                }.buttonStyle(.plain)
                            }

                            if sp.canStartOverCurrentProgram {
                                Button { model.store.startOverCurrentProgram() } label: {
                                    DialbirdPill(title: model.loc("guide_start_over_catchup"), icon: "backward.end.fill")
                                }.buttonStyle(.plain)
                            }
                        } else {
                            Button { model.store.seekRelativeSinglePlayer(deltaMs: -15_000) } label: {
                                DialbirdPill(title: "-15s", icon: "gobackward.15")
                            }.buttonStyle(.plain)

                            Button { model.store.seekRelativeSinglePlayer(deltaMs: 30_000) } label: {
                                DialbirdPill(title: "+30s", icon: "goforward.30")
                            }.buttonStyle(.plain)
                        }

                        Button {
                            model.store.cycleAspectMode()
                        } label: {
                            DialbirdPill(title: model.loc("player_aspect_pill"), icon: "aspectratio")
                        }.buttonStyle(.plain)

                        Button {
                            model.store.refreshTrackOptions(slotIndex: 0)
                            showTracksSheet = true
                        } label: {
                            DialbirdPill(title: model.loc("player_audio_tracks"), icon: "captions.bubble")
                        }.buttonStyle(.plain)

                        if sp.feedOptions.count > 1 {
                            ForEach(Array(sp.feedOptions.enumerated()), id: \.offset) { idx, feed in
                                Button {
                                    model.store.switchFeedInPlayer(feedIndex: Int32(idx))
                                } label: {
                                    DialbirdPill(
                                        title: feed.badge.isEmpty ? "Feed \(idx + 1)" : feed.badge,
                                        isSelected: idx == Int(sp.activeFeedIndex)
                                    )
                                }
                                .buttonStyle(.plain)
                            }
                        }

                        Button {
                            model.store.toggleStatsForNerds()
                        } label: {
                            DialbirdPill(title: model.loc("player_stats_for_nerds"), isSelected: st.showStatsForNerds, icon: "chart.bar")
                        }.buttonStyle(.plain)
                    }
                }
            }
            .padding(18)
            .background(theme.overlayCard.opacity(0.9))
        }
    }

    @ViewBuilder
    private func sideMiniGuide(state st: MainUiState) -> some View {
        let nowSec = Int64(Date().timeIntervalSince1970)
        VStack(alignment: .leading, spacing: 10) {
            HStack {
                Text(model.loc("nav_tv_guide"))
                    .font(DialbirdTheme.font(16, weight: .bold))
                    .foregroundStyle(theme.overlayText)
                Spacer()
                Button(model.loc("common_close")) {
                    withAnimation { showSideGuide = false }
                }
                .buttonStyle(.bordered)
            }
            ScrollView {
                LazyVStack(spacing: 8) {
                    ForEach(st.visibleChannels, id: \.channelId) { ch in
                        let cur = st.epgByChannelId[ch.channelId]?.first { $0.startEpochSec <= nowSec && $0.endEpochSec > nowSec }
                        let isCur = ch.channelId == st.singlePlayer.activeChannelId
                        Button {
                            model.store.openChannelInSinglePlayer(
                                channel: ch,
                                feedOptions: [],
                                activeFeedIdx: 0,
                                gameId: nil,
                                originTeamKey: nil,
                                guideProgramStartSec: cur.map { KotlinLong(value: $0.startEpochSec) }
                            )
                        } label: {
                            HStack(spacing: 10) {
                                ChannelLogoBadge(logoUrl: ch.logoUrl, title: ch.title, size: 32)
                                VStack(alignment: .leading, spacing: 2) {
                                    Text(model.store.resolveDisplayChannelTitle(channel: ch, state: st))
                                        .font(DialbirdTheme.font(13, weight: .semibold))
                                        .foregroundStyle(theme.overlayText)
                                        .lineLimit(1)
                                    Text(cur?.title ?? ch.bucket)
                                        .font(DialbirdTheme.font(11))
                                        .foregroundStyle(theme.overlayTextMuted)
                                        .lineLimit(1)
                                }
                                Spacer()
                            }
                            .padding(8)
                            .background(RoundedRectangle(cornerRadius: 10).fill(isCur ? theme.overlayCardFocused : theme.overlayPillIdle))
                        }
                        .buttonStyle(.plain)
                    }
                }
            }
        }
        .padding(16)
        .frame(width: 320)
        .background(theme.overlayCard)
    }

    @ViewBuilder
    private func errorRecoveryOverlay(_ sp: ActivePlaybackState, state st: MainUiState, message: String) -> some View {
        VStack(alignment: .leading, spacing: 12) {
            Text(message)
                .font(DialbirdTheme.font(16, weight: .bold))
                .foregroundStyle(theme.overlayText)

            if let httpCode = sp.lastFailureHttpCode?.intValue {
                Text("HTTP \(httpCode)")
                    .font(DialbirdTheme.font(13, weight: .semibold))
                    .foregroundStyle(theme.warning)
            }

            HStack(spacing: 10) {
                Button(model.loc("common_retry")) {
                    model.store.retryCurrentStream(forceSoftwareDecoder: false, resumePlayback: true)
                }
                .buttonStyle(.borderedProminent)
                .tint(theme.accent)

                if model.store.canOfferSoftwareDecodingForCurrentError() {
                    Button(model.loc("player_decoder_software")) {
                        model.store.retryCurrentStream(forceSoftwareDecoder: true, resumePlayback: true)
                    }
                    .buttonStyle(.bordered)
                }

                if sp.lastFailureHttpCode?.intValue == 403 {
                    Button(model.loc("source_ua_override_label", fallback: "Change User-Agent")) {
                        showUserAgentPicker = true
                    }
                    .buttonStyle(.bordered)
                }

                Button(model.loc("player_copy_playback_details")) {
                    model.copyRedactedDiagnosticsToClipboard()
                }
                .buttonStyle(.bordered)

                Button(model.loc("common_close")) {
                    model.store.closeSinglePlayer()
                }
                .buttonStyle(.bordered)
            }
        }
        .padding(20)
        .frame(maxWidth: 560)
        .background(RoundedRectangle(cornerRadius: 16).fill(theme.overlayCard))
        .overlay(RoundedRectangle(cornerRadius: 16).strokeBorder(theme.overlayBorder, lineWidth: 1))
    }

    @ViewBuilder
    private func tracksAndOptionsSheet(_ sp: ActivePlaybackState, state st: MainUiState) -> some View {
        NavigationStack {
            Form {
                Section(model.loc("player_audio_tracks")) {
                    ForEach(sp.audioTracks, id: \.trackId) { track in
                        Button {
                            model.store.selectAudioTrack(option: track)
                        } label: {
                            HStack {
                                Text(track.label)
                                Spacer()
                                if track.isSelected { Image(systemName: "checkmark") }
                            }
                        }
                    }
                }
                Section(model.loc("player_captions_subtitles")) {
                    Button(model.loc("player_captions_off_disable")) {
                        model.store.selectSubtitleTrack(option: nil)
                    }
                    ForEach(sp.subtitleTracks, id: \.trackId) { track in
                        Button {
                            model.store.selectSubtitleTrack(option: track)
                        } label: {
                            HStack {
                                Text(track.label)
                                Spacer()
                                if track.isSelected { Image(systemName: "checkmark") }
                            }
                        }
                    }
                }
                Section(model.loc("player_sleep_timer")) {
                    HStack {
                        ForEach([0, 15, 30, 60, 90], id: \.self) { mins in
                            Button(mins == 0 ? model.loc("common_off") : "\(mins)m") {
                                model.store.setSleepTimerMinutes(minutes: mins == 0 ? nil : KotlinInt(value: Int32(mins)))
                            }
                            .buttonStyle(.bordered)
                        }
                    }
                }
            }
            .navigationTitle(model.loc("common_options"))
            .toolbar {
                ToolbarItem(placement: .confirmationAction) {
                    Button(model.loc("common_done")) { showTracksSheet = false }
                }
            }
        }
    }

    @ViewBuilder
    private func userAgentRecoverySheet(state st: MainUiState) -> some View {
        NavigationStack {
            List {
                ForEach(UserAgentPresets.shared.PRESETS, id: \.id) { preset in
                    Button {
                        model.store.setDefaultUserAgent(ua: preset.userAgent)
                        showUserAgentPicker = false
                        model.store.retryCurrentStream(forceSoftwareDecoder: false, resumePlayback: true)
                    } label: {
                        VStack(alignment: .leading, spacing: 4) {
                            Text(preset.label)
                                .font(DialbirdTheme.font(15, weight: .semibold))
                            Text(preset.userAgent)
                                .font(DialbirdTheme.font(12))
                                .foregroundStyle(.secondary)
                        }
                    }
                }
            }
            .navigationTitle(model.loc("source_ua_override_label", fallback: "User-Agent Preset"))
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button(model.loc("common_close")) { showUserAgentPicker = false }
                }
            }
        }
    }

    @ViewBuilder
    private func statsOverlay(_ snap: StreamDiagnosticsSnapshot) -> some View {
        VStack(alignment: .leading, spacing: 4) {
            Text(model.loc("player_stats_header"))
                .font(DialbirdTheme.font(12, weight: .bold))
            Text("\(snap.videoWidth)x\(snap.videoHeight) @ \(String(format: "%.1f", snap.frameRate))fps · \(snap.decoderMode)")
                .font(DialbirdTheme.font(11))
            Text("Audio: \(snap.audioChannels)ch \(snap.audioSampleRateHz)Hz · Buffer: \(snap.bufferedDurationMs)ms")
                .font(DialbirdTheme.font(11))
        }
        .padding(10)
        .foregroundStyle(theme.overlayText)
        .background(RoundedRectangle(cornerRadius: 10).fill(theme.overlayCard.opacity(0.9)))
    }

    private func startPositionPolling() {
        pollTask?.cancel()
        pollTask = Task { @MainActor in
            while !Task.isCancelled {
                if model.playbackEngine.hasSlot(slotId: 0) {
                    let handle = model.playbackEngine.acquireSlot(slotId: 0)
                    currentPosMs = handle.currentPositionMs()?.int64Value ?? 0
                    totalDurMs = handle.durationMs()?.int64Value ?? 0
                }
                try? await Task.sleep(nanoseconds: 500_000_000)
            }
        }
    }
}

#if !os(tvOS)
private struct AirPlayRoutePickerRepresentable: UIViewRepresentable {
    func makeUIView(context: Context) -> AVRoutePickerView {
        let view = AVRoutePickerView()
        view.activeTintColor = .systemTeal
        view.tintColor = .white
        view.prioritizesVideoDevices = true
        return view
    }
    func updateUIView(_ uiView: AVRoutePickerView, context: Context) {}
}
#endif
