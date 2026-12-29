import SwiftUI
import DialbirdCore

enum SportsGameStatusText {
    /// Scheduled games are formatted from `startTs`: the feed's own status text is English with a US Eastern time.
    static func resolve(
        game: GameEventItem,
        spoilerSafe: Bool,
        alwaysIncludeDate: Bool,
        use24Hour: Bool,
        timeZone: TimeZone,
        locale: Locale,
        localize: (String) -> String
    ) -> String {
        let category = GameScorecardPolicy.shared.classifyGameStatus(game: game)
        if category == .postponed { return localize("sports_status_postponed") }
        if category == .canceled { return localize("sports_status_canceled") }
        if category == .scheduled && game.startTs > 0 {
            var calendar = Calendar.current
            calendar.timeZone = timeZone
            let start = Date(timeIntervalSince1970: TimeInterval(game.startTs))
            if !alwaysIncludeDate && calendar.isDateInToday(start) {
                return DialbirdTimeFormatter.formatClockTime(epochSec: game.startTs, use24Hour: use24Hour, timeZone: timeZone, locale: locale)
            }
            return DialbirdTimeFormatter.formatDateAndTime(epochMs: game.startTs * 1000, use24Hour: use24Hour, timeZone: timeZone, locale: locale)
        }
        let detail = game.statusDetail.trimmingCharacters(in: .whitespacesAndNewlines)
        if category != .scheduled && (spoilerSafe || detail.isEmpty) {
            return localize(game.isCompleted ? "sports_status_final" : "common_live")
        }
        if detail.isEmpty { return localize("sports_status_scheduled") }
        if detail.caseInsensitiveCompare("Provider listing") == .orderedSame {
            return localize("sports_status_provider_listing")
        }
        return detail
    }
}

struct SportsHubView: View {
    @Environment(AppModel.self) private var model
    @Environment(\.dialbirdTheme) private var theme
    @State private var replayQuery = ""
    @State private var showStandingsSheet = false
    @State private var standingsLeagueKey = ""
    @State private var showBoxScoreSheet = false
    @State private var boxScoreGame: GameEventItem?

    var body: some View {
        let _ = model.sportsRevision
        let st = model.currentState
        let liveGames = st.games.filter { $0.isLive }
        let spoilerSafe = st.scoreAlertsSpoilerSafe
        VStack(spacing: 0) {
            headerBar(st)

            switch st.activeSportsTab {
            case .myTeams:
                myTeamsContent(st)
            case .replays:
                replaysContent(st)
            default:
                gameHubContent(st)
            }
        }
        .task(id: "\(st.enabledModules.effectiveSports)-\(st.effectiveParentRules.enabled)-\(st.effectiveParentRules.restricted)-\(spoilerSafe)-\(liveGames.map { "\($0.gameId):\($0.statusDetail)" }.joined(separator: ","))") {
            model.syncTopShelfSports(games: liveGames)
        }
        .onChange(of: model.shellSlice.isSinglePlayerOpen) { _, playing in
            if playing {
                showStandingsSheet = false
                showBoxScoreSheet = false
            }
        }
        .sheet(isPresented: $showStandingsSheet) {
            standingsSheet(st)
        }
        .sheet(isPresented: $showBoxScoreSheet) {
            boxScoreSheet(st)
        }
    }

