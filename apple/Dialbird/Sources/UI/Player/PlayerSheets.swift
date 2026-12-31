import SwiftUI
import DialbirdCore

enum PlayerSleepTimer {
    // A running timer restored from outside this view has no known preset.
    static func selection(isRunning: Bool, chosen: Int?) -> Int? {
        guard isRunning else { return 0 }
        return chosen == 0 ? nil : chosen
    }
}

/// Filter the queue against current profile rules only when the picker needs it.
/// Transport clock changes do not need to bridge or filter the entire queue.
struct PlayerEpisodePicker: View {
    @Environment(AppModel.self) private var model
    @Environment(\.dialbirdTheme) private var theme
    @Binding var panel: PlayerOverlayView.Panel?

    var body: some View {
        let sp = model.playerSlice.singlePlayer
        let episodes = model.store.getAdjacentSeriesEpisodes()
        NavigationStack {
            List {
                ForEach(episodes, id: \.episodeId) { ep in
                    let isCur = ep.isCurrent || ep.episodeId == sp.activeEpisodeId
                    Button {
                        _ = model.store.switchActiveSeriesEpisode(episodeId: ep.episodeId)
                        panel = nil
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
                    Button(model.loc("common_close")) { panel = nil }
                }
            }
        }
    }
}

/// Player modal sheets (Tracks/Options, Manual Catchup, Catchup Diagnostics, UA Recovery, Variants, Episodes, Chapters)
/// split from `PlayerOverlayView` (`A-MOD-1`, `A-MOD-2`, `A-PARITY-2`).
extension PlayerOverlayView {
    @ViewBuilder
    func tracksAndOptionsSheet(_ sp: ActivePlaybackState, state st: MainUiState) -> some View {
        let chId = sp.activeChannelId.isEmpty ? nil : sp.activeChannelId
        let currentEnginePref = chId
            .flatMap { AppleModelBuilders.shared.channelPref(state: st, channelId: $0)?.preferredEngine }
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
                                .buttonStyle(.dialbirdChoice(currentGain == pct))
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
                        panel = nil
                        model.store.retryCurrentStream(forceSoftwareDecoder: false, resumePlayback: true)
                    }
                    .buttonStyle(.bordered)
                }

