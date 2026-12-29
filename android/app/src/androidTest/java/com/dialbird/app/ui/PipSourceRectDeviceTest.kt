package com.dialbird.app.ui

import android.content.pm.PackageManager
import android.graphics.Rect
import android.os.Build
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.dialbird.app.MainActivity
import com.dialbird.app.PipWindowController
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Verifies Dialbird's [PipWindowController] sourceRectHint application, clearing, and PiP transition guards. */
@RunWith(AndroidJUnit4::class)
class PipSourceRectDeviceTest {
    @get:Rule val restorePreferences = RestoreDialbirdPreferencesRule()

    private fun assertAppliedSourceRect(
        controller: PipWindowController,
        expected: Rect,
        step: String,
    ) {
        val params = controller.lastAppliedPipParams
        assertNotNull("$step: expected PipWindowController to apply PictureInPictureParams", params)
        assertEquals(
            "$step: expected PipWindowController lastAppliedSourceRectHint to equal $expected",
            expected,
            controller.lastAppliedSourceRectHint,
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            assertEquals(
                "$step: expected PictureInPictureParams.sourceRectHint to equal $expected",
                expected,
                params!!.sourceRectHint,
            )
        }
    }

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
                // 1. Live video bounds apply directly to PictureInPictureParams.sourceRectHint.
                scenario.onActivity {
                    val activeController = checkNotNull(controller)
                    activeController.onVideoBoundsChanged(videoRect)
                    assertAppliedSourceRect(activeController, videoRect, "live video bounds")
                }

                // 2. Clearing bounds (null) replaces AOSP's sticky sourceRectHint with full window bounds.
                scenario.onActivity {
                    val activeController = checkNotNull(controller)
                    activeController.onVideoBoundsChanged(null)
                    assertAppliedSourceRect(activeController, fullBounds, "null bounds clear")
                }

                // 3. Re-applying valid bounds and then passing an empty Rect() also replaces stale hint with full bounds.
                scenario.onActivity {
                    val activeController = checkNotNull(controller)
                    activeController.onVideoBoundsChanged(videoRect)
                    assertAppliedSourceRect(activeController, videoRect, "re-applied video bounds")

                    activeController.onVideoBoundsChanged(Rect())
                    assertAppliedSourceRect(activeController, fullBounds, "empty rect clear")
                }

                // 4. Shrinking non-null bounds reported while already in PiP must be ignored, while null invalidates on exit.
                scenario.onActivity { activity ->
                    val activeController = checkNotNull(controller)
                    activeController.onVideoBoundsChanged(videoRect)
                    assertAppliedSourceRect(activeController, videoRect, "pre-PiP video bounds")
                    val paramsBeforePipShrink = checkNotNull(activeController.lastAppliedPipParams)

                    vm.setInPictureInPictureMode(true)
                    activeController.onVideoBoundsChanged(shrinkingRect)
                    assertSame(
                        "Non-null shrinking bounds during PiP must not re-apply PictureInPictureParams",
                        paramsBeforePipShrink,
                        activeController.lastAppliedPipParams,
                    )
                    assertAppliedSourceRect(activeController, videoRect, "shrinking bounds ignored during PiP")

                    // Disposal (null) during PiP clears stale video bounds; exiting PiP pushes full window bounds.
                    activeController.onVideoBoundsChanged(null)
                    activeController.onPictureInPictureModeChanged(
                        isInPictureInPictureMode = false,
                        newConfig = activity.resources.configuration,
                    )
                    assertAppliedSourceRect(activeController, fullBounds, "post-PiP exit restores full window bounds")
                }
            } finally {
                scenario.onActivity {
                    vm.setInPictureInPictureMode(false)
                    controller?.onVideoBoundsChanged(null)
                }
            }
        }
    }
}
