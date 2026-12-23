package com.dialbird.app.data

import com.dialbird.app.data.config.SourceSecrets
import com.dialbird.app.data.config.StoredStreamHeaders
import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.ClassificationMode
import com.dialbird.app.data.db.EpgProgramEntity
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.db.SourceType
import com.dialbird.app.data.ingest.IptvHttpClient
import com.dialbird.app.data.ingest.M3uStreamParser
import com.dialbird.app.data.net.DialbirdIpUtils
import com.dialbird.app.data.net.MulticastScope
import com.dialbird.app.vod.IptvVodRepository
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Follow-up regressions for the D-30 per-entry playlist headers (AND-PARITY-3/-4) and the shared multicast scope. */
class V343EntryHeaderScopeTest {

    private val entryHeaders = StoredStreamHeaders.encode(
        mapOf("Cookie" to "sid=live-only", "Origin" to "https://site.example.invalid"),
    )

    private fun catchupChannel(catchupSource: String) = ChannelEntity(
        channelId = "ch-1",
        sourceId = "src-1",
        streamRef = "https://live.example.invalid/live/news.m3u8",
        title = "News",
        rawGroup = "News",
        bucket = "News",
        hasCatchup = true,
        catchupType = "default",
        catchupDays = 3,
        catchupSource = catchupSource,
        streamHeadersRef = entryHeaders,
    )

    private val source = PlaylistSourceEntity(
        id = "src-1",
        name = "Playlist",
        sourceType = SourceType.M3U_PLAYLIST.name,
        classificationMode = ClassificationMode.CURATED_PASSTHROUGH.name,
    )

    private val start = 1_796_428_800L
    private val program = EpgProgramEntity(
        sourceId = "src-1",
        tvgIdLower = "news.us",
        startEpochSec = start,
        endEpochSec = start + 3_600L,
        title = "Evening News",
    )

    @Test
    fun crossHostCatchupSourceDropsTheLiveEntryCookieButKeepsOrigin() {
        val crossHost = assertNotNull(
            StreamUrlResolver.resolveCatchupPlayback(
                catchupChannel("https://archive.example.invalid/news/{utc}.m3u8"),
                program,
                source,
                SourceSecrets(),
                nowEpochSec = start + 7_200L,
            ),
        )
        assertTrue(crossHost.url.startsWith("https://archive.example.invalid/"), crossHost.url)
        assertNull(crossHost.headers["Cookie"], "the live host's session cookie must not reach the archive host")
        assertEquals("https://site.example.invalid", crossHost.headers["Origin"])

        val sameHost = assertNotNull(
            StreamUrlResolver.resolveCatchupPlayback(
                catchupChannel("https://live.example.invalid/archive/{utc}.m3u8"),
                program,
                source,
                SourceSecrets(),
                nowEpochSec = start + 7_200L,
            ),
        )
        assertEquals("sid=live-only", sameHost.headers["Cookie"])

        // Live playback of the same entry keeps its cookie.
        val live = StreamUrlResolver.resolveLivePlayback(catchupChannel(""), source, SourceSecrets())
        assertEquals("sid=live-only", live.headers["Cookie"])
    }

    @Test
    fun scopeEntryHeadersComparesSchemeHostAndPort() {
        val headers = mapOf("Cookie" to "a=1", "Origin" to "https://o.example.invalid")
        val entry = "https://live.example.invalid/x.m3u8"
        assertEquals(headers, StreamUrlResolver.scopeEntryHeadersToOrigin(headers, entry, "https://live.example.invalid:443/y.m3u8"))
        for (other in listOf(
            "http://live.example.invalid/y.m3u8",
            "https://live.example.invalid:8443/y.m3u8",
            "https://cdn.example.invalid/y.m3u8",
            "rtsp://live.example.invalid/y",
        )) {
            assertEquals(mapOf("Origin" to "https://o.example.invalid"), StreamUrlResolver.scopeEntryHeadersToOrigin(headers, entry, other), other)
        }
    }

