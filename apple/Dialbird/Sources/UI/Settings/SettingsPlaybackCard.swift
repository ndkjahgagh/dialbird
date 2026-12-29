import SwiftUI
import DialbirdCore

/// Appearance, Playback, Audio, and Captions Styling cards split from `SettingsView` (`A-MOD-1`, `A-PARITY-2`).
extension SettingsView {
    private static let vodLanguageChoices: [(code: String, label: String)] = [
        ("", "Auto"),
        ("en", "English"),
        ("es", "Español"),
        ("fr", "Français"),
        ("de", "Deutsch"),
        ("it", "Italiano"),
        ("pt", "Português"),
        ("ja", "日本語"),
        ("ko", "한국어"),
        ("zh", "中文"),
        ("ar", "العربية"),
        ("hi", "हिन्दी"),
    ]

    @ViewBuilder
    func appearanceAndLanguageCard(_ st: MainUiState) -> some View {
        settingsCard(model.loc("settings_theme_mode")) {
            let appearanceChoice: AppleAppearanceChoice = {
                switch st.themeMode {
                case .light: return .light
                case .darkOled: return .dark
                case .system, .scheduled: return .auto
                default: return .auto
                }
            }()
            Picker(model.loc("settings_theme_mode"), selection: Binding(
                get: { appearanceChoice },
                set: { choice in
                    switch choice {
                    case .light:
                        model.setThemeMode(.light)
                    case .dark:
                        model.setThemeMode(.darkOled)
                    case .auto:
                        if st.themeMode != .system && st.themeMode != .scheduled {
                            model.setThemeMode(.system)
                        }
                    }
                }
            )) {
                Text(model.loc("theme_clubhouse_light")).tag(AppleAppearanceChoice.light)
                Text(model.loc("theme_dark_oled")).tag(AppleAppearanceChoice.dark)
                Text(model.loc("common_auto")).tag(AppleAppearanceChoice.auto)
            }
            .pickerStyle(.segmented)

            if appearanceChoice == .auto {
                Picker(model.loc("common_auto"), selection: Binding(
                    get: { st.themeMode == .scheduled ? AppThemeMode.scheduled : AppThemeMode.system },
                    set: { model.setThemeMode($0) }
                )) {
                    Text(model.loc("theme_follow_system")).tag(AppThemeMode.system)
                    Text(model.loc("theme_scheduled")).tag(AppThemeMode.scheduled)
                }
                .pickerStyle(.segmented)

                if st.themeMode == .scheduled {
                    let activeTz = DialbirdTimeFormatter.resolvedTimeZone(
                        useDeviceLocal: st.useDeviceLocalTimezone,
                        manualId: st.manualTimezoneId
                    )
                    Text(
                        st.useDeviceLocalTimezone
                            ? model.loc("settings_using_device_tz", activeTz.identifier)
                            : model.loc("settings_using_manual_tz", st.manualTimezoneId.isEmpty ? activeTz.identifier : st.manualTimezoneId)
                    )
                    .font(DialbirdTheme.font(11))
                    .foregroundStyle(theme.textMuted)

                    scheduleTimeControlRow(
                        label: model.loc("settings_light_mode_start", Self.formatMinuteOfDay(Int(st.themeLightStartMin), use24Hour: st.use24HourTime, locale: model.activeLocale)),
                        onStep: { delta in
                            let next = DialbirdTheme.adjustedScheduleMinute(
                                candidate: Int(st.themeLightStartMin) + delta,
                                delta: delta,
                                otherBoundary: Int(st.themeDarkStartMin)
                            )
                            model.setThemeLightStartMin(next)
                        }
                    )

                    scheduleTimeControlRow(
                        label: model.loc("settings_oled_dark_start", Self.formatMinuteOfDay(Int(st.themeDarkStartMin), use24Hour: st.use24HourTime, locale: model.activeLocale)),
                        onStep: { delta in
                            let next = DialbirdTheme.adjustedScheduleMinute(
                                candidate: Int(st.themeDarkStartMin) + delta,
                                delta: delta,
                                otherBoundary: Int(st.themeLightStartMin)
                            )
                            model.setThemeDarkStartMin(next)
                        }
                    )
                }
            }

            VStack(alignment: .leading, spacing: 6) {
                Text(model.loc("common_language"))
                    .font(DialbirdTheme.font(13, weight: .semibold))
                    .foregroundStyle(theme.textPrimary)
                ScrollView(.horizontal, showsIndicators: false) {
                    HStack(spacing: 8) {
                        ForEach(languages) { lang in
                            Button {
                                model.store.setAppLanguage(tag: lang.tag)
                            } label: {
                                DialbirdPill(title: lang.nativeName, isSelected: st.appLanguageTag == lang.tag)
                            }
                            .buttonStyle(.dialbirdPillFocus)
                        }
                    }
                }
            }
        }
        .disabled(st.isMutationRestricted)
    }

