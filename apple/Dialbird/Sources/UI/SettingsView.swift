import SwiftUI
import DialbirdCore

struct SettingsView: View {
    @Environment(AppModel.self) private var model
    @Environment(\.dialbirdTheme) private var theme

    @State private var showSourcesSheet = false
    @State private var showCountrySheet = false
    @State private var showSmbSheet = false
    @State private var showCompanionSheet = false
    @State private var showParentalSheet = false
    @State private var showBackupSheet = false
    @State private var showLicensesSheet = false
    @State private var showJellyfinSheet = false
    @State private var showPlexAuthSheet = false
    @State private var showPlexSmbSheet = false
    @State private var showPlexHomeSheet = false
    @State private var showPlexDisconnectConfirm = false
    @State private var showProfilesManageSheet = false
    @State private var showUserSyncSheet = false
    @State private var showTmdbSheet = false
    @State private var kidsUnlockPinInput = ""
    @State private var kidsUnlockPinError = ""
    @State private var selectedDiagChannelId = ""

    private var languages: [(tag: String, label: String)] {
        [
            ("", model.loc("common_system_default")),
            ("en", "English"),
            ("es", "Español"),
            ("fr", "Français"),
            ("pt-BR", "Português (Brasil)"),
            ("ar", "العربية"),
            ("hi", "हिन्दी"),
            ("zh-Hans", "简体中文"),
            ("de", "Deutsch"),
            ("it", "Italiano"),
            ("nl", "Nederlands"),
            ("pl", "Polski"),
            ("tr", "Türkçe"),
            ("ja", "日本語"),
            ("ko", "한국어"),
            ("uk", "Українська"),
            ("sv", "Svenska"),
            ("el", "Ελληνικά"),
            ("ru", "Русский"),
        ]
    }

