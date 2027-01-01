package com.dialbird.app.recording

import android.app.Application
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import com.dialbird.app.data.config.ModulePreferenceKeys
import com.dialbird.app.data.db.AutoDvrRuleEntity
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.EpgProgramEntity
import com.dialbird.app.testing.InMemorySharedPreferences
import com.dialbird.app.vm.core.AndroidDvrPlatform
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Permanent asserting unit tests for Round 2 D05 (inexact alarm failure propagation, per-booking
 * `appliedAlarmRevision` tracking, and durable recovery retention on partial failure) and D07
 * (ID-based Android Auto-DVR retiming in both background `AndroidAutoDvrRuleEvaluator` and
 * foreground `RecordingScheduler` / `AndroidDvrPlatform`).
 */
class Round2D05D07AndroidAlarmRetimeTest {

    private class PrefsContext(
        private val prefs: SharedPreferences,
    ) : Application() {
        override fun getApplicationContext(): Context = this
        override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences = prefs
    }

    /** Faithful in-memory implementation of [RecordingDao] SQL semantics for pure-JVM `:app` unit tests. */
    private class InMemoryRecordingDao : RecordingDao {
        private val rows = LinkedHashMap<String, Recording>()

        @Synchronized
        override fun observe(): Flow<List<Recording>> =
            flowOf(rows.values.filter { it.status != Recording.DISMISSED }.sortedByDescending { it.startMs })

        @Synchronized
        override fun observePending(): Flow<List<Recording>> =
            flowOf(
                rows.values.filter {
                    it.status in setOf(Recording.SCHEDULED, Recording.ACTIVE) && it.sourceId != Recording.NAS_SHARED_SOURCE_ID
                }.sortedBy { it.startMs },
            )

        override suspend fun interruptedRecoverable(nowMs: Long): List<Recording> =
            rows.values.filter {
                it.status == Recording.PARTIAL &&
                    it.detailCode in setOf(RecordingDetailCodes.INTERRUPTED, RecordingDetailCodes.INTERRUPTED_RESUMED) &&
                    it.endMs > nowMs &&
                    it.sourceId != Recording.NAS_SHARED_SOURCE_ID
            }

        override suspend fun getAll(): List<Recording> =
            rows.values.filter { it.status != Recording.DISMISSED }.sortedByDescending { it.startMs }

        override suspend fun getAllIncludingDismissed(): List<Recording> =
            rows.values.sortedByDescending { it.startMs }

        override suspend fun find(id: String): Recording? = rows[id]

        override suspend fun findBySlot(channelId: String, startMs: Long): Recording? =
            rows.values.firstOrNull { it.channelId == channelId && it.startMs == startMs }

        override suspend fun pending(): List<Recording> =
            rows.values.filter {
                it.status in setOf(Recording.SCHEDULED, Recording.ACTIVE) && it.sourceId != Recording.NAS_SHARED_SOURCE_ID
            }

        override suspend fun scheduledAt(boundary: Long): List<Recording> =
            rows.values.filter {
                it.status == Recording.SCHEDULED && it.sourceId != Recording.NAS_SHARED_SOURCE_ID && it.startMs == boundary
            }

        override suspend fun deleting(): List<Recording> =
            rows.values.filter { it.status == Recording.DELETING }

        override suspend fun insert(record: Recording) {
            check(record.id !in rows) { "Duplicate recording id ${record.id}" }
            check(rows.values.none { it.channelId == record.channelId && it.startMs == record.startMs }) {
                "UNIQUE constraint failed on (channelId, startMs)"
            }
            rows[record.id] = record
        }

        override suspend fun transition(id: String, expected: String, next: String, detail: String): Int {
            val cur = rows[id] ?: return 0
            if (cur.status != expected) return 0
            rows[id] = cur.copy(status = next, detail = detail)
            return 1
        }

        override suspend fun transitionWithCode(
            id: String,
            expected: String,
            next: String,
            detail: String,
            detailCode: String?,
        ): Int {
            val cur = rows[id] ?: return 0
            if (cur.status != expected) return 0
            rows[id] = cur.copy(status = next, detail = detail, detailCode = detailCode)
            return 1
        }

