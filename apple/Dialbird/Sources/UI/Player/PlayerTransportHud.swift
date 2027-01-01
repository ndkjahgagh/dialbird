import SwiftUI
import AVKit
import DialbirdCore

enum TimelineExitTarget { case back, playPause }

enum TimelineScrubGeometry {
    // Leading padding already mirrors in SwiftUI. Mirror physical remote keys only.
    static func leadingInset(trackWidth: CGFloat, diameter: CGFloat, fraction: CGFloat) -> CGFloat {
        let center = max(0, min(1, fraction)) * trackWidth
        return max(0, min(trackWidth - diameter, center - diameter / 2))
    }

    static func deltaMs(left: Bool, direction: LayoutDirection) -> Double {
        left == (direction == .rightToLeft) ? 15_000 : -15_000
    }
}

/// T04: Immutable live/VOD scrubber window derived from backend seekable bounds and confirmed clock.
struct LiveTimelineBounds: Equatable, Sendable {
    let minMs: Int64
    let maxMs: Int64
    let currentMs: Int64
    let isLiveWindow: Bool

    var spanMs: Int64 { max(0, maxMs - minMs) }
    var behindLiveMs: Int64 { max(0, maxMs - currentMs) }

    static func resolve(
        isLive: Bool,
        liveRange: SeekableRangeMs?,
        confirmedPosMs: Int64?,
        pendingSeekMs: Int64?,
        fallbackPositionMs: Int64,
        fallbackDurationMs: Int64
    ) -> LiveTimelineBounds {
        if isLive, let range = liveRange, range.isValid {
            let lo = max(0, range.startMs)
            let hi = max(lo, range.endMs)
            let rawPos = pendingSeekMs ?? confirmedPosMs ?? fallbackPositionMs
            let clamped = min(hi, max(lo, rawPos))
            return LiveTimelineBounds(minMs: lo, maxMs: hi, currentMs: clamped, isLiveWindow: true)
        }
        let dur = max(0, fallbackDurationMs)
        let rawPos = pendingSeekMs ?? confirmedPosMs ?? fallbackPositionMs
        let clamped = dur > 0 ? min(dur, max(0, rawPos)) : max(0, rawPos)
        return LiveTimelineBounds(minMs: 0, maxMs: dur, currentMs: clamped, isLiveWindow: false)
    }
}

/// G03 & Live Dispatcharr: Privacy-safe formatter respecting `ConversionEvidence` and `TuneTimingBreakdown`.
enum ApplePlaybackDiagnosticsFormatter {
    /// Returns a localization key for confirmed video conversion evidence, or `nil` when `UNKNOWN`
    /// so unverified/opaque routes never claim "Video converted".
    static func conversionLabelKey(for evidence: ConversionEvidence?) -> String? {
        guard let evidence else { return nil }
        switch evidence {
        case .serverDeclaredCopy:
            return "player_diag_conversion_copy"
        case .serverDeclaredTranscode:
            return "player_diag_conversion_server_transcode"
        case .decoderObservedTranscode:
            return "player_diag_conversion_decoder_transcode"
        case .unknown:
            return nil
        default:
            return nil
        }
    }

    static func observedVideoCodecText(route: PlaybackRouteSummary) -> String? {
        let observed = route.observedVideoCodec.trimmingCharacters(in: .whitespacesAndNewlines)
        if !observed.isEmpty { return observed }
        let confirmed = route.confirmedVideoCodec.trimmingCharacters(in: .whitespacesAndNewlines)
        return confirmed.isEmpty ? nil : confirmed
    }

    static func tuneTimingSummary(_ timing: TuneTimingBreakdown?) -> String? {
        guard let timing, timing.requestStartMs > 0 else { return nil }
        var parts: [String] = []
        if let h = timing.headersLatencyMs?.int64Value { parts.append("HDR \(h)ms") }
        if let p = timing.firstPacketLatencyMs?.int64Value { parts.append("PKT \(p)ms") }
        if let k = timing.firstKeyframeLatencyMs?.int64Value { parts.append("KEY \(k)ms") }
        if let d = timing.firstDecodedLatencyMs?.int64Value { parts.append("DEC \(d)ms") }
        if let r = timing.firstRenderedLatencyMs?.int64Value { parts.append("RND \(r)ms") }
        return parts.isEmpty ? nil : parts.joined(separator: " · ")
    }
}

/// Shared timeline scrubber reused by `PlayerOverlayView` and `SavedRecordingPlayerSheet` (`A-MOD-2`, `T04`).
struct PlayerTimelineScrubber: View {
    @Environment(AppModel.self) private var model
    @Environment(\.dialbirdTheme) private var theme
    @Environment(\.layoutDirection) private var timelineDirection

    let currentPosMs: Int64
    let totalDurMs: Int64
    var minPosMs: Int64 = 0
    var isLiveWindow: Bool = false
    @Binding var scrubPosMs: Double
    @Binding var isScrubbing: Bool
    let onCommitScrub: () -> Void
    let onTogglePlayPause: () -> Void
    let onFocusActivity: () -> Void
    let onVerticalMove: (TimelineExitTarget) -> Void

    #if os(tvOS)
    @FocusState private var tvTimelineFocused: Bool
    @State private var tvScrubCommitTask: Task<Void, Never>?
    #endif

    private var effectiveMinMs: Int64 {
        isLiveWindow ? max(0, minPosMs) : 0
    }

