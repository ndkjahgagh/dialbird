import SwiftUI
import UIKit
import DialbirdCore

enum PlayerUserAgentRecovery {
    static func isOffered(hint: PlaybackRecoveryHint, httpCode: Int32?, isMutationRestricted: Bool) -> Bool {
        guard !isMutationRestricted else { return false }
        if hint == .authHttp403 || hint == .providerHttp456 { return true }
        guard let httpCode else { return false }
        return [403, 456, 458, 511].contains(httpCode)
    }
}

/// Focus keys the player assigns itself when a prompt appears while the controls are hidden.
enum PlayerPromptFocus {
    static let surface = "surface"
    static let subSync = "subtitle_sync_minus_50"
    static let retry = "recovery_retry"
    static let skip = "skip_segment"
    static let upNext = "up_next_play"

    /// Returns nil when focus must stay where the viewer put it.
    static func target(
        showControls: Bool,
        hasOpenPanel: Bool,
        showsRecovery: Bool,
        showsUpNext: Bool,
        showsSkip: Bool
    ) -> String? {
        if hasOpenPanel { return nil }
        if showsRecovery { return retry }
        if showControls { return nil }
        if showsUpNext { return upNext }
        return showsSkip ? skip : surface
    }
}

enum PlayerControlsAutoHide {
    /// Playback values that must restart the hide timer when they change.
    static func triggers(isPaused: Bool, errorMessage: String?) -> [Bool] {
        [isPaused, errorMessage != nil]
    }

    static func isAllowed(
        showControls: Bool,
        isPaused: Bool,
        errorMessage: String?,
        isScrubbing: Bool,
        hasOpenPanel: Bool
    ) -> Bool {
        showControls && !isPaused && errorMessage == nil && !isScrubbing && !hasOpenPanel
    }
}

/// Shared by playback, recording sidecars and the settings preview.
struct DialbirdCaptionText: View {
    let text: String
    let style: CaptionStylePrefs
    let isTv: Bool

    var body: some View {
        let subtitle = Text(text)
            .font(DialbirdTheme.font((isTv ? 22 : 16) * CGFloat(style.textScalePercent) / 100, weight: .semibold))
            .multilineTextAlignment(.center)
        let ink = subtitle.foregroundStyle(DialbirdTheme.color(Int64(UInt32(bitPattern: style.textColorArgb))))
        Group {
            switch style.edgeType {
            case 1:
                ink.background {
                    // Draw the eight adjacent offsets only for outline mode.
                    // Keep decoration out of both layout and VoiceOver.
                    ZStack {
                        ForEach(-1...1, id: \.self) { x in
                            ForEach(-1...1, id: \.self) { y in
                                if x != 0 || y != 0 {
                                    subtitle.foregroundStyle(.black)
                                        .offset(x: CGFloat(x), y: CGFloat(y))
                                }
                            }
                        }
                    }
                    .accessibilityHidden(true)
                }
            case 2:
                ink.shadow(color: .black, radius: 1, x: 2, y: 2)
            default:
                ink
            }
        }
        .padding(.horizontal, 12)
        .padding(.vertical, 6)
        .background(RoundedRectangle(cornerRadius: 8).fill(Color.black.opacity(Double(style.bgAlphaPercent) / 100)))
    }
}

struct PlayerCaptionLayer: View {
    let cues: [TextCue]
    let state: MainUiState
    let showControls: Bool

    var body: some View {
        if !cues.isEmpty {
            VStack {
                Spacer()
                VStack(spacing: 4) {
                    ForEach(Array(cues.enumerated()), id: \.offset) { _, cue in
                        if !cue.text.isEmpty {
                            DialbirdCaptionText(text: cue.text, style: state.captionStyle, isTv: state.isTvDevice)
                        }
                    }
                }
                .padding(.horizontal, state.subUseMargins ? 48 : 24)
                .padding(.bottom, showControls ? (state.subUseMargins ? 148 : 130) : (state.subUseMargins ? 52 : 28))
            }
            .allowsHitTesting(false)
        }
    }
}

struct PlayerOverlayView: View {
    @Environment(AppModel.self) var model
    @Environment(\.dialbirdTheme) var theme

