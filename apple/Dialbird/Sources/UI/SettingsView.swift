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
    @State private var showProviderHealthSheet = false
    @State private var showChannelGroupingSheet = false
    @State private var showDemoSheet = false
    @State private var kidsUnlockPinInput = ""
    @State private var kidsUnlockPinError = ""
    @State private var selectedDiagChannelId = ""

    private var languages: [DialbirdLocaleOption] {
        DialbirdLocales.options(systemDefaultLabel: model.loc("common_system_default"))
    }

    private static let manualTimezones: [(id: String, key: String)] = [
        ("America/New_York", "settings_tz_eastern"),
        ("America/Chicago", "settings_tz_central"),
        ("America/Denver", "settings_tz_mountain"),
        ("America/Los_Angeles", "settings_tz_pacific"),
        ("America/Anchorage", "settings_tz_alaska"),
        ("Pacific/Honolulu", "settings_tz_hawaii"),
        ("America/Mexico_City", "settings_tz_mexico_city"),
        ("America/Sao_Paulo", "settings_tz_sao_paulo"),
        ("Europe/London", "settings_tz_uk_utc"),
        ("Europe/Madrid", "settings_tz_madrid"),
        ("Europe/Paris", "settings_tz_paris"),
        ("Asia/Riyadh", "settings_tz_riyadh"),
        ("Asia/Dubai", "settings_tz_dubai"),
        ("Asia/Kolkata", "settings_tz_india_ist"),
        ("Asia/Shanghai", "settings_tz_china_cst"),
    ]

    private static func formatMinuteOfDay(_ rawMinute: Int, use24Hour: Bool) -> String {
        let normalized = ((rawMinute % 1440) + 1440) % 1440
        let hour24 = normalized / 60
        let minute = normalized % 60
        if use24Hour {
            return String(format: "%02lld:%02lld", Int64(hour24), Int64(minute))
        }
        let hour12 = (hour24 % 12 == 0) ? 12 : (hour24 % 12)
        let suffix = hour24 >= 12 ? "PM" : "AM"
        return String(format: "%lld:%02lld %@", Int64(hour12), Int64(minute), suffix)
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
                                        .buttonStyle(.dialbirdPillFocus)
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
                                        .buttonStyle(.dialbirdPillFocus)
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
                                        .buttonStyle(.dialbirdPillFocus)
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

                            if mods.iptvLive && !st.allEnabledChannels.isEmpty {
                                Divider().overlay(theme.cardDivider)

                                actionRow(
                                    title: model.loc("feed_group_manage"),
                                    subtitle: model.loc("feed_group_help"),
                                    button: model.loc("common_edit")
                                ) { showChannelGroupingSheet = true }
                            }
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

                // DVR, SMB NAS, Padding & Windows Companion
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

                        Divider().overlay(theme.cardDivider)

                        VStack(alignment: .leading, spacing: 6) {
                            Text(model.loc("settings_dvr_ad_skip_title"))
                                .font(DialbirdTheme.font(13, weight: .semibold))
                                .foregroundStyle(theme.textPrimary)
                            Text(model.loc("settings_dvr_ad_skip_subtitle"))
                                .font(DialbirdTheme.font(11))
                                .foregroundStyle(theme.textMuted)
                            Picker(model.loc("settings_dvr_ad_skip_title"), selection: Binding(
                                get: { st.commercialSkipMode },
                                set: { model.store.setCommercialSkipMode(mode: $0) }
                            )) {
                                Text(model.loc("common_off")).tag(CommercialSkipMode.off)
                                Text(model.loc("settings_dvr_ad_skip_prompt")).tag(CommercialSkipMode.prompt)
                                Text(model.loc("settings_dvr_ad_skip_auto")).tag(CommercialSkipMode.autoSkip)
                            }
                            .pickerStyle(.segmented)
                        }

                        VStack(alignment: .leading, spacing: 6) {
                            Text(model.loc("settings_dvr_ad_jump_title"))
                                .font(DialbirdTheme.font(13, weight: .semibold))
                                .foregroundStyle(theme.textPrimary)
                            ScrollView(.horizontal, showsIndicators: false) {
                                HStack(spacing: 8) {
                                    ForEach([30, 60, 120, 180], id: \.self) { sec in
                                        let label = sec < 60
                                            ? model.loc("common_seconds_short", Int64(sec))
                                            : model.loc("common_minutes_short", Int64(sec / 60))
                                        Button {
                                            model.store.setCommercialJumpSeconds(sec: Int32(sec))
                                        } label: {
                                            DialbirdPill(title: label, isSelected: Int(st.commercialJumpSec) == sec)
                                        }
                                        .buttonStyle(.dialbirdPillFocus)
                                    }
                                }
                            }
                        }

                        VStack(alignment: .leading, spacing: 6) {
                            Text(model.loc("settings_dvr_pre_padding_title"))
                                .font(DialbirdTheme.font(13, weight: .semibold))
                                .foregroundStyle(theme.textPrimary)
                            Text(model.loc("settings_dvr_pre_padding_sub"))
                                .font(DialbirdTheme.font(11))
                                .foregroundStyle(theme.textMuted)
                            ScrollView(.horizontal, showsIndicators: false) {
                                HStack(spacing: 8) {
                                    ForEach([0, 2, 5], id: \.self) { mins in
                                        Button {
                                            model.setDvrPadding(preMin: mins, postMin: Int(st.dvrPostPaddingMin))
                                        } label: {
                                            DialbirdPill(
                                                title: model.loc("common_minutes_short", Int64(mins)),
                                                isSelected: Int(st.dvrPrePaddingMin) == mins
                                            )
                                        }
                                        .buttonStyle(.dialbirdPillFocus)
                                    }
                                }
                            }
                        }

                        VStack(alignment: .leading, spacing: 6) {
                            Text(model.loc("settings_dvr_post_padding_title"))
                                .font(DialbirdTheme.font(13, weight: .semibold))
                                .foregroundStyle(theme.textPrimary)
                            Text(model.loc("settings_dvr_post_padding_sub"))
                                .font(DialbirdTheme.font(11))
                                .foregroundStyle(theme.textMuted)
                            ScrollView(.horizontal, showsIndicators: false) {
                                HStack(spacing: 8) {
                                    ForEach([0, 5, 15, 30, 60], id: \.self) { mins in
                                        let label = mins == 0
                                            ? model.loc("common_minutes_short", Int64(0))
                                            : model.loc("common_minutes_plus_short", Int64(mins))
                                        Button {
                                            model.setDvrPadding(preMin: Int(st.dvrPrePaddingMin), postMin: mins)
                                        } label: {
                                            DialbirdPill(title: label, isSelected: Int(st.dvrPostPaddingMin) == mins)
                                        }
                                        .buttonStyle(.dialbirdPillFocus)
                                    }
                                }
                            }
                        }
                    }
                    .disabled(st.isMutationRestricted)
                }

                // Offline Downloads Storage Cap
                if mods.hasAnyVod || !st.vodDownloads.isEmpty {
                    settingsCard(model.loc("settings_offline_max_storage_title")) {
                        ScrollView(.horizontal, showsIndicators: false) {
                            HStack(spacing: 8) {
                                ForEach([0, 2, 5, 10, 20, 50], id: \.self) { gb in
                                    let label = gb == 0
                                        ? model.loc("settings_offline_max_storage_unlimited")
                                        : "\(gb) GB"
                                    Button {
                                        _ = model.setOfflineStorageCapGb(gb)
                                    } label: {
                                        DialbirdPill(title: label, isSelected: model.offlineStorageCapGb == gb)
                                    }
                                    .buttonStyle(.dialbirdPillFocus)
                                }
                            }
                        }
                        #if os(tvOS)
                        Text(model.loc("vod_downloads_tvos_cache_warning"))
                            .font(DialbirdTheme.font(11))
                            .foregroundStyle(theme.textMuted)
                        #endif
                    }
                    .disabled(st.isMutationRestricted)
                }

                // Appearance, Language & Theme Schedule
                settingsCard(model.loc("settings_theme_mode")) {
                    Picker(model.loc("settings_theme_mode"), selection: Binding(
                        get: { st.themeMode },
                        set: { model.setThemeMode($0) }
                    )) {
                        Text(model.loc("theme_clubhouse_light")).tag(AppThemeMode.light)
                        Text(model.loc("theme_dark_oled")).tag(AppThemeMode.darkOled)
                        Text(model.loc("theme_dark_charcoal")).tag(AppThemeMode.darkCharcoal)
                        Text(model.loc("theme_scheduled")).tag(AppThemeMode.scheduled)
                        Text(model.loc("theme_follow_system")).tag(AppThemeMode.system)
                    }
                    .pickerStyle(.segmented)

                    if st.themeMode == .scheduled {
                        VStack(alignment: .leading, spacing: 6) {
                            Text(model.loc("settings_light_mode_start", Self.formatMinuteOfDay(Int(st.themeLightStartMin), use24Hour: st.use24HourTime)))
                                .font(DialbirdTheme.font(13, weight: .semibold))
                                .foregroundStyle(theme.textPrimary)
                            Text(model.loc("settings_light_mode_subtitle"))
                                .font(DialbirdTheme.font(11))
                                .foregroundStyle(theme.textMuted)
                            ScrollView(.horizontal, showsIndicators: false) {
                                HStack(spacing: 8) {
                                    ForEach([(-60, "settings_step_minus_1h"), (-30, "settings_step_minus_30m"), (30, "settings_step_plus_30m"), (60, "settings_step_plus_1h")], id: \.0) { step in
                                        Button {
                                            model.setThemeLightStartMin(Int(st.themeLightStartMin) + step.0)
                                        } label: {
                                            DialbirdPill(title: model.loc(step.1), isSelected: false)
                                        }
                                        .buttonStyle(.dialbirdPillFocus)
                                    }
                                }
                            }
                        }

                        VStack(alignment: .leading, spacing: 6) {
                            Text(model.loc("settings_oled_dark_start", Self.formatMinuteOfDay(Int(st.themeDarkStartMin), use24Hour: st.use24HourTime)))
                                .font(DialbirdTheme.font(13, weight: .semibold))
                                .foregroundStyle(theme.textPrimary)
                            Text(model.loc("settings_oled_dark_subtitle"))
                                .font(DialbirdTheme.font(11))
                                .foregroundStyle(theme.textMuted)
                            ScrollView(.horizontal, showsIndicators: false) {
                                HStack(spacing: 8) {
                                    ForEach([(-60, "settings_step_minus_1h"), (-30, "settings_step_minus_30m"), (30, "settings_step_plus_30m"), (60, "settings_step_plus_1h")], id: \.0) { step in
                                        Button {
                                            model.setThemeDarkStartMin(Int(st.themeDarkStartMin) + step.0)
                                        } label: {
                                            DialbirdPill(title: model.loc(step.1), isSelected: false)
                                        }
                                        .buttonStyle(.dialbirdPillFocus)
                                    }
                                }
                            }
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

                // Video, AFR, Buffering & Decoder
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
                                            title: model.loc("common_seconds_short", Int64(ms / 1000)),
                                            isSelected: Int(st.afrSwitchDelayMs) == ms
                                        )
                                    }
                                    .buttonStyle(.dialbirdPillFocus)
                                }
                            }
                        }
                    }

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

                    Divider().overlay(theme.cardDivider)

                    ScrollView(.horizontal, showsIndicators: false) {
                        HStack(spacing: 8) {
                            ForEach(UserAgentPresets.shared.PRESETS, id: \.id) { preset in
                                Button {
                                    model.store.setDefaultUserAgent(ua: preset.userAgent)
                                } label: {
                                    DialbirdPill(title: "UA: \(preset.label)", isSelected: st.defaultUserAgent == preset.userAgent)
                                }
                                .buttonStyle(.dialbirdPillFocus)
                            }
                        }
                    }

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

                // Audio: Output, Loudness, Sync Offset & Volume Boost
                settingsCard(model.loc("settings_audio_title")) {
                    Text(model.loc("settings_audio_subtitle"))
                        .font(DialbirdTheme.font(12))
                        .foregroundStyle(theme.textMuted)

                    VStack(alignment: .leading, spacing: 6) {
                        Text(model.loc("settings_audio_output_mode"))
                            .font(DialbirdTheme.font(13, weight: .semibold))
                            .foregroundStyle(theme.textPrimary)
                        Picker(model.loc("settings_audio_output_mode"), selection: Binding(
                            get: { st.audioOutputMode },
                            set: { model.store.setAudioOutputMode(mode: $0) }
                        )) {
                            Text(model.loc("player_audio_auto")).tag(AudioOutputMode.auto)
                            Text(model.loc("player_audio_hdmi_passthrough")).tag(AudioOutputMode.hdmiPassthrough)
                            Text(model.loc("player_audio_software_pcm")).tag(AudioOutputMode.softwarePcm)
                        }
                        .pickerStyle(.segmented)
                    }

                    Toggle(model.loc("settings_stereo_downmix_title"), isOn: Binding(
                        get: { st.stereoDownmix },
                        set: { model.store.setStereoDownmix(enabled: $0) }
                    ))
                    .foregroundStyle(theme.textPrimary)
                    Text(model.loc("settings_stereo_downmix_subtitle"))
                        .font(DialbirdTheme.font(11))
                        .foregroundStyle(theme.textMuted)

                    let passthrough = st.audioOutputMode == .hdmiPassthrough
                    VStack(alignment: .leading, spacing: 6) {
                        Text(model.loc("player_loudness_title"))
                            .font(DialbirdTheme.font(13, weight: .semibold))
                            .foregroundStyle(theme.textPrimary)
                        Text(model.loc(passthrough ? "player_loudness_passthrough_hint" : "settings_loudness_subtitle"))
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
                                    .disabled(passthrough)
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

                // Guide, Remote & Timezone Override
                settingsCard(model.loc("settings_guide_tz_mv_title")) {
                    Text(model.loc("settings_guide_tz_mv_subtitle"))
                        .font(DialbirdTheme.font(12))
                        .foregroundStyle(theme.textMuted)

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

                    Toggle(model.loc("settings_corner_clock_title"), isOn: Binding(
                        get: { st.showCornerClock },
                        set: { model.store.setShowCornerClock(enabled: $0) }
                    ))
                    .foregroundStyle(theme.textPrimary)
                    Text(model.loc("settings_corner_clock_subtitle"))
                        .font(DialbirdTheme.font(11))
                        .foregroundStyle(theme.textMuted)

                    Toggle(model.loc("settings_invert_zap_title"), isOn: Binding(
                        get: { st.invertChannelUpDown },
                        set: { model.store.setInvertChannelUpDown(enabled: $0) }
                    ))
                    .foregroundStyle(theme.textPrimary)
                    Text(model.loc("settings_invert_zap_subtitle"))
                        .font(DialbirdTheme.font(11))
                        .foregroundStyle(theme.textMuted)

                    Toggle(model.loc("settings_use_24h_title"), isOn: Binding(
                        get: { st.use24HourTime },
                        set: { model.setUse24HourTime($0) }
                    ))
                    .foregroundStyle(theme.textPrimary)

                    let activeTz = DialbirdTimeFormatter.resolvedTimeZone(
                        useDeviceLocal: st.useDeviceLocalTimezone,
                        manualId: st.manualTimezoneId
                    )
                    Toggle(model.loc("settings_use_device_tz_title"), isOn: Binding(
                        get: { st.useDeviceLocalTimezone },
                        set: { model.setUseDeviceLocalTimezone($0) }
                    ))
                    .foregroundStyle(theme.textPrimary)
                    Text(
                        st.useDeviceLocalTimezone
                            ? model.loc("settings_using_device_tz", activeTz.identifier)
                            : model.loc("settings_using_manual_tz", st.manualTimezoneId.isEmpty ? activeTz.identifier : st.manualTimezoneId)
                    )
                        .font(DialbirdTheme.font(11))
                        .foregroundStyle(theme.textMuted)

                    if !st.useDeviceLocalTimezone {
                        VStack(alignment: .leading, spacing: 6) {
                            Text(model.loc("settings_manual_tz_override"))
                                .font(DialbirdTheme.font(13, weight: .semibold))
                                .foregroundStyle(theme.textPrimary)
                            ScrollView(.horizontal, showsIndicators: false) {
                                HStack(spacing: 8) {
                                    ForEach(Self.manualTimezones, id: \.id) { tz in
                                        Button {
                                            model.setManualTimezoneId(tz.id)
                                        } label: {
                                            DialbirdPill(title: model.loc(tz.key), isSelected: st.manualTimezoneId == tz.id)
                                        }
                                        .buttonStyle(.dialbirdPillFocus)
                                    }
                                }
                            }
                        }
                    }

                    Toggle(model.loc("settings_auto_resume_title"), isOn: Binding(
                        get: { st.autoResumeLastChannel },
                        set: { model.store.setAutoResumeLastChannel(enabled: $0) }
                    ))
                    .foregroundStyle(theme.textPrimary)
                    Text(model.loc("settings_auto_resume_subtitle"))
                        .font(DialbirdTheme.font(11))
                        .foregroundStyle(theme.textMuted)

                    Toggle(model.loc("settings_show_offline_title"), isOn: Binding(
                        get: { st.showUnhealthyFeeds },
                        set: { model.store.setShowUnhealthyFeeds(show: $0) }
                    ))
                    .foregroundStyle(theme.textPrimary)
                    Text(model.loc("settings_show_offline_subtitle"))
                        .font(DialbirdTheme.font(11))
                        .foregroundStyle(theme.textMuted)
                }
                .disabled(st.isMutationRestricted)

                // Provider Health, Network Speed Test & 30s Channel Diagnostics
                if !st.isMutationRestricted {
                    diagnosticsCard(st)
                }

                // Security, Demo Mode, Clone & Backup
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

                    if !st.isMutationRestricted && !st.isProfileSelectionRequired {
                        Divider().overlay(theme.cardDivider)

                        actionRow(
                            title: model.loc("demo_title"),
                            subtitle: model.loc("demo_info"),
                            button: model.loc("demo_try")
                        ) { showDemoSheet = true }

                        Divider().overlay(theme.cardDivider)

                        actionRow(
                            title: model.loc("settings_personalization_title"),
                            subtitle: model.loc("settings_personalization_subtitle"),
                            button: model.loc("settings_rerun_wizard")
                        ) { model.store.openOnboardingWizard(startStep: 0) }
                    }

                    Divider().overlay(theme.cardDivider)

                    actionRow(
                        title: model.loc("settings_licenses_title"),
                        subtitle: "v\(Bundle.main.infoDictionary?["CFBundleShortVersionString"] as? String ?? "3.5.4") · MPVKit (LGPL), AMSMB2 (MIT/LGPL), KMP",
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
        .sheet(isPresented: $showProviderHealthSheet) { ProviderHealthSheet() }
        .sheet(isPresented: $showChannelGroupingSheet) { ChannelGroupingSheet() }
        .fullScreenCover(isPresented: $showDemoSheet) {
            DialbirdLocalDemoView(onExit: { showDemoSheet = false })
        }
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
            showProviderHealthSheet = false
            showChannelGroupingSheet = false
            showDemoSheet = false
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
            let enabledSources = st.sources.filter { $0.enabled }
            if !enabledSources.isEmpty {
                let failingCount = enabledSources.filter { src in
                    let g = st.guideHealthBySource[src.id]
                    let gErr = g?.lastGuideError.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
                    let pErr = src.lastSyncError.trimmingCharacters(in: .whitespacesAndNewlines)
                    return !pErr.isEmpty || !gErr.isEmpty
                }.count
                let guideSummary: String = {
                    if failingCount > 0 {
                        return "\(model.loc("provider_health_sync_error")) · \(model.loc("provider_health_programs")) \(st.guideHealth.totalGuideProgramsKept)"
                    }
                    return "\(enabledSources.count) · \(model.loc("provider_health_programs")) \(st.guideHealth.totalGuideProgramsKept)"
                }()

                actionRow(
                    title: model.loc("provider_health_title"),
                    subtitle: guideSummary,
                    button: model.loc("common_options")
                ) { showProviderHealthSheet = true }

                HStack(spacing: 10) {
                    Button(model.loc(st.isSyncing ? "common_syncing" : "settings_refresh_epg_only_btn")) {
                        model.store.syncEpgOnlyNow()
                    }
                    .buttonStyle(.bordered)
                    .disabled(st.isSyncing)

                    Button(model.loc(st.isSyncing ? "common_syncing" : "settings_sync_all")) {
                        model.store.syncAllSources()
                    }
                    .buttonStyle(.bordered)
                    .disabled(st.isSyncing)
                }

                Divider().overlay(theme.cardDivider)
            }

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
    @State private var exportHeaderNameField = ""
    @State private var exportHeaderValueField = ""
    @State private var sharedConnectionAccountField = ""
    @State private var manualExpiryDateField = ""
    @State private var includeUnmatchedGroups = false
    @State private var includeSportsReplayVod = true
    @State private var saveError: String?
    @State private var isSaving = false
    @State private var editingId: String?
    @State private var editingSource: PlaylistSourceEntity?
    @State private var editingSecrets: SourceSecrets?
    @State private var groupEditSourceId: String?
    @State private var groupEditSourceName = ""
    @State private var availableGroups: [SourceGroupSummary] = []
    @State private var selectedGroups: Set<String> = []
    @State private var loadingGroups = false

    var body: some View {
        let sourcesTitle = model.pluralLoc("sources", count: model.uiState.sources.count)
        let restricted = model.uiState.isMutationRestricted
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
                            if !src.lastSyncError.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty {
                                Text(src.lastSyncError)
                                    .font(.caption)
                                    .foregroundStyle(.red)
                                    .lineLimit(3)
                            }
                            HStack(spacing: 10) {
                                Button(model.loc("common_edit")) {
                                    beginEditing(src)
                                }
                                .buttonStyle(.bordered)
                                .disabled(restricted)
                                Button(src.enabled ? model.loc("common_hide") : model.loc("common_show")) {
                                    guard !model.uiState.isMutationRestricted else { return }
                                    model.store.toggleSourceEnabled(source: src, enabled: !src.enabled)
                                }
                                .buttonStyle(.bordered)
                                .disabled(restricted)
                                Button(model.loc("source_groups_filter_btn")) {
                                    openGroupFilter(src)
                                }
                                .buttonStyle(.bordered)
                                .disabled(restricted)
                                Button(model.loc("common_delete"), role: .destructive) {
                                    guard !model.uiState.isMutationRestricted else { return }
                                    if editingId == src.id {
                                        resetEditor()
                                    }
                                    model.store.deleteSource(sourceId: src.id)
                                }
                                .buttonStyle(.bordered)
                                .disabled(restricted)
                            }
                        }
                    }
                }

                if groupEditSourceId != nil {
                    Section(model.loc("source_groups_dialog_title", groupEditSourceName)) {
                        if loadingGroups {
                            ProgressView()
                        } else {
                            Button(model.loc("source_groups_import_all")) {
                                guard !model.uiState.isMutationRestricted else { return }
                                if let gid = groupEditSourceId {
                                    model.store.updateSourceIncludedGroups(sourceId: gid, selectedGroups: [])
                                }
                                groupEditSourceId = nil
                                groupEditSourceName = ""
                            }
                            .disabled(restricted)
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
                                .disabled(restricted)
                            }
                            Button(model.loc("source_groups_save_sync")) {
                                guard !model.uiState.isMutationRestricted else { return }
                                if let gid = groupEditSourceId {
                                    model.store.updateSourceIncludedGroups(sourceId: gid, selectedGroups: Array(selectedGroups))
                                }
                                groupEditSourceId = nil
                                groupEditSourceName = ""
                            }
                            .buttonStyle(.borderedProminent)
                            .disabled(restricted)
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
                    if type == .m3uPlaylist || type == .dispatcharr {
                        TextField(model.loc("source_header_name_label"), text: $exportHeaderNameField).autocorrectionDisabled()
                        SecureField(model.loc("source_header_value_label"), text: $exportHeaderValueField)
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
                    TextField(model.loc("source_shared_conn_label"), text: $sharedConnectionAccountField).autocorrectionDisabled()
                    Text(model.loc("source_shared_conn_hint"))
                        .font(.caption)
                        .foregroundStyle(.secondary)

                    if type != .dispatcharr {
                        Picker(model.loc("source_classification_mode_label"), selection: $classificationMode) {
                            Text(model.loc("source_mode_smart_classifier")).tag(ClassificationMode.rawProviderSmartFilter)
                            Text(model.loc("source_mode_playlist_groups")).tag(ClassificationMode.curatedPassthrough)
                        }
                        if classificationMode == .rawProviderSmartFilter {
                            Toggle(model.loc("source_other_groups_title"), isOn: $includeUnmatchedGroups)
                            Text(model.loc("source_other_groups_sub"))
                                .font(.caption)
                                .foregroundStyle(.secondary)
                        }
                        Toggle(model.loc("source_sports_replays_title"), isOn: $includeSportsReplayVod)
                        Text(model.loc(type == .m3uPlaylist ? "source_sports_replays_m3u_sub" : "source_sports_replays_provider_sub"))
                            .font(.caption)
                            .foregroundStyle(.secondary)
                    }

                    VStack(alignment: .leading, spacing: 6) {
                        Text(model.loc("source_expiry_date_label"))
                            .font(.subheadline)
                        TextField(model.loc("source_expiry_date_placeholder"), text: $manualExpiryDateField)
                            .autocorrectionDisabled()
                        Text(model.loc("source_expiry_date_hint"))
                            .font(.caption)
                            .foregroundStyle(.secondary)
                        ScrollView(.horizontal, showsIndicators: false) {
                            HStack(spacing: 8) {
                                Button(model.loc("source_expiry_preset_30d")) {
                                    applyExpiryPreset(days: 30, months: 0, years: 0)
                                }
                                .buttonStyle(.bordered)
                                Button(model.loc("source_expiry_preset_90d")) {
                                    applyExpiryPreset(days: 90, months: 0, years: 0)
                                }
                                .buttonStyle(.bordered)
                                Button(model.loc("source_expiry_preset_6m")) {
                                    applyExpiryPreset(days: 0, months: 6, years: 0)
                                }
                                .buttonStyle(.bordered)
                                Button(model.loc("source_expiry_preset_1y")) {
                                    applyExpiryPreset(days: 0, months: 0, years: 1)
                                }
                                .buttonStyle(.bordered)
                                if !manualExpiryDateField.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty {
                                    Button(model.loc("common_clear")) {
                                        manualExpiryDateField = ""
                                        saveError = nil
                                    }
                                    .buttonStyle(.bordered)
                                }
                            }
                        }
                    }

                    TextField(model.loc("source_ua_override_label"), text: $userAgentField).autocorrectionDisabled()

                    if let err = saveError, !err.isEmpty {
                        Text(err)
                            .font(.caption)
                            .foregroundStyle(.red)
                    }

                    HStack {
                        Button(model.loc(isSaving ? "source_saving" : "source_save_and_sync")) {
                            saveSource()
                        }
                        .buttonStyle(.borderedProminent)
                        .disabled(isSaving || restricted)
                        if editingId != nil {
                            Button(model.loc("common_cancel")) {
                                resetEditor()
                            }
                            .buttonStyle(.bordered)
                            .disabled(isSaving)
                        }
                    }
                }
                .disabled(restricted)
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

    private var activeEditorTimeZone: TimeZone {
        DialbirdTimeFormatter.resolvedTimeZone(
            useDeviceLocal: model.uiState.useDeviceLocalTimezone,
            manualId: model.uiState.manualTimezoneId
        )
    }

    private func formatExpiryIsoDate(_ epochSec: Int64?) -> String {
        guard let epochSec, epochSec > 0 else { return "" }
        var cal = Calendar(identifier: .gregorian)
        cal.timeZone = activeEditorTimeZone
        let comps = cal.dateComponents([.year, .month, .day], from: Date(timeIntervalSince1970: TimeInterval(epochSec)))
        guard let y = comps.year, let m = comps.month, let d = comps.day else { return "" }
        return String(format: "%04lld-%02lld-%02lld", Int64(y), Int64(m), Int64(d))
    }

    private func parseExpiryIsoDate(_ raw: String) -> Int64? {
        let trimmed = raw.trimmingCharacters(in: .whitespacesAndNewlines)
        let parts = trimmed.split(separator: "-", omittingEmptySubsequences: false)
        guard parts.count == 3,
              parts[0].count == 4, parts[1].count == 2, parts[2].count == 2,
              let year = Int(parts[0]), (2000...2100).contains(year),
              let month = Int(parts[1]), (1...12).contains(month),
              let day = Int(parts[2]), (1...31).contains(day) else {
            return nil
        }
        var cal = Calendar(identifier: .gregorian)
        cal.timeZone = activeEditorTimeZone
        var comps = DateComponents()
        comps.calendar = cal
        comps.timeZone = activeEditorTimeZone
        comps.year = year
        comps.month = month
        comps.day = day
        comps.hour = 23
        comps.minute = 59
        comps.second = 59
        guard let date = cal.date(from: comps) else { return nil }
        let check = cal.dateComponents([.year, .month, .day], from: date)
        guard check.year == year, check.month == month, check.day == day else { return nil }
        return Int64(date.timeIntervalSince1970)
    }

    private func applyExpiryPreset(days: Int, months: Int, years: Int) {
        var cal = Calendar(identifier: .gregorian)
        cal.timeZone = activeEditorTimeZone
        var delta = DateComponents()
        delta.day = days
        delta.month = months
        delta.year = years
        guard let target = cal.date(byAdding: delta, to: Date()) else { return }
        let comps = cal.dateComponents([.year, .month, .day], from: target)
        guard let y = comps.year, let m = comps.month, let d = comps.day else { return }
        manualExpiryDateField = String(format: "%04lld-%02lld-%02lld", Int64(y), Int64(m), Int64(d))
        saveError = nil
    }

    private func beginEditing(_ src: PlaylistSourceEntity) {
        guard !model.uiState.isMutationRestricted else { return }
        let sec = model.container.secretStore.getSecrets(sourceId: src.id)
        editingId = src.id
        editingSource = src
        editingSecrets = sec
        saveError = nil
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
        exportHeaderNameField = sec.exportHeaderName
        exportHeaderValueField = sec.exportHeaderValue
        sharedConnectionAccountField = sec.sharedConnectionAccount
        manualExpiryDateField = formatExpiryIsoDate(src.manualExpiryEpochSec?.int64Value)
        includeUnmatchedGroups = src.includeUnmatchedGroups
        includeSportsReplayVod = src.includeSportsReplayVod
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
        saveError = nil
        isSaving = false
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
        exportHeaderNameField = ""
        exportHeaderValueField = ""
        sharedConnectionAccountField = ""
        manualExpiryDateField = ""
        includeUnmatchedGroups = false
        includeSportsReplayVod = true
    }

    private func openGroupFilter(_ src: PlaylistSourceEntity) {
        guard !model.uiState.isMutationRestricted else { return }
        groupEditSourceId = src.id
        groupEditSourceName = src.name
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
        guard !model.uiState.isMutationRestricted else {
            saveError = model.loc("parental_access_required")
            return
        }
        guard !isSaving else { return }

        let trimmedName = name.trimmingCharacters(in: .whitespacesAndNewlines)
        let cleanUrl = urlField.trimmingCharacters(in: .whitespacesAndNewlines)
        let cleanEpgUrl = epgUrlField.trimmingCharacters(in: .whitespacesAndNewlines)
        let cleanHeaderName = exportHeaderNameField.trimmingCharacters(in: .whitespacesAndNewlines)
        let sanitizedHeaderValue = StreamUrlResolver.shared.sanitizeHeaderValue(rawValue: exportHeaderValueField)
        let trimmedOffset = epgOffsetField.trimmingCharacters(in: .whitespacesAndNewlines)
        let trimmedExpiry = manualExpiryDateField.trimmingCharacters(in: .whitespacesAndNewlines)

        if (type == .m3uPlaylist || type == .xtream) && !StreamUrlResolver.shared.isSafeHttpUrl(url: cleanUrl) {
            saveError = model.loc("source_err_m3u_url")
            return
        }
        if !cleanEpgUrl.isEmpty && !StreamUrlResolver.shared.isSafeHttpUrl(url: cleanEpgUrl) {
            saveError = model.loc("source_err_xmltv_http")
            return
        }
        if type == .m3uPlaylist || type == .dispatcharr {
            if !exportHeaderValueField.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty && sanitizedHeaderValue.isEmpty {
                saveError = model.loc("source_err_header_value")
                return
            }
            if !cleanHeaderName.isEmpty && !StreamUrlResolver.shared.isValidCustomHeaderName(rawName: cleanHeaderName) {
                saveError = model.loc("source_err_header_name")
                return
            }
        }
        if !trimmedOffset.isEmpty {
            guard let parsedOffset = Int(trimmedOffset), (-720...720).contains(parsedOffset) else {
                saveError = model.loc("source_err_epg_offset")
                return
            }
        }
        var parsedExpiry: KotlinLong? = nil
        if !trimmedExpiry.isEmpty {
            guard let epochSec = parseExpiryIsoDate(trimmedExpiry) else {
                saveError = model.loc("source_err_expiry_date")
                return
            }
            parsedExpiry = KotlinLong(value: epochSec)
        }

        let id = editingId ?? UUID().uuidString.lowercased()
        let prev = editingSource
        let prevSec = editingSecrets
        let clampedOffset = Self.parseClampedEpgOffsetMinutes(epgOffsetField)
        let isDispatcharr = type == .dispatcharr
        let src = AppleModelBuilders.shared.makePlaylistSource(
            id: id,
            name: trimmedName.isEmpty ? type.name : trimmedName,
            sourceType: type.name,
            classificationMode: isDispatcharr ? ClassificationMode.curatedPassthrough.name : classificationMode.name,
            priority: prev?.priority ?? Int32(model.uiState.sources.count),
            maxConnections: Int32(max(1, maxConnections)),
            includeUnmatchedGroups: isDispatcharr ? true : includeUnmatchedGroups,
            includeSportsReplayVod: isDispatcharr ? false : includeSportsReplayVod,
            userAgent: userAgentField.trimmingCharacters(in: .whitespacesAndNewlines),
            epgOffsetMinutes: clampedOffset,
            enabled: prev?.enabled ?? true,
            includedGroupsJson: isDispatcharr ? nil : prev?.includedGroupsJson,
            manualExpiryEpochSec: parsedExpiry
        )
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
        let allowExportHeaders = type == .m3uPlaylist || type == .dispatcharr
        let secrets = AppleModelBuilders.shared.makeSourceSecrets(
            playlistUrl: type == .m3uPlaylist ? cleanUrl : "",
            epgUrl: cleanEpgUrl,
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
            exportHeaderName: allowExportHeaders ? cleanHeaderName : "",
            exportHeaderValue: allowExportHeaders ? sanitizedHeaderValue : "",
            configuredMaxConnections: KotlinInt(value: Int32(max(1, maxConnections))),
            sharedConnectionAccount: sharedConnectionAccountField.trimmingCharacters(in: .whitespacesAndNewlines),
            xtreamFallbackBaseUrls: xtreamEndpoints?.fallbackBaseUrls ?? []
        )
        saveError = nil
        isSaving = true
        model.store.saveSourceAndSync(source: src, secrets: secrets) { saved in
            let ok = dialbirdUnwrapBool(saved)
            Task { @MainActor in
                isSaving = false
                if ok {
                    saveError = nil
                    resetEditor()
                } else {
                    saveError = model.loc("source_err_save_failed")
                }
            }
            return KotlinUnit()
        }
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
    @State private var probeTask: Task<Void, Never>? = nil
    @State private var pairTask: Task<Void, Never>? = nil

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
                        probeTask?.cancel()
                        busy = true
                        probeTask = Task {
                            do {
                                let probed = try await model.companionClient.probe(host: host, port: Int(port) ?? 44789)
                                guard !Task.isCancelled else {
                                    busy = false
                                    return
                                }
                                fingerprint = probed
                                status = probed
                            } catch {
                                guard !Task.isCancelled else {
                                    busy = false
                                    return
                                }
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
                        pairTask?.cancel()
                        busy = true
                        pairTask = Task {
                            do {
                                _ = try await model.companionClient.pair(
                                    host: host,
                                    port: Int(port) ?? 44789,
                                    pairingSecret: pairingSecret,
                                    expectedFingerprint: fingerprint,
                                    friendlyName: friendlyName
                                )
                                guard !Task.isCancelled else {
                                    busy = false
                                    return
                                }
                                model.refreshCompanionStatus()
                                busy = false
                                dismiss()
                            } catch {
                                guard !Task.isCancelled else {
                                    busy = false
                                    return
                                }
                                status = error.localizedDescription
                                busy = false
                            }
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
                probeTask?.cancel()
                probeTask = nil
                pairTask?.cancel()
                pairTask = nil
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
                        // D-44: content limits enforced by ParentalGate while locked.
                        Toggle(model.loc("parental_block_adult_title"), isOn: Binding(
                            get: { p.blockAdult },
                            set: { val in
                                model.store.changeParentRules(
                                    rules: ParentRules(
                                        enabled: p.enabled,
                                        unlocked: p.unlocked,
                                        channels: p.channels,
                                        groups: p.groups,
                                        lockReplays: p.lockReplays,
                                        blockAdult: val,
                                        maxRating: p.maxRating
                                    )
                                )
                            }
                        ))
                        Text(model.loc("parental_block_adult_sub")).font(.caption).foregroundStyle(.secondary)
                        Picker(model.loc("parental_max_rating_title"), selection: Binding<String>(
                            get: { ParentalGate.shared.normalizeMaxRatingChoice(raw: p.maxRating) ?? "" },
                            set: { val in
                                model.store.changeParentRules(
                                    rules: ParentRules(
                                        enabled: p.enabled,
                                        unlocked: p.unlocked,
                                        channels: p.channels,
                                        groups: p.groups,
                                        lockReplays: p.lockReplays,
                                        blockAdult: p.blockAdult,
                                        maxRating: val.isEmpty ? nil : val
                                    )
                                )
                            }
                        )) {
                            Text(model.loc("parental_max_rating_off")).tag("")
                            Text("G / TV-G").tag("G")
                            Text("PG / TV-PG").tag("PG")
                            Text("PG-13 / TV-14").tag("PG-13")
                            Text("R / TV-MA").tag("R")
                        }
                        Text(model.loc("parental_max_rating_sub")).font(.caption).foregroundStyle(.secondary)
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
    @State private var exportPassphrase = ""
    @State private var restorePassphrase = ""
    @State private var backupText = ""
    @State private var status = ""

    var body: some View {
        let restricted = model.uiState.isMutationRestricted
        NavigationStack {
            Form {
                Section(model.loc("settings_backup_export_settings")) {
                    Toggle(model.loc("settings_backup_export_creds"), isOn: $includeCreds)
                        .disabled(restricted)
                    if includeCreds {
                        SecureField(model.loc("settings_backup_passphrase_label"), text: $exportPassphrase)
                            .disabled(restricted)
                    }
                    Button(model.loc("settings_backup_export_settings")) {
                        guard !model.uiState.isMutationRestricted else {
                            status = model.loc("parental_access_required")
                            return
                        }
                        Task {
                            do {
                                backupText = try await model.store.exportBackupJson(
                                    includeCredentials: includeCreds,
                                    passphrase: exportPassphrase.isEmpty ? nil : exportPassphrase
                                )
                                status = model.loc("settings_backup_exported")
                            } catch {
                                status = error.localizedDescription
                            }
                        }
                    }
                    .disabled(restricted)
                }

                Section(model.loc("settings_backup_restore_action")) {
                    #if !os(tvOS)
                    TextEditor(text: $backupText).frame(minHeight: 120)
                    #else
                    TextField(model.loc("settings_backup_json_label"), text: $backupText)
                    #endif
                    // Always expose a dedicated Restore passphrase field regardless of the Export toggle
                    // so encrypted backups can always be decrypted on restore (VP1-APP-10).
                    SecureField(model.loc("settings_backup_passphrase_label"), text: $restorePassphrase)
                        .disabled(restricted)
                    Button(model.loc("settings_backup_restore_action")) {
                        guard !model.uiState.isMutationRestricted else {
                            status = model.loc("parental_access_required")
                            return
                        }
                        let trimmedJson = backupText.trimmingCharacters(in: .whitespacesAndNewlines)
                        guard !trimmedJson.isEmpty else {
                            status = model.loc("settings_backup_paste_first")
                            return
                        }
                        Task {
                            do {
                                status = try await model.store.importBackupJson(
                                    rawJson: trimmedJson,
                                    passphrase: restorePassphrase.isEmpty ? nil : restorePassphrase,
                                    allowPlaintextCredentials: false
                                )
                            } catch {
                                status = error.localizedDescription
                            }
                        }
                    }
                    .buttonStyle(.borderedProminent)
                    .disabled(restricted)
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
                    .buttonStyle(.dialbirdFocus(cornerRadius: 8, focusedScale: 1.01))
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
                        .buttonStyle(.dialbirdFocus(cornerRadius: 8, focusedScale: 1.01))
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
                            .buttonStyle(.dialbirdFocus(cornerRadius: 8, focusedScale: 1.01))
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

                Section(model.loc("settings_plex_smb_mappings_title", Int64(plex.smbMappings.count))) {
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

private struct ProviderHealthSheet: View {
    @Environment(AppModel.self) private var model
    @Environment(\.dialbirdTheme) private var theme
    @Environment(\.dismiss) private var dismiss

    @State private var selectedSourceId = ""

    private func sanitizedProviderName(_ src: PlaylistSourceEntity) -> String {
        let trimmed = src.name.trimmingCharacters(in: .whitespacesAndNewlines)
        return trimmed.isEmpty ? model.loc("provider_health_fallback") : trimmed
    }

    private func checkStatusKey(_ status: ProviderCheckStatus) -> String {
        switch status {
        case .checking: return "provider_health_checking"
        case .active: return "provider_health_active"
        case .inactive: return "provider_health_inactive"
        case .playlist: return "provider_health_playlist"
        case .unsupported: return "provider_health_unsupported"
        case .failed: return "provider_health_failed"
        case .timeout: return "provider_health_timeout"
        default: return "provider_health_failed"
        }
    }

    private func outcomeKey(_ outcome: StreamOutcome) -> String {
        switch outcome {
        case .picture: return "provider_health_rendered"
        case .audio: return "player_radio_station_badge"
        case .interrupted: return "provider_health_interrupted"
        case .stalled: return "provider_health_stalled"
        case .refused: return "provider_health_refused"
        case .busy: return "provider_health_busy"
        case .unavailable: return "provider_health_unavailable"
        default: return "provider_health_unavailable"
        }
    }

    var body: some View {
        let st = model.uiState
        let enabledSources = st.sources.filter { $0.enabled }
        let selectedSource = enabledSources.first(where: { $0.id == selectedSourceId }) ?? enabledSources.first

        NavigationStack {
            List {
                if enabledSources.isEmpty {
                    Section {
                        Text(model.loc("provider_health_none"))
                            .foregroundStyle(.secondary)
                    }
                } else {
                    Section(model.loc("provider_health_title")) {
                        Text(model.loc("provider_health_hint"))
                            .font(.caption)
                            .foregroundStyle(.secondary)
                        ScrollView(.horizontal, showsIndicators: false) {
                            HStack(spacing: 8) {
                                ForEach(enabledSources, id: \.id) { src in
                                    Button {
                                        selectedSourceId = src.id
                                    } label: {
                                        DialbirdPill(
                                            title: sanitizedProviderName(src),
                                            isSelected: selectedSource?.id == src.id
                                        )
                                    }
                                    .buttonStyle(.dialbirdPillFocus)
                                }
                            }
                            .padding(.vertical, 4)
                        }
                    }

                    if let src = selectedSource {
                        let health = model.providerHealthBySource[src.id]
                        let guide = st.guideHealthBySource[src.id]
                        let sourceRecs = st.recordings.filter { $0.sourceId == src.id }
                        let srcType = SourceType.companion.fromString(raw: src.sourceType)

                        Section(sanitizedProviderName(src)) {
                            if let check = health?.check {
                                let elapsed = check.elapsedMs.map { " · \($0.int64Value) ms" } ?? ""
                                Text(model.loc(checkStatusKey(check.status)) + elapsed)
                                    .font(.subheadline.weight(.semibold))
                                    .foregroundStyle(
                                        (check.status == .active || check.status == .playlist) ? theme.liveGreen
                                            : (check.status == .failed || check.status == .timeout || check.status == .inactive) ? theme.error
                                            : theme.accentText
                                    )
                            }

                            let guideLineParts: [String] = {
                                var parts = ["\(model.loc("provider_health_channels")) \(src.lastSyncChannelCount)"]
                                if let g = guide, g.epgConfigured {
                                    parts.append("\(model.loc("provider_health_programs")) \(g.programsKept)")
                                }
                                let hasSyncErr = !src.lastSyncError.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty
                                    || !(guide?.lastGuideError.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty ?? true)
                                if hasSyncErr {
                                    parts.append(model.loc("provider_health_sync_error"))
                                }
                                return parts
                            }()
                            Text(guideLineParts.joined(separator: "  ·  "))
                                .font(.caption)
                                .foregroundStyle(.secondary)

                            let avail = model.store.recordingAvailability(sourceId: src.id)
                            let availKey: String = {
                                if avail == .free { return "provider_health_free" }
                                if avail == .wouldPause { return "provider_health_pause" }
                                return "provider_health_full"
                            }()
                            let activeCount = sourceRecs.filter { $0.status == Recording.Companion.shared.ACTIVE }.count
                            let scheduledCount = sourceRecs.filter { $0.status == Recording.Companion.shared.SCHEDULED }.count
                            Text([
                                model.loc(availKey),
                                "\(model.loc("provider_health_recording")) \(activeCount)",
                                "\(model.loc("provider_health_scheduled")) \(scheduledCount)",
                            ].joined(separator: "  ·  "))
                                .font(.caption)
                                .foregroundStyle(.secondary)

                            if let health, !health.samples.isEmpty {
                                let total = health.samples.count
                                let successes = Int(health.successes)
                                let stalls = health.samples.filter { $0.outcome == .stalled }.count
                                let denied = health.samples.filter { $0.outcome == .refused || $0.outcome == .busy }.count
                                let other = max(0, total - successes - stalls - denied)
                                let relScore = health.reliability?.intValue ?? 0
                                let relParts: [String] = {
                                    var items = ["\(model.loc("provider_health_reliability")) \(relScore)% (\(successes)/\(total))"]
                                    if let median = health.medianStartMs {
                                        items.append("\(model.loc("provider_health_picture")) \(median.int64Value) ms")
                                    }
                                    return items
                                }()
                                Text(relParts.joined(separator: "  ·  "))
                                    .font(.caption.weight(.semibold))
                                Text([
                                    "\(model.loc("provider_health_stalls")) \(stalls)",
                                    "\(model.loc("provider_health_refusals")) \(denied)",
                                    "\(model.loc("provider_health_other")) \(other)",
                                ].joined(separator: "  ·  "))
                                    .font(.caption)
                                    .foregroundStyle(.secondary)

                                Text(model.loc("provider_health_latest"))
                                    .font(.caption.weight(.bold))
                                    .foregroundStyle(theme.accentText)

                                ForEach(Array(health.samples.suffix(5).reversed().enumerated()), id: \.offset) { _, sample in
                                    let sampleParts: [String] = {
                                        var items = [model.loc(outcomeKey(sample.outcome))]
                                        if let backend = sample.backend, !backend.isEmpty {
                                            items.append(backend)
                                        }
                                        if let firstPic = sample.firstPictureMs {
                                            items.append("\(firstPic.int64Value) ms")
                                        }
                                        if let bytes = sample.bytesRead {
                                            let b = bytes.int64Value
                                            items.append(b < 1024 ? "\(b) B" : "\(b / 1024) KiB")
                                        }
                                        return items
                                    }()
                                    Text(sampleParts.joined(separator: "  ·  "))
                                        .font(.caption)
                                        .foregroundStyle(.secondary)
                                }
                            } else {
                                Text(model.loc("provider_health_none"))
                                    .font(.caption)
                                    .foregroundStyle(.secondary)
                            }
                        }

                        Section {
                            if srcType == .m3uPlaylist || srcType == .xtream {
                                Button(model.loc("provider_health_run")) {
                                    model.checkProvider(sourceId: src.id)
                                }
                                .buttonStyle(.borderedProminent)
                                .disabled(health?.check?.status == .checking || st.isMutationRestricted)
                            }

                            Button(model.loc(st.isSyncing ? "common_syncing" : "settings_refresh_epg_only_btn")) {
                                model.store.syncEpgOnlyNow()
                            }
                            .disabled(st.isSyncing || st.isMutationRestricted)

                            Button(model.loc(st.isSyncing ? "common_syncing" : "settings_sync_all")) {
                                model.store.syncAllSources()
                            }
                            .disabled(st.isSyncing || st.isMutationRestricted)

                            if !model.providerHealthBySource.isEmpty {
                                Button(model.loc("common_clear"), role: .destructive) {
                                    model.clearProviderHealth()
                                }
                                .disabled(st.isMutationRestricted)
                            }
                        }
                    }
                }
            }
            .navigationTitle(model.loc("provider_health_title"))
            .toolbar {
                ToolbarItem(placement: .confirmationAction) {
                    Button(model.loc("common_done")) { dismiss() }
                }
            }
            .onAppear {
                model.refreshGuideHealth()
            }
        }
    }
}

private struct ChannelGroupingSheet: View {
    @Environment(AppModel.self) private var model
    @Environment(\.dialbirdTheme) private var theme
    @Environment(\.dismiss) private var dismiss

    @State private var channelQuery = ""
    @State private var peerQuery = ""
    @State private var selectedPrimaryId: String? = nil
    @State private var pendingChoice: AppleChannelGroupingChoice? = nil
    @State private var pendingResetChannelId: String? = nil

    private func providerDisplayName(sourceId: String, sourcesById: [String: String]) -> String {
        let name = sourcesById[sourceId]?.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
        return name.isEmpty ? model.loc("provider_health_fallback") : name
    }

    var body: some View {
        let st = model.uiState
        let restricted = st.isMutationRestricted
        let grouping = st.channelGrouping
        let eligibleSources = ChannelGrouping.Companion.shared.eligibleSources(sources: st.sources)
        let sourceNameById = Dictionary(
            st.sources.map { ($0.id, $0.name) },
            uniquingKeysWith: { first, _ in first }
        )
        let eligibleChannels = st.allEnabledChannels.filter { ch in
            grouping.isManaged(id: ch.channelId)
                || ChannelGrouping.Companion.shared.eligible(row: ch, sources: eligibleSources)
        }
        let filteredPrimaries: [ChannelEntity] = {
            let q = channelQuery.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
            let base = q.isEmpty
                ? eligibleChannels
                : eligibleChannels.filter {
                    $0.title.lowercased().contains(q)
                        || $0.bucket.lowercased().contains(q)
                }
            return Array(base.prefix(80))
        }()
        let activePrimary = selectedPrimaryId.flatMap { pid in
            eligibleChannels.first(where: { $0.channelId == pid })
        }

        NavigationStack {
            List {
                Section {
                    Text(model.loc("feed_group_help"))
                        .font(.caption)
                        .foregroundStyle(.secondary)
                    TextField(model.loc("guide_ctx_backup_search"), text: $channelQuery)
                }

                if let primary = activePrimary {
                    let isManaged = grouping.isManaged(id: primary.channelId)
                    let canManage = grouping.canBePrimary(id: primary.channelId) && st.allEnabledChannels.count > 1

                    Section(primary.title) {
                        if isManaged {
                            Text(model.loc(grouping.isSplit(id: primary.channelId) ? "feed_group_split_status" : "feed_group_merged_status"))
                                .font(.caption.weight(.semibold))
                                .foregroundStyle(theme.accentText)

                            if pendingResetChannelId == primary.channelId {
                                HStack(spacing: 10) {
                                    Button(model.loc("common_cancel")) {
                                        pendingResetChannelId = nil
                                    }
                                    .buttonStyle(.bordered)
                                    Button(model.loc("common_confirm"), role: .destructive) {
                                        guard !model.uiState.isMutationRestricted else { return }
                                        pendingResetChannelId = nil
                                        model.resetChannelGrouping(channelId: primary.channelId)
                                    }
                                    .buttonStyle(.borderedProminent)
                                    .disabled(restricted)
                                }
                            } else {
                                Button(model.loc("feed_group_reset"), role: .destructive) {
                                    pendingChoice = nil
                                    pendingResetChannelId = primary.channelId
                                }
                                .disabled(restricted)
                            }
                        }

                        if canManage {
                            TextField(model.loc("guide_ctx_backup_search"), text: $peerQuery)
                            let pq = peerQuery.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
                            let peerChoices: [(ChannelEntity, AppleChannelGroupingChoice)] = st.allEnabledChannels.compactMap { peer in
                                guard peer.channelId != primary.channelId else { return nil }
                                if !pq.isEmpty {
                                    let prov = providerDisplayName(sourceId: peer.sourceId, sourcesById: sourceNameById).lowercased()
                                    guard peer.title.lowercased().contains(pq)
                                        || peer.bucket.lowercased().contains(pq)
                                        || prov.contains(pq) else {
                                        return nil
                                    }
                                }
                                guard let choice = model.channelGroupingChoice(primary: primary, peer: peer) else {
                                    return nil
                                }
                                return (peer, choice)
                            }
                            let cappedPeers = Array(peerChoices.prefix(40))
                            if cappedPeers.isEmpty {
                                Text(model.loc("feed_group_empty"))
                                    .font(.caption)
                                    .foregroundStyle(.secondary)
                            } else {
                                ForEach(cappedPeers, id: \.0.channelId) { peer, choice in
                                    let peerLabel = "\(peer.title) · \(providerDisplayName(sourceId: peer.sourceId, sourcesById: sourceNameById))"
                                    let actionKey: String = {
                                        switch choice {
                                        case .split: return "feed_group_split"
                                        case .merge: return "feed_group_merge"
                                        }
                                    }()
                                    VStack(alignment: .leading, spacing: 6) {
                                        Button(model.loc(actionKey, peerLabel)) {
                                            pendingResetChannelId = nil
                                            pendingChoice = choice
                                        }
                                        .disabled(restricted)

                                        if pendingChoice == choice {
                                            HStack(spacing: 10) {
                                                Button(model.loc("common_cancel")) {
                                                    pendingChoice = nil
                                                }
                                                .buttonStyle(.bordered)
                                                Button(model.loc("common_confirm")) {
                                                    guard !model.uiState.isMutationRestricted else { return }
                                                    pendingChoice = nil
                                                    model.applyChannelGroupingChoice(choice)
                                                }
                                                .buttonStyle(.borderedProminent)
                                                .disabled(restricted)
                                            }
                                        }
                                    }
                                }
                            }
                        }

                        Button(model.loc("common_hide")) {
                            selectedPrimaryId = nil
                            peerQuery = ""
                            pendingChoice = nil
                            pendingResetChannelId = nil
                        }
                    }
                }

                Section(model.loc("nav_all_channels")) {
                    if filteredPrimaries.isEmpty {
                        Text(model.loc("feed_group_empty"))
                            .font(.caption)
                            .foregroundStyle(.secondary)
                    } else {
                        ForEach(filteredPrimaries, id: \.channelId) { ch in
                            let managed = grouping.isManaged(id: ch.channelId)
                            Button {
                                selectedPrimaryId = ch.channelId
                                peerQuery = ""
                                pendingChoice = nil
                                pendingResetChannelId = nil
                            } label: {
                                HStack {
                                    VStack(alignment: .leading, spacing: 2) {
                                        Text(ch.title)
                                            .font(.subheadline.weight(.semibold))
                                        Text("\(ch.bucket) · \(providerDisplayName(sourceId: ch.sourceId, sourcesById: sourceNameById))")
                                            .font(.caption)
                                            .foregroundStyle(.secondary)
                                    }
                                    Spacer()
                                    if managed {
                                        Text(model.loc(grouping.isSplit(id: ch.channelId) ? "feed_group_split_status" : "feed_group_merged_status"))
                                            .font(.caption2)
                                            .foregroundStyle(theme.accentText)
                                    }
                                    if selectedPrimaryId == ch.channelId {
                                        Image(systemName: "checkmark.circle.fill")
                                            .foregroundStyle(theme.accent)
                                    }
                                }
                            }
                        }
                    }
                }
            }
            .navigationTitle(model.loc("feed_group_manage"))
            .toolbar {
                ToolbarItem(placement: .confirmationAction) {
                    Button(model.loc("common_done")) { dismiss() }
                }
            }
        }
    }
}
