import SwiftUI
import DialbirdCore

private struct HomeDownloadShelf: View {
    @Environment(AppModel.self) private var model

    var body: some View {
        let downloads = model.plexSlice.vodDownloads
        DialbirdShelf {
            LazyHStack(spacing: 12) {
                ForEach(downloads.prefix(8), id: \.downloadId) { download in
                    DialbirdOfflineDownloadCard(
                        download: download,
                        isMutationRestricted: model.shellSlice.isMutationRestricted,
                        fixedWidth: 260
                    )
                }
            }
            .padding(.horizontal, 2)
        }
    }
}

struct WatchNowHomeView: View {
    @Environment(AppModel.self) private var model
    @Environment(\.dialbirdTheme) private var theme
    @Environment(\.dialbirdExpandedRailShowsStatus) private var railShowsPassiveStatus
    @State private var copyChooserGroupKey: String?

    var body: some View {
        TimelineView(.everyMinute) { tick in
            homeContent(now: tick.date)
        }
    }

    @ViewBuilder
    private func homeContent(now: Date) -> some View {
        let _ = model.shellSlice
        let _ = model.catalogSlice
        let _ = model.epgSlice
        let _ = model.homePlexRevision
        let st = model.currentState
        let mods = st.enabledModules
        let showIptv = mods.iptvLive
        let showSports = mods.effectiveSports
        let vodParentalLocked = st.effectiveParentRules.restricted && st.effectiveParentRules.lockReplays
        let showPlex = mods.plex && !vodParentalLocked && !st.plex.homeSessionLocked

        // A-PERF-2: Resolve favorite/recent channels inside Kotlin so Swift never bridges 40k channels.
        let homeChannels = showIptv
            ? model.container.homeChannels(state: st, recentLimit: 10)
            : nil
        let favoriteChannels = homeChannels?.favorites ?? []
        let recentChannels = homeChannels?.recents ?? []
        let liveGames = showSports ? model.catalogSlice.liveGames : []
        let spoilerSafe = st.scoreAlertsSpoilerSafe

        let cwHubId = model.container.plexContinueWatchingHubId
        let historyHubId = model.container.plexWatchHistoryHubId
        let plexContinueItems: [PlexMediaItem] = {
            guard showPlex else { return [] }
            let mergedCw = st.plex.hubs.first(where: { $0.hubIdentifier == cwHubId })?.items ?? []
            let raw: [PlexMediaItem]
            if !mergedCw.isEmpty {
                raw = mergedCw
            } else {
                let cwHubs = st.plex.hubs.filter {
                    let id = $0.hubIdentifier.lowercased()
                    return $0.hubIdentifier != historyHubId && (id.contains("continue") || id.contains("ondeck") || id.contains("resume"))
                }
                raw = cwHubs.flatMap(\.items)
            }
            var seen = Set<String>()
            return raw.filter { seen.insert($0.ratingKey).inserted }.prefix(12).map { $0 }
        }()
        let plexHistoryItems: [PlexMediaItem] = {
            guard showPlex else { return [] }
            let raw = st.plex.hubs.first(where: { $0.hubIdentifier == historyHubId })?.items ?? []
            var seen = Set<String>()
            return raw.filter { seen.insert($0.ratingKey).inserted }.prefix(12).map { $0 }
        }()
        let plexRecentItems: [PlexMediaItem] = {
            guard showPlex else { return [] }
            let activityKeys = Set(plexContinueItems.map(\.ratingKey) + plexHistoryItems.map(\.ratingKey))
            let libraryHubs = st.plex.hubs.filter { $0.hubIdentifier != cwHubId && $0.hubIdentifier != historyHubId }
            let recentHubs = libraryHubs.filter {
                let id = $0.hubIdentifier.lowercased()
                let title = $0.title.lowercased()
                return id.contains("recent") || id.contains("added") || id.contains("newly") || title.contains("recent")
            }
            let raw = recentHubs.isEmpty
                ? libraryHubs.flatMap(\.items).filter { !activityKeys.contains($0.ratingKey) }
                : recentHubs.flatMap(\.items)
            var seen = Set<String>()
            return raw.filter { seen.insert($0.ratingKey).inserted }.prefix(15).map { $0 }
        }()

        let activeWatchlist = (mods.hasAnyVod && !vodParentalLocked)
            ? st.vodWatchlist.filter { !$0.deleted }
            : []
        let unifiedCw = st.unifiedContinueWatching
        // SWF-01: Bridge only the shortcut channel IDs instead of copying the entire epgByChannelId map.
        let shortcutIds: [String] = {
            var seen = Set<String>()
            var ids: [String] = []
            for ch in favoriteChannels.prefix(st.simpleTvMode ? 12 : 0) {
                if seen.insert(ch.channelId).inserted { ids.append(ch.channelId) }
            }
            for ch in recentChannels {
                if seen.insert(ch.channelId).inserted { ids.append(ch.channelId) }
            }
            return ids
        }()
        let shortcutNowSec = Int64(now.timeIntervalSince1970)
        let nowNextByChannel: [String: AppleNowNextProgram] = !shortcutIds.isEmpty
            ? AppleModelBuilders.shared.nowAndNextForChannels(state: st, ids: shortcutIds, nowSec: shortcutNowSec)
            : [:]

        ScrollView {
            if st.simpleTvMode {
                simpleTvHomeContent(
                    st,
                    favoriteChannels: favoriteChannels,
                    recentChannels: recentChannels,
                    nowNextByChannel: nowNextByChannel,
                    unifiedCw: unifiedCw,
                    mods: mods,
                    vodParentalLocked: vodParentalLocked
                )
            } else {
                VStack(alignment: .leading, spacing: 22) {
                    headerRow(st)

                    if showIptv && st.visibleChannelCount == 0 && !st.isSyncing {
                        emptyLibraryPrompt(st)
                    }

                    if !unifiedCw.isEmpty && (showIptv || mods.hasAnyVod || mods.effectiveDvr) {
                        sectionHeader(model.loc("home_continue_watching_title"), icon: "play.circle.fill")
                        DialbirdShelf {
                            LazyHStack(spacing: 12) {
                                ForEach(unifiedCw, id: \.key) { item in
                                    unifiedContinueWatchingCard(item)
                                }
                            }
                            .padding(.horizontal, 2)
                        }
                    } else if !st.continueWatching.isEmpty && (showIptv || mods.iptvVod || mods.jellyfin) {
                        sectionHeader(model.loc("vod_continue_watching"), icon: "play.circle.fill")
                        DialbirdShelf {
                            LazyHStack(spacing: 12) {
                                ForEach(st.continueWatching, id: \.itemKey) { item in
                                    continueWatchingCard(item)
                                }
                            }
                            .padding(.horizontal, 2)
                        }
                    }

                    if !activeWatchlist.isEmpty {
                        sectionHeader(model.loc("home_watchlist_title"), icon: "bookmark.fill")
                        DialbirdShelf {
                            LazyHStack(spacing: 12) {
                                ForEach(activeWatchlist, id: \.itemKey) { wItem in
                                    watchlistCard(wItem)
                                }
                            }
                            .padding(.horizontal, 2)
                        }
                    }

                    if showPlex {
                        if !st.plex.isConfigured {
                            plexSetupPrompt()
                        } else {
                            if !plexContinueItems.isEmpty {
                                sectionHeader(model.loc("home_plex_continue_watching"), icon: "play.circle.fill")
                                DialbirdShelf {
                                    LazyHStack(spacing: 12) {
                                        ForEach(plexContinueItems, id: \.ratingKey) { item in
                                            Button {
                                                model.openPlexItemDetail(item)
                                            } label: {
                                                PlexPosterCard(item: item, plex: st.plex, seriesFirst: true)
                                                    .frame(width: st.isTvDevice ? 165 : 140)
                                            }
                                            .buttonStyle(.dialbirdFocus)
                                            .playbackLaunchFocus()
                                        }
                                    }
                                    .padding(.horizontal, 2)
                                }
                            }

                            if !plexHistoryItems.isEmpty {
                                sectionHeader(model.loc("plex_watch_history"), icon: "clock.arrow.circlepath")
                                DialbirdShelf {
                                    LazyHStack(spacing: 12) {
                                        ForEach(plexHistoryItems, id: \.ratingKey) { item in
                                            Button {
                                                model.openPlexItemDetail(item)
                                            } label: {
                                                PlexPosterCard(item: item, plex: st.plex, seriesFirst: true)
                                                    .frame(width: st.isTvDevice ? 165 : 140)
                                            }
                                            .buttonStyle(.dialbirdFocus)
                                            .playbackLaunchFocus()
                                        }
                                    }
                                    .padding(.horizontal, 2)
                                }
                            }

                            if !plexRecentItems.isEmpty {
                                sectionHeader(model.loc("home_plex_recently_added"), icon: "sparkles.tv.fill")
                                DialbirdShelf {
                                    LazyHStack(spacing: 12) {
                                        ForEach(plexRecentItems, id: \.ratingKey) { item in
                                            Button {
                                                model.openPlexItemDetail(item)
                                            } label: {
                                                PlexPosterCard(item: item, plex: st.plex)
                                                    .frame(width: st.isTvDevice ? 165 : 140)
                                            }
                                            .buttonStyle(.dialbirdFocus)
                                            .playbackLaunchFocus()
                                        }
                                    }
                                    .padding(.horizontal, 2)
                                }
                            }
                        }
                    }

                    if mods.hasAnyVod && !vodParentalLocked && !st.vodDownloads.isEmpty {
                        sectionHeader(model.loc("home_plex_downloads"), icon: "arrow.down.circle.fill")
                        HomeDownloadShelf()
                    }

                    if !favoriteChannels.isEmpty || !recentChannels.isEmpty {
                        if !favoriteChannels.isEmpty {
                            sectionHeader(model.loc("home_on_now_favorites"), icon: "star.fill")
                            DialbirdShelf {
                        LazyHStack(spacing: 12) {
                                    ForEach(favoriteChannels, id: \.channelId) { ch in
                                let pair = AppleModelBuilders.shared.nowAndNextProgram(
                                    state: st, channelId: ch.channelId, nowSec: shortcutNowSec
                                )
                                channelShortcutCard(ch, nowNext: pair, state: st)
                                    }
                                }
                                .padding(.horizontal, 2)
                            }
                        }

                        if !recentChannels.isEmpty {
                            sectionHeader(model.loc("home_on_now"), icon: "clock.arrow.circlepath")
                            DialbirdShelf {
                        LazyHStack(spacing: 12) {
                                    ForEach(recentChannels, id: \.channelId) { ch in
                                        channelShortcutCard(ch, nowNext: nowNextByChannel[ch.channelId], state: st)
                                    }
                                }
                                .padding(.horizontal, 2)
                            }
                        }
                    }

                    if !liveGames.isEmpty {
                        sectionHeader(model.loc("sports_live_now"), icon: "sportscourt.fill")
                        LazyVGrid(columns: [GridItem(.adaptive(minimum: 260), spacing: 12)], spacing: 12) {
                            ForEach(liveGames, id: \.gameId) { game in
                                Button {
                                    model.store.openGameInSinglePlayer(game: game, feedIndex: 0, originTeamKey: nil)
                                } label: {
                                    DialbirdSurfaceCard {
                                        VStack(alignment: .leading, spacing: 6) {
                                            HStack {
                                                Text(game.leagueLabel)
                                                    .font(DialbirdTheme.font(11, weight: .bold))
                                                    .foregroundStyle(theme.liveGreen)
                                                Spacer()
                                                let gameStatus = (spoilerSafe && (game.isLive || game.isCompleted))
                                                    ? (game.isLive ? model.loc("common_live") : model.loc("sports_status_final"))
                                                    : game.statusDetail
                                                Text(gameStatus)
                                                    .font(DialbirdTheme.font(11, weight: .medium))
                                                    .foregroundStyle(theme.textMuted)
                                            }
                                            Text(game.title)
                                                .multilineTextAlignment(.leading)
                                                .font(DialbirdTheme.font(14, weight: .semibold))
                                                .foregroundStyle(theme.textPrimary)
                                                .lineLimit(2)
                                            if let net = game.broadcastNetworks.first {
                                                Text(net)
                                                    .font(DialbirdTheme.font(11))
                                                    .foregroundStyle(theme.textSubtle)
                                            }
                                        }
                                        .frame(maxWidth: .infinity, alignment: .leading)
                                    }
                                }
                                .buttonStyle(.dialbirdFocus)
                                .playbackLaunchFocus()
                            }
                        }
                    }

                    quickJumpStrip(st)
                }
                .padding(20)
            }
        }
        .onAppear {
            _ = model.store.refreshUnifiedContinueWatching()
            Task { _ = await model.refreshUnifiedWorkCopyGroups() }
        }
        .task(id: "\(st.activeProfile.id)|\(unifiedCw.count)|\(st.localMedia.editions.count)") {
            _ = await model.refreshUnifiedWorkCopyGroups()
        }
        .sheet(isPresented: Binding(
            get: { copyChooserGroupKey != nil },
            set: { if !$0 { copyChooserGroupKey = nil } }
        )) {
            if let key = copyChooserGroupKey,
               let group = model.catalogSlice.unifiedWorkCopyGroups.first(where: { $0.workGroupKey == key }) {
                WorkCopyChooserSheet(group: group) {
                    copyChooserGroupKey = nil
                }
            }
        }
        .task(id: "\(showPlex)-\(st.plex.isConfigured)-\(st.plex.activeHomeUserUuid)") {
            if showPlex && st.plex.isConfigured && st.plex.hubs.isEmpty && !st.plex.isLoadingHome {
                model.loadPlexHomeHubs(forceRefresh: false)
            }
        }
        .sheet(isPresented: Binding(
            get: { !st.singlePlayer.isSinglePlayerOpen && st.plex.detailItem != nil },
            set: { if !$0 && !model.currentState.singlePlayer.isSinglePlayerOpen { model.dismissPlexDetail() } }
        )) {
            if let plexItem = st.plex.detailItem {
                PlexDetailSheet(item: plexItem)
            }
        }
    }

