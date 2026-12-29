package com.dialbird.app.player

import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.PixelCopy
import android.view.SurfaceView
import android.widget.FrameLayout
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.dialbird.app.data.config.ResolvedPlaybackRequest
import com.dialbird.app.player.api.SlotPlaybackConfig
import dev.jdtech.mpv.MPVLib
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Real callback and libmpv handoffs using a local clip. Window PiP is tested separately. */
@RunWith(AndroidJUnit4::class)
class MpvSurfaceLifecycleDeviceTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    private class Target(
        override val mpv: MPVLib,
        override val nativeExecutor: MpvSerialExecutor,
    ) : MpvSurfaceTarget {
        override val slotId = 0
        override val activeVo = "gpu"
        override val aspectMode = VideoAspectMode.FIT
        override var attachedSurfaceView: SurfaceView? = null
        override var surfaceAttachedToMpv = false
        override val nativeSurface = MpvNativeSurfaceState()
        override fun isDisposedOrDestroying() = nativeExecutor.isDisposedOrDestroying
        override fun interruptOutputObservation() = Unit
    }

    @Test
    fun localVideoSurvivesThirtyReplacementsResizesAndStaleReleases() {
        withPlayingSurface(replacements = 30)
    }

    @Test
    fun retiredSurfaceWaitsForDelayedNativeDetachBeforeRemovalReturns() {
        withPlayingSurface(replacements = 30, nativeDelayMs = 20L)
    }

    @Test
    fun unembeddedTextAndStyledCaptionsRenderOnTheNativeSurface() {
        withPlayingSurface(replacements = 0) { executor, mpv, surface ->
            val instrumentation = InstrumentationRegistry.getInstrumentation()
            val cache = instrumentation.targetContext.cacheDir
            val handler = Handler(Looper.getMainLooper())
            val frame = Bitmap.createBitmap(640, 360, Bitmap.Config.ARGB_8888)
            val actual = IntArray(frame.width * frame.height)
            fun capture() {
                val ready = CountDownLatch(1)
                var status = PixelCopy.ERROR_SOURCE_NO_DATA
                PixelCopy.request(surface, frame, { status = it; ready.countDown() }, handler)
                check(ready.await(2, TimeUnit.SECONDS) && status == PixelCopy.SUCCESS)
                frame.getPixels(actual, 0, frame.width, 0, 0, frame.width, frame.height)
            }
            fun waitFor(description: String, condition: () -> Boolean) {
                val deadline = SystemClock.elapsedRealtime() + 8_000
                while (!condition()) {
                    check(SystemClock.elapsedRealtime() < deadline) { description }
                    SystemClock.sleep(50)
                }
            }

            try {
                assertTrue(executor.submit { mpv.setPropertyBoolean("pause", true) })
                waitFor("Video did not pause") { executor.querySync { mpv.getPropertyBoolean("pause") } == true }
                capture()
                val clear = actual.copyOf()
                // Wait for in-flight frames to drain before measuring caption-only changes.
                waitFor("No stable paused video") {
                    SystemClock.sleep(100)
                    capture()
                    actual.contentEquals(clear).also { actual.copyInto(clear) }
                }
                val sample = "Lake  العربية  湖水"
                val formats = mapOf(
                    "srt" to "1\n00:00:00,000 --> 00:02:00,000\n$sample\n\n",
                    "vtt" to "WEBVTT\n\n00:00:00.000 --> 00:02:00.000\n$sample\n\n",
                    "ass" to """
                        [Script Info]
                        ScriptType: v4.00+
                        PlayResX: 640
                        PlayResY: 360
                        [V4+ Styles]
                        Format: Name, Fontname, Fontsize, PrimaryColour, SecondaryColour, OutlineColour, BackColour, Bold, Italic, Underline, StrikeOut, ScaleX, ScaleY, Spacing, Angle, BorderStyle, Outline, Shadow, Alignment, MarginL, MarginR, MarginV, Encoding
                        Style: Default,Roboto,32,&H0000FFFF,&H000000FF,&H00000000,&H80000000,0,0,0,0,100,100,0,0,1,2,0,2,10,10,15,1
                        [Events]
                        Format: Layer, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text
                        Dialogue: 0,0:00:00.00,0:02:00.00,Default,,0,0,0,,$sample
                    """.trimIndent() + "\n",
                )
                fun render(extension: String, body: String, cue: String): IntArray {
                    val sub = File.createTempFile("fixture-", ".$extension", cache)
                    try {
                        sub.writeText(body.replace(sample, cue))
                        assertTrue(executor.submit { mpv.command(arrayOf("sub-add", sub.absolutePath, "select")) })
                        waitFor("$extension track did not publish Arabic and CJK text") {
                            val text = executor.querySync { mpv.getPropertyString("sub-text") }.orEmpty()
                            cue.split("  ").all { text.contains(it) }
                        }
                        waitFor("$extension cue did not reach video") {
                            capture()
                            (actual.size / 2 until actual.size).count { clear[it] != actual[it] } > 200
                        }
                        val pixels = actual.copyOf()
                        if (cue == sample && InstrumentationRegistry.getArguments().getString("captureCaption") == "true") {
                            File(cache, "sample-$extension.png").outputStream().use {
                                check(frame.compress(Bitmap.CompressFormat.PNG, 100, it))
                            }
                        }
                        assertTrue(executor.submit { mpv.command(arrayOf("sub-remove")) })
                        waitFor("$extension cue remained after removal") {
                            capture()
                            actual.contentEquals(clear)
                        }
                        return pixels
                    } finally {
                        sub.delete()
                    }
                }
                for ((extension, body) in formats) {
                    val original = render(extension, body, sample)
                    // Missing glyphs render as identical square boxes. Vary only one
                    // script, keeping the character count and paused frame constant.
                    for (replacement in listOf(sample.replace("湖水", "火山"), sample.replace("العربية", "الكتابة"))) {
                        val alternate = render(extension, body, replacement)
                        val changed = (actual.size / 2 until actual.size).count { original[it] != alternate[it] }
                        assertTrue("$extension rendered identical glyphs for $replacement", changed > 20)
                    }
                }
            } finally {
                frame.recycle()
            }
        }
    }

    private fun withPlayingSurface(
        replacements: Int,
        nativeDelayMs: Long = 0L,
        onRendered: (MpvSerialExecutor, MPVLib, SurfaceView) -> Unit = { _, _, _ -> },
    ) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val clip = File.createTempFile("surface-handoff", ".ts", context.cacheDir)
        val executor = MpvSerialExecutor(0, 1L)
        val coordinator = MpvSurfaceCoordinator(Any()) { false }
        val root = rule.runOnUiThread { FrameLayout(rule.activity).also { rule.activity.setContentView(it) } }
        var instance: MPVLib? = null
        var primaryFailure: Throwable? = null
        try {
            instrumentation.context.assets.open("multiview-av.ts").use { source ->
                clip.outputStream().use { out -> source.copyTo(out) }
            }
            val mpv = requireNotNull(executor.querySync(10_000L) {
                MPVLib.create(context)?.apply {
                    instance = this
                    setOptionString("vo", "gpu")
                    setOptionString("gpu-context", "android")
                    setOptionString("opengl-es", "yes")
                    setOptionString("hwdec", "no")
                    setOptionString("ao", "null")
                    setOptionString("loop-file", "inf")
                    val options = MpvOptionsBuilder.buildRuntimeMpvOptions(
                        ResolvedPlaybackRequest(url = clip.toURI().toString(), userAgent = "Dialbird test"),
                        SlotPlaybackConfig(channelId = "sample"),
                    )
                    MpvSubtitleFonts.configure(options, context.cacheDir)
                        .filterKeys { it.startsWith("sub-") || it == "osd-level" || it == "config-dir" }
                        .forEach { (name, value) -> setOptionString(name, value) }
                    init()
                }
            })
            val properties = requireNotNull(executor.querySync(2_000L) { mpv.getPropertyString("property-list") })
            assertTrue(properties.contains("estimated-frame-number"))
            assertFalse(advertisesVideoPts(properties))
            val target = Target(mpv, executor)
            val removalDurationsMs = mutableListOf<Long>()
            fun replace(previous: SurfaceView?) = rule.runOnUiThread {
                val next = SurfaceView(rule.activity)
                val retired = if (previous != null && nativeDelayMs > 0L) {
                    // The moving frame proved this binding is attached. Queue a frame's
                    // worth of native work in front of the real detach on the same worker.
                    check(target.nativeSurfaceAttached)
                    val active = target.nativeSurface.acquire { error("Missing active surface lease") }
                    check(!active.awaitRelease(0))
                    check(executor.submit { SystemClock.sleep(nativeDelayMs) })
                    active
                } else null
                coordinator.attachSurfaceView(0, next) { target }
                val width = if (replacements == 0) 640 else 320
                root.addView(next, FrameLayout.LayoutParams(width, width * 9 / 16))
                if (previous != null) {
                    coordinator.detachSurfaceView(0, previous)
                    val start = SystemClock.elapsedRealtime()
                    root.removeView(previous)
                    if (retired != null) {
                        removalDurationsMs.add(SystemClock.elapsedRealtime() - start)
                        assertTrue("Old surface destroyed before native release", retired.awaitRelease(0))
                    }
                }
                next
            }
            fun awaitAttached(view: SurfaceView) {
                rule.waitUntil(timeoutMillis = 5_000L) {
                    rule.runOnUiThread { target.attachedSurfaceView === view && view.holder.surface.isValid } &&
                        executor.querySync(500L) { target.nativeSurfaceAttached } == true
                }
            }
            fun awaitMotion(view: SurfaceView) {
                // Verify the new consumer receives different frames, independent of the audio clock.
                val handler = Handler(Looper.getMainLooper())
                val bitmap = Bitmap.createBitmap(64, 36, Bitmap.Config.ARGB_8888)
                try {
                    val pixels = IntArray(bitmap.width * bitmap.height)
                    var first: IntArray? = null
                    var result = PixelCopy.ERROR_SOURCE_NO_DATA
                    val end = SystemClock.elapsedRealtime() + 8_000L
                    while (SystemClock.elapsedRealtime() < end) {
                        if (executor.querySync(500L) { mpv.getPropertyBoolean("vo-configured") } == true) {
                            val done = CountDownLatch(1)
                            PixelCopy.request(view, bitmap, { status ->
                                result = status
                                done.countDown()
                            }, handler)
                            check(done.await(2, TimeUnit.SECONDS)) { "PixelCopy callback timed out" }
                            if (result == PixelCopy.SUCCESS) {
                                bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
                                if (pixels.any { it != pixels[0] }) {
                                    if (first == null) first = pixels.copyOf()
                                    else if (!first.contentEquals(pixels)) return
                                }
                            }
                        }
                        SystemClock.sleep(25L)
                    }
                    error("No moving video on the attached SurfaceView (PixelCopy=$result, firstFrame=${first != null})")
                } finally {
                    bitmap.recycle()
                }
            }
            var current = replace(null)
            awaitAttached(current)
            assertTrue(executor.submit { mpv.command(arrayOf("loadfile", clip.absolutePath, "replace")) })
            awaitMotion(current)
            onRendered(executor, mpv, current)
            repeat(replacements) { index ->
                current = replace(current)
                awaitAttached(current)
                rule.runOnUiThread {
                    assertSame(current, target.attachedSurfaceView)
                    coordinator.attachSurfaceView(0, current) { target }
                    current.layoutParams = if (index % 2 == 0) FrameLayout.LayoutParams(640, 360)
                    else FrameLayout.LayoutParams(240, 135)
                }
                awaitMotion(current)
            }
            if (nativeDelayMs > 0L) {
                assertEquals(replacements, removalDurationsMs.size)
                val sorted = removalDurationsMs.sorted()
                instrumentation.sendStatus(2, android.os.Bundle().apply {
                    putString("surfaceRemovals", "delayMs=$nativeDelayMs count=${sorted.size} " +
                        "medianMs=${sorted[sorted.size / 2]} maxMs=${sorted.last()}")
                })
            }
            rule.runOnUiThread {
                coordinator.detachSurfaceView(0, current)
                root.removeView(current)
                assertFalse(target.surfaceAttachedToMpv)
                assertFalse(target.nativeSurfaceAttached)
            }
            assertEquals(false, executor.querySync(1_000L) { target.nativeSurfaceAttached })
        } catch (failure: Throwable) {
            primaryFailure = failure
            throw failure
        } finally {
            runCatching {
                rule.runOnUiThread {
                    coordinator.detachSurfaceView(0)
                    root.removeAllViews()
                }
            }.exceptionOrNull()?.let { primaryFailure?.addSuppressed(it) }
            executor.dispose(quiesce = {}, destroy = { instance?.destroy() })
            val destroyed = executor.awaitDestroy(5_000L)
            clip.delete()
            if (!destroyed) {
                val teardownError = AssertionError("Native executor did not drain")
                val primary = primaryFailure
                if (primary != null) {
                    primary.addSuppressed(teardownError)
                } else {
                    throw teardownError
                }
            }
        }
    }
}
