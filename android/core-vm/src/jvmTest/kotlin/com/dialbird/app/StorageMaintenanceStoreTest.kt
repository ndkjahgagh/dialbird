package com.dialbird.app

import com.dialbird.app.data.db.StorageMaintenancePolicy.QuickCleanResult
import com.dialbird.app.player.api.PlayerSlotState
import com.dialbird.app.player.api.SlotPlaybackStatus
import com.dialbird.app.vm.core.JvmSourceSyncPlatform
import com.dialbird.app.vm.core.SourceSyncPlatform
import com.dialbird.app.vm.core.StorePlatformHost
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import java.util.concurrent.atomic.AtomicInteger

class StorageMaintenanceStoreTest {
    private class StoragePlatform : ControllableStorePlatformHost() {
        val artworkClears = AtomicInteger()
        val playbackClears = AtomicInteger()
        val directoryWalks = AtomicInteger()

        override fun clearArtworkCache() {
            artworkClears.incrementAndGet()
        }

        override fun clearPlaybackCache() {
            playbackClears.incrementAndGet()
        }

        override fun measureStorageDirSizes(): StorePlatformHost.StorageDirSizes {
            directoryWalks.incrementAndGet()
            return StorePlatformHost.StorageDirSizes(
                walBytes = 1L,
                artworkCacheBytes = 2L,
                playbackCacheBytes = 3L,
                offlineDownloadsBytes = 4L,
                recordingsBytes = 5L,
            )
        }

        override fun usableDiskBytes(): Long = Long.MAX_VALUE
    }

    @Test
    fun breakdownCombinesDatabaseAndDirectorySizes() {
        val platform = StoragePlatform()
        runIsolatedStoreTest(platform = platform) { store, _, _, _, _, _ ->
            val breakdown = assertNotNull(store.measureStorageBreakdown())
            assertTrue(breakdown.databaseBytes > 0L)
            assertEquals(2L, breakdown.artworkCacheBytes)
            assertEquals(3L, breakdown.playbackCacheBytes)
            assertEquals(breakdown.databaseBytes + 15L, breakdown.totalAppManagedBytes)
            assertEquals(Long.MAX_VALUE, breakdown.usableDiskBytes)
        }
    }

    @Test
    fun compactingReadsFreeSpaceWithoutWalkingDirectories() {
        val platform = StoragePlatform()
        runIsolatedStoreTest(platform = platform) { store, _, _, _, _, _ ->
            assertNotNull(store.runSafeVacuum())
            assertEquals(0, platform.directoryWalks.get())
        }
    }

    @Test
    fun quickCleanClearsEveryTemporaryCacheWhenNothingIsOpen() {
        val platform = StoragePlatform()
        val startupClears = AtomicInteger()
        val syncPlatform = object : SourceSyncPlatform by JvmSourceSyncPlatform() {
            override fun clearStartupCache() {
                startupClears.incrementAndGet()
            }
        }
        runIsolatedStoreTest(platform = platform, sourceSyncPlatform = syncPlatform) { store, _, _, _, _, _ ->
            assertEquals(QuickCleanResult.CLEARED, store.quickCleanCaches())
            assertEquals(1, platform.artworkClears.get())
            assertEquals(1, platform.playbackClears.get())
            assertTrue(awaitCondition { startupClears.get() > 0 })
        }
    }

    @Test
    fun quickCleanKeepsPlaybackFilesForPausedMediaAndSavedRecordings() {
        val platform = StoragePlatform()
        runIsolatedStoreTest(platform = platform) { store, _, engine, _, _, _ ->
            engine.seedSlotState(PlayerSlotState(slotId = 0, status = SlotPlaybackStatus.READY, playWhenReady = false))
            assertEquals(QuickCleanResult.PLAYBACK_FILES_KEPT, store.quickCleanCaches())

            engine.releaseSlot(0)
            store.setSavedRecordingOpen(true)
            assertEquals(QuickCleanResult.PLAYBACK_FILES_KEPT, store.quickCleanCaches())
            assertEquals(2, platform.artworkClears.get())
            assertEquals(0, platform.playbackClears.get())

            store.setSavedRecordingOpen(false)
            assertEquals(QuickCleanResult.CLEARED, store.quickCleanCaches())
            assertEquals(1, platform.playbackClears.get())
        }
    }

    @Test
    fun lockedSettingsRefuseMeasuringAndCleaning() {
        val platform = StoragePlatform()
        runIsolatedStoreTest(platform = platform) { store, _, _, _, _, _ ->
            store.submitParentPin("1357", create = true)
            store.lockParentalControls()
            assertTrue(store.uiState.value.isMutationRestricted)

            assertNull(store.measureStorageBreakdown())
            assertNull(store.quickCleanCaches())
            assertEquals(0, platform.directoryWalks.get())
            assertEquals(0, platform.artworkClears.get())
            assertEquals(0, platform.playbackClears.get())
        }
    }
}
