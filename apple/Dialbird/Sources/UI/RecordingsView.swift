import SwiftUI
import DialbirdCore

private extension DispatcharrServerRecording {
    var compositeKey: String { "\(sourceId):\(id)" }
}

private struct RecordingDeletion {
    let name: String
    let isRule: Bool
    let perform: () -> Void
}

struct RecordingsView: View {
    @State private var pendingDeletion: RecordingDeletion?
    @Environment(AppModel.self) private var model
    @Environment(\.dialbirdTheme) private var theme

    @State private var activeSavedPlayback: SavedRecordingTarget?
    @State private var newRuleKeyword = ""
    @State private var editingRule: AutoDvrRuleEditTarget?
    @State private var cachedRuleChannels: [ChannelEntity] = []
    @State private var openRecordingTask: Task<Void, Never>?

    var body: some View {
        let st = model.uiState
        let tz = DialbirdTimeFormatter.resolvedTimeZone(useDeviceLocal: st.useDeviceLocalTimezone, manualId: st.manualTimezoneId)
        let accessibleDispatcharr = st.dispatcharrRecordings.filter { model.store.canAccessDispatcharrRecording(item: $0) }
        let hasDispatcharrSources = st.sources.contains {
            $0.enabled && $0.sourceType == SourceType.dispatcharr.name
        }
        let serverListVisible = hasDispatcharrSources && !model.isCompanionReplayLocked && activeSavedPlayback == nil
        let dispatcharrScheduleSignature = accessibleDispatcharr.map {
            "\($0.sourceId):\($0.id):\($0.status.name):\($0.startEpochSec):\($0.endEpochSec)"
        }.joined(separator: ",")
        let dispatcharrPollKey = "\(serverListVisible)|\(st.activeProfile.id)|\(dispatcharrScheduleSignature)"

        ScrollView {
            VStack(alignment: .leading, spacing: 20) {
                headerRow(st)

                if model.isCompanionPaired, let companion = model.companionClient.currentServer, !model.isCompanionReplayLocked {
                    companionSection(companion)
                }

                // Local / Shared NAS / Scheduled DVR Recordings
                sectionTitle(model.loc("nav_recordings"))
                if st.recordings.isEmpty {
                    DialbirdSurfaceCard {
                        Text(model.loc("recordings_unavailable_body"))
                            .font(DialbirdTheme.font(13))
                            .foregroundStyle(theme.textMuted)
                            .frame(maxWidth: .infinity, alignment: .leading)
                    }
                } else {
                    ForEach(st.recordings, id: \.id) { rec in
                        recordingRow(rec, state: st, tz: tz)
                    }
                }

                // Dispatcharr Server Recordings
                if !accessibleDispatcharr.isEmpty {
                    sectionTitle(model.loc("recordings_target_dispatcharr"))
                    ForEach(accessibleDispatcharr, id: \.compositeKey) { drec in
                        dispatcharrRecordingRow(drec, state: st)
                    }
                }

                // Auto-DVR Rules
                sectionTitle(model.loc("recordings_auto_dvr_title", Int64(st.autoDvrRules.count)))
                HStack(spacing: 10) {
                    TextField(model.loc("recordings_auto_dvr_query_keyword"), text: $newRuleKeyword)
                        .dialbirdTextFieldStyle()
                        .disabled(st.isMutationRestricted)
                    Button(model.loc("common_add")) {
                        guard !st.isMutationRestricted else { return }
                        let clean = newRuleKeyword.trimmingCharacters(in: .whitespacesAndNewlines)
                        guard !clean.isEmpty else { return }
                        model.store.addAutoDvrRule(
                            label: clean,
                            ruleType: "KEYWORD",
                            matchQuery: clean,
                            channelId: nil,
                            prePad: st.dvrPrePaddingMin,
                            postPad: st.dvrPostPaddingMin
                        )
                        newRuleKeyword = ""
                    }
                    .buttonStyle(.borderedProminent)
                    .tint(theme.accent)
                    .disabled(st.isMutationRestricted)
                }
                Button {
                    guard !st.isMutationRestricted else { return }
                    cachedRuleChannels = ApplePlaybackState.shared.permittedChannels(store: model.store, state: st)
                    editingRule = AutoDvrRuleEditTarget(rule: nil)
                } label: {
                    Label(model.loc("recurring_add"), systemImage: "calendar.badge.plus")
                }
                .buttonStyle(.bordered)
                .disabled(st.isMutationRestricted)

                ForEach(st.autoDvrRules, id: \.id) { rule in
                    DialbirdSurfaceCard(padding: 12) {
                        HStack {
                            VStack(alignment: .leading, spacing: 2) {
                                Text(rule.label).font(DialbirdTheme.font(14, weight: .semibold)).foregroundStyle(theme.textPrimary)
                                Text(ruleSummary(rule, state: st))
                                    .font(DialbirdTheme.font(11))
                                    .foregroundStyle(theme.textMuted)
                            }
                            Spacer()
                            Toggle(rule.label, isOn: Binding(
                                get: { rule.enabled },
                                set: {
                                    guard !st.isMutationRestricted else { return }
                                    model.store.toggleAutoDvrRule(id: rule.id, enabled: $0)
                                }
                            ))
                            .labelsHidden()
                            .disabled(st.isMutationRestricted)
                            Button {
                                guard !st.isMutationRestricted else { return }
                                cachedRuleChannels = ApplePlaybackState.shared.permittedChannels(store: model.store, state: st)
                                editingRule = AutoDvrRuleEditTarget(rule: rule)
                            } label: {
                                Image(systemName: "pencil").foregroundStyle(theme.accentText)
                            }
                            .accessibilityLabel(model.loc("common_edit"))
                            .buttonStyle(.dialbirdFocus(cornerRadius: 8))
                            .disabled(st.isMutationRestricted)
                            Button(role: .destructive) {
                                guard !st.isMutationRestricted else { return }
                                pendingDeletion = RecordingDeletion(name: rule.label, isRule: true) {
                                    model.store.deleteAutoDvrRule(id: rule.id)
                                }
                            } label: {
                                Image(systemName: "trash").foregroundStyle(theme.error)
                            }
                            .accessibilityLabel(model.loc("common_delete"))
                            .buttonStyle(.dialbirdFocus(cornerRadius: 8))
                            .disabled(st.isMutationRestricted)
                        }
                    }
                }
            }
            .padding(20)
        }
        .onAppear {
            model.refreshCompanionStatus()
        }
        .onDisappear {
            openRecordingTask?.cancel()
            openRecordingTask = nil
        }
        .task(id: "\(serverListVisible)|\(st.activeProfile.id)|\(hasDispatcharrSources)") {
            // Reconcile growing Dispatcharr recordings on view appear and when returning from SavedRecordingPlayerSheet.
            if serverListVisible {
                model.refreshDispatcharrDvr(silent: true)
            }
        }
        .task(id: dispatcharrPollKey) {
            guard serverListVisible else { return }
            while !Task.isCancelled {
                let rows = model.uiState.dispatcharrRecordings.filter { model.store.canAccessDispatcharrRecording(item: $0) }
                let nowSec = Int64(Date().timeIntervalSince1970)
                guard let waitSec = AppleDispatcharrRefreshSchedule.nextRefreshSeconds(
                    recordings: rows,
                    nowSec: nowSec
                ) else {
                    break
                }
                do {
                    try await Task.sleep(nanoseconds: UInt64(max(1, waitSec)) * 1_000_000_000)
                } catch {
                    break
                }
                guard !Task.isCancelled else { break }
                let latestRows = model.uiState.dispatcharrRecordings.filter { model.store.canAccessDispatcharrRecording(item: $0) }
                guard AppleDispatcharrRefreshSchedule.nextRefreshSeconds(
                    recordings: latestRows,
                    nowSec: Int64(Date().timeIntervalSince1970)
                ) != nil else {
                    break
                }
                model.refreshDispatcharrDvr(silent: true)
                // Cooldown prevents fast-LAN refresh coalescing from spinning or terminating early.
                do {
                    try await Task.sleep(nanoseconds: 2_000_000_000)
                } catch {
                    break
                }
            }
        }
        .onChange(of: st.activeProfile.id) { _, _ in pendingDeletion = nil }
        .alert(model.loc(pendingDeletion?.isRule == true ? "recordings_delete_rule_title" : "recordings_delete_dialog_title"),
               isPresented: Binding(
                   get: { pendingDeletion != nil },
                   set: { if !$0 { pendingDeletion = nil } }
               ), presenting: pendingDeletion) { pending in
            Button(model.loc("common_delete"), role: .destructive) {
                guard !model.uiState.isMutationRestricted else { return }
                pending.perform()
            }
            Button(model.loc("common_cancel"), role: .cancel) {}
        } message: { pending in
            Text(pending.isRule ? model.loc("recordings_delete_rule_body", pending.name) : pending.name)
        }
        .alert(
            model.loc("common_delete"),
            isPresented: Binding(
                get: { st.pendingForceRemoveRecording != nil },
                set: { if !$0 { model.store.dismissForceRemoveRecording() } }
            )
        ) {
            Button(model.loc("recordings_remove_list_only"), role: .destructive) {
                guard !st.isMutationRestricted else {
                    model.store.dismissForceRemoveRecording()
                    return
                }
                model.store.confirmForceRemoveRecordingFromList()
            }
            .disabled(st.isMutationRestricted)
            Button(model.loc("common_cancel"), role: .cancel) {
                model.store.dismissForceRemoveRecording()
            }
        } message: {
            if let pending = st.pendingForceRemoveRecording {
                Text("\(pending.recording.title) (\(pending.storageLabel))")
            }
        }
        .sheet(item: $editingRule) { target in
            EditAutoDvrRuleSheet(
                rule: target.rule,
                existingRules: st.autoDvrRules,
                defaultPrePad: Int(st.dvrPrePaddingMin),
                defaultPostPad: Int(st.dvrPostPaddingMin),
                channels: cachedRuleChannels,
                isRestricted: st.isMutationRestricted,
                onSaveRecurring: { label, channelId, recurrenceRules, start, duration, prePad, postPad in
                    model.store.saveRecurringRule(
                        id: target.rule?.id,
                        label: label,
                        channelId: channelId,
                        recurrenceRules: recurrenceRules,
                        startMinutes: Int32(start),
                        durationMinutes: Int32(duration),
                        prePad: Int32(prePad),
                        postPad: Int32(postPad)
                    )
                    editingRule = nil
                },
                onSave: { label, ruleType, matchQuery, channelId, prePad, postPad in
                    guard let ruleId = target.rule?.id else { return }
                    model.store.updateAutoDvrRule(
                        id: ruleId,
                        label: label,
                        ruleType: ruleType,
                        matchQuery: matchQuery,
                        channelId: channelId,
                        prePad: Int32(prePad),
                        postPad: Int32(postPad)
                    )
                    editingRule = nil
                },
                onDismiss: { editingRule = nil }
            )
        }
        .fullScreenCover(item: $activeSavedPlayback) { target in
            SavedRecordingPlayerSheet(target: target) {
                activeSavedPlayback = nil
            }
        }
    }

