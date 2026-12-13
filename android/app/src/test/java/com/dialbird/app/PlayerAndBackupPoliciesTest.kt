package com.dialbird.app

import com.dialbird.app.data.config.BackupPlaybackSettings
import com.dialbird.app.data.config.ConfigBackupCodec
import com.dialbird.app.data.config.InMemorySecretStore
import com.dialbird.app.data.config.SourceSecrets
import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.ChannelPrefEntity
import com.dialbird.app.data.db.ClassificationMode
import com.dialbird.app.data.db.EpgProgramEntity
import com.dialbird.app.data.db.GroupPrefEntity
import com.dialbird.app.data.db.MyTeamEntity
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.db.SourceType
import com.dialbird.app.player.FailoverCircuitBreaker
import com.dialbird.app.player.IptvPlayerPool
import com.dialbird.app.player.MultiViewBudgetPolicy
import com.dialbird.app.player.PlaybackEventDisposition
import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.TimeZone

class PlayerAndBackupPoliciesTest {

    @Test
    fun multiViewBudgetScansPastMaxTilesToFillSpareSourcePeers() {
        val singleConn = PlaylistSourceEntity(
            id = "s1",
            name = "Single",
            sourceType = SourceType.XTREAM.name,
            classificationMode = ClassificationMode.RAW_PROVIDER_SMART_FILTER.name,
            maxConnections = 1,
            enabled = true,
        )
        val hiddenBudget = MultiViewBudgetPolicy.computeBudget(listOf(singleConn), deviceDecoderCap = 2)
        assertFalse(hiddenBudget.isMultiViewSupported)
        assertEquals(1, hiddenBudget.maxConcurrentTiles)
        assertTrue(hiddenBudget.allowedLayouts.isEmpty())

        val secondSrc = singleConn.copy(id = "s2", name = "Second", priority = 10, maxConnections = 1)
        val splitBudget = MultiViewBudgetPolicy.computeBudget(listOf(singleConn, secondSrc), deviceDecoderCap = 4)
        assertTrue(splitBudget.isMultiViewSupported)
        assertEquals(2, splitBudget.maxConcurrentTiles)
        assertEquals(listOf("2-split"), splitBudget.allowedLayouts)

        val fourConn = singleConn.copy(maxConnections = 4)
        val quadCapped = MultiViewBudgetPolicy.computeBudget(listOf(fourConn), deviceDecoderCap = 2)
        assertEquals(2, quadCapped.maxConcurrentTiles)
        assertEquals(listOf("2-split"), quadCapped.allowedLayouts)

        // Req1 & Req2 & Req3: Req1 consumes s1; Req2 has no s2 peer so skipped; Req3 comes from s2 -> fills slot 2!
        val ch1 = ChannelEntity(channelId = "c1", sourceId = "s1", streamRef = "xtream:live:1.ts", title = "ESPN", canonicalKey = "NET:ESPN")
        val ch2NoPeer = ChannelEntity(channelId = "c2", sourceId = "s1", streamRef = "xtream:live:2.ts", title = "ONLY S1", canonicalKey = "NET:ONLY_S1")
        val ch3OnS2 = ChannelEntity(channelId = "c3", sourceId = "s2", streamRef = "http://s2/fox", title = "FOX", canonicalKey = "NET:FOX")

        val assigned = MultiViewBudgetPolicy.assignChannelsRespectingSourceLimits(
            requestedChannels = listOf(ch1, ch2NoPeer, ch3OnS2),
            allEnabledChannels = listOf(ch1, ch2NoPeer, ch3OnS2),
            sourcesById = mapOf("s1" to singleConn, "s2" to secondSrc),
            maxTiles = 2,
        )
        assertEquals(listOf("c1", "c3"), assigned.map { it.channelId })
    }