    @ViewBuilder
    private func headerRow(_ st: MainUiState) -> some View {
        HStack(alignment: .center, spacing: 12) {
            VStack(alignment: .leading, spacing: 4) {
                Text(model.loc("nav_home"))
                    .font(DialbirdTheme.font(26, weight: .bold))
                    .foregroundStyle(theme.textPrimary)
                if !railShowsPassiveStatus {
                    if st.enabledModules.iptvLive {
                        Text(model.syncStatusText)
                            .font(DialbirdTheme.font(13))
                            .foregroundStyle(theme.textMuted)
                    } else if st.enabledModules.plex {
                        Text(st.plex.isConfigured ? st.plex.serverName : model.loc("plex_not_connected"))
                            .font(DialbirdTheme.font(13))
                            .foregroundStyle(theme.textMuted)
                    }
                }
            }
            Spacer()
            if st.enabledModules.iptvLive {
                Button {
                    model.store.syncAllSources()
                } label: {
                    DialbirdPill(title: model.loc("common_sync_now"), isSelected: st.isSyncing, icon: "arrow.clockwise")
                }
                .buttonStyle(.dialbirdPillFocus)
                .disabled(st.isSyncing)
            } else if st.enabledModules.plex && st.plex.isConfigured {
                Button {
                    model.loadPlexHomeHubs(forceRefresh: true)
                } label: {
                    DialbirdPill(title: model.loc("common_refresh"), isSelected: st.plex.isLoadingHome, icon: "arrow.clockwise")
                }
                .buttonStyle(.dialbirdPillFocus)
            }
        }
    }