    @ViewBuilder
    func playbackSettingsCard(_ st: MainUiState) -> some View {
        settingsCard(model.loc("settings_playback_title")) {
            Text(model.loc("settings_playback_subtitle"))
                .font(DialbirdTheme.font(12))
                .foregroundStyle(theme.textMuted)

            Picker(model.loc("settings_global_engine_title"), selection: Binding(
                get: { st.playbackEnginePreference },
                set: { model.setPlaybackEnginePreference($0) }
            )) {
                Text(model.loc("settings_engine_auto")).tag(PlaybackEnginePreference.auto)
                Text(model.loc("settings_engine_primary")).tag(PlaybackEnginePreference.primary)
                Text(model.loc("settings_engine_compatibility")).tag(PlaybackEnginePreference.compatibility)
            }
            .pickerStyle(.segmented)

            VStack(alignment: .leading, spacing: 6) {
                Text(model.loc("settings_decoder_title"))
                    .font(DialbirdTheme.font(13, weight: .semibold))
                    .foregroundStyle(theme.textPrimary)
                Picker(model.loc("settings_decoder_title"), selection: Binding(
                    get: { st.videoDecoderMode },
                    set: { model.setVideoDecoderMode($0) }
                )) {
                    Text(model.loc("player_decoder_hardware")).tag(VideoDecoderMode.hardware)
                    Text(model.loc("player_decoder_software")).tag(VideoDecoderMode.software)
                }
                .pickerStyle(.segmented)
            }

            #if os(tvOS)
            afrSettingsBlock(st)
            #endif

            VStack(alignment: .leading, spacing: 6) {
                Text(model.loc("settings_live_buffer_title"))
                    .font(DialbirdTheme.font(13, weight: .semibold))
                    .foregroundStyle(theme.textPrimary)
                ScrollView(.horizontal, showsIndicators: false) {
                    HStack(spacing: 8) {
                        ForEach(
                            [
                                (LiveBufferProfile.fastZap, "player_buffer_fast_zap"),
                                (LiveBufferProfile.normal, "player_buffer_normal"),
                                (LiveBufferProfile.large, "player_buffer_large"),
                                (LiveBufferProfile.extraLarge, "player_buffer_extra_large"),
                            ],
                            id: \.1
                        ) { entry in
                            Button {
                                model.setLiveBufferProfile(entry.0)
                            } label: {
                                DialbirdPill(title: model.loc(entry.1), isSelected: st.liveBufferProfile == entry.0)
                            }
                            .buttonStyle(.dialbirdPillFocus)
                        }
                    }
                }
            }

            VStack(alignment: .leading, spacing: 6) {
                Text(model.loc("settings_timeshift_title"))
                    .font(DialbirdTheme.font(13, weight: .semibold))
                    .foregroundStyle(theme.textPrimary)
                Text(model.loc("settings_timeshift_subtitle"))
                    .font(DialbirdTheme.font(11))
                    .foregroundStyle(theme.textMuted)
                ScrollView(.horizontal, showsIndicators: false) {
                    HStack(spacing: 8) {
                        ForEach([0, 30, 120], id: \.self) { sec in
                            let label: String = {
                                if sec == 0 { return model.loc("common_off") }
                                if sec < 60 { return model.loc("common_seconds_short", Int64(sec)) }
                                return model.loc("common_minutes_label", Int64(sec / 60))
                            }()
                            Button {
                                model.setLiveTimeshiftSeconds(sec)
                            } label: {
                                DialbirdPill(title: label, isSelected: Int(st.liveTimeshiftSec) == sec)
                            }
                            .buttonStyle(.dialbirdPillFocus)
                        }
                    }
                }
            }

            VStack(alignment: .leading, spacing: 6) {
                Text(model.loc("settings_abr_title"))
                    .font(DialbirdTheme.font(13, weight: .semibold))
                    .foregroundStyle(theme.textPrimary)
                Picker(model.loc("settings_abr_title"), selection: Binding(
                    get: { st.abrPolicy },
                    set: { model.store.setAbrPolicy(policy: $0) }
                )) {
                    Text(model.loc("player_abr_auto")).tag(AbrPolicy.autoAbr)
                    Text(model.loc("player_abr_force_max")).tag(AbrPolicy.forceMax)
                }
                .pickerStyle(.segmented)
            }

            Divider().overlay(theme.cardDivider)

            multiViewAndUserAgentBlock(st)

            Divider().overlay(theme.cardDivider)

            playbackTogglesAndThresholdsBlock(st)

            Divider().overlay(theme.cardDivider)

            // A-PARITY-2: Default VOD Audio & Subtitle languages.
            VStack(alignment: .leading, spacing: 6) {
                Text(model.loc("settings_preferred_vod_audio_title"))
                    .font(DialbirdTheme.font(13, weight: .semibold))
                    .foregroundStyle(theme.textPrimary)
                ScrollView(.horizontal, showsIndicators: false) {
                    HStack(spacing: 8) {
                        ForEach(Self.vodLanguageChoices, id: \.code) { choice in
                            Button {
                                model.store.setPreferredVodAudioLang(langCode: choice.code)
                            } label: {
                                DialbirdPill(
                                    title: choice.code.isEmpty ? model.loc("common_auto") : choice.label,
                                    isSelected: st.preferredVodAudioLang.caseInsensitiveCompare(choice.code) == .orderedSame
                                )
                            }
                            .buttonStyle(.dialbirdPillFocus)
                        }
                    }
                }
            }

            VStack(alignment: .leading, spacing: 6) {
                Text(model.loc("settings_preferred_vod_subtitle_title"))
                    .font(DialbirdTheme.font(13, weight: .semibold))
                    .foregroundStyle(theme.textPrimary)
                ScrollView(.horizontal, showsIndicators: false) {
                    HStack(spacing: 8) {
                        ForEach(Self.vodLanguageChoices, id: \.code) { choice in
                            Button {
                                model.store.setPreferredVodSubtitleLang(langCode: choice.code)
                            } label: {
                                DialbirdPill(
                                    title: choice.code.isEmpty ? model.loc("common_auto") : choice.label,
                                    isSelected: st.preferredVodSubtitleLang.caseInsensitiveCompare(choice.code) == .orderedSame
                                )
                            }
                            .buttonStyle(.dialbirdPillFocus)
                        }
                    }
                }
            }

            Divider().overlay(theme.cardDivider)

            Toggle(model.loc("settings_strict_https_title"), isOn: Binding(
                get: { st.strictHttpsCredentials },
                set: { model.store.setStrictHttpsCredentials(enabled: $0) }
            ))
            .foregroundStyle(theme.textPrimary)
            Text(model.loc("settings_strict_https_subtitle"))
                .font(DialbirdTheme.font(11))
                .foregroundStyle(theme.textMuted)

            Toggle(model.loc("settings_doh_title"), isOn: Binding(
                get: { st.dohEnabled },
                set: { model.store.setDohSettings(enabled: $0, provider: st.dohProvider) }
            ))
            .foregroundStyle(theme.textPrimary)

            Text(model.loc("apple_doh_playback_notice"))
                .font(DialbirdTheme.font(11))
                .foregroundStyle(theme.textMuted)

            if st.dohEnabled {
                Picker(model.loc("settings_doh_provider"), selection: Binding(
                    get: { st.dohProvider },
                    set: { model.store.setDohSettings(enabled: st.dohEnabled, provider: $0) }
                )) {
                    Text(DohProvider.cloudflare.displayName).tag(DohProvider.cloudflare)
                    Text(DohProvider.quad9.displayName).tag(DohProvider.quad9)
                    Text(DohProvider.google.displayName).tag(DohProvider.google)
                }
                .pickerStyle(.segmented)
            }
        }
        .disabled(st.isMutationRestricted)
    }

