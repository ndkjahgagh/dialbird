import SwiftUI
import DialbirdCore

struct SmbDvrSheet: View {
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
    @State private var pendingRevision: Int64?
    @State private var missingAddress = false

    var body: some View {
        let smb = model.uiState.smbDvr
        NavigationStack {
            Form {
                Toggle(model.loc("settings_dvr_smb_enable_title"), isOn: $enabled)
                TextField(model.loc("settings_dvr_smb_host_label"), text: $host).textInputAutocapitalization(.never).autocorrectionDisabled()
                TextField(model.loc("settings_dvr_smb_share_label"), text: $share).textInputAutocapitalization(.never).autocorrectionDisabled()
                TextField(model.loc("settings_dvr_smb_subdir_label"), text: $subdir).textInputAutocapitalization(.never).autocorrectionDisabled()
                TextField(model.loc("source_field_username"), text: $user).textInputAutocapitalization(.never).autocorrectionDisabled()
                SecureField(smb.hasPassword ? model.loc("settings_dvr_smb_password_saved_hint") : model.loc("source_field_password"), text: $pass)
                TextField(model.loc("settings_smb_domain_label"), text: $domain).textInputAutocapitalization(.never).autocorrectionDisabled()
                Toggle(model.loc("settings_dvr_smb_legacy_title"), isOn: $allowSmb2)

                if missingAddress {
                    Text(model.loc("settings_dvr_smb_err_host_share")).foregroundStyle(.red)
                } else if smb.testing {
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
                    missingAddress = enabled && (host.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty ||
                        share.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty)
                    guard !missingAddress, !model.uiState.isMutationRestricted else { return }
                    pendingRevision = smb.saveRevision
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
                }
                .buttonStyle(.borderedProminent)
                .disabled(smb.testing || model.uiState.isMutationRestricted)
            }
            .onChange(of: smb.saveRevision) { _, revision in
                if let pendingRevision, revision > pendingRevision { dismiss() }
            }
            .onChange(of: smb.testResultMessage) { _, _ in
                if smb.testResultOk?.boolValue == false { pendingRevision = nil }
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


struct CompanionPairingSheet: View {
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

    private func pairingError(_ error: Error) -> String {
        let failure = error as NSError
        guard failure.domain == "LanCompanion" else { return failure.localizedDescription }
        switch failure.code {
        case -13: return model.loc("parental_access_required")
        case -4, -5: return model.loc("apple_companion_pin_hint")
        case 400...599: return model.loc("apple_companion_rejected", Int64(failure.code))
        default: return model.loc("apple_companion_connection_failed")
        }
    }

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
                            Task {
                                do {
                                    try await model.companionClient.unpairAsync()
                                    status = ""
                                    model.refreshCompanionStatus()
                                } catch {
                                    status = pairingError(error)
                                }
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
                    TextField(model.loc("companion_host_label"), text: $host).textInputAutocapitalization(.never).autocorrectionDisabled()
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
                                // The probe cannot authenticate itself. The user supplies the independent pin.
                                status = probed
                            } catch {
                                guard !Task.isCancelled else {
                                    busy = false
                                    return
                                }
                                status = pairingError(error)
                            }
                            busy = false
                        }
                    }
                    .disabled(busy || model.uiState.isMutationRestricted)
                    Text(model.loc("apple_companion_pin_hint")).font(.caption)
                    TextField(model.loc("companion_fingerprint_label"), text: $fingerprint).textInputAutocapitalization(.never).autocorrectionDisabled()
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
                                status = pairingError(error)
                                busy = false
                            }
                        }
                    }
                    .buttonStyle(.borderedProminent)
                    .disabled(busy || model.uiState.isMutationRestricted || fingerprint.filter(\.isHexDigit).count != 64)
                    if !status.isEmpty {
                        Text(status).font(.caption).foregroundStyle(.secondary)
                    }
                }
            }
            .onChange(of: host) { _, _ in fingerprint = ""; pairingSecret = ""; status = "" }
            .onChange(of: port) { _, _ in fingerprint = ""; pairingSecret = ""; status = "" }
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
