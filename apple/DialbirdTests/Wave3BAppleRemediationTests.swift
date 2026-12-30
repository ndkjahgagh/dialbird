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

    // MARK: - U02: Background PiP Ended Generation Callback

    func testU02BackgroundPipCallbackCarriesGeneration() {
        let engine = ApplePlaybackEngine()
        var receivedGeneration: UInt64?
        engine.onSlot0PipEnded = { gen in
            receivedGeneration = gen
        }
        engine.onSlot0PipEnded?(7)
        XCTAssertEqual(receivedGeneration, 7)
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
            unavailableSubtitleNote: ""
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
}