    private var hasValidRange: Bool {
        totalDurMs > effectiveMinMs
    }

    private func leadingLabel(for posMs: Int64) -> String {
        if isLiveWindow && hasValidRange {
            let behind = max(0, totalDurMs - posMs)
            return behind <= 2_000 ? model.loc("common_live") : "-\(DialbirdTimeFormatter.formatDuration(ms: behind))"
        }
        return DialbirdTimeFormatter.formatDuration(ms: max(0, posMs))
    }

    var body: some View {
        let minD = Double(effectiveMinMs)
        let maxD = Double(totalDurMs)
        let activePosMs = isScrubbing ? Int64(scrubPosMs) : currentPosMs
        HStack(spacing: 10) {
            Text(leadingLabel(for: activePosMs))
                .font(DialbirdTheme.font(12, weight: .medium))
                .foregroundStyle(theme.overlayTextMuted)
            if hasValidRange {
                #if !os(tvOS)
                Slider(
                    value: Binding(
                        get: { min(maxD, max(minD, scrubPosMs)) },
                        set: { scrubPosMs = min(maxD, max(minD, $0)) }
                    ),
                    in: minD...maxD,
                    onEditingChanged: { editing in
                        if editing { isScrubbing = true } else { onCommitScrub() }
                    }
                )
                .accessibilityLabel(model.loc("a11y_playback_timeline_slider"))
                .accessibilityValue(leadingLabel(for: activePosMs))
                .tint(theme.darkOverlayTheme.accent)
                #else
                let displayedMs = min(maxD, max(minD, isScrubbing ? scrubPosMs : Double(currentPosMs)))
                let spanD = max(1.0, maxD - minD)
                let fraction = max(0.0, min(1.0, (displayedMs - minD) / spanD))
                GeometryReader { geo in
                    ZStack(alignment: .leading) {
                        Capsule()
                            .fill(theme.overlayPillIdle)
                            .frame(height: tvTimelineFocused ? 10 : 6)
                        Capsule()
                            .fill(theme.darkOverlayTheme.accent)
                            .frame(width: max(6, geo.size.width * CGFloat(fraction)), height: tvTimelineFocused ? 10 : 6)
                        Circle()
                            .fill(tvTimelineFocused ? Color.white : theme.darkOverlayTheme.accent)
                            .frame(width: tvTimelineFocused ? 18 : 12, height: tvTimelineFocused ? 18 : 12)
                            .padding(.leading, TimelineScrubGeometry.leadingInset(
                                trackWidth: geo.size.width, diameter: tvTimelineFocused ? 18 : 12, fraction: CGFloat(fraction)
                            ))
                    }
                    .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .center)
                }
                .frame(height: 28)
                .padding(.horizontal, 4)
                .overlay(
                    RoundedRectangle(cornerRadius: 8, style: .continuous)
                        .strokeBorder(tvTimelineFocused ? Color.white.opacity(0.9) : Color.clear, lineWidth: 2)
                )
                .focusable(true)
                .focused($tvTimelineFocused)
                .onMoveCommand { direction in
                    switch direction {
                    case .left: nudgeTvScrub(TimelineScrubGeometry.deltaMs(left: true, direction: timelineDirection))
                    case .right: nudgeTvScrub(TimelineScrubGeometry.deltaMs(left: false, direction: timelineDirection))
                    case .up: onVerticalMove(.back)
                    case .down: onVerticalMove(.playPause)
                    @unknown default: break
                    }
                }
                .accessibilityElement()
                .accessibilityLabel(model.loc("a11y_playback_timeline_slider"))
                .accessibilityValue(leadingLabel(for: Int64(displayedMs)))
                .accessibilityAdjustableAction { direction in
                    switch direction {
                    case .increment: nudgeTvScrub(15_000)
                    case .decrement: nudgeTvScrub(-15_000)
                    @unknown default: break
                    }
                }
                .onPlayPauseCommand {
                    if isScrubbing {
                        tvScrubCommitTask?.cancel()
                        tvScrubCommitTask = nil
                        onCommitScrub()
                    } else {
                        onTogglePlayPause()
                    }
                }
                .onChange(of: tvTimelineFocused) { _, focused in
                    if !focused && isScrubbing {
                        tvScrubCommitTask?.cancel()
                        tvScrubCommitTask = nil
                        onCommitScrub()
                    } else {
                        onFocusActivity()
                    }
                }
                .onDisappear {
                    tvScrubCommitTask?.cancel()
                    tvScrubCommitTask = nil
                    isScrubbing = false
                    scrubPosMs = Double(currentPosMs)
                }
                #endif
                Text(isLiveWindow ? model.loc("common_live") : DialbirdTimeFormatter.formatDuration(ms: totalDurMs))
                    .font(DialbirdTheme.font(12, weight: .medium))
                    .foregroundStyle(isLiveWindow ? theme.darkOverlayTheme.liveGreen : theme.overlayTextMuted)
            } else {
                Spacer()
            }
        }
    }

    #if os(tvOS)
    private func nudgeTvScrub(_ deltaMs: Double) {
        let minD = Double(effectiveMinMs)
        let maxD = Double(totalDurMs)
        if !isScrubbing {
            scrubPosMs = min(maxD, max(minD, Double(currentPosMs)))
            isScrubbing = true
        }
        scrubPosMs = min(maxD, max(minD, scrubPosMs + deltaMs))
        onFocusActivity()
        tvScrubCommitTask?.cancel()
        tvScrubCommitTask = Task { @MainActor in
            try? await Task.sleep(nanoseconds: 650_000_000)
            guard !Task.isCancelled else { return }
            onCommitScrub()
        }
    }
    #endif
}

