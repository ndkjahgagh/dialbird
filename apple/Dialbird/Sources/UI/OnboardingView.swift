import SwiftUI
import AVFoundation
import AVKit
import Combine
import DialbirdCore

extension DiscoveredCloneTv {
    var endpointKey: String { "\(hostIp):\(port)" }

    /// A certificate check outlives a change of selection. Its fingerprint or error belongs only to the TV it was
    /// started for, so discard the result when another TV, or none, is selected by then.
    func isStillSelected(_ selected: DiscoveredCloneTv?) -> Bool {
        selected?.endpointKey == endpointKey
    }
}

enum AppleOnboardingStepKind: Equatable, Hashable {
    case welcomeLanguage
    case modules
    case plexSignIn
    case jellyfinSignIn
    case iptvSource
    case countryAndSports
    case ready
}

enum AppleOnboardingPlanner {
    static func hasPrimaryModule(_ modules: EnabledAppModules) -> Bool {
        modules.plex || modules.jellyfin || modules.iptvLive || modules.iptvVod || modules.localMedia
    }

    static func resolveSteps(modules: EnabledAppModules) -> [AppleOnboardingStepKind] {
        var steps: [AppleOnboardingStepKind] = [.welcomeLanguage, .modules]
        if modules.isLocalMediaOnly {
            steps.append(.ready)
            return steps
        }
        if modules.plex {
            steps.append(.plexSignIn)
        }
        if modules.jellyfin {
            steps.append(.jellyfinSignIn)
        }
        if modules.iptvLive || modules.iptvVod {
            steps.append(.iptvSource)
        }
        if modules.iptvLive || modules.effectiveSports {
            steps.append(.countryAndSports)
        }
        steps.append(.ready)
        return steps
    }
}

struct OnboardingView: View {
    @Environment(AppModel.self) private var model
    @Environment(\.dialbirdTheme) private var theme

    @Environment(\.horizontalSizeClass) private var horizontalSizeClass
    private var panelPadding: CGFloat { horizontalSizeClass == .compact ? 12 : 24 }

    @State private var stepIndex = 0
    @State private var showPrivacySheet = false
    @State private var draftModules = EnabledAppModules(
        iptvLive: true,
        sportsHub: true,
        dvrRecordings: true,
        iptvVod: false,
        plex: false,
        jellyfin: false,
        pinPlexRail: false,
        localMedia: false
    )
    @State private var moduleValidationError = ""

    @State private var sourceName = "IPTV"
    @State private var savedSourceId: String?
    @State private var selectedType: SourceType = .xtream
    @State private var xtreamUrl = ""
    @State private var xtreamUser = ""
    @State private var xtreamPass = ""
    @State private var m3uUrl = ""
    @State private var sourceValidationError = ""
    @State private var isSavingSource = false
    @State private var groupRequest: SourceGroupRequest?
    @State private var showDemo = false
    @State private var discoveredTvs: [DiscoveredCloneTv] = []
    @State private var selectedCloneTv: DiscoveredCloneTv?
    @State private var clonePin = ""
    // H02: Keep probed TLS SHA-256 private; user must type the Security Code (SAS) shown on the sharing TV.
    @State private var probedCloneFingerprint: String? = nil
    @State private var cloneSasCode = ""
    @State private var cloneStatus = ""
    @State private var cloneImported = false
    @State private var isWorking = false

    @State private var jfUrl = ""
    @State private var jfUser = ""
    @State private var jfPass = ""

    private var languageOptions: [DialbirdLocaleOption] {
        DialbirdLocales.options(systemDefaultLabel: model.loc("common_system_default"))
    }

