import SwiftUI
import DialbirdCore

struct DispatcharrLogin {
    var xcUser = ""
    var xcPassword = ""
    var apiUser = ""
    var apiPassword = ""
    var token = ""

    init(_ secrets: SourceSecrets? = nil) {
        guard let secrets else { return }
        xcUser = secrets.xtreamUsername
        xcPassword = secrets.xtreamPassword
        apiUser = secrets.dispatcharrApiUsername
        apiPassword = secrets.dispatcharrApiPassword
        token = secrets.dispatcharrApiToken
    }

    var hasCredentials: Bool { !xcUser.isEmpty || !apiUser.isEmpty || !token.isEmpty }

    mutating func changeServer(from current: String, to updated: String) {
        let builders = AppleModelBuilders.shared
        if let base = builders.dispatcharrBase(url: current), builders.dispatcharrBase(url: updated) != base {
            self = DispatcharrLogin()
        }
    }

    mutating func trim() {
        xcUser = xcUser.trimmingCharacters(in: .whitespacesAndNewlines)
        xcPassword = xcPassword.trimmingCharacters(in: .whitespacesAndNewlines)
        apiUser = apiUser.trimmingCharacters(in: .whitespacesAndNewlines)
        apiPassword = apiPassword.trimmingCharacters(in: .whitespacesAndNewlines)
        token = token.trimmingCharacters(in: .whitespacesAndNewlines)
    }

    /// M082 parity: Clears the cached JWT when the API username or password changes on an
    /// existing Dispatcharr source and the token field was not explicitly replaced.
    func effectiveApiToken(previousSecrets: SourceSecrets?) -> String {
        let trimmedToken = token.trimmingCharacters(in: .whitespacesAndNewlines)
        guard let previousSecrets else { return trimmedToken }
        let existingApiUser = previousSecrets.dispatcharrApiUsername.trimmingCharacters(in: .whitespacesAndNewlines)
        let existingApiPassword = previousSecrets.dispatcharrApiPassword.trimmingCharacters(in: .whitespacesAndNewlines)
        let existingToken = previousSecrets.dispatcharrApiToken.trimmingCharacters(in: .whitespacesAndNewlines)
        let trimmedApiUser = apiUser.trimmingCharacters(in: .whitespacesAndNewlines)
        let trimmedApiPassword = apiPassword.trimmingCharacters(in: .whitespacesAndNewlines)
        if trimmedToken == existingToken &&
            (trimmedApiUser != existingApiUser || trimmedApiPassword != existingApiPassword) {
            return ""
        }
        return trimmedToken
    }
}

/// The optional box identity of a Stalker source.
struct PortalIdentity {
    var serial = ""
    var deviceId = ""
    var deviceId2 = ""
    var signature = ""

    init(_ secrets: SourceSecrets? = nil) {
        guard let secrets else { return }
        serial = secrets.portalSerial
        deviceId = secrets.portalDeviceId
        deviceId2 = secrets.portalDeviceId2
        signature = secrets.portalSignature
    }

    func added(to secrets: SourceSecrets) -> SourceSecrets {
        AppleModelBuilders.shared.withPortalIdentity(
            secrets: secrets,
            serial: serial.trimmingCharacters(in: .whitespacesAndNewlines),
            deviceId: deviceId.trimmingCharacters(in: .whitespacesAndNewlines),
            deviceId2: deviceId2.trimmingCharacters(in: .whitespacesAndNewlines),
            signature: signature.trimmingCharacters(in: .whitespacesAndNewlines)
        )
    }
}

// A submitted snapshot can finish saving after its editor has been discarded.
// Keep the single-save guard until completion, without mutating a new draft.
enum SourceEditorSave: Equatable {
    case idle, saving, detached

    mutating func discardDraft() {
        if self == .saving { self = .detached }
    }

    mutating func finish() -> Bool {
        defer { self = .idle }
        return self == .saving
    }
}

struct SourcesManagerSheet: View {
    @Environment(AppModel.self) private var model
    @Environment(\.dialbirdTheme) private var theme
    @Environment(\.dismiss) private var dismiss
    @Environment(\.scenePhase) private var scenePhase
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
    @State private var portalIdentity = PortalIdentity()
    @State private var userAgentField = ""
    @State private var dispatcharrProfileField = ""
    @State private var dispatcharrLogin = DispatcharrLogin()
    @State private var autoConnections = true
    @State private var pendingDelete: PlaylistSourceEntity?
    @State private var exportHeaderNameField = ""
    @State private var exportHeaderValueField = ""
    @State private var sharedConnectionAccountField = ""
    @State private var filterField = ""
    @State private var udpxyField = ""
    @State private var udpxyLoaded = false
    @State private var udpxyRejected = false
    @State private var manualExpiryDateField = ""
    @State private var includeUnmatchedGroups = false
    @State private var includeSportsReplayVod = true
    @State private var saveError: String?
    @State private var submission = SourceEditorSave.idle
    private var isSaving: Bool { submission != .idle }
    @State private var editorRequest: UInt64 = 0
    @State private var editingId: String?
    @State private var editingSource: PlaylistSourceEntity?
    @State private var editingSecrets: SourceSecrets?
    @State private var groupRequest: SourceGroupRequest?
    // A-PARITY-2: HDHomeRun / Dispatcharr discovery & test, plus Extra XMLTV EPG management.
    @State private var discoveredHdhrTuners: [DiscoveredHdHomeRunTuner] = []
    @State private var discoveredDispatcharr: [DiscoveredDispatcharr] = []
    @State private var isDiscoveringLan = false
    @State private var isTestingDispatcharr = false
    @State private var dispatcharrTestMessage = ""
    @State private var extraEpgNameField = ""
    @State private var extraEpgUrlField = ""
    @State private var extraEpgError = ""