/// Shared Stats for Nerds card reused by both `PlayerOverlayView` and `SavedRecordingPlayerSheet`.
struct PlayerStatsOverlayView: View {
    @Environment(AppModel.self) private var model
    @Environment(\.dialbirdTheme) private var theme

    let snap: StreamDiagnosticsSnapshot
    let state: MainUiState
    let sp: ActivePlaybackState?
    let formatTelemetry: AppleFormatBadgeTelemetry

    var body: some View {
        let friendlyHdr = PremiumFormatFormatter.shared.formatVideoHdrLabel(
            hdrFormat: snap.hdrFormat,
            dolbyVisionProfile: snap.dolbyVisionProfile,
            doviConversionMode: state.doviProfile7Mode.name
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

        let engineBadge: String = {
            if let sp, !sp.activeEngineBackend.isEmpty { return sp.activeEngineBackend }
            return model.playbackEngine.slotState(slotId: 0)?.activeEngineBackend ?? ""
        }()
        let diagSlice = model.playbackDiagnosticsSlice
        let route = diagSlice.routeSummary

        VStack(alignment: .leading, spacing: 4) {
            Text(model.loc("player_stats_header"))
                .font(DialbirdTheme.font(12, weight: .bold))
            if !engineBadge.isEmpty {
                Text(engineBadge)
                    .font(DialbirdTheme.font(11, weight: .semibold))
                    .foregroundStyle(theme.darkOverlayTheme.accentText)
            }
            if !diagSlice.viewerExplanation.isEmpty {
                Text(diagSlice.viewerExplanation)
                    .font(DialbirdTheme.font(11, weight: .semibold))
                    .foregroundStyle(theme.darkOverlayTheme.liveGreen)
            }
            Text("\(snap.videoWidth)x\(snap.videoHeight) @ \(String(format: "%.1f", snap.frameRate))fps · \(snap.decoderMode) · \(friendlyHdr)\(imaxTag)")
                .font(DialbirdTheme.font(11))
            if let route, (!route.providerKind.isEmpty || !route.confirmedMethod.isEmpty || !route.requestedMethod.isEmpty || !route.serverDeclaredMethod.isEmpty) {
                let methodSummary: String = {
                    if !route.confirmedMethod.isEmpty { return route.confirmedMethod }
                    if !route.serverDeclaredMethod.isEmpty { return route.serverDeclaredMethod }
                    return route.requestedMethod
                }()
                let conversionLabel = ApplePlaybackDiagnosticsFormatter.conversionLabelKey(for: route.conversionEvidence)
                    .map { model.loc($0) }
                let observedCodec = ApplePlaybackDiagnosticsFormatter.observedVideoCodecText(route: route)
                let routeLine = [
                    route.providerKind.isEmpty ? nil : route.providerKind,
                    route.routeTier.name,
                    methodSummary.isEmpty ? nil : methodSummary,
                    conversionLabel,
                    observedCodec,
                ].compactMap { $0 }.joined(separator: " · ")
                if !routeLine.isEmpty {
                    Text(routeLine)
                        .font(DialbirdTheme.font(11))
                        .foregroundStyle(theme.darkOverlayTheme.accentText)
                }
            }
            if let route, !route.conversionReason.isEmpty, route.conversionEvidence != .unknown {
                Text(route.conversionReason)
                    .font(DialbirdTheme.font(11))
                    .foregroundStyle(theme.overlayTextMuted)
            }
            let effectiveTuneTiming: TuneTimingBreakdown? = route?.tuneTiming
                ?? sp?.tuneTiming
                ?? model.playerSlice.tuneTiming
                ?? model.playbackEngine.tuneTimingBreakdown(slotId: 0)
            if let timingText = ApplePlaybackDiagnosticsFormatter.tuneTimingSummary(effectiveTuneTiming) {
                Text("\(model.loc("player_diag_tune_timing")): \(timingText)")
                    .font(DialbirdTheme.font(10))
                    .foregroundStyle(theme.overlayTextMuted)
            }
            if let sp, sp.isPlexPlayback {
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
                    .foregroundStyle(theme.darkOverlayTheme.liveGreen)
                Text("\(audioPath) · PGS HDR: \(state.pgsHdrBrightnessPercent)% · libass: \(state.useLibassForAss ? "ON" : "OFF")")
                    .font(DialbirdTheme.font(11))
            }
            Text("Audio: \(audioBadge) \(snap.audioSampleRateHz)Hz · Buffer: \(snap.bufferedDurationMs)ms · Drop: \(snap.droppedFrames)")
                .font(DialbirdTheme.font(11))
            if !diagSlice.recoveryEvents.isEmpty {
                let recent = diagSlice.recoveryEvents.suffix(3).map { ev in
                    ev.repeatCount > 1 ? "\(ev.action.name)×\(ev.repeatCount)" : ev.action.name
                }.joined(separator: ", ")
                Text("\(model.loc("player_diag_recovery_events")): \(recent)")
                    .font(DialbirdTheme.font(10))
                    .foregroundStyle(theme.overlayTextMuted)
            }
        }
        .padding(10)
        .foregroundStyle(theme.overlayText)
        .background(RoundedRectangle(cornerRadius: 10).fill(theme.overlayCard.opacity(0.9)))
    }
}

#if !os(tvOS)
struct AirPlayRoutePickerRepresentable: UIViewRepresentable {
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

/// Transport HUD, error recovery overlay, stream-lock badge, and subtitle-sync bar split from `PlayerOverlayView` (`A-MOD-1`).
extension PlayerOverlayView {
    @ViewBuilder
    func controlsChrome(_ sp: ActivePlaybackState, state st: MainUiState) -> some View {
        let dark = theme.darkOverlayTheme
        VStack(spacing: 0) {
            ViewThatFits(in: .horizontal) {
                HStack(spacing: 12) {
                    topBarLeading(sp, state: st, dark: dark)
                    Spacer()
                    topBarTrailing(sp, state: st, dark: dark)
                }
                VStack(alignment: .leading, spacing: 8) {
                    HStack(spacing: 12) {
                        topBarLeading(sp, state: st, dark: dark)
                        Spacer(minLength: 0)
                    }
                    DialbirdShelf {
                        HStack(spacing: 8) {
                            topBarTrailing(sp, state: st, dark: dark)
                        }
                    }
                }
            }
            .padding(18)
            .background(dark.overlayCard)

            Spacer(minLength: 0)

            playbackPrompt(sp, state: st)

            VStack(spacing: 12) {
                if let subWarning = model.playbackDiagnosticsSlice.routeSummary?.unavailableSubtitleNote,
                   !subWarning.isEmpty {
                    Label(subWarning, systemImage: "exclamationmark.triangle.fill")
                        .font(DialbirdTheme.font(12, weight: .semibold))
                        .foregroundStyle(dark.warning)
                        .lineLimit(2)
                        .padding(.horizontal, 12)
                        .padding(.vertical, 6)
                        .background(Capsule().fill(dark.warning.opacity(0.16)))
                        .frame(maxWidth: .infinity, alignment: .leading)
                }

                let activeTrickplaySpec: JellyfinTrickplayTileSpec? = {
                    guard isScrubbing else { return nil }
                    let posMs = Int64(scrubPosMs)
                    if sp.isJellyfinPlayback && sp.jellyfinTrickplay != nil {
                        return model.buildActiveJellyfinTrickplayTileSpec(positionMs: posMs)
                    } else if sp.isPlexPlayback {
                        return model.buildActivePlexSeekPreview(positionMs: posMs)
                    }
                    return nil
                }()
                if let tileSpec = activeTrickplaySpec {
                    TrickplayTilePreviewView(
                        spec: tileSpec,
                        timestampMs: Int64(scrubPosMs),
                        mediaIdentity: [st.activeProfile.id, sp.activeSourceId, sp.activeChannelId, sp.activeEpisodeId],
                        isPlex: sp.isPlexPlayback
                    )
                    .transition(.opacity)
                }

                if !sp.isLiveStream || sp.isSeekable {
                    PlayerTimelineScrubber(
                        currentPosMs: currentPosMs,
                        totalDurMs: totalDurMs,
                        minPosMs: minScrubPosMs,
                        isLiveWindow: isLiveSeekWindow,
                        scrubPosMs: $scrubPosMs,
                        isScrubbing: $isScrubbing,
                        onCommitScrub: { commitScrub() },
                        onTogglePlayPause: {
                            model.store.togglePauseSinglePlayer()
                            scheduleOsdAutoHide(for: model.currentState.singlePlayer)
                        },
                        onFocusActivity: {
                            scheduleOsdAutoHide(for: model.currentState.singlePlayer)
                        },
                        onVerticalMove: { destination in
                            #if os(tvOS)
                            tvChromeFocus = destination == .back ? "back" : "play_pause"
                            #endif
                        }
                    )
                }

                DialbirdShelf {
                    HStack(spacing: 10) {
                        transportControlPills(sp, state: st)
                    }
                    .padding(.horizontal, 6)
                    .padding(.vertical, 6)
                }
            }
            .padding(18)
            .background(dark.overlayCard)
        }
    }

