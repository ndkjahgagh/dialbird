package com.dialbird.app

import com.dialbird.app.data.config.EnabledAppModules
import com.dialbird.app.data.config.InMemorySecretStore
import com.dialbird.app.data.config.JellyfinConfig
import com.dialbird.app.data.config.PlexConfig
import com.dialbird.app.data.config.PlexPlaybackMode
import com.dialbird.app.data.config.PlexRouteTier
import com.dialbird.app.data.config.SourceSecrets
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.LocalMediaAssetEntity
import com.dialbird.app.data.db.PlaybackProgressEntity
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.db.SourceType
import com.dialbird.app.data.db.UserProfileEntity
import com.dialbird.app.data.db.VodDownloadEntity
import com.dialbird.app.data.ingest.IptvHttpClient
import com.dialbird.app.jellyfin.JellyfinItem
import com.dialbird.app.jellyfin.JellyfinPlayMethod
import com.dialbird.app.jellyfin.JellyfinPlaybackPlan
import com.dialbird.app.localmedia.LocalMediaFsEntry
import com.dialbird.app.localmedia.LocalMediaPlatformFs
import com.dialbird.app.localmedia.LocalPermissionStatus
import com.dialbird.app.localmedia.LocalRootProbeResult
import com.dialbird.app.localmedia.LocalRootScope
import com.dialbird.app.player.MediaTrackOption
import com.dialbird.app.player.PlaybackErrorCode
import com.dialbird.app.player.SeekableRangeMs
import com.dialbird.app.player.TrackHandoffDescriptor
import com.dialbird.app.player.VodTrackMatcher
import com.dialbird.app.player.api.SlotErrorEvent
import com.dialbird.app.player.api.SlotPlaybackStatus
import com.dialbird.app.plex.PlexMarker
import com.dialbird.app.plex.PlexMediaItem
import com.dialbird.app.plex.PlexMediaPart
import com.dialbird.app.plex.PlexMediaVersion
import com.dialbird.app.plex.PlexPartSpan
import com.dialbird.app.plex.PlexPlaybackPlan
import com.dialbird.app.recording.ProviderQuota
import com.dialbird.app.recording.StreamCapacity
import com.dialbird.app.recording.StreamConsumerKind
import com.dialbird.app.vm.core.JvmVodDownloadPlatformHost
import com.dialbird.app.vm.core.LocalMediaPlatform
import com.dialbird.app.vod.OfflineDownloadMetadataCodec
import com.dialbird.app.vod.OfflineSidecarCodec
import com.dialbird.app.vod.OfflineSubtitleSidecar
import com.dialbird.app.vod.VodCatalogItem
import com.dialbird.app.vod.VodKind
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Wave 2B asserting remediation suite covering:
 * - P02: Jellyfin decoder failure pins mediaSourceId + tracks + forceTranscode/requireVideoTranscode & bounds retries
 * - T03: Tuner capacity exhaustion NEVER triggers decoder or transcode fallback
 * - P04: Jellyfin offline open loads acquired local sidecar subtitles (srt/vtt/ttml) & markers, filtering remote HTTP URLs
 * - P06: Unconfirmed pendingSeekPositionMs is never persisted or reported; onSeekCompleted writes exact confirmed position
 * - T04: resolveLiveSeekBounds intersects configured back-buffer with rolling seekableRangeMs and guards empty window
 * - T05: downloadActiveIptvVodItem on 1-connection plan releases slot 0 lease before enqueueing download without overcommit
 * - U04: VodTrackMatcher.matchHandoffTrack distinguishes descriptive/standard, forced/full, SDH, BCP-47, and explicit off
 * - G01: Signed-out LocalMediaItem opens, saves confirmed progress only to local_media_progress, leaves Plex outbox empty, rejects Cast
 */
class Wave2BPlaybackAndBridgeRemediationTest {

    // ==================== P02 & T03 ====================