    @ViewBuilder
    private func plexSetupPrompt() -> some View {
        DialbirdSurfaceCard {
            VStack(alignment: .leading, spacing: 10) {
                Text(model.loc("home_plex_setup_title"))
                    .font(DialbirdTheme.font(17, weight: .bold))
                    .foregroundStyle(theme.textPrimary)
                Text(model.loc("home_plex_setup_subtitle"))
                    .font(DialbirdTheme.font(13))
                    .foregroundStyle(theme.textMuted)
                Button(model.loc("home_plex_open_btn")) {
                    model.store.selectSection(section: .vodLibrary)
                }
                .buttonStyle(.dialbirdPrimary)
                .playbackLaunchFocus()
                .tint(theme.accent)
            }
            .frame(maxWidth: .infinity, alignment: .leading)
        }
    }

    @ViewBuilder
    private func emptyLibraryPrompt(_ st: MainUiState) -> some View {
        DialbirdSurfaceCard {
            VStack(alignment: .leading, spacing: 10) {
                Text(model.loc("guide_connect_title"))
                    .font(DialbirdTheme.font(17, weight: .bold))
                    .foregroundStyle(theme.textPrimary)
                Text(model.loc("guide_connect_body"))
                    .font(DialbirdTheme.font(13))
                    .foregroundStyle(theme.textMuted)
                HStack(spacing: 10) {
                    Button(model.loc("onboarding_get_started_with_arrow", fallback: "Get Started", "→")) {
                        model.store.openOnboardingWizard(startStep: 0)
                    }
                    .buttonStyle(.dialbirdPrimary)
                    .playbackLaunchFocus()
                    .tint(theme.accent)

                    Button(model.loc("nav_settings")) {
                        model.store.selectSection(section: .settings)
                    }
                    .buttonStyle(.bordered)
                }
            }
            .frame(maxWidth: .infinity, alignment: .leading)
        }
    }

