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
    @State private var matchingChannels: [ChannelEntity] = []

    var body: some View {
        let _ = model.settingsSlice
        let _ = model.catalogSlice.catalogRevision
        let st = model.currentState
        let p = st.parent
        let channelSearchTaskKey = "\(st.catalogRevision)|\(st.enabledChannelCount)|\(filterText)"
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
                            set: { model.store.changeParentRules(rules: p.updating(lockReplays: $0)) }
                        ))
                        // D-44: content limits enforced by ParentalGate while locked.
                        Toggle(model.loc("parental_block_adult_title"), isOn: Binding(
                            get: { p.blockAdult },
                            set: { model.store.changeParentRules(rules: p.updating(blockAdult: $0)) }
                        ))
                        Text(model.loc("parental_block_adult_sub")).font(.caption).foregroundStyle(.secondary)
                        Picker(model.loc("parental_max_rating_title"), selection: Binding<String>(
                            get: { ParentalGate.shared.normalizeMaxRatingChoice(raw: p.maxRating) ?? "" },
                            set: { val in
                                model.store.changeParentRules(rules: p.updating(maxRating: val.isEmpty ? nil : val))
                            }
                        )) {
                            Text(model.loc("parental_max_rating_off")).tag("")
                            Text("G / TV-G").tag("G")
                            Text("PG / TV-PG").tag("PG")
                            Text("PG-13 / TV-14").tag("PG-13")
                            Text("R / TV-MA").tag("R")
                        }
                        Text(model.loc("parental_max_rating_sub")).font(.caption).foregroundStyle(.secondary)

                        // A-PARITY-2: Idle auto re-lock & Biometric parental unlock.
                        Picker(model.loc("settings_parental_idle_relock_title"), selection: Binding<Int>(
                            get: { Int(st.parentalIdleRelockMinutes) },
                            set: { model.store.setParentalIdleRelockMinutes(minutes: Int32($0)) }
                        )) {
                            Text(model.loc("common_off")).tag(0)
                            ForEach([5, 15, 30, 60], id: \.self) { mins in
                                Text(model.loc("common_minutes_short", Int64(mins))).tag(mins)
                            }
                        }
                        #if !os(tvOS)
                        Toggle(model.loc("parental_biometric_toggle_title"), isOn: Binding(
                            get: { st.biometricParentalEnabled },
                            set: { model.store.setBiometricParentalEnabled(enabled: $0) }
                        ))
                        #endif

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
                                    model.store.changeParentRules(rules: p.updating(groups: next))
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
                            ForEach(matchingChannels, id: \.channelId) { ch in
                                let locked = p.channels.contains(ch.channelId)
                                Button {
                                    var next = p.channels
                                    if locked { next.remove(ch.channelId) } else { next.insert(ch.channelId) }
                                    model.store.changeParentRules(rules: p.updating(channels: next))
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
            .task(id: channelSearchTaskKey) {
                // A-PERF-2: Bounded Kotlin-side search avoids bridging 40k allEnabledChannels on sheet appear.
                let snapshot = UncheckedSendable(value: model.currentState)
                let q = filterText
                let worker = Task.detached(priority: .userInitiated) {
                    UncheckedSendable(
                        value: AppleModelBuilders.shared.searchAllEnabledChannels(
                            state: snapshot.value,
                            query: q,
                            limit: 60
                        )
                    )
                }
                let result = await withTaskCancellationHandler {
                    await worker.value
                } onCancel: {
                    worker.cancel()
                }
                if !Task.isCancelled {
                    matchingChannels = result.value
                }
            }
        }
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
