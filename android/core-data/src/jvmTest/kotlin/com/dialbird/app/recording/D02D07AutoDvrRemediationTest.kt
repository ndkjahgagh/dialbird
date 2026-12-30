package com.dialbird.app.recording

import com.dialbird.app.data.config.ParentRules
import com.dialbird.app.data.config.ParentalGate
import com.dialbird.app.data.db.AutoDvrRuleEntity
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.EpgProgramEntity
import com.dialbird.app.sports.GameEventItem
import com.dialbird.app.sports.GameFeedOption
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Permanent asserting regression suite for D02 (occupancy vs dismissal separation + structured
 * skip reasons) and D07 (authoritative guide retiming, T01 held-guide protection, unconditional
 * rating backfill, and parental enforcement on RECURRING & matchedGames).
 * Converts the `AuditDeepBooking` diagnostic fixture into permanent assertions.
 */
class D02D07AutoDvrRemediationTest {
    private val nowSec = 1_800_000_000L
    private val kickoffSec = nowSec + 7_200L
    private val finalWhistleSec = kickoffSec + 10_800L

    private val teamRule = AutoDvrRuleEntity(
        id = "rule_team",
        label = "Lions",
        ruleType = AutoDvrRuleTypes.TEAM,
        matchQuery = "Lions",
        enabled = true,
        channelId = null,
    )

    private val showRule = AutoDvrRuleEntity(
        id = "rule_news",
        label = "Evening News",
        ruleType = AutoDvrRuleTypes.CHANNEL_SHOW,
        matchQuery = "Evening News",
        enabled = true,
        channelId = "a",
        prePaddingMinutes = 0,
        postPaddingMinutes = 0,
    )

    private fun channel(id: String, sourceId: String = "src_1", heightPx: Int = 1080) = ChannelEntity(
        channelId = id,
        sourceId = sourceId,
        title = "Sports $id",
        tvgIdLower = "$id.us",
        streamRef = "https://cdn.example.com/$id.ts",
        heightPx = heightPx,
    )

    private fun airing(
        channelId: String,
        title: String,
        subtitle: String = "",
        startSec: Long = kickoffSec,
        endSec: Long = finalWhistleSec,
        sourceId: String = "src_1",
        contentRating: String = "",
        catchupId: String = "",
    ) = EpgProgramEntity(
        sourceId = sourceId,
        tvgIdLower = "$channelId.us",
        startEpochSec = startSec,
        endEpochSec = endSec,
        title = title,
        subtitle = subtitle,
        contentRating = contentRating,
        catchupId = catchupId,
    )

    private fun recording(
        id: String = "rec_a",
        channelId: String = "a",
        startSec: Long,
        endSec: Long,
        title: String,
        status: String,
        autoRuleId: String? = null,
        userOverridden: Boolean = false,
        programUid: String = "",
        contentRating: String = "",
    ) = Recording(
        id = id,
        channelId = channelId,
        sourceId = "src_1",
        channelTitle = "Sports $channelId",
        groupKey = "sports",
        feedKey = channelId,
        title = title,
        startMs = startSec * 1000L,
        endMs = endSec * 1000L,
        status = status,
        autoRuleId = autoRuleId,
        userOverridden = userOverridden,
        programUid = programUid,
        contentRating = contentRating,
    )

    // ==================== D02: Occupancy vs Dismissal Separation ====================

    @Test
    fun d02_unrelatedDismissedBulletinNeverSuppressesThreeHourGameAcrossAllDurations() {
        for (duration in listOf(0L, 59L, 60L, 120L)) {
            val bulletin = recording(
                startSec = kickoffSec + 600L,
                endSec = kickoffSec + 600L + duration,
                title = "Local News",
                status = Recording.DISMISSED,
                autoRuleId = "unrelated",
            )
            val plan = AutoDvrRuleEvaluator.planNewProgramsToSchedule(
                rules = listOf(teamRule),
                upcomingPrograms = listOf(airing("a", "Lions at Bears")),
                channels = listOf(channel("a")),
                existingRecordings = if (duration == 0L) emptyList() else listOf(bulletin),
                nowSec = nowSec,
            )
            assertEquals(1, plan.candidates.size, "Dismissed ${duration}s unrelated bulletin must NOT suppress 3h game")
            assertEquals("Lions at Bears", plan.candidates.single().title)
            assertTrue(plan.skippedCandidates.isEmpty())
        }
    }

