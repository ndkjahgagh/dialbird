import AVFoundation
import CoreMedia
import DialbirdCore
import SwiftUI
import XCTest
#if !os(tvOS)
import UserNotifications
#endif
@testable import Dialbird

final class Wave3BAppleRemediationTests: XCTestCase {

    // MARK: - P05: Plex Detail Stream Selection Policy

    func testP05UntouchedPlexDetailSelectionHighlightsDefaultWithoutMutatingOverride() throws {
        let json = """
        {
          "MediaContainer": {
            "Metadata": [
              {
                "ratingKey": "42",
                "key": "/library/metadata/42",
                "type": "movie",
                "title": "Movie",
                "Media": [
                  {
                    "id": 1,
                    "Part": [
                      {
                        "id": 10,
                        "key": "/library/parts/10/a.mkv",
                        "Stream": [
                          {"id": 101, "streamType": 2, "codec": "eac3", "displayTitle": "English Stereo", "language": "English", "languageCode": "eng", "selected": false, "default": false, "channels": 2},
                          {"id": 102, "streamType": 2, "codec": "eac3", "displayTitle": "English 5.1", "language": "English", "languageCode": "eng", "selected": true, "default": true, "channels": 6}
                        ]
                      }
                    ]
                  }
                ]
              }
            ]
          }
        }
        """
        let movie = try XCTUnwrap(PlexClient.Companion.shared.parseMetadataListResponse(rawJson: json).first)
        let audioStreams = try XCTUnwrap(movie.primaryPart?.streams.filter { $0.isAudio })
        XCTAssertEqual(audioStreams.map(\.id), [101, 102])
        // Untouched explicitAudioId remains nil, while visually highlighting the server-selected default.
        let explicitAudioId: Int64? = nil
        XCTAssertEqual(
            PlexDetailStreamSelectionPolicy.effectiveHighlightedAudioId(
                explicitAudioId: explicitAudioId,
                audioStreams: audioStreams
            ),
            102
        )
        XCTAssertTrue(
            PlexDetailStreamSelectionPolicy.isAudioHighlighted(
                streamId: 102,
                explicitAudioId: nil,
                audioStreams: audioStreams
            )
        )
        XCTAssertFalse(
            PlexDetailStreamSelectionPolicy.isAudioHighlighted(
                streamId: 101,
                explicitAudioId: nil,
                audioStreams: audioStreams
            )
        )

        // Explicit user override takes precedence over server default.
        XCTAssertTrue(
            PlexDetailStreamSelectionPolicy.isAudioHighlighted(
                streamId: 101,
                explicitAudioId: 101,
                audioStreams: audioStreams
            )
        )

        // Subtitle pills distinguish "Use saved choice" (explicitSubId == nil && automaticSubtitleTarget == nil)
        // from "Auto" (explicitSubId == nil && automaticSubtitleTarget == target.ratingKey).
        XCTAssertTrue(
            PlexDetailStreamSelectionPolicy.isUseSavedSubtitlesHighlighted(
                explicitSubId: nil,
                automaticSubtitleTarget: nil,
                targetRatingKey: "rk-42"
            )
        )
        XCTAssertFalse(
            PlexDetailStreamSelectionPolicy.isAutoSubtitlesHighlighted(
                explicitSubId: nil,
                automaticSubtitleTarget: nil,
                targetRatingKey: "rk-42"
            )
        )
        XCTAssertFalse(
            PlexDetailStreamSelectionPolicy.isUseSavedSubtitlesHighlighted(
                explicitSubId: nil,
                automaticSubtitleTarget: "rk-42",
                targetRatingKey: "rk-42"
            )
        )
        XCTAssertTrue(
            PlexDetailStreamSelectionPolicy.isAutoSubtitlesHighlighted(
                explicitSubId: nil,
                automaticSubtitleTarget: "rk-42",
                targetRatingKey: "rk-42"
            )
        )
        // Switching to a different episode/version does not carry over the previous target's Auto state.
        XCTAssertTrue(
            PlexDetailStreamSelectionPolicy.isUseSavedSubtitlesHighlighted(
                explicitSubId: nil,
                automaticSubtitleTarget: "rk-42",
                targetRatingKey: "rk-43"
            )
        )
    }

    // MARK: - P06 & T04: Confirmed Position vs Pending Seek & Seekable Range

    func testP06ConfirmedPositionSeparatesPendingSeekAndIgnoresPreSeekTicks() {
        var tracker = AppleSeekPositionTracker()
        tracker.reset(generation: 1)
        tracker.observeConfirmedTime(30_000, generation: 1)
        XCTAssertEqual(tracker.confirmedPositionMs(for: 1), 30_000)
        XCTAssertNil(tracker.pendingSeekPositionMs(for: 1))
        XCTAssertEqual(tracker.effectivePositionMs(for: 1), 30_000)

        // Starting a seek sets pendingSeek without mutating confirmedPositionMs.
        let seq1 = tracker.beginSeek(generation: 1, targetMs: 120_000)
        XCTAssertNotNil(seq1)
        XCTAssertEqual(tracker.confirmedPositionMs(for: 1), 30_000)
        XCTAssertEqual(tracker.pendingSeekPositionMs(for: 1), 120_000)
        XCTAssertEqual(tracker.effectivePositionMs(for: 1), 120_000)

        // Pre-seek clock ticks arriving while seek is in flight must not overwrite confirmedPositionMs.
        tracker.observeConfirmedTime(30_500, generation: 1)
        XCTAssertEqual(tracker.confirmedPositionMs(for: 1), 30_000)

        // A second seek supersedes the first; stale sequence confirmation must be ignored.
        let seq2 = tracker.beginSeek(generation: 1, targetMs: 240_000)
        XCTAssertNotEqual(seq1, seq2)
        XCTAssertNil(tracker.confirmSeek(generation: 1, sequence: seq1, confirmedPositionMs: 120_250))
        XCTAssertEqual(tracker.confirmedPositionMs(for: 1), 30_000)
        XCTAssertEqual(tracker.pendingSeekPositionMs(for: 1), 240_000)

        // Matching confirmation updates confirmedPositionMs and clears pendingSeek.
        let confirmed = tracker.confirmSeek(generation: 1, sequence: seq2, confirmedPositionMs: 239_800)
        XCTAssertEqual(confirmed, 239_800)
        XCTAssertEqual(tracker.confirmedPositionMs(for: 1), 239_800)
        XCTAssertNil(tracker.pendingSeekPositionMs(for: 1))

        // Canceling an aborted seek clears pendingSeek without mutating confirmedPositionMs.
        let seq3 = tracker.beginSeek(generation: 1, targetMs: 360_000)
        tracker.cancelSeek(generation: 1, sequence: seq3)
        XCTAssertEqual(tracker.confirmedPositionMs(for: 1), 239_800)
        XCTAssertNil(tracker.pendingSeekPositionMs(for: 1))

        // Generation reset clears all prior state.
        tracker.reset(generation: 2)
        XCTAssertNil(tracker.confirmedPositionMs(for: 2))
        XCTAssertNil(tracker.confirmedPositionMs(for: 1))
    }

    func testT04ParseMpvSeekableRangeSecondsAndAvSeekableRangeMs() throws {
        let multiRangeJson = """
        {
          "seekable-ranges": [
            {"start": 10.0, "end": 40.0},
            {"start": 60.5, "end": 185.25}
          ]
        }
        """
        let rangeAt90 = try XCTUnwrap(
            ApplePlayerSlotHandle.parseMpvSeekableRangeSeconds(
                fromCacheStateJson: multiRangeJson,
                currentTimeSec: 90.0
            )
        )
        XCTAssertEqual(rangeAt90.start, 60.5, accuracy: 0.01)
        XCTAssertEqual(rangeAt90.end, 185.25, accuracy: 0.01)

        let rangeAt20 = try XCTUnwrap(
            ApplePlayerSlotHandle.parseMpvSeekableRangeSeconds(
                fromCacheStateJson: multiRangeJson,
                currentTimeSec: 20.0
            )
        )
        XCTAssertEqual(rangeAt20.start, 10.0, accuracy: 0.01)
        XCTAssertEqual(rangeAt20.end, 40.0, accuracy: 0.01)

        let fallbackJson = """
        {"cache-end": 200.0, "cache-duration": 45.0}
        """
        let fallbackRange = try XCTUnwrap(
            ApplePlayerSlotHandle.parseMpvSeekableRangeSeconds(
                fromCacheStateJson: fallbackJson,
                currentTimeSec: 180.0
            )
        )
        XCTAssertEqual(fallbackRange.start, 155.0, accuracy: 0.01)
        XCTAssertEqual(fallbackRange.end, 200.0, accuracy: 0.01)
        XCTAssertNil(ApplePlayerSlotHandle.parseMpvSeekableRangeSeconds(fromCacheStateJson: "not-json"))

        // AVPlayer seekableTimeRanges extraction.
        let r1 = CMTimeRange(
            start: CMTime(seconds: 12.0, preferredTimescale: 1000),
            duration: CMTime(seconds: 48.0, preferredTimescale: 1000)
        )
        let r2 = CMTimeRange(
            start: CMTime(seconds: 100.0, preferredTimescale: 1000),
            duration: CMTime(seconds: 60.0, preferredTimescale: 1000)
        )
        let avRange = try XCTUnwrap(
            ApplePlayerSlotHandle.avSeekableRangeMs(
                currentTime: CMTime(seconds: 125.0, preferredTimescale: 1000),
                seekableRanges: [NSValue(timeRange: r1), NSValue(timeRange: r2)]
            )
        )
        XCTAssertEqual(avRange.startMs, 100_000)
        XCTAssertEqual(avRange.endMs, 160_000)
        XCTAssertNil(ApplePlayerSlotHandle.avSeekableRangeMs(currentTime: .invalid, seekableRanges: []))
    }

    // MARK: - T05: Live Viewer Capacity Lease Lifecycle

