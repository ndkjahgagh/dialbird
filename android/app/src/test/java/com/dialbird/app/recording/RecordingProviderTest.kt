package com.dialbird.app.recording

import com.dialbird.app.data.config.SourceSecrets
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.PlaylistSourceEntity
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

class RecordingProviderTest {
    private val a = PlaylistSourceEntity("a", "A", "XTREAM", "AUTO", priority = 5, maxConnections = 1)
    private val b = PlaylistSourceEntity("b", "B", "XTREAM", "AUTO", priority = 1, maxConnections = 2)
    private val sources = listOf(b, a)
    private val booking = Recording(
        id = "rec", channelId = "old", sourceId = a.id, channelTitle = "News",
        groupKey = "Local", feedKey = "news", title = "Bulletin", startMs = 1, endMs = 2,
    )
    private val otherStation = ChannelEntity(
        "old", a.id, "xtream:live:77.ts", title = "Sports", canonicalKey = "sports",
    )
    private val newsB = ChannelEntity(
        "new-b", b.id, "xtream:live:77.ts", title = "News", canonicalKey = "news",
    )
    private val newsA = newsB.copy(channelId = "new-a", sourceId = a.id, streamRef = "xtream:live:88.ts")

    @Test
    fun providerOwnsStreamNumberCredentialsQuotaAndMirrors() = runBlocking {
        // Station 77 is sports on A and news on B. A's old channel has disappeared.
        val channel = requireNotNull(resolveRecordingChannel(booking, sources, null, { listOf(newsB) }) { true })
        val provider = RecordingProvider(channel, sources) { id ->
            SourceSecrets(
                xtreamBaseUrl = "https://$id.example.com",
                xtreamBackupBaseUrl = "https://mirror-$id.example.com",
                xtreamUsername = "viewer-$id",
                xtreamPassword = "test-$id",
            )
        }
        assertSame(b, provider.source)
        assertEquals(ProviderQuota(b.id, 2), provider.quota)
        assertEquals("https://b.example.com/live/viewer-b/test-b/77.ts", provider.playbackRequest("DVR").url)
        val mirrors = LiveCapture.buildOrderedDvrFailoverSpecsWithSource(
            primaryChannel = channel,
            primarySource = provider.source,
            primarySecrets = provider.secrets,
            primaryUrl = provider.playbackRequest("DVR").url,
            peers = emptyList(),
            secretsForSource = provider::secretsFor,
            globalDefaultUserAgent = "DVR",
        ).map { it.request }
        assertEquals("https://mirror-b.example.com/live/viewer-b/test-b/77.ts", mirrors.single().url)
    }

    @Test
    fun recycledIdDoesNotOverrideTheFeedAndOriginalProviderWinsOverPriority() = runBlocking {
        val peers = listOf(newsB, otherStation, newsA)
        assertSame(newsA, resolveRecordingChannel(booking, sources, otherStation, { peers }) { true })
        assertSame(newsB, resolveRecordingChannel(booking, sources, otherStation, { peers }) { it == newsB })
        assertNull(resolveRecordingChannel(booking, sources, otherStation, { peers }) { false })
        val renamed = otherStation.copy(title = booking.channelTitle)
        assertNull(resolveRecordingChannel(booking, sources, renamed, { listOf(renamed) }) { true })
    }

    @Test
    fun bookingStoredBeforeCountrySuffixesKeepsItsOwnChannel() = runBlocking {
        val stored = booking.copy(feedKey = "lin:BBC ONE")
        val tagged = newsA.copy(channelId = booking.channelId, canonicalKey = "lin:BBC ONE@UK")
        val untagged = newsB.copy(canonicalKey = "lin:BBC ONE")
        assertSame(tagged, resolveRecordingChannel(stored, sources, tagged, { listOf(untagged) }) { true })
        val recycled = tagged.copy(canonicalKey = "lin:ITV@UK")
        assertNull(resolveRecordingChannel(stored, sources, recycled, { listOf(recycled) }) { true })
        // A tagged row that is not the booked one could be another country's station.
        val sibling = tagged.copy(channelId = "sibling")
        assertNull(resolveRecordingChannel(stored, sources, null, { listOf(sibling) }) { true })
    }

    @Test
    fun blockedFirstPageDoesNotHidePermittedStation() = runBlocking {
        val blocked = List(RECORDING_FEED_PAGE_SIZE) { newsA.copy(channelId = "blocked-$it") }
        val offsets = mutableListOf<Int>()
        val selected = resolveRecordingChannel(booking, sources, otherStation, { offset ->
            offsets += offset
            (blocked + newsB).drop(offset).take(RECORDING_FEED_PAGE_SIZE)
        }) { it.channelId == newsB.channelId }
        assertSame(newsB, selected)
        assertEquals(listOf(0, RECORDING_FEED_PAGE_SIZE), offsets)
    }

    @Test
    fun foreignIdCannotBypassProfileOrDisabledProvider() = runBlocking {
        val recycled = newsB.copy(channelId = booking.channelId)
        assertNull(resolveRecordingChannel(booking, sources, recycled, { listOf(recycled) }) { false })
        for (disabled in sources) {
            val lineup = sources.map { if (it == disabled) it.copy(enabled = false) else it }
            assertNull(resolveRecordingChannel(booking, lineup, recycled, { listOf(recycled) }) { true })
        }
    }

    @Test
    fun validIdKeepsFastPathAndLegacyTitleRequiresUniqueLocalMatch() = runBlocking {
        val current = newsA.copy(channelId = booking.channelId)
        assertSame(current, resolveRecordingChannel(booking, sources, current, { error("no fallback") }) { false })
        val legacy = booking.copy(feedKey = "")
        assertSame(current, resolveRecordingChannel(legacy, sources, current, { error("no fallback") }) { false })
        assertNull(resolveRecordingChannel(legacy, sources, otherStation, { listOf(otherStation, newsB) }) { true })
        assertSame(newsA, resolveRecordingChannel(legacy, sources, otherStation, { listOf(otherStation, newsA) }) { true })
        assertSame(newsA, resolveRecordingChannel(legacy, sources, null, { listOf(newsB, newsA) }) { true })
        assertNull(resolveRecordingChannel(legacy, sources, null, { listOf(current, newsA) }) { true })
    }
}