    @Test
    fun failoverCircuitBreakerFlipsFormatForBothLiveAndCatchupAndHoldsRateLimit() {
        val cb = FailoverCircuitBreaker()
        val (liveFlip, _) = cb.classifyPlaybackEndingOrError(
            streamUrl = "http://host/live/u/p/123.ts",
            isLiveStream = true,
            isUnrecognizedFormat = true,
            formatFlipAlreadyAttempted = false,
            nowMs = 1_000L,
        )
        assertEquals(PlaybackEventDisposition.RETRY_ALTERNATE_FORMAT_ZERO_PENALTY, liveFlip)

        val (vodFlip, _) = cb.classifyPlaybackEndingOrError(
            streamUrl = "http://host/timeshift/u/p/60/123.ts",
            isLiveStream = false,
            isUnrecognizedFormat = true,
            formatFlipAlreadyAttempted = false,
            nowMs = 1_500L,
        )
        assertEquals(PlaybackEventDisposition.RETRY_ALTERNATE_FORMAT_ZERO_PENALTY, vodFlip)

        val (holdDisp, holdDelay) = cb.classifyPlaybackEndingOrError(
            streamUrl = "http://host/live/u/p/123.ts",
            isLiveStream = true,
            httpStatusCode = 429,
            nowMs = 2_000L,
        )
        assertEquals(PlaybackEventDisposition.CIRCUIT_OPEN_HOLD_CURRENT, holdDisp)
        assertTrue(holdDelay >= 3_000L)

        val (mvDisp, _) = cb.classifyPlaybackEndingOrError(
            streamUrl = "http://host/live/u/p/123.ts",
            isLiveStream = true,
            isMultiViewTile = true,
            isCodecResourceExhausted = true,
            nowMs = 2_500L,
        )
        assertEquals(PlaybackEventDisposition.FALLBACK_SINGLE_VIEW, mvDisp)
    }

    @Test
    fun streamUrlResolverHandlesM3uXtreamTimeshiftFlussonicStartOverAndSsrfGuard() {
        assertTrue(StreamUrlResolver.isSafeHttpUrl("https://iptv.example.com/playlist.m3u"))
        assertFalse(StreamUrlResolver.isSafeHttpUrl("file:///etc/passwd"))
        assertFalse(StreamUrlResolver.isSafeHttpUrl("javascript:alert(1)"))
        assertFalse(StreamUrlResolver.isSafeHttpUrl("http://169.254.169.254/latest/meta-data"))

        val split = StreamUrlResolver.splitUrlAndPipeHeaders("https://cdn.example.com/live.m3u8|User-Agent=VLC/3&Referer=https://site.example")
        assertEquals("https://cdn.example.com/live.m3u8", split.cleanUrl)
        assertEquals("VLC/3", split.userAgent)
        assertEquals("https://site.example", split.referer)

        val xtSrc = PlaylistSourceEntity(
            id = "xt",
            name = "Xtream",
            sourceType = SourceType.XTREAM.name,
            classificationMode = ClassificationMode.RAW_PROVIDER_SMART_FILTER.name,
            serverTimezone = "UTC",
        )
        val xtSecrets = SourceSecrets(
            xtreamBaseUrl = "http://primary.example.com:8080/player_api.php",
            xtreamBackupBaseUrl = "http://backup.example.com:8080",
            xtreamUsername = "alex@example.com",
            xtreamPassword = "secretPass",
        )
        val ch = ChannelEntity(
            channelId = "c_xt",
            sourceId = "xt",
            streamRef = "xtream:live:4242.ts",
            title = "ESPN",
            hasCatchup = true,
            catchupType = "xc",
            catchupDays = 7,
        )
        val primaryLive = StreamUrlResolver.resolveLivePlayback(ch, xtSrc, xtSecrets, useBackupDns = false)
        assertEquals("http://primary.example.com:8080/live/alex@example.com/secretPass/4242.ts", primaryLive.url)

        val backupLive = StreamUrlResolver.resolveLivePlayback(ch, xtSrc, xtSecrets, useBackupDns = true)
        assertEquals("http://backup.example.com:8080/live/alex@example.com/secretPass/4242.ts", backupLive.url)

        val prog = EpgProgramEntity(
            sourceId = "xt",
            tvgIdLower = "espn.us",
            startEpochSec = 1_750_000_000L,
            endEpochSec = 1_750_003_600L,
            title = "SportsCenter",
        )
        val catchupReq = StreamUrlResolver.resolveCatchupPlayback(ch, prog, xtSrc, xtSecrets, nowEpochSec = 1_750_010_000L)!!
        assertTrue(catchupReq.url.contains("/timeshift/alex@example.com/secretPass/60/"))
        assertTrue(catchupReq.url.endsWith("/4242.ts"))

        // Flussonic catchup template verification
        val flussonicCh = ChannelEntity(
            channelId = "c_flu",
            sourceId = "m3u",
            streamRef = "http://flu.example.com/ch1/index.m3u8",
            title = "Sport 1",
            hasCatchup = true,
            catchupType = "flussonic",
        )
        val m3uSrc = PlaylistSourceEntity(
            id = "m3u",
            name = "M3U",
            sourceType = SourceType.M3U_PLAYLIST.name,
            classificationMode = ClassificationMode.CURATED_PASSTHROUGH.name,
        )
        val fluReq = StreamUrlResolver.resolveCatchupPlayback(flussonicCh, prog, m3uSrc, SourceSecrets(), nowEpochSec = 1_750_010_000L)!!
        assertTrue(fluReq.url.contains("utc=1750000000"))
        assertTrue(fluReq.url.contains("lutc=1750010000"))
    }