                if model.isPictureAdjustmentsAvailableOnPrimarySlot || activeEngine.caseInsensitiveCompare("libmpv") == .orderedSame {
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
                            panel = nil
                            pendingDiagnostics = activeCh
                        }
                    }
                }

                // A-PARITY-2: Jellyfin streaming bitrate cap & IPTV VOD quick download inside player options.
                if sp.isJellyfinPlayback && !st.isMutationRestricted {
                    Section(model.loc("jellyfin_label")) {
                        Picker(model.loc("settings_jellyfin_max_bitrate_title"), selection: Binding(
                            get: { st.jellyfin.maxStreamingBitrateBps },
                            set: { model.store.setJellyfinMaxBitrateBps(bitrateBps: $0) }
                        )) {
                            ForEach(JellyfinBitratePresets.optionsBps, id: \.self) { bps in
                                Text(JellyfinBitratePresets.label(for: bps, model: model)).tag(bps)
                            }
                        }
                    }
                }

                if sp.isIptvVodPlayback && !st.isMutationRestricted {
                    Section(model.loc("vod_offline_downloads_title")) {
                        Button(model.loc("vod_download_btn")) {
                            _ = model.downloadActiveIptvVodItem()
                            panel = nil
                        }
                        .buttonStyle(.bordered)
                    }
                }

                playbackDiagnosticsSection()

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
                                        panel = nil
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
                                    ForEach(DialbirdTheme.pgsBrightnessPresets, id: \.self) { pct in
                                        Button("\(pct)%") {
                                            model.store.setPgsHdrBrightnessPercent(percent: Int32(pct))
                                        }
                                        .buttonStyle(.dialbirdChoice(st.pgsHdrBrightnessPercent == Int32(pct)))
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
                               let part = activePlexPart(for: plexTarget),
                               // A-MOD-2 #7: Delegate Plex track->stream matching to shared KMP PlexTrackMatcher.
                               let matched = AppleModelBuilders.shared.matchPlexStream(
                                   item: plexTarget.item,
                                   part: part,
                                   track: track,
                                   options: sp.audioTracks,
                                   subtitles: false
                               ) {
                                Task {
                                    _ = await model.persistSelectedPartStreams(
                                        partId: part.id,
                                        audioStreamId: matched.id,
                                        subtitleStreamId: nil,
                                        allParts: false
                                    )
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
                    Button {
                        model.store.selectSubtitleTrack(option: nil)
                        if sp.isPlexPlayback,
                           let plexTarget = model.store.activeTarget as? ActivePlaybackTargetPlexItemTarget,
                           let part = activePlexPart(for: plexTarget) {
                            Task {
                                _ = await model.persistSelectedPartStreams(
                                    partId: part.id,
                                    audioStreamId: nil,
                                    subtitleStreamId: 0,
                                    allParts: false
                                )
                            }
                        }
                    } label: {
                        HStack {
                            Text(model.loc("player_captions_off_disable"))
                            Spacer()
                            if !sp.subtitleTracks.contains(where: \.isSelected) { Image(systemName: "checkmark") }
                        }
                    }
                    ForEach(sp.subtitleTracks, id: \.trackId) { track in
                        Button {
                            model.store.selectSubtitleTrack(option: track)
                            if sp.isPlexPlayback,
                               let plexTarget = model.store.activeTarget as? ActivePlaybackTargetPlexItemTarget,
                               let part = activePlexPart(for: plexTarget),
                               let matched = AppleModelBuilders.shared.matchPlexStream(
                                   item: plexTarget.item,
                                   part: part,
                                   track: track,
                                   options: sp.subtitleTracks,
                                   subtitles: true
                               ) {
                                Task {
                                    _ = await model.persistSelectedPartStreams(
                                        partId: part.id,
                                        audioStreamId: nil,
                                        subtitleStreamId: matched.id,
                                        allParts: false
                                    )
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
                            panel = nil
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
                    DialbirdShelf {
                        HStack(spacing: 8) {
                            ForEach([0, 15, 30, 60, 90], id: \.self) { mins in
                                Button(mins == 0 ? model.loc("common_off") : model.loc("common_minutes_short", Int64(mins))) {
                                    model.store.setSleepTimerMinutes(minutes: mins == 0 ? nil : KotlinInt(value: Int32(mins)))
                                    sleepTimerSelection = mins
                                }
                                .buttonStyle(.dialbirdChoice(sleepTimerSelection == mins))
                                .accessibilityAddTraits(sleepTimerSelection == mins ? .isSelected : [])
                            }
                        }
                    }
                    .task {
                        for await deadline in model.store.sleepTimerEndsAtMs {
                            guard !Task.isCancelled else { break }
                            sleepTimerSelection = PlayerSleepTimer.selection(
                                isRunning: deadline != nil,
                                chosen: sleepTimerSelection
                            )
                        }
                    }
                }
            }
            .navigationTitle(model.loc("common_options"))
            .toolbar {
                ToolbarItem(placement: .confirmationAction) {
                    Button(model.loc("common_done")) { panel = nil }
                }
            }
        }
    }

    @ViewBuilder
    func manualCatchupSheet(channel: ChannelEntity, state st: MainUiState) -> some View {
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
                                    panel = nil
                                    model.playManualCatchup(channel: channel, startEpochSec: startSec, durationMinutes: 120)
                                }
                                .buttonStyle(.dialbirdPrimary)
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
                        panel = nil
                        model.playManualCatchup(channel: channel, startEpochSec: targetEpochSec, durationMinutes: 120)
                    }
                    .buttonStyle(.dialbirdPrimary)
                }

                Section(model.loc("catchup_diagnostics_section")) {
                    Button(model.loc("catchup_test_btn")) {
                        panel = nil
                        pendingDiagnostics = channel
                    }
                }
            }
            .navigationTitle(model.loc("catchup_go_back_to_title"))
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button(model.loc("common_close")) { panel = nil }
                }
            }
        }
    }

    @ViewBuilder
    func catchupDiagnosticsSheet(_ diag: CatchupDiagnosticsState) -> some View {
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
                            .foregroundStyle(theme.error)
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
    private func playbackDiagnosticsSection() -> some View {
        let diag = model.playbackDiagnosticsSlice
        let route = diag.routeSummary
        let effectiveTiming: TuneTimingBreakdown? = route?.tuneTiming
            ?? model.playerSlice.tuneTiming
            ?? (model.playbackEngine.hasSlot(slotId: 0) ? model.playbackEngine.acquireSlot(slotId: 0).tuneTimingBreakdown() : nil)
        let timingSummary = ApplePlaybackDiagnosticsFormatter.tuneTimingSummary(effectiveTiming)
        let hasDetails = !diag.viewerExplanation.isEmpty
            || route != nil
            || timingSummary != nil
            || !diag.recoveryEvents.isEmpty
        if hasDetails {
            Section(model.loc("player_diag_section_title")) {
                if !diag.viewerExplanation.isEmpty {
                    Text(diag.viewerExplanation)
                        .font(DialbirdTheme.font(12, weight: .semibold))
                }
                if let route {
                    diagnosticRow(model.loc("player_diag_route_tier"), value: route.routeTier.name)
                    let declaredMethod = route.confirmedMethod.isEmpty ? route.serverDeclaredMethod : route.confirmedMethod
                    if !route.requestedMethod.isEmpty || !declaredMethod.isEmpty {
                        let methodText = route.requestedMethod.isEmpty
                            ? declaredMethod
                            : (declaredMethod.isEmpty || declaredMethod == route.requestedMethod
                                ? route.requestedMethod
                                : "\(route.requestedMethod) → \(declaredMethod)")
                        diagnosticRow(model.loc("player_diag_method"), value: methodText)
                    }
                    if let evidence = route.conversionEvidence {
                        let labelKey = ApplePlaybackDiagnosticsFormatter.conversionLabelKey(for: evidence) ?? "player_diag_conversion_unverified"
                        diagnosticRow(model.loc("player_diag_conversion_evidence"), value: model.loc(labelKey))
                    }
                    let videoCodec = ApplePlaybackDiagnosticsFormatter.observedVideoCodecText(route: route) ?? ""
                    if !videoCodec.isEmpty || !route.confirmedAudioCodec.isEmpty {
                        let codecs = [videoCodec, route.confirmedAudioCodec]
                            .filter { !$0.isEmpty }
                            .joined(separator: " · ")
                        diagnosticRow(model.loc("player_diag_codecs"), value: codecs)
                    }
                    if !route.conversionReason.isEmpty && route.conversionEvidence != .unknown {
                        Text(route.conversionReason)
                            .font(DialbirdTheme.font(12))
                            .foregroundStyle(.secondary)
                    }
                    if !route.unavailableSubtitleNote.isEmpty {
                        Text(route.unavailableSubtitleNote)
                            .font(DialbirdTheme.font(12))
                            .foregroundStyle(.secondary)
                    }
                }
                if let timingSummary {
                    diagnosticRow(model.loc("player_diag_tune_timing"), value: timingSummary)
                }
                if !diag.recoveryEvents.isEmpty {
                    VStack(alignment: .leading, spacing: 4) {
                        Text(model.loc("player_diag_recovery_events"))
                            .font(DialbirdTheme.font(12, weight: .semibold))
                        ForEach(Array(diag.recoveryEvents.suffix(5).enumerated()), id: \.offset) { _, ev in
                            let countTag = ev.repeatCount > 1 ? " ×\(ev.repeatCount)" : ""
                            let detailTag = ev.detailCode.isEmpty ? "" : " (\(ev.detailCode))"
                            Text("• \(ev.action.name)\(countTag)\(detailTag)")
                                .font(.caption.monospaced())
                                .foregroundStyle(.secondary)
                        }
                    }
                }
                #if !os(tvOS)
                Button(model.loc("player_copy_playback_details")) {
                    model.copyRedactedDiagnosticsToClipboard()
                }
                .buttonStyle(.bordered)
                #endif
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

    @ViewBuilder
    func userAgentRecoverySheet(state st: MainUiState) -> some View {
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
                get: { pendingDefaultAgent != nil },
                set: { if !$0 { pendingDefaultAgent = nil } }
            ), presenting: pendingDefaultAgent) { agent in
                Button(model.loc("common_confirm")) {
                    panel = nil
                    guard !model.currentState.isMutationRestricted else {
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
                    Button(model.loc("common_close")) { panel = nil }
                }
            }
        }
    }

    func activePlexPart(for plexTarget: ActivePlaybackTargetPlexItemTarget) -> PlexMediaPart? {
        let preferredPartId = plexTarget.plan.activePartId?.int64Value
            ?? model.selectedPlexPartId(ratingKey: plexTarget.item.ratingKey)
        let allParts = plexTarget.item.media.flatMap { $0.parts }
        if let preferredPartId, let matched = allParts.first(where: { $0.id == preferredPartId }) {
            return matched
        }
        return plexTarget.item.primaryPart
    }

    @ViewBuilder
    func streamVariantsSheet(_ sp: ActivePlaybackState) -> some View {
        NavigationStack {
            List {
                ForEach(sp.streamVariants, id: \.variantId) { variant in
                    let isCurrent = variant.variantId == sp.activeStreamVariantId || variant.channelId == sp.activeChannelId
                    Button {
                        _ = model.store.switchActiveChannelStreamVariant(variantKeyOrUrl: variant.variantId)
                        panel = nil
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
                    Button(model.loc("common_close")) { panel = nil }
                }
            }
        }
    }

    @ViewBuilder
    func chaptersSheet(_ sp: ActivePlaybackState) -> some View {
        NavigationStack {
            List {
                ForEach(sp.jellyfinChapters, id: \.index) { ch in
                    Button {
                        currentPosMs = ch.startMs
                        model.store.seekToSinglePlayer(positionMs: ch.startMs)
                        panel = nil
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
                    Button(model.loc("common_close")) { panel = nil }
                }
            }
        }
    }
}

@ViewBuilder
func pictureIntControl(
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
func pictureSharpenControl(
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
