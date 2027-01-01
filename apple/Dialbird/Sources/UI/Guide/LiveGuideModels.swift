import SwiftUI
import DialbirdCore

/// Lightweight search-result freshness key (`DATA-1`): replaces eager 40k-channel / channelPrefs bridging
/// with monotonic `catalogRevision` + scalar filter fields.
struct AppleGuideProgramSearchKey: Equatable {
    let query: String
    let queryRevision: UInt64
    let profileId: String
    let rules: ParentRules
    let epgRevision: Int64
    let catalogRevision: Int64
    let favoriteIds: Set<String>
    let section: String
    let favoritesOnly: Bool
    let replaysOnly: Bool
    let bucket: String?
    var hiddenUnhealthy: Set<String> = []
}

struct AppleGuideProgramSearchSnapshot {
    let key: AppleGuideProgramSearchKey
    let hits: [EpgSearchResult]
    let liveNowHits: [LiveNowSearchHit]

    init(key: AppleGuideProgramSearchKey, hits: [EpgSearchResult], liveNowHits: [LiveNowSearchHit] = []) {
        self.key = key
        self.hits = hits
        self.liveNowHits = liveNowHits
    }

    func results(for currentKey: AppleGuideProgramSearchKey) -> [EpgSearchResult] {
        key == currentKey ? hits : []
    }
}

struct AppleGuideChannelListKey: Equatable {
    let profileId: String
    let catalogRevision: Int64
    let channelsCount: Int
    let favoriteIds: Set<String>
    var favoriteOrder: [String] = []
    var hiddenUnhealthy: Set<String> = []
    let section: String
    let favoritesOnly: Bool
    let replaysOnly: Bool
    let bucket: String?
    let query: String
    let ftsIds: Set<String>?
}

struct AppleGuideProgramSearchTaskKey: Equatable {
    let query: String
    let queryRevision: UInt64
    let savedSearchName: String?
    let savedSearchQuery: String?
    let savedSearchCategory: String?
    let savedSearchTime: GuideSearchTime?
    let savedSearchExcludeRecorded: Bool
    let profileId: String
    let rulesRestricted: Bool
    let rulesLockReplays: Bool
    let epgRevision: Int64
    let listKey: String
    var hiddenUnhealthy: Set<String> = []
}

/// Time-grid geometry with DST-safe and fractional-offset-zone (:00/:30 local alignment) math (`A-PARITY-1`),
/// matching shared `GuideTimeGrid.kt`.
struct GuideTimelineGeometry: Equatable {
    let channelColumnWidth: CGFloat
    let columnGap: CGFloat
    let slotSeconds: Int64
    let slotCount: Int
    let slotWidth: CGFloat

    init(
        channelColumnWidth: CGFloat = 210,
        columnGap: CGFloat = 4,
        slotSeconds: Int64 = 1800,
        slotCount: Int = 6,
        slotWidth: CGFloat = 170
    ) {
        self.channelColumnWidth = max(0, channelColumnWidth)
        self.columnGap = max(0, columnGap)
        self.slotSeconds = max(1, slotSeconds)
        self.slotCount = max(1, slotCount)
        self.slotWidth = max(1, slotWidth)
    }

    var timelineOriginX: CGFloat {
        channelColumnWidth + columnGap
    }

    var totalGridWidth: CGFloat {
        slotWidth * CGFloat(slotCount)
    }

    var totalRowWidth: CGFloat {
        timelineOriginX + totalGridWidth
    }

    var windowDurationSeconds: Int64 {
        slotSeconds * Int64(slotCount)
    }

    /// Floors `nowSec` to the local :00/:30 slot boundary in `timeZone` (e.g. Asia/Kathmandu +05:45 aligns to 7:00/7:30).
    func localSlotFloorSec(nowSec: Int64, timeZone: TimeZone) -> Int64 {
        guard slotSeconds == 1800 else {
            return Self.floorDiv(nowSec, slotSeconds) * slotSeconds
        }
        var cal = Calendar(identifier: .gregorian)
        cal.timeZone = timeZone
        let comps = cal.dateComponents([.minute, .second], from: Date(timeIntervalSince1970: TimeInterval(nowSec)))
        let minute = Int64(comps.minute ?? 0)
        let second = Int64(comps.second ?? 0)
        return nowSec - ((minute % 30) * 60 + second)
    }

    /// UTC-aligned window start preserved for deterministic callers without an explicit `timeZone`.
    func windowStart(nowSec: Int64, offsetSteps: Int) -> Int64 {
        (nowSec / slotSeconds + Int64(offsetSteps)) * slotSeconds
    }