    @Test
    fun d02_dismissingMatchingGameSuppressesWithDismissedReasonAndLiveOverlapYieldsCapacityConflict() {
        val dismissedGame = recording(
            startSec = kickoffSec,
            endSec = finalWhistleSec,
            title = "Lions at Bears",
            status = Recording.DISMISSED,
            autoRuleId = teamRule.id,
        )
        val dismissedPlan = AutoDvrRuleEvaluator.planNewProgramsToSchedule(
            rules = listOf(teamRule),
            upcomingPrograms = listOf(airing("a", "Lions at Bears")),
            channels = listOf(channel("a")),
            existingRecordings = listOf(dismissedGame),
            nowSec = nowSec,
        )
        assertTrue(dismissedPlan.candidates.isEmpty())
        assertEquals(1, dismissedPlan.skippedCandidates.size)
        assertEquals(AutoDvrSkipReason.DISMISSED_BY_USER, dismissedPlan.skippedCandidates.single().reason)

        // Active unrelated recording on the only channel yields CAPACITY_CONFLICT (distinct from ALREADY_BOOKED / DISMISSED).
        val activeUnrelated = recording(
            startSec = kickoffSec + 600L,
            endSec = kickoffSec + 720L,
            title = "Local News",
            status = Recording.ACTIVE,
        )
        val conflictPlan = AutoDvrRuleEvaluator.planNewProgramsToSchedule(
            rules = listOf(teamRule),
            upcomingPrograms = listOf(airing("a", "Lions at Bears")),
            channels = listOf(channel("a")),
            existingRecordings = listOf(activeUnrelated),
            nowSec = nowSec,
        )
        assertTrue(conflictPlan.candidates.isEmpty())
        assertEquals(1, conflictPlan.skippedCandidates.size)
        assertEquals(AutoDvrSkipReason.CAPACITY_CONFLICT, conflictPlan.skippedCandidates.single().reason)

        // blocksFollowRecording also separates unrelated dismissals from matching dismissals & live slots.
        val unrelatedDismissed = recording(
            startSec = kickoffSec + 600L,
            endSec = kickoffSec + 720L,
            title = "Local News",
            status = Recording.DISMISSED,
        )
        assertFalse(
            AutoDvrRuleEvaluator.blocksFollowRecording(
                unrelatedDismissed, "Lions at Bears", kickoffSec * 1000L, finalWhistleSec * 1000L,
            ),
        )
        assertTrue(
            AutoDvrRuleEvaluator.blocksFollowRecording(
                dismissedGame, "Lions at Bears", kickoffSec * 1000L, finalWhistleSec * 1000L,
            ),
        )
        assertTrue(
            AutoDvrRuleEvaluator.blocksFollowRecording(
                activeUnrelated, "Lions at Bears", kickoffSec * 1000L, finalWhistleSec * 1000L,
            ),
        )
    }

    // ==================== D07: Authoritative Guide Retiming & Guards ====================

