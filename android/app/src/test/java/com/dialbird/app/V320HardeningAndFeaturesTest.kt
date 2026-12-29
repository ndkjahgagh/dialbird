package com.dialbird.app

import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import com.dialbird.app.data.config.BackupPlaybackSettings
import com.dialbird.app.data.config.ConfigBackupCodec
import com.dialbird.app.data.config.InMemorySecretStore
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.EpgProgramEntity
import com.dialbird.app.data.db.SourceType
import com.dialbird.app.data.ingest.CalmWorkGate
import com.dialbird.app.data.ingest.DispatcharrIngest
import com.dialbird.app.data.ingest.DispatcharrRefreshAction
import com.dialbird.app.data.ingest.DispatcharrRefreshPolicy
import com.dialbird.app.data.mapping.MappedChannelCandidate
import com.dialbird.app.player.AfrScope
import com.dialbird.app.player.BackgroundPlaybackPolicy
import com.dialbird.app.player.BroadcastLoudnessAudioProcessor
import com.dialbird.app.player.BroadcastLoudnessDsp
import com.dialbird.app.player.BroadcastLoudnessMode
import com.dialbird.app.player.ChannelQualityPeerPolicy
import com.dialbird.app.player.CuelessMkvSeekPolicy
import com.dialbird.app.player.MediaTrackOption
import com.dialbird.app.player.SavedSubtitleMode
import com.dialbird.app.player.StreamBitrateEstimator
import com.dialbird.app.player.SubtitleApplyDecision
import com.dialbird.app.player.UpNextPlaybackPolicy
import com.dialbird.app.player.VerifiedStreamStats
import com.dialbird.app.player.VodTrackMatcher
import com.dialbird.app.player.VodTrackPreferenceStore
import com.dialbird.app.player.VodTrackScope
import com.dialbird.app.recording.HlsPlaylistDurationPolicy
import com.dialbird.app.recording.RecordingScheduler
import com.dialbird.app.ui.guide.GuideAutoPreviewPolicy
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import kotlin.math.sqrt

class V320HardeningAndFeaturesTest {

    @After
    fun tearDown() {
        CalmWorkGate.resetForTest()
    }

    // ==================== PHASE 1: P1 & P2 HARDENING REGRESSIONS ====================

    @Test
    fun `atomic backup commit finishes DB, secrets, prefs, and state even when caller is cancelled mid-commit`() = runBlocking {
        val mutex = Mutex()
        val stepsCompleted = mutableListOf<String>()
        val startedCommit = CompletableDeferred<Unit>()
        val allowFinish = CompletableDeferred<Unit>()
        var cancelledWithException = false

        val callerJob = launch(Dispatchers.Default) {
            try {
                withContext(Dispatchers.IO) {
                    MainViewModel.runAtomicBackupCommit(
                        withLocks = { block -> mutex.withLock { block() } },
                        validateUnderLocks = { stepsCompleted += "validated" },
                        commitUnderLocks = {
                            stepsCompleted += "db_written"
                            startedCommit.complete(Unit)
                            allowFinish.await()
                            stepsCompleted += "creds_written"
                            stepsCompleted += "prefs_written"
                            stepsCompleted += "ui_updated"
                        },
                    )
                }
            } catch (_: CancellationException) {
                cancelledWithException = true
            }
        }

        startedCommit.await()
        callerJob.cancel()
        allowFinish.complete(Unit)
        callerJob.join()

        assertTrue(cancelledWithException)
        assertEquals(
            listOf("validated", "db_written", "creds_written", "prefs_written", "ui_updated"),
            stepsCompleted,
        )

        // Pre-commit validation phase remains cleanly cancellable without entering commitUnderLocks.
        val startedValidation = CompletableDeferred<Unit>()
        val holdValidation = CompletableDeferred<Unit>()
        var committedOnCancelledValidation = false
        val abortedJob = launch(Dispatchers.Default) {
            MainViewModel.runAtomicBackupCommit(
                withLocks = { block -> mutex.withLock { block() } },
                validateUnderLocks = {
                    startedValidation.complete(Unit)
                    holdValidation.await()
                },
                commitUnderLocks = {
                    committedOnCancelledValidation = true
                },
            )
        }
        startedValidation.await()
        abortedJob.cancel()
        abortedJob.join()
        holdValidation.complete(Unit)
        assertFalse(committedOnCancelledValidation)
    }

