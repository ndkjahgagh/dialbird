package com.dialbird.app.ui

import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import android.os.Bundle
import android.os.SystemClock
import android.view.SurfaceView
import android.view.TextureView
import android.view.ViewGroup
import androidx.core.view.descendants
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import com.dialbird.app.MainActivity
import com.dialbird.app.NavSection
import com.dialbird.app.data.config.CredentialStore
import com.dialbird.app.data.config.SourceSecrets
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.player.PlaybackEnginePreference
import com.dialbird.app.player.api.PlayerSlotState
import com.dialbird.app.recording.RecorderDeviceTest
import java.io.File
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test

/** Real OS transitions using a generated local stream and a new, disposable source. */
class LivePictureInPictureDeviceTest {
    @get:Rule val restore = RestoreDialbirdPreferencesRule()
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext

    @Test fun primaryRetainsTheActiveTune() = exercise(PlaybackEnginePreference.PRIMARY, "Media3")
    @Test fun compatibilityRetainsTheActiveTune() = exercise(PlaybackEnginePreference.COMPATIBILITY, "libmpv")

    @Test fun primaryPreviewHandoffs() = exercise(PlaybackEnginePreference.PRIMARY, "Media3", true)
    @Test fun compatibilityPreviewHandoffs() = exercise(PlaybackEnginePreference.COMPATIBILITY, "libmpv", true)

    private data class Plane(val rect: Rect, val texture: Boolean)

    private fun planes(activity: MainActivity): List<Plane> =
        (activity.window.decorView as ViewGroup).descendants.mapNotNull { view ->
            if (!view.isShown || (view !is SurfaceView && view !is TextureView)) return@mapNotNull null
            val bounds = Rect()
            if (!view.getGlobalVisibleRect(bounds)) return@mapNotNull null
            Plane(bounds, view is TextureView)
        }.toList()

    private fun verifyCard(activity: MainActivity, backend: String, stage: String, capture: Boolean) {
        val end = SystemClock.elapsedRealtime() + 5_000
        var facts: String
        do {
            SystemClock.sleep(150)
            lateinit var plane: Plane
            instrumentation.runOnMainSync { plane = planes(activity).single() }
            val r = plane.rect
            val image = checkNotNull(instrumentation.uiAutomation.takeScreenshot())
            try {
                fun red(x: Int, y: Int): Boolean {
                    val pixel = image.getPixel(x, y)
                    return Color.red(pixel) > 180 && Color.green(pixel) < 70 && Color.blue(pixel) < 70
                }
                val xs = listOf(r.left, r.right - 1)
                val ys = listOf(r.top, r.bottom - 1)
                val bleed = xs.sumOf { x -> ys.count { y -> red(x, y) } }
                val painted = red(r.left + r.width() / 6, r.centerY()) &&
                    red(r.right - r.width() / 6, r.centerY())
                val center = image.getPixel(r.centerX(), r.centerY())
                val disk = Color.red(center) > 180 && Color.green(center) > 180 && Color.blue(center) > 180
                facts = "$backend $stage $plane redSides=$painted whiteDisk=$disk redCorners=$bleed"
                val finalSample = SystemClock.elapsedRealtime() >= end
                if ((painted && disk) || finalSample) {
                    instrumentation.sendStatus(2, Bundle().apply { putString("videoCard", facts) })
                    if (capture && InstrumentationRegistry.getArguments().getString("captureCards") == "true") {
                        val crop = Bitmap.createBitmap(image, r.left, r.top, r.width(), r.height())
                        try {
                            File(context.cacheDir, "preview-$backend-$stage.png").outputStream().use {
                                check(crop.compress(Bitmap.CompressFormat.PNG, 100, it))
                            }
                        } finally {
                            crop.recycle()
                        }
                    }
                    assertEquals(facts, backend == "Media3", plane.texture)
                    assertEquals(facts, 0, bleed)
                    assertTrue(facts, painted && disk)
                    return
                }
            } finally {
                image.recycle()
            }
        } while (true)
    }

