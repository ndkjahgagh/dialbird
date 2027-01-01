import XCTest
import DialbirdCore
@testable import Dialbird

final class AppleAuditRemediationTests: XCTestCase {

    @MainActor
    func testGuideFocusCancelsPendingAndPlayingPreviewsOnlyWhenChangingChannels() {
        XCTAssertTrue(LiveGuideView.shouldStopPreview(active: nil, requested: "A", focus: "B"))
        XCTAssertTrue(LiveGuideView.shouldStopPreview(active: "A", requested: nil, focus: "B"))
        XCTAssertFalse(LiveGuideView.shouldStopPreview(active: nil, requested: "A", focus: "A"))
        XCTAssertFalse(LiveGuideView.shouldStopPreview(active: "A", requested: "A", focus: "A"))
    }

    func testGuidePinsOnlyAtLeadingEdgeAndLeavesRoomForAiringActions() {
        func offset(_ origin: CGFloat, rtl: Bool = false, width: CGFloat = 320) -> CGFloat {
            GuideTimelineGeometry.channelPinOffset(
                viewport: CGRect(x: origin, y: 0, width: width, height: 64),
                columnWidth: 132, rightToLeft: rtl
            )
        }
        XCTAssertEqual(offset(-14), 0)
        XCTAssertEqual(offset(80), 80)
        XCTAssertEqual(offset(-174, rtl: true), 0)
        XCTAssertEqual(offset(-268, rtl: true), -80)
        XCTAssertEqual(offset(80, width: 150), 0)
    }

    func testDarkOverlayThemeAlwaysUsesDarkTokens() {
        let light = DialbirdTheme.resolve(
            mode: .light,
            systemScheme: .light,
            lightStartMin: 420,
            darkStartMin: 1200,
            isTv: false
        )
        XCTAssertFalse(light.isDark)

        let darkOverlay = light.darkOverlayTheme
        let darkTokens = DialbirdPaletteTokens.shared.CinemaGlassDark
        XCTAssertTrue(darkOverlay.isDark)
        XCTAssertEqual(darkOverlay.tokens.accent, darkTokens.accent)
        XCTAssertEqual(darkOverlay.tokens.accentText, darkTokens.accentText)
        XCTAssertEqual(darkOverlay.tokens.liveGreen, darkTokens.liveGreen)
        XCTAssertEqual(darkOverlay.tokens.warning, darkTokens.warning)
        XCTAssertEqual(darkOverlay.tokens.onAccent, darkTokens.onAccent)
        XCTAssertEqual(darkOverlay.tokens.overlayCard, darkTokens.overlayCard)
        XCTAssertEqual(darkOverlay.tokens.overlayText, darkTokens.overlayText)
        XCTAssertEqual(darkOverlay.tokens.overlayTextMuted, darkTokens.overlayTextMuted)
    }

    @MainActor
    func testGuideTimelineHeaderAndRowGeometryZeroDrift() {
        let geometry = GuideTimelineGeometry(
            channelColumnWidth: 210,
            columnGap: 4,
            slotSeconds: 1800,
            slotCount: 6,
            slotWidth: 170
        )
        let windowStart: Int64 = 1_700_000_400
        let windowEnd = windowStart + geometry.windowDurationSeconds

        // Slot 0..6 header X must match row time-to-X with 0.0pt drift.
        for slotIdx in 0...6 {
            let slotEpoch = windowStart + Int64(slotIdx) * geometry.slotSeconds
            XCTAssertEqual(
                geometry.slotHeaderX(slotIndex: slotIdx),
                geometry.x(for: slotEpoch, windowStart: windowStart),
                accuracy: 0.0,
                "Header slot \(slotIdx) must align exactly with row slot X"
            )
        }

        // Narrow 2-minute show (120s -> 11.333pt) and tiny 5s gap must preserve exact total width without inflation.
        let shortProg = makeProgram(id: 1, start: windowStart + 5, end: windowStart + 125, title: "Update")
        let overlappingProg = makeProgram(id: 2, start: windowStart + 100, end: windowStart + 1800, title: "News")
        let lateProg = makeProgram(id: 3, start: windowStart + 3600, end: windowEnd, title: "Match")

        let row = [lateProg, overlappingProg, shortProg]
        XCTAssertEqual(LiveGuideView.currentGridProgram(in: row, at: windowStart + 115)?.id, 1)
        XCTAssertEqual(LiveGuideView.currentGridProgram(in: row, at: windowStart + 125)?.id, 2)
        XCTAssertNil(LiveGuideView.currentGridProgram(in: row, at: windowStart + 1800))

        let segments = LiveGuideView.buildTimelineSegments(
            programs: [lateProg, shortProg, overlappingProg],
            windowStart: windowStart,
            windowEnd: windowEnd,
            geometry: geometry
        )

        let totalWidth = segments.reduce(CGFloat(0)) { $0 + $1.width }
        XCTAssertEqual(totalWidth, geometry.totalGridWidth, accuracy: 0.0001)

        let shortSeg = segments.first {
            if case .program(_, let p, _) = $0 { return p.id == 1 }
            return false
        }
        XCTAssertNotNil(shortSeg)
        XCTAssertEqual(
            shortSeg?.width ?? 0,
            CGFloat(120) / CGFloat(1800) * 170,
            accuracy: 0.0001,
            "Short programme width must not be visually inflated across adjacent slots"
        )
    }

