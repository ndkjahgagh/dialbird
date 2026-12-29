package com.dialbird.app.player

import java.io.File
import java.util.concurrent.Executors
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class MpvSubtitleFontsTest {
    @get:Rule val temp = TemporaryFolder()
    private val base = mapOf("sub-font-provider" to "none", "sub-fonts-dir" to "/system/fonts", "sub-ass-override" to "no")

    @Test
    fun concurrentNativeSlotsGetTheSamePrivateConfigAndPreserveStyles() {
        val cache = temp.newFolder("slot&cache")
        val workers = Executors.newFixedThreadPool(4)
        try {
            val slots = List(4) { workers.submit<Map<String, String>> { MpvSubtitleFonts.configure(base, cache) } }
            val options = slots.map { it.get() }.distinct().single()
            assertEquals("fontconfig", options["sub-font-provider"])
            assertEquals("no", options["sub-ass-override"])
            assertFalse("sub-fonts-dir" in options)
            val directory = File(options.getValue("config-dir"))
            assertEquals(cache, directory.parentFile)
            val config = File(directory, "fonts.conf")
            val parsed = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(config)
            assertEquals("/system/fonts", parsed.getElementsByTagName("dir").item(0).textContent)
            val fontCache = File(parsed.getElementsByTagName("cachedir").item(0).textContent)
            assertEquals(directory, fontCache.parentFile)
            assertTrue(fontCache.isDirectory)
            assertTrue(config.delete())
            assertEquals(options, MpvSubtitleFonts.configure(base, cache))
            assertTrue(config.isFile)
        } finally {
            workers.shutdownNow()
        }
    }

    @Test
    fun unavailableCacheRetainsTheNoProbeFallback() {
        assertEquals(base, MpvSubtitleFonts.configure(base, temp.newFile("blocked")))
    }
}
