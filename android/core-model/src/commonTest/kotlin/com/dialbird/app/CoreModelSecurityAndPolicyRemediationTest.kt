package com.dialbird.app

import com.dialbird.app.cast.CastSessionUiState
import com.dialbird.app.data.config.CaptionStylePrefs
import com.dialbird.app.data.config.CommercialSkipPolicy
import com.dialbird.app.data.config.EnabledAppModules
import com.dialbird.app.data.config.PlexConfig
import com.dialbird.app.data.config.PureAes256Gcm
import com.dialbird.app.data.config.PureSha256Pbkdf2
import com.dialbird.app.data.config.QrMatrix
import com.dialbird.app.data.config.SourceExpiryPolicy
import com.dialbird.app.data.config.SourceExpiryStatus
import com.dialbird.app.data.config.SourceSecrets
import com.dialbird.app.data.config.StreamFieldCipher
import com.dialbird.app.data.config.UserSyncBackend
import com.dialbird.app.data.config.UserSyncConfig
import com.dialbird.app.data.config.runSuspendCatching
import com.dialbird.app.data.ingest.CalmWorkGate
import com.dialbird.app.data.ingest.DispatcharrConfig
import com.dialbird.app.data.ingest.DispatcharrServerRecording
import com.dialbird.app.data.ingest.SourceGroupFilter
import com.dialbird.app.player.FailoverCircuitBreaker
import com.dialbird.app.player.PlaybackEventDisposition
import com.dialbird.app.player.StreamBitrateEstimator
import com.dialbird.app.recording.AdBreakMarker
import com.dialbird.app.recording.CommercialSkipMarkers
import com.dialbird.app.recording.PlaylistWriteThrottle
import com.dialbird.app.recording.ProviderQuota
import com.dialbird.app.recording.Scte35TsScanner
import com.dialbird.app.recording.StreamCapacity
import com.dialbird.app.ui.PlayQualityPolicies
import com.dialbird.app.ui.guide.GuideAutoPreviewPolicy
import com.dialbird.app.ui.theme.AppThemeMode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import kotlinx.datetime.TimeZone
import okio.IOException
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CoreModelSecurityAndPolicyRemediationTest {

    private fun ByteArray.toHex(): String = joinToString("") { b ->
        val v = b.toInt() and 0xFF
        val hex = "0123456789abcdef"
        "${hex[v ushr 4]}${hex[v and 0x0F]}"
    }

    @Test
    fun castSessionUiStateExposesDefaultedDeviceIdAndSourceSecretsDefaultsLocalLanFalse() {
        assertEquals("", CastSessionUiState().deviceId)
        assertEquals("cast-dev-1", CastSessionUiState(deviceName = "TV", deviceId = "cast-dev-1").deviceId)
        assertFalse(SourceSecrets().allowPrivateLanForLocalPlaylist)
        assertTrue(SourceSecrets(allowPrivateLanForLocalPlaylist = true).allowPrivateLanForLocalPlaylist)
    }

    @Test
    fun streamFieldCipherEnforcesStrictPlaintextAndV1AadPoliciesWithExplicitOptIns() {
        val key = StreamFieldCipher.newKey()
        val cipher = StreamFieldCipher(key)
        val secrets = SourceSecrets(streamStorageKey = key)
        val blankSecrets = SourceSecrets()
        val aad = "src_1|ch_42".encodeToByteArray()

        // Empty string always passes through cleanly
        assertEquals("", cipher.open(""))
        assertEquals("", StreamFieldCipher.open("", secrets, aad))

        // Plaintext rejected by default on instance & non-blank-key companion
        assertFailsWith<IOException> { cipher.open("https://evil.invalid/injected.ts") }
        assertFailsWith<IOException> { StreamFieldCipher.open("https://evil.invalid/injected.ts", secrets) }
        assertFailsWith<IOException> {
            StreamFieldCipher.open("https://evil.invalid/injected.ts", blankSecrets, allowLegacyPlaintext = false)
        }
        // Explicit opt-in or blank storage key allows legacy plaintext
        assertEquals(
            "https://legacy.example/live.ts",
            cipher.open("https://legacy.example/live.ts", allowLegacyPlaintext = true),
        )
        assertEquals(
            "https://legacy.example/live.ts",
            StreamFieldCipher.open("https://legacy.example/live.ts", blankSecrets),
        )

        // Legacy v1 rejects non-empty AAD by default; succeeds when explicitly opted in
        val v1 = cipher.seal("https://origin.example/v1.ts")
        assertTrue(v1.startsWith(StreamFieldCipher.PREFIX))
        assertEquals("https://origin.example/v1.ts", cipher.open(v1))
        assertFailsWith<IOException> { cipher.open(v1, aad) }
        assertFailsWith<IOException> { StreamFieldCipher.open(v1, secrets, aad) }
        assertEquals(
            "https://origin.example/v1.ts",
            cipher.open(v1, aad, allowLegacyV1WithoutAad = true),
        )
        assertEquals(
            "https://origin.example/v1.ts",
            StreamFieldCipher.open(v1, secrets, aad, allowLegacyV1WithoutAad = true),
        )

        // V2 requires exact matching AAD
        val v2 = cipher.seal("https://origin.example/v2.ts", aad)
        assertTrue(v2.startsWith(StreamFieldCipher.PREFIX_V2))
        assertEquals("https://origin.example/v2.ts", cipher.open(v2, aad))
        assertEquals("https://origin.example/v2.ts", StreamFieldCipher.open(v2, secrets, aad))
        assertFailsWith<IOException> { cipher.open(v2, "src_1|ch_99".encodeToByteArray()) }
    }

    @Test
    fun pureAes256GcmAndPureSha256Pbkdf2MatchOfficialVectorsAndRejectInvalidParams() {
        // FIPS 180-4 SHA-256 vectors
        assertEquals(
            "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855",
            PureSha256Pbkdf2.sha256(ByteArray(0)).toHex(),
        )
        assertEquals(
            "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
            PureSha256Pbkdf2.sha256("abc".encodeToByteArray()).toHex(),
        )
        // RFC 4231 HMAC-SHA256 Test Case 2
        assertEquals(
            "5bdcc146bf60754e6a042426089575c75a003f089d2739839dec58b964ec3843",
            PureSha256Pbkdf2.hmacSha256("Jefe".encodeToByteArray(), "what do ya want for nothing?".encodeToByteArray()).toHex(),
        )
        // RFC 7914 / PBKDF2-HMAC-SHA256 vectors (including midstate reuse, >64B key, >=56B salt padding boundary, 2-block output)
        assertEquals(
            "120fb6cffcf8b32c43e7225256c4f837a86548c92ccc35480805987cb70be17b",
            PureSha256Pbkdf2.pbkdf2HmacSha256("password".toCharArray(), "salt".encodeToByteArray(), 1, 256).toHex(),
        )
        assertEquals(
            "ae4d0c95af6b46d32d0adff928f06dd02a303f8ef3c251dfd6e2d85a95474c43",
            PureSha256Pbkdf2.pbkdf2HmacSha256("password".toCharArray(), "salt".encodeToByteArray(), 2, 256).toHex(),
        )
        assertEquals(
            "c5e478d59288c841aa530db6845c4c8d962893a001ce4e11a4963873aa98134a",
            PureSha256Pbkdf2.pbkdf2HmacSha256("password".toCharArray(), "salt".encodeToByteArray(), 4096, 256).toHex(),
        )
        assertEquals(
            "e553b1204dcdc9c6d78040bf082699561f91bd670730577d2cccfbd7895b806b389c97d05eaa2ace4435c2c839e49f23",
            PureSha256Pbkdf2.pbkdf2HmacSha256("k".repeat(80).toCharArray(), "s".repeat(60).encodeToByteArray(), 5, 384).toHex(),
        )

        // NIST SP 800-38D AES-256-GCM Test Cases 13 & 14
        val zeroKey = ByteArray(32)
        val zeroIv = ByteArray(12)
        val tc13 = PureAes256Gcm.seal(zeroKey, zeroIv, ByteArray(0), ByteArray(0))
        assertEquals("530f8afbc74536b9a963b4f1c4cb738b", tc13.toHex())
        assertContentEquals(ByteArray(0), PureAes256Gcm.open(zeroKey, zeroIv, tc13, ByteArray(0)))

        val tc14 = PureAes256Gcm.seal(zeroKey, zeroIv, ByteArray(16), ByteArray(0))
        assertEquals("cea7403d4d606b6e074ec5d3baf39d18d0d1c8a799996bf0265b98b5d48ab919", tc14.toHex())
        assertContentEquals(ByteArray(16), PureAes256Gcm.open(zeroKey, zeroIv, tc14, ByteArray(0)))

        // Invalid key / IV / PBKDF2 args rejected
        assertFailsWith<IllegalArgumentException> { PureAes256Gcm.seal(ByteArray(16), zeroIv, ByteArray(4)) }
        assertFailsWith<IllegalArgumentException> { PureAes256Gcm.seal(zeroKey, ByteArray(8), ByteArray(4)) }
        assertFailsWith<IllegalArgumentException> { PureAes256Gcm.open(ByteArray(24), zeroIv, tc14) }
        assertFailsWith<IllegalArgumentException> { PureAes256Gcm.open(zeroKey, ByteArray(16), tc14) }
        assertFailsWith<IllegalArgumentException> {
            PureSha256Pbkdf2.pbkdf2HmacSha256("pw".toCharArray(), ByteArray(8), iterations = 0, keyBitLen = 256)
        }
        assertFailsWith<IllegalArgumentException> {
            PureSha256Pbkdf2.pbkdf2HmacSha256("pw".toCharArray(), ByteArray(8), iterations = 1, keyBitLen = 12)
        }
    }

    @Test
    fun plexConfigEffectiveTokenFailsClosedForTrackedHomeUsersAndUnknownUuids() {
        val homeCfg = PlexConfig(
            enabled = true,
            accountToken = "owner-acct-tok",
            serverAccessToken = "owner-srv-tok",
            ownerUserUuid = "owner-uuid",
            activeHomeUserUuid = "child-uuid",
            homeUserTokens = mapOf("owner-uuid" to "owner-home-tok"),
        )
        // Default strict = hasTrackedHomeUsers -> never escalates missing child token to owner admin token
        assertEquals("", homeCfg.effectiveTokenForUser())
        assertEquals("", homeCfg.effectiveTokenForUser("child-uuid"))
        // Unconditionally refuses fallback to owner token for non-owner targetUuid even when strict = false
        assertEquals("", homeCfg.effectiveTokenForUser("child-uuid", strict = false))
        assertEquals("", homeCfg.effectiveTokenForUser("unknown-uuid", strict = false))
        // Empty active UUID when home users are tracked fails closed by default
        assertEquals("", homeCfg.copy(activeHomeUserUuid = "").effectiveTokenForUser())
        // Owner UUID still resolves cleanly
        assertEquals("owner-home-tok", homeCfg.effectiveTokenForUser("OWNER-UUID"))
        assertEquals(
            "owner-srv-tok",
            homeCfg.copy(homeUserTokens = emptyMap()).effectiveTokenForUser("owner-uuid"),
        )
        // Locked home session always returns empty
        assertEquals("", homeCfg.copy(homeSessionLocked = true).effectiveTokenForUser("owner-uuid"))

        // Single-user non-Home Plex config still returns server/account token by default
        val singleUser = PlexConfig(
            enabled = true,
            accountToken = "acct-only",
            serverAccessToken = "srv-only",
        )
        assertFalse(singleUser.hasTrackedHomeUsers)
        assertEquals("srv-only", singleUser.effectiveTokenForUser())
        assertEquals("", singleUser.effectiveTokenForUser("unexpected-uuid", strict = false))
    }

    @Test
    fun streamCapacityRestoresWatchLeaseOnFailurePreventsReentrantHijackAndTracksUsage() {
        val cap = StreamCapacity()
        val acctA = ProviderQuota("acctA", 1)
        val acctB = ProviderQuota("acctB", 1)
        val zeroQuota = ProviderQuota("acctZero", 0)

        // quota.limit <= 0 fails cleanly without touching leases
        assertFalse(cap.watch("v1", zeroQuota) {})
        assertEquals(StreamCapacity.RecordingAvailability.FULL, cap.recordingAvailability(zeroQuota))
        assertFalse(cap.record("r1", zeroQuota))

        // watch() failure preserves owner's existing lease
        assertTrue(cap.watch("v1", acctA) {})
        assertTrue(cap.watch("v2", acctB) {})
        assertEquals(1, cap.accountUsage("acctA"))
        assertEquals(1, cap.accountUsage("acctB"))
        assertFalse(cap.watch("v1", acctB) {})
        assertTrue(cap.owns("v1"), "Failed watch() must preserve prior lease")
        assertEquals(1, cap.accountUsage("acctA"))

        // Reentrant watch() inside pauseViewer cannot steal the recorder's slot or exceed quota
        var reentrantWatchResult: Boolean? = null
        var secondViewerPaused = false
        val shared = ProviderQuota("shared", 2)
        val cap2 = StreamCapacity()
        assertTrue(cap2.watch("viewer-1", shared, isAudible = { false }) {
            reentrantWatchResult = cap2.watch("hijacker", shared) {}
            throw RuntimeException("simulated callback failure")
        })
        assertTrue(cap2.watch("viewer-2", shared, isAudible = { false }) {
            secondViewerPaused = true
        })
        assertTrue(cap2.record("rec-1", shared))
        // Recorder took 1 slot, viewer-2 still holds 1 slot -> total 2 == limit 2 -> reentrant watch MUST fail!
        assertEquals(false, reentrantWatchResult)
        assertTrue(cap2.owns("rec-1"))
        assertFalse(cap2.owns("viewer-1"))
        assertTrue(cap2.owns("viewer-2"))
        assertEquals(2, cap2.accountUsage("shared"))
        // Second recorder evicts viewer-2 even though viewer-1's earlier callback threw
        assertTrue(cap2.record("rec-2", shared))
        assertTrue(secondViewerPaused)
        assertEquals(2, cap2.accountUsage("shared"))
    }

    @Test
    fun failoverCircuitBreakerSeparatesChannelIdsHonorsCodecRetryFlagAndResetsHops() {
        val breaker = FailoverCircuitBreaker(
            maxHopsPerWindow = 2,
            maxConsecutiveFailuresPerUrl = 2,
            maxCodecExhaustedAttempts = 2,
            random = Random(42),
        )

        // Different ?channel_id values must NOT collide in canonicalKey; volatile token & #fragment stripped
        val (f1, _) = breaker.classifyPlaybackEndingOrError(
            streamUrl = "https://cdn.example/play?channel_id=1&token=aaa#frag1",
            nowMs = 1_000L,
        )
        assertEquals(PlaybackEventDisposition.FAILOVER_NEXT_FEED_WITH_BACKOFF, f1)
        val (f2, _) = breaker.classifyPlaybackEndingOrError(
            streamUrl = "https://cdn.example/play?channel_id=1&token=bbb#frag2",
            nowMs = 2_000L,
        )
        assertEquals(PlaybackEventDisposition.GIVE_UP_CHANNEL_UNAVAILABLE, f2)
        // Channel 2 still fails over (not tripped by channel 1)
        val (other, otherBackoffMs) = breaker.classifyPlaybackEndingOrError(
            streamUrl = "https://cdn.example/play?channel_id=2&token=ccc",
            nowMs = 3_000L,
        )
        assertEquals(PlaybackEventDisposition.FAILOVER_NEXT_FEED_WITH_BACKOFF, other)
        assertEquals(1_500L, otherBackoffMs, "second hop in the window uses the second backoff step")

        // Full reset clears hopTimestampsMs too
        breaker.resetChannelFailures(null)
        assertEquals(
            PlaybackEventDisposition.FAILOVER_NEXT_FEED_WITH_BACKOFF to 500L,
            breaker.classifyPlaybackEndingOrError(streamUrl = "https://cdn.example/play?channel_id=3", nowMs = 3_000L),
        )

        // codecRetryAlreadyAttempted = true must immediately give up even when maxCodecExhaustedAttempts == 2
        val (codecGiveUp, _) = breaker.classifyPlaybackEndingOrError(
            streamUrl = "https://cdn.example/play?channel_id=9",
            isCodecResourceExhausted = true,
            codecRetryAlreadyAttempted = true,
            nowMs = 4_000L,
        )
        assertEquals(PlaybackEventDisposition.GIVE_UP_CHANNEL_UNAVAILABLE, codecGiveUp)

        // RFC1123 Retry-After case-insensitive TZ & rejects invalid +9999 offset
        assertEquals(
            60_000L,
            FailoverCircuitBreaker.parseRetryAfterMs("Thu, 1 Jan 1970 00:01:00 gmt", 0L),
        )
        assertNull(FailoverCircuitBreaker.parseRetryAfterMs("Thu, 1 Jan 1970 00:01:00 +9999", 0L))
    }

    @Test
    fun scte35ScannerRejectsNonAvPesHonorsCancelClampsNestedBreaksAndNormalizesOverlaps() {
        // CommercialSkipMarkers.normalize clamps/drops overlapping markers exceeding MAX_BREAK_MS
        val normalized = CommercialSkipMarkers.normalize(
            listOf(
                AdBreakMarker(0L, 400_000L),
                AdBreakMarker(300_000L, 700_000L), // overlaps by 100s, combined 700s > MAX_BREAK_MS (600s)
            ),
        )
        assertEquals(2, normalized.size)
        assertEquals(0L, normalized[0].startMs)
        assertEquals(400_000L, normalized[0].endMs)
        assertEquals(400_000L, normalized[1].startMs)
        assertEquals(700_000L, normalized[1].endMs)

        // Non-A/V PES streamId (0xF0 ECM) must NOT corrupt PES PTS clock
        val scanner = Scte35TsScanner(startElapsedMs = 0L)
        val ecmPkt = ByteArray(188) { 0xFF.toByte() }.apply {
            this[0] = 0x47
            this[1] = 0x41
            this[2] = 0x00
            this[3] = 0x10
            this[4] = 0x00; this[5] = 0x00; this[6] = 0x01; this[7] = 0xF0.toByte() // ECM
            this[11] = 0x80.toByte(); this[12] = 0x05
            // Fake PTS = 500s
            val pts = 500L * 90_000L
            this[13] = (0x21 or (((pts ushr 29) and 0x0E).toInt())).toByte()
            this[14] = ((pts ushr 22) and 0xFF).toByte()
            this[15] = (0x01 or (((pts ushr 14) and 0xFE).toInt())).toByte()
            this[16] = ((pts ushr 7) and 0xFF).toByte()
            this[17] = (0x01 or (((pts shl 1) and 0xFE).toInt())).toByte()
        }
        scanner.feed(ecmPkt, 0, ecmPkt.size, nowElapsedMs = 1_000L)

        // 2-packet sync skips false 0x47 byte in garbage prefix
        val outSection = buildSpliceInsertSection(eventId = 42, cancel = false, outOfNetwork = true, durationSec = 120)
        val cancelSection = buildSpliceInsertSection(eventId = 42, cancel = true, outOfNetwork = false, durationSec = null)
        val pkt1 = buildTsPsiPacket(pid = 0x0200, cc = 0, payload = outSection)
        val pkt2 = buildTsPsiPacket(pid = 0x0200, cc = 1, payload = outSection)
        val junkWithSync = byteArrayOf(0x00, 0x47, 0x12, 0x34)
        val combined = junkWithSync + pkt1 + pkt2
        scanner.feed(combined, 0, combined.size, nowElapsedMs = 10_000L)

        // snapshotMarkers must clamp planned end (10s + 120s = 130s) to current media time (35s)
        val snap = scanner.snapshotMarkers(nowElapsedMs = 35_000L)
        assertEquals(1, snap.size)
        assertEquals(10_000L, snap.single().startMs)
        assertEquals(35_000L, snap.single().endMs)

        // cancelFlag cancels active event 42 so finish() produces no marker
        val cancelPkt = buildTsPsiPacket(pid = 0x0200, cc = 2, payload = cancelSection)
        scanner.feed(cancelPkt, 0, cancelPkt.size, nowElapsedMs = 40_000L)
        assertTrue(scanner.finish(endElapsedMs = 90_000L).isEmpty())

        // Nested out-of-network cues clamp prior planned end to minOf(plannedEnd, newCueTime)
        val nestedScanner = Scte35TsScanner(startElapsedMs = 0L)
        val outA = buildTsPsiPacket(pid = 0x0200, cc = 0, payload = buildSpliceInsertSection(1, false, true, 120))
        val outB = buildTsPsiPacket(pid = 0x0200, cc = 1, payload = buildSpliceInsertSection(2, false, true, 60))
        nestedScanner.feed(outA, 0, 188, nowElapsedMs = 10_000L) // planned end = 130s
        nestedScanner.feed(outB, 0, 188, nowElapsedMs = 50_000L) // nested break starts at 50s -> A must clamp to 50s!
        val nestedMarkers = nestedScanner.finish(endElapsedMs = 120_000L)
        assertEquals(1, nestedMarkers.size) // adjacent 10..50s and 50..110s merge cleanly to 10..110s
        assertEquals(10_000L, nestedMarkers[0].startMs)
        assertEquals(110_000L, nestedMarkers[0].endMs)
    }

    @Test
    fun calmWorkGateBitrateEstimatorAndSourceGroupFilterHandleEdgeCasesSafely() = runTest {
        // CalmWorkGate: backwards clock skew treats as calm instead of stalling 30s
        CalmWorkGate.resetForTest()
        CalmWorkGate.recordUserInput(50_000L)
        assertTrue(CalmWorkGate.isCalm(nowUptimeMs = 10_000L))
        assertFalse(CalmWorkGate.shouldWait(nowUptimeMs = 10_000L))
        CalmWorkGate.awaitCalm(quietMs = 2_500L, maxPauseMs = 30_000L, uptimeProvider = { 10_000L })
        CalmWorkGate.resetForTest()

        // StreamBitrateEstimator: ignores bytes transferred while paused and preserves segment EMA across pause
        val est = StreamBitrateEstimator { 0L }
        est.onBytesTransferred(bytes = 250_000L, nowMs = 0L)
        est.onBytesTransferred(bytes = 250_000L, nowMs = 2_000L)
        val beforePause = est.estimateKbps(nowMs = 2_000L)
        assertTrue(beforePause in 1_000..3_000, "Unexpected baseline kbps=$beforePause")
        est.setPaused(true, nowMs = 2_000L)
        // Massive pre-buffering while paused must be ignored
        est.onBytesTransferred(bytes = 50_000_000L, nowMs = 5_000L)
        est.setPaused(false, nowMs = 62_000L)
        val afterResume = est.estimateKbps(nowMs = 62_000L)
        assertEquals(beforePause, afterResume)

        // Segment EMA does not expire across long pause
        est.onMediaSegmentLoaded(bytesLoaded = 1_000_000L, mediaDurationMs = 2_000L, nowMs = 62_000L)
        est.setPaused(true, nowMs = 63_000L)
        est.setPaused(false, nowMs = 300_000L)
        assertEquals(4_000, est.estimateKbps(nowMs = 301_000L))

        // SourceGroupFilter: corrupt non-blank JSON fails CLOSED (never allow-all!)
        assertTrue(SourceGroupFilter.isCorruptFilter("{not-valid-json"))
        val corruptKeys = SourceGroupFilter.parseAllowedKeys("{not-valid-json")
        assertTrue(corruptKeys.isNotEmpty())
        assertFalse(SourceGroupFilter.shouldInclude("Sports", corruptKeys))
        assertFalse(SourceGroupFilter.shouldInclude("", corruptKeys))
        assertFalse(SourceGroupFilter.shouldInclude(SourceGroupFilter.INVALID_FILTER_SENTINEL, corruptKeys))
        val oversized = (0..SourceGroupFilter.MAX_ALLOWED_GROUPS).joinToString(prefix = "[", postfix = "]") { "\"Group $it\"" }
        for (invalid in listOf("""["  "]""", oversized)) {
            assertTrue(SourceGroupFilter.isCorruptFilter(invalid))
            assertFalse(SourceGroupFilter.shouldInclude("Group 1", SourceGroupFilter.parseAllowedKeys(invalid)))
        }
        assertFalse(SourceGroupFilter.isCorruptFilter("[]"))
        assertTrue(SourceGroupFilter.shouldInclude("News", SourceGroupFilter.parseAllowedKeys("[]")))
        assertTrue(SourceGroupFilter.isUngrouped("__DIALBIRD_UNGROUPED__"))
    }

    @Test
    fun qrMatrixExpiryConfigsPoliciesAndCoroutineSafetyEnforceContracts() = runTest {
        // QrMatrix 32-bit overflow check, bounds check, and defensive copy
        assertFailsWith<IllegalArgumentException> {
            QrMatrix(width = 65536, height = 65536, bits = BooleanArray(0))
        }
        val input = booleanArrayOf(true, false, false, true)
        val qr = QrMatrix(width = 2, height = 2, bits = input)
        input[0] = false
        assertTrue(qr[0, 0], "Constructor must defensively copy input bits")
        qr.bits[0] = false
        assertTrue(qr[0, 0], "Getter must return defensive copy")
        assertFailsWith<IllegalArgumentException> { qr[-1, 0] }
        assertFailsWith<IllegalArgumentException> { qr[2, 0] }
        assertFailsWith<IllegalArgumentException> { qr[0, 2] }

        // SourceExpiryPolicy sanitizes 1L unlimited sentinel and normalizes millis
        assertNull(SourceExpiryPolicy.effectiveExpiryEpochSec(null, 1L))
        assertEquals(SourceExpiryStatus.NONE, SourceExpiryPolicy.classify(1L, nowEpochSec = 1_800_000_000L))
        val validSec = 1_800_000_000L
        val validMs = validSec * 1_000L
        assertEquals(validSec, SourceExpiryPolicy.sanitizeEpochSec(validMs))
        assertEquals(validSec, SourceExpiryPolicy.effectiveExpiryEpochSec(null, validMs))
        assertEquals(
            SourceExpiryPolicy.formatEpochSecToIsoDate(validSec, TimeZone.UTC),
            SourceExpiryPolicy.formatEpochSecToIsoDate(validMs, TimeZone.UTC),
        )
        assertEquals(SourceExpiryStatus.EXPIRED, SourceExpiryPolicy.classify(validMs, nowEpochSec = validSec + 10L))

        // FeatureConfigs & SourceSecretModels hygiene
        assertEquals(30, CommercialSkipPolicy.clampJumpSec(-5))
        assertEquals(60, CommercialSkipPolicy.clampJumpSec(50))
        assertEquals(180, CommercialSkipPolicy.clampJumpSec(999))
        val repaired = EnabledAppModules(iptvLive = false, sportsHub = false, dvrRecordings = false).ensureValidSelection()
        assertTrue(repaired.iptvLive)
        assertFalse(repaired.plex)
        assertFalse(
            UserSyncConfig(
                enabled = true,
                backend = UserSyncBackend.SMB_NAS,
                syncPassphrase = "        ",
            ).isConfigured,
        )
        assertFalse(DispatcharrConfig(baseUrl = "http://192.168.1.50:9191", username = "   ", password = "   ").usesXcAuth)
        val rec = DispatcharrServerRecording(
            id = 1L,
            channelId = 2,
            fileUrl = "https://dvr.example/secret-token/rec.ts",
        )
        assertFalse(rec.toString().contains("secret-token"))

        // PlayQualityPolicies, PlaylistWriteThrottle, AppThemeMode, GuideAutoPreviewPolicy
        assertTrue(PlayQualityPolicies.shouldFollowSystemCaptions(CaptionStylePrefs(offsetMs = 750L)))
        assertFalse(PlayQualityPolicies.shouldFollowSystemCaptions(CaptionStylePrefs(textScalePercent = 125)))
        assertNull(PlayQualityPolicies.largeScreenContentMaxWidthDp(isTvDevice = false, windowWidthDp = Float.POSITIVE_INFINITY))
        assertNull(PlayQualityPolicies.largeScreenContentMaxWidthDp(isTvDevice = false, windowWidthDp = Float.NaN))
        assertEquals(
            PlaylistWriteThrottle.MAX_STALENESS_MS,
            PlaylistWriteThrottle.stalenessBoundMs(Long.MAX_VALUE),
        )
        assertEquals(AppThemeMode.DARK_OLED, AppThemeMode.fromPref("  dark_charcoal  ", isTvDefault = false))
        assertNull(
            GuideAutoPreviewPolicy.dwellTargetChannelId(
                focusedChannelId = "ch_1",
                currentPreviewChannelId = "  ch_1  ",
                previewInGuideEnabled = true,
                autoPreviewOnScrollEnabled = true,
                isPhoneCompact = false,
                isCastActive = false,
                isSinglePlayerOpen = false,
            ),
        )

        // runSuspendCatching wraps Exception, rethrows CancellationException AND fatal Error
        assertTrue(runSuspendCatching { throw IllegalStateException("recoverable") }.isFailure)
        assertFailsWith<CancellationException> {
            runSuspendCatching { throw CancellationException("cancel") }
        }
        assertFailsWith<AssertionError> {
            runSuspendCatching { throw AssertionError("fatal error") }
        }
    }

    private fun buildSpliceInsertSection(
        eventId: Int,
        cancel: Boolean,
        outOfNetwork: Boolean,
        durationSec: Int?,
    ): ByteArray {
        val cmdLen = if (cancel) 5 else (6 + if (durationSec != null) 5 else 0)
        val secLen = 11 + cmdLen + 2 + 4
        val b = ByteArray(3 + secLen - 4)
        b[0] = 0xFC.toByte()
        b[1] = (0x30 or ((secLen ushr 8) and 0x0F)).toByte()
        b[2] = (secLen and 0xFF).toByte()
        b[11] = (0xF0 or ((cmdLen ushr 8) and 0x0F)).toByte()
        b[12] = (cmdLen and 0xFF).toByte()
        b[13] = 0x05 // splice_insert
        b[14] = ((eventId ushr 24) and 0xFF).toByte()
        b[15] = ((eventId ushr 16) and 0xFF).toByte()
        b[16] = ((eventId ushr 8) and 0xFF).toByte()
        b[17] = (eventId and 0xFF).toByte()
        b[18] = if (cancel) 0x80.toByte() else 0x00
        if (!cancel) {
            val durFlag = if (durationSec != null) 0x20 else 0x00
            val oonFlag = if (outOfNetwork) 0x80 else 0x00
            b[19] = (oonFlag or 0x40 or durFlag or 0x10).toByte()
            if (durationSec != null) {
                val ticks = durationSec.toLong() * 90_000L
                b[20] = (0xFE or ((ticks ushr 32) and 0x01L).toInt()).toByte()
                b[21] = ((ticks ushr 24) and 0xFFL).toByte()
                b[22] = ((ticks ushr 16) and 0xFFL).toByte()
                b[23] = ((ticks ushr 8) and 0xFFL).toByte()
                b[24] = (ticks and 0xFFL).toByte()
            }
        }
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

    private fun buildTsPsiPacket(pid: Int, cc: Int, payload: ByteArray): ByteArray {
        val pkt = ByteArray(188) { 0xFF.toByte() }
        pkt[0] = 0x47
        pkt[1] = (0x40 or ((pid ushr 8) and 0x1F)).toByte()
        pkt[2] = (pid and 0xFF).toByte()
        pkt[3] = (0x10 or (cc and 0x0F)).toByte()
        pkt[4] = 0x00 // pointer_field = 0
        payload.copyInto(pkt, destinationOffset = 5, startIndex = 0, endIndex = minOf(payload.size, 183))
        return pkt
    }
}