    func testGuidePagingCoversBothDirectionsBetweenAnchorChanges() {
        let page = AppleGuideWindowLoad.pageSize
        for anchor in 0..<251 {
            let load = AppleGuideWindowLoad(key: "now", listRevision: 1, anchorChunk: anchor / page, replay: nil)
            let rows = load.rowRange(count: 251)
            XCTAssertTrue(rows.contains(max(0, anchor - page)))
            XCTAssertTrue(rows.contains(min(250, anchor + page)))
            XCTAssertLessThanOrEqual(rows.count, 96)
        }
    }

    @MainActor
    func testNarrowGuideActionsPreserveRealProgrammeWidthsAndExcludeGaps() {
        let air = makeProgram(id: 1, start: 1_000, end: 1_120, title: "News")
        let short = AppleGuideTimelineSegment.program(id: "short", program: air, width: 9)
        XCTAssertEqual(short.compactProgram?.id, air.id)
        XCTAssertEqual(short.width, 9)
        XCTAssertNil(AppleGuideTimelineSegment.program(id: "normal", program: air, width: 44).compactProgram)
        XCTAssertNil(AppleGuideTimelineSegment.gap(id: "gap", width: 9).compactProgram)
    }

    @MainActor
    func testChannelOnlyReturnFindsTheListRowWithoutComputingASentinelTimestamp() {
        let channel = makeChannel(hasCatchup: false, catchupDays: 0)
        let request = AppleGuideReplayReturn(
            profileId: "a", sequence: 4,
            target: AppleGuideProgramFocusKey(channelId: channel.channelId, programStartEpochSec: AppleGuideProgramFocusKey.emptyRow)
        )
        XCTAssertFalse(request.hasProgram)
        XCTAssertEqual(request.offsetSteps(nowSec: 1_700_000_400, geometry: GuideTimelineGeometry()), 0)
        XCTAssertEqual(request.destination(rows: [channel], filterReady: true, catalogReady: true), .row(0))
        XCTAssertEqual(request.destination(rows: [], filterReady: true, catalogReady: true), .unavailable)
    }