    func testT05ViewerCapacityLeaseEnforcesLimitAndLocalFilesConsumeZeroLeases() {
        let capacity = StreamCapacity(clockMs: { KotlinLong(value: 10_000) })
        let leases = AppleViewerCapacityLeases(capacity: capacity)
        let oneConn = ProviderQuota(account: "acct-single", limit: 1)

        XCTAssertFalse(leases.ownsLease(slotId: 0))

        let gen0 = leases.beginOpen(slotId: 0)
        var slot0Preempted = false
        let res0 = leases.acquire(
            slotId: 0,
            generation: gen0,
            quota: oneConn,
            isAudible: { KotlinBoolean(bool: true) },
            onPreempted: { slot0Preempted = true }
        )
        XCTAssertEqual(res0, .acquired)
        XCTAssertTrue(leases.ownsLease(slotId: 0))
        XCTAssertFalse(slot0Preempted)

        // Second viewer on the same 1-connection account must hit LIMIT_REACHED.
        let gen1 = leases.beginOpen(slotId: 1)
        let res1 = leases.acquire(
            slotId: 1,
            generation: gen1,
            quota: oneConn,
            isAudible: { KotlinBoolean(bool: false) },
            onPreempted: {}
        )
        XCTAssertEqual(res1, .limitReached)
        XCTAssertFalse(leases.ownsLease(slotId: 1))

        // Releasing slot 0 frees the account so slot 1 can acquire.
        leases.release(slotId: 0)
        XCTAssertFalse(leases.ownsLease(slotId: 0))
        let gen1Retry = leases.beginOpen(slotId: 1)
        let res1Retry = leases.acquire(
            slotId: 1,
            generation: gen1Retry,
            quota: oneConn,
            isAudible: { KotlinBoolean(bool: true) },
            onPreempted: {}
        )
        XCTAssertEqual(res1Retry, .acquired)
        XCTAssertTrue(leases.ownsLease(slotId: 1))
        leases.releaseAll()
        XCTAssertFalse(leases.ownsLease(slotId: 1))

        // Engine slot starts with no capacity lease until a network quota is acquired.
        let engine = ApplePlaybackEngine()
        let slot = engine.acquireSlot(slotId: 0)
        XCTAssertFalse(slot.ownsCapacityLease())
        engine.releaseSlot(slotId: 0)
    }

    // MARK: - U02: Background PiP Ended Opaque Token Callback

    func testU02BackgroundPipCallbackCarriesOpaqueToken() {
        let engine = ApplePlaybackEngine()
        var receivedToken: Int64?
        engine.onSlot0PipEnded = { token in
            receivedToken = token
        }
        engine.setSlot0PipOwnerToken(7)
        XCTAssertEqual(engine.currentSlot0PipOwnerToken(), 7)
        engine.onSlot0PipEnded?(engine.currentSlot0PipOwnerToken())
        XCTAssertEqual(receivedToken, 7)

        // Clearing with a stale token must NOT disturb the newer active token.
        engine.setSlot0PipOwnerToken(8)
        engine.clearSlot0PipOwnerToken(matching: 7)
        XCTAssertEqual(engine.currentSlot0PipOwnerToken(), 8)
        engine.clearSlot0PipOwnerToken(matching: 8)
        XCTAssertNil(engine.currentSlot0PipOwnerToken())
    }

    // MARK: - U04: AVPlayer -> MPVKit Semantic Track Handoff

    func testU04SemanticTrackHandoffDistinguishesDescriptiveForcedSdhAndExplicitOff() {
        let englishMain = AppleModelBuilders.shared.makeMediaTrackOption(
            groupIndex: 0, trackIndex: 0, label: "English", language: "en-US",
            isSelected: false, trackType: 1, rawLabel: "English", channelCount: 6,
            mimeType: "eac3", isDefault: true, trackId: "1", isForced: false, isHearingImpaired: false
        )
        let englishDescriptive = AppleModelBuilders.shared.makeMediaTrackOption(
            groupIndex: 0, trackIndex: 1, label: "English Audio Description", language: "en-US",
            isSelected: true, trackType: 1, rawLabel: "English AD", channelCount: 2,
            mimeType: "aac", isDefault: false, trackId: "2", isForced: false, isHearingImpaired: false
        )
        let frenchForcedSub = AppleModelBuilders.shared.makeMediaTrackOption(
            groupIndex: 1, trackIndex: 0, label: "French Forced", language: "fr-CA",
            isSelected: true, trackType: 3, rawLabel: "French Forced", channelCount: 0,
            mimeType: "srt", isDefault: false, trackId: "10", isForced: true, isHearingImpaired: false
        )
        let frenchSdhSub = AppleModelBuilders.shared.makeMediaTrackOption(
            groupIndex: 1, trackIndex: 1, label: "French SDH", language: "fr-CA",
            isSelected: false, trackType: 3, rawLabel: "French SDH", channelCount: 0,
            mimeType: "srt", isDefault: false, trackId: "11", isForced: false, isHearingImpaired: true
        )

        // Match English Audio Description specifically (must NOT collapse onto English Main).
        let matchedAudio = AppleModelBuilders.shared.matchHandoffTrack(
            languageTag: "en-US",
            role: "descriptive",
            title: "English AD",
            channelCount: 2,
            isForced: false,
            isSdh: false,
            isExplicitOff: false,
            candidates: [englishMain, englishDescriptive]
        )
        XCTAssertEqual(matchedAudio, "2")

        // Match Forced subtitle specifically (must NOT collapse onto SDH).
        let matchedForced = AppleModelBuilders.shared.matchHandoffTrack(
            languageTag: "fr-CA",
            role: "forced",
            title: "French Forced",
            channelCount: 0,
            isForced: true,
            isSdh: false,
            isExplicitOff: false,
            candidates: [frenchForcedSub, frenchSdhSub]
        )
        XCTAssertEqual(matchedForced, "10")

        // Explicit subtitle off must return nil and preserve sid="no" via PendingMpvTrackHandoff.
        let matchedOff = AppleModelBuilders.shared.matchHandoffTrack(
            languageTag: "",
            role: "",
            title: "",
            channelCount: 0,
            isForced: false,
            isSdh: false,
            isExplicitOff: true,
            candidates: [frenchForcedSub, frenchSdhSub]
        )
        XCTAssertNil(matchedOff)

        let slotState = PlayerSlotState(
            slotId: 0,
            channelId: "vod-1",
            isLive: false,
            isMultiView: false,
            format: .auto,
            status: .ready,
            playWhenReady: false,
            isPlaying: false,
            isBuffering: false,
            isSeekable: true,
            firstFrameRendered: true,
            videoWidth: 1920,
            videoHeight: 1080,
            videoFps: 24,
            videoFpsFloat: 23.976,
            displayAspectRatio: 16.0 / 9.0,
            audioTracks: [englishMain, englishDescriptive],
            subtitleTracks: [frenchForcedSub, frenchSdhSub],
            cues: [],
            errorCode: .none,
            errorMessage: nil,
            prepGen: 1,
            currentStreamUrl: "https://example.invalid/video.m3u8",
            preferExtensionAudio: false,
            hasMediaItem: true,
            hasMediaSession: true,
            formatFlipAttempted: false,
            audioExtensionRetryAttempted: false,
            codecRetryAttempted: false,
            backupDnsAttempted: false,
            jellyfinTranscodeFallbackAttempted: false,
            hdrFormat: "SDR",
            isConnecting: false,
            audioGainPercent: 100,
            activeEngineBackend: "AVPlayer",
            dolbyVisionProfile: 0,
            audioObjectFormat: "",
            isImaxEnhanced: false,
            isRadio: false
        )
        let handoff = ApplePlayerSlotHandle.buildPendingMpvTrackHandoff(
            generation: 5,
            slotState: slotState,
            selectedSubtitleOverride: "no",
            audioRoleByTrackId: ["2": "descriptive"],
            wasPaused: true
        )
        XCTAssertEqual(handoff.generation, 5)
        XCTAssertTrue(handoff.wasPaused)
        XCTAssertEqual(handoff.audio?.role, "descriptive")
        XCTAssertEqual(handoff.audio?.languageTag, "en-US")
        XCTAssertEqual(handoff.subtitle?.isExplicitOff, true)
    }

    // MARK: - U05 & U06: tvOS Focus Completeness, Ended Phase Replay & Play Guard

    func testU05PlayerFocusTargetCoversAllControlsAndEndedPhaseTargetsRestart() {
        typealias Focus = SavedRecordingPlayerSheet.PlayerFocusTarget
        let expectedControls: Set<Focus> = [
            .back, .playPause, .seekBack, .seekForward, .prevPart, .nextPart,
            .aspect, .tracks, .stats, .restart, .endedBack, .videoSurface, .skipCommercial, .retry,
        ]
        XCTAssertEqual(Set(Focus.allCases), expectedControls)
        XCTAssertTrue(Focus.seekBack.isChromeControl)
        XCTAssertTrue(Focus.tracks.isChromeControl)
        XCTAssertFalse(Focus.restart.isChromeControl)
        XCTAssertEqual(
            Focus.target(controls: true, tracks: false, failed: false, commercial: false, ended: true),
            .restart
        )
        XCTAssertNil(
            Focus.target(controls: true, tracks: true, failed: false, commercial: false, ended: true)
        )
    }