    @Test
    fun configBackupCodecV3RoundTripsRegionsChannelPrefsAndSettings() {
        val secretStore = InMemorySecretStore()
        val src = PlaylistSourceEntity(
            id = "src1",
            name = "Provider A",
            sourceType = SourceType.XTREAM.name,
            classificationMode = ClassificationMode.RAW_PROVIDER_SMART_FILTER.name,
            maxConnections = 2,
        )
        secretStore.setSecrets(
            "src1",
            SourceSecrets(
                xtreamBaseUrl = "http://host.example.com:8080",
                xtreamUsername = "user1",
                xtreamPassword = "verySecretPassword",
            ),
        )

        val settings = BackupPlaybackSettings(
            useDeviceLocalTimezone = false,
            manualTimezoneId = "America/New_York",
            use24HourTime = true,
            afrMode = "ALWAYS_MATCH",
            liveBufferProfile = "LARGE",
            audioOutputMode = "HDMI_PASSTHROUGH",
            videoDecoderMode = "SOFTWARE",
            onboardingCompleted = true,
            selectedRegions = listOf("Northeast", "South"),
            selectedMetros = listOf("NEW_YORK", "DALLAS"),
            enabledLeagues = listOf("nfl", "nba"),
            multiViewDecoderCap = 3,
        )

        val sanitizedJson = ConfigBackupCodec.exportJson(
            sources = listOf(src),
            secretProvider = secretStore,
            favoriteIds = listOf("ch_1"),
            groupPrefs = listOf(GroupPrefEntity("US Movies", hidden = true, sortOrder = 0)),
            channelPrefs = listOf(
                ChannelPrefEntity(
                    channelId = "ch_1",
                    hidden = false,
                    epgOffsetMinutes = 30,
                    preferredVideoDecoder = "SOFTWARE",
                )
            ),
            myTeams = listOf(MyTeamEntity(teamKey = "alabama", displayName = "Alabama", shortName = "Alabama", badgeCode = "ALA")),
            settings = settings,
            includeCredentials = false,
        )
        assertFalse(sanitizedJson.contains("verySecretPassword"))
        val decoded = ConfigBackupCodec.decodeJson(sanitizedJson)
        assertEquals("Dialbird", decoded.app)
        assertEquals(ConfigBackupCodec.PRE_DISPATCHARR_SCHEMA_VERSION, decoded.schemaVersion) // no DISPATCHARR source -> v7
        assertFalse(decoded.includesCredentials)
        assertNull(decoded.sources[0].secrets)
        assertEquals(listOf("ch_1"), decoded.favoriteChannelIds)
        assertEquals(1, decoded.channelPrefs.size)
        assertEquals(30, decoded.channelPrefs[0].epgOffsetMinutes)
        assertEquals("ALWAYS_MATCH", decoded.settings.afrMode)
        assertEquals(listOf("NEW_YORK", "DALLAS"), decoded.settings.selectedMetros)
        assertEquals(3, decoded.settings.multiViewDecoderCap)

        // Legacy v3 backup JSON still decodes cleanly
        val legacyV3Json = """{"app":"Dialbird","schemaVersion":3,"exportedAtEpochSec":1700000000,"includesCredentials":false,"sources":[],"favoriteChannelIds":["ch_1"],"settings":{"use24HourTime":true,"afrMode":"ALWAYS_MATCH"}}"""
        val decodedLegacyV3 = ConfigBackupCodec.decodeJson(legacyV3Json)
        assertEquals(3, decodedLegacyV3.schemaVersion)
        assertTrue(decodedLegacyV3.settings.use24HourTime)
        assertEquals("ALWAYS_MATCH", decodedLegacyV3.settings.afrMode)
        assertEquals(listOf("ch_1"), decodedLegacyV3.favoriteChannelIds)

        val fullJson = ConfigBackupCodec.exportJson(
            sources = listOf(src),
            secretProvider = secretStore,
            favoriteIds = listOf("ch_1"),
            groupPrefs = emptyList(),
            channelPrefs = emptyList(),
            myTeams = emptyList(),
            settings = BackupPlaybackSettings(),
            includeCredentials = true,
        )
        val decodedFull = ConfigBackupCodec.decodeJson(fullJson)
        assertTrue(decodedFull.includesCredentials)
        assertEquals("verySecretPassword", decodedFull.sources[0].secrets?.xtreamPassword)
    }

