import SwiftUI
import DialbirdCore

struct SavedRecordingTarget: Identifiable {
    let id: String
    let title: String
    let urls: [String]
    let ownerProfileId: String
    let recording: Recording?
    let companionItem: CompanionRecordingItem?
    let dispatcharrRecording: DispatcharrServerRecording?
    let dispatcharrSession: DispatcharrPlayback?
    let headers: [String: String]
    var allowPrivateLan: Bool = false
    var companionParts: [ResolvedCompanionPlaybackPart] = []

    func companionPart(at index: Int) -> ResolvedCompanionPlaybackPart? {
        guard index >= 0 && index < companionParts.count else { return nil }
        return companionParts[index]
    }

    /// Honors explicit LAN URLs as well as configured split-DNS Dispatcharr origins
    /// (matching Android `MainViewModel.createSavedRecordingPlayer`).
    static func shouldAllowPrivateLan(url: String, dispatcharrSession: DispatcharrPlayback?) -> Bool {
        if let u = URL(string: url), AppleStreamSecurity.isPrivateOrLanUrl(u) {
            return true
        }
        if let parsedUrl = ParsedHttpUrl.Companion.shared.parseOrNull(raw: url),
           StreamUrlResolver.shared.isConfiguredDispatcharrOrigin(url: parsedUrl) {
            return true
        }
        if let session = dispatcharrSession,
           let baseUrl = (session.media.third as String?)?.trimmingCharacters(in: .whitespacesAndNewlines),
           !baseUrl.isEmpty,
           let parsedBase = ParsedHttpUrl.Companion.shared.parseOrNull(raw: baseUrl),
           StreamUrlResolver.shared.isPrivateLanHostString(rawHost: parsedBase.host)
            || StreamUrlResolver.shared.isConfiguredDispatcharrOrigin(url: parsedBase) {
            return true
        }
        return false
    }

    func usesCompanionStream(partIndex: Int) -> Bool {
        if companionItem != nil {
            return true
        }
        if dispatcharrRecording != nil {
            return false
        }
        let activeUrl = (partIndex >= 0 && partIndex < urls.count) ? urls[partIndex] : urls.first
        if RecordingsView.isCompanionLoopbackUrl(activeUrl) {
            return true
        }
        if let rec = recording {
            let hasDirectStorage = !(rec.smbRelativePath ?? "").isEmpty || !(rec.safDocumentUri ?? "").isEmpty
            return !hasDirectStorage
        }
        return false
    }
}

/// Pure post-EOF replay and rewind target resolution for saved recordings (U06).
enum SavedRecordingReplayHelper {
    struct TargetPosition: Equatable {
        let partIndex: Int
        let partPositionMs: Int64
    }

    static func resolvePostEofTarget(
        currentPartIndex: Int,
        requestedPartMs: Int64,
        partCount: Int,
        knownDurations: [Int: Int64]
    ) -> TargetPosition {
        guard partCount > 0 else { return TargetPosition(partIndex: 0, partPositionMs: 0) }
        let clampedPart = max(0, min(partCount - 1, currentPartIndex))
        if requestedPartMs >= 0 {
            if let dur = knownDurations[clampedPart], dur > 0 {
                return TargetPosition(partIndex: clampedPart, partPositionMs: min(requestedPartMs, max(0, dur - 1_000)))
            }
            return TargetPosition(partIndex: clampedPart, partPositionMs: requestedPartMs)
        }
        var remainingBack = -requestedPartMs
        var idx = clampedPart - 1
        while idx >= 0 {
            if let dur = knownDurations[idx], dur > 0 {
                if remainingBack <= dur {
                    return TargetPosition(partIndex: idx, partPositionMs: max(0, dur - remainingBack))
                }
                remainingBack -= dur
            } else {
                return TargetPosition(partIndex: idx, partPositionMs: 0)
            }
            idx -= 1
        }
        return TargetPosition(partIndex: 0, partPositionMs: 0)
    }
}

/// Unified DVR recording player reusing shared `PlayerTimelineScrubber`, `PlayerStatsOverlayView`,
/// `AirPlayRoutePickerRepresentable`, audio/subtitle track sheet, aspect-mode toggle, and auto-hiding
/// overlay chrome (`A-MOD-2` #3, `A-BUG-5`, `U02`, `U05`, `U06`).
struct SavedRecordingPlayerSheet: View {
    enum PlayerFocusTarget: Hashable, CaseIterable {
        case back
        case playPause
        case seekBack
        case seekForward
        case prevPart
        case nextPart
        case aspect
        case tracks
        case stats
        case restart
        case endedBack
        case videoSurface
        case skipCommercial
        case retry

        var isChromeControl: Bool {
            switch self {
            case .back, .playPause, .seekBack, .seekForward, .prevPart, .nextPart, .aspect, .tracks, .stats:
                return true
            case .restart, .endedBack, .videoSurface, .skipCommercial, .retry:
                return false
            }
        }

        static func target(
            controls: Bool,
            tracks: Bool,
            failed: Bool,
            commercial: Bool,
            ended: Bool = false
        ) -> Self? {
            guard !tracks else { return nil }
            if failed { return .retry }
            if ended { return .restart }
            if commercial { return .skipCommercial }
            return controls ? .playPause : .videoSurface
        }
    }

    @Environment(AppModel.self) private var model
    @Environment(\.dialbirdTheme) private var theme
    @Environment(\.scenePhase) private var scenePhase

    let target: SavedRecordingTarget
    let onClose: () -> Void

