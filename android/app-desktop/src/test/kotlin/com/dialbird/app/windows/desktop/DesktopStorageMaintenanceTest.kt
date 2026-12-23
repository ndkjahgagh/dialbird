package com.dialbird.app.windows.desktop

import com.dialbird.app.data.windows.WindowsPlatformPaths
import com.dialbird.app.data.windows.WindowsPreferencesStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class DesktopStorageMaintenanceTest {
    private fun write(dir: File, name: String, bytes: Int): File {
        dir.mkdirs()
        return File(dir, name).apply { writeBytes(ByteArray(bytes)) }
    }

    @Test
    fun sizesAreGroupedAndCleaningLeavesRecordingsAndDownloads() {
        val root = Files.createTempDirectory("dialbird-storage-").toFile()
        try {
            val paths = WindowsPlatformPaths.detect(root).ensureDirectories()
            var artworkClears = 0
            val host = WindowsStorePlatformHost(
                paths = paths,
                prefs = WindowsPreferencesStore(paths),
                onClearArtworkCache = { artworkClears++ },
            )
            write(File(paths.cacheDir, "image_cache"), "a.bin", 10)
            write(File(paths.cacheDir, "jellyfin_image_cache_v2"), "b.bin", 20)
            val live = write(File(paths.cacheDir, "mpv-cache/slot-0"), "c.bin", 30)
            val saved = write(File(paths.cacheDir, "mpv-saved-cache"), "d.bin", 40)
            val download = write(paths.downloadsDir, "movie.mkv", 50)
            val recording = write(paths.recordingsDir, "show.ts", 60)

            val sizes = host.measureStorageDirSizes()
            assertEquals(30L, sizes.artworkCacheBytes)
            assertEquals(70L, sizes.playbackCacheBytes)
            assertEquals(50L, sizes.offlineDownloadsBytes)
            assertEquals(60L, sizes.recordingsBytes)
            assertTrue(host.usableDiskBytes() > 0L)

            host.clearArtworkCache()
            host.clearPlaybackCache()
            assertEquals(1, artworkClears)
            assertFalse(live.exists())
            assertFalse(saved.exists())
            assertTrue(download.isFile)
            assertTrue(recording.isFile)
        } finally {
            root.deleteRecursively()
        }
    }
}
