import SwiftUI
import DialbirdCore

struct WatchNowHomeView: View {
    @Environment(AppModel.self) private var model
    @Environment(\.dialbirdTheme) private var theme
    @Environment(\.dialbirdExpandedRailShowsStatus) private var railShowsPassiveStatus

    var body: some View {
        let st = model.uiState
        let mods = st.enabledModules
        let showIptv = mods.iptvLive
        let showSports = mods.effectiveSports
        let vodParentalLocked = st.effectiveParentRules.restricted && st.effectiveParentRules.lockReplays
        let showPlex = mods.plex && !vodParentalLocked && !st.plex.homeSessionLocked

        // P30: Resolve only favorite/recent channels in one bounded pass instead of building a full-catalog Dictionary.
        let channelById: [String: ChannelEntity] = {
            guard showIptv else { return [:] }
            var wanted = Set<String>(st.favoriteOrderIds)
            for id in st.recentChannelIds.prefix(10) { wanted.insert(id) }
            guard !wanted.isEmpty else { return [:] }
            var found: [String: ChannelEntity] = [:]
            found.reserveCapacity(wanted.count)
            for ch in st.visibleChannels {
                if wanted.contains(ch.channelId), found[ch.channelId] == nil {
                    found[ch.channelId] = ch
                    if found.count == wanted.count { break }
                }
            }
            return found
        }()
        let favoriteChannels = showIptv ? st.favoriteOrderIds.compactMap { channelById[$0] } : []
        let recentChannels = showIptv ? Array(st.recentChannelIds.compactMap { channelById[$0] }.prefix(10)) : []
        let liveGames = showSports ? Array(st.games.filter { $0.isLive }.prefix(8)) : []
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
            for ch in favoriteChannels {
                if seen.insert(ch.channelId).inserted { ids.append(ch.channelId) }
            }
            for ch in recentChannels {
                if seen.insert(ch.channelId).inserted { ids.append(ch.channelId) }
            }
            return ids
        }()
        let epgByChannel: [String: [EpgProgramEntity]] = !shortcutIds.isEmpty
            ? AppleModelBuilders.shared.programsForChannels(state: st, ids: shortcutIds)
            : [:]