    @MainActor
    func testReplayRemountWaitsForFiltersAndLocatesTheAiringOutsideTheFirstChunk() throws {
        let channel = makeChannel(hasCatchup: true, catchupDays: 7)
        let preceding = (0..<128).map { makeChannel(hasCatchup: true, catchupDays: 7, channelId: "other-\($0)") }
        let now: Int64 = 1_700_000_400
        let start = now - 27_321
        let key = AppleGuideProgramFocusKey(channelId: channel.channelId, programStartEpochSec: start)
        let replay = AppleGuideReplayReturn(profileId: "a", sequence: 41, target: key)
        let rows = preceding + [channel]
        XCTAssertEqual(replay.destination(rows: rows, filterReady: false, catalogReady: true), .waiting)
        XCTAssertEqual(replay.destination(rows: [], filterReady: true, catalogReady: false), .waiting)
        XCTAssertEqual(replay.destination(rows: rows, filterReady: true, catalogReady: true), .row(128))
        XCTAssertEqual(replay.destination(rows: [channel], filterReady: true, catalogReady: true), .row(0))
        XCTAssertEqual(replay.destination(rows: preceding, filterReady: true, catalogReady: true), .unavailable)
        let current = AppleGuideWindowLoad(key: "past", listRevision: 8, anchorChunk: 4, replay: replay)
        XCTAssertTrue(current.rowRange(count: rows.count).contains(100))
        XCTAssertTrue(current.rowRange(count: rows.count).contains(128))
        let oldRows = AppleGuideWindowLoad(key: "past", listRevision: 7, anchorChunk: 4, replay: replay)
        let oldWindow = AppleGuideWindowLoad(key: "now", listRevision: 8, anchorChunk: 4, replay: replay)
        XCTAssertFalse(current.canRestore(channelId: channel.channelId, completed: nil))
        XCTAssertFalse(current.canRestore(channelId: channel.channelId, completed: oldRows))
        XCTAssertFalse(current.canRestore(channelId: channel.channelId, completed: oldWindow))
        XCTAssertFalse(current.canRestore(channelId: "other-0", completed: current))
        XCTAssertTrue(current.canRestore(channelId: channel.channelId, completed: current))
        let geometry = GuideTimelineGeometry()
        let offset = replay.offsetSteps(nowSec: now, geometry: geometry)
        XCTAssertEqual(offset, -15)
        let windowStart = geometry.windowStart(nowSec: now, offsetSteps: offset)
        let airing = makeProgram(id: 25, start: start, end: start + 1800, title: "Earlier news")
        let visible = LiveGuideView.visibleProgram(
            startSec: key.programStartEpochSec, programs: [airing], windowStart: windowStart, geometry: geometry
        )
        XCTAssertEqual(try XCTUnwrap(visible).id, airing.id)
        XCTAssertNotEqual(replay, AppleGuideReplayReturn(profileId: "b", sequence: 41, target: key))
        XCTAssertNotEqual(replay, AppleGuideReplayReturn(profileId: "a", sequence: 42, target: key))
        XCTAssertEqual(replay.offsetSteps(nowSec: now + 8 * 86_400, geometry: geometry), -336)
    }

    @MainActor
    func testRestoreRequiresAVisibleAiringInTheCurrentWindow() {
        let geometry = GuideTimelineGeometry()
        let start = geometry.windowStart(nowSec: 20_000, offsetSteps: -4)
        XCTAssertEqual(start, 12_600)
        let early = makeProgram(id: 1, start: start - 120, end: start + 60, title: "Headlines")
        let hidden = makeProgram(id: 2, start: start + 10, end: start + 20, title: "Overlapped")
        let next = makeProgram(id: 3, start: start + 60, end: start + 120, title: "Update")
        func visible(_ program: EpgProgramEntity, at windowStart: Int64) -> EpgProgramEntity? {
            LiveGuideView.visibleProgram(
                startSec: program.startEpochSec, programs: [next, early, hidden],
                windowStart: windowStart, geometry: geometry
            )
        }
        XCTAssertEqual(visible(early, at: start)?.id, 1)
        XCTAssertNil(visible(hidden, at: start))
        XCTAssertEqual(visible(next, at: start)?.id, 3)
        XCTAssertNil(visible(next, at: start + geometry.slotSeconds))
        XCTAssertNil(LiveGuideView.visibleProgram(
            startSec: next.startEpochSec, programs: [early], windowStart: start, geometry: geometry
        ))
    }

