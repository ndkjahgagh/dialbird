import SwiftUI
import DialbirdCore

/// Household profiles, Enabled Modules (using `.updating(...)`), and Security/About cards split from `SettingsView` (`A-MOD-1`, `A-MOD-2`).
extension SettingsView {
    @ViewBuilder
    func profilesOrKidsCard(_ st: MainUiState) -> some View {
        if st.isKidsModeRestricted {
            settingsCard(model.loc("profile_kids_locked_title")) {
                Text(model.loc("profile_kids_unlock_settings_hint"))
                    .font(DialbirdTheme.font(13))
                    .foregroundStyle(theme.textMuted)
                SecureField(model.loc("parental_pin_label"), text: $kidsUnlockPinInput)
                if !kidsUnlockPinError.isEmpty {
                    Text(kidsUnlockPinError)
                        .font(DialbirdTheme.font(12))
                        .foregroundStyle(theme.error)
                }
                HStack(spacing: 10) {
                    Button(model.loc("parental_unlock")) {
                        Task {
                            let ok = await model.unlockKidsSettings(pinInput: kidsUnlockPinInput)
                            if ok {
                                kidsUnlockPinInput = ""
                                kidsUnlockPinError = ""
                            } else {
                                kidsUnlockPinError = model.loc("profile_pin_invalid")
                            }
                        }
                    }
                    .buttonStyle(.dialbirdPrimary)
                    .tint(theme.accent)

                    Button(model.loc("profile_switch_btn")) {
                        model.openProfilePicker()
                    }
                    .buttonStyle(.bordered)
                }
            }
        } else {
            settingsCard(model.loc("profile_section_title")) {
                let profSummary = st.activeProfile.isKidsProfile
                    ? "\(st.activeProfile.name) · \(model.loc("profile_kids_badge"))"
                    : st.activeProfile.name
                actionRow(
                    title: model.loc("profile_active_label"),
                    subtitle: profSummary,
                    button: model.loc("profile_switch_btn")
                ) { model.openProfilePicker() }

                Divider().overlay(theme.cardDivider)

                actionRow(
                    title: model.loc("profile_manage_title"),
                    subtitle: model.loc("profile_manage_subtitle"),
                    button: model.loc("common_edit")
                ) {
                    guard !model.currentState.isMutationRestricted else { return }
                    activeSheet = .profilesManage
                }
                .disabled(st.isMutationRestricted)

                if st.activeProfile.isKidsProfile {
                    Divider().overlay(theme.cardDivider)
                    Button(model.loc("profile_kids_lock_settings_btn")) {
                        model.lockKidsSettings()
                    }
                    .buttonStyle(.bordered)
                }
            }
        }
    }

