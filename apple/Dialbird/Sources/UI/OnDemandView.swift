import SwiftUI
import DialbirdCore

struct OnDemandView: View {
    @Environment(AppModel.self) private var model
    @Environment(\.dialbirdTheme) private var theme

    var body: some View {
        let st = model.uiState
        let useJellyfin = st.selectedOnDemandSourceKey == "jellyfin" || (!st.iptvVodEnabled && st.jellyfin.isConfigured)

        VStack(spacing: 0) {
            onDemandHeader(st, useJellyfin: useJellyfin)

            if useJellyfin {
                jellyfinContent(st.jellyfin)
            } else {
                iptvVodContent(st.iptvVod)
            }
        }
        .onAppear {
            model.store.ensureOnDemandTabLoaded()
        }
        .sheet(isPresented: Binding(
            get: { st.iptvVod.selectedDetail != nil },
            set: { if !$0 { model.store.dismissIptvVodDetail() } }
        )) {
            if let detail = st.iptvVod.selectedDetail {
                iptvVodDetailSheet(detail)
            }
        }
        .sheet(isPresented: Binding(
            get: { st.jellyfin.selectedDetailItem != nil },
            set: { if !$0 { model.store.dismissJellyfinDetail() } }
        )) {
            if let item = st.jellyfin.selectedDetailItem {
                jellyfinDetailSheet(item, jellyfin: st.jellyfin)
            }
        }
    }

