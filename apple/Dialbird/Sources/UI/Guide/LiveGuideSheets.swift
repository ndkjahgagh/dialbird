import SwiftUI
import DialbirdCore

/// Auxiliary Live Guide sheets (Keypad, Saved Searches, Groups with reorder, Hidden Channels) split from `LiveGuideView` (`A-MOD-1`, `A-PARITY-2`).
extension LiveGuideView {
    @ViewBuilder
    func keypadJumpSheet(_ st: MainUiState) -> some View {
        NavigationStack {
            ScrollView {
                VStack(spacing: 16) {
                    Text(keypadDigits.isEmpty ? "—" : keypadDigits)
                        .font(DialbirdTheme.font(34, weight: .bold).monospacedDigit())
                        .foregroundStyle(theme.textPrimary)
                        .frame(maxWidth: .infinity)
                        .padding(.vertical, 14)
                        .background(RoundedRectangle(cornerRadius: 12).fill(theme.card))

                    let rows: [[String]] = [
                        ["1", "2", "3"],
                        ["4", "5", "6"],
                        ["7", "8", "9"],
                        ["C", "0", "⌫"]
                    ]
                    ForEach(rows, id: \.self) { row in
                        HStack(spacing: 12) {
                            ForEach(row, id: \.self) { key in
                                Button {
                                    switch key {
                                    case "C":
                                        keypadDigits = ""
                                    case "⌫":
                                        if !keypadDigits.isEmpty { keypadDigits.removeLast() }
                                    default:
                                        if keypadDigits.count < 6 { keypadDigits.append(key) }
                                    }
                                } label: {
                                    Text(key)
                                        .font(DialbirdTheme.font(20, weight: .bold))
                                        .frame(maxWidth: .infinity, minHeight: 48)
                                        .background(RoundedRectangle(cornerRadius: 10).fill(theme.pillIdle))
                                        .foregroundStyle(theme.textPrimary)
                                }
                                .buttonStyle(.dialbirdFocus(cornerRadius: 10))
                                .accessibilityLabel(key == "C" ? model.loc("common_clear") :
                                                    key == "⌫" ? model.loc("common_delete") : key)
                            }
                        }
                    }

                    Button(model.loc("guide_keypad_tune")) {
                        let entry = keypadDigits
                        showKeypadSheet = false
                        _ = model.store.jumpToChannelNumber(numberStr: entry)
                    }
                    .buttonStyle(.dialbirdPrimary)
                    .tint(theme.accent)
                    .disabled(keypadDigits.isEmpty)
                }
                .padding(20)
            }
            .navigationTitle(model.loc("guide_keypad_title"))
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button(model.loc("common_close")) { showKeypadSheet = false }
                }
            }
        }
    }

    @ViewBuilder
    func savedGuideSearchSheet(_ st: MainUiState, currentTerm: String) -> some View {
        SavedGuideSearchSheetView(
            initialTerm: currentTerm,
            selected: activeSavedSearch,
            onRun: { chosen in
                activeSavedSearch = chosen
                pendingQuery = chosen.query == model.currentState.directorySearchQuery ? nil : chosen.query
                queryRevision &+= 1
                programSearchSnapshot = nil
                model.store.setDirectorySearchQuery(q: chosen.query)
                showSavedSearchesSheet = false
            },
            onRemoved: {
                activeSavedSearch = nil
                queryRevision &+= 1
                programSearchSnapshot = nil
                showSavedSearchesSheet = false
            },
            onDismiss: {
                showSavedSearchesSheet = false
            }
        )
    }

    @ViewBuilder
    func providerHealthSheet(_ st: MainUiState) -> some View {
        ProviderHealthSheet()
    }
}

struct SavedGuideSearchSheetView: View {
    @Environment(AppModel.self) private var model
    @Environment(\.dialbirdTheme) private var theme

    let initialTerm: String
    let selected: SavedGuideSearch?
    let onRun: (SavedGuideSearch) -> Void
    let onRemoved: () -> Void
    let onDismiss: () -> Void

    @State private var name: String = ""
    @State private var query: String = ""
    @State private var category: String = ""
    @State private var time: GuideSearchTime = .any
    @State private var excludeRecorded: Bool = false
    @State private var failed = false
    @State private var didInit = false

