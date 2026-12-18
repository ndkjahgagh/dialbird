package com.dialbird.app

import com.dialbird.app.data.config.BackupPlaybackSettings
import com.dialbird.app.data.config.ConfigBackupCodec
import com.dialbird.app.data.config.InMemorySecretStore
import com.dialbird.app.data.config.ParentRules
import com.dialbird.app.data.config.ParentalGate
import com.dialbird.app.data.config.SourceExpiryPolicy
import com.dialbird.app.data.config.SourceSecrets
import com.dialbird.app.data.config.StartupCatalogCache
import com.dialbird.app.data.config.StreamFieldCipher
import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.config.UrlRedactionContext
import com.dialbird.app.data.db.AutoDvrRuleEntity
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.ChannelPrefEntity
import com.dialbird.app.data.db.EpgProgramEntity
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.db.SourceType
import com.dialbird.app.data.db.StoredStreamIdentity
import com.dialbird.app.data.ingest.IptvHttpClient
import com.dialbird.app.data.ingest.M3uChannelStorage
import com.dialbird.app.data.ingest.M3uStreamParser
import com.dialbird.app.data.mapping.SmartChannelMapper
import com.dialbird.app.player.ViewerTransport
import com.dialbird.app.recording.AutoDvrRuleEvaluator
import com.dialbird.app.recording.Recording
import com.dialbird.app.sports.FeedHealthStore
import com.dialbird.app.sports.GameEventItem
import com.dialbird.app.sports.GuideSummaryCache
import kotlinx.datetime.toKotlinTimeZone
import com.dialbird.app.sports.MyTeamCard
import com.dialbird.app.sports.MyTeamsSchedulePolicy
import com.dialbird.app.sports.TeamCompetitor
import com.dialbird.app.ui.PlayQualityPolicies
import com.dialbird.app.ui.settings.redactFeedbackText
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Dns
import okhttp3.Request
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayInputStream
import java.net.InetAddress
import java.net.UnknownHostException
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.TimeZone
import java.util.concurrent.atomic.AtomicInteger

class GoogleMaxAuditRegressionTest {

    @After
    fun tearDown() {
        ViewerTransport.resetForTests()
        StreamUrlResolver.resetConfiguredSecretsForTest()
    }

    @Test
    fun safeRedirectInterceptor_failsClosedWhenInitialDnsLookupFails() {
        val lookups = AtomicInteger(0)
        val alternatingDns = object : Dns {
            override fun lookup(hostname: String): List<InetAddress> {
                return when (hostname) {
                    "rebind.example.com" -> {
                        if (lookups.getAndIncrement() == 0) {
                            throw UnknownHostException("Transient SERVFAIL")
                        }
                        listOf(InetAddress.getByName("93.184.216.34"))
                    }
                    else -> listOf(InetAddress.getByName(hostname))
                }
            }
        }
        val client = IptvHttpClient.createGuardedClient(
            upstreamDns = alternatingDns,
            defaultAllowPrivateLan = true,
        )
        try {
            client.newCall(Request.Builder().url("http://rebind.example.com/stream.m3u8").build()).execute().close()
            fail("Expected UnknownHostException on failed initial DNS lookup")
        } catch (_: UnknownHostException) {
            // Expected fail-closed behavior; must not proceed to query #2.
            assertEquals(1, lookups.get())
        }
    }

