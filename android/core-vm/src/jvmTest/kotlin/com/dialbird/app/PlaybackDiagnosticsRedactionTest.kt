package com.dialbird.app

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
import com.dialbird.app.data.db.UserProfileEntity
import com.dialbird.app.data.ingest.IptvHttpClient
import com.dialbird.app.jellyfin.JellyfinItem
import com.dialbird.app.player.PlaybackDiagnosticsClipboardFormatter
import com.dialbird.app.player.PlaybackErrorCode
import com.dialbird.app.player.PlaybackFailureCategory
import com.dialbird.app.player.PlaybackRecoveryAction
import com.dialbird.app.player.PlaybackRecoveryEvent
import com.dialbird.app.player.PlaybackRouteSummary
import com.dialbird.app.player.PlaybackRouteTier
import com.dialbird.app.player.StreamDiagnosticsSnapshot
import com.dialbird.app.plex.PlexMediaItem
import com.dialbird.app.recording.Recording
import com.dialbird.app.vm.ToastController
import com.dialbird.app.vm.UxPersonalizationAndDiagnosticsController
import com.dialbird.app.vm.UxPersonalizationHost
import com.dialbird.app.vm.core.KeyTokenStrings
import com.dialbird.app.vm.core.UiStateAccess
import com.dialbird.app.vod.VodCatalogItem
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Adversarial G03 redaction audit and controlled P02 / P06 / T03 diagnostic export verification.
 *
 * Exercises all three production redaction & support-export entry points:
 * 1. [PlaybackDiagnosticsClipboardFormatter.formatRedactedSummary]
 * 2. [UxPersonalizationAndDiagnosticsController.buildRedactedSupportExport]
 * 3. [DialbirdStore.buildRedactedPlaybackDetailsText]
 *
 * Every synthetic token and host strictly uses CI-allowlisted test values from `ci_guards.py`.
 */
class PlaybackDiagnosticsRedactionTest {

    private class HolderUi(initial: MainUiState = MainUiState()) : UiStateAccess {
        val flow = MutableStateFlow(initial)
        override val value: MainUiState get() = flow.value
        override fun update(transform: (MainUiState) -> MainUiState) = flow.update(transform)
    }

    private class FakeTmdbSecrets : TmdbSecretStore {
        private var cfg = TmdbConfig()
        override fun getTmdbConfig(): TmdbConfig = cfg
        override fun setTmdbConfig(config: TmdbConfig) { cfg = config }
        override fun clearTmdbConfig() { cfg = TmdbConfig() }
    }

    private class FakeUxHost(
        private val diag: StreamDiagnosticsSnapshot = sampleDiag,
    ) : UxPersonalizationHost {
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
        override fun captureCurrentDiagnostics(slotIndex: Int): StreamDiagnosticsSnapshot = diag
        override fun getVodCaptionOffsetMs(scopeKey: String): Int? = null
        override fun saveVodCaptionOffsetMs(scopeKey: String, offsetMs: Int) = Unit
        override fun updateCaptionOffsetMs(offsetMs: Long) = Unit
        override fun activeVodCaptionScopeKey(): String? = null
        override fun readGlobalCaptionStyle(): CaptionStylePrefs = CaptionStylePrefs()
    }

    private data class AdversarialCase(
        val label: String,
        val injectedText: String,
        val forbiddenMarkers: List<String>,
    )