        override suspend fun updateSafDocumentUri(id: String, safDocumentUri: String?): Int {
            val cur = rows[id] ?: return 0
            rows[id] = cur.copy(safDocumentUri = safDocumentUri)
            return 1
        }

        override suspend fun updateSmbRelativePath(id: String, smbRelativePath: String?, smbTargetId: String?): Int {
            val cur = rows[id] ?: return 0
            rows[id] = cur.copy(smbRelativePath = smbRelativePath, smbTargetId = smbTargetId)
            return 1
        }

        override suspend fun bindCorroboratedSmbTargetId(id: String, targetId: String): Int {
            val cur = rows[id] ?: return 0
            if (!cur.smbTargetId.isNullOrEmpty()) return 0
            rows[id] = cur.copy(smbTargetId = targetId)
            return 1
        }

        override suspend fun updateCaptureMetadata(id: String, adMarkersJson: String?, failoverCount: Int): Int {
            val cur = rows[id] ?: return 0
            rows[id] = cur.copy(adMarkersJson = adMarkersJson, failoverCount = failoverCount)
            return 1
        }

        override suspend fun updateActiveSourceId(id: String, sourceId: String): Int {
            val cur = rows[id] ?: return 0
            if (cur.status != Recording.ACTIVE) return 0
            rows[id] = cur.copy(sourceId = sourceId)
            return 1
        }

        override suspend fun upsert(record: Recording) {
            rows[record.id] = record
        }

        override suspend fun updateScheduledWindow(id: String, startMs: Long, endMs: Long, prePad: Int, postPad: Int): Int {
            val cur = rows[id] ?: return 0
            if (cur.status != Recording.SCHEDULED) return 0
            check(rows.values.none { it.id != id && it.channelId == cur.channelId && it.startMs == startMs }) {
                "UNIQUE constraint failed on (channelId, startMs)"
            }
            rows[id] = cur.copy(
                startMs = startMs,
                endMs = endMs,
                prePaddingMinutes = prePad,
                postPaddingMinutes = postPad,
                alarmRevision = cur.alarmRevision + 1L,
            )
            return 1
        }

        override suspend fun updateScheduledEndAndPadding(
            id: String,
            expectedStartMs: Long,
            endMs: Long,
            prePad: Int,
            postPad: Int,
        ): Int {
            val cur = rows[id] ?: return 0
            if (cur.status != Recording.SCHEDULED || cur.startMs != expectedStartMs) return 0
            rows[id] = cur.copy(
                endMs = endMs,
                prePaddingMinutes = prePad,
                postPaddingMinutes = postPad,
            )
            return 1
        }

        override suspend fun updateScheduledWindow(
            id: String,
            startTimeMs: Long,
            endTimeMs: Long,
            title: String,
            programUid: String,
        ): Int {
            val cur = rows[id] ?: return 0
            if (cur.status != Recording.SCHEDULED || cur.userOverridden) return 0
            check(rows.values.none { it.id != id && it.channelId == cur.channelId && it.startMs == startTimeMs }) {
                "UNIQUE constraint failed on (channelId, startMs)"
            }
            rows[id] = cur.copy(
                startMs = startTimeMs,
                endMs = endTimeMs,
                title = title,
                programUid = programUid,
                alarmRevision = cur.alarmRevision + 1L,
            )
            return 1
        }

        override suspend fun markAlarmRevisionApplied(id: String, revision: Long): Int {
            val cur = rows[id] ?: return 0
            if (cur.alarmRevision != revision || cur.appliedAlarmRevision >= revision) return 0
            rows[id] = cur.copy(appliedAlarmRevision = revision)
            return 1
        }

        override suspend fun pendingUnappliedAlarms(): List<Recording> =
            rows.values.filter {
                it.status == Recording.SCHEDULED &&
                    it.sourceId != Recording.NAS_SHARED_SOURCE_ID &&
                    it.appliedAlarmRevision < it.alarmRevision
            }.sortedBy { it.startMs }