    @ViewBuilder
    private func transportControlPills(_ sp: ActivePlaybackState, state st: MainUiState) -> some View {
        Button {
            model.store.togglePauseSinglePlayer()
            scheduleOsdAutoHide(for: sp)
        } label: {
            DialbirdPill(
                title: sp.isPaused ? model.loc("common_play") : model.loc("common_pause"),
                isSelected: !sp.isPaused,
                icon: sp.isPaused ? "play.fill" : "pause.fill"
            )
        }
        .buttonStyle(.dialbirdPillFocus)
        #if os(tvOS)
        .focused($tvChromeFocus, equals: "play_pause")
        #elseif os(iOS)
        .keyboardShortcut(.space, modifiers: [])
        #endif

        if sp.isLiveStream {
            Button {
                scheduleOsdAutoHide(for: sp)
                model.store.zapChannel(delta: -1)
            } label: {
                DialbirdPill(title: model.loc("player_ch_down"), icon: "chevron.down")
            }.buttonStyle(.dialbirdPillFocus)
            #if os(tvOS)
            .focused($tvChromeFocus, equals: "ch_down")
            #endif

            Button {
                scheduleOsdAutoHide(for: sp)
                model.store.zapChannel(delta: 1)
            } label: {
                DialbirdPill(title: model.loc("player_ch_up"), icon: "chevron.up")
            }.buttonStyle(.dialbirdPillFocus)
            #if os(tvOS)
            .focused($tvChromeFocus, equals: "ch_up")
            #endif

            if st.lastChannelId != nil {
                Button {
                    scheduleOsdAutoHide(for: sp)
                    model.store.recallLastChannel()
                } label: {
                    DialbirdPill(title: model.loc("player_last_ch"), icon: "arrow.uturn.backward")
                }.buttonStyle(.dialbirdPillFocus)
                #if os(tvOS)
                .focused($tvChromeFocus, equals: "last_ch")
                #endif
            }

            if sp.isSeekable {
                Button {
                    scheduleOsdAutoHide(for: sp)
                    model.store.seekRelativeSinglePlayer(deltaMs: -15_000)
                } label: {
                    DialbirdPill(title: "-15s", icon: "gobackward.15")
                }.buttonStyle(.dialbirdPillFocus)
                #if os(tvOS)
                .focused($tvChromeFocus, equals: "live_back_15")
                #elseif os(iOS)
                .keyboardShortcut(.leftArrow, modifiers: [])
                #endif

                Button {
                    scheduleOsdAutoHide(for: sp)
                    model.store.seekRelativeSinglePlayer(deltaMs: 15_000)
                } label: {
                    DialbirdPill(title: "+15s", icon: "goforward.15")
                }.buttonStyle(.dialbirdPillFocus)
                #if os(tvOS)
                .focused($tvChromeFocus, equals: "live_fwd_15")
                #elseif os(iOS)
                .keyboardShortcut(.rightArrow, modifiers: [])
                #endif

                if liveBehindMs > 5_000 {
                    Button {
                        scheduleOsdAutoHide(for: sp)
                        model.store.jumpToLiveEdgeSinglePlayer()
                    } label: {
                        DialbirdPill(
                            title: model.loc("player_jump_to_live"),
                            isSelected: true,
                            icon: "dot.radiowaves.left.and.right"
                        )
                    }.buttonStyle(.dialbirdPillFocus)
                    #if os(tvOS)
                    .focused($tvChromeFocus, equals: "jump_live")
                    #endif
                }
            }

            if sp.canStartOverCurrentProgram && !(st.effectiveParentRules.restricted && st.effectiveParentRules.lockReplays) {
                Button {
                    scheduleOsdAutoHide(for: sp)
                    model.store.startOverCurrentProgram()
                } label: {
                    DialbirdPill(title: model.loc("guide_start_over_catchup"), icon: "backward.end.fill")
                }.buttonStyle(.dialbirdPillFocus)
                #if os(tvOS)
                .focused($tvChromeFocus, equals: "start_over")
                #endif
            }
        } else if sp.isSeekable {
            Button {
                scheduleOsdAutoHide(for: sp)
                model.store.seekRelativeSinglePlayer(deltaMs: -15_000)
            } label: {
                DialbirdPill(title: "-15s", icon: "gobackward.15")
            }.buttonStyle(.dialbirdPillFocus)
            #if os(tvOS)
            .focused($tvChromeFocus, equals: "vod_back_15")
            #elseif os(iOS)
            .keyboardShortcut(.leftArrow, modifiers: [])
            #endif

            Button {
                scheduleOsdAutoHide(for: sp)
                model.store.seekRelativeSinglePlayer(deltaMs: 30_000)
            } label: {
                DialbirdPill(title: "+30s", icon: "goforward.30")
            }.buttonStyle(.dialbirdPillFocus)
            #if os(tvOS)
            .focused($tvChromeFocus, equals: "vod_fwd_30")
            #elseif os(iOS)
            .keyboardShortcut(.rightArrow, modifiers: [])
            #endif
        }

        if !(st.effectiveParentRules.restricted && st.effectiveParentRules.lockReplays),
           let activeCh = activeChannel(for: sp, state: st),
           (sp.isLiveStream || sp.isCatchupPlayback),
           (activeCh.hasCatchup || sp.canStartOverCurrentProgram) {
            Button {
                panel = .manualCatchup
            } label: {
                DialbirdPill(title: model.loc("catchup_go_back_to_btn"), icon: "clock.arrow.2.circlepath")
            }.buttonStyle(.dialbirdPillFocus)
            #if os(tvOS)
            .focused($tvChromeFocus, equals: "go_back_to")
            #endif
        }

        Button {
            scheduleOsdAutoHide(for: sp)
            model.store.cycleAspectMode()
        } label: {
            DialbirdPill(title: model.loc("player_aspect_pill", aspectLabel(sp.aspectMode)), icon: "aspectratio")
        }.buttonStyle(.dialbirdPillFocus)
        #if os(tvOS)
        .focused($tvChromeFocus, equals: "aspect")
        #endif

        Button {
            model.store.refreshTrackOptions(slotIndex: 0)
            panel = .tracks
        } label: {
            DialbirdPill(title: model.loc("player_audio_tracks"), icon: "captions.bubble")
        }.buttonStyle(.dialbirdPillFocus)
        #if os(tvOS)
        .focused($tvChromeFocus, equals: "tracks")
        #endif

        if sp.feedOptions.count > 1 {
            ForEach(Array(sp.feedOptions.enumerated()), id: \.offset) { idx, feed in
                Button {
                    scheduleOsdAutoHide(for: sp)
                    model.store.switchFeedInPlayer(feedIndex: Int32(idx))
                } label: {
                    DialbirdPill(
                        title: feed.badge.isEmpty ? "\(model.loc("player_stream_variants")) \((idx + 1).formatted(.number.locale(model.activeLocale)))" : feed.badge,
                        isSelected: idx == Int(sp.activeFeedIndex)
                    )
                }
                .buttonStyle(.dialbirdPillFocus)
                #if os(tvOS)
                .focused($tvChromeFocus, equals: "feed_\(idx)")
                #endif
            }
        }

        if sp.streamVariants.count > 1 {
            Button {
                panel = .variants
            } label: {
                DialbirdPill(title: model.loc("player_stream_variants"), icon: "arrow.triangle.branch")
            }.buttonStyle(.dialbirdPillFocus)
            #if os(tvOS)
            .focused($tvChromeFocus, equals: "variants")
            #endif
        }

        if model.playerSlice.hasEpisodeChoices {
            Button {
                panel = .episodes
            } label: {
                DialbirdPill(title: model.loc("player_episodes"), icon: "list.number")
            }.buttonStyle(.dialbirdPillFocus)
            #if os(tvOS)
            .focused($tvChromeFocus, equals: "episodes")
            #endif
        }

        if !sp.jellyfinChapters.isEmpty {
            Button {
                panel = .chapters
            } label: {
                DialbirdPill(title: model.loc("player_chapters"), icon: "bookmark")
            }.buttonStyle(.dialbirdPillFocus)
            #if os(tvOS)
            .focused($tvChromeFocus, equals: "chapters")
            #endif
        }

        if model.isMpvActiveOnPrimarySlot && (!sp.subtitleTracks.isEmpty || !sp.isLiveStream) {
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
            }.buttonStyle(.dialbirdPillFocus)
            #if os(tvOS)
            .focused($tvChromeFocus, equals: "sub_sync")
            #endif
        }

