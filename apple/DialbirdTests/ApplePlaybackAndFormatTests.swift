import XCTest
import AVFoundation
import CoreMedia
import Metal
import QuartzCore
import UIKit
import Security
import DialbirdCore
@testable import Dialbird

final class ApplePlaybackAndFormatTests: XCTestCase {
    @MainActor
    func testEarlySeekReplacesPendingResumeEvenWhenSeekingToZero() throws {
        let engine = ApplePlaybackEngine()
        defer { engine.releaseSlot(slotId: 0) }
        let slot = try XCTUnwrap(engine.acquireSlot(slotId: 0) as? ApplePlayerSlotHandle)
        slot.backend = .none // The playback proxy is still registering.
        slot.pendingAvStartPositionMs = (slot.openGeneration, 92_000)
        slot.seekTo(positionMs: 107_000)
        XCTAssertEqual(slot.pendingAvStartPositionMs?.positionMs, 107_000)
        slot.backend = .avPlayer
        slot.seekTo(positionMs: 0)
        XCTAssertEqual(slot.pendingAvStartPositionMs?.generation, slot.openGeneration)
        XCTAssertEqual(slot.pendingAvStartPositionMs?.positionMs, 0)
        slot.openGeneration &+= 1
        XCTAssertNil(slot.pendingAvStartPositionMs)
    }

    func testAnamorphicTrickplaySheetsUseTheDecodedBudgetWithoutStretchingSquareSheets() {
        XCTAssertEqual(TrickplaySpriteCache.sheetPixelLimit(width: 3520, height: 1980, columns: 10, rows: 10), 2730)
        XCTAssertEqual(TrickplaySpriteCache.sheetPixelLimit(width: 1980, height: 3520, columns: 10, rows: 10), 2730)
        XCTAssertEqual(TrickplaySpriteCache.sheetPixelLimit(width: 320, height: 180, columns: 1, rows: 1), 320)
    }

    func testPictureInPictureOnlyBelongsToTheSinglePrimaryPlayer() {
        XCTAssertTrue(ApplePlayerSlotHandle.primaryPipEligible(slotId: 0, isMultiView: false))
        XCTAssertFalse(ApplePlayerSlotHandle.primaryPipEligible(slotId: 0, isMultiView: true))
        XCTAssertFalse(ApplePlayerSlotHandle.primaryPipEligible(slotId: 1, isMultiView: false))
        XCTAssertFalse(ApplePlayerSlotHandle.primaryPipEligible(slotId: 0, isMultiView: nil))
    }

    func testRemoteSeekClampsVodAndRejectsLiveUnknownAndInvalidPositions() {
        func seek(_ seconds: Double, duration: Int64? = 90_000, live: Bool = false) -> Int64? {
            ApplePlayerSlotHandle.remoteSeekPositionMs(seconds: seconds, durationMs: duration, isLive: live)
        }
        XCTAssertEqual(seek(-15), 0)
        XCTAssertEqual(seek(42.375), 42_375)
        XCTAssertEqual(seek(130), 90_000)
        XCTAssertEqual(seek(.greatestFiniteMagnitude), 90_000)
        XCTAssertNil(seek(.infinity))
        XCTAssertNil(seek(.nan))
        XCTAssertNil(seek(12, duration: nil))
        XCTAssertNil(seek(12, duration: 0))
        XCTAssertNil(seek(12, live: true))
    }

    func testSeekAcrossDiscontinuousAvBuffersNeverReportsAnEarlierRange() {
        func seconds(_ value: Int64) -> CMTime { CMTime(value: value, timescale: 1) }
        let ranges = [NSValue(timeRange: CMTimeRange(start: seconds(0), duration: seconds(10))),
                      NSValue(timeRange: CMTimeRange(start: seconds(80), duration: seconds(15)))]
        XCTAssertEqual(ApplePlayerSlotHandle.avBufferedPositionMs(position: seconds(85), loadedRanges: ranges), 95_000)
        XCTAssertEqual(ApplePlayerSlotHandle.avBufferedPositionMs(position: seconds(75), loadedRanges: ranges), 75_000)
        XCTAssertEqual(ApplePlayerSlotHandle.avBufferedPositionMs(position: .invalid, loadedRanges: ranges), 0)
    }

    func testAdjustedHlsOnlyUsesSoftwareStackWhenItIsLinked() {
        func backend(linked: Bool, adjusted: Bool) -> String {
            ApplePlayerSlotHandle.resolveBackendName(forUrlString: "https://example.invalid/live.m3u8",
                preference: .auto, hasLibmpv: linked, requiresPictureAdjustments: adjusted)
        }
        XCTAssertEqual(backend(linked: true, adjusted: true), "libmpv")
        XCTAssertEqual(backend(linked: true, adjusted: false), "AVPlayer")
        XCTAssertEqual(backend(linked: false, adjusted: true), "AVPlayer")
    }

    func testThermalDiagnosticsReflectSeriousAndCriticalPressure() {
        XCTAssertEqual(ApplePlayerSlotHandle.thermalSeverity(.nominal), 0)
        XCTAssertEqual(ApplePlayerSlotHandle.thermalSeverity(.fair), 1)
        XCTAssertEqual(ApplePlayerSlotHandle.thermalSeverity(.serious), 3)
        XCTAssertEqual(ApplePlayerSlotHandle.thermalSeverity(.critical), 4)
    }

    func testVideoCodecAndColorPrimariesAloneDoNotInventHdrOrImax() {
        let sample = AppleStreamFormatClassifier.classify(primaries: "bt.2020", videoCodec: "hvc1",
            audioCodec: "dts", audioTrackTitle: "p2", mediaTitle: "Climax")
        XCTAssertEqual(sample.videoCodec, "hvc1")
        XCTAssertEqual(sample.hdrFormat, "SDR")
        XCTAssertFalse(sample.isImaxEnhanced)
    }

    func testSheetBoundsAndCaptionOptions() {
        XCTAssertEqual(TrickplaySpriteCache.sheetPixelLimit(width: 8192, height: 8192, columns: 10, rows: 10), 2048)
        XCTAssertNil(TrickplaySpriteCache.sheetPixelLimit(width: 8193, height: 8192, columns: 10, rows: 10))
        XCTAssertNil(TrickplaySpriteCache.sheetPixelLimit(width: 120, height: 140, columns: 0, rows: 10))
        let opts = AppleMpvOptionBuilder.captionOptions(scale: 200, background: 0, edge: 1)
        XCTAssertEqual(opts["sub-scale"], "2.0")
        XCTAssertEqual(opts["sub-back-color"], "#00000000")
        XCTAssertEqual(opts["sub-border-size"], "2")
        XCTAssertEqual(opts["sub-shadow-offset"], "0")
    }

    func testAvCaptionsUseTheSameOpacityScaleAndShadowAsMpv() throws {
        let style = AppleCaptionStyle(scale: 130, background: 50, edge: 2)
        let attributes = try XCTUnwrap(style.textStyleRule()).textMarkupAttributes
        let color = try XCTUnwrap(attributes[kCMTextMarkupAttribute_BackgroundColorARGB as String] as? [Double])
        XCTAssertEqual(color, [0.5, 0, 0, 0])
        XCTAssertEqual(attributes[kCMTextMarkupAttribute_RelativeFontSize as String] as? Int, 130)
        XCTAssertEqual(attributes[kCMTextMarkupAttribute_CharacterEdgeStyle as String] as? String,
                       kCMTextMarkupCharacterEdgeStyle_DropShadow as String)
    }

    func testCaptionOpacityIsAlphaFirstAndShadowCanStandAlone() {
        for (percent, expected) in [(-1, "#00000000"), (0, "#00000000"), (50, "#80000000"),
                                    (100, "#FF000000"), (101, "#FF000000")] {
            let options = AppleMpvOptionBuilder.captionOptions(scale: 100, background: percent, edge: 0)
            XCTAssertEqual(options["sub-back-color"], expected)
            XCTAssertEqual(options["sub-border-style"], percent > 0 ? "background-box" : "outline-and-shadow")
        }
        let shadow = AppleMpvOptionBuilder.captionOptions(scale: 100, background: 0, edge: 2)
        XCTAssertEqual(shadow["sub-back-color"], "#FF000000")
        XCTAssertEqual(shadow["sub-border-style"], "outline-and-shadow")
        XCTAssertEqual(shadow["sub-shadow-offset"], "2")
    }

    @MainActor
    func testDetachedOrEmptyHostDoesNotResizeDrawable() {
        let view = AppleSlotRenderView(frame: CGRect(x: 0, y: 0, width: 101.25, height: 52.5))
        let size = CGSize(width: 200, height: 100)
        view.metalLayer.drawableSize = size
        view.layoutSubviews()
        XCTAssertEqual(view.metalLayer.drawableSize, size)
        let window = UIWindow(frame: view.bounds)
        window.addSubview(view)
        view.layoutSubviews()
        let scale = window.screen.scale
        let pixels = CGSize(width: (101.25 * scale).rounded(), height: (52.5 * scale).rounded())
        XCTAssertEqual(view.metalLayer.drawableSize, pixels)
        view.frame = .zero
        view.layoutSubviews()
        XCTAssertEqual(view.metalLayer.drawableSize, pixels)
    }

    @MainActor
    func testStackedSurfacesRestorePreviousOwnerAndSkipDismissedHosts() {
        let engine = ApplePlaybackEngine()
        defer { engine.releaseSlot(slotId: 0) }
        let preview = AppleVideoSurfaceView(frame: .zero)
        let full = AppleVideoSurfaceView(frame: .zero)
        let sheet = AppleVideoSurfaceView(frame: .zero)
        let render = engine.slotRenderViewOnMain(forSlotId: 0)
        engine.attachSurface(preview, forSlotId: 0, aspectMode: .fit)
        engine.attachSurface(full, forSlotId: 0, aspectMode: .fill)
        engine.attachSurface(sheet, forSlotId: 0, aspectMode: .ratio43)
        engine.attachSurface(preview, forSlotId: 0, aspectMode: .ratio169)
        XCTAssertTrue(render.superview === sheet)
        engine.detachSurface(full, forSlotId: 0)
        XCTAssertTrue(render.superview === sheet)
        engine.detachSurface(sheet, forSlotId: 0)
        XCTAssertTrue(render.superview === preview)
        XCTAssertEqual(preview.attachedAspectMode, .ratio169)
        engine.detachSurface(preview, forSlotId: 0)
        XCTAssertNil(render.superview)
    }

    @MainActor
    func testNewMpvBindingDoesNotOverwriteSwapchainFormat() throws {
        let engine = ApplePlaybackEngine()
        defer { engine.releaseSlot(slotId: 0) }
        let slot = try XCTUnwrap(engine.acquireSlot(slotId: 0) as? ApplePlayerSlotHandle)
        slot.backend = .mpv
        let view = AppleSlotRenderView(frame: .zero)
        view.metalLayer.pixelFormat = .bgra8Unorm
        slot.bindRenderView(view, aspectMode: .fit)
        XCTAssertEqual(view.metalLayer.pixelFormat, .bgra8Unorm)
    }

    override func setUp() {
        super.setUp()
        AppleCryptoBridge.shared.register()
        AppleSmbClient.shared.register()
        ApplePinnedHttpBridge.shared.register(provider: ApplePinnedHttpProvider.shared)
    }

    func testForwardBufferExcludesElapsedTimeAndSeekGaps() {
        func seconds(_ value: Int64) -> CMTime {
            CMTime(value: value, timescale: 1)
        }
        let ranges = [
            NSValue(timeRange: CMTimeRange(start: seconds(0), duration: seconds(10))),
            NSValue(timeRange: CMTimeRange(start: seconds(50), duration: seconds(14)))
        ]
        func ahead(_ position: CMTime) -> Int64 {
            ApplePlayerSlotHandle.avBufferAheadMs(position: position, loadedRanges: ranges)
        }
        XCTAssertEqual(ahead(seconds(60)), 4_000)
        XCTAssertEqual(ahead(seconds(50)), 14_000)
        XCTAssertEqual(ahead(seconds(30)), 0)
        XCTAssertEqual(ahead(seconds(64)), 0)
        XCTAssertEqual(ahead(.invalid), 0)
    }

    @MainActor
    func testAudioDiagnosticsUseMeasuredChannelsAndSampleRate() throws {
        let engine = ApplePlaybackEngine()
        defer { engine.releaseSlot(slotId: 0) }
        let slot = try XCTUnwrap(engine.acquireSlot(slotId: 0) as? ApplePlayerSlotHandle)
        slot.backend = .avPlayer
        var metrics = AppleFormatBadgeTelemetry()
        metrics.audioChannels = 1
        metrics.audioSampleRateHz = 44_100
        engine.updateFormatTelemetry(slotId: 0, metrics, bumpRevision: false)
        let mono = slot.snapshotDiagnostics()
        XCTAssertEqual(mono.audioChannels, 1)
        XCTAssertEqual(mono.audioSampleRateHz, 44_100)

        metrics.audioChannels = 6
        metrics.audioSampleRateHz = 96_000
        engine.updateFormatTelemetry(slotId: 0, metrics, bumpRevision: false)
        let surround = slot.snapshotDiagnostics()
        XCTAssertEqual(surround.audioChannels, 6)
        XCTAssertEqual(surround.audioSampleRateHz, 96_000)
    }

    @MainActor
    func testRebufferCountRequiresPlaybackAndIgnoresSeeksPausesAndOldEvents() throws {
        let engine = ApplePlaybackEngine()
        defer { engine.releaseSlot(slotId: 0) }
        let slot = try XCTUnwrap(engine.acquireSlot(slotId: 0) as? ApplePlayerSlotHandle)
        let generation = slot.currentOpenGeneration()
        func start() {
            slot.observeBufferState(generation: generation, playing: true, buffering: false, playbackStarted: true)
        }
        func waitForCache() {
            slot.observeBufferState(generation: generation, playing: false, buffering: true)
        }
        // Initial property notifications can precede the first rendered frame.
        slot.observeBufferState(generation: generation, playing: true, buffering: false)
        waitForCache()
        XCTAssertEqual(slot.snapshotDiagnostics().rebufferCount, 0)

        start()
        waitForCache()
        waitForCache()
        XCTAssertEqual(slot.snapshotDiagnostics().rebufferCount, 1)
        slot.observeBufferState(generation: generation, playing: true, buffering: false)
        waitForCache()
        XCTAssertEqual(slot.snapshotDiagnostics().rebufferCount, 2)

        start()
        slot.observeBufferState(generation: generation, playing: false, buffering: false)
        waitForCache()
        start()
        slot.beginSeek(generation: generation)
        waitForCache()
        XCTAssertEqual(slot.snapshotDiagnostics().rebufferCount, 2)
        start()
        waitForCache()
        XCTAssertEqual(slot.snapshotDiagnostics().rebufferCount, 3)

        slot.stop()
        XCTAssertEqual(slot.snapshotDiagnostics().rebufferCount, 0)
        start()
        waitForCache()
        XCTAssertEqual(slot.snapshotDiagnostics().rebufferCount, 0)
    }