        override suspend fun markUserOverridden(id: String, overridden: Boolean): Int {
            val cur = rows[id] ?: return 0
            rows[id] = cur.copy(userOverridden = overridden)
            return 1
        }

        override suspend fun updateScheduledTitle(id: String, title: String): Int {
            val cur = rows[id] ?: return 0
            if (cur.status != Recording.SCHEDULED) return 0
            rows[id] = cur.copy(title = title)
            return 1
        }

        override suspend fun fillScheduledRating(id: String, start: Long, end: Long, rating: String): Int {
            val cur = rows[id] ?: return 0
            if (cur.status != Recording.SCHEDULED || cur.contentRating.isNotEmpty() || cur.startMs != start || cur.endMs != end) {
                return 0
            }
            rows[id] = cur.copy(contentRating = rating)
            return 1
        }

        override suspend fun deleteRuleDismissal(id: String, rule: String): Int {
            val cur = rows[id] ?: return 0
            if (cur.autoRuleId != rule || cur.status != Recording.DISMISSED) return 0
            rows.remove(id)
            return 1
        }

        override suspend fun updateScheduledChannelId(id: String, newChannelId: String): Int {
            val cur = rows[id] ?: return 0
            if (cur.status != Recording.SCHEDULED) return 0
            rows[id] = cur.copy(channelId = newChannelId)
            return 1
        }

        override suspend fun claimScheduledCancellation(id: String): Int =
            transition(id, Recording.SCHEDULED, Recording.DELETING, "")

        override suspend fun claimDeleting(id: String): Int {
            val cur = rows[id] ?: return 0
            if (cur.status == Recording.ACTIVE || cur.status == Recording.DELETING) return 0
            rows[id] = cur.copy(status = Recording.DELETING)
            return 1
        }

        override suspend fun claimDeletingExpiredSharedNas(id: String): Int {
            val cur = rows[id] ?: return 0
            if (cur.sourceId != Recording.NAS_SHARED_SOURCE_ID || cur.status != Recording.ACTIVE) return 0
            rows[id] = cur.copy(status = Recording.DELETING)
            return 1
        }

        override suspend fun releaseDeleting(id: String, restoreStatus: String): Int =
            transition(id, Recording.DELETING, restoreStatus, "")

        override suspend fun deleteIdle(id: String): Int {
            val cur = rows[id] ?: return 0
            if (cur.status == Recording.ACTIVE) return 0
            rows.remove(id)
            return 1
        }

        override suspend fun dismissClaimedScheduled(id: String): Int {
            val cur = rows[id] ?: return 0
            if (cur.status != Recording.DELETING) return 0
            rows[id] = cur.copy(status = Recording.DISMISSED, detail = "", detailCode = null)
            return 1
        }

        override suspend fun deleteDismissedAtSlot(channelId: String, startMs: Long): Int {
            val toDelete = rows.values.filter {
                it.channelId == channelId && it.startMs == startMs && it.status == Recording.DISMISSED
            }.map { it.id }
            toDelete.forEach { rows.remove(it) }
            return toDelete.size
        }

        override suspend fun pruneExpiredDismissed(beforeEndMs: Long): Int {
            val toDelete = rows.values.filter {
                it.status == Recording.DISMISSED && it.endMs < beforeEndMs
            }.map { it.id }
            toDelete.forEach { rows.remove(it) }
            return toDelete.size
        }

        override suspend fun deleteSharedIndexCacheRow(id: String): Int {
            val cur = rows[id] ?: return 0
            if (cur.sourceId != Recording.NAS_SHARED_SOURCE_ID) return 0
            rows.remove(id)
            return 1
        }

        override suspend fun deleteClaimedSharedIndexRow(id: String): Int {
            val cur = rows[id] ?: return 0
            if (cur.sourceId != Recording.NAS_SHARED_SOURCE_ID || cur.status != Recording.DELETING) return 0
            rows.remove(id)
            return 1
        }
    }

