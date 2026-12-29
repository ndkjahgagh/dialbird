import SwiftUI
import DialbirdCore

/// Single modal sheet router collapsing 17 chained `.sheet(isPresented:)` modifiers (`A-MOD-1`, Xcode 26 type-check safety).
enum SettingsSheetRoute: String, Identifiable {
    case sources
    case country
    case smb
    case companion
    case parental
    case backup
    case licenses
    case privacy
    case jellyfin
    case plexAuth
    case plexSmb
    case plexHome
    case profilesManage
    case userSync
    case tmdb
    case providerHealth
    case channelGrouping

    var id: String { rawValue }

    var isMutationRestrictedSheet: Bool {
        switch self {
        case .privacy, .licenses, .parental:
            return false
        default:
            return true
        }
    }
}

struct AppleStorageSummary: Equatable {
    let databaseBytes: Int64
    let cacheBytes: Int64
    let freelistBytes: Int64
}

struct SettingsView: View {
    @Environment(AppModel.self) var model
    @Environment(\.dialbirdTheme) var theme

    @State var activeSheet: SettingsSheetRoute?
    @State var showPlexDisconnectConfirm = false
    @State var showDemoSheet = false
    @State var kidsUnlockPinInput = ""
    @State var kidsUnlockPinError = ""
    @State var selectedDiagChannelId = ""
    @State var dummyEpgFallbackEnabled = false
    @State var storageSummary: AppleStorageSummary?
    @State var storageMaintenanceBusy = false
    @State var storageActionMessage = ""

    var languages: [DialbirdLocaleOption] {
        DialbirdLocales.options(systemDefaultLabel: model.loc("common_system_default"))
    }

    static let manualTimezones: [(id: String, key: String)] = [
        ("America/New_York", "settings_tz_eastern"),
        ("America/Chicago", "settings_tz_central"),
        ("America/Denver", "settings_tz_mountain"),
        ("America/Los_Angeles", "settings_tz_pacific"),
        ("America/Anchorage", "settings_tz_alaska"),
        ("Pacific/Honolulu", "settings_tz_hawaii"),
        ("America/Mexico_City", "settings_tz_mexico_city"),
        ("America/Sao_Paulo", "settings_tz_sao_paulo"),
        ("Europe/London", "settings_tz_uk_utc"),
        ("Europe/Madrid", "settings_tz_madrid"),
        ("Europe/Paris", "settings_tz_paris"),
        ("Asia/Riyadh", "settings_tz_riyadh"),
        ("Asia/Dubai", "settings_tz_dubai"),
        ("Asia/Kolkata", "settings_tz_india_ist"),
        ("Asia/Shanghai", "settings_tz_china_cst"),
    ]

    enum AppleAppearanceChoice: String, CaseIterable, Identifiable {
        case light
        case dark
        case auto

        var id: String { rawValue }
    }

    static func formatMinuteOfDay(_ rawMinute: Int, use24Hour: Bool, locale: Locale = .current) -> String {
        let normalized = ((rawMinute % 1440) + 1440) % 1440
        return RecurringRuleFormat.clock(normalized, use24Hour: use24Hour, locale: locale)
    }