    func testVerticalGuideMovesKeepTheTimeColumn() {
        let geometry = GuideTimelineGeometry()
        let start = geometry.windowStart(nowSec: 1_700_000_000, offsetSteps: 0)
        func key(_ channel: String, _ offset: Int64) -> AppleGuideProgramFocusKey {
            AppleGuideProgramFocusKey(channelId: channel, programStartEpochSec: start + offset)
        }
        func move(
            _ to: AppleGuideProgramFocusKey, from: AppleGuideProgramFocusKey?, anchor: Int64?,
            row: [EpgProgramEntity], windowStart: Int64? = nil
        ) -> (anchorSec: Int64?, redirect: AppleGuideProgramFocusKey?) {
            LiveGuideView.anchoredFocus(
                to, previous: from, anchorSec: anchor.map { start + $0 }, programs: row,
                windowStart: windowStart ?? start, geometry: geometry
            )
        }
        let long = [makeProgram(id: 1, start: start - 3_600, end: start + 10_800, title: "Film")]
        let short = (Int64(0)..<6).map { makeProgram(id: 10 + $0, start: start + $0 * 1_800, end: start + ($0 + 1) * 1_800, title: "Short") }

        // Entering or moving sideways anchors to the middle of the part on screen.
        XCTAssertEqual(move(key("long", -3_600), from: nil, anchor: nil, row: long).anchorSec, start + 5_400)
        let sideways = move(key("short", 1_800), from: key("short", 0), anchor: 900, row: short)
        XCTAssertEqual(sideways.anchorSec, start + 2_700)
        XCTAssertNil(sideways.redirect)

        // Through a long programme and out again returns to the same column, and the redirect itself settles.
        let onLong = move(key("long", -3_600), from: key("short", 1_800), anchor: 2_700, row: long)
        XCTAssertEqual(onLong.anchorSec, start + 2_700)
        XCTAssertNil(onLong.redirect)
        let offLong = move(key("short", 5_400), from: key("long", -3_600), anchor: 2_700, row: short)
        XCTAssertEqual(offLong.redirect, key("short", 1_800))
        let settled = move(key("short", 1_800), from: key("short", 5_400), anchor: 2_700, row: short)
        XCTAssertEqual(settled.anchorSec, start + 2_700)
        XCTAssertNil(settled.redirect)

        // A gap or an unloaded row accepts where focus landed without losing the anchor.
        let gap = move(key("gap", 3_600), from: key("short", 1_800), anchor: 2_700, row: [short[2]])
        XCTAssertEqual(gap.anchorSec, start + 2_700)
        XCTAssertNil(gap.redirect)
        XCTAssertEqual(move(key("none", 0), from: key("short", 0), anchor: 2_700, row: []).anchorSec, start + 2_700)
        let afterEmptyRow = AppleGuideProgramFocusKey(channelId: "none", programStartEpochSec: AppleGuideProgramFocusKey.emptyRow)
        XCTAssertEqual(move(key("short", 0), from: afterEmptyRow, anchor: 2_700, row: short).redirect, key("short", 1_800))

        // An overlapped airing has no button, so its time belongs to the one drawn over it.
        let overlapped = [
            makeProgram(id: 20, start: start, end: start + 3_600, title: "Match"),
            makeProgram(id: 21, start: start + 1_800, end: start + 3_600, title: "Hidden"),
            makeProgram(id: 22, start: start + 3_600, end: start + 7_200, title: "News"),
        ]
        XCTAssertEqual(move(key("over", 3_600), from: key("short", 1_800), anchor: 2_700, row: overlapped).redirect, key("over", 0))

        // The Now window can roll past the anchor.
        XCTAssertEqual(
            move(key("short", 5_400), from: key("long", -3_600), anchor: 900, row: short, windowStart: start + 1_800).redirect,
            key("short", 1_800)
        )
    }

    func testSearchPlaybackSwitchesAtTheAiringEnd() {
        func state(now: Int64, locked: Bool = false) -> AppleGuideProgramActionEligibility {
            AppleGuideProgramActionEligibility.evaluate(
                channelHasCatchup: true, isCatchupAvailableForProgram: true,
                programStartEpochSec: 100, programEndEpochSec: 200, nowSec: now,
                dvrAvailable: false, isMutationRestricted: false, replaysLocked: locked
            )
        }
        XCTAssertTrue(state(now: 199).isLive)
        XCTAssertFalse(state(now: 199).canPlayCatchup)
        XCTAssertFalse(state(now: 200).isLive)
        XCTAssertTrue(state(now: 200).canPlayCatchup)
        XCTAssertFalse(state(now: 200, locked: true).canPlayCatchup)
    }