    func testU06PostEofReplayHelperAndEndedSlotPlayGuard() {
        // Single-part rewind from 120s back 15s -> part 0 @ 105s.
        let singleRewind = SavedRecordingReplayHelper.resolvePostEofTarget(
            currentPartIndex: 0,
            requestedPartMs: 105_000,
            partCount: 1,
            knownDurations: [0: 120_000]
        )
        XCTAssertEqual(singleRewind, .init(partIndex: 0, partPositionMs: 105_000))

        // Multi-part rewind across boundary from part 1 (-10s before part 1 start) -> part 0 @ 50s.
        let crossPartRewind = SavedRecordingReplayHelper.resolvePostEofTarget(
            currentPartIndex: 1,
            requestedPartMs: -10_000,
            partCount: 2,
            knownDurations: [0: 60_000, 1: 45_000]
        )
        XCTAssertEqual(crossPartRewind, .init(partIndex: 0, partPositionMs: 50_000))

        // Calling play() on an ended slot must NOT flip isPlaying = true.
        let engine = ApplePlaybackEngine()
        let slot = engine.acquireSlot(slotId: 0)
        let engineCfg = PlayerEngineConfig(
            liveBufferProfile: .normal,
            audioOutputMode: .auto,
            videoDecoderMode: .hardware,
            abrPolicy: .autoAbr,
            tunneledPlayback: false,
            stereoDownmix: false,
            afrMode: .seamlessOnly,
            audioSyncOffsetMs: 0,
            multiViewTileCount: 1,
            liveBackBufferMs: 0,
            liveTimeshiftSec: 0,
            broadcastLoudnessMode: .off,
            audioGainPercent: 100,
            playbackEnginePreference: .auto,
            doviProfile7Mode: DoviProfile7Mode.companion.fromString(raw: "CONVERT_TO_8_1"),
            pgsHdrBrightnessPercent: 70,
            useLibassForAss: true,
            forceTrueHdPassthrough: false,
            plexAudioPassthroughCodecs: PlayerEngineConfig.Companion.shared.DEFAULT_PLEX_PASSTHROUGH_CODECS,
            plexSubtitlePolicy: .clientSideNeverBurn
        )
        let cfg = AppleModelBuilders.shared.makeRecordingPlaybackConfig(
            recordingId: "rec-ended",
            startPositionMs: nil,
            engineConfig: engineCfg,
            aspectMode: .fit
        )
        engine.beginOrUpdateSlotOpening(slotId: 0, config: cfg, streamUrl: "file:///tmp/rec.ts")
        engine.notifyStreamEnded(slotId: 0)
        XCTAssertEqual(engine.slotState(slotId: 0)?.status, .ended)
        XCTAssertEqual(engine.slotState(slotId: 0)?.isPlaying, false)

        slot.play()
        XCTAssertEqual(engine.slotState(slotId: 0)?.status, .ended)
        XCTAssertEqual(engine.slotState(slotId: 0)?.isPlaying, false)
        engine.releaseSlot(slotId: 0)
    }

    // MARK: - D04: Companion HTTP 503 vs HTTP 404 & Segment Manifest Decoding

    func testD04Companion503PreservesPart0While404AllowsDirectSmbFallback() throws {
        XCTAssertTrue(
            AppleDvrBridge.shouldUseCompanionPart0(
                part0Probe: .transientUnavailable(httpStatus: 503),
                hasDirectSmb: true
            )
        )
        XCTAssertTrue(
            AppleDvrBridge.shouldUseCompanionPart0(
                part0Probe: .transientUnavailable(httpStatus: 502),
                hasDirectSmb: true
            )
        )
        XCTAssertTrue(
            AppleDvrBridge.shouldUseCompanionPart0(
                part0Probe: .available,
                hasDirectSmb: true
            )
        )
        XCTAssertFalse(
            AppleDvrBridge.shouldUseCompanionPart0(
                part0Probe: .notFound,
                hasDirectSmb: true
            )
        )
        XCTAssertTrue(
            AppleDvrBridge.shouldUseCompanionPart0(
                part0Probe: .notFound,
                hasDirectSmb: false
            )
        )

        let json = """
        {
          "id": "rec-d04",
          "channelId": "ch-1",
          "sourceId": "src-1",
          "channelTitle": "News",
          "title": "Evening Broadcast",
          "startMs": 1000,
          "endMs": 2000,
          "status": "Complete",
          "detail": "",
          "partCount": 2,
          "manifestRevision": "rev-7",
          "segments": [
            {"segmentId": "seg_nas_0", "partIndex": 0, "storage": "NAS", "availability": "UNREACHABLE", "fileName": "part0.ts", "sizeBytes": 0},
            {"segmentId": "seg_local_part1.ts", "partIndex": 1, "storage": "LOCAL", "availability": "PRESENT", "fileName": "part1.ts", "sizeBytes": 4096}
          ]
        }
        """
        let decoded = try JSONDecoder().decode(CompanionRecordingItem.self, from: Data(json.utf8))
        XCTAssertEqual(decoded.manifestRevision, "rev-7")
        XCTAssertEqual(decoded.segments?.count, 2)
        XCTAssertEqual(decoded.segments?[0].segmentId, "seg_nas_0")
        XCTAssertEqual(decoded.segments?[0].partIndex, 0)
        XCTAssertEqual(decoded.segments?[0].isAvailable, false)
        XCTAssertEqual(decoded.segments?[1].segmentId, "seg_local_part1.ts")
        XCTAssertEqual(decoded.segments?[1].partIndex, 1)
        XCTAssertEqual(decoded.segments?[1].isAvailable, true)
    }

    // MARK: - D06: Reminder Notification Epoch Extraction

    #if !os(tvOS)
    func testD06ReminderNotificationCarriesAndExtractsTriggerEpochSec() throws {
        let reminder = ReminderEntity(
            reminderId: "rem-d06",
            title: "Kickoff",
            subtitle: "Channel 1",
            channelId: "ch-1",
            gameId: "g-99",
            triggerEpochSec: 1_750_000_600,
            fired: false
        )
        let content = AppleReminderBridge.shared.buildContent(for: reminder)
        let tap = try XCTUnwrap(
            AppleReminderBridge.reminderTap(
                action: UNNotificationDefaultActionIdentifier,
                info: content.userInfo
            )
        )
        XCTAssertEqual(tap.reminderId, "rem-d06")
        XCTAssertEqual(tap.channelId, "ch-1")
        XCTAssertEqual(tap.gameId, "g-99")
        XCTAssertEqual(tap.triggerEpochSec, 1_750_000_600)

        // NSNumber bridging (how UNNotification delivers plist integers) also extracts cleanly.
        let bridgedInfo: [AnyHashable: Any] = [
            "reminderId": "rem-d06",
            "channelId": "ch-1",
            "gameId": "",
            "triggerEpochSec": NSNumber(value: Int64(1_750_000_900)),
        ]
        let bridgedTap = try XCTUnwrap(
            AppleReminderBridge.reminderTap(
                action: UNNotificationDefaultActionIdentifier,
                info: bridgedInfo
            )
        )
        XCTAssertEqual(bridgedTap.triggerEpochSec, 1_750_000_900)

        // Legacy notifications lacking triggerEpochSec still parse with nil triggerEpochSec.
        let legacyTap = try XCTUnwrap(
            AppleReminderBridge.reminderTap(
                action: UNNotificationDefaultActionIdentifier,
                info: ["reminderId": "rem-old", "channelId": "ch-1"]
            )
        )
        XCTAssertNil(legacyTap.triggerEpochSec)
    }
    #endif

    // MARK: - G01 / G02 / G03: Local Media Security, Signed-Out Nav, Copy Chooser & Diagnostics

    func testG01LocalMediaSecurityConfinementAndSignedOutNavigation() throws {
        defer { AppleStreamSecurity.clearGrantedLocalMediaForTesting() }

        // Use a writable sandbox location outside Dialbird's default local roots (tmp/ and Caches/Dialbird/)
        // so both iOS/iPadOS and tvOS Simulators exercise user-granted security-scoped confinement.
        let cachesDir = try XCTUnwrap(FileManager.default.urls(for: .cachesDirectory, in: .userDomainMask).first)
        let tempBase = cachesDir
            .appendingPathComponent("dialbird_g01_outside_\(UUID().uuidString)", isDirectory: true)
        let grantedDir = tempBase.appendingPathComponent("Movies", isDirectory: true)
        let siblingDir = tempBase.appendingPathComponent("MoviesSecret", isDirectory: true)
        let insideMovie = grantedDir.appendingPathComponent("Film.mkv")
        let outsideSiblingMovie = siblingDir.appendingPathComponent("Private.mkv")
        let singleFileGrant = tempBase.appendingPathComponent("Standalone.mp4")
        let singleFileSibling = tempBase.appendingPathComponent("OtherStandalone.mp4")

        try FileManager.default.createDirectory(at: grantedDir, withIntermediateDirectories: true)
        try FileManager.default.createDirectory(at: siblingDir, withIntermediateDirectories: true)
        defer { try? FileManager.default.removeItem(at: tempBase) }

        // Before granting, temporary outside paths are rejected.
        XCTAssertFalse(AppleStreamSecurity.isAllowedLocalMediaFileURL(insideMovie))
        XCTAssertFalse(AppleStreamSecurity.isAllowedLocalMediaFileURL(singleFileGrant))

        // Registering a directory grant admits its descendants only, never sibling prefix-collision directories.
        AppleStreamSecurity.registerGrantedLocalMediaRoot(id: "root-1", url: grantedDir)
        XCTAssertTrue(AppleStreamSecurity.isAllowedLocalMediaFileURL(insideMovie))
        XCTAssertFalse(AppleStreamSecurity.isAllowedLocalMediaFileURL(outsideSiblingMovie))

        // Registering a single-file grant admits strictly that exact file and never its siblings.
        AppleStreamSecurity.registerGrantedLocalMediaFile(id: "file-1", url: singleFileGrant)
        XCTAssertTrue(AppleStreamSecurity.isAllowedLocalMediaFileURL(singleFileGrant))
        XCTAssertFalse(AppleStreamSecurity.isAllowedLocalMediaFileURL(singleFileSibling))

        // Traversal guard blocks parent escapes.
        XCTAssertNotNil(AppleLocalMediaBookmarkManager.resolveSafeChildURL(rootURL: grantedDir, relativePath: "Film.mkv"))
        XCTAssertNil(AppleLocalMediaBookmarkManager.resolveSafeChildURL(rootURL: grantedDir, relativePath: "../MoviesSecret/Private.mkv"))
        XCTAssertNil(AppleLocalMediaBookmarkManager.resolveSafeChildURL(rootURL: grantedDir, relativePath: "/etc/passwd"))

        // Local-media-only signed-out onboarding skips all server/IPTV steps and exposes .localLibrary.
        let localOnly = EnabledAppModules(
            iptvLive: false, sportsHub: false, dvrRecordings: false, iptvVod: false,
            plex: false, jellyfin: false, pinPlexRail: false, localMedia: true
        )
        XCTAssertTrue(AppleOnboardingPlanner.hasPrimaryModule(localOnly))
        XCTAssertEqual(
            AppleOnboardingPlanner.resolveSteps(modules: localOnly),
            [.welcomeLanguage, .modules, .ready]
        )
        let nav = AppleNavPolicy.visibleSections(modules: localOnly, showOnDemandTab: false)
        XCTAssertTrue(nav.contains(where: { $0.section == .localLibrary }))
        XCTAssertTrue(AppleNavPolicy.keepShell(section: .localLibrary, playerOpen: true, profileBlocked: false))
    }