    @Test
    fun streamUrlResolver_blocksNat64_6to4_Teredo_andClassEBroadcast() {
        val nat64Metadata = InetAddress.getByName("64:ff9b::a9fe:a9fe")
        val nat64Lan = InetAddress.getByName("64:ff9b::c0a8:0101")
        val localNat64 = InetAddress.getByName("64:ff9b:1::1234")
        val sixToFourLan = InetAddress.getByName("2002:c0a8:0101::1")
        val teredoAddr = InetAddress.getByName("2001:0000:4136:e378:8000:63bf:3fff:fdd2")
        val classEBroadcast = InetAddress.getByName("255.255.255.255")

        assertTrue(StreamUrlResolver.isBlockedSpecialAddress(nat64Metadata))
        assertTrue(StreamUrlResolver.isPrivateLanAddress(nat64Lan))
        assertTrue(StreamUrlResolver.isPrivateLanAddress(localNat64))
        assertTrue(StreamUrlResolver.isPrivateLanAddress(sixToFourLan))
        assertTrue(StreamUrlResolver.isBlockedSpecialAddress(teredoAddr) || StreamUrlResolver.isEmbeddedIpv4Address(teredoAddr))
        assertTrue(StreamUrlResolver.isBlockedSpecialAddress(classEBroadcast))
        assertFalse(StreamUrlResolver.isSafeHttpUrl("http://255.255.255.255/stream.ts"))
        assertFalse(StreamUrlResolver.isPublicNonLanHttpUrl("http://[64:ff9b::c0a8:0101]/admin"))
        assertFalse(StreamUrlResolver.isPublicNonLanHttpUrl("http://[2002:c0a8:0101::1]/admin"))
    }

    @Test
    fun streamUrlResolver_hdHomeRunIsPrivateLan_andPublicM3uDropsLanUrls() {
        assertTrue(StreamUrlResolver.isSourceConfiguredOnPrivateLan(SourceSecrets(hdhomerunHost = "192.168.1.50")))
        assertFalse(StreamUrlResolver.isSourceConfiguredOnPrivateLan(SourceSecrets(playlistUrl = "https://provider.example/list.m3u")))

        val m3u = """
            #EXTM3U x-tvg-url="http://192.168.1.1/epg.xml,https://epg.example.com/guide.xml"
            #EXTINF:-1 tvg-id="lan" group-title="US News",Router Admin
            http://192.168.1.1/admin/reboot
            #EXTINF:-1 tvg-id="pub" group-title="US News" catchup="default" catchup-source="http://192.168.1.1/catchup",Public News
            https://cdn.example.com/live/news.m3u8
        """.trimIndent()
        val parsed = M3uStreamParser.parse(
            rawStream = ByteArrayInputStream(m3u.toByteArray()),
            redactionCtx = UrlRedactionContext("src_pub"),
            allowPrivateLan = false,
        )
        assertEquals(listOf("https://epg.example.com/guide.xml"), parsed.discoveredEpgUrls)
        assertEquals(1, parsed.candidates.size)
        assertEquals("Public News", parsed.candidates.single().title)
        assertEquals("", parsed.candidates.single().catchupSource)
    }

    @Test
    fun streamUrlResolver_backupDnsCatchupPreservesPlaceholders_andParsesReverseProxyXtream() {
        val secrets = SourceSecrets(
            xtreamBaseUrl = "https://primary.example.com/proxy",
            xtreamBackupBaseUrl = "https://backup.example.com/proxy",
            xtreamUsername = "alice",
            xtreamPassword = "secretPass99",
        )
        val source = PlaylistSourceEntity(
            id = "src_1",
            name = "Test",
            sourceType = SourceType.M3U_PLAYLIST.name,
            classificationMode = "RAW_PROVIDER_SMART_FILTER",
        )
        val ch = ChannelEntity(
            channelId = "ch_1",
            sourceId = "src_1",
            title = "News",
            streamRef = "https://primary.example.com/proxy/live/{XU}/{XP}/12345.ts",
            hasCatchup = true,
            catchupType = "default",
            catchupDays = 7,
            catchupSource = "https://primary.example.com/proxy/timeshift/{XU}/{XP}/60/\${start}/12345.ts",
        )
        val prog = EpgProgramEntity(
            sourceId = "src_1",
            tvgIdLower = "news",
            startEpochSec = 1_700_000_000L,
            endEpochSec = 1_700_003_600L,
            title = "Evening News",
        )
        val resolved = StreamUrlResolver.resolveCatchupPlayback(
            channel = ch,
            program = prog,
            source = source,
            secrets = secrets,
            nowEpochSec = 1_700_010_000L,
            useBackupDns = true,
        )
        assertNotNull(resolved)
        assertTrue(resolved!!.url.startsWith("https://backup.example.com/"))
        assertTrue(resolved.url.contains("/alice/secretPass99/"))
        assertFalse(resolved.url.contains("%7BXU%7D"))

        // Reverse-proxied Xtream XC catchup
        val xcCh = ch.copy(
            catchupType = "xc",
            catchupSource = "",
            streamRef = "https://primary.example.com/proxy/live/alice/secretPass99/12345.ts",
        )
        val xcResolved = StreamUrlResolver.resolveCatchupPlayback(
            channel = xcCh,
            program = prog,
            source = source,
            secrets = secrets,
            nowEpochSec = 1_700_010_000L,
            useBackupDns = false,
        )
        assertNotNull(xcResolved)
        assertTrue(xcResolved!!.url.startsWith("https://primary.example.com/proxy/timeshift/alice/secretPass99/"))
        assertTrue(xcResolved.url.endsWith("/12345.ts"))

        // Encoded placeholders blocked
        assertFalse(StreamUrlResolver.isSafePlaybackOrProviderTransport("http://cdn.example.com/%7BXU%7D/%7BXP%7D/1.ts"))

        // 3-segment HTTPS URL secrets extracted into both active and httpsOnly sets
        StreamUrlResolver.updateActiveConfiguredSecrets(
            listOf(SourceSecrets(playlistUrl = "https://panel.example.com/aliceUser/secretPass99/101.ts"))
        )
        assertTrue("aliceUser" in StreamUrlResolver.httpsOnlyConfiguredSecrets())
        assertTrue("secretPass99" in StreamUrlResolver.httpsOnlyConfiguredSecrets())
        assertTrue("secretPass99" in StreamUrlResolver.activeConfiguredSecrets())
    }

