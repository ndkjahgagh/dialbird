package com.dialbird.app

import androidx.media3.common.C
import com.dialbird.app.data.config.LiveTimeshiftPolicy
import com.dialbird.app.data.db.AutoDvrRuleEntity
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.EpgProgramEntity
import com.dialbird.app.player.IptvPlayerPool
import com.dialbird.app.player.MultiViewBudgetPolicy
import com.dialbird.app.recording.AutoDvrRuleEvaluator
import com.dialbird.app.recording.AutoDvrRuleTypes
import com.dialbird.app.recording.Recording
import com.dialbird.app.recording.Scte35TsScanner
import com.dialbird.app.recording.SharedNasDvrIndex
import com.dialbird.app.recording.SharedNasRecordingEntry
import com.dialbird.app.recording.SmbRecordingStorage
import com.dialbird.app.recording.SmbSharedDvrIndex
import com.dialbird.app.recording.SmbTextReadResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.UUID

class DvrAndTimeshiftRegressionTest {

    @Test
    fun timeshiftPolicy_clampsLegacyDiskProfilesAndComputesProgressiveTsLiveMath() {
        assertEquals(120, LiveTimeshiftPolicy.clamp(900))
        assertEquals(120, LiveTimeshiftPolicy.clamp(3600))
        assertEquals(listOf(0, 30, 120), LiveTimeshiftPolicy.OPTIONS_SEC)

        // Dynamic live offset wins when available
        assertEquals(
            18_000L,
            IptvPlayerPool.computeLiveBehindOffsetMs(
                currentLiveOffsetMs = 18_000L,
                durationMs = C.TIME_UNSET,
                currentPositionMs = 10_000L,
                bufferedPositionMs = 20_000L,
            ),
        )
        // Progressive MPEG-TS: TIME_UNSET duration & liveOffset -> uses buffered - pos
        assertEquals(
            24_000L,
            IptvPlayerPool.computeLiveBehindOffsetMs(
                currentLiveOffsetMs = C.TIME_UNSET,
                durationMs = C.TIME_UNSET,
                currentPositionMs = 30_000L,
                bufferedPositionMs = 54_000L,
            ),
        )

        assertEquals(
            IptvPlayerPool.Companion.LiveEdgeJumpAction.SEEK_DEFAULT,
            IptvPlayerPool.planJumpToLiveEdge(true, true, true, 10_000L, 40_000L),
        )
        assertEquals(
            IptvPlayerPool.Companion.LiveEdgeJumpAction.SEEK_TO_BUFFERED_HEAD,
            IptvPlayerPool.planJumpToLiveEdge(false, true, true, 10_000L, 40_000L),
        )
        assertEquals(
            IptvPlayerPool.Companion.LiveEdgeJumpAction.RESUME_AT_EDGE,
            IptvPlayerPool.planJumpToLiveEdge(false, false, true, 38_000L, 40_000L),
        )
        assertEquals(
            IptvPlayerPool.Companion.LiveEdgeJumpAction.REPREPARE,
            IptvPlayerPool.planJumpToLiveEdge(false, false, true, 10_000L, 40_000L),
        )
        // Paused non-dynamic progressive live stream for >= 4s must REPREPARE even if buffer delta is small (Hydrogen #8)
        assertEquals(
            IptvPlayerPool.Companion.LiveEdgeJumpAction.REPREPARE,
            IptvPlayerPool.planJumpToLiveEdge(false, false, true, 38_000L, 40_000L, pausedDurationMs = 30_000L),
        )
    }

    @Test
    fun multiViewDecoderCap_ignoresWeakAv1WhenAvcAndHevcAreCapable() {
        assertEquals(8, MultiViewBudgetPolicy.computeHardwareDecoderCap(hwAvcInstances = 8, hwHevcInstances = 8, hwAv1Instances = 1))
        assertEquals(4, MultiViewBudgetPolicy.computeHardwareDecoderCap(hwAvcInstances = 8, hwHevcInstances = 4, hwAv1Instances = 1))
        assertEquals(2, MultiViewBudgetPolicy.computeHardwareDecoderCap(hwAvcInstances = 0, hwHevcInstances = 0, hwAv1Instances = 2))
    }