        Button {
            scheduleOsdAutoHide(for: sp)
            model.store.toggleStatsForNerds()
        } label: {
            DialbirdPill(title: model.loc("player_stats_for_nerds"), isSelected: st.showStatsForNerds, icon: "chart.bar")
        }.buttonStyle(.dialbirdPillFocus)
        #if os(tvOS)
        .focused($tvChromeFocus, equals: "stats")
        #endif
    }

    func aspectLabel(_ mode: VideoAspectMode) -> String {
        switch mode {
        case .fill: return model.loc("player_aspect_fill")
        case .ratio169: return model.loc("player_aspect_16_9")
        case .ratio43: return model.loc("player_aspect_4_3")
        default: return model.loc("player_aspect_fit")
        }
    }

    @ViewBuilder
    func topBarLeading(_ sp: ActivePlaybackState, state st: MainUiState, dark: DialbirdTheme) -> some View {
        Button {
            if st.canReturnToMultiView {
                model.store.returnToMultiView()
            } else {
                model.store.closeSinglePlayer(resumeGuidePreview: true)
            }
        } label: {
            Image(systemName: "chevron.backward.circle.fill")
                .font(.system(size: 26))
                .frame(minWidth: 44, minHeight: 44)
                .foregroundStyle(dark.overlayText)
        }
        .accessibilityLabel(model.loc("common_back"))
        .buttonStyle(.dialbirdFocus(cornerRadius: 16))
        #if os(tvOS)
        .focused($tvChromeFocus, equals: "back")
        #elseif os(iOS)
        .keyboardShortcut(.escape, modifiers: [])
        #endif

        VStack(alignment: .leading, spacing: 2) {
            Text(sp.title)
                .font(DialbirdTheme.font(18, weight: .bold))
                .foregroundStyle(dark.overlayText)
                .lineLimit(1)
            Text(sp.currentProgramTitle.isEmpty ? sp.subtitle : sp.currentProgramTitle)
                .font(DialbirdTheme.font(13))
                .foregroundStyle(dark.overlayTextMuted)
                .lineLimit(1)
            let explanation = model.playbackDiagnosticsSlice.viewerExplanation
            if !explanation.isEmpty {
                Text(explanation)
                    .font(DialbirdTheme.font(11, weight: .semibold))
                    .foregroundStyle(dark.accentText)
                    .lineLimit(1)
            }
        }
    }