    var body: some View {
        let _ = model.onboardingRevision
        let st = model.currentState
        let steps = AppleOnboardingPlanner.resolveSteps(modules: draftModules)
        let clampedIdx = min(max(0, stepIndex), max(0, steps.count - 1))
        let currentStep = steps[clampedIdx]
        let canDemo = currentStep == .welcomeLanguage
            && !st.isProfileSelectionRequired
            && !st.showProfilePicker
            && !st.isMutationRestricted
            && !st.singlePlayer.isSinglePlayerOpen
            && st.multiView.tileChannels.isEmpty

        Group {
            if showDemo && canDemo {
                DialbirdLocalDemoView {
                    showDemo = false
                }
            } else {
                ZStack {
                    theme.canvas.opacity(0.96).ignoresSafeArea()
                    ScrollView {
                        DialbirdSurfaceCard(padding: panelPadding) {
                            VStack(alignment: .leading, spacing: 18) {
                                HStack {
                                    Image("DialbirdMark")
                                        .resizable()
                                        .scaledToFit()
                                        .frame(width: 36, height: 36)
                                        .clipShape(RoundedRectangle(cornerRadius: 8))
                                    VStack(alignment: .leading, spacing: 2) {
                                        Text(model.loc("onboarding_title_welcome"))
                                            .font(DialbirdTheme.font(22, weight: .bold))
                                            .foregroundStyle(theme.textPrimary)
                                        Text(model.loc("onboarding_step_indicator", Int64(clampedIdx + 1), Int64(steps.count)))
                                            .font(DialbirdTheme.font(12))
                                            .foregroundStyle(theme.textMuted)
                                    }
                                    Spacer()
                                    if st.onboardingCanDismiss {
                                        Button(model.loc("common_done")) {
                                            model.store.finishOnboarding()
                                        }
                                        .buttonStyle(.bordered)
                                    }
                                }

                                switch currentStep {
                                case .welcomeLanguage:
                                    welcomeAndLanguageStep(st)
                                case .modules:
                                    modulesSelectorStep
                                case .plexSignIn:
                                    plexSignInStep
                                case .jellyfinSignIn:
                                    jellyfinSignInStep(st)
                                case .iptvSource:
                                    sourceAndCloneStep
                                case .countryAndSports:
                                    countryAndSportsStep(st)
                                case .ready:
                                    readyStep(st)
                                }

                                HStack {
                                    if clampedIdx > 0 {
                                        Button(model.loc("common_back")) {
                                            moduleValidationError = ""
                                            stepIndex = clampedIdx - 1
                                        }
                                        .buttonStyle(.bordered)
                                    } else if canDemo {
                                        Button(model.loc("demo_try")) {
                                            showDemo = true
                                        }
                                        .buttonStyle(.bordered)
                                    }
                                    Spacer()
                                    if clampedIdx < steps.count - 1 {
                                        Button(model.loc("common_continue")) {
                                            advance(from: currentStep, currentIndex: clampedIdx, totalSteps: steps.count)
                                        }
                                        .buttonStyle(.dialbirdPrimary)
                                        .tint(theme.accent)
                                    } else {
                                        Button(model.loc("onboarding_finish_setup")) {
                                            model.setEnabledAppModules(draftModules)
                                            model.store.finishOnboarding()
                                        }
                                        .buttonStyle(.dialbirdPrimary)
                                        .tint(theme.accent)
                                    }
                                }
                            }
                        }
                        .frame(maxWidth: 740)
                        .padding(panelPadding)
                    }
                }
            }
        }
        .disabled(isSavingSource)
        .onChange(of: st.enabledModules) { _, restored in
            if cloneImported {
                draftModules = restored
                cloneImported = false
            }
        }
        .sheet(item: $groupRequest) { request in
            SourceGroupPicker(request: request) { groups in
                guard groupRequest?.id == request.id, let secrets = request.draftSecrets else { return }
                let source = model.store.sourceWithIncludedGroups(source: request.source, groups: groups)
                persistInitialSource(source, secrets: secrets)
            }
            .id(request.id)
        }
        .onChange(of: canDemo) { _, allowed in
            if !allowed {
                showDemo = false
            }
        }
        .onChange(of: st.activeProfile.id) { _, _ in
            showDemo = false
            groupRequest = nil
        }
        .onAppear {
            if st.modulesConfigured {
                draftModules = st.enabledModules
            }
            let planned = AppleOnboardingPlanner.resolveSteps(modules: draftModules)
            if st.onboardingInitialStepKind == .playlist {
                stepIndex = planned.firstIndex(of: .iptvSource) ?? planned.firstIndex(of: .modules) ?? 0
            } else {
                stepIndex = min(max(0, Int(st.onboardingInitialStep)), max(0, planned.count - 1))
            }
        }
    }

    private func advance(from currentStep: AppleOnboardingStepKind, currentIndex: Int, totalSteps: Int) {
        if currentStep == .modules {
            guard AppleOnboardingPlanner.hasPrimaryModule(draftModules) else {
                moduleValidationError = model.loc("modules_at_least_one_required")
                return
            }
            moduleValidationError = ""
            model.setEnabledAppModules(draftModules)
        }
        let nextSteps = AppleOnboardingPlanner.resolveSteps(modules: draftModules)
        stepIndex = min(currentIndex + 1, max(0, min(totalSteps, nextSteps.count) - 1))
    }

    @ViewBuilder
    private func welcomeAndLanguageStep(_ st: MainUiState) -> some View {
        VStack(alignment: .leading, spacing: 14) {
            Text(model.loc("onboarding_welcome_heading"))
                .font(DialbirdTheme.font(18, weight: .bold))
                .foregroundStyle(theme.textPrimary)
            Text(model.loc("onboarding_welcome_body_1"))
                .font(DialbirdTheme.font(13))
                .foregroundStyle(theme.textMuted)
            Text(model.loc("settings_language_label", fallback: "Language"))
                .font(DialbirdTheme.font(14, weight: .semibold))
                .foregroundStyle(theme.textPrimary)

            LazyVGrid(columns: [GridItem(.adaptive(minimum: 150), spacing: 8)], spacing: 8) {
                ForEach(languageOptions) { lang in
                    Button {
                        model.store.setAppLanguage(tag: lang.tag)
                    } label: {
                        DialbirdPill(title: lang.nativeName, isSelected: st.appLanguageTag == lang.tag)
                    }
                    .buttonStyle(.dialbirdPillFocus)
                }
            }

            Button(model.loc("common_privacy_policy")) {
                showPrivacySheet = true
            }
            .buttonStyle(.bordered)
            .sheet(isPresented: $showPrivacySheet) {
                ApplePrivacyPolicySheet()
            }
        }
    }

