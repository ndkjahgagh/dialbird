import SwiftUI
import DialbirdCore

struct ParentalSheet: View {
    @Environment(AppModel.self) private var model
    @Environment(\.dismiss) private var dismiss
    @State private var pin = ""
    @State private var confirmation = ""
    @State private var errorMsg = ""
    @State private var filterText = ""
    @State private var showDisablePinConfirm = false
    @State private var cachedSearchRevision: Int64 = -1
    @State private var cachedSearchCount: Int = -1
    @State private var cachedSearchEntries: [(channel: ChannelEntity, lowerTitle: String, lowerBucket: String)] = []

    var body: some View {
        let st = model.uiState
        let p = st.parent
        NavigationStack {
            Form {
                if !p.enabled {
                    Section {
                        SecureField(model.loc("parental_pin_label"), text: $pin)
                            #if os(iOS)
                            .keyboardType(.numberPad)
                            #endif
                        if !errorMsg.isEmpty {
                            Text(errorMsg).foregroundStyle(.red)
                        }
                        SecureField(model.loc("parental_confirm_pin_label"), text: $confirmation)
                            #if os(iOS)
                            .keyboardType(.numberPad)
                            #endif
                        Button(model.loc("parental_set_pin")) {
                            guard !st.isKidsModeRestricted else { return }
                            guard pin == confirmation else {
                                errorMsg = model.loc("parental_pins_must_match")
                                return
                            }
                            submitPin(create: true)
                        }
                        .buttonStyle(.borderedProminent)
                        .disabled(st.isKidsModeRestricted)
                    }
                } else if p.restricted || st.isKidsModeRestricted {
                    Section {
                        SecureField(model.loc("parental_pin_label"), text: $pin)
                            #if os(iOS)
                            .keyboardType(.numberPad)
                            #endif
                        if !errorMsg.isEmpty {
                            Text(errorMsg).foregroundStyle(.red)
                        }
                        Button(model.loc("parental_unlock")) {
                            submitPin(create: false)
                        }
                        .buttonStyle(.borderedProminent)
                        .disabled(st.isKidsModeRestricted)
                    }
                } else {
                    Section {
                        Toggle(model.loc("parental_lock_sports_replays"), isOn: Binding(
                            get: { p.lockReplays },
                            set: { val in
                                model.store.changeParentRules(
                                    rules: ParentRules(
                                        enabled: p.enabled,
                                        unlocked: p.unlocked,
                                        channels: p.channels,
                                        groups: p.groups,
                                        lockReplays: val,
                                        blockAdult: p.blockAdult,
                                        maxRating: p.maxRating
                                    )
                                )
                            }
                        ))
                        // D-44: content limits enforced by ParentalGate while locked.
                        Toggle(model.loc("parental_block_adult_title"), isOn: Binding(
                            get: { p.blockAdult },
                            set: { val in
                                model.store.changeParentRules(
                                    rules: ParentRules(
                                        enabled: p.enabled,
                                        unlocked: p.unlocked,
                                        channels: p.channels,
                                        groups: p.groups,
                                        lockReplays: p.lockReplays,
                                        blockAdult: val,
                                        maxRating: p.maxRating
                                    )
                                )
                            }
                        ))
                        Text(model.loc("parental_block_adult_sub")).font(.caption).foregroundStyle(.secondary)
                        Picker(model.loc("parental_max_rating_title"), selection: Binding<String>(
                            get: { ParentalGate.shared.normalizeMaxRatingChoice(raw: p.maxRating) ?? "" },
                            set: { val in
                                model.store.changeParentRules(
                                    rules: ParentRules(
                                        enabled: p.enabled,
                                        unlocked: p.unlocked,
                                        channels: p.channels,
                                        groups: p.groups,
                                        lockReplays: p.lockReplays,
                                        blockAdult: p.blockAdult,
                                        maxRating: val.isEmpty ? nil : val
                                    )
                                )
                            }
                        )) {
                            Text(model.loc("parental_max_rating_off")).tag("")
                            Text("G / TV-G").tag("G")
                            Text("PG / TV-PG").tag("PG")
                            Text("PG-13 / TV-14").tag("PG-13")
                            Text("R / TV-MA").tag("R")
                        }
                        Text(model.loc("parental_max_rating_sub")).font(.caption).foregroundStyle(.secondary)
                        Button(model.loc("parental_lock_now")) {
                            model.store.lockParentalControls()
                            dismiss()
                        }
                        Button(model.loc("parental_turn_off_pin"), role: .destructive) {
                            showDisablePinConfirm = true
                        }
                    }

                    if !st.buckets.isEmpty {
                        Section(model.loc("apple_locked_groups")) {
                            ForEach(st.buckets, id: \.self) { group in
                                let locked = p.groups.contains(group)
                                Button {
                                    var next = p.groups
                                    if locked { next.remove(group) } else { next.insert(group) }
                                    model.store.changeParentRules(
                                        rules: ParentRules(
                                            enabled: p.enabled,
                                            unlocked: p.unlocked,
                                            channels: p.channels,
                                            groups: next,
                                            lockReplays: p.lockReplays,
                                            blockAdult: p.blockAdult,
                                            maxRating: p.maxRating
                                        )
                                    )
                                } label: {
                                    HStack {
                                        Text(group)
                                        Spacer()
                                        Text(locked ? model.loc("parental_locked_status") : model.loc("parental_allowed_item", group))
                                            .font(.caption)
                                            .foregroundStyle(locked ? .red : .secondary)
                                    }
                                }
                            }
                        }
                    }

                    if st.enabledChannelCount > 0 {
                        Section(model.loc("nav_all_channels")) {
                            TextField(model.loc("parental_filter_list"), text: $filterText)
                            let q = filterText.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
                            let list: [ChannelEntity] = q.isEmpty
                                ? Array(cachedSearchEntries.prefix(60).map(\.channel))
                                : Array(cachedSearchEntries.lazy.filter {
                                    $0.lowerTitle.contains(q) || $0.lowerBucket.contains(q)
                                }.prefix(60).map(\.channel))
                            ForEach(list, id: \.channelId) { ch in
                                let locked = p.channels.contains(ch.channelId)
                                Button {
                                    var next = p.channels
                                    if locked { next.remove(ch.channelId) } else { next.insert(ch.channelId) }
                                    model.store.changeParentRules(
                                        rules: ParentRules(
                                            enabled: p.enabled,
                                            unlocked: p.unlocked,
                                            channels: next,
                                            groups: p.groups,
                                            lockReplays: p.lockReplays,
                                            blockAdult: p.blockAdult,
                                            maxRating: p.maxRating
                                        )
                                    )
                                } label: {
                                    HStack {
                                        Text(ch.title)
                                        Spacer()
                                        if locked {
                                            Image(systemName: "lock.fill").foregroundStyle(.red)
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
            .navigationTitle(model.loc("parental_card_title"))
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button(model.loc("common_close")) { dismiss() }
                }
            }
            .alert(model.loc("parental_disable_pin_confirm_title"), isPresented: $showDisablePinConfirm) {
                Button(model.loc("parental_turn_off_pin"), role: .destructive) {
                    model.store.disableParentalControls()
                    dismiss()
                }
                Button(model.loc("common_cancel"), role: .cancel) {}
            } message: {
                Text(model.loc("parental_disable_pin_confirm_body"))
            }
            .onAppear {
                ensureSearchIndex(st)
            }
            .onChange(of: "\(st.catalogRevision)|\(st.enabledChannelCount)") { _, _ in
                ensureSearchIndex(model.uiState)
            }
        }
    }

    private func ensureSearchIndex(_ st: MainUiState) {
        let rev = st.catalogRevision
        let cnt = Int(st.enabledChannelCount)
        if cachedSearchRevision == rev && cachedSearchCount == cnt {
            return
        }
        cachedSearchEntries = st.allEnabledChannels.map { ($0, $0.title.lowercased(), $0.bucket.lowercased()) }
        cachedSearchRevision = rev
        cachedSearchCount = cnt
    }

    private func submitPin(create: Bool) {
        errorMsg = ""
        Task {
            do {
                if let err = try await model.store.submitParentPin(pin: pin, create: create), !err.isEmpty {
                    errorMsg = err
                } else {
                    pin = ""
                    confirmation = ""
                    dismiss()
                }
            } catch {
                errorMsg = error.localizedDescription
            }
        }
    }
}
