package com.dialbird.app

import com.dialbird.app.data.config.BackupPlaybackSettings
import com.dialbird.app.data.config.CommercialSkipMode
import com.dialbird.app.data.config.CommercialSkipPolicy
import com.dialbird.app.data.config.ConfigBackupCodec
import com.dialbird.app.data.config.InMemorySecretStore
import com.dialbird.app.data.config.LanTvCloneClient
import com.dialbird.app.data.config.LiveTimeshiftPolicy
import com.dialbird.app.data.config.SourceSecrets
import com.dialbird.app.data.db.ChannelPrefEntity
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.db.SourceType
import com.dialbird.app.data.ingest.HdHomeRunClient
import com.dialbird.app.data.ingest.HdHomeRunDiscoverInfo
import com.dialbird.app.data.ingest.HdHomeRunLineupEntry
import com.dialbird.app.data.ingest.SourceGroupFilter
import com.dialbird.app.recording.AdBreakMarker
import com.dialbird.app.recording.CommercialSkipMarkers
import com.dialbird.app.recording.Recording
import com.dialbird.app.recording.Scte35TsScanner
import com.dialbird.app.recording.SharedNasDvrIndex
import com.dialbird.app.recording.SharedNasRecordingEntry
import com.dialbird.app.recording.SmbSharedDvrIndex
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.UUID

class Dialbird250FeaturesTest {

    @Test
    fun sourceGroupFilter_roundTripAndCaseInsensitiveMatch() {
        assertTrue(SourceGroupFilter.shouldInclude("US Sports", emptySet()))
        val encoded = SourceGroupFilter.encodeAllowedGroups(listOf(" US Sports ", "us sports", "Local News", ""))
        assertNotNull(encoded)
        val keys = SourceGroupFilter.parseAllowedKeys(encoded)
        assertEquals(setOf("us sports", "local news"), keys)
        assertTrue(SourceGroupFilter.shouldInclude("US SPORTS", keys))
        assertTrue(SourceGroupFilter.shouldInclude("local news", keys))
        assertFalse(SourceGroupFilter.shouldInclude("Movies 4K", keys))
        assertNull(SourceGroupFilter.encodeAllowedGroups(emptyList()))
    }

    @Test
    fun hdHomeRunClient_lanGuardAndDrmFiltering() {
        val client = HdHomeRunClient()
        assertTrue(client.isValidLanHost("192.168.1.42"))
        assertTrue(client.isValidLanHost("http://10.0.0.15/"))
        assertTrue(client.isValidLanHost("hdhomerun.local"))
        assertFalse(client.isValidLanHost("8.8.8.8"))
        assertFalse(client.isValidLanHost("169.254.169.254"))
        assertFalse(client.isValidLanHost("example.com"))

        val packet = HdHomeRunClient.buildDiscoveryRequestPacket()
        assertEquals(20, packet.size)
        assertEquals(0x00, packet[0].toInt() and 0xFF)
        assertEquals(0x02, packet[1].toInt() and 0xFF)
        val replyHeader = byteArrayOf(0x00, 0x03, 0x00, 0x00)
        val crc = java.util.zip.CRC32().apply { update(replyHeader) }.value
        val validReply = byteArrayOf(
            replyHeader[0],
            replyHeader[1],
            replyHeader[2],
            replyHeader[3],
            (crc and 0xFFL).toByte(),
            ((crc ushr 8) and 0xFFL).toByte(),
            ((crc ushr 16) and 0xFFL).toByte(),
            ((crc ushr 24) and 0xFFL).toByte(),
        )
        assertTrue(HdHomeRunClient.isDiscoveryReplyPacket(validReply, validReply.size))
        // P1-46: zero-CRC stub and wrong packet type are both rejected
        assertFalse(HdHomeRunClient.isDiscoveryReplyPacket(byteArrayOf(0x00, 0x03, 0, 0, 0, 0, 0, 0), 8))
        assertFalse(HdHomeRunClient.isDiscoveryReplyPacket(byteArrayOf(0x00, 0x02, 0, 0, 0, 0, 0, 0), 8))

        val info = HdHomeRunDiscoverInfo(friendlyName = "HDHomeRun FLEX 4K", tunerCount = 4)
        val mapped = client.mapLineupEntries(
            host = "192.168.1.42",
            info = info,
            entries = listOf(
                HdHomeRunLineupEntry(guideNumber = "2.1", guideName = "WBBM CBS", url = "http://192.168.1.42:5004/auto/v2.1", hd = 1, drm = 0),
                HdHomeRunLineupEntry(guideNumber = "5.1", guideName = "WMAQ NBC", url = "http://192.168.1.42:5004/auto/v5.1", hd = 1, drm = 1),
                HdHomeRunLineupEntry(guideNumber = "7.1", guideName = "EVIL WAN", url = "http://8.8.8.8/auto/v7.1", hd = 1, drm = 0),
            ),
        )
        assertEquals(1, mapped.candidates.size)
        assertEquals(1, mapped.skippedDrmCount)
        assertEquals("2.1 WBBM CBS HD", mapped.candidates.first().title)
        assertEquals(2, mapped.candidates.first().channelNumber)
        assertEquals(HdHomeRunClient.OTA_GROUP_NAME, mapped.candidates.first().rawGroup)
        assertEquals(4, mapped.info.tunerCount)
    }

