package com.dialbird.app.data.db

import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * H26: Verifies multi-word FTS4 MATCH queries against Android's framework SQLite
 * (built without SQLITE_ENABLE_FTS3_PARENTHESIS), ensuring a two-word query matches
 * rows that do NOT contain the literal word "and".
 */
@RunWith(AndroidJUnit4::class)
class FtsSearchDeviceTest {

    @Test
    fun multiWordFtsQueryMatchesProgramWithoutLiteralAnd() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(
            InstrumentationRegistry.getInstrumentation().targetContext,
            DialbirdDatabase::class.java,
        ).build()
        try {
            val nowSec = System.currentTimeMillis() / 1000L
            db.playlistSourceDao().upsert(
                PlaylistSourceEntity(
                    id = "s1",
                    name = "Test Source",
                    sourceType = SourceType.M3U_PLAYLIST.name,
                    classificationMode = ClassificationMode.RAW_PROVIDER_SMART_FILTER.name,
                    enabled = true,
                ),
            )
            db.epgProgramDao().insertBatch(
                listOf(
                    EpgProgramEntity(
                        sourceId = "s1",
                        tvgIdLower = "sports1",
                        startEpochSec = nowSec + 600L,
                        endEpochSec = nowSec + 4200L,
                        title = "Premier League: Arsenal v Chelsea",
                        subtitle = "",
                        description = "Live football coverage",
                        category = "Sports",
                    ),
                    EpgProgramEntity(
                        sourceId = "s1",
                        tvgIdLower = "sports1",
                        startEpochSec = nowSec + 4200L,
                        endEpochSec = nowSec + 7800L,
                        title = "Premier League: Brighton and Hove Albion v Fulham",
                        subtitle = "",
                        description = "Live football coverage",
                        category = "Sports",
                    ),
                ),
            )

            val hits = db.epgProgramDao().searchProgramsForAutoDvrFts(
                ftsQuery = "premier* league*",
                windowStartSec = nowSec,
                windowEndSec = nowSec + 86_400L,
                limit = 20,
            )
            val titles = hits.map { it.title }.toSet()
            assertEquals(2, titles.size)
            assertTrue("Premier League: Arsenal v Chelsea" in titles)
            assertTrue("Premier League: Brighton and Hove Albion v Fulham" in titles)
        } finally {
            db.close()
        }
    }
}
