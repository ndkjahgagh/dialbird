import SwiftUI
import UniformTypeIdentifiers
import DialbirdCore

#if !os(tvOS)
private struct BackupExport: Transferable {
    let text: String

    static var transferRepresentation: some TransferRepresentation {
        DataRepresentation(exportedContentType: .json) { Data($0.text.utf8) }
            .suggestedFileName("Dialbird-backup.json")
    }
}
#endif

enum AppleBackupInput {
    static let maxBytes = 2 * 1024 * 1024

    static func read(_ url: URL) -> String? {
        let accessed = url.startAccessingSecurityScopedResource()
        defer { if accessed { url.stopAccessingSecurityScopedResource() } }
        guard !Task.isCancelled, let handle = try? FileHandle(forReadingFrom: url) else { return nil }
        defer { try? handle.close() }
        guard let data = try? handle.read(upToCount: maxBytes + 1), data.count <= maxBytes,
              !Task.isCancelled, let text = String(data: data, encoding: .utf8),
              !text.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty else { return nil }
        return text
    }
}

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
    @State private var selectedFilename: String?
    @State private var pendingImport: URL?
    @State private var exportRequest: UUID?

    private func clearTransfer() {
        pendingImport = nil
        exportRequest = nil
        selectedFilename = nil
        showFileImporter = false
        backupText = ""
        exportPassphrase = ""
        restorePassphrase = ""
        includeCreds = false
        status = ""
    }
    #endif

    var body: some View {
        let restricted = model.shellSlice.isMutationRestricted
        NavigationStack {
            Form {
                #if os(tvOS)
                Section(model.loc("settings_backup_title")) {
                    Text(model.loc("apple_backup_tv_unavailable"))
                }
                #else
                Section(model.loc("settings_backup_export_settings")) {
                    Toggle(model.loc("settings_backup_export_creds"), isOn: $includeCreds)
                        .disabled(restricted)
                    if includeCreds {
                        SecureField(model.loc("settings_backup_passphrase_label"), text: $exportPassphrase)
                            .disabled(restricted)
                    }
                    Button(model.loc("settings_backup_export_settings")) {
                        guard !model.shellSlice.isMutationRestricted else {
                            status = model.loc("parental_access_required")
                            return
                        }
                        let request = UUID()
                        let profile = model.catalogSlice.activeProfileId
                        exportRequest = request
                        pendingImport = nil
                        selectedFilename = nil
                        backupText = ""
                        Task {
                            guard request == exportRequest else { return }
                            defer { if request == exportRequest { exportRequest = nil } }
                            do {
                                let json = try await model.store.exportBackupJson(
                                    includeCredentials: includeCreds,
                                    passphrase: exportPassphrase.isEmpty ? nil : exportPassphrase
                                )
                                guard request == exportRequest, !model.currentState.isMutationRestricted,
                                      profile == model.catalogSlice.activeProfileId else { return }
                                backupText = json
                                status = model.loc("settings_backup_exported")
                            } catch {
                                guard request == exportRequest, !model.currentState.isMutationRestricted else { return }
                                status = error.localizedDescription
                            }
                        }
                    }
                    .disabled(restricted || exportRequest != nil)
                    if !restricted && !backupText.isEmpty {
                        ShareLink(item: BackupExport(text: backupText), preview: SharePreview("Dialbird-backup.json")) {
                            Label(model.loc("settings_backup_export_settings"), systemImage: "square.and.arrow.up")
                        }
                    }
                }

                Section(model.loc("settings_backup_restore_action")) {
                    if let selectedFilename {
                        Text(selectedFilename).font(.caption)
                    }
                    TextEditor(text: Binding(get: { backupText }, set: {
                        pendingImport = nil
                        exportRequest = nil
                        selectedFilename = nil
                        guard $0.utf8.count <= AppleBackupInput.maxBytes else {
                            backupText = ""
                            status = model.loc("settings_backup_read_failed")
                            return
                        }
                        status = ""
                        backupText = $0
                    })).frame(minHeight: 120)
                    .disabled(restricted)
                    Button {
                        exportRequest = nil
                        showFileImporter = true
                    } label: {
                        Label(model.loc("settings_backup_json_label"), systemImage: "doc")
                    }
                    .disabled(restricted)
                    // Always expose a dedicated Restore passphrase field regardless of the Export toggle
                    // so encrypted backups can always be decrypted on restore (VP1-APP-10).
                    SecureField(model.loc("settings_backup_passphrase_label"), text: $restorePassphrase)
                        .disabled(restricted)
                    Button(model.loc("settings_backup_restore_action")) {
                        guard !model.shellSlice.isMutationRestricted else {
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
                    .buttonStyle(.dialbirdPrimary)
                    .disabled(restricted || pendingImport != nil || backupText.isEmpty)
                    if !status.isEmpty {
                        Text(status).font(.caption).foregroundStyle(.secondary)
                    }
                }
                #endif
            }
            .navigationTitle(model.loc("settings_backup_title"))
            #if !os(tvOS)
            .onChange(of: restricted) { _, locked in
                if locked { clearTransfer() }
            }
            .onChange(of: model.catalogSlice.activeProfileId) { _, _ in clearTransfer() }
            .onDisappear { exportRequest = nil }
            .fileImporter(
                isPresented: $showFileImporter,
                allowedContentTypes: [.json, .plainText],
                allowsMultipleSelection: false
            ) { result in
                guard !model.currentState.isMutationRestricted else { return }
                if case .failure(let error) = result, (error as? CocoaError)?.code == .userCancelled { return }
                if case .success(let urls) = result, urls.isEmpty { return }
                selectedFilename = nil
                restorePassphrase = ""
                backupText = ""
                status = model.loc("settings_backup_read_failed")
                pendingImport = nil
                guard case .success(let urls) = result, let url = urls.first else { return }
                status = ""
                pendingImport = url
            }
            .task(id: pendingImport) {
                guard let url = pendingImport, !model.shellSlice.isMutationRestricted else { return }
                let reader = Task.detached(priority: .userInitiated) { AppleBackupInput.read(url) }
                let text = await withTaskCancellationHandler { await reader.value } onCancel: { reader.cancel() }
                guard !Task.isCancelled, pendingImport == url else { return }
                pendingImport = nil
                guard !model.shellSlice.isMutationRestricted else { return }
                guard let text else {
                    status = model.loc("settings_backup_read_failed")
                    return
                }
                backupText = text
                selectedFilename = url.lastPathComponent
                status = ""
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
    @Environment(\.dialbirdTheme) private var theme
    @Environment(AppModel.self) private var model
    @Environment(\.dismiss) private var dismiss
    @Environment(\.scenePhase) private var scenePhase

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
        let _ = model.settingsSlice
        let st = model.currentState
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
                            .foregroundStyle((status.testOk?.boolValue == true) ? theme.liveGreen : theme.error)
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
                    if status.pendingParentalRelaxations.isEmpty, let err = status.lastSyncError, !err.isEmpty {
                        Text(err)
                            .font(.caption)
                            .foregroundStyle(theme.error)
                    }
                }

                if !status.pendingParentalRelaxations.isEmpty && !st.isProfileSelectionRequired && !st.isKidsModeRestricted {
                    UserSyncProfileReview(status: status, busy: $busy)
                        .id(status.pendingParentalReviewId)
                }

                Section {
                    Button(model.loc("settings_dvr_smb_test_btn")) {
                        saveAndRun(action: .test)
                    }
                    .disabled(busy)

                    Button(model.loc("common_save")) {
                        saveAndRun(action: .saveOnly)
                    }
                    .buttonStyle(.dialbirdPrimary)
                    .disabled(busy)

                    Button(model.loc("common_sync_now")) {
                        saveAndRun(action: .syncNow)
                    }
                    .disabled(busy)

                    if status.isConfigured {
                        Button(model.loc("settings_user_sync_clear_btn"), role: .destructive) {
                            guard !model.currentState.isMutationRestricted else { return }
                            model.clearUserSyncConfig()
                            dismiss()
                        }
                    }
                }
                .disabled(st.isMutationRestricted || busy || status.isSyncing || status.isTesting)
            }
            .navigationTitle(model.loc("settings_user_sync_title"))
            .onChange(of: scenePhase) { _, phase in
                if phase == .background {
                    webDavPassword = ""
                    passphrase = ""
                }
            }
            .onChange(of: st.isMutationRestricted) { _, locked in
                if locked {
                    webDavPassword = ""
                    passphrase = ""
                }
            }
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
        guard !model.currentState.isMutationRestricted, !busy else { return }
        let profile = model.catalogSlice.activeProfileId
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
            if saved && !model.currentState.isMutationRestricted && profile == model.catalogSlice.activeProfileId {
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

private struct UserSyncProfileReview: View {
    @Environment(\.dialbirdTheme) private var theme
    @Environment(AppModel.self) private var model
    @Environment(\.scenePhase) private var scenePhase
    let status: UserSyncStatus
    @Binding var busy: Bool
    @State private var pin = ""
    @State private var errorMessage = ""

    var body: some View {
        let _ = model.profilePickerRevision
        let st = model.currentState
        let changes = status.pendingParentalRelaxations
        let owner = ProfileController.Companion.shared.syncPinOwner(profiles: st.profiles, changes: changes)
        let hasAdmin = st.parent.enabled || st.profiles.contains {
            $0.id == UserProfileEntity.companion.DEFAULT_ID && !$0.isKidsProfile && !$0.pinHash.isEmpty
        }
        let knownChanges = changes.allSatisfy { AppleUserSyncBridge.reviewMessageKey(for: $0.kind) != nil }
        let reviewId = status.pendingParentalReviewId

        Section(model.loc("sync_review_title")) {
            ForEach(changes.indices, id: \.self) { index in
                let change = changes[index]
                if let key = AppleUserSyncBridge.reviewMessageKey(for: change.kind) {
                    Text(model.loc(key, change.profileName))
                }
            }
            if knownChanges && (hasAdmin || owner != nil) {
                if let owner {
                    Text(model.loc("sync_review_owner", owner.name))
                } else {
                    Text(model.loc("sync_review_authorize"))
                }
                SecureField(model.loc("parental_pin_label"), text: $pin)
                if !errorMessage.isEmpty {
                    Text(errorMessage).foregroundStyle(theme.error)
                }
                Button(model.loc("common_confirm")) {
                    guard !busy, AppleUserSyncBridge.canSubmitReview(pin: pin, reviewId: reviewId) else { return }
                    let submitted = pin
                    pin = ""
                    errorMessage = ""
                    busy = true
                    Task {
                        defer { busy = false }
                        let result = await model.confirmPendingParentalRelaxationSync(authPin: submitted, reviewId: reviewId)
                        if let failure = result as? UserSyncResult.Failed {
                            errorMessage = failure.reason
                        } else if result is UserSyncResult.NotConfigured {
                            errorMessage = model.loc("settings_user_sync_not_configured")
                        }
                    }
                }
                .disabled(!AppleUserSyncBridge.canSubmitReview(pin: pin, reviewId: reviewId))
            } else if knownChanges {
                Text(model.loc("sync_review_setup"))
            } else {
                Text(model.loc("parental_access_required"))
            }
            Button(model.loc("common_dismiss")) {
                pin = ""
                model.dismissPendingParentalRelaxationSync(reviewId: reviewId)
            }
        }
        .disabled(busy || status.isTesting || status.isSyncing)
        .onChange(of: scenePhase) { _, phase in
            if phase != .active { pin = "" }
        }
        .onDisappear { pin = "" }
    }
}
