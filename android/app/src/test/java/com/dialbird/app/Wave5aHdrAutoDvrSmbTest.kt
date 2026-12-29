package com.dialbird.app

import androidx.media3.common.C
import androidx.media3.common.ColorInfo
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import com.dialbird.app.data.config.BackupPlaybackSettings
import com.dialbird.app.data.config.ConfigBackupCodec
import com.dialbird.app.data.config.InMemorySecretStore
import com.dialbird.app.data.config.SmbDvrConfig
import com.dialbird.app.data.db.AutoDvrRuleEntity
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.EpgProgramEntity
import com.dialbird.app.player.IptvPlayerPool
import com.dialbird.app.recording.AutoDvrRuleEvaluator
import com.dialbird.app.recording.AutoDvrRuleTypes
import com.dialbird.app.recording.Recording
import com.dialbird.app.recording.SmbRecordingStorage
import com.dialbird.app.sports.GameEventItem
import com.dialbird.app.sports.GameFeedOption
import com.dialbird.app.sports.TeamCompetitor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress

class Wave5aHdrAutoDvrSmbTest {

    // -------------------------------------------------------------------------
    // 1. HDR Format Detection
    // -------------------------------------------------------------------------

    @Test
    fun api28FireTvOmitsOnlyStaticMetadataFromHev1CodecInput() {
        val color = ColorInfo.Builder().setHdrStaticInfo(byteArrayOf(1, 2, 3))
            .setColorTransfer(C.COLOR_TRANSFER_ST2084).build()
        val format = Format.Builder().setSampleMimeType(MimeTypes.VIDEO_H265)
            .setCodecs("hev1.2.4.L150.B0").setColorInfo(color).build()
        val rewriter = com.dialbird.app.player.HdrBitstreamRewriters
        val adapted = rewriter.formatForCodec(format, "AFTKA", 28)
        assertNull(adapted.colorInfo?.hdrStaticInfo)
        assertEquals(C.COLOR_TRANSFER_ST2084, adapted.colorInfo?.colorTransfer)
        assertNotNull(format.colorInfo?.hdrStaticInfo)
        assertEquals(format, rewriter.formatForCodec(format, "other", 28))
        assertEquals(format, rewriter.formatForCodec(format, "AFTKA", 29))
    }

    @Test
    fun detectHdrFormatIdentifiesDolbyVisionHdr10PlusHdr10HlgAndSdr() {
        assertEquals("SDR", IptvPlayerPool.detectHdrFormat(null))

        val sdr = Format.Builder()
            .setSampleMimeType(MimeTypes.VIDEO_H264)
            .setCodecs("avc1.640028")
            .build()
        assertEquals("SDR", IptvPlayerPool.detectHdrFormat(sdr))

        val dvByMime = Format.Builder()
            .setSampleMimeType(MimeTypes.VIDEO_DOLBY_VISION)
            .setCodecs("dvh1.05.06")
            .build()
        assertEquals("Dolby Vision", IptvPlayerPool.detectHdrFormat(dvByMime))

        val dvByCodec = Format.Builder()
            .setSampleMimeType(MimeTypes.VIDEO_H265)
            .setCodecs("dvhe.08.06")
            .build()
        assertEquals("Dolby Vision", IptvPlayerPool.detectHdrFormat(dvByCodec))

        val hlg = Format.Builder()
            .setSampleMimeType(MimeTypes.VIDEO_H265)
            .setCodecs("hvc1.2.4.L150.B0")
            .setColorInfo(ColorInfo.Builder().setColorTransfer(C.COLOR_TRANSFER_HLG).build())
            .build()
        assertEquals("HLG", IptvPlayerPool.detectHdrFormat(hlg))

        val hdr10 = Format.Builder()
            .setSampleMimeType(MimeTypes.VIDEO_H265)
            .setCodecs("hvc1.2.4.L150.B0")
            .setColorInfo(ColorInfo.Builder().setColorTransfer(C.COLOR_TRANSFER_ST2084).build())
            .build()
        assertEquals("HDR10", IptvPlayerPool.detectHdrFormat(hdr10))

        val hdr10PlusByCodec = Format.Builder()
            .setSampleMimeType(MimeTypes.VIDEO_AV1)
            .setCodecs("av01.0.09M.10.0.110.09.16.09.0+2094-40")
            .setColorInfo(ColorInfo.Builder().setColorTransfer(C.COLOR_TRANSFER_ST2084).build())
            .build()
        assertEquals("HDR10+", IptvPlayerPool.detectHdrFormat(hdr10PlusByCodec))

        val smpte2094Payload = byteArrayOf(0x00, 0x01, 0xB5.toByte(), 0x00, 0x3C, 0x00, 0x01, 0x04, 0x00)
        val hdr10PlusByInitData = Format.Builder()
            .setSampleMimeType(MimeTypes.VIDEO_H265)
            .setCodecs("hev1.2.4.L153.B0")
            .setColorInfo(ColorInfo.Builder().setColorTransfer(C.COLOR_TRANSFER_ST2084).build())
            .setInitializationData(listOf(smpte2094Payload))
            .build()
        assertEquals("HDR10+", IptvPlayerPool.detectHdrFormat(hdr10PlusByInitData))
    }

