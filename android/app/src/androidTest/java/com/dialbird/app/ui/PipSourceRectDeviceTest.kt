package com.dialbird.app.ui

import android.content.pm.PackageManager
import android.graphics.Rect
import android.os.Build
import android.os.ParcelFileDescriptor
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.dialbird.app.MainActivity
import com.dialbird.app.PipWindowController
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Verifies Dialbird's [PipWindowController] sourceRectHint application, clearing, and PiP transition guards. */
@RunWith(AndroidJUnit4::class)
class PipSourceRectDeviceTest {
    @get:Rule val restorePreferences = RestoreDialbirdPreferencesRule()

    private fun dumpPipLine(activityPkg: String): String {
        val inst = InstrumentationRegistry.getInstrumentation()
        val dump = ParcelFileDescriptor.AutoCloseInputStream(
            inst.uiAutomation.executeShellCommand("dumpsys activity activities"),
        ).bufferedReader().use { it.readText() }
        val lines = dump.lines()
        val hit = mutableListOf<String>()
        var inPkg = false
        for (line in lines) {
            if (line.contains("ActivityRecord{") && line.contains(activityPkg)) {
                inPkg = true
            } else if (inPkg && line.contains("ActivityRecord{")) {
                inPkg = false
            }
            if (inPkg && (line.contains("pictureInPicture", ignoreCase = true) ||
                    line.contains("sourceRectHint", ignoreCase = true) ||
                    line.contains("sourceBoundsHint", ignoreCase = true) ||
                    line.contains("mAspectRatio", ignoreCase = true))
            ) {
                hit += line.trim()
            }
        }
        return hit.joinToString(" | ")
    }

    private fun containsRect(dump: String, rect: Rect): Boolean =
        dump.contains(rect.toString()) || dump.contains(rect.toShortString())

    @Test
    fun pipWindowControllerAppliesAndReplacesStaleSourceRectHintWithFullWindowBounds() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val ctx = inst.targetContext
        val tv = ctx.packageManager.hasSystemFeature(PackageManager.FEATURE_LEANBACK)
        assumeTrue(!tv && ctx.packageManager.hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE))

        // Verify Dialbird's pure source-rect decision helper first.
        assertTrue(PipWindowController.shouldUseVideoSourceRect(isRecordingActive = false, videoWidth = 400, videoHeight = 300))
        assertFalse(PipWindowController.shouldUseVideoSourceRect(isRecordingActive = true, videoWidth = 400, videoHeight = 300))
        assertFalse(PipWindowController.shouldUseVideoSourceRect(isRecordingActive = false, videoWidth = 0, videoHeight = 300))
        assertFalse(PipWindowController.shouldUseVideoSourceRect(isRecordingActive = false, videoWidth = 400, videoHeight = 0))

        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            val vm = scenario.enterPlayerForTest()
            var controller: PipWindowController? = null
            val fullBounds = Rect()
            scenario.onActivity { activity ->
                controller = PipWindowController(
                    activity = activity,
                    viewModel = vm,
                    isTvDevice = false,
                    hasPipFeature = true,
                )
                val decor = activity.window?.decorView
                if (decor == null || !decor.getGlobalVisibleRect(fullBounds) || fullBounds.isEmpty) {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                        fullBounds.set(activity.windowManager.currentWindowMetrics.bounds)
                    }
                }
            }
            assertFalse("Expected non-empty host window bounds", fullBounds.isEmpty)

            val videoRect = Rect(100, 120, 500, 420)
            val shrinkingRect = Rect(10, 20, 210, 170)
            try {
                // 1. Live video bounds apply as the PiP sourceRectHint.
                scenario.onActivity { checkNotNull(controller).onVideoBoundsChanged(videoRect) }
                inst.waitForIdleSync()
                val withVideo = dumpPipLine(ctx.packageName)
                assertTrue(
                    "Expected PipWindowController to push live video sourceRectHint $videoRect; dumpsys=$withVideo",
                    containsRect(withVideo, videoRect),
                )

                // 2. Clearing bounds (null) replaces AOSP's sticky sourceRectHint with full window bounds.
                scenario.onActivity { checkNotNull(controller).onVideoBoundsChanged(null) }
                inst.waitForIdleSync()
                val afterClear = dumpPipLine(ctx.packageName)
                assertFalse(
                    "Stale video sourceRectHint $videoRect remained after null clear; dumpsys=$afterClear",
                    containsRect(afterClear, videoRect),
                )
                assertTrue(
                    "Expected full window bounds $fullBounds after null clear; dumpsys=$afterClear",
                    containsRect(afterClear, fullBounds),
                )

                // 3. Re-applying valid bounds and then passing an empty Rect() also replaces stale hint with full bounds.
                scenario.onActivity { checkNotNull(controller).onVideoBoundsChanged(videoRect) }
                inst.waitForIdleSync()
                assertTrue(containsRect(dumpPipLine(ctx.packageName), videoRect))

                scenario.onActivity { checkNotNull(controller).onVideoBoundsChanged(Rect()) }
                inst.waitForIdleSync()
                val afterEmpty = dumpPipLine(ctx.packageName)
                assertFalse(
                    "Stale video sourceRectHint $videoRect remained after empty rect; dumpsys=$afterEmpty",
                    containsRect(afterEmpty, videoRect),
                )
                assertTrue(
                    "Expected full window bounds $fullBounds after empty rect; dumpsys=$afterEmpty",
                    containsRect(afterEmpty, fullBounds),
                )

                // 4. Shrinking non-null bounds reported while already in PiP must be ignored.
                scenario.onActivity {
                    val activeController = checkNotNull(controller)
                    activeController.onVideoBoundsChanged(videoRect)
                    vm.setInPictureInPictureMode(true)
                    activeController.onVideoBoundsChanged(shrinkingRect)
                }
                inst.waitForIdleSync()
                val duringPip = dumpPipLine(ctx.packageName)
                assertFalse(
                    "Non-null shrinking bounds $shrinkingRect must be ignored during PiP; dumpsys=$duringPip",
                    containsRect(duringPip, shrinkingRect),
                )
            } finally {
                scenario.onActivity {
                    vm.setInPictureInPictureMode(false)
                    controller?.onVideoBoundsChanged(null)
                }
            }
        }
    }
}