    @ViewBuilder
    private var modulesSelectorStep: some View {
        VStack(alignment: .leading, spacing: 12) {
            Text(model.loc("onboarding_title_modules"))
                .font(DialbirdTheme.font(18, weight: .bold))
                .foregroundStyle(theme.textPrimary)
            Text(model.loc("onboarding_modules_prompt"))
                .font(DialbirdTheme.font(13))
                .foregroundStyle(theme.textMuted)

            moduleChoiceCard(
                title: model.loc("onboarding_modules_plex_title"),
                subtitle: model.loc("onboarding_modules_plex_subtitle"),
                selected: draftModules.plex,
                icon: "play.rectangle.on.rectangle.fill"
            ) {
                draftModules = draftModules.updating(plex: !draftModules.plex)
                moduleValidationError = ""
            }

            moduleChoiceCard(
                title: model.loc("onboarding_modules_jellyfin_title"),
                subtitle: model.loc("onboarding_modules_jellyfin_subtitle"),
                selected: draftModules.jellyfin,
                icon: "server.rack"
            ) {
                draftModules = draftModules.updating(jellyfin: !draftModules.jellyfin)
                moduleValidationError = ""
            }

            moduleChoiceCard(
                title: model.loc("onboarding_modules_iptv_live_title"),
                subtitle: model.loc("onboarding_modules_iptv_live_subtitle"),
                selected: draftModules.iptvLive,
                icon: "tv.fill"
            ) {
                let nextLive = !draftModules.iptvLive
                draftModules = draftModules.updating(
                    iptvLive: nextLive,
                    sportsHub: nextLive ? draftModules.sportsHub : false,
                    dvrRecordings: nextLive ? draftModules.dvrRecordings : false
                )
                moduleValidationError = ""
            }

            if draftModules.iptvLive {
                ViewThatFits(in: .horizontal) {
                    HStack(spacing: 10) {
                        sportsModuleCard
                        dvrModuleCard
                    }
                    VStack(spacing: 10) {
                        sportsModuleCard
                        dvrModuleCard
                    }
                }
                .padding(.leading, 14)
            }

            moduleChoiceCard(
                title: model.loc("onboarding_modules_iptv_vod_title"),
                subtitle: model.loc("onboarding_modules_iptv_vod_subtitle"),
                selected: draftModules.iptvVod,
                icon: "film.stack.fill"
            ) {
                draftModules = draftModules.updating(iptvVod: !draftModules.iptvVod)
                moduleValidationError = ""
            }

            moduleChoiceCard(
                title: model.loc("onboarding_modules_local_media_title"),
                subtitle: model.loc("onboarding_modules_local_media_subtitle"),
                selected: draftModules.localMedia,
                icon: "folder.fill"
            ) {
                draftModules = draftModules.updating(localMedia: !draftModules.localMedia)
                moduleValidationError = ""
            }

            if !moduleValidationError.isEmpty {
                Text(moduleValidationError)
                    .font(DialbirdTheme.font(12, weight: .semibold))
                    .foregroundStyle(theme.error)
            }
        }
    }

    @ViewBuilder
    private func moduleChoiceCard(
        title: String,
        subtitle: String,
        selected: Bool,
        icon: String,
        action: @escaping () -> Void
    ) -> some View {
        Button(action: action) {
            DialbirdSurfaceCard(isSelected: selected, padding: 14) {
                HStack(spacing: 12) {
                    Image(systemName: icon)
                        .font(.system(size: 18, weight: .semibold))
                        .foregroundStyle(selected ? theme.accentText : theme.textMuted)
                        .frame(width: 26)
                    VStack(alignment: .leading, spacing: 3) {
                        Text(title)
                            .font(DialbirdTheme.font(15, weight: .bold))
                            .foregroundStyle(theme.textPrimary)
                        Text(subtitle)
                            .font(DialbirdTheme.font(12))
                            .foregroundStyle(theme.textMuted)
                            .lineLimit(2)
                    }
                    Spacer()
                    Image(systemName: selected ? "checkmark.circle.fill" : "circle")
                        .font(.system(size: 20))
                        .foregroundStyle(selected ? theme.liveGreen : theme.textSubtle)
                }
                .frame(maxWidth: .infinity, alignment: .leading)
            }
        }
        .buttonStyle(.dialbirdFocus(cornerRadius: 14))
    }

    @ViewBuilder
    private var plexSignInStep: some View {
        VStack(alignment: .leading, spacing: 12) {
            Text(model.loc("onboarding_title_plex_signin"))
                .font(DialbirdTheme.font(18, weight: .bold))
                .foregroundStyle(theme.textPrimary)
            Text(model.loc("onboarding_plex_prompt"))
                .font(DialbirdTheme.font(13))
                .foregroundStyle(theme.textMuted)
            PlexQuickSignInCard(showManualSetupOption: true)
            Text(model.loc("onboarding_plex_skip_note"))
                .font(DialbirdTheme.font(12))
                .foregroundStyle(theme.textSubtle)
        }
    }

    @ViewBuilder
    private func jellyfinSignInStep(_ st: MainUiState) -> some View {
        let jf = st.jellyfin
        VStack(alignment: .leading, spacing: 12) {
            Text(model.loc("onboarding_title_jellyfin_signin"))
                .font(DialbirdTheme.font(18, weight: .bold))
                .foregroundStyle(theme.textPrimary)
            Text(model.loc("onboarding_jellyfin_prompt"))
                .font(DialbirdTheme.font(13))
                .foregroundStyle(theme.textMuted)

            if jf.isConfigured {
                Text("\(jf.serverName) · \(jf.username)")
                    .font(DialbirdTheme.font(14, weight: .semibold))
                    .foregroundStyle(theme.liveGreen)
            } else {
                TextField("http://jellyfin.local:8096", text: $jfUrl).textInputAutocapitalization(.never).autocorrectionDisabled()
                    .dialbirdTextFieldStyle()
                JellyfinServerFinder(serverUrl: $jfUrl)
                TextField(model.loc("source_field_username"), text: $jfUser).textInputAutocapitalization(.never).autocorrectionDisabled()
                    .dialbirdTextFieldStyle()
                SecureField(model.loc("source_field_password"), text: $jfPass)
                    .dialbirdTextFieldStyle()
                HStack(spacing: 10) {
                    Button(model.loc("settings_jellyfin_sign_in_btn")) {
                        model.store.signInJellyfinWithPassword(rawServerUrl: jfUrl, username: jfUser, password: jfPass)
                    }
                    .buttonStyle(.dialbirdPrimary)
                    .tint(theme.accent)

                    Button(model.loc("settings_jellyfin_get_code_btn")) {
                        model.store.startJellyfinQuickConnect(rawServerUrl: jfUrl)
                    }
                    .buttonStyle(.bordered)
                }
                if !jf.quickConnectCode.isEmpty {
                    Text("\(model.loc("settings_jellyfin_quick_connect_tab")): \(jf.quickConnectCode)")
                        .font(DialbirdTheme.font(15, weight: .bold))
                        .foregroundStyle(theme.accentText)
                }
                if let err = jf.authError, !err.isEmpty {
                    Text(err)
                        .font(DialbirdTheme.font(12))
                        .foregroundStyle(theme.error)
                }
            }
        }
    }