    private val adversarialCases: List<AdversarialCase> = listOf(
        AdversarialCase(
            label = "plex_query_token",
            injectedText = "Upstream rejected X-Plex-Token=SuperSecretPlexTok99 during range open",
            forbiddenMarkers = listOf("SuperSecretPlexTok99"),
        ),
        AdversarialCase(
            label = "plex_header_token",
            injectedText = "X-Plex-Token: plex-secret-token",
            forbiddenMarkers = listOf("plex-secret-token"),
        ),
        AdversarialCase(
            label = "mediabrowser_header_token",
            injectedText = "Auth failure MediaBrowser Client=\"Dialbird\", Token=\"LEAKED_SECRET\"",
            forbiddenMarkers = listOf("LEAKED_SECRET"),
        ),
        AdversarialCase(
            label = "jellyfin_api_key",
            injectedText = "HTTP 401 with api_key=TOP_SECRET on playback info",
            forbiddenMarkers = listOf("TOP_SECRET"),
        ),
        AdversarialCase(
            label = "signed_query_url_and_params",
            injectedText = "Signed URL https://example.invalid/stream.m3u8?sig=url-secret-888&token=tok-123 failed",
            forbiddenMarkers = listOf("url-secret-888", "tok-123", "example.invalid"),
        ),
        AdversarialCase(
            label = "standalone_signed_query",
            injectedText = "Query ?sig=url-secret-888&token=tok-123 expired",
            forbiddenMarkers = listOf("url-secret-888", "tok-123"),
        ),
        AdversarialCase(
            label = "bearer_service_token",
            injectedText = "Authorization: Bearer srv-tok",
            forbiddenMarkers = listOf("srv-tok"),
        ),
        AdversarialCase(
            label = "private_lan_ip_plex",
            injectedText = "Connect timeout to 192.168.1.50:32400",
            forbiddenMarkers = listOf("192.168.1.50", "32400"),
        ),
        AdversarialCase(
            label = "private_lan_ip_jellyfin",
            injectedText = "Connect refused at 192.168.0.50:8096",
            forbiddenMarkers = listOf("192.168.0.50", "8096"),
        ),
        AdversarialCase(
            label = "mdns_local_hostname",
            injectedText = "TLS handshake failed on nas-box.local",
            forbiddenMarkers = listOf("nas-box.local"),
        ),
        AdversarialCase(
            label = "plex_direct_hostname",
            injectedText = "TLS failure on 192-168-0-50.abcd1234.plex.direct",
            forbiddenMarkers = listOf("192-168-0-50.abcd1234.plex.direct", "abcd1234"),
        ),
        AdversarialCase(
            label = "windows_local_path",
            injectedText = "Failed opening C:\\Users\\PrivateUser\\Videos\\SecretMovie.mkv",
            forbiddenMarkers = listOf("PrivateUser", "SecretMovie.mkv", "SecretMovie"),
        ),
        AdversarialCase(
            label = "posix_local_path",
            injectedText = "IO error reading /mnt/nas/family/SecretMovie.mkv",
            forbiddenMarkers = listOf("/mnt/nas", "SecretMovie.mkv", "SecretMovie"),
        ),
        AdversarialCase(
            label = "android_saf_uri",
            injectedText = "Permission lost for content://com.android.externalstorage.documents/tree/primary%3AMovies/document/primary%3AMovies%2FSecretMovie.mkv",
            forbiddenMarkers = listOf("externalstorage.documents", "SecretMovie"),
        ),
        AdversarialCase(
            label = "file_uri",
            injectedText = "Local file unreadable file:///Users/alice/Movies/SecretMovie.mkv",
            forbiddenMarkers = listOf("/Users/alice", "SecretMovie"),
        ),
        AdversarialCase(
            label = "media_title_marker",
            injectedText = "Playback failed for media_title=\"Top Secret Family Film 2026\"",
            forbiddenMarkers = listOf("Top Secret Family Film 2026"),
        ),
        AdversarialCase(
            label = "household_id_marker",
            injectedText = "Sync scope household_id=\"household-uuid-987654321\" unavailable",
            forbiddenMarkers = listOf("household-uuid-987654321"),
        ),
    )

    private fun assertZeroMarkersSurvive(surface: String, caseLabel: String, output: String, forbidden: List<String>) {
        for (marker in forbidden) {
            assertFalse(
                output.contains(marker, ignoreCase = true),
                "[$surface][$caseLabel] Sensitive synthetic marker '$marker' survived redaction:\n$output",
            )
        }
    }