    #if os(tvOS)
    @ViewBuilder
    private func afrSettingsBlock(_ st: MainUiState) -> some View {
        VStack(alignment: .leading, spacing: 6) {
            Text(model.loc("settings_afr_title"))
                .font(DialbirdTheme.font(13, weight: .semibold))
                .foregroundStyle(theme.textPrimary)
            Text(model.loc("settings_afr_subtitle"))
                .font(DialbirdTheme.font(11))
                .foregroundStyle(theme.textMuted)
            Picker(model.loc("settings_afr_title"), selection: Binding(
                get: { st.afrMode },
                set: { model.setAfrMode($0) }
            )) {
                Text(model.loc("player_afr_off")).tag(AfrMode.off)
                Text(model.loc("player_afr_seamless_only")).tag(AfrMode.seamlessOnly)
                Text(model.loc("player_afr_always_match")).tag(AfrMode.alwaysMatch)
            }
            .pickerStyle(.segmented)
        }

        if st.afrMode != .off {
            VStack(alignment: .leading, spacing: 6) {
                Text(model.loc("settings_afr_scope_title"))
                    .font(DialbirdTheme.font(13, weight: .semibold))
                    .foregroundStyle(theme.textPrimary)
                Text(model.loc("settings_afr_scope_subtitle"))
                    .font(DialbirdTheme.font(11))
                    .foregroundStyle(theme.textMuted)
                Picker(model.loc("settings_afr_scope_title"), selection: Binding(
                    get: { st.afrScope },
                    set: { model.setAfrScope($0) }
                )) {
                    Text(model.loc("settings_afr_scope_all")).tag(AfrScope.all)
                    Text(model.loc("settings_afr_scope_vod_only")).tag(AfrScope.vodOnly)
                    Text(model.loc("settings_afr_scope_live_only")).tag(AfrScope.liveOnly)
                }
                .pickerStyle(.segmented)
            }
        }

        if st.afrMode != .off {
            VStack(alignment: .leading, spacing: 6) {
                Text(model.loc("settings_afr_delay_title"))
                    .font(DialbirdTheme.font(13, weight: .semibold))
                    .foregroundStyle(theme.textPrimary)
                Text(model.loc("settings_afr_delay_subtitle"))
                    .font(DialbirdTheme.font(11))
                    .foregroundStyle(theme.textMuted)
                ScrollView(.horizontal, showsIndicators: false) {
                    HStack(spacing: 8) {
                        ForEach([0, 1000, 2000, 3000], id: \.self) { ms in
                            Button {
                                model.setAfrSwitchDelayMs(ms)
                            } label: {
                                DialbirdPill(
                                    title: ms == 0 ? model.loc("common_auto") : model.loc("common_seconds_short", Int64(ms / 1000)),
                                    isSelected: Int(st.afrSwitchDelayMs) == ms
                                )
                            }
                            .buttonStyle(.dialbirdPillFocus)
                        }
                    }
                }
            }
        }
        }
    #endif