    @ViewBuilder
    private var sourceAndCloneStep: some View {
        VStack(alignment: .leading, spacing: 14) {
            Text(model.loc("onboarding_title_connect_provider"))
                .font(DialbirdTheme.font(16, weight: .semibold))
                .foregroundStyle(theme.textPrimary)

            Picker(model.loc("source_editor_add_title"), selection: $selectedType) {
                Text(model.loc("source_type_xtream")).tag(SourceType.xtream)
                Text(model.loc("source_type_m3u")).tag(SourceType.m3uPlaylist)
            }
            .pickerStyle(.segmented)

            TextField(model.loc("source_field_display_name"), text: $sourceName)
                .dialbirdTextFieldStyle()

            if selectedType == .xtream {
                TextField(model.loc("source_field_server_url"), text: $xtreamUrl).textInputAutocapitalization(.never).autocorrectionDisabled()
                    .dialbirdTextFieldStyle()
                TextField(model.loc("source_field_username"), text: $xtreamUser).textInputAutocapitalization(.never).autocorrectionDisabled()
                    .dialbirdTextFieldStyle()
                SecureField(model.loc("source_field_password"), text: $xtreamPass)
                    .dialbirdTextFieldStyle()
            } else {
                TextField(model.loc("source_field_playlist_url"), text: $m3uUrl).textInputAutocapitalization(.never).autocorrectionDisabled()
                    .dialbirdTextFieldStyle()
            }

            if !sourceValidationError.isEmpty {
                Text(sourceValidationError)
                    .font(DialbirdTheme.font(12, weight: .medium))
                    .foregroundStyle(theme.error)
            }

            Button(model.loc("browse_choose_groups")) {
                saveInitialSource(chooseGroups: true)
            }
            .buttonStyle(.bordered)

            Button(isSavingSource ? model.loc("common_loading") : model.loc("source_save_and_sync")) {
                saveInitialSource()
            }
            .buttonStyle(.dialbirdPrimary)
            .tint(theme.accent)

            Divider().overlay(theme.cardDivider)

            VStack(alignment: .leading, spacing: 8) {
                Text(model.loc("tv_clone_import_title"))
                    .font(DialbirdTheme.font(15, weight: .semibold))
                    .foregroundStyle(theme.textPrimary)
                Button(model.loc("tv_clone_scan_lan")) {
                    scanLanCloneTvs()
                }
                .buttonStyle(.bordered)
                .disabled(isWorking)

                ForEach(discoveredTvs, id: \.endpointKey) { tv in
                    Button {
                        selectedCloneTv = tv
                        probedCloneFingerprint = nil
                        cloneSasCode = ""
                        cloneStatus = ""
                    } label: {
                        DialbirdPill(
                            title: "\(tv.deviceLabel) (\(tv.hostIp):\(tv.port))",
                            isSelected: selectedCloneTv?.endpointKey == tv.endpointKey
                        )
                    }
                    .buttonStyle(.dialbirdPillFocus)
                    .disabled(isWorking)
                }

                if let tv = selectedCloneTv {
                    TextField(model.loc("tv_clone_pin_label"), text: $clonePin)
                        .dialbirdTextFieldStyle()
                    if probedCloneFingerprint != nil {
                        Text(model.loc("tv_clone_sas_entry_label"))
                            .font(DialbirdTheme.font(12, weight: .semibold))
                            .foregroundStyle(theme.textMuted)
                        TextField("XXXX-XXXX-XXXX-XXXX", text: $cloneSasCode)
                            .dialbirdTextFieldStyle()
                    }
                    Button(model.loc("tv_clone_import_btn")) {
                        pullClone(from: tv)
                    }
                    .buttonStyle(.dialbirdPrimary)
                    .disabled(isWorking)
                }
                if !cloneStatus.isEmpty {
                    Text(cloneStatus)
                        .font(DialbirdTheme.font(12))
                        .foregroundStyle(theme.accentText)
                }
            }
        }
    }

    @ViewBuilder
    private func countryAndSportsStep(_ st: MainUiState) -> some View {
        VStack(alignment: .leading, spacing: 14) {
            Text(model.loc("settings_country_filter_title"))
                .font(DialbirdTheme.font(16, weight: .semibold))
                .foregroundStyle(theme.textPrimary)

            Picker(model.loc("settings_country_filter_title"), selection: Binding(
                get: { st.countryFilterMode },
                set: { model.store.setCountryFilterMode(mode: $0) }
            )) {
                Text(model.loc("settings_country_filter_mode_include")).tag(CountryFilterMode.includeOnly)
                Text(model.loc("settings_country_filter_mode_exclude")).tag(CountryFilterMode.excludeSelected)
            }
            .pickerStyle(.segmented)

            LazyVGrid(columns: [GridItem(.adaptive(minimum: 150), spacing: 8)], spacing: 8) {
                ForEach(CountryChannelFilter.shared.POPULAR_COUNTRIES, id: \.code) { preset in
                    let active = st.allowedCountries.contains(preset.code)
                    Button {
                        model.store.toggleAllowedCountry(code: preset.code)
                    } label: {
                        DialbirdPill(title: preset.label, isSelected: active)
                    }
                    .buttonStyle(.dialbirdPillFocus)
                }
            }

            if draftModules.effectiveSports {
                Divider().overlay(theme.cardDivider)

                Text(model.loc("onboarding_title_local_stations"))
                    .font(DialbirdTheme.font(16, weight: .semibold))
                    .foregroundStyle(theme.textPrimary)
                DialbirdShelf {
                    HStack(spacing: 8) {
                        ForEach(st.availableRegions, id: \.self) { region in
                            Button {
                                model.store.toggleRegionSelection(region: region)
                            } label: {
                                DialbirdPill(title: region, isSelected: st.selectedRegions.contains(region))
                            }
                            .buttonStyle(.dialbirdPillFocus)
                        }
                    }
                }
            }
        }
    }

