package com.dialbird.app

import com.dialbird.app.plex.PlexClient
import com.dialbird.app.plex.PlexMediaPart
import com.dialbird.app.plex.PlexMediaVersion
import com.dialbird.app.plex.seekPreviewPath
import kotlin.test.assertEquals
import kotlin.test.assertNull
import org.junit.Test

class PlexSeekPreviewTest {
    private val part = PlexMediaPart(18L, "ignored", durationMs = 8_500L, hasPreviewIndex = true)

    @Test
    fun multipartTimeStartsAtZeroOnEachPartAndCannotExceedTitle() {
        val version = PlexMediaVersion(parts = listOf(part, part.copy(id = 24L)))
        assertEquals("/library/parts/18/indexes/sd/8000", version.seekPreviewPath(8_499))
        assertEquals("/library/parts/24/indexes/sd/0", version.seekPreviewPath(8_500))
        assertNull(version.seekPreviewPath(-1))
        assertNull(version.seekPreviewPath(17_000))
    }

    @Test
    fun missingOrInaccessibleIndexFallsBackToTimeOnly() {
        assertNull(PlexMediaVersion(parts = listOf(part.copy(hasPreviewIndex = false))).seekPreviewPath(0))
        assertNull(PlexMediaVersion(parts = listOf(part.copy(accessible = false))).seekPreviewPath(0))
        assertNull(PlexMediaVersion(parts = listOf(part.copy(durationMs = 0), part)).seekPreviewPath(10))
    }

    @Test
    fun useOnlyAnAdvertisedIndexAndTheNumericPartId() {
        val data = """{"MediaContainer":{"Metadata":[{"ratingKey":"7","title":"Demo","type":"movie",
            "Media":[{"Part":[{"id":34,"key":"https://invalid.example/other","indexes":"sd"}]}]}]}}"""
        val version = PlexClient.parseMetadataListResponse(data).single().primaryMedia!!
        assertEquals("/library/parts/34/indexes/sd/2000", version.seekPreviewPath(3050))
    }
}