    private func ruleSummary(_ rule: AutoDvrRuleEntity, state st: MainUiState) -> String {
        var parts = [model.loc(RecurringRuleFormat.typeKey(rule.ruleType))]
        if RecurringRuleFormat.isRecurring(rule.ruleType) {
            parts.append(RecurringRuleFormat.summary(
                rule,
                use24Hour: st.use24HourTime,
                locale: model.activeLocale,
                localize: { key, args in model.stringsBridge.string(forKey: key, args: args) }
            ))
        }
        parts.append("-\(rule.prePaddingMinutes)m / +\(rule.postPaddingMinutes)m")
        return parts.filter { !$0.isEmpty }.joined(separator: " · ")
    }

    @ViewBuilder
    private func headerRow(_ st: MainUiState) -> some View {
        HStack(spacing: 10) {
            Text(model.loc("nav_recordings"))
                .font(DialbirdTheme.font(24, weight: .bold))
                .foregroundStyle(theme.textPrimary)
            Spacer()
            if st.smbDvr.enabled {
                Button {
                    model.store.syncSharedNasDvrLibrary(silent: false)
                } label: {
                    DialbirdPill(title: model.loc("recordings_nas_sync_btn"), isSelected: st.isSyncingNasLibrary, icon: "externaldrive.connected.to.line.below")
                }
                .buttonStyle(.dialbirdPillFocus)
            }
            Button {
                model.refreshCompanionStatus()
                model.refreshDispatcharrDvr(silent: false)
            } label: {
                DialbirdPill(
                    title: model.loc(st.isSyncingDispatcharrDvr ? "common_syncing" : "recordings_refresh_server"),
                    isSelected: st.isSyncingDispatcharrDvr,
                    icon: "arrow.clockwise"
                )
            }
            .buttonStyle(.dialbirdPillFocus)
            .disabled(st.isSyncingDispatcharrDvr)
        }
    }

    @ViewBuilder
    private func companionSection(_ server: CompanionServerRecord) -> some View {
        DialbirdSurfaceCard {
            VStack(alignment: .leading, spacing: 8) {
                HStack {
                    Image(systemName: "desktopcomputer")
                        .foregroundStyle(theme.liveGreen)
                    Text("\(model.loc("companion_title")): \(server.friendlyName) (\(server.host):\(server.port))")
                        .font(DialbirdTheme.font(14, weight: .bold))
                        .foregroundStyle(theme.textPrimary)
                    Spacer()
                    if let status = model.companionStatus {
                        Text(model.loc("companion_status_counts", Int64(status.activeCount), Int64(status.scheduledCount)))
                            .font(DialbirdTheme.font(12, weight: .medium))
                            .foregroundStyle(theme.accentText)
                    }
                }
                // M11: render the full authorized Companion list lazily instead of slicing .prefix(6).
                LazyVStack(alignment: .leading, spacing: 10) {
                ForEach(model.companionRecordings) { item in
                    HStack {
                        VStack(alignment: .leading, spacing: 2) {
                            Text(item.title).font(DialbirdTheme.font(13, weight: .semibold)).foregroundStyle(theme.textPrimary)
                            Text("\(item.channelTitle) · \(item.status)")
                                .font(DialbirdTheme.font(11))
                                .foregroundStyle(theme.textMuted)
                        }
                        Spacer()
                        if item.streamReady {
                            Button(model.loc("common_play")) {
                                // Re-check at tap time and resolve all parts lazily (H14).
                                let currentState = model.uiState
                                guard currentState.enabledModules.effectiveDvr,
                                      model.canAccessCompanionRecording(item) else { return }
                                let totalParts = max(1, min(16, item.partCount ?? ((item.failoverCount ?? 0) + 1)))
                                let partUrls = (0..<totalParts).compactMap { idx in
                                    model.companionClient.playbackLoopbackUrl(recordingId: item.id, partIndex: idx)
                                }
                                guard !partUrls.isEmpty else {
                                    model.store.showToast(msg: model.loc("err_recording_unavailable"), action: nil)
                                    return
                                }
                                activeSavedPlayback = SavedRecordingTarget(
                                    id: item.id,
                                    title: item.title,
                                    urls: partUrls,
                                    ownerProfileId: currentState.activeProfile.id,
                                    recording: nil,
                                    companionItem: item,
                                    dispatcharrRecording: nil,
                                    dispatcharrSession: nil,
                                    headers: [:]
                                )
                            }
                            .buttonStyle(.borderedProminent)
                            .tint(theme.accent)
                        }
                    }
                }
                }
            }
        }
    }

    static func isPlayableRecordingStatus(_ status: String) -> Bool {
        status == Recording.Companion.shared.COMPLETE
            || status == Recording.Companion.shared.PARTIAL
            || status == Recording.Companion.shared.ACTIVE
    }

    static func isPlayableDispatcharrRecording(_ rec: DispatcharrServerRecording) -> Bool {
        switch rec.status {
        case .completed, .recording:
            return true
        case .stopped:
            return !rec.fileUrl.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty
        default:
            return false
        }
    }