    private var sportsModuleCard: some View {
        moduleChoiceCard(
            title: model.loc("onboarding_modules_sports_title"),
            subtitle: model.loc("onboarding_modules_sports_subtitle"),
            selected: draftModules.sportsHub,
            icon: "sportscourt.fill"
        ) {
            draftModules = draftModules.updating(sportsHub: !draftModules.sportsHub)
        }
    }

    private var dvrModuleCard: some View {
        moduleChoiceCard(
            title: model.loc("onboarding_modules_dvr_title"),
            subtitle: model.loc("onboarding_modules_dvr_subtitle"),
            selected: draftModules.dvrRecordings,
            icon: "record.circle"
        ) {
            draftModules = draftModules.updating(dvrRecordings: !draftModules.dvrRecordings)
        }
    }

    @ViewBuilder
    private func readyStep(_ st: MainUiState) -> some View {
        VStack(alignment: .leading, spacing: 10) {
            Text(model.loc("onboarding_welcome_heading"))
                .font(DialbirdTheme.font(18, weight: .bold))
                .foregroundStyle(theme.textPrimary)
            if draftModules.plex {
                let plexMsg = st.plex.isConfigured
                    ? model.loc("settings_plex_status_connected", st.plex.serverName, st.plex.username)
                    : model.loc("onboarding_plex_skip_note")
                Text(plexMsg)
                    .font(DialbirdTheme.font(13, weight: .semibold))
                    .foregroundStyle(st.plex.isConfigured ? theme.liveGreen : theme.textMuted)
            }
            if draftModules.iptvLive {
                Text(model.syncStatusText)
                    .font(DialbirdTheme.font(14))
                    .foregroundStyle(theme.textMuted)
                Text("\(model.pluralLoc("sources", count: st.sources.count)) · \(model.pluralLoc("channels", count: Int(st.visibleChannelCount)))")
                    .font(DialbirdTheme.font(13, weight: .semibold))
                    .foregroundStyle(theme.accentText)
            }
        }
    }

    private func saveInitialSource(chooseGroups: Bool = false) {
        guard !isSavingSource else { return }
        sourceValidationError = ""
        let trimmedName = sourceName.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmedName.isEmpty else {
            sourceValidationError = model.loc("source_err_enter_name")
            return
        }
        if selectedType == .xtream {
            let cleanUrl = xtreamUrl.trimmingCharacters(in: .whitespacesAndNewlines)
            let cleanUser = xtreamUser.trimmingCharacters(in: .whitespacesAndNewlines)
            guard StreamUrlResolver.shared.isSafeHttpUrl(url: cleanUrl),
                  !cleanUser.isEmpty,
                  !xtreamPass.isEmpty else {
                sourceValidationError = model.loc("source_err_xtream_fields")
                return
            }
        } else {
            let cleanUrl = m3uUrl.trimmingCharacters(in: .whitespacesAndNewlines)
            guard StreamUrlResolver.shared.isSafeHttpUrl(url: cleanUrl) else {
                sourceValidationError = model.loc("source_err_m3u_url")
                return
            }
        }

        let id = savedSourceId ?? UUID().uuidString.lowercased()
        let src = AppleModelBuilders.shared.makePlaylistSource(
            id: id,
            name: trimmedName,
            sourceType: selectedType.name,
            classificationMode: ClassificationMode.rawProviderSmartFilter.name,
            priority: Int32(model.currentState.sources.count),
            maxConnections: 1,
            includeUnmatchedGroups: false,
            includeSportsReplayVod: true,
            userAgent: "",
            epgOffsetMinutes: 0,
            enabled: true,
            includedGroupsJson: nil,
            manualExpiryEpochSec: nil
        )
        let secrets = AppleModelBuilders.shared.makeSourceSecrets(
            playlistUrl: selectedType == .m3uPlaylist ? m3uUrl.trimmingCharacters(in: .whitespacesAndNewlines) : "",
            epgUrl: "",
            xtreamBaseUrl: selectedType == .xtream ? xtreamUrl.trimmingCharacters(in: .whitespacesAndNewlines) : "",
            xtreamBackupBaseUrl: "",
            xtreamUsername: selectedType == .xtream ? xtreamUser.trimmingCharacters(in: .whitespacesAndNewlines) : "",
            xtreamPassword: selectedType == .xtream ? xtreamPass : "",
            portalUrl: "",
            portalMac: "",
            portalUser: "",
            portalPassword: "",
            hdhomerunHost: "",
            dispatcharrUrl: "",
            dispatcharrProfile: "",
            dispatcharrApiUsername: "",
            dispatcharrApiPassword: "",
            dispatcharrApiToken: "",
            exportHeaderName: "",
            exportHeaderValue: "",
            configuredMaxConnections: nil,
            sharedConnectionAccount: "",
            xtreamFallbackBaseUrls: []
        )
        if chooseGroups {
            groupRequest = SourceGroupRequest(source: src, draftSecrets: secrets)
        } else {
            persistInitialSource(src, secrets: secrets)
        }
    }

    private func persistInitialSource(_ src: PlaylistSourceEntity, secrets: SourceSecrets) {
        guard !isSavingSource else { return }
        isSavingSource = true
        model.store.saveSourceAndSync(source: src, secrets: secrets) { saved in
            let ok = dialbirdUnwrapBool(saved)
            Task { @MainActor in
                isSavingSource = false
                if ok {
                    savedSourceId = src.id
                    sourceValidationError = ""
                    stepIndex += 1
                } else {
                    sourceValidationError = model.loc("source_err_save_failed")
                }
            }
        }
    }

