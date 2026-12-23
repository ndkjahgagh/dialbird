package com.dialbird.app.data

import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.EpgProgramEntity
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.db.runWithDeferredFtsRebuild
import com.dialbird.app.data.db.storedProgramsInWindow
import com.dialbird.app.data.db.toStaging
import com.dialbird.app.data.ingest.GuideFeedKeys
import com.dialbird.app.data.ingest.XmltvStreamParser
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import okio.Buffer
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertNull

class GuideFeedCorrectionTest {
    @Test fun identityIgnoresRotationAndFeedOrder() {
        val a = "https://guide.example/xml?feed=north&username=old&password=before"
        val b = "https://guide.example/xml?feed=south"
        val c = "https://guide.example/xml?password=after&username=new&feed=north"
        val first = GuideFeedKeys.forSource("s", listOf(a, b))
        val next = GuideFeedKeys.forSource("s", listOf(b, c))
        assertEquals(first[a], next[c])
        assertEquals(first[b], next[b])
        assertNotEquals(first[a], first[b])
        assertNotEquals(first[a], GuideFeedKeys.forSource("other", listOf(a))[a])
    }

    @Test fun correctedIntervalsReplaceOnceAndKeepUncoveredRows() = runBlocking {
        val db = DialbirdDatabase.buildJvmInMemoryDatabase()
        try {
            db.playlistSourceDao().upsert(PlaylistSourceEntity("s", "Source", "M3U_PLAYLIST", "CURATED_PASSTHROUGH"))
            val dao = db.epgProgramDao()
            fun row(title: String, start: Long, end: Long, key: Long = 1L) =
                EpgProgramEntity(sourceId = "s", tvgIdLower = "shared", startEpochSec = start,
                    endEpochSec = end, title = title, feedKey = key)
            suspend fun titles() = db.storedProgramsInWindow(0, 5000).map { it.title }
            dao.insertBatch(listOf(row("Old", 10, 1000), row("Gap", 1000, 1500),
                row("Other feed", 1500, 1800, 2L), row("Later", 1800, 2300)))
            suspend fun publish() = dao.commitStagingProgramsPreservingUnrefreshed(
                "stage", "s", 0, 5000, listOf(2L, 1L),
                partialRefresh = true, refreshedBodyKeys = listOf(1L),
            )
            suspend fun stage(row: EpgProgramEntity) = dao.insertStagingBatch(listOf(row.toStaging("stage")))
            stage(row("Corrected", 10, 1000))
            db.runWithDeferredFtsRebuild(deferEpgFts = true) { publish() }
            assertEquals(listOf("Corrected", "Gap", "Other feed", "Later"), titles())
            stage(row("Corrected", 310, 1000))
            assertFailsWith<CancellationException> {
                db.runWithDeferredFtsRebuild(deferEpgFts = true) {
                    publish()
                    throw CancellationException("cancel before publication")
                }
            }
            assertEquals(10L, db.storedProgramsInWindow(0, 5000).first().startEpochSec)
            assertEquals(4, db.runWithDeferredFtsRebuild(deferEpgFts = true) { publish() })
            stage(row("Later new", 1800, 2200))
            assertEquals(4, db.runWithDeferredFtsRebuild(deferEpgFts = true) { publish() })
            assertEquals(listOf("Corrected", "Gap", "Other feed", "Later new"), titles())
            assertEquals(310L, dao.searchProgramsForAutoDvrFtsRaw("Corrected", 0, 5000).single().startEpochSec)
            assertEquals(1, dao.searchWinningProgramsFtsPage("Corrected", "s", listOf("shared"), 0, 0, 10).size)
            assertEquals(0, dao.searchProgramsForAutoDvrFtsRaw("Old", 0, 5000).size)
        } finally { db.close() }
    }

    @Test fun partialRefreshKeepsLegacyRowsTheNewFeedDoesNotCover() = runBlocking {
        val db = DialbirdDatabase.buildJvmInMemoryDatabase()
        try {
            db.playlistSourceDao().upsert(PlaylistSourceEntity("s", "Source", "M3U_PLAYLIST", "CURATED_PASSTHROUGH"))
            val dao = db.epgProgramDao()
            val old = EpgProgramEntity(sourceId = "s", tvgIdLower = "shared", startEpochSec = 100,
                endEpochSec = 200, title = "Legacy")
            val staged = old.copy(feedKey = 1, title = "Corrected", startEpochSec = 110).toStaging("stage")
            dao.insertBatch(listOf(old, old.copy(title = "Corrected", startEpochSec = 110),
                old.copy(startEpochSec = 20, endEpochSec = 110)))
            dao.insertStagingBatch(listOf(staged))
            suspend fun publish(partial: Boolean) = dao.commitStagingProgramsPreservingUnrefreshed(
                "stage", "s", 0, 5000, listOf(1L, 2L), partialRefresh = partial, refreshedBodyKeys = listOf(1L),
            )
            assertEquals(2, publish(true))
            assertEquals(listOf(0L, 1L), db.storedProgramsInWindow(0, 5000).map { it.feedKey })
            dao.insertStagingBatch(listOf(staged))
            assertEquals(1, publish(false))
            assertEquals("Corrected", db.storedProgramsInWindow(0, 5000).single().title)
        } finally { db.close() }
    }

    @Test fun stagedCatchupIdsAreInvisibleBeforePublication() = runBlocking {
        val rows = mutableListOf<EpgProgramEntity>()
        val stats = XmltvStreamParser.parseAndStreamBatchesAsync(
            source = Buffer().writeUtf8("""<tv><programme channel="test" start="20260101000000 +0000" stop="20260101010000 +0000" catchup-id="event-1"><title>Show</title></programme></tv>"""),
            sourceId = "isolation__staging_feed", activeTvgIdsLower = setOf("test"),
            windowStartEpochSec = 0, windowEndEpochSec = 2_000_000_000L, deferCatchupPublication = true,
        ) { rows.addAll(it) }
        val published = rows.single().copy(sourceId = "isolation", feedKey = 43)
        try {
            assertNull(StreamUrlResolver.resolveProgrammeCatchupId(published.copy(feedKey = 0)))
            StreamUrlResolver.publishProgrammeIds("isolation", mapOf(43L to stats.catchupIdsByProgramKey))
            assertEquals("event-1", StreamUrlResolver.resolveProgrammeCatchupId(published))
            assertNull(StreamUrlResolver.resolveProgrammeCatchupId(published.copy(feedKey = 44)))
            StreamUrlResolver.publishProgrammeIds("isolation", mapOf(43L to emptyMap()))
            assertNull(StreamUrlResolver.resolveProgrammeCatchupId(published))
        } finally {
            StreamUrlResolver.publishProgrammeIds("isolation", emptyMap())
        }
    }
}