    @State var showControls = true
    @State var showSideGuide = false
    @State var sideGuideClose = PlayerSideGuideCloseAction()
    enum Panel: String, Identifiable {
        case tracks, userAgent, manualCatchup, variants, episodes, chapters, diagnostics
        var id: String { rawValue }
    }
    @State var panel: Panel?
    @State var sleepTimerSelection: Int?
    @State var pendingDiagnostics: ChannelEntity?
    @State var pendingDefaultAgent: String?
    @State var showSubSyncBar = false
    @State var customCatchupOffsetMin = 45
    @State var currentPosMs: Int64 = 0
    @State var minScrubPosMs: Int64 = 0
    @State var totalDurMs: Int64 = 0
    @State var isLiveSeekWindow = false
    @State var scrubPosMs: Double = 0
    @State var isScrubbing = false
    @State var pollTask: Task<Void, Never>?
    @State var formatTelemetry = AppleFormatBadgeTelemetry()
    @State var showStreamLockPopup = false
    @State var lastPopupRevision: UInt64 = 0
    @State var popupDismissTask: Task<Void, Never>?
    @State var autoSkippedBannerText: String?
    @State var autoSkippedUndoPosMs: Int64?
    @State var autoSkipBannerTask: Task<Void, Never>?
    @State var autoSkippedLocalIds: Set<String> = []
    @State var cachedActiveChannel: ChannelEntity?
    @State var cachedActiveChannelId: String = ""
    @State var cachedActiveChannelCatalogRev: Int64 = -1
    @State var gestureHudText: String?
    @State var gestureHudTask: Task<Void, Never>?
    @State var osdAutoHideTask: Task<Void, Never>?
    @State var dragStartBrightness: CGFloat?
    #if os(iOS)
    @State private var adjustedScreen: UIScreen?
    @State private var initialBrightness: CGFloat?
    @State private var lastAppliedBrightness: CGFloat?
    #endif
    struct SkipPrompt: Equatable {
        let slot: ObjectIdentifier
        let generation: UInt64
        let segment: String
        let startMs: Int64
        let endMs: Int64
    }
    @State var skipPrompt: SkipPrompt?
    @State var dragStartVolume: Float?
    #if os(tvOS)
    @FocusState var tvChromeFocus: String?
    @State var lastTvChromeFocusBeforePanel: String?
    @State var tvPromptFocusTask: Task<Void, Never>?
    #endif
    @State var liveBehindMs: Int64 = 0

    var body: some View {
        // A-PERF-1: Subscribe strictly to playerSlice + tvOS device flag + subtitleCues instead of monolithic `uiState`.
        let _ = model.playerSlice
        let _ = model.shellSlice.isTvDevice
        let st = model.currentState
        let sp = st.singlePlayer
        let dark = theme.darkOverlayTheme
        let activeCues = model.subtitleCues.isEmpty
            ? (model.playbackEngine.slotState(slotId: 0)?.cues ?? [])
            : model.subtitleCues
        let isMpvNativeSubtitles: Bool = {
            if model.isMpvActiveOnPrimarySlot { return true }
            let backend = sp.activeEngineBackend.isEmpty
                ? (model.playbackEngine.slotState(slotId: 0)?.activeEngineBackend ?? "")
                : sp.activeEngineBackend
            return backend.localizedCaseInsensitiveContains("mpv")
        }()

        let baseContent = ZStack {
            playerCanvasLayer(
                sp: sp,
                state: st,
                dark: dark,
                activeCues: activeCues,
                isMpvNativeSubtitles: isMpvNativeSubtitles
            )
            playerSecondaryOverlays(sp: sp, state: st, dark: dark)
        }
        applyPlayerPresentationModifiers(to: baseContent, sp: sp, state: st)
    }

    @ViewBuilder
    private func playerCanvasLayer(
        sp: ActivePlaybackState,
        state st: MainUiState,
        dark: DialbirdTheme,
        activeCues: [TextCue],
        isMpvNativeSubtitles: Bool
    ) -> some View {
        Color.black.ignoresSafeArea()

        VideoSlotSurface(slotId: 0, engine: model.playbackEngine, aspectMode: sp.aspectMode)
            .ignoresSafeArea()
            #if !os(tvOS)
            .overlay {
                mobileGestureSurface(sp: sp, state: st)
            }
            #endif

        #if os(tvOS)
        if !showControls && !showSideGuide && sp.errorMessage == nil && !sp.stallDetected {
            Button {
                withAnimation(.easeInOut(duration: 0.2)) {
                    showControls = true
                }
                scheduleOsdAutoHide(for: sp)
            } label: {
                Color.clear
                    .contentShape(Rectangle())
                    .frame(maxWidth: .infinity, maxHeight: .infinity)
            }
            .buttonStyle(.plain)
            .focused($tvChromeFocus, equals: PlayerPromptFocus.surface)
            .onMoveCommand { _ in
                withAnimation(.easeInOut(duration: 0.2)) {
                    showControls = true
                }
                scheduleOsdAutoHide(for: sp)
            }
        }
        #endif

        if !isMpvNativeSubtitles {
            PlayerCaptionLayer(cues: activeCues, state: st, showControls: showControls)
        }

        if let err = sp.errorMessage {
            errorRecoveryOverlay(sp, state: st, message: err)
                .environment(\.dialbirdTheme, dark)
                .environment(\.colorScheme, .dark)
        } else if sp.stallDetected {
            errorRecoveryOverlay(sp, state: st, message: model.loc("player_stall_prompt"))
                .environment(\.dialbirdTheme, dark)
                .environment(\.colorScheme, .dark)
        } else if sp.isBuffering || model.playerSlice.waitingForPreviousTuner {
            let statusText = model.playerSlice.waitingForPreviousTuner
                ? model.loc("player_waiting_previous_tuner")
                : model.loc("player_buffering_stream")
            ProgressView(statusText)
                .tint(dark.accent)
                .foregroundStyle(dark.overlayText)
                .padding(18)
                .background(dark.overlayCard, in: RoundedRectangle(cornerRadius: 14))
                .overlay(RoundedRectangle(cornerRadius: 14).strokeBorder(dark.overlayBorder, lineWidth: 1))
                .environment(\.dialbirdTheme, dark)
                .environment(\.colorScheme, .dark)
        }

        if showControls {
            controlsChrome(sp, state: st)
                .environment(\.dialbirdTheme, dark)
                .environment(\.colorScheme, .dark)
                #if os(tvOS)
                .onChange(of: tvChromeFocus) { _, newValue in
                    if let newValue, newValue != PlayerPromptFocus.surface && !hasOpenPanel {
                        lastTvChromeFocusBeforePanel = newValue
                    }
                    scheduleOsdAutoHide(for: model.currentState.singlePlayer)
                }
                #endif
        }
    }