    @ViewBuilder
    private func headerBar(_ st: MainUiState) -> some View {
        VStack(alignment: .leading, spacing: 10) {
            let header = HStack {
                Text(model.loc("nav_sports"))
                    .font(DialbirdTheme.font(22, weight: .bold))
                    .foregroundStyle(theme.textPrimary)
                Spacer()
                if st.activeSportsTab == .gameHub && !st.effectiveParentRules.restricted {
                    Button {
                        let nonAll = st.availableLeagues.first { $0.key != "all" }?.key ?? "nfl"
                        let initial = (st.selectedLeague != "all") ? st.selectedLeague : nonAll
                        standingsLeagueKey = initial
                        showStandingsSheet = true
                        _ = model.store.loadLeagueStandings(sportSlug: "", leagueSlug: initial, forceRefresh: false)
                    } label: {
                        DialbirdPill(title: model.loc("sports_standings"), icon: "list.number")
                    }
                    .buttonStyle(.dialbirdPillFocus)
                }
                Button {
                    model.store.refreshSportsData(force: true)
                } label: {
                    DialbirdPill(title: model.loc("sports_refresh_events"), icon: "arrow.clockwise")
                }
                .buttonStyle(.dialbirdPillFocus)
            }

            ViewThatFits(in: .horizontal) {
                header
                DialbirdShelf { header }
            }

            let replaysLocked = st.effectiveParentRules.restricted && st.effectiveParentRules.lockReplays
            Picker("", selection: Binding(
                get: { st.activeSportsTab },
                set: { model.store.selectSportsSubTab(tab: $0) }
            )) {
                Text(model.loc("nav_sports_event_guide")).tag(SportsSubTab.gameHub)
                Text(model.loc("nav_sports_my_teams")).tag(SportsSubTab.myTeams)
                // M15: Hide Replays tab when parental Lock replays is active.
                if !replaysLocked {
                    Text(model.loc("nav_sports_game_replays")).tag(SportsSubTab.replays)
                }
            }
            .pickerStyle(.segmented)
            .onChange(of: replaysLocked) { _, locked in
                if locked && st.activeSportsTab == .replays {
                    model.store.selectSportsSubTab(tab: .gameHub)
                }
            }
            .onAppear {
                if replaysLocked && st.activeSportsTab == .replays {
                    model.store.selectSportsSubTab(tab: .gameHub)
                }
            }

            if st.activeSportsTab == .gameHub {
                DialbirdShelf {
                    HStack(spacing: 8) {
                        Button {
                            model.store.selectLeague(leagueKey: "all")
                        } label: {
                            DialbirdPill(title: model.loc("sports_all_events"), isSelected: st.selectedLeague == "all")
                        }
                        .buttonStyle(.dialbirdPillFocus)
                        ForEach(st.availableLeagues.filter { $0.key != "all" }, id: \.key) { league in
                            Button {
                                model.store.selectLeague(leagueKey: league.key)
                            } label: {
                                DialbirdPill(title: league.label, isSelected: st.selectedLeague == league.key)
                            }
                            .buttonStyle(.dialbirdPillFocus)
                        }
                    }
                }
            }
        }
        .padding(.horizontal, 18)
        .padding(.vertical, 12)
        .background(theme.drawer.overlay(alignment: .bottom) { Divider().overlay(theme.cardDivider) })
    }

    @ViewBuilder
    private func gameHubContent(_ st: MainUiState) -> some View {
        let tz = DialbirdTimeFormatter.resolvedTimeZone(useDeviceLocal: st.useDeviceLocalTimezone, manualId: st.manualTimezoneId)
        let games = filteredGames(st)
        ScrollView {
            if games.isEmpty {
                DialbirdSurfaceCard {
                    VStack(alignment: .leading, spacing: 8) {
                        Text(model.loc("sports_no_events_title"))
                            .font(DialbirdTheme.font(16, weight: .bold))
                            .foregroundStyle(theme.textPrimary)
                        Text(model.loc("sports_no_events_body"))
                            .font(DialbirdTheme.font(13))
                            .foregroundStyle(theme.textMuted)
                    }
                    .frame(maxWidth: .infinity, alignment: .leading)
                }
                .padding(18)
            } else {
                LazyVGrid(columns: [GridItem(.adaptive(minimum: 300), spacing: 12)], spacing: 12) {
                    ForEach(games, id: \.gameId) { game in
                        TimelineView(.everyMinute) { tick in
                            gameCard(game, state: st, tz: tz, now: tick.date)
                        }
                    }
                }
                .padding(18)
            }
        }
    }

