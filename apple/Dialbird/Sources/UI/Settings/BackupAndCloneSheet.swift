import SwiftUI
import UniformTypeIdentifiers
import DialbirdCore

struct BackupAndCloneSheet: View {
    @Environment(AppModel.self) private var model
    @Environment(\.dismiss) private var dismiss
    @State private var includeCreds = false
    @State private var exportPassphrase = ""
    @State private var restorePassphrase = ""
    @State private var backupText = ""
    @State private var status = ""
    #if !os(tvOS)
    @State private var showFileImporter = false
    #endif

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
                    #if !os(tvOS)
                    if !backupText.isEmpty {
                        ShareLink(item: backupText) {
                            Label(model.loc("settings_backup_export_settings"), systemImage: "square.and.arrow.up")
                        }
                    }
                    #endif
                }

                Section(model.loc("settings_backup_restore_action")) {
                    #if !os(tvOS)
                    TextEditor(text: $backupText).frame(minHeight: 120)
                    Button {
                        showFileImporter = true
                    } label: {
                        Label(model.loc("settings_backup_json_label"), systemImage: "doc")
                    }
                    .disabled(restricted)
                    #else
                    // M255: Avoid dumping hundreds of KB of JSON into a single-line tvOS TextField.
                    if !backupText.isEmpty {
                        Text("\(backupText.count) B")
                            .font(.caption)
                            .foregroundStyle(.secondary)
                    }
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
            #if !os(tvOS)
            .fileImporter(
                isPresented: $showFileImporter,
                allowedContentTypes: [.json],
                allowsMultipleSelection: false
            ) { result in
                if case .success(let urls) = result, let url = urls.first {
                    let accessed = url.startAccessingSecurityScopedResource()
                    defer { if accessed { url.stopAccessingSecurityScopedResource() } }
                    if let data = try? Data(contentsOf: url),
                       let text = String(data: data, encoding: .utf8) {
                        backupText = text
                    }
                }
            }
            #endif
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button(model.loc("common_close")) { dismiss() }
                }
            }
        }
    }
}


struct UserSyncSheet: View {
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
                        Text(DialbirdTimeFormatter.formatDateAndTime(epochMs: status.lastSyncEpochMs, use24Hour: st.use24HourTime, timeZone: tz, locale: model.activeLocale))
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
