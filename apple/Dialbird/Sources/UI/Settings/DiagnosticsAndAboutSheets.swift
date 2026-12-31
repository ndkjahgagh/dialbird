import SwiftUI
import DialbirdCore

extension SettingsView {
    @ViewBuilder
    func diagnosticsCard(_ st: MainUiState) -> some View {
        let speed = st.speedTest
        let diag = st.channelDiagnostics30s
        // A-PERF-2: Resolve diagnostics channel ID inside Kotlin without bridging 40k visibleChannels.
        let hasVisibleChannels = st.visibleChannelCount > 0
        let activeChId = hasVisibleChannels
            ? AppleModelBuilders.shared.resolveDiagnosticsChannelId(
                store: model.store,
                state: st,
                selectedId: selectedDiagChannelId
            )
            : ""

        settingsCard(model.loc("settings_diagnostics_title")) {
            let enabledSources = st.sources.filter { $0.enabled }
            if !enabledSources.isEmpty {
                let failingCount = enabledSources.filter { src in
                    let g = st.guideHealthBySource[src.id]
                    let gErr = g?.lastGuideError.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
                    let pErr = src.lastSyncError.trimmingCharacters(in: .whitespacesAndNewlines)
                    return !pErr.isEmpty || !gErr.isEmpty
                }.count
                let guideSummary: String = {
                    if failingCount > 0 {
                        return "\(model.loc("provider_health_sync_error")) · \(model.loc("provider_health_programs")) \(st.guideHealth.totalGuideProgramsKept)"
                    }
                    return "\(enabledSources.count) · \(model.loc("provider_health_programs")) \(st.guideHealth.totalGuideProgramsKept)"
                }()

                actionRow(
                    title: model.loc("provider_health_title"),
                    subtitle: guideSummary,
                    button: model.loc("common_options")
                ) { activeSheet = .providerHealth }

                let depth = model.settingsSlice.guideDepthMetrics
                if depth.hasAnyMetrics {
                    Text(model.loc(
                        "guide_health_depth_summary",
                        Int64(depth.onNowCount),
                        Int64(depth.hasImmediateNextCount),
                        Int64(depth.continuous24hCount)
                    ))
                    .font(DialbirdTheme.font(11))
                    .foregroundStyle(theme.textMuted)
                }
                let logos = model.settingsSlice.logoDiagnostics
                if logos.totalVisibleChannels > 0 {
                    Text(model.loc(
                        "guide_health_logos_summary",
                        Int64(logos.missingLogoUrlCount),
                        Int64(logos.logoLoadFailureCount),
                        Int64(logos.totalVisibleChannels)
                    ))
                    .font(DialbirdTheme.font(11))
                    .foregroundStyle(logos.logoLoadFailureCount > 0 ? theme.warning : theme.textMuted)
                }

                HStack(spacing: 10) {
                    Button(model.loc(st.isSyncing ? "common_syncing" : "settings_refresh_epg_only_btn")) {
                        model.store.syncEpgOnlyNow()
                    }
                    .buttonStyle(.bordered)
                    .disabled(st.isSyncing)

                    Button(model.loc(st.isSyncing ? "common_syncing" : "settings_sync_all")) {
                        model.store.syncAllSources()
                    }
                    .buttonStyle(.bordered)
                    .disabled(st.isSyncing)
                }

                Divider().overlay(theme.cardDivider)
            }

            VStack(alignment: .leading, spacing: 8) {
                HStack {
                    Text(model.loc("settings_speed_test_title"))
                        .font(DialbirdTheme.font(14, weight: .semibold))
                        .foregroundStyle(theme.textPrimary)
                    Spacer()
                    if speed.isRunning {
                        Button(model.loc("common_cancel")) {
                            model.store.cancelNetworkSpeedTest()
                        }
                        .buttonStyle(.bordered)
                    } else {
                        Button(model.loc("settings_speed_test_run")) {
                            _ = model.store.runNetworkSpeedTest(targetUrl: nil, targetLabel: nil)
                        }
                        .buttonStyle(.dialbirdPrimary)
                        .tint(theme.accent)
                    }
                }

                if speed.isRunning {
                    HStack(spacing: 8) {
                        ProgressView()
                        Text(model.loc("settings_speed_test_running"))
                            .font(DialbirdTheme.font(12))
                            .foregroundStyle(theme.textMuted)
                    }
                }
                if let err = speed.error, !err.isEmpty {
                    Text(err)
                        .font(DialbirdTheme.font(12))
                        .foregroundStyle(theme.error)
                }
                if let last = speed.lastResult {
                    Text("\(String(format: "%.1f", last.downloadMbps)) Mbps · \(last.latencyMs) ms · \(last.protocol) · \(last.targetLabel)")
                        .font(DialbirdTheme.font(13, weight: .bold))
                        .foregroundStyle(theme.liveGreen)
                }
                if !speed.history.isEmpty {
                    HStack {
                        Text(model.loc("apple_diagnostics_runs", Int64(speed.history.count)))
                            .font(DialbirdTheme.font(11))
                            .foregroundStyle(theme.textSubtle)
                        Spacer()
                        Button(model.loc("settings_speed_test_clear")) {
                            model.store.clearSpeedTestHistory()
                        }
                        .buttonStyle(.bordered)
                    }
                }
            }

            if hasVisibleChannels {
                Divider().overlay(theme.cardDivider)

                VStack(alignment: .leading, spacing: 8) {
                    Text(model.loc("settings_diagnostics_30s_title"))
                        .font(DialbirdTheme.font(14, weight: .semibold))
                        .foregroundStyle(theme.textPrimary)

                    HStack(spacing: 10) {
                        ChannelSearchButton(
                            allowEmpty: false,
                            selectedId: Binding(
                                get: { activeChId },
                                set: { selectedDiagChannelId = $0 }
                            ),
                            searchProvider: { q in
                                let snapshot = UncheckedSendable(value: model.currentState)
                                let limit = Int32(AppleChannelSearch.defaultLimit)
                                let work = Task.detached(priority: .userInitiated) {
                                    UncheckedSendable(value: AppleModelBuilders.shared.searchVisibleChannels(
                                        state: snapshot.value, query: q, limit: limit
                                    ))
                                }
                                let rows = await withTaskCancellationHandler { await work.value } onCancel: { work.cancel() }
                                return Task.isCancelled ? [] : rows.value
                            },
                            titleResolver: { id in
                                model.store.visibleChannel(channelId: id, state: model.currentState)?.title
                            }
                        )

                        Spacer()

                        if diag.isRunning {
                            Button(model.loc("common_cancel")) {
                                model.store.cancelChannelDiagnostics30s()
                            }
                            .buttonStyle(.bordered)
                        } else {
                            Button(model.loc("settings_diagnostics_30s_run")) {
                                if !activeChId.isEmpty {
                                    _ = model.store.runChannelDiagnostics30s(
                                        channelId: activeChId,
                                        durationSec: 30,
                                        sampleIntervalMs: 1000
                                    )
                                }
                            }
                            .buttonStyle(.dialbirdPrimary)
                            .tint(theme.accent)
                            .disabled(activeChId.isEmpty)
                        }
                    }

                    if diag.isRunning {
                        TimelineView(.periodic(from: .now, by: 1)) { _ in
                            let progress = ApplePlaybackState.shared.diagnostics(store: model.store)
                            VStack(alignment: .leading, spacing: 4) {
                                ProgressView(value: Double(progress.elapsedSec), total: Double(max(1, progress.totalDurationSec)))
                                    .tint(theme.accent)
                                Text(model.loc("settings_diagnostics_30s_progress", Int64(progress.elapsedSec), Int64(progress.totalDurationSec)))
                                    .font(DialbirdTheme.font(12))
                                    .foregroundStyle(theme.textMuted)
                            }
                        }
                    } else if let report = diag.report {
                        VStack(alignment: .leading, spacing: 4) {
                            HStack {
                                Text(model.loc("settings_diagnostics_30s_score", Int64(report.bufferStabilityScore)))
                                    .font(DialbirdTheme.font(13, weight: .bold))
                                    .foregroundStyle(report.bufferStabilityScore >= 80 ? theme.liveGreen : theme.warning)
                                Spacer()
                                Button(model.loc("common_dismiss")) {
                                    model.store.dismissChannelDiagnostics30s()
                                }
                                .buttonStyle(.bordered)
                            }
                            Text(model.loc(
                                "apple_diagnostics_stats", report.channelTitle,
                                Int64(report.avgBitrateKbps), String(format: "%.1f", report.avgFps),
                                Int64(report.avgBufferedMs), Int64(report.minBufferedMs), Int64(report.totalRebuffers)
                            ))
                                .font(DialbirdTheme.font(11))
                                .foregroundStyle(theme.textMuted)
                        }
                    } else if let err = diag.error, !err.isEmpty {
                        Text(err)
                            .font(DialbirdTheme.font(12))
                            .foregroundStyle(theme.error)
                    }
                }
            }
        }
    }
}