    @Test
    fun adversarialSyntheticMarkers_areIndividuallyAndCollectivelyScrubbedAcrossAllThreeExportSurfaces() = runBlocking {
        // 1. Direct PlaybackDiagnosticsClipboardFormatter.formatRedactedSummary audit (isolated per marker)
        for (c in adversarialCases) {
            val formatted = PlaybackDiagnosticsClipboardFormatter.formatRedactedSummary(
                appVersion = "3.9.1",
                category = PlaybackFailureCategory.NETWORK,
                errorCode = PlaybackErrorCode.UNAVAILABLE,
                httpStatusCode = 502,
                errorSummary = c.injectedText,
                diag = sampleDiag,
                fallbackDecoderMode = "HARDWARE",
                audioOutputMode = "AUTO",
                loudnessMode = "OFF",
                nowMs = 1_767_100_000_000L,
                routeSummary = PlaybackRouteSummary(
                    sessionId = "sess-audit",
                    selectionRevision = 1L,
                    providerKind = "Jellyfin",
                    routeTier = PlaybackRouteTier.LAN_HTTP,
                    requestedMethod = "DIRECT_PLAY",
                    confirmedMethod = "DIRECT_PLAY",
                    unavailableSubtitleNote = c.injectedText,
                ),
                recoveryEvents = listOf(
                    PlaybackRecoveryEvent(
                        sessionId = "sess-audit",
                        selectionRevision = 1L,
                        action = PlaybackRecoveryAction.STALL_RECONNECT,
                        detailCode = c.injectedText,
                        timestampMs = 1_767_100_001_000L,
                    ),
                ),
            )
            assertZeroMarkersSurvive("ClipboardFormatter", c.label, formatted, c.forbiddenMarkers)
            // Safe technical details must remain intact (e.g., decoder name, resolution, UTC time).
            assertTrue(formatted.contains("c2.qti.hevc.decoder"), "Decoder name must be preserved:\n$formatted")
            assertTrue(formatted.contains("1920x1080"), "Resolution must be preserved:\n$formatted")
        }

        // 2. UxPersonalizationAndDiagnosticsController.buildRedactedSupportExport audit (isolated + combined)
        val db = DialbirdDatabase.buildJvmInMemoryDatabase()
        val (mainExec, mainDisp) = newDaemonSingleThreadDispatcher("redaction-audit-main")
        val (ioExec, ioDisp) = newDaemonSingleThreadDispatcher("redaction-audit-io")
        val scope = CoroutineScope(SupervisorJob() + mainDisp)
        val okClient = OkHttpClient.Builder().build()
        val clock = AtomicLong(1_767_100_000_000L)
        val controller = UxPersonalizationAndDiagnosticsController(
            parent = scope,
            ui = HolderUi(),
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
            for (c in adversarialCases) {
                controller.clearPlaybackDiagnostics()
                controller.updateRouteSummary(
                    PlaybackRouteSummary(
                        sessionId = "sess-ctrl",
                        selectionRevision = 2L,
                        providerKind = "Plex",
                        routeTier = PlaybackRouteTier.LAN_HTTP,
                        requestedMethod = "DIRECT_PLAY",
                        confirmedMethod = "DIRECT_PLAY",
                        unavailableSubtitleNote = c.injectedText,
                    ),
                )
                val exported = controller.buildRedactedSupportExport(
                    snapshot = sampleDiag,
                    category = PlaybackFailureCategory.AUTH,
                    errorCode = PlaybackErrorCode.UNAVAILABLE,
                    httpStatusCode = 401,
                    errorSummary = c.injectedText,
                )
                assertZeroMarkersSurvive("UxController", c.label, exported, c.forbiddenMarkers)
            }

            // Combined kitchen-sink payload across errorSummary, routeSummary, and recoveryEvents.
            val combinedPayload = adversarialCases.joinToString(" | ") { it.injectedText }
            val allForbidden = adversarialCases.flatMap { it.forbiddenMarkers }.distinct()
            controller.clearPlaybackDiagnostics()
            controller.updateRouteSummary(
                PlaybackRouteSummary(
                    sessionId = "sess-combined",
                    selectionRevision = 9L,
                    providerKind = "Plex",
                    routeTier = PlaybackRouteTier.RELAY,
                    requestedMethod = "TRANSCODE",
                    confirmedMethod = "TRANSCODE",
                    confirmedVideoCodec = "h264",
                    unavailableSubtitleNote = combinedPayload,
                ),
            )
            controller.recordRecoveryEvent(
                sessionId = "sess-combined",
                selectionRevision = 9L,
                action = PlaybackRecoveryAction.BACKUP_DNS,
                detailCode = combinedPayload,
            )
            val combinedExport = controller.buildRedactedSupportExport(
                snapshot = sampleDiag,
                category = PlaybackFailureCategory.NETWORK,
                errorCode = PlaybackErrorCode.UNAVAILABLE,
                httpStatusCode = 503,
                errorSummary = combinedPayload,
            )
            assertZeroMarkersSurvive("UxController", "combined", combinedExport, allForbidden)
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

        // 3. End-to-end DialbirdStore.buildRedactedPlaybackDetailsText() audit (including title & profile/household ID)
        runIsolatedStoreTest { store, _, _, _, _, _ ->
            for (c in adversarialCases) {
                store.uxPersonalization.clearPlaybackDiagnostics()
                store.uiStateAccess.update { cur ->
                    cur.copy(
                        activeProfile = UserProfileEntity(
                            id = "household-uuid-987654321",
                            name = "Household Adult",
                        ),
                        singlePlayer = cur.singlePlayer.copy(
                            isSinglePlayerOpen = true,
                            title = "Top Secret Family Film 2026",
                            subtitle = "Top Secret Family Film 2026",
                            activeChannelId = "item-1",
                            errorCode = PlaybackErrorCode.UNAVAILABLE,
                            lastFailureHttpCode = 503,
                            errorMessage = c.injectedText,
                        ),
                    )
                }
                store.uxPersonalization.updateRouteSummary(
                    PlaybackRouteSummary(
                        sessionId = "sess-store",
                        selectionRevision = 3L,
                        providerKind = "Local",
                        routeTier = PlaybackRouteTier.LOCAL_FILE,
                        requestedMethod = "DIRECT_PLAY",
                        confirmedMethod = "DIRECT_PLAY",
                        unavailableSubtitleNote = c.injectedText,
                    ),
                )
                val storeExport = store.buildRedactedPlaybackDetailsText()
                assertZeroMarkersSurvive(
                    surface = "DialbirdStore",
                    caseLabel = c.label,
                    output = storeExport,
                    forbidden = c.forbiddenMarkers + listOf("Top Secret Family Film 2026", "household-uuid-987654321"),
                )
            }
        }
    }

    @Test
    fun controlledP02Sequence_distinguishesConversionRequestedFromConfirmedAndCopiedVideoRejectionWithoutLeaks() =
        runIsolatedStoreTest { store, _, _, _, _, _ ->
            // Phase 1: Conversion requested, NOT yet confirmed by decoder.
            store.uxPersonalization.updateRouteSummary(
                PlaybackRouteSummary(
                    sessionId = "sess-p02",
                    selectionRevision = 1L,
                    providerKind = "Jellyfin",
                    routeTier = PlaybackRouteTier.LAN_HTTP,
                    requestedMethod = "TRANSCODE",
                    confirmedMethod = "",
                    requestedVideoCodec = "h264",
                    confirmedVideoCodec = "",
                    confirmedAudioCodec = "",
                ),
            )
            store.uiStateAccess.update { cur ->
                cur.copy(
                    singlePlayer = cur.singlePlayer.copy(
                        isSinglePlayerOpen = true,
                        title = "Top Secret Family Film 2026",
                        errorCode = PlaybackErrorCode.CODEC_EXHAUSTED,
                        isDecoderFailure = true,
                        errorMessage = "Rejected http://192.168.0.50:8096/videos/1/master.m3u8?VideoCodec=copy&api_key=TOP_SECRET",
                    ),
                )
            }

            val preViewer = store.uxPersonalization.playbackDiagnosticsFlow.value.viewerExplanation
            assertTrue(
                preViewer.contains("Conversion requested."),
                "Before decoder confirmation, viewer explanation must say 'Conversion requested.': $preViewer",
            )
            assertFalse(
                preViewer.contains("Video converted"),
                "Must NEVER claim 'Video converted' before confirmation: $preViewer",
            )
            val preExport = store.buildRedactedPlaybackDetailsText()
            assertTrue(preExport.contains("PlanRequested: TRANSCODE (video=h264)"), preExport)
            assertTrue(preExport.contains("PlanConfirmed: conversion requested (unconfirmed)"), preExport)
            assertZeroMarkersSurvive(
                "P02-pre",
                "host_and_token",
                preExport,
                listOf("192.168.0.50", "TOP_SECRET", "Top Secret Family Film 2026"),
            )

            // Phase 2: Record TRANSCODE_FALLBACK (video_codec_copy_rejected) and confirmed H.264 video transcode.
            store.uxPersonalization.recordRecoveryEvent(
                sessionId = "sess-p02",
                selectionRevision = 2L,
                action = PlaybackRecoveryAction.TRANSCODE_FALLBACK,
                detailCode = "video_codec_copy_rejected",
                timestampMs = 1_767_100_010_000L,
            )
            store.uxPersonalization.updateRouteSummary(
                PlaybackRouteSummary(
                    sessionId = "sess-p02",
                    selectionRevision = 2L,
                    providerKind = "Jellyfin",
                    routeTier = PlaybackRouteTier.LAN_HTTP,
                    requestedMethod = "TRANSCODE",
                    confirmedMethod = "TRANSCODE",
                    requestedVideoCodec = "h264",
                    confirmedVideoCodec = "h264",
                    confirmedAudioCodec = "aac",
                    conversionReason = "video_codec_copy_rejected",
                ),
            )

            val postViewer = store.uxPersonalization.playbackDiagnosticsFlow.value.viewerExplanation
            assertTrue(
                postViewer.contains("Video converted (h264)"),
                "After confirmation, viewer explanation must report confirmed video codec: $postViewer",
            )
            assertFalse(postViewer.contains("Conversion requested"), postViewer)

            val postExport = store.buildRedactedPlaybackDetailsText()
            assertTrue(postExport.contains("PlanConfirmed: TRANSCODE (video=h264, audio=aac)"), postExport)
            assertTrue(postExport.contains("ConversionReason: video_codec_copy_rejected"), postExport)
            assertTrue(postExport.contains("TRANSCODE_FALLBACK(video_codec_copy_rejected)"), postExport)
            assertZeroMarkersSurvive(
                "P02-post",
                "host_and_token",
                postExport,
                listOf("192.168.0.50", "TOP_SECRET", "Top Secret Family Film 2026"),
            )
        }

    @Test
    fun controlledP06Sequence_distinctlyReportsConfirmed20MinAndPendingUnconfirmed95MinSeekPositions() =
        runIsolatedStoreTest { store, _, _, _, _, _ ->
            val confirmed20MinMs = 1_200_000L
            val pending95MinMs = 5_700_000L

            store.uxPersonalization.updateRouteSummary(
                PlaybackRouteSummary(
                    sessionId = "sess-p06",
                    selectionRevision = 4L,
                    providerKind = "Plex",
                    routeTier = PlaybackRouteTier.WAN,
                    requestedMethod = "DIRECT_PLAY",
                    confirmedMethod = "DIRECT_PLAY",
                    confirmedVideoCodec = "hevc",
                    confirmedAudioCodec = "eac3",
                    confirmedPositionMs = confirmed20MinMs,
                    pendingSeekPositionMs = pending95MinMs,
                    lastAckProgressMs = confirmed20MinMs,
                    pendingOutboxState = "PENDING",
                ),
            )
            store.uiStateAccess.update { cur ->
                cur.copy(
                    singlePlayer = cur.singlePlayer.copy(
                        isSinglePlayerOpen = true,
                        title = "Top Secret Family Film 2026",
                        errorCode = PlaybackErrorCode.NONE,
                        errorMessage = null,
                    ),
                )
            }

            val viewer = store.uxPersonalization.playbackDiagnosticsFlow.value.viewerExplanation
            assertTrue(
                viewer.contains("Seek awaiting confirmation."),
                "Viewer explanation must indicate unconfirmed seek: $viewer",
            )

            val export = store.buildRedactedPlaybackDetailsText()
            assertTrue(
                export.contains("ConfirmedPositionMs: 1200000"),
                "Export must report confirmed 20:00 (1200000 ms) position:\n$export",
            )
            assertTrue(
                export.contains("PendingSeekPositionMs: 5700000 (unconfirmed)"),
                "Export must distinctly report unconfirmed 95:00 (5700000 ms) seek position:\n$export",
            )
            assertTrue(export.contains("LastAckProgressMs: 1200000"), export)
            assertFalse(export.contains("Top Secret Family Film 2026"), export)

            // Once confirmed, unconfirmed seek note and pending field clear cleanly.
            store.uxPersonalization.updateRouteSummary(
                PlaybackRouteSummary(
                    sessionId = "sess-p06",
                    selectionRevision = 4L,
                    providerKind = "Plex",
                    routeTier = PlaybackRouteTier.WAN,
                    requestedMethod = "DIRECT_PLAY",
                    confirmedMethod = "DIRECT_PLAY",
                    confirmedVideoCodec = "hevc",
                    confirmedAudioCodec = "eac3",
                    confirmedPositionMs = pending95MinMs,
                    pendingSeekPositionMs = null,
                    lastAckProgressMs = pending95MinMs,
                    pendingOutboxState = "SYNCED",
                ),
            )
            val confirmedViewer = store.uxPersonalization.playbackDiagnosticsFlow.value.viewerExplanation
            assertFalse(confirmedViewer.contains("Seek awaiting confirmation"), confirmedViewer)
            val confirmedExport = store.buildRedactedPlaybackDetailsText()
            assertTrue(confirmedExport.contains("ConfirmedPositionMs: 5700000"), confirmedExport)
            assertFalse(confirmedExport.contains("PendingSeekPositionMs:"), confirmedExport)
        }

    @Test
    fun controlledT03Sequence_reportsBusyTunerReleaseWaitWithoutTriggeringDecoderFallback() =
        runIsolatedStoreTest { store, _, _, _, _, _ ->
            store.uxPersonalization.updateRouteSummary(
                PlaybackRouteSummary(
                    sessionId = "sess-t03",
                    selectionRevision = 7L,
                    providerKind = "Jellyfin Live TV",
                    routeTier = PlaybackRouteTier.LAN_HTTP,
                    requestedMethod = "DIRECT_PLAY",
                    confirmedMethod = "",
                    tunerWaitActive = true,
                ),
            )
            store.uxPersonalization.recordRecoveryEvent(
                sessionId = "sess-t03",
                selectionRevision = 7L,
                action = PlaybackRecoveryAction.TUNER_RELEASE_WAIT,
                detailCode = "waiting_previous_tuner",
                timestampMs = 1_767_100_020_000L,
            )
            store.uiStateAccess.update { cur ->
                cur.copy(
                    singlePlayer = cur.singlePlayer.copy(
                        isSinglePlayerOpen = true,
                        isLiveStream = true,
                        title = "Local News Live",
                        errorCode = PlaybackErrorCode.UNAVAILABLE,
                        isDecoderFailure = false,
                        lastFailureHttpCode = null,
                        errorMessage = "Waiting for previous tuner on 192.168.0.50:8096 with MediaBrowser Token=\"LEAKED_SECRET\"",
                    ),
                )
            }

            val viewer = store.uxPersonalization.playbackDiagnosticsFlow.value.viewerExplanation
            assertTrue(
                viewer.contains("Waiting for previous tuner to release."),
                "Viewer explanation must report busy tuner wait: $viewer",
            )

            val export = store.buildRedactedPlaybackDetailsText()
            assertTrue(export.contains("TunerWait: ACTIVE"), export)
            assertTrue(export.contains("TUNER_RELEASE_WAIT(waiting_previous_tuner)"), export)
            assertFalse(export.contains("Category: DECODER"), "Busy tuner must never be classified as DECODER:\n$export")
            assertFalse(export.contains("SW_DECODER_FALLBACK"), "Busy tuner must not trigger software decoder fallback:\n$export")
            assertFalse(export.contains("TRANSCODE_FALLBACK"), "Busy tuner must not trigger transcode fallback:\n$export")
            assertZeroMarkersSurvive(
                "T03",
                "host_and_token",
                export,
                listOf("192.168.0.50", "LEAKED_SECRET"),
            )
        }

    companion object {
        private val sampleDiag = StreamDiagnosticsSnapshot.EMPTY.copy(
            videoWidth = 1920,
            videoHeight = 1080,
            frameRate = 23.976f,
            videoCodec = "hevc",
            videoMime = "video/hevc",
            audioMime = "audio/mp4a-latm",
            audioChannels = 6,
            audioSampleRateHz = 48_000,
            decoderMode = "c2.qti.hevc.decoder",
        )
    }
}
