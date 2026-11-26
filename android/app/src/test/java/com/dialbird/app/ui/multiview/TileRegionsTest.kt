package com.dialbird.app.ui.multiview

import androidx.compose.ui.unit.IntRect
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TileRegionsTest {
    @Test fun splitFollowsWindowOrientation() {
        val portrait = tileRegions("2-split", 393, 852, 2, 4)
        assertEquals(393, portrait.first().width)
        assertTrue(portrait.first().bottom < portrait.last().top)
        val landscape = tileRegions("2-split", 852, 393, 2, 4)
        assertEquals(393, landscape.first().height)
        assertTrue(landscape.first().right < landscape.last().left)
    }

    @Test fun allLayoutsRespectAnOffCenterSeparatingFold() {
        val hinges = listOf(IntRect(310, 0, 330, 800) to true, IntRect(0, 295, 900, 305) to false)
        for ((hinge, vertical) in hinges) {
            for ((layout, count) in listOf("1+3" to 4, "2x2" to 4, "2-split" to 2)) {
                val regions = tileRegions(layout, 900, 800, count, 4, hinge, vertical)
                assertEquals(count, regions.size)
                regions.forEach { tile ->
                    assertTrue(tile.width > 0 && tile.height > 0)
                    assertTrue(if (vertical) tile.right <= hinge.left || tile.left >= hinge.right
                        else tile.bottom <= hinge.top || tile.top >= hinge.bottom)
                }
            }
        }
    }
}