    @ViewBuilder
    private func multiViewAndUserAgentBlock(_ st: MainUiState) -> some View {
        let mvBudget = st.multiViewBudget
        let recCap = Int64(model.store.recommendedMultiViewDecoderCap)
        VStack(alignment: .leading, spacing: 6) {
            Text(model.loc("settings_mv_cap_title", recCap))
                .font(DialbirdTheme.font(13, weight: .semibold))
                .foregroundStyle(theme.textPrimary)
            Text(model.loc(
                "settings_mv_cap_subtitle",
                Int64(mvBudget.sourceConnectionSum),
                Int64(mvBudget.deviceDecoderCap),
                Int64(mvBudget.maxConcurrentTiles),
                model.loc(mvBudget.isMultiViewSupported ? "settings_mv_unlocked" : "settings_mv_requires_two")
            ))
            .font(DialbirdTheme.font(11))
            .foregroundStyle(theme.textMuted)
            ScrollView(.horizontal, showsIndicators: false) {
                HStack(spacing: 8) {
                    ForEach([1, 2, 3, 4], id: \.self) { cap in
                        Button {
                            model.store.setMultiViewDecoderCap(cap: Int32(cap))
                        } label: {
                            DialbirdPill(
                                title: model.loc("settings_mv_decoders_pill", Int64(cap)),
                                isSelected: Int(st.multiViewDecoderCap) == cap
                            )
                        }
                        .buttonStyle(.dialbirdPillFocus)
                    }
                }
            }
        }

        Toggle(model.loc("settings_mv_smart_scaling_title"), isOn: Binding(
            get: { st.multiViewSmartScaling },
            set: { model.store.setMultiViewSmartScaling(enabled: $0) }
        ))
        .foregroundStyle(theme.textPrimary)
        Text(model.loc("settings_mv_smart_scaling_subtitle"))
            .font(DialbirdTheme.font(11))
            .foregroundStyle(theme.textMuted)

        Text(model.loc("settings_default_ua_label"))
            .font(DialbirdTheme.font(13, weight: .semibold))
            .foregroundStyle(theme.textPrimary)
        DialbirdShelf {
            HStack(spacing: 8) {
                ForEach(UserAgentPresets.shared.PRESETS, id: \.id) { preset in
                    Button {
                        model.store.setDefaultUserAgent(ua: preset.userAgent)
                    } label: {
                        DialbirdPill(title: preset.label, isSelected: st.defaultUserAgent == preset.userAgent)
                    }
                    .buttonStyle(.dialbirdPillFocus)
                }
            }
        }
    }