    @ViewBuilder
    private func playerSecondaryOverlays(
        sp: ActivePlaybackState,
        state st: MainUiState,
        dark: DialbirdTheme
    ) -> some View {
        if st.showFormatBadges && showStreamLockPopup && !formatTelemetry.badgePills.isEmpty {
            VStack {
                HStack {
                    Spacer()
                    streamLockBadgePopup(pills: formatTelemetry.badgePills)
                        .environment(\.dialbirdTheme, dark)
                        .environment(\.colorScheme, .dark)
                        .padding(.top, showControls ? 76 : 20)
                        .padding(.trailing, 20)
                }
                Spacer()
            }
            .allowsHitTesting(false)
            .transition(.move(edge: .top).combined(with: .opacity))
        }

        if let hudText = gestureHudText {
            Text(hudText)
                .font(DialbirdTheme.font(14, weight: .bold))
                .foregroundStyle(dark.overlayText)
                .padding(.horizontal, 16)
                .padding(.vertical, 10)
                .background(Capsule().fill(dark.overlayCard))
                .overlay(Capsule().strokeBorder(dark.overlayBorder, lineWidth: 1))
                .allowsHitTesting(false)
        }

        if let skipBanner = autoSkippedBannerText {
            VStack {
                HStack(spacing: 10) {
                    Image(systemName: "forward.end.fill")
                        .foregroundStyle(dark.accentText)
                    Text(skipBanner)
                        .font(DialbirdTheme.font(13, weight: .semibold))
                        .foregroundStyle(dark.overlayText)
                    if let undoPos = autoSkippedUndoPosMs {
                        Button(model.loc("common_undo", fallback: "Undo")) {
                            currentPosMs = undoPos
                            model.store.seekToSinglePlayer(positionMs: undoPos)
                            withAnimation { autoSkippedBannerText = nil }
                        }
                        .buttonStyle(.bordered)
                        .foregroundStyle(dark.overlayText)
                    }
                }
                .padding(.horizontal, 14)
                .padding(.vertical, 8)
                .background(Capsule().fill(dark.overlayCard))
                .overlay(Capsule().strokeBorder(dark.overlayBorder, lineWidth: 1))
                .environment(\.dialbirdTheme, dark)
                .environment(\.colorScheme, .dark)
                .padding(.top, showControls ? 74 : 20)
                Spacer()
            }
            .transition(.opacity)
        }

        if showSideGuide {
            HStack {
                Spacer()
                PlayerSideGuide(onClose: sideGuideClose)
                    .equatable()
                    .environment(\.dialbirdTheme, dark)
                    .environment(\.colorScheme, .dark)
                    .onAppear {
                        sideGuideClose.close = { withAnimation { showSideGuide = false } }
                    }
                    .onDisappear {
                        sideGuideClose.close = {}
                    }
            }
            .transition(.move(edge: .trailing))
        }

        if st.showCornerClock && !showControls && !hasOpenPanel && !st.showStatsForNerds {
            playerCornerClockOverlay(state: st, dark: dark)
        }

        if st.showStatsForNerds, !showControls, !hasOpenPanel,
           sp.errorMessage == nil, !sp.stallDetected, !showsUpNext(sp), skipPrompt == nil,
           let snap = model.store.captureCurrentDiagnostics(slotIndex: 0) {
            VStack {
                HStack {
                    PlayerStatsOverlayView(snap: snap, state: st, sp: sp, formatTelemetry: formatTelemetry)
                        .environment(\.dialbirdTheme, dark)
                        .environment(\.colorScheme, .dark)
                    Spacer()
                }
                Spacer()
            }
            .padding(20)
            .allowsHitTesting(false)
        }

        if !showControls {
            VStack {
                Spacer(minLength: 0)
                playbackPrompt(sp, state: st)
            }
            .padding(.bottom, 24)
        }
    }

