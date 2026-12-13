import SwiftUI
import DialbirdCore

struct AppleNavItem: Equatable {
    let section: NavSection
    let titleKey: String
    let icon: String
}

enum AppleNavPolicy {
    static func visibleSections(for st: MainUiState) -> [AppleNavItem] {
        visibleSections(
            modules: st.enabledModules,
            showOnDemandTab: st.showOnDemandTab,
            isMultiViewSupported: st.multiViewBudget.isMultiViewSupported
        )
    }

    static func visibleSections(
        modules mods: EnabledAppModules,
        showOnDemandTab: Bool,
        isMultiViewSupported: Bool = true
    ) -> [AppleNavItem] {
        var list: [AppleNavItem] = []
        if mods.iptvLive || mods.hasAnyVod {
            list.append(AppleNavItem(section: .home, titleKey: "nav_home", icon: "house.fill"))
        }
        if mods.iptvLive {
            list.append(AppleNavItem(section: .tvGuide, titleKey: "nav_tv_guide", icon: "tv.fill"))
            list.append(AppleNavItem(section: .favorites, titleKey: "nav_favorites", icon: "star.fill"))
            list.append(AppleNavItem(section: .allChannels, titleKey: "nav_all_channels", icon: "list.bullet"))
            if isMultiViewSupported {
                list.append(AppleNavItem(section: .multiView, titleKey: "nav_multi_view", icon: "square.grid.2x2.fill"))
            }
        }
        if mods.effectiveSports {
            list.append(AppleNavItem(section: .sports, titleKey: "nav_sports", icon: "sportscourt.fill"))
        }
        if mods.effectiveDvr {
            list.append(AppleNavItem(section: .recordings, titleKey: "nav_recordings", icon: "record.circle"))
        }
        if showOnDemandTab && mods.hasAnyVod {
            let promotePlex = mods.isPlexOnly || (mods.pinPlexRail && mods.plex)
            list.append(
                AppleNavItem(
                    section: .vodLibrary,
                    titleKey: promotePlex ? "plex_label" : "nav_on_demand",
                    icon: promotePlex ? "play.rectangle.on.rectangle.fill" : "film.stack.fill"
                )
            )
        }
        list.append(AppleNavItem(section: .settings, titleKey: "nav_settings", icon: "gearshape.fill"))
        return list
    }

    static func compactTabItems(for st: MainUiState) -> [AppleNavItem] {
        let mods = st.enabledModules
        var list: [AppleNavItem] = []
        if mods.iptvLive || mods.hasAnyVod {
            list.append(AppleNavItem(section: .home, titleKey: "nav_home", icon: "house.fill"))
        }
        if mods.iptvLive {
            list.append(AppleNavItem(section: .tvGuide, titleKey: "nav_tv_guide", icon: "tv.fill"))
            if st.multiViewBudget.isMultiViewSupported {
                list.append(AppleNavItem(section: .multiView, titleKey: "nav_multi_view", icon: "square.grid.2x2.fill"))
            }
        }
        if mods.effectiveSports {
            list.append(AppleNavItem(section: .sports, titleKey: "nav_sports", icon: "sportscourt.fill"))
        }
        if mods.effectiveDvr {
            list.append(AppleNavItem(section: .recordings, titleKey: "nav_recordings", icon: "record.circle"))
        }
        if st.showOnDemandTab && mods.hasAnyVod {
            let promotePlex = mods.isPlexOnly || (mods.pinPlexRail && mods.plex)
            list.append(
                AppleNavItem(
                    section: .vodLibrary,
                    titleKey: promotePlex ? "plex_label" : "nav_on_demand",
                    icon: promotePlex ? "play.rectangle.on.rectangle.fill" : "film.stack.fill"
                )
            )
        }
        list.append(AppleNavItem(section: .settings, titleKey: "nav_settings", icon: "gearshape.fill"))
        return list
    }
}

struct HybridRootView: View {
    @Environment(AppModel.self) private var model
    @Environment(\.colorScheme) private var systemScheme
    @Environment(\.horizontalSizeClass) private var hSizeClass
    @State private var railCollapsed = false

