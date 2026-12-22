package com.dialbird.app

import com.dialbird.app.data.db.ClassificationMode
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.EpgProgramEntity
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.db.SourceType
import com.dialbird.app.data.db.searchWinningProgramsLikeStreamed
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class WaveP21BDataTest {

    @Test
    fun m195_streamedLikeUsesTvgIndexFindsInfixAndEscapesWildcards() = runBlocking {
        val tmpDir = Files.createTempDirectory("dialbird-p21b-m195-").toFile()
        val db = DialbirdDatabase.buildJvmDatabase(File(tmpDir, "test.db"))
        try {
            db.playlistSourceDao().upsert(
                PlaylistSourceEntity(
                    id = "s1",
                    name = "Primary",
                    sourceType = SourceType.M3U_PLAYLIST.name,
                    classificationMode = ClassificationMode.entries.first().name,
                    priority = 1,
                    enabled = true,
                ),
            )
            db.playlistSourceDao().upsert(
                PlaylistSourceEntity(
                    id = "s2",
                    name = "Secondary",
                    sourceType = SourceType.M3U_PLAYLIST.name,
                    classificationMode = ClassificationMode.entries.first().name,
                    priority = 2,
                    enabled = true,
                ),
            )
            db.epgProgramDao().insertBatch(
                listOf(
                    EpgProgramEntity(
                        sourceId = "s1",
                        tvgIdLower = "espn.us",
                        startEpochSec = 1_000L,
                        endEpochSec = 5_000L,
                        title = "Monday Night Football",
                        subtitle = "Texans at Chiefs",
                        description = "Live 100% action",
                        iconUrl = "https://cdn.example.com/icon.png",
                        normBlob = "monday night football texans chiefs",
                        catchupId = "cid_1",
                    ),
                    EpgProgramEntity(
                        sourceId = "s2",
                        tvgIdLower = "espn.us",
                        startEpochSec = 1_000L,
                        endEpochSec = 5_000L,
                        title = "Other Source Football",
                    ),
                    EpgProgramEntity(
                        sourceId = "s1", tvgIdLower = "espn.us", startEpochSec = 6_000L, endEpochSec = 8_000L,
                        title = "1000 miles", description = "1000 miles",
                    ),
                    EpgProgramEntity(
                        sourceId = "s1",
                        tvgIdLower = "espn.us",
                        startEpochSec = 100L,
                        endEpochSec = 200L,
                        title = "Expired Football",
                    ),
                ),
            )

            val infixHits = ArrayList<EpgProgramEntity>()
            db.searchWinningProgramsLikeStreamed(
                query = "ball",
                sourceId = "s1",
                tvgIdsLower = listOf("espn.us"),
                minEndSec = 500L,
            ) { infixHits.add(it) }
            assertEquals(1, infixHits.size)
            assertEquals("Monday Night Football", infixHits.first().title)
            assertEquals("cid_1", infixHits.first().catchupId)

            val escapedHits = ArrayList<EpgProgramEntity>()
            db.searchWinningProgramsLikeStreamed(
                query = "100%",
                sourceId = "s1",
                tvgIdsLower = listOf("espn.us"),
                minEndSec = 500L,
            ) { escapedHits.add(it) }
            assertEquals(1, escapedHits.size)
            assertEquals("Monday Night Football", escapedHits.first().title)

            val slimRows = db.epgProgramDao().getSlimProgramsForTvgsInWindow(
                tvgIdsLower = listOf("espn.us"),
                windowStartSec = 500L,
                windowEndSec = 6_000L,
            )
            val s1Slim = slimRows.first { it.sourceId == "s1" }
            assertEquals("Monday Night Football", s1Slim.title)
            assertEquals("cid_1", s1Slim.catchupId)
            assertEquals("", s1Slim.description)
            assertEquals("", s1Slim.iconUrl)
            assertEquals("", s1Slim.normBlob)

            val sportsSlimRows = db.epgProgramDao().getSportsMatchProgramsForTvgsInWindow(
                tvgIdsLower = listOf("espn.us"),
                windowStartSec = 500L,
                windowEndSec = 6_000L,
            )
            val s1Sports = sportsSlimRows.first { it.sourceId == "s1" }
            assertEquals("", s1Sports.description)
            assertEquals("", s1Sports.iconUrl)
            assertTrue(s1Sports.normBlob.contains("texans"))
        } finally {
            db.close()
            tmpDir.deleteRecursively()
        }
    }
}