    var body: some View {
        // A-PERF-1: Subscribe strictly to settingsSlice instead of monolithic `uiState`.
        let _ = model.settingsSlice
        let st = model.currentState
        let mods = st.enabledModules
        let sourcesTitle = model.pluralLoc("sources", count: st.sources.count)

        ScrollView {
            LazyVStack(alignment: .leading, spacing: 18) {
                Text(model.loc("nav_settings"))
                    .font(DialbirdTheme.font(26, weight: .bold))
                    .foregroundStyle(theme.textPrimary)

                profilesOrKidsCard(st)

                modulesCard(st)

                if mods.plex {
                    plexAvCard(st)
                }

                if mods.iptvLive || mods.iptvVod || mods.jellyfin {
                    sourcesAndServicesCard(st, sourcesTitle: sourcesTitle)
                }

                userSyncCard(st)

                if mods.effectiveDvr {
                    dvrSettingsCard(st)
                }

                if mods.hasAnyVod || !st.vodDownloads.isEmpty {
                    offlineStorageCard(st)
                }

                appearanceAndLanguageCard(st)

                playbackSettingsCard(st)

                audioSettingsCard(st)

                captionsStyleCard(st)

                guideAndTimezoneCard(st)

                syncAndStorageMaintenanceCard(st)

                if !st.isMutationRestricted {
                    diagnosticsCard(st)
                }

                securityAndAboutCard(st)
            }
            .padding(20)
        }
        .onAppear {
            dummyEpgFallbackEnabled = model.store.isDummyEpgFallbackEnabled()
        }
        .task(id: st.isMutationRestricted) {
            if !st.isMutationRestricted, let b = try? await model.store.measureStorageBreakdown() {
                storageSummary = AppleStorageSummary(
                    databaseBytes: b.databaseBytes,
                    cacheBytes: b.artworkCacheBytes + b.playbackCacheBytes,
                    freelistBytes: b.freelistBytes
                )
            } else {
                storageSummary = nil
            }
        }
        .onChange(of: st.isMutationRestricted, initial: true) { _, restricted in
            if restricted {
                dismissRestrictedMutationSheets(state: model.currentState)
            }
        }
        .onChange(of: st.isKidsModeRestricted, initial: true) { _, kidsRestricted in
            if kidsRestricted {
                dismissRestrictedMutationSheets(state: model.currentState)
            }
        }
        .sheet(item: $activeSheet) { route in
            sheetContent(for: route)
        }
        .fullScreenCover(isPresented: $showDemoSheet) {
            DialbirdLocalDemoView(onExit: { showDemoSheet = false })
        }
        .alert(model.loc("settings_plex_disconnect_title"), isPresented: $showPlexDisconnectConfirm) {
            Button(model.loc("settings_plex_disconnect_btn"), role: .destructive) {
                model.disconnectPlex()
            }
            Button(model.loc("common_cancel"), role: .cancel) {}
        } message: {
            Text(model.loc("settings_plex_disconnect_body"))
        }
    }

    @ViewBuilder
    private func sheetContent(for route: SettingsSheetRoute) -> some View {
        switch route {
        case .sources: SourcesManagerSheet()
        case .country: CountryFilterSheet()
        case .smb: SmbDvrSheet()
        case .companion: CompanionPairingSheet()
        case .parental: ParentalSheet()
        case .backup: BackupAndCloneSheet()
        case .privacy: ApplePrivacyPolicySheet()
        case .licenses: LicensesSheet()
        case .jellyfin: JellyfinAuthSheet()
        case .plexAuth: PlexAuthSettingsSheet()
        case .plexSmb: PlexSmbSettingsSheet()
        case .plexHome: PlexHomeSwitchSheet()
        case .profilesManage: ProfilePickerSheet(initialManageMode: true)
        case .userSync: UserSyncSheet()
        case .tmdb: TmdbSettingsSheet()
        case .providerHealth: ProviderHealthSheet()
        case .channelGrouping: ChannelGroupingSheet()
        }
    }

    private func dismissRestrictedMutationSheets(state st: MainUiState) {
        if st.isMutationRestricted {
            if let route = activeSheet, route.isMutationRestrictedSheet {
                activeSheet = nil
            }
            showPlexDisconnectConfirm = false
            showDemoSheet = false
        }
        if st.isKidsModeRestricted, activeSheet == .parental {
            activeSheet = nil
        }
    }

    @ViewBuilder
    func settingsCard<Content: View>(_ title: String, @ViewBuilder content: @escaping () -> Content) -> some View {
        DialbirdSurfaceCard(padding: 16) {
            VStack(alignment: .leading, spacing: 12) {
                Text(title)
                    .font(DialbirdTheme.font(16, weight: .bold))
                    .foregroundStyle(theme.accentText)
                content()
            }
            .frame(maxWidth: .infinity, alignment: .leading)
        }
    }