    @ViewBuilder
    private func continueWatchingCard(_ item: PlaybackProgressEntity) -> some View {
        let pct = item.durationMs > 0 ? min(1.0, max(0.0, Double(item.positionMs) / Double(item.durationMs))) : 0.0
        DialbirdSurfaceCard(padding: 12) {
            VStack(alignment: .leading, spacing: 8) {
                HStack {
                    Text(item.itemType.uppercased())
                        .font(DialbirdTheme.font(10, weight: .bold))
                        .foregroundStyle(theme.accentText)
                    Spacer()
                    if !model.shellSlice.isMutationRestricted {
                        Button {
                            let current = model.currentState
                            guard !current.isMutationRestricted,
                                  item.profileId.isEmpty || item.profileId == current.activeProfile.id else { return }
                            model.store.clearWatchProgress(itemKey: item.itemKey, profileId: current.activeProfile.id)
                        } label: {
                            Image(systemName: "xmark.circle.fill")
                                .foregroundStyle(theme.textSubtle)
                                .frame(minWidth: 44, minHeight: 44)
                                .contentShape(Rectangle())
                        }
                        .accessibilityLabel("\(model.loc("common_clear")), \(item.title)")
                        .buttonStyle(.dialbirdFocus(cornerRadius: 10))
                    }
                }
                Text(item.title)
                    .font(DialbirdTheme.font(14, weight: .semibold))
                    .foregroundStyle(theme.textPrimary)
                    .lineLimit(2)
                ProgressView(value: pct)
                    .tint(theme.accent)
                HStack(spacing: 8) {
                    Button(model.loc("common_resume")) {
                        model.store.openContinueWatchingItem(item: item, startOver: false)
                    }
                    .buttonStyle(.dialbirdPrimary)
                    .playbackLaunchFocus()
                    .tint(theme.accent)
                    Button(model.loc("vod_play_from_start")) {
                        model.store.openContinueWatchingItem(item: item, startOver: true)
                    }
                    .buttonStyle(.bordered)
                }
            }
            .frame(width: 240, alignment: .leading)
        }
    }