    func testGuideProgramActionEligibility() {
        let nowSec: Int64 = 1_700_000_000

        let live = AppleGuideProgramActionEligibility.evaluate(
            channelHasCatchup: true,
            isCatchupAvailableForProgram: false,
            programStartEpochSec: nowSec - 600,
            programEndEpochSec: nowSec + 1200,
            nowSec: nowSec,
            dvrAvailable: true,
            isMutationRestricted: false,
            replaysLocked: false
        )
        XCTAssertTrue(live.isLive)
        XCTAssertFalse(live.isFuture)
        XCTAssertTrue(live.canRecord)
        XCTAssertFalse(live.canSetReminder)
        XCTAssertFalse(live.canPlayCatchup)
        XCTAssertEqual(live.primaryAction, .watchLive)

        let liveRestricted = AppleGuideProgramActionEligibility.evaluate(
            channelHasCatchup: true,
            isCatchupAvailableForProgram: false,
            programStartEpochSec: nowSec - 600,
            programEndEpochSec: nowSec + 1200,
            nowSec: nowSec,
            dvrAvailable: true,
            isMutationRestricted: true,
            replaysLocked: false
        )
        XCTAssertFalse(liveRestricted.canRecord)

        let future = AppleGuideProgramActionEligibility.evaluate(
            channelHasCatchup: true,
            isCatchupAvailableForProgram: false,
            programStartEpochSec: nowSec + 1800,
            programEndEpochSec: nowSec + 3600,
            nowSec: nowSec,
            dvrAvailable: true,
            isMutationRestricted: false,
            replaysLocked: false
        )
        XCTAssertTrue(future.isFuture)
        XCTAssertTrue(future.canRecord)
        XCTAssertTrue(future.canSetReminder)
        XCTAssertFalse(future.canPlayCatchup)
        XCTAssertEqual(future.primaryAction, .scheduleRecording)

        let futureRestricted = AppleGuideProgramActionEligibility.evaluate(
            channelHasCatchup: true,
            isCatchupAvailableForProgram: false,
            programStartEpochSec: nowSec + 1800,
            programEndEpochSec: nowSec + 3600,
            nowSec: nowSec,
            dvrAvailable: true,
            isMutationRestricted: true,
            replaysLocked: false
        )
        XCTAssertFalse(futureRestricted.canSetReminder, "Restricted profiles cannot change reminders")

        let futureNoDvr = AppleGuideProgramActionEligibility.evaluate(
            channelHasCatchup: false,
            isCatchupAvailableForProgram: false,
            programStartEpochSec: nowSec + 1800,
            programEndEpochSec: nowSec + 3600,
            nowSec: nowSec,
            dvrAvailable: false,
            isMutationRestricted: false,
            replaysLocked: false
        )
        XCTAssertFalse(futureNoDvr.canRecord)
        XCTAssertEqual(futureNoDvr.primaryAction, .watchLive)

        let pastCatchup = AppleGuideProgramActionEligibility.evaluate(
            channelHasCatchup: true,
            isCatchupAvailableForProgram: true,
            programStartEpochSec: nowSec - 7200,
            programEndEpochSec: nowSec - 3600,
            nowSec: nowSec,
            dvrAvailable: true,
            isMutationRestricted: false,
            replaysLocked: false
        )
        XCTAssertFalse(pastCatchup.canRecord, "Ended programmes must not offer Record")
        XCTAssertFalse(pastCatchup.canSetReminder)
        XCTAssertTrue(pastCatchup.canPlayCatchup)
        XCTAssertEqual(pastCatchup.primaryAction, .playCatchup)

        let pastExpired = AppleGuideProgramActionEligibility.evaluate(
            channelHasCatchup: true,
            isCatchupAvailableForProgram: false,
            programStartEpochSec: nowSec - 900_000,
            programEndEpochSec: nowSec - 896_400,
            nowSec: nowSec,
            dvrAvailable: true,
            isMutationRestricted: false,
            replaysLocked: false
        )
        XCTAssertFalse(pastExpired.canPlayCatchup)
        XCTAssertEqual(pastExpired.primaryAction, .watchLive)

        let pastLocked = AppleGuideProgramActionEligibility.evaluate(
            channelHasCatchup: true,
            isCatchupAvailableForProgram: true,
            programStartEpochSec: nowSec - 7200,
            programEndEpochSec: nowSec - 3600,
            nowSec: nowSec,
            dvrAvailable: true,
            isMutationRestricted: false,
            replaysLocked: true
        )
        XCTAssertTrue(pastLocked.isPastCatchupEligible)
        XCTAssertFalse(pastLocked.canPlayCatchup)
        XCTAssertEqual(pastLocked.primaryAction, .watchLive)

        // End-to-end check with Kotlin StreamUrlResolver.isCatchupAvailable
        let catchupChannel = makeChannel(hasCatchup: true, catchupDays: 3)
        let eligibleProg = makeProgram(id: 10, start: nowSec - 7200, end: nowSec - 3600, title: "Replay OK")
        let expiredProg = makeProgram(id: 11, start: nowSec - 5 * 86_400, end: nowSec - 5 * 86_400 + 3600, title: "Too Old")

        let evaluatedOk = AppleGuideProgramActionEligibility.evaluate(
            channel: catchupChannel,
            program: eligibleProg,
            nowSec: nowSec,
            dvrAvailable: true,
            isMutationRestricted: false,
            replaysLocked: false
        )
        XCTAssertTrue(evaluatedOk.canPlayCatchup)
        XCTAssertEqual(evaluatedOk.primaryAction, .playCatchup)
        XCTAssertFalse(evaluatedOk.canRecord)

        let evaluatedExpired = AppleGuideProgramActionEligibility.evaluate(
            channel: catchupChannel,
            program: expiredProg,
            nowSec: nowSec,
            dvrAvailable: true,
            isMutationRestricted: false,
            replaysLocked: false
        )
        XCTAssertFalse(evaluatedExpired.canPlayCatchup)
        XCTAssertEqual(evaluatedExpired.primaryAction, .watchLive)
    }

