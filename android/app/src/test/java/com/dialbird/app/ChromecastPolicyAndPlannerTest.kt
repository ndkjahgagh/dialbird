package com.dialbird.app

import com.dialbird.app.cast.CastPlanResult
import com.dialbird.app.cast.CastPlaybackProgress
import com.dialbird.app.cast.CastRejectReason
import com.dialbird.app.cast.CastStreamPlanner
import com.dialbird.app.cast.CastTargetRef
import com.dialbird.app.cast.DialbirdCastController
import com.dialbird.app.data.config.SourceSecrets
import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.db.SourceType
import com.dialbird.app.player.ViewerTransport
import com.dialbird.app.testing.DialbirdGlobalStateRule
import com.dialbird.app.ui.PlayQualityPolicies
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.net.InetAddress

class ChromecastPolicyAndPlannerTest {

    @get:Rule
    val globalState = DialbirdGlobalStateRule()

    @Test
    fun castAllowedOnlyOnHandheldWithGmsNeverOnTv() {
        assertFalse(PlayQualityPolicies.isCastAllowedForDevice(isTvDevice = true, hasGooglePlayServices = true))
        assertFalse(PlayQualityPolicies.isCastAllowedForDevice(isTvDevice = true, hasGooglePlayServices = false))
        assertFalse(PlayQualityPolicies.isCastAllowedForDevice(isTvDevice = false, hasGooglePlayServices = false))
        assertTrue(PlayQualityPolicies.isCastAllowedForDevice(isTvDevice = false, hasGooglePlayServices = true))
    }

    @Test
    fun idleCastStatusRetainsVodProgressWhenTheReceiverDropsItsPosition() {
        val active = CastPlaybackProgress(positionMs = 35_000, durationMs = 90_000)
        val empty = CastPlaybackProgress()
        val finalSample = active.copy(positionMs = 36_000)
        assertEquals(active, DialbirdCastController.selectStatusProgress(active, empty, becameIdle = true))
        assertEquals(finalSample, DialbirdCastController.selectStatusProgress(active, finalSample, becameIdle = true))
        assertEquals(empty, DialbirdCastController.selectStatusProgress(active, empty, becameIdle = false))
    }

    @Test
    fun replacementCastIgnoresOldReceiverProgressEvenWhenTheUrlIsReused() {
        val hash = CastTargetRef.computeContentHash("https://example.test/movie.mp4")
        val old = CastTargetRef(type = "vod", loadNonce = "profile-a-load", contentHash = hash)
        val replacement = old.copy(loadNonce = "profile-b-load")
        assertFalse(DialbirdCastController.matchesLoadIdentity(replacement, old, hash))
        assertFalse(DialbirdCastController.matchesLoadIdentity(replacement, replacement, "different-content"))
        assertFalse(DialbirdCastController.matchesLoadIdentity(replacement, null, hash))
        assertTrue(DialbirdCastController.matchesLoadIdentity(replacement, replacement, hash))
    }

    @Test
    fun sanitizeVolumeGuardsNaNInfinityAndOutOfRangeValues() {
        assertEquals(0.65, DialbirdCastController.sanitizeVolume(Double.NaN, fallback = 0.65), 1e-9)
        assertEquals(1.0, DialbirdCastController.sanitizeVolume(Double.NaN, fallback = Double.NaN), 1e-9)
        assertEquals(0.4, DialbirdCastController.sanitizeVolume(Double.POSITIVE_INFINITY, fallback = 0.4), 1e-9)
        assertEquals(0.4, DialbirdCastController.sanitizeVolume(Double.NEGATIVE_INFINITY, fallback = 0.4), 1e-9)
        assertEquals(0.0, DialbirdCastController.sanitizeVolume(-0.25, fallback = 0.5), 1e-9)
        assertEquals(1.0, DialbirdCastController.sanitizeVolume(1.5, fallback = 0.5), 1e-9)
        assertEquals(0.75, DialbirdCastController.sanitizeVolume(0.75, fallback = 0.5), 1e-9)
    }