    @Test
    fun `background FGS promotion failure triggers fallback only for matching backgrounded attempt`() {
        assertTrue(
            BackgroundPlaybackPolicy.shouldFallbackOnPromotionFailure(
                failedAttemptId = 42L,
                activeAttemptId = 42L,
                isHostForeground = false,
                backgroundLiveAudioActive = true,
            )
        )
        assertFalse(
            BackgroundPlaybackPolicy.shouldFallbackOnPromotionFailure(
                failedAttemptId = 41L,
                activeAttemptId = 42L,
                isHostForeground = false,
                backgroundLiveAudioActive = true,
            )
        )
        assertFalse(
            BackgroundPlaybackPolicy.shouldFallbackOnPromotionFailure(
                failedAttemptId = 42L,
                activeAttemptId = 42L,
                isHostForeground = true,
                backgroundLiveAudioActive = true,
            )
        )
        assertFalse(
            BackgroundPlaybackPolicy.shouldFallbackOnPromotionFailure(
                failedAttemptId = 0L,
                activeAttemptId = 0L,
                isHostForeground = false,
                backgroundLiveAudioActive = true,
            )
        )
    }

    @Test
    fun `boot recovery tries specialUse before falling back to WAIT_FOR_FOREGROUND on boot`() {
        val now = 1_000_000L
        assertEquals(
            RecordingScheduler.BootOrAlarmRecoveryAction.START_SPECIAL_USE,
            RecordingScheduler.decideRecoveryAction(
                systemAction = "android.intent.action.BOOT_COMPLETED",
                startMs = now - 60_000L,
                endMs = now + 60_000L,
                nowMs = now,
                afterBoot = false,
            ),
        )
        assertEquals(
            RecordingScheduler.BootOrAlarmRecoveryAction.WAIT_FOR_FOREGROUND,
            RecordingScheduler.decideRecoveryAction(
                systemAction = "android.intent.action.BOOT_COMPLETED",
                startMs = now - 60_000L,
                endMs = now + 60_000L,
                nowMs = now,
                afterBoot = true,
            ),
        )
        assertEquals(
            RecordingScheduler.BootOrAlarmRecoveryAction.REARM_FUTURE,
            RecordingScheduler.decideRecoveryAction(
                systemAction = "android.intent.action.BOOT_COMPLETED",
                startMs = now + 60_000L,
                endMs = now + 120_000L,
                nowMs = now,
                afterBoot = false,
            ),
        )
        assertEquals(
            RecordingScheduler.BootOrAlarmRecoveryAction.EXPIRE,
            RecordingScheduler.decideRecoveryAction(
                systemAction = "android.intent.action.BOOT_COMPLETED",
                startMs = now - 120_000L,
                endMs = now,
                nowMs = now,
                afterBoot = false,
            ),
        )
    }

    @Test
    fun `hls target duration policy initializes from upstream target and rotates if duration grows`() {
        assertEquals(6, HlsPlaylistDurationPolicy.initialTargetDurationSec(5_200_000L))
        assertEquals(1, HlsPlaylistDurationPolicy.effectiveSegmentDurationSec(400_000L))

        // First segment never triggers rotation even when target duration adjusts upward.
        assertFalse(
            HlsPlaylistDurationPolicy.requiresPlaylistRotationForLargerTarget(
                publishedTargetDurationSec = 4,
                writtenSegments = 0,
                incomingDurationSec = 8,
            )
        )
        // Within published EXT-X-TARGETDURATION -> no rotation.
        assertFalse(
            HlsPlaylistDurationPolicy.requiresPlaylistRotationForLargerTarget(
                publishedTargetDurationSec = 6,
                writtenSegments = 3,
                incomingDurationSec = 6,
            )
        )
        // Exceeding published EXT-X-TARGETDURATION after writing segments -> must rotate (RFC 8216 §6.2.1).
        assertTrue(
            HlsPlaylistDurationPolicy.requiresPlaylistRotationForLargerTarget(
                publishedTargetDurationSec = 6,
                writtenSegments = 3,
                incomingDurationSec = 7,
            )
        )
    }