    @Test
    fun d07_reconcileRetimesPlusMinus15MinExtendedEndTitleChangeAndIsIdempotentOnSecondPass() {
        val baseStart = kickoffSec
        val baseEnd = kickoffSec + 3_600L
        val existing = recording(
            id = "rec_news_1",
            channelId = "a",
            startSec = baseStart,
            endSec = baseEnd,
            title = "Evening News",
            status = Recording.SCHEDULED,
            autoRuleId = showRule.id,
            programUid = "epg_uid_1",
        )

        // 1. Shift +15m (20:00-21:00 -> 20:15-21:15)
        val plus15Decisions = AutoDvrRuleEvaluator.reconcileRuleRecordings(
            rules = listOf(showRule),
            upcomingPrograms = listOf(
                airing("a", "Evening News", startSec = baseStart + 900L, endSec = baseEnd + 900L, catchupId = "epg_uid_1"),
            ),
            channels = listOf(channel("a")),
            existingRecordings = listOf(existing),
            nowSec = nowSec,
        )
        val retimePlus15 = plus15Decisions.filterIsInstance<AutoDvrReconcileDecision.Retime>().single()
        assertEquals("rec_news_1", retimePlus15.recordingId)
        assertEquals((baseStart + 900L) * 1000L, retimePlus15.newStartMs)
        assertEquals((baseEnd + 900L) * 1000L, retimePlus15.newEndMs)
        assertTrue(plus15Decisions.filterIsInstance<AutoDvrReconcileDecision.Create>().isEmpty())

        // 2. Second evaluation after applying retime MUST be idempotent (Unchanged, zero Retime/Create).
        val updatedRec = existing.copy(
            startMs = retimePlus15.newStartMs,
            endMs = retimePlus15.newEndMs,
            title = retimePlus15.newTitle,
            programUid = retimePlus15.programUid,
        )
        val secondPass = AutoDvrRuleEvaluator.reconcileRuleRecordings(
            rules = listOf(showRule),
            upcomingPrograms = listOf(
                airing("a", "Evening News", startSec = baseStart + 900L, endSec = baseEnd + 900L, catchupId = "epg_uid_1"),
            ),
            channels = listOf(channel("a")),
            existingRecordings = listOf(updatedRec),
            nowSec = nowSec,
        )
        assertTrue(secondPass.filterIsInstance<AutoDvrReconcileDecision.Retime>().isEmpty())
        assertTrue(secondPass.filterIsInstance<AutoDvrReconcileDecision.Create>().isEmpty())
        assertEquals(
            listOf(AutoDvrReconcileDecision.Unchanged("rec_news_1", showRule.id)),
            secondPass.filterIsInstance<AutoDvrReconcileDecision.Unchanged>(),
        )

        // 3. Shift -15m
        val minus15 = AutoDvrRuleEvaluator.reconcileRuleRecordings(
            rules = listOf(showRule),
            upcomingPrograms = listOf(
                airing("a", "Evening News", startSec = baseStart - 900L, endSec = baseEnd - 900L, catchupId = "epg_uid_1"),
            ),
            channels = listOf(channel("a")),
            existingRecordings = listOf(existing),
            nowSec = nowSec,
        ).filterIsInstance<AutoDvrReconcileDecision.Retime>().single()
        assertEquals((baseStart - 900L) * 1000L, minus15.newStartMs)
        assertEquals((baseEnd - 900L) * 1000L, minus15.newEndMs)

        // 4. Extended end (+30m)
        val extended = AutoDvrRuleEvaluator.reconcileRuleRecordings(
            rules = listOf(showRule),
            upcomingPrograms = listOf(
                airing("a", "Evening News", startSec = baseStart, endSec = baseEnd + 1_800L, catchupId = "epg_uid_1"),
            ),
            channels = listOf(channel("a")),
            existingRecordings = listOf(existing),
            nowSec = nowSec,
        ).filterIsInstance<AutoDvrReconcileDecision.Retime>().single()
        assertEquals(baseStart * 1000L, extended.newStartMs)
        assertEquals((baseEnd + 1_800L) * 1000L, extended.newEndMs)

        // 5. Title-only change (even full rename via matching programUid/catchupId)
        val renamed = AutoDvrRuleEvaluator.reconcileRuleRecordings(
            rules = listOf(showRule),
            upcomingPrograms = listOf(
                airing("a", "Breaking Election Special", startSec = baseStart, endSec = baseEnd, catchupId = "epg_uid_1"),
            ),
            channels = listOf(channel("a")),
            existingRecordings = listOf(existing),
            nowSec = nowSec,
        ).filterIsInstance<AutoDvrReconcileDecision.Retime>().single()
        assertEquals("Breaking Election Special", renamed.newTitle)
        assertEquals(baseStart * 1000L, renamed.newStartMs)
        assertEquals(baseEnd * 1000L, renamed.newEndMs)
    }