    @Test
    fun plannerRewritesXtreamLiveTsSubpathAndThreeSegToHlsAndSanitizesLogo() {
        StreamUrlResolver.updateActiveConfiguredSecrets(
            listOf(
                SourceSecrets(
                    xtreamBaseUrl = "https://panel.example.com",
                    xtreamUsername = "alice",
                    xtreamPassword = "secretpassword123",
                ),
            ),
        )
        try {
            val standard = CastStreamPlanner.plan(
                rawUrl = "https://panel.example.com/live/alice/secretpassword123/4242.ts?token=abc",
                sourceType = SourceType.XTREAM,
                isLive = true,
                title = "ESPN HD",
                subtitle = "SportsCenter",
                logoUrl = "https://cdn.example.com/logo.png?token=shouldstrip",
                streamRefHint = "xtream:live:4242.ts",
            ) as CastPlanResult.Ready
            assertEquals("https://panel.example.com/live/alice/secretpassword123/4242.m3u8?token=abc", standard.payload.url)
            assertEquals("application/x-mpegURL", standard.payload.contentType)
            assertTrue(standard.payload.isLive)
            assertEquals("", standard.payload.artworkUrl)
            assertEquals(0L, standard.payload.startPositionMs)

            // Subpath Xtream panel + #fragment preserved
            val subpath = CastStreamPlanner.plan(
                rawUrl = "https://panel.example.com/iptv/live/alice/secretpassword123/4242.ts?x=1#frag",
                sourceType = SourceType.XTREAM,
                isLive = true,
                title = "Subpath",
            ) as CastPlanResult.Ready
            assertEquals("https://panel.example.com/iptv/live/alice/secretpassword123/4242.m3u8?x=1#frag", subpath.payload.url)

            // 3-segment Xtream live URL without /live/ prefix
            val threeSeg = CastStreamPlanner.plan(
                rawUrl = "https://panel.example.com/alice/secretpassword123/4242.ts",
                sourceType = SourceType.XTREAM,
                isLive = true,
                title = "ThreeSeg",
            ) as CastPlanResult.Ready
            assertEquals("https://panel.example.com/alice/secretpassword123/4242.m3u8", threeSeg.payload.url)

            // Non-Xtream generic 3-segment path is NOT rewritten
            val generic = CastStreamPlanner.plan(
                rawUrl = "https://cdn.example.com/hls/us/4242.ts",
                sourceType = SourceType.M3U_PLAYLIST,
                isLive = true,
                title = "Generic",
            ) as CastPlanResult.Ready
            assertEquals("https://cdn.example.com/hls/us/4242.ts", generic.payload.url)
            assertEquals("video/mp2t", generic.payload.contentType)
        } finally {
            StreamUrlResolver.resetConfiguredSecretsForTest()
        }
    }

    @Test
    fun plannerAcceptsPublicHttpsHlsDashQueryHintsAndDetectsPipeOrCustomHeaders() {
        StreamUrlResolver.updateActiveConfiguredSecrets(emptyList())
        try {
            val hls = CastStreamPlanner.plan(
                rawUrl = "https://streams.example.com/channel/master.m3u8",
                sourceType = SourceType.M3U_PLAYLIST,
                isLive = true,
                title = "News 1",
                logoUrl = "https://cdn.example.com/news1.png",
            ) as CastPlanResult.Ready
            assertEquals("application/x-mpegURL", hls.payload.contentType)
            assertEquals("https://cdn.example.com/news1.png", hls.payload.artworkUrl)
            assertFalse(hls.payload.hasCustomHeaders)

            val queryHls = CastStreamPlanner.plan(
                rawUrl = "https://streams.example.com/play?id=99&output=hls|User-Agent=CustomPlayer/1.0",
                sourceType = SourceType.M3U_PLAYLIST,
                isLive = false,
                title = "Query HLS",
            ) as CastPlanResult.Ready
            assertEquals("https://streams.example.com/play?id=99&output=hls", queryHls.payload.url)
            assertFalse("|" in queryHls.payload.url)
            assertEquals("application/x-mpegURL", queryHls.payload.contentType)
            assertTrue(queryHls.payload.hasCustomHeaders)

            val mp4 = CastStreamPlanner.plan(
                rawUrl = "https://vod.example.com/replays/game1.mp4",
                sourceType = SourceType.XTREAM,
                isLive = false,
                title = "Game Replay",
                startPositionMs = 45_000L,
                customHeaders = mapOf("Referer" to "https://vod.example.com"),
            ) as CastPlanResult.Ready
            assertEquals("video/mp4", mp4.payload.contentType)
            assertEquals(45_000L, mp4.payload.startPositionMs)
            assertTrue(mp4.payload.hasCustomHeaders)

            val explicitUa = CastStreamPlanner.plan(
                rawUrl = "https://streams.example.com/live/manifest.mpd",
                sourceType = SourceType.M3U_PLAYLIST,
                isLive = true,
                title = "DASH Live",
                hasExplicitCustomUserAgent = true,
            ) as CastPlanResult.Ready
            assertEquals("application/dash+xml", explicitUa.payload.contentType)
            assertTrue(explicitUa.payload.hasCustomHeaders)
        } finally {
            StreamUrlResolver.resetConfiguredSecretsForTest()
        }
    }