    private func playerCornerClockOverlay(state st: MainUiState, dark: DialbirdTheme) -> some View {
        let tz = DialbirdTimeFormatter.resolvedTimeZone(
            useDeviceLocal: st.useDeviceLocalTimezone,
            manualId: st.manualTimezoneId
        )
        return TimelineView(.periodic(from: .now, by: 30)) { context in
            VStack {
                HStack {
                    Spacer()
                    Text(
                        DialbirdTimeFormatter.formatClockTime(
                            epochSec: Int64(context.date.timeIntervalSince1970),
                            use24Hour: st.use24HourTime,
                            timeZone: tz,
                            locale: model.activeLocale
                        )
                    )
                    .font(DialbirdTheme.font(13, weight: .semibold))
                    .foregroundStyle(dark.overlayText)
                    .padding(.horizontal, 12)
                    .padding(.vertical, 6)
                    .background(Capsule().fill(dark.overlayCard.opacity(0.9)))
                    .overlay(Capsule().strokeBorder(dark.overlayBorder.opacity(0.75), lineWidth: 1))
                }
                Spacer()
            }
            .padding(20)
        }
        .allowsHitTesting(false)
    }

    @ViewBuilder
    private func playerSheetView(for destination: Panel, sp: ActivePlaybackState, state st: MainUiState) -> some View {
        switch destination {
        case .tracks: tracksAndOptionsSheet(sp, state: st)
        case .userAgent: userAgentRecoverySheet(state: st)
        case .manualCatchup:
            if let ch = activeChannel(for: sp, state: st) { manualCatchupSheet(channel: ch, state: st) }
        case .variants: streamVariantsSheet(sp)
        case .episodes: PlayerEpisodePicker(panel: $panel)
        case .chapters: chaptersSheet(sp)
        case .diagnostics: catchupDiagnosticsSheet(model.playerSlice.catchupDiagnostics)
        }
    }

    private func applyPlayerPresentationModifiers<Content: View>(
        to content: Content,
        sp: ActivePlaybackState,
        state st: MainUiState
    ) -> some View {
        let withSheet = content
            #if os(iOS)
            .statusBarHidden()
            .persistentSystemOverlays(.hidden)
            .onReceive(NotificationCenter.default.publisher(for: UIApplication.didEnterBackgroundNotification)) { _ in
                restoreBrightness()
            }
            #endif
            .sheet(item: Binding(
                get: { panel ?? (diagnosticsVisible ? Panel.diagnostics : nil) },
                set: { next in
                    if next == nil && panel == nil && diagnosticsVisible { model.dismissCatchupDiagnostics() }
                    panel = next
                }
            ), onDismiss: {
                #if os(tvOS)
                if showSubSyncBar { movePromptFocus(to: PlayerPromptFocus.subSync) }
                #endif
                // Wait for the prior presentation to finish before requesting its successor.
                guard let channel = pendingDiagnostics else { return }
                pendingDiagnostics = nil
                guard model.currentState.singlePlayer.isSinglePlayerOpen else { return }
                model.runCatchupDiagnostics(channel: channel)
            }) { destination in
                playerSheetView(for: destination, sp: sp, state: st)
            }
        return applyPlayerLifecycleModifiers(to: withSheet, sp: sp, state: st)
    }

    private func applyPlayerLifecycleModifiers<Content: View>(
        to content: Content,
        sp: ActivePlaybackState,
        state st: MainUiState
    ) -> some View {
        let withLifecycle = content
            .onAppear {
                refreshActiveChannelCache(for: sp, state: st)
                model.playbackEngine.setSubUseMargins(st.subUseMargins)
                refreshFormatTelemetry(showFormatBadges: st.showFormatBadges)
                startPositionPolling()
                scheduleOsdAutoHide(for: sp)
            }
            .onChange(of: sp.activeChannelId) { _, _ in
                autoSkipBannerTask?.cancel()
                autoSkippedBannerText = nil
                autoSkippedUndoPosMs = nil
                autoSkippedLocalIds.removeAll()
                let cur = model.currentState
                refreshActiveChannelCache(for: cur.singlePlayer, state: cur)
            }
            .onChange(of: st.catalogRevision) { _, _ in
                let cur = model.currentState
                refreshActiveChannelCache(for: cur.singlePlayer, state: cur)
            }
            .onChange(of: sp.title) { _, _ in
                autoSkipBannerTask?.cancel()
                autoSkippedBannerText = nil
                autoSkippedUndoPosMs = nil
                autoSkippedLocalIds.removeAll()
            }
            .onChange(of: showControls) { _, visible in
                if visible {
                    if !isScrubbing && model.playbackEngine.hasSlot(slotId: 0) {
                        let slot = model.playbackEngine.acquireSlot(slotId: 0)
                        let curSp = model.currentState.singlePlayer
                        if curSp.isLiveStream {
                            let bounds = LiveTimelineBounds.resolve(
                                isLive: true,
                                liveRange: slot.seekableRangeMs() ?? model.playerSlice.liveSeekableRangeMs,
                                confirmedPosMs: slot.confirmedPositionMs()?.int64Value ?? model.playerSlice.confirmedPositionMs,
                                pendingSeekMs: slot.pendingSeekPositionMs()?.int64Value ?? model.playerSlice.pendingSeekPositionMs,
                                fallbackPositionMs: slot.currentPositionMs()?.int64Value ?? currentPosMs,
                                fallbackDurationMs: slot.durationMs()?.int64Value ?? totalDurMs
                            )
                            isLiveSeekWindow = bounds.isLiveWindow
                            minScrubPosMs = bounds.minMs
                            totalDurMs = bounds.maxMs
                            currentPosMs = bounds.currentMs
                            scrubPosMs = Double(bounds.currentMs)
                        } else {
                            isLiveSeekWindow = false
                            minScrubPosMs = 0
                            let duration = model.store.playerTitleDuration(local: slot.durationMs()?.int64Value ?? 0)
                            if let local = slot.currentPositionMs()?.int64Value {
                                let position = model.store.playerTitlePosition(local: local)
                                totalDurMs = duration
                                currentPosMs = max(0, duration > 0 ? min(position, duration) : position)
                                scrubPosMs = Double(currentPosMs)
                            }
                        }
                    }
                    scheduleOsdAutoHide(for: model.currentState.singlePlayer)
                } else {
                    osdAutoHideTask?.cancel()
                    osdAutoHideTask = nil
                }
            }
            .onChange(of: PlayerControlsAutoHide.triggers(isPaused: sp.isPaused, errorMessage: sp.errorMessage)) { _, _ in
                scheduleOsdAutoHide(for: model.currentState.singlePlayer)
            }
            .onChange(of: isScrubbing) { _, _ in
                scheduleOsdAutoHide(for: model.currentState.singlePlayer)
            }
            .onChange(of: showSideGuide) { _, _ in
                scheduleOsdAutoHide(for: model.currentState.singlePlayer)
            }
            .onChange(of: panel) { _, _ in
                scheduleOsdAutoHide(for: model.currentState.singlePlayer)
            }
            .onChange(of: showSubSyncBar) { _, _ in
                scheduleOsdAutoHide(for: model.currentState.singlePlayer)
            }
        return applyPlayerCommandModifiers(to: withLifecycle, sp: sp, state: st)
    }

