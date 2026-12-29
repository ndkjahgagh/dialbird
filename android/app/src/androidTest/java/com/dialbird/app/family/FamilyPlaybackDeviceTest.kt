package com.dialbird.app.family

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.dialbird.app.R
import com.dialbird.app.ui.theme.DialbirdAppTheme
import java.io.File
import java.util.zip.ZipFile
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class FamilyPlaybackDeviceTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun zeroDurationFailureKeepsProgressFiniteAndBackReachable() {
        val clip = File.createTempFile("family-zero-", ".mp4", rule.activity.cacheDir)
        val visible = mutableStateOf(true)
        val failure = rule.activity.getString(R.string.family_lib_error)
        val back = rule.activity.getString(R.string.family_lib_back)
        try {
            rule.setContent {
                DialbirdAppTheme {
                    if (visible.value) FamilyPlayer(FamilyClip(0, 0, clip)) { visible.value = false }
                }
            }
            rule.waitUntil(timeoutMillis = 10_000L) {
                rule.onAllNodesWithText(failure).fetchSemanticsNodes().isNotEmpty()
            }
            rule.onNodeWithText(failure).assertIsDisplayed()
            val progress = rule.onNode(SemanticsMatcher.keyIsDefined(SemanticsProperties.ProgressBarRangeInfo))
                .fetchSemanticsNode().config[SemanticsProperties.ProgressBarRangeInfo]
            assertTrue(progress.current.isFinite() && progress.current == 0f)
            rule.onNodeWithText(back).assertIsDisplayed().assertIsFocused()
            rule.runOnUiThread { rule.activity.onBackPressedDispatcher.onBackPressed() }
            rule.waitUntil { !visible.value }
            rule.onNodeWithText(failure).assertDoesNotExist()
        } finally {
            rule.runOnUiThread { visible.value = false }
            rule.waitForIdle()
            clip.delete()
        }
    }

    @Test
    fun approvedLocalClipPausesAcrossStopAndRetainsTransportOrderInRtl() {
        val activity = rule.activity
        val clip = File.createTempFile("offline-test-", ".mp4", activity.cacheDir)
        val show = mutableStateOf(true)
        try {
            ZipFile(activity.applicationInfo.sourceDir).use { apk ->
                val entry = apk.entries().asSequence().single { it.name.endsWith("/files/dialbird-demo.mp4") }
                apk.getInputStream(entry).use { source -> clip.outputStream().use { source.copyTo(it) } }
            }
            val pause = activity.getString(R.string.family_lib_pause)
            val play = activity.getString(R.string.family_lib_play)
            val rewind = activity.getString(R.string.family_lib_rewind)
            val forward = activity.getString(R.string.family_lib_forward)
            val back = activity.getString(R.string.family_lib_back)
            fun awaitAction(label: String) {
                rule.waitUntil(timeoutMillis = 8_000L) {
                    rule.onAllNodesWithContentDescription(label).fetchSemanticsNodes().isNotEmpty()
                }
                rule.onNodeWithContentDescription(label).assertIsDisplayed()
            }
            rule.setContent {
                DialbirdAppTheme {
                    CompositionLocalProvider(
                        LocalLayoutDirection provides LayoutDirection.Rtl,
                        LocalDensity provides Density(LocalDensity.current.density, 2f),
                    ) {
                        Box(Modifier.size(320.dp, 480.dp)) {
                            if (show.value) FamilyPlayer(FamilyClip(0, 15, clip)) { show.value = false }
                        }
                    }
                }
            }
            awaitAction(pause)
            rule.onNodeWithContentDescription(pause).performClick()
            awaitAction(play)
            val left = rule.onNodeWithContentDescription(rewind).assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            val right = rule.onNodeWithContentDescription(forward).assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            assertTrue("Rewind must stay left of forward", left.right <= right.left)
            rule.onNodeWithContentDescription(rewind).performClick()
            rule.activityRule.scenario.moveToState(Lifecycle.State.CREATED)
            rule.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
            rule.waitUntil(timeoutMillis = 8_000L) {
                rule.onAllNodes(hasContentDescription(forward) and isEnabled()).fetchSemanticsNodes().isNotEmpty()
            }
            awaitAction(play)
            rule.onNodeWithContentDescription(play).performClick()
            awaitAction(pause)
            rule.onNodeWithText(back).assertIsDisplayed().performClick()
            rule.waitUntil { !show.value }
        } finally {
            rule.runOnUiThread { show.value = false }
            rule.waitForIdle()
            clip.delete()
        }
    }
}
