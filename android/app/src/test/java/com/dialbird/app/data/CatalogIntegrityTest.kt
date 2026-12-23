package com.dialbird.app.data

import com.dialbird.app.data.config.ConfigBackupCodec
import com.dialbird.app.data.config.SourceSecrets
import com.dialbird.app.data.config.StreamFieldCipher
import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.EpgProgramEntity
import com.dialbird.app.data.db.StoredStreamIdentity
import com.dialbird.app.data.ingest.ConditionalBufferedResult
import com.dialbird.app.data.ingest.IptvHttpClient
import com.dialbird.app.data.ingest.M3uChannelStorage
import com.dialbird.app.data.ingest.XtreamClient
import com.dialbird.app.data.mapping.SportsReplayFilter
import java.io.IOException
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.*
import org.junit.Test

class CatalogIntegrityTest {
    @Test fun guideOffsetsLeaveArchiveTimestampsAndRetentionOnTheProviderClock() {
        val channel = ChannelEntity(channelId = "sport", sourceId = "source", title = "Sports",
            streamRef = "https://fixture.example/live", hasCatchup = true, catchupDays = 1,
            catchupSource = "https://fixture.example/archive?start={utc}&end={end}")
        val raw = EpgProgramEntity(sourceId = "source", tvgIdLower = "sport",
            startEpochSec = 100_000, endEpochSec = 101_800, title = "Match")
        val displayed = raw.withDisplayOffset(60)
        assertEquals(103_600L, displayed.startEpochSec)
        assertEquals(105_400L, displayed.endEpochSec)
        val request = StreamUrlResolver.resolveCatchupPlayback(channel, displayed, null, SourceSecrets(), nowEpochSec = 106_000)
        assertEquals("https://fixture.example/archive?start=100000&end=101800", request?.url)
        assertFalse(StreamUrlResolver.isCatchupAvailable(channel, displayed, 101_800 + 86_401L))
        val earlier = displayed.withDisplayOffset(-60)
        assertEquals(96_400L, earlier.startEpochSec)
        assertFalse(StreamUrlResolver.isCatchupAvailable(channel, earlier, 99_000))
    }

    @Test fun guideReuseRequiresAValidatorOnTheEffectiveRequest() {
        val seenIfNoneMatch = ArrayList<String?>()
        val mock = OkHttpClient.Builder().addInterceptor { chain ->
            seenIfNoneMatch += chain.request().header("If-None-Match")
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                .code(304).message("Not Modified").body("".toResponseBody()).build()
        }.build()
        val http = IptvHttpClient(mock)
        val url = "https://fixture.example/guide"
        assertTrue(runCatching { runBlocking { http.openStreamConditionalBufferedAsync(url) } }.exceptionOrNull() is IOException)
        assertEquals(ConditionalBufferedResult.NotModified, runBlocking { http.openStreamConditionalBufferedAsync(url, etag = "fixture-v1") })
        assertEquals(listOf(null, "fixture-v1"), seenIfNoneMatch)
    }

    @Test fun unrelatedAndFutureBackupsFailBeforeApplication() {
        val invalid = listOf("{}", """{"schemaVersion":3}""",
            """{"schemaVersion":99,"sources":[],"settings":{}}""")
        invalid.forEach { assertTrue(runCatching { ConfigBackupCodec.decodeJson(it) }.isFailure) }
        val legacy = """{"schemaVersion":2,"exportedAtEpochSec":10,"sources":[],"settings":{},"favoriteChannelIds":[]}"""
        assertEquals(2, ConfigBackupCodec.decodeJson(legacy).schemaVersion)
    }

    @Test fun sourceHeaderTrustIncludesPortSchemeAndTransportSensitivity() {
        val secrets = SourceSecrets(playlistUrl = "https://media.example:8443/feed")
        assertTrue(StreamUrlResolver.shouldAttachCustomHeadersForUrl("https://media.example:8443/live", secrets))
        assertFalse(StreamUrlResolver.shouldAttachCustomHeadersForUrl("https://media.example/live", secrets))
        assertFalse(StreamUrlResolver.shouldAttachCustomHeadersForUrl("http://media.example:8443/live", secrets))
        assertTrue(StreamUrlResolver.isCredentialSafeTransport("http://tuner.example/channels?id=1"))
        assertFalse(StreamUrlResolver.isCredentialSafeTransport("http://tuner.example/channels?signature=demo"))
        assertFalse(StreamUrlResolver.isCredentialSafeTransport("http://tuner.example/feed", credentialed = true))
    }

    @Test fun rotatingStreamSignatureRetainsLegacyFavoriteAndSealsPlaybackMaterial() {
        val secrets = SourceSecrets(streamStorageKey = StreamFieldCipher.newKey())
        val old = StoredStreamIdentity("favorite-42", "https://cdn.example/live?id=42&sig=old", "tv42", "Sports", "Live")
        val row = ChannelEntity(channelId = "changed", sourceId = "source", tvgId = old.tvgId,
            title = old.title, rawGroup = old.rawGroup, streamRef = "https://cdn.example/live?id=42&sig=new",
            streamReferer = "https://panel.example/ref?session=test", catchupSource = "?sig=test")
        val stored = M3uChannelStorage(listOf(old), secrets).prepare(row)
        assertEquals(old.channelId, stored.channelId)
        listOf(stored.streamRef, stored.streamReferer, stored.catchupSource).forEach { assertTrue(it.startsWith(StreamFieldCipher.PREFIX)) }
        val request = StreamUrlResolver.resolveLivePlayback(stored, null, secrets)
        assertEquals(row.streamRef, request.url)
        assertEquals(row.streamReferer, request.headers["Referer"])
        val variants = M3uChannelStorage(emptyList(), secrets)
        assertNotEquals(variants.prepare(row).channelId, variants.prepare(row.copy(streamRef = "https://cdn.example/live?id=43")).channelId)
    }

    @Test fun completeXtreamCatalogIsDistinguishedFromCapAndMalformedReplayCategory() {
        val feed = """[{"stream_id":1,"name":"One"},{"stream_id":2,"name":"Two"}]"""
        assertEquals(2, XtreamClient.parseLiveStreams(Buffer().writeUtf8(feed), emptyMap(), 2).size)
        assertTrue(runCatching { XtreamClient.parseLiveStreams(Buffer().writeUtf8(feed), emptyMap(), 1) }.exceptionOrNull() is IOException)
        assertTrue(runCatching { XtreamClient.parseCategoriesMap(Buffer().writeUtf8("{}")) }.exceptionOrNull() is IOException)
        assertTrue(SportsReplayFilter.isSportsReplayCategory("MLB Replays - World Series"))
        assertFalse(SportsReplayFilter.isSportsReplayCategory("MLB Replays - TV Series"))
    }
}