    @Test
    fun d07_protectsUserOverriddenActiveT01HeldFeedDropAndManualConflicts() {
        val baseStart = kickoffSec
        val baseEnd = kickoffSec + 3_600L
        val shiftedAiring = airing("a", "Evening News", startSec = baseStart + 900L, endSec = baseEnd + 900L)

        // userOverridden == true MUST stay Unchanged.
        val overridden = recording(
            id = "rec_override",
            startSec = baseStart,
            endSec = baseEnd,
            title = "Evening News",
            status = Recording.SCHEDULED,
            autoRuleId = showRule.id,
            userOverridden = true,
        )
        val overrideDecisions = AutoDvrRuleEvaluator.reconcileRuleRecordings(
            rules = listOf(showRule),
            upcomingPrograms = listOf(shiftedAiring),
            channels = listOf(channel("a")),
            existingRecordings = listOf(overridden),
            nowSec = nowSec,
        )
        assertTrue(overrideDecisions.filterIsInstance<AutoDvrReconcileDecision.Retime>().isEmpty())
        assertTrue(overrideDecisions.filterIsInstance<AutoDvrReconcileDecision.Create>().isEmpty())
        assertEquals(1, overrideDecisions.filterIsInstance<AutoDvrReconcileDecision.Unchanged>().size)

        // ACTIVE capture MUST stay Unchanged.
        val activeRec = overridden.copy(id = "rec_active", status = Recording.ACTIVE, userOverridden = false)
        val activeDecisions = AutoDvrRuleEvaluator.reconcileRuleRecordings(
            rules = listOf(showRule),
            upcomingPrograms = listOf(shiftedAiring),
            channels = listOf(channel("a")),
            existingRecordings = listOf(activeRec),
            nowSec = nowSec,
        )
        assertTrue(activeDecisions.filterIsInstance<AutoDvrReconcileDecision.Retime>().isEmpty())
        assertEquals(1, activeDecisions.filterIsInstance<AutoDvrReconcileDecision.Unchanged>().size)

        // T01 held guide source MUST stay Unchanged with Skip(T01_GUIDE_HELD) and zero Retime/Remove.
        val normalRec = overridden.copy(id = "rec_held", userOverridden = false)
        val heldDecisions = AutoDvrRuleEvaluator.reconcileRuleRecordings(
            rules = listOf(showRule),
            upcomingPrograms = listOf(shiftedAiring),
            channels = listOf(channel("a")),
            existingRecordings = listOf(normalRec),
            nowSec = nowSec,
            heldSourceIds = setOf("src_1"),
        )
        assertTrue(heldDecisions.filterIsInstance<AutoDvrReconcileDecision.Retime>().isEmpty())
        assertTrue(heldDecisions.filterIsInstance<AutoDvrReconcileDecision.Remove>().isEmpty())
        assertTrue(heldDecisions.filterIsInstance<AutoDvrReconcileDecision.Create>().isEmpty())
        assertTrue(heldDecisions.filterIsInstance<AutoDvrReconcileDecision.Skip>().any { it.skipped.reason == AutoDvrSkipReason.T01_GUIDE_HELD })

        // Temporary feed drop (empty upcomingPrograms) leaves booking Unchanged (never Remove).
        val droppedDecisions = AutoDvrRuleEvaluator.reconcileRuleRecordings(
            rules = listOf(showRule),
            upcomingPrograms = emptyList(),
            channels = listOf(channel("a")),
            existingRecordings = listOf(normalRec),
            nowSec = nowSec,
        )
        assertTrue(droppedDecisions.filterIsInstance<AutoDvrReconcileDecision.Remove>().isEmpty())
        assertEquals(1, droppedDecisions.filterIsInstance<AutoDvrReconcileDecision.Unchanged>().size)

        // Conflicting manual recording overlapping the shifted window emits Conflict instead of Retime.
        val manualNext = recording(
            id = "rec_manual",
            startSec = baseEnd,
            endSec = baseEnd + 3_600L,
            title = "Manual Movie",
            status = Recording.SCHEDULED,
            autoRuleId = null,
        )
        val conflictDecisions = AutoDvrRuleEvaluator.reconcileRuleRecordings(
            rules = listOf(showRule),
            upcomingPrograms = listOf(shiftedAiring),
            channels = listOf(channel("a")),
            existingRecordings = listOf(normalRec, manualNext),
            nowSec = nowSec,
        )
        assertTrue(conflictDecisions.filterIsInstance<AutoDvrReconcileDecision.Retime>().isEmpty())
        assertEquals(1, conflictDecisions.filterIsInstance<AutoDvrReconcileDecision.Conflict>().size)
    }