    @Test
    fun m3uChannelStorage_survivesStreamStorageKeyRotation() {
        val oldKey = StreamFieldCipher.newKey()
        val newKey = StreamFieldCipher.newKey()
        val sealedWithOld = StreamFieldCipher(oldKey).seal("https://cdn.example.com/live/101.ts")
        val prior = listOf(
            StoredStreamIdentity("ch_old", sealedWithOld, "news.us", "News HD", "US News"),
        )
        val storage = M3uChannelStorage(prior, SourceSecrets(streamStorageKey = newKey))
        val prepared = storage.prepare(
            ChannelEntity(
                channelId = "ch_new",
                sourceId = "src_1",
                title = "News HD",
                tvgId = "news.us",
                rawGroup = "US News",
                streamRef = "https://cdn.example.com/live/101.ts",
            )
        )
        assertEquals("ch_old", prepared.channelId)
        assertEquals("https://cdn.example.com/live/101.ts", StreamFieldCipher.open(prepared.streamRef, SourceSecrets(streamStorageKey = newKey)))
    }

    @Test
    fun backupDecode_rejectsPlaintextCredentialsWhenDisallowed() {
        val plaintextWithCreds = ConfigBackupCodec.exportJson(
            sources = emptyList(),
            secretProvider = InMemorySecretStore(),
            favoriteIds = emptyList(),
            groupPrefs = emptyList(),
            channelPrefs = emptyList(),
            myTeams = emptyList(),
            settings = BackupPlaybackSettings(),
            includeCredentials = true,
        )
        try {
            ConfigBackupCodec.decodeJson(plaintextWithCreds, passphrase = null, allowPlaintextCredentials = false)
            fail("Expected plaintext credentialed backup to be rejected")
        } catch (_: IllegalArgumentException) {
            // Expected
        }
    }