    private fun exercise(engine: PlaybackEnginePreference, backend: String, previews: Boolean = false) {
        val pm = context.packageManager
        val tv = pm.hasSystemFeature(PackageManager.FEATURE_LEANBACK)
        val pip = !tv && pm.hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE)
        if (previews) {
            // Compact layouts deliberately collapse inline previews.
            assumeTrue(tv || context.resources.configuration.smallestScreenWidthDp >= 600)
        } else assumeTrue(pip)
        val cycles = InstrumentationRegistry.getArguments().getString("pipCycles")?.toInt()
            ?: if (previews) 2 else 1
        require(cycles in 1..30)
        val id = "pip-" + UUID.randomUUID()
        val db = DialbirdDatabase.getInstance(context)
        val secrets = CredentialStore.getInstance(context)
        // Supply enough buffered video to cross the system animation and several transitions.
        // The recording fixture's one-second moving playlist runs out between manifest polls.
        // Match the actual container duration of each fixture so HLS EXTINF never introduces
        // artificial timestamp discontinuities (multiview-av.ts probes as 30.021s video / 29.76s audio).
        val asset = if (previews) "red-disk-320x180.ts" else "multiview-av.ts"
        val targetDuration = if (previews) 3 else 31
        val extInf = if (previews) "3.0" else "30.021"
        val bytes = instrumentation.context.assets.open(asset).use { it.readBytes() }
        val manifest = buildString {
            appendLine("#EXTM3U")
            appendLine("#EXT-X-VERSION:3")
            appendLine("#EXT-X-TARGETDURATION:$targetDuration")
            appendLine("#EXT-X-MEDIA-SEQUENCE:0")
            repeat(if (previews) 20 else cycles + 2) { index ->
                if (index > 0) appendLine("#EXT-X-DISCONTINUITY")
                appendLine("#EXTINF:$extInf,")
                appendLine("part-$index.ts")
            }
            appendLine("#EXT-X-ENDLIST")
        }.toByteArray()
        RecorderDeviceTest.Feed(bytes, manifest).use { feed ->
            val channel = ChannelEntity(
                channelId = id, sourceId = id, canonicalKey = id, title = "PiP fixture",
                streamRef = feed.base + "/live.m3u8", rawGroup = "Local", bucket = "Local",
            )
            try {
                runBlocking {
                    secrets.setSecrets(id, SourceSecrets(playlistUrl = feed.base + "/playlist.m3u"))
                    db.playlistSourceDao().upsert(PlaylistSourceEntity(
                        id, "Window test", "M3U_PLAYLIST", "CURATED_PASSTHROUGH", 0,
                    ))
                    db.channelDao().insertBatch(listOf(channel))
                }
                ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                    val model = scenario.enterPlayerForTest()
                    lateinit var activity: MainActivity
                    scenario.onActivity {
                        activity = it
                        model.finishOnboarding()
                        model.selectSection(NavSection.TV_GUIDE)
                    }
                    fun slot() = model.playbackEngine.slots.value[0]
                    fun await(label: String, ready: () -> Boolean) {
                        val deadline = SystemClock.elapsedRealtime() + 20_000
                        do {
                            var done = false
                            instrumentation.runOnMainSync { done = ready() }
                            if (done) return
                            SystemClock.sleep(60)
                        } while (SystemClock.elapsedRealtime() < deadline)
                        val state = slot()
                        var remaining = emptyList<Plane>()
                        instrumentation.runOnMainSync { remaining = planes(activity) }
                        error("$label timed out for $backend, state=${state?.status}, " +
                            "backend=${state?.activeEngineBackend}, frame=${state?.firstFrameRendered}, " +
                            "error=${state?.errorCode}, pip=${model.uiState.value.isInPictureInPictureMode}, " +
                            "active=${model.playbackActive.value}, playing=${state?.isPlaying}, " +
                            "target=${state?.channelId == id}, focus=${activity.hasWindowFocus()}, " +
                            "preview=${model.uiState.value.guidePreviewChannelId == id}, " +
                            "section=${model.uiState.value.activeSection}, planes=$remaining")
                    }
                    await("catalog") {
                        model.uiState.value.allEnabledChannels.any { it.channelId == id } &&
                            model.uiState.value.onboardingCompleted && !model.store.isBackgroundInitActive
                    }
                    fun reportWindows(stage: String) = instrumentation.runOnMainSync {
                        val roots = android.view.inspector.WindowInspector.getGlobalWindowViews()
                        val focus = roots.firstOrNull { it.hasWindowFocus() }
                        val window = focus?.layoutParams as? android.view.WindowManager.LayoutParams
                        val phase = activity.lifecycle.currentState
                        val state = model.uiState.value
                        instrumentation.sendStatus(2, Bundle().apply {
                            putString("pipWindows", "$stage lifecycle=$phase count=${roots.size} " +
                                "focusedType=${window?.type} top=${focus === activity.window.decorView} " +
                                "size=${focus?.width}x${focus?.height} live=${state.singlePlayer.isSinglePlayerOpen} " +
                                "active=${state.activeSection} parental=${state.parent.enabled} " +
                                "profilePicker=${state.isProfilePickerVisible}")
                        })
                    }
                    reportWindows("before")
                    val startup = model.uiState.value
                    check(!startup.isProfileSelectionRequired && !startup.activeProfile.isKidsProfile) {
                        "The playback test requires an unlocked, non-Kids profile"
                    }
                    if (startup.isProfilePickerVisible) {
                        // Use the same dismissal path as Back. Never select or unlock a profile here.
                        instrumentation.runOnMainSync { model.store.dismissProfilePicker() }
                        await("optional profile chooser") {
                            !model.uiState.value.isProfilePickerVisible && activity.hasWindowFocus()
                        }
                    }
                    instrumentation.runOnMainSync {
                        val options = InstrumentationRegistry.getArguments()
                        if (options.getString("pipSoftware") == "true") {
                            model.store.setVideoDecoderMode(com.dialbird.app.player.VideoDecoderMode.SOFTWARE)
                        }
                        if (options.getString("pipLegacyGpu") == "true") {
                            model.store.setDoviProfile7Mode(com.dialbird.app.data.config.DoviProfile7Mode.FORCE_HDR10)
                        }
                        model.store.setPlaybackEnginePreference(engine)
                        if (previews) {
                            model.store.setTvGuideGridMode(true)
                            model.store.setPreviewInGuide(true)
                            model.store.setAutoPreviewInGuide(false)
                            model.store.setUseLibassForAss(true)
                        }
                    }
                    fun awaitVideo(stage: String) {
                        await(stage) {
                            slot()?.let { it.firstFrameRendered && it.isPlaying && it.channelId == id &&
                                it.activeEngineBackend == backend } == true
                        }
                    }
                    fun verifyPreview(stage: String, capture: Boolean) {
                        awaitVideo(stage)
                        await("preview plane $stage") {
                            val planes = planes(activity)
                            model.uiState.value.guidePreviewChannelId == id &&
                                !model.uiState.value.singlePlayer.isSinglePlayerOpen &&
                                planes.singleOrNull()?.let { it.texture == (backend == "Media3") } == true
                        }
                        verifyCard(activity, backend, stage, capture)
                    }
                    fun openLive(expectedNewGenAfter: Long? = null) {
                        instrumentation.runOnMainSync { model.store.openChannelInSinglePlayer(channel) }
                        await("live playback") {
                            slot()?.let {
                                it.firstFrameRendered && it.isPlaying && it.channelId == id &&
                                    (expectedNewGenAfter == null || it.prepGen > expectedNewGenAfter)
                            } == true &&
                                model.playbackActive.value
                        }
                        reportWindows("first frame")
                        await("live player focus") {
                            activity.lifecycle.currentState == Lifecycle.State.RESUMED && activity.hasWindowFocus()
                        }
                        assertEquals(backend, slot()?.activeEngineBackend)
                    }
                    fun returnFromPip(n: Int, tune: PlayerSlotState) {
                        assertEquals(backend, tune.activeEngineBackend)
                        assertTrue(model.canEnterPictureInPicture())
                        fun checkTune() {
                            val current = checkNotNull(slot())
                            assertEquals(backend, current.activeEngineBackend)
                            assertEquals(tune.prepGen, current.prepGen)
                            assertEquals(id, current.channelId)
                            assertTrue(model.uiState.value.singlePlayer.isSinglePlayerOpen)
                            assertTrue(current.firstFrameRendered && current.playWhenReady)
                        }
                        instrumentation.runOnMainSync { activity.enterPip() }
                        await("enter ${n + 1}") {
                            activity.isInPictureInPictureMode && model.uiState.value.isInPictureInPictureMode &&
                                activity.lifecycle.currentState == Lifecycle.State.STARTED
                        }
                        SystemClock.sleep(1_200)
                        checkTune()
                        instrumentation.runOnMainSync {
                            // ActivityScenario matches the original launcher action and categories when
                            // observing teardown. Changing them makes it ignore the resumed instance.
                            activity.startActivity(Intent(activity.intent).apply {
                                flags = Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or Intent.FLAG_ACTIVITY_SINGLE_TOP
                            })
                        }
                        await("return ${n + 1}") {
                            !activity.isInPictureInPictureMode && !model.uiState.value.isInPictureInPictureMode &&
                                activity.lifecycle.currentState == Lifecycle.State.RESUMED &&
                                activity.hasWindowFocus() && slot()?.isPlaying == true
                        }
                        checkTune()
                        instrumentation.sendStatus(2, Bundle().apply {
                            putString("pipTransition", "$backend returned ${n + 1} generation=${tune.prepGen}")
                        })
                    }
                    if (previews) {
                        val sections = if (tv) listOf(NavSection.TV_GUIDE) else listOf(NavSection.TV_GUIDE, NavSection.ALL_CHANNELS)
                        repeat(cycles) { n ->
                            val section = sections[n % sections.size]
                            val stageName = if (tv) "$section-${if (n % 2 == 0) "grid" else "list"}-$n" else "$section-$n"
                            instrumentation.runOnMainSync {
                                model.store.stopGuidePreview()
                                if (tv) model.store.setTvGuideGridMode(n % 2 == 0)
                                model.selectSection(section)
                            }
                            await("channel in $section") {
                                val state = model.uiState.value
                                state.activeSection == section && state.previewInGuide &&
                                    state.visibleChannels.any { it.channelId == id }
                            }
                            instrumentation.runOnMainSync { model.store.previewChannelInGuide(channel) }
                            verifyPreview(stageName, n < 2)
                            val previewGen = slot()?.prepGen ?: 0
                            openLive(expectedNewGenAfter = previewGen)
                            await("full player surface") {
                                val planes = planes(activity)
                                planes.none { it.texture } && planes.size == (if (backend == "Media3") 2 else 1) &&
                                    planes.all { it.rect.width() > activity.window.decorView.width / 2 }
                            }
                            if (pip) returnFromPip(n, checkNotNull(slot()))
                            instrumentation.runOnMainSync { model.closeSinglePlayer(resumeGuidePreview = tv) }
                            if (tv) verifyPreview("$section-back-$n", false)
                            else await("player close") { !model.uiState.value.singlePlayer.isSinglePlayerOpen }
                        }
                        instrumentation.runOnMainSync { model.store.stopGuidePreview() }
                    } else {
                        openLive()
                        val tune = checkNotNull(slot())
                        repeat(cycles) { n -> returnFromPip(n, tune) }
                        instrumentation.runOnMainSync { model.closeSinglePlayer(resumeGuidePreview = false) }
                    }
                    await("release") {
                        !model.uiState.value.singlePlayer.isSinglePlayerOpen && slot()?.isPlaying != true
                    }
                }
            } finally {
                runBlocking {
                    db.channelDao().deleteBySource(id)
                    db.playlistSourceDao().deleteById(id)
                    secrets.deleteSecrets(id)
                }
            }
        }
    }
}