    @State private var isPaused = false
    @State private var showControls = true
    @State private var showTracksSheet = false
    @State private var currentPartIndex = 0
    @State private var currentPosMs: Int64 = 0
    @State private var totalDurMs: Int64 = 0
    @State private var scrubPosMs: Double = 0
    @State private var isScrubbing = false
    @State private var knownDurations: [Int: Int64] = [:]
    @State private var knownOffsets: [Int: Int64] = [0: 0]
    @State private var hasClosed = false
    @State private var openPartTask: Task<Void, Never>?
    @State private var osdAutoHideTask: Task<Void, Never>?
    @State private var openPartGeneration: UInt64 = 0
    @State private var activeAdPromptMarker: AdBreakMarker?
    @State private var handledAdMarkerStarts: Set<Int64> = []
    @State private var phase: SavedRecordingPlaybackPhase = .loading
    @State private var isOpening = true
    @State private var recordingCues: [TextCue] = []
    enum CompanionPartErrorKind: Equatable, Sendable {
        case generic
        case missingSegment
        case unreachableStorage
        case conflict
    }

    /// D04 / C-M22: Distinguishes missing/deleted segments (`404`/`410` or `.absent`),
    /// temporarily unreachable storage (`502`/`503`/`504` or `.unreachable`), and manifest/share
    /// conflicts (`409`) from generic decode errors.
    static func classifyPlaybackError(
        partAvailability: CompanionSegmentItem.Availability?,
        httpStatus: Int32?
    ) -> CompanionPartErrorKind {
        if let code = httpStatus {
            switch LanDvrCompanionClient.classifyStreamHttpStatus(Int(code)) {
            case .notFound:
                return .missingSegment
            case .conflict:
                return .conflict
            case .transientUnavailable:
                if code == 502 || code == 503 || code == 504 {
                    return .unreachableStorage
                }
            case .available:
                break
            }
        }
        switch partAvailability {
        case .absent:
            return .missingSegment
        case .unreachable:
            return .unreachableStorage
        case .present, .none:
            return .generic
        }
    }

    @State private var openFailed = false
    @State private var partErrorKind: CompanionPartErrorKind = .generic
    @State private var pipOwnerToken: Int64? = nil
    // Resume bookkeeping must not invalidate the whole HUD every half-second.
    private final class ResumeClock { var lastPartPositionMs: Int64 = 0 }
    @State private var resumeClock = ResumeClock()
    @State private var didPersistEnded = false
    @State private var openedSlotPrepGen: Int64 = 0
    @State private var lastPersistedPipRevision: Int32 = 0
    #if os(tvOS)
    @FocusState private var focusedArea: PlayerFocusTarget?
    @State private var lastChromeFocus: PlayerFocusTarget = .playPause

    private var preferredFocus: PlayerFocusTarget? {
        PlayerFocusTarget.target(
            controls: showControls,
            tracks: showTracksSheet,
            failed: phase == .failed,
            commercial: activeAdPromptMarker != nil,
            ended: phase == .ended
        )
    }
    #endif

    private var currentPartAdMarkers: [AdBreakMarker] {
        let raw = target.recording?.adMarkersJson ?? target.companionItem?.adMarkersJson ?? ""
        let decoded = CommercialSkipMarkers.shared.decode(rawJson: raw)
        return decoded.filter { marker in
            if let idx = marker.partIndex {
                return idx.intValue == currentPartIndex
            }
            return currentPartIndex == 0
        }
    }

    private var isPlaybackAuthorized: Bool {
        let st = model.currentState
        let canAccessSource: Bool = {
            if let companionItem = target.companionItem {
                return model.canAccessCompanionRecording(companionItem)
            }
            if let session = target.dispatcharrSession {
                return model.store.isDispatcharrPlaybackCurrent(session: session) &&
                    ParentalGate.shared.allowsVodCategory(
                        categoryName: session.recording.title,
                        rules: st.effectiveParentRules,
                        contentRating: ParentalGate.shared.CATEGORY_ONLY_RATING
                    )
            }
            if let drec = target.dispatcharrRecording {
                return model.store.canAccessDispatcharrRecording(item: drec) &&
                    ParentalGate.shared.allowsVodCategory(
                        categoryName: drec.title,
                        rules: st.effectiveParentRules,
                        contentRating: ParentalGate.shared.CATEGORY_ONLY_RATING
                    )
            }
            if let rec = target.recording {
                return model.store.canAccessRecording(item: rec)
            }
            return false
        }()
        return RecordingsView.isSavedPlaybackAuthorized(
            ownerProfileId: target.ownerProfileId,
            activeProfileId: st.activeProfile.id,
            effectiveDvr: st.enabledModules.effectiveDvr,
            usesCompanionStream: target.usesCompanionStream(partIndex: currentPartIndex),
            companionPaired: model.isCompanionPaired,
            isCompanionReplayLocked: model.isCompanionReplayLocked,
            canAccessSource: canAccessSource
        )
    }

