import SwiftUI
import DialbirdCore

struct OnboardingView: View {
    @Environment(AppModel.self) private var model
    @Environment(\.dialbirdTheme) private var theme

    @State private var step = 0
    @State private var sourceName = "IPTV"
    @State private var selectedType: SourceType = .xtream
    @State private var xtreamUrl = ""
    @State private var xtreamUser = ""
    @State private var xtreamPass = ""
    @State private var m3uUrl = ""
    @State private var discoveredTvs: [DiscoveredCloneTv] = []
    @State private var selectedCloneTv: DiscoveredCloneTv?
    @State private var clonePin = ""
    @State private var cloneFingerprint = ""
    @State private var cloneStatus = ""
    @State private var isWorking = false

    var body: some View {
        let st = model.uiState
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
                                Text(model.loc("onboarding_step_indicator", Int64(step + 1), Int64(3)))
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

                        if step == 0 {
                            sourceAndCloneStep
                        } else if step == 1 {
                            countryAndSportsStep(st)
                        } else {
                            readyStep(st)
                        }

                        HStack {
                            if step > 0 {
                                Button(model.loc("common_back")) {
                                    step -= 1
                                }
                                .buttonStyle(.bordered)
                            }
                            Spacer()
                            if step < 2 {
                                Button(model.loc("common_continue")) {
                                    step += 1
                                }
                                .buttonStyle(.borderedProminent)
                                .tint(theme.accent)
                            } else {
                                Button(model.loc("onboarding_finish_setup")) {
                                    model.store.finishOnboarding()
                                }
                                .buttonStyle(.borderedProminent)
                                .tint(theme.accent)
                            }
                        }
                    }
                }
                .frame(maxWidth: 720)
                .padding(24)
            }
        }
        .onAppear {
            step = Int(model.uiState.onboardingInitialStep)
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
                .textFieldStyle(.roundedBorder)

            if selectedType == .xtream {
                TextField(model.loc("source_field_server_url"), text: $xtreamUrl)
                    .textFieldStyle(.roundedBorder)
                    .autocorrectionDisabled()
                TextField(model.loc("source_field_username"), text: $xtreamUser)
                    .textFieldStyle(.roundedBorder)
                    .autocorrectionDisabled()
                SecureField(model.loc("source_field_password"), text: $xtreamPass)
                    .textFieldStyle(.roundedBorder)
            } else {
                TextField(model.loc("source_field_playlist_url"), text: $m3uUrl)
                    .textFieldStyle(.roundedBorder)
                    .autocorrectionDisabled()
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
                        .textFieldStyle(.roundedBorder)
                    TextField(model.loc("tv_clone_fp_label"), text: $cloneFingerprint)
                        .textFieldStyle(.roundedBorder)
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

    @ViewBuilder
    private func readyStep(_ st: MainUiState) -> some View {
        VStack(alignment: .leading, spacing: 10) {
            Text(model.loc("onboarding_welcome_heading"))
                .font(DialbirdTheme.font(18, weight: .bold))
                .foregroundStyle(theme.textPrimary)
            Text(model.syncStatusText)
                .font(DialbirdTheme.font(14))
                .foregroundStyle(theme.textMuted)
            Text("\(st.sources.count) · \(st.visibleChannels.count)")
                .font(DialbirdTheme.font(13, weight: .semibold))
                .foregroundStyle(theme.accentText)
        }
    }

    private func saveInitialSource() {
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
            includedGroupsJson: nil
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
            dispatcharrApiToken: ""
        )
        model.store.saveSourceAndSync(source: src, secrets: secrets) { _ in }
        step = 1
    }

    private func scanLanCloneTvs() {
        isWorking = true
        Task {
            discoveredTvs = (try? await model.store.discoverLanCloneTvs()) ?? []
            isWorking = false
        }
    }

    private func pullClone(from tv: DiscoveredCloneTv) {
        isWorking = true
        Task {
            do {
                var fp = cloneFingerprint.trimmingCharacters(in: .whitespacesAndNewlines)
                if fp.isEmpty {
                    fp = try await model.store.probeLanCloneFingerprint(host: tv.hostIp, port: tv.port)
                    cloneFingerprint = fp
                }
                let msg = try await model.store.pullLanCloneAndImport(
                    host: tv.hostIp,
                    port: tv.port,
                    pin: clonePin.trimmingCharacters(in: .whitespacesAndNewlines),
                    expectedFingerprintPrefix: fp
                )
                cloneStatus = msg
            } catch {
                cloneStatus = error.localizedDescription
            }
            isWorking = false
        }
    }
}