    @Test
    fun guideSummaryAndStartupCache_preserveDisplayOffsetSeconds() {
        val src = PlaylistSourceEntity(
            id = "src_1",
            name = "S1",
            sourceType = SourceType.M3U_PLAYLIST.name,
            classificationMode = "RAW_PROVIDER_SMART_FILTER",
            epgOffsetMinutes = 120,
        )
        val ch = ChannelEntity(channelId = "ch_1", sourceId = "src_1", title = "News", tvgIdLower = "news.us", streamRef = "https://cdn.example.com/1.ts")
        val rawProg = EpgProgramEntity(
            sourceId = "src_1",
            tvgIdLower = "news.us",
            startEpochSec = 1_700_000_000L,
            endEpochSec = 1_700_003_600L,
            title = "Live Show",
            normBlob = "live show news",
        )
        val summary = GuideSummaryCache.buildSummaryMap(
            channels = listOf(ch),
            programs = listOf(rawProg),
            channelPrefs = emptyMap(),
            sourcesById = mapOf("src_1" to src),
            nowEpochSec = 1_700_007_500L,
        )
        val shifted = summary["ch_1"]!!.single()
        assertEquals(1_700_007_200L, shifted.startEpochSec)
        assertEquals(1_700_000_000L, shifted.providerStartEpochSec())

        val snap = StartupCatalogCache.buildSnapshot(
            sources = listOf(src),
            visibleChannels = listOf(ch),
            buckets = listOf("US News"),
            favoriteOrderIds = emptyList(),
            recentChannelIds = emptyList(),
            epgByChannelId = summary,
            nowEpochSec = 1_700_007_500L,
        )
        val roundTrip = StartupCatalogCache.toEpgSummaryMap(
            StartupCatalogCache.decode(StartupCatalogCache.encode(snap))!!,
            nowEpochSec = 1_700_007_500L,
        )["ch_1"]!!.single()
        assertEquals(1_700_007_200L, roundTrip.startEpochSec)
        assertEquals(1_700_000_000L, roundTrip.providerStartEpochSec())
    }

    @Test
    fun autoDvrEvaluator_trimsSubMinuteClampDriftAndBoundaryOverlapCleanly() {
        val ch = ChannelEntity(channelId = "ch_1", sourceId = "src_1", title = "Sports", tvgIdLower = "espn", streamRef = "https://cdn.example.com/1.ts")
        val rule = AutoDvrRuleEntity(id = "r1", label = "All", ruleType = "KEYWORD", matchQuery = "Game")
        // Program B [3600s, 7200s] clamped at 3390s with prePad=5 -> actualPre=3 min -> rawStart = 3570s (30s drift before 3600s)
        val existingB = Recording(
            id = "rec_b",
            channelId = "ch_1",
            sourceId = "src_1",
            channelTitle = "Sports",
            groupKey = "US Sports",
            feedKey = "lin:SPORTS",
            title = "Game B",
            startMs = 3_390_000L,
            endMs = 7_200_000L,
            prePaddingMinutes = 3,
            postPaddingMinutes = 0,
            status = Recording.SCHEDULED,
        )
        val progA = EpgProgramEntity(
            sourceId = "src_1",
            tvgIdLower = "espn",
            startEpochSec = 0L,
            endEpochSec = 3_600L,
            title = "Game A",
        )
        val plan = AutoDvrRuleEvaluator.planNewProgramsToSchedule(
            rules = listOf(rule),
            upcomingPrograms = listOf(progA),
            channels = listOf(ch),
            existingRecordings = listOf(existingB),
            nowSec = 3_390L,
        )
        assertEquals(1, plan.candidates.size)
        val candA = plan.candidates.single()
        assertEquals("Game A", candA.title)
        assertEquals(3_570L, candA.endEpochSec)
        assertEquals(0, candA.postPaddingMinutes)
        assertEquals(1, plan.trims.size)
        val trimB = plan.trims.single()
        assertEquals("rec_b", trimB.recordingId)
        assertEquals(3_570_000L, trimB.startMs)
        assertEquals(0, trimB.prePaddingMinutes)
        // Prove zero overlap under RecordingScheduler.addInternal invariant (aEnd <= bStart)
        assertTrue(candA.endEpochSec * 1000L + candA.postPaddingMinutes * 60_000L <= trimB.startMs)

        // Also verify two newly planned back-to-back programs with 30s EPG boundary overlap
        val prog1 = EpgProgramEntity(sourceId = "src_1", tvgIdLower = "espn", startEpochSec = 10_000L, endEpochSec = 13_600L, title = "Game 1")
        val prog2 = EpgProgramEntity(sourceId = "src_1", tvgIdLower = "espn", startEpochSec = 13_570L, endEpochSec = 17_200L, title = "Game 2")
        val overlapPlan = AutoDvrRuleEvaluator.planNewProgramsToSchedule(
            rules = listOf(rule),
            upcomingPrograms = listOf(prog1, prog2),
            channels = listOf(ch),
            existingRecordings = emptyList(),
            nowSec = 0L,
        )
        assertEquals(2, overlapPlan.candidates.size)
        val first = overlapPlan.candidates[0]
        val second = overlapPlan.candidates[1]
        assertEquals(0, first.postPaddingMinutes)
        assertEquals(0, second.prePaddingMinutes)
        assertTrue(first.endEpochSec * 1000L <= second.startEpochSec * 1000L)
    }