    // -------------------------------------------------------------------------
    // 2. Auto-DVR Rule Evaluator
    // -------------------------------------------------------------------------

    @Test
    fun autoDvrEvaluatorMatchesTeamKeywordChannelShowRespectsParentDedupAndMaxCap() {
        val nowSec = 1_760_000_000L
        val espn = ChannelEntity(
            channelId = "ch_espn",
            sourceId = "s1",
            streamRef = "https://cdn.example/espn",
            tvgIdLower = "espn.us",
            title = "ESPN HD",
            bucket = "US Sports",
        )
        val lockedCh = ChannelEntity(
            channelId = "ch_locked",
            sourceId = "s1",
            streamRef = "https://cdn.example/locked",
            tvgIdLower = "locked.us",
            title = "Locked Net",
            bucket = "Restricted",
        )
        val news = ChannelEntity(
            channelId = "ch_news",
            sourceId = "s1",
            streamRef = "https://cdn.example/news",
            tvgIdLower = "news.us",
            title = "Local News",
            bucket = "News",
        )

        val rules = listOf(
            AutoDvrRuleEntity(
                id = "r_team",
                label = "Chicago Bulls",
                ruleType = AutoDvrRuleTypes.TEAM,
                matchQuery = "Bulls",
                prePaddingMinutes = 2,
                postPaddingMinutes = 30,
                enabled = true,
            ),
            AutoDvrRuleEntity(
                id = "r_kw",
                label = "Playoffs",
                ruleType = AutoDvrRuleTypes.KEYWORD,
                matchQuery = "playoff",
                prePaddingMinutes = 5,
                postPaddingMinutes = 45,
                enabled = true,
            ),
            AutoDvrRuleEntity(
                id = "r_show",
                label = "Evening News",
                ruleType = AutoDvrRuleTypes.CHANNEL_SHOW,
                matchQuery = "Evening News",
                channelId = "ch_news",
                prePaddingMinutes = 1,
                postPaddingMinutes = 10,
                enabled = true,
            ),
            AutoDvrRuleEntity(
                id = "r_disabled",
                label = "Disabled Rule",
                ruleType = AutoDvrRuleTypes.KEYWORD,
                matchQuery = "Bulls",
                enabled = false,
            ),
        )

        val programs = listOf(
            // Past program -> ignored
            EpgProgramEntity(sourceId = "s1", tvgIdLower = "espn.us", startEpochSec = nowSec - 7200, endEpochSec = nowSec + 30, title = "Bulls Live"),
            // Word-boundary false positive ("Redbulls") -> ignored by TEAM rule
            EpgProgramEntity(sourceId = "s1", tvgIdLower = "espn.us", startEpochSec = nowSec + 1000, endEpochSec = nowSec + 4600, title = "Redbulls Soccer"),
            // Valid TEAM match -> should schedule
            EpgProgramEntity(sourceId = "s1", tvgIdLower = "espn.us", startEpochSec = nowSec + 10_000, endEpochSec = nowSec + 20_800, title = "NBA: Bulls at Celtics"),
            // Duplicate within ±15 min of existing SCHEDULED recording -> skipped
            EpgProgramEntity(sourceId = "s1", tvgIdLower = "espn.us", startEpochSec = nowSec + 50_600, endEpochSec = nowSec + 60_000, title = "NBA: Bulls vs Heat"),
            // Locked channel matching keyword -> blocked by parental filter
            EpgProgramEntity(sourceId = "s1", tvgIdLower = "locked.us", startEpochSec = nowSec + 25_000, endEpochSec = nowSec + 28_600, title = "Playoff Special"),
            // CHANNEL_SHOW match on ch_news -> should schedule
            EpgProgramEntity(sourceId = "s1", tvgIdLower = "news.us", startEpochSec = nowSec + 30_000, endEpochSec = nowSec + 33_600, title = "Evening News at 6"),
            // Wrong channel for CHANNEL_SHOW -> ignored
            EpgProgramEntity(sourceId = "s1", tvgIdLower = "espn.us", startEpochSec = nowSec + 30_000, endEpochSec = nowSec + 33_600, title = "Evening News Replay"),
        )

        val existingRecordings = listOf(
            Recording(
                channelId = "ch_espn",
                sourceId = "s1",
                channelTitle = "ESPN HD",
                groupKey = "US Sports",
                feedKey = "",
                title = "Existing Bulls vs Heat",
                startMs = (nowSec + 50_000L) * 1000L, // 10 min before program start -> within ±15 min!
                endMs = (nowSec + 60_000L) * 1000L,
                status = Recording.SCHEDULED,
            ),
            // FAILED recording should NOT block scheduling
            Recording(
                channelId = "ch_news",
                sourceId = "s1",
                channelTitle = "Local News",
                groupKey = "News",
                feedKey = "",
                title = "Failed News",
                startMs = (nowSec + 30_000L) * 1000L,
                endMs = (nowSec + 33_600L) * 1000L,
                status = Recording.FAILED,
            ),
        )

        val matchedGames = listOf(
            GameEventItem(
                gameId = "g_bulls_knicks",
                league = "nba",
                title = "Chicago Bulls at New York Knicks",
                startTs = nowSec + 90_000L,
                homeTeam = TeamCompetitor(name = "New York Knicks"),
                awayTeam = TeamCompetitor(name = "Chicago Bulls"),
                feeds = listOf(GameFeedOption(channelId = "ch_espn", sourceId = "s1", title = "ESPN HD")),
            ),
        )

        val candidates = AutoDvrRuleEvaluator.planNewProgramsToSchedule(
            rules = rules,
            upcomingPrograms = programs,
            channels = listOf(espn, lockedCh, news),
            existingRecordings = existingRecordings,
            nowSec = nowSec,
            maxPerRule = 5,
            matchedGames = matchedGames,
            parentAllows = { it.channelId != "ch_locked" },
        ).candidates

        assertEquals(3, candidates.size)
        val titles = candidates.map { it.title }
        assertTrue(titles.contains("NBA: Bulls at Celtics"))
        assertTrue(titles.contains("Chicago Bulls at New York Knicks"))
        assertTrue(titles.contains("Evening News at 6"))
        assertFalse(titles.any { it.contains("Redbulls") })
        assertFalse(titles.any { it.contains("Playoff Special") })
        assertFalse(titles.any { it.contains("Bulls vs Heat") })
        assertEquals(30, candidates.first { it.rule.id == "r_team" }.postPaddingMinutes)
        assertEquals(10, candidates.first { it.rule.id == "r_show" }.postPaddingMinutes)

        // Enforce maxPerRule cap strictly when a rule matches more candidates than allowed
        val cappedCandidates = AutoDvrRuleEvaluator.planNewProgramsToSchedule(
            rules = rules,
            upcomingPrograms = programs,
            channels = listOf(espn, lockedCh, news),
            existingRecordings = existingRecordings,
            nowSec = nowSec,
            maxPerRule = 1,
            matchedGames = matchedGames,
            parentAllows = { it.channelId != "ch_locked" },
        ).candidates
        assertEquals(1, cappedCandidates.count { it.rule.id == "r_team" })
        assertEquals(1, cappedCandidates.count { it.rule.id == "r_show" })
    }