#if os(tvOS)
private struct LicenseReadingBlock<Content: View>: View {
    @Environment(\.isFocused) private var isFocused
    @Environment(\.dialbirdTheme) private var theme
    @ViewBuilder let content: () -> Content

    var body: some View {
        content()
            .padding(8)
            .overlay(RoundedRectangle(cornerRadius: 8).strokeBorder(isFocused ? theme.focusRing : .clear, lineWidth: 3))
            .accessibilityAddTraits(.isStaticText)
    }
}
#endif

struct LicensesSheet: View {
    @Environment(AppModel.self) private var model
    @Environment(\.dismiss) private var dismiss

    struct BundledLicenseChunk: Identifiable, Equatable, Sendable {
        let id: String
        let text: String
    }

    struct BundledLicenseEntry: Identifiable, Equatable, Sendable {
        let id: String
        let file: String
        let chunks: [BundledLicenseChunk]
    }

    private struct NoticeInventory: Decodable {
        let notices: [String]
    }

    @State private var entries: [BundledLicenseEntry] = []
    @State private var didLoadEntries = false

    nonisolated static func resolvedLicenseFileNames(inventoryJson: String) -> [String] {
        let introductoryFiles = ["THIRD-PARTY-NOTICES.txt", "NATIVE-SOURCE-OFFER.txt"]
        let notices = (try? JSONDecoder().decode(NoticeInventory.self, from: Data(inventoryJson.utf8)))?.notices
        let fallback = [
            "Apache-2.0.txt",
            "LGPL-2.1.txt",
            "LGPL-3.0.txt",
            "LGPL-3.0-GPL-reference.txt",
            "OFL-IBM-Plex-Sans.txt"
        ]
        var seen = Set(introductoryFiles)
        var ordered = introductoryFiles
        for name in (notices ?? fallback) where seen.insert(name).inserted {
            ordered.append(name)
        }
        return ordered
    }