    @Test
    fun smbSharedIndex_abortsOnReadErrorOrCorruptJsonAndTagsRemoteAsNasShared() {
        val sampleEntry = SharedNasRecordingEntry(
            id = UUID.randomUUID().toString(),
            title = "NBA Finals",
            channelTitle = "ABC",
            startMs = 10_000L,
            endMs = 20_000L,
            status = Recording.COMPLETE,
            fileName = "Dialbird_NBA_Finals.ts",
        )
        // ReadError MUST abort (return null) rather than wiping existing household entries
        assertNull(SmbSharedDvrIndex.mergeEntrySafely(SmbTextReadResult.ReadError, sampleEntry, 30_000L))
        // Corrupt JSON MUST abort rather than wiping
        assertNull(SmbSharedDvrIndex.mergeEntrySafely(SmbTextReadResult.Found("{not valid json"), sampleEntry, 30_000L))
        // NotFound initializes cleanly
        val created = SmbSharedDvrIndex.mergeEntrySafely(SmbTextReadResult.NotFound, sampleEntry, 30_000L)
        assertNotNull(created)
        assertEquals(1, created!!.entries.size)

        val remote = SmbSharedDvrIndex.planRemoteUpserts(
            localRecordings = emptyList(),
            index = SharedNasDvrIndex(version = 1, updatedAtMs = 30_000L, entries = listOf(sampleEntry)),
            subdir = "Dialbird",
        )
        assertEquals(1, remote.size)
        assertEquals(Recording.NAS_SHARED_SOURCE_ID, remote.single().sourceId)
    }

    @Test
    fun smbAsciiFilenameSanitizer_matchesSharedIndexSafetyRegex() {
        val cleaned = SmbRecordingStorage.sanitizeAsciiFileComponent("Café — Fútbol: México vs Perú 2026!", 80, "rec")
        assertTrue(SmbSharedDvrIndex.isSafeRecordingFileName("$cleaned.ts"))
        assertFalse(cleaned.contains(".."))
    }

    @Test
    fun autoDvrEvaluator_trimsBackToBackPaddingWithoutDroppingSecondGame() {
        val nowSec = 1_760_000_000L
        val channel = ChannelEntity(
            channelId = "ch_espn",
            sourceId = "src_1",
            title = "ESPN HD",
            bucket = "US Sports",
            canonicalKey = "espn",
            tvgIdLower = "espn.us",
            visibility = "visible",
            streamRef = "https://iptv.example.com/espn",
        )
        val rule = AutoDvrRuleEntity(
            id = "rule_1",
            label = "Sports",
            ruleType = AutoDvrRuleTypes.KEYWORD,
            matchQuery = "Bowl",
            prePaddingMinutes = 5,
            postPaddingMinutes = 30,
            enabled = true,
        )
        val game1 = EpgProgramEntity(
            sourceId = "src_1",
            tvgIdLower = "espn.us",
            startEpochSec = nowSec + 3600L,
            endEpochSec = nowSec + 7200L,
            title = "Rose Bowl",
        )
        val game2 = EpgProgramEntity(
            sourceId = "src_1",
            tvgIdLower = "espn.us",
            startEpochSec = nowSec + 7200L, // immediately back-to-back with game1!
            endEpochSec = nowSec + 10_800L,
            title = "Sugar Bowl",
        )

        val planned = AutoDvrRuleEvaluator.planNewProgramsToSchedule(
            rules = listOf(rule),
            upcomingPrograms = listOf(game1, game2),
            channels = listOf(channel),
            existingRecordings = emptyList(),
            nowSec = nowSec,
        ).candidates
        assertEquals(2, planned.size)
        assertEquals("Rose Bowl", planned[0].title)
        assertEquals(0, planned[0].postPaddingMinutes) // trimmed so game2 isn't overlapped
        assertEquals("Sugar Bowl", planned[1].title)
        assertEquals(0, planned[1].prePaddingMinutes) // trimmed so game1 isn't overlapped
        assertEquals(30, planned[1].postPaddingMinutes)
    }

