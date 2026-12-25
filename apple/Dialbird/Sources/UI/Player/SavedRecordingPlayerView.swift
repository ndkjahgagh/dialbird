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

/// Unified DVR recording player reusing shared `PlayerTimelineScrubber`, `PlayerStatsOverlayView`,
/// `AirPlayRoutePickerRepresentable`, audio/subtitle track sheet, aspect-mode toggle, and auto-hiding
/// overlay chrome (`A-MOD-2` #3, `A-BUG-5`).
struct SavedRecordingPlayerSheet: View {
    private enum PlayerFocusTarget: Hashable {
        case playPause
        case videoSurface
        case skipCommercial
        case retry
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
    @State private var openFailed = false
    @State private var lastPartPositionMs: Int64 = 0
    @State private var didPersistEnded = false
    #if os(tvOS)
    @FocusState private var focusedArea: PlayerFocusTarget?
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
            if !showControls && phase != .failed {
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

            if showControls || phase == .failed {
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
                                onFocusActivity: { scheduleOsdAutoHide() }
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

            if st.showStatsForNerds, model.playbackEngine.hasSlot(slotId: 0) {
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
                .padding(.top, showControls ? 86 : 20)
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
                        .buttonStyle(.borderedProminent)
                        .tint(dark.accent)
                        #if os(tvOS)
                        .focused($focusedArea, equals: .skipCommercial)
                        .onAppear { focusedArea = .skipCommercial }
                        .onDisappear { if phase != .failed { focusedArea = .videoSurface } }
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
        .overlay(alignment: .bottom) { toastOverlay }
        .sheet(isPresented: $showTracksSheet) {
            recordingTracksSheet
        }
        .task(id: currentPartIndex) {
            let markers = currentPartAdMarkers
            while !Task.isCancelled && !hasClosed {
                try? await Task.sleep(nanoseconds: 500_000_000)
                guard !Task.isCancelled && !hasClosed else { break }
                let slotState = model.playbackEngine.slotState(slotId: 0)
                let current = SavedRecordingPlaybackPhase.resolve(
                    status: slotState?.status,
                    isBuffering: slotState?.isBuffering ?? false,
                    isOpening: isOpening,
                    openFailed: openFailed
                )
                if phase != current { phase = current }
                if let next = current.nextPart(after: currentPartIndex, partCount: target.urls.count) {
                    switchPart(to: next)
                    break
                }
                if current == .ended && !didPersistEnded && target.dispatcharrSession != nil {
                    didPersistEnded = true
                    persistCurrentProgress(ended: true)
                }
                if current == .failed {
                    activeAdPromptMarker = nil
                    continue
                }
                let slot = model.playbackEngine.acquireSlot(slotId: 0)
                let pos = slot.currentPositionMs()?.int64Value ?? 0
                let dur = slot.durationMs()?.int64Value ?? 0
                if current == .playing && pos > 0 {
                    lastPartPositionMs = pos
                }
                if showControls || isScrubbing {
                    if dur > 0 && totalDurMs != dur { totalDurMs = dur }
                    if !isScrubbing && currentPosMs != pos {
                        currentPosMs = pos
                        scrubPosMs = Double(pos)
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
            if !open { scheduleOsdAutoHide() }
        }
        .onAppear {
            guard isPlaybackAuthorized else {
                closePlayback()
                return
            }
            model.store.setSavedRecordingOpen(open: true)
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
                if newScenePhase == .background && !isPaused {
                    isPaused = true
                }
            }
        }
        #if os(tvOS)
        .onPlayPauseCommand {
            togglePlayPause()
        }
        .onExitCommand {
            if showControls && phase != .failed {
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
            Image(systemName: "chevron.left.circle.fill")
                .font(.system(size: 26))
                .foregroundStyle(dark.overlayText)
        }
        .accessibilityLabel(model.loc("common_close"))
        .buttonStyle(.dialbirdFocus(cornerRadius: 16))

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
        if st.supportsHandheldPip && model.playbackEngine.canStartPictureInPicture(slotId: 0) {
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
                .frame(width: 32, height: 32)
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
        #endif

        Button {
            seekRelative(deltaMs: -15_000)
        } label: {
            DialbirdPill(title: "-15s", icon: "gobackward.15")
        }
        .buttonStyle(.dialbirdPillFocus)

        let jumpSec = Int64(max(15, st.commercialJumpSec))
        Button {
            seekRelative(deltaMs: jumpSec * 1_000)
        } label: {
            DialbirdPill(title: "+\(jumpSec)s", icon: "goforward.30")
        }
        .buttonStyle(.dialbirdPillFocus)

        if target.urls.count > 1 {
            if currentPartIndex > 0 {
                Button {
                    switchPart(to: currentPartIndex - 1)
                } label: {
                    DialbirdPill(title: model.loc("common_back"), icon: "backward.end")
                }
                .buttonStyle(.dialbirdPillFocus)
            }
            if currentPartIndex + 1 < target.urls.count {
                Button {
                    switchPart(to: currentPartIndex + 1)
                } label: {
                    DialbirdPill(title: model.loc("common_continue"), icon: "forward.end")
                }
                .buttonStyle(.dialbirdPillFocus)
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

        Button {
            showTracksSheet = true
        } label: {
            DialbirdPill(title: model.loc("player_audio_tracks"), icon: "captions.bubble")
        }
        .buttonStyle(.dialbirdPillFocus)

        Button {
            scheduleOsdAutoHide()
            model.store.toggleStatsForNerds()
        } label: {
            DialbirdPill(title: model.loc("player_stats_for_nerds"), isSelected: st.showStatsForNerds, icon: "chart.bar")
        }
        .buttonStyle(.dialbirdPillFocus)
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
                    Button(model.loc("player_captions_off_disable")) {
                        model.playbackEngine.acquireSlot(slotId: 0).selectTrack(type: .text, trackId: nil)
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
        }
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
        return VStack(alignment: .leading, spacing: 12) {
            Text(model.loc("recordings_decode_error_title"))
                .font(DialbirdTheme.font(16, weight: .bold))
                .foregroundStyle(dark.overlayText)
            Text(model.loc("recordings_decode_error_body"))
                .font(DialbirdTheme.font(13))
                .foregroundStyle(dark.overlayTextMuted)
            HStack(spacing: 10) {
                Button {
                    retryCurrentPart()
                } label: {
                    Text(model.loc("common_retry"))
                        .foregroundStyle(dark.onAccent)
                }
                .buttonStyle(.borderedProminent)
                .tint(dark.accent)
                #if os(tvOS)
                .focused($focusedArea, equals: .retry)
                .onAppear { focusedArea = .retry }
                .onDisappear { focusedArea = .videoSurface }
                #endif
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
        guard showControls, !isPaused, !isScrubbing, !showTracksSheet, phase != .failed else { return }
        osdAutoHideTask = Task { @MainActor in
            try? await Task.sleep(nanoseconds: 5_000_000_000)
            guard !Task.isCancelled, showControls, !isPaused, !isScrubbing, !showTracksSheet, phase != .failed else { return }
            withAnimation(.easeOut(duration: 0.25)) {
                showControls = false
            }
        }
    }

    private func commitScrub() {
        let targetMs = Int64(scrubPosMs)
        isScrubbing = false
        currentPosMs = targetMs
        model.playbackEngine.acquireSlot(slotId: 0).seekTo(positionMs: targetMs)
        scheduleOsdAutoHide()
    }

    private func retryCurrentPart() {
        isPaused = false
        openPart(index: currentPartIndex, useSavedStartPos: false, resumeAtMs: lastPartPositionMs)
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
        openFailed = false
        didPersistEnded = false
        phase = .loading
        let st = model.currentState
        let url = target.urls[index]
        let req = AppleModelBuilders.shared.makePlaybackRequest(
            url: url,
            userAgent: st.defaultUserAgent,
            headers: target.headers,
            allowPrivateLan: URL(string: url).map { AppleStreamSecurity.isPrivateOrLanUrl($0) } ?? false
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
        lastPartPositionMs = startMs?.int64Value ?? 0
        currentPosMs = lastPartPositionMs
        scrubPosMs = Double(lastPartPositionMs)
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
            let handle = model.playbackEngine.acquireSlot(slotId: 0)
            do {
                try await AppleSlotOpener.shared.openSlot(handle: handle, request: req, config: cfg)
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
        let slot = model.playbackEngine.acquireSlot(slotId: 0)
        if isPaused {
            slot.play()
        } else {
            slot.pause()
            persistCurrentProgress()
        }
        isPaused.toggle()
        scheduleOsdAutoHide()
    }

    private func seekRelative(deltaMs: Int64) {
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
        let pos = handle.currentPositionMs()?.int64Value ?? 0
        let dur = handle.durationMs()?.int64Value ?? 0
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
        persistCurrentProgress(ended: phase == .ended)
        model.playbackEngine.releaseSlot(slotId: 0)
        model.store.setSavedRecordingOpen(open: false)
        onClose()
    }
}
