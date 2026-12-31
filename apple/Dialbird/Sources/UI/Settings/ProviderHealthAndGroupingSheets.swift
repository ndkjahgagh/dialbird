import SwiftUI
import DialbirdCore

struct ProviderHealthSheet: View {
    @Environment(AppModel.self) private var model
    @Environment(\.dialbirdTheme) private var theme
    @Environment(\.dismiss) private var dismiss

    @State private var selectedSourceId = ""

    private func sanitizedProviderName(_ src: PlaylistSourceEntity) -> String {
        let trimmed = src.name.trimmingCharacters(in: .whitespacesAndNewlines)
        return trimmed.isEmpty ? model.loc("provider_health_fallback") : trimmed
    }

    private func checkStatusKey(_ status: ProviderCheckStatus) -> String {
        switch status {
        case .checking: return "provider_health_checking"
        case .active: return "provider_health_active"
        case .inactive: return "provider_health_inactive"
        case .playlist: return "provider_health_playlist"
        case .unsupported: return "provider_health_unsupported"
        case .failed: return "provider_health_failed"
        case .timeout: return "provider_health_timeout"
        default: return "provider_health_failed"
        }
    }

    private func outcomeKey(_ outcome: StreamOutcome) -> String {
        switch outcome {
        case .picture: return "provider_health_rendered"
        case .audio: return "player_radio_station_badge"
        case .interrupted: return "provider_health_interrupted"
        case .stalled: return "provider_health_stalled"
        case .refused: return "provider_health_refused"
        case .busy: return "provider_health_busy"
        case .unavailable: return "provider_health_unavailable"
        default: return "provider_health_unavailable"
        }
    }