    /// Local-timezone-aligned window start (`A-PARITY-1`).
    func windowStart(nowSec: Int64, offsetSteps: Int, timeZone: TimeZone) -> Int64 {
        localSlotFloorSec(nowSec: nowSec, timeZone: timeZone) + Int64(offsetSteps) * slotSeconds
    }

    func offsetSteps(to epochSec: Int64, nowSec: Int64) -> Int {
        Int(max(-336, min(336, epochSec / slotSeconds - nowSec / slotSeconds)))
    }

    func offsetSteps(to epochSec: Int64, nowSec: Int64, timeZone: TimeZone) -> Int {
        let floorSec = localSlotFloorSec(nowSec: nowSec, timeZone: timeZone)
        let raw = Self.floorDiv(epochSec - floorSec, slotSeconds)
        return Int(max(-336, min(336, raw)))
    }

    /// Step offset (in `slotSeconds` slots relative to `slotFloorSec`) that lands on the same local time of day
    /// `dayDelta` calendar days away in `timeZone` (23h / 25h across DST changes).
    func dayJumpStep(slotFloorSec: Int64, timeZone: TimeZone, dayDelta: Int) -> Int {
        guard dayDelta != 0 else { return 0 }
        var cal = Calendar(identifier: .gregorian)
        cal.timeZone = timeZone
        let baseDate = Date(timeIntervalSince1970: TimeInterval(slotFloorSec))
        guard let targetDate = cal.date(byAdding: .day, value: dayDelta, to: baseDate) else {
            return dayDelta * Int(86_400 / slotSeconds)
        }
        let targetSec = Int64(targetDate.timeIntervalSince1970.rounded())
        return Int(Self.floorDiv(targetSec - slotFloorSec, slotSeconds))
    }

    /// Day deltas from +2..+6 covered by a guide ending at `guideEndSec`.
    func laterDays(slotFloorSec: Int64, timeZone: TimeZone, guideEndSec: Int64) -> [Int] {
        (2...6).filter { delta in
            slotFloorSec + Int64(dayJumpStep(slotFloorSec: slotFloorSec, timeZone: timeZone, dayDelta: delta)) * slotSeconds < guideEndSec
        }
    }

    /// Highlights "Now" (`dayDelta == 0`) only at offset 0; highlights relative day pills by local calendar day.
    func isDayJumpSelected(
        dayDelta: Int,
        windowStepOffset: Int,
        slotFloorSec: Int64,
        windowStartSec: Int64,
        timeZone: TimeZone
    ) -> Bool {
        if dayDelta == 0 { return windowStepOffset == 0 }
        var cal = Calendar(identifier: .gregorian)
        cal.timeZone = timeZone
        let todayStart = cal.startOfDay(for: Date(timeIntervalSince1970: TimeInterval(slotFloorSec)))
        guard let targetDay = cal.date(byAdding: .day, value: dayDelta, to: todayStart) else {
            return false
        }
        let windowDay = cal.startOfDay(for: Date(timeIntervalSince1970: TimeInterval(windowStartSec)))
        return cal.isDate(windowDay, inSameDayAs: targetDay)
    }

    @MainActor
    static func dayJumpLabel(
        dayDelta: Int,
        slotFloorSec: Int64,
        timeZone: TimeZone,
        locale: Locale,
        model: AppModel
    ) -> String {
        switch dayDelta {
        case 0:
            return model.loc("common_now")
        case -1:
            return model.loc("common_yesterday")
        case 1:
            return model.loc("common_tomorrow")
        default:
            var cal = Calendar(identifier: .gregorian)
            cal.timeZone = timeZone
            let base = Date(timeIntervalSince1970: TimeInterval(slotFloorSec))
            let target = cal.date(byAdding: .day, value: dayDelta, to: base) ?? base
            return target.formatted(
                Date.FormatStyle(date: .omitted, time: .omitted, locale: locale, timeZone: timeZone)
                    .weekday(.abbreviated).day()
            )
        }
    }

    func offsetX(for epochSec: Int64, windowStart: Int64) -> CGFloat {
        CGFloat(epochSec - windowStart) / CGFloat(slotSeconds) * slotWidth
    }

    func x(for epochSec: Int64, windowStart: Int64) -> CGFloat {
        timelineOriginX + offsetX(for: epochSec, windowStart: windowStart)
    }

    /// Inset from the semantic leading edge, shared by the header dot and each row.
    func markerInset(at point: CGFloat, width: CGFloat) -> CGFloat {
        max(0, min(totalGridWidth - width, point - width / 2))
    }