    @Test
    fun `dispatcharr empty valid export distinction rejects filtered or truncated responses`() {
        val emptyValid = DispatcharrIngest.Stats(
            parsedCount = 0,
            validHeader = true,
            skippedForeignOrigin = 0,
            skippedInsecureEntries = 0,
            truncated = false,
        )
        assertTrue(emptyValid.isGenuinelyEmptyValidExport)

        assertFalse(emptyValid.copy(validHeader = false).isGenuinelyEmptyValidExport)
        assertFalse(emptyValid.copy(parsedCount = 1).isGenuinelyEmptyValidExport)
        assertFalse(emptyValid.copy(skippedForeignOrigin = 1).isGenuinelyEmptyValidExport)
        assertFalse(emptyValid.copy(skippedInsecureEntries = 1).isGenuinelyEmptyValidExport)
        assertFalse(emptyValid.copy(truncated = true).isGenuinelyEmptyValidExport)
    }

    @Test
    fun `dispatcharr refresh policy retries XMLTV EPG on next poll when previous guide failed`() {
        val action = DispatcharrRefreshPolicy.decide(
            storedFingerprint = "abc123",
            freshFingerprint = "abc123",
            hasChannels = true,
            lastSyncEpochSec = 10_000L,
            nowSec = 10_300L,
            busy = false,
            guideFailedLastSync = true,
        )
        assertEquals(DispatcharrRefreshAction.EPG_ONLY, action)

        val normal = DispatcharrRefreshPolicy.decide(
            storedFingerprint = "abc123",
            freshFingerprint = "abc123",
            hasChannels = true,
            lastSyncEpochSec = 10_000L,
            nowSec = 10_300L,
            busy = false,
            guideFailedLastSync = false,
        )
        assertEquals(DispatcharrRefreshAction.NONE, normal)
    }

    @Test
    fun `remapXcEpgChannelIds allocates unique non-colliding IDs in linear time over 10k channels`() {
        val cands = ArrayList<MappedChannelCandidate>(10_000)
        for (i in 1..5_000) {
            cands += MappedChannelCandidate(
                streamRef = "http://192.168.1.50:9191/proxy/$i",
                tvgId = "$i",
                tvgName = "Ch $i",
                title = "Ch $i",
                rawGroup = "News",
                channelNumber = i,
                logoUrl = "",
            )
            cands += MappedChannelCandidate(
                streamRef = "http://192.168.1.50:9191/proxy/${i}_extra",
                tvgId = "$i.5",
                tvgName = "Sub $i",
                title = "Sub $i",
                rawGroup = "News",
                channelNumber = i,
                logoUrl = "",
            )
        }
        val remapped = DispatcharrIngest.remapXcEpgChannelIds(cands)
        assertEquals(10_000, remapped.size)
        val distinctIds = remapped.map { it.tvgId }.toHashSet()
        assertEquals(10_000, distinctIds.size)
    }

    // ==================== PHASE 2: COMMUNITY FEATURES ====================

    @Test
    fun `bitrate estimator prefers accurate segment EMA and excludes paused spans in fallback`() {
        var clock = 10_000L
        val est = StreamBitrateEstimator(clockMs = { clock })
        assertEquals(0, est.estimateKbps(clock))

        // Segment 1: 4,500,000 bytes over 8,000 ms = 4,500 kbps.
        est.onMediaSegmentLoaded(bytesLoaded = 4_500_000L, mediaDurationMs = 8_000L, nowMs = clock)
        assertEquals(4500, est.estimateKbps(clock))

        // Transfer bytes inside fallback window while active, then pause for 3 minutes.
        est.onBytesTransferred(bytes = 500_000L, nowMs = clock)
        clock += 2_000L
        est.onBytesTransferred(bytes = 500_000L, nowMs = clock)
        est.setPaused(true, nowMs = clock)
        clock += 180_000L
        est.setPaused(false, nowMs = clock)
        // Paused time must not expire the segment EMA.
        assertEquals(4500, est.estimateKbps(clock))

        est.reset()
        assertEquals(0, est.estimateKbps(clock))
        // Without a segment sample, 400k bytes over 4 active seconds give 800 kbps.
        est.onBytesTransferred(bytes = 400_000L, nowMs = clock)
        est.setPaused(true, nowMs = clock + 2_000L)
        est.setPaused(false, nowMs = clock + 182_000L)
        assertEquals(800, est.estimateKbps(clock + 184_000L))
    }

