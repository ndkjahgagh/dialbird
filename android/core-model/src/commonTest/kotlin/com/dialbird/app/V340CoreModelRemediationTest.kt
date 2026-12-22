package com.dialbird.app

import com.dialbird.app.data.config.StreamFieldCipher
import com.dialbird.app.data.config.runSuspendCatching
import com.dialbird.app.recording.Scte35TsScanner
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import okio.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class V340CoreModelRemediationTest {

    @Test
    fun runSuspendCatchingWrapsNormalErrorsAndRethrowsCancellation() = runTest {
        val ok = runSuspendCatching { 42 }
        assertEquals(42, ok.getOrThrow())

        val failure = runSuspendCatching<Int> { throw IllegalStateException("boom") }
        assertTrue(failure.isFailure)
        assertTrue(failure.exceptionOrNull() is IllegalStateException)

        assertFailsWith<CancellationException> {
            runSuspendCatching { throw CancellationException("cancelled") }
        }
    }

    @Test
    fun streamFieldCipherInstanceOpenReusesKeyAndEnforcesAad() {
        val key = StreamFieldCipher.newKey()
        val cipher = StreamFieldCipher(key)
        val aad = "src_99|ch_7".encodeToByteArray()

        val legacy = cipher.seal("https://origin.example/live.m3u8")
        assertEquals("https://origin.example/live.m3u8", cipher.open(legacy))
        // Legacy v1 envelope must fail closed when non-empty AAD is required unless explicitly opted in (P1-07).
        assertFailsWith<IOException> {
            cipher.open(legacy, aad)
        }
        assertEquals(
            "https://origin.example/live.m3u8",
            cipher.open(legacy, aad, allowLegacyV1WithoutAad = true),
        )
        // Unsealed plaintext is rejected by default on StreamFieldCipher instances.
        assertFailsWith<IOException> {
            cipher.open("https://origin.example/live.m3u8")
        }
        assertEquals(
            "https://origin.example/live.m3u8",
            cipher.open("https://origin.example/live.m3u8", allowLegacyPlaintext = true),
        )

        val bound = cipher.seal("https://origin.example/live.m3u8", aad)
        assertEquals("https://origin.example/live.m3u8", cipher.open(bound, aad))
        assertFailsWith<IOException> {
            cipher.open(bound, "wrong-aad".encodeToByteArray())
        }
    }

    @Test
    fun scte35ScannerAssemblesMultiPacketPmtAndEnforcesPsiCrc32() {
        val patSection = buildPatSection(programNumber = 1, pmtPid = 0x0100)
        val primePatSection = buildPatSection(programNumber = 2, pmtPid = 0x0101)
        // Prime an unrelated SCTE-35 PID (0x0201) so scte35PidCount > 0 and PID 0x0200 cannot rely on scte35PidCount == 0 fallback.
        val primePmtSection = buildMultiPacketPmtSection(
            programNumber = 2,
            pcrPid = 0x0102,
            scte35Pid = 0x0201,
            paddingDescriptorLen = 8,
        )
        val pmtSection = buildMultiPacketPmtSection(
            programNumber = 1,
            pcrPid = 0x0101,
            scte35Pid = 0x0200,
            paddingDescriptorLen = 180,
        )
        val scteSection = buildScte35OutSection(durationTicks90k = 30L * 90_000L)

        // Valid multi-packet PMT with valid CRC32 -> PID 0x0200 registered & break detected
        val scannerValid = Scte35TsScanner(startElapsedMs = 0L)
        feedPsiSection(scannerValid, pid = 0x0000, section = primePatSection, elapsedMs = 50L)
        feedPsiSection(scannerValid, pid = 0x0101, section = primePmtSection, elapsedMs = 75L)
        feedPsiSection(scannerValid, pid = 0x0000, section = patSection, elapsedMs = 100L)
        feedPsiSection(scannerValid, pid = 0x0100, section = pmtSection, elapsedMs = 200L)
        feedPsiSection(scannerValid, pid = 0x0200, section = scteSection, elapsedMs = 1_000L)
        val validMarkers = scannerValid.finish(endElapsedMs = 35_000L)
        assertEquals(1, validMarkers.size)
        assertEquals(30_000L, validMarkers.single().durationMs)

        val corruptSplice = scteSection.copyOf().apply { this[lastIndex] = (last().toInt() xor 1).toByte() }
        val corruptSpliceScanner = Scte35TsScanner(startElapsedMs = 0L)
        feedPsiSection(corruptSpliceScanner, 0, patSection, 100L)
        feedPsiSection(corruptSpliceScanner, 0x0100, pmtSection, 200L)
        feedPsiSection(corruptSpliceScanner, 0x0200, corruptSplice, 1_000L)
        assertTrue(corruptSpliceScanner.finish(endElapsedMs = 35_000L).isEmpty())

        // Corrupt 1 bit of PMT CRC32 -> PMT rejected, PID 0x0200 never registered
        val badPmtSection = pmtSection.copyOf().also {
            it[it.lastIndex] = (it[it.lastIndex].toInt() xor 0x01).toByte()
        }
        val switched = Scte35TsScanner(startElapsedMs = 0L)
        feedPsiSection(switched, 0, primePatSection, 50L)
        feedPsiSection(switched, 0x0101, primePmtSection, 75L)
        switched.onDiscontinuity(90L)
        feedPsiSection(switched, 0, patSection, 100L)
        feedPsiSection(switched, 0x0100, pmtSection, 200L)
        feedPsiSection(switched, 0x0201, scteSection, 1_000L)
        assertTrue(switched.finish(35_000L).isEmpty())

        val scannerCorrupt = Scte35TsScanner(startElapsedMs = 0L)
        feedPsiSection(scannerCorrupt, pid = 0x0000, section = primePatSection, elapsedMs = 50L)
        feedPsiSection(scannerCorrupt, pid = 0x0101, section = primePmtSection, elapsedMs = 75L)
        feedPsiSection(scannerCorrupt, pid = 0x0000, section = patSection, elapsedMs = 100L)
        feedPsiSection(scannerCorrupt, pid = 0x0100, section = badPmtSection, elapsedMs = 200L)
        feedPsiSection(scannerCorrupt, pid = 0x0200, section = scteSection, elapsedMs = 1_000L)
        assertTrue(scannerCorrupt.finish(endElapsedMs = 35_000L).isEmpty())
    }

    @Test
    fun segmentationEndsMustMatchAndDiscontinuitiesDiscardOpenBreaks() {
        val scanner = Scte35TsScanner(0L)
        scanner.recordSegmentation(1, 0x22, 0L, 30_000L)
        scanner.recordSegmentation(2, 0x30, 5_000L, null)
        scanner.recordSegmentation(1, 0x31, 12_000L, null)
        scanner.recordSegmentation(3, 0x23, 15_000L, null)
        scanner.recordSegmentation(1, 0x23, 45_000L, null)
        assertEquals(30_000L, scanner.finish(55_000L).single().endMs)
        val interrupted = Scte35TsScanner(0L)
        interrupted.recordSegmentation(5, 0x30, 10_000L, null)
        assertEquals(1, interrupted.snapshotMarkers(30_000L).size)
        interrupted.onDiscontinuity(35_000L)
        assertTrue(interrupted.finish(150_000L).isEmpty())
    }

    private fun buildPatSection(programNumber: Int, pmtPid: Int): ByteArray {
        val bodyNoCrc = byteArrayOf(
            0x00, // table_id PAT
            0xB0.toByte(),
            0x0D, // section_length = 13 (5 header bytes + 4 entry + 4 crc)
            0x00, 0x01, // transport_stream_id
            0xC1.toByte(), // version 0, current_next=1
            0x00, 0x00, // section_number, last_section_number
            (programNumber ushr 8).toByte(), (programNumber and 0xFF).toByte(),
            (0xE0 or ((pmtPid ushr 8) and 0x1F)).toByte(), (pmtPid and 0xFF).toByte(),
        )
        return appendPsiCrc32(bodyNoCrc)
    }

    private fun buildMultiPacketPmtSection(
        programNumber: Int,
        pcrPid: Int,
        scte35Pid: Int,
        paddingDescriptorLen: Int,
    ): ByteArray {
        // program_info: private descriptor tag 0x0F + length + dummy bytes to exceed 183 bytes total
        val progInfoLen = 2 + paddingDescriptorLen
        val esEntryLen = 5
        val secLen = 9 + progInfoLen + esEntryLen + 4
        val out = ByteArray(3 + secLen - 4)
        out[0] = 0x02 // table_id PMT
        out[1] = (0xB0 or ((secLen ushr 8) and 0x0F)).toByte()
        out[2] = (secLen and 0xFF).toByte()
        out[3] = (programNumber ushr 8).toByte()
        out[4] = (programNumber and 0xFF).toByte()
        out[5] = 0xC1.toByte()
        out[6] = 0x00
        out[7] = 0x00
        out[8] = (0xE0 or ((pcrPid ushr 8) and 0x1F)).toByte()
        out[9] = (pcrPid and 0xFF).toByte()
        out[10] = (0xF0 or ((progInfoLen ushr 8) and 0x0F)).toByte()
        out[11] = (progInfoLen and 0xFF).toByte()
        out[12] = 0x0F // private_data_indicator descriptor
        out[13] = paddingDescriptorLen.toByte()
        val esOffset = 12 + progInfoLen
        out[esOffset] = 0x86.toByte() // SCTE-35 stream_type
        out[esOffset + 1] = (0xE0 or ((scte35Pid ushr 8) and 0x1F)).toByte()
        out[esOffset + 2] = (scte35Pid and 0xFF).toByte()
        out[esOffset + 3] = 0xF0.toByte()
        out[esOffset + 4] = 0x00 // ES_info_length = 0
        return appendPsiCrc32(out)
    }

    private fun buildScte35OutSection(durationTicks90k: Long): ByteArray {
        val secLen = 32 // splice_insert command, empty descriptor loop and CRC
        val b = ByteArray(3 + secLen - 4)
        b[0] = 0xFC.toByte()
        b[1] = (0x30 or ((secLen ushr 8) and 0x0F)).toByte()
        b[2] = (secLen and 0xFF).toByte()
        // protocol_version(0), encrypted(0), pts_adjustment(0) = bytes 3..8 zeroed
        b[9] = 0x00 // cw_index
        b[10] = 0xFF.toByte()
        b[11] = 0xF0.toByte() // tier + splice_command_length=0
        b[12] = 0x0F // splice_command_length low
        b[13] = 0x05 // splice_insert
        // splice_event_id = 1
        b[17] = 0x01
        b[18] = 0x00 // splice_event_cancel_indicator=0
        // flags: out_of_network=1, program_splice=1, duration_flag=1, splice_immediate=1 -> 0xF0
        b[19] = 0xF0.toByte()
        // break_duration: auto_return=1 (0x80) + 33-bit ticks
        b[20] = (0xFE or (((durationTicks90k ushr 32) and 0x01).toInt())).toByte()
        b[21] = ((durationTicks90k ushr 24) and 0xFF).toByte()
        b[22] = ((durationTicks90k ushr 16) and 0xFF).toByte()
        b[23] = ((durationTicks90k ushr 8) and 0xFF).toByte()
        b[24] = (durationTicks90k and 0xFF).toByte()
        return appendPsiCrc32(b)
    }

    private fun appendPsiCrc32(withoutCrc: ByteArray): ByteArray {
        var crc = -1
        for (byte in withoutCrc) {
            var cur = (byte.toInt() and 0xFF) shl 24
            repeat(8) {
                val msb = ((crc xor cur) ushr 31) and 1
                crc = crc shl 1
                if (msb != 0) crc = crc xor 0x04C11DB7
                cur = cur shl 1
            }
        }
        return withoutCrc + byteArrayOf(
            (crc ushr 24).toByte(),
            (crc ushr 16).toByte(),
            (crc ushr 8).toByte(),
            crc.toByte(),
        )
    }

    private fun feedPsiSection(scanner: Scte35TsScanner, pid: Int, section: ByteArray, elapsedMs: Long) {
        var pos = 0
        var cc = 0
        while (pos < section.size) {
            val pkt = ByteArray(188) { 0xFF.toByte() }
            val isFirst = pos == 0
            pkt[0] = 0x47
            pkt[1] = ((if (isFirst) 0x40 else 0x00) or ((pid ushr 8) and 0x1F)).toByte()
            pkt[2] = (pid and 0xFF).toByte()
            pkt[3] = (0x10 or (cc and 0x0F)).toByte()
            cc = (cc + 1) and 0x0F
            var dst = 4
            if (isFirst) {
                pkt[dst++] = 0x00 // pointer_field = 0
            }
            val copyLen = minOf(188 - dst, section.size - pos)
            section.copyInto(pkt, destinationOffset = dst, startIndex = pos, endIndex = pos + copyLen)
            pos += copyLen
            scanner.feed(pkt, 0, pkt.size, elapsedMs)
        }
    }
}