    // The horizontal scroll viewport in the column's local coordinates. Do not
    // pin if there would be no usable space left for an adjacent programme.
    static func channelPinOffset(viewport: CGRect?, columnWidth: CGFloat, rightToLeft: Bool) -> CGFloat {
        guard let viewport, viewport.width >= columnWidth + AppleGuideTimelineSegment.minimumTouchWidth else { return 0 }
        return rightToLeft ? min(0, viewport.maxX - columnWidth) : max(0, viewport.minX)
    }

    func slotHeaderX(slotIndex: Int) -> CGFloat {
        timelineOriginX + CGFloat(slotIndex) * slotWidth
    }

    func clampedOffsetX(for epochSec: Int64, windowStart: Int64) -> CGFloat? {
        let windowEnd = windowStart + windowDurationSeconds
        guard epochSec >= windowStart && epochSec <= windowEnd else { return nil }
        return offsetX(for: epochSec, windowStart: windowStart)
    }

    private static func floorDiv(_ a: Int64, _ b: Int64) -> Int64 {
        var q = a / b
        let r = a % b
        if (r != 0) && ((a < 0) != (b < 0)) {
            q -= 1
        }
        return q
    }
}

struct AppleGuideProgramFocusKey: Hashable {
    static let emptyRow = Int64.min
    let channelId: String
    let programStartEpochSec: Int64
}

/// The player replaces the guide in HybridRootView. Resolve its return target
/// against the new filtered rows, never the previous SwiftUI view's indices.
struct AppleGuideReplayReturn: Equatable {
    let profileId: String
    let sequence: Int32
    let target: AppleGuideProgramFocusKey
    var hasProgram: Bool { target.programStartEpochSec != AppleGuideProgramFocusKey.emptyRow }

    func offsetSteps(nowSec: Int64, geometry: GuideTimelineGeometry) -> Int {
        guard hasProgram else { return 0 }
        return geometry.offsetSteps(to: target.programStartEpochSec, nowSec: nowSec)
    }

    func offsetSteps(nowSec: Int64, geometry: GuideTimelineGeometry, timeZone: TimeZone) -> Int {
        guard hasProgram else { return 0 }
        return geometry.offsetSteps(to: target.programStartEpochSec, nowSec: nowSec, timeZone: timeZone)
    }

    enum Destination: Equatable {
        case waiting
        case unavailable
        case row(Int)
    }

    func destination(rows: [ChannelEntity], filterReady: Bool, catalogReady: Bool) -> Destination {
        guard filterReady else { return .waiting }
        if let index = rows.firstIndex(where: { $0.channelId == target.channelId }) {
            return .row(index)
        }
        return catalogReady ? .unavailable : .waiting
    }
}

struct AppleGuideListReturn: Equatable {
    let request: AppleGuideReplayReturn
    let destination: AppleGuideReplayReturn.Destination
}

// A live search match can share a channel ID with its full directory row.
struct AppleGuideListAnchor: Hashable {
    let channelId: String
}

struct AppleGuideWindowLoad: Equatable {
    static let pageSize = 32
    let key: String
    let listRevision: UInt64
    let anchorChunk: Int
    let replay: AppleGuideReplayReturn?

    // Cover the entire anchor page and both neighbours, even on a cold replay return.
    func rowRange(count: Int) -> Range<Int> {
        let anchor = min(max(0, count - 1), anchorChunk * Self.pageSize)
        let start = max(0, anchor - Self.pageSize)
        return start..<min(count, start + 3 * Self.pageSize)
    }

    func canRestore(channelId: String, completed: AppleGuideWindowLoad?) -> Bool {
        replay?.target.channelId == channelId && completed == self
    }
}

/// The video decoder chosen for one channel. Nil follows the global setting.
enum ChannelDecoderChoice {
    static func resolve(_ stored: String?) -> VideoDecoderMode? {
        switch stored?.trimmingCharacters(in: .whitespacesAndNewlines).uppercased() {
        case "HARDWARE": return .hardware
        case "SOFTWARE": return .software
        default: return nil
        }
    }
}

struct AppleGuideProgramActionEligibility: Equatable {
    enum PrimaryAction: Equatable {
        case playCatchup
        case scheduleRecording
        case watchLive
    }

    let isLive: Bool
    let isFuture: Bool
    let isPastCatchupEligible: Bool
    let canRecord: Bool
    let canSetReminder: Bool
    let canPlayCatchup: Bool
    let primaryAction: PrimaryAction

