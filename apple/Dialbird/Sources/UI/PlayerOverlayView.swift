import SwiftUI
import UIKit
import AVKit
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

struct PlayerOverlayView: View {
    @Environment(AppModel.self) private var model
    @Environment(\.dialbirdTheme) private var theme

    @State private var showControls = true
    @State private var showSideGuide = false
    @State private var sideGuideClose = PlayerSideGuideCloseAction()
    @State private var showTracksSheet = false
    @State private var showUserAgentPicker = false
    @State private var pendingDefaultAgent: String?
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
    @State private var cachedActiveChannel: ChannelEntity?
    @State private var cachedActiveChannelId: String = ""
    @State private var cachedActiveChannelCatalogRev: Int64 = -1
    @State private var gestureHudText: String?
    @State private var gestureHudTask: Task<Void, Never>?
    @State private var osdAutoHideTask: Task<Void, Never>?
    @State private var dragStartBrightness: CGFloat?
    private struct SkipPrompt: Equatable {
        let slot: ObjectIdentifier
        let generation: UInt64
        let segment: String
        let startMs: Int64
        let endMs: Int64
    }
    @State private var skipPrompt: SkipPrompt?
    @State private var dragStartVolume: Float?
    #if os(tvOS)
    @FocusState private var tvTimelineFocused: Bool
    @FocusState private var tvChromeFocus: String?
    @State private var lastTvChromeFocusBeforePanel: String?
    @State private var tvScrubCommitTask: Task<Void, Never>?
    @State private var tvPromptFocusTask: Task<Void, Never>?
    #endif
    @State private var liveBehindMs: Int64 = 0