    var body: some View {
        let entries = model.savedGuideSearches()
        let trimmedName = name.trimmingCharacters(in: .whitespacesAndNewlines)
        let trimmedQuery = query.trimmingCharacters(in: .whitespacesAndNewlines)
        let replacing = entries.first { $0.name.caseInsensitiveCompare(trimmedName) == .orderedSame }
        let maxCount = Int(SavedGuideSearches.Companion.shared.MAX_COUNT)
        let isFull = entries.count >= maxCount && replacing == nil
        let isValid = !trimmedName.isEmpty && !trimmedQuery.isEmpty && trimmedName.count <= 40 && trimmedQuery.count <= 100 && category.count <= 40

        NavigationStack {
            Form {
                if !entries.isEmpty {
                    Section(model.loc("guide_saved_searches")) {
                        DialbirdShelf {
                            HStack(spacing: 8) {
                                ForEach(entries, id: \.name) { entry in
                                    Button {
                                        if model.canUseSavedGuideSearches {
                                            onRun(entry)
                                        }
                                    } label: {
                                        DialbirdPill(title: entry.name, isSelected: selected == entry, icon: "magnifyingglass")
                                    }
                                    .buttonStyle(.dialbirdPillFocus)
                                }
                            }
                            .padding(.vertical, 4)
                        }
                    }
                }

                Section {
                    TextField(model.loc("guide_search_name"), text: Binding(
                        get: { name },
                        set: { name = String($0.prefix(40)) }
                    ))
                    .dialbirdTextFieldStyle()

                    TextField(model.loc("guide_search_input_label"), text: Binding(
                        get: { query },
                        set: { query = String($0.prefix(100)) }
                    ))
                    .dialbirdTextFieldStyle()

                    TextField(model.loc("guide_search_category"), text: Binding(
                        get: { category },
                        set: { category = String($0.prefix(40)) }
                    ))
                    .dialbirdTextFieldStyle()

                    DialbirdShelf {
                        HStack(spacing: 8) {
                            ForEach([GuideSearchTime.any, .weeknights, .weekends], id: \.self) { slot in
                                Button {
                                    time = slot
                                } label: {
                                    DialbirdPill(title: timeLabel(slot), isSelected: time == slot)
                                }
                                .buttonStyle(.dialbirdPillFocus)
                            }
                        }
                        .padding(.vertical, 2)
                    }

                    Toggle(model.loc("guide_search_skip_dvr"), isOn: $excludeRecorded)
                }

                Section {
                    let infoKey: String = {
                        if failed { return "guide_search_error" }
                        if isFull { return "guide_search_full" }
                        return "guide_search_info"
                    }()
                    Text(model.loc(infoKey))
                        .font(DialbirdTheme.font(12))
                        .foregroundStyle(failed ? theme.error : .secondary)

                    Button(model.loc(replacing != nil ? "guide_search_update" : "common_save")) {
                        let ok = model.saveGuideSearch(
                            name: trimmedName,
                            query: trimmedQuery,
                            category: category.trimmingCharacters(in: .whitespacesAndNewlines),
                            time: time,
                            excludeRecorded: excludeRecorded
                        )
                        if ok {
                            let refreshed = model.savedGuideSearches()
                            if let saved = refreshed.first(where: { $0.name.caseInsensitiveCompare(trimmedName) == .orderedSame }) ?? refreshed.first {
                                onRun(saved)
                            } else {
                                onDismiss()
                            }
                        } else {
                            failed = true
                        }
                    }
                    .buttonStyle(.dialbirdPrimary)
                    .tint(theme.accent)
                    .disabled(!isValid || isFull)

                    if let replacing, replacing == selected {
                        Button(model.loc("common_delete"), role: .destructive) {
                            if model.removeGuideSearch(replacing) {
                                onRemoved()
                            } else {
                                failed = true
                            }
                        }
                    }
                }
            }
            .navigationTitle(model.loc("guide_saved_searches"))
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button(model.loc("common_close")) { onDismiss() }
                }
            }
            .onAppear {
                guard !didInit else { return }
                didInit = true
                if let selected {
                    name = selected.name
                    query = selected.query
                    category = selected.category
                    time = selected.time
                    excludeRecorded = selected.excludeRecorded
                } else {
                    query = String(initialTerm.prefix(100))
                }
            }
        }
    }

    private func timeLabel(_ slot: GuideSearchTime) -> String {
        switch slot {
        case .weeknights: return model.loc("guide_search_weeknights")
        case .weekends: return model.loc("guide_search_weekends")
        default: return model.loc("guide_search_any_time")
        }
    }
}

struct AppleGroupsSheet: View {
    private struct GroupRow: Identifiable {
        let name: String
        let folded: String
        let count: Int
        var id: String { name }
    }