    private var theme: DialbirdTheme {
        let st = model.uiState
        return DialbirdTheme.resolve(
            mode: st.themeMode,
            systemScheme: systemScheme,
            lightStartMin: st.themeLightStartMin,
            darkStartMin: st.themeDarkStartMin,
            isTv: st.isTvDevice
        )
    }

    private var useCompactBottomTabs: Bool {
        #if os(tvOS)
        return false
        #else
        return hSizeClass == .compact
        #endif
    }

    var body: some View {
        let st = model.uiState
        ZStack(alignment: .bottom) {
            theme.canvas.ignoresSafeArea()

            if st.showOnboardingOverlay {
                OnboardingView()
                    .transition(.opacity)
            } else if st.singlePlayer.isSinglePlayerOpen {
                PlayerOverlayView()
            } else if useCompactBottomTabs {
                compactPhoneShell(st)
            } else {
                railDesktopTvShell(st)
            }

            VStack(spacing: 10) {
                if st.enabledModules.iptvLive, let banner = st.activeReminderBanner {
                    reminderBannerView(banner)
                }
                if st.enabledModules.effectiveSports, let alert = st.activeScoreAlert {
                    scoreAlertBannerView(alert)
                }
                if let toast = model.toastState {
                    toastView(toast)
                }
            }
            .padding(.horizontal, 20)
            .padding(.bottom, useCompactBottomTabs && !st.singlePlayer.isSinglePlayerOpen && !st.showOnboardingOverlay ? 68 : 24)
        }
        .environment(\.dialbirdTheme, theme)
        .environment(\.locale, model.activeLocale)
        .environment(\.layoutDirection, model.activeLayoutDirection)
        .preferredColorScheme(st.themeMode == .system ? nil : (theme.isDark ? .dark : .light))
        .sheet(isPresented: Binding(
            get: { st.showProfilePicker },
            set: { if !$0 { model.dismissProfilePicker() } }
        )) {
            ProfilePickerSheet()
                .environment(model)
                .environment(\.locale, model.activeLocale)
                .environment(\.layoutDirection, model.activeLayoutDirection)
        }
    }

    @ViewBuilder
    private func railDesktopTvShell(_ st: MainUiState) -> some View {
        HStack(spacing: 0) {
            navigationRail(st)
            Divider().overlay(theme.cardDivider)
            activeSectionContent(st)
                .frame(maxWidth: .infinity, maxHeight: .infinity)
        }
    }