    @Test
    fun sportsSchedule_retainsLateNightDelayedGameAfterMidnight() {
        val tz = TimeZone.getTimeZone("America/New_York")
        // 2026-11-28T01:00:00-05:00
        val nowSec = java.time.ZonedDateTime.of(2026, 11, 28, 1, 0, 0, 0, tz.toZoneId()).toEpochSecond()
        // 2026-11-27T23:00:00-05:00 (2 hours earlier, pre-tipoff/delayed)
        val gameStartSec = nowSec - 7_200L
        val game = GameEventItem(
            gameId = "g_late",
            league = "nba",
            leagueLabel = "NBA",
            title = "Lakers at Nuggets",
            startTs = gameStartSec,
            isLive = false,
            isCompleted = false,
            homeTeam = TeamCompetitor("1", "Nuggets", "DEN", "DEN", "DEN", "DEN"),
            awayTeam = TeamCompetitor("2", "Lakers", "LAL", "LAL", "LAL", "LAL"),
        )
        val team = MyTeamCard(
            key = "nba:lal",
            displayName = "Lakers",
            shortName = "LAL",
            badgeCode = "LAL",
            primaryColor = "#552583",
            accentColor = "#FDB927",
            nextGame = game,
        )
        val schedule = MyTeamsSchedulePolicy.buildSchedule(
            teams = listOf(team),
            nowEpochSec = nowSec,
            timeZoneId = tz.id,
        )
        assertEquals(1, schedule.gamesToday.size)
        assertEquals("g_late", schedule.gamesToday.single().game.gameId)
    }

    @Test
    fun smartChannelMapper_stripsFormatCharsAndBuildsNonLatinCanonicalKey() {
        assertEquals("US| ESPN HD", SmartChannelMapper.normalizeProviderText("\u200EUS| ESPN HD\u200F"))
        assertEquals("ADULT", SmartChannelMapper.sanitizeMetadataField("AD\u200BULT"))
        val (arabicKey1, _) = SmartChannelMapper.canonicalChannelIdentity(
            channelId = "ch_a",
            title = "قناة الأخبار",
            rawGroup = "News",
            bucket = "Live TV",
            visibility = "visible",
            callSign = "",
            network = "",
        )
        val (arabicKey2, _) = SmartChannelMapper.canonicalChannelIdentity(
            channelId = "ch_b",
            title = "قناة الأخبار",
            rawGroup = "News",
            bucket = "Live TV",
            visibility = "visible",
            callSign = "",
            network = "",
        )
        assertTrue(arabicKey1.startsWith("lin:"))
        assertEquals(arabicKey1, arabicKey2)
    }