    @ViewBuilder
    private func playbackTogglesAndThresholdsBlock(_ st: MainUiState) -> some View {
        Toggle(model.loc("settings_auto_play_next_title"), isOn: Binding(
            get: { st.autoPlayNextEpisode },
            set: { model.store.setAutoPlayNextEpisode(enabled: $0) }
        ))
        .foregroundStyle(theme.textPrimary)
        Text(model.loc("settings_auto_play_next_subtitle"))
            .font(DialbirdTheme.font(11))
            .foregroundStyle(theme.textMuted)

        Toggle(model.loc("player_stats_for_nerds"), isOn: Binding(
            get: { st.showStatsForNerds },
            set: { model.store.setShowStatsForNerds(show: $0) }
        ))
        .foregroundStyle(theme.textPrimary)
        Text(model.loc("settings_stats_subtitle"))
            .font(DialbirdTheme.font(11))
            .foregroundStyle(theme.textMuted)

        Toggle(model.loc("settings_show_format_badges"), isOn: Binding(
            get: { st.showFormatBadges },
            set: { model.store.setShowFormatBadges(enabled: $0) }
        ))
        .foregroundStyle(theme.textPrimary)
        Text(model.loc("settings_show_format_badges_sub"))
            .font(DialbirdTheme.font(11))
            .foregroundStyle(theme.textMuted)

        Toggle(model.loc("settings_sub_use_margins"), isOn: Binding(
            get: { st.subUseMargins },
            set: { model.store.setSubUseMargins(enabled: $0) }
        ))
        .foregroundStyle(theme.textPrimary)
        Text(model.loc("settings_sub_use_margins_sub"))
            .font(DialbirdTheme.font(11))
            .foregroundStyle(theme.textMuted)

        Toggle(model.loc("settings_simple_tv_mode"), isOn: Binding(
            get: { st.simpleTvMode },
            set: { model.store.setSimpleTvMode(enabled: $0) }
        ))
        .foregroundStyle(theme.textPrimary)
        Text(model.loc("settings_simple_tv_mode_sub"))
            .font(DialbirdTheme.font(11))
            .foregroundStyle(theme.textMuted)

        Toggle(model.loc("settings_introdb_title"), isOn: Binding(
            get: { st.introDbEnabled },
            set: { model.store.setIntroDbEnabled(enabled: $0) }
        ))
        .foregroundStyle(theme.textPrimary)

        Toggle(model.loc("settings_hide_episode_spoilers_title"), isOn: Binding(
            get: { st.hideUnstartedEpisodeSpoilers },
            set: { model.store.setHideUnstartedEpisodeSpoilers(enabled: $0) }
        ))
        .foregroundStyle(theme.textPrimary)
        Text(model.loc("settings_hide_episode_spoilers_subtitle"))
            .font(DialbirdTheme.font(11))
            .foregroundStyle(theme.textMuted)

        #if !os(tvOS)
        Toggle(model.loc("settings_bg_audio_title"), isOn: Binding(
            get: { st.bgAudioEnabled },
            set: { model.store.setBgAudioEnabled(enabled: $0) }
        ))
        .foregroundStyle(theme.textPrimary)
        #endif

        Toggle(model.loc("settings_score_alerts_title"), isOn: Binding(
            get: { st.scoreAlertsEnabled },
            set: { model.store.setScoreAlertsEnabled(enabled: $0) }
        ))
        .foregroundStyle(theme.textPrimary)
        Text(model.loc("settings_score_alerts_subtitle"))
            .font(DialbirdTheme.font(11))
            .foregroundStyle(theme.textMuted)

        if st.scoreAlertsEnabled {
            Toggle(model.loc("settings_score_alerts_spoiler_safe_title"), isOn: Binding(
                get: { st.scoreAlertsSpoilerSafe },
                set: { model.store.setScoreAlertsSpoilerSafe(spoilerSafe: $0) }
            ))
            .foregroundStyle(theme.textPrimary)
        }

        VStack(alignment: .leading, spacing: 6) {
            Text(model.loc("settings_rewind_on_resume"))
                .font(DialbirdTheme.font(13, weight: .semibold))
                .foregroundStyle(theme.textPrimary)
            ScrollView(.horizontal, showsIndicators: false) {
                HStack(spacing: 8) {
                    ForEach([0, 5, 10, 15, 20, 30], id: \.self) { sec in
                        Button {
                            model.store.setRewindOnResumeSec(seconds: Int32(sec))
                        } label: {
                            DialbirdPill(
                                title: sec == 0 ? model.loc("common_off") : "\(sec)s",
                                isSelected: Int(st.rewindOnResumeSec) == sec
                            )
                        }
                        .buttonStyle(.dialbirdPillFocus)
                    }
                }
            }
        }

        VStack(alignment: .leading, spacing: 6) {
            Text(model.loc("settings_watched_threshold"))
                .font(DialbirdTheme.font(13, weight: .semibold))
                .foregroundStyle(theme.textPrimary)
            ScrollView(.horizontal, showsIndicators: false) {
                HStack(spacing: 8) {
                    ForEach([75, 80, 85, 90, 95, 98], id: \.self) { pct in
                        Button {
                            model.store.setWatchedThresholdPercent(percent: Int32(pct))
                        } label: {
                            DialbirdPill(
                                title: "\(pct)%",
                                isSelected: Int(st.watchedThresholdPercent) == pct
                            )
                        }
                        .buttonStyle(.dialbirdPillFocus)
                    }
                }
            }
        }
    }