    @ViewBuilder
    private func navigationRail(_ st: MainUiState) -> some View {
        VStack(alignment: .leading, spacing: 6) {
            HStack(spacing: 10) {
                Button {
                    withAnimation(.easeInOut(duration: 0.18)) {
                        railCollapsed.toggle()
                    }
                } label: {
                    HStack(spacing: 8) {
                        Image("DialbirdMark")
                            .resizable()
                            .scaledToFit()
                            .frame(width: 28, height: 28)
                            .clipShape(RoundedRectangle(cornerRadius: 7, style: .continuous))
                        if !railCollapsed {
                            Text("Dialbird")
                                .font(DialbirdTheme.font(18, weight: .bold))
                                .foregroundStyle(theme.textPrimary)
                        }
                    }
                }
                .buttonStyle(.dialbirdFocus(cornerRadius: 10))
            }
            .padding(.horizontal, railCollapsed ? 10 : 14)
            .padding(.top, 14)
            .padding(.bottom, 10)

            ScrollView {
                VStack(alignment: .leading, spacing: 4) {
                    ForEach(visibleNavItems(st), id: \.section) { item in
                        Button {
                            model.store.selectSection(section: item.section)
                        } label: {
                            HStack(spacing: 10) {
                                Image(systemName: item.icon)
                                    .font(.system(size: 16, weight: .semibold))
                                    .frame(width: 24)
                                if !railCollapsed {
                                    Text(model.loc(item.titleKey))
                                        .font(DialbirdTheme.font(14, weight: st.activeSection == item.section ? .semibold : .medium))
                                        .lineLimit(1)
                                    Spacer(minLength: 0)
                                }
                            }
                            .padding(.horizontal, 12)
                            .padding(.vertical, 10)
                            .foregroundStyle(st.activeSection == item.section ? theme.onAccent : theme.textPrimary)
                            .background(
                                RoundedRectangle(cornerRadius: 10, style: .continuous)
                                    .fill(st.activeSection == item.section ? theme.accent : .clear)
                            )
                        }
                        .buttonStyle(.dialbirdFocus(cornerRadius: 10))
                    }
                }
                .padding(.horizontal, 8)
            }

            Spacer(minLength: 8)

            Button {
                model.openProfilePicker()
            } label: {
                HStack(spacing: 8) {
                    Circle()
                        .fill(DialbirdTheme.color(hex: st.activeProfile.avatarColor))
                        .frame(width: 24, height: 24)
                        .overlay(
                            Text(String(st.activeProfile.name.prefix(1)).uppercased())
                                .font(DialbirdTheme.font(11, weight: .bold))
                                .foregroundStyle(.white)
                        )
                    if !railCollapsed {
                        VStack(alignment: .leading, spacing: 1) {
                            Text(st.activeProfile.name)
                                .font(DialbirdTheme.font(12, weight: .semibold))
                                .foregroundStyle(theme.textPrimary)
                                .lineLimit(1)
                            if st.activeProfile.isKidsProfile {
                                Text(model.loc("profile_kids_badge"))
                                    .font(DialbirdTheme.font(9, weight: .bold))
                                    .foregroundStyle(theme.accentText)
                            }
                        }
                        Spacer(minLength: 0)
                    }
                }
                .padding(.horizontal, 12)
                .padding(.vertical, 8)
            }
            .buttonStyle(.dialbirdFocus(cornerRadius: 10))

            if !railCollapsed {
                VStack(alignment: .leading, spacing: 4) {
                    if st.enabledModules.iptvLive {
                        if st.isSyncing {
                            ProgressView()
                                .scaleEffect(0.8)
                        }
                        Text(model.syncStatusText)
                            .font(DialbirdTheme.font(11, weight: .regular))
                            .foregroundStyle(theme.textSubtle)
                            .lineLimit(2)
                    } else if st.enabledModules.plex {
                        Text(st.plex.isConfigured ? st.plex.serverName : model.loc("plex_not_connected"))
                            .font(DialbirdTheme.font(11, weight: .regular))
                            .foregroundStyle(theme.textSubtle)
                            .lineLimit(2)
                    }
                }
                .padding(.horizontal, 14)
                .padding(.bottom, 14)
            }
        }
        .frame(width: railCollapsed ? 68 : 220)
        .background(theme.drawer)
    }

    @ViewBuilder
    private func compactPhoneShell(_ st: MainUiState) -> some View {
        VStack(spacing: 0) {
            activeSectionContent(st)
                .frame(maxWidth: .infinity, maxHeight: .infinity)

            HStack(spacing: 2) {
                ForEach(compactTabItems(st), id: \.section) { item in
                    let selected = isTabHighlighted(item.section, active: st.activeSection)
                    Button {
                        model.store.selectSection(section: item.section)
                    } label: {
                        VStack(spacing: 3) {
                            Image(systemName: item.icon)
                                .font(.system(size: 17, weight: selected ? .semibold : .regular))
                            Text(model.loc(item.titleKey))
                                .font(DialbirdTheme.font(10, weight: selected ? .semibold : .medium))
                                .lineLimit(1)
                        }
                        .frame(maxWidth: .infinity)
                        .padding(.vertical, 8)
                        .foregroundStyle(selected ? theme.accentText : theme.textMuted)
                    }
                    .buttonStyle(.plain)
                }
            }
            .background(theme.drawer.overlay(alignment: .top) { Divider().overlay(theme.cardDivider) })
        }
    }

    @ViewBuilder
    private func activeSectionContent(_ st: MainUiState) -> some View {
        switch st.activeSection {
        case .home:
            WatchNowHomeView()
        case .tvGuide, .favorites, .allChannels:
            if st.enabledModules.iptvLive {
                LiveGuideView()
            } else {
                OnDemandView()
            }
        case .sports:
            if st.enabledModules.effectiveSports {
                SportsHubView()
            } else {
                WatchNowHomeView()
            }
        case .multiView:
            if st.enabledModules.iptvLive {
                MultiViewView()
            } else {
                WatchNowHomeView()
            }
        case .recordings:
            if st.enabledModules.effectiveDvr {
                RecordingsView()
            } else {
                WatchNowHomeView()
            }
        case .vodLibrary:
            if st.showOnDemandTab && st.enabledModules.hasAnyVod {
                OnDemandView()
            } else {
                WatchNowHomeView()
            }
        case .settings:
            SettingsView()
        default:
            if st.enabledModules.isPlexOnly {
                OnDemandView()
            } else {
                WatchNowHomeView()
            }
        }
    }