    @Test
    fun d07_unconditionalBackfillScheduledRatingsAndParentalOnRecurringAndMatchedGames() {
        val ch = channel("a")
        val manualScheduled = recording(
            id = "rec_manual_unrated",
            startSec = kickoffSec,
            endSec = kickoffSec + 3_600L,
            title = "Late Drama",
            status = Recording.SCHEDULED,
            contentRating = "",
        )
        val backfills = AutoDvrRuleEvaluator.backfillScheduledRatings(
            scheduledRecordings = listOf(manualScheduled),
            upcomingPrograms = listOf(
                airing("a", "Late Drama", startSec = kickoffSec, endSec = kickoffSec + 3_600L, contentRating = "TV-MA"),
                airing("a", "Other Feed", startSec = kickoffSec, endSec = kickoffSec + 3_600L, sourceId = "src_2", contentRating = "TV-G"),
            ),
            channels = listOf(ch),
            winningSourceByChannel = mapOf("a" to "src_1"),
        )
        assertEquals(listOf("rec_manual_unrated" to "TV-MA"), backfills)

        // Parental check on RECURRING rule emits PARENTAL_BLOCKED when airing exceeds rating ceiling.
        val pgRules = ParentRules(enabled = true, unlocked = false, maxRating = "TV-PG", blockAdult = true)
        val recurring = AutoDvrRuleEntity(
            id = "rule_rec",
            label = "Night Slot",
            ruleType = AutoDvrRuleTypes.RECURRING,
            matchQuery = "",
            channelId = "a",
            enabled = true,
            recurrenceRule = "DAILY",
            recurrenceStartMinutes = 600,
            recurrenceDurationMinutes = 60,
        )
        val recurringPlan = AutoDvrRuleEvaluator.planNewProgramsToSchedule(
            rules = listOf(recurring),
            upcomingPrograms = listOf(
                airing("a", "Mature Marathon", startSec = nowSec - 86_400L, endSec = nowSec + 10L * 86_400L, contentRating = "TV-MA"),
            ),
            channels = listOf(ch),
            existingRecordings = emptyList(),
            nowSec = nowSec,
            maxPerRule = 2,
            parentAllowsRating = { rating -> ParentalGate.allowsEpgProgramRating(rating, pgRules) },
        )
        assertTrue(recurringPlan.candidates.isEmpty())
        assertTrue(recurringPlan.skippedCandidates.isNotEmpty())
        assertTrue(recurringPlan.skippedCandidates.all { it.reason == AutoDvrSkipReason.PARENTAL_BLOCKED })

        // Parental check on matchedGames emits PARENTAL_BLOCKED when overlapping guide program is TV-MA.
        val game = GameEventItem(
            gameId = "g_99",
            league = "nba",
            title = "Lions at Bears",
            startTs = kickoffSec,
            feeds = listOf(GameFeedOption(channelId = "a", sourceId = "src_1", title = "Sports a")),
        )
        val gamePlan = AutoDvrRuleEvaluator.planNewProgramsToSchedule(
            rules = listOf(teamRule),
            upcomingPrograms = listOf(
                airing("a", "Late Fight Night", startSec = kickoffSec, endSec = finalWhistleSec, contentRating = "TV-MA"),
            ),
            channels = listOf(ch),
            existingRecordings = emptyList(),
            nowSec = nowSec,
            matchedGames = listOf(game),
            parentAllowsRating = { rating -> ParentalGate.allowsEpgProgramRating(rating, pgRules) },
        )
        assertTrue(gamePlan.candidates.isEmpty())
        assertEquals(listOf(AutoDvrSkipReason.PARENTAL_BLOCKED), gamePlan.skippedCandidates.map { it.reason })
    }
}
