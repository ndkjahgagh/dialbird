package com.dialbird.app

import android.app.Application
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.PowerManager
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import com.dialbird.app.data.ingest.IptvHttpClient
import com.dialbird.app.player.AndroidMpvPlaybackEngine
import com.dialbird.app.player.DeviceCapabilitySnapshot
import com.dialbird.app.player.DeviceMediaCapabilities
import com.dialbird.app.player.DialbirdMediaSourceFactory
import com.dialbird.app.player.IptvPlayerPool
import com.dialbird.app.player.MediaPlaybackService
import com.dialbird.app.reminder.ReminderScheduler
import com.dialbird.app.testing.DialbirdGlobalStateRule
import com.dialbird.app.tvhome.TvHomeSyncWorker
import com.dialbird.app.vm.core.AndroidVodDownloadPlatformHost
import com.dialbird.app.vod.VodDownloadService
import okhttp3.Dns
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.io.IOException
import java.net.InetAddress
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * Targeted unit regression coverage for Dialbird v3.5.4 `:app` fixes and optimizations
 * (`APP-01`, `APP-02`, `APP-03`, `APP-04`, `APP-06`, `APP-07`, `APP-08`).
 */
@OptIn(UnstableApi::class)
class AppAuditRemediationV354Test {

    @get:Rule
    val globalState = DialbirdGlobalStateRule()

    @Test
    fun app01_expeditedWorkGatedToAndroid12Plus() {
        assertFalse(TvHomeSyncWorker.shouldUseExpeditedWork(Build.VERSION_CODES.Q))
        assertFalse(TvHomeSyncWorker.shouldUseExpeditedWork(Build.VERSION_CODES.R))
        assertTrue(TvHomeSyncWorker.shouldUseExpeditedWork(Build.VERSION_CODES.S))
        assertTrue(TvHomeSyncWorker.shouldUseExpeditedWork(35))

        assertFalse(ReminderScheduler.shouldUseExpeditedReschedule(Build.VERSION_CODES.Q))
        assertFalse(ReminderScheduler.shouldUseExpeditedReschedule(Build.VERSION_CODES.R))
        assertTrue(ReminderScheduler.shouldUseExpeditedReschedule(Build.VERSION_CODES.S))
        assertTrue(ReminderScheduler.shouldUseExpeditedReschedule(35))
    }