    @Test
    fun d07_backgroundAndroidAutoDvrEvaluatorRetimesEarlierAndLaterShiftWithoutSelfOverlap() = runBlocking {
        val prefs = InMemorySharedPreferences()
        val ctx = PrefsContext(prefs)
        val dao = InMemoryRecordingDao()

        val nowSec = 1_800_000_000L
        val origStartSec = nowSec + 7_200L // 20:00
        val origEndSec = origStartSec + 3_600L // 21:00
        val earlierStartSec = origStartSec - 1_200L // 19:40 (overlaps 20:00..21:00!)
        val earlierEndSec = earlierStartSec + 3_600L // 20:40

        val rule = AutoDvrRuleEntity(
            id = "rule-evening-news",
            label = "Evening News",
            ruleType = AutoDvrRuleTypes.CHANNEL_SHOW,
            matchQuery = "Evening News",
            channelId = "ch-news-1",
            enabled = true,
        )
        val channel = ChannelEntity(
            channelId = "ch-news-1",
            sourceId = "src-1",
            streamRef = "http://example.invalid/live/news1.ts",
            title = "News 1 HD",
            tvgIdLower = "news1.tv",
        )
        val initialRec = Recording(
            id = "rec-d07-bg-1",
            channelId = "ch-news-1",
            sourceId = "src-1",
            channelTitle = "News 1 HD",
            groupKey = "News",
            feedKey = "news-1",
            title = "Evening News",
            startMs = origStartSec * 1000L,
            endMs = origEndSec * 1000L,
            status = Recording.SCHEDULED,
            autoRuleId = rule.id,
            programUid = "uid-news-ep1",
            alarmRevision = 1L,
            appliedAlarmRevision = 1L,
        )
        dao.insert(initialRec)

        val armedAlarms = LinkedHashMap<String, Long>()
        val freshScheduled = CopyOnWriteArrayList<Recording>()

        // Guide publishes shifted start at 19:40..20:40 (overlapping the old 20:00..21:00 booking!).
        val shiftedEarlierProgram = EpgProgramEntity(
            sourceId = "src-1",
            tvgIdLower = "news1.tv",
            startEpochSec = earlierStartSec,
            endEpochSec = earlierEndSec,
            title = "Evening News Special",
            catchupId = "uid-news-ep1",
        )

        val evalEarlier = AutoDvrRuleEvaluator.evaluateAndSchedule(
            context = ctx,
            rules = listOf(rule),
            upcomingPrograms = listOf(shiftedEarlierProgram),
            channels = listOf(channel),
            existingRecordings = dao.getAllIncludingDismissed(),
            nowSec = nowSec,
            startMode = RecordingStartMode.BACKGROUND,
            scheduleFn = { item, _, _ -> freshScheduled.add(item) },
            retimeFn = { decision ->
                val outcome = RecordingScheduler.retimeScheduledRecordingWithDao(
                    dao = dao,
                    runInWriteTx = { block -> block() },
                    recordingId = decision.recordingId,
                    newStartMs = decision.newStartMs,
                    newEndMs = decision.newEndMs,
                    newTitle = decision.newTitle,
                    programUid = decision.programUid,
                    nowMs = nowSec * 1000L,
                    armFutureAlarm = { rec ->
                        armedAlarms[rec.id] = rec.startMs
                        ScheduleAlarmOutcome(scheduled = true, exact = true)
                    },
                )
                assertEquals("Expected ID-based retime to succeed without self-overlap error", RecordingScheduler.RetimeOutcome.Retimed, outcome)
            },
        )

        assertEquals(1, evalEarlier.retimedCount)
        assertEquals(0, evalEarlier.scheduledCount)
        assertEquals(0, evalEarlier.failedCount)
        assertTrue("Retime must NOT create a duplicate booking", freshScheduled.isEmpty())
        assertEquals(1, dao.getAll().size)

        val updatedEarlier = dao.find(initialRec.id)!!
        assertEquals(earlierStartSec * 1000L, updatedEarlier.startMs)
        assertEquals(earlierEndSec * 1000L, updatedEarlier.endMs)
        assertEquals("Evening News Special", updatedEarlier.title)
        assertEquals(2L, updatedEarlier.alarmRevision)
        assertEquals(2L, updatedEarlier.appliedAlarmRevision)
        assertEquals(earlierStartSec * 1000L, armedAlarms[initialRec.id])

        // Shift later (19:40 -> 20:20) and verify re-arming updates to the later start time cleanly.
        val laterStartSec = origStartSec + 1_200L
        val laterEndSec = laterStartSec + 3_600L
        val shiftedLaterProgram = shiftedEarlierProgram.copy(
            startEpochSec = laterStartSec,
            endEpochSec = laterEndSec,
            title = "Evening News Late",
        )
        val evalLater = AutoDvrRuleEvaluator.evaluateAndSchedule(
            context = ctx,
            rules = listOf(rule),
            upcomingPrograms = listOf(shiftedLaterProgram),
            channels = listOf(channel),
            existingRecordings = dao.getAllIncludingDismissed(),
            nowSec = nowSec,
            startMode = RecordingStartMode.BACKGROUND,
            scheduleFn = { item, _, _ -> freshScheduled.add(item) },
            retimeFn = { decision ->
                val outcome = RecordingScheduler.retimeScheduledRecordingWithDao(
                    dao = dao,
                    runInWriteTx = { block -> block() },
                    recordingId = decision.recordingId,
                    newStartMs = decision.newStartMs,
                    newEndMs = decision.newEndMs,
                    newTitle = decision.newTitle,
                    programUid = decision.programUid,
                    nowMs = nowSec * 1000L,
                    armFutureAlarm = { rec ->
                        armedAlarms[rec.id] = rec.startMs
                        ScheduleAlarmOutcome(scheduled = true, exact = true)
                    },
                )
                assertEquals(RecordingScheduler.RetimeOutcome.Retimed, outcome)
            },
        )
        assertEquals(1, evalLater.retimedCount)
        assertEquals(0, evalLater.scheduledCount)
        val updatedLater = dao.find(initialRec.id)!!
        assertEquals(laterStartSec * 1000L, updatedLater.startMs)
        assertEquals(3L, updatedLater.alarmRevision)
        assertEquals(3L, updatedLater.appliedAlarmRevision)
        assertEquals(laterStartSec * 1000L, armedAlarms[initialRec.id])
    }