    @Test
    fun scte35Scanner_usesPesPtsClockAndTimeSignalSegmentationDescriptor() {
        val scanner = Scte35TsScanner(startElapsedMs = 0L)

        fun buildPesPacket(pts90k: Long): ByteArray {
            val pkt = ByteArray(188) { 0xFF.toByte() }
            pkt[0] = 0x47
            pkt[1] = 0x41 // PUSI=1, PID=0x0100
            pkt[2] = 0x00
            pkt[3] = 0x10 // payload only
            pkt[4] = 0x00
            pkt[5] = 0x00
            pkt[6] = 0x01
            pkt[7] = 0xE0.toByte() // video PES
            pkt[11] = 0x80.toByte() // PTS present
            pkt[12] = 0x05
            // Encode 33-bit PES PTS with marker bits
            pkt[13] = (0x21 or (((pts90k ushr 29) and 0x0E).toInt())).toByte()
            pkt[14] = ((pts90k ushr 22) and 0xFF).toByte()
            pkt[15] = (0x01 or (((pts90k ushr 14) and 0xFE).toInt())).toByte()
            pkt[16] = ((pts90k ushr 7) and 0xFF).toByte()
            pkt[17] = (0x01 or (((pts90k shl 1) and 0xFE).toInt())).toByte()
            return pkt
        }

        fun buildTimeSignalPacket(splicePts90k: Long, segTypeId: Int): ByteArray {
            val pkt = ByteArray(188) { 0xFF.toByte() }
            pkt[0] = 0x47
            pkt[1] = 0x41 // PUSI=1, PID=0x01F4
            pkt[2] = 0xF4.toByte()
            pkt[3] = 0x10
            pkt[4] = 0x00 // pointer
            val s = 5
            pkt[s] = 0xFC.toByte() // SCTE-35
            pkt[s + 1] = 0x30
            pkt[s + 2] = 0x2A // section length
            pkt[s + 3] = 0x00 // protocol version
            for (i in 4..10) pkt[s + i] = 0x00 // unencrypted, pts_adjustment = 0, cw_index = 0, tier = 0
            pkt[s + 11] = 0x00
            pkt[s + 12] = 0x05 // splice_command_length = 5 bytes for time_signal
            pkt[s + 13] = 0x06 // time_signal
            val cmd = s + 14
            pkt[cmd] = (0x80L or ((splicePts90k ushr 32) and 0x01L)).toByte()
            pkt[cmd + 1] = ((splicePts90k ushr 24) and 0xFFL).toByte()
            pkt[cmd + 2] = ((splicePts90k ushr 16) and 0xFFL).toByte()
            pkt[cmd + 3] = ((splicePts90k ushr 8) and 0xFFL).toByte()
            pkt[cmd + 4] = (splicePts90k and 0xFFL).toByte()
            val descLenOff = cmd + 5
            pkt[descLenOff] = 0x00
            pkt[descLenOff + 1] = 0x10 // descriptor_loop_length = 16
            val d = descLenOff + 2
            pkt[d] = 0x02 // segmentation_descriptor tag
            pkt[d + 1] = 0x0E // descriptor length = 14
            val body = d + 2
            pkt[body] = 'C'.code.toByte()
            pkt[body + 1] = 'U'.code.toByte()
            pkt[body + 2] = 'E'.code.toByte()
            pkt[body + 3] = 'I'.code.toByte()
            // body+4..7 event_id, body+8 cancel=0, body+9 program_seg=1 (0x80), no duration
            for (i in 4..8) pkt[body + i] = 0x00
            pkt[body + 9] = 0x80.toByte()
            pkt[body + 10] = 0x00 // upid_type
            pkt[body + 11] = 0x00 // upid_length
            pkt[body + 12] = segTypeId.toByte()
            return pkt.finishSpliceSection(s, d + 16)
        }

        val basePts = 90_000L * 100L // stream starts at PTS = 100s
        scanner.feed(buildPesPacket(basePts), 0, 188, nowElapsedMs = 0L)
        scanner.feed(buildPesPacket(basePts + 90_000L * 55L), 0, 188, nowElapsedMs = 999_999L) // wall clock deliberately skewed
        scanner.feed(buildTimeSignalPacket(basePts + 90_000L * 60L, segTypeId = 0x34), 0, 188, nowElapsedMs = 999_999L)
        scanner.feed(buildPesPacket(basePts + 90_000L * 175L), 0, 188, nowElapsedMs = 999_999L)
        scanner.feed(buildTimeSignalPacket(basePts + 90_000L * 180L, segTypeId = 0x35), 0, 188, nowElapsedMs = 999_999L)

        val markers = scanner.finish(endElapsedMs = 999_999L)
        assertEquals(1, markers.size)
        assertEquals(60_000L, markers[0].startMs)
        assertEquals(180_000L, markers[0].endMs)
    }

