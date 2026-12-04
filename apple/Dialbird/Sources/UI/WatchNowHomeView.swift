import SwiftUI
import DialbirdCore

struct WatchNowHomeView: View {
    @Environment(AppModel.self) private var model
    @Environment(\.dialbirdTheme) private var theme

    var body: some View {
        let st = model.uiState
        let channelById = Dictionary(uniqueKeysWithValues: st.visibleChannels.map { ($0.channelId, $0) })
        let favoriteChannels = st.favoriteOrderIds.compactMap { channelById[$0] }
        let recentChannels = st.recentChannelIds.compactMap { channelById[$0] }.prefix(10)
        let liveGames = st.games.filter { $0.isLive }.prefix(8)

        ScrollView {
            VStack(alignment: .leading, spacing: 22) {
                headerRow(st)

                if st.visibleChannels.isEmpty && !st.isSyncing {
                    emptyLibraryPrompt(st)
                }

                if !st.continueWatching.isEmpty {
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

                if !favoriteChannels.isEmpty {
                    sectionHeader(model.loc("home_on_now_favorites"), icon: "star.fill")
                    ScrollView(.horizontal, showsIndicators: false) {
                        HStack(spacing: 12) {
                            ForEach(favoriteChannels, id: \.channelId) { ch in
                                channelShortcutCard(ch, state: st)
                            }
                        }
                        .padding(.horizontal, 2)
                    }
                }

                if !recentChannels.isEmpty {
                    sectionHeader(model.loc("home_on_now"), icon: "clock.arrow.circlepath")
                    ScrollView(.horizontal, showsIndicators: false) {
                        HStack(spacing: 12) {
                            ForEach(Array(recentChannels), id: \.channelId) { ch in
                                channelShortcutCard(ch, state: st)
                            }
                        }
                        .padding(.horizontal, 2)
                    }
                }

                if !liveGames.isEmpty {
                    sectionHeader(model.loc("sports_live_now"), icon: "sportscourt.fill")
                    LazyVGrid(columns: [GridItem(.adaptive(minimum: 260), spacing: 12)], spacing: 12) {
                        ForEach(Array(liveGames), id: \.gameId) { game in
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
                                            Text(game.statusDetail)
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
                            .buttonStyle(.plain)
                        }
                    }
                }

                quickJumpStrip(st)
            }
            .padding(20)
        }
    }

    @ViewBuilder
    private func headerRow(_ st: MainUiState) -> some View {
        HStack(alignment: .center, spacing: 12) {
            VStack(alignment: .leading, spacing: 4) {
                Text(model.loc("nav_home"))
                    .font(DialbirdTheme.font(26, weight: .bold))
                    .foregroundStyle(theme.textPrimary)
                Text(model.syncStatusText)
                    .font(DialbirdTheme.font(13))
                    .foregroundStyle(theme.textMuted)
            }
            Spacer()
            Button {
                model.store.syncAllSources()
            } label: {
                DialbirdPill(title: model.loc("common_sync_now"), isSelected: st.isSyncing, icon: "arrow.clockwise")
            }
            .buttonStyle(.plain)
            .disabled(st.isSyncing)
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
                    Button(model.loc("onboarding_get_started_with_arrow", fallback: "Get Started")) {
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
                        model.store.clearWatchProgress(itemKey: item.itemKey)
                    } label: {
                        Image(systemName: "xmark.circle.fill")
                            .foregroundStyle(theme.textSubtle)
                    }
                    .buttonStyle(.plain)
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
    private func channelShortcutCard(_ ch: ChannelEntity, state st: MainUiState) -> some View {
        let nowSec = Int64(Date().timeIntervalSince1970)
        let curProg = st.epgByChannelId[ch.channelId]?.first { $0.startEpochSec <= nowSec && $0.endEpochSec > nowSec }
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
        .buttonStyle(.plain)
    }

    @ViewBuilder
    private func quickJumpStrip(_ st: MainUiState) -> some View {
        ScrollView(.horizontal, showsIndicators: false) {
            HStack(spacing: 10) {
                Button { model.store.selectSection(section: .tvGuide) } label: {
                    DialbirdPill(title: model.loc("nav_tv_guide"), icon: "tv")
                }.buttonStyle(.plain)
                Button { model.store.selectSection(section: .multiView) } label: {
                    DialbirdPill(title: model.loc("nav_multi_view"), icon: "square.grid.2x2")
                }.buttonStyle(.plain)
                Button { model.store.selectSection(section: .recordings) } label: {
                    DialbirdPill(title: model.loc("nav_recordings"), icon: "record.circle")
                }.buttonStyle(.plain)
                if st.showOnDemandTab {
                    Button { model.store.selectSection(section: .vodLibrary) } label: {
                        DialbirdPill(title: model.loc("nav_on_demand"), icon: "film.stack")
                    }.buttonStyle(.plain)
                }
            }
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