    static func hasPlayableMediaSource(
        _ rec: Recording,
        hasPairedCompanion: Bool,
        isCompanionReplayLocked: Bool = false
    ) -> Bool {
        guard isPlayableRecordingStatus(rec.status) else { return false }
        let hasDirectStorage = !(rec.smbRelativePath ?? "").isEmpty || !(rec.safDocumentUri ?? "").isEmpty
        let hasCompanionSource = !isCompanionReplayLocked &&
            (rec.originDevice?.contains("Companion") == true || hasPairedCompanion)
        return hasDirectStorage || hasCompanionSource
    }

    static func isCompanionLoopbackUrl(_ rawUrl: String?) -> Bool {
        guard let rawUrl,
              let url = URL(string: rawUrl),
              url.scheme?.lowercased() == "http",
              url.host == "127.0.0.1" else {
            return false
        }
        let segments = url.path.split(separator: "/").map(String.init)
        return segments.count == 4 && Int(segments[2]) != nil && segments[3] == "stream.ts"
    }

    static func isSavedPlaybackAuthorized(
        ownerProfileId: String,
        activeProfileId: String,
        effectiveDvr: Bool,
        usesCompanionStream: Bool,
        companionPaired: Bool,
        isCompanionReplayLocked: Bool,
        canAccessSource: Bool = true
    ) -> Bool {
        guard effectiveDvr,
              !ownerProfileId.isEmpty,
              activeProfileId == ownerProfileId,
              canAccessSource else {
            return false
        }
        if usesCompanionStream {
            guard !isCompanionReplayLocked && companionPaired else {
                return false
            }
        }
        return true
    }

    /// D-45: mirrors `DialbirdStringMappers.localizedRecordingDetail`. Rows written by the LAN DVR Companion and the
    /// shared core keep `detail` empty and carry a `RecordingDetailCodes` value that is localized here.
    private func localizedRecordingDetail(_ rec: Recording) -> String {
        let code = rec.detailCode ?? ""
        switch code {
        case "AFTER_BOOT": return model.loc("recordings_detail_after_boot")
        case "ANDROID_LIMIT": return model.loc("recordings_detail_android_limit")
        default: break
        }
        guard rec.detail.isEmpty else { return rec.detail }
        switch code {
        case "STOPPED_BY_USER": return model.loc("recordings_detail_stopped_by_user")
        case "STORAGE_FALLBACK": return model.loc("recordings_detail_storage_fallback")
        case "STREAM_ERROR": return model.loc("recordings_detail_stream_error")
        case "NO_SPACE": return model.loc("recordings_detail_no_space")
        case "PARTIAL": return model.loc("recordings_detail_partial")
        case "MISSED_WINDOW": return model.loc("recordings_detail_missed_window")
        case "INTERRUPTED": return model.loc("recordings_detail_interrupted")
        case "INTERRUPTED_RESUMED": return model.loc("recordings_detail_interrupted_resumed")
        case "SOURCE_DISABLED": return model.loc("recordings_detail_source_disabled")
        case "PROTECTED_STREAM": return model.loc("recordings_detail_protected_stream")
        case "FAILOVER_RECOVERED":
            return model.loc("recordings_detail_failover_recovered", Int64(max(rec.failoverCount, 1)))
        default: return ""
        }
    }

    @ViewBuilder
    private func recordingRow(_ rec: Recording, state st: MainUiState, tz: TimeZone) -> some View {
        let hasMediaSource = Self.hasPlayableMediaSource(
            rec,
            hasPairedCompanion: model.isCompanionPaired,
            isCompanionReplayLocked: model.isCompanionReplayLocked
        )

        DialbirdSurfaceCard(padding: 14) {
            HStack(spacing: 12) {
                VStack(alignment: .leading, spacing: 4) {
                    HStack(spacing: 8) {
                        Text(rec.title)
                            .font(DialbirdTheme.font(15, weight: .bold))
                            .foregroundStyle(theme.textPrimary)
                        Text(rec.status.uppercased())
                            .font(DialbirdTheme.font(10, weight: .bold))
                            .padding(.horizontal, 7)
                            .padding(.vertical, 2)
                            .background(Capsule().fill(rec.status == Recording.Companion.shared.ACTIVE ? theme.liveGreen.opacity(0.2) : theme.pillIdle))
                            .foregroundStyle(rec.status == Recording.Companion.shared.ACTIVE ? theme.liveGreen : theme.accentText)
                    }
                    Text("\(rec.channelTitle) · \(rec.effectiveStorageLabel) · \(DialbirdTimeFormatter.formatDateAndTime(epochMs: rec.startMs, use24Hour: st.use24HourTime, timeZone: tz, locale: model.activeLocale))")
                        .font(DialbirdTheme.font(12))
                        .foregroundStyle(theme.textMuted)
                    let detailText = localizedRecordingDetail(rec)
                    if !detailText.isEmpty {
                        Text(detailText)
                            .font(DialbirdTheme.font(11))
                            .foregroundStyle(theme.textSubtle)
                    }
                }
                Spacer()
                if rec.status == Recording.Companion.shared.ACTIVE {
                    if hasMediaSource {
                        Button(model.loc("recordings_play_chase_play")) {
                            openSavedRecordingAsync(rec, requireChasePlayReady: true)
                        }
                        .buttonStyle(.borderedProminent)
                        .tint(theme.accent)
                    }
                    Button(model.loc("common_stop")) {
                        guard !st.isMutationRestricted else { return }
                        model.store.stopRecording(item: rec)
                    }
                    .buttonStyle(.bordered)
                    .disabled(st.isMutationRestricted)
                } else {
                    if hasMediaSource {
                        Button(model.loc("common_play")) {
                            openSavedRecordingAsync(rec, requireChasePlayReady: false)
                        }
                        .buttonStyle(.borderedProminent)
                        .tint(theme.accent)
                    }
                    Button(role: .destructive) {
                        guard !st.isMutationRestricted else { return }
                        pendingDeletion = RecordingDeletion(name: rec.title, isRule: false) {
                            guard model.store.canAccessRecording(item: rec) else { return }
                            model.store.removeRecording(item: rec)
                        }
                    } label: {
                        Image(systemName: "trash").foregroundStyle(theme.error)
                    }
                    .accessibilityLabel(model.loc("common_delete"))
                    .buttonStyle(.dialbirdFocus(cornerRadius: 8))
                    .disabled(st.isMutationRestricted)
                }
            }
        }
    }