    @Test
    fun app02_drmCallFactoryTagsOriginPolicyStripsCrossOriginAuthHeadersAndBlocksHttpsDowngrade() {
        val publicDns = object : Dns {
            override fun lookup(hostname: String): List<InetAddress> = when (hostname.lowercase()) {
                "license.example.com" -> listOf(InetAddress.getByName("93.184.216.34"))
                "cdn-other.example.net" -> listOf(InetAddress.getByName("93.184.216.35"))
                "lan-target.example.com" -> listOf(InetAddress.getByName("192.168.1.50"))
                else -> listOf(InetAddress.getByName("93.184.216.36"))
            }
        }
        val capturedHop0 = AtomicReference<Request?>()
        val capturedHop1 = AtomicReference<Request?>()

        val redirectBaseClient = IptvHttpClient.createGuardedClient(
            upstreamDns = publicDns,
            defaultAllowPrivateLan = false,
            blockHttpsToHttpDowngrade = false,
        ).newBuilder().addInterceptor { chain ->
            val req = chain.request()
            when (req.url.host) {
                "license.example.com" -> {
                    capturedHop0.set(req)
                    val target = req.header("X-Test-Redirect-To")
                    if (target != null) {
                        Response.Builder()
                            .request(req)
                            .protocol(Protocol.HTTP_1_1)
                            .code(302)
                            .message("Found")
                            .header("Location", target)
                            .body(ByteArray(0).toResponseBody(null))
                            .build()
                    } else {
                        Response.Builder()
                            .request(req)
                            .protocol(Protocol.HTTP_1_1)
                            .code(200)
                            .message("OK")
                            .body("ok".toResponseBody("application/octet-stream".toMediaType()))
                            .build()
                    }
                }
                else -> {
                    capturedHop1.set(req)
                    Response.Builder()
                        .request(req)
                        .protocol(Protocol.HTTP_1_1)
                        .code(200)
                        .message("OK")
                        .body("redirected".toResponseBody("application/octet-stream".toMediaType()))
                        .build()
                }
            }
        }.build()

        val callFactory = DialbirdMediaSourceFactory.createGuardedDrmCallFactory(
            sharedOkHttpClient = redirectBaseClient,
            licenseUrl = "https://license.example.com/widevine",
            allowPrivateLan = false,
        )

        // 1. Same-origin request preserves OriginZonePolicy tag and auth headers
        val sameOriginReq = Request.Builder()
            .url("https://license.example.com/widevine")
            .header("Authorization", "Bearer secret-token")
            .header("Cookie", "sid=abc123")
            .header("Proxy-Authorization", "Basic cHJveHk=")
            .header("X-Plex-Token", "plex-secret-token")
            .header("X-Emby-Token", "emby-tok")
            .header("X-MediaBrowser-Token", "mb-tok")
            .build()
        val sameOriginCall = callFactory.newCall(sameOriginReq)
        val taggedPolicy = sameOriginCall.request().tag(IptvHttpClient.OriginZonePolicy::class.java)
        assertNotNull(taggedPolicy)
        assertFalse(taggedPolicy!!.allowPrivateLan)
        assertEquals("license.example.com", taggedPolicy.rootOriginHost)
        sameOriginCall.execute().use { resp ->
            assertEquals(200, resp.code)
        }
        val initialSeen = capturedHop0.get()
        assertNotNull(initialSeen)
        assertEquals("Bearer secret-token", initialSeen!!.header("Authorization"))
        assertEquals("plex-secret-token", initialSeen.header("X-Plex-Token"))
        val initialPolicy = initialSeen.tag(IptvHttpClient.OriginZonePolicy::class.java)
        assertNotNull(initialPolicy)
        assertFalse(initialPolicy!!.allowPrivateLan)

        // Verify allowPrivateLan=true propagates onto OriginZonePolicy tag with rootOriginHost
        val lanCallFactory = DialbirdMediaSourceFactory.createGuardedDrmCallFactory(
            sharedOkHttpClient = redirectBaseClient,
            licenseUrl = "https://192.168.1.50/widevine",
            allowPrivateLan = true,
        )
        val lanTaggedPolicy = lanCallFactory
            .newCall(Request.Builder().url("https://192.168.1.50/widevine").build())
            .request()
            .tag(IptvHttpClient.OriginZonePolicy::class.java)
        assertNotNull(lanTaggedPolicy)
        assertTrue(lanTaggedPolicy!!.allowPrivateLan)
        assertEquals("192.168.1.50", lanTaggedPolicy.rootOriginHost)

        // 2. Cross-origin HTTPS redirect strips ALL sensitive auth headers
        capturedHop1.set(null)
        val crossOriginReq = sameOriginReq.newBuilder()
            .header("X-Test-Redirect-To", "https://cdn-other.example.net/lic")
            .build()
        callFactory.newCall(crossOriginReq).execute().use { resp ->
            assertEquals(200, resp.code)
        }
        val redirectedSeen = capturedHop1.get()
        assertNotNull(redirectedSeen)
        assertNull(redirectedSeen!!.header("Authorization"))
        assertNull(redirectedSeen.header("Cookie"))
        assertNull(redirectedSeen.header("Proxy-Authorization"))
        assertNull(redirectedSeen.header("X-Plex-Token"))
        assertNull(redirectedSeen.header("X-Emby-Token"))
        assertNull(redirectedSeen.header("X-MediaBrowser-Token"))

        // 3. HTTPS -> HTTP downgrade redirect MUST fail even when strictHttps is disabled
        val downgradeReq = sameOriginReq.newBuilder()
            .header("X-Test-Redirect-To", "http://license.example.com/widevine")
            .build()
        val downgradeThrew = try {
            callFactory.newCall(downgradeReq).execute().close()
            false
        } catch (_: IOException) {
            true
        }
        assertTrue("HTTPS -> HTTP downgrade on DRM license request must be blocked", downgradeThrew)

        // 4. Public-origin DRM redirect to private LAN IP MUST be blocked
        val ssrfReq = sameOriginReq.newBuilder()
            .header("X-Test-Redirect-To", "https://lan-target.example.com/admin")
            .build()
        val ssrfThrew = try {
            callFactory.newCall(ssrfReq).execute().close()
            false
        } catch (_: IOException) {
            true
        }
        assertTrue("Public-origin DRM redirect to private LAN IP must be blocked", ssrfThrew)
    }

    @Test
    fun app03_mediaPlaybackServiceDefersStopWhileStartPendingAndPipSkipsSplitScreenPrePromote() {
        // Pending startForegroundService() in flight: stop() must defer stopService()
        MediaPlaybackService.setStateForTest(running = false, pendingStarts = 1, startRequested = true, stopRequested = false)
        assertFalse(
            "stop() must defer context.stopService while startForegroundService() is in flight",
            MediaPlaybackService.requestStop(),
        )
        assertTrue(MediaPlaybackService.stopRequested)
        assertEquals(1, MediaPlaybackService.pendingStartCount)

        // Running with zero pending starts: stop() proceeds immediately
        MediaPlaybackService.setStateForTest(running = true, pendingStarts = 0, startRequested = true, stopRequested = false)
        assertTrue(MediaPlaybackService.requestStop())
        assertFalse(MediaPlaybackService.isRunning)
        assertFalse(MediaPlaybackService.stopRequested)

        // Split-screen multi-window mode must NOT pre-promote background audio in onPause()
        assertFalse(
            PipWindowController.shouldPrePromoteBackgroundAudio(
                isChangingConfigurations = false,
                isTvDevice = false,
                isInPictureInPictureMode = false,
                dismissedFromPip = false,
                alreadyPromotedAttemptId = 0L,
                shouldContinueBackgroundLiveAudio = true,
                isInMultiWindowMode = true,
            ),
        )
        assertTrue(
            PipWindowController.shouldPrePromoteBackgroundAudio(
                isChangingConfigurations = false,
                isTvDevice = false,
                isInPictureInPictureMode = false,
                dismissedFromPip = false,
                alreadyPromotedAttemptId = 0L,
                shouldContinueBackgroundLiveAudio = true,
                isInMultiWindowMode = false,
            ),
        )
    }

