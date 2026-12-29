import SwiftUI
import DialbirdCore

/// A new draft is kept in memory until Save. Existing sources are fetched by ID.
struct SourceGroupRequest: Identifiable {
    let id = UUID()
    let source: PlaylistSourceEntity
    let draftSecrets: SourceSecrets?
    var filterExpression = ""
}

enum SourceGroupPhase {
    case loading, failed, empty, ready

    func allowsImportAll(isDraft: Bool, includedGroupsJson: String?) -> Bool {
        switch self {
        case .loading: return false
        case .ready: return true
        case .failed, .empty:
            // Corrupt filters also block imports. Only an existing source can recover here.
            return !isDraft && !SourceGroupFilter.shared.parseAllowedKeys(includedGroupsJson: includedGroupsJson).isEmpty
        }
    }
}

struct GroupChoice: Identifiable, Sendable {
    let id: String
    let name: String
    let count: Int32

    init(_ name: String, count: Int32 = -1) {
        id = SourceGroupFilter.shared.normalizeKey(rawGroup: name)
        self.name = name
        self.count = count
    }
}

struct GroupSelection {
    static let limit = Int(SourceGroupFilter.shared.MAX_ALLOWED_GROUPS)
    let unavailable: Set<String>
    private(set) var selected: Set<String>
    private(set) var importsAll = false

    init(saved: [GroupChoice] = [], available: Set<String> = []) {
        selected = Set(saved.map(\.id))
        unavailable = selected.subtracting(available)
    }

    var hasAvailableSelection: Bool {
        selected.count <= Self.limit && !selected.isSubset(of: unavailable)
    }

    func canSave(in phase: SourceGroupPhase, isDraft: Bool, includedGroupsJson: String?) -> Bool {
        if importsAll {
            return phase.allowsImportAll(isDraft: isDraft, includedGroupsJson: includedGroupsJson)
        }
        return phase == .ready && hasAvailableSelection
    }

    mutating func importAll() {
        selected.removeAll()
        importsAll = true
    }

    mutating func toggle(_ key: String) {
        if selected.remove(key) == nil {
            guard selected.count < Self.limit else { return }
            selected.insert(key)
        }
        // An empty list means "all" to the store. Never infer that intent from a deselection.
        importsAll = false
    }

    func canSelect(_ choices: [GroupChoice]) -> Bool {
        if selected.count + choices.count <= Self.limit { return true }
        if choices.count > Self.limit { return false }
        return selected.union(choices.lazy.map(\.id)).count <= Self.limit
    }

    mutating func select(_ choices: [GroupChoice]) {
        let eligible = selectable(in: choices)
        guard !eligible.isEmpty, canSelect(eligible) else { return }
        selected.formUnion(eligible.lazy.map(\.id))
        importsAll = false
    }

    func selectable(in choices: [GroupChoice]) -> [GroupChoice] {
        unavailable.isEmpty ? choices : choices.filter { !unavailable.contains($0.id) }
    }

    mutating func deselect(_ choices: [GroupChoice]) {
        selected.subtract(choices.lazy.map(\.id))
        importsAll = false
    }
}

struct SourceGroupPicker: View {
    @Environment(AppModel.self) private var model
    @Environment(\.dismiss) private var dismiss
    let request: SourceGroupRequest
    let onSave: ([String]) -> Void

    @State private var phase = SourceGroupPhase.loading
    @State private var attempt = UUID()
    @State private var choices: [GroupChoice] = []
    @State private var selection = GroupSelection()
    @State private var query = ""
    @State private var filteredQuery = ""
    @State private var filtered: [GroupChoice] = []
    @State private var saving = false