    @Test
    fun streamUrlResolverHardensTokenizationSsrfHostSwapNumericTzAndPipeHeaders() {
        // Match-only tokenization leaves third-party ?token= intact & encodes special Xtream chars on expand
        val m3uSecrets = SourceSecrets(
            playlistUrl = "https://panel.example.com/get.php?token=MASTER_TOK_99",
            xtreamBaseUrl = "https://xt.example.com:8443",
            xtreamUsername = "u+name@x",
            xtreamPassword = "p&word=1",
        )
        val m3uCtx = StreamUrlResolver.buildRedactionContext("s1", m3uSecrets)
        val thirdParty = StreamUrlResolver.tokenizeUrlForStorage(
            "https://cdn.other.com/live.m3u8?token=OTHER_STREAM_KEY&p=9",
            m3uCtx,
        )
        assertEquals("https://cdn.other.com/live.m3u8?token=OTHER_STREAM_KEY&p=9", thirdParty)

        val masterTokUrl = StreamUrlResolver.tokenizeUrlForStorage(
            "https://panel.example.com/live.ts?token=MASTER_TOK_99",
            m3uCtx,
        )
        assertEquals("https://panel.example.com/live.ts?token={M3U_TOKEN}", masterTokUrl)

        val xtStored = StreamUrlResolver.tokenizeUrlForStorage(
            "https://xt.example.com:8443/live/u%2Bname%40x/p%26word%3D1/777.ts?wmsAuthSign=abc",
            m3uCtx,
        )
        assertTrue(xtStored.contains("/{XU}/{XP}/777.ts?wmsAuthSign=abc"))
        val expanded = StreamUrlResolver.resolveStreamRef(xtStored, m3uSecrets, useBackupDns = false)
        assertTrue(expanded.contains("u%2Bname@x/p%26word%3D1/777.ts?wmsAuthSign=abc"))

        // SSRF host blocking across IPv4/IPv6/hex/mapped/trailing-dot
        assertFalse(StreamUrlResolver.isSafeHttpUrl("http://localhost/get.m3u"))
        assertFalse(StreamUrlResolver.isSafeHttpUrl("http://127.0.0.1:8080/live"))
        assertFalse(StreamUrlResolver.isSafeHttpUrl("http://[::1]/live"))
        assertFalse(StreamUrlResolver.isSafeHttpUrl("http://[::ffff:169.254.169.254]/latest/meta-data"))
        assertFalse(StreamUrlResolver.isSafeHttpUrl("http://0xa9fea9fe/latest/meta-data"))
        assertFalse(StreamUrlResolver.isSafeHttpUrl("http://[fd00:ec2::254]/latest/meta-data"))
        assertFalse(StreamUrlResolver.isSafeHttpUrl("http://metadata.google.internal./computeMetadata"))

        // Custom header validation
        assertTrue(StreamUrlResolver.isValidCustomHeaderName("X-Api-Key"))
        assertFalse(StreamUrlResolver.isValidCustomHeaderName("Host"))
        assertFalse(StreamUrlResolver.isValidCustomHeaderName("Cookie"))
        assertFalse(StreamUrlResolver.isValidCustomHeaderName("X-Bad\r\nHeader"))

        // Pipe headers preserve %XX in cleanUrl while decoding %XX and preserving + in header values and embedded & in Referer
        val pipeParsed = StreamUrlResolver.splitUrlAndPipeHeaders(
            "https://edge.example.com/a%2Bb.ts|User-Agent=Mozilla%2F5.0+Custom%2B1&Referer=https://site.example/watch?a=1&b=2"
        )
        assertEquals("https://edge.example.com/a%2Bb.ts", pipeParsed.cleanUrl)
        assertEquals("Mozilla/5.0+Custom+1", pipeParsed.userAgent)
        assertEquals("https://site.example/watch?a=1&b=2", pipeParsed.referer)

        // Catch-up: reject future, support M3U catchup="xc", numeric TZ, and %XX preserving backup host swap
        val xtSrc = PlaylistSourceEntity(
            id = "s_cu",
            name = "CU",
            sourceType = SourceType.M3U_PLAYLIST.name,
            classificationMode = ClassificationMode.RAW_PROVIDER_SMART_FILTER.name,
            serverTimezone = "+02:00",
        )
        val cuSecrets = SourceSecrets(
            xtreamBaseUrl = "http://pri.example.com:8080",
            xtreamBackupBaseUrl = "https://bak.example.com:8443",
            xtreamUsername = "usr",
            xtreamPassword = "pwd",
        )
        assertEquals(
            TimeZone.getTimeZone("GMT+02:00").rawOffset,
            StreamUrlResolver.resolveServerTimeZone("+02:00").rawOffset,
        )
        val m3uXcCh = ChannelEntity(
            channelId = "cu1",
            sourceId = "s_cu",
            streamRef = "http://pri.example.com:8080/live/usr/pwd/505.ts?tok=a%2Bb",
            title = "ESPN",
            hasCatchup = true,
            catchupType = "xc",
            catchupDays = 3,
        )
        val futureProg = EpgProgramEntity(
            sourceId = "s_cu",
            tvgIdLower = "espn",
            startEpochSec = 2_000_000_000L,
            endEpochSec = 2_000_003_600L,
            title = "Future Game",
        )
        assertNull(
            StreamUrlResolver.resolveCatchupPlayback(m3uXcCh, futureProg, xtSrc, cuSecrets, nowEpochSec = 1_900_000_000L)
        )
        val pastProg = EpgProgramEntity(
            sourceId = "s_cu",
            tvgIdLower = "espn",
            startEpochSec = 1_750_000_000L,
            endEpochSec = 1_750_003_600L,
            title = "Past Game",
        )
        val liveBak = StreamUrlResolver.resolveLivePlayback(
            m3uXcCh,
            xtSrc,
            cuSecrets,
            useBackupDns = true,
        )
        assertEquals("https://bak.example.com:8443/live/usr/pwd/505.ts?tok=a%2Bb", liveBak.url)
        val bakReq = StreamUrlResolver.resolveCatchupPlayback(
            m3uXcCh,
            pastProg,
            xtSrc,
            cuSecrets,
            nowEpochSec = 1_750_010_000L,
            useBackupDns = true,
        )!!
        assertTrue(bakReq.url.startsWith("https://bak.example.com:8443/timeshift/usr/pwd/60/"))
        assertTrue(bakReq.url.contains("a%2Bb"))
    }