    @Test
    fun d07_foregroundRetimeHandlesSelfOverlapBlocksOtherOverlapRespectsUserOverrideAndIsWiredOnAndroidDvrPlatform() =
        runBlocking {
            val dao = InMemoryRecordingDao()
            val nowMs = 1_800_000_000_000L
            val rec1 = Recording(
                id = "rec-fg-1",
                channelId = "ch-1",
                sourceId = "src-1",
                channelTitle = "Sports HD",
                groupKey = "Sports",
                feedKey = "sports-1",
                title = "Big Game",
                startMs = nowMs + 3_600_000L,
                endMs = nowMs + 7_200_000L,
                status = Recording.SCHEDULED,
                autoRuleId = "rule-1",
                programUid = "uid-game-1",
                alarmRevision = 1L,
                appliedAlarmRevision = 1L,
            )
            val rec2 = rec1.copy(
                id = "rec-fg-2",
                title = "Postgame",
                startMs = nowMs + 10_800_000L,
                endMs = nowMs + 14_400_000L,
                programUid = "uid-post-1",
            )
            val manualRec = rec1.copy(
                id = "rec-fg-override",
                channelId = "ch-2",
                title = "Manual Show",
                userOverridden = true,
            )
            dao.insert(rec1)
            dao.insert(rec2)
            dao.insert(manualRec)

            val armedTimes = LinkedHashMap<String, Long>()

            // 1. Overlapping shift against itself succeeds cleanly.
            val selfOverlapOutcome = RecordingScheduler.retimeScheduledRecordingWithDao(
                dao = dao,
                runInWriteTx = { it() },
                recordingId = rec1.id,
                newStartMs = nowMs + 2_400_000L,
                newEndMs = nowMs + 6_000_000L,
                newTitle = "Big Game (Early)",
                programUid = "uid-game-1",
                nowMs = nowMs,
                armFutureAlarm = { r ->
                    armedTimes[r.id] = r.startMs
                    ScheduleAlarmOutcome(scheduled = true, exact = true)
                },
            )
            assertEquals(RecordingScheduler.RetimeOutcome.Retimed, selfOverlapOutcome)
            assertEquals(nowMs + 2_400_000L, dao.find(rec1.id)!!.startMs)
            assertEquals(2L, dao.find(rec1.id)!!.alarmRevision)
            assertEquals(2L, dao.find(rec1.id)!!.appliedAlarmRevision)
            assertEquals(nowMs + 2_400_000L, armedTimes[rec1.id])

            // 2. Overlap against a DIFFERENT recording on the same channel is still rejected as Skipped.
            val otherOverlapOutcome = RecordingScheduler.retimeScheduledRecordingWithDao(
                dao = dao,
                runInWriteTx = { it() },
                recordingId = rec1.id,
                newStartMs = rec2.startMs - 600_000L,
                newEndMs = rec2.startMs + 1_800_000L,
                newTitle = "Colliding Game",
                programUid = "uid-game-1",
                nowMs = nowMs,
                armFutureAlarm = { ScheduleAlarmOutcome(scheduled = true, exact = true) },
            )
            assertTrue(
                "Retime colliding with a distinct same-channel booking must be Skipped",
                otherOverlapOutcome is RecordingScheduler.RetimeOutcome.Skipped,
            )
            assertEquals(2L, dao.find(rec1.id)!!.alarmRevision)

            // 2b. Account quota overflow on a different channel is rejected as Skipped("connection_overlap").
            val quotaOtherRec = rec1.copy(
                id = "rec-fg-quota-other",
                channelId = "ch-quota-other",
                startMs = nowMs + 20_000_000L,
                endMs = nowMs + 23_600_000L,
                programUid = "uid-quota-other",
            )
            dao.insert(quotaOtherRec)
            val quotaExceeded = RecordingScheduler.retimeScheduledRecordingWithDao(
                dao = dao,
                runInWriteTx = { it() },
                recordingId = rec1.id,
                newStartMs = quotaOtherRec.startMs,
                newEndMs = quotaOtherRec.endMs,
                newTitle = "Quota Collision",
                programUid = "uid-game-1",
                nowMs = nowMs,
                accountGroup = { "acct-1" },
                quotaForSource = { ProviderQuota("acct-1", 1) },
                armFutureAlarm = { ScheduleAlarmOutcome(scheduled = true, exact = true) },
            )
            assertEquals(RecordingScheduler.RetimeOutcome.Skipped("connection_overlap"), quotaExceeded)
            assertEquals(2L, dao.find(rec1.id)!!.alarmRevision)

            // 3. User-overridden booking is NEVER retimed.
            val overrideOutcome = RecordingScheduler.retimeScheduledRecordingWithDao(
                dao = dao,
                runInWriteTx = { it() },
                recordingId = manualRec.id,
                newStartMs = nowMs + 1_800_000L,
                newEndMs = nowMs + 5_400_000L,
                newTitle = "Should Not Change",
                programUid = "uid-manual",
                nowMs = nowMs,
                armFutureAlarm = { ScheduleAlarmOutcome(scheduled = true, exact = true) },
            )
            assertTrue(
                "userOverridden=true recording must return Skipped",
                overrideOutcome is RecordingScheduler.RetimeOutcome.Skipped,
            )
            assertEquals(manualRec.startMs, dao.find(manualRec.id)!!.startMs)
            assertEquals(1L, dao.find(manualRec.id)!!.alarmRevision)

            // 4. Invoke real AndroidDvrPlatform.retimeAutoDvrRecording (no reflection) with DVR disabled -> Skipped maps to false.
            val prefs = InMemorySharedPreferences()
            prefs.edit().putBoolean(ModulePreferenceKeys.PREF_MODULE_DVR, false).apply()
            val ctx = PrefsContext(prefs)
            val platform = AndroidDvrPlatform(app = ctx, prefs = prefs, isAppForegroundProvider = { true })
            val disabledResult = platform.retimeAutoDvrRecording(
                recordingId = rec1.id,
                newStartMs = nowMs + 2_400_000L,
                newEndMs = nowMs + 6_000_000L,
                newTitle = "Big Game (Early)",
                programUid = "uid-game-1",
            )
            assertFalse("Disabled DVR must return Skipped -> false", disabledResult)
        }