    @MainActor
    func testRebindingAnSdrSurfacePreservesItsMetalFormat() throws {
        let engine = ApplePlaybackEngine()
        defer { engine.releaseSlot(slotId: 0) }
        let slot = try XCTUnwrap(engine.acquireSlot(slotId: 0) as? ApplePlayerSlotHandle)
        let view = engine.slotRenderViewOnMain(forSlotId: 0)
        slot.backend = .mpv
        slot.boundRenderView = view
        view.metalLayer.pixelFormat = .bgra8Unorm
        let sdrFormat = view.metalLayer.pixelFormat
        slot.bindRenderView(view, aspectMode: .fit)
        XCTAssertEqual(view.metalLayer.pixelFormat, sdrFormat)
    }

    func testMpvLogHttpDiagnosticsExtraction() throws {
        let p456 = ApplePlayerSlotHandle.extractMpvHttpDiagnostics(from: "[ffmpeg] HTTP error 456 ")
        XCTAssertEqual(p456.status, 456)

        let p429 = ApplePlayerSlotHandle.extractMpvHttpDiagnostics(from: "[ffmpeg] Server returned 429 Too Many Requests")
        XCTAssertEqual(p429.status, 429)

        let ra = ApplePlayerSlotHandle.extractMpvHttpDiagnostics(from: "Retry-After: 45")
        XCTAssertEqual(ra.retryAfter, "45")

        let ignored = ApplePlayerSlotHandle.extractMpvHttpDiagnostics(from: "Stream track 403kbps audio")
        XCTAssertNil(ignored.status)
    }

    func testAudioGainClampingAndEngineBackendSelection() throws {
        XCTAssertEqual(PlaybackConstants.shared.clampAudioGainPercent(percent: 50), 100)
        XCTAssertEqual(PlaybackConstants.shared.clampAudioGainPercent(percent: 100), 100)
        XCTAssertEqual(PlaybackConstants.shared.clampAudioGainPercent(percent: 165), 165)
        XCTAssertEqual(PlaybackConstants.shared.clampAudioGainPercent(percent: 275), 200)

        // libmpv scales volume 0..200% and mutes cleanly at 0.0 baseVolume.
        XCTAssertEqual(ApplePlayerSlotHandle.computeMpvVolumePercent(baseVolume: 1.0, audioGainPercent: 175), 175.0, accuracy: 0.01)
        XCTAssertEqual(ApplePlayerSlotHandle.computeMpvVolumePercent(baseVolume: 1.0, audioGainPercent: 250), 200.0, accuracy: 0.01)
        XCTAssertEqual(ApplePlayerSlotHandle.computeMpvVolumePercent(baseVolume: 0.0, audioGainPercent: 180), 0.0, accuracy: 0.01)

        // AVPlayer volume scales within 0..1 cleanly.
        XCTAssertEqual(ApplePlayerSlotHandle.computeAvPlayerVolume(baseVolume: 0.5, audioGainPercent: 150), 0.75, accuracy: 0.001)
        XCTAssertEqual(ApplePlayerSlotHandle.computeAvPlayerVolume(baseVolume: 1.0, audioGainPercent: 200), 1.0, accuracy: 0.001)

        // Engine backend selection honors AUTO, PRIMARY, and COMPATIBILITY.
        XCTAssertEqual(
            ApplePlayerSlotHandle.resolveBackendName(
                forUrlString: "https://cdn.example.com/live/stream.m3u8",
                preference: .auto,
                hasLibmpv: true
            ),
            "AVPlayer"
        )
        XCTAssertEqual(
            ApplePlayerSlotHandle.resolveBackendName(
                forUrlString: "https://cdn.example.com/live/stream.m3u8",
                preference: .compatibility,
                hasLibmpv: true
            ),
            "libmpv"
        )
        XCTAssertEqual(
            ApplePlayerSlotHandle.resolveBackendName(
                forUrlString: "https://cdn.example.com/live/stream.ts",
                preference: .primary,
                hasLibmpv: true
            ),
            "libmpv"
        )
        XCTAssertEqual(
            ApplePlayerSlotHandle.resolveBackendName(
                forUrlString: "https://cdn.example.com/live/stream.ts",
                preference: .auto,
                hasLibmpv: false
            ),
            "AVPlayer"
        )
        // Audio boost (>100%) routes HLS streams to libmpv whenever available since AVPlayer.volume caps at 1.0 (M3).
        XCTAssertEqual(
            ApplePlayerSlotHandle.resolveBackendName(
                forUrlString: "https://cdn.example.com/live/stream.m3u8",
                preference: .auto,
                hasLibmpv: true,
                requiresAudioBoost: true
            ),
            "libmpv"
        )
        XCTAssertEqual(
            ApplePlayerSlotHandle.resolveBackendName(
                forUrlString: "https://cdn.example.com/live/stream.m3u8",
                preference: .auto,
                hasLibmpv: false,
                requiresAudioBoost: true
            ),
            "AVPlayer"
        )

        let engine = ApplePlaybackEngine()
        let cfg = PlayerEngineConfig(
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
            audioGainPercent: 160,
            playbackEnginePreference: .compatibility,
            doviProfile7Mode: DoviProfile7Mode.companion.fromString(raw: "CONVERT_TO_8_1"),
            pgsHdrBrightnessPercent: 70,
            useLibassForAss: true,
            forceTrueHdPassthrough: false,
            plexAudioPassthroughCodecs: PlayerEngineConfig.Companion.shared.DEFAULT_PLEX_PASSTHROUGH_CODECS,
            plexSubtitlePolicy: .clientSideNeverBurn
        )
        let slotCfg = AppleModelBuilders.shared.makeRecordingPlaybackConfig(
            recordingId: "rec-gain-test",
            startPositionMs: nil,
            engineConfig: cfg,
            aspectMode: .fit
        )
        engine.beginOrUpdateSlotOpening(slotId: 0, config: slotCfg, streamUrl: "https://cdn.example.com/live/1.ts")
        engine.updateSlotEngineBackend(slotId: 0, backendName: "libmpv")
        XCTAssertEqual(engine.slotState(slotId: 0)?.audioGainPercent, 160)
        XCTAssertEqual(engine.slotState(slotId: 0)?.activeEngineBackend, "libmpv")

        let handle = engine.acquireSlot(slotId: 0)
        handle.setAudioGainPercent(percent: 240)
        XCTAssertEqual(engine.slotState(slotId: 0)?.audioGainPercent, 200)
        handle.setAudioGainPercent(percent: 40)
        XCTAssertEqual(engine.slotState(slotId: 0)?.audioGainPercent, 100)
        engine.releaseSlot(slotId: 0)
    }

    func testManualCatchupWindowResolutionAndDiagnosticsRedaction() throws {
        let nowSec: Int64 = 1_700_000_000
        let src = AppleModelBuilders.shared.makePlaylistSource(
            id: "src-cu",
            name: "Catchup Demo",
            sourceType: SourceType.xtream.name,
            classificationMode: ClassificationMode.rawProviderSmartFilter.name,
            priority: 0,
            maxConnections: 2,
            includeUnmatchedGroups: false,
            includeSportsReplayVod: false,
            userAgent: "",
            epgOffsetMinutes: 0,
            enabled: true,
            includedGroupsJson: nil
        )
        let secrets = AppleModelBuilders.shared.makeSourceSecrets(
            playlistUrl: "",
            epgUrl: "",
            xtreamBaseUrl: "https://iptv.example.com",
            xtreamBackupBaseUrl: "",
            xtreamUsername: "demoUserCu",
            xtreamPassword: "demoPassCuSecret",
            portalUrl: "",
            portalMac: "",
            portalUser: "",
            portalPassword: "",
            hdhomerunHost: "",
            dispatcharrUrl: "",
            dispatcharrProfile: "",
            dispatcharrApiUsername: "",
            dispatcharrApiPassword: "",
            dispatcharrApiToken: "",
            exportHeaderName: "",
            exportHeaderValue: "",
            configuredMaxConnections: nil,
            sharedConnectionAccount: "",
            xtreamFallbackBaseUrls: []
        )
        let ch = ChannelEntity(
            channelId: "ch-cu-1",
            sourceId: "src-cu",
            streamRef: "xtream:live:4455",
            tvgId: "news.us",
            tvgIdLower: "news.us",
            tvgName: "News HD",
            title: "News HD",
            rawGroup: "News",
            bucket: "News",
            visibility: "visible",
            channelNumber: nil,
            logoUrl: "",
            callSign: "",
            network: "",
            canonicalKey: "",
            secondaryNetworkKey: "",
            fpsTier: 1,
            heightPx: 1080,
            hasCatchup: true,
            catchupType: "xc",
            catchupDays: 7,
            catchupSource: "",
            streamUserAgent: "",
            streamReferer: "",
            normBlob: "news hd",
            paddedBlob: " news hd ",
            sortOrder: 0,
            drmScheme: "",
            drmLicenseRef: "",
            tvgShiftMinutes: 0,
            catchupCorrectionMinutes: 0,
            streamHeadersRef: "",
            isAdult: false,
            catchupDisabled: false
        )

        let resolved = StreamUrlResolver.shared.resolveManualArchivePlayback(
            channel: ch,
            source: src,
            secrets: secrets,
            startEpochSec: nowSec - 7200,
            durationMinutes: 90,
            globalDefaultUserAgent: StreamUrlResolver.shared.DEFAULT_USER_AGENT,
            nowEpochSec: nowSec,
            useBackupDns: false,
            catchupOffsetMinutes: 0,
            catchupId: "",
            catchupCorrectionMinutes: nil
        )
        XCTAssertNotNil(resolved)
        XCTAssertTrue(resolved?.url.contains("iptv.example.com") == true)
        XCTAssertTrue(resolved?.url.contains("90") == true)

        // Diagnostics redaction removes host credentials from sample output
        let rawDiag = "GET https://iptv.example.com/timeshift/demoUserCu/demoPassCuSecret/90/2023-11-14:20-13/4455.ts Authorization: Bearer token123"
        let cleanDiag = PlaybackDiagnosticsClipboardFormatter.shared.scrubEndpointsAndCredentials(raw: rawDiag)
        XCTAssertFalse(cleanDiag.contains("demoUserCu"))
        XCTAssertFalse(cleanDiag.contains("demoPassCuSecret"))
        XCTAssertFalse(cleanDiag.contains("iptv.example.com"))
    }

    func testJellyfinMediaSegmentsWindowMatching() throws {
        let intro = JellyfinMediaSegment(id: "seg-intro", type: .intro, startMs: 10_000, endMs: 45_000)
        let commercial = JellyfinMediaSegment(id: "seg-ad", type: .commercial, startMs: 50_000, endMs: 65_000)
        let outro = JellyfinMediaSegment(id: "seg-outro", type: .outro, startMs: 120_000, endMs: 150_000)

        let playbackState = ActivePlaybackState(
            isSinglePlayerOpen: true,
            title: "Episode 1",
            subtitle: "Example Show",
            activeChannelId: "jf-ep-1",
            activeSourceId: "jellyfin",
            isLiveStream: false,
            isSeekable: true,
            isCatchupPlayback: false,
            isReplayPlayback: false,
            isPaused: false,
            isBuffering: false,
            stallDetected: false,
            errorMessage: nil,
            errorCode: .none,
            isDecoderFailure: false,
            lastFailureHttpCode: nil,
            playbackSpeed: 1.0,
            canStartOverCurrentProgram: false,
            feedOptions: [],
            activeFeedIndex: 0,
            gameId: nil,
            decodedWidth: 1920,
            decodedHeight: 1080,
            decodedFpsFloat: 24.0,
            displayAspectRatio: 16.0 / 9.0,
            aspectMode: .fit,
            audioTracks: [],
            subtitleTracks: [],
            currentProgramTitle: "",
            currentProgramStartSec: 0,
            currentProgramProviderStartSec: nil,
            currentProgramEndSec: 0,
            videoDecoderOverride: nil,
            isJellyfinPlayback: true,
            isJellyfinTranscoding: false,
            isIptvVodPlayback: false,
            isPlexPlayback: false,
            activePlexPlayMethod: "",
            activePlexRouteTier: "",
            activePlexVideoDecision: "",
            hasNextEpisode: false,
            nextEpisodeTitle: "",
            upNextCountdownSec: 0,
            upNextIsCatchup: false,
            audioGainPercent: 100,
            activeEngineBackend: "AVPlayer",
            activeMediaSegments: [intro, commercial, outro],
            isOfflinePlayback: false,
            streamVariants: [],
            activeStreamVariantId: nil,
            adjacentEpisodes: [],
            activeEpisodeId: "",
            activeIntroDbSegments: [],
            jellyfinChapters: [],
            jellyfinTrickplay: nil,
            liveSeekableRangeMs: nil,
            confirmedPositionMs: nil,
            pendingSeekPositionMs: nil,
            tuneTiming: nil
        )

        XCTAssertNil(playbackState.activeSkipSegment(positionMs: 9_999))
        XCTAssertEqual(playbackState.activeSkipSegment(positionMs: 10_000)?.id, "seg-intro")
        XCTAssertEqual(playbackState.activeSkipSegment(positionMs: 44_999)?.type, .intro)
        XCTAssertNil(playbackState.activeSkipSegment(positionMs: 45_000))
        XCTAssertEqual(playbackState.activeSkipSegment(positionMs: 55_000)?.id, "seg-ad")
        XCTAssertEqual(playbackState.activeSkipSegment(positionMs: 55_000)?.type, .commercial)
        XCTAssertEqual(playbackState.activeSkipSegment(positionMs: 120_000)?.type, .outro)
        XCTAssertNil(playbackState.activeSkipSegment(positionMs: 150_000))
    }