    @ViewBuilder
    private func reminderBannerView(_ banner: ReminderBannerState) -> some View {
        HStack(spacing: 12) {
            Image(systemName: "bell.badge.fill")
                .foregroundStyle(theme.accentText)
            VStack(alignment: .leading, spacing: 2) {
                Text(banner.reminder.title)
                    .font(DialbirdTheme.font(14, weight: .semibold))
                    .foregroundStyle(theme.overlayText)
                    .lineLimit(1)
                Text(banner.channelTitle)
                    .font(DialbirdTheme.font(12))
                    .foregroundStyle(theme.overlayTextMuted)
            }
            Spacer()
            Button(model.loc("nav_reminder_tune_now")) {
                model.store.tuneActiveReminderBanner()
            }
            .buttonStyle(.borderedProminent)
            .tint(theme.accent)

            Button(model.loc("common_dismiss")) {
                model.store.dismissReminderBanner(acknowledge: true)
            }
            .buttonStyle(.bordered)
        }
        .padding(14)
        .background(RoundedRectangle(cornerRadius: 14).fill(theme.overlayCard))
        .overlay(RoundedRectangle(cornerRadius: 14).strokeBorder(theme.overlayBorder, lineWidth: 1))
    }

    @ViewBuilder
    private func scoreAlertBannerView(_ alert: LiveScoreAlert) -> some View {
        HStack(spacing: 12) {
            Image(systemName: "sportscourt.fill")
                .foregroundStyle(theme.liveGreen)
            VStack(alignment: .leading, spacing: 2) {
                Text(alert.headline)
                    .font(DialbirdTheme.font(14, weight: .semibold))
                    .foregroundStyle(theme.overlayText)
                Text(alert.isSpoilerSafe ? alert.leagueLabel : "\(alert.leagueLabel) · \(alert.detail)")
                    .font(DialbirdTheme.font(12))
                    .foregroundStyle(theme.overlayTextMuted)
            }
            Spacer()
            Button(model.loc("common_dismiss")) {
                model.store.dismissScoreAlert()
            }
            .buttonStyle(.bordered)
        }
        .padding(12)
        .background(RoundedRectangle(cornerRadius: 14).fill(theme.overlayCard))
        .overlay(RoundedRectangle(cornerRadius: 14).strokeBorder(theme.overlayBorder, lineWidth: 1))
    }

    @ViewBuilder
    private func toastView(_ toast: ToastState) -> some View {
        HStack(spacing: 12) {
            Text(toast.message)
                .font(DialbirdTheme.font(13, weight: .medium))
                .foregroundStyle(theme.overlayText)
            if let action = toast.action {
                Button(action.label) {
                    model.store.invokeToastAction()
                }
                .font(DialbirdTheme.font(13, weight: .bold))
                .foregroundStyle(theme.accentText)
                .buttonStyle(.dialbirdPillFocus)
            }
        }
        .padding(.horizontal, 16)
        .padding(.vertical, 10)
        .background(Capsule().fill(theme.overlayCard))
        .overlay(Capsule().strokeBorder(theme.overlayBorder, lineWidth: 1))
    }

    private func isTabHighlighted(_ tab: NavSection, active: NavSection) -> Bool {
        if tab == .tvGuide && (active == .favorites || active == .allChannels) {
            return true
        }
        return tab == active
    }

    private func visibleNavItems(_ st: MainUiState) -> [(section: NavSection, titleKey: String, icon: String)] {
        AppleNavPolicy.visibleSections(for: st).map { ($0.section, $0.titleKey, $0.icon) }
    }

    private func compactTabItems(_ st: MainUiState) -> [(section: NavSection, titleKey: String, icon: String)] {
        AppleNavPolicy.compactTabItems(for: st).map { ($0.section, $0.titleKey, $0.icon) }
    }
}