    @Test
    fun commercialSkipMarkers_normalizeAndFindActiveBreak() {
        val raw = listOf(
            AdBreakMarker(120_000L, 240_000L),
            AdBreakMarker(241_000L, 300_000L), // merges within 2s adjacency
            AdBreakMarker(10_000L, 12_000L),   // too short (<10s), dropped
            AdBreakMarker(500_000L, 560_000L),
        )
        val encoded = CommercialSkipMarkers.encode(raw)
        assertNotNull(encoded)
        val decoded = CommercialSkipMarkers.decode(encoded)
        assertEquals(2, decoded.size)
        assertEquals(120_000L, decoded[0].startMs)
        assertEquals(300_000L, decoded[0].endMs)
        assertEquals(decoded[0], CommercialSkipMarkers.findActiveBreak(decoded, 180_000L))
        assertNull(CommercialSkipMarkers.findActiveBreak(decoded, 299_500L)) // tail guard
        assertNull(CommercialSkipMarkers.findActiveBreak(decoded, 400_000L))
    }

    @Test
    fun scte35TsScanner_detectsSpliceInsertOutAndInTransitions() {
        val scanner = Scte35TsScanner(startElapsedMs = 10_000L)
        fun buildSctePacket(outOfNetwork: Boolean, durationSec: Int? = null): ByteArray {
            val pkt = ByteArray(188) { 0xFF.toByte() }
            pkt[0] = 0x47
            pkt[1] = 0x41 // PUSI=1, PID=0x01F4
            pkt[2] = 0xF4.toByte()
            pkt[3] = 0x10 // payload only
            pkt[4] = 0x00 // pointer field
            val s = 5
            pkt[s] = 0xFC.toByte() // SCTE-35 table_id
            pkt[s + 1] = 0x30
            pkt[s + 2] = 0x20
            pkt[s + 3] = 0x00 // protocol_version
            pkt[s + 4] = 0x00 // not encrypted
            pkt[s + 11] = 0x00
            val commandLength = 10 + if (durationSec == null) 0 else 5
            pkt[s + 12] = commandLength.toByte()
            pkt[s + 13] = 0x05 // splice_insert
            // splice_event_id (4 bytes)
            pkt[s + 18] = 0x00 // cancel=0
            val durFlag = if (durationSec != null) 0x20 else 0x00
            val oonFlag = if (outOfNetwork) 0x80 else 0x00
            pkt[s + 19] = (oonFlag or 0x40 or durFlag or 0x10).toByte() // program_splice=1, immediate=1
            if (durationSec != null) {
                val ticks = durationSec.toLong() * 90_000L
                pkt[s + 20] = (((ticks ushr 32) and 0x01L) or 0x80L).toByte()
                pkt[s + 21] = ((ticks ushr 24) and 0xFFL).toByte()
                pkt[s + 22] = ((ticks ushr 16) and 0xFFL).toByte()
                pkt[s + 23] = ((ticks ushr 8) and 0xFFL).toByte()
                pkt[s + 24] = (ticks and 0xFFL).toByte()
            }
            val descriptorOffset = s + 14 + commandLength
            pkt[descriptorOffset] = 0
            pkt[descriptorOffset + 1] = 0
            return pkt.finishSpliceSection(s, descriptorOffset + 2)
        }

        val outPkt = buildSctePacket(outOfNetwork = true, durationSec = 90)
        val inPkt = buildSctePacket(outOfNetwork = false)
        scanner.feed(outPkt, 0, outPkt.size, nowElapsedMs = 70_000L)  // +60s
        scanner.feed(inPkt, 0, inPkt.size, nowElapsedMs = 190_000L)   // +180s (2-min break)
        val markers = scanner.finish(250_000L)
        assertEquals(1, markers.size)
        assertEquals(60_000L, markers[0].startMs)
        // The advertised duration bounds a late return cue. Without it, use the actual return.
        assertEquals(150_000L, markers[0].endMs)
        val unbounded = Scte35TsScanner(startElapsedMs = 10_000L)
        val open = buildSctePacket(outOfNetwork = true)
        unbounded.feed(open, 0, open.size, nowElapsedMs = 70_000L)
        unbounded.feed(inPkt, 0, inPkt.size, nowElapsedMs = 190_000L)
        assertEquals(180_000L, unbounded.finish(250_000L).single().endMs)
    }