    @ViewBuilder
    private func dispatcharrRecordingRow(_ rec: DispatcharrServerRecording, state st: MainUiState) -> some View {
        let canPlay = Self.isPlayableDispatcharrRecording(rec)
        let canManage = (st.dispatcharrDvrPrivilegesBySource[rec.sourceId] == .manage) && !st.isMutationRestricted
        DialbirdSurfaceCard(padding: 14) {
            HStack {
                VStack(alignment: .leading, spacing: 4) {
                    Text(rec.title.isEmpty ? rec.channelName : rec.title)
                        .font(DialbirdTheme.font(15, weight: .bold))
                        .foregroundStyle(theme.textPrimary)
                    Text("\(rec.channelName) · \(rec.status.name)")
                        .font(DialbirdTheme.font(12))
                        .foregroundStyle(theme.textMuted)
                }
                Spacer()
                if canPlay {
                    Button(rec.status == .recording ? model.loc("recordings_play_chase_play") : model.loc("common_play")) {
                        let requestedProfileId = model.uiState.activeProfile.id
                        openRecordingTask?.cancel()
                        openRecordingTask = Task { @MainActor in
                            guard !Task.isCancelled else { return }
                            let session: DispatcharrPlayback?
                            do {
                                session = try await model.store.openDispatcharrPlayback(
                                    rec: rec,
                                    profileId: requestedProfileId,
                                    restart: false
                                )
                            } catch {
                                session = nil
                            }
                            if let session {
                                guard !Task.isCancelled else { return }
                                let url = (session.media.first as String?) ?? ""
                                let hdrs = (session.media.second as? [String: String]) ?? [:]
                                let freshRec = session.recording
                                let title = freshRec.title.isEmpty ? freshRec.channelName : freshRec.title
                                let currentState = model.uiState
                                guard currentState.enabledModules.effectiveDvr,
                                      currentState.activeProfile.id == requestedProfileId,
                                      model.store.isDispatcharrPlaybackCurrent(session: session),
                                      ParentalGate.shared.allowsVodCategory(
                                          categoryName: freshRec.title,
                                          rules: currentState.effectiveParentRules,
                                          contentRating: ParentalGate.shared.CATEGORY_ONLY_RATING
                                      ) else {
                                    return
                                }
                                guard !url.isEmpty else {
                                    model.store.showToast(msg: model.loc("err_recording_unavailable"), action: nil)
                                    return
                                }
                                activeSavedPlayback = SavedRecordingTarget(
                                    id: session.progressId,
                                    title: title,
                                    urls: [url],
                                    ownerProfileId: requestedProfileId,
                                    recording: nil,
                                    companionItem: nil,
                                    dispatcharrRecording: freshRec,
                                    dispatcharrSession: session,
                                    headers: hdrs
                                )
                            } else if !Task.isCancelled && model.uiState.activeProfile.id == requestedProfileId {
                                model.store.showToast(msg: model.loc("err_recording_unavailable"), action: nil)
                            }
                        }
                    }
                    .buttonStyle(.borderedProminent)
                    .tint(theme.accent)
                }

                if canManage && rec.status == .recording {
                    Button(model.loc("common_stop")) {
                        guard !model.uiState.isMutationRestricted,
                              model.uiState.dispatcharrDvrPrivilegesBySource[rec.sourceId] == .manage,
                              model.store.canAccessDispatcharrRecording(item: rec) else { return }
                        model.store.stopDispatcharrRecording(rec: rec)
                    }
                    .buttonStyle(.bordered)
                } else if canManage {
                    Button(role: .destructive) {
                        guard !model.uiState.isMutationRestricted,
                              model.uiState.dispatcharrDvrPrivilegesBySource[rec.sourceId] == .manage else { return }
                        pendingDeletion = RecordingDeletion(name: rec.title.isEmpty ? rec.channelName : rec.title, isRule: false) {
                            guard model.uiState.dispatcharrDvrPrivilegesBySource[rec.sourceId] == .manage,
                                  model.store.canAccessDispatcharrRecording(item: rec) else { return }
                            model.store.deleteDispatcharrRecording(rec: rec)
                        }
                    } label: {
                        Image(systemName: "trash").foregroundStyle(theme.error)
                    }
                    .accessibilityLabel(model.loc("common_delete"))
                    .buttonStyle(.dialbirdFocus(cornerRadius: 8))
                }
            }
        }
    }

    private func openSavedRecordingAsync(_ rec: Recording, requireChasePlayReady: Bool) {
        let store = model.store
        let storeBox = UncheckedSendable(value: store)
        let recBox = UncheckedSendable(value: rec)
        let requestedProfileId = model.uiState.activeProfile.id
        let bridge = model.dvrBridge
        let partCount = model.companionRecordings.first { $0.id == rec.id && $0.streamReady }?.partCount
        openRecordingTask?.cancel()
        openRecordingTask = Task { @MainActor in
            let (ready, uris) = await Task.detached(priority: .userInitiated) {
                guard storeBox.value.canAccessRecording(item: recBox.value) else { return (false, [String]()) }
                let isReady = !requireChasePlayReady || storeBox.value.canChasePlayRecording(item: recBox.value)
                guard isReady else { return (false, [String]()) }
                let resolved = if let bridge, let partCount {
                    bridge.resolvePlaybackUris(item: recBox.value, knownPartCount: partCount)
                } else {
                    storeBox.value.resolveRecordingPlaybackUriStrings(item: recBox.value)
                }
                return (isReady, resolved)
            }.value
            guard !Task.isCancelled else { return }
            let currentState = model.uiState
            guard currentState.enabledModules.effectiveDvr,
                  currentState.activeProfile.id == requestedProfileId,
                  store.canAccessRecording(item: rec) else {
                return
            }
            let companionBlocked = model.isCompanionReplayLocked || !model.isCompanionPaired
            let usableUris = companionBlocked ? uris.filter { !Self.isCompanionLoopbackUrl($0) } : uris
            let hasDirectStorage = !(rec.smbRelativePath ?? "").isEmpty || !(rec.safDocumentUri ?? "").isEmpty
            if !hasDirectStorage && companionBlocked {
                return
            }
            if !uris.isEmpty && usableUris.isEmpty {
                return
            }
            guard ready, !usableUris.isEmpty else {
                store.showToast(msg: model.loc("err_recording_unavailable"), action: nil)
                return
            }
            activeSavedPlayback = SavedRecordingTarget(
                id: rec.id,
                title: rec.title,
                urls: usableUris,
                ownerProfileId: requestedProfileId,
                recording: rec,
                companionItem: nil,
                dispatcharrRecording: nil,
                dispatcharrSession: nil,
                headers: [:]
            )
        }
    }

    @ViewBuilder
    private func sectionTitle(_ title: String) -> some View {
        Text(title)
            .font(DialbirdTheme.font(17, weight: .bold))
            .foregroundStyle(theme.textPrimary)
    }
}

private struct SavedRecordingTarget: Identifiable {
    let id: String
    let title: String
    let urls: [String]
    let ownerProfileId: String
    let recording: Recording?
    let companionItem: CompanionRecordingItem?
    let dispatcharrRecording: DispatcharrServerRecording?
    let dispatcharrSession: DispatcharrPlayback?
    let headers: [String: String]

    func usesCompanionStream(partIndex: Int) -> Bool {
        if companionItem != nil {
            return true
        }
        if dispatcharrRecording != nil {
            return false
        }
        let activeUrl = (partIndex >= 0 && partIndex < urls.count) ? urls[partIndex] : urls.first
        if RecordingsView.isCompanionLoopbackUrl(activeUrl) {
            return true
        }
        if let rec = recording {
            let hasDirectStorage = !(rec.smbRelativePath ?? "").isEmpty || !(rec.safDocumentUri ?? "").isEmpty
            return !hasDirectStorage
        }
        return false
    }
}

enum RecordingTimeline {
    static func progress(index: Int, position: Int64, partCount: Int, durations: [Int: Int64],
                         offset: Int64?, scheduled: Int64) -> (position: Int64, duration: Int64) {
        guard partCount > 1 else { return (position, durations[index] ?? 0) }
        let prefix = offset ?? (0..<index).reduce(Int64(0)) { $0 + (durations[$1] ?? 0) }
        let cumulative = prefix + max(0, position)
        if index == partCount - 1, let duration = durations[index] {
            return (cumulative, prefix + duration)
        }
        // A per-part duration must never be used as the completion threshold for the whole recording.
        let total = durations.count == partCount ? durations.values.reduce(0, +) : 0
        return (cumulative, total > cumulative ? total : 0)
    }

    static func isLastPart(index: Int, partCount: Int, isActiveRecording: Bool) -> Bool {
        !isActiveRecording && index >= max(0, partCount - 1)
    }
}

enum SavedRecordingPlaybackPhase: Equatable {
    case loading
    case playing
    case ended
    case failed

    /// While an open is in flight the slot still reports the previous part's or attempt's state, so it is ignored.
    static func resolve(status: SlotPlaybackStatus?, isBuffering: Bool, isOpening: Bool, openFailed: Bool) -> Self {
        if openFailed { return .failed }
        guard !isOpening, let status else { return .loading }
        if status == .error { return .failed }
        if status == .ended { return .ended }
        return isBuffering || status == .buffering ? .loading : .playing
    }

    func nextPart(after index: Int, partCount: Int) -> Int? {
        self == .ended && index + 1 < partCount ? index + 1 : nil
    }
}

