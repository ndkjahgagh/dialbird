import SwiftUI
import DialbirdCore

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
        modules.plex || modules.jellyfin || modules.iptvLive || modules.iptvVod
    }

    static func resolveSteps(modules: EnabledAppModules) -> [AppleOnboardingStepKind] {
        var steps: [AppleOnboardingStepKind] = [.welcomeLanguage, .modules]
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

    @State private var stepIndex = 0
    @State private var draftModules = EnabledAppModules(
        iptvLive: true,
        sportsHub: true,
        dvrRecordings: true,
        iptvVod: false,
        plex: false,
        jellyfin: false,
        pinPlexRail: false
    )
    @State private var moduleValidationError = ""

    @State private var sourceName = "IPTV"
    @State private var selectedType: SourceType = .xtream
    @State private var xtreamUrl = ""
    @State private var xtreamUser = ""
    @State private var xtreamPass = ""
    @State private var m3uUrl = ""
    @State private var sourceValidationError = ""
    @State private var discoveredTvs: [DiscoveredCloneTv] = []
    @State private var selectedCloneTv: DiscoveredCloneTv?
    @State private var clonePin = ""
    @State private var cloneFingerprint = ""
    @State private var cloneStatus = ""
    @State private var isWorking = false

    @State private var jfUrl = ""
    @State private var jfUser = ""
    @State private var jfPass = ""

    private var languages: [(tag: String, label: String)] {
        [
            ("", model.loc("common_system_default")),
            ("en", "English"),
            ("es", "Español"),
            ("fr", "Français"),
            ("de", "Deutsch"),
            ("it", "Italiano"),
            ("pt-BR", "Português (Brasil)"),
            ("nl", "Nederlands"),
            ("pl", "Polski"),
            ("tr", "Türkçe"),
            ("sv", "Svenska"),
            ("el", "Ελληνικά"),
            ("uk", "Українська"),
            ("ru", "Русский"),
            ("zh-Hans", "简体中文"),
            ("ja", "日本語"),
            ("ko", "한국어"),
            ("hi", "हिन्दी"),
            ("ar", "العربية"),
        ]
    }

    var body: some View {
        let st = model.uiState
        let steps = AppleOnboardingPlanner.resolveSteps(modules: draftModules)
        let clampedIdx = min(max(0, stepIndex), max(0, steps.count - 1))
        let currentStep = steps[clampedIdx]

        ZStack {
            theme.canvas.opacity(0.96).ignoresSafeArea()
            ScrollView {
                DialbirdSurfaceCard(padding: 24) {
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
                            }
                            Spacer()
                            if clampedIdx < steps.count - 1 {
                                Button(model.loc("common_continue")) {
                                    advance(from: currentStep, currentIndex: clampedIdx, totalSteps: steps.count)
                                }
                                .buttonStyle(.borderedProminent)
                                .tint(theme.accent)
                            } else {
                                Button(model.loc("onboarding_finish_setup")) {
                                    model.setEnabledAppModules(draftModules)
                                    model.store.finishOnboarding()
                                }
                                .buttonStyle(.borderedProminent)
                                .tint(theme.accent)
                            }
                        }
                    }
                }
                .frame(maxWidth: 740)
                .padding(24)
            }
        }
        .onAppear {
            if st.modulesConfigured {
                draftModules = st.enabledModules
            }
            let stepsCount = AppleOnboardingPlanner.resolveSteps(modules: draftModules).count
            stepIndex = min(max(0, Int(st.onboardingInitialStep)), max(0, stepsCount - 1))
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
                ForEach(languages, id: \.tag) { lang in
                    Button {
                        model.store.setAppLanguage(tag: lang.tag)
                    } label: {
                        DialbirdPill(title: lang.label, isSelected: st.appLanguageTag == lang.tag)
                    }
                    .buttonStyle(.plain)
                }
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
                draftModules = EnabledAppModules(
                    iptvLive: draftModules.iptvLive,
                    sportsHub: draftModules.sportsHub,
                    dvrRecordings: draftModules.dvrRecordings,
                    iptvVod: draftModules.iptvVod,
                    plex: !draftModules.plex,
                    jellyfin: draftModules.jellyfin,
                    pinPlexRail: draftModules.pinPlexRail
                )
                moduleValidationError = ""
            }

            moduleChoiceCard(
                title: model.loc("onboarding_modules_jellyfin_title"),
                subtitle: model.loc("onboarding_modules_jellyfin_subtitle"),
                selected: draftModules.jellyfin,
                icon: "server.rack"
            ) {
                draftModules = EnabledAppModules(
                    iptvLive: draftModules.iptvLive,
                    sportsHub: draftModules.sportsHub,
                    dvrRecordings: draftModules.dvrRecordings,
                    iptvVod: draftModules.iptvVod,
                    plex: draftModules.plex,
                    jellyfin: !draftModules.jellyfin,
                    pinPlexRail: draftModules.pinPlexRail
                )
                moduleValidationError = ""
            }

            moduleChoiceCard(
                title: model.loc("onboarding_modules_iptv_live_title"),
                subtitle: model.loc("onboarding_modules_iptv_live_subtitle"),
                selected: draftModules.iptvLive,
                icon: "tv.fill"
            ) {
                let nextLive = !draftModules.iptvLive
                draftModules = EnabledAppModules(
                    iptvLive: nextLive,
                    sportsHub: nextLive ? draftModules.sportsHub : false,
                    dvrRecordings: nextLive ? draftModules.dvrRecordings : false,
                    iptvVod: draftModules.iptvVod,
                    plex: draftModules.plex,
                    jellyfin: draftModules.jellyfin,
                    pinPlexRail: draftModules.pinPlexRail
                )
                moduleValidationError = ""
            }

            if draftModules.iptvLive {
                HStack(spacing: 10) {
                    moduleChoiceCard(
                        title: model.loc("onboarding_modules_sports_title"),
                        subtitle: model.loc("onboarding_modules_sports_subtitle"),
                        selected: draftModules.sportsHub,
                        icon: "sportscourt.fill"
                    ) {
                        draftModules = EnabledAppModules(
                            iptvLive: draftModules.iptvLive,
                            sportsHub: !draftModules.sportsHub,
                            dvrRecordings: draftModules.dvrRecordings,
                            iptvVod: draftModules.iptvVod,
                            plex: draftModules.plex,
                            jellyfin: draftModules.jellyfin,
                            pinPlexRail: draftModules.pinPlexRail
                        )
                    }

                    moduleChoiceCard(
                        title: model.loc("onboarding_modules_dvr_title"),
                        subtitle: model.loc("onboarding_modules_dvr_subtitle"),
                        selected: draftModules.dvrRecordings,
                        icon: "record.circle"
                    ) {
                        draftModules = EnabledAppModules(
                            iptvLive: draftModules.iptvLive,
                            sportsHub: draftModules.sportsHub,
                            dvrRecordings: !draftModules.dvrRecordings,
                            iptvVod: draftModules.iptvVod,
                            plex: draftModules.plex,
                            jellyfin: draftModules.jellyfin,
                            pinPlexRail: draftModules.pinPlexRail
                        )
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
                draftModules = EnabledAppModules(
                    iptvLive: draftModules.iptvLive,
                    sportsHub: draftModules.sportsHub,
                    dvrRecordings: draftModules.dvrRecordings,
                    iptvVod: !draftModules.iptvVod,
                    plex: draftModules.plex,
                    jellyfin: draftModules.jellyfin,
                    pinPlexRail: draftModules.pinPlexRail
                )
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
        .buttonStyle(.plain)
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
                TextField("http://jellyfin.local:8096", text: $jfUrl)
                    .dialbirdTextFieldStyle()
                    .autocorrectionDisabled()
                TextField(model.loc("source_field_username"), text: $jfUser)
                    .dialbirdTextFieldStyle()
                    .autocorrectionDisabled()
                SecureField(model.loc("source_field_password"), text: $jfPass)
                    .dialbirdTextFieldStyle()
                HStack(spacing: 10) {
                    Button(model.loc("settings_jellyfin_sign_in_btn")) {
                        model.store.signInJellyfinWithPassword(rawServerUrl: jfUrl, username: jfUser, password: jfPass)
                    }
                    .buttonStyle(.borderedProminent)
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
                TextField(model.loc("source_field_server_url"), text: $xtreamUrl)
                    .dialbirdTextFieldStyle()
                    .autocorrectionDisabled()
                TextField(model.loc("source_field_username"), text: $xtreamUser)
                    .dialbirdTextFieldStyle()
                    .autocorrectionDisabled()
                SecureField(model.loc("source_field_password"), text: $xtreamPass)
                    .dialbirdTextFieldStyle()
            } else {
                TextField(model.loc("source_field_playlist_url"), text: $m3uUrl)
                    .dialbirdTextFieldStyle()
                    .autocorrectionDisabled()
            }

            if !sourceValidationError.isEmpty {
                Text(sourceValidationError)
                    .font(DialbirdTheme.font(12, weight: .medium))
                    .foregroundStyle(theme.error)
            }

            Button(model.loc("source_save_and_sync")) {
                saveInitialSource()
            }
            .buttonStyle(.borderedProminent)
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

                ForEach(discoveredTvs, id: \.hostIp) { tv in
                    Button {
                        selectedCloneTv = tv
                        cloneFingerprint = ""
                        cloneStatus = ""
                    } label: {
                        DialbirdPill(
                            title: "\(tv.deviceLabel) (\(tv.hostIp):\(tv.port))",
                            isSelected: selectedCloneTv?.hostIp == tv.hostIp
                        )
                    }
                    .buttonStyle(.plain)
                }

                if let tv = selectedCloneTv {
                    TextField(model.loc("tv_clone_pin_label"), text: $clonePin)
                        .dialbirdTextFieldStyle()
                    TextField(model.loc("tv_clone_fp_label"), text: $cloneFingerprint)
                        .dialbirdTextFieldStyle()
                    Button(model.loc("tv_clone_import_btn")) {
                        pullClone(from: tv)
                    }
                    .buttonStyle(.borderedProminent)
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
                    .buttonStyle(.plain)
                }
            }

            if draftModules.effectiveSports {
                Divider().overlay(theme.cardDivider)

                Text(model.loc("onboarding_title_local_stations"))
                    .font(DialbirdTheme.font(16, weight: .semibold))
                    .foregroundStyle(theme.textPrimary)
                ScrollView(.horizontal, showsIndicators: false) {
                    HStack(spacing: 8) {
                        ForEach(st.availableRegions, id: \.self) { region in
                            Button {
                                model.store.toggleRegionSelection(region: region)
                            } label: {
                                DialbirdPill(title: region, isSelected: st.selectedRegions.contains(region))
                            }
                            .buttonStyle(.plain)
                        }
                    }
                }
            }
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
                Text("\(model.pluralLoc("sources", count: st.sources.count)) · \(model.pluralLoc("channels", count: st.visibleChannels.count))")
                    .font(DialbirdTheme.font(13, weight: .semibold))
                    .foregroundStyle(theme.accentText)
            }
        }
    }

    private func saveInitialSource() {
        sourceValidationError = ""
        if selectedType == .xtream {
            let cleanUrl = xtreamUrl.trimmingCharacters(in: .whitespacesAndNewlines)
            let cleanUser = xtreamUser.trimmingCharacters(in: .whitespacesAndNewlines)
            guard let parsed = URL(string: cleanUrl),
                  let scheme = parsed.scheme?.lowercased(),
                  (scheme == "http" || scheme == "https"),
                  !(parsed.host ?? "").isEmpty,
                  !cleanUser.isEmpty,
                  !xtreamPass.isEmpty else {
                sourceValidationError = model.loc("err_source_change_failed")
                return
            }
        } else {
            let cleanUrl = m3uUrl.trimmingCharacters(in: .whitespacesAndNewlines)
            guard let parsed = URL(string: cleanUrl),
                  let scheme = parsed.scheme?.lowercased(),
                  (scheme == "http" || scheme == "https"),
                  !(parsed.host ?? "").isEmpty else {
                sourceValidationError = model.loc("err_source_change_failed")
                return
            }
        }

        let id = UUID().uuidString.lowercased()
        let src = AppleModelBuilders.shared.makePlaylistSource(
            id: id,
            name: sourceName.isEmpty ? "IPTV" : sourceName,
            sourceType: selectedType.name,
            classificationMode: ClassificationMode.rawProviderSmartFilter.name,
            priority: Int32(model.uiState.sources.count),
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
            sharedConnectionAccount: ""
        )
        model.store.saveSourceAndSync(source: src, secrets: secrets) { _ in KotlinUnit() }
        stepIndex += 1
    }

    private func scanLanCloneTvs() {
        isWorking = true
        Task {
            discoveredTvs = (try? await model.store.discoverLanCloneTvs()) ?? []
            isWorking = false
        }
    }

    private func pullClone(from tv: DiscoveredCloneTv) {
        let trimmedFp = cloneFingerprint.trimmingCharacters(in: .whitespacesAndNewlines)
        let cleanPin = clonePin.trimmingCharacters(in: .whitespacesAndNewlines)
        isWorking = true
        Task {
            do {
                if trimmedFp.isEmpty {
                    let probed = try await model.store.probeLanCloneFingerprint(host: tv.hostIp, port: tv.port)
                    cloneFingerprint = probed
                    cloneStatus = model.loc("onboarding_clone_confirm_fp")
                    isWorking = false
                    return
                }
                let msg = try await model.store.pullLanCloneAndImport(
                    host: tv.hostIp,
                    port: tv.port,
                    pin: cleanPin,
                    expectedFingerprintPrefix: trimmedFp
                )
                cloneStatus = msg
            } catch {
                cloneStatus = error.localizedDescription
            }
            isWorking = false
        }
    }
}
