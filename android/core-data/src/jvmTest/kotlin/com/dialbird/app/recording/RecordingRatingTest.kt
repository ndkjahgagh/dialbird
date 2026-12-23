package com.dialbird.app.recording

import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.execSQL
import com.dialbird.app.data.config.ParentRules
import com.dialbird.app.data.config.ParentalGate
import com.dialbird.app.data.db.AutoDvrRuleEntity
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.EpgProgramEntity
import com.dialbird.app.vod.OfflineDownloadMetadataCodec
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The guide rating saved with a recording, and the adult flag saved with a download. */
class RecordingRatingTest {
    private val tvPg = ParentRules(enabled = true, unlocked = false, maxRating = "TV-PG", blockAdult = false)

    private val channel = ChannelEntity(
        channelId = "ch-1",
        sourceId = "src-1",
        streamRef = "https://cdn.example/1.ts",
        tvgIdLower = "one",
        title = "Channel One",
        bucket = "News",
    )

    private fun recording(rating: String) = Recording(
        id = "r1", channelId = channel.channelId, sourceId = channel.sourceId, channelTitle = channel.title,
        groupKey = "News", feedKey = "one", title = "Show", startMs = 1_000L, endMs = 2_000L, contentRating = rating,
    )

    @Test
    fun strictestRatingIsRefusedWheneverOneOfTheRatingsIs() {
        assertEquals("", ParentalGate.strictestRating(listOf(null, "", " ")))
        assertEquals("TV-MA", ParentalGate.strictestRating(listOf("TV-G", null, "TV-MA", "TV-PG")))
        val sets = listOf(
            listOf("TV-G", "TV-MA"), listOf("TV-G", "UNKNOWN-TIER"), listOf("XXX", "TV-G"),
            listOf("XXX", "UNKNOWN-TIER"), listOf("TV-PG", "TV-G"),
        )
        val rules = listOf(tvPg, tvPg.copy(maxRating = "R"), tvPg.copy(maxRating = null, blockAdult = true))
        for (ratings in sets) for (rule in rules) {
            assertEquals(
                ratings.all { ParentalGate.allowsEpgProgramRating(it, rule) },
                ParentalGate.allowsEpgProgramRating(ParentalGate.strictestRating(ratings), rule),
                "$ratings under $rule",
            )
        }
    }

    @Test
    fun maximumRatingHidesARecordingWithAStricterGuideRating() {
        val channels = mapOf(channel.channelId to channel)
        assertFalse(ParentalGate.allowsRecording(recording("TV-MA"), channels, tvPg))
        assertTrue(ParentalGate.allowsRecording(recording("TV-MA"), channels, tvPg.copy(unlocked = true)))
        assertTrue(ParentalGate.allowsRecording(recording("TV-PG"), channels, tvPg))
        assertTrue(ParentalGate.allowsRecording(recording(""), channels, tvPg))
    }

    @Test
    fun migration16To17KeepsRecordingsAndLeavesTheirRatingBlank() {
        val schema = File("schemas/com.dialbird.app.data.db.DialbirdDatabase/16.json").readText()
        val table = Json.parseToJsonElement(schema).jsonObject["database"]!!.jsonObject["entities"]!!.jsonArray
            .first { it.jsonObject["tableName"]!!.jsonPrimitive.content == "recordings" }.jsonObject
        BundledSQLiteDriver().open(":memory:").use { db ->
            db.execSQL(table["createSql"]!!.jsonPrimitive.content.replace("\${TABLE_NAME}", "recordings"))
            db.execSQL(
                "INSERT INTO recordings (id, channelId, sourceId, channelTitle, groupKey, feedKey, title, startMs, endMs, status, detail) " +
                    "VALUES ('r1', 'ch-1', 'src-1', 'One', 'News', 'one', 'Show', 1, 2, 'COMPLETE', '')",
            )
            DialbirdDatabase.MIGRATION_16_17.migrate(db)
            db.prepare("SELECT title, contentRating FROM recordings WHERE id = 'r1'").use {
                assertTrue(it.step())
                assertEquals("Show", it.getText(0))
                assertEquals("", it.getText(1))
            }
        }
    }