    @ViewBuilder
    private func channelShortcutCard(_ ch: ChannelEntity, nowNext: AppleNowNextProgram?, state st: MainUiState) -> some View {
        let curProg = nowNext?.current
        Button {
            model.store.openChannelInSinglePlayer(
                channel: ch,
                feedOptions: [],
                activeFeedIdx: 0,
                gameId: nil,
                originTeamKey: nil,
                guideProgramStartSec: curProg.map { KotlinLong(value: $0.startEpochSec) }
            )
        } label: {
            DialbirdSurfaceCard(padding: 12) {
                VStack(alignment: .leading, spacing: 8) {
                    HStack(spacing: 10) {
                        ChannelLogoBadge(logoUrl: ch.logoUrl, title: ch.title, size: 36) {
                            model.reportChannelLogoLoadFailed(channelId: ch.channelId, sourceId: ch.sourceId)
                        }
                        VStack(alignment: .leading, spacing: 2) {
                            Text(model.store.resolveDisplayChannelTitle(channel: ch, state: st))
                                .font(DialbirdTheme.font(13, weight: .semibold))
                                .foregroundStyle(theme.textPrimary)
                                .lineLimit(1)
                            QualityTagBadge(channel: ch)
                        }
                    }
                    Text(curProg?.title ?? ch.bucket)
                        .font(DialbirdTheme.font(12))
                        .foregroundStyle(theme.textMuted)
                        .lineLimit(1)
                }
                .frame(width: 210, alignment: .leading)
            }
        }
        .buttonStyle(.dialbirdFocus)
        .playbackLaunchFocus()
    }

    @ViewBuilder
    private func quickJumpStrip(_ st: MainUiState) -> some View {
        let mods = st.enabledModules
        DialbirdShelf {
            HStack(spacing: 10) {
                if mods.iptvLive {
                    Button { model.store.selectSection(section: .tvGuide) } label: {
                        DialbirdPill(title: model.loc("nav_tv_guide"), icon: "tv")
                    }.buttonStyle(.dialbirdPillFocus)
                    if st.multiViewBudget.isMultiViewSupported {
                        Button { model.store.selectSection(section: .multiView) } label: {
                            DialbirdPill(title: model.loc("nav_multi_view"), icon: "square.grid.2x2")
                        }.buttonStyle(.dialbirdPillFocus)
                    }
                }
                if mods.effectiveSports {
                    Button { model.store.selectSection(section: .sports) } label: {
                        DialbirdPill(title: model.loc("nav_sports"), icon: "sportscourt")
                    }.buttonStyle(.dialbirdPillFocus)
                }
                if mods.effectiveDvr {
                    Button { model.store.selectSection(section: .recordings) } label: {
                        DialbirdPill(title: model.loc("nav_recordings"), icon: "record.circle")
                    }.buttonStyle(.dialbirdPillFocus)
                }
                if st.showOnDemandTab && mods.hasAnyVod {
                    let promotePlex = mods.isPlexOnly || (mods.pinPlexRail && mods.plex)
                    Button { model.store.selectSection(section: .vodLibrary) } label: {
                        DialbirdPill(
                            title: model.loc(promotePlex ? "plex_label" : "nav_on_demand"),
                            icon: promotePlex ? "play.rectangle.on.rectangle.fill" : "film.stack"
                        )
                    }.buttonStyle(.dialbirdPillFocus)
                }
                if mods.localMedia {
                    Button { model.store.selectSection(section: .localLibrary) } label: {
                        DialbirdPill(title: model.loc("nav_local_library"), icon: "folder.fill")
                    }.buttonStyle(.dialbirdPillFocus)
                }
            }
        }
    }