    @Test
    fun `vod track store persists per-series and per-item choices, normalizes ISO codes, and bounds LRU`() {
        val dir = Files.createTempDirectory("dialbird_vod_tracks").toFile()
        try {
            val file = dir.resolve(VodTrackPreferenceStore.FILE_NAME)
            val store = VodTrackPreferenceStore(file)
            val jfSeries = VodTrackScope.jellyfinKey(itemId = "ep_101", seriesId = "show_55")!!
            assertEquals("jf_series:show_55", jfSeries)
            assertEquals("catchup:ch_espn:sportscenter live", VodTrackScope.catchupKey("ch_espn", "SportsCenter   Live"))

            val esAudio = MediaTrackOption(
                groupIndex = 0,
                trackIndex = 1,
                label = "Español (AC3 5.1)",
                language = "spa",
                isSelected = false,
                trackType = C.TRACK_TYPE_AUDIO,
                rawLabel = "Spanish",
                channelCount = 6,
                mimeType = "audio/ac3",
            )
            store.saveAudio(jfSeries, esAudio, nowMs = 1_000L)
            store.saveSubtitle(jfSeries, null, nowMs = 2_000L) // Explicit OFF!

            // Reload from disk with a brand-new instance.
            val reloaded = VodTrackPreferenceStore(file)
            val saved = reloaded.get(jfSeries, nowMs = 3_000L)
            assertNotNull(saved)
            assertEquals(SavedSubtitleMode.OFF, saved?.subtitleMode)

            val trackEn = MediaTrackOption(0, 0, "English", "eng", isSelected = true, trackType = C.TRACK_TYPE_AUDIO, rawLabel = "English", channelCount = 2)
            val trackEs = MediaTrackOption(0, 1, "Spanish (Surround)", "es-419", isSelected = false, trackType = C.TRACK_TYPE_AUDIO, rawLabel = "Spanish", channelCount = 6, mimeType = "audio/ac3")
            val matchedAudio = VodTrackMatcher.matchAudioTrack(listOf(trackEn, trackEs), saved?.audio, globalPreferredLang = "en")
            assertEquals(trackEs, matchedAudio)

            val subTrack = MediaTrackOption(1, 0, "English CC", "en", isSelected = true, trackType = C.TRACK_TYPE_TEXT)
            assertEquals(
                SubtitleApplyDecision.TurnOff,
                VodTrackMatcher.resolveSubtitleDecision(listOf(subTrack), saved, globalPreferredSubtitleLang = "en"),
            )
            assertFalse(
                VodTrackMatcher.isSubtitlePreferenceSatisfied(
                    options = listOf(MediaTrackOption(1, 0, "French", "fra", isSelected = true, trackType = C.TRACK_TYPE_TEXT)),
                    savedPref = saved?.copy(subtitleMode = SavedSubtitleMode.SELECTED, subtitle = saved.audio?.copy(language = "eng")),
                    globalPreferredSubtitleLang = "en",
                )
            )

            val missing = saved?.copy(subtitleMode = SavedSubtitleMode.SELECTED, subtitle = saved.audio?.copy(language = "es"))
            assertEquals(SubtitleApplyDecision.TurnOff, VodTrackMatcher.resolveSubtitleDecision(listOf(subTrack), missing, "off"))
            assertFalse(VodTrackMatcher.isSubtitlePreferenceSatisfied(listOf(subTrack), missing, "off"))
            assertTrue(VodTrackMatcher.isSubtitlePreferenceSatisfied(listOf(subTrack.copy(isSelected = false)), missing, "off"))

            // Verify LRU eviction strictly bounds entries to MAX_ENTRIES = 500.
            for (i in 0..520) {
                store.saveAudio("jf_item:item_$i", trackEn, nowMs = 10_000L + i)
            }
            assertNull(store.get("jf_item:item_0", nowMs = 20_000L))
            assertNotNull(store.get("jf_item:item_520", nowMs = 20_000L))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `guide auto preview policy supports guide grid and channel lists while gating compact grid, keyboard, and reorder`() {
        assertEquals(750L, GuideAutoPreviewPolicy.DWELL_DELAY_MS)
        assertEquals(
            "ch_202",
            GuideAutoPreviewPolicy.dwellTargetChannelId(
                focusedChannelId = "ch_202",
                currentPreviewChannelId = "ch_101",
                previewInGuideEnabled = true,
                autoPreviewOnScrollEnabled = true,
                isGridMode = true,
                isPhoneCompact = false,
                isCastActive = false,
                isSinglePlayerOpen = false,
                isHostForeground = true,
            )
        )
        assertNull(
            GuideAutoPreviewPolicy.dwellTargetChannelId(
                focusedChannelId = "ch_202",
                currentPreviewChannelId = "ch_202",
                previewInGuideEnabled = true,
                autoPreviewOnScrollEnabled = true,
                isGridMode = true,
                isPhoneCompact = false,
                isCastActive = false,
                isSinglePlayerOpen = false,
                isHostForeground = true,
            )
        )
        // 2D time-grid stays disabled on compact phones, while 1D channel lists (isGridMode = false) allow preview.
        assertNull(
            GuideAutoPreviewPolicy.dwellTargetChannelId(
                focusedChannelId = "ch_202",
                currentPreviewChannelId = null,
                previewInGuideEnabled = true,
                autoPreviewOnScrollEnabled = true,
                isGridMode = true,
                isPhoneCompact = true,
                isCastActive = false,
                isSinglePlayerOpen = false,
                isHostForeground = true,
            )
        )
        assertEquals(
            "ch_202",
            GuideAutoPreviewPolicy.dwellTargetChannelId(
                focusedChannelId = "ch_202",
                currentPreviewChannelId = null,
                previewInGuideEnabled = true,
                autoPreviewOnScrollEnabled = true,
                isGridMode = false,
                isPhoneCompact = false,
                isCastActive = false,
                isSinglePlayerOpen = false,
                isHostForeground = true,
            )
        )
        assertEquals(
            "ch_202",
            GuideAutoPreviewPolicy.dwellTargetChannelId(
                focusedChannelId = "ch_202",
                currentPreviewChannelId = null,
                previewInGuideEnabled = true,
                autoPreviewOnScrollEnabled = true,
                surfaceMode = GuideAutoPreviewPolicy.PreviewSurfaceMode.CHANNEL_LIST,
                isPhoneCompact = true,
                isCompactKeyboardOpen = false,
                isCastActive = false,
                isSinglePlayerOpen = false,
                isHostForeground = true,
            )
        )
        assertNull(
            GuideAutoPreviewPolicy.dwellTargetChannelId(
                focusedChannelId = "ch_202",
                currentPreviewChannelId = null,
                previewInGuideEnabled = true,
                autoPreviewOnScrollEnabled = true,
                surfaceMode = GuideAutoPreviewPolicy.PreviewSurfaceMode.CHANNEL_LIST,
                isPhoneCompact = true,
                isCompactKeyboardOpen = true,
                isCastActive = false,
                isSinglePlayerOpen = false,
                isHostForeground = true,
            )
        )
        assertNull(
            GuideAutoPreviewPolicy.dwellTargetChannelId(
                focusedChannelId = "ch_202",
                currentPreviewChannelId = null,
                previewInGuideEnabled = true,
                autoPreviewOnScrollEnabled = true,
                surfaceMode = GuideAutoPreviewPolicy.PreviewSurfaceMode.CHANNEL_LIST,
                isPhoneCompact = false,
                isReorderMode = true,
                isCastActive = false,
                isSinglePlayerOpen = false,
                isHostForeground = true,
            )
        )
        assertTrue(
            GuideAutoPreviewPolicy.shouldPinSpotlightHeaderPermanently(
                isPhoneCompact = false,
                previewInGuideEnabled = true,
                autoPreviewOnScrollEnabled = true,
            )
        )
        assertFalse(
            GuideAutoPreviewPolicy.shouldPinSpotlightHeaderPermanently(
                isPhoneCompact = true,
                previewInGuideEnabled = true,
                autoPreviewOnScrollEnabled = true,
            )
        )
        assertTrue(
            GuideAutoPreviewPolicy.shouldPinPreviewBannerPermanently(
                surfaceMode = GuideAutoPreviewPolicy.PreviewSurfaceMode.CHANNEL_LIST,
                isPhoneCompact = true,
                previewInGuideEnabled = true,
                autoPreviewOnScrollEnabled = true,
                isCompactKeyboardOpen = false,
                isReorderMode = false,
            )
        )
        assertFalse(
            GuideAutoPreviewPolicy.shouldPinPreviewBannerPermanently(
                surfaceMode = GuideAutoPreviewPolicy.PreviewSurfaceMode.CHANNEL_LIST,
                isPhoneCompact = false,
                previewInGuideEnabled = true,
                autoPreviewOnScrollEnabled = true,
                isReorderMode = true,
            )
        )
        assertFalse(
            GuideAutoPreviewPolicy.shouldPinPreviewBannerPermanently(
                surfaceMode = GuideAutoPreviewPolicy.PreviewSurfaceMode.CHANNEL_LIST,
                isPhoneCompact = true,
                previewInGuideEnabled = true,
                autoPreviewOnScrollEnabled = true,
                isCompactKeyboardOpen = true,
            )
        )
        assertFalse(
            GuideAutoPreviewPolicy.shouldPinSpotlightHeaderPermanently(
                isPhoneCompact = false,
                previewInGuideEnabled = true,
                autoPreviewOnScrollEnabled = true,
                isCastActive = true,
            )
        )
        assertFalse(
            GuideAutoPreviewPolicy.shouldPinPreviewBannerPermanently(
                surfaceMode = GuideAutoPreviewPolicy.PreviewSurfaceMode.CHANNEL_LIST,
                isPhoneCompact = false,
                previewInGuideEnabled = true,
                autoPreviewOnScrollEnabled = true,
                isCastActive = true,
            )
        )
        assertNull(
            GuideAutoPreviewPolicy.dwellTargetChannelId(
                focusedChannelId = "ch_202",
                currentPreviewChannelId = null,
                previewInGuideEnabled = true,
                autoPreviewOnScrollEnabled = true,
                surfaceMode = GuideAutoPreviewPolicy.PreviewSurfaceMode.CHANNEL_LIST,
                isPhoneCompact = false,
                isCastActive = false,
                isSinglePlayerOpen = false,
                isHostForeground = false,
            )
        )
    }

    // ==================== PHASE 3: TIER-1 COMPETITOR FOLD-INS ====================

    @Test
    fun `up next playback policy picks next completed catchup program and gates countdown`() {
        assertEquals(10, UpNextPlaybackPolicy.COUNTDOWN_SEC)
        assertTrue(
            UpNextPlaybackPolicy.shouldStartEpisodeCountdown(
                autoPlayNextEpisodeEnabled = true,
                isVodOrJellyfinTarget = true,
                hasNextEpisode = true,
                isHostForeground = true,
                isSinglePlayerOpen = true,
            )
        )
        assertFalse(
            UpNextPlaybackPolicy.shouldStartEpisodeCountdown(
                autoPlayNextEpisodeEnabled = false,
                isVodOrJellyfinTarget = true,
                hasNextEpisode = true,
                isHostForeground = true,
                isSinglePlayerOpen = true,
            )
        )

        val current = EpgProgramEntity(sourceId = "s1", tvgIdLower = "espn", startEpochSec = 1000L, endEpochSec = 2000L, title = "Show 1")
        val nextCompleted = EpgProgramEntity(sourceId = "s1", tvgIdLower = "espn", startEpochSec = 2000L, endEpochSec = 3000L, title = "Show 2")
        val ongoingFuture = EpgProgramEntity(sourceId = "s1", tvgIdLower = "espn", startEpochSec = 3000L, endEpochSec = 4500L, title = "Show 3")
        val chosen = UpNextPlaybackPolicy.findNextCatchupProgram(
            channelPrograms = listOf(ongoingFuture, nextCompleted, current),
            current = current,
            nowEpochSec = 3600L,
            isCatchupAvailable = { true },
        )
        assertEquals(nextCompleted, chosen)
    }

    @Test
    fun `broadcast loudness DSP lifts quiet dialogue and limits hot peaks across modes`() {
        val processor = BroadcastLoudnessAudioProcessor(modeProvider = { BroadcastLoudnessMode.NIGHT })
        val outFmt = processor.configure(AudioProcessor.AudioFormat(48_000, 2, C.ENCODING_PCM_16BIT))
        assertEquals(2, outFmt.channelCount)
        processor.flush()

        // Quiet -24 dBFS 1 kHz sine wave should gain measurable RMS level in NIGHT mode.
        val quietSamples = FloatArray(480) { i ->
            (0.06f * sin(2.0 * PI * 1000.0 * i / 48_000.0)).toFloat()
        }
        val state = BroadcastLoudnessDsp.ProcessorState()
        val boosted = FloatArray(quietSamples.size)
        val scratch = FloatArray(2)
        for (i in quietSamples.indices) {
            scratch[0] = quietSamples[i]
            scratch[1] = quietSamples[i]
            BroadcastLoudnessDsp.processFrame(scratch, 2, 48_000, BroadcastLoudnessMode.NIGHT, state)
            boosted[i] = scratch[0]
        }
        val inRms = sqrt(quietSamples.map { it * it }.average())
        val outRms = sqrt(boosted.map { it * it }.average())
        assertTrue("Expected loudness lift ($outRms vs $inRms)", outRms > inRms * 1.4)

        // Hot peak should stay cleanly bounded within [-1.0, 1.0].
        val hotState = BroadcastLoudnessDsp.ProcessorState()
        val hot = floatArrayOf(0.98f, -0.98f)
        repeat(64) {
            BroadcastLoudnessDsp.processFrame(hot, 2, 48_000, BroadcastLoudnessMode.NIGHT, hotState)
            assertTrue(abs(hot[0]) <= 1.0f && abs(hot[1]) <= 1.0f)
            hot[0] = 0.98f
            hot[1] = -0.98f
        }

        // PCM 16-bit buffer integration check through BroadcastLoudnessAudioProcessor.
        val pcmIn = ByteBuffer.allocate(quietSamples.size * 4).order(ByteOrder.nativeOrder())
        val pcmInShorts = ShortArray(quietSamples.size)
        for (i in quietSamples.indices) {
            val s = (quietSamples[i] * 32767f).toInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
            pcmInShorts[i] = s
            pcmIn.putShort(s)
            pcmIn.putShort(s)
        }
        pcmIn.flip()
        processor.queueInput(pcmIn)
        val pcmOut = processor.output.order(ByteOrder.nativeOrder())
        assertEquals(quietSamples.size * 4, pcmOut.remaining())
        val pcmOutShorts = ShortArray(quietSamples.size)
        for (i in quietSamples.indices) {
            pcmOutShorts[i] = pcmOut.short
            pcmOut.short // right channel
        }
        val pcmInRms = sqrt(pcmInShorts.map { it.toDouble() * it.toDouble() }.average())
        val pcmOutRms = sqrt(pcmOutShorts.map { it.toDouble() * it.toDouble() }.average())
        assertTrue("Expected PCM-16 loudness lift ($pcmOutRms vs $pcmInRms)", pcmOutRms > pcmInRms * 1.4)
    }

    @Test
    fun `cueless MKV seek index interpolates clusters and locates 1F43B675 marker`() {
        val index = CuelessMkvSeekPolicy.BoundedSeekIndex()
        index.recordCluster(timeUs = 10_000_000L, byteOffset = 1_000_000L)
        index.recordCluster(timeUs = 20_000_000L, byteOffset = 2_000_000L)

        assertEquals(
            1_500_000L,
            index.estimateByteOffset(
                targetTimeUs = 15_000_000L,
                durationUs = 60_000_000L,
                dataStartOffset = 500_000L,
                totalLengthBytes = 6_000_000L,
            )
        )

        val payload = byteArrayOf(0x00, 0x11, 0x1F, 0x43, 0xB6.toByte(), 0x75, 0x0A)
        assertEquals(2, CuelessMkvSeekPolicy.findClusterMarkerIndex(payload, payload.size))
        assertEquals(-1, CuelessMkvSeekPolicy.findClusterMarkerIndex(byteArrayOf(1, 2, 3, 4), 4))
    }

    @Test
    fun `channel quality peer policy ranks 4K to FHD to HD and leaves Dispatcharr without backup empty`() {
        val hd = ChannelEntity(channelId = "c_hd", sourceId = "s_xt", streamRef = "http://ex/hd", title = "ESPN HD", canonicalKey = "espn")
        val fhd = ChannelEntity(channelId = "c_fhd", sourceId = "s_xt", streamRef = "http://ex/fhd", title = "ESPN FHD", canonicalKey = "espn")
        val uhd = ChannelEntity(channelId = "c_4k", sourceId = "s_xt", streamRef = "http://ex/4k", title = "ESPN 4K 60FPS", canonicalKey = "espn")
        val sourceTypes = mapOf("s_xt" to SourceType.XTREAM.name, "s_dsp" to SourceType.DISPATCHARR.name)

        val (options, activeIdx) = ChannelQualityPeerPolicy.buildLiveFeedOptions(
            current = fhd,
            sameKeyPeers = listOf(hd, fhd, uhd),
            sameTitlePeers = emptyList(),
            explicitBackup = null,
            sourceTypeBySourceId = sourceTypes,
            healthTiers = emptyMap(),
            verifiedStats = mapOf("c_4k" to VerifiedStreamStats(3840, 2160, 60, "HDR10", uhd.title.hashCode(), 100L)),
            allowsChannel = { true },
        )
        assertEquals(listOf("c_4k", "c_fhd", "c_hd"), options.map { it.channelId })
        assertEquals(1, activeIdx)
        assertEquals("4K · 60fps", options[0].badge)

        val dspChannel = ChannelEntity(channelId = "c_dsp", sourceId = "s_dsp", streamRef = "http://192.168.1.50:9191/1", title = "ESPN HD", canonicalKey = "espn")
        val (dspNoBackup, _) = ChannelQualityPeerPolicy.buildLiveFeedOptions(
            current = dspChannel,
            sameKeyPeers = listOf(hd, fhd, dspChannel),
            sameTitlePeers = emptyList(),
            explicitBackup = null,
            sourceTypeBySourceId = sourceTypes,
            healthTiers = emptyMap(),
            verifiedStats = emptyMap(),
            allowsChannel = { true },
        )
        assertTrue(dspNoBackup.isEmpty())
    }

    @Test
    fun `afr scope, calm work gate, and backup v8 playback settings round-trip accurately`() {
        assertTrue(AfrScope.ALL.appliesTo(isLiveStream = true))
        assertTrue(AfrScope.ALL.appliesTo(isLiveStream = false))
        assertTrue(AfrScope.VOD_ONLY.appliesTo(isLiveStream = false))
        assertFalse(AfrScope.VOD_ONLY.appliesTo(isLiveStream = true))
        assertTrue(AfrScope.LIVE_ONLY.appliesTo(isLiveStream = true))
        assertFalse(AfrScope.LIVE_ONLY.appliesTo(isLiveStream = false))

        CalmWorkGate.resetForTest()
        CalmWorkGate.recordUserInput(10_000L)
        assertFalse(CalmWorkGate.isCalm(nowUptimeMs = 11_000L))
        assertTrue(CalmWorkGate.shouldWait(nowUptimeMs = 11_000L, waitedMs = 1_000L))
        assertFalse(CalmWorkGate.shouldWait(nowUptimeMs = 11_000L, waitedMs = CalmWorkGate.MAX_PAUSE_MS))
        assertTrue(CalmWorkGate.isCalm(nowUptimeMs = 13_000L))

        val settings = BackupPlaybackSettings(
            autoPreviewInGuide = true,
            afrScope = AfrScope.VOD_ONLY.name,
            broadcastLoudnessMode = BroadcastLoudnessMode.SPEECH.name,
            autoPlayNextEpisode = false,
            preferredVodAudioLang = "es",
            preferredVodSubtitleLang = "off",
        )
        val json = ConfigBackupCodec.exportJson(
            sources = emptyList(),
            secretProvider = InMemorySecretStore(),
            favoriteIds = emptyList(),
            groupPrefs = emptyList(),
            myTeams = emptyList(),
            settings = settings,
            includeCredentials = false,
        )
        val parsed = ConfigBackupCodec.decodeJson(json)
        assertTrue(parsed.settings.autoPreviewInGuide)
        assertEquals(AfrScope.VOD_ONLY.name, parsed.settings.afrScope)
        assertEquals(BroadcastLoudnessMode.SPEECH.name, parsed.settings.broadcastLoudnessMode)
        assertFalse(parsed.settings.autoPlayNextEpisode)
        assertEquals("es", parsed.settings.preferredVodAudioLang)
        assertEquals("off", parsed.settings.preferredVodSubtitleLang)
    }
}