    func testG02AndG03DiagnosticsSliceEquatabilityAndRedaction() {
        let route1 = PlaybackRouteSummary(
            sessionId: "sess-1",
            selectionRevision: 1,
            providerKind: "LOCAL_FILE",
            routeTier: .localFile,
            requestedMethod: "DirectPlay",
            confirmedMethod: "DirectPlay",
            requestedVideoCodec: "hevc",
            confirmedVideoCodec: "hevc",
            confirmedAudioCodec: "eac3",
            activeTrackSummary: "en 5.1",
            conversionReason: "",
            confirmedPositionMs: KotlinLong(value: 42_000),
            pendingSeekPositionMs: nil,
            lastAckProgressMs: nil,
            pendingOutboxState: "",
            tunerWaitActive: false,
            unavailableSubtitleNote: "",
            serverDeclaredMethod: "DirectPlay",
            observedVideoCodec: "hevc",
            conversionEvidence: .serverDeclaredCopy,
            tuneTiming: nil
        )
        let sliceA = ApplePlaybackDiagnosticsSlice(
            state: PlaybackDiagnosticsUiState(
                routeSummary: route1,
                viewerExplanation: "Direct Play (Local File)",
                recoveryEvents: []
            )
        )
        let sliceB = ApplePlaybackDiagnosticsSlice(
            state: PlaybackDiagnosticsUiState(
                routeSummary: route1,
                viewerExplanation: "Direct Play (Local File)",
                recoveryEvents: [
                    PlaybackRecoveryEvent(
                        sessionId: "sess-1",
                        selectionRevision: 1,
                        action: .swDecoderFallback,
                        detailCode: "vt_err",
                        timestampMs: 1_000,
                        repeatCount: 1
                    )
                ]
            )
        )
        XCTAssertNotEqual(sliceA, sliceB)
        XCTAssertEqual(sliceA.routeSummary?.routeTier, .localFile)
        XCTAssertEqual(sliceB.recoveryEvents.count, 1)

        // G02: WorkCopyOption and UnifiedWorkCopyGroup preserve distinct provider copies.
        let copyLocal = WorkCopyOption(
            copyKey: "local:ed1",
            workGroupKey: "imdb:tt0133093",
            sourceKind: .localFile,
            accountScope: "local",
            itemId: "ed1",
            mediaSourceId: "",
            editionLabel: "4K Remux",
            title: "The Matrix",
            durationMs: 8_160_000,
            resumePositionMs: 120_000,
            available: .available,
            requiresConversion: false,
            conversionSummary: "",
            connectionCostRank: 0,
            qualityRank: 100,
            isPreferredSource: true,
            exclusionReason: "",
            timelineVerifiedCompatible: true,
            isManualGrouped: false,
            lastVerifiedEpochMs: 100,
            externalIds: ["imdb": "tt0133093"],
            underlyingItem: nil,
            posterUrl: "",
            profileId: "default",
            hasCaptions: true,
            hasAudioDescription: false,
            availableCapacity: true
        )
        let copyPlex = WorkCopyOption(
            copyKey: "plex:srv1:rk9",
            workGroupKey: "imdb:tt0133093",
            sourceKind: .plex,
            accountScope: "srv1",
            itemId: "rk9",
            mediaSourceId: "",
            editionLabel: "1080p",
            title: "The Matrix",
            durationMs: 8_160_000,
            resumePositionMs: 60_000,
            available: .available,
            requiresConversion: true,
            conversionSummary: "Audio transcode",
            connectionCostRank: 1,
            qualityRank: 80,
            isPreferredSource: false,
            exclusionReason: "",
            timelineVerifiedCompatible: true,
            isManualGrouped: false,
            lastVerifiedEpochMs: 100,
            externalIds: ["imdb": "tt0133093"],
            underlyingItem: nil,
            posterUrl: "",
            profileId: "default",
            hasCaptions: true,
            hasAudioDescription: false,
            availableCapacity: true
        )
        let group = UnifiedWorkCopyGroup(
            workGroupKey: "imdb:tt0133093",
            title: "The Matrix",
            editionLabel: "4K Remux",
            primaryCopy: copyLocal,
            copies: [copyLocal, copyPlex],
            highestExcludedReason: "",
            hasMultipleCopies: true,
            isManuallyGrouped: false,
            posterUrl: ""
        )
        XCTAssertTrue(group.hasMultipleCopies)
        XCTAssertEqual(group.copies.count, 2)
        XCTAssertEqual(group.primaryCopy.sourceKind, .localFile)
    }

    // MARK: - Round 2 Closure Tests (P06, U02, U04, T05, D04, T04, G03, S04, TuneTiming)

    func testP06NeverPromotesPendingTargetOnNilAndCorrelatesMpvSeekSequence() throws {
        var tracker = AppleSeekPositionTracker()
        tracker.reset(generation: 1)
        tracker.observeConfirmedTime(30_000, generation: 1)
        XCTAssertEqual(tracker.confirmedPositionMs(for: 1), 30_000)

        // Bug 1 regression: confirmSeek with nil or negative confirmedPositionMs MUST NOT promote pending targetMs.
        let seqA = try XCTUnwrap(tracker.beginSeek(generation: 1, targetMs: 120_000))
        XCTAssertNil(tracker.confirmSeek(generation: 1, sequence: seqA, confirmedPositionMs: nil))
        XCTAssertEqual(tracker.confirmedPositionMs(for: 1), 30_000)
        XCTAssertEqual(tracker.pendingSeekPositionMs(for: 1), 120_000)
        XCTAssertNil(tracker.confirmSeek(generation: 1, sequence: seqA, confirmedPositionMs: -500))
        XCTAssertEqual(tracker.confirmedPositionMs(for: 1), 30_000)
        XCTAssertEqual(tracker.pendingSeekPositionMs(for: 1), 120_000)

        // Bug 2 regression: MPV seek sequence correlation prevents delayed PLAYBACK_RESTART from seek A
        // from falsely confirming newer seek B.
        tracker.markSeekCommandCompleted(generation: 1, sequence: seqA, succeeded: true)
        let seqB = try XCTUnwrap(tracker.beginSeek(generation: 1, targetMs: 240_000))
        XCTAssertGreaterThan(seqB, seqA)

        // Delayed PLAYBACK_RESTART from seek A arrives while seek B has not completed its COMMAND_REPLY yet.
        tracker.markPlaybackRestartObserved(generation: 1)
        XCTAssertNil(tracker.confirmSeek(generation: 1, sequence: nil, confirmedPositionMs: 120_400, requireCompletedCommand: true))
        XCTAssertEqual(tracker.confirmedPositionMs(for: 1), 30_000)
        XCTAssertEqual(tracker.pendingSeekPositionMs(for: 1), 240_000)
        XCTAssertFalse(tracker.canConfirmPendingSeekFromTimePos(generation: 1))

        // Seek B's COMMAND_REPLY succeeds, then PLAYBACK_RESTART arrives with temporarily unavailable time-pos (nil).
        tracker.markSeekCommandCompleted(generation: 1, sequence: seqB, succeeded: true)
        tracker.markPlaybackRestartObserved(generation: 1)
        XCTAssertNil(tracker.confirmSeek(generation: 1, sequence: nil, confirmedPositionMs: nil, requireCompletedCommand: true))
        XCTAssertEqual(tracker.confirmedPositionMs(for: 1), 30_000)
        XCTAssertEqual(tracker.pendingSeekPositionMs(for: 1), 240_000)
        XCTAssertTrue(tracker.canConfirmPendingSeekFromTimePos(generation: 1))

        // Next valid finite time-pos confirms seek B at the exact backend-reported position.
        let confirmedB = tracker.confirmSeek(generation: 1, sequence: nil, confirmedPositionMs: 239_650, requireCompletedCommand: true)
        XCTAssertEqual(confirmedB, 239_650)
        XCTAssertEqual(tracker.confirmedPositionMs(for: 1), 239_650)
        XCTAssertNil(tracker.pendingSeekPositionMs(for: 1))

        // Failed/rejected seek C clears pending without mutating confirmedMs.
        let seqC = try XCTUnwrap(tracker.beginSeek(generation: 1, targetMs: 360_000))
        tracker.markSeekCommandCompleted(generation: 1, sequence: seqC, succeeded: false)
        XCTAssertEqual(tracker.confirmedPositionMs(for: 1), 239_650)
        XCTAssertNil(tracker.pendingSeekPositionMs(for: 1))

        // High-bit reply_userdata tagging separates MPV seek replies from loadfile openGeneration userdata.
        let encoded = ApplePlayerSlotHandle.encodeMpvSeekReplyUserdata(seqB)
        XCTAssertEqual(ApplePlayerSlotHandle.decodeMpvSeekSequence(fromReplyUserdata: encoded), seqB)
        XCTAssertNil(ApplePlayerSlotHandle.decodeMpvSeekSequence(fromReplyUserdata: 42))
    }