    // -------------------------------------------------------------------------
    // 3. SMB LAN Security Guard & Path Sanitization
    // -------------------------------------------------------------------------

    @Test
    fun smbLanGuardAllowsPrivateLanAndBlocksWanMetadataAndTraversal() {
        val noDns: (String) -> Array<InetAddress>? = { null }

        // Allowed LAN IPv4 / CGNAT / Link-local / IPv6 / .local / single-label
        assertTrue(SmbRecordingStorage.isAllowedLanSmbHost("192.168.1.50", noDns))
        assertTrue(SmbRecordingStorage.isAllowedLanSmbHost("10.0.0.12", noDns))
        assertTrue(SmbRecordingStorage.isAllowedLanSmbHost("172.16.4.8", noDns))
        assertTrue(SmbRecordingStorage.isAllowedLanSmbHost("172.31.255.10", noDns))
        assertTrue(SmbRecordingStorage.isAllowedLanSmbHost("100.64.1.25", noDns))
        assertTrue(SmbRecordingStorage.isAllowedLanSmbHost("169.254.10.20", noDns))
        assertTrue(SmbRecordingStorage.isAllowedLanSmbHost("fd12:3456:789a::1", noDns))
        assertTrue(SmbRecordingStorage.isAllowedLanSmbHost("fe80::1", noDns))
        assertTrue(SmbRecordingStorage.isAllowedLanSmbHost("[fe80::1]:445", noDns))
        assertTrue(SmbRecordingStorage.isAllowedLanSmbHost("::ffff:192.168.1.5", noDns))
        assertTrue(SmbRecordingStorage.isAllowedLanSmbHost("synology.local", noDns))
        assertTrue(SmbRecordingStorage.isAllowedLanSmbHost("truenas", noDns))

        // Blocked public WAN, loopback, cloud metadata, hex/decimal WAN bypasses, WAN DNS
        assertFalse(SmbRecordingStorage.isAllowedLanSmbHost("8.8.8.8", noDns))
        assertFalse(SmbRecordingStorage.isAllowedLanSmbHost("1.1.1.1", noDns))
        assertFalse(SmbRecordingStorage.isAllowedLanSmbHost("172.32.0.1", noDns))
        assertFalse(SmbRecordingStorage.isAllowedLanSmbHost("127.0.0.1", noDns))
        assertFalse(SmbRecordingStorage.isAllowedLanSmbHost("::1", noDns))
        assertFalse(SmbRecordingStorage.isAllowedLanSmbHost("localhost", noDns))
        assertFalse(SmbRecordingStorage.isAllowedLanSmbHost("169.254.169.254", noDns))
        assertFalse(SmbRecordingStorage.isAllowedLanSmbHost("100.100.100.200", noDns))
        assertFalse(SmbRecordingStorage.isAllowedLanSmbHost("fd00:ec2::254", noDns))
        assertFalse(SmbRecordingStorage.isAllowedLanSmbHost("0x08080808", noDns))
        assertFalse(SmbRecordingStorage.isAllowedLanSmbHost("134744072", noDns))
        assertFalse(SmbRecordingStorage.isAllowedLanSmbHost("2001:4860:4860::8888", noDns))
        assertFalse(SmbRecordingStorage.isAllowedLanSmbHost("nas.public-example.com", noDns))
        assertFalse(
            SmbRecordingStorage.isAllowedLanSmbHost("synology.local") {
                arrayOf(InetAddress.getByName("8.8.8.8"))
            }
        )
        assertTrue(
            SmbRecordingStorage.isAllowedLanSmbHost("nas.home.example.com") {
                arrayOf(InetAddress.getByName("192.168.1.90"))
            }
        )

        // Share & subdir traversal guards
        assertEquals("Recordings", SmbRecordingStorage.sanitizeShareName(" /Recordings/ "))
        assertNull(SmbRecordingStorage.sanitizeShareName("../etc"))
        assertNull(SmbRecordingStorage.sanitizeShareName("share/nested"))
        assertEquals("Dialbird\\Sports", SmbRecordingStorage.sanitizeSubdir("/Dialbird/Sports/"))
        assertNull(SmbRecordingStorage.sanitizeSubdir("Dialbird/../../secret"))
        assertNull(SmbRecordingStorage.sanitizeRelativeFilePath("..\\evil.ts"))
        assertEquals("Dialbird\\game.ts", SmbRecordingStorage.sanitizeRelativeFilePath("Dialbird/game.ts"))
    }