    @ViewBuilder
    func audioSettingsCard(_ st: MainUiState) -> some View {
        settingsCard(model.loc("settings_audio_title")) {
            Text(model.loc("settings_audio_subtitle"))
                .font(DialbirdTheme.font(12))
                .foregroundStyle(theme.textMuted)

            Toggle(model.loc("settings_stereo_downmix_title"), isOn: Binding(
                get: { st.stereoDownmix },
                set: { model.store.setStereoDownmix(enabled: $0) }
            ))
            .foregroundStyle(theme.textPrimary)
            Text(model.loc("settings_stereo_downmix_subtitle"))
                .font(DialbirdTheme.font(11))
                .foregroundStyle(theme.textMuted)

            VStack(alignment: .leading, spacing: 6) {
                Text(model.loc("player_loudness_title"))
                    .font(DialbirdTheme.font(13, weight: .semibold))
                    .foregroundStyle(theme.textPrimary)
                Text(model.loc("settings_loudness_subtitle"))
                    .font(DialbirdTheme.font(11))
                    .foregroundStyle(theme.textMuted)
                ScrollView(.horizontal, showsIndicators: false) {
                    HStack(spacing: 8) {
                        ForEach(
                            [
                                (BroadcastLoudnessMode.off, "player_loudness_off"),
                                (BroadcastLoudnessMode.standard, "player_loudness_standard"),
                                (BroadcastLoudnessMode.speech, "player_loudness_speech"),
                                (BroadcastLoudnessMode.night, "player_loudness_night"),
                            ],
                            id: \.1
                        ) { entry in
                            Button {
                                model.setBroadcastLoudnessMode(entry.0)
                            } label: {
                                DialbirdPill(title: model.loc(entry.1), isSelected: st.broadcastLoudnessMode == entry.0)
                            }
                            .buttonStyle(.dialbirdPillFocus)
                        }
                    }
                }
            }

            VStack(alignment: .leading, spacing: 6) {
                Text(model.loc("settings_global_audio_offset", Int64(st.audioSyncOffsetMs)))
                    .font(DialbirdTheme.font(13, weight: .semibold))
                    .foregroundStyle(theme.textPrimary)
                ScrollView(.horizontal, showsIndicators: false) {
                    HStack(spacing: 8) {
                        ForEach([-200, -100, -50, 0, 50, 100, 200], id: \.self) { ms in
                            let label = ms > 0
                                ? model.loc("common_ms_plus_short", Int64(ms))
                                : model.loc("common_ms_short", Int64(ms))
                            Button {
                                model.setAudioSyncOffsetMs(ms)
                            } label: {
                                DialbirdPill(title: label, isSelected: Int(st.audioSyncOffsetMs) == ms)
                            }
                            .buttonStyle(.dialbirdPillFocus)
                        }
                    }
                }
            }

            VStack(alignment: .leading, spacing: 6) {
                HStack {
                    Text(model.loc("player_audio_boost_title"))
                        .font(DialbirdTheme.font(14, weight: .semibold))
                        .foregroundStyle(theme.textPrimary)
                    Spacer()
                    Text("\(st.audioGainPercent)%")
                        .font(DialbirdTheme.font(13, weight: .bold))
                        .foregroundStyle(theme.accentText)
                }
                #if os(tvOS)
                ScrollView(.horizontal, showsIndicators: false) {
                    HStack(spacing: 8) {
                        ForEach([100, 125, 150, 175, 200], id: \.self) { pct in
                            Button {
                                model.setAudioGainPercent(pct)
                            } label: {
                                DialbirdPill(title: "\(pct)%", isSelected: Int(st.audioGainPercent) == pct)
                            }
                            .buttonStyle(.dialbirdPillFocus)
                        }
                    }
                }
                #else
                Slider(
                    value: Binding(
                        get: { Double(st.audioGainPercent) },
                        set: { model.setAudioGainPercent(Int($0.rounded())) }
                    ),
                    in: 100...200,
                    step: 5
                )
                .tint(theme.accent)
                #endif
            }
        }
        .disabled(st.isMutationRestricted)
    }