    func testU02OpaqueSavedRecordingPipSessionTokenRejectsStaleSession() {
        let suite = "com.dialbird.test.u02.\(UUID().uuidString)"
        defer { UserDefaults.standard.removePersistentDomain(forName: suite) }
        let tmpDb = FileManager.default.temporaryDirectory
            .appendingPathComponent("dialbird_u02_\(UUID().uuidString).db")
            .path
        defer { try? FileManager.default.removeItem(atPath: tmpDb) }

        let engine = ApplePlaybackEngine()
        let keychain = AppleKeychainStore(service: "com.dialbird.test.u02.\(UUID().uuidString)")
        let strings = AppleStringsBridge()
        let container = DialbirdAppleContainer(
            dbPath: tmpDb,
            playbackEngine: engine,
            isTvDevice: false,
            appVersion: "3.5.4",
            supportsPip: true,
            deviceModelName: "iPhoneTest",
            keychainStore: keychain,
            dvrDelegate: nil,
            lanBridgeDelegate: AppleLanBridge.shared,
            preferencesSuiteName: suite,
            strings: AppleStringsBridgeFactory.shared.create(delegate: strings),
            sportsBundleJsonLoader: { nil },
            onLocaleChanged: { _ in },
            onClearJellyfinArtworkCache: { },
            onClearPlexArtworkCache: { },
            dolbyVisionAvailable: { KotlinBoolean(bool: false) },
            onLocalPlaybackActive: { _ in },
            platformDownloadsDir: nil,
            vodDownloadPlatformHost: nil,
            reminderDelegate: nil
        )
        defer { container.dispose() }

        let token1 = container.beginSavedRecordingPipSession()
        XCTAssertGreaterThan(token1, 0)
        XCTAssertEqual(container.currentSavedRecordingPipToken(), token1)

        // Start a second saved-recording session; token2 must supersede token1.
        let token2 = container.beginSavedRecordingPipSession()
        XCTAssertGreaterThan(token2, token1)
        XCTAssertEqual(container.currentSavedRecordingPipToken(), token2)

        // Background while keeping saved-recording PiP active for session 2.
        container.onBackground(keepLiveAudioAlive: false, keepPictureInPicture: true)
        let revBefore = container.uiState.value.backgroundPipEndedRevision

        // Stale delayed PiP-ended callback carrying token1 or an unrelated native slot counter MUST be ignored.
        container.onPictureInPictureStoppedWhileBackgrounded(generation: KotlinLong(value: token1))
        container.onPictureInPictureStoppedWhileBackgrounded(generation: KotlinLong(value: 99_999))
        XCTAssertEqual(container.uiState.value.backgroundPipEndedRevision, revBefore)

        // Exact token2 callback stops backgrounded session 2 and increments revision once.
        container.onPictureInPictureStoppedWhileBackgrounded(generation: KotlinLong(value: token2))
        XCTAssertEqual(container.uiState.value.backgroundPipEndedRevision, revBefore + 1)
    }

    func testU04IndependentAudioSubtitleHandoffAndUserIntentOverrides() {
        let englishMain = AppleModelBuilders.shared.makeMediaTrackOption(
            groupIndex: 0, trackIndex: 0, label: "English", language: "en-US",
            isSelected: false, trackType: 1, rawLabel: "English", channelCount: 6,
            mimeType: "eac3", isDefault: true, trackId: "1", isForced: false, isHearingImpaired: false
        )
        let englishAd = AppleModelBuilders.shared.makeMediaTrackOption(
            groupIndex: 0, trackIndex: 1, label: "English AD", language: "en-US",
            isSelected: false, trackType: 1, rawLabel: "English AD", channelCount: 2,
            mimeType: "aac", isDefault: false, trackId: "2", isForced: false, isHearingImpaired: false
        )
        let frenchSdh = AppleModelBuilders.shared.makeMediaTrackOption(
            groupIndex: 1, trackIndex: 0, label: "French SDH", language: "fr-CA",
            isSelected: false, trackType: 3, rawLabel: "French SDH", channelCount: 0,
            mimeType: "srt", isDefault: false, trackId: "11", isForced: false, isHearingImpaired: true
        )
        let frenchForced = AppleModelBuilders.shared.makeMediaTrackOption(
            groupIndex: 1, trackIndex: 1, label: "French Forced", language: "fr-CA",
            isSelected: false, trackType: 3, rawLabel: "French Forced", channelCount: 0,
            mimeType: "srt", isDefault: false, trackId: "10", isForced: true, isHearingImpaired: false
        )

        let audioDesc = PendingMpvTrackDescriptor(
            languageTag: "en-US", role: "descriptive", title: "English AD",
            channelCount: 2, isForced: false, isSdh: false, isExplicitOff: false
        )
        let subDesc = PendingMpvTrackDescriptor(
            languageTag: "fr-CA", role: "forced", title: "French Forced",
            channelCount: 0, isForced: true, isSdh: false, isExplicitOff: false
        )

        // Scenario 1: Audio arrives before external subtitles settle; audio resolves WITHOUT dropping pendingSubtitle.
        var handoff = PendingMpvTrackHandoff(
            generation: 9,
            audio: audioDesc,
            subtitle: subDesc,
            wasPaused: true,
            createdAtUptimeSec: 100.0,
            timeoutSec: 5.0
        )
        let step1 = handoff.resolveAvailableTracks(
            audioTracks: [englishMain, englishAd],
            subtitleTracks: [],
            nowUptimeSec: 100.5
        )
        XCTAssertEqual(step1.matchedAudioTrackId, "2")
        XCTAssertNil(step1.matchedSubtitleTrackId)
        XCTAssertTrue(step1.shouldApplyPaused)
        XCTAssertNil(handoff.pendingAudio)
        XCTAssertNotNil(handoff.pendingSubtitle)
        XCTAssertFalse(handoff.isFullyResolved)

        // Embedded subtitle arrives first without matching the late sidecar -> pendingSubtitle remains armed.
        let step2 = handoff.resolveAvailableTracks(
            audioTracks: [englishMain, englishAd],
            subtitleTracks: [frenchSdh],
            nowUptimeSec: 101.0
        )
        XCTAssertNil(step2.matchedSubtitleTrackId)
        XCTAssertNotNil(handoff.pendingSubtitle)
        XCTAssertFalse(step2.shouldApplyPaused)

        // Sidecar subtitle arrives -> matches independently and completes handoff.
        let step3 = handoff.resolveAvailableTracks(
            audioTracks: [englishMain, englishAd],
            subtitleTracks: [frenchSdh, frenchForced],
            nowUptimeSec: 101.4
        )
        XCTAssertEqual(step3.matchedSubtitleTrackId, "10")
        XCTAssertTrue(handoff.isFullyResolved)

        // Scenario 2: User calls play() and selects audio during load -> stale wasPaused & audio handoff are cleared,
        // while pending subtitle handoff is preserved!
        var overrideHandoff = PendingMpvTrackHandoff(
            generation: 10,
            audio: audioDesc,
            subtitle: subDesc,
            wasPaused: true,
            createdAtUptimeSec: 200.0,
            timeoutSec: 5.0
        )
        overrideHandoff.recordUserPlayPauseOverride()
        overrideHandoff.recordUserTrackSelection(isAudio: true)
        XCTAssertTrue(overrideHandoff.userOverrodePlayPauseDuringHandoff)
        XCTAssertTrue(overrideHandoff.userSelectedAudioDuringHandoff)
        XCTAssertFalse(overrideHandoff.userSelectedSubtitleDuringHandoff)
        XCTAssertNil(overrideHandoff.pendingAudio)
        XCTAssertNotNil(overrideHandoff.pendingSubtitle)

        let overridePlan = overrideHandoff.resolveAvailableTracks(
            audioTracks: [englishMain, englishAd],
            subtitleTracks: [frenchSdh, frenchForced],
            nowUptimeSec: 200.5
        )
        XCTAssertNil(overridePlan.matchedAudioTrackId)
        XCTAssertFalse(overridePlan.shouldApplyPaused)
        XCTAssertEqual(overridePlan.matchedSubtitleTrackId, "10")
        XCTAssertTrue(overrideHandoff.isFullyResolved)

        // Scenario 3: Timeout cleans up permanently missing subtitle tracks cleanly.
        var expiring = PendingMpvTrackHandoff(
            generation: 11,
            audio: nil,
            subtitle: subDesc,
            wasPaused: false,
            createdAtUptimeSec: 300.0,
            timeoutSec: 5.0
        )
        _ = expiring.resolveAvailableTracks(audioTracks: [englishMain], subtitleTracks: [], nowUptimeSec: 306.0)
        XCTAssertTrue(expiring.isFullyResolved)
    }

    @inline(never)
    private func createAndDropEngineAndSlot(
        releaseExplicitly: Bool
    ) -> (engine: () -> ApplePlaybackEngine?, slot: () -> ApplePlayerSlotHandle?) {
        weak var weakEngine: ApplePlaybackEngine?
        weak var weakSlot: ApplePlayerSlotHandle?
        autoreleasepool {
            let engine = ApplePlaybackEngine()
            let slot = engine.acquireSlot(slotId: 0) as? ApplePlayerSlotHandle
            XCTAssertEqual(engine.description, "ApplePlaybackEngine")
            XCTAssertEqual(slot?.description, "ApplePlayerSlotHandle(slotId: 0)")
            XCTAssertNotNil(slot)
            XCTAssertEqual(slot?.capacityLeaseState(), .unmetered)
            weakEngine = engine
            weakSlot = slot
            if releaseExplicitly {
                engine.releaseAll()
            }
        }
        return ({ weakEngine }, { weakSlot })
    }

    private func drainKotlinGcUntil(_ condition: () -> Bool, timeoutSec: TimeInterval = 3.0) {
        let deadline = Date().addingTimeInterval(timeoutSec)
        while !condition() && Date() < deadline {
            autoreleasepool {
                AppleRuntimeGcHelper.shared.collect()
            }
            RunLoop.main.run(until: Date(timeIntervalSinceNow: 0.02))
        }
    }