    nonisolated static func chunkLicenseText(
        _ rawText: String,
        maxLinesPerChunk: Int = 18,
        maxCharsPerChunk: Int = 1400
    ) -> [String] {
        let normalized = rawText.replacingOccurrences(of: "\r\n", with: "\n")
            .trimmingCharacters(in: .newlines)
        guard !normalized.isEmpty else { return [] }

        let lines = normalized.components(separatedBy: "\n")
        let lineLimit = max(1, maxLinesPerChunk)
        let charLimit = max(80, maxCharsPerChunk)

        var chunks: [String] = []
        var currentLines: [String] = []
        var currentChars = 0

        func flushCurrent() {
            while currentLines.first?.trimmingCharacters(in: .whitespaces).isEmpty == true {
                let removed = currentLines.removeFirst()
                currentChars = max(0, currentChars - removed.count - 1)
            }
            while currentLines.last?.trimmingCharacters(in: .whitespaces).isEmpty == true {
                let removed = currentLines.removeLast()
                currentChars = max(0, currentChars - removed.count - 1)
            }
            if !currentLines.isEmpty {
                chunks.append(currentLines.joined(separator: "\n"))
            }
            currentLines.removeAll(keepingCapacity: true)
            currentChars = 0
        }

        for line in lines {
            let isBlank = line.trimmingCharacters(in: .whitespaces).isEmpty
            if isBlank && currentLines.count >= max(1, lineLimit / 2) {
                flushCurrent()
                continue
            }
            if !currentLines.isEmpty &&
                (currentLines.count >= lineLimit || currentChars + line.count + 1 > charLimit) {
                flushCurrent()
            }
            if line.count > charLimit {
                var idx = line.startIndex
                while idx < line.endIndex {
                    let end = line.index(idx, offsetBy: charLimit, limitedBy: line.endIndex) ?? line.endIndex
                    chunks.append(String(line[idx..<end]))
                    idx = end
                }
            } else if !(isBlank && currentLines.isEmpty) {
                currentLines.append(line)
                currentChars += line.count + 1
            }
        }
        flushCurrent()
        return chunks
    }

