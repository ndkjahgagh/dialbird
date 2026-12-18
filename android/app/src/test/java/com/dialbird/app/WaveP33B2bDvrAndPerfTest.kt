package com.dialbird.app

import com.dialbird.app.data.config.BackgroundSyncScope
import com.dialbird.app.data.config.PlexConfig
import com.dialbird.app.data.config.SmbDvrConfig
import com.dialbird.app.data.db.ClassificationMode
import com.dialbird.app.data.db.ExtraEpgSourceEntity
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.db.SourceType
import com.dialbird.app.data.ingest.AndroidArtworkLoaders
import com.dialbird.app.data.ingest.PeriodicSyncWorker
import com.dialbird.app.recording.PlexSmbDataSourceFactory
import com.dialbird.app.recording.RecordingScheduler
import com.dialbird.app.recording.SmbDataSourceFactory
import com.dialbird.app.recording.SmbReadSession
import com.dialbird.app.recording.SmbSessionPool
import com.dialbird.app.vm.LaunchSyncAction
import com.dialbird.app.vm.LaunchSyncPolicy
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.concurrent.atomic.AtomicInteger

class WaveP33B2bDvrAndPerfTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    // ==================== M129: Exact alarm start denial policy ====================

    @Test
    fun m129_shouldKeepScheduledOnStartDenied_whenBootRecoveryOrMissingExactAlarmAccess() {
        assertTrue(RecordingScheduler.shouldKeepScheduledOnStartDenied(fromBootRecovery = true, hasExactAlarmAccess = true))
        assertTrue(RecordingScheduler.shouldKeepScheduledOnStartDenied(fromBootRecovery = false, hasExactAlarmAccess = false))
        assertTrue(RecordingScheduler.shouldKeepScheduledOnStartDenied(fromBootRecovery = true, hasExactAlarmAccess = false))
        assertFalse(RecordingScheduler.shouldKeepScheduledOnStartDenied(fromBootRecovery = false, hasExactAlarmAccess = true))
    }

    // ==================== P57 & M130: SMB Media3 session pooling & growing refresh ====================

    @Test
    fun p57_smbSessionPool_reusesSessionAcrossSeeksAndRefreshesGrowingLength() {
        val openCount = AtomicInteger(0)
        val refreshCount = AtomicInteger(0)
        var simulatedFileLen = 64L
        val payload = ByteArray(128) { it.toByte() }
        val pool = SmbSessionPool(
            sessionOpener = { _, _ ->
                openCount.incrementAndGet()
                object : SmbReadSession {
                    override val fileLength: Long get() = simulatedFileLen
                    override fun refreshFileLength(): Long {
                        refreshCount.incrementAndGet()
                        return simulatedFileLen
                    }
                    override fun readAt(offset: Long, dst: ByteArray, dstOffset: Int, length: Int): Int {
                        if (offset >= simulatedFileLen) return 0
                        val avail = minOf(length.toLong(), simulatedFileLen - offset).toInt()
                        System.arraycopy(payload, offset.toInt(), dst, dstOffset, avail)
                        return avail
                    }
                    override fun close() = Unit
                }
            },
            idleTtlMs = 20_000L,
            maxIdlePerRoute = 2,
            maxTotalIdle = 4,
            enableBackgroundReaper = false,
        )
        try {
            val cfg = SmbDvrConfig(enabled = true, host = "192.168.1.50", share = "dvr")
            val routeKey = "target-1|show\\stream.ts"
            val buf = ByteArray(16)

            // 1st acquire: fresh session
            pool.acquire(routeKey, cfg, "show\\stream.ts").use { lease ->
                assertFalse(lease.reused)
                assertEquals(64L, lease.session.fileLength)
                assertEquals(16, lease.session.readAt(0L, buf, 0, 16))
            }
            assertEquals(1, openCount.get())
            assertEquals(0, refreshCount.get())

            // Simulate remote file growth and re-acquire -> reuses session and refreshFileLength() reports new size
            simulatedFileLen = 128L
            pool.acquire(routeKey, cfg, "show\\stream.ts").use { lease ->
                assertTrue("Second seek should reuse pooled SMB session", lease.reused)
                assertEquals(128L, lease.session.refreshFileLength())
                assertEquals(16, lease.session.readAt(96L, buf, 0, 16))
                assertEquals(96.toByte(), buf[0])
            }
            assertEquals(1, openCount.get())
            assertEquals(1, refreshCount.get())

            // Verify DataSource factories accept the shared pool cleanly (P57)
            val dvrFactory = SmbDataSourceFactory(
                configProvider = { cfg },
                relativePath = "show\\stream.ts",
                isGrowingProvider = { false },
                sessionPool = pool,
            )
            assertNotNull(dvrFactory.createDataSource())
        } finally {
            pool.close()
        }
    }

    @Test
    fun p57_smbSessionPool_evictsBrokenSessionAndOpensFreshOnNextAcquire() {
        val openCount = AtomicInteger(0)
        val closeCount = AtomicInteger(0)
        val pool = SmbSessionPool(
            sessionOpener = { _, _ ->
                openCount.incrementAndGet()
                object : SmbReadSession {
                    override val fileLength: Long get() = 64L
                    override fun readAt(offset: Long, dst: ByteArray, dstOffset: Int, length: Int): Int = 0
                    override fun close() {
                        closeCount.incrementAndGet()
                    }
                }
            },
            idleTtlMs = 20_000L,
            maxIdlePerRoute = 2,
            maxTotalIdle = 4,
            enableBackgroundReaper = false,
        )
        try {
            val cfg = SmbDvrConfig(enabled = true, host = "192.168.1.20", share = "media")
            val routeKey = "plex-1|Movies\\Test.mkv"

            // 1st acquire/close -> returned to idle pool
            pool.acquire(routeKey, cfg, "Movies\\Test.mkv").use { lease ->
                assertFalse(lease.reused)
            }
            assertEquals(1, openCount.get())
            assertEquals(0, closeCount.get())

            // 2nd acquire -> reused, then marked broken on I/O failure -> closed on release
            pool.acquire(routeKey, cfg, "Movies\\Test.mkv").use { lease ->
                assertTrue(lease.reused)
                lease.markBroken()
            }
            assertEquals("Broken pooled session must be closed on release", 1, closeCount.get())

            // 3rd acquire -> must open fresh session
            pool.acquire(routeKey, cfg, "Movies\\Test.mkv").use { lease ->
                assertFalse(lease.reused)
            }
            assertEquals(2, openCount.get())

            // Verify PlexSmbDataSourceFactory wires the shared pool cleanly
            val plexFactory = PlexSmbDataSourceFactory(
                plexConfigProvider = { PlexConfig(lanBaseUrls = listOf("http://192.168.1.20:32400")) },
                sessionPool = pool,
            )
            assertNotNull(plexFactory.createDataSource())
        } finally {
            pool.close()
        }
    }

    // ==================== M190 & P25: PeriodicSyncWorker retry skip & staleness tolerance ====================

    @Test
    fun m190_shouldSkipIptvPassOnRetry_respectsAttemptCountAndWindow() {
        val now = 10_000_000L
        assertFalse(PeriodicSyncWorker.shouldSkipIptvPassOnRetry(0, now - 60_000L, now))
        assertFalse(PeriodicSyncWorker.shouldSkipIptvPassOnRetry(1, 0L, now))
        assertTrue(PeriodicSyncWorker.shouldSkipIptvPassOnRetry(1, now - 5L * 60_000L, now))
        assertFalse(
            PeriodicSyncWorker.shouldSkipIptvPassOnRetry(
                1,
                now - PeriodicSyncWorker.IPTV_RETRY_SKIP_WINDOW_MS - 1L,
                now,
            ),
        )
        assertFalse(PeriodicSyncWorker.shouldSkipIptvPassOnRetry(1, now + 5_000L, now))
    }

    @Test
    fun p25_launchSyncPolicy_toleranceFractionSkipsFreshSourcesAndTargetsOnlyDueIds() {
        val nowSec = 1_700_100_000L
        // 12h interval * 0.75 tolerance = 9h (32,400s)
        val freshSrc = PlaylistSourceEntity(
            id = "src-fresh",
            name = "Fresh",
            sourceType = SourceType.M3U_PLAYLIST.name,
            classificationMode = ClassificationMode.RAW_PROVIDER_SMART_FILTER.name,
            enabled = true,
            lastSyncEpochSec = nowSec - (4L * 3600L), // 4h ago -> not due
        )
        val staleSrc = PlaylistSourceEntity(
            id = "src-stale",
            name = "Stale",
            sourceType = SourceType.M3U_PLAYLIST.name,
            classificationMode = ClassificationMode.RAW_PROVIDER_SMART_FILTER.name,
            enabled = true,
            lastSyncEpochSec = nowSec - (10L * 3600L), // 10h ago -> due under 0.75 tolerance
        )
        val freshExtra = ExtraEpgSourceEntity(
            id = "epg-fresh",
            name = "Fresh EPG",
            epgUrl = "",
            enabled = true,
            lastSyncEpochSec = nowSec - (2L * 3600L),
        )

        val allFreshPlan = LaunchSyncPolicy.planDueSources(
            enabled = listOf(freshSrc),
            extraEnabled = listOf(freshExtra),
            nowSec = nowSec,
            intervalHours = 12,
            scope = BackgroundSyncScope.FULL_CATALOG_AND_EPG,
            toleranceFraction = PeriodicSyncWorker.BG_SYNC_STALENESS_TOLERANCE_FRACTION,
        )
        assertEquals(LaunchSyncAction.NONE, allFreshPlan.action)

        val mixedPlan = LaunchSyncPolicy.planDueSources(
            enabled = listOf(freshSrc, staleSrc),
            extraEnabled = listOf(freshExtra),
            nowSec = nowSec,
            intervalHours = 12,
            scope = BackgroundSyncScope.FULL_CATALOG_AND_EPG,
            toleranceFraction = PeriodicSyncWorker.BG_SYNC_STALENESS_TOLERANCE_FRACTION,
        )
        assertEquals(LaunchSyncAction.FULL_SYNC, mixedPlan.action)
        assertEquals(setOf("src-stale"), mixedPlan.duePlaylistIds)
        assertEquals(emptySet<String>(), mixedPlan.dueExtraEpgIds)
    }

    // ==================== P60: Stable origin+user scoped Jellyfin disk cache ====================

    @Test
    fun p60_stableJellyfinCacheDir_isDeterministicAndScopedByOriginAndUser() {
        val root = tempFolder.newFolder("cache")
        val originA = "https://jellyfin.example.com:8920".toHttpUrl()
        val originB = "https://jellyfin-other.example.com:8920".toHttpUrl()

        val dirA1 = AndroidArtworkLoaders.stableJellyfinCacheDir(root, originA, userScope = "user-1")
        val dirA1Again = AndroidArtworkLoaders.stableJellyfinCacheDir(root, originA, userScope = "user-1")
        val dirA2 = AndroidArtworkLoaders.stableJellyfinCacheDir(root, originA, userScope = "user-2")
        val dirB1 = AndroidArtworkLoaders.stableJellyfinCacheDir(root, originB, userScope = "user-1")

        assertEquals(dirA1.name, dirA1Again.name)
        assertNotEquals(dirA1.name, dirA2.name)
        assertNotEquals(dirA1.name, dirB1.name)

        // Ensure collectRetiredJellyfinCacheDirs preserves active v4 dir and retires old v4 dirs
        dirA1.mkdirs()
        dirA2.mkdirs()
        val retired = AndroidArtworkLoaders.collectRetiredJellyfinCacheDirs(
            cacheRoot = root,
            retiredDir = null,
            activeDirName = dirA1.name,
        )
        assertTrue(dirA1.exists())
        assertEquals(1, retired.size)
        assertFalse(dirA2.exists()) // renamed to trash
    }
}