    // -------------------------------------------------------------------------
    // 4. ConfigBackupCodec v4 Auto-DVR + SMB Sanitization
    // -------------------------------------------------------------------------

    @Test
    fun configBackupCodecV4RoundTripsAutoDvrAndStripsSmbCredentialsWhenSanitized() {
        val rules = listOf(
            AutoDvrRuleEntity(
                id = "rule_1",
                label = "Chiefs",
                ruleType = AutoDvrRuleTypes.TEAM,
                matchQuery = "Kansas City Chiefs",
                prePaddingMinutes = 2,
                postPaddingMinutes = 45,
                enabled = true,
                createdAtEpochMs = 1_760_000_000_000L,
            ),
        )
        val smbCfg = SmbDvrConfig(
            enabled = true,
            host = "192.168.1.50",
            share = "DVR",
            subdir = "Dialbird",
            username = "nasuser",
            password = "SuperSecretNasPassword!",
            domain = "WORKGROUP",
        )

        val sanitized = ConfigBackupCodec.exportJson(
            sources = emptyList(),
            secretProvider = InMemorySecretStore(),
            favoriteIds = emptyList(),
            groupPrefs = emptyList(),
            myTeams = emptyList(),
            settings = BackupPlaybackSettings(),
            includeCredentials = false,
            autoDvrRules = rules,
            smbDvrConfig = smbCfg,
        )
        assertFalse(sanitized.contains("SuperSecretNasPassword!"))
        assertFalse(sanitized.contains("nasuser"))
        assertFalse(ConfigBackupCodec.containsSensitiveSecrets(sanitized))
        val decodedSan = ConfigBackupCodec.decodeJson(sanitized)
        assertEquals(1, decodedSan.autoDvrRules.size)
        assertEquals("Kansas City Chiefs", decodedSan.autoDvrRules[0].matchQuery)
        assertTrue(decodedSan.settings.smbEnabled)
        assertEquals("192.168.1.50", decodedSan.settings.smbHost)
        assertEquals("DVR", decodedSan.settings.smbShare)
        assertEquals("Dialbird", decodedSan.settings.smbSubdir)
        assertEquals("", decodedSan.settings.smbUsername)
        assertEquals("", decodedSan.settings.smbPassword)

        val full = ConfigBackupCodec.exportJson(
            sources = emptyList(),
            secretProvider = InMemorySecretStore(),
            favoriteIds = emptyList(),
            groupPrefs = emptyList(),
            myTeams = emptyList(),
            settings = BackupPlaybackSettings(),
            includeCredentials = true,
            autoDvrRules = rules,
            smbDvrConfig = smbCfg,
        )
        assertTrue(ConfigBackupCodec.containsSensitiveSecrets(full))
        val decodedFull = ConfigBackupCodec.decodeJson(full)
        assertEquals("nasuser", decodedFull.settings.smbUsername)
        assertEquals("SuperSecretNasPassword!", decodedFull.settings.smbPassword)
        assertNotNull(decodedFull.autoDvrRules.firstOrNull { it.id == "rule_1" })

        // Verify sensitiveFieldRegex detects raw smbPassword/smbUsername even on non-standard JSON
        assertTrue(ConfigBackupCodec.containsSensitiveSecrets("""{"smbPassword": "leak123"}"""))
        assertTrue(ConfigBackupCodec.containsSensitiveSecrets("""{"smbUsername": "admin"}"""))
    }
}