    @MainActor
    func testCompactNavPreservesRailOrderAcrossModulesAndWidths() {
        for mask in 0..<256 {
            func has(_ bit: Int) -> Bool { mask & (1 << bit) != 0 }
            let mods = EnabledAppModules(
                iptvLive: has(0), sportsHub: has(1), dvrRecordings: has(2), iptvVod: has(3),
                plex: has(4), jellyfin: has(5), pinPlexRail: has(6), localMedia: has(7)
            )
            for supportsGrid in [true, false] {
                let rail = AppleNavPolicy.visibleSections(
                    modules: mods, showOnDemandTab: true, isMultiViewSupported: supportsGrid
                ).filter { $0.section != .favorites && $0.section != .allChannels }
                for slots in 3...5 {
                    let layout = AppleNavPolicy.compactNavLayout(
                        modules: mods, showOnDemandTab: true, isMultiViewSupported: supportsGrid, availableSlots: slots
                    )
                    XCTAssertEqual(layout.primaryTabs + layout.overflowItems, rail)
                    XCTAssertTrue(rail.last?.section == .settings)
                }
            }
        }
        let buckets = (0..<4_000).map { "Group " + String($0) }
        XCTAssertEqual(ProfilePickerSheet.orderedGroups(
            buckets: buckets, custom: ["Group 2", "Custom"], selected: ["B", "A", "Custom"]
        ), buckets + ["Custom", "A", "B"])
    }

    func testCompactNavPolicyCapsVisibleTabsAtFive() {
        let allEnabled = EnabledAppModules(
            iptvLive: true,
            sportsHub: true,
            dvrRecordings: true,
            iptvVod: true,
            plex: true,
            jellyfin: true,
            pinPlexRail: true,
            localMedia: false
        )
        let fullLayout = AppleNavPolicy.compactNavLayout(
            modules: allEnabled,
            showOnDemandTab: true,
            isMultiViewSupported: true
        )
        let narrow = AppleNavPolicy.compactNavLayout(
            modules: allEnabled, showOnDemandTab: true, availableSlots: 3
        )
        XCTAssertEqual(narrow.primaryTabs.count, 2)
        XCTAssertEqual(narrow.primaryTabs + narrow.overflowItems, fullLayout.primaryTabs + fullLayout.overflowItems)
        XCTAssertEqual(fullLayout.primaryTabs.count, 4)
        XCTAssertTrue(fullLayout.showMoreButton)
        XCTAssertTrue(fullLayout.overflowItems.contains { $0.section == .settings })
        XCTAssertTrue(fullLayout.overflowItems.contains { $0.section == .recordings })
        XCTAssertTrue(fullLayout.overflowItems.contains { $0.section == .vodLibrary })

        let allSections = fullLayout.primaryTabs.map(\.section) + fullLayout.overflowItems.map(\.section)
        XCTAssertEqual(allSections.count, Set(allSections).count, "Compact tabs and More overflow must not duplicate destinations")

        let plexOnly = EnabledAppModules(
            iptvLive: false,
            sportsHub: false,
            dvrRecordings: false,
            iptvVod: false,
            plex: true,
            jellyfin: false,
            pinPlexRail: false,
            localMedia: false
        )
        let smallLayout = AppleNavPolicy.compactNavLayout(
            modules: plexOnly,
            showOnDemandTab: true,
            isMultiViewSupported: false
        )
        XCTAssertFalse(smallLayout.showMoreButton)
        XCTAssertTrue(smallLayout.overflowItems.isEmpty)
        XCTAssertEqual(smallLayout.primaryTabs.map(\.section), [.home, .vodLibrary, .settings])
    }