    @Test
    fun circuitBreakerRapidEofCodecCapAndQueryIdKeyingWork() {
        val cb = FailoverCircuitBreaker()
        // Rapid EOFs over 18s (e.g. with 1s backoff delays) trigger GIVE_UP at 10th event
        var lastDisp = PlaybackEventDisposition.RELOAD_SAME_URL_ZERO_PENALTY
        for (i in 0 until 10) {
            val (d, _) = cb.classifyPlaybackEndingOrError(
                streamUrl = "http://provider.example/play.php?id=101&token=aaa",
                isLiveStream = true,
                isStreamEnded = true,
                nowMs = 1_000L + i * 1_800L,
            )
            lastDisp = d
        }
        assertEquals(PlaybackEventDisposition.GIVE_UP_CHANNEL_UNAVAILABLE, lastDisp)

        // Separate channel id (?id=102) has its own failure state
        val (otherChanDisp, _) = cb.classifyPlaybackEndingOrError(
            streamUrl = "http://provider.example/play.php?id=102&token=aaa",
            isLiveStream = true,
            isStreamEnded = true,
            nowMs = 20_000L,
        )
        assertEquals(PlaybackEventDisposition.RELOAD_SAME_URL_ZERO_PENALTY, otherChanDisp)

        // maxCodecExhaustedAttempts = 2 allows two reloads when codecRetryAlreadyAttempted = false,
        // and immediately gives up when codecRetryAlreadyAttempted = true (P1-46).
        val (c1, _) = cb.classifyPlaybackEndingOrError(
            streamUrl = "http://provider.example/play.php?id=200",
            isCodecResourceExhausted = true,
            codecRetryAlreadyAttempted = false,
            nowMs = 30_000L,
        )
        val (c2, _) = cb.classifyPlaybackEndingOrError(
            streamUrl = "http://provider.example/play.php?id=200",
            isCodecResourceExhausted = true,
            codecRetryAlreadyAttempted = false,
            nowMs = 31_000L,
        )
        val (c3, _) = cb.classifyPlaybackEndingOrError(
            streamUrl = "http://provider.example/play.php?id=200",
            isCodecResourceExhausted = true,
            codecRetryAlreadyAttempted = false,
            nowMs = 32_000L,
        )
        val (cAlreadyRetried, _) = cb.classifyPlaybackEndingOrError(
            streamUrl = "http://provider.example/play.php?id=201",
            isCodecResourceExhausted = true,
            codecRetryAlreadyAttempted = true,
            nowMs = 33_000L,
        )
        assertEquals(PlaybackEventDisposition.RELOAD_SAME_URL_ZERO_PENALTY, c1)
        assertEquals(PlaybackEventDisposition.RELOAD_SAME_URL_ZERO_PENALTY, c2)
        assertEquals(PlaybackEventDisposition.GIVE_UP_CHANNEL_UNAVAILABLE, c3)
        assertEquals(PlaybackEventDisposition.GIVE_UP_CHANNEL_UNAVAILABLE, cAlreadyRetried)
    }