    static func evaluate(
        channelHasCatchup: Bool,
        isCatchupAvailableForProgram: Bool,
        programStartEpochSec: Int64?,
        programEndEpochSec: Int64?,
        nowSec: Int64,
        dvrAvailable: Bool,
        isMutationRestricted: Bool,
        replaysLocked: Bool
    ) -> AppleGuideProgramActionEligibility {
        guard let start = programStartEpochSec, let end = programEndEpochSec, end > start else {
            return AppleGuideProgramActionEligibility(
                isLive: false,
                isFuture: false,
                isPastCatchupEligible: false,
                canRecord: false,
                canSetReminder: false,
                canPlayCatchup: false,
                primaryAction: .watchLive
            )
        }
        let isLive = start <= nowSec && nowSec < end
        let isFuture = start > nowSec
        let isEnded = end <= nowSec
        let canRecord = dvrAvailable && !isMutationRestricted && end > nowSec
        let canSetReminder = isFuture && !isMutationRestricted
        let isPastCatchupEligible = isEnded && channelHasCatchup && isCatchupAvailableForProgram
        let canPlayCatchup = isPastCatchupEligible && !replaysLocked
        let primaryAction: PrimaryAction
        if canPlayCatchup {
            primaryAction = .playCatchup
        } else if isFuture && canRecord {
            primaryAction = .scheduleRecording
        } else {
            primaryAction = .watchLive
        }
        return AppleGuideProgramActionEligibility(
            isLive: isLive,
            isFuture: isFuture,
            isPastCatchupEligible: isPastCatchupEligible,
            canRecord: canRecord,
            canSetReminder: canSetReminder,
            canPlayCatchup: canPlayCatchup,
            primaryAction: primaryAction
        )
    }

    static func evaluate(
        channel: ChannelEntity,
        program: EpgProgramEntity?,
        nowSec: Int64,
        dvrAvailable: Bool,
        isMutationRestricted: Bool,
        replaysLocked: Bool
    ) -> AppleGuideProgramActionEligibility {
        let catchupOk: Bool
        if let program {
            catchupOk = StreamUrlResolver.shared.isCatchupAvailable(channel: channel, program: program, nowSec: nowSec)
        } else {
            catchupOk = false
        }
        return evaluate(
            channelHasCatchup: channel.hasCatchup,
            isCatchupAvailableForProgram: catchupOk,
            programStartEpochSec: program?.startEpochSec,
            programEndEpochSec: program?.endEpochSec,
            nowSec: nowSec,
            dvrAvailable: dvrAvailable,
            isMutationRestricted: isMutationRestricted,
            replaysLocked: replaysLocked
        )
    }
}

enum AppleGuideTimelineSegment: Identifiable {
    case gap(id: String, width: CGFloat)
    case program(id: String, program: EpgProgramEntity, width: CGFloat)

    var id: String {
        switch self {
        case .gap(let id, _): return id
        case .program(let id, _, _): return id
        }
    }

    static let minimumTouchWidth: CGFloat = 44

    // Keep the true duration in the grid while also offering a full-size menu action.
    var compactProgram: EpgProgramEntity? {
        if case let .program(_, programme, width) = self, width < Self.minimumTouchWidth {
            return programme
        }
        return nil
    }

    var width: CGFloat {
        switch self {
        case .gap(_, let w): return w
        case .program(_, _, let w): return w
        }
    }
}

struct ApplePreviewDwellKey: Equatable {
    let targetChannelId: String?
    let autoPreviewEnabled: Bool
    let previewEnabled: Bool
    let singlePlayerOpen: Bool
    let castBusy: Bool
}

struct IndexedGuideRows: RandomAccessCollection {
    let channels: [ChannelEntity]
    var startIndex: Int { channels.startIndex }
    var endIndex: Int { channels.endIndex }
    subscript(index: Int) -> (index: Int, channel: ChannelEntity) { (index, channels[index]) }
}

struct GroupingPeerRequest: Equatable {
    let id: String
    let query: String
    let revision: Int64
    let grouping: ChannelGrouping
    let profileId: String

    init(_ primary: ChannelEntity, _ query: String, _ state: MainUiState) {
        id = primary.channelId
        self.query = query
        revision = state.catalogRevision
        grouping = state.channelGrouping
        profileId = state.activeProfile.id
    }

    static func results(_ primary: ChannelEntity, _ query: String, _ state: MainUiState) async
        -> [(peer: ChannelEntity, choice: AppleChannelGroupingChoice)] {
        guard let peers = try? await ApplePlaybackState.shared.groupingPeers(state: state, primary: primary, query: query),
              !Task.isCancelled else { return [] }
        return peers.map { peer in
            let split = !primary.canonicalKey.isEmpty && primary.canonicalKey == peer.canonicalKey
            let choice: AppleChannelGroupingChoice = split
                ? .split(primaryId: primary.channelId, peerId: peer.channelId)
                : .merge(primaryId: primary.channelId, peerId: peer.channelId)
            return (peer, choice)
        }
    }
}