    func testScheduledThemeTimezoneWraparoundEqualTimesAndBoundary() throws {
        let london = try XCTUnwrap(TimeZone(identifier: "Europe/London"))
        let losAngeles = try XCTUnwrap(TimeZone(identifier: "America/Los_Angeles"))
        var utcCal = Calendar(identifier: .gregorian)
        utcCal.timeZone = try XCTUnwrap(TimeZone(identifier: "UTC"))

        // 2026-06-15 12:00 UTC -> 13:00 BST (London daytime) and 05:00 PDT (LA nighttime)
        let sampleInstant = try XCTUnwrap(
            utcCal.date(from: DateComponents(year: 2026, month: 6, day: 15, hour: 12, minute: 0))
        )
        XCTAssertFalse(
            DialbirdTheme.resolveIsDark(
                mode: .scheduled,
                systemScheme: .dark,
                lightStartMin: 7 * 60,
                darkStartMin: 20 * 60,
                now: sampleInstant,
                timeZone: london
            )
        )
        XCTAssertTrue(
            DialbirdTheme.resolveIsDark(
                mode: .scheduled,
                systemScheme: .light,
                lightStartMin: 7 * 60,
                darkStartMin: 20 * 60,
                now: sampleInstant,
                timeZone: losAngeles
            )
        )

        // Overnight wraparound schedule: Light 22:00 -> 06:00, Dark 06:00 -> 22:00
        let utc = try XCTUnwrap(TimeZone(identifier: "UTC"))
        let at2300 = try XCTUnwrap(utcCal.date(from: DateComponents(year: 2026, month: 6, day: 15, hour: 23, minute: 0)))
        let at0200 = try XCTUnwrap(utcCal.date(from: DateComponents(year: 2026, month: 6, day: 16, hour: 2, minute: 0)))
        let at1200 = try XCTUnwrap(utcCal.date(from: DateComponents(year: 2026, month: 6, day: 15, hour: 12, minute: 0)))
        XCTAssertFalse(DialbirdTheme.resolveIsDark(mode: .scheduled, systemScheme: .dark, lightStartMin: 22 * 60, darkStartMin: 6 * 60, now: at2300, timeZone: utc))
        XCTAssertFalse(DialbirdTheme.resolveIsDark(mode: .scheduled, systemScheme: .dark, lightStartMin: 22 * 60, darkStartMin: 6 * 60, now: at0200, timeZone: utc))
        XCTAssertTrue(DialbirdTheme.resolveIsDark(mode: .scheduled, systemScheme: .light, lightStartMin: 22 * 60, darkStartMin: 6 * 60, now: at1200, timeZone: utc))

        // Equal start/end times resolve to Dark and have no next boundary transition.
        XCTAssertTrue(
            DialbirdTheme.resolveIsDark(
                mode: .scheduled,
                systemScheme: .light,
                lightStartMin: 420,
                darkStartMin: 420,
                now: at1200,
                timeZone: utc
            )
        )
        XCTAssertNil(
            DialbirdTheme.nextScheduleBoundaryDate(
                after: at1200,
                timeZone: utc,
                lightStartMin: 420,
                darkStartMin: 420
            )
        )

        // Stepping onto the opposite boundary skips cleanly in both directions and across midnight.
        XCTAssertEqual(DialbirdTheme.adjustedScheduleMinute(candidate: 450, delta: 30, otherBoundary: 450), 480)
        XCTAssertEqual(DialbirdTheme.adjustedScheduleMinute(candidate: 390, delta: -30, otherBoundary: 390), 360)
        XCTAssertEqual(DialbirdTheme.adjustedScheduleMinute(candidate: 1440, delta: 30, otherBoundary: 0), 30)

        // Next boundary after 12:00 UTC with 07:00/20:00 schedule must be 20:00 UTC same day.
        let nextBoundary = try XCTUnwrap(
            DialbirdTheme.nextScheduleBoundaryDate(
                after: at1200,
                timeZone: utc,
                lightStartMin: 7 * 60,
                darkStartMin: 20 * 60
            )
        )
        let expected2000 = try XCTUnwrap(utcCal.date(from: DateComponents(year: 2026, month: 6, day: 15, hour: 20, minute: 0)))
        XCTAssertEqual(nextBoundary.timeIntervalSince1970, expected2000.timeIntervalSince1970, accuracy: 0.001)
    }

