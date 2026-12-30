import SwiftUI
import UIKit
import DialbirdCore

struct RailAvatar: View {
    let name: String
    let color: String

    var body: some View {
        Circle()
            .fill(DialbirdTheme.color(hex: color))
            .frame(width: 24, height: 24)
            .overlay(
                Text(String(name.prefix(1)).uppercased())
                    .font(DialbirdTheme.font(11, weight: .bold))
                    .foregroundStyle(DialbirdTheme.usesDarkForeground(hex: color) ? Color.black : Color.white)
            )
    }
}

struct AppleNavItem: Equatable {
    let section: NavSection
    let titleKey: String
    let icon: String
}

struct AppleCompactNavLayout: Equatable {
    let primaryTabs: [AppleNavItem]
    let overflowItems: [AppleNavItem]
    let showMoreButton: Bool
}

enum AppleNavPolicy {
    // Keep data-only browsers in the same SwiftUI branch. Guide and Multi-View
    // must release their live surfaces before the full-screen player takes over.
    static func keepShell(section: NavSection, playerOpen: Bool, profileBlocked: Bool) -> Bool {
        if !playerOpen { return true }
        guard !profileBlocked else { return false }
        return section == .home || section == .sports || section == .vodLibrary || section == .localLibrary
    }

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
        if mods.iptvLive || mods.hasAnyVod || mods.localMedia {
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
        if mods.localMedia {
            list.append(AppleNavItem(section: .localLibrary, titleKey: "nav_local_library", icon: "folder.fill"))
        }
        list.append(AppleNavItem(section: .settings, titleKey: "nav_settings", icon: "gearshape.fill"))
        return list
    }

    static func compactNavLayout(for st: MainUiState, availableSlots: Int = 5) -> AppleCompactNavLayout {
        compactNavLayout(
            modules: st.enabledModules,
            showOnDemandTab: st.showOnDemandTab,
            isMultiViewSupported: st.multiViewBudget.isMultiViewSupported,
            availableSlots: availableSlots
        )
    }

    static func compactNavLayout(
        modules mods: EnabledAppModules,
        showOnDemandTab: Bool,
        isMultiViewSupported: Bool = true,
        availableSlots: Int = 5
    ) -> AppleCompactNavLayout {
        var list: [AppleNavItem] = []
        if mods.iptvLive || mods.hasAnyVod || mods.localMedia {
            list.append(AppleNavItem(section: .home, titleKey: "nav_home", icon: "house.fill"))
        }
        if mods.iptvLive {
            list.append(AppleNavItem(section: .tvGuide, titleKey: "nav_tv_guide", icon: "tv.fill"))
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
        if mods.localMedia {
            list.append(AppleNavItem(section: .localLibrary, titleKey: "nav_local_library", icon: "folder.fill"))
        }
        list.append(AppleNavItem(section: .settings, titleKey: "nav_settings", icon: "gearshape.fill"))

        // Reserve room for localized labels at narrow widths or large type.
        let slots = min(5, max(3, availableSlots))
        if list.count <= slots {
            return AppleCompactNavLayout(primaryTabs: list, overflowItems: [], showMoreButton: false)
        }
        let primaryCandidates = list.filter { $0.section != .settings }
        let visibleTabs = Array(primaryCandidates.prefix(slots - 1))
        let visibleSet = Set(visibleTabs.map(\.section))
        let overflow = list.filter { !visibleSet.contains($0.section) }
        return AppleCompactNavLayout(primaryTabs: visibleTabs, overflowItems: overflow, showMoreButton: true)
    }
}

struct DialbirdToastBanner: View {
    @Environment(AppModel.self) private var model
    @Environment(\.dialbirdTheme) private var theme
    let toast: ToastState