    private suspend fun scheduled(rule: AutoDvrRuleEntity, programs: List<EpgProgramEntity>, nowSec: Long): List<Recording> {
        val saved = mutableListOf<Recording>()
        AutoDvrRuleEvaluator.evaluateAndSchedule(
            rules = listOf(rule),
            upcomingPrograms = programs,
            channels = listOf(channel),
            existingRecordings = emptyList(),
            nowSec = nowSec,
            scheduleFn = { item, _, _ -> saved += item },
        )
        return saved
    }

    private fun program(startSec: Long, endSec: Long, title: String, rating: String) = EpgProgramEntity(
        sourceId = "src-1", tvgIdLower = "one", startEpochSec = startSec, endEpochSec = endSec, title = title, contentRating = rating,
    )

    @Test
    fun automaticRecordingsKeepTheGuideRatingOfTheirWindow() = runTest {
        val nowSec = 1_700_000_000L
        val keyword = AutoDvrRuleEntity(id = "k", label = "Late", ruleType = AutoDvrRuleTypes.KEYWORD, matchQuery = "Late Show")
        val programs = listOf(
            program(nowSec + 3_600L, nowSec + 7_200L, "Late Show", "TV-MA"),
            program(nowSec + 7_200L, nowSec + 10_800L, "Morning News", "TV-G"),
        )
        assertEquals(listOf("TV-MA"), scheduled(keyword, programs, nowSec).map { it.contentRating })

        // A recurring slot follows the clock, so its rating comes from whatever is on at that time.
        val recurring = AutoDvrRuleEntity(
            id = "w", label = "Slot", ruleType = AutoDvrRuleTypes.RECURRING, matchQuery = "", channelId = channel.channelId,
            recurrenceRule = "WEEKLY:1", recurrenceStartMinutes = 600, recurrenceDurationMinutes = 60,
        )
        val slots = scheduled(recurring, listOf(program(nowSec, nowSec + 9L * 86_400L, "Marathon", "TV-14")), nowSec)
        assertTrue(slots.isNotEmpty())
        assertTrue(slots.all { it.contentRating == "TV-14" })
    }

    @Test
    fun sharedRecordingIndexCarriesTheRating() {
        val entry = SharedNasRecordingEntry(
            id = "abcdef01-2345-6789-abcd-ef0123456789",
            title = "Show",
            channelTitle = "One",
            startMs = 1_700_000_000_000L,
            endMs = 1_700_003_600_000L,
            status = Recording.COMPLETE,
            fileName = "Show.ts",
            contentRating = "TV-MA",
        )
        fun plan(local: List<Recording>, remote: SharedNasRecordingEntry) = SmbSharedDvrIndex.planRemoteUpserts(
            localRecordings = local,
            index = requireNotNull(SmbSharedDvrIndex.decodeIndex(SmbSharedDvrIndex.encodeIndex(SharedNasDvrIndex(entries = listOf(remote))))),
            subdir = "Dialbird",
            smbTargetId = "target-1",
            nowMs = 1_700_004_000_000L,
        )
        val imported = plan(emptyList(), entry).single()
        assertEquals("TV-MA", imported.contentRating)
        // A device that publishes no rating must not clear the known one.
        assertTrue(plan(listOf(imported), entry.copy(contentRating = "")).isEmpty())
        assertEquals("TV-MA", plan(listOf(imported.copy(contentRating = "")), entry).single().contentRating)
    }

    @Test
    fun downloadMetadataKeepsTheAdultFlag() {
        val saved = OfflineDownloadMetadataCodec.encode(contentRating = "PG", serverIdentity = "srv", isAdult = true)
        assertTrue(OfflineDownloadMetadataCodec.decode(saved).isAdult)
        val old = """{"v":1,"markers":[],"contentRating":"PG","ratingKnown":true,"serverIdentity":"srv","userIdentity":"u"}"""
        assertFalse(OfflineDownloadMetadataCodec.decode(old).isAdult)
        assertEquals(
            OfflineDownloadMetadataCodec.decode(old).copy(isAdult = true),
            OfflineDownloadMetadataCodec.decode(OfflineDownloadMetadataCodec.withAdultFlag(old)),
        )
        assertFalse(OfflineDownloadMetadataCodec.decode("[]").isAdult)
    }
}