    @Test
    fun scte35Scanner_reanchorsOnPtsJumpAndPreservesRepeatedPreRollCues() {
        val scanner = Scte35TsScanner(startElapsedMs = 0L)

        fun buildPesPacket(pts90k: Long): ByteArray {
            val pkt = ByteArray(188) { 0xFF.toByte() }
            pkt[0] = 0x47
            pkt[1] = 0x41
            pkt[2] = 0x00
            pkt[3] = 0x10
            pkt[4] = 0x00
            pkt[5] = 0x00
            pkt[6] = 0x01
            pkt[7] = 0xE0.toByte()
            pkt[11] = 0x80.toByte()
            pkt[12] = 0x05
            pkt[13] = (0x21 or (((pts90k ushr 29) and 0x0E).toInt())).toByte()
            pkt[14] = ((pts90k ushr 22) and 0xFF).toByte()
            pkt[15] = (0x01 or (((pts90k ushr 14) and 0xFE).toInt())).toByte()
            pkt[16] = ((pts90k ushr 7) and 0xFF).toByte()
            pkt[17] = (0x01 or (((pts90k shl 1) and 0xFE).toInt())).toByte()
            return pkt
        }

        fun buildSpliceInsertPacket(outOfNetwork: Boolean, splicePts90k: Long, breakDurationSec: Long?): ByteArray {
            val pkt = ByteArray(188) { 0xFF.toByte() }
            pkt[0] = 0x47
            pkt[1] = 0x41
            pkt[2] = 0xF4.toByte()
            pkt[3] = 0x10
            pkt[4] = 0x00
            val s = 5
            pkt[s] = 0xFC.toByte()
            pkt[s + 1] = 0x30
            pkt[s + 2] = 0x28
            pkt[s + 3] = 0x00
            for (i in 4..10) pkt[s + i] = 0x00
            val cmdLen = 5 + 1 + 5 + (if (breakDurationSec != null) 5 else 0) + 4
            pkt[s + 11] = 0x00
            pkt[s + 12] = cmdLen.toByte()
            pkt[s + 13] = 0x05 // splice_insert
            val c = s + 14
            // event_id (4 bytes), cancel=0 (1 byte)
            for (i in 0..4) pkt[c + i] = 0x00
            val flags = (if (outOfNetwork) 0x80 else 0x00) or 0x40 or (if (breakDurationSec != null) 0x20 else 0x00)
            pkt[c + 5] = flags.toByte()
            pkt[c + 6] = (0x80L or ((splicePts90k ushr 32) and 0x01L)).toByte()
            pkt[c + 7] = ((splicePts90k ushr 24) and 0xFFL).toByte()
            pkt[c + 8] = ((splicePts90k ushr 16) and 0xFFL).toByte()
            pkt[c + 9] = ((splicePts90k ushr 8) and 0xFFL).toByte()
            pkt[c + 10] = (splicePts90k and 0xFFL).toByte()
            if (breakDurationSec != null) {
                val dur90k = breakDurationSec * 90_000L
                pkt[c + 11] = (0x80L or ((dur90k ushr 32) and 0x01L)).toByte()
                pkt[c + 12] = ((dur90k ushr 24) and 0xFFL).toByte()
                pkt[c + 13] = ((dur90k ushr 16) and 0xFFL).toByte()
                pkt[c + 14] = ((dur90k ushr 8) and 0xFFL).toByte()
                pkt[c + 15] = (dur90k and 0xFFL).toByte()
            }
            val descriptorOffset = c + cmdLen
            pkt[descriptorOffset] = 0
            pkt[descriptorOffset + 1] = 0
            return pkt.finishSpliceSection(s, descriptorOffset + 2)
        }

        // Stream A starts at PTS = 100s, runs to 130s, then experiences a +3 hour PTS jump (failover) at t=31s
        val ptsA = 90_000L * 100L
        scanner.feed(buildPesPacket(ptsA), 0, 188, nowElapsedMs = 0L)
        scanner.feed(buildPesPacket(ptsA + 90_000L * 30L), 0, 188, nowElapsedMs = 30_000L)
        val ptsB = ptsA + 90_000L * 10_800L // +3h forward jump
        scanner.feed(buildPesPacket(ptsB), 0, 188, nowElapsedMs = 31_000L)
        scanner.feed(buildPesPacket(ptsB + 90_000L * 9L), 0, 188, nowElapsedMs = 40_000L)
        // Cue 1: out_of_network at +10s after ptsB (= 41_000ms) with 60s duration
        scanner.feed(buildSpliceInsertPacket(true, ptsB + 90_000L * 10L, breakDurationSec = 60L), 0, 188, nowElapsedMs = 40_000L)
        // Repeated pre-roll cue 2s later without break_duration must NOT erase planned end or shift start forward
        scanner.feed(buildSpliceInsertPacket(true, ptsB + 90_000L * 12L, breakDurationSec = null), 0, 188, nowElapsedMs = 42_000L)
        // Advance stream to end of break
        scanner.feed(buildPesPacket(ptsB + 90_000L * 80L), 0, 188, nowElapsedMs = 111_000L)
        val markers = scanner.finish(endElapsedMs = 111_000L)
        assertEquals(1, markers.size)
        assertEquals(41_000L, markers[0].startMs)
        assertEquals(101_000L, markers[0].endMs)
    }

