import SwiftUI
import DialbirdCore

struct LiveGuideView: View {
    @Environment(AppModel.self) private var model
    @Environment(\.dialbirdTheme) private var theme
    @Environment(\.horizontalSizeClass) private var hSizeClass

    @State private var inspectedChannel: ChannelEntity?
    @State private var inspectedProgram: EpgProgramEntity?
    @State private var programSearchResults: [EpgSearchResult] = []
    @State private var showChannelOptions = false
    @State private var customTitleInput = ""
    @State private var customGroupInput = ""

    private var isInspectorSplit: Bool {
        #if os(tvOS)
        return true
        #else
        return hSizeClass == .regular
        #endif
    }

    var body: some View {
        let st = model.uiState
        let displayed = filteredChannels(st)
        let selectedChannel = inspectedChannel ?? displayed.first

        VStack(spacing: 0) {
            guideToolbar(st, displayedCount: displayed.count)

            if st.guideHealth.shouldShowBanner {
                guideHealthBanner(st.guideHealth)
            }

            if isInspectorSplit {
                HStack(spacing: 0) {
                    channelListPane(displayed, state: st, selectedId: selectedChannel?.channelId)
                        .frame(maxWidth: .infinity, maxHeight: .infinity)

                    if let ch = selectedChannel {
                        Divider().overlay(theme.cardDivider)
                        inspectorPane(channel: ch, state: st)
                            .frame(width: 340)
                            .background(theme.drawer)
                    }
                }
            } else {
                channelListPane(displayed, state: st, selectedId: selectedChannel?.channelId)
            }
        }
        .sheet(isPresented: $showChannelOptions) {
            if let ch = inspectedChannel {
                channelOptionsSheet(channel: ch, state: st)
            }
        }
    }

    @ViewBuilder
    private func guideToolbar(_ st: MainUiState, displayedCount: Int) -> some View {
        VStack(alignment: .leading, spacing: 10) {
            HStack(spacing: 12) {
                Text(sectionHeading(st.activeSection))
                    .font(DialbirdTheme.font(22, weight: .bold))
                    .foregroundStyle(theme.textPrimary)

                Spacer()

                Text("\(displayedCount)")
                    .font(DialbirdTheme.font(13, weight: .semibold))
                    .foregroundStyle(theme.accentText)

                Button {
                    model.store.syncEpgOnlyNow()
                } label: {
                    DialbirdPill(title: model.loc("common_refresh"), icon: "arrow.clockwise")
                }
                .buttonStyle(.plain)
            }

            HStack(spacing: 10) {
                TextField(
                    model.loc("guide_search_hint"),
                    text: Binding(
                        get: { st.directorySearchQuery },
                        set: { q in
                            model.store.setDirectorySearchQuery(q: q)
                            triggerProgramSearch(q)
                        }
                    )
                )
                .textFieldStyle(.roundedBorder)

                if !st.directorySearchQuery.isEmpty {
                    Button(model.loc("common_clear")) {
                        model.store.setDirectorySearchQuery(q: "")
                        programSearchResults = []
                    }
                    .buttonStyle(.bordered)
                }

                Button {
                    model.store.setTvGuideFavoritesOnly(favOnly: !st.tvGuideFavoritesOnly)
                } label: {
                    DialbirdPill(
                        title: model.loc("nav_favorites"),
                        isSelected: st.tvGuideFavoritesOnly,
                        icon: "star.fill"
                    )
                }
                .buttonStyle(.plain)

                if st.activeSection == .tvGuide {
                    Button {
                        model.store.setTvGuideReplaysOnly(replaysOnly: !st.tvGuideReplaysOnly)
                    } label: {
                        DialbirdPill(
                            title: model.loc("guide_replays_filter"),
                            isSelected: st.tvGuideReplaysOnly,
                            icon: "clock.arrow.trianglehead.counterclockwise.rotate.90"
                        )
                    }
                    .buttonStyle(.plain)
                }
            }

            ScrollView(.horizontal, showsIndicators: false) {
                HStack(spacing: 8) {
                    Button {
                        model.store.selectBucket(bucket: nil)
                    } label: {
                        DialbirdPill(title: model.loc("guide_show_all_channels"), isSelected: st.selectedBucket == nil)
                    }
                    .buttonStyle(.plain)

                    ForEach(st.buckets, id: \.self) { bucket in
                        Button {
                            model.store.selectBucket(bucket: bucket)
                        } label: {
                            DialbirdPill(title: bucket, isSelected: st.selectedBucket == bucket)
                        }
                        .buttonStyle(.plain)
                    }
                }
            }
        }
        .padding(.horizontal, 18)
        .padding(.vertical, 12)
        .background(theme.drawer.overlay(alignment: .bottom) { Divider().overlay(theme.cardDivider) })
    }