    @Test
    fun parentalGate_blocksSharedNasRecordingMatchingLockedLocalChannel() {
        val localCh = ChannelEntity(
            channelId = "local_ch_1",
            sourceId = "src_1",
            title = "Premium Cinema",
            bucket = "US Movies",
            canonicalKey = "lin:PREMIUM CINEMA",
            streamRef = "https://cdn.example.com/1.ts",
        )
        val prefs = mapOf("local_ch_1" to ChannelPrefEntity(channelId = "local_ch_1", customGroup = "Locked Group"))
        val rules = ParentRules(enabled = true, unlocked = false, groups = setOf("Locked Group"))
        val sharedRec = Recording(
            id = "nas_1",
            channelId = "nas_shared:uuid1",
            sourceId = Recording.NAS_SHARED_SOURCE_ID,
            channelTitle = "Premium Cinema",
            groupKey = "VIP | Cinema",
            feedKey = "lin:PREMIUM CINEMA",
            title = "Movie",
            startMs = 1L,
            endMs = 2L,
        )
        assertFalse(
            ParentalGate.allowsRecording(
                recording = sharedRec,
                channelsById = mapOf(localCh.channelId to localCh),
                rules = rules,
                channelPrefs = prefs,
            )
        )
        val progress = com.dialbird.app.data.db.PlaybackProgressEntity(
            itemKey = "recording:${sharedRec.id}",
            itemType = "recording",
            itemId = sharedRec.id,
            title = sharedRec.title,
            channelId = sharedRec.channelId,
            positionMs = 30_000L,
            durationMs = 3_600_000L,
            updatedAtEpochMs = 1_700_000_000_000L,
        )
        val cw = ParentalGate.filterContinueWatching(
            items = listOf(progress),
            rules = rules,
            recordings = listOf(sharedRec),
            allEnabledChannels = listOf(localCh),
            channelPrefs = prefs,
            channelsByIdOverride = mapOf(localCh.channelId to localCh),
            channelsByFeedKey = mapOf(localCh.canonicalKey to listOf(localCh)),
            channelsByNormTitle = mapOf(ParentalGate.normalizeTitleForMatch(localCh.title) to listOf(localCh)),
        )
        assertTrue("Expected locked shared NAS recording to be stripped from Continue Watching", cw.isEmpty())
    }

    @Test
    fun sourceExpiryBounds_playQualityNonFinite_feedbackRedaction_andFeedHealth() {
        assertEquals("2000-01-01", SourceExpiryPolicy.formatEpochSecToIsoDate(946_634_400L, ZoneId.of("Pacific/Kiritimati").toKotlinTimeZone()))
        assertEquals("2100-12-31", SourceExpiryPolicy.formatEpochSecToIsoDate(4_134_023_999L, ZoneOffset.ofHours(-12).toKotlinTimeZone()))
        assertEquals("", SourceExpiryPolicy.formatEpochSecToIsoDate(4_134_067_200L, ZoneOffset.UTC.toKotlinTimeZone()))

        assertEquals(0f, PlayQualityPolicies.tvOverscanHorizontalDp(Float.NaN, false), 0f)
        assertEquals(0f, PlayQualityPolicies.tvOverscanVerticalDp(Float.POSITIVE_INFINITY, false), 0f)

        StreamUrlResolver.updateActiveConfiguredSecrets(
            listOf(SourceSecrets(xtreamBaseUrl = "https://panel.example.com", xtreamUsername = "myuser99", xtreamPassword = "MySecretPass!"))
        )
        val redacted = redactFeedbackText("Login myuser99 / MySecretPass! on [fd00::1234]:8080 or \\\\nas.local\\dvr failed")
        assertFalse("myuser99" in redacted)
        assertFalse("MySecretPass!" in redacted)
        assertFalse("fd00::1234" in redacted)
        assertFalse("nas.local" in redacted)

        val store = FeedHealthStore()
        store.recordFailure("ch1", titleSnapshot = "ESPN", hardDead = true, nowMs = 1000L)
        assertTrue("ch1" in store.unhealthyChannelIds(nowMs = 1500L))
        store.reconcileCatalogTitles(mapOf("ch1" to ChannelEntity(channelId = "ch1", sourceId = "s1", title = "ESPN 2", streamRef = "https://cdn.example.com/1.ts")))
        assertTrue(store.unhealthyChannelIds(nowMs = 1500L).isEmpty())
    }

    @Test
    fun viewerTransport_scopedCaptureClosedDoesNotDelayUnrelatedAccount() = runBlocking {
        ViewerTransport.resetForTests()
        try {
            ViewerTransport.captureClosed("account_A_scoped_test")
            val handedOffUnrelated = withTimeoutOrNull(1_000L) {
                ViewerTransport.awaitHandoff("account_B_scoped_test")
            }
            assertEquals(true, handedOffUnrelated)
            // Matching account MUST still wait for its settle window immediately after close.
            val handedOffMatchingTooSoon = withTimeoutOrNull(100L) {
                ViewerTransport.awaitHandoff("account_A_scoped_test")
            }
            assertEquals(null, handedOffMatchingTooSoon)
        } finally {
            ViewerTransport.resetForTests()
        }
    }
}