    var body: some View {
        let st = model.uiState
        let sourcesTitle = model.pluralLoc("sources", count: st.sources.count)

        ScrollView {
            VStack(alignment: .leading, spacing: 18) {
                Text(model.loc("nav_settings"))
                    .font(DialbirdTheme.font(26, weight: .bold))
                    .foregroundStyle(theme.textPrimary)

                if st.isKidsModeRestricted {
                    settingsCard(model.loc("profile_kids_locked_title")) {
                        Text(model.loc("profile_kids_unlock_settings_hint"))
                            .font(DialbirdTheme.font(13))
                            .foregroundStyle(theme.textMuted)
                        SecureField(model.loc("parental_pin_label"), text: $kidsUnlockPinInput)
                        if !kidsUnlockPinError.isEmpty {
                            Text(kidsUnlockPinError)
                                .font(DialbirdTheme.font(12))
                                .foregroundStyle(theme.error)
                        }
                        HStack(spacing: 10) {
                            Button(model.loc("parental_unlock")) {
                                Task {
                                    let ok = await model.unlockKidsSettings(pinInput: kidsUnlockPinInput)
                                    if ok {
                                        kidsUnlockPinInput = ""
                                        kidsUnlockPinError = ""
                                    } else {
                                        kidsUnlockPinError = model.loc("profile_pin_invalid")
                                    }
                                }
                            }
                            .buttonStyle(.borderedProminent)
                            .tint(theme.accent)

                            Button(model.loc("profile_switch_btn")) {
                                model.openProfilePicker()
                            }
                            .buttonStyle(.bordered)
                        }
                    }
                } else {
                    // Household Profiles & Kids Mode
                    settingsCard(model.loc("profile_section_title")) {
                        let profSummary = st.activeProfile.isKidsProfile
                            ? "\(st.activeProfile.name) · \(model.loc("profile_kids_badge"))"
                            : st.activeProfile.name
                        actionRow(
                            title: model.loc("profile_active_label"),
                            subtitle: profSummary,
                            button: model.loc("profile_switch_btn")
                        ) { model.openProfilePicker() }

                        Divider().overlay(theme.cardDivider)

                        actionRow(
                            title: model.loc("profile_manage_title"),
                            subtitle: model.loc("profile_manage_subtitle"),
                            button: model.loc("common_edit")
                        ) {
                            guard !model.uiState.isMutationRestricted else { return }
                            showProfilesManageSheet = true
                        }
                        .disabled(st.isMutationRestricted)

                        if st.activeProfile.isKidsProfile {
                            Divider().overlay(theme.cardDivider)
                            Button(model.loc("profile_kids_lock_settings_btn")) {
                                model.lockKidsSettings()
                            }
                            .buttonStyle(.bordered)
                        }
                    }
                }

                // App Features / Enabled Modules
                let mods = st.enabledModules
                settingsCard(model.loc("settings_modules_title")) {
                    Text(model.loc("settings_modules_subtitle"))
                        .font(DialbirdTheme.font(12))
                        .foregroundStyle(theme.textMuted)

                    Toggle(model.loc("onboarding_modules_plex_title"), isOn: Binding(
                        get: { mods.plex },
                        set: { nextVal in
                            model.setEnabledAppModules(EnabledAppModules(
                                iptvLive: mods.iptvLive,
                                sportsHub: mods.sportsHub,
                                dvrRecordings: mods.dvrRecordings,
                                iptvVod: mods.iptvVod,
                                plex: nextVal,
                                jellyfin: mods.jellyfin,
                                pinPlexRail: mods.pinPlexRail
                            ))
                        }
                    ))
                    .foregroundStyle(theme.textPrimary)

                    if mods.plex && !mods.isPlexOnly {
                        Toggle(model.loc("settings_modules_pin_plex_title"), isOn: Binding(
                            get: { mods.pinPlexRail },
                            set: { nextVal in
                                model.setEnabledAppModules(EnabledAppModules(
                                    iptvLive: mods.iptvLive,
                                    sportsHub: mods.sportsHub,
                                    dvrRecordings: mods.dvrRecordings,
                                    iptvVod: mods.iptvVod,
                                    plex: mods.plex,
                                    jellyfin: mods.jellyfin,
                                    pinPlexRail: nextVal
                                ))
                            }
                        ))
                        .foregroundStyle(theme.textPrimary)
                    }

                    Toggle(model.loc("onboarding_modules_jellyfin_title"), isOn: Binding(
                        get: { mods.jellyfin },
                        set: { nextVal in
                            model.setEnabledAppModules(EnabledAppModules(
                                iptvLive: mods.iptvLive,
                                sportsHub: mods.sportsHub,
                                dvrRecordings: mods.dvrRecordings,
                                iptvVod: mods.iptvVod,
                                plex: mods.plex,
                                jellyfin: nextVal,
                                pinPlexRail: mods.pinPlexRail
                            ))
                        }
                    ))
                    .foregroundStyle(theme.textPrimary)

                    Toggle(model.loc("onboarding_modules_iptv_live_title"), isOn: Binding(
                        get: { mods.iptvLive },
                        set: { nextVal in
                            model.setEnabledAppModules(EnabledAppModules(
                                iptvLive: nextVal,
                                sportsHub: nextVal ? mods.sportsHub : false,
                                dvrRecordings: nextVal ? mods.dvrRecordings : false,
                                iptvVod: mods.iptvVod,
                                plex: mods.plex,
                                jellyfin: mods.jellyfin,
                                pinPlexRail: mods.pinPlexRail
                            ))
                        }
                    ))
                    .foregroundStyle(theme.textPrimary)

                    if mods.iptvLive {
                        Toggle(model.loc("onboarding_modules_sports_title"), isOn: Binding(
                            get: { mods.sportsHub },
                            set: { nextVal in
                                model.setEnabledAppModules(EnabledAppModules(
                                    iptvLive: mods.iptvLive,
                                    sportsHub: nextVal,
                                    dvrRecordings: mods.dvrRecordings,
                                    iptvVod: mods.iptvVod,
                                    plex: mods.plex,
                                    jellyfin: mods.jellyfin,
                                    pinPlexRail: mods.pinPlexRail
                                ))
                            }
                        ))
                        .foregroundStyle(theme.textPrimary)
                        .padding(.leading, 12)

                        Toggle(model.loc("onboarding_modules_dvr_title"), isOn: Binding(
                            get: { mods.dvrRecordings },
                            set: { nextVal in
                                model.setEnabledAppModules(EnabledAppModules(
                                    iptvLive: mods.iptvLive,
                                    sportsHub: mods.sportsHub,
                                    dvrRecordings: nextVal,
                                    iptvVod: mods.iptvVod,
                                    plex: mods.plex,
                                    jellyfin: mods.jellyfin,
                                    pinPlexRail: mods.pinPlexRail
                                ))
                            }
                        ))
                        .foregroundStyle(theme.textPrimary)
                        .padding(.leading, 12)
                    }

                    Toggle(model.loc("onboarding_modules_iptv_vod_title"), isOn: Binding(
                        get: { mods.iptvVod },
                        set: { nextVal in
                            model.setEnabledAppModules(EnabledAppModules(
                                iptvLive: mods.iptvLive,
                                sportsHub: mods.sportsHub,
                                dvrRecordings: mods.dvrRecordings,
                                iptvVod: nextVal,
                                plex: mods.plex,
                                jellyfin: mods.jellyfin,
                                pinPlexRail: mods.pinPlexRail
                            ))
                        }
                    ))
                    .foregroundStyle(theme.textPrimary)
                }
                .disabled(st.isMutationRestricted)

                // Plex & High-Quality A/V
                if mods.plex {
                    let plex = st.plex
                    settingsCard(model.loc("settings_plex_av_title")) {
                        Text(model.loc("settings_plex_av_subtitle"))
                            .font(DialbirdTheme.font(12))
                            .foregroundStyle(theme.textMuted)

                        let plexStatusSub = plex.isConfigured
                            ? model.loc("settings_plex_status_connected", plex.serverName.isEmpty ? "Plex" : plex.serverName, plex.activeHomeUserTitle.isEmpty ? plex.username : plex.activeHomeUserTitle)
                            : model.loc("settings_plex_status_disconnected")
                        actionRow(
                            title: model.loc("plex_label"),
                            subtitle: plexStatusSub,
                            button: plex.isConfigured ? model.loc("common_edit") : model.loc("settings_plex_sign_in_btn")
                        ) { showPlexAuthSheet = true }

                        if plex.isConfigured && plex.homeUsers.count > 1 {
                            Divider().overlay(theme.cardDivider)
                            actionRow(
                                title: model.loc("plex_home_users_label"),
                                subtitle: plex.activeHomeUserTitle.isEmpty ? plex.username : plex.activeHomeUserTitle,
                                button: model.loc("settings_plex_switch_user_btn")
                            ) { showPlexHomeSheet = true }
                        }

                        Divider().overlay(theme.cardDivider)

                        let smbSub: String = {
                            if !plex.allowSmbDirectPath {
                                return model.loc("common_off")
                            }
                            let hostStr = plex.smbHostOverride.isEmpty ? (plex.activeRouteTier == .lanSmb ? "LAN SMB" : "Auto LAN") : plex.smbHostOverride
                            return "\(hostStr) · \(model.loc("settings_plex_smb_mappings_title", Int64(plex.smbMappings.count)))"
                        }()
                        actionRow(
                            title: model.loc("settings_plex_smb_title"),
                            subtitle: smbSub,
                            button: model.loc("settings_dvr_smb_configure")
                        ) { showPlexSmbSheet = true }

                        Divider().overlay(theme.cardDivider)

                        VStack(alignment: .leading, spacing: 6) {
                            Text(model.loc("settings_plex_play_mode_title"))
                                .font(DialbirdTheme.font(13, weight: .semibold))
                                .foregroundStyle(theme.textPrimary)
                            Picker(model.loc("settings_plex_play_mode_title"), selection: Binding(
                                get: { plex.preferredPlaybackMode },
                                set: { model.setPlexPreferredPlaybackMode($0) }
                            )) {
                                Text(model.loc("plex_mode_auto")).tag(PlexPlaybackMode.auto)
                                Text(model.loc("plex_mode_direct_play")).tag(PlexPlaybackMode.forceDirectPlay)
                                Text(model.loc("plex_mode_direct_stream")).tag(PlexPlaybackMode.forceDirectStream)
                                Text(model.loc("plex_mode_transcode")).tag(PlexPlaybackMode.controlledTranscode)
                            }
                            .pickerStyle(.segmented)
                        }

                        VStack(alignment: .leading, spacing: 6) {
                            Text(model.loc("settings_plex_remote_cap_title"))
                                .font(DialbirdTheme.font(13, weight: .semibold))
                                .foregroundStyle(theme.textPrimary)
                            ScrollView(.horizontal, showsIndicators: false) {
                                HStack(spacing: 8) {
                                    ForEach([0, 20_000, 12_000, 8_000, 4_000], id: \.self) { kbps in
                                        let label = kbps == 0
                                            ? model.loc("settings_plex_bitrate_original")
                                            : model.loc("settings_plex_bitrate_mbps", Int64(kbps / 1_000))
                                        Button {
                                            model.setPlexRemoteMaxBitrateKbps(kbps)
                                        } label: {
                                            DialbirdPill(title: label, isSelected: Int(plex.remoteMaxBitrateKbps) == kbps)
                                        }
                                        .buttonStyle(.plain)
                                    }
                                }
                            }
                        }

                        VStack(alignment: .leading, spacing: 6) {
                            Text(model.loc("settings_plex_qsv_cap_title"))
                                .font(DialbirdTheme.font(13, weight: .semibold))
                                .foregroundStyle(theme.textPrimary)
                            ScrollView(.horizontal, showsIndicators: false) {
                                HStack(spacing: 8) {
                                    ForEach([20_000, 12_000, 8_000, 4_000], id: \.self) { kbps in
                                        let label = model.loc("settings_plex_bitrate_mbps", Int64(kbps / 1_000))
                                        Button {
                                            model.setPlexTranscodeMaxBitrateKbps(kbps)
                                        } label: {
                                            DialbirdPill(title: label, isSelected: Int(plex.transcodeMaxBitrateKbps) == kbps)
                                        }
                                        .buttonStyle(.plain)
                                    }
                                }
                            }
                        }

                        Divider().overlay(theme.cardDivider)

                        VStack(alignment: .leading, spacing: 6) {
                            Text(model.loc("settings_av_dovi_title"))
                                .font(DialbirdTheme.font(13, weight: .semibold))
                                .foregroundStyle(theme.textPrimary)
                            Text(model.loc("settings_av_dovi_subtitle"))
                                .font(DialbirdTheme.font(11))
                                .foregroundStyle(theme.textMuted)
                            Picker(model.loc("settings_av_dovi_title"), selection: Binding(
                                get: { st.doviProfile7Mode },
                                set: { model.store.setDoviProfile7Mode(mode: $0) }
                            )) {
                                Text(model.loc("settings_av_dovi_convert_81")).tag(DoviProfile7Mode.companion.fromString(raw: "CONVERT_TO_8_1"))
                                Text(model.loc("settings_av_dovi_pass_raw")).tag(DoviProfile7Mode.companion.fromString(raw: "PASS_RAW"))
                                Text(model.loc("settings_av_dovi_force_hdr10")).tag(DoviProfile7Mode.companion.fromString(raw: "FORCE_HDR10"))
                            }
                            .pickerStyle(.segmented)
                        }

                        VStack(alignment: .leading, spacing: 6) {
                            Text(model.loc("settings_av_subtitle_policy_title"))
                                .font(DialbirdTheme.font(13, weight: .semibold))
                                .foregroundStyle(theme.textPrimary)
                            Picker(model.loc("settings_av_subtitle_policy_title"), selection: Binding(
                                get: { st.plexSubtitlePolicy },
                                set: { model.store.setPlexSubtitlePolicy(policy: $0) }
                            )) {
                                Text(model.loc("settings_av_subtitle_never_burn")).tag(PlexSubtitlePolicy.companion.fromString(raw: "CLIENT_SIDE_NEVER_BURN"))
                                Text(model.loc("settings_av_subtitle_allow_forced")).tag(PlexSubtitlePolicy.companion.fromString(raw: "ALLOW_BURN_IF_FORCED"))
                            }
                            .pickerStyle(.segmented)
                        }

                        Toggle(model.loc("settings_av_libass_title"), isOn: Binding(
                            get: { st.useLibassForAss },
                            set: { model.store.setUseLibassForAss(enabled: $0) }
                        ))
                        .foregroundStyle(theme.textPrimary)

                        VStack(alignment: .leading, spacing: 6) {
                            HStack {
                                Text(model.loc("settings_av_pgs_brightness_title", Int64(st.pgsHdrBrightnessPercent)))
                                    .font(DialbirdTheme.font(13, weight: .semibold))
                                    .foregroundStyle(theme.textPrimary)
                                Spacer()
                                Text("\(st.pgsHdrBrightnessPercent)%")
                                    .font(DialbirdTheme.font(12, weight: .bold))
                                    .foregroundStyle(theme.accentText)
                            }
                            #if os(tvOS)
                            ScrollView(.horizontal, showsIndicators: false) {
                                HStack(spacing: 8) {
                                    ForEach([40, 55, 70, 85, 100], id: \.self) { pct in
                                        Button {
                                            model.store.setPgsHdrBrightnessPercent(percent: Int32(pct))
                                        } label: {
                                            DialbirdPill(title: "\(pct)%", isSelected: Int(st.pgsHdrBrightnessPercent) == pct)
                                        }
                                        .buttonStyle(.plain)
                                    }
                                }
                            }
                            #else
                            Slider(
                                value: Binding(
                                    get: { Double(st.pgsHdrBrightnessPercent) },
                                    set: { model.store.setPgsHdrBrightnessPercent(percent: Int32($0.rounded())) }
                                ),
                                in: 30...100,
                                step: 5
                            )
                            .tint(theme.accent)
                            #endif
                        }

                        if plex.isConfigured {
                            Button(model.loc("settings_plex_disconnect_btn"), role: .destructive) {
                                showPlexDisconnectConfirm = true
                            }
                            .buttonStyle(.bordered)
                        }
                    }
                    .disabled(st.isMutationRestricted)
                }

                // Sources & Country Filtering
                if mods.iptvLive || mods.iptvVod || mods.jellyfin {
                    settingsCard(sourcesTitle) {
                        if mods.iptvLive || mods.iptvVod {
                            actionRow(
                                title: sourcesTitle,
                                subtitle: model.syncStatusText,
                                button: model.loc("common_edit")
                            ) { showSourcesSheet = true }

                            Divider().overlay(theme.cardDivider)

                            let countrySummary = st.allowedCountries.isEmpty
                                ? model.loc("settings_country_filter_all")
                                : "\(st.countryFilterMode == .excludeSelected ? model.loc("settings_country_filter_mode_exclude") : model.loc("settings_country_filter_mode_include")): \(st.allowedCountries.sorted().joined(separator: ", "))"
                            actionRow(
                                title: model.loc("settings_country_filter_title"),
                                subtitle: countrySummary,
                                button: model.loc("settings_country_filter_choose_btn")
                            ) { showCountrySheet = true }
                        }

                        if mods.jellyfin {
                            if mods.iptvLive || mods.iptvVod {
                                Divider().overlay(theme.cardDivider)
                            }
                            actionRow(
                                title: model.loc("jellyfin_label"),
                                subtitle: st.jellyfin.isConfigured ? st.jellyfin.serverName : model.loc("jellyfin_not_connected"),
                                button: st.jellyfin.isConfigured ? model.loc("common_edit") : model.loc("common_add")
                            ) { showJellyfinSheet = true }
                        }

                        if mods.hasAnyVod {
                            Divider().overlay(theme.cardDivider)
                            actionRow(
                                title: model.loc("settings_tmdb_title"),
                                subtitle: st.tmdbConfigured ? model.loc("settings_tmdb_configured_sub") : model.loc("settings_tmdb_off_sub"),
                                button: st.tmdbConfigured ? model.loc("common_edit") : model.loc("common_add")
                            ) { showTmdbSheet = true }
                        }
                    }
                    .disabled(st.isMutationRestricted)
                }

                // Self-Hosted Encrypted User Sync (Your SMB NAS or WebDAV)
                settingsCard(model.loc("settings_user_sync_title")) {
                    Text(model.loc("settings_user_sync_disclaimer"))
                        .font(DialbirdTheme.font(12))
                        .foregroundStyle(theme.textMuted)
                    Text(model.loc("settings_user_sync_e2e_hint"))
                        .font(DialbirdTheme.font(11))
                        .foregroundStyle(theme.textSubtle)

                    let syncSub: String = {
                        if !st.userSyncStatus.isConfigured {
                            return model.loc("settings_user_sync_not_configured")
                        }
                        if let err = st.userSyncStatus.lastSyncError, !err.isEmpty {
                            return err
                        }
                        if !st.userSyncStatus.lastSyncSummary.isEmpty {
                            return st.userSyncStatus.lastSyncSummary
                        }
                        return model.loc("settings_user_sync_ready")
                    }()

                    actionRow(
                        title: model.loc("settings_user_sync_endpoint_title"),
                        subtitle: syncSub,
                        button: model.loc("settings_dvr_smb_configure")
                    ) { showUserSyncSheet = true }

                    if st.userSyncStatus.isConfigured {
                        HStack(spacing: 10) {
                            Button(model.loc("common_sync_now")) {
                                model.syncNowWithUserRemote()
                            }
                            .buttonStyle(.borderedProminent)
                            .tint(theme.accent)
                            .disabled(st.userSyncStatus.isSyncing)

                            if st.userSyncStatus.lastSyncEpochMs > 0 {
                                let tz = DialbirdTimeFormatter.resolvedTimeZone(useDeviceLocal: st.useDeviceLocalTimezone, manualId: st.manualTimezoneId)
                                Text(DialbirdTimeFormatter.formatDateAndTime(epochMs: st.userSyncStatus.lastSyncEpochMs, use24Hour: st.use24HourTime, timeZone: tz))
                                    .font(DialbirdTheme.font(11))
                                    .foregroundStyle(theme.textMuted)
                            }
                        }
                    }
                }
                .disabled(st.isMutationRestricted)

                // DVR, SMB NAS & Windows Companion
                if mods.effectiveDvr {
                    settingsCard(model.loc("settings_dvr_title")) {
                        actionRow(
                            title: model.loc("settings_dvr_smb_dialog_title"),
                            subtitle: st.smbDvr.enabled ? "\(st.smbDvr.host)/\(st.smbDvr.share)" : model.loc("settings_dvr_smb_status_off"),
                            button: model.loc("settings_dvr_smb_configure")
                        ) { showSmbSheet = true }

                        Divider().overlay(theme.cardDivider)

                        let pairedServer = model.isCompanionPaired ? model.companionClient.currentServer : nil
                        let compSub = pairedServer.map { "\($0.friendlyName) (\($0.host):\($0.port))" }
                            ?? model.loc("companion_pair_subtitle")
                        actionRow(
                            title: model.loc("companion_title"),
                            subtitle: compSub,
                            button: pairedServer == nil ? model.loc("companion_pair_btn") : model.loc("common_edit")
                        ) { showCompanionSheet = true }
                    }
                    .disabled(st.isKidsModeRestricted || st.parent.restricted)
                }

                // Playback & Appearance
                settingsCard(model.loc("settings_theme_mode")) {
                    Picker(model.loc("settings_theme_mode"), selection: Binding(
                        get: { st.themeMode },
                        set: { model.store.setThemeMode(mode: $0) }
                    )) {
                        Text(model.loc("theme_clubhouse_light")).tag(AppThemeMode.light)
                        Text(model.loc("theme_dark_oled")).tag(AppThemeMode.darkOled)
                        Text(model.loc("theme_dark_charcoal")).tag(AppThemeMode.darkCharcoal)
                        Text(model.loc("theme_scheduled")).tag(AppThemeMode.scheduled)
                        Text(model.loc("theme_follow_system")).tag(AppThemeMode.system)
                    }
                    .pickerStyle(.segmented)

                    ScrollView(.horizontal, showsIndicators: false) {
                        HStack(spacing: 8) {
                            ForEach(languages, id: \.tag) { lang in
                                Button {
                                    model.store.setAppLanguage(tag: lang.tag)
                                } label: {
                                    DialbirdPill(title: lang.label, isSelected: st.appLanguageTag == lang.tag)
                                }
                                .buttonStyle(.plain)
                            }
                        }
                    }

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
                                    .buttonStyle(.plain)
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

                    Picker(model.loc("player_decoder_hardware"), selection: Binding(
                        get: { st.videoDecoderMode },
                        set: { model.store.setVideoDecoderMode(mode: $0) }
                    )) {
                        Text(model.loc("player_decoder_hardware")).tag(VideoDecoderMode.hardware)
                        Text(model.loc("player_decoder_software")).tag(VideoDecoderMode.software)
                    }
                    .pickerStyle(.segmented)

                    ScrollView(.horizontal, showsIndicators: false) {
                        HStack(spacing: 8) {
                            ForEach(UserAgentPresets.shared.PRESETS, id: \.id) { preset in
                                Button {
                                    model.store.setDefaultUserAgent(ua: preset.userAgent)
                                } label: {
                                    DialbirdPill(title: "UA: \(preset.label)", isSelected: st.defaultUserAgent == preset.userAgent)
                                }
                                .buttonStyle(.plain)
                            }
                        }
                    }

                    Toggle(model.loc("settings_preview_in_guide_title"), isOn: Binding(
                        get: { st.previewInGuide },
                        set: { model.store.setPreviewInGuide(enabled: $0) }
                    ))
                    .foregroundStyle(theme.textPrimary)
                    Text(model.loc("settings_preview_in_guide_subtitle"))
                        .font(DialbirdTheme.font(11))
                        .foregroundStyle(theme.textMuted)

                    Toggle(model.loc("settings_auto_preview_guide_title"), isOn: Binding(
                        get: { st.autoPreviewInGuide },
                        set: { model.store.setAutoPreviewInGuide(enabled: $0) }
                    ))
                    .foregroundStyle(theme.textPrimary)
                    .disabled(!st.previewInGuide)
                    Text(model.loc("settings_auto_preview_guide_subtitle"))
                        .font(DialbirdTheme.font(11))
                        .foregroundStyle(theme.textMuted)

                    Toggle(model.loc("settings_use_24h_title"), isOn: Binding(
                        get: { st.use24HourTime },
                        set: { model.store.setUse24HourTime(use24h: $0) }
                    ))
                    .foregroundStyle(theme.textPrimary)

                    Toggle(model.loc("settings_bg_audio_title", fallback: "Background Live Audio"), isOn: Binding(
                        get: { st.bgAudioEnabled },
                        set: { model.store.setBgAudioEnabled(enabled: $0) }
                    ))
                    .foregroundStyle(theme.textPrimary)

                    Toggle(model.loc("settings_score_alerts_spoiler_safe_title"), isOn: Binding(
                        get: { st.scoreAlertsSpoilerSafe },
                        set: { model.store.setScoreAlertsSpoilerSafe(spoilerSafe: $0) }
                    ))
                    .foregroundStyle(theme.textPrimary)

                    Divider().overlay(theme.cardDivider)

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
                                    .buttonStyle(.plain)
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
                                    .buttonStyle(.plain)
                                }
                            }
                        }
                    }