private struct SavedRecordingPlayerSheet: View {
    private enum PlayerFocusTarget: Hashable {
        case playPause
        case videoSurface
        case skipCommercial
        case retry
    }

    @Environment(AppModel.self) private var model
    @Environment(\.dialbirdTheme) private var theme
    @Environment(\.scenePhase) private var scenePhase
    let target: SavedRecordingTarget
    let onClose: () -> Void
    @State private var isPaused = false
    @State private var currentPartIndex = 0
    @State private var knownDurations: [Int: Int64] = [:]
    @State private var knownOffsets: [Int: Int64] = [0: 0]
    @State private var hasClosed = false
    @State private var openPartTask: Task<Void, Never>?
    @State private var openPartGeneration: UInt64 = 0
    @State private var activeAdPromptMarker: AdBreakMarker?
    @State private var handledAdMarkerStarts: Set<Int64> = []
    @State private var phase: SavedRecordingPlaybackPhase = .loading
    @State private var isOpening = true
    @State private var openFailed = false
    @State private var lastPartPositionMs: Int64 = 0
    @State private var didPersistEnded = false
    #if os(tvOS)
    @FocusState private var focusedArea: PlayerFocusTarget?
    #endif

    private var currentPartAdMarkers: [AdBreakMarker] {
        let raw = target.recording?.adMarkersJson ?? target.companionItem?.adMarkersJson ?? ""
        let decoded = CommercialSkipMarkers.shared.decode(rawJson: raw)
        return decoded.filter { marker in
            if let idx = marker.partIndex {
                return idx.intValue == currentPartIndex
            }
            return currentPartIndex == 0
        }
    }

    private var isPlaybackAuthorized: Bool {
        let st = model.uiState
        let canAccessSource: Bool = {
            if let companionItem = target.companionItem {
                return model.canAccessCompanionRecording(companionItem)
            }
            if let session = target.dispatcharrSession {
                return model.store.isDispatcharrPlaybackCurrent(session: session) &&
                    ParentalGate.shared.allowsVodCategory(
                        categoryName: session.recording.title,
                        rules: st.effectiveParentRules,
                        contentRating: ParentalGate.shared.CATEGORY_ONLY_RATING
                    )
            }
            if let drec = target.dispatcharrRecording {
                return model.store.canAccessDispatcharrRecording(item: drec) &&
                    ParentalGate.shared.allowsVodCategory(
                        categoryName: drec.title,
                        rules: st.effectiveParentRules,
                        contentRating: ParentalGate.shared.CATEGORY_ONLY_RATING
                    )
            }
            if let rec = target.recording {
                return model.store.canAccessRecording(item: rec)
            }
            return false
        }()
        return RecordingsView.isSavedPlaybackAuthorized(
            ownerProfileId: target.ownerProfileId,
            activeProfileId: st.activeProfile.id,
            effectiveDvr: st.enabledModules.effectiveDvr,
            usesCompanionStream: target.usesCompanionStream(partIndex: currentPartIndex),
            companionPaired: model.isCompanionPaired,
            isCompanionReplayLocked: model.isCompanionReplayLocked,
            canAccessSource: canAccessSource
        )
    }

    var body: some View {
        ZStack(alignment: .topLeading) {
            Color.black.ignoresSafeArea()
            VideoSlotSurface(slotId: 0, engine: model.playbackEngine, aspectMode: model.uiState.singlePlayer.aspectMode)
                .ignoresSafeArea()

            VStack {
                ViewThatFits(in: .horizontal) {
                    HStack(spacing: 12) {
                        playerTopBarLeading
                        Spacer()
                        playerTopBarControls
                    }
                    VStack(alignment: .leading, spacing: 8) {
                        HStack(spacing: 10) {
                            playerTopBarLeading
                            Spacer(minLength: 0)
                        }
                        ScrollView(.horizontal, showsIndicators: false) {
                            HStack(spacing: 8) {
                                playerTopBarControls
                            }
                        }
                    }
                }
                .padding(20)

                #if os(tvOS)
                Button {
                    togglePlayPause()
                } label: {
                    Color.clear
                        .frame(maxWidth: .infinity, maxHeight: .infinity)
                        .contentShape(Rectangle())
                }
                .buttonStyle(.plain)
                .disabled(phase == .failed)
                .focused($focusedArea, equals: .videoSurface)
                .onMoveCommand { direction in
                    switch direction {
                    case .left:
                        seekRelative(deltaMs: -15_000)
                    case .right:
                        seekRelative(deltaMs: 30_000)
                    case .up:
                        focusedArea = .playPause
                    default:
                        break
                    }
                }
                #else
                Spacer()
                #endif

                if let adMarker = activeAdPromptMarker {
                    HStack {
                        Spacer()
                        Button(model.loc("recordings_skip_commercial_btn")) {
                            handledAdMarkerStarts.insert(adMarker.startMs)
                            activeAdPromptMarker = nil
                            let slot = model.playbackEngine.acquireSlot(slotId: 0)
                            slot.seekTo(positionMs: adMarker.endMs)
                        }
                        .buttonStyle(.borderedProminent)
                        #if os(tvOS)
                        .focused($focusedArea, equals: .skipCommercial)
                        .onAppear { focusedArea = .skipCommercial }
                        .onDisappear { if phase != .failed { focusedArea = .videoSurface } }
                        #endif
                        Button(model.loc("common_close")) {
                            handledAdMarkerStarts.insert(adMarker.startMs)
                            activeAdPromptMarker = nil
                        }
                        .buttonStyle(.bordered)
                    }
                    .padding(20)
                }
            }

            phaseOverlay
        }
        .overlay(alignment: .bottom) { toastOverlay }
        .task(id: currentPartIndex) {
            // M10: auto-advance multi-part recordings on EOF and drive AUTO_SKIP / PROMPT commercial markers.
            let markers = currentPartAdMarkers
            while !Task.isCancelled && !hasClosed {
                try? await Task.sleep(nanoseconds: 500_000_000)
                guard !Task.isCancelled && !hasClosed else { break }
                let slotState = model.playbackEngine.slotState(slotId: 0)
                let current = SavedRecordingPlaybackPhase.resolve(
                    status: slotState?.status,
                    isBuffering: slotState?.isBuffering ?? false,
                    isOpening: isOpening,
                    openFailed: openFailed
                )
                if phase != current { phase = current }
                if let next = current.nextPart(after: currentPartIndex, partCount: target.urls.count) {
                    switchPart(to: next)
                    break
                }
                if current == .ended && !didPersistEnded && target.dispatcharrSession != nil {
                    didPersistEnded = true
                    persistCurrentProgress(ended: true)
                }
                if current == .failed {
                    activeAdPromptMarker = nil
                    continue
                }
                if current == .playing,
                   let position = model.playbackEngine.acquireSlot(slotId: 0).currentPositionMs()?.int64Value,
                   position > 0 {
                    lastPartPositionMs = position
                }
                let mode = model.uiState.commercialSkipMode
                if mode == .off || markers.isEmpty {
                    if activeAdPromptMarker != nil { activeAdPromptMarker = nil }
                    continue
                }
                let slot = model.playbackEngine.acquireSlot(slotId: 0)
                let pos = slot.currentPositionMs()?.int64Value ?? 0
                if let hit = markers.first(where: { pos >= $0.startMs && pos < $0.endMs }) {
                    if !handledAdMarkerStarts.contains(hit.startMs) {
                        if mode == .autoSkip {
                            handledAdMarkerStarts.insert(hit.startMs)
                            activeAdPromptMarker = nil
                            slot.seekTo(positionMs: hit.endMs)
                            model.store.showToast(msg: model.loc("recordings_ad_skipped"), action: nil)
                        } else if activeAdPromptMarker?.startMs != hit.startMs {
                            activeAdPromptMarker = hit
                        }
                    }
                } else if activeAdPromptMarker != nil {
                    activeAdPromptMarker = nil
                }
            }
        }
        .onChange(of: isPlaybackAuthorized, initial: true) { _, allowed in
            if !allowed {
                closePlayback()
            }
        }
        .onAppear {
            guard isPlaybackAuthorized else {
                closePlayback()
                return
            }
            model.store.setSavedRecordingOpen(open: true)
            // H14: restore saved partIndex + partPositionMs instead of always reopening part 0 with cumulative offset.
            let initialPartIndex: Int
            if target.dispatcharrSession != nil {
                initialPartIndex = 0
            } else if model.uiState.activeProfile.id == target.ownerProfileId,
               let saved = model.store.getSavedWatchProgress(itemType: "recording", itemId: target.id) {
                initialPartIndex = max(0, min(target.urls.count - 1, Int(saved.partIndex)))
                if initialPartIndex > 0 && saved.positionMs > saved.partPositionMs {
                    knownOffsets[initialPartIndex] = saved.positionMs - saved.partPositionMs
                }
            } else {
                initialPartIndex = 0
            }
            currentPartIndex = initialPartIndex
            openPart(index: initialPartIndex, useSavedStartPos: true)
        }
        .onDisappear {
            closePlayback()
        }
        .onChange(of: scenePhase) { _, newScenePhase in
            // M139/M173: Persist progress and sync paused state whenever the app leaves active.
            if newScenePhase != .active && !hasClosed {
                persistCurrentProgress()
                if newScenePhase == .background && !isPaused {
                    isPaused = true
                }
            }
        }
        #if os(tvOS)
        .onPlayPauseCommand {
            togglePlayPause()
        }
        .onExitCommand {
            closePlayback()
        }
        #endif
    }