    private func applyPlayerCommandModifiers<Content: View>(
        to content: Content,
        sp: ActivePlaybackState,
        state st: MainUiState
    ) -> some View {
        content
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
                refreshFormatTelemetry(showFormatBadges: model.currentState.showFormatBadges)
            }
            .onDisappear {
                #if os(iOS)
                restoreBrightness()
                #endif
                pollTask?.cancel()
                popupDismissTask?.cancel()
                autoSkipBannerTask?.cancel()
                gestureHudTask?.cancel()
                osdAutoHideTask?.cancel()
                #if os(tvOS)
                tvPromptFocusTask?.cancel()
                #endif
                TrickplaySpriteCache.shared.clear()
            }
            #if os(tvOS)
            .onChange(of: promptFocusTarget(sp, state: st), initial: true) { _, target in
                movePromptFocus(to: target ?? (showControls && !hasOpenPanel ? "play_pause" : nil))
            }
            .onChange(of: hasOpenPanel) { wasOpen, isOpen in
                if wasOpen && !isOpen && showControls && st.singlePlayer.errorMessage == nil && !st.singlePlayer.stallDetected {
                    movePromptFocus(to: lastTvChromeFocusBeforePanel ?? "play_pause")
                }
            }
            .onPlayPauseCommand {
                model.store.togglePauseSinglePlayer()
                scheduleOsdAutoHide(for: model.currentState.singlePlayer)
            }
            .onExitCommand {
                handleTvExitCommand(state: st)
            }
            #endif
    }

    #if os(tvOS)
    private func handleTvExitCommand(state st: MainUiState) {
        if showSubSyncBar {
            withAnimation(.easeInOut(duration: 0.18)) { showSubSyncBar = false }
        } else if showSideGuide {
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

    // A-PERF-2: O(1) channel lookup via DialbirdStore instead of bridging 40k allEnabledChannels/visibleChannels.
    func refreshActiveChannelCache(for sp: ActivePlaybackState, state st: MainUiState) {
        let id = sp.activeChannelId
        guard !id.isEmpty else {
            cachedActiveChannel = nil
            cachedActiveChannelId = ""
            cachedActiveChannelCatalogRev = st.catalogRevision
            return
        }
        if cachedActiveChannelId == id && cachedActiveChannelCatalogRev == st.catalogRevision {
            return
        }
        cachedActiveChannel = model.store.lookupEnabledChannelById(channelId: id)
            ?? model.store.visibleChannel(channelId: id, state: st)
        cachedActiveChannelId = id
        cachedActiveChannelCatalogRev = st.catalogRevision
    }

    func activeChannel(for sp: ActivePlaybackState, state st: MainUiState) -> ChannelEntity? {
        guard !sp.activeChannelId.isEmpty else { return nil }
        if cachedActiveChannelId == sp.activeChannelId && cachedActiveChannelCatalogRev == st.catalogRevision {
            return cachedActiveChannel
        }
        return model.store.lookupEnabledChannelById(channelId: sp.activeChannelId)
            ?? model.store.visibleChannel(channelId: sp.activeChannelId, state: st)
    }

    #if !os(tvOS)
    private func restoreBrightness() {
        if let screen = adjustedScreen, let original = initialBrightness, let applied = lastAppliedBrightness,
           abs(screen.brightness - applied) < 0.005 {
            screen.brightness = original
        }
        adjustedScreen = nil
        initialBrightness = nil
        lastAppliedBrightness = nil
        dragStartBrightness = nil
    }

    @ViewBuilder
    private func mobileGestureSurface(sp: ActivePlaybackState, state st: MainUiState) -> some View {
        GeometryReader { geo in
            Color.clear
                .contentShape(Rectangle())
                .onTapGesture(count: 2) { location in
                    guard !sp.isLiveStream || sp.isSeekable else { return }
                    let isLeft = location.x < geo.size.width * 0.5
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
                                    if adjustedScreen !== screen {
                                        restoreBrightness()
                                        adjustedScreen = screen
                                        initialBrightness = screen.brightness
                                    }
                                    if dragStartBrightness == nil {
                                        dragStartBrightness = screen.brightness
                                    }
                                    let base = dragStartBrightness ?? screen.brightness
                                    let next = max(0.05, min(1.0, base + deltaFraction))
                                    screen.brightness = next
                                    lastAppliedBrightness = screen.brightness
                                    showGestureHud(model.loc("player_brightness_hud", Int64((next * 100).rounded())))
                                }
                            } else {
                                if dragStartVolume == nil {
                                    dragStartVolume = model.playbackEngine.singlePlayerVolume
                                }
                                let base = dragStartVolume ?? model.playbackEngine.singlePlayerVolume
                                let next = max(0.0, min(1.0, base + Float(deltaFraction)))
                                model.setPrimarySlotVolume(next)
                                showGestureHud(model.loc("player_volume_hud", Int64((next * 100).rounded())))
                            }
                        }
                        .onEnded { value in
                            dragStartBrightness = nil
                            dragStartVolume = nil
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

    private var diagnosticsVisible: Bool {
        let diagnostics = model.playerSlice.catchupDiagnostics
        return diagnostics.isLoading || diagnostics.report != nil || diagnostics.error != nil
    }

    var hasOpenPanel: Bool {
        showSideGuide || panel != nil || pendingDiagnostics != nil || diagnosticsVisible || showSubSyncBar
    }

    private func canAutoHideControls(for sp: ActivePlaybackState) -> Bool {
        PlayerControlsAutoHide.isAllowed(
            showControls: showControls,
            isPaused: sp.isPaused,
            errorMessage: sp.errorMessage,
            isScrubbing: isScrubbing,
            hasOpenPanel: hasOpenPanel
        )
    }

    private func promptedSkipSegment(_ sp: ActivePlaybackState, state st: MainUiState) -> JellyfinMediaSegment? {
        guard sp.isJellyfinPlayback || sp.isPlexPlayback || (sp.isIptvVodPlayback && st.introDbEnabled),
              st.jellyfinSkipMode != .off,
              let prompt = skipPrompt else { return nil }
        return sp.activeMediaSegments.first(where: { seg in
            seg.id == prompt.segment && seg.startMs == prompt.startMs && seg.endMs == prompt.endMs
        })
    }

    @ViewBuilder
    func playbackPrompt(_ sp: ActivePlaybackState, state st: MainUiState) -> some View {
        let dark = theme.darkOverlayTheme
        if !showSideGuide && sp.errorMessage == nil && !sp.stallDetected {
            if showSubSyncBar && model.isMpvActiveOnPrimarySlot {
                edgeSubtitleSyncBar(state: st)
                    .environment(\.dialbirdTheme, dark)
                    .environment(\.colorScheme, .dark)
                    .padding(.horizontal, 18)
            } else if showsUpNext(sp) {
                ScrollView(.horizontal, showsIndicators: false) {
                    HStack(spacing: 12) {
                        Text(model.loc("vod_up_next_in", Int64(model.upNextCountdownSec > 0 ? model.upNextCountdownSec : Int(sp.upNextCountdownSec))))
                            .font(DialbirdTheme.font(14, weight: .bold))
                            .foregroundStyle(dark.overlayText)
                        Text(sp.nextEpisodeTitle)
                            .font(DialbirdTheme.font(13))
                            .foregroundStyle(dark.overlayTextMuted)
                            .lineLimit(1)
                            .frame(maxWidth: 240)
                        Button {
                            model.store.confirmUpNextNow()
                        } label: {
                            Text(model.loc("vod_play_now"))
                                .foregroundStyle(dark.onAccent)
                        }
                        .buttonStyle(.dialbirdPrimary)
                        .tint(dark.accent)
                        #if os(tvOS)
                        .focused($tvChromeFocus, equals: PlayerPromptFocus.upNext)
                        #endif
                        Button(model.loc("common_cancel")) {
                            model.store.cancelUpNextCountdown()
                        }
                        .buttonStyle(.bordered)
                        .foregroundStyle(dark.overlayText)
                        #if os(tvOS)
                        .focused($tvChromeFocus, equals: "up_next_cancel")
                        #endif
                    }
                    .padding(14)
                    .background(RoundedRectangle(cornerRadius: 14).fill(dark.overlayCard))
                    .overlay(RoundedRectangle(cornerRadius: 14).strokeBorder(dark.overlayBorder, lineWidth: 1))
                    .environment(\.dialbirdTheme, dark)
                    .environment(\.colorScheme, .dark)
                }
                .scrollBounceBehavior(.basedOnSize)
                .fixedSize(horizontal: false, vertical: true)
                .padding(.horizontal, 18)
            } else if let prompt = skipPrompt, let skipSeg = promptedSkipSegment(sp, state: st) {
                let skipTitle: String = {
                    switch skipSeg.type {
                    case .outro: return model.loc("player_skip_credits")
                    case .commercial: return model.loc("player_skip_commercial")
                    case .preview: return model.loc("apple_skip_preview")
                    case .recap: return model.loc("apple_skip_recap")
                    default: return model.loc("player_skip_intro")
                    }
                }()
                HStack {
                    Spacer()
                    Button {
                        guard let handle = model.playbackEngine.acquireSlot(slotId: 0) as? ApplePlayerSlotHandle,
                              ObjectIdentifier(handle) == prompt.slot,
                              handle.isCurrentGeneration(prompt.generation),
                              let raw = handle.currentPositionMs()?.int64Value,
                              model.currentState.singlePlayer.activeMediaSegments.contains(where: {
                                  $0.id == prompt.segment && $0.startMs == prompt.startMs && $0.endMs == prompt.endMs
                              }) else { return }
                        let now = model.store.playerTitlePosition(local: raw)
                        guard now >= prompt.startMs && now < prompt.endMs else { return }
                        skipPrompt = nil
                        if sp.isJellyfinPlayback {
                            model.skipActiveMediaSegment()
                        } else {
                            currentPosMs = prompt.endMs
                            model.store.seekToSinglePlayer(positionMs: prompt.endMs)
                        }
                    } label: {
                        DialbirdPill(title: skipTitle, isSelected: true, icon: "forward.end.fill")
                    }
                    .buttonStyle(.dialbirdPillFocus)
                    .environment(\.dialbirdTheme, dark)
                    .environment(\.colorScheme, .dark)
                    #if os(tvOS)
                    .focused($tvChromeFocus, equals: PlayerPromptFocus.skip)
                    .onMoveCommand(perform: summonControlsOnMove)
                    #endif
                }
                .padding(.horizontal, 24)
            }
        }
    }

    private func showsUpNext(_ sp: ActivePlaybackState) -> Bool {
        sp.upNextCountdownSec > 0 && !sp.nextEpisodeTitle.isEmpty
    }

    #if os(tvOS)
    private func promptFocusTarget(_ sp: ActivePlaybackState, state st: MainUiState) -> String? {
        if showSubSyncBar, panel == nil, !showSideGuide, !diagnosticsVisible,
           sp.errorMessage == nil, !sp.stallDetected, model.isMpvActiveOnPrimarySlot {
            return PlayerPromptFocus.subSync
        }
        return PlayerPromptFocus.target(
            showControls: showControls,
            hasOpenPanel: hasOpenPanel,
            showsRecovery: sp.errorMessage != nil || sp.stallDetected,
            showsUpNext: showsUpNext(sp),
            showsSkip: promptedSkipSegment(sp, state: st) != nil
        )
    }

    private var summonControlsOnMove: ((MoveCommandDirection) -> Void)? {
        guard !showControls else { return nil }
        return { _ in
            withAnimation(.easeInOut(duration: 0.2)) {
                showControls = true
            }
        }
    }

    private func movePromptFocus(to target: String?) {
        tvPromptFocusTask?.cancel()
        tvPromptFocusTask = nil
        guard let target else { return }
        tvPromptFocusTask = Task { @MainActor in
            try? await Task.sleep(nanoseconds: 50_000_000)
            guard !Task.isCancelled else { return }
            tvChromeFocus = target
        }
    }
    #endif

    func scheduleOsdAutoHide(for sp: ActivePlaybackState) {
        osdAutoHideTask?.cancel()
        osdAutoHideTask = nil
        guard canAutoHideControls(for: sp) else { return }
        osdAutoHideTask = Task { @MainActor in
            try? await Task.sleep(nanoseconds: 5_000_000_000)
            guard !Task.isCancelled else { return }
            guard canAutoHideControls(for: model.currentState.singlePlayer) else { return }
            withAnimation(.easeOut(duration: 0.25)) {
                showControls = false
            }
        }
    }

    func commitScrub() {
        let rawTarget = Int64(scrubPosMs)
        let target: Int64
        if isLiveSeekWindow && totalDurMs > minScrubPosMs {
            target = min(totalDurMs, max(minScrubPosMs, rawTarget))
        } else {
            target = max(0, totalDurMs > 0 ? min(rawTarget, totalDurMs) : rawTarget)
        }
        isScrubbing = false
        currentPosMs = target
        scrubPosMs = Double(target)
        model.store.seekToSinglePlayer(positionMs: target)
        scheduleOsdAutoHide(for: model.currentState.singlePlayer)
    }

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
        let label: String
        switch seg.type {
        case .intro: label = model.loc("player_auto_skipped_intro")
        case .outro: label = model.loc("player_auto_skipped_outro")
        case .commercial: label = model.loc("recordings_ad_skipped")
        default: label = model.loc("apple_segment_skipped")
        }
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

    nonisolated static func sampledTitlePosition(
        localMs: Int64?, toTitle: (Int64) -> Int64
    ) -> Int64? {
        guard let localMs, localMs >= 0 else { return nil }
        return toTitle(localMs)
    }

    private func startPositionPolling() {
        pollTask?.cancel()
        pollTask = Task { @MainActor in
            while !Task.isCancelled {
                if model.playbackEngine.hasSlot(slotId: 0) {
                    let handle = model.playbackEngine.acquireSlot(slotId: 0)
                    let rawDur = handle.durationMs()?.int64Value ?? 0
                    let titlePosition = Self.sampledTitlePosition(localMs: handle.currentPositionMs()?.int64Value) {
                        model.store.playerTitlePosition(local: $0)
                    }
                    let dur = model.store.playerTitleDuration(local: rawDur)
                    let st = model.currentState
                    let sp = st.singlePlayer
                    var prompt: SkipPrompt?
                    if let pos = titlePosition, !isScrubbing, st.jellyfinSkipMode != .off,
                       let slot = handle as? ApplePlayerSlotHandle,
                       let segment = sp.activeMediaSegments.first(where: {
                           $0.type.isSkippable &&
                           pos >= $0.startMs && pos < $0.endMs
                       }) {
                        prompt = SkipPrompt(slot: ObjectIdentifier(slot), generation: slot.currentOpenGeneration(),
                                            segment: segment.id, startMs: segment.startMs, endMs: segment.endMs)
                    }
                    if skipPrompt != prompt { skipPrompt = prompt }
                    if showSubSyncBar && !model.isMpvActiveOnPrimarySlot { showSubSyncBar = false }
                    if showControls || isScrubbing {
                        if sp.isLiveStream {
                            let nativeRange = handle.seekableRangeMs() ?? model.playerSlice.liveSeekableRangeMs
                            let confirmedPos = handle.confirmedPositionMs()?.int64Value ?? model.playerSlice.confirmedPositionMs
                            let pendingPos = handle.pendingSeekPositionMs()?.int64Value ?? model.playerSlice.pendingSeekPositionMs
                            let bounds = LiveTimelineBounds.resolve(
                                isLive: true,
                                liveRange: nativeRange,
                                confirmedPosMs: confirmedPos,
                                pendingSeekMs: pendingPos,
                                fallbackPositionMs: handle.currentPositionMs()?.int64Value ?? currentPosMs,
                                fallbackDurationMs: rawDur
                            )
                            if isLiveSeekWindow != bounds.isLiveWindow { isLiveSeekWindow = bounds.isLiveWindow }
                            if minScrubPosMs != bounds.minMs { minScrubPosMs = bounds.minMs }
                            if totalDurMs != bounds.maxMs { totalDurMs = bounds.maxMs }
                            if !isScrubbing && currentPosMs != bounds.currentMs {
                                currentPosMs = bounds.currentMs
                                scrubPosMs = Double(bounds.currentMs)
                            }
                            if sp.isSeekable {
                                let behind = bounds.isLiveWindow ? bounds.behindLiveMs : handle.liveBehindOffsetMs()
                                let crossed = (liveBehindMs > 5_000) != (behind > 5_000)
                                if crossed || abs(liveBehindMs - behind) >= 2_000 {
                                    liveBehindMs = behind
                                }
                            } else if liveBehindMs != 0 {
                                liveBehindMs = 0
                            }
                        } else {
                            if isLiveSeekWindow { isLiveSeekWindow = false }
                            if minScrubPosMs != 0 { minScrubPosMs = 0 }
                            if totalDurMs != dur { totalDurMs = dur }
                            if let pos = titlePosition, !isScrubbing, currentPosMs != pos {
                                currentPosMs = pos
                                scrubPosMs = Double(max(0, dur > 0 ? min(pos, dur) : pos))
                            }
                            if liveBehindMs != 0 { liveBehindMs = 0 }
                        }
                    }
                    if let pos = titlePosition, st.jellyfinSkipMode == .autoSkip, !isScrubbing {
                        if sp.isJellyfinPlayback || sp.isPlexPlayback,
                           let skipped = model.evaluateJellyfinAutoSkipAtPosition(positionMs: pos) {
                            currentPosMs = skipped.endMs
                            triggerAutoSkipBanner(for: skipped)
                        } else if sp.isIptvVodPlayback && st.introDbEnabled,
                                  let seg = sp.activeMediaSegments.first(where: {
                                      $0.type.isSkippable &&
                                      pos >= $0.startMs && pos < $0.endMs &&
                                      !autoSkippedLocalIds.contains($0.id)
                                  }) {
                            autoSkippedLocalIds.insert(seg.id)
                            currentPosMs = seg.endMs
                            model.store.seekToSinglePlayer(positionMs: seg.endMs)
                            triggerAutoSkipBanner(for: seg)
                        }
                    }
                } else if skipPrompt != nil {
                    skipPrompt = nil
                }
                // A-BUG-2 #3: Format telemetry updates reactively via `.dialbirdFormatTelemetryDidChange` (removed redundant 500ms poll).
                try? await Task.sleep(nanoseconds: 500_000_000)
            }
        }
    }
}
