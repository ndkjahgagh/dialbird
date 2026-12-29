package com.dialbird.app.ui

import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import android.view.SurfaceView
import android.view.TextureView
import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.ViewModelProvider
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.test.platform.app.InstrumentationRegistry
import com.dialbird.app.MainViewModel
import com.dialbird.app.player.VideoAspectMode
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.io.File
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** Verify the composited output, including crop, against the rectangle supplied to PiP. */
@UnstableApi
class VideoFramingDeviceTest {
    @get:Rule(order = 0) val restore = RestoreDialbirdPreferencesRule()
    @get:Rule(order = 1) val rule = createAndroidComposeRule<ComponentActivity>()
    private val instrumentation = InstrumentationRegistry.getInstrumentation()

    @Test fun textureFitsAndCropsWithoutStretching() = exercise(texture = true)
    @Test fun surfaceFitsAndCropsWithoutStretching() = exercise(texture = false)

    @Test fun liveTileTextureReportsTheVisibleArea() = exercise(texture = true, tile = true)
    @Test fun liveTileSurfaceReportsTheVisibleArea() = exercise(texture = false, tile = true)

    @Test fun surface640x360FitsAndCropsWithoutStretching() =
        exercise(texture = false, tile = false, fixture = Fixture("red-disk-640x360.mp4", 640, 360, 192f))

    @Test fun texture640x360FitsAndCropsWithoutStretching() =
        exercise(texture = true, tile = false, fixture = Fixture("red-disk-640x360.mp4", 640, 360, 192f))

    @Test fun surface960x540FitsAndCropsWithoutStretching() =
        exercise(texture = false, tile = false, fixture = Fixture("red-disk-960x540.mp4", 960, 540, 288f))

    @Test fun surface960x400UltrawideFitsAndCropsWithoutStretching() =
        exercise(texture = false, tile = false, fixture = Fixture("red-disk-960x400.mp4", 960, 400, 240f))

    @Test fun surface480x360FourByThreeFitsAndCropsWithoutStretching() =
        exercise(texture = false, tile = false, fixture = Fixture("red-disk-480x360.mp4", 480, 360, 192f))

    private data class Fixture(val asset: String, val width: Int, val height: Int, val diameter: Float)
    private data class Case(val wide: Boolean, val mode: VideoAspectMode)