    @ViewBuilder
    private func simpleTvHomeContent(
        _ st: MainUiState,
        favoriteChannels: [ChannelEntity],
        recentChannels: [ChannelEntity],
        nowNextByChannel: [String: AppleNowNextProgram],
        unifiedCw: [UnifiedContinueWatchingItem],
        mods: EnabledAppModules,
        vodParentalLocked: Bool
    ) -> some View {
        let primaryChannels = favoriteChannels.isEmpty ? recentChannels : favoriteChannels
        VStack(alignment: .leading, spacing: 24) {
            HStack {
                VStack(alignment: .leading, spacing: 4) {
                    Text(model.loc("home_simple_tv_title"))
                        .font(DialbirdTheme.font(28, weight: .bold))
                        .foregroundStyle(theme.textPrimary)
                    if !railShowsPassiveStatus {
                        Text(model.syncStatusText)
                            .font(DialbirdTheme.font(13))
                            .foregroundStyle(theme.textMuted)
                    }
                }
                Spacer()
                if !st.isMutationRestricted {
                    Button {
                        model.store.setSimpleTvMode(enabled: false)
                    } label: {
                        DialbirdPill(title: model.loc("home_simple_tv_exit"), icon: "rectangle.grid.2x2")
                    }
                    .buttonStyle(.dialbirdPillFocus)
                }
            }

            if !primaryChannels.isEmpty {
                sectionHeader(
                    favoriteChannels.isEmpty ? model.loc("home_on_now") : model.loc("home_on_now_favorites"),
                    icon: "tv.fill"
                )
                LazyVGrid(columns: [GridItem(.adaptive(minimum: st.isTvDevice ? 260 : 210), spacing: 14)], spacing: 14) {
                    ForEach(primaryChannels.prefix(12), id: \.channelId) { ch in
                        Button {
                            let curProg = nowNextByChannel[ch.channelId]?.current
                            model.store.openChannelInSinglePlayer(
                                channel: ch,
                                feedOptions: [],
                                activeFeedIdx: 0,
                                gameId: nil,
                                originTeamKey: nil,
                                guideProgramStartSec: curProg.map { KotlinLong(value: $0.startEpochSec) }
                            )
                        } label: {
                            DialbirdSurfaceCard(padding: 16) {
                                HStack(spacing: 12) {
                                    ChannelLogoBadge(logoUrl: ch.logoUrl, title: ch.title, size: 48)
                                    VStack(alignment: .leading, spacing: 4) {
                                        Text(model.store.resolveDisplayChannelTitle(channel: ch, state: st))
                                            .font(DialbirdTheme.font(16, weight: .bold))
                                            .foregroundStyle(theme.textPrimary)
                                            .lineLimit(2)
                                        Text(ch.bucket)
                                            .font(DialbirdTheme.font(12))
                                            .foregroundStyle(theme.textMuted)
                                            .lineLimit(1)
                                    }
                                    Spacer()
                                }
                            }
                        }
                        .buttonStyle(.dialbirdFocus)
                        .playbackLaunchFocus()
                    }
                }
            }

            if !unifiedCw.isEmpty {
                sectionHeader(model.loc("home_continue_watching_title"), icon: "play.circle.fill")
                DialbirdShelf {
                    LazyHStack(spacing: 12) {
                        ForEach(unifiedCw.prefix(8), id: \.key) { item in
                            unifiedContinueWatchingCard(item)
                        }
                    }
                }
            }

            DialbirdShelf {
                HStack(spacing: 14) {
                    if mods.iptvLive {
                        Button { model.store.selectSection(section: .tvGuide) } label: {
                            DialbirdPill(title: model.loc("nav_tv_guide"), isSelected: true, icon: "tv")
                        }.buttonStyle(.dialbirdPillFocus)
                    }
                    if st.showOnDemandTab && mods.hasAnyVod && !vodParentalLocked {
                        Button { model.store.selectSection(section: .vodLibrary) } label: {
                            DialbirdPill(title: model.loc("nav_on_demand"), icon: "film.stack")
                        }.buttonStyle(.dialbirdPillFocus)
                    }
                    Button { model.store.selectSection(section: .settings) } label: {
                        DialbirdPill(title: model.loc("nav_settings"), icon: "gearshape")
                    }.buttonStyle(.dialbirdPillFocus)
                }
            }
        }
        .padding(22)
    }

    @ViewBuilder
    private func unifiedContinueWatchingCard(_ item: UnifiedContinueWatchingItem) -> some View {
        let pct = min(1.0, max(0.0, Double(item.completionPercent) / 100.0))
        let copyGroup = model.catalogSlice.unifiedWorkCopyGroups.first { group in
            group.copies.contains { $0.underlyingItem?.key == item.key || $0.copyKey == item.key }
        }
        DialbirdSurfaceCard(padding: 12) {
            VStack(alignment: .leading, spacing: 8) {
                HStack {
                    Text(continueWatchingSourceLabel(item.source))
                        .font(DialbirdTheme.font(10, weight: .bold))
                        .foregroundStyle(theme.accentText)
                    if let copyGroup, copyGroup.hasMultipleCopies {
                        Text(model.loc("work_copy_count_badge", Int64(copyGroup.copies.count)))
                            .font(DialbirdTheme.font(10, weight: .bold))
                            .padding(.horizontal, 6)
                            .padding(.vertical, 2)
                            .background(Capsule().fill(theme.pillIdle))
                            .foregroundStyle(theme.textPrimary)
                    }
                    Spacer()
                    Text("\(item.completionPercent)%")
                        .font(DialbirdTheme.font(10, weight: .semibold))
                        .foregroundStyle(theme.textMuted)
                }
                Text(item.title)
                    .font(DialbirdTheme.font(14, weight: .semibold))
                    .foregroundStyle(theme.textPrimary)
                    .lineLimit(2)
                if !item.subtitle.isEmpty {
                    Text(item.subtitle)
                        .font(DialbirdTheme.font(11))
                        .foregroundStyle(theme.textMuted)
                        .lineLimit(1)
                }
                ProgressView(value: pct)
                    .tint(theme.accent)
                ViewThatFits(in: .horizontal) {
                    HStack(spacing: 8) { continueWatchingActions(item, copyGroup: copyGroup) }
                        .fixedSize(horizontal: true, vertical: false)
                    VStack(alignment: .leading, spacing: 8) { continueWatchingActions(item, copyGroup: copyGroup) }
                }
            }
            .frame(width: 248, alignment: .leading)
        }
    }