    func testScheduledThemeAcrossModeEntryAndClockChanges() throws {
        let zone = try XCTUnwrap(TimeZone(identifier: "America/New_York"))
        let formatter = ISO8601DateFormatter()
        func date(_ value: String) throws -> Date { try XCTUnwrap(formatter.date(from: value)) }
        func dark(_ now: Date, light: Int32) -> Bool {
            DialbirdTheme.resolveIsDark(
                mode: .scheduled, systemScheme: .dark, lightStartMin: light, darkStartMin: 1200,
                now: now, timeZone: zone
            )
        }
        func next(_ now: Date, light: Int32) -> Date? {
            DialbirdTheme.nextScheduleBoundaryDate(after: now, timeZone: zone, lightStartMin: light, darkStartMin: 1200)
        }
        // Switching to Scheduled at 08:00 must use the current instant even if the view appeared at 06:55.
        XCTAssertTrue(dark(try date("2026-06-01T10:55:00Z"), light: 420))
        XCTAssertFalse(dark(try date("2026-06-01T12:00:00Z"), light: 420))

        // A missing 02:30 is already past at 03:00.
        let spring = try date("2026-03-08T07:00:00Z")
        XCTAssertTrue(dark(spring.addingTimeInterval(-1), light: 150))
        XCTAssertEqual(next(spring.addingTimeInterval(-1), light: 150), spring)
        XCTAssertFalse(dark(spring, light: 150))

        // Light at 01:30 EDT, back to Dark at 01:00 EST, Light again at 01:30 EST.
        let first = try date("2026-11-01T05:30:00Z")
        let rewind = try date("2026-11-01T06:00:00Z")
        let second = try date("2026-11-01T06:30:00Z")
        XCTAssertEqual(next(first.addingTimeInterval(-1), light: 90), first)
        XCTAssertFalse(dark(first, light: 90))
        XCTAssertEqual(next(first, light: 90), rewind)
        XCTAssertTrue(dark(rewind, light: 90))
        XCTAssertEqual(next(rewind, light: 90), second)
        XCTAssertFalse(dark(second, light: 90))
    }

    private func makeChannel(hasCatchup: Bool, catchupDays: Int32, channelId: String = "ch_test") -> ChannelEntity {
        ChannelEntity(
            channelId: channelId, sourceId: "src", streamRef: "ref", tvgId: "ch", tvgIdLower: "ch",
            tvgName: "Channel", title: "Channel", rawGroup: "General", bucket: "General", visibility: "visible",
            channelNumber: nil, logoUrl: "", callSign: "", network: "", canonicalKey: "", secondaryNetworkKey: "",
            fpsTier: 1, heightPx: 1080, hasCatchup: hasCatchup, catchupType: hasCatchup ? "default" : "",
            catchupDays: catchupDays, catchupSource: "", streamUserAgent: "", streamReferer: "", normBlob: "",
            paddedBlob: " ", sortOrder: 0, drmScheme: "", drmLicenseRef: "",
            tvgShiftMinutes: 0, catchupCorrectionMinutes: 0, streamHeadersRef: "", isAdult: false, catchupDisabled: false
        )
    }

    private func makeProgram(id: Int64, start: Int64, end: Int64, title: String) -> EpgProgramEntity {
        EpgProgramEntity(
            id: id, sourceId: "src", tvgIdLower: "ch", startEpochSec: start, endEpochSec: end,
            title: title, subtitle: "", description: "", category: "", isLive: false, isNew: false,
            iconUrl: "", normBlob: "", isSpecificMatchup: false, feedKey: 0, catchupId: "",
            contentRating: "", isPreviouslyShown: false, isPremiere: false, originalAirDate: "",
            isEndTimeInferred: false
        )
    }
}
