import SwiftUI
import DialbirdCore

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


struct CountryFilterSheet: View {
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
