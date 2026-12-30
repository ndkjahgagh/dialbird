package audit

import com.dialbird.app.data.db.AutoDvrRuleEntity
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.ClassificationMode
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.EpgProgramEntity
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.db.SourceType
import com.dialbird.app.data.db.runInWriteTransaction
import com.dialbird.app.recording.AutoDvrRuleEvaluator
import com.dialbird.app.recording.AutoDvrRuleTypes
import com.dialbird.app.recording.Recording
import com.dialbird.app.recording.RecordingDetailCodes
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import java.nio.file.Files

class AuditAutoDvrRetrievalTest {
    private val dir = Files.createTempDirectory("dialbird-auto-dvr-").toFile()
    private val db = DialbirdDatabase.buildJvmDatabase(dir.resolve("epg.db"))
    private val source = PlaylistSourceEntity(
        id = "s", name = "Station", sourceType = SourceType.M3U_PLAYLIST.name,
        classificationMode = ClassificationMode.RAW_PROVIDER_SMART_FILTER.name,
    )
    private val sources = mapOf(source.id to source)
    private val channels = (1..501).map {
        ChannelEntity(
            channelId = "ch$it", sourceId = source.id, tvgIdLower = "t$it",
            title = "Channel $it", streamRef = "https://example.test/$it.ts",
        )
    }
    private val episode = EpgProgramEntity(
        sourceId = source.id, tvgIdLower = "t1", title = "Concert", startEpochSec = 100L, endEpochSec = 1200L,
    )

    @Test
    fun disabledRuleCannotBookAfterPlanning() = runBlocking {
        val candidate = rule("Concert")
        db.autoDvrRuleDao().upsert(candidate)
        val result = AutoDvrRuleEvaluator.evaluateAndSchedule(
            rules = listOf(candidate), upcomingPrograms = listOf(episode), channels = channels.take(1),
            existingRecordings = emptyList(), nowSec = 0L, guideDb = db, persistedRules = setOf(candidate),
            scheduleWithTrimsFn = { item, _, _, _ ->
                db.autoDvrRuleDao().setEnabled(candidate.id, false)
                db.runInWriteTransaction {
                    com.dialbird.app.recording.requireCurrentAutoDvrRule(db)
                    db.recordingDao().insert(item)
                }
            },
        )
        assertEquals(1, result.skippedCount)
        assertEquals(0, result.failedCount)
        assertEquals(false, db.autoDvrRuleDao().getAll().single().enabled)
        assertEquals(0, db.recordingDao().getAll().size)
    }

    @Test
    fun transientBookingFailureRemainsRetryableUntilCommittedOnce() = runBlocking {
        val candidate = rule("Concert")
        db.autoDvrRuleDao().upsert(candidate)
        suspend fun attempt(error: Exception? = null) = AutoDvrRuleEvaluator.evaluateAndSchedule(
            rules = listOf(candidate), upcomingPrograms = listOf(episode), channels = channels.take(1),
            existingRecordings = db.recordingDao().getAll(), nowSec = 0L,
            guideDb = db, persistedRules = setOf(candidate),
            scheduleWithTrimsFn = { item, _, _, _ ->
                if (error != null) throw error
                db.recordingDao().insert(item)
            },
        )
        assertEquals(0, attempt(IllegalArgumentException("duplicate window")).failedCount)
        assertEquals(1, attempt(IllegalStateException("storage unavailable")).failedCount)
        assertEquals(1, attempt().scheduledCount)
        assertEquals(0, attempt().scheduledCount)
        assertEquals(1, db.recordingDao().getAll().size)
    }

    @Before
    fun seed() {
        runBlocking {
            db.runInWriteTransaction {
                db.playlistSourceDao().upsert(source)
                db.channelDao().insertBatch(channels)
            }
        }
    }

    @Test
    fun userStopBlocksReschedulingButTechnicalFailureIsRetryable() {
        val failed = Recording(
            channelId = "ch1", sourceId = source.id, channelTitle = "Channel 1", groupKey = "", feedKey = "",
            title = episode.title, startMs = 100_000L, endMs = 1_200_000L, status = Recording.FAILED,
        )
        fun count(code: String) = AutoDvrRuleEvaluator.planNewProgramsToSchedule(
            listOf(rule("Concert")), listOf(episode), channels, listOf(failed.copy(detailCode = code)), 0L,
        ).candidates.size
        assertEquals(1, count(RecordingDetailCodes.STREAM_ERROR))
        assertEquals(0, count(RecordingDetailCodes.STOPPED_BY_USER))
    }

    @Test
    fun followRulesIgnoreDescriptionHitsDuringRetrievalAndPlanning() = runBlocking {
        val unrelated = episode.copy(title = "News", subtitle = "Concert", description = "Concert")
        db.epgProgramDao().insertBatch(listOf(unrelated))
        val keyword = rule("Concert")
        val follow = keyword.copy(id = "follow_1")
        assertEquals(1, load(keyword).first.size)
        assertEquals(0, load(follow).first.size)
        assertEquals(0, AutoDvrRuleEvaluator.planNewProgramsToSchedule(
            listOf(follow), listOf(unrelated), channels, emptyList(), 0L,
        ).candidates.size)
    }