    private fun exercise(
        texture: Boolean,
        tile: Boolean = false,
        fixture: Fixture = Fixture("red-disk-320x180.mp4", 320, 180, 96f),
    ) {
        // Synthetic H.264 baseline, SAR 1:1, 12 fps. White disk centered against red.
        // No sound, network or licensed media.
        val clip = File.createTempFile("calibration", ".mp4", rule.activity.cacheDir)
        val cases = listOf(false, true).flatMap { wide ->
            listOf(Case(wide, VideoAspectMode.FIT), Case(wide, VideoAspectMode.FILL))
        }
        val current = mutableStateOf(cases.first())
        var frame: VideoBoundsPx? = null
        var viewport: VideoBoundsPx? = null
        var first = false
        val model = if (tile) rule.runOnUiThread {
            ViewModelProvider(rule.activity)[MainViewModel::class.java]
        } else null
        val player = rule.runOnUiThread {
            model?.playerPool?.getOrCreateSlot(
                slotIndex = 1, isMultiView = true, isLiveContent = false,
            )?.player ?: ExoPlayer.Builder(rule.activity).build()
        }
        try {
            instrumentation.context.assets.open(fixture.asset).use { input ->
                clip.outputStream().use { output -> input.copyTo(output) }
            }
            rule.runOnUiThread {
                player.addListener(object : Player.Listener {
                    override fun onRenderedFirstFrame() { first = true }
                })
                player.repeatMode = Player.REPEAT_MODE_ONE
                player.setMediaItem(MediaItem.fromUri(Uri.fromFile(clip)))
            }
            val srcRatio = fixture.width.toFloat() / fixture.height.toFloat()
            rule.setContent {
                val case = current.value
                Box(Modifier.fillMaxSize().background(androidx.compose.ui.graphics.Color.Black), Alignment.Center) {
                    val modifier = Modifier
                        .size(224.dp, if (case.wide) 100.dp else 188.dp)
                        .onGloballyPositioned {
                            val b = it.boundsInWindow()
                            viewport = VideoBoundsPx(
                                b.left.roundToInt(), b.top.roundToInt(), b.right.roundToInt(), b.bottom.roundToInt(),
                            )
                        }
                    if (model != null) {
                        AndroidPlatformVideoSurface(
                            viewModel = model,
                            slotId = 1,
                            aspectMode = case.mode,
                            useTextureView = texture,
                            isOverlaySurface = false,
                            onBoundsChanged = { frame = it },
                            isMultiViewTile = true,
                            modifier = modifier,
                        )
                    } else {
                        VideoOutputFrame(modifier, case.mode, srcRatio, { frame = it }) { video ->
                            if (texture) {
                                AndroidView(
                                    factory = { ctx -> TextureView(ctx).also { player.setVideoTextureView(it) } },
                                    modifier = video,
                                )
                            } else {
                                AndroidView(
                                    factory = { ctx -> SurfaceView(ctx).also { player.setVideoSurfaceView(it) } },
                                    modifier = video,
                                )
                            }
                        }
                    }
                }
            }
            rule.runOnIdle {
                player.prepare()
                player.play()
            }
            rule.waitUntil(12_000) { rule.runOnUiThread { first && frame != null && viewport != null } }
            for (case in cases) {
                rule.runOnIdle {
                    current.value = case
                    if (model == null) player.videoScalingMode = videoScalingMode(case.mode)
                }
                rule.waitForIdle()
                val (outer, bounds) = rule.runOnIdle { checkNotNull(viewport) to checkNotNull(frame) }
                val w = outer.right - outer.left
                val h = outer.bottom - outer.top
                val fill = case.mode == VideoAspectMode.FILL
                val scale = if (fill) max(w / fixture.width.toFloat(), h / fixture.height.toFloat())
                else min(w / fixture.width.toFloat(), h / fixture.height.toFloat())
                val width = if (fill) w.toFloat() else fixture.width * scale
                val height = if (fill) h.toFloat() else fixture.height * scale
                val facts = "fx=${fixture.asset} tile=$tile texture=$texture $case outer=$outer bounds=$bounds"
                assertTrue(facts, abs(bounds.right - bounds.left - width) <= 2f)
                assertTrue(facts, abs(bounds.bottom - bounds.top - height) <= 2f)
                assertTrue(facts, abs(bounds.left + bounds.right - outer.left - outer.right) <= 2)
                assertTrue(facts, abs(bounds.top + bounds.bottom - outer.top - outer.bottom) <= 2)
                val offset = rule.runOnUiThread {
                    IntArray(2).also { rule.activity.window.decorView.getLocationOnScreen(it) }
                }
                val deadline = SystemClock.elapsedRealtime() + 5_000
                var report: String
                var matched: Boolean
                do {
                    SystemClock.sleep(100)
                    val screen = checkNotNull(instrumentation.uiAutomation.takeScreenshot())
                    val sample = try {
                        measure(screen, outer, offset)
                    } finally {
                        screen.recycle()
                    }
                    val expectedD = fixture.diameter * scale
                    report = "$facts measured=$sample expectedDiameter=$expectedD"
                    matched = abs(sample.width - width) <= 4f &&
                        abs(sample.height - height) <= 4f &&
                        sample.outsidePixels == 0 &&
                        abs(sample.diskWidth - expectedD) <= 5f && abs(sample.diskHeight - expectedD) <= 5f &&
                        abs(sample.diskWidth - sample.diskHeight) <= 4
                } while (!matched && SystemClock.elapsedRealtime() < deadline)
                instrumentation.sendStatus(2, Bundle().apply { putString("videoCalibration", report) })
                assertTrue(report, matched)
            }
        } finally {
            rule.runOnUiThread {
                if (model == null) player.release() else model.playerPool.releaseSlot(1)
            }
            clip.delete()
        }
    }

    private data class Sample(
        val width: Int,
        val height: Int,
        val diskWidth: Int,
        val diskHeight: Int,
        val outsidePixels: Int,
    )

    private fun measure(bitmap: Bitmap, box: VideoBoundsPx, offset: IntArray): Sample {
        val x = box.left + offset[0]
        val y = box.top + offset[1]
        val w = box.right - box.left
        val h = box.bottom - box.top
        val row = IntArray(w)
        val column = IntArray(h)
        bitmap.getPixels(row, 0, w, x, y + h / 2, w, 1)
        bitmap.getPixels(column, 0, 1, x + w / 2, y, 1, h)
        fun redOrWhite(pixel: Int) = Color.red(pixel) > 180
        fun white(pixel: Int) = redOrWhite(pixel) && Color.green(pixel) > 180 && Color.blue(pixel) > 180
        // The centered Fill child can be larger than its visible frame. Probe the
        // black surround as well as the image to catch a leaking SurfaceView layer.
        val outside = listOf(
            x - 2 to y + h / 2, x + w + 1 to y + h / 2,
            x + w / 2 to y - 2, x + w / 2 to y + h + 1,
        ).count { (px, py) ->
            px in 0 until bitmap.width && py in 0 until bitmap.height && redOrWhite(bitmap.getPixel(px, py))
        }
        return Sample(
            row.count(::redOrWhite), column.count(::redOrWhite), row.count(::white), column.count(::white), outside,
        )
    }
}