    @ViewBuilder
    private func onDemandHeader(_ st: MainUiState, useJellyfin: Bool) -> some View {
        VStack(alignment: .leading, spacing: 10) {
            HStack {
                Text(model.loc("nav_on_demand"))
                    .font(DialbirdTheme.font(22, weight: .bold))
                    .foregroundStyle(theme.textPrimary)
                Spacer()
                Button {
                    model.store.refreshActiveOnDemand()
                } label: {
                    DialbirdPill(title: model.loc("common_refresh"), icon: "arrow.clockwise")
                }
                .buttonStyle(.plain)
            }

            ScrollView(.horizontal, showsIndicators: false) {
                HStack(spacing: 8) {
                    if st.jellyfin.isConfigured {
                        Button {
                            model.store.selectOnDemandSource(sourceKey: "jellyfin")
                        } label: {
                            DialbirdPill(
                                title: st.jellyfin.serverName.isEmpty ? model.loc("jellyfin_label") : st.jellyfin.serverName,
                                isSelected: useJellyfin,
                                icon: "server.rack"
                            )
                        }
                        .buttonStyle(.plain)
                    }
                    if st.iptvVodEnabled {
                        ForEach(st.vodCapableSources, id: \.id) { src in
                            Button {
                                model.store.selectOnDemandSource(sourceKey: src.id)
                            } label: {
                                DialbirdPill(
                                    title: src.name,
                                    isSelected: !useJellyfin && st.selectedOnDemandSourceKey == src.id,
                                    icon: "film.stack"
                                )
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
    private func iptvVodContent(_ vod: IptvVodUiState) -> some View {
        VStack(spacing: 10) {
            HStack(spacing: 10) {
                Picker("", selection: Binding(
                    get: { vod.selectedKind },
                    set: { model.store.selectIptvVodKind(kind: $0) }
                )) {
                    Text(model.loc("vod_movies")).tag(VodKind.movie)
                    Text(model.loc("vod_series")).tag(VodKind.series)
                }
                .pickerStyle(.segmented)
                .frame(maxWidth: 260)

                TextField(
                    model.loc("vod_search_placeholder"),
                    text: Binding(
                        get: { vod.searchQuery },
                        set: { model.store.updateIptvVodSearchQuery(query: $0) }
                    )
                )
                .textFieldStyle(.roundedBorder)
            }
            .padding(.horizontal, 18)
            .padding(.top, 10)

            ScrollView(.horizontal, showsIndicators: false) {
                HStack(spacing: 8) {
                    ForEach(vod.categories, id: \.id) { cat in
                        Button {
                            model.store.selectIptvVodCategory(categoryId: cat.id, categoryName: cat.name)
                        } label: {
                            DialbirdPill(title: cat.name, isSelected: vod.selectedCategoryId == cat.id)
                        }
                        .buttonStyle(.plain)
                    }
                }
                .padding(.horizontal, 18)
            }

            if vod.isLoadingItems && vod.items.isEmpty {
                Spacer()
                ProgressView()
                Spacer()
            } else if vod.items.isEmpty {
                Spacer()
                Text(vod.errorMessage ?? model.loc("vod_no_items_found"))
                    .font(DialbirdTheme.font(14))
                    .foregroundStyle(theme.textMuted)
                Spacer()
            } else {
                ScrollView {
                    LazyVGrid(columns: [GridItem(.adaptive(minimum: 170), spacing: 12)], spacing: 12) {
                        ForEach(vod.items, id: \.id) { item in
                            Button {
                                model.store.openIptvVodDetail(item: item)
                            } label: {
                                vodPosterCard(title: item.title, subtitle: item.year.isEmpty ? item.categoryName : item.year, imageUrl: item.posterUrl)
                            }
                            .buttonStyle(.plain)
                        }
                    }
                    .padding(18)

                    if vod.hasMorePages {
                        Button(model.loc("vod_load_more")) {
                            model.store.loadMoreIptvVodItems()
                        }
                        .buttonStyle(.bordered)
                        .padding(.bottom, 18)
                    }
                }
            }
        }
    }

    @ViewBuilder
    private func jellyfinContent(_ jf: JellyfinUiState) -> some View {
        VStack(spacing: 10) {
            HStack(spacing: 10) {
                ScrollView(.horizontal, showsIndicators: false) {
                    HStack(spacing: 8) {
                        Button {
                            model.store.selectJellyfinView(viewId: nil)
                        } label: {
                            DialbirdPill(title: model.loc("vod_home"), isSelected: jf.selectedViewId == nil)
                        }
                        .buttonStyle(.plain)

                        ForEach(jf.views, id: \.id) { view in
                            Button {
                                model.store.selectJellyfinView(viewId: view.id)
                            } label: {
                                DialbirdPill(title: view.name, isSelected: jf.selectedViewId == view.id)
                            }
                            .buttonStyle(.plain)
                        }
                    }
                }
                TextField(
                    model.loc("vod_search_placeholder"),
                    text: Binding(
                        get: { jf.searchQuery },
                        set: { model.store.updateJellyfinSearchQuery(query: $0) }
                    )
                )
                .textFieldStyle(.roundedBorder)
                .frame(maxWidth: 240)
            }
            .padding(.horizontal, 18)
            .padding(.top, 10)

            ScrollView {
                let items = jf.selectedViewId == nil ? (jf.resumeItems + jf.nextUpItems + jf.latestItems) : jf.browseItems
                if items.isEmpty && (jf.isLoadingHome || jf.isLoadingItems) {
                    ProgressView().padding(40)
                } else if items.isEmpty {
                    Text(jf.homeError ?? model.loc("vod_no_items_found"))
                        .font(DialbirdTheme.font(14))
                        .foregroundStyle(theme.textMuted)
                        .padding(40)
                } else {
                    LazyVGrid(columns: [GridItem(.adaptive(minimum: 170), spacing: 12)], spacing: 12) {
                        ForEach(items, id: \.id) { item in
                            Button {
                                model.store.openJellyfinDetail(item: item)
                            } label: {
                                vodPosterCard(
                                    title: item.name,
                                    subtitle: item.seriesName.isEmpty ? (item.productionYear.map { "\($0)" } ?? item.type) : item.seriesName,
                                    imageUrl: ""
                                )
                            }
                            .buttonStyle(.plain)
                        }
                    }
                    .padding(18)

                    if jf.browseHasMore && jf.selectedViewId != nil {
                        Button(model.loc("vod_load_more")) {
                            model.store.loadMoreJellyfinBrowseItems()
                        }
                        .buttonStyle(.bordered)
                        .padding(.bottom, 18)
                    }
                }
            }
        }
    }

    @ViewBuilder
    private func vodPosterCard(title: String, subtitle: String, imageUrl: String) -> some View {
        DialbirdSurfaceCard(padding: 10) {
            VStack(alignment: .leading, spacing: 8) {
                ZStack {
                    RoundedRectangle(cornerRadius: 10)
                        .fill(theme.pillIdle)
                    if !imageUrl.isEmpty, let url = URL(string: imageUrl) {
                        AsyncImage(url: url) { phase in
                            switch phase {
                            case .success(let img): img.resizable().scaledToFill()
                            default: Image(systemName: "film").font(.system(size: 28)).foregroundStyle(theme.textSubtle)
                            }
                        }
                    } else {
                        Image(systemName: "film").font(.system(size: 28)).foregroundStyle(theme.textSubtle)
                    }
                }
                .frame(height: 150)
                .clipShape(RoundedRectangle(cornerRadius: 10))

                Text(title)
                    .font(DialbirdTheme.font(13, weight: .semibold))
                    .foregroundStyle(theme.textPrimary)
                    .lineLimit(2)
                Text(subtitle)
                    .font(DialbirdTheme.font(11))
                    .foregroundStyle(theme.textMuted)
                    .lineLimit(1)
            }
            .frame(maxWidth: .infinity, alignment: .leading)
        }
    }

    @ViewBuilder
    private func iptvVodDetailSheet(_ detail: VodDetailInfo) -> some View {
        NavigationStack {
            ScrollView {
                VStack(alignment: .leading, spacing: 14) {
                    Text(detail.item.title)
                        .font(DialbirdTheme.font(22, weight: .bold))
                    if !detail.plot.isEmpty {
                        Text(detail.plot).font(DialbirdTheme.font(13)).foregroundStyle(.secondary)
                    }

                    if detail.item.kind == .movie {
                        HStack(spacing: 10) {
                            Button(model.loc("vod_play_now")) {
                                model.store.dismissIptvVodDetail()
                                model.store.openIptvVodPlayback(
                                    item: detail.item,
                                    episode: nil,
                                    nextEpisode: nil,
                                    episodeQueue: [],
                                    startOver: false,
                                    overrideStartPositionMs: PlaybackConstants.shared.TIME_UNSET
                                )
                            }
                            .buttonStyle(.borderedProminent)
                            Button(model.loc("vod_play_from_start")) {
                                model.store.dismissIptvVodDetail()
                                model.store.openIptvVodPlayback(
                                    item: detail.item,
                                    episode: nil,
                                    nextEpisode: nil,
                                    episodeQueue: [],
                                    startOver: true,
                                    overrideStartPositionMs: PlaybackConstants.shared.TIME_UNSET
                                )
                            }
                            .buttonStyle(.bordered)
                        }
                    } else {
                        let seasonNums = detail.seasons.keys.map { $0.intValue }.sorted()
                        ForEach(seasonNums, id: \.self) { seasonNum in
                            Text("\(model.loc("vod_season_label", Int64(seasonNum)))")
                                .font(DialbirdTheme.font(15, weight: .bold))
                            let eps = detail.seasons[KotlinInt(value: Int32(seasonNum))] ?? []
                            ForEach(Array(eps.enumerated()), id: \.offset) { idx, ep in
                                Button {
                                    let nextEp = (idx + 1 < eps.count) ? eps[idx + 1] : nil
                                    model.store.dismissIptvVodDetail()
                                    model.store.openIptvVodPlayback(
                                        item: detail.item,
                                        episode: ep,
                                        nextEpisode: nextEp,
                                        episodeQueue: eps,
                                        startOver: false,
                                        overrideStartPositionMs: PlaybackConstants.shared.TIME_UNSET
                                    )
                                } label: {
                                    HStack {
                                        Text("S\(ep.seasonNumber)E\(ep.episodeNumber) · \(ep.title)")
                                        Spacer()
                                        Image(systemName: "play.circle")
                                    }
                                    .padding(.vertical, 6)
                                }
                            }
                        }
                    }
                }
                .padding(20)
            }
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button(model.loc("common_close")) { model.store.dismissIptvVodDetail() }
                }
            }
        }
    }

    @ViewBuilder
    private func jellyfinDetailSheet(_ item: JellyfinItem, jellyfin jf: JellyfinUiState) -> some View {
        NavigationStack {
            ScrollView {
                VStack(alignment: .leading, spacing: 14) {
                    Text(item.name).font(DialbirdTheme.font(22, weight: .bold))
                    if !item.overview.isEmpty {
                        Text(item.overview).font(DialbirdTheme.font(13)).foregroundStyle(.secondary)
                    }
                    if item.type == "Series" {
                        if !jf.detailSeasons.isEmpty {
                            ScrollView(.horizontal, showsIndicators: false) {
                                HStack {
                                    ForEach(jf.detailSeasons, id: \.id) { season in
                                        Button {
                                            model.store.selectJellyfinSeason(seasonId: season.id)
                                        } label: {
                                            DialbirdPill(title: season.name, isSelected: jf.selectedSeasonId == season.id)
                                        }
                                        .buttonStyle(.plain)
                                    }
                                }
                            }
                        }
                        ForEach(Array(jf.detailEpisodes.enumerated()), id: \.offset) { idx, ep in
                            Button {
                                let nextEp = (idx + 1 < jf.detailEpisodes.count) ? jf.detailEpisodes[idx + 1] : nil
                                model.store.dismissJellyfinDetail()
                                model.store.openJellyfinPlayback(
                                    item: ep,
                                    nextEpisode: nextEp,
                                    episodeQueue: jf.detailEpisodes,
                                    startOver: false,
                                    forceTranscode: false,
                                    overrideStartPositionMs: PlaybackConstants.shared.TIME_UNSET
                                )
                            } label: {
                                HStack {
                                    Text(ep.name)
                                    Spacer()
                                    Image(systemName: "play.circle")
                                }
                                .padding(.vertical, 6)
                            }
                        }
                    } else {
                        Button(model.loc("vod_play_now")) {
                            model.store.dismissJellyfinDetail()
                            model.store.openJellyfinPlayback(
                                item: item,
                                nextEpisode: nil,
                                episodeQueue: [],
                                startOver: false,
                                forceTranscode: false,
                                overrideStartPositionMs: PlaybackConstants.shared.TIME_UNSET
                            )
                        }
                        .buttonStyle(.borderedProminent)
                    }
                }
                .padding(20)
            }
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button(model.loc("common_close")) { model.store.dismissJellyfinDetail() }
                }
            }
        }
    }
}