        ScrollView {
            if st.simpleTvMode {
                simpleTvHomeContent(
                    st,
                    favoriteChannels: favoriteChannels,
                    recentChannels: recentChannels,
                    epgByChannel: epgByChannel,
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
                        ScrollView(.horizontal, showsIndicators: false) {
                            HStack(spacing: 12) {
                                ForEach(unifiedCw, id: \.key) { item in
                                    unifiedContinueWatchingCard(item)
                                }
                            }
                            .padding(.horizontal, 2)
                        }
                    } else if !st.continueWatching.isEmpty && (showIptv || mods.iptvVod || mods.jellyfin) {
                        sectionHeader(model.loc("vod_continue_watching"), icon: "play.circle.fill")
                        ScrollView(.horizontal, showsIndicators: false) {
                            HStack(spacing: 12) {
                                ForEach(st.continueWatching, id: \.itemKey) { item in
                                    continueWatchingCard(item)
                                }
                            }
                            .padding(.horizontal, 2)
                        }
                    }

                    if !activeWatchlist.isEmpty {
                        sectionHeader(model.loc("home_watchlist_title"), icon: "bookmark.fill")
                        ScrollView(.horizontal, showsIndicators: false) {
                            HStack(spacing: 12) {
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
                                ScrollView(.horizontal, showsIndicators: false) {
                                    HStack(spacing: 12) {
                                        ForEach(plexContinueItems, id: \.ratingKey) { item in
                                            Button {
                                                model.openPlexItemDetail(item)
                                            } label: {
                                                PlexPosterCard(item: item, plex: st.plex, seriesFirst: true)
                                                    .frame(width: st.isTvDevice ? 165 : 140)
                                            }
                                            .buttonStyle(.dialbirdFocus)
                                        }
                                    }
                                    .padding(.horizontal, 2)
                                }
                            }

                            if !plexHistoryItems.isEmpty {
                                sectionHeader(model.loc("plex_watch_history"), icon: "clock.arrow.circlepath")
                                ScrollView(.horizontal, showsIndicators: false) {
                                    HStack(spacing: 12) {
                                        ForEach(plexHistoryItems, id: \.ratingKey) { item in
                                            Button {
                                                model.openPlexItemDetail(item)
                                            } label: {
                                                PlexPosterCard(item: item, plex: st.plex, seriesFirst: true)
                                                    .frame(width: st.isTvDevice ? 165 : 140)
                                            }
                                            .buttonStyle(.dialbirdFocus)
                                        }
                                    }
                                    .padding(.horizontal, 2)
                                }
                            }

                            if !plexRecentItems.isEmpty {
                                sectionHeader(model.loc("home_plex_recently_added"), icon: "sparkles.tv.fill")
                                ScrollView(.horizontal, showsIndicators: false) {
                                    HStack(spacing: 12) {
                                        ForEach(plexRecentItems, id: \.ratingKey) { item in
                                            Button {
                                                model.openPlexItemDetail(item)
                                            } label: {
                                                PlexPosterCard(item: item, plex: st.plex)
                                                    .frame(width: st.isTvDevice ? 165 : 140)
                                            }
                                            .buttonStyle(.dialbirdFocus)
                                        }
                                    }
                                    .padding(.horizontal, 2)
                                }
                            }
                        }
                    }

                    if mods.hasAnyVod && !vodParentalLocked && !st.vodDownloads.isEmpty {
                        sectionHeader(model.loc("home_plex_downloads"), icon: "arrow.down.circle.fill")
                        ScrollView(.horizontal, showsIndicators: false) {
                            HStack(spacing: 12) {
                                ForEach(st.vodDownloads.prefix(8), id: \.downloadId) { dl in
                                    PlexOfflineDownloadRowCard(download: dl, isMutationRestricted: st.isMutationRestricted)
                                        .frame(width: 260)
                                }
                            }
                            .padding(.horizontal, 2)
                        }
                    }

                    if !favoriteChannels.isEmpty || !recentChannels.isEmpty {
                        let shortcutNowSec = Int64(Date().timeIntervalSince1970)
                        if !favoriteChannels.isEmpty {
                            sectionHeader(model.loc("home_on_now_favorites"), icon: "star.fill")
                            ScrollView(.horizontal, showsIndicators: false) {
                                HStack(spacing: 12) {
                                    ForEach(favoriteChannels, id: \.channelId) { ch in
                                        channelShortcutCard(ch, programs: epgByChannel[ch.channelId] ?? [], nowSec: shortcutNowSec, state: st)
                                    }
                                }
                                .padding(.horizontal, 2)
                            }
                        }

                        if !recentChannels.isEmpty {
                            sectionHeader(model.loc("home_on_now"), icon: "clock.arrow.circlepath")
                            ScrollView(.horizontal, showsIndicators: false) {
                                HStack(spacing: 12) {
                                    ForEach(recentChannels, id: \.channelId) { ch in
                                        channelShortcutCard(ch, programs: epgByChannel[ch.channelId] ?? [], nowSec: shortcutNowSec, state: st)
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
        }
        .task(id: "\(showSports)-\(st.effectiveParentRules.enabled)-\(st.effectiveParentRules.restricted)-\(spoilerSafe)-\(liveGames.map { "\($0.gameId):\($0.statusDetail)" }.joined(separator: ","))") {
            model.syncTopShelfSports(games: liveGames)
        }
        .task(id: "\(showPlex)-\(st.plex.isConfigured)-\(st.plex.activeHomeUserUuid)") {
            if showPlex && st.plex.isConfigured && st.plex.hubs.isEmpty && !st.plex.isLoadingHome {
                model.loadPlexHomeHubs(forceRefresh: false)
            }
        }
        .sheet(isPresented: Binding(
            get: { st.plex.detailItem != nil },
            set: { if !$0 { model.dismissPlexDetail() } }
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
                .buttonStyle(.borderedProminent)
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
                    .buttonStyle(.borderedProminent)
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
                    Button {
                        let pid = item.profileId.isEmpty ? model.uiState.activeProfile.id : item.profileId
                        model.store.clearWatchProgress(itemKey: item.itemKey, profileId: pid)
                    } label: {
                        Image(systemName: "xmark.circle.fill")
                            .foregroundStyle(theme.textSubtle)
                    }
                    .accessibilityLabel("\(model.loc("common_clear")), \(item.title)")
                    .buttonStyle(.dialbirdFocus(cornerRadius: 10))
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
                    .buttonStyle(.borderedProminent)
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
    private func channelShortcutCard(_ ch: ChannelEntity, programs: [EpgProgramEntity], nowSec: Int64, state st: MainUiState) -> some View {
        let curProg = programs.first { $0.startEpochSec <= nowSec && $0.endEpochSec > nowSec }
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
                        ChannelLogoBadge(logoUrl: ch.logoUrl, title: ch.title, size: 36)
                        VStack(alignment: .leading, spacing: 2) {
                            Text(model.store.resolveDisplayChannelTitle(channel: ch, state: st))
                                .font(DialbirdTheme.font(13, weight: .semibold))
                                .foregroundStyle(theme.textPrimary)
                                .lineLimit(1)
                            QualityTagBadge(heightPx: ch.heightPx, fpsTier: ch.fpsTier)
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
    }

    @ViewBuilder
    private func quickJumpStrip(_ st: MainUiState) -> some View {
        let mods = st.enabledModules
        ScrollView(.horizontal, showsIndicators: false) {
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
            }
        }
    }

    @ViewBuilder
    private func simpleTvHomeContent(
        _ st: MainUiState,
        favoriteChannels: [ChannelEntity],
        recentChannels: [ChannelEntity],
        epgByChannel: [String: [EpgProgramEntity]],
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
                if !st.isKidsModeRestricted {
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
                            let nowSec = Int64(Date().timeIntervalSince1970)
                            let curProg = epgByChannel[ch.channelId]?.first { $0.startEpochSec <= nowSec && $0.endEpochSec > nowSec }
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
                    }
                }
            }

            if !unifiedCw.isEmpty {
                sectionHeader(model.loc("home_continue_watching_title"), icon: "play.circle.fill")
                ScrollView(.horizontal, showsIndicators: false) {
                    HStack(spacing: 12) {
                        ForEach(unifiedCw.prefix(8), id: \.key) { item in
                            unifiedContinueWatchingCard(item)
                        }
                    }
                }
            }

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
        .padding(22)
    }

    @ViewBuilder
    private func unifiedContinueWatchingCard(_ item: UnifiedContinueWatchingItem) -> some View {
        let pct = min(1.0, max(0.0, Double(item.completionPercent) / 100.0))
        DialbirdSurfaceCard(padding: 12) {
            VStack(alignment: .leading, spacing: 8) {
                HStack {
                    Text(continueWatchingSourceLabel(item.source))
                        .font(DialbirdTheme.font(10, weight: .bold))
                        .foregroundStyle(theme.accentText)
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
                HStack(spacing: 8) {
                    Button(model.loc("common_resume")) {
                        model.store.openUnifiedContinueWatchingItem(item: item, startOver: false)
                    }
                    .buttonStyle(.borderedProminent)
                    .tint(theme.accent)
                    Button(model.loc("vod_play_from_start")) {
                        model.store.openUnifiedContinueWatchingItem(item: item, startOver: true)
                    }
                    .buttonStyle(.bordered)
                }
            }
            .frame(width: 248, alignment: .leading)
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
        DialbirdSurfaceCard(padding: 12) {
            VStack(alignment: .leading, spacing: 8) {
                HStack {
                    Text((item.sourceId == "jellyfin" ? "jellyfin" : item.itemKind).uppercased())
                        .font(DialbirdTheme.font(10, weight: .bold))
                        .foregroundStyle(theme.accentText)
                    Spacer()
                    Button {
                        _ = model.store.toggleVodWatchlist(item: item)
                    } label: {
                        Image(systemName: "bookmark.slash")
                            .foregroundStyle(theme.textSubtle)
                    }
                    .accessibilityLabel(model.loc("vod_watchlist_remove"))
                    .buttonStyle(.dialbirdFocus(cornerRadius: 8))
                }
                Button {
                    let kindLower = item.itemKind.lowercased()
                    if kindLower == "jellyfin" {
                        model.store.selectOnDemandSource(sourceKey: "jellyfin")
                    } else if kindLower == "plex" {
                        model.store.selectOnDemandSource(sourceKey: "plex")
                    } else if !item.sourceId.isEmpty {
                        model.store.selectOnDemandSource(sourceKey: item.sourceId)
                    }
                    model.store.selectSection(section: .vodLibrary)
                } label: {
                    VStack(alignment: .leading, spacing: 4) {
                        Text(item.title)
                            .font(DialbirdTheme.font(14, weight: .semibold))
                            .foregroundStyle(theme.textPrimary)
                            .lineLimit(2)
                        if !item.year.isEmpty {
                            Text(item.year)
                                .font(DialbirdTheme.font(11))
                                .foregroundStyle(theme.textMuted)
                        }
                    }
                    .frame(maxWidth: .infinity, alignment: .leading)
                }
                .buttonStyle(.dialbirdFocus(cornerRadius: 10))
            }
            .frame(width: 200, alignment: .leading)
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
