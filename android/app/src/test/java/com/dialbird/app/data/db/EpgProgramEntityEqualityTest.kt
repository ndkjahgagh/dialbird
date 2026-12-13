package com.dialbird.app.data.db

import java.lang.reflect.Modifier
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

/**
 * EpgProgramEntity is listed as stable in compose_stability.conf, so Compose skips on equals().
 * equals() must therefore cover the hidden displayOffsetSeconds that providerStart/EndEpochSec use.
 */
class EpgProgramEntityEqualityTest {
    private fun prog(start: Long, end: Long) = EpgProgramEntity(
        sourceId = "s", tvgIdLower = "t", startEpochSec = start, endEpochSec = end, title = "News",
    )

    @Test fun sameVisibleTimesButDifferentOffsetAreNotEqual() {
        // Provider 1000..2000 shown at +60 s, versus provider 940..1940 shown at +120 s:
        // both display 1060..2060 with id = 0, the StartupCatalogCache rebuild case.
        val a = prog(1_000, 2_000).withDisplayOffsetSeconds(60)
        val b = prog(940, 1_940).withDisplayOffsetSeconds(120)
        assertEquals(a.startEpochSec, b.startEpochSec)
        assertEquals(a.endEpochSec, b.endEpochSec)
        assertNotEquals(a.providerStartEpochSec(), b.providerStartEpochSec())
        assertNotEquals(a, b)
    }

    @Test fun equalCopiesStayEqualWithMatchingHashCodes() {
        val a = prog(1_000, 2_000).withDisplayOffset(5)
        val b = prog(1_000, 2_000).withDisplayOffset(5)
        assertEquals(a, b)
        assertEquals(a.hashCode(), b.hashCode())
        assertEquals(prog(1_000, 2_000), prog(1_000, 2_000))
        assertNotEquals(prog(1_000, 2_000), prog(1_000, 2_000).copy(title = "Other"))
    }

    @Test fun equalsCoversEveryInstanceField() {
        // If this fails, a field was added or removed: update EpgProgramEntity.equals() and this list.
        val fields = EpgProgramEntity::class.java.declaredFields
            .filter { !Modifier.isStatic(it.modifiers) && !it.isSynthetic }
            .map { it.name }
            .toSet()
        assertEquals(
            setOf(
                "id", "sourceId", "tvgIdLower", "startEpochSec", "endEpochSec", "title", "subtitle",
                "description", "category", "isLive", "isNew", "iconUrl", "normBlob", "isSpecificMatchup",
                "displayOffsetSeconds", "feedKey",
            ),
            fields,
        )
    }
}
