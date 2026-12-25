package com.dialbird.app.windows.desktop

import com.dialbird.app.DialbirdBuildConstants
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.windows.WindowsPlatformPaths
import com.dialbird.app.data.windows.WindowsPreferencesStore
import com.dialbird.app.sports.SportsConfigLoader
import com.dialbird.app.vm.core.RoomSportsTeamStore
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * D-01 / D-49 / D-50: the desktop host must load the bundled sports/markets config from its classpath
 * (regions, scoreboards, teams, DMA directory) and seed teams with the app version code, instead of the
 * provider-less shared default that left every onboarding/markets/leagues/teams surface empty.
 */
class V343DesktopSportsConfigTest {

    @Test
    fun bundledSportsConfigIsPackagedOnTheDesktopClasspath() {
        val raw = WindowsStorePlatformHost.readBundledSportsConfig()
        assertNotNull("${WindowsStorePlatformHost.SPORTS_CONFIG_RESOURCE} must be on the desktop classpath", raw)
        val bundle = SportsConfigLoader().decodeConfigBundle(raw!!)
        assertEquals(49, bundle.regions.size)
        assertEquals(13, bundle.scoreboards.size)
        assertEquals(166, bundle.myTeams.size)
        assertTrue(bundle.dmaDirectory.isNotEmpty())
    }

    @Test
    fun desktopHostLoaderReturnsTheFullBundleAndSeedsTeamsWithTheAppVersion() = runBlocking {
        val tempDir = Files.createTempDirectory("dialbird-sports-cfg-").toFile()
        val paths = WindowsPlatformPaths.detect(tempDir).ensureDirectories()
        val prefs = WindowsPreferencesStore(paths)
        val db = DialbirdDatabase.buildJvmDatabase(paths.databaseFile)
        try {
            val loader = WindowsStorePlatformHost(paths = paths, prefs = prefs).createSportsConfigLoader(prefs)
            val bundle = loader.loadBundledConfig()
            assertEquals(49, bundle.regions.size)
            assertEquals(13, bundle.scoreboards.size)
            assertEquals(166, bundle.myTeams.size)
            assertTrue("effective DMA directory must not be empty", loader.buildEffectiveDmaDirectory(bundle).isNotEmpty())
            assertTrue(bundle.regions.any { it.key == "BOSTON" && it.callSigns.isNotEmpty() })

            val seeded = RoomSportsTeamStore({ db }, loader).seedTeams()
            assertEquals(166, seeded.myTeams.size)
            assertEquals(166, db.myTeamDao().count())
            assertEquals(DialbirdBuildConstants.VERSION_CODE, prefs.getInt("sports_teams_seeded_version", 0))
        } finally {
            db.close()
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun androidAndAppleSportsConfigCopiesStayIdentical() {
        val android = File("../app/src/main/assets/default_sports_config.json")
        val duplicateApple = File("../../apple/Dialbird/Resources/default_sports_config.json")
        val appleProjectYml = File("../../apple/project.yml")
        assertTrue("missing ${android.absolutePath}", android.isFile)
        assertFalse(
            "apple/Dialbird/Resources/default_sports_config.json should not be duplicated; apple/project.yml single-sources the Android asset",
            duplicateApple.exists(),
        )
        assertTrue("missing ${appleProjectYml.absolutePath}", appleProjectYml.isFile)
        val projectYmlText = appleProjectYml.readText(Charsets.UTF_8)
        assertTrue(
            "apple/project.yml must single-source ../android/app/src/main/assets/default_sports_config.json",
            projectYmlText.contains("../android/app/src/main/assets/default_sports_config.json"),
        )
        val packaged = WindowsStorePlatformHost.readBundledSportsConfig()
        assertNotNull(packaged)
        assertFalse(packaged!!.isBlank())
        assertEquals(android.readText(Charsets.UTF_8), packaged)
    }
}