                    Divider().overlay(theme.cardDivider)

                    Toggle(model.loc("settings_doh_title"), isOn: Binding(
                        get: { st.dohEnabled },
                        set: { model.store.setDohSettings(enabled: $0, provider: st.dohProvider) }
                    ))
                    .foregroundStyle(theme.textPrimary)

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
                .disabled(st.isKidsModeRestricted)

                // Network Speed Test & 30s Channel Diagnostics
                if !st.isKidsModeRestricted {
                    diagnosticsCard(st)
                }

                // Security, Clone & Backup
                settingsCard(model.loc("parental_card_title")) {
                    actionRow(
                        title: model.loc("parental_card_title"),
                        subtitle: st.parent.enabled
                            ? (st.parent.restricted ? model.loc("parental_locked_status") : model.loc("parental_card_unlocked_sub"))
                            : model.loc("parental_card_disabled_sub"),
                        button: model.loc("common_edit")
                    ) { showParentalSheet = true }

                    Divider().overlay(theme.cardDivider)

                    actionRow(
                        title: model.loc("settings_backup_title"),
                        subtitle: model.loc("settings_backup_subtitle"),
                        button: model.loc("common_options")
                    ) {
                        guard !model.uiState.isMutationRestricted else { return }
                        showBackupSheet = true
                    }
                    .disabled(st.isMutationRestricted)

                    Divider().overlay(theme.cardDivider)

                    actionRow(
                        title: model.loc("settings_licenses_title"),
                        subtitle: "v\(Bundle.main.infoDictionary?["CFBundleShortVersionString"] as? String ?? "3.4.1") · MPVKit (LGPL), AMSMB2 (MIT/LGPL), KMP",
                        button: model.loc("settings_licenses_view_text")
                    ) { showLicensesSheet = true }
                }
            }
            .padding(20)
        }
        .onChange(of: st.isMutationRestricted, initial: true) { _, restricted in
            if restricted {
                dismissRestrictedMutationSheets(state: model.uiState)
            }
        }
        .onChange(of: st.isKidsModeRestricted, initial: true) { _, kidsRestricted in
            if kidsRestricted {
                dismissRestrictedMutationSheets(state: model.uiState)
            }
        }
        .sheet(isPresented: $showSourcesSheet) { SourcesManagerSheet() }
        .sheet(isPresented: $showCountrySheet) { CountryFilterSheet() }
        .sheet(isPresented: $showSmbSheet) { SmbDvrSheet() }
        .sheet(isPresented: $showCompanionSheet) { CompanionPairingSheet() }
        .sheet(isPresented: $showParentalSheet) { ParentalSheet() }
        .sheet(isPresented: $showBackupSheet) { BackupAndCloneSheet() }
        .sheet(isPresented: $showLicensesSheet) { LicensesSheet() }
        .sheet(isPresented: $showJellyfinSheet) { JellyfinAuthSheet() }
        .sheet(isPresented: $showPlexAuthSheet) { PlexAuthSettingsSheet() }
        .sheet(isPresented: $showPlexSmbSheet) { PlexSmbSettingsSheet() }
        .sheet(isPresented: $showPlexHomeSheet) { PlexHomeSwitchSheet() }
        .sheet(isPresented: $showProfilesManageSheet) { ProfilePickerSheet(initialManageMode: true) }
        .sheet(isPresented: $showUserSyncSheet) { UserSyncSheet() }
        .sheet(isPresented: $showTmdbSheet) { TmdbSettingsSheet() }
        .alert(model.loc("settings_plex_disconnect_title"), isPresented: $showPlexDisconnectConfirm) {
            Button(model.loc("settings_plex_disconnect_btn"), role: .destructive) {
                model.disconnectPlex()
            }
            Button(model.loc("common_cancel"), role: .cancel) {}
        } message: {
            Text(model.loc("settings_plex_disconnect_body"))
        }
    }

    private func dismissRestrictedMutationSheets(state st: MainUiState) {
        if st.isMutationRestricted {
            showCompanionSheet = false
            showSourcesSheet = false
            showSmbSheet = false
            showBackupSheet = false
            showJellyfinSheet = false
            showPlexAuthSheet = false
            showPlexSmbSheet = false
            showPlexHomeSheet = false
            showPlexDisconnectConfirm = false
            showProfilesManageSheet = false
            showUserSyncSheet = false
            showTmdbSheet = false
            showCountrySheet = false
        }
        if !st.parent.enabled && st.isKidsModeRestricted {
            showParentalSheet = false
        }
    }

    @ViewBuilder
    private func settingsCard<Content: View>(_ title: String, @ViewBuilder content: () -> Content) -> some View {
        DialbirdSurfaceCard(padding: 16) {
            VStack(alignment: .leading, spacing: 12) {
                Text(title)
                    .font(DialbirdTheme.font(16, weight: .bold))
                    .foregroundStyle(theme.accentText)
                content()
            }
            .frame(maxWidth: .infinity, alignment: .leading)
        }
    }

    @ViewBuilder
    private func diagnosticsCard(_ st: MainUiState) -> some View {
        let speed = st.speedTest
        let diag = st.channelDiagnostics30s
        let candidateChannels = Array(st.visibleChannels.prefix(40))
        let activeChId: String = {
            if !selectedDiagChannelId.isEmpty, candidateChannels.contains(where: { $0.channelId == selectedDiagChannelId }) {
                return selectedDiagChannelId
            }
            if !st.singlePlayer.activeChannelId.isEmpty { return st.singlePlayer.activeChannelId }
            if let last = st.lastChannelId, !last.isEmpty { return last }
            return candidateChannels.first?.channelId ?? ""
        }()

        settingsCard(model.loc("settings_diagnostics_title")) {
            VStack(alignment: .leading, spacing: 8) {
                HStack {
                    Text(model.loc("settings_speed_test_title"))
                        .font(DialbirdTheme.font(14, weight: .semibold))
                        .foregroundStyle(theme.textPrimary)
                    Spacer()
                    if speed.isRunning {
                        Button(model.loc("common_cancel")) {
                            model.store.cancelNetworkSpeedTest()
                        }
                        .buttonStyle(.bordered)
                    } else {
                        Button(model.loc("settings_speed_test_run")) {
                            _ = model.store.runNetworkSpeedTest(targetUrl: nil, targetLabel: nil)
                        }
                        .buttonStyle(.borderedProminent)
                        .tint(theme.accent)
                    }
                }

                if speed.isRunning {
                    HStack(spacing: 8) {
                        ProgressView()
                        Text(model.loc("settings_speed_test_running"))
                            .font(DialbirdTheme.font(12))
                            .foregroundStyle(theme.textMuted)
                    }
                }
                if let err = speed.error, !err.isEmpty {
                    Text(err)
                        .font(DialbirdTheme.font(12))
                        .foregroundStyle(theme.error)
                }
                if let last = speed.lastResult {
                    Text("\(String(format: "%.1f", last.downloadMbps)) Mbps · \(last.latencyMs) ms · \(last.protocol) · \(last.targetLabel)")
                        .font(DialbirdTheme.font(13, weight: .bold))
                        .foregroundStyle(theme.liveGreen)
                }
                if !speed.history.isEmpty {
                    HStack {
                        Text("\(speed.history.count) runs")
                            .font(DialbirdTheme.font(11))
                            .foregroundStyle(theme.textSubtle)
                        Spacer()
                        Button(model.loc("settings_speed_test_clear")) {
                            model.store.clearSpeedTestHistory()
                        }
                        .buttonStyle(.bordered)
                    }
                }
            }

            if !candidateChannels.isEmpty {
                Divider().overlay(theme.cardDivider)

                VStack(alignment: .leading, spacing: 8) {
                    Text(model.loc("settings_diagnostics_30s_title"))
                        .font(DialbirdTheme.font(14, weight: .semibold))
                        .foregroundStyle(theme.textPrimary)

                    HStack(spacing: 10) {
                        Picker(model.loc("settings_diagnostics_30s_title"), selection: Binding(
                            get: { activeChId },
                            set: { selectedDiagChannelId = $0 }
                        )) {
                            ForEach(candidateChannels, id: \.channelId) { ch in
                                Text(ch.title).tag(ch.channelId)
                            }
                        }
                        .labelsHidden()

                        Spacer()

                        if diag.isRunning {
                            Button(model.loc("common_cancel")) {
                                model.store.cancelChannelDiagnostics30s()
                            }
                            .buttonStyle(.bordered)
                        } else {
                            Button(model.loc("settings_diagnostics_30s_run")) {
                                if !activeChId.isEmpty {
                                    _ = model.store.runChannelDiagnostics30s(
                                        channelId: activeChId,
                                        durationSec: 30,
                                        sampleIntervalMs: 1000
                                    )
                                }
                            }
                            .buttonStyle(.borderedProminent)
                            .tint(theme.accent)
                            .disabled(activeChId.isEmpty)
                        }
                    }

                    if diag.isRunning {
                        VStack(alignment: .leading, spacing: 4) {
                            ProgressView(value: Double(diag.elapsedSec), total: Double(max(1, diag.totalDurationSec)))
                                .tint(theme.accent)
                            Text(model.loc("settings_diagnostics_30s_progress", Int64(diag.elapsedSec), Int64(diag.totalDurationSec)))
                                .font(DialbirdTheme.font(12))
                                .foregroundStyle(theme.textMuted)
                        }
                    } else if let report = diag.report {
                        VStack(alignment: .leading, spacing: 4) {
                            HStack {
                                Text(model.loc("settings_diagnostics_30s_score", Int64(report.bufferStabilityScore)))
                                    .font(DialbirdTheme.font(13, weight: .bold))
                                    .foregroundStyle(report.bufferStabilityScore >= 80 ? theme.liveGreen : theme.warning)
                                Spacer()
                                Button(model.loc("common_dismiss")) {
                                    model.store.dismissChannelDiagnostics30s()
                                }
                                .buttonStyle(.bordered)
                            }
                            Text("\(report.channelTitle) · Avg \(report.avgBitrateKbps) kbps · \(String(format: "%.1f", report.avgFps)) fps · Buf \(report.avgBufferedMs)ms (min \(report.minBufferedMs)ms) · Rebuffers: \(report.totalRebuffers)")
                                .font(DialbirdTheme.font(11))
                                .foregroundStyle(theme.textMuted)
                        }
                    } else if let err = diag.error, !err.isEmpty {
                        Text(err)
                            .font(DialbirdTheme.font(12))
                            .foregroundStyle(theme.error)
                    }
                }
            }
        }
    }

    @ViewBuilder
    private func actionRow(title: String, subtitle: String, button: String, action: @escaping () -> Void) -> some View {
        HStack(spacing: 12) {
            VStack(alignment: .leading, spacing: 2) {
                Text(title).font(DialbirdTheme.font(14, weight: .semibold)).foregroundStyle(theme.textPrimary)
                Text(subtitle).font(DialbirdTheme.font(12)).foregroundStyle(theme.textMuted).lineLimit(2)
            }
            Spacer()
            Button(button, action: action)
                .buttonStyle(.bordered)
        }
    }
}