    @Test
    fun plannerRejectsHdHomeRunLocalNasPrivateLanFromPublicSourceAndStripsPrivateOrSecretLogos() {
        StreamUrlResolver.updateActiveConfiguredSecrets(
            listOf(SourceSecrets(xtreamBaseUrl = "https://panel.example.com", xtreamUsername = "u1", xtreamPassword = "mySecretLogoPass")),
        )
        try {
            val hdhr = CastStreamPlanner.plan(
                rawUrl = "http://192.168.1.50:5004/auto/v4.1",
                sourceType = SourceType.HDHOMERUN,
                isLive = true,
                title = "NBC OTA",
            )
            assertEquals(CastPlanResult.Rejected(CastRejectReason.HDHOMERUN_OTA), hdhr)

            val jellyfinTuner = CastStreamPlanner.plan(
                rawUrl = "jellyfin:a1",
                sourceType = SourceType.JELLYFIN_LIVE,
                isLive = true,
                title = "Tuner channel",
                allowPrivateLan = true,
            )
            assertEquals(CastPlanResult.Rejected(CastRejectReason.UNSUPPORTED_PROTOCOL), jellyfinTuner)

            val smb = CastStreamPlanner.plan(
                rawUrl = "smb://192.168.1.20/dvr/game.ts",
                sourceType = null,
                isLive = false,
                title = "Saved Recording",
            )
            assertEquals(CastPlanResult.Rejected(CastRejectReason.LOCAL_OR_NAS_RECORDING), smb)

            val contentUri = CastStreamPlanner.plan(
                rawUrl = "content://com.android.externalstorage.documents/tree/primary",
                sourceType = null,
                isLive = false,
                title = "USB Recording",
            )
            assertEquals(CastPlanResult.Rejected(CastRejectReason.LOCAL_OR_NAS_RECORDING), contentUri)

            val ssrf = CastStreamPlanner.plan(
                rawUrl = "http://169.254.169.254/latest/meta-data",
                sourceType = SourceType.M3U_PLAYLIST,
                isLive = true,
                title = "Blocked",
            )
            assertEquals(CastPlanResult.Rejected(CastRejectReason.TRANSPORT_BLOCKED), ssrf)

            // Private-LAN Cast URL blocked unless source is explicitly private-LAN
            val blockedLan = CastStreamPlanner.plan(
                rawUrl = "http://192.168.1.1/admin/stream.m3u8",
                sourceType = SourceType.M3U_PLAYLIST,
                isLive = true,
                title = "Router SSRF",
                allowPrivateLan = false,
            )
            assertEquals(CastPlanResult.Rejected(CastRejectReason.TRANSPORT_BLOCKED), blockedLan)

            val allowedLan = CastStreamPlanner.plan(
                rawUrl = "http://192.168.1.42:8080/live/stream.m3u8",
                sourceType = SourceType.M3U_PLAYLIST,
                isLive = true,
                title = "Explicit LAN Server",
                allowPrivateLan = true,
            )
            assertTrue(allowedLan is CastPlanResult.Ready)

            // Logo sanitization rejects LAN hosts, credential params, configured secrets, and oversize URLs
            assertEquals("", StreamUrlResolver.sanitizePublicLogoUrl("http://192.168.1.1/router.png"))
            assertEquals("", StreamUrlResolver.sanitizePublicLogoUrl("http://100.64.0.10/logo.png"))
            assertEquals("", StreamUrlResolver.sanitizePublicLogoUrl("http://[fd12:3456::1]/logo.png"))
            assertEquals("", StreamUrlResolver.sanitizePublicLogoUrl("http://router.local/logo.png"))
            assertEquals("", StreamUrlResolver.sanitizePublicLogoUrl("http://nas/logo.png"))
            assertEquals("", StreamUrlResolver.sanitizePublicLogoUrl("https://cdn.example.com/logo.png?u=alice&p=secret"))
            assertEquals("", StreamUrlResolver.sanitizePublicLogoUrl("https://cdn.example.com/logo.png?access_token=abc"))
            assertEquals("", StreamUrlResolver.sanitizePublicLogoUrl("https://cdn.example.com/logo.png?sid=xyz123"))
            assertEquals("", StreamUrlResolver.sanitizePublicLogoUrl("https://cdn.example.com/mySecretLogoPass/logo.png"))
            assertEquals("", StreamUrlResolver.sanitizePublicLogoUrl("https://cdn.example.com/" + "a".repeat(1025) + ".png"))
            assertEquals("https://cdn.example.com/logos/espn.png", StreamUrlResolver.sanitizePublicLogoUrl("https://cdn.example.com/logos/espn.png"))

            val empty = CastStreamPlanner.plan(
                rawUrl = "   ",
                sourceType = SourceType.M3U_PLAYLIST,
                isLive = true,
                title = "Empty",
            )
            assertEquals(CastPlanResult.Rejected(CastRejectReason.EMPTY_URL), empty)
        } finally {
            StreamUrlResolver.resetConfiguredSecretsForTest()
        }
    }