    @Test
    fun d05_inexactAlarmFailureIsNotSwallowedKeepsRecoveryPendingAndLeavesAppliedAlarmRevisionBehind() = runBlocking {
        // 1. rearmWithFallback propagates inexact alarm exceptions instead of swallowing them.
        val failureOutcome = RecordingScheduler.rearmWithFallback(
            hasExactAccess = { false },
            exact = { error("Exact alarm unavailable") },
            inexact = { throw SecurityException("OEM alarm quota exceeded") },
        )
        assertFalse(failureOutcome.scheduled)
        assertFalse(failureOutcome.exact)
        assertTrue(failureOutcome.error is SecurityException)

        // 2. Partial failure on booking 2 of 3 during reconcile keeps recovery pending and leaves appliedAlarmRevision < alarmRevision.
        val prefs = InMemorySharedPreferences()
        val ctx = PrefsContext(prefs)
        val dao = InMemoryRecordingDao()
        val nowMs = 1_800_000_000_000L

        val bookings = (1..3).map { idx ->
            Recording(
                id = "rec-d05-$idx",
                channelId = "ch-$idx",
                sourceId = "src-1",
                channelTitle = "Channel $idx",
                groupKey = "News",
                feedKey = "feed-$idx",
                title = "Show $idx",
                startMs = nowMs + idx * 3_600_000L,
                endMs = nowMs + (idx + 1) * 3_600_000L,
                status = Recording.SCHEDULED,
                alarmRevision = 2L,
                appliedAlarmRevision = 1L,
            )
        }
        bookings.forEach { dao.insert(it) }
        RecordingScheduler.markNeedsRecordingReconcile(ctx, Intent.ACTION_BOOT_COMPLETED)

        val (allArmedAttempt1, _) = RecordingScheduler.reconcileFutureAlarmsWithDao(
            pendingItems = dao.pending(),
            dao = dao,
            systemAction = Intent.ACTION_BOOT_COMPLETED,
            nowMs = nowMs,
            rearmFuture = { rec ->
                if (rec.id == "rec-d05-2") {
                    RecordingScheduler.rearmWithFallback(
                        hasExactAccess = { false },
                        exact = { error("no exact") },
                        inexact = { throw IllegalStateException("inexact failed for booking 2") },
                    )
                } else {
                    RecordingScheduler.rearmWithFallback(
                        hasExactAccess = { false },
                        exact = { error("no exact") },
                        inexact = { /* armed */ },
                    )
                }
            },
        )
        assertFalse("Failure on booking 2 of 3 must report partial failure", allArmedAttempt1)
        if (!allArmedAttempt1) {
            RecordingScheduler.markNeedsRecordingReconcile(ctx, Intent.ACTION_BOOT_COMPLETED)
        } else {
            RecordingScheduler.clearNeedsRecordingReconcile(ctx)
        }
        assertEquals(
            "Durable recovery marker must stay pending after partial alarm failure",
            Intent.ACTION_BOOT_COMPLETED,
            RecordingScheduler.readPendingReconcileAction(ctx),
        )
        assertEquals(2L, dao.find("rec-d05-1")!!.appliedAlarmRevision)
        assertEquals("Failed booking 2 must keep appliedAlarmRevision < alarmRevision", 1L, dao.find("rec-d05-2")!!.appliedAlarmRevision)
        assertEquals(2L, dao.find("rec-d05-3")!!.appliedAlarmRevision)
        assertEquals(listOf("rec-d05-2"), dao.pendingUnappliedAlarms().map { it.id })

        // 3. Retime with failing inexact alarm keeps Room revision incremented but leaves appliedAlarmRevision behind & marks recovery pending.
        var alarmFailureMarked = false
        val retimeFailed = RecordingScheduler.retimeScheduledRecordingWithDao(
            dao = dao,
            runInWriteTx = { it() },
            recordingId = "rec-d05-1",
            newStartMs = nowMs + 1_800_000L,
            newEndMs = nowMs + 5_400_000L,
            newTitle = "Show 1 Shifted",
            programUid = "uid-1",
            nowMs = nowMs,
            armFutureAlarm = {
                RecordingScheduler.rearmWithFallback(
                    hasExactAccess = { false },
                    exact = { error("no exact") },
                    inexact = { throw SecurityException("denied") },
                )
            },
            onAlarmFailure = {
                alarmFailureMarked = true
                RecordingScheduler.markNeedsRecordingReconcile(ctx)
            },
        )
        assertTrue(retimeFailed is RecordingScheduler.RetimeOutcome.AlarmFailed)
        assertTrue(alarmFailureMarked)
        val afterFailedRetime = dao.find("rec-d05-1")!!
        assertEquals(3L, afterFailedRetime.alarmRevision)
        assertEquals(2L, afterFailedRetime.appliedAlarmRevision)
        assertTrue(afterFailedRetime.appliedAlarmRevision < afterFailedRetime.alarmRevision)

        // 3b. End-only trim preserves alarmRevision; rollbackNeighborTrimsWithDao uses committed revision & propagates alarm failure.
        val endTrimRec = dao.find("rec-d05-3")!!
        assertEquals(1, dao.updateScheduledEndAndPadding(endTrimRec.id, endTrimRec.startMs, endTrimRec.endMs - 300_000L, 0, 0))
        assertEquals(endTrimRec.alarmRevision, dao.find(endTrimRec.id)!!.alarmRevision)

        val origSnapshot = dao.find("rec-d05-2")!!
        dao.updateScheduledWindow(origSnapshot.id, origSnapshot.startMs + 600_000L, origSnapshot.endMs, 0, 0)
        var rollbackFailure = false
        RecordingScheduler.rollbackNeighborTrimsWithDao(
            dao = dao,
            priorTrimSnapshots = listOf(origSnapshot),
            trimmedStartChangedIds = setOf(origSnapshot.id),
            nowMs = nowMs,
            rearmRestored = { restored ->
                assertEquals(origSnapshot.alarmRevision + 2L, restored.alarmRevision)
                ScheduleAlarmOutcome(scheduled = false, exact = false, error = SecurityException("denied"))
            },
            onAlarmFailure = { rollbackFailure = true },
        )
        assertTrue("Rollback alarm failure must propagate to onAlarmFailure", rollbackFailure)

        // 4. Subsequent reconcile retry where all bookings arm clears recovery and brings appliedAlarmRevision up to date.
        val (allArmedAttempt2, _) = RecordingScheduler.reconcileFutureAlarmsWithDao(
            pendingItems = dao.pending(),
            dao = dao,
            systemAction = null,
            nowMs = nowMs,
            rearmFuture = { ScheduleAlarmOutcome(scheduled = true, exact = true) },
        )
        assertTrue(allArmedAttempt2)
        RecordingScheduler.clearNeedsRecordingReconcile(ctx)
        assertNull(RecordingScheduler.readPendingReconcileAction(ctx))
        assertTrue(dao.pendingUnappliedAlarms().isEmpty())
        assertEquals(3L, dao.find("rec-d05-1")!!.appliedAlarmRevision)
        assertEquals(4L, dao.find("rec-d05-2")!!.appliedAlarmRevision)
    }
}