    @Test
    fun smbSharedDvrIndex_rejectsTraversalAndMergesSafeRemoteEntries() {
        assertTrue(SmbSharedDvrIndex.isSafeRecordingFileName("Dialbird_Game_20261126.ts"))
        assertFalse(SmbSharedDvrIndex.isSafeRecordingFileName("../evil.ts"))
        assertFalse(SmbSharedDvrIndex.isSafeRecordingFileName("sub/file.ts"))
        assertFalse(SmbSharedDvrIndex.isSafeRecordingFileName("not_ts.sh"))

        val validId = UUID.randomUUID().toString()
        val index = SharedNasDvrIndex(
            version = 1,
            updatedAtMs = 1_000L,
            entries = listOf(
                SharedNasRecordingEntry(
                    id = validId,
                    title = "Sunday Night Football",
                    channelTitle = "NBC",
                    startMs = 1000L,
                    endMs = 5000L,
                    status = Recording.COMPLETE,
                    fileName = "Dialbird_SNF.ts",
                    originDevice = "Living Room Shield",
                ),
                SharedNasRecordingEntry(
                    id = UUID.randomUUID().toString(),
                    title = "Traversal Attack",
                    channelTitle = "Bad",
                    startMs = 1000L,
                    endMs = 5000L,
                    status = Recording.COMPLETE,
                    fileName = "..\\secret.ts",
                ),
                SharedNasRecordingEntry(
                    id = "not-a-uuid",
                    title = "Bad ID",
                    channelTitle = "Bad",
                    startMs = 1000L,
                    endMs = 5000L,
                    status = Recording.COMPLETE,
                    fileName = "Dialbird_OK.ts",
                ),
            ),
        )
        val planned = SmbSharedDvrIndex.planRemoteUpserts(emptyList(), index, "Dialbird")
        assertEquals(1, planned.size)
        assertEquals(validId, planned.first().id)
        assertEquals("Dialbird\\Dialbird_SNF.ts", planned.first().smbRelativePath)
        assertEquals("Living Room Shield", planned.first().originDevice)
    }

    @Test
    fun liveTimeshiftPolicy_andCommercialSkipPolicy_clampCorrectly() {
        assertEquals(0, LiveTimeshiftPolicy.clamp(0))
        assertEquals(30, LiveTimeshiftPolicy.clamp(45))
        assertEquals(30, LiveTimeshiftPolicy.clamp(30))
        assertEquals(120, LiveTimeshiftPolicy.clamp(120))
        assertEquals(120, LiveTimeshiftPolicy.clamp(900))
        assertEquals(120, LiveTimeshiftPolicy.clamp(3600))
        assertEquals(listOf(0, 30, 120), LiveTimeshiftPolicy.OPTIONS_SEC)

        assertEquals(CommercialSkipMode.AUTO_SKIP, CommercialSkipMode.fromString("AUTO_SKIP"))
        assertEquals(CommercialSkipMode.PROMPT, CommercialSkipMode.fromString("unknown"))
        // P2-14: clampJumpSec snaps out-of-range values to the nearest valid bound (30..180).
        assertEquals(180, CommercialSkipPolicy.clampJumpSec(999))
        assertEquals(30, CommercialSkipPolicy.clampJumpSec(10))
        assertEquals(180, CommercialSkipPolicy.clampJumpSec(180))
    }