struct SourcesManagerSheet: View {
    @Environment(AppModel.self) private var model
    @Environment(\.dismiss) private var dismiss
    @State private var name = ""
    @State private var type: SourceType = .xtream
    @State private var classificationMode: ClassificationMode = .rawProviderSmartFilter
    @State private var urlField = ""
    @State private var backupUrlField = ""
    @State private var fallbackUrlsField = ""
    @State private var fallbackUrlsModified = false
    @State private var epgUrlField = ""
    @State private var epgOffsetField = "0"
    @State private var maxConnections = 1
    @State private var userField = ""
    @State private var passField = ""
    @State private var macField = ""
    @State private var userAgentField = ""
    @State private var dispatcharrProfileField = ""
    @State private var dispatcharrTokenField = ""
    @State private var editingId: String?
    @State private var editingSource: PlaylistSourceEntity?
    @State private var editingSecrets: SourceSecrets?
    @State private var groupEditSourceId: String?
    @State private var availableGroups: [SourceGroupSummary] = []
    @State private var selectedGroups: Set<String> = []
    @State private var loadingGroups = false

    var body: some View {
        let sourcesTitle = model.pluralLoc("sources", count: model.uiState.sources.count)
        NavigationStack {
            List {
                Section(sourcesTitle) {
                    ForEach(model.uiState.sources, id: \.id) { src in
                        VStack(alignment: .leading, spacing: 6) {
                            HStack {
                                Text(src.name).font(.headline)
                                Spacer()
                                Text(src.sourceType).font(.caption).foregroundStyle(.secondary)
                            }
                            HStack(spacing: 10) {
                                Button(model.loc("common_edit")) {
                                    beginEditing(src)
                                }
                                .buttonStyle(.bordered)
                                Button(src.enabled ? model.loc("common_hide") : model.loc("common_show")) {
                                    model.store.toggleSourceEnabled(source: src, enabled: !src.enabled)
                                }
                                .buttonStyle(.bordered)
                                Button(model.loc("source_groups_filter_btn")) {
                                    openGroupFilter(src)
                                }
                                .buttonStyle(.bordered)
                                Button(model.loc("common_delete"), role: .destructive) {
                                    if editingId == src.id {
                                        resetEditor()
                                    }
                                    model.store.deleteSource(sourceId: src.id)
                                }
                                .buttonStyle(.bordered)
                            }
                        }
                    }
                }

                if groupEditSourceId != nil {
                    Section(model.loc("source_groups_dialog_title")) {
                        if loadingGroups {
                            ProgressView()
                        } else {
                            Button(model.loc("source_groups_import_all")) {
                                if let gid = groupEditSourceId {
                                    model.store.updateSourceIncludedGroups(sourceId: gid, selectedGroups: [])
                                }
                                groupEditSourceId = nil
                            }
                            ForEach(availableGroups, id: \.groupName) { grp in
                                let chosen = selectedGroups.contains(grp.groupName)
                                Button {
                                    if chosen { selectedGroups.remove(grp.groupName) } else { selectedGroups.insert(grp.groupName) }
                                } label: {
                                    HStack {
                                        Text("\(grp.groupName) (\(grp.channelCount))")
                                        Spacer()
                                        if chosen { Image(systemName: "checkmark") }
                                    }
                                }
                            }
                            Button(model.loc("source_groups_save_sync")) {
                                if let gid = groupEditSourceId {
                                    model.store.updateSourceIncludedGroups(sourceId: gid, selectedGroups: Array(selectedGroups))
                                }
                                groupEditSourceId = nil
                            }
                            .buttonStyle(.borderedProminent)
                        }
                    }
                }

                Section(editingId == nil ? model.loc("source_editor_add_title") : model.loc("common_edit")) {
                    Picker(model.loc("source_editor_add_title"), selection: $type) {
                        Text("Xtream").tag(SourceType.xtream)
                        Text("M3U").tag(SourceType.m3uPlaylist)
                        Text("Stalker").tag(SourceType.stalker)
                        Text("HDHomeRun").tag(SourceType.hdhomerun)
                        Text("Dispatcharr").tag(SourceType.dispatcharr)
                    }
                    TextField(model.loc("source_field_display_name"), text: $name)
                    TextField(urlPlaceholder, text: $urlField).autocorrectionDisabled()
                    if type == .xtream {
                        TextField(model.loc("source_field_backup_url"), text: $backupUrlField).autocorrectionDisabled()
                        TextField(
                            model.loc("source_field_backup_dns"),
                            text: Binding(
                                get: { fallbackUrlsField },
                                set: {
                                    fallbackUrlsField = $0
                                    fallbackUrlsModified = true
                                }
                            )
                        )
                        .autocorrectionDisabled()
                    }
                    if type == .xtream || type == .dispatcharr || type == .stalker {
                        TextField(model.loc("source_field_username"), text: $userField).autocorrectionDisabled()
                        SecureField(model.loc("source_field_password"), text: $passField)
                    }
                    if type == .stalker {
                        TextField(model.loc("source_mac_placeholder"), text: $macField).autocorrectionDisabled()
                    }
                    if type == .dispatcharr {
                        TextField(model.loc("source_dispatcharr_profile_label"), text: $dispatcharrProfileField).autocorrectionDisabled()
                        SecureField(model.loc("source_dispatcharr_api_token_label"), text: $dispatcharrTokenField)
                    }
                    TextField(model.loc("source_field_epg_url"), text: $epgUrlField).autocorrectionDisabled()
                    TextField(model.loc("source_epg_offset_label"), text: $epgOffsetField)
                    #if os(tvOS)
                    HStack {
                        Text("\(model.loc("source_field_max_connections")): \(maxConnections)")
                        Spacer()
                        Button("-") {
                            if maxConnections > 1 { maxConnections -= 1 }
                        }
                        .buttonStyle(.bordered)
                        Button("+") {
                            if maxConnections < 16 { maxConnections += 1 }
                        }
                        .buttonStyle(.bordered)
                    }
                    #else
                    Stepper("\(model.loc("source_field_max_connections")): \(maxConnections)", value: $maxConnections, in: 1...16)
                    #endif
                    Picker(model.loc("source_classification_mode_label"), selection: $classificationMode) {
                        Text(model.loc("source_mode_smart_classifier")).tag(ClassificationMode.rawProviderSmartFilter)
                        Text(model.loc("source_mode_playlist_groups")).tag(ClassificationMode.curatedPassthrough)
                    }
                    TextField(model.loc("source_ua_override_label"), text: $userAgentField).autocorrectionDisabled()
                    HStack {
                        Button(model.loc("source_save_and_sync")) {
                            saveSource()
                        }
                        .buttonStyle(.borderedProminent)
                        if editingId != nil {
                            Button(model.loc("common_cancel")) {
                                resetEditor()
                            }
                            .buttonStyle(.bordered)
                        }
                    }
                }
            }
            .navigationTitle(sourcesTitle)
            .toolbar {
                ToolbarItem(placement: .confirmationAction) {
                    Button(model.loc("common_done")) { dismiss() }
                }
            }
        }
    }

    private var urlPlaceholder: String {
        switch type {
        case .m3uPlaylist: return "https://example.com/playlist.m3u"
        case .hdhomerun: return "http://192.168.1.x"
        case .dispatcharr: return "http://192.168.1.x:9191"
        default: return "http://server.example:8080"
        }
    }

