import SwiftUI
import UIKit
import AVKit
import DialbirdCore

struct PlayerOverlayView: View {
    @Environment(AppModel.self) private var model
    @Environment(\.dialbirdTheme) private var theme

    @State private var showControls = true
    @State private var showSideGuide = false
    @State private var showTracksSheet = false
    @State private var showUserAgentPicker = false
    @State private var showManualCatchupSheet = false
    @State private var showVariantsSheet = false
    @State private var showEpisodesSheet = false
    @State private var showChaptersSheet = false
    @State private var showSubSyncBar = false
    @State private var customCatchupOffsetMin = 45
    @State private var currentPosMs: Int64 = 0
    @State private var totalDurMs: Int64 = 0
    @State private var scrubPosMs: Double = 0
    @State private var isScrubbing = false
    @State private var pollTask: Task<Void, Never>?
    @State private var formatTelemetry = AppleFormatBadgeTelemetry()
    @State private var showStreamLockPopup = false
    @State private var lastPopupRevision: UInt64 = 0
    @State private var popupDismissTask: Task<Void, Never>?
    @State private var autoSkippedBannerText: String?
    @State private var autoSkippedUndoPosMs: Int64?
    @State private var autoSkipBannerTask: Task<Void, Never>?
    @State private var autoSkippedLocalIds: Set<String> = []
    @State private var gestureHudText: String?
    @State private var gestureHudTask: Task<Void, Never>?
    @State private var dragStartBrightness: CGFloat?
    @State private var dragStartGainPercent: Int?

