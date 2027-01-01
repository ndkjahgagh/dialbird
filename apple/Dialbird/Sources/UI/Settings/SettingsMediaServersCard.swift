import SwiftUI
import DialbirdCore

/// Plex A/V, Sources/Services, Self-Hosted User Sync, DVR/Companion, and Offline Storage cards split from `SettingsView` (`A-MOD-1`).
extension SettingsView {
    @ViewBuilder
    func plexAvCard(_ st: MainUiState) -> some View {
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
            ) { activeSheet = .plexAuth }

            if plex.isConfigured && plex.homeUsers.count > 1 {
                Divider().overlay(theme.cardDivider)
                actionRow(
                    title: model.loc("plex_home_users_label"),
                    subtitle: plex.activeHomeUserTitle.isEmpty ? plex.username : plex.activeHomeUserTitle,
                    button: model.loc("settings_plex_switch_user_btn")
                ) { activeSheet = .plexHome }
            }

            Divider().overlay(theme.cardDivider)

            let smbSub: String = {
                if !plex.allowSmbDirectPath {
                    return model.loc("common_off")
                }
                let hostStr = plex.smbHostOverride.isEmpty ? (plex.activeRouteTier == .lanSmb ? model.loc("plex_route_lan_smb") : model.loc("common_auto")) : plex.smbHostOverride
                return "\(hostStr) · \(model.loc("settings_plex_smb_mappings_title", Int64(plex.smbMappings.count)))"
            }()
            actionRow(
                title: model.loc("settings_plex_smb_title"),
                subtitle: smbSub,
                button: model.loc("settings_dvr_smb_configure")
            ) { activeSheet = .plexSmb }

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
                        ForEach(DialbirdTheme.pgsBrightnessPresets, id: \.self) { pct in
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

    @ViewBuilder
    func sourcesAndServicesCard(_ st: MainUiState, sourcesTitle: String) -> some View {
        let mods = st.enabledModules
        settingsCard(sourcesTitle) {
            if mods.iptvLive || mods.iptvVod {
                actionRow(
                    title: sourcesTitle,
                    subtitle: model.syncStatusText,
                    button: model.loc("common_edit")
                ) { activeSheet = .sources }

                Divider().overlay(theme.cardDivider)

                let countrySummary = st.allowedCountries.isEmpty
                    ? model.loc("settings_country_filter_all")
                    : "\(st.countryFilterMode == .excludeSelected ? model.loc("settings_country_filter_mode_exclude") : model.loc("settings_country_filter_mode_include")): \(st.allowedCountries.sorted().joined(separator: ", "))"
                actionRow(
                    title: model.loc("settings_country_filter_title"),
                    subtitle: countrySummary,
                    button: model.loc("settings_country_filter_choose_btn")
                ) { activeSheet = .country }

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

                if mods.iptvLive && st.enabledChannelCount > 0 {
                    Divider().overlay(theme.cardDivider)
                    actionRow(
                        title: model.loc("feed_group_manage"),
                        subtitle: model.loc("feed_group_help"),
                        button: model.loc("common_edit")
                    ) { activeSheet = .channelGrouping }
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
                ) { activeSheet = .jellyfin }

                if st.jellyfin.isConfigured {
                    VStack(alignment: .leading, spacing: 6) {
                        Text(model.loc("settings_jellyfin_max_bitrate_title"))
                            .font(DialbirdTheme.font(13, weight: .semibold))
                            .foregroundStyle(theme.textPrimary)
                        ScrollView(.horizontal, showsIndicators: false) {
                            HStack(spacing: 8) {
                                ForEach(JellyfinBitratePresets.optionsBps, id: \.self) { bps in
                                    Button {
                                        model.store.setJellyfinMaxBitrateBps(bitrateBps: bps)
                                    } label: {
                                        DialbirdPill(
                                            title: JellyfinBitratePresets.label(for: bps, model: model),
                                            isSelected: st.jellyfin.maxStreamingBitrateBps == bps
                                        )
                                    }
                                    .buttonStyle(.dialbirdPillFocus)
                                }
                            }
                        }
                    }
                }
            }

            if mods.hasAnyVod {
                Divider().overlay(theme.cardDivider)
                actionRow(
                    title: model.loc("settings_tmdb_title"),
                    subtitle: st.tmdbConfigured ? model.loc("settings_tmdb_configured_sub") : model.loc("settings_tmdb_off_sub"),
                    button: st.tmdbConfigured ? model.loc("common_edit") : model.loc("common_add")
                ) { activeSheet = .tmdb }
            }
        }
        .disabled(st.isMutationRestricted)
    }

    @ViewBuilder
    func userSyncCard(_ st: MainUiState) -> some View {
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
            ) { activeSheet = .userSync }

            if st.userSyncStatus.isConfigured {
                HStack(spacing: 10) {
                    Button(model.loc("common_sync_now")) {
                        model.syncNowWithUserRemote()
                    }
                    .buttonStyle(.dialbirdPrimary)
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

            // S01 / C-H8: Per-store personalization damage recovery so an unreadable store can never
            // be wiped by tapping Keep when the other damaged store still has a recoverable base.
            let pHealth = model.settingsSlice.personalizationHealth
            let repairPolicy = Self.personalizationRepairPolicy(health: pHealth)
            if pHealth.hasDamage {
                Divider().overlay(theme.cardDivider)
                VStack(alignment: .leading, spacing: 10) {
                    Text(model.loc("settings_personalization_health_title"))
                        .font(DialbirdTheme.font(13, weight: .bold))
                        .foregroundStyle(theme.warning)
                    if !pHealth.message.isEmpty {
                        Text(pHealth.message)
                            .font(DialbirdTheme.font(12))
                            .foregroundStyle(theme.textMuted)
                    }
                    if repairPolicy.watchlistDamaged {
                        personalizationStoreRecoveryRow(
                            labelKey: "settings_personalization_watchlist_label",
                            canKeep: repairPolicy.canKeepWatchlist,
                            isRecoveryTruncated: repairPolicy.watchlistRecoveryTruncated,
                            isWatchlist: true
                        )
                    }
                    if repairPolicy.followedDamaged {
                        personalizationStoreRecoveryRow(
                            labelKey: "settings_personalization_followed_label",
                            canKeep: repairPolicy.canKeepFollowed,
                            isRecoveryTruncated: repairPolicy.followedRecoveryTruncated,
                            isWatchlist: false
                        )
                    }
                }
            }

            // S03 / S04 / P03: Outbox conflict & blocked entry resolver (Plex vs Jellyfin provider-labeled)
            let outbox = model.settingsSlice.outboxSyncStatus
            if outbox.hasUnresolved {
                Divider().overlay(theme.cardDivider)
                VStack(alignment: .leading, spacing: 8) {
                    Text(model.loc("settings_outbox_unresolved_title", Int64(outbox.conflictCount), Int64(outbox.blockedCount)))
                        .font(DialbirdTheme.font(13, weight: .bold))
                        .foregroundStyle(theme.warning)
                    ForEach(Array(outbox.conflicts.prefix(6)), id: \.stableOutboxRowId) { entry in
                        let providerName = model.loc(Self.outboxProviderKey(for: entry))
                        VStack(alignment: .leading, spacing: 4) {
                            HStack(spacing: 6) {
                                Text(providerName)
                                    .font(DialbirdTheme.font(10, weight: .bold))
                                    .padding(.horizontal, 6)
                                    .padding(.vertical, 2)
                                    .background(Capsule().fill(theme.pillIdle))
                                    .foregroundStyle(theme.accentText)
                                Text(model.loc(
                                    "settings_outbox_conflict_row",
                                    DialbirdTimeFormatter.formatDuration(ms: entry.positionMs),
                                    DialbirdTimeFormatter.formatDuration(ms: entry.conflictRemotePositionMs)
                                ))
                                .font(DialbirdTheme.font(11))
                                .foregroundStyle(theme.textPrimary)
                            }
                            HStack(spacing: 8) {
                                Button(model.loc("settings_outbox_use_local_btn")) {
                                    Task { _ = await model.resolveOutboxConflictUseLocal(entry) }
                                }
                                .buttonStyle(.bordered)
                                Button(model.loc("settings_outbox_use_server_btn")) {
                                    Task { _ = await model.resolveOutboxConflictUseServer(entry) }
                                }
                                .buttonStyle(.bordered)
                            }
                        }
                    }
                    ForEach(Array(outbox.blocked.prefix(6)), id: \.stableOutboxRowId) { entry in
                        let providerName = model.loc(Self.outboxProviderKey(for: entry))
                        HStack(spacing: 8) {
                            Text(providerName)
                                .font(DialbirdTheme.font(10, weight: .bold))
                                .padding(.horizontal, 6)
                                .padding(.vertical, 2)
                                .background(Capsule().fill(theme.pillIdle))
                                .foregroundStyle(theme.accentText)
                            Text(entry.lastError.isEmpty ? entry.syncState : entry.lastError)
                                .font(DialbirdTheme.font(11))
                                .foregroundStyle(theme.textMuted)
                                .lineLimit(2)
                            Spacer()
                            Button(model.loc("common_retry")) {
                                Task { _ = await model.retryBlockedOutboxEntry(entry) }
                            }
                            .buttonStyle(.bordered)
                        }
                    }
                }
            }
        }
        .disabled(st.isMutationRestricted)
    }

    struct PersonalizationRepairPolicy: Equatable, Sendable {
        let watchlistDamaged: Bool
        let followedDamaged: Bool
        let canKeepWatchlist: Bool
        let canKeepFollowed: Bool
        let watchlistRecoveryTruncated: Bool
        let followedRecoveryTruncated: Bool
        var anyDamagedWithoutRecoverableBase: Bool {
            (watchlistDamaged && !canKeepWatchlist) || (followedDamaged && !canKeepFollowed)
        }
    }

    static func personalizationRepairPolicy(health: PersonalizationHealthState) -> PersonalizationRepairPolicy {
        PersonalizationRepairPolicy(
            watchlistDamaged: health.watchlistDamaged,
            followedDamaged: health.followedDamaged,
            canKeepWatchlist: health.watchlistDamaged && health.canKeepRecoverableWatchlist,
            canKeepFollowed: health.followedDamaged && health.canKeepRecoverableFollowed,
            watchlistRecoveryTruncated: health.watchlistDamaged && health.watchlistRecoveryTruncated,
            followedRecoveryTruncated: health.followedDamaged && health.followedRecoveryTruncated
        )
    }

    @ViewBuilder
    private func personalizationStoreRecoveryRow(
        labelKey: String,
        canKeep: Bool,
        isRecoveryTruncated: Bool,
        isWatchlist: Bool
    ) -> some View {
        PersonalizationStoreRecoveryRowView(
            labelKey: labelKey,
            canKeep: canKeep,
            isRecoveryTruncated: isRecoveryTruncated,
            isWatchlist: isWatchlist
        )
    }

    static func outboxProviderKey(for entry: PlexOfflineProgressOutboxEntity) -> String {
        entry.serverMachineId
            .trimmingCharacters(in: .whitespacesAndNewlines)
            .lowercased()
            .hasPrefix("jellyfin:") ? "jellyfin_label" : "plex_label"
    }

    @ViewBuilder
    func dvrSettingsCard(_ st: MainUiState) -> some View {
        settingsCard(model.loc("settings_dvr_title")) {
            actionRow(
                title: model.loc("settings_dvr_smb_dialog_title"),
                subtitle: st.smbDvr.enabled ? "\(st.smbDvr.host)/\(st.smbDvr.share)" : model.loc("settings_dvr_smb_status_off"),
                button: model.loc("settings_dvr_smb_configure")
            ) { activeSheet = .smb }

            Divider().overlay(theme.cardDivider)

            let pairedServer = model.isCompanionPaired ? model.companionClient.currentServer : nil
            let compSub = pairedServer.map { "\($0.friendlyName) (\($0.host):\($0.port))" }
                ?? model.loc("companion_pair_subtitle")
            actionRow(
                title: model.loc("companion_title"),
                subtitle: compSub,
                button: pairedServer == nil ? model.loc("companion_pair_btn") : model.loc("common_edit")
            ) { activeSheet = .companion }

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

    @ViewBuilder
    func offlineStorageCard(_ st: MainUiState) -> some View {
        settingsCard(model.loc("settings_offline_max_storage_title")) {
            ScrollView(.horizontal, showsIndicators: false) {
                HStack(spacing: 8) {
                    ForEach([0, 2, 5, 10, 20, 50], id: \.self) { gb in
                        let label = gb == 0
                            ? model.loc("settings_offline_max_storage_unlimited")
                            : "\(gb) GB"
                        Button {
                            _ = model.setOfflineStorageCapGb(gb)
                            model.store.setOfflineMaxStorageGb(gb: Int32(gb))
                        } label: {
                            DialbirdPill(title: label, isSelected: Int(st.offlineMaxStorageGb) == gb)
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
}

private extension PlexOfflineProgressOutboxEntity {
    var stableOutboxRowId: String {
        "\(profileId)|\(plexUserUuid)|\(serverMachineId)|\(ratingKey)"
    }
}

/// Per-store personalization recovery control with destructive reset confirmation (S01 / C-H8).
private struct PersonalizationStoreRecoveryRowView: View {
    @Environment(AppModel.self) private var model
    @Environment(\.dialbirdTheme) private var theme

    let labelKey: String
    let canKeep: Bool
    let isRecoveryTruncated: Bool
    let isWatchlist: Bool
    @State private var confirmReset = false

    var body: some View {
        VStack(alignment: .leading, spacing: 6) {
            Text(model.loc(labelKey))
                .font(DialbirdTheme.font(12, weight: .semibold))
                .foregroundStyle(theme.textPrimary)
            if isRecoveryTruncated {
                Label(model.loc("settings_personalization_recovery_truncated_warning"), systemImage: "exclamationmark.triangle.fill")
                    .font(DialbirdTheme.font(11, weight: .semibold))
                    .foregroundStyle(theme.warning)
            }
            if !canKeep {
                Text(model.loc("settings_personalization_no_recoverable_hint"))
                    .font(DialbirdTheme.font(11))
                    .foregroundStyle(theme.textSubtle)
            }
            HStack(spacing: 8) {
                Button(model.loc("settings_personalization_repair_keep_btn")) {
                    _ = model.repairPersonalizationPerStore(
                        repairWatchlist: isWatchlist,
                        keepWatchlistBase: isWatchlist && canKeep,
                        repairFollowed: !isWatchlist,
                        keepFollowedBase: !isWatchlist && canKeep
                    )
                }
                .buttonStyle(.dialbirdPrimary)
                .tint(theme.accent)
                .disabled(!canKeep)
                Button(model.loc("settings_personalization_reset_btn"), role: .destructive) {
                    confirmReset = true
                }
                .buttonStyle(.bordered)
            }
        }
        .alert(
            model.loc("settings_personalization_reset_confirm_title", model.loc(labelKey)),
            isPresented: $confirmReset
        ) {
            Button(model.loc("settings_personalization_reset_confirm_btn"), role: .destructive) {
                _ = model.repairPersonalizationPerStore(
                    repairWatchlist: isWatchlist,
                    keepWatchlistBase: false,
                    repairFollowed: !isWatchlist,
                    keepFollowedBase: false
                )
            }
            Button(model.loc("common_cancel"), role: .cancel) {}
        } message: {
            Text(model.loc("settings_personalization_reset_confirm_body", model.loc(labelKey)))
        }
    }
}
