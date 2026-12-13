package com.dialbird.app.vm

import com.dialbird.app.data.config.SourceSecrets
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.EpgProgramEntity
import com.dialbird.app.data.db.PlaylistSourceEntity
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CatchupDownloadTest {
    private val channel = ChannelEntity(channelId = "c", sourceId = "s", title = "Station",
        tvgIdLower = "station", streamRef = "xtream:live:11.ts", hasCatchup = true, catchupType = "xc", catchupDays = 1)
    private val program = EpgProgramEntity(sourceId = "s", tvgIdLower = "station", startEpochSec = 1700000000,
        endEpochSec = 1700003600, title = "Programme", feedKey = 77)
    private val source = PlaylistSourceEntity("s", "Test", "XTREAM", "CURATED_PASSTHROUGH")
    private val credentials = SourceSecrets(xtreamBaseUrl = "https://archive.example", xtreamUsername = "fixture", xtreamPassword = "dummy")

    @Test fun deduplicationUsesProviderTimesAndOwner() {
        val ref = CatchupRef.from(channel, program)
        val shifted = CatchupRef.from(channel, program.withDisplayOffset(60))
        assertEquals(ref, shifted)
        assertEquals(ref, CatchupRef.decode(ref.encode()))
        assertEquals(ref.downloadId("one", "s"), shifted.downloadId("one", "s"))
        assertNotEquals(ref.downloadId("one", "s"), ref.downloadId("two", "s"))
        assertNotEquals(ref.downloadId("one", "s"), ref.copy(feedKey = 88).downloadId("one", "s"))
        assertNotEquals(ref.downloadId("one", "s"), ref.downloadId("one", "another"))
    }

    @Test fun requiresAnEndedClearProviderArchiveAndResolvesFreshCredentials() {
        fun url(ch: ChannelEntity = channel, offset: Int = 0, now: Long = program.endEpochSec + 120,
                secrets: SourceSecrets = credentials) =
            CatchupDownload.resolve(ch, program, source, secrets, offset, now, "test")?.url
        assertTrue(assertNotNull(url()).endsWith("/11.ts"))
        assertTrue(assertNotNull(url(secrets = credentials.copy(xtreamPassword = "renewed"))).contains("/renewed/"))
        assertNull(url(now = program.endEpochSec - 1))
        assertNull(url(offset = 3))
        assertNull(url(now = program.endEpochSec + 86401))
        assertNull(url(channel.copy(hasCatchup = false)))
        assertNull(url(channel.copy(drmScheme = "WIDEVINE")))
        assertNull(url(channel.copy(catchupSource = "https://archive.example/{duration}.m3u8")))
        assertNull(url(channel.copy(catchupSource = "https://archive.example/{catchup-id}.ts")))
        assertNull(url(channel.copy(catchupSource = "https://archive.example/live.ts")))
    }
}
