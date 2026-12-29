import SwiftUI
import DialbirdCore

/// Finding servers sends a raw UDP broadcast, which a device only allows in builds signed with Apple's
/// restricted multicast entitlement. Other builds hide the action instead of offering a scan that cannot work.
enum JellyfinLanDiscovery {
    static let entitlementsInfoKey = "DialbirdEntitlementsFile"

    static var isAvailable: Bool {
        #if targetEnvironment(simulator)
        return true
        #else
        return allowsBroadcast(
            entitlementsFile: Bundle.main.object(forInfoDictionaryKey: entitlementsInfoKey) as? String
        )
        #endif
    }

    static func allowsBroadcast(entitlementsFile: String?) -> Bool {
        guard let file = entitlementsFile, file.hasSuffix(".entitlements") else { return false }
        return !file.contains("NoMulticast")
    }
}

/// "Find servers" for the Jellyfin sign-in forms. Replies are unauthenticated, so choosing one only fills in
/// the address, which is always shown; the user still has to press a sign-in button.
struct JellyfinServerFinder: View {
    @Environment(AppModel.self) private var model
    @Binding var serverUrl: String
    @State private var servers: [JellyfinDiscoveredServer] = []
    @State private var isScanning = false
    @State private var foundNothing = false
    @State private var scanTask: Task<Void, Never>?

    var body: some View {
        // A code on screen belongs to the address it was requested from, so no new address is offered then.
        if JellyfinLanDiscovery.isAvailable, model.jellyfinSlice.jellyfin.quickConnectCode.isEmpty {
            // Stays enabled while scanning so the tvOS focus does not jump away.
            Button(model.loc(isScanning ? "source_hdhr_scanning" : "settings_jellyfin_find_servers")) {
                scan()
            }
            .buttonStyle(.bordered)
            .disabled(isBlocked)
            .onDisappear { scanTask?.cancel() }

            if !servers.isEmpty {
                Text(model.loc("settings_jellyfin_pick_server_hint"))
                    .font(.caption)
                    .foregroundStyle(.secondary)
                ForEach(servers, id: \.address) { server in
                    Button(server.name == server.address ? server.address : "\(server.name) · \(server.address)") {
                        serverUrl = server.address
                    }
                    .buttonStyle(.bordered)
                    .disabled(isBlocked)
                    .accessibilityAddTraits(serverUrl == server.address ? .isSelected : [])
                }
            }
            if foundNothing {
                Text(model.loc("settings_jellyfin_no_servers_found"))
                    .font(.caption)
                    .foregroundStyle(.secondary)
            }
        }
    }

    private var isBlocked: Bool {
        model.shellSlice.isMutationRestricted || model.jellyfinSlice.jellyfin.authBusy
    }

    private func scan() {
        guard !isScanning, !isBlocked else { return }
        isScanning = true
        foundNothing = false
        servers = []
        scanTask = Task { @MainActor in
            let found = (try? await model.store.discoverJellyfinServers()) ?? []
            isScanning = false
            guard !Task.isCancelled else { return }
            servers = found
            foundNothing = found.isEmpty
        }
    }
}

struct JellyfinAuthSheet: View {
    @Environment(\.dialbirdTheme) private var theme
    @State private var confirmDisconnect = false
    @Environment(AppModel.self) private var model
    @Environment(\.dismiss) private var dismiss
    @Environment(\.scenePhase) private var scenePhase
    @State private var serverUrl = ""
    @State private var username = ""
    @State private var password = ""

