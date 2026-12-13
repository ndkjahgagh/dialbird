package com.dialbird.app.vod

import com.dialbird.app.data.config.SourceSecrets
import com.dialbird.app.data.config.StreamFieldCipher
import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.db.SourceType
import kotlinx.coroutines.test.runTest
import okio.Buffer
import okio.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class Db01M3uVodSealingTest {

    @Test
    fun m3uMoviesAndSeriesEpisodesSealAtLoadBoundaryAndResolveWithConfiguredStorageKey() = runTest {
        val m3u = """
            #EXTM3U
            #EXTINF:-1 group-title="Movies",Test Movie 2026
            https://media.example.com/movies/film.mp4
            #EXTINF:-1 group-title="Series",Test Show S01E02
            https://media.example.com/series/show_s01e02.mkv
        """.trimIndent()

        val repo = IptvVodRepository.withLocalSourceOpener(
            localSourceOpener = { Buffer().writeUtf8(m3u) },
        )
        val source = PlaylistSourceEntity(
            id = "src_m3u_vod",
            name = "My M3U",
            sourceType = SourceType.M3U_PLAYLIST.name,
            classificationMode = "KEEP_GROUPS",
            enabled = true,
        )
        val secrets = SourceSecrets(
            playlistUrl = "file:///test-vod.m3u",
            streamStorageKey = StreamFieldCipher.newKey(),
        )

        val moviePage = repo.getItemsAsync(
            source = source,
            secrets = secrets,
            kind = VodKind.MOVIE,
            categoryId = "Movies",
            categoryName = "Movies",
            globalDefaultUserAgent = "DialbirdTest/1.0",
        )
        assertEquals(1, moviePage.items.size)
        val movie = moviePage.items.single()
        assertTrue(StreamFieldCipher.isSealed(movie.streamRef), "M3U movie streamRef must be sealed")
        val resolvedMovie = repo.resolvePlaybackAtDnsIndex(
            source = source,
            secrets = secrets,
            item = movie,
            globalDefaultUserAgent = "DialbirdTest/1.0",
        )
        assertEquals("https://media.example.com/movies/film.mp4", resolvedMovie.url)

        val seriesPage = repo.getItemsAsync(
            source = source,
            secrets = secrets,
            kind = VodKind.SERIES,
            categoryId = "Series",
            categoryName = "Series",
            globalDefaultUserAgent = "DialbirdTest/1.0",
        )
        assertEquals(1, seriesPage.items.size)
        val detail = repo.getDetailAsync(
            source = source,
            secrets = secrets,
            item = seriesPage.items.single(),
            globalDefaultUserAgent = "DialbirdTest/1.0",
        )
        val ep = detail.seasons.values.flatten().single()
        assertTrue(StreamFieldCipher.isSealed(ep.streamRef), "M3U episode streamRef must be sealed")
        val resolvedEp = repo.resolvePlaybackAtDnsIndex(
            source = source,
            secrets = secrets,
            item = seriesPage.items.single(),
            episode = ep,
            globalDefaultUserAgent = "DialbirdTest/1.0",
        )
        assertEquals("https://media.example.com/series/show_s01e02.mkv", resolvedEp.url)

        // Persisted/direct fail-closed invariant remains intact for raw unsealed plaintext.
        assertFailsWith<IOException> {
            StreamUrlResolver.resolveStreamRefAtDnsIndex(
                "https://media.example.com/unsealed.mp4",
                secrets,
                backupDnsIndex = 0,
            )
        }
    }
}