    private func scanLanCloneTvs() {
        isWorking = true
        Task {
            do {
                discoveredTvs = try await model.store.discoverLanCloneTvs()
                cloneStatus = discoveredTvs.isEmpty ? model.loc("tv_clone_err_empty") : ""
            } catch {
                discoveredTvs = []
                cloneStatus = model.loc("tv_clone_err_network")
            }
            isWorking = false
        }
    }

    private func pullClone(from tv: DiscoveredCloneTv) {
        let cleanPin = clonePin.trimmingCharacters(in: .whitespacesAndNewlines)
        let typedSas = cloneSasCode.trimmingCharacters(in: .whitespacesAndNewlines)
        isWorking = true
        Task {
            do {
                guard let probed = probedCloneFingerprint, !probed.isEmpty else {
                    let probedHex = try await model.store.probeLanCloneFingerprint(host: tv.hostIp, port: tv.port)
                    guard tv.isStillSelected(selectedCloneTv) else {
                        isWorking = false
                        return
                    }
                    probedCloneFingerprint = probedHex
                    cloneSasCode = ""
                    cloneStatus = model.loc("onboarding_clone_confirm_fp")
                    isWorking = false
                    return
                }
                let check = LanTvCloneClient.shared.checkTypedVerificationCode(
                    certSha256ColonHex: probed,
                    typed: typedSas
                )
                guard check == .match else {
                    cloneStatus = check == .tooShort
                        ? model.loc("tv_clone_sas_entry_label")
                        : model.loc("tv_clone_err_mismatch")
                    isWorking = false
                    return
                }
                let msg = try await model.store.pullLanCloneAndImportVerified(
                    host: tv.hostIp,
                    port: tv.port,
                    pin: cleanPin,
                    expectedFingerprintPrefix: probed,
                    typedVerificationCode: typedSas
                )
                cloneImported = true
                draftModules = model.currentState.enabledModules
                cloneStatus = msg
            } catch {
                if tv.isStillSelected(selectedCloneTv) {
                    cloneStatus = error.localizedDescription
                }
            }
            isWorking = false
        }
    }
}

/// Embedded offline TV Demo matching Android/Desktop `LocalTvDemo.kt`.
/// Never opens a real channel or touches history, DVR, sources, or sync.
struct DialbirdLocalDemoView: View {
    @Environment(AppModel.self) private var model
    @Environment(\.dialbirdTheme) private var theme

    let onExit: () -> Void

    private enum DemoPage {
        case setup
        case guide
        case watch
    }

    @State private var page: DemoPage = .setup

    var body: some View {
        ZStack {
            theme.canvas.ignoresSafeArea()
            if page == .watch {
                DialbirdDemoPlaybackView {
                    page = .guide
                }
                .padding(20)
            } else {
                let isSetup = (page == .setup)
                ScrollView {
                    DialbirdSurfaceCard(padding: 24) {
                        VStack(alignment: .leading, spacing: 16) {
                            HStack(spacing: 12) {
                                Image("DialbirdMark")
                                    .resizable()
                                    .scaledToFit()
                                    .frame(width: 44, height: 44)
                                    .clipShape(RoundedRectangle(cornerRadius: 10, style: .continuous))
                                Text(model.loc(isSetup ? "demo_title" : "nav_tv_guide"))
                                    .font(DialbirdTheme.font(24, weight: .bold))
                                    .foregroundStyle(theme.textPrimary)
                            }

                            Text(model.loc(isSetup ? "demo_info" : "demo_summary"))
                                .font(DialbirdTheme.font(14))
                                .foregroundStyle(theme.textMuted)

                            DialbirdSurfaceCard(isSelected: false, padding: 18) {
                                VStack(alignment: .leading, spacing: 12) {
                                    Text(model.loc(isSetup ? "demo_source" : "demo_channel"))
                                        .font(DialbirdTheme.font(15, weight: .semibold))
                                        .foregroundStyle(theme.accentText)

                                    if isSetup {
                                        Text(model.loc("demo_channel"))
                                            .font(DialbirdTheme.font(14, weight: .medium))
                                            .foregroundStyle(theme.textPrimary)
                                    } else {
                                        HStack(alignment: .top, spacing: 16) {
                                            VStack(alignment: .leading, spacing: 4) {
                                                Text(model.loc("common_now"))
                                                    .font(DialbirdTheme.font(12, weight: .bold))
                                                    .foregroundStyle(theme.liveGreen)
                                                Text(model.loc("demo_clip"))
                                                    .font(DialbirdTheme.font(15, weight: .bold))
                                                    .foregroundStyle(theme.textPrimary)
                                                Text("00:15")
                                                    .font(DialbirdTheme.font(12))
                                                    .foregroundStyle(theme.textMuted)
                                            }
                                            .frame(maxWidth: .infinity, alignment: .leading)

                                            VStack(alignment: .leading, spacing: 4) {
                                                Text(model.loc("player_next_program"))
                                                    .font(DialbirdTheme.font(12, weight: .semibold))
                                                    .foregroundStyle(theme.textMuted)
                                                Text(model.loc("demo_clip"))
                                                    .font(DialbirdTheme.font(14, weight: .medium))
                                                    .foregroundStyle(theme.textPrimary)
                                                Text(model.loc("common_replay"))
                                                    .font(DialbirdTheme.font(12))
                                                    .foregroundStyle(theme.textMuted)
                                            }
                                            .frame(maxWidth: .infinity, alignment: .leading)
                                        }
                                    }
                                }
                                .frame(maxWidth: .infinity, alignment: .leading)
                            }

                            HStack(spacing: 12) {
                                if !isSetup {
                                    Button(model.loc("common_back")) {
                                        page = .setup
                                    }
                                    .buttonStyle(.bordered)
                                }
                                Spacer()
                                Button(model.loc("common_close")) {
                                    onExit()
                                }
                                .buttonStyle(.bordered)

                                Button(model.loc(isSetup ? "nav_tv_guide" : "common_play")) {
                                    page = isSetup ? .guide : .watch
                                }
                                .buttonStyle(.dialbirdPrimary)
                                .tint(theme.accent)
                            }
                        }
                    }
                    .frame(maxWidth: 680)
                    .padding(24)
                }
            }
        }
        #if os(tvOS)
        .onExitCommand {
            switch page {
            case .setup: onExit()
            case .guide: page = .setup
            case .watch: page = .guide
            }
        }
        #endif
    }
}

