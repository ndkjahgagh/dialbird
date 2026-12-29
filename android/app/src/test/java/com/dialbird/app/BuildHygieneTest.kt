package com.dialbird.app

import com.dialbird.app.testing.DialbirdGlobalStateRule
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

/**
 * Guards build-hygiene invariants that live outside Kotlin sources: the shipped font licence,
 * the pinned + checksummed Gradle wrapper, R8 rules, release/candidate/ABI-split shipping guards,
 * network security config pins, and manifest predictive-back/deep-link wiring.
 */
class BuildHygieneTest {

    private val appDir: File = DialbirdGlobalStateRule.resolveAppDir()
    private val androidDir: File = DialbirdGlobalStateRule.resolveAndroidDir()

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
    fun gradleWrapperIsPinnedChecksummedAndUsesHttps() {
        val props = File(androidDir, "gradle/wrapper/gradle-wrapper.properties")
        assertTrue("gradle-wrapper.properties missing", props.isFile)
        val text = props.readText()
        assertTrue(text.contains("gradle-9.9.4-bin.zip"))
        assertTrue("Gradle wrapper must use https://", Regex("""(?m)^distributionUrl=https\\?://""").containsMatchIn(text))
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
            "-keep class * extends androidx.room.RoomDatabase { *; }",
            "-keep class com.dialbird.app.**.*_Impl { *; }",
            "-keep @androidx.room.Entity class * { *; }",
            "-keep @androidx.room.Dao interface * { *; }",
            "-keep,includedescriptorclasses class com.dialbird.app.**\$\$serializer { *; }",
            "-keep class * implements kotlinx.serialization.internal.GeneratedSerializer { *; }",
            "-keep class io.github.peerless2012.ass.** { *; }",
        )
        blanket.forEach { assertFalse("Blanket keep reintroduced: $it", it in rules) }
    }

    @Test
    fun buildScriptGuardsAbiSplitAndCandidateShippingTasksAgainstUnintendedCustomSeed() {
        val gradleFile = File(appDir, "build.gradle.kts")
        assertTrue("app/build.gradle.kts missing", gradleFile.isFile)
        val text = gradleFile.readText()
        assertTrue("Expected pattern-based release shipping task matcher", text.contains("fun isReleaseShippingTask("))
        assertTrue("Expected pattern-based candidate shipping task matcher", text.contains("fun isCandidateShippingTask("))
        assertTrue("Expected AGP androidComponents.onVariants wiring for release", text.contains("selector().withBuildType(\"release\")"))
        assertTrue("Expected AGP androidComponents.onVariants wiring for candidate", text.contains("selector().withBuildType(\"candidate\")"))
        assertTrue("Expected verifyNoUnintendedCustomSeed guard task", text.contains("verifyNoUnintendedCustomSeed"))
        assertTrue("Expected verifyReleaseBuildConfig guard task", text.contains("verifyReleaseBuildConfig"))
        assertFalse("Exact-name-only releaseShippingTaskNames allowlist must not return", text.contains("releaseShippingTaskNames"))
    }

    @Test
    fun networkSecurityConfigPinsCloudApiDomainsToHttpsOnly() {
        val nscFile = File(appDir, "src/main/res/xml/network_security_config.xml")
        assertTrue("network_security_config.xml missing", nscFile.isFile)
        val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(nscFile)
        val configs = doc.getElementsByTagName("domain-config")
        val httpsOnlyDomains = mutableSetOf<String>()
        for (i in 0 until configs.length) {
            val el = configs.item(i) as org.w3c.dom.Element
            if (el.getAttribute("cleartextTrafficPermitted") == "false") {
                val domains = el.getElementsByTagName("domain")
                for (j in 0 until domains.length) {
                    httpsOnlyDomains += domains.item(j).textContent.trim().lowercase()
                }
            }
        }
        for (required in listOf("espn.com", "espncdn.com", "plex.tv", "themoviedb.org", "introdb.app", "github.com", "api.github.com", "dialbird.pages.dev")) {
            assertTrue("Expected cleartextTrafficPermitted=\"false\" pin for $required", required in httpsOnlyDomains)
        }
    }

    @Test
    fun manifestEnablesPredictiveBackAndRegistersOfflineVodDeepLink() {
        val manifest = File(appDir, "src/main/AndroidManifest.xml").readText()
        assertTrue(
            "Expected android:enableOnBackInvokedCallback=\"true\" for targetSdk 36 (APP-P2-8)",
            manifest.contains("android:enableOnBackInvokedCallback=\"true\""),
        )
        assertTrue(
            "Expected dialbird://offline_vod intent-filter data declaration (APP-P1-13)",
            manifest.contains("android:host=\"offline_vod\""),
        )
    }
}