    @Test
    fun multiViewBudgetGuardsOverflowUnknownSourcesAndBlankCanonicalKey() {
        val insaneSrc = PlaylistSourceEntity(
            id = "s_big",
            name = "Big",
            sourceType = SourceType.XTREAM.name,
            classificationMode = ClassificationMode.RAW_PROVIDER_SMART_FILTER.name,
            maxConnections = Int.MAX_VALUE,
            enabled = true,
        )
        val budget = MultiViewBudgetPolicy.computeBudget(listOf(insaneSrc), deviceDecoderCap = 4)
        assertEquals(5, budget.sourceConnectionSum)
        assertEquals(4, budget.maxConcurrentTiles)

        val chUnknownSrc = ChannelEntity(channelId = "u1", sourceId = "disabled_src", streamRef = "http://x/1", title = "A", canonicalKey = "")
        val chBlankCanon1 = ChannelEntity(channelId = "b1", sourceId = "s_big", streamRef = "http://x/2", title = "B", canonicalKey = "")
        val assigned = MultiViewBudgetPolicy.assignChannelsRespectingSourceLimits(
            requestedChannels = listOf(chUnknownSrc, chBlankCanon1),
            allEnabledChannels = listOf(chUnknownSrc, chBlankCanon1),
            sourcesById = mapOf("s_big" to insaneSrc),
            maxTiles = 2,
        )
        assertEquals(listOf("b1"), assigned.map { it.channelId })

        // pickAutoFillSportsChannels scans past maxTiles * 2 when early candidates share single-conn source
        val s1 = insaneSrc.copy(id = "s1", maxConnections = 1)
        val s2 = insaneSrc.copy(id = "s2", maxConnections = 1)
        val manyS1 = (1..6).map { i ->
            ChannelEntity(
                channelId = "s1_$i",
                sourceId = "s1",
                streamRef = "http://x/s1/$i",
                title = "ESPN $i",
                bucket = "Local TV",
                canonicalKey = "ONLY_S1_$i",
                visibility = "visible",
                fpsTier = 2,
                heightPx = 1080,
                channelNumber = i,
            )
        }
        val chS2 = ChannelEntity(
            channelId = "s2_late",
            sourceId = "s2",
            streamRef = "http://x/s2/1",
            title = "FOX",
            bucket = "US Sports",
            canonicalKey = "NET:FOX",
            visibility = "visible",
            fpsTier = 1,
            heightPx = 720,
            channelNumber = 100,
        )
        val autoPicked = MultiViewBudgetPolicy.pickAutoFillSportsChannels(
            channels = manyS1 + chS2,
            sourcesById = mapOf("s1" to s1, "s2" to s2),
            maxTiles = 2,
        )
        assertEquals(2, autoPicked.size)
        assertTrue(autoPicked.any { it.channelId == "s2_late" })
    }