    @ViewBuilder
    func topBarTrailing(_ sp: ActivePlaybackState, state st: MainUiState, dark: DialbirdTheme) -> some View {
        if model.playerSlice.waitingForPreviousTuner {
            Text(model.loc("player_waiting_previous_tuner"))
                .font(DialbirdTheme.font(11, weight: .bold))
                .padding(.horizontal, 8)
                .padding(.vertical, 4)
                .background(Capsule().fill(dark.warning.opacity(0.24)))
                .overlay(Capsule().strokeBorder(dark.warning.opacity(0.75), lineWidth: 1))
                .foregroundStyle(dark.overlayText)
        }
        if st.showStatsForNerds {
            let engineBadge = sp.activeEngineBackend.isEmpty
                ? (model.playbackEngine.slotState(slotId: 0)?.activeEngineBackend ?? "")
                : sp.activeEngineBackend
            if !engineBadge.isEmpty {
                Text(engineBadge)
                    .font(DialbirdTheme.font(11, weight: .bold))
                    .padding(.horizontal, 8)
                    .padding(.vertical, 4)
                    .background(Capsule().fill(dark.overlayPillIdle))
                    .foregroundStyle(dark.accentText)
            }

            if sp.isPlexPlayback {
                if !sp.activePlexPlayMethod.isEmpty {
                    Text(sp.activePlexPlayMethod)
                        .font(DialbirdTheme.font(11, weight: .bold))
                        .padding(.horizontal, 8)
                        .padding(.vertical, 4)
                        .background(Capsule().fill(dark.overlayPillIdle))
                        .foregroundStyle(dark.liveGreen)
                }
                if !sp.activePlexRouteTier.isEmpty {
                    Text(sp.activePlexRouteTier)
                        .font(DialbirdTheme.font(11, weight: .bold))
                        .padding(.horizontal, 8)
                        .padding(.vertical, 4)
                        .background(Capsule().fill(dark.overlayPillIdle))
                        .foregroundStyle(dark.overlayText)
                }
            }
        }

        if sp.audioGainPercent > 100 {
            Text("\(sp.audioGainPercent)%")
                .font(DialbirdTheme.font(11, weight: .bold))
                .padding(.horizontal, 8)
                .padding(.vertical, 4)
                .background(Capsule().fill(dark.overlayPillIdle))
                .foregroundStyle(dark.overlayText)
        }

        if st.showFormatBadges && !formatTelemetry.badgePills.isEmpty {
            HStack(spacing: 6) {
                ForEach(formatTelemetry.badgePills, id: \.self) { pill in
                    Text(pill)
                        .font(DialbirdTheme.font(10, weight: .bold))
                        .padding(.horizontal, 8)
                        .padding(.vertical, 4)
                        .background(Capsule().fill(dark.accent.opacity(0.24)))
                        .overlay(Capsule().strokeBorder(dark.accent.opacity(0.65), lineWidth: 1))
                        .foregroundStyle(dark.overlayText)
                }
            }
        } else if sp.decodedHeight > 0 {
            Text("\(sp.decodedWidth)x\(sp.decodedHeight)")
                .font(DialbirdTheme.font(11, weight: .bold))
                .padding(.horizontal, 8)
                .padding(.vertical, 4)
                .background(Capsule().fill(dark.overlayPillIdle))
                .foregroundStyle(dark.overlayText)
        }

        #if !os(tvOS)
        if st.supportsHandheldPip && model.isPictureInPictureAvailable {
            Button {
                scheduleOsdAutoHide(for: sp)
                model.playbackEngine.togglePictureInPicture(slotId: 0)
            } label: {
                DialbirdPill(title: model.loc("player_pip_btn", fallback: "PiP"), icon: "pip.enter")
            }
            .buttonStyle(.dialbirdPillFocus)
        }
        if ParentalGate.shared.allowsExternalHandoff(rules: st.effectiveParentRules),
           model.playbackEngine.allowsAirPlayVideo(slotId: 0) {
            AirPlayRoutePickerRepresentable()
                .frame(width: 44, height: 44)
        }
        #endif

        if st.enabledModules.iptvLive {
            Button {
                withAnimation { showSideGuide.toggle() }
            } label: {
                DialbirdPill(title: model.loc("nav_tv_guide"), isSelected: showSideGuide, icon: "sidebar.right")
            }
            .buttonStyle(.dialbirdPillFocus)
            #if os(tvOS)
            .focused($tvChromeFocus, equals: "side_guide")
            #endif
        }
    }