    /// A-PARITY-2: Caption appearance settings (size, background opacity, edge style, reset).
    @ViewBuilder
    func captionsStyleCard(_ st: MainUiState) -> some View {
        let cap = st.captionStyle
        settingsCard(model.loc("caption_style_title")) {
            DialbirdCaptionText(
                text: model.loc("player_captions_subtitles"),
                style: cap,
                isTv: st.isTvDevice
            )
            .padding(12)
            .frame(maxWidth: .infinity)
            .background(RoundedRectangle(cornerRadius: 12).fill(theme.darkOverlayTheme.cardFocused))

            VStack(alignment: .leading, spacing: 6) {
                Text(model.loc("caption_text_size", Int64(cap.textScalePercent)))
                    .font(DialbirdTheme.font(13, weight: .semibold))
                    .foregroundStyle(theme.textPrimary)
                ScrollView(.horizontal, showsIndicators: false) {
                    HStack(spacing: 8) {
                        ForEach([75, 100, 125, 150, 175, 200], id: \.self) { pct in
                            Button {
                                model.store.setCaptionStyle(style: cap.updating(textScalePercent: Int32(pct)))
                            } label: {
                                DialbirdPill(title: "\(pct)%", isSelected: Int(cap.textScalePercent) == pct)
                            }
                            .buttonStyle(.dialbirdPillFocus)
                        }
                    }
                }
            }

            VStack(alignment: .leading, spacing: 6) {
                Text(model.loc("caption_bg_opacity", Int64(cap.bgAlphaPercent)))
                    .font(DialbirdTheme.font(13, weight: .semibold))
                    .foregroundStyle(theme.textPrimary)
                ScrollView(.horizontal, showsIndicators: false) {
                    HStack(spacing: 8) {
                        ForEach([0, 25, 50, 70, 85, 100], id: \.self) { pct in
                            Button {
                                model.store.setCaptionStyle(style: cap.updating(bgAlphaPercent: Int32(pct)))
                            } label: {
                                DialbirdPill(title: "\(pct)%", isSelected: Int(cap.bgAlphaPercent) == pct)
                            }
                            .buttonStyle(.dialbirdPillFocus)
                        }
                    }
                }
            }

            VStack(alignment: .leading, spacing: 6) {
                Text(model.loc("caption_edge_style"))
                    .font(DialbirdTheme.font(13, weight: .semibold))
                    .foregroundStyle(theme.textPrimary)
                Picker(model.loc("caption_edge_style"), selection: Binding(
                    get: { Int(cap.edgeType) },
                    set: { model.store.setCaptionStyle(style: cap.updating(edgeType: Int32($0))) }
                )) {
                    Text(model.loc("caption_edge_none")).tag(0)
                    Text(model.loc("caption_edge_outline")).tag(1)
                    Text(model.loc("caption_edge_drop_shadow")).tag(2)
                }
                .pickerStyle(.segmented)
            }

            Button(model.loc("common_reset")) {
                model.store.resetCaptionStyle()
            }
            .buttonStyle(.bordered)
        }
        .disabled(st.isMutationRestricted)
    }
}