    @Test
    fun autoDvrEvaluator_appliesPerChannelEpgOffsetAndTrimsExistingScheduledOverlap() {
        val nowSec = 1_760_000_000L
        val channel = ChannelEntity(
            channelId = "ch_espn",
            sourceId = "src_1",
            title = "ESPN HD",
            bucket = "US Sports",
            canonicalKey = "espn",
            tvgIdLower = "espn.us",
            visibility = "visible",
            streamRef = "https://iptv.example.com/espn",
        )
        val rule = AutoDvrRuleEntity(
            id = "rule_1",
            label = "Sports",
            ruleType = AutoDvrRuleTypes.KEYWORD,
            matchQuery = "Bowl",
            prePaddingMinutes = 5,
            postPaddingMinutes = 30,
            enabled = true,
        )
        // Program appears ended in raw UTC, but +120m per-channel EPG offset places it 1h in the future!
        val shiftedGame = EpgProgramEntity(
            sourceId = "src_1",
            tvgIdLower = "espn.us",
            startEpochSec = nowSec - 3600L,
            endEpochSec = nowSec,
            title = "Cotton Bowl",
        )
        val chPrefs = mapOf(
            "ch_espn" to com.dialbird.app.data.db.ChannelPrefEntity(
                channelId = "ch_espn",
                epgOffsetMinutes = 120,
            )
        )
        // Existing scheduled recording ends at raw (nowSec + 3600) with +30m post-padding overlapping shiftedGame (nowSec + 3600..+7200)
        val existingScheduled = Recording(
            id = "rec_prev",
            channelId = "ch_espn",
            sourceId = "src_1",
            channelTitle = "ESPN HD",
            groupKey = "US Sports",
            feedKey = "espn",
            title = "Earlier Game",
            startMs = (nowSec + 600L) * 1000L,
            endMs = (nowSec + 3600L + 1800L) * 1000L,
            status = Recording.SCHEDULED,
            prePaddingMinutes = 0,
            postPaddingMinutes = 30,
        )
        val plan = AutoDvrRuleEvaluator.planNewProgramsToSchedule(
            rules = listOf(rule),
            upcomingPrograms = listOf(shiftedGame),
            channels = listOf(channel),
            existingRecordings = listOf(existingScheduled),
            nowSec = nowSec,
            channelPrefs = chPrefs,
        )
        assertEquals(1, plan.candidates.size)
        assertEquals(nowSec + 3600L, plan.candidates.single().startEpochSec)
        assertEquals(nowSec + 7200L, plan.candidates.single().endEpochSec)
        assertEquals(0, plan.candidates.single().prePaddingMinutes)
        assertEquals(1, plan.trims.size)
        assertEquals("rec_prev", plan.trims.single().recordingId)
        assertEquals((nowSec + 3600L) * 1000L, plan.trims.single().endMs)
        assertEquals(0, plan.trims.single().postPaddingMinutes)

        // RecordingScheduler.applyPadding stores actual applied pre-padding (0 when already started)
        val livePad = com.dialbird.app.recording.RecordingScheduler.applyPadding(
            startMs = nowSec * 1000L,
            endMs = (nowSec + 3600L) * 1000L,
            prePaddingMinutes = 5,
            postPaddingMinutes = 15,
            nowMs = nowSec * 1000L,
        )
        assertEquals(0, livePad.prePaddingMinutes)
        assertEquals(15, livePad.postPaddingMinutes)

        // Non-trimmable ACTIVE preceding recording with sub-second end clamps following candidate using ceiling
        val activeRec = Recording(
            id = "rec_active",
            channelId = "ch_espn",
            sourceId = "src_1",
            channelTitle = "ESPN HD",
            groupKey = "US Sports",
            feedKey = "espn",
            title = "Live Overtime",
            startMs = (nowSec - 1800L) * 1000L,
            endMs = (nowSec + 3600L) * 1000L + 500L, // overlaps shiftedGame start by 500ms
            status = Recording.ACTIVE,
            prePaddingMinutes = 0,
            postPaddingMinutes = 30,
        )
        val clampedPlan = AutoDvrRuleEvaluator.planNewProgramsToSchedule(
            rules = listOf(rule),
            upcomingPrograms = listOf(shiftedGame),
            channels = listOf(channel),
            existingRecordings = listOf(activeRec),
            nowSec = nowSec,
            channelPrefs = chPrefs,
        )
        assertEquals(1, clampedPlan.candidates.size)
        assertEquals(nowSec + 3601L, clampedPlan.candidates.single().startEpochSec) // ceiling of +3600.5s
        assertEquals(0, clampedPlan.candidates.single().prePaddingMinutes)
        assertTrue(clampedPlan.trims.isEmpty()) // ACTIVE recording must not be trimmed
    }
}