    var body: some View {
        let dark = theme.darkOverlayTheme
        HStack(spacing: 12) {
            Text(toast.message)
                .font(DialbirdTheme.font(13, weight: .medium))
                .foregroundStyle(dark.overlayText)
            if let action = toast.action {
                Button(action.label) {
                    model.store.invokeToastAction()
                }
                .font(DialbirdTheme.font(13, weight: .bold))
                .foregroundStyle(dark.accentText)
                .buttonStyle(.dialbirdPillFocus)
            }
        }
        .padding(.horizontal, 16)
        .padding(.vertical, 10)
        .background(Capsule().fill(dark.overlayCard))
        .overlay(Capsule().strokeBorder(dark.overlayBorder, lineWidth: 1))
        .environment(\.dialbirdTheme, dark)
    }
}

#if os(tvOS)
private struct PlaybackLaunchFocusKey: EnvironmentKey {
    static let defaultValue: FocusState<UUID?>.Binding? = nil
}

private extension EnvironmentValues {
    var playbackLaunchFocus: FocusState<UUID?>.Binding? {
        get { self[PlaybackLaunchFocusKey.self] }
        set { self[PlaybackLaunchFocusKey.self] = newValue }
    }
}

private struct PlaybackLaunchFocus: ViewModifier {
    @Environment(\.playbackLaunchFocus) private var focus
    @State private var id = UUID()

    func body(content: Content) -> some View {
        if let focus {
            content.focused(focus, equals: id)
        } else {
            content
        }
    }
}
#endif

extension View {
    @ViewBuilder
    func playbackLaunchFocus() -> some View {
        #if os(tvOS)
        modifier(PlaybackLaunchFocus())
        #else
        self
        #endif
    }
}

private struct PlaybackNavigationShell<Content: View>: View {
    let covered: Bool
    @ViewBuilder let content: () -> Content
    #if os(tvOS)
    @FocusState private var focusedLaunch: UUID?
    @State private var lastLaunch: UUID?
    #endif

    var body: some View {
        content()
            .opacity(covered ? 0 : 1)
            .disabled(covered)
            .allowsHitTesting(!covered)
            .accessibilityHidden(covered)
            #if os(tvOS)
            .environment(\.playbackLaunchFocus, $focusedLaunch)
            .onChange(of: focusedLaunch) { _, id in
                if !covered, let id { lastLaunch = id }
            }
            .task(id: covered) {
                guard !covered, let lastLaunch else { return }
                await Task.yield()
                guard !Task.isCancelled else { return }
                focusedLaunch = lastLaunch
            }
            #endif
    }
}

struct HybridRootView: View {
    @Environment(AppModel.self) private var model
    @Environment(\.colorScheme) private var systemScheme
    @Environment(\.horizontalSizeClass) private var hSizeClass
    #if !os(tvOS)
    @Environment(\.verticalSizeClass) private var vSizeClass
    #endif
    @Environment(\.scenePhase) private var scenePhase
    @State private var railCollapsed = false
    @State private var showMoreNavSheet = false
    @State private var tabBarWidth: CGFloat = 390
    @ScaledMetric(relativeTo: .caption) private var minimumTabWidth: CGFloat = 76
    private var availableTabSlots: Int { Int(tabBarWidth / max(1, minimumTabWidth)) }
    // Invalidate the task on wake without using the old wake time to choose today's palette.
    @State private var themeScheduleRevision: UInt64 = 0
    #if os(tvOS)
    @FocusState private var tvFocusedSection: NavSection?
    #endif

    private func resolvedTimeZone(for st: MainUiState) -> TimeZone {
        DialbirdTimeFormatter.resolvedTimeZone(
            useDeviceLocal: st.useDeviceLocalTimezone,
            manualId: st.manualTimezoneId
        )
    }

    private var theme: DialbirdTheme {
        let shell = model.shellSlice
        let tz = DialbirdTimeFormatter.resolvedTimeZone(
            useDeviceLocal: shell.useDeviceLocalTimezone,
            manualId: shell.manualTimezoneId
        )
        return DialbirdTheme.resolve(
            mode: shell.themeMode,
            systemScheme: systemScheme,
            lightStartMin: shell.themeLightStartMin,
            darkStartMin: shell.themeDarkStartMin,
            isTv: shell.isTvDevice,
            timeZone: tz
        )
    }

