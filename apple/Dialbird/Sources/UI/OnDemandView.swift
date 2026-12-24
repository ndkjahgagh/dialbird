import SwiftUI
import DialbirdCore

private struct VodSearchField: View {
    let prompt: String
    let query: String
    let onEdit: (String) -> Void
    @State private var text = ""
    @State private var pending: [String] = []

    var body: some View {
        TextField(prompt, text: Binding(
            get: { text },
            set: { value in
                text = value
                pending.append(value)
                if pending.count > 64 { pending.removeFirst() }
                onEdit(value)
            }
        ))
        .dialbirdTextFieldStyle()
        .onChange(of: query, initial: true) { _, value in
            // A conflated store update may acknowledge several earlier keystrokes.
            if let index = pending.lastIndex(of: value) {
                pending.removeFirst(index + 1)
                if !pending.isEmpty { return }
            } else {
                pending.removeAll()
            }
            text = value
        }
    }
}

enum OfflineDownloadPresentation {
    static func statusKey(_ status: String) -> String? {
        switch status {
        case VodDownloadEntity.companion.STATUS_COMPLETED: return "vod_download_status_completed"
        case VodDownloadEntity.companion.STATUS_DOWNLOADING: return "vod_download_status_downloading"
        case VodDownloadEntity.companion.STATUS_PAUSED: return "vod_download_status_paused"
        case VodDownloadEntity.companion.STATUS_FAILED: return "vod_download_status_failed"
        case VodDownloadEntity.companion.STATUS_QUEUED: return "vod_download_status_queued"
        default: return nil
        }
    }

    static func canRetry(_ status: String) -> Bool {
        status == VodDownloadEntity.companion.STATUS_FAILED || status == VodDownloadEntity.companion.STATUS_PAUSED
    }

    /// The download ID of the selected version, or nil when the title has only one and needs no narrower match.
    static func plexVersionDownloadId(
        for item: PlexMediaItem,
        mode: PlexDownloadMode,
        profileId: String,
        serverMachineId: String,
        plexUserUuid: String
    ) -> String? {
        guard item.media.count > 1 else { return nil }
        // The shared enqueue trims both before it builds the ID.
        return VodDownloadManager.companion.plexDownloadId(
            item: item,
            mode: mode,
            profileId: profileId,
            serverMachineId: serverMachineId.trimmingCharacters(in: .whitespacesAndNewlines),
            plexUserUuid: plexUserUuid.trimmingCharacters(in: .whitespacesAndNewlines)
        )
    }

    /// Each quality of a Plex title is an independent download, so the mode is part of the match.
    /// So is each version, which `downloadId` names when the title has several.
    static func plexRow(
        in downloads: [VodDownloadEntity],
        profileId: String,
        serverMachineId: String,
        plexUserUuid: String,
        ratingKey: String,
        downloadMode: String,
        downloadId: String? = nil
    ) -> VodDownloadEntity? {
        func clean(_ value: String) -> String { value.trimmingCharacters(in: .whitespacesAndNewlines) }
        let candidates = downloadId.map { id in downloads.filter { $0.downloadId == id } } ?? downloads
        return candidates.first {
            $0.sourceId == "plex"
                && $0.profileId == profileId
                && $0.itemId == ratingKey
                && $0.downloadMode == downloadMode
                && $0.status != VodDownloadEntity.companion.STATUS_CANCELLED
                && clean($0.plexServerMachineId) == clean(serverMachineId)
                && clean($0.plexUserUuid).caseInsensitiveCompare(clean(plexUserUuid)) == .orderedSame
        }
    }

    static func deleteSummary(_ download: VodDownloadEntity) -> String {
        let bytes = download.bytesDownloaded > 0 ? download.bytesDownloaded : download.totalBytes
        return [
            download.title,
            download.subtitle,
            bytes > 0 ? ByteCountFormatter.string(fromByteCount: bytes, countStyle: .file) : "",
        ].filter { !$0.isEmpty }.joined(separator: " · ")
    }

    enum DeleteDecision: Equatable {
        case delete
        case restricted
        case alreadyGone
    }

    static func confirmDelete(downloadId: String, downloads: [VodDownloadEntity], isMutationRestricted: Bool) -> DeleteDecision {
        if isMutationRestricted { return .restricted }
        return downloads.contains { $0.downloadId == downloadId } ? .delete : .alreadyGone
    }
}

private struct OfflineDownloadDeleteAlert: ViewModifier {
    @Environment(AppModel.self) private var model
    @Binding var pending: VodDownloadEntity?

    func body(content: Content) -> some View {
        content.alert(
            model.loc("common_source_status_pair", model.loc("common_delete"), model.loc("vod_downloads_tab")),
            isPresented: Binding(get: { pending != nil }, set: { if !$0 { pending = nil } }),
            presenting: pending
        ) { download in
            Button(model.loc("common_delete"), role: .destructive) {
                switch OfflineDownloadPresentation.confirmDelete(
                    downloadId: download.downloadId,
                    downloads: model.uiState.vodDownloads,
                    isMutationRestricted: model.uiState.isMutationRestricted
                ) {
                case .delete:
                    model.deleteVodDownload(downloadId: download.downloadId)
                case .restricted:
                    model.store.showToast(msg: model.loc("parental_access_required"), action: nil)
                case .alreadyGone:
                    break
                }
            }
            Button(model.loc("common_cancel"), role: .cancel) {}
        } message: { download in
            Text(OfflineDownloadPresentation.deleteSummary(download))
        }
    }
}

extension View {
    func offlineDownloadDeleteAlert(pending: Binding<VodDownloadEntity?>) -> some View {
        modifier(OfflineDownloadDeleteAlert(pending: pending))
    }
}