    func testT05WeakRefLifetimeDeallocationAndCapacityLeaseTriState() {
        // Part 1: Explicit releaseAll() deallocates engine + slot with zero retain cycles and zero SIGSEGV.
        let explicitRefs = createAndDropEngineAndSlot(releaseExplicitly: true)
        drainKotlinGcUntil { explicitRefs.engine() == nil && explicitRefs.slot() == nil }
        XCTAssertNil(explicitRefs.engine())
        XCTAssertNil(explicitRefs.slot())

        // Part 2: Dropping engine + slot WITHOUT calling releaseAll() must STILL deallocate cleanly
        // (proving weak `ownerEngine` breaks the Kotlin capacityEngine retain cycle and `deinit` never crashes).
        let implicitRefs = createAndDropEngineAndSlot(releaseExplicitly: false)
        drainKotlinGcUntil { implicitRefs.engine() == nil && implicitRefs.slot() == nil }
        XCTAssertNil(implicitRefs.engine())
        XCTAssertNil(implicitRefs.slot())

        // Part 3: Tri-state capacityLeaseState() distinguishes UNMETERED, HELD, and LOST.
        let capacity = StreamCapacity(clockMs: { KotlinLong(value: 20_000) })
        let leases = AppleViewerCapacityLeases(capacity: capacity)
        let quota = ProviderQuota(account: "acct-tristate", limit: 1)
        XCTAssertEqual(leases.leaseState(slotId: 0), .unmetered)
        let gen = leases.beginOpen(slotId: 0)
        XCTAssertEqual(
            leases.acquire(slotId: 0, generation: gen, quota: quota, isAudible: { KotlinBoolean(bool: true) }, onPreempted: {}),
            .acquired
        )
        XCTAssertEqual(leases.leaseState(slotId: 0), .held)
        leases.release(slotId: 0)
        XCTAssertEqual(leases.leaseState(slotId: 0), .lost)
        leases.forget(slotId: 0)
        XCTAssertEqual(leases.leaseState(slotId: 0), .unmetered)
    }

    func testD04CompanionSegmentAddressingAndMissingVsUnreachableClassification() {
        let segPath = LanDvrCompanionClient.buildCompanionStreamPath(
            encodedRecordingId: "rec-99",
            partIndex: 0,
            segmentId: "seg_nas_0",
            manifestRevision: "rev-42"
        )
        XCTAssertEqual(segPath, "/api/dvr/recordings/rec-99/stream?segment=seg_nas_0&rev=rev-42")

        let childPath = LanDvrCompanionClient.buildCompanionStreamPath(
            encodedRecordingId: "rec-99",
            partIndex: 1,
            segmentId: "seg_local_1",
            manifestRevision: "rev-42",
            nestedRelPath: "hls/index.m3u8"
        )
        XCTAssertEqual(childPath, "/api/dvr/recordings/rec-99/stream/hls/index.m3u8?segment=seg_local_1&rev=rev-42")

        let legacyPath = LanDvrCompanionClient.buildCompanionStreamPath(
            encodedRecordingId: "rec-99",
            partIndex: 2
        )
        XCTAssertEqual(legacyPath, "/api/dvr/recordings/rec-99/stream?part=2")

        // Part 0 absent + Part 1 present MUST keep slot 0 as part 0 (.absent) and slot 1 as part 1 (.present)
        // without ever shifting part 1 into slot 0.
        let item = CompanionRecordingItem(
            id: "rec-99",
            channelId: "ch-1",
            sourceId: "src-1",
            channelTitle: "News",
            title: "Evening News",
            startMs: 1_000,
            endMs: 2_000,
            status: Recording.Companion.shared.PARTIAL,
            detail: "",
            streamReady: true,
            partCount: 2,
            segments: [
                CompanionSegmentItem(segmentId: "seg_local_1", partIndex: 1, storage: "LOCAL", availability: "PRESENT"),
                CompanionSegmentItem(segmentId: "seg_nas_0", partIndex: 0, storage: "NAS", availability: "ABSENT")
            ],
            manifestRevision: "rev-42"
        )
        let parts = LanDvrCompanionClient.buildPlaybackParts(for: item) { idx, segId, rev in
            "http://127.0.0.1:9999/tok/rec-99/\(idx)/stream.ts?seg=\(segId ?? "")&rev=\(rev ?? "")"
        }
        XCTAssertEqual(parts.count, 2)
        XCTAssertEqual(parts[0].partIndex, 0)
        XCTAssertEqual(parts[0].segmentId, "seg_nas_0")
        XCTAssertEqual(parts[0].manifestRevision, "rev-42")
        XCTAssertEqual(parts[0].availability, .absent)
        XCTAssertEqual(parts[1].partIndex, 1)
        XCTAssertEqual(parts[1].segmentId, "seg_local_1")
        XCTAssertEqual(parts[1].availability, .present)

        // HTTP 404/410 (confirmed missing segment) vs HTTP 503 (temporarily unreachable NAS).
        XCTAssertEqual(LanDvrCompanionClient.classifyStreamHttpStatus(404), .notFound)
        XCTAssertEqual(LanDvrCompanionClient.classifyStreamHttpStatus(410), .notFound)
        XCTAssertEqual(LanDvrCompanionClient.classifyStreamHttpStatus(503), .transientUnavailable(httpStatus: 503))
        XCTAssertEqual(
            SavedRecordingPlayerSheet.classifyPlaybackError(partAvailability: .absent, httpStatus: 404),
            .missingSegment
        )
        XCTAssertEqual(
            SavedRecordingPlayerSheet.classifyPlaybackError(partAvailability: .unreachable, httpStatus: 503),
            .unreachableStorage
        )
    }

    func testT04LiveBoundsG03ConversionEvidenceTuneTimingAndS04OutboxProvider() {
        // T04: Live scrubber strictly uses backend SeekableRangeMs (e.g. 90s..100s) and confirmed clock.
        let bounds = LiveTimelineBounds.resolve(
            isLive: true,
            liveRange: SeekableRangeMs(startMs: 90_000, endMs: 100_000),
            confirmedPosMs: 96_000,
            pendingSeekMs: nil,
            fallbackPositionMs: 20_000,
            fallbackDurationMs: 120_000
        )
        XCTAssertTrue(bounds.isLiveWindow)
        XCTAssertEqual(bounds.minMs, 90_000)
        XCTAssertEqual(bounds.maxMs, 100_000)
        XCTAssertEqual(bounds.currentMs, 96_000)
        XCTAssertEqual(bounds.behindLiveMs, 4_000)

        // G03: ConversionEvidence.unknown NEVER yields a "Video converted" label.
        XCTAssertNil(ApplePlaybackDiagnosticsFormatter.conversionLabelKey(for: .unknown))
        XCTAssertNil(ApplePlaybackDiagnosticsFormatter.conversionLabelKey(for: nil))
        XCTAssertEqual(
            ApplePlaybackDiagnosticsFormatter.conversionLabelKey(for: .serverDeclaredCopy),
            "player_diag_conversion_copy"
        )
        XCTAssertEqual(
            ApplePlaybackDiagnosticsFormatter.conversionLabelKey(for: .serverDeclaredTranscode),
            "player_diag_conversion_server_transcode"
        )
        XCTAssertEqual(
            ApplePlaybackDiagnosticsFormatter.conversionLabelKey(for: .decoderObservedTranscode),
            "player_diag_conversion_decoder_transcode"
        )

        // TuneTimingBreakdown formatting.
        var timing = AppleTuneTimingState(requestStartMs: 1_000)
        timing.mark(.responseHeaders, nowMs: 1_120)
        timing.mark(.firstPacket, nowMs: 1_250)
        timing.mark(.firstKeyframe, nowMs: 1_400)
        timing.mark(.firstDecodedFrame, nowMs: 1_510)
        timing.mark(.firstRenderedFrame, nowMs: 1_550)
        let summary = ApplePlaybackDiagnosticsFormatter.tuneTimingSummary(timing.toKotlin())
        XCTAssertEqual(summary, "HDR 120ms · PKT 250ms · KEY 400ms · DEC 510ms · RND 550ms")

        // S04: Outbox provider badge distinguishes Jellyfin vs Plex entries.
        let jfEntry = PlexOfflineProgressOutboxEntity(
            profileId: "default",
            plexUserUuid: "user-1",
            serverMachineId: "jellyfin:srv-abc",
            ratingKey: "item-1",
            positionMs: 10_000,
            durationMs: 60_000,
            markedWatched: false,
            updatedAtEpochMs: 100,
            syncedAtEpochMs: nil,
            retryCount: 0,
            lastError: "",
            syncState: PlexOfflineProgressOutboxEntity.companion.SYNC_STATE_CONFLICT,
            failedOperation: "",
            lastHttpStatus: 0,
            timelineSyncedAtEpochMs: 0,
            actionType: PlexOfflineProgressOutboxEntity.companion.ACTION_PROGRESS,
            baselineKnown: false,
            baselineWatched: false,
            baselinePositionMs: 0,
            baselineLastPlayedMs: 0,
            lastConfirmedPositionMs: 0,
            lastConfirmedEpochMs: 0,
            conflictRemoteWatched: false,
            conflictRemotePositionMs: 25_000,
            conflictRemoteLastPlayedMs: 0,
            mediaSourceId: "",
            providerServerId: "srv-abc",
            lastAttemptEpochMs: 0,
            queueRevision: 1
        )
        let plexEntry = PlexOfflineProgressOutboxEntity(
            profileId: "default",
            plexUserUuid: "user-1",
            serverMachineId: "plex-machine-99",
            ratingKey: "rk-1",
            positionMs: 10_000,
            durationMs: 60_000,
            markedWatched: false,
            updatedAtEpochMs: 100,
            syncedAtEpochMs: nil,
            retryCount: 0,
            lastError: "",
            syncState: PlexOfflineProgressOutboxEntity.companion.SYNC_STATE_BLOCKED,
            failedOperation: "",
            lastHttpStatus: 0,
            timelineSyncedAtEpochMs: 0,
            actionType: PlexOfflineProgressOutboxEntity.companion.ACTION_PROGRESS,
            baselineKnown: false,
            baselineWatched: false,
            baselinePositionMs: 0,
            baselineLastPlayedMs: 0,
            lastConfirmedPositionMs: 0,
            lastConfirmedEpochMs: 0,
            conflictRemoteWatched: false,
            conflictRemotePositionMs: 0,
            conflictRemoteLastPlayedMs: 0,
            mediaSourceId: "",
            providerServerId: "",
            lastAttemptEpochMs: 0,
            queueRevision: 1
        )
        XCTAssertEqual(SettingsView.outboxProviderKey(for: jfEntry), "jellyfin_label")
        XCTAssertEqual(SettingsView.outboxProviderKey(for: plexEntry), "plex_label")
    }

