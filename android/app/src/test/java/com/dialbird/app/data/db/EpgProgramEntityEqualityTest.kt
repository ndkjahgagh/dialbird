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

    @Test fun equalsBehavesCorrectlyAcrossEveryFieldMutationAndCopyOffsetSemantics() {
        val rawBase = EpgProgramEntity(
            id = 10L,
            sourceId = "s1",
            tvgIdLower = "espn.us",
            startEpochSec = 1_000L,
            endEpochSec = 2_000L,
            title = "News",
            subtitle = "Sub",
            description = "Desc",
            category = "Cat",
            isLive = false,
            isNew = false,
            iconUrl = "https://cdn.example.com/1.png",
            normBlob = "news",
            isSpecificMatchup = false,
            feedKey = 42L,
            catchupId = "cu-1",
            contentRating = "TV-PG",
            isPreviouslyShown = false,
            isPremiere = false,
            originalAirDate = "20261218",
        )
        val base = rawBase.withDisplayOffsetSeconds(120L)

        val variants = listOf(
            "id" to rawBase.copy(id = 11L).withDisplayOffsetSeconds(120L),
            "sourceId" to base.copyPreservingDisplayOffset(sourceId = "s2"),
            "tvgIdLower" to base.copyPreservingDisplayOffset(tvgIdLower = "abc.us"),
            "startEpochSec" to rawBase.copy(startEpochSec = rawBase.startEpochSec + 1L).withDisplayOffsetSeconds(120L),
            "endEpochSec" to rawBase.copy(endEpochSec = rawBase.endEpochSec + 1L).withDisplayOffsetSeconds(120L),
            "title" to rawBase.copy(title = "Other").withDisplayOffsetSeconds(120L),
            "subtitle" to rawBase.copy(subtitle = "OtherSub").withDisplayOffsetSeconds(120L),
            "description" to rawBase.copy(description = "OtherDesc").withDisplayOffsetSeconds(120L),
            "category" to rawBase.copy(category = "Sports").withDisplayOffsetSeconds(120L),
            "isLive" to rawBase.copy(isLive = true).withDisplayOffsetSeconds(120L),
            "isNew" to rawBase.copy(isNew = true).withDisplayOffsetSeconds(120L),
            "iconUrl" to rawBase.copy(iconUrl = "https://cdn.example.com/2.png").withDisplayOffsetSeconds(120L),
            "normBlob" to rawBase.copy(normBlob = "other").withDisplayOffsetSeconds(120L),
            "isSpecificMatchup" to rawBase.copy(isSpecificMatchup = true).withDisplayOffsetSeconds(120L),
            "feedKey" to base.copyPreservingDisplayOffset(feedKey = 99L),
            "catchupId" to rawBase.copy(catchupId = "cu-2").withDisplayOffsetSeconds(120L),
            "contentRating" to rawBase.copy(contentRating = "TV-MA").withDisplayOffsetSeconds(120L),
            "isPreviouslyShown" to rawBase.copy(isPreviouslyShown = true).withDisplayOffsetSeconds(120L),
            "isPremiere" to rawBase.copy(isPremiere = true).withDisplayOffsetSeconds(120L),
            "originalAirDate" to rawBase.copy(originalAirDate = "20250101").withDisplayOffsetSeconds(120L),
            "displayOffsetSeconds" to base.withDisplayOffsetSeconds(180L),
        )
        for ((fieldName, mutated) in variants) {
            assertNotEquals("Expected equals() to detect mutation of $fieldName", base, mutated)
        }

        // copyPreservingDisplayOffset retains hidden displayOffsetSeconds, while standard .copy() resets it to 0.
        val preserved = base.copyPreservingDisplayOffset(sourceId = "s1")
        assertEquals(base, preserved)
        assertEquals(base.providerStartEpochSec(), preserved.providerStartEpochSec())
        val plainCopy = base.copy(sourceId = "s1")
        assertNotEquals("Standard data-class copy resets displayOffsetSeconds so equals() must detect drift", base, plainCopy)

        // Guard against newly added fields missing from equals() and mutation matrix above.
        val fields = EpgProgramEntity::class.java.declaredFields
            .filter { !Modifier.isStatic(it.modifiers) && !it.isSynthetic }
            .map { it.name }
            .toSet()
        assertEquals(variants.map { it.first }.toSet(), fields)
    }
}
