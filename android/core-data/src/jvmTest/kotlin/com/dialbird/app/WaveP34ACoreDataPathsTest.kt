package com.dialbird.app

import com.dialbird.app.data.desktop.DesktopOs
import com.dialbird.app.data.desktop.DesktopPlatformPaths
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class WaveP34ACoreDataPathsTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun m56_desktopPlatformPaths_decouplesRecordingsAndDownloadsWhenMediaBaseGiven() {
        val localState = tempFolder.newFolder("LocalState")
        val home = tempFolder.newFolder("Home")
        val mediaBase = DesktopPlatformPaths.resolveWindowsVideosDialbirdDir(
            homeDir = home,
            env = { key -> if (key == "USERPROFILE") home.absolutePath else null },
            isPackagedForTest = true,
        )
        val paths = DesktopPlatformPaths(
            os = DesktopOs.WINDOWS,
            isPackaged = true,
            packageFullName = "Dialbird.Test_1.0_x64__abc",
            packageFamilyName = "Dialbird.Test_abc",
            rootDir = localState,
            defaultUserMediaBaseDir = mediaBase,
        )
        assertEquals(File(home, "Videos/Dialbird/Recordings").canonicalFile, paths.recordingsDir.canonicalFile)
        assertEquals(File(home, "Videos/Dialbird/Downloads").canonicalFile, paths.downloadsDir.canonicalFile)
        assertEquals(File(localState, "Cache").canonicalFile, paths.cacheDir.canonicalFile)
    }
}
