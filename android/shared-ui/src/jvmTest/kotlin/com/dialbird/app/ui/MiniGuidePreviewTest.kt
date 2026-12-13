package com.dialbird.app.ui

import com.dialbird.app.data.db.EpgProgramEntity
import com.dialbird.app.ui.player.miniGuideUpcoming
import org.junit.Assert.assertEquals
import org.junit.Test

class MiniGuidePreviewTest {
    @Test
    fun usesAbsoluteStartAcrossMidnightAndGapsWithoutRepeatingASlot() {
        fun show(time: Long, name: String, end: Long = time + 60L) =
            EpgProgramEntity(sourceId = "src", tvgIdLower = "service", startEpochSec = time, endEpochSec = end, title = name)
        val rows = listOf(
            show(86460, "Later"), show(86400, "Midnight"), show(86340, "Now"),
            show(86400, "Duplicate"), show(86430, "Invalid", 86430), show(88800, "After gap"),
        )
        assertEquals(listOf("Midnight", "Later"), miniGuideUpcoming(rows, 86400).map { it.title })
        assertEquals(listOf("After gap"), miniGuideUpcoming(rows, 86520).map { it.title })
        assertEquals(emptyList<String>(), miniGuideUpcoming(rows, 90000).map { it.title })
    }
}
