package com.dialbird.app.vm

import com.dialbird.app.ActivePlaybackTarget
import com.dialbird.app.MainUiState
import com.dialbird.app.closeDatabaseAfterWork
import com.dialbird.app.data.config.CaptionStylePrefs
import com.dialbird.app.data.config.InMemoryPreferencesStore
import com.dialbird.app.data.config.InMemorySecretStore
import com.dialbird.app.data.config.ParentRules
import com.dialbird.app.data.config.TmdbConfig
import com.dialbird.app.data.config.TmdbSecretStore
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.ChannelPrefEntity
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.PlaybackProgressEntity
import com.dialbird.app.data.ingest.IptvHttpClient
import com.dialbird.app.jellyfin.JellyfinItem
import com.dialbird.app.newDaemonSingleThreadDispatcher
import com.dialbird.app.player.PlaybackErrorCode
import com.dialbird.app.player.PlaybackFailureCategory
import com.dialbird.app.player.PlaybackRecoveryAction
import com.dialbird.app.player.PlaybackRouteSummary
import com.dialbird.app.player.PlaybackRouteTier
import com.dialbird.app.player.StreamDiagnosticsSnapshot
import com.dialbird.app.plex.PlexMediaItem
import com.dialbird.app.recording.Recording
import com.dialbird.app.shutdownForTest
import com.dialbird.app.vm.core.KeyTokenStrings
import com.dialbird.app.vm.core.UiStateAccess
import com.dialbird.app.vod.VodCatalogItem
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class G03PlaybackDiagnosticsLogTest {

    private class CountingUi(initial: MainUiState = MainUiState()) : UiStateAccess {
        val flow = MutableStateFlow(initial)
        val updateCount = AtomicInteger(0)
        override val value: MainUiState get() = flow.value
        override fun update(transform: (MainUiState) -> MainUiState) {
            updateCount.incrementAndGet()
            flow.update(transform)
        }
    }

    private class FakeTmdbSecrets : TmdbSecretStore {
        private var cfg = TmdbConfig()
        override fun getTmdbConfig(): TmdbConfig = cfg
        override fun setTmdbConfig(config: TmdbConfig) { cfg = config }
        override fun clearTmdbConfig() { cfg = TmdbConfig() }
    }

    private class FakeUxHost : UxPersonalizationHost {
        override val activeTarget: ActivePlaybackTarget? = null
        override fun isHostForeground(): Boolean = true
        override fun allowsChannelWithPrefs(
            channel: ChannelEntity,
            rules: ParentRules,
            channelPrefs: Map<String, ChannelPrefEntity>,
        ): Boolean = true
        override fun resolveDisplayChannelTitle(channel: ChannelEntity, state: MainUiState): String = channel.title
        override fun resolveAuthoritativeChannel(channel: ChannelEntity): ChannelEntity = channel
        override suspend fun scheduleFollowedProgrammeRecording(
            channel: ChannelEntity,
            title: String,
            startEpochSec: Long,
            endEpochSec: Long,
        ): Boolean = false
        override fun canAccessRecording(recording: Recording): Boolean = true
        override fun resolveVodCategoryName(item: VodCatalogItem, state: MainUiState): String = item.categoryName
        override fun resolveJellyfinViewName(item: JellyfinItem, state: MainUiState): String = item.libraryViewName
        override fun openPlexPlayback(item: PlexMediaItem, startOver: Boolean) = Unit
        override fun openJellyfinPlayback(item: JellyfinItem, startOver: Boolean) = Unit
        override fun openContinueWatchingItem(item: PlaybackProgressEntity, startOver: Boolean) = Unit
        override fun captureCurrentDiagnostics(slotIndex: Int): StreamDiagnosticsSnapshot? = StreamDiagnosticsSnapshot.EMPTY
        override fun getVodCaptionOffsetMs(scopeKey: String): Int? = null
        override fun saveVodCaptionOffsetMs(scopeKey: String, offsetMs: Int) = Unit
        override fun updateCaptionOffsetMs(offsetMs: Long) = Unit
        override fun activeVodCaptionScopeKey(): String? = null
        override fun readGlobalCaptionStyle(): CaptionStylePrefs = CaptionStylePrefs()
    }

    @Test
    fun boundedRingCap_andConsecutiveRepeatCollapsing() {
        val log = PlaybackDiagnosticsLog(maxEvents = 64)

        // Record 80 distinct events -> capped at 64, keeping the latest 64 in order.
        for (i in 1..80) {
            log.recordRecoveryEvent(
                sessionId = "sess-cap",
                selectionRevision = i.toLong(),
                action = PlaybackRecoveryAction.STALL_RECONNECT,
                detailCode = "ev-$i",
                timestampMs = 1_700_000_000_000L + i * 1_000L,
            )
        }
        val capped = log.state.value.recoveryEvents
        assertEquals(64, capped.size, "Ring buffer must stay strictly capped at 64 events")
        assertEquals("ev-17", capped.first().detailCode)
        assertEquals("ev-80", capped.last().detailCode)

        // Clear and test consecutive repeat collapsing vs non-identical interleaving.
        log.clear()
        assertTrue(log.state.value.recoveryEvents.isEmpty())

        for (step in 1..5) {
            log.recordRecoveryEvent(
                sessionId = "sess-collapse",
                selectionRevision = 2L,
                action = PlaybackRecoveryAction.TUNER_RELEASE_WAIT,
                detailCode = "tuner_busy",
                timestampMs = 1_700_000_000_000L + step * 500L,
            )
        }
        log.recordRecoveryEvent(
            sessionId = "sess-collapse",
            selectionRevision = 2L,
            action = PlaybackRecoveryAction.TRANSCODE_FALLBACK,
            detailCode = "codec_fail",
            timestampMs = 1_700_000_005_000L,
        )
        log.recordRecoveryEvent(
            sessionId = "sess-collapse",
            selectionRevision = 2L,
            action = PlaybackRecoveryAction.TUNER_RELEASE_WAIT,
            detailCode = "tuner_busy",
            timestampMs = 1_700_000_006_000L,
        )

        val events = log.state.value.recoveryEvents
        assertEquals(3, events.size, "Consecutive identical events collapse; non-consecutive do not merge")
        assertEquals(5, events[0].repeatCount)
        assertEquals(1_700_000_002_500L, events[0].timestampMs)
        assertEquals(PlaybackRecoveryAction.TRANSCODE_FALLBACK, events[1].action)
        assertEquals(1, events[1].repeatCount)
        assertEquals(PlaybackRecoveryAction.TUNER_RELEASE_WAIT, events[2].action)
        assertEquals(1, events[2].repeatCount)
    }

    @Test
    fun viewerExplanation_distinguishesConversionRequestedBeforeConfirmation_andConfirmedCodecsAfterward() {
        val log = PlaybackDiagnosticsLog()

        // Before decoder confirms: MUST say "Conversion requested." and NEVER claim "Video converted".
        log.updateRouteSummary(
            PlaybackRouteSummary(
                sessionId = "sess-conv",
                selectionRevision = 1L,
                providerKind = "Jellyfin",
                routeTier = PlaybackRouteTier.LAN_HTTP,
                requestedMethod = "TRANSCODE",
                confirmedMethod = "",
                requestedVideoCodec = "h264",
                confirmedVideoCodec = "",
                confirmedAudioCodec = "",
                conversionReason = "audio_unsupported",
                unavailableSubtitleNote = "French subtitles unavailable offline",
            ),
        )
        val unconfirmed = log.state.value.viewerExplanation
        assertTrue(unconfirmed.contains("Conversion requested."), "Expected unconfirmed request text: $unconfirmed")
        assertFalse(unconfirmed.contains("Video converted"), "Must not claim conversion succeeded before confirmation: $unconfirmed")
        assertTrue(unconfirmed.contains("French subtitles unavailable offline"))

        // After decoder confirms transcode codecs:
        log.updateRouteSummary(
            PlaybackRouteSummary(
                sessionId = "sess-conv",
                selectionRevision = 1L,
                providerKind = "Jellyfin",
                routeTier = PlaybackRouteTier.LAN_HTTP,
                requestedMethod = "TRANSCODE",
                confirmedMethod = "TRANSCODE",
                requestedVideoCodec = "h264",
                confirmedVideoCodec = "h264",
                confirmedAudioCodec = "aac",
                conversionReason = "audio_unsupported",
            ),
        )
        val confirmed = log.state.value.viewerExplanation
        assertTrue(confirmed.contains("Video converted (h264)"), "Expected confirmed video codec: $confirmed")
        assertTrue(confirmed.contains("Audio converted (aac)"), "Expected confirmed audio codec: $confirmed")
        assertFalse(confirmed.contains("Conversion requested"))

        // Direct play / copied video stream:
        log.updateRouteSummary(
            PlaybackRouteSummary(
                sessionId = "sess-direct",
                selectionRevision = 2L,
                providerKind = "Jellyfin",
                routeTier = PlaybackRouteTier.LAN_HTTP,
                requestedMethod = "DIRECT_PLAY",
                confirmedMethod = "DIRECT_PLAY",
                confirmedAudioCodec = "aac",
                conversionReason = "audio_unsupported",
            ),
        )
        val directText = log.state.value.viewerExplanation
        assertTrue(directText.contains("Video unchanged."), "Expected unchanged video note: $directText")
        assertTrue(directText.contains("Audio converted (aac)."))
    }

    @Test
    fun supportExport_distinguishesP02P06T03_redactsSensitiveMarkers_doesNotChurnMainUiState_andClearsOnProfileSwitch() = runBlocking {
        val db = DialbirdDatabase.buildJvmInMemoryDatabase()
        val (mainExec, mainDisp) = newDaemonSingleThreadDispatcher("g03-main")
        val (ioExec, ioDisp) = newDaemonSingleThreadDispatcher("g03-io")
        val scope = CoroutineScope(SupervisorJob() + mainDisp)
        val okClient = OkHttpClient.Builder().build()
        val clock = AtomicLong(1_767_100_000_000L)
        val ui = CountingUi()
        val controller = UxPersonalizationAndDiagnosticsController(
            parent = scope,
            ui = ui,
            prefs = InMemoryPreferencesStore(),
            dbProvider = { db },
            secretStore = InMemorySecretStore(),
            tmdbSecretStore = FakeTmdbSecrets(),
            httpClient = IptvHttpClient(okClient),
            host = FakeUxHost(),
            toasts = ToastController(scope, mainDisp),
            strings = KeyTokenStrings,
            ioDispatcher = ioDisp,
            mainImmediate = mainDisp,
            defaultDispatcher = ioDisp,
            nowMs = { clock.incrementAndGet() },
        )
        try {
            controller.reloadUxAndProfilePrefs("profile-a")
            val updatesBeforeDiag = ui.updateCount.get()

            // P02 + P06 + T03 combined controlled diagnostics sequence.
            controller.updateRouteSummary(
                PlaybackRouteSummary(
                    sessionId = "sess-p02-p06-t03",
                    selectionRevision = 4L,
                    providerKind = "Jellyfin",
                    routeTier = PlaybackRouteTier.LAN_HTTP,
                    requestedMethod = "TRANSCODE",
                    confirmedMethod = "COPY",
                    requestedVideoCodec = "h264",
                    confirmedVideoCodec = "hevc",
                    confirmedAudioCodec = "aac",
                    activeTrackSummary = "audio=eng(aac) sub=off",
                    conversionReason = "video_copy_rejected",
                    confirmedPositionMs = 120_000L,
                    pendingSeekPositionMs = 480_000L,
                    lastAckProgressMs = 115_000L,
                    pendingOutboxState = "PENDING",
                    tunerWaitActive = true,
                    unavailableSubtitleNote = "French subtitles unavailable offline",
                ),
            )
            repeat(3) { idx ->
                controller.recordRecoveryEvent(
                    sessionId = "sess-p02-p06-t03",
                    selectionRevision = 4L,
                    action = PlaybackRecoveryAction.TUNER_RELEASE_WAIT,
                    detailCode = "tuner_busy",
                    timestampMs = 1_767_100_001_000L + idx * 1_000L,
                )
            }
            controller.recordRecoveryEvent(
                sessionId = "sess-p02-p06-t03",
                selectionRevision = 4L,
                action = PlaybackRecoveryAction.TRANSCODE_FALLBACK,
                detailCode = "video_codec_copy_rejected",
                timestampMs = 1_767_100_005_000L,
            )

            // Updating route summary / recovery events MUST NOT churn MainUiState!
            assertEquals(
                updatesBeforeDiag,
                ui.updateCount.get(),
                "PlaybackDiagnosticsLog updates must publish on dedicated StateFlow without churning MainUiState",
            )

            val viewerText = controller.playbackDiagnosticsFlow.value.viewerExplanation
            assertTrue(viewerText.contains("Waiting for previous tuner"), "Expected T03 tuner wait note: $viewerText")
            assertTrue(viewerText.contains("Seek awaiting confirmation"), "Expected P06 unconfirmed seek note: $viewerText")

            val headerSensitiveExport = controller.buildRedactedSupportExport(
                snapshot = StreamDiagnosticsSnapshot.EMPTY.copy(
                    videoWidth = 1920,
                    videoHeight = 1080,
                    frameRate = 23.976f,
                    videoCodec = "hevc",
                    videoMime = "video/hevc",
                    audioMime = "audio/mp4a-latm",
                    decoderMode = "c2.qti.hevc.decoder",
                ),
                category = PlaybackFailureCategory.DECODER,
                errorCode = PlaybackErrorCode.CODEC_EXHAUSTED,
                httpStatusCode = 503,
                errorSummary = "X-Plex-Token: SuperSecretPlexTok99 | MediaBrowser Client=\"Dialbird\", Token=\"plexTokSecret11\"",
            )
            assertFalse(headerSensitiveExport.contains("SuperSecretPlexTok99"), headerSensitiveExport)
            assertFalse(headerSensitiveExport.contains("plexTokSecret11"), headerSensitiveExport)

            val syntheticSensitiveSummary =
                "url=https://nas.example.invalid:8096/Videos/1/stream.mkv?api_key=url-secret-888&sig=LEAKED_SECRET | " +
                    "win=\"D:\\Movies\\PrivateFamilyFilm.mkv\" | " +
                    "posix=/mnt/usb/PrivateFilm.mkv | " +
                    "file=file:///Volumes/MyDrive/SecretVideo.mkv | " +
                    "saf=content://com.android.externalstorage.documents/tree/primary%3AMovies | " +
                    "household_id=hh-999111 | " +
                    "media_title=TopSecretHomeMovie | " +
                    "lan=http://192.168.1.50:32400/library/parts/1/file.mkv?X-Plex-Token=plexQuery55"

            val export = controller.buildRedactedSupportExport(
                snapshot = StreamDiagnosticsSnapshot.EMPTY.copy(
                    videoWidth = 1920,
                    videoHeight = 1080,
                    frameRate = 23.976f,
                    videoCodec = "hevc",
                    videoMime = "video/hevc",
                    audioMime = "audio/mp4a-latm",
                    decoderMode = "c2.qti.hevc.decoder",
                ),
                category = PlaybackFailureCategory.DECODER,
                errorCode = PlaybackErrorCode.CODEC_EXHAUSTED,
                httpStatusCode = 503,
                errorSummary = syntheticSensitiveSummary,
            )

            // Every synthetic secret, URL, private IP/host, file path, title, and household ID MUST be scrubbed!
            val forbiddenMarkers = listOf(
                "url-secret-888",
                "LEAKED_SECRET",
                "plexQuery55",
                "nas.example.invalid",
                "192.168.1.50",
                "PrivateFamilyFilm",
                "PrivateFilm",
                "SecretVideo",
                "MyDrive",
                "externalstorage.documents",
                "hh-999111",
                "TopSecretHomeMovie",
            )
            for (marker in forbiddenMarkers) {
                assertFalse(export.contains(marker), "Sensitive marker leaked in support export ($marker):\n$export")
            }

            // P02 (copied video vs requested transcode), P06 (unconfirmed seek), and T03 (busy tuner) MUST be distinguishable!
            assertTrue(export.contains("PlanRequested: TRANSCODE (video=h264)"), export)
            assertTrue(export.contains("PlanConfirmed: COPY (video=hevc, audio=aac)"), export)
            assertTrue(export.contains("ConfirmedPositionMs: 120000"), export)
            assertTrue(export.contains("PendingSeekPositionMs: 480000 (unconfirmed)"), export)
            assertTrue(export.contains("LastAckProgressMs: 115000"), export)
            assertTrue(export.contains("OutboxState: PENDING"), export)
            assertTrue(export.contains("TunerWait: ACTIVE"), export)
            assertTrue(export.contains("TUNER_RELEASE_WAIT(tuner_busy) x3"), export)
            assertTrue(export.contains("TRANSCODE_FALLBACK(video_codec_copy_rejected)"), export)
            assertTrue(export.contains("c2.qti.hevc.decoder"), export)

            // Profile switch automatically clears active playback diagnostics.
            assertNotNull(controller.playbackDiagnosticsFlow.value.routeSummary)
            controller.reloadUxAndProfilePrefs("profile-b")
            assertNull(controller.playbackDiagnosticsFlow.value.routeSummary)
            assertEquals("", controller.playbackDiagnosticsFlow.value.viewerExplanation)
            assertTrue(controller.playbackDiagnosticsFlow.value.recoveryEvents.isEmpty())
        } finally {
            try {
                closeDatabaseAfterWork(
                    scope = scope,
                    db = db,
                    onBeforeJoin = { controller.onCleared() },
                )
            } finally {
                okClient.shutdownForTest()
                mainDisp.close()
                ioDisp.close()
                mainExec.shutdownNow()
                ioExec.shutdownNow()
            }
        }
    }
}
