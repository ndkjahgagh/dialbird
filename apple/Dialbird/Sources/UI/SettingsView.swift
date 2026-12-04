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

    private let languages: [(tag: String, label: String)] = [
        ("", "System Default"),
        ("en", "English"),
        ("es", "Español"),
        ("fr", "Français"),
        ("pt-BR", "Português (Brasil)"),
        ("ar", "العربية"),
        ("hi", "हिन्दी"),
        ("zh-Hans", "简体中文"),
    ]

    var body: some View {
        let st = model.uiState
        ScrollView {
            VStack(alignment: .leading, spacing: 18) {
                Text(model.loc("nav_settings"))
                    .font(DialbirdTheme.font(26, weight: .bold))
                    .foregroundStyle(theme.textPrimary)

                // Sources & Country Filtering
                settingsCard(model.loc("sources")) {
                    actionRow(
                        title: model.pluralLoc("sources", count: st.sources.count),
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

                    Divider().overlay(theme.cardDivider)

                    Toggle(model.loc("vod_movies") + " & " + model.loc("vod_series"), isOn: Binding(
                        get: { st.iptvVodEnabled },
                        set: { model.store.setIptvVodEnabled(enabled: $0) }
                    ))
                    .foregroundStyle(theme.textPrimary)

                    Divider().overlay(theme.cardDivider)

                    actionRow(
                        title: model.loc("jellyfin_label"),
                        subtitle: st.jellyfin.isConfigured ? st.jellyfin.serverName : model.loc("jellyfin_not_connected"),
                        button: st.jellyfin.isConfigured ? model.loc("common_edit") : model.loc("common_add")
                    ) { showJellyfinSheet = true }
                }

                // DVR, SMB NAS & Windows Companion
                settingsCard(model.loc("settings_dvr_title")) {
                    actionRow(
                        title: model.loc("settings_dvr_smb_dialog_title"),
                        subtitle: st.smbDvr.enabled ? "\(st.smbDvr.host)/\(st.smbDvr.share)" : model.loc("settings_dvr_smb_status_off"),
                        button: model.loc("settings_dvr_smb_configure")
                    ) { showSmbSheet = true }

                    Divider().overlay(theme.cardDivider)

                    let compSub = model.companionClient.currentServer.map { "\($0.friendlyName) (\($0.host):\($0.port))" } ?? "Pair with Dialbird Windows PC for closed-app DVR"
                    actionRow(
                        title: "Windows LAN DVR Companion",
                        subtitle: compSub,
                        button: model.companionClient.currentServer == nil ? "Pair" : model.loc("common_edit")
                    ) { showCompanionSheet = true }
                }

                // Playback & Appearance
                settingsCard(model.loc("settings_theme_mode")) {
                    Picker(model.loc("settings_theme_mode"), selection: Binding(
                        get: { st.themeMode },
                        set: { model.store.setThemeMode(mode: $0) }
                    )) {
                        Text("Daylight").tag(AppThemeMode.light)
                        Text("Dark OLED").tag(AppThemeMode.darkOled)
                        Text("Charcoal").tag(AppThemeMode.darkCharcoal)
                        Text("System").tag(AppThemeMode.system)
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
                }

                // Security, Clone & Backup
                settingsCard(model.loc("parental_card_title")) {
                    actionRow(
                        title: model.loc("parental_card_title"),
                        subtitle: st.parent.enabled ? (st.parent.restricted ? "Locked" : model.loc("parental_card_unlocked_sub")) : model.loc("parental_card_disabled_sub"),
                        button: model.loc("common_edit")
                    ) { showParentalSheet = true }

                    Divider().overlay(theme.cardDivider)

                    actionRow(
                        title: model.loc("settings_backup_title"),
                        subtitle: "Encrypted JSON Backup & LAN TV Clone",
                        button: model.loc("common_options")
                    ) { showBackupSheet = true }

                    Divider().overlay(theme.cardDivider)

                    actionRow(
                        title: model.loc("settings_licenses_title"),
                        subtitle: "v\(Bundle.main.infoDictionary?["CFBundleShortVersionString"] as? String ?? "3.2.0") · MPVKit (LGPL/GPL), AMSMB2, Room KMP",
                        button: model.loc("settings_licenses_view_text")
                    ) { showLicensesSheet = true }
                }
            }
            .padding(20)
        }
        .sheet(isPresented: $showSourcesSheet) { SourcesManagerSheet() }
        .sheet(isPresented: $showCountrySheet) { CountryFilterSheet() }
        .sheet(isPresented: $showSmbSheet) { SmbDvrSheet() }
        .sheet(isPresented: $showCompanionSheet) { CompanionPairingSheet() }
        .sheet(isPresented: $showParentalSheet) { ParentalSheet() }
        .sheet(isPresented: $showBackupSheet) { BackupAndCloneSheet() }
        .sheet(isPresented: $showLicensesSheet) { LicensesSheet() }
        .sheet(isPresented: $showJellyfinSheet) { JellyfinAuthSheet() }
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

private struct SourcesManagerSheet: View {
    @Environment(AppModel.self) private var model
    @Environment(\.dismiss) private var dismiss
    @State private var name = ""
    @State private var type: SourceType = .xtream
    @State private var urlField = ""
    @State private var userField = ""
    @State private var passField = ""
    @State private var macField = ""
    @State private var userAgentField = ""
    @State private var editingId: String?
    @State private var groupEditSourceId: String?
    @State private var availableGroups: [SourceGroupSummary] = []
    @State private var selectedGroups: Set<String> = []
    @State private var loadingGroups = false

    var body: some View {
        NavigationStack {
            List {
                Section(model.loc("sources")) {
                    ForEach(model.uiState.sources, id: \.id) { src in
                        VStack(alignment: .leading, spacing: 6) {
                            HStack {
                                Text(src.name).font(.headline)
                                Spacer()
                                Text(src.sourceType).font(.caption).foregroundStyle(.secondary)
                            }
                            HStack(spacing: 10) {
                                Button(src.enabled ? model.loc("common_hide") : model.loc("common_show")) {
                                    model.store.toggleSourceEnabled(source: src, enabled: !src.enabled)
                                }
                                .buttonStyle(.bordered)
                                Button(model.loc("source_groups_filter_btn")) {
                                    openGroupFilter(src)
                                }
                                .buttonStyle(.bordered)
                                Button(model.loc("common_delete"), role: .destructive) {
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

                Section(model.loc("source_editor_add_title")) {
                    Picker(model.loc("source_editor_add_title"), selection: $type) {
                        Text("Xtream").tag(SourceType.xtream)
                        Text("M3U").tag(SourceType.m3uPlaylist)
                        Text("Stalker").tag(SourceType.stalker)
                        Text("HDHomeRun").tag(SourceType.hdhomerun)
                        Text("Dispatcharr").tag(SourceType.dispatcharr)
                    }
                    TextField(model.loc("source_field_display_name"), text: $name)
                    TextField(urlPlaceholder, text: $urlField).autocorrectionDisabled()
                    if type == .xtream || type == .dispatcharr || type == .stalker {
                        TextField(model.loc("source_field_username"), text: $userField).autocorrectionDisabled()
                        SecureField(model.loc("source_field_password"), text: $passField)
                    }
                    if type == .stalker {
                        TextField(model.loc("source_mac_placeholder"), text: $macField).autocorrectionDisabled()
                    }
                    TextField(model.loc("source_ua_override_label"), text: $userAgentField).autocorrectionDisabled()
                    Button(model.loc("source_save_and_sync")) {
                        saveNewSource()
                    }
                    .buttonStyle(.borderedProminent)
                }
            }
            .navigationTitle(model.loc("sources"))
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

    private func openGroupFilter(_ src: PlaylistSourceEntity) {
        groupEditSourceId = src.id
        selectedGroups = Set(SourceGroupFilter.shared.parseDisplayGroups(includedGroupsJson: src.includedGroupsJson))
        loadingGroups = true
        Task {
            availableGroups = (try? await model.store.fetchSourceAvailableGroups(sourceId: src.id)) ?? []
            loadingGroups = false
        }
    }

    private func saveNewSource() {
        let id = editingId ?? UUID().uuidString.lowercased()
        let src = AppleModelBuilders.shared.makePlaylistSource(
            id: id,
            name: name.isEmpty ? type.name : name,
            sourceType: type.name,
            classificationMode: ClassificationMode.rawProviderSmartFilter.name,
            priority: Int32(model.uiState.sources.count),
            maxConnections: 1,
            includeUnmatchedGroups: false,
            includeSportsReplayVod: true,
            userAgent: userAgentField.trimmingCharacters(in: .whitespacesAndNewlines),
            epgOffsetMinutes: 0,
            enabled: true,
            includedGroupsJson: nil
        )
        let cleanUrl = urlField.trimmingCharacters(in: .whitespacesAndNewlines)
        let secrets = AppleModelBuilders.shared.makeSourceSecrets(
            playlistUrl: type == .m3uPlaylist ? cleanUrl : "",
            epgUrl: "",
            xtreamBaseUrl: type == .xtream ? cleanUrl : "",
            xtreamBackupBaseUrl: "",
            xtreamUsername: type == .xtream ? userField : "",
            xtreamPassword: type == .xtream ? passField : "",
            portalUrl: type == .stalker ? cleanUrl : "",
            portalMac: type == .stalker ? macField : "",
            portalUser: type == .stalker ? userField : "",
            portalPassword: type == .stalker ? passField : "",
            hdhomerunHost: type == .hdhomerun ? cleanUrl : "",
            dispatcharrUrl: type == .dispatcharr ? cleanUrl : "",
            dispatcharrProfile: "",
            dispatcharrApiUsername: type == .dispatcharr ? userField : "",
            dispatcharrApiPassword: type == .dispatcharr ? passField : "",
            dispatcharrApiToken: ""
        )
        model.store.saveSourceAndSync(source: src, secrets: secrets) { _ in }
        name = ""
        urlField = ""
        userField = ""
        passField = ""
        macField = ""
        userAgentField = ""
        editingId = nil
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
                TextField("Domain (optional)", text: $domain).autocorrectionDisabled()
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

    var body: some View {
        NavigationStack {
            Form {
                if let current = model.companionClient.currentServer {
                    Section("Paired Windows DVR") {
                        Text("\(current.friendlyName) (\(current.host):\(current.port))")
                        Text("Pinned Cert: \(String(current.serverFingerprint.prefix(32)))...")
                            .font(.caption)
                            .foregroundStyle(.secondary)
                        Button("Unpair", role: .destructive) {
                            model.companionClient.unpair()
                            model.refreshCompanionStatus()
                        }
                    }
                }

                Section("Discover Windows Companion (_dialbird-dvr._tcp)") {
                    Button("Scan Local Network") {
                        busy = true
                        Task {
                            discovered = await model.companionClient.discoverCompanionServers()
                            busy = false
                        }
                    }
                    .disabled(busy)
                    ForEach(discovered) { srv in
                        Button("\(srv.name) (\(srv.host):\(srv.port))") {
                            host = srv.host
                            port = "\(srv.port)"
                            friendlyName = srv.name
                        }
                    }
                }

                Section("Manual Pair") {
                    TextField("Host / LAN IP", text: $host).autocorrectionDisabled()
                    TextField("Port", text: $port)
                    Button("Probe TLS Fingerprint") {
                        busy = true
                        Task {
                            do {
                                fingerprint = try await model.companionClient.probe(host: host, port: Int(port) ?? 44789)
                                status = "Probed cert fingerprint"
                            } catch {
                                status = error.localizedDescription
                            }
                            busy = false
                        }
                    }
                    TextField("TLS Fingerprint (SHA-256 hex)", text: $fingerprint).autocorrectionDisabled()
                    SecureField("Pairing Secret from Windows Settings", text: $pairingSecret)
                    Button("Pair Windows DVR") {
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
                    if !status.isEmpty {
                        Text(status).font(.caption).foregroundStyle(.secondary)
                    }
                }
            }
            .navigationTitle("Windows LAN DVR Companion")
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button(model.loc("common_close")) { dismiss() }
                }
            }
        }
    }
}

private struct ParentalSheet: View {
    @Environment(AppModel.self) private var model
    @Environment(\.dismiss) private var dismiss
    @State private var pin = ""
    @State private var errorMsg = ""

    var body: some View {
        let p = model.uiState.parent
        NavigationStack {
            Form {
                SecureField(model.loc("parental_pin_label"), text: $pin)
                if !errorMsg.isEmpty {
                    Text(errorMsg).foregroundStyle(.red)
                }
                if !p.enabled {
                    Button(model.loc("parental_set_pin")) {
                        Task {
                            errorMsg = (try? await model.store.submitParentPin(pin: pin, create: true)) ?? ""
                            if errorMsg.isEmpty { dismiss() }
                        }
                    }
                    .buttonStyle(.borderedProminent)
                } else if p.restricted {
                    Button(model.loc("parental_unlock")) {
                        Task {
                            errorMsg = (try? await model.store.submitParentPin(pin: pin, create: false)) ?? ""
                            if errorMsg.isEmpty { dismiss() }
                        }
                    }
                    .buttonStyle(.borderedProminent)
                } else {
                    Toggle(model.loc("parental_lock_sports_replays"), isOn: Binding(
                        get: { p.lockReplays },
                        set: { val in
                            model.store.changeParentRules(rules: ParentRules(enabled: p.enabled, unlocked: p.unlocked, channels: p.channels, groups: p.groups, lockReplays: val))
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
            }
            .navigationTitle(model.loc("parental_card_title"))
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button(model.loc("common_close")) { dismiss() }
                }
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
        let lan = model.uiState.lanSetup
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
                                status = "Exported backup JSON"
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

                Section(model.loc("tv_clone_share_title")) {
                    if lan.isActive {
                        Text("URL: \(lan.url)")
                        Text("PIN: \(lan.pin)")
                        Text("Cert: \(lan.certificateFingerprint)")
                            .font(.caption)
                        Button(model.loc("common_stop")) {
                            model.store.stopLanOnboarding()
                        }
                    } else {
                        Button(model.loc("tv_clone_share_btn")) {
                            model.store.startLanOnboarding(cloneShareMode: true, cloneIncludeCredentials: false)
                        }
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
                    Button("Disconnect", role: .destructive) {
                        model.store.disconnectJellyfin()
                        dismiss()
                    }
                } else {
                    TextField("http://jellyfin.local:8096", text: $serverUrl).autocorrectionDisabled()
                    TextField(model.loc("source_field_username"), text: $username).autocorrectionDisabled()
                    SecureField(model.loc("source_field_password"), text: $password)
                    Button("Quick Connect") {
                        model.store.startJellyfinQuickConnect(rawServerUrl: serverUrl)
                    }
                    if !jf.quickConnectCode.isEmpty {
                        Text("Quick Connect Code: \(jf.quickConnectCode)").font(.headline)
                    }
                    Button("Sign In") {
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

private struct LicensesSheet: View {
    @Environment(AppModel.self) private var model
    @Environment(\.dismiss) private var dismiss
    private let files = [
        "THIRD-PARTY-NOTICES.txt",
        "Apache-2.0.txt",
        "LGPL-2.1.txt",
        "GPL-3.0.txt",
        "OFL-IBM-Plex-Sans.txt",
    ]

    var body: some View {
        NavigationStack {
            ScrollView {
                VStack(alignment: .leading, spacing: 14) {
                    Text(model.loc("settings_licenses_intro"))
                        .font(.subheadline)
                        .foregroundStyle(.secondary)
                    ForEach(files, id: \.self) { file in
                        let body = AppleLanBridge.shared.readAssetText(assetName: "Licenses/\(file)")
                        if !body.isEmpty {
                            Text(file).font(.headline)
                            Text(body).font(.caption2.monospaced())
                            Divider()
                        }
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
        }
    }
}