    @ViewBuilder
    private func continueWatchingActions(_ item: UnifiedContinueWatchingItem, copyGroup: UnifiedWorkCopyGroup?) -> some View {
        Button(model.loc("common_resume")) {
            model.store.openUnifiedContinueWatchingItem(item: item, startOver: false)
        }
        .buttonStyle(.dialbirdPrimary)
        .playbackLaunchFocus()
        .tint(theme.accent)
        Button(model.loc("vod_play_from_start")) {
            model.store.openUnifiedContinueWatchingItem(item: item, startOver: true)
        }
        .buttonStyle(.bordered)
        if let copyGroup,
           copyGroup.hasMultipleCopies || (!model.shellSlice.isMutationRestricted && model.catalogSlice.unifiedWorkCopyGroups.count > 1) {
            Button(model.loc("work_copy_choose_btn")) {
                copyChooserGroupKey = copyGroup.workGroupKey
            }
            .buttonStyle(.bordered)
        }
    }

    private func continueWatchingSourceLabel(_ source: ContinueWatchingSource) -> String {
        switch source {
        case .plex: return "PLEX"
        case .jellyfin: return "JELLYFIN"
        case .dvrRecording: return "DVR"
        case .offlineVod: return "OFFLINE"
        case .replay: return "REPLAY"
        case .catchup: return "CATCH-UP"
        default: return "VOD"
        }
    }

    @ViewBuilder
    private func watchlistCard(_ item: VodWatchlistItem) -> some View {
        DialbirdWatchlistCard(item: item, cardWidth: 200, cardPadding: 12, titleFontSize: 14) {
            let kindLower = item.itemKind.lowercased()
            if kindLower == "jellyfin" {
                model.store.selectOnDemandSource(sourceKey: "jellyfin")
            } else if kindLower == "plex" {
                model.store.selectOnDemandSource(sourceKey: "plex")
            } else if !item.sourceId.isEmpty {
                model.store.selectOnDemandSource(sourceKey: item.sourceId)
            }
            model.store.selectSection(section: .vodLibrary)
        }
    }

    @ViewBuilder
    private func sectionHeader(_ title: String, icon: String) -> some View {
        HStack(spacing: 8) {
            Image(systemName: icon)
                .foregroundStyle(theme.accentText)
            Text(title)
                .font(DialbirdTheme.font(18, weight: .bold))
                .foregroundStyle(theme.textPrimary)
        }
    }
}

/// Cross-provider Work Copy Chooser sheet surfacing each copy's source, edition, availability,
/// conversion/exclusion explanation, Play/Resume actions, manual copy linking, and reversible Ungroup override (G02).
struct WorkCopyChooserSheet: View {
    @Environment(AppModel.self) private var model
    @Environment(\.dialbirdTheme) private var theme

    let group: UnifiedWorkCopyGroup
    let onDismiss: () -> Void
    @State private var showLinkPicker = false

    /// G02: Normalize `isolated:...` group keys into `manual:...` when persisting manual links
    /// (matching Compose `WorkCopyChooserDialog`).
    static func normalizedManualTargetGroupId(_ groupKey: String) -> String {
        if groupKey.hasPrefix("isolated:") {
            return "manual:" + groupKey.dropFirst("isolated:".count)
        }
        return groupKey
    }

    private var activeGroup: UnifiedWorkCopyGroup {
        model.catalogSlice.unifiedWorkCopyGroups.first(where: { $0.workGroupKey == group.workGroupKey }) ?? group
    }

    private var linkableCandidates: [(groupTitle: String, copy: WorkCopyOption)] {
        let currentKeys = Set(activeGroup.copies.map(\.copyKey))
        var result: [(String, WorkCopyOption)] = []
        var seen = Set<String>()
        for other in model.catalogSlice.unifiedWorkCopyGroups where other.workGroupKey != activeGroup.workGroupKey {
            for copy in other.copies where !currentKeys.contains(copy.copyKey) && seen.insert(copy.copyKey).inserted {
                result.append((other.title, copy))
            }
        }
        return result
    }

