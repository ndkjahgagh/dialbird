package com.dialbird.app.ui.guide

import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.EpgProgramEntity
import com.dialbird.app.data.db.ReminderEntity
import com.dialbird.app.data.ingest.DispatcharrRecordingStatus
import com.dialbird.app.data.ingest.DispatcharrServerRecording
import com.dialbird.app.player.api.PlayerSlotState
import com.dialbird.app.player.api.SlotPlaybackStatus
import com.dialbird.app.recording.Recording
import com.dialbird.app.ui.SnapshotKey
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GuideRemediationPolicyTest {
    @Test
    fun automaticGuideTabFollowsResultsButExplicitTabSticks() {
        assertEquals(GuideSearchTab.PROGRAMS, guideResultTab(null, false, true, true))
        assertEquals(GuideSearchTab.CHANNELS, guideResultTab(null, false, false, false))
        assertEquals(GuideSearchTab.PROGRAMS, guideResultTab(null, true, false, false))
        assertEquals(GuideSearchTab.CHANNELS, guideResultTab(GuideSearchTab.CHANNELS, false, true, true))
        assertEquals(GuideSearchTab.LIBRARY, guideResultTab(GuideSearchTab.LIBRARY, false, false, false))
    }

    @Test
    fun snapshotKeysDoNotWalkCatalogEntries() {
        fun large() = object : AbstractList<Int>() {
            override val size = 50_000
            override fun get(index: Int): Int = error("Equality visited row " + index)
        }
        val first = large()
        assertEquals(SnapshotKey(first), SnapshotKey(first))
        assertNotEquals(SnapshotKey(first), SnapshotKey(large()))
        assertEquals(SnapshotKey(first).hashCode(), SnapshotKey(first).hashCode())
    }

    private val nowSec = 10_000L

    private fun channel(
        id: String = "ch-1",
        sourceId: String = "src-1",
        hasCatchup: Boolean = true,
        catchupDays: Int = 3,
    ) = ChannelEntity(
        channelId = id,
        sourceId = sourceId,
        streamRef = "https://example.invalid/live/$id.ts",
        tvgIdLower = id,
        title = "Channel $id",
        hasCatchup = hasCatchup,
        catchupDays = catchupDays,
    )

    private fun program(
        title: String,
        startSec: Long,
        endSec: Long,
        sourceId: String = "src-1",
    ) = EpgProgramEntity(
        sourceId = sourceId,
        tvgIdLower = "ch-1",
        startEpochSec = startSec,
        endEpochSec = endSec,
        title = title,
    )

    @Test
    fun renderedSearchOffsetsSkipHeadingsAndFailureCacheRetainsPending() {
        assertEquals(0, guideSearchRenderedIndex(0, 0))
        assertEquals(1, guideSearchRenderedIndex(0, 2))
        assertEquals(4, guideSearchRenderedIndex(2, 2))
        val cache = GuideWindowSliceCache(maxEntries = 2)
        cache.markPending(setOf("pending"), 10L, 20L, true)
        repeat(50) { cache.markFailed(setOf("failed-$it"), 10L, 20L, true) }
        assertTrue(cache.statusCountForTesting() <= 4)
        assertTrue(cache.loadStatusSlot("pending").value.isPendingFor(10L, 20L))
        assertFalse(cache.loadStatusSlot("failed-0").value.isFailedFor(10L, 20L))
    }

    @Test
    fun tinyProgramsAndClippedEdgesHaveListAccess() {
        val rows = listOf(program("Before", 0, 1200), program("Brief", 1200, 1220), program("After", 1220, 2400))
        assertEquals(rows, timelineListForSmallTargets(rows, 0, 2400, 624f))
        assertEquals(rows.take(1), timelineListForSmallTargets(rows, 1180, 1200, 624f))
        assertTrue(timelineListForSmallTargets(rows, 0, 1200, 624f).isEmpty())
    }

    @Test
    fun replayEligibilityHandlesDirectSyntheticExpiredAndLockedStates() {
        val ch = channel(hasCatchup = true, catchupDays = 2)
        val recentPast = program("Recent", nowSec - 3600L, nowSec - 1800L)
        val expiredPast = program("Old", nowSec - 5 * 86_400L, nowSec - 5 * 86_400L + 1800L)

        assertEquals(
            GuideProgramReplayEligibility.DIRECT,
            resolveGuideProgramReplayEligibility(ch, recentPast, nowSec, allowCatchup = true, isSyntheticCatchupEligible = false),
        )
        assertEquals(
            GuideProgramReplayEligibility.LOCKED,
            resolveGuideProgramReplayEligibility(ch, recentPast, nowSec, allowCatchup = false, isSyntheticCatchupEligible = false),
        )
        assertEquals(
            GuideProgramReplayEligibility.EXPIRED,
            resolveGuideProgramReplayEligibility(ch, expiredPast, nowSec, allowCatchup = true, isSyntheticCatchupEligible = false),
        )
        assertEquals(
            GuideProgramReplayEligibility.SYNTHETIC,
            resolveGuideProgramReplayEligibility(channel(hasCatchup = false), recentPast, nowSec, allowCatchup = true, isSyntheticCatchupEligible = true),
        )
        assertEquals(
            GuideProgramReplayEligibility.NONE,
            resolveGuideProgramReplayEligibility(channel(hasCatchup = false), recentPast, nowSec, allowCatchup = true, isSyntheticCatchupEligible = false),
        )
    }

    @Test
    fun liveActionPlanMakesWatchLivePrimaryAndStartOverSecondary() {
        val ch = channel(hasCatchup = true, catchupDays = 2)
        val live = program("Live Match", nowSec - 600L, nowSec + 3000L)
        val plan = resolveGuideProgramActionPlan(
            channel = ch,
            program = live,
            nowSec = nowSec,
            reminders = emptyList(),
            allowCatchup = true,
        )
        val watch = plan.actions.first { it.kind == GuideProgramActionKind.WATCH_LIVE }
        val startOver = plan.actions.first { it.kind == GuideProgramActionKind.START_OVER }
        assertTrue(watch.isPrimary)
        assertTrue(watch.isInitialFocus)
        assertFalse(startOver.isPrimary)
        assertTrue(startOver.isSecondary)
    }

    @Test
    fun futureActionPlanSurfacesExistingRecordingStatusWithoutDuplicateSchedulePrompt() {
        val ch = channel()
        val future = program("Evening Game", nowSec + 3600L, nowSec + 7200L)
        val scheduledRec = Recording(
            channelId = ch.channelId,
            sourceId = ch.sourceId,
            channelTitle = ch.title,
            groupKey = "",
            feedKey = "",
            title = future.title,
            startMs = future.startEpochSec * 1000L,
            endMs = future.endEpochSec * 1000L,
            status = Recording.SCHEDULED,
        )
        val plan = resolveGuideProgramActionPlan(
            channel = ch,
            program = future,
            nowSec = nowSec,
            reminders = listOf(ReminderEntity("r1", future.title, ch.title, ch.channelId, "", future.startEpochSec)),
            recordings = listOf(scheduledRec),
            canRecord = true,
            canManageReminders = true,
        )
        assertEquals(GuideProgramRecordingStatus.SCHEDULED, plan.recordingStatus)
        assertEquals(GuideProgramActionKind.VIEW_RECORDING_STATUS, plan.actions.first().kind)
        assertTrue(plan.initialFocusAction?.kind == GuideProgramActionKind.VIEW_RECORDING_STATUS)
        assertTrue(plan.actions.none { it.kind == GuideProgramActionKind.SCHEDULE_RECORDING })

        val preceding = scheduledRec.copy(startMs = scheduledRec.startMs - 120_000, endMs = scheduledRec.startMs)
        val nextPadded = scheduledRec.copy(prePaddingMinutes = 2)
        val short = future.copy(endEpochSec = future.startEpochSec + 120L)
        assertNull(findGuideRecording(ch, future, listOf(preceding), emptyList()))
        assertNull(findGuideRecording(ch, short, listOf(nextPadded), emptyList()))
        assertEquals(scheduledRec, plan.recordingMatch?.local)
        val serverRec = DispatcharrServerRecording(
            id = 42L,
            channelId = 7,
            channelName = ch.title,
            title = future.title,
            startEpochSec = future.startEpochSec,
            endEpochSec = future.endEpochSec,
            status = DispatcharrRecordingStatus.RECORDING,
            sourceId = ch.sourceId,
        )
        assertEquals(
            GuideProgramRecordingStatus.RECORDING,
            findGuideRecording(ch, future, emptyList(), listOf(serverRec))?.status ?: GuideProgramRecordingStatus.NONE,
        )
        assertEquals(
            GuideProgramRecordingStatus.NONE,
            findGuideRecording(channel(id = "ch-2"), future, emptyList(), listOf(serverRec))?.status ?: GuideProgramRecordingStatus.NONE,
        )
        assertEquals(
            GuideProgramRecordingStatus.NONE,
            findGuideRecording(
                ch.copy(streamRef = "https://example.invalid/live/u/p/8.ts"), future, emptyList(), listOf(serverRec),
            )?.status ?: GuideProgramRecordingStatus.NONE,
        )
        val padded = serverRec.copy(startEpochSec = future.startEpochSec - 300)
        val prior = program("News", future.startEpochSec - 240, future.startEpochSec)
        assertNull(findGuideRecording(ch, prior, emptyList(), listOf(padded)))
        assertNull(findGuideRecording(ch, prior.copy(title = future.title), emptyList(), listOf(padded)))
        assertEquals(padded, findGuideRecording(ch, future, emptyList(), listOf(padded))?.server)
        assertNull(findGuideRecording(ch, future, emptyList(), listOf(padded, serverRec)))
        for (minute in listOf(29L, 40L)) {
            val late = scheduledRec.copy(status = Recording.ACTIVE, startMs = scheduledRec.startMs + minute * 60_000L)
            assertEquals(late, findGuideRecording(ch, future, listOf(late), emptyList())?.local)
            assertNull(findGuideRecording(ch, prior.copy(title = future.title), listOf(late), emptyList()))
        }
        assertEquals(listOf("B", "A"), guideFavoriteOrder(listOf("B", "hidden", "A"), setOf("A", "B")))
        val duplicateName = serverRec.copy(id = 43L, channelId = 8)
        assertEquals(
            GuideProgramRecordingStatus.NONE,
            findGuideRecording(ch, future, emptyList(), listOf(serverRec, duplicateName))?.status ?: GuideProgramRecordingStatus.NONE,
        )
        val compact = ch.copy(
            streamRef = "",
            channelId = com.dialbird.app.data.mapping.SmartChannelMapper.makeDeterministicChannelId(ch.sourceId, "dsp:xc:7"),
            title = "Renamed by viewer",
        )
        assertEquals(
            GuideProgramRecordingStatus.RECORDING,
            findGuideRecording(compact, future, emptyList(), listOf(serverRec, duplicateName))?.status ?: GuideProgramRecordingStatus.NONE,
        )
    }

    @Test
    fun serverPaddingDoesNotTransferControlsToTheNextSameTitleAiring() {
        val ch = channel()
        val first = program("News", nowSec, nowSec + 1_800L)
        val second = program(first.title, first.endEpochSec, nowSec + 3_600L)
        val server = DispatcharrServerRecording(
            id = 9L, channelId = 7, channelName = ch.title, sourceId = ch.sourceId,
            title = first.title, startEpochSec = first.startEpochSec, endEpochSec = second.endEpochSec,
            status = DispatcharrRecordingStatus.SCHEDULED,
        )
        val third = program(first.title, second.endEpochSec, nowSec + 5_400L)
        for (status in listOf(DispatcharrRecordingStatus.SCHEDULED, DispatcharrRecordingStatus.RECORDING)) {
            for (pre in listOf(0L, 300L)) {
                for (post in listOf(1_800L, 3_600L)) {
                    val row = server.copy(
                        status = status, startEpochSec = first.startEpochSec - pre, endEpochSec = first.endEpochSec + post,
                    )
                    assertEquals(row, findGuideRecording(ch, first, emptyList(), listOf(row))?.server)
                    assertNull(findGuideRecording(ch, second, emptyList(), listOf(row)))
                    assertNull(findGuideRecording(ch, third, emptyList(), listOf(row)))
                }
            }
        }
        val short = first.copy(endEpochSec = nowSec + 300L)
        val next = second.copy(startEpochSec = nowSec + 300L, endEpochSec = nowSec + 600L)
        val ambiguous = server.copy(endEpochSec = next.endEpochSec)
        assertNull(findGuideRecording(ch, short, emptyList(), listOf(ambiguous)))
        assertNull(findGuideRecording(ch, next, emptyList(), listOf(ambiguous)))
    }

    @Test
    fun liveDispatcharrBookingClampedToNowStillOffersRecordingControls() {
        val ch = channel()
        val live = program("Evening game", nowSec - 2_400L, nowSec + 1_200L)
        val server = DispatcharrServerRecording(
            id = 9L, channelId = 7, channelName = ch.title, sourceId = ch.sourceId,
            title = live.title, startEpochSec = nowSec - 10, endEpochSec = live.endEpochSec,
            status = DispatcharrRecordingStatus.RECORDING,
        )
        for (row in listOf(server, server.copy(endEpochSec = live.endEpochSec + 1_800L))) {
            val plan = resolveGuideProgramActionPlan(ch, live, nowSec, emptyList(), dispatcharrRecordings = listOf(row))
            assertEquals(row, plan.recordingMatch?.server)
            assertTrue(plan.actions.none { it.kind == GuideProgramActionKind.RECORD_PROGRAM })
            assertNull(findGuideRecording(ch, live.copy(title = "Other"), emptyList(), listOf(row)))
        }
        assertNull(findGuideRecording(ch, live, emptyList(), listOf(server.copy(status = DispatcharrRecordingStatus.SCHEDULED))))
    }

    @Test
    fun emptyFutureAndPastWindowsNeverDisplayLiveBroadcast() {
        val ch = channel()
        val futureCells = buildTimelineCells(
            channel = ch,
            programs = emptyList(),
            windowStartSec = nowSec + 3600L,
            windowEndSec = nowSec + 10_800L,
            nowSec = nowSec,
            liveBroadcastFallback = "Live Broadcast",
            noScheduleLabel = "No Schedule Info",
            schedulePendingLabel = "Schedule Pending",
        )
        assertEquals(1, futureCells.size)
        assertFalse(futureCells.single().isLive)
        assertNotEquals("Live Broadcast", futureCells.single().title)
        assertEquals(GuideGapState.UNKNOWN, futureCells.single().gapState)

        val loadingCells = buildTimelineCells(
            channel = ch,
            programs = emptyList(),
            windowStartSec = nowSec - 7200L,
            windowEndSec = nowSec - 3600L,
            nowSec = nowSec,
            liveBroadcastFallback = "Live Broadcast",
            noScheduleLabel = "No Schedule Info",
            schedulePendingLabel = "Schedule Pending",
            isSliceLoading = true,
            loadingLabel = "Loading…",
        )
        assertEquals(GuideGapState.LOADING, loadingCells.single().gapState)
        assertEquals("Loading…", loadingCells.single().title)

        val errorCells = buildTimelineCells(
            channel = ch,
            programs = emptyList(),
            windowStartSec = nowSec - 7200L,
            windowEndSec = nowSec - 3600L,
            nowSec = nowSec,
            liveBroadcastFallback = "Live Broadcast",
            noScheduleLabel = "No Schedule Info",
            schedulePendingLabel = "Schedule Pending",
            isSliceUnavailable = true,
            unavailableLabel = "Schedule unavailable",
        )
        assertEquals(GuideGapState.UNAVAILABLE, errorCells.single().gapState)
        assertEquals("Schedule unavailable", errorCells.single().title)
    }

    @Test
    fun shortAdjacentProgramsGroupWithoutDriftingProportionalGeometry() {
        val ch = channel()
        val start = nowSec
        val p1 = program("Short A", start, start + 300L)
        val p2 = program("Short B", start + 300L, start + 600L)
        val p3 = program("Main Show", start + 600L, start + 3600L)
        val raw = buildTimelineCells(
            channel = ch,
            programs = listOf(p1, p2, p3),
            windowStartSec = start,
            windowEndSec = start + 10_800L,
            nowSec = start - 100L,
            liveBroadcastFallback = "Live Broadcast",
            noScheduleLabel = "No Schedule Info",
            schedulePendingLabel = "Pending",
        )
        val grouped = groupShortTimelineCells(raw, start, start + 10_800L, timelineWidthDp = 624f, minCellWidthDp = 48f)
        assertEquals(start, grouped[0].startSec)
        assertEquals(start + 600L, grouped[0].endSec)
        assertEquals(listOf("Short A", "Short B"), grouped[0].groupedPrograms.map { it.title })
        assertEquals(start + 600L, grouped[1].startSec)
        assertEquals(start + 3600L, grouped[1].endSec)
    }

    @Test
    fun groupedCellMovesToLiveChildAtBoundaryWithoutBorrowingItsSiblingsReplayState() {
        val a = program("A", nowSec, nowSec + 300)
        val b = program("B", nowSec + 300, nowSec + 600)
        fun groupAt(offset: Long): TimelineCellSpec {
            val raw = buildTimelineCells(
                channel(), listOf(a, b), nowSec, nowSec + 10_800, nowSec + offset,
                "Live", "No schedule", "Pending",
            )
            if (offset >= 300) assertTrue(raw.first().isPastCatchup)
            return groupShortTimelineCells(raw, nowSec, nowSec + 10_800, 624f).first()
        }
        val first = groupAt(299)
        assertEquals(a, first.program)
        for (offset in listOf(300L, 420L, 599L)) {
            val live = groupAt(offset)
            assertEquals(first.key, live.key)
            assertEquals(listOf(a, b), live.groupedPrograms)
            assertEquals("2 · B", live.title)
            assertEquals(b, live.program)
            assertTrue(live.isLive)
            assertFalse(live.isPastCatchup)
            assertFalse(live.isPastUnplayable)
        }
        val archived = groupAt(600)
        assertFalse(archived.isLive)
        assertTrue(archived.isPastCatchup)
    }

    @Test
    fun groupedRestoreTargetsExactChildWithItsOwnReplayRightsAndFallsBackIfRemoved() {
        val a = program("A", nowSec, nowSec + 300)
        val b = program("B", nowSec + 300, nowSec + 600)
        val c = program("C", nowSec + 600, nowSec + 900)
        fun restore(start: Long, allowCatchup: Boolean = true): TimelineCellSpec {
            val raw = buildTimelineCells(
                channel(), listOf(a, b, c), nowSec, nowSec + 10_800, nowSec + 420,
                "Live", "No schedule", "Pending", allowCatchup = allowCatchup,
            )
            return groupShortTimelineCells(raw, nowSec, nowSec + 10_800, 624f, preferredStartSec = start).first()
        }
        val replay = restore(a.startEpochSec)
        assertEquals(a, replay.program)
        assertTrue(replay.isPastCatchup)
        assertFalse(replay.isLive)
        val locked = restore(a.startEpochSec, allowCatchup = false)
        assertTrue(locked.isPastUnplayable)
        assertFalse(locked.isLive)
        assertFalse(locked.isPastCatchup)
        val upcoming = restore(c.startEpochSec)
        assertEquals(c, upcoming.program)
        assertEquals("3 · C", upcoming.title)
        assertFalse(upcoming.isLive)
        assertFalse(upcoming.isPastCatchup)
        assertFalse(upcoming.isPastUnplayable)
        assertEquals(b, restore(nowSec - 1).program)
    }

    @Test
    fun guideRestoreKeepsOverlapsRewindowsHiddenShowsAndFallsBackForUnreachableTimes() {
        val floor = 1_800_000L
        fun restore(start: Long, end: Long? = null) =
            guideRestoreStep(start, end, slotFloorSec = floor, currentStep = 0, slotCount = 6)
        assertEquals(0, restore(floor - 300, floor + 1))
        assertEquals(-1, restore(floor - 300, floor))
        assertEquals(6, restore(floor + 10_800))
        val min = floor + MIN_GUIDE_STEP_OFFSET * 1800L
        val maxEnd = floor + (MAX_GUIDE_STEP_OFFSET + 6) * 1800L
        assertEquals(MIN_GUIDE_STEP_OFFSET, restore(min - 1, min + 1))
        assertNull(restore(min - 1, min))
        assertEquals(MAX_GUIDE_STEP_OFFSET, restore(maxEnd - 1))
        assertNull(restore(maxEnd))
    }

    @Test
    fun partialSchedulesNeverTreatLoadingOrFailedGapsAsLive() {
        val shows = listOf(
            program("A", nowSec + 300, nowSec + 600),
            program("Sliver", nowSec + 900, nowSec + 920),
            program("B", nowSec + 1200, nowSec + 1500),
        )
        for (offset in listOf(120L, 750L, 910L, 1100L, 1800L)) {
            for (loading in listOf(true, false)) {
                val cells = buildTimelineCells(
                    channel(), shows, nowSec, nowSec + 2400, nowSec + offset, "Live", "No schedule", "Pending",
                    isSliceLoading = loading, isSliceUnavailable = !loading, loadingLabel = "Loading", unavailableLabel = "Failed",
                )
                val gap = cells.single { nowSec + offset in it.startSec until it.endSec }
                assertNull(gap.program)
                assertEquals(if (loading) GuideGapState.LOADING else GuideGapState.UNAVAILABLE, gap.gapState)
                assertEquals(if (loading) "Loading" else "Failed", gap.title)
                assertFalse(gap.isLive)
                assertFalse(gap.isPastCatchup)
                assertTrue(cells.zipWithNext().all { (left, right) -> left.endSec == right.startSec })
            }
        }
    }

    @Test
    fun pastTailIsMissingScheduleInsteadOfPending() {
        val tail = buildTimelineCells(
            channel(), listOf(program("A", nowSec - 1200, nowSec - 900)), nowSec - 1200, nowSec,
            nowSec, "Live", "No schedule", "Pending",
        ).last()
        assertEquals("No schedule", tail.title)
        assertTrue(tail.isPastUnplayable)
        assertFalse(tail.isLive)
    }

    @Test
    fun pagingUsesVisibleFullRowsWithOneRowOverlapAndProgressOmitsClippedShows() {
        assertEquals(4, computePageJumpTargetRow(baseRowIdx = 0, direction = 1, visibleFullRows = 5, totalRows = 20))
        assertEquals(7, computePageJumpTargetRow(baseRowIdx = 0, direction = 1, visibleFullRows = 8, totalRows = 20))
        assertEquals(0, computePageJumpTargetRow(baseRowIdx = 3, direction = -1, visibleFullRows = 8, totalRows = 20))
        assertEquals(19, computePageJumpTargetRow(baseRowIdx = 16, direction = 1, visibleFullRows = 8, totalRows = 20))

        // Clipped 19:00-23:00 show inside 21:00-23:00 window omits cell progress bar.
        assertNull(
            computeVisibleCellProgressFraction(
                programStartSec = 0L,
                programEndSec = 14_400L,
                cellStartSec = 7_200L,
                cellEndSec = 14_400L,
                nowSec = 8_100L,
            ),
        )
        assertEquals(
            0.25f,
            computeVisibleCellProgressFraction(
                programStartSec = 0L,
                programEndSec = 3_600L,
                cellStartSec = 0L,
                cellEndSec = 3_600L,
                nowSec = 900L,
            )!!,
            0.001f,
        )
    }

    @Test
    fun previewVisualStateAndChannelLine2BadgePriorityAreSingleAndDeterministic() {
        assertEquals(GuidePreviewVisualState.IDLE, resolveGuidePreviewVisualState(null, null, null, false))
        val buffering = PlayerSlotState(slotId = 0, channelId = "ch-1", status = SlotPlaybackStatus.BUFFERING, firstFrameRendered = false)
        assertEquals(GuidePreviewVisualState.STARTING, resolveGuidePreviewVisualState("ch-1", buffering, null, pendingDelayElapsed = false))
        assertEquals(GuidePreviewVisualState.PENDING, resolveGuidePreviewVisualState("ch-1", buffering, null, pendingDelayElapsed = true))
        val playing = buffering.copy(status = SlotPlaybackStatus.READY, firstFrameRendered = true)
        assertEquals(GuidePreviewVisualState.PLAYING, resolveGuidePreviewVisualState("ch-1", playing, null, pendingDelayElapsed = true))
        val err = buffering.copy(status = SlotPlaybackStatus.ERROR)
        assertEquals(GuidePreviewVisualState.UNAVAILABLE, resolveGuidePreviewVisualState("ch-1", err, null, pendingDelayElapsed = false))
        assertEquals(GuidePreviewVisualState.UNAVAILABLE, resolveGuidePreviewVisualState("ch-1", playing, failedChannelId = "ch-1", pendingDelayElapsed = false))

        assertEquals(
            GuideChannelLine2Badge.OFFLINE,
            resolvePrioritizedChannelBadge(isOffline = true, isNowPlaying = true, verifiedBadge = "1080p60", qualityBadge = "4K", hasCatchup = true),
        )
        assertEquals(
            GuideChannelLine2Badge.NOW_PLAYING,
            resolvePrioritizedChannelBadge(isOffline = false, isNowPlaying = true, verifiedBadge = "1080p60", qualityBadge = "4K", hasCatchup = true),
        )
        assertEquals(
            GuideChannelLine2Badge.VERIFIED,
            resolvePrioritizedChannelBadge(isOffline = false, isNowPlaying = false, verifiedBadge = "1080p60", qualityBadge = "4K", hasCatchup = true),
        )
        assertEquals(
            GuideChannelLine2Badge.QUALITY,
            resolvePrioritizedChannelBadge(isOffline = false, isNowPlaying = false, verifiedBadge = null, qualityBadge = "4K", hasCatchup = true),
        )
        assertEquals(
            GuideChannelLine2Badge.CATCHUP,
            resolvePrioritizedChannelBadge(isOffline = false, isNowPlaying = false, verifiedBadge = null, qualityBadge = "HD", hasCatchup = true),
        )
    }
}