    var body: some View {
        let sourcesTitle = model.pluralLoc("sources", count: model.sourceSettingsState.sources.count)
        let restricted = model.sourceSettingsState.isMutationRestricted
        NavigationStack {
            List {
                Section(sourcesTitle) {
                    ForEach(model.sourceSettingsState.sources, id: \.id) { src in
                        VStack(alignment: .leading, spacing: 6) {
                            HStack {
                                Text(src.name).font(.headline)
                                Spacer()
                                Text(src.sourceType).font(.caption).foregroundStyle(.secondary)
                            }
                            let health = model.sourceSettingsState.guideHealthBySource[src.id]
                            let coverageText: String = {
                                if let health, health.matchedChannels >= 0, health.guideChannels >= 0 {
                                    return model.loc("source_guide_coverage", Int64(health.matchedChannels), Int64(health.guideChannels))
                                }
                                return model.loc("source_guide_coverage_unknown")
                            }()
                            let mergedText = (health.map { $0.mergedChannels > 0 } == true)
                                ? " · " + model.loc("source_merged_channels_count", Int64(health!.mergedChannels))
                                : ""
                            Text(coverageText + mergedText)
                                .font(.caption)
                                .foregroundStyle(.secondary)
                            if src.enabled, let health, health.suggestedEpgOffsetMinutes != 0 {
                                HStack(spacing: 8) {
                                    Text(model.loc("source_epg_offset_suggestion", Int64(health.suggestedEpgOffsetMinutes)))
                                        .font(.caption)
                                        .foregroundStyle(theme.warning)
                                    Button(model.loc("source_epg_offset_apply")) {
                                        model.store.acceptSuggestedEpgOffset(sourceId: src.id, offsetMinutes: health.suggestedEpgOffsetMinutes)
                                    }
                                    .buttonStyle(.dialbirdPrimary)
                                    .disabled(restricted)
                                    Button(model.loc("source_epg_offset_dismiss")) {
                                        model.store.dismissSuggestedEpgOffset(sourceId: src.id)
                                    }
                                    .buttonStyle(.bordered)
                                    .disabled(restricted)
                                }
                            }
                            if !src.lastSyncError.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty {
                                Text(src.lastSyncError)
                                    .font(.caption)
                                    .foregroundStyle(theme.error)
                                    .lineLimit(3)
                            }
                            ScrollView(.horizontal, showsIndicators: false) {
                                HStack(spacing: 10) {
                                    Button(model.loc("common_edit")) {
                                        beginEditing(src)
                                    }
                                    .buttonStyle(.bordered)
                                    .disabled(restricted || submission == .saving)
                                    if src.enabled {
                                        Button(model.loc("common_sync_now")) {
                                            model.store.syncSingleSource(sourceId: src.id)
                                        }
                                        .buttonStyle(.bordered)
                                        .disabled(restricted || model.currentState.isSyncing)
                                    }
                                    Button(src.enabled ? model.loc("common_hide") : model.loc("common_show")) {
                                        guard !model.currentState.isMutationRestricted else { return }
                                        model.store.toggleSourceEnabled(source: src, enabled: !src.enabled)
                                    }
                                    .buttonStyle(.bordered)
                                    .disabled(restricted)
                                    if src.sourceType != SourceType.dispatcharr.name {
                                        Button(model.loc("source_groups_filter_btn")) {
                                            groupRequest = SourceGroupRequest(source: src, draftSecrets: nil)
                                        }
                                        .buttonStyle(.bordered)
                                        .disabled(restricted || isSaving || model.currentState.isSyncing)
                                    }
                                    Button(model.loc("common_delete"), role: .destructive) {
                                        guard !model.currentState.isMutationRestricted else { return }
                                        pendingDelete = src
                                    }
                                    .buttonStyle(.bordered)
                                    .disabled(restricted)
                                }
                            }
                            if !restricted && src.enabled && src.sourceType != SourceType.jellyfinLive.name {
                                let catchupOffset = Int(model.currentState.sourceCatchupOffsets[src.id]?.int32Value ?? 0)
                                HStack(spacing: 8) {
                                    Text("\(model.loc("source_catchup_offset_label")): \(catchupOffset)m")
                                        .font(.caption)
                                        .foregroundStyle(.secondary)
                                    Spacer()
                                    Button("-30m") {
                                        model.store.setSourceCatchupOffsetMinutes(sourceId: src.id, offsetMinutes: Int32(max(-720, catchupOffset - 30)))
                                    }
                                    .buttonStyle(.bordered)
                                    if catchupOffset != 0 {
                                        Button("0m") {
                                            model.store.setSourceCatchupOffsetMinutes(sourceId: src.id, offsetMinutes: 0)
                                        }
                                        .buttonStyle(.bordered)
                                    }
                                    Button("+30m") {
                                        model.store.setSourceCatchupOffsetMinutes(sourceId: src.id, offsetMinutes: Int32(min(720, catchupOffset + 30)))
                                    }
                                    .buttonStyle(.bordered)
                                }
                            }
                        }
                    }
                }

                Section(editingId == nil ? model.loc("source_editor_add_title") : model.loc("common_edit")) {
                    // Its channels come from the signed-in Jellyfin server, so it has no type or address to edit.
                    if type != .jellyfinLive {
                        Picker(model.loc("source_editor_add_title"), selection: Binding(
                            get: { type },
                            set: { next in
                                guard type != next else { return }
                                dispatcharrLogin = DispatcharrLogin()
                                autoConnections = true
                                userField = ""
                                passField = ""
                                if next == .dispatcharr { maxConnections = min(5, maxConnections) }
                                type = next
                            }
                        )) {
                            Text("Xtream").tag(SourceType.xtream)
                            Text("M3U").tag(SourceType.m3uPlaylist)
                            Text("Stalker").tag(SourceType.stalker)
                            Text("HDHomeRun").tag(SourceType.hdhomerun)
                            Text("Dispatcharr").tag(SourceType.dispatcharr)
                        }
                    }
                    TextField(model.loc("source_field_display_name"), text: $name)
                        .id("sourceEditorName")
                    if type != .jellyfinLive {
                        TextField(urlPlaceholder, text: Binding(
                            get: { urlField },
                            set: { updated in
                                // Avoid reusing a stored login on a replacement server.
                                updateSourceUrl(updated)
                            }
                        )).textInputAutocapitalization(.never).autocorrectionDisabled()
                    }
                    if type == .xtream {
                        TextField(model.loc("source_field_backup_url"), text: $backupUrlField).textInputAutocapitalization(.never).autocorrectionDisabled()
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
                    if type == .xtream || type == .stalker {
                        TextField(model.loc("source_field_username"), text: $userField).textInputAutocapitalization(.never).autocorrectionDisabled()
                        SecureField(model.loc("source_field_password"), text: $passField)
                    }
                    if type == .stalker {
                        TextField(model.loc("source_mac_placeholder"), text: $macField).autocorrectionDisabled()
                        TextField(model.loc("source_field_portal_serial"), text: $portalIdentity.serial)
                            .textInputAutocapitalization(.never).autocorrectionDisabled()
                        TextField(model.loc("source_field_portal_device_id"), text: $portalIdentity.deviceId)
                            .textInputAutocapitalization(.never).autocorrectionDisabled()
                        TextField(model.loc("source_field_portal_device_id2"), text: $portalIdentity.deviceId2)
                            .textInputAutocapitalization(.never).autocorrectionDisabled()
                        TextField(model.loc("source_field_portal_signature"), text: $portalIdentity.signature)
                            .textInputAutocapitalization(.never).autocorrectionDisabled()
                    }
                    if type == .hdhomerun && JellyfinLanDiscovery.isAvailable {
                        Button(model.loc(isDiscoveringLan ? "source_hdhr_scanning" : "source_discover_lan_btn")) {
                            guard !isDiscoveringLan else { return }
                            isDiscoveringLan = true
                            discoveredHdhrTuners = []
                            Task { @MainActor in
                                defer { isDiscoveringLan = false }
                                let tuners = (try? await model.store.discoverHdHomeRunTuners()) ?? []
                                discoveredHdhrTuners = tuners
                            }
                        }
                        .buttonStyle(.bordered)
                        .disabled(isDiscoveringLan || restricted)

                        ForEach(discoveredHdhrTuners, id: \.host) { tuner in
                            Button("\(tuner.friendlyName.isEmpty ? tuner.modelNumber : tuner.friendlyName) · \(tuner.host)") {
                                if name.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty {
                                    name = tuner.friendlyName.isEmpty ? "HDHomeRun" : tuner.friendlyName
                                }
                                urlField = tuner.baseUrl.isEmpty ? "http://\(tuner.host)" : tuner.baseUrl
                                if tuner.tunerCount > 0 {
                                    maxConnections = min(16, max(1, Int(tuner.tunerCount)))
                                }
                            }
                            .buttonStyle(.bordered)
                        }
                    }
                    if type == .dispatcharr {
                        if JellyfinLanDiscovery.isAvailable {
                            Button(model.loc(isDiscoveringLan ? "source_hdhr_scanning" : "source_discover_lan_btn")) {
                                guard !isDiscoveringLan else { return }
                                isDiscoveringLan = true
                                discoveredDispatcharr = []
                                Task { @MainActor in
                                    defer { isDiscoveringLan = false }
                                    let servers = (try? await model.store.discoverDispatcharrServers()) ?? []
                                    discoveredDispatcharr = servers
                                }
                            }
                            .buttonStyle(.bordered)
                            .disabled(isDiscoveringLan || restricted)

                            ForEach(discoveredDispatcharr, id: \.baseUrl) { srv in
                                Button("\(srv.friendlyName.isEmpty ? "Dispatcharr" : srv.friendlyName) · \(srv.baseUrl)") {
                                    if name.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty {
                                        name = srv.friendlyName.isEmpty ? "Dispatcharr" : srv.friendlyName
                                    }
                                    updateSourceUrl(srv.baseUrl)
                                }
                                .buttonStyle(.bordered)
                            }
                        }
                        TextField(model.loc("source_dispatcharr_profile_label"), text: $dispatcharrProfileField).autocorrectionDisabled()
                        TextField(model.loc("source_dispatcharr_xc_user_label"), text: $dispatcharrLogin.xcUser)
                            .textInputAutocapitalization(.never).autocorrectionDisabled()
                        SecureField(model.loc("source_dispatcharr_xc_pass_label"), text: $dispatcharrLogin.xcPassword)
                        TextField(model.loc("source_dispatcharr_api_user_label"), text: $dispatcharrLogin.apiUser)
                            .textInputAutocapitalization(.never).autocorrectionDisabled()
                        SecureField(model.loc("source_dispatcharr_api_pass_label"), text: $dispatcharrLogin.apiPassword)
                        SecureField(model.loc("source_dispatcharr_api_token_label"), text: $dispatcharrLogin.token)

                        Button(model.loc(isTestingDispatcharr ? "source_dispatcharr_testing" : "source_dispatcharr_test")) {
                            guard !isTestingDispatcharr else { return }
                            isTestingDispatcharr = true
                            dispatcharrTestMessage = ""
                            let trimmedUrl = urlField.trimmingCharacters(in: .whitespacesAndNewlines)
                            let profile = dispatcharrProfileField.trimmingCharacters(in: .whitespacesAndNewlines)
                            let login = dispatcharrLogin
                            let effectiveToken = login.effectiveApiToken(previousSecrets: editingSecrets)
                            Task { @MainActor in
                                defer { isTestingDispatcharr = false }
                                if let probe = try? await model.store.testDispatcharrConnection(
                                    rawUrl: trimmedUrl,
                                    profile: profile,
                                    username: login.xcUser.trimmingCharacters(in: .whitespacesAndNewlines),
                                    password: login.xcPassword.trimmingCharacters(in: .whitespacesAndNewlines),
                                    apiUsername: login.apiUser.trimmingCharacters(in: .whitespacesAndNewlines),
                                    apiPassword: login.apiPassword.trimmingCharacters(in: .whitespacesAndNewlines),
                                    apiToken: effectiveToken
                                ) {
                                    if probe.ok {
                                        let label = probe.friendlyName.isEmpty ? "Dispatcharr" : probe.friendlyName
                                        dispatcharrTestMessage = "\(label) \(probe.version) · \(probe.channelCount) ch"
                                    } else {
                                        dispatcharrTestMessage = probe.dvrError ?? model.loc("source_dispatcharr_err_not_dispatcharr")
                                    }
                                } else {
                                    dispatcharrTestMessage = model.loc("source_dispatcharr_err_url")
                                }
                            }
                        }
                        .buttonStyle(.bordered)
                        .disabled(isTestingDispatcharr || urlField.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty)

                        if !dispatcharrTestMessage.isEmpty {
                            Text(dispatcharrTestMessage)
                                .font(.caption)
                                .foregroundStyle(.secondary)
                        }
                    }
                    if type == .m3uPlaylist {
                        TextField(model.loc("source_header_name_label"), text: $exportHeaderNameField).autocorrectionDisabled()
                        SecureField(model.loc("source_header_value_label"), text: $exportHeaderValueField)
                    }
                    if type != .dispatcharr && type != .jellyfinLive {
                        TextField(model.loc("source_field_epg_url"), text: $epgUrlField).textInputAutocapitalization(.never).autocorrectionDisabled()
                    }
                    TextField(model.loc("source_epg_offset_label"), text: $epgOffsetField)
                        #if !os(tvOS)
                        .keyboardType(.numbersAndPunctuation)
                        #endif
                    if type == .dispatcharr {
                        Toggle(model.loc("source_dispatcharr_connections_auto"), isOn: $autoConnections)
                    }
                    if type != .dispatcharr || !autoConnections {
                        #if os(tvOS)
                        HStack {
                            Text("\(model.loc("source_field_max_connections")): \(maxConnections)")
                            Spacer()
                            Button("-") {
                                if maxConnections > 1 { maxConnections -= 1 }
                            }
                            .buttonStyle(.bordered)
                            .accessibilityLabel(Text("\(model.loc("source_field_max_connections")) −1"))
                            .accessibilityValue(Text("\(maxConnections)"))
                            .disabled(maxConnections <= 1)
                            Button("+") {
                                if maxConnections < (type == .dispatcharr ? 5 : 16) { maxConnections += 1 }
                            }
                            .buttonStyle(.bordered)
                            .accessibilityLabel(Text("\(model.loc("source_field_max_connections")) +1"))
                            .accessibilityValue(Text("\(maxConnections)"))
                            .disabled(maxConnections >= (type == .dispatcharr ? 5 : 16))
                        }
                        #else
                        Stepper("\(model.loc("source_field_max_connections")): \(maxConnections)", value: $maxConnections, in: 1...(type == .dispatcharr ? 5 : 16))
                        #endif
                    }
                    TextField(model.loc("source_shared_conn_label"), text: $sharedConnectionAccountField).textInputAutocapitalization(.never).autocorrectionDisabled()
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
                        TextField(model.loc("source_filter_label"), text: $filterField)
                            .textInputAutocapitalization(.never).autocorrectionDisabled()
                        Text(model.loc("source_filter_hint"))
                            .font(.caption)
                            .foregroundStyle(.secondary)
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

                    TextField(model.loc("source_ua_override_label"), text: $userAgentField).textInputAutocapitalization(.never).autocorrectionDisabled()

                    if let err = saveError, !err.isEmpty {
                        Text(err)
                            .font(.caption)
                            .foregroundStyle(theme.error)
                    }

                    if editingId == nil && type != .dispatcharr {
                        Button(model.loc("browse_choose_groups")) {
                            saveSource(chooseGroups: true)
                        }
                        .buttonStyle(.bordered)
                        .disabled(isSaving)
                    }
                    HStack {
                        Button(model.loc(isSaving ? "source_saving" : "source_save_and_sync")) {
                            saveSource()
                        }
                        .buttonStyle(.dialbirdPrimary)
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
                .disabled(restricted || submission == .saving)

                extraEpgSection
                    .disabled(restricted)

                udpxySection
                    .disabled(restricted)
            }
            .modifier(SourceEditorScroll(request: editorRequest))
            .navigationTitle(sourcesTitle)
            .onAppear {
                guard !udpxyLoaded else { return }
                udpxyLoaded = true
                udpxyField = model.store.getUdpxyBaseUrl()
            }
            .onChange(of: scenePhase) { _, phase in
                if phase == .background { invalidateSourceDraft() }
            }
            .onChange(of: restricted) { _, locked in
                if locked { invalidateSourceDraft() }
            }
            .toolbar {
                ToolbarItem(placement: .confirmationAction) {
                    Button(model.loc("common_done")) { dismiss() }
                }
            }
        }
        .sheet(item: $groupRequest) { request in
            SourceGroupPicker(request: request) { groups in
                guard groupRequest?.id == request.id, !model.sourceSettingsState.isMutationRestricted else { return }
                let source = model.store.sourceWithIncludedGroups(source: request.source, groups: groups)
                if let secrets = request.draftSecrets {
                    persistSource(source, secrets: secrets, filter: request.filterExpression)
                } else {
                    // Keep an open editor from restoring its old filter on the next save.
                    if editingId == source.id { editingSource = source }
                    model.store.updateSourceIncludedGroups(sourceId: source.id, selectedGroups: groups)
                }
            }
            .id(request.id)
        }
        .alert(model.loc("settings_delete_source_title"), isPresented: Binding(
            get: { pendingDelete != nil }, set: { if !$0 { pendingDelete = nil } }
        ), presenting: pendingDelete) { source in
            Button(model.loc("settings_delete_source_confirm"), role: .destructive) {
                guard !model.sourceSettingsState.isMutationRestricted,
                      model.sourceSettingsState.sources.contains(where: { $0.id == source.id }) else { return }
                if editingId == source.id { resetEditor() }
                model.store.deleteSource(sourceId: source.id)
            }
            Button(model.loc("common_cancel"), role: .cancel) {}
        } message: { source in
            Text(model.loc("settings_delete_source_body", source.name))
        }
        .onChange(of: model.shellSlice.activeProfile.id) { _, _ in
            invalidateSourceDraft()
        }
    }

    private var extraEpgSection: some View {
        let extraSources = model.syncSlice.extraEpgSources
        return Section(model.loc("settings_extra_epg_title", Int64(extraSources.count))) {
            ForEach(extraSources, id: \.id) { epg in
                VStack(alignment: .leading, spacing: 4) {
                    HStack {
                        Text(epg.name.isEmpty ? model.loc("settings_extra_epg_default_name") : epg.name)
                            .font(.subheadline.weight(.semibold))
                        Spacer()
                        Text("\(epg.programCount)")
                            .font(.caption)
                            .foregroundStyle(.secondary)
                    }
                    if let err = epg.lastError, !err.isEmpty {
                        Text(err).font(.caption).foregroundStyle(theme.error).lineLimit(2)
                    }
                    HStack(spacing: 8) {
                        Button(epg.enabled ? model.loc("common_hide") : model.loc("common_show")) {
                            model.store.toggleExtraEpgSource(id: epg.id)
                        }
                        .buttonStyle(.bordered)
                        Button(model.loc("common_delete"), role: .destructive) {
                            model.store.deleteExtraEpgSource(id: epg.id)
                        }
                        .buttonStyle(.bordered)
                    }
                }
            }

            TextField(model.loc("settings_extra_epg_name_hint"), text: $extraEpgNameField)
            TextField(model.loc("settings_extra_epg_url_hint"), text: $extraEpgUrlField)
                .textInputAutocapitalization(.never)
                .autocorrectionDisabled()
            if !extraEpgError.isEmpty {
                Text(extraEpgError).font(.caption).foregroundStyle(theme.error)
            }
            HStack(spacing: 10) {
                Button(model.loc("common_add")) {
                    extraEpgError = ""
                    let cleanUrl = extraEpgUrlField.trimmingCharacters(in: .whitespacesAndNewlines)
                    let cleanName = extraEpgNameField.trimmingCharacters(in: .whitespacesAndNewlines)
                    if let err = model.store.addExtraEpgSource(
                        name: cleanName.isEmpty ? model.loc("settings_extra_epg_default_name") : cleanName,
                        url: cleanUrl
                    ), !err.isEmpty {
                        extraEpgError = err
                    } else {
                        extraEpgNameField = ""
                        extraEpgUrlField = ""
                    }
                }
                .buttonStyle(.dialbirdPrimary)
                .disabled(extraEpgUrlField.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty)

                if !extraSources.isEmpty {
                    Button(model.loc("common_sync_now")) {
                        model.store.syncExtraEpgSourcesNow()
                    }
                    .buttonStyle(.bordered)
                }
            }
        }
    }

    private var udpxySection: some View {
        Section(model.loc("settings_udpxy_label")) {
            TextField("http://192.168.1.2:4022", text: Binding(
                get: { udpxyField },
                set: {
                    udpxyField = $0
                    udpxyRejected = false
                }
            ))
            .textInputAutocapitalization(.never)
            .autocorrectionDisabled()
            .accessibilityLabel(model.loc("settings_udpxy_label"))
            Text(model.loc("settings_udpxy_hint"))
                .font(.caption)
                .foregroundStyle(.secondary)
            if udpxyRejected {
                Text(model.loc("settings_err_udpxy"))
                    .font(.caption)
                    .foregroundStyle(theme.error)
            }
            HStack {
                Button(model.loc("common_save")) { saveUdpxyAddress(udpxyField) }
                    .buttonStyle(.dialbirdPrimary)
                Button(model.loc("common_clear")) { saveUdpxyAddress("") }
                    .buttonStyle(.bordered)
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
            useDeviceLocal: model.sourceSettingsState.useDeviceLocalTimezone,
            manualId: model.sourceSettingsState.manualTimezoneId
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

    private struct SourceEditorScroll: ViewModifier {
        let request: UInt64

        func body(content: Content) -> some View {
            ScrollViewReader { reader in
                content.onChange(of: request) { _, _ in
                    reader.scrollTo("sourceEditorName", anchor: .center)
                }
            }
        }
    }

    private func updateSourceUrl(_ updated: String) {
        if type == .dispatcharr { dispatcharrLogin.changeServer(from: urlField, to: updated) }
        urlField = updated
    }

    private func beginEditing(_ src: PlaylistSourceEntity) {
        guard !model.sourceSettingsState.isMutationRestricted else { return }
        let sec = model.container.secretStore.getSecrets(sourceId: src.id)
        editingId = src.id
        editorRequest &+= 1
        editingSource = src
        editingSecrets = sec
        saveError = nil
        name = src.name
        type = SourceType.companion.fromString(raw: src.sourceType)
        classificationMode = ClassificationMode.companion.fromString(raw: src.classificationMode)
        autoConnections = type == .dispatcharr && sec.configuredMaxConnections == nil
        maxConnections = min(type == .dispatcharr ? 5 : 16, max(1, Int(sec.configuredMaxConnections?.int32Value ?? src.maxConnections)))
        epgOffsetField = "\(src.epgOffsetMinutes)"
        userAgentField = src.userAgent
        epgUrlField = sec.epgUrl
        backupUrlField = sec.xtreamBackupBaseUrl
        fallbackUrlsField = sec.xtreamFallbackBaseUrls.joined(separator: ", ")
        fallbackUrlsModified = false
        dispatcharrProfileField = sec.dispatcharrProfile
        dispatcharrLogin = DispatcharrLogin(type == .dispatcharr ? sec : nil)
        portalIdentity = PortalIdentity(type == .stalker ? sec : nil)
        exportHeaderNameField = sec.exportHeaderName
        exportHeaderValueField = sec.exportHeaderValue
        sharedConnectionAccountField = sec.sharedConnectionAccount
        manualExpiryDateField = formatExpiryIsoDate(src.manualExpiryEpochSec?.int64Value)
        filterField = model.store.getSourceFilterDsl(sourceId: src.id)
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
            userField = ""
            passField = ""
            macField = ""
        default:
            urlField = sec.playlistUrl
        }
    }

    // Never convert cleared credentials into a saveable edit. A new edit reloads
    // the saved source and its secrets together. A submitted save owns its snapshot.
    private func invalidateSourceDraft() {
        groupRequest = nil
        pendingDelete = nil
        resetEditor()
    }

    private func resetEditor() {
        editingId = nil
        editingSource = nil
        editingSecrets = nil
        if type == .jellyfinLive { type = .xtream }
        saveError = nil
        submission.discardDraft()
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
        portalIdentity = PortalIdentity()
        userAgentField = ""
        dispatcharrProfileField = ""
        dispatcharrLogin = DispatcharrLogin()
        autoConnections = true
        exportHeaderNameField = ""
        exportHeaderValueField = ""
        sharedConnectionAccountField = ""
        filterField = ""
        manualExpiryDateField = ""
        includeUnmatchedGroups = false
        includeSportsReplayVod = true
    }

    static func parseClampedEpgOffsetMinutes(_ raw: String) -> Int32 {
        let parsed = Int(raw.trimmingCharacters(in: .whitespacesAndNewlines)) ?? 0
        return Int32(max(-720, min(720, parsed)))
    }

    /// The filter text to save for a source of this type, or nil when it contains no usable rule.
    static func cleanedFilter(_ raw: String, type: SourceType) -> String? {
        if type == .dispatcharr { return "" }
        let trimmed = raw.trimmingCharacters(in: .whitespacesAndNewlines)
        return SourceFilterDsl.shared.isValid(expression: trimmed) ? trimmed : nil
    }

    private func saveUdpxyAddress(_ address: String) {
        udpxyRejected = !model.store.setUdpxyBaseUrl(rawUrl: address)
        if !udpxyRejected { udpxyField = model.store.getUdpxyBaseUrl() }
    }

    private func saveSource(chooseGroups: Bool = false) {
        guard !model.sourceSettingsState.isMutationRestricted else {
            saveError = model.loc("parental_access_required")
            return
        }
        guard !isSaving else { return }

        let trimmedName = name.trimmingCharacters(in: .whitespacesAndNewlines)
        let cleanUrl = urlField.trimmingCharacters(in: .whitespacesAndNewlines)
        let cleanEpgUrl = type == .dispatcharr ? "" : epgUrlField.trimmingCharacters(in: .whitespacesAndNewlines)
        let cleanUser = userField.trimmingCharacters(in: .whitespacesAndNewlines)
        let cleanMac = macField.trimmingCharacters(in: .whitespacesAndNewlines)
        let passwordBlank = passField.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty
        let builders = AppleModelBuilders.shared
        let prevDispatcharrSecrets = editingSource?.sourceType == SourceType.dispatcharr.name ? editingSecrets : nil
        var login = type == .dispatcharr ? dispatcharrLogin : DispatcharrLogin()
        login.trim()
        login.token = login.effectiveApiToken(previousSecrets: prevDispatcharrSecrets)
        var dispatcharrBase = ""
        var profile = ""
        var hdhrBase = ""
        if type == .dispatcharr {
            guard let base = builders.dispatcharrBase(url: cleanUrl) else {
                saveError = model.loc("source_dispatcharr_err_url")
                return
            }
            guard login.xcUser.isEmpty == login.xcPassword.isEmpty else {
                saveError = model.loc("source_dispatcharr_err_creds_pair")
                return
            }
            guard login.apiUser.isEmpty == login.apiPassword.isEmpty else {
                saveError = model.loc("source_dispatcharr_api_user_label") + " / " + model.loc("source_dispatcharr_api_pass_label")
                return
            }
            if login.hasCredentials && StreamUrlResolver.shared.isStrictHttpsCredentialsEnabled() && !base.lowercased().hasPrefix("https://") {
                saveError = model.loc("source_dispatcharr_err_https_required")
                return
            }
            dispatcharrBase = base
            profile = dispatcharrProfileField.trimmingCharacters(in: .whitespacesAndNewlines)
            if profile.isEmpty { profile = builders.dispatcharrProfileFromUrl(url: cleanUrl) }
        } else if type == .hdhomerun {
            guard let base = builders.hdHomeRunBase(url: cleanUrl) else {
                saveError = model.loc("source_hdhr_err_lan_host")
                return
            }
            hdhrBase = base
        } else if type == .stalker {
            guard builders.validStalkerSource(url: cleanUrl, mac: cleanMac) else {
                saveError = model.loc("source_err_stalker_fields")
                return
            }
            guard cleanUser.isEmpty == passwordBlank else {
                saveError = model.loc("source_err_stalker_optional")
                return
            }
        }
        let cleanHeaderName = exportHeaderNameField.trimmingCharacters(in: .whitespacesAndNewlines)
        let sanitizedHeaderValue = StreamUrlResolver.shared.sanitizeHeaderValue(rawValue: exportHeaderValueField)
        let trimmedOffset = epgOffsetField.trimmingCharacters(in: .whitespacesAndNewlines)
        let trimmedExpiry = manualExpiryDateField.trimmingCharacters(in: .whitespacesAndNewlines)

        if type == .xtream && (!StreamUrlResolver.shared.isSafeHttpUrl(url: cleanUrl) ||
            cleanUser.isEmpty || passwordBlank) {
            saveError = model.loc("source_err_xtream_fields")
            return
        }
        if type == .m3uPlaylist && !StreamUrlResolver.shared.isSafeHttpUrl(url: cleanUrl) {
            saveError = model.loc("source_err_m3u_url")
            return
        }
        if !cleanEpgUrl.isEmpty && !StreamUrlResolver.shared.isSafeHttpUrl(url: cleanEpgUrl) {
            saveError = model.loc("source_err_xmltv_http")
            return
        }
        if type == .m3uPlaylist {
            if !exportHeaderValueField.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty && sanitizedHeaderValue.isEmpty {
                saveError = model.loc("source_err_header_value")
                return
            }
            if !cleanHeaderName.isEmpty && !StreamUrlResolver.shared.isValidCustomHeaderName(rawName: cleanHeaderName) {
                saveError = model.loc("source_err_header_name")
                return
            }
        }
        guard let cleanFilter = Self.cleanedFilter(filterField, type: type) else {
            saveError = model.loc("source_err_filter")
            return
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
        let prev = model.sourceSettingsState.sources.first { $0.id == id }
        guard editingId == nil || prev != nil else {
            saveError = model.loc("source_err_save_failed")
            return
        }
        let prevSec = editingSecrets
        let clampedOffset = Self.parseClampedEpgOffsetMinutes(epgOffsetField)
        let isDispatcharr = type == .dispatcharr
        let connectionLimit = Int32(max(1, min(isDispatcharr ? 5 : 16, maxConnections)))
        let automatic = isDispatcharr && autoConnections
        let src = AppleModelBuilders.shared.makePlaylistSource(
            id: id,
            name: trimmedName.isEmpty ? type.name : trimmedName,
            sourceType: type.name,
            classificationMode: isDispatcharr ? ClassificationMode.curatedPassthrough.name : classificationMode.name,
            priority: prev?.priority ?? Int32(model.sourceSettingsState.sources.count),
            maxConnections: automatic ? 0 : connectionLimit,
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
            username: cleanUser,
            password: passField,
            backupUrl: backupUrlField,
            fallbackUrls: fallbackUrlsModified
                ? StreamUrlResolver.shared.parseXtreamEditorFallbackUrls(text: fallbackUrlsField)
                : previousXtream?.xtreamFallbackBaseUrls ?? []
        ) : nil
        let allowExportHeaders = type == .m3uPlaylist
        let baseSecrets = AppleModelBuilders.shared.makeSourceSecrets(
            playlistUrl: type == .m3uPlaylist ? cleanUrl : "",
            epgUrl: cleanEpgUrl,
            xtreamBaseUrl: xtreamEndpoints?.primaryBaseUrl ?? "",
            xtreamBackupBaseUrl: xtreamEndpoints?.backupBaseUrl ?? "",
            xtreamUsername: type == .xtream ? cleanUser : login.xcUser,
            xtreamPassword: type == .xtream ? passField : login.xcPassword,
            portalUrl: type == .stalker ? cleanUrl : "",
            portalMac: type == .stalker ? cleanMac : "",
            portalUser: type == .stalker ? cleanUser : "",
            portalPassword: type == .stalker ? passField : "",
            hdhomerunHost: hdhrBase,
            dispatcharrUrl: dispatcharrBase,
            dispatcharrProfile: profile,
            dispatcharrApiUsername: login.apiUser,
            dispatcharrApiPassword: login.apiPassword,
            dispatcharrApiToken: login.token,
            exportHeaderName: allowExportHeaders ? cleanHeaderName : "",
            exportHeaderValue: allowExportHeaders ? sanitizedHeaderValue : "",
            configuredMaxConnections: automatic ? nil : KotlinInt(value: connectionLimit),
            sharedConnectionAccount: sharedConnectionAccountField.trimmingCharacters(in: .whitespacesAndNewlines),
            xtreamFallbackBaseUrls: xtreamEndpoints?.fallbackBaseUrls ?? []
        )
        let secrets = type == .stalker ? portalIdentity.added(to: baseSecrets) : baseSecrets
        saveError = nil
        if chooseGroups && prev == nil && !isDispatcharr {
            groupRequest = SourceGroupRequest(source: src, draftSecrets: secrets, filterExpression: cleanFilter)
        } else {
            persistSource(src, secrets: secrets, filter: cleanFilter)
        }
    }

    private func persistSource(_ src: PlaylistSourceEntity, secrets: SourceSecrets, filter: String) {
        guard !isSaving, !model.sourceSettingsState.isMutationRestricted else { return }
        submission = .saving
        model.store.saveSourceWithFilterAndSync(source: src, secrets: secrets, filterExpression: filter) { saved in
            let ok = dialbirdUnwrapBool(saved)
            Task { @MainActor in
                guard submission.finish() else { return }
                if ok {
                    saveError = nil
                    resetEditor()
                } else {
                    saveError = model.loc("source_err_save_failed")
                }
            }
        }
    }
}


struct CountryFilterSheet: View {
    @Environment(AppModel.self) private var model
    @Environment(\.dismiss) private var dismiss

    var body: some View {
        let st = model.sourceSettingsState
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