    @Test
    fun p02JellyfinDecoderFailureTriggersPinnedTranscodeFallbackAndBoundsRetryLoop() {
        val capturedPlaybackInfoBodies = CopyOnWriteArrayList<String>()
        val jfHttp = IptvHttpClient.createGuardedClient(defaultAllowPrivateLan = true).newBuilder()
            .addInterceptor { chain ->
                val req = chain.request()
                val path = req.url.encodedPath
                if (path.contains("/PlaybackInfo")) {
                    val buf = Buffer()
                    req.body?.writeTo(buf)
                    capturedPlaybackInfoBodies += buf.readUtf8()
                    val json = """
                        {
                          "PlaySessionId": "tx-sess-2",
                          "MediaSources": [
                            {
                              "Id": "ms-4k-hdr",
                              "Container": "ts",
                              "SupportsDirectPlay": false,
                              "SupportsDirectStream": false,
                              "SupportsTranscoding": true,
                              "TranscodingUrl": "/videos/jf-item-1/master.m3u8?MediaSourceId=ms-4k-hdr&VideoCodec=h264&PlaySessionId=tx-sess-2",
                              "DefaultAudioStreamIndex": 3,
                              "DefaultSubtitleStreamIndex": 5,
                              "MediaStreams": [
                                {"Type": "Video", "Index": 0, "Codec": "hevc"},
                                {"Type": "Audio", "Index": 3, "Codec": "aac", "Language": "eng"},
                                {"Type": "Subtitle", "Index": 5, "Codec": "srt", "Language": "eng"}
                              ]
                            }
                          ]
                        }
                    """.trimIndent()
                    Response.Builder()
                        .request(req)
                        .protocol(Protocol.HTTP_1_1)
                        .code(200)
                        .message("OK")
                        .body(json.toResponseBody("application/json".toMediaType()))
                        .build()
                } else {
                    Response.Builder()
                        .request(req)
                        .protocol(Protocol.HTTP_1_1)
                        .code(200)
                        .message("OK")
                        .body("{}".toResponseBody("application/json".toMediaType()))
                        .build()
                }
            }.build()
        try {
            val jfCfg = JellyfinConfig(
                enabled = true,
                serverUrl = "http://192.168.1.50:8096",
                serverId = "jf-srv-1",
                serverName = "Home JF",
                userId = "u1",
                username = "alice",
                accessToken = "tok-123",
                deviceId = "dev-1",
            )
            runIsolatedStoreTest(
                secrets = InMemorySecretStore().apply { setJellyfinConfig(jfCfg) },
                httpClient = IptvHttpClient(jfHttp),
            ) { store, _, engine, _, _, _ ->
                store.uiStateAccess.update { cur ->
                    cur.copy(
                        enabledModules = EnabledAppModules(jellyfin = true),
                        modulesConfigured = true,
                        jellyfin = store.jellyfin.jellyfinConfigToUiState(jfCfg, cur.jellyfin),
                    )
                }
                // Instantiate client so recovery finds store.jellyfin.client.
                store.jellyfin.getOrCreateJellyfinClient()

                val item = JellyfinItem(
                    id = "jf-item-1",
                    name = "HDR Film",
                    type = "Movie",
                    libraryViewName = "Movies",
                    runTimeTicks = 72_000_000_000L,
                )
                val initialPlan = JellyfinPlaybackPlan(
                    itemId = "jf-item-1",
                    mediaSourceId = "ms-4k-hdr",
                    playSessionId = "dp-sess-1",
                    directPlayUrl = "http://192.168.1.50:8096/Videos/jf-item-1/stream?Static=true",
                    supportsDirectPlay = true,
                    container = "mkv",
                    allowPrivateLan = true,
                    authHeaderValue = "MediaBrowser Token=\"tok-123\"",
                    playMethod = JellyfinPlayMethod.DIRECT_PLAY,
                    selectedAudioStreamIndex = 3,
                    selectedSubtitleStreamIndex = 5,
                )
                val target = ActivePlaybackTarget.JellyfinItemTarget(
                    item = item,
                    plan = initialPlan,
                    usingTranscode = false,
                )
                store.singlePlayback.beginLocalTargetTransition(
                    target = target,
                    ownerProfileId = UserProfileEntity.DEFAULT_ID,
                ) { cur ->
                    cur.copy(
                        singlePlayer = ActivePlaybackState(
                            isSinglePlayerOpen = true,
                            title = "HDR Film",
                            activeChannelId = "jf-item-1",
                            activeSourceId = "jellyfin",
                            isLiveStream = false,
                            isJellyfinPlayback = true,
                            isBuffering = true,
                        ),
                    )
                }
                store.singlePlayback.mediaPipelines.startJellyfinSlotPlayback(
                    target = target,
                    preferExtAudio = false,
                    initialStartPositionMs = 45_000L,
                    resumePlayback = true,
                )
                assertTrue(awaitCondition { engine.openCalls.size == 1 })

                // Emit a non-Media3 decoder failure -> must trigger Jellyfin transcode fallback preserving mediaSourceId & tracks.
                engine.emitSlotError(
                    0,
                    SlotErrorEvent(
                        errorCode = PlaybackErrorCode.UNAVAILABLE,
                        isDecoderFailure = true,
                    ),
                )
                assertTrue(awaitCondition { engine.openCalls.size == 2 })
                assertEquals(1, capturedPlaybackInfoBodies.size)
                val body = capturedPlaybackInfoBodies.single()
                assertTrue("\"MediaSourceId\":\"ms-4k-hdr\"" in body, "Expected pinned MediaSourceId in PlaybackInfo body: $body")
                assertTrue("\"AudioStreamIndex\":3" in body, "Expected pinned AudioStreamIndex in PlaybackInfo body: $body")
                assertTrue("\"SubtitleStreamIndex\":5" in body, "Expected pinned SubtitleStreamIndex in PlaybackInfo body: $body")
                assertTrue("\"EnableDirectPlay\":false" in body, "Expected EnableDirectPlay=false in PlaybackInfo body: $body")
                assertTrue("\"AllowVideoStreamCopy\":false" in body, "Expected requireVideoTranscode (AllowVideoStreamCopy=false): $body")
                assertTrue(store.uiState.value.singlePlayer.isJellyfinTranscoding)

                // A second decoder failure on the transcoded stream must fail cleanly without looping PlaybackInfo again.
                engine.emitSlotError(
                    0,
                    SlotErrorEvent(
                        errorCode = PlaybackErrorCode.UNAVAILABLE,
                        isDecoderFailure = true,
                    ),
                )
                assertTrue(awaitCondition { store.uiState.value.singlePlayer.errorMessage != null })
                assertEquals(1, capturedPlaybackInfoBodies.size, "Must never repeat transcode fallback in a loop")
            }
        } finally {
            jfHttp.shutdownForTest()
        }
    }