    @After
    fun cleanup() {
        db.close()
        dir.deleteRecursively()
    }

    private fun rule(term: String, type: String = AutoDvrRuleTypes.KEYWORD) =
        AutoDvrRuleEntity(id = "r", label = term, ruleType = type, matchQuery = term)

    private suspend fun load(rule: AutoDvrRuleEntity, eligible: List<ChannelEntity> = channels) =
        AutoDvrRuleEvaluator.loadBoundedProgramsAndWinners(
            db, listOf(rule), eligible, emptyMap(), sources, sources, emptyMap(), 0L, 2000L,
        )

    @Test
    fun sameTimePageBoundaryPreservesAllRows() = runBlocking {
        val data = channels.map { episode.copy(tvgIdLower = it.tvgIdLower) }
        db.epgProgramDao().insertBatch(data)
        for (type in listOf(AutoDvrRuleTypes.KEYWORD, AutoDvrRuleTypes.TEAM)) {
            val fetched = load(rule("Concert", type)).first
            assertEquals(501, fetched.size)
            assertEquals(data.map { it.tvgIdLower }, fetched.map { it.tvgIdLower })
        }
    }

    @Test
    fun overlappingAutoDvrPages() = runBlocking {
        val data = channels.mapIndexed { index, ch ->
            episode.copy(
                tvgIdLower = ch.tvgIdLower, title = "News ${index + 1}",
                startEpochSec = if (index == 500) 200 else 100, endEpochSec = if (index == 500) 400 else 1200,
            )
        }
        db.epgProgramDao().insertBatch(data)
        assertEquals(501, db.epgProgramDao().searchProgramsForAutoDvrFts("news*", 0L, 2000L, 550).size)
        val eligible = channels.takeLast(1)
        val rule = rule("News")
        fun plan(rows: List<EpgProgramEntity>) = AutoDvrRuleEvaluator.planNewProgramsToSchedule(
            listOf(rule), rows, eligible, emptyList(), 0L,
        ).candidates.map { it.title }
        assertEquals(listOf("News 501"), plan(data))
        assertEquals(listOf("News 501"), plan(load(rule, eligible).first))
    }

    @Test
    fun unrelatedExactHitMustNotHideKeywordMatch() = runBlocking {
        val rule = rule("Night")
        suspend fun schedule(): List<String> {
            val (rows, winners) = load(rule)
            return AutoDvrRuleEvaluator.planNewProgramsToSchedule(
                listOf(rule), rows, channels, emptyList(), 0L, winningSourceByChannelId = winners,
            ).candidates.map { it.title }
        }
        db.epgProgramDao().insertBatch(listOf(episode.copy(title = "Midnight")))
        assertEquals(listOf("Midnight"), schedule())
        db.epgProgramDao().insertBatch(listOf(episode.copy(tvgIdLower = "other", title = "Night News")))
        assertEquals(listOf("Midnight"), schedule())
        db.epgProgramDao().insertBatch(listOf(episode.copy(startEpochSec = 1300, endEpochSec = 1800, category = "Night")))
        assertEquals(listOf("Midnight"), schedule())
    }

    @Test
    fun punctuationInDescriptionIsFound() = runBlocking {
        db.epgProgramDao().insertBatch(listOf(episode.copy(description = "Featuring AC/DC at Café [A]*? 100%_")))
        for (query in listOf("AC/DC", "CAFÉ", "[A]*?", "100%_")) {
            assertEquals(listOf("Concert"), load(rule(query)).first.map { it.title })
        }
        assertEquals(0, load(rule("C*f?")).first.size)
    }

    @Test
    fun earlierUnavailableChannelsDoNotExhaustTheKeywordBudget() = runBlocking {
        checkKeywordBudget(available = false, newOnly = false)
    }

    @Test
    fun earlierRerunsDoNotExhaustTheNewOnlyKeywordBudget() = runBlocking {
        checkKeywordBudget(available = true, newOnly = true)
    }

    private suspend fun checkKeywordBudget(available: Boolean, newOnly: Boolean) {
        val hits = (1..2000).map {
            episode.copy(
                tvgIdLower = if (available) "t1" else "unavailable",
                title = "Contest $it", isPreviouslyShown = newOnly,
            )
        }
        db.epgProgramDao().insertBatch(hits + episode.copy(title = "Test", startEpochSec = 200L))
        val rule = rule("test").copy(newOnly = newOnly)
        val (rows, winners) = load(rule)
        assertEquals(listOf("Test"), rows.map { it.title })
        val plan = AutoDvrRuleEvaluator.planNewProgramsToSchedule(
            listOf(rule), rows, channels, emptyList(), 0L, winningSourceByChannelId = winners,
        )
        assertEquals(listOf("Test"), plan.candidates.map { it.title })
    }

    @Test
    fun fixedOverlapWindowIncludesEarlierStartsAndCapsEachTerm() = runBlocking {
        db.epgProgramDao().insertBatch((1..2001).map { episode.copy(title = "Concert $it", startEpochSec = -1) })
        val results = load(rule("Concert")).first
        assertEquals(2000, results.size)
        assertEquals("Concert 2000", results.last().title)
    }
}