    @Test
    fun stereoDownmixProcessorNormalizesQuadAndCarriesSplitPartialFrames() {
        val proc = IptvPlayerPool.StereoDownmixAudioProcessor()
        proc.configure(AudioProcessor.AudioFormat(48_000, 4, C.ENCODING_PCM_16BIT))
        proc.flush()

        // 1 quad frame = 8 bytes (FL, FR, RL, RR). Send 5 bytes first, then remaining 3 bytes.
        val fullFrame = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).apply {
            putShort(17_070) // FL
            putShort(0)      // FR
            putShort(10_000) // RL -> mixes into L
            putShort(17_070) // RR -> mixes into R (proving ch3/ch4 map to RL/RR, not Center/LFE)
            flip()
        }.array()

        val part1 = ByteBuffer.wrap(fullFrame, 0, 5).order(ByteOrder.LITTLE_ENDIAN)
        proc.queueInput(part1)
        assertFalse(proc.output.hasRemaining())

        val part2 = ByteBuffer.wrap(fullFrame, 5, 3).order(ByteOrder.LITTLE_ENDIAN)
        proc.queueInput(part2)
        val out = proc.output
        assertEquals(4, out.remaining())
        val outL = out.short.toInt()
        val outR = out.short.toInt()
        assertTrue(outL > 10_000 && outL < Short.MAX_VALUE)
        assertTrue(outR in 6_500..7_500)
    }

    @Test
    fun isPrivateLanAddressIdentifiesRfc1918Ipv6UlaAndCgnatButNotPublic() {
        assertTrue(StreamUrlResolver.isPrivateLanAddress(InetAddress.getByName("192.168.1.10")))
        assertTrue(StreamUrlResolver.isPrivateLanAddress(InetAddress.getByName("10.0.0.5")))
        assertTrue(StreamUrlResolver.isPrivateLanAddress(InetAddress.getByName("172.16.4.2")))
        assertTrue(StreamUrlResolver.isPrivateLanAddress(InetAddress.getByName("100.64.0.1")))
        assertTrue(StreamUrlResolver.isPrivateLanAddress(InetAddress.getByName("fd12:3456:789a::1")))
        assertTrue(StreamUrlResolver.isPrivateLanAddress(InetAddress.getByName("fc00::1")))
        assertTrue(StreamUrlResolver.isPrivateLanAddress(InetAddress.getByName("::ffff:192.168.1.5")))
        assertFalse(StreamUrlResolver.isPrivateLanAddress(InetAddress.getByName("8.8.8.8")))
        assertFalse(StreamUrlResolver.isPrivateLanAddress(InetAddress.getByName("1.1.1.1")))
        assertFalse(StreamUrlResolver.isPrivateLanAddress(InetAddress.getByName("2001:4860:4860::8888")))
    }

    @Test
    fun multiViewAssignmentReplacesSecondChannelWhenSourceLimitDropsToOne() {
        val srcA = PlaylistSourceEntity(
            id = "a",
            name = "Source A",
            sourceType = SourceType.XTREAM.name,
            classificationMode = ClassificationMode.RAW_PROVIDER_SMART_FILTER.name,
            maxConnections = 1,
            enabled = true,
        )
        val srcB = PlaylistSourceEntity(
            id = "b",
            name = "Source B",
            sourceType = SourceType.XTREAM.name,
            classificationMode = ClassificationMode.RAW_PROVIDER_SMART_FILTER.name,
            maxConnections = 1,
            enabled = true,
        )
        val a1 = ChannelEntity(channelId = "a1", sourceId = "a", streamRef = "http://a/1", title = "ESPN", bucket = "US Sports", canonicalKey = "NET:ESPN", visibility = "visible")
        val a2 = ChannelEntity(channelId = "a2", sourceId = "a", streamRef = "http://a/2", title = "FOX", bucket = "Local TV", canonicalKey = "NET:FOX", visibility = "visible")
        val b2 = ChannelEntity(channelId = "b2", sourceId = "b", streamRef = "http://b/2", title = "FOX Backup", bucket = "Local TV", canonicalKey = "NET:FOX", visibility = "visible")

        val reassigned = MultiViewBudgetPolicy.assignChannelsRespectingSourceLimits(
            requestedChannels = listOf(a1, a2),
            allEnabledChannels = listOf(a1, a2, b2),
            sourcesById = mapOf("a" to srcA, "b" to srcB),
            maxTiles = 2,
        )
        assertEquals(listOf("a1", "b2"), reassigned.map { it.channelId })
    }
}