    var body: some View {
        let currentGroup = activeGroup
        let candidates = linkableCandidates
        NavigationStack {
            List {
                if !currentGroup.highestExcludedReason.isEmpty {
                    Section {
                        Text(currentGroup.highestExcludedReason)
                            .font(DialbirdTheme.font(12))
                            .foregroundStyle(theme.warning)
                    }
                }
                Section(currentGroup.editionLabel.isEmpty ? currentGroup.title : "\(currentGroup.title) · \(currentGroup.editionLabel)") {
                    ForEach(currentGroup.copies, id: \.copyKey) { copy in
                        workCopyRow(copy, in: currentGroup)
                    }
                }
                if !model.shellSlice.isMutationRestricted && !candidates.isEmpty {
                    Section(model.loc("work_copy_link_section_title")) {
                        Button(model.loc("work_copy_link_another_btn")) {
                            withAnimation { showLinkPicker.toggle() }
                        }
                        .buttonStyle(.bordered)
                        if showLinkPicker {
                            ForEach(candidates, id: \.copy.copyKey) { item in
                                Button {
                                    Task {
                                        let allKeys = Array(Set(currentGroup.copies.map(\.copyKey) + [item.copy.copyKey]))
                                        let targetId = Self.normalizedManualTargetGroupId(currentGroup.workGroupKey)
                                        await model.groupWorkCopies(allKeys, targetGroupId: targetId)
                                        _ = await model.refreshUnifiedWorkCopyGroups()
                                        showLinkPicker = false
                                    }
                                } label: {
                                    HStack(spacing: 8) {
                                        Text(workCopySourceLabel(item.copy.sourceKind))
                                            .font(DialbirdTheme.font(10, weight: .bold))
                                            .padding(.horizontal, 6)
                                            .padding(.vertical, 2)
                                            .background(Capsule().fill(theme.pillIdle))
                                            .foregroundStyle(theme.accentText)
                                        VStack(alignment: .leading, spacing: 2) {
                                            Text(item.groupTitle)
                                                .font(DialbirdTheme.font(13, weight: .semibold))
                                                .foregroundStyle(theme.textPrimary)
                                                .lineLimit(1)
                                            if !item.copy.editionLabel.isEmpty {
                                                Text(item.copy.editionLabel)
                                                    .font(DialbirdTheme.font(11))
                                                    .foregroundStyle(theme.textMuted)
                                                    .lineLimit(1)
                                            }
                                        }
                                        Spacer()
                                        Image(systemName: "link.badge.plus")
                                            .foregroundStyle(theme.accentText)
                                    }
                                }
                            }
                        }
                    }
                }
            }
            .navigationTitle(model.loc("work_copy_chooser_title"))
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button(model.loc("common_close")) { onDismiss() }
                }
            }
        }
    }

    @ViewBuilder
    private func workCopyRow(_ copy: WorkCopyOption, in currentGroup: UnifiedWorkCopyGroup) -> some View {
        let canPlay = copy.available == .available || copy.available == .offlineOnly
        let hasResume = copy.resumePositionMs > 10_000
        VStack(alignment: .leading, spacing: 6) {
            HStack(spacing: 8) {
                Text(workCopySourceLabel(copy.sourceKind))
                    .font(DialbirdTheme.font(11, weight: .bold))
                    .padding(.horizontal, 6)
                    .padding(.vertical, 2)
                    .background(Capsule().fill(theme.pillIdle))
                    .foregroundStyle(theme.accentText)
                if !copy.editionLabel.isEmpty {
                    Text(copy.editionLabel)
                        .font(DialbirdTheme.font(13, weight: .semibold))
                        .foregroundStyle(theme.textPrimary)
                        .lineLimit(1)
                }
                Spacer()
                Text(copy.available.name)
                    .font(DialbirdTheme.font(10, weight: .bold))
                    .foregroundStyle(canPlay ? theme.liveGreen : theme.warning)
            }

            let metaParts: [String] = [
                copy.durationMs > 0 ? DialbirdTimeFormatter.formatDuration(ms: copy.durationMs) : nil,
                hasResume ? model.loc("work_copy_resume_at", DialbirdTimeFormatter.formatDuration(ms: copy.resumePositionMs)) : nil,
            ].compactMap { $0 }
            if !metaParts.isEmpty {
                Text(metaParts.joined(separator: " · "))
                    .font(DialbirdTheme.font(11))
                    .foregroundStyle(theme.textMuted)
            }

            if !copy.conversionSummary.isEmpty {
                Text(copy.conversionSummary)
                    .font(DialbirdTheme.font(11))
                    .foregroundStyle(theme.textMuted)
            }
            if !copy.exclusionReason.isEmpty {
                Text(copy.exclusionReason)
                    .font(DialbirdTheme.font(11))
                    .foregroundStyle(theme.warning)
            }

            HStack(spacing: 8) {
                if canPlay {
                    Button(hasResume ? model.loc("common_resume") : model.loc("common_play")) {
                        onDismiss()
                        _ = model.openUnifiedContinueWatchingCopy(copy, startOver: false)
                    }
                    .buttonStyle(.dialbirdPrimary)
                    .tint(theme.accent)

                    if hasResume {
                        Button(model.loc("player_start_over")) {
                            onDismiss()
                            _ = model.openUnifiedContinueWatchingCopy(copy, startOver: true)
                        }
                        .buttonStyle(.bordered)
                    }
                }
                if currentGroup.copies.count > 1 && !model.shellSlice.isMutationRestricted {
                    Button(model.loc("work_copy_ungroup_btn")) {
                        Task {
                            await model.ungroupWorkCopy(copy.copyKey)
                            _ = await model.refreshUnifiedWorkCopyGroups()
                            onDismiss()
                        }
                    }
                    .buttonStyle(.bordered)
                }
            }
        }
        .padding(.vertical, 4)
    }

    private func workCopySourceLabel(_ kind: WorkCopySourceKind) -> String {
        switch kind {
        case .plex: return "PLEX"
        case .jellyfin: return "JELLYFIN"
        case .localFile: return "LOCAL"
        case .offlineDownload: return "OFFLINE"
        case .savedRecording: return "DVR"
        case .iptvVod: return "VOD"
        default: return kind.name
        }
    }
}