    private func beginEditing(_ src: PlaylistSourceEntity) {
        guard !model.uiState.isMutationRestricted else { return }
        let sec = model.container.secretStore.getSecrets(sourceId: src.id)
        editingId = src.id
        editingSource = src
        editingSecrets = sec
        name = src.name
        type = SourceType.companion.fromString(raw: src.sourceType)
        classificationMode = ClassificationMode.companion.fromString(raw: src.classificationMode)
        maxConnections = max(1, Int(src.maxConnections))
        epgOffsetField = "\(src.epgOffsetMinutes)"
        userAgentField = src.userAgent
        epgUrlField = sec.epgUrl
        backupUrlField = sec.xtreamBackupBaseUrl
        fallbackUrlsField = sec.xtreamFallbackBaseUrls.joined(separator: ", ")
        fallbackUrlsModified = false
        dispatcharrProfileField = sec.dispatcharrProfile
        dispatcharrTokenField = sec.dispatcharrApiToken
        switch type {
        case .m3uPlaylist:
            urlField = sec.playlistUrl
            userField = ""
            passField = ""
            macField = ""
        case .xtream:
            urlField = sec.xtreamBaseUrl
            userField = sec.xtreamUsername
            passField = sec.xtreamPassword
            macField = ""
        case .stalker:
            urlField = sec.portalUrl
            userField = sec.portalUser
            passField = sec.portalPassword
            macField = sec.portalMac
        case .hdhomerun:
            urlField = sec.hdhomerunHost
            userField = ""
            passField = ""
            macField = ""
        case .dispatcharr:
            urlField = sec.dispatcharrUrl
            userField = sec.dispatcharrApiUsername
            passField = sec.dispatcharrApiPassword
            macField = ""
        default:
            urlField = sec.playlistUrl
        }
    }

    private func resetEditor() {
        editingId = nil
        editingSource = nil
        editingSecrets = nil
        name = ""
        urlField = ""
        backupUrlField = ""
        fallbackUrlsField = ""
        fallbackUrlsModified = false
        epgUrlField = ""
        epgOffsetField = "0"
        maxConnections = 1
        userField = ""
        passField = ""
        macField = ""
        userAgentField = ""
        dispatcharrProfileField = ""
        dispatcharrTokenField = ""
    }

    private func openGroupFilter(_ src: PlaylistSourceEntity) {
        groupEditSourceId = src.id
        selectedGroups = Set(SourceGroupFilter.shared.parseDisplayGroups(includedGroupsJson: src.includedGroupsJson))
        loadingGroups = true
        Task {
            availableGroups = (try? await model.store.fetchSourceAvailableGroups(sourceId: src.id)) ?? []
            loadingGroups = false
        }
    }

    static func parseClampedEpgOffsetMinutes(_ raw: String) -> Int32 {
        let parsed = Int(raw.trimmingCharacters(in: .whitespacesAndNewlines)) ?? 0
        return Int32(max(-720, min(720, parsed)))
    }

    private func saveSource() {
        let id = editingId ?? UUID().uuidString.lowercased()
        let prev = editingSource
        let prevSec = editingSecrets
        let clampedOffset = Self.parseClampedEpgOffsetMinutes(epgOffsetField)
        let src = AppleModelBuilders.shared.makePlaylistSource(
            id: id,
            name: name.isEmpty ? type.name : name,
            sourceType: type.name,
            classificationMode: classificationMode.name,
            priority: prev?.priority ?? Int32(model.uiState.sources.count),
            maxConnections: Int32(max(1, maxConnections)),
            includeUnmatchedGroups: prev?.includeUnmatchedGroups ?? false,
            includeSportsReplayVod: prev?.includeSportsReplayVod ?? true,
            userAgent: userAgentField.trimmingCharacters(in: .whitespacesAndNewlines),
            epgOffsetMinutes: clampedOffset,
            enabled: prev?.enabled ?? true,
            includedGroupsJson: prev?.includedGroupsJson,
            manualExpiryEpochSec: prev?.manualExpiryEpochSec
        )
        let cleanUrl = urlField.trimmingCharacters(in: .whitespacesAndNewlines)
        let previousXtream = prev?.sourceType == SourceType.xtream.name ? prevSec : nil
        let xtreamEndpoints = type == .xtream ? StreamUrlResolver.shared.resolveXtreamEditorEndpoints(
            previous: previousXtream,
            primaryUrl: cleanUrl,
            username: userField,
            password: passField,
            backupUrl: backupUrlField,
            fallbackUrls: fallbackUrlsModified
                ? StreamUrlResolver.shared.parseXtreamEditorFallbackUrls(text: fallbackUrlsField)
                : previousXtream?.xtreamFallbackBaseUrls ?? []
        ) : nil
        let sameTypeAsPrev = prev?.sourceType == type.name
        let secrets = AppleModelBuilders.shared.makeSourceSecrets(
            playlistUrl: type == .m3uPlaylist ? cleanUrl : "",
            epgUrl: epgUrlField.trimmingCharacters(in: .whitespacesAndNewlines),
            xtreamBaseUrl: xtreamEndpoints?.primaryBaseUrl ?? "",
            xtreamBackupBaseUrl: xtreamEndpoints?.backupBaseUrl ?? "",
            xtreamUsername: type == .xtream ? userField : "",
            xtreamPassword: type == .xtream ? passField : "",
            portalUrl: type == .stalker ? cleanUrl : "",
            portalMac: type == .stalker ? macField : "",
            portalUser: type == .stalker ? userField : "",
            portalPassword: type == .stalker ? passField : "",
            hdhomerunHost: type == .hdhomerun ? cleanUrl : "",
            dispatcharrUrl: type == .dispatcharr ? cleanUrl : "",
            dispatcharrProfile: type == .dispatcharr ? dispatcharrProfileField.trimmingCharacters(in: .whitespacesAndNewlines) : "",
            dispatcharrApiUsername: type == .dispatcharr ? userField : "",
            dispatcharrApiPassword: type == .dispatcharr ? passField : "",
            dispatcharrApiToken: type == .dispatcharr ? dispatcharrTokenField.trimmingCharacters(in: .whitespacesAndNewlines) : "",
            exportHeaderName: sameTypeAsPrev ? (prevSec?.exportHeaderName ?? "") : "",
            exportHeaderValue: sameTypeAsPrev ? (prevSec?.exportHeaderValue ?? "") : "",
            configuredMaxConnections: KotlinInt(value: Int32(max(1, maxConnections))),
            sharedConnectionAccount: prevSec?.sharedConnectionAccount ?? "",
            xtreamFallbackBaseUrls: xtreamEndpoints?.fallbackBaseUrls ?? []
        )
        model.store.saveSourceAndSync(source: src, secrets: secrets) { _ in KotlinUnit() }
        resetEditor()
    }
}

private struct CountryFilterSheet: View {
    @Environment(AppModel.self) private var model
    @Environment(\.dismiss) private var dismiss

    var body: some View {
        let st = model.uiState
        NavigationStack {
            List {
                Section {
                    Picker(model.loc("settings_country_filter_title"), selection: Binding(
                        get: { st.countryFilterMode },
                        set: { model.store.setCountryFilterMode(mode: $0) }
                    )) {
                        Text(model.loc("settings_country_filter_mode_include")).tag(CountryFilterMode.includeOnly)
                        Text(model.loc("settings_country_filter_mode_exclude")).tag(CountryFilterMode.excludeSelected)
                    }
                    .pickerStyle(.segmented)

                    Toggle(model.loc("settings_country_filter_include_untagged_title"), isOn: Binding(
                        get: { st.countryFilterIncludeUntagged },
                        set: { model.store.setCountryFilterIncludeUntagged(include: $0) }
                    ))
                }

                Section(model.loc("settings_country_filter_popular_header")) {
                    ForEach(CountryChannelFilter.shared.POPULAR_COUNTRIES, id: \.code) { preset in
                        let selected = st.allowedCountries.contains(preset.code)
                        Button {
                            model.store.toggleAllowedCountry(code: preset.code)
                        } label: {
                            HStack {
                                Text(preset.label)
                                Spacer()
                                if selected { Image(systemName: "checkmark") }
                            }
                        }
                    }
                }

                Section {
                    Button(model.loc("settings_country_filter_reset_btn"), role: .destructive) {
                        model.store.setAllowedCountries(codes: Set<String>())
                    }
                }
            }
            .navigationTitle(model.loc("settings_country_filter_dialog_title"))
            .toolbar {
                ToolbarItem(placement: .confirmationAction) {
                    Button(model.loc("common_done")) { dismiss() }
                }
            }
        }
    }
}

private struct SmbDvrSheet: View {
    @Environment(AppModel.self) private var model
    @Environment(\.dismiss) private var dismiss
    @State private var enabled = false
    @State private var host = ""
    @State private var share = ""
    @State private var subdir = "Dialbird"
    @State private var user = ""
    @State private var pass = ""
    @State private var domain = ""
    @State private var allowSmb2 = false

    var body: some View {
        let smb = model.uiState.smbDvr
        NavigationStack {
            Form {
                Toggle(model.loc("settings_dvr_smb_enable_title"), isOn: $enabled)
                TextField(model.loc("settings_dvr_smb_host_label"), text: $host).autocorrectionDisabled()
                TextField(model.loc("settings_dvr_smb_share_label"), text: $share).autocorrectionDisabled()
                TextField(model.loc("settings_dvr_smb_subdir_label"), text: $subdir).autocorrectionDisabled()
                TextField(model.loc("source_field_username"), text: $user).autocorrectionDisabled()
                SecureField(smb.hasPassword ? model.loc("settings_dvr_smb_password_saved_hint") : model.loc("source_field_password"), text: $pass)
                TextField(model.loc("settings_smb_domain_label"), text: $domain).autocorrectionDisabled()
                Toggle(model.loc("settings_dvr_smb_legacy_title"), isOn: $allowSmb2)

                if smb.testing {
                    ProgressView(model.loc("settings_dvr_smb_testing"))
                } else if let msg = smb.testResultMessage {
                    Text(msg).foregroundStyle((smb.testResultOk?.boolValue == true) ? .green : .red)
                }

                Button(model.loc("settings_dvr_smb_test_btn")) {
                    model.store.testSmbDvrConnection(
                        host: host,
                        share: share,
                        subdir: subdir,
                        username: user,
                        password: pass,
                        keepExistingPassword: pass.isEmpty,
                        domain: domain,
                        allowUnencryptedSmb2Fallback: allowSmb2
                    )
                }
                Button(model.loc("common_save")) {
                    model.store.saveSmbDvrConfig(
                        enabled: enabled,
                        host: host,
                        share: share,
                        subdir: subdir,
                        username: user,
                        password: pass,
                        keepExistingPassword: pass.isEmpty,
                        domain: domain,
                        allowUnencryptedSmb2Fallback: allowSmb2
                    )
                    dismiss()
                }
                .buttonStyle(.borderedProminent)
            }
            .navigationTitle(model.loc("settings_dvr_smb_dialog_title"))
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button(model.loc("common_close")) { dismiss() }
                }
            }
            .onAppear {
                enabled = smb.enabled
                host = smb.host
                share = smb.share
                subdir = smb.subdir.isEmpty ? "Dialbird" : smb.subdir
                user = smb.username
                domain = smb.domain
                allowSmb2 = smb.allowUnencryptedSmb2Fallback
            }
        }
    }
}

