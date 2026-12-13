package com.dialbird.app

import android.app.Application
import androidx.lifecycle.SavedStateHandle
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.dialbird.app.data.config.InMemoryPreferencesStore
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.vm.core.AndroidStorePlatformHost
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class CatalogUpgradeTest {
    @Test
    fun reseedingRepairsSavedTeamAndPreservesSelection() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        // The seed marker belongs to this database. A prior app launch may have seeded
        // the installed catalog already, so never read or update the app's marker here.
        val seedKey = "sports_teams_seeded_version"
        val prefs = InMemoryPreferencesStore()
        prefs.edit { putInt(seedKey, BuildConfig.VERSION_CODE - 1) }
        val host = AndroidStorePlatformHost(context.applicationContext as Application, SavedStateHandle())
        val loader = host.createSportsConfigLoader(prefs)
        val db = Room.inMemoryDatabaseBuilder(context, DialbirdDatabase::class.java).build()
        try {
            val texas = loader.loadBundledConfig().myTeams.single { it.key == "ncaa:texas" }
            val old = texas.copy(leagues = texas.leagues.filter { it.leagueKey != "cfb" })
            db.myTeamDao().upsert(loader.configToEntity(old, sortOrder = 32, defaultEnabled = true))
            loader.ensureTeamsSeeded(db)
            assertEquals(BuildConfig.VERSION_CODE, prefs.getInt(seedKey))

            // A second startup at this version must respect a subsequent user deletion.
            val removed = db.myTeamDao().getAll().first { !it.enabled }.teamKey
            db.myTeamDao().deleteByKey(removed)
            host.createSportsConfigLoader(prefs).ensureTeamsSeeded(db)
            assertFalse(removed in db.myTeamDao().getAllKeys())
            val saved = db.myTeamDao().getEnabled().single()
            assertEquals(texas.key, saved.teamKey)
            assertEquals(32, saved.sortOrder)
            assertTrue(loader.entityToConfig(saved).leagues.any { it.leagueKey == "cfb" })
        } finally {
            db.close()
        }
    }
}
