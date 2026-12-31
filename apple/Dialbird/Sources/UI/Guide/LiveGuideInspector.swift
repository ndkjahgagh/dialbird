import SwiftUI
import DialbirdCore

private struct GuideCatchupRequest: Equatable {
    let channel: ChannelEntity
    let programme: EpgProgramEntity?
    let profileId: String
    let showOnDemand: Bool
    let downloadIds: Set<String>
}

/// Inspector pane, compact preview bar, and per-channel options sheet split from `LiveGuideView` (`A-MOD-1`, `A-PARITY-2`).
extension LiveGuideView {
    @ViewBuilder
    func inspectorPane(channel ch: ChannelEntity, state st: MainUiState, selectedProgram: EpgProgramEntity?) -> some View {
        let nowSec = guideNowSec
        // Bounded 24-hour window around now/selected programme instead of bridging all 7 days eagerly.
        let centerSec = selectedProgram?.startEpochSec ?? nowSec
        let progs = AppleModelBuilders.shared.programsInWindowForChannel(
            state: st,
            channelId: ch.channelId,
            windowStartSec: centerSec - 7_200,
            windowEndSec: centerSec + 86_400
        )
        let targetProg = selectedProgram
            ?? AppleModelBuilders.shared.nowAndNextProgram(state: st, channelId: ch.channelId, nowSec: nowSec).current
        let tz = DialbirdTimeFormatter.resolvedTimeZone(useDeviceLocal: st.useDeviceLocalTimezone, manualId: st.manualTimezoneId)
        let catchupTaskKey = GuideCatchupRequest(
            channel: ch, programme: targetProg, profileId: st.activeProfile.id,
            showOnDemand: model.shellSlice.showOnDemandTab, downloadIds: model.catalogSlice.downloadIds
        )

        ScrollView {
            VStack(alignment: .leading, spacing: 14) {
                if showCompactInspector, let result = recordingResult { Text(result).font(.callout) }
                if canShowInlinePreview(for: st) && st.guidePreviewChannelId == ch.channelId {
                    ZStack(alignment: .topTrailing) {
                        VideoSlotSurface(slotId: 0, engine: model.playbackEngine, aspectMode: .fit)
                            .frame(height: 175)
                            .clipShape(RoundedRectangle(cornerRadius: 12))
                        if st.guidePreviewChannelId != nil {
                            Button {
                                manuallyStoppedPreviewId = st.guidePreviewChannelId
                                model.store.stopGuidePreview()
                            } label: {
                                let dark = theme.darkOverlayTheme
                                Image(systemName: "xmark.circle.fill")
                                    .font(.system(size: 18, weight: .semibold))
                                    .foregroundStyle(dark.overlayText)
                                    .padding(6)
                                    .background(Circle().fill(dark.overlayCard))
                                    .padding(4)
                            }
                            .buttonStyle(.dialbirdFocus(cornerRadius: 10))
                            .environment(\.dialbirdTheme, theme.darkOverlayTheme)
                            .accessibilityLabel(model.loc("a11y_stop_preview"))
                        }
                    }
                }

                HStack(spacing: 10) {
                    ChannelLogoBadge(logoUrl: ch.logoUrl, title: ch.title, size: 46) {
                        model.reportChannelLogoLoadFailed(channelId: ch.channelId, sourceId: ch.sourceId)
                    }
                    VStack(alignment: .leading, spacing: 2) {
                        Text(model.store.resolveDisplayChannelTitle(channel: ch, state: st))
                            .font(DialbirdTheme.font(17, weight: .bold))
                            .foregroundStyle(theme.textPrimary)
                        Text(ch.bucket)
                            .font(DialbirdTheme.font(12))
                            .foregroundStyle(theme.textMuted)
                        if st.channelGrouping.isManaged(id: ch.channelId) {
                            Text(model.loc(st.channelGrouping.isSplit(id: ch.channelId) ? "feed_group_split_status" : "feed_group_merged_status"))
                                .font(DialbirdTheme.font(11, weight: .semibold))
                                .foregroundStyle(theme.accentText)
                        }
                    }
                }

                let replaysLocked = st.effectiveParentRules.restricted && st.effectiveParentRules.lockReplays
                let canDispatcharr = model.store.canRecordOnDispatcharr(channel: ch)
                let canRecordProvider = model.isCompanionPaired || canDispatcharr
                let dvrAvailable = st.enabledModules.effectiveDvr && canRecordProvider
                let eligibility = AppleGuideProgramActionEligibility.evaluate(
                    channel: ch,
                    program: targetProg,
                    nowSec: nowSec,
                    dvrAvailable: dvrAvailable,
                    isMutationRestricted: st.isMutationRestricted,
                    replaysLocked: replaysLocked
                )

                HStack(spacing: 8) {
                    if eligibility.primaryAction == .playCatchup, let prog = targetProg {
                        Button(model.loc("guide_play_catchup_replay")) {
                            showCompactInspector = false
                            model.store.openCatchupProgram(
                                channel: ch,
                                program: prog,
                                gameId: nil,
                                originTeamKey: nil,
                                startOver: false,
                                overrideStartPositionMs: PlaybackConstants.shared.TIME_UNSET
                            )
                        }
                        .buttonStyle(.dialbirdPrimary)

                        Button(model.loc("guide_watch_live")) {
                            showCompactInspector = false
                            model.store.openChannelInSinglePlayer(
                                channel: ch,
                                feedOptions: [],
                                activeFeedIdx: 0,
                                gameId: nil,
                                originTeamKey: nil,
                                guideProgramStartSec: nil
                            )
                        }
                        .buttonStyle(.bordered)
                    } else if eligibility.primaryAction == .scheduleRecording, let prog = targetProg {
                        Button(model.loc("guide_schedule_recording")) {
                            requestGuideRecording(channel: ch, program: prog, state: st, canDispatcharr: canDispatcharr)
                        }
                        .disabled(recordingPending)
                        .buttonStyle(.dialbirdPrimary)

                        Button(model.loc("guide_watch_live")) {
                            showCompactInspector = false
                            model.store.openChannelInSinglePlayer(
                                channel: ch,
                                feedOptions: [],
                                activeFeedIdx: 0,
                                gameId: nil,
                                originTeamKey: nil,
                                guideProgramStartSec: nil
                            )
                        }
                        .buttonStyle(.bordered)
                    } else {
                        Button(model.loc("guide_watch_live")) {
                            showCompactInspector = false
                            model.store.openChannelInSinglePlayer(
                                channel: ch,
                                feedOptions: [],
                                activeFeedIdx: 0,
                                gameId: nil,
                                originTeamKey: nil,
                                guideProgramStartSec: targetProg.map { KotlinLong(value: $0.startEpochSec) }
                            )
                        }
                        .buttonStyle(.dialbirdPrimary)
                    }

                    if !st.isMutationRestricted {
                        Button(model.loc("common_options")) {
                            let pref = AppleModelBuilders.shared.channelPref(state: st, channelId: ch.channelId)
                            customTitleInput = model.store.resolveDisplayChannelTitle(channel: ch, state: st)
                            customGroupInput = pref?.customGroup ?? ""
                            customEpgTvgIdInput = pref?.customEpgTvgId ?? ""
                            channelEpgOffsetInput = Int(pref?.epgOffsetMinutes ?? 0)
                            backupSearchQuery = ""
                            backupCandidates = []
                            groupingExpanded = false
                            groupingSearchQuery = ""
                            pendingGroupingChoice = nil
                            pendingGroupingReset = false
                            inspectedChannel = ch
                            lastChannelFocusRestoreId = ch.channelId
                            showCompactInspector = false
                            showChannelOptions = true
                        }
                        .buttonStyle(.bordered)
                    }
                }

                if let prog = targetProg {
                    let isFollowed = model.catalogSlice.followedProgrammes.contains {
                        !$0.deleted &&
                        $0.titleQuery.caseInsensitiveCompare(prog.title) == .orderedSame &&
                        ($0.channelId == nil || $0.channelId == ch.channelId)
                    }
                    DialbirdSurfaceCard(padding: 12) {
                        VStack(alignment: .leading, spacing: 6) {
                            Text(prog.title)
                                .font(DialbirdTheme.font(15, weight: .bold))
                                .foregroundStyle(theme.textPrimary)
                            Text("\(DialbirdTimeFormatter.formatClockTime(epochSec: prog.startEpochSec, use24Hour: st.use24HourTime, timeZone: tz, locale: model.activeLocale)) - \(DialbirdTimeFormatter.formatClockTime(epochSec: prog.endEpochSec, use24Hour: st.use24HourTime, timeZone: tz, locale: model.activeLocale))")
                                .font(DialbirdTheme.font(12, weight: .medium))
                                .foregroundStyle(theme.accentText)
                            if prog.isEndTimeInferred {
                                Label(model.loc("guide_inferred_end_badge"), systemImage: "clock.badge.exclamationmark")
                                    .font(DialbirdTheme.font(11, weight: .semibold))
                                    .foregroundStyle(theme.warning)
                            }
                            if !prog.description_.isEmpty {
                                Text(prog.description_)
                                    .font(DialbirdTheme.font(12))
                                    .foregroundStyle(theme.textMuted)
                            }
                            DialbirdShelf {
                                HStack(spacing: 8) {
                                    Button {
                                        _ = model.store.toggleFollowProgramme(
                                            title: prog.title,
                                            channelId: ch.channelId,
                                            channelName: ch.title,
                                            notifyBeforeMinutes: 10,
                                            notifyEnabled: true,
                                            autoRecord: false
                                        )
                                    } label: {
                                        Label(
                                            model.loc(isFollowed ? "guide_following_programme" : "guide_follow_programme"),
                                            systemImage: isFollowed ? "bell.fill" : "bell"
                                        )
                                    }
                                    .buttonStyle(.bordered)
                                    .tint(isFollowed ? theme.accent : nil)

                                    if eligibility.canPlayCatchup && canArchiveCatchup && !st.isMutationRestricted {
                                        Button {
                                            canArchiveCatchup = false
                                            model.store.saveCatchup(channel: ch, program: prog)
                                        } label: {
                                            Label(model.loc("guide_save_catchup_btn"), systemImage: "arrow.down.circle")
                                        }
                                        .buttonStyle(.bordered)
                                    }

                                    if st.enabledModules.effectiveDvr && !st.isMutationRestricted && prog.endEpochSec > nowSec {
                                        if eligibility.canRecord && eligibility.primaryAction != .scheduleRecording {
                                            Button(model.loc("guide_record_program")) {
                                                requestGuideRecording(channel: ch, program: prog, state: st, canDispatcharr: canDispatcharr)
                                            }
                                            .disabled(recordingPending)
                                            .buttonStyle(.bordered)
                                        } else if !canRecordProvider {
                                            VStack(alignment: .leading, spacing: 2) {
                                                Button(model.loc("guide_record_program")) {}
                                                    .buttonStyle(.bordered)
                                                    .disabled(true)
                                                Text(model.loc("companion_pair_subtitle"))
                                                    .font(DialbirdTheme.font(10))
                                                    .foregroundStyle(theme.textSubtle)
                                                    .lineLimit(1)
                                            }
                                        }
                                    }

                                    if eligibility.canSetReminder {
                                        let reminder = ReminderLookup.forProgram(
                                            channelId: ch.channelId, startEpochSec: prog.startEpochSec, in: model.catalogSlice.reminders
                                        )
                                        Button(model.loc(reminder == nil ? "guide_set_reminder" : "guide_cancel_reminder")) {
                                            if let reminder {
                                                model.store.cancelReminder(reminderId: reminder.reminderId)
                                            } else {
                                                model.store.scheduleReminder(
                                                    title: prog.title,
                                                    subtitle: ch.title,
                                                    channelId: ch.channelId,
                                                    gameId: "",
                                                    triggerEpochSec: prog.startEpochSec
                                                )
                                            }
                                        }
                                        .buttonStyle(.bordered)
                                        .tint(reminder == nil ? nil : theme.accent)
                                    }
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
                    ForEach(progs.prefix(12), id: \.id) { prog in
                        Button {
                            inspectedChannel = ch
                            inspectedProgram = prog
                            inspectedSearchKey = nil
                        } label: {
                            HStack {
                                Text(DialbirdTimeFormatter.formatClockTime(epochSec: prog.startEpochSec, use24Hour: st.use24HourTime, timeZone: tz, locale: model.activeLocale))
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
                        .buttonStyle(.dialbirdFocus(cornerRadius: 8))
                    }
                }
            }
            .padding(16)
        }
        .task(id: catchupTaskKey) {
            canArchiveCatchup = false
            guard catchupTaskKey.showOnDemand, let prog = targetProg else { return }
            let ok = (try? await model.store.canSaveCatchup(channel: ch, program: prog))?.boolValue == true
            if !Task.isCancelled { canArchiveCatchup = ok }
        }
    }

    @ViewBuilder
    func compactChannelListPreviewBar(channel ch: ChannelEntity, state st: MainUiState) -> some View {
        let nowSec = guideNowSec
        let cur = AppleModelBuilders.shared.nowAndNextProgram(state: st, channelId: ch.channelId, nowSec: nowSec).current
        let isPreviewing = st.guidePreviewChannelId == ch.channelId

        HStack(spacing: 10) {
            ZStack {
                if isPreviewing {
                    VideoSlotSurface(slotId: 0, engine: model.playbackEngine, aspectMode: .fit)
                } else {
                    ZStack {
                        theme.drawer
                        ChannelLogoBadge(logoUrl: ch.logoUrl, title: ch.title, size: 32)
                    }
                }
            }
            .frame(width: 112, height: 63)
            .clipShape(RoundedRectangle(cornerRadius: 8))
            .overlay(
                RoundedRectangle(cornerRadius: 8)
                    .strokeBorder(isPreviewing ? theme.accentText : theme.borderSubtle, lineWidth: 1.5)
            )

            VStack(alignment: .leading, spacing: 2) {
                Text(model.store.resolveDisplayChannelTitle(channel: ch, state: st))
                    .font(DialbirdTheme.font(12, weight: .bold))
                    .foregroundStyle(theme.accentText)
                    .lineLimit(1)
                Text(cur?.title ?? (ch.bucket.isEmpty ? model.loc("guide_no_schedule_info") : ch.bucket))
                    .font(DialbirdTheme.font(14, weight: .bold))
                    .foregroundStyle(theme.textPrimary)
                    .lineLimit(1)
            }
            .frame(maxWidth: .infinity, alignment: .leading)

            Button(model.loc("guide_watch_live")) {
                model.store.openChannelInSinglePlayer(
                    channel: ch,
                    feedOptions: [],
                    activeFeedIdx: 0,
                    gameId: nil,
                    originTeamKey: nil,
                    guideProgramStartSec: cur.map { KotlinLong(value: $0.startEpochSec) }
                )
            }
            .buttonStyle(.borderedProminent)
            .tint(theme.liveGreen)

            if st.guidePreviewChannelId != nil {
                Button {
                    manuallyStoppedPreviewId = st.guidePreviewChannelId
                    model.store.stopGuidePreview()
                } label: {
                    Image(systemName: "xmark")
                        .font(.system(size: 13, weight: .bold))
                        .padding(6)
                }
                .buttonStyle(.bordered)
                .accessibilityLabel(model.loc("a11y_stop_preview"))
            }
        }
        .padding(.horizontal, 14)
        .padding(.vertical, 8)
        .background(theme.drawer.overlay(alignment: .bottom) { Divider().overlay(theme.cardDivider) })
    }

    @ViewBuilder
    func channelOptionsSheet(channel ch: ChannelEntity, state st: MainUiState) -> some View {
        let pref = AppleModelBuilders.shared.channelPref(state: st, channelId: ch.channelId)
        let grouping = st.channelGrouping
        let canEditGrouping = !st.isMutationRestricted && st.channelGroupingProfileId == st.activeProfile.id
        let eligibleSources = ChannelGrouping.Companion.shared.eligibleSources(sources: st.sources)
        let isManaged = grouping.isManaged(id: ch.channelId)
        let showGroupingSection = canEditGrouping && (isManaged || ChannelGrouping.Companion.shared.eligible(row: ch, sources: eligibleSources))
        let providerBySourceId = Dictionary(
            st.sources.map { ($0.id, $0.name.isEmpty ? model.loc("provider_health_fallback") : $0.name) },
            uniquingKeysWith: { first, _ in first }
        )
        let isFavorite = st.favoriteChannelIds.contains(ch.channelId)
        let currentBackup = pref?.backupChannelId.flatMap { model.store.lookupEnabledChannelById(channelId: $0) }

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

                // A-PARITY-2: Per-channel EPG offset, custom EPG TVG ID, backup channel & order controls.
                Section(model.loc("guide_ctx_epg_offset_min", Int64(channelEpgOffsetInput))) {
                    DialbirdShelf {
                        HStack(spacing: 8) {
                            Button("-60m") {
                                channelEpgOffsetInput = max(-720, channelEpgOffsetInput - 60)
                                model.store.setChannelEpgOffset(channelId: ch.channelId, offsetMinutes: Int32(channelEpgOffsetInput))
                            }
                            .buttonStyle(.bordered)
                            Button("-30m") {
                                channelEpgOffsetInput = max(-720, channelEpgOffsetInput - 30)
                                model.store.setChannelEpgOffset(channelId: ch.channelId, offsetMinutes: Int32(channelEpgOffsetInput))
                            }
                            .buttonStyle(.bordered)
                            Button(model.loc("common_reset")) {
                                channelEpgOffsetInput = 0
                                model.store.setChannelEpgOffset(channelId: ch.channelId, offsetMinutes: 0)
                            }
                            .buttonStyle(.bordered)
                            Button("+30m") {
                                channelEpgOffsetInput = min(720, channelEpgOffsetInput + 30)
                                model.store.setChannelEpgOffset(channelId: ch.channelId, offsetMinutes: Int32(channelEpgOffsetInput))
                            }
                            .buttonStyle(.bordered)
                            Button("+60m") {
                                channelEpgOffsetInput = min(720, channelEpgOffsetInput + 60)
                                model.store.setChannelEpgOffset(channelId: ch.channelId, offsetMinutes: Int32(channelEpgOffsetInput))
                            }
                            .buttonStyle(.bordered)
                        }
                    }

                    TextField(model.loc("guide_ctx_custom_epg_id"), text: $customEpgTvgIdInput)
                        .textInputAutocapitalization(.never)
                        .autocorrectionDisabled()
                    HStack(spacing: 10) {
                        Button(model.loc("common_save")) {
                            model.store.setChannelCustomEpgTvgId(
                                channelId: ch.channelId,
                                customTvgId: customEpgTvgIdInput.trimmingCharacters(in: .whitespacesAndNewlines)
                            )
                        }
                        .buttonStyle(.bordered)
                        if !customEpgTvgIdInput.isEmpty {
                            Button(model.loc("common_clear")) {
                                customEpgTvgIdInput = ""
                                model.store.setChannelCustomEpgTvgId(channelId: ch.channelId, customTvgId: "")
                            }
                            .buttonStyle(.bordered)
                        }
                    }
                }

                Section(model.loc("guide_ctx_backup_channel")) {
                    if let currentBackup {
                        HStack {
                            Text(model.store.resolveDisplayChannelTitle(channel: currentBackup, state: st))
                                .font(DialbirdTheme.font(13, weight: .semibold))
                            Spacer()
                            Button(model.loc("common_clear"), role: .destructive) {
                                model.store.setChannelBackupChannelId(channelId: ch.channelId, backupChannelId: nil)
                            }
                            .buttonStyle(.bordered)
                        }
                    }
                    TextField(model.loc("guide_ctx_backup_search"), text: $backupSearchQuery)
                        .dialbirdTextFieldStyle()
                        .task(id: "\(ch.channelId)|\(backupSearchQuery)|\(st.catalogRevision)") {
                            let q = backupSearchQuery.trimmingCharacters(in: .whitespacesAndNewlines)
                            guard !q.isEmpty else {
                                backupCandidates = []
                                return
                            }
                            let snapshot = UncheckedSendable(value: st)
                            let excludeId = ch.channelId
                            let found = await Task.detached(priority: .userInitiated) {
                                UncheckedSendable(
                                    value: AppleModelBuilders.shared
                                        .searchVisibleChannels(state: snapshot.value, query: q, limit: 25)
                                        .filter { $0.channelId != excludeId }
                                )
                            }.value
                            if !Task.isCancelled {
                                backupCandidates = found.value
                            }
                        }
                    ForEach(backupCandidates, id: \.channelId) { cand in
                        Button {
                            model.store.setChannelBackupChannelId(channelId: ch.channelId, backupChannelId: cand.channelId)
                            backupSearchQuery = ""
                            backupCandidates = []
                        } label: {
                            HStack {
                                Text(model.store.resolveDisplayChannelTitle(channel: cand, state: st))
                                Spacer()
                                Text(cand.bucket).font(.caption).foregroundStyle(.secondary)
                            }
                        }
                    }
                }

                Section(model.loc("guide_ctx_channel_order")) {
                    HStack(spacing: 10) {
                        Button {
                            if isFavorite && (st.activeSection == .favorites || st.tvGuideFavoritesOnly) {
                                model.store.moveFavoriteOrder(channelId: ch.channelId, delta: -1)
                            } else {
                                model.store.moveChannelOrder(channelId: ch.channelId, delta: -1)
                            }
                        } label: {
                            Label(model.loc("a11y_move_up", ch.title), systemImage: "arrow.up")
                        }
                        .buttonStyle(.bordered)

                        Button {
                            if isFavorite && (st.activeSection == .favorites || st.tvGuideFavoritesOnly) {
                                model.store.moveFavoriteOrder(channelId: ch.channelId, delta: 1)
                            } else {
                                model.store.moveChannelOrder(channelId: ch.channelId, delta: 1)
                            }
                        } label: {
                            Label(model.loc("a11y_move_down", ch.title), systemImage: "arrow.down")
                        }
                        .buttonStyle(.bordered)
                    }
                }

                if !st.isMutationRestricted {
                    Section(model.loc("guide_ctx_per_channel_decoder")) {
                        Picker(model.loc("guide_ctx_per_channel_decoder"), selection: Binding<VideoDecoderMode?>(
                            get: { ChannelDecoderChoice.resolve(pref?.preferredVideoDecoder) },
                            set: { model.container.setChannelDecoderOverride(channelId: ch.channelId, mode: $0) }
                        )) {
                            Text(model.loc("common_auto_global")).tag(VideoDecoderMode?.none)
                            Text(model.loc("player_decoder_hardware")).tag(VideoDecoderMode?.some(.hardware))
                            Text(model.loc("player_decoder_software")).tag(VideoDecoderMode?.some(.software))
                        }
                        .pickerStyle(.segmented)
                    }
                }

                if showGroupingSection {
                    channelGroupingSection(
                        channel: ch,
                        grouping: grouping,
                        isManaged: isManaged,
                        providerBySourceId: providerBySourceId,
                        state: st
                    )
                }

                if model.store.isChannelOrSourceCatchupCapable(channel: ch, state: st) &&
                    !(st.effectiveParentRules.restricted && st.effectiveParentRules.lockReplays) {
                    Section(model.loc("common_catchup")) {
                        Button(model.loc("guide_synthetic_catchup")) {
                            let nowSec = Int64(Date().timeIntervalSince1970)
                            showChannelOptions = false
                            model.store.playSyntheticCatchup(
                                channel: ch,
                                program: nil,
                                startEpochSec: nowSec - 3600,
                                durationMinutes: 60
                            )
                        }
                    }
                }

                Section {
                    Button(model.loc("guide_ctx_hide_channel"), role: .destructive) {
                        model.store.setChannelHidden(channelId: ch.channelId, hidden: true, title: ch.title)
                        showChannelOptions = false
                    }
                }
            }
            .navigationTitle(model.store.resolveDisplayChannelTitle(channel: ch, state: st))
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button(model.loc("common_close")) { showChannelOptions = false }
                }
            }
        }
    }

    @ViewBuilder
    private func channelGroupingSection(
        channel ch: ChannelEntity,
        grouping: ChannelGrouping,
        isManaged: Bool,
        providerBySourceId: [String: String],
        state st: MainUiState
    ) -> some View {
        Section(model.loc("feed_group_manage")) {
            if isManaged {
                Text(model.loc(grouping.isSplit(id: ch.channelId) ? "feed_group_split_status" : "feed_group_merged_status"))
                    .font(DialbirdTheme.font(13, weight: .semibold))
                    .foregroundStyle(theme.accentText)
            }

            if grouping.canBePrimary(id: ch.channelId) {
                Button(model.loc(groupingExpanded ? "common_hide" : "feed_group_manage")) {
                    groupingExpanded.toggle()
                    pendingGroupingChoice = nil
                }
            }

            if groupingExpanded {
                Text(model.loc("feed_group_help"))
                    .font(DialbirdTheme.font(12))
                    .foregroundStyle(.secondary)

                TextField(model.loc("guide_ctx_backup_search"), text: $groupingSearchQuery)
                    .dialbirdTextFieldStyle()
                    .task(id: GroupingPeerRequest(ch, groupingSearchQuery, st)) {
                        peers = []
                        let matches = await GroupingPeerRequest.results(ch, groupingSearchQuery, st)
                        if !Task.isCancelled { peers = matches }
                    }
                if peers.isEmpty {
                    Text(model.loc("feed_group_empty"))
                        .font(DialbirdTheme.font(12))
                        .foregroundStyle(.secondary)
                } else {
                    ForEach(peers, id: \.peer.channelId) { entry in
                        let providerName = providerBySourceId[entry.peer.sourceId] ?? model.loc("provider_health_fallback")
                        let peerLabel = "\(entry.peer.title) · \(providerName)"
                        let actionKey: String = {
                            switch entry.choice {
                            case .split: return "feed_group_split"
                            case .merge: return "feed_group_merge"
                            }
                        }()
                        VStack(alignment: .leading, spacing: 6) {
                            Button(model.loc(actionKey, peerLabel)) {
                                pendingGroupingReset = false
                                pendingGroupingChoice = entry.choice
                            }
                            if pendingGroupingChoice == entry.choice {
                                HStack(spacing: 10) {
                                    Button(model.loc("common_cancel")) {
                                        pendingGroupingChoice = nil
                                    }
                                    .buttonStyle(.bordered)
                                    Button(model.loc("common_confirm")) {
                                        model.applyChannelGroupingChoice(entry.choice)
                                        pendingGroupingChoice = nil
                                        groupingExpanded = false
                                    }
                                    .buttonStyle(.dialbirdPrimary)
                                }
                            }
                        }
                    }
                }
            }

            if isManaged {
                Button(model.loc("feed_group_reset"), role: .destructive) {
                    pendingGroupingChoice = nil
                    pendingGroupingReset = true
                }
                if pendingGroupingReset {
                    HStack(spacing: 10) {
                        Button(model.loc("common_cancel")) {
                            pendingGroupingReset = false
                        }
                        .buttonStyle(.bordered)
                        Button(model.loc("common_confirm"), role: .destructive) {
                            model.resetChannelGrouping(channelId: ch.channelId)
                            pendingGroupingReset = false
                        }
                        .buttonStyle(.borderedProminent)
                    }
                }
            }
        }
    }

    func requestGuideRecording(
        channel ch: ChannelEntity,
        program prog: EpgProgramEntity,
        state st: MainUiState,
        canDispatcharr: Bool
    ) {
        guard !recordingPending, !model.currentState.isMutationRestricted else { return }
        if prog.isEndTimeInferred {
            pendingInferredEndRecording = PendingInferredEndRecording(
                channel: ch,
                program: prog,
                canDispatcharr: canDispatcharr
            )
            return
        }
        scheduleGuideRecording(
            channel: ch,
            program: prog,
            state: st,
            canDispatcharr: canDispatcharr,
            postPaddingOverride: nil
        )
    }

    func scheduleGuideRecording(
        channel ch: ChannelEntity,
        program prog: EpgProgramEntity,
        state st: MainUiState,
        canDispatcharr: Bool,
        postPaddingOverride: Int32? = nil
    ) {
        guard !recordingPending, !model.currentState.isMutationRestricted else { return }
        let effectivePostPad = postPaddingOverride ?? st.dvrPostPaddingMin
        recordingPending = true
        recordingResult = nil
        Task { @MainActor in
            defer { recordingPending = false }
            do {
                let err: String?
                if canDispatcharr {
                    err = try await model.store.scheduleDispatcharrRecording(
                        channel: ch,
                        title: prog.title,
                        startMs: prog.startEpochSec * 1000,
                        endMs: prog.endEpochSec * 1000,
                        prePaddingMin: st.dvrPrePaddingMin,
                        postPaddingMin: effectivePostPad
                    )
                } else {
                    err = try await model.store.addRecording(
                        channel: ch,
                        title: prog.title,
                        startMs: prog.startEpochSec * 1000,
                        endMs: prog.endEpochSec * 1000,
                        prePaddingMin: st.dvrPrePaddingMin,
                        postPaddingMin: effectivePostPad
                    )
                }
                guard st.activeProfile.id == model.currentState.activeProfile.id else { return }
                recordingResult = err.flatMap { $0.isEmpty ? nil : $0 } ?? model.loc("err_recording_scheduled")
            } catch {
                recordingResult = model.loc("err_recording_schedule_failed")
            }
            if !showCompactInspector, let result = recordingResult {
                model.store.showToast(msg: result, action: nil)
            }
        }
    }
}