    @Test
    fun m3uVodEntriesCarryCookieAndOriginToPlayback() {
        val playlist = """
            #EXTM3U
            #EXTINF:5400 group-title="Movies" cookies="sid=attr-cookie",Big Movie (2024)
            https://vod.example.invalid/movie/big.mp4|Origin=https://site.example.invalid
            #EXTINF:2700 group-title="Series",Show S01E02
            #EXTVLCOPT:http-cookie=sid=vlc-cookie
            https://vod.example.invalid/series/show/s01e02.mkv
            #EXTINF:5400 group-title="Movies",Plain Movie
            https://vod.example.invalid/movie/plain.mp4
        """.trimIndent()
        val catalog = M3uStreamParser.parseVodOnDemand(
            playlist,
            StreamUrlResolver.buildRedactionContext("src-1", SourceSecrets()),
        )
        val movies = catalog.moviesByCategory.values.flatten().associateBy { it.title }
        val big = assertNotNull(movies.entries.firstOrNull { it.key.startsWith("Big Movie") }?.value)
        assertEquals(
            mapOf("Cookie" to "sid=attr-cookie", "Origin" to "https://site.example.invalid"),
            StoredStreamHeaders.decode(big.streamHeadersRef),
        )
        val plain = assertNotNull(movies["Plain Movie"])
        assertEquals("", plain.streamHeadersRef, "the VLC cookie of another entry must not leak forward")

        val series = catalog.seriesByCategory.values.flatten().single()
        val episode = catalog.seriesEpisodesById[series.id].orEmpty().values.flatten().single()
        assertEquals(mapOf("Cookie" to "sid=vlc-cookie"), StoredStreamHeaders.decode(episode.streamHeadersRef))

        val repo = IptvVodRepository(httpClient = IptvHttpClient())
        val moviePlayback = repo.resolvePlaybackAtDnsIndex(
            source = source,
            secrets = SourceSecrets(),
            item = big,
            globalDefaultUserAgent = StreamUrlResolver.DEFAULT_USER_AGENT,
        )
        assertEquals("sid=attr-cookie", moviePlayback.headers["Cookie"])
        assertEquals("https://site.example.invalid", moviePlayback.headers["Origin"])
        val episodePlayback = repo.resolvePlaybackAtDnsIndex(
            source = source,
            secrets = SourceSecrets(),
            item = series,
            episode = episode,
            globalDefaultUserAgent = StreamUrlResolver.DEFAULT_USER_AGENT,
        )
        assertEquals("sid=vlc-cookie", episodePlayback.headers["Cookie"])
        val plainPlayback = repo.resolvePlaybackAtDnsIndex(
            source = source,
            secrets = SourceSecrets(),
            item = plain,
            globalDefaultUserAgent = StreamUrlResolver.DEFAULT_USER_AGENT,
        )
        assertFalse("Cookie" in plainPlayback.headers)
    }

    @Test
    fun sharedMulticastScopeTable() {
        fun scope(vararg octets: Int) = DialbirdIpUtils.classifyMulticastScope(ByteArray(octets.size) { octets[it].toByte() })
        assertEquals(MulticastScope.LOCAL_NETWORK, scope(224, 0, 0, 251))
        assertEquals(MulticastScope.ROUTED, scope(224, 0, 1, 1))
        assertEquals(MulticastScope.ROUTED, scope(239, 251, 0, 1))
        assertEquals(MulticastScope.LOCAL_NETWORK, scope(239, 255, 255, 250))
        val ff01 = ByteArray(16).also { it[0] = 0xFF.toByte(); it[1] = 0x01; it[15] = 1 }
        val ff05 = ff01.copyOf().also { it[1] = 0x05 }
        val ff0e = ff01.copyOf().also { it[1] = 0x0E }
        assertEquals(MulticastScope.NODE_LOCAL, DialbirdIpUtils.classifyMulticastScope(ff01))
        assertEquals(MulticastScope.LOCAL_NETWORK, DialbirdIpUtils.classifyMulticastScope(ff05))
        assertEquals(MulticastScope.ROUTED, DialbirdIpUtils.classifyMulticastScope(ff0e))
        assertFalse(DialbirdIpUtils.isMulticastScopeAllowed(MulticastScope.NODE_LOCAL, allowPrivateLan = true))
        assertFalse(DialbirdIpUtils.isMulticastScopeAllowed(MulticastScope.LOCAL_NETWORK, allowPrivateLan = false))
        assertTrue(DialbirdIpUtils.isMulticastScopeAllowed(MulticastScope.LOCAL_NETWORK, allowPrivateLan = true))
        assertTrue(DialbirdIpUtils.isMulticastScopeAllowed(MulticastScope.ROUTED, allowPrivateLan = false))
    }
}