    @Test
    fun t03TunerBusyErrorNeverTriggersDecoderOrTranscodeFallback() = runIsolatedStoreTest { store, _, engine, _, _, _ ->
        val src = PlaylistSourceEntity(
            id = SourceType.JELLYFIN_LIVE_SOURCE_ID,
            name = "Jellyfin Live TV",
            sourceType = SourceType.JELLYFIN_LIVE.name,
            classificationMode = "CURATED_PASSTHROUGH",
            enabled = true,
        )
        val ch = ChannelEntity(
            channelId = "jf-live-1",
            sourceId = SourceType.JELLYFIN_LIVE_SOURCE_ID,
            title = "Local News",
            streamRef = "jellyfin:live:jf-live-1",
        )
        store.uiStateAccess.update {
            it.copy(
                sources = listOf(src),
                allEnabledChannels = listOf(ch),
                visibleChannels = listOf(ch),
            )
        }
        val target = ActivePlaybackTarget.LiveChannel(ch, emptyList(), 0, null, null)
        store.singlePlayback.beginLocalTargetTransition(
            target = target,
            ownerProfileId = UserProfileEntity.DEFAULT_ID,
        ) { cur ->
            cur.copy(
                singlePlayer = ActivePlaybackState(
                    isSinglePlayerOpen = true,
                    title = ch.title,
                    activeChannelId = ch.channelId,
                    activeSourceId = ch.sourceId,
                    isLiveStream = true,
                    isBuffering = true,
                ),
            )
        }
        engine.seedSlotState(
            com.dialbird.app.player.api.PlayerSlotState(
                slotId = 0,
                channelId = ch.channelId,
                isLive = true,
                status = SlotPlaybackStatus.BUFFERING,
                playWhenReady = true,
                prepGen = 1L,
                currentStreamUrl = "http://192.168.1.50:8096/LiveStreams/Media/1",
                hasMediaItem = true,
            ),
        )
        // Mark tuner busy on slot 0 in JellyfinLiveTuner via reflection for direct unit verification.
        val busyField = store.jellyfinLiveTuner.javaClass.getDeclaredField("tunerBusy").apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        val busyFlow = busyField.get(store.jellyfinLiveTuner) as kotlinx.coroutines.flow.MutableStateFlow<Map<Int, String>>
        busyFlow.value = mapOf(0 to ch.channelId)
        assertTrue(store.jellyfinLiveTuner.isTunerBusy(0))

        engine.emitSlotError(
            0,
            SlotErrorEvent(
                errorCode = PlaybackErrorCode.UNAVAILABLE,
                isDecoderFailure = true,
                isUnrecognizedFormat = true,
            ),
        )
        assertTrue(awaitCondition { store.uiState.value.singlePlayer.errorMessage != null })
        assertFalse(store.uiState.value.singlePlayer.isDecoderFailure, "Tuner busy must NOT be misclassified as decoder failure")
        assertEquals(0, engine.openCalls.size, "Tuner busy must NOT trigger decoder/transcode/format retry open")
    }

    // ==================== P04 ====================