    @ViewBuilder
    private func gameCard(_ game: GameEventItem, state st: MainUiState, tz: TimeZone, now: Date) -> some View {
        let nowSec = Int64(now.timeIntervalSince1970)
        let spoilerSafe = st.scoreAlertsSpoilerSafe
        let category = GameScorecardPolicy.shared.classifyGameStatus(game: game)
        let isUpcoming = category == .scheduled && game.startTs > nowSec
        let showScore = !spoilerSafe && (game.isLive || game.isCompleted) && category != .postponed && category != .canceled
        let reminderChannelId = game.primaryChannelId ?? game.feeds.first?.channelId

        DialbirdSurfaceCard(padding: 14) {
            VStack(alignment: .leading, spacing: 10) {
                HStack {
                    Text(game.leagueLabel)
                        .font(DialbirdTheme.font(11, weight: .bold))
                        .foregroundStyle(game.isLive ? theme.liveGreen : theme.accentText)
                    Spacer()
                    Text(gameStatusText(game, state: st, tz: tz, alwaysIncludeDate: false))
                        .font(DialbirdTheme.font(11, weight: .medium))
                        .foregroundStyle(theme.textMuted)
                }

                Text(game.title)
                    .multilineTextAlignment(.leading)
                    .font(DialbirdTheme.font(15, weight: .bold))
                    .foregroundStyle(theme.textPrimary)
                    .lineLimit(2)

                if !game.awayTeam.name.isEmpty && !game.homeTeam.name.isEmpty {
                    let awayLabel = game.awayTeam.shortName.isEmpty ? game.awayTeam.name : game.awayTeam.shortName
                    let homeLabel = game.homeTeam.shortName.isEmpty ? game.homeTeam.name : game.homeTeam.shortName
                    HStack {
                        Text(!showScore ? awayLabel : "\(awayLabel) \(game.awayTeam.score)".trimmingCharacters(in: .whitespaces))
                        Spacer()
                        Text(!showScore ? homeLabel : "\(homeLabel) \(game.homeTeam.score)".trimmingCharacters(in: .whitespaces))
                    }
                    .font(DialbirdTheme.font(13, weight: .semibold))
                    .foregroundStyle(theme.textMuted)
                }

                if !game.broadcastNetworks.isEmpty {
                    Text(game.broadcastNetworks.joined(separator: " · "))
                        .font(DialbirdTheme.font(11))
                        .foregroundStyle(theme.textSubtle)
                        .lineLimit(1)
                }

                DialbirdShelf {
                    HStack(spacing: 8) {
                        let allowReplay = !(st.effectiveParentRules.restricted && st.effectiveParentRules.lockReplays)
                        let hasReplay = game.matchedReplay != nil || (game.catchupChannelId != nil && game.catchupProgram != nil)
                        if allowReplay && hasReplay && (game.isCompleted || game.feeds.isEmpty) {
                            Button(model.loc("sports_action_watch_replay")) {
                                model.store.openGameReplayIfAvailable(game: game, originTeamKey: nil)
                            }
                            .buttonStyle(.dialbirdPrimary)
                            .playbackLaunchFocus()
                            .tint(theme.accent)
                        } else if !game.feeds.isEmpty {
                            Button(game.isLive ? model.loc("sports_action_watch_live") : model.loc("sports_action_open_channel")) {
                                model.store.openGameInSinglePlayer(game: game, feedIndex: 0, originTeamKey: nil)
                            }
                            .buttonStyle(.dialbirdPrimary)
                            .playbackLaunchFocus()
                            .tint(theme.accent)

                            Button(model.loc("sports_add_multiview")) {
                                model.store.addGameToMultiView(game: game, feedIndex: 0)
                            }
                            .buttonStyle(.bordered)
                        }

                        let reminder = ReminderLookup.forGame(gameId: game.gameId, in: st.reminders)
                        let remindChannelId = reminderChannelId ?? ""
                        if isUpcoming, !st.isMutationRestricted, reminder != nil || !remindChannelId.isEmpty {
                            Button(model.loc(reminder == nil ? "sports_remind_me" : "sports_action_remove_reminder")) {
                                if let reminder {
                                    model.store.cancelReminder(reminderId: reminder.reminderId)
                                } else {
                                    model.store.scheduleReminder(
                                        title: game.title,
                                        subtitle: game.leagueLabel,
                                        channelId: remindChannelId,
                                        gameId: game.gameId,
                                        triggerEpochSec: game.startTs
                                    )
                                }
                            }
                            .buttonStyle(.bordered)
                            .tint(reminder == nil ? nil : theme.accent)
                        }

                        if !game.espnEventId.isEmpty && (game.isLive || game.isCompleted) && !st.effectiveParentRules.restricted {
                            Button(model.loc("sports_box_score")) {
                                boxScoreGame = game
                                showBoxScoreSheet = true
                                _ = model.store.loadGameBoxScore(
                                    sportSlug: "",
                                    leagueSlug: game.league,
                                    eventId: game.espnEventId,
                                    forceRefresh: false
                                )
                            }
                            .buttonStyle(.bordered)
                        }
                    }
                }
            }
            .frame(maxWidth: .infinity, alignment: .leading)
        }
    }

