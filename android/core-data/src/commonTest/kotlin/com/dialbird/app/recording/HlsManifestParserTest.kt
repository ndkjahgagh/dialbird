package com.dialbird.app.recording

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class HlsManifestParserTest {
    @Test
    fun mediaImportsOnlyDeclaredMasterVariablesAndBoundsExpansion() {
        val base = "https://example.invalid/master.m3u8"
        val master = HlsManifestParser.parse(base,
            "#EXTM3U\n#EXT-X-DEFINE:NAME=\"sig\",VALUE=\"abc\"\n#EXT-X-STREAM-INF:BANDWIDTH=800\nvideo.m3u8"
        ) as HlsMultivariantPlaylist
        val media = "#EXTM3U\n#EXT-X-DEFINE:IMPORT=\"sig\"\n#EXTINF:3,\ns.ts?token={\$sig}\n#EXT-X-ENDLIST"
        val child = HlsManifestParser.parse(master.variants.single().url, media, master.definitions) as HlsMediaPlaylist
        assertEquals("https://example.invalid/s.ts?token=abc", child.segments.single().url)
        assertFailsWith<HlsManifestParseException> { HlsManifestParser.parse(base, media) }
        val repeat = "{\$sig}".repeat(200)
        assertFailsWith<HlsManifestParseException> {
            HlsManifestParser.parse(base, "#EXTM3U\n#EXT-X-DEFINE:IMPORT=\"sig\"\n#EXTINF:3,\n$repeat",
                mapOf("sig" to "z".repeat(2048)))
        }
    }

    @Test
    fun offsetsRemainUnknownAcrossGapsAndAreReusedUntilDurationsChange() {
        val parts = MultipartTimeline(longArrayOf(100, -1, 80))
        val offsets = parts.partStartsMs()
        assertEquals(listOf(0L, 100L, null, null), offsets)
        parts.syncFromPartDurations(listOf(100L, -1L, 80L))
        assertTrue(offsets === parts.partStartsMs())
        parts.updatePartDuration(1, 40L)
        assertEquals(listOf(0L, 100L, 140L, 220L), parts.partStartsMs())
    }

    @Test
    fun sharedIndexPreservesAllRowsWhenSkipMarkersExceedBudget() {
        val marker = "x".repeat(6_000)
        val entries = (1..500).map {
            SharedNasRecordingEntry(
                id = it.toString(), title = "Episode", channelTitle = "TV", startMs = 1L, endMs = 2L,
                status = "Complete", fileName = "$it.ts", updatedAtMs = it.toLong(), adMarkersJson = marker,
                contentRating = "TV-MA",
            )
        }
        val encoded = SmbSharedDvrIndex.encodeIndex(SharedNasDvrIndex(entries = entries))
        assertTrue(encoded.encodeToByteArray().size <= 2 * 1024 * 1024)
        val saved = assertNotNull(SmbSharedDvrIndex.decodeIndex(encoded)).entries
        assertEquals(entries.map { it.id }, saved.map { it.id })
        assertTrue(saved.all { it.contentRating == "TV-MA" })
        assertEquals(marker, saved.last().adMarkersJson)
    }


    @Test
    fun masterPlaylistSelectsHighestNonTrickPlayVariantAndAudioGroup() {
        val master = """
            #EXTM3U
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="audio-hd",NAME="Stereo",LANGUAGE="en",DEFAULT=NO,AUTOSELECT=YES,URI="audio/stereo.m3u8"
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="audio-hd",NAME="Main 5.1",LANGUAGE="en",DEFAULT=YES,AUTOSELECT=YES,URI="https://cdn-audio.example/surround.m3u8"
            #EXT-X-I-FRAME-STREAM-INF:BANDWIDTH=9000000,RESOLUTION=1920x1080,URI="iframes.m3u8"
            #EXT-X-STREAM-INF:BANDWIDTH=1200000,RESOLUTION=854x480,AUDIO="audio-hd",CODECS="avc1.4d401f,mp4a.40.2"
            low/video.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=4800000,RESOLUTION=1920x1080,AUDIO="audio-hd",CODECS="avc1.640028,mp4a.40.2"
            ../1080p/video.m3u8?token=v1
        """.trimIndent()

        val parsed = HlsManifestParser.parse("https://cdn.example/live/channel/master.m3u8", master)
        assertTrue(parsed is HlsMultivariantPlaylist)
        val nonTrick = parsed.variants.filterNot { it.isTrickPlay }
        assertEquals(2, nonTrick.size)
        assertEquals(1, parsed.variants.count { it.isTrickPlay })

        val best = nonTrick.maxByOrNull { it.bandwidth }
        assertNotNull(best)
        assertEquals(4_800_000L, best.bandwidth)
        assertEquals("https://cdn.example/live/1080p/video.m3u8?token=v1", best.url)
        assertEquals("audio-hd", best.audioGroupId)

        val preferredAudio = parsed.audios
            .filter { it.groupId == best.audioGroupId && it.url != null }
            .sortedByDescending { if (it.isDefault) 1 else 0 }
            .firstOrNull()
        assertNotNull(preferredAudio)
        assertEquals("https://cdn-audio.example/surround.m3u8", preferredAudio.url)
        assertTrue(preferredAudio.isDefault)
    }

    @Test
    fun mediaPlaylistParsesMapByteRangeDiscontinuityKeyAndEndlist() {
        val manifest = """
            #EXTM3U
            #EXT-X-VERSION:7
            #EXT-X-TARGETDURATION:6
            #EXT-X-MEDIA-SEQUENCE:42
            #EXT-X-DISCONTINUITY-SEQUENCE:3
            #EXT-X-MAP:URI="init/fragments.mp4",BYTERANGE="512@0"
            #EXTINF:5.500,Segment 1
            #EXT-X-BYTERANGE:1024@512
            segments/part.mp4
            #EXT-X-DISCONTINUITY
            #EXTINF:4.250,Segment 2
            #EXT-X-BYTERANGE:2048
            segments/part.mp4
            #EXT-X-KEY:METHOD=AES-128,URI="../keys/current.key",IV=0x0000000000000000000000000000002C,KEYFORMAT="identity"
            #EXTINF:6.000,Encrypted Segment
            /enc/seg44.ts
            #EXT-X-KEY:METHOD=NONE
            #EXT-X-GAP
            #EXTINF:2.0,Gap Segment
            gap45.ts
            #EXT-X-ENDLIST
        """.trimIndent()

        val parsed = HlsManifestParser.parse("https://edge.example/hls/live/index.m3u8?auth=ok", manifest)
        assertTrue(parsed is HlsMediaPlaylist)
        assertEquals(6_000_000L, parsed.targetDurationUs)
        assertEquals(42L, parsed.mediaSequence)
        assertEquals(3, parsed.discontinuitySequence)
        assertTrue(parsed.hasEndTag)
        assertNull(parsed.protectionSchemes)
        assertEquals(4, parsed.segments.size)

        val seg0 = parsed.segments[0]
        assertEquals("https://edge.example/hls/live/segments/part.mp4", seg0.url)
        assertEquals(5_500_000L, seg0.durationUs)
        assertEquals(0, seg0.relativeDiscontinuitySequence)
        assertEquals(512L, seg0.byteRangeOffset)
        assertEquals(1024L, seg0.byteRangeLength)
        assertNull(seg0.encryptionKey)
        assertNotNull(seg0.initializationSegment)
        assertEquals("https://edge.example/hls/live/init/fragments.mp4", seg0.initializationSegment?.url)
        assertEquals(0L, seg0.initializationSegment?.byteRangeOffset)
        assertEquals(512L, seg0.initializationSegment?.byteRangeLength)

        val seg1 = parsed.segments[1]
        assertEquals(1, seg1.relativeDiscontinuitySequence)
        // Implicit offset continues right after seg0 (512 + 1024 = 1536)
        assertEquals(1536L, seg1.byteRangeOffset)
        assertEquals(2048L, seg1.byteRangeLength)
        assertEquals(seg0.initializationSegment, seg1.initializationSegment)

        val seg2 = parsed.segments[2]
        assertEquals("https://edge.example/enc/seg44.ts", seg2.url)
        assertNotNull(seg2.encryptionKey)
        assertEquals("AES-128", seg2.encryptionKey?.method)
        assertEquals("https://edge.example/hls/keys/current.key", seg2.encryptionKey?.uri)
        assertEquals("0x0000000000000000000000000000002C", seg2.encryptionKey?.iv)
        assertEquals("identity", seg2.encryptionKey?.keyFormat)

        val seg3 = parsed.segments[3]
        assertNull(seg3.encryptionKey)
        assertTrue(seg3.hasGapTag)
        assertEquals("https://edge.example/hls/live/gap45.ts", seg3.url)
    }

    @Test
    fun resolvesSegmentsWithoutCollapsingEmptyPathComponents() {
        val host = "https://stream.example"
        fun check(base: String, reference: String, expected: String) {
            assertEquals(host + expected, HlsManifestParser.resolveUri(host + base, reference))
        }
        check("/live/index.m3u8", "seg.ts", "/live/seg.ts")
        check("/live//index.m3u8", "seg.ts", "/live//seg.ts")
        check("/live/index.m3u8", "parts///seg.ts?q=//a#b", "/live/parts///seg.ts?q=//a#b")
        check("/live//index.m3u8", "../seg.ts", "/live/seg.ts")
        check("/live//index.m3u8", "./parts/../.", "/live//")
        check("/live/index.m3u8", "/a//b/..", "/a//")
        check("/live/index.m3u8", "../../../seg.ts", "/seg.ts")
    }

    @Test
    fun resolveUriHandlesRelativeAbsoluteSchemeAndDotSegments() {
        val base = "https://stream.example/v1/channel/playlist.m3u8?session=99"
        assertEquals("https://stream.example/v1/channel/seg1.ts", HlsManifestParser.resolveUri(base, "seg1.ts"))
        assertEquals("https://stream.example/v1/alt/seg2.ts", HlsManifestParser.resolveUri(base, "../alt/seg2.ts"))
        assertEquals("https://stream.example/root/seg3.ts", HlsManifestParser.resolveUri(base, "/root/seg3.ts"))
        assertEquals("https://other.example/seg4.ts", HlsManifestParser.resolveUri(base, "//other.example/seg4.ts"))
        assertEquals("http://cdn2.example/seg5.ts", HlsManifestParser.resolveUri(base, "http://cdn2.example/seg5.ts"))
        assertEquals("https://stream.example/v1/channel/playlist.m3u8?token=next", HlsManifestParser.resolveUri(base, "?token=next"))
    }

    @Test
    fun rejectsMissingExtM3uHeaderAndDetectsLivePlaylistWithoutEndlist() {
        assertFailsWith<HlsManifestParseException> {
            HlsManifestParser.parse("https://stream.example/bad.m3u8", "#EXTINF:2,\n0.ts\n")
        }

        val live = """
            #EXTM3U
            #EXT-X-VERSION:3
            #EXT-X-TARGETDURATION:2
            #EXT-X-MEDIA-SEQUENCE:100
            #EXTINF:2.0,
            100.ts
            #EXTINF:2.0,
            101.ts
        """.trimIndent()
        val parsed = HlsManifestParser.parse("https://stream.example/live.m3u8", live) as HlsMediaPlaylist
        assertFalse(parsed.hasEndTag)
        assertEquals(100L, parsed.mediaSequence)
        assertEquals(2, parsed.segments.size)
        assertEquals(-1L, parsed.segments[0].byteRangeLength)
    }
}