    @ViewBuilder
    func errorRecoveryOverlay(_ sp: ActivePlaybackState, state st: MainUiState, message: String) -> some View {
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
        let offersUserAgentOverride = PlayerUserAgentRecovery.isOffered(
            hint: hint,
            httpCode: httpCode,
            isMutationRestricted: st.isMutationRestricted
        )

        let resolvedMessage: String = {
            if message == "err_provider_conn_limit" {
                return model.loc("err_provider_conn_limit")
            }
            if message == "err_recording_handoff" {
                return model.loc("err_recording_handoff")
            }
            return message
        }()
        let dark = theme.darkOverlayTheme
        VStack(alignment: .leading, spacing: 12) {
            Text(resolvedMessage)
                .font(DialbirdTheme.font(16, weight: .bold))
                .foregroundStyle(dark.overlayText)

            if let httpCode {
                Text("HTTP \(httpCode)")
                    .font(DialbirdTheme.font(13, weight: .semibold))
                    .foregroundStyle(dark.warning)
            }

            if let reasonText = recoveryGuidanceText(hint: hint, httpCode: httpCode) {
                Text(reasonText)
                    .font(DialbirdTheme.font(12))
                    .foregroundStyle(dark.overlayTextMuted)
            }

            DialbirdShelf {
                HStack(spacing: 10) {
                    Button {
                        model.store.retryCurrentStream(forceSoftwareDecoder: false, resumePlayback: true)
                    } label: {
                        Text(model.loc("common_retry"))
                            .foregroundStyle(dark.onAccent)
                    }
                    .buttonStyle(.dialbirdPrimary)
                    .tint(dark.accent)
                    #if os(tvOS)
                    .focused($tvChromeFocus, equals: PlayerPromptFocus.retry)
                    #endif

                    if model.store.canOfferSoftwareDecodingForCurrentError() {
                        Button(model.loc("player_decoder_software")) {
                            model.store.retryCurrentStream(forceSoftwareDecoder: true, resumePlayback: true)
                        }
                        .buttonStyle(.bordered)
                        .foregroundStyle(dark.overlayText)
                    }

                    if offersUserAgentOverride {
                        Button(model.loc("source_ua_override_label", fallback: "Change User-Agent")) {
                            panel = .userAgent
                        }
                        .buttonStyle(.bordered)
                        .foregroundStyle(dark.overlayText)
                    }

                    #if !os(tvOS)
                    Button(model.loc("player_copy_playback_details")) {
                        model.copyRedactedDiagnosticsToClipboard()
                    }
                    .buttonStyle(.bordered)
                    .foregroundStyle(dark.overlayText)
                    #endif

                    Button(model.loc("common_close")) {
                        model.store.closeSinglePlayer(resumeGuidePreview: true)
                    }
                    .buttonStyle(.bordered)
                    .foregroundStyle(dark.overlayText)
                }
            }
        }
        .padding(20)
        .frame(maxWidth: 560)
        .background(RoundedRectangle(cornerRadius: 16).fill(dark.overlayCard))
        .overlay(RoundedRectangle(cornerRadius: 16).strokeBorder(dark.overlayBorder, lineWidth: 1))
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
    func streamLockBadgePopup(pills: [String]) -> some View {
        HStack(spacing: 8) {
            Image(systemName: "sparkles.tv")
                .font(.system(size: 13, weight: .bold))
                .foregroundStyle(theme.darkOverlayTheme.accentText)
            Text(model.loc("player_format_locked"))
                .font(DialbirdTheme.font(11, weight: .bold))
                .foregroundStyle(theme.overlayTextMuted)
            ForEach(pills, id: \.self) { pill in
                Text(pill)
                    .font(DialbirdTheme.font(11, weight: .bold))
                    .padding(.horizontal, 8)
                    .padding(.vertical, 4)
                    .background(Capsule().fill(theme.darkOverlayTheme.accent.opacity(0.28)))
                    .overlay(Capsule().strokeBorder(theme.darkOverlayTheme.accent.opacity(0.75), lineWidth: 1))
                    .foregroundStyle(theme.overlayText)
            }
        }
        .padding(.horizontal, 12)
        .padding(.vertical, 8)
        .background(Capsule().fill(theme.overlayCard.opacity(0.92)))
        .overlay(Capsule().strokeBorder(theme.overlayBorder, lineWidth: 1))
    }

    @ViewBuilder
    func edgeSubtitleSyncBar(state st: MainUiState) -> some View {
        let curOffset = st.captionStyle.offsetMs
        ViewThatFits(in: .horizontal) {
            HStack(spacing: 8) {
                subSyncHeader
                subSyncOffsetControls(curOffset: curOffset, showCenterValue: true)
                subSyncDoneButton
            }
            VStack(alignment: .leading, spacing: 8) {
                HStack(spacing: 8) {
                    subSyncHeader
                    Spacer(minLength: 8)
                    Text("\(curOffset >= 0 ? "+" : "")\(curOffset)ms")
                        .font(DialbirdTheme.font(12, weight: .bold).monospacedDigit())
                        .foregroundStyle(theme.darkOverlayTheme.accentText)
                    subSyncDoneButton
                }
                DialbirdShelf {
                    HStack(spacing: 8) {
                        subSyncOffsetControls(curOffset: curOffset, showCenterValue: false)
                    }
                }
            }
        }
        .padding(.horizontal, 12)
        .padding(.vertical, 8)
        .background(RoundedRectangle(cornerRadius: 14).fill(theme.overlayCard.opacity(0.94)))
        .overlay(RoundedRectangle(cornerRadius: 14).strokeBorder(theme.overlayBorder, lineWidth: 1))
    }

    @ViewBuilder
    private var subSyncHeader: some View {
        Image(systemName: "captions.bubble")
            .foregroundStyle(theme.darkOverlayTheme.accentText)
        Text(model.loc("player_sub_sync_title"))
            .font(DialbirdTheme.font(12, weight: .semibold))
            .foregroundStyle(theme.overlayText)
    }

    /// Unified subtitle-sync step controls (`A-MOD-2` #6: eliminates duplicated button group).
    @ViewBuilder
    private func subSyncOffsetControls(curOffset: Int64, showCenterValue: Bool) -> some View {
        Button("-250ms") {
            model.store.setVodCaptionOffsetMs(offsetMs: curOffset - 250)
        }
        .buttonStyle(.bordered)
        Button("-50ms") {
            model.store.setVodCaptionOffsetMs(offsetMs: curOffset - 50)
        }
        .buttonStyle(.bordered)
        #if os(tvOS)
        .focused($tvChromeFocus, equals: PlayerPromptFocus.subSync)
        #endif
        if showCenterValue {
            Text("\(curOffset >= 0 ? "+" : "")\(curOffset)ms")
                .font(DialbirdTheme.font(12, weight: .bold).monospacedDigit())
                .foregroundStyle(theme.darkOverlayTheme.accentText)
                .frame(minWidth: 64)
        }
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
    }

    @ViewBuilder
    private var subSyncDoneButton: some View {
        Button {
            withAnimation(.easeInOut(duration: 0.18)) {
                showSubSyncBar = false
            }
        } label: {
            Text(model.loc("common_done"))
                .foregroundStyle(theme.onAccent)
        }
        .buttonStyle(.dialbirdPrimary)
        .tint(theme.darkOverlayTheme.accent)
    }
}
