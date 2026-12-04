import SwiftUI
import DialbirdCore

struct SportsHubView: View {
    @Environment(AppModel.self) private var model
    @Environment(\.dialbirdTheme) private var theme
    @State private var replayQuery = ""

    var body: some View {
        let st = model.uiState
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
    }

    @ViewBuilder
    private func headerBar(_ st: MainUiState) -> some View {
        VStack(alignment: .leading, spacing: 10) {
            HStack {
                Text(model.loc("nav_sports"))
                    .font(DialbirdTheme.font(22, weight: .bold))
                    .foregroundStyle(theme.textPrimary)
                Spacer()
                Button {
                    model.store.refreshSportsData(force: true)
                } label: {
                    DialbirdPill(title: model.loc("sports_refresh_events"), icon: "arrow.clockwise")
                }
                .buttonStyle(.plain)
            }

            Picker("", selection: Binding(
                get: { st.activeSportsTab },
                set: { model.store.selectSportsSubTab(tab: $0) }
            )) {
                Text(model.loc("nav_sports_event_guide")).tag(SportsSubTab.gameHub)
                Text(model.loc("nav_sports_my_teams")).tag(SportsSubTab.myTeams)
                Text(model.loc("nav_sports_game_replays")).tag(SportsSubTab.replays)
            }
            .pickerStyle(.segmented)

            if st.activeSportsTab == .gameHub {
                ScrollView(.horizontal, showsIndicators: false) {
                    HStack(spacing: 8) {
                        ForEach(st.availableLeagues, id: \.key) { league in
                            Button {
                                model.store.selectLeague(leagueKey: league.key)
                            } label: {
                                DialbirdPill(title: league.label, isSelected: st.selectedLeague == league.key)
                            }
                            .buttonStyle(.plain)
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
                        gameCard(game, state: st, tz: tz)
                    }
                }
                .padding(18)
            }
        }
    }

    @ViewBuilder
    private func gameCard(_ game: GameEventItem, state st: MainUiState, tz: TimeZone) -> some View {
        DialbirdSurfaceCard(padding: 14) {
            VStack(alignment: .leading, spacing: 10) {
                HStack {
                    Text(game.leagueLabel)
                        .font(DialbirdTheme.font(11, weight: .bold))
                        .foregroundStyle(game.isLive ? theme.liveGreen : theme.accentText)
                    Spacer()
                    let statusText = game.statusDetail.isEmpty
                        ? DialbirdTimeFormatter.formatClockTime(epochSec: game.startTs, use24Hour: st.use24HourTime, timeZone: tz)
                        : game.statusDetail
                    Text(statusText)
                        .font(DialbirdTheme.font(11, weight: .medium))
                        .foregroundStyle(theme.textMuted)
                }

                Text(game.title)
                    .font(DialbirdTheme.font(15, weight: .bold))
                    .foregroundStyle(theme.textPrimary)
                    .lineLimit(2)

                if !game.awayTeam.name.isEmpty && !game.homeTeam.name.isEmpty {
                    HStack {
                        Text("\(game.awayTeam.shortName.isEmpty ? game.awayTeam.name : game.awayTeam.shortName) \(game.awayTeam.score)")
                        Spacer()
                        Text("\(game.homeTeam.shortName.isEmpty ? game.homeTeam.name : game.homeTeam.shortName) \(game.homeTeam.score)")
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

                HStack(spacing: 8) {
                    if !game.feeds.isEmpty {
                        Button(game.isLive ? model.loc("sports_action_watch_live") : model.loc("sports_action_open_channel")) {
                            model.store.openGameInSinglePlayer(game: game, feedIndex: 0, originTeamKey: nil)
                        }
                        .buttonStyle(.borderedProminent)
                        .tint(theme.accent)

                        Button(model.loc("sports_add_multiview")) {
                            model.store.addGameToMultiView(game: game, feedIndex: 0)
                        }
                        .buttonStyle(.bordered)
                    } else if game.matchedReplay != nil || game.catchupProgram != nil {
                        Button(model.loc("sports_action_watch_replay")) {
                            model.store.openGameReplayIfAvailable(game: game, originTeamKey: nil)
                        }
                        .buttonStyle(.borderedProminent)
                        .tint(theme.accent)
                    } else if let chId = game.primaryChannelId ?? game.feeds.first?.channelId {
                        Button(model.loc("sports_remind_me")) {
                            model.store.scheduleReminder(
                                title: game.title,
                                subtitle: game.leagueLabel,
                                channelId: chId,
                                gameId: game.gameId,
                                triggerEpochSec: game.startTs
                            )
                        }
                        .buttonStyle(.bordered)
                    }
                }
            }
            .frame(maxWidth: .infinity, alignment: .leading)
        }
    }

    @ViewBuilder
    private func myTeamsContent(_ st: MainUiState) -> some View {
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
                                    .buttonStyle(.borderedProminent)
                                    .tint(theme.accent)
                                } else if let next = card.nextGame {
                                    Text("\(next.title) · \(next.statusDetail)")
                                        .font(DialbirdTheme.font(13))
                                        .foregroundStyle(theme.textMuted)
                                } else {
                                    Text(model.loc("sports_no_upcoming_for_team"))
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
                        .buttonStyle(.plain)
                    }
                }
            }
            .padding(18)
        }
    }

    @ViewBuilder
    private func replaysContent(_ st: MainUiState) -> some View {
        let q = replayQuery.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
        let filtered = q.isEmpty ? st.sportsReplays : st.sportsReplays.filter {
            $0.title.lowercased().contains(q) || $0.categoryName.lowercased().contains(q)
        }
        VStack(spacing: 12) {
            TextField(model.loc("sports_search_replays"), text: $replayQuery)
                .textFieldStyle(.roundedBorder)
                .padding(.horizontal, 18)
                .padding(.top, 12)

            ScrollView {
                LazyVStack(spacing: 10) {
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
                        .buttonStyle(.plain)
                    }
                }
                .padding(18)
            }
        }
    }

    private func filteredGames(_ st: MainUiState) -> [GameEventItem] {
        let combined = st.games + st.providerEvents
        if st.selectedLeague == "all" {
            return combined
        }
        return combined.filter { $0.league.caseInsensitiveCompare(st.selectedLeague) == .orderedSame }
    }
}