enum DemoClipTimeline {
    static let duration = 15.0

    // AVPlayer can report an indefinite time before the first frame and while seeking.
    static func position(_ seconds: Double, previous: Double) -> Double {
        guard seconds.isFinite else { return previous }
        return min(duration, max(0, seconds))
    }

    static func fallbackPosition(start: TimeInterval, now: TimeInterval) -> Double {
        position(now - start, previous: 0)
    }
}

private struct DialbirdDemoPlaybackView: View {
    @Environment(AppModel.self) private var model
    @Environment(\.dialbirdTheme) private var theme

    let onBack: () -> Void

    private static let clipDurationSeconds = DemoClipTimeline.duration

    @State private var bundledPlayer: AVPlayer? = nil
    @State private var isPlaying: Bool = true
    @State private var isEnded: Bool = false
    @State private var elapsedSec: Double = 0.0
    @State private var playbackTask: Task<Void, Never>? = nil
    @State private var timeObserver: Any?
    @State private var fallbackStart: TimeInterval = 0

    var body: some View {
        VStack(spacing: 14) {
            ZStack {
                Color.black
                if let player = bundledPlayer {
                    VideoPlayer(player: player)
                        .clipShape(RoundedRectangle(cornerRadius: 14, style: .continuous))
                        .onReceive(player.publisher(for: \.timeControlStatus)) { status in
                            guard player === bundledPlayer else { return }
                            let playing = status != .paused
                            if isPlaying != playing { isPlaying = playing }
                            if playing && isEnded { isEnded = false }
                        }
                        .onReceive(NotificationCenter.default.publisher(for: .AVPlayerItemDidPlayToEndTime)) { note in
                            guard player === bundledPlayer, let item = note.object as? AVPlayerItem,
                                  item === player.currentItem else { return }
                            elapsedSec = Self.clipDurationSeconds
                            isPlaying = false
                            isEnded = true
                        }
                } else {
                    // Only the generated fallback canvas animates at frame cadence.
                    TimelineView(.animation(minimumInterval: 1.0 / 30, paused: !isPlaying)) { _ in
                        let position = isPlaying
                            ? DemoClipTimeline.fallbackPosition(start: fallbackStart, now: ProcessInfo.processInfo.systemUptime)
                            : elapsedSec
                        sunsetLakeCanvas(progress: position / Self.clipDurationSeconds)
                    }
                    .clipShape(RoundedRectangle(cornerRadius: 14, style: .continuous))
                }
            }
            .frame(maxWidth: .infinity, maxHeight: .infinity)
            // Keep captions outside the native player's own controls in both color schemes.
            VStack(alignment: .leading, spacing: 4) {
                Text(model.loc("demo_channel"))
                    .font(DialbirdTheme.font(12, weight: .bold))
                    .foregroundStyle(theme.accentText)
                Text(model.loc("demo_summary"))
                    .font(DialbirdTheme.font(13))
                    .foregroundStyle(theme.textPrimary)
                    .lineLimit(2)
                ProgressView(value: elapsedSec, total: Self.clipDurationSeconds)
                    .tint(theme.accent)
            }
            .frame(maxWidth: .infinity, alignment: .leading)

            HStack(spacing: 12) {
                Text(model.loc("demo_clip"))
                    .font(DialbirdTheme.font(16, weight: .semibold))
                    .foregroundStyle(theme.textPrimary)
                    .lineLimit(1)
                Text(String(format: "00:%02lld / 00:15", Int64(min(Self.clipDurationSeconds, elapsedSec))))
                    .font(DialbirdTheme.font(13).monospacedDigit())
                    .foregroundStyle(theme.textMuted)
                Spacer()
                Button(model.loc("common_back")) {
                    stopPlayback()
                    onBack()
                }
                .buttonStyle(.bordered)

                let actionKey = isEnded ? "common_replay" : (isPlaying ? "common_pause" : "common_play")
                Button(model.loc(actionKey)) {
                    togglePlayPauseOrReplay()
                }
                .buttonStyle(.dialbirdPrimary)
                .tint(theme.accent)
            }
        }
        .onAppear {
            startPlayback()
        }
        .onDisappear {
            stopPlayback()
        }
        #if os(tvOS)
        .onPlayPauseCommand {
            togglePlayPauseOrReplay()
        }
        #endif
    }

