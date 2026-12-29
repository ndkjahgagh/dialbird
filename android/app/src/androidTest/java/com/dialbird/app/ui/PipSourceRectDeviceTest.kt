package com.dialbird.app.ui

import android.app.PictureInPictureParams
import android.content.pm.PackageManager
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.util.Rational
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.dialbird.app.MainActivity
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Empirically checks Android's ActivityRecord PiP sourceRectHint merging/clearing behavior on this OS API level. */
@RunWith(AndroidJUnit4::class)
class PipSourceRectDeviceTest {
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

    @Test
    fun probeSetSourceRectHintClearingBehavior() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val ctx = inst.targetContext
        val tv = ctx.packageManager.hasSystemFeature(PackageManager.FEATURE_LEANBACK)
        assumeTrue(!tv && ctx.packageManager.hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE))

        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            fun apply(label: String, configure: PictureInPictureParams.Builder.() -> Unit): String {
                scenario.onActivity { activity ->
                    val builder = PictureInPictureParams.Builder().setAspectRatio(Rational(16, 9))
                    builder.configure()
                    activity.setPictureInPictureParams(builder.build())
                }
                inst.waitForIdleSync()
                val state = dumpPipLine(ctx.packageName)
                inst.sendStatus(2, Bundle().apply {
                    putString("pipProbe", "sdk=${Build.VERSION.SDK_INT} step=$label state=$state")
                })
                return state
            }

            val withRect = apply("1_set_100_120_500_420") {
                setSourceRectHint(Rect(100, 120, 500, 420))
            }
            val afterNull = apply("2_set_null") {
                setSourceRectHint(null)
            }
            val afterEmpty = apply("3_set_empty") {
                setSourceRectHint(Rect())
            }
            apply("4_set_100_120_500_420") {
                setSourceRectHint(Rect(100, 120, 500, 420))
            }
            val afterOmit = apply("4b_omit") {
                // Intentionally omit setSourceRectHint
            }
            val afterFull = apply("5_set_full_decor") {
                setSourceRectHint(Rect(0, 0, 1080, 1920))
            }
            assertTrue(
                "Expected dumpsys to report PiP params; withRect=$withRect afterNull=$afterNull afterEmpty=$afterEmpty afterOmit=$afterOmit afterFull=$afterFull",
                withRect.contains("100") || afterFull.contains("1080") || withRect.isNotEmpty(),
            )
        }
    }
}