    private var overlayTheme: DialbirdTheme {
        theme.darkOverlayTheme
    }

    private var useCompactBottomTabs: Bool {
        #if os(tvOS)
        return false
        #else
        return hSizeClass == .compact || vSizeClass == .compact
        #endif
    }

    var body: some View {
        // A-PERF-1: Subscribe strictly to `shellSlice` (and `toastState`/`appLanguageTag`) instead of monolithic `uiState`.
        let shell = model.shellSlice
        let st = model.currentState
        let activeTz = resolvedTimeZone(for: st)
        let renderedAt = Date()
        let scheduleTaskKey = "\(shell.themeMode.name)|\(shell.themeLightStartMin)|\(shell.themeDarkStartMin)|\(activeTz.identifier)|\(themeScheduleRevision)"

        ZStack(alignment: .bottom) {
            theme.canvas.ignoresSafeArea()

            if st.showOnboardingOverlay {
                OnboardingView()
                    .transition(.opacity)
            } else {
                let playing = shell.isSinglePlayerOpen
                if AppleNavPolicy.keepShell(
                    section: shell.activeSection, playerOpen: playing,
                    profileBlocked: shell.showProfilePicker || shell.isProfileSelectionRequired
                ) {
                    PlaybackNavigationShell(covered: playing) {
                        if useCompactBottomTabs {
                            compactPhoneShell(st)
                        } else {
                            railDesktopTvShell(st)
                        }
                    }
                    .id(shell.activeProfile.id)
                }
                if playing { PlayerOverlayView() }
            }

            VStack(spacing: 10) {
                if !st.singlePlayer.isSinglePlayerOpen && !st.showOnboardingOverlay && !st.showProfilePicker {
                    if st.enabledModules.iptvLive, let banner = st.activeReminderBanner {
                        reminderBannerView(banner)
                    }
                    if st.enabledModules.effectiveSports, let alert = st.activeScoreAlert {
                        scoreAlertBannerView(alert)
                    }
                }
                if let toast = model.toastState {
                    DialbirdToastBanner(toast: toast)
                }
            }
            #if os(tvOS)
            .focusSection()
            #endif
            .environment(\.dialbirdTheme, overlayTheme)
            .environment(\.colorScheme, .dark)
            .padding(.horizontal, 20)
            .padding(.bottom, useCompactBottomTabs && !st.singlePlayer.isSinglePlayerOpen && !st.showOnboardingOverlay ? 68 : 24)
        }
        #if os(tvOS)
        .alert(model.loc("settings_backup_restore_dialog_title"), isPresented: Binding(
            get: { model.showCatalogRecovery }, set: { model.showCatalogRecovery = $0 }
        )) {
            Button(model.loc("tv_clone_import_title")) {
                model.store.openOnboardingWizard(step: .playlist)
            }
            Button(model.loc("common_cancel"), role: .cancel) {}
        } message: {
            Text(model.loc("apple_catalog_missing"))
        }
        #endif
        .environment(\.dialbirdTheme, theme)
        .environment(\.locale, model.activeLocale)
        .environment(\.layoutDirection, model.activeLayoutDirection)
        .preferredColorScheme(st.themeMode == .system ? nil : (theme.isDark ? .dark : .light))
        .task(id: scheduleTaskKey) {
            guard st.themeMode == .scheduled else { return }
            guard let nextBoundary = DialbirdTheme.nextScheduleBoundaryDate(
                after: renderedAt,
                timeZone: activeTz,
                lightStartMin: st.themeLightStartMin,
                darkStartMin: st.themeDarkStartMin
            ) else {
                return
            }
            let delaySec = max(0, min(nextBoundary.timeIntervalSinceNow + 0.25, 86_400.0))
            do {
                try await Task.sleep(nanoseconds: UInt64(delaySec * 1_000_000_000.0))
            } catch {
                return
            }
            guard !Task.isCancelled else { return }
            themeScheduleRevision &+= 1
        }
        .onChange(of: scenePhase) { _, phase in
            if phase == .active && model.shellSlice.themeMode == .scheduled {
                themeScheduleRevision &+= 1
            }
        }
        .onReceive(NotificationCenter.default.publisher(for: .NSSystemTimeZoneDidChange)) { _ in
            if st.themeMode == .scheduled { themeScheduleRevision &+= 1 }
        }
        .onReceive(NotificationCenter.default.publisher(for: UIApplication.significantTimeChangeNotification)) { _ in
            if st.themeMode == .scheduled { themeScheduleRevision &+= 1 }
        }
        .alert(
            model.loc("plex_offline_alternate_title"),
            isPresented: Binding(
                get: { model.shellSlice.pendingPlexOfflineAlternatePrompt != nil },
                set: { if !$0 { model.dismissPlexOfflineAlternatePrompt() } }
            ),
            presenting: model.shellSlice.pendingPlexOfflineAlternatePrompt
        ) { _ in
            Button(model.loc("plex_offline_alternate_play_btn")) {
                model.confirmPlayPlexOfflineAlternate()
            }
            Button(model.loc("common_cancel"), role: .cancel) {
                model.dismissPlexOfflineAlternatePrompt()
            }
        } message: { prompt in
            let durLabel = prompt.downloadedDurationMs > 0
                ? DialbirdTimeFormatter.formatDuration(ms: prompt.downloadedDurationMs)
                : "—"
            let langsLabel = prompt.downloadedLanguages.isEmpty
                ? "—"
                : prompt.downloadedLanguages.joined(separator: ", ")
            let resumeLabel = prompt.downloadedResumePositionMs > 0
                ? DialbirdTimeFormatter.formatDuration(ms: prompt.downloadedResumePositionMs)
                : model.loc("plex_offline_alternate_start_beginning")
            Text(model.loc(
                "plex_offline_alternate_body",
                prompt.downloadedVersionLabel.isEmpty ? prompt.title : prompt.downloadedVersionLabel,
                durLabel,
                langsLabel,
                resumeLabel
            ))
        }
        .sheet(isPresented: Binding(
            get: { st.showProfilePicker },
            set: { if !$0 { model.dismissProfilePicker() } }
        )) {
            ProfilePickerSheet()
                .environment(model)
                .environment(\.dialbirdTheme, theme)
                .environment(\.locale, model.activeLocale)
                .environment(\.layoutDirection, model.activeLayoutDirection)
        }
        .onChange(of: shell.isSinglePlayerOpen) { _, playing in
            if playing { showMoreNavSheet = false }
        }
        .sheet(isPresented: $showMoreNavSheet) {
            compactMoreSheet(st)
                .environment(model)
                .environment(\.dialbirdTheme, theme)
                .environment(\.locale, model.activeLocale)
                .environment(\.layoutDirection, model.activeLayoutDirection)
        }
    }