    var body: some View {
        NavigationStack {
            List {
                switch phase {
                case .loading:
                    ProgressView(model.loc("source_groups_loading"))
                case .failed, .empty:
                    Text(model.loc(phase == .failed ? "source_groups_load_failed" : "source_groups_empty"))
                    if phase.allowsImportAll(
                        isDraft: request.draftSecrets != nil, includedGroupsJson: request.source.includedGroupsJson
                    ) {
                        importAllButton
                        if selection.importsAll { Text(model.loc("source_groups_dialog_all_subtitle")) }
                    }
                    Button(model.loc("common_retry")) {
                        selection = GroupSelection()
                        phase = .loading
                        attempt = UUID()
                    }
                case .ready:
                    groupList
                }
            }
            .task(id: "\(attempt)|\(choices.count)|\(query)") {
                let text = query.trimmingCharacters(in: .whitespacesAndNewlines)
                guard !text.isEmpty else {
                    filteredQuery = ""
                    filtered = []
                    return
                }
                do { try await Task.sleep(nanoseconds: 150_000_000) } catch { return }
                let snapshot = choices
                let worker = Task.detached(priority: .userInitiated) {
                    snapshot.filter { !Task.isCancelled && $0.name.localizedCaseInsensitiveContains(text) }
                }
                let rows = await withTaskCancellationHandler { await worker.value } onCancel: { worker.cancel() }
                guard !Task.isCancelled else { return }
                filtered = rows
                filteredQuery = text
            }
            .navigationTitle(model.loc("source_groups_dialog_title", request.source.name))
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button(model.loc("common_cancel")) { dismiss() }
                }
                ToolbarItem(placement: .confirmationAction) {
                    Button(model.loc("source_groups_save_sync")) {
                        guard canSave else { return }
                        let names = choices.compactMap { selection.selected.contains($0.id) ? $0.name : nil }
                        guard selection.importsAll || names.count == selection.selected.count else { return }
                        saving = true
                        onSave(names)
                        dismiss()
                    }
                    .disabled(!canSave)
                }
            }
        }
        .task(id: attempt) { await load(attempt) }
    }

    private var canSave: Bool {
        !saving && !model.shellSlice.isMutationRestricted && selection.canSave(
            in: phase, isDraft: request.draftSecrets != nil, includedGroupsJson: request.source.includedGroupsJson
        )
    }

    private var importAllButton: some View {
        Button {
            selection.importAll()
        } label: {
            HStack {
                Text(model.loc("source_groups_import_all"))
                Spacer()
                if selection.importsAll { Image(systemName: "checkmark") }
            }
        }
        .disabled(saving || model.shellSlice.isMutationRestricted)
    }

    @ViewBuilder
    private var groupList: some View {
        let search = query.trimmingCharacters(in: .whitespacesAndNewlines)
        let filtering = !search.isEmpty && search != filteredQuery
        let visible = search.isEmpty ? choices : (filtering ? [] : filtered)
        let eligible = selection.selectable(in: visible)
        let fits = selection.canSelect(eligible)
        Section {
            if selection.importsAll {
                Text(model.loc("source_groups_dialog_all_subtitle"))
            } else if selection.hasAvailableSelection {
                Text(model.pluralLoc("source_groups_dialog_filtered_subtitle_plural", count: selection.selected.count))
            } else {
                Text(model.loc("source_groups_choose_hint"))
            }
            Text(model.loc("source_groups_true_state_hint"))
                .font(.caption)
                .foregroundStyle(.secondary)
            TextField(model.loc("source_groups_search_label"), text: $query)
                .autocorrectionDisabled()
            importAllButton
            Button(model.loc("source_groups_select_visible")) { selection.select(visible) }
                .disabled(eligible.isEmpty || !fits)
            Button(model.loc("source_groups_deselect_visible")) { selection.deselect(visible) }
                .disabled(!visible.contains { selection.selected.contains($0.id) })
            if !fits || selection.selected.count == GroupSelection.limit {
                Text("\(selection.selected.count) / \(model.loc("source_groups_badge_active", Int64(GroupSelection.limit)))")
                    .foregroundStyle(.secondary)
            }
        }
        Section {
            if filtering { ProgressView() } else if visible.isEmpty { Text(model.loc("common_none")) }
            ForEach(visible) { choice in
                let chosen = selection.selected.contains(choice.id)
                Button {
                    selection.toggle(choice.id)
                } label: {
                    HStack {
                        if selection.unavailable.contains(choice.id) {
                            Text(model.loc("source_groups_unavailable", choice.name))
                                .foregroundStyle(.secondary)
                        } else {
                            Text(choice.count < 0 ? choice.name : "\(choice.name) (\(choice.count))")
                        }
                        Spacer()
                        if chosen { Image(systemName: "checkmark") }
                    }
                }
                .disabled(!chosen && selection.selected.count >= GroupSelection.limit)
            }
        }
    }

    @MainActor
    private func load(_ token: UUID) async {
        guard !model.shellSlice.isMutationRestricted else {
            dismiss()
            return
        }
        do {
            let groups: [SourceGroupSummary]
            if let secrets = request.draftSecrets {
                groups = try await model.store.fetchDraftSourceGroups(source: request.source, secrets: secrets)
            } else {
                groups = try await model.store.fetchSourceAvailableGroups(sourceId: request.source.id)
            }
            guard !Task.isCancelled, token == attempt else { return }
            guard !groups.isEmpty else {
                phase = .empty
                return
            }

            var seen = Set<String>()
            let rows = groups.compactMap { group -> GroupChoice? in
                let choice = GroupChoice(group.groupName, count: group.channelCount)
                return seen.insert(choice.id).inserted ? choice : nil
            }
            let filter = SourceGroupFilter.shared
            let json = request.source.includedGroupsJson
            let saved: [GroupChoice] = filter.isCorruptFilter(includedGroupsJson: json) ? [] :
                filter.parseDisplayGroups(includedGroupsJson: json).map { GroupChoice($0) }
            let initial = GroupSelection(saved: saved, available: seen)
            // A provider may temporarily stop listing a saved group. Keep it selected and removable.
            filteredQuery = ""
            choices = saved.filter { initial.unavailable.contains($0.id) } + rows
            selection = initial
            phase = .ready
        } catch {
            guard !Task.isCancelled, token == attempt else { return }
            phase = .failed
        }
    }
}
