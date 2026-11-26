package com.dialbird.app

import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.sports.SportsConfigLoader
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class CatalogUpgradeTest {
    @Test
    fun reseedingRepairsSavedTeamAndPreservesSelection() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val loader = SportsConfigLoader(context)
        val db = Room.inMemoryDatabaseBuilder(context, DialbirdDatabase::class.java).build()
        try {
            val texas = loader.loadBundledConfig().myTeams.single { it.key == "ncaa:texas" }
            val old = texas.copy(leagues = texas.leagues.filter { it.leagueKey != "cfb" })
            db.myTeamDao().upsert(loader.configToEntity(old, sortOrder = 32, defaultEnabled = true))
            loader.ensureTeamsSeeded(db)
            loader.ensureTeamsSeeded(db)
            val saved = db.myTeamDao().getEnabled().single()
            assertEquals(texas.key, saved.teamKey)
            assertEquals(32, saved.sortOrder)
            assertTrue(loader.entityToConfig(saved).leagues.any { it.leagueKey == "cfb" })
        } finally {
            db.close()
        }
    }
}