private struct CompanionPairingSheet: View {
    @Environment(AppModel.self) private var model
    @Environment(\.dismiss) private var dismiss
    @State private var host = ""
    @State private var port = "44789"
    @State private var pairingSecret = ""
    @State private var fingerprint = ""
    @State private var friendlyName = "Windows DVR PC"
    @State private var discovered: [DiscoveredCompanionServer] = []
    @State private var status = ""
    @State private var busy = false
    @State private var scanTask: Task<Void, Never>? = nil

    var body: some View {
        NavigationStack {
            Form {
                if let current = model.companionClient.currentServer {
                    Section(model.loc("companion_paired_section")) {
                        Text("\(current.friendlyName) (\(current.host):\(current.port))")
                        Text(String(current.serverFingerprint.prefix(32)) + "...")
                            .font(.caption)
                            .foregroundStyle(.secondary)
                        Button(model.loc("companion_unpair_btn"), role: .destructive) {
                            guard !model.uiState.isMutationRestricted else {
                                status = model.loc("parental_access_required")
                                return
                            }
                            do {
                                try model.companionClient.unpair()
                                status = ""
                                model.refreshCompanionStatus()
                            } catch {
                                status = error.localizedDescription
                            }
                        }
                        .disabled(model.uiState.isMutationRestricted)
                    }
                }

                Section(model.loc("companion_discover_section")) {
                    Button(model.loc("companion_scan_btn")) {
                        guard !model.uiState.isMutationRestricted else {
                            status = model.loc("parental_access_required")
                            return
                        }
                        scanTask?.cancel()
                        busy = true
                        scanTask = Task {
                            let found = await model.companionClient.discoverCompanionServers()
                            guard !Task.isCancelled else {
                                busy = false
                                return
                            }
                            discovered = found
                            busy = false
                        }
                    }
                    .disabled(busy || model.uiState.isMutationRestricted)
                    ForEach(discovered) { srv in
                        Button("\(srv.name) (\(srv.host):\(srv.port))") {
                            host = srv.host
                            port = "\(srv.port)"
                            friendlyName = srv.name
                        }
                        .disabled(model.uiState.isMutationRestricted)
                    }
                }

                Section(model.loc("companion_manual_section")) {
                    TextField(model.loc("companion_host_label"), text: $host).autocorrectionDisabled()
                    TextField(model.loc("companion_port_label"), text: $port)
                    Button(model.loc("companion_probe_btn")) {
                        guard !model.uiState.isMutationRestricted else {
                            status = model.loc("parental_access_required")
                            return
                        }
                        busy = true
                        Task {
                            do {
                                fingerprint = try await model.companionClient.probe(host: host, port: Int(port) ?? 44789)
                                status = fingerprint
                            } catch {
                                status = error.localizedDescription
                            }
                            busy = false
                        }
                    }
                    .disabled(busy || model.uiState.isMutationRestricted)
                    TextField(model.loc("companion_fingerprint_label"), text: $fingerprint).autocorrectionDisabled()
                    SecureField(model.loc("companion_secret_label"), text: $pairingSecret)
                    Button(model.loc("companion_pair_action")) {
                        guard !model.uiState.isMutationRestricted else {
                            status = model.loc("parental_access_required")
                            return
                        }
                        busy = true
                        Task {
                            do {
                                _ = try await model.companionClient.pair(
                                    host: host,
                                    port: Int(port) ?? 44789,
                                    pairingSecret: pairingSecret,
                                    expectedFingerprint: fingerprint,
                                    friendlyName: friendlyName
                                )
                                model.refreshCompanionStatus()
                                dismiss()
                            } catch {
                                status = error.localizedDescription
                            }
                            busy = false
                        }
                    }
                    .buttonStyle(.borderedProminent)
                    .disabled(busy || model.uiState.isMutationRestricted)
                    if !status.isEmpty {
                        Text(status).font(.caption).foregroundStyle(.secondary)
                    }
                }
            }
            .navigationTitle(model.loc("companion_title"))
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button(model.loc("common_close")) { dismiss() }
                }
            }
            .onDisappear {
                scanTask?.cancel()
                scanTask = nil
                busy = false
            }
        }
    }
}

private struct ParentalSheet: View {
    @Environment(AppModel.self) private var model
    @Environment(\.dismiss) private var dismiss
    @State private var pin = ""
    @State private var errorMsg = ""
    @State private var filterText = ""