    var body: some View {
        let jf = model.jellyfinSlice.jellyfin
        let restricted = model.shellSlice.isMutationRestricted
        let liveTvEnabled = model.settingsSlice.jellyfinLiveTvEnabled
        NavigationStack {
            Form {
                if jf.isConfigured {
                    Text("\(jf.serverName) · \(jf.username)")
                    Toggle(model.loc("settings_jellyfin_live_tv_title"), isOn: Binding(
                        get: { liveTvEnabled },
                        set: { model.store.setJellyfinLiveTvEnabled(enabled: $0) }
                    ))
                    .disabled(restricted)
                    Text(model.loc("settings_jellyfin_live_tv_sub"))
                        .font(.caption)
                        .foregroundStyle(.secondary)
                    Picker(model.loc("settings_jellyfin_max_bitrate_title"), selection: Binding(
                        get: { jf.maxStreamingBitrateBps },
                        set: { model.store.setJellyfinMaxBitrateBps(bitrateBps: $0) }
                    )) {
                        ForEach(JellyfinBitratePresets.optionsBps, id: \.self) { bps in
                            Text(JellyfinBitratePresets.label(for: bps, model: model)).tag(bps)
                        }
                    }
                    .disabled(restricted)
                    Button(model.loc("settings_jellyfin_disconnect_btn"), role: .destructive) {
                        confirmDisconnect = true
                    }
                } else {
                    TextField("http://jellyfin.local:8096", text: $serverUrl).textInputAutocapitalization(.never).autocorrectionDisabled()
                    JellyfinServerFinder(serverUrl: $serverUrl)
                    TextField(model.loc("source_field_username"), text: $username).textInputAutocapitalization(.never).autocorrectionDisabled()
                    SecureField(model.loc("source_field_password"), text: $password)
                    Button(model.loc("settings_jellyfin_get_code_btn")) {
                        guard !model.currentState.isMutationRestricted, !model.currentState.jellyfin.authBusy else { return }
                        model.store.startJellyfinQuickConnect(rawServerUrl: serverUrl)
                    }
                    if !restricted && !jf.quickConnectCode.isEmpty {
                        Text("\(model.loc("settings_jellyfin_quick_connect_tab")): \(jf.quickConnectCode)").font(.headline)
                    }
                    Button(model.loc("settings_jellyfin_sign_in_btn")) {
                        guard !model.currentState.isMutationRestricted, !model.currentState.jellyfin.authBusy else { return }
                        model.store.signInJellyfinWithPassword(rawServerUrl: serverUrl, username: username, password: password)
                        password = ""
                    }
                    .buttonStyle(.dialbirdPrimary)
                    if jf.authBusy { ProgressView() }
                    if let err = jf.authError {
                        Text(err).foregroundStyle(theme.error)
                    }
                }
            }
            .disabled(restricted || jf.authBusy)
            .onChange(of: restricted) { _, locked in
                if locked { password = "" }
            }
            .onChange(of: scenePhase) { _, phase in
                if phase == .background { password = "" }
            }
            .navigationTitle(model.loc("jellyfin_label"))
            .alert(model.loc("settings_jellyfin_disconnect_title"), isPresented: $confirmDisconnect) {
                Button(model.loc("settings_jellyfin_disconnect_btn"), role: .destructive) {
                    guard !model.shellSlice.isMutationRestricted else { return }
                    model.store.disconnectJellyfin()
                    dismiss()
                }
                Button(model.loc("common_cancel"), role: .cancel) {}
            } message: { Text(model.loc("settings_jellyfin_disconnect_body")) }
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button(model.loc("common_close")) { dismiss() }
                }
            }
        }
    }
}


struct TmdbSettingsSheet: View {
    @Environment(AppModel.self) private var model
    @Environment(\.dismiss) private var dismiss
    @Environment(\.scenePhase) private var scenePhase

    @State private var tokenInput = ""

    var body: some View {
        let st = model.settingsSlice
        let restricted = model.shellSlice.isMutationRestricted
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
                        guard !model.shellSlice.isMutationRestricted else { return }
                        model.setTmdbReadToken(tokenInput)
                        tokenInput = ""
                        dismiss()
                    }
                    .buttonStyle(.dialbirdPrimary)
                    .disabled(restricted || tokenInput.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty)