    @Environment(AppModel.self) private var model
    @Environment(\.dialbirdTheme) private var theme
    @Environment(\.dismiss) private var dismiss

    @State private var searchQuery = ""
    @State private var undoSnapshot: [String: GroupPrefEntity]?
    @State private var cachedRows: [GroupRow] = []
    @State private var isLoading = true

    var body: some View {
        let _ = model.catalogSlice
        let st = model.currentState
        let q = searchQuery.trimmingCharacters(in: .whitespacesAndNewlines)
        let filteredRows = q.isEmpty ? cachedRows : cachedRows.filter { $0.name.localizedCaseInsensitiveContains(q) }
        let filteredNames = filteredRows.map(\.name)
        let foldedHidden = Set(st.hiddenGroups.map { CatalogSortPolicy.shared.foldGroupKey(raw: $0) })
        let maxPrefs = Int(ConfigBackupCodec.shared.MAX_GROUP_PREFS)
        let overLimit = Int(AppleGuideRows.shared.groupPrefCount(state: st)) > maxPrefs || (cachedRows.count > maxPrefs && st.hiddenGroups.count > maxPrefs)
        let cacheKey = "\(st.catalogRevision)|\(st.enabledChannelCount)"

        NavigationStack {
            List {
                Section {
                    TextField(model.loc("browse_groups_search_placeholder"), text: $searchQuery)
                        .dialbirdTextFieldStyle()
                    HStack(spacing: 8) {
                        Button(model.loc("browse_groups_all_on")) {
                            undoSnapshot = st.groupPrefs
                            model.store.setGroupsHidden(groupKeys: Set(filteredNames), hidden: false)
                        }
                        .buttonStyle(.bordered)
                        .disabled(filteredNames.isEmpty || st.isMutationRestricted)

                        Button(model.loc("browse_groups_all_off")) {
                            undoSnapshot = st.groupPrefs
                            model.store.setGroupsHidden(groupKeys: Set(filteredNames), hidden: true)
                        }
                        .buttonStyle(.bordered)
                        .disabled(filteredNames.isEmpty || st.isMutationRestricted)

                        Button(model.loc("common_undo")) {
                            if let snap = undoSnapshot {
                                undoSnapshot = nil
                                model.store.restoreGroupPrefsSnapshot(snapshot: snap)
                            }
                        }
                        .buttonStyle(.dialbirdPrimary)
                        .tint(theme.accent)
                        .disabled(undoSnapshot == nil || st.isMutationRestricted)
                    }
                    if overLimit {
                        Text(model.loc("browse_groups_limit_warning", Int64(maxPrefs)))
                            .font(.caption)
                            .foregroundStyle(theme.error)
                    }
                }
                Section {
                    if isLoading && cachedRows.isEmpty {
                        ProgressView().frame(maxWidth: .infinity)
                    } else {
                        ForEach(filteredRows) { row in
                            let isHidden = foldedHidden.contains(row.folded)
                            HStack(spacing: 8) {
                                Toggle(isOn: Binding(
                                    get: { !isHidden },
                                    set: { _ in
                                        undoSnapshot = st.groupPrefs
                                        model.store.toggleGroupHidden(groupKey: row.name)
                                    }
                                )) {
                                    HStack {
                                        Text(row.name)
                                        Spacer()
                                        Text("\(row.count)")
                                            .foregroundStyle(.secondary)
                                    }
                                }
                                .disabled(st.isMutationRestricted)

                            if !st.isMutationRestricted, !isHidden, let order = st.buckets.firstIndex(of: row.name) {
                                    Button {
                                        model.store.moveGroupOrder(groupKey: row.name, delta: -1)
                                    } label: {
                                        Image(systemName: "arrow.up")
                                            .font(.system(size: 12, weight: .semibold))
                                    }
                                    .buttonStyle(.bordered)
                                .disabled(order == 0)
                                    .accessibilityLabel(model.loc("a11y_move_up", row.name))

                                    Button {
                                        model.store.moveGroupOrder(groupKey: row.name, delta: 1)
                                    } label: {
                                        Image(systemName: "arrow.down")
                                            .font(.system(size: 12, weight: .semibold))
                                    }
                                    .buttonStyle(.bordered)
                                .disabled(order + 1 >= st.buckets.count)
                                    .accessibilityLabel(model.loc("a11y_move_down", row.name))
                                }
                            }
                        }
                    }
                }
            }
            .navigationTitle(model.loc("browse_channel_groups"))
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button(model.loc("common_done")) { dismiss() }
                }
            }
            .task(id: cacheKey) {
                let snapshotBox = UncheckedSendable(value: st)
                let worker = Task.detached(priority: .userInitiated) { () -> [GroupRow] in
                    let groups = AppleGuideRows.shared.groups(state: snapshotBox.value) {
                        KotlinBoolean(bool: Task.isCancelled)
                    }
                    guard !Task.isCancelled else { return [] }
                    return groups.map {
                        GroupRow(name: $0.name, folded: $0.folded, count: Int($0.channelCount))
                    }
                }
                let rows = await withTaskCancellationHandler {
                    await worker.value
                } onCancel: {
                    worker.cancel()
                }
                guard !Task.isCancelled else { return }
                cachedRows = rows
                isLoading = false
            }
        }
    }
}