    @ViewBuilder
    private func railDesktopTvShell(_ st: MainUiState) -> some View {
        let railShowsStatus = !railCollapsed && (st.enabledModules.iptvLive || st.enabledModules.plex)
        HStack(spacing: 0) {
            navigationRail(st)
                #if os(tvOS)
                .focusSection()
                #endif
            Divider().overlay(theme.cardDivider)
            activeSectionContent(st)
                .environment(\.dialbirdExpandedRailShowsStatus, railShowsStatus)
                .frame(maxWidth: .infinity, maxHeight: .infinity)
                #if os(tvOS)
                .focusSection()
                #endif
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
                .accessibilityLabel(model.loc(railCollapsed ? "apple_expand_rail" : "apple_collapse_rail"))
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
                        #if os(tvOS)
                        .focused($tvFocusedSection, equals: item.section)
                        #endif
                        .accessibilityLabel(model.loc(item.titleKey))
                        .accessibilityAddTraits(st.activeSection == item.section ? [.isSelected] : [])
                    }
                }
                .padding(.horizontal, 8)
                .padding(.vertical, 6)
            }
            #if os(tvOS)
            .scrollClipDisabled()
            .defaultFocus($tvFocusedSection, st.activeSection)
            #endif

            Spacer(minLength: 8)