    @Test
    fun lanTvCloneClient_discoveryAndFingerprintPinning() {
        val parsed = LanTvCloneClient.parseDiscoveryReply("DIALBIRD_CLONE_HERE_V1|8787|VERIFY_ON_TV|Bedroom TV", "192.168.1.77")
        assertNotNull(parsed)
        assertEquals("192.168.1.77", parsed!!.hostIp)
        assertEquals(8787, parsed.port)
        // Security S-H1: UDP discovery must never pre-populate the TLS fingerprint pin.
        assertEquals("", parsed.fingerprintPrefix)
        assertEquals("Bedroom TV", parsed.deviceLabel)

        val fullFp = "AA:BB:CC:DD:EE:FF:00:11:22:33:44:55:66:77:88:99:AA:BB:CC:DD:EE:FF:00:11:22:33:44:55:66:77:88:99"
        val pin32 = "aa:bb:cc:dd:ee:ff:00:11:22:33:44:55:66:77:88:99"
        assertTrue(LanTvCloneClient.fingerprintMatchesPrefix(fullFp, pin32))
        assertFalse(LanTvCloneClient.fingerprintMatchesPrefix(fullFp, "aa:bb:cc:dd")) // < 32 hex chars rejected
        assertFalse(LanTvCloneClient.fingerprintMatchesPrefix(fullFp, "aa:bb:cc:dd:ee:ff:00:11")) // 16 hex chars rejected
        assertFalse(LanTvCloneClient.fingerprintMatchesPrefix(fullFp, "11:22:33:44:55:66:77:88:99:00:aa:bb:cc:dd:ee:ff"))
    }

    @Test
    fun backupSchemaV5_preservesGroupFilterBackupChannelAndCommercialSkipPrefs() {
        val secrets = InMemorySecretStore()
        secrets.setSecrets("src_hdhr", SourceSecrets(hdhomerunHost = "192.168.1.42"))
        val src = PlaylistSourceEntity(
            id = "src_hdhr",
            name = "Antenna",
            sourceType = SourceType.HDHOMERUN.name,
            classificationMode = "RAW_PROVIDER_SMART_FILTER",
            includedGroupsJson = SourceGroupFilter.encodeAllowedGroups(listOf("OTA Antenna (HDHomeRun)")),
        )
        val chPref = ChannelPrefEntity(
            channelId = "ch_primary",
            backupChannelId = "ch_backup",
        )
        val exported = ConfigBackupCodec.exportJson(
            sources = listOf(src),
            secretProvider = secrets,
            favoriteIds = emptyList(),
            groupPrefs = emptyList(),
            channelPrefs = listOf(chPref),
            myTeams = emptyList(),
            settings = BackupPlaybackSettings(
                liveTimeshiftSec = 1800,
                commercialSkipMode = CommercialSkipMode.AUTO_SKIP.name,
                commercialJumpSec = 180,
            ),
            includeCredentials = true,
        )
        val decoded = ConfigBackupCodec.decodeJson(exported)
        assertEquals(ConfigBackupCodec.PRE_DISPATCHARR_SCHEMA_VERSION, decoded.schemaVersion) // no DISPATCHARR source -> v7
        assertEquals("192.168.1.42", decoded.sources.single().secrets?.hdhomerunHost)
        assertEquals(src.includedGroupsJson, decoded.sources.single().includedGroupsJson)
        assertEquals("ch_backup", decoded.channelPrefs.single().backupChannelId)
        assertEquals(1800, decoded.settings.liveTimeshiftSec)
        assertEquals("AUTO_SKIP", decoded.settings.commercialSkipMode)
        assertEquals(180, decoded.settings.commercialJumpSec)
    }
}