    var body: some View {
        let _ = model.sourceSettingsState
        let st = model.recordingsState
        let enabledSources = st.sources.filter { $0.enabled }
        let selectedSource = enabledSources.first(where: { $0.id == selectedSourceId }) ?? enabledSources.first

        NavigationStack {
            List {
                if enabledSources.isEmpty {
                    Section {
                        Text(model.loc("provider_health_none"))
                            .foregroundStyle(.secondary)
                    }
                } else {
                    Section(model.loc("provider_health_title")) {
                        Text(model.loc("provider_health_hint"))
                            .font(.caption)
                            .foregroundStyle(.secondary)
                        ScrollView(.horizontal, showsIndicators: false) {
                            HStack(spacing: 8) {
                                ForEach(enabledSources, id: \.id) { src in
                                    Button {
                                        selectedSourceId = src.id
                                    } label: {
                                        DialbirdPill(
                                            title: sanitizedProviderName(src),
                                            isSelected: selectedSource?.id == src.id
                                        )
                                    }
                                    .buttonStyle(.dialbirdPillFocus)
                                }
                            }
                            .padding(.vertical, 4)
                        }
                    }

                    if let src = selectedSource {
                        let health = model.providerHealthBySource[src.id]
                        let guide = st.guideHealthBySource[src.id]
                        let sourceRecs = st.recordings.filter { $0.sourceId == src.id }
                        let srcType = SourceType.companion.fromString(raw: src.sourceType)

                        Section(sanitizedProviderName(src)) {
                            if let check = health?.check {
                                let elapsed = check.elapsedMs.map { " · \($0.int64Value) ms" } ?? ""
                                Text(model.loc(checkStatusKey(check.status)) + elapsed)
                                    .font(.subheadline.weight(.semibold))
                                    .foregroundStyle(
                                        (check.status == .active || check.status == .playlist) ? theme.liveGreen
                                            : (check.status == .failed || check.status == .timeout || check.status == .inactive) ? theme.error
                                            : theme.accentText
                                    )
                            }

                            let guideLineParts: [String] = {
                                var parts = ["\(model.loc("provider_health_channels")) \(src.lastSyncChannelCount)"]
                                if let g = guide, g.epgConfigured {
                                    parts.append("\(model.loc("provider_health_programs")) \(g.programsKept)")
                                }
                                let hasSyncErr = !src.lastSyncError.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty
                                    || !(guide?.lastGuideError.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty ?? true)
                                if hasSyncErr {
                                    parts.append(model.loc("provider_health_sync_error"))
                                }
                                if let g = guide,
                                   g.epgConfigured,
                                   g.programsKept > 0,
                                   g.maxProgramEndEpochSec > 0 {
                                    let nowSec = Int64(Date().timeIntervalSince1970)
                                    let frozen = g.maxProgramEndEpochSec <= nowSec
                                        || (g.lastHorizonAdvanceEpochSec > 0 && nowSec - g.lastHorizonAdvanceEpochSec >= 172_800)
                                    if frozen {
                                        parts.append(model.loc("provider_health_epg_frozen"))
                                    }
                                }
                                return parts
                            }()
                            Text(guideLineParts.joined(separator: "  ·  "))
                                .font(.caption)
                                .foregroundStyle(.secondary)

                            let depth = guide?.depthMetrics ?? model.settingsSlice.guideDepthMetrics
                            if depth.hasAnyMetrics {
                                VStack(alignment: .leading, spacing: 2) {
                                    Text(model.loc("guide_health_depth_title"))
                                        .font(.caption.weight(.semibold))
                                        .foregroundStyle(theme.accentText)
                                    Text(model.loc(
                                        "guide_health_depth_summary",
                                        Int64(depth.onNowCount),
                                        Int64(depth.hasImmediateNextCount),
                                        Int64(depth.continuous24hCount)
                                    ))
                                    .font(.caption)
                                    .foregroundStyle(.secondary)
                                    if depth.singleBlockStationCount > 0 || depth.inferredEndCount > 0 {
                                        Text(model.loc(
                                            "guide_health_depth_issues",
                                            Int64(depth.singleBlockStationCount),
                                            Int64(depth.inferredEndCount)
                                        ))
                                        .font(.caption)
                                        .foregroundStyle(theme.warning)
                                    }
                                }
                            }

                            let logos: LogoDiagnosticsSummary = {
                                if let g = guide, g.logoDiagnostics.totalVisibleChannels > 0 {
                                    return g.logoDiagnostics
                                }
                                return model.settingsSlice.logoDiagnostics
                            }()
                            if logos.totalVisibleChannels > 0 {
                                VStack(alignment: .leading, spacing: 2) {
                                    Text(model.loc("guide_health_logos_title"))
                                        .font(.caption.weight(.semibold))
                                        .foregroundStyle(theme.accentText)
                                    Text(model.loc(
                                        "guide_health_logos_summary",
                                        Int64(logos.missingLogoUrlCount),
                                        Int64(logos.logoLoadFailureCount),
                                        Int64(logos.totalVisibleChannels)
                                    ))
                                    .font(.caption)
                                    .foregroundStyle(logos.logoLoadFailureCount > 0 ? theme.warning : .secondary)
                                }
                            }

                            let avail = model.store.recordingAvailability(sourceId: src.id)
                            let availKey: String = {
                                if avail == .free { return "provider_health_free" }
                                if avail == .wouldPause { return "provider_health_pause" }
                                return "provider_health_full"
                            }()
                            let activeCount = sourceRecs.filter { $0.status == Recording.Companion.shared.ACTIVE }.count
                            let scheduledCount = sourceRecs.filter { $0.status == Recording.Companion.shared.SCHEDULED }.count
                            Text([
                                model.loc(availKey),
                                "\(model.loc("provider_health_recording")) \(activeCount)",
                                "\(model.loc("provider_health_scheduled")) \(scheduledCount)",
                            ].joined(separator: "  ·  "))
                                .font(.caption)
                                .foregroundStyle(.secondary)

                            if let health, !health.samples.isEmpty {
                                let total = health.samples.count
                                let successes = Int(health.successes)
                                let stalls = health.samples.filter { $0.outcome == .stalled }.count
                                let denied = health.samples.filter { $0.outcome == .refused || $0.outcome == .busy }.count
                                let other = max(0, total - successes - stalls - denied)
                                let relScore = health.reliability?.intValue ?? 0
                                let relParts: [String] = {
                                    var items = ["\(model.loc("provider_health_reliability")) \(relScore)% (\(successes)/\(total))"]
                                    if let median = health.medianStartMs {
                                        items.append("\(model.loc("provider_health_picture")) \(median.int64Value) ms")
                                    }
                                    return items
                                }()
                                Text(relParts.joined(separator: "  ·  "))
                                    .font(.caption.weight(.semibold))
                                Text([
                                    "\(model.loc("provider_health_stalls")) \(stalls)",
                                    "\(model.loc("provider_health_refusals")) \(denied)",
                                    "\(model.loc("provider_health_other")) \(other)",
                                ].joined(separator: "  ·  "))
                                    .font(.caption)
                                    .foregroundStyle(.secondary)

                                Text(model.loc("provider_health_latest"))
                                    .font(.caption.weight(.bold))
                                    .foregroundStyle(theme.accentText)

                                ForEach(Array(health.samples.suffix(5).reversed().enumerated()), id: \.offset) { _, sample in
                                    let sampleParts: [String] = {
                                        var items = [model.loc(outcomeKey(sample.outcome))]
                                        if let backend = sample.backend, !backend.isEmpty {
                                            items.append(backend)
                                        }
                                        if let firstPic = sample.firstPictureMs {
                                            items.append("\(firstPic.int64Value) ms")
                                        }
                                        if let bytes = sample.bytesRead {
                                            let b = bytes.int64Value
                                            items.append(b < 1024 ? "\(b) B" : "\(b / 1024) KiB")
                                        }
                                        return items
                                    }()
                                    Text(sampleParts.joined(separator: "  ·  "))
                                        .font(.caption)
                                        .foregroundStyle(.secondary)
                                }
                            } else {
                                Text(model.loc("provider_health_none"))
                                    .font(.caption)
                                    .foregroundStyle(.secondary)
                            }
                        }

                        Section {
                            if srcType == .m3uPlaylist || srcType == .xtream {
                                Button(model.loc("provider_health_run")) {
                                    model.checkProvider(sourceId: src.id)
                                }
                                .buttonStyle(.dialbirdPrimary)
                                .disabled(health?.check?.status == .checking || st.isMutationRestricted)
                            }

                            Button(model.loc(st.isSyncing ? "common_syncing" : "settings_refresh_epg_only_btn")) {
                                model.store.syncEpgOnlyNow()
                            }
                            .disabled(st.isSyncing || st.isMutationRestricted)

                            Button(model.loc(st.isSyncing ? "common_syncing" : "settings_sync_all")) {
                                model.store.syncAllSources()
                            }
                            .disabled(st.isSyncing || st.isMutationRestricted)

                            if !model.providerHealthBySource.isEmpty {
                                Button(model.loc("common_clear"), role: .destructive) {
                                    model.clearProviderHealth()
                                }
                                .disabled(st.isMutationRestricted)
                            }
                        }
                    }
                }
            }
            .navigationTitle(model.loc("provider_health_title"))
            .toolbar {
                ToolbarItem(placement: .confirmationAction) {
                    Button(model.loc("common_done")) { dismiss() }
                }
            }
            .onAppear {
                model.refreshGuideHealth()
            }
        }
    }
}