    var body: some View {
        let _ = model.playerSlice
        let _ = model.shellSlice.enabledModules
        let st = model.currentState
        let dark = theme.darkOverlayTheme
        let aspectMode = st.singlePlayer.aspectMode

        ZStack {
            Color.black.ignoresSafeArea()
            VideoSlotSurface(slotId: 0, engine: model.playbackEngine, aspectMode: aspectMode)
                .ignoresSafeArea()
                #if !os(tvOS)
                .contentShape(Rectangle())
                .onTapGesture {
                    withAnimation(.easeInOut(duration: 0.2)) {
                        showControls.toggle()
                    }
                    if showControls { scheduleOsdAutoHide() }
                }
                #endif

            #if os(tvOS)
            if !showControls && phase != .failed && phase != .ended {
                Button {
                    withAnimation(.easeInOut(duration: 0.2)) { showControls = true }
                    scheduleOsdAutoHide()
                } label: {
                    Color.clear
                        .frame(maxWidth: .infinity, maxHeight: .infinity)
                        .contentShape(Rectangle())
                }
                .buttonStyle(.plain)
                .focused($focusedArea, equals: .videoSurface)
                .onMoveCommand { direction in
                    switch direction {
                    case .left:
                        seekRelative(deltaMs: -15_000)
                    case .right:
                        let jumpSec = Int64(max(15, st.commercialJumpSec))
                        seekRelative(deltaMs: jumpSec * 1_000)
                    default:
                        withAnimation(.easeInOut(duration: 0.2)) { showControls = true }
                        scheduleOsdAutoHide()
                    }
                }
            }
            #endif

            if phase == .playing && !isOpening && !hasClosed {
                PlayerCaptionLayer(cues: recordingCues, state: st, showControls: showControls)
            }

            if showControls || phase == .failed || phase == .ended {
                VStack(spacing: 0) {
                    // Top bar
                    ViewThatFits(in: .horizontal) {
                        HStack(spacing: 12) {
                            topBarLeading(dark: dark)
                            Spacer()
                            topBarTrailing(state: st, dark: dark)
                        }
                        VStack(alignment: .leading, spacing: 8) {
                            HStack(spacing: 10) {
                                topBarLeading(dark: dark)
                                Spacer(minLength: 0)
                            }
                            ScrollView(.horizontal, showsIndicators: false) {
                                HStack(spacing: 8) {
                                    topBarTrailing(state: st, dark: dark)
                                }
                            }
                        }
                    }
                    .padding(18)
                    .background(dark.overlayCard)

                    Spacer()

                    // Bottom bar: shared timeline scrubber + unified transport controls
                    if phase != .failed {
                        VStack(spacing: 12) {
                            PlayerTimelineScrubber(
                                currentPosMs: currentPosMs,
                                totalDurMs: totalDurMs,
                                scrubPosMs: $scrubPosMs,
                                isScrubbing: $isScrubbing,
                                onCommitScrub: { commitScrub() },
                                onTogglePlayPause: { togglePlayPause() },
                                onFocusActivity: { scheduleOsdAutoHide() },
                                onVerticalMove: { destination in
                                    #if os(tvOS)
                                    focusedArea = destination == .back ? .back : .playPause
                                    #endif
                                }
                            )
                            ScrollView(.horizontal, showsIndicators: false) {
                                HStack(spacing: 10) {
                                    transportControls(state: st)
                                }
                                .padding(.horizontal, 4)
                                .padding(.vertical, 4)
                            }
                        }
                        .padding(18)
                        .background(dark.overlayCard)
                    }
                }
                .environment(\.dialbirdTheme, dark)
                .environment(\.colorScheme, .dark)
            }

            if st.showStatsForNerds, !showControls, phase != .failed, model.playbackEngine.hasSlot(slotId: 0) {
                let snap = model.playbackEngine.acquireSlot(slotId: 0).snapshotDiagnostics()
                VStack {
                    HStack {
                        PlayerStatsOverlayView(
                            snap: snap,
                            state: st,
                            sp: nil,
                            formatTelemetry: model.playbackEngine.formatTelemetry(forSlotId: 0)
                        )
                        .environment(\.dialbirdTheme, dark)
                        .environment(\.colorScheme, .dark)
                        Spacer()
                    }
                    Spacer()
                }
                .padding(.top, 20)
                .padding(.horizontal, 20)
                .allowsHitTesting(false)
            }

            if let adMarker = activeAdPromptMarker {
                VStack {
                    Spacer()
                    HStack {
                        Spacer()
                        Button(model.loc("recordings_skip_commercial_btn")) {
                            handledAdMarkerStarts.insert(adMarker.startMs)
                            activeAdPromptMarker = nil
                            let slot = model.playbackEngine.acquireSlot(slotId: 0)
                            slot.seekTo(positionMs: adMarker.endMs)
                        }
                        .buttonStyle(.dialbirdPrimary)
                        .tint(dark.accent)
                        #if os(tvOS)
                        .focused($focusedArea, equals: .skipCommercial)
                        #endif
                        Button(model.loc("common_close")) {
                            handledAdMarkerStarts.insert(adMarker.startMs)
                            activeAdPromptMarker = nil
                        }
                        .buttonStyle(.bordered)
                    }
                    .padding(.horizontal, 24)
                    .padding(.bottom, showControls ? 136 : 36)
                }
                .environment(\.dialbirdTheme, dark)
                .environment(\.colorScheme, .dark)
            }

            phaseOverlay
        }
        #if os(iOS)
        .statusBarHidden()
        .persistentSystemOverlays(.hidden)
        #endif
        #if os(tvOS)
        .task(id: preferredFocus) {
            guard let target = preferredFocus else { return }
            do { try await Task.sleep(for: .milliseconds(50)) } catch { return }
            guard !Task.isCancelled, preferredFocus == target, !hasClosed else { return }
            if target == .playPause && lastChromeFocus.isChromeControl && showControls && phase != .failed && phase != .ended {
                focusedArea = lastChromeFocus
            } else {
                focusedArea = target
            }
        }
        .onChange(of: focusedArea) { _, newFocus in
            // U05: Remember chrome focus and reset OSD inactivity timer on every focus move.
            if let newFocus, newFocus.isChromeControl {
                lastChromeFocus = newFocus
            }
            if showControls && !showTracksSheet && phase != .failed && phase != .ended {
                scheduleOsdAutoHide()
            }
        }
        #endif
        .overlay(alignment: .bottom) { toastOverlay }
        .onChange(of: model.playerSlice.backgroundPipEndedRevision) { _, rev in
            // U02: Persist saved-recording progress once when PiP ends while backgrounded.
            guard !hasClosed, !didPersistEnded, rev != lastPersistedPipRevision else { return }
            lastPersistedPipRevision = rev
            persistCurrentProgress(ended: phase == .ended)
        }
        .onChange(of: showControls) { _, visible in
            guard visible, !isScrubbing, !hasClosed, model.playbackEngine.hasSlot(slotId: 0) else { return }
            let slot = model.playbackEngine.acquireSlot(slotId: 0)
            let position = slot.currentPositionMs()?.int64Value ?? resumeClock.lastPartPositionMs
            if let duration = slot.durationMs()?.int64Value, duration > 0 { totalDurMs = duration }
            currentPosMs = max(0, totalDurMs > 0 ? min(position, totalDurMs) : position)
            scrubPosMs = Double(currentPosMs)
        }
        .sheet(isPresented: $showTracksSheet) {
            TimelineView(.periodic(from: .now, by: 0.5)) { _ in
                recordingTracksSheet
            }
        }
        .task(id: currentPartIndex) {
            let markers = currentPartAdMarkers
            while !Task.isCancelled && !hasClosed {
                try? await Task.sleep(nanoseconds: 500_000_000)
                guard !Task.isCancelled && !hasClosed else { break }
                let slotState = model.playbackEngine.slotState(slotId: 0)
                if let slotState, !isOpening, isPaused == slotState.playWhenReady {
                    isPaused = !slotState.playWhenReady
                    scheduleOsdAutoHide()
                }
                // U06: Guard against delayed EOF events emitted by a prior open generation.
                let isStaleSlotEnded = (slotState?.status == .ended)
                    && openedSlotPrepGen > 0
                    && slotState?.prepGen != openedSlotPrepGen
                let effectiveStatus: SlotPlaybackStatus? = isStaleSlotEnded ? .buffering : slotState?.status
                let current = SavedRecordingPlaybackPhase.resolve(
                    status: effectiveStatus,
                    isBuffering: slotState?.isBuffering ?? false,
                    isOpening: isOpening,
                    openFailed: openFailed
                )
                if phase != current { phase = current }
                // Only read the current recording's own cues. The normal player
                // may still have a prior title in its independent store flow.
                let nextCues: [TextCue]
                if current == .playing, let slotState, slotState.channelId == target.id,
                   !slotState.cues.isEmpty, !model.isMpvActiveOnPrimarySlot {
                    nextCues = slotState.cues
                } else {
                    nextCues = []
                }
                if recordingCues != nextCues { recordingCues = nextCues }
                if let next = current.nextPart(after: currentPartIndex, partCount: target.urls.count) {
                    switchPart(to: next)
                    break
                }
                if current == .ended {
                    activeAdPromptMarker = nil
                    if !showControls { showControls = true }
                    osdAutoHideTask?.cancel()
                    osdAutoHideTask = nil
                    if !didPersistEnded {
                        didPersistEnded = true
                        isPaused = true
                        persistCurrentProgress(ended: true)
                        model.playbackEngine.acquireSlot(slotId: 0).pause()
                    }
                    continue
                }
                if current == .failed {
                    activeAdPromptMarker = nil
                    // C-M20: Do not overwrite an immediate short-circuit classification with stale slot HTTP state.
                    guard !openFailed else { continue }
                    let httpStatus = model.playbackEngine.lastSlotHttpError(slotId: 0)
                    let classified = Self.classifyPlaybackError(
                        partAvailability: target.companionPart(at: currentPartIndex)?.availability,
                        httpStatus: httpStatus
                    )
                    if classified != .generic || partErrorKind == .generic {
                        partErrorKind = classified
                    }
                    continue
                }
                let slot = model.playbackEngine.acquireSlot(slotId: 0)
                let pos = slot.currentPositionMs()?.int64Value ?? 0
                let dur = slot.durationMs()?.int64Value ?? 0
                if current == .playing && pos > 0 {
                    resumeClock.lastPartPositionMs = pos
                }
                if showControls || isScrubbing {
                    if dur > 0 && totalDurMs != dur { totalDurMs = dur }
                    if !isScrubbing && currentPosMs != pos {
                        currentPosMs = pos
                        scrubPosMs = Double(max(0, dur > 0 ? min(pos, dur) : pos))
                    }
                }
                let mode = model.currentState.commercialSkipMode
                if mode == .off || markers.isEmpty {
                    if activeAdPromptMarker != nil { activeAdPromptMarker = nil }
                    continue
                }
                if let hit = markers.first(where: { pos >= $0.startMs && pos < $0.endMs }) {
                    if !handledAdMarkerStarts.contains(hit.startMs) {
                        if mode == .autoSkip {
                            handledAdMarkerStarts.insert(hit.startMs)
                            activeAdPromptMarker = nil
                            slot.seekTo(positionMs: hit.endMs)
                            model.store.showToast(msg: model.loc("recordings_ad_skipped"), action: nil)
                        } else if activeAdPromptMarker?.startMs != hit.startMs {
                            activeAdPromptMarker = hit
                        }
                    }
                } else if activeAdPromptMarker != nil {
                    activeAdPromptMarker = nil
                }
            }
        }
        .onChange(of: isPlaybackAuthorized, initial: true) { _, allowed in
            if !allowed { closePlayback() }
        }
        .onChange(of: showTracksSheet) { _, open in
            if open {
                // U05: Pause OSD auto-hide while the tracks sheet is presented.
                osdAutoHideTask?.cancel()
                osdAutoHideTask = nil
            } else {
                #if os(tvOS)
                let restoreTarget = lastChromeFocus.isChromeControl ? lastChromeFocus : .playPause
                Task { @MainActor in
                    try? await Task.sleep(for: .milliseconds(50))
                    guard !hasClosed, !showTracksSheet, phase != .failed, phase != .ended else { return }
                    focusedArea = restoreTarget
                }
                #endif
                scheduleOsdAutoHide()
            }
        }
        .onAppear {
            guard isPlaybackAuthorized else {
                closePlayback()
                return
            }
            lastPersistedPipRevision = model.playerSlice.backgroundPipEndedRevision
            pipOwnerToken = model.beginSavedRecordingPipSession()
            let initialPartIndex: Int
            if target.dispatcharrSession != nil {
                initialPartIndex = 0
            } else if model.currentState.activeProfile.id == target.ownerProfileId,
                      let saved = model.store.getSavedWatchProgress(itemType: "recording", itemId: target.id) {
                initialPartIndex = max(0, min(target.urls.count - 1, Int(saved.partIndex)))
                if initialPartIndex > 0 && saved.positionMs > saved.partPositionMs {
                    knownOffsets[initialPartIndex] = saved.positionMs - saved.partPositionMs
                }
            } else {
                initialPartIndex = 0
            }
            currentPartIndex = initialPartIndex
            openPart(index: initialPartIndex, useSavedStartPos: true)
            scheduleOsdAutoHide()
        }
        .onDisappear {
            closePlayback()
        }
        .onChange(of: scenePhase) { _, newScenePhase in
            if newScenePhase != .active && !hasClosed {
                persistCurrentProgress()
            }
        }
        #if os(tvOS)
        .onPlayPauseCommand {
            togglePlayPause()
        }
        .onExitCommand {
            if showControls && phase != .failed && phase != .ended {
                withAnimation { showControls = false }
            } else {
                closePlayback()
            }
        }
        #endif
    }