                    if st.tmdbConfigured {
                        Button(model.loc("settings_tmdb_clear_btn"), role: .destructive) {
                            guard !model.shellSlice.isMutationRestricted else { return }
                            model.setTmdbReadToken("")
                            tokenInput = ""
                            dismiss()
                        }
                        .disabled(restricted)
                    }
                }
            }
            .disabled(restricted)
            .onChange(of: restricted) { _, locked in
                if locked { tokenInput = "" }
            }
            .onChange(of: scenePhase) { _, phase in
                if phase == .background { tokenInput = "" }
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


struct PlexAuthSettingsSheet: View {
    @State private var confirmDisconnect = false
    @Environment(AppModel.self) private var model
    @Environment(\.dismiss) private var dismiss

    var body: some View {
        NavigationStack {
            ScrollView {
                VStack(alignment: .leading, spacing: 16) {
                    PlexQuickSignInCard(showManualSetupOption: true)
                    if model.plexSlice.plex.isConfigured {
                        HStack(spacing: 12) {
                            Button(model.loc("plex_race_route_btn")) {
                                model.racePlexEndpoints(forceRefresh: true)
                            }
                            .buttonStyle(.dialbirdPrimary)
                            Button(model.loc("settings_plex_disconnect_btn"), role: .destructive) {
                                confirmDisconnect = true
                            }
                            .buttonStyle(.bordered)
                        }
                    }
                }
                .padding(20)
            }
            .disabled(model.shellSlice.isMutationRestricted)
            .navigationTitle(model.loc("settings_plex_sign_in_btn"))
            .alert(model.loc("settings_plex_disconnect_title"), isPresented: $confirmDisconnect) {
                Button(model.loc("settings_plex_disconnect_btn"), role: .destructive) {
                    guard !model.shellSlice.isMutationRestricted else { return }
                    model.disconnectPlex()
                }
                Button(model.loc("common_cancel"), role: .cancel) {}
            } message: { Text(model.loc("settings_plex_disconnect_body")) }
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button(model.loc("common_close")) { dismiss() }
                }
            }
        }
    }
}


struct PlexSmbSettingsSheet: View {
    @Environment(\.dialbirdTheme) private var theme
    @Environment(AppModel.self) private var model
    @Environment(\.dismiss) private var dismiss

    @State private var allowDirect = true
    @State private var hostOverride = ""
    @State private var username = ""
    @State private var password = ""
    @State private var domain = ""
    @State private var allowUnencrypted = false
    @State private var newPrefix = ""
    @State private var pendingRemoval: (key: String, path: String)?
    @State private var newShare = ""
    @State private var newSubdir = ""
    @State private var testResultMessage = ""
    @State private var testSucceeded = false
    @State private var isTesting = false

    var body: some View {
        let plex = model.plexSlice.plex
        NavigationStack {
            Form {
                Section(model.loc("settings_plex_smb_title")) {
                    Toggle(model.loc("settings_plex_smb_allow_direct_title"), isOn: $allowDirect)
                    TextField(model.loc("settings_plex_smb_host_label"), text: $hostOverride).textInputAutocapitalization(.never).autocorrectionDisabled()
                    TextField(model.loc("settings_plex_smb_username_label"), text: $username).textInputAutocapitalization(.never).autocorrectionDisabled()
                    SecureField(plex.hasSmbPassword ? model.loc("settings_dvr_smb_password_saved_hint") : model.loc("settings_plex_smb_password_label"), text: $password)
                    TextField(model.loc("settings_plex_smb_domain_label"), text: $domain).textInputAutocapitalization(.never).autocorrectionDisabled()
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
                                pendingRemoval = (key, mapping.serverPathPrefix)
                            } label: {
                                Image(systemName: "trash")
                            }
                            .buttonStyle(.bordered)
                            .accessibilityLabel(model.loc("common_delete"))
                        }
                    }

                    TextField(model.loc("settings_plex_smb_prefix_label"), text: $newPrefix).textInputAutocapitalization(.never).autocorrectionDisabled()
                    TextField(model.loc("settings_plex_smb_share_label"), text: $newShare).textInputAutocapitalization(.never).autocorrectionDisabled()
                    TextField(model.loc("settings_plex_smb_subdir_label"), text: $newSubdir).textInputAutocapitalization(.never).autocorrectionDisabled()
                    Button(model.loc("settings_plex_smb_add_mapping_btn")) {
                        let cleanPrefix = newPrefix.trimmingCharacters(in: .whitespacesAndNewlines)
                        let cleanShare = newShare.trimmingCharacters(in: .whitespacesAndNewlines)
                        let cleanSubdir = newSubdir.trimmingCharacters(in: .whitespacesAndNewlines)
                        guard !model.currentState.isMutationRestricted, !cleanPrefix.isEmpty, !cleanShare.isEmpty else { return }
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
                    .buttonStyle(.dialbirdPrimary)
                    .disabled(isTesting)

                    if !testResultMessage.isEmpty {
                        Text(testResultMessage)
                            .font(DialbirdTheme.font(12, weight: .medium))
                            .foregroundStyle(testSucceeded ? theme.liveGreen : theme.error)
                    }
                }
            }
            .disabled(model.shellSlice.isMutationRestricted)
            .navigationTitle(model.loc("settings_plex_smb_title"))
            .alert(model.loc("common_delete"), isPresented: Binding(
                get: { pendingRemoval != nil }, set: { if !$0 { pendingRemoval = nil } }
            ), presenting: pendingRemoval) { pending in
                Button(model.loc("common_delete"), role: .destructive) {
                    guard !model.shellSlice.isMutationRestricted else { return }
                    model.removePlexSmbMapping(pending.key)
                }
                Button(model.loc("common_cancel"), role: .cancel) {}
            } message: { pending in Text(pending.path) }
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
        guard !model.currentState.isMutationRestricted, !isTesting else { return }
        let profile = model.catalogSlice.activeProfileId
        let shareToTest = newShare.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty
            ? (plex.smbMappings.first?.smbShare ?? "")
            : newShare.trimmingCharacters(in: .whitespacesAndNewlines)
        let enteredPassword = password
        let keepExisting = enteredPassword.isEmpty && plex.hasSmbPassword
        let activeBaseUrl = plex.activeBaseUrl
        let allowDirectSnap = allowDirect
        let hostOverrideSnap = hostOverride
        let usernameSnap = username
        let domainSnap = domain
        let allowUnencryptedSnap = allowUnencrypted
        password = ""
        isTesting = true

