package com.dialbird.app

import android.app.Application
import android.content.Context
import android.content.SharedPreferences
import com.dialbird.app.cast.DialbirdCastController
import com.dialbird.app.i18n.AppLocaleContext
import com.dialbird.app.player.AndroidMpvPlaybackEngine
import com.dialbird.app.player.AudioTrackStallDetector
import com.dialbird.app.testing.DialbirdGlobalStateRule
import com.dialbird.app.testing.InMemorySharedPreferences
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.io.File
import java.util.Locale

@OptIn(ExperimentalCoroutinesApi::class)
class Patch391AppAuditFixesTest {

    @get:Rule
    val globalState = DialbirdGlobalStateRule()

    @Test
    fun app2_inFlightAudioRoutingReprobeCancelledOnStopOrPauseDoesNotRunAoReload() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val probe = AndroidMpvPlaybackEngine.DirectAudioProbeResult(
            bluetoothAudioActive = false,
            supportsIec192k8ch = true,
            supportsRawDirectBitstream = true,
        )

        // 1. Cancelling the in-flight reprobe job (as stopSlot()/pause() now do) prevents ao-reload.
        val cancelGate = CompletableDeferred<AndroidMpvPlaybackEngine.DirectAudioProbeResult>()
        var cancelledApplyCount = 0
        val job = AndroidMpvPlaybackEngine.launchAudioRoutingReprobe(
            scope = this,
            ioDispatcher = dispatcher,
            mainDispatcher = dispatcher,
            probe = { cancelGate.await() },
            canApply = { true },
            onApply = { cancelledApplyCount++ },
        )
        advanceUntilIdle()
        job.cancel()
        cancelGate.complete(probe)
        advanceUntilIdle()
        assertEquals(0, cancelledApplyCount)

        // 2. Even if an IO probe completes just before stopSlot() sets stoppingIntentionally/hasMediaItem,
        // the Main-thread guard blocks ao-reload.
        val stopRaceGate = CompletableDeferred<AndroidMpvPlaybackEngine.DirectAudioProbeResult>()
        var stoppingIntentionally = false
        var hasMediaItem = true
        var desiredPlayWhenReady = true
        var stopRaceApplyCount = 0
        AndroidMpvPlaybackEngine.launchAudioRoutingReprobe(
            scope = this,
            ioDispatcher = dispatcher,
            mainDispatcher = dispatcher,
            probe = { stopRaceGate.await() },
            canApply = {
                AndroidMpvPlaybackEngine.canApplyAudioRoutingReprobe(
                    slotHolderMatches = true,
                    prepGenMatches = true,
                    isDisposedOrDestroying = false,
                    stoppingIntentionally = stoppingIntentionally,
                    hasMediaItem = hasMediaItem,
                    desiredPlayWhenReady = desiredPlayWhenReady,
                )
            },
            onApply = { stopRaceApplyCount++ },
        )
        advanceUntilIdle()
        stoppingIntentionally = true
        hasMediaItem = false
        desiredPlayWhenReady = false
        stopRaceGate.complete(probe)
        advanceUntilIdle()
        assertEquals(0, stopRaceApplyCount)

        // 3. Even if an IO probe completes just before pause() clears desiredPlayWhenReady,
        // the Main-thread guard blocks ao-reload.
        val pauseRaceGate = CompletableDeferred<AndroidMpvPlaybackEngine.DirectAudioProbeResult>()
        var pausedDesiredPlayWhenReady = true
        var pauseRaceApplyCount = 0
        AndroidMpvPlaybackEngine.launchAudioRoutingReprobe(
            scope = this,
            ioDispatcher = dispatcher,
            mainDispatcher = dispatcher,
            probe = { pauseRaceGate.await() },
            canApply = {
                AndroidMpvPlaybackEngine.canApplyAudioRoutingReprobe(
                    slotHolderMatches = true,
                    prepGenMatches = true,
                    isDisposedOrDestroying = false,
                    stoppingIntentionally = false,
                    hasMediaItem = true,
                    desiredPlayWhenReady = pausedDesiredPlayWhenReady,
                )
            },
            onApply = { pauseRaceApplyCount++ },
        )
        advanceUntilIdle()
        pausedDesiredPlayWhenReady = false
        pauseRaceGate.complete(probe)
        advanceUntilIdle()
        assertEquals(0, pauseRaceApplyCount)

