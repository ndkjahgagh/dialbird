package com.dialbird.app

import com.dialbird.app.plex.PlexMediaItem
import com.dialbird.app.plex.PlexMediaPart
import com.dialbird.app.plex.PlexMediaVersion
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame
import kotlin.test.assertTrue

class PlexVersionSelectionTest {
    private fun part(id: Long, exists: Boolean = true) = PlexMediaPart(id, "/library/parts/$id/file.mkv", exists = exists)

    private fun movie(vararg versions: PlexMediaVersion) =
        PlexMediaItem(ratingKey = "1", key = "/library/metadata/1", type = "movie", title = "Movie", media = versions.toList())

    @Test
    fun aTitleWithOnePlayableVersionOffersNoChoice() {
        assertTrue(movie().selectableVersions.isEmpty())
        assertTrue(movie(PlexMediaVersion(1L, parts = listOf(part(10)))).selectableVersions.isEmpty())
        // The files of a split title are one version.
        assertTrue(movie(PlexMediaVersion(1L, parts = listOf(part(10), part(11)))).selectableVersions.isEmpty())
        assertTrue(
            movie(
                PlexMediaVersion(1L, parts = listOf(part(10))),
                PlexMediaVersion(2L, parts = listOf(part(20, exists = false))),
                PlexMediaVersion(3L),
            ).selectableVersions.isEmpty(),
        )
    }

    @Test
    fun choosingAVersionMakesItsFirstPlayableFilePrimary() {
        val title = movie(
            PlexMediaVersion(1L, parts = listOf(part(10)), selected = true),
            PlexMediaVersion(2L, parts = listOf(part(20), part(21))),
        )
        assertEquals(listOf(10L, 20L), title.selectableVersions.map { it.startPart?.id })
        assertEquals(10L, title.primaryPart?.id)
        assertEquals(20L, title.withSelectedVersion(20L).primaryPart?.id)
        // Any file of a split version identifies it.
        assertEquals(20L, title.withSelectedVersion(21L).primaryPart?.id)
        assertEquals(10L, title.withSelectedVersion(20L).withSelectedVersion(10L).primaryPart?.id)
        assertSame(title, title.withSelectedVersion(99L))
        assertSame(title, title.withSelectedVersion(0L))
    }
}