struct AppleHiddenChannelsSheet: View {
    private struct HiddenRow: Identifiable {
        let channelId: String
        let title: String
        let bucket: String
        var id: String { channelId }
    }

    @Environment(AppModel.self) private var model
    @Environment(\.dialbirdTheme) private var theme
    @Environment(\.dismiss) private var dismiss

    @State private var hiddenRows: [HiddenRow] = []
    @State private var isLoading = true
    @State private var restoring = false
    @State private var restoreFailed = false

    var body: some View {
        let _ = model.catalogSlice
        let st = model.currentState
        let cacheKey = "\(st.catalogRevision)|\(st.enabledChannelCount)"

        NavigationStack {
            List {
                if !hiddenRows.isEmpty {
                    Section {
                        Button(model.loc("guide_show_all_channels")) {
                            guard !model.currentState.isMutationRestricted, !restoring else { return }
                            let owner = st.activeProfile.id
                            let requested = hiddenRows.map(\.channelId)
                            restoring = true
                            restoreFailed = false
                            Task {
                                defer { restoring = false }
                                let restored = (try? await model.store.showHiddenChannels(
                                    profileId: owner, channelIds: requested
                                )) ?? []
                                guard model.currentState.activeProfile.id == owner else { return }
                                let completed = Set(restored)
                                hiddenRows.removeAll { completed.contains($0.channelId) }
                                restoreFailed = !hiddenRows.isEmpty
                            }
                        }
                        .disabled(st.isMutationRestricted || restoring)
                        if restoreFailed {
                            Text(model.loc("apple_unhide_error", fallback: "Some channels could not be restored.")).foregroundStyle(theme.error)
                        }
                    }
                }
                Section {
                    if isLoading && hiddenRows.isEmpty {
                        ProgressView().frame(maxWidth: .infinity)
                    } else if hiddenRows.isEmpty {
                        Text(model.loc("guide_no_channels_title"))
                            .foregroundStyle(.secondary)
                    } else {
                        ForEach(hiddenRows) { row in
                            HStack(spacing: 12) {
                                VStack(alignment: .leading, spacing: 2) {
                                    Text(row.title)
                                        .foregroundStyle(theme.textPrimary)
                                    if !row.bucket.isEmpty {
                                        Text(row.bucket)
                                            .font(.caption)
                                            .foregroundStyle(.secondary)
                                    }
                                }
                                Spacer()
                                Button(model.loc("common_show")) {
                                    guard !model.currentState.isMutationRestricted else { return }
                                    model.store.setChannelHidden(channelId: row.channelId, hidden: false, title: row.title)
                                    hiddenRows.removeAll { $0.channelId == row.channelId }
                                }
                                .buttonStyle(.bordered)
                            .disabled(st.isMutationRestricted || restoring)
                            }
                        }
                    }
                }
            }
            .navigationTitle(model.loc("guide_show_all_channels"))
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button(model.loc("common_done")) { dismiss() }
                }
            }
            .task(id: cacheKey) {
                let snapshotBox = UncheckedSendable(value: st)
                let worker = Task.detached(priority: .userInitiated) { () -> [HiddenRow] in
                    let hidden = AppleGuideRows.shared.hidden(state: snapshotBox.value) {
                        KotlinBoolean(bool: Task.isCancelled)
                    }
                    guard !Task.isCancelled else { return [] }
                    let found = hidden.map {
                        HiddenRow(channelId: $0.channelId, title: $0.title, bucket: $0.bucket)
                    }
                    return found.sorted { $0.title.localizedCaseInsensitiveCompare($1.title) == .orderedAscending }
                }
                let rows = await withTaskCancellationHandler {
                    await worker.value
                } onCancel: {
                    worker.cancel()
                }
                guard !Task.isCancelled else { return }
                hiddenRows = rows
                isLoading = false
            }
        }
    }
}