    var body: some View {
        let st = model.uiState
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
            // The recovery panel must hold the only focusable views, so it replaces this trigger.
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

            // Subtitle / Closed Captions Overlay (suppressed when libmpv renders subtitles natively)
            if !isMpvNativeSubtitles && !activeCues.isEmpty {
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
                    .environment(\.dialbirdTheme, dark)
                    .environment(\.colorScheme, .dark)
            } else if sp.stallDetected {
                // M252: Surface the shared 14s stall recovery panel instead of spinning indefinitely.
                errorRecoveryOverlay(sp, state: st, message: model.loc("player_stall_prompt"))
                    .environment(\.dialbirdTheme, dark)
                    .environment(\.colorScheme, .dark)
            } else if sp.isBuffering {
                ProgressView(model.loc("player_buffering_stream"))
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
                    // M261: Reset the 5s auto-hide timer whenever Siri Remote focus moves between OSD controls.
                    .onChange(of: tvChromeFocus) { _, newValue in
                        if let newValue, newValue != PlayerPromptFocus.surface && !hasOpenPanel {
                            lastTvChromeFocusBeforePanel = newValue
                        }
                        scheduleOsdAutoHide(for: model.uiState.singlePlayer)
                    }
                    #endif
            }

            // Plex-style auto-fading stream-lock format badge pop-up (gated by showFormatBadges)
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

            // Non-obscuring edge subtitle sync bar
            if showSubSyncBar && model.isMpvActiveOnPrimarySlot {
                VStack {
                    Spacer()
                    HStack {
                        Spacer()
                        edgeSubtitleSyncBar(state: st)
                            .environment(\.dialbirdTheme, dark)
                            .environment(\.colorScheme, .dark)
                            .padding(.horizontal, 18)
                            .padding(.bottom, showControls ? 136 : 24)
                    }
                }
                .transition(.move(edge: .bottom).combined(with: .opacity))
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

            if st.showCornerClock && !showControls && !showSideGuide {
                let tz = DialbirdTimeFormatter.resolvedTimeZone(
                    useDeviceLocal: st.useDeviceLocalTimezone,
                    manualId: st.manualTimezoneId
                )
                TimelineView(.periodic(from: .now, by: 30)) { context in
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

            if st.showStatsForNerds, let snap = model.store.captureCurrentDiagnostics(slotIndex: 0) {
                VStack {
                    HStack {
                        statsOverlay(snap, state: st, sp: sp)
                            .environment(\.dialbirdTheme, dark)
                            .environment(\.colorScheme, .dark)
                        Spacer()
                    }
                    Spacer()
                }
                .padding(20)
            }

            if let prompt = skipPrompt, let skipSeg = promptedSkipSegment(sp, state: st) {
                let skipTitle: String = {
                    switch skipSeg.type {
                    case .outro: return model.loc("player_skip_credits")
                    case .commercial: return model.loc("player_skip_commercial")
                    case .preview: return model.loc("apple_skip_preview")
                    case .recap: return model.loc("apple_skip_recap")
                    default: return model.loc("player_skip_intro")
                    }
                }()
                VStack {
                    Spacer()
                    HStack {
                        Spacer()
                        Button {
                            guard let handle = model.playbackEngine.acquireSlot(slotId: 0) as? ApplePlayerSlotHandle,
                                  ObjectIdentifier(handle) == prompt.slot,
                                  handle.isCurrentGeneration(prompt.generation),
                                  let raw = handle.currentPositionMs()?.int64Value,
                                  model.uiState.singlePlayer.activeMediaSegments.contains(where: {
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
                            DialbirdPill(
                                title: skipTitle,
                                isSelected: true,
                                icon: "forward.end.fill"
                            )
                        }
                        .buttonStyle(.dialbirdPillFocus)
                        .environment(\.dialbirdTheme, dark)
                        .environment(\.colorScheme, .dark)
                        #if os(tvOS)
                        .focused($tvChromeFocus, equals: PlayerPromptFocus.skip)
                        // This pill takes focus from the surface trigger, so it must summon the controls too.
                        .onMoveCommand(perform: summonControlsOnMove)
                        #endif
                    }
                    .padding(.horizontal, 24)
                    .padding(.bottom, showControls ? 116 : 36)
                }
            }

            if showsUpNext(sp) {
                VStack {
                    Spacer()
                    HStack(spacing: 12) {
                        Text(model.loc("vod_up_next_in", Int64(sp.upNextCountdownSec)))
                            .font(DialbirdTheme.font(14, weight: .bold))
                            .foregroundStyle(dark.overlayText)
                        Text(sp.nextEpisodeTitle)
                            .font(DialbirdTheme.font(13))
                            .foregroundStyle(dark.overlayTextMuted)
                        Button {
                            model.store.confirmUpNextNow()
                        } label: {
                            Text(model.loc("vod_play_now"))
                                .foregroundStyle(dark.onAccent)
                        }
                        .buttonStyle(.borderedProminent)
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
            refreshActiveChannelCache(for: model.uiState.singlePlayer, state: model.uiState)
        }
        .onChange(of: st.catalogRevision) { _, _ in
            refreshActiveChannelCache(for: model.uiState.singlePlayer, state: model.uiState)
        }
        .onChange(of: sp.title) { _, _ in
            autoSkipBannerTask?.cancel()
            autoSkippedBannerText = nil
            autoSkippedUndoPosMs = nil
            autoSkippedLocalIds.removeAll()
        }
        .onChange(of: showControls) { _, visible in
            if visible {
                scheduleOsdAutoHide(for: model.uiState.singlePlayer)
            } else {
                osdAutoHideTask?.cancel()
                osdAutoHideTask = nil
            }
        }
        .onChange(of: PlayerControlsAutoHide.triggers(isPaused: sp.isPaused, errorMessage: sp.errorMessage)) { _, _ in
            scheduleOsdAutoHide(for: model.uiState.singlePlayer)
        }
        .onChange(of: isScrubbing) { _, _ in
            scheduleOsdAutoHide(for: model.uiState.singlePlayer)
        }
        .onChange(of: showSideGuide) { _, _ in
            scheduleOsdAutoHide(for: model.uiState.singlePlayer)
        }
        .onChange(of: showTracksSheet) { _, _ in
            scheduleOsdAutoHide(for: model.uiState.singlePlayer)
        }
        .onChange(of: [showUserAgentPicker, showManualCatchupSheet, showVariantsSheet, showEpisodesSheet, showChaptersSheet]) { _, _ in
            scheduleOsdAutoHide(for: model.uiState.singlePlayer)
        }
        .onChange(of: showSubSyncBar) { _, _ in
            scheduleOsdAutoHide(for: model.uiState.singlePlayer)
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
            osdAutoHideTask?.cancel()
            TrickplaySpriteCache.shared.clear()
        }
        #if os(tvOS)
        .onChange(of: promptFocusTarget(sp, state: st)) { _, target in
            movePromptFocus(to: target)
        }
        .onChange(of: hasOpenPanel) { wasOpen, isOpen in
            if wasOpen && !isOpen && showControls && st.singlePlayer.errorMessage == nil && !st.singlePlayer.stallDetected {
                if let restore = lastTvChromeFocusBeforePanel {
                    movePromptFocus(to: restore)
                }
            }
        }
        .onPlayPauseCommand {
            model.store.togglePauseSinglePlayer()
            scheduleOsdAutoHide(for: model.uiState.singlePlayer)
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

    @ViewBuilder
    private func controlsChrome(_ sp: ActivePlaybackState, state st: MainUiState) -> some View {
        let dark = theme.darkOverlayTheme
        VStack(spacing: 0) {
            // Top Bar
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
                    ScrollView(.horizontal, showsIndicators: false) {
                        HStack(spacing: 8) {
                            topBarTrailing(sp, state: st, dark: dark)
                        }
                    }
                }
            }
            .padding(18)
            .background(dark.overlayCard)

            Spacer()

            // Bottom Bar
            VStack(spacing: 12) {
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
                        isPlex: sp.isPlexPlayback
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
                                    if editing { isScrubbing = true } else { commitScrub() }
                                }
                            )
                            .accessibilityLabel(model.loc("a11y_playback_timeline_slider"))
                            .accessibilityValue(DialbirdTimeFormatter.formatDuration(ms: isScrubbing ? Int64(scrubPosMs) : currentPosMs))
                            .tint(theme.darkOverlayTheme.accent)
                            #else
                            // M239: Focusable tvOS scrub bar enabling fast timeline seeking and Jellyfin/Plex trickplay previews.
                            let displayedMs = isScrubbing ? scrubPosMs : Double(currentPosMs)
                            let fraction = max(0.0, min(1.0, displayedMs / max(1.0, Double(totalDurMs))))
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
                                        .offset(x: max(0, min(geo.size.width - (tvTimelineFocused ? 18 : 12), geo.size.width * CGFloat(fraction) - (tvTimelineFocused ? 9 : 6))))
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
                                case .left: nudgeScrub(-15_000)
                                case .right: nudgeScrub(15_000)
                                default: break
                                }
                            }
                            .accessibilityElement()
                            .accessibilityLabel(model.loc("a11y_playback_timeline_slider"))
                            .accessibilityValue(DialbirdTimeFormatter.formatDuration(ms: Int64(displayedMs)))
                            .accessibilityAdjustableAction { direction in
                                switch direction {
                                case .increment: nudgeScrub(15_000)
                                case .decrement: nudgeScrub(-15_000)
                                @unknown default: break
                                }
                            }
                            .onPlayPauseCommand {
                                if isScrubbing {
                                    commitScrub()
                                } else {
                                    model.store.togglePauseSinglePlayer()
                                    scheduleOsdAutoHide(for: sp)
                                }
                            }
                            .onChange(of: tvTimelineFocused) { _, focused in
                                if !focused && isScrubbing {
                                    commitScrub()
                                } else {
                                    scheduleOsdAutoHide(for: model.uiState.singlePlayer)
                                }
                            }
                            .onDisappear {
                                tvScrubCommitTask?.cancel()
                                tvScrubCommitTask = nil
                                isScrubbing = false
                                scrubPosMs = Double(currentPosMs)
                            }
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

                            // M254: Expose live timeshift seek & Jump-to-Live when the live stream is seekable.
                            if sp.isSeekable {
                                Button {
                                    scheduleOsdAutoHide(for: sp)
                                    model.store.seekRelativeSinglePlayer(deltaMs: -15_000)
                                } label: {
                                    DialbirdPill(title: "-15s", icon: "gobackward.15")
                                }.buttonStyle(.dialbirdPillFocus)
                                #if os(tvOS)
                                .focused($tvChromeFocus, equals: "live_back_15")
                                #endif

                                Button {
                                    scheduleOsdAutoHide(for: sp)
                                    model.store.seekRelativeSinglePlayer(deltaMs: 15_000)
                                } label: {
                                    DialbirdPill(title: "+15s", icon: "goforward.15")
                                }.buttonStyle(.dialbirdPillFocus)
                                #if os(tvOS)
                                .focused($tvChromeFocus, equals: "live_fwd_15")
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
                            #endif

                            Button {
                                scheduleOsdAutoHide(for: sp)
                                model.store.seekRelativeSinglePlayer(deltaMs: 30_000)
                            } label: {
                                DialbirdPill(title: "+30s", icon: "goforward.30")
                            }.buttonStyle(.dialbirdPillFocus)
                            #if os(tvOS)
                            .focused($tvChromeFocus, equals: "vod_fwd_30")
                            #endif
                        }

                        // M15: Hide manual catch-up pill when parental Lock replays is active.
                        if !(st.effectiveParentRules.restricted && st.effectiveParentRules.lockReplays),
                           let activeCh = activeChannel(for: sp, state: st),
                           (sp.isLiveStream || sp.isCatchupPlayback),
                           (activeCh.hasCatchup || sp.canStartOverCurrentProgram) {
                            Button {
                                showManualCatchupSheet = true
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
                            let aspectLabel: String = {
                                switch sp.aspectMode {
                                case .fill: return model.loc("player_aspect_fill")
                                case .ratio169: return model.loc("player_aspect_16_9")
                                case .ratio43: return model.loc("player_aspect_4_3")
                                default: return model.loc("player_aspect_fit")
                                }
                            }()
                            DialbirdPill(title: model.loc("player_aspect_pill", aspectLabel), icon: "aspectratio")
                        }.buttonStyle(.dialbirdPillFocus)
                        #if os(tvOS)
                        .focused($tvChromeFocus, equals: "aspect")
                        #endif

                        Button {
                            model.store.refreshTrackOptions(slotIndex: 0)
                            showTracksSheet = true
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
                                        title: feed.badge.isEmpty ? "Feed \(idx + 1)" : feed.badge,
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
                                showVariantsSheet = true
                            } label: {
                                DialbirdPill(
                                    title: model.loc("player_stream_variants"),
                                    icon: "arrow.triangle.branch"
                                )
                            }.buttonStyle(.dialbirdPillFocus)
                            #if os(tvOS)
                            .focused($tvChromeFocus, equals: "variants")
                            #endif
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
                            }.buttonStyle(.dialbirdPillFocus)
                            #if os(tvOS)
                            .focused($tvChromeFocus, equals: "episodes")
                            #endif
                        }

                        if !sp.jellyfinChapters.isEmpty {
                            Button {
                                showChaptersSheet = true
                            } label: {
                                DialbirdPill(
                                    title: model.loc("player_chapters"),
                                    icon: "bookmark"
                                )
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
                    .padding(.horizontal, 6)
                    .padding(.vertical, 6)
                }
            }
            .padding(18)
            .background(dark.overlayCard)
        }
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
        let offersUserAgentOverride = PlayerUserAgentRecovery.isOffered(
            hint: hint,
            httpCode: httpCode,
            isMutationRestricted: st.isMutationRestricted
        )

        let dark = theme.darkOverlayTheme
        VStack(alignment: .leading, spacing: 12) {
            Text(message)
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

            ScrollView(.horizontal, showsIndicators: false) {
                HStack(spacing: 10) {
                    Button {
                        model.store.retryCurrentStream(forceSoftwareDecoder: false, resumePlayback: true)
                    } label: {
                        Text(model.loc("common_retry"))
                            .foregroundStyle(dark.onAccent)
                    }
                    .buttonStyle(.borderedProminent)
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
                            showUserAgentPicker = true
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
                                .tint(currentGain == pct ? theme.darkOverlayTheme.accent : theme.pillIdle)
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
                    .tint(theme.darkOverlayTheme.accent)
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

                if model.isMpvActiveOnPrimarySlot || activeEngine.caseInsensitiveCompare("libmpv") == .orderedSame {
                    let pic = st.pictureAdjustments
                    Section(model.loc("player_picture_adjustments_title")) {
                        Toggle(model.loc("player_picture_compare_original"), isOn: Binding(
                            get: { st.pictureCompareOriginal },
                            set: { model.store.setPictureCompareOriginal(compare: $0) }
                        ))
                        pictureIntControl(
                            title: model.loc("player_picture_contrast"),
                            value: Int(pic.contrast),
                            onChange: { model.store.setPictureAdjustments(adjustments: pic.doCopy(contrast: Int32($0), brightness: pic.brightness, saturation: pic.saturation, gamma: pic.gamma, hue: pic.hue, sharpen: pic.sharpen)) }
                        )
                        pictureIntControl(
                            title: model.loc("player_picture_brightness"),
                            value: Int(pic.brightness),
                            onChange: { model.store.setPictureAdjustments(adjustments: pic.doCopy(contrast: pic.contrast, brightness: Int32($0), saturation: pic.saturation, gamma: pic.gamma, hue: pic.hue, sharpen: pic.sharpen)) }
                        )
                        pictureIntControl(
                            title: model.loc("player_picture_saturation"),
                            value: Int(pic.saturation),
                            onChange: { model.store.setPictureAdjustments(adjustments: pic.doCopy(contrast: pic.contrast, brightness: pic.brightness, saturation: Int32($0), gamma: pic.gamma, hue: pic.hue, sharpen: pic.sharpen)) }
                        )
                        pictureIntControl(
                            title: model.loc("player_picture_gamma"),
                            value: Int(pic.gamma),
                            onChange: { model.store.setPictureAdjustments(adjustments: pic.doCopy(contrast: pic.contrast, brightness: pic.brightness, saturation: pic.saturation, gamma: Int32($0), hue: pic.hue, sharpen: pic.sharpen)) }
                        )
                        pictureIntControl(
                            title: model.loc("player_picture_hue"),
                            value: Int(pic.hue),
                            onChange: { model.store.setPictureAdjustments(adjustments: pic.doCopy(contrast: pic.contrast, brightness: pic.brightness, saturation: pic.saturation, gamma: pic.gamma, hue: Int32($0), sharpen: pic.sharpen)) }
                        )
                        pictureSharpenControl(
                            title: model.loc("player_picture_sharpen"),
                            value: Double(pic.sharpen),
                            onChange: { model.store.setPictureAdjustments(adjustments: pic.doCopy(contrast: pic.contrast, brightness: pic.brightness, saturation: pic.saturation, gamma: pic.gamma, hue: pic.hue, sharpen: Float($0))) }
                        )
                        Button(model.loc("common_reset")) {
                            model.store.resetPictureAdjustments()
                        }
                        .buttonStyle(.bordered)
                    }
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
                    let plexTarget = model.store.activeTarget as? ActivePlaybackTargetPlexItemTarget
                    let currentPlexMode = plexTarget?.plan.playbackMode ?? st.plex.preferredPlaybackMode
                    Section(model.loc("settings_plex_av_title")) {
                        if plexTarget?.plan.isOffline != true {
                            Picker(model.loc("settings_plex_play_mode_title"), selection: Binding(
                                get: { currentPlexMode },
                                set: { newMode in
                                    model.setPlexPreferredPlaybackMode(newMode)
                                    if plexTarget != nil {
                                        showTracksSheet = false
                                        // P20-09: Keep playback position, tracks, and selected part across mode switches.
                                        model.store.changeActivePlexPlaybackMode(mode: newMode)
                                    }
                                }
                            )) {
                                Text(model.loc("plex_mode_auto")).tag(PlexPlaybackMode.auto)
                                Text(model.loc("plex_mode_direct_play")).tag(PlexPlaybackMode.forceDirectPlay)
                                Text(model.loc("plex_mode_direct_stream")).tag(PlexPlaybackMode.forceDirectStream)
                                Text(model.loc("plex_mode_transcode")).tag(PlexPlaybackMode.controlledTranscode)
                            }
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
                                        .tint(st.pgsHdrBrightnessPercent == Int32(pct) ? theme.darkOverlayTheme.accent : theme.pillIdle)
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
                               let plexTarget = model.store.activeTarget as? ActivePlaybackTargetPlexItemTarget,
                               let part = activePlexPart(for: plexTarget) {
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
                           let plexTarget = model.store.activeTarget as? ActivePlaybackTargetPlexItemTarget,
                           let part = activePlexPart(for: plexTarget) {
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
                               let plexTarget = model.store.activeTarget as? ActivePlaybackTargetPlexItemTarget,
                               let part = activePlexPart(for: plexTarget) {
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

                    if model.isMpvActiveOnPrimarySlot {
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
                    } else {
                        Text(model.loc("apple_subtitle_timing_mpv"))
                            .foregroundStyle(.secondary)
                    }
                }

                if sp.isJellyfinPlayback || sp.isPlexPlayback || (sp.isIptvVodPlayback && st.introDbEnabled) {
                    Section(model.loc("player_skip_mode_label")) {
                        Picker(model.loc("player_skip_mode_label"), selection: Binding(
                            get: { st.jellyfinSkipMode },
                            set: { model.setJellyfinSkipSegmentMode($0) }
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
        let targetClock = DialbirdTimeFormatter.formatClockTime(epochSec: targetEpochSec, use24Hour: st.use24HourTime, timeZone: tz, locale: model.activeLocale)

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
                                .tint(theme.darkOverlayTheme.accent)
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

    private func refreshActiveChannelCache(for sp: ActivePlaybackState, state st: MainUiState) {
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
        cachedActiveChannel = st.allEnabledChannels.first { $0.channelId == id }
            ?? st.visibleChannels.first { $0.channelId == id }
        cachedActiveChannelId = id
        cachedActiveChannelCatalogRev = st.catalogRevision
    }

    private func activeChannel(for sp: ActivePlaybackState, state st: MainUiState) -> ChannelEntity? {
        guard !sp.activeChannelId.isEmpty else { return nil }
        if cachedActiveChannelId == sp.activeChannelId && cachedActiveChannelCatalogRev == st.catalogRevision {
            return cachedActiveChannel
        }
        return st.allEnabledChannels.first { $0.channelId == sp.activeChannelId }
            ?? st.visibleChannels.first { $0.channelId == sp.activeChannelId }
    }

    @ViewBuilder
    private func userAgentRecoverySheet(state st: MainUiState) -> some View {
        NavigationStack {
            List {
                ForEach(UserAgentPresets.shared.PRESETS, id: \.id) { preset in
                    Button {
                        pendingDefaultAgent = preset.userAgent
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
            .navigationTitle(model.loc("settings_default_ua_label"))
            .alert(model.loc("settings_default_ua_label"), isPresented: Binding(
                get: { pendingDefaultAgent != nil }, set: { if !$0 { pendingDefaultAgent = nil } }
            ), presenting: pendingDefaultAgent) { agent in
                Button(model.loc("common_confirm")) {
                    showUserAgentPicker = false
                    guard !model.uiState.isMutationRestricted else {
                        model.store.showToast(msg: model.loc("parental_access_required"), action: nil)
                        return
                    }
                    model.store.setDefaultUserAgent(ua: agent)
                    model.store.retryCurrentStream(forceSoftwareDecoder: false, resumePlayback: true)
                }
                Button(model.loc("common_cancel"), role: .cancel) {}
            } message: { agent in Text(agent) }
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button(model.loc("common_close")) { showUserAgentPicker = false }
                }
            }
        }
    }

    private func activePlexPart(for plexTarget: ActivePlaybackTargetPlexItemTarget) -> PlexMediaPart? {
        let preferredPartId = plexTarget.plan.activePartId?.int64Value
            ?? model.selectedPlexPartId(ratingKey: plexTarget.item.ratingKey)
        let allParts = plexTarget.item.media.flatMap { $0.parts }
        if let preferredPartId, let matched = allParts.first(where: { $0.id == preferredPartId }) {
            return matched
        }
        return plexTarget.item.primaryPart
    }

    @ViewBuilder
    private func topBarLeading(_ sp: ActivePlaybackState, state st: MainUiState, dark: DialbirdTheme) -> some View {
        Button {
            if st.canReturnToMultiView {
                model.store.returnToMultiView()
            } else {
                model.store.closeSinglePlayer(resumeGuidePreview: true)
            }
        } label: {
            Image(systemName: "chevron.left.circle.fill")
                .font(.system(size: 26))
                .foregroundStyle(dark.overlayText)
        }
        .accessibilityLabel(model.loc("common_back"))
        .buttonStyle(.dialbirdFocus(cornerRadius: 16))
        #if os(tvOS)
        .focused($tvChromeFocus, equals: "back")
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
        }
    }

    @ViewBuilder
    private func topBarTrailing(_ sp: ActivePlaybackState, state st: MainUiState, dark: DialbirdTheme) -> some View {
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
        if st.supportsHandheldPip && model.playbackEngine.canStartPictureInPicture(slotId: 0) {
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
                .frame(width: 32, height: 32)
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

    private func matchingPlexStream(track: MediaTrackOption, streams: [PlexMediaStream]) -> PlexMediaStream? {
        guard !streams.isEmpty else { return nil }
        if let extId = track.externalStreamId?.int64Value,
           let direct = streams.first(where: { $0.id == extId }) {
            return direct
        }

        let trackLang = track.language.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
        let trackTitle = (track.rawLabel.isEmpty ? track.label : track.rawLabel)
            .trimmingCharacters(in: .whitespacesAndNewlines)
            .lowercased()
        let trackLabelLower = track.label.lowercased()
        let trackMimeLower = track.mimeType.lowercased()
        let trackStreamIdx = track.streamIndex?.int32Value
        let trackPosIdx = Int(track.trackIndex)

        var bestStream: PlexMediaStream?
        var bestScore = Int.min

        for (idx, stream) in streams.enumerated() {
            var score = 0

            if let trackStreamIdx, let streamIdx = stream.index?.int32Value {
                score += (trackStreamIdx == streamIdx) ? 55 : -10
            }

            let sCode = stream.languageCode.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
            let sTag = stream.languageTag.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
            let sLang = stream.language.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
            if !trackLang.isEmpty {
                let langMatches =
                    (!sCode.isEmpty && (sCode == trackLang || sCode.hasPrefix(trackLang) || trackLang.hasPrefix(sCode))) ||
                    (!sTag.isEmpty && (sTag == trackLang || sTag.hasPrefix(trackLang) || trackLang.hasPrefix(sTag))) ||
                    (!sLang.isEmpty && (sLang == trackLang || sLang.hasPrefix(trackLang) || trackLang.hasPrefix(sLang)))
                if langMatches {
                    score += 30
                } else if !sCode.isEmpty || !sTag.isEmpty || !sLang.isEmpty {
                    score -= 25
                }
            }

            let codecLower = stream.codec.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
            if !codecLower.isEmpty {
                let codecMatches = trackMimeLower.contains(codecLower)
                    || trackLabelLower.contains(codecLower)
                    || trackTitle.contains(codecLower)
                    || (codecLower == "eac3" && (trackMimeLower.contains("ec-3") || trackLabelLower.contains("dd+") || trackLabelLower.contains("e-ac-3")))
                    || (codecLower == "ac3" && (trackMimeLower.contains("ac-3") || trackLabelLower.contains("dolby digital")))
                    || (codecLower.contains("dts") && trackLabelLower.contains("dts"))
                    || (codecLower.contains("truehd") && (trackLabelLower.contains("truehd") || trackLabelLower.contains("atmos")))
                    || (codecLower.contains("pgs") && trackLabelLower.contains("pgs"))
                    || ((codecLower == "ass" || codecLower == "ssa") && (trackLabelLower.contains("ass") || trackLabelLower.contains("ssa")))
                    || ((codecLower == "srt" || codecLower == "subrip") && (trackMimeLower.contains("subrip") || trackLabelLower.contains("srt")))
                if codecMatches {
                    score += 24
                }
            }

            if stream.isAudio && track.channelCount > 0 && stream.channels > 0 {
                score += (track.channelCount == stream.channels) ? 20 : -15
            }

            if stream.isSubtitle {
                score += (track.isForced == stream.forced) ? 18 : -18
                score += (track.isHearingImpaired == stream.hearingImpaired) ? 14 : -14
            }

            let sTitle = stream.title.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
            let sDisplay = stream.displayTitle.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
            let sExtended = stream.extendedDisplayTitle.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
            if !trackTitle.isEmpty {
                if (!sTitle.isEmpty && (sTitle == trackTitle || trackTitle.contains(sTitle) || sTitle.contains(trackTitle))) ||
                   (!sDisplay.isEmpty && (sDisplay == trackTitle || trackTitle.contains(sDisplay) || sDisplay.contains(trackTitle))) ||
                   (!sExtended.isEmpty && (sExtended == trackTitle || trackTitle.contains(sExtended) || sExtended.contains(trackTitle))) {
                    score += 20
                }
            }

            if idx == trackPosIdx {
                score += 5
            }

            if score > bestScore {
                bestScore = score
                bestStream = stream
            }
        }

        if let bestStream, bestScore > 0 {
            return bestStream
        }
        return nil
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

        let engineBadge = sp.activeEngineBackend.isEmpty
            ? (model.playbackEngine.slotState(slotId: 0)?.activeEngineBackend ?? "")
            : sp.activeEngineBackend

        VStack(alignment: .leading, spacing: 4) {
            Text(model.loc("player_stats_header"))
                .font(DialbirdTheme.font(12, weight: .bold))
            if !engineBadge.isEmpty {
                Text(engineBadge)
                    .font(DialbirdTheme.font(11, weight: .semibold))
                    .foregroundStyle(theme.darkOverlayTheme.accentText)
            }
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
                    .foregroundStyle(theme.darkOverlayTheme.liveGreen)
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
    private func edgeSubtitleSyncBar(state st: MainUiState) -> some View {
        let curOffset = st.captionStyle.offsetMs
        ViewThatFits(in: .horizontal) {
            HStack(spacing: 8) {
                subSyncHeader
                subSyncStepButtons(curOffset: curOffset)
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
                ScrollView(.horizontal, showsIndicators: false) {
                    HStack(spacing: 8) {
                        Button("-250ms") {
                            model.store.setVodCaptionOffsetMs(offsetMs: curOffset - 250)
                        }
                        .buttonStyle(.bordered)
                        Button("-50ms") {
                            model.store.setVodCaptionOffsetMs(offsetMs: curOffset - 50)
                        }
                        .buttonStyle(.bordered)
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

    @ViewBuilder
    private func subSyncStepButtons(curOffset: Int64) -> some View {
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
            .foregroundStyle(theme.darkOverlayTheme.accentText)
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
        .buttonStyle(.borderedProminent)
        .tint(theme.darkOverlayTheme.accent)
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
                            Text(ch.name.isEmpty ? model.loc("player_chapter_number", Int64(ch.index + 1)) : ch.name)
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

    private var hasOpenPanel: Bool {
        showSideGuide || showTracksSheet || showUserAgentPicker || showManualCatchupSheet ||
            showVariantsSheet || showEpisodesSheet || showChaptersSheet || showSubSyncBar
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

    private func showsUpNext(_ sp: ActivePlaybackState) -> Bool {
        sp.upNextCountdownSec > 0 && !sp.nextEpisodeTitle.isEmpty
    }

    #if os(tvOS)
    private func promptFocusTarget(_ sp: ActivePlaybackState, state st: MainUiState) -> String? {
        PlayerPromptFocus.target(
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
        // A focus request made before the new button is on screen is ignored.
        tvPromptFocusTask = Task { @MainActor in
            try? await Task.sleep(nanoseconds: 50_000_000)
            guard !Task.isCancelled else { return }
            tvChromeFocus = target
        }
    }
    #endif

    private func scheduleOsdAutoHide(for sp: ActivePlaybackState) {
        osdAutoHideTask?.cancel()
        osdAutoHideTask = nil
        guard canAutoHideControls(for: sp) else { return }
        osdAutoHideTask = Task { @MainActor in
            try? await Task.sleep(nanoseconds: 5_000_000_000)
            guard !Task.isCancelled else { return }
            guard canAutoHideControls(for: model.uiState.singlePlayer) else { return }
            withAnimation(.easeOut(duration: 0.25)) {
                showControls = false
            }
        }
    }

    private func commitScrub() {
        #if os(tvOS)
        tvScrubCommitTask?.cancel()
        tvScrubCommitTask = nil
        #endif
        let target = Int64(scrubPosMs)
        isScrubbing = false
        currentPosMs = target
        model.store.seekToSinglePlayer(positionMs: target)
        scheduleOsdAutoHide(for: model.uiState.singlePlayer)
    }

    #if os(tvOS)
    private func nudgeScrub(_ deltaMs: Double) {
        if !isScrubbing {
            scrubPosMs = Double(currentPosMs)
            isScrubbing = true
        }
        scrubPosMs = min(Double(totalDurMs), max(0, scrubPosMs + deltaMs))
        scheduleOsdAutoHide(for: model.uiState.singlePlayer)
        tvScrubCommitTask?.cancel()
        tvScrubCommitTask = Task { @MainActor in
            try? await Task.sleep(nanoseconds: 650_000_000)
            guard !Task.isCancelled else { return }
            commitScrub()
        }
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

    // A missing playback clock must not consume a marker starting at zero.
    // Plex segment boundaries are in title time, even on a later part.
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
                    // M138: Convert stacked multi-part Plex positions/durations into title time.
                    let titlePosition = Self.sampledTitlePosition(localMs: handle.currentPositionMs()?.int64Value) {
                        model.store.playerTitlePosition(local: $0)
                    }
                    let dur = model.store.playerTitleDuration(local: rawDur)
                    let st = model.uiState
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
                    // P66: Avoid invalidating the full overlay twice per second while chrome is hidden.
                    if showControls || isScrubbing {
                        if totalDurMs != dur { totalDurMs = dur }
                        if let pos = titlePosition, !isScrubbing, currentPosMs != pos {
                            currentPosMs = pos
                            scrubPosMs = Double(pos)
                        }
                        if sp.isLiveStream && sp.isSeekable {
                            let behind = handle.liveBehindOffsetMs()
                            let crossed = (liveBehindMs > 5_000) != (behind > 5_000)
                            if crossed || abs(liveBehindMs - behind) >= 2_000 {
                                liveBehindMs = behind
                            }
                        } else if liveBehindMs != 0 {
                            liveBehindMs = 0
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
                refreshFormatTelemetry(showFormatBadges: model.uiState.showFormatBadges)
                try? await Task.sleep(nanoseconds: 500_000_000)
            }
        }
    }
}

/// Stable reference handle so SwiftUI can compare `PlayerSideGuide` by object pointer
/// instead of diffing `@Binding` / `@Environment` wrappers on every player position tick.
final class PlayerSideGuideCloseAction {
    @MainActor var close: () -> Void

    init(_ close: @escaping @MainActor () -> Void = {}) {
        self.close = close
    }

    @MainActor func callAsFunction() {
        close()
    }
}

/// Its own view, so the player's position updates do not rebuild the channel list. Holds only
/// a stable reference handle (no `@Binding` or `@Environment` wrappers) so SwiftUI's pointer
/// equality short-circuits before inspecting dynamic properties.
struct PlayerSideGuide: View, Equatable {
    let onClose: PlayerSideGuideCloseAction

    static func == (lhs: PlayerSideGuide, rhs: PlayerSideGuide) -> Bool {
        lhs.onClose === rhs.onClose
    }

    /// Counts body evaluations in debug builds, so a test can show that position updates do not cause any.
    @MainActor static var bodyEvaluations = 0

    @MainActor fileprivate static func noteBodyEvaluation() {
        #if DEBUG
        bodyEvaluations += 1
        #endif
    }

    static func currentProgram(_ programs: [EpgProgramEntity]?, nowSec: Int64) -> EpgProgramEntity? {
        programs?.first { $0.startEpochSec <= nowSec && $0.endEpochSec > nowSec }
    }

    var body: some View {
        PlayerSideGuideContent(onClose: onClose)
    }
}

private struct PlayerSideGuideContent: View {
    @Environment(AppModel.self) private var model
    @Environment(\.dialbirdTheme) private var theme
    let onClose: PlayerSideGuideCloseAction
    #if os(tvOS)
    @FocusState private var tvFocus: String?
    #endif

    var body: some View {
        let _ = PlayerSideGuide.noteBodyEvaluation()
        let st = model.uiState
        VStack(alignment: .leading, spacing: 10) {
            HStack {
                Text(model.loc("nav_tv_guide"))
                    .font(DialbirdTheme.font(16, weight: .bold))
                    .foregroundStyle(theme.overlayText)
                Spacer()
                Button(model.loc("common_close")) {
                    onClose()
                }
                .buttonStyle(.bordered)
                #if os(tvOS)
                .focused($tvFocus, equals: "close")
                #endif
            }
            TimelineView(.periodic(from: .now, by: 30)) { context in
                channelList(st, nowSec: Int64(context.date.timeIntervalSince1970))
            }
        }
        .padding(16)
        .frame(width: 320)
        .background(theme.overlayCard)
        #if os(tvOS)
        .focusSection()
        .defaultFocus($tvFocus, st.singlePlayer.activeChannelId.isEmpty ? "close" : st.singlePlayer.activeChannelId)
        #endif
    }

    private func channelList(_ st: MainUiState, nowSec: Int64) -> some View {
        ScrollView {
            LazyVStack(spacing: 8) {
                ForEach(st.visibleChannels, id: \.channelId) { ch in
                    channelRow(ch, state: st, nowSec: nowSec)
                }
            }
        }
    }

    @ViewBuilder
    private func channelRow(_ ch: ChannelEntity, state st: MainUiState, nowSec: Int64) -> some View {
        // Bridges only this row's programmes, never the whole guide map.
        let cur = PlayerSideGuide.currentProgram(
            AppleModelBuilders.shared.programsForChannels(state: st, ids: [ch.channelId])[ch.channelId],
            nowSec: nowSec
        )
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
        .buttonStyle(.dialbirdFocus(cornerRadius: 10, focusedScale: 1.02))
        #if os(tvOS)
        .focused($tvFocus, equals: ch.channelId)
        #endif
    }
}

/// In-memory sprite-sheet cache & redirect-safe non-disk-caching URLSession for Jellyfin Trickplay
/// and Plex seek previews. Private Plex frames (`spec.sessionOnly == true`) bypass shared memory/disk caches.
final class TrickplaySpriteCache: @unchecked Sendable {
    static let shared = TrickplaySpriteCache()
    private static let maxSheetBytes = 16 * 1024 * 1024

    private let cache: NSCache<NSString, UIImage> = {
        let c = NSCache<NSString, UIImage>()
        c.countLimit = 16
        c.totalCostLimit = 32 * 1024 * 1024
        return c
    }()

    private init() {}

    func cachedSheet(forUrl urlString: String) -> UIImage? {
        cache.object(forKey: urlString as NSString)
    }

    func storeSheet(_ image: UIImage, forUrl urlString: String) {
        let cost = ApplePlexArtworkAuthStore.decodedPixelByteCost(for: image)
        cache.setObject(image, forKey: urlString as NSString, cost: cost)
    }

    func clear() {
        cache.removeAllObjects()
    }

    static func maxAllowedBytes() -> Int {
        maxSheetBytes
    }

    static func isSafeTrickplayUrl(_ url: URL, allowPrivateLan: Bool) -> Bool {
        guard let scheme = url.scheme?.lowercased(),
              scheme == "http" || scheme == "https",
              url.user == nil,
              url.password == nil,
              let host = url.host?.trimmingCharacters(in: .whitespacesAndNewlines),
              !host.isEmpty else {
            return false
        }
        if AppleNetworkAddressPolicy.isLoopbackOrMetadataHost(host) {
            return false
        }
        if !allowPrivateLan && AppleNetworkAddressPolicy.isPrivateOrLanHost(host) {
            return false
        }
        return true
    }

    /// M004: Single-resolution IP-pinned trickplay fetch (no second unpinned DNS lookup).
    static func fetchSheetData(
        for request: URLRequest,
        allowPrivateLan: Bool,
        timeoutInterval: TimeInterval = 8,
        resolveUpstream: @escaping @Sendable (String, Bool) -> AppleNetworkAddressPolicy.UpstreamResolution = { host, allowLan in
            AppleNetworkAddressPolicy.resolveUpstream(host: host, allowPrivateLan: allowLan)
        }
    ) async -> Data? {
        guard let url = request.url,
              isSafeTrickplayUrl(url, allowPrivateLan: allowPrivateLan) else {
            return nil
        }
        return await ApplePinnedHttpFetcher.fetch(
            request: request,
            allowPrivateLan: allowPrivateLan,
            maxBytes: maxAllowedBytes(),
            timeoutInterval: timeoutInterval,
            resolveUpstream: resolveUpstream
        )?.data
    }
}

private struct TrickplayTilePreviewView: View {
    @Environment(\.dialbirdTheme) private var theme
    let spec: JellyfinTrickplayTileSpec
    let timestampMs: Int64
    var isPlex: Bool = false

    @State private var tileImage: UIImage?

    private var previewSize: CGSize {
        let w: CGFloat = 176
        if spec.tileWidthPx > 0 && spec.tileHeightPx > 0 {
            let ratio = max(0.4, min(1.0, CGFloat(spec.tileHeightPx) / CGFloat(spec.tileWidthPx)))
            return CGSize(width: w, height: (w * ratio).rounded())
        }
        return CGSize(width: w, height: 99)
    }

    var body: some View {
        let size = previewSize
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
            .frame(width: size.width, height: size.height)
            .clipShape(RoundedRectangle(cornerRadius: 8))
            .overlay(RoundedRectangle(cornerRadius: 8).strokeBorder(theme.overlayBorder, lineWidth: 1))

            Text(DialbirdTimeFormatter.formatDuration(ms: timestampMs))
                .font(DialbirdTheme.font(11, weight: .bold).monospacedDigit())
                .foregroundStyle(theme.overlayText)
                .padding(.horizontal, 8)
                .padding(.vertical, 3)
                .background(Capsule().fill(theme.overlayCard))
        }
        .task(id: "\(spec.imageUrl)-\(spec.row)-\(spec.column)-\(spec.sessionOnly)") {
            await loadCroppedTile()
        }
    }

    private func loadCroppedTile() async {
        let trimmed = spec.imageUrl.trimmingCharacters(in: .whitespacesAndNewlines)
        guard let url = URL(string: trimmed),
              TrickplaySpriteCache.isSafeTrickplayUrl(url, allowPrivateLan: spec.allowPrivateLan) else {
            return
        }

        if spec.sessionOnly {
            // Debounce fast scrubs for server-rendered Plex seek frames.
            do {
                try await Task.sleep(nanoseconds: 130_000_000)
            } catch {
                return
            }
            guard !Task.isCancelled else { return }
        }

        let cols = max(1, Int(spec.gridColumns))
        let rows = max(1, Int(spec.gridRows))
        let col = max(0, Int(spec.column))
        let row = max(0, Int(spec.row))

        let sheet: UIImage?
        if !spec.sessionOnly, let cached = TrickplaySpriteCache.shared.cachedSheet(forUrl: trimmed) {
            sheet = cached
        } else {
            var req = URLRequest(url: url, cachePolicy: .reloadIgnoringLocalCacheData, timeoutInterval: 8)
            if !spec.authHeaderValue.isEmpty {
                req.setValue(spec.authHeaderValue, forHTTPHeaderField: "Authorization")
            }
            if isPlex || spec.sessionOnly {
                if let plexAuth = ApplePlexArtworkAuthStore.shared.tokenHeader(for: url) {
                    req.setValue(plexAuth.token, forHTTPHeaderField: "X-Plex-Token")
                }
            }
            guard let data = await TrickplaySpriteCache.fetchSheetData(
                for: req,
                allowPrivateLan: spec.allowPrivateLan
            ), !Task.isCancelled else {
                return
            }
            let decoded: UIImage? = await Task.detached(priority: .utility) {
                guard let raw = UIImage(data: data) else { return nil }
                return raw.preparingForDisplay() ?? raw
            }.value
            guard !Task.isCancelled, let decodedSheet = decoded else { return }
            if !spec.sessionOnly {
                TrickplaySpriteCache.shared.storeSheet(decodedSheet, forUrl: trimmed)
            }
            sheet = decodedSheet
        }

        guard !Task.isCancelled, let sheet else { return }
        if cols == 1 && rows == 1 {
            tileImage = sheet
            return
        }
        let cropped: UIImage? = await Task.detached(priority: .utility) {
            guard let cgSheet = sheet.cgImage else { return nil }
            let cellW = max(1, cgSheet.width / cols)
            let cellH = max(1, cgSheet.height / rows)
            let cropX = min(col * cellW, max(0, cgSheet.width - cellW))
            let cropY = min(row * cellH, max(0, cgSheet.height - cellH))
            let rect = CGRect(x: cropX, y: cropY, width: cellW, height: cellH)
            return cgSheet.cropping(to: rect).map { UIImage(cgImage: $0) }
        }.value
        guard !Task.isCancelled, let cropped else { return }
        tileImage = cropped
    }
}

@ViewBuilder
private func pictureIntControl(
    title: String,
    value: Int,
    onChange: @escaping (Int) -> Void
) -> some View {
    VStack(alignment: .leading, spacing: 4) {
        Text("\(title): \(value)")
            .font(DialbirdTheme.font(12, weight: .semibold))
        #if os(tvOS)
        HStack(spacing: 8) {
            Button("-10") { onChange(max(-100, value - 10)) }.buttonStyle(.bordered)
            Button("0") { onChange(0) }.buttonStyle(.bordered)
            Button("+10") { onChange(min(100, value + 10)) }.buttonStyle(.bordered)
        }
        #else
        Slider(
            value: Binding(
                get: { Double(value) },
                set: { onChange(max(-100, min(100, Int($0.rounded())))) }
            ),
            in: -100...100,
            step: 1
        )
        #endif
    }
}

@ViewBuilder
private func pictureSharpenControl(
    title: String,
    value: Double,
    onChange: @escaping (Double) -> Void
) -> some View {
    VStack(alignment: .leading, spacing: 4) {
        Text("\(title): \(String(format: "%.2f", value))")
            .font(DialbirdTheme.font(12, weight: .semibold))
        #if os(tvOS)
        HStack(spacing: 8) {
            Button("-0.25") { onChange(max(0, value - 0.25)) }.buttonStyle(.bordered)
            Button("0") { onChange(0) }.buttonStyle(.bordered)
            Button("+0.25") { onChange(min(2, value + 0.25)) }.buttonStyle(.bordered)
        }
        #else
        Slider(
            value: Binding(
                get: { value },
                set: { onChange(max(0, min(2, $0))) }
            ),
            in: 0...2,
            step: 0.05
        )
        #endif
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