    @ViewBuilder
    private func guideHealthBanner(_ health: GuideHealthSummary) -> some View {
        HStack(spacing: 12) {
            Image(systemName: "exclamationmark.triangle.fill")
                .foregroundStyle(theme.warning)
            VStack(alignment: .leading, spacing: 2) {
                Text(health.errorSummary.isEmpty ? model.loc("guide_health_stale_title") : health.errorSummary)
                    .font(DialbirdTheme.font(13, weight: .semibold))
                    .foregroundStyle(theme.textPrimary)
                if !health.affectedSourceNames.isEmpty {
                    Text(health.affectedSourceNames.joined(separator: ", "))
                        .font(DialbirdTheme.font(11))
                        .foregroundStyle(theme.textMuted)
                }
            }
            Spacer()
            Button(model.loc("guide_health_retry_btn")) {
                model.store.syncEpgOnlyNow()
            }
            .buttonStyle(.bordered)
        }
        .padding(.horizontal, 18)
        .padding(.vertical, 10)
        .background(theme.cardFocused)
    }

    @ViewBuilder
    private func channelListPane(_ channels: [ChannelEntity], state st: MainUiState, selectedId: String?) -> some View {
        let nowSec = Int64(Date().timeIntervalSince1970)
        let tz = DialbirdTimeFormatter.resolvedTimeZone(useDeviceLocal: st.useDeviceLocalTimezone, manualId: st.manualTimezoneId)

        ScrollView {
            LazyVStack(spacing: 8) {
                if !programSearchResults.isEmpty {
                    Text(model.loc("guide_showing_epg_matches", Int64(programSearchResults.count)))
                        .font(DialbirdTheme.font(12, weight: .semibold))
                        .foregroundStyle(theme.accentText)
                        .frame(maxWidth: .infinity, alignment: .leading)
                }

                if channels.isEmpty {
                    DialbirdSurfaceCard {
                        VStack(alignment: .leading, spacing: 8) {
                            Text(st.tvGuideFavoritesOnly ? model.loc("guide_no_favorites_title") : model.loc("guide_no_channels_title"))
                                .font(DialbirdTheme.font(16, weight: .bold))
                                .foregroundStyle(theme.textPrimary)
                            Text(st.tvGuideFavoritesOnly ? model.loc("guide_no_favorites_body") : model.loc("guide_no_channels_body"))
                                .font(DialbirdTheme.font(13))
                                .foregroundStyle(theme.textMuted)
                        }
                        .frame(maxWidth: .infinity, alignment: .leading)
                    }
                } else {
                    ForEach(channels, id: \.channelId) { ch in
                        let progs = st.epgByChannelId[ch.channelId] ?? []
                        let cur = progs.first { $0.startEpochSec <= nowSec && $0.endEpochSec > nowSec }
                        let next = progs.first { $0.startEpochSec >= (cur?.endEpochSec ?? nowSec) }
                        let isFav = st.favoriteChannelIds.contains(ch.channelId)
                        let isSelected = (ch.channelId == selectedId)

                        Button {
                            inspectedChannel = ch
                            inspectedProgram = cur
                            if !isInspectorSplit || isSelected {
                                model.store.openChannelInSinglePlayer(
                                    channel: ch,
                                    feedOptions: [],
                                    activeFeedIdx: 0,
                                    gameId: nil,
                                    originTeamKey: nil,
                                    guideProgramStartSec: cur.map { KotlinLong(value: $0.startEpochSec) }
                                )
                            } else if st.previewInGuide {
                                model.store.previewChannelInGuide(channel: ch)
                            }
                        } label: {
                            DialbirdSurfaceCard(isSelected: isSelected, padding: 12) {
                                HStack(spacing: 12) {
                                    ChannelLogoBadge(logoUrl: ch.logoUrl, title: ch.title, size: 42)
                                    VStack(alignment: .leading, spacing: 4) {
                                        HStack(spacing: 6) {
                                            if let num = ch.channelNumber {
                                                Text("\(num)")
                                                    .font(DialbirdTheme.font(12, weight: .bold))
                                                    .foregroundStyle(theme.textSubtle)
                                            }
                                            Text(model.store.resolveDisplayChannelTitle(channel: ch, state: st))
                                                .font(DialbirdTheme.font(15, weight: .semibold))
                                                .foregroundStyle(theme.textPrimary)
                                                .lineLimit(1)
                                            QualityTagBadge(heightPx: ch.heightPx, fpsTier: ch.fpsTier)
                                            if ch.hasCatchup {
                                                Image(systemName: "clock.arrow.circlepath")
                                                    .font(.system(size: 11))
                                                    .foregroundStyle(theme.accentText)
                                            }
                                        }

                                        if let cur {
                                            let tStart = DialbirdTimeFormatter.formatClockTime(epochSec: cur.startEpochSec, use24Hour: st.use24HourTime, timeZone: tz)
                                            let tEnd = DialbirdTimeFormatter.formatClockTime(epochSec: cur.endEpochSec, use24Hour: st.use24HourTime, timeZone: tz)
                                            Text("\(cur.title) (\(tStart) - \(tEnd))")
                                                .font(DialbirdTheme.font(13, weight: .medium))
                                                .foregroundStyle(theme.textMuted)
                                                .lineLimit(1)
                                            let frac = cur.endEpochSec > cur.startEpochSec
                                                ? min(1.0, max(0.0, Double(nowSec - cur.startEpochSec) / Double(cur.endEpochSec - cur.startEpochSec)))
                                                : 0.0
                                            ProgressView(value: frac)
                                                .tint(theme.accent)
                                        } else {
                                            Text(ch.bucket.isEmpty ? model.loc("guide_no_schedule_info") : ch.bucket)
                                                .font(DialbirdTheme.font(12))
                                                .foregroundStyle(theme.textSubtle)
                                        }

                                        if let next {
                                            Text("\(model.loc("guide_next_program")): \(next.title)")
                                                .font(DialbirdTheme.font(11))
                                                .foregroundStyle(theme.textSubtle)
                                                .lineLimit(1)
                                        }
                                    }
                                    Spacer()
                                    Button {
                                        model.store.toggleFavorite(channelId: ch.channelId, channelTitle: ch.title)
                                    } label: {
                                        Image(systemName: isFav ? "star.fill" : "star")
                                            .foregroundStyle(isFav ? theme.accentText : theme.textSubtle)
                                    }
                                    .buttonStyle(.plain)
                                }
                            }
                        }
                        .buttonStyle(.plain)
                    }
                }
            }
            .padding(16)
        }
    }