    @Test
    fun app04_vodDownloadHostResetsTimeoutOnlyOnForegroundZeroToPositiveTransition() {
        var foreground = false
        val host = AndroidVodDownloadPlatformHost(
            app = Application(),
            isAppForegroundProvider = { foreground },
        )

        // Simulate Android 15+ dataSync FGS timeout latch
        VodDownloadService.setRunningForTest(true)
        VodDownloadService().onTimeout(startId = 9, fgsType = ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        assertTrue(VodDownloadService.timedOut)

        // Background 0 -> 1 transition MUST NOT clear timedOut
        runCatching { host.onDownloadActiveChanged(1, "BackgroundRetry") }
        assertTrue(VodDownloadService.timedOut)

        // Still active (1 -> 2) even when foregrounded MUST NOT clear timedOut (requires 0 -> >0)
        foreground = true
        runCatching { host.onDownloadActiveChanged(2, "QueuedWhileActive") }
        assertTrue(VodDownloadService.timedOut)

        // Drop back to 0, then start a new download while foregrounded: MUST reset timeout latch
        runCatching { host.onDownloadActiveChanged(0, null) }
        runCatching { host.onDownloadActiveChanged(1, "UserStartedMovie") }
        assertFalse(VodDownloadService.timedOut)
    }

    @Test
    fun app06_mpvSystemResourceGuardManagesNoisyReceiverAndWakeLocksDeterministically() {
        var registerCount = 0
        var unregisterCount = 0
        var acquireCount = 0
        var releaseCount = 0

        val guard = AndroidMpvPlaybackEngine.MpvPlaybackSystemResourceGuard(
            onRegisterNoisyReceiver = { registerCount++; true },
            onUnregisterNoisyReceiver = { unregisterCount++ },
            onAcquireWakeAndWifiLocks = { acquireCount++ },
            onReleaseWakeAndWifiLocks = { releaseCount++ },
        )

        // Buffering: acquires wake/Wi-Fi locks, does not register noisy receiver yet
        guard.sync(hasPlayingSlot = false, hasActivePlayback = true)
        assertEquals(0, registerCount)
        assertEquals(1, acquireCount)
        assertFalse(guard.noisyReceiverRegistered)
        assertTrue(guard.wakeLocksAcquired)

        // Playing: registers noisy receiver, does not double-acquire wake locks
        guard.sync(hasPlayingSlot = true, hasActivePlayback = true)
        assertEquals(1, registerCount)
        assertEquals(1, acquireCount)
        assertTrue(guard.noisyReceiverRegistered)
        assertTrue(guard.wakeLocksAcquired)

        // Repeated playing ticks are idempotent
        guard.sync(hasPlayingSlot = true, hasActivePlayback = true)
        assertEquals(1, registerCount)
        assertEquals(1, acquireCount)

        // Paused / idle: unregisters noisy receiver and releases wake/Wi-Fi locks
        guard.sync(hasPlayingSlot = false, hasActivePlayback = false)
        assertEquals(1, unregisterCount)
        assertEquals(1, releaseCount)
        assertFalse(guard.noisyReceiverRegistered)
        assertFalse(guard.wakeLocksAcquired)

        // Re-activate then releaseAll() cleans up deterministically
        guard.sync(hasPlayingSlot = true, hasActivePlayback = true)
        assertEquals(2, registerCount)
        assertEquals(2, acquireCount)
        guard.releaseAll()
        assertEquals(2, unregisterCount)
        assertEquals(2, releaseCount)
        assertFalse(guard.noisyReceiverRegistered)
        assertFalse(guard.wakeLocksAcquired)
    }

    @Test
    fun app07And08_thermalDisplayAndCapabilitiesCachesHonorTtlAndInvalidation() {
        val app = Application()
        var clockMs = 10_000L

        // 1. IptvPlayerPool thermal cache (5s TTL + ThermalMonitor push)
        IptvPlayerPool.monotonicClockMsProvider = { clockMs }
        val thermalQueries = AtomicInteger(0)
        assertEquals(
            PowerManager.THERMAL_STATUS_MODERATE,
            IptvPlayerPool.cachedThermalStatus(app) {
                thermalQueries.incrementAndGet()
                PowerManager.THERMAL_STATUS_MODERATE
            },
        )
        assertEquals(1, thermalQueries.get())

        clockMs += 4_999L
        assertEquals(
            PowerManager.THERMAL_STATUS_MODERATE,
            IptvPlayerPool.cachedThermalStatus(app) {
                thermalQueries.incrementAndGet()
                PowerManager.THERMAL_STATUS_SEVERE
            },
        )
        assertEquals("Thermal status must stay cached inside 5s TTL", 1, thermalQueries.get())

        // ThermalMonitor push updates immediately and resets TTL
        IptvPlayerPool.notifyThermalStatus(PowerManager.THERMAL_STATUS_SEVERE)
        assertEquals(
            PowerManager.THERMAL_STATUS_SEVERE,
            IptvPlayerPool.cachedThermalStatus(app) {
                thermalQueries.incrementAndGet()
                PowerManager.THERMAL_STATUS_NONE
            },
        )
        assertEquals(1, thermalQueries.get())

        // After 5s TTL elapses, cache refreshes cleanly
        clockMs += IptvPlayerPool.THERMAL_STATUS_CACHE_TTL_MS
        assertEquals(
            PowerManager.THERMAL_STATUS_NONE,
            IptvPlayerPool.cachedThermalStatus(app) {
                thermalQueries.incrementAndGet()
                PowerManager.THERMAL_STATUS_NONE
            },
        )
        assertEquals(2, thermalQueries.get())

        // 2. IptvPlayerPool primary display metrics cache (3s TTL + explicit invalidation)
        val displayQueries = AtomicInteger(0)
        assertEquals(
            Triple(3840, 2160, 60),
            IptvPlayerPool.queryPrimaryDisplayMaxSizeAndFps(app) {
                displayQueries.incrementAndGet()
                Triple(3840, 2160, 60)
            },
        )
        assertEquals(1, displayQueries.get())

        clockMs += 2_000L
        assertEquals(
            Triple(3840, 2160, 60),
            IptvPlayerPool.queryPrimaryDisplayMaxSizeAndFps(app) {
                displayQueries.incrementAndGet()
                Triple(1920, 1080, 120)
            },
        )
        assertEquals("Display metrics must stay cached inside 3s TTL", 1, displayQueries.get())

        IptvPlayerPool.invalidatePrimaryDisplayCache()
        assertEquals(
            Triple(1920, 1080, 120),
            IptvPlayerPool.queryPrimaryDisplayMaxSizeAndFps(app) {
                displayQueries.incrementAndGet()
                Triple(1920, 1080, 120)
            },
        )
        assertEquals(2, displayQueries.get())

        // 3. DeviceMediaCapabilities dynamic snapshot cache (3s TTL + explicit invalidation)
        DeviceMediaCapabilities.monotonicClockMsProvider = { clockMs }
        val capProbes = AtomicInteger(0)
        val snapA = DeviceCapabilitySnapshot(
            videoCodecs = emptySet(),
            passthroughAudioCodecs = emptySet(),
            supportsDolbyVisionDisplay = true,
            bluetoothAudioActive = false,
        )
        val snapB = DeviceCapabilitySnapshot(
            videoCodecs = emptySet(),
            passthroughAudioCodecs = emptySet(),
            supportsDolbyVisionDisplay = false,
            bluetoothAudioActive = true,
        )
        assertEquals(
            snapA,
            DeviceMediaCapabilities.getOrComputeCachedSnapshot {
                capProbes.incrementAndGet()
                snapA
            },
        )
        assertEquals(1, capProbes.get())

        clockMs += 2_500L
        assertEquals(
            snapA,
            DeviceMediaCapabilities.getOrComputeCachedSnapshot {
                capProbes.incrementAndGet()
                snapB
            },
        )
        assertEquals("Capabilities snapshot must stay cached inside 3s TTL", 1, capProbes.get())

        DeviceMediaCapabilities.invalidateDynamicCache()
        assertEquals(
            snapB,
            DeviceMediaCapabilities.getOrComputeCachedSnapshot {
                capProbes.incrementAndGet()
                snapB
            },
        )
        assertEquals(2, capProbes.get())

        // TTL expiration refreshes cleanly without manual invalidation
        clockMs += DeviceMediaCapabilities.DYNAMIC_SNAPSHOT_TTL_MS
        assertEquals(
            snapA,
            DeviceMediaCapabilities.getOrComputeCachedSnapshot {
                capProbes.incrementAndGet()
                snapA
            },
        )
        assertEquals(3, capProbes.get())
    }
}