    @ViewBuilder
    private func sunsetLakeCanvas(progress: Double) -> some View {
        Canvas { context, size in
            let w = size.width
            let h = size.height
            let horizonY = h * 0.58

            // Sunset sky gradient
            let skyRect = CGRect(x: 0, y: 0, width: w, height: horizonY)
            let skyGradient = Gradient(colors: [
                Color(red: 0.11, green: 0.12, blue: 0.28),
                Color(red: 0.45, green: 0.22, blue: 0.36),
                Color(red: 0.88, green: 0.43, blue: 0.24),
                Color(red: 0.98, green: 0.72, blue: 0.34),
            ])
            context.fill(
                Path(skyRect),
                with: .linearGradient(skyGradient, startPoint: CGPoint(x: w / 2, y: 0), endPoint: CGPoint(x: w / 2, y: horizonY))
            )

            // Setting sun
            let sunRadius = min(w, h) * 0.085
            let sunX = w * 0.52
            let sunY = horizonY - sunRadius * (0.85 - 0.55 * progress)
            let sunRect = CGRect(x: sunX - sunRadius, y: sunY - sunRadius, width: sunRadius * 2, height: sunRadius * 2)
            context.fill(Path(ellipseIn: sunRect), with: .color(Color(red: 1.0, green: 0.89, blue: 0.55)))

            // Mountain silhouette
            var mountains = Path()
            mountains.move(to: CGPoint(x: 0, y: horizonY))
            mountains.addLine(to: CGPoint(x: w * 0.16, y: horizonY - h * 0.18))
            mountains.addLine(to: CGPoint(x: w * 0.34, y: horizonY - h * 0.07))
            mountains.addLine(to: CGPoint(x: w * 0.52, y: horizonY - h * 0.22))
            mountains.addLine(to: CGPoint(x: w * 0.71, y: horizonY - h * 0.10))
            mountains.addLine(to: CGPoint(x: w * 0.87, y: horizonY - h * 0.19))
            mountains.addLine(to: CGPoint(x: w, y: horizonY - h * 0.06))
            mountains.addLine(to: CGPoint(x: w, y: horizonY))
            mountains.closeSubpath()
            context.fill(mountains, with: .color(Color(red: 0.13, green: 0.11, blue: 0.21)))

            // Mountain lake reflection
            let lakeRect = CGRect(x: 0, y: horizonY, width: w, height: h - horizonY)
            let lakeGradient = Gradient(colors: [
                Color(red: 0.72, green: 0.38, blue: 0.26),
                Color(red: 0.25, green: 0.17, blue: 0.30),
                Color(red: 0.07, green: 0.09, blue: 0.17),
            ])
            context.fill(
                Path(lakeRect),
                with: .linearGradient(lakeGradient, startPoint: CGPoint(x: w / 2, y: horizonY), endPoint: CGPoint(x: w / 2, y: h))
            )

            // Shimmering water ripples
            for i in 0..<8 {
                let frac = Double(i) / 8.0
                let ry = horizonY + (h - horizonY) * (0.08 + frac * 0.78)
                let rw = w * (0.28 - frac * 0.16)
                let drift = sin(progress * .pi * 6.0 + Double(i) * 1.1) * 14.0
                let ripple = CGRect(x: sunX - rw / 2 + drift, y: ry, width: rw, height: 2.5)
                context.fill(Path(roundedRect: ripple, cornerRadius: 2), with: .color(Color(red: 1.0, green: 0.80, blue: 0.45).opacity(0.35 - frac * 0.25)))
            }

            // Gliding birds across the sunset sky
            for b in 0..<4 {
                let offset = Double(b) * 0.14
                let bx = w * (0.12 + 0.76 * progress) - CGFloat(b) * 34
                let by = horizonY * (0.28 + 0.06 * Double(b)) + sin((progress + offset) * .pi * 4.0) * 10.0
                let flap = sin((progress * 18.0) + Double(b) * 1.7) * 5.0
                var bird = Path()
                bird.move(to: CGPoint(x: bx - 12, y: by + flap))
                bird.addQuadCurve(to: CGPoint(x: bx, y: by), control: CGPoint(x: bx - 6, y: by - 6))
                bird.addQuadCurve(to: CGPoint(x: bx + 12, y: by + flap), control: CGPoint(x: bx + 6, y: by - 6))
                context.stroke(bird, with: .color(Color(red: 0.10, green: 0.09, blue: 0.16)), lineWidth: 2.2)
            }
        }
    }

    private func startPlayback() {
        stopPlayback()
        elapsedSec = 0.0
        isEnded = false
        isPlaying = true
        if let url = Bundle.main.url(forResource: "dialbird-demo", withExtension: "mp4") {
            let player = AVPlayer(url: url)
            bundledPlayer = player
            timeObserver = player.addPeriodicTimeObserver(
                forInterval: CMTime(seconds: 0.25, preferredTimescale: 600), queue: .main
            ) { [weak player] time in
                Task { @MainActor in
                    guard let player, player === bundledPlayer, !isEnded else { return }
                    elapsedSec = DemoClipTimeline.position(time.seconds, previous: elapsedSec)
                }
            }
            player.play()
        } else {
            startClockTask()
        }
    }

    private func togglePlayPauseOrReplay() {
        if isEnded {
            elapsedSec = 0.0
            isEnded = false
            isPlaying = true
            bundledPlayer?.seek(to: .zero)
            bundledPlayer?.play()
            startClockTask()
        } else if isPlaying {
            isPlaying = false
            bundledPlayer?.pause()
            playbackTask?.cancel()
            playbackTask = nil
        } else {
            isPlaying = true
            bundledPlayer?.play()
            startClockTask()
        }
    }

    private func startClockTask() {
        guard bundledPlayer == nil else { return }
        playbackTask?.cancel()
        fallbackStart = ProcessInfo.processInfo.systemUptime - elapsedSec
        playbackTask = Task { @MainActor in
            while !Task.isCancelled && isPlaying {
                try? await Task.sleep(for: .milliseconds(250))
                guard !Task.isCancelled && isPlaying else { break }
                elapsedSec = DemoClipTimeline.fallbackPosition(
                    start: fallbackStart, now: ProcessInfo.processInfo.systemUptime
                )
                if elapsedSec >= Self.clipDurationSeconds {
                    isPlaying = false
                    isEnded = true
                    bundledPlayer?.pause()
                    break
                }
            }
        }
    }

    private func stopPlayback() {
        playbackTask?.cancel()
        playbackTask = nil
        if let timeObserver {
            bundledPlayer?.removeTimeObserver(timeObserver)
            self.timeObserver = nil
        }
        bundledPlayer?.pause()
        bundledPlayer = nil
    }
}
