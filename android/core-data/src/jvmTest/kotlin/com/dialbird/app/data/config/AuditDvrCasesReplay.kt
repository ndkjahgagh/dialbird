package com.dialbird.app.data.config
import com.dialbird.app.data.ingest.M3uStreamParser
import kotlin.test.*

class AuditDvrCasesReplay {
    @Test fun replayWithCookieAndOriginPreservesTheUrl() {
        val url = "https://provider.invalid/replay/123.mp4"
        val origin = "https://provider.invalid"
        val text = """#EXTM3U
#EXTINF:4800 group-title="Sports Replays",Lions vs Bears
$url|Cookie=test%3D1&Origin=$origin
"""
        val parsed = M3uStreamParser.parse(text, UrlRedactionContext("src"), includeSportsReplayVod=true)
        val row = parsed.discoveredReplays.single()
        val key = StreamFieldCipher.newKey()
        val saved = row.copy(streamRef = StreamFieldCipher(key).seal(row.streamRef))
        val request = StreamUrlResolver.resolveSportsReplayPlaybackAtDnsIndex(saved,null,SourceSecrets(streamStorageKey=key))
        assertEquals(url, request.url, "Got headers "+request.headers)
        assertEquals(origin, request.headers["Origin"])
        assertEquals("test=1",request.headers["Cookie"])
        for (headers in listOf("", "Cookie: test=1", "Cookie: test=1\nOrigin: $origin")) {
            val legacy = "m3u-replay-v1\nua\n\n$headers\n$url"
            val replay = saved.copy(streamRef = StreamFieldCipher(key).seal(legacy))
            val resolved = StreamUrlResolver.resolveSportsReplayPlaybackAtDnsIndex(
                replay, null, SourceSecrets(streamStorageKey = key),
            )
            assertEquals(url, resolved.url)
            assertEquals(StoredStreamHeaders.decode(headers), resolved.headers)
        }
    }
}
