import SwiftUI
import DialbirdCore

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

            if st.singlePlayer.isSinglePlayerOpen {
                PlayerOverlayView()
            } else if useCompactBottomTabs {
                compactPhoneShell(st)
            } else {
                railDesktopTvShell(st)
            }

            if st.showOnboardingOverlay {
                OnboardingView()
                    .transition(.opacity)
            }

            VStack(spacing: 10) {
                if let banner = st.activeReminderBanner {
                    reminderBannerView(banner)
                }
                if let alert = st.activeScoreAlert {
                    scoreAlertBannerView(alert)
                }
                if let toast = model.toastState {
                    toastView(toast)
                }
            }
            .padding(.horizontal, 20)
            .padding(.bottom, useCompactBottomTabs && !st.singlePlayer.isSinglePlayerOpen ? 68 : 24)
        }
        .environment(\.dialbirdTheme, theme)
        .preferredColorScheme(theme.isDark ? .dark : .light)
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
                .buttonStyle(.plain)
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
                        .buttonStyle(.plain)
                    }
                }
                .padding(.horizontal, 8)
            }

            Spacer(minLength: 8)

            if !railCollapsed {
                VStack(alignment: .leading, spacing: 4) {
                    if st.isSyncing {
                        ProgressView()
                            .scaleEffect(0.8)
                    }
                    Text(model.syncStatusText)
                        .font(DialbirdTheme.font(11, weight: .regular))
                        .foregroundStyle(theme.textSubtle)
                        .lineLimit(2)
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
            LiveGuideView()
        case .sports:
            SportsHubView()
        case .multiView:
            MultiViewView()
        case .recordings:
            RecordingsView()
        case .vodLibrary:
            OnDemandView()
        case .settings:
            SettingsView()
        default:
            LiveGuideView()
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
        var list: [(NavSection, String, String)] = [
            (.home, "nav_home", "house.fill"),
            (.tvGuide, "nav_tv_guide", "tv.fill"),
            (.sports, "nav_sports", "sportscourt.fill"),
            (.favorites, "nav_favorites", "star.fill"),
            (.allChannels, "nav_all_channels", "list.bullet"),
            (.multiView, "nav_multi_view", "square.grid.2x2.fill"),
            (.recordings, "nav_recordings", "record.circle"),
        ]
        if st.showOnDemandTab {
            list.append((.vodLibrary, "nav_on_demand", "film.stack.fill"))
        }
        list.append((.settings, "nav_settings", "gearshape.fill"))
        return list
    }

    private func compactTabItems(_ st: MainUiState) -> [(section: NavSection, titleKey: String, icon: String)] {
        var list: [(NavSection, String, String)] = [
            (.home, "nav_home", "house.fill"),
            (.tvGuide, "nav_tv_guide", "tv.fill"),
            (.sports, "nav_sports", "sportscourt.fill"),
            (.recordings, "nav_recordings", "record.circle"),
        ]
        if st.showOnDemandTab {
            list.append((.vodLibrary, "nav_on_demand", "film.stack.fill"))
        } else {
            list.append((.multiView, "nav_multi_view", "square.grid.2x2.fill"))
        }
        list.append((.settings, "nav_settings", "gearshape.fill"))
        return list
    }
}