        // 4. An active playing slot applies the fresh probe cleanly.
        val activeGate = CompletableDeferred<AndroidMpvPlaybackEngine.DirectAudioProbeResult>()
        var appliedProbe: AndroidMpvPlaybackEngine.DirectAudioProbeResult? = null
        AndroidMpvPlaybackEngine.launchAudioRoutingReprobe(
            scope = this,
            ioDispatcher = dispatcher,
            mainDispatcher = dispatcher,
            probe = { activeGate.await() },
            canApply = {
                AndroidMpvPlaybackEngine.canApplyAudioRoutingReprobe(
                    slotHolderMatches = true,
                    prepGenMatches = true,
                    isDisposedOrDestroying = false,
                    stoppingIntentionally = false,
                    hasMediaItem = true,
                    desiredPlayWhenReady = true,
                )
            },
            onApply = { appliedProbe = it },
        )
        advanceUntilIdle()
        activeGate.complete(probe)
        advanceUntilIdle()
        assertEquals(probe, appliedProbe)
    }

    @Test
    fun app11_castCooldownSkipsPendingEnqueueAndReleaseClearsPendingCallbacks() {
        val context = object : Application() {
            override fun getApplicationContext(): Context = this
        }
        val controller = DialbirdCastController(context)

        // Initial call without GMS records a failure timestamp and leaves no queued callbacks.
        controller.initializeIfAllowed(isTvDevice = false) { }
        assertEquals(0, controller.pendingOnInitializedCountForTest())

        // Subsequent call inside INIT_RETRY_COOLDOWN_MS must return BEFORE enqueuing onReady.
        controller.initializeIfAllowed(isTvDevice = false) { }
        assertEquals(0, controller.pendingOnInitializedCountForTest())

        // While an init is in flight, callbacks enqueue cleanly, and release() drains them.
        val inflightController = DialbirdCastController(context)
        inflightController.setInitInFlightForTest(true)
        inflightController.initializeIfAllowed(isTvDevice = false) { }
        assertEquals(1, inflightController.pendingOnInitializedCountForTest())
        inflightController.release()
        assertEquals(0, inflightController.pendingOnInitializedCountForTest())

        // Post-release calls must never re-enqueue callbacks.
        inflightController.initializeIfAllowed(isTvDevice = false) { }
        assertEquals(0, inflightController.pendingOnInitializedCountForTest())
    }

    @Test
    fun app5_audioTrackStallDetectorFastPathPreservesPostStallResetWindow() {
        val detector = AudioTrackStallDetector(
            stallThresholdMs = 1_500L,
            sustainedAdvanceResetMs = 2_000L,
        )
        // Fresh healthy state allows lock-free fast path.
        assertFalse(detector.hasActiveStallOrRecoveryWindow())

        // Brief backpressure activates the window; a subsequent healthy buffer clears it.
        assertEquals(AudioTrackStallDetector.Action.NONE, detector.observe(100, isPlaying = true, isActivelyWriting = true, nowElapsedMs = 0L))
        assertTrue(detector.hasActiveStallOrRecoveryWindow())
        assertEquals(AudioTrackStallDetector.Action.NONE, detector.observe(110, isPlaying = true, isActivelyWriting = false, nowElapsedMs = 200L))
        assertFalse(detector.hasActiveStallOrRecoveryWindow())

        // Escalation to FLUSH_REPRIME keeps the recovery window active across AudioTrack recreation
        // so healthy consumed==true buffers continue advancing sustainedAdvanceResetMs (>2s).
        assertEquals(AudioTrackStallDetector.Action.NONE, detector.observe(110, isPlaying = true, isActivelyWriting = true, nowElapsedMs = 1_000L))
        assertEquals(AudioTrackStallDetector.Action.FLUSH_REPRIME, detector.observe(110, isPlaying = true, isActivelyWriting = true, nowElapsedMs = 2_600L))
        detector.onAudioTrackRecreated()
        assertTrue(detector.hasActiveStallOrRecoveryWindow())

        assertEquals(AudioTrackStallDetector.Action.NONE, detector.observe(10, isPlaying = true, isActivelyWriting = false, nowElapsedMs = 2_700L))
        assertEquals(AudioTrackStallDetector.Action.NONE, detector.observe(20, isPlaying = true, isActivelyWriting = false, nowElapsedMs = 3_500L))
        assertTrue(detector.hasActiveStallOrRecoveryWindow())
        assertEquals(AudioTrackStallDetector.Action.NONE, detector.observe(30, isPlaying = true, isActivelyWriting = false, nowElapsedMs = 5_600L))
        assertFalse(detector.hasActiveStallOrRecoveryWindow())

        // After sustained advance clears escalation, a future stall starts back at FLUSH_REPRIME.
        assertEquals(AudioTrackStallDetector.Action.NONE, detector.observe(30, isPlaying = true, isActivelyWriting = true, nowElapsedMs = 6_000L))
        assertEquals(AudioTrackStallDetector.Action.FLUSH_REPRIME, detector.observe(30, isPlaying = true, isActivelyWriting = true, nowElapsedMs = 7_600L))
    }

    @Test
    fun app9_appLocaleContextCachesAndInvalidatesOnWriteAndClear() {
        val prefs = InMemorySharedPreferences()
        val ctx = object : Application() {
            override fun getApplicationContext(): Context = this
            override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences = prefs
        }

        assertNull(AppLocaleContext.resolveOverrideLocale(ctx))

        assertEquals("es", AppLocaleContext.writeStoredTag(ctx, "es"))
        assertEquals(Locale.forLanguageTag("es"), AppLocaleContext.resolveOverrideLocale(ctx))
        // Repeated read hits the in-memory cache cleanly.
        assertEquals(Locale.forLanguageTag("es"), AppLocaleContext.resolveOverrideLocale(ctx))

        assertEquals("fr", AppLocaleContext.writeStoredTag(ctx, "fr"))
        assertEquals(Locale.forLanguageTag("fr"), AppLocaleContext.resolveOverrideLocale(ctx))

        AppLocaleContext.invalidateCache()
        assertEquals(Locale.forLanguageTag("fr"), AppLocaleContext.resolveOverrideLocale(ctx))

        assertEquals("", AppLocaleContext.writeStoredTag(ctx, ""))
        assertNull(AppLocaleContext.resolveOverrideLocale(ctx))
    }

    @Test
    fun aab9And10_proguardManifestAndResourceHygieneGuards() {
        val appDir = DialbirdGlobalStateRule.resolveAppDir()

        val proguard = File(appDir, "proguard-rules.pro").readText()
        assertTrue(
            "Explicit DialbirdCastOptionsProvider <init>() keep is required under R8 Full Mode",
            proguard.contains("-keep class com.dialbird.app.cast.DialbirdCastOptionsProvider") &&
                proguard.contains("public <init>();"),
        )
        assertFalse(proguard.contains("extends androidx.work.ListenableWorker"))
        assertFalse(proguard.contains("-keep class dev.jdtech.mpv.MPVLib { *; }"))
        assertFalse(proguard.contains("-keepclassmembers enum com.hierynomus.**"))

        val manifest = File(appDir, "src/main/AndroidManifest.xml").readText()
        assertTrue(manifest.contains("android.permission.USE_FINGERPRINT"))
        assertTrue(manifest.contains("tools:node=\"remove\""))
        assertFalse(manifest.contains("android:usesCleartextTraffic=\"true\""))
        assertTrue(manifest.contains("tools:ignore=\"ExportedContentProvider\""))
        assertTrue(manifest.contains("<data android:scheme=\"dialbird\" />"))
        assertTrue(manifest.contains("<data android:host=\"offline_vod\" />"))

        assertTrue(File(appDir, "src/main/res/mipmap-anydpi/ic_launcher.xml").isFile)
        assertFalse(File(appDir, "src/main/res/mipmap-anydpi-v26").exists())
        assertFalse(File(appDir, "src/main/java/com/dialbird/app/ui/onboarding/AndroidOnboardingScreen.kt").exists())
    }
}
