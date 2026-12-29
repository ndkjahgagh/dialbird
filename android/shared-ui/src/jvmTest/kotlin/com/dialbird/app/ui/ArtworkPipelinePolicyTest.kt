package com.dialbird.app.ui

import coil3.Canvas
import coil3.Image
import coil3.PlatformContext
import coil3.annotation.ExperimentalCoilApi
import coil3.memory.MemoryCache
import coil3.network.CacheStrategy
import coil3.network.NetworkRequest
import coil3.network.NetworkResponse
import coil3.request.ImageRequest
import coil3.request.Options
import coil3.request.maxBitmapSize
import coil3.size.Precision
import coil3.size.Size
import com.dialbird.app.PlexOwnership
import com.dialbird.app.PlexUiState
import com.dialbird.app.plex.PlexMediaItem
import com.dialbird.app.ui.vod.PLEX_POSTER_RENDITION
import com.dialbird.app.ui.vod.plexDetailArtworkCacheKey
import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import java.nio.file.Files

@OptIn(ExperimentalCoilApi::class)
class ArtworkPipelinePolicyTest {
    @Test
    fun bothLoadersBoundLargeDecodesAndUseInexactSizing() {
        val root = Files.createTempDirectory("artwork-loader-").toFile()
        val host = JvmPlatformArtworkHost(root)
        try {
            val pinned = checkNotNull(host.getOrCreateJellyfinImageLoader("https://example.invalid".toHttpUrl()))
            for (loader in listOf(host.defaultImageLoader(), pinned)) {
                val request = ImageRequest.Builder(PlatformContext.INSTANCE)
                    .defaults(loader.defaults)
                    .data("https://example.invalid/image")
                    .build()
                assertEquals(Size(1920, 1080), request.maxBitmapSize)
                assertEquals(Precision.INEXACT, request.precision)
            }
        } finally {
            host.shutdown()
            root.deleteRecursively()
        }
    }

    @Test
    fun incompleteResponsesAreNeitherReplayedNorStored() = runBlocking {
        val request = NetworkRequest(url = "https://example.invalid/poster")
        val options = Options(PlatformContext.INSTANCE)
        for (status in listOf(201, 202, 204, 205, 206, 304, 401, 403, 500)) {
            val rejected = NetworkResponse(code = status)
            val read = IgnoreCacheHeadersStrategy.read(rejected, request, options)
            assertNull(read.response)
            assertEquals(request, read.request)
            assertEquals(CacheStrategy.WriteResult.DISABLED,
                IgnoreCacheHeadersStrategy.write(null, request, rejected, options))
        }
        val valid = NetworkResponse(code = 200)
        assertEquals(valid, IgnoreCacheHeadersStrategy.write(null, request, valid, options).response)
        assertEquals(valid, IgnoreCacheHeadersStrategy.read(valid, request, options).response)
    }

    @Test
    fun evictionRemovesVariantsWithoutMatchingAnotherAccountOrPrefix() {
        val cache = MemoryCache.Builder().maxSizeBytes(1024L).build()
        val image = object : Image {
            override val width = 1
            override val height = 1
            override val size = 4L
            override val shareable = true
            override fun draw(canvas: Canvas) = Unit
        }
        val raw = MemoryCache.Key("userA/42")
        val sized = MemoryCache.Key("userA/42", mapOf("size" to "200x400"))
        val other = MemoryCache.Key("userB/42")
        val prefix = MemoryCache.Key("userA/421")
        for (key in listOf(raw, sized, other, prefix)) cache[key] = MemoryCache.Value(image)
        assertNotNull(cache[sized])
        cache.removeArtworkKeys(setOf(raw.key))
        assertNull(cache[raw])
        assertNull(cache[sized])
        assertNotNull(cache[other])
        assertNotNull(cache[prefix])
    }

    @Test
    fun equivalentPlexCardAndDetailRenditionsShareOnlyWithinOneProfile() {
        val plex = PlexUiState(artworkProfileId = "adult", artworkScope = "scope", serverMachineId = "server")
        val item = PlexMediaItem(ratingKey = "42", key = "/library/metadata/42",
            title = "Title", type = "movie", thumb = "/library/metadata/42/thumb/1")
        val poster = PlexOwnership.artwork(plex, item, item.thumb, PLEX_POSTER_RENDITION)
        assertEquals(poster, plexDetailArtworkCacheKey(plex, item))
        assertNotEquals(poster, plexDetailArtworkCacheKey(plex.copy(artworkProfileId = "child"), item))
        assertNotEquals(poster, plexDetailArtworkCacheKey(plex, item.copy(thumb = "/new")))
    }
}