    func testAppleMpvOptionBuilderVoGpuNextVerifyHostAndDtsX() throws {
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

        let plexDirectUrl = try XCTUnwrap(URL(string: "https://192-168-1-20.xyz.plex.direct:32400/library/parts/1/file.mkv"))
        let handheldProfile = AppleMpvOptionBuilder.build(
            url: plexDirectUrl,
            engineConfig: engineCfg,
            isHdmiOutput: false,
            isMultiView: false,
            startPositionMs: 12_500
        )
        XCTAssertEqual(handheldProfile.vo, "gpu-next")
        XCTAssertEqual(handheldProfile.widLayerKind, .metalLayer)
        XCTAssertEqual(handheldProfile.options["vo"], "gpu-next")
        XCTAssertEqual(handheldProfile.options["gpu-api"], "vulkan")
        XCTAssertEqual(handheldProfile.options["gpu-context"], "moltenvk")
        XCTAssertEqual(handheldProfile.options["hwdec"], "videotoolbox")
        XCTAssertEqual(handheldProfile.options["load-unsafe-playlists"], "no")
        XCTAssertEqual(handheldProfile.options["input-default-bindings"], "no")
        XCTAssertEqual(handheldProfile.options["target-colorspace-hint"], "yes")
        XCTAssertEqual(handheldProfile.options["sub-ass"], "yes")
        XCTAssertEqual(handheldProfile.options["ad-lavc-downmix"], "no")
        XCTAssertEqual(handheldProfile.options["audio-spdif"], "")
        XCTAssertTrue(handheldProfile.avoidsPlexDtsXFlacTrap)
        XCTAssertEqual(handheldProfile.options["demuxer-mkv-probe-start-time"], "no")
        XCTAssertEqual(handheldProfile.options["tls-verify"], "yes")
        XCTAssertEqual(handheldProfile.options["stream-lavf-o"], "verifyhost=192-168-1-20.xyz.plex.direct")
        XCTAssertFalse(handheldProfile.applyStartupOptions(omitStreamLavfO: false) { key, _ in
            key == "tls-verify" ? -1 : 0
        })
        var applied: [String: String] = [:]
        XCTAssertTrue(handheldProfile.applyStartupOptions(omitStreamLavfO: true) { key, value in
            XCTAssertNil(applied.updateValue(value, forKey: key))
            return 0
        })
        XCTAssertEqual(applied, handheldProfile.options.filter { $0.key != "stream-lavf-o" })
        XCTAssertNil(handheldProfile.options["avfoundation-spatialize"])
        XCTAssertEqual(handheldProfile.options["sub-color"], "0.70/0.70/0.70/1.00")
        XCTAssertEqual(handheldProfile.options["start"], "12.500")

        // HDMI output on tvOS/iOS must preserve multichannel 7.1 LPCM and configure HDR10 peak computation.
        let hdmiCfg = PlayerEngineConfig(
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
            doviProfile7Mode: .forceHdr10,
            pgsHdrBrightnessPercent: 100,
            useLibassForAss: true,
            forceTrueHdPassthrough: false,
            plexAudioPassthroughCodecs: PlayerEngineConfig.Companion.shared.DEFAULT_PLEX_PASSTHROUGH_CODECS,
            plexSubtitlePolicy: .clientSideNeverBurn
        )
        let hdmiProfile = AppleMpvOptionBuilder.build(
            url: plexDirectUrl,
            engineConfig: hdmiCfg,
            isHdmiOutput: true,
            isMultiView: false
        )
        XCTAssertTrue(hdmiProfile.preservesHdmiMultichannel)
        XCTAssertEqual(hdmiProfile.options["vo"], "gpu-next")
        XCTAssertEqual(hdmiProfile.options["gpu-api"], "vulkan")
        XCTAssertEqual(hdmiProfile.options["gpu-context"], "moltenvk")
        XCTAssertEqual(hdmiProfile.options["audio-channels"], "7.1,5.1,stereo")
        XCTAssertEqual(hdmiProfile.options["hdr-compute-peak"], "yes")
        XCTAssertEqual(hdmiProfile.options["tone-mapping"], "auto")
        XCTAssertNil(hdmiProfile.options["sub-color"])

        // MultiView tiles also stay on Metal/gpu-next with MoltenVK.
        let mvProfile = AppleMpvOptionBuilder.build(
            url: plexDirectUrl,
            engineConfig: engineCfg,
            isHdmiOutput: false,
            isMultiView: true
        )
        XCTAssertEqual(mvProfile.vo, "gpu-next")
        XCTAssertEqual(mvProfile.widLayerKind, .metalLayer)
        XCTAssertEqual(mvProfile.options["gpu-context"], "moltenvk")

        XCTAssertEqual(
            AppleMpvOptionBuilder.audioPathSummary(channels: 8, isHdmi: true, codec: "dca"),
            "AVFoundation LPCM 7.1 (HDMI)"
        )
        XCTAssertEqual(
            AppleMpvOptionBuilder.audioPathSummary(channels: 8, isHdmi: true, codec: "eac3_joc"),
            "E-AC-3 Atmos MAT (7.1)"
        )
    }

    func testAppleStreamSecuritySchemeAllowlist() throws {
        let allowed = [
            "http://192.168.1.50:8080/live/stream.ts",
            "https://192-168-1-20.xyz.plex.direct:32400/library/parts/1/file.mkv",
            "HTTPS://cdn.example.com/vod/movie.mp4",
            "smb://nas.local/media/movie.mkv",
            "file:///var/mobile/Containers/Data/Application/test/movie.mp4",
            "udp://@239.1.1.1:5000",
            "rtp://239.1.1.2:5004",
            "rtsp://camera.local:554/stream1",
            "rtmp://ingest.example.com/live/key",
            "srt://relay.example.com:9000?mode=caller"
        ]
        for raw in allowed {
            let url = try XCTUnwrap(URL(string: raw))
            XCTAssertTrue(AppleStreamSecurity.isAllowedPlaybackURL(url), "Expected allowed URL for \(raw)")
        }

        let blocked = [
            "",
            "   ",
            "/relative/path/without/scheme.ts",
            "lua://require('os').execute('id')",
            "memory://#EXTM3U",
            "app://internal/action",
            "avfilter://lavfi=testsrc",
            "javascript:alert(1)",
            "edl://http://example.com/a.ts",
            "mf://*.png",
            "fd://0",
            "data:text/plain;base64,SGVsbG8="
        ]
        for raw in blocked {
            let isAllowed = URL(string: raw).map { AppleStreamSecurity.isAllowedPlaybackURL($0) } ?? false
            XCTAssertFalse(isAllowed, "Expected blocked URL for \(raw)")
        }

        // Foundation rejects or percent-encodes line breaks, depending on its version. No URL may carry them raw.
        for raw in ["https://example.com/stream.ts\r\nX-Injected: 1", "https://example.com/stream.ts\nEvil: true"] {
            XCTAssertTrue(AppleStreamSecurity.containsLineBreakOrNull(raw), raw)
            guard let url = URL(string: raw) else { continue }
            XCTAssertFalse(url.absoluteString.unicodeScalars.contains { $0.value == 0x0D || $0.value == 0x0A }, raw)
            XCTAssertEqual(url.host, "example.com", raw)
        }
        XCTAssertTrue(AppleStreamSecurity.containsLineBreakOrNull("https://example.com/a\rb"))
        XCTAssertTrue(AppleStreamSecurity.containsLineBreakOrNull("https://example.com/a\0b"))
        XCTAssertFalse(AppleStreamSecurity.containsLineBreakOrNull("https://example.com/a%0D%0Ab"))
    }

    func testAppleOriginBoundRedirectHeaderStrippingAndUpstreamAuth() throws {
        let initialUrl = try XCTUnwrap(URL(string: "https://media.example.com/library/parts/1/file.mkv"))
        let sameOriginDefaultPortUrl = try XCTUnwrap(URL(string: "https://MEDIA.EXAMPLE.COM.:443/cdn/segment1.ts"))
        let crossHostUrl = try XCTUnwrap(URL(string: "https://cdn.other-domain.net/cdn/segment1.ts"))
        let crossPortUrl = try XCTUnwrap(URL(string: "https://media.example.com:32400/cdn/segment1.ts"))
        let crossSchemeUrl = try XCTUnwrap(URL(string: "http://media.example.com/cdn/segment1.ts"))

        XCTAssertTrue(AppleStreamSecurity.isSameOrigin(initialUrl, sameOriginDefaultPortUrl))
        XCTAssertFalse(AppleStreamSecurity.isSameOrigin(initialUrl, crossHostUrl))
        XCTAssertFalse(AppleStreamSecurity.isSameOrigin(initialUrl, crossPortUrl))
        XCTAssertFalse(AppleStreamSecurity.isSameOrigin(initialUrl, crossSchemeUrl))

        let httpUrl = try XCTUnwrap(URL(string: "http://iptv.local/live/1.ts"))
        let httpDefaultPortUrl = try XCTUnwrap(URL(string: "http://iptv.local:80/live/2.ts"))
        XCTAssertTrue(AppleStreamSecurity.isSameOrigin(httpUrl, httpDefaultPortUrl))

        let initialOrigin = try XCTUnwrap(AppleStreamSecurity.NormalizedOrigin(url: initialUrl))
        let headers: [String: String] = [
            "Authorization": "Bearer super-secret-jwt",
            "X-Plex-Token": "plex-secret-token",
            "X-Emby-Token": "emby-secret-token",
            "X-Custom-Auth": "custom-secret-value",
            "User-Agent": "Dialbird/3.5.4"
        ]
        let customAuthSet: Set<String> = ["X-Custom-Auth"]

        // Auth headers attach ONLY when target matches initial origin.
        let sameOriginReq = AppleStreamSecurity.buildUpstreamRequest(
            targetUrl: sameOriginDefaultPortUrl,
            initialOrigin: initialOrigin,
            initialHeaders: headers,
            customAuthHeaderNames: customAuthSet,
            rangeHeader: "bytes=0-1023"
        )
        XCTAssertEqual(sameOriginReq.value(forHTTPHeaderField: "Authorization"), "Bearer super-secret-jwt")
        XCTAssertEqual(sameOriginReq.value(forHTTPHeaderField: "X-Plex-Token"), "plex-secret-token")
        XCTAssertEqual(sameOriginReq.value(forHTTPHeaderField: "X-Emby-Token"), "emby-secret-token")
        XCTAssertEqual(sameOriginReq.value(forHTTPHeaderField: "X-Custom-Auth"), "custom-secret-value")
        XCTAssertEqual(sameOriginReq.value(forHTTPHeaderField: "User-Agent"), "Dialbird/3.5.4")
        XCTAssertEqual(sameOriginReq.value(forHTTPHeaderField: "Range"), "bytes=0-1023")

        let crossOriginUpstreamReq = AppleStreamSecurity.buildUpstreamRequest(
            targetUrl: crossHostUrl,
            initialOrigin: initialOrigin,
            initialHeaders: headers,
            customAuthHeaderNames: customAuthSet
        )
        XCTAssertNil(crossOriginUpstreamReq.value(forHTTPHeaderField: "Authorization"))
        XCTAssertNil(crossOriginUpstreamReq.value(forHTTPHeaderField: "X-Plex-Token"))
        XCTAssertNil(crossOriginUpstreamReq.value(forHTTPHeaderField: "X-Emby-Token"))
        XCTAssertNil(crossOriginUpstreamReq.value(forHTTPHeaderField: "X-Custom-Auth"))
        XCTAssertEqual(crossOriginUpstreamReq.value(forHTTPHeaderField: "User-Agent"), "Dialbird/3.5.4")

        // Exercise URLSessionTaskDelegate redirect handler directly.
        let delegate = AppleOriginBoundRedirectDelegate(
            defaultPolicy: AppleOriginBoundRedirectDelegate.RedirectPolicyContext(
                initialOrigin: initialOrigin,
                customAuthHeaderNames: customAuthSet
            )
        )
        let task = URLSession.shared.dataTask(with: sameOriginReq)
        defer { task.cancel() }

        let redirectResponse = try XCTUnwrap(
            HTTPURLResponse(url: initialUrl, statusCode: 302, httpVersion: "HTTP/1.1", headerFields: nil)
        )

        // 1. Same-origin redirect preserves all credentials.
        var sameRedirectReq = URLRequest(url: sameOriginDefaultPortUrl)
        for (k, v) in headers { sameRedirectReq.setValue(v, forHTTPHeaderField: k) }
        let sameExp = expectation(description: "Same-origin redirect")
        var sameResult: URLRequest?
        delegate.urlSession(
            URLSession.shared,
            task: task,
            willPerformHTTPRedirection: redirectResponse,
            newRequest: sameRedirectReq
        ) { req in
            sameResult = req
            sameExp.fulfill()
        }
        wait(for: [sameExp], timeout: 2.0)
        XCTAssertEqual(sameResult?.value(forHTTPHeaderField: "Authorization"), "Bearer super-secret-jwt")
        XCTAssertEqual(sameResult?.value(forHTTPHeaderField: "X-Plex-Token"), "plex-secret-token")
        XCTAssertEqual(sameResult?.value(forHTTPHeaderField: "X-Emby-Token"), "emby-secret-token")
        XCTAssertEqual(sameResult?.value(forHTTPHeaderField: "X-Custom-Auth"), "custom-secret-value")

        // 2. Cross-origin redirects (host, port, scheme) strip all auth headers while keeping User-Agent.
        for target in [crossHostUrl, crossPortUrl, crossSchemeUrl] {
            var crossRedirectReq = URLRequest(url: target)
            for (k, v) in headers { crossRedirectReq.setValue(v, forHTTPHeaderField: k) }
            let crossExp = expectation(description: "Cross-origin redirect \(target.absoluteString)")
            var crossResult: URLRequest?
            delegate.urlSession(
                URLSession.shared,
                task: task,
                willPerformHTTPRedirection: redirectResponse,
                newRequest: crossRedirectReq
            ) { req in
                crossResult = req
                crossExp.fulfill()
            }
            wait(for: [crossExp], timeout: 2.0)
            XCTAssertNotNil(crossResult)
            XCTAssertNil(crossResult?.value(forHTTPHeaderField: "Authorization"))
            XCTAssertNil(crossResult?.value(forHTTPHeaderField: "X-Plex-Token"))
            XCTAssertNil(crossResult?.value(forHTTPHeaderField: "X-Emby-Token"))
            XCTAssertNil(crossResult?.value(forHTTPHeaderField: "X-Custom-Auth"))
            XCTAssertEqual(crossResult?.value(forHTTPHeaderField: "User-Agent"), "Dialbird/3.5.4")
        }

        // 3. Redirect to non-HTTP(S) scheme is rejected outright.
        let unsafeRedirectReq = URLRequest(url: try XCTUnwrap(URL(string: "file:///etc/passwd")))
        let unsafeExp = expectation(description: "Unsafe redirect scheme blocked")
        var unsafeResult: URLRequest? = unsafeRedirectReq
        delegate.urlSession(
            URLSession.shared,
            task: task,
            willPerformHTTPRedirection: redirectResponse,
            newRequest: unsafeRedirectReq
        ) { req in
            unsafeResult = req
            unsafeExp.fulfill()
        }
        wait(for: [unsafeExp], timeout: 2.0)
        XCTAssertNil(unsafeResult)
    }

    @MainActor
    func testMpvVisibilityRespectsBothSceneAndAudioOnlyState() {
        let engine = ApplePlaybackEngine()
        XCTAssertFalse(engine.mpvVideoSuspended)
        engine.setMpvSceneSuspended(true)
        XCTAssertTrue(engine.mpvVideoSuspended)
        engine.setBackgroundAudioOnly(enabled: true)
        engine.setMpvSceneSuspended(false)
        XCTAssertTrue(engine.mpvVideoSuspended)
        engine.setBackgroundAudioOnly(enabled: false)
        XCTAssertFalse(engine.mpvVideoSuspended)
        engine.setMpvSceneSuspended(true)
        engine.setBackgroundAudioOnly(enabled: false)
        XCTAssertTrue(engine.mpvVideoSuspended)
    }

    @MainActor
    func testUiMpvUpdatesRejectStaleGenerationsAndRunOffMain() async throws {
        let engine = ApplePlaybackEngine()
        let slot = try XCTUnwrap(engine.acquireSlot(slotId: 0) as? ApplePlayerSlotHandle)
        let lifecycle = AppleMpvLifecycleCoordinator()
        let fake = try XCTUnwrap(OpaquePointer(bitPattern: 0x1234))
        let generation = slot.currentOpenGeneration()
        _ = lifecycle.attach(
            resources: .init(handle: fake, wakeupHandle: { _ in }, destroyHandle: { _ in }),
            openGeneration: generation
        )
        slot.backend = .mpv
        slot.mpvLifecycle = lifecycle
        defer {
            slot.mpvLifecycle = nil
            lifecycle.teardown(waitForCompletion: true)
            engine.releaseSlot(slotId: 0)
        }
        let delivered = expectation(description: "Only the current command reaches the native handle")
        slot.updateMpv(lifecycle, generation: generation &+ 1) { _ in
            XCTFail("A stale command reached a reused player")
        }
        slot.updateMpv(lifecycle, generation: generation) { ptr in
            XCTAssertFalse(Thread.isMainThread)
            XCTAssertEqual(ptr, fake)
            delivered.fulfill()
        }
        await fulfillment(of: [delivered], timeout: 2)
    }