    @ViewBuilder
    private var playerTopBarLeading: some View {
        Button(model.loc("common_close")) {
            closePlayback()
        }
        .buttonStyle(.borderedProminent)

        Text(target.title)
            .font(DialbirdTheme.font(16, weight: .bold))
            .foregroundStyle(.white)
            .lineLimit(1)

        if target.urls.count > 1 {
            Text(model.loc("recordings_part_label", Int64(currentPartIndex + 1), Int64(target.urls.count)))
                .font(DialbirdTheme.font(12, weight: .semibold))
                .foregroundStyle(.white.opacity(0.85))
                .padding(.horizontal, 8)
                .padding(.vertical, 4)
                .background(Capsule().fill(Color.white.opacity(0.18)))
        }
    }

    @ViewBuilder
    private var playerTopBarControls: some View {
        Button("-15s") {
            seekRelative(deltaMs: -15_000)
        }
        .buttonStyle(.bordered)
        .disabled(phase == .failed)

        Button(isPaused ? model.loc("common_play") : model.loc("common_pause")) {
            togglePlayPause()
        }
        .buttonStyle(.bordered)
        .disabled(phase == .failed)
        #if os(tvOS)
        .focused($focusedArea, equals: .playPause)
        #endif

        let jumpSec = Int64(max(15, model.uiState.commercialJumpSec))
        Button("+\(jumpSec)s") {
            seekRelative(deltaMs: jumpSec * 1_000)
        }
        .buttonStyle(.bordered)
        .disabled(phase == .failed)

        if target.urls.count > 1 {
            if currentPartIndex > 0 {
                Button(model.loc("common_back")) {
                    switchPart(to: currentPartIndex - 1)
                }
                .buttonStyle(.bordered)
            }
            if currentPartIndex + 1 < target.urls.count {
                Button(model.loc("common_continue")) {
                    switchPart(to: currentPartIndex + 1)
                }
                .buttonStyle(.bordered)
            }
        }
    }

    @ViewBuilder
    private var phaseOverlay: some View {
        if phase == .loading {
            ProgressView()
                .tint(.white)
                .frame(maxWidth: .infinity, maxHeight: .infinity)
                .allowsHitTesting(false)
        } else if phase == .failed {
            playbackErrorCard
                .frame(maxWidth: .infinity, maxHeight: .infinity)
        }
    }

    /// The root toast is drawn underneath this full-screen cover.
    @ViewBuilder
    private var toastOverlay: some View {
        if let toast = model.toastState {
            let dark = theme.darkOverlayTheme
            Text(toast.message)
                .font(DialbirdTheme.font(13, weight: .medium))
                .foregroundStyle(dark.overlayText)
                .padding(.horizontal, 16)
                .padding(.vertical, 10)
                .background(Capsule().fill(dark.overlayCard))
                .padding(24)
                .allowsHitTesting(false)
        }
    }

    private var playbackErrorCard: some View {
        let dark = theme.darkOverlayTheme
        return VStack(alignment: .leading, spacing: 12) {
            Text(model.loc("recordings_decode_error_title"))
                .font(DialbirdTheme.font(16, weight: .bold))
                .foregroundStyle(dark.overlayText)
            Text(model.loc("recordings_decode_error_body"))
                .font(DialbirdTheme.font(13))
                .foregroundStyle(dark.overlayTextMuted)
            HStack(spacing: 10) {
                Button {
                    retryCurrentPart()
                } label: {
                    Text(model.loc("common_retry"))
                        .foregroundStyle(dark.onAccent)
                }
                .buttonStyle(.borderedProminent)
                .tint(dark.accent)
                #if os(tvOS)
                .focused($focusedArea, equals: .retry)
                .onAppear { focusedArea = .retry }
                .onDisappear { focusedArea = .videoSurface }
                #endif
                Button(model.loc("common_close")) {
                    closePlayback()
                }
                .buttonStyle(.bordered)
                .foregroundStyle(dark.overlayText)
            }
        }
        .padding(20)
        .frame(maxWidth: 560)
        .background(RoundedRectangle(cornerRadius: 16).fill(dark.overlayCard))
        .overlay(RoundedRectangle(cornerRadius: 16).strokeBorder(dark.overlayBorder, lineWidth: 1))
    }

    private func retryCurrentPart() {
        isPaused = false
        openPart(index: currentPartIndex, useSavedStartPos: false, resumeAtMs: lastPartPositionMs)
    }

    private func openPart(index: Int, useSavedStartPos: Bool, resumeAtMs: Int64 = 0) {
        guard !hasClosed, isPlaybackAuthorized else {
            closePlayback()
            return
        }
        guard index >= 0 && index < target.urls.count else { return }
        openPartTask?.cancel()
        openPartGeneration &+= 1
        let expectedGen = openPartGeneration
        isOpening = true
        openFailed = false
        didPersistEnded = false
        phase = .loading
        let url = target.urls[index]
        let req = AppleModelBuilders.shared.makePlaybackRequest(
            url: url,
            userAgent: model.uiState.defaultUserAgent,
            headers: target.headers,
            allowPrivateLan: URL(string: url).map { AppleStreamSecurity.isPrivateOrLanUrl($0) } ?? false
        )
        let startMs: KotlinLong? = {
            if let session = target.dispatcharrSession {
                if useSavedStartPos {
                    return session.startMs > 0 ? KotlinLong(value: session.startMs) : nil
                }
                return resumeAtMs > 0 ? KotlinLong(value: resumeAtMs) : nil
            }
            if useSavedStartPos && model.uiState.activeProfile.id == target.ownerProfileId {
                if let saved = model.store.getSavedWatchProgress(itemType: "recording", itemId: target.id) {
                    let offset = Int(saved.partIndex) == index
                        ? (saved.partIndex > 0 || saved.partPositionMs > 0 ? saved.partPositionMs : saved.positionMs)
                        : 0
                    return offset > 0 ? KotlinLong(value: offset) : nil
                }
                return nil
            }
            return resumeAtMs > 0 ? KotlinLong(value: resumeAtMs) : nil
        }()
        lastPartPositionMs = startMs?.int64Value ?? 0
        let cfg = AppleModelBuilders.shared.makeRecordingPlaybackConfig(
            recordingId: target.id,
            startPositionMs: startMs,
            engineConfig: model.store.currentEngineConfig(channelId: nil),
            aspectMode: model.uiState.singlePlayer.aspectMode
        )
        openPartTask = Task { @MainActor in
            guard !Task.isCancelled, expectedGen == openPartGeneration, !hasClosed, isPlaybackAuthorized else {
                if !hasClosed && !isPlaybackAuthorized {
                    closePlayback()
                }
                return
            }
            let handle = model.playbackEngine.acquireSlot(slotId: 0)
            // Route through AppleSlotOpener (@Throws): makePlaybackRequest builds a static request URL,
            // and PlayerSlotHandle.open has no @Throws in common Kotlin, so wrapping it ensures any
            // Kotlin exception during slot open surfaces as a Swift error instead of aborting.
            do {
                try await AppleSlotOpener.shared.openSlot(handle: handle, request: req, config: cfg)
            } catch {
                guard !Task.isCancelled, expectedGen == openPartGeneration, !hasClosed else { return }
                openFailed = true
                phase = .failed
            }
            if expectedGen == openPartGeneration { isOpening = false }
            if !Task.isCancelled && expectedGen == openPartGeneration && !hasClosed && !isPlaybackAuthorized {
                closePlayback()
            }
        }
    }