    var body: some View {
        let st = model.uiState
        let sp = st.singlePlayer
        let activeCues = model.subtitleCues.isEmpty
            ? (model.playbackEngine.slotState(slotId: 0)?.cues ?? [])
            : model.subtitleCues

        ZStack {
            Color.black.ignoresSafeArea()

            VideoSlotSurface(slotId: 0, engine: model.playbackEngine, aspectMode: sp.aspectMode)
                .ignoresSafeArea()
                #if !os(tvOS)
                .overlay {
                    mobileGestureSurface(sp: sp, state: st)
                }
                #endif

            #if os(tvOS)
            // Keep a focusable trigger when chrome is dismissed so tvOS users can always summon controls.
            if !showControls && !showSideGuide && sp.errorMessage == nil {
                Button {
                    withAnimation(.easeInOut(duration: 0.2)) {
                        showControls = true
                    }
                } label: {
                    Color.clear
                        .contentShape(Rectangle())
                        .frame(maxWidth: .infinity, maxHeight: .infinity)
                }
                .buttonStyle(.plain)
                .onMoveCommand { _ in
                    withAnimation(.easeInOut(duration: 0.2)) {
                        showControls = true
                    }
                }
            }
            #endif

            // Subtitle / Closed Captions Overlay (respects subUseMargins)
            if !activeCues.isEmpty {
                VStack {
                    Spacer()
                    VStack(spacing: 4) {
                        ForEach(Array(activeCues.enumerated()), id: \.offset) { _, cue in
                            if !cue.text.isEmpty {
                                Text(cue.text)
                                    .font(DialbirdTheme.font(st.isTvDevice ? 22 : 16, weight: .semibold))
                                    .foregroundStyle(.white)
                                    .multilineTextAlignment(.center)
                                    .padding(.horizontal, 12)
                                    .padding(.vertical, 6)
                                    .background(RoundedRectangle(cornerRadius: 8).fill(Color.black.opacity(0.75)))
                            }
                        }
                    }
                    .padding(.horizontal, st.subUseMargins ? 48 : 24)
                    .padding(.bottom, showControls ? (st.subUseMargins ? 148 : 130) : (st.subUseMargins ? 52 : 28))
                }
                .allowsHitTesting(false)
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

            // Plex-style auto-fading stream-lock format badge pop-up (gated by showFormatBadges)
            if st.showFormatBadges && showStreamLockPopup && !formatTelemetry.badgePills.isEmpty {
                VStack {
                    HStack {
                        Spacer()
                        streamLockBadgePopup(pills: formatTelemetry.badgePills)
                            .padding(.top, showControls ? 76 : 20)
                            .padding(.trailing, 20)
                    }
                    Spacer()
                }
                .allowsHitTesting(false)
                .transition(.move(edge: .top).combined(with: .opacity))
            }

            // Non-obscuring edge subtitle sync bar
            if showSubSyncBar {
                VStack {
                    Spacer()
                    HStack {
                        Spacer()
                        edgeSubtitleSyncBar(state: st)
                            .padding(.trailing, 18)
                            .padding(.bottom, showControls ? 136 : 24)
                    }
                }
                .transition(.move(edge: .bottom).combined(with: .opacity))
            }

            if let hudText = gestureHudText {
                Text(hudText)
                    .font(DialbirdTheme.font(14, weight: .bold))
                    .foregroundStyle(theme.overlayText)
                    .padding(.horizontal, 16)
                    .padding(.vertical, 10)
                    .background(Capsule().fill(theme.overlayCard.opacity(0.92)))
                    .overlay(Capsule().strokeBorder(theme.overlayBorder, lineWidth: 1))
                    .allowsHitTesting(false)
            }

            if let skipBanner = autoSkippedBannerText {
                VStack {
                    HStack(spacing: 10) {
                        Image(systemName: "forward.end.fill")
                            .foregroundStyle(theme.accentText)
                        Text(skipBanner)
                            .font(DialbirdTheme.font(13, weight: .semibold))
                            .foregroundStyle(theme.overlayText)
                        if let undoPos = autoSkippedUndoPosMs {
                            Button(model.loc("common_undo", fallback: "Undo")) {
                                currentPosMs = undoPos
                                model.store.seekToSinglePlayer(positionMs: undoPos)
                                withAnimation { autoSkippedBannerText = nil }
                            }
                            .buttonStyle(.bordered)
                        }
                    }
                    .padding(.horizontal, 14)
                    .padding(.vertical, 8)
                    .background(Capsule().fill(theme.overlayCard.opacity(0.94)))
                    .overlay(Capsule().strokeBorder(theme.overlayBorder, lineWidth: 1))
                    .padding(.top, showControls ? 74 : 20)
                    Spacer()
                }
                .transition(.opacity)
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
                        statsOverlay(snap, state: st, sp: sp)
                        Spacer()
                    }
                    Spacer()
                }
                .padding(20)
            }

            if (sp.isJellyfinPlayback || sp.isPlexPlayback || (sp.isIptvVodPlayback && st.introDbEnabled)),
               st.jellyfinSkipMode != .off,
               let skipSeg = sp.activeMediaSegments.first(where: { seg in
                   (seg.type == .intro || seg.type == .outro || seg.type == .commercial) &&
                   currentPosMs >= seg.startMs &&
                   currentPosMs < seg.endMs
               }) {
                let skipTitle: String = {
                    switch skipSeg.type {
                    case .outro: return model.loc("player_skip_credits")
                    case .commercial: return model.loc("player_skip_commercial")
                    default: return model.loc("player_skip_intro")
                    }
                }()
                VStack {
                    Spacer()
                    HStack {
                        Spacer()
                        Button {
                            if sp.isJellyfinPlayback {
                                model.skipActiveMediaSegment()
                            } else {
                                let target = max(currentPosMs, skipSeg.endMs)
                                currentPosMs = target
                                model.store.seekToSinglePlayer(positionMs: target)
                            }
                        } label: {
                            DialbirdPill(
                                title: skipTitle,
                                isSelected: true,
                                icon: "forward.end.fill"
                            )
                        }
                        .buttonStyle(.plain)
                    }
                    .padding(.horizontal, 24)
                    .padding(.bottom, showControls ? 116 : 36)
                }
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
        .sheet(isPresented: $showManualCatchupSheet) {
            if let ch = activeChannel(for: sp, state: st) {
                manualCatchupSheet(channel: ch, state: st)
            }
        }
        .sheet(isPresented: $showVariantsSheet) {
            streamVariantsSheet(sp)
        }
        .sheet(isPresented: $showEpisodesSheet) {
            episodesSwitcherSheet(sp)
        }
        .sheet(isPresented: $showChaptersSheet) {
            chaptersSheet(sp)
        }
        .sheet(isPresented: Binding(
            get: {
                let cd = st.catchupDiagnostics
                return cd.isLoading || cd.report != nil || cd.error != nil
            },
            set: { if !$0 { model.dismissCatchupDiagnostics() } }
        )) {
            catchupDiagnosticsSheet(st.catchupDiagnostics)
        }
        .onAppear {
            model.playbackEngine.setSubUseMargins(st.subUseMargins)
            refreshFormatTelemetry(showFormatBadges: st.showFormatBadges)
            startPositionPolling()
        }
        .onChange(of: st.subUseMargins) { _, newValue in
            model.playbackEngine.setSubUseMargins(newValue)
        }
        .onChange(of: st.showFormatBadges) { _, enabled in
            if !enabled {
                popupDismissTask?.cancel()
                withAnimation { showStreamLockPopup = false }
            }
        }
        .onReceive(NotificationCenter.default.publisher(for: .dialbirdFormatTelemetryDidChange)) { _ in
            refreshFormatTelemetry(showFormatBadges: model.uiState.showFormatBadges)
        }
        .onDisappear {
            pollTask?.cancel()
            popupDismissTask?.cancel()
            autoSkipBannerTask?.cancel()
            gestureHudTask?.cancel()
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
                model.store.closeSinglePlayer(resumeGuidePreview: true)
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
                        model.store.closeSinglePlayer(resumeGuidePreview: true)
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

                let engineBadge = sp.activeEngineBackend.isEmpty
                    ? (model.playbackEngine.slotState(slotId: 0)?.activeEngineBackend ?? "")
                    : sp.activeEngineBackend
                if !engineBadge.isEmpty {
                    Text(engineBadge)
                        .font(DialbirdTheme.font(11, weight: .bold))
                        .padding(.horizontal, 8)
                        .padding(.vertical, 4)
                        .background(Capsule().fill(theme.overlayPillIdle))
                        .foregroundStyle(theme.accentText)
                }

                if sp.isPlexPlayback {
                    if !sp.activePlexPlayMethod.isEmpty {
                        Text(sp.activePlexPlayMethod)
                            .font(DialbirdTheme.font(11, weight: .bold))
                            .padding(.horizontal, 8)
                            .padding(.vertical, 4)
                            .background(Capsule().fill(theme.overlayPillIdle))
                            .foregroundStyle(theme.liveGreen)
                    }
                    if !sp.activePlexRouteTier.isEmpty {
                        Text(sp.activePlexRouteTier)
                            .font(DialbirdTheme.font(11, weight: .bold))
                            .padding(.horizontal, 8)
                            .padding(.vertical, 4)
                            .background(Capsule().fill(theme.overlayPillIdle))
                            .foregroundStyle(theme.overlayText)
                    }
                }

                if sp.audioGainPercent > 100 {
                    Text("\(sp.audioGainPercent)%")
                        .font(DialbirdTheme.font(11, weight: .bold))
                        .padding(.horizontal, 8)
                        .padding(.vertical, 4)
                        .background(Capsule().fill(theme.overlayPillIdle))
                        .foregroundStyle(theme.overlayText)
                }

                if st.showFormatBadges && !formatTelemetry.badgePills.isEmpty {
                    HStack(spacing: 6) {
                        ForEach(formatTelemetry.badgePills, id: \.self) { pill in
                            Text(pill)
                                .font(DialbirdTheme.font(10, weight: .bold))
                                .padding(.horizontal, 8)
                                .padding(.vertical, 4)
                                .background(Capsule().fill(theme.accent.opacity(0.24)))
                                .overlay(Capsule().strokeBorder(theme.accent.opacity(0.65), lineWidth: 1))
                                .foregroundStyle(theme.overlayText)
                        }
                    }
                } else if sp.decodedHeight > 0 {
                    Text("\(sp.decodedWidth)x\(sp.decodedHeight)")
                        .font(DialbirdTheme.font(11, weight: .bold))
                        .padding(.horizontal, 8)
                        .padding(.vertical, 4)
                        .background(Capsule().fill(theme.overlayPillIdle))
                        .foregroundStyle(theme.overlayText)
                }

                #if !os(tvOS)
                if st.supportsHandheldPip && model.playbackEngine.canStartPictureInPicture(slotId: 0) {
                    Button {
                        model.playbackEngine.togglePictureInPicture(slotId: 0)
                    } label: {
                        DialbirdPill(title: model.loc("player_pip_btn", fallback: "PiP"), icon: "pip.enter")
                    }
                    .buttonStyle(.plain)
                }
                AirPlayRoutePickerRepresentable()
                    .frame(width: 32, height: 32)
                #endif

                if st.enabledModules.iptvLive {
                    Button {
                        withAnimation { showSideGuide.toggle() }
                    } label: {
                        DialbirdPill(title: model.loc("nav_tv_guide"), isSelected: showSideGuide, icon: "sidebar.right")
                    }
                    .buttonStyle(.plain)
                }
            }
            .padding(18)
            .background(theme.overlayCard.opacity(0.88))

            Spacer()

            // Bottom Bar
            VStack(spacing: 12) {
                if isScrubbing,
                   sp.jellyfinTrickplay != nil,
                   let tileSpec = model.store.buildActiveJellyfinTrickplayTileSpec(positionMs: Int64(scrubPosMs)) {
                    TrickplayTilePreviewView(
                        spec: tileSpec,
                        timestampMs: Int64(scrubPosMs)
                    )
                    .transition(.opacity)
                }

                if !sp.isLiveStream || sp.isSeekable {
                    HStack(spacing: 10) {
                        Text(DialbirdTimeFormatter.formatDuration(ms: isScrubbing ? Int64(scrubPosMs) : currentPosMs))
                            .font(DialbirdTheme.font(12, weight: .medium))
                            .foregroundStyle(theme.overlayTextMuted)
                        if totalDurMs > 0 {
                            #if !os(tvOS)
                            Slider(
                                value: $scrubPosMs,
                                in: 0...Double(totalDurMs),
                                onEditingChanged: { editing in
                                    isScrubbing = editing
                                    if !editing {
                                        let target = Int64(scrubPosMs)
                                        currentPosMs = target
                                        model.store.seekToSinglePlayer(positionMs: target)
                                    }
                                }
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

                        if let activeCh = activeChannel(for: sp, state: st),
                           (sp.isLiveStream || sp.isCatchupPlayback),
                           (activeCh.hasCatchup || sp.canStartOverCurrentProgram) {
                            Button {
                                showManualCatchupSheet = true
                            } label: {
                                DialbirdPill(title: model.loc("catchup_go_back_to_btn"), icon: "clock.arrow.2.circlepath")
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

                        if sp.streamVariants.count > 1 {
                            Button {
                                showVariantsSheet = true
                            } label: {
                                DialbirdPill(
                                    title: model.loc("player_stream_variants"),
                                    icon: "arrow.triangle.branch"
                                )
                            }.buttonStyle(.plain)
                        }

                        let episodes = sp.adjacentEpisodes.isEmpty ? model.store.getAdjacentSeriesEpisodes() : sp.adjacentEpisodes
                        if episodes.count > 1 {
                            Button {
                                showEpisodesSheet = true
                            } label: {
                                DialbirdPill(
                                    title: model.loc("player_episodes"),
                                    icon: "list.number"
                                )
                            }.buttonStyle(.plain)
                        }

                        if !sp.jellyfinChapters.isEmpty {
                            Button {
                                showChaptersSheet = true
                            } label: {
                                DialbirdPill(
                                    title: model.loc("player_chapters"),
                                    icon: "bookmark"
                                )
                            }.buttonStyle(.plain)
                        }

                        if !sp.subtitleTracks.isEmpty || !sp.isLiveStream {
                            Button {
                                withAnimation(.easeInOut(duration: 0.18)) {
                                    showSubSyncBar.toggle()
                                }
                            } label: {
                                DialbirdPill(
                                    title: model.loc("player_subtitle_sync"),
                                    isSelected: showSubSyncBar || st.captionStyle.offsetMs != 0,
                                    icon: "timer"
                                )
                            }.buttonStyle(.plain)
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
        let httpCode = sp.lastFailureHttpCode?.int32Value
        let category = PlaybackRecoveryPolicy.shared.classifyFailure(
            errorCode: sp.errorCode,
            httpStatusCode: sp.lastFailureHttpCode,
            isDecoderFailure: sp.isDecoderFailure
        )
        let hint = PlaybackRecoveryPolicy.shared.resolveRecoveryHint(
            category: category,
            httpStatusCode: sp.lastFailureHttpCode
        )
        let isProvider456Like = (hint == .providerHttp456 || httpCode == 456 || httpCode == 458 || httpCode == 511)

        VStack(alignment: .leading, spacing: 12) {
            Text(message)
                .font(DialbirdTheme.font(16, weight: .bold))
                .foregroundStyle(theme.overlayText)

            if let httpCode {
                Text("HTTP \(httpCode)")
                    .font(DialbirdTheme.font(13, weight: .semibold))
                    .foregroundStyle(theme.warning)
            }

            if let reasonText = recoveryGuidanceText(hint: hint, httpCode: httpCode) {
                Text(reasonText)
                    .font(DialbirdTheme.font(12))
                    .foregroundStyle(theme.overlayTextMuted)
            }

            ScrollView(.horizontal, showsIndicators: false) {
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

                    if hint == .authHttp403 || isProvider456Like || httpCode == 403 {
                        Button(model.loc("source_ua_override_label", fallback: "Change User-Agent")) {
                            showUserAgentPicker = true
                        }
                        .buttonStyle(.bordered)
                    }

                    #if !os(tvOS)
                    Button(model.loc("player_copy_playback_details")) {
                        model.copyRedactedDiagnosticsToClipboard()
                    }
                    .buttonStyle(.bordered)
                    #endif

                    Button(model.loc("common_close")) {
                        model.store.closeSinglePlayer(resumeGuidePreview: true)
                    }
                    .buttonStyle(.bordered)
                }
            }
        }
        .padding(20)
        .frame(maxWidth: 560)
        .background(RoundedRectangle(cornerRadius: 16).fill(theme.overlayCard))
        .overlay(RoundedRectangle(cornerRadius: 16).strokeBorder(theme.overlayBorder, lineWidth: 1))
    }

    private func recoveryGuidanceText(hint: PlaybackRecoveryHint, httpCode: Int32?) -> String? {
        if httpCode == 456 || httpCode == 458 || httpCode == 511 || hint == .providerHttp456 {
            return model.loc("player_recovery_reason_http_456")
        }
        switch hint {
        case .decoder: return model.loc("player_recovery_reason_decoder")
        case .authHttp403: return model.loc("player_recovery_reason_http_403")
        case .auth: return model.loc("player_recovery_reason_auth")
        case .notFound: return model.loc("player_recovery_reason_not_found")
        case .rateLimit: return model.loc("player_recovery_reason_rate_limit")
        case .server: return model.loc("player_recovery_reason_server")
        case .network: return model.loc("player_recovery_reason_network")
        case .transportBlocked: return model.loc("player_recovery_reason_transport")
        default: return nil
        }
    }

    @ViewBuilder
    private func tracksAndOptionsSheet(_ sp: ActivePlaybackState, state st: MainUiState) -> some View {
        let chId = sp.activeChannelId.isEmpty ? nil : sp.activeChannelId
        let currentEnginePref = chId
            .flatMap { st.channelPrefs[$0]?.preferredEngine }
            .map { PlaybackEnginePreference.companion.fromString(raw: $0) }
            ?? st.playbackEnginePreference
        let currentGain = Int(sp.audioGainPercent)
        let activeEngine = sp.activeEngineBackend.isEmpty
            ? (model.playbackEngine.slotState(slotId: 0)?.activeEngineBackend ?? "")
            : sp.activeEngineBackend

        NavigationStack {
            Form {
                Section(model.loc("player_audio_boost_title")) {
                    HStack {
                        Text(model.loc("player_audio_boost_current"))
                        Spacer()
                        Text("\(currentGain)%")
                            .font(DialbirdTheme.font(14, weight: .bold))
                    }
                    #if os(tvOS)
                    ScrollView(.horizontal, showsIndicators: false) {
                        HStack(spacing: 8) {
                            Button("-10%") {
                                model.setAudioGainPercent(max(100, currentGain - 10), channelId: chId)
                            }
                            .buttonStyle(.bordered)
                            ForEach([100, 125, 150, 175, 200], id: \.self) { pct in
                                Button("\(pct)%") {
                                    model.setAudioGainPercent(pct, channelId: chId)
                                }
                                .buttonStyle(.borderedProminent)
                                .tint(currentGain == pct ? theme.accent : theme.pillIdle)
                            }
                            Button("+10%") {
                                model.setAudioGainPercent(min(200, currentGain + 10), channelId: chId)
                            }
                            .buttonStyle(.bordered)
                        }
                    }
                    #else
                    Slider(
                        value: Binding(
                            get: { Double(currentGain) },
                            set: { model.setAudioGainPercent(Int($0.rounded()), channelId: chId) }
                        ),
                        in: 100...200,
                        step: 5
                    )
                    .tint(theme.accent)
                    HStack(spacing: 8) {
                        Button("-10%") {
                            model.setAudioGainPercent(max(100, currentGain - 10), channelId: chId)
                        }
                        .buttonStyle(.bordered)
                        Button("100%") {
                            model.setAudioGainPercent(100, channelId: chId)
                        }
                        .buttonStyle(.bordered)
                        Button("+10%") {
                            model.setAudioGainPercent(min(200, currentGain + 10), channelId: chId)
                        }
                        .buttonStyle(.bordered)
                    }
                    #endif
                }

                Section(model.loc("player_engine_section")) {
                    if !activeEngine.isEmpty {
                        HStack {
                            Text(model.loc("player_engine_active_label"))
                            Spacer()
                            Text(activeEngine)
                                .foregroundStyle(.secondary)
                        }
                    }
                    Picker(model.loc("player_engine_override_label"), selection: Binding(
                        get: { currentEnginePref },
                        set: { model.setPlaybackEnginePreference($0, channelId: chId) }
                    )) {
                        Text(model.loc("settings_engine_auto")).tag(PlaybackEnginePreference.auto)
                        Text(model.loc("settings_engine_primary")).tag(PlaybackEnginePreference.primary)
                        Text(model.loc("settings_engine_compatibility")).tag(PlaybackEnginePreference.compatibility)
                    }
                    Button(model.loc("player_engine_reload_stream")) {
                        showTracksSheet = false
                        model.store.retryCurrentStream(forceSoftwareDecoder: false, resumePlayback: true)
                    }
                    .buttonStyle(.bordered)
                }

                if let activeCh = activeChannel(for: sp, state: st) {
                    Section(model.loc("catchup_diagnostics_section")) {
                        Button(model.loc("catchup_test_btn")) {
                            showTracksSheet = false
                            model.runCatchupDiagnostics(channel: activeCh)
                        }
                    }
                }

                if sp.isPlexPlayback {
                    let plexTarget = model.store.activeTarget as? ActivePlaybackTarget.PlexItemTarget
                    let currentPlexMode = plexTarget?.plan.playbackMode ?? st.plex.preferredPlaybackMode
                    Section(model.loc("settings_plex_av_title")) {
                        Picker(model.loc("settings_plex_play_mode_title"), selection: Binding(
                            get: { currentPlexMode },
                            set: { newMode in
                                model.setPlexPreferredPlaybackMode(newMode)
                                if let pt = plexTarget {
                                    showTracksSheet = false
                                    model.openPlexPlayback(
                                        item: pt.item,
                                        nextEpisode: pt.nextEpisode,
                                        episodeQueue: pt.episodeQueue,
                                        modeOverride: newMode,
                                        overrideStartPositionMs: max(0, currentPosMs)
                                    )
                                }
                            }
                        )) {
                            Text(model.loc("plex_mode_auto")).tag(PlexPlaybackMode.auto)
                            Text(model.loc("plex_mode_direct_play")).tag(PlexPlaybackMode.forceDirectPlay)
                            Text(model.loc("plex_mode_direct_stream")).tag(PlexPlaybackMode.forceDirectStream)
                            Text(model.loc("plex_mode_transcode")).tag(PlexPlaybackMode.controlledTranscode)
                        }

                        Picker(model.loc("settings_av_dovi_title"), selection: Binding(
                            get: { st.doviProfile7Mode },
                            set: { model.store.setDoviProfile7Mode(mode: $0) }
                        )) {
                            Text(model.loc("settings_av_dovi_convert_81")).tag(DoviProfile7Mode.companion.fromString(raw: "CONVERT_TO_8_1"))
                            Text(model.loc("settings_av_dovi_pass_raw")).tag(DoviProfile7Mode.companion.fromString(raw: "PASS_RAW"))
                            Text(model.loc("settings_av_dovi_force_hdr10")).tag(DoviProfile7Mode.companion.fromString(raw: "FORCE_HDR10"))
                        }

                        VStack(alignment: .leading, spacing: 6) {
                            Text(model.loc("settings_av_pgs_brightness_title", Int64(st.pgsHdrBrightnessPercent)))
                                .font(DialbirdTheme.font(13, weight: .semibold))
                            ScrollView(.horizontal, showsIndicators: false) {
                                HStack(spacing: 8) {
                                    ForEach([30, 50, 70, 85, 100], id: \.self) { pct in
                                        Button("\(pct)%") {
                                            model.store.setPgsHdrBrightnessPercent(percent: Int32(pct))
                                        }
                                        .buttonStyle(.borderedProminent)
                                        .tint(st.pgsHdrBrightnessPercent == Int32(pct) ? theme.accent : theme.pillIdle)
                                    }
                                }
                            }
                        }
                    }
                }

                Section(model.loc("player_audio_tracks")) {
                    ForEach(sp.audioTracks, id: \.trackId) { track in
                        Button {
                            model.store.selectAudioTrack(option: track)
                            if sp.isPlexPlayback,
                               let plexTarget = model.store.activeTarget as? ActivePlaybackTarget.PlexItemTarget,
                               let part = plexTarget.item.primaryPart {
                                let audioStreams = part.streams.filter { $0.isAudio }
                                if let matched = matchingPlexStream(track: track, streams: audioStreams) {
                                    Task {
                                        _ = await model.persistSelectedPartStreams(
                                            partId: part.id,
                                            audioStreamId: matched.id,
                                            subtitleStreamId: nil
                                        )
                                    }
                                }
                            }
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
                        if sp.isPlexPlayback,
                           let plexTarget = model.store.activeTarget as? ActivePlaybackTarget.PlexItemTarget,
                           let part = plexTarget.item.primaryPart {
                            Task {
                                _ = await model.persistSelectedPartStreams(
                                    partId: part.id,
                                    audioStreamId: nil,
                                    subtitleStreamId: 0
                                )
                            }
                        }
                    }
                    ForEach(sp.subtitleTracks, id: \.trackId) { track in
                        Button {
                            model.store.selectSubtitleTrack(option: track)
                            if sp.isPlexPlayback,
                               let plexTarget = model.store.activeTarget as? ActivePlaybackTarget.PlexItemTarget,
                               let part = plexTarget.item.primaryPart {
                                let subStreams = part.streams.filter { $0.isSubtitle }
                                if let matched = matchingPlexStream(track: track, streams: subStreams) {
                                    Task {
                                        _ = await model.persistSelectedPartStreams(
                                            partId: part.id,
                                            audioStreamId: nil,
                                            subtitleStreamId: matched.id
                                        )
                                    }
                                }
                            }
                        } label: {
                            HStack {
                                Text(track.label)
                                Spacer()
                                if track.isSelected { Image(systemName: "checkmark") }
                            }
                        }
                    }

                    Button {
                        showTracksSheet = false
                        withAnimation(.easeInOut(duration: 0.18)) {
                            showSubSyncBar = true
                        }
                    } label: {
                        HStack {
                            Text(model.loc("player_sub_sync_title"))
                            Spacer()
                            Text("\(st.captionStyle.offsetMs >= 0 ? "+" : "")\(st.captionStyle.offsetMs)ms")
                                .foregroundStyle(.secondary)
                        }
                    }
                }

                if sp.isJellyfinPlayback || (sp.isIptvVodPlayback && st.introDbEnabled) {
                    Section(model.loc("player_skip_mode_label")) {
                        Picker(model.loc("player_skip_mode_label"), selection: Binding(
                            get: { st.jellyfinSkipMode },
                            set: { model.store.setJellyfinSkipSegmentMode(mode: $0) }
                        )) {
                            Text(model.loc("player_skip_mode_off")).tag(JellyfinSkipSegmentMode.off)
                            Text(model.loc("player_skip_mode_prompt")).tag(JellyfinSkipSegmentMode.prompt)
                            Text(model.loc("player_skip_mode_auto")).tag(JellyfinSkipSegmentMode.autoSkip)
                        }
                        .pickerStyle(.segmented)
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
    private func manualCatchupSheet(channel: ChannelEntity, state st: MainUiState) -> some View {
        let nowSec = Int64(Date().timeIntervalSince1970)
        let maxOffsetMin = max(120, Int(max(1, channel.catchupDays)) * 24 * 60)
        let targetEpochSec = nowSec - Int64(customCatchupOffsetMin) * 60
        let tz = DialbirdTimeFormatter.resolvedTimeZone(useDeviceLocal: st.useDeviceLocalTimezone, manualId: st.manualTimezoneId)
        let targetClock = DialbirdTimeFormatter.formatClockTime(epochSec: targetEpochSec, use24Hour: st.use24HourTime, timeZone: tz)

        NavigationStack {
            Form {
                Section(model.loc("catchup_quick_offsets_header")) {
                    ScrollView(.horizontal, showsIndicators: false) {
                        HStack(spacing: 10) {
                            ForEach([15, 30, 60, 120], id: \.self) { mins in
                                let label = mins >= 60 ? "-\(mins / 60)h" : "-\(mins)m"
                                Button(label) {
                                    let startSec = nowSec - Int64(mins) * 60
                                    showManualCatchupSheet = false
                                    model.playManualCatchup(channel: channel, startEpochSec: startSec, durationMinutes: 120)
                                }
                                .buttonStyle(.borderedProminent)
                                .tint(theme.accent)
                            }
                        }
                    }
                }

                Section(model.loc("catchup_custom_offset_header")) {
                    HStack {
                        Text(model.loc("catchup_target_start_time"))
                        Spacer()
                        Text("\(targetClock) (-\(customCatchupOffsetMin)m)")
                            .font(DialbirdTheme.font(14, weight: .bold))
                    }
                    HStack(spacing: 8) {
                        Button("-1h") {
                            customCatchupOffsetMin = min(maxOffsetMin, customCatchupOffsetMin + 60)
                        }
                        .buttonStyle(.bordered)
                        Button("-15m") {
                            customCatchupOffsetMin = min(maxOffsetMin, customCatchupOffsetMin + 15)
                        }
                        .buttonStyle(.bordered)
                        Button("+15m") {
                            customCatchupOffsetMin = max(5, customCatchupOffsetMin - 15)
                        }
                        .buttonStyle(.bordered)
                        Button("+1h") {
                            customCatchupOffsetMin = max(5, customCatchupOffsetMin - 60)
                        }
                        .buttonStyle(.bordered)
                    }
                    Button(model.loc("catchup_play_selected_btn")) {
                        showManualCatchupSheet = false
                        model.playManualCatchup(channel: channel, startEpochSec: targetEpochSec, durationMinutes: 120)
                    }
                    .buttonStyle(.borderedProminent)
                }

                Section(model.loc("catchup_diagnostics_section")) {
                    Button(model.loc("catchup_test_btn")) {
                        showManualCatchupSheet = false
                        model.runCatchupDiagnostics(channel: channel)
                    }
                }
            }
            .navigationTitle(model.loc("catchup_go_back_to_title"))
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button(model.loc("common_close")) { showManualCatchupSheet = false }
                }
            }
        }
    }

    @ViewBuilder
    private func catchupDiagnosticsSheet(_ diag: CatchupDiagnosticsState) -> some View {
        NavigationStack {
            Form {
                if diag.isLoading {
                    Section {
                        HStack(spacing: 12) {
                            ProgressView()
                            Text(model.loc("catchup_diagnostics_probing"))
                        }
                    }
                } else if let report = diag.report {
                    Section(diag.channelTitle.isEmpty ? report.channelId : diag.channelTitle) {
                        diagnosticRow(model.loc("catchup_diag_flag"), value: report.hasCatchupFlag ? model.loc("common_yes") : model.loc("common_no"))
                        diagnosticRow(model.loc("catchup_diag_type"), value: report.catchupType.isEmpty ? "—" : report.catchupType)
                        diagnosticRow(model.loc("catchup_diag_days"), value: "\(report.catchupDays)")
                        diagnosticRow(model.loc("catchup_diag_template"), value: report.templatePresent ? model.loc("common_yes") : model.loc("common_no"))
                        diagnosticRow(model.loc("catchup_diag_url_built"), value: report.urlConstructed ? model.loc("common_yes") : model.loc("common_no"))
                        diagnosticRow(
                            model.loc("catchup_diag_reachable"),
                            value: report.probeAttempted
                                ? (report.probeReachable ? model.loc("common_yes") : model.loc("common_no"))
                                : model.loc("catchup_diag_not_attempted")
                        )
                        if let statusCode = report.httpStatusCode?.int32Value {
                            diagnosticRow("HTTP", value: "\(statusCode)")
                        }
                        if let cType = report.contentType, !cType.isEmpty {
                            diagnosticRow("Content-Type", value: cType)
                        }
                        if !report.resolvedSampleUrlRedacted.isEmpty {
                            VStack(alignment: .leading, spacing: 4) {
                                Text(model.loc("catchup_diag_redacted_url"))
                                    .font(DialbirdTheme.font(12, weight: .semibold))
                                Text(report.resolvedSampleUrlRedacted)
                                    .font(.caption.monospaced())
                                    .foregroundStyle(.secondary)
                            }
                        }
                        if !report.detail.isEmpty {
                            Text(report.detail)
                                .font(DialbirdTheme.font(12))
                                .foregroundStyle(.secondary)
                        }
                    }
                } else if let err = diag.error {
                    Section(diag.channelTitle) {
                        Text(err)
                            .foregroundStyle(.red)
                    }
                }
            }
            .navigationTitle(model.loc("catchup_diagnostics_title"))
            .toolbar {
                ToolbarItem(placement: .confirmationAction) {
                    Button(model.loc("common_done")) { model.dismissCatchupDiagnostics() }
                }
            }
        }
    }

    @ViewBuilder
    private func diagnosticRow(_ label: String, value: String) -> some View {
        HStack {
            Text(label)
            Spacer()
            Text(value)
                .foregroundStyle(.secondary)
        }
    }

    private func activeChannel(for sp: ActivePlaybackState, state st: MainUiState) -> ChannelEntity? {
        guard !sp.activeChannelId.isEmpty else { return nil }
        return st.allEnabledChannels.first { $0.channelId == sp.activeChannelId }
            ?? st.visibleChannels.first { $0.channelId == sp.activeChannelId }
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

    private func matchingPlexStream(track: MediaTrackOption, streams: [PlexMediaStream]) -> PlexMediaStream? {
        if !track.language.isEmpty {
            if let langMatch = streams.first(where: {
                $0.languageCode.caseInsensitiveCompare(track.language) == .orderedSame ||
                $0.language.caseInsensitiveCompare(track.language) == .orderedSame ||
                (!track.label.isEmpty && $0.displayTitle.localizedCaseInsensitiveContains(track.label))
            }) {
                return langMatch
            }
        }
        let idx = Int(track.trackIndex)
        if idx >= 0 && idx < streams.count {
            return streams[idx]
        }
        return streams.first
    }

    @ViewBuilder
    private func statsOverlay(_ snap: StreamDiagnosticsSnapshot, state st: MainUiState, sp: ActivePlaybackState) -> some View {
        let friendlyHdr = PremiumFormatFormatter.shared.formatVideoHdrLabel(
            hdrFormat: snap.hdrFormat,
            dolbyVisionProfile: snap.dolbyVisionProfile,
            doviConversionMode: st.doviProfile7Mode.name
        )
        let friendlyAudio = PremiumFormatFormatter.shared.formatAudioLabel(
            audioMime: snap.audioMime,
            audioCodec: formatTelemetry.audioCodec,
            audioChannels: snap.audioChannels,
            passthroughActive: false,
            audioObjectFormat: snap.audioObjectFormat
        )
        let imaxTag = (snap.isImaxEnhanced || formatTelemetry.isImaxEnhanced) ? " · IMAX Enhanced" : ""
        let audioBadge = friendlyAudio.isEmpty ? "\(snap.audioChannels)ch" : "\(friendlyAudio) (\(snap.audioChannels)ch)"

        VStack(alignment: .leading, spacing: 4) {
            Text(model.loc("player_stats_header"))
                .font(DialbirdTheme.font(12, weight: .bold))
            Text("\(snap.videoWidth)x\(snap.videoHeight) @ \(String(format: "%.1f", snap.frameRate))fps · \(snap.decoderMode) · \(friendlyHdr)\(imaxTag)")
                .font(DialbirdTheme.font(11))
            if sp.isPlexPlayback {
                let routePart = sp.activePlexRouteTier.isEmpty ? "Plex" : sp.activePlexRouteTier
                let methodPart = sp.activePlexPlayMethod.isEmpty ? "Direct" : sp.activePlexPlayMethod
                let videoDec = sp.activePlexVideoDecision.isEmpty ? snap.videoCodec : sp.activePlexVideoDecision
                let audioPath = AppleMpvOptionBuilder.audioPathSummary(
                    channels: snap.audioChannels,
                    isHdmi: AppleMpvOptionBuilder.isHdmiRouteActive(),
                    codec: snap.audioMime
                )
                Text("\(methodPart) · \(routePart) · Video: \(videoDec) · \(friendlyHdr)")
                    .font(DialbirdTheme.font(11))
                    .foregroundStyle(theme.liveGreen)
                Text("\(audioPath) · PGS HDR: \(st.pgsHdrBrightnessPercent)% · libass: \(st.useLibassForAss ? "ON" : "OFF")")
                    .font(DialbirdTheme.font(11))
            }
            Text("Audio: \(audioBadge) \(snap.audioSampleRateHz)Hz · Buffer: \(snap.bufferedDurationMs)ms · Drop: \(snap.droppedFrames)")
                .font(DialbirdTheme.font(11))
        }
        .padding(10)
        .foregroundStyle(theme.overlayText)
        .background(RoundedRectangle(cornerRadius: 10).fill(theme.overlayCard.opacity(0.9)))
    }

    @ViewBuilder
    private func streamLockBadgePopup(pills: [String]) -> some View {
        HStack(spacing: 8) {
            Image(systemName: "sparkles.tv")
                .font(.system(size: 13, weight: .bold))
                .foregroundStyle(theme.accentText)
            Text(model.loc("player_format_locked"))
                .font(DialbirdTheme.font(11, weight: .bold))
                .foregroundStyle(theme.overlayTextMuted)
            ForEach(pills, id: \.self) { pill in
                Text(pill)
                    .font(DialbirdTheme.font(11, weight: .bold))
                    .padding(.horizontal, 8)
                    .padding(.vertical, 4)
                    .background(Capsule().fill(theme.accent.opacity(0.28)))
                    .overlay(Capsule().strokeBorder(theme.accent.opacity(0.75), lineWidth: 1))
                    .foregroundStyle(theme.overlayText)
            }
        }
        .padding(.horizontal, 12)
        .padding(.vertical, 8)
        .background(Capsule().fill(theme.overlayCard.opacity(0.92)))
        .overlay(Capsule().strokeBorder(theme.overlayBorder, lineWidth: 1))
    }

    @ViewBuilder
    private func edgeSubtitleSyncBar(state st: MainUiState) -> some View {
        let curOffset = st.captionStyle.offsetMs
        HStack(spacing: 8) {
            Image(systemName: "captions.bubble")
                .foregroundStyle(theme.accentText)
            Text(model.loc("player_sub_sync_title"))
                .font(DialbirdTheme.font(12, weight: .semibold))
                .foregroundStyle(theme.overlayText)
            Button("-250ms") {
                model.store.setVodCaptionOffsetMs(offsetMs: curOffset - 250)
            }
            .buttonStyle(.bordered)
            Button("-50ms") {
                model.store.setVodCaptionOffsetMs(offsetMs: curOffset - 50)
            }
            .buttonStyle(.bordered)
            Text("\(curOffset >= 0 ? "+" : "")\(curOffset)ms")
                .font(DialbirdTheme.font(12, weight: .bold).monospacedDigit())
                .foregroundStyle(theme.accentText)
                .frame(minWidth: 64)
            Button("+50ms") {
                model.store.setVodCaptionOffsetMs(offsetMs: curOffset + 50)
            }
            .buttonStyle(.bordered)
            Button("+250ms") {
                model.store.setVodCaptionOffsetMs(offsetMs: curOffset + 250)
            }
            .buttonStyle(.bordered)
            Button(model.loc("common_reset")) {
                model.store.setVodCaptionOffsetMs(offsetMs: 0)
            }
            .buttonStyle(.bordered)
            Button(model.loc("common_done")) {
                withAnimation(.easeInOut(duration: 0.18)) {
                    showSubSyncBar = false
                }
            }
            .buttonStyle(.borderedProminent)
            .tint(theme.accent)
        }
        .padding(.horizontal, 12)
        .padding(.vertical, 8)
        .background(RoundedRectangle(cornerRadius: 14).fill(theme.overlayCard.opacity(0.94)))
        .overlay(RoundedRectangle(cornerRadius: 14).strokeBorder(theme.overlayBorder, lineWidth: 1))
    }

    @ViewBuilder
    private func streamVariantsSheet(_ sp: ActivePlaybackState) -> some View {
        NavigationStack {
            List {
                ForEach(sp.streamVariants, id: \.variantId) { variant in
                    let isCurrent = variant.variantId == sp.activeStreamVariantId || variant.channelId == sp.activeChannelId
                    Button {
                        _ = model.store.switchActiveChannelStreamVariant(variantKeyOrUrl: variant.variantId)
                        showVariantsSheet = false
                    } label: {
                        HStack {
                            VStack(alignment: .leading, spacing: 2) {
                                Text(variant.label)
                                    .font(DialbirdTheme.font(14, weight: .semibold))
                                if variant.isDispatcharr {
                                    Text("Dispatcharr")
                                        .font(DialbirdTheme.font(11))
                                        .foregroundStyle(.secondary)
                                }
                            }
                            Spacer()
                            if isCurrent {
                                Image(systemName: "checkmark")
                                    .foregroundStyle(theme.accentText)
                            }
                        }
                    }
                }
            }
            .navigationTitle(model.loc("player_stream_variants"))
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button(model.loc("common_close")) { showVariantsSheet = false }
                }
            }
        }
    }

    @ViewBuilder
    private func episodesSwitcherSheet(_ sp: ActivePlaybackState) -> some View {
        let episodes = sp.adjacentEpisodes.isEmpty ? model.store.getAdjacentSeriesEpisodes() : sp.adjacentEpisodes
        NavigationStack {
            List {
                ForEach(episodes, id: \.episodeId) { ep in
                    let isCur = ep.isCurrent || ep.episodeId == sp.activeEpisodeId
                    Button {
                        _ = model.store.switchActiveSeriesEpisode(episodeId: ep.episodeId)
                        showEpisodesSheet = false
                    } label: {
                        HStack {
                            VStack(alignment: .leading, spacing: 2) {
                                Text("S\(ep.seasonNumber)E\(ep.episodeNumber) · \(ep.title)")
                                    .font(DialbirdTheme.font(14, weight: .semibold))
                            }
                            Spacer()
                            if isCur {
                                Image(systemName: "checkmark")
                                    .foregroundStyle(theme.accentText)
                            }
                        }
                    }
                }
            }
            .navigationTitle(model.loc("player_episodes"))
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button(model.loc("common_close")) { showEpisodesSheet = false }
                }
            }
        }
    }

    @ViewBuilder
    private func chaptersSheet(_ sp: ActivePlaybackState) -> some View {
        NavigationStack {
            List {
                ForEach(sp.jellyfinChapters, id: \.index) { ch in
                    Button {
                        currentPosMs = ch.startMs
                        model.store.seekToSinglePlayer(positionMs: ch.startMs)
                        showChaptersSheet = false
                    } label: {
                        HStack {
                            Text(ch.name.isEmpty ? "\(model.loc("player_chapters")) \(ch.index + 1)" : ch.name)
                                .font(DialbirdTheme.font(14, weight: .semibold))
                            Spacer()
                            Text(DialbirdTimeFormatter.formatDuration(ms: ch.startMs))
                                .font(DialbirdTheme.font(12).monospacedDigit())
                                .foregroundStyle(.secondary)
                        }
                    }
                }
            }
            .navigationTitle(model.loc("player_chapters"))
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button(model.loc("common_close")) { showChaptersSheet = false }
                }
            }
        }
    }

    #if !os(tvOS)
    @ViewBuilder
    private func mobileGestureSurface(sp: ActivePlaybackState, state st: MainUiState) -> some View {
        GeometryReader { geo in
            Color.clear
                .contentShape(Rectangle())
                .onTapGesture(count: 2) { location in
                    guard !sp.isLiveStream || sp.isSeekable else { return }
                    let isLeft = location.x < geo.size.width * 0.45
                    let deltaMs: Int64 = isLeft ? -15_000 : 30_000
                    model.store.seekRelativeSinglePlayer(deltaMs: deltaMs)
                    showGestureHud(isLeft ? "-15s" : "+30s")
                }
                .onTapGesture(count: 1) {
                    withAnimation(.easeInOut(duration: 0.2)) {
                        showControls.toggle()
                    }
                }
                .gesture(
                    DragGesture(minimumDistance: 24)
                        .onChanged { value in
                            let dx = value.translation.width
                            let dy = value.translation.height
                            guard abs(dy) > abs(dx) else { return }
                            let isLeftHalf = value.startLocation.x < geo.size.width * 0.5
                            let deltaFraction = -dy / max(180, geo.size.height * 0.65)
                            if isLeftHalf {
                                if let screen = activeWindowScreen() {
                                    if dragStartBrightness == nil {
                                        dragStartBrightness = screen.brightness
                                    }
                                    let base = dragStartBrightness ?? screen.brightness
                                    let next = max(0.05, min(1.0, base + deltaFraction))
                                    screen.brightness = next
                                    showGestureHud(model.loc("player_brightness_hud", Int64((next * 100).rounded())))
                                }
                            } else {
                                if dragStartGainPercent == nil {
                                    dragStartGainPercent = Int(sp.audioGainPercent)
                                }
                                let base = dragStartGainPercent ?? Int(sp.audioGainPercent)
                                let next = max(100, min(200, base + Int((deltaFraction * 100).rounded())))
                                let chId = sp.activeChannelId.isEmpty ? nil : sp.activeChannelId
                                model.setAudioGainPercent(next, channelId: chId)
                                showGestureHud(model.loc("player_volume_hud", Int64(next)))
                            }
                        }
                        .onEnded { value in
                            dragStartBrightness = nil
                            dragStartGainPercent = nil
                            let dx = value.translation.width
                            let dy = value.translation.height
                            if abs(dx) > 72 && abs(dx) > abs(dy) * 1.5 {
                                if sp.isLiveStream {
                                    model.store.zapChannel(delta: dx < 0 ? 1 : -1)
                                } else if sp.isSeekable {
                                    let deltaMs: Int64 = dx > 0 ? 30_000 : -15_000
                                    model.store.seekRelativeSinglePlayer(deltaMs: deltaMs)
                                    showGestureHud(dx > 0 ? "+30s" : "-15s")
                                }
                            }
                        }
                )
        }
    }

    private func activeWindowScreen() -> UIScreen? {
        UIApplication.shared.connectedScenes
            .compactMap { $0 as? UIWindowScene }
            .first(where: { $0.activationState == .foregroundActive })?
            .screen
            ?? UIApplication.shared.connectedScenes
                .compactMap { $0 as? UIWindowScene }
                .first?
                .screen
    }
    #endif

    private func showGestureHud(_ text: String) {
        gestureHudTask?.cancel()
        withAnimation(.easeInOut(duration: 0.15)) {
            gestureHudText = text
        }
        gestureHudTask = Task { @MainActor in
            try? await Task.sleep(nanoseconds: 1_200_000_000)
            guard !Task.isCancelled else { return }
            withAnimation(.easeInOut(duration: 0.2)) {
                gestureHudText = nil
            }
        }
    }

    private func refreshFormatTelemetry(showFormatBadges: Bool) {
        let tel = model.playbackEngine.formatTelemetry(forSlotId: 0)
        formatTelemetry = tel
        guard showFormatBadges,
              tel.streamLockRevision != 0,
              tel.streamLockRevision != lastPopupRevision,
              !tel.badgePills.isEmpty else {
            return
        }
        lastPopupRevision = tel.streamLockRevision
        popupDismissTask?.cancel()
        withAnimation(.spring(response: 0.35, dampingFraction: 0.85)) {
            showStreamLockPopup = true
        }
        popupDismissTask = Task { @MainActor in
            try? await Task.sleep(nanoseconds: 4_500_000_000)
            guard !Task.isCancelled else { return }
            withAnimation(.easeOut(duration: 0.3)) {
                showStreamLockPopup = false
            }
        }
    }

    private func triggerAutoSkipBanner(for seg: JellyfinMediaSegment) {
        let label = (seg.type == .outro)
            ? model.loc("player_auto_skipped_outro")
            : model.loc("player_auto_skipped_intro")
        autoSkipBannerTask?.cancel()
        autoSkippedUndoPosMs = seg.startMs
        withAnimation(.easeInOut(duration: 0.2)) {
            autoSkippedBannerText = label
        }
        autoSkipBannerTask = Task { @MainActor in
            try? await Task.sleep(nanoseconds: 5_000_000_000)
            guard !Task.isCancelled else { return }
            withAnimation(.easeOut(duration: 0.25)) {
                autoSkippedBannerText = nil
                autoSkippedUndoPosMs = nil
            }
        }
    }

    private func startPositionPolling() {
        pollTask?.cancel()
        pollTask = Task { @MainActor in
            while !Task.isCancelled {
                if model.playbackEngine.hasSlot(slotId: 0) {
                    let handle = model.playbackEngine.acquireSlot(slotId: 0)
                    let pos = handle.currentPositionMs()?.int64Value ?? 0
                    let dur = handle.durationMs()?.int64Value ?? 0
                    totalDurMs = dur
                    if !isScrubbing {
                        currentPosMs = pos
                        scrubPosMs = Double(pos)
                    }
                    let st = model.uiState
                    let sp = st.singlePlayer
                    if st.jellyfinSkipMode == .autoSkip && !isScrubbing {
                        if sp.isJellyfinPlayback,
                           let skipped = model.store.evaluateJellyfinAutoSkipAtPosition(positionMs: pos) {
                            currentPosMs = skipped.endMs
                            triggerAutoSkipBanner(for: skipped)
                        } else if sp.isIptvVodPlayback && st.introDbEnabled,
                                  let seg = sp.activeMediaSegments.first(where: {
                                      ($0.type == .intro || $0.type == .outro) &&
                                      pos >= $0.startMs && pos < $0.endMs &&
                                      !autoSkippedLocalIds.contains($0.id)
                                  }) {
                            autoSkippedLocalIds.insert(seg.id)
                            currentPosMs = seg.endMs
                            model.store.seekToSinglePlayer(positionMs: seg.endMs)
                            triggerAutoSkipBanner(for: seg)
                        }
                    }
                }
                refreshFormatTelemetry(showFormatBadges: model.uiState.showFormatBadges)
                try? await Task.sleep(nanoseconds: 500_000_000)
            }
        }
    }
}

private struct TrickplayTilePreviewView: View {
    @Environment(\.dialbirdTheme) private var theme
    let spec: JellyfinTrickplayTileSpec
    let timestampMs: Int64

    @State private var tileImage: UIImage?
    @State private var loadedSheetUrl: String = ""

    var body: some View {
        VStack(spacing: 6) {
            ZStack {
                RoundedRectangle(cornerRadius: 8)
                    .fill(theme.overlayCard)
                if let tileImage {
                    Image(uiImage: tileImage)
                        .resizable()
                        .scaledToFill()
                } else {
                    Image(systemName: "photo.tv")
                        .foregroundStyle(theme.overlayTextMuted)
                }
            }
            .frame(width: 176, height: 99)
            .clipShape(RoundedRectangle(cornerRadius: 8))
            .overlay(RoundedRectangle(cornerRadius: 8).strokeBorder(theme.overlayBorder, lineWidth: 1))

            Text(DialbirdTimeFormatter.formatDuration(ms: timestampMs))
                .font(DialbirdTheme.font(11, weight: .bold).monospacedDigit())
                .foregroundStyle(theme.overlayText)
                .padding(.horizontal, 8)
                .padding(.vertical, 3)
                .background(Capsule().fill(theme.overlayCard))
        }
        .task(id: "\(spec.imageUrl)-\(spec.row)-\(spec.column)") {
            await loadCroppedTile()
        }
    }

    private func loadCroppedTile() async {
        guard let url = URL(string: spec.imageUrl) else { return }
        var req = URLRequest(url: url, cachePolicy: .returnCacheDataElseLoad, timeoutInterval: 8)
        if !spec.authHeaderValue.isEmpty {
            req.setValue(spec.authHeaderValue, forHTTPHeaderField: "Authorization")
        }
        guard let (data, resp) = try? await URLSession.shared.data(for: req),
              let http = resp as? HTTPURLResponse, (200...299).contains(http.statusCode),
              let sheet = UIImage(data: data),
              let cgSheet = sheet.cgImage else {
            return
        }
        let cols = max(1, Int(spec.gridColumns))
        let rows = max(1, Int(spec.gridRows))
        let cellW = cgSheet.width / cols
        let cellH = cgSheet.height / rows
        let cropX = min(max(0, Int(spec.column)) * cellW, max(0, cgSheet.width - cellW))
        let cropY = min(max(0, Int(spec.row)) * cellH, max(0, cgSheet.height - cellH))
        let rect = CGRect(x: cropX, y: cropY, width: max(1, cellW), height: max(1, cellH))
        if let cropped = cgSheet.cropping(to: rect) {
            tileImage = UIImage(cgImage: cropped)
            loadedSheetUrl = spec.imageUrl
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