    func testAppleMpvLifecycleCoordinatorSerializedTeardownAndDrain() throws {
        let coordinator = AppleMpvLifecycleCoordinator(labelSuffix: "test.\(UUID().uuidString)")
        let fakeHandle = try XCTUnwrap(OpaquePointer(bitPattern: 0x1001))

        let eventsLock = NSLock()
        var events: [String] = []
        let record: (String) -> Void = { label in
            eventsLock.lock()
            events.append(label)
            eventsLock.unlock()
        }

        let inFlightStarted = DispatchSemaphore(value: 0)
        let releaseInFlight = DispatchSemaphore(value: 0)
        let eventLoopStarted = DispatchSemaphore(value: 0)
        let allowEventLoopExit = DispatchSemaphore(value: 0)

        let gen = coordinator.attach(
            resources: AppleMpvLifecycleCoordinator.AttachedResources(
                handle: fakeHandle,
                wakeupHandle: { _ in
                    record("wakeup")
                    allowEventLoopExit.signal()
                },
                destroyHandle: { handle in
                    XCTAssertEqual(handle, fakeHandle)
                    record("terminate_destroy")
                }
            )
        )
        XCTAssertTrue(coordinator.isActive)

        coordinator.runEventLoop(generation: gen) { handle, shouldContinue in
            XCTAssertEqual(handle, fakeHandle)
            record("event_loop_start")
            eventLoopStarted.signal()
            _ = allowEventLoopExit.wait(timeout: .now() + 2.0)
            while shouldContinue() {
                Thread.sleep(forTimeInterval: 0.005)
            }
            record("event_loop_exit")
        }
        XCTAssertEqual(eventLoopStarted.wait(timeout: .now() + 2.0), .success)

        // Hold an in-flight property/command access open while teardown begins.
        let accessFinished = expectation(description: "In-flight handle access completes before teardown")
        DispatchQueue.global(qos: .userInitiated).async {
            let ran = coordinator.withActiveHandle { handle -> Bool in
                XCTAssertEqual(handle, fakeHandle)
                record("access_start")
                inFlightStarted.signal()
                _ = releaseInFlight.wait(timeout: .now() + 2.0)
                record("access_end")
                return true
            }
            XCTAssertEqual(ran, true)
            accessFinished.fulfill()
        }
        XCTAssertEqual(inFlightStarted.wait(timeout: .now() + 2.0), .success)

        let teardownCompleted = expectation(description: "Serialized teardown waits for drain and finishes in order")
        DispatchQueue.global(qos: .userInitiated).async {
            coordinator.teardown(waitForCompletion: true)
            teardownCompleted.fulfill()
        }

        // Wait briefly for state to flip to tearingDown, then verify new property/command accesses are rejected.
        let deadline = Date().addingTimeInterval(2.0)
        while coordinator.currentState == .active && Date() < deadline {
            Thread.sleep(forTimeInterval: 0.005)
        }
        XCTAssertNotEqual(coordinator.currentState, .active)
        let postTeardownAccess = coordinator.withActiveHandle { _ in 123 }
        XCTAssertNil(postTeardownAccess)

        // Unblock the in-flight access; teardown must now drain it and the event loop before terminate_destroy.
        releaseInFlight.signal()
        wait(for: [accessFinished, teardownCompleted], timeout: 3.0)
        XCTAssertEqual(coordinator.currentState, .idle)

        // Second teardown must be an idempotent no-op (never double-frees).
        coordinator.teardown(waitForCompletion: true)

        eventsLock.lock()
        let snapshot = events
        eventsLock.unlock()

        let accessEndIdx = try XCTUnwrap(snapshot.firstIndex(of: "access_end"))
        let loopExitIdx = try XCTUnwrap(snapshot.firstIndex(of: "event_loop_exit"))
        let destroyIdx = try XCTUnwrap(snapshot.firstIndex(of: "terminate_destroy"))

        XCTAssertLessThan(accessEndIdx, destroyIdx)
        XCTAssertLessThan(loopExitIdx, destroyIdx)
        XCTAssertEqual(snapshot.filter { $0 == "terminate_destroy" }.count, 1)
    }

