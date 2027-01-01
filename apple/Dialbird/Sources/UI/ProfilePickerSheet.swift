import SwiftUI
import DialbirdCore

struct ProfilePickerSheet: View {
    static func orderedGroups(buckets: [String], custom: [String], selected: Set<String>) -> [String] {
        var seen = Set<String>()
        var result: [String] = []
        for groups in [buckets, custom, selected.sorted()] {
            for group in groups where seen.insert(group).inserted { result.append(group) }
        }
        return result
    }

    static func canEditKidsMode(editingProfileId: String?) -> Bool {
        editingProfileId != UserProfileEntity.companion.DEFAULT_ID
    }

    @Environment(AppModel.self) private var model
    @Environment(\.dialbirdTheme) private var theme
    @Environment(\.dismiss) private var dismiss

    @Environment(\.scenePhase) private var scenePhase
    var initialManageMode: Bool = false

    @State private var manageMode: Bool = false
    @State private var pendingPinProfile: UserProfileEntity?
    @State private var switchPinInput: String = ""
    @State private var switchPinError: String = ""
    /// Step-1 (parent/admin) PIN captured while a two-step Kids exit asks for the target profile's PIN.
    @State private var capturedKidsExitPin: String?
    @State private var pendingConfirmDeleteProfile: UserProfileEntity?
    @State private var pendingDeleteProfile: UserProfileEntity?
    @State private var deleteAuthPinInput: String = ""
    @State private var deleteAuthPinError: String = ""
    @State private var editorAuthPinInput: String = ""

    @State private var unlockKidsPinInput: String = ""
    @State private var unlockKidsPinError: String = ""

    @State private var editingProfileId: String?
    @State private var nameInput: String = ""
    @State private var avatarColor: String = "#38BDF8"
    @State private var isKidsProfile: Bool = false
    @State private var profilePinInput: String = ""
    @State private var clearPin: Bool = false
    @State private var selectedGroups: Set<String> = []
    @State private var groupsModified: Bool = false
    @State private var selectedCountries: Set<String> = []
    @State private var initialCountryFilterConfig: CountryFilterConfig? = nil
    @State private var countriesModified: Bool = false
    @State private var editorError: String = ""
    @State private var isSaving: Bool = false

    private let avatarPalette: [String] = [
        "#38BDF8", "#F472B6", "#34D399", "#FBBF24", "#A78BFA", "#FB7185"
    ]

