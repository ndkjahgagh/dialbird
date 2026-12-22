package com.dialbird.app.data.db

import java.nio.file.Files
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame
import kotlin.test.assertTrue

class ChannelCatalogReaderTest {
    @Test fun reloadReusesUnchangedRowsAcrossPageBoundaries() = runBlocking {
        val dir = Files.createTempDirectory("catalog-reload").toFile()
        val db = DialbirdDatabase.buildJvmDatabase(dir.resolve("fixture.db"))
        try {
            val count = System.getProperty("dialbird.catalog.rows")?.toIntOrNull() ?: 2050
            db.playlistSourceDao().upsert(PlaylistSourceEntity("s", "Test", "M3U_PLAYLIST", "RAW_PROVIDER_SMART_FILTER"))
            for (first in 0 until count step 500) {
                db.channelDao().insertBatch((first until minOf(count, first + 500)).map { i ->
                    val text = "test channel $i news regional hd"
                    ChannelEntity(
                        channelId = "ch-$i", sourceId = "s", title = "Test Channel $i", tvgName = "Test Channel $i",
                        streamRef = "https://example.com/live/$i/" + "x".repeat(96), rawGroup = "News",
                        logoUrl = "https://example.com/logos/$i.png", tvgId = "guide.$i", tvgIdLower = "guide.$i",
                        normBlob = text, paddedBlob = " $text ", sortOrder = count - i,
                    )
                })
            }
            val previous = db.readChannelCatalog().associateBy { it.channelId }
            assertEquals(count, previous.size)
            db.channelDao().insertBatch(listOf(previous.getValue("ch-0").copy(title = "Changed")))
            val refreshed = db.readChannelCatalog(previous)
            assertEquals(count, refreshed.size)
            assertEquals("Changed", refreshed.last().title)
            assertTrue(refreshed.zipWithNext { a, b -> a.sortOrder < b.sortOrder }.all { it })
            for (row in refreshed.dropLast(1)) assertSame(previous[row.channelId], row)
            println("catalog=$count shared=" + (count - 1) + " heapLimit=" + Runtime.getRuntime().maxMemory())
        } finally {
            db.close()
            dir.deleteRecursively()
        }
        Unit
    }
}
