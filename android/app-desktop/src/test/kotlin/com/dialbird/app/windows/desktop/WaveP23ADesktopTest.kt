package com.dialbird.app.windows.desktop

import com.dialbird.app.data.config.InMemoryPreferencesStore
import com.dialbird.app.data.config.SmbDvrConfig
import com.dialbird.app.data.config.SmbDvrSecretStore
import com.dialbird.app.data.ingest.DohProvider
import com.dialbird.app.data.ingest.IptvHttpClient
import com.dialbird.app.data.ingest.PublicDohResolver
import com.dialbird.app.data.net.LanHostAddressPolicy
import com.dialbird.app.data.windows.WindowsPlatformPaths
import com.dialbird.app.player.BroadcastLoudnessMode
import com.dialbird.app.player.LiveBufferProfile
import com.dialbird.app.player.PlayerEngineConfig
import com.dialbird.app.player.VideoDecoderMode
import com.dialbird.app.sports.EspnFetchSnapshot
import com.dialbird.app.sports.GameBoxScore
import com.dialbird.app.sports.LeagueStandings
import com.dialbird.app.sports.MyTeamConfig
import com.dialbird.app.sports.ScoreboardConfig
import com.dialbird.app.vm.core.EspnFetcher
import com.dialbird.app.windows.desktop.player.MpvSlotSecurity
import com.dialbird.app.windows.desktop.player.ProxyTrustStore
import com.dialbird.app.windows.desktop.player.WindowsSavedRecordingPlayer
import kotlinx.coroutines.runBlocking
import okhttp3.Cookie
import okhttp3.Dns
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.net.InetAddress
import java.nio.file.Files

class WaveP23ADesktopTest {

    @Test
    fun m201AndM202_desktopCacheOptionsUseBoundedRamInsteadOfAppendOnlyDisk() {
        val ts30 = MpvSlotSecurity.buildDesktopCacheOptions(
            config = PlayerEngineConfig(liveTimeshiftSec = 30),
            isLive = true,
            bypassVodDiskCache = false,
        )
        assertEquals("no", ts30["cache-on-disk"])
        assertEquals("30", ts30["cache-secs"])
        assertEquals("67108864", ts30["demuxer-max-back-bytes"])

        val ts120 = MpvSlotSecurity.buildDesktopCacheOptions(
            config = PlayerEngineConfig(liveTimeshiftSec = 120),
            isLive = true,
            bypassVodDiskCache = false,
        )
        assertEquals("no", ts120["cache-on-disk"])
        assertEquals("120", ts120["cache-secs"])
        assertEquals("201326592", ts120["demuxer-max-back-bytes"])

        val vod = MpvSlotSecurity.buildDesktopCacheOptions(
            config = PlayerEngineConfig(),
            isLive = false,
            bypassVodDiskCache = false,
        )
        assertEquals("no", vod["cache-on-disk"])
        assertEquals("30", vod["cache-secs"])
        assertNull(vod["demuxer-cache-dir"])
    }

    @Test
    fun switchingReusedMpvHandleToLiveResetsBothCacheDurations() {
        val previous = MpvSlotSecurity.buildDesktopCacheOptions(
            config = PlayerEngineConfig(liveTimeshiftSec = 120),
            isLive = true,
            bypassVodDiskCache = false,
        )
        for (profile in LiveBufferProfile.entries) {
            val live = MpvSlotSecurity.buildDesktopCacheOptions(
                config = PlayerEngineConfig(liveTimeshiftSec = 0, liveBufferProfile = profile),
                isLive = true,
                bypassVodDiskCache = false,
            )
            val applied = previous + live
            val seconds = (profile.maxMs / 1000).toString()
            assertEquals(seconds, applied["cache-secs"])
            assertEquals(seconds, applied["demuxer-readahead-secs"])
            assertEquals(profile.targetBytes.toString(), applied["demuxer-max-bytes"])
        }
    }

    @Test
    fun m225_cachedDnsWithAllowDohUsesDohForPublicHostsAndBypassesPlexDirect() {
        val prevEnabled = PublicDohResolver.isEnabled()
        val prevProvider = PublicDohResolver.currentProvider()
        try {
            PublicDohResolver.configure(true, DohProvider.CLOUDFLARE.id)
            var dohQueries = 0
            val plexAwareUpstream = object : Dns {
                override fun lookup(hostname: String): List<InetAddress> {
                    LanHostAddressPolicy.parsePlexDirectIpBytes(hostname)?.let { bytes ->
                        return listOf(InetAddress.getByAddress(hostname, bytes))
                    }
                    return listOf(InetAddress.getByAddress(hostname, byteArrayOf(93, 184.toByte(), 216.toByte(), 34)))
                }
            }
            val dns = IptvHttpClient.CachedIpv4FirstDns(
                upstreamDns = plexAwareUpstream,
                negativeTtlMs = 15_000L,
                dohExecutor = { req ->
                    dohQueries++
                    // Cloudflare JSON DoH answer for 203.0.113.10
                    """{"Status":0,"Answer":[{"name":"stream.example.com","type":1,"TTL":60,"data":"203.0.113.10"}]}""".toByteArray()
                },
                allowDoh = true,
            )
            val publicAddrs = dns.lookup("stream.example.com")
            assertTrue("Expected DoH to be queried for public host", dohQueries > 0)
            assertEquals("203.0.113.10", publicAddrs.first().hostAddress)

            val beforePlex = dohQueries
            val plexAddrs = dns.lookup("192-168-1-20.abcdef0123456789.plex.direct")
            assertEquals("*.plex.direct must resolve locally without DoH", beforePlex, dohQueries)
            assertEquals("192.168.1.20", plexAddrs.first().hostAddress)
        } finally {
            PublicDohResolver.configure(prevEnabled, prevProvider.id)
        }
    }