    @ViewBuilder
    func modulesCard(_ st: MainUiState) -> some View {
        let mods = st.enabledModules
        settingsCard(model.loc("settings_modules_title")) {
            Text(model.loc("settings_modules_subtitle"))
                .font(DialbirdTheme.font(12))
                .foregroundStyle(theme.textMuted)

            Toggle(model.loc("onboarding_modules_plex_title"), isOn: Binding(
                get: { mods.plex },
                set: { model.setEnabledAppModules(mods.updating(plex: $0)) }
            ))
            .foregroundStyle(theme.textPrimary)

            if mods.plex && !mods.isPlexOnly {
                Toggle(model.loc("settings_modules_pin_plex_title"), isOn: Binding(
                    get: { mods.pinPlexRail },
                    set: { model.setEnabledAppModules(mods.updating(pinPlexRail: $0)) }
                ))
                .foregroundStyle(theme.textPrimary)
            }

            Toggle(model.loc("onboarding_modules_jellyfin_title"), isOn: Binding(
                get: { mods.jellyfin },
                set: { model.setEnabledAppModules(mods.updating(jellyfin: $0)) }
            ))
            .foregroundStyle(theme.textPrimary)

            Toggle(model.loc("onboarding_modules_iptv_live_title"), isOn: Binding(
                get: { mods.iptvLive },
                set: { nextVal in
                    model.setEnabledAppModules(mods.updating(
                        iptvLive: nextVal,
                        sportsHub: nextVal ? mods.sportsHub : false,
                        dvrRecordings: nextVal ? mods.dvrRecordings : false
                    ))
                }
            ))
            .foregroundStyle(theme.textPrimary)

            if mods.iptvLive {
                Toggle(model.loc("onboarding_modules_sports_title"), isOn: Binding(
                    get: { mods.sportsHub },
                    set: { model.setEnabledAppModules(mods.updating(sportsHub: $0)) }
                ))
                .foregroundStyle(theme.textPrimary)
                .padding(.leading, 12)

                Toggle(model.loc("onboarding_modules_dvr_title"), isOn: Binding(
                    get: { mods.dvrRecordings },
                    set: { model.setEnabledAppModules(mods.updating(dvrRecordings: $0)) }
                ))
                .foregroundStyle(theme.textPrimary)
                .padding(.leading, 12)
            }

            Toggle(model.loc("onboarding_modules_iptv_vod_title"), isOn: Binding(
                get: { mods.iptvVod },
                set: { model.setEnabledAppModules(mods.updating(iptvVod: $0)) }
            ))
            .foregroundStyle(theme.textPrimary)

            Toggle(model.loc("onboarding_modules_local_media_title"), isOn: Binding(
                get: { mods.localMedia },
                set: { model.setEnabledAppModules(mods.updating(localMedia: $0)) }
            ))
            .foregroundStyle(theme.textPrimary)
        }
        .disabled(st.isMutationRestricted)
    }

    @ViewBuilder
    func securityAndAboutCard(_ st: MainUiState) -> some View {
        settingsCard(model.loc("parental_card_title")) {
            actionRow(
                title: model.loc("parental_card_title"),
                subtitle: st.parent.enabled
                    ? (st.parent.restricted ? model.loc("parental_locked_status") : model.loc("parental_card_unlocked_sub"))
                    : model.loc("parental_card_disabled_sub"),
                button: model.loc("common_edit")
            ) {
                guard !model.currentState.isKidsModeRestricted else { return }
                activeSheet = .parental
            }
            .disabled(st.isKidsModeRestricted)

            Divider().overlay(theme.cardDivider)

            actionRow(
                title: model.loc("settings_backup_title"),
                subtitle: model.loc("settings_backup_subtitle"),
                button: model.loc("common_options")
            ) {
                guard !model.currentState.isMutationRestricted else { return }
                activeSheet = .backup
            }
            .disabled(st.isMutationRestricted)

            if !st.isMutationRestricted && !st.isProfileSelectionRequired {
                Divider().overlay(theme.cardDivider)

                actionRow(
                    title: model.loc("demo_title"),
                    subtitle: model.loc("demo_info"),
                    button: model.loc("demo_try")
                ) { showDemoSheet = true }

                Divider().overlay(theme.cardDivider)

                actionRow(
                    title: model.loc("settings_personalization_title"),
                    subtitle: model.loc("settings_personalization_subtitle"),
                    button: model.loc("settings_rerun_wizard")
                ) { model.store.openOnboardingWizard(startStep: 0) }
            }

            Divider().overlay(theme.cardDivider)

            actionRow(
                title: model.loc("common_privacy_policy"),
                subtitle: model.loc("privacy_policy_url"),
                button: model.loc("settings_licenses_view_text")
            ) { activeSheet = .privacy }

            Divider().overlay(theme.cardDivider)

            actionRow(
                title: model.loc("settings_licenses_title"),
                subtitle: "v\(Bundle.main.infoDictionary?["CFBundleShortVersionString"] as? String ?? "3.11.0") · MPVKit (LGPL), AMSMB2 (MIT/LGPL), KMP",
                button: model.loc("settings_licenses_view_text")
            ) { activeSheet = .licenses }
        }
    }
}