    @Test
    fun p04JellyfinOfflineDownloadOpenLoadsAcquiredLocalSidecarsAndMarkersAndFiltersRemoteUrls() {
        val dir = Files.createTempDirectory("dialbird-p04-jf-").toFile()
        try {
            val videoFile = dir.resolve("movie.mkv").apply { writeText("video") }
            val srtFile = dir.resolve("movie.en.srt").apply { writeText("1\n00:00:01,000 --> 00:00:02,000\nHello") }
            val vttFile = dir.resolve("movie.es.vtt").apply { writeText("WEBVTT\n\n00:00:01.000 --> 00:00:02.000\nHola") }
            val ttmlFile = dir.resolve("movie.fr.ttml").apply { writeText("<tt/>") }

            val sidecarsJson = OfflineSidecarCodec.encode(
                listOf(
                    OfflineSubtitleSidecar(
                        streamId = 1L,
                        language = "English",
                        languageCode = "en",
                        displayTitle = "English SRT",
                        codec = "srt",
                        url = srtFile.absolutePath,
                        isDefault = true,
                        acquisitionState = OfflineSubtitleSidecar.STATE_ACQUIRED,
                        localFileName = srtFile.name,
                        providerKind = "jellyfin",
                    ),
                    OfflineSubtitleSidecar(
                        streamId = 2L,
                        language = "Spanish",
                        languageCode = "es",
                        displayTitle = "Spanish VTT",
                        codec = "vtt",
                        url = vttFile.absolutePath,
                        acquisitionState = OfflineSubtitleSidecar.STATE_ACQUIRED,
                        localFileName = vttFile.name,
                        providerKind = "jellyfin",
                    ),
                    OfflineSubtitleSidecar(
                        streamId = 3L,
                        language = "French",
                        languageCode = "fr",
                        displayTitle = "French TTML",
                        codec = "ttml",
                        url = ttmlFile.absolutePath,
                        isForced = true,
                        acquisitionState = OfflineSubtitleSidecar.STATE_ACQUIRED,
                        localFileName = ttmlFile.name,
                        providerKind = "jellyfin",
                    ),
                    OfflineSubtitleSidecar(
                        streamId = 4L,
                        language = "German",
                        languageCode = "de",
                        displayTitle = "Unacquired Remote",
                        codec = "srt",
                        url = "https://example.com/Videos/jf-1/Subtitles/4/Stream.srt",
                        acquisitionState = OfflineSubtitleSidecar.STATE_FAILED,
                        isMandatory = true,
                        providerKind = "jellyfin",
                    ),
                ),
            )
            val markersJson = OfflineDownloadMetadataCodec.encode(
                markers = listOf(
                    PlexMarker(id = 1L, type = "intro", startTimeOffsetMs = 15_000L, endTimeOffsetMs = 75_000L),
                ),
                serverIdentity = "http://192.168.1.50:8096",
                userIdentity = "u1",
                jellyfinServerId = "jf-srv-p04",
            )
            val dl = VodDownloadEntity(
                downloadId = "dl-jf-1",
                profileId = UserProfileEntity.DEFAULT_ID,
                sourceId = "jellyfin",
                itemKind = "jellyfin_movie",
                itemId = "jf-1",
                title = "Offline JF Film",
                subtitle = "Movies",
                streamRef = "http://192.168.1.50:8096/Videos/jf-1/stream",
                localPath = videoFile.absolutePath,
                subtitleSidecarsJson = sidecarsJson,
                markersJson = markersJson,
                status = VodDownloadEntity.STATUS_COMPLETED,
            )

            val jfCfg = JellyfinConfig(
                enabled = true,
                serverUrl = "http://192.168.1.50:8096",
                serverId = "jf-srv-p04",
                serverName = "Home JF",
                userId = "u1",
                username = "alice",
                accessToken = "tok-123",
                deviceId = "dev-1",
            )
            runIsolatedStoreTest(
                secrets = InMemorySecretStore().apply { setJellyfinConfig(jfCfg) },
                vodDownloadPlatform = JvmVodDownloadPlatformHost(dir.absolutePath),
            ) { store, _, engine, _, _, _ ->
                store.uiStateAccess.update { cur ->
                    cur.copy(
                        enabledModules = EnabledAppModules(jellyfin = true),
                        modulesConfigured = true,
                        jellyfin = store.jellyfin.jellyfinConfigToUiState(jfCfg, cur.jellyfin),
                    )
                }

                store.singlePlayback.mediaPipelines.openOfflineDownloadInPlayer(dl)
                assertTrue(awaitCondition { engine.openCalls.size == 1 })

                val openCfg = engine.openCalls.single().config
                assertEquals(3, openCfg.externalSubtitles.size, "Only 3 acquired local sidecars should be loaded")
                assertEquals(
                    listOf("application/x-subrip", "text/vtt", "application/ttml+xml"),
                    openCfg.externalSubtitles.map { it.mimeType },
                )
                assertTrue(
                    openCfg.externalSubtitles.none {
                        it.url.startsWith("http://", ignoreCase = true) || it.url.startsWith("https://", ignoreCase = true)
                    },
                    "Offline open must strictly filter out unacquired remote HTTP/HTTPS subtitle URLs",
                )
                assertEquals(1, store.uiState.value.singlePlayer.activeMediaSegments.size)
                assertEquals(15_000L, store.uiState.value.singlePlayer.activeMediaSegments.single().startMs)
                val summary = assertNotNull(store.playbackDiagnosticsFlow.value.routeSummary)
                assertTrue(summary.unavailableSubtitleNote.isNotBlank(), "Failed mandatory sidecar must be surfaced in route summary")
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    // ==================== P06 ====================

    @Test
    fun p06OptimisticSeekNeverPersistsUnconfirmedPositionAndOnSeekCompletedReportsConfirmedPosition() {
        val timelineCalls = CopyOnWriteArrayList<String>()
        val plexHttp = IptvHttpClient.createGuardedClient(defaultAllowPrivateLan = true).newBuilder()
            .addInterceptor { chain ->
                val url = chain.request().url.toString()
                if ("/:/timeline" in url) timelineCalls += url
                val body = if (chain.request().url.encodedPath == "/identity") {
                    """{"MediaContainer":{"machineIdentifier":"m1","version":"1.41.0"}}"""
                } else {
                    """{"MediaContainer":{}}"""
                }
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(body.toResponseBody("application/json".toMediaType()))
                    .build()
            }.build()
        try {
            val plexCfg = PlexConfig(
                enabled = true,
                accountToken = "tok-123",
                clientIdentifier = "cid",
                serverName = "Home",
                serverMachineId = "m1",
                serverAccessToken = "srv-tok",
                lanBaseUrls = listOf("http://192.168.1.50:32400"),
            )
            runIsolatedStoreTest(
                secrets = InMemorySecretStore().apply { setPlexConfig(plexCfg) },
                httpClient = IptvHttpClient(plexHttp),
            ) { store, db, engine, _, _, _ ->
                engine.deferSeekConfirmation = true
                engine.autoEmitReadyOnOpen = true
                store.uiStateAccess.update {
                    it.copy(
                        enabledModules = EnabledAppModules(iptvLive = true, plex = true),
                        modulesConfigured = true,
                    )
                }
                store.plexController.initializeFromStore()

                // Part A: IPTV VOD unconfirmed seek must NOT write speculative target 950_000L to Room playback_progress.
                val src = PlaylistSourceEntity("src-vod", "VOD", "M3U_PLAYLIST", "CURATED_PASSTHROUGH", enabled = true)
                val vodItem = VodCatalogItem(
                    id = "vod-1",
                    sourceId = "src-vod",
                    kind = VodKind.MOVIE,
                    title = "Confirmed Seek Movie",
                    categoryId = "cat-action",
                    categoryName = "Action",
                    streamRef = "https://example.com/movie.mp4",
                )
                store.uiStateAccess.update {
                    it.copy(
                        sources = listOf(src),
                        iptvVodEnabled = true,
                        enabledModules = EnabledAppModules(iptvLive = true, iptvVod = true, plex = true),
                    )
                }
                store.openIptvVodPlayback(vodItem)
                assertTrue(awaitCondition { engine.openCalls.size == 1 })
                engine.slotDurations[0] = 1_000_000L
                engine.slotConfirmedPositions[0] = 120_000L
                engine.slotPositions[0] = 120_000L
                engine.seedSlotState(engine.slots.value.getValue(0).copy(isSeekable = true, firstFrameRendered = true))

                // Request seek to 950_000L (>= 90% watched threshold!) WITHOUT confirming it.
                store.seekToSinglePlayer(950_000L)
                assertEquals(950_000L, engine.slotPendingSeeks[0])
                assertEquals(120_000L, engine.acquireSlot(0).confirmedPositionMs())

                // Immediately persist progress / close while seek is unconfirmed -> must save confirmed 120_000L, NOT 950_000L!
                store.singlePlayback.persistCurrentNonLiveProgress()
                store.singlePlayback.awaitPendingWatchProgressWrites()
                val savedBeforeConfirm = db.playbackProgressDao()
                    .getByKey(PlaybackProgressEntity.buildKey("iptv_vod", "vod-1"), UserProfileEntity.DEFAULT_ID)
                assertNotNull(savedBeforeConfirm, "Unconfirmed seek past 90% must NOT mark item watched/delete progress")
                assertEquals(120_000L, savedBeforeConfirm.positionMs)

                // Now backend confirms a clamped seek at 300_000L -> onSeekCompleted updates confirmed position.
                engine.emitSeekCompleted(0, 300_000L)
                assertTrue(awaitCondition { store.singlePlayback.lastConfirmedNonLivePositionMs() == 300_000L })
                store.singlePlayback.persistCurrentNonLiveProgress()
                store.singlePlayback.awaitPendingWatchProgressWrites()
                val savedAfterConfirm = db.playbackProgressDao()
                    .getByKey(PlaybackProgressEntity.buildKey("iptv_vod", "vod-1"), UserProfileEntity.DEFAULT_ID)
                assertEquals(300_000L, savedAfterConfirm?.positionMs)

                // Part B: Multipart Plex target (Part 2 starting at 600_000L) — seekTo must NOT send optimistic timeline;
                // onSeekCompleted(0, 50_000L) must report title time 650_000L (mapped ONCE, never double-offset!).
                val part2 = PlexMediaPart(id = 20L, key = "/library/parts/20/file.mp4", durationMs = 600_000L, container = "mp4")
                val plexItem = PlexMediaItem(
                    ratingKey = "plex-mp-1",
                    key = "/library/metadata/plex-mp-1",
                    type = "movie",
                    title = "Multipart Film",
                    durationMs = 1_200_000L,
                    media = listOf(PlexMediaVersion(id = 1L, container = "mp4", parts = listOf(part2))),
                )
                val part2Span = PlexPartSpan(mediaId = 1L, partId = 20L, startMs = 600_000L, durationMs = 600_000L, totalMs = 1_200_000L)
                val plan = PlexPlaybackPlan(
                    ratingKey = "plex-mp-1",
                    playbackMode = PlexPlaybackMode.AUTO,
                    routeTier = PlexRouteTier.LAN_HTTP,
                    primaryUrl = "http://192.168.1.50:32400/library/parts/20/file.mp4",
                    apiBaseUrl = "http://192.168.1.50:32400",
                    token = "srv-tok",
                    sessionIdentifier = "sess-mp-1",
                    isDirectPlay = true,
                    activePartId = 20L,
                    partSpan = part2Span,
                )
                val plexTarget = ActivePlaybackTarget.PlexItemTarget(item = plexItem, plan = plan)
                store.singlePlayback.beginLocalTargetTransition(
                    target = plexTarget,
                    ownerProfileId = UserProfileEntity.DEFAULT_ID,
                    beforeStateCommit = { store.singlePlayback.activePlexSessionId = "sess-mp-1" },
                ) { cur ->
                    cur.copy(
                        singlePlayer = ActivePlaybackState(
                            isSinglePlayerOpen = true,
                            title = plexItem.title,
                            activeChannelId = plexItem.ratingKey,
                            activeSourceId = "plex",
                            isLiveStream = false,
                            isPlexPlayback = true,
                        ),
                    )
                }
                store.singlePlayback.mediaPipelines.startPlexSlotPlayback(
                    target = plexTarget,
                    preferExtAudio = false,
                    initialTitlePositionMs = 610_000L,
                    resumePlayback = true,
                )
                assertTrue(awaitCondition { engine.openCalls.size == 2 })
                engine.seedSlotState(engine.slots.value.getValue(0).copy(isSeekable = true, firstFrameRendered = true))
                engine.slotDurations[0] = 600_000L
                engine.slotConfirmedPositions[0] = 10_000L

                timelineCalls.clear()
                // Seek in title time to 700_000L (part-local 100_000L) — must NOT emit optimistic timeline synchronously!
                store.seekToSinglePlayer(700_000L)
                assertEquals(100_000L, engine.slotPendingSeeks[0])
                assertTrue(timelineCalls.isEmpty(), "Optimistic seekTo must NOT send Plex /:/timeline before confirmation")

                // Backend confirms seek at part-local 50_000L -> title time = 600_000 + 50_000 = 650_000L (mapped ONCE).
                engine.emitSeekCompleted(0, 50_000L)
                assertTrue(awaitCondition { timelineCalls.any { "time=650000" in it } })
                assertTrue(timelineCalls.none { "time=1250000" in it }, "Part start offset must never be double-added")
            }
        } finally {
            plexHttp.shutdownForTest()
        }
    }

    // ==================== T04 ====================

    @Test
    fun t04ResolveLiveSeekBoundsIntersectsBackBufferWithSeekableRangeAndGuardsEmptyWindow() =
        runIsolatedStoreTest { store, _, engine, _, _, _ ->
            val src = PlaylistSourceEntity("src-live", "Live", "M3U_PLAYLIST", "CURATED_PASSTHROUGH", enabled = true)
            val ch = ChannelEntity(channelId = "ch-live", sourceId = "src-live", title = "News", streamRef = "https://example.com/live.ts")
            store.uiStateAccess.update {
                it.copy(
                    sources = listOf(src),
                    allEnabledChannels = listOf(ch),
                    visibleChannels = listOf(ch),
                    liveTimeshiftSec = 120,
                )
            }
            engine.autoEmitReadyOnOpen = true
            store.openChannelInSinglePlayer(ch)
            assertTrue(awaitCondition { engine.openCalls.size == 1 })
            engine.seedSlotState(engine.slots.value.getValue(0).copy(isSeekable = true, isLive = true))

            // Rolling 10s seekable window [90_000, 100_000] inside a 120s configured back-buffer.
            engine.slotPositions[0] = 100_000L
            engine.slotLiveOffsets[0] = 0L
            engine.slotSeekableRanges[0] = SeekableRangeMs(startMs = 90_000L, endMs = 100_000L)

            val (minPos, maxPos) = store.singlePlayback.resolveLiveSeekBounds(engine.acquireSlot(0), 120)
            assertEquals(90_000L, minPos)
            assertEquals(100_000L, maxPos)

            // Rewinding -35s must clamp to 90_000L (never 65_000L!).
            store.seekRelativeSinglePlayer(-35_000L)
            assertEquals(90_000L, engine.seekCalls.last().second)

            // Empty rewind window (freshly opened stream: start == end == 100_000L) must NOT issue a seek preceding media.
            engine.seekCalls.clear()
            engine.slotPositions[0] = 100_000L
            engine.slotSeekableRanges[0] = SeekableRangeMs(startMs = 100_000L, endMs = 100_000L)
            val (emptyMin, emptyMax) = store.singlePlayback.resolveLiveSeekBounds(engine.acquireSlot(0), 120)
            assertEquals(100_000L, emptyMin)
            assertEquals(100_000L, emptyMax)
            store.seekRelativeSinglePlayer(-15_000L)
            assertTrue(engine.seekCalls.isEmpty(), "Empty rewind window must not emit out-of-range seekTo")
        }

    // ==================== T05 ====================

    @Test
    fun t05DownloadActiveIptvVodItemOnSingleConnectionPlanReleasesViewerLeaseBeforeEnqueueing() {
        val dir = Files.createTempDirectory("dialbird-t05-vod-").toFile()
        val okClient = IptvHttpClient.createGuardedClient(defaultAllowPrivateLan = true).newBuilder()
            .addInterceptor { chain ->
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .header("Content-Length", "16")
                    .body("0123456789abcdef".toResponseBody("video/mp4".toMediaType()))
                    .build()
            }.build()
        try {
            runIsolatedStoreTest(
                httpClient = IptvHttpClient(okClient),
                vodDownloadPlatform = JvmVodDownloadPlatformHost(dir.absolutePath),
            ) { store, db, engine, _, _, _ ->
                engine.enforceStreamCapacity = true
                engine.autoEmitReadyOnOpen = true

                val src = PlaylistSourceEntity(
                    id = "src-1conn",
                    name = "OneConn",
                    sourceType = "M3U_PLAYLIST",
                    classificationMode = "CURATED_PASSTHROUGH",
                    maxConnections = 1,
                    enabled = true,
                )
                val vodItem = VodCatalogItem(
                    id = "vod-1conn",
                    sourceId = "src-1conn",
                    kind = VodKind.MOVIE,
                    title = "Single Conn Movie",
                    categoryId = "cat-drama",
                    categoryName = "Drama",
                    streamRef = "https://example.com/single-conn.mp4",
                )
                store.uiStateAccess.update {
                    it.copy(
                        sources = listOf(src),
                        iptvVodEnabled = true,
                        enabledModules = EnabledAppModules(iptvLive = true, iptvVod = true),
                        modulesConfigured = true,
                    )
                }

                store.openIptvVodPlayback(vodItem)
                assertTrue(awaitCondition { engine.openCalls.size == 1 })
                val viewerOwner = engine.capacityLeaseOwner(0)
                assertTrue(StreamCapacity.device.owns(viewerOwner), "Slot 0 must hold LIVE_VIEWER lease while playing")
                assertEquals(1, StreamCapacity.device.accountUsage("src-1conn"))

                // Calling downloadActiveIptvVodItem() on a 1-connection plan must capture the item,
                // close slot 0 (releasing the viewer lease), and enqueue the download cleanly without overcommit!
                val enqueued = store.downloadActiveIptvVodItem()
                assertTrue(enqueued)
                assertFalse(StreamCapacity.device.owns(viewerOwner), "Slot 0 viewer lease must be released on 1-conn plan")
                assertFalse(store.uiState.value.singlePlayer.isSinglePlayerOpen)
                assertTrue(awaitCondition { db.vodDownloadDao().getAll().any { it.itemId == "vod-1conn" } })
                assertTrue(StreamCapacity.device.accountUsage("src-1conn") <= 1, "Provider connection limit must never overcommit")

                // Also verify T05 priority: LIVE_VIEWER preempts BACKGROUND_DOWNLOAD on a 1-connection quota.
                val quota = ProviderQuota("acct-t05-prio", 1)
                val bgOwner = "bg-dl"
                val liveOwner = "live-viewer"
                var bgPreempted = false
                try {
                    assertTrue(StreamCapacity.device.watch(bgOwner, quota, StreamConsumerKind.BACKGROUND_DOWNLOAD) { bgPreempted = true })
                    assertTrue(StreamCapacity.device.watch(liveOwner, quota, StreamConsumerKind.LIVE_VIEWER) {})
                    assertTrue(bgPreempted, "LIVE_VIEWER must preempt BACKGROUND_DOWNLOAD")
                    assertFalse(StreamCapacity.device.owns(bgOwner))
                    assertTrue(StreamCapacity.device.owns(liveOwner))
                } finally {
                    StreamCapacity.device.release(bgOwner)
                    StreamCapacity.device.release(liveOwner)
                }
            }
        } finally {
            okClient.shutdownForTest()
            dir.deleteRecursively()
        }
    }

    // ==================== U04 ====================

    @Test
    fun u04MatchHandoffTrackDistinguishesRolesForcedSdhLanguagesAndExplicitOff() {
        val audioCandidates = listOf(
            MediaTrackOption(0, 0, "English 5.1", "eng", false, 1, rawLabel = "English 5.1", channelCount = 6, trackId = "aud-en-51"),
            MediaTrackOption(0, 1, "English (Audio Description)", "en-US", false, 1, rawLabel = "English Audio Description", channelCount = 2, trackId = "aud-en-ad"),
            MediaTrackOption(0, 2, "English Commentary", "en", false, 1, rawLabel = "Director Commentary", channelCount = 2, trackId = "aud-en-comm"),
            MediaTrackOption(0, 3, "Spanish Stereo", "spa", false, 1, rawLabel = "Spanish", channelCount = 2, trackId = "aud-es"),
        )
        // Descriptive audio must match descriptive audio, NOT standard English 5.1.
        assertEquals(
            "aud-en-ad",
            VodTrackMatcher.matchHandoffTrack(
                TrackHandoffDescriptor(languageTag = "en-US", role = "descriptive", title = "Audio Description"),
                audioCandidates,
            ),
        )
        // Standard English 5.1 must match standard English 5.1, NOT descriptive or commentary.
        assertEquals(
            "aud-en-51",
            VodTrackMatcher.matchHandoffTrack(
                TrackHandoffDescriptor(languageTag = "en", channelCount = 6),
                audioCandidates,
            ),
        )
        // Requesting descriptive audio when only standard exists must return null (no silent collapse).
        assertNull(
            VodTrackMatcher.matchHandoffTrack(
                TrackHandoffDescriptor(languageTag = "es-419", role = "descriptive"),
                audioCandidates,
            ),
        )
        // Language absent -> null.
        assertNull(
            VodTrackMatcher.matchHandoffTrack(
                TrackHandoffDescriptor(languageTag = "fr"),
                audioCandidates,
            ),
        )

        val subtitleCandidates = listOf(
            MediaTrackOption(1, 0, "English", "eng", false, 3, rawLabel = "English", trackId = "sub-en-full"),
            MediaTrackOption(1, 1, "English (Forced)", "en", false, 3, rawLabel = "English Forced", isForced = true, trackId = "sub-en-forced"),
            MediaTrackOption(1, 2, "English (SDH)", "en-GB", false, 3, rawLabel = "English SDH", isHearingImpaired = true, trackId = "sub-en-sdh"),
        )
        // Forced captions match forced, never full captions.
        assertEquals(
            "sub-en-forced",
            VodTrackMatcher.matchHandoffTrack(
                TrackHandoffDescriptor(languageTag = "en-US", isForced = true),
                subtitleCandidates,
            ),
        )
        // Full captions match full, never forced or SDH.
        assertEquals(
            "sub-en-full",
            VodTrackMatcher.matchHandoffTrack(
                TrackHandoffDescriptor(languageTag = "en", isForced = false, isSdh = false),
                subtitleCandidates,
            ),
        )
        // SDH captions match SDH.
        assertEquals(
            "sub-en-sdh",
            VodTrackMatcher.matchHandoffTrack(
                TrackHandoffDescriptor(languageTag = "en", isSdh = true),
                subtitleCandidates,
            ),
        )
        // Explicit off ALWAYS returns null so caller applies "no".
        assertNull(
            VodTrackMatcher.matchHandoffTrack(
                TrackHandoffDescriptor(languageTag = "en", isExplicitOff = true),
                subtitleCandidates,
            ),
        )
    }

    // ==================== G01 ====================

    @Test
    fun g01LocalMediaOpensSignedOutPersistsOnlyToLocalProgressLeavesPlexOutboxEmptyAndRejectsCast() {
        val fakeFs = object : LocalMediaPlatformFs {
            override val deviceId: String = "test-dev-1"
            override suspend fun probeRoot(platformAccessRef: String, scope: LocalRootScope): LocalRootProbeResult =
                LocalRootProbeResult(
                    permissionStatus = LocalPermissionStatus.GRANTED,
                    volumeId = "vol-1",
                    displayName = "Movies USB",
                )

            override suspend fun enumerateDirectoryBatches(
                platformAccessRef: String,
                batchSize: Int,
                onBatch: suspend (List<LocalMediaFsEntry>) -> Unit,
            ) {
                onBatch(
                    listOf(
                        LocalMediaFsEntry(
                            providerFileId = "f1",
                            relativePath = "Interstellar (2014) CD1.mkv",
                            fileName = "Interstellar (2014) CD1.mkv",
                            sizeBytes = 10_000L,
                            modifiedEpochMs = 100L,
                        ),
                        LocalMediaFsEntry(
                            providerFileId = "f2",
                            relativePath = "Interstellar (2014) CD2.mkv",
                            fileName = "Interstellar (2014) CD2.mkv",
                            sizeBytes = 10_000L,
                            modifiedEpochMs = 100L,
                        ),
                    ),
                )
            }

            override suspend fun inspectSingleFile(platformAccessRef: String): LocalMediaFsEntry? = null
            override suspend fun computeLightweightFingerprint(
                platformAccessRef: String,
                relativePath: String,
                providerFileId: String,
                sizeBytes: Long,
            ): String = "fp:$relativePath:$sizeBytes"

            override fun resolvePlayableUri(rootAccessRef: String, asset: LocalMediaAssetEntity): String =
                "file:///mnt/usb/${asset.relativePath.replace(" ", "%20")}"
        }
        val fakePlatform = object : LocalMediaPlatform {
            override val platformFs: LocalMediaPlatformFs = fakeFs
            override val supportsFolderPicker: Boolean = true
            override val supportsSingleFilePicker: Boolean = true
        }

        val localOnlyModules = EnabledAppModules(
            iptvLive = false,
            sportsHub = false,
            dvrRecordings = false,
            iptvVod = false,
            plex = false,
            jellyfin = false,
            localMedia = true,
        )
        // Signed-out local-only onboarding completes without requiring IPTV, Plex, or Jellyfin credentials.
        assertEquals(
            listOf(OnboardingStepKind.WELCOME, OnboardingStepKind.MODULES),
            resolveOnboardingSteps(localOnlyModules),
        )

        runIsolatedStoreTest(localMediaPlatform = fakePlatform) { store, db, engine, _, _, _ ->
            engine.autoEmitReadyOnOpen = true
            store.uiStateAccess.update {
                it.copy(
                    enabledModules = localOnlyModules,
                    modulesConfigured = true,
                )
            }

            // Add & scan a local multipart folder completely signed out.
            val root = store.addLocalMediaRoot("file:///mnt/usb", "Movies USB")
            assertEquals("Movies USB", root.displayName)
            val editions = store.uiState.value.localMedia.editions
            assertEquals(1, editions.size, "Verified CD1+CD2 should stack into one logical local edition")
            val editionId = editions.single().edition.editionId

            // Open local edition -> plays Part 1 with zero provider quota.
            store.playLocalMediaEdition(editionId)
            assertTrue(awaitCondition { engine.openCalls.size == 1 })
            val open1 = engine.openCalls.single()
            assertNull(open1.request.quota, "Local media playback must consume ZERO provider connection leases")
            assertTrue(open1.request.url.contains("CD1.mkv"))
            val activeLocal = store.activeTarget as? ActivePlaybackTarget.LocalMediaItem
            assertNotNull(activeLocal)
            assertEquals(0, activeLocal.activePartIndex)

            // Persist confirmed local progress -> strictly writes local_media_progress, ZERO Plex outbox rows!
            engine.slotDurations[0] = 3_600_000L
            engine.slotConfirmedPositions[0] = 180_000L
            engine.slotPositions[0] = 180_000L
            engine.seedSlotState(engine.slots.value.getValue(0).copy(firstFrameRendered = true))
            store.singlePlayback.persistCurrentNonLiveProgress()
            assertTrue(
                awaitCondition {
                    db.localMediaDao().getProgress(UserProfileEntity.DEFAULT_ID, editionId)?.confirmedPartPositionMs == 180_000L
                },
            )
            assertTrue(
                db.plexOfflineProgressOutboxDao().listAllActionable().isEmpty(),
                "Local media progress must NEVER write to plex_offline_progress_outbox",
            )

            // Part 1 EOF advances seamlessly to Part 2!
            engine.emitStreamEnded(0)
            assertTrue(awaitCondition { engine.openCalls.size == 2 })
            assertTrue(engine.openCalls.last().request.url.contains("CD2.mkv"))
            assertEquals(1, (store.activeTarget as? ActivePlaybackTarget.LocalMediaItem)?.activePartIndex)

            // Local media rejects Cast handoff cleanly when Cast is connected.
            store.uiStateAccess.update {
                it.copy(
                    cast = it.cast.copy(
                        connectionState = com.dialbird.app.cast.CastConnectionState.CONNECTED,
                    ),
                )
            }
            val routed = store.singlePlayback.tryRouteToCast(activeLocal, 0L)
            assertTrue(routed, "tryRouteToCast must intercept LocalMediaItem when Cast is connected so it never casts local files")
        }
    }
}