    @ViewBuilder
    private func topBarLeading(dark: DialbirdTheme) -> some View {
        Button {
            closePlayback()
        } label: {
            Image(systemName: "chevron.backward.circle.fill")
                .font(.system(size: 26))
                .frame(minWidth: 44, minHeight: 44)
                .foregroundStyle(dark.overlayText)
        }
        .accessibilityLabel(model.loc("common_close"))
        .buttonStyle(.dialbirdFocus(cornerRadius: 16))
        #if os(tvOS)
        .focused($focusedArea, equals: .back)
        #elseif os(iOS)
        .keyboardShortcut(.escape, modifiers: [])
        #endif

        Text(target.title)
            .font(DialbirdTheme.font(17, weight: .bold))
            .foregroundStyle(dark.overlayText)
            .lineLimit(1)

        if target.urls.count > 1 {
            Text(model.loc("recordings_part_label", Int64(currentPartIndex + 1), Int64(target.urls.count)))
                .font(DialbirdTheme.font(12, weight: .semibold))
                .foregroundStyle(dark.overlayTextMuted)
                .padding(.horizontal, 8)
                .padding(.vertical, 4)
                .background(Capsule().fill(dark.overlayPillIdle))
        }
    }

    @ViewBuilder
    private func topBarTrailing(state st: MainUiState, dark: DialbirdTheme) -> some View {
        #if !os(tvOS)
        if st.supportsHandheldPip && model.isPictureInPictureAvailable {
            Button {
                scheduleOsdAutoHide()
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
    }

    @ViewBuilder
    private func transportControls(state st: MainUiState) -> some View {
        Button {
            togglePlayPause()
        } label: {
            DialbirdPill(
                title: isPaused ? model.loc("common_play") : model.loc("common_pause"),
                isSelected: !isPaused,
                icon: isPaused ? "play.fill" : "pause.fill"
            )
        }
        .buttonStyle(.dialbirdPillFocus)
        #if os(tvOS)
        .focused($focusedArea, equals: .playPause)
        #elseif os(iOS)
        .keyboardShortcut(.space, modifiers: [])
        #endif

        Button {
            seekRelative(deltaMs: -15_000)
        } label: {
            DialbirdPill(title: "-15s", icon: "gobackward.15")
        }
        .buttonStyle(.dialbirdPillFocus)
        #if os(tvOS)
        .focused($focusedArea, equals: .seekBack)
        #elseif os(iOS)
        .keyboardShortcut(.leftArrow, modifiers: [])
        #endif

        let jumpSec = Int64(max(15, st.commercialJumpSec))
        Button {
            seekRelative(deltaMs: jumpSec * 1_000)
        } label: {
            DialbirdPill(title: "+\(jumpSec)s", icon: jumpSec == 30 ? "goforward.30" : "goforward")
        }
        .buttonStyle(.dialbirdPillFocus)
        #if os(tvOS)
        .focused($focusedArea, equals: .seekForward)
        #elseif os(iOS)
        .keyboardShortcut(.rightArrow, modifiers: [])
        #endif

        if target.urls.count > 1 {
            if currentPartIndex > 0 {
                Button {
                    switchPart(to: currentPartIndex - 1)
                } label: {
                    DialbirdPill(title: model.loc("common_back"), icon: "backward.end")
                }
                .buttonStyle(.dialbirdPillFocus)
                #if os(tvOS)
                .focused($focusedArea, equals: .prevPart)
                #endif
            }
            if currentPartIndex + 1 < target.urls.count {
                Button {
                    switchPart(to: currentPartIndex + 1)
                } label: {
                    DialbirdPill(title: model.loc("common_continue"), icon: "forward.end")
                }
                .buttonStyle(.dialbirdPillFocus)
                #if os(tvOS)
                .focused($focusedArea, equals: .nextPart)
                #endif
            }
        }

        Button {
            scheduleOsdAutoHide()
            model.store.cycleAspectMode()
            let updated = model.currentState
            model.playbackEngine.applyLiveSettings(
                slotId: 0,
                config: model.store.currentEngineConfig(channelId: nil),
                aspectMode: updated.singlePlayer.aspectMode
            )
        } label: {
            let label: String = {
                switch st.singlePlayer.aspectMode {
                case .fill: return model.loc("player_aspect_fill")
                case .ratio169: return model.loc("player_aspect_16_9")
                case .ratio43: return model.loc("player_aspect_4_3")
                default: return model.loc("player_aspect_fit")
                }
            }()
            DialbirdPill(title: model.loc("player_aspect_pill", label), icon: "aspectratio")
        }
        .buttonStyle(.dialbirdPillFocus)
        #if os(tvOS)
        .focused($focusedArea, equals: .aspect)
        #endif

        Button {
            showTracksSheet = true
        } label: {
            DialbirdPill(title: model.loc("player_audio_tracks"), icon: "captions.bubble")
        }
        .buttonStyle(.dialbirdPillFocus)
        #if os(tvOS)
        .focused($focusedArea, equals: .tracks)
        #endif

        Button {
            scheduleOsdAutoHide()
            model.store.toggleStatsForNerds()
        } label: {
            DialbirdPill(title: model.loc("player_stats_for_nerds"), isSelected: st.showStatsForNerds, icon: "chart.bar")
        }
        .buttonStyle(.dialbirdPillFocus)
        #if os(tvOS)
        .focused($focusedArea, equals: .stats)
        #endif
    }

    @ViewBuilder
    private var recordingTracksSheet: some View {
        let slotState = model.playbackEngine.slotState(slotId: 0)
        let audioTracks = slotState?.audioTracks ?? []
        let subtitleTracks = slotState?.subtitleTracks ?? []

        NavigationStack {
            Form {
                Section(model.loc("player_audio_tracks")) {
                    ForEach(audioTracks, id: \.trackId) { track in
                        Button {
                            model.playbackEngine.acquireSlot(slotId: 0).selectTrack(type: .audio, trackId: track.trackId)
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
                    Button {
                        model.playbackEngine.acquireSlot(slotId: 0).selectTrack(type: .text, trackId: nil)
                    } label: {
                        HStack {
                            Text(model.loc("player_captions_off_disable"))
                            Spacer()
                            if !subtitleTracks.contains(where: \.isSelected) { Image(systemName: "checkmark") }
                        }
                    }
                    ForEach(subtitleTracks, id: \.trackId) { track in
                        Button {
                            model.playbackEngine.acquireSlot(slotId: 0).selectTrack(type: .text, trackId: track.trackId)
                        } label: {
                            HStack {
                                Text(track.label)
                                Spacer()
                                if track.isSelected { Image(systemName: "checkmark") }
                            }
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
    private var phaseOverlay: some View {
        if phase == .loading {
            ProgressView()
                .tint(.white)
                .frame(maxWidth: .infinity, maxHeight: .infinity)
                .allowsHitTesting(false)
        } else if phase == .failed {
            playbackErrorCard
                .frame(maxWidth: .infinity, maxHeight: .infinity)
        } else if phase == .ended {
            endedOverlayCard
                .frame(maxWidth: .infinity, maxHeight: .infinity)
        }
    }

    private var endedOverlayCard: some View {
        let dark = theme.darkOverlayTheme
        return VStack(alignment: .leading, spacing: 12) {
            Text(model.loc("recordings_playback_ended_title"))
                .font(DialbirdTheme.font(16, weight: .bold))
                .foregroundStyle(dark.overlayText)
            Text(target.title)
                .font(DialbirdTheme.font(13))
                .foregroundStyle(dark.overlayTextMuted)
                .lineLimit(2)
            HStack(spacing: 10) {
                Button {
                    restartFromBeginning()
                } label: {
                    Label(model.loc("common_restart"), systemImage: "arrow.counterclockwise")
                        .foregroundStyle(dark.onAccent)
                }
                .buttonStyle(.dialbirdPrimary)
                .tint(dark.accent)
                #if os(tvOS)
                .focused($focusedArea, equals: .restart)
                #endif

                Button(model.loc("common_back")) {
                    closePlayback()
                }
                .buttonStyle(.bordered)
                .foregroundStyle(dark.overlayText)
                #if os(tvOS)
                .focused($focusedArea, equals: .endedBack)
                #endif
            }
        }
        .padding(20)
        .frame(maxWidth: 520)
        .background(RoundedRectangle(cornerRadius: 16).fill(dark.overlayCard))
        .overlay(RoundedRectangle(cornerRadius: 16).strokeBorder(dark.overlayBorder, lineWidth: 1))
        .environment(\.dialbirdTheme, dark)
        .environment(\.colorScheme, .dark)
    }

    @ViewBuilder
    private var toastOverlay: some View {
        if let toast = model.toastState {
            let dark = theme.darkOverlayTheme
            Text(toast.message)
                .font(DialbirdTheme.font(13, weight: .medium))
                .foregroundStyle(dark.overlayText)
                .padding(.horizontal, 16)
                .padding(.vertical, 10)
                .background(Capsule().fill(dark.overlayCard))
                .padding(24)
                .allowsHitTesting(false)
        }
    }

    private var playbackErrorCard: some View {
        let dark = theme.darkOverlayTheme
        let titleKey: String
        let bodyKey: String
        switch partErrorKind {
        case .missingSegment:
            titleKey = "recordings_segment_missing_title"
            bodyKey = "recordings_segment_missing_body"
        case .unreachableStorage:
            titleKey = "recordings_segment_unreachable_title"
            bodyKey = "recordings_segment_unreachable_body"
        case .conflict:
            titleKey = "recordings_segment_conflict_title"
            bodyKey = "recordings_segment_conflict_body"
        case .generic:
            titleKey = "recordings_decode_error_title"
            bodyKey = "recordings_decode_error_body"
        }
        return VStack(alignment: .leading, spacing: 12) {
            Text(model.loc(titleKey))
                .font(DialbirdTheme.font(16, weight: .bold))
                .foregroundStyle(dark.overlayText)
            Text(model.loc(bodyKey))
                .font(DialbirdTheme.font(13))
                .foregroundStyle(dark.overlayTextMuted)
            HStack(spacing: 10) {
                Button {
                    retryCurrentPart()
                } label: {
                    Text(model.loc("common_retry"))
                        .foregroundStyle(dark.onAccent)
                }
                .buttonStyle(.dialbirdPrimary)
                .tint(dark.accent)
                #if os(tvOS)
                .focused($focusedArea, equals: .retry)
                #endif
                if currentPartIndex + 1 < target.urls.count {
                    Button(model.loc("common_continue")) {
                        switchPart(to: currentPartIndex + 1)
                    }
                    .buttonStyle(.bordered)
                    .foregroundStyle(dark.overlayText)
                }
                Button(model.loc("common_close")) {
                    closePlayback()
                }
                .buttonStyle(.bordered)
                .foregroundStyle(dark.overlayText)
            }
        }
        .padding(20)
        .frame(maxWidth: 560)
        .background(RoundedRectangle(cornerRadius: 16).fill(dark.overlayCard))
        .overlay(RoundedRectangle(cornerRadius: 16).strokeBorder(dark.overlayBorder, lineWidth: 1))
    }

    private func scheduleOsdAutoHide() {
        osdAutoHideTask?.cancel()
        osdAutoHideTask = nil
        guard showControls, !isPaused, !isScrubbing, !showTracksSheet, phase != .failed, phase != .ended else { return }
        osdAutoHideTask = Task { @MainActor in
            try? await Task.sleep(nanoseconds: 5_000_000_000)
            guard !Task.isCancelled, showControls, !isPaused, !isScrubbing, !showTracksSheet, phase != .failed, phase != .ended else { return }
            withAnimation(.easeOut(duration: 0.25)) {
                showControls = false
            }
        }
    }

    private func restartFromBeginning() {
        currentPartIndex = 0
        isPaused = false
        activeAdPromptMarker = nil
        handledAdMarkerStarts.removeAll()
        didPersistEnded = false
        // U06: Perform a fresh open of part 0 at 0ms rather than calling play() on an unloaded slot.
        openPart(index: 0, useSavedStartPos: false, resumeAtMs: 0)
        scheduleOsdAutoHide()
    }

    private func commitScrub() {
        let targetMs = Int64(scrubPosMs)
        isScrubbing = false
        if phase == .ended {
            let resolved = SavedRecordingReplayHelper.resolvePostEofTarget(
                currentPartIndex: currentPartIndex,
                requestedPartMs: targetMs,
                partCount: target.urls.count,
                knownDurations: knownDurations
            )
            currentPartIndex = resolved.partIndex
            isPaused = false
            didPersistEnded = false
            openPart(index: resolved.partIndex, useSavedStartPos: false, resumeAtMs: resolved.partPositionMs)
            scheduleOsdAutoHide()
            return
        }
        currentPosMs = targetMs
        model.playbackEngine.acquireSlot(slotId: 0).seekTo(positionMs: targetMs)
        scheduleOsdAutoHide()
    }

    private func retryCurrentPart() {
        isPaused = false
        openPart(index: currentPartIndex, useSavedStartPos: false, resumeAtMs: resumeClock.lastPartPositionMs)
    }

    private func openPart(index: Int, useSavedStartPos: Bool, resumeAtMs: Int64 = 0) {
        guard !hasClosed, isPlaybackAuthorized else {
            closePlayback()
            return
        }
        guard index >= 0 && index < target.urls.count else { return }
        openPartTask?.cancel()
        openPartGeneration &+= 1
        let expectedGen = openPartGeneration
        isOpening = true
        recordingCues = []
        openFailed = false
        partErrorKind = .generic
        didPersistEnded = false
        phase = .loading
        // C-M20: Clear any HTTP status left by a prior part before attempting/short-circuiting this part.
        model.playbackEngine.recordSlotHttpError(slotId: 0, statusCode: nil)
        let st = model.currentState
        let companionPart = target.companionPart(at: index)
        let url = target.urls[index]
        if companionPart?.availability == .absent || url.isEmpty {
            partErrorKind = Self.classifyPlaybackError(
                partAvailability: companionPart?.availability ?? .absent,
                httpStatus: nil
            )
            openFailed = true
            isOpening = false
            phase = .failed
            return
        }
        let req = AppleModelBuilders.shared.makePlaybackRequest(
            url: url,
            userAgent: st.defaultUserAgent,
            headers: target.headers,
            allowPrivateLan: target.allowPrivateLan || SavedRecordingTarget.shouldAllowPrivateLan(
                url: url,
                dispatcharrSession: target.dispatcharrSession
            )
        )
        let startMs: KotlinLong? = {
            if let session = target.dispatcharrSession {
                if useSavedStartPos {
                    return session.startMs > 0 ? KotlinLong(value: session.startMs) : nil
                }
                return resumeAtMs > 0 ? KotlinLong(value: resumeAtMs) : nil
            }
            if useSavedStartPos && st.activeProfile.id == target.ownerProfileId {
                if let saved = model.store.getSavedWatchProgress(itemType: "recording", itemId: target.id) {
                    let offset = Int(saved.partIndex) == index
                        ? (saved.partIndex > 0 || saved.partPositionMs > 0 ? saved.partPositionMs : saved.positionMs)
                        : 0
                    return offset > 0 ? KotlinLong(value: offset) : nil
                }
                return nil
            }
            return resumeAtMs > 0 ? KotlinLong(value: resumeAtMs) : nil
        }()
        resumeClock.lastPartPositionMs = startMs?.int64Value ?? 0
        currentPosMs = resumeClock.lastPartPositionMs
        scrubPosMs = Double(currentPosMs)
        let cfg = AppleModelBuilders.shared.makeRecordingPlaybackConfig(
            recordingId: target.id,
            startPositionMs: startMs,
            engineConfig: model.store.currentEngineConfig(channelId: nil),
            aspectMode: st.singlePlayer.aspectMode
        )
        openPartTask = Task { @MainActor in
            guard !Task.isCancelled, expectedGen == openPartGeneration, !hasClosed, isPlaybackAuthorized else {
                if !hasClosed && !isPlaybackAuthorized {
                    closePlayback()
                }
                return
            }
            model.playbackEngine.setSubUseMargins(st.subUseMargins)
            let handle = model.playbackEngine.acquireSlot(slotId: 0)
            do {
                try await AppleSlotOpener.shared.openSlot(handle: handle, request: req, config: cfg)
                if expectedGen == openPartGeneration {
                    openedSlotPrepGen = model.playbackEngine.slotState(slotId: 0)?.prepGen ?? 0
                }
            } catch {
                guard !Task.isCancelled, expectedGen == openPartGeneration, !hasClosed else { return }
                openFailed = true
                phase = .failed
            }
            if expectedGen == openPartGeneration { isOpening = false }
            if !Task.isCancelled && expectedGen == openPartGeneration && !hasClosed && !isPlaybackAuthorized {
                closePlayback()
            }
        }
    }

    private func switchPart(to newIndex: Int) {
        guard newIndex >= 0 && newIndex < target.urls.count else { return }
        let previous = model.playbackEngine.acquireSlot(slotId: 0)
        let elapsed = previous.currentPositionMs()?.int64Value ?? 0
        let duration = max(elapsed, previous.durationMs()?.int64Value ?? 0)
        if duration > 0 {
            knownDurations[currentPartIndex] = duration
            if let start = knownOffsets[currentPartIndex] { knownOffsets[currentPartIndex + 1] = start + duration }
        }
        currentPartIndex = newIndex
        isPaused = false
        totalDurMs = 0
        activeAdPromptMarker = nil
        handledAdMarkerStarts.removeAll()
        openPart(index: newIndex, useSavedStartPos: false)
    }

    private func togglePlayPause() {
        guard phase != .failed else { return }
        if phase == .ended {
            // U06: Replaying from terminal EOF must reopen part 0 cleanly from 0ms.
            restartFromBeginning()
            return
        }
        let slot = model.playbackEngine.acquireSlot(slotId: 0)
        let shouldResume = model.playbackEngine.slotState(slotId: 0).map { !$0.playWhenReady } ?? isPaused
        if shouldResume {
            slot.play()
        } else {
            slot.pause()
            persistCurrentProgress()
        }
        isPaused = !shouldResume
        scheduleOsdAutoHide()
    }

    private func seekRelative(deltaMs: Int64) {
        if phase == .ended {
            guard deltaMs < 0 else { return }
            let baseMs = max(currentPosMs, max(totalDurMs, resumeClock.lastPartPositionMs))
            let resolved = SavedRecordingReplayHelper.resolvePostEofTarget(
                currentPartIndex: currentPartIndex,
                requestedPartMs: baseMs + deltaMs,
                partCount: target.urls.count,
                knownDurations: knownDurations
            )
            currentPartIndex = resolved.partIndex
            isPaused = false
            didPersistEnded = false
            openPart(index: resolved.partIndex, useSavedStartPos: false, resumeAtMs: resolved.partPositionMs)
            scheduleOsdAutoHide()
            return
        }
        let slot = model.playbackEngine.acquireSlot(slotId: 0)
        let cur = slot.currentPositionMs()?.int64Value ?? currentPosMs
        let targetMs = max(0, cur + deltaMs)
        currentPosMs = targetMs
        scrubPosMs = Double(targetMs)
        slot.seekTo(positionMs: targetMs)
        scheduleOsdAutoHide()
    }

    private func persistCurrentProgress(ended: Bool = false) {
        let handle = model.playbackEngine.acquireSlot(slotId: 0)
        let confirmedPos = handle.confirmedPositionMs()?.int64Value ?? resumeClock.lastPartPositionMs
        let dur = max(handle.durationMs()?.int64Value ?? 0, totalDurMs)
        let pos = ended && dur > 0 ? max(confirmedPos, dur) : confirmedPos
        guard pos > 0 || dur > 0 else { return }
        if dur > 0 { knownDurations[currentPartIndex] = dur }
        if let session = target.dispatcharrSession {
            model.store.saveDispatcharrProgress(
                session: session,
                positionMs: pos,
                durationMs: dur,
                ended: ended,
                restart: false
            )
            return
        }
        let totals = RecordingTimeline.progress(
            index: currentPartIndex, position: pos, partCount: target.urls.count,
            durations: knownDurations, offset: knownOffsets[currentPartIndex]
        )
        if let rec = target.recording {
            let isActive = rec.status == Recording.Companion.shared.ACTIVE
            let isLast = RecordingTimeline.isLastPart(
                index: currentPartIndex,
                partCount: target.urls.count,
                isActiveRecording: isActive
            )
            model.store.saveRecordingWatchProgress(
                recording: rec,
                positionMs: totals.position,
                durationMs: isActive ? 0 : totals.duration,
                partIndex: Int32(currentPartIndex),
                partPositionMs: pos,
                isLastPart: isLast,
                profileId: target.ownerProfileId
            )
        } else {
            let channelId = target.companionItem?.channelId ?? target.dispatcharrRecording.map { String($0.channelId) }
            let isRemoteActive = target.companionItem?.status == Recording.Companion.shared.ACTIVE
                || target.dispatcharrRecording?.status == .recording
            ApplePlaybackState.shared.saveRemotePart(
                store: model.store,
                profileId: target.ownerProfileId,
                itemId: target.id,
                title: target.title,
                channelId: channelId,
                positionMs: totals.position,
                durationMs: isRemoteActive ? 0 : totals.duration,
                partIndex: Int32(currentPartIndex),
                partPositionMs: pos,
                isLastPart: RecordingTimeline.isLastPart(
                    index: currentPartIndex,
                    partCount: target.urls.count,
                    isActiveRecording: isRemoteActive
                )
            )
        }
    }

    private func closePlayback() {
        guard !hasClosed else { return }
        hasClosed = true
        osdAutoHideTask?.cancel()
        osdAutoHideTask = nil
        openPartTask?.cancel()
        openPartTask = nil
        openPartGeneration &+= 1
        if !didPersistEnded {
            persistCurrentProgress(ended: phase == .ended)
        }
        model.playbackEngine.releaseSlot(slotId: 0)
        model.endSavedRecordingPipSession(token: pipOwnerToken)
        pipOwnerToken = nil
        onClose()
    }
}