    var body: some View {
        let _ = model.profilePickerRevision
        let st = model.currentState
        NavigationStack {
            Group {
                if let target = pendingPinProfile {
                    pinChallengeView(target: target, state: st)
                } else if let target = pendingDeleteProfile {
                    deleteAuthView(target: target)
                } else if manageMode {
                    manageProfilesView(st)
                } else {
                    whosWatchingView(st)
                }
            }
            .navigationTitle(manageMode ? model.loc("profile_manage_title") : model.loc("profile_picker_title"))
            .toolbar {
                // A PIN-protected profile restored at launch must be re-verified: no Close until a profile is picked.
                if !st.isProfileSelectionRequired {
                    ToolbarItem(placement: .cancellationAction) {
                        Button(model.loc("common_close")) {
                            model.dismissProfilePicker()
                            dismiss()
                        }
                    }
                }
                if pendingPinProfile == nil && pendingDeleteProfile == nil && !st.isProfileSelectionRequired && !st.parent.restricted {
                    ToolbarItem(placement: .confirmationAction) {
                        Button(manageMode ? model.loc("common_done") : model.loc("profile_manage_btn")) {
                            withAnimation {
                                manageMode.toggle()
                                if !manageMode {
                                    resetEditor()
                                }
                            }
                        }
                    }
                }
            }
            .onAppear {
                manageMode = initialManageMode && !st.isProfileSelectionRequired && !st.parent.restricted
            }
            .alert(
                model.loc("profiles_delete_confirm_title"),
                isPresented: Binding(
                    get: { pendingConfirmDeleteProfile != nil },
                    set: { if !$0 { pendingConfirmDeleteProfile = nil } }
                ),
                presenting: pendingConfirmDeleteProfile
            ) { profile in
                Button(model.loc("common_delete"), role: .destructive) {
                    pendingConfirmDeleteProfile = nil
                    if editingProfileId == profile.id {
                        resetEditor()
                    }
                    let needsPin = ProfileController.Companion.shared.manageAuthPinRequired(
                        state: st,
                        existing: profile,
                        changesPin: false,
                        turnsOffKids: false,
                        deleting: true
                    )
                    if needsPin {
                        deleteAuthPinInput = ""
                        deleteAuthPinError = ""
                        pendingDeleteProfile = profile
                    } else {
                        Task {
                            _ = await model.deleteProfile(profileId: profile.id)
                        }
                    }
                }
                Button(model.loc("common_cancel"), role: .cancel) {
                    pendingConfirmDeleteProfile = nil
                }
            } message: { profile in
                Text(model.loc("profiles_delete_confirm_body", profile.name))
            }
        }
        .interactiveDismissDisabled(st.isProfileSelectionRequired)
        .onChange(of: st.parent.restricted || st.isMutationRestricted) { _, locked in
            guard locked else { return }
            if manageMode {
                resetEditor()
                manageMode = false
            }
            pendingDeleteProfile = nil
            pendingConfirmDeleteProfile = nil
            deleteAuthPinInput = ""
            deleteAuthPinError = ""
        }
        .onChange(of: scenePhase) { _, phase in
            guard phase == .background else { return }
            switchPinInput = ""
            editorAuthPinInput = ""
            unlockKidsPinInput = ""
            deleteAuthPinInput = ""
            profilePinInput = ""
            capturedKidsExitPin = nil
        }
        #if os(tvOS)
        .onExitCommand {
            guard !isSaving else { return }
            if pendingPinProfile != nil {
                pendingPinProfile = nil
                switchPinInput = ""
                switchPinError = ""
                capturedKidsExitPin = nil
            } else if pendingDeleteProfile != nil {
                pendingDeleteProfile = nil
                deleteAuthPinInput = ""
                deleteAuthPinError = ""
            } else if manageMode {
                resetEditor()
                manageMode = false
            } else if !st.isProfileSelectionRequired {
                model.dismissProfilePicker()
                dismiss()
            }
        }
        #endif
    }

    // MARK: - Who's Watching Grid