    @Test
    fun m226_playbackProxyCookieJarPersistsSameOriginAndBlocksCrossOriginOrInsecureLeaks() {
        val jar = ProxyTrustStore.PlaybackProxyCookieJar(maxCookies = 16)
        val originA = "https://cdn-a.example.com/hls/master.m3u8".toHttpUrl()
        val segmentA = "https://cdn-a.example.com/hls/seg001.ts".toHttpUrl()
        val insecureA = "http://cdn-a.example.com/hls/seg001.ts".toHttpUrl()
        val originB = "https://cdn-b.example.com/hls/seg001.ts".toHttpUrl()

        val sessionCookie = Cookie.parse(originA, "hdntl=tok123; Path=/hls; Secure; HttpOnly")!!
        jar.saveFromResponse(originA, listOf(sessionCookie))

        val loadedA = jar.loadForRequest(segmentA)
        assertEquals(1, loadedA.size)
        assertEquals("hdntl", loadedA.single().name)
        assertEquals("tok123", loadedA.single().value)

        assertTrue("Secure cookie must not leak over HTTP", jar.loadForRequest(insecureA).isEmpty())
        assertTrue("Cookie must not leak to different origin", jar.loadForRequest(originB).isEmpty())

        jar.clear()
        assertTrue(jar.loadForRequest(segmentA).isEmpty())
    }

    @Test
    fun m227_savedRecordingPlayerAppliesUserEngineConfigFromProvider() {
        val tmp = Files.createTempDirectory("dialbird-p23a-saved-").toFile()
        val paths = WindowsPlatformPaths.detect(tmp).ensureDirectories()
        val fakeSmb = object : SmbDvrSecretStore {
            override fun getSmbDvrConfig(): SmbDvrConfig = SmbDvrConfig()
            override fun setSmbDvrConfig(config: SmbDvrConfig) = Unit
            override fun clearSmbDvrConfig() = Unit
        }
        val customCfg = PlayerEngineConfig(
            videoDecoderMode = VideoDecoderMode.SOFTWARE,
            stereoDownmix = true,
            audioSyncOffsetMs = 175,
            broadcastLoudnessMode = BroadcastLoudnessMode.NIGHT,
        )
        val player = WindowsSavedRecordingPlayer(
            paths = paths,
            smbSecretStore = fakeSmb,
            smbRelativePath = "",
            expectedTargetId = "",
            isGrowingProvider = { false },
            httpHeaders = emptyMap(),
            allowedHttpOriginBaseUrl = null,
            sharedPrefs = InMemoryPreferencesStore(),
            engineConfigProvider = { customCfg },
        )
        try {
            val applied = player.currentEngineConfigForTest()
            assertEquals(VideoDecoderMode.SOFTWARE, applied.videoDecoderMode)
            assertTrue(applied.stereoDownmix)
            assertEquals(175, applied.audioSyncOffsetMs)
            assertEquals(BroadcastLoudnessMode.NIGHT, applied.broadcastLoudnessMode)
        } finally {
            player.release()
            tmp.deleteRecursively()
        }
    }

    @Test
    fun m228_desktopEspnFetcherDelegatesStandingsAndBoxScoreWithModuleGating() = runBlocking {
        var enabled = true
        var standingsCalls = 0
        var boxScoreCalls = 0
        val fakeDelegate = object : EspnFetcher {
            override suspend fun fetchMyTeamsAndLeague(
                myTeams: List<MyTeamConfig>,
                targetScoreboard: ScoreboardConfig?,
                allScoreboards: List<ScoreboardConfig>,
                forceRefresh: Boolean,
                enabledLeagues: Set<String>,
            ): EspnFetchSnapshot = EspnFetchSnapshot(emptyMap(), emptyMap(), emptyList(), false, 0.0)

            override suspend fun fetchLeagueStandings(
                leagueKey: String,
                leagueLabel: String,
                sportPath: String,
                forceRefresh: Boolean,
            ): LeagueStandings {
                standingsCalls++
                return LeagueStandings(
                    leagueKey = leagueKey,
                    leagueLabel = leagueLabel,
                    groups = emptyList(),
                    fetchedAtMs = 100L,
                )
            }

            override suspend fun fetchGameBoxScore(
                gameId: String,
                espnEventId: String,
                leagueKey: String,
                sportPath: String,
                isLive: Boolean,
                isCompleted: Boolean,
                forceRefresh: Boolean,
            ): GameBoxScore {
                boxScoreCalls++
                return GameBoxScore(
                    gameId = gameId,
                    espnEventId = espnEventId,
                    leagueKey = leagueKey,
                    fetchedAtMs = 100L,
                )
            }
        }
        val fetcher = createDesktopEspnFetcher(
            httpClient = IptvHttpClient(),
            isSportsModuleEnabled = { enabled },
            delegateFactory = { fakeDelegate },
        )

        assertNotNull(fetcher.fetchLeagueStandings("nfl", "NFL", "football/nfl", false))
        assertNotNull(fetcher.fetchGameBoxScore("g1", "401", "nfl", "football/nfl", true, false, false))
        assertEquals(1, standingsCalls)
        assertEquals(1, boxScoreCalls)

        enabled = false
        assertNull(fetcher.fetchLeagueStandings("nfl", "NFL", "football/nfl", false))
        assertNull(fetcher.fetchGameBoxScore("g1", "401", "nfl", "football/nfl", true, false, false))
        assertEquals(1, standingsCalls)
        assertEquals(1, boxScoreCalls)
    }
}
