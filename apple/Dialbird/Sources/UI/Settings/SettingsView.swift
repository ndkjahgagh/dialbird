import SwiftUI
import DialbirdCore

struct SettingsView: View {
    @Environment(AppModel.self) var model
    @Environment(\.dialbirdTheme) var theme

    @State private var showSourcesSheet = false
    @State private var showCountrySheet = false
    @State private var showSmbSheet = false
    @State private var showCompanionSheet = false
    @State private var showParentalSheet = false
    @State private var showBackupSheet = false
    @State private var showLicensesSheet = false
    @State private var showPrivacySheet = false
    @State private var showJellyfinSheet = false
    @State private var showPlexAuthSheet = false
    @State private var showPlexSmbSheet = false
    @State private var showPlexHomeSheet = false
    @State private var showPlexDisconnectConfirm = false
    @State private var showProfilesManageSheet = false
    @State private var showUserSyncSheet = false
    @State private var showTmdbSheet = false
    @State var showProviderHealthSheet = false
    @State private var showChannelGroupingSheet = false
    @State private var showDemoSheet = false
    @State private var kidsUnlockPinInput = ""
    @State private var kidsUnlockPinError = ""
    @State var selectedDiagChannelId = ""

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

    private enum AppleAppearanceChoice: String, CaseIterable, Identifiable {
        case light
        case dark
        case auto

        var id: String { rawValue }
    }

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

                            if mods.iptvLive {
                                Divider().overlay(theme.cardDivider)
                                Toggle(model.loc("settings_title_optimizer_title"), isOn: Binding(
                                    get: { st.titleOptimizerEnabled },
                                    set: { model.store.setTitleOptimizerEnabled(enabled: $0) }
                                ))
                                .foregroundStyle(theme.textPrimary)
                                if st.titleOptimizerEnabled {
                                    Toggle(model.loc("settings_title_optimizer_strip_country_title"), isOn: Binding(
                                        get: { st.titleOptimizerStripCountryPrefixes },
                                        set: { model.store.setTitleOptimizerStripCountryPrefixes(strip: $0) }
                                    ))
                                    .foregroundStyle(theme.textPrimary)
                                }
                            }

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
                                Text(DialbirdTimeFormatter.formatDateAndTime(epochMs: st.userSyncStatus.lastSyncEpochMs, use24Hour: st.use24HourTime, timeZone: tz, locale: model.activeLocale))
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

                // Appearance, Language & Theme Schedule (Light / Dark / Auto with System or Scheduled)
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
                                label: model.loc("settings_light_mode_start", Self.formatMinuteOfDay(Int(st.themeLightStartMin), use24Hour: st.use24HourTime)),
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
                                label: model.loc("settings_oled_dark_start", Self.formatMinuteOfDay(Int(st.themeDarkStartMin), use24Hour: st.use24HourTime)),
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

                    #if os(tvOS)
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
                            get: { st.audioOutputMode == .softwarePcm ? AudioOutputMode.softwarePcm : AudioOutputMode.auto },
                            set: { model.store.setAudioOutputMode(mode: $0) }
                        )) {
                            Text(model.loc("player_audio_auto")).tag(AudioOutputMode.auto)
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

                    // M236: Apple AVFoundation decodes on-device to LPCM (no raw HDMI bitstream passthrough),
                    // so Broadcast Loudness remains active and is never disabled by a legacy synced passthrough pref.
                    let passthrough = false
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
                    ) {
                        guard !model.uiState.isKidsModeRestricted else { return }
                        showParentalSheet = true
                    }
                    .disabled(st.isKidsModeRestricted)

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
                        title: model.loc("common_privacy_policy"),
                        subtitle: model.loc("privacy_policy_url"),
                        button: model.loc("settings_licenses_view_text")
                    ) { showPrivacySheet = true }

                    Divider().overlay(theme.cardDivider)

                    actionRow(
                        title: model.loc("settings_licenses_title"),
                        subtitle: "v\(Bundle.main.infoDictionary?["CFBundleShortVersionString"] as? String ?? "3.6.3") · MPVKit (LGPL), AMSMB2 (MIT/LGPL), KMP",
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
        .sheet(isPresented: $showPrivacySheet) { ApplePrivacyPolicySheet() }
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
        if st.isKidsModeRestricted {
            showParentalSheet = false
        }
    }

    @ViewBuilder
    func settingsCard<Content: View>(_ title: String, @ViewBuilder content: @escaping () -> Content) -> some View {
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
    private func scheduleTimeControlRow(
        label: String,
        onStep: @escaping (Int) -> Void
    ) -> some View {
        HStack(spacing: 12) {
            Text(label)
                .font(DialbirdTheme.font(13, weight: .semibold).monospacedDigit())
                .foregroundStyle(theme.textPrimary)
                .lineLimit(2)
            Spacer(minLength: 8)
            HStack(spacing: 8) {
                Button {
                    onStep(-30)
                } label: {
                    DialbirdPill(title: model.loc("settings_step_minus_30m"), isSelected: false)
                }
                .buttonStyle(.dialbirdPillFocus)
                Button {
                    onStep(30)
                } label: {
                    DialbirdPill(title: model.loc("settings_step_plus_30m"), isSelected: false)
                }
                .buttonStyle(.dialbirdPillFocus)
            }
        }
    }

    @ViewBuilder
    func actionRow(title: String, subtitle: String, button: String, action: @escaping () -> Void) -> some View {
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

/// M216: In-app privacy policy sheet (App Store Guideline 5.1.1(i)) supporting both iOS (with web link) and tvOS.
struct ApplePrivacyPolicySheet: View {
    @Environment(AppModel.self) private var model
    @Environment(\.dismiss) private var dismiss

    var body: some View {
        let policyUrlString = model.loc("privacy_policy_url")
        NavigationStack {
            ScrollView {
                VStack(alignment: .leading, spacing: 14) {
                    Text(model.loc("settings_privacy_effective"))
                        .font(.caption)
                        .foregroundStyle(.secondary)

                    policySection("settings_privacy_h1", "settings_privacy_b1")
                    policySection("settings_privacy_h2", "settings_privacy_b2")
                    policySection("settings_privacy_h3", "settings_privacy_b3")
                    policySection("settings_privacy_h4", "settings_privacy_b4")
                    policySection("settings_privacy_h5", "settings_privacy_b5")
                    Text(model.loc("settings_privacy_b6"))
                        .font(.footnote)
                        .foregroundStyle(.secondary)

                    Divider()

                    #if os(tvOS)
                    Text(model.loc("settings_privacy_browser_unavailable"))
                        .font(.footnote)
                        .foregroundStyle(.secondary)
                    Text(policyUrlString)
                        .font(.footnote.monospaced())
                        .foregroundStyle(.primary)
                    #else
                    if let url = URL(string: policyUrlString) {
                        Link(model.loc("settings_privacy_open_public"), destination: url)
                            .buttonStyle(.borderedProminent)
                    } else {
                        Text(policyUrlString)
                            .font(.footnote.monospaced())
                    }
                    #endif
                }
                .padding(20)
            }
            .navigationTitle(model.loc("settings_privacy_title"))
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button(model.loc("common_close")) { dismiss() }
                }
            }
        }
    }

    @ViewBuilder
    private func policySection(_ headingKey: String, _ bodyKey: String) -> some View {
        VStack(alignment: .leading, spacing: 4) {
            Text(model.loc(headingKey))
                .font(.headline)
            Text(model.loc(bodyKey))
                .font(.footnote)
                .foregroundStyle(.secondary)
        }
    }
}
