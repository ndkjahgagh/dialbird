import SwiftUI
import DialbirdCore

struct ProfilePickerSheet: View {
    @Environment(AppModel.self) private var model
    @Environment(\.dialbirdTheme) private var theme
    @Environment(\.dismiss) private var dismiss

    var initialManageMode: Bool = false

    @State private var manageMode: Bool = false
    @State private var pendingPinProfile: UserProfileEntity?
    @State private var switchPinInput: String = ""
    @State private var switchPinError: String = ""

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
        let st = model.uiState
        NavigationStack {
            Group {
                if let target = pendingPinProfile {
                    pinChallengeView(target: target, state: st)
                } else if manageMode {
                    manageProfilesView(st)
                } else {
                    whosWatchingView(st)
                }
            }
            .navigationTitle(manageMode ? model.loc("profile_manage_title") : model.loc("profile_picker_title"))
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button(model.loc("common_close")) {
                        model.dismissProfilePicker()
                        dismiss()
                    }
                }
                if pendingPinProfile == nil {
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
                manageMode = initialManageMode
            }
        }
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
                        .buttonStyle(.plain)
                    }
                }
            }
            .padding(20)
        }
    }

    // MARK: - PIN Challenge for Switching Profiles

    @ViewBuilder
    private func pinChallengeView(target: UserProfileEntity, state st: MainUiState) -> some View {
        let leavingKids = st.activeProfile.isKidsProfile && !target.isKidsProfile
        Form {
            Section {
                HStack(spacing: 12) {
                    profileAvatar(target, size: 44)
                    VStack(alignment: .leading, spacing: 2) {
                        Text(target.name)
                            .font(DialbirdTheme.font(16, weight: .bold))
                        Text(leavingKids ? model.loc("profile_kids_exit_pin_hint") : model.loc("profile_enter_pin_hint"))
                            .font(DialbirdTheme.font(12))
                            .foregroundStyle(.secondary)
                    }
                }

                SecureField(model.loc("parental_pin_label"), text: $switchPinInput)
                if !switchPinError.isEmpty {
                    Text(switchPinError)
                        .font(DialbirdTheme.font(12))
                        .foregroundStyle(.red)
                }

                HStack(spacing: 12) {
                    Button(model.loc("common_continue")) {
                        Task {
                            let ok = await model.switchProfile(profileId: target.id, pinInput: switchPinInput)
                            if ok {
                                switchPinInput = ""
                                switchPinError = ""
                                pendingPinProfile = nil
                                dismiss()
                            } else {
                                switchPinError = model.loc("profile_pin_invalid")
                            }
                        }
                    }
                    .buttonStyle(.borderedProminent)

                    Button(model.loc("common_cancel")) {
                        pendingPinProfile = nil
                        switchPinInput = ""
                        switchPinError = ""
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
                    if !unlockKidsPinError.isEmpty {
                        Text(unlockKidsPinError)
                            .font(DialbirdTheme.font(12))
                            .foregroundStyle(.red)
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
                    .buttonStyle(.borderedProminent)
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
                                    Task {
                                        if editingProfileId == profile.id {
                                            resetEditor()
                                        }
                                        _ = await model.deleteProfile(profileId: profile.id)
                                    }
                                }
                                .buttonStyle(.bordered)
                            }
                        }
                    }
                }

                Section(editingProfileId == nil ? model.loc("profile_create_title") : model.loc("profile_edit_title")) {
                    TextField(model.loc("profile_name_placeholder"), text: $nameInput)
                        .dialbirdTextFieldStyle()

                    ScrollView(.horizontal, showsIndicators: false) {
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
                                                .strokeBorder(.white, lineWidth: avatarColor.uppercased() == hex ? 3 : 0)
                                        )
                                }
                                .buttonStyle(.plain)
                            }
                        }
                    }

                    Toggle(model.loc("profile_kids_mode_toggle"), isOn: $isKidsProfile)

                    SecureField(model.loc("profile_pin_optional_placeholder"), text: $profilePinInput)
                    if editingProfileId != nil {
                        Toggle(model.loc("profile_clear_pin_toggle"), isOn: $clearPin)
                    }

                    if isKidsProfile && !st.buckets.isEmpty {
                        Text(model.loc("profile_allowed_groups_label"))
                            .font(DialbirdTheme.font(13, weight: .semibold))
                        ScrollView(.horizontal, showsIndicators: false) {
                            HStack(spacing: 8) {
                                ForEach(st.buckets, id: \.self) { grp in
                                    let chosen = selectedGroups.contains(grp)
                                    Button {
                                        if chosen { selectedGroups.remove(grp) } else { selectedGroups.insert(grp) }
                                        groupsModified = true
                                    } label: {
                                        DialbirdPill(title: grp, isSelected: chosen)
                                    }
                                    .buttonStyle(.plain)
                                }
                            }
                        }
                    }

                    if isKidsProfile {
                        Text(model.loc("profile_allowed_countries_label"))
                            .font(DialbirdTheme.font(13, weight: .semibold))
                        ScrollView(.horizontal, showsIndicators: false) {
                            HStack(spacing: 8) {
                                ForEach(CountryChannelFilter.shared.POPULAR_COUNTRIES, id: \.code) { preset in
                                    let chosen = selectedCountries.contains(preset.code)
                                    Button {
                                        if chosen { selectedCountries.remove(preset.code) } else { selectedCountries.insert(preset.code) }
                                        countriesModified = true
                                    } label: {
                                        DialbirdPill(title: preset.code, isSelected: chosen)
                                    }
                                    .buttonStyle(.plain)
                                }
                            }
                        }
                    }

                    if !editorError.isEmpty {
                        Text(editorError)
                            .font(DialbirdTheme.font(12))
                            .foregroundStyle(.red)
                    }

                    HStack(spacing: 12) {
                        Button(model.loc("common_save")) {
                            saveProfile()
                        }
                        .buttonStyle(.borderedProminent)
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
                .foregroundStyle(.white)
        }
        .frame(width: size, height: size)
    }

    private func handleProfileTap(_ profile: UserProfileEntity, state st: MainUiState) {
        if profile.id == st.activeProfile.id {
            model.dismissProfilePicker()
            dismiss()
            return
        }
        let leavingKids = st.activeProfile.isKidsProfile && !profile.isKidsProfile
        let requiresPin = leavingKids || !profile.pinHash.isEmpty
        if requiresPin {
            switchPinInput = ""
            switchPinError = ""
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

    private func beginEditing(_ profile: UserProfileEntity) {
        editingProfileId = profile.id
        nameInput = profile.name
        avatarColor = profile.avatarColor
        isKidsProfile = profile.isKidsProfile
        profilePinInput = ""
        clearPin = false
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

        let groupsJson: String? = selectedGroups.isEmpty ? nil : Self.encodeStringArrayJson(Array(selectedGroups).sorted())
        let baseIncludeUntagged = initialCountryFilterConfig?.includeUntagged ?? true
        let baseMode = initialCountryFilterConfig?.mode ?? .includeOnly
        let countriesJson: String? = selectedCountries.isEmpty
            ? nil
            : ProfileController.Companion.shared.encodeCountryFilter(
                filter: CountryFilterConfig(
                    allowedCountries: selectedCountries,
                    includeUntagged: baseIncludeUntagged,
                    mode: baseMode
                )
            )

        isSaving = true
        editorError = ""
        Task {
            do {
                if let editId = editingProfileId {
                    _ = try await model.updateProfile(
                        profileId: editId,
                        name: cleanName,
                        avatarColor: avatarColor,
                        isKidsProfile: isKidsProfile,
                        allowedGroupsJson: groupsModified ? groupsJson : nil,
                        countryFilterJson: countriesModified ? countriesJson : nil,
                        pin: cleanPin.isEmpty ? nil : cleanPin,
                        clearPin: clearPin,
                        clearAllowedGroups: groupsModified && groupsJson == nil,
                        clearCountryFilter: countriesModified && countriesJson == nil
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