    var body: some View {
        let st = model.uiState
        let p = st.parent
        NavigationStack {
            Form {
                if !p.enabled {
                    Section {
                        SecureField(model.loc("parental_pin_label"), text: $pin)
                        if !errorMsg.isEmpty {
                            Text(errorMsg).foregroundStyle(.red)
                        }
                        Button(model.loc("parental_set_pin")) {
                            guard !st.isKidsModeRestricted else { return }
                            submitPin(create: true)
                        }
                        .buttonStyle(.borderedProminent)
                        .disabled(st.isKidsModeRestricted)
                    }
                } else if p.restricted {
                    Section {
                        SecureField(model.loc("parental_pin_label"), text: $pin)
                        if !errorMsg.isEmpty {
                            Text(errorMsg).foregroundStyle(.red)
                        }
                        Button(model.loc("parental_unlock")) {
                            submitPin(create: false)
                        }
                        .buttonStyle(.borderedProminent)
                    }
                } else {
                    Section {
                        Toggle(model.loc("parental_lock_sports_replays"), isOn: Binding(
                            get: { p.lockReplays },
                            set: { val in
                                model.store.changeParentRules(
                                    rules: ParentRules(
                                        enabled: p.enabled,
                                        unlocked: p.unlocked,
                                        channels: p.channels,
                                        groups: p.groups,
                                        lockReplays: val,
                                        blockAdult: p.blockAdult,
                                        maxRating: p.maxRating
                                    )
                                )
                            }
                        ))
                        Button(model.loc("parental_lock_now")) {
                            model.store.lockParentalControls()
                            dismiss()
                        }
                        Button(model.loc("parental_turn_off_pin"), role: .destructive) {
                            model.store.disableParentalControls()
                            dismiss()
                        }
                    }

                    if !st.buckets.isEmpty {
                        Section(model.loc("guide_ctx_assign_group")) {
                            ForEach(st.buckets, id: \.self) { group in
                                let locked = p.groups.contains(group)
                                Button {
                                    var next = p.groups
                                    if locked { next.remove(group) } else { next.insert(group) }
                                    model.store.changeParentRules(
                                        rules: ParentRules(
                                            enabled: p.enabled,
                                            unlocked: p.unlocked,
                                            channels: p.channels,
                                            groups: next,
                                            lockReplays: p.lockReplays,
                                            blockAdult: p.blockAdult,
                                            maxRating: p.maxRating
                                        )
                                    )
                                } label: {
                                    HStack {
                                        Text(group)
                                        Spacer()
                                        Text(locked ? model.loc("parental_locked_status") : model.loc("parental_allowed_item", group))
                                            .font(.caption)
                                            .foregroundStyle(locked ? .red : .secondary)
                                    }
                                }
                            }
                        }
                    }

                    if !st.allEnabledChannels.isEmpty {
                        Section(model.loc("nav_all_channels")) {
                            TextField(model.loc("parental_filter_list"), text: $filterText)
                            let q = filterText.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
                            let list = q.isEmpty ? Array(st.allEnabledChannels.prefix(60)) : Array(st.allEnabledChannels.filter {
                                $0.title.lowercased().contains(q) || $0.bucket.lowercased().contains(q)
                            }.prefix(60))
                            ForEach(list, id: \.channelId) { ch in
                                let locked = p.channels.contains(ch.channelId)
                                Button {
                                    var next = p.channels
                                    if locked { next.remove(ch.channelId) } else { next.insert(ch.channelId) }
                                    model.store.changeParentRules(
                                        rules: ParentRules(
                                            enabled: p.enabled,
                                            unlocked: p.unlocked,
                                            channels: next,
                                            groups: p.groups,
                                            lockReplays: p.lockReplays,
                                            blockAdult: p.blockAdult,
                                            maxRating: p.maxRating
                                        )
                                    )
                                } label: {
                                    HStack {
                                        Text(ch.title)
                                        Spacer()
                                        if locked {
                                            Image(systemName: "lock.fill").foregroundStyle(.red)
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
            .navigationTitle(model.loc("parental_card_title"))
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button(model.loc("common_close")) { dismiss() }
                }
            }
        }
    }

    private func submitPin(create: Bool) {
        errorMsg = ""
        Task {
            do {
                if let err = try await model.store.submitParentPin(pin: pin, create: create), !err.isEmpty {
                    errorMsg = err
                } else {
                    pin = ""
                    dismiss()
                }
            } catch {
                errorMsg = error.localizedDescription
            }
        }
    }
}

private struct BackupAndCloneSheet: View {
    @Environment(AppModel.self) private var model
    @Environment(\.dismiss) private var dismiss
    @State private var includeCreds = false
    @State private var passphrase = ""
    @State private var backupText = ""
    @State private var status = ""

    var body: some View {
        NavigationStack {
            Form {
                Section(model.loc("settings_backup_title")) {
                    Toggle(model.loc("settings_backup_export_creds"), isOn: $includeCreds)
                    if includeCreds {
                        SecureField(model.loc("settings_backup_passphrase_label"), text: $passphrase)
                    }
                    Button(model.loc("settings_backup_export_settings")) {
                        Task {
                            do {
                                backupText = try await model.store.exportBackupJson(includeCredentials: includeCreds, passphrase: passphrase.isEmpty ? nil : passphrase)
                                status = model.loc("settings_backup_exported")
                            } catch {
                                status = error.localizedDescription
                            }
                        }
                    }
                    #if !os(tvOS)
                    TextEditor(text: $backupText).frame(minHeight: 120)
                    #else
                    TextField(model.loc("settings_backup_json_label"), text: $backupText)
                    #endif
                    Button(model.loc("settings_backup_restore_btn")) {
                        Task {
                            do {
                                status = try await model.store.importBackupJson(
                                    rawJson: backupText,
                                    passphrase: passphrase.isEmpty ? nil : passphrase,
                                    allowPlaintextCredentials: false
                                )
                            } catch {
                                status = error.localizedDescription
                            }
                        }
                    }
                    if !status.isEmpty {
                        Text(status).font(.caption).foregroundStyle(.secondary)
                    }
                }
            }
            .navigationTitle(model.loc("settings_backup_title"))
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button(model.loc("common_close")) { dismiss() }
                }
            }
        }
    }
}

private struct JellyfinAuthSheet: View {
    @Environment(AppModel.self) private var model
    @Environment(\.dismiss) private var dismiss
    @State private var serverUrl = ""
    @State private var username = ""
    @State private var password = ""

    var body: some View {
        let jf = model.uiState.jellyfin
        NavigationStack {
            Form {
                if jf.isConfigured {
                    Text("\(jf.serverName) · \(jf.username)")
                    Button(model.loc("settings_jellyfin_disconnect_btn"), role: .destructive) {
                        model.store.disconnectJellyfin()
                        dismiss()
                    }
                } else {
                    TextField("http://jellyfin.local:8096", text: $serverUrl).autocorrectionDisabled()
                    TextField(model.loc("source_field_username"), text: $username).autocorrectionDisabled()
                    SecureField(model.loc("source_field_password"), text: $password)
                    Button(model.loc("settings_jellyfin_get_code_btn")) {
                        model.store.startJellyfinQuickConnect(rawServerUrl: serverUrl)
                    }
                    if !jf.quickConnectCode.isEmpty {
                        Text("\(model.loc("settings_jellyfin_quick_connect_tab")): \(jf.quickConnectCode)").font(.headline)
                    }
                    Button(model.loc("settings_jellyfin_sign_in_btn")) {
                        model.store.signInJellyfinWithPassword(rawServerUrl: serverUrl, username: username, password: password)
                    }
                    .buttonStyle(.borderedProminent)
                    if let err = jf.authError {
                        Text(err).foregroundStyle(.red)
                    }
                }
            }
            .navigationTitle(model.loc("jellyfin_label"))
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button(model.loc("common_close")) { dismiss() }
                }
            }
        }
    }
}

struct LicensesSheet: View {
    @Environment(AppModel.self) private var model
    @Environment(\.dismiss) private var dismiss

    struct BundledLicenseChunk: Identifiable, Equatable, Sendable {
        let id: String
        let text: String
    }

    struct BundledLicenseEntry: Identifiable, Equatable, Sendable {
        let id: String
        let file: String
        let chunks: [BundledLicenseChunk]
    }

    private struct NoticeInventory: Decodable {
        let notices: [String]
    }

    @State private var entries: [BundledLicenseEntry] = []
    @State private var didLoadEntries = false

    static func resolvedLicenseFileNames(inventoryJson: String) -> [String] {
        let introductoryFiles = ["THIRD-PARTY-NOTICES.txt", "NATIVE-SOURCE-OFFER.txt"]
        let notices = (try? JSONDecoder().decode(NoticeInventory.self, from: Data(inventoryJson.utf8)))?.notices
        let fallback = [
            "Apache-2.0.txt",
            "LGPL-2.1.txt",
            "LGPL-3.0.txt",
            "LGPL-3.0-GPL-reference.txt",
            "OFL-IBM-Plex-Sans.txt"
        ]
        var seen = Set(introductoryFiles)
        var ordered = introductoryFiles
        for name in (notices ?? fallback) where seen.insert(name).inserted {
            ordered.append(name)
        }
        return ordered
    }

    static func chunkLicenseText(
        _ rawText: String,
        maxLinesPerChunk: Int = 18,
        maxCharsPerChunk: Int = 1400
    ) -> [String] {
        let normalized = rawText.replacingOccurrences(of: "\r\n", with: "\n")
            .trimmingCharacters(in: .newlines)
        guard !normalized.isEmpty else { return [] }

        let lines = normalized.components(separatedBy: "\n")
        let lineLimit = max(1, maxLinesPerChunk)
        let charLimit = max(80, maxCharsPerChunk)

        var chunks: [String] = []
        var currentLines: [String] = []
        var currentChars = 0

        func flushCurrent() {
            while currentLines.first?.trimmingCharacters(in: .whitespaces).isEmpty == true {
                let removed = currentLines.removeFirst()
                currentChars = max(0, currentChars - removed.count - 1)
            }
            while currentLines.last?.trimmingCharacters(in: .whitespaces).isEmpty == true {
                let removed = currentLines.removeLast()
                currentChars = max(0, currentChars - removed.count - 1)
            }
            if !currentLines.isEmpty {
                chunks.append(currentLines.joined(separator: "\n"))
            }
            currentLines.removeAll(keepingCapacity: true)
            currentChars = 0
        }

        for line in lines {
            let isBlank = line.trimmingCharacters(in: .whitespaces).isEmpty
            if isBlank && currentLines.count >= max(1, lineLimit / 2) {
                flushCurrent()
                continue
            }
            if !currentLines.isEmpty &&
                (currentLines.count >= lineLimit || currentChars + line.count + 1 > charLimit) {
                flushCurrent()
            }
            if line.count > charLimit {
                var idx = line.startIndex
                while idx < line.endIndex {
                    let end = line.index(idx, offsetBy: charLimit, limitedBy: line.endIndex) ?? line.endIndex
                    chunks.append(String(line[idx..<end]))
                    idx = end
                }
            } else if !(isBlank && currentLines.isEmpty) {
                currentLines.append(line)
                currentChars += line.count + 1
            }
        }
        flushCurrent()
        return chunks
    }

    static func loadBundledLicenseEntries() -> [BundledLicenseEntry] {
        loadBundledLicenseEntries { assetName in
            AppleLanBridge.shared.readAssetText(assetName: assetName)
        }
    }

    static func loadBundledLicenseEntries(readAsset: (String) -> String) -> [BundledLicenseEntry] {
        let inventory = readAsset("Licenses/APPLE-NATIVE-INVENTORY.json")
        let files = resolvedLicenseFileNames(inventoryJson: inventory)
        return files.compactMap { file in
            let body = readAsset("Licenses/\(file)")
            let textChunks = chunkLicenseText(body)
            guard !textChunks.isEmpty else { return nil }
            let chunks = textChunks.enumerated().map { idx, chunk in
                BundledLicenseChunk(id: "\(file)#\(idx)", text: chunk)
            }
            return BundledLicenseEntry(id: file, file: file, chunks: chunks)
        }
    }

    var body: some View {
        NavigationStack {
            ScrollView {
                LazyVStack(alignment: .leading, spacing: 14) {
                    #if os(tvOS)
                    Button(action: {}) {
                        Text(model.loc("settings_licenses_intro"))
                            .font(.subheadline)
                            .foregroundStyle(.secondary)
                            .multilineTextAlignment(.leading)
                            .frame(maxWidth: .infinity, alignment: .leading)
                    }
                    .buttonStyle(.plain)
                    #else
                    Text(model.loc("settings_licenses_intro"))
                        .font(.subheadline)
                        .foregroundStyle(.secondary)
                    #endif

                    ForEach(entries) { entry in
                        #if os(tvOS)
                        Button(action: {}) {
                            Text(entry.file)
                                .font(.headline)
                                .frame(maxWidth: .infinity, alignment: .leading)
                        }
                        .buttonStyle(.plain)
                        #else
                        Text(entry.file)
                            .font(.headline)
                        #endif

                        ForEach(entry.chunks) { chunk in
                            #if os(tvOS)
                            Button(action: {}) {
                                Text(chunk.text)
                                    .font(.caption2.monospaced())
                                    .multilineTextAlignment(.leading)
                                    .frame(maxWidth: .infinity, alignment: .leading)
                            }
                            .buttonStyle(.plain)
                            #else
                            Text(chunk.text)
                                .font(.caption2.monospaced())
                                .frame(maxWidth: .infinity, alignment: .leading)
                            #endif
                        }
                        Divider()
                    }
                }
                .padding(20)
            }
            .navigationTitle(model.loc("settings_licenses_title"))
            .toolbar {
                ToolbarItem(placement: .confirmationAction) {
                    Button(model.loc("common_done")) { dismiss() }
                }
            }
            .task {
                guard !didLoadEntries else { return }
                let loaded = await Task.detached(priority: .userInitiated) {
                    LicensesSheet.loadBundledLicenseEntries()
                }.value
                entries = loaded
                didLoadEntries = true
            }
        }
    }
}

private struct UserSyncSheet: View {
    @Environment(AppModel.self) private var model
    @Environment(\.dismiss) private var dismiss

    @State private var enabled = false
    @State private var backend: UserSyncBackend = .none
    @State private var webDavUrl = ""
    @State private var webDavUser = ""
    @State private var webDavPassword = ""
    @State private var allowLanHttp = false
    @State private var smbRelativePath = "DialbirdSync/dialbird-sync.json"
    @State private var passphrase = ""
    @State private var busy = false

    var body: some View {
        let st = model.uiState
        let status = st.userSyncStatus

        NavigationStack {
            Form {
                Section(model.loc("settings_user_sync_title")) {
                    Text(model.loc("settings_user_sync_disclaimer"))
                        .font(.caption)
                        .foregroundStyle(.secondary)
                    Text(model.loc("settings_user_sync_e2e_hint"))
                        .font(.caption2)
                        .foregroundStyle(.secondary)
                    Toggle(model.loc("settings_user_sync_enable"), isOn: $enabled)
                    Picker(model.loc("settings_user_sync_backend"), selection: $backend) {
                        Text(model.loc("common_off")).tag(UserSyncBackend.none)
                        Text(model.loc("settings_user_sync_backend_smb")).tag(UserSyncBackend.smbNas)
                        Text(model.loc("settings_user_sync_backend_webdav")).tag(UserSyncBackend.webdav)
                    }
                }

                if backend == .smbNas {
                    Section(model.loc("settings_user_sync_backend_smb")) {
                        Text(st.smbDvr.enabled
                             ? "\(st.smbDvr.host)/\(st.smbDvr.share)"
                             : model.loc("settings_user_sync_smb_prereq"))
                            .font(.caption)
                            .foregroundStyle(.secondary)
                        TextField(model.loc("settings_user_sync_smb_path_label"), text: $smbRelativePath)
                            .autocorrectionDisabled()
                            .dialbirdTextFieldStyle()
                    }
                }

                if backend == .webdav {
                    Section(model.loc("settings_user_sync_backend_webdav")) {
                        TextField("https://nas.example/remote.php/dav/files/user/Dialbird", text: $webDavUrl)
                            .autocorrectionDisabled()
                            .dialbirdTextFieldStyle()
                        TextField(model.loc("source_field_username"), text: $webDavUser)
                            .autocorrectionDisabled()
                            .dialbirdTextFieldStyle()
                        SecureField(
                            status.hasPassword ? model.loc("settings_dvr_smb_password_saved_hint") : model.loc("source_field_password"),
                            text: $webDavPassword
                        )
                        Toggle(model.loc("settings_user_sync_webdav_lan_http"), isOn: $allowLanHttp)
                    }
                }

                Section(model.loc("settings_backup_passphrase_label")) {
                    SecureField(
                        status.hasPassphrase ? model.loc("settings_user_sync_passphrase_saved_hint") : model.loc("settings_user_sync_passphrase_hint"),
                        text: $passphrase
                    )
                }

                Section(model.loc("settings_user_sync_status_header")) {
                    if status.isTesting || status.isSyncing || busy {
                        ProgressView()
                    }
                    if let testMsg = status.testMessage, !testMsg.isEmpty {
                        Text(testMsg)
                            .foregroundStyle((status.testOk?.boolValue == true) ? .green : .red)
                    }
                    if !status.lastSyncSummary.isEmpty {
                        Text(status.lastSyncSummary)
                            .font(.caption)
                    }
                    if status.lastSyncEpochMs > 0 {
                        let tz = DialbirdTimeFormatter.resolvedTimeZone(useDeviceLocal: st.useDeviceLocalTimezone, manualId: st.manualTimezoneId)
                        Text(DialbirdTimeFormatter.formatDateAndTime(epochMs: status.lastSyncEpochMs, use24Hour: st.use24HourTime, timeZone: tz))
                            .font(.caption)
                            .foregroundStyle(.secondary)
                    }
                    if let err = status.lastSyncError, !err.isEmpty {
                        Text(err)
                            .font(.caption)
                            .foregroundStyle(.red)
                    }
                }

                Section {
                    Button(model.loc("settings_dvr_smb_test_btn")) {
                        saveAndRun(action: .test)
                    }
                    .disabled(busy)

                    Button(model.loc("common_save")) {
                        saveAndRun(action: .saveOnly)
                    }
                    .buttonStyle(.borderedProminent)
                    .disabled(busy)

                    Button(model.loc("common_sync_now")) {
                        saveAndRun(action: .syncNow)
                    }
                    .disabled(busy)

                    if status.isConfigured {
                        Button(model.loc("settings_user_sync_clear_btn"), role: .destructive) {
                            model.clearUserSyncConfig()
                            dismiss()
                        }
                    }
                }
            }
            .navigationTitle(model.loc("settings_user_sync_title"))
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button(model.loc("common_close")) { dismiss() }
                }
            }
            .onAppear {
                let cfg = st.userSyncConfig
                enabled = cfg.enabled
                backend = cfg.backend
                webDavUrl = cfg.webDavBaseUrl
                webDavUser = cfg.webDavUsername
                allowLanHttp = cfg.webDavAllowPrivateLanHttp
                smbRelativePath = cfg.smbRelativePath.isEmpty ? "DialbirdSync/dialbird-sync.json" : cfg.smbRelativePath
            }
        }
    }

