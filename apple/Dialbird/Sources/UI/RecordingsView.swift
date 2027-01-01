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
    @State private var openRecordingTask: Task<Void, Never>?

    var body: some View {
        let st = model.recordingsState
        let tz = DialbirdTimeFormatter.resolvedTimeZone(for: st)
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
            LazyVStack(alignment: .leading, spacing: 20) {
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

                // D01: Pending / reconciling Dispatcharr bookings ("Checking recording")
                if !st.pendingDispatcharrBookings.isEmpty {
                    sectionTitle(model.loc("recordings_pending_checking_section"))
                    ForEach(st.pendingDispatcharrBookings, id: \.requestId) { booking in
                        pendingDispatcharrBookingRow(booking, state: st)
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
                    .buttonStyle(.dialbirdPrimary)
                    .tint(theme.accent)
                    .disabled(st.isMutationRestricted)
                }
                HStack(spacing: 10) {
                    Button {
                        guard !st.isMutationRestricted else { return }
                        editingRule = AutoDvrRuleEditTarget(rule: nil)
                    } label: {
                        Label(model.loc("recurring_add"), systemImage: "calendar.badge.plus")
                    }
                    .buttonStyle(.bordered)
                    .disabled(st.isMutationRestricted)

                    if st.enabledModules.effectiveSports {
                        Button {
                            guard !st.isMutationRestricted else { return }
                            model.store.addMyTeamsAutoDvrRules()
                        } label: {
                            Label(model.loc("recordings_auto_dvr_my_teams"), systemImage: "sportscourt")
                        }
                        .buttonStyle(.bordered)
                        .disabled(st.isMutationRestricted)
                    }
                }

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

                // D02 / D07: Auto-DVR rule explanations (skipped, retimed, or conflicted candidates)
                if !st.autoDvrRuleExplanations.isEmpty {
                    sectionTitle(model.loc("recordings_auto_dvr_explanations_title"))
                    ForEach(Array(st.autoDvrRuleExplanations.prefix(12).enumerated()), id: \.offset) { _, exp in
                        DialbirdSurfaceCard(padding: 12) {
                            VStack(alignment: .leading, spacing: 4) {
                                HStack {
                                    Text(exp.title)
                                        .font(DialbirdTheme.font(13, weight: .semibold))
                                        .foregroundStyle(theme.textPrimary)
                                        .lineLimit(1)
                                    Spacer()
                                    Text(exp.kind)
                                        .font(DialbirdTheme.font(10, weight: .bold))
                                        .foregroundStyle(theme.accentText)
                                }
                                Text(exp.detail.isEmpty ? exp.reason : "\(exp.reason) · \(exp.detail)")
                                    .font(DialbirdTheme.font(11))
                                    .foregroundStyle(theme.textMuted)
                                    .lineLimit(2)
                            }
                            .frame(maxWidth: .infinity, alignment: .leading)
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
        .task(id: st.pendingOpenRecordingId) {
            guard let pending = st.pendingOpenRecordingId else { return }
            let owner = st.activeProfile.id
            // A deep link can arrive before the first recording observation.
            for _ in 0..<40 {
                let current = model.currentState
                guard !Task.isCancelled, current.pendingOpenRecordingId == pending else { return }
                guard current.enabledModules.effectiveDvr, current.activeProfile.id == owner,
                      !current.isProfileSelectionRequired, !model.isCompanionReplayLocked else { break }
                if let row = current.recordings.first(where: { $0.id == pending }) {
                    guard model.store.canAccessRecording(item: row) else { break }
                    model.store.playback.consumePendingOpenRecordingId()
                    openSavedRecordingAsync(row, requireChasePlayReady: row.status == Recording.Companion.shared.ACTIVE)
                    return
                }
                try? await Task.sleep(nanoseconds: 125_000_000)
            }
            guard !Task.isCancelled, model.currentState.pendingOpenRecordingId == pending else { return }
            model.store.playback.consumePendingOpenRecordingId()
            model.store.showToast(msg: model.loc("err_recording_unavailable"), action: nil)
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
                let rows = model.recordingsState.dispatcharrRecordings.filter { model.store.canAccessDispatcharrRecording(item: $0) }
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
                let latestRows = model.recordingsState.dispatcharrRecordings.filter { model.store.canAccessDispatcharrRecording(item: $0) }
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
                guard !model.recordingsState.isMutationRestricted else { return }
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

    @ViewBuilder
    private func pendingDispatcharrBookingRow(_ booking: DispatcharrPendingBookingEntity, state st: MainUiState) -> some View {
        let isQuarantined = booking.status == DispatcharrPendingBookingEntity.companion.STATUS_QUARANTINED
        let statusLabel: String = {
            switch booking.status {
            case DispatcharrPendingBookingEntity.companion.STATUS_QUARANTINED:
                return model.loc("recordings_pending_quarantined_badge")
            case DispatcharrPendingBookingEntity.companion.STATUS_AMBIGUOUS:
                return model.loc("recordings_pending_ambiguous_badge")
            case DispatcharrPendingBookingEntity.companion.STATUS_REFUSED:
                return model.loc("recordings_pending_refused_badge")
            default:
                return model.loc("recordings_pending_checking_badge")
            }
        }()
        let badgeColor = isQuarantined ? theme.error : theme.warning
        let canRetry = !isQuarantined && (
            booking.status == DispatcharrPendingBookingEntity.companion.STATUS_REFUSED
                || booking.status == DispatcharrPendingBookingEntity.companion.STATUS_AMBIGUOUS
        )
        let detailMessage = !booking.lastError.isEmpty
            ? booking.lastError
            : (isQuarantined ? model.loc("recordings_pending_quarantined_body") : "")
        DialbirdSurfaceCard(padding: 12) {
            VStack(alignment: .leading, spacing: 8) {
                HStack(spacing: 8) {
                    Text(booking.programTitle)
                        .font(DialbirdTheme.font(14, weight: .semibold))
                        .foregroundStyle(theme.textPrimary)
                        .lineLimit(1)
                    Spacer()
                    Text(statusLabel)
                        .font(DialbirdTheme.font(10, weight: .bold))
                        .padding(.horizontal, 8)
                        .padding(.vertical, 3)
                        .background(Capsule().fill(badgeColor.opacity(0.2)))
                        .foregroundStyle(badgeColor)
                }
                if !detailMessage.isEmpty {
                    Text(detailMessage)
                        .font(DialbirdTheme.font(11))
                        .foregroundStyle(theme.textMuted)
                        .lineLimit(3)
                }
                HStack(spacing: 8) {
                    if !isQuarantined {
                        Button(model.loc("recordings_pending_recheck_btn")) {
                            Task { await model.reconcilePendingDispatcharrBookings(sourceId: booking.sourceId) }
                        }
                        .buttonStyle(.bordered)
                        .disabled(st.isMutationRestricted)
                    }

                    if canRetry {
                        Button(model.loc("common_retry")) {
                            Task { _ = await model.retryPendingDispatcharrBooking(requestId: booking.requestId) }
                        }
                        .buttonStyle(.dialbirdPrimary)
                        .tint(theme.accent)
                        .disabled(st.isMutationRestricted)
                    }

                    Button(model.loc("common_dismiss")) {
                        Task { await model.dismissPendingDispatcharrBooking(requestId: booking.requestId) }
                    }
                    .buttonStyle(.bordered)
                    .disabled(st.isMutationRestricted)
                }
            }
            .frame(maxWidth: .infinity, alignment: .leading)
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
                                openCompanionRecording(item, server: server)
                            }
                            .buttonStyle(.dialbirdPrimary)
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
                        .buttonStyle(.dialbirdPrimary)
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
                        .buttonStyle(.dialbirdPrimary)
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
                        let requestedProfileId = model.recordingsState.activeProfile.id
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
                                let currentState = model.recordingsState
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
                                    headers: hdrs,
                                    allowPrivateLan: SavedRecordingTarget.shouldAllowPrivateLan(
                                        url: url,
                                        dispatcharrSession: session
                                    )
                                )
                            } else if !Task.isCancelled && model.recordingsState.activeProfile.id == requestedProfileId {
                                model.store.showToast(msg: model.loc("err_recording_unavailable"), action: nil)
                            }
                        }
                    }
                    .buttonStyle(.dialbirdPrimary)
                    .tint(theme.accent)
                }

                if canManage && rec.status == .recording {
                    Button(model.loc("common_stop")) {
                        guard !model.recordingsState.isMutationRestricted,
                              model.recordingsState.dispatcharrDvrPrivilegesBySource[rec.sourceId] == .manage,
                              model.store.canAccessDispatcharrRecording(item: rec) else { return }
                        model.store.stopDispatcharrRecording(rec: rec)
                    }
                    .buttonStyle(.bordered)
                } else if canManage {
                    Button(role: .destructive) {
                        guard !model.recordingsState.isMutationRestricted,
                              model.recordingsState.dispatcharrDvrPrivilegesBySource[rec.sourceId] == .manage else { return }
                        pendingDeletion = RecordingDeletion(name: rec.title.isEmpty ? rec.channelName : rec.title, isRule: false) {
                            guard model.recordingsState.dispatcharrDvrPrivilegesBySource[rec.sourceId] == .manage,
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

    private struct SavedRecordingOpenResult: Sendable {
        let ready: Bool
        let uris: [String]
        let companionParts: [ResolvedCompanionPlaybackPart]

        static let unavailable = Self(ready: false, uris: [], companionParts: [])
    }

    private func runDetachedOpenTask<T: Sendable>(
        _ work: @escaping @Sendable () -> T,
        onMain: @escaping @MainActor (T) -> Void
    ) {
        openRecordingTask?.cancel()
        openRecordingTask = Task { @MainActor in
            guard !Task.isCancelled else { return }
            let worker = Task.detached(priority: .userInitiated) { work() }
            let result = await withTaskCancellationHandler {
                await worker.value
            } onCancel: {
                worker.cancel()
            }
            guard !Task.isCancelled else { return }
            onMain(result)
        }
    }

    private func openCompanionRecording(_ item: CompanionRecordingItem, server: CompanionServerRecord) {
        let profile = model.recordingsState.activeProfile.id
        let client = model.companionClient
        let pairing = model.companionPairingRevision
        guard model.recordingsState.enabledModules.effectiveDvr,
              client.currentServer == server,
              model.canAccessCompanionRecording(item) else { return }
        runDetachedOpenTask {
            client.playbackManifest(recordingId: item.id, item: item, count: 0, expectedServer: server)
        } onMain: { resolved in
            let current = model.recordingsState
            guard current.activeProfile.id == profile,
                  current.enabledModules.effectiveDvr, !current.isProfileSelectionRequired,
                  pairing == model.companionPairingRevision, client.currentServer == server,
                  let latest = model.companionRecordings.first(where: { $0.id == item.id }),
                  latest.streamReady, latest.manifestRevision == item.manifestRevision,
                  model.canAccessCompanionRecording(latest) else { return }
            guard let parts = resolved, parts.contains(where: { $0.availability != .absent }) else {
                model.store.showToast(msg: model.loc("err_recording_unavailable"), action: nil)
                return
            }
            activeSavedPlayback = SavedRecordingTarget(
                id: item.id, title: latest.title, urls: parts.map { $0.streamUrl ?? "" },
                ownerProfileId: profile, recording: nil, companionItem: latest,
                dispatcharrRecording: nil, dispatcharrSession: nil, headers: [:], companionParts: parts
            )
        }
    }

    private func openSavedRecordingAsync(_ rec: Recording, requireChasePlayReady: Bool) {
        let store = model.store
        let storeBox = UncheckedSendable(value: store)
        let recBox = UncheckedSendable(value: rec)
        let requestedProfileId = model.recordingsState.activeProfile.id
        let bridge = model.dvrBridge
        let matchingCompanion = model.companionRecordings.first { $0.id == rec.id && $0.streamReady }
        let partCount = matchingCompanion?.partCount
        let pairing = model.companionPairingRevision
        let expectedServer = model.companionClient.currentServer
        runDetachedOpenTask { () -> SavedRecordingOpenResult in
            guard storeBox.value.canAccessRecording(item: recBox.value) else {
                return .unavailable
            }
            let isReady = !requireChasePlayReady || storeBox.value.canChasePlayRecording(item: recBox.value)
            guard isReady else {
                return .unavailable
            }
            if let bridge, matchingCompanion != nil || partCount != nil {
                let resolved = bridge.resolvePlaybackParts(
                    item: recBox.value,
                    knownPartCount: partCount,
                    companionItem: matchingCompanion
                )
                return SavedRecordingOpenResult(
                    ready: isReady,
                    uris: resolved.urls,
                    companionParts: resolved.companionParts
                )
            }
            return SavedRecordingOpenResult(
                ready: isReady,
                uris: storeBox.value.resolveRecordingPlaybackUriStrings(item: recBox.value),
                companionParts: []
            )
        } onMain: { resolved in
            let ready = resolved.ready
            let uris = resolved.uris
            let resolvedPartsRaw = resolved.companionParts
            let currentState = model.recordingsState
            guard currentState.enabledModules.effectiveDvr,
                  currentState.activeProfile.id == requestedProfileId,
                  store.canAccessRecording(item: rec) else {
                return
            }
            let companionBlocked = model.isCompanionReplayLocked || !model.isCompanionPaired ||
                pairing != model.companionPairingRevision || expectedServer != model.companionClient.currentServer
            let usableUris = companionBlocked ? uris.filter { !Self.isCompanionLoopbackUrl($0) } : uris
            let hasDirectStorage = !(rec.smbRelativePath ?? "").isEmpty || !(rec.safDocumentUri ?? "").isEmpty
            if (!hasDirectStorage && companionBlocked) || (!uris.isEmpty && usableUris.isEmpty) {
                store.showToast(msg: model.loc("err_recording_unavailable"), action: nil)
                return
            }
            guard ready, usableUris.contains(where: { !$0.isEmpty }) else {
                store.showToast(msg: model.loc("err_recording_unavailable"), action: nil)
                return
            }
            // C-H11: Reuse the exact aligned companionParts produced alongside `uris` in one pass.
            let resolvedParts: [ResolvedCompanionPlaybackPart] =
                (!companionBlocked && usableUris.contains(where: { Self.isCompanionLoopbackUrl($0) }))
                ? resolvedPartsRaw
                : []
            activeSavedPlayback = SavedRecordingTarget(
                id: rec.id,
                title: rec.title,
                urls: usableUris,
                ownerProfileId: requestedProfileId,
                recording: rec,
                companionItem: matchingCompanion,
                dispatcharrRecording: nil,
                dispatcharrSession: nil,
                headers: [:],
                companionParts: resolvedParts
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

enum RecordingTimeline {
    /// RD-R3: Removed dead unused `scheduled` parameter.
    static func progress(index: Int, position: Int64, partCount: Int, durations: [Int: Int64],
                         offset: Int64?) -> (position: Int64, duration: Int64) {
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
        isRestricted: Bool,
        onSaveRecurring: @escaping (String, String, [String], Int, Int, Int, Int) -> Void,
        onSave: @escaping (String, String, String, String?, Int, Int) -> Void,
        onDismiss: @escaping () -> Void
    ) {
        self.rule = rule
        self.existingRules = existingRules
        self.onSaveRecurring = onSaveRecurring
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
                        ChannelSearchButton(
                            allowEmpty: true,
                            selectedId: Binding(
                                get: { selectedChannelId ?? "" },
                                set: { selectedChannelId = $0.isEmpty ? nil : $0 }
                            ),
                            searchProvider: { q in
                                (try? await ApplePlaybackState.shared.searchPermittedChannels(
                                    store: model.store,
                                    state: model.currentState,
                                    query: q,
                                    limit: Int32(AppleChannelSearch.defaultLimit)
                                )) ?? []
                            },
                            titleResolver: { id in
                                model.store.lookupEnabledChannelById(channelId: id)?.title
                            }
                        )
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
                        .accessibilityLabel(Text("\(model.loc("settings_dvr_pre_padding_title")) −1"))
                        .accessibilityValue(Text("\(prePad)"))
                        .disabled(prePad <= 0)
                        Button("+") {
                            if prePad < 15 { prePad += 1 }
                        }
                        .buttonStyle(.bordered)
                        .accessibilityLabel(Text("\(model.loc("settings_dvr_pre_padding_title")) +1"))
                        .accessibilityValue(Text("\(prePad)"))
                        .disabled(prePad >= 15)
                    }
                    HStack {
                        Text("+\(postPad)m")
                        Spacer()
                        Button("-") {
                            postPad = max(0, postPad - 5)
                        }
                        .buttonStyle(.bordered)
                        .accessibilityLabel(Text("\(model.loc("settings_dvr_post_padding_title")) −5"))
                        .accessibilityValue(Text("\(postPad)"))
                        .disabled(postPad <= 0)
                        Button("+") {
                            postPad = min(120, postPad + 5)
                        }
                        .buttonStyle(.bordered)
                        .accessibilityLabel(Text("\(model.loc("settings_dvr_post_padding_title")) +5"))
                        .accessibilityValue(Text("\(postPad)"))
                        .disabled(postPad >= 120)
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
    let searchProvider: ((String) async -> [ChannelEntity])?
    let titleResolver: ((String) -> String?)?
    @State private var query = ""
    @State private var presenting = false
    @State private var matches: [ChannelEntity] = []
    @State private var selectedTitle: String?

    init(
        channels: [ChannelEntity] = [],
        allowEmpty: Bool,
        selectedId: Binding<String>,
        searchProvider: ((String) async -> [ChannelEntity])? = nil,
        titleResolver: ((String) -> String?)? = nil
    ) {
        self.channels = channels
        self.allowEmpty = allowEmpty
        self._selectedId = selectedId
        self.searchProvider = searchProvider
        self.titleResolver = titleResolver
    }

    private func resolveSelectedTitle(_ id: String) -> String? {
        guard !id.isEmpty else { return nil }
        if let resolver = titleResolver {
            return resolver(id)
        }
        return channels.first { $0.channelId == id }?.title
    }

    var body: some View {
        Button {
            query = ""
            matches = []
            presenting = true
        } label: {
            Label(selectedTitle ?? model.loc("common_none"), systemImage: "magnifyingglass")
                .multilineTextAlignment(.leading)
                .frame(minHeight: 44)
        }
        .buttonStyle(.bordered)
        .accessibilityLabel(model.loc("recordings_choose_channel"))
        .accessibilityValue(selectedTitle ?? model.loc("common_none"))
        .onChange(of: selectedId, initial: true) { _, id in
            selectedTitle = resolveSelectedTitle(id)
        }
        .onChange(of: channels) { _, _ in
            selectedTitle = resolveSelectedTitle(selectedId)
        }
        .onChange(of: model.catalogSlice.catalogRevision) { _, _ in
            selectedTitle = resolveSelectedTitle(selectedId)
        }
        .onChange(of: model.catalogSlice.activeProfileId) { _, _ in
            matches = []
            selectedTitle = resolveSelectedTitle(selectedId)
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
                .task(id: "\(model.catalogSlice.activeProfileId)|\(model.catalogSlice.catalogRevision)|\(model.catalogSlice.effectiveParentRules.hash())|\(query)") {
                    let q = query
                    if let provider = searchProvider {
                        matches = []
                        if !q.isEmpty { try? await Task.sleep(nanoseconds: 140_000_000) }
                        guard !Task.isCancelled else { return }
                        let rows = await provider(q)
                        if !Task.isCancelled { matches = rows }
                        return
                    }
                    let snapshot = channels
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
