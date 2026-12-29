import SwiftUI
import DialbirdCore

/// Stable reference handle so SwiftUI can compare `PlayerSideGuide` by object pointer
/// instead of diffing `@Binding` / `@Environment` wrappers on every player position tick.
final class PlayerSideGuideCloseAction {
    @MainActor var close: () -> Void

    init(_ close: @escaping @MainActor () -> Void = {}) {
        self.close = close
    }

    @MainActor func callAsFunction() {
        close()
    }
}

/// Its own view, so the player's position updates do not rebuild the channel list. Holds only
/// a stable reference handle (no `@Binding` or `@Environment` wrappers) so SwiftUI's pointer
/// equality short-circuits before inspecting dynamic properties.
struct PlayerSideGuide: View, Equatable {
    let onClose: PlayerSideGuideCloseAction

    static func == (lhs: PlayerSideGuide, rhs: PlayerSideGuide) -> Bool {
        lhs.onClose === rhs.onClose
    }

    /// Counts body evaluations in debug builds, so a test can show that position updates do not cause any.
    @MainActor static var bodyEvaluations = 0

    @MainActor fileprivate static func noteBodyEvaluation() {
        #if DEBUG
        bodyEvaluations += 1
        #endif
    }

    static func currentProgram(_ programs: [EpgProgramEntity]?, nowSec: Int64) -> EpgProgramEntity? {
        programs?.first { $0.startEpochSec <= nowSec && $0.endEpochSec > nowSec }
    }

    var body: some View {
        PlayerSideGuideContent(onClose: onClose)
    }
}

private struct PlayerSideGuideContent: View {
    @Environment(AppModel.self) private var model
    @Environment(\.dialbirdTheme) private var theme
    let onClose: PlayerSideGuideCloseAction
    #if os(tvOS)
    @FocusState private var tvFocus: String?
    #endif

    var body: some View {
        let _ = PlayerSideGuide.noteBodyEvaluation()
        // A-PERF-1: Subscribe only to catalog/EPG revisions + active channel ID, never monolithic `uiState`.
        let _ = model.catalogSlice.catalogRevision
        let _ = model.epgSlice.epgRevision
        let activeChannelId = model.catalogSlice.activeSingleChannelId
        let st = model.currentState
        // A-PERF-2: Bounded 250-channel window around active channel instead of bridging 40k visibleChannels.
        let channels = AppleModelBuilders.shared.sideGuideChannels(
            state: st,
            activeChannelId: activeChannelId,
            query: "",
            limit: 250
        )

        VStack(alignment: .leading, spacing: 10) {
            HStack {
                Text(model.loc("nav_tv_guide"))
                    .font(DialbirdTheme.font(16, weight: .bold))
                    .foregroundStyle(theme.overlayText)
                Spacer()
                Button(model.loc("common_close")) {
                    onClose()
                }
                .buttonStyle(.bordered)
                #if os(tvOS)
                .focused($tvFocus, equals: "close")
                #endif
            }
            TimelineView(.periodic(from: .now, by: 30)) { context in
                channelList(channels, activeChannelId: activeChannelId, state: st, nowSec: Int64(context.date.timeIntervalSince1970))
            }
        }
        .padding(16)
        .frame(width: 320)
        .background(theme.overlayCard)
        #if os(tvOS)
        .focusSection()
        .defaultFocus($tvFocus, activeChannelId.isEmpty ? "close" : activeChannelId)
        #endif
    }

    private func channelList(_ channels: [ChannelEntity], activeChannelId: String, state st: MainUiState, nowSec: Int64) -> some View {
        ScrollView {
            LazyVStack(spacing: 8) {
                ForEach(channels, id: \.channelId) { ch in
                    channelRow(ch, activeChannelId: activeChannelId, state: st, nowSec: nowSec)
                }
            }
        }
        .scrollClipDisabled()
    }

    @ViewBuilder
    private func channelRow(_ ch: ChannelEntity, activeChannelId: String, state st: MainUiState, nowSec: Int64) -> some View {
        // A-PERF-3: Bridge only the single current programme via Kotlin helper instead of 7 days of EPG.
        let cur = AppleModelBuilders.shared.nowAndNextProgram(state: st, channelId: ch.channelId, nowSec: nowSec).current
        let isCur = ch.channelId == activeChannelId
        Button {
            model.store.openChannelInSinglePlayer(
                channel: ch,
                feedOptions: [],
                activeFeedIdx: 0,
                gameId: nil,
                originTeamKey: nil,
                guideProgramStartSec: cur.map { KotlinLong(value: $0.startEpochSec) }
            )
        } label: {
            HStack(spacing: 10) {
                ChannelLogoBadge(logoUrl: ch.logoUrl, title: ch.title, size: 32)
                VStack(alignment: .leading, spacing: 2) {
                    Text(model.store.resolveDisplayChannelTitle(channel: ch, state: st))
                        .font(DialbirdTheme.font(13, weight: .semibold))
                        .foregroundStyle(theme.overlayText)
                        .lineLimit(1)
                    Text(cur?.title ?? ch.bucket)
                        .font(DialbirdTheme.font(11))
                        .foregroundStyle(theme.overlayTextMuted)
                        .lineLimit(1)
                }
                Spacer()
            }
            .padding(8)
            .background(RoundedRectangle(cornerRadius: 10).fill(isCur ? theme.overlayCardFocused : theme.overlayPillIdle))
        }
        .buttonStyle(.dialbirdFocus(cornerRadius: 10, focusedScale: 1.02))
        #if os(tvOS)
        .focused($tvFocus, equals: ch.channelId)
        #endif
    }
}