    private enum SyncSaveAction {
        case saveOnly
        case test
        case syncNow
    }

    private func saveAndRun(action: SyncSaveAction) {
        let cfg = AppleModelBuilders.shared.makeUserSyncConfig(
            enabled: enabled,
            backend: backend,
            webDavBaseUrl: webDavUrl.trimmingCharacters(in: .whitespacesAndNewlines),
            webDavUsername: webDavUser.trimmingCharacters(in: .whitespacesAndNewlines),
            webDavPassword: "",
            webDavAllowPrivateLanHttp: allowLanHttp,
            smbRelativePath: smbRelativePath.trimmingCharacters(in: .whitespacesAndNewlines),
            syncPassphrase: ""
        )
        busy = true
        Task {
            let saved = await model.saveUserSyncConfig(
                config: cfg,
                passwordOrToken: webDavPassword.isEmpty ? nil : webDavPassword,
                passphrase: passphrase.isEmpty ? nil : passphrase
            )
            if saved {
                switch action {
                case .saveOnly:
                    break
                case .test:
                    _ = await model.testUserSyncConnectionNow()
                case .syncNow:
                    _ = await model.syncNowWithUserRemoteAsync()
                }
            }
            busy = false
        }
    }
}

private struct TmdbSettingsSheet: View {
    @Environment(AppModel.self) private var model
    @Environment(\.dismiss) private var dismiss

    @State private var tokenInput = ""

    var body: some View {
        let st = model.uiState
        NavigationStack {
            Form {
                Section(model.loc("settings_tmdb_title")) {
                    Text(model.loc("settings_tmdb_disclaimer"))
                        .font(.caption)
                        .foregroundStyle(.secondary)
                    SecureField(
                        st.tmdbConfigured ? model.loc("settings_tmdb_token_saved_hint") : model.loc("settings_tmdb_token_placeholder"),
                        text: $tokenInput
                    )
                    Button(model.loc("common_save")) {
                        model.setTmdbReadToken(tokenInput)
                        dismiss()
                    }
                    .buttonStyle(.borderedProminent)
                    .disabled(tokenInput.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty)

                    if st.tmdbConfigured {
                        Button(model.loc("settings_tmdb_clear_btn"), role: .destructive) {
                            model.setTmdbReadToken("")
                            tokenInput = ""
                            dismiss()
                        }
                    }
                }
            }
            .navigationTitle(model.loc("settings_tmdb_title"))
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button(model.loc("common_close")) { dismiss() }
                }
            }
        }
    }
}

private struct PlexAuthSettingsSheet: View {
    @Environment(AppModel.self) private var model
    @Environment(\.dismiss) private var dismiss

    var body: some View {
        NavigationStack {
            ScrollView {
                VStack(alignment: .leading, spacing: 16) {
                    PlexQuickSignInCard(showManualSetupOption: true)
                    if model.uiState.plex.isConfigured {
                        HStack(spacing: 12) {
                            Button(model.loc("plex_race_route_btn")) {
                                model.racePlexEndpoints(forceRefresh: true)
                            }
                            .buttonStyle(.borderedProminent)
                            Button(model.loc("settings_plex_disconnect_btn"), role: .destructive) {
                                model.disconnectPlex()
                            }
                            .buttonStyle(.bordered)
                        }
                    }
                }
                .padding(20)
            }
            .navigationTitle(model.loc("settings_plex_sign_in_btn"))
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button(model.loc("common_close")) { dismiss() }
                }
            }
        }
    }
}

private struct PlexSmbSettingsSheet: View {
    @Environment(AppModel.self) private var model
    @Environment(\.dismiss) private var dismiss

    @State private var allowDirect = true
    @State private var hostOverride = ""
    @State private var username = ""
    @State private var password = ""
    @State private var domain = ""
    @State private var allowUnencrypted = false
    @State private var newPrefix = ""
    @State private var newShare = ""
    @State private var newSubdir = ""
    @State private var testResultMessage = ""
    @State private var testSucceeded = false
    @State private var isTesting = false

    var body: some View {
        let plex = model.uiState.plex
        NavigationStack {
            Form {
                Section(model.loc("settings_plex_smb_title")) {
                    Toggle(model.loc("settings_plex_smb_allow_direct_title"), isOn: $allowDirect)
                    TextField(model.loc("settings_plex_smb_host_label"), text: $hostOverride)
                    TextField(model.loc("settings_plex_smb_username_label"), text: $username)
                    SecureField(model.loc("settings_plex_smb_password_label"), text: $password)
                    TextField(model.loc("settings_plex_smb_domain_label"), text: $domain)
                    Toggle(model.loc("settings_plex_smb_fallback_title"), isOn: $allowUnencrypted)
                }

                Section(model.loc("settings_plex_smb_mappings_title", plex.smbMappings.count)) {
                    ForEach(plex.smbMappings, id: \.id) { mapping in
                        HStack {
                            VStack(alignment: .leading, spacing: 2) {
                                Text(mapping.serverPathPrefix)
                                    .font(DialbirdTheme.font(13, weight: .semibold))
                                let subdirPart = mapping.smbSubdir.isEmpty ? "" : "/\(mapping.smbSubdir)"
                                Text("smb://\(mapping.smbShare)\(subdirPart)")
                                    .font(DialbirdTheme.font(12))
                                    .foregroundStyle(.secondary)
                            }
                            Spacer()
                            Button(role: .destructive) {
                                let key = mapping.id.isEmpty ? mapping.serverPathPrefix : mapping.id
                                model.removePlexSmbMapping(key)
                            } label: {
                                Image(systemName: "trash")
                            }
                        }
                    }

                    TextField(model.loc("settings_plex_smb_prefix_label"), text: $newPrefix)
                    TextField(model.loc("settings_plex_smb_share_label"), text: $newShare)
                    TextField(model.loc("settings_plex_smb_subdir_label"), text: $newSubdir)
                    Button(model.loc("settings_plex_smb_add_mapping_btn")) {
                        let cleanPrefix = newPrefix.trimmingCharacters(in: .whitespacesAndNewlines)
                        let cleanShare = newShare.trimmingCharacters(in: .whitespacesAndNewlines)
                        let cleanSubdir = newSubdir.trimmingCharacters(in: .whitespacesAndNewlines)
                        guard !cleanPrefix.isEmpty, !cleanShare.isEmpty else { return }
                        model.upsertPlexSmbMapping(
                            PlexSmbPathMapping(
                                serverPathPrefix: cleanPrefix,
                                smbShare: cleanShare,
                                smbSubdir: cleanSubdir,
                                id: cleanPrefix
                            )
                        )
                        newPrefix = ""
                        newShare = ""
                        newSubdir = ""
                    }
                    .disabled(
                        newPrefix.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty ||
                        newShare.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty
                    )
                }

                Section {
                    Button {
                        saveAndTestRoute(plex: plex)
                    } label: {
                        HStack {
                            Text(model.loc("settings_plex_smb_save_btn"))
                            if isTesting {
                                Spacer()
                                ProgressView()
                            }
                        }
                    }
                    .buttonStyle(.borderedProminent)
                    .disabled(isTesting)

                    if !testResultMessage.isEmpty {
                        Text(testResultMessage)
                            .font(DialbirdTheme.font(12, weight: .medium))
                            .foregroundStyle(testSucceeded ? .green : .red)
                    }
                }
            }
            .navigationTitle(model.loc("settings_plex_smb_title"))
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button(model.loc("common_close")) { dismiss() }
                }
            }
            .onAppear {
                allowDirect = plex.allowSmbDirectPath
                hostOverride = plex.smbHostOverride
                username = plex.smbUsername
                domain = plex.smbDomain
                allowUnencrypted = plex.smbAllowUnencryptedSmb2Fallback
            }
        }
    }

    private func saveAndTestRoute(plex: PlexUiState) {
        model.updatePlexSmbCredentials(
            allowSmbDirectPath: allowDirect,
            smbHostOverride: hostOverride,
            smbUsername: username,
            smbPassword: password,
            keepExistingPassword: password.isEmpty && plex.hasSmbPassword,
            smbDomain: domain,
            smbAllowUnencryptedSmb2Fallback: allowUnencrypted
        )
        password = ""
        model.racePlexEndpoints(forceRefresh: true)

        let shareToTest = newShare.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty
            ? (plex.smbMappings.first?.smbShare ?? "")
            : newShare.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !shareToTest.isEmpty else {
            testSucceeded = true
            testResultMessage = model.loc("common_saved")
            return
        }

        let cfg = model.store.plexSecretStore.getPlexConfig()
        let activeBaseUrl = plex.activeBaseUrl
        isTesting = true
        DispatchQueue.global(qos: .userInitiated).async {
            let res = AppleSmbClient.shared.testPlexSmbShare(
                plexConfig: cfg,
                activeBaseUrl: activeBaseUrl,
                shareName: shareToTest
            )
            DispatchQueue.main.async {
                isTesting = false
                testSucceeded = res.ok
                testResultMessage = res.detail
            }
        }
    }
}

private struct PlexHomeSwitchSheet: View {
    @Environment(AppModel.self) private var model
    @Environment(\.dismiss) private var dismiss

    @State private var pinChallengeUser: PlexHomeUser?

    var body: some View {
        let plex = model.uiState.plex
        NavigationStack {
            List {
                Section(model.loc("plex_home_users_label")) {
                    ForEach(plex.homeUsers, id: \.uuid) { user in
                        Button {
                            if user.protected {
                                pinChallengeUser = user
                            } else {
                                Task {
                                    let ok = await model.switchPlexHomeUser(userUuid: user.uuid, pin: nil)
                                    if ok { dismiss() }
                                }
                            }
                        } label: {
                            HStack {
                                Text(user.title)
                                if user.protected {
                                    Image(systemName: "lock.fill")
                                        .font(.caption)
                                        .foregroundStyle(.secondary)
                                }
                                Spacer()
                                if user.uuid == plex.activeHomeUserUuid {
                                    Image(systemName: "checkmark.circle.fill")
                                        .foregroundStyle(Color.accentColor)
                                }
                            }
                        }
                    }
                }
            }
            .navigationTitle(model.loc("settings_plex_switch_user_btn"))
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button(model.loc("common_close")) { dismiss() }
                }
            }
            .onAppear {
                model.loadPlexHomeUsers()
            }
            .sheet(isPresented: Binding(
                get: { pinChallengeUser != nil },
                set: { if !$0 { pinChallengeUser = nil } }
            )) {
                if let user = pinChallengeUser {
                    PlexHomePinSheet(user: user)
                }
            }
        }
    }
}