    nonisolated static func loadBundledLicenseEntries() -> [BundledLicenseEntry] {
        loadBundledLicenseEntries { assetName in
            AppleLanBridge.shared.readAssetText(assetName: assetName)
        }
    }

    nonisolated static func loadBundledLicenseEntries(readAsset: (String) -> String) -> [BundledLicenseEntry] {
        let inventory = readAsset("Licenses/APPLE-NATIVE-INVENTORY.json")
        let files = resolvedLicenseFileNames(inventoryJson: inventory)
        return files.compactMap { file in
            let body = readAsset("Licenses/\(file)")
            let textChunks = chunkLicenseText(body)
            guard !textChunks.isEmpty else { return nil }
            let chunks = textChunks.enumerated().map { idx, chunk in
                BundledLicenseChunk(id: "\(file)#\(idx)", text: chunk)
            }
            return BundledLicenseEntry(id: file, file: file, chunks: chunks)
        }
    }

    var body: some View {
        NavigationStack {
            ScrollView {
                LazyVStack(alignment: .leading, spacing: 14) {
                    #if os(tvOS)
                    LicenseReadingBlock {
                        Text(model.loc("settings_licenses_intro"))
                            .font(.subheadline)
                            .foregroundStyle(.secondary)
                            .multilineTextAlignment(.leading)
                            .frame(maxWidth: .infinity, alignment: .leading)
                    }
                    .focusable()
                    #else
                    Text(model.loc("settings_licenses_intro"))
                        .font(.subheadline)
                        .foregroundStyle(.secondary)
                    #endif

                    ForEach(entries) { entry in
                        #if os(tvOS)
                        LicenseReadingBlock {
                            Text(entry.file)
                                .font(.headline)
                                .frame(maxWidth: .infinity, alignment: .leading)
                        }
                        .focusable()
                        #else
                        Text(entry.file)
                            .font(.headline)
                        #endif

                        ForEach(entry.chunks) { chunk in
                            #if os(tvOS)
                            LicenseReadingBlock {
                                Text(chunk.text)
                                    .font(.caption2.monospaced())
                                    .multilineTextAlignment(.leading)
                                    .frame(maxWidth: .infinity, alignment: .leading)
                            }
                            .focusable()
                            #else
                            Text(chunk.text)
                                .font(.caption2.monospaced())
                                .frame(maxWidth: .infinity, alignment: .leading)
                            #endif
                        }
                        Divider()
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
            .task {
                guard !didLoadEntries else { return }
                let loaded = await Task.detached(priority: .userInitiated) {
                    LicensesSheet.loadBundledLicenseEntries()
                }.value
                entries = loaded
                didLoadEntries = true
            }
        }
    }
}