    private func switchPart(to newIndex: Int) {
        guard newIndex >= 0 && newIndex < target.urls.count else { return }
        let previous = model.playbackEngine.acquireSlot(slotId: 0)
        let elapsed = previous.currentPositionMs()?.int64Value ?? 0
        let duration = max(elapsed, previous.durationMs()?.int64Value ?? 0)
        if duration > 0 {
            knownDurations[currentPartIndex] = duration
            if let start = knownOffsets[currentPartIndex] { knownOffsets[currentPartIndex + 1] = start + duration }
        }
        currentPartIndex = newIndex
        isPaused = false
        activeAdPromptMarker = nil
        handledAdMarkerStarts.removeAll()
        openPart(index: newIndex, useSavedStartPos: false)
    }

    private func togglePlayPause() {
        guard phase != .failed else { return }
        let slot = model.playbackEngine.acquireSlot(slotId: 0)
        if isPaused {
            slot.play()
        } else {
            slot.pause()
            persistCurrentProgress()
        }
        isPaused.toggle()
    }

    private func seekRelative(deltaMs: Int64) {
        let slot = model.playbackEngine.acquireSlot(slotId: 0)
        let cur = slot.currentPositionMs()?.int64Value ?? 0
        slot.seekTo(positionMs: max(0, cur + deltaMs))
    }

    private func persistCurrentProgress(ended: Bool = false) {
        let handle = model.playbackEngine.acquireSlot(slotId: 0)
        let pos = handle.currentPositionMs()?.int64Value ?? 0
        let dur = handle.durationMs()?.int64Value ?? 0
        guard pos > 0 || dur > 0 else { return }
        if dur > 0 { knownDurations[currentPartIndex] = dur }
        if let session = target.dispatcharrSession {
            model.store.saveDispatcharrProgress(
                session: session,
                positionMs: pos,
                durationMs: dur,
                ended: ended,
                restart: false
            )
            return
        }
        let scheduled = target.recording.map { $0.endMs - $0.startMs }
            ?? target.companionItem.map { $0.endMs - $0.startMs } ?? 0
        let totals = RecordingTimeline.progress(
            index: currentPartIndex, position: pos, partCount: target.urls.count,
            durations: knownDurations, offset: knownOffsets[currentPartIndex], scheduled: scheduled
        )
        if let rec = target.recording {
            let isActive = rec.status == Recording.Companion.shared.ACTIVE
            let isLast = RecordingTimeline.isLastPart(
                index: currentPartIndex,
                partCount: target.urls.count,
                isActiveRecording: isActive
            )
            model.store.saveRecordingWatchProgress(
                recording: rec,
                positionMs: totals.position,
                durationMs: isActive ? 0 : totals.duration,
                partIndex: Int32(currentPartIndex),
                partPositionMs: pos,
                isLastPart: isLast,
                profileId: target.ownerProfileId
            )
        } else {
            // M139: Persist Companion and Dispatcharr recording progress so resume & Continue Watching work.
            let channelId = target.companionItem?.channelId ?? target.dispatcharrRecording.map { String($0.channelId) }
            let isRemoteActive = target.companionItem?.status == Recording.Companion.shared.ACTIVE
                || target.dispatcharrRecording?.status == .recording
            ApplePlaybackState.shared.saveRemotePart(
                store: model.store,
                profileId: target.ownerProfileId,
                itemId: target.id,
                title: target.title,
                channelId: channelId,
                positionMs: totals.position,
                durationMs: isRemoteActive ? 0 : totals.duration,
                partIndex: Int32(currentPartIndex),
                partPositionMs: pos,
                isLastPart: RecordingTimeline.isLastPart(
                    index: currentPartIndex,
                    partCount: target.urls.count,
                    isActiveRecording: isRemoteActive
                )
            )
        }
    }

    private func closePlayback() {
        guard !hasClosed else { return }
        hasClosed = true
        openPartTask?.cancel()
        openPartTask = nil
        openPartGeneration &+= 1
        persistCurrentProgress(ended: phase == .ended)
        model.playbackEngine.releaseSlot(slotId: 0)
        model.store.setSavedRecordingOpen(open: false)
        onClose()
    }
}

/// Without a rule the sheet creates a repeating rule.
private struct AutoDvrRuleEditTarget: Identifiable {
    let rule: AutoDvrRuleEntity?
    var id: String { rule?.id ?? "" }
}

private struct EditAutoDvrRuleSheet: View {
    @Environment(AppModel.self) private var model
    @Environment(\.dialbirdTheme) private var theme

    let rule: AutoDvrRuleEntity?
    let existingRules: [AutoDvrRuleEntity]
    let channels: [ChannelEntity]
    let isRestricted: Bool
    let onSaveRecurring: (String, String, [String], Int, Int, Int, Int) -> Void
    let onSave: (String, String, String, String?, Int, Int) -> Void
    let onDismiss: () -> Void

    @State private var label: String
    @State private var ruleType: String
    @State private var matchQuery: String
    @State private var selectedChannelId: String?
    @State private var prePad: Int
    @State private var postPad: Int
    @State private var days: Set<Int>
    @State private var startMinutes: Int
    @State private var endMinutes: Int

    init(
        rule: AutoDvrRuleEntity?,
        existingRules: [AutoDvrRuleEntity],
        defaultPrePad: Int,
        defaultPostPad: Int,
        channels: [ChannelEntity],
        isRestricted: Bool,
        onSaveRecurring: @escaping (String, String, [String], Int, Int, Int, Int) -> Void,
        onSave: @escaping (String, String, String, String?, Int, Int) -> Void,
        onDismiss: @escaping () -> Void
    ) {
        self.rule = rule
        self.existingRules = existingRules
        self.onSaveRecurring = onSaveRecurring
        self.channels = channels
        self.isRestricted = isRestricted
        self.onSave = onSave
        self.onDismiss = onDismiss
        _label = State(initialValue: rule?.label ?? "")
        _ruleType = State(initialValue: rule?.ruleType.uppercased() ?? "RECURRING")
        _matchQuery = State(initialValue: rule?.matchQuery ?? "")
        _selectedChannelId = State(initialValue: rule?.channelId)
        _prePad = State(initialValue: max(0, min(15, rule.map { Int($0.prePaddingMinutes) } ?? defaultPrePad)))
        _postPad = State(initialValue: max(0, min(120, rule.map { Int($0.postPaddingMinutes) } ?? defaultPostPad)))
        let schedule = RecurringSchedule.shared
        let stored = rule.flatMap { RecurringRuleFormat.isRecurring($0.ruleType) ? $0 : nil }
        let start = stored.map { $0.recurrenceStartMinutes }.flatMap { (0..<1440).contains($0) ? $0 : nil }
            ?? schedule.DEFAULT_START_MINUTES
        let duration = stored.map { $0.recurrenceDurationMinutes }
            .flatMap { schedule.isValidDuration(durationMinutes: $0) ? $0 : nil } ?? schedule.DEFAULT_DURATION_MINUTES
        _days = State(initialValue: stored.map { RecurringRuleFormat.days($0.recurrenceRule) } ?? [])
        _startMinutes = State(initialValue: Int(start))
        _endMinutes = State(initialValue: Int(schedule.endMinutes(startMinutes: start, durationMinutes: duration)))
    }

