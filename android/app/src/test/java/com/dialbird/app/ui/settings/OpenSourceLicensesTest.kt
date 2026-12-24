package com.dialbird.app.ui.settings

import com.dialbird.app.testing.DialbirdGlobalStateRule
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class OpenSourceLicensesTest {

    private val appDir: File = DialbirdGlobalStateRule.resolveAppDir()

    @Test
    fun everyLicenceTextAssetShips() {
        for (path in OpenSourceLicenses.textAssets()) {
            val f = File(appDir, "src/main/assets/$path")
            assertTrue("missing licence asset $path", f.isFile && f.length() > 200)
        }
    }

    @Test
    fun licenceAssetsContainTheExpectedLicences() {
        fun text(lic: OssLicense) = File(appDir, "src/main/assets/${lic.assetPath}").readText()
        assertTrue(text(OssLicense.APACHE_2).contains("Apache License") && text(OssLicense.APACHE_2).contains("Version 2.0, January 2004"))
        // The build leaves the libraries' own copies out of the APK, so this one has to be complete.
        assertTrue(text(OssLicense.APACHE_2).trimEnd().endsWith("END OF TERMS AND CONDITIONS"))
        assertTrue(text(OssLicense.LGPL_2_1).contains("GNU LESSER GENERAL PUBLIC LICENSE") && text(OssLicense.LGPL_2_1).contains("Version 2.1"))
        assertTrue(text(OssLicense.LGPL_3).contains("GNU LESSER GENERAL PUBLIC LICENSE") && text(OssLicense.LGPL_3).contains("Version 3"))
        assertTrue(text(OssLicense.OFL_1_1).contains("SIL OPEN FONT LICENSE Version 1.1"))
        val notices = File(appDir, "src/main/assets/${OpenSourceLicenses.NOTICES_ASSET}").readText()
        for (needle in listOf("MIT License", "BSD 3-Clause", "0BSD", "Bouncy Castle", "libmpv", "FFmpeg", "IBM Plex Sans", "androidx/media")) {
            assertTrue("notices should mention $needle", notices.contains(needle))
        }
    }

    @Test
    fun listsTheFontAndTheMainLibraries() {
        val names = OpenSourceLicenses.components.map { it.name }
        for (needle in listOf("IBM Plex Sans", "Media3", "OkHttp", "Room", "Coil", "ZXing", "Gson", "SMBJ", "kotlinx.coroutines", "libmpv", "FFmpeg", "libdovi", "libass")) {
            assertTrue("$needle missing from the licences screen", names.any { it.contains(needle) })
        }
        assertEquals(OssLicense.OFL_1_1, OpenSourceLicenses.components.first { it.name == "IBM Plex Sans" }.license)
        assertEquals(OssLicense.LGPL_3, OpenSourceLicenses.components.first { it.name.contains("FFmpeg 9.0.1") }.license)
        assertEquals(OssLicense.LGPL_2_1, OpenSourceLicenses.components.first { it.name.contains("libmpv") }.license)
        assertTrue("No GPL components permitted in release APK", OpenSourceLicenses.components.none {
            it.license == OssLicense.GPL_2_CPE ||
                it.license.displayName.startsWith("GPL", ignoreCase = true) ||
                it.license.displayName.startsWith("GNU General Public", ignoreCase = true)
        })
    }

    @Test
    fun groupingCoversEveryComponentOnceAndNoticesComeLast() {
        val grouped = OpenSourceLicenses.byLicense()
        assertEquals(OpenSourceLicenses.components.size, grouped.sumOf { it.second.size })
        assertEquals(OpenSourceLicenses.NOTICES_ASSET, OpenSourceLicenses.textAssets().last())
        assertEquals(OpenSourceLicenses.textAssets().size, OpenSourceLicenses.textAssets().distinct().size)
    }
}