    func testWave7MpvCacheSubUseMarginsCaptionOffsetAndTsFmp4Parity() throws {
        let cfg = PlayerEngineConfig(
            liveBufferProfile: .large,
            audioOutputMode: .auto,
            videoDecoderMode: .hardware,
            abrPolicy: .autoAbr,
            tunneledPlayback: false,
            stereoDownmix: false,
            afrMode: .seamlessOnly,
            audioSyncOffsetMs: 0,
            multiViewTileCount: 1,
            liveBackBufferMs: 0,
            liveTimeshiftSec: 90,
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
        let tsUrl = try XCTUnwrap(URL(string: "https://cdn.example.com/live/channel1.ts?format=fmp4"))
        XCTAssertEqual(
            ApplePlayerSlotHandle.resolveBackendName(forUrlString: tsUrl.absoluteString, preference: .auto, hasLibmpv: true),
            "libmpv"
        )

        let profile = AppleMpvOptionBuilder.build(
            url: tsUrl,
            engineConfig: cfg,
            isHdmiOutput: false,
            isMultiView: false,
            subUseMargins: true
        )
        XCTAssertEqual(profile.options["sub-use-margins"], "yes")
        XCTAssertEqual(profile.options["cache"], "yes")
        XCTAssertEqual(profile.options["cache-secs"], "90")
        XCTAssertEqual(profile.options["demuxer-lavf-analyzeduration"], "1.2")
        XCTAssertEqual(profile.options["demuxer-lavf-probesize"], "1048576")
        XCTAssertNotNil(profile.options["demuxer-max-back-bytes"])
        let tile = AppleMpvOptionBuilder.build(
            url: tsUrl, engineConfig: cfg, isHdmiOutput: false, isMultiView: true
        )
        XCTAssertEqual(tile.options["demuxer-max-back-bytes"], String(16 * 1024 * 1024))

        let engine = ApplePlaybackEngine()
        engine.setSubUseMargins(true)
        XCTAssertTrue(engine.subUseMargins)
        engine.updateCaptionOffsetMs(offsetMs: 1500)
        XCTAssertEqual(engine.captionOffsetMs, 1500)
        engine.updateCaptionOffsetMs(offsetMs: 99_000)
        XCTAssertEqual(engine.captionOffsetMs, 10_000)
        engine.updateCaptionOffsetMs(offsetMs: 0)
        XCTAssertEqual(engine.captionOffsetMs, 0)
    }

    func testWave7StreamFormatClassifierAndPremiumFormatBadges() {
        let dvAtmosImax = AppleStreamFormatClassifier.classify(
            colormatrix: "dolbyvision",
            primaries: "bt.2020",
            gamma: "smpte2084",
            videoCodec: "hevc dvhe.07.06",
            audioCodec: "truehd",
            audioCodecDesc: "TrueHD Atmos",
            audioTrackTitle: "English Dolby Atmos",
            audioChannels: 8,
            mediaTitle: "Dune (IMAX Enhanced)",
            aspectRatio: 1.90,
            width: 3840,
            height: 2160,
            fps: 23.976,
            doviConversionMode: "CONVERT_TO_8_1",
            revision: 1
        )
        XCTAssertEqual(dvAtmosImax.hdrFormat, "Dolby Vision")
        XCTAssertEqual(dvAtmosImax.dolbyVisionProfile, 7)
        XCTAssertEqual(dvAtmosImax.videoFriendlyLabel, "Dolby Vision P7\u{2192}8.1")
        XCTAssertEqual(dvAtmosImax.audioFriendlyLabel, "Dolby Atmos (TrueHD)")
        XCTAssertTrue(dvAtmosImax.badgePills.contains("4K"))
        XCTAssertTrue(dvAtmosImax.badgePills.contains("Dolby Atmos"))

        let dtsImax = AppleStreamFormatClassifier.classify(
            gamma: "smpte2084",
            videoCodec: "hevc",
            audioCodec: "dtsx-p2",
            audioCodecDesc: "DTS:X P2",
            audioChannels: 8,
            mediaTitle: "Guardians IMAX",
            aspectRatio: 1.90,
            width: 3840,
            height: 2160,
            fps: 23.976,
            revision: 2
        )
        XCTAssertTrue(dtsImax.isImaxEnhanced)
        XCTAssertTrue(dtsImax.badgePills.contains("IMAX Enhanced"))
        XCTAssertTrue(dtsImax.badgePills.contains("HDR10"))
        XCTAssertEqual(AppleStreamFormatClassifier.classify(videoCodec: "dav1d").hdrFormat, "SDR")
        XCTAssertEqual(AppleStreamFormatClassifier.classify(videoCodec: "dav1.10").hdrFormat, "Dolby Vision")
        XCTAssertEqual(AppleStreamFormatClassifier.classify(gamma: "HDR10").hdrFormat, "HDR10")
    }

    func testLocalTransportProxyTargetEncodingAndHlsPlaylistRewrite() throws {
        let target = try XCTUnwrap(URL(string: "https://cdn.example.com/live/sub/master.m3u8?token=abc"))
        let encoded = AppleOriginBoundAuthProxy.encodeProxyTarget(target)
        let decoded = try XCTUnwrap(AppleOriginBoundAuthProxy.decodeProxyTarget(encoded))
        XCTAssertEqual(decoded.absoluteString, target.absoluteString)

        let playlistUrl = try XCTUnwrap(URL(string: "https://origin.example.com/hls/live.m3u8"))
        let playlist = """
        #EXTM3U
        #EXT-X-KEY:METHOD=AES-128,URI="keys/stream.key"
        seg1.ts
        https://cdn.example.org/hls/seg2.ts
        http://127.0.0.1:8080/internal.ts
        file:///etc/passwd
        """
        let rewritten = AppleOriginBoundAuthProxy.rewriteHlsPlaylist(playlist, playlistUrl: playlistUrl) { resolved in
            URL(string: "http://127.0.0.1:50000/sec/route/u/\(AppleOriginBoundAuthProxy.encodeProxyTarget(resolved))/item")
        }
        XCTAssertTrue(rewritten.contains(#"URI="http://127.0.0.1:50000/sec/route/u/"#))
        XCTAssertTrue(rewritten.contains("http://127.0.0.1:50000/sec/route/u/\(AppleOriginBoundAuthProxy.encodeProxyTarget(URL(string: "https://origin.example.com/hls/seg1.ts")!))/item"))
        XCTAssertTrue(rewritten.contains("http://127.0.0.1:50000/sec/route/u/\(AppleOriginBoundAuthProxy.encodeProxyTarget(URL(string: "https://cdn.example.org/hls/seg2.ts")!))/item"))
        for invalid in ["http://127.0.0.1:8080/internal.ts", "file:///etc/passwd"] {
            let encodedInvalid = AppleOriginBoundAuthProxy.encodeProxyTarget(try XCTUnwrap(URL(string: invalid)))
            XCTAssertFalse(rewritten.contains(encodedInvalid))
        }
        XCTAssertTrue(rewritten.contains("#EXT-X-COMMENT:blocked-unsafe-uri"))
    }

    func testVodTransportGateEpgOffsetClampAvGainAndGuideProgramFilter() throws {
        // D56: Unmetered LAN download gate fails closed on expensive/constrained/cellular paths.
        XCTAssertTrue(AppleVodDownloadManager.evaluateUnmeteredLanTransport(isSatisfied: true, usesWifiOrEthernet: true, isExpensive: false, isConstrained: false))
        XCTAssertFalse(AppleVodDownloadManager.evaluateUnmeteredLanTransport(isSatisfied: false, usesWifiOrEthernet: true, isExpensive: false, isConstrained: false))
        XCTAssertFalse(AppleVodDownloadManager.evaluateUnmeteredLanTransport(isSatisfied: true, usesWifiOrEthernet: false, isExpensive: false, isConstrained: false))
        XCTAssertFalse(AppleVodDownloadManager.evaluateUnmeteredLanTransport(isSatisfied: true, usesWifiOrEthernet: true, isExpensive: true, isConstrained: false))
        XCTAssertFalse(AppleVodDownloadManager.evaluateUnmeteredLanTransport(isSatisfied: true, usesWifiOrEthernet: true, isExpensive: false, isConstrained: true))

        // D60: Single AVPlayer gain stage without stacked AVAudioMix.
        XCTAssertEqual(ApplePlayerSlotHandle.computeAvPlayerVolume(baseVolume: 0.5, audioGainPercent: 100), 0.5, accuracy: 0.001)
        XCTAssertEqual(ApplePlayerSlotHandle.computeAvPlayerVolume(baseVolume: 0.5, audioGainPercent: 200), 1.0, accuracy: 0.001)
        XCTAssertEqual(ApplePlayerSlotHandle.computeAvPlayerVolume(baseVolume: 0.0, audioGainPercent: 200), 0.0, accuracy: 0.001)

        // D55: Large integer EPG offset clamps cleanly instead of overflowing Int32.
        XCTAssertEqual(SourcesManagerSheet.parseClampedEpgOffsetMinutes("9999999999"), 720)
        XCTAssertEqual(SourcesManagerSheet.parseClampedEpgOffsetMinutes("-9999999999"), -720)
        XCTAssertEqual(SourcesManagerSheet.parseClampedEpgOffsetMinutes("90"), 90)
        XCTAssertEqual(SourcesManagerSheet.parseClampedEpgOffsetMinutes("not-a-number"), 0)

        // D51: Guide filter eligibility honors customGroup override and catchup/favorite toggles.
        let ch = ChannelEntity(
            channelId: "ch-sports-custom",
            sourceId: "src-1",
            streamRef: "xtream:live:1",
            tvgId: "sp.us",
            tvgIdLower: "sp.us",
            tvgName: "Channel 1",
            title: "Channel 1",
            rawGroup: "General",
            bucket: "General",
            visibility: "visible",
            channelNumber: nil,
            logoUrl: "",
            callSign: "",
            network: "",
            canonicalKey: "",
            secondaryNetworkKey: "",
            fpsTier: 1,
            heightPx: 1080,
            hasCatchup: true,
            catchupType: "xc",
            catchupDays: 7,
            catchupSource: "",
            streamUserAgent: "",
            streamReferer: "",
            normBlob: "",
            paddedBlob: " ",
            sortOrder: 0,
            drmScheme: "",
            drmLicenseRef: "",
            tvgShiftMinutes: 0,
            catchupCorrectionMinutes: 0,
            streamHeadersRef: "",
            isAdult: false,
            catchupDisabled: false
        )
        let pref = ChannelPrefEntity(
            channelId: ch.channelId,
            hidden: false,
            customEpgTvgId: "",
            epgOffsetMinutes: 0,
            preferredVideoDecoder: "AUTO",
            preferredAudioMode: "AUTO",
            audioOffsetMs: 0,
            customSortOrder: 0,
            customTitle: "My Sports Feed",
            customGroup: "Sports",
            backupChannelId: nil,
            preferredEngine: "AUTO",
            audioGainPercent: 100,
            backupChannelIdsJson: "[]"
        )
        XCTAssertTrue(
            LiveGuideView.isChannelEligibleForGuideFilters(
                ch,
                activeSection: .tvGuide,
                favoriteChannelIds: Set([ch.channelId]),
                tvGuideFavoritesOnly: true,
                tvGuideReplaysOnly: true,
                selectedBucket: "Sports",
                channelPrefs: [ch.channelId: pref]
            )
        )
        XCTAssertFalse(
            LiveGuideView.isChannelEligibleForGuideFilters(
                ch,
                activeSection: .tvGuide,
                favoriteChannelIds: Set<String>(),
                tvGuideFavoritesOnly: true,
                tvGuideReplaysOnly: false,
                selectedBucket: "Sports",
                channelPrefs: [ch.channelId: pref]
            )
        )
    }

    func testMultiViewBudgetMaxTilesForLayout() {
        let fourTileBudget = MultiViewBudget(
            sourceConnectionSum: 4,
            deviceDecoderCap: 4,
            maxConcurrentTiles: 4,
            isMultiViewSupported: true,
            allowedLayouts: ["2-split", "2x2", "1+3"],
            accountBySource: [:]
        )
        XCTAssertEqual(fourTileBudget.maxTilesForLayout(layout: "TWO_SIDE_BY_SIDE"), 2)
        XCTAssertEqual(fourTileBudget.maxTilesForLayout(layout: "PIP"), 2)
        XCTAssertEqual(fourTileBudget.maxTilesForLayout(layout: "2x2"), 4)
    }

    func testApplePlaybackEngineDecoderOverrideAndOpenGenerationHelpers() throws {
        // Clearing a per-stream override (override == nil) must restore the configured defaultMode (including .software).
        XCTAssertEqual(
            ApplePlayerSlotHandle.effectiveVideoDecoderMode(override: nil, defaultMode: .software),
            .software
        )
        XCTAssertEqual(
            ApplePlayerSlotHandle.effectiveVideoDecoderMode(override: nil, defaultMode: .hardware),
            .hardware
        )
        XCTAssertEqual(
            ApplePlayerSlotHandle.effectiveVideoDecoderMode(override: nil, defaultMode: nil),
            .hardware
        )
        XCTAssertEqual(
            ApplePlayerSlotHandle.effectiveVideoDecoderMode(override: .software, defaultMode: .hardware),
            .software
        )
        XCTAssertEqual(
            ApplePlayerSlotHandle.effectiveVideoDecoderMode(override: .hardware, defaultMode: .software),
            .hardware
        )

        let engine = ApplePlaybackEngine()
        let rawSlot = engine.acquireSlot(slotId: 0)
        defer { engine.releaseSlot(slotId: 0) }
        let slot = try XCTUnwrap(rawSlot as? ApplePlayerSlotHandle)

        // Initial idle state reports inactive backends and monotonic openGeneration across stop() calls.
        XCTAssertFalse(engine.isMpvBackendActive(slotId: 0))
        XCTAssertFalse(engine.isPictureInPictureActive(slotId: 0))

        let gen0 = slot.currentOpenGeneration()
        slot.stop()
        let gen1 = slot.currentOpenGeneration()
        slot.stop()
        let gen2 = slot.currentOpenGeneration()
        XCTAssertGreaterThan(gen1, gen0)
        XCTAssertGreaterThan(gen2, gen1)

        // Setting/clearing per-slot decoder override and volume must execute safely without crashing on idle slots.
        slot.setVideoDecoderOverride(mode: .software)
        slot.setVideoDecoderOverride(mode: nil)
        engine.setSlotVolume(0.45, slotId: 0)
        engine.setFocusedAudioSlot(slotId: 1)
        XCTAssertEqual(slot.currentVolume, 0)
        engine.setFocusedAudioSlot(slotId: 0)
        XCTAssertEqual(slot.currentVolume, 0.45)
        engine.setSlotVolume(0, slotId: 0)
        slot.stop()
        engine.setFocusedAudioSlot(slotId: 0)
        XCTAssertEqual(slot.currentVolume, 0)
        XCTAssertEqual(engine.singlePlayerVolume, 0)

        // M09: pause() must clear playWhenReady in currentConfig so subsequent reloads (e.g. audio boost) stay paused.
        slot.currentConfig = AppleModelBuilders.shared.makeRecordingPlaybackConfig(
            recordingId: "rec-m09",
            startPositionMs: nil,
            engineConfig: playbackEngineFixture(),
            aspectMode: .fit
        )
        XCTAssertEqual(slot.currentConfig?.playWhenReady, true)
        slot.pause()
        XCTAssertEqual(slot.currentConfig?.playWhenReady, false)
        slot.play()
        XCTAssertEqual(slot.currentConfig?.playWhenReady, true)
    }

    private func playbackEngineFixture() -> PlayerEngineConfig {
        PlayerEngineConfig(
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
    }

    private func livePlaybackConfig() -> SlotPlaybackConfig {
        SlotPlaybackConfig(
            channelId: "live-fixture", isLive: true, isMultiView: false, forcedFormat: .auto,
            playWhenReady: true, startPositionMs: nil, isVodReplay: false, bypassVodDiskCache: true,
            preserveTrackOverrides: false, preferExtensionAudio: false, enableMediaSession: false,
            engineConfig: playbackEngineFixture(), aspectMode: .fit, videoDecoderOverride: nil,
            loudnessMode: .off, backupDnsAttempted: false, externalSubtitles: [], subtitlesDisabled: false
        )
    }

    private final class RecordingPlayer: AVPlayer, @unchecked Sendable {
        var requestedRates: [Float] = []
        override func pause() { requestedRates.append(0) }
        override func playImmediately(atRate rate: Float) { requestedRates.append(rate) }
    }

    @MainActor
    func testDelayedAvAttachmentHonorsLatestPlaybackIntentAndGeneration() throws {
        let engine = ApplePlaybackEngine()
        defer { engine.releaseSlot(slotId: 0) }
        let slot = try XCTUnwrap(engine.acquireSlot(slotId: 0) as? ApplePlayerSlotHandle)
        let generation = slot.currentOpenGeneration()
        let player = RecordingPlayer()
        slot.avPlayer = player
        let url = FileManager.default.temporaryDirectory.appendingPathComponent("intent.m3u8")
        // The proxy completion and direct opens share the same item attachment path.
        // Pass a stale open config after issuing a command while no backend is attached.
        let playing = livePlaybackConfig()
        slot.currentConfig = playing
        slot.pause()
        slot.startAvPlayer(url: url, headers: [:], config: playing, renderView: nil, expectedGeneration: generation)
        XCTAssertNotNil(player.currentItem)
        XCTAssertEqual(player.requestedRates.last, 0)
        XCTAssertFalse(player.requestedRates.contains { $0 > 0 })

        slot.teardownBackends(syncMain: false, preserveAvPlayerForReuse: true)
        let paused = try XCTUnwrap(slot.currentConfig)
        slot.setPlaybackSpeed(speed: 1.25)
        slot.play()
        slot.startAvPlayer(url: url, headers: [:], config: paused, renderView: nil, expectedGeneration: generation)
        XCTAssertEqual(player.requestedRates.last, 1.25)

        slot.openGeneration &+= 1
        slot.currentConfig = paused
        slot.applyAvPlaybackIntent(expectedGeneration: generation)
        XCTAssertEqual(player.requestedRates.last, 1.25)
    }

    @MainActor
    func testLiveOpenDoesNotInheritTheLastPlaybackSpeed() throws {
        let engine = ApplePlaybackEngine()
        defer { engine.releaseSlot(slotId: 0) }
        let slot = try XCTUnwrap(engine.acquireSlot(slotId: 0) as? ApplePlayerSlotHandle)
        slot.setPlaybackSpeed(speed: 1.5)
        slot.openResolvedStream(
            resolved: AppleModelBuilders.shared.makePlaybackRequest(url: "", userAgent: "", headers: [:], allowPrivateLan: false),
            config: livePlaybackConfig()
        )
        XCTAssertEqual(slot.currentSpeed, 1.0)
    }

    @MainActor
    func testOneConnectionAccountClosesTheOldStreamBeforeOpeningTheNext() throws {
        func deadline(_ limit: Int32, from previous: String?, closedAt: DispatchTime? = nil) -> DispatchTime? {
            ApplePlayerSlotHandle.closeSettleDeadline(
                quota: ProviderQuota(account: "a", limit: limit), openAccount: previous, closedAt: closedAt
            )
        }
        let before = DispatchTime.now()
        XCTAssertGreaterThanOrEqual(try XCTUnwrap(deadline(1, from: "a")), before + .milliseconds(250))
        XCTAssertEqual(deadline(1, from: nil, closedAt: before), before + .milliseconds(250))
        XCTAssertGreaterThanOrEqual(try XCTUnwrap(deadline(1, from: "a", closedAt: before - .seconds(5))), before + .milliseconds(250))
        XCTAssertNil(deadline(2, from: "a"))
        XCTAssertNil(deadline(2, from: nil, closedAt: before))
        XCTAssertNil(deadline(1, from: "b"))
        XCTAssertNil(deadline(1, from: nil))
        XCTAssertNil(ApplePlayerSlotHandle.closeSettleDeadline(quota: nil, openAccount: "a", closedAt: before))

        let engine = ApplePlaybackEngine()
        defer { engine.releaseSlot(slotId: 0) }
        let slot = try XCTUnwrap(engine.acquireSlot(slotId: 0) as? ApplePlayerSlotHandle)
        let player = RecordingPlayer()
        slot.avPlayer = player
        for closesFirst in [false, true] {
            player.replaceCurrentItem(with: AVPlayerItem(url: URL(fileURLWithPath: "/dev/null")))
            slot.openResolvedStream(
                resolved: ResolvedPlaybackRequest(
                    url: "", userAgent: "", headers: [:], resolvePortalLink: nil,
                    quota: ProviderQuota(account: "a", limit: 1), allowPrivateLan: false,
                    resolvePortalLinkSuspend: nil, drmConfig: nil, preferredEngine: .auto
                ),
                config: livePlaybackConfig()
            )
            XCTAssertEqual(player.currentItem == nil, closesFirst)
        }

        engine.releaseSlot(slotId: 0)
        XCTAssertGreaterThanOrEqual(try XCTUnwrap(engine.takeCloseTime(account: "a")), before)
        XCTAssertNil(engine.takeCloseTime(account: "a"))
    }

    @MainActor
    func testPortalLookupEndsTheOldStreamAndReportsAFailureForTheNewChannel() throws {
        let engine = ApplePlaybackEngine()
        defer { engine.releaseSlot(slotId: 0) }
        let slot = try XCTUnwrap(engine.acquireSlot(slotId: 0) as? ApplePlayerSlotHandle)
        let player = RecordingPlayer()
        player.replaceCurrentItem(with: AVPlayerItem(url: URL(fileURLWithPath: "/dev/null")))
        slot.avPlayer = player
        let config = livePlaybackConfig()
        engine.beginOrUpdateSlotOpening(slotId: 0, config: config, streamUrl: "https://cdn.example.invalid/old.ts")
        engine.updateSlotFirstFrame(slotId: 0, streamUrl: "https://cdn.example.invalid/old.ts")
        let oldGeneration = slot.currentOpenGeneration()
        let oldPrepGen = try XCTUnwrap(engine.slotState(slotId: 0)).prepGen
        let request = AppleModelBuilders.shared.makePlaybackRequest(
            url: "portal:fixture", userAgent: "", headers: [:], allowPrivateLan: false
        )

        slot.beginResolving(request: request, config: config)
        XCTAssertFalse(slot.isCurrentGeneration(oldGeneration))
        XCTAssertNil(player.currentItem)
        XCTAssertTrue(slot.currentAvPlayerRef() === player, "The player is kept for the next stream")
        let opening = try XCTUnwrap(engine.slotState(slotId: 0))
        XCTAssertGreaterThan(opening.prepGen, oldPrepGen)
        XCTAssertEqual(opening.status, .buffering)
        XCTAssertTrue(opening.isConnecting)
        XCTAssertFalse(opening.firstFrameRendered)

        slot.reportResolveFailure()
        XCTAssertEqual(engine.slotState(slotId: 0)?.status, .error)
        XCTAssertEqual(engine.slotState(slotId: 0)?.errorCode, .unavailable)
        XCTAssertEqual(engine.slotState(slotId: 0)?.channelId, config.channelId)
    }

    @MainActor
    func testLastFileTimesStayReadableAfterMpvUnloadsTheFile() throws {
        let engine = ApplePlaybackEngine()
        defer { engine.releaseSlot(slotId: 0) }
        let slot = try XCTUnwrap(engine.acquireSlot(slotId: 0) as? ApplePlayerSlotHandle)
        slot.backend = .mpv
        XCTAssertNil(slot.currentPositionMs())
        let generation = slot.currentOpenGeneration()
        slot.rememberMpvTime("time-pos", 2_400_000, generation: generation)
        slot.rememberMpvTime("duration", 7_200_000, generation: generation)
        XCTAssertEqual(slot.currentPositionMs()?.int64Value, 2_400_000)
        XCTAssertEqual(slot.durationMs()?.int64Value, 7_200_000)

        slot.seekTo(positionMs: 7_199_000)
        XCTAssertEqual(slot.currentPositionMs()?.int64Value, 7_199_000)

        slot.openGeneration &+= 1
        slot.rememberMpvTime("time-pos", 1_000, generation: generation)
        XCTAssertNil(slot.currentPositionMs())
        XCTAssertNil(slot.durationMs())
    }

    @MainActor
    func testFirstOutputOnlyAppliesToCurrentOpenAndDoesNotEndRebuffering() throws {
        let engine = ApplePlaybackEngine()
        defer { engine.releaseSlot(slotId: 0) }
        _ = engine.acquireSlot(slotId: 0)
        let config = livePlaybackConfig()
        let url = "https://cdn.example.invalid/live.ts"
        engine.beginOrUpdateSlotOpening(slotId: 0, config: config, streamUrl: url)
        let old = try XCTUnwrap(engine.slotState(slotId: 0))
        engine.beginOrUpdateSlotOpening(slotId: 0, config: config, streamUrl: url)
        engine.reportFirstOutput(slotId: 0, generation: old.prepGen, streamUrl: url)
        let fresh = try XCTUnwrap(engine.slotState(slotId: 0))
        XCTAssertFalse(fresh.firstFrameRendered)
        engine.reportFirstOutput(slotId: 0, generation: fresh.prepGen, streamUrl: url)
        engine.updateSlotPlaybackStatus(slotId: 0, status: .buffering, isPlaying: false, isBuffering: true, isConnecting: false)
        engine.reportFirstOutput(slotId: 0, generation: fresh.prepGen, streamUrl: url)
        let stalled = try XCTUnwrap(engine.slotState(slotId: 0))
        XCTAssertTrue(stalled.firstFrameRendered)
        XCTAssertTrue(stalled.isBuffering)
    }
    @MainActor
    func testFrozenVideoIsReportedOnlyWhileAPictureShouldBeMoving() throws {
        let engine = ApplePlaybackEngine()
        defer { engine.releaseSlot(slotId: 0) }
        let slot = try XCTUnwrap(engine.acquireSlot(slotId: 0) as? ApplePlayerSlotHandle)
        let window = UIWindow(frame: CGRect(x: 0, y: 0, width: 320, height: 180))
        let renderView = AppleSlotRenderView(frame: window.bounds)
        window.addSubview(renderView)
        let config = livePlaybackConfig()
        let generation = slot.currentOpenGeneration()
        slot.currentConfig = config
        slot.boundRenderView = renderView
        engine.beginOrUpdateSlotOpening(slotId: 0, config: config, streamUrl: "https://cdn.example.invalid/live.ts")
        engine.updateSlotFirstFrame(slotId: 0, streamUrl: "https://cdn.example.invalid/live.ts")
        func resume() {
            engine.updateSlotPlayWhenReady(slotId: 0, playWhenReady: true, isPlaying: true)
            engine.updateSlotPlaybackStatus(slotId: 0, status: .ready, isPlaying: true, isBuffering: false, isConnecting: false)
            slot.observeBufferState(generation: generation, playing: true, buffering: false, playbackStarted: true)
        }
        resume()
        XCTAssertFalse(slot.canObserveVideo(), "Audio without a picture")
        engine.updateSlotVideoFormat(
            slotId: 0, width: 1920, height: 1080, fps: 50, fpsFloat: 50, displayAspectRatio: 16.0 / 9.0, hdrFormat: "SDR"
        )
        XCTAssertTrue(slot.canObserveVideo())

        slot.beginSeek(generation: generation)
        XCTAssertFalse(slot.canObserveVideo())
        resume()
        engine.updateSlotPlayWhenReady(slotId: 0, playWhenReady: false, isPlaying: false)
        XCTAssertFalse(slot.canObserveVideo())
        resume()
        engine.setBackgroundAudioOnly(enabled: true)
        XCTAssertFalse(slot.canObserveVideo())
        engine.setBackgroundAudioOnly(enabled: false)
        #if !os(tvOS)
        slot.setPipActiveFlag(true)
        XCTAssertFalse(slot.canObserveVideo())
        slot.setPipActiveFlag(false)
        #endif
        renderView.removeFromSuperview()
        XCTAssertFalse(slot.canObserveVideo())
        window.addSubview(renderView)
        XCTAssertTrue(slot.canObserveVideo())

        engine.reportVideoStall(slotId: 0)
        XCTAssertEqual(engine.slotState(slotId: 0)?.status, .error)
    }

    @MainActor
    func testLibmpvOpenHonorsPauseAndPlayIssuedBeforeTheHandleStarts() async throws {
        let engine = ApplePlaybackEngine()
        defer { engine.releaseSlot(slotId: 0) }
        let slot = try XCTUnwrap(engine.acquireSlot(slotId: 0) as? ApplePlayerSlotHandle)
        let request = AppleModelBuilders.shared.makePlaybackRequest(
            url: "https://192.0.2.10/live.ts", userAgent: "UA", headers: [:], allowPrivateLan: false
        )
        // The first open creates a handle; the later ones can reuse it. The command always contradicts the config.
        for wantsPlayback in [false, true, false] {
            slot.mpvSessionQueue.suspend()
            slot.openResolvedStream(
                resolved: request,
                config: livePlaybackConfig().withPlayWhenReady(playWhenReady: !wantsPlayback)
            )
            // Let the main-queue hop run so the start is waiting on the suspended session queue.
            for _ in 0..<5 {
                try? await Task.sleep(nanoseconds: 20_000_000)
            }
            slot.setPlayWhenReady(playWhenReady: wantsPlayback)
            slot.mpvSessionQueue.resume()
            await withCheckedContinuation { (continuation: CheckedContinuation<Void, Never>) in
                slot.mpvSessionQueue.async { continuation.resume() }
            }

            XCTAssertTrue(slot.isMpvBackendActive())
            let nativePaused = slot.mpvLifecycle?.withActiveHandle { slot.mpvGetFlag($0, "pause") }
            XCTAssertEqual(nativePaused, !wantsPlayback)
            // Observed-property events are delivered asynchronously and must not undo the command.
            try? await Task.sleep(nanoseconds: 400_000_000)
            XCTAssertEqual(slot.mpvPaused, !wantsPlayback)
            XCTAssertEqual(slot.currentConfig?.playWhenReady, wantsPlayback)
            XCTAssertEqual(engine.slotState(slotId: 0)?.playWhenReady, wantsPlayback)
        }
    }

    @MainActor
    func testLibmpvInitialPropertyEventsDoNotReportPlaybackBeforeTheFileLoads() throws {
        let engine = ApplePlaybackEngine()
        defer { engine.releaseSlot(slotId: 0) }
        let slot = try XCTUnwrap(engine.acquireSlot(slotId: 0) as? ApplePlayerSlotHandle)
        let config = livePlaybackConfig()
        slot.currentConfig = config
        slot.openGeneration = 7
        engine.beginOrUpdateSlotOpening(slotId: 0, config: config, streamUrl: "https://cdn.example.invalid/live.ts")
        func deliver(_ name: String, _ value: Bool?) {
            var flag: Int32 = value == true ? 1 : 0
            withUnsafeMutablePointer(to: &flag) { pointer in
                slot.handleMpvFlagProperty(
                    name: name,
                    hasFlagFormat: value != nil,
                    data: value == nil ? nil : UnsafeMutableRawPointer(pointer),
                    generation: 7
                )
            }
        }
        func assertStillOpening(line: UInt = #line) {
            let state = engine.slotState(slotId: 0)
            XCTAssertEqual(state?.status, .buffering, line: line)
            XCTAssertEqual(state?.isBuffering, true, line: line)
            XCTAssertEqual(state?.isPlaying, false, line: line)
        }

        deliver("pause", false)
        assertStillOpening()
        deliver("paused-for-cache", nil)
        assertStillOpening()
        XCTAssertEqual(engine.slotState(slotId: 0)?.playWhenReady, true)

        slot.mpvLoadedGeneration = 7
        deliver("paused-for-cache", false)
        XCTAssertEqual(engine.slotState(slotId: 0)?.status, .ready)
        XCTAssertEqual(engine.slotState(slotId: 0)?.isPlaying, true)
        deliver("pause", true)
        XCTAssertEqual(engine.slotState(slotId: 0)?.isPlaying, false)
        deliver("pause", false)
        XCTAssertEqual(engine.slotState(slotId: 0)?.isPlaying, true)
        // Losing the value later must not clear a stall that is still in progress.
        deliver("paused-for-cache", true)
        deliver("paused-for-cache", nil)
        XCTAssertEqual(engine.slotState(slotId: 0)?.isBuffering, true)
    }

    @MainActor
    func testLiveStallNotificationCountsOnceAcrossPausedAndWaitingCallbacks() throws {
        let engine = ApplePlaybackEngine()
        defer { engine.releaseSlot(slotId: 0) }
        let slot = try XCTUnwrap(engine.acquireSlot(slotId: 0) as? ApplePlayerSlotHandle)
        let generation = slot.currentOpenGeneration()
        let config = livePlaybackConfig()
        slot.currentConfig = config
        slot.avPlayer = RecordingPlayer()
        let url = FileManager.default.temporaryDirectory.appendingPathComponent("stall.m3u8")
        slot.startAvPlayer(url: url, headers: [:], config: config, renderView: nil, expectedGeneration: generation)
        let item = try XCTUnwrap(slot.avPlayer?.currentItem)
        func start() {
            slot.observeBufferState(generation: generation, playing: true, buffering: false, playbackStarted: true)
        }
        func stall() {
            NotificationCenter.default.post(name: .AVPlayerItemPlaybackStalled, object: item)
        }
        stall()
        XCTAssertEqual(slot.snapshotDiagnostics().rebufferCount, 0)
        start()
        slot.observeBufferState(generation: generation, playing: false, buffering: false)
        XCTAssertEqual(slot.snapshotDiagnostics().rebufferCount, 0)
        stall()
        stall()
        slot.observeBufferState(generation: generation, playing: false, buffering: true)
        XCTAssertEqual(slot.snapshotDiagnostics().rebufferCount, 1)
        start()
        slot.observeBufferState(generation: generation, playing: false, buffering: true)
        stall()
        XCTAssertEqual(slot.snapshotDiagnostics().rebufferCount, 2)

        start()
        slot.beginSeek(generation: generation)
        stall()
        start()
        slot.pause()
        stall()
        slot.play()
        stall()
        XCTAssertEqual(slot.snapshotDiagnostics().rebufferCount, 2)
        slot.stop()
        XCTAssertNil(slot.stallObserver)
        stall()
        XCTAssertEqual(slot.snapshotDiagnostics().rebufferCount, 0)
    }

    func testWaveP23B_audioDspRoutingAndStereoDownmixAndForceMaxAbr() throws {
        // M234: HLS channels route to libmpv when Broadcast Loudness, Audio Sync, or Stereo Downmix is active.
        let hlsUrl = "https://cdn.example.com/live/channel1.m3u8"
        XCTAssertEqual(
            ApplePlayerSlotHandle.resolveBackendName(
                forUrlString: hlsUrl,
                preference: .auto,
                hasLibmpv: true,
                requiresAudioDsp: false
            ),
            "AVPlayer"
        )
        XCTAssertEqual(
            ApplePlayerSlotHandle.resolveBackendName(
                forUrlString: hlsUrl,
                preference: .auto,
                hasLibmpv: true,
                requiresAudioDsp: true
            ),
            "libmpv"
        )

        // M236: AppleMpvOptionBuilder honors stereoDownmix and AbrPolicy.forceMax.
        let cfg = PlayerEngineConfig(
            liveBufferProfile: .normal,
            audioOutputMode: .auto,
            videoDecoderMode: .hardware,
            abrPolicy: .forceMax,
            tunneledPlayback: false,
            stereoDownmix: true,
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
        let profile = AppleMpvOptionBuilder.build(
            url: try XCTUnwrap(URL(string: hlsUrl)),
            engineConfig: cfg,
            isHdmiOutput: true,
            isMultiView: false
        )
        XCTAssertEqual(profile.options["audio-channels"], "stereo")
        XCTAssertEqual(profile.options["ad-lavc-downmix"], "yes")
        XCTAssertEqual(profile.options["hls-bitrate"], "max")
    }

    func testWarmMpvReuseStructuralKeyAndGenerationFencing() throws {
        let baseOpts: [String: String] = [
            "vo": "gpu-next",
            "hwdec": "videotoolbox",
            "audio-channels": "auto-safe",
            "start": "12.500",
            "pause": "no",
            "sub-ass": "yes",
            "sub-use-margins": "no",
            "sub-color": "0.70/0.70/0.70/1.00",
        ]
        let alteredRuntimeOpts: [String: String] = [
            "vo": "gpu-next",
            "hwdec": "videotoolbox",
            "audio-channels": "auto-safe",
            "start": "0.000",
            "pause": "yes",
            "sub-ass": "no",
            "sub-use-margins": "yes",
        ]
        let keyA = AppleMpvStructuralKey(metalWid: 100, profileOptions: baseOpts, omitStreamLavfO: false)
        let keyB = AppleMpvStructuralKey(metalWid: 100, profileOptions: alteredRuntimeOpts, omitStreamLavfO: false)
        XCTAssertEqual(keyA, keyB)

        let keyDifferentWid = AppleMpvStructuralKey(metalWid: 200, profileOptions: baseOpts, omitStreamLavfO: false)
        XCTAssertNotEqual(keyA, keyDifferentWid)

        var swOpts = baseOpts
        swOpts["hwdec"] = "no"
        XCTAssertNotEqual(keyA, AppleMpvStructuralKey(metalWid: 100, profileOptions: swOpts, omitStreamLavfO: false))

        var plexDirectOpts = baseOpts
        plexDirectOpts["stream-lavf-o"] = "verifyhost=192-168-1-20.xyz.plex.direct"
        let keyDirect = AppleMpvStructuralKey(metalWid: 100, profileOptions: plexDirectOpts, omitStreamLavfO: false)
        let keyProxied = AppleMpvStructuralKey(metalWid: 100, profileOptions: plexDirectOpts, omitStreamLavfO: true)
        XCTAssertNotEqual(keyA, keyDirect)
        XCTAssertEqual(keyA, keyProxied)

        let coordinator = AppleMpvLifecycleCoordinator(labelSuffix: "reuse.\(UUID().uuidString)")
        let fakeHandle = try XCTUnwrap(OpaquePointer(bitPattern: 0x3003))
        _ = coordinator.attach(
            resources: AppleMpvLifecycleCoordinator.AttachedResources(
                handle: fakeHandle,
                wakeupHandle: { _ in },
                destroyHandle: { _ in }
            ),
            openGeneration: 1
        )
        defer { coordinator.teardown(waitForCompletion: true) }

        XCTAssertTrue(coordinator.acceptedGenerationMatches(1))
        XCTAssertEqual(coordinator.acceptedOpenGenerationValue(), 1)

        // Rapid zap 1 -> 2 -> 3: stale reply and START_FILE for gen 2 must not unlock events for gen 3.
        XCTAssertTrue(coordinator.prepareForReuse(expectedOpenGeneration: 2))
        XCTAssertNil(coordinator.acceptedOpenGenerationValue())
        XCTAssertTrue(coordinator.prepareForReuse(expectedOpenGeneration: 3))
        XCTAssertFalse(coordinator.handleLoadCommandReply(replyGeneration: 2).matched)
        XCTAssertNil(coordinator.handleStartFile())
        XCTAssertFalse(coordinator.acceptedGenerationMatches(2))
        XCTAssertFalse(coordinator.acceptedGenerationMatches(3))

        let reply3 = coordinator.handleLoadCommandReply(replyGeneration: 3)
        XCTAssertTrue(reply3.matched)
        XCTAssertEqual(reply3.activeGen, 3)
        XCTAssertEqual(coordinator.handleStartFile(), 3)
        XCTAssertTrue(coordinator.acceptedGenerationMatches(3))
        XCTAssertFalse(coordinator.acceptedGenerationMatches(1))

        XCTAssertFalse(coordinator.handleLoadCommandReply(replyGeneration: 2, status: -1).matched)
        XCTAssertTrue(coordinator.acceptedGenerationMatches(3))
        XCTAssertTrue(coordinator.handleLoadCommandReply(replyGeneration: 3, status: -1).matched)
        XCTAssertNil(coordinator.handleStartFile())
        XCTAssertNil(coordinator.acceptedOpenGenerationValue())
        XCTAssertTrue(coordinator.prepareForReuse(expectedOpenGeneration: 4))
        XCTAssertTrue(coordinator.handleLoadCommandReply(replyGeneration: 4, status: -1).matched)
        XCTAssertNil(coordinator.handleStartFile())
    }

    func testSkipClockWaitsForASampleAndConvertsMultipartTimeOnce() {
        var converted: [Int64] = []
        let titleTime: (Int64) -> Int64 = { local in
            converted.append(local)
            return 60_000 + local
        }
        XCTAssertNil(PlayerOverlayView.sampledTitlePosition(localMs: nil, toTitle: titleTime))
        XCTAssertNil(PlayerOverlayView.sampledTitlePosition(localMs: -1, toTitle: titleTime))
        XCTAssertTrue(converted.isEmpty)
        XCTAssertEqual(PlayerOverlayView.sampledTitlePosition(localMs: 0, toTitle: { $0 }), 0)
        XCTAssertEqual(PlayerOverlayView.sampledTitlePosition(localMs: 5_000, toTitle: titleTime), 65_000)
        XCTAssertEqual(converted, [5_000])
    }

    func testMpvTrackChannelCountsDistinguishMonoFromStereoAndUnknown() {
        XCTAssertEqual(ApplePlayerSlotHandle.mpvAudioChannelCount(-1), 0)
        XCTAssertEqual(ApplePlayerSlotHandle.mpvAudioChannelCount(0), 0)
        XCTAssertEqual(ApplePlayerSlotHandle.mpvAudioChannelCount(1), 1)
        XCTAssertEqual(ApplePlayerSlotHandle.mpvAudioChannelCount(2), 2)
    }

    func testLiveEdgeRejectsUnavailableRangesAndClampsShortWindows() throws {
        let engine = ApplePlaybackEngine()
        let slot = try XCTUnwrap(engine.acquireSlot(slotId: 0) as? ApplePlayerSlotHandle)
        defer { engine.releaseSlot(slotId: 0) }
        slot.backend = .avPlayer
        XCTAssertFalse(slot.jumpToLiveEdge())
        XCTAssertNil(ApplePlayerSlotHandle.liveEdgeTarget(range: nil))
        XCTAssertNil(ApplePlayerSlotHandle.liveEdgeTarget(range: CMTimeRange(start: .zero, duration: .indefinite)))
        XCTAssertNil(ApplePlayerSlotHandle.liveEdgeTarget(range: CMTimeRange(start: .zero, duration: .zero)))
        let start = CMTime(seconds: 30, preferredTimescale: 1000)
        let short = CMTimeRange(start: start, duration: CMTime(seconds: 1, preferredTimescale: 1000))
        let normal = CMTimeRange(start: start, duration: CMTime(seconds: 10, preferredTimescale: 1000))
        XCTAssertEqual(ApplePlayerSlotHandle.liveEdgeTarget(range: short)?.seconds, 30)
        XCTAssertEqual(ApplePlayerSlotHandle.liveEdgeTarget(range: normal)?.seconds, 38.5)
    }

    @MainActor
    func testForcedAspectPreservesCenteredFrameOnReattach() {
        let wide = CGRect(x: 0, y: 0, width: 1920, height: 1080)
        let narrow = CGRect(x: 0, y: 0, width: 1440, height: 1080)
        XCTAssertEqual(AppleSlotRenderView.videoFrame(in: wide, mode: .fit), wide)
        XCTAssertEqual(AppleSlotRenderView.videoFrame(in: wide, mode: .ratio43),
                       CGRect(x: 240, y: 0, width: 1440, height: 1080))
        XCTAssertEqual(AppleSlotRenderView.videoFrame(in: narrow, mode: .ratio169),
                       CGRect(x: 0, y: 135, width: 1440, height: 810))
        XCTAssertEqual(ApplePlayerSlotHandle.videoGravity(for: .ratio43), .resize)
        XCTAssertEqual(ApplePlayerSlotHandle.videoGravity(for: .ratio169), .resize)
    }

    func testMultipartRecordingProgress() {
        let progress = RecordingTimeline.progress(index: 1, position: 55_000, partCount: 3,
            durations: [0: 60_000, 1: 60_000], offset: nil)
        XCTAssertEqual(progress.position, 115_000)
        XCTAssertEqual(progress.duration, 0)
        let last = RecordingTimeline.progress(index: 2, position: 30_000, partCount: 3,
            durations: [2: 50_000], offset: 120_000)
        XCTAssertEqual(last.position, 150_000)
        XCTAssertEqual(last.duration, 170_000)
    }

    func testDiscardedSourceSaveCannotResetTheNextEditor() {
        var submission = SourceEditorSave.saving
        submission.discardDraft()
        submission.discardDraft()
        XCTAssertEqual(submission, .detached)
        XCTAssertFalse(submission.finish())
        XCTAssertEqual(submission, .idle)
        submission = .saving
        XCTAssertTrue(submission.finish())
        XCTAssertEqual(submission, .idle)
    }

    func testDispatcharrEditorKeepsXcAndApiIndependent() {
        let fixture = AppleModelBuilders.shared.makeSourceSecrets(
            playlistUrl: "", epgUrl: "", xtreamBaseUrl: "", xtreamBackupBaseUrl: "",
            xtreamUsername: "viewer", xtreamPassword: "xc-fixture", portalUrl: "", portalMac: "",
            portalUser: "", portalPassword: "", hdhomerunHost: "", dispatcharrUrl: "https://tv.invalid",
            dispatcharrProfile: "", dispatcharrApiUsername: "scheduler", dispatcharrApiPassword: "api-fixture",
            dispatcharrApiToken: "token-fixture", exportHeaderName: "", exportHeaderValue: "",
            configuredMaxConnections: nil, sharedConnectionAccount: "", xtreamFallbackBaseUrls: []
        )
        var login = DispatcharrLogin(fixture)
        login.trim()
        XCTAssertEqual(login.xcUser, "viewer")
        XCTAssertEqual(login.xcPassword, "xc-fixture")
        login.xcUser = ""
        login.xcPassword = ""
        XCTAssertEqual(login.apiUser, "scheduler")
        XCTAssertEqual(login.apiPassword, "api-fixture")
        XCTAssertEqual(login.token, "token-fixture")
        XCTAssertFalse(DispatcharrLogin().hasCredentials)
        var discovered = DispatcharrLogin(fixture)
        discovered.changeServer(from: fixture.dispatcharrUrl, to: "https://tv.invalid/output/m3u/main/")
        XCTAssertTrue(discovered.hasCredentials)
        discovered.changeServer(from: fixture.dispatcharrUrl, to: "https://other.invalid")
        XCTAssertFalse(discovered.hasCredentials)
        XCTAssertEqual(discovered.apiPassword, "")
        XCTAssertEqual(discovered.xcPassword, "")
    }

    func testPortalIdentityIsKeptByTheSourceEditor() {
        let plain = AppleModelBuilders.shared.makeSourceSecrets(
            playlistUrl: "", epgUrl: "", xtreamBaseUrl: "", xtreamBackupBaseUrl: "",
            xtreamUsername: "", xtreamPassword: "", portalUrl: "https://portal.invalid/c/", portalMac: "00:1A:79:11:22:33",
            portalUser: "", portalPassword: "", hdhomerunHost: "", dispatcharrUrl: "",
            dispatcharrProfile: "", dispatcharrApiUsername: "", dispatcharrApiPassword: "",
            dispatcharrApiToken: "", exportHeaderName: "", exportHeaderValue: "",
            configuredMaxConnections: nil, sharedConnectionAccount: "", xtreamFallbackBaseUrls: []
        )
        XCTAssertEqual(PortalIdentity(plain).added(to: plain), plain)
        var identity = PortalIdentity()
        identity.serial = " serial-fixture "
        identity.deviceId = "first-fixture"
        identity.deviceId2 = "second-fixture"
        identity.signature = "signature-fixture"
        let saved = identity.added(to: plain)
        XCTAssertEqual(saved.portalUrl, plain.portalUrl)
        let loaded = PortalIdentity(saved)
        XCTAssertEqual(loaded.serial, "serial-fixture")
        XCTAssertEqual(loaded.deviceId, "first-fixture")
        XCTAssertEqual(loaded.deviceId2, "second-fixture")
        XCTAssertEqual(loaded.signature, "signature-fixture")
    }

    func testAvPlayerBufferingPolicyAndNonSensitiveHeaderBypass() throws {
        let livePolicy = ApplePlayerSlotHandle.avPlayerBufferingPolicy(isLive: true)
        XCTAssertTrue(livePolicy.automaticallyWaitsToMinimizeStalling)
        XCTAssertEqual(livePolicy.preferredForwardBufferDuration, 1.5, accuracy: 0.001)

        let vodPolicy = ApplePlayerSlotHandle.avPlayerBufferingPolicy(isLive: false)
        XCTAssertTrue(vodPolicy.automaticallyWaitsToMinimizeStalling)
        XCTAssertEqual(vodPolicy.preferredForwardBufferDuration, 0.0, accuracy: 0.001)

        let streamUrl = try XCTUnwrap(URL(string: "https://cdn.example.invalid/live/channel.m3u8"))
        XCTAssertFalse(AppleOriginBoundAuthProxy.shouldProxy(url: streamUrl, headers: ["User-Agent": "Dialbird/3.5.9"]))
        XCTAssertTrue(AppleOriginBoundAuthProxy.shouldProxyForMpv(url: streamUrl, headers: [:]))
        let options = ApplePlayerSlotHandle.assetOptions(headers: ["user-agent": "fixture"])
        XCTAssertEqual(options?[AVURLAssetHTTPUserAgentKey] as? String, "fixture")
        XCTAssertNil(ApplePlayerSlotHandle.assetOptions(headers: [:]))
        XCTAssertTrue(AppleOriginBoundAuthProxy.shouldProxy(url: streamUrl, headers: ["Authorization": "Bearer fixture"]))
        XCTAssertTrue(AppleOriginBoundAuthProxy.shouldProxy(url: streamUrl, headers: ["Referer": "https://portal.example.invalid/"]))
        XCTAssertTrue(AppleOriginBoundAuthProxy.shouldProxy(url: streamUrl, headers: ["X-Plex-Token": "secret-tok"]))
    }

    func testRecordingTimelineIsLastPartBlocksActiveChasePlay() {
        // M080 / M002 parity: ACTIVE chase-play recordings must never report isLastPart == true.
        XCTAssertFalse(RecordingTimeline.isLastPart(index: 0, partCount: 1, isActiveRecording: true))
        XCTAssertFalse(RecordingTimeline.isLastPart(index: 2, partCount: 3, isActiveRecording: true))
        XCTAssertTrue(RecordingTimeline.isLastPart(index: 0, partCount: 1, isActiveRecording: false))
        XCTAssertFalse(RecordingTimeline.isLastPart(index: 1, partCount: 3, isActiveRecording: false))
        XCTAssertTrue(RecordingTimeline.isLastPart(index: 2, partCount: 3, isActiveRecording: false))
        XCTAssertEqual(Recording.Companion.shared.ACTIVE, "Recording")
    }

    func testDispatcharrStaleJwtClearedOnApiCredentialChangeAndSourceValidation() {
        let existing = AppleModelBuilders.shared.makeSourceSecrets(
            playlistUrl: "", epgUrl: "", xtreamBaseUrl: "", xtreamBackupBaseUrl: "",
            xtreamUsername: "viewer", xtreamPassword: "xc-fixture", portalUrl: "", portalMac: "",
            portalUser: "", portalPassword: "", hdhomerunHost: "", dispatcharrUrl: "https://tv.invalid/profile",
            dispatcharrProfile: "", dispatcharrApiUsername: "scheduler", dispatcharrApiPassword: "api-fixture",
            dispatcharrApiToken: "jwt-old", exportHeaderName: "", exportHeaderValue: "",
            configuredMaxConnections: nil, sharedConnectionAccount: "", xtreamFallbackBaseUrls: []
        )

        var unchanged = DispatcharrLogin(existing)
        unchanged.trim()
        XCTAssertEqual(unchanged.effectiveApiToken(previousSecrets: existing), "jwt-old")

        var userChanged = DispatcharrLogin(existing)
        userChanged.apiUser = "scheduler-2"
        XCTAssertEqual(userChanged.effectiveApiToken(previousSecrets: existing), "")

        var passChanged = DispatcharrLogin(existing)
        passChanged.apiPassword = "api-fixture-2"
        XCTAssertEqual(passChanged.effectiveApiToken(previousSecrets: existing), "")

        var cleared = DispatcharrLogin(existing)
        cleared.xcUser = ""
        cleared.xcPassword = ""
        cleared.apiUser = ""
        cleared.apiPassword = ""
        cleared.token = cleared.effectiveApiToken(previousSecrets: existing)
        XCTAssertEqual(cleared.token, "")
        XCTAssertFalse(cleared.hasCredentials)

        var replacedToken = DispatcharrLogin(existing)
        replacedToken.apiUser = "scheduler-2"
        replacedToken.token = "jwt-new"
        XCTAssertEqual(replacedToken.effectiveApiToken(previousSecrets: existing), "jwt-new")

        // L060 / M033: Source editor helpers & validators.
        XCTAssertEqual(SourcesManagerSheet.parseClampedEpgOffsetMinutes("999"), 720)
        XCTAssertEqual(SourcesManagerSheet.parseClampedEpgOffsetMinutes("-999"), -720)
        XCTAssertTrue(AppleModelBuilders.shared.validStalkerSource(url: "https://portal.example.invalid/c/", mac: "00:1A:79:12:34:56"))
        XCTAssertFalse(AppleModelBuilders.shared.validStalkerSource(url: "http://portal.example.invalid/c/", mac: "00:1A:79:12:34:56"))
        XCTAssertFalse(AppleModelBuilders.shared.validStalkerSource(url: "https://portal.example.invalid/c/", mac: "bad-mac"))
        XCTAssertEqual(AppleModelBuilders.shared.hdHomeRunBase(url: "192.168.1.50"), "192.168.1.50")
        XCTAssertEqual(AppleModelBuilders.shared.hdHomeRunBase(url: "http://192.168.1.50:9191/hdhr/"), "192.168.1.50:9191/hdhr")
        XCTAssertNil(AppleModelBuilders.shared.hdHomeRunBase(url: "https://example.com"))
        XCTAssertEqual(AppleModelBuilders.shared.dispatcharrBase(url: "https://tv.example.invalid/output/m3u/main/"), "https://tv.example.invalid")
        XCTAssertEqual(AppleModelBuilders.shared.dispatcharrProfileFromUrl(url: "https://tv.example.invalid/output/m3u/main/"), "main")
        XCTAssertNil(existing.configuredMaxConnections)
    }

    func testM001MpvTrackIdentityAndSidecarRolesWithEmptyAndDuplicateLabels() {
        let embedded = AppleModelBuilders.shared.makeMediaTrackOption(
            groupIndex: 1, trackIndex: 0, label: "English", language: "eng",
            isSelected: true, trackType: 3, rawLabel: "English",
            channelCount: 0, mimeType: "subrip", isDefault: true, trackId: "1",
            isForced: false, isHearingImpaired: false
        )
        let embeddedTagged = AppleModelBuilders.shared.withTrackIdentity(track: embedded, external: false, index: 4)
        XCTAssertFalse(embeddedTagged.isExternal)
        XCTAssertEqual(embeddedTagged.streamIndex?.intValue, 4)

        let emptyLabelSidecar = ExternalSubtitleConfig(
            url: "https://plex.example.invalid/library/streams/42",
            mimeType: "application/x-subrip",
            language: "eng",
            label: "",
            isDefault: false,
            isForced: true,
            isHearingImpaired: true,
            streamId: KotlinLong(value: 42)
        )
        XCTAssertEqual(ApplePlayerSlotHandle.mpvSidecarTitle(for: emptyLabelSidecar), "")

        let rawEmptyTrack = AppleModelBuilders.shared.withTrackIdentity(
            track: AppleModelBuilders.shared.makeMediaTrackOption(
                groupIndex: 1, trackIndex: 1, label: "ENG", language: "eng",
                isSelected: false, trackType: 3, rawLabel: "",
                channelCount: 0, mimeType: "subrip", isDefault: false, trackId: "2",
                isForced: false, isHearingImpaired: false
            ),
            external: true,
            index: -1
        )
        XCTAssertTrue(rawEmptyTrack.isExternal)
        XCTAssertNil(rawEmptyTrack.streamIndex)

        let resolvedEmpty = ApplePlayerSlotHandle.attachSidecarRoles(
            tracks: [rawEmptyTrack],
            sidecars: [emptyLabelSidecar],
            attachedByExternalFilename: ["http://127.0.0.1:50000/sec/r1/u/x/42": emptyLabelSidecar],
            externalFilenamesByTrackId: ["2": "http://127.0.0.1:50000/sec/r1/u/x/42"]
        )
        XCTAssertEqual(resolvedEmpty.first?.externalStreamId?.int64Value, 42)
        XCTAssertEqual(resolvedEmpty.first?.isForced, true)
        XCTAssertEqual(resolvedEmpty.first?.isHearingImpaired, true)

        // Duplicate labels also resolve cleanly when matched via external-filename.
        let dupA = ExternalSubtitleConfig(
            url: "https://plex.example.invalid/library/streams/101", mimeType: "text/vtt",
            language: "eng", label: "English", isDefault: false, isForced: false,
            isHearingImpaired: false, streamId: KotlinLong(value: 101)
        )
        let dupB = ExternalSubtitleConfig(
            url: "https://plex.example.invalid/library/streams/102", mimeType: "text/vtt",
            language: "eng", label: "English", isDefault: false, isForced: false,
            isHearingImpaired: true, streamId: KotlinLong(value: 102)
        )
        let dupTrackA = AppleModelBuilders.shared.withTrackIdentity(
            track: AppleModelBuilders.shared.makeMediaTrackOption(
                groupIndex: 1, trackIndex: 0, label: "English", language: "eng",
                isSelected: false, trackType: 3, rawLabel: "English",
                channelCount: 0, mimeType: "webvtt", isDefault: false, trackId: "10"
            ),
            external: true, index: -1
        )
        let dupTrackB = AppleModelBuilders.shared.withTrackIdentity(
            track: AppleModelBuilders.shared.makeMediaTrackOption(
                groupIndex: 1, trackIndex: 1, label: "English", language: "eng",
                isSelected: false, trackType: 3, rawLabel: "English",
                channelCount: 0, mimeType: "webvtt", isDefault: false, trackId: "11"
            ),
            external: true, index: -1
        )
        let resolvedDup = ApplePlayerSlotHandle.attachSidecarRoles(
            tracks: [dupTrackA, dupTrackB],
            sidecars: [dupA, dupB],
            attachedByExternalFilename: ["http://127.0.0.1:50000/a": dupA, "http://127.0.0.1:50000/b": dupB],
            externalFilenamesByTrackId: ["10": "http://127.0.0.1:50000/a", "11": "http://127.0.0.1:50000/b"]
        )
        XCTAssertEqual(resolvedDup[0].externalStreamId?.int64Value, 101)
        XCTAssertEqual(resolvedDup[0].isHearingImpaired, false)
        XCTAssertEqual(resolvedDup[1].externalStreamId?.int64Value, 102)
        XCTAssertEqual(resolvedDup[1].isHearingImpaired, true)
    }

    func testM011SidecarSubtitleLocalFileAndSchemeAdmission() {
        let tempDir = FileManager.default.temporaryDirectory
        let localVideo = tempDir.appendingPathComponent("movie.mkv")
        let localSub = tempDir.appendingPathComponent("movie.srt")
        let localSubConfig = ExternalSubtitleConfig(
            url: localSub.absoluteString, mimeType: "application/x-subrip",
            language: "eng", label: "English", isDefault: true, isForced: false,
            isHearingImpaired: false, streamId: nil
        )
        let admitted = ApplePlayerSlotHandle.resolveSidecarSubtitle(
            sub: localSubConfig, mainUrl: localVideo, headers: [:], allowPrivateLan: false, dohEnabled: false
        )
        XCTAssertEqual(admitted?.effectiveUrlString, localSub.absoluteString)
        XCTAssertNil(admitted?.routeId)

        // file:// sidecar is rejected when main media is remote or outside sandbox roots.
        let remoteVideo = URL(string: "https://cdn.example.invalid/movie.mkv")!
        XCTAssertNil(ApplePlayerSlotHandle.resolveSidecarSubtitle(
            sub: localSubConfig, mainUrl: remoteVideo, headers: [:], allowPrivateLan: false, dohEnabled: false
        ))
        let passwdSub = ExternalSubtitleConfig(
            url: "file:///etc/passwd", mimeType: "text/plain",
            language: "eng", label: "Bad", isDefault: false, isForced: false,
            isHearingImpaired: false, streamId: nil
        )
        XCTAssertNil(ApplePlayerSlotHandle.resolveSidecarSubtitle(
            sub: passwdSub, mainUrl: localVideo, headers: [:], allowPrivateLan: false, dohEnabled: false
        ))
        let dataSub = ExternalSubtitleConfig(
            url: "data:text/plain,hello", mimeType: "text/plain",
            language: "eng", label: "Data", isDefault: false, isForced: false,
            isHearingImpaired: false, streamId: nil
        )
        XCTAssertNil(ApplePlayerSlotHandle.resolveSidecarSubtitle(
            sub: dataSub, mainUrl: remoteVideo, headers: [:], allowPrivateLan: false, dohEnabled: false
        ))
    }

    @MainActor
    func testM009AirPlayExternalPlaybackGatingAndRevocation() throws {
        let wasDohEnabled = IptvHttpClient.Companion.shared.isDohEnabled()
        let prevDohProvider = IptvHttpClient.Companion.shared.currentDohProvider().id
        IptvHttpClient.Companion.shared.configureDoh(enabled: false, providerId: prevDohProvider)
        defer {
            IptvHttpClient.Companion.shared.configureDoh(enabled: wasDohEnabled, providerId: prevDohProvider)
        }

        let engine = ApplePlaybackEngine()
        defer { engine.releaseSlot(slotId: 0) }
        let slot = try XCTUnwrap(engine.acquireSlot(slotId: 0) as? ApplePlayerSlotHandle)
        let player = RecordingPlayer()
        slot.avPlayer = player

        let streamUrl = try XCTUnwrap(URL(string: "https://cdn.example.invalid/live/channel.m3u8"))
        let singleCfg = livePlaybackConfig()

        engine.externalHandoffAllowed = { false }
        slot.startAvPlayer(url: streamUrl, headers: [:], config: singleCfg, renderView: nil, expectedGeneration: slot.currentOpenGeneration())
        XCTAssertFalse(engine.allowsAirPlayVideo(slotId: 0))

        engine.externalHandoffAllowed = { true }
        slot.startAvPlayer(url: streamUrl, headers: [:], config: singleCfg, renderView: nil, expectedGeneration: slot.currentOpenGeneration())
        XCTAssertTrue(engine.allowsAirPlayVideo(slotId: 0))
        engine.revokeExternalPlayback()
        XCTAssertFalse(engine.allowsAirPlayVideo(slotId: 0))

        let loopbackUrl = try XCTUnwrap(URL(string: "http://127.0.0.1:49152/live.m3u8"))
        slot.startAvPlayer(url: loopbackUrl, headers: [:], config: singleCfg, renderView: nil, expectedGeneration: slot.currentOpenGeneration())
        XCTAssertFalse(engine.allowsAirPlayVideo(slotId: 0))

        let mvCfg = SlotPlaybackConfig(
            channelId: "mv-fixture", isLive: true, isMultiView: true, forcedFormat: .auto,
            playWhenReady: true, startPositionMs: nil, isVodReplay: false, bypassVodDiskCache: true,
            preserveTrackOverrides: false, preferExtensionAudio: false, enableMediaSession: false,
            engineConfig: playbackEngineFixture(), aspectMode: .fit, videoDecoderOverride: nil,
            loudnessMode: .off, backupDnsAttempted: false, externalSubtitles: [], subtitlesDisabled: false
        )
        slot.startAvPlayer(url: streamUrl, headers: [:], config: mvCfg, renderView: nil, expectedGeneration: slot.currentOpenGeneration())
        XCTAssertFalse(engine.allowsAirPlayVideo(slotId: 0))
    }

    @MainActor
    func testM010M013L020TrackOverridesDrmErrorAndAudioDelayReset() throws {
        let engine = ApplePlaybackEngine()
        defer { engine.releaseSlot(slotId: 0) }
        let slot = try XCTUnwrap(engine.acquireSlot(slotId: 0) as? ApplePlayerSlotHandle)

        let baseCfg = livePlaybackConfig()
        let badReq = AppleModelBuilders.shared.makePlaybackRequest(
            url: "invalid://bad", userAgent: "UA", headers: [:], allowPrivateLan: false
        )
        slot.openResolvedStream(resolved: badReq, config: baseCfg)

        slot.selectTrack(type: .audio, trackId: "2")
        slot.selectTrack(type: .text, trackId: "4")
        slot.setAudioDelayMs(delayMs: 250)
        XCTAssertEqual(slot.selectedAudioOverride, "2")
        XCTAssertEqual(slot.selectedSubtitleOverride, "4")
        XCTAssertEqual(slot.currentAudioDelayMs, 250)

        let keepOverridesCfg = SlotPlaybackConfig(
            channelId: baseCfg.channelId, isLive: true, isMultiView: false, forcedFormat: .auto,
            playWhenReady: true, startPositionMs: nil, isVodReplay: false, bypassVodDiskCache: true,
            preserveTrackOverrides: true, preferExtensionAudio: false, enableMediaSession: false,
            engineConfig: playbackEngineFixture(), aspectMode: .fit, videoDecoderOverride: nil,
            loudnessMode: .off, backupDnsAttempted: false, externalSubtitles: [], subtitlesDisabled: false
        )
        slot.openResolvedStream(resolved: badReq, config: keepOverridesCfg)
        XCTAssertEqual(slot.selectedAudioOverride, "2")
        XCTAssertEqual(slot.selectedSubtitleOverride, "4")
        XCTAssertEqual(slot.currentAudioDelayMs, 0)

        let differentChannelCfg = SlotPlaybackConfig(
            channelId: "other-channel", isLive: true, isMultiView: false, forcedFormat: .auto,
            playWhenReady: true, startPositionMs: nil, isVodReplay: false, bypassVodDiskCache: true,
            preserveTrackOverrides: true, preferExtensionAudio: false, enableMediaSession: false,
            engineConfig: playbackEngineFixture(), aspectMode: .fit, videoDecoderOverride: nil,
            loudnessMode: .off, backupDnsAttempted: false, externalSubtitles: [], subtitlesDisabled: false
        )
        slot.openResolvedStream(resolved: badReq, config: differentChannelCfg)
        XCTAssertNil(slot.selectedAudioOverride)
        XCTAssertNil(slot.selectedSubtitleOverride)

        engine.beginOrUpdateSlotOpening(slotId: 0, config: baseCfg, streamUrl: "https://cdn.example.invalid/drm.mpd")
        let drmMsg = engine.playbackMessage("err_drm_unsupported")
        XCTAssertNotEqual(drmMsg, "err_drm_unsupported")
        engine.emitUnsupportedDrm(slotId: 0, message: drmMsg)
        XCTAssertEqual(engine.slotState(slotId: 0)?.status, .error)
        XCTAssertEqual(engine.slotState(slotId: 0)?.errorCode, .unavailable)
        XCTAssertEqual(engine.slotState(slotId: 0)?.errorMessage, drmMsg)
    }

    func testM005L013ReminderWarningMessageLocalized() {
        XCTAssertTrue(AppleReminderBridge.shared.warnsOnInexactAlarm())
        let msg = AppleReminderBridge.shared.inexactAlarmWarningMessage() ?? ""
        XCTAssertFalse(msg.isEmpty)
        XCTAssertNotEqual(msg, "apple_reminder_settings")
        XCTAssertNotEqual(msg, "apple_tv_reminders")
    }

    @MainActor
    func testM012AudioSessionInterruptionTracksPlayWhenReadySlotsAndClearsOnRouteDisconnect() async throws {
        let engine = ApplePlaybackEngine()
        defer { engine.releaseAll() }
        let slot0 = try XCTUnwrap(engine.acquireSlot(slotId: 0) as? ApplePlayerSlotHandle)
        _ = try XCTUnwrap(engine.acquireSlot(slotId: 1) as? ApplePlayerSlotHandle)

        let playingCfg = livePlaybackConfig()
        let pausedCfg = SlotPlaybackConfig(
            channelId: "mv-paused", isLive: true, isMultiView: true, forcedFormat: .auto,
            playWhenReady: false, startPositionMs: nil, isVodReplay: false, bypassVodDiskCache: true,
            preserveTrackOverrides: false, preferExtensionAudio: false, enableMediaSession: false,
            engineConfig: playbackEngineFixture(), aspectMode: .fit, videoDecoderOverride: nil,
            loudnessMode: .off, backupDnsAttempted: false, externalSubtitles: [], subtitlesDisabled: false
        )
        engine.beginOrUpdateSlotOpening(slotId: 0, config: playingCfg, streamUrl: "https://cdn.example.invalid/0.m3u8")
        engine.beginOrUpdateSlotOpening(slotId: 1, config: pausedCfg, streamUrl: "https://cdn.example.invalid/1.m3u8")
        slot0.currentConfig = playingCfg
        let expectedGen0 = slot0.currentOpenGeneration()

        NotificationCenter.default.post(
            name: AVAudioSession.interruptionNotification,
            object: AVAudioSession.sharedInstance(),
            userInfo: [AVAudioSessionInterruptionTypeKey: AVAudioSession.InterruptionType.began.rawValue]
        )
        for _ in 0..<20 where engine.interruptedSlots.isEmpty {
            try await Task.sleep(nanoseconds: 25_000_000)
        }
        XCTAssertEqual(engine.interruptedSlots.count, 1)
        XCTAssertTrue(engine.interruptedSlots[0]?.handle === slot0)
        XCTAssertEqual(engine.interruptedSlots[0]?.generation, expectedGen0)
        XCTAssertEqual(slot0.currentConfig?.playWhenReady, false)

        NotificationCenter.default.post(
            name: AVAudioSession.routeChangeNotification,
            object: AVAudioSession.sharedInstance(),
            userInfo: [AVAudioSessionRouteChangeReasonKey: AVAudioSession.RouteChangeReason.oldDeviceUnavailable.rawValue]
        )
        for _ in 0..<20 where !engine.interruptedSlots.isEmpty {
            try await Task.sleep(nanoseconds: 25_000_000)
        }
        XCTAssertTrue(engine.interruptedSlots.isEmpty)
    }
}