    private var monthlyDay: Int {
        guard let rule, RecurringRuleFormat.isRecurring(rule.ruleType) else { return 0 }
        return Int(RecurringSchedule.shared.dayOfMonth(recurrenceRule: rule.recurrenceRule))
    }

    private var recurringProblem: RecurringRuleFormat.Problem? {
        RecurringRuleFormat.problem(
            channelId: selectedChannelId,
            days: days,
            monthlyDay: monthlyDay,
            start: startMinutes,
            end: endMinutes,
            existingRules: existingRules,
            excludingRuleId: rule?.id
        )
    }

    private func saveRecurring() {
        guard !isRestricted, recurringProblem == nil, let channelId = selectedChannelId else { return }
        let schedule = RecurringSchedule.shared
        onSaveRecurring(
            label.trimmingCharacters(in: .whitespacesAndNewlines),
            channelId,
            days.isEmpty
                ? ["MONTHLY:\(monthlyDay)"]
                : schedule.rulesForDays(days: RecurringRuleFormat.kotlinDays(days), preferred: rule?.recurrenceRule ?? ""),
            startMinutes,
            Int(schedule.durationBetween(startMinutes: Int32(startMinutes), endMinutes: Int32(endMinutes))),
            prePad,
            postPad
        )
    }

    var body: some View {
        NavigationStack {
            Form {
                Section {
                    if rule != nil {
                        Picker(model.loc("recordings_auto_dvr_type_label"), selection: $ruleType) {
                            Text(model.loc("recordings_auto_dvr_type_team")).tag("TEAM")
                            Text(model.loc("recordings_auto_dvr_type_keyword")).tag("KEYWORD")
                            Text(model.loc("recordings_auto_dvr_type_channel_show")).tag("CHANNEL_SHOW")
                            Text(model.loc("recurring_type")).tag("RECURRING")
                        }
                    }
                    TextField(model.loc("recordings_auto_dvr_label_field"), text: $label)
                    if ruleType != "RECURRING" {
                        TextField(model.loc("recordings_auto_dvr_query_keyword"), text: $matchQuery)
                    }
                }

                if ruleType == "CHANNEL_SHOW" || ruleType == "RECURRING" {
                    Section(model.loc("recordings_choose_channel")) {
                        ChannelSearchButton(channels: channels, allowEmpty: true, selectedId: Binding(
                            get: { selectedChannelId ?? "" },
                            set: { selectedChannelId = $0.isEmpty ? nil : $0 }
                        ))
                    }
                }

                if ruleType == "RECURRING" {
                    RecurringScheduleSection(
                        days: $days,
                        monthlyDay: monthlyDay,
                        start: $startMinutes,
                        end: $endMinutes,
                        problem: recurringProblem
                    )
                }

                Section {
                    #if os(tvOS)
                    HStack {
                        Text("-\(prePad)m")
                        Spacer()
                        Button("-") {
                            if prePad > 0 { prePad -= 1 }
                        }
                        .buttonStyle(.bordered)
                        Button("+") {
                            if prePad < 15 { prePad += 1 }
                        }
                        .buttonStyle(.bordered)
                    }
                    HStack {
                        Text("+\(postPad)m")
                        Spacer()
                        Button("-") {
                            postPad = max(0, postPad - 5)
                        }
                        .buttonStyle(.bordered)
                        Button("+") {
                            postPad = min(120, postPad + 5)
                        }
                        .buttonStyle(.bordered)
                    }
                    #else
                    Stepper("-\(prePad)m", value: $prePad, in: 0...15)
                    Stepper("+\(postPad)m", value: $postPad, in: 0...120, step: 5)
                    #endif
                }
            }
            .navigationTitle(model.loc(rule == nil ? "recurring_add" : "recordings_auto_dvr_edit_title"))
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button(model.loc("common_cancel"), action: onDismiss)
                }
                ToolbarItem(placement: .confirmationAction) {
                    Button(model.loc("common_save")) {
                        if ruleType == "RECURRING" {
                            saveRecurring()
                            return
                        }
                        let cleanQuery = matchQuery.trimmingCharacters(in: .whitespacesAndNewlines)
                        guard !isRestricted, !cleanQuery.isEmpty else { return }
                        let requiresChannel = ruleType == "CHANNEL_SHOW"
                        if requiresChannel, (selectedChannelId ?? "").isEmpty { return }
                        onSave(
                            label.trimmingCharacters(in: .whitespacesAndNewlines),
                            ruleType,
                            cleanQuery,
                            requiresChannel ? selectedChannelId : (ruleType == rule?.ruleType.uppercased() ? rule?.channelId : nil),
                            prePad,
                            postPad
                        )
                    }
                    .disabled(
                        isRestricted || (ruleType == "RECURRING"
                            ? recurringProblem != nil
                            : matchQuery.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty ||
                                (ruleType == "CHANNEL_SHOW" && (selectedChannelId ?? "").isEmpty))
                    )
                }
            }
        }
    }
}

/// Shared cancellable, capped channel search helper so large lineups never block the main thread.
enum AppleChannelSearch {
    static let defaultLimit = 120

    static func filter(channels: [ChannelEntity], query: String, limit: Int = defaultLimit) -> [ChannelEntity] {
        let trimmed = query.trimmingCharacters(in: .whitespacesAndNewlines)
        guard limit > 0 else { return [] }
        if trimmed.isEmpty {
            return Array(channels.prefix(limit))
        }
        var results: [ChannelEntity] = []
        results.reserveCapacity(min(limit, 32))
        for channel in channels {
            if Task.isCancelled { return [] }
            if channel.title.localizedCaseInsensitiveContains(trimmed) {
                results.append(channel)
                if results.count >= limit { break }
            }
        }
        return results
    }
}

/// Build rows on demand so a large lineup never becomes a menu with thousands of actions.
struct ChannelSearchButton: View {
    @Environment(AppModel.self) private var model
    let channels: [ChannelEntity]
    let allowEmpty: Bool
    @Binding var selectedId: String
    @State private var query = ""
    @State private var presenting = false
    @State private var matches: [ChannelEntity] = []
    @State private var selectedTitle: String?

    var body: some View {
        Button {
            query = ""
            matches = Array(channels.prefix(AppleChannelSearch.defaultLimit))
            presenting = true
        } label: {
            Text(selectedTitle ?? model.loc("common_none"))
        }
        .onChange(of: selectedId, initial: true) { _, id in
            selectedTitle = id.isEmpty ? nil : channels.first { $0.channelId == id }?.title
        }
        .onChange(of: channels.count) { _, _ in
            selectedTitle = selectedId.isEmpty ? nil : channels.first { $0.channelId == selectedId }?.title
        }
        .sheet(isPresented: $presenting) {
            NavigationStack {
                List {
                    if allowEmpty {
                        Button(model.loc("common_none")) {
                            selectedId = ""
                            selectedTitle = nil
                            presenting = false
                        }
                    }
                    ForEach(matches, id: \.channelId) { channel in
                        Button {
                            selectedId = channel.channelId
                            selectedTitle = channel.title
                            presenting = false
                        } label: {
                            HStack {
                                Text(channel.title)
                                if channel.channelId == selectedId { Image(systemName: "checkmark") }
                            }
                        }
                    }
                }
                .navigationTitle(model.loc("recordings_choose_channel"))
                .searchable(text: $query, prompt: model.loc("recordings_search_channels"))
                .task(id: query) {
                    let snapshot = channels
                    let q = query
                    let worker = Task.detached(priority: .userInitiated) {
                        AppleChannelSearch.filter(channels: snapshot, query: q)
                    }
                    let filtered = await withTaskCancellationHandler {
                        await worker.value
                    } onCancel: {
                        worker.cancel()
                    }
                    if !Task.isCancelled {
                        matches = filtered
                    }
                }
                .toolbar {
                    ToolbarItem(placement: .cancellationAction) {
                        Button(model.loc("common_cancel")) { presenting = false }
                    }
                }
            }
        }
    }
}