    private func gameStatusText(_ game: GameEventItem, state st: MainUiState, tz: TimeZone, alwaysIncludeDate: Bool) -> String {
        SportsGameStatusText.resolve(
            game: game,
            spoilerSafe: st.scoreAlertsSpoilerSafe,
            alwaysIncludeDate: alwaysIncludeDate,
            use24Hour: st.use24HourTime,
            timeZone: tz,
            locale: model.activeLocale,
            localize: { model.loc($0) }
        )
    }

    @ViewBuilder
    private func myTeamsContent(_ st: MainUiState) -> some View {
        let tz = DialbirdTimeFormatter.resolvedTimeZone(useDeviceLocal: st.useDeviceLocalTimezone, manualId: st.manualTimezoneId)
        ScrollView {
            VStack(alignment: .leading, spacing: 18) {
                if !st.myTeams.isEmpty {
                    ForEach(st.myTeams, id: \.key) { card in
                        DialbirdSurfaceCard {
                            VStack(alignment: .leading, spacing: 8) {
                                Text(card.displayName)
                                    .font(DialbirdTheme.font(16, weight: .bold))
                                    .foregroundStyle(theme.textPrimary)
                                if let live = card.liveGame {
                                    Button("\(model.loc("common_live")): \(live.title)") {
                                        model.store.openGameInSinglePlayer(game: live, feedIndex: 0, originTeamKey: card.key)
                                    }
                                    .buttonStyle(.dialbirdPrimary)
                                    .playbackLaunchFocus()
                                    .tint(theme.accent)
                                } else if let next = card.nextGame {
                                    let nextDetail = gameStatusText(next, state: st, tz: tz, alwaysIncludeDate: true)
                                    Text("\(next.title) · \(nextDetail)")
                                        .font(DialbirdTheme.font(13))
                                        .foregroundStyle(theme.textMuted)
                                } else {
                                    Text(model.loc("sports_no_upcoming_for_team", card.displayName))
                                        .font(DialbirdTheme.font(12))
                                        .foregroundStyle(theme.textSubtle)
                                }
                            }
                            .frame(maxWidth: .infinity, alignment: .leading)
                        }
                    }
                }

                Text(model.loc("sports_choose_teams"))
                    .font(DialbirdTheme.font(16, weight: .bold))
                    .foregroundStyle(theme.textPrimary)

                LazyVGrid(columns: [GridItem(.adaptive(minimum: 180), spacing: 8)], spacing: 8) {
                    ForEach(st.myTeamEntities, id: \.teamKey) { team in
                        Button {
                            model.store.toggleMyTeamEnabled(teamKey: team.teamKey, enabled: !team.enabled)
                        } label: {
                            DialbirdPill(title: team.displayName, isSelected: team.enabled)
                        }
                        .buttonStyle(.dialbirdPillFocus)
                    }
                }
            }
            .padding(18)
        }
    }