    @ViewBuilder
    private func whosWatchingView(_ st: MainUiState) -> some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 20) {
                Text(model.loc("profile_picker_subtitle"))
                    .font(DialbirdTheme.font(14))
                    .foregroundStyle(theme.textMuted)

                LazyVGrid(columns: [GridItem(.adaptive(minimum: 150), spacing: 14)], spacing: 14) {
                    ForEach(st.profiles, id: \.id) { profile in
                        let isActive = profile.id == st.activeProfile.id
                        Button {
                            handleProfileTap(profile, state: st)
                        } label: {
                            DialbirdSurfaceCard(isSelected: isActive, padding: 16) {
                                VStack(spacing: 10) {
                                    profileAvatar(profile, size: 58)
                                    Text(profile.name)
                                        .font(DialbirdTheme.font(15, weight: .bold))
                                        .foregroundStyle(theme.textPrimary)
                                        .lineLimit(1)

                                    HStack(spacing: 6) {
                                        if profile.isKidsProfile {
                                            Text(model.loc("profile_kids_badge"))
                                                .font(DialbirdTheme.font(10, weight: .bold))
                                                .padding(.horizontal, 7)
                                                .padding(.vertical, 2)
                                                .background(Capsule().fill(theme.accent.opacity(0.2)))
                                                .foregroundStyle(theme.accentText)
                                        }
                                        if !profile.pinHash.isEmpty {
                                            Image(systemName: "lock.fill")
                                                .font(.system(size: 11))
                                                .foregroundStyle(theme.textMuted)
                                        }
                                    }
                                }
                                .frame(maxWidth: .infinity)
                            }
                        }
                        .buttonStyle(.dialbirdFocus(cornerRadius: 14))
                    }
                }
            }
            .padding(20)
        }
    }

    // MARK: - PIN Challenge for Switching Profiles

    @ViewBuilder
    private func pinChallengeView(target: UserProfileEntity, state st: MainUiState) -> some View {
        let steps = ProfileController.Companion.shared.profileSwitchPinSteps(state: st, target: target)
        // Step 1 asks for the parent/admin PIN; step 2 (only when both are needed) for the target's own PIN.
        let askingKidsExitPin = steps.kidsExitPin && capturedKidsExitPin == nil
        Form {
            Section {
                HStack(spacing: 12) {
                    profileAvatar(target, size: 44)
                    VStack(alignment: .leading, spacing: 2) {
                        Text(target.name)
                            .font(DialbirdTheme.font(16, weight: .bold))
                        Text(askingKidsExitPin ? model.loc("profile_kids_exit_pin_hint") : model.loc("profile_enter_pin_hint"))
                            .font(DialbirdTheme.font(12))
                            .foregroundStyle(.secondary)
                    }
                }

                SecureField(model.loc("parental_pin_label"), text: $switchPinInput)
                    #if os(iOS)
                    .keyboardType(.numberPad)
                    #endif
                if !switchPinError.isEmpty {
                    Text(switchPinError)
                        .font(DialbirdTheme.font(12))
                        .foregroundStyle(theme.error)
                }

                HStack(spacing: 12) {
                    Button(model.loc("common_continue")) {
                        if askingKidsExitPin && steps.targetPin {
                            // D-19: check step 1 on its own (no switch) so a wrong parent PIN is reported here and
                            // a later step-2 failure is known to be the target PIN.
                            let enteredKidsExitPin = switchPinInput
                            Task {
                                if await model.verifyKidsExitPin(pinInput: enteredKidsExitPin) {
                                    capturedKidsExitPin = enteredKidsExitPin
                                    switchPinInput = ""
                                    switchPinError = ""
                                } else {
                                    switchPinInput = ""
                                    switchPinError = model.loc("profile_pin_invalid")
                                }
                            }
                            return
                        }
                        let kidsExitPin: String? = steps.kidsExitPin ? (capturedKidsExitPin ?? switchPinInput) : nil
                        let targetPin: String? = steps.targetPin ? switchPinInput : nil
                        Task {
                            let ok = await model.switchProfile(
                                profileId: target.id,
                                pinInput: kidsExitPin,
                                targetPinInput: targetPin
                            )
                            if ok {
                                switchPinInput = ""
                                switchPinError = ""
                                capturedKidsExitPin = nil
                                pendingPinProfile = nil
                                dismiss()
                            } else {
                                // Step 1 was already verified: stay on the target-PIN step with the error shown.
                                switchPinInput = ""
                                switchPinError = model.loc("profile_pin_invalid")
                            }
                        }
                    }
                    .buttonStyle(.dialbirdPrimary)

                    Button(model.loc("common_cancel")) {
                        pendingPinProfile = nil
                        switchPinInput = ""
                        switchPinError = ""
                        capturedKidsExitPin = nil
                    }
                    .buttonStyle(.bordered)
                }
            }
        }
    }

    // MARK: - Manage Profiles & Kids Mode Setup

    @ViewBuilder
    private func manageProfilesView(_ st: MainUiState) -> some View {
        if st.isKidsModeRestricted {
            Form {
                Section(model.loc("profile_kids_locked_title")) {
                    Text(model.loc("profile_kids_unlock_settings_hint"))
                        .font(DialbirdTheme.font(13))
                        .foregroundStyle(.secondary)
                    SecureField(model.loc("parental_pin_label"), text: $unlockKidsPinInput)
                    #if os(iOS)
                    .keyboardType(.numberPad)
                    #endif
                    if !unlockKidsPinError.isEmpty {
                        Text(unlockKidsPinError)
                            .font(DialbirdTheme.font(12))
                            .foregroundStyle(theme.error)
                    }
                    Button(model.loc("parental_unlock")) {
                        Task {
                            let ok = await model.unlockKidsSettings(pinInput: unlockKidsPinInput)
                            if ok {
                                unlockKidsPinInput = ""
                                unlockKidsPinError = ""
                            } else {
                                unlockKidsPinError = model.loc("profile_pin_invalid")
                            }
                        }
                    }
                    .buttonStyle(.dialbirdPrimary)
                }
            }
        } else {
            Form {
                Section(model.loc("profile_list_header")) {
                    ForEach(st.profiles, id: \.id) { profile in
                        HStack(spacing: 12) {
                            profileAvatar(profile, size: 36)
                            VStack(alignment: .leading, spacing: 2) {
                                HStack(spacing: 6) {
                                    Text(profile.name)
                                        .font(DialbirdTheme.font(15, weight: .semibold))
                                    if profile.isKidsProfile {
                                        Text(model.loc("profile_kids_badge"))
                                            .font(DialbirdTheme.font(10, weight: .bold))
                                            .foregroundStyle(theme.accentText)
                                    }
                                }
                                if profile.id == st.activeProfile.id {
                                    Text(model.loc("profile_active_badge"))
                                        .font(DialbirdTheme.font(11))
                                        .foregroundStyle(.secondary)
                                }
                            }
                            Spacer()
                            Button(model.loc("common_edit")) {
                                beginEditing(profile)
                            }
                            .buttonStyle(.bordered)

                            if profile.id != UserProfileEntity.companion.DEFAULT_ID && profile.id != st.activeProfile.id {
                                Button(model.loc("common_delete"), role: .destructive) {
                                    pendingConfirmDeleteProfile = profile
                                }
                                .buttonStyle(.bordered)
                            }
                        }
                    }
                }

                Section(editingProfileId == nil ? model.loc("profile_create_title") : model.loc("profile_edit_title")) {
                    TextField(model.loc("profile_name_placeholder"), text: $nameInput)
                        .dialbirdTextFieldStyle()

                    DialbirdShelf {
                        HStack(spacing: 10) {
                            ForEach(avatarPalette, id: \.self) { hex in
                                Button {
                                    avatarColor = hex
                                } label: {
                                    Circle()
                                        .fill(DialbirdTheme.color(hex: hex))
                                        .frame(width: 28, height: 28)
                                        .overlay(
                                            Circle()
                                                .strokeBorder(DialbirdTheme.usesDarkForeground(hex: hex) ? Color.black : Color.white,
                                                              lineWidth: avatarColor.uppercased() == hex ? 3 : 0)
                                        )
                                }
                                .buttonStyle(.dialbirdFocus(cornerRadius: 999, focusedScale: 1.12))
                                .accessibilityLabel(model.loc("profiles_avatar_color_label") + " " + UIColor(DialbirdTheme.color(hex: hex)).accessibilityName)
                                .accessibilityAddTraits(avatarColor.uppercased() == hex ? .isSelected : [])
                            }
                        }
                    }

                    let isDefaultAdmin = !Self.canEditKidsMode(editingProfileId: editingProfileId)
                    Toggle(model.loc("profile_kids_mode_toggle"), isOn: $isKidsProfile)
                        .disabled(isDefaultAdmin)
                    if isDefaultAdmin {
                        Text(model.loc("profile_kids_admin_hint"))
                            .font(DialbirdTheme.font(13))
                            .foregroundStyle(.secondary)
                    }

                    SecureField(model.loc("profile_pin_optional_placeholder"), text: $profilePinInput)
                    #if os(iOS)
                    .keyboardType(.numberPad)
                    #endif
                    .onChange(of: profilePinInput) { _, newPin in
                        if !newPin.isEmpty { clearPin = false }
                    }
                if editingProfileId != nil {
                    Toggle(model.loc("profile_clear_pin_toggle"), isOn: $clearPin)
                        .disabled(!profilePinInput.isEmpty)
                    }
                    if editorNeedsAuthPin(st) {
                        Text(model.loc("profile_auth_pin_hint"))
                            .font(DialbirdTheme.font(12))
                            .foregroundStyle(.secondary)
                        SecureField(model.loc("parental_pin_label"), text: $editorAuthPinInput)
                    #if os(iOS)
                    .keyboardType(.numberPad)
                    #endif
                    }

                    let groups = isKidsProfile ? Self.orderedGroups(
                        buckets: st.buckets, custom: st.availableCustomGroups, selected: selectedGroups
                    ) : []
                    if !groups.isEmpty {
                        Text(model.loc("profile_allowed_groups_label"))
                            .font(DialbirdTheme.font(13, weight: .semibold))
                        DialbirdShelf {
                            HStack(spacing: 8) {
                                ForEach(groups, id: \.self) { grp in
                                    let chosen = selectedGroups.contains(grp)
                                    Button {
                                        if chosen { selectedGroups.remove(grp) } else { selectedGroups.insert(grp) }
                                        groupsModified = true
                                    } label: {
                                        DialbirdPill(title: grp, isSelected: chosen)
                                    }
                                    .buttonStyle(.dialbirdPillFocus)
                                }
                            }
                        }
                    }

                    if isKidsProfile {
                        Text(model.loc("profile_allowed_countries_label"))
                            .font(DialbirdTheme.font(13, weight: .semibold))
                        DialbirdShelf {
                            HStack(spacing: 8) {
                                ForEach(CountryChannelFilter.shared.POPULAR_COUNTRIES, id: \.code) { preset in
                                    let chosen = selectedCountries.contains(preset.code)
                                    Button {
                                        if chosen { selectedCountries.remove(preset.code) } else { selectedCountries.insert(preset.code) }
                                        countriesModified = true
                                    } label: {
                                        DialbirdPill(title: model.activeLocale.localizedString(forRegionCode: preset.code) ?? preset.code, isSelected: chosen)
                                    }
                                    .buttonStyle(.dialbirdPillFocus)
                                }
                            }
                        }
                    }

                    if !editorError.isEmpty {
                        Text(editorError)
                            .font(DialbirdTheme.font(12))
                            .foregroundStyle(theme.error)
                    }

                    HStack(spacing: 12) {
                        Button(model.loc("common_save")) {
                            saveProfile()
                        }
                        .buttonStyle(.dialbirdPrimary)
                        .disabled(isSaving)

                        if editingProfileId != nil {
                            Button(model.loc("common_cancel")) {
                                resetEditor()
                            }
                            .buttonStyle(.bordered)
                        }
                    }
                }
            }
        }
    }

    @ViewBuilder
    private func profileAvatar(_ profile: UserProfileEntity, size: CGFloat) -> some View {
        let initial = String(profile.name.trimmingCharacters(in: .whitespacesAndNewlines).prefix(1)).uppercased()
        ZStack {
            Circle()
                .fill(DialbirdTheme.color(hex: profile.avatarColor))
            Text(initial.isEmpty ? "D" : initial)
                .font(DialbirdTheme.font(size * 0.42, weight: .bold))
                .foregroundStyle(DialbirdTheme.usesDarkForeground(hex: profile.avatarColor) ? Color.black : Color.white)
        }
        .frame(width: size, height: size)
    }

    private func handleProfileTap(_ profile: UserProfileEntity, state st: MainUiState) {
        if profile.id == st.activeProfile.id && !st.isProfileSelectionRequired {
            model.dismissProfilePicker()
            dismiss()
            return
        }
        let steps = ProfileController.Companion.shared.profileSwitchPinSteps(state: st, target: profile)
        if steps.requiresAnyPin {
            switchPinInput = ""
            switchPinError = ""
            capturedKidsExitPin = nil
            pendingPinProfile = profile
            return
        }
        Task {
            let ok = await model.switchProfile(profileId: profile.id, pinInput: nil)
            if ok {
                dismiss()
            } else {
                switchPinError = model.loc("profile_pin_invalid")
                pendingPinProfile = profile
            }
        }
    }

    /// Whether saving the current editor draft needs the target's current PIN or the parent/admin PIN.
    private func editorNeedsAuthPin(_ st: MainUiState) -> Bool {
        guard let editId = editingProfileId,
              let existing = st.profiles.first(where: { $0.id == editId }) else {
            return false
        }
        let newPin = profilePinInput.trimmingCharacters(in: .whitespacesAndNewlines)
        // Clearing or growing a Kids profile's allowed groups / country filter needs the parent or admin PIN.
        let groupsJson = draftGroupsJson()
        let countriesJson = draftCountriesJson()
        let clearsGroups = !isKidsProfile || (groupsModified && groupsJson == nil)
        let clearsCountries = !isKidsProfile || (countriesModified && countriesJson == nil)
        let widensKidsScope = ProfileController.Companion.shared.widensKidsScope(
            existing: existing,
            allowedGroupsJson: isKidsProfile && groupsModified ? groupsJson : nil,
            countryFilterJson: isKidsProfile && countriesModified ? countriesJson : nil,
            clearAllowedGroups: clearsGroups,
            clearCountryFilter: clearsCountries
        )
        return ProfileController.Companion.shared.manageAuthPinRequired(
            state: st,
            existing: existing,
            changesPin: !newPin.isEmpty || clearPin,
            turnsOffKids: !isKidsProfile,
            widensKidsScope: widensKidsScope,
            deleting: false
        )
    }

    /// Allowed-groups JSON the editor draft would save (nil = no group restriction).
    private func draftGroupsJson() -> String? {
        guard isKidsProfile else { return nil }
        return selectedGroups.isEmpty ? nil : Self.encodeStringArrayJson(Array(selectedGroups).sorted())
    }

    /// Country-filter JSON the editor draft would save (nil = no country filter).
    private func draftCountriesJson() -> String? {
        guard isKidsProfile, !selectedCountries.isEmpty else { return nil }
        return ProfileController.Companion.shared.encodeCountryFilter(
            filter: CountryFilterConfig(
                allowedCountries: selectedCountries,
                includeUntagged: initialCountryFilterConfig?.includeUntagged ?? false,
                mode: initialCountryFilterConfig?.mode ?? .includeOnly
            )
        )
    }

    // MARK: - PIN confirmation for deleting a protected profile

    @ViewBuilder
    private func deleteAuthView(target: UserProfileEntity) -> some View {
        Form {
            Section {
                HStack(spacing: 12) {
                    profileAvatar(target, size: 44)
                    VStack(alignment: .leading, spacing: 2) {
                        Text(target.name)
                            .font(DialbirdTheme.font(16, weight: .bold))
                        Text(model.loc("profile_auth_pin_hint"))
                            .font(DialbirdTheme.font(12))
                            .foregroundStyle(.secondary)
                    }
                }

                SecureField(model.loc("parental_pin_label"), text: $deleteAuthPinInput)
                    #if os(iOS)
                    .keyboardType(.numberPad)
                    #endif
                if !deleteAuthPinError.isEmpty {
                    Text(deleteAuthPinError)
                        .font(DialbirdTheme.font(12))
                        .foregroundStyle(theme.error)
                }

                HStack(spacing: 12) {
                    Button(model.loc("common_delete"), role: .destructive) {
                        Task {
                            let ok = await model.deleteProfile(profileId: target.id, authPin: deleteAuthPinInput)
                            deleteAuthPinInput = ""
                            if ok {
                                deleteAuthPinError = ""
                                pendingDeleteProfile = nil
                            } else {
                                deleteAuthPinError = model.loc("profile_pin_invalid")
                            }
                        }
                    }
                    .buttonStyle(.dialbirdPrimary)

                    Button(model.loc("common_cancel")) {
                        pendingDeleteProfile = nil
                        deleteAuthPinInput = ""
                        deleteAuthPinError = ""
                    }
                    .buttonStyle(.bordered)
                }
            }
        }
    }

    private func beginEditing(_ profile: UserProfileEntity) {
        editingProfileId = profile.id
        nameInput = profile.name
        avatarColor = profile.avatarColor
        isKidsProfile = profile.isKidsProfile
        profilePinInput = ""
        clearPin = false
        editorAuthPinInput = ""
        selectedGroups = Set(ProfileController.Companion.shared.parseAllowedGroups(rawJson: profile.allowedGroupsJson))
        groupsModified = false
        let parsedCountry = ProfileController.Companion.shared.parseCountryFilter(rawJson: profile.countryFilterJson)
        initialCountryFilterConfig = parsedCountry
        selectedCountries = Set(parsedCountry?.allowedCountries ?? [])
        countriesModified = false
        editorError = ""
    }

    private func resetEditor() {
        editingProfileId = nil
        nameInput = ""
        avatarColor = "#38BDF8"
        isKidsProfile = false
        profilePinInput = ""
        clearPin = false
        editorAuthPinInput = ""
        selectedGroups = []
        groupsModified = false
        selectedCountries = []
        initialCountryFilterConfig = nil
        countriesModified = false
        editorError = ""
    }

    private func saveProfile() {
        let cleanName = nameInput.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !cleanName.isEmpty else {
            editorError = model.loc("profile_name_required")
            return
        }
        let cleanPin = profilePinInput.trimmingCharacters(in: .whitespacesAndNewlines)
        if !cleanPin.isEmpty && (cleanPin.count < 4 || cleanPin.count > 8 || !cleanPin.allSatisfy(\.isNumber)) {
            editorError = model.loc("profile_pin_format_error")
            return
        }

        let groupsJson: String? = draftGroupsJson()
        let countriesJson: String? = draftCountriesJson()

        isSaving = true
        editorError = ""
        Task {
            do {
                if let editId = editingProfileId {
                    let clearsGroups = !isKidsProfile || (groupsModified && groupsJson == nil)
                    let clearsCountries = !isKidsProfile || (countriesModified && countriesJson == nil)
                    _ = try await model.updateProfile(
                        profileId: editId,
                        name: cleanName,
                        avatarColor: avatarColor,
                        isKidsProfile: isKidsProfile,
                        allowedGroupsJson: isKidsProfile && groupsModified ? groupsJson : nil,
                        countryFilterJson: isKidsProfile && countriesModified ? countriesJson : nil,
                        pin: cleanPin.isEmpty ? nil : cleanPin,
                        clearPin: clearPin && cleanPin.isEmpty,
                        clearAllowedGroups: clearsGroups,
                        clearCountryFilter: clearsCountries,
                        authPin: editorAuthPinInput.isEmpty ? nil : editorAuthPinInput
                    )
                } else {
                    _ = try await model.createProfile(
                        name: cleanName,
                        avatarColor: avatarColor,
                        isKidsProfile: isKidsProfile,
                        allowedGroupsJson: groupsJson,
                        countryFilterJson: countriesJson,
                        pin: cleanPin.isEmpty ? nil : cleanPin
                    )
                }
                resetEditor()
            } catch {
                editorError = error.localizedDescription
            }
            isSaving = false
        }
    }

    private static func encodeStringArrayJson(_ values: [String]) -> String? {
        guard let data = try? JSONSerialization.data(withJSONObject: values, options: []),
              let str = String(data: data, encoding: .utf8) else {
            return nil
        }
        return str
    }
}