            Button {
                model.openProfilePicker()
            } label: {
                HStack(spacing: 8) {
                    RailAvatar(name: st.activeProfile.name, color: st.activeProfile.avatarColor)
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
            .accessibilityLabel(model.loc("settings_cat_profiles") + ", " + st.activeProfile.name)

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
                        Text(model.plexSlice.plex.isConfigured ? model.plexSlice.plex.serverName : model.loc("plex_not_connected"))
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
        let navLayout = AppleNavPolicy.compactNavLayout(for: st, availableSlots: availableTabSlots)
        let moreSelected = navLayout.overflowItems.contains { isTabHighlighted($0.section, active: st.activeSection) }

        VStack(spacing: 0) {
            activeSectionContent(st)
                .environment(\.dialbirdExpandedRailShowsStatus, false)
                .frame(maxWidth: .infinity, maxHeight: .infinity)

            HStack(spacing: 2) {
                ForEach(navLayout.primaryTabs, id: \.section) { item in
                    let selected = isTabHighlighted(item.section, active: st.activeSection)
                    Button {
                        model.store.selectSection(section: item.section)
                    } label: {
                        VStack(spacing: 3) {
                            Image(systemName: item.icon)
                                .font(.system(size: 17, weight: selected ? .semibold : .regular))
                            Text(model.loc(item.titleKey))
                                .font(DialbirdTheme.font(11, weight: selected ? .semibold : .medium))
                                .lineLimit(2)
                                .multilineTextAlignment(.center)
                        }
                        .frame(maxWidth: .infinity, minHeight: 48)
                        .padding(.vertical, 4)
                        .foregroundStyle(selected ? theme.accentText : theme.textMuted)
                    }
                    .buttonStyle(.dialbirdFocus(cornerRadius: 10))
                    .accessibilityLabel(model.loc(item.titleKey))
                    .accessibilityAddTraits(selected ? [.isSelected] : [])
                }

                if navLayout.showMoreButton {
                    Button {
                        showMoreNavSheet = true
                    } label: {
                        VStack(spacing: 3) {
                            Image(systemName: moreSelected ? "ellipsis.circle.fill" : "ellipsis.circle")
                                .font(.system(size: 17, weight: moreSelected ? .semibold : .regular))
                            Text(model.loc("common_more"))
                                .font(DialbirdTheme.font(11, weight: moreSelected ? .semibold : .medium))
                                .lineLimit(2)
                                .multilineTextAlignment(.center)
                        }
                        .frame(maxWidth: .infinity, minHeight: 48)
                        .padding(.vertical, 4)
                        .foregroundStyle(moreSelected ? theme.accentText : theme.textMuted)
                    }
                    .buttonStyle(.dialbirdFocus(cornerRadius: 10))
                    .accessibilityLabel(model.loc("common_more"))
                    .accessibilityAddTraits(moreSelected ? [.isSelected] : [])
                }
            }
            .background {
                GeometryReader { geometry in
                    Color.clear.onChange(of: geometry.size.width, initial: true) { _, width in tabBarWidth = width }
                }
            }
            .background(theme.drawer.overlay(alignment: .top) { Divider().overlay(theme.cardDivider) })
        }
    }

    @ViewBuilder
    private func compactMoreSheet(_ st: MainUiState) -> some View {
        let navLayout = AppleNavPolicy.compactNavLayout(for: st, availableSlots: availableTabSlots)
        NavigationStack {
            List {
                ForEach(navLayout.overflowItems, id: \.section) { item in
                    let selected = isTabHighlighted(item.section, active: st.activeSection)
                    Button {
                        showMoreNavSheet = false
                        model.store.selectSection(section: item.section)
                    } label: {
                        HStack(spacing: 12) {
                            Image(systemName: item.icon)
                                .font(.system(size: 17, weight: .semibold))
                                .foregroundStyle(selected ? theme.accentText : theme.textMuted)
                                .frame(width: 24)
                            Text(model.loc(item.titleKey))
                                .font(DialbirdTheme.font(15, weight: selected ? .semibold : .medium))
                                .foregroundStyle(theme.textPrimary)
                            Spacer()
                            if selected {
                                Image(systemName: "checkmark")
                                    .foregroundStyle(theme.accentText)
                            }
                        }
                    }
                    .accessibilityAddTraits(selected ? [.isSelected] : [])
                }
            }
            .navigationTitle(model.loc("common_more"))
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button(model.loc("common_close")) { showMoreNavSheet = false }
                }
            }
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
            if st.enabledModules.iptvLive && st.multiViewBudget.isMultiViewSupported {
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
        case .localLibrary:
            if st.enabledModules.localMedia {
                LocalLibraryView()
            } else {
                WatchNowHomeView()
            }
        case .settings:
            SettingsView()
        default:
            if st.enabledModules.isLocalMediaOnly {
                LocalLibraryView()
            } else if st.enabledModules.isPlexOnly {
                OnDemandView()
            } else {
                WatchNowHomeView()
            }
        }
    }