    @ViewBuilder
    func scheduleTimeControlRow(
        label: String,
        onStep: @escaping (Int) -> Void
    ) -> some View {
        HStack(spacing: 12) {
            Text(label)
                .font(DialbirdTheme.font(13, weight: .semibold).monospacedDigit())
                .foregroundStyle(theme.textPrimary)
                .lineLimit(2)
            Spacer(minLength: 8)
            HStack(spacing: 8) {
                Button {
                    onStep(-30)
                } label: {
                    DialbirdPill(title: model.loc("settings_step_minus_30m"), isSelected: false)
                }
                .buttonStyle(.dialbirdPillFocus)
                .accessibilityLabel(Text("\(label), \(model.loc("settings_step_minus_30m"))"))
                Button {
                    onStep(30)
                } label: {
                    DialbirdPill(title: model.loc("settings_step_plus_30m"), isSelected: false)
                }
                .buttonStyle(.dialbirdPillFocus)
                .accessibilityLabel(Text("\(label), \(model.loc("settings_step_plus_30m"))"))
            }
        }
    }

    @ViewBuilder
    func actionRow(title: String, subtitle: String, button: String, action: @escaping () -> Void) -> some View {
        HStack(spacing: 12) {
            VStack(alignment: .leading, spacing: 2) {
                Text(title).font(DialbirdTheme.font(14, weight: .semibold)).foregroundStyle(theme.textPrimary)
                Text(subtitle).font(DialbirdTheme.font(12)).foregroundStyle(theme.textMuted).lineLimit(2)
            }
            Spacer()
            Button(button, action: action)
                .buttonStyle(.bordered)
        }
    }
}

/// M216: In-app privacy policy sheet (App Store Guideline 5.1.1(i)) supporting both iOS (with web link) and tvOS.
struct ApplePrivacyPolicySheet: View {
    @Environment(AppModel.self) private var model
    @Environment(\.dismiss) private var dismiss

    var body: some View {
        let policyUrlString = model.loc("privacy_policy_url")
        NavigationStack {
            ScrollView {
                VStack(alignment: .leading, spacing: 14) {
                    Text(model.loc("settings_privacy_effective"))
                        .font(.caption)
                        .foregroundStyle(.secondary)

                    policySection("settings_privacy_h1", "settings_privacy_b1")
                    policySection("settings_privacy_h2", "settings_privacy_b2")
                    policySection("settings_privacy_h3", "settings_privacy_b3")
                    policySection("settings_privacy_h4", "settings_privacy_b4")
                    policySection("settings_privacy_h5", "settings_privacy_b5")
                    Text(model.loc("settings_privacy_b6"))
                        .font(.footnote)
                        .foregroundStyle(.secondary)

                    Divider()

                    #if os(tvOS)
                    Text(model.loc("settings_privacy_browser_unavailable"))
                        .font(.footnote)
                        .foregroundStyle(.secondary)
                    Text(policyUrlString)
                        .font(.footnote.monospaced())
                        .foregroundStyle(.primary)
                        .focusable()
                    #else
                    if let url = URL(string: policyUrlString) {
                        Link(model.loc("settings_privacy_open_public"), destination: url)
                            .buttonStyle(.dialbirdPrimary)
                    } else {
                        Text(policyUrlString)
                            .font(.footnote.monospaced())
                    }
                    #endif
                }
                .padding(20)
            }
            .navigationTitle(model.loc("settings_privacy_title"))
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button(model.loc("common_close")) { dismiss() }
                }
            }
        }
    }

    @ViewBuilder
    private func policySection(_ headingKey: String, _ bodyKey: String) -> some View {
        VStack(alignment: .leading, spacing: 4) {
            Text(model.loc(headingKey))
                .font(.headline)
            Text(model.loc(bodyKey))
                .font(.footnote)
                .foregroundStyle(.secondary)
        }
        #if os(tvOS)
        .accessibilityElement(children: .combine)
        .focusable()
        #endif
    }
}
