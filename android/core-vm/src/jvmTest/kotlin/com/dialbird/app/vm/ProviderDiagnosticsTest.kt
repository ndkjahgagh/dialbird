package com.dialbird.app.vm

import com.dialbird.app.data.config.InMemorySecretStore
import com.dialbird.app.data.config.SourceSecrets
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.db.SourceType
import com.dialbird.app.data.ingest.IptvHttpClient
import com.dialbird.app.newDaemonSingleThreadDispatcher
import com.dialbird.app.shutdownForTest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ProviderDiagnosticsTest {
    @Test
    fun boundedProbeAcceptsStreamAndCommunityPrefixes() {
        assertTrue(ProviderDiagnostics.looksLikePlaylist("\uFEFF\n\n#EXTINF:-1,News\n"))
        assertTrue(ProviderDiagnostics.looksLikePlaylist("#EXTM3U " + "x".repeat(2048)))
        assertTrue(ProviderDiagnostics.looksLikePlaylist("Sports,#genre#"))
        assertTrue(ProviderDiagnostics.looksLikePlaylist("""[{"url":"https://example.invalid"}]"""))
        assertTrue(!ProviderDiagnostics.looksLikePlaylist("<html>Unavailable</html>"))
    }

    @Test
    fun probesUseOnlyTheAccountEndpointOrPlaylistHeader() = runBlocking {
        val (mainExec, mainDisp) = newDaemonSingleThreadDispatcher("provider-diag-main")
        val requests = CopyOnWriteArrayList<String>()
        val okClient = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            val path = request.url.encodedPath
            requests.add(path)
            val body = when (path) {
                "/player_api.php" -> {
                    assertEquals(setOf("username", "password"), request.url.queryParameterNames)
                    assertEquals("user+1", request.url.queryParameter("username"))
                    """{"user_info":{"auth":1,"status":"Active"}}"""
                }
                "/guide.m3u" -> "\uFEFF#EXTM3U x-tvg-url=\"guide.xml\"\n#EXTINF:-1,Demo\nhttps://example.invalid/stream.ts\n"
                "/tab.m3u" -> "#EXTM3U\tx-tvg-url=\"guide.xml\"\n"
                "/bad.m3u" -> "<html>Not a playlist</html>\n"
                else -> throw IOException("Request failed at a private address")
            }
            Response.Builder().request(request).protocol(okhttp3.Protocol.HTTP_1_1)
                .code(200).message("OK").body(body.toResponseBody()).build()
        }.build()
        try {
            val http = IptvHttpClient(okClient)
            val secrets = InMemorySecretStore()
            val tracker = ProviderReliability { 1L }
            val diagnostics = ProviderDiagnostics(this, mainDisp, Dispatchers.IO, secrets, http, tracker) { 1L }
            suspend fun check(id: String, type: SourceType, url: String, expected: ProviderCheckStatus) {
                val source = PlaylistSourceEntity(id, "Test", type.name, "auto")
                secrets.setSecrets(id, SourceSecrets(
                    playlistUrl = url, xtreamBaseUrl = "https://example.invalid",
                    xtreamUsername = "user+1", xtreamPassword = "fixture",
                ))
                diagnostics.check(source, "test-client")
                val result = withTimeout(5_000L) {
                    tracker.snapshots.first { it[id]?.check?.elapsedMs != null }.getValue(id)
                }
                assertEquals(expected, result.check?.status)
                assertNull(result.reliability)
            }
            check("a", SourceType.XTREAM, "", ProviderCheckStatus.ACTIVE)
            check("b", SourceType.M3U_PLAYLIST, "https://example.invalid/guide.m3u", ProviderCheckStatus.PLAYLIST)
            check("c", SourceType.M3U_PLAYLIST, "https://example.invalid/bad.m3u", ProviderCheckStatus.FAILED)
            check("d", SourceType.M3U_PLAYLIST, "https://example.invalid/offline", ProviderCheckStatus.FAILED)
            check("e", SourceType.M3U_PLAYLIST, "content://private/list", ProviderCheckStatus.UNSUPPORTED)
            check("tab", SourceType.M3U_PLAYLIST, "https://example.invalid/tab.m3u", ProviderCheckStatus.PLAYLIST)
            assertEquals(listOf("/player_api.php", "/guide.m3u", "/bad.m3u", "/offline", "/tab.m3u"), requests.toList())
            diagnostics.clear()
            assertTrue(tracker.snapshots.value.isEmpty())
        } finally {
            okClient.shutdownForTest()
            mainDisp.close()
            mainExec.shutdownNow()
        }
    }
}