    // MARK: - Wave 4b Regression Tests (C-H8, C-H10, C-H11, C-H12, C-M19, C-M22, G02, T05, TuneTiming)

    func testFirstSeekAfterStreamChangeIgnoresPriorRestarts() throws {
        var tracker = AppleSeekPositionTracker()
        tracker.reset(generation: 1)
        tracker.observeConfirmedTime(5_000, generation: 1)
        let first = try XCTUnwrap(tracker.beginSeek(generation: 1, targetMs: 20_000))
        tracker.markSeekCommandCompleted(generation: 1, sequence: first, succeeded: true, nowUptimeSec: 10)
        let second = try XCTUnwrap(tracker.beginSeek(generation: 1, targetMs: 40_000))
        XCTAssertEqual(tracker.priorRestartsExpected, 1)

        tracker.reset(generation: 2)
        XCTAssertEqual(tracker.priorRestartsExpected, 0)
        XCTAssertNil(tracker.pendingSeekPositionMs(for: 2))
        XCTAssertNil(tracker.confirmedPositionMs(for: 2))
        let current = try XCTUnwrap(tracker.beginSeek(generation: 2, targetMs: 80_000))
        tracker.markSeekCommandCompleted(generation: 2, sequence: current, succeeded: true, nowUptimeSec: 11)
        tracker.markSeekCommandCompleted(generation: 1, sequence: second, succeeded: false, nowUptimeSec: 11.01)
        tracker.markPlaybackRestartObserved(generation: 1, nowUptimeSec: 11.02)
        XCTAssertFalse(tracker.canConfirmPendingSeekFromTimePos(generation: 2, nowUptimeSec: 11.03))

        // A single restart must confirm immediately, well before either fallback can fire.
        tracker.markPlaybackRestartObserved(generation: 2, nowUptimeSec: 11.04)
        XCTAssertEqual(tracker.confirmSeek(
            generation: 2, sequence: nil, confirmedPositionMs: 79_975,
            requireCompletedCommand: true, nowUptimeSec: 11.05
        ), 79_975)
    }

    func testLateSeekCompletionCannotOverwriteConfirmedTimeAfterCancellation() throws {
        var tracker = AppleSeekPositionTracker()
        tracker.reset(generation: 1)
        tracker.observeConfirmedTime(5_000, generation: 1)
        let seek = try XCTUnwrap(tracker.beginSeek(generation: 1, targetMs: 20_000))
        tracker.cancelSeek(generation: 1, sequence: seek)
        XCTAssertNil(tracker.confirmSeek(generation: 1, sequence: seek, confirmedPositionMs: 20_100))
        XCTAssertEqual(tracker.confirmedPositionMs(for: 1), 5_000)
    }

    func testCH12MpvSeekCorrelationFalseConfirmPreReplyAndFallbacks() throws {
        // 1. Delayed PLAYBACK_RESTART from Seek A after Seek B COMMAND_REPLY succeeds MUST NOT confirm Seek B.
        var tracker = AppleSeekPositionTracker()
        tracker.reset(generation: 1)
        tracker.observeConfirmedTime(10_000, generation: 1)

        let seqA = try XCTUnwrap(tracker.beginSeek(generation: 1, targetMs: 60_000))
        tracker.markSeekCommandCompleted(generation: 1, sequence: seqA, succeeded: true, nowUptimeSec: 100.0)
        let seqB = try XCTUnwrap(tracker.beginSeek(generation: 1, targetMs: 180_000))
        XCTAssertEqual(tracker.priorRestartsExpected, 1)
        tracker.markSeekCommandCompleted(generation: 1, sequence: seqB, succeeded: true, nowUptimeSec: 100.1)

        // Seek A's delayed PLAYBACK_RESTART arrives AFTER Seek B's COMMAND_REPLY succeeded.
        tracker.markPlaybackRestartObserved(generation: 1, nowUptimeSec: 100.2)
        XCTAssertEqual(tracker.priorRestartsExpected, 0)
        XCTAssertFalse(tracker.canConfirmPendingSeekFromTimePos(generation: 1, nowUptimeSec: 100.2))
        XCTAssertNil(tracker.confirmSeek(generation: 1, sequence: nil, confirmedPositionMs: 60_200, requireCompletedCommand: true, nowUptimeSec: 100.2))
        XCTAssertEqual(tracker.confirmedPositionMs(for: 1), 10_000)

        // Coalesced restart fallback allows confirmation once coalesceFallbackSec elapses.
        XCTAssertTrue(tracker.canConfirmPendingSeekFromTimePos(generation: 1, nowUptimeSec: 101.3))
        XCTAssertEqual(tracker.confirmSeek(generation: 1, sequence: nil, confirmedPositionMs: 179_900, requireCompletedCommand: true, nowUptimeSec: 101.3), 179_900)

        // 2. PLAYBACK_RESTART arriving BEFORE COMMAND_REPLY MUST NOT deadlock time-pos once reply arrives.
        let seqC = try XCTUnwrap(tracker.beginSeek(generation: 1, targetMs: 240_000))
        tracker.markPlaybackRestartObserved(generation: 1, nowUptimeSec: 200.0)
        XCTAssertFalse(tracker.canConfirmPendingSeekFromTimePos(generation: 1, nowUptimeSec: 200.0))
        tracker.markSeekCommandCompleted(generation: 1, sequence: seqC, succeeded: true, nowUptimeSec: 200.1)
        XCTAssertTrue(tracker.canConfirmPendingSeekFromTimePos(generation: 1, nowUptimeSec: 200.1))
        XCTAssertEqual(tracker.confirmSeek(generation: 1, sequence: nil, confirmedPositionMs: 240_100, requireCompletedCommand: true, nowUptimeSec: 200.1), 240_100)

        // 3. Missing PLAYBACK_RESTART falls back after missingRestartFallbackSec.
        let seqD = try XCTUnwrap(tracker.beginSeek(generation: 1, targetMs: 300_000))
        tracker.markSeekCommandCompleted(generation: 1, sequence: seqD, succeeded: true, nowUptimeSec: 300.0)
        XCTAssertFalse(tracker.canConfirmPendingSeekFromTimePos(generation: 1, nowUptimeSec: 301.0))
        XCTAssertTrue(tracker.canConfirmPendingSeekFromTimePos(generation: 1, nowUptimeSec: 302.6))

        // 4. Dropped updateMpv command cancels pending seek cleanly without mutating confirmedMs.
        tracker.cancelSeek(generation: 1, sequence: seqD)
        XCTAssertNil(tracker.pendingSeekPositionMs(for: 1))
        XCTAssertEqual(tracker.confirmedPositionMs(for: 1), 240_100)
        XCTAssertEqual(tracker.priorRestartsExpected, 0)

        // 5. Stale failed reply for earlier seek decrements priorRestartsExpected without cancelling newer seek.
        let seqE = try XCTUnwrap(tracker.beginSeek(generation: 1, targetMs: 320_000))
        let seqF = try XCTUnwrap(tracker.beginSeek(generation: 1, targetMs: 340_000))
        XCTAssertEqual(tracker.priorRestartsExpected, 1)
        tracker.markSeekCommandCompleted(generation: 1, sequence: seqE, succeeded: false, nowUptimeSec: 400.0)
        XCTAssertEqual(tracker.priorRestartsExpected, 0)
        XCTAssertEqual(tracker.pendingSeekPositionMs(for: 1), 340_000)
        tracker.markSeekCommandCompleted(generation: 1, sequence: seqF, succeeded: true, nowUptimeSec: 400.1)
        tracker.markPlaybackRestartObserved(generation: 1, nowUptimeSec: 400.2)
        XCTAssertTrue(tracker.canConfirmPendingSeekFromTimePos(generation: 1, nowUptimeSec: 400.2))

        // 6. Seek A -> Seek B -> cancel B -> Seek C preserves Seek A's un-restarted count (#43 #2).
        var cancelTracker = AppleSeekPositionTracker()
        cancelTracker.reset(generation: 2)
        cancelTracker.observeConfirmedTime(5_000, generation: 2)
        let rA = try XCTUnwrap(cancelTracker.beginSeek(generation: 2, targetMs: 50_000))
        cancelTracker.markSeekCommandCompleted(generation: 2, sequence: rA, succeeded: true, nowUptimeSec: 500.0)
        let rB = try XCTUnwrap(cancelTracker.beginSeek(generation: 2, targetMs: 90_000))
        XCTAssertEqual(cancelTracker.priorRestartsExpected, 1)
        cancelTracker.cancelSeek(generation: 2, sequence: rB)
        XCTAssertNil(cancelTracker.pendingSeekPositionMs(for: 2))
        XCTAssertEqual(cancelTracker.priorRestartsExpected, 1)
        let rC = try XCTUnwrap(cancelTracker.beginSeek(generation: 2, targetMs: 140_000))
        cancelTracker.markSeekCommandCompleted(generation: 2, sequence: rC, succeeded: true, nowUptimeSec: 500.1)
        // Seek A's delayed restart must be absorbed without confirming Seek C.
        cancelTracker.markPlaybackRestartObserved(generation: 2, nowUptimeSec: 500.2)
        XCTAssertEqual(cancelTracker.priorRestartsExpected, 0)
        XCTAssertNil(cancelTracker.confirmSeek(generation: 2, sequence: nil, confirmedPositionMs: 50_100, requireCompletedCommand: true, nowUptimeSec: 500.2))
        // Seek C's own restart confirms Seek C.
        cancelTracker.markPlaybackRestartObserved(generation: 2, nowUptimeSec: 500.3)
        XCTAssertEqual(cancelTracker.confirmSeek(generation: 2, sequence: nil, confirmedPositionMs: 139_900, requireCompletedCommand: true, nowUptimeSec: 500.3), 139_900)
    }