struct ChannelGroupingSheet: View {
    @Environment(AppModel.self) private var model
    @Environment(\.dialbirdTheme) private var theme
    @Environment(\.dismiss) private var dismiss

    @State private var channelQuery = ""
    @State private var peerQuery = ""
    @State private var cappedPeers: [(ChannelEntity, AppleChannelGroupingChoice)] = []
    @State private var selectedPrimaryId: String? = nil
    @State private var pendingChoice: AppleChannelGroupingChoice? = nil
    @State private var pendingResetChannelId: String? = nil
    @State private var filteredPrimaries: [ChannelEntity] = []

    private struct GroupingEligibilityKey: Equatable {
        let catalogRevision: Int64
        let channelCount: Int
        let sourceSignature: [String]
        let grouping: ChannelGrouping
        let query: String
    }

    private func providerDisplayName(sourceId: String, sourcesById: [String: String]) -> String {
        let name = sourcesById[sourceId]?.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
        return name.isEmpty ? model.loc("provider_health_fallback") : name
    }

    var body: some View {
        let _ = model.catalogSlice
        let st = model.currentState
        let restricted = st.isMutationRestricted
        let grouping = st.channelGrouping
        let eligibilityKey = GroupingEligibilityKey(
            catalogRevision: st.catalogRevision,
            channelCount: Int(st.enabledChannelCount),
            sourceSignature: st.sources.map { "\($0.id)|\($0.enabled)|\($0.sourceType)" },
            grouping: grouping,
            query: channelQuery.trimmingCharacters(in: .whitespacesAndNewlines)
        )
        let sourceNameById = Dictionary(
            st.sources.map { ($0.id, $0.name) },
            uniquingKeysWith: { first, _ in first }
        )
        let activePrimary = selectedPrimaryId.flatMap { pid in
            model.store.lookupEnabledChannelById(channelId: pid)
                ?? filteredPrimaries.first(where: { $0.channelId == pid })
        }

        NavigationStack {
            List {
                Section {
                    Text(model.loc("feed_group_help"))
                        .font(.caption)
                        .foregroundStyle(.secondary)
                    TextField(model.loc("guide_ctx_backup_search"), text: $channelQuery)
                }

                if let primary = activePrimary {
                    let isManaged = grouping.isManaged(id: primary.channelId)
                    let canManage = grouping.canBePrimary(id: primary.channelId)

                    Section(primary.title) {
                        if isManaged {
                            Text(model.loc(grouping.isSplit(id: primary.channelId) ? "feed_group_split_status" : "feed_group_merged_status"))
                                .font(.caption.weight(.semibold))
                                .foregroundStyle(theme.accentText)

                            if pendingResetChannelId == primary.channelId {
                                HStack(spacing: 10) {
                                    Button(model.loc("common_cancel")) {
                                        pendingResetChannelId = nil
                                    }
                                    .buttonStyle(.bordered)
                                    Button(model.loc("common_confirm"), role: .destructive) {
                                        guard !model.currentState.isMutationRestricted else { return }
                                        pendingResetChannelId = nil
                                        model.resetChannelGrouping(channelId: primary.channelId)
                                    }
                                    .buttonStyle(.borderedProminent)
                                    .disabled(restricted)
                                }
                            } else {
                                Button(model.loc("feed_group_reset"), role: .destructive) {
                                    pendingChoice = nil
                                    pendingResetChannelId = primary.channelId
                                }
                                .disabled(restricted)
                            }
                        }

                        if canManage {
                            TextField(model.loc("guide_ctx_backup_search"), text: $peerQuery)
                                .task(id: GroupingPeerRequest(primary, peerQuery, st)) {
                                    cappedPeers = []
                                    let matches = await GroupingPeerRequest.results(primary, peerQuery, st)
                                    if !Task.isCancelled { cappedPeers = matches }
                                }
                            if cappedPeers.isEmpty {
                                Text(model.loc("feed_group_empty"))
                                    .font(.caption)
                                    .foregroundStyle(.secondary)
                            } else {
                                ForEach(cappedPeers, id: \.0.channelId) { peer, choice in
                                    let peerLabel = "\(peer.title) · \(providerDisplayName(sourceId: peer.sourceId, sourcesById: sourceNameById))"
                                    let actionKey: String = {
                                        switch choice {
                                        case .split: return "feed_group_split"
                                        case .merge: return "feed_group_merge"
                                        }
                                    }()
                                    VStack(alignment: .leading, spacing: 6) {
                                        Button(model.loc(actionKey, peerLabel)) {
                                            pendingResetChannelId = nil
                                            pendingChoice = choice
                                        }
                                        .buttonStyle(.bordered)
                                        .disabled(restricted)

                                        if pendingChoice == choice {
                                            HStack(spacing: 10) {
                                                Button(model.loc("common_cancel")) {
                                                    pendingChoice = nil
                                                }
                                                .buttonStyle(.bordered)
                                                Button(model.loc("common_confirm")) {
                                                    guard !model.currentState.isMutationRestricted else { return }
                                                    pendingChoice = nil
                                                    model.applyChannelGroupingChoice(choice)
                                                }
                                                .buttonStyle(.dialbirdPrimary)
                                                .disabled(restricted)
                                            }
                                        }
                                    }
                                }
                            }
                        }

                        Button(model.loc("common_hide")) {
                            selectedPrimaryId = nil
                            peerQuery = ""
                            pendingChoice = nil
                            pendingResetChannelId = nil
                        }
                    }
                }

                Section(model.loc("nav_all_channels")) {
                    if filteredPrimaries.isEmpty {
                        Text(model.loc("feed_group_empty"))
                            .font(.caption)
                            .foregroundStyle(.secondary)
                    } else {
                        ForEach(filteredPrimaries, id: \.channelId) { ch in
                            let managed = grouping.isManaged(id: ch.channelId)
                            Button {
                                selectedPrimaryId = ch.channelId
                                peerQuery = ""
                                pendingChoice = nil
                                pendingResetChannelId = nil
                            } label: {
                                HStack {
                                    VStack(alignment: .leading, spacing: 2) {
                                        Text(ch.title)
                                            .font(.subheadline.weight(.semibold))
                                        Text("\(ch.bucket) · \(providerDisplayName(sourceId: ch.sourceId, sourcesById: sourceNameById))")
                                            .font(.caption)
                                            .foregroundStyle(.secondary)
                                    }
                                    Spacer()
                                    if managed {
                                        Text(model.loc(grouping.isSplit(id: ch.channelId) ? "feed_group_split_status" : "feed_group_merged_status"))
                                            .font(.caption2)
                                            .foregroundStyle(theme.accentText)
                                    }
                                    if selectedPrimaryId == ch.channelId {
                                        Image(systemName: "checkmark.circle.fill")
                                            .foregroundStyle(theme.accent)
                                    }
                                }
                            }
                        }
                    }
                }
            }
            .navigationTitle(model.loc("feed_group_manage"))
            .toolbar {
                ToolbarItem(placement: .confirmationAction) {
                    Button(model.loc("common_done")) { dismiss() }
                }
            }
            .task(id: eligibilityKey) {
                // A-PERF-2: Bounded Kotlin-side grouping search avoids bridging 40k allEnabledChannels to Swift.
                let snapshot = UncheckedSendable(value: model.currentState)
                let q = eligibilityKey.query
                let worker = Task.detached(priority: .userInitiated) {
                    UncheckedSendable(
                        value: AppleModelBuilders.shared.searchGroupingEligibleChannels(
                            state: snapshot.value,
                            query: q,
                            limit: 80
                        )
                    )
                }
                let result = await withTaskCancellationHandler {
                    await worker.value
                } onCancel: {
                    worker.cancel()
                }
                if !Task.isCancelled {
                    filteredPrimaries = result.value
                }
            }
        }
    }
}