private struct IptvSeasonPick {
    let key: String
    let season: Int
}

struct OnDemandView: View {
    @Environment(AppModel.self) private var model
    @Environment(\.dialbirdTheme) private var theme
    @State private var pendingDelete: VodDownloadEntity?
    @State private var confirmJellyfinWatched: (item: JellyfinItem, watched: Bool)?
    @State private var jellyfinWatchedBusy = false
    @State private var iptvSeasonPick: IptvSeasonPick?

    var body: some View {
        let st = model.uiState
        let mods = st.enabledModules
        let showPlex = mods.plex
        let showJellyfin = mods.jellyfin && st.jellyfin.isConfigured
        let showIptvVod = mods.iptvVod && st.iptvVodEnabled && !st.vodCapableSources.isEmpty

        let activeSourceKey: String = {
            if mods.isPlexOnly { return "plex" }
            let key = st.selectedOnDemandSourceKey
            if (key == "plex" && showPlex) ||
                (key == "jellyfin" && showJellyfin) ||
                (showIptvVod && st.vodCapableSources.contains(where: { $0.id == key })) {
                return key
            }
            if showPlex { return "plex" }
            if showJellyfin { return "jellyfin" }
            return st.vodCapableSources.first?.id ?? ""
        }()
        let usePlex = showPlex && activeSourceKey == "plex"
        let useJellyfin = showJellyfin && activeSourceKey == "jellyfin"

        VStack(spacing: 0) {
            if !mods.isPlexOnly {
                onDemandHeader(
                    st,
                    showPlex: showPlex,
                    showJellyfin: showJellyfin,
                    showIptvVod: showIptvVod,
                    activeSourceKey: activeSourceKey
                )
            } else {
                plexOnlyTopBar(st)
            }

            let vodParentalLocked = st.effectiveParentRules.restricted && st.effectiveParentRules.lockReplays
            let activeWatchlist = st.vodWatchlist.filter { !$0.deleted }
            if !usePlex && !activeWatchlist.isEmpty && !vodParentalLocked {
                vodWatchlistShelf(activeWatchlist, state: st)
            }

            if !usePlex && !vodParentalLocked && !st.vodDownloads.isEmpty {
                offlineDownloadsShelf(st)
            }

            if !usePlex && !st.personFilterQuery.isEmpty {
                HStack(spacing: 10) {
                    Image(systemName: "person.fill")
                        .foregroundStyle(theme.accentText)
                    Text("\(model.loc("vod_person_filter_active")): \(st.personFilterQuery)")
                        .font(DialbirdTheme.font(13, weight: .semibold))
                        .foregroundStyle(theme.textPrimary)
                        .lineLimit(1)
                    Spacer()
                    Button(model.loc("common_clear")) {
                        model.filterVodByPerson("")
                    }
                    .buttonStyle(.bordered)
                }
                .padding(.horizontal, 18)
                .padding(.vertical, 8)
                .background(theme.cardFocused)
            }

            if usePlex {
                PlexLibraryContentView()
            } else if useJellyfin {
                jellyfinContent(st.jellyfin, state: st)
            } else if showIptvVod {
                iptvVodContent(st.iptvVod, state: st)
            } else {
                Spacer()
                Text(model.loc("vod_no_items_found"))
                    .font(DialbirdTheme.font(14))
                    .foregroundStyle(theme.textMuted)
                Spacer()
            }
        }
        .onAppear {
            model.store.ensureOnDemandTabLoaded()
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
    private func plexOnlyTopBar(_ st: MainUiState) -> some View {
        HStack {
            Text(model.loc("plex_label"))
                .font(DialbirdTheme.font(22, weight: .bold))
                .foregroundStyle(theme.textPrimary)
            Spacer()
            if st.plex.isConfigured {
                Button {
                    model.loadPlexHomeHubs(forceRefresh: true)
                } label: {
                    DialbirdPill(title: model.loc("common_refresh"), icon: "arrow.clockwise")
                }
                .buttonStyle(.dialbirdPillFocus)
            }
        }
        .padding(.horizontal, 18)
        .padding(.vertical, 12)
        .background(theme.drawer.overlay(alignment: .bottom) { Divider().overlay(theme.cardDivider) })
    }

    @ViewBuilder
    private func onDemandHeader(
        _ st: MainUiState,
        showPlex: Bool,
        showJellyfin: Bool,
        showIptvVod: Bool,
        activeSourceKey: String
    ) -> some View {
        VStack(alignment: .leading, spacing: 10) {
            HStack {
                Text(model.loc("nav_on_demand"))
                    .font(DialbirdTheme.font(22, weight: .bold))
                    .foregroundStyle(theme.textPrimary)
                Spacer()
                Button {
                    if activeSourceKey == "plex" {
                        let route = st.plex.selectedSectionKey
                        if !st.plex.searchQuery.isEmpty {
                            model.searchPlex(st.plex.searchQuery)
                        } else if let route, !route.isEmpty {
                            model.loadPlexSectionItems(sectionKey: route, offset: 0)
                        } else {
                            model.loadPlexHomeHubs(forceRefresh: true)
                        }
                    } else {
                        model.store.refreshActiveOnDemand()
                    }
                } label: {
                    DialbirdPill(title: model.loc("common_refresh"), icon: "arrow.clockwise")
                }
                .buttonStyle(.dialbirdPillFocus)
            }

            ScrollView(.horizontal, showsIndicators: false) {
                HStack(spacing: 8) {
                    if showPlex {
                        Button {
                            model.store.selectOnDemandSource(sourceKey: "plex")
                        } label: {
                            DialbirdPill(
                                title: st.plex.serverName.isEmpty ? model.loc("plex_label") : st.plex.serverName,
                                isSelected: activeSourceKey == "plex",
                                icon: "play.rectangle.on.rectangle.fill"
                            )
                        }
                        .buttonStyle(.dialbirdPillFocus)
                    }
                    if showJellyfin {
                        Button {
                            model.store.selectOnDemandSource(sourceKey: "jellyfin")
                        } label: {
                            DialbirdPill(
                                title: st.jellyfin.serverName.isEmpty ? model.loc("jellyfin_label") : st.jellyfin.serverName,
                                isSelected: activeSourceKey == "jellyfin",
                                icon: "server.rack"
                            )
                        }
                        .buttonStyle(.dialbirdPillFocus)
                    }
                    if showIptvVod {
                        ForEach(st.vodCapableSources, id: \.id) { src in
                            Button {
                                model.store.selectOnDemandSource(sourceKey: src.id)
                            } label: {
                                DialbirdPill(
                                    title: src.name,
                                    isSelected: activeSourceKey == src.id,
                                    icon: "film.stack"
                                )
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
    private func vodWatchlistShelf(_ items: [VodWatchlistItem], state st: MainUiState) -> some View {
        VStack(alignment: .leading, spacing: 8) {
            HStack(spacing: 8) {
                Image(systemName: "bookmark.fill")
                    .foregroundStyle(theme.accentText)
                Text(model.loc("vod_watchlist_title"))
                    .font(DialbirdTheme.font(15, weight: .bold))
                    .foregroundStyle(theme.textPrimary)
                Spacer()
            }

            ScrollView(.horizontal, showsIndicators: false) {
                HStack(spacing: 10) {
                    ForEach(items, id: \.itemKey) { wItem in
                        DialbirdSurfaceCard(padding: 10) {
                            VStack(alignment: .leading, spacing: 6) {
                                HStack(spacing: 6) {
                                    Text((wItem.sourceId == "jellyfin" ? "jellyfin" : wItem.itemKind).uppercased())
                                        .font(DialbirdTheme.font(10, weight: .bold))
                                        .foregroundStyle(theme.accentText)
                                    Spacer()
                                    Button {
                                        _ = model.store.toggleVodWatchlist(item: wItem)
                                    } label: {
                                        Image(systemName: "bookmark.slash")
                                            .font(.system(size: 12))
                                            .foregroundStyle(theme.textSubtle)
                                    }
                                    .accessibilityLabel(model.loc("vod_watchlist_remove"))
                                    .buttonStyle(.dialbirdFocus(cornerRadius: 8))
                                }
                                Button {
                                    openWatchlistItem(wItem, state: st)
                                } label: {
                                    VStack(alignment: .leading, spacing: 4) {
                                        Text(wItem.title)
                                            .font(DialbirdTheme.font(13, weight: .semibold))
                                            .foregroundStyle(theme.textPrimary)
                                            .lineLimit(2)
                                        if !wItem.year.isEmpty {
                                            Text(wItem.year)
                                                .font(DialbirdTheme.font(11))
                                                .foregroundStyle(theme.textMuted)
                                        }
                                    }
                                    .frame(maxWidth: .infinity, alignment: .leading)
                                }
                                .buttonStyle(.dialbirdFocus(cornerRadius: 10))
                            }
                            .frame(width: 170, alignment: .leading)
                        }
                    }
                }
            }
        }
        .padding(.horizontal, 18)
        .padding(.vertical, 10)
        .background(theme.drawer.overlay(alignment: .bottom) { Divider().overlay(theme.cardDivider) })
    }

    private func openWatchlistItem(_ item: VodWatchlistItem, state st: MainUiState) {
        model.store.openWatchlistEntry(entry: item)
    }

    @ViewBuilder
    private func offlineDownloadsShelf(_ st: MainUiState) -> some View {
        VStack(alignment: .leading, spacing: 8) {
            HStack(spacing: 8) {
                Image(systemName: "arrow.down.circle.fill")
                    .foregroundStyle(theme.accentText)
                Text(model.loc("vod_offline_downloads_title"))
                    .font(DialbirdTheme.font(15, weight: .bold))
                    .foregroundStyle(theme.textPrimary)
                Spacer()
                if AppleVodDownloadManager.isTvCacheOnly {
                    Text(model.loc("vod_downloads_tvos_cache_warning"))
                        .font(DialbirdTheme.font(11))
                        .foregroundStyle(theme.warning)
                        .lineLimit(2)
                }
            }

            ScrollView(.horizontal, showsIndicators: false) {
                HStack(spacing: 10) {
                    ForEach(st.vodDownloads, id: \.downloadId) { dl in
                        offlineDownloadCard(dl, state: st)
                    }
                }
            }
        }
        .offlineDownloadDeleteAlert(pending: $pendingDelete)
        .padding(.horizontal, 18)
        .padding(.vertical, 10)
        .background(theme.drawer.overlay(alignment: .bottom) { Divider().overlay(theme.cardDivider) })
    }

    @ViewBuilder
    private func offlineDownloadCard(_ dl: VodDownloadEntity, state st: MainUiState) -> some View {
        let isCompleted = dl.status == VodDownloadEntity.companion.STATUS_COMPLETED
        let isActive = dl.status == VodDownloadEntity.companion.STATUS_DOWNLOADING
            || dl.status == VodDownloadEntity.companion.STATUS_QUEUED
        let bytesStr = ByteCountFormatter.string(fromByteCount: dl.bytesDownloaded, countStyle: .file)
        let totalStr = dl.totalBytes > 0
            ? ByteCountFormatter.string(fromByteCount: dl.totalBytes, countStyle: .file)
            : ""

        DialbirdSurfaceCard(padding: 12) {
            VStack(alignment: .leading, spacing: 6) {
                HStack {
                    Text(dl.title)
                        .font(DialbirdTheme.font(13, weight: .semibold))
                        .foregroundStyle(theme.textPrimary)
                        .lineLimit(1)
                    Spacer()
                    Text(downloadStatusLabel(dl.status))
                        .font(DialbirdTheme.font(10, weight: .bold))
                        .foregroundStyle(isCompleted ? theme.liveGreen : theme.accentText)
                }

                if dl.totalBytes > 0 && !isCompleted {
                    ProgressView(value: Double(min(dl.bytesDownloaded, dl.totalBytes)), total: Double(dl.totalBytes))
                        .tint(theme.accent)
                }

                Text(totalStr.isEmpty ? bytesStr : "\(bytesStr) / \(totalStr)")
                    .font(DialbirdTheme.font(11))
                    .foregroundStyle(theme.textMuted)

                HStack(spacing: 8) {
                    if isCompleted {
                        Button(model.loc("vod_play_offline_btn")) {
                            model.playOfflineDownload(downloadId: dl.downloadId)
                        }
                        .buttonStyle(.borderedProminent)
                        .tint(theme.accent)
                    } else if isActive {
                        Button(model.loc("vod_download_pause_btn")) {
                            model.pauseVodDownload(downloadId: dl.downloadId)
                        }
                        .buttonStyle(.bordered)
                    } else {
                        Button(model.loc("common_resume")) {
                            model.resumeVodDownload(downloadId: dl.downloadId)
                        }
                        .buttonStyle(.borderedProminent)
                        .tint(theme.accent)
                    }

                    if !st.isMutationRestricted {
                        Button(model.loc("common_delete"), role: .destructive) {
                            pendingDelete = dl
                        }
                        .buttonStyle(.bordered)
                    }
                }
            }
            .frame(width: 260, alignment: .leading)
        }
    }

    @ViewBuilder
    private func downloadButton(sourceId: String, itemId: String, action: @escaping () -> Void) -> some View {
        let st = model.uiState
        let row = st.vodDownloads.first {
            $0.profileId == st.activeProfile.id && $0.sourceId == sourceId && $0.itemId == itemId
        }
        if let row, row.status != VodDownloadEntity.companion.STATUS_CANCELLED {
            VStack {
                Text(downloadStatusLabel(row.status))
                if OfflineDownloadPresentation.canRetry(row.status) {
                    Button(model.loc("common_retry")) { model.resumeVodDownload(downloadId: row.downloadId) }
                }
            }
        } else {
            Button(model.loc("vod_download_btn"), action: action)
        }
    }

    private func downloadStatusLabel(_ status: String) -> String {
        OfflineDownloadPresentation.statusKey(status).map { model.loc($0) } ?? status
    }

    @ViewBuilder
    private func iptvVodContent(_ vod: IptvVodUiState, state st: MainUiState) -> some View {
        let metadata = st.tmdbMetadataByKey
        let hasPersonFilter = !st.personFilterQuery.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty
        let displayItems = hasPersonFilter ? model.filteredIptvVodItems() : vod.items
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

                VodSearchField(prompt: model.loc("vod_search_placeholder"), query: vod.searchQuery) {
                    model.store.updateIptvVodSearchQuery(query: $0)
                }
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
                        .buttonStyle(.dialbirdPillFocus)
                    }
                }
                .padding(.horizontal, 18)
            }

            if (vod.isLoadingCategories || vod.isLoadingItems) && displayItems.isEmpty {
                Spacer()
                ProgressView()
                Spacer()
            } else if displayItems.isEmpty && !vod.hasMorePages {
                Spacer()
                Text(vod.errorMessage ?? model.loc("vod_no_items_found"))
                    .font(DialbirdTheme.font(14))
                    .foregroundStyle(theme.textMuted)
                Spacer()
            } else {
                ScrollView {
                    LazyVGrid(columns: [GridItem(.adaptive(minimum: 170), spacing: 12)], spacing: 12) {
                        ForEach(displayItems, id: \.id) { item in
                            let meta = lookupTmdbMetadata(kind: item.kind, title: item.title, year: item.year, metadata: metadata)
                            Button {
                                model.store.openIptvVodDetail(item: item)
                            } label: {
                                vodPosterCard(
                                    title: item.title,
                                    subtitle: item.year.isEmpty ? item.categoryName : item.year,
                                    imageUrl: item.posterUrl,
                                    ratingVoteAvg: meta?.ratingVoteAvg ?? 0.0,
                                    // M08: Never send media-server auth or allow LAN pivots for untrusted IPTV playlist posters.
                                    attachMediaServerAuth: false
                                )
                            }
                            .buttonStyle(.dialbirdFocus)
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
    private func jellyfinContent(_ jf: JellyfinUiState, state st: MainUiState) -> some View {
        let metadata = st.tmdbMetadataByKey
        VStack(spacing: 10) {
            HStack(spacing: 10) {
                ScrollView(.horizontal, showsIndicators: false) {
                    HStack(spacing: 8) {
                        Button {
                            model.store.selectJellyfinView(viewId: nil)
                        } label: {
                            DialbirdPill(title: model.loc("vod_home"), isSelected: jf.selectedViewId == nil)
                        }
                        .buttonStyle(.dialbirdPillFocus)

                        ForEach(jf.views, id: \.id) { view in
                            Button {
                                model.store.selectJellyfinView(viewId: view.id)
                            } label: {
                                DialbirdPill(title: view.name, isSelected: jf.selectedViewId == view.id)
                            }
                            .buttonStyle(.dialbirdPillFocus)
                        }
                    }
                }
                VodSearchField(prompt: model.loc("vod_search_placeholder"), query: jf.searchQuery) {
                    model.store.updateJellyfinSearchQuery(query: $0)
                }
                .frame(maxWidth: 240)
            }
            .padding(.horizontal, 18)
            .padding(.top, 10)

            ScrollView {
                // H32: Show browseItems whenever a library is selected OR a search query is active.
                let showBrowse = jf.selectedViewId != nil ||
                    !jf.searchQuery.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty
                let hasPersonFilter = !st.personFilterQuery.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty
                let rawItems: [JellyfinItem] = {
                    if !showBrowse {
                        let base = deduplicateJellyfinItemLists([jf.resumeItems, jf.nextUpItems, jf.latestItems])
                        if !hasPersonFilter { return base }
                        return base.filter { item in
                            let kind: VodKind = (item.type.caseInsensitiveCompare("Series") == .orderedSame || item.type.caseInsensitiveCompare("Episode") == .orderedSame) ? .series : .movie
                            let title = item.seriesName.isEmpty ? item.name : item.seriesName
                            let year = item.productionYear.map { "\($0)" } ?? ""
                            return model.store.vodMatchesPersonFilter(kind: kind, title: title, year: year, castCsv: "", directorCsv: "")
                        }
                    }
                    return deduplicateJellyfinItems(hasPersonFilter ? model.filteredJellyfinBrowseItems() : jf.browseItems)
                }()
                let items = rawItems
                if items.isEmpty && (jf.isLoadingHome || jf.isLoadingItems) {
                    ProgressView().padding(40)
                } else if items.isEmpty {
                    VStack(spacing: 12) {
                        Text(jf.homeError ?? model.loc("vod_no_items_found"))
                            .font(DialbirdTheme.font(14))
                            .foregroundStyle(theme.textMuted)
                        if jf.browseHasMore && showBrowse && !jf.isLoadingItems {
                            Button(model.loc("vod_load_more")) {
                                model.store.loadMoreJellyfinBrowseItems()
                            }
                            .buttonStyle(.bordered)
                        }
                    }
                    .padding(40)
                } else {
                    LazyVGrid(columns: [GridItem(.adaptive(minimum: 170), spacing: 12)], spacing: 12) {
                        ForEach(items, id: \.id) { item in
                            let jfKind: VodKind = (item.type.caseInsensitiveCompare("Series") == .orderedSame || item.type.caseInsensitiveCompare("Episode") == .orderedSame) ? .series : .movie
                            let jfTitle = item.seriesName.isEmpty ? item.name : item.seriesName
                            let jfYear = item.productionYear.map { "\($0)" } ?? ""
                            let meta = lookupTmdbMetadata(kind: jfKind, title: jfTitle, year: jfYear, metadata: metadata)
                            Button {
                                model.store.openJellyfinDetail(item: item)
                            } label: {
                                vodPosterCard(
                                    title: item.name,
                                    subtitle: jellyfinPosterSubtitle(item),
                                    imageUrl: jellyfinPosterUrl(for: item, serverUrl: jf.serverUrl),
                                    ratingVoteAvg: meta?.ratingVoteAvg ?? 0.0
                                )
                            }
                            .buttonStyle(.dialbirdFocus)
                        }
                    }
                    .padding(18)

                    if jf.browseHasMore && showBrowse {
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

    private func jellyfinPosterSubtitle(_ item: JellyfinItem) -> String {
        if !item.seriesName.isEmpty { return item.seriesName }
        if let year = item.productionYear { return "\(year)" }
        switch item.type.lowercased() {
        case "movie": return model.loc("watchlist_kind_movie")
        case "series", "episode": return model.loc("watchlist_kind_series")
        default: return ""
        }
    }

    private func deduplicateJellyfinItems(_ items: [JellyfinItem]) -> [JellyfinItem] {
        var seen = Set<String>()
        var out: [JellyfinItem] = []
        out.reserveCapacity(items.count)
        for item in items where seen.insert(item.id).inserted {
            out.append(item)
        }
        return out
    }

    private func jellyfinPosterUrl(for item: JellyfinItem, serverUrl: String) -> String {
        let targetId = item.primaryImageItemId.isEmpty ? item.id : item.primaryImageItemId
        if !item.primaryImageTag.isEmpty {
            return JellyfinClient.Companion.shared.buildPrimaryImageUrl(
                serverUrl: serverUrl,
                itemId: targetId,
                tag: item.primaryImageTag,
                maxWidth: 360,
                forceJpg: false,
                rawOriginal: false
            )
        }
        if !item.backdropImageTag.isEmpty {
            return JellyfinClient.Companion.shared.buildBackdropImageUrl(
                serverUrl: serverUrl,
                itemId: item.id,
                tag: item.backdropImageTag,
                maxWidth: 640
            )
        }
        return ""
    }

    private func deduplicateJellyfinItemLists(_ lists: [[JellyfinItem]]) -> [JellyfinItem] {
        let total = lists.reduce(0) { $0 + $1.count }
        var seen = Set<String>()
        seen.reserveCapacity(total)
        var out: [JellyfinItem] = []
        out.reserveCapacity(total)
        for list in lists {
            for item in list where seen.insert(item.id).inserted {
                out.append(item)
            }
        }
        return out
    }

    private func lookupTmdbMetadata(kind: VodKind, title: String, year: String, metadata: [String: VodMetadataCacheEntity]) -> VodMetadataCacheEntity? {
        guard !metadata.isEmpty else { return nil }
        let exactKey = VodMetadataEnricher.Companion.shared.buildCacheKey(kind: kind, title: title, year: year, language: "")
        if let hit = metadata[exactKey] { return hit }
        let noYearKey = VodMetadataEnricher.Companion.shared.buildCacheKey(kind: kind, title: title, year: "", language: "")
        return metadata[noYearKey]
    }

    @ViewBuilder
    private func vodPosterCard(
        title: String,
        subtitle: String,
        imageUrl: String,
        ratingVoteAvg: Double = 0.0,
        attachMediaServerAuth: Bool = true
    ) -> some View {
        DialbirdSurfaceCard(padding: 10) {
            VStack(alignment: .leading, spacing: 8) {
                ZStack(alignment: .topTrailing) {
                    ZStack {
                        RoundedRectangle(cornerRadius: 10)
                            .fill(theme.pillIdle)
                        if !imageUrl.isEmpty, URL(string: imageUrl) != nil {
                            DialbirdAsyncImage(urlString: imageUrl, contentMode: .fill, attachMediaServerAuth: attachMediaServerAuth) {
                                Image(systemName: "film")
                                    .font(.system(size: 28))
                                    .foregroundStyle(theme.textSubtle)
                            }
                        } else {
                            Image(systemName: "film").font(.system(size: 28)).foregroundStyle(theme.textSubtle)
                        }
                    }
                    if ratingVoteAvg > 0 {
                        Text(String(format: "★ %.1f", ratingVoteAvg))
                            .font(DialbirdTheme.font(10, weight: .bold))
                            .padding(.horizontal, 6)
                            .padding(.vertical, 3)
                            .background(Capsule().fill(Color.black.opacity(0.75)))
                            .foregroundStyle(.yellow)
                            .padding(6)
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
        let st = model.uiState
        let meta = lookupTmdbMetadata(kind: detail.item.kind, title: detail.item.title, year: detail.item.year, metadata: st.tmdbMetadataByKey)
        let directors = mergedPeople(
            tmdbList: meta.map { VodMetadataEnricher.Companion.shared.directorNames(entry: $0) } ?? [],
            csvFallback: detail.director
        )
        let cast = mergedPeople(
            tmdbList: meta.map { VodMetadataEnricher.Companion.shared.castNames(entry: $0) } ?? [],
            csvFallback: detail.cast
        )

        NavigationStack {
            ScrollView {
                VStack(alignment: .leading, spacing: 14) {
                    if let toast = model.toastState { Text(toast.message).accessibilityAddTraits(.isStaticText) }
                    Text(detail.item.title)
                        .font(DialbirdTheme.font(22, weight: .bold))

                    if let meta {
                        tmdbMetadataSummary(meta)
                    }

                    let plotText = detail.plot.isEmpty ? (meta?.overview ?? "") : detail.plot
                    if !plotText.isEmpty {
                        Text(plotText).font(DialbirdTheme.font(13)).foregroundStyle(.secondary)
                    }

                    personChipsSection(directors: directors, cast: cast) {
                        model.store.dismissIptvVodDetail()
                    }

                    let inWatchlist = model.store.isInVodWatchlist(
                        itemId: detail.item.id,
                        kind: detail.item.kind.name,
                        sourceId: detail.item.sourceId
                    )
                    HStack(spacing: 10) {
                        Button {
                            _ = model.store.toggleVodWatchlist(
                                itemId: detail.item.id,
                                itemKind: detail.item.kind.name,
                                sourceId: detail.item.sourceId,
                                title: detail.item.title,
                                posterUrl: detail.item.posterUrl,
                                year: detail.item.year
                            )
                        } label: {
                            Label(
                                model.loc(inWatchlist ? "vod_watchlist_remove" : "vod_watchlist_add"),
                                systemImage: inWatchlist ? "bookmark.fill" : "bookmark"
                            )
                        }
                        .buttonStyle(.bordered)
                    }

                    if detail.item.kind == .movie {
                        ScrollView(.horizontal, showsIndicators: false) {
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
                                downloadButton(sourceId: detail.item.sourceId, itemId: detail.item.id) {
                                    _ = model.enqueueIptvVodDownload(item: detail.item, episode: nil)
                                }
                                .buttonStyle(.bordered)
                            }
                        }
                    } else {
                        if st.iptvVod.isLoadingDetail {
                            ProgressView()
                        } else if detail.seasons.isEmpty {
                            Text(st.iptvVod.errorMessage ?? model.loc("vod_no_items_found"))
                            Button(model.loc("common_retry")) { model.store.openIptvVodDetail(item: detail.item) }
                        }
                        let seasonNums = detail.seasons.keys.map { $0.intValue }.sorted()
                        let seasonsKey = "\(detail.item.id)|\(seasonNums)"
                        let seasonNum = iptvSeasonPick.flatMap { $0.key == seasonsKey ? $0.season : nil }
                            ?? Int(IptvSeasonSelection.shared.initialSeason(state: st, detail: detail))
                        if !seasonNums.isEmpty {
                            ScrollViewReader { proxy in
                                ScrollView(.horizontal, showsIndicators: false) {
                                    HStack {
                                        ForEach(seasonNums, id: \.self) { season in
                                            Button {
                                                iptvSeasonPick = IptvSeasonPick(key: seasonsKey, season: season)
                                            } label: {
                                                DialbirdPill(
                                                    title: model.loc("vod_season_label", Int64(season)),
                                                    isSelected: season == seasonNum
                                                )
                                            }
                                            .buttonStyle(.dialbirdPillFocus)
                                            .id(season)
                                        }
                                    }
                                }
                                // Kept once per loaded season list, so a progress update never moves the selection.
                                .onChange(of: seasonsKey, initial: true) { _, key in
                                    if iptvSeasonPick?.key != key {
                                        iptvSeasonPick = IptvSeasonPick(key: key, season: seasonNum)
                                    }
                                    proxy.scrollTo(seasonNum, anchor: .center)
                                }
                            }
                            let eps = detail.seasons[KotlinInt(value: Int32(seasonNum))] ?? []
                            ForEach(Array(eps.enumerated()), id: \.offset) { idx, ep in
                                HStack(spacing: 8) {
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
                                    downloadButton(sourceId: detail.item.sourceId, itemId: ep.id) {
                                        _ = model.enqueueIptvVodDownload(item: detail.item, episode: ep)
                                    }
                                    .buttonStyle(.bordered)
                                }
                            }
                        }
                    }
                }
                .padding(20)
            }
            .onAppear {
                if st.tmdbConfigured {
                    model.enrichVodMetadata(kind: detail.item.kind, title: detail.item.title, year: detail.item.year)
                }
            }
            // Opening the series again starts at the season watched since.
            .onDisappear { iptvSeasonPick = nil }
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button(model.loc("common_close")) { model.store.dismissIptvVodDetail() }
                }
            }
        }
    }

    @ViewBuilder
    private func jellyfinDetailSheet(_ item: JellyfinItem, jellyfin jf: JellyfinUiState) -> some View {
        let st = model.uiState
        let kind: VodKind = (item.type.caseInsensitiveCompare("Series") == .orderedSame || item.type.caseInsensitiveCompare("Episode") == .orderedSame) ? .series : .movie
        let metaTitle = item.seriesName.isEmpty ? item.name : item.seriesName
        let metaYear = item.productionYear.map { "\($0)" } ?? ""
        let meta = lookupTmdbMetadata(kind: kind, title: metaTitle, year: metaYear, metadata: st.tmdbMetadataByKey)
        let directors = meta.map { VodMetadataEnricher.Companion.shared.directorNames(entry: $0) } ?? []
        let cast = meta.map { VodMetadataEnricher.Companion.shared.castNames(entry: $0) } ?? []

        NavigationStack {
            ScrollView {
                VStack(alignment: .leading, spacing: 14) {
                    if let toast = model.toastState { Text(toast.message).accessibilityAddTraits(.isStaticText) }
                    Text(item.name).font(DialbirdTheme.font(22, weight: .bold))

                    if let meta {
                        tmdbMetadataSummary(meta)
                    }

                    let overviewText = item.overview.isEmpty ? (meta?.overview ?? "") : item.overview
                    let hideHeaderSpoiler = st.hideUnstartedEpisodeSpoilers
                        && item.type.caseInsensitiveCompare("Episode") == .orderedSame
                        && !item.played
                        && item.resumePositionMs <= 0
                    if hideHeaderSpoiler {
                        Text(model.loc("vod_episode_spoiler_hidden")).font(DialbirdTheme.font(13)).foregroundStyle(.secondary)
                    } else if !overviewText.isEmpty {
                        Text(overviewText).font(DialbirdTheme.font(13)).foregroundStyle(.secondary)
                    }

                    personChipsSection(directors: directors, cast: cast) {
                        model.store.dismissJellyfinDetail()
                    }

                    HStack(spacing: 10) {
                        let inJfWatchlist = model.store.isInJellyfinWatchlist(item: item)
                        Button {
                            _ = model.store.toggleJellyfinWatchlist(
                                item: item,
                                posterUrl: jellyfinPosterUrl(for: item, serverUrl: st.jellyfin.serverUrl)
                            )
                        } label: {
                            Label(
                                model.loc(inJfWatchlist ? "vod_watchlist_remove" : "vod_watchlist_add"),
                                systemImage: inJfWatchlist ? "bookmark.fill" : "bookmark"
                            )
                        }
                        .buttonStyle(.bordered)

                        if !st.isMutationRestricted {
                            let targetWatched = !item.played
                            Button {
                                if item.type == "Series" {
                                    confirmJellyfinWatched = (item: item, watched: targetWatched)
                                } else {
                                    jellyfinWatchedBusy = true
                                    Task {
                                        let ok = (try? await model.store.setJellyfinItemWatched(item: item, watched: targetWatched))?.boolValue == true
                                        jellyfinWatchedBusy = false
                                        if !ok {
                                            model.store.showToast(msg: model.loc("vod_mark_watched_failed"), action: nil)
                                        }
                                    }
                                }
                            } label: {
                                Label(
                                    model.loc(targetWatched ? "vod_mark_watched" : "vod_mark_unwatched"),
                                    systemImage: targetWatched ? "checkmark.circle" : "circle"
                                )
                            }
                            .buttonStyle(.bordered)
                            .disabled(jellyfinWatchedBusy)
                        }
                    }

                    if item.type == "Series" {
                        if !jf.detailSeasons.isEmpty {
                            ScrollView(.horizontal, showsIndicators: false) {
                                HStack {
                                    ForEach(jf.detailSeasons, id: \.id) { season in
                                        let unwatched = season.unwatchedItemCount?.intValue ?? 0
                                        let seasonTitle = unwatched > 0 ? "\(season.name) (\(unwatched))" : season.name
                                        Button {
                                            model.store.selectJellyfinSeason(seasonId: season.id)
                                        } label: {
                                            DialbirdPill(title: seasonTitle, isSelected: jf.selectedSeasonId == season.id)
                                        }
                                        .buttonStyle(.dialbirdPillFocus)
                                    }
                                }
                            }
                        }
                        ForEach(Array(jf.detailEpisodes.enumerated()), id: \.offset) { idx, ep in
                            let hideEpSpoiler = st.hideUnstartedEpisodeSpoilers && !ep.played && ep.resumePositionMs <= 0
                            HStack(spacing: 8) {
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
                                        VStack(alignment: .leading, spacing: 2) {
                                            Text(ep.name)
                                            if hideEpSpoiler {
                                                Text(model.loc("vod_episode_spoiler_hidden"))
                                                    .font(.caption)
                                                    .foregroundStyle(.secondary)
                                            }
                                        }
                                        Spacer()
                                        if ep.played {
                                            Image(systemName: "checkmark.circle.fill")
                                                .foregroundStyle(theme.accent)
                                        }
                                        Image(systemName: "play.circle")
                                    }
                                    .padding(.vertical, 6)
                                }
                                downloadButton(sourceId: "jellyfin", itemId: ep.id) {
                                    model.enqueueJellyfinDownload(item: ep)
                                }
                                .buttonStyle(.bordered)
                            }
                        }
                    } else {
                        ScrollView(.horizontal, showsIndicators: false) {
                            HStack(spacing: 10) {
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
                                if item.resumePositionMs >= 5_000 {
                                    Button(model.loc("vod_play_from_start")) {
                                        model.store.dismissJellyfinDetail()
                                        model.store.openJellyfinPlayback(
                                            item: item,
                                            nextEpisode: nil,
                                            episodeQueue: [],
                                            startOver: true,
                                            forceTranscode: false,
                                            overrideStartPositionMs: PlaybackConstants.shared.TIME_UNSET
                                        )
                                    }
                                    .buttonStyle(.bordered)
                                }
                                downloadButton(sourceId: "jellyfin", itemId: item.id) {
                                    model.enqueueJellyfinDownload(item: item)
                                }
                                .buttonStyle(.bordered)
                            }
                        }
                    }
                }
                .padding(20)
            }
            .onAppear {
                if st.tmdbConfigured {
                    model.enrichVodMetadata(kind: kind, title: metaTitle, year: metaYear)
                }
            }
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button(model.loc("common_close")) { model.store.dismissJellyfinDetail() }
                }
            }
            .alert(
                model.loc((confirmJellyfinWatched?.watched ?? true) ? "vod_mark_all_watched_title" : "vod_mark_all_unwatched_title"),
                isPresented: Binding(
                    get: { confirmJellyfinWatched != nil },
                    set: { if !$0 { confirmJellyfinWatched = nil } }
                )
            ) {
                Button(model.loc("common_cancel"), role: .cancel) { confirmJellyfinWatched = nil }
                if let pending = confirmJellyfinWatched {
                    Button(model.loc(pending.watched ? "vod_mark_watched" : "vod_mark_unwatched")) {
                        confirmJellyfinWatched = nil
                        jellyfinWatchedBusy = true
                        Task {
                            let ok = (try? await model.store.setJellyfinItemWatched(item: pending.item, watched: pending.watched))?.boolValue == true
                            jellyfinWatchedBusy = false
                            if !ok {
                                model.store.showToast(msg: model.loc("vod_mark_watched_failed"), action: nil)
                            }
                        }
                    }
                }
            } message: {
                if let pending = confirmJellyfinWatched {
                    Text(model.loc("vod_mark_all_confirm_body", pending.item.name))
                }
            }
        }
    }

    @ViewBuilder
    private func tmdbMetadataSummary(_ meta: VodMetadataCacheEntity) -> some View {
        let genres = VodMetadataEnricher.Companion.shared.genreNames(entry: meta)
        HStack(spacing: 10) {
            if meta.ratingVoteAvg > 0 {
                Text(String(format: "TMDB ★ %.1f", meta.ratingVoteAvg))
                    .font(DialbirdTheme.font(12, weight: .bold))
                    .foregroundStyle(.yellow)
            }
            if !meta.year.isEmpty {
                Text(meta.year)
                    .font(DialbirdTheme.font(12))
                    .foregroundStyle(.secondary)
            }
            if !genres.isEmpty {
                Text(genres.joined(separator: " · "))
                    .font(DialbirdTheme.font(12))
                    .foregroundStyle(.secondary)
                    .lineLimit(1)
            }
        }
    }

    @ViewBuilder
    private func personChipsSection(directors: [String], cast: [String], onSelect: @escaping () -> Void) -> some View {
        if !directors.isEmpty {
            VStack(alignment: .leading, spacing: 6) {
                Text(model.loc("vod_directors_label"))
                    .font(DialbirdTheme.font(12, weight: .semibold))
                    .foregroundStyle(.secondary)
                ScrollView(.horizontal, showsIndicators: false) {
                    HStack(spacing: 8) {
                        ForEach(directors, id: \.self) { person in
                            Button {
                                model.filterVodByPerson(person)
                                onSelect()
                            } label: {
                                DialbirdPill(title: person, icon: "megaphone.fill")
                            }
                            .buttonStyle(.dialbirdPillFocus)
                        }
                    }
                }
            }
        }
        if !cast.isEmpty {
            VStack(alignment: .leading, spacing: 6) {
                Text(model.loc("vod_cast_label"))
                    .font(DialbirdTheme.font(12, weight: .semibold))
                    .foregroundStyle(.secondary)
                ScrollView(.horizontal, showsIndicators: false) {
                    HStack(spacing: 8) {
                        ForEach(cast, id: \.self) { person in
                            Button {
                                model.filterVodByPerson(person)
                                onSelect()
                            } label: {
                                DialbirdPill(title: person, icon: "person.fill")
                            }
                            .buttonStyle(.dialbirdPillFocus)
                        }
                    }
                }
            }
        }
    }

    private func mergedPeople(tmdbList: [String], csvFallback: String) -> [String] {
        if !tmdbList.isEmpty { return tmdbList }
        return csvFallback
            .split(separator: ",")
            .map { $0.trimmingCharacters(in: .whitespacesAndNewlines) }
            .filter { !$0.isEmpty }
    }
}