    @ViewBuilder
    private func replaysContent(_ st: MainUiState) -> some View {
        let q = replayQuery.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
        let locked = st.effectiveParentRules.restricted && st.effectiveParentRules.lockReplays
        let catchups = availableCatchups(st, query: q)
        let filtered = locked ? [] : q.isEmpty ? st.sportsReplays : st.sportsReplays.filter {
            $0.title.lowercased().contains(q) || $0.categoryName.lowercased().contains(q)
        }
        VStack(spacing: 12) {
            TextField(model.loc("sports_search_replays"), text: $replayQuery)
                .dialbirdTextFieldStyle()
                .padding(.horizontal, 18)
                .padding(.top, 12)

            ScrollView {
                LazyVStack(spacing: 10) {
                    ForEach(catchups, id: \.gameId) { game in
                        Button {
                            model.store.openGameReplayIfAvailable(game: game, originTeamKey: nil)
                        } label: {
                            DialbirdSurfaceCard {
                                Label(game.title, systemImage: "play.circle")
                                    .multilineTextAlignment(.leading)
                                    .frame(maxWidth: .infinity, alignment: .leading)
                            }
                        }
                        .buttonStyle(.dialbirdFocus)
                        .playbackLaunchFocus()
                    }
                    ForEach(filtered, id: \.replayId) { replay in
                        Button {
                            model.store.openSportsReplay(
                                replay: replay,
                                gameId: nil,
                                originTeamKey: nil,
                                startOver: false,
                                overrideStartPositionMs: PlaybackConstants.shared.TIME_UNSET
                            )
                        } label: {
                            DialbirdSurfaceCard {
                                HStack {
                                    VStack(alignment: .leading, spacing: 4) {
                                        Text(replay.title)
                                            .multilineTextAlignment(.leading)
                                            .font(DialbirdTheme.font(14, weight: .semibold))
                                            .foregroundStyle(theme.textPrimary)
                                        Text(replay.categoryName)
                                            .font(DialbirdTheme.font(12))
                                            .foregroundStyle(theme.textMuted)
                                    }
                                    Spacer()
                                    Image(systemName: "play.circle.fill")
                                        .font(.system(size: 24))
                                        .foregroundStyle(theme.accentText)
                                }
                            }
                        }
                        .buttonStyle(.dialbirdFocus)
                        .playbackLaunchFocus()
                    }
                }
                .padding(18)
            }
        }
    }