        // M140: Await credential persistence before testing so the test never runs against stale keychain data.
        Task { @MainActor in
            guard let savedCfg = try? await model.store.updatePlexSmbCredentialsAndGet(
                allowSmbDirectPath: allowDirectSnap,
                smbHostOverride: hostOverrideSnap,
                smbUsername: usernameSnap,
                smbPassword: enteredPassword,
                keepExistingPassword: keepExisting,
                smbDomain: domainSnap,
                smbAllowUnencryptedSmb2Fallback: allowUnencryptedSnap
            ) else {
                isTesting = false
                testSucceeded = false
                testResultMessage = model.loc("err_source_change_failed")
                return
            }
            guard !model.currentState.isMutationRestricted, profile == model.catalogSlice.activeProfileId else {
                isTesting = false
                return
            }
            guard !shareToTest.isEmpty else {
                isTesting = false
                testSucceeded = true
                testResultMessage = model.loc("common_saved")
                return
            }
            let cfgBox = UncheckedSendable(value: savedCfg)
            let res = await Task.detached(priority: .userInitiated) {
                AppleSmbClient.shared.testPlexSmbShare(
                    plexConfig: cfgBox.value,
                    activeBaseUrl: activeBaseUrl,
                    shareName: shareToTest
                )
            }.value
            isTesting = false
            testSucceeded = res.ok
            if res.ok {
                testResultMessage = model.loc("apple_smb_reachable", shareToTest)
            } else {
                let key = res.errorCode?.lowercased() ?? "smb_err_generic"
                testResultMessage = model.loc(key == "non_lan_host" ? "settings_dvr_smb_err_non_lan" : key,
                                              fallback: model.loc("smb_err_generic"))
            }
        }
    }
}


struct PlexHomeSwitchSheet: View {
    @Environment(\.dialbirdTheme) private var theme
    @Environment(AppModel.self) private var model
    @Environment(\.dismiss) private var dismiss

    @State private var pinChallengeUser: PlexHomeUser?

    var body: some View {
        let _ = model.profilePickerRevision
        let _ = model.plexSlice
        let st = model.currentState
        let plex = st.plex
        let allowedUsers = PlexBadgeHelper.allowedHomeUsers(state: st, plex: plex)
        NavigationStack {
            List {
                Section(model.loc("plex_home_users_label")) {
                    ForEach(allowedUsers, id: \.uuid) { user in
                        Button {
                            guard model.currentState.allowsPlexHomeSwitchTo(targetUuid: user.uuid) else { return }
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
                                if PlexBadgeHelper.isActiveHomeUser(user, plex: plex) {
                                    Image(systemName: "checkmark.circle.fill")
                                        .foregroundStyle(theme.accentText)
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
