package com.dialbird.app

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Guards build-hygiene invariants that live outside Kotlin sources: the shipped font licence,
 * the pinned + checksummed Gradle wrapper, and R8 rules that must stay narrow.
 * Unit tests run with the :app module directory as the working directory.
 */
class BuildHygieneTest {

    private val appDir: File = File(System.getProperty("user.dir") ?: ".").let { dir ->
        if (File(dir, "src/main").isDirectory) dir else File(dir, "app")
    }
    private val androidDir: File = appDir.parentFile ?: appDir

    @Test
    fun ibmPlexSansFontsShipWithTheirOflLicence() {
        val sharedFontDir = File(androidDir, "shared-ui/src/commonMain/composeResources/font")
        val appFontDir = File(appDir, "src/main/res/font")
        val ships = listOf(sharedFontDir, appFontDir).any { dir ->
            dir.listFiles()?.any { it.name.startsWith("plex_sans_") } == true
        }
        assertTrue("Expected bundled plex_sans_* fonts in shared-ui composeResources/font", ships)
        val licence = File(appDir, "src/main/assets/licenses/OFL-IBM-Plex-Sans.txt")
        assertTrue("OFL licence asset missing for bundled IBM Plex Sans fonts", licence.isFile)
        val text = licence.readText()
        assertTrue(text.contains("Copyright © 2017 IBM Corp. with Reserved Font Name \"Plex\""))
        assertTrue(text.contains("SIL OPEN FONT LICENSE Version 1.1"))
    }

    @Test
    fun gradleWrapperIsPinnedAndChecksummed() {
        val props = File(androidDir, "gradle/wrapper/gradle-wrapper.properties")
        assertTrue("gradle-wrapper.properties missing", props.isFile)
        val text = props.readText()
        assertTrue(text.contains("gradle-8.11.1-bin.zip"))
        assertTrue(Regex("""(?m)^distributionSha256Sum=[0-9a-f]{64}\s*$""").containsMatchIn(text))
        assertTrue(File(androidDir, "gradle/wrapper/gradle-wrapper.jar").isFile)
    }

    @Test
    fun proguardRulesAvoidIgnoredOptionsAndBlanketKeeps() {
        val rules = File(appDir, "proguard-rules.pro").readLines()
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("#") }
        assertFalse(rules.any { it.startsWith("-optimizationpasses") })
        val blanket = listOf(
            "-keep class androidx.media3.decoder.** { *; }",
            "-keep class androidx.media3.exoplayer.audio.** { *; }",
            "-keep class com.hierynomus.smbj.** { *; }",
        )
        blanket.forEach { assertFalse("Blanket keep reintroduced: $it", it in rules) }
    }
}