    @Test
    fun verifyResolvedDestinationsEnforcesDnsSsrfMatrixAndTargetRefOmitsLocalProfileId() {
        val publicPayload = (
            CastStreamPlanner.plan(
                rawUrl = "https://streams.example.com/channel/master.m3u8",
                sourceType = SourceType.M3U_PLAYLIST,
                isLive = true,
                title = "Public HLS",
                logoUrl = "https://cdn.example.com/logo.png",
            ) as CastPlanResult.Ready
        ).payload

        assertTrue(
            CastStreamPlanner.verifyResolvedDestinations(publicPayload, allowPrivateLan = false) {
                arrayOf(InetAddress.getByName("93.184.216.34"))
            } is CastPlanResult.Ready,
        )
        // Private LAN DNS rebind blocked when allowPrivateLan = false, allowed when allowPrivateLan = true
        assertEquals(
            CastPlanResult.Rejected(CastRejectReason.TRANSPORT_BLOCKED),
            CastStreamPlanner.verifyResolvedDestinations(publicPayload, allowPrivateLan = false) {
                arrayOf(InetAddress.getByName("192.168.1.50"))
            },
        )
        assertTrue(
            CastStreamPlanner.verifyResolvedDestinations(publicPayload, allowPrivateLan = true) {
                arrayOf(InetAddress.getByName("192.168.1.50"))
            } is CastPlanResult.Ready,
        )
        // Loopback & cloud IMDS always blocked even when allowPrivateLan = true
        assertEquals(
            CastPlanResult.Rejected(CastRejectReason.TRANSPORT_BLOCKED),
            CastStreamPlanner.verifyResolvedDestinations(publicPayload, allowPrivateLan = true) {
                arrayOf(InetAddress.getByName("127.0.0.1"))
            },
        )
        assertEquals(
            CastPlanResult.Rejected(CastRejectReason.TRANSPORT_BLOCKED),
            CastStreamPlanner.verifyResolvedDestinations(publicPayload, allowPrivateLan = true) {
                arrayOf(InetAddress.getByName("169.254.169.254"))
            },
        )
        // Empty DNS / lookup error fails closed
        assertEquals(
            CastPlanResult.Rejected(CastRejectReason.TRANSPORT_BLOCKED),
            CastStreamPlanner.verifyResolvedDestinations(publicPayload, allowPrivateLan = false) { emptyArray() },
        )

        // Wire customData JSON must never leak localOwnerProfileId to a shared Chromecast receiver
        val ref = CastTargetRef(
            type = "live",
            channelId = "ch_1",
            sourceId = "src_1",
            loadNonce = "nonce-1",
            contentHash = "hash-1",
            localOwnerProfileId = "kids_profile_secret",
        )
        val wireMap = ref.toWireMap()
        assertEquals(1, wireMap["dialbirdCastRef"])
        assertEquals("live", wireMap["type"])
        assertEquals("ch_1", wireMap["channelId"])
        assertEquals("nonce-1", wireMap["loadNonce"])
        assertFalse("localOwnerProfileId key must be omitted", wireMap.containsKey("localOwnerProfileId"))
        assertFalse(
            "localOwnerProfileId value must not be serialized to receiver customData",
            wireMap.values.any { it.toString().contains("kids_profile_secret") },
        )
    }

    @Test
    fun remoteCastClosedEstablishesPerAccountAndGlobalHandoffSettleWindows() = runBlocking {
        // Account-scoped settle does not stall unrelated accounts
        ViewerTransport.remoteCastClosed("acct_a")
        val unrelatedCompleted = withTimeoutOrNull(1_200L) {
            ViewerTransport.awaitHandoff("acct_b")
        }
        assertEquals(true, unrelatedCompleted)

        // Matching account awaits settle window (still pending immediately after close)
        val sameImmediate = withTimeoutOrNull(100L) {
            ViewerTransport.awaitHandoff("acct_a")
        }
        assertEquals(null, sameImmediate)
        assertTrue(ViewerTransport.awaitHandoff("acct_a"))

        // Default global remoteCastClosed() gates any account
        ViewerTransport.remoteCastClosed()
        val globalImmediate = withTimeoutOrNull(100L) {
            ViewerTransport.awaitHandoff("cast_test_account")
        }
        assertEquals(null, globalImmediate)
        assertTrue(ViewerTransport.awaitHandoff("cast_test_account"))
    }
}