    @ViewBuilder
    private func reminderBannerView(_ banner: ReminderBannerState) -> some View {
        let dark = overlayTheme
        HStack(spacing: 12) {
            Image(systemName: "bell.badge.fill")
                .foregroundStyle(dark.accentText)
            VStack(alignment: .leading, spacing: 2) {
                Text(banner.reminder.title)
                    .font(DialbirdTheme.font(14, weight: .semibold))
                    .foregroundStyle(dark.overlayText)
                    .lineLimit(1)
                Text(banner.channelTitle)
                    .font(DialbirdTheme.font(12))
                    .foregroundStyle(dark.overlayTextMuted)
            }
            Spacer()
            Button {
                model.store.tuneActiveReminderBanner()
            } label: {
                Text(model.loc("nav_reminder_tune_now"))
                    .foregroundStyle(dark.onAccent)
            }
            .buttonStyle(.dialbirdPrimary)
            .tint(dark.accent)

            Button(model.loc("common_dismiss")) {
                model.store.dismissReminderBanner(acknowledge: true)
            }
            .buttonStyle(.bordered)
            .foregroundStyle(dark.overlayText)
        }
        .padding(14)
        .background(RoundedRectangle(cornerRadius: 14).fill(dark.overlayCard))
        .overlay(RoundedRectangle(cornerRadius: 14).strokeBorder(dark.overlayBorder, lineWidth: 1))
    }

    @ViewBuilder
    private func scoreAlertBannerView(_ alert: LiveScoreAlert) -> some View {
        let dark = overlayTheme
        HStack(spacing: 12) {
            Image(systemName: "sportscourt.fill")
                .foregroundStyle(dark.liveGreen)
            VStack(alignment: .leading, spacing: 2) {
                Text(alert.headline)
                    .font(DialbirdTheme.font(14, weight: .semibold))
                    .foregroundStyle(dark.overlayText)
                Text(alert.isSpoilerSafe ? alert.leagueLabel : "\(alert.leagueLabel) · \(alert.detail)")
                    .font(DialbirdTheme.font(12))
                    .foregroundStyle(dark.overlayTextMuted)
            }
            Spacer()
            Button(model.loc("common_dismiss")) {
                model.store.dismissScoreAlert()
            }
            .buttonStyle(.bordered)
            .foregroundStyle(dark.overlayText)
        }
        .padding(12)
        .background(RoundedRectangle(cornerRadius: 14).fill(dark.overlayCard))
        .overlay(RoundedRectangle(cornerRadius: 14).strokeBorder(dark.overlayBorder, lineWidth: 1))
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
}
