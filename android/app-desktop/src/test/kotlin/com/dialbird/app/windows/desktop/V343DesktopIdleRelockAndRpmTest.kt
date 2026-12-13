package com.dialbird.app.windows.desktop

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/** D-20 inactivity re-lock wiring and Linux RPM dependency normalization (review follow-ups). */
class V343DesktopIdleRelockAndRpmTest {

    private fun moduleFile(relative: String): File =
        listOf(File(relative), File("app-desktop/$relative")).first { it.isFile }

    private val desktopMain: String by lazy {
        moduleFile("src/main/kotlin/com/dialbird/app/windows/desktop/DesktopMain.kt").readText()
    }

    private val buildScript: String by lazy { moduleFile("build.gradle.kts").readText() }

    @Test
    fun idleRelockTimerRelocksThroughTheStoreAndTracksInputInEveryWindow() {
        val block = desktopMain.substringAfter("val lastUserActivityMs").substringBefore("// Focused-window Win32 WH_KEYBOARD hook")
        assertTrue("activity comes from an app-wide AWT listener", "toolkit.addAWTEventListener(" in block)
        assertTrue("listener is removed on dispose", "toolkit.removeAWTEventListener(activityListener)" in block)
        assertTrue(
            "only video that is playing holds the timer off (paused / failed players still re-lock)",
            "val idleRelockVideoPlaying = ParentalIdleRelockPolicy.isVideoPlaying(uiState)" in block,
        )
        assertTrue(
            "timer restarts when the setting, unlock state or playing state changes",
            "LaunchedEffect(uiState.parentalIdleRelockMinutes, idleRelockUnlocked, idleRelockVideoPlaying)" in block,
        )
        assertTrue("the cursor's playback signal no longer drives the re-lock", "isPlaybackActiveForCursor" !in block)
        // The countdown itself is ParentalIdleRelockPolicy.runTimer, tested under virtual time in core-vm.
        assertTrue("ParentalIdleRelockPolicy.runTimer(" in block)
        assertTrue("playbackActive = idleRelockVideoPlaying" in block)
        assertTrue("relock = store::relockOnHostDeactivated" in block)
        assertTrue("monotonic clock, immune to wall-clock changes", "monotonicNowMs()" in block)
        assertTrue("private fun monotonicNowMs(): Long = System.nanoTime() / 1_000_000L" in desktopMain)
    }

    @Test
    fun rpmPackagesGetTheSameDependencyNormalizationAsDeb() {
        assertTrue("TargetFormat.Deb -> Triple(\"--deb-depends\", \"--normalize-deb\", \"deb\")" in buildScript)
        assertTrue("TargetFormat.Rpm -> Triple(\"--rpm-requires\", \"--normalize-rpm\", \"rpm\")" in buildScript)
        assertTrue("listOf(\"--linux-package-deps\", runLinuxNativeClosure(dependsFlag).single())" in buildScript)
        assertTrue("runLinuxNativeClosure(normalizeFlag, pkg.absolutePath)" in buildScript)
        val script = listOf(File("../scripts/linux-native-closure.py"), File("scripts/linux-native-closure.py"))
            .first { it.isFile }
            .readText()
        assertTrue("options.add_argument(\"--rpm-requires\", action=\"store_true\")" in script)
        assertTrue("options.add_argument(\"--normalize-rpm\", type=Path, metavar=\"RPM\")" in script)
    }
}