    @ViewBuilder
    private func inspectorPane(channel ch: ChannelEntity, state st: MainUiState) -> some View {
        let nowSec = Int64(Date().timeIntervalSince1970)
        let progs = st.epgByChannelId[ch.channelId] ?? []
        let targetProg = inspectedProgram ?? progs.first { $0.startEpochSec <= nowSec && $0.endEpochSec > nowSec }
        let tz = DialbirdTimeFormatter.resolvedTimeZone(useDeviceLocal: st.useDeviceLocalTimezone, manualId: st.manualTimezoneId)

        ScrollView {
            VStack(alignment: .leading, spacing: 14) {
                if st.previewInGuide && st.guidePreviewChannelId == ch.channelId {
                    VideoSlotSurface(slotId: 10, engine: model.playbackEngine, aspectMode: .fit)
                        .frame(height: 175)
                        .clipShape(RoundedRectangle(cornerRadius: 12))
                }

                HStack(spacing: 10) {
                    ChannelLogoBadge(logoUrl: ch.logoUrl, title: ch.title, size: 46)
                    VStack(alignment: .leading, spacing: 2) {
                        Text(model.store.resolveDisplayChannelTitle(channel: ch, state: st))
                            .font(DialbirdTheme.font(17, weight: .bold))
                            .foregroundStyle(theme.textPrimary)
                        Text(ch.bucket)
                            .font(DialbirdTheme.font(12))
                            .foregroundStyle(theme.textMuted)
                    }
                }

                HStack(spacing: 8) {
                    Button(model.loc("guide_watch_live")) {
                        model.store.openChannelInSinglePlayer(
                            channel: ch,
                            feedOptions: [],
                            activeFeedIdx: 0,
                            gameId: nil,
                            originTeamKey: nil,
                            guideProgramStartSec: targetProg.map { KotlinLong(value: $0.startEpochSec) }
                        )
                    }
                    .buttonStyle(.borderedProminent)
                    .tint(theme.accent)

                    Button(model.loc("common_options")) {
                        customTitleInput = ch.title
                        customGroupInput = st.channelPrefs[ch.channelId]?.customGroup ?? ""
                        inspectedChannel = ch
                        showChannelOptions = true
                    }
                    .buttonStyle(.bordered)
                }

                if let prog = targetProg {
                    DialbirdSurfaceCard(padding: 12) {
                        VStack(alignment: .leading, spacing: 6) {
                            Text(prog.title)
                                .font(DialbirdTheme.font(15, weight: .bold))
                                .foregroundStyle(theme.textPrimary)
                            Text("\(DialbirdTimeFormatter.formatClockTime(epochSec: prog.startEpochSec, use24Hour: st.use24HourTime, timeZone: tz)) - \(DialbirdTimeFormatter.formatClockTime(epochSec: prog.endEpochSec, use24Hour: st.use24HourTime, timeZone: tz))")
                                .font(DialbirdTheme.font(12, weight: .medium))
                                .foregroundStyle(theme.accentText)
                            if !prog.description_.isEmpty {
                                Text(prog.description_)
                                    .font(DialbirdTheme.font(12))
                                    .foregroundStyle(theme.textMuted)
                            }
                            HStack(spacing: 8) {
                                Button(model.loc("guide_record_program")) {
                                    Task {
                                        _ = try? await model.store.addRecording(
                                            channel: ch,
                                            title: prog.title,
                                            startMs: prog.startEpochSec * 1000,
                                            endMs: prog.endEpochSec * 1000,
                                            prePaddingMin: st.dvrPrePaddingMin,
                                            postPaddingMin: st.dvrPostPaddingMin
                                        )
                                    }
                                }
                                .buttonStyle(.bordered)

                                if prog.startEpochSec > nowSec {
                                    Button(model.loc("guide_set_reminder")) {
                                        model.store.scheduleReminder(
                                            title: prog.title,
                                            subtitle: ch.title,
                                            channelId: ch.channelId,
                                            gameId: "",
                                            triggerEpochSec: prog.startEpochSec
                                        )
                                    }
                                    .buttonStyle(.bordered)
                                } else if ch.hasCatchup {
                                    Button(model.loc("common_catchup")) {
                                        model.store.openCatchupProgram(
                                            channel: ch,
                                            program: prog,
                                            gameId: nil,
                                            originTeamKey: nil,
                                            startOver: false,
                                            overrideStartPositionMs: PlaybackConstants.shared.TIME_UNSET
                                        )
                                    }
                                    .buttonStyle(.bordered)
                                }
                            }
                        }
                        .frame(maxWidth: .infinity, alignment: .leading)
                    }
                }

                if !progs.isEmpty {
                    Text(model.loc("nav_tv_guide"))
                        .font(DialbirdTheme.font(13, weight: .bold))
                        .foregroundStyle(theme.textMuted)
                    ForEach(progs.prefix(12), id: \.startEpochSec) { prog in
                        Button {
                            inspectedProgram = prog
                        } label: {
                            HStack {
                                Text(DialbirdTimeFormatter.formatClockTime(epochSec: prog.startEpochSec, use24Hour: st.use24HourTime, timeZone: tz))
                                    .font(DialbirdTheme.font(11, weight: .semibold))
                                    .foregroundStyle(theme.accentText)
                                Text(prog.title)
                                    .font(DialbirdTheme.font(12))
                                    .foregroundStyle(theme.textPrimary)
                                    .lineLimit(1)
                                Spacer()
                            }
                            .padding(.vertical, 4)
                        }
                        .buttonStyle(.plain)
                    }
                }
            }
            .padding(16)
        }
    }