    @ViewBuilder
    private func standingsSheet(_ st: MainUiState) -> some View {
        let leagues = st.availableLeagues.filter { $0.key != "all" }
        let selectedKey = standingsLeagueKey.isEmpty ? (leagues.first?.key ?? "nfl") : standingsLeagueKey
        // M141: Only fall back to activeStandings when it matches the selected league key.
        let standings = st.sports.standingsByLeague[selectedKey.lowercased()]
            ?? st.sports.activeStandings.flatMap { $0.leagueKey.caseInsensitiveCompare(selectedKey) == .orderedSame ? $0 : nil }

        NavigationStack {
            VStack(spacing: 12) {
                if !leagues.isEmpty {
                    DialbirdShelf {
                        HStack(spacing: 8) {
                            ForEach(leagues, id: \.key) { league in
                                Button {
                                    standingsLeagueKey = league.key
                                    _ = model.store.loadLeagueStandings(sportSlug: "", leagueSlug: league.key, forceRefresh: false)
                                } label: {
                                    DialbirdPill(title: league.label, isSelected: selectedKey == league.key)
                                }
                                .buttonStyle(.dialbirdPillFocus)
                            }
                        }
                        .padding(.horizontal)
                    }
                }

                if st.sports.isLoadingStandings && standings == nil {
                    Spacer()
                    ProgressView()
                    Spacer()
                } else if let standings, !standings.groups.isEmpty {
                    List {
                        if !standings.seasonLabel.isEmpty {
                            Section {
                                Text("\(standings.leagueLabel) · \(standings.seasonLabel)")
                                    .font(DialbirdTheme.font(13, weight: .bold))
                                    .foregroundStyle(.secondary)
                            }
                        }
                        ForEach(standings.groups, id: \.name) { group in
                            Section(group.name) {
                                ForEach(Array(group.entries.enumerated()), id: \.offset) { _, row in
                                    HStack(spacing: 8) {
                                        if let seed = row.seed {
                                            Text("\(seed.int32Value)")
                                                .font(.caption.monospacedDigit())
                                                .foregroundStyle(.secondary)
                                                .frame(width: 20, alignment: .leading)
                                        }
                                        Text(row.teamName)
                                            .font(DialbirdTheme.font(13, weight: .semibold))
                                            .lineLimit(1)
                                        Spacer()
                                        let record = row.ties.isEmpty || row.ties == "0"
                                            ? "\(row.wins)-\(row.losses)"
                                            : "\(row.wins)-\(row.losses)-\(row.ties)"
                                        Text(record)
                                            .font(.caption.monospacedDigit().bold())
                                        if !row.winPercent.isEmpty {
                                            Text(row.winPercent)
                                                .font(.caption.monospacedDigit())
                                                .foregroundStyle(.secondary)
                                        }
                                        if !row.gamesBack.isEmpty && row.gamesBack != "-" {
                                            Text("GB \(row.gamesBack)")
                                                .font(.caption2.monospacedDigit())
                                                .foregroundStyle(.secondary)
                                        }
                                        if !row.streak.isEmpty {
                                            Text(row.streak)
                                                .font(.caption2)
                                                .foregroundStyle(theme.accentText)
                                        }
                                    }
                                }
                            }
                        }
                    }
                } else {
                    Spacer()
                    Text(st.sports.standingsError ?? model.loc("sports_no_standings"))
                        .font(DialbirdTheme.font(14))
                        .foregroundStyle(.secondary)
                        .padding()
                    Spacer()
                }
            }
            .navigationTitle(model.loc("sports_standings"))
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button(model.loc("common_close")) { showStandingsSheet = false }
                }
                ToolbarItem(placement: .confirmationAction) {
                    Button(model.loc("common_refresh")) {
                        _ = model.store.loadLeagueStandings(sportSlug: "", leagueSlug: selectedKey, forceRefresh: true)
                    }
                }
            }
        }
    }

    @ViewBuilder
    private func boxScoreSheet(_ st: MainUiState) -> some View {
        let game = boxScoreGame
        // M141: Only fall back to activeBoxScore when it matches the selected game.
        let box = game.flatMap { g in
            st.sports.boxScoresByEventId[g.espnEventId]
                ?? st.sports.activeBoxScore.flatMap {
                    ($0.espnEventId == g.espnEventId || $0.gameId == g.gameId) ? $0 : nil
                }
        }

        NavigationStack {
            Group {
                if st.sports.isLoadingBoxScore && box == nil {
                    ProgressView()
                } else if let box {
                    List {
                        Section(game?.title ?? box.leagueKey.uppercased()) {
                            if !box.statusDetail.isEmpty {
                                Text(box.statusDetail)
                                    .font(DialbirdTheme.font(13, weight: .bold))
                                    .foregroundStyle(theme.liveGreen)
                            }
                            if let away = box.awayTeam {
                                HStack {
                                    Text(away.teamName).font(DialbirdTheme.font(15, weight: .bold))
                                    Spacer()
                                    if !away.linescores.isEmpty {
                                        Text(away.linescores.joined(separator: " · "))
                                            .font(.caption.monospacedDigit())
                                            .foregroundStyle(.secondary)
                                    }
                                    Text(away.score).font(DialbirdTheme.font(16, weight: .bold))
                                }
                            }
                            if let home = box.homeTeam {
                                HStack {
                                    Text(home.teamName).font(DialbirdTheme.font(15, weight: .bold))
                                    Spacer()
                                    if !home.linescores.isEmpty {
                                        Text(home.linescores.joined(separator: " · "))
                                            .font(.caption.monospacedDigit())
                                            .foregroundStyle(.secondary)
                                    }
                                    Text(home.score).font(DialbirdTheme.font(16, weight: .bold))
                                }
                            }
                        }

                        if !box.leadersSummary.isEmpty {
                            Section(model.loc("sports_leaders")) {
                                ForEach(box.leadersSummary, id: \.self) { line in
                                    Text(line).font(DialbirdTheme.font(13))
                                }
                            }
                        }

                        ForEach([box.awayTeam, box.homeTeam].compactMap { $0 }, id: \.teamName) { team in
                            if !team.teamStats.isEmpty {
                                Section("\(team.teamName) · \(model.loc("sports_team_stats"))") {
                                    ForEach(team.teamStats, id: \.name) { stat in
                                        HStack {
                                            Text(stat.label.isEmpty ? stat.name : stat.label)
                                            Spacer()
                                            Text(stat.displayValue).foregroundStyle(.secondary)
                                        }
                                    }
                                }
                            }
                            ForEach(team.playerCategories, id: \.name) { cat in
                                Section("\(team.abbreviation.isEmpty ? team.teamName : team.abbreviation) · \(cat.name)") {
                                    ForEach(cat.athletes.prefix(12), id: \.displayName) { athlete in
                                        HStack {
                                            Text(athlete.jersey.isEmpty ? athlete.displayName : "#\(athlete.jersey) \(athlete.displayName)")
                                                .font(DialbirdTheme.font(12, weight: .semibold))
                                                .lineLimit(1)
                                            Spacer()
                                            let summary = athlete.stats.prefix(4).map { "\(($0.first as? String) ?? ""):\(($0.second as? String) ?? "")" }.joined(separator: " ")
                                            Text(summary)
                                                .font(.caption2.monospacedDigit())
                                                .foregroundStyle(.secondary)
                                                .lineLimit(1)
                                        }
                                    }
                                }
                            }
                        }
                    }
                } else {
                    Text(st.sports.boxScoreError ?? model.loc("sports_no_box_score"))
                        .font(DialbirdTheme.font(14))
                        .foregroundStyle(.secondary)
                        .padding()
                }
            }
            .navigationTitle(model.loc("sports_box_score"))
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button(model.loc("common_close")) { showBoxScoreSheet = false }
                }
                if let game {
                    ToolbarItem(placement: .confirmationAction) {
                        Button(model.loc("common_refresh")) {
                            _ = model.store.loadGameBoxScore(
                                sportSlug: "",
                                leagueSlug: game.league,
                                eventId: game.espnEventId,
                                forceRefresh: true
                            )
                        }
                    }
                }
            }
        }
    }

    private func availableCatchups(_ st: MainUiState, query: String) -> [GameEventItem] {
        guard !(st.effectiveParentRules.restricted && st.effectiveParentRules.lockReplays) else { return [] }
        var seen = Set<String>()
        return (st.games + st.providerEvents).filter { game in
            game.isCompleted && game.matchedReplay == nil &&
                game.catchupChannelId != nil && game.catchupProgram != nil &&
                (query.isEmpty || game.title.lowercased().contains(query) || game.leagueLabel.lowercased().contains(query)) &&
                seen.insert(game.gameId).inserted
        }
    }

    private func filteredGames(_ st: MainUiState) -> [GameEventItem] {
        var seen = Set<String>()
        var deduped: [GameEventItem] = []
        for g in (st.games + st.providerEvents) where seen.insert(g.gameId).inserted {
            if st.selectedLeague == "all" || g.league.caseInsensitiveCompare(st.selectedLeague) == .orderedSame {
                deduped.append(g)
            }
        }
        return deduped
    }
}