    func testCH11AlignedCompanionPartsNeverShiftSlotOnNilUrl() throws {
        let item = CompanionRecordingItem(
            id: "rec-align",
            channelId: "ch-1",
            sourceId: "src-1",
            channelTitle: "News",
            title: "Evening News",
            startMs: 1_000,
            endMs: 2_000,
            status: Recording.Companion.shared.PARTIAL,
            detail: "",
            streamReady: true,
            partCount: 2,
            segments: [
                CompanionSegmentItem(segmentId: "seg_nas_0", partIndex: 0, storage: "NAS", availability: "ABSENT"),
                CompanionSegmentItem(segmentId: "seg_local_1", partIndex: 1, storage: "LOCAL", availability: "PRESENT")
            ],
            manifestRevision: "rev-7"
        )
        let aligned = try XCTUnwrap(AppleDvrBridge.alignedCompanionPlaybackParts(for: item) { partIdx, _, _ in
            partIdx == 0 ? nil : "http://127.0.0.1:9999/tok/rec-align/1/stream.ts"
        })
        XCTAssertEqual(aligned.urls.count, 2)
        XCTAssertEqual(aligned.companionParts.count, 2)
        XCTAssertEqual(aligned.urls[0], "")
        XCTAssertEqual(aligned.companionParts[0].partIndex, 0)
        XCTAssertEqual(aligned.companionParts[0].availability, .absent)
        XCTAssertEqual(aligned.urls[1], "http://127.0.0.1:9999/tok/rec-align/1/stream.ts")
        XCTAssertEqual(aligned.companionParts[1].partIndex, 1)
        XCTAssertEqual(aligned.companionParts[1].availability, .present)

        // All-nil URLs return nil so caller falls through cleanly.
        XCTAssertNil(AppleDvrBridge.alignedCompanionPlaybackParts(for: item) { _, _, _ in nil })
    }

    func testCM22Http409ClassifiedAsConflictNotGenericDecodeError() {
        XCTAssertEqual(LanDvrCompanionClient.classifyStreamHttpStatus(409), .conflict(httpStatus: 409))
        XCTAssertEqual(
            SavedRecordingPlayerSheet.classifyPlaybackError(partAvailability: .present, httpStatus: 409),
            .conflict
        )
        XCTAssertEqual(
            SavedRecordingPlayerSheet.classifyPlaybackError(partAvailability: .absent, httpStatus: 404),
            .missingSegment
        )
        XCTAssertEqual(
            SavedRecordingPlayerSheet.classifyPlaybackError(partAvailability: .unreachable, httpStatus: 503),
            .unreachableStorage
        )
    }

    func testCH8PartialDamagePersonalizationRepairPolicyAndG02KeyNormalization() {
        let partialDamage = PersonalizationHealthState(
            watchlistDamaged: true,
            watchlistRecoverableCount: 0,
            followedDamaged: true,
            followedRecoverableCount: 3,
            message: "corrupt",
            canKeepRecoverableWatchlist: false,
            canKeepRecoverableFollowed: true,
            watchlistRecoveryTruncated: false,
            followedRecoveryTruncated: true
        )
        let policy = SettingsView.personalizationRepairPolicy(health: partialDamage)
        XCTAssertTrue(policy.watchlistDamaged)
        XCTAssertTrue(policy.followedDamaged)
        XCTAssertFalse(policy.canKeepWatchlist)
        XCTAssertTrue(policy.canKeepFollowed)
        XCTAssertFalse(policy.watchlistRecoveryTruncated)
        XCTAssertTrue(policy.followedRecoveryTruncated)
        XCTAssertTrue(policy.anyDamagedWithoutRecoverableBase)

        XCTAssertEqual(WorkCopyChooserSheet.normalizedManualTargetGroupId("isolated:abc-123"), "manual:abc-123")
        XCTAssertEqual(WorkCopyChooserSheet.normalizedManualTargetGroupId("manual:xyz"), "manual:xyz")
    }

    func testCH10MandatorySubtitleWarningAndCM19PipSentinelAndTuneTimingNoBackfill() throws {
        let sidecarsJson = """
        [{"streamId":7,"language":"en","languageCode":"en","displayTitle":"English Forced","codec":"srt","url":"","isDefault":false,"isForced":true,"isHearingImpaired":false,"role":"forced","acquisitionState":"MISSING","isMandatory":true,"localFileName":"","mimeType":"application/x-subrip","providerKind":"jellyfin","unavailableReason":"missing_delivery_url","isUserSelected":false}]
        """
        let dl = VodDownloadEntity(
            downloadId: "dl-1", profileId: "default", sourceId: "jellyfin", itemKind: "movie", itemId: "item-1",
            seriesId: nil, seasonNumber: 0, episodeNumber: 0, title: "Film", subtitle: "", posterUrl: "",
            streamRef: "", localPath: "/tmp/film.mp4", bytesDownloaded: 100, totalBytes: 100,
            status: VodDownloadEntity.companion.STATUS_COMPLETED, errorDetail: "", updatedAtEpochMs: 1,
            downloadMode: "ORIGINAL", subtitleSidecarsJson: sidecarsJson, markersJson: "[]",
            plexServerMachineId: "jellyfin:srv", plexUserUuid: "user", localPosterPath: "", localBackdropPath: ""
        )
        let warning = VodDownloadManager.companion.missingMandatorySubtitleWarning(entry: dl)
        XCTAssertNotNil(warning)
        XCTAssertTrue(warning?.contains("English Forced") == true)

        XCTAssertEqual(AppModel.resolvedPipEndedToken(captured: nil, isSinglePlayerOpen: false), 0)
        XCTAssertNil(AppModel.resolvedPipEndedToken(captured: nil, isSinglePlayerOpen: true))
        XCTAssertEqual(AppModel.resolvedPipEndedToken(captured: 42, isSinglePlayerOpen: false), 42)

        // NIT: Observing a late stage MUST NOT backfill earlier unobserved stage timestamps.
        var timing = AppleTuneTimingState(requestStartMs: 1_000)
        timing.mark(.firstRenderedFrame, nowMs: 1_550)
        XCTAssertNil(timing.responseHeadersMs)
        XCTAssertNil(timing.firstPacketMs)
        XCTAssertNil(timing.firstKeyframeMs)
        XCTAssertNil(timing.firstDecodedFrameMs)
        XCTAssertEqual(timing.firstRenderedFrameMs, 1_550)
        XCTAssertEqual(ApplePlaybackDiagnosticsFormatter.tuneTimingSummary(timing.toKotlin()), "RND 550ms")
    }

    func testT05WeakOwnerEngineAcquiresAndReleasesQuotaLeaseViaOpen() async throws {
        let engine = ApplePlaybackEngine()
        let slot = try XCTUnwrap(engine.acquireSlot(slotId: 0) as? ApplePlayerSlotHandle)
        let engineConfig = PlayerEngineConfig(
            liveBufferProfile: .normal,
            audioOutputMode: .auto,
            videoDecoderMode: .hardware,
            abrPolicy: .autoAbr,
            tunneledPlayback: false,
            stereoDownmix: false,
            afrMode: .seamlessOnly,
            audioSyncOffsetMs: 0,
            multiViewTileCount: 1,
            liveBackBufferMs: 0,
            liveTimeshiftSec: 0,
            broadcastLoudnessMode: .off,
            audioGainPercent: 100,
            playbackEnginePreference: .auto,
            doviProfile7Mode: DoviProfile7Mode.companion.fromString(raw: "CONVERT_TO_8_1"),
            pgsHdrBrightnessPercent: 70,
            useLibassForAss: true,
            forceTrueHdPassthrough: false,
            plexAudioPassthroughCodecs: PlayerEngineConfig.Companion.shared.DEFAULT_PLEX_PASSTHROUGH_CODECS,
            plexSubtitlePolicy: .clientSideNeverBurn
        )
        let config = SlotPlaybackConfig(
            channelId: "ch-t05-open", isLive: true, isMultiView: false, forcedFormat: .auto,
            playWhenReady: false, startPositionMs: nil, isVodReplay: false, bypassVodDiskCache: true,
            preserveTrackOverrides: false, preferExtensionAudio: false, enableMediaSession: false,
            engineConfig: engineConfig, aspectMode: .fit, videoDecoderOverride: nil,
            loudnessMode: .off, backupDnsAttempted: false, externalSubtitles: [], subtitlesDisabled: false
        )
        let request = ResolvedPlaybackRequest(
            url: "", userAgent: "", headers: [:], resolvePortalLink: nil,
            quota: ProviderQuota(account: "acct-weak-owner", limit: 1), allowPrivateLan: false,
            resolvePortalLinkSuspend: nil, drmConfig: nil, preferredEngine: .auto
        )
        XCTAssertEqual(slot.capacityLeaseState(), .unmetered)
        try await AppleSlotOpener.shared.openSlot(handle: slot, request: request, config: config)
        XCTAssertEqual(slot.capacityLeaseState(), .held)
        XCTAssertTrue(slot.ownsCapacityLease())
        engine.releaseSlot(slotId: 0)
        XCTAssertEqual(slot.capacityLeaseState(), .unmetered)
    }
}
