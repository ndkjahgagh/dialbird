package audit

import com.dialbird.app.data.db.AutoDvrRuleEntity
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.runInWriteTransaction
import com.dialbird.app.recording.AutoDvrRuleEvaluator
import com.dialbird.app.recording.AutoDvrRuleTypes
import kotlinx.coroutines.runBlocking
import kotlinx.datetime.TimeZone
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import kotlin.time.Instant

class AutoDvrRuleEditAuditTest {
    private val db = DialbirdDatabase.buildJvmInMemoryDatabase()
    private val dao = db.autoDvrRuleDao()
    private val rule = AutoDvrRuleEntity(
        id = "r", label = "Before", ruleType = AutoDvrRuleTypes.KEYWORD, matchQuery = "News",
        newOnly = true, recurrenceRule = "DAILY", recurrenceStartMinutes = 360, recurrenceDurationMinutes = 30,
    )

    @After
    fun cleanup() = db.close()

    @Test
    fun ruleLabelEditPreservesRecurrence() = runBlocking {
        dao.upsert(rule)
        assertEquals(1, dao.updateRule(
            rule.id, "After", rule.ruleType, rule.matchQuery, rule.channelId, rule.prePaddingMinutes, rule.postPaddingMinutes,
        ))
        assertEquals(rule.copy(label = "After"), dao.getAll().single())
        dao.updateRule("r", "After", rule.ruleType, "News", null, 0, 0, newOnly = false, recurrenceRule = "")
        val updated = dao.getAll().single()
        assertEquals(false, updated.newOnly)
        assertEquals("", updated.recurrenceRule)
        assertEquals(360, updated.recurrenceStartMinutes)
    }

    @Test
    fun recurringRuleKeepsItsChannelAndOvernightBookingAfterRename() = runBlocking {
        val recurring = rule.copy(
            ruleType = AutoDvrRuleTypes.RECURRING, channelId = "ch", recurrenceRule = "WEEKLY:1",
            recurrenceStartMinutes = 23 * 60 + 30, recurrenceDurationMinutes = 120,
        )
        dao.upsert(recurring)
        dao.updateRule(
            "r", "After", recurring.ruleType, "News", null, recurring.prePaddingMinutes, recurring.postPaddingMinutes,
        )
        val saved = dao.getAll().single()
        assertEquals(recurring.copy(label = "After"), saved)
        val channel = ChannelEntity(channelId = "ch", sourceId = "s", title = "Channel", streamRef = "https://example.test/1.ts")
        val now = Instant.parse("2026-12-22T00:15:00Z").epochSeconds
        val booking = AutoDvrRuleEvaluator.planNewProgramsToSchedule(
            listOf(saved), emptyList(), listOf(channel), emptyList(), now, maxPerRule = 1,
        ).candidates.single()
        assertEquals("After", booking.title)
        assertEquals("ch", booking.channel.channelId)
        assertEquals(7200L, booking.endEpochSec - booking.startEpochSec)
        val start = Instant.parse("2026-12-21T23:30:00Z").epochSeconds
        val end = start + 7200L
        fun today(at: Long) = AutoDvrRuleEvaluator.expandRecurringOccurrencesUtc(
            saved, at, horizonDays = 0, timeZone = TimeZone.UTC,
        )
        assertEquals(listOf(start to end), today(now))
        assertTrue(today(end).isEmpty())
    }

    @Test
    fun interruptedTransactionControl() = runBlocking {
        dao.upsert(rule)
        var threw = false
        try {
            db.runInWriteTransaction {
                dao.deleteById(rule.id)
                throw IOException("simulated interrupted write")
            }
        } catch (_: IOException) {
            threw = true
        }
        assertTrue("Expected interrupted write transaction to propagate IOException", threw)
        assertEquals(rule, dao.getAll().single())
    }
}