    @ViewBuilder
    private func channelOptionsSheet(channel ch: ChannelEntity, state st: MainUiState) -> some View {
        NavigationStack {
            Form {
                Section(model.loc("guide_ctx_rename_channel")) {
                    TextField(model.loc("guide_ctx_custom_channel_name"), text: $customTitleInput)
                    Button(model.loc("guide_ctx_save_name")) {
                        model.store.renameChannel(channelId: ch.channelId, customTitle: customTitleInput)
                        showChannelOptions = false
                    }
                    Button(model.loc("guide_ctx_reset_name")) {
                        model.store.renameChannel(channelId: ch.channelId, customTitle: nil)
                        showChannelOptions = false
                    }
                }
                Section(model.loc("guide_ctx_assign_group")) {
                    TextField(model.loc("guide_ctx_custom_group_name"), text: $customGroupInput)
                    Button(model.loc("common_save")) {
                        model.store.assignChannelCustomGroup(channelId: ch.channelId, customGroup: customGroupInput)
                        showChannelOptions = false
                    }
                }
                Section {
                    Button(model.loc("guide_ctx_hide_channel"), role: .destructive) {
                        model.store.setChannelHidden(channelId: ch.channelId, hidden: true, title: ch.title)
                        showChannelOptions = false
                    }
                }
            }
            .navigationTitle(ch.title)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button(model.loc("common_close")) { showChannelOptions = false }
                }
            }
        }
    }

    private func filteredChannels(_ st: MainUiState) -> [ChannelEntity] {
        var base = st.visibleChannels
        if st.activeSection == .favorites || st.tvGuideFavoritesOnly {
            base = base.filter { st.favoriteChannelIds.contains($0.channelId) }
        }
        if st.tvGuideReplaysOnly {
            base = base.filter { $0.hasCatchup }
        }
        if let bucket = st.selectedBucket {
            base = base.filter { $0.bucket == bucket }
        }
        let q = st.directorySearchQuery.trimmingCharacters(in: .whitespacesAndNewlines)
        if !q.isEmpty {
            let lower = q.lowercased()
            let ftsIds = st.ftsSearchChannelIds
            base = base.filter { ch in
                ch.title.lowercased().contains(lower) ||
                ch.bucket.lowercased().contains(lower) ||
                (ftsIds?.contains(ch.channelId) ?? false)
            }
        }
        return base
    }

    private func triggerProgramSearch(_ q: String) {
        let trimmed = q.trimmingCharacters(in: .whitespacesAndNewlines)
        guard trimmed.count >= 2 else {
            programSearchResults = []
            return
        }
        Task {
            let hits = try? await model.store.searchGuidePrograms(query: trimmed, includeCatchupDays: 7, limit: 80)
            programSearchResults = hits ?? []
        }
    }

    private func sectionHeading(_ section: NavSection) -> String {
        switch section {
        case .favorites: return model.loc("nav_favorites")
        case .allChannels: return model.loc("nav_all_channels")
        default: return model.loc("nav_tv_guide")
        }
    }
}
