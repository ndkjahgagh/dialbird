package com.dialbird.app.ui

import coil3.annotation.ExperimentalCoilApi
import coil3.disk.DiskCache
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

@OptIn(ExperimentalCoilApi::class)
class ArtworkCacheClearTest {
    private fun DiskCache.put(key: String) {
        val editor = checkNotNull(openEditor(key))
        fileSystem.write(editor.metadata) { writeUtf8("meta") }
        fileSystem.write(editor.data) { writeUtf8("poster") }
        editor.commit()
    }

    private fun DiskCache.has(key: String): Boolean = openSnapshot(key)?.also { it.close() } != null

    @Test
    fun clearingAnOpenCacheEmptiesItAndKeepsItUsable() {
        val root = Files.createTempDirectory("dialbird-artwork-clear-").toFile()
        val host = JvmPlatformArtworkHost(cacheRootDir = root)
        try {
            val disk = checkNotNull(host.defaultImageLoader().diskCache)
            disk.put("before")
            assertTrue(disk.has("before"))
            val retired = File(root, "jellyfin_image_cache_v2_g1_9").apply { mkdirs() }
            File(retired, "old.bin").writeText("old")
            val unrelated = File(root, "startup.json").apply { writeText("keep") }

            host.clearArtworkCaches()

            assertFalse(disk.has("before"))
            assertFalse("A cache directory no loader has open must be removed", retired.exists())
            assertTrue("Other cached files are not artwork", unrelated.isFile)
            disk.put("after")
            assertTrue("The open cache must keep working after it is cleared", disk.has("after"))
        } finally {
            host.shutdown()
            root.deleteRecursively()
        }
    }

    @Test
    fun clearingBeforeAnyLoaderExistsRemovesFilesFromEarlierRuns() {
        val root = Files.createTempDirectory("dialbird-artwork-clear-").toFile()
        val host = JvmPlatformArtworkHost(cacheRootDir = root)
        try {
            val earlier = File(root, "image_cache").apply { mkdirs() }
            File(earlier, "poster.bin").writeText("poster")
            host.clearArtworkCaches()
            assertFalse(earlier.exists())
            assertNotNull(host.defaultImageLoader().diskCache)
            assertNull(host.defaultImageLoader().diskCache?.openSnapshot("poster"))
        } finally {
            host.shutdown()
            root.deleteRecursively()
        }
    }
}
